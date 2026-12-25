package com.piyush.flowforge;

import com.jayway.jsonpath.JsonPath;
import com.piyush.flowforge.service.ExecutionService;
import com.piyush.flowforge.service.TaskLifecycleService;
import com.piyush.flowforge.service.WorkflowDefinitionService;
import com.piyush.flowforge.domain.WorkflowDefinition;
import com.piyush.flowforge.domain.WorkflowDefinition.TaskDefinition;
import com.piyush.flowforge.domain.WorkflowExecution;
import com.piyush.flowforge.domain.WorkflowExecution.TaskAttempt;
import com.piyush.flowforge.domain.WorkflowExecution.TaskExecution;
import com.piyush.flowforge.domain.TaskStatus;
import com.piyush.flowforge.domain.WorkflowStatus;
import com.piyush.flowforge.taskspi.RetryableTaskException;
import com.piyush.flowforge.taskspi.TaskContext;
import com.piyush.flowforge.taskspi.TaskHandler;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.testcontainers.kafka.KafkaContainer;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static com.piyush.flowforge.domain.TaskStatus.FAILED;
import static com.piyush.flowforge.domain.TaskStatus.SKIPPED;
import static com.piyush.flowforge.domain.TaskStatus.SUCCEEDED;
import static com.piyush.flowforge.domain.WorkflowStatus.COMPLETED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * End to end through the distributed path: the control plane dispatches through the outbox and Kafka, and a
 * worker-runtime instance (in this JVM, but talking only HTTP and Kafka) claims and executes the tasks.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT,
		properties = { "flowforge.handlers.allowed=echo,barrier,collect,boom,flaky,blocking",
				"flowforge.dispatcher.interval-ms=20", "flowforge.sweeper.interval-ms=20",
				"flowforge.retry.base-delay=10ms", "flowforge.retry.max-delay=50ms", "flowforge.lease.duration=600ms" })
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@TestInstance(Lifecycle.PER_CLASS)
class ExecutionEngineTests {

	@LocalServerPort
	int port;

	@Autowired
	KafkaContainer kafka;

	@Autowired
	MockMvcTester mvc;

	@Autowired
	ExecutionService executions;

	@Autowired
	TaskLifecycleService lifecycle;

	@Autowired
	WorkflowDefinitionService definitions;

	ConfigurableApplicationContext worker;

	@BeforeAll
	void startWorker() {
		worker = TestWorkers.start("http://localhost:" + port, kafka.getBootstrapServers(), TestHandlers.class);
	}

	@AfterAll
	void stopWorker() {
		worker.close();
	}

	@Test
	void runsIndependentBranchesConcurrentlyAndJoinsOnlyAfterBoth() {
		publish("diamond", task("a", "echo"), task("b", "barrier", "a"), task("c", "barrier", "a"),
				task("d", "collect", "b", "c"));

		WorkflowExecution done = awaitTerminal(submit("diamond", Map.of("orderId", 42)));

		assertThat(done.status()).isEqualTo(COMPLETED);
		assertThat(done.tasks()).extracting(TaskExecution::status).containsOnly(SUCCEEDED);
		assertThat(taskOf(done, "a").output()).isEqualTo(Map.of("orderId", 42));
		assertThat(taskOf(done, "d").output())
			.isEqualTo(Map.of("received", Map.of("b", Map.of("task", "b"), "c", Map.of("task", "c"))));

		List<TaskAttempt> attempts = executions.findAttempts(done.id()).orElseThrow();
		assertThat(attempts).hasSize(4).allSatisfy(attempt -> assertThat(attempt.attemptNumber()).isEqualTo(1));
		TaskAttempt join = attemptOf(attempts, "d");
		assertThat(join.startedAt()).isAfterOrEqualTo(attemptOf(attempts, "b").finishedAt())
			.isAfterOrEqualTo(attemptOf(attempts, "c").finishedAt());
	}

	@Test
	void failFastSkipsDownstreamTasksAndRecordsTheError() {
		publish("failing", task("a", "boom"), task("b", "echo", "a"), task("c", "echo", "b"));

		WorkflowExecution done = awaitTerminal(submit("failing", Map.of()));

		assertThat(done.status()).isEqualTo(WorkflowStatus.FAILED);
		assertThat(taskOf(done, "a").status()).isEqualTo(FAILED);
		assertThat(taskOf(done, "b").status()).isEqualTo(SKIPPED);
		assertThat(taskOf(done, "c").status()).isEqualTo(SKIPPED);
		assertThat(executions.findAttempts(done.id()).orElseThrow()).singleElement()
			.satisfies(attempt -> {
				assertThat(attempt.taskKey()).isEqualTo("a");
				assertThat(attempt.status()).isEqualTo(FAILED);
				assertThat(attempt.errorMessage()).isEqualTo("IllegalStateException: boom");
			});
	}

