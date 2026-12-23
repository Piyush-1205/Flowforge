package com.piyush.flowforge.scheduler;

import com.piyush.flowforge.service.TaskLifecycleService;
import com.piyush.flowforge.taskspi.RetryableTaskException;
import com.piyush.flowforge.taskspi.TaskContext;
import com.piyush.flowforge.taskspi.TaskHandler;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Polls PostgreSQL for READY tasks and runs their handlers on a bounded pool inside the control plane. Polling
 * (rather than in-memory hand-off) is what lets work resume after a restart. Each running attempt is heartbeated at a
 * third of the lease; the handler thread is interrupted when cancellation is requested or the lease is lost.
 * Replaced by Kafka-driven workers in Phase 4.
 */
@Component
@ConditionalOnProperty(name = "flowforge.runner.enabled", havingValue = "true", matchIfMissing = true)
public class InProcessTaskRunner {

	private static final Logger log = LoggerFactory.getLogger(InProcessTaskRunner.class);

	private static final long SHUTDOWN_GRACE_SECONDS = 30;

	private final TaskLifecycleService lifecycle;

	private final Map<String, TaskHandler> handlers;

	private final ExecutorService pool;

	private final Semaphore freeSlots;

	private final ScheduledExecutorService heartbeats = Executors
		.newSingleThreadScheduledExecutor(new CustomizableThreadFactory("flowforge-heartbeat-"));

	private final String workerId = "in-process-" + UUID.randomUUID();

	public InProcessTaskRunner(TaskLifecycleService lifecycle, List<TaskHandler> handlers,
			@Value("${flowforge.runner.concurrency}") int concurrency) {
		this.lifecycle = lifecycle;
		this.handlers = handlers.stream().collect(Collectors.toMap(TaskHandler::handlerType, Function.identity()));
		this.pool = Executors.newFixedThreadPool(concurrency, new CustomizableThreadFactory("flowforge-task-"));
		this.freeSlots = new Semaphore(concurrency);
	}

	/** Claims only as many tasks as there are idle threads, so the executor queue never grows unbounded. */
	@Scheduled(fixedDelayString = "${flowforge.runner.poll-interval-ms}")
	void dispatchReadyTasks() {
		if (pool.isShutdown()) {
			return;
		}
		int slots = freeSlots.drainPermits();
		if (slots == 0) {
			return;
		}
		List<UUID> claimed = List.of();
		try {
			claimed = lifecycle.dispatchReadyTasks(slots);
		}
		finally {
			freeSlots.release(slots - claimed.size());
		}
		for (UUID taskId : claimed) {
			pool.execute(() -> {
				try {
					run(taskId);
				}
				catch (RuntimeException ex) {
					log.error("Task {} could not be recorded; it stays in its current state", taskId, ex);
				}
				finally {
					freeSlots.release();
				}
			});
		}
	}

	private void run(UUID taskId) {
		TaskContext context = lifecycle.claim(taskId, workerId).orElse(null);
		if (context == null) {
			return;
		}
		long token = context.fencingToken();
		TaskHandler handler = handlers.get(context.handlerType());
		if (handler == null) {
			lifecycle.fail(taskId, token, "No handler registered for type " + context.handlerType(), false);
			return;
		}

		Map<String, Object> output = null;
		Exception failure = null;
		Thread worker = Thread.currentThread();
		AtomicBoolean executing = new AtomicBoolean(true);
		long period = Math.max(lifecycle.leaseDuration().toMillis() / 3, 1);
		ScheduledFuture<?> heartbeat = heartbeats.scheduleAtFixedRate(
				() -> heartbeat(taskId, token, worker, executing), period, period, TimeUnit.MILLISECONDS);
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
			Thread.interrupted();
		}

		if (failure == null) {
			if (!lifecycle.complete(taskId, token, output)) {
				log.info("Task {} attempt {} finished after losing its lease; result discarded", taskId,
						context.attempt());
			}
		}
		else if (failure instanceof InterruptedException && pool.isShutdown()) {
			// Shutting down: the lease expires and the sweeper re-queues the task; it did not fail.
			worker.interrupt();
		}
		else {
			log.warn("Task {} attempt {} failed: {}", taskId, context.attempt(), failure.getClass().getSimpleName());
			lifecycle.fail(taskId, token, failure.getClass().getSimpleName() + ": " + failure.getMessage(),
					failure instanceof RetryableTaskException);
		}
	}

	/** Renews the lease; interrupts the handler if cancellation was requested or the lease was lost. */
	private void heartbeat(UUID taskId, long token, Thread worker, AtomicBoolean executing) {
		try {
			boolean keepRunning = lifecycle.heartbeat(taskId, token).filter(h -> !h.cancelRequested()).isPresent();
			if (!keepRunning) {
				synchronized (executing) {
					if (executing.get()) {
						worker.interrupt();
					}
				}
			}
		}
		catch (RuntimeException ex) {
			log.warn("Heartbeat for task {} failed; retrying until the lease expires", taskId, ex);
		}
	}

	@PreDestroy
	void shutdown() throws InterruptedException {
		pool.shutdown();
		if (!pool.awaitTermination(SHUTDOWN_GRACE_SECONDS, TimeUnit.SECONDS)) {
			pool.shutdownNow();
		}
		heartbeats.shutdownNow();
	}
}
