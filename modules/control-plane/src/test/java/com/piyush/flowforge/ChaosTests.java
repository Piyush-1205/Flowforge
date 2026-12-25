package com.piyush.flowforge;

import com.piyush.flowforge.domain.WorkflowDefinition;
import com.piyush.flowforge.domain.WorkflowDefinition.TaskDefinition;
import com.piyush.flowforge.domain.WorkflowExecution;
import com.piyush.flowforge.domain.WorkflowExecution.TaskAttempt;
import com.piyush.flowforge.domain.WorkflowExecution.TaskExecution;
import com.piyush.flowforge.domain.WorkflowStatus;
import com.piyush.flowforge.service.ExecutionService;
import com.piyush.flowforge.service.OutboxPublisher;
import com.piyush.flowforge.service.TaskLifecycleService;
import com.piyush.flowforge.service.WorkflowDefinitionService;
import com.piyush.flowforge.taskspi.TaskContext;
import com.piyush.flowforge.taskspi.TaskDispatch;
import com.piyush.flowforge.taskspi.TaskHandler;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static com.piyush.flowforge.domain.TaskStatus.FAILED;
import static com.piyush.flowforge.domain.TaskStatus.RUNNING;
import static com.piyush.flowforge.domain.TaskStatus.SUCCEEDED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;

/**
 * Failure-injection suite (Phase 5): real control planes and workers against real PostgreSQL and Kafka, with
 * crashes, partitions, duplicate deliveries and restarts injected. Each test proves one invariant from the blueprint;
 * see docs/FAILURE_INJECTION_REPORT.md. Run with {@code ./mvnw verify -Pchaos}.
 */
@Tag("chaos")
class ChaosTests {

	static final PostgreSQLContainer postgres = new PostgreSQLContainer(TestcontainersConfiguration.POSTGRES_IMAGE);

	static final KafkaContainer kafka = new KafkaContainer(TestcontainersConfiguration.KAFKA_IMAGE);

	static final Duration TIMEOUT = Duration.ofSeconds(30);

	/** Contexts and proxies started by the current test, closed newest first (workers before control planes). */
	final Deque<AutoCloseable> running = new ArrayDeque<>();

	@BeforeAll
	static void startInfrastructure() {
		postgres.start();
		kafka.start();
	}

	@AfterAll
	static void stopInfrastructure() {
		kafka.stop();
		postgres.stop();
	}

	@AfterEach
	void stopEverything() throws Exception {
		while (!running.isEmpty()) {
			running.pop().close();
		}
	}

	/** Invariant: duplicate hints, even raced by two worker fleets, produce exactly one claim and one attempt. */
	@Test
	void duplicateKafkaDeliveryProducesExactlyOneClaim() throws Exception {
		ConfigurableApplicationContext app = startControlPlane(freePort(), false);
		UUID id = submit(app, "duplicate-delivery", task("a", "echo"));
		TaskDispatch dispatch = app.getBean(TaskLifecycleService.class).dispatchReadyTasks(100).stream()
			.filter(d -> d.workflowExecutionId().equals(id))
			.findFirst()
			.orElseThrow();
		startWorker(app, "duplicate-a");
		startWorker(app, "duplicate-b");

		@SuppressWarnings("unchecked")
		KafkaTemplate<String, String> producer = app.getBean(KafkaTemplate.class);
		String hint = app.getBean(JsonMapper.class).writeValueAsString(dispatch);
		for (int i = 0; i < 5; i++) {
			producer.send(TaskDispatch.TOPIC, id.toString(), hint).get();
		}

		assertThat(awaitTerminal(app, id).status()).isEqualTo(WorkflowStatus.COMPLETED);
		await().during(Duration.ofSeconds(2)).atMost(TIMEOUT).untilAsserted(() -> assertThat(attempts(app, id))
			.singleElement()
			.satisfies(attempt -> assertThat(attempt.status()).isEqualTo(SUCCEEDED)));
	}

