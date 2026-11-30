package com.jiraagentic.app.kafka;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

/** The SQL for the ingestion_outbox table (V37), in one place. */
@Repository
@RequiredArgsConstructor
public class IngestionOutboxRepository {

    // Any fixed number: only one relay at a time may hold it (see IngestionOutboxRelay).
    private static final long RELAY_LOCK_ID = 74_210_001L;

    private final JdbcTemplate jdbc;

    public record OutboxRow(long id, String topic, String messageKey, String payload, String requestId) {}

    /** Runs in the caller's transaction, so the row commits (or rolls back) with the change. */
    public void insert(String topic, String messageKey, String payload, String requestId) {
        jdbc.update("INSERT INTO ingestion_outbox (topic, message_key, payload, request_id) VALUES (?, ?, ?, ?)",
                topic, messageKey, payload, requestId);
    }

    /** True if this transaction got the relay lock; released when the transaction ends. */
    public boolean tryRelayLock() {
        Boolean locked = jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(?)", Boolean.class, RELAY_LOCK_ID);
        return Boolean.TRUE.equals(locked);
    }

    public List<OutboxRow> findUnsent(int limit) {
        return jdbc.query(
                "SELECT id, topic, message_key, payload, request_id FROM ingestion_outbox"
                        + " WHERE sent_at IS NULL AND dead_at IS NULL ORDER BY id LIMIT ?",
                (rs, i) -> new OutboxRow(rs.getLong("id"), rs.getString("topic"), rs.getString("message_key"),
                        rs.getString("payload"), rs.getString("request_id")),
                limit);
    }

    public void markSent(long id) {
        jdbc.update("UPDATE ingestion_outbox SET sent_at = now(), attempts = attempts + 1 WHERE id = ?", id);
    }

    public void markFailed(long id, String error) {
        jdbc.update("UPDATE ingestion_outbox SET attempts = attempts + 1, last_error = ? WHERE id = ?", error, id);
    }

    /** Kafka will never take this one (too large, unserializable): set it aside, so it doesn't block the rest. */
    public void markDead(long id, String error) {
        jdbc.update("UPDATE ingestion_outbox SET dead_at = now(), attempts = attempts + 1, last_error = ? WHERE id = ?",
                error, id);
    }

    public long countUnsent() {
        Long n = jdbc.queryForObject(
                "SELECT count(*) FROM ingestion_outbox WHERE sent_at IS NULL AND dead_at IS NULL", Long.class);
        return n == null ? 0 : n;
    }

    public long countDead() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM ingestion_outbox WHERE dead_at IS NOT NULL", Long.class);
        return n == null ? 0 : n;
    }

    /** Age of the oldest unsent row in seconds; 0 when everything has been sent. */
    public long oldestUnsentAgeSeconds() {
        Long age = jdbc.queryForObject(
                "SELECT COALESCE(EXTRACT(EPOCH FROM now() - min(created_at)), 0)::bigint"
                        + " FROM ingestion_outbox WHERE sent_at IS NULL AND dead_at IS NULL",
                Long.class);
        return age == null ? 0 : age;
    }

    public int deleteSentBefore(int days) {
        return jdbc.update("DELETE FROM ingestion_outbox WHERE sent_at < now() - make_interval(days => ?)", days);
    }
}
