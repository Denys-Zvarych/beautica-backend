package com.beautica.common;

import org.hibernate.exception.JDBCConnectionException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTransientConnectionException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * Classifies a throwable (or any cause in its chain) as a database CONNECTION-level failure, i.e. the kind a short
 * Postgres restart or failover produces. Used to downgrade log noise only; never to change control flow.
 *
 * <p>Deliberately narrow: statement timeouts ({@code QueryTimeoutException}), lock/deadlock failures and any other
 * {@code TransientDataAccessException} are NOT matched (a job failing that way every tick must stay ERROR), and a
 * bare {@code SocketTimeoutException}/{@code ConnectException} (e.g. from an HTTP client) is NOT matched on its own.
 * A real DB outage always carries one of the connection types below in its chain, so sockets need no separate rule.
 *
 * <p>{@code DataAccessResourceFailureException} and {@code CannotCreateTransactionException} are NOT matched on their
 * own: Spring maps Postgres SQLState classes 53/54/57/58 (disk full, too many connections, operator intervention) to
 * the former and the latter can wrap non-connection failures. A statement timeout (57014) is the exception: it becomes
 * a {@code QueryTimeoutException}. {@code DataAccessResourceFailureException} and
 * {@code CannotCreateTransactionException} match only through a connection-level cause deeper in the chain, or any
 * {@link SQLException} whose SQLState is in class 08 (connection exception).
 */
public final class TransientDbFailures {

    /** Upper bound on the cause walk; real chains are a handful deep. */
    static final int MAX_DEPTH = 20;

    /** SQLState class 08 = connection exception. */
    private static final String CONNECTION_SQLSTATE_CLASS = "08";

    private TransientDbFailures() {
    }

    public static boolean isDbConnectionFailure(Throwable throwable) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = throwable;
        for (int depth = 0; current != null && depth < MAX_DEPTH && seen.add(current); depth++) {
            if (isConnectionType(current)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /** Innermost cause (cycle/depth guarded); the throwable itself when it has no cause. */
    public static Throwable rootCause(Throwable throwable) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = throwable;
        for (int depth = 0; depth < MAX_DEPTH; depth++) {
            seen.add(current);
            Throwable next = current.getCause();
            if (next == null || seen.contains(next)) {
                break;
            }
            current = next;
        }
        return current;
    }

    private static boolean isConnectionType(Throwable t) {
        return t instanceof CannotGetJdbcConnectionException
                || t instanceof JDBCConnectionException
                || t instanceof SQLTransientConnectionException
                || t instanceof SQLNonTransientConnectionException
                || hasConnectionSqlState(t);
    }

    private static boolean hasConnectionSqlState(Throwable t) {
        if (!(t instanceof SQLException sql)) {
            return false;
        }
        String state = sql.getSQLState();
        return state != null && state.startsWith(CONNECTION_SQLSTATE_CLASS);
    }
}
