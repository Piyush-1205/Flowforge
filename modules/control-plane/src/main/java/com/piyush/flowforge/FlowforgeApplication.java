package com.piyush.flowforge;

import com.piyush.flowforge.service.LifecycleEvents;
import com.piyush.flowforge.taskspi.TaskDispatch;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.Clock;

/**
 * Scans only control-plane packages: worker-runtime shares the {@code com.piyush.flowforge} root and sits on the
 * classpath of the end-to-end tests, where its beans must not join this context.
 */
@SpringBootApplication(scanBasePackages = { "com.piyush.flowforge.controller", "com.piyush.flowforge.service",
		"com.piyush.flowforge.repository", "com.piyush.flowforge.scheduler" })
@EnableScheduling
public class FlowforgeApplication {

	public static void main(String[] args) {
		SpringApplication.run(FlowforgeApplication.class, args);
	}

	/** Source of time for leases, deadlines, retries and timeouts; replaced by a controllable clock in tests. */
	@Bean
	Clock clock() {
		return Clock.systemUTC();
	}

	/** Keyed by workflow execution, so one workflow's hints stay ordered on one partition. */
	@Bean
	NewTopic dispatchTopic(@Value("${flowforge.dispatcher.partitions}") int partitions,
			@Value("${flowforge.dispatcher.replicas}") int replicas) {
		return TopicBuilder.name(TaskDispatch.TOPIC).partitions(partitions).replicas(replicas).build();
	}

	/** Lifecycle events, keyed by workflow execution like the dispatch hints. */
	@Bean
	NewTopic eventsTopic(@Value("${flowforge.dispatcher.partitions}") int partitions,
			@Value("${flowforge.dispatcher.replicas}") int replicas) {
		return TopicBuilder.name(LifecycleEvents.TOPIC).partitions(partitions).replicas(replicas).build();
	}

}
