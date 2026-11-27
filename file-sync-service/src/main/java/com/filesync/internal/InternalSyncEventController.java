package com.filesync.internal;

import com.filesync.notification.SyncEvent;
import com.filesync.notification.SyncNotificationService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Service-to-service endpoint (HMAC-authenticated, see InternalAuthFilter). The worker calls it after
 * it commits a change so the API can fan the hint out to the user's connected SSE clients.
 */
@RestController
@RequestMapping("/internal")
@RequiredArgsConstructor
public class InternalSyncEventController {

    private final SyncNotificationService notifications;

    @PostMapping("/sync-events")
    public ResponseEntity<Void> publish(@RequestBody SyncEvent event) {
        notifications.broadcast(event);
        return ResponseEntity.noContent().build();
    }
}