	@Test
	void staleCompletionCannotChangeAFinishedTask() {
		publish("single", task("a", "echo"));
		WorkflowExecution done = awaitTerminal(submit("single", Map.of("v", 1)));
		TaskExecution task = taskOf(done, "a");

		assertThat(lifecycle.complete(task.id(), Long.MAX_VALUE, Map.of("forged", true))).isFalse();
		assertThat(lifecycle.fail(task.id(), Long.MAX_VALUE, "forged", true)).isFalse();

		WorkflowExecution after = executions.find(done.id()).orElseThrow();
		assertThat(taskOf(after, "a").output()).isEqualTo(Map.of("v", 1));
		assertThat(after.status()).isEqualTo(COMPLETED);
	}

	@Test
	void retriesTransientFailuresWithBackoffUntilSuccess() {
		publish("flaky-flow", task("a", "flaky"));

		WorkflowExecution done = awaitTerminal(submit("flaky-flow", Map.of()));

		assertThat(done.status()).isEqualTo(COMPLETED);
		assertThat(taskOf(done, "a").attemptCount()).isEqualTo(3);
		assertThat(executions.findAttempts(done.id()).orElseThrow()).extracting(TaskAttempt::status)
			.containsExactly(FAILED, FAILED, SUCCEEDED);
	}

	@Test
	void cancellingInterruptsTheRunningHandler() {
		publish("blocking-flow", task("a", "blocking"), task("b", "echo", "a"));
		UUID id = submit("blocking-flow", Map.of());
		await().atMost(Duration.ofSeconds(10))
			.until(() -> taskOf(executions.find(id).orElseThrow(), "a").status() == TaskStatus.RUNNING);

		assertThat(executions.cancel(id, null).status()).isEqualTo(WorkflowStatus.CANCELLING);

		WorkflowExecution done = awaitTerminal(id);
		assertThat(done.status()).isEqualTo(WorkflowStatus.CANCELLED);
		assertThat(taskOf(done, "a").status()).isEqualTo(TaskStatus.CANCELLED);
		assertThat(taskOf(done, "b").status()).isEqualTo(SKIPPED);
		assertThat(executions.findAttempts(id).orElseThrow()).singleElement()
			.satisfies(attempt -> assertThat(attempt.errorMessage()).startsWith("InterruptedException"));
	}

	@Test
	void listsExecutionSummariesAndCountsByStatus() {
		publish("listing", task("a", "echo"), task("b", "boom", "a"));
		UUID failed = awaitTerminal(submit("listing", Map.of())).id();

		assertThat(mvc.get().uri("/api/v1/executions?workflowName=listing&status=FAILED")).hasStatusOk()
			.bodyJson()
			.isLenientlyEqualTo("""
					[{"id": "%s", "workflowName": "listing", "status": "FAILED",
					  "totalTasks": 2, "succeededTasks": 1, "failedTasks": 1, "activeTasks": 0}]""".formatted(failed));
		assertThat(mvc.get().uri("/api/v1/executions?workflowName=listing&status=COMPLETED")).hasStatusOk()
			.bodyJson()
			.isEqualTo("[]");
		assertThat(mvc.get().uri("/api/v1/executions?status=BOGUS")).hasStatus(HttpStatus.BAD_REQUEST);
		assertThat(mvc.get().uri("/api/v1/executions/stats")).hasStatusOk()
			.bodyJson()
			.extractingPath("$.FAILED")
			.asNumber()
			.satisfies(count -> assertThat(count.longValue()).isPositive());
	}

	@Test
	void idempotencyKeyReplaysSameRequestAndRejectsDifferentInput() throws Exception {
		publish("idempotent", task("a", "echo"));

		MvcTestResult first = submitHttp("key-1", "{\"x\": 1, \"y\": 2}");
		assertThat(first).hasStatus(HttpStatus.CREATED);
		String id = JsonPath.read(first.getResponse().getContentAsString(), "$.id");
		assertThat(first).hasHeader("Location", "http://localhost/api/v1/executions/" + id);

		assertThat(submitHttp("key-1", "{\"y\": 2, \"x\": 1}")).hasStatusOk()
			.bodyJson()
			.extractingPath("$.id")
			.isEqualTo(id);

		assertThat(submitHttp("key-1", "{\"x\": 2}")).hasStatus(HttpStatus.CONFLICT);
		assertThat(submitHttp("key-2", "{\"x\": 2}")).hasStatus(HttpStatus.CREATED);
	}

