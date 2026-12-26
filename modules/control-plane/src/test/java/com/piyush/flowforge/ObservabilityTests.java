package com.piyush.flowforge;

import com.piyush.flowforge.service.LifecycleEvents;
import com.piyush.flowforge.taskspi.RetryableTaskException;
import com.piyush.flowforge.taskspi.TaskContext;
import com.piyush.flowforge.taskspi.TaskHandler;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Phase 7 over real HTTP, Kafka and an in-JVM worker: one trace per execution from submission through the outbox,
 * Kafka and the worker; lifecycle events on {@code flowforge.events}; JSON logs with task ids and masked secrets;
 * low-cardinality Prometheus metrics behind the MONITORING role; and the OpenAPI document.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT,
		properties = { "flowforge.handlers.allowed=echo,flaky", "flowforge.dispatcher.interval-ms=20",
				"flowforge.sweeper.interval-ms=20", "flowforge.retry.base-delay=10ms",
				"flowforge.retry.max-delay=50ms", "management.tracing.sampling.probability=1.0" })
@Import(TestcontainersConfiguration.class)
@TestInstance(Lifecycle.PER_CLASS)
@ExtendWith(OutputCaptureExtension.class)
class ObservabilityTests {

	private static final Duration TIMEOUT = Duration.ofSeconds(30);

	private static final Pattern UUID_PATTERN = Pattern
		.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

	@LocalServerPort
	int port;

	@Autowired
	KafkaContainer kafka;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	JsonMapper jsonMapper;

	final HttpClient http = HttpClient.newHttpClient();

	ConfigurableApplicationContext worker;

	@BeforeAll
	void startWorker() {
		worker = TestWorkers.start("http://localhost:" + port, kafka.getBootstrapServers(), FlakyHandler.class);
	}

	@AfterAll
	void stopWorker() {
		worker.close();
	}

	@Test
	void executionIsTracedAnnouncedAndLoggedEndToEnd(CapturedOutput output) throws Exception {
		UUID id = runToCompletion("observed-" + UUID.randomUUID(), "{\"apiToken\":\"s3cr3t\"}");
		String traceParent = jdbc.sql("SELECT trace_parent FROM workflow_executions WHERE id = :id")
			.param("id", id)
			.query(String.class)
			.single();
		assertThat(traceParent).matches("00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}");
		String traceId = traceParent.split("-")[1];
		assertThat(jsonMapper.readTree(call("GET", "/api/v1/executions/" + id, "operator", null).body())
			.get("traceId")
			.asString()).isEqualTo(traceId);

		List<ConsumerRecord<String, String>> events = events(id);
		assertThat(events).extracting(record -> jsonMapper.readTree(record.value()).get("eventType").asString())
			.containsExactly("WORKFLOW_STARTED", "TASK_DISPATCHED", "TASK_STARTED", "TASK_RETRY_SCHEDULED",
					"TASK_DISPATCHED", "TASK_STARTED", "TASK_SUCCEEDED", "TASK_DISPATCHED", "TASK_STARTED",
					"TASK_SUCCEEDED", "WORKFLOW_COMPLETED");
		assertThat(events).allSatisfy(record -> {
			assertThat(new String(record.headers().lastHeader("traceparent").value(), StandardCharsets.UTF_8))
				.contains(traceId);
			assertThat(record.value()).doesNotContain("s3cr3t");
		});
		JsonNode started = jsonMapper.readTree(events.get(2).value());
		assertThat(started.get("schemaVersion").asInt()).isEqualTo(LifecycleEvents.SCHEMA_VERSION);
		assertThat(started.get("workflowExecutionId").asString()).isEqualTo(id.toString());
		assertThat(started.get("attempt").asInt()).isEqualTo(1);
		assertThat(started.at("/payload/handlerType").asString()).isEqualTo("flaky");

		// The handler's log line carries the submitter's trace and the task's ids, with its secret masked.
		JsonNode handlerLog = jsonMapper.readTree(output.getOut()
			.lines()
			.filter(line -> line.contains("calling upstream") && line.contains(id.toString()))
			.findFirst()
			.orElseThrow());
		assertThat(handlerLog.get("traceId").asString()).isEqualTo(traceId);
		assertThat(handlerLog.get("workflowExecutionId").asString()).isEqualTo(id.toString());
		assertThat(handlerLog.get("taskExecutionId").asString()).isNotBlank();
		assertThat(handlerLog.get("attemptNumber").asString()).isEqualTo("1");
		assertThat(handlerLog.get("message").asString()).endsWith("token=***");
		assertThat(output.getOut()).doesNotContain("abc123");
	}