	/**
	 * Invariant: a worker that dies mid-task loses its lease; the task is re-queued and another worker finishes it. The
	 * worker is cut off before it is stopped, so nothing it sends while dying reaches the control plane, as in a crash.
	 */
	@Test
	void workerCrashMidTaskIsRecoveredByAnotherWorker() throws Exception {
		ConfigurableApplicationContext app = startControlPlane(freePort(), true);
		PartitionProxy proxy = new PartitionProxy(controlPlaneUrl(app));
		running.push(proxy);
		ConfigurableApplicationContext doomed = startWorker(proxy.url(), "crash", "--flowforge.worker.shutdown-grace=0s");
		UUID id = submit(app, "worker-crash", task("a", "crash-once"));
		await().atMost(TIMEOUT).until(() -> taskOf(execution(app, id), "a").status() == RUNNING);

		proxy.partitioned = true;
		running.remove(doomed);
		doomed.close();
		startWorker(app, "crash");

		WorkflowExecution done = awaitTerminal(app, id);
		assertThat(done.status()).isEqualTo(WorkflowStatus.COMPLETED);
		assertThat(taskOf(done, "a").output()).isEqualTo(Map.of("attempt", 2));
		List<TaskAttempt> attempts = attempts(app, id);
		assertThat(attempts).extracting(TaskAttempt::status, TaskAttempt::errorMessage)
			.containsExactly(tuple(FAILED, "worker lease expired"), tuple(SUCCEEDED, null));
		assertThat(attempts.get(0).workerId()).isNotEqualTo(attempts.get(1).workerId());
	}

	/**
	 * Invariant: a worker stopped mid-task releases the task when its drain period runs out: the attempt is reported
	 * as a retryable failure at once, without waiting for the lease to expire, and another worker finishes the task.
	 */
	@Test
	void workerShutdownReleasesUnfinishedTaskForRetry() {
		ConfigurableApplicationContext app = startControlPlane(freePort(), true);
		ConfigurableApplicationContext draining = startWorker(app, "drain", "--flowforge.worker.shutdown-grace=200ms");
		UUID id = submit(app, "worker-drain", task("a", "crash-once"));
		await().atMost(TIMEOUT).until(() -> taskOf(execution(app, id), "a").status() == RUNNING);

		running.remove(draining);
		draining.close();
		assertThat(attempts(app, id)).singleElement().satisfies(attempt -> {
			assertThat(attempt.status()).isEqualTo(FAILED);
			assertThat(attempt.errorMessage()).isEqualTo("worker shutting down");
			assertThat(attempt.retryable()).isTrue();
		});
		startWorker(app, "drain");

		WorkflowExecution done = awaitTerminal(app, id);
		assertThat(done.status()).isEqualTo(WorkflowStatus.COMPLETED);
		assertThat(taskOf(done, "a").output()).isEqualTo(Map.of("attempt", 2));
	}

	/**
	 * Invariant: a partitioned (zombie) worker whose lease expired cannot overwrite the result of the worker that took
	 * over; its completion is rejected with 409 and the task keeps the newer output.
	 */
	@Test
	void zombieWorkerCompletionIsRejectedAfterTakeover() throws Exception {
		ConfigurableApplicationContext app = startControlPlane(freePort(), true);
		PartitionProxy proxy = new PartitionProxy(controlPlaneUrl(app));
		running.push(proxy);
		ChaosHandlers.zombieRelease = new CountDownLatch(1);
		startWorker(proxy.url(), "zombie-1");
		UUID id = submit(app, "zombie-worker", task("a", "stall-once"));
		await().atMost(TIMEOUT).until(() -> taskOf(execution(app, id), "a").status() == RUNNING);

		proxy.partitioned = true;
		startWorker(app, "zombie-2");
		WorkflowExecution done = awaitTerminal(app, id);
		assertThat(done.status()).isEqualTo(WorkflowStatus.COMPLETED);

		proxy.partitioned = false;
		ChaosHandlers.zombieRelease.countDown();
		await().atMost(TIMEOUT).until(() -> proxy.completeStatuses.contains(409));

		assertThat(proxy.completeStatuses).containsOnly(409);
		assertThat(taskOf(execution(app, id), "a").output()).isEqualTo(Map.of("attempt", 2));
		assertThat(attempts(app, id)).extracting(TaskAttempt::status, TaskAttempt::errorMessage)
			.containsExactly(tuple(FAILED, "worker lease expired"), tuple(SUCCEEDED, null));
	}

