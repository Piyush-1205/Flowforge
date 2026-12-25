package com.piyush.flowforge.domain;

import com.piyush.flowforge.domain.WorkflowDefinition.TaskDefinition;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Validates a workflow definition before it is published. Collects every problem instead of stopping at the
 * first, so authors can fix a definition in one round trip.
 */
public final class DagValidator {

	public static final int MAX_TASKS = 500;

	public static final int MAX_ATTEMPTS = 10;

	public static final int MAX_TASK_TIMEOUT_SECONDS = 86_400;

	public static final int MAX_WORKFLOW_TIMEOUT_SECONDS = 7 * 86_400;

	private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,99}");

	private DagValidator() {
	}

	public static void validate(WorkflowDefinition definition, Set<String> allowedHandlerTypes) {
		List<String> errors = new ArrayList<>();
		if (definition.name() == null || !IDENTIFIER.matcher(definition.name()).matches()) {
			errors.add("name must match " + IDENTIFIER.pattern());
		}
		if (definition.version() < 1) {
			errors.add("version must be >= 1");
		}
		if (definition.tasks().isEmpty()) {
			errors.add("tasks must not be empty");
		}
		if (definition.tasks().size() > MAX_TASKS) {
			errors.add("tasks must not exceed " + MAX_TASKS);
		}
		if (outOfRange(definition.timeoutSeconds(), MAX_WORKFLOW_TIMEOUT_SECONDS)) {
			errors.add("timeoutSeconds must be between 1 and " + MAX_WORKFLOW_TIMEOUT_SECONDS);
		}

		Map<String, TaskDefinition> tasksByKey = new LinkedHashMap<>();
		for (TaskDefinition task : definition.tasks()) {
			if (task.key() == null || !IDENTIFIER.matcher(task.key()).matches()) {
				errors.add("task key '" + task.key() + "' must match " + IDENTIFIER.pattern());
				continue;
			}
			if (tasksByKey.putIfAbsent(task.key(), task) != null) {
				errors.add("duplicate task key '" + task.key() + "'");
			}
			if (task.handlerType() == null || !allowedHandlerTypes.contains(task.handlerType())) {
				errors.add("task '" + task.key() + "' uses unregistered handlerType '" + task.handlerType() + "'");
			}
			if (outOfRange(task.maxAttempts(), MAX_ATTEMPTS)) {
				errors.add("task '" + task.key() + "' maxAttempts must be between 1 and " + MAX_ATTEMPTS);
			}
			if (outOfRange(task.timeoutSeconds(), MAX_TASK_TIMEOUT_SECONDS)) {
				errors.add("task '" + task.key() + "' timeoutSeconds must be between 1 and " + MAX_TASK_TIMEOUT_SECONDS);
			}
		}

		for (TaskDefinition task : tasksByKey.values()) {
			Set<String> seen = new HashSet<>();
			for (String dependency : task.dependsOn()) {
				if (!seen.add(dependency)) {
					errors.add("task '" + task.key() + "' lists dependency '" + dependency + "' more than once");
				}
				else if (dependency.equals(task.key())) {
					errors.add("task '" + task.key() + "' depends on itself");
				}
				else if (!tasksByKey.containsKey(dependency)) {
					errors.add("task '" + task.key() + "' depends on unknown task '" + dependency + "'");
				}
			}
		}

		// Kahn's algorithm needs a well-formed graph, so only run it once references are known to be valid.
		if (errors.isEmpty()) {
			Set<String> blocked = tasksNotTopologicallySortable(tasksByKey);
			if (!blocked.isEmpty()) {
				errors.add("cycle detected; tasks in or downstream of a cycle: " + blocked);
			}
		}

		if (!errors.isEmpty()) {
			throw new InvalidDefinitionException(errors);
		}
	}

	private static boolean outOfRange(Integer optionalValue, int max) {
		return optionalValue != null && (optionalValue < 1 || optionalValue > max);
	}

	private static Set<String> tasksNotTopologicallySortable(Map<String, TaskDefinition> tasksByKey) {
		Map<String, Integer> inDegree = new HashMap<>();
		Map<String, List<String>> dependents = new HashMap<>();
		ArrayDeque<String> ready = new ArrayDeque<>();
		for (TaskDefinition task : tasksByKey.values()) {
			inDegree.put(task.key(), task.dependsOn().size());
			for (String dependency : task.dependsOn()) {
				dependents.computeIfAbsent(dependency, key -> new ArrayList<>()).add(task.key());
			}
			if (task.dependsOn().isEmpty()) {
				ready.add(task.key());
			}
		}

		while (!ready.isEmpty()) {
			String key = ready.poll();
			inDegree.remove(key);
			for (String dependent : dependents.getOrDefault(key, List.of())) {
				if (inDegree.merge(dependent, -1, Integer::sum) == 0) {
					ready.add(dependent);
				}
			}
		}
		return new TreeSet<>(inDegree.keySet());
	}

	public static final class InvalidDefinitionException extends RuntimeException {

		private final List<String> errors;

		InvalidDefinitionException(List<String> errors) {
			super("Invalid workflow definition: " + errors);
			this.errors = List.copyOf(errors);
		}

		public List<String> errors() {
			return errors;
		}
	}
}
