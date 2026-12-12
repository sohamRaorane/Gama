# Project Notes

## Resume bullets

- Built a Java 21/Spring Boot microservice simulation for encrypted payment intake, asynchronous settlement, fraud evaluation, and notification status, with separate PostgreSQL databases per service and Kafka events.
- Implemented durable outbox publishing and inbox-based idempotency, plus a versioned ledger with append-only database enforcement and transaction rollback coverage.
- Verified nine gateway-to-notification payment flows across three independent packaged-service E2E runs with PostgreSQL, Redis, and Kafka Testcontainers. Each run also covered high-amount fraud flags, duplicate requests, service and broker outages, retry/DLT routing, corrected event replay, fraud reputation reducing a bridge bucket to two requests, and Prometheus metrics.
- Added a local lifecycle dashboard and simulator for visualizing encrypted packet relay and asynchronous payment processing.
- Added a selectable no-bridge simulation: the encrypted packet relays across offline devices until TTL zero and never reaches ingestion or settlement.
- Added dashboard demos for high-amount fraud review and a real settlement-listener pause/resume, with the internal control token limited to the local Compose network and an automatic recovery lease owned by settlement.
- Captured dashboard evidence for normal settlement ([screenshot](demo/payment-lifecycle.png), [browser recording](demo/meshpay-demo.webm)), TTL expiry with no bridge ([screenshot](demo/no-bridge.png)), high-risk fraud review ([screenshot](demo/high-risk-fraud.png)), and settlement pause/recovery ([pending](demo/settlement-paused.png), [recovered](demo/settlement-recovered.png)).

## Interview notes

- The system is a local distributed-systems simulation. It does not connect to a bank or NPCI and does not implement real UPI settlement.
- Bridge availability is selected in the simulator; there is no physical BLE/Wi-Fi device discovery. In no-bridge mode the packet remains local and expires at TTL zero without a backend payment.
- The settlement interruption control pauses the Kafka listener inside the local Compose network. Settlement owns the two-minute auto-resume lease, so simulator restarts cannot strand the listener paused. It is demo instrumentation and is not intended for a deployed payment service.
- The packet encryption flow uses application-level RSA/AES hybrid encryption. There is no trusted execution environment (TEE), Bluetooth Low Energy (BLE) mesh transport, or production key management.
- The payment lifecycle uses Kafka and PostgreSQL outboxes/inboxes. Consumers are idempotent by event ID; an outbox message can be sent more than once when the process stops after broker acknowledgement and before its database publication marker commits.
- The simulator stores active run and token state in memory for 15 minutes. Auth bridge records persist in the auth database until that database is reset; expiry does not delete the bridge row.
- Functional tests and one small local k6 smoke observation provide implementation evidence, not security certification, production capacity, or multi-broker failover evidence. No dependency vulnerability scan was performed.

## Recorded local load observation

On 2026-12-13, k6 1.3.0 ran in Docker against the isolated local stack at `http://host.docker.internal:18080`, with four virtual users and four iterations each. All 16 acceptance checks passed; there were zero failed HTTP requests. Average latency was 66.79 ms, p95 was 117.58 ms, maximum was 118.05 ms, and throughput was 19.89 requests/s. This was one bounded smoke observation; raw output was not checked in, and the result is not a production benchmark.
