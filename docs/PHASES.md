# FlowForge — Phased Implementation & GitHub Commit Roadmap

Build FlowForge **one phase at a time**. Each phase is a self-contained vertical slice that compiles, passes all tests, and maps cleanly to one GitHub commit (or PR). Start a fresh planning/coding session for each phase referencing `docs/PROJECT_BLUEPRINT.md` and this file.

**Implementation style (every phase):** Use the **smallest** set of files and lines that still meets the phase deliverables and tests. Follow conventional **controller → service → repository** layering plus pure-Java `domain` where required—no extra types for appearance. Full rules: `docs/PROJECT_BLUEPRINT.md` §15 and `.cursor/rules/flowforge.mdc`.

---

## Phase 0 — Blueprint, ADRs, Rules & Roadmap (Docs Only)

- **Goal:** Lock down architectural decisions, fill in the complete specification, and configure workspace rules before writing application code.
- **Deliverables:**
  - `docs/PROJECT_BLUEPRINT.md`
  - `docs/PHASES.md`
  - `docs/adr/ADR-001` through `ADR-004`
  - `.cursor/rules/flowforge.mdc`
- **Verification:** Review documents; confirm no unintended changes to `pom.xml` or `src/`.
- **Suggested GitHub Commit:** `docs: add FlowForge blueprint, ADRs, and phased roadmap`

---

## Phase 1 — Definition Registry & Database Foundation

