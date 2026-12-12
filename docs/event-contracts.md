# Kafka Event Contracts

This document follows the event shapes currently produced and consumed in the repository. All timestamps use ISO-8601 UTC. JSON envelope fields are camelCase.

## Common envelope

```json
{
  "eventId": "b1e74869-e63b-4df8-a4ef-6fc628f17da0",
  "eventType": "PaymentCreated",
  "eventVersion": 1,
  "occurredAt": "2026-12-12T18:25:00Z",
  "correlationId": "e2e-request-id",
  "causationId": null,
  "source": "ingestion-service",
  "payload": {}
}
```

`eventId` is the consumer inbox identity. `eventType` and `eventVersion` select the payload contract. `correlationId` traces the originating request. `causationId` is the direct event cause where available. `source` is the producing service. Outbox publishers use the aggregate ID as the Kafka record key; for payment events this is the payment/packet UUID.

## Implemented event types

### `PaymentCreated` — topic `payment.created`

Produced by ingestion after the packet row and outbox row commit in the same transaction. Settlement and fraud consume it.

```json
{
  "eventId": "b1e74869-e63b-4df8-a4ef-6fc628f17da0",
  "eventType": "PaymentCreated",
  "eventVersion": 1,
  "occurredAt": "2026-12-12T18:25:00Z",
  "correlationId": "e2e-request-id",
  "causationId": null,
  "source": "ingestion-service",
  "payload": {
    "packetId": "7d126a18-fd80-437c-bcaf-dbe7af40f6de",
    "packetHash": "sha256-hex-digest",
    "encryptedPayload": "base64-encoded-mesh-packet",
    "bridgeId": "bridge-123",
    "type": "PAYMENT",
    "timestamp": "2026-12-12T18:24:59Z",
    "senderId": "user-123",
    "recipientId": "user-456",
    "amountMinor": 1250,
    "nonce": "instruction-nonce",
    "signedAt": "2026-12-12T18:24:58Z"
  }
}
```

Settlement treats `payload.packetId` as `paymentId`. `amountMinor` is an integer amount in minor units. Sender and recipient are taken from the decrypted payment instruction.

### `PaymentSettled` and `PaymentFailed` — topics `payment.settled`, `payment.failed`

Produced by settlement after the payment transition, balance writes, ledger evidence, and outbox insert commit together. Fraud and notification consume these topics.

```json
{
  "eventId": "9aaf6f31-7804-4cd2-a0e3-488ca6d86057",
  "eventType": "PaymentSettled",
  "eventVersion": 1,
  "occurredAt": "2026-12-12T18:25:01Z",
  "correlationId": "e2e-request-id",
  "causationId": "b1e74869-e63b-4df8-a4ef-6fc628f17da0",
  "source": "settlement-service",
  "payload": {
    "paymentId": "7d126a18-fd80-437c-bcaf-dbe7af40f6de",
    "senderId": "user-123",
    "recipientId": "user-456",
    "bridgeId": "bridge-123",
    "amountMinor": 1250,
    "status": "SETTLED"
  }
}
```

`PaymentFailed` uses the same fields and `status: "FAILED"`. A failed payment does not create ledger entries.

### `PaymentInvalid` — topic `payment.invalid`

Produced by ingestion's invalid-attempt recorder for authenticated requests rejected as invalid. It includes a generated attempt ID under `payload.paymentId`, `bridgeId`, and a `reason`. It is an invalid attempt identifier, not a persisted payment row. Fraud consumes it to update the bridge invalid-attempt count.

### `FraudFlagged` — topic `fraud.flagged`

Produced by fraud for a high-risk outcome. Notification consumes this event. The payload contains `paymentId`, `bridgeId`, `senderId`, `amountMinor`, `risk`, and a list of `reasons`. Fraud uses the source payment event as the cause and preserves its correlation ID.

## Topics and consumer groups

| Topic | Producer | Consumers |
|---|---|---|
| `payment.created` | ingestion outbox | `meshpay-settlement`, `meshpay-fraud-v1` |
| `payment.settled` | settlement outbox | `meshpay-fraud-v1`, `meshpay-notification-v1` |
| `payment.failed` | settlement outbox | `meshpay-fraud-v1`, `meshpay-notification-v1` |
| `payment.invalid` | ingestion invalid-attempt outbox | `meshpay-fraud-v1` |
| `fraud.flagged` | fraud outbox | `meshpay-notification-v1` |

The shared event configuration creates base topics with three partitions and one replica. Keyed payment events are routed by payment ID, so the same key on a topic maps to the same partition. This is local single-broker configuration, not a production replication policy.

## Outbox and duplicate delivery

Outbox tables use the shared columns `event_id`, `event_type`, `topic`, `aggregate_id`, `payload`, `created_at`, and `published_at`. Publishers poll pending records, send to Kafka and set `published_at` after acknowledgement. A crash between broker acknowledgement and database update can republish an event. Consumers insert `eventId` into `processed_events` in the same transaction as their state changes; a repeated ID is a no-op.

Kafka delivery is at least once. Consumers do not rely on global ordering across partitions. Event records are immutable after publication; a corrected DLT replay is an explicit operational action and retains the original record key and event ID when supplied in the replacement payload.

## Retry and dead-letter topics

Kafka listener retries are configured for three total delivery attempts: the original delivery, then two retries with 1-second and 2-second backoff. Retry topics are suffixed with the consuming service and attempt index, for example:

- `payment.created-settlement-service-retry-0`
- `payment.created-settlement-service-retry-1`
- `payment.created-settlement-service-dlt`

Other consumer groups use their own service suffix. DLT consumers are configured not to auto-start. See [failure-scenarios.md](failure-scenarios.md#dead-letter-replay) for the exact replay command and guarded behavior.
