package com.piyush.flowforge.service;

import com.piyush.flowforge.domain.WorkflowDefinition;
import com.piyush.flowforge.domain.WorkflowExecution;
import com.piyush.flowforge.domain.WorkflowExecution.FailedTask;
import com.piyush.flowforge.domain.WorkflowExecution.Insights;
import com.piyush.flowforge.domain.WorkflowExecution.Summary;
import com.piyush.flowforge.domain.WorkflowExecution.TaskAttempt;
import com.piyush.flowforge.domain.WorkflowStatus;
import com.piyush.flowforge.repository.ExecutionRepository;
import com.piyush.flowforge.repository.ExecutionRepository.WorkflowState;
import com.piyush.flowforge.repository.WorkflowDefinitionRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
public class ExecutionService {

	public static final int MAX_INPUT_BYTES = 64 * 1024;

	private final ExecutionRepository executions;

	private final WorkflowDefinitionRepository definitions;

	private final JsonMapper jsonMapper;

	private final AuditService audit;

	private final LifecycleEvents events;

	private final Clock clock;

	private final int defaultMaxAttempts;

	private final int defaultTaskTimeoutSeconds;

	public ExecutionService(ExecutionRepository executions, WorkflowDefinitionRepository definitions,
			JsonMapper jsonMapper, AuditService audit, LifecycleEvents events, Clock clock,
			@Value("${flowforge.tasks.default-max-attempts}") int defaultMaxAttempts,
			@Value("${flowforge.tasks.default-timeout}") Duration defaultTaskTimeout) {
		this.executions = executions;
		this.definitions = definitions;
		this.jsonMapper = jsonMapper;
		this.audit = audit;
		this.events = events;
		this.clock = clock;
		this.defaultMaxAttempts = defaultMaxAttempts;
		this.defaultTaskTimeoutSeconds = Math.toIntExact(defaultTaskTimeout.toSeconds());
	}

