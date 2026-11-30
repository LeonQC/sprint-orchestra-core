-- Transactional outbox for the RAG ingestion events (IngestionOutbox, IngestionOutboxRelay).
-- A row is written in the same transaction as the change it describes, so a committed change always
-- has its event; the relay sends rows to Kafka in id order and marks each one sent once Kafka acks.
CREATE TABLE ingestion_outbox (
    id          BIGSERIAL PRIMARY KEY,
    topic       TEXT        NOT NULL,
    message_key TEXT        NOT NULL,
    payload     TEXT        NOT NULL,  -- the message as JSON
    request_id  TEXT,                  -- the request that made the change, for the Kafka header
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    sent_at     TIMESTAMPTZ,
    attempts    INT         NOT NULL DEFAULT 0,
    last_error  TEXT
);

-- The relay only ever reads unsent rows, oldest first.
CREATE INDEX idx_ingestion_outbox_unsent ON ingestion_outbox (id) WHERE sent_at IS NULL;
