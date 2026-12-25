# FlowForge Benchmark Report

Every number below was measured on 2026-12-26 with `tests/performance/workflow-load.js`. Each row is one 60 s run, taken after a 20 s warm-up at 5 workflows/s. These are single-laptop numbers: the load generator, both applications and the containers share one machine. Use them as a baseline for regressions, not as a capacity claim.

## Environment

| Component | Version / size |
| :--- | :--- |
| Host | Apple M2, 8 cores, 16 GB, macOS 15.4 |
| Containers | Colima VM, 2 vCPU, 4 GiB: `postgres:16-alpine`, `apache/kafka:3.8.0` (single broker, 6 dispatch partitions) |
| Control plane / worker | OpenJDK 25.0.3, one instance each, run from the built jars with `--spring.profiles.active=demo` |
| Load generator | k6 v2.4.0, same host |
| Settings | Dispatcher every 100 ms (batch 100), outbox batch 200, worker concurrency 8, Hikari pool 10 (default), bcrypt cost 10, trace sampling 100%, span export off, Prometheus scraping every 5 s |

## Workload

Each iteration submits the `bench-diamond` workflow: four `echo` tasks, `a → (b, c) → d`. One iteration costs one submit, 8 worker calls (a claim and a completion per task), and a status poll every 1 s until the execution is terminal (30 s limit). Arrivals are open-model (`constant-arrival-rate`), so a slow system receives more concurrent work instead of less.

- **End-to-end time** is the server's own `updatedAt − createdAt` of the completed execution, so the 1 s poll interval does not inflate it.
- **HTTP duration** covers the submit and poll requests seen by k6. Worker calls are not in it.

## Results

| Target rate (workflows/s) | Completed / s | Unfinished | E2E p50 | E2E p95 | E2E p99 | k6 HTTP p50 | k6 HTTP p95 | k6 HTTP p99 |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 5 | 4.93 | 0 | 328 ms | 378 ms | 395 ms | 5.8 ms | 12.7 ms | 18.0 ms |
| 10 | 9.85 | 0 | 332 ms | 392 ms | 425 ms | 4.9 ms | 9.9 ms | 15.5 ms |
| 20 | 19.68 | 0 | 342 ms | 400 ms | 422 ms | 4.4 ms | 8.5 ms | 13.4 ms |
| 40 | 39.35 | 0 | 377 ms | 621 ms | 1.18 s | 4.3 ms | 17.5 ms | 108 ms |
| 80 | 78.09 | 0 | 2.47 s | 3.87 s | 4.29 s | 6.4 ms | 22.9 ms | 54.8 ms |
| 120 | 20.88 | 3057 | 5.79 s | 23.5 s | 29.5 s | 73.7 ms | 795 ms | 1.68 s |

No submit failed in any run. At 80/s, 36 of 4800 scheduled iterations were dropped because k6 ran out of VUs. After the 120/s run, every remaining execution completed once load stopped. All 28,696 `bench-diamond` executions across these runs ended `COMPLETED`, with none failed or stuck.

## Reading the numbers

- **The latency floor of about 330 ms is the dispatcher poll.** Each of the three DAG levels waits for the next 100 ms dispatcher tick before its hint is published. Lowering `flowforge.dispatcher.interval-ms` trades idle database queries for latency.
- **Usable ceiling: about 80 workflows/s** (about 320 tasks/s and about 1440 outbox rows/s). From 80/s on, latency is queueing. At 120/s the control plane had 190 requests waiting for one of 10 Hikari connections (`hikaricp_connections_pending`), while its own process used at most 13% of the host's CPU (`process_cpu_usage`) and PostgreSQL used about 80% of its 2 vCPUs. All 8 worker task threads were parked waiting on control-plane responses. Overload then feeds itself: slower responses mean more in-flight executions polling.
- **Untested next steps:** a larger pool sized to PostgreSQL's cores, more vCPUs for the VM, or a load generator on another machine. None of these has been measured here.

## Two bottlenecks found and fixed during this phase

Both fixes are in this commit and recorded in ADR-007. The "before" numbers come from the same script and machine.

1. **bcrypt on every request.** Before the credential cache, an authenticated request took about 80 ms. At 10 workflows/s, 618 of 667 sampled running request threads were inside `BCrypt`, the control plane used 6.7 of 8 cores at about 49 requests/s, and 305 of 369 executions did not finish within 30 s (e2e p50 14.2 s). At 5/s, p95 end-to-end was 1.72 s. With the cache, a request takes about 5 ms and 10/s has p95 of 392 ms.
2. **Outbox publishing capped at one batch per tick.** Lifecycle events raised outbox volume to about 18 rows per workflow. At 120/s the backlog peaked at 6445 rows, and p95 dispatch-to-claim wait reached 13 s. With draining (up to 10 batches per tick) the peak was 159 rows at 80/s and 510 at 120/s, which moved the bottleneck to database connections.

## Reproduce

```bash
docker compose up -d                                   # PostgreSQL + Kafka
./mvnw -DskipTests package
java -jar modules/control-plane/target/control-plane-0.0.1-SNAPSHOT.jar --spring.profiles.active=demo &
java -jar modules/worker-runtime/target/worker-runtime-0.0.1-SNAPSHOT-exec.jar --spring.profiles.active=demo &
k6 run -e RATE=5 -e DURATION=20s tests/performance/workflow-load.js   # warm-up
k6 run -e RATE=20 -e DURATION=60s tests/performance/workflow-load.js
```

`BASE_URL` defaults to `http://localhost:8080`. The script publishes `bench-diamond` itself, using the demo `author` account. To watch a run live, start `docker compose --profile observability up -d` and open the "FlowForge" dashboard in Grafana at `http://localhost:3000`. Leave `FLOWFORGE_OTLP_TRACING` off for baseline numbers, because span export adds work for every request.
