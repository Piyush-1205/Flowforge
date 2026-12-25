package com.piyush.flowforge.service;

import com.piyush.flowforge.repository.OutboxRepository;
import com.piyush.flowforge.repository.OutboxRepository.OutboxEvent;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Publishes outbox rows to Kafka. A batch is sent and then marked published in one transaction, so a crash or send
 * failure after some messages left leaves the rows unpublished and they are sent again: delivery is at-least-once,
 * and duplicates are harmless because a claim succeeds only once.
 */
@Service
public class OutboxPublisher {

	private final OutboxRepository outbox;

	private final KafkaTemplate<String, String> kafka;

	private final int batchSize;

	private final Duration sendTimeout;

	public OutboxPublisher(OutboxRepository outbox, KafkaTemplate<String, String> kafka,
			@Value("${flowforge.outbox.batch-size}") int batchSize,
			@Value("${flowforge.outbox.send-timeout}") Duration sendTimeout) {
		this.outbox = outbox;
		this.kafka = kafka;
		this.batchSize = batchSize;
		this.sendTimeout = sendTimeout;
	}

	/** @return how many rows were published */
	@Transactional
	public int publishPending() {
		List<OutboxEvent> events = outbox.lockUnpublished(batchSize);
		if (events.isEmpty()) {
			return 0;
		}
		CompletableFuture<?>[] sends = events.stream()
			.map(event -> kafka.send(event.topic(), event.key(), event.payload()))
			.toArray(CompletableFuture[]::new);
		try {
			CompletableFuture.allOf(sends).get(sendTimeout.toMillis(), TimeUnit.MILLISECONDS);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("Interrupted while publishing the outbox", ex);
		}
		catch (ExecutionException | TimeoutException ex) {
			throw new IllegalStateException("Kafka did not acknowledge the outbox batch", ex);
		}
		outbox.markPublished(events.stream().map(OutboxEvent::id).toList());
		return events.size();
	}
}
