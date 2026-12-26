package com.beautica.common.observability;

import com.beautica.common.observability.DbLatencyProbe.CheckpointCounters;
import com.beautica.common.observability.DbLatencyProbe.ProbeSample;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.Executor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("DbLatencyProbe — failure paths and JDBC contract with mocked JDBC (REL-30)")
class DbLatencyProbeFailureTest {

    private final DataSource dataSource = mock(DataSource.class);
    private final Connection connection = mock(Connection.class);
    private final Statement statement = mock(Statement.class);
    private DbLatencyProbe probe;

    @BeforeEach
    void setUp() throws SQLException {
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        probe = new DbLatencyProbe(dataSource);
    }

    @Test
    @DisplayName("failed sample with zero exec/commit when the pool cannot hand out a connection")
    void should_returnFailedSample_when_connectionUnavailable() throws SQLException {
        when(dataSource.getConnection()).thenThrow(new SQLException("pool exhausted"));

        ProbeSample sample = probe.writeProbe();

        assertThat(sample).extracting(ProbeSample::failed, ProbeSample::execMs, ProbeSample::commitMs)
                .containsExactly(true, 0L, 0L);
    }

    @Test
    @DisplayName("failed sample, rollback and no commit when the UPDATE throws")
    void should_rollbackAndFail_when_updateThrows() throws SQLException {
        when(statement.executeUpdate(anyString())).thenThrow(new SQLException("boom"));

        ProbeSample sample = probe.writeProbe();

        assertThat(sample.failed()).isTrue();
        assertThat(sample.commitMs()).isZero();
        verify(connection).rollback();
        verify(connection, never()).commit();
        verify(connection).close();
    }

    @Test
    @DisplayName("failed sample and rollback when the commit throws")
    void should_rollbackAndFail_when_commitThrows() throws SQLException {
        doThrow(new SQLException("fsync stall")).when(connection).commit();

        ProbeSample sample = probe.writeProbe();

        assertThat(sample.failed()).isTrue();
        assertThat(sample.commitMs()).isZero();
        verify(connection).rollback();
    }

    @Test
    @DisplayName("healthy sample runs the write in one transaction with synchronous_commit on")
    void should_commitOnceWithSyncCommit_when_writeSucceeds() throws SQLException {
        ProbeSample sample = probe.writeProbe();

        assertThat(sample.failed()).isFalse();
        verify(connection).setAutoCommit(false);
        verify(statement).execute("SET LOCAL synchronous_commit = on");
        verify(connection).commit();
        verify(connection, never()).rollback();
    }

    @Test
    @DisplayName("network timeout 10 s is set before the first statement is created")
    void should_setNetworkTimeoutBeforeStatement_when_writeProbeRuns() throws SQLException {
        probe.writeProbe();

        InOrder order = inOrder(connection);
        order.verify(connection).setNetworkTimeout(any(Executor.class), eq(DbLatencyProbe.NETWORK_TIMEOUT_MS));
        order.verify(connection).createStatement();
        verify(statement).setQueryTimeout(DbLatencyProbe.QUERY_TIMEOUT_SECONDS);
        verify(statement).execute("SET LOCAL statement_timeout = '5s'");
    }

    @Test
    @DisplayName("previous network timeout is restored after a failed write")
    void should_restoreNetworkTimeout_when_writeFails() throws SQLException {
        when(connection.getNetworkTimeout()).thenReturn(7000);
        doThrow(new SQLException("socket timeout", "08006")).when(connection).commit();

        ProbeSample sample = probe.writeProbe();

        assertThat(sample.failed()).isTrue();
        InOrder order = inOrder(connection);
        order.verify(connection).setNetworkTimeout(any(Executor.class), eq(DbLatencyProbe.NETWORK_TIMEOUT_MS));
        order.verify(connection).rollback();
        order.verify(connection).setNetworkTimeout(any(Executor.class), eq(7000));
        order.verify(connection).close();
    }

    @Test
    @DisplayName("checkpointer read sets the network timeout, the query timeout and restores the old value")
    void should_boundCheckpointerRead_when_readRuns() throws SQLException {
        when(connection.getNetworkTimeout()).thenReturn(7000);
        ResultSet rs = mock(ResultSet.class);
        when(statement.executeQuery(anyString())).thenReturn(rs);

        probe.readCheckpointer();

        InOrder order = inOrder(connection, statement);
        order.verify(connection).setNetworkTimeout(any(Executor.class), eq(DbLatencyProbe.NETWORK_TIMEOUT_MS));
        order.verify(statement).setQueryTimeout(DbLatencyProbe.QUERY_TIMEOUT_SECONDS);
        order.verify(connection).setNetworkTimeout(any(Executor.class), eq(7000));
    }

    @Test
    @DisplayName("empty counters when reading pg_stat_checkpointer throws")
    void should_returnEmpty_when_checkpointerQueryThrows() throws SQLException {
        when(statement.executeQuery(anyString())).thenThrow(new SQLException("permission denied"));

        Optional<CheckpointCounters> counters = probe.readCheckpointer();

        assertThat(counters).isEmpty();
    }

    @Test
    @DisplayName("empty counters when pg_stat_checkpointer returns no row")
    void should_returnEmpty_when_checkpointerHasNoRow() throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        when(statement.executeQuery(anyString())).thenReturn(rs);
        when(rs.next()).thenReturn(false);

        Optional<CheckpointCounters> counters = probe.readCheckpointer();

        assertThat(counters).isEmpty();
    }

    @Test
    @DisplayName("counters carry num_done and sync_time from the first row")
    void should_mapCounters_when_rowPresent() throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        when(statement.executeQuery(anyString())).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getLong(1)).thenReturn(42L);
        when(rs.getDouble(2)).thenReturn(1234.5);

        Optional<CheckpointCounters> counters = probe.readCheckpointer();

        assertThat(counters).contains(new CheckpointCounters(42L, 1234.5));
    }

    @Test
    @DisplayName("size read applies the probe timeouts and returns the bytes of the first row")
    void should_returnBytes_when_sizeRowPresent() throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        when(statement.executeQuery(anyString())).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getLong(1)).thenReturn(123456L);

        OptionalLong size = probe.readDatabaseSizeBytes();

        assertThat(size).hasValue(123456L);
        verify(connection).setNetworkTimeout(any(Executor.class), eq(DbLatencyProbe.NETWORK_TIMEOUT_MS));
        verify(statement).setQueryTimeout(DbLatencyProbe.QUERY_TIMEOUT_SECONDS);
    }

    @Test
    @DisplayName("empty size when the query throws")
    void should_returnEmptySize_when_sizeQueryThrows() throws SQLException {
        when(statement.executeQuery(anyString())).thenThrow(new SQLException("boom", "42501"));

        OptionalLong size = probe.readDatabaseSizeBytes();

        assertThat(size).isEmpty();
    }

    @Test
    @DisplayName("a failed size read logs one WARN with exception class and sqlstate only")
    void should_logWarnWithClassAndSqlState_when_sizeQueryThrows() throws SQLException {
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(DbLatencyProbe.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        when(statement.executeQuery(anyString())).thenThrow(new SQLException("secret detail", "42501"));

        try {
            probe.readDatabaseSizeBytes();
        } finally {
            logger.detachAppender(appender);
        }

        assertThat(appender.list).extracting(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .containsExactly("db-probe db size read failed: SQLException sqlstate=42501");
    }
}
