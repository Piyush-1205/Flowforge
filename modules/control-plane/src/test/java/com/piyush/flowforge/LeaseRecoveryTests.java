package com.piyush.flowforge;

import com.jayway.jsonpath.JsonPath;
import com.piyush.flowforge.domain.WorkflowDefinition;
import com.piyush.flowforge.domain.WorkflowDefinition.TaskDefinition;
import com.piyush.flowforge.domain.WorkflowExecution;
import com.piyush.flowforge.domain.WorkflowExecution.TaskAttempt;
import com.piyush.flowforge.domain.WorkflowExecution.TaskExecution;
import com.piyush.flowforge.domain.WorkflowStatus;
import com.piyush.flowforge.scheduler.RecoverySweeper;
import com.piyush.flowforge.service.ExecutionService;
import com.piyush.flowforge.service.TaskLifecycleService;
import com.piyush.flowforge.service.WorkflowDefinitionService;
import com.piyush.flowforge.taskspi.TaskContext;
import com.piyush.flowforge.taskspi.TaskDispatch;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.piyush.flowforge.domain.TaskStatus.CANCELLED;
import static com.piyush.flowforge.domain.TaskStatus.CANCEL_REQUESTED;
import static com.piyush.flowforge.domain.TaskStatus.DISPATCHED;
import static com.piyush.flowforge.domain.TaskStatus.FAILED;
import static com.piyush.flowforge.domain.TaskStatus.READY;
import static com.piyush.flowforge.domain.TaskStatus.RETRY_WAIT;
import static com.piyush.flowforge.domain.TaskStatus.SKIPPED;
import static com.piyush.flowforge.domain.TaskStatus.SUCCEEDED;
import static com.piyush.flowforge.domain.TaskStatus.TIMED_OUT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * Leases, fencing, retries, timeouts and cancellation, driven step by step: the dispatcher and scheduled sweeper are
 * off, tasks are claimed through the worker API, and time only moves when the test advances the clock.
 */
@SpringBootTest(properties = { "flowforge.dispatcher.enabled=false", "flowforge.sweeper.enabled=false",
		"flowforge.lease.duration=30s", "flowforge.dispatch.timeout=30s", "flowforge.retry.base-delay=1s",
		"flowforge.retry.max-delay=10s", "flowforge.tasks.default-max-attempts=3" })
@AutoConfigureMockMvc
@Import({ TestcontainersConfiguration.class, LeaseRecoveryTests.TestClock.class })
class LeaseRecoveryTests {

	@Autowired
	MockMvcTester mvc;

	@Autowired
	MutableClock clock;

	@Autowired
	ExecutionService executions;

	@Autowired
	TaskLifecycleService lifecycle;

	@Autowired
	WorkflowDefinitionService definitions;

	@Autowired
	JdbcClient jdbc;

	RecoverySweeper sweeper;

	/** Latest dispatch generation per task, as a worker would read it from the Kafka hint. */
	final Map<UUID, Long> generations = new HashMap<>();

	@BeforeEach
	void setUp() {
		sweeper = new RecoverySweeper(executions, lifecycle, 100);
	}

	@Test
	void workerClaimsHeartbeatsAndCompletesOverHttp() throws Exception {
		UUID id = start("happy", task("a"));
		UUID taskId = taskId(id, "a");
		dispatch();
		assertThat(post(taskId, "claim", "{\"workerId\": \"worker-1\"}")).hasStatus(HttpStatus.BAD_REQUEST);

		MvcTestResult claim = post(taskId, "claim", "{\"workerId\": \"worker-1\", \"dispatchGeneration\": 1}");
		assertThat(claim).hasStatusOk();
		String body = claim.getResponse().getContentAsString();
		long token = ((Number) JsonPath.read(body, "$.task.fencingToken")).longValue();
		assertThat((Integer) JsonPath.read(body, "$.task.attempt")).isEqualTo(1);
		assertThat(Instant.parse(JsonPath.read(body, "$.task.deadline"))).isEqualTo(clock.instant().plusSeconds(300));
		assertThat((Integer) JsonPath.read(body, "$.leaseMillis")).isEqualTo(30_000);

		assertThat(post(taskId, "claim", "{\"workerId\": \"worker-2\", \"dispatchGeneration\": 1}"))
			.hasStatus(HttpStatus.CONFLICT)
			.bodyJson()
			.extractingPath("$.code")
			.isEqualTo("TASK_NOT_CLAIMABLE");

		clock.advance(Duration.ofSeconds(20));
		assertThat(post(taskId, "heartbeat", "{\"fencingToken\": " + token + "}")).hasStatusOk()
			.bodyJson()
			.isLenientlyEqualTo("{\"cancelRequested\": false}");
		clock.advance(Duration.ofSeconds(20));
		sweeper.sweep();

		assertThat(post(taskId, "complete", "{\"fencingToken\": " + token + ", \"output\": {\"ok\": true}}"))
			.hasStatus(HttpStatus.NO_CONTENT);
		WorkflowExecution done = execution(id);
		assertThat(done.status()).isEqualTo(WorkflowStatus.COMPLETED);
		assertThat(taskOf(done, "a").output()).isEqualTo(Map.of("ok", true));
		assertThat(attempts(id)).singleElement().satisfies(attempt -> {
			assertThat(attempt.workerId()).isEqualTo("worker-1");
			assertThat(attempt.status()).isEqualTo(SUCCEEDED);
		});
	}

