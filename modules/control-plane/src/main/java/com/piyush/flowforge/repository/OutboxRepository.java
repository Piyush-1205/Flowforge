package com.piyush.flowforge.repository;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.List;

/** Outbox rows: written with the state change they announce, published to Kafka afterwards (ADR-003). */
// ponytail: published rows are kept; add time-based cleanup when outbox growth shows up in Phase 7 metrics.
@Repository
public class OutboxRepository {

	private final JdbcClient jdbc;

	public OutboxRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	public record OutboxEvent(long id, String topic, String key, String payload) {
	}

	public void insert(String topic, String key, String payloadJson) {
		jdbc.sql("INSERT INTO outbox_events (topic, message_key, payload) VALUES (:topic, :key, CAST(:payload AS jsonb))")
			.param("topic", topic)
			.param("key", key)
			.param("payload", payloadJson)
			.update();
	}

	/** Oldest unpublished rows, locked until the transaction ends; SKIP LOCKED lets publishers run concurrently. */
	public List<OutboxEvent> lockUnpublished(int limit) {
		return jdbc.sql("""
				SELECT id, topic, message_key, payload::text FROM outbox_events
				WHERE published_at IS NULL ORDER BY id LIMIT :limit
				FOR UPDATE SKIP LOCKED
				""")
			.param("limit", limit)
			.query((rs, rowNum) -> new OutboxEvent(rs.getLong("id"), rs.getString("topic"),
					rs.getString("message_key"), rs.getString("payload")))
			.list();
	}

	public void markPublished(List<Long> ids) {
		jdbc.sql("UPDATE outbox_events SET published_at = now() WHERE id IN (:ids)").param("ids", ids).update();
	}
}
