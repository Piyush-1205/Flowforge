package com.piyush.flowforge.controller;

import com.piyush.flowforge.service.WorkflowDefinitionService;
import com.piyush.flowforge.domain.DagValidator.InvalidDefinitionException;
import com.piyush.flowforge.domain.WorkflowDefinition;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.net.URI;
import java.util.List;
import java.util.Set;

@RestController
@RequestMapping("/api/v1/workflows")
public class WorkflowDefinitionController {

	private final WorkflowDefinitionService service;

	public WorkflowDefinitionController(WorkflowDefinitionService service) {
		this.service = service;
	}

	@PostMapping
	public ResponseEntity<WorkflowDefinition> publish(@RequestBody WorkflowDefinition definition) {
		service.publish(definition);
		URI location = ServletUriComponentsBuilder.fromCurrentRequest()
			.path("/{name}/versions/{version}")
			.buildAndExpand(definition.name(), definition.version())
			.toUri();
		return ResponseEntity.created(location).body(definition);
	}

	@GetMapping
	public List<WorkflowDefinition> list() {
		return service.list();
	}

	/** Handler types a definition may reference; the UI uses this to validate before publishing. */
	@GetMapping("/handler-types")
	public Set<String> handlerTypes() {
		return service.handlerTypes();
	}

	@GetMapping("/{name}/versions/{version}")
	public WorkflowDefinition get(@PathVariable String name, @PathVariable int version) {
		return service.find(name, version)
			.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Workflow definition not found"));
	}

	@ExceptionHandler
	ProblemDetail handleInvalidDefinition(InvalidDefinitionException ex) {
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Invalid workflow definition");
		problem.setProperty("errors", ex.errors());
		return problem;
	}

	@ExceptionHandler
	ProblemDetail handleDuplicateVersion(DuplicateKeyException ex) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "Workflow definition version already exists");
	}
}
