package com.piyush.flowforge.application;

import com.piyush.flowforge.domain.TaskStatus;
import com.piyush.flowforge.persistence.ExecutionRepository;
import com.piyush.flowforge.taskspi.TaskContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Moves tasks through dispatch, start and completion. Completion and failure take the parent workflow row lock
 * first, so concurrent branch completions evaluate fan-in one at a time and a join task is scheduled exactly once.
 */
@Service
public class TaskLifecycleService {

	public static final int MAX_OUTPUT_BYTES = 64 * 1024;

	private static final int MAX_ERROR_LENGTH = 1000;

	private final ExecutionRepository executions;

	private final JsonMapper jsonMapper;

	public TaskLifecycleService(ExecutionRepository executions, JsonMapper jsonMapper) {
		this.executions = executions;
		this.jsonMapper = jsonMapper;
	}

	@Transactional
	public List<UUID> dispatchReadyTasks(int limit) {
		return executions.dispatchReadyTasks(limit);
	}

	@Transactional
	public Optional<TaskContext> startAttempt(UUID taskId) {
		return executions.startAttempt(taskId);
	}

	/** @return false if the fencing token is stale; the task is left untouched */
	@Transactional
	public boolean complete(UUID taskId, long fencingToken, Map<String, Object> output) {
		String outputJson = jsonMapper.writeValueAsString(output == null ? Map.of() : output);
		if (outputJson.getBytes(StandardCharsets.UTF_8).length > MAX_OUTPUT_BYTES) {
			return finish(taskId, fencingToken, TaskStatus.FAILED, null,
					"output exceeds " + MAX_OUTPUT_BYTES + " bytes");
		}
		return finish(taskId, fencingToken, TaskStatus.SUCCEEDED, outputJson, null);
	}

	/** @return false if the fencing token is stale; the task is left untouched */
	@Transactional
	public boolean fail(UUID taskId, long fencingToken, String errorMessage) {
		String error = errorMessage == null || errorMessage.length() <= MAX_ERROR_LENGTH ? errorMessage
				: errorMessage.substring(0, MAX_ERROR_LENGTH);
		return finish(taskId, fencingToken, TaskStatus.FAILED, null, error);
	}

	private boolean finish(UUID taskId, long fencingToken, TaskStatus outcome, String outputJson, String error) {
		Optional<UUID> executionId = executions.lockWorkflowOfTask(taskId);
		if (executionId.isEmpty() || !executions.finishAttempt(taskId, fencingToken, outcome, outputJson, error)) {
			return false;
		}
		if (outcome == TaskStatus.SUCCEEDED) {
			executions.promoteUnblockedTasks(executionId.get());
		}
		else {
			executions.skipUnstartedTasks(executionId.get());
		}
		executions.finishWorkflowIfAllTasksTerminal(executionId.get());
		return true;
	}
}
