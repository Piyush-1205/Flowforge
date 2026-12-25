# FlowForge Console

Read-mostly operator console for the FlowForge control plane (see `docs/adr/ADR-005-operator-console.md`).

```sh
docker compose up -d                                        # PostgreSQL on 127.0.0.1:5432
./mvnw spring-boot:run -Dspring-boot.run.profiles=demo      # control plane on :8080 with delay/chaos handlers
cd frontend && npm install && npm run dev                   # console on http://localhost:5173
```

Vite proxies `/api` to `http://localhost:8080`; set `FLOWFORGE_API_URL` to point elsewhere.

`npm run build` type-checks and bundles, and `npm run lint` runs oxlint.
