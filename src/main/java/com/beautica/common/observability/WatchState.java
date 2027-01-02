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
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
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

    /** Phase 793 D17 — the claim of an alarm without a streak; a row comes back when it is granted. */
    private static final String CLAIM_ALERT_NO_STREAK = """
            INSERT INTO watch_state AS w (name, last_alert_at) VALUES (?, ?)
            ON CONFLICT (name) DO UPDATE SET last_alert_at = EXCLUDED.last_alert_at
            WHERE w.last_alert_at IS NULL OR w.last_alert_at <= ?
            RETURNING w.name
            """;

    private static final String RELEASE_ALERT =
            "UPDATE watch_state SET last_alert_at = NULL WHERE name = ? AND last_alert_at = ?";

    /** Phase 795 D4 — a job row starts at the time the job was first listed; an existing row is never touched. */
    private static final String CREATE_IF_MISSING =
            "INSERT INTO watch_state (name, last_ok_at) VALUES (?, ?) ON CONFLICT (name) DO NOTHING";

    private static final String SELECT_TALLIES = "SELECT name, last_ok_at, last_refused_at, ok_count, refused_count "
            + "FROM watch_state WHERE name LIKE ?";

    /** Phase 795 — lowers by what was read, so a count added since the read stays. */
    private static final String LOWER_COUNTS = "UPDATE watch_state SET ok_count = greatest(ok_count - ?, 0), "
            + "refused_count = greatest(refused_count - ?, 0) WHERE name = ?";

    private static final String SELECT_ROW =
            "SELECT name, last_ok_at, streak, streak_started_at, last_refused_at FROM watch_state ";

    /** Phase 789 — a success without a row of its own: existing streaks end, no row is created. */
    private static final String RESET_STREAKS = "UPDATE watch_state SET streak = 0, streak_started_at = NULL, "
            + "last_ok_at = ? WHERE streak > 0 AND name IN (%s)";

    /** One row as read; the instants are {@code null} when never. */
    public record Row(String name, Instant lastOkAt, int streak, Instant streakStartedAt, Instant lastRefusedAt) {
    }

    /** The counts of one row since they were last lowered; the instants are {@code null} when never. */
    public record Tally(String name, Instant lastOkAt, Instant lastRefusedAt, long ok, long refused) {
    }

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

    /**
     * Queues {@code write} for the watch thread; never throws.
     *
     * @return {@code false} when the queue did not take it
     */
    public boolean submit(Runnable write) {
        try {
            executor.execute(() -> runQuietly(write));
            return true;
        } catch (RejectedExecutionException e) {
            dropped(e);
            return false;
        }
    }

    /** One success of {@code name}: the streak goes back to zero. */
    public void countOk(String name, Instant at) {
        jdbc.update(COUNT_OK, name, utc(at));
    }

    /** The streaks of {@code names} (not empty) go back to zero; a name without a row stays without one. */
    public void resetStreaks(List<String> names, Instant at) {
        List<Object> args = new ArrayList<>();
        args.add(utc(at));
        args.addAll(names);
        jdbc.update(RESET_STREAKS.formatted(String.join(",", Collections.nCopies(names.size(), "?"))),
                args.toArray());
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

    /**
     * Takes the right to alarm about {@code name}, no streak needed: granted when none was taken within
     * {@code cooldown}.
     */
    public boolean claimAlert(String name, Instant at, Duration cooldown) {
        return !jdbc.query(CLAIM_ALERT_NO_STREAK, (row, index) -> row.getString("name"),
                name, utc(at), utc(at.minus(cooldown))).isEmpty();
    }

    /**
     * Phase 794 D10 — gives back the claim of {@code name} that was taken at {@code at}; a claim of another time stays.
     */
    public void releaseAlert(String name, Instant at) {
        jdbc.update(RELEASE_ALERT, name, utc(at));
    }

    /** The row of {@code name}; a failed read throws. */
    public Optional<Row> row(String name) {
        return jdbc.query(SELECT_ROW + "WHERE name = ?", WatchState::rowOf, name).stream().findFirst();
    }

    /** Every row whose name starts with {@code prefix} (no LIKE wildcards in it); a failed read throws. */
    public List<Row> rows(String prefix) {
        return jdbc.query(SELECT_ROW + "WHERE name LIKE ?", WatchState::rowOf, prefix + "%");
    }

    /** The row of {@code name} with {@code at} as its last success, unless the row exists. */
    public void createIfMissing(String name, Instant at) {
        jdbc.update(CREATE_IF_MISSING, name, utc(at));
    }

    /** The counts of every row whose name starts with {@code prefix} (no LIKE wildcards); a failed read throws. */
    public List<Tally> tallies(String prefix) {
        return jdbc.query(SELECT_TALLIES, (row, index) -> new Tally(row.getString("name"),
                instantOf(row, "last_ok_at"), instantOf(row, "last_refused_at"), row.getLong("ok_count"),
                row.getLong("refused_count")), prefix + "%");
    }

    /** Takes the counts of {@code read} off its row. */
    public void lower(Tally read) {
        jdbc.update(LOWER_COUNTS, read.ok(), read.refused(), read.name());
    }

    private static Row rowOf(ResultSet row, int index) throws SQLException {
        return new Row(row.getString("name"), instantOf(row, "last_ok_at"), row.getInt("streak"),
                instantOf(row, "streak_started_at"), instantOf(row, "last_refused_at"));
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