	@Test
	void prometheusExposesLowCardinalityMetricsToMonitoringOnly() throws Exception {
		assertThat(call("GET", "/actuator/prometheus", null, null).statusCode()).isEqualTo(401);
		assertThat(call("GET", "/actuator/prometheus", "operator", null).statusCode()).isEqualTo(403);

		String workflow = "metered-" + System.nanoTime();
		runToCompletion(workflow, "{}");
		assertThat(call("POST", "/api/v1/worker/tasks/" + UUID.randomUUID() + "/heartbeat", "worker",
				"{\"fencingToken\":1}").statusCode()).isEqualTo(409);

		String metrics = await().atMost(TIMEOUT).until(() -> scrape("prometheus"),
				body -> body.contains("workflow=\"" + workflow + "\""));
		assertThat(series(metrics, "flowforge_workflow_executions_total")).anySatisfy(
				line -> assertThat(line).contains("outcome=\"COMPLETED\"", "workflow=\"" + workflow + "\""));
		assertThat(series(metrics, "flowforge_task_executions_total"))
			.anySatisfy(line -> assertThat(line).contains("handler=\"flaky\"", "outcome=\"FAILED\""))
			.anySatisfy(line -> assertThat(line).contains("handler=\"flaky\"", "outcome=\"SUCCEEDED\""));
		assertThat(series(metrics, "flowforge_task_retry_total"))
			.anySatisfy(line -> assertThat(line).contains("handler=\"flaky\""));
		assertThat(series(metrics, "flowforge_stale_fencing_rejection_total"))
			.anySatisfy(line -> assertThat(line).contains("operation=\"heartbeat\""));
		assertThat(metrics).contains("flowforge_task_queue_wait_seconds_bucket", "flowforge_task_execution_seconds_bucket",
				"flowforge_outbox_pending_count ", "flowforge_oldest_outbox_age_seconds ");
		assertThat(metrics.lines().filter(line -> line.startsWith("flowforge_")))
			.noneMatch(line -> UUID_PATTERN.matcher(line).find());

		assertThat(scrape("admin")).contains("flowforge_workflow_executions_total");
	}

	@Test
	void insightsBucketFinishedExecutionsByOutcomeAndWorkflow() throws Exception {
		String workflow = "insight-" + System.nanoTime();
		runToCompletion(workflow, "{}");
		runToCompletion(workflow, "{}");

		JsonNode insights = jsonMapper.readTree(
				call("GET", "/api/v1/executions/insights?window=1h&workflowName=" + workflow, "operator", null).body());
		assertThat(insights.get("bucketSeconds").asLong()).isEqualTo(300);
		JsonNode buckets = insights.get("buckets");
		assertThat(buckets.size()).isEqualTo(12);
		JsonNode newest = buckets.get(11);
		assertThat(newest.get("completed").asLong() + buckets.get(10).get("completed").asLong()).isEqualTo(2);
		assertThat(buckets.get(0).get("completed").asLong()).isZero();
		assertThat(buckets.get(0).get("p95Millis").isNull()).isTrue();

		assertThat(insights.at("/total/completed").asLong()).isEqualTo(2);
		JsonNode summary = insights.get("workflows").get(0);
		assertThat(summary.get("group").asString()).isEqualTo(workflow);
		assertThat(summary.get("completed").asLong()).isEqualTo(2);
		assertThat(summary.get("failed").asLong()).isZero();
		assertThat(summary.get("p50Millis").asLong()).isPositive();
		assertThat(summary.get("p95Millis").asLong()).isGreaterThanOrEqualTo(summary.get("p50Millis").asLong());

		assertThat(call("GET", "/api/v1/executions/insights?window=2y", "operator", null).statusCode()).isEqualTo(400);
		assertThat(call("GET", "/api/v1/executions/insights", null, null).statusCode()).isEqualTo(401);
	}