	@Test
	void expiredLeaseRequeuesTaskAndFencesOutTheZombieWorker() {
		UUID id = start("zombie", task("a"));
		UUID taskId = taskId(id, "a");
		long zombieToken = claim(taskId).fencingToken();

		clock.advance(Duration.ofSeconds(31));
		sweeper.sweep();
		assertThat(taskOf(execution(id), "a").status()).isEqualTo(READY);

		long currentToken = claim(taskId).fencingToken();
		assertThat(currentToken).isGreaterThan(zombieToken);

		assertThat(post(taskId, "heartbeat", "{\"fencingToken\": " + zombieToken + "}"))
			.hasStatus(HttpStatus.CONFLICT)
			.bodyJson()
			.extractingPath("$.code")
			.isEqualTo("STALE_FENCING_TOKEN");
		assertThat(post(taskId, "complete", "{\"fencingToken\": " + zombieToken + ", \"output\": {\"zombie\": 1}}"))
			.hasStatus(HttpStatus.CONFLICT)
			.bodyJson()
			.extractingPath("$.code")
			.isEqualTo("STALE_FENCING_TOKEN");

		assertThat(lifecycle.complete(taskId, currentToken, Map.of("fresh", 1))).isTrue();
		assertThat(taskOf(execution(id), "a").output()).isEqualTo(Map.of("fresh", 1));
		assertThat(attempts(id)).extracting(TaskAttempt::status, TaskAttempt::errorMessage)
			.containsExactly(tuple(FAILED, "worker lease expired"), tuple(SUCCEEDED, null));
	}

	@Test
	void retryableFailuresBackOffUntilAttemptsAreExhausted() {
		UUID id = start("retrying", new TaskDefinition("a", "echo", null, 2, null), task("b", "a"));
		UUID taskId = taskId(id, "a");

		assertThat(lifecycle.fail(taskId, claim(taskId).fencingToken(), "upstream 503", true)).isTrue();
		TaskExecution waiting = taskOf(execution(id), "a");
		assertThat(waiting.status()).isEqualTo(RETRY_WAIT);
		assertThat(waiting.nextAttemptAt()).isBetween(clock.instant(), clock.instant().plusSeconds(1));

		clock.advance(Duration.ofSeconds(1));
		sweeper.sweep();
		assertThat(taskOf(execution(id), "a").status()).isEqualTo(READY);

		assertThat(lifecycle.fail(taskId, claim(taskId).fencingToken(), "upstream 503 again", true)).isTrue();
		WorkflowExecution done = execution(id);
		assertThat(done.status()).isEqualTo(WorkflowStatus.FAILED);
		assertThat(taskOf(done, "a").status()).isEqualTo(FAILED);
		assertThat(taskOf(done, "b").status()).isEqualTo(SKIPPED);

		assertThat(mvc.get().uri("/api/v1/tasks/failed?workflowName=retrying")).hasStatusOk()
			.bodyJson()
			.isLenientlyEqualTo("""
					[{"executionId": "%s", "taskKey": "a", "status": "FAILED", "attemptCount": 2,
					  "lastError": "upstream 503 again"}]""".formatted(id));
		assertThat(mvc.get().uri("/api/v1/tasks/failed?limit=101")).hasStatus(HttpStatus.BAD_REQUEST);
	}

	@Test
	void nonRetryableFailureFailsImmediately() {
		UUID id = start("permanent", task("a"));
		UUID taskId = taskId(id, "a");

		assertThat(lifecycle.fail(taskId, claim(taskId).fencingToken(), "bad input", false)).isTrue();

		assertThat(taskOf(execution(id), "a").status()).isEqualTo(FAILED);
		assertThat(attempts(id)).singleElement().satisfies(attempt -> assertThat(attempt.retryable()).isFalse());
	}

