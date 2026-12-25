package com.piyush.flowforge.domain;

import java.util.List;

/**
 * Immutable, versioned DAG of tasks. Published versions are never modified; changes require a new version.
 * Optional limits ({@code timeoutSeconds}, {@code maxAttempts}) fall back to configured defaults when null.
 */
public record WorkflowDefinition(String name, int version, Integer timeoutSeconds, List<TaskDefinition> tasks) {

	public WorkflowDefinition {
		tasks = tasks == null ? List.of() : List.copyOf(tasks);
	}

	public WorkflowDefinition(String name, int version, List<TaskDefinition> tasks) {
		this(name, version, null, tasks);
	}

	public record TaskDefinition(String key, String handlerType, List<String> dependsOn, Integer maxAttempts,
			Integer timeoutSeconds) {

		public TaskDefinition {
			dependsOn = dependsOn == null ? List.of() : List.copyOf(dependsOn);
		}

		public TaskDefinition(String key, String handlerType, List<String> dependsOn) {
			this(key, handlerType, dependsOn, null, null);
		}
	}
}
