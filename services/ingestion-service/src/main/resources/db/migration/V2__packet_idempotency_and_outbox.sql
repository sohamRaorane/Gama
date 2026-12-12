-- Day 14: protect packet acceptance in the database and persist its event atomically.
-- The column stays nullable for rows accepted before the fingerprint was persisted;
-- every packet created by the current ingestion flow supplies a fingerprint.
ALTER TABLE packets
    ADD COLUMN packet_hash VARCHAR(64);

ALTER TABLE packets
    ADD CONSTRAINT uq_packets_packet_hash UNIQUE (packet_hash);

ALTER TABLE packets
    ALTER COLUMN status SET DEFAULT 'PENDING';

CREATE TABLE outbox_events (
    event_id UUID PRIMARY KEY,
    event_type VARCHAR(100) NOT NULL,
    topic VARCHAR(100) NOT NULL,
    aggregate_id UUID NOT NULL,
    payload TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    published_at TIMESTAMPTZ
);

CREATE INDEX idx_outbox_events_unpublished
    ON outbox_events (created_at)
    WHERE published_at IS NULL;