	@Test
	void openApiDocumentsThePublicApi() throws Exception {
		assertThat(call("GET", "/v3/api-docs", null, null).statusCode()).isEqualTo(401);

		HttpResponse<String> docs = call("GET", "/v3/api-docs", "operator", null);
		assertThat(docs.statusCode()).isEqualTo(200);
		JsonNode paths = jsonMapper.readTree(docs.body()).get("paths");
		assertThat(paths.has("/api/v1/executions")).isTrue();
		assertThat(paths.has("/api/v1/workflows")).isTrue();
		assertThat(paths.has("/api/v1/executions/{id}/cancel")).isTrue();
	}

	// ---------------------------------------------------------------- helpers

	/** Task {@code a} fails its first attempt (retryable), then {@code b} runs after it. */
	private UUID runToCompletion(String workflow, String input) throws Exception {
		assertThat(call("POST", "/api/v1/workflows", "author", "{\"name\":\"" + workflow + "\",\"version\":1,"
				+ "\"tasks\":[{\"key\":\"a\",\"handlerType\":\"flaky\",\"dependsOn\":[]},"
				+ "{\"key\":\"b\",\"handlerType\":\"echo\",\"dependsOn\":[\"a\"]}]}").statusCode()).isIn(201, 409);
		HttpResponse<String> submitted = http.send(request("POST", "/api/v1/executions", "operator",
				"{\"workflowName\":\"" + workflow + "\",\"version\":1,\"input\":" + input + "}")
			.header("Idempotency-Key", UUID.randomUUID().toString())
			.build(), BodyHandlers.ofString());
		assertThat(submitted.statusCode()).isEqualTo(201);
		UUID id = UUID.fromString(jsonMapper.readTree(submitted.body()).get("id").asString());
		await().atMost(TIMEOUT).until(() -> jsonMapper
			.readTree(call("GET", "/api/v1/executions/" + id, "operator", null).body())
			.get("status")
			.asString(), "COMPLETED"::equals);
		return id;
	}

	/** Reads {@code flowforge.events} from the beginning until the execution's terminal event arrives. */
	private List<ConsumerRecord<String, String>> events(UUID id) {
		Properties config = new Properties();
		config.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
		config.put(ConsumerConfig.GROUP_ID_CONFIG, "events-" + UUID.randomUUID());
		config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
		config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
		config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
		List<ConsumerRecord<String, String>> events = new ArrayList<>();
		try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(config)) {
			consumer.subscribe(List.of(LifecycleEvents.TOPIC));
			await().atMost(TIMEOUT).until(() -> {
				consumer.poll(Duration.ofMillis(200)).forEach(record -> {
					if (id.toString().equals(record.key())) {
						events.add(record);
					}
				});
				return events.stream().anyMatch(record -> record.value().contains("\"WORKFLOW_COMPLETED\""));
			});
		}
		return events;
	}

	private String scrape(String user) throws IOException, InterruptedException {
		HttpResponse<String> response = call("GET", "/actuator/prometheus", user, null);
		assertThat(response.statusCode()).isEqualTo(200);
		return response.body();
	}

	private static List<String> series(String metrics, String name) {
		return metrics.lines().filter(line -> line.startsWith(name + "{")).toList();
	}

	private HttpResponse<String> call(String method, String path, String user, String body)
			throws IOException, InterruptedException {
		return http.send(request(method, path, user, body).build(), BodyHandlers.ofString());
	}

	private HttpRequest.Builder request(String method, String path, String user, String body) {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
			.method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body))
			.header("Content-Type", "application/json");
		return user == null ? request : request.header("Authorization", TestcontainersConfiguration.basicAuth(user));
	}

	/** Registered in the worker's context, not the control plane's. */
	static class FlakyHandler {

		static final String LOG_MESSAGE = "calling upstream with token=abc123";

		@Bean
		TaskHandler flaky() {
			return new TaskHandler() {
				@Override
				public String handlerType() {
					return "flaky";
				}

				@Override
				public Map<String, Object> execute(TaskContext context) throws RetryableTaskException {
					if (context.attempt() == 1) {
						LoggerFactory.getLogger(FlakyHandler.class).info(LOG_MESSAGE);
						throw new RetryableTaskException("upstream unavailable");
					}
					return Map.of("attempt", context.attempt());
				}
			};
		}
	}
}
