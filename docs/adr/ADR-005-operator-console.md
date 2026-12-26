# ADR-005: Read-Mostly Operator Console over the Public API

- **Date:** 2026-12-23
- **Status:** Accepted

## Context
The blueprint deferred a "Full web Admin UI". After Phase 3 the engine has enough behaviour (fan-out/fan-in, retries with backoff, lease recovery, timeouts, cancellation, dead letters) that inspecting it through `curl` hides most of what is happening. Operators need to see a DAG's live state, the append-only attempt history and failed tasks, and to cancel or retry a workflow, without the UI gaining any privilege the API does not already have.

## Decision
1. **Separate SPA in `frontend/`**: React + TypeScript + Vite with TanStack Query and React Flow. It is not part of the Maven build and is not served by the control plane.
2. **Public API only.** The console calls the same `/api/v1` endpoints as any client. It never calls the worker endpoints (`/api/v1/worker/**`) and never touches PostgreSQL. In development, Vite proxies `/api` to the control plane, so no CORS configuration exists.
3. **Read-mostly.** The only writes are publishing a definition, submitting an execution (with an `Idempotency-Key`), cancelling (with `If-Match` on the execution version, so `412` protects against acting on stale state) and workflow-level retry.
4. **Polling, not push.** Queries poll every 1–2 s and stop once an execution is settled. Push (SSE or WebSocket) is deferred until polling load is measured.
5. **Supporting read endpoints**, all bounded: `GET /api/v1/workflows` (500 rows), `GET /api/v1/workflows/handler-types`, `GET /api/v1/executions` (paged, ≤ 100), `GET /api/v1/executions/stats`.
6. **Demo handlers** (`delay`, `chaos`) exist only under the `demo` Spring profile, so they can never be enabled in a normal deployment.

7. **Insights and observability links (amendment, 2026-12-26).** `GET /api/v1/executions/insights?window=1h|24h|7d&workflowName=` aggregates finished executions into a fixed number of time buckets (12 × 5 min, 24 × 1 h, 28 × 6 h) with outcome counts and p50/p95 end-to-end duration, plus a total row and up to 50 per-workflow rows. The finish time is `updated_at`, which is exact for terminal executions because nothing updates them afterwards. Execution responses carry `traceId` (from the stored `trace_parent`, ADR-007), so the console links each execution to its Jaeger trace and to the Grafana dashboard for its time range. Link targets are build-time settings, not API data.
8. **Client-side definition checks (amendment, 2026-12-26).** The publish dialog has a visual DAG builder kept in sync with the JSON. It runs the same checks as the server (key format, duplicates, unknown or repeated dependencies, unregistered handlers, limits and cycles) so problems show up while editing. The server stays authoritative and still validates every publish.

## Alternatives Considered
- **Server-rendered pages inside the control plane (Thymeleaf):** couples UI releases to engine releases and adds view code to the reliability-critical service.
- **Grafana dashboards only:** good for aggregate metrics (Phase 7) but cannot show a single execution's DAG or drive cancel and retry.

## Consequences
- **Positive:** Every engine guarantee (idempotency, optimistic cancellation, retry semantics) is visible and exercised through the same API external clients use.
- **Negative:** A second toolchain (Node) for contributors. Polling adds read load proportional to open browser tabs.

## Operational Impact
- Since Phase 6 (ADR-006), the console signs in with the user's HTTP Basic credentials, kept in `sessionStorage` for the tab, and sends them with every API call. It hides actions the user's roles do not allow; the control plane still enforces every rule. Run the console only over HTTPS outside a local machine.

## Migration Plan
- Ships after Phase 3. Phase 6 adds a login and forwards the user's credentials. Phase 7 links metrics and traces from the execution view. The insights endpoint scans terminal executions by `updated_at`; add an index on it if the table outgrows a sequential scan.
