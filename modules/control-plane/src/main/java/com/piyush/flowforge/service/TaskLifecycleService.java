package com.piyush.flowforge.service;

import com.piyush.flowforge.domain.RetryPolicy;
import com.piyush.flowforge.domain.TaskStatus;
import com.piyush.flowforge.repository.ExecutionRepository;
import com.piyush.flowforge.repository.ExecutionRepository.TaskState;
import com.piyush.flowforge.repository.OutboxRepository;
import com.piyush.flowforge.taskspi.TaskClaim;
import com.piyush.flowforge.taskspi.TaskDispatch;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Moves tasks through dispatch, claim, heartbeat, completion, retry and recovery. Every transition of a claimed task
 * takes the parent workflow row lock first, so concurrent completions evaluate fan-in one at a time and a join task
 * is scheduled exactly once. Results are accepted only from the holder of the task's current fencing token.
 */
@Service
public class TaskLifecycleService {

	public static final int MAX_OUTPUT_BYTES = 64 * 1024;

	private static final int MAX_ERROR_LENGTH = 1000;

	private final ExecutionRepository executions;

	private final OutboxRepository outbox;

	private final LifecycleEvents events;

	private final JsonMapper jsonMapper;

	private final Clock clock;

	private final Duration leaseDuration;

	private final Duration dispatchTimeout;

	private final RetryPolicy retryPolicy;

	public TaskLifecycleService(ExecutionRepository executions, OutboxRepository outbox, LifecycleEvents events,
			JsonMapper jsonMapper, Clock clock, @Value("${flowforge.lease.duration}") Duration leaseDuration,
			@Value("${flowforge.dispatch.timeout}") Duration dispatchTimeout,
			@Value("${flowforge.retry.base-delay}") Duration retryBaseDelay,
			@Value("${flowforge.retry.max-delay}") Duration retryMaxDelay) {
		this.executions = executions;
		this.outbox = outbox;
		this.events = events;
		this.jsonMapper = jsonMapper;
		this.clock = clock;
		this.leaseDuration = leaseDuration;
		this.dispatchTimeout = dispatchTimeout;
		this.retryPolicy = new RetryPolicy(retryBaseDelay, retryMaxDelay);
	}

	public record Heartbeat(Instant leaseExpiresAt, boolean cancelRequested) {
	}

	/** Marks READY tasks DISPATCHED and writes their Kafka hints to the outbox in the same transaction. */
	@Transactional
	public List<TaskDispatch> dispatchReadyTasks(int limit) {
		List<TaskDispatch> dispatched = executions.dispatchReadyTasks(limit, clock.instant().plus(dispatchTimeout));
		for (TaskDispatch dispatch : dispatched) {
			outbox.insert(TaskDispatch.TOPIC, dispatch.workflowExecutionId(), jsonMapper.writeValueAsString(dispatch));
			events.taskDispatched(dispatch);
		}
		return dispatched;
	}

	/** @return the attempt to execute, or empty if the task is no longer DISPATCHED under that generation */
	@Transactional
	public Optional<TaskClaim> claim(UUID taskId, long dispatchGeneration, String workerId) {
		Instant now = clock.instant();
		return executions.claim(taskId, dispatchGeneration, workerId, now, now.plus(leaseDuration)).map(claimed -> {
			events.taskStarted(claimed);
			return new TaskClaim(claimed.context(), leaseDuration.toMillis());
		});
	}

	/** @return the renewed lease, or empty if the fencing token is stale and the worker must stop */
	@Transactional
	public Optional<Heartbeat> heartbeat(UUID taskId, long fencingToken) {
		Instant leaseExpiresAt = clock.instant().plus(leaseDuration);
		Optional<Heartbeat> heartbeat = executions.renewLease(taskId, fencingToken, leaseExpiresAt)
			.map(status -> new Heartbeat(leaseExpiresAt, status == TaskStatus.CANCEL_REQUESTED));
		if (heartbeat.isEmpty()) {
			events.staleFencingToken("heartbeat");
		}
		return heartbeat;
	}

	/** @return false if the fencing token is stale; the task is left untouched */
	@Transactional
	public boolean complete(UUID taskId, long fencingToken, Map<String, Object> output) {
		String outputJson = jsonMapper.writeValueAsString(output == null ? Map.of() : output);
		if (outputJson.getBytes(StandardCharsets.UTF_8).length > MAX_OUTPUT_BYTES) {
			return fail(taskId, fencingToken, "output exceeds " + MAX_OUTPUT_BYTES + " bytes", false);
		}
		Optional<TaskState> task = lockOwnedTask(taskId, fencingToken, "complete");
		return task.isPresent() && finishAttempt(taskId, task.get(), TaskStatus.SUCCEEDED, outputJson, null, null, null);
	}

