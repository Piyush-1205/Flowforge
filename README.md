# FlowForge

[![CI](https://github.com/Piyush-1205/Flowforge/actions/workflows/ci.yml/badge.svg)](https://github.com/Piyush-1205/Flowforge/actions/workflows/ci.yml)

A durable workflow engine. You publish a workflow as a DAG of tasks, submit executions, and independent workers run the tasks. FlowForge keeps the execution state correct when messages are duplicated, workers crash or stall, the network partitions, services restart, or parallel branches finish at the same moment.

![Execution view: one branch waiting to retry while the parallel branch runs](docs/images/execution-detail.png)

## What it guarantees

- **PostgreSQL is the source of truth.** Only the control plane touches the database. Workers talk to it over authenticated HTTP and receive work through Kafka.
- **At-least-once delivery, never "exactly once".** A transactional outbox publishes thin dispatch hints to Kafka, and a sweeper reconciles anything a hint missed.
- **Every state change is guarded.** Task and workflow transitions go through central state machines and conditional SQL updates. Each claim gets a monotonic fencing token, so a late completion from a zombie worker is rejected with `409 STALE_FENCING_TOKEN`.
- **Safe fan-in.** A finishing task locks its parent execution row (`SELECT ... FOR UPDATE`) before it releases downstream tasks or ends the workflow.
- **Leases, retries and timeouts.** Workers heartbeat to keep a lease. A lost lease is recovered by another worker, retryable failures back off and retry, and both tasks and workflows can time out or be cancelled.

The [failure-injection report](docs/FAILURE_INJECTION_REPORT.md) checks these guarantees against real PostgreSQL and Kafka, covering duplicate deliveries, worker crashes, zombie workers, an outbox crash between send and commit, and control-plane restarts.

## Architecture

```mermaid
flowchart LR
  Client[Client / Operator console] -->|REST| CP[Control plane]
  CP -->|sole owner| PG[(PostgreSQL)]
  CP -->|outbox: dispatch hints and lifecycle events| K[(Kafka)]
  K --> W1[Worker]
  K --> W2[Worker]
  W1 -->|claim / heartbeat / complete + fencing token| CP
  W2 -->|claim / heartbeat / complete + fencing token| CP
```

| Module | What it is |
| :--- | :--- |
| `modules/task-spi` | The `TaskHandler` interface that task implementations plug into |
| `modules/control-plane` | Spring Boot app: REST API, definition registry, state machines, scheduler, sweeper, outbox, auth and audit |
| `modules/worker-runtime` | Spring Boot app that consumes dispatch hints and runs registered handlers under a lease |
| `frontend` | Operator console (React, TypeScript, Vite) that uses only the public API |

The design decisions are recorded as ADRs:

- [ADR-001](docs/adr/ADR-001-modular-monolith-and-worker-boundary.md) Modular monolith and worker boundary
- [ADR-002](docs/adr/ADR-002-postgres-source-of-truth-and-fanin-locking.md) PostgreSQL as source of truth, fan-in locking
- [ADR-003](docs/adr/ADR-003-outbox-kafka-dispatch-and-sweeper.md) Outbox, Kafka dispatch and sweeper
- [ADR-004](docs/adr/ADR-004-leases-fencing-and-state-machine.md) Leases, fencing tokens and the state machine
- [ADR-005](docs/adr/ADR-005-operator-console.md) Operator console
- [ADR-006](docs/adr/ADR-006-authentication-rbac-and-audit.md) Authentication, RBAC and audit
- [ADR-007](docs/adr/ADR-007-observability-and-lifecycle-events.md) Observability and lifecycle events

The full specification is in the [project blueprint](docs/PROJECT_BLUEPRINT.md), and the phase-by-phase delivery history is in [PHASES.md](docs/PHASES.md).

## Run it locally

You need Git, Java 17 or newer, Node.js 20.19+ or 22.12+, and Docker (Docker Desktop, or Colima on macOS). Maven is not needed because the repo ships `./mvnw`, and you don't install PostgreSQL or Kafka yourself.

```sh
git clone https://github.com/Piyush-1205/Flowforge.git && cd Flowforge
docker compose up -d                       # PostgreSQL on 127.0.0.1:5432, Kafka on 127.0.0.1:9092
./mvnw package -DskipTests

# Terminal 1: control plane (API on :8080)
java -jar modules/control-plane/target/control-plane-0.0.1-SNAPSHOT.jar --spring.profiles.active=demo
# Terminal 2: worker, with the demo delay/chaos handlers
java -jar modules/worker-runtime/target/worker-runtime-0.0.1-SNAPSHOT-exec.jar --spring.profiles.active=demo
# Terminal 3: operator console on http://localhost:5173
cd frontend && npm install && npm run dev
```

On Windows, use `mvnw.cmd` instead of `./mvnw`.

Sign in to the console as `admin` / `flowforge-admin`. The other demo accounts are `operator` and `author`, each with the password `flowforge-<name>`. These accounts, and the `delay` and `chaos` demo handlers, exist only under the `demo` profile. A fresh database is empty, so start by publishing a workflow from one of the templates on the Workflows page.

To try a failure, publish a workflow with a `chaos` task and run it with input such as `{"failureRate": 0.7}`. The execution view shows the failed attempts, the retries and the parallel branch, and "Jump to attempt" opens the first failure.

Optional observability stack, with Prometheus, a provisioned Grafana dashboard on :3000 and Jaeger on :16686:

```sh
docker compose --profile observability up -d
# start both apps with FLOWFORGE_OTLP_TRACING=true to export traces to Jaeger
```

The API reference is at http://localhost:8080/swagger-ui.html.

To stop everything, stop the three processes and run `docker compose down`. Add `-v` only if you also want to delete the database volume.

## Configuration

Outside the `demo` profile there are no built-in accounts and the database and worker passwords are empty until you set them. Addresses default to `localhost`.

| Variable | Used by | Purpose |
| :--- | :--- | :--- |
| `FLOWFORGE_DB_URL`, `FLOWFORGE_DB_USERNAME`, `FLOWFORGE_DB_PASSWORD` | Control plane | PostgreSQL connection |
| `FLOWFORGE_KAFKA_BOOTSTRAP_SERVERS` | Both | Kafka brokers |
| `FLOWFORGE_CONTROL_PLANE_URL` | Worker | Where the worker calls claim, heartbeat and completion |
| `FLOWFORGE_WORKER_USERNAME`, `FLOWFORGE_WORKER_PASSWORD` | Worker | The worker's `WORKER`-role account |
| `FLOWFORGE_OTLP_TRACING`, `FLOWFORGE_OTLP_ENDPOINT`, `FLOWFORGE_TRACE_SAMPLING` | Both | Trace export (off by default) |

Accounts are configured as `flowforge.security.users.<name>.password-hash` (bcrypt) and `flowforge.security.users.<name>.roles`, with the roles `ADMIN`, `OPERATOR`, `WORKFLOW_AUTHOR`, `WORKER` and `MONITORING`. See [ADR-006](docs/adr/ADR-006-authentication-rbac-and-audit.md).

## Tests

| Command | What it runs |
| :--- | :--- |
| `./mvnw verify` | Unit, ArchUnit and Testcontainers integration tests for both apps. Needs Docker |
| `./mvnw verify -Pchaos` | Adds the failure-injection suite |
| `cd frontend && npm run lint && npm test && npm run build` | Console lint, Vitest tests and production build |
| `k6 run tests/performance/workflow-load.js` | Load test against a running local stack |

CI runs the backend and frontend checks on every push to `main` and on pull requests. The chaos suite can be run from the Actions tab with "Run workflow".

## Performance

Measured on one laptop (Apple M2, with the containers in a 2-vCPU VM), using a four-task diamond workflow:

- Up to 20 workflows/s, end-to-end latency stays at p50 about 340 ms and p95 about 400 ms.
- The usable ceiling is about 80 workflows/s, limited by the database connection pool.
- All 28,696 benchmark executions completed.

The method, raw numbers and the two bottlenecks found and fixed are in the [benchmark report](docs/BENCHMARK_REPORT.md). These are single-machine baselines, not capacity claims.
