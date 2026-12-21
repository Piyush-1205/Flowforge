package com.piyush.flowforge.scheduler;

import com.piyush.flowforge.application.TaskLifecycleService;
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
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Polls PostgreSQL for READY tasks and runs their handlers on a bounded pool inside the control plane. Polling
 * (rather than in-memory hand-off) is what lets work resume after a restart. Replaced by Kafka-driven workers in
 * Phase 4.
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
		TaskContext context = lifecycle.startAttempt(taskId).orElse(null);
		if (context == null) {
			return;
		}
		TaskHandler handler = handlers.get(context.handlerType());
		if (handler == null) {
			lifecycle.fail(taskId, context.fencingToken(), "No handler registered for type " + context.handlerType());
			return;
		}

		Map<String, Object> output;
		try {
			output = handler.execute(context);
		}
		catch (InterruptedException ex) {
			// Shutting down: leave the attempt RUNNING rather than recording a failure the task did not cause.
			Thread.currentThread().interrupt();
			return;
		}
		catch (Exception ex) {
			log.warn("Task {} attempt {} failed: {}", taskId, context.attempt(), ex.getClass().getSimpleName());
			lifecycle.fail(taskId, context.fencingToken(), ex.getClass().getSimpleName() + ": " + ex.getMessage());
			return;
		}
		lifecycle.complete(taskId, context.fencingToken(), output);
	}

	@PreDestroy
	void shutdown() throws InterruptedException {
		pool.shutdown();
		if (!pool.awaitTermination(SHUTDOWN_GRACE_SECONDS, TimeUnit.SECONDS)) {
			pool.shutdownNow();
		}
	}
}
