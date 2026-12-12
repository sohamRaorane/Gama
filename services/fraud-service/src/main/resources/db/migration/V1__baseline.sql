CREATE TABLE processed_events (
    event_id UUID PRIMARY KEY,
    event_type VARCHAR(100) NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE payment_risk (
    payment_id UUID PRIMARY KEY,
    sender_id VARCHAR(255),
    recipient_id VARCHAR(255),
    bridge_id VARCHAR(255),
    amount_minor BIGINT NOT NULL DEFAULT 0,
    status VARCHAR(32) NOT NULL,
    risk VARCHAR(16) NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE bridge_invalid_events (
    bridge_id VARCHAR(255) PRIMARY KEY,
    invalid_count INTEGER NOT NULL DEFAULT 0,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE fraud_flags (
    event_id UUID PRIMARY KEY,
    payment_id UUID NOT NULL,
    bridge_id VARCHAR(255),
    sender_id VARCHAR(255),
    risk VARCHAR(16) NOT NULL,
    reasons TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE UNIQUE INDEX idx_fraud_flags_payment_id ON fraud_flags(payment_id);

CREATE TABLE outbox_events (
    event_id UUID PRIMARY KEY,
    event_type VARCHAR(100) NOT NULL,
    topic VARCHAR(100) NOT NULL,
    aggregate_id UUID NOT NULL,
    payload TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    published_at TIMESTAMPTZ
);

CREATE INDEX idx_outbox_events_unpublished ON outbox_events(created_at) WHERE published_at IS NULL;
