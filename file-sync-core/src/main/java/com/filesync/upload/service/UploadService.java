package com.filesync.upload.service;

import com.filesync.chunk.entity.Chunk;
import com.filesync.chunk.entity.ChunkStatus;
import com.filesync.chunk.repository.ChunkRepository;
import com.filesync.chunk.service.ChunkReferenceGuard;
import com.filesync.chunking.ChunkingStrategyFactory;
import com.filesync.storage.ChunkObjectStore;
import com.filesync.common.exception.NotFoundException;
import com.filesync.common.exception.SyncConflictException;
import com.filesync.common.util.HashUtil;
import com.filesync.device.entity.Device;
import com.filesync.device.repository.DeviceRepository;
import com.filesync.file.entity.FileEntry;
import com.filesync.file.repository.FileRepository;
import com.filesync.upload.dto.ChunkUploadTarget;
import com.filesync.upload.dto.UploadInitResponse;
import com.filesync.upload.dto.DeltaRequest;
import com.filesync.upload.entity.UploadSession;
import com.filesync.upload.entity.UploadSessionChunk;
import com.filesync.upload.entity.UploadSessionStatus;
import com.filesync.upload.repository.UploadSessionChunkRepository;
import com.filesync.upload.repository.UploadSessionRepository;
import com.filesync.version.entity.FileVersion;
import com.filesync.version.entity.FileVersionChunk;
import com.filesync.version.repository.FileVersionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import com.filesync.notification.SyncEvent;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class UploadService {

    /** Content-defined chunking is the only supported chunking algorithm. */
    static final String CHUNKING_ALGORITHM = "CDC";

    private final UploadSessionRepository sessionRepository;
    private final UploadSessionChunkRepository sessionChunkRepository;
    private final ChunkRepository chunkRepository;
    private final ChunkObjectStore objectStore;
    private final FileRepository fileRepository;
    private final DeviceRepository deviceRepository;
    private final FileVersionRepository versionRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final TransactionTemplate transactionTemplate;
    private final CandidateValidator candidateValidator;
    private final ChunkingStrategyFactory chunkingStrategyFactory;
    private final ChunkReferenceGuard chunkReferenceGuard;

    @Value("${app.upload.max-file-size:10737418240}") // Default 10GB
    private long maxFileSize;

    /**
     * Files up to this size are additionally verified against the client-declared whole-file SHA-256
     * by re-reading their chunks. Larger files are not re-read: every chunk was already verified
     * (SHA-256) at ingest, and the server checks chunk count, contiguity and total size, so re-reading
     * gigabytes over the network at completion adds I/O but no extra protection for other users.
     * The uploading client computed the file hash and downloading clients can re-verify it. 0 disables.
     */
    @Value("${app.upload.full-hash-verify-max-bytes:67108864}") // Default 64 MiB
    private long fullHashVerifyMaxBytes;

    @Value("${app.upload.presign-ttl-minutes:15}")
    private long presignTtlMinutes;

    @Value("${app.upload.max-concurrent-sessions:5}")
    private int maxConcurrentSessions;

    // ──────────────────────────────────────────────────────────────────────────
    // initUpload
    // ──────────────────────────────────────────────────────────────────────────

    @Transactional
    public UploadInitResponse initUpload(Long userId, Long fileId, Long deviceId, Integer baseVersion, Long expectedSize, String expectedHash) {
        // Validate expectedSize >= 0 (zero-byte files are allowed)
        if (expectedSize == null || expectedSize < 0) {
            throw new IllegalArgumentException("expectedFileSize must be >= 0");
        }
        if (expectedSize > maxFileSize) {
            throw new IllegalArgumentException("expectedFileSize exceeds maximum allowed size of " + maxFileSize + " bytes");
        }
        // Validate expectedHash is SHA-256 hex
        if (expectedHash == null || !expectedHash.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("expectedFileHash must be a 64-char lowercase SHA-256 hex string");
        }

        FileEntry file = fileRepository.findByIdAndUserId(fileId, userId)
                .orElseThrow(() -> new NotFoundException("File not found"));
        Device device = deviceRepository.findByIdAndUserId(deviceId, userId)
                .orElseThrow(() -> new NotFoundException("Device not found"));

        if (file.getCurrentVersion() > 0 && baseVersion == null) {
            throw new IllegalArgumentException("baseVersion is required for existing files");
        }
        if (baseVersion != null && baseVersion != file.getCurrentVersion()) {
            throw new SyncConflictException(fileId, baseVersion, file.getCurrentVersion());
        }

        long activeSessions = sessionRepository.countByUserIdAndStatusIn(userId,
                List.of(UploadSessionStatus.INITIATED, UploadSessionStatus.UPLOADING, UploadSessionStatus.FINALIZING));
        if (activeSessions >= maxConcurrentSessions) {
            throw new com.filesync.common.exception.ConflictException("Maximum concurrent upload sessions (" + maxConcurrentSessions + ") exceeded.");
        }

        String chunkingAlgorithm = CHUNKING_ALGORITHM;

        UploadSession session = new UploadSession(
                file, device, baseVersion,
                file.getCurrentVersion() + 1,
                expectedSize, expectedHash,
                (long) chunkingStrategyFactory.getTargetSize(),
                LocalDateTime.now().plusHours(24),
                chunkingAlgorithm);
        sessionRepository.save(session);

        log.info("UPLOAD_SESSION_INITIATED: sessionId={}, userId={}, fileId={}, expectedSize={}, chunkingAlgorithm={}",
                session.getId(), userId, fileId, expectedSize, chunkingAlgorithm);
        return new UploadInitResponse(session.getId(), (long) chunkingStrategyFactory.getTargetSize(), chunkingAlgorithm);
    }

    // ──────────────────────────────────────────────────────────────────────────
    // presignChunk / confirmChunk — direct client-to-S3 transfer
    //
    // Chunk bytes never pass through the services. The flow per chunk is:
    //   1. presignChunk: validate session + declared size, register the chunk as STAGING (the DB
    //      unique constraint makes concurrent registrations safe) and return a presigned S3 PUT
    //      that S3 only accepts if the body is exactly `size` bytes with SHA-256 == `hash`
    //      (x-amz-checksum-sha256 is part of the signature).
    //   2. The client PUTs the bytes straight to S3.
    //   3. confirmChunk: HEAD the object and require matching size and SHA-256 BEFORE the chunk is
    //      promoted STAGING→ACTIVE and mapped into the session. A chunk that was never confirmed
    //      stays STAGING and is reclaimed by garbage collection.
    //
    // Each chunk must be in [minSize..maxSize]; only the final chunk may be smaller than minSize.
    // Total size is validated at completeUpload.
    // ──────────────────────────────────────────────────────────────────────────

    public ChunkUploadTarget presignChunk(Long userId, Long sessionId, int chunkIndex, String hash, long size) {
        validateChunkArgs(chunkIndex, hash, size);

        boolean isLastChunk = transactionTemplate.execute(status -> {
            UploadSession s = loadActiveSessionForUpdate(userId, sessionId);
            Integer totalChunks = s.getTotalChunks();
            boolean last = false;
            if (totalChunks != null) {
                if (s.getExpectedFileSize() > 0 && chunkIndex >= totalChunks) {
                    throw new IllegalArgumentException(
                        "chunkIndex " + chunkIndex + " out of range: session expects " + totalChunks + " chunks");
                }
                last = (chunkIndex == totalChunks - 1);
            }
            if (s.getStatus() == UploadSessionStatus.INITIATED) {
                s.setStatus(UploadSessionStatus.UPLOADING);
                sessionRepository.save(s);
            }
            return last;
        });

        int maxSize = chunkingStrategyFactory.getMaxSize();
        int minSize = chunkingStrategyFactory.getMinSize();
        if (size > maxSize) {
            throw new IllegalArgumentException(
                "Chunk (index " + chunkIndex + ") size " + size + " exceeds maximum chunk size " + maxSize);
        }
        if (size < minSize && !isLastChunk) {
            throw new IllegalArgumentException(
                "Chunk (index " + chunkIndex + ") size " + size
                + " is below minimum chunk size " + minSize + " and is not the final chunk");
        }

        transactionTemplate.executeWithoutResult(status ->
                chunkRepository.insertAsStaging(hash, size, "staging/" + hash));
        Chunk existing = chunkRepository.findByHash(hash)
                .orElseThrow(() -> new IllegalStateException("Chunk not found after insert: " + hash));
        if (existing.getSize() != size) {
            throw new IllegalArgumentException(
                "Chunk size mismatch: server has " + existing.getSize() + " but client declares " + size);
        }
        if (existing.getStatus() == ChunkStatus.DELETING) {
            throw new com.filesync.common.exception.ConflictException(
                "Chunk is being garbage collected. Please retry this chunk upload.");
        }
        if (existing.getStatus() == ChunkStatus.ACTIVE) {
            // Already stored (deduplicated): no bytes need to move.
            linkExistingChunk(userId, sessionId, chunkIndex, hash, size);
            return ChunkUploadTarget.stored();
        }

        var presigned = objectStore.presignUpload(hash, size, presignTtl());
        log.debug("CHUNK_PRESIGNED: sessionId={}, chunkIndex={}, hash={}, size={}", sessionId, chunkIndex, hash, size);
        return new ChunkUploadTarget(false, presigned.url(), presigned.headers());
    }

    public void confirmChunk(Long userId, Long sessionId, int chunkIndex, String hash, long size) {
        validateChunkArgs(chunkIndex, hash, size);

        transactionTemplate.executeWithoutResult(status -> loadActiveSessionForUpdate(userId, sessionId));

        var stored = objectStore.head(hash).orElseThrow(() ->
                new IllegalArgumentException("Chunk " + hash + " has not been uploaded to storage"));
        if (stored.size() != size) {
            throw new IllegalArgumentException(
                "Stored chunk size " + stored.size() + " does not match declared size " + size);
        }
        // S3 records the checksum it enforced on upload. A store that does not report one is verified
        // by reading the object back (a chunk is at most the maximum chunk size).
        String actualHash = stored.sha256Hex() != null ? stored.sha256Hex() : hashStoredChunk(hash);
        if (!hash.equalsIgnoreCase(actualHash)) {
            log.error("CHUNK_CHECKSUM_MISMATCH: sessionId={}, chunkIndex={}, hash={}, stored={}",
                    sessionId, chunkIndex, hash, actualHash);
            throw new IllegalArgumentException("Stored chunk checksum does not match " + hash);
        }

        final String storageKey = objectStore.keyFor(hash);
        transactionTemplate.executeWithoutResult(status -> {
            Chunk chunk = chunkRepository.findByHashForUpdate(hash)
                    .orElseThrow(() -> new IllegalStateException("Chunk was not presigned: " + hash));
            if (chunk.getSize() != size) {
                throw new IllegalStateException(
                    "Chunk size mismatch: DB has " + chunk.getSize() + " but client declares " + size);
            }
            if (chunk.getStatus() == ChunkStatus.STAGING) {
                chunk.setStorageKey(storageKey);
                chunk.setStatus(ChunkStatus.ACTIVE);
                chunkRepository.save(chunk);
                log.debug("CHUNK_ACTIVATED: hash={}, storageKey={}", hash, storageKey);
            } else if (chunk.getStatus() == ChunkStatus.DELETING) {
                throw new com.filesync.common.exception.ConflictException(
                    "Chunk is being garbage collected. Please retry this chunk upload.");
            }

            UploadSession currentSession = loadActiveSessionForUpdate(userId, sessionId);
            Optional<UploadSessionChunk> mapped = sessionChunkRepository
                    .findByUploadSessionIdAndChunkIndex(sessionId, chunkIndex);
            if (mapped.isPresent()) {
                UploadSessionChunk m = mapped.get();
                if (m.getChunk().getId().equals(chunk.getId()) && m.getChunkSize() == size) {
                    return; // idempotent retry
                }
                throw new com.filesync.common.exception.ConflictException(
                    "Chunk index " + chunkIndex + " already uploaded with different content");
            }
            UploadSessionChunk sc = new UploadSessionChunk(currentSession, chunkIndex, chunk, size);
            sc.setStatus("UPLOADED");
            sessionChunkRepository.save(sc);
            log.debug("UPLOAD_CHUNK_ACCEPTED: sessionId={}, chunkIndex={}, hash={}", sessionId, chunkIndex, hash);
        });
    }

    private String hashStoredChunk(String hash) {
        try (InputStream in = objectStore.read(hash)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                digest.update(buf, 0, n);
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (java.io.IOException | java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("Could not verify stored chunk " + hash, e);
        }
    }

    private UploadSession loadActiveSessionForUpdate(Long userId, Long sessionId) {
        UploadSession s = sessionRepository.findByIdForUpdate(sessionId)
                .orElseThrow(() -> new NotFoundException("Session not found"));
        if (!s.getFile().getUser().getId().equals(userId)) {
            throw new com.filesync.common.exception.ForbiddenException("Unauthorized session access");
        }
        if (s.getStatus() != UploadSessionStatus.INITIATED && s.getStatus() != UploadSessionStatus.UPLOADING) {
            throw new IllegalStateException("Session is not active: " + s.getStatus());
        }
        if (s.getExpiresAt().isBefore(LocalDateTime.now())) {
            throw new IllegalStateException("Session is expired");
        }
        return s;
    }

    private static void validateChunkArgs(int chunkIndex, String hash, long size) {
        if (chunkIndex < 0) {
            throw new IllegalArgumentException("chunkIndex must be >= 0");
        }
        if (hash == null || !hash.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("chunkHash must be a 64-char lowercase SHA-256 hex string");
        }
        if (size <= 0) {
            throw new IllegalArgumentException("Chunk size must be > 0");
        }
    }

    private java.time.Duration presignTtl() {
        return java.time.Duration.ofMinutes(presignTtlMinutes);
    }

    // ──────────────────────────────────────────────────────────────────────────
    // linkExistingChunk
    //
    // CDC delta sync (computeDelta) tells the client which chunk hashes are
    // MISSING on the server; every other index in the file's manifest already
    // matches a chunk the server has (from this file's previous version, or from
    // dedup against a completely different file). Those indices still need an
    // UploadSessionChunk row before completeUpload() will accept the session
    // (CandidateValidator requires every index 0..N-1 to be present) — but the
    // client should never have to re-transmit bytes it knows the server already
    // has, or delta sync saves nothing.
    //
    // This endpoint is the safe replacement for the old confirmChunk() flow.
    // Unlike that one, it NEVER creates a chunk record from a client-asserted
    // hash/size — it only links an index to a chunk the server can itself prove
    // is already ACTIVE (locked FOR UPDATE, same as uploadChunk's dedup path).
    // If no such chunk exists yet, the client must fall back to uploadChunk()
    // and actually send the bytes.
    // ──────────────────────────────────────────────────────────────────────────

    public void linkExistingChunk(Long userId, Long sessionId, int chunkIndex, String clientHash, long expectedSize) {
        if (chunkIndex < 0) throw new IllegalArgumentException("chunkIndex must be >= 0");
        if (clientHash == null || !clientHash.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("chunkHash must be a 64-char lowercase SHA-256 hex string");
        }
        if (expectedSize <= 0) throw new IllegalArgumentException("Chunk size must be > 0");

        transactionTemplate.executeWithoutResult(status -> {
            UploadSession currentSession = sessionRepository.findByIdForUpdate(sessionId)
                    .orElseThrow(() -> new NotFoundException("Session not found"));
            if (!currentSession.getFile().getUser().getId().equals(userId)) {
                throw new com.filesync.common.exception.ForbiddenException("Unauthorized session access");
            }
            if (currentSession.getStatus() != UploadSessionStatus.INITIATED
                    && currentSession.getStatus() != UploadSessionStatus.UPLOADING) {
                throw new IllegalStateException("Session is no longer active: " + currentSession.getStatus());
            }

            // Proof the content is already durably stored — never trust the client's say-so.
            Chunk chunk = chunkRepository.findByHashForUpdate(clientHash)
                    .orElseThrow(() -> new NotFoundException(
                            "No existing chunk with hash " + clientHash + " — upload it with uploadChunk() instead"));
            if (chunk.getStatus() != ChunkStatus.ACTIVE) {
                throw new com.filesync.common.exception.ConflictException(
                        "Chunk " + clientHash + " is not ACTIVE (status=" + chunk.getStatus()
                                + ") — upload it with uploadChunk() instead");
            }
            if (chunk.getSize() != expectedSize) {
                throw new IllegalArgumentException(
                        "Chunk size mismatch: server has " + chunk.getSize() + " but client claims " + expectedSize);
            }

            Optional<UploadSessionChunk> existing = sessionChunkRepository
                    .findByUploadSessionIdAndChunkIndex(sessionId, chunkIndex);
            if (existing.isPresent()) {
                UploadSessionChunk existingChunk = existing.get();
                if (existingChunk.getChunk().getId().equals(chunk.getId())
                        && existingChunk.getChunkSize() == expectedSize) {
                    log.debug("UPLOAD_CHUNK_LINK_IDEMPOTENT: sessionId={}, chunkIndex={}", sessionId, chunkIndex);
                    return;
                }
                throw new com.filesync.common.exception.ConflictException(
                        "Chunk index " + chunkIndex + " already uploaded with different content");
            }

            UploadSessionChunk sessionChunk = new UploadSessionChunk(currentSession, chunkIndex, chunk, expectedSize);
            sessionChunk.setStatus("UPLOADED");
            sessionChunkRepository.save(sessionChunk);
            log.debug("UPLOAD_CHUNK_LINKED: sessionId={}, chunkIndex={}, hash={}", sessionId, chunkIndex, clientHash);
        });
    }

    // ──────────────────────────────────────────────────────────────────────────
    // completeUpload
    // ──────────────────────────────────────────────────────────────────────────

    public FileVersion completeUpload(Long userId, Long sessionId, Runnable leaseVerifier) {
        record ManifestInfo(Long chunkSize, String chunkingAlgorithm, Integer baseVersion, Long expectedFileSize,
                            String expectedFileHash, Long fileId, FileVersion existingVersion) {}

        ManifestInfo manifest = transactionTemplate.execute(status -> {
            UploadSession session = sessionRepository.findByIdForUpdate(sessionId)
                    .orElseThrow(() -> new NotFoundException("Session not found: " + sessionId));

            if (!session.getFile().getUser().getId().equals(userId)) {
                throw new com.filesync.common.exception.ForbiddenException("Unauthorized session access");
            }

            if (session.getStatus() == UploadSessionStatus.COMPLETED) {
                log.info("UPLOAD_COMPLETE_IDEMPOTENT: sessionId={}", sessionId);
                FileVersion existing = versionRepository.findByUploadSessionId(sessionId).orElse(null);
                return new ManifestInfo(null, null, null, null, null, null, existing);
            }

            if (session.getStatus() == UploadSessionStatus.ABORTED
                    || session.getStatus() == UploadSessionStatus.EXPIRED) {
                throw new IllegalStateException(
                    "Cannot complete session in terminal state: " + session.getStatus());
            }

            if (session.getStatus() != UploadSessionStatus.INITIATED
                    && session.getStatus() != UploadSessionStatus.UPLOADING) {
                throw new IllegalStateException(
                    "Session is in unexpected state: " + session.getStatus() + ". Another completion may be in progress.");
            }

            int updated = sessionRepository.transitionStatus(
                    sessionId, UploadSessionStatus.FINALIZING,
                    List.of(UploadSessionStatus.INITIATED, UploadSessionStatus.UPLOADING));
            if (updated == 0) {
                UploadSession reloaded = sessionRepository.findById(sessionId).orElseThrow();
                if (reloaded.getStatus() == UploadSessionStatus.COMPLETED) {
                    FileVersion existing = versionRepository.findByUploadSessionId(sessionId).orElse(null);
                    return new ManifestInfo(null, null, null, null, null, null, existing);
                }
                throw new IllegalStateException(
                    "Failed to transition session to FINALIZING; current state: " + reloaded.getStatus());
            }

            log.info("UPLOAD_SESSION_FINALIZING: sessionId={}", sessionId);
            return new ManifestInfo(
                    session.getChunkSize(),
                    session.getChunkingAlgorithm(),
                    session.getBaseVersion(),
                    session.getExpectedFileSize(),
                    session.getExpectedFileHash(),
                    session.getFile().getId(),
                    null);
        });

        if (manifest.existingVersion() != null) {
            return manifest.existingVersion();
        }

        // ── Phase B: Validate candidate chunks + verify full hash (outside TX) ─
        List<UploadSessionChunk> sessionChunks = sessionChunkRepository
                .findByUploadSessionIdOrderByChunkIndexAsc(sessionId);
        UploadSession sessionForValidation = sessionRepository.findById(sessionId).orElseThrow();

        record ValidChunk(long chunkId, String chunkHash, int chunkIndex, long chunkSize) {}
        List<ValidChunk> validatedChunks;

        try {
            List<FileVersionChunk> validated = candidateValidator.validate(sessionForValidation, sessionChunks);
            validatedChunks = validated.stream()
                    .map(fvc -> new ValidChunk(
                            fvc.getChunk().getId(),
                            fvc.getChunk().getHash(),
                            fvc.getChunkIndex(),
                            fvc.getChunkSize()))
                    .toList();
        } catch (Exception e) {
            restoreFinalizingToUploading(sessionId, "Candidate validation failed: " + e.getMessage());
            throw new IllegalStateException("Candidate validation failed: " + e.getMessage(), e);
        }

        // Full-file SHA-256 verification from storage for small files (outside transaction); see fullHashVerifyMaxBytes.
        if (manifest.expectedFileSize() == 0) {
            String emptyHash = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
            if (!emptyHash.equalsIgnoreCase(manifest.expectedFileHash())) {
                restoreFinalizingToUploading(sessionId, "Empty file hash mismatch");
                throw new IllegalArgumentException("Full file hash mismatch");
            }
        } else if (!validatedChunks.isEmpty() && manifest.expectedFileSize() <= fullHashVerifyMaxBytes) {
            try {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                long totalSize = 0;
                for (ValidChunk vc : validatedChunks) {
                    try (InputStream is = objectStore.read(vc.chunkHash())) {
                        byte[] buffer = new byte[8192];
                        int read;
                        while ((read = is.read(buffer)) != -1) {
                            digest.update(buffer, 0, read);
                            totalSize += read;
                        }
                    }
                }
                String calculatedHash = java.util.HexFormat.of().formatHex(digest.digest());

                if (!calculatedHash.equalsIgnoreCase(manifest.expectedFileHash())) {
                    restoreFinalizingToUploading(sessionId,
                        "Full file hash mismatch. Expected: " + manifest.expectedFileHash()
                                + " Calculated: " + calculatedHash);
                    throw new IllegalArgumentException("Full file hash mismatch");
                }
                if (totalSize != manifest.expectedFileSize()) {
                    restoreFinalizingToUploading(sessionId,
                        "Total size mismatch. Expected: " + manifest.expectedFileSize() + " Got: " + totalSize);
                    throw new IllegalArgumentException("Total file size mismatch");
                }
            } catch (IllegalArgumentException e) {
                throw e;
            } catch (Exception e) {
                restoreFinalizingToUploading(sessionId, "Hash verification error: " + e.getMessage());
                throw new RuntimeException("Failed to verify file hash: " + e.getMessage(), e);
            }
        }

        // ── Phase C: Atomic OCC commit ──────────────────────────────────────
        final List<ValidChunk> chunksToCommit = validatedChunks;
        final String chunkingAlgorithm = manifest.chunkingAlgorithm();
        try {
            return transactionTemplate.execute(status -> {
                if (leaseVerifier != null) leaseVerifier.run();
                UploadSession currentSession = sessionRepository.findByIdForUpdate(sessionId).orElseThrow();

                if (currentSession.getStatus() == UploadSessionStatus.COMPLETED) {
                    log.info("UPLOAD_COMPLETE_IDEMPOTENT_PHASE_C: sessionId={}", sessionId);
                    return versionRepository.findByUploadSessionId(sessionId).orElse(null);
                }

                if (currentSession.getStatus() != UploadSessionStatus.FINALIZING) {
                    throw new IllegalStateException(
                        "Session is no longer in FINALIZING state: " + currentSession.getStatus());
                }

                FileEntry file = fileRepository.findByIdAndUserIdForUpdate(
                                currentSession.getFile().getId(), userId)
                        .orElseThrow(() -> new NotFoundException("File not found"));

                if (currentSession.getBaseVersion() != null
                        && !currentSession.getBaseVersion().equals(file.getCurrentVersion())) {
                    log.warn("UPLOAD_OCC_CONFLICT: sessionId={}, expectedBase={}, serverVersion={}",
                            sessionId, currentSession.getBaseVersion(), file.getCurrentVersion());
                    throw new SyncConflictException(
                            file.getId(), currentSession.getBaseVersion(), file.getCurrentVersion());
                }

                // Create FileVersion with chunking algorithm recorded
                // Share-lock the chunks and require them ACTIVE before referencing them (see ChunkReferenceGuard).
                chunkReferenceGuard.lockAndVerifyActive(chunksToCommit.stream().map(ValidChunk::chunkId).toList());

                FileVersion newVersion = new FileVersion(
                        file, currentSession.getTargetVersion(),
                        currentSession.getExpectedFileHash(), currentSession.getExpectedFileSize(),
                        currentSession.getDevice(), "UPLOAD", sessionId,
                        chunkingAlgorithm != null ? chunkingAlgorithm : "CDC");
                versionRepository.save(newVersion);

                for (var vc : chunksToCommit) {
                    Chunk chunkRef = chunkRepository.getReferenceById(vc.chunkId());
                    FileVersionChunk fvc = new FileVersionChunk(newVersion, vc.chunkIndex(), chunkRef, vc.chunkSize());
                    newVersion.getChunks().add(fvc);
                }

                file.setCurrentVersion(currentSession.getTargetVersion());
                file.setCurrentVersionId(newVersion);
                file.setFileHash(currentSession.getExpectedFileHash());
                file.setFileSize(currentSession.getExpectedFileSize());
                fileRepository.save(file);

                int completed = sessionRepository.transitionStatus(
                        sessionId, UploadSessionStatus.COMPLETED,
                        List.of(UploadSessionStatus.FINALIZING));
                if (completed == 0) {
                    throw new IllegalStateException("Failed to transition session to COMPLETED");
                }

                log.info("UPLOAD_SESSION_COMPLETED: sessionId={}, fileId={}, version={}, algorithm={}",
                        sessionId, file.getId(), currentSession.getTargetVersion(), chunkingAlgorithm);

                // Delivered by SyncEventDispatcher only if this transaction commits.
                eventPublisher.publishEvent(
                        SyncEvent.fileUpdated(userId, file.getId(), file.getName(), file.getCurrentVersion()));
                return newVersion;
            });
        } catch (SyncConflictException occ) {
            restoreFinalizingToUploading(sessionId,
                "OCC conflict: client base=" + occ.getClientBaseVersion()
                        + " server=" + occ.getServerCurrentVersion());
            throw occ;
        } catch (com.filesync.common.exception.ConflictException unavailable) {
            restoreFinalizingToUploading(sessionId, "Chunk unavailable: " + unavailable.getMessage());
            throw unavailable;
        }
    }

    private void restoreFinalizingToUploading(Long sessionId, String reason) {
        try {
            transactionTemplate.executeWithoutResult(s -> {
                int updated = sessionRepository.transitionStatus(
                        sessionId, UploadSessionStatus.UPLOADING,
                        List.of(UploadSessionStatus.FINALIZING));
                if (updated > 0) {
                    log.warn("UPLOAD_SESSION_FINALIZATION_FAILED: sessionId={}, restored to UPLOADING, reason={}",
                            sessionId, reason);
                }
            });
        } catch (Exception ex) {
            log.error("UPLOAD_SESSION_RESTORE_FAILED: sessionId={}", sessionId, ex);
        }
    }

    @Transactional
    public void recoverStuckFinalizingSessions() {
        LocalDateTime cutoff = LocalDateTime.now().minusHours(1);
        List<UploadSession> stuck = sessionRepository.findStuckFinalizingSessions(cutoff);
        for (UploadSession s : stuck) {
            int updated = sessionRepository.transitionStatus(
                    s.getId(), UploadSessionStatus.UPLOADING,
                    List.of(UploadSessionStatus.FINALIZING));
            if (updated > 0) {
                log.warn("UPLOAD_SESSION_STUCK_FINALIZING_RECOVERED: sessionId={}", s.getId());
            }
        }
    }

    @Transactional
    public void expireOldSessions() {
        int expiredCount = sessionRepository.expireOldSessions();
        if (expiredCount > 0) {
            log.info("UPLOAD_SESSION_EXPIRED_BATCH: count={}", expiredCount);
        }
    }

    @Transactional
    public void cleanupTerminalSessions() {
        LocalDateTime cutoff = LocalDateTime.now().minusDays(7);
        int deletedCount = sessionRepository.deleteTerminalSessionsOlderThan(cutoff);
        if (deletedCount > 0) {
            log.info("UPLOAD_SESSION_CLEANUP: deletedCount={}, olderThan={}", deletedCount, cutoff);
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Delta
    //
    // CDC-aware delta computation:
    //   Old (FIXED): compares by chunkIndex — serverChunkMap.get(entry.chunkIndex())
    //   New (CDC):   compares by hash identity — missingHashes = clientHashes - serverHashes
    //
    // The response changes from List<Integer> (missing indices) to List<String> (missing hashes).
    // This is a semantic breaking change in the API but is required for correctness: with CDC,
    // the same content at a different position has the same hash and does NOT need re-uploading.
    // ──────────────────────────────────────────────────────────────────────────

    /**
     * Compute the set of chunk hashes that the client needs to upload.
     *
     * <p>For CDC sessions: delta is computed as a set difference on SHA-256 hashes.
     * A chunk that exists on the server (regardless of its old position) does NOT need
     * to be uploaded again — only truly new content is requested.</p>
     *
     * @param sessionId if non-null, records totalChunks on the session for getMissingChunks()
     * @return ordered list of SHA-256 hashes that the client must upload
     */
    @Transactional
    public List<String> computeDelta(Long userId, Long fileId, Long sessionId, Integer baseVersion,
                                     Long expectedFileSize, List<DeltaRequest.ChunkManifestEntry> clientManifest) {
        FileEntry file = fileRepository.findByIdAndUserId(fileId, userId)
                .orElseThrow(() -> new NotFoundException("File not found"));

        if (file.getCurrentVersion() > 0 && baseVersion == null) {
            throw new IllegalArgumentException("baseVersion is required for existing files");
        }
        if (baseVersion != null && !baseVersion.equals(file.getCurrentVersion())) {
            throw new SyncConflictException(fileId, baseVersion, file.getCurrentVersion());
        }

        // Validate chunk indices are contiguous from 0 and hashes are valid
        for (int i = 0; i < clientManifest.size(); i++) {
            DeltaRequest.ChunkManifestEntry entry = clientManifest.get(i);
            if (entry.chunkIndex() != i) {
                throw new IllegalArgumentException("Manifest chunks must be contiguous and ordered from 0");
            }
            if (entry.chunkHash() == null || !entry.chunkHash().matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("Invalid chunk hash at index " + i + ": " + entry.chunkHash());
            }
        }

        // Record totalChunks on the session if provided (enables getMissingChunks for CDC)
        if (sessionId != null && !clientManifest.isEmpty()) {
            sessionRepository.updateTotalChunks(sessionId, clientManifest.size());
        }

        // All chunks needed if no previous version
        if (file.getCurrentVersionId() == null) {
            return clientManifest.stream()
                    .map(DeltaRequest.ChunkManifestEntry::chunkHash)
                    .distinct()
                    .toList();
        }

        // Build the server's hash set from the current version
        Set<String> serverHashes = versionRepository.findChunkHashesByVersionId(file.getCurrentVersionId().getId())
                .stream()
                .map(String::toLowerCase)
                .collect(Collectors.toCollection(HashSet::new));

        // Delta = client hashes NOT present on server (hash-set identity, not index identity)
        // This is the CDC-correct approach: same content at a different position is reused.
        List<String> missingHashes = new ArrayList<>();
        Set<String> alreadyAdded = new HashSet<>();
        for (DeltaRequest.ChunkManifestEntry entry : clientManifest) {
            String hash = entry.chunkHash().toLowerCase();
            if (!serverHashes.contains(hash) && alreadyAdded.add(hash)) {
                missingHashes.add(hash);
            }
        }

        log.info("DELTA_COMPUTED: fileId={}, userId={}, clientChunks={}, serverChunks={}, missingChunks={}",
                fileId, userId, clientManifest.size(), serverHashes.size(), missingHashes.size());

        return missingHashes;
    }
}
