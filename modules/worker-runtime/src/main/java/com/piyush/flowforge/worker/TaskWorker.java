package com.piyush.flowforge.worker;

import com.piyush.flowforge.taskspi.RetryableTaskException;
import com.piyush.flowforge.taskspi.TaskClaim;
import com.piyush.flowforge.taskspi.TaskContext;
import com.piyush.flowforge.taskspi.TaskDispatch;
import com.piyush.flowforge.taskspi.TaskHandler;
import io.micrometer.context.ContextSnapshotFactory;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Turns Kafka dispatch hints into task executions. A hint is only a suggestion: the worker claims the task from the
 * control plane, and a stale or duplicate hint simply fails to claim. Work runs on a bounded pool; the listener waits
 * briefly for a free slot and otherwise drops the hint, which the sweeper re-dispatches after the claim deadline.
 * The offset is committed once the hint is handed off, so a slow task never blocks its partition.
 */
@Component
public class TaskWorker {

	private static final Logger log = LoggerFactory.getLogger(TaskWorker.class);

	static final String SHUTDOWN_ERROR = "worker shutting down";

	/** How long interrupted tasks get to report their release before the worker exits regardless. */
	private static final Duration RELEASE_TIMEOUT = Duration.ofSeconds(10);

	private final ControlPlaneClient controlPlane;

	private final Map<String, TaskHandler> handlers;

	private final JsonMapper jsonMapper;

	private final Duration handoffTimeout;

	private final Duration shutdownGrace;

	private final ExecutorService pool;

	private final Semaphore freeSlots;

	private final ScheduledExecutorService heartbeats = Executors
		.newSingleThreadScheduledExecutor(new CustomizableThreadFactory("flowforge-heartbeat-"));

	private final ContextSnapshotFactory snapshots = ContextSnapshotFactory.builder().build();

	private final String workerId = "worker-" + UUID.randomUUID();

	public TaskWorker(ControlPlaneClient controlPlane, List<TaskHandler> handlers, JsonMapper jsonMapper,
			@Value("${flowforge.worker.concurrency}") int concurrency,
			@Value("${flowforge.worker.handoff-timeout}") Duration handoffTimeout,
			@Value("${flowforge.worker.shutdown-grace}") Duration shutdownGrace) {
		this.controlPlane = controlPlane;
		this.handlers = handlers.stream().collect(Collectors.toMap(TaskHandler::handlerType, Function.identity()));
		this.jsonMapper = jsonMapper;
		this.handoffTimeout = handoffTimeout;
		this.shutdownGrace = shutdownGrace;
		this.pool = Executors.newFixedThreadPool(concurrency, new CustomizableThreadFactory("flowforge-task-"));
		this.freeSlots = new Semaphore(concurrency);
	}

