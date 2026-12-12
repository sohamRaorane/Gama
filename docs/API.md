# HTTP API

All external backend calls go through the API gateway at `http://localhost:8080`. The gateway currently routes `/api/v1/auth/**` to auth and `/api/v1/packets` plus `/api/v1/packets/**` to ingestion. Use a valid bridge JWT for protected auth and packet operations.

## Correlation ID

Send `X-Correlation-ID` with a value matching `[A-Za-z0-9._-]{1,128}`. The gateway forwards it and returns it in the response header. If it is absent or invalid, the gateway creates a UUID. Ingestion puts this value into `PaymentCreated`; settlement preserves it in the result event. Internal downstream status reads also carry a correlation header.

## Auth routes

### Register a bridge

`POST /api/v1/auth/bridges/register`

```json
{
  "bridgeId": "bridge-123",
  "credentialIdentifier": "bridge-123-login",
  "secret": "a-demo-secret"
}
```

Returns `201 Created` with `bridgeId`, `credentialIdentifier`, `enabled`, and `createdAt`. The credential secret is stored as a BCrypt hash and is not returned.

### Issue a token

`POST /api/v1/auth/login`

```json
{
  "credentialIdentifier": "bridge-123-login",
  "secret": "a-demo-secret"
}
```

Returns `200 OK` with `accessToken`, `tokenType` (`Bearer`), and `expiresIn` (seconds). Token issuer is `meshpay-auth`.

### Read current bridge identity

`GET /api/v1/auth/me`

Requires `Authorization: Bearer <accessToken>`. Returns the authenticated `bridgeId`.

## Packet routes

All packet routes require `Authorization: Bearer <accessToken>`.

### Fetch the ingestion public key

`GET /api/v1/packets/public-key`

Returns `{"publicKey":"<base64 X.509 RSA public key>"}`. Clients use this key with the shared `HybridCryptoService` to build a payment packet.

### Submit an encrypted packet

`POST /api/v1/packets`

```json
{
  "encryptedPayload": "<base64(JSON MeshPacket)>",
  "bridgeId": "bridge-123",
  "timestamp": "2026-12-12T18:24:59Z",
  "senderId": "user-123",
  "recipientId": "user-456",
  "type": "PAYMENT"
}
```

`encryptedPayload` is produced by `HybridCryptoService.encrypt(PaymentInstruction, publicKey)` and serialized as Base64 JSON. The payment instruction contains sender, receiver, positive `amountMinor`, unique nonce, and an instruction timestamp (`signedAt`). This timestamp is freshness metadata, not a cryptographic sender signature. The canonical sender, recipient and amount come from the decrypted instruction; duplicate display fields in the request body do not change it. `type` is `PAYMENT`, `HEARTBEAT`, or `STATUS`.

The bearer JWT authenticates the uploading bridge. This simulation does not cryptographically authenticate the sender or verify that the sender owns the referenced account.

Successful acceptance returns `202 Accepted` with `packetId`, `status: "PENDING"`, `receivedAt`, and a message. This confirms durable packet/outbox acceptance, not completion of settlement.

Common errors:

| HTTP | Error | Meaning |
|---:|---|---|
| 400 | `VALIDATION_ERROR`, `MALFORMED_REQUEST` | Request body or field validation failed. |
| 400 | `BRIDGE_ID_MISMATCH` | Request bridge ID differs from the authenticated JWT identity. |
| 400 | `PACKET_EXPIRED`, `INVALID_PACKET_TIMESTAMP` | Request or instruction timestamp is outside configured limits. |
| 400 | `INVALID_ENCRYPTED_PACKET` | Packet cannot be decoded/decrypted or instruction metadata is invalid. |
| 401 | `UNAUTHORIZED` | Missing, invalid, or expired token. |
| 409 | `DUPLICATE_PACKET` | Packet fingerprint already claimed or persisted. |
| 429 | `RATE_LIMIT_EXCEEDED` | Bridge has no remaining rate-limit token, or Redis is unavailable (fail closed). |
| 500 | `INTERNAL_ERROR` | Unexpected server error. |

### Poll payment status

`GET /api/v1/packets/{packetId}`

The packet must belong to the requesting bridge. Returns `packetId`, `createdPublished`, `status`, `resultPublished`, `risk`, `fraudEvaluated`, `notified`, `reputation`, and `ledger`. The status aggregator may return partial/pending data while a consumer or downstream status endpoint is unavailable; poll again for the current state.

The ledger array contains settlement evidence (`entry_id`, `payment_id`, `account_id`, `entry_type`, `amount`, `created_at`). A successful settlement has one debit and one credit entry; a failed payment has none.

## Simulator routes

The simulator listens on port `8086` in Compose and is intended for the local demo.

### Start a simulated payment

`POST /api/simulations`

```json
{"senderId":"user-123","recipientId":"user-456","amountMinor":250,"bridgeAvailable":true,"scenario":"NORMAL"}
```

`bridgeAvailable` is optional and defaults to `true`. `scenario` is optional and defaults to `NORMAL`. Supported scenarios are `NORMAL`, `HIGH_AMOUNT_FRAUD`, and `SETTLEMENT_INTERRUPTION`. Returns `202 Accepted` with a simulation view and packet ID. With a bridge available, the simulator registers a demo bridge, encrypts the instruction, relays through virtual devices, and submits through the gateway. It discards the generated bridge secret after registration/login.

Set `bridgeAvailable` to `false` to simulate the no-bridge case. The simulator encrypts the instruction with a local ephemeral key and relays it across offline devices until its TTL reaches zero. The response has status `NO_BRIDGE`, shows the last relay at TTL 0, and explains that no payment was submitted. This path does not contact the gateway or create a backend payment, fraud, settlement, or notification record.

Choose `HIGH_AMOUNT_FRAUD` with an amount of at least 100,000 minor units ($1,000) to show asynchronous high-risk review. The payment can settle while its risk is shown as `HIGH`.

Choose `SETTLEMENT_INTERRUPTION` to pause the settlement Kafka listener after packet ingestion. The status remains pending until `POST /api/simulations/{packetId}/resume` resumes the listener. Compose enables this local-demo control with a shared token between the simulator and settlement containers; the control endpoint is internal to the Compose network. Settlement owns the two-minute auto-resume lease, so the listener recovers even if the simulator exits. The simulator reads `GET /internal/simulation/settlement/status` with the same token to reflect an automatic resume in the dashboard.

### Poll a simulation

`GET /api/simulations/{packetId}`

Returns the bridge ID (or `null` in no-bridge mode), status, lifecycle stages, relay hops, and ledger/status fields. The simulator's in-memory run and token state is removed after 15 minutes and is lost if the simulator process restarts. Auth retains a registered bridge row until its database is reset; run expiry does not delete that row.

## Internal service read routes

These routes are for service-to-service reads and local diagnostics; they are not gateway routes.

| Service | Route | Data |
|---|---|---|
| Settlement | `GET /internal/payments/{id}` | Payment identifiers, amount, status, correlation ID, and result-outbox publication indicator. |
| Settlement | `GET /internal/payments/{id}/ledger` | Ordered ledger evidence for that payment. |
| Fraud | `GET /internal/payments/{id}` | Risk/status, processed flag, flag count, and bridge reputation. |
| Notification | `GET /internal/payments/{id}` | Recorded status, risk, processed flag, and notification count. |

## Health and metrics

The six backend services expose `/actuator/health` and `/actuator/prometheus` on their own ports. Settlement, fraud, and notification ports are internal to the Compose network by default. Do not expose internal or actuator endpoints directly on an untrusted network.
