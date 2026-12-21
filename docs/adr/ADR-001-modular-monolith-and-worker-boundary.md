# ADR-001: Modular Monolith Control Plane, Pragmatic Module Split & Worker DB Isolation

- **Date:** 2026-12-21
- **Status:** Accepted

## Context
Workflow engines require both strict transactional consistency across scheduling/state transitions and horizontal scalability for task execution. Starting with 8-10 microservices or 9 empty Maven modules introduces build boilerplate, network serialization overhead, and painful refactoring while domain boundaries are still stabilizing. Meanwhile, letting distributed workers connect directly to PostgreSQL couples worker deployments to internal schema migrations and weakens least-privilege security.

## Decision
1. **Modular monolith control plane:** Keep Definition Registry, Execution Manager, State Machine, DAG Scheduler, Recovery Sweeper, and Outbox Publisher inside one deployable Control Plane service.
2. **Pragmatic build evolution:** Stay single-module (`pom.xml`) during Phases 1–3 with strict package boundaries (`domain`, `taskspi`, `application`, `persistence`, `scheduler`, `api`) enforced by ArchUnit. Split into 3 Maven modules (`task-spi`, `control-plane`, `worker-runtime`) in Phase 4 when the independent worker process is introduced.
3. **Strict database isolation:** Only the Control Plane reads from or writes to PostgreSQL. Independent workers never connect to PostgreSQL; they claim leases, renew heartbeats, and report outcomes solely through authenticated Control Plane HTTP APIs.

## Alternatives Considered
- **Microservices from day one** (separate Registry, Scheduler, Recovery, Outbox services): Rejected due to premature operational complexity and distributed transaction pain across tightly coupled state.
- **Workers polling PostgreSQL directly (`SKIP LOCKED`):** Simpler transport, but exposes database credentials and internal table schemas to every worker fleet and prevents centralized fencing/audit enforcement at one API boundary.

## Consequences
- **Positive:** Single-transaction ACID guarantees inside the control plane; fast local development; clean horizontal worker scaling in Phase 4; strong security boundary around PostgreSQL.
- **Negative:** Control plane HTTP endpoints sit on the worker claim/heartbeat/completion hot path and must be kept lightweight and horizontally stateless (multiple control-plane replicas backed by PostgreSQL).

## Operational Impact
- Control plane instances remain stateless and can scale behind a load balancer.
- Workers require only Kafka broker connectivity and a Control Plane API base URL + scoped credentials.

## Migration Plan
- Phases 1–3 keep all packages in the root module with ArchUnit checks.
- Phase 4 extracts `taskspi` into `modules/task-spi`, moves control-plane code to `modules/control-plane`, and creates `modules/worker-runtime`.
