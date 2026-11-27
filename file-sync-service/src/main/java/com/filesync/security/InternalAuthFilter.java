package com.filesync.security;

import com.filesync.client.InternalSignature;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.time.Clock;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Authenticates calls to {@code /internal/**} from the worker service.
 *
 * <p>The HMAC covers service id, HTTP method, raw path and query, timestamp, a single-use nonce and
 * the SHA-256 of the body (see {@link InternalSignature}). Requests are rejected if the timestamp is
 * more than {@code MAX_SKEW_MS} away from now in either direction, if the nonce was already seen inside
 * that window, or if the actual body does not hash to the signed {@code X-Content-SHA256}.
 *
 * <p>The nonce cache is per instance; replay across several API instances inside the skew window
 * would need a shared store (not required for the current single-instance deployment).
 *
 * <p>Deliberately not a Spring bean: it is added to the security filter chain only, so it never runs
 * outside it.
 */
@Slf4j
public class InternalAuthFilter extends OncePerRequestFilter {

    static final long MAX_SKEW_MS = 60_000;
    static final int MAX_BODY_BYTES = 64 * 1024;
    public static final String ROLE = "ROLE_INTERNAL";

    private final String secret;
    private final Clock clock;
    private final Map<String, Long> seenNonces = new ConcurrentHashMap<>();

    public InternalAuthFilter(String secret) {
        this(secret, Clock.systemUTC());
    }

    InternalAuthFilter(String secret, Clock clock) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("app.internal.api-key must be configured");
        }
        this.secret = secret;
        this.clock = clock;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/internal/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {

        String serviceId = request.getHeader("X-Service-Id");
        String timestampStr = request.getHeader("X-Timestamp");
        String nonce = request.getHeader("X-Nonce");
        String bodyHash = request.getHeader("X-Content-SHA256");
        String signature = request.getHeader("X-Signature");

        if (serviceId == null || timestampStr == null || nonce == null || bodyHash == null || signature == null
                || nonce.length() < 16 || nonce.length() > 128) {
            reject(request, response, "Missing or malformed authentication headers");
            return;
        }

        long timestamp;
        try {
            timestamp = Long.parseLong(timestampStr);
        } catch (NumberFormatException e) {
            reject(request, response, "Invalid timestamp format");
            return;
        }

        long now = clock.millis();
        if (Math.abs(now - timestamp) > MAX_SKEW_MS) {
            reject(request, response, "Timestamp outside allowed window");
            return;
        }

        String expected = InternalSignature.sign(secret, InternalSignature.canonical(
                serviceId, request.getMethod(), request.getRequestURI(), request.getQueryString(),
                timestamp, nonce, bodyHash));
        if (!InternalSignature.matches(expected, signature)) {
            reject(request, response, "Invalid signature");
            return;
        }

        // The signature binds the *declared* body hash; make sure the body actually matches it.
        byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES || !bodyHash.equals(InternalSignature.sha256Hex(body))) {
            reject(request, response, "Content hash does not match request body");
            return;
        }

        // Replay protection: only record the nonce once the request is otherwise authentic.
        evictExpiredNonces(now);
        if (seenNonces.putIfAbsent(nonce, timestamp + MAX_SKEW_MS) != null) {
            reject(request, response, "Replayed request");
            return;
        }

        var auth = new UsernamePasswordAuthenticationToken(serviceId, null, List.of(new SimpleGrantedAuthority(ROLE)));
        SecurityContextHolder.getContext().setAuthentication(auth);
        chain.doFilter(new CachedBodyRequest(request, body), response);
    }

    private void evictExpiredNonces(long now) {
        Iterator<Map.Entry<String, Long>> it = seenNonces.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue() < now) {
                it.remove();
            }
        }
    }

    private void reject(HttpServletRequest request, HttpServletResponse response, String reason) throws IOException {
        log.warn("Unauthorized internal access attempt to {} {}: {}", request.getMethod(), request.getRequestURI(), reason);
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json");
        response.getWriter().write("{\"error\": \"Unauthorized\"}");
    }

    /** Replays the already-read (and verified) body to the controller. */
    private static final class CachedBodyRequest extends HttpServletRequestWrapper {
        private final byte[] body;

        CachedBodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream in = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override public boolean isFinished() { return in.available() == 0; }
                @Override public boolean isReady() { return true; }
                @Override public void setReadListener(ReadListener l) { }
                @Override public int read() { return in.read(); }
                @Override public int read(byte[] b, int off, int len) { return in.read(b, off, len); }
            };
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(new ByteArrayInputStream(body)));
        }
    }
}
