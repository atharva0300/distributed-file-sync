package com.filesync.upload.dto;

import java.util.Map;

/**
 * Where (and how) a client should send one chunk's bytes. When {@code alreadyStored} is true the
 * server already holds the chunk and has linked it to the session; nothing needs to be uploaded.
 */
public record ChunkUploadTarget(boolean alreadyStored, String url, Map<String, String> headers) {
    public static ChunkUploadTarget stored() {
        return new ChunkUploadTarget(true, null, Map.of());
    }
}