	/**
	 * A retryable failure waits in RETRY_WAIT for a jittered backoff while attempts remain; otherwise the task fails.
	 * A failure after cancellation was requested completes the cancellation.
	 * @return false if the fencing token is stale; the task is left untouched
	 */
	@Transactional
	public boolean fail(UUID taskId, long fencingToken, String errorMessage, boolean retryable) {
		Optional<TaskState> locked = lockOwnedTask(taskId, fencingToken, "fail");
		if (locked.isEmpty()) {
			return false;
		}
		TaskState task = locked.get();
		String error = errorMessage == null || errorMessage.length() <= MAX_ERROR_LENGTH ? errorMessage
				: errorMessage.substring(0, MAX_ERROR_LENGTH);
		if (task.status() == TaskStatus.CANCEL_REQUESTED) {
			return finishAttempt(taskId, task, TaskStatus.CANCELLED, null, error, retryable, null);
		}
		if (retryable && task.attemptCount() < task.maxAttempts()) {
			Instant nextAttemptAt = clock.instant()
				.plus(retryPolicy.backoff(task.attemptCount(), ThreadLocalRandom.current()));
			return finishAttempt(taskId, task, TaskStatus.RETRY_WAIT, null, error, true, nextAttemptAt);
		}
		return finishAttempt(taskId, task, TaskStatus.FAILED, null, error, retryable, null);
	}

	/** Candidates for {@link #recover}: expired claims, leases and deadlines, and due retries. */
	@Transactional(readOnly = true)
	public List<UUID> findDueTasks(int limit) {
		return executions.findDueTasks(clock.instant(), limit);
	}

	/**
	 * Re-checks a sweeper candidate under lock and applies the one recovery that is due. A lost lease (crashed or
	 * partitioned worker) re-queues the task while attempts remain; its stale token can no longer complete it.
	 */
	@Transactional
	public void recover(UUID taskId) {
		Optional<TaskState> locked = executions.lockTask(taskId);
		if (locked.isEmpty()) {
			return;
		}
		TaskState task = locked.get();
		Instant now = clock.instant();
		boolean leaseExpired = reached(task.leaseExpiresAt(), now);
		boolean deadlinePassed = reached(task.deadlineAt(), now);
		switch (task.status()) {
			case DISPATCHED -> {
				if (leaseExpired) {
					executions.transition(taskId, TaskStatus.DISPATCHED, TaskStatus.READY);
				}
			}
			case RETRY_WAIT -> {
				if (reached(task.nextAttemptAt(), now)) {
					executions.transition(taskId, TaskStatus.RETRY_WAIT, TaskStatus.READY);
				}
			}
			case RUNNING -> {
				if (deadlinePassed) {
					finishAttempt(taskId, task, TaskStatus.TIMED_OUT, null, "attempt exceeded its timeout", null, null);
				}
				else if (leaseExpired) {
					TaskStatus outcome = task.attemptCount() < task.maxAttempts() ? TaskStatus.READY : TaskStatus.FAILED;
					if (finishAttempt(taskId, task, outcome, null, "worker lease expired", true, null)) {
						events.leaseExpired(task);
					}
				}
			}
			case CANCEL_REQUESTED -> {
				if (leaseExpired || deadlinePassed) {
					finishAttempt(taskId, task, TaskStatus.CANCELLED, null, "cancelled", null, null);
				}
			}
			default -> {
			}
		}
	}

	private Optional<TaskState> lockOwnedTask(UUID taskId, long fencingToken, String operation) {
		Optional<TaskState> owned = executions.lockTask(taskId)
			.filter(task -> task.fencingToken() != null && task.fencingToken() == fencingToken)
			.filter(task -> task.status() == TaskStatus.RUNNING || task.status() == TaskStatus.CANCEL_REQUESTED);
		if (owned.isEmpty()) {
			events.staleFencingToken(operation);
		}
		return owned;
	}

	private boolean finishAttempt(UUID taskId, TaskState task, TaskStatus outcome, String outputJson, String error,
			Boolean retryable, Instant nextAttemptAt) {
		Optional<Duration> ran = executions.finishAttempt(taskId, task.fencingToken(), task.status(), outcome,
				outputJson, error, retryable, nextAttemptAt);
		if (ran.isEmpty()) {
			return false;
		}
		events.attemptFinished(taskId, task, outcome, ran.get());
		if (outcome == TaskStatus.SUCCEEDED) {
			executions.promoteUnblockedTasks(task.executionId());
		}
		else if (outcome == TaskStatus.FAILED || outcome == TaskStatus.TIMED_OUT) {
			executions.skipUnstartedTasks(task.executionId());
		}
		if (outcome.isTerminal()) {
			executions.finishWorkflowIfAllTasksTerminal(task.executionId())
				.ifPresent(workflow -> events.workflowFinished(task.executionId(), workflow.workflowName(),
						workflow.status()));
		}
		return true;
	}

	private static boolean reached(Instant instant, Instant now) {
		return instant != null && !instant.isAfter(now);
	}
}
