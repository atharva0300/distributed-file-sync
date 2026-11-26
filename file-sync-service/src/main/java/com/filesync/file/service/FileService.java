package com.filesync.file.service;

import com.filesync.auth.entity.User;
import com.filesync.auth.repository.UserRepository;
import com.filesync.common.exception.ConflictException;
import com.filesync.common.exception.ForbiddenException;
import com.filesync.common.exception.NotFoundException;
import com.filesync.common.exception.SyncConflictException;
import com.filesync.file.dto.*;
import com.filesync.file.entity.FileEntry;
import com.filesync.file.entity.SyncStatus;
import com.filesync.file.repository.FileRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class FileService {

    private final FileRepository fileRepository;
    private final UserRepository userRepository;
    private final com.filesync.upload.repository.UploadSessionRepository sessionRepository;

    // ──────────────────────────────────────────────────────────────────────────
    // File initialization (for new file upload)
    // ──────────────────────────────────────────────────────────────────────────

    @Transactional
    public FileResponse initUpload(Long userId, InitUploadRequest request) {
        validateName(request.fileName());
        User user = getUser(userId);
        FileEntry parent = resolveParent(userId, request.parentFolderId());

        // If an incomplete file exists with same name and no active session → reuse its slot
        java.util.Optional<FileEntry> existing = parent == null
                ? fileRepository.findByUserIdAndParentFolderIsNullAndNameAndDeletedFalse(userId, request.fileName())
                : fileRepository.findByUserIdAndParentFolderIdAndNameAndDeletedFalse(userId, parent.getId(), request.fileName());

        if (existing.isPresent() && !existing.get().isUploadComplete()) {
            boolean hasActiveSession = sessionRepository.existsByFileIdAndStatusIn(existing.get().getId(),
                    List.of(com.filesync.upload.entity.UploadSessionStatus.INITIATED,
                            com.filesync.upload.entity.UploadSessionStatus.UPLOADING,
                            com.filesync.upload.entity.UploadSessionStatus.FINALIZING));
            if (hasActiveSession) {
                throw new ConflictException("An active upload is already in progress for this file.");
            }
            // Safe to reuse — no active session
            fileRepository.delete(existing.get());
            fileRepository.flush();
        } else if (existing.isPresent() && existing.get().isUploadComplete()) {
            // Existing complete file — return it for the caller to use as an update upload
            log.info("FILE_EXISTS_RETURNING_FOR_UPDATE: userId={}, fileId={}", userId, existing.get().getId());
            return FileResponse.from(existing.get());
        }

        FileEntry file = new FileEntry(user, parent, request.fileName(), false);
        if (request.fileSize() != null) {
            file.setFileSize(request.fileSize());
        }
        try {
            fileRepository.saveAndFlush(file);
        } catch (DataIntegrityViolationException e) {
            throw new ConflictException("A file or folder named '" + request.fileName() + "' already exists here.");
        }

        log.info("FILE_UPLOAD_INIT: userId={}, fileId={}, name={}", userId, file.getId(), request.fileName());
        return FileResponse.from(file);
    }

    // ──────────────────────────────────────────────────────────────────────────
    // List / Get
    // ──────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<FileResponse> listFiles(Long userId, Long parentFolderId) {
        List<FileEntry> files = parentFolderId == null
                ? fileRepository.findByUserIdAndParentFolderIsNullAndDeletedFalse(userId)
                : fileRepository.findByUserIdAndParentFolderIdAndDeletedFalse(userId, parentFolderId);
        return files.stream().map(FileResponse::from).toList();
    }

    @Transactional(readOnly = true)
    public FileResponse getFile(Long userId, Long fileId) {
        return FileResponse.from(getFileAndVerifyOwnership(userId, fileId));
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Download manifest
    // ──────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public DownloadManifest getDownloadManifest(Long userId, Long fileId) {
        FileEntry file = getFileAndVerifyOwnership(userId, fileId);

        if (file.getCurrentVersionId() == null) {
            // Zero-byte file or no committed version yet
            return new DownloadManifest(file.getName(), file.getFileSize() != null ? file.getFileSize() : 0L, List.of(), List.of());
        }

        var chunks = file.getCurrentVersionId().getChunks();
        if (chunks.isEmpty()) {
            // Zero-byte file with a committed version
            return new DownloadManifest(file.getName(), file.getFileSize() != null ? file.getFileSize() : 0L, List.of(), List.of());
        }

        // Sort by chunkIndex to ensure proper order
        var sortedChunks = chunks.stream()
                .sorted(java.util.Comparator.comparingInt(c -> c.getChunkIndex()))
                .toList();

        List<String> chunkHashes = sortedChunks.stream()
                .map(chunk -> chunk.getChunk().getHash())
                .toList();

        List<DownloadManifest.ChunkInfo> chunkInfos = sortedChunks.stream()
                .map(chunk -> new DownloadManifest.ChunkInfo(chunk.getChunk().getHash(), chunk.getChunkSize()))
                .toList();

        return new DownloadManifest(
                encodeFilenameForContentDisposition(file.getName()),
                file.getFileSize(),
                chunkHashes,
                chunkInfos);
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Package-accessible helpers
    // ──────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public FileEntry getFileAndVerifyOwnership(Long userId, Long fileId) {
        return fileRepository.findByIdAndUserIdAndDeletedFalse(fileId, userId)
                .orElseThrow(() -> new NotFoundException("File not found: " + fileId));
    }

    @Transactional
    public void save(FileEntry file) {
        fileRepository.save(file);
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Private helpers
    // ──────────────────────────────────────────────────────────────────────────

    private User getUser(Long userId) {
        return userRepository.findById(userId)
                .orElseThrow(() -> new NotFoundException("User not found: " + userId));
    }

    private FileEntry resolveParent(Long userId, Long parentFolderId) {
        if (parentFolderId == null) return null;
        FileEntry parent = fileRepository.findByIdAndUserIdAndDeletedFalse(parentFolderId, userId)
                .orElseThrow(() -> new NotFoundException("Parent folder not found: " + parentFolderId));
        if (!parent.isFolder()) {
            throw new IllegalArgumentException("Target ID " + parentFolderId + " is not a folder");
        }
        return parent;
    }

    /**
     * Validates a filename/folder name for security and well-formedness.
     * Enforced at all entry points: createFolder, initUpload, rename.
     */
    public static void validateName(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Name must not be blank");
        }
        if (name.length() > 255) {
            throw new IllegalArgumentException("Name must not exceed 255 characters");
        }
        if (name.equals(".") || name.equals("..")) {
            throw new IllegalArgumentException("Name must not be '.' or '..'");
        }
        if (name.contains("/") || name.contains("\\")) {
            throw new IllegalArgumentException("Name must not contain path separators");
        }
        // Reject control characters
        for (char c : name.toCharArray()) {
            if (c < 32 || c == 127) {
                throw new IllegalArgumentException("Name contains invalid control character: " + (int) c);
            }
        }
    }

    /**
     * Safely encode filename for Content-Disposition header.
     * Prevents header injection via filename.
     */
    private static String encodeFilenameForContentDisposition(String name) {
        // Remove characters that are unsafe in Content-Disposition filename param
        return name.replaceAll("[\"\\\\]", "_");
    }
}
