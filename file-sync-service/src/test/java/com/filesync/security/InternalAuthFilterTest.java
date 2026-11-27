package com.filesync.security;

import com.filesync.client.InternalSignature;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("InternalAuthFilter: HMAC authentication of worker-to-API calls")
class InternalAuthFilterTest {

    static final String SECRET = "test-secret";
    static final long NOW = 1_700_000_000_000L;
    static final String PATH = "/internal/sync-events";
    static final byte[] BODY = "{\"userId\":1}".getBytes(StandardCharsets.UTF_8);
    static final String BODY_HASH = InternalSignature.sha256Hex(BODY);

    InternalAuthFilter filter;

    @BeforeEach
    void setUp() {
        filter = new InternalAuthFilter(SECRET, Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));
    }

    private MockHttpServletRequest signed(String method, String path, long ts, String nonce, String declaredHash, byte[] body) {
        String sig = InternalSignature.sign(SECRET,
                InternalSignature.canonical("sync-worker-service", method, path, null, ts, nonce, declaredHash));
        MockHttpServletRequest req = new MockHttpServletRequest(method, path);
        req.setContent(body);
        req.addHeader("X-Service-Id", "sync-worker-service");
        req.addHeader("X-Timestamp", String.valueOf(ts));
        req.addHeader("X-Nonce", nonce);
        req.addHeader("X-Content-SHA256", declaredHash);
        req.addHeader("X-Signature", sig);
        return req;
    }

    private MockHttpServletRequest valid(String nonce) {
        return signed("POST", PATH, NOW, nonce, BODY_HASH, BODY);
    }

    private int run(MockHttpServletRequest req) throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(req, res, chain);
        return chain.getRequest() != null ? 200 : res.getStatus();
    }

    private static String nonce(int i) {
        return String.format("%032x", i);
    }

    @Test
    void validRequestPasses() throws Exception {
        assertEquals(200, run(valid(nonce(1))));
    }

    @Test
    void nonInternalPathsAreNotTouched() throws Exception {
        assertEquals(200, run(new MockHttpServletRequest("GET", "/api/files")));
    }

    @Test
    void missingHeadersRejected() throws Exception {
        assertEquals(401, run(new MockHttpServletRequest("POST", PATH)));
    }

    @Test
    void modifiedMethodRejected() throws Exception {
        MockHttpServletRequest req = valid(nonce(2));
        req.setMethod("DELETE");
        assertEquals(401, run(req));
    }

    @Test
    void modifiedPathRejected() throws Exception {
        MockHttpServletRequest req = valid(nonce(3));
        req.setRequestURI("/internal/other");
        assertEquals(401, run(req));
    }

    @Test
    void tamperedBodyRejectedEvenThoughSignatureIsValid() throws Exception {
        MockHttpServletRequest req = signed("POST", PATH, NOW, nonce(4), BODY_HASH, "{\"userId\":2}".getBytes(StandardCharsets.UTF_8));
        assertEquals(401, run(req));
    }

    @Test
    void modifiedBodyHashHeaderRejected() throws Exception {
        MockHttpServletRequest req = valid(nonce(5));
        req.removeHeader("X-Content-SHA256");
        req.addHeader("X-Content-SHA256", "0".repeat(64));
        assertEquals(401, run(req));
    }

    @Test
    void expiredTimestampRejected() throws Exception {
        assertEquals(401, run(signed("POST", PATH, NOW - InternalAuthFilter.MAX_SKEW_MS - 1, nonce(6), BODY_HASH, BODY)));
    }

    @Test
    void futureTimestampRejected() throws Exception {
        assertEquals(401, run(signed("POST", PATH, NOW + InternalAuthFilter.MAX_SKEW_MS + 1, nonce(7), BODY_HASH, BODY)));
    }

    @Test
    void replayedRequestRejected() throws Exception {
        assertEquals(200, run(valid(nonce(8))));
        assertEquals(401, run(valid(nonce(8))));
    }

    @Test
    void wrongSecretRejected() throws Exception {
        String sig = InternalSignature.sign("other-secret",
                InternalSignature.canonical("sync-worker-service", "POST", PATH, null, NOW, nonce(9), BODY_HASH));
        MockHttpServletRequest req = valid(nonce(9));
        req.removeHeader("X-Signature");
        req.addHeader("X-Signature", sig);
        assertEquals(401, run(req));
    }

    @Test
    void blankSecretFailsFast() {
        assertThrows(IllegalStateException.class, () -> new InternalAuthFilter("", Clock.systemUTC()));
    }
}
