package com.piyush.flowforge.taskspi;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Everything a handler receives for one attempt. {@code dependencyOutputs} maps each direct dependency's task key to
 * its output. After {@code deadline} the control plane marks the attempt TIMED_OUT, so handlers should stop by then.
 */
public record TaskContext(UUID workflowExecutionId, UUID taskExecutionId, String taskKey, String handlerType,
		int attempt, long fencingToken, Instant deadline, Map<String, Object> workflowInput,
		Map<String, Map<String, Object>> dependencyOutputs) {
}
