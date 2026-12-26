package com.piyush.flowforge.domain;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * @param version incremented on every workflow status change; operators send it as {@code If-Match} on cancel
 * @param traceId W3C trace id shared by every span and log line of this execution; null if it was submitted untraced
 */
public record WorkflowExecution(UUID id, String workflowName, int workflowVersion, WorkflowStatus status, long version,
		Map<String, Object> input, Instant timeoutAt, Instant createdAt, Instant updatedAt, List<TaskExecution> tasks,
		String traceId) {

	public record TaskExecution(UUID id, String key, String handlerType, List<String> dependsOn, TaskStatus status,
			int attemptCount, int maxAttempts, Instant nextAttemptAt, Map<String, Object> output) {
	}

	public record TaskAttempt(String taskKey, int attemptNumber, TaskStatus status, String workerId, Instant startedAt,
			Instant finishedAt, Boolean retryable, String errorMessage) {
	}

	/**
	 * List view of an execution with task progress: {@code failedTasks} counts FAILED and TIMED_OUT, {@code activeTasks}
	 * counts DISPATCHED, RUNNING, RETRY_WAIT and CANCEL_REQUESTED.
	 */
	public record Summary(UUID id, String workflowName, int workflowVersion, WorkflowStatus status, Instant createdAt,
			Instant updatedAt, int totalTasks, int succeededTasks, int failedTasks, int activeTasks) {
	}

	/**
	 * Executions that finished in {@code [from, to)}, in {@code bucketSeconds}-wide buckets (empty ones included) and
	 * per workflow, plus their {@code total}. A finish time is the execution's last update; durations run from submit
	 * to finish.
	 */
	public record Insights(Instant from, Instant to, long bucketSeconds, Outcomes total, List<Outcomes> buckets,
			List<Outcomes> workflows) {

		/** @param group the bucket start (ISO-8601), the workflow name, or {@code "total"} */
		public record Outcomes(String group, long completed, long failed, long timedOut, long cancelled,
				Long p50Millis, Long p95Millis) {
		}
	}

	/** A FAILED or TIMED_OUT task, as listed for operator inspection (the dead-letter view). */
	public record FailedTask(UUID executionId, String workflowName, UUID taskExecutionId, String taskKey,
			String handlerType, TaskStatus status, int attemptCount, String lastError, Instant failedAt) {
	}
}
