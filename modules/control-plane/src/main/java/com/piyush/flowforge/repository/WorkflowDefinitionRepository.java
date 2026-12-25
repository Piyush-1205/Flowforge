package com.piyush.flowforge.repository;

import com.piyush.flowforge.domain.WorkflowDefinition;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Optional;

@Repository
public class WorkflowDefinitionRepository {

	private final JdbcClient jdbc;

	private final JsonMapper jsonMapper;

	public WorkflowDefinitionRepository(JdbcClient jdbc, JsonMapper jsonMapper) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
	}

	/**
	 * @throws org.springframework.dao.DuplicateKeyException if this name and version already exist
	 */
	public void insert(WorkflowDefinition definition) {
		jdbc.sql("""
				INSERT INTO workflow_definitions (name, version, definition_json)
				VALUES (:name, :version, CAST(:json AS jsonb))
				""")
			.param("name", definition.name())
			.param("version", definition.version())
			.param("json", jsonMapper.writeValueAsString(definition))
			.update();
	}

	/** Newest version first within each name. */
	public List<WorkflowDefinition> findAll(int limit) {
		return jdbc.sql("SELECT definition_json::text FROM workflow_definitions ORDER BY name, version DESC LIMIT :limit")
			.param("limit", limit)
			.query(String.class)
			.list()
			.stream()
			.map(json -> jsonMapper.readValue(json, WorkflowDefinition.class))
			.toList();
	}

	public Optional<WorkflowDefinition> find(String name, int version) {
		return jdbc.sql("SELECT definition_json::text FROM workflow_definitions WHERE name = :name AND version = :version")
			.param("name", name)
			.param("version", version)
			.query(String.class)
			.optional()
			.map(json -> jsonMapper.readValue(json, WorkflowDefinition.class));
	}
}