- **Goal:** Stand up PostgreSQL + Flyway, pure-Java DAG validation, immutable workflow definitions, and the first REST endpoints.
- **Deliverables:**
  - Update `pom.xml` with Spring Web, Spring Validation, Spring Data JDBC (or JPA with `ddl-auto=validate`), PostgreSQL driver, Flyway, Testcontainers PostgreSQL, and ArchUnit.
  - `V1__create_workflow_definitions.sql` Flyway migration (`UNIQUE(name, version)`).
  - Pure-Java `domain` package: `WorkflowDefinition`, `TaskDefinition`, `DagValidator` (unique task keys, valid dependency references, Kahn's algorithm cycle detection, handler allowlist check).
  - `api` endpoints: `POST /api/v1/workflows`, `GET /api/v1/workflows/{name}/versions/{version}`, consistent RFC 7807 `ProblemDetail` error responses.
  - ArchUnit test asserting `domain` has zero Spring/SQL imports.
- **Tests & Verification:**
  - Unit tests for linear, diamond, multi-root, self-loop, 2-node cycle, 3-node cycle, missing dependency, and unknown handler definitions.
  - Testcontainers integration tests for persisting, versioning, duplicate version rejection (`409`), and fetching definitions.
  - Command: `./mvnw test`
- **Suggested GitHub Commit:** `feat(registry): add PostgreSQL/Flyway setup, DAG validator, and definition API`

---

## Phase 2 — Execution Engine, State Machine & In-Process Runner (Milestone 1)

- **Goal:** Run a real multi-task DAG end-to-end inside the Control Plane with durable PostgreSQL state, guarded transitions, fan-out/fan-in concurrency safety, and restart recovery.
- **Deliverables:**
  - `V2__create_executions_and_attempts.sql`: `workflow_executions`, `task_executions`, `task_attempts`, fencing-token sequence, idempotency unique constraint `(caller_id, workflow_name, idempotency_key)` + `input_hash`, scheduler indexes.
  - Centralized `TaskStatus` & `WorkflowStatus` enums enforcing every legal transition.
  - `taskspi` package (`TaskHandler`, `TaskContext`) + an `echo` sample handler. Any handler exception fails the task permanently; `TaskFailure`-style retry classification arrives with retries in Phase 3.
  - `ExecutionService`: idempotent `POST /api/v1/executions` (`200` replay on matching hash, `409` on payload conflict), `GET /api/v1/executions/{id}`, `GET /api/v1/executions/{id}/attempts`.
  - Fan-in scheduler using `SELECT ... FROM workflow_executions WHERE id = :id FOR UPDATE` on terminal task completion to unlock downstream tasks and evaluate workflow completion.
  - In-process bounded `ExecutorService` runner polling PostgreSQL (`FOR UPDATE SKIP LOCKED`). Timestamps come from PostgreSQL `now()`; the injected `java.time.Clock` arrives in Phase 3 with the first time-based decisions (leases, backoff, timeouts).
  - Known limitation (closed by Phase 3): a task that was `DISPATCHED`/`RUNNING` when the process died stays there until lease expiry and the recovery sweeper exist.
- **Tests & Verification:**
  - Exhaustive unit tests for valid and illegal state transitions.
  - Testcontainers integration tests proving: (1) `A -> [B, C] -> D` runs `B` and `C` concurrently and runs `D` only after both succeed, (2) `D` receives outputs of `B` and `C`, (3) idempotency replay vs. conflict (`409`), (4) restarting the Spring context resumes unfinished workflows from PostgreSQL.
  - Command: `./mvnw test`
- **Suggested GitHub Commit:** `feat(engine): add execution state machine, fan-in scheduler, and in-process runner`

---

## Phase 3 — Leases, Fencing Tokens, Retries, Timeouts & Cancellation

- **Goal:** Make task execution resilient to worker crashes, stale completions, transient failures, timeouts, and operator cancellation—all verified deterministically with an injected `Clock`.
- **Deliverables:**
  - Worker coordination endpoints: `POST /api/v1/worker/tasks/{id}/claim`, `/heartbeat`, `/complete`, `/fail`.
  - Monotonic `fencing_token` issuance on every claim; strict rejection (`409 STALE_FENCING_TOKEN`) when a stale/zombie worker submits heartbeat/complete/fail.
  - `RetryPolicy` (transient vs. permanent classification, exponential backoff with full jitter, `max_attempts`) and `TimeoutPolicy` (task & workflow deadlines).
  - Control-plane recovery sweeper: recovers unclaimed `DISPATCHED` timeouts, expired `RUNNING` leases, due `RETRY_WAIT` tasks, and timed-out workflows/tasks.
  - Cooperative cancellation (`POST /api/v1/executions/{id}/cancel` with optimistic version check; heartbeat returns `cancelRequested = true`; remaining `PENDING` tasks transition to `SKIPPED`).
  - Operator endpoints: `GET /api/v1/tasks/failed` (DLQ view) and `POST /api/v1/executions/{id}/retry` (workflow-level resume of a `FAILED` execution; see blueprint §5.3).
  - Failure classification: a handler throws `RetryableTaskException` for transient failures; any other exception is permanent. Defaults (`max_attempts=3`, task timeout 5 min, lease 30 s, backoff 1 s–1 min) are configurable and overridable per task/workflow in the definition (`maxAttempts`, `timeoutSeconds`).
  - Known limitation: a lost lease re-queues the task immediately (no backoff), and the in-process runner can only stop handlers that honour thread interruption.
- **Tests & Verification:**
  - Deterministic `Clock` unit & integration tests (zero `Thread.sleep`) proving: lease expiry recovery, zombie worker rejection (`409`), retry backoff & exhaustion into DLQ, non-retryable fast failure, task/workflow timeouts, and cooperative cancellation.
  - Command: `./mvnw test`
- **Suggested GitHub Commit:** `feat(reliability): add leases, fencing tokens, retries, timeouts, and cancellation`

### Phase 3.5 — Operator Console (ADR-005)

- **Goal:** Make the Phase 1–3 behaviour visible: live DAG state, attempt timeline, dead letters, and cancel/retry through the public API.
- **Deliverables:** `frontend/` (React + Vite), bounded list/stats endpoints (`GET /api/v1/workflows`, `/workflows/handler-types`, `/executions`, `/executions/stats`), `demo` profile with `delay` and `chaos` handlers, `compose.yaml` for local PostgreSQL.
- **Run:** see `frontend/README.md` (from Phase 4 the demo also needs a worker process).
- **Verification:** `./mvnw test`, `npm run build`, `npm run lint`.
- **Suggested GitHub Commit:** `feat(ui): add operator console with live DAG, attempt timeline and operator actions`

---

## Phase 4 — Multi-Module Split, Transactional Outbox & Distributed Worker Runtime

- **Goal:** Separate the standalone worker process and wire Kafka dispatch via the transactional outbox pattern.
- **Deliverables:**
  - Refactor Maven build into 3 clean modules: `modules/task-spi`, `modules/control-plane`, `modules/worker-runtime` (with root aggregator `pom.xml`).
  - `V4__create_outbox_events.sql` (V3 is Phase 3's lease migration) with partial index `WHERE published_at IS NULL`, plus `task_executions.dispatch_generation`.
  - Transactional outbox insertion when tasks become `DISPATCHED` + batched outbox publisher (`FOR UPDATE SKIP LOCKED`) emitting versioned dispatch hints to `flowforge.tasks.dispatch`. A claim must present the hint's `dispatchGeneration`. The `flowforge.events` lifecycle topic is deferred to Phase 7, since nothing consumes it yet.
  - Standalone `worker-runtime` Spring Boot app: consumes Kafka dispatch hints, claims lease via Control Plane HTTP API, runs `TaskHandler` in bounded pool, heartbeats at `leaseDuration / 3`, reports outcome with `fencing_token`. Zero direct PostgreSQL dependency in `worker-runtime`. The in-process runner is removed: workers are the only execution path.
  - Root `compose.yaml` running PostgreSQL 16 + Kafka (KRaft).
- **Run:** `docker compose up -d` and `./mvnw package -DskipTests`, then `java -jar modules/control-plane/target/control-plane-0.0.1-SNAPSHOT.jar --spring.profiles.active=demo` and, in a second terminal, `java -jar modules/worker-runtime/target/worker-runtime-0.0.1-SNAPSHOT-exec.jar --spring.profiles.active=demo`.
- **Tests & Verification:**
  - End-to-end Testcontainers tests (PostgreSQL + Kafka) running Control Plane and Worker Runtime together (worker started in-JVM, communicating only over HTTP and Kafka) across fan-out/fan-in, retry, cancellation and control-plane restart.
  - Maven Enforcer (`bannedDependencies`) + ArchUnit proving `worker-runtime` does not depend on `control-plane`, JDBC or PostgreSQL drivers.
  - Command: `./mvnw verify`
- **Suggested GitHub Commit:** `feat(distributed): split worker runtime and add transactional outbox with Kafka dispatch`

---

## Phase 5 — Failure-Injection & Chaos Verification Suite

- **Goal:** Produce reproducible, automated proof that FlowForge preserves every reliability invariant under real failures.
- **Deliverables:**
  - Dedicated Testcontainers chaos test suite (`ChaosTests` in `control-plane`, JUnit tag `chaos`, enabled by the `chaos` Maven profile) covering 5 mandatory scenarios:
    1. **Duplicate Kafka delivery:** Deliver the same `TASK_DISPATCHED` event multiple times -> exactly one claim succeeds; zero duplicate transitions.
    2. **Worker crash mid-task:** Kill/freeze worker after claim -> sweeper recovers task after lease expiry -> second worker completes workflow.
    3. **Zombie worker (network partition):** Worker 1 stalls past lease expiry, Worker 2 claims (`fencing_token = 2`) and completes -> Worker 1 wakes up and posts completion (`fencing_token = 1`) -> rejected with `409`; final output remains Worker 2's.
    4. **Outbox crash recovery:** Crash publisher after Kafka send but before `published_at` commit -> restart replays row -> duplicate Kafka message handled idempotently.
    5. **Control plane restart:** Restart control plane mid-workflow -> sweeper and outbox resume without losing tasks.
  - `docs/FAILURE_INJECTION_REPORT.md` summarizing each scenario, expected invariant, and observed test evidence.
- **Tests & Verification:**
  - Command: `./mvnw verify -Pchaos` (the default `./mvnw verify` skips the `chaos` tag).
  - Worker shutdown grace is configurable (`flowforge.worker.shutdown-grace`, default 30s) so a test can kill a worker without draining it.
- **Suggested GitHub Commit:** `test(chaos): add failure-injection suite and reliability verification report`

---

## Phase 6 — Security, Auditability & Operational Controls

- **Goal:** Harden trust boundaries, add immutable audit trails, and ensure clean shutdown behavior.
- **Deliverables:**
  - Separate authentication for API users/operators vs. scoped worker tokens (roles: `WORKFLOW_AUTHOR`, `OPERATOR`, `ADMIN`, `WORKER`).
  - Input/output payload size enforcement (64 KB inline), pagination cap (max 100), and HTTP/DB request timeouts.
  - Log and API response redaction filter for credentials, tokens, and secret keys.
  - `V5__create_audit_logs.sql` + immutable audit recording for publish, execute, cancel, manual retry, and admin actions.
  - Graceful shutdown for both Control Plane and Worker Runtime (stop polling, drain/release active leases within bounded window) + Spring Actuator `/actuator/health/liveness` and `/readiness`.
- **Delivered (ADR-006):**
  - HTTP Basic with bcrypt hashes from configuration (`flowforge.security.users.<name>.password-hash` / `.roles`). The worker authenticates as a `WORKER` account (`FLOWFORGE_WORKER_USERNAME` / `FLOWFORGE_WORKER_PASSWORD`). Only the `demo` profile ships well-known dev accounts (`<name>` / `flowforge-<name>` for `admin`, `operator`, `author`, `worker`).
  - Role matrix: `WORKFLOW_AUTHOR` publishes, `OPERATOR` submits/cancels/retries, `ADMIN` does everything and reads `GET /api/v1/audit-logs`, `WORKER` reaches only `/api/v1/worker/**`, every user role can read. `GET /api/v1/me` returns the caller's roles. Idempotency keys are now scoped to the authenticated caller.
  - 64 KB input/output caps (from Phases 2–3) plus a 1 MB request-body limit (`413`, `411` for bodies without `Content-Length`); Tomcat, Hikari and JDBC query timeouts.
  - Responses mask values under secret-like keys (`flowforge.security.redacted-keys`) and `key=value` pairs in error text; the worker claim response is not masked, since the handler needs its real input. Log lines are masked by a Logback pattern in both apps.
  - `V5__create_audit_logs.sql`: triggers reject `UPDATE`, `DELETE` and `TRUNCATE`. Entries are written in the same transaction as the action (`WORKFLOW_PUBLISHED`, `EXECUTION_STARTED`, `EXECUTION_CANCEL_REQUESTED`, `EXECUTION_RETRIED`).
  - Worker shutdown stops consuming, drains for `flowforge.worker.shutdown-grace`, then interrupts remaining tasks and reports them as retryable `"worker shutting down"` failures. The control plane uses Spring's graceful shutdown (20 s per phase). Actuator exposes only `health`, with liveness/readiness probes on the control plane; the worker has no web server, so it has no probes.
  - The console has a sign-in page, shows the user and roles, hides actions the user's roles do not allow, and adds an audit-log page for admins.
- **Tests & Verification:**
  - Security integration tests verifying role enforcement (`401`/`403`), worker unable to call operator endpoints, user unable to call worker endpoints, secret redaction in logs/responses, and audit log persistence.
  - Command: `./mvnw verify` (`./mvnw verify -Pchaos` adds the shutdown-release scenario).
- **Suggested GitHub Commit:** `feat(security): add auth/RBAC, secret redaction, audit logs, and graceful shutdown`

---

## Phase 7 — Observability, OpenAPI & Reproducible Benchmarks

- **Goal:** Instrument the full request-to-worker lifecycle and publish measured, reproducible performance numbers.
- **Deliverables:**
  - Micrometer/Prometheus low-cardinality metrics (execution counts, queue wait & execution duration histograms, retries, lease expirations, stale fencing rejections, outbox lag).
  - Structured JSON logs (Logback) with MDC `correlationId`, `workflowExecutionId`, `taskExecutionId`, `attemptNumber`.
  - OpenTelemetry trace propagation across REST -> Outbox -> Kafka headers -> Worker -> Control Plane callback.
  - `flowforge.events` lifecycle topic (workflow and task status changes, blueprint §7.2 envelope) written through the existing outbox (deferred from Phase 4).
  - OpenAPI 3 documentation (`springdoc-openapi`) + Prometheus/Grafana configs under `infra/`.
  - `tests/performance/` k6 benchmark scripts + `docs/BENCHMARK_REPORT.md` documenting environment specs and measured throughput + p50/p95/p99 latencies (never fabricated numbers).
- **Delivered (ADR-007):**
  - `flowforge_*` metrics: workflow/task outcome counters, queue-wait and attempt-duration histograms (computed by PostgreSQL from row timestamps), retry/lease-expiration/stale-fencing counters, and outbox backlog gauges. They are recorded after commit, labelled only by workflow, handler, outcome and operation, and scraped from `/actuator/prometheus` by the new `MONITORING` role.
  - ECS JSON logs in both apps with `traceId`, `spanId`, `workflowExecutionId`, `taskExecutionId` and `attemptNumber`. A JSON customizer masks secret-like values, replacing the Phase 6 Logback pattern.
  - One trace per execution: `V6__add_trace_context.sql` stores the submit request's `traceparent` on the execution and each outbox row. It travels as a Kafka header and is continued by the worker's listener, task thread and callbacks. OTLP span export is opt-in (`FLOWFORGE_OTLP_TRACING=true`).
  - `flowforge.events` lifecycle events (7 workflow and 7 task types, blueprint §7.2) are written to the outbox in the transition's transaction.
  - springdoc OpenAPI at `/v3/api-docs` and `/swagger-ui.html` (any user role). `docker compose --profile observability` adds Prometheus, Grafana (provisioned "FlowForge" dashboard) and Jaeger, configured under `infra/`.
  - The k6 benchmark found two bottlenecks, both fixed: cached bcrypt verification (about 80 ms to 5 ms per request) and outbox draining per dispatcher tick. Measured ceiling: about 80 workflows/s on one laptop, limited by database connections.
- **Tests & Verification:**
  - Verify `/actuator/prometheus` metric exposure (no high-cardinality labels) and run k6 baseline against Docker Compose stack.
  - `ObservabilityTests`: one execution's traceparent, exact event sequence, Kafka headers and JSON log fields (with a masked secret) all agree; Prometheus access control and series; OpenAPI access.
  - Command: `./mvnw verify` + `k6 run tests/performance/workflow-load.js`
- **Suggested GitHub Commit:** `feat(observability): add metrics, tracing, OpenAPI docs, and k6 benchmarks`
