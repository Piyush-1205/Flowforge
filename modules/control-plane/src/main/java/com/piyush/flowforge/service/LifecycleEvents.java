package com.piyush.flowforge.service;

import com.piyush.flowforge.domain.TaskStatus;
import com.piyush.flowforge.domain.WorkflowStatus;
import com.piyush.flowforge.repository.ExecutionRepository;
import com.piyush.flowforge.repository.ExecutionRepository.ClaimedTask;
import com.piyush.flowforge.repository.ExecutionRepository.TaskState;
import com.piyush.flowforge.repository.OutboxRepository;
import com.piyush.flowforge.taskspi.TaskContext;
import com.piyush.flowforge.taskspi.TaskDispatch;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Announces lifecycle transitions. Each one writes a versioned event for {@value #TOPIC} to the outbox in the caller's
 * transaction, so an event exists exactly when its transition committed, and records metrics once that transaction
 * commits. Metric labels are limited to workflow name, handler type and outcome; never execution, task or user ids.
 * Events carry ids and metadata only, never inputs, outputs or error text.
 */
@Service
public class LifecycleEvents {

	public static final String TOPIC = "flowforge.events";

	public static final int SCHEMA_VERSION = 1;

	private final OutboxRepository outbox;

	private final JsonMapper jsonMapper;

	private final MeterRegistry meters;

	private final Tracer tracer;

	private final Propagator propagator;

	private final Clock clock;

	public LifecycleEvents(OutboxRepository outbox, JsonMapper jsonMapper, MeterRegistry meters, Tracer tracer,
			Propagator propagator, Clock clock) {
		this.outbox = outbox;
		this.jsonMapper = jsonMapper;
		this.meters = meters;
		this.tracer = tracer;
		this.propagator = propagator;
		this.clock = clock;
	}

	/** Envelope of every message on {@value #TOPIC}; the execution's trace context travels in the traceparent header. */
	public record LifecycleEvent(UUID eventId, String eventType, int schemaVersion, Instant occurredAt,
			UUID workflowExecutionId, UUID taskExecutionId, Integer attempt, Map<String, Object> payload) {
	}

	/** W3C traceparent of the current span, stored with a new execution; null outside a trace. */
	public String currentTraceParent() {
		Span span = tracer.currentSpan();
		if (span == null) {
			return null;
		}
		Map<String, String> carrier = new HashMap<>();
		propagator.inject(span.context(), carrier, Map::put);
		return carrier.get("traceparent");
	}

	/** WORKFLOW_STARTED, WORKFLOW_CANCEL_REQUESTED or WORKFLOW_RETRIED. */
	public void workflow(UUID executionId, String eventType, Map<String, Object> payload) {
		publish(eventType, executionId, null, null, payload);
	}

	public void workflowFinished(UUID executionId, String workflowName, WorkflowStatus outcome) {
		publish("WORKFLOW_" + outcome, executionId, null, null, Map.of("workflowName", workflowName));
		afterCommit(() -> meters.counter("flowforge.workflow.executions", "workflow", workflowName, "outcome",
				outcome.name()).increment());
	}

	public void taskDispatched(TaskDispatch dispatch) {
		publish("TASK_DISPATCHED", dispatch.workflowExecutionId(), dispatch.taskExecutionId(), null,
				Map.of("handlerType", dispatch.handlerType(), "dispatchGeneration", dispatch.dispatchGeneration()));
	}

	public void taskStarted(ClaimedTask claimed) {
		TaskContext task = claimed.context();
		publish("TASK_STARTED", task.workflowExecutionId(), task.taskExecutionId(), task.attempt(),
				Map.of("handlerType", task.handlerType()));
		afterCommit(() -> histogram("flowforge.task.queue.wait", "handler", task.handlerType())
			.record(claimed.queueWait()));
	}

	/** A non-terminal outcome (RETRY_WAIT, or READY after a lost lease) means the task will run again. */
	public void attemptFinished(UUID taskId, TaskState task, TaskStatus outcome, Duration duration) {
		String attemptOutcome = ExecutionRepository.attemptStatus(outcome).name();
		publish(outcome.isTerminal() ? "TASK_" + outcome : "TASK_RETRY_SCHEDULED", task.executionId(), taskId,
				task.attemptCount(), Map.of("handlerType", task.handlerType(), "attemptOutcome", attemptOutcome));
		afterCommit(() -> {
			meters.counter("flowforge.task.executions", "handler", task.handlerType(), "outcome", attemptOutcome)
				.increment();
			histogram("flowforge.task.execution", "handler", task.handlerType(), "outcome", attemptOutcome)
				.record(duration);
			if (!outcome.isTerminal()) {
				meters.counter("flowforge.task.retry", "handler", task.handlerType()).increment();
			}
		});
	}

	public void leaseExpired(TaskState task) {
		afterCommit(() -> meters.counter("flowforge.lease.expiration", "handler", task.handlerType()).increment());
	}

	/** @param operation heartbeat, complete or fail */
	public void staleFencingToken(String operation) {
		meters.counter("flowforge.stale.fencing.rejection", "operation", operation).increment();
	}

	private void publish(String eventType, UUID executionId, UUID taskId, Integer attempt,
			Map<String, Object> payload) {
		LifecycleEvent event = new LifecycleEvent(UUID.randomUUID(), eventType, SCHEMA_VERSION, clock.instant(),
				executionId, taskId, attempt, payload);
		outbox.insert(TOPIC, executionId, jsonMapper.writeValueAsString(event));
	}

	private Timer histogram(String name, String... tags) {
		return Timer.builder(name).tags(tags).publishPercentileHistogram().register(meters);
	}

	/** Rolled-back work must not be counted; outside a transaction the action runs at once. */
	private static void afterCommit(Runnable action) {
		if (!TransactionSynchronizationManager.isSynchronizationActive()) {
			action.run();
			return;
		}
		TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
			@Override
			public void afterCommit() {
				action.run();
			}
		});
	}
}
