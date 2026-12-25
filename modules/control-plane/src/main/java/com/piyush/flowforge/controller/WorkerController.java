package com.piyush.flowforge.controller;

import com.piyush.flowforge.service.TaskLifecycleService;
import com.piyush.flowforge.service.TaskLifecycleService.Heartbeat;
import com.piyush.flowforge.taskspi.TaskClaim;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.UUID;

/**
 * Worker protocol: claim a dispatched task, heartbeat to keep the lease, then complete or fail it with the fencing
 * token from the claim. A token superseded by a newer attempt is rejected with {@code 409 STALE_FENCING_TOKEN}.
 */
// ponytail: unauthenticated until Phase 6 adds worker credentials; reachable only on a trusted network until then.
@RestController
@RequestMapping("/api/v1/worker/tasks/{taskId}")
public class WorkerController {

	private static final int MAX_WORKER_ID_LENGTH = 100;

	private final TaskLifecycleService lifecycle;

	public WorkerController(TaskLifecycleService lifecycle) {
		this.lifecycle = lifecycle;
	}

	@PostMapping("/claim")
	public TaskClaim claim(@PathVariable UUID taskId, @RequestBody ClaimRequest request) {
		if (request.workerId() == null || request.workerId().isBlank()
				|| request.workerId().length() > MAX_WORKER_ID_LENGTH) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
					"workerId must be 1-" + MAX_WORKER_ID_LENGTH + " characters");
		}
		if (request.dispatchGeneration() == null) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "dispatchGeneration is required");
		}
		return lifecycle.claim(taskId, request.dispatchGeneration(), request.workerId())
			.orElseThrow(() -> conflict("TASK_NOT_CLAIMABLE", "Task is not waiting to be claimed under this dispatch"));
	}

	@PostMapping("/heartbeat")
	public Heartbeat heartbeat(@PathVariable UUID taskId, @RequestBody HeartbeatRequest request) {
		return lifecycle.heartbeat(taskId, request.fencingToken()).orElseThrow(WorkerController::staleToken);
	}

	@PostMapping("/complete")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void complete(@PathVariable UUID taskId, @RequestBody CompleteRequest request) {
		if (!lifecycle.complete(taskId, request.fencingToken(), request.output())) {
			throw staleToken();
		}
	}

	@PostMapping("/fail")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void fail(@PathVariable UUID taskId, @RequestBody FailRequest request) {
		if (!lifecycle.fail(taskId, request.fencingToken(), request.error(), Boolean.TRUE.equals(request.retryable()))) {
			throw staleToken();
		}
	}

	private static ErrorResponseException staleToken() {
		return conflict("STALE_FENCING_TOKEN", "Fencing token is no longer active for this task");
	}

	private static ErrorResponseException conflict(String code, String detail) {
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, detail);
		problem.setProperty("code", code);
		return new ErrorResponseException(HttpStatus.CONFLICT, problem, null);
	}

	/** {@code dispatchGeneration} comes from the Kafka hint; a hint from an earlier dispatch cannot claim. */
	public record ClaimRequest(String workerId, Long dispatchGeneration) {
	}

	public record HeartbeatRequest(long fencingToken) {
	}

	public record CompleteRequest(long fencingToken, Map<String, Object> output) {
	}

	/** {@code retryable} defaults to false: failures are permanent unless the worker says otherwise. */
	public record FailRequest(long fencingToken, String error, Boolean retryable) {
	}
}
