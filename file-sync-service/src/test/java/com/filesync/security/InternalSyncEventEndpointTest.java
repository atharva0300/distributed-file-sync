package com.filesync.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.filesync.client.InternalRequestSigner;
import com.filesync.notification.SyncEvent;
import com.filesync.notification.SyncNotificationService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The worker reaches the API's SSE fan-out only through the HMAC-authenticated internal endpoint. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class InternalSyncEventEndpointTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired JwtTokenProvider tokens;
    @SpyBean SyncNotificationService notifications;
    @Value("${app.internal.api-key}") String secret;

    private byte[] event() throws Exception {
        return mapper.writeValueAsBytes(SyncEvent.fileUpdated(42L, 7L, "a.txt", 3));
    }

    private MockHttpServletRequestBuilder signedPost(byte[] body) {
        var h = new InternalRequestSigner(secret).sign("POST", "/internal/sync-events", null, body);
        return post("/internal/sync-events")
                .contentType(MediaType.APPLICATION_JSON).content(body)
                .header("X-Service-Id", h.serviceId())
                .header("X-Timestamp", h.timestamp())
                .header("X-Nonce", h.nonce())
                .header("X-Content-SHA256", h.bodySha256())
                .header("X-Signature", h.signature());
    }

    @Test
    void signedWorkerCallIsBroadcastToConnectedClients() throws Exception {
        mvc.perform(signedPost(event())).andExpect(status().isNoContent());
        verify(notifications).broadcast(any(SyncEvent.class));
    }

    @Test
    void unsignedCallIsRejected() throws Exception {
        mvc.perform(post("/internal/sync-events").contentType(MediaType.APPLICATION_JSON).content(event()))
                .andExpect(status().isUnauthorized());
        verify(notifications, never()).broadcast(any());
    }

    @Test
    void anAuthenticatedUserCannotCallTheInternalEndpoint() throws Exception {
        String token = tokens.generateToken(1L, "u@example.com");
        mvc.perform(post("/internal/sync-events").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content(event()))
                .andExpect(status().isUnauthorized());
        verify(notifications, never()).broadcast(any());
    }
}
