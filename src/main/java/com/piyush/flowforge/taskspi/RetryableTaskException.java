package com.piyush.flowforge.taskspi;

/**
 * Thrown by a handler to mark a failure as transient (e.g. a timeout or 5xx from a dependency). The task is retried
 * with backoff until its attempt limit; any other exception fails the task permanently.
 */
public class RetryableTaskException extends Exception {

	public RetryableTaskException(String message) {
		super(message);
	}

	public RetryableTaskException(String message, Throwable cause) {
		super(message, cause);
	}
}
