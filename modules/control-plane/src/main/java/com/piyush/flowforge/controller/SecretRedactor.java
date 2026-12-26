package com.piyush.flowforge.controller;

import com.piyush.flowforge.domain.WorkflowExecution;
import com.piyush.flowforge.domain.WorkflowExecution.FailedTask;
import com.piyush.flowforge.domain.WorkflowExecution.TaskAttempt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Masks secrets in operator-facing responses: JSON values under a key containing a configured fragment
 * ({@code clientSecret}, {@code api_key}, ...) and {@code key=value} / {@code key: value} pairs in error text. Stored
 * data is untouched, and the worker claim API is not redacted, because handlers need the real values.
 */
@Component
class SecretRedactor {

	static final String MASK = "***";

	private final Set<String> fragments;

	private final Pattern secretInText;

	SecretRedactor(@Value("${flowforge.security.redacted-keys}") Set<String> fragments) {
		this.fragments = fragments.stream().map(SecretRedactor::normalize).collect(Collectors.toUnmodifiableSet());
		// "api_key", "api-key" and "apiKey" all match fragment "apikey": separators are optional between letters.
		String keys = this.fragments.stream()
			.map(fragment -> fragment.chars().mapToObj(c -> Pattern.quote(String.valueOf((char) c)))
				.collect(Collectors.joining("[-_]?")))
			.collect(Collectors.joining("|"));
		this.secretInText = Pattern.compile("(?i)((?<![a-z0-9])[a-z0-9_-]*(?:" + keys
				+ ")[a-z0-9_-]*[\"']?\\s*[:=]\\s*[\"']?(?:(?:bearer|basic)\\s+)?)[^\\s\"',;&]+");
	}

	WorkflowExecution execution(WorkflowExecution execution) {
		return new WorkflowExecution(execution.id(), execution.workflowName(), execution.workflowVersion(),
				execution.status(), execution.version(), map(execution.input()), execution.timeoutAt(),
				execution.createdAt(), execution.updatedAt(),
				execution.tasks()
					.stream()
					.map(task -> new WorkflowExecution.TaskExecution(task.id(), task.key(), task.handlerType(),
							task.dependsOn(), task.status(), task.attemptCount(), task.maxAttempts(),
							task.nextAttemptAt(), map(task.output())))
					.toList(),
				execution.traceId());
	}

	TaskAttempt attempt(TaskAttempt attempt) {
		return new TaskAttempt(attempt.taskKey(), attempt.attemptNumber(), attempt.status(), attempt.workerId(),
				attempt.startedAt(), attempt.finishedAt(), attempt.retryable(), text(attempt.errorMessage()));
	}

	FailedTask failedTask(FailedTask task) {
		return new FailedTask(task.executionId(), task.workflowName(), task.taskExecutionId(), task.taskKey(),
				task.handlerType(), task.status(), task.attemptCount(), text(task.lastError()), task.failedAt());
	}

	String text(String value) {
		return value == null ? null : secretInText.matcher(value).replaceAll("$1" + MASK);
	}

	private Map<String, Object> map(Map<String, Object> values) {
		if (values == null) {
			return null;
		}
		Map<String, Object> redacted = new LinkedHashMap<>();
		values.forEach((key, value) -> redacted.put(key, isSecret(key) ? MASK : value(value)));
		return redacted;
	}

	@SuppressWarnings("unchecked")
	private Object value(Object value) {
		if (value instanceof Map<?, ?> nested) {
			return map((Map<String, Object>) nested);
		}
		if (value instanceof List<?> list) {
			return list.stream().map(this::value).toList();
		}
		return value instanceof String text ? text(text) : value;
	}

	private boolean isSecret(String key) {
		String normalized = normalize(key);
		return fragments.stream().anyMatch(normalized::contains);
	}

	private static String normalize(String key) {
		return key.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
	}
}
