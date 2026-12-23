package com.piyush.flowforge.taskspi;

import java.util.Map;

/**
 * Extension point for task types. Execution is at-least-once: a handler with external side effects should pass
 * {@link TaskContext#taskExecutionId()} to the downstream system as an idempotency key.
 */
public interface TaskHandler {

	String handlerType();

	/**
	 * Cancellation is cooperative: the executing thread is interrupted when the task is cancelled or its lease is lost.
	 * @return output made available to dependent tasks; must serialize to at most 64 KB of JSON
	 * @throws RetryableTaskException for transient failures that should be retried with backoff
	 * @throws Exception any other failure fails the task permanently
	 */
	Map<String, Object> execute(TaskContext context) throws Exception;
}
