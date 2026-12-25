package com.piyush.flowforge.domain;

import java.time.Duration;
import java.util.random.RandomGenerator;

/**
 * Exponential backoff with full jitter: the delay after the n-th failed attempt is uniformly random in
 * {@code [0, min(maxDelay, baseDelay * 2^(n-1))]}, which spreads retries of many failing tasks instead of
 * synchronizing them.
 */
public record RetryPolicy(Duration baseDelay, Duration maxDelay) {

	public RetryPolicy {
		if (baseDelay.isNegative() || baseDelay.isZero() || maxDelay.compareTo(baseDelay) < 0) {
			throw new IllegalArgumentException("require 0 < baseDelay <= maxDelay");
		}
	}

	public Duration backoff(int failedAttempts, RandomGenerator random) {
		long cap = maxDelay.toMillis();
		int exponent = Math.min(Math.max(failedAttempts, 1) - 1, 62);
		long base = baseDelay.toMillis();
		long ceiling = base > (cap >> exponent) ? cap : base << exponent;
		return Duration.ofMillis(random.nextLong(ceiling + 1));
	}
}
