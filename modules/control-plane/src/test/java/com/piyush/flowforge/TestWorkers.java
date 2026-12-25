package com.piyush.flowforge;

import com.piyush.flowforge.worker.WorkerApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Starts a worker-runtime instance in this JVM, talking to the control plane over HTTP and Kafka exactly as a separate
 * process would. Closing the returned context stops the worker. The database auto-configurations are excluded because
 * the control plane's JDBC jars share this test classpath; the worker itself has none.
 */
final class TestWorkers {

	private TestWorkers() {
	}

	static ConfigurableApplicationContext start(String controlPlaneUrl, String kafkaBootstrapServers,
			Class<?>... extraSources) {
		return new SpringApplicationBuilder(WorkerApplication.class).sources(extraSources)
			.properties(WorkerApplication.CONFIG_NAME)
			.run("--flowforge.worker.control-plane-url=" + controlPlaneUrl,
					"--spring.kafka.bootstrap-servers=" + kafkaBootstrapServers,
					"--spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
							+ "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration");
	}
}
