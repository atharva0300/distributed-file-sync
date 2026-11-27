package com.filesync.sync;


import com.filesync.auth.entity.User;
import com.filesync.auth.repository.UserRepository;
import com.filesync.device.entity.DeviceStatus;
import com.filesync.device.entity.DeviceType;
import com.filesync.device.entity.Device;
import com.filesync.device.repository.DeviceRepository;
import com.filesync.file.entity.FileEntry;
import com.filesync.file.repository.FileRepository;
import com.filesync.sync.entity.SyncOperation;
import com.filesync.sync.repository.SyncOperationRepository;
import com.filesync.worker.SyncWorker;
import com.filesync.upload.service.UploadService;
import com.filesync.common.util.HashUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration test for the core conflict scenario:
 *
 *   1. Two devices download file at v1
 *   2. Both go OFFLINE
 *   3. Device A makes changes -> queues UPLOAD with baseVersion=1
 *   4. Device B makes changes -> queues UPLOAD with baseVersion=1
 *   5. Device A reconnects -> background worker processes -> v2 created -> no conflict
 *   6. Device B reconnects -> background worker processes -> baseVersion=1 != server v2 -> CONFLICT!
 */
@SpringBootTest(classes = com.filesync.worker.SyncWorkerApplication.class)
@ActiveProfiles("test")
class ConcurrentSyncConflictTest {

    @Autowired UserRepository userRepository;
    @Autowired DeviceRepository deviceRepository;
    @Autowired UploadService uploadService;
    @Autowired SyncWorker syncWorker;
    @Autowired SyncOperationRepository operationRepository;
    @Autowired FileRepository fileRepository;
    @Autowired private com.filesync.testsupport.InMemoryChunkObjectStore store;
    @Autowired private com.filesync.testsupport.ChunkUploader chunkUploader;

    private Long userId;
    private Long laptopId;
    private Long desktopId;
    private Long fileId;

    @BeforeEach
    void setUp() {
        User user = userRepository.save(new User("concurrency-test-" + System.nanoTime() + "@test.com", "password123"));
        userId = user.getId();
        laptopId = deviceRepository.save(new Device(user, "Laptop", DeviceType.LAPTOP, "tok-l-" + System.nanoTime())).getId();
        desktopId = deviceRepository.save(new Device(user, "Desktop", DeviceType.DESKTOP, "tok-d-" + System.nanoTime())).getId();
    }

    @Test
    void concurrentModification_secondDeviceGetsConflict() throws Exception {
        // 1. Create file record and upload initial version from Laptop (creates v1)
        var user = userRepository.findById(userId).orElseThrow();
        FileEntry newFile = new FileEntry(user, null, "report.txt", false);
        newFile = fileRepository.save(newFile);
        fileId = newFile.getId();

        byte[] chunkData = "original content version 1".getBytes();
        String chunkHash = HashUtil.sha256Hex(chunkData);

        Long laptopSessionId = uploadService.initUpload(userId, fileId, laptopId, null, (long) chunkData.length, chunkHash).sessionId();
        chunkUploader.uploadSingleChunk(userId, fileId, laptopSessionId, null, chunkHash, chunkData);
        uploadService.completeUpload(userId, laptopSessionId, null);

        // Verify initial state: v1
        FileEntry file = fileRepository.findByIdAndUserIdAndDeletedFalse(fileId, userId).orElseThrow();
        assertThat(file.getCurrentVersion()).isEqualTo(1);

        // 2. Desktop also downloads the file and goes offline at v1
        // Desktop creates its own session based on v1 (base_version = 1) with modified content
        byte[] desktopEditData = "desktop modified content".getBytes();
        String desktopHash = HashUtil.sha256Hex(desktopEditData);

        // Desktop creates an upload session (at this point, server is still at v1)
        Long desktopSessionId = uploadService.initUpload(userId, fileId, desktopId, 1,
                (long) desktopEditData.length, desktopHash).sessionId();
        chunkUploader.uploadSingleChunk(userId, fileId, desktopSessionId, 1, desktopHash, desktopEditData);
        // Desktop goes offline — does NOT complete the session yet

        // 3. Laptop reconnects first and advances file to v2 (server is now at v2)
        // Simulate by directly updating the DB (Laptop completes its own edit)
        file = fileRepository.findByIdAndUserIdAndDeletedFalse(fileId, userId).orElseThrow();
        file.setCurrentVersion(2);
        fileRepository.save(file);

        // 4. Desktop reconnects — queues an UPLOAD operation with its own session (baseVersion=1)
        // Server is now at v2, so this will be a CONFLICT
        SyncOperation desktopOp = new SyncOperation();
        desktopOp.setUser(user);
        desktopOp.setFile(fileRepository.findById(fileId).orElseThrow());
        desktopOp.setDevice(deviceRepository.findById(desktopId).orElseThrow());
        desktopOp.setOperationType("UPLOAD");
        desktopOp.setBaseVersion(1);
        desktopOp.setStatus("PENDING");
        desktopOp.setUploadSessionId(desktopSessionId);
        desktopOp.setAvailableAt(java.time.LocalDateTime.now());
        desktopOp.setCreatedAt(java.time.LocalDateTime.now());
        desktopOp.setUpdatedAt(java.time.LocalDateTime.now());
        operationRepository.save(desktopOp);

        // 5. Background worker runs - desktop op has baseVersion=1, server is at v2 → CONFLICT!
        syncWorker.processPendingOperations();

        // Find desktop op status
        var desktopLatestOp = operationRepository.findById(desktopOp.getId()).orElseThrow();
        assertThat(desktopLatestOp.getStatus())
                .as("Desktop operation should be in CONFLICT because server advanced to v2 while desktop was at v1")
                .isEqualTo("CONFLICT");
    }
}
