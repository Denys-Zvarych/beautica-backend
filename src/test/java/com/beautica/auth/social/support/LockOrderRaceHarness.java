package com.beautica.auth.social.support;

import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.awaitility.core.ConditionTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * B687 (D10) — forces the order of two real requests that both take one {@code users} row lock: the test holds the lock,
 * starts {@code first} and waits until Postgres shows it queued, starts {@code second} and waits until both are queued,
 * then commits. Row-lock waiters are served in arrival order. No sleep and no spy.
 */
public final class LockOrderRaceHarness {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate holder;

    public LockOrderRaceHarness(JdbcTemplate jdbc, TransactionTemplate holder) {
        this.jdbc = jdbc;
        this.holder = holder;
    }

    /** Outcome: the two responses and whether both were seen queued behind the lock. */
    public record Race<A, B>(A first, B second, boolean bothQueued) {
    }

    public <A, B> Race<A, B> run(Runnable takeLock, Supplier<A> first, Supplier<B> second) throws Exception {
        List<CompletableFuture<?>> started = new java.util.ArrayList<>();
        boolean[] queued = new boolean[1];
        holder.executeWithoutResult(status -> {
            takeLock.run();
            CompletableFuture<A> a = CompletableFuture.supplyAsync(first);
            started.add(a);
            boolean firstQueued = waiters(1, a);
            CompletableFuture<B> b = CompletableFuture.supplyAsync(second);
            started.add(b);
            queued[0] = firstQueued && waiters(2, b);
        });
        @SuppressWarnings("unchecked")
        A a = (A) started.get(0).get(20, TimeUnit.SECONDS);
        @SuppressWarnings("unchecked")
        B b = (B) started.get(1).get(20, TimeUnit.SECONDS);
        return new Race<>(a, b, queued[0]);
    }

    private boolean waiters(int atLeast, CompletableFuture<?> newest) {
        try {
            await().pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(20)).atMost(Duration.ofSeconds(2))
                    .until(() -> newest.isDone() || jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity "
                            + "WHERE datname = current_database() AND pid <> pg_backend_pid() "
                            + "AND wait_event_type = 'Lock' AND cardinality(pg_blocking_pids(pid)) > 0",
                            Integer.class) >= atLeast);
        } catch (ConditionTimeoutException notQueued) {
            return false;
        }
        return !newest.isDone();
    }
}
