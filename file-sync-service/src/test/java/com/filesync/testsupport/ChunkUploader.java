package com.filesync.testsupport;

import com.filesync.storage.ChunkObjectStore;
import com.filesync.upload.dto.ChunkUploadTarget;
import com.filesync.upload.dto.DeltaRequest;
import com.filesync.upload.service.UploadService;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.List;

/** Plays the client side of the upload protocol: presign, PUT straight to the (in-memory) store, confirm. */
@Component
@Profile("test")
public class ChunkUploader {

    private final UploadService uploadService;
    private final ChunkObjectStore store;

    public ChunkUploader(UploadService uploadService, ChunkObjectStore store) {
        this.uploadService = uploadService;
        this.store = store;
    }

    public void uploadChunk(Long userId, Long sessionId, int index, String hash, byte[] data) {
        ChunkUploadTarget target = uploadService.presignChunk(userId, sessionId, index, hash, data.length);
        if (target.alreadyStored()) {
            return;
        }
        ((InMemoryChunkObjectStore) store).put(hash, data);
        uploadService.confirmChunk(userId, sessionId, index, hash, data.length);
    }

    /** Single-chunk file: delta (records totalChunks) then chunk upload. */
    public void uploadSingleChunk(Long userId, Long fileId, Long sessionId, Integer baseVersion,
                                  String hash, byte[] data) {
        uploadService.computeDelta(userId, fileId, sessionId, baseVersion, (long) data.length,
                List.of(new DeltaRequest.ChunkManifestEntry(0, hash, (long) data.length)));
        uploadChunk(userId, sessionId, 0, hash, data);
    }
}
