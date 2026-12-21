package com.piyush.flowforge.domain;

import java.util.EnumSet;
import java.util.Set;

/**
 * Workflow lifecycle. Executions start in {@code RUNNING} because creation and root-task scheduling commit in one
 * transaction, so no separate "created" state is ever observable.
 */
public enum WorkflowStatus {

	RUNNING, COMPLETED, FAILED, TIMED_OUT, CANCELLING, CANCELLED;

	public Set<WorkflowStatus> allowedTransitions() {
		return switch (this) {
			case RUNNING -> EnumSet.of(COMPLETED, FAILED, TIMED_OUT, CANCELLING);
			case CANCELLING -> EnumSet.of(CANCELLED);
			case COMPLETED, FAILED, TIMED_OUT, CANCELLED -> EnumSet.noneOf(WorkflowStatus.class);
		};
	}

	public boolean isTerminal() {
		return allowedTransitions().isEmpty();
	}

	public void requireTransition(WorkflowStatus next) {
		if (!allowedTransitions().contains(next)) {
			throw new IllegalStateException("Illegal workflow transition " + this + " -> " + next);
		}
	}
}
