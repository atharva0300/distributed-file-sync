package com.filesync.upload;

import com.filesync.auth.entity.User;
import com.filesync.auth.repository.UserRepository;
import com.filesync.chunk.entity.ChunkStatus;
import com.filesync.chunk.repository.ChunkRepository;
import com.filesync.common.util.HashUtil;
import com.filesync.device.entity.Device;
import com.filesync.device.entity.DeviceType;
import com.filesync.device.repository.DeviceRepository;
import com.filesync.file.entity.FileEntry;
import com.filesync.file.repository.FileRepository;
import com.filesync.testsupport.InMemoryChunkObjectStore;
import com.filesync.upload.dto.ChunkUploadTarget;
import com.filesync.upload.dto.DeltaRequest;
import com.filesync.upload.repository.UploadSessionChunkRepository;
import com.filesync.upload.service.UploadService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Chunk bytes go from the client straight to S3, so the services must not trust the client's word
 * that an upload happened: a chunk becomes ACTIVE (and part of a session) only after the object
 * store confirms the stored size and SHA-256.
 */
@SpringBootTest(classes = com.filesync.coretest.CoreTestApplication.class)
@ActiveProfiles("test")
class DirectUploadVerificationTest {

    @Autowired UploadService uploadService;
    @Autowired UserRepository userRepository;
    @Autowired DeviceRepository deviceRepository;
    @Autowired FileRepository fileRepository;
    @Autowired ChunkRepository chunkRepository;
    @Autowired UploadSessionChunkRepository sessionChunkRepository;
    @Autowired InMemoryChunkObjectStore store;

    private User user;
    private FileEntry file;
    private Long sessionId;
    private byte[] data;
    private String hash;

    @BeforeEach
    void setUp() {
        user = userRepository.save(new User("direct-" + UUID.randomUUID() + "@example.com", "pw"));
        Device device = deviceRepository.save(new Device(user, "d", DeviceType.DESKTOP, UUID.randomUUID().toString()));
        file = fileRepository.save(new FileEntry(user, null, "f-" + UUID.randomUUID(), false));
        data = ("direct upload " + UUID.randomUUID()).getBytes();
        hash = HashUtil.sha256Hex(data);
        sessionId = uploadService.initUpload(user.getId(), file.getId(), device.getId(), 0,
                (long) data.length, hash).sessionId();
        uploadService.computeDelta(user.getId(), file.getId(), sessionId, 0, (long) data.length,
                List.of(new DeltaRequest.ChunkManifestEntry(0, hash, (long) data.length)));
    }

    @Test
    void presignRegistersChunkAsStagingAndReturnsAnUploadTarget() {
        ChunkUploadTarget t = uploadService.presignChunk(user.getId(), sessionId, 0, hash, data.length);

        assertFalse(t.alreadyStored());
        assertNotNull(t.url());
        assertEquals(ChunkStatus.STAGING, chunkRepository.findByHash(hash).orElseThrow().getStatus());
        assertTrue(sessionChunkRepository.findByUploadSessionIdOrderByChunkIndexAsc(sessionId).isEmpty(),
                "nothing is attached to the session before the bytes are confirmed");
    }

    @Test
    void confirmActivatesChunkAndAttachesItWhenS3HoldsTheVerifiedBytes() {
        uploadService.presignChunk(user.getId(), sessionId, 0, hash, data.length);
        store.put(hash, data);

        uploadService.confirmChunk(user.getId(), sessionId, 0, hash, data.length);

        assertEquals(ChunkStatus.ACTIVE, chunkRepository.findByHash(hash).orElseThrow().getStatus());
        assertEquals(1, sessionChunkRepository.findByUploadSessionIdOrderByChunkIndexAsc(sessionId).size());
        // retrying the confirm is idempotent
        assertDoesNotThrow(() -> uploadService.confirmChunk(user.getId(), sessionId, 0, hash, data.length));
    }

    @Test
    void confirmWithoutAnUploadIsRejectedAndChunkStaysStaging() {
        uploadService.presignChunk(user.getId(), sessionId, 0, hash, data.length);

        assertThrows(IllegalArgumentException.class,
                () -> uploadService.confirmChunk(user.getId(), sessionId, 0, hash, data.length));

        assertEquals(ChunkStatus.STAGING, chunkRepository.findByHash(hash).orElseThrow().getStatus());
    }

