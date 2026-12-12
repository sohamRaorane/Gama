# High-Level Design

## Purpose and scope

MeshPay is a local distributed-systems simulation of an offline payment mesh. A simulated sender encrypts a payment instruction, relays it through virtual devices to a bridge, and sends it through the API gateway. The backend authenticates the bridge, accepts and decrypts the packet, settles the payment, evaluates fraud signals, and records a notification.

This describes the code currently in the repository. It is not a UPI/NPCI integration, banking service, or production deployment design.

## System view

```mermaid
flowchart LR
    UI[Web dashboard] --> SIM[Mesh simulator :8086]
    SIM --> GW[API gateway :8080]
    GW --> AUTH[Auth service :8081]
    GW --> ING[Ingestion service :8082]
    AUTH --> AUTHDB[(auth_db)]
    ING --> INGDB[(ingestion_db)]
    ING --> REDIS[(Redis)]
    ING -->|outbox publisher| K[Kafka]
    K --> SET[Settlement service]
    K --> FRAUD[Fraud service]
    K --> NOTIFY[Notification service]
    SET --> SETDB[(settlement_db)]
    SET -->|outbox publisher| K
    FRAUD --> FDB[(fraud_db)]
    FRAUD --> REDIS
    FRAUD -->|outbox publisher, risk flags| K
    NOTIFY --> NDB[(notification_db)]
    ING -. status aggregation over HTTP .-> SET
    ING -. status aggregation over HTTP .-> FRAUD
    ING -. status aggregation over HTTP .-> NOTIFY
```

All services run as separate Spring Boot processes/containers and own their schema in separate PostgreSQL databases. Kafka carries asynchronous events. The gateway is the public HTTP entry point for auth and packet APIs; the simulator and frontend are local demo components.

## Service boundaries

| Component | Owns | Main responsibility |
|---|---|---|
| Gateway | No application database | Routes auth and packet requests, validates or creates `X-Correlation-ID`, returns it on the response. |
| Auth service | `auth_db` | Registers bridge credentials, stores BCrypt hashes, issues and validates bridge JWTs. |
| Ingestion service | `ingestion_db` | Authenticated packet intake, packet identity/freshness checks, RSA/AES decryption, nonce and fingerprint idempotency, atomic packet plus outbox persistence. |
| Settlement service | `settlement_db` | Idempotent payment transitions, optimistic balance updates, balanced append-only ledger, settlement result outbox. |
| Fraud service | `fraud_db` and Redis keys | Consumes payment events, evaluates amount/velocity/repeated-invalid rules, records risk and flags, updates bridge reputation. |
| Notification service | `notification_db` | Consumes settled/failed/fraud events and records notification status. It does not call an external push or email provider. |
| Mesh simulator | In-memory runs | Creates a virtual mesh path, encrypts instructions, submits through the gateway, and polls status. |
| Frontend | Browser state | Presents the local simulator and payment lifecycle. |

## Payment flow

1. The simulator registers a demo bridge and obtains a JWT from the gateway's auth route. The generated secret is discarded after login; the simulator's in-memory run/token state expires after 15 minutes, while Auth keeps the bridge row until its database is reset.
2. The simulator retrieves the ingestion service's RSA public key, encrypts a `PaymentInstruction`, and relays a `MeshPacket` through virtual sender/relay/bridge objects.
3. The bridge submits the Base64-encoded JSON packet to `POST /api/v1/packets` with a bearer token and correlation ID.
4. Ingestion validates the bridge identity and request time, claims the packet fingerprint in Redis, decrypts the instruction, checks its timestamp and nonce, and writes the packet and `PaymentCreated` outbox record in one database transaction. `signedAt` is a timestamp field, not a digital sender signature; only the bridge upload identity is authenticated, and account ownership is not checked.
5. The shared outbox publisher sends pending events to Kafka with the packet ID as key, then marks the row published after the broker acknowledges it.
6. Settlement consumes `PaymentCreated`, deduplicates by `eventId`, checks the risk hook and account balances, updates accounts with version predicates, inserts debit and credit ledger rows, transitions status, and creates a `PaymentSettled` or `PaymentFailed` outbox event in one transaction.
7. Fraud consumes creation and settlement events. It records risk, velocity and invalid-attempt state, and emits `FraudFlagged` for a high-risk result. Fraud evaluation is asynchronous and does not block the settlement transaction; settlement's current risk hook is a permissive stub.
8. Notification consumes settlement and fraud events and records database notification/status rows. No external notification is sent.
9. An authenticated bridge can poll `GET /api/v1/packets/{id}` through the gateway for event, settlement, fraud and notification evidence.

The simulator also supports a no-bridge run. It uses a local ephemeral RSA key to encrypt the packet, relays it across offline sender/relay devices, and records the last relay at TTL zero. That scenario does not contact the gateway and creates no backend payment or fraud record. Bridge presence is a simulator choice; physical BLE/Wi-Fi device discovery is not implemented.

## Reliability and observability

- Ingestion, settlement, and fraud use a database outbox. Notification records consumed events in its database but has no outbox.
- Consumers use a `processed_events` inbox and unique event IDs so repeated delivery does not repeat database effects.
- Kafka listener failures get the original attempt plus two retry attempts, with 1-second then 2-second backoff. Retry and dead-letter topics are service-specific.
- DLT handlers are not auto-started. `com.meshpay.events.ReplayDeadLetter` replays one selected partition/offset to the original topic, optionally using a corrected payload file while retaining the message key.
- Logs are structured and include service identity and correlation data. Prometheus scrapes are exposed at `/actuator/prometheus` on the six backend services.
- Ingestion's Redis rate limiter fails closed with HTTP 429 when Redis is unavailable. Redis idempotency claims are separate from the PostgreSQL unique constraints that protect packet fingerprints/nonces.

## Data ownership

The local Compose stack provisions one PostgreSQL container with five service databases: `auth_db`, `ingestion_db`, `settlement_db`, `fraud_db`, and `notification_db`. Services communicate through Kafka or the ingestion status aggregator's internal HTTP calls; no service reads another service's database.

## Runtime ports

| Component | Port |
|---|---:|
| Gateway | 8080 |
| Auth | 8081 |
| Ingestion | 8082 |
| Settlement | 8083 (container network) |
| Fraud | 8084 (container network) |
| Notification | 8085 (container network) |
| Simulator | 8086 |
| Frontend | 5173 on host by default |
| PostgreSQL / Redis / Kafka | 5433 / 6379 / 9092 on host by default |

## Explicit limitations

The Compose stack is a local simulation. It uses a single Kafka broker and PostgreSQL server; it has no replicated cluster, bank network, real account provider, production key management, external notification gateway, or business-grade fraud model. Settlement seeds `user-123` and `user-456` for demo use. Functional end-to-end coverage is in `integration-tests`; it does not replace a dependency vulnerability scan or production load qualification.
