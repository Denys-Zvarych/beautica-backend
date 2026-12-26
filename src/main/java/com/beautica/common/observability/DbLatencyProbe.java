package com.beautica.common.observability;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;

/**
 * Phase 667 — JDBC seam for {@link DbLatencyMonitor}: one timed write+commit on {@code db_health_probe} and a read of
 * {@code pg_stat_checkpointer}. Plain JDBC on purpose: acquire, execute and commit are timed separately and no
 * Spring transaction/JPA machinery sits between the clock and the fsync.
 */
@Component
public class DbLatencyProbe {

    private static final Logger log = LoggerFactory.getLogger(DbLatencyProbe.class);

    static final int QUERY_TIMEOUT_SECONDS = 5;
    /** Socket-level bound on one JDBC call (the commit has no query timeout); a hit breaks the connection. */
    static final int NETWORK_TIMEOUT_MS = 10_000;
    private static final String SET_STATEMENT_TIMEOUT =
            "SET LOCAL statement_timeout = '" + QUERY_TIMEOUT_SECONDS + "s'";
    private static final String SET_SYNC_COMMIT = "SET LOCAL synchronous_commit = on";
    private static final String TOUCH_ROW = "UPDATE db_health_probe SET probed_at = now() WHERE id = 1";
    private static final String READ_DB_SIZE = "SELECT pg_database_size(current_database())";
    private static final String READ_CHECKPOINTER = "SELECT num_done, sync_time FROM pg_stat_checkpointer";

    /** Timings of one probe; {@code failed} when acquire, execute or commit threw (timings then cover what ran). */
    public record ProbeSample(long acquireMs, long execMs, long commitMs, boolean failed) {
        public long totalMs() {
            return acquireMs + execMs + commitMs;
        }
    }

    /** Cumulative checkpoint counters: completed checkpoints and total sync time (ms). */
    public record CheckpointCounters(long numDone, double syncTimeMs) {
    }

    private final DataSource dataSource;

    public DbLatencyProbe(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public ProbeSample writeProbe() {
        long start = System.nanoTime();
        try (Connection connection = dataSource.getConnection()) {
            long acquired = System.nanoTime();
            try (NetworkTimeoutGuard ignored = withProbeTimeouts(connection)) {
                return runWrite(connection, start, acquired);
            }
        } catch (SQLException e) {
            logFailure("write", e);
            return new ProbeSample(millis(start, System.nanoTime()), 0, 0, true);
        }
    }

    private ProbeSample runWrite(Connection connection, long start, long acquired) {
        long executed = acquired;
        try {
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
                statement.execute(SET_STATEMENT_TIMEOUT);
                statement.execute(SET_SYNC_COMMIT);
                statement.executeUpdate(TOUCH_ROW);
            }
            executed = System.nanoTime();
            connection.commit();
            long committed = System.nanoTime();
            return new ProbeSample(millis(start, acquired), millis(acquired, executed), millis(executed, committed),
                    false);
        } catch (SQLException e) {
            logFailure("write", e);
            rollbackQuietly(connection);
            long failedAt = System.nanoTime();
            return new ProbeSample(millis(start, acquired), millis(acquired, failedAt), 0, true);
        }
    }

    /** Empty when the view cannot be read (permission or SQL error); the caller turns signal 2 off after repeats. */
    public Optional<CheckpointCounters> readCheckpointer() {
        try (Connection connection = dataSource.getConnection();
             NetworkTimeoutGuard ignored = withProbeTimeouts(connection);
             Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            try (ResultSet rs = statement.executeQuery(READ_CHECKPOINTER)) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new CheckpointCounters(rs.getLong(1), rs.getDouble(2)));
            }
        } catch (SQLException e) {
            logFailure("checkpointer read", e);
            return Optional.empty();
        }
    }

    /**
     * Phase 670 — size in bytes of the current database (own database, no extra grant). Empty on any SQL failure
     * (one WARN with class and sqlstate); the monitor retries the next day.
     */
    public OptionalLong readDatabaseSizeBytes() {
        try (Connection connection = dataSource.getConnection();
             NetworkTimeoutGuard ignored = withProbeTimeouts(connection);
             Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            try (ResultSet rs = statement.executeQuery(READ_DB_SIZE)) {
                if (!rs.next()) {
                    return OptionalLong.empty();
                }
                return OptionalLong.of(rs.getLong(1));
            }
        } catch (SQLException e) {
            logFailure("db size read", e);
            return OptionalLong.empty();
        }
    }

    /** Sets {@link #NETWORK_TIMEOUT_MS} on the connection; closing the guard restores the previous value quietly. */
    private static NetworkTimeoutGuard withProbeTimeouts(Connection connection) throws SQLException {
        int previous = connection.getNetworkTimeout();
        connection.setNetworkTimeout(Runnable::run, NETWORK_TIMEOUT_MS);
        return new NetworkTimeoutGuard(connection, previous);
    }

    private record NetworkTimeoutGuard(Connection connection, int previousMs) implements AutoCloseable {
        @Override
        public void close() {
            try {
                connection.setNetworkTimeout(Runnable::run, previousMs);
            } catch (SQLException e) {
                log.debug("db-probe network timeout restore failed: {}", e.getClass().getSimpleName());
            }
        }
    }

    /** Class name and SQLSTATE only (no message, no stack): 57014 = statement timeout, 08xxx = lost connection. */
    private static void logFailure(String what, SQLException e) {
        log.warn("db-probe {} failed: {} sqlstate={}", what, e.getClass().getSimpleName(), e.getSQLState());
    }

    private static void rollbackQuietly(Connection connection) {
        try {
            connection.rollback();
        } catch (SQLException e) {
            log.debug("db-probe rollback failed: {}", e.getClass().getSimpleName());
        }
    }

    private static long millis(long fromNanos, long toNanos) {
        return TimeUnit.NANOSECONDS.toMillis(toNanos - fromNanos);
    }
}
