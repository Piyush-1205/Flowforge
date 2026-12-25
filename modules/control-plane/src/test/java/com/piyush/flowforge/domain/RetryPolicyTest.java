package com.piyush.flowforge.domain;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Random;
import java.util.random.RandomGenerator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class RetryPolicyTest {

	private final RetryPolicy policy = new RetryPolicy(Duration.ofSeconds(1), Duration.ofSeconds(30));

	@Test
	void ceilingDoublesPerAttemptAndIsCappedAtMaxDelay() {
		assertThat(policy.backoff(1, upperBound())).isEqualTo(Duration.ofSeconds(1));
		assertThat(policy.backoff(2, upperBound())).isEqualTo(Duration.ofSeconds(2));
		assertThat(policy.backoff(5, upperBound())).isEqualTo(Duration.ofSeconds(16));
		assertThat(policy.backoff(6, upperBound())).isEqualTo(Duration.ofSeconds(30));
		assertThat(policy.backoff(Integer.MAX_VALUE, upperBound())).isEqualTo(Duration.ofSeconds(30));
	}

	@Test
	void fullJitterStaysWithinTheCeiling() {
		Random seeded = new Random(42);
		for (int i = 0; i < 1000; i++) {
			assertThat(policy.backoff(3, seeded)).isBetween(Duration.ZERO, Duration.ofSeconds(4));
		}
	}

	@Test
	void rejectsInvalidDelays() {
		assertThatIllegalArgumentException().isThrownBy(() -> new RetryPolicy(Duration.ZERO, Duration.ofSeconds(1)));
		assertThatIllegalArgumentException()
			.isThrownBy(() -> new RetryPolicy(Duration.ofSeconds(2), Duration.ofSeconds(1)));
	}

	/** Always picks the largest value in range, exposing the ceiling. */
	private static RandomGenerator upperBound() {
		return new RandomGenerator() {
			@Override
			public long nextLong() {
				throw new UnsupportedOperationException();
			}

			@Override
			public long nextLong(long bound) {
				return bound - 1;
			}
		};
	}
}
