package com.piyush.flowforge.domain;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public record WorkflowExecution(UUID id, String workflowName, int workflowVersion, WorkflowStatus status,
		Map<String, Object> input, Instant createdAt, Instant updatedAt, List<TaskExecution> tasks) {

	public record TaskExecution(UUID id, String key, String handlerType, List<String> dependsOn, TaskStatus status,
			int attemptCount, Map<String, Object> output) {
	}

	public record TaskAttempt(String taskKey, int attemptNumber, TaskStatus status, Instant startedAt,
			Instant finishedAt, String errorMessage) {
	}
}
