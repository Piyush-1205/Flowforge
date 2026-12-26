# FlowForge — Project Explanation

## 1. What does FlowForge do?

FlowForge runs jobs that have several steps. You tell it **what the steps are, which steps must wait for others, and how long or how often to try them**. FlowForge then runs the steps, records what happened, and lets you watch or troubleshoot the run in a web console.

Imagine an online store receives an order. It needs to check the order, reserve inventory, authorize payment, and send a confirmation. Inventory and payment can be handled in parallel, but the confirmation must wait for both. If the payment service is temporarily unavailable, it may make sense to try again. If a worker crashes, the order shouldn’t disappear or stay stuck forever.

FlowForge handles the coordination. The code that actually reserves stock or contacts a payment provider belongs in a **task handler**. The store example is illustrative; the repository ships demo handlers, not a payment or inventory system.

**In one sentence:** FlowForge decides what should run next, tracks who is doing the work, and remembers enough to recover when something goes wrong.

## 2. A workflow is a recipe, not a run

| Term | Plain meaning | Example |
|---|---|---|
| Workflow definition | The saved recipe | `process-order`, version 1 |
| Execution | One run of that recipe with specific input | Process order `ORD-123` |
| Task | One step inside the run | Reserve inventory |
| Dependency | A step that must finish successfully before another can start | Send confirmation waits for payment and inventory |
| Handler | The code that performs a step | `echo` returns the input it receives |
| Attempt | One try at running a task | Payment failed on attempt 1 and succeeded on attempt 2 |

A definition is saved by **name and version**. Once published, a version doesn’t change. If you add a step, you publish a new version. That way, when you investigate a run from yesterday, you can still see the exact recipe it used.

Starting the same definition for two different orders creates two separate executions. They follow the same recipe but have their own input, progress, and results.

## 3. How steps can run in parallel

```mermaid
flowchart LR
    A["Check order"] --> B["Reserve inventory"]
    A --> C["Authorize payment"]
    B --> D["Send confirmation"]
    C --> D
```

1. **Check order** runs first because it has no prerequisites.
2. When it succeeds, **Reserve inventory** and **Authorize payment** become ready. They can run at the same time if worker capacity is available.
3. **Send confirmation** waits for **both** branches to succeed. Its handler gets the original workflow input plus the outputs of its direct dependencies.
4. If payment fails temporarily and can retry, the inventory result stays saved. The confirmation still waits. If payment ultimately fails, confirmation is skipped.

You’ll see two terms in the project docs:

- **Fan-out** means one finished step makes several other steps eligible to run.
- **Fan-in** means one step waits for several earlier steps to finish.

This shape is called a **directed acyclic graph**, or **DAG**. It’s a map of one-way dependencies with no loops. If A waits for B and B waits for A, neither can start. FlowForge rejects that recipe before it can be published. It also checks for duplicate task keys, missing prerequisites, and handler types that aren’t registered.

## 4. The architecture: who does what?

```mermaid
flowchart LR
    UI["Web console or API client"] -->|Publish, run, inspect| CP["Control plane"]
    CP -->|Reads and records official state| DB[("PostgreSQL")]
    CP -->|Publishes notifications| K[("Kafka")]
    K -->|A task may be ready| W["Worker runtime"]
    W -->|Claim, renew, report result| CP
    W -->|Runs| H["Registered task handler"]
```

- **The web console** is what you use in the browser. It talks to the same API as any other client. It doesn’t access PostgreSQL or call worker-only endpoints.
- **The control plane** is the coordinator. It validates recipes, starts runs, decides which tasks are ready, and accepts or rejects worker updates.
- **PostgreSQL** is the official record. It stores definitions, executions, task status, attempts, pending messages, and audit entries. The control plane is the only application component that talks to it.
- **Kafka** delivers notifications. A dispatch message is a small hint that a task may be available; it isn’t permission to run the task and isn’t the official workflow record.
- **The worker runtime** receives a hint, asks the control plane for permission, calls the right handler, and reports what happened. It runs as a separate application from the control plane.

**Why split it this way?** Workers can be added when more tasks need to run in parallel, without giving every worker database credentials or responsibility for scheduling. PostgreSQL keeps related changes consistent. Kafka gets notifications to workers without making a message the only record that work exists.

## 5. What happens when you click Run?

1. **The console sends a request.** It sends the workflow name, version, input, and a request key.
2. **The control plane records the run.** It creates the execution and its task records together. Tasks with no prerequisites become ready.
3. **The scheduler prepares a dispatch.** It marks a task as dispatched and saves a message to send as part of the same database transaction. Either both changes are saved or neither is. The saved messages live in the **outbox**.
4. **The publisher sends the hint to Kafka.** A worker receives the hint and asks the control plane to claim the task.
5. **The control plane approves one valid claim.** It checks that the task is still available for that dispatch, records the attempt, and gives the worker a temporary lease.
6. **The worker runs the handler.** It checks in while running, then reports success or failure.
7. **The control plane saves the outcome.** On success, it records the output and checks what can run next. On failure, it decides whether to retry or mark the task failed.

