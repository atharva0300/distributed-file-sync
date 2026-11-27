package com.filesync.coretest;

import com.filesync.chunking.ChunkingProperties;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/** Minimal application context for testing the core module on its own. */
@SpringBootApplication(scanBasePackages = {
        "com.filesync.core", "com.filesync.chunk", "com.filesync.chunking",
        "com.filesync.upload.service", "com.filesync.storage", "com.filesync.testsupport"
})
@EnableConfigurationProperties(ChunkingProperties.class)
public class CoreTestApplication {
}