	/**
	 * Invariant: a publisher crash after the Kafka send but before {@code published_at} commits re-sends the hint; the
	 * duplicate is absorbed by the claim and the task runs once.
	 */
	@Test
	void outboxCrashBetweenSendAndCommitReplaysHarmlessly() {
		ConfigurableApplicationContext app = startControlPlane(freePort(), false);
		startWorker(app, "outbox");
		UUID id = submit(app, "outbox-crash", task("a", "echo"));
		app.getBean(TaskLifecycleService.class).dispatchReadyTasks(100);
		OutboxPublisher publisher = app.getBean(OutboxPublisher.class);

		app.getBean(TransactionTemplate.class).executeWithoutResult(transaction -> {
			assertThat(publisher.publishPending()).isPositive();
			transaction.setRollbackOnly();
		});
		assertThat(unpublishedHints(app, id)).isEqualTo(1);
		assertThat(publisher.publishPending()).isPositive();
		assertThat(unpublishedHints(app, id)).isZero();

		assertThat(awaitTerminal(app, id).status()).isEqualTo(WorkflowStatus.COMPLETED);
		assertThat(hintsOnTopic(id)).isEqualTo(2);
		await().during(Duration.ofSeconds(2)).atMost(TIMEOUT)
			.untilAsserted(() -> assertThat(attempts(app, id)).singleElement()
				.satisfies(attempt -> assertThat(attempt.status()).isEqualTo(SUCCEEDED)));
	}

	/**
	 * Invariant: restarting the control plane mid-workflow loses no task and completes none twice; the sweeper and
	 * outbox resume from PostgreSQL while the worker keeps running through the outage.
	 */
	@Test
	void controlPlaneRestartMidWorkflowLosesNoTasks() {
		int port = freePort();
		ConfigurableApplicationContext first = startControlPlane(port, true);
		startWorker("http://localhost:" + port, "restart");
		UUID id = submit(first, "restart-chain", Map.of("delayMs", 1500), task("a", "slow"), task("b", "slow", "a"),
				task("c", "slow", "b"));
		await().atMost(TIMEOUT).until(() -> taskOf(execution(first, id), "b").status() == RUNNING);

		running.remove(first);
		first.close();
		ConfigurableApplicationContext second = startControlPlane(port, true);

		WorkflowExecution done = awaitTerminal(second, id);
		assertThat(done.status()).isEqualTo(WorkflowStatus.COMPLETED);
		assertThat(done.tasks()).extracting(TaskExecution::status).containsOnly(SUCCEEDED);
		List<TaskAttempt> attempts = attempts(second, id);
		for (String key : List.of("a", "b", "c")) {
			assertThat(attempts).filteredOn(attempt -> attempt.taskKey().equals(key))
				.filteredOn(attempt -> attempt.status() == SUCCEEDED)
				.hasSize(1);
		}
		assertThat(unpublishedHints(second, id)).isZero();
	}

	// ---------------------------------------------------------------- harness

	private ConfigurableApplicationContext startControlPlane(int port, boolean dispatcherEnabled) {
		ConfigurableApplicationContext app = new SpringApplicationBuilder(FlowforgeApplication.class).run(
				"--server.port=" + port, "--spring.datasource.url=" + postgres.getJdbcUrl(),
				"--spring.datasource.username=" + postgres.getUsername(),
				"--spring.datasource.password=" + postgres.getPassword(),
				"--spring.kafka.bootstrap-servers=" + kafka.getBootstrapServers(),
				"--flowforge.handlers.allowed=echo,crash-once,stall-once,slow",
				"--flowforge.dispatcher.enabled=" + dispatcherEnabled, "--flowforge.dispatcher.interval-ms=50",
				"--flowforge.sweeper.interval-ms=100", "--flowforge.lease.duration=1s",
				"--flowforge.dispatch.timeout=3s", "--flowforge.retry.base-delay=50ms",
				"--flowforge.retry.max-delay=200ms");
		running.push(app);
		return app;
	}

