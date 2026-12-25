package com.piyush.flowforge.repository;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

/** Outbox rows: written with the state change they announce, published to Kafka afterwards (ADR-003). */
// ponytail: published rows are kept; add time-based cleanup when flowforge_outbox_pending/age or table size needs it.
@Repository
public class OutboxRepository {

	private final JdbcClient jdbc;

	public OutboxRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	public record OutboxEvent(long id, String topic, String key, String payload, String traceParent) {
	}

	/** Keyed by execution, so one execution's messages stay ordered; carries the execution's trace context. */
	public void insert(String topic, UUID executionId, String payloadJson) {
		jdbc.sql("""
				INSERT INTO outbox_events (topic, message_key, payload, trace_parent)
				SELECT :topic, :key, CAST(:payload AS jsonb), trace_parent FROM workflow_executions WHERE id = :executionId
				""")
			.param("topic", topic)
			.param("key", executionId.toString())
			.param("payload", payloadJson)
			.param("executionId", executionId)
			.update();
	}

	/** Oldest unpublished rows, locked until the transaction ends; SKIP LOCKED lets publishers run concurrently. */
	public List<OutboxEvent> lockUnpublished(int limit) {
		return jdbc.sql("""
				SELECT id, topic, message_key, payload::text, trace_parent FROM outbox_events
				WHERE published_at IS NULL ORDER BY id LIMIT :limit
				FOR UPDATE SKIP LOCKED
				""")
			.param("limit", limit)
			.query((rs, rowNum) -> new OutboxEvent(rs.getLong("id"), rs.getString("topic"),
					rs.getString("message_key"), rs.getString("payload"), rs.getString("trace_parent")))
			.list();
	}

	public void markPublished(List<Long> ids) {
		jdbc.sql("UPDATE outbox_events SET published_at = now() WHERE id IN (:ids)").param("ids", ids).update();
	}

	public long countUnpublished() {
		return jdbc.sql("SELECT count(*) FROM outbox_events WHERE published_at IS NULL").query(Long.class).single();
	}

	/** Seconds since the oldest unpublished row was written; 0 when the outbox is drained. */
	public double oldestUnpublishedAgeSeconds() {
		return jdbc.sql("""
				SELECT COALESCE(EXTRACT(EPOCH FROM now() - min(created_at)), 0) FROM outbox_events
				WHERE published_at IS NULL
				""")
			.query(Double.class)
			.single();
	}
}
