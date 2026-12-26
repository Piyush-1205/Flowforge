# FlowForge Console

Read-mostly operator console for the FlowForge control plane (see `docs/adr/ADR-005-operator-console.md`).

```sh
docker compose up -d                 # PostgreSQL on 127.0.0.1:5432, Kafka on 127.0.0.1:9092
./mvnw package -DskipTests
java -jar modules/control-plane/target/control-plane-0.0.1-SNAPSHOT.jar --spring.profiles.active=demo          # API on :8080
java -jar modules/worker-runtime/target/worker-runtime-0.0.1-SNAPSHOT-exec.jar --spring.profiles.active=demo   # second terminal; delay/chaos handlers
cd frontend && npm install && npm run dev                                                                       # http://localhost:5173
```

Sign in with a demo account: `admin`, `operator` or `author`, each with the password `flowforge-<name>` (for example `admin` / `flowforge-admin`). Actions your roles do not allow are hidden. These accounts exist only under the `demo` profile.

Vite proxies `/api` to `http://localhost:8080`; set `FLOWFORGE_API_URL` to point elsewhere.

`npm run build` type-checks and bundles, `npm run lint` runs oxlint, and `npm test` runs the Vitest suite.

The execution view and sidebar link to the observability stack (`docker compose --profile observability up -d`). Override the defaults at build time with `VITE_JAEGER_URL` (`http://localhost:16686`), `VITE_GRAFANA_URL` (`http://localhost:3000`) and `VITE_SWAGGER_URL` (`http://localhost:8080/swagger-ui.html`).

Keyboard: `⌘K` command palette, `/` search, `?` shortcut help, `g` then a letter to change page (`o` overview, `e` executions, `i` insights, `w` workflows, `f` failed tasks, `a` audit log), and `j`/`k`/`Enter` to move through and open table rows.
