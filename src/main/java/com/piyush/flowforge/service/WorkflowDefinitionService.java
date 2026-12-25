package com.piyush.flowforge.service;

import com.piyush.flowforge.domain.DagValidator;
import com.piyush.flowforge.domain.WorkflowDefinition;
import com.piyush.flowforge.repository.WorkflowDefinitionRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

@Service
public class WorkflowDefinitionService {

	private static final int MAX_LISTED = 500;

	private final WorkflowDefinitionRepository repository;

	private final Set<String> allowedHandlerTypes;

	public WorkflowDefinitionService(WorkflowDefinitionRepository repository,
			@Value("${flowforge.handlers.allowed}") Set<String> allowedHandlerTypes) {
		this.repository = repository;
		this.allowedHandlerTypes = Set.copyOf(allowedHandlerTypes);
	}

	/**
	 * Concurrent publishes of the same name and version are resolved by the database unique constraint: exactly one
	 * succeeds, the rest fail with {@link org.springframework.dao.DuplicateKeyException}.
	 */
	public void publish(WorkflowDefinition definition) {
		DagValidator.validate(definition, allowedHandlerTypes);
		repository.insert(definition);
	}

	public Optional<WorkflowDefinition> find(String name, int version) {
		return repository.find(name, version);
	}

	// ponytail: unpaginated up to MAX_LISTED; add paging when a deployment holds more definitions than that.
	public List<WorkflowDefinition> list() {
		return repository.findAll(MAX_LISTED);
	}

	public Set<String> handlerTypes() {
		return new TreeSet<>(allowedHandlerTypes);
	}
}
