-- Historical packets have no recorded nonce. New payments claim it at acceptance.
ALTER TABLE packets
    ALTER COLUMN timestamp TYPE TEXT,
    ADD COLUMN payment_nonce VARCHAR(128),
    ADD CONSTRAINT uq_packets_sender_nonce UNIQUE (sender_id, payment_nonce);