Two details make this flow safer:

- **Retrying the start request doesn’t have to start another run.** If the browser loses the response, it can send the same request key again. For the same caller and workflow name, the same key with the same version and input returns the existing execution. Reusing the key with a different version or input returns a conflict. This is called **idempotency**.
- **Two branches can finish at almost exactly the same time.** When each branch reports completion, the control plane locks that particular workflow’s database row while it checks the next steps. The checks happen one at a time for that run, so the join task isn’t scheduled twice or missed. It doesn’t lock every workflow in the system.

A task can be **pending** (waiting for prerequisites), **ready**, **dispatched** (notified, but not yet claimed), **running**, or **waiting to retry**. It can finish as **succeeded**, **failed**, **timed out**, **cancelled**, or **skipped**. The overall run has its own status. For example, “payment succeeded” doesn’t mean “the order workflow is complete.”

## 6. What happens when something breaks?

### A worker disappears or returns too late

A **lease** is temporary permission to run a task. A **heartbeat** is the worker saying, “I’m still here; renew my lease.” If those check-ins stop and the lease expires, a background checker called the **sweeper** can recover the task.

Each new claim gets a higher **fencing token**, which is a number that identifies the worker’s current claim. If the old worker returns, its old number no longer matches.

```mermaid
sequenceDiagram
    participant A as Worker A
    participant C as Control plane
    participant B as Worker B
    A->>C: Claim task
    C-->>A: Lease and token 41
    Note over A,C: A stops checking in and its lease expires
    Note over C: Sweeper makes the task eligible again
    B->>C: Claim the task after redispatch
    C-->>B: Lease and newer token 42
    B->>C: Report success with token 42
    C-->>B: Success recorded
    A->>C: Report late success with token 41
    C-->>A: Rejected. Worker B's result stays.
```

### Other failures and how FlowForge handles them

| What goes wrong | What FlowForge does |
|---|---|
| Kafka delivers the same hint twice | The claim only succeeds if the task is still available for that dispatch. The duplicate isn’t permission to start another attempt. |
| The publisher stops after sending but before recording the send | The outbox entry is still pending. It can be sent again when publishing resumes. |
| A dispatched task goes unclaimed | The sweeper can make it eligible again. An old hint can’t claim a newer dispatch. |
| A handler has a temporary error | If the error is marked retryable and attempts remain, the task waits before trying again. The wait can grow and includes randomness so retries don’t all happen together. |
| A handler has a permanent error or runs out of attempts | The task fails and can be inspected in **Failed Tasks**. Tasks that are still pending or ready are skipped, while work already in progress can finish. |
| A task or workflow exceeds its deadline | FlowForge applies its task or workflow timeout rather than treating the work as active forever. |
| An operator cancels a run | The control plane stops work that hasn’t started and asks active workers to stop. Cancellation is a request, not an instant undo. |
| The control plane restarts | It reads saved state from PostgreSQL and resumes scheduling and recovery when the required services are available. |

An operator can **resume a failed workflow**. FlowForge keeps successful tasks, gives failed or timed-out tasks another attempt, and lets skipped dependents run once their prerequisites are satisfied. This isn’t the same as starting a new execution from the beginning.

### What FlowForge does not guarantee

**A handler can run more than once.** FlowForge protects its own records from stale updates, but it can’t undo work a handler already did in another system. For example, a payment handler might charge a card and lose its connection before reporting success. The handler should pass a stable request key to the payment provider so the provider can recognize a repeated charge request. That’s why FlowForge says **at-least-once delivery**, not **exactly-once execution**.

## 7. What you can see and do in the console

| Screen | What you use it for |
|---|---|
| **Overview** | See recent runs, active work, and failures that need attention. |
| **Workflows** | Browse versions, publish or inspect a recipe, edit a draft visually or as JSON, and start a run if your role allows it. Published versions remain unchanged. |
| **Executions** | Browse and filter workflow runs, then open a specific execution. |
| **Execution Detail** | Follow the graph, select a task, inspect attempts and errors, and see how parallel branches and retries unfolded. Operators can cancel or resume eligible runs. |
| **Insights** | Compare outcomes and end-to-end durations across supported time windows. A p95 of 400 ms means about 95% of the measured runs finished within 400 ms. |
| **Failed Tasks** | Find failed or timed-out tasks and open the affected execution for investigation. |
| **Audit Log** | As an admin, see who published, started, requested cancellation, or retried work and when. |

The browser **polls** the API: it checks for updates periodically while a run is active. It doesn’t read Kafka directly. The console also has a command palette and keyboard shortcuts. If the observability tools are running, an execution can link to its trace in Jaeger and to its time range in Grafana.

## 8. Security, history, and monitoring