    @Test
    void confirmRejectsAnObjectWhoseContentDoesNotMatchTheHash() {
        uploadService.presignChunk(user.getId(), sessionId, 0, hash, data.length);
        byte[] other = new byte[data.length];
        store.putUnchecked(hash, other);

        assertThrows(IllegalArgumentException.class,
                () -> uploadService.confirmChunk(user.getId(), sessionId, 0, hash, data.length));

        assertEquals(ChunkStatus.STAGING, chunkRepository.findByHash(hash).orElseThrow().getStatus());
        assertTrue(sessionChunkRepository.findByUploadSessionIdOrderByChunkIndexAsc(sessionId).isEmpty());
    }

    @Test
    void confirmRejectsADeclaredSizeThatDiffersFromTheStoredObject() {
        uploadService.presignChunk(user.getId(), sessionId, 0, hash, data.length);
        store.put(hash, data);

        assertThrows(IllegalArgumentException.class,
                () -> uploadService.confirmChunk(user.getId(), sessionId, 0, hash, data.length + 1));
    }

    @Test
    void storeRejectsABodyThatDoesNotMatchThePresignedChecksum() {
        assertThrows(IllegalArgumentException.class, () -> store.put(hash, new byte[data.length]));
        assertFalse(store.contains(hash));
    }

    @Test
    void presignOfAChunkThatIsAlreadyStoredLinksItWithoutUploading() {
        uploadService.presignChunk(user.getId(), sessionId, 0, hash, data.length);
        store.put(hash, data);
        uploadService.confirmChunk(user.getId(), sessionId, 0, hash, data.length);

        // a second session for the same content deduplicates
        Device d2 = deviceRepository.save(new Device(user, "d2", DeviceType.DESKTOP, UUID.randomUUID().toString()));
        FileEntry f2 = fileRepository.save(new FileEntry(user, null, "f2-" + UUID.randomUUID(), false));
        Long s2 = uploadService.initUpload(user.getId(), f2.getId(), d2.getId(), 0, (long) data.length, hash).sessionId();
        uploadService.computeDelta(user.getId(), f2.getId(), s2, 0, (long) data.length,
                List.of(new DeltaRequest.ChunkManifestEntry(0, hash, (long) data.length)));

        ChunkUploadTarget t = uploadService.presignChunk(user.getId(), s2, 0, hash, data.length);

        assertTrue(t.alreadyStored());
        assertEquals(1, sessionChunkRepository.findByUploadSessionIdOrderByChunkIndexAsc(s2).size());
    }

    @Test
    void anotherUserCannotPresignOrConfirmIntoMySession() {
        User other = userRepository.save(new User("other-" + UUID.randomUUID() + "@example.com", "pw"));
        assertThrows(com.filesync.common.exception.ForbiddenException.class,
                () -> uploadService.presignChunk(other.getId(), sessionId, 0, hash, data.length));
        assertThrows(com.filesync.common.exception.ForbiddenException.class,
                () -> uploadService.confirmChunk(other.getId(), sessionId, 0, hash, data.length));
    }

    @Test
    void whenTheStoreReportsNoChecksumTheObjectIsReadBackAndVerified() {
        store.setReportChecksums(false);
        try {
            uploadService.presignChunk(user.getId(), sessionId, 0, hash, data.length);
            store.putUnchecked(hash, new byte[data.length]); // wrong content, same size
            assertThrows(IllegalArgumentException.class,
                    () -> uploadService.confirmChunk(user.getId(), sessionId, 0, hash, data.length));
            assertEquals(ChunkStatus.STAGING, chunkRepository.findByHash(hash).orElseThrow().getStatus());

            store.put(hash, data);
            uploadService.confirmChunk(user.getId(), sessionId, 0, hash, data.length);
            assertEquals(ChunkStatus.ACTIVE, chunkRepository.findByHash(hash).orElseThrow().getStatus());
        } finally {
            store.setReportChecksums(true);
        }
    }
}
