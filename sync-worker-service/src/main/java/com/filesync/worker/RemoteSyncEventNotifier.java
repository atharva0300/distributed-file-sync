package com.filesync.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.filesync.client.InternalRequestSigner;
import com.filesync.notification.SyncEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.client.RestClient;

/**
 * Tells the API service that a file changed so it can push the update to connected clients over SSE.
 * Sent only after the committing transaction, and authenticated with the shared-secret HMAC scheme.
 * Delivery is best-effort: a lost hint never affects the committed change, and clients re-fetch on reconnect.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "app.worker.api-url")
public class RemoteSyncEventNotifier {

    static final String PATH = "/internal/sync-events";

    private final RestClient client;
    private final InternalRequestSigner signer;
    private final ObjectMapper mapper;

    public RemoteSyncEventNotifier(@Value("${app.worker.api-url}") String apiUrl,
                                   @Value("${app.internal.api-key}") String secret,
                                   ObjectMapper mapper) {
        this.client = RestClient.builder().baseUrl(apiUrl).build();
        this.signer = new InternalRequestSigner(secret);
        this.mapper = mapper;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onCommitted(SyncEvent event) {
        try {
            byte[] body = mapper.writeValueAsBytes(event);
            var h = signer.sign("POST", PATH, null, body);
            client.post().uri(PATH)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("X-Service-Id", h.serviceId())
                    .header("X-Timestamp", String.valueOf(h.timestamp()))
                    .header("X-Nonce", h.nonce())
                    .header("X-Content-SHA256", h.bodySha256())
                    .header("X-Signature", h.signature())
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
        } catch (Exception e) {
            log.warn("SYNC_EVENT_NOTIFY_FAILED: type={}, userId={}: {}", event.eventType(), event.userId(), e.getMessage());
        }
    }
}
