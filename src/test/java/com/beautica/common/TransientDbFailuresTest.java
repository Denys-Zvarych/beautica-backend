package com.beautica.common;

import org.hibernate.exception.JDBCConnectionException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTransientConnectionException;
import java.sql.SQLTransientException;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("TransientDbFailures — classification of DB connection failures and root-cause walk")
class TransientDbFailuresTest {

    static Stream<Throwable> connectionFailures() {
        return Stream.of(
                new CannotCreateTransactionException("x", new JDBCConnectionException("x", new SQLException("s"))),
                new SQLException("io", "08006"),
                new CannotGetJdbcConnectionException("x"),
                new JDBCConnectionException("x", new SQLException("s")),
                new SQLTransientConnectionException("x"),
                new SQLNonTransientConnectionException("x"));
    }

    static Stream<Throwable> nonConnectionFailures() {
        return Stream.of(
                new QueryTimeoutException("statement timeout"),
                new DataAccessResourceFailureException("x"),
                new CannotCreateTransactionException("x"),
                new DataAccessResourceFailureException("x", new SQLException("statement timeout", "57014")),
                new DataAccessResourceFailureException("x", new SQLException("disk full", "53100")),
                new DataAccessResourceFailureException("x", new SQLException("too many connections", "53300")),
                new CannotAcquireLockException("lock"),
                new SQLTransientException("transient but not connection"),
                new SocketTimeoutException("http read timed out"),
                new ConnectException("http refused"),
                new DataIntegrityViolationException("dup"));
    }

    @ParameterizedTest(name = "{0} is a connection failure")
    @MethodSource("connectionFailures")
    @DisplayName("connection-level failure types are matched")
    void should_returnTrue_when_throwableIsConnectionType(Throwable t) {
        assertThat(TransientDbFailures.isDbConnectionFailure(t)).isTrue();
    }

    @ParameterizedTest(name = "{0} is not a connection failure")
    @MethodSource("nonConnectionFailures")
    @DisplayName("query timeout, lock failures, generic SQLTransient and standalone socket/connect errors are NOT matched")
    void should_returnFalse_when_throwableIsNotConnectionType(Throwable t) {
        assertThat(TransientDbFailures.isDbConnectionFailure(t)).isFalse();
    }

    @ParameterizedTest(name = "SQLState {0} (class 08) is a connection failure")
    @ValueSource(strings = {"08001", "08S01", "08003"})
    @DisplayName("any SQLState in class 08 is matched")
    void should_returnTrue_when_sqlStateIsInConnectionClass(String sqlState) {
        assertThat(TransientDbFailures.isDbConnectionFailure(new SQLException("x", sqlState))).isTrue();
    }

    @ParameterizedTest(name = "SQLState {0} is not a connection failure")
    @NullSource
    @ValueSource(strings = {"0A000", "8000"})
    @DisplayName("null SQLState and states outside class 08 are NOT matched")
    void should_returnFalse_when_sqlStateIsNotInConnectionClass(String sqlState) {
        assertThat(TransientDbFailures.isDbConnectionFailure(new SQLException("x", sqlState))).isFalse();
    }

    @Test
    @DisplayName("DataAccessResourceFailureException wrapping SQLState 08006 is matched")
    void should_returnTrue_when_dataAccessResourceFailureWraps08006() {
        var chain = new DataAccessResourceFailureException("x", new SQLException("io", "08006"));

        assertThat(TransientDbFailures.isDbConnectionFailure(chain)).isTrue();
    }

    @Test
    @DisplayName("connection type nested deep in the cause chain is matched")
    void should_returnTrue_when_connectionTypeIsNestedInCauseChain() {
        var wrapped = new IllegalStateException("outer", new RuntimeException("mid", new SQLTransientConnectionException("refused")));

        assertThat(TransientDbFailures.isDbConnectionFailure(wrapped)).isTrue();
    }

    @Test
    @DisplayName("unrelated exception chain and null are not matched")
    void should_returnFalse_when_throwableIsUnrelatedOrNull() {
        assertThat(TransientDbFailures.isDbConnectionFailure(new IllegalStateException("x", new IllegalArgumentException()))).isFalse();
        assertThat(TransientDbFailures.isDbConnectionFailure(null)).isFalse();
    }

