package com.piyush.flowforge.worker;

import com.piyush.flowforge.taskspi.TaskClaim;
import com.piyush.flowforge.taskspi.TaskDispatch;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.BufferingClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The worker protocol over HTTP. {@code 409} means the claim or fencing token is no longer current: the worker must
 * stop and discard its result. Network errors propagate; the lease then expires and the sweeper re-queues the task.
 * Every call authenticates with the worker's own account, which may use only the worker endpoints.
 */
@Component
public class ControlPlaneClient {

	private final RestClient http;

	public ControlPlaneClient(RestClient.Builder builder, @Value("${flowforge.worker.control-plane-url}") String baseUrl,
			@Value("${flowforge.worker.username}") String username,
			@Value("${flowforge.worker.password}") String password,
			@Value("${flowforge.worker.connect-timeout}") Duration connectTimeout,
			@Value("${flowforge.worker.read-timeout}") Duration readTimeout) {
		Assert.hasText(username, "flowforge.worker.username (FLOWFORGE_WORKER_USERNAME) is required");
		Assert.hasText(password, "flowforge.worker.password (FLOWFORGE_WORKER_PASSWORD) is required");
		JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(
				HttpClient.newBuilder().connectTimeout(connectTimeout).build());
		requestFactory.setReadTimeout(readTimeout);
		this.http = builder.baseUrl(baseUrl + "/api/v1/worker/tasks")
			.defaultHeaders(headers -> headers.setBasicAuth(username, password))
			// Buffered so every request carries Content-Length; the control plane refuses chunked bodies.
			.requestFactory(new BufferingClientHttpRequestFactory(requestFactory))
			.build();
	}

	public Optional<TaskClaim> claim(TaskDispatch dispatch, String workerId) {
		try {
			return Optional.ofNullable(post(dispatch.taskExecutionId(), "claim",
					Map.of("workerId", workerId, "dispatchGeneration", dispatch.dispatchGeneration()))
				.body(TaskClaim.class));
		}
		catch (HttpClientErrorException.Conflict ex) {
			return Optional.empty();
		}
	}

	/** @return false if the worker must stop: its token is stale or cancellation was requested */
	public boolean heartbeat(UUID taskId, long fencingToken) {
		try {
			Heartbeat heartbeat = post(taskId, "heartbeat", Map.of("fencingToken", fencingToken)).body(Heartbeat.class);
			return heartbeat != null && !heartbeat.cancelRequested();
		}
		catch (HttpClientErrorException.Conflict ex) {
			return false;
		}
	}

	/** @return false if the token was stale and the result was discarded */
	public boolean complete(UUID taskId, long fencingToken, Map<String, Object> output) {
		Map<String, Object> body = new HashMap<>();
		body.put("fencingToken", fencingToken);
		body.put("output", output);
		return accepted(taskId, "complete", body);
	}

	/** @return false if the token was stale and the failure was discarded */
	public boolean fail(UUID taskId, long fencingToken, String error, boolean retryable) {
		Map<String, Object> body = new HashMap<>();
		body.put("fencingToken", fencingToken);
		body.put("error", error);
		body.put("retryable", retryable);
		return accepted(taskId, "fail", body);
	}

	private boolean accepted(UUID taskId, String action, Map<String, Object> body) {
		try {
			post(taskId, action, body).toBodilessEntity();
			return true;
		}
		catch (HttpClientErrorException.Conflict ex) {
			return false;
		}
	}

	private RestClient.ResponseSpec post(UUID taskId, String action, Object body) {
		return http.post().uri("/{taskId}/{action}", taskId, action).body(body).retrieve();
	}

	record Heartbeat(boolean cancelRequested) {
	}
}
