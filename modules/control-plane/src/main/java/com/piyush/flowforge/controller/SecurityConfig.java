package com.piyush.flowforge.controller;

import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;
import org.springframework.util.unit.DataSize;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * HTTP Basic over a stateless API (no session, no cookies, so no CSRF surface). Users and workers are separate
 * accounts: the WORKER role can call only the worker protocol, and user roles cannot call it at all. Passwords are
 * stored as bcrypt hashes in configuration ({@code flowforge.security.users.<name>.password-hash}).
 */
@Configuration
@EnableConfigurationProperties(SecurityConfig.Accounts.class)
public class SecurityConfig {

	public enum Role {

		WORKFLOW_AUTHOR, OPERATOR, ADMIN, WORKER,

		/** Scrapes {@code /actuator/prometheus} and nothing else. */
		MONITORING

	}

	private static final String[] USER_ROLES = { "WORKFLOW_AUTHOR", "OPERATOR", "ADMIN" };

	private final JsonMapper jsonMapper;

	public SecurityConfig(JsonMapper jsonMapper) {
		this.jsonMapper = jsonMapper;
	}

	@ConfigurationProperties("flowforge.security")
	record Accounts(Map<String, Account> users) {

		record Account(String passwordHash, Set<Role> roles) {
		}
	}

	@Bean
	SecurityFilterChain api(HttpSecurity http, @Value("${flowforge.http.max-body-size}") DataSize maxBodySize)
			throws Exception {
		return http.csrf(AbstractHttpConfigurer::disable)
			.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
			.httpBasic(basic -> basic.authenticationEntryPoint(this::unauthorized))
			.exceptionHandling(errors -> errors.authenticationEntryPoint(this::unauthorized)
				.accessDeniedHandler((request, response, denied) -> problem(response, HttpStatus.FORBIDDEN,
						"Your role does not allow this action")))
			.authorizeHttpRequests(auth -> auth
				.requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/liveness",
						"/actuator/health/readiness")
				.permitAll()
				.requestMatchers("/error")
				.permitAll()
				.requestMatchers(HttpMethod.GET, "/actuator/prometheus")
				.hasAnyRole("MONITORING", "ADMIN")
				.requestMatchers(HttpMethod.GET, "/v3/api-docs", "/v3/api-docs/**", "/swagger-ui.html",
						"/swagger-ui/**")
				.hasAnyRole(USER_ROLES)
				.requestMatchers("/api/v1/worker/**")
				.hasRole("WORKER")
				.requestMatchers(HttpMethod.POST, "/api/v1/workflows")
				.hasAnyRole("WORKFLOW_AUTHOR", "ADMIN")
				.requestMatchers(HttpMethod.POST, "/api/v1/executions", "/api/v1/executions/*/cancel",
						"/api/v1/executions/*/retry")
				.hasAnyRole("OPERATOR", "ADMIN")
				.requestMatchers(HttpMethod.GET, "/api/v1/audit-logs")
				.hasRole("ADMIN")
				.requestMatchers(HttpMethod.GET, "/api/v1/**")
				.hasAnyRole(USER_ROLES)
				.anyRequest()
				.denyAll())
			.addFilterBefore(bodyLimit(maxBodySize.toBytes()), BasicAuthenticationFilter.class)
			.build();
	}

	@Bean
	UserDetailsService users(Accounts accounts) {
		Map<String, Accounts.Account> configured = accounts.users() == null ? Map.of() : accounts.users();
		return new InMemoryUserDetailsManager(configured.entrySet().stream().map(entry -> {
			Accounts.Account account = entry.getValue();
			if (account.passwordHash() == null || account.roles() == null || account.roles().isEmpty()) {
				throw new IllegalStateException("User '" + entry.getKey() + "' needs a password-hash and roles");
			}
			return User.withUsername(entry.getKey())
				.password(account.passwordHash())
				.roles(account.roles().stream().map(Role::name).toArray(String[]::new))
				.build();
		}).toList());
	}

	/**
	 * bcrypt, with successful checks remembered as SHA-256(hash, password) so each client pays the bcrypt cost once
	 * per process instead of on every request (ADR-007). Failed checks are never cached and always pay full bcrypt, and
	 * only a correct password can add an entry, so the set holds at most one entry per account.
	 */
	@Bean
	PasswordEncoder passwordEncoder() {
		Set<String> verified = ConcurrentHashMap.newKeySet();
		return new BCryptPasswordEncoder() {
			@Override
			protected boolean matchesNonNull(String rawPassword, String encodedPassword) {
				String key = sha256(encodedPassword + '\0' + rawPassword);
				if (verified.contains(key)) {
					return true;
				}
				boolean matches = super.matchesNonNull(rawPassword, encodedPassword);
				if (matches) {
					verified.add(key);
				}
				return matches;
			}
		};
	}

	private static String sha256(String value) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	/**
	 * Browsers show a native login dialog when a 401 carries {@code WWW-Authenticate: Basic}; the console sends
	 * {@code X-Requested-With} and handles 401 itself, so the challenge is left out for it.
	 */
	private void unauthorized(HttpServletRequest request, HttpServletResponse response, Exception ignored)
			throws IOException {
		if (!"XMLHttpRequest".equals(request.getHeader("X-Requested-With"))) {
			response.setHeader("WWW-Authenticate", "Basic realm=\"flowforge\"");
		}
		problem(response, HttpStatus.UNAUTHORIZED, "Valid credentials are required");
	}

	/**
	 * Rejects oversized bodies before they are read. Bodies without a declared length are refused, so the limit
	 * cannot be bypassed with chunked encoding.
	 */
	private Filter bodyLimit(long maxBytes) {
		return (servletRequest, servletResponse, chain) -> {
			HttpServletRequest request = (HttpServletRequest) servletRequest;
			HttpServletResponse response = (HttpServletResponse) servletResponse;
			long length = request.getContentLengthLong();
			if (length > maxBytes) {
				problem(response, HttpStatus.CONTENT_TOO_LARGE, "Request body exceeds " + maxBytes + " bytes");
			}
			else if (length < 0 && request.getHeader("Transfer-Encoding") != null) {
				problem(response, HttpStatus.LENGTH_REQUIRED, "Content-Length is required");
			}
			else {
				chain.doFilter(servletRequest, servletResponse);
			}
		};
	}

	private void problem(HttpServletResponse response, HttpStatus status, String detail) throws IOException {
		response.setStatus(status.value());
		response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
		jsonMapper.writeValue(response.getOutputStream(), ProblemDetail.forStatusAndDetail(status, detail));
	}
}