    @Test
    @DisplayName("cyclic cause chain terminates; root is the last distinct cause")
    void should_terminate_when_causeChainHasCycle() {
        RuntimeException a = new RuntimeException("a");
        RuntimeException b = new RuntimeException("b", a);
        a.initCause(b);

        assertThat(TransientDbFailures.isDbConnectionFailure(a)).isFalse();
        assertThat(TransientDbFailures.rootCause(a)).isSameAs(b);
    }

    @Test
    @DisplayName("connection type deeper than MAX_DEPTH is not reached")
    void should_notReachConnectionType_when_beyondMaxDepth() {
        Throwable t = new SQLTransientConnectionException("deep");
        for (int i = 0; i < TransientDbFailures.MAX_DEPTH + 5; i++) {
            t = new RuntimeException("w" + i, t);
        }

        assertThat(TransientDbFailures.isDbConnectionFailure(t)).isFalse();
    }

    private static Throwable sentryOutageChain() {
        var socket = new SocketTimeoutException("Read timed out");
        var psql = new SQLException("An I/O error occurred while sending to the backend.", "08006", socket);
        var hikari = new SQLTransientConnectionException("HikariPool-1 - Connection is not available, request timed out after 30000ms.", psql);
        var hibernate = new JDBCConnectionException("unable to obtain isolated JDBC connection", hikari);
        return new CannotCreateTransactionException("Could not open JPA EntityManager for transaction", hibernate);
    }

    @Test
    @DisplayName("Sentry chain CannotCreateTransaction <- JDBCConnection <- SQLTransientConnection <- SQLException(08006) <- SocketTimeout is matched, root is SocketTimeoutException")
    void should_classifyTransientAndFindRoot_when_sentryCannotCreateTransactionChain() {
        Throwable chain = sentryOutageChain();

        assertThat(TransientDbFailures.isDbConnectionFailure(chain)).isTrue();
        assertThat(TransientDbFailures.rootCause(chain)).isInstanceOf(SocketTimeoutException.class);
    }

    @Test
    @DisplayName("Sentry chain: Hibernate + SQL + SocketTimeout alone (no Spring/Hikari wrapper) is matched via the socket timeout")
    void should_returnTrue_when_onlyPsqlAndSocketTimeoutRemain() {
        var chain = new JDBCConnectionException("x", new SQLException("io", "08006",
                new SocketTimeoutException("Read timed out")));

        assertThat(TransientDbFailures.isDbConnectionFailure(chain)).isTrue();
    }

    @Test
    @DisplayName("DataAccessResourceFailureException wrapping a Hikari timeout is matched, root is the SQLTransientConnectionException")
    void should_classifyTransient_when_dataAccessResourceFailureWrapsHikariTimeout() {
        var hikari = new SQLTransientConnectionException("HikariPool-1 - Connection is not available, request timed out after 30000ms.");
        var chain = new DataAccessResourceFailureException("Failed to obtain JDBC Connection", hikari);

        assertThat(TransientDbFailures.isDbConnectionFailure(chain)).isTrue();
        assertThat(TransientDbFailures.rootCause(chain)).isSameAs(hikari);
    }

    @Test
    @DisplayName("DataIntegrityViolation wrapping a non-transient SQLException (unique violation) is NOT transient")
    void should_returnFalse_when_integrityViolationWrapsPlainPsqlException() {
        var chain = new DataIntegrityViolationException("dup",
                new SQLException("duplicate key", "23505"));

        assertThat(TransientDbFailures.isDbConnectionFailure(chain)).isFalse();
        assertThat(TransientDbFailures.rootCause(chain)).isInstanceOf(SQLException.class);
    }

    @Test
    @DisplayName("rootCause of a throwable without a cause is the throwable itself")
    void should_returnSelf_when_noCause() {
        var t = new IllegalStateException("alone");

        assertThat(TransientDbFailures.rootCause(t)).isSameAs(t);
    }
}