	@Test
	void unclaimedDispatchReturnsToReady() {
		UUID id = start("unclaimed", task("a"));
		dispatch();

		clock.advance(Duration.ofSeconds(29));
		sweeper.sweep();
		assertThat(taskOf(execution(id), "a").status()).isEqualTo(DISPATCHED);

		clock.advance(Duration.ofSeconds(2));
		sweeper.sweep();
		TaskExecution task = taskOf(execution(id), "a");
		assertThat(task.status()).isEqualTo(READY);
		assertThat(task.attemptCount()).isZero();
	}

	@Test
	void everyDispatchWritesAnOutboxHintAndStaleHintsCannotClaim() {
		UUID id = start("redispatched", task("a"));
		UUID taskId = taskId(id, "a");
		dispatch();
		clock.advance(Duration.ofSeconds(31));
		sweeper.sweep();
		dispatch();

		assertThat(jdbc.sql("""
				SELECT payload->>'dispatchGeneration' FROM outbox_events
				WHERE topic = :topic AND message_key = :key AND payload->>'taskExecutionId' = :taskId ORDER BY id
				""")
			.param("topic", TaskDispatch.TOPIC)
			.param("key", id.toString())
			.param("taskId", taskId.toString())
			.query(String.class)
			.list()).containsExactly("1", "2");
		assertThat(lifecycle.claim(taskId, 1, "worker-1")).isEmpty();
		assertThat(lifecycle.claim(taskId, 2, "worker-1")).isPresent();
	}

	@Test
	void attemptPastItsDeadlineTimesOutEvenWhileHeartbeating() {
		UUID id = start("slow", new TaskDefinition("a", "echo", null, null, 10));
		UUID taskId = taskId(id, "a");
		long token = claim(taskId).fencingToken();

		clock.advance(Duration.ofSeconds(9));
		assertThat(lifecycle.heartbeat(taskId, token)).isPresent();
		sweeper.sweep();
		clock.advance(Duration.ofSeconds(1));
		sweeper.sweep();

		WorkflowExecution done = execution(id);
		assertThat(taskOf(done, "a").status()).isEqualTo(TIMED_OUT);
		assertThat(done.status()).isEqualTo(WorkflowStatus.FAILED);
		assertThat(lifecycle.complete(taskId, token, Map.of())).isFalse();
		assertThat(lifecycle.heartbeat(taskId, token)).isEmpty();
	}

	@Test
	void workflowTimeoutStopsAllOfItsTasks() {
		UUID id = start(new WorkflowDefinition("deadline", 1, 60, List.of(task("a"), task("b", "a"))));
		UUID taskId = taskId(id, "a");
		long token = claim(taskId).fencingToken();
		for (int i = 0; i < 2; i++) {
			clock.advance(Duration.ofSeconds(25));
			assertThat(lifecycle.heartbeat(taskId, token)).isPresent();
		}

		clock.advance(Duration.ofSeconds(9));
		sweeper.sweep();
		assertThat(execution(id).status()).isEqualTo(WorkflowStatus.RUNNING);

		clock.advance(Duration.ofSeconds(1));
		sweeper.sweep();
		WorkflowExecution timedOut = execution(id);
		assertThat(timedOut.status()).isEqualTo(WorkflowStatus.TIMED_OUT);
		assertThat(taskOf(timedOut, "a").status()).isEqualTo(CANCEL_REQUESTED);
		assertThat(taskOf(timedOut, "b").status()).isEqualTo(SKIPPED);

		clock.advance(Duration.ofSeconds(31));
		sweeper.sweep();
		assertThat(taskOf(execution(id), "a").status()).isEqualTo(CANCELLED);
	}

	@Test
	void cancelHonoursIfMatchAndStopsRunningWorkCooperatively() throws Exception {
		UUID id = start("cancellable", task("a"), task("b"), task("c", "a"));
		UUID runningTask = taskId(id, "a");
		long token = claim(runningTask).fencingToken();

		MvcTestResult current = mvc.get().uri("/api/v1/executions/{id}", id).exchange();
		String etag = current.getResponse().getHeader("ETag");
		assertThat(etag).isEqualTo("\"0\"");
		assertThat(cancel(id, "\"7\"")).hasStatus(HttpStatus.PRECONDITION_FAILED);
		assertThat(cancel(id, "not-a-version")).hasStatus(HttpStatus.BAD_REQUEST);

		assertThat(cancel(id, etag)).hasStatusOk().bodyJson().isLenientlyEqualTo("""
				{"status": "CANCELLING", "version": 1, "tasks": [
				  {"key": "a", "status": "CANCEL_REQUESTED"}, {"key": "b", "status": "CANCELLED"},
				  {"key": "c", "status": "SKIPPED"}]}""");
		assertThat(post(runningTask, "heartbeat", "{\"fencingToken\": " + token + "}")).hasStatusOk()
			.bodyJson()
			.isLenientlyEqualTo("{\"cancelRequested\": true}");

		assertThat(post(runningTask, "fail", "{\"fencingToken\": " + token + ", \"error\": \"interrupted\"}"))
			.hasStatus(HttpStatus.NO_CONTENT);
		assertThat(execution(id).status()).isEqualTo(WorkflowStatus.CANCELLED);
		assertThat(taskOf(execution(id), "a").status()).isEqualTo(CANCELLED);

		assertThat(cancel(id, etag)).hasStatusOk().bodyJson().extractingPath("$.status").isEqualTo("CANCELLED");
		assertThat(cancel(UUID.randomUUID(), null)).hasStatus(HttpStatus.NOT_FOUND);
	}

