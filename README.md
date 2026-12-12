# MeshPay

MeshPay is a local distributed-systems simulation for encrypted payments relayed over a virtual device-to-device mesh. A bridge authenticates through the API, submits an encrypted packet, and the backend processes it asynchronously through settlement, fraud evaluation, and notification recording.

This repository is a simulation. It is not a UPI/NPCI implementation, a bank, or a production payment service.

## Architecture

```mermaid
flowchart LR
    UI[Dashboard] --> SIM[Mesh simulator]
    SIM --> GW[Gateway :8080]
    GW --> AUTH[Auth :8081]
    GW --> ING[Ingestion :8082]
    ING --> IDB[(ingestion_db)]
    ING -->|outbox| K[Kafka]
    K --> SET[Settlement]
    K --> FRAUD[Fraud]
    SET --> SDB[(settlement_db)]
    SET -->|outbox| K
    FRAUD --> FDB[(fraud_db)]
    K --> NOTIFY[Notification]
    NOTIFY --> NDB[(notification_db)]
    AUTH --> ADB[(auth_db)]
    ING --> R[Redis]
    FRAUD --> R
```

Each service owns a separate database. Kafka carries the payment lifecycle events; outbox publishers retry unpublished database rows after broker outages. Consumers use event IDs for idempotency. The internal details are in [HLD.md](docs/HLD.md) and [LLD.md](docs/LLD.md).

## Services

| Service | Role | Port |
|---|---|---:|
| API Gateway | Auth and packet routes, correlation ID | 8080 |
| Auth | Bridge registration and JWT tokens | 8081 |
| Ingestion | Encrypted packet intake and `PaymentCreated` outbox | 8082 |
| Settlement | Account transitions, double-entry ledger, result outbox | 8083 (internal) |
| Fraud | Asynchronous risk, velocity and bridge reputation | 8084 (internal) |
| Notification | Records event-driven notification status | 8085 (internal) |
| Mesh simulator | Creates virtual mesh payments and polls status | 8086 |
| Frontend | Local lifecycle dashboard | 5173 |
| Prometheus | Metrics collection and query UI | 9090 |
| Grafana | Local dashboards | 3000 |

The backend also uses PostgreSQL, Redis, Kafka, and the shared event module. Settlement, fraud, and notification are available on the internal Compose network; callers use the gateway and status API for the normal flow.

Compose publishes host ports for local development only; all published host bindings use `127.0.0.1` so these endpoints are not exposed on other network interfaces.

## Quick start with Docker Compose

1. Copy `.env.example` to `.env` and fill in the PostgreSQL credentials, a JWT secret of at least 32 bytes, and a valid Base64 PKCS#8 RSA private key for ingestion. Keep `.env` local and do not commit it.
2. Start the stack:

   ```bash
   docker compose up -d --build
   ```

3. Open the frontend at `http://localhost:5173`. The simulator submits through the gateway and shows asynchronous status as each service records its result.

The default host ports are gateway 8080, auth 8081, ingestion 8082, PostgreSQL 5433, Redis 6379, Kafka 9092, simulator 8086, frontend 5173, Prometheus 9090, and Grafana 3000. Every published Compose host endpoint binds to `127.0.0.1`. Compose creates five PostgreSQL databases: `auth_db`, `ingestion_db`, `settlement_db`, `fraud_db`, and `notification_db`. Settlement seeds demo accounts `user-123` and `user-456`.

To check container state:

```bash
docker compose ps
```

## Local end-to-end verification

Build/package the service jars first, then run the isolated integration harness from the repository root:

```bash
mvn -Pintegration -pl integration-tests -am verify
```

The harness starts disposable PostgreSQL, Redis, and Kafka Testcontainers, then launches the packaged backend jars as separate processes using random local ports. It verifies the gateway-to-notification flow, duplicate and invalid requests, outage recovery, Kafka retry/DLT replay, event correlation, ledger evidence, and Prometheus scrapes. Results and service logs are written under `integration-tests/target/`.

The dashboard provides four demonstrations: normal settlement, no bridge in range (TTL expiry without backend submission), high-amount fraud review ($1,000, risk flagged while settlement continues), and a settlement interruption after ingestion. The interruption leaves the payment pending until you select **Resume settlement**; a two-minute safety lease owned by the settlement service also resumes it. See [failure-scenarios.md](docs/failure-scenarios.md) for the recovery checks.

The script in `infrastructure/load/ingestion.js` was run on 2026-12-13 as a bounded local k6 1.3.0 smoke load against an isolated stack (`http://host.docker.internal:18080`): four virtual users, four iterations each (16 total); all 16 acceptance checks passed, there were zero failed HTTP requests, average ingestion latency was 66.79 ms, p95 was 117.58 ms, maximum was 118.05 ms, and throughput was 19.89 requests/s. These figures are a recorded local observation; raw k6 output was not checked into the repository. This short run is not a capacity or production benchmark. See [failure-scenarios.md](docs/failure-scenarios.md) for the exact scope and limitations.

## Dashboard demo

The recorded local dashboard run completed all seven lifecycle stages for a $24.50 payment, showed three mesh hops, and displayed matching $24.50 debit and credit ledger entries. The [full-page screenshot](docs/demo/payment-lifecycle.png) and [browser recording](docs/demo/meshpay-demo.webm) are included as demo artifacts. Edge-case dashboard screenshots show [TTL expiry with no bridge](docs/demo/no-bridge.png), [high-risk fraud review](docs/demo/high-risk-fraud.png), [settlement paused with the payment pending](docs/demo/settlement-paused.png), and [settlement recovered after resume](docs/demo/settlement-recovered.png). This is a local simulation, not a real payment.

## API and event references

- [HTTP API](docs/API.md)
- [Kafka event contracts](docs/event-contracts.md)
- [High-level design](docs/HLD.md)
- [Low-level design](docs/LLD.md)
- [Failure and recovery scenarios](docs/failure-scenarios.md)
- [Resume bullets and interview notes](docs/project-notes.md)

## Verification and limitations

The current checks are functional unit, PostgreSQL/Testcontainers, and end-to-end tests plus one small k6 smoke run. A dependency vulnerability scan was not performed. There is no external banking network, multi-broker failover, real push/email delivery, production key management, or production capacity claim. See the docs above for the boundaries of what was exercised.
