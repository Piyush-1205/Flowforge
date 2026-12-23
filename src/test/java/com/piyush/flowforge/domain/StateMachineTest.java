package com.piyush.flowforge.domain;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.EnumSet;

import static com.piyush.flowforge.domain.TaskStatus.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

class StateMachineTest {

	@Test
	void taskTerminalStatesHaveNoExits() {
		assertThat(Arrays.stream(TaskStatus.values()).filter(TaskStatus::isTerminal))
			.containsExactlyInAnyOrder(SUCCEEDED, FAILED, TIMED_OUT, CANCELLED, SKIPPED);
	}

	@Test
	void taskHappyPathIsLegal() {
		assertThatCode(() -> {
			PENDING.requireTransition(READY);
			READY.requireTransition(DISPATCHED);
			DISPATCHED.requireTransition(RUNNING);
			RUNNING.requireTransition(SUCCEEDED);
		}).doesNotThrowAnyException();
	}

	@Test
	void failFastAndRecoveryTransitionsAreLegal() {
		assertThatCode(() -> {
			PENDING.requireTransition(SKIPPED);
			READY.requireTransition(SKIPPED);
			DISPATCHED.requireTransition(READY);
			RUNNING.requireTransition(READY);
			RUNNING.requireTransition(RETRY_WAIT);
			RETRY_WAIT.requireTransition(READY);
			CANCEL_REQUESTED.requireTransition(SUCCEEDED);
		}).doesNotThrowAnyException();
	}

	@Test
	void taskCannotSkipStagesOrLeaveTerminalStates() {
		assertThatIllegalStateException().isThrownBy(() -> PENDING.requireTransition(RUNNING))
			.withMessage("Illegal task transition PENDING -> RUNNING");
		assertThatIllegalStateException().isThrownBy(() -> READY.requireTransition(SUCCEEDED));
		assertThatIllegalStateException().isThrownBy(() -> DISPATCHED.requireTransition(SUCCEEDED));
		for (TaskStatus terminal : EnumSet.of(SUCCEEDED, FAILED, TIMED_OUT, CANCELLED, SKIPPED)) {
			for (TaskStatus next : TaskStatus.values()) {
				assertThatIllegalStateException().isThrownBy(() -> terminal.requireTransition(next));
			}
		}
	}

	@Test
	void onlyFailedWorkflowsResumeAndOnlyUnsuccessfulTasksRerun() {
		assertThat(FAILED.resumeTarget()).isEqualTo(READY);
		assertThat(TIMED_OUT.resumeTarget()).isEqualTo(READY);
		assertThat(SKIPPED.resumeTarget()).isEqualTo(PENDING);
		assertThatIllegalStateException().isThrownBy(SUCCEEDED::resumeTarget);
		assertThatIllegalStateException().isThrownBy(CANCELLED::resumeTarget);
		assertThat(Arrays.stream(WorkflowStatus.values()).filter(WorkflowStatus::isResumable))
			.containsExactly(WorkflowStatus.FAILED);
	}

	@Test
	void workflowTransitions() {
		assertThat(WorkflowStatus.RUNNING.allowedTransitions()).containsExactlyInAnyOrder(WorkflowStatus.COMPLETED,
				WorkflowStatus.FAILED, WorkflowStatus.TIMED_OUT, WorkflowStatus.CANCELLING);
		assertThat(WorkflowStatus.CANCELLING.allowedTransitions()).containsExactly(WorkflowStatus.CANCELLED);
		assertThatIllegalStateException()
			.isThrownBy(() -> WorkflowStatus.COMPLETED.requireTransition(WorkflowStatus.RUNNING));
		assertThat(Arrays.stream(WorkflowStatus.values()).filter(WorkflowStatus::isTerminal)).containsExactlyInAnyOrder(
				WorkflowStatus.COMPLETED, WorkflowStatus.FAILED, WorkflowStatus.TIMED_OUT, WorkflowStatus.CANCELLED);
	}
}
