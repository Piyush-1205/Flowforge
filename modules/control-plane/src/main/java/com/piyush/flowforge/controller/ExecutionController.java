package com.piyush.flowforge.controller;

import com.piyush.flowforge.service.ExecutionService;
import com.piyush.flowforge.service.ExecutionService.InsightsWindow;
import com.piyush.flowforge.service.ExecutionService.Submission;
import com.piyush.flowforge.domain.WorkflowExecution;
import com.piyush.flowforge.domain.WorkflowExecution.FailedTask;
import com.piyush.flowforge.domain.WorkflowExecution.Insights;
import com.piyush.flowforge.domain.WorkflowExecution.Summary;
import com.piyush.flowforge.domain.WorkflowExecution.TaskAttempt;
import com.piyush.flowforge.domain.WorkflowStatus;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
public class ExecutionController {

	private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 200;

	private static final int MAX_PAGE_SIZE = 100;

	private final ExecutionService service;

	private final SecretRedactor redactor;

	public ExecutionController(ExecutionService service, SecretRedactor redactor) {
		this.service = service;
		this.redactor = redactor;
	}

	@PostMapping("/executions")
	public ResponseEntity<WorkflowExecution> submit(@RequestHeader("Idempotency-Key") String idempotencyKey,
			@RequestBody SubmitExecutionRequest request) {
		if (idempotencyKey.isBlank() || idempotencyKey.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
					"Idempotency-Key must be 1-" + MAX_IDEMPOTENCY_KEY_LENGTH + " characters");
		}
		Submission submission = service.submit(idempotencyKey, request.workflowName(), request.version(),
				request.input());
		WorkflowExecution execution = redactor.execution(submission.execution());
		if (!submission.created()) {
			return ResponseEntity.ok(execution);
		}
		return ResponseEntity.created(ServletUriComponentsBuilder.fromCurrentRequest()
			.path("/{id}")
			.buildAndExpand(execution.id())
			.toUri()).body(execution);
	}

	/** Newest first, optionally filtered by workflow name and status. */
	@GetMapping("/executions")
	public List<Summary> list(@RequestParam(required = false) String workflowName,
			@RequestParam(required = false) WorkflowStatus status, @RequestParam(defaultValue = "50") int limit,
			@RequestParam(defaultValue = "0") int offset) {
		requireValidPage(limit, offset);
		return service.findSummaries(workflowName, status, limit, offset);
	}

	@GetMapping("/executions/stats")
	public Map<WorkflowStatus, Long> stats() {
		return service.countByStatus();
	}

	@GetMapping("/executions/insights")
	public Insights insights(@RequestParam(defaultValue = "24h") String window,
			@RequestParam(required = false) String workflowName) {
		InsightsWindow parsed = switch (window) {
			case "1h" -> InsightsWindow.HOUR;
			case "24h" -> InsightsWindow.DAY;
			case "7d" -> InsightsWindow.WEEK;
			default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "window must be 1h, 24h or 7d");
		};
		return service.insights(parsed, workflowName);
	}

	/** The ETag is the execution's version; send it back as {@code If-Match} on cancel. */
	@GetMapping("/executions/{id}")
	public ResponseEntity<WorkflowExecution> get(@PathVariable UUID id) {
		WorkflowExecution execution = service.find(id).orElseThrow(ExecutionController::notFound);
		return ResponseEntity.ok().eTag(String.valueOf(execution.version())).body(redactor.execution(execution));
	}

	@GetMapping("/executions/{id}/attempts")
	public List<TaskAttempt> attempts(@PathVariable UUID id) {
		return service.findAttempts(id).orElseThrow(ExecutionController::notFound).stream().map(redactor::attempt).toList();
	}

	@PostMapping("/executions/{id}/cancel")
	public WorkflowExecution cancel(@PathVariable UUID id,
			@RequestHeader(name = "If-Match", required = false) String ifMatch) {
		return redactor.execution(service.cancel(id, ifMatch == null ? null : parseVersion(ifMatch)));
	}

	@PostMapping("/executions/{id}/retry")
	public WorkflowExecution retry(@PathVariable UUID id) {
		return redactor.execution(service.resume(id));
	}

	@GetMapping("/tasks/failed")
	public List<FailedTask> failedTasks(@RequestParam(required = false) String workflowName,
			@RequestParam(defaultValue = "50") int limit, @RequestParam(defaultValue = "0") int offset) {
		requireValidPage(limit, offset);
		return service.findFailedTasks(workflowName, limit, offset).stream().map(redactor::failedTask).toList();
	}

	static void requireValidPage(int limit, int offset) {
		if (limit < 1 || limit > MAX_PAGE_SIZE || offset < 0) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
					"limit must be 1-" + MAX_PAGE_SIZE + " and offset must not be negative");
		}
	}

	private static long parseVersion(String ifMatch) {
		String tag = ifMatch.strip();
		if (tag.startsWith("W/")) {
			tag = tag.substring(2);
		}
		try {
			return Long.parseLong(tag.replace("\"", ""));
		}
		catch (NumberFormatException ex) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "If-Match must be an execution version ETag");
		}
	}

	private static ResponseStatusException notFound() {
		return new ResponseStatusException(HttpStatus.NOT_FOUND, "Workflow execution not found");
	}

	public record SubmitExecutionRequest(String workflowName, int version, Map<String, Object> input) {
	}
}
