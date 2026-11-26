package com.filesync.notification;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Push notification service: fans a file/sync event out to every browser tab or
 * device the user currently has connected, via Server-Sent Events.
 *
 * <p>The client never needs to send anything back over this channel — it only
 * learns "something changed, go re-fetch via REST" — so SSE (one-way,
 * plain-HTTP, auto-reconnecting) replaces what was previously a full
 * WebSocket/STOMP connection used in only one direction.
 *
 * <p>Events are delivered directly by {@link SyncEventDispatcher} to the SSE connections held
 * by this instance (single-instance deployment).
 *
 * <p>Binary data is NEVER sent over this channel — only notification metadata.
 */
@Slf4j
@Service
public class SyncNotificationService {

    private final ObjectMapper objectMapper;

    // One user can have several emitters (multiple tabs/devices connected at once).
    private final Map<Long, List<SseEmitter>> emittersByUserId = new ConcurrentHashMap<>();

    public SyncNotificationService(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public SseEmitter subscribe(Long userId) {
        SseEmitter emitter = new SseEmitter(0L); // no timeout; client reconnects on drop
        emittersByUserId.computeIfAbsent(userId, id -> new CopyOnWriteArrayList<>()).add(emitter);

        Runnable cleanup = () -> {
            List<SseEmitter> emitters = emittersByUserId.get(userId);
            if (emitters != null) {
                emitters.remove(emitter);
            }
        };
        emitter.onCompletion(cleanup::run);
        emitter.onTimeout(cleanup::run);
        emitter.onError(ex -> cleanup.run());

        try {
            emitter.send(SseEmitter.event().name("connected").data("ok"));
        } catch (IOException e) {
            cleanup.run();
        }
        return emitter;
    }

    /** Pushes the event to every SSE connection of its user on this instance. */
    public void broadcast(SyncEvent event) {
        Long userId = event.userId();
        List<SseEmitter> emitters = emittersByUserId.get(userId);
        if (emitters == null || emitters.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event().name("sync").data(event));
            } catch (IOException | IllegalStateException e) {
                emitters.remove(emitter);
            }
        }
        log.debug("SSE event sent to user {}: {}", userId, event.eventType());
    }
}
