package com.piyush.flowforge;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.Clock;

@SpringBootApplication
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

}
