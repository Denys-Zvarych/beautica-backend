package com.beautica.common.repository;

import com.zaxxer.hikari.HikariConfigMXBean;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.SQLException;

/**
 * "Would Hikari hand over a connection without waiting?" — for optional reads that must never queue for one.
 * A best-effort snapshot: another request may take the connection between the check and the acquisition, so the
 * worst case is one wait up to the pool's {@code connection-timeout}. A non-Hikari {@link DataSource} (none today)
 * skips the check.
 */
@Component
public class ConnectionPoolProbe {

    @Nullable
    private final HikariDataSource hikariDataSource;

    public ConnectionPoolProbe(DataSource dataSource) {
        this.hikariDataSource = hikariOf(dataSource);
    }

    /** True when a connection is idle, or the pool is below its maximum size and would open a new one. */
    public boolean canAcquireWithoutWaiting() {
        if (hikariDataSource == null) {
            return true;
        }
        HikariPoolMXBean pool = hikariDataSource.getHikariPoolMXBean();
        // null = pool not started yet.
        if (pool == null || pool.getIdleConnections() > 0) {
            return true;
        }
        // No idle connection, but below max Hikari opens a new one instead of queueing.
        HikariConfigMXBean config = hikariDataSource.getHikariConfigMXBean();
        return pool.getTotalConnections() < config.getMaximumPoolSize();
    }

    @Nullable
    private static HikariDataSource hikariOf(DataSource dataSource) {
        try {
            return dataSource.isWrapperFor(HikariDataSource.class)
                    ? dataSource.unwrap(HikariDataSource.class)
                    : null;
        } catch (SQLException notUnwrappable) {
            return null;
        }
    }
}
