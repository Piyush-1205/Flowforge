package com.piyush.flowforge.domain;

import java.util.List;

/**
 * Immutable, versioned DAG of tasks. Published versions are never modified; changes require a new version.
 */
public record WorkflowDefinition(String name, int version, List<TaskDefinition> tasks) {

	public WorkflowDefinition {
		tasks = tasks == null ? List.of() : List.copyOf(tasks);
	}

	public record TaskDefinition(String key, String handlerType, List<String> dependsOn) {

		public TaskDefinition {
			dependsOn = dependsOn == null ? List.of() : List.copyOf(dependsOn);
		}
	}
}
