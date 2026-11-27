package com.filesync.file.controller;

import com.filesync.common.response.ApiResponse;
import com.filesync.file.dto.*;
import com.filesync.file.entity.FileEntry;
import com.filesync.file.service.FileService;
import com.filesync.security.UserPrincipal;
import com.filesync.storage.ChunkObjectStore;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/files")
@RequiredArgsConstructor
public class FileController {

    private final FileService fileService;
    private final ChunkObjectStore objectStore;

    @org.springframework.beans.factory.annotation.Value("${app.upload.presign-ttl-minutes:15}")
    private long presignTtlMinutes;

    @PostMapping("/upload/init")
    public ResponseEntity<ApiResponse<FileResponse>> initUpload(
            @AuthenticationPrincipal UserPrincipal principal,
            @Valid @RequestBody InitUploadRequest request) {
        FileResponse response = fileService.initUpload(principal.getId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(response));
    }

    @GetMapping
    public ResponseEntity<ApiResponse<List<FileResponse>>> listFiles(
            @AuthenticationPrincipal UserPrincipal principal,
            @RequestParam(required = false) Long parentId) {
        List<FileResponse> files = fileService.listFiles(principal.getId(), parentId);
        return ResponseEntity.ok(ApiResponse.success(files));
    }

    @GetMapping("/{id}")
    public ResponseEntity<ApiResponse<FileResponse>> getFile(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable Long id) {
        FileResponse response = fileService.getFile(principal.getId(), id);
        return ResponseEntity.ok(ApiResponse.success(response));
    }

    /**
     * Returns the download plan for a file: its chunks in order, each with a short-lived presigned
     * S3 URL. The client fetches the chunks directly from S3, verifies each against its SHA-256 and
     * concatenates them; file bytes never pass through this service.
     */
    @GetMapping("/{id}/download")
    public ResponseEntity<ApiResponse<DownloadPlan>> downloadFile(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable Long id) {
        DownloadManifest manifest = fileService.getDownloadManifest(principal.getId(), id);
        java.time.Duration ttl = java.time.Duration.ofMinutes(presignTtlMinutes);
        List<DownloadPlan.Chunk> chunks = new java.util.ArrayList<>();
        int index = 0;
        for (DownloadManifest.ChunkInfo c : manifest.chunks()) {
            chunks.add(new DownloadPlan.Chunk(index++, c.hash(), c.size(), objectStore.presignDownload(c.hash(), ttl)));
        }
        return ResponseEntity.ok(ApiResponse.success(
                new DownloadPlan(manifest.fileName(), manifest.fileSize() == null ? 0L : manifest.fileSize(), chunks)));
    }
}