	@Test
	void retryResumesAFailedWorkflowFromTheFailedTask() {
		UUID id = start("resumable", new TaskDefinition("a", "echo", null, 1, null), task("b", "a"));
		UUID first = taskId(id, "a");
		lifecycle.fail(first, claim(first).fencingToken(), "bad deploy", false);
		assertThat(execution(id).status()).isEqualTo(WorkflowStatus.FAILED);

		assertThat(mvc.post().uri("/api/v1/executions/{id}/retry", id)).hasStatusOk().bodyJson().isLenientlyEqualTo("""
				{"status": "RUNNING", "tasks": [
				  {"key": "a", "status": "READY", "attemptCount": 1, "maxAttempts": 2},
				  {"key": "b", "status": "PENDING"}]}""");

		assertThat(lifecycle.complete(first, claim(first).fencingToken(), Map.of())).isTrue();
		UUID second = taskId(id, "b");
		assertThat(lifecycle.complete(second, claim(second).fencingToken(), Map.of())).isTrue();
		assertThat(execution(id).status()).isEqualTo(WorkflowStatus.COMPLETED);
		assertThat(attempts(id)).hasSize(3);

		assertThat(mvc.post().uri("/api/v1/executions/{id}/retry", id)).hasStatus(HttpStatus.CONFLICT);
		assertThat(cancel(id, null)).hasStatus(HttpStatus.CONFLICT);
	}

	private UUID start(String name, TaskDefinition... tasks) {
		return start(new WorkflowDefinition(name, 1, List.of(tasks)));
	}

	private UUID start(WorkflowDefinition definition) {
		definitions.publish(definition);
		return executions.submit(UUID.randomUUID().toString(), definition.name(), 1, Map.of()).execution().id();
	}

	/** Dispatches everything that is READY (in any test's executions), remembering each task's generation. */
	private void dispatch() {
		lifecycle.dispatchReadyTasks(100)
			.forEach(dispatch -> generations.put(dispatch.taskExecutionId(), dispatch.dispatchGeneration()));
	}

	private TaskContext claim(UUID taskId) {
		dispatch();
		return lifecycle.claim(taskId, generations.get(taskId), "worker-1").orElseThrow().task();
	}

	private MvcTestResult post(UUID taskId, String action, String json) {
		return mvc.post()
			.uri("/api/v1/worker/tasks/{taskId}/" + action, taskId)
			.header(HttpHeaders.AUTHORIZATION, TestcontainersConfiguration.basicAuth("worker"))
			.contentType(MediaType.APPLICATION_JSON)
			.content(json)
			.exchange();
	}

	private MvcTestResult cancel(UUID id, String ifMatch) {
		var request = mvc.post().uri("/api/v1/executions/{id}/cancel", id);
		return (ifMatch == null ? request : request.header("If-Match", ifMatch)).exchange();
	}

	private WorkflowExecution execution(UUID id) {
		return executions.find(id).orElseThrow();
	}

	private List<TaskAttempt> attempts(UUID id) {
		return executions.findAttempts(id).orElseThrow();
	}

	private UUID taskId(UUID executionId, String key) {
		return taskOf(execution(executionId), key).id();
	}

	private static TaskDefinition task(String key, String... dependsOn) {
		return new TaskDefinition(key, "echo", List.of(dependsOn));
	}

	private static TaskExecution taskOf(WorkflowExecution execution, String key) {
		return execution.tasks().stream().filter(task -> task.key().equals(key)).findFirst().orElseThrow();
	}

	static final class MutableClock extends Clock {

		private volatile Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);

		void advance(Duration duration) {
			now = now.plus(duration);
		}

		@Override
		public Instant instant() {
			return now;
		}

		@Override
		public ZoneId getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}
	}

	@TestConfiguration(proxyBeanMethods = false)
	static class TestClock {

		@Bean
		@Primary
		MutableClock testClock() {
			return new MutableClock();
		}
	}
}
