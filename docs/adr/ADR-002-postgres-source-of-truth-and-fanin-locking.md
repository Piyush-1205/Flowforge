# ADR-002: PostgreSQL as Sole Source of Truth, `task_attempts` Separation & Fan-In Row Locking

- **Date:** 2026-12-21
- **Status:** Accepted

## Context
Workflow state, task attempts, leases, idempotency keys, and outbox rows must stay mutually consistent across crashes and concurrent completions. Additionally, when two parallel branches (`B` and `C`) complete at the same millisecond and feed into a join task (`D`), concurrent `READ COMMITTED` transactions can read stale sibling states—causing either double-scheduling of `D` or missed workflow completion. Finally, the initial draft mentioned Redis without assigning it a concrete responsibility.

## Decision
1. **PostgreSQL is authoritative; omit Redis from MVP.** PostgreSQL stores workflow definitions, executions, task executions, task attempts, outbox events, and audit logs. Redis is excluded until a measured requirement (e.g., distributed multi-node rate limiting) justifies another stateful dependency.
2. **Separate `task_executions` from `task_attempts`.** `task_executions` holds logical task status, dependencies, active fencing token, and final output. `task_attempts` is an append-only table recording every execution attempt (`attempt_number`, `fencing_token`, `worker_id`, `lease_expires_at`, timestamps, error code/message, `retryable`).
3. **Serialize DAG fan-in progression per workflow execution.** Any transaction transitioning a task to a terminal state acquires a row-level lock on the parent workflow (`SELECT id, status FROM workflow_executions WHERE id = :id FOR UPDATE`) before evaluating downstream dependencies or marking the workflow terminal.
4. **Strict execution idempotency.** `workflow_executions` enforces `UNIQUE(caller_id, workflow_name, idempotency_key)` and stores `input_hash` (SHA-256). Replays with a matching hash return `200 OK` with the existing execution; mismatched hashes return `409 Conflict`.

## Alternatives Considered
- **Optimistic locking with retry loops on `workflow_executions`:** Viable, but under high fan-in bursts causes transaction aborts and retry storms compared to a short, scoped `FOR UPDATE` row lock on a single workflow row.
- **Adding Redis for leases/locks:** Introduces dual-write split-brain risk between Redis lease state and PostgreSQL task state; PostgreSQL already provides transactional lease ownership.

## Consequences
- **Positive:** Eliminates parallel fan-in race conditions cleanly; preserves complete attempt/failure history without overwriting columns; reduces local and production infrastructure to PostgreSQL + Kafka.
- **Negative:** Very wide DAGs (thousands of tasks completing simultaneously inside a *single* workflow execution) serialize briefly on that single `workflow_executions` row; unrelated workflows do not contend with one another.

## Operational Impact
- Keep terminal transition transactions short (pure SQL state update + outbox row insert, zero external I/O inside the transaction).
- Maintain targeted B-tree/partial indexes verified via `EXPLAIN ANALYZE`.

## Migration Plan
- Implemented via Flyway migrations `V1` (definitions) and `V2` (executions, tasks, attempts, indexes). Never use Hibernate `ddl-auto=update`.
