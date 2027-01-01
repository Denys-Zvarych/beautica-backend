package com.beautica.common.observability;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;

/**
 * Phase 786 (D2, D9) — counts that decide about an alarm, in the {@code watch_state} table so they survive a restart,
 * one row per name. Each write is ONE atomic SQL statement, so a second instance cannot lose or double one.
 *
 * <p>Writes belong on the one {@code watchStateExecutor} thread ({@link #submit}): never on a request thread and never
 * inside the caller's transaction, which a refused request rolls back. A write that fails or finds the queue full is
 * dropped with one WARN; the caller is never touched.
 */
@Component
public class WatchState {

    private static final Logger log = LoggerFactory.getLogger(WatchState.class);

    private static final String COUNT_OK = """
            INSERT INTO watch_state AS w (name, last_ok_at, ok_count) VALUES (?, ?, 1)
            ON CONFLICT (name) DO UPDATE SET
                last_ok_at = EXCLUDED.last_ok_at,
                streak = 0,
                streak_started_at = NULL,
                ok_count = w.ok_count + 1
            """;

    /** A streak that began before the cutoff (or none at all: NULL) starts again at 1. */
    private static final String COUNT_REFUSED = """
            INSERT INTO watch_state AS w (name, streak, streak_started_at, last_refused_at, refused_count)
            VALUES (?, 1, ?, ?, 1)
            ON CONFLICT (name) DO UPDATE SET
                streak = CASE WHEN w.streak_started_at >= ? THEN w.streak + 1 ELSE 1 END,
                streak_started_at = CASE WHEN w.streak_started_at >= ? THEN w.streak_started_at
                                         ELSE EXCLUDED.streak_started_at END,
                last_refused_at = EXCLUDED.last_refused_at,
                refused_count = w.refused_count + 1
            RETURNING streak
            """;

    private static final String CLAIM_ALERT = """
            UPDATE watch_state w SET last_alert_at = ?
            WHERE w.name = ? AND w.streak >= ? AND (w.last_alert_at IS NULL OR w.last_alert_at <= ?)
            RETURNING w.streak, w.last_ok_at,
                (SELECT max(f.last_ok_at) FROM watch_state f WHERE f.name LIKE ?) AS family_last_ok_at
            """;

    /**
     * The right to raise one alarm.
     *
     * @param lastOkAt       last success of this row, {@code null} when never
     * @param familyLastOkAt newest success of any row sharing the name prefix, {@code null} when never
     */
    public record Alert(int streak, Instant lastOkAt, Instant familyLastOkAt) {
    }

    private final JdbcTemplate jdbc;
    private final TaskExecutor executor;

    public WatchState(JdbcTemplate jdbc, @Qualifier("watchStateExecutor") TaskExecutor executor) {
        this.jdbc = jdbc;
        this.executor = executor;
    }

    /** Queues {@code write} for the watch thread; never throws. */
    public void submit(Runnable write) {
        try {
            executor.execute(() -> runQuietly(write));
        } catch (RejectedExecutionException e) {
            dropped(e);
        }
    }

    /** One success of {@code name}: the streak goes back to zero. */
    public void countOk(String name, Instant at) {
        jdbc.update(COUNT_OK, name, utc(at));
    }

    /**
     * One refusal of {@code name}.
     *
     * @param window how old the first refusal of a streak may be before the streak starts again at 1
     * @return the streak including this refusal
     */
    public int countRefused(String name, Instant at, Duration window) {
        OffsetDateTime now = utc(at);
        OffsetDateTime cutoff = utc(at.minus(window));
        return jdbc.queryForObject(COUNT_REFUSED, Integer.class, name, now, now, cutoff, cutoff);
    }

    /**
     * Takes the right to alarm about {@code name}: granted while the streak is at least {@code limit} and no alarm was
     * taken within {@code cooldown}.
     */
    public Optional<Alert> claimAlert(String name, String familyPrefix, int limit, Instant at, Duration cooldown) {
        return jdbc.query(CLAIM_ALERT, WatchState::alertOf,
                utc(at), name, limit, utc(at.minus(cooldown)), familyPrefix + "%").stream().findFirst();
    }

    private static Alert alertOf(ResultSet row, int index) throws SQLException {
        return new Alert(row.getInt("streak"), instantOf(row, "last_ok_at"), instantOf(row, "family_last_ok_at"));
    }

    private static Instant instantOf(ResultSet row, String column) throws SQLException {
        OffsetDateTime value = row.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static OffsetDateTime utc(Instant at) {
        return OffsetDateTime.ofInstant(at, ZoneOffset.UTC);
    }

    private void runQuietly(Runnable write) {
        try {
            write.run();
        } catch (RuntimeException e) {
            dropped(e);
        }
    }

    private static void dropped(RuntimeException e) {
        log.warn("watch-state write dropped error={}", e.getClass().getSimpleName());
    }
}
