package com.filesync.upload.controller;

import com.filesync.common.response.ApiResponse;
import com.filesync.security.UserPrincipal;
import com.filesync.upload.dto.DeltaRequest;
import com.filesync.upload.service.UploadService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/upload")
@RequiredArgsConstructor
public class UploadController {

    private final UploadService uploadService;

    @PostMapping("/init")
    public ResponseEntity<ApiResponse<com.filesync.upload.dto.UploadInitResponse>> initUpload(
            @AuthenticationPrincipal UserPrincipal principal,
            @RequestParam Long fileId,
            @RequestParam Long deviceId,
            @RequestParam(required = false) Integer baseVersion,
            @RequestParam Long expectedSize,
            @RequestParam String expectedHash) {
        com.filesync.upload.dto.UploadInitResponse response = uploadService.initUpload(principal.getId(), fileId, deviceId, baseVersion, expectedSize, expectedHash);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(response));
    }

    /** Step 1 of a chunk upload: returns a presigned S3 PUT (or tells the client the chunk is already stored). */
    @PostMapping("/{sessionId}/chunks/{chunkIndex}/presign")
    public ResponseEntity<ApiResponse<com.filesync.upload.dto.ChunkUploadTarget>> presignChunk(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable Long sessionId,
            @PathVariable int chunkIndex,
            @RequestParam String clientHash,
            @RequestParam long size) {
        return ResponseEntity.ok(ApiResponse.success(
                uploadService.presignChunk(principal.getId(), sessionId, chunkIndex, clientHash, size)));
    }

    /** Step 3: after the client PUT the bytes to S3, verify them there and attach the chunk to the session. */
    @PostMapping("/{sessionId}/chunks/{chunkIndex}/confirm")
    public ResponseEntity<ApiResponse<Void>> confirmChunk(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable Long sessionId,
            @PathVariable int chunkIndex,
            @RequestParam String clientHash,
            @RequestParam long size) {
        uploadService.confirmChunk(principal.getId(), sessionId, chunkIndex, clientHash, size);
        return ResponseEntity.ok(ApiResponse.success(null));
    }

    @PostMapping("/{sessionId}/chunks/{chunkIndex}/link")
    public ResponseEntity<ApiResponse<Void>> linkExistingChunk(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable Long sessionId,
            @PathVariable int chunkIndex,
            @RequestParam String clientHash,
            @RequestParam long size) {
        uploadService.linkExistingChunk(principal.getId(), sessionId, chunkIndex, clientHash, size);
        return ResponseEntity.ok(ApiResponse.success(null));
    }

    @PostMapping("/delta")
    public ResponseEntity<ApiResponse<List<String>>> computeDelta(
            @AuthenticationPrincipal UserPrincipal principal,
            @RequestParam Long fileId,
            @jakarta.validation.Valid @RequestBody DeltaRequest request) {
        List<String> missingChunks = uploadService.computeDelta(
                principal.getId(), fileId, request.sessionId(), request.baseVersion(),
                request.expectedFileSize(), request.clientChunks());
        return ResponseEntity.ok(ApiResponse.success(missingChunks));
    }

    @GetMapping("/config")
    public ResponseEntity<ApiResponse<java.util.Map<String, Object>>> getConfig(
            @org.springframework.beans.factory.annotation.Autowired com.filesync.chunking.ChunkingStrategyFactory factory) {
        return ResponseEntity.ok(ApiResponse.success(java.util.Map.of(
                "chunkingMode", "CDC",
                "targetChunkSize", factory.getTargetSize(),
                "minChunkSize", factory.getMinSize(),
                "maxChunkSize", factory.getMaxSize(),
                "chunkSize", factory.getTargetSize() // for backward compatibility
        )));
    }
}
