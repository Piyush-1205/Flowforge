# ADR-007: Trace-per-Execution, Outbox Lifecycle Events, Metrics & Structured Logs

- **Date:** 2026-12-26
- **Status:** Accepted

## Context
Through Phase 6 the only way to follow an execution was to read `task_attempts` and grep plain-text logs from two processes. Phase 7 must make one execution traceable from the submit request through the outbox, Kafka and the worker back to the control plane. It must also expose low-cardinality metrics, announce lifecycle changes on `flowforge.events`, and publish measured benchmark numbers. All of this must preserve at-least-once delivery and keep secrets out of logs.

## Decision
1. **One trace per execution, stored with it.** The submit request's W3C `traceparent` is saved on `workflow_executions.trace_parent` (`V6__add_trace_context.sql`). Every outbox row copies it at insert time, and the publisher sends it as the Kafka `traceparent` header. Kafka template observation stays off, because the publisher runs on a scheduler thread whose own trace would otherwise replace the submitter's. The worker's listener observation continues the trace; `ContextSnapshot` wrapping carries it onto the task and heartbeat threads; and the worker's Boot-built `RestClient` propagates it back to the control plane. A retry or recovery dispatch hours later therefore still joins the original trace.
2. **Lifecycle events go through the existing outbox,** in the same transaction as the state transition, so an event is published if and only if the transition committed (at-least-once; consumers dedupe on `eventId`). The envelope is blueprint §7.2 without `correlationId`: correlation is the `traceparent` header, whose trace id is also `traceId` in both apps' logs. Bulk skips and cancels of unstarted tasks emit no per-task event; the workflow's terminal event covers them.
3. **Metrics are recorded after commit** (`TransactionSynchronization`), so a rolled-back transition is never counted. Names are `flowforge_*`, and labels are only workflow name, handler type, outcome and operation. Queue wait (dispatch to claim) and attempt duration are computed by PostgreSQL from the rows' own timestamps, so the worker needs no metrics endpoint. Outbox backlog gauges query only unpublished rows, on each scrape.
4. **`MONITORING` role** for Prometheus: it can read `/actuator/prometheus` and nothing else. `ADMIN` can read it too. The OpenAPI document and Swagger UI need any user role.
5. **Structured JSON logs (ECS) in both apps.** MDC keys (`traceId`, `spanId`, `workflowExecutionId`, `taskExecutionId`, `attemptNumber`) become top-level fields. A `StructuredLoggingJsonMembersCustomizer` masks secret-like `key=value` / `key: value` pairs in every string value; it replaces the Phase 6 Logback pattern. It is duplicated in each app (about 15 lines), because `task-spi` must not depend on Spring Boot.
6. **Span export is opt-in** (`FLOWFORGE_OTLP_TRACING=true`, OTLP/HTTP to `FLOWFORGE_OTLP_ENDPOINT`). Propagation, trace ids in logs and the stored `traceparent` work without it. Sampling defaults to 10% (100% in the `demo` profile). Boot 4 configures W3C propagation only while `management.tracing.export.enabled` is true, so that property keeps its default and only the OTLP exporter is toggled.
7. **Successful bcrypt checks are cached** in the control plane's password encoder as SHA-256(stored hash, password), for the life of the process. This is the upgrade path ADR-006 named. Benchmarks showed bcrypt in 93% of running request-thread samples, about 80 ms per request, and saturation below 10 workflows/s; with the cache a request takes about 5 ms. Failed checks are never cached and always pay full bcrypt. Only a correct password can add an entry, so the set is bounded by the number of accounts.
8. **The dispatcher drains the outbox each tick** (up to 10 batches) instead of publishing one batch. Lifecycle events multiplied outbox volume by about 4.5 (about 18 rows per 4-task workflow), and a single 200-row batch per 100 ms tick fell behind at 120 workflows/s (6445 pending rows).

## Alternatives Considered
- **A new trace per dispatch, linked to the submit trace:** follows OTel messaging guidance more literally, but splits one execution across many traces. One trace per execution is what operators search by.
- **Lifecycle events published directly after commit:** a crash between commit and send loses the event; the outbox cannot.
- **A metrics endpoint on the worker:** needs a web server, a port and auth on every worker. Everything the blueprint asks for can be measured from control-plane timestamps.
- **Signed tokens instead of a credential cache:** removes bcrypt from the hot path too, but needs a token endpoint, key rotation and client changes. The cache is about 20 lines and changes no API.

## Consequences
- **Positive:** One trace id links the API call, every Kafka hop, each attempt's worker logs and the callbacks. Lifecycle consumers get the same delivery guarantee as dispatch. Benchmarks are reproducible from the repository.
- **Negative:** Outbox volume grew about 4.5×, and dispatch hints share the publish queue with events. If events ever delay dispatch, the next step is a separate outbox publisher for events. The credential cache keeps a fast hash of each correct password in memory, so a heap dump makes offline guessing cheaper than bcrypt. Heap dumps must be treated as secrets (they already contain request buffers). A trace that spans hours of retries is long, and backends may truncate it.

## Operational Impact
- `docker compose --profile observability up -d` starts Prometheus (`:9090`), Grafana (`:3000`, dashboard "FlowForge") and Jaeger (`:16686`, OTLP on `:4318`). Prometheus scrapes `host.docker.internal:8080` with the demo `prometheus` account.
- Outside `demo`, configure a `MONITORING` account (`flowforge.security.users.<name>.roles=MONITORING`) for the scraper.
- Database connections are the measured ceiling at about 80 workflows/s on a laptop (see `docs/BENCHMARK_REPORT.md`). Size `spring.datasource.hikari.maximum-pool-size` to PostgreSQL's capacity, not to the request rate.

## Migration Plan
- `V6` adds two nullable columns; rows written earlier have no trace context and are published without the header. Log consumers that parsed the Phase 6 plain-text format must switch to JSON.
