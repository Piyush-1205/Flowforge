package com.piyush.flowforge.persistence;

import com.piyush.flowforge.domain.TaskStatus;
import com.piyush.flowforge.domain.WorkflowDefinition.TaskDefinition;
import com.piyush.flowforge.domain.WorkflowExecution;
import com.piyush.flowforge.domain.WorkflowExecution.TaskAttempt;
import com.piyush.flowforge.domain.WorkflowExecution.TaskExecution;
import com.piyush.flowforge.domain.WorkflowStatus;
import com.piyush.flowforge.taskspi.TaskContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * All SQL for workflow executions, task executions and task attempts. Every status update is a conditional
 * {@code UPDATE ... WHERE status = :expected}, checked against the domain state machines first.
 */
@Repository
public class ExecutionRepository {

	// ponytail: single caller until Phase 6 adds authentication; then the caller id becomes a parameter.
	private static final String CALLER_ID = "anonymous";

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

	/**
	 * @return the new execution id, or empty if the idempotency key is already taken (including by a concurrent
	 * transaction, which this insert waits for)
	 */
	public Optional<UUID> insertExecution(String workflowName, int version, String idempotencyKey, String inputHash,
			String inputJson) {
		return jdbc.sql("""
				INSERT INTO workflow_executions
				    (workflow_name, workflow_version, status, caller_id, idempotency_key, input_hash, input_json)
				VALUES (:name, :version, :status, :caller, :key, :hash, CAST(:input AS jsonb))
				ON CONFLICT ON CONSTRAINT uq_workflow_executions_idempotency DO NOTHING
				RETURNING id
				""")
			.param("name", workflowName)
			.param("version", version)
			.param("status", WorkflowStatus.RUNNING.name())
			.param("caller", CALLER_ID)
			.param("key", idempotencyKey)
			.param("hash", inputHash)
			.param("input", inputJson)
			.query(UUID.class)
			.optional();
	}

	public Optional<UUID> findReplay(String workflowName, String idempotencyKey, String inputHash) {
		return jdbc.sql("""
				SELECT id FROM workflow_executions
				WHERE caller_id = :caller AND workflow_name = :name AND idempotency_key = :key AND input_hash = :hash
				""")
			.param("caller", CALLER_ID)
			.param("name", workflowName)
			.param("key", idempotencyKey)
			.param("hash", inputHash)
			.query(UUID.class)
			.optional();
	}

	/** Root tasks are inserted READY so they are dispatchable as soon as the creating transaction commits. */
	public void insertTasks(UUID executionId, List<TaskDefinition> tasks) {
		for (TaskDefinition task : tasks) {
			jdbc.sql("""
					INSERT INTO task_executions (workflow_execution_id, task_key, handler_type, depends_on, status)
					VALUES (:executionId, :key, :handlerType, CAST(:dependsOn AS jsonb), :status)
					""")
				.param("executionId", executionId)
				.param("key", task.key())
				.param("handlerType", task.handlerType())
				.param("dependsOn", jsonMapper.writeValueAsString(task.dependsOn()))
				.param("status", (task.dependsOn().isEmpty() ? TaskStatus.READY : TaskStatus.PENDING).name())
				.update();
		}
	}

