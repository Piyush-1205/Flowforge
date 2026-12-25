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

`npm run build` type-checks and bundles, and `npm run lint` runs oxlint.
