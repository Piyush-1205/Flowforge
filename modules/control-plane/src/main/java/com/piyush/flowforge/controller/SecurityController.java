package com.piyush.flowforge.controller;

import com.piyush.flowforge.domain.AuditEntry;
import com.piyush.flowforge.service.AuditService;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1")
public class SecurityController {

	private final AuditService audit;

	public SecurityController(AuditService audit) {
		this.audit = audit;
	}

	/** The signed-in user; the console uses it to verify credentials and to show only permitted actions. */
	@GetMapping("/me")
	public Me me(Authentication user) {
		return new Me(user.getName(), AuditService.roles(user));
	}

	/** Newest first. ADMIN only (see {@link SecurityConfig}). */
	@GetMapping("/audit-logs")
	public List<AuditEntry> auditLogs(@RequestParam(defaultValue = "50") int limit,
			@RequestParam(defaultValue = "0") int offset) {
		ExecutionController.requireValidPage(limit, offset);
		return audit.find(limit, offset);
	}

	public record Me(String username, List<String> roles) {
	}
}
