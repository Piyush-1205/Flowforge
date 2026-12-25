package com.piyush.flowforge.worker.handlers;

import com.piyush.flowforge.taskspi.RetryableTaskException;
import com.piyush.flowforge.taskspi.TaskContext;
import com.piyush.flowforge.taskspi.TaskHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Handlers that make engine behaviour visible in the console: slow tasks (leases, heartbeats, cancellation) and
 * flaky tasks (retry with backoff, exhaustion). Both read their settings from the workflow input. Only active with the
 * {@code demo} profile.
 */
@Configuration(proxyBeanMethods = false)
@Profile("demo")
class DemoTaskHandlers {

	private static final long MAX_DELAY_MS = 60_000;

	/** Sleeps for input {@code delayMs} (default 1500, max 60000); interruption (cancellation) stops it. */
	@Bean
	TaskHandler delayTaskHandler() {
		return new Handler("delay", context -> {
			long delayMs = Math.min(Math.max(number(context, "delayMs", 1500).longValue(), 0), MAX_DELAY_MS);
			Thread.sleep(delayMs);
			return Map.of("task", context.taskKey(), "sleptMs", delayMs);
		});
	}

	/** Fails with a retryable error with probability input {@code failureRate} (default 0.3). */
	@Bean
	TaskHandler chaosTaskHandler() {
		return new Handler("chaos", context -> {
			if (ThreadLocalRandom.current().nextDouble() < number(context, "failureRate", 0.3).doubleValue()) {
				throw new RetryableTaskException("simulated transient failure on attempt " + context.attempt());
			}
			return Map.of("task", context.taskKey(), "succeededOnAttempt", context.attempt());
		});
	}

	private static Number number(TaskContext context, String key, Number fallback) {
		return context.workflowInput().get(key) instanceof Number value ? value : fallback;
	}

	private record Handler(String handlerType, Body body) implements TaskHandler {

		@Override
		public Map<String, Object> execute(TaskContext context) throws Exception {
			return body.run(context);
		}
	}

	private interface Body {

		Map<String, Object> run(TaskContext context) throws Exception;
	}
}