	/**
	 * Creates an execution, or returns the existing one when the same idempotency key is replayed with the same
	 * workflow version and input. Reusing a key with different content is rejected with 409. Keys are scoped to the
	 * authenticated caller.
	 */
	@Transactional
	public Submission submit(String idempotencyKey, String workflowName, int version, Map<String, Object> input) {
		// Keys are sorted so that semantically identical JSON produces the same idempotency hash.
		String inputJson = jsonMapper.writer()
			.with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
			.writeValueAsString(input == null ? Map.of() : input);
		if (inputJson.getBytes(StandardCharsets.UTF_8).length > MAX_INPUT_BYTES) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "input exceeds " + MAX_INPUT_BYTES + " bytes");
		}
		String inputHash = sha256(version + ":" + inputJson);

		WorkflowDefinition definition = definitions.find(workflowName, version)
			.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Workflow definition not found"));

		String caller = AuditService.actorId();
		Optional<UUID> created = executions.insertExecution(caller, workflowName, version, idempotencyKey, inputHash,
				inputJson, definition.timeoutSeconds(), clock.instant(), events.currentTraceParent());
		if (created.isEmpty()) {
			UUID replayed = executions.findReplay(caller, workflowName, idempotencyKey, inputHash)
				.orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT,
						"Idempotency-Key was already used with a different request"));
			return new Submission(executions.find(replayed).orElseThrow(), false);
		}
		executions.insertTasks(created.get(), definition.tasks(), defaultMaxAttempts, defaultTaskTimeoutSeconds);
		events.workflow(created.get(), "WORKFLOW_STARTED",
				Map.of("workflowName", workflowName, "workflowVersion", version));
		audit.record("EXECUTION_STARTED", "workflow_execution", created.get().toString(),
				Map.of("workflowName", workflowName, "workflowVersion", version));
		return new Submission(executions.find(created.get()).orElseThrow(), true);
	}

	/**
	 * Unstarted tasks are cancelled at once; running tasks are asked to stop and the workflow becomes CANCELLED when
	 * they finish or their lease expires. Repeating a cancel is a no-op.
	 * @param expectedVersion optional optimistic-concurrency check ({@code If-Match}); 412 when it does not match
	 */
	@Transactional
	public WorkflowExecution cancel(UUID executionId, Long expectedVersion) {
		WorkflowState workflow = lockWorkflow(executionId);
		if (workflow.status() == WorkflowStatus.CANCELLING || workflow.status() == WorkflowStatus.CANCELLED) {
			return executions.find(executionId).orElseThrow();
		}
		if (expectedVersion != null && expectedVersion != workflow.version()) {
			throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, "Workflow execution version mismatch");
		}
		if (workflow.status() != WorkflowStatus.RUNNING) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, "Workflow execution has already finished");
		}
		executions.transitionWorkflow(executionId, WorkflowStatus.RUNNING, WorkflowStatus.CANCELLING);
		events.workflow(executionId, "WORKFLOW_CANCEL_REQUESTED", Map.of());
		executions.stopUnfinishedTasks(executionId);
		executions.finishWorkflowIfAllTasksTerminal(executionId)
			.ifPresent(finished -> events.workflowFinished(executionId, finished.workflowName(), finished.status()));
		audit.record("EXECUTION_CANCEL_REQUESTED", "workflow_execution", executionId.toString(), Map.of());
		return executions.find(executionId).orElseThrow();
	}

	/** Re-runs a FAILED workflow: failed and timed-out tasks get one more attempt, skipped tasks become runnable. */
	@Transactional
	public WorkflowExecution resume(UUID executionId) {
		if (!lockWorkflow(executionId).status().isResumable()) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, "Only FAILED workflow executions can be retried");
		}
		executions.resumeWorkflow(executionId, clock.instant());
		executions.resumeFailedTasks(executionId);
		executions.promoteUnblockedTasks(executionId);
		events.workflow(executionId, "WORKFLOW_RETRIED", Map.of());
		audit.record("EXECUTION_RETRIED", "workflow_execution", executionId.toString(), Map.of());
		return executions.find(executionId).orElseThrow();
	}

	@Transactional(readOnly = true)
	public List<UUID> findTimedOutWorkflows(int limit) {
		return executions.findTimedOutWorkflows(clock.instant(), limit);
	}

	/** Re-checks a sweeper candidate under lock; a RUNNING workflow past its timeout stops all of its tasks. */
	@Transactional
	public void timeOutIfDue(UUID executionId) {
		Optional<WorkflowState> workflow = executions.lockWorkflow(executionId);
		if (workflow.isPresent() && workflow.get().status() == WorkflowStatus.RUNNING
				&& workflow.get().timeoutAt() != null && !workflow.get().timeoutAt().isAfter(clock.instant())) {
			executions.transitionWorkflow(executionId, WorkflowStatus.RUNNING, WorkflowStatus.TIMED_OUT);
			events.workflowFinished(executionId, workflow.get().workflowName(), WorkflowStatus.TIMED_OUT);
			executions.stopUnfinishedTasks(executionId);
		}
	}

	@Transactional(readOnly = true)
	public List<Summary> findSummaries(String workflowName, WorkflowStatus status, int limit, int offset) {
		return executions.findSummaries(workflowName, status, limit, offset);
	}

	@Transactional(readOnly = true)
	public Map<WorkflowStatus, Long> countByStatus() {
		return executions.countByStatus();
	}

	/** Bucket width and count for each insights window. */
	public enum InsightsWindow {

		HOUR(Duration.ofMinutes(5), 12), DAY(Duration.ofHours(1), 24), WEEK(Duration.ofHours(6), 28);

		final Duration bucket;

		final int buckets;

		InsightsWindow(Duration bucket, int buckets) {
			this.bucket = bucket;
			this.buckets = buckets;
		}
	}

	/** The last bucket contains now, so the newest finishes are always included. */
	@Transactional(readOnly = true)
	public Insights insights(InsightsWindow window, String workflowName) {
		long bucketMillis = window.bucket.toMillis();
		Instant end = Instant.ofEpochMilli((clock.millis() / bucketMillis + 1) * bucketMillis);
		return executions.insights(end.minus(window.bucket.multipliedBy(window.buckets)), window.bucket,
				window.buckets, workflowName);
	}

	@Transactional(readOnly = true)
	public List<FailedTask> findFailedTasks(String workflowName, int limit, int offset) {
		return executions.findFailedTasks(workflowName, limit, offset);
	}

	private WorkflowState lockWorkflow(UUID executionId) {
		return executions.lockWorkflow(executionId)
			.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Workflow execution not found"));
	}

	/** One snapshot for the workflow row and its tasks, so a concurrent transition is never seen half-applied. */
	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public Optional<WorkflowExecution> find(UUID executionId) {
		return executions.find(executionId);
	}

	@Transactional(readOnly = true)
	public Optional<List<TaskAttempt>> findAttempts(UUID executionId) {
		return executions.exists(executionId) ? Optional.of(executions.findAttempts(executionId)) : Optional.empty();
	}

	private static String sha256(String value) {
		try {
			return HexFormat.of()
				.formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException("SHA-256 is required on every Java platform", ex);
		}
	}

	public record Submission(WorkflowExecution execution, boolean created) {
	}
}
