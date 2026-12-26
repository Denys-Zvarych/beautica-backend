package com.beautica.notification.repository;

import com.beautica.AbstractDataJpaTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("NotificationOutboxRepository.findOldestEligiblePendingAt — Testcontainers (phase 668)")
class OutboxOldestPendingQueryIT extends AbstractDataJpaTest {

    @Autowired
    private NotificationOutboxRepository repo;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void cleanOutbox() {
        jdbc.execute("DELETE FROM notification_outbox");
    }

    private void insert(String status, Instant createdAt, Instant notBefore) {
        jdbc.update("""
                INSERT INTO notification_outbox (id, event_type, aggregate_id, status, attempts, created_at, updated_at, not_before)
                VALUES (gen_random_uuid(), 'NEW_BOOKING', gen_random_uuid(), ?, 0, ?, ?, ?)
                """, status, Timestamp.from(createdAt), Timestamp.from(createdAt),
                notBefore == null ? null : Timestamp.from(notBefore));
    }

    private static Instant minutesAgo(long minutes) {
        return Instant.now().minus(minutes, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MICROS);
    }

    @Test
    @DisplayName("empty table returns empty")
    void should_returnEmpty_when_tableEmpty() {
        assertThat(repo.findOldestEligiblePendingAt()).isEmpty();
    }

    @Test
    @DisplayName("SENT, DEAD and PROCESSING rows are ignored")
    void should_ignoreNonPendingRows() {
        insert("SENT", minutesAgo(100), null);
        insert("DEAD", minutesAgo(100), null);
        insert("PROCESSING", minutesAgo(100), null);

        assertThat(repo.findOldestEligiblePendingAt()).isEmpty();
    }

    @Test
    @DisplayName("a future not_before is ignored")
    void should_ignoreRow_when_notBeforeInFuture() {
        insert("PENDING", minutesAgo(100), Instant.now().plus(1, ChronoUnit.HOURS));

        assertThat(repo.findOldestEligiblePendingAt()).isEmpty();
    }

    @Test
    @DisplayName("a past not_before returns not_before, not created_at")
    void should_returnNotBefore_when_notBeforeInPast() {
        Instant notBefore = minutesAgo(10);
        insert("PENDING", minutesAgo(100), notBefore);

        assertThat(repo.findOldestEligiblePendingAt()).contains(notBefore);
    }

    @Test
    @DisplayName("a NULL not_before returns created_at")
    void should_returnCreatedAt_when_notBeforeNull() {
        Instant createdAt = minutesAgo(30);
        insert("PENDING", createdAt, null);

        assertThat(repo.findOldestEligiblePendingAt()).contains(createdAt);
    }

    @Test
    @DisplayName("with several rows the minimum is returned")
    void should_returnMinimum_when_severalRows() {
        Instant oldest = minutesAgo(50);
        insert("PENDING", minutesAgo(5), null);
        insert("PENDING", oldest, null);
        insert("PENDING", minutesAgo(100), minutesAgo(20));

        assertThat(repo.findOldestEligiblePendingAt()).contains(oldest);
    }

    @Test
    @DisplayName("R1: an older deferred row whose not_before precedes a newer plain row's created_at wins")
    void should_returnDeferredNotBefore_when_olderDeferredRowBeatsNewerPlainRow() {
        Instant notBefore = minutesAgo(40);
        insert("PENDING", minutesAgo(100), notBefore);
        insert("PENDING", minutesAgo(30), null);

        assertThat(repo.findOldestEligiblePendingAt()).contains(notBefore);
    }

    @Test
    @DisplayName("R1: a newer plain row wins when the older deferred row's not_before is later than its created_at")
    void should_returnPlainCreatedAt_when_deferredNotBeforeIsLaterThanPlainCreatedAt() {
        Instant plainCreatedAt = minutesAgo(30);
        insert("PENDING", minutesAgo(100), minutesAgo(10));
        insert("PENDING", plainCreatedAt, null);

        assertThat(repo.findOldestEligiblePendingAt()).contains(plainCreatedAt);
    }

    @Test
    @DisplayName("R1: only deferred rows (no plain row) returns the minimum past not_before")
    void should_returnMinimumNotBefore_when_onlyDeferredRowsExist() {
        Instant earliest = minutesAgo(40);
        insert("PENDING", minutesAgo(100), minutesAgo(10));
        insert("PENDING", minutesAgo(90), earliest);

        assertThat(repo.findOldestEligiblePendingAt()).contains(earliest);
    }
}
