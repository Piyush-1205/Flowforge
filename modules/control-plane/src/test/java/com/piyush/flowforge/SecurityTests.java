package com.piyush.flowforge;

import com.piyush.flowforge.domain.AuditEntry;
import com.piyush.flowforge.service.TaskLifecycleService;
import com.piyush.flowforge.taskspi.TaskDispatch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/**
 * Phase 6 trust boundaries over real HTTP: authentication, the role matrix, worker/user separation, secret redaction,
 * the audit trail, caller-scoped idempotency, body limits and public health probes.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT,
		properties = { "flowforge.dispatcher.enabled=false", "flowforge.sweeper.enabled=false" })
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class SecurityTests {

	@LocalServerPort
	int port;

	@Autowired
	TaskLifecycleService lifecycle;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	JsonMapper jsonMapper;

	final HttpClient http = HttpClient.newHttpClient();

	@Test
	void requestsWithoutValidCredentialsAreRejected() throws Exception {
		HttpResponse<String> anonymous = call("GET", "/api/v1/executions", null, null);
		assertThat(anonymous.statusCode()).isEqualTo(401);
		assertThat(anonymous.headers().firstValue("Content-Type")).hasValue("application/problem+json");
		assertThat(anonymous.headers().firstValue("WWW-Authenticate")).hasValue("Basic realm=\"flowforge\"");

		HttpResponse<String> fromConsole = send(request("GET", "/api/v1/executions", null, null)
			.header("X-Requested-With", "XMLHttpRequest"));
		assertThat(fromConsole.statusCode()).isEqualTo(401);
		assertThat(fromConsole.headers().firstValue("WWW-Authenticate")).isEmpty();

		// admin signs in first, so the wrong password is checked after a cached successful verification.
		assertThat(call("GET", "/api/v1/executions", "admin", null).statusCode()).isEqualTo(200);
		HttpResponse<String> wrongPassword = send(request("GET", "/api/v1/executions", null, null)
			.header("Authorization", "Basic YWRtaW46d3Jvbmc="));
		assertThat(wrongPassword.statusCode()).isEqualTo(401);
	}

	@Test
	void eachRoleReachesOnlyItsEndpoints() throws Exception {
		String workflow = "roles-" + UUID.randomUUID();
		assertThat(publish("operator", workflow).statusCode()).isEqualTo(403);
		assertThat(publish("worker", workflow).statusCode()).isEqualTo(403);
		assertThat(publish("author", workflow).statusCode()).isEqualTo(201);

		assertThat(submit("author", workflow, "{}", "k1").statusCode()).isEqualTo(403);
		assertThat(submit("operator", workflow, "{}", "k1").statusCode()).isEqualTo(201);

		for (String user : List.of("author", "operator", "admin")) {
			assertThat(call("GET", "/api/v1/executions", user, null).statusCode()).isEqualTo(200);
		}
		assertThat(call("GET", "/api/v1/executions", "worker", null).statusCode()).isEqualTo(403);
		assertThat(call("GET", "/api/v1/audit-logs", "operator", null).statusCode()).isEqualTo(403);
		assertThat(call("GET", "/api/v1/audit-logs", "admin", null).statusCode()).isEqualTo(200);

		String claim = "/api/v1/worker/tasks/" + UUID.randomUUID() + "/claim";
		String claimBody = "{\"workerId\":\"w\",\"dispatchGeneration\":1}";
		assertThat(call("POST", claim, "admin", claimBody).statusCode()).isEqualTo(403);
		assertThat(call("POST", claim, "worker", claimBody).statusCode()).isEqualTo(409);

		assertThat(call("DELETE", "/api/v1/executions/" + UUID.randomUUID(), "admin", null).statusCode())
			.isEqualTo(403);
	}

	@Test
	void meDescribesTheSignedInUser() throws Exception {
		HttpResponse<String> me = call("GET", "/api/v1/me", "operator", null);
		assertThat(me.statusCode()).isEqualTo(200);
		assertThat(jsonMapper.readTree(me.body()))
			.isEqualTo(jsonMapper.readTree("{\"username\":\"operator\",\"roles\":[\"OPERATOR\"]}"));
	}

	@Test
	void healthProbesArePublicAndOtherActuatorEndpointsAreNot() throws Exception {
		for (String probe : List.of("/actuator/health/liveness", "/actuator/health/readiness")) {
			HttpResponse<String> response = call("GET", probe, null, null);
			assertThat(response.statusCode()).isEqualTo(200);
			assertThat(response.body()).isEqualTo("{\"status\":\"UP\"}");
		}
		assertThat(call("GET", "/actuator/env", null, null).statusCode()).isEqualTo(401);
		assertThat(call("GET", "/actuator/env", "admin", null).statusCode()).isEqualTo(403);
	}

	@Test
	void secretsAreRedactedForOperatorsButDeliveredToWorkers() throws Exception {
		String workflow = "secrets-" + UUID.randomUUID();
		publish("author", workflow);
		HttpResponse<String> submitted = submit("operator", workflow,
				"{\"apiKey\":\"sk-live-123\",\"db\":{\"password\":\"hunter2\"},\"region\":\"eu\"}", "k1");
		assertThat(submitted.statusCode()).isEqualTo(201);
		JsonNode execution = jsonMapper.readTree(submitted.body());
		String id = execution.get("id").asString();

		String shown = call("GET", "/api/v1/executions/" + id, "admin", null).body();
		for (String body : List.of(submitted.body(), shown)) {
			assertThat(body).doesNotContain("sk-live-123", "hunter2");
			assertThat(jsonMapper.readTree(body).get("input")).isEqualTo(
					jsonMapper.readTree("{\"apiKey\":\"***\",\"db\":{\"password\":\"***\"},\"region\":\"eu\"}"));
		}

		TaskDispatch dispatch = lifecycle.dispatchReadyTasks(100)
			.stream()
			.filter(d -> d.workflowExecutionId().toString().equals(id))
			.findFirst()
			.orElseThrow();
		HttpResponse<String> claimed = call("POST", "/api/v1/worker/tasks/" + dispatch.taskExecutionId() + "/claim",
				"worker", "{\"workerId\":\"w\",\"dispatchGeneration\":" + dispatch.dispatchGeneration() + "}");
		assertThat(claimed.statusCode()).isEqualTo(200);
		assertThat(claimed.body()).contains("sk-live-123", "hunter2");

		long token = jsonMapper.readTree(claimed.body()).get("task").get("fencingToken").asLong();
		assertThat(call("POST", "/api/v1/worker/tasks/" + dispatch.taskExecutionId() + "/fail", "worker",
				"{\"fencingToken\":" + token + ",\"error\":\"upstream rejected password=hunter2\"}")
			.statusCode()).isEqualTo(204);

		String attempts = call("GET", "/api/v1/executions/" + id + "/attempts", "operator", null).body();
		assertThat(jsonMapper.readTree(attempts).get(0).get("errorMessage").asString())
			.isEqualTo("upstream rejected password=***");
		String failed = call("GET", "/api/v1/tasks/failed?workflowName=" + workflow, "operator", null).body();
		assertThat(failed).doesNotContain("hunter2").contains("password=***");
	}

	@Test
	void actionsAreAuditedAndTheAuditLogIsAppendOnly() throws Exception {
		String workflow = "audited-" + UUID.randomUUID();
		publish("author", workflow);
		String cancelled = jsonMapper.readTree(submit("operator", workflow, "{}", "k1").body()).get("id").asString();
		assertThat(call("POST", "/api/v1/executions/" + cancelled + "/cancel", "operator", null).statusCode())
			.isEqualTo(200);

		String retried = jsonMapper.readTree(submit("operator", workflow, "{}", "k2").body()).get("id").asString();
		TaskDispatch dispatch = lifecycle.dispatchReadyTasks(100)
			.stream()
			.filter(d -> d.workflowExecutionId().toString().equals(retried))
			.findFirst()
			.orElseThrow();
		long token = lifecycle.claim(dispatch.taskExecutionId(), dispatch.dispatchGeneration(), "w")
			.orElseThrow()
			.task()
			.fencingToken();
		lifecycle.fail(dispatch.taskExecutionId(), token, "boom", false);
		assertThat(call("POST", "/api/v1/executions/" + retried + "/retry", "admin", null).statusCode())
			.isEqualTo(200);

		List<AuditEntry> log = jsonMapper.readValue(call("GET", "/api/v1/audit-logs?limit=100", "admin", null).body(),
				new TypeReference<>() {
				});
		assertThat(log).filteredOn(entry -> List.of(workflow + ":1", cancelled, retried).contains(entry.resourceId()))
			.extracting(AuditEntry::action, AuditEntry::actorId, AuditEntry::actorRole, AuditEntry::resourceId)
			.containsExactlyInAnyOrder(
					tuple("WORKFLOW_PUBLISHED", "author", "WORKFLOW_AUTHOR",
							workflow + ":1"),
					tuple("EXECUTION_STARTED", "operator", "OPERATOR", cancelled),
					tuple("EXECUTION_CANCEL_REQUESTED", "operator", "OPERATOR",
							cancelled),
					tuple("EXECUTION_STARTED", "operator", "OPERATOR", retried),
					tuple("EXECUTION_RETRIED", "admin", "ADMIN", retried));

		for (String tamper : List.of("UPDATE audit_logs SET actor_id = 'intruder'", "DELETE FROM audit_logs",
				"TRUNCATE audit_logs")) {
			assertThatThrownBy(() -> jdbc.sql(tamper).update()).isInstanceOf(DataAccessException.class)
				.hasMessageContaining("audit_logs is append-only");
		}
	}

	@Test
	void idempotencyKeysAreScopedToTheCaller() throws Exception {
		String workflow = "scoped-" + UUID.randomUUID();
		publish("author", workflow);
		HttpResponse<String> first = submit("operator", workflow, "{}", "shared-key");
		HttpResponse<String> otherCaller = submit("admin", workflow, "{}", "shared-key");
		HttpResponse<String> replay = submit("operator", workflow, "{}", "shared-key");

		assertThat(List.of(first.statusCode(), otherCaller.statusCode(), replay.statusCode()))
			.containsExactly(201, 201, 200);
		String firstId = jsonMapper.readTree(first.body()).get("id").asString();
		assertThat(jsonMapper.readTree(otherCaller.body()).get("id").asString()).isNotEqualTo(firstId);
		assertThat(jsonMapper.readTree(replay.body()).get("id").asString()).isEqualTo(firstId);
	}

	@Test
	void oversizedBodiesAreRejectedBeforeTheyAreRead() throws Exception {
		HttpResponse<String> response = call("POST", "/api/v1/workflows", "author", "x".repeat(2 * 1024 * 1024));
		assertThat(response.statusCode()).isEqualTo(413);
	}

	@Test
	void secretsAreMaskedInLogs(CapturedOutput output) {
		LoggerFactory.getLogger(SecurityTests.class)
			.warn("login failed password=hunter2 api_key: sk-123 Authorization: Bearer abc.def region=eu");

		assertThat(output.getOut()).contains("password=*** api_key: *** Authorization: Bearer *** region=eu")
			.doesNotContain("hunter2", "sk-123", "abc.def");
	}

	// ---------------------------------------------------------------- helpers

	private HttpResponse<String> publish(String user, String name) throws IOException, InterruptedException {
		return call("POST", "/api/v1/workflows", user, "{\"name\":\"" + name
				+ "\",\"version\":1,\"tasks\":[{\"key\":\"a\",\"handlerType\":\"echo\",\"dependsOn\":[]}]}");
	}

	private HttpResponse<String> submit(String user, String workflow, String input, String idempotencyKey)
			throws IOException, InterruptedException {
		return send(request("POST", "/api/v1/executions", user,
				"{\"workflowName\":\"" + workflow + "\",\"version\":1,\"input\":" + input + "}")
			.header("Idempotency-Key", idempotencyKey));
	}

	private HttpResponse<String> call(String method, String path, String user, String body)
			throws IOException, InterruptedException {
		return send(request(method, path, user, body));
	}

	private HttpRequest.Builder request(String method, String path, String user, String body) {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
			.method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body))
			.header("Content-Type", "application/json");
		return user == null ? request : request.header("Authorization", TestcontainersConfiguration.basicAuth(user));
	}

	private HttpResponse<String> send(HttpRequest.Builder request) throws IOException, InterruptedException {
		return http.send(request.build(), BodyHandlers.ofString());
	}
}
