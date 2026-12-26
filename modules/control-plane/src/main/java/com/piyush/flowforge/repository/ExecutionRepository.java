package com.piyush.flowforge.repository;

import com.piyush.flowforge.domain.TaskStatus;
import com.piyush.flowforge.domain.WorkflowDefinition.TaskDefinition;
import com.piyush.flowforge.domain.WorkflowExecution;
import com.piyush.flowforge.domain.WorkflowExecution.FailedTask;
import com.piyush.flowforge.domain.WorkflowExecution.Insights;
import com.piyush.flowforge.domain.WorkflowExecution.Summary;
import com.piyush.flowforge.domain.WorkflowExecution.TaskAttempt;
import com.piyush.flowforge.domain.WorkflowExecution.TaskExecution;
import com.piyush.flowforge.domain.WorkflowStatus;
import com.piyush.flowforge.taskspi.TaskContext;
import com.piyush.flowforge.taskspi.TaskDispatch;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * All SQL for workflow executions, task executions and task attempts. Every status update is a conditional
 * {@code UPDATE ... WHERE status = :expected}, checked against the domain state machines first. Decision times
 * ({@code now}, leases, deadlines, retry times) are passed in from the application {@code Clock}; database
 * {@code now()} is used only for audit timestamps.
 */
@Repository
public class ExecutionRepository {

	private static final TypeReference<Map<String, Object>> JSON_OBJECT = new TypeReference<>() {
	};

	private static final TypeReference<List<String>> JSON_STRING_ARRAY = new TypeReference<>() {
	};

	private static final List<String> TERMINAL_TASK_STATUSES = Arrays.stream(TaskStatus.values())
		.filter(TaskStatus::isTerminal)
		.map(Enum::name)
		.toList();

	private final JdbcClient jdbc;

	private final JsonMapper jsonMapper;

