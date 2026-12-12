# Project Notes

## Resume bullets

- Built a Java 21/Spring Boot microservice simulation for encrypted payment intake, asynchronous settlement, fraud evaluation, and notification status, with separate PostgreSQL databases per service and Kafka events.
- Implemented durable outbox publishing and inbox-based idempotency, plus a versioned ledger with append-only database enforcement and transaction rollback coverage.
- Verified nine gateway-to-notification payment flows across three independent packaged-service E2E runs with PostgreSQL, Redis, and Kafka Testcontainers. Each run also covered duplicate requests, service and broker outages, retry/DLT routing, corrected event replay, fraud reputation reducing a bridge bucket to two requests, and Prometheus metrics.
- Added a local lifecycle dashboard and simulator for visualizing encrypted packet relay and asynchronous payment processing.
- Captured a local dashboard demo showing all seven stages, three mesh hops, and $24.50 debit and credit entries: [screenshot](demo/payment-lifecycle.png), [browser recording](demo/meshpay-demo.webm).

## Interview notes

- The system is a local distributed-systems simulation. It does not connect to a bank or NPCI and does not implement real UPI settlement.
- The packet encryption flow uses application-level RSA/AES hybrid encryption. There is no trusted execution environment (TEE), Bluetooth Low Energy (BLE) mesh transport, or production key management.
- The payment lifecycle uses Kafka and PostgreSQL outboxes/inboxes. Consumers are idempotent by event ID; an outbox message can be sent more than once when the process stops after broker acknowledgement and before its database publication marker commits.
- The simulator stores active run and token state in memory for 15 minutes. Auth bridge records persist in the auth database until that database is reset; expiry does not delete the bridge row.
- Functional tests and one small local k6 smoke observation provide implementation evidence, not security certification, production capacity, or multi-broker failover evidence. No dependency vulnerability scan was performed.

## Recorded local load observation

On 2026-12-13, k6 1.3.0 ran in Docker against the isolated local stack at `http://host.docker.internal:18080`, with four virtual users and four iterations each. All 16 acceptance checks passed; there were zero failed HTTP requests. Average latency was 66.79 ms, p95 was 117.58 ms, maximum was 118.05 ms, and throughput was 19.89 requests/s. This was one bounded smoke observation; raw output was not checked in, and the result is not a production benchmark.
