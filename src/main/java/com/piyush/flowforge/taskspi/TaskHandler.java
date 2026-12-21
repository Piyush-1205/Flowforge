package com.piyush.flowforge.taskspi;

import java.util.Map;

/**
 * Extension point for task types. Execution is at-least-once: a handler with external side effects should pass
 * {@link TaskContext#taskExecutionId()} to the downstream system as an idempotency key.
 */
public interface TaskHandler {

	String handlerType();

	/**
	 * @return output made available to dependent tasks; must serialize to at most 64 KB of JSON
	 * @throws Exception any failure marks the task failed
	 */
	Map<String, Object> execute(TaskContext context) throws Exception;
}
