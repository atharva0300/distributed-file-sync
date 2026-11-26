package com.filesync.sync.controller;

import com.filesync.common.response.ApiResponse;
import com.filesync.security.UserPrincipal;
import com.filesync.sync.dto.QueueSyncOperationRequest;
import com.filesync.sync.dto.SyncOperationResponse;
import com.filesync.sync.service.SyncService;
import com.filesync.notification.SyncNotificationService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import java.util.List;

@RestController
@RequestMapping("/api/sync")
@RequiredArgsConstructor
public class SyncController {

    private final SyncService syncService;
    private final SyncNotificationService syncNotificationService;

    @GetMapping(value = "/events", produces = org.springframework.http.MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter subscribeToEvents(@AuthenticationPrincipal UserPrincipal principal) {
        return syncNotificationService.subscribe(principal.getId());
    }

    @PostMapping("/operations")
    public ResponseEntity<ApiResponse<SyncOperationResponse>> queueOperation(
            @AuthenticationPrincipal UserPrincipal principal,
            @Valid @RequestBody QueueSyncOperationRequest request) {
        SyncOperationResponse response = syncService.queueOperation(principal.getId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(response));
    }

    @GetMapping("/operations/{id}")
    public ResponseEntity<ApiResponse<SyncOperationResponse>> getOperation(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable Long id) {
        return ResponseEntity.ok(ApiResponse.success(syncService.getOperation(principal.getId(), id)));
    }

}
