# Failure Scenarios and Verification

This page records implemented recovery behavior and the functional checks run against the current repository. It is not a production resilience certification. The Testcontainers harness uses isolated PostgreSQL, Redis and Kafka and launches the packaged backend jars as separate processes.

## Implemented behavior

| Failure or duplicate | Implemented behavior | Verification |
|---|---|---|
| Repeat the same encrypted packet | Redis fingerprint claim rejects it with 409 before decrypt; PostgreSQL packet hash and sender/nonce unique constraints provide durable protection. | E2E harness re-posts the same body and observes 409. |
| Invalid or undecryptable packet | Ingestion returns a 400 category; an authenticated invalid attempt is recorded as a `PaymentInvalid` event when applicable. No payment row is accepted. | E2E harness sends malformed encrypted content and observes 400. |
| No bridge device in range | The offline mesh relays the encrypted packet until TTL reaches zero. No gateway submission or backend payment record is created. | Simulator unit test checks TTL 3→0 and `NO_BRIDGE`; dashboard mode shows the expired route and incomplete downstream stages. |
| High-amount payment | Fraud marks an amount at or above the configured threshold as `HIGH` and emits a fraud flag asynchronously. Settlement continues independently of this risk observation. | E2E harness settles a $1,000 payment and verifies the persisted `HIGH_AMOUNT` fraud reason. |
| Settlement interrupted after ingestion | The demo pauses the settlement `payment.created` listener after ingestion accepts and publishes the packet. The payment stays pending until the operator resumes the listener; a lease owned by settlement resumes it after two minutes, even if the simulator exits. Settlement restarts with its listener active. | Dashboard scenario control pauses settlement, then the Resume button unpauses it and the lifecycle polling observes settlement and downstream completion. E2E also stops and restarts the settlement process. |
| Redis unavailable at ingestion | Rate limiter fails closed and returns 429 before packet/outbox persistence. | Harness pauses Redis, confirms 429 and unchanged packet/outbox counts, then unpauses it. |
| Repeated authenticated invalid submissions | Fraud counts invalid attempts, emits `FraudFlagged` events, decrements the bridge's Redis reputation, and the ingestion limiter clamps that bridge's bucket when score reaches 70 or lower. | Harness waits for the malformed-attempt event, drives the score to 70, checks three DB flags and the Redis score, then observes two accepted burst attempts followed by 429. |
| Kafka unavailable to an outbox publisher | The event remains unpublished in PostgreSQL; publisher retries after broker recovery. | Harness pauses Kafka, observes the durable pending ingestion outbox row, unpauses Kafka, then observes publish and settlement. |
| Settlement process unavailable after ingestion | Ingestion persists and may publish the creation event while settlement is stopped; the payment remains pending until settlement restarts. | Harness stops settlement, verifies the payment is still pending and its ingestion outbox row exists, starts settlement again, then observes final settlement. |
| Consumer event delivered more than once | `processed_events` inbox and transaction-scoped state writes make repeated event IDs no-ops. Outbox sends may be repeated if the service stops after broker ack but before DB marker commit. | Unit/PostgreSQL coverage checks idempotency; E2E sends duplicate keyed event records and checks stable partition routing. |
| Consumer repeatedly fails | Original attempt plus two retries are configured with 1s and 2s delays; failures then park on a service-specific DLT topic. | Harness submits a known-invalid event and observes settlement retry-0, retry-1, and DLT records. |
| Corrected event parked on a DLT | Operator selects the exact DLT partition/offset and replays it to the matching original topic. Optional replacement JSON supports a corrected body while keeping the parked Kafka key. Consumer inbox prevents repeated business effects for an already processed event ID. | Harness replays a corrected `PaymentCreated` with the same key/event ID, then verifies one processed inbox row, two ledger entries, published result event, fraud status, and notification status. |
| Mid-transaction settlement failure | JDBC transaction rolls back inbox, payment, balances, ledger, and settlement outbox together. | Settlement's PostgreSQL Testcontainers suite forces an outbox write failure and verifies rollback. |
| Concurrent account settlement | Account updates use version predicates; an optimistic conflict rolls the transaction back and the entire event is retried. | PostgreSQL Testcontainers suite runs concurrent settlements and checks balances/ledger. |
| Ledger mutation | Database trigger rejects ledger update/delete operations. | PostgreSQL Testcontainers suite verifies both mutations are rejected. |

## DLT replay procedure

The CLI accepts Kafka bootstrap address, DLT topic, partition, offset, and optionally a path to corrected envelope JSON. The topic name is validated against supported MeshPay topic/consumer pairs.

```text
java -cp <mesh-events-and-Kafka-runtime-classpath> \
  com.meshpay.events.ReplayDeadLetter \
  localhost:9092 payment.created-settlement-service-dlt 0 12 corrected-event.json
```

Without the final file argument, the original parked value is replayed. A replacement payload should retain the original event ID if the goal is to resume a previously failing event. Replay does not change the consumer group's offsets; it writes a fresh message to the original topic. The operator must correct the cause before replay, and the resulting processing should be checked through service status/ledger evidence.

## End-to-end results

Three independent invocations of the end-to-end suite passed against service JARs freshly produced by the root reactor. Each invocation verified three successful gateway-to-notification payments, a persisted high-amount fraud flag, duplicate rejection, invalid payload rejection, Redis fail-closed behavior, Kafka and settlement recovery, retry/DLT routing, corrected replay, event correlation propagation, ledger evidence, Prometheus endpoints, and the isolated bridge reputation/rate-limit chain. This is nine primary lifecycle flows across the three runs. The no-bridge simulation is covered by its simulator unit test and live dashboard scenario. Each invocation writes scrubbed details and per-process logs under `integration-tests/target/`; those run files are build artifacts and are not checked in.

The Compose stack binds every published host port to `127.0.0.1` for local development, including PostgreSQL, Redis, Kafka, auth, gateway, ingestion, simulator, frontend, Prometheus (9090), and Grafana (3000). These bindings are not intended as externally reachable service endpoints.

Run the suite from the repository root:

```powershell
mvn -Pintegration -pl integration-tests -am verify
```

The harness requires Docker access and packaged backend jars in each service's `target` directory. It does not use Compose service databases.

## Local k6 smoke-load observation

On 2026-12-13, k6 1.3.0 ran in Docker against an isolated local stack at `http://host.docker.internal:18080`. The bounded ingestion smoke profile in `infrastructure/load/ingestion.js` uses four virtual users and four iterations per user (16 packets total). The recorded run passed all 16 acceptance checks with 0 failed HTTP requests; average ingestion latency was 66.79 ms, p95 was 117.58 ms, max was 118.05 ms, and request rate was 19.89/s. Raw k6 output was not checked in.

This single short run is a functional smoke load only. It does not establish capacity, sustained throughput, tail latency under production load, or production readiness. Test it with the documented isolated stack and k6 image:

```bash
docker run --rm -v "$PWD/infrastructure/load:/scripts:ro" \
  -e MESHPAY_URI=http://host.docker.internal:18080 \
  grafana/k6:1.3.0 run --quiet /scripts/ingestion.js
```

The API URI should point to the isolated gateway/stack under test.

## Verification limits

The current evidence is functional testing plus one bounded local k6 smoke run. A dependency vulnerability scan was not performed. The test suite does not validate multi-broker failover, external notification delivery, real bank integration, key rotation, or production capacity.
