package com.piyush.flowforge.taskspi;

import java.util.Map;
import java.util.UUID;

/**
 * Everything a handler receives for one attempt. {@code dependencyOutputs} maps each direct dependency's task key to
 * its output.
 */
public record TaskContext(UUID workflowExecutionId, UUID taskExecutionId, String taskKey, String handlerType,
		int attempt, long fencingToken, Map<String, Object> workflowInput,
		Map<String, Map<String, Object>> dependencyOutputs) {
}
