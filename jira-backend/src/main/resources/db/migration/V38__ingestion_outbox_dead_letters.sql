-- An event Kafka will never take (too large, unserializable) is set aside as a dead letter instead
-- of blocking every event queued behind it. The relay skips dead rows; an alert reports them.
ALTER TABLE ingestion_outbox ADD COLUMN dead_at TIMESTAMPTZ;

DROP INDEX idx_ingestion_outbox_unsent;
CREATE INDEX idx_ingestion_outbox_unsent ON ingestion_outbox (id) WHERE sent_at IS NULL AND dead_at IS NULL;
