package com.piyush.flowforge.service;

import com.piyush.flowforge.domain.AuditEntry;
import com.piyush.flowforge.repository.AuditRepository;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.List;
import java.util.Map;

/**
 * Records who did what. Entries are written in the caller's transaction, so an action and its audit entry commit or
 * roll back together. Calls without an authenticated user (schedulers, tests) are attributed to {@code system}.
 */
@Service
public class AuditService {

	static final String SYSTEM_ACTOR = "system";

	private final AuditRepository repository;

	private final Clock clock;

	public AuditService(AuditRepository repository, Clock clock) {
		this.repository = repository;
		this.clock = clock;
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public void record(String action, String resourceType, String resourceId, Map<String, Object> metadata) {
		Authentication user = currentUser();
		String roles = user == null ? SYSTEM_ACTOR : String.join(",", roles(user));
		repository.insert(actorId(), roles, action, resourceType, resourceId, metadata, clock.instant());
	}

	/** Role names without the {@code ROLE_} prefix; other authorities (e.g. {@code FACTOR_PASSWORD}) are left out. */
	public static List<String> roles(Authentication user) {
		return user.getAuthorities()
			.stream()
			.map(GrantedAuthority::getAuthority)
			.filter(authority -> authority.startsWith("ROLE_"))
			.map(authority -> authority.substring("ROLE_".length()))
			.sorted()
			.toList();
	}

	@Transactional(readOnly = true)
	public List<AuditEntry> find(int limit, int offset) {
		return repository.find(limit, offset);
	}

	/** The authenticated user's name; also scopes idempotency keys so callers cannot replay each other's. */
	static String actorId() {
		Authentication user = currentUser();
		return user == null ? SYSTEM_ACTOR : user.getName();
	}

	private static Authentication currentUser() {
		Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
		return authentication == null || !authentication.isAuthenticated()
				|| authentication instanceof AnonymousAuthenticationToken ? null : authentication;
	}
}
