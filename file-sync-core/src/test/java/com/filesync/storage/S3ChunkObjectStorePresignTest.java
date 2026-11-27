package com.filesync.storage;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;

/** Presigning is a local computation, so the real S3 implementation can be checked without a network. */
class S3ChunkObjectStorePresignTest {

    private static final String HASH = "a".repeat(64);

    private final StaticCredentialsProvider creds =
            StaticCredentialsProvider.create(AwsBasicCredentials.create("AKIATESTKEY", "test-secret"));
    private final S3ChunkObjectStore store = new S3ChunkObjectStore(
            S3Client.builder().region(Region.US_EAST_1).credentialsProvider(creds).build(),
            S3Presigner.builder().region(Region.US_EAST_1).credentialsProvider(creds).build(),
            "test-bucket");

    @Test
    void keyIsContentAddressed() {
        assertEquals("chunks/aa/" + HASH, store.keyFor(HASH));
    }

    @Test
    void uploadUrlSignsTheSha256ChecksumSoS3EnforcesTheContent() {
        var up = store.presignUpload(HASH, 1234, Duration.ofMinutes(5));

        String expected = Base64.getEncoder().encodeToString(HexFormat.of().parseHex(HASH));
        assertEquals(expected, up.headers().get("x-amz-checksum-sha256"));
        assertTrue(up.url().contains("test-bucket"));
        assertTrue(up.url().contains("chunks/aa/" + HASH));
        String signedHeaders = java.net.URLDecoder.decode(
                up.url().replaceAll(".*X-Amz-SignedHeaders=([^&]*).*", "$1"), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(signedHeaders.contains("x-amz-checksum-sha256"), "checksum must be part of the signature");
        assertTrue(signedHeaders.contains("content-length"), "size must be part of the signature");
        assertTrue(up.url().contains("X-Amz-Expires=300"));
    }

    @Test
    void downloadUrlIsShortLived() {
        String url = store.presignDownload(HASH, Duration.ofMinutes(2));
        assertTrue(url.contains("X-Amz-Expires=120"));
        assertTrue(url.contains("chunks/aa/" + HASH));
    }

    @Test
    void rejectsMalformedHashes() {
        assertThrows(IllegalArgumentException.class, () -> store.keyFor("../../etc/passwd"));
        assertThrows(IllegalArgumentException.class, () -> store.presignUpload("XYZ", 1, Duration.ofMinutes(1)));
    }
}
