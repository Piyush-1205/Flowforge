package com.piyush.flowforge.api;

import com.piyush.flowforge.application.ExecutionService;
import com.piyush.flowforge.application.ExecutionService.Submission;
import com.piyush.flowforge.domain.WorkflowExecution;
import com.piyush.flowforge.domain.WorkflowExecution.TaskAttempt;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/executions")
public class ExecutionController {

	private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 200;

	private final ExecutionService service;

	public ExecutionController(ExecutionService service) {
		this.service = service;
	}

	@PostMapping
	public ResponseEntity<WorkflowExecution> submit(@RequestHeader("Idempotency-Key") String idempotencyKey,
			@RequestBody SubmitExecutionRequest request) {
		if (idempotencyKey.isBlank() || idempotencyKey.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
					"Idempotency-Key must be 1-" + MAX_IDEMPOTENCY_KEY_LENGTH + " characters");
		}
		Submission submission = service.submit(idempotencyKey, request.workflowName(), request.version(),
				request.input());
		if (!submission.created()) {
			return ResponseEntity.ok(submission.execution());
		}
		return ResponseEntity.created(ServletUriComponentsBuilder.fromCurrentRequest()
			.path("/{id}")
			.buildAndExpand(submission.execution().id())
			.toUri()).body(submission.execution());
	}

	@GetMapping("/{id}")
	public WorkflowExecution get(@PathVariable UUID id) {
		return service.find(id).orElseThrow(ExecutionController::notFound);
	}

	@GetMapping("/{id}/attempts")
	public List<TaskAttempt> attempts(@PathVariable UUID id) {
		return service.findAttempts(id).orElseThrow(ExecutionController::notFound);
	}

	private static ResponseStatusException notFound() {
		return new ResponseStatusException(HttpStatus.NOT_FOUND, "Workflow execution not found");
	}

	public record SubmitExecutionRequest(String workflowName, int version, Map<String, Object> input) {
	}
}