	@KafkaListener(topics = TaskDispatch.TOPIC, groupId = "${flowforge.worker.group-id}",
			properties = "max.poll.records=${flowforge.worker.concurrency}")
	void onDispatch(String payload) throws InterruptedException {
		TaskDispatch dispatch;
		try {
			dispatch = jsonMapper.readValue(payload, TaskDispatch.class);
		}
		catch (JacksonException ex) {
			log.warn("Dropping malformed dispatch hint: {}", ex.getOriginalMessage());
			return;
		}
		if (dispatch.version() != TaskDispatch.CURRENT_VERSION) {
			log.warn("Dropping dispatch hint with unsupported version {}", dispatch.version());
			return;
		}
		if (!freeSlots.tryAcquire(handoffTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
			log.warn("No free slot for task {}; it is re-dispatched after its claim deadline",
					dispatch.taskExecutionId());
			return;
		}
		try {
			// Carries the listener's trace (continued from the hint's traceparent header) onto the task thread.
			pool.execute(snapshots.captureAll().wrap(() -> {
				try {
					run(dispatch);
				}
				catch (RuntimeException ex) {
					log.error("Task {} could not be reported; its lease expires and it is re-queued",
							dispatch.taskExecutionId(), ex);
				}
				finally {
					freeSlots.release();
				}
			}));
		}
		catch (RejectedExecutionException ex) {
			freeSlots.release();
		}
	}

	private void run(TaskDispatch dispatch) {
		if (pool.isShutdown()) {
			return; // queued before shutdown began: leave it unclaimed for the next worker
		}
		TaskClaim claim = controlPlane.claim(dispatch, workerId).orElse(null);
		if (claim == null) {
			log.debug("Task {} was not claimable (duplicate or stale hint)", dispatch.taskExecutionId());
			return;
		}
		TaskContext context = claim.task();
		MDC.put("workflowExecutionId", context.workflowExecutionId().toString());
		MDC.put("taskExecutionId", context.taskExecutionId().toString());
		MDC.put("attemptNumber", String.valueOf(context.attempt()));
		try {
			execute(claim);
		}
		finally {
			MDC.remove("workflowExecutionId");
			MDC.remove("taskExecutionId");
			MDC.remove("attemptNumber");
		}
	}

	private void execute(TaskClaim claim) {
		TaskContext context = claim.task();
		UUID taskId = context.taskExecutionId();
		long token = context.fencingToken();
		TaskHandler handler = handlers.get(context.handlerType());
		if (handler == null) {
			controlPlane.fail(taskId, token, "No handler registered for type " + context.handlerType(), false);
			return;
		}

		Map<String, Object> output = null;
		Exception failure = null;
		boolean interrupted;
		Thread worker = Thread.currentThread();
		AtomicBoolean executing = new AtomicBoolean(true);
		long period = Math.max(claim.leaseMillis() / 3, 1);
		ScheduledFuture<?> heartbeat = heartbeats.scheduleAtFixedRate(
				snapshots.captureAll().wrap(() -> heartbeat(taskId, token, worker, executing)), period, period,
				TimeUnit.MILLISECONDS);
		try {
			output = handler.execute(context);
		}
		catch (Exception ex) {
			failure = ex;
		}
		finally {
			heartbeat.cancel(false);
			synchronized (executing) {
				executing.set(false);
			}
			interrupted = Thread.interrupted();
		}

		if (failure == null) {
			if (!controlPlane.complete(taskId, token, output)) {
				log.info("Task {} attempt {} finished after losing its lease; result discarded", taskId,
						context.attempt());
			}
		}
		else if ((failure instanceof InterruptedException || interrupted) && pool.isShutdown()) {
			// Stopped by shutdown, not by the task: report it as retryable so it is re-queued now instead of when the
			// lease expires.
			log.info("Task {} attempt {} interrupted by shutdown; releasing it for retry", taskId, context.attempt());
			controlPlane.fail(taskId, token, SHUTDOWN_ERROR, true);
		}
		else {
			log.warn("Task {} attempt {} failed: {}", taskId, context.attempt(), failure.getClass().getSimpleName());
			controlPlane.fail(taskId, token, failure.getClass().getSimpleName() + ": " + failure.getMessage(),
					failure instanceof RetryableTaskException);
		}
	}

	/** Renews the lease; interrupts the handler if cancellation was requested or the lease was lost. */
	private void heartbeat(UUID taskId, long token, Thread worker, AtomicBoolean executing) {
		try {
			if (!controlPlane.heartbeat(taskId, token)) {
				synchronized (executing) {
					if (executing.get()) {
						worker.interrupt();
					}
				}
			}
		}
		catch (RuntimeException ex) {
			log.warn("Heartbeat for task {} failed; retrying until the lease expires: {}", taskId, ex.getMessage());
		}
	}

	/**
	 * Runs after the Kafka listener has stopped, so no new work arrives while in-flight tasks drain. Handlers still
	 * running after the grace period are interrupted and report a retryable failure; any that ignore the interrupt are
	 * abandoned after a bounded wait, and their leases expire.
	 */
	@PreDestroy
	void shutdown() throws InterruptedException {
		pool.shutdown();
		if (!pool.awaitTermination(shutdownGrace.toMillis(), TimeUnit.MILLISECONDS)) {
			pool.shutdownNow();
			if (!pool.awaitTermination(RELEASE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
				log.warn("Some tasks ignored interruption; their leases will expire");
			}
		}
		heartbeats.shutdownNow();
	}
}
