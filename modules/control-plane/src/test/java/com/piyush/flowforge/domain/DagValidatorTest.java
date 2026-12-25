package com.piyush.flowforge.domain;

import com.piyush.flowforge.domain.DagValidator.InvalidDefinitionException;
import com.piyush.flowforge.domain.WorkflowDefinition.TaskDefinition;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DagValidatorTest {

	private static final Set<String> HANDLERS = Set.of("echo");

	@Test
	void acceptsLinearChain() {
		assertValid(task("a"), task("b", "a"), task("c", "b"));
	}

	@Test
	void acceptsDiamond() {
		assertValid(task("a"), task("b", "a"), task("c", "a"), task("d", "b", "c"));
	}

	@Test
	void acceptsMultipleRoots() {
		assertValid(task("a"), task("b"), task("c", "a", "b"));
	}

	@Test
	void rejectsSelfLoop() {
		assertErrors(definition(task("a", "a")), "task 'a' depends on itself");
	}

	@Test
	void rejectsTwoNodeCycle() {
		assertErrors(definition(task("a", "b"), task("b", "a")), "cycle detected; tasks in or downstream of a cycle: [a, b]");
	}

	@Test
	void rejectsThreeNodeCycleAndReportsBlockedDownstreamTask() {
		assertErrors(definition(task("root"), task("a", "root", "c"), task("b", "a"), task("c", "b"), task("d", "c")),
				"cycle detected; tasks in or downstream of a cycle: [a, b, c, d]");
	}

	@Test
	void rejectsUnknownDependency() {
		assertErrors(definition(task("a", "missing")), "task 'a' depends on unknown task 'missing'");
	}

	@Test
	void rejectsRepeatedDependency() {
		assertErrors(definition(task("a"), task("b", "a", "a")), "task 'b' lists dependency 'a' more than once");
	}

	@Test
	void rejectsDuplicateTaskKey() {
		assertErrors(definition(task("a"), task("a")), "duplicate task key 'a'");
	}

	@Test
	void rejectsUnregisteredHandler() {
		assertErrors(definition(new TaskDefinition("a", "shell.exec", null)),
				"task 'a' uses unregistered handlerType 'shell.exec'");
	}

	@Test
	void rejectsMissingHandler() {
		assertErrors(definition(new TaskDefinition("a", null, null)), "task 'a' uses unregistered handlerType 'null'");
	}

	@Test
	void rejectsInvalidHeaderFieldsAndEmptyTasks() {
		assertErrors(new WorkflowDefinition("bad name!", 0, null), "name must match [A-Za-z0-9][A-Za-z0-9._-]{0,99}",
				"version must be >= 1", "tasks must not be empty");
	}

	@Test
	void rejectsInvalidTaskKey() {
		assertErrors(definition(new TaskDefinition("../a", "echo", null)),
				"task key '../a' must match [A-Za-z0-9][A-Za-z0-9._-]{0,99}");
	}

	@Test
	void rejectsTooManyTasks() {
		List<TaskDefinition> tasks = new ArrayList<>();
		for (int i = 0; i <= DagValidator.MAX_TASKS; i++) {
			tasks.add(task("t" + i));
		}
		assertErrors(new WorkflowDefinition("wf", 1, tasks), "tasks must not exceed " + DagValidator.MAX_TASKS);
	}

	@Test
	void validatesRetryAndTimeoutLimits() {
		assertErrors(
				new WorkflowDefinition("wf", 1, 0,
						List.of(new TaskDefinition("a", "echo", null, 0, 1),
								new TaskDefinition("b", "echo", null, DagValidator.MAX_ATTEMPTS + 1,
										DagValidator.MAX_TASK_TIMEOUT_SECONDS + 1))),
				"timeoutSeconds must be between 1 and " + DagValidator.MAX_WORKFLOW_TIMEOUT_SECONDS,
				"task 'a' maxAttempts must be between 1 and " + DagValidator.MAX_ATTEMPTS,
				"task 'b' maxAttempts must be between 1 and " + DagValidator.MAX_ATTEMPTS,
				"task 'b' timeoutSeconds must be between 1 and " + DagValidator.MAX_TASK_TIMEOUT_SECONDS);
		assertThatCode(() -> DagValidator.validate(new WorkflowDefinition("wf", 1, 3600,
				List.of(new TaskDefinition("a", "echo", null, DagValidator.MAX_ATTEMPTS, 60))), HANDLERS))
			.doesNotThrowAnyException();
	}

	private static void assertValid(TaskDefinition... tasks) {
		assertThatCode(() -> DagValidator.validate(definition(tasks), HANDLERS)).doesNotThrowAnyException();
	}

	private static void assertErrors(WorkflowDefinition definition, String... expected) {
		assertThatThrownBy(() -> DagValidator.validate(definition, HANDLERS))
			.isInstanceOfSatisfying(InvalidDefinitionException.class,
					ex -> assertThat(ex.errors()).containsExactly(expected));
	}

	private static WorkflowDefinition definition(TaskDefinition... tasks) {
		return new WorkflowDefinition("wf", 1, List.of(tasks));
	}

	private static TaskDefinition task(String key, String... dependsOn) {
		return new TaskDefinition(key, "echo", List.of(dependsOn));
	}
}