	public Optional<WorkflowExecution> find(UUID executionId) {
		List<TaskExecution> tasks = jdbc.sql("""
				SELECT id, task_key, handler_type, depends_on::text, status, attempt_count, output_json::text
				FROM task_executions WHERE workflow_execution_id = :executionId ORDER BY task_key
				""")
			.param("executionId", executionId)
			.query((rs, rowNum) -> new TaskExecution(rs.getObject("id", UUID.class), rs.getString("task_key"),
					rs.getString("handler_type"), jsonMapper.readValue(rs.getString("depends_on"), JSON_STRING_ARRAY),
					TaskStatus.valueOf(rs.getString("status")), rs.getInt("attempt_count"),
					readObject(rs.getString("output_json"))))
			.list();

		return jdbc.sql("""
				SELECT id, workflow_name, workflow_version, status, input_json::text, created_at, updated_at
				FROM workflow_executions WHERE id = :executionId
				""")
			.param("executionId", executionId)
			.query((rs, rowNum) -> new WorkflowExecution(rs.getObject("id", UUID.class), rs.getString("workflow_name"),
					rs.getInt("workflow_version"), WorkflowStatus.valueOf(rs.getString("status")),
					readObject(rs.getString("input_json")), instant(rs, "created_at"), instant(rs, "updated_at"), tasks))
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
				SELECT t.task_key, a.attempt_number, a.status, a.started_at, a.finished_at, a.error_message
				FROM task_attempts a JOIN task_executions t ON t.id = a.task_execution_id
				WHERE t.workflow_execution_id = :executionId
				ORDER BY a.started_at, t.task_key, a.attempt_number
				""")
			.param("executionId", executionId)
			.query((rs, rowNum) -> new TaskAttempt(rs.getString("task_key"), rs.getInt("attempt_number"),
					TaskStatus.valueOf(rs.getString("status")), instant(rs, "started_at"), instant(rs, "finished_at"),
					rs.getString("error_message")))
			.list();
	}

	/** SKIP LOCKED lets concurrent dispatchers claim disjoint sets of READY tasks without blocking each other. */
	public List<UUID> dispatchReadyTasks(int limit) {
		TaskStatus.READY.requireTransition(TaskStatus.DISPATCHED);
		return jdbc.sql("""
				UPDATE task_executions SET status = 'DISPATCHED', updated_at = now()
				WHERE id IN (
				    SELECT id FROM task_executions WHERE status = 'READY'
				    ORDER BY updated_at LIMIT :limit FOR UPDATE SKIP LOCKED)
				RETURNING id
				""")
			.param("limit", limit)
			.query(UUID.class)
			.list();
	}

	/**
	 * Starts a new attempt with a fresh fencing token. Empty if the task is no longer DISPATCHED (e.g. another runner
	 * already started it).
	 */
	public Optional<TaskContext> startAttempt(UUID taskId) {
		TaskStatus.DISPATCHED.requireTransition(TaskStatus.RUNNING);
		record Started(UUID executionId, String taskKey, String handlerType, int attempt, long fencingToken) {
		}
		Optional<Started> started = jdbc.sql("""
				UPDATE task_executions
				SET status = 'RUNNING', attempt_count = attempt_count + 1,
				    active_fencing_token = nextval('task_fencing_token_seq'), updated_at = now()
				WHERE id = :taskId AND status = 'DISPATCHED'
				RETURNING workflow_execution_id, task_key, handler_type, attempt_count, active_fencing_token
				""")
			.param("taskId", taskId)
			.query((rs, rowNum) -> new Started(rs.getObject("workflow_execution_id", UUID.class),
					rs.getString("task_key"), rs.getString("handler_type"), rs.getInt("attempt_count"),
					rs.getLong("active_fencing_token")))
			.optional();

		return started.map(attempt -> {
			jdbc.sql("""
					INSERT INTO task_attempts (task_execution_id, attempt_number, fencing_token, status)
					VALUES (:taskId, :attempt, :token, 'RUNNING')
					""")
				.param("taskId", taskId)
				.param("attempt", attempt.attempt())
				.param("token", attempt.fencingToken())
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

			return new TaskContext(attempt.executionId(), taskId, attempt.taskKey(), attempt.handlerType(),
					attempt.attempt(), attempt.fencingToken(), workflowInput, dependencyOutputs);
		});
	}

	/** Serializes all terminal transitions of one workflow; callers must take it before {@link #finishAttempt}. */
	public Optional<UUID> lockWorkflowOfTask(UUID taskId) {
		return jdbc.sql("""
				SELECT w.id FROM workflow_executions w
				JOIN task_executions t ON t.workflow_execution_id = w.id
				WHERE t.id = :taskId
				FOR UPDATE OF w
				""")
			.param("taskId", taskId)
			.query(UUID.class)
			.optional();
	}

	/** @return false if the fencing token is stale or the task is no longer RUNNING; nothing is changed then */
	public boolean finishAttempt(UUID taskId, long fencingToken, TaskStatus outcome, String outputJson,
			String errorMessage) {
		TaskStatus.RUNNING.requireTransition(outcome);
		int updated = jdbc.sql("""
				UPDATE task_executions SET status = :outcome, output_json = CAST(:output AS jsonb), updated_at = now()
				WHERE id = :taskId AND status = 'RUNNING' AND active_fencing_token = :token
				""")
			.param("outcome", outcome.name())
			.param("output", outputJson, Types.VARCHAR)
			.param("taskId", taskId)
			.param("token", fencingToken)
			.update();
		if (updated == 0) {
			return false;
		}
		jdbc.sql("""
				UPDATE task_attempts SET status = :outcome, finished_at = now(), error_message = :error
				WHERE fencing_token = :token
				""")
			.param("outcome", outcome.name())
			.param("error", errorMessage, Types.VARCHAR)
			.param("token", fencingToken)
			.update();
		return true;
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

	/** Fail-fast: tasks that have not started are skipped; DISPATCHED and RUNNING tasks are allowed to finish. */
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

	/** Marks the workflow COMPLETED or FAILED once every task is terminal. */
	public void finishWorkflowIfAllTasksTerminal(UUID executionId) {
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
			return;
		}
		WorkflowStatus outcome = counts.unsuccessful() == 0 ? WorkflowStatus.COMPLETED : WorkflowStatus.FAILED;
		WorkflowStatus.RUNNING.requireTransition(outcome);
		jdbc.sql("UPDATE workflow_executions SET status = :outcome, updated_at = now() WHERE id = :executionId AND status = 'RUNNING'")
			.param("outcome", outcome.name())
			.param("executionId", executionId)
			.update();
	}

	private Map<String, Object> readObject(String json) {
		return json == null ? null : jsonMapper.readValue(json, JSON_OBJECT);
	}

	private static Instant instant(ResultSet rs, String column) throws SQLException {
		Timestamp timestamp = rs.getTimestamp(column);
		return timestamp == null ? null : timestamp.toInstant();
	}
}
