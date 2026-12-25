package com.piyush.flowforge;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * One PostgreSQL and one Kafka container per Spring test context. Tying the containers to the context (instead of the
 * test class) keeps them alive for as long as a cached context and its background schedulers can use them.
 * MockMvc requests authenticate as the test admin unless they set their own {@code Authorization} header; the test
 * accounts are defined in {@code src/test/resources/config/application.properties}.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

	static final String POSTGRES_IMAGE = "postgres:16-alpine";

	static final String KAFKA_IMAGE = "apache/kafka-native:3.8.0";

	@Bean
	@ServiceConnection
	PostgreSQLContainer postgres() {
		return new PostgreSQLContainer(POSTGRES_IMAGE);
	}

	@Bean
	@ServiceConnection
	KafkaContainer kafka() {
		return new KafkaContainer(KAFKA_IMAGE);
	}

	@Bean
	MockMvcBuilderCustomizer authenticateAsAdmin() {
		return builder -> builder.defaultRequest(get("/").header(HttpHeaders.AUTHORIZATION, basicAuth("admin")));
	}

	/** {@code Authorization} value for a test account; every test password is {@code <name>-test-password}. */
	static String basicAuth(String user) {
		return "Basic " + Base64.getEncoder()
			.encodeToString((user + ":" + user + "-test-password").getBytes(StandardCharsets.UTF_8));
	}
}
