package com.piyush.flowforge.domain;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** One immutable audit record: who did what to which resource, and when. */
public record AuditEntry(UUID id, String actorId, String actorRole, String action, String resourceType,
		String resourceId, Map<String, Object> metadata, Instant occurredAt) {
}
