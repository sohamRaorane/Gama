<div align="center">

<pre>
 __  __           _     ____
|  \/  | ___  ___| |__ |  _ \ __ _ _   _
| |\/| |/ _ \/ __| '_ \| |_) / _` | | | |
| |  | |  __/\__ \ | | |  __/ (_| | |_| |
|_|  |_|\___||___/_| |_|_|   \__,_|\__, |
                                   |___/
</pre>

# MeshPay

**An encrypted payment journey from an offline mesh to an asynchronous backend.**

Virtual devices relay the packet. A bridge brings it online. Independent services settle it, assess risk, and record the outcome.

![Java 21](https://img.shields.io/badge/Java-21-ED8B00?style=flat-square)
![Spring Boot](https://img.shields.io/badge/Spring_Boot-3.5-6DB33F?style=flat-square)
![Kafka](https://img.shields.io/badge/Apache_Kafka-events-231F20?style=flat-square)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-service_databases-4169E1?style=flat-square)
![Redis](https://img.shields.io/badge/Redis-velocity_%26_reputation-DC382D?style=flat-square)
![React](https://img.shields.io/badge/React-dashboard-149ECA?style=flat-square)
![Docker Compose](https://img.shields.io/badge/Docker-Compose-2496ED?style=flat-square)

[Walkthrough](docs/demo/meshpay-demo.webm) · [Try the scenarios](#try-the-scenarios) · [Architecture](#architecture) · [Run locally](#run-locally) · [Engineering details](#engineering-details)

</div>

![MeshPay dashboard showing a settled payment, its mesh route, service lifecycle, and ledger](docs/demo/payment-lifecycle.png)

## What is MeshPay?

MeshPay is a distributed systems project that follows a payment across two environments: an offline virtual mesh and an online service backend. The sender encrypts an instruction, nearby virtual devices relay the packet with a decreasing hop limit, and a bridge submits it through an authenticated gateway.

After acceptance, Kafka carries the payment through settlement, fraud evaluation, and notification recording. The dashboard shows the measured route, service progress, risk, bridge reputation, and debit/credit ledger entries. It also demonstrates what happens when no bridge is found or settlement is interrupted.

The engineering focus is the behavior around failures: persisting an event before publishing it, rejecting duplicate packets, rolling back a partial settlement, recovering after an outage, and replaying an event parked on a dead-letter topic.

**Scope:** this is a local payment simulation using virtual devices and seeded accounts. There is no bank or UPI/NPCI connection, physical BLE/Wi-Fi discovery, or external notification delivery.

## Try the scenarios

Choose the nearby bridge and payment scenario in the dashboard, then select **Run payment simulation**. The default accounts are `user-123` and `user-456`.

| Scenario | What you see | What happens underneath |
|---|---|---|
| Normal settlement | Seven completed stages, `SETTLED`, and two ledger entries | The encrypted packet reaches ingestion; settlement updates both accounts and emits the result. |
| No bridge in range | `NO BRIDGE`, TTL `3 → 2 → 1 → 0`, and incomplete downstream stages | The packet stays in the offline mesh. No backend payment is submitted. |
| High amount fraud review | A $1,000 payment with `HIGH` risk and reduced bridge reputation | Fraud records a high-amount flag asynchronously. Settlement can still complete. |
| Settlement interrupted | `PENDING`, an explanation, and a **Resume settlement** button | The settlement consumer pauses before submission. Manual resume continues processing; a settlement-owned lease also resumes the listener after two minutes. |

<details>
<summary><strong>View edge-case screenshots</strong></summary>

### No bridge: the packet expires offline

![No bridge found, TTL exhausted, and no payment submitted](docs/demo/no-bridge.png)

### High amount: fraud risk is visible

![A settled $1,000 payment with HIGH fraud risk](docs/demo/high-risk-fraud.png)

### Interrupted settlement: pending until recovery

![An accepted payment waiting for settlement to resume](docs/demo/settlement-paused.png)

### Recovered settlement

![The payment completes after settlement resumes](docs/demo/settlement-recovered.png)

[Automatic recovery screenshot](docs/demo/settlement-auto-recovered.png) · [Normal payment recording](docs/demo/meshpay-demo.webm)

</details>

## Architecture

```mermaid
flowchart TB
    UI[React dashboard] --> SIM[Mesh simulator]
    SIM --> MESH[Sender → relay → relay → bridge]
    MESH --> GW[API gateway]
    GW --> AUTH[Auth]
    AUTH --> ADB[(auth_db)]
    GW --> ING[Ingestion]
    ING --> IDB[(ingestion_db + outbox)]
    ING --> REDIS[(Redis)]
    ING -->|Publish durable events| K[Kafka]
    K --> SET[Settlement]
    SET --> SDB[(settlement_db + ledger + outbox)]
    SET -->|Publish settlement result| K
    K --> FRAUD[Fraud]
    FRAUD --> FDB[(fraud_db + outbox)]
    FRAUD --> REDIS
    FRAUD -->|Publish risk flags| K
    K --> NOTIFY[Notification]
    NOTIFY --> NDB[(notification_db)]
```

Each backend service runs as its own process and owns its database. Local Compose provisions five databases inside one PostgreSQL container. Services exchange Kafka events and use internal HTTP endpoints for status reads; they do not read each other's databases.

The dashboard polls the simulator, which requests aggregated status through the gateway. Ingestion combines its acceptance evidence with settlement, fraud, and notification status so partial progress remains visible while downstream work is pending.

### Payment lifecycle

```mermaid
sequenceDiagram
    participant Mesh as Sender / relays / bridge
    participant API as Gateway + ingestion
    participant DB as Ingestion database
    participant Kafka
    participant Settlement
    participant Fraud
    participant Notification

    Mesh->>API: Authenticated encrypted packet
    API->>API: Validate, deduplicate, decrypt
    API->>DB: Commit packet + creation outbox
    API-->>Mesh: Accepted
    DB->>Kafka: Outbox publisher sends payment.created
    Kafka->>Settlement: Consume creation event
    Settlement->>Settlement: Commit inbox + balances + ledger + result outbox
    Settlement->>Kafka: Publish payment.settled / payment.failed
    Kafka->>Fraud: Evaluate creation / outcome / invalid attempts
    Fraud->>Kafka: Publish fraud flag when rules trigger
    Kafka->>Notification: Record outcome and risk notifications
```

Fraud evaluation runs asynchronously. Settlement currently uses a permissive risk hook, so a `HIGH` fraud result is an observation rather than a settlement veto. Notification records are persisted locally.

[High-level design](docs/HLD.md) · [Low-level design](docs/LLD.md) · [Event contracts](docs/event-contracts.md)

## Features

### Encrypted mesh relay

Payment instructions use AES-256-GCM with an RSA-OAEP wrapped session key. Virtual devices store and relay the encrypted packet while decrementing its TTL. A bridge flushes the packet to the gateway; the no-bridge scenario demonstrates TTL exhaustion without backend submission.

### Authenticated, idempotent ingestion

Bridge registration stores BCrypt credential hashes and login issues JWTs. Ingestion checks the authenticated bridge identity, timestamps, decrypted instruction, and nonce. Redis fingerprint claims reject duplicate requests early; PostgreSQL packet-hash and sender/nonce constraints provide durable protection. Accepted payment packets and their creation outbox rows commit in one transaction.

### Transactional settlement

Settlement records the consumed event, payment transition, account updates, debit/credit entries, and result outbox in one transaction. Account updates use version predicates and bounded retries for optimistic conflicts. Missing accounts, same-account transfers, and insufficient funds produce failed payments without ledger entries. A database trigger rejects ledger updates and deletes.

### Fraud and bridge reputation

The fraud service evaluates amount, sender velocity, and repeated invalid submissions. Risk flags reduce the bridge's Redis reputation. At a score of 70 or lower, ingestion clamps the bridge's request bucket; repeated invalid traffic can therefore affect subsequent acceptance. Fraud state and emitted flags are persisted in its own database.

### Recovery and observability

Outbox publishers retry events after Kafka recovers. Consumers use event IDs and a transactional inbox to avoid repeating database effects. Listener failures receive two delayed retries before moving to a service-specific dead-letter topic. A replay CLI can resend a selected DLT record with an optional corrected payload.

Structured logs carry correlation and event identifiers. The six backend services expose health and Prometheus endpoints, and Compose includes Prometheus and a provisioned Grafana dashboard.

## Stack

| Layer | Technology | Purpose |
|---|---|---|
| Backend | Java 21, Spring Boot | Independently running application services |
| Gateway | Spring Cloud Gateway | Auth/packet routing and correlation IDs |
| Persistence | PostgreSQL, JPA/JDBC, Flyway | Service-owned data, migrations, transactions, ledger |
| Messaging | Apache Kafka, Spring Kafka | Lifecycle events, delayed retries, dead-letter topics |
| Fast state | Redis | Fingerprint claims, velocity counters, rate limits, reputation |
| Cryptography | Java Cryptography Architecture | AES-GCM instruction encryption and RSA-OAEP key wrapping |
| Dashboard | React 18, Vite, Lucide | Interactive simulation and lifecycle evidence |
| Runtime | Docker Compose | Local services and infrastructure |
| Observability | Actuator, Prometheus, Grafana | Health, metrics, and dashboards |
| Verification | JUnit, Testcontainers, k6 | Unit/database checks, isolated service integration, smoke load |

## Design decisions

**Keep data and event intent in the same transaction.** Publishing directly after a database write leaves a gap if the process exits between the two operations. The outbox records both together, and a publisher sends pending rows later. Delivery can repeat after an acknowledgement/commit gap, so consumers deduplicate by event ID.

**Use Redis for early checks and PostgreSQL for durable uniqueness.** Redis avoids spending decryption and database work on obvious duplicates. Packet-hash and sender/nonce constraints still protect accepted payments when a cache claim expires or concurrent requests race.

**Make settlement one transaction.** A failure halfway through must not leave one changed balance or a single ledger entry. Inbox, payment, balances, ledger, and result outbox roll back together. Optimistic account conflicts retry the whole transaction.

**Keep risk and settlement behavior explicit.** Fraud is asynchronous in this version. The dashboard shows a high-risk payment and its settlement outcome independently, making the current policy visible.

**Let settlement own its pause timeout.** The demo can disappear or restart while a listener is paused. A lease inside settlement resumes that listener independently, and authenticated status polling clears the dashboard's paused state after automatic recovery.

## Project structure

```text
GamaGoat/
├── frontend/                    # React lifecycle dashboard
├── mesh-simulator/              # Virtual devices, relay path, scenario API
├── services/
│   ├── auth-service/            # Bridge credentials and JWTs
│   ├── gateway-service/         # HTTP routing and correlation IDs
│   ├── ingestion-service/       # Packet validation, decryption, acceptance
│   ├── settlement-service/      # Accounts, ledger, payment transitions
│   ├── fraud-service/           # Risk rules and bridge reputation
│   ├── notification-service/    # Notification history and status
│   ├── mesh-crypto/             # Shared packet models and encryption
│   └── mesh-events/             # Outbox, Kafka configuration, DLT replay
├── integration-tests/           # Packaged-service Testcontainers harness
├── infrastructure/
│   ├── postgres/               # Database initialization
│   ├── monitoring/             # Prometheus and Grafana configuration
│   └── load/                   # k6 ingestion smoke profile
├── docs/                        # API, design, recovery notes, demo media
├── docker-compose.yml
└── pom.xml                      # Maven reactor
```

## Run locally

Docker with Compose is required for the full stack. Java 21 and Maven are required for host builds and integration checks; Node.js/npm are needed when running the frontend outside Docker.

```bash
git clone https://github.com/sohamRaorane/Gama.git
cd Gama
cp .env.example .env
```

On PowerShell, use `Copy-Item .env.example .env` for the last step. Fill in the following values before starting:

| Variable | Value to provide |
|---|---|
| `POSTGRES_USER`, `POSTGRES_PASSWORD`, `POSTGRES_DB` | Local PostgreSQL credentials and initial database |
| `POSTGRES_HOST_PORT` | Host port; defaults in the example to `5433` |
| `JWT_SECRET` | Random shared secret of at least 32 bytes |
| `MESH_CRYPTO_PRIVATE_KEY` | Base64-encoded DER PKCS#8 RSA private key for ingestion |
| `SIMULATION_CONTROL_TOKEN` | Random shared token for local settlement demo controls |
| `SIMULATION_CONTROL_PAUSE_LIMIT` | Pause lease duration; `PT2M` means two minutes |

Keep `.env` local. To generate the RSA value with OpenSSL, create a temporary private key, encode it, and paste the single-line output into `MESH_CRYPTO_PRIVATE_KEY`:

```bash
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out meshpay-private.pem
openssl pkcs8 -topk8 -nocrypt -in meshpay-private.pem -outform DER -out meshpay-private.der
openssl base64 -A -in meshpay-private.der
```

Remove the temporary key files after configuring your local environment and keep them out of version control.

```bash
docker compose up -d --build
docker compose ps
```

Open the dashboard at **http://localhost:5173**. Settlement seeds `user-123` and `user-456`; the form starts with those accounts and a $24.50 payment.

### Local endpoints

| Component | Default address / port |
|---|---|
| Dashboard | http://localhost:5173 |
| Simulator | http://localhost:8086 |
| Gateway | http://localhost:8080 |
| Auth / ingestion | `8081` / `8082` |
| Settlement / fraud / notification | `8083` / `8084` / `8085`, internal Compose network |
| PostgreSQL / Redis / Kafka | `5433` / `6379` / `9092` |
| Prometheus | http://localhost:9090 |
| Grafana | http://localhost:3000 |

Published Compose endpoints bind to `127.0.0.1`. The settlement pause/resume/status controls stay inside the Compose network and require the shared demo token.

## Verification

From the repository root, package the Java services before running the integration harness:

```bash
mvn -B -ntp package
mvn -B -ntp -Pintegration -pl integration-tests -am verify
```

The harness starts disposable PostgreSQL, Redis, and Kafka containers and launches the packaged backend JARs as separate processes on random local ports. It uses its own service databases. Logs and scrubbed results are written under `integration-tests/target/`.

| Area | Exercised behavior |
|---|---|
| Payment lifecycle | Gateway acceptance through settlement, fraud, notification, and ledger evidence |
| Rejection | Duplicate packets, malformed encrypted content, and reputation-based rate limits |
| Outages | Redis fail-closed behavior, Kafka outbox recovery, and settlement restart |
| Event recovery | Delayed retries, dead-letter routing, corrected replay, and inbox idempotency |
| Settlement integrity | Transaction rollback, concurrent account updates, and ledger mutation rejection |
| Live dashboard | Normal payment, no bridge, high-risk amount, manual resume, automatic resume |
| Observability | Prometheus scrapes and event/correlation evidence |

The latest implementation checks passed across all 10 root Maven modules, the isolated integration harness, the frontend production build, and the live browser scenario checks.

A bounded local k6 smoke run on **2026-12-13** used four virtual users and 16 total packets: all acceptance checks passed, with zero failed HTTP requests, 66.79 ms average ingestion latency, and 117.58 ms p95. These are local smoke observations; raw load output was not checked in. [Scope and reproduction details](docs/failure-scenarios.md#local-k6-smoke-load-observation).

## Engineering details

Useful starting points for a code walkthrough:

- [Ingestion acceptance pipeline](docs/LLD.md#ingestion-acceptance-pipeline): bridge identity, decryption, fingerprint claims, and durable nonce uniqueness.
- [Settlement transaction](docs/LLD.md#settlement-transaction): atomic balance changes, guarded states, and ledger writes.
- [Failure and recovery scenarios](docs/failure-scenarios.md): implemented behavior and the evidence for each case.
- [HTTP API](docs/API.md): authentication, packet submission, status reads, and simulator controls.
- [Kafka event contracts](docs/event-contracts.md): event envelopes, topics, and consumer responsibilities.
- [Project notes](docs/project-notes.md): implementation notes and interview walkthrough material.

## Current boundaries

The mesh uses virtual relay objects, and TTL is a hop limit. Bridge JWTs authenticate the uploader; sender account ownership and digital sender signatures are not implemented. Fraud scoring observes events asynchronously, and the settlement risk hook currently allows payments. Notification delivery is recorded in PostgreSQL without an external provider.

Local infrastructure uses a single PostgreSQL server and Kafka broker. Production key management, multi-broker failover, external banking integration, and production capacity qualification remain outside the implemented scope. The recorded evidence covers functional tests and a bounded smoke load; a dependency vulnerability scan has not been performed.
