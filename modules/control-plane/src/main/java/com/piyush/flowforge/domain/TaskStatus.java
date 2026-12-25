package com.piyush.flowforge.domain;

import java.util.EnumSet;
import java.util.Set;

/**
 * Task lifecycle. This enum is the single definition of legal transitions; persistence code must check
 * {@link #requireTransition} before issuing a status update.
 */
public enum TaskStatus {

	PENDING, READY, DISPATCHED, RUNNING, RETRY_WAIT, CANCEL_REQUESTED, SUCCEEDED, FAILED, TIMED_OUT, CANCELLED, SKIPPED;

	public Set<TaskStatus> allowedTransitions() {
		return switch (this) {
			case PENDING -> EnumSet.of(READY, SKIPPED);
			case READY -> EnumSet.of(DISPATCHED, SKIPPED, CANCELLED);
			case DISPATCHED -> EnumSet.of(RUNNING, READY, CANCELLED);
			case RUNNING -> EnumSet.of(SUCCEEDED, RETRY_WAIT, FAILED, TIMED_OUT, CANCEL_REQUESTED, READY);
			case RETRY_WAIT -> EnumSet.of(READY, CANCELLED);
			case CANCEL_REQUESTED -> EnumSet.of(CANCELLED, SUCCEEDED);
			case SUCCEEDED, FAILED, TIMED_OUT, CANCELLED, SKIPPED -> EnumSet.noneOf(TaskStatus.class);
		};
	}

	public boolean isTerminal() {
		return allowedTransitions().isEmpty();
	}

	public void requireTransition(TaskStatus next) {
		if (!allowedTransitions().contains(next)) {
			throw new IllegalStateException("Illegal task transition " + this + " -> " + next);
		}
	}

	/**
	 * Where a task goes when an operator resumes a FAILED workflow. This is the only way out of a terminal state and
	 * is never used by automatic processing.
	 */
	public TaskStatus resumeTarget() {
		return switch (this) {
			case FAILED, TIMED_OUT -> READY;
			case SKIPPED -> PENDING;
			default -> throw new IllegalStateException("Task in " + this + " cannot be resumed");
		};
	}
}
