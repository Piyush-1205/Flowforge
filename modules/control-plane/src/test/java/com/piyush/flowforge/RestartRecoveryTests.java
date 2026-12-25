package com.piyush.flowforge;

import com.piyush.flowforge.service.ExecutionService;
import com.piyush.flowforge.service.WorkflowDefinitionService;
import com.piyush.flowforge.domain.WorkflowDefinition;
import com.piyush.flowforge.domain.WorkflowDefinition.TaskDefinition;
import com.piyush.flowforge.domain.WorkflowExecution;
import com.piyush.flowforge.domain.WorkflowExecution.TaskExecution;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.kafka.KafkaContainer;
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

/**
 * Starts the control plane twice against one database to prove execution state survives a restart: the first
 * instance accepts the workflow but never dispatches; the second dispatches it to a worker, which completes it.
 */
class RestartRecoveryTests {

	static final PostgreSQLContainer postgres = new PostgreSQLContainer(TestcontainersConfiguration.POSTGRES_IMAGE);

	static final KafkaContainer kafka = new KafkaContainer(TestcontainersConfiguration.KAFKA_IMAGE);

	@BeforeAll
	static void startInfrastructure() {
		postgres.start();
		kafka.start();
	}

	@AfterAll
	static void stopInfrastructure() {
		kafka.stop();
		postgres.stop();
	}

	@Test
	void resumesPersistedWorkflowAfterRestart() {
		UUID executionId;
		try (ConfigurableApplicationContext app = startControlPlane(false)) {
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

		try (ConfigurableApplicationContext app = startControlPlane(true);
				ConfigurableApplicationContext worker = TestWorkers.start(
						"http://localhost:" + app.getEnvironment().getProperty("local.server.port"),
						kafka.getBootstrapServers())) {
			ExecutionService executions = app.getBean(ExecutionService.class);
			WorkflowExecution done = await().atMost(Duration.ofSeconds(15))
				.until(() -> executions.find(executionId).orElseThrow(), execution -> execution.status().isTerminal());

			assertThat(done.status()).isEqualTo(COMPLETED);
			assertThat(done.tasks()).extracting(TaskExecution::output).containsOnly(Map.of("k", "v"));
		}
	}

	private static ConfigurableApplicationContext startControlPlane(boolean dispatcherEnabled) {
		return new SpringApplicationBuilder(FlowforgeApplication.class).run("--server.port=0",
				"--spring.datasource.url=" + postgres.getJdbcUrl(),
				"--spring.datasource.username=" + postgres.getUsername(),
				"--spring.datasource.password=" + postgres.getPassword(),
				"--spring.kafka.bootstrap-servers=" + kafka.getBootstrapServers(),
				"--flowforge.dispatcher.enabled=" + dispatcherEnabled, "--flowforge.dispatcher.interval-ms=20");
	}
}
