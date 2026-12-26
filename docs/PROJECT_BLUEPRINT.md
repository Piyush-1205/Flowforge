# FLOWFORGE — Distributed Workflow Orchestration Engine

**Project Blueprint, Architecture & Engineering Requirements**
A living technical specification for phased implementation.
**Version 1.1 | December 2026**

---

## Document Purpose and How to Use It

This document is the authoritative source of truth for building FlowForge. It defines the product goal, boundaries, resolved architectural decisions, domain invariants, API/event contracts, quality bar, and phased roadmap.

- **Work in vertical slices:** Do not generate the entire application in one pass. Implement one phase at a time (see `docs/PHASES.md`).
- **Document material changes:** Any change affecting reliability guarantees, delivery semantics, or core boundaries requires an Architecture Decision Record (ADR) in `docs/adr/`.
- **Prefer understandable, testable engineering** over premature microservices or speculative abstraction.
- **Evidence over claims:** Never claim production readiness based only on compiling code. Require tests, failure-injection evidence, operational controls, and reproducible benchmarks.
- **Minimal, professional code shape:** Ship the smallest number of files and lines that still meet reliability and test requirements. Use familiar Spring Boot layering (`controller` → `service` → `repository`) and standard conventions—not scattered one-class-per-trivial-concern layouts or speculative abstractions. See [§15 Engineering Craft & Code Shape Standards](#15-engineering-craft--code-shape-standards).

---

## 1. Executive Summary

FlowForge is a durable workflow orchestration platform. It allows developers and systems to define a workflow as a directed acyclic graph (DAG) of tasks, submit workflow executions, and have eligible tasks scheduled and executed by independent workers. The platform persists execution state, coordinates workers, handles transient failures, and provides visibility into workflow progress.

The central engineering challenge is not running tasks asynchronously—it is maintaining exact state integrity when messages are duplicated, workers crash or stall mid-task, networks partition, services restart, or parallel branches complete concurrently.

FlowForge starts as a **modular monolith control plane** with **strictly separated, independently deployable worker processes** introduced once the core domain and state machine are verified.

---

## 2. Product Vision and Users

### 2.1 Target Users
- **Application developers** who define and trigger multi-step business workflows.
- **Platform/operations engineers** who inspect, retry, cancel, and troubleshoot executions.
- **System integrators** who need a stable REST API and `TaskHandler` extension SPI.

### 2.2 Core User Journeys
1. Register or publish an immutable versioned workflow definition with tasks and dependency edges.
2. Validate the definition (unique task IDs, valid dependency references, DAG acyclicity via Kahn's algorithm, registered handler types).
3. Submit a workflow execution with an input payload and idempotency key.
4. Control plane persists the execution and schedules tasks whose dependencies are satisfied.
5. Workers claim leases, heartbeat while running, execute registered handlers, and report outcomes with fencing tokens.
6. Control plane persists outcomes atomically, unlocks downstream tasks, retries transient failures with exponential backoff + jitter, or routes exhausted failures to a visible terminal/DLQ state.
7. Operators inspect execution history and retry, cancel, or terminate workflows according to policy.

### 2.3 Non-Goals for v1
- General-purpose serverless/untrusted code execution (workers execute registered handlers only).
- Visual drag-and-drop workflow designer.
- Claiming "exactly-once execution" (FlowForge provides **at-least-once dispatch + guarded state transitions + idempotency support**).
- Multi-region active-active replication, tenant billing, or enterprise SSO.

---

## 3. Functional Scope

| Area | MVP Capability | Deferred / Future |
| :--- | :--- | :--- |
| **Workflow Definitions** | Immutable versioned DAG definitions, cycle/reference validation, handler allowlist | Dynamic runtime DAG mutation, sub-workflows |
| **Execution Management** | Idempotent execution creation (`200` replay / `409` payload mismatch), status & task history queries, fail-fast policy | Configurable compensation/saga rollbacks |
| **Scheduling & Dispatch** | Dependency resolution, parallel fan-out/fan-in, transactional outbox to Kafka, reconciliation sweeper | Cron/recurring schedules, priority queues |
| **Worker Coordination** | Lease claiming via Control Plane HTTP API, heartbeat renewal, monotonic fencing tokens, bounded concurrency | Push-over-gRPC bidirectional streaming, capability auto-discovery |
| **Failure Handling** | Transient vs. permanent error classification, exponential backoff with jitter, max attempts, terminal/DLQ inspection, manual retry | Automated poison-pill quarantine heuristics |
| **Lifecycle Controls** | Cooperative cancellation, task & workflow execution timeouts, graceful shutdown | Pause/resume workflow mid-flight |
| **Security & Audit** | Separate user & scoped worker auth, RBAC roles, secret redaction, immutable audit log | OIDC/SSO federation, customer-managed KMS |
| **Observability** | Structured JSON logs, Prometheus low-cardinality metrics, OpenTelemetry trace propagation, k6 benchmarks, read-mostly operator console over the public API (`frontend/`, see `docs/adr/ADR-005-operator-console.md`) | Full admin UI (user management, definition editing beyond publish) |

---

## 4. Architecture

### 4.1 High-Level Topology

```text
                    +----------------------------------+
 Client / CLI ----> |  Control Plane (Modular Monolith)|
                    |----------------------------------|
                    |  API / Query / Admin             |
                    |  Definition Registry             |
                    |  Execution Manager               |
                    |  Guarded State Machine           |
                    |  DAG Scheduler & Sweeper         |
                    |  Transactional Outbox Publisher  |
                    +--------+----------------+--------+
                             |                |
                (Sole DB Owner)     (Thin Dispatch Hints)
                             v                v
                     +---------------+   +---------+
                     |  PostgreSQL   |   |  Kafka  |
                     | (Truth Store) |   | (Bus)   |
                     +---------------+   +----+----+
                                              |
                            +-----------------+-----------------+
                            |                 |                 |
                        Worker 1          Worker 2          Worker N
                       (handlers)        (handlers)        (handlers)
                            |                 |                 |
                            +--- Claim / Heartbeat / Outcome ---+
                               (Authenticated HTTP + Fencing Token)
                                              |
                                              v
                                        Control Plane
```

### 4.2 Logical Modules & Package Boundaries

During Phases 1–3, FlowForge stays a **single Maven module** (`com.piyush.flowforge.*`) with package boundaries enforced by ArchUnit. In Phase 4, it splits cleanly into **3 Maven modules**: `task-spi`, `control-plane`, and `worker-runtime`.

| Package / Module | Responsibility | Allowed Dependencies |
| :--- | :--- | :--- |
| `domain` | Entities, immutable value objects, DAG validator, explicit state machine, retry/timeout policies | Pure Java only (no Spring/JDBC/Kafka) |
| `taskspi` (later `task-spi`) | `TaskHandler`, `TaskContext`, `TaskResult`, `TaskFailure` contracts | Pure Java + Jackson/JSON types |
| `application` | Use-case orchestration (`DefinitionService`, `ExecutionService`, `LeaseService`), transaction boundaries | `domain`, `taskspi`, `persistence` ports |
| `persistence` | PostgreSQL repositories (JDBC/JPA), Flyway migrations, row locking, outbox storage | `domain`, Spring Data/JDBC |
| `scheduler` | DAG dependency advancement, recovery sweeper, outbox publisher | `application`, `domain`, `persistence` |
| `api` | REST controllers, DTO validation, OpenAPI annotations, error mapping, auth filters | `application`, `domain` |
| `worker-runtime` (Phase 4) | Kafka dispatch consumer, bounded worker pool, lease heartbeater, Control Plane HTTP client | `task-spi` only (never PostgreSQL) |

> **Package names in code:** the layers above are implemented as `com.piyush.flowforge.controller` (`api`), `.service` (`application`) and `.repository` (`persistence`). Elsewhere in the docs, `api`/`application`/`persistence` refer to these same layers.

### 4.3 Resolved Architectural Decisions

1. **PostgreSQL is the sole source of truth; no Redis in MVP.** PostgreSQL manages state, leases, idempotency keys, and outbox rows with transactional consistency. See `docs/adr/ADR-002-postgres-source-of-truth-and-fanin-locking.md`.
2. **Only the Control Plane connects to PostgreSQL.** Workers never access the database directly; they claim leases, renew heartbeats, and submit completions through Control Plane HTTP endpoints. See `docs/adr/ADR-001-modular-monolith-and-worker-boundary.md`.
3. **Kafka carries thin dispatch hints backed by a Control Plane sweeper.** Outbox rows emit `{taskExecutionId, workflowExecutionId, handlerType, dispatchGeneration}`. A reconciliation sweeper scans PostgreSQL for unclaimed dispatches, expired leases, and due retries so Kafka outages or message loss never strand workflows. See `docs/adr/ADR-003-outbox-kafka-dispatch-and-sweeper.md`.
4. **Injected `java.time.Clock` everywhere.** All expiry, timeout, and backoff calculations use an injected `Clock` for deterministic, sleep-free tests.

---

## 5. Core Domain Model and Lifecycle

### 5.1 Main Entities & Authoritative Schema

| Entity / Table | Purpose | Key Columns & Constraints |
| :--- | :--- | :--- |
| `workflow_definitions` | Immutable versioned DAG specs | `id (UUID PK)`, `name`, `version`, `definition_json (JSONB)`, `created_at`; `UNIQUE(name, version)` |
| `workflow_executions` | Top-level workflow run state | `id (UUID PK)`, `definition_id (FK)`, `status`, `caller_id`, `idempotency_key`, `input_hash`, `input_json (JSONB)`, `timeout_at`, `version (optimistic lock)`, `created_at`, `updated_at`; `UNIQUE(caller_id, workflow_name, idempotency_key)` |
| `task_executions` | Logical task instance within a workflow run | `id (UUID PK)`, `workflow_execution_id (FK)`, `task_key`, `handler_type`, `dependencies (JSONB)`, `status`, `attempt_count`, `max_attempts`, `next_attempt_at`, `active_fencing_token`, `output_json (JSONB)`, `timeout_at`, `version`; `UNIQUE(workflow_execution_id, task_key)` |
| `task_attempts` | Append-only history of every task execution attempt | `id (UUID PK)`, `task_execution_id (FK)`, `attempt_number`, `fencing_token (BIGINT)`, `worker_id`, `status`, `lease_expires_at`, `started_at`, `finished_at`, `error_code`, `error_message`, `retryable`; `UNIQUE(task_execution_id, attempt_number)` |
| `outbox_events` | Transactional dispatch & domain event buffer | `id (UUID PK)`, `aggregate_id`, `topic`, `partition_key`, `event_type`, `schema_version`, `payload_json (JSONB)`, `published_at`, `created_at` |
| `audit_logs` | Immutable record of operator/API actions | `id (UUID PK)`, `actor_id`, `actor_role`, `action`, `resource_type`, `resource_id`, `metadata_json (JSONB)`, `occurred_at` |

### 5.2 Task State Machine

Legal transitions are enforced centrally in the `TaskStatus` enum (`domain`); every conditional SQL status update checks it first (never ad-hoc string updates):

```text
PENDING
  ├─> READY               (all dependencies SUCCEEDED)
  └─> SKIPPED             (upstream dependency FAILED/TIMED_OUT/CANCELLED under fail-fast)

READY
  ├─> DISPATCHED          (dispatch_generation incremented and outbox hint row written in the same transaction)
  ├─> SKIPPED             (another task FAILED under fail-fast before this one was dispatched)
  └─> CANCELLED           (workflow cancelled before dispatch)

DISPATCHED
  ├─> RUNNING             (worker claims lease; new task_attempt + fencing_token issued)
  ├─> READY               (dispatch timeout elapsed without claim — safe to re-dispatch)
  └─> CANCELLED           (workflow cancelled before claim)

RUNNING
  ├─> SUCCEEDED           (valid fencing_token; output persisted; unlocks dependents)
  ├─> RETRY_WAIT          (transient failure & attempt_count < max_attempts)
  ├─> FAILED              (permanent failure OR retries exhausted -> visible DLQ state)
  ├─> TIMED_OUT           (task execution deadline exceeded)
  ├─> CANCEL_REQUESTED    (cancellation requested while running)
  └─> READY               (lease expired without heartbeat — recovery sweeper re-queues if attempts remain)

RETRY_WAIT
  ├─> READY               (clock >= next_attempt_at)
  └─> CANCELLED           (workflow cancelled while waiting for retry)

CANCEL_REQUESTED
  ├─> CANCELLED           (worker confirms cancel OR lease expires)
  └─> SUCCEEDED           (worker already finished with valid fencing_token before observing cancel)
```

Terminal task states: `SUCCEEDED`, `FAILED`, `TIMED_OUT`, `CANCELLED`, `SKIPPED`. The only exit from a terminal state is an explicit operator resume (`TaskStatus.resumeTarget()`: `FAILED`/`TIMED_OUT -> READY`, `SKIPPED -> PENDING`), never automatic processing.

### 5.3 Workflow State Machine

States: `RUNNING -> COMPLETED | FAILED | TIMED_OUT | CANCELLING -> CANCELLED`, enforced by the `WorkflowStatus` enum. There is no `CREATED` state: the execution row, its task rows and the root tasks' `READY` status commit in one transaction, so an execution is never observable before it is runnable.

- **MVP Failure Policy (Fail-Fast):** When any task enters terminal `FAILED` or `TIMED_OUT`, all not-yet-started (`PENDING`/`READY`) tasks transition to `SKIPPED`, already-`DISPATCHED`/`RUNNING`/`RETRY_WAIT` tasks are allowed to finish, and once all tasks are terminal the workflow transitions to `FAILED`.
- **Cancellation and workflow timeout:** `PENDING` tasks become `SKIPPED`; `READY`/`DISPATCHED`/`RETRY_WAIT` become `CANCELLED`; `RUNNING` becomes `CANCEL_REQUESTED` and ends `CANCELLED` (or `SUCCEEDED`) when the worker reports back or its lease or deadline expires. A cancelled workflow ends `CANCELLED` once every task is terminal.
- **Operator resume:** `POST /executions/{id}/retry` reopens a `FAILED` workflow: `FAILED`/`TIMED_OUT` tasks return to `READY` with one extra attempt, `SKIPPED` tasks return to `PENDING`, and the workflow timeout restarts. Retry is workflow-level because a single task cannot be re-run inside a terminal workflow without also reopening the workflow and its skipped dependents.

### 5.4 DAG & Data Passing Rules

- Definitions are validated at publish time: non-empty task list, unique `taskKey`, every dependency references an existing `taskKey`, zero cycles (Kahn's topological sort), and every `handlerType` exists in the registered allowlist.
- Task inputs and outputs are stored inline in JSONB with a strict **64 KB** per-task cap in MVP (object-storage pointers are a planned extension point).
- When a task runs, its `TaskContext` receives the workflow input plus a map of `{dependencyTaskKey -> outputJson}` for all direct dependencies.

---

## 6. Reliability & Distributed-Systems Guarantees

### 6.1 Delivery Semantics
- **At-least-once dispatch** via transactional outbox + Kafka + reconciliation sweeper.
- **No exactly-once claim.** Handlers must treat side effects as potentially retried and pass `taskExecutionId` (or business correlation key) as an idempotency key to downstream external systems. Residual non-idempotent side-effect risks are documented explicitly.

### 6.2 Transactional Outbox & Sweeper
- Marking a task `DISPATCHED` and inserting into `outbox_events` occur inside the same PostgreSQL transaction.
- The outbox publisher polls unsent rows in bounded batches (`FOR UPDATE SKIP LOCKED`), publishes to Kafka, and sets `published_at`.
- Crash between Kafka publish and DB update produces a duplicate Kafka message—harmless because lease claiming is guarded by atomic conditional SQL updates.

### 6.3 Task Claiming, Leases & Fencing Tokens
- Claiming a task atomically verifies `status = 'DISPATCHED'` (or `'READY'` in pull fallback), increments `attempt_count`, inserts a `task_attempts` row with a monotonically increasing `fencing_token` (PostgreSQL sequence), sets `active_fencing_token`, and sets `lease_expires_at = now + leaseDuration`.
- Workers heartbeat at `leaseDuration / 3` to renew `lease_expires_at`. Heartbeat responses return `CANCEL_REQUESTED` when cancellation is pending.
- **Zombie worker protection:** Any `complete`, `fail`, or `heartbeat` call whose `fencing_token` does not match `task_executions.active_fencing_token` is rejected with `409 Conflict` (`STALE_FENCING_TOKEN`) and never mutates state.

### 6.4 Fan-In Concurrency Safety
- Whenever a task transitions to a terminal state, the transaction locks the parent `workflow_executions` row via `SELECT ... FROM workflow_executions WHERE id = :id FOR UPDATE` before evaluating downstream dependencies or computing workflow completion. This prevents concurrent parallel completions from double-scheduling a join task or missing workflow completion under `READ COMMITTED`.

### 6.5 Retry Policy
- Only errors classified as `RETRYABLE` (transient network/5xx/timeout) enter `RETRY_WAIT`; `NON_RETRYABLE` (validation/business errors) transition directly to `FAILED`.
- Backoff formula: `min(maxDelay, baseDelay * 2^(attempt - 1))` with full jitter (`random(0, delay)`).
- Exhausted tasks remain queryable via the failed/DLQ operator endpoint with full `task_attempts` history.

---

## 7. API and Event Contracts

### 7.1 Control Plane REST API

| Endpoint | Method | Purpose | Key Guarantees |
| :--- | :--- | :--- | :--- |
| `/api/v1/workflows` | `POST` | Register new workflow definition version | Validates DAG & handler allowlist; immutable version |
| `/api/v1/workflows/{name}/versions/{version}` | `GET` | Fetch definition | Immutable cacheable response |
| `/api/v1/executions` | `POST` | Submit workflow execution | Requires `Idempotency-Key` header (`200` replay / `409` payload conflict) |
| `/api/v1/executions/{id}` | `GET` | Get execution status & task states | Includes task statuses, outputs, and workflow status; `traceId` links to the submit request's trace |
| `/api/v1/executions/insights` | `GET` | Finished-execution outcomes and p50/p95 duration over `window=1h\|24h\|7d`, optional `workflowName` | Read-only; fixed 12/24/28 time buckets; per-workflow rows capped at 50 |
| `/api/v1/executions/{id}/attempts` | `GET` | Get full task attempt diagnostic history | Paginated; redacted sensitive fields |
| `/api/v1/executions/{id}/cancel` | `POST` | Request workflow cancellation | Optional `If-Match` with the execution `version` (the `GET` ETag), `412` on mismatch; idempotent |
| `/api/v1/executions/{id}/retry` | `POST` | Operator resume of a `FAILED` workflow | Re-runs failed/timed-out tasks with one extra attempt and their skipped dependents; `409` unless `FAILED` |
| `/api/v1/tasks/failed` | `GET` | List exhausted / DLQ tasks for inspection | Paginated (`limit` ≤ 100, `offset`) & filterable by `workflowName` |
| `/api/v1/me` | `GET` | Current user and roles | Any authenticated user |
| `/v3/api-docs`, `/swagger-ui.html` | `GET` | OpenAPI 3 document and Swagger UI | Any user role |
| `/actuator/prometheus` | `GET` | Prometheus scrape | `MONITORING` or `ADMIN` |
| `/api/v1/audit-logs` | `GET` | Read the append-only audit trail, newest first | `ADMIN` only; paginated (`limit` ≤ 100, `offset`) |
| `/api/v1/worker/tasks/{taskExecutionId}/claim` | `POST` | Worker claims task lease | Scoped worker auth; requires the hint's `dispatchGeneration`; returns `{task: {fencingToken, deadline, inputs…}, leaseMillis}`; `409 TASK_NOT_CLAIMABLE` |
| `/api/v1/worker/tasks/{taskExecutionId}/heartbeat` | `POST` | Worker renews lease | Requires `fencingToken`; returns `cancelRequested` flag |
| `/api/v1/worker/tasks/{taskExecutionId}/complete` | `POST` | Worker reports success + output JSON | Rejects stale `fencingToken` (`409`) |
| `/api/v1/worker/tasks/{taskExecutionId}/fail` | `POST` | Worker reports failure + retryable flag | Rejects stale `fencingToken` (`409`) |

### 7.2 Kafka Event Envelope

Topic naming: `flowforge.tasks.dispatch` (thin dispatch hints, partitioned by `workflowExecutionId`) and `flowforge.events` (lifecycle events, Phase 7).

Dispatch hint (`TaskDispatch` in `task-spi`, shipped in Phase 4). It carries no input or state; the worker claims the task and the control plane decides:

```json
{
  "version": 1,
  "taskExecutionId": "uuid",
  "workflowExecutionId": "uuid",
  "handlerType": "echo",
  "dispatchGeneration": 1
}
```

Lifecycle event envelope for `flowforge.events` (Phase 7):

```json
{
  "eventId": "uuid",
  "eventType": "TASK_DISPATCHED",
  "schemaVersion": 1,
  "occurredAt": "2026-12-21T17:30:00Z",
  "workflowExecutionId": "uuid",
  "taskExecutionId": "uuid",
  "attempt": 1,
  "payload": {
    "handlerType": "http.webhook",
    "dispatchGeneration": 1
  }
}
```

- Payloads stay small (metadata/references only; no secrets or large blobs in Kafka values or headers).
- Event types: `WORKFLOW_STARTED`, `WORKFLOW_CANCEL_REQUESTED`, `WORKFLOW_RETRIED`, `WORKFLOW_COMPLETED`, `WORKFLOW_FAILED`, `WORKFLOW_CANCELLED`, `WORKFLOW_TIMED_OUT`, `TASK_DISPATCHED`, `TASK_STARTED`, `TASK_SUCCEEDED`, `TASK_FAILED`, `TASK_TIMED_OUT`, `TASK_CANCELLED`, `TASK_RETRY_SCHEDULED`. Tasks skipped or cancelled in bulk before they started emit no task event; the workflow's terminal event covers them.
- Correlation travels in the W3C `traceparent` Kafka header of both topics, not in the envelope. Its trace id equals `traceId` in the logs of both apps (ADR-007).

---

## 8. Security Requirements

- Authenticate API callers and workers separately (scoped worker tokens/API keys vs. user/operator roles).
- Roles: `WORKFLOW_AUTHOR`, `OPERATOR`, `ADMIN`, `WORKER`, plus `MONITORING` (metrics scrape only, ADR-007).
- Validate `handlerType` against a registered allowlist; never execute dynamic code or shell strings from workflow definitions.
- Enforce payload size limits (64 KB inline), pagination limits (max 100 items/page), and HTTP/DB timeouts.
- Redact credentials, tokens, and configured secret keys from logs, traces, errors, and API responses.
- Record immutable `audit_logs` for definition publish, execution start, cancel, manual retry, and admin actions.

---

## 9. Observability and Operations

- **Low-cardinality Prometheus metrics** (all prefixed `flowforge_`): `workflow_executions_total{workflow,outcome}`, `task_executions_total{handler,outcome}`, `task_queue_wait_seconds`, `task_execution_seconds`, `task_retry_total{handler}`, `lease_expiration_total{handler}`, `stale_fencing_rejection_total{operation}`, `outbox_pending_count`, `oldest_outbox_age_seconds`. Never put `executionId`, `taskId`, or `userId` in metric labels. Scraped from `/actuator/prometheus` by a `MONITORING` account.
- **Structured JSON logging** (ECS) with `traceId`, `spanId`, `workflowExecutionId`, `taskExecutionId`, `attemptNumber`; string values are passed through a secret-masking customizer.
- **OpenTelemetry trace propagation** across REST -> Outbox -> Kafka headers -> Worker -> Control Plane callback.
- **Health & Graceful Shutdown:** Actuator `/actuator/health/liveness` and `/actuator/health/readiness`; workers stop consuming, finish or cleanly release active leases, and exit within a bounded drain timeout.

---

## 10. Performance Strategy

- Correctness and baseline benchmarks first.
- Bounded worker thread pools and bounded Kafka `max.poll.records` with explicit backpressure.
- Indexes tuned for scheduler queries (`(status, next_attempt_at)`, `(status, lease_expires_at)`, `(workflow_execution_id)`, `(published_at) WHERE published_at IS NULL`) verified with `EXPLAIN ANALYZE`.
- Reproducible k6 load scripts under `tests/performance/` with measured throughput and p50/p95/p99 latency reports.

---

## 11. Testing Strategy

| Layer | Tools | What It Verifies |
| :--- | :--- | :--- |
| **Unit Tests** | JUnit 5, AssertJ, deterministic `Clock` | DAG cycle detection, state machine transition matrix, backoff + jitter math, payload hashing |
| **Architecture Tests** | ArchUnit | Package dependency boundaries (e.g., `domain` has zero Spring/JDBC imports) |
| **Integration Tests** | Spring Boot Test, Testcontainers (PostgreSQL, Kafka) | Flyway migrations, fan-out/fan-in `FOR UPDATE` locking, idempotency conflicts, outbox publishing |
| **Failure-Injection / Chaos Tests** | Testcontainers + fault hooks | Duplicate Kafka delivery, worker killed mid-task, stale zombie completion rejected (`409`), crash between Kafka send and outbox ack, control-plane restart recovery |
| **Load & Benchmark Tests** | k6 | Baseline throughput, p50/p95/p99 queue wait & execution latency under bounded concurrency |

---

## 12. Technology Choices

| Concern | Choice | Rationale |
| :--- | :--- | :--- |
| **Language & Runtime** | Java 17 (matches `pom.xml`; Java 21 compatible) | Strong typing, mature ecosystem, predictable JVM tooling |
| **Framework** | Spring Boot 4.x (Web, JDBC/Data, Validation, Actuator) | Fast modular monolith scaffolding with explicit transaction boundaries |
| **Database & Migrations** | PostgreSQL 16 + Flyway | Authoritative ACID state, JSONB, partial indexes, `FOR UPDATE SKIP LOCKED`; zero Hibernate auto-DDL |
| **Messaging** | Apache Kafka (KRaft mode in Docker Compose) | Durable partitioned dispatch & lifecycle event transport |
| **Testing** | JUnit 5, Testcontainers, ArchUnit, k6 | Real DB/Kafka verification, boundary enforcement, reproducible load tests |
| **Observability** | Micrometer + Prometheus, OpenTelemetry, Logback JSON | Industry-standard metrics, traces, and structured logs |

---

## 13. Repository Structure Evolution

### Phases 1–3 (Single Maven Module)
```text
flowforge/
  docs/
    PROJECT_BLUEPRINT.md
    PHASES.md
    adr/
  src/main/java/com/piyush/flowforge/
    api/
    application/
    domain/
    persistence/
    scheduler/
    taskspi/
  src/main/resources/db/migration/
  src/test/java/com/piyush/flowforge/
  pom.xml
```

### Phase 4+ (3-Module Maven Split)
```text
flowforge/
  docs/
  frontend/            (operator console, ADR-005)
  modules/
    task-spi/          (TaskHandler, TaskContext, TaskDispatch, TaskClaim — plain Java)
    control-plane/     (API, services, repositories, dispatcher, sweeper, Flyway)
    worker-runtime/    (Kafka listener, control-plane client, handlers)
  compose.yaml         (PostgreSQL + Kafka for local runs)
  infra/
    prometheus/
    grafana/
  tests/
    performance/
  pom.xml
```

---

## 14. Phased Implementation Roadmap

Full commit-by-commit specifications live in `docs/PHASES.md`:

| Phase | Goal | Primary Verification |
| :--- | :--- | :--- |
| **Phase 0** | Blueprint, ADRs, Cursor rules, Phased Roadmap | Docs complete; zero code changes |
| **Phase 1** | PostgreSQL + Flyway, DAG Validator, Definition Registry API | Testcontainers + DAG unit + ArchUnit tests |
| **Phase 2** | Execution Manager, State Machine, `task_attempts`, Fan-In Scheduler, In-Process Runner | Fan-out/fan-in + restart persistence tests |
| **Phase 3** | Leases, Heartbeats, Fencing Tokens, Retries, Timeouts, Cancellation & Sweeper | Deterministic `Clock` + stale-fencing tests |
| **Phase 4** | 3-Module Split (`task-spi`, `control-plane`, `worker-runtime`), Outbox & Kafka Dispatch | Multi-process end-to-end Testcontainers tests |
| **Phase 5** | Failure-Injection / Chaos Suite & Failure Report | Automated chaos suite + report |
| **Phase 6** | Auth/RBAC, Secret Redaction, Audit Logs, Graceful Shutdown & Probes | Security & shutdown integration tests |
| **Phase 7** | Metrics, JSON Logs, OpenTelemetry Tracing, OpenAPI & k6 Benchmarks | Reproducible benchmark run + dashboards |

---

## 15. Engineering Craft & Code Shape Standards

This project is judged on **correctness under failure** and **code a senior engineer would willingly review and maintain**—not on file count, pattern buzzwords, or layers added for appearance.

### 15.1 Minimal surface area (files and code)

- **Do not create unnecessary files.** If a feature can be implemented clearly and professionally in two well-placed types (e.g. one service + one repository), do not split it into five helpers, factories, mappers, and “manager” classes without a concrete boundary (new module, test seam, or ADR-approved invariant).
- **Do not write unnecessary code.** Prefer the shorter correct solution: fewer indirections, no dead paths, no “just in case” utilities, no duplicate DTOs that differ only by naming.
- **YAGNI applies per phase.** Build only what the current phase in `docs/PHASES.md` requires. Defer extract-to-interface until a second implementation or a real test/mock boundary exists—not preemptively.

### 15.2 Modular but conventional Spring Boot structure

Stay **modular and clean** using boundaries that already exist in this blueprint (`domain`, `application`/`service`, `persistence`/`repository`, `api`/`controller`, `scheduler`, `taskspi`)—not a parallel taxonomy of vague packages.

For HTTP and persistence features, follow **standard Spring Boot layering**:

| Layer | Responsibility | Anti-patterns |
| :--- | :--- | :--- |
| **Controller** (`api`) | HTTP mapping, validation annotations, status codes, DTO ↔ domain mapping at the edge | Business rules, SQL, state-machine logic |
| **Service** (`application`) | Use cases, transactions, orchestration, calls to domain + repositories | Raw JDBC in controllers, god-classes spanning unrelated features |
| **Repository** (`persistence`) | PostgreSQL access, Flyway-backed schema, conditional updates / locking | Leaking `ResultSet` or entity graphs into controllers |

- **Domain** (`domain`) stays pure Java: state machines, DAG validation, policies—no Spring imports.
- **One feature, one obvious home:** A reader should open the controller for the API, the service for behavior, the repository for SQL—without hunting through `impl`, `helper`, and `support` duplicates.

### 15.3 What “professional” means here

- Code should read like a deliberate production codebase: consistent naming, clear error handling, tests that prove behavior—not a dump of generated stubs, empty interfaces, or layers that only delegate one line.
- Abstractions are allowed when they **reduce duplication or protect an invariant** (e.g. centralized `TaskStateMachine`, outbox publisher, `TaskHandler` SPI)—not when they only add indirection.
- When choosing between “more files” and “one cohesive class,” prefer **fewer files** unless separation improves testing, security boundaries (worker vs control plane), or phase deliverables in `docs/PHASES.md`.

### 15.4 Cursor / implementation checklist (before adding a new type)

1. Can this live in an existing service, repository, or domain class without harming clarity?
2. Is this layer required by Spring Boot or an ADR, or is it cosmetic?
3. Will a reviewer understand the flow in under a minute (`controller` → `service` → `repo`)?
4. If creating a new file, can you state in one sentence why it cannot merge with an existing one?

If the answer to (1) is yes and (2) is “cosmetic,” **do not add the file**.

---

## 16. Definition of Done

1. Cyclic or invalid workflow definitions are rejected; valid definitions are persisted immutably.
2. Independent tasks execute concurrently; dependent tasks wait until all prerequisites succeed.
3. Workflow and task state survive control-plane restarts.
4. Killed workers recover via lease expiry; stale zombie completions are rejected via fencing tokens.
5. Duplicate Kafka deliveries never cause duplicate state transitions.
6. Outbox publication survives a crash between Kafka publish and database acknowledgement.
7. Retries obey error classification, attempt limits, exponential backoff, and jitter.
8. Exhausted tasks reach a visible terminal/DLQ state with full attempt history.
9. Cancellation and timeout semantics are documented and tested deterministically.
10. Secrets are never committed, logged, or returned in API responses.
11. A new `TaskHandler` can be added without modifying scheduler core logic.
12. All integration and failure-injection tests run against real containers, and benchmarks are reproducible.
