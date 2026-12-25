package com.piyush.flowforge.scheduler;

import com.piyush.flowforge.service.OutboxPublisher;
import com.piyush.flowforge.service.TaskLifecycleService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Dispatches READY tasks into the outbox, then publishes the outbox to Kafka. If Kafka is down, rows wait in the
 * outbox and the sweeper returns unclaimed dispatches to READY, so no task is stranded.
 */
@Component
@ConditionalOnProperty(name = "flowforge.dispatcher.enabled", havingValue = "true", matchIfMissing = true)
public class TaskDispatcher {

	private static final Logger log = LoggerFactory.getLogger(TaskDispatcher.class);

	private static final int MAX_OUTBOX_BATCHES_PER_TICK = 10;

	private final TaskLifecycleService lifecycle;

	private final OutboxPublisher outbox;

	private final int batchSize;

	public TaskDispatcher(TaskLifecycleService lifecycle, OutboxPublisher outbox,
			@Value("${flowforge.dispatcher.batch-size}") int batchSize) {
		this.lifecycle = lifecycle;
		this.outbox = outbox;
		this.batchSize = batchSize;
	}

	@Scheduled(fixedDelayString = "${flowforge.dispatcher.interval-ms}")
	public void dispatch() {
		try {
			lifecycle.dispatchReadyTasks(batchSize);
			// Lifecycle events share the outbox, so one batch per tick falls behind under load; the cap keeps a
			// backlog from starving the next dispatch.
			for (int batch = 0; batch < MAX_OUTBOX_BATCHES_PER_TICK && outbox.publishPending() > 0; batch++) {
			}
		}
		catch (RuntimeException ex) {
			log.warn("Dispatch cycle failed; retried on the next tick: {}", ex.getMessage());
		}
	}
}
