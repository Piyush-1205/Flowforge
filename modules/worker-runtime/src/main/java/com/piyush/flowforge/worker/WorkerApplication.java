package com.piyush.flowforge.worker;

import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;

/**
 * Standalone worker: consumes dispatch hints from Kafka and executes tasks through the control plane API. It has no
 * database access (ADR-001). Configuration lives in {@code worker.properties} so it never collides with the control
 * plane's {@code application.properties} when both run in one JVM (end-to-end tests).
 */
@SpringBootApplication
public class WorkerApplication {

	public static final String CONFIG_NAME = "spring.config.name=worker";

	public static void main(String[] args) {
		new SpringApplicationBuilder(WorkerApplication.class).properties(CONFIG_NAME).run(args);
	}
}
