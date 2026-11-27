package com.filesync.worker;

import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/** Test classpath only: picks up the in-memory object store and upload helpers shared from the core module. */
@Configuration
@Profile("test")
@ComponentScan("com.filesync.testsupport")
class TestSupportScan {
}
