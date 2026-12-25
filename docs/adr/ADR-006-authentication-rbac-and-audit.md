# ADR-006: HTTP Basic Authentication, Role-Based Access & Append-Only Audit Log

- **Date:** 2026-12-26
- **Status:** Accepted; amended by ADR-007 (`MONITORING` role, cached bcrypt verification, JSON log masking)

## Context
Through Phase 5 every endpoint was anonymous. Any client could publish definitions, cancel executions, or call the worker endpoints and complete tasks with a valid fencing token. Phase 6 must separate operators from workers, record who did what, and keep secrets out of responses and logs, without adding infrastructure the MVP does not otherwise need.

## Decision
1. **HTTP Basic over a stateless filter chain.** Accounts are configured as `flowforge.security.users.<name>.password-hash` (bcrypt) and `.roles`, and loaded into an in-memory user store at start-up. There are no sessions and no CSRF tokens, because no cookie carries credentials. The control plane refuses to start if an account has no hash or no roles.
2. **Four roles, enforced by URL and method in one place (`SecurityConfig`):**
   - `WORKFLOW_AUTHOR`: `POST /api/v1/workflows`.
   - `OPERATOR`: submit, cancel and retry executions.
   - `ADMIN`: everything above, plus `GET /api/v1/audit-logs`.
   - `WORKER`: `/api/v1/worker/**` only. Workers cannot read or change operator resources, and user roles cannot call worker endpoints.
   - Any user role can call the other `GET /api/v1/**` endpoints. Unlisted paths are denied.
3. **Workers authenticate as a `WORKER` account** with credentials from `FLOWFORGE_WORKER_USERNAME` / `FLOWFORGE_WORKER_PASSWORD`. Fencing tokens still guard every lease transition; authentication only decides who may present one.
4. **Audit entries are written in the caller's transaction** (`Propagation.MANDATORY`), so an action and its audit row commit or roll back together. The actor is the authenticated user, or `system` for background work. Database triggers reject `UPDATE`, `DELETE` and `TRUNCATE` on `audit_logs`.
5. **Idempotency keys are scoped to the authenticated caller**, so two users cannot replay or collide with each other's submissions.
6. **Redaction at the edges.** Operator-facing responses mask values under keys matching `flowforge.security.redacted-keys`, plus `key=value` pairs in error text. Log output is masked by a Logback pattern. The worker claim response is not masked, because the handler needs its real input. Secrets are still stored unmasked in PostgreSQL.
7. **Only the `demo` profile ships well-known accounts.** In any other profile, credentials come only from the environment or external configuration.

## Alternatives Considered
- **OAuth2/OIDC resource server (JWT):** the right choice behind a corporate identity provider, but it needs an issuer to run and test against. The role matrix is independent of how users authenticate, so it can be adopted later without changing authorization.
- **Per-worker API keys in a database table:** adds a key-management API and a hot-path lookup. A shared `WORKER` account per deployment is enough while workers are trusted equally.
- **Audit via an application event listener after commit:** an audit row could then be lost when the process crashes after commit. Writing it in the same transaction cannot lose it.

## Consequences
- **Positive:** Every write is attributable and the audit trail cannot be altered through the application's database user. Workers and operators are isolated from each other.
- **Negative:** Basic credentials travel with every request, so TLS is mandatory outside a local machine. Changing an account needs a restart. bcrypt verification runs on every request (tens of milliseconds of CPU at cost 10), which matters for frequent worker heartbeats; a credential cache or token exchange is the upgrade path if this shows up in Phase 7 benchmarks.

## Operational Impact
- Terminate TLS in front of the control plane. Generate hashes with any bcrypt tool, for example `htpasswd -nbBC 12 user password`.
- The application's database user must not own `audit_logs` or be a superuser, otherwise it could drop the triggers.

## Migration Plan
- Ships in Phase 6. Clients and workers need credentials from this release on. Existing idempotency keys were recorded under the caller `anonymous` and no longer replay.
