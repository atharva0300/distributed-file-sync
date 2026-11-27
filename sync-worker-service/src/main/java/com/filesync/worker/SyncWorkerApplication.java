package com.filesync.worker;

import com.filesync.chunking.ChunkingProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Background worker service. It claims queued sync operations from the database, verifies and commits
 * uploads, garbage-collects chunks and recovers abandoned work. It exposes no user-facing API.
 */
@SpringBootApplication(scanBasePackages = {
        "com.filesync.worker", "com.filesync.core", "com.filesync.chunk", "com.filesync.chunking",
        "com.filesync.upload.service", "com.filesync.storage"
})
@EnableScheduling
@EnableConfigurationProperties(ChunkingProperties.class)
public class SyncWorkerApplication {

    public static void main(String[] args) {
        SpringApplication.run(SyncWorkerApplication.class, args);
    }
}
