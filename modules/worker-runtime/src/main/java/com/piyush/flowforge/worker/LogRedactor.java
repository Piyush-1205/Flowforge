package com.piyush.flowforge.worker;

import org.springframework.boot.json.JsonWriter.Members;
import org.springframework.boot.json.JsonWriter.ValueProcessor;
import org.springframework.boot.logging.structured.StructuredLoggingJsonMembersCustomizer;

import java.util.regex.Pattern;

/**
 * Masks {@code key=value} and {@code key: value} secrets in every string of a JSON log line: message, MDC values and
 * stack trace. Same rule as the control plane's {@code LogRedactor}; the worker cannot depend on control-plane code.
 */
public class LogRedactor implements StructuredLoggingJsonMembersCustomizer<Object> {

	private static final Pattern SECRET = Pattern.compile("((?<![a-z0-9])[a-z0-9_-]*"
			+ "(?:password|passwd|secret|token|api[-_]?key|authorization|credential|private[-_]?key)"
			+ "[a-z0-9_-]*[\"']?\\s*[:=]\\s*[\"']?(?:(?:bearer|basic)\\s+)?)[^\\s\"',;&]+", Pattern.CASE_INSENSITIVE);

	@Override
	public void customize(Members<Object> members) {
		members.applyingValueProcessor(ValueProcessor.of(String.class, value -> SECRET.matcher(value).replaceAll("$1***")));
	}
}