	private ConfigurableApplicationContext startWorker(ConfigurableApplicationContext app, String group,
			String... extraArgs) {
		return startWorker(controlPlaneUrl(app), group, extraArgs);
	}

	private ConfigurableApplicationContext startWorker(String controlPlaneUrl, String group, String... extraArgs) {
		List<String> args = new ArrayList<>(List.of(extraArgs));
		args.add("--flowforge.worker.group-id=" + group);
		ConfigurableApplicationContext worker = TestWorkers.start(controlPlaneUrl, kafka.getBootstrapServers(), args,
				ChaosHandlers.class);
		running.push(worker);
		return worker;
	}

	private static UUID submit(ConfigurableApplicationContext app, String name, TaskDefinition... tasks) {
		return submit(app, name, Map.of(), tasks);
	}

	private static UUID submit(ConfigurableApplicationContext app, String name, Map<String, Object> input,
			TaskDefinition... tasks) {
		app.getBean(WorkflowDefinitionService.class).publish(new WorkflowDefinition(name, 1, List.of(tasks)));
		return app.getBean(ExecutionService.class)
			.submit(UUID.randomUUID().toString(), name, 1, input)
			.execution()
			.id();
	}

	private static WorkflowExecution execution(ConfigurableApplicationContext app, UUID id) {
		return app.getBean(ExecutionService.class).find(id).orElseThrow();
	}

	private static WorkflowExecution awaitTerminal(ConfigurableApplicationContext app, UUID id) {
		return await().atMost(TIMEOUT).until(() -> execution(app, id), execution -> execution.status().isTerminal());
	}

	private static List<TaskAttempt> attempts(ConfigurableApplicationContext app, UUID id) {
		return app.getBean(ExecutionService.class).findAttempts(id).orElseThrow();
	}

	private static long unpublishedHints(ConfigurableApplicationContext app, UUID id) {
		return app.getBean(JdbcClient.class)
			.sql("""
					SELECT count(*) FROM outbox_events
					WHERE topic = :topic AND message_key = :key AND published_at IS NULL
					""")
			.param("topic", TaskDispatch.TOPIC)
			.param("key", id.toString())
			.query(Long.class)
			.single();
	}