**Different accounts have different jobs.** Workflow authors publish definitions. Operators run, cancel, and resume work. Admins can read the audit history. Workers can call worker endpoints, not operator endpoints. Monitoring accounts can collect metrics. The control plane enforces these permissions even if someone calls the API without the browser.

**Important changes leave a record.** When actions such as publishing or cancellation are accepted, their audit entries are stored with the action. The database prevents ordinary edits or deletion of audit entries. Sensitive-looking values are masked in user-facing responses and logs where configured; authorized workers still need the actual task input to do their job. The engine is designed for small inline payloads, with a 64 KB input/output limit.

**The tools answer different questions:**

- **Console:** What happened to this particular run?
- **Prometheus and Grafana:** Are failures, queue wait, or the message backlog increasing across many runs?
- **Jaeger:** Where did time go as one run crossed the control plane, Kafka, and worker? Trace export is optional.
- **Structured logs:** What did the application record for this execution or attempt?
- **OpenAPI and Swagger:** How do I call the API without using the console?

Demo accounts and demo infrastructure are for local development. Outside that setup, configure real credentials and use HTTPS.

## 9. Where the code lives

| Location | What to look for |
|---|---|
| [`modules/control-plane`](../modules/control-plane/) | Workflow and execution APIs, scheduling rules, database access, security, and audit. |
| [`modules/worker-runtime`](../modules/worker-runtime/) | Kafka consumer, worker calls to the control plane, and code that runs task handlers. |
| [`modules/task-spi`](../modules/task-spi/) | The shared task contract: what a handler receives and what it returns. |
| [`frontend`](../frontend/) | React and TypeScript pages, graph, timeline, and API client. |
| [`infra`](../infra/) and [`compose.yaml`](../compose.yaml) | Local PostgreSQL, Kafka, and optional monitoring services. |
| [`tests/performance`](../tests/performance/) | The k6 load-test script. |

Inside the control plane, a **controller** receives the HTTP request, a **service** coordinates what should happen, and a **repository** reads or writes PostgreSQL. The **domain** package contains rules like which status changes are legal. The **scheduler** handles background work. Flyway applies numbered SQL files to build or upgrade the database schema.

## 10. How the project was built and checked

FlowForge was built in layers so each step had something working and testable:

1. **Phase 0–1:** Define the architecture, set up PostgreSQL, and publish validated workflow recipes.
2. **Phase 2:** Run a real DAG inside one app first, with persisted progress and task history.
3. **Phase 3 and 3.5:** Add leases, retries, deadlines, cancellation, and recovery; then add the operator console.
4. **Phase 4–5:** Move task execution to separate workers with Kafka, then deliberately test what happens when parts fail.
5. **Phase 6–7:** Add authentication, roles, audit history, graceful shutdown, metrics, tracing, API docs, and repeatable benchmarks.

The tests cover more than the happy path. They check workflow rules, real PostgreSQL and Kafka behavior, and failures such as duplicate messages, lost workers, stale results, interrupted publishing, and control-plane restarts. The [failure-injection report](FAILURE_INJECTION_REPORT.md) explains what was simulated and what the tests checked.

The [benchmark report](BENCHMARK_REPORT.md) recorded **about 342 ms median and 400 ms p95** at a target of **20 workflows per second**. That was for four simple `echo` tasks on one laptop. It’s a baseline for comparing changes, not a production capacity promise or an estimate for real payment calls.

The project has a focused scope: it doesn’t run arbitrary user scripts, and it doesn’t claim multi-region database failover or exactly-once external actions. It aims to make the steps of a job visible and recoverable without hiding these limits.

## 11. Try it yourself

1. Follow the [local setup in the README](../README.md#run-it-locally). Start PostgreSQL and Kafka, then the control plane, the worker, and the frontend.
2. Open `http://localhost:5173` and sign in with a documented demo account.
3. On **Workflows**, publish a template and start a run. Open it under **Executions** and click a task to inspect its attempts and output.
4. To see the reliability features, try a demo workflow with a `chaos` task and input such as `{"failureRate": 0.7}`. It’s intentionally random, so you might see immediate success, a retry, or exhausted attempts.
5. When finished, stop the worker, control plane, and frontend. Stop the local containers with `docker compose down`, using the observability profile if you started it. Leave off `-v` if you want to keep the PostgreSQL data.

To dig deeper, see the [project blueprint](PROJECT_BLUEPRINT.md), [phase roadmap](PHASES.md), [architecture decisions](adr/), and [frontend guide](../frontend/README.md).

## 12. How to explain FlowForge in 30 seconds

> FlowForge is a workflow engine for jobs made up of several steps. Some steps can run in parallel, while others wait for earlier results. PostgreSQL remembers the state, Kafka notifies workers, and the control plane decides which worker updates to accept. If a worker disappears, unfinished work can be retried without letting the old worker overwrite the new result. The web console shows what ran, what failed, and what an operator can do next.