	@Test
	void rejectsSubmissionWithoutIdempotencyKeyOrUnknownWorkflow() {
		assertThat(mvc.post()
			.uri("/api/v1/executions")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"workflowName\": \"idempotent\", \"version\": 1}")).hasStatus(HttpStatus.BAD_REQUEST);

		assertThat(mvc.post()
			.uri("/api/v1/executions")
			.header("Idempotency-Key", "k")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"workflowName\": \"missing\", \"version\": 1}")).hasStatus(HttpStatus.NOT_FOUND);
	}

	@Test
	void exposesExecutionAndAttemptsOverHttp() {
		publish("http-view", task("a", "echo"));
		UUID id = awaitTerminal(submit("http-view", Map.of("k", "v"))).id();

		assertThat(mvc.get().uri("/api/v1/executions/{id}", id)).hasStatusOk()
			.bodyJson()
			.isLenientlyEqualTo("""
					{"workflowName": "http-view", "workflowVersion": 1, "status": "COMPLETED", "input": {"k": "v"},
					 "tasks": [{"key": "a", "status": "SUCCEEDED", "attemptCount": 1, "output": {"k": "v"}}]}""");
		assertThat(mvc.get().uri("/api/v1/executions/{id}/attempts", id)).hasStatusOk()
			.bodyJson()
			.extractingPath("$[0].status")
			.isEqualTo("SUCCEEDED");
		assertThat(mvc.get().uri("/api/v1/executions/{id}", UUID.randomUUID())).hasStatus(HttpStatus.NOT_FOUND);
		assertThat(mvc.get().uri("/api/v1/executions/{id}/attempts", UUID.randomUUID()))
			.hasStatus(HttpStatus.NOT_FOUND);
	}

	private void publish(String name, TaskDefinition... tasks) {
		definitions.publish(new WorkflowDefinition(name, 1, List.of(tasks)));
	}

	private UUID submit(String workflowName, Map<String, Object> input) {
		return executions.submit(UUID.randomUUID().toString(), workflowName, 1, input).execution().id();
	}

	private MvcTestResult submitHttp(String idempotencyKey, String inputJson) {
		return mvc.post()
			.uri("/api/v1/executions")
			.header("Idempotency-Key", idempotencyKey)
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"workflowName\": \"idempotent\", \"version\": 1, \"input\": " + inputJson + "}")
			.exchange();
	}

	private WorkflowExecution awaitTerminal(UUID executionId) {
		return await().atMost(Duration.ofSeconds(15))
			.until(() -> executions.find(executionId).orElseThrow(), execution -> execution.status().isTerminal());
	}

	private static TaskDefinition task(String key, String handlerType, String... dependsOn) {
		return new TaskDefinition(key, handlerType, List.of(dependsOn));
	}

	private static TaskExecution taskOf(WorkflowExecution execution, String key) {
		return execution.tasks().stream().filter(task -> task.key().equals(key)).findFirst().orElseThrow();
	}

	private static TaskAttempt attemptOf(List<TaskAttempt> attempts, String key) {
		return attempts.stream().filter(attempt -> attempt.taskKey().equals(key)).findFirst().orElseThrow();
	}

	/** Registered in the worker's context, not the control plane's. */
	static class TestHandlers {

		/** Both branch tasks must be inside the barrier at once, which only happens if they run concurrently. */
		@Bean
		TaskHandler barrier() {
			CyclicBarrier bothBranchesRunning = new CyclicBarrier(2);
			return handler("barrier", context -> {
				bothBranchesRunning.await(10, TimeUnit.SECONDS);
				return Map.of("task", context.taskKey());
			});
		}

		@Bean
		TaskHandler collect() {
			return handler("collect", context -> Map.of("received", context.dependencyOutputs()));
		}

		@Bean
		TaskHandler boom() {
			return handler("boom", context -> {
				throw new IllegalStateException("boom");
			});
		}

		@Bean
		TaskHandler flaky() {
			return handler("flaky", context -> {
				if (context.attempt() < 3) {
					throw new RetryableTaskException("transient failure " + context.attempt());
				}
				return Map.of();
			});
		}

		/** Blocks until interrupted, standing in for a long-running call that honours cancellation. */
		@Bean
		TaskHandler blocking() {
			return handler("blocking", context -> {
				new CountDownLatch(1).await();
				return Map.of();
			});
		}

		private static TaskHandler handler(String type, Body body) {
			return new TaskHandler() {
				@Override
				public String handlerType() {
					return type;
				}

				@Override
				public Map<String, Object> execute(TaskContext context) throws Exception {
					return body.run(context);
				}
			};
		}

		interface Body {

			Map<String, Object> run(TaskContext context) throws Exception;
		}
	}
}