	/** Reads the dispatch topic from the beginning with a throwaway consumer and counts hints for one execution. */
	private static long hintsOnTopic(UUID id) {
		Properties config = new Properties();
		config.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
		config.put(ConsumerConfig.GROUP_ID_CONFIG, "audit-" + UUID.randomUUID());
		config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
		config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
		config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
		try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(config)) {
			consumer.subscribe(List.of(TaskDispatch.TOPIC));
			List<ConsumerRecord<String, String>> hints = new CopyOnWriteArrayList<>();
			await().atMost(TIMEOUT).until(() -> {
				consumer.poll(Duration.ofMillis(200))
					.forEach(record -> {
						if (id.toString().equals(record.key())) {
							hints.add(record);
						}
					});
				return hints.size() >= 2;
			});
			return hints.size();
		}
	}

	private static String controlPlaneUrl(ConfigurableApplicationContext app) {
		return "http://localhost:" + app.getEnvironment().getProperty("local.server.port");
	}

	private static int freePort() {
		try (ServerSocket socket = new ServerSocket(0)) {
			return socket.getLocalPort();
		}
		catch (IOException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static TaskDefinition task(String key, String handlerType, String... dependsOn) {
		return new TaskDefinition(key, handlerType, List.of(dependsOn));
	}

	private static TaskExecution taskOf(WorkflowExecution execution, String key) {
		return execution.tasks().stream().filter(task -> task.key().equals(key)).findFirst().orElseThrow();
	}

	/** Handlers registered in the workers' contexts. Latches are static because every worker shares this JVM. */
	static class ChaosHandlers {

		static volatile CountDownLatch zombieRelease = new CountDownLatch(1);

		/** First attempt blocks until the worker is killed (interrupted); later attempts succeed. */
		@Bean
		TaskHandler crashOnce() {
			return handler("crash-once", attempt -> {
				if (attempt == 1) {
					new CountDownLatch(1).await();
				}
			});
		}

		/**
		 * First attempt stalls, ignoring interrupts like a paused or partitioned process, until the test releases it;
		 * then it returns a result as if nothing happened. Later attempts succeed immediately.
		 */
		@Bean
		TaskHandler stallOnce() {
			return handler("stall-once", attempt -> {
				while (attempt == 1) {
					try {
						zombieRelease.await();
						break;
					}
					catch (InterruptedException ignored) {
						// keep stalling: the zombie does not notice it lost its lease
					}
				}
			});
		}

		@Bean
		TaskHandler slow() {
			return new TaskHandler() {
				@Override
				public String handlerType() {
					return "slow";
				}

				@Override
				public Map<String, Object> execute(TaskContext context)
						throws InterruptedException {
					Thread.sleep(((Number) context.workflowInput().get("delayMs")).longValue());
					return Map.of("task", context.taskKey());
				}
			};
		}

		private static TaskHandler handler(String type, Step step) {
			return new TaskHandler() {
				@Override
				public String handlerType() {
					return type;
				}

				@Override
				public Map<String, Object> execute(TaskContext context)
						throws InterruptedException {
					step.run(context.attempt());
					return Map.of("attempt", context.attempt());
				}
			};
		}

		interface Step {

			void run(int attempt) throws InterruptedException;
		}
	}

	/**
	 * HTTP proxy between one worker and the control plane. While {@code partitioned}, every call fails with 503, as if
	 * the network between them were cut. Records the status of every proxied {@code /complete}.
	 */
	static final class PartitionProxy implements AutoCloseable {

		final List<Integer> completeStatuses = new CopyOnWriteArrayList<>();

		volatile boolean partitioned;

		private final HttpServer server;

		private final ExecutorService threads = Executors.newCachedThreadPool();

		private final HttpClient client = HttpClient.newHttpClient();

		PartitionProxy(String target) throws IOException {
			server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
			server.setExecutor(threads);
			server.createContext("/", exchange -> forward(target, exchange));
			server.start();
		}

		String url() {
			return "http://localhost:" + server.getAddress().getPort();
		}

		private void forward(String target, HttpExchange exchange) throws IOException {
			try {
				if (partitioned) {
					exchange.sendResponseHeaders(503, -1);
					return;
				}
				HttpResponse<byte[]> response = client.send(HttpRequest
					.newBuilder(URI.create(target + exchange.getRequestURI()))
					.header("Content-Type", "application/json")
					.header("Authorization", exchange.getRequestHeaders().getFirst("Authorization"))
					.method(exchange.getRequestMethod(),
							BodyPublishers.ofByteArray(exchange.getRequestBody().readAllBytes()))
					.build(), BodyHandlers.ofByteArray());
				if (exchange.getRequestURI().getPath().endsWith("/complete")) {
					completeStatuses.add(response.statusCode());
				}
				response.headers()
					.firstValue("Content-Type")
					.ifPresent(type -> exchange.getResponseHeaders().set("Content-Type", type));
				byte[] body = response.body();
				exchange.sendResponseHeaders(response.statusCode(), body.length == 0 ? -1 : body.length);
				exchange.getResponseBody().write(body);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				exchange.sendResponseHeaders(503, -1);
			}
			finally {
				exchange.close();
			}
		}

		@Override
		public void close() {
			server.stop(0);
			threads.shutdownNow();
		}
	}
}
