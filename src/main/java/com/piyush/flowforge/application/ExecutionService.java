package com.piyush.flowforge.application;

import com.piyush.flowforge.domain.WorkflowDefinition;
import com.piyush.flowforge.domain.WorkflowExecution;
import com.piyush.flowforge.domain.WorkflowExecution.TaskAttempt;
import com.piyush.flowforge.persistence.ExecutionRepository;
import com.piyush.flowforge.persistence.WorkflowDefinitionRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
public class ExecutionService {

	public static final int MAX_INPUT_BYTES = 64 * 1024;

	private final ExecutionRepository executions;

	private final WorkflowDefinitionRepository definitions;

	private final JsonMapper jsonMapper;

	public ExecutionService(ExecutionRepository executions, WorkflowDefinitionRepository definitions,
			JsonMapper jsonMapper) {
		this.executions = executions;
		this.definitions = definitions;
		this.jsonMapper = jsonMapper;
	}

	/**
	 * Creates an execution, or returns the existing one when the same idempotency key is replayed with the same
	 * workflow version and input. Reusing a key with different content is rejected with 409.
	 */
	@Transactional
	public Submission submit(String idempotencyKey, String workflowName, int version, Map<String, Object> input) {
		// Keys are sorted so that semantically identical JSON produces the same idempotency hash.
		String inputJson = jsonMapper.writer()
			.with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
			.writeValueAsString(input == null ? Map.of() : input);
		if (inputJson.getBytes(StandardCharsets.UTF_8).length > MAX_INPUT_BYTES) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "input exceeds " + MAX_INPUT_BYTES + " bytes");
		}
		String inputHash = sha256(version + ":" + inputJson);

		WorkflowDefinition definition = definitions.find(workflowName, version)
			.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Workflow definition not found"));

		Optional<UUID> created = executions.insertExecution(workflowName, version, idempotencyKey, inputHash, inputJson);
		if (created.isEmpty()) {
			UUID replayed = executions.findReplay(workflowName, idempotencyKey, inputHash)
				.orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT,
						"Idempotency-Key was already used with a different request"));
			return new Submission(executions.find(replayed).orElseThrow(), false);
		}
		executions.insertTasks(created.get(), definition.tasks());
		return new Submission(executions.find(created.get()).orElseThrow(), true);
	}

	@Transactional(readOnly = true)
	public Optional<WorkflowExecution> find(UUID executionId) {
		return executions.find(executionId);
	}

	@Transactional(readOnly = true)
	public Optional<List<TaskAttempt>> findAttempts(UUID executionId) {
		return executions.exists(executionId) ? Optional.of(executions.findAttempts(executionId)) : Optional.empty();
	}

	private static String sha256(String value) {
		try {
			return HexFormat.of()
				.formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException("SHA-256 is required on every Java platform", ex);
		}
	}

	public record Submission(WorkflowExecution execution, boolean created) {
	}
}
