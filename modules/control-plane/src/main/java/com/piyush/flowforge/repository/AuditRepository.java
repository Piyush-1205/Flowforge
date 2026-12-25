package com.piyush.flowforge.repository;

import com.piyush.flowforge.domain.AuditEntry;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Insert and read only: {@code audit_logs} rejects UPDATE, DELETE and TRUNCATE at the database level (V5). */
@Repository
public class AuditRepository {

	private static final TypeReference<Map<String, Object>> JSON_OBJECT = new TypeReference<>() {
	};

	private final JdbcClient jdbc;

	private final JsonMapper jsonMapper;

	public AuditRepository(JdbcClient jdbc, JsonMapper jsonMapper) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
	}

	public void insert(String actorId, String actorRole, String action, String resourceType, String resourceId,
			Map<String, Object> metadata, Instant occurredAt) {
		jdbc.sql("""
				INSERT INTO audit_logs (actor_id, actor_role, action, resource_type, resource_id, metadata_json, occurred_at)
				VALUES (:actorId, :actorRole, :action, :resourceType, :resourceId, CAST(:metadata AS jsonb), :occurredAt)
				""")
			.param("actorId", actorId)
			.param("actorRole", actorRole)
			.param("action", action)
			.param("resourceType", resourceType)
			.param("resourceId", resourceId)
			.param("metadata", jsonMapper.writeValueAsString(metadata))
			.param("occurredAt", occurredAt.atOffset(ZoneOffset.UTC))
			.update();
	}

	/** Newest first. */
	public List<AuditEntry> find(int limit, int offset) {
		return jdbc.sql("""
				SELECT id, actor_id, actor_role, action, resource_type, resource_id, metadata_json::text, occurred_at
				FROM audit_logs ORDER BY occurred_at DESC, id LIMIT :limit OFFSET :offset
				""")
			.param("limit", limit)
			.param("offset", offset)
			.query((rs, rowNum) -> new AuditEntry(rs.getObject("id", UUID.class), rs.getString("actor_id"),
					rs.getString("actor_role"), rs.getString("action"), rs.getString("resource_type"),
					rs.getString("resource_id"), jsonMapper.readValue(rs.getString("metadata_json"), JSON_OBJECT),
					rs.getTimestamp("occurred_at").toInstant()))
			.list();
	}
}
