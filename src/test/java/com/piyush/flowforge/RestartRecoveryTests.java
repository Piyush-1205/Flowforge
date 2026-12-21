package com.piyush.flowforge;

import com.piyush.flowforge.application.ExecutionService;
import com.piyush.flowforge.application.WorkflowDefinitionService;
import com.piyush.flowforge.domain.WorkflowDefinition;
import com.piyush.flowforge.domain.WorkflowDefinition.TaskDefinition;
import com.piyush.flowforge.domain.WorkflowExecution;
import com.piyush.flowforge.domain.WorkflowExecution.TaskExecution;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.piyush.flowforge.domain.TaskStatus.READY;
import static com.piyush.flowforge.domain.WorkflowStatus.COMPLETED;
import static com.piyush.flowforge.domain.WorkflowStatus.RUNNING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Starts the application twice against one database to prove execution state survives a control-plane restart. */
class RestartRecoveryTests {

	static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

	@BeforeAll
	static void startDatabase() {
		postgres.start();
	}

	@AfterAll
	static void stopDatabase() {
		postgres.stop();
	}

	@Test
	void resumesPersistedWorkflowAfterRestart() {
		UUID executionId;
		try (ConfigurableApplicationContext app = startApplication(false)) {
			app.getBean(WorkflowDefinitionService.class)
				.publish(new WorkflowDefinition("chain", 1, List.of(new TaskDefinition("a", "echo", null),
						new TaskDefinition("b", "echo", List.of("a")), new TaskDefinition("c", "echo", List.of("b")))));
			executionId = app.getBean(ExecutionService.class)
				.submit("restart-key", "chain", 1, Map.of("k", "v"))
				.execution()
				.id();

			WorkflowExecution beforeRestart = app.getBean(ExecutionService.class).find(executionId).orElseThrow();
			assertThat(beforeRestart.status()).isEqualTo(RUNNING);
			assertThat(beforeRestart.tasks()).filteredOn(task -> task.key().equals("a"))
				.extracting(TaskExecution::status)
				.containsExactly(READY);
		}

		try (ConfigurableApplicationContext app = startApplication(true)) {
			ExecutionService executions = app.getBean(ExecutionService.class);
			WorkflowExecution done = await().atMost(Duration.ofSeconds(15))
				.until(() -> executions.find(executionId).orElseThrow(), execution -> execution.status().isTerminal());

			assertThat(done.status()).isEqualTo(COMPLETED);
			assertThat(done.tasks()).extracting(TaskExecution::output).containsOnly(Map.of("k", "v"));
		}
	}

	private static ConfigurableApplicationContext startApplication(boolean runnerEnabled) {
		return new SpringApplicationBuilder(FlowforgeApplication.class).web(WebApplicationType.NONE)
			.run("--spring.datasource.url=" + postgres.getJdbcUrl(),
					"--spring.datasource.username=" + postgres.getUsername(),
					"--spring.datasource.password=" + postgres.getPassword(),
					"--flowforge.runner.enabled=" + runnerEnabled, "--flowforge.runner.poll-interval-ms=20");
	}
}
