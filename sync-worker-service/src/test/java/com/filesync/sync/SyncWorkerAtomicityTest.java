package com.filesync.sync;


import com.filesync.auth.entity.User;
import com.filesync.auth.repository.UserRepository;
import com.filesync.common.util.HashUtil;
import com.filesync.device.entity.DeviceType;
import com.filesync.device.entity.Device;
import com.filesync.device.repository.DeviceRepository;
import com.filesync.file.entity.FileEntry;
import com.filesync.file.repository.FileRepository;
import com.filesync.sync.entity.SyncOperation;
import com.filesync.sync.repository.SyncOperationRepository;
import com.filesync.worker.SyncWorker;
import com.filesync.upload.service.UploadService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;

/**
 * Tests for SyncWorker operation handling:
 *
 * An operation type other than UPLOAD → FAILED (not applied)
 */
@SpringBootTest(classes = com.filesync.worker.SyncWorkerApplication.class)
@ActiveProfiles("test")
class SyncWorkerAtomicityTest {

    @Autowired private UserRepository userRepository;
    @Autowired private DeviceRepository deviceRepository;
    @Autowired private UploadService uploadService;
    @Autowired private SyncWorker syncWorker;
    @Autowired private FileRepository fileRepository;
    @Autowired private SyncOperationRepository operationRepository;
    @Autowired private com.filesync.testsupport.InMemoryChunkObjectStore store;
    @Autowired private com.filesync.testsupport.ChunkUploader chunkUploader;

    private Long userId;
    private Long deviceId;
    private Long fileId;

    @BeforeEach
    void setUp() throws Exception {
        User user = userRepository.save(new User("sw-atomicity-" + System.nanoTime() + "@test.com", "password"));
        userId = user.getId();
        deviceId = deviceRepository.save(new Device(user, "TestDevice", DeviceType.DESKTOP, "tok-" + System.nanoTime())).getId();

        // Upload a file to create v1
        var file = new FileEntry(user, null, "atomicity-test-" + System.nanoTime() + ".txt", false);
        file = fileRepository.save(file);
        fileId = file.getId();

        byte[] data = "initial content".getBytes();
        String hash = HashUtil.sha256Hex(data);
        Map<String, byte[]> stored = new ConcurrentHashMap<>();

        Long sessionId = uploadService.initUpload(userId, fileId, deviceId, 0, (long) data.length, hash).sessionId();
        chunkUploader.uploadSingleChunk(userId, fileId, sessionId, 0, hash, data);
        uploadService.completeUpload(userId, sessionId, null);

        // Verify file is at v1
        assertThat(fileRepository.findById(fileId).orElseThrow().getCurrentVersion()).isEqualTo(1);
    }

    /**
     * UPLOAD is the only supported operation type: any other type is rejected and marked FAILED
     * without touching the file.
     */
    @Test
    void unsupportedOperationType_markedFailed_fileUnchanged() {
        String originalName = fileRepository.findById(fileId).orElseThrow().getName();

        SyncOperation op = new SyncOperation();
        op.setUser(fileRepository.findById(fileId).orElseThrow().getUser());
        op.setFile(fileRepository.findById(fileId).orElseThrow());
        op.setDevice(deviceRepository.findById(deviceId).orElseThrow());
        op.setOperationType("RENAME");
        op.setBaseVersion(1);
        op.setStatus("PENDING");
        op.setAvailableAt(java.time.LocalDateTime.now());
        op.setCreatedAt(java.time.LocalDateTime.now());
        op.setUpdatedAt(java.time.LocalDateTime.now());
        operationRepository.save(op);

        syncWorker.processPendingOperations();

        SyncOperation result = operationRepository.findById(op.getId()).orElseThrow();
        assertThat(result.getStatus()).isEqualTo("FAILED");
        assertThat(fileRepository.findById(fileId).orElseThrow().getName()).isEqualTo(originalName);
    }
}
