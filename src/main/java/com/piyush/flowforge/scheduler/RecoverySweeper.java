package com.piyush.flowforge.scheduler;

import com.piyush.flowforge.service.ExecutionService;
import com.piyush.flowforge.service.TaskLifecycleService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.function.Consumer;

/**
 * Reconciles state the database says is overdue: workflow timeouts, unclaimed dispatches, expired leases, attempt
 * deadlines and due retries. Each item is re-checked under lock in its own transaction, so several control-plane
 * instances can sweep concurrently and one bad item does not block the rest.
 */
@Component
@ConditionalOnProperty(name = "flowforge.sweeper.enabled", havingValue = "true", matchIfMissing = true)
public class RecoverySweeper {

	private static final Logger log = LoggerFactory.getLogger(RecoverySweeper.class);

	private final ExecutionService executions;

	private final TaskLifecycleService lifecycle;

	private final int batchSize;

	public RecoverySweeper(ExecutionService executions, TaskLifecycleService lifecycle,
			@Value("${flowforge.sweeper.batch-size}") int batchSize) {
		this.executions = executions;
		this.lifecycle = lifecycle;
		this.batchSize = batchSize;
	}

	@Scheduled(fixedDelayString = "${flowforge.sweeper.interval-ms}")
	public void sweep() {
		executions.findTimedOutWorkflows(batchSize).forEach(id -> safely(id, executions::timeOutIfDue));
		lifecycle.findDueTasks(batchSize).forEach(id -> safely(id, lifecycle::recover));
	}

	private static void safely(UUID id, Consumer<UUID> recovery) {
		try {
			recovery.accept(id);
		}
		catch (RuntimeException ex) {
			log.error("Recovery of {} failed; retried on the next sweep", id, ex);
		}
	}
}
