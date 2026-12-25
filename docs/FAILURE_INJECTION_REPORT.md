# FlowForge Failure-Injection Report (Phases 5–6)

This report covers how FlowForge behaves when parts of the system fail. Each scenario injects one failure into a running system: real control-plane and worker Spring contexts, a real PostgreSQL 16 and a real Kafka broker (Testcontainers). The test then asserts the reliability invariant from `PROJECT_BLUEPRINT.md` against PostgreSQL, which is the source of truth.

- **Suite:** `modules/control-plane/src/test/java/com/piyush/flowforge/ChaosTests.java`, JUnit tag `chaos`.
- **Run:** `./mvnw verify -Pchaos`. The default `./mvnw verify` skips the tag.
- **Settings the suite uses to speed up recovery:**
  - lease 1s, with worker heartbeats every ~333ms
  - dispatch timeout 3s
  - sweeper interval 100ms, dispatcher interval 50ms
  - retry backoff 50–200ms

  Production defaults are much longer (30s lease and dispatch timeout). The recovery *paths* are the same; only the timings differ.

## Results

Recorded on 2026-12-26 on macOS 15.4 (Apple Silicon), Colima VM (2 vCPU, 4 GiB), JDK 25. Times are per-test wall clock from the surefire XML reports, including the Spring context and worker start-ups inside each test, but not container start-up. They are not performance benchmarks.

| Scenario | Test | Run 1 | Run 2 | Run 3 | Run 4 |
|---|---|---|---|---|---|
| Duplicate Kafka delivery | `duplicateKafkaDeliveryProducesExactlyOneClaim` | pass 5.6s | pass 3.7s | pass 4.0s | pass 4.7s |
| Worker crash mid-task | `workerCrashMidTaskIsRecoveredByAnotherWorker` | pass 2.6s | pass 2.9s | pass 3.5s | pass 4.3s |
| Zombie worker (partition) | `zombieWorkerCompletionIsRejectedAfterTakeover` | pass 2.5s | pass 3.5s | pass 3.6s | pass 3.5s |
| Outbox crash after send | `outboxCrashBetweenSendAndCommitReplaysHarmlessly` | pass 9.8s | pass 8.0s | pass 8.6s | pass 6.9s |
| Control-plane restart | `controlPlaneRestartMidWorkflowLosesNoTasks` | pass 9.4s | pass 8.0s | pass 10.0s | pass 9.0s |

A full `./mvnw verify -Pchaos` run (all 60 control-plane tests and 2 worker tests) also passed. In that run, `ChaosTests` took 24.6s including container start-up.

Phase 6 added scenario 6 and changed scenario 2's injection (see below). The table above predates both changes. After Phase 6, a full `./mvnw verify -Pchaos` run (70 control-plane tests and 2 worker tests) passed, including all six chaos scenarios.

## Scenarios

### 1. Duplicate Kafka delivery

- **Invariant:** Kafka is at-least-once. Any number of copies of a dispatch hint produce exactly one claim and one attempt.
- **Injection:**
  - The dispatcher is disabled, so the test controls publishing.
  - One task is dispatched, and its exact `TaskDispatch` payload is sent to `flowforge.tasks.dispatch` **5 times**.
  - Two workers in **different consumer groups** consume it, so each copy is delivered twice: 10 deliveries that race on the claim.
- **Assertions:**
  - The workflow is `COMPLETED`.
  - The task has exactly **one** attempt, `SUCCEEDED`, and that still holds over a 2-second window after completion, so late copies cannot add a second attempt.
- **Why it holds:** the claim is a conditional `UPDATE ... WHERE status = 'DISPATCHED' AND dispatch_generation = :generation`. The first claim moves the task to `RUNNING`, so every other delivery matches zero rows and gets `409 TASK_NOT_CLAIMABLE`, which the worker drops.

### 2. Worker crash mid-task

- **Invariant:** a task held by a dead worker is recovered after its lease expires and is finished by another worker.
- **Injection:**
  - Worker A, with `flowforge.worker.shutdown-grace=0s`, reaches the control plane through `PartitionProxy` and claims a task whose first attempt blocks forever.
  - Once the task is `RUNNING`, the proxy is cut off and A's context is closed. Nothing A sends arrives, including the shutdown release from scenario 6, so its heartbeats simply stop, as with a crash.
  - Worker B then joins the same consumer group.
- **Assertions:**
  - The workflow is `COMPLETED` with output `{"attempt": 2}`.
  - The attempts are exactly `[FAILED "worker lease expired", SUCCEEDED]`, and the two have different worker IDs.
- **Why it holds:** the sweeper selects `RUNNING` tasks whose `lease_expires_at` has passed. It records the failed attempt (append-only `task_attempts`), then moves the task to `RETRY_WAIT` and then `READY`. The next dispatch bumps `dispatch_generation`, and B claims with a fresh fencing token.

### 3. Zombie worker (network partition)

