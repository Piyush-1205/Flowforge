package com.piyush.flowforge.domain;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * @param version incremented on every workflow status change; operators send it as {@code If-Match} on cancel
 */
public record WorkflowExecution(UUID id, String workflowName, int workflowVersion, WorkflowStatus status, long version,
		Map<String, Object> input, Instant timeoutAt, Instant createdAt, Instant updatedAt, List<TaskExecution> tasks) {

	public record TaskExecution(UUID id, String key, String handlerType, List<String> dependsOn, TaskStatus status,
			int attemptCount, int maxAttempts, Instant nextAttemptAt, Map<String, Object> output) {
	}

	public record TaskAttempt(String taskKey, int attemptNumber, TaskStatus status, String workerId, Instant startedAt,
			Instant finishedAt, Boolean retryable, String errorMessage) {
	}

	/** A FAILED or TIMED_OUT task, as listed for operator inspection (the dead-letter view). */
	public record FailedTask(UUID executionId, String workflowName, UUID taskExecutionId, String taskKey,
			String handlerType, TaskStatus status, int attemptCount, String lastError, Instant failedAt) {
	}
}
