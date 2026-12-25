package com.piyush.flowforge.taskspi;

import java.util.UUID;

/**
 * Thin Kafka dispatch hint: "this task may be claimable now". It carries no input or state; the worker claims the task
 * from the control plane, which decides. Delivery is at-least-once, so the same hint may arrive more than once.
 * {@code dispatchGeneration} increases every time the task is dispatched, so a hint from an earlier dispatch cannot
 * claim a later one.
 */
public record TaskDispatch(int version, UUID taskExecutionId, UUID workflowExecutionId, String handlerType,
		long dispatchGeneration) {

	public static final int CURRENT_VERSION = 1;

	public static final String TOPIC = "flowforge.tasks.dispatch";
}
