package com.filesync.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.filesync.client.InternalSignature;
import com.filesync.notification.SyncEvent;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class RemoteSyncEventNotifierTest {

    private static final String SECRET = "worker-secret";

    private HttpServer api;
    private final BlockingQueue<Captured> received = new LinkedBlockingQueue<>();

    record Captured(String method, String path, java.util.Map<String, String> headers, byte[] body) {}

    @BeforeEach
    void startApi() throws Exception {
        api = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        api.createContext("/", ex -> {
            var headers = new java.util.HashMap<String, String>();
            ex.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(), v.get(0)));
            received.add(new Captured(ex.getRequestMethod(), ex.getRequestURI().getPath(), headers, ex.getRequestBody().readAllBytes()));
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        api.start();
    }

    @AfterEach
    void stopApi() {
        api.stop(0);
    }

    private RemoteSyncEventNotifier notifier(String url) {
        return new RemoteSyncEventNotifier(url, SECRET, new ObjectMapper().registerModule(new JavaTimeModule()));
    }

    @Test
    void postsTheEventWithAnHmacSignatureTheApiCanVerify() throws Exception {
        notifier("http://127.0.0.1:" + api.getAddress().getPort()).onCommitted(SyncEvent.fileUpdated(5L, 9L, "x.txt", 2));

        Captured c = received.poll(5, TimeUnit.SECONDS);
        assertNotNull(c);
        assertEquals("POST", c.method());
        assertEquals("/internal/sync-events", c.path());
        assertEquals(InternalSignature.sha256Hex(c.body()), c.headers().get("x-content-sha256"));

        long ts = Long.parseLong(c.headers().get("x-timestamp"));
        String expected = InternalSignature.sign(SECRET, InternalSignature.canonical(
                c.headers().get("x-service-id"), "POST", c.path(), null, ts,
                c.headers().get("x-nonce"), c.headers().get("x-content-sha256")));
        assertEquals(expected, c.headers().get("x-signature"));
        assertTrue(new String(c.body()).contains("\"userId\":5"));
    }

    @Test
    void anUnreachableApiNeverFailsTheCommittedChange() {
        assertDoesNotThrow(() -> notifier("http://127.0.0.1:1").onCommitted(SyncEvent.fileUpdated(5L, 9L, "x.txt", 2)));
    }
}
