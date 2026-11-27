package com.filesync.storage;

import java.io.InputStream;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

/**
 * Content-addressed chunk storage (S3). Clients move chunk bytes directly to and from the object
 * store using short-lived presigned URLs; the services only mint those URLs and verify results.
 */
public interface ChunkObjectStore {

    /** A presigned PUT: the client must send {@code headers} exactly as given. */
    record PresignedUpload(String url, Map<String, String> headers) {}

    /** Metadata the store reports for a stored object. {@code sha256Hex} is null if none was recorded. */
    record StoredObject(long size, String sha256Hex) {}

    /** Object key for a chunk hash (also persisted as the chunk's storage key). */
    String keyFor(String chunkHash);

    /**
     * Presigns an upload that the store itself only accepts when the body is exactly {@code size}
     * bytes whose SHA-256 equals {@code chunkHash}.
     */
    PresignedUpload presignUpload(String chunkHash, long size, Duration ttl);

    String presignDownload(String chunkHash, Duration ttl);

    Optional<StoredObject> head(String chunkHash);

    InputStream read(String chunkHash);

    /** Idempotent. */
    void delete(String chunkHash);
}