- **Invariant:** a worker whose lease expired cannot overwrite the result of the worker that replaced it. Its stale completion gets `409 STALE_FENCING_TOKEN` and the newer output stands.
- **Injection:**
  - Worker 1 reaches the control plane only through an in-test HTTP proxy (`PartitionProxy`). Its first attempt stalls and **ignores interrupts**, like a GC-paused or partitioned process.
  - Once the task is `RUNNING`, the proxy is switched to partitioned mode, where every call returns 503. Worker 1's heartbeats fail and its lease expires.
  - The sweeper re-queues the task, and worker 2 (a separate group, direct connection) claims it with a newer fencing token and completes it.
  - The partition is then healed and worker 1's stalled handler is released, so it posts its completion with the old token.
- **Assertions:**
  - Every `/complete` call that went through the proxy returned **409**.
  - The task output is still worker 2's (`{"attempt": 2}`).
  - The attempts are exactly `[FAILED "worker lease expired", SUCCEEDED]`.
- **Why it holds:** completion is `UPDATE ... WHERE status = :from AND active_fencing_token = :token`. Worker 2's claim incremented the token, so worker 1's write matches zero rows. On reconnect, worker 1's heartbeat also returns 409, and the worker logs "result discarded" instead of retrying.

### 4. Outbox crash between Kafka send and commit

- **Invariant:** a publisher crash after the Kafka send but before `published_at` commits causes a re-send, never a lost hint. The duplicate is harmless.
- **Injection:**
  - The dispatcher is disabled. One task is dispatched, so one outbox row exists.
  - `OutboxPublisher.publishPending()` runs inside an outer transaction that is then marked rollback-only. The Kafka send is acknowledged, but the `published_at` update is rolled back, which is exactly the state a crash at that point leaves behind.
  - `publishPending()` then runs again, as it would after a restart.
- **Assertions:**
  - After the "crash", the row is still unpublished. After the replay, it is published.
  - The topic holds **2** copies of the hint; a throwaway consumer reads the topic from offset 0 and counts them.
  - The workflow is `COMPLETED` with exactly **one** attempt, still the case after a 2-second window.
- **Why it holds:** the outbox row is the durable record. It is locked with `FOR UPDATE SKIP LOCKED` and marked published only in the same transaction that sent it. Duplicate hints are absorbed by the claim, as in scenario 1.

### 5. Control-plane restart mid-workflow

- **Invariant:** restarting the control plane loses no task and completes no task twice. Scheduling resumes from PostgreSQL.
- **Injection:**
  - A three-task chain `a → b → c` runs. Each task sleeps 1.5s.
  - While `b` is `RUNNING`, the control plane is shut down; the worker keeps running through the outage.
  - A new control plane starts on the same port against the same database.
- **Assertions:**
  - The workflow is `COMPLETED` and every task is `SUCCEEDED`.
  - Each task has exactly **one** `SUCCEEDED` attempt.
  - The execution has no unpublished outbox rows.
- **Observed in the worker logs (runs 2–4):** the worker could not report a result while the control plane was down ("could not be reported; its lease expires and it is re-queued"). It also discarded a finished attempt after losing its lease ("attempt 1 finished after losing its lease; result discarded"). The new control plane's sweeper re-queued the work, and the chain completed. Whether `b` needs a second attempt depends on how the restart time compares with the handler time. The test therefore asserts the invariant (exactly one success per task), not a specific attempt count.

### 6. Worker shutdown mid-task (Phase 6)

- **Invariant:** a worker stopped while a task is still running releases the task when its drain period runs out, so the task is retried at once instead of waiting for the lease to expire.
- **Injection:** worker A, with `flowforge.worker.shutdown-grace=200ms`, claims a task whose first attempt blocks forever. Its context is then closed normally.
- **Assertions:**
  - When `close()` returns, the task has exactly one attempt: `FAILED "worker shutting down"`, retryable.
  - Worker B then completes the workflow with output `{"attempt": 2}`.
- **Why it holds:** shutdown stops the Kafka consumer, waits for the grace period, then interrupts the task threads. An interrupted task reports a retryable failure with its fencing token before the worker exits (bounded by a 10s release timeout). If the report cannot be delivered, the lease still expires and scenario 2's recovery applies.

## Limitations

These limitations are deliberate.

- **Workers run in the test JVM**, started through `TestWorkers` as separate Spring contexts. They reach the control plane only over HTTP and Kafka, as a separate process would, but they share the JVM, so the zombie scenario's release latch is a static field.
- **"Kill" means closing the context with zero shutdown grace, not SIGKILL.** The effect on the control plane is the same: heartbeats stop and nothing is reported. A real SIGKILL would also skip the Kafka consumer's offset commit, which at worst causes another redelivery, the case scenario 1 already covers.
- **The partition is simulated at the HTTP layer** by the proxy returning 503. Packet loss, half-open TCP connections and slow networks are not modeled; the worker's connect and read timeouts bound those cases.
- **The outbox crash is simulated with a transaction rollback**, not by killing the process mid-transaction. PostgreSQL treats a dropped connection the same way: the transaction is aborted.
- **Kafka and PostgreSQL themselves are not failed.** Broker outages are covered by the publisher's bounded send timeout and rollback (`OutboxPublisher`). Database failover is out of scope for the MVP.
- **No exactly-once claim.** These tests prove at-least-once delivery with exactly one *recorded* success per task. A handler can still run more than once (scenarios 3 and 5 show this), so handlers with external side effects must be idempotent.