	public ExecutionRepository(JdbcClient jdbc, JsonMapper jsonMapper) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
	}

	public record WorkflowState(String workflowName, WorkflowStatus status, long version, Instant timeoutAt) {
	}

	public record TaskState(UUID executionId, String handlerType, TaskStatus status, int attemptCount, int maxAttempts,
			Long fencingToken, Instant leaseExpiresAt, Instant deadlineAt, Instant nextAttemptAt) {
	}

	/** A claimed attempt and how long the task waited between dispatch and claim. */
	public record ClaimedTask(TaskContext context, Duration queueWait) {
	}

	// ---------------------------------------------------------------- creation and queries

	/**
	 * @return the new execution id, or empty if the idempotency key is already taken (including by a concurrent
	 * transaction, which this insert waits for)
	 */
	public Optional<UUID> insertExecution(String callerId, String workflowName, int version, String idempotencyKey, String inputHash,
			String inputJson, Integer timeoutSeconds, Instant now, String traceParent) {
		return jdbc.sql("""
				INSERT INTO workflow_executions
				    (workflow_name, workflow_version, status, caller_id, idempotency_key, input_hash, input_json,
				     timeout_seconds, timeout_at, trace_parent)
				VALUES (:name, :version, :status, :caller, :key, :hash, CAST(:input AS jsonb), :timeoutSeconds,
				        CAST(:now AS timestamptz) + :timeoutSeconds * interval '1 second', :traceParent)
				ON CONFLICT ON CONSTRAINT uq_workflow_executions_idempotency DO NOTHING
				RETURNING id
				""")
			.param("name", workflowName)
			.param("version", version)
			.param("status", WorkflowStatus.RUNNING.name())
			.param("caller", callerId)
			.param("key", idempotencyKey)
			.param("hash", inputHash)
			.param("input", inputJson)
			.param("timeoutSeconds", timeoutSeconds, Types.INTEGER)
			.param("now", timestamp(now))
			.param("traceParent", traceParent, Types.VARCHAR)
			.query(UUID.class)
			.optional();
	}

	public Optional<UUID> findReplay(String callerId, String workflowName, String idempotencyKey, String inputHash) {
		return jdbc.sql("""
				SELECT id FROM workflow_executions
				WHERE caller_id = :caller AND workflow_name = :name AND idempotency_key = :key AND input_hash = :hash
				""")
			.param("caller", callerId)
			.param("name", workflowName)
			.param("key", idempotencyKey)
			.param("hash", inputHash)
			.query(UUID.class)
			.optional();
	}

	/** Root tasks are inserted READY so they are dispatchable as soon as the creating transaction commits. */
	public void insertTasks(UUID executionId, List<TaskDefinition> tasks, int defaultMaxAttempts,
			int defaultTimeoutSeconds) {
		for (TaskDefinition task : tasks) {
			jdbc.sql("""
					INSERT INTO task_executions
					    (workflow_execution_id, task_key, handler_type, depends_on, status, max_attempts, timeout_seconds)
					VALUES (:executionId, :key, :handlerType, CAST(:dependsOn AS jsonb), :status, :maxAttempts, :timeout)
					""")
				.param("executionId", executionId)
				.param("key", task.key())
				.param("handlerType", task.handlerType())
				.param("dependsOn", jsonMapper.writeValueAsString(task.dependsOn()))
				.param("status", (task.dependsOn().isEmpty() ? TaskStatus.READY : TaskStatus.PENDING).name())
				.param("maxAttempts", task.maxAttempts() == null ? defaultMaxAttempts : task.maxAttempts())
				.param("timeout", task.timeoutSeconds() == null ? defaultTimeoutSeconds : task.timeoutSeconds())
				.update();
		}
	}

	public Optional<WorkflowExecution> find(UUID executionId) {
		List<TaskExecution> tasks = jdbc.sql("""
				SELECT id, task_key, handler_type, depends_on::text, status, attempt_count, max_attempts,
				       next_attempt_at, output_json::text
				FROM task_executions WHERE workflow_execution_id = :executionId ORDER BY task_key
				""")
			.param("executionId", executionId)
			.query((rs, rowNum) -> new TaskExecution(rs.getObject("id", UUID.class), rs.getString("task_key"),
					rs.getString("handler_type"), jsonMapper.readValue(rs.getString("depends_on"), JSON_STRING_ARRAY),
					TaskStatus.valueOf(rs.getString("status")), rs.getInt("attempt_count"), rs.getInt("max_attempts"),
					instant(rs, "next_attempt_at"), readObject(rs.getString("output_json"))))
			.list();

		return jdbc.sql("""
				SELECT id, workflow_name, workflow_version, status, version, input_json::text, timeout_at,
				       created_at, updated_at, split_part(trace_parent, '-', 2) AS trace_id
				FROM workflow_executions WHERE id = :executionId
				""")
			.param("executionId", executionId)
			.query((rs, rowNum) -> new WorkflowExecution(rs.getObject("id", UUID.class), rs.getString("workflow_name"),
					rs.getInt("workflow_version"), WorkflowStatus.valueOf(rs.getString("status")),
					rs.getLong("version"), readObject(rs.getString("input_json")), instant(rs, "timeout_at"),
					instant(rs, "created_at"), instant(rs, "updated_at"), tasks, rs.getString("trace_id")))
			.optional();
	}

	public boolean exists(UUID executionId) {
		return jdbc.sql("SELECT EXISTS (SELECT 1 FROM workflow_executions WHERE id = :executionId)")
			.param("executionId", executionId)
			.query(Boolean.class)
			.single();
	}

	public List<TaskAttempt> findAttempts(UUID executionId) {
		return jdbc.sql("""
				SELECT t.task_key, a.attempt_number, a.status, a.worker_id, a.started_at, a.finished_at,
				       a.retryable, a.error_message
				FROM task_attempts a JOIN task_executions t ON t.id = a.task_execution_id
				WHERE t.workflow_execution_id = :executionId
				ORDER BY a.started_at, t.task_key, a.attempt_number
				""")
			.param("executionId", executionId)
			.query((rs, rowNum) -> new TaskAttempt(rs.getString("task_key"), rs.getInt("attempt_number"),
					TaskStatus.valueOf(rs.getString("status")), rs.getString("worker_id"), instant(rs, "started_at"),
					instant(rs, "finished_at"), rs.getObject("retryable", Boolean.class),
					rs.getString("error_message")))
			.list();
	}

	// ponytail: sorts all matching executions by created_at; add an index on (created_at) once history grows large.
	public List<Summary> findSummaries(String workflowName, WorkflowStatus status, int limit, int offset) {
		return jdbc.sql("""
				SELECT w.id, w.workflow_name, w.workflow_version, w.status, w.created_at, w.updated_at,
				       count(t.id) AS total_tasks,
				       count(t.id) FILTER (WHERE t.status = 'SUCCEEDED') AS succeeded_tasks,
				       count(t.id) FILTER (WHERE t.status IN ('FAILED', 'TIMED_OUT')) AS failed_tasks,
				       count(t.id) FILTER (WHERE t.status IN ('DISPATCHED', 'RUNNING', 'RETRY_WAIT', 'CANCEL_REQUESTED'))
				           AS active_tasks
				FROM workflow_executions w LEFT JOIN task_executions t ON t.workflow_execution_id = w.id
				WHERE (CAST(:workflowName AS varchar) IS NULL OR w.workflow_name = :workflowName)
				  AND (CAST(:status AS varchar) IS NULL OR w.status = :status)
				GROUP BY w.id
				ORDER BY w.created_at DESC, w.id
				LIMIT :limit OFFSET :offset
				""")
			.param("workflowName", workflowName, Types.VARCHAR)
			.param("status", status == null ? null : status.name(), Types.VARCHAR)
			.param("limit", limit)
			.param("offset", offset)
			.query((rs, rowNum) -> new Summary(rs.getObject("id", UUID.class), rs.getString("workflow_name"),
					rs.getInt("workflow_version"), WorkflowStatus.valueOf(rs.getString("status")),
					instant(rs, "created_at"), instant(rs, "updated_at"), rs.getInt("total_tasks"),
					rs.getInt("succeeded_tasks"), rs.getInt("failed_tasks"), rs.getInt("active_tasks")))
			.list();
	}

	/** Execution count for every workflow status, including those with none. */
	public Map<WorkflowStatus, Long> countByStatus() {
		Map<WorkflowStatus, Long> counts = new EnumMap<>(WorkflowStatus.class);
		for (WorkflowStatus status : WorkflowStatus.values()) {
			counts.put(status, 0L);
		}
		jdbc.sql("SELECT status, count(*) AS executions FROM workflow_executions GROUP BY status")
			.query(rs -> {
				counts.put(WorkflowStatus.valueOf(rs.getString("status")), rs.getLong("executions"));
			});
		return counts;
	}

	// ponytail: scans executions updated in the window; add an index on (updated_at) once history grows large.
	public Insights insights(Instant from, Duration bucket, int buckets, String workflowName) {
		Instant to = from.plus(bucket.multipliedBy(buckets));
		String finished = """
				WITH finished AS (
				    SELECT workflow_name, status, updated_at,
				           EXTRACT(EPOCH FROM updated_at - created_at) * 1000 AS millis
				    FROM workflow_executions
				    WHERE status IN ('COMPLETED', 'FAILED', 'TIMED_OUT', 'CANCELLED')
				      AND updated_at >= :from AND updated_at < :to
				      AND (CAST(:workflowName AS varchar) IS NULL OR workflow_name = :workflowName))
				""";
		String outcomes = """
				count(f.status) FILTER (WHERE f.status = 'COMPLETED') AS completed,
				count(f.status) FILTER (WHERE f.status = 'FAILED') AS failed,
				count(f.status) FILTER (WHERE f.status = 'TIMED_OUT') AS timed_out,
				count(f.status) FILTER (WHERE f.status = 'CANCELLED') AS cancelled,
				CAST(round(percentile_cont(0.5) WITHIN GROUP (ORDER BY f.millis)) AS bigint) AS p50,
				CAST(round(percentile_cont(0.95) WITHIN GROUP (ORDER BY f.millis)) AS bigint) AS p95
				""";
		List<Insights.Outcomes> series = jdbc.sql(finished + """
				SELECT to_char(b.start AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"') AS grp,
				""" + outcomes + """
				FROM generate_series(CAST(:from AS timestamptz), CAST(:to AS timestamptz) - make_interval(secs => :bucketSeconds),
				                     make_interval(secs => :bucketSeconds)) AS b(start)
				LEFT JOIN finished f ON f.updated_at >= b.start AND f.updated_at < b.start + make_interval(secs => :bucketSeconds)
				GROUP BY b.start ORDER BY b.start
				""")
			.param("from", timestamp(from))
			.param("to", timestamp(to))
			.param("bucketSeconds", bucket.toSeconds())
			.param("workflowName", workflowName, Types.VARCHAR)
			.query(ExecutionRepository::outcomes)
			.list();
		List<Insights.Outcomes> workflows = jdbc.sql(finished + "SELECT f.workflow_name AS grp, " + outcomes + """
				FROM finished f GROUP BY f.workflow_name ORDER BY count(*) DESC, f.workflow_name LIMIT 50
				""")
			.param("from", timestamp(from))
			.param("to", timestamp(to))
			.param("workflowName", workflowName, Types.VARCHAR)
			.query(ExecutionRepository::outcomes)
			.list();
		Insights.Outcomes total = jdbc.sql(finished + "SELECT 'total' AS grp, " + outcomes + "FROM finished f")
			.param("from", timestamp(from))
			.param("to", timestamp(to))
			.param("workflowName", workflowName, Types.VARCHAR)
			.query(ExecutionRepository::outcomes)
			.single();
		return new Insights(from, to, bucket.toSeconds(), total, series, workflows);
	}

	private static Insights.Outcomes outcomes(ResultSet rs, int rowNum) throws SQLException {
		return new Insights.Outcomes(rs.getString("grp"), rs.getLong("completed"), rs.getLong("failed"),
				rs.getLong("timed_out"), rs.getLong("cancelled"), rs.getObject("p50", Long.class),
				rs.getObject("p95", Long.class));
	}

	public List<FailedTask> findFailedTasks(String workflowName, int limit, int offset) {
		return jdbc.sql("""
				SELECT w.id AS execution_id, w.workflow_name, t.id AS task_id, t.task_key, t.handler_type, t.status,
				       t.attempt_count, t.updated_at,
				       (SELECT a.error_message FROM task_attempts a WHERE a.task_execution_id = t.id
				        ORDER BY a.attempt_number DESC LIMIT 1) AS last_error
				FROM task_executions t JOIN workflow_executions w ON w.id = t.workflow_execution_id
				WHERE t.status IN ('FAILED', 'TIMED_OUT')
				  AND (CAST(:workflowName AS varchar) IS NULL OR w.workflow_name = :workflowName)
				ORDER BY t.updated_at DESC, t.id
				LIMIT :limit OFFSET :offset
				""")
			.param("workflowName", workflowName, Types.VARCHAR)
			.param("limit", limit)
			.param("offset", offset)
			.query((rs, rowNum) -> new FailedTask(rs.getObject("execution_id", UUID.class),
					rs.getString("workflow_name"), rs.getObject("task_id", UUID.class), rs.getString("task_key"),
					rs.getString("handler_type"), TaskStatus.valueOf(rs.getString("status")),
					rs.getInt("attempt_count"), rs.getString("last_error"), instant(rs, "updated_at")))
			.list();
	}

	// ---------------------------------------------------------------- dispatch, claim and heartbeat

	/**
	 * SKIP LOCKED lets concurrent dispatchers claim disjoint sets of READY tasks without blocking each other. A task
	 * not claimed by {@code claimDeadline} is returned to READY by the sweeper.
	 */
	public List<TaskDispatch> dispatchReadyTasks(int limit, Instant claimDeadline) {
		TaskStatus.READY.requireTransition(TaskStatus.DISPATCHED);
		return jdbc.sql("""
				UPDATE task_executions
				SET status = 'DISPATCHED', lease_expires_at = :claimDeadline,
				    dispatch_generation = dispatch_generation + 1, updated_at = now()
				WHERE id IN (
				    SELECT id FROM task_executions WHERE status = 'READY'
				    ORDER BY updated_at LIMIT :limit FOR UPDATE SKIP LOCKED)
				RETURNING id, workflow_execution_id, handler_type, dispatch_generation
				""")
			.param("claimDeadline", timestamp(claimDeadline))
			.param("limit", limit)
			.query((rs, rowNum) -> new TaskDispatch(TaskDispatch.CURRENT_VERSION, rs.getObject("id", UUID.class),
					rs.getObject("workflow_execution_id", UUID.class), rs.getString("handler_type"),
					rs.getLong("dispatch_generation")))
			.list();
	}

	/**
	 * Starts a new attempt with a fresh, strictly increasing fencing token and a lease. Empty if the task is no longer
	 * DISPATCHED under {@code dispatchGeneration} (another worker claimed it, or it was cancelled or re-dispatched).
	 */
	public Optional<ClaimedTask> claim(UUID taskId, long dispatchGeneration, String workerId, Instant now,
			Instant leaseExpiresAt) {
		TaskStatus.DISPATCHED.requireTransition(TaskStatus.RUNNING);
		record Claimed(UUID executionId, String taskKey, String handlerType, int attempt, long fencingToken,
				Instant deadline, double queueWaitSeconds) {
		}
		// The CTE reads the row as it was before this update: updated_at is still the dispatch time.
		Optional<Claimed> claimed = jdbc.sql("""
				WITH dispatched AS (SELECT updated_at FROM task_executions WHERE id = :taskId)
				UPDATE task_executions
				SET status = 'RUNNING', attempt_count = attempt_count + 1,
				    active_fencing_token = nextval('task_fencing_token_seq'),
				    lease_expires_at = :leaseExpiresAt,
				    deadline_at = CAST(:now AS timestamptz) + timeout_seconds * interval '1 second',
				    updated_at = now()
				WHERE id = :taskId AND status = 'DISPATCHED' AND dispatch_generation = :generation
				RETURNING workflow_execution_id, task_key, handler_type, attempt_count, active_fencing_token, deadline_at,
				          EXTRACT(EPOCH FROM now() - (SELECT updated_at FROM dispatched)) AS queue_wait_seconds
				""")
			.param("taskId", taskId)
			.param("generation", dispatchGeneration)
			.param("now", timestamp(now))
			.param("leaseExpiresAt", timestamp(leaseExpiresAt))
			.query((rs, rowNum) -> new Claimed(rs.getObject("workflow_execution_id", UUID.class),
					rs.getString("task_key"), rs.getString("handler_type"), rs.getInt("attempt_count"),
					rs.getLong("active_fencing_token"), instant(rs, "deadline_at"),
					rs.getDouble("queue_wait_seconds")))
			.optional();

		return claimed.map(attempt -> {
			jdbc.sql("""
					INSERT INTO task_attempts (task_execution_id, attempt_number, fencing_token, status, worker_id)
					VALUES (:taskId, :attempt, :token, 'RUNNING', :workerId)
					""")
				.param("taskId", taskId)
				.param("attempt", attempt.attempt())
				.param("token", attempt.fencingToken())
				.param("workerId", workerId)
				.update();

			Map<String, Object> workflowInput = readObject(
					jdbc.sql("SELECT input_json::text FROM workflow_executions WHERE id = :executionId")
						.param("executionId", attempt.executionId())
						.query(String.class)
						.single());

			Map<String, Map<String, Object>> dependencyOutputs = new LinkedHashMap<>();
			jdbc.sql("""
					SELECT d.task_key, d.output_json::text
					FROM task_executions t
					JOIN task_executions d
					  ON d.workflow_execution_id = t.workflow_execution_id AND t.depends_on @> to_jsonb(d.task_key)
					WHERE t.id = :taskId ORDER BY d.task_key
					""")
				.param("taskId", taskId)
				.query(rs -> {
					dependencyOutputs.put(rs.getString("task_key"), readObject(rs.getString("output_json")));
				});

			return new ClaimedTask(new TaskContext(attempt.executionId(), taskId, attempt.taskKey(),
					attempt.handlerType(), attempt.attempt(), attempt.fencingToken(), attempt.deadline(), workflowInput,
					dependencyOutputs), seconds(attempt.queueWaitSeconds()));
		});
	}

	/** @return the task's status if the token still owns it; empty if the token is stale */
	public Optional<TaskStatus> renewLease(UUID taskId, long fencingToken, Instant leaseExpiresAt) {
		return jdbc.sql("""
				UPDATE task_executions SET lease_expires_at = :leaseExpiresAt
				WHERE id = :taskId AND active_fencing_token = :token AND status IN ('RUNNING', 'CANCEL_REQUESTED')
				RETURNING status
				""")
			.param("leaseExpiresAt", timestamp(leaseExpiresAt))
			.param("taskId", taskId)
			.param("token", fencingToken)
			.query((rs, rowNum) -> TaskStatus.valueOf(rs.getString("status")))
			.optional();
	}

	// ---------------------------------------------------------------- locking and task transitions

	/**
	 * Locks the parent workflow row, then the task row (always in that order). Every status change of a claimed task
	 * happens under these locks, serializing it with fan-in evaluation, cancellation, heartbeats and the sweeper.
	 */
	public Optional<TaskState> lockTask(UUID taskId) {
		Optional<UUID> executionId = jdbc.sql("""
				SELECT w.id FROM workflow_executions w
				JOIN task_executions t ON t.workflow_execution_id = w.id
				WHERE t.id = :taskId
				FOR UPDATE OF w
				""")
			.param("taskId", taskId)
			.query(UUID.class)
			.optional();
		if (executionId.isEmpty()) {
			return Optional.empty();
		}
		return jdbc.sql("""
				SELECT workflow_execution_id, handler_type, status, attempt_count, max_attempts, active_fencing_token,
				       lease_expires_at, deadline_at, next_attempt_at
				FROM task_executions WHERE id = :taskId
				FOR UPDATE
				""")
			.param("taskId", taskId)
			.query((rs, rowNum) -> new TaskState(rs.getObject("workflow_execution_id", UUID.class),
					rs.getString("handler_type"), TaskStatus.valueOf(rs.getString("status")),
					rs.getInt("attempt_count"), rs.getInt("max_attempts"),
					rs.getObject("active_fencing_token", Long.class), instant(rs, "lease_expires_at"),
					instant(rs, "deadline_at"), instant(rs, "next_attempt_at")))
			.optional();
	}

	/**
	 * Ends the current attempt. Only the holder of the active fencing token can do this, so a stale (zombie) worker
	 * never changes state.
	 * @return how long the attempt ran, or empty if the token is stale or the task is no longer in {@code from}
	 */
	public Optional<Duration> finishAttempt(UUID taskId, long fencingToken, TaskStatus from, TaskStatus outcome,
			String outputJson, String errorMessage, Boolean retryable, Instant nextAttemptAt) {
		from.requireTransition(outcome);
		int updated = jdbc.sql("""
				UPDATE task_executions
				SET status = :outcome, output_json = CAST(:output AS jsonb), next_attempt_at = :nextAttemptAt,
				    lease_expires_at = NULL, deadline_at = NULL, updated_at = now()
				WHERE id = :taskId AND status = :from AND active_fencing_token = :token
				""")
			.param("outcome", outcome.name())
			.param("output", outputJson, Types.VARCHAR)
			.param("nextAttemptAt", timestamp(nextAttemptAt), Types.TIMESTAMP_WITH_TIMEZONE)
			.param("taskId", taskId)
			.param("from", from.name())
			.param("token", fencingToken)
			.update();
		if (updated == 0) {
			return Optional.empty();
		}
		double seconds = jdbc.sql("""
				UPDATE task_attempts SET status = :status, finished_at = now(), error_message = :error,
				                         retryable = :retryable
				WHERE fencing_token = :token
				RETURNING EXTRACT(EPOCH FROM finished_at - started_at)
				""")
			.param("status", attemptStatus(outcome).name())
			.param("error", errorMessage, Types.VARCHAR)
			.param("retryable", retryable, Types.BOOLEAN)
			.param("token", fencingToken)
			.query(Double.class)
			.single();
		return Optional.of(seconds(seconds));
	}

	/** How an attempt ended when its task moved to {@code taskOutcome}: re-queued or retrying attempts failed. */
	public static TaskStatus attemptStatus(TaskStatus taskOutcome) {
		return switch (taskOutcome) {
			case SUCCEEDED, TIMED_OUT, CANCELLED -> taskOutcome;
			default -> TaskStatus.FAILED;
		};
	}

	/** Status-only transition for tasks without an active attempt (DISPATCHED or RETRY_WAIT back to READY). */
	public boolean transition(UUID taskId, TaskStatus from, TaskStatus to) {
		from.requireTransition(to);
		return jdbc.sql("""
				UPDATE task_executions
				SET status = :to, lease_expires_at = NULL, next_attempt_at = NULL, updated_at = now()
				WHERE id = :taskId AND status = :from
				""")
			.param("to", to.name())
			.param("taskId", taskId)
			.param("from", from.name())
			.update() == 1;
	}

	public void promoteUnblockedTasks(UUID executionId) {
		TaskStatus.PENDING.requireTransition(TaskStatus.READY);
		jdbc.sql("""
				UPDATE task_executions t SET status = 'READY', updated_at = now()
				WHERE t.workflow_execution_id = :executionId AND t.status = 'PENDING'
				  AND NOT EXISTS (
				      SELECT 1 FROM task_executions d
				      WHERE d.workflow_execution_id = t.workflow_execution_id
				        AND t.depends_on @> to_jsonb(d.task_key)
				        AND d.status <> 'SUCCEEDED')
				""")
			.param("executionId", executionId)
			.update();
	}

	/**
	 * Fail-fast: tasks that have not started are skipped; DISPATCHED, RUNNING and RETRY_WAIT tasks are allowed to
	 * finish.
	 */
	public void skipUnstartedTasks(UUID executionId) {
		TaskStatus.PENDING.requireTransition(TaskStatus.SKIPPED);
		TaskStatus.READY.requireTransition(TaskStatus.SKIPPED);
		jdbc.sql("""
				UPDATE task_executions SET status = 'SKIPPED', updated_at = now()
				WHERE workflow_execution_id = :executionId AND status IN ('PENDING', 'READY')
				""")
			.param("executionId", executionId)
			.update();
	}

	/**
	 * Cancellation and workflow timeout: unstarted work is skipped or cancelled; RUNNING tasks become
	 * CANCEL_REQUESTED and keep their lease, so the worker can finish or the sweeper can cancel them on expiry.
	 */
	public void stopUnfinishedTasks(UUID executionId) {
		TaskStatus.PENDING.requireTransition(TaskStatus.SKIPPED);
		TaskStatus.READY.requireTransition(TaskStatus.CANCELLED);
		TaskStatus.DISPATCHED.requireTransition(TaskStatus.CANCELLED);
		TaskStatus.RETRY_WAIT.requireTransition(TaskStatus.CANCELLED);
		TaskStatus.RUNNING.requireTransition(TaskStatus.CANCEL_REQUESTED);
		jdbc.sql("""
				UPDATE task_executions
				SET status = CASE status WHEN 'PENDING' THEN 'SKIPPED'
				                         WHEN 'RUNNING' THEN 'CANCEL_REQUESTED'
				                         ELSE 'CANCELLED' END,
				    lease_expires_at = CASE WHEN status = 'RUNNING' THEN lease_expires_at END,
				    next_attempt_at = NULL,
				    updated_at = now()
				WHERE workflow_execution_id = :executionId
				  AND status IN ('PENDING', 'READY', 'DISPATCHED', 'RETRY_WAIT', 'RUNNING')
				""")
			.param("executionId", executionId)
			.update();
	}

	/**
	 * Operator resume: failed and timed-out tasks get one more attempt, skipped tasks return to PENDING, and
	 * {@link #promoteUnblockedTasks} then makes runnable whatever has all dependencies satisfied.
	 */
	public void resumeFailedTasks(UUID executionId) {
		TaskStatus.FAILED.resumeTarget();
		TaskStatus.TIMED_OUT.resumeTarget();
		TaskStatus.SKIPPED.resumeTarget();
		jdbc.sql("""
				UPDATE task_executions
				SET status = CASE WHEN status = 'SKIPPED' THEN 'PENDING' ELSE 'READY' END,
				    max_attempts = CASE WHEN status = 'SKIPPED' THEN max_attempts ELSE attempt_count + 1 END,
				    output_json = NULL,
				    updated_at = now()
				WHERE workflow_execution_id = :executionId AND status IN ('FAILED', 'TIMED_OUT', 'SKIPPED')
				""")
			.param("executionId", executionId)
			.update();
	}

	// ---------------------------------------------------------------- workflow transitions

	public Optional<WorkflowState> lockWorkflow(UUID executionId) {
		return jdbc.sql("""
				SELECT workflow_name, status, version, timeout_at FROM workflow_executions
				WHERE id = :executionId FOR UPDATE
				""")
			.param("executionId", executionId)
			.query((rs, rowNum) -> new WorkflowState(rs.getString("workflow_name"),
					WorkflowStatus.valueOf(rs.getString("status")), rs.getLong("version"), instant(rs, "timeout_at")))
			.optional();
	}

	public boolean transitionWorkflow(UUID executionId, WorkflowStatus from, WorkflowStatus to) {
		from.requireTransition(to);
		return jdbc.sql("""
				UPDATE workflow_executions SET status = :to, version = version + 1, updated_at = now()
				WHERE id = :executionId AND status = :from
				""")
			.param("to", to.name())
			.param("executionId", executionId)
			.param("from", from.name())
			.update() == 1;
	}

	/** FAILED -> RUNNING; the workflow timeout restarts from {@code now} with its original length. */
	public boolean resumeWorkflow(UUID executionId, Instant now) {
		if (!WorkflowStatus.FAILED.isResumable()) {
			throw new IllegalStateException("FAILED workflows must be resumable");
		}
		return jdbc.sql("""
				UPDATE workflow_executions
				SET status = 'RUNNING', version = version + 1, updated_at = now(),
				    timeout_at = CAST(:now AS timestamptz) + timeout_seconds * interval '1 second'
				WHERE id = :executionId AND status = 'FAILED'
				""")
			.param("now", timestamp(now))
			.param("executionId", executionId)
			.update() == 1;
	}

	/**
	 * RUNNING ends COMPLETED or FAILED, CANCELLING ends CANCELLED, once every task is terminal.
	 * @return the workflow with its terminal status, or empty if it did not finish now
	 */
	public Optional<WorkflowState> finishWorkflowIfAllTasksTerminal(UUID executionId) {
		record Counts(long open, long unsuccessful) {
		}
		Counts counts = jdbc.sql("""
				SELECT count(*) FILTER (WHERE status NOT IN (:terminal)) AS open_tasks,
				       count(*) FILTER (WHERE status <> 'SUCCEEDED') AS unsuccessful_tasks
				FROM task_executions WHERE workflow_execution_id = :executionId
				""")
			.param("terminal", TERMINAL_TASK_STATUSES)
			.param("executionId", executionId)
			.query((rs, rowNum) -> new Counts(rs.getLong("open_tasks"), rs.getLong("unsuccessful_tasks")))
			.single();
		if (counts.open() > 0) {
			return Optional.empty();
		}
		WorkflowState current = jdbc.sql("""
				SELECT workflow_name, status, version, timeout_at FROM workflow_executions WHERE id = :executionId
				""")
			.param("executionId", executionId)
			.query((rs, rowNum) -> new WorkflowState(rs.getString("workflow_name"),
					WorkflowStatus.valueOf(rs.getString("status")), rs.getLong("version"), instant(rs, "timeout_at")))
			.single();
		WorkflowStatus outcome = switch (current.status()) {
			case RUNNING -> counts.unsuccessful() == 0 ? WorkflowStatus.COMPLETED : WorkflowStatus.FAILED;
			case CANCELLING -> WorkflowStatus.CANCELLED;
			default -> null;
		};
		if (outcome == null || !transitionWorkflow(executionId, current.status(), outcome)) {
			return Optional.empty();
		}
		return Optional.of(new WorkflowState(current.workflowName(), outcome, current.version() + 1,
				current.timeoutAt()));
	}

	// ---------------------------------------------------------------- sweeper candidates

	/** Tasks with an expired claim window, lease or deadline, or a retry that is due. */
	public List<UUID> findDueTasks(Instant now, int limit) {
		return jdbc.sql("""
				SELECT id FROM task_executions
				WHERE (status IN ('DISPATCHED', 'RUNNING', 'CANCEL_REQUESTED') AND lease_expires_at <= :now)
				   OR (status IN ('RUNNING', 'CANCEL_REQUESTED') AND deadline_at <= :now)
				   OR (status = 'RETRY_WAIT' AND next_attempt_at <= :now)
				LIMIT :limit
				""")
			.param("now", timestamp(now))
			.param("limit", limit)
			.query(UUID.class)
			.list();
	}

	public List<UUID> findTimedOutWorkflows(Instant now, int limit) {
		return jdbc.sql("SELECT id FROM workflow_executions WHERE status = 'RUNNING' AND timeout_at <= :now LIMIT :limit")
			.param("now", timestamp(now))
			.param("limit", limit)
			.query(UUID.class)
			.list();
	}

	// ---------------------------------------------------------------- helpers

	private Map<String, Object> readObject(String json) {
		return json == null ? null : jsonMapper.readValue(json, JSON_OBJECT);
	}

	private static Duration seconds(double seconds) {
		return Duration.ofNanos(Math.round(seconds * 1_000_000_000));
	}

	private static OffsetDateTime timestamp(Instant instant) {
		return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
	}

	private static Instant instant(ResultSet rs, String column) throws SQLException {
		Timestamp timestamp = rs.getTimestamp(column);
		return timestamp == null ? null : timestamp.toInstant();
	}
}
