# Low-Level Design

This document describes implementation details verified in the current Java modules. The high-level boundaries and flow are in [HLD.md](HLD.md); wire-level HTTP and Kafka contracts are in [API.md](API.md) and [event-contracts.md](event-contracts.md).

## Runtime and module layout

Backend services are Spring Boot applications on Java 21. Each service owns a separate PostgreSQL database and runs Flyway migrations at startup. The root Maven build contains the Java modules; the `integration` profile adds `integration-tests`.

| Module | Main implementation areas |
|---|---|
| `services/gateway-service` | Spring Cloud Gateway routes and correlation-ID filter. |
| `services/auth-service` | Bridge repository/entity, BCrypt credentials, JWT issuance and verification. |
| `services/mesh-crypto` | `PaymentInstruction`, `MeshPacket`, AES-GCM and RSA-OAEP hybrid encryption. |
| `services/ingestion-service` | Controller, authentication/rate-limit filters, fingerprint/idempotency/freshness/decryption services, JPA entities/repositories, invalid-attempt writer and status aggregation. |
| `services/settlement-service` | JDBC transaction processing, state guard, account version retry, ledger, inbox and internal evidence endpoints. |
| `services/fraud-service` | Kafka consumer, PostgreSQL inbox/risk/flag state, Redis velocity and reputation. |
| `services/notification-service` | Kafka consumer, inbox, notification history and status materialization. |
| `services/mesh-events` | Shared event configuration, outbox publisher, consumer trace, metrics and DLT replay CLI. |
| `mesh-simulator` | Demo bridge credentials, packet encryption, virtual relay hops, selectable no-bridge mode and status polling. |

## Ingestion acceptance pipeline

`PacketIngestionController` extracts the JWT bridge identity. `IngestionService` then:

1. Requires body `bridgeId` to equal the authenticated identity.
2. Computes a deterministic SHA-256 fingerprint from the logical request.
3. Claims that fingerprint using Redis `SET NX` with a configured TTL. A claimed fingerprint returns HTTP 409 before decryption.
4. Validates request timestamp against the freshness window and allowed clock skew.
5. Decodes Base64 JSON `MeshPacket`, unwraps its AES session key with the configured PKCS#8 RSA private key, and decrypts the instruction.
6. Validates the encrypted instruction's timestamp (`signedAt`), sender/receiver identifiers, amount and nonce. The timestamp is not a cryptographic signature; the authenticated JWT identifies the bridge only, and account ownership is not authenticated in this simulation.
7. Persists packet metadata and its unique sender/nonce constraint. The request's optional sender/recipient fields do not override the decrypted instruction.
8. For `PAYMENT`, inserts a `PaymentCreated` outbox row in the same transaction as the packet row.

The database unique constraints for packet hash and sender/nonce provide a second idempotency boundary if the Redis claim expires or concurrent requests race. Invalid authenticated attempts are recorded independently as `PaymentInvalid` events; the rejected attempt is not a payment row.

## Settlement transaction

`SettlementService.process` uses `TransactionTemplate` and a maximum of three attempts for optimistic account conflicts. Each attempt:

1. Inserts `eventId` into `processed_events` with `ON CONFLICT DO NOTHING`; an existing event exits without applying effects again.
2. Creates a `PENDING` payment row if absent, then guards `PENDING -> PROCESSING` and `PROCESSING -> SETTLED|FAILED` with the `PaymentStatus` transition map and conditional SQL update.
3. Calls `RiskCheckService`. The current `StubRiskCheckService` allows the payment; fraud scoring remains asynchronous.
4. Reads sender and recipient balances, validates accounts and sufficient funds, and updates rows in stable account-key order using `WHERE version = ?` predicates.
5. Writes two ledger rows (debit and credit) for a successful transfer. The database trigger rejects ledger updates/deletes.
6. Inserts `PaymentSettled` or `PaymentFailed` into the settlement outbox in the same transaction.

An account version conflict throws out of the transaction, rolling back inbox/payment/account/ledger/outbox writes before the next attempt. Missing accounts, same-account transfers, and insufficient funds become terminal failed payments without ledger rows.

## Outbox delivery and consumer retry

Each enabled outbox publisher polls up to 50 pending events per tick, selecting one row at a time with `FOR UPDATE SKIP LOCKED`. It waits for the Kafka acknowledgement and updates `published_at` in the same database transaction. A failed send rolls back the marker, leaving the event pending for a later poll.

Kafka retries are configured centrally in `mesh-events`. A listener failure gets two scheduled retry deliveries after the initial attempt. A final failure is parked on a service-specific DLT topic. Each consumer group persists a unique `eventId` inbox record and its local state change together.

## Fraud evaluation

The fraud consumer accepts `PaymentCreated`, `PaymentSettled`, `PaymentFailed`, and `PaymentInvalid`. Current rules classify by amount thresholds, sender velocity over a Redis time window, and repeated invalid attempts per bridge. A high-risk result creates one unique fraud flag/outbox event and reduces a Redis bridge reputation score with an event-ID guard. Fraud is an asynchronous observation, not a pre-settlement authorization gate.

## No-bridge simulation

When `bridgeAvailable` is false, the simulator encrypts the instruction with an ephemeral local RSA key and builds an offline path through three relays. The final relay stores the packet at TTL zero. The response uses `NO_BRIDGE`, leaves ingestion/settlement/fraud/notification stages incomplete, and includes no backend ledger. Because no packet is posted, no gateway request or authentication record is created for that run.

## Notification recording

The notification consumer accepts settled, failed, and fraud-flag events. It inserts an inbox row, a notification history row, and a payment status/count row transactionally. This records notification state inside `notification_db`; no external delivery integration is present.

## Status aggregation and observability

`GET /api/v1/packets/{id}` is authenticated and only returns a payment packet owned by the requesting bridge. The ingestion service checks its outbox marker and calls internal read endpoints on settlement, fraud, and notification, propagating a correlation header. A delayed or unavailable downstream service yields partial status so clients can poll again.

All six backend services expose `/actuator/health` and `/actuator/prometheus`. Shared metrics include payment outcomes, outbox failures and consumer failures. Structured logs include service identity and event/correlation context.

## Local integration harness

`integration-tests` starts isolated PostgreSQL, Redis and Kafka Testcontainers. It creates one database per service, launches the six packaged backend jars as separate Java processes with random ports and bounded heaps, and records per-process logs under `integration-tests/target/e2e-logs`. The harness uses real RSA-encrypted packets and exercises the gateway path, consumer effects, recovery and DLT tooling. It does not use the developer's Compose databases.
