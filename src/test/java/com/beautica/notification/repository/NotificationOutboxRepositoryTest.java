package com.beautica.notification.repository;

import com.beautica.AbstractDataJpaTest;
import com.beautica.notification.entity.NotificationOutboxEntry;
import com.beautica.notification.entity.OutboxEventType;
import com.beautica.notification.entity.OutboxStatus;
import jakarta.validation.ConstraintViolationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jpa.test.autoconfigure.TestEntityManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Repository-layer tests for {@link NotificationOutboxRepository}.
 *
 * <p>Covers the three MEDIUM and two LOW QA findings from Phase 5.4:
 * <ul>
 *   <li>MEDIUM-1: {@code claimPendingBatch} must throw when called without an active transaction.</li>
 *   <li>MEDIUM-2: {@code claimPendingBatch} must return only PENDING rows in {@code created_at ASC} order.</li>
 *   <li>MEDIUM-3: {@code claimPendingBatch} must honour the caller-supplied limit.</li>
 *   <li>LOW-1: default {@code status} and {@code attempts} values are applied at persist time.</li>
 *   <li>LOW-2: {@code countByStatus} returns accurate per-status counts.</li>
 * </ul>
 *
 * <p>Extends {@link AbstractDataJpaTest} so the PostgreSQL container is shared across
 * {@code @DataJpaTest} slice tests within the JVM. Slice annotations
 * ({@code @DataJpaTest}, {@code @AutoConfigureTestDatabase}, {@code @Testcontainers},
 * {@code @ActiveProfiles}) live on the base class.
 *
 * <p>Uses a real PostgreSQL container so that {@code FOR UPDATE SKIP LOCKED} and
 * {@code CHECK} constraints execute exactly as in production.
 *
 * <p>{@code MethodValidationPostProcessor} is imported by {@link AbstractDataJpaTest} so
 * the {@code @Validated} guard on
 * {@link NotificationOutboxRepository#claimPendingBatch(int)} fires inside the slice
 * context. Without that bean the {@code @DataJpaTest} slice would silently mask Bean
 * Validation regressions in this test, because Spring Boot's full
 * {@code ValidationAutoConfiguration} is not loaded by the slice.
 */
class NotificationOutboxRepositoryTest extends AbstractDataJpaTest {

    @Autowired
    private NotificationOutboxRepository repo;

    @Autowired
    private TestEntityManager em;

    /**
     * {@code @DataJpaTest} auto-configures {@link JdbcTemplate} pointing at the same DataSource.
     * Used to insert rows with explicit {@code created_at} values, bypassing
     * Hibernate's {@code @CreationTimestamp} so that ordering tests are deterministic.
     */
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void cleanOutbox() {
        jdbcTemplate.execute("DELETE FROM notification_outbox");
    }

    // ── MEDIUM-1 ──────────────────────────────────────────────────────────────

    /**
     * MEDIUM-1: Verifies that {@code Propagation.MANDATORY} on {@code claimPendingBatch}
     * is enforced at runtime.
     *
     * <p>{@code @DataJpaTest} wraps every test in a transaction by default.
     * {@code @Transactional(propagation = NOT_SUPPORTED)} suspends that transaction for
     * this test method only, so the call to {@code claimPendingBatch} is made with no
     * active transaction present. Spring's transaction interceptor on the repository proxy
     * must throw {@link IllegalTransactionStateException} immediately.
     *
     * <p>Rows are seeded via {@link JdbcTemplate} before suspending the transaction;
     * the JDBC insert is committed by the test framework's per-test rollback mechanism.
     */
    @Test
    @DisplayName("claiming a batch outside a transaction is rejected with IllegalTransactionStateException")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void should_throwIllegalTransactionStateException_when_claimCalledWithoutTransaction() {
        // Arrange — seed one PENDING row via raw JDBC (no JPA/Hibernate involvement needed;
        // the row just needs to exist so the query is meaningful).
        jdbcTemplate.update(
                "INSERT INTO notification_outbox (id, event_type, aggregate_id, status, attempts) "
                        + "VALUES (gen_random_uuid(), 'NEW_BOOKING', gen_random_uuid(), 'PENDING', 0)"
        );

        // Act + Assert — must throw because no active transaction is present.
        assertThatThrownBy(() -> repo.claimPendingBatch(5))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    // ── Push priority (phase 367 audit 3, finding 1) ───────────────────────────

    @Test
    @DisplayName("e-mail backlog larger than the batch — push rows are still claimed (no starvation behind deferred e-mail)")
    void should_dispatchPushRows_when_emailBacklogExceedsBatchAndBreakerOpen() {
        // Arrange — 60 older e-mail rows (a backlog > the 50-row batch), then 1 newer push row.
        Instant t0 = Instant.parse("2026-01-01T10:00:00Z");
        for (int i = 0; i < 60; i++) {
            insertOutboxRow(UUID.randomUUID(), OutboxEventType.NEW_BOOKING, "PENDING", t0.plusSeconds(i));
        }
        UUID pushId = UUID.randomUUID();
        insertOutboxRow(pushId, OutboxEventType.INAPP_PUSH, "PENDING", t0.plusSeconds(100));

        // Act — tick 1: the claim must include the push row despite 60 older e-mails ahead of it.
        List<NotificationOutboxEntry> tick1 = repo.claimPendingBatch(50);
        // The worker defers the e-mails back to PENDING (breaker open) and marks the push SENT.
        jdbcTemplate.update("UPDATE notification_outbox SET status = 'PENDING' "
                + "WHERE status = 'PROCESSING' AND event_type <> 'INAPP_PUSH'");
        jdbcTemplate.update("UPDATE notification_outbox SET status = 'SENT' WHERE id = ?", pushId);
        List<NotificationOutboxEntry> tick2 = repo.claimPendingBatch(50);

        // Assert
        assertThat(tick1).hasSize(50);
        assertThat(tick1).extracting(NotificationOutboxEntry::getId).contains(pushId);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM notification_outbox WHERE id = ?", String.class, pushId)).isEqualTo("SENT");
        assertThat(tick2).hasSize(50).extracting(NotificationOutboxEntry::getId).doesNotContain(pushId);
    }

    @Test
    @DisplayName("push and e-mail rows pending — push rows claimed first, then e-mail oldest-first")
    void should_claimPushRowsFirstThenOldestEmails_when_pushAndEmailRowsPending() {
        // Arrange — 3 old e-mails, 2 newer push rows; limit 4 -> both pushes + the 2 oldest e-mails.
        Instant t0 = Instant.parse("2026-01-01T10:00:00Z");
        UUID e1 = UUID.randomUUID();
        UUID e2 = UUID.randomUUID();
        UUID e3 = UUID.randomUUID();
        UUID p1 = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();
        insertOutboxRow(e1, OutboxEventType.NEW_BOOKING, "PENDING", t0);
        insertOutboxRow(e2, OutboxEventType.STATUS_CHANGED, "PENDING", t0.plusSeconds(1));
        insertOutboxRow(e3, OutboxEventType.STATUS_CHANGED, "PENDING", t0.plusSeconds(2));
        insertOutboxRow(p1, OutboxEventType.INAPP_PUSH, "PENDING", t0.plusSeconds(10));
        insertOutboxRow(p2, OutboxEventType.INAPP_PUSH, "PENDING", t0.plusSeconds(11));

        // Act
        List<NotificationOutboxEntry> claimed = repo.claimPendingBatch(4);

        // Assert — the set is push-first-claimed; the returned order is push first, then oldest e-mails
        assertThat(claimed).extracting(NotificationOutboxEntry::getId).containsExactly(p1, p2, e1, e2);
    }

    // ── Telegram rows capped, on top, after push (phase 772 D19) ─────────────────────────

    @Test
    @DisplayName("60 older Telegram rows + 1 newer e-mail: exactly 10 Telegram rows are claimed, and the e-mail comes last")
    void should_claimTenTelegramRowsThenEmail_when_telegramBacklogAhead() {
        Instant t0 = Instant.parse("2026-01-01T10:00:00Z");
        for (int i = 0; i < 60; i++) {
            insertOutboxRow(UUID.randomUUID(), OutboxEventType.INAPP_TELEGRAM, "PENDING", t0.plusSeconds(i));
        }
        UUID emailId = UUID.randomUUID();
        insertOutboxRow(emailId, OutboxEventType.NEW_BOOKING, "PENDING", t0.plusSeconds(100));

        List<NotificationOutboxEntry> claimed = repo.claimPendingBatch(50);

        assertThat(claimed).hasSize(11);
        assertThat(claimed.get(10).getId()).isEqualTo(emailId);
        assertThat(claimed.subList(0, 10))
                .allSatisfy(e -> assertThat(e.getEventType()).isEqualTo(OutboxEventType.INAPP_TELEGRAM));
    }

    @Test
    @DisplayName("order is push, Telegram, others; a deferred Telegram row is not claimed")
    void should_orderPushTelegramThenOthers_when_batchMixed() {
        Instant t0 = Instant.parse("2026-01-01T10:00:00Z");
        UUID deferred = UUID.randomUUID();
        insertOutboxRow(deferred, OutboxEventType.INAPP_TELEGRAM, "PENDING", t0.minusSeconds(5));
        repo.deferPendingRow(deferred, 15);
        UUID telegram = UUID.randomUUID();
        insertOutboxRow(telegram, OutboxEventType.INAPP_TELEGRAM, "PENDING", t0);
        UUID secondTelegram = UUID.randomUUID();
        insertOutboxRow(secondTelegram, OutboxEventType.INAPP_TELEGRAM, "PENDING", t0.plusSeconds(1));
        UUID push = UUID.randomUUID();
        insertOutboxRow(push, OutboxEventType.INAPP_PUSH, "PENDING", t0.plusSeconds(2));
        UUID email = UUID.randomUUID();
        insertOutboxRow(email, OutboxEventType.NEW_BOOKING, "PENDING", t0.plusSeconds(3));

        List<NotificationOutboxEntry> claimed = repo.claimPendingBatch(3);

        assertThat(claimed).extracting(NotificationOutboxEntry::getId).containsExactly(push, telegram, secondTelegram, email);
    }

    @Test
    @DisplayName("50 pending e-mails do not shut Telegram out: 2 Telegram rows come on top")
    void should_claimTelegramOnTop_when_emailsFillTheBatch() {
        Instant t0 = Instant.parse("2026-01-01T10:00:00Z");
        for (int i = 0; i < 50; i++) {
            insertOutboxRow(UUID.randomUUID(), OutboxEventType.NEW_BOOKING, "PENDING", t0.plusSeconds(i));
        }
        insertOutboxRow(UUID.randomUUID(), OutboxEventType.INAPP_TELEGRAM, "PENDING", t0.plusSeconds(100));
        insertOutboxRow(UUID.randomUUID(), OutboxEventType.INAPP_TELEGRAM, "PENDING", t0.plusSeconds(101));

        List<NotificationOutboxEntry> claimed = repo.claimPendingBatch(50);

        assertThat(claimed).hasSize(52);
        assertThat(claimed.subList(0, 2))
                .allSatisfy(e -> assertThat(e.getEventType()).isEqualTo(OutboxEventType.INAPP_TELEGRAM));
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED) // reclaim commits on its own transaction
    @DisplayName("a stranded INAPP_TELEGRAM row is dead-lettered by reclaim, never requeued")
    void should_setToDead_when_strandedTelegramRowReclaimed() {
        Instant t0 = Instant.parse("2026-01-01T10:00:00Z");
        UUID telegram = UUID.randomUUID();
        UUID email = UUID.randomUUID();
        insertOutboxRow(telegram, OutboxEventType.INAPP_TELEGRAM, "PROCESSING", t0);
        insertOutboxRow(email, OutboxEventType.NEW_BOOKING, "PROCESSING", t0);

        repo.reclaimStaleProcessingRows(t0.plusSeconds(60), 3, "test-reclaim");

        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM notification_outbox WHERE id = ?", String.class, telegram)).isEqualTo("DEAD");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM notification_outbox WHERE id = ?", String.class, email)).isEqualTo("PENDING");
        jdbcTemplate.update("DELETE FROM notification_outbox");
    }

    // ── SMS-backpressure deferral (phase 390 D11) ─────────────────────────────

    @Test
    @DisplayName("Phase 390 D11: >= batch-size SMS-deferred rows at the head no longer starve newer e-mail rows")
    void should_claimNewerEmailRows_when_batchSizeDeferredSmsRowsAtHead() {
        // Arrange — 60 older rows (> the 50-row batch) deferred by SMS backpressure, then 3 newer e-mails.
        Instant t0 = Instant.parse("2026-01-01T10:00:00Z");
        for (int i = 0; i < 60; i++) {
            UUID smsId = UUID.randomUUID();
            insertOutboxRow(smsId, OutboxEventType.STATUS_CHANGED, "PENDING", t0.plusSeconds(i));
            repo.deferPendingRow(smsId, 15);
        }
        List<UUID> emailIds = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        for (int i = 0; i < emailIds.size(); i++) {
            insertOutboxRow(emailIds.get(i), OutboxEventType.NEW_BOOKING, "PENDING", t0.plusSeconds(100 + i));
        }

        // Act
        List<NotificationOutboxEntry> claimed = repo.claimPendingBatch(50);

        // Assert — only the newer e-mails; the deferred rows stay PENDING with attempts untouched
        assertThat(claimed).extracting(NotificationOutboxEntry::getId).containsExactlyElementsOf(emailIds);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM notification_outbox WHERE status = 'PENDING' AND attempts = 0 "
                        + "AND not_before > now()", Long.class)).isEqualTo(60L);
    }

    @Test
    @DisplayName("Phase 390 D11: a deferred row is claimed oldest-first again once its not_before has passed")
    void should_claimDeferredRowOldestFirst_when_notBeforeHasPassed() {
        // Arrange — a deferred row whose window has elapsed, a newer undeferred row, a still-deferred row.
        Instant t0 = Instant.parse("2026-01-01T10:00:00Z");
        UUID elapsed = UUID.randomUUID();
        UUID fresh = UUID.randomUUID();
        UUID stillDeferred = UUID.randomUUID();
        insertOutboxRow(stillDeferred, OutboxEventType.STATUS_CHANGED, "PENDING", t0.minusSeconds(10));
        insertOutboxRow(elapsed, OutboxEventType.STATUS_CHANGED, "PENDING", t0);
        insertOutboxRow(fresh, OutboxEventType.NEW_BOOKING, "PENDING", t0.plusSeconds(1));
        repo.deferPendingRow(stillDeferred, 15);
        jdbcTemplate.update("UPDATE notification_outbox SET not_before = now() - interval '1 second' WHERE id = ?",
                elapsed);

        // Act
        List<NotificationOutboxEntry> claimed = repo.claimPendingBatch(50);

        // Assert
        assertThat(claimed).extracting(NotificationOutboxEntry::getId).containsExactly(elapsed, fresh);
    }

    @Test
    @DisplayName("Phase 390 D11: deferPendingRow outside a transaction is rejected (must ride persistOne's tx)")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void should_throwIllegalTransactionStateException_when_deferCalledWithoutTransaction() {
        // Act + Assert
        assertThatThrownBy(() -> repo.deferPendingRow(UUID.randomUUID(), 15))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    // ── MEDIUM-2 ──────────────────────────────────────────────────────────────

    /**
     * MEDIUM-2: Verifies that {@code claimPendingBatch} claims only rows that WERE PENDING
     * and that they arrive in {@code created_at ASC} (oldest-first) order.
     *
     * <p>Rows are inserted with explicit {@code created_at} values one second apart via
     * {@link JdbcTemplate} to guarantee deterministic ordering regardless of clock
     * resolution inside the container.
     *
     * <p>Post atomic-claim fix (MEDIUM concurrency defect), a claimed row's returned
     * {@code status} is {@link OutboxStatus#PROCESSING}, not {@code PENDING} — the claim
     * statement flips it in the same transaction that claims it. This is asserted both in
     * memory (the entity objects returned by the call) and independently via a fresh read
     * through {@link JdbcTemplate}, to prove the flip is actually durable in the row, not just
     * an artefact of Hibernate echoing back the RETURNING clause.
     */
    @Test
    @DisplayName("claiming returns only PENDING rows, oldest first, when other statuses exist")
    void should_returnOnlyPendingRows_inCreatedAtAscOrder_when_mixedStatusRowsExist() {
        // Arrange — explicit timestamps guarantee strict ordering.
        Instant t0 = Instant.parse("2026-01-01T10:00:00Z");
        Instant t1 = t0.plusSeconds(1);
        Instant t2 = t1.plusSeconds(1);
        Instant t3 = t2.plusSeconds(1);
        Instant t4 = t3.plusSeconds(1);

        UUID pendingId1 = UUID.randomUUID();
        UUID pendingId2 = UUID.randomUUID();
        UUID pendingId3 = UUID.randomUUID();

        // 1 SENT row (t0) — must be excluded from results.
        insertOutboxRow(UUID.randomUUID(), OutboxEventType.NEW_BOOKING, "SENT", t0);
        // 1 DEAD row (t1) — must be excluded from results.
        insertOutboxRow(UUID.randomUUID(), OutboxEventType.STATUS_CHANGED, "DEAD", t1);
        // 3 PENDING rows at t2, t3, t4 — must all appear in ascending order.
        insertOutboxRow(pendingId1, OutboxEventType.NEW_BOOKING, "PENDING", t2);
        insertOutboxRow(pendingId2, OutboxEventType.STATUS_CHANGED, "PENDING", t3);
        insertOutboxRow(pendingId3, OutboxEventType.CLIENT_CANCELLED, "PENDING", t4);

        // Act
        List<NotificationOutboxEntry> result = repo.claimPendingBatch(10);

        // Assert — count, atomic status flip, and ascending order.
        assertThat(result).hasSize(3);
        assertThat(result)
                .as("claim must flip status to PROCESSING atomically, not leave it PENDING")
                .allMatch(e -> e.getStatus() == OutboxStatus.PROCESSING);
        assertThat(result)
                .extracting(NotificationOutboxEntry::getId)
                .containsExactly(pendingId1, pendingId2, pendingId3);
        assertThat(result)
                .extracting(e -> e.getCreatedAt().toEpochMilli())
                .isSorted();

        // Independent DB-level read (bypassing the persistence context) proves the flip is
        // durable within the transaction, not just an in-memory echo of the RETURNING clause.
        List<String> statusesInDb = jdbcTemplate.queryForList(
                "SELECT status FROM notification_outbox WHERE id IN (?, ?, ?)",
                String.class, pendingId1, pendingId2, pendingId3);
        assertThat(statusesInDb).containsOnly("PROCESSING");
    }

    // ── MEDIUM-3 ──────────────────────────────────────────────────────────────

    /**
     * MEDIUM-3: Verifies that {@code claimPendingBatch} respects the {@code LIMIT} clause
     * when the number of eligible PENDING rows exceeds the caller-supplied limit.
     */
    @Test
    @DisplayName("claiming never returns more rows than the requested limit")
    void should_respectLimit_when_pendingRowsExceedLimit() {
        // Arrange — 5 PENDING rows, limit = 2.
        Instant base = Instant.parse("2026-02-01T08:00:00Z");
        for (int i = 0; i < 5; i++) {
            insertOutboxRow(UUID.randomUUID(), OutboxEventType.NEW_BOOKING, "PENDING",
                    base.plusSeconds(i));
        }

        // Act
        List<NotificationOutboxEntry> result = repo.claimPendingBatch(2);

        // Assert
        assertThat(result).hasSize(2);
    }

    // ── Bean Validation regression ────────────────────────────────────────────

    /**
     * Regression test for the {@code @Validated} guard on {@link NotificationOutboxRepository}.
     *
     * <p>Asserts that {@link MethodValidationPostProcessor}-driven Bean Validation rejects
     * out-of-range {@code limit} values via {@link ConstraintViolationException} before the
     * JPQL fires. Without this test a future refactor (e.g. removing {@code @Validated} from
     * the repository interface, switching to a non-proxied repository implementation, or
     * dropping {@code @Min}/{@code @Max}) would silently neutralise the guard with no
     * green/red signal.
     *
     * <p>Tested values:
     * <ul>
     *   <li>{@code 0} — fails {@code @Min(1)}; would have returned an empty list silently.</li>
     *   <li>{@code -1} — fails {@code @Min(1)}; PostgreSQL would have rejected with a parse error,
     *       leaking implementation detail.</li>
     *   <li>{@code 501} — fails {@code @Max(500)}; first value above the cap.</li>
     *   <li>{@link Integer#MAX_VALUE} — fails {@code @Max(500)}; sanity check on the upper bound.</li>
     * </ul>
     *
     * <p>The {@code @Transactional} on this test is required because
     * {@link NotificationOutboxRepository#claimPendingBatch(int)} declares
     * {@link Propagation#MANDATORY}; the validation interceptor runs on the proxy
     * <strong>before</strong> the transactional interceptor delegates to the JPQL,
     * so an active transaction is needed for the repository proxy to be entered.
     * (Even without a transaction the validation would still fire for
     * {@code IllegalTransactionStateException} sequencing reasons — we want to assert the
     * validation specifically, so we run it inside an active transaction.)
     */
    @ParameterizedTest
    @ValueSource(ints = {0, -1, 501, Integer.MAX_VALUE})
    @DisplayName("Rejects out-of-range limit values with ConstraintViolationException (Bean Validation guard)")
    void should_throwConstraintViolationException_when_claimPendingBatchLimitOutOfRange(int badLimit) {
        // Service-layer validation runs through MethodValidationPostProcessor.
        // The repository proxy must reject before the JPQL fires.
        assertThatThrownBy(() -> repo.claimPendingBatch(badLimit))
                .isInstanceOf(ConstraintViolationException.class);
    }

    // ── Phase 18.1 — REVIEW_REQUESTED event type + chk_outbox_event (V109) ──────

    /**
     * V109 widened {@code chk_outbox_event} to admit {@code REVIEW_REQUESTED}. This test proves
     * a {@code REVIEW_REQUESTED} row with a non-null {@code aggregate_id} both satisfies the CHECK
     * and round-trips through the {@code @Enumerated(STRING)} mapping unchanged.
     */
    @Test
    @DisplayName("a REVIEW_REQUESTED outbox entry is saved and read back")
    void should_persistReviewRequestedEntry_when_eventTypeIsReviewRequested() {
        // Arrange
        UUID bookingId = UUID.randomUUID();
        NotificationOutboxEntry entry = NotificationOutboxEntry.builder()
                .eventType(OutboxEventType.REVIEW_REQUESTED)
                .aggregateId(bookingId)
                .build();

        // Act
        NotificationOutboxEntry persisted = em.persistAndFlush(entry);
        em.clear();

        NotificationOutboxEntry reloaded = em.find(NotificationOutboxEntry.class, persisted.getId());

        // Assert
        assertThat(reloaded).isNotNull();
        assertThat(reloaded.getEventType()).isEqualTo(OutboxEventType.REVIEW_REQUESTED);
        assertThat(reloaded.getAggregateId()).isEqualTo(bookingId);
    }

    /**
     * The {@code chk_outbox_event} CHECK must still reject an unknown event_type value — proving
     * V109 replaced the constraint rather than dropping it. A raw JDBC insert with a bogus value
     * must fail with a data-integrity violation.
     */
    @Test
    @DisplayName("inserting an unknown event type is rejected by the database check constraint")
    void should_rejectBogusEventType_when_insertViolatesChkOutboxEvent() {
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO notification_outbox (id, event_type, aggregate_id, status, attempts) "
                        + "VALUES (gen_random_uuid(), 'BOGUS_EVENT', gen_random_uuid(), 'PENDING', 0)"))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    // ── LOW-1 ─────────────────────────────────────────────────────────────────

    /**
     * LOW-1: Verifies that {@code @Builder.Default} fields ({@code status} and
     * {@code attempts}) are populated with their expected defaults when a builder
     * caller omits those fields.
     */
    @Test
    @DisplayName("a new entry defaults to PENDING status with zero attempts")
    void should_persistEntry_with_defaultStatusAndAttempts() {
        // Arrange — only mandatory field set; rely on @Builder.Default for the rest.
        NotificationOutboxEntry entry = NotificationOutboxEntry.builder()
                .eventType(OutboxEventType.NEW_BOOKING)
                .aggregateId(UUID.randomUUID())
                .build();

        // Act
        NotificationOutboxEntry persisted = em.persistAndFlush(entry);
        em.clear();

        NotificationOutboxEntry reloaded = em.find(NotificationOutboxEntry.class, persisted.getId());

        // Assert
        assertThat(reloaded).isNotNull();
        assertThat(reloaded.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(reloaded.getAttempts()).isZero();
    }

    // ── LOW-2 ─────────────────────────────────────────────────────────────────

    /**
     * LOW-2: Verifies that {@code countByStatus} returns accurate per-status counts
     * when the outbox contains rows in multiple states.
     */
    @Test
    @DisplayName("rows are counted per status when several statuses exist")
    void should_countByStatus_when_mixedStatusRowsExist() {
        // Arrange — 2 PENDING + 1 SENT + 1 DEAD.
        Instant base = Instant.parse("2026-03-01T09:00:00Z");
        insertOutboxRow(UUID.randomUUID(), OutboxEventType.NEW_BOOKING, "PENDING", base);
        insertOutboxRow(UUID.randomUUID(), OutboxEventType.STATUS_CHANGED, "PENDING", base.plusSeconds(1));
        insertOutboxRow(UUID.randomUUID(), OutboxEventType.CLIENT_CANCELLED, "SENT", base.plusSeconds(2));
        insertOutboxRow(UUID.randomUUID(), OutboxEventType.NEW_BOOKING, "DEAD", base.plusSeconds(3));

        // Act + Assert
        assertThat(repo.countByStatus(OutboxStatus.PENDING)).isEqualTo(2L);
        assertThat(repo.countByStatus(OutboxStatus.SENT)).isEqualTo(1L);
        assertThat(repo.countByStatus(OutboxStatus.DEAD)).isEqualTo(1L);
    }

    // ── Purge query ───────────────────────────────────────────────────────────

    /**
     * Verifies {@link NotificationOutboxRepository#deleteTerminalBatchBefore}:
     * <ul>
     *   <li>Deletes SENT rows whose {@code updated_at} is before the cutoff.</li>
     *   <li>Deletes DEAD rows whose {@code updated_at} is before the cutoff.</li>
     *   <li>Preserves a recent SENT row whose {@code updated_at} is after the cutoff.</li>
     *   <li>Preserves a PENDING row regardless of age (status not in the delete set).</li>
     * </ul>
     *
     * <p>The {@code insertOutboxRow} helper sets {@code updated_at} equal to the supplied
     * {@code createdAt} timestamp via raw JDBC. Because
     * {@link NotificationOutboxRepository#deleteTerminalBatchBefore} is annotated
     * with {@code @Transactional(propagation = REQUIRES_NEW)}, it opens a new database
     * transaction that must be able to read the test rows. The {@code @DataJpaTest}
     * default outer transaction would keep the JDBC inserts uncommitted, making them
     * invisible to the {@code REQUIRES_NEW} inner transaction. Therefore this test
     * suspends the outer transaction with
     * {@code @Transactional(propagation = NOT_SUPPORTED)} so that all JDBC inserts are
     * auto-committed before the purge call. Post-purge verification uses
     * {@link JdbcTemplate} (which does not require an active transaction) rather than
     * {@link TestEntityManager}.
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @DisplayName("purge deletes old SENT and DEAD rows but keeps PENDING rows")
    void should_deleteSentAndDeadRowsOlderThanCutoff_andPreservePendingRows() {
        // Arrange
        Instant cutoff = Instant.now().minus(java.time.Duration.ofDays(30));
        Instant old    = cutoff.minusSeconds(3600);   // 1 hour before cutoff — must be deleted
        Instant recent = cutoff.plusSeconds(3600);    // 1 hour after cutoff  — must survive

        UUID oldSentId    = UUID.randomUUID();
        UUID oldDeadId    = UUID.randomUUID();
        UUID recentSentId = UUID.randomUUID();
        UUID oldPendingId = UUID.randomUUID();

        insertOutboxRow(oldSentId,    OutboxEventType.NEW_BOOKING,      "SENT",    old);
        insertOutboxRow(oldDeadId,    OutboxEventType.STATUS_CHANGED,   "DEAD",    old);
        insertOutboxRow(recentSentId, OutboxEventType.NEW_BOOKING,      "SENT",    recent);
        insertOutboxRow(oldPendingId, OutboxEventType.CLIENT_CANCELLED, "PENDING", old);

        // Act — REQUIRES_NEW inner transaction; rows are now auto-committed so they are visible.
        int deleted = repo.deleteTerminalBatchBefore(
                List.of(OutboxStatus.SENT.name(), OutboxStatus.DEAD.name()), cutoff, 100);

        // Assert — verify via JDBC so no transaction boundary issues with the persistence context.
        assertThat(deleted).as("exactly the two old terminal rows").isEqualTo(2);
        assertThat(rowExists(oldSentId))
                .as("old SENT row must be deleted by the purge query")
                .isFalse();
        assertThat(rowExists(oldDeadId))
                .as("old DEAD row must be deleted by the purge query")
                .isFalse();
        assertThat(rowExists(recentSentId))
                .as("recent SENT row must survive (updated_at is after the cutoff)")
                .isTrue();
        assertThat(rowExists(oldPendingId))
                .as("old PENDING row must survive (status not in the delete set)")
                .isTrue();

        // Cleanup — NOT_SUPPORTED means no rollback; we must delete manually.
        jdbcTemplate.update("DELETE FROM notification_outbox WHERE id IN (?, ?, ?, ?)",
                recentSentId, oldPendingId, oldSentId, oldDeadId);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @DisplayName("purge batch deletes at most `limit` rows, oldest first, in one set-based statement")
    void should_deleteAtMostLimitOldestFirst_when_backlogExceedsBatch() {
        // Arrange — three old SENT rows at distinct ages
        Instant cutoff = Instant.now().minus(java.time.Duration.ofDays(30));
        UUID oldest = UUID.randomUUID();
        UUID middle = UUID.randomUUID();
        UUID newest = UUID.randomUUID();
        insertOutboxRow(oldest, OutboxEventType.NEW_BOOKING, "SENT", cutoff.minusSeconds(3 * 3600));
        insertOutboxRow(middle, OutboxEventType.NEW_BOOKING, "SENT", cutoff.minusSeconds(2 * 3600));
        insertOutboxRow(newest, OutboxEventType.NEW_BOOKING, "SENT", cutoff.minusSeconds(3600));

        // Act
        int first = repo.deleteTerminalBatchBefore(List.of(OutboxStatus.SENT.name()), cutoff, 2);
        boolean newestSurvivedFirstBatch = rowExists(newest);
        int second = repo.deleteTerminalBatchBefore(List.of(OutboxStatus.SENT.name()), cutoff, 2);

        // Assert
        assertThat(first).as("a batch never exceeds its limit").isEqualTo(2);
        assertThat(rowExists(oldest)).isFalse();
        assertThat(rowExists(middle)).isFalse();
        assertThat(newestSurvivedFirstBatch).as("ordered by updated_at: the newest row is left for the next batch").isTrue();
        assertThat(second).as("the short batch that ends the worker's loop").isEqualTo(1);
        assertThat(rowExists(newest)).isFalse();
    }

    private boolean rowExists(UUID id) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM notification_outbox WHERE id = ?",
                Integer.class, id);
        return count != null && count > 0;
    }

    // ── Reclaim query (MEDIUM concurrency fix) ──────────────────────────────────

    /**
     * Verifies {@link NotificationOutboxRepository#reclaimStaleProcessingRows}: the crash-safety
     * half of the MEDIUM concurrency fix. A {@code PROCESSING} row abandoned by a crashed
     * instance must eventually become claimable again — otherwise the fix that stops duplicate
     * sends (atomic claim-and-flip) would trade them for a worse bug: a stranded row that is
     * NEVER retried.
     *
     * <p>Same {@code @Transactional(propagation = NOT_SUPPORTED)} + manual JDBC seeding/cleanup
     * rationale as the purge-query tests above: {@code reclaimStaleProcessingRows} is
     * {@code REQUIRES_NEW}, so seed rows must be committed (not left in the {@code @DataJpaTest}
     * default rollback-only transaction) to be visible to it.
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @DisplayName("a stale PROCESSING row under the attempt limit goes back to PENDING")
    void should_resetToPending_when_staleProcessingRowIsBelowMaxAttempts() {
        // Arrange — a PROCESSING row with attempts=0, "updated" long before staleBefore.
        Instant now = Instant.now();
        Instant staleUpdatedAt = now.minus(java.time.Duration.ofHours(2));
        Instant staleBefore = now.minus(java.time.Duration.ofHours(1));
        UUID id = UUID.randomUUID();
        insertOutboxRow(id, OutboxEventType.NEW_BOOKING, "PROCESSING", staleUpdatedAt, 0);

        // Act — attempts(0)+1=1 < maxAttempts(3), so it must go back to PENDING, not DEAD.
        int reclaimed = repo.reclaimStaleProcessingRows(staleBefore, 3, "reclaimed-below-max");

        // Assert
        assertThat(reclaimed).isEqualTo(1);
        var row = jdbcTemplate.queryForMap(
                "SELECT status, attempts, last_error FROM notification_outbox WHERE id = ?", id);
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(row.get("attempts")).isEqualTo(1);
        assertThat(row.get("last_error")).isEqualTo("reclaimed-below-max");

        jdbcTemplate.update("DELETE FROM notification_outbox WHERE id = ?", id);
    }

    /**
     * A reclaim counts as a delivery attempt (same as a failed dispatch would). When that
     * attempt would reach {@code maxAttempts}, the row must go straight to {@code DEAD} instead
     * of back to {@code PENDING} — otherwise a "poison" entry that crashes the worker every time
     * would loop claim → crash → reclaim forever instead of ever reaching the dead-letter state.
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @DisplayName("a stale PROCESSING row that would hit the attempt limit is marked DEAD")
    void should_setToDead_when_reclaimWouldReachMaxAttempts() {
        // Arrange — attempts=2, so the reclaimed 3rd attempt hits maxAttempts(3) exactly.
        Instant now = Instant.now();
        Instant staleUpdatedAt = now.minus(java.time.Duration.ofHours(2));
        Instant staleBefore = now.minus(java.time.Duration.ofHours(1));
        UUID id = UUID.randomUUID();
        insertOutboxRow(id, OutboxEventType.NEW_BOOKING, "PROCESSING", staleUpdatedAt, 2);

        // Act
        int reclaimed = repo.reclaimStaleProcessingRows(staleBefore, 3, "reclaimed-at-max");

        // Assert
        assertThat(reclaimed).isEqualTo(1);
        var row = jdbcTemplate.queryForMap(
                "SELECT status, attempts FROM notification_outbox WHERE id = ?", id);
        assertThat(row.get("status")).isEqualTo("DEAD");
        assertThat(row.get("attempts")).isEqualTo(3);

        jdbcTemplate.update("DELETE FROM notification_outbox WHERE id = ?", id);
    }

    /**
     * A {@code PROCESSING} row updated AFTER {@code staleBefore} is still legitimately being
     * worked on by a live instance — it must NOT be reclaimed. Reclaiming it early would
     * reintroduce exactly the duplicate-send bug the atomic claim fix closed.
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @DisplayName("a recently claimed PROCESSING row is left alone")
    void should_notReclaim_when_processingRowIsNewerThanStaleBefore() {
        // Arrange — updated_at is AFTER staleBefore (recently claimed, still in flight).
        Instant now = Instant.now();
        Instant recentUpdatedAt = now.minus(java.time.Duration.ofMinutes(1));
        Instant staleBefore = now.minus(java.time.Duration.ofHours(1));
        UUID id = UUID.randomUUID();
        insertOutboxRow(id, OutboxEventType.NEW_BOOKING, "PROCESSING", recentUpdatedAt, 0);

        // Act
        int reclaimed = repo.reclaimStaleProcessingRows(staleBefore, 3, "should-not-appear");

        // Assert — untouched.
        assertThat(reclaimed).isZero();
        var row = jdbcTemplate.queryForMap(
                "SELECT status, attempts FROM notification_outbox WHERE id = ?", id);
        assertThat(row.get("status")).isEqualTo("PROCESSING");
        assertThat(row.get("attempts")).isEqualTo(0);

        jdbcTemplate.update("DELETE FROM notification_outbox WHERE id = ?", id);
    }

    /**
     * Rows in any status OTHER than {@code PROCESSING} (PENDING, SENT, DEAD) must never be
     * touched by the reclaim sweep, no matter how old {@code updated_at} is — the predicate is
     * {@code status = 'PROCESSING'}, not merely "old".
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @DisplayName("stale reclaim ignores rows that are not PROCESSING")
    void should_notReclaim_when_rowStatusIsNotProcessing() {
        // Arrange — an old PENDING row (e.g. legitimately still waiting for its next drain tick).
        Instant now = Instant.now();
        Instant staleUpdatedAt = now.minus(java.time.Duration.ofHours(2));
        Instant staleBefore = now.minus(java.time.Duration.ofHours(1));
        UUID id = UUID.randomUUID();
        insertOutboxRow(id, OutboxEventType.NEW_BOOKING, "PENDING", staleUpdatedAt, 0);

        // Act
        int reclaimed = repo.reclaimStaleProcessingRows(staleBefore, 3, "should-not-appear");

        // Assert — untouched.
        assertThat(reclaimed).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM notification_outbox WHERE id = ?", String.class, id))
                .isEqualTo("PENDING");

        jdbcTemplate.update("DELETE FROM notification_outbox WHERE id = ?", id);
    }

    // ── deleteByAggregateIdIn (self-delete orphan-outbox fix, Phase 300) ────────

    /**
     * Regression test for {@link NotificationOutboxRepository#deleteByAggregateIdIn}'s row-level
     * semantics. Before this test the method was exercised ONLY through Mockito call-argument
     * verification in {@code ClientAccountDeletionServiceTest} — that proves the call happens with
     * the right argument list, but never runs the derived query against a real database, so a
     * subtly wrong predicate (e.g. matching on {@code id} instead of {@code aggregate_id}, or an
     * unconditional delete) would still pass there.
     *
     * <p>Five rows with five DISTINCT {@code aggregate_id}s, differing event types and statuses so
     * an over-broad delete cannot hide behind identical fixture values (Anti-Bug
     * §fixture-values-can-defang-assertions). Two are targeted; the other three — plus the total
     * row count — must be completely untouched.
     */
    @Test
    @DisplayName("deleting by aggregate ids removes only the matching rows")
    void should_deleteOnlyMatchingRows_when_deleteByAggregateIdInCalledWithSubset() {
        // Arrange
        UUID toDelete1 = UUID.randomUUID();
        UUID toDelete2 = UUID.randomUUID();
        UUID surviveA = UUID.randomUUID();
        UUID surviveB = UUID.randomUUID();
        UUID surviveC = UUID.randomUUID();

        UUID rowToDelete1 = insertOutboxRowWithAggregate(OutboxEventType.STATUS_CHANGED, "PENDING", toDelete1);
        UUID rowToDelete2 = insertOutboxRowWithAggregate(OutboxEventType.NEW_BOOKING, "PENDING", toDelete2);
        UUID rowSurviveA = insertOutboxRowWithAggregate(OutboxEventType.STATUS_CHANGED, "PENDING", surviveA);
        UUID rowSurviveB = insertOutboxRowWithAggregate(OutboxEventType.REVIEW_REQUESTED, "SENT", surviveB);
        UUID rowSurviveC = insertOutboxRowWithAggregate(OutboxEventType.CLIENT_CANCELLED, "DEAD", surviveC);

        // Act — deleteByAggregateIdIn is now a @Modifying bulk JPQL DELETE (perf audit, 2026-09,
        // staff self-delete Finding B) that goes straight to the DB in a single statement; it
        // never stages per-entity Hibernate remove()s to flush. The rows here were inserted via
        // raw JDBC (insertOutboxRowWithAggregate), never loaded into the persistence context, so
        // there is nothing for a bulk DELETE to leave stale. flush() is kept only to force this
        // test's own pending work (none, currently) out before the raw-JDBC assertions below
        // (deliberately bypassing Hibernate, to prove DB state rather than an in-memory echo) run
        // — it is a no-op today, not load-bearing for this assertion.
        repo.deleteByAggregateIdIn(List.of(toDelete1, toDelete2));
        repo.flush();

        // Assert — exactly the 2 matching rows are gone.
        assertThat(rowExists(rowToDelete1)).as("row for toDelete1 must be deleted").isFalse();
        assertThat(rowExists(rowToDelete2)).as("row for toDelete2 must be deleted").isFalse();

        // Assert — every non-matching row survives, by id, proving the predicate is
        // `aggregate_id IN (...)` restricted to the given ids, not something broader.
        assertThat(rowExists(rowSurviveA)).as("surviveA row must NOT be deleted").isTrue();
        assertThat(rowExists(rowSurviveB)).as("surviveB row must NOT be deleted").isTrue();
        assertThat(rowExists(rowSurviveC)).as("surviveC row must NOT be deleted").isTrue();

        // Total row count catches an over-broad delete that happens to spare the specific ids
        // asserted above by accident (e.g. deletes everything then something re-inserts).
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM notification_outbox", Integer.class))
                .as("exactly 3 of the original 5 rows must remain")
                .isEqualTo(3);
    }

    /**
     * {@code ClientAccountDeletionService} guards the empty-collection case itself (skips the call
     * entirely inside its {@code if (!futureBookingIds.isEmpty())} block) — but a derived-query
     * {@code IN ()} on Postgres is well-defined (matches nothing), so calling this method directly
     * with an empty collection must be a safe no-op, not an error, for any other caller.
     */
    @Test
    @DisplayName("deleting by an empty id collection removes nothing")
    void should_deleteNothing_when_calledWithEmptyCollection() {
        // Arrange
        UUID survivor = UUID.randomUUID();
        UUID row = insertOutboxRowWithAggregate(OutboxEventType.STATUS_CHANGED, "PENDING", survivor);

        // Act
        repo.deleteByAggregateIdIn(List.of());
        repo.flush();

        // Assert
        assertThat(rowExists(row)).as("empty IN-collection must delete nothing").isTrue();
    }

    /**
     * Inserts a row with an explicit {@code aggregate_id}, unlike {@link #insertOutboxRow} which
     * always generates a random one via {@code gen_random_uuid()} — needed here because the
     * {@code deleteByAggregateIdIn} tests must target specific, known aggregate ids.
     */
    private UUID insertOutboxRowWithAggregate(OutboxEventType eventType, String status, UUID aggregateId) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO notification_outbox (id, event_type, aggregate_id, status, attempts) "
                        + "VALUES (?, ?, ?, ?, 0)",
                id, eventType.name(), aggregateId, status);
        return id;
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    /**
     * Inserts a row with an explicit {@code created_at} timestamp via raw JDBC.
     * This bypasses Hibernate's {@code @CreationTimestamp} so that ordering and
     * status-filter tests are fully deterministic.
     *
     * <p>The {@code aggregate_id} column is required for all non-INVITE event types
     * by the {@code chk_outbox_booking_aggregate} CHECK constraint.
     *
     * @param id        the UUID to use as the primary key
     * @param eventType the domain event type (determines CHECK constraint applicability)
     * @param status    raw string value — must satisfy {@code chk_outbox_status}
     * @param createdAt the timestamp to stamp on the row
     */
    private void insertOutboxRow(UUID id, OutboxEventType eventType, String status, Instant createdAt) {
        insertOutboxRow(id, eventType, status, createdAt, 0);
    }

    /**
     * Overload accepting an explicit {@code attempts} value — used by the reclaim tests, which
     * need to seed a row already at {@code MAX_ATTEMPTS - 1} to prove the DEAD-vs-PENDING branch.
     * {@code createdAt} stamps both {@code created_at} and {@code updated_at} (matching the
     * 4-arg overload); the reclaim tests only care that {@code updated_at} is stale, and this
     * satisfies that identically.
     */
    private void insertOutboxRow(UUID id, OutboxEventType eventType, String status, Instant createdAt, int attempts) {
        jdbcTemplate.update(
                """
                INSERT INTO notification_outbox
                    (id, event_type, aggregate_id, status, attempts, created_at, updated_at)
                VALUES (?, ?, gen_random_uuid(), ?, ?, ?, ?)
                """,
                id,
                eventType.name(),
                status,
                attempts,
                java.sql.Timestamp.from(createdAt),
                java.sql.Timestamp.from(createdAt)
        );
    }
}
