package com.filesync.worker;

import com.filesync.chunk.service.OrphanChunkCleanupService;
import com.filesync.upload.service.UploadService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodic housekeeping owned by the worker service: upload-session lifecycle and chunk garbage
 * collection. The logic itself lives in the core module; this class only decides when it runs.
 */
@Component
public class MaintenanceJobs {

    private final UploadService uploadService;
    private final OrphanChunkCleanupService gc;

    public MaintenanceJobs(UploadService uploadService, OrphanChunkCleanupService gc) {
        this.uploadService = uploadService;
        this.gc = gc;
    }

    @Scheduled(fixedRateString = "${app.sync.finalizing-recovery-rate:3600000}")
    public void recoverStuckFinalizingSessions() {
        uploadService.recoverStuckFinalizingSessions();
    }

    @Scheduled(fixedRateString = "${app.sync.session-expiry-rate:300000}")
    public void expireOldSessions() {
        uploadService.expireOldSessions();
    }

    @Scheduled(fixedRateString = "${app.sync.session-cleanup-rate:86400000}")
    public void cleanupTerminalSessions() {
        uploadService.cleanupTerminalSessions();
    }

    @Scheduled(fixedDelayString = "${app.sync.gc.orphan-interval-ms:3600000}")
    public void collectOrphanChunks() {
        gc.cleanupOrphanChunks();
    }

    @Scheduled(fixedDelayString = "${app.sync.gc.staging-interval-ms:3600000}")
    public void collectStaleStagingChunks() {
        gc.cleanupStaleStagingChunks();
    }

    @Scheduled(fixedDelayString = "${app.sync.gc.deleting-recovery-interval-ms:600000}")
    public void recoverStuckDeletingChunks() {
        gc.recoverStuckDeletingChunks();
    }
}
