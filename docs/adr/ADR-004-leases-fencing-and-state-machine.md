# ADR-004: Lease Ownership, Monotonic Fencing Tokens & Guarded Task State Machine

- **Date:** 2026-12-21
- **Status:** Accepted

## Context
In a distributed worker fleet, lease expiration does **not** guarantee that the original worker has stopped executing—it may be paused by GC or isolated by a network partition ("zombie worker"). If a second worker claims and finishes the task while the first worker wakes up and reports completion, an unguarded update would corrupt task outputs or double-advance the DAG. Additionally, unclaimed dispatch timeouts and downstream fail-fast tasks need explicit states to avoid ambiguous recovery behavior.

## Decision
1. **Centralized, guarded state machine.** All task and workflow status transitions pass through `TaskStateMachine` and `WorkflowStateMachine` in `domain`, backed by conditional SQL updates (`WHERE id = :id AND status = :expectedStatus AND active_fencing_token = :token`).
2. **Monotonic fencing tokens per claim.** Each successful claim draws the next value from a PostgreSQL sequence (`task_fencing_token_seq`), records it on both `task_attempts.fencing_token` and `task_executions.active_fencing_token`, and returns it to the worker.
3. **Strict zombie rejection.** Every worker `heartbeat`, `complete`, and `fail` request must include `fencingToken`. If `fencingToken != task_executions.active_fencing_token` (or task is no longer in a runnable state), the Control Plane rejects the call with `409 Conflict` (`STALE_FENCING_TOKEN`) without modifying state.
4. **Distinguish `DISPATCHED` recovery vs. `RUNNING` recovery and add `SKIPPED`.**
   - `DISPATCHED -> READY` (unclaimed dispatch timeout) never executed a handler and does not consume an attempt.
   - `RUNNING -> READY` (expired lease) consumes an attempt, invalidates the old fencing token on next claim, and respects `max_attempts`.
   - `PENDING -> SKIPPED` marks downstream tasks invalidated by an upstream fail-fast failure or cancellation, ensuring workflow completion checks reduce cleanly to "all tasks terminal."
5. **Retry classification & deterministic time.** Only failures explicitly flagged `RETRYABLE` enter `RETRY_WAIT` with exponential backoff + full jitter (`min(maxDelay, baseDelay * 2^(attempt - 1))`); `NON_RETRYABLE` failures go straight to terminal `FAILED`. All lease/timeout/backoff logic uses an injected `java.time.Clock`.

## Alternatives Considered
- **Timestamp-based lease checks without fencing tokens:** Vulnerable to clock skew between workers and the control plane and cannot distinguish two attempts that overlap around lease expiry.
- **Leaving invalidated downstream tasks in `PENDING`:** Complicates workflow completion detection and confuses operators inspecting execution status.

## Consequences
- **Positive:** Prevents zombie workers from corrupting FlowForge's internal state; makes retry/timeout logic 100% deterministic in tests; keeps external side-effect limitations explicit (fencing protects FlowForge state, while external APIs still require idempotency keys).
- **Negative:** Workers must propagate `fencingToken` on every callback and treat `409 STALE_FENCING_TOKEN` as a non-retryable signal to stop local work.

## Operational Impact
- Track `lease_expiration_total` and `stale_fencing_rejection_total` metrics; spikes indicate under-provisioned lease durations, GC pauses, or network instability.

## Migration Plan
- State machine transitions and `task_attempts` ship in Phase 2.
- Lease claiming, heartbeats, fencing rejection, retries, timeouts, and sweeper recovery ship in Phase 3.
