package com.beautica.media.repository;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.function.IntFunction;

/**
 * Phase 627 (MED-71) — data access for the {@code private_blob_purge} retry queue. Plain SQL through
 * {@link NamedParameterJdbcTemplate}: a 5-column queue with batch insert and {@code UPDATE … RETURNING} needs no JPA
 * entity. Time comes from the database ({@code now()}), so the grace and lease windows are one clock.
 */
@Repository
public class PrivateBlobPurgeRepository {

    /** Grace before the retry job may touch a fresh row (D4): the after-commit fast path normally wins. */
    static final String GRACE_INTERVAL = "5 minutes";
    /** Lease taken by a claim (D7); a crashed instance's lease simply expires. */
    static final String LEASE_INTERVAL = "10 minutes";
    private static final int LAST_ERROR_MAX = 200;

    private static final String INSERT_SQL = "INSERT INTO private_blob_purge (key, next_attempt_at) "
            + "VALUES (:key, now() + interval '" + GRACE_INTERVAL + "') ON CONFLICT (key) DO NOTHING";

    private static final String CLAIM_SQL = """
            UPDATE private_blob_purge p
               SET attempts = p.attempts + 1, next_attempt_at = now() + interval '%s'
             WHERE p.key IN (SELECT key FROM private_blob_purge
                              WHERE next_attempt_at <= now()
                              ORDER BY next_attempt_at
                              LIMIT :limit FOR UPDATE SKIP LOCKED)
            RETURNING p.key, p.attempts
            """.formatted(LEASE_INTERVAL);

    private static final String RESCHEDULE_SQL = "UPDATE private_blob_purge "
            + "SET next_attempt_at = now() + (:minutes * interval '1 minute'), last_error = :lastError "
            + "WHERE key = :key";

    private final NamedParameterJdbcTemplate jdbc;

    public PrivateBlobPurgeRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** A claimed row: the key and its attempt number AFTER this claim. */
    public record Claimed(String key, int attempts) {
    }

    public void enqueue(Collection<String> keys) {
        if (keys.isEmpty()) {
            return;
        }
        // Sorted: every writer takes PK locks in the same order, so concurrent batches cannot deadlock.
        SqlParameterSource[] batch = keys.stream()
                .sorted()
                .map(key -> new MapSqlParameterSource("key", key))
                .toArray(SqlParameterSource[]::new);
        jdbc.batchUpdate(INSERT_SQL, batch);
    }

    public List<Claimed> claimDue(int limit) {
        return jdbc.query(CLAIM_SQL, new MapSqlParameterSource("limit", limit),
                (rs, rowNum) -> new Claimed(rs.getString("key"), rs.getInt("attempts")));
    }

    public void deleteKeys(Collection<String> keys) {
        if (keys.isEmpty()) {
            return;
        }
        jdbc.update("DELETE FROM private_blob_purge WHERE key IN (:keys)", new MapSqlParameterSource("keys", keys));
    }

    /** Pushes each claimed row out by its own backoff; {@code lastError} is a class name or a marker, never a message. */
    public void reschedule(Collection<Claimed> claimed, String lastError, IntFunction<Duration> backoff) {
        if (claimed.isEmpty()) {
            return;
        }
        String error = lastError.length() > LAST_ERROR_MAX ? lastError.substring(0, LAST_ERROR_MAX) : lastError;
        SqlParameterSource[] batch = claimed.stream()
                .map(c -> new MapSqlParameterSource("key", c.key())
                        .addValue("minutes", (int) backoff.apply(c.attempts()).toMinutes())
                        .addValue("lastError", error))
                .toArray(SqlParameterSource[]::new);
        jdbc.batchUpdate(RESCHEDULE_SQL, batch);
    }

    public Optional<Instant> oldestEnqueuedAt() {
        return jdbc.query("SELECT min(enqueued_at) AS oldest FROM private_blob_purge",
                rs -> rs.next() && rs.getTimestamp("oldest") != null
                        ? Optional.of(rs.getTimestamp("oldest").toInstant())
                        : Optional.<Instant>empty());
    }
}
