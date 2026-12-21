package com.piyush.flowforge.api;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class WorkflowDefinitionApiTests {

	@Container
	@ServiceConnection
	static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

	@Autowired
	MockMvcTester mvc;

	@Test
	void publishesAndFetchesDefinition() {
		String body = diamond("order-processing", 1);

		assertThat(publish(body)).hasStatus(HttpStatus.CREATED)
			.hasHeader("Location", "http://localhost/api/v1/workflows/order-processing/versions/1")
			.bodyJson()
			.isLenientlyEqualTo(body);

		assertThat(mvc.get().uri("/api/v1/workflows/order-processing/versions/1")).hasStatusOk()
			.bodyJson()
			.isLenientlyEqualTo(body);
	}

	@Test
	void publishesNewVersionOfExistingWorkflow() {
		assertThat(publish(diamond("report", 1))).hasStatus(HttpStatus.CREATED);
		assertThat(publish(diamond("report", 2))).hasStatus(HttpStatus.CREATED);

		assertThat(mvc.get().uri("/api/v1/workflows/report/versions/2")).hasStatusOk()
			.bodyJson()
			.extractingPath("$.version")
			.isEqualTo(2);
	}

	@Test
	void rejectsDuplicateVersionWithConflict() {
		assertThat(publish(diamond("billing", 1))).hasStatus(HttpStatus.CREATED);

		assertThat(publish(diamond("billing", 1))).hasStatus(HttpStatus.CONFLICT)
			.bodyJson()
			.extractingPath("$.detail")
			.isEqualTo("Workflow definition version already exists");
	}

	@Test
	void rejectsCyclicDefinitionWithAllErrors() {
		String cyclic = """
				{"name": "cyclic", "version": 1, "tasks": [
				  {"key": "a", "handlerType": "echo", "dependsOn": ["b"]},
				  {"key": "b", "handlerType": "echo", "dependsOn": ["a"]}
				]}""";

		assertThat(publish(cyclic)).hasStatus(HttpStatus.BAD_REQUEST)
			.bodyJson()
			.extractingPath("$.errors")
			.asArray()
			.containsExactly("cycle detected; tasks in or downstream of a cycle: [a, b]");

		assertThat(mvc.get().uri("/api/v1/workflows/cyclic/versions/1")).hasStatus(HttpStatus.NOT_FOUND);
	}

	@Test
	void rejectsUnregisteredHandlerType() {
		String body = """
				{"name": "unsafe", "version": 1, "tasks": [{"key": "a", "handlerType": "shell.exec"}]}""";

		assertThat(publish(body)).hasStatus(HttpStatus.BAD_REQUEST)
			.bodyJson()
			.extractingPath("$.errors[0]")
			.isEqualTo("task 'a' uses unregistered handlerType 'shell.exec'");
	}

	@Test
	void rejectsMalformedJson() {
		assertThat(publish("{not json")).hasStatus(HttpStatus.BAD_REQUEST);
	}

	@Test
	void returnsNotFoundForUnknownVersion() {
		assertThat(mvc.get().uri("/api/v1/workflows/unknown/versions/7")).hasStatus(HttpStatus.NOT_FOUND)
			.bodyJson()
			.extractingPath("$.detail")
			.isEqualTo("Workflow definition not found");
	}

	private MvcTestResult publish(String body) {
		return mvc.post().uri("/api/v1/workflows").contentType(MediaType.APPLICATION_JSON).content(body).exchange();
	}

	private static String diamond(String name, int version) {
		return """
				{"name": "%s", "version": %d, "tasks": [
				  {"key": "a", "handlerType": "echo", "dependsOn": []},
				  {"key": "b", "handlerType": "echo", "dependsOn": ["a"]},
				  {"key": "c", "handlerType": "delay", "dependsOn": ["a"]},
				  {"key": "d", "handlerType": "http.mock", "dependsOn": ["b", "c"]}
				]}""".formatted(name, version);
	}
}
