package com.filesync.client;

import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * Builds the authentication headers for the worker's calls to the API's internal endpoints.
 *
 * <p>The canonical string is produced by {@link InternalSignature#canonical}:
 * <pre>
 *   v1\n{serviceId}\n{METHOD}\n{rawPath}\n{rawQuery or empty}\n{timestampMillis}\n{nonce}\n{bodySha256Hex}
 * </pre>
 * A golden-vector test pins the format.
 */
public final class InternalRequestSigner {

    public static final String SERVICE_ID = "sync-worker-service";

    private static final SecureRandom RANDOM = new SecureRandom();

    private final String secret;

    public InternalRequestSigner(String secret) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("app.internal.api-key must be configured");
        }
        this.secret = secret;
    }

    public record SignedHeaders(String serviceId, long timestamp, String nonce, String bodySha256, String signature) {}

    public SignedHeaders sign(String method, String rawPath, String rawQuery, byte[] body) {
        byte[] nonceBytes = new byte[16];
        RANDOM.nextBytes(nonceBytes);
        return sign(method, rawPath, rawQuery, body, System.currentTimeMillis(),
                HexFormat.of().formatHex(nonceBytes));
    }

    SignedHeaders sign(String method, String rawPath, String rawQuery, byte[] body, long timestamp, String nonce) {
        String bodyHash = sha256Hex(body == null ? new byte[0] : body);
        String canonical = canonical(SERVICE_ID, method, rawPath, rawQuery, timestamp, nonce, bodyHash);
        return new SignedHeaders(SERVICE_ID, timestamp, nonce, bodyHash, hmac(canonical));
    }

    static String canonical(String serviceId, String method, String rawPath, String rawQuery,
                            long timestampMillis, String nonce, String bodySha256Hex) {
        return InternalSignature.canonical(serviceId, method, rawPath, rawQuery, timestampMillis, nonce, bodySha256Hex);
    }

    private String hmac(String canonical) {
        return InternalSignature.sign(secret, canonical);
    }

    private static String sha256Hex(byte[] data) {
        return InternalSignature.sha256Hex(data);
    }
}
