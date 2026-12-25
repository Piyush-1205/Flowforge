# ADR-003: At-Least-Once Delivery, Transactional Outbox & Control-Plane Reconciliation Sweeper

- **Date:** 2026-12-21
- **Status:** Accepted

## Context
Updating PostgreSQL and sending a Kafka message in separate non-transactional steps creates dual-write failures: either the DB commits and Kafka never receives the message (stranded task), or Kafka sends the message and the DB rolls back (ghost task). Furthermore, relying solely on Kafka consumer retries for long-running task failures causes partition head-of-line blocking and awkward redelivery semantics.

## Decision
1. **Explicitly commit to at-least-once dispatch, never "exactly-once execution."** Duplicate Kafka messages are expected and tolerated via atomic conditional lease claims in PostgreSQL. External side effects must use downstream idempotency keys where supported.
2. **Transactional Outbox for thin dispatch hints.** When a task transitions to `DISPATCHED`, the control plane commits the state update and inserts an `outbox_events` row in the same PostgreSQL transaction. A background outbox publisher polls unsent rows in bounded batches (`FOR UPDATE SKIP LOCKED`), publishes thin metadata envelopes (`taskExecutionId`, `workflowExecutionId`, `handlerType`, `dispatchGeneration`) to Kafka (`flowforge.tasks.dispatch`, keyed by `workflowExecutionId`), and marks `published_at`.
3. **PostgreSQL Reconciliation Sweeper as correctness safety net.** Kafka is treated as fast dispatch transport, not the sole guarantor of liveness. A periodic sweeper in the Control Plane scans PostgreSQL for:
   - `DISPATCHED` tasks unclaimed past `dispatchTimeout` -> transition back to `READY` and re-enqueue.
   - `RUNNING` tasks past `lease_expires_at` -> transition to `READY` (if attempts remain) or `FAILED`/`TIMED_OUT`.
   - `RETRY_WAIT` tasks where `clock >= next_attempt_at` -> transition to `READY`.

## Alternatives Considered
- **Debezium CDC outbox:** Lower latency and less DB polling, but adds Kafka Connect infrastructure unnecessary for MVP; can replace the polling publisher later without changing the `outbox_events` schema.
- **No Kafka (pure HTTP/DB pull workers):** Simpler, but gives up push-style low-latency dispatch and lifecycle event streaming required by the blueprint.

## Consequences
- **Positive:** Eliminates dual-write inconsistencies; tolerates Kafka broker restarts, duplicate deliveries, and publisher crashes between Kafka send and DB ack; keeps Kafka messages small.
- **Negative:** Outbox polling adds small dispatch latency (configurable, e.g., 50–200ms) and periodic read queries against a partial index `WHERE published_at IS NULL`.

## Operational Impact
- Monitor `outbox_pending_count` and `oldest_outbox_age_seconds` to detect Kafka outages or publisher stalls.
- Workers commit Kafka offsets once a dispatch hint is handed off/claimed, avoiding partition blocking during slow task execution.

## Migration Plan
- Phases 2–3 run scheduling and recovery purely against PostgreSQL.
- Phase 4 adds `V4__create_outbox_events.sql`, the outbox publisher, and the Kafka-consuming `worker-runtime`. A claim must present the hint's `dispatchGeneration`, so a hint from an earlier dispatch cannot claim a later one.
