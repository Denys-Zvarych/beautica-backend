package com.beautica.clientnote;

import com.beautica.auth.Role;
import com.beautica.booking.retention.GuestPiiAnonymisationService;
import com.beautica.clientnote.repository.ClientNoteRepository;
import com.beautica.clientnote.service.ClientNoteService;
import com.beautica.media.service.PrivateBlobPurgeQueue;
import com.beautica.media.service.PrivateBlobPurgeRetryJob;
import com.beautica.media.service.PrivateBlobStorage;
import com.beautica.support.InMemoryPrivateBlobStorage;
import com.beautica.support.ScheduleTestFixtures.Actor;
import com.beautica.support.ScheduleTestFixtures.SeededSalon;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import com.beautica.media.repository.PrivateBlobPurgeRepository.Claimed;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 627 (MED-71, SUP-77, D1-D15) — every private-blob dereference is recorded in {@code private_blob_purge} in the
 * deleting transaction and retried by {@link PrivateBlobPurgeRetryJob} until R2 confirms. Real Postgres, real
 * services; only the private bucket is a controllable fake (fails on demand). The test profile's blob purge executor
 * is synchronous, so the after-commit fast path has finished when the HTTP call returns. The job's own scheduler is
 * pushed out of the test window; the tests call {@code job.run()}.
 */
@ExtendWith(OutputCaptureExtension.class)
@Import({PrivateBlobPurgeRetryIT.ControllableStorageConfig.class})
@TestPropertySource(properties = "app.private-blob-purge.retry.initial-delay-ms=86400000")
@DisplayName("Private blob purge retry — phase 627 (MED-71, SUP-77, D1-D15)")
class PrivateBlobPurgeRetryIT extends AbstractClientNoteIT {

    private static final int DUE_ROWS = 150;
    private static final int CLAIM_LIMIT = 100;
    private static final long OVERLAP_WAIT_SECONDS = 8;

    enum Mode { OK, FAIL_ALL, THROW }

    /** The private bucket: in-memory, but {@code deleteFiles} can fail every key or throw, and every call is recorded. */
    static final class ControllableStorage implements PrivateBlobStorage {
        private final InMemoryPrivateBlobStorage delegate = new InMemoryPrivateBlobStorage();
        private final List<Set<String>> deleteCalls = new CopyOnWriteArrayList<>();
        private volatile Mode mode = Mode.OK;

        @Override
        public boolean isEnabled() {
            return true;
        }

        @Override
        public void put(String key, byte[] bytes, int length, String contentType) {
            delegate.put(key, bytes, length, contentType);
        }

        @Override
        public Set<String> deleteFiles(Collection<String> keys) {
            deleteCalls.add(Set.copyOf(keys));
            return switch (mode) {
                case OK -> delegate.deleteFiles(keys);
                case FAIL_ALL -> Set.copyOf(keys);
                case THROW -> throw new IllegalStateException("r2 down");
            };
        }

        @Override
        public String presignGet(String key, Duration ttl) {
            return delegate.presignGet(key, ttl);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ControllableStorageConfig {
        @Bean
        @Primary
        ControllableStorage controllableStorage() {
            return new ControllableStorage();
        }
    }

    @Autowired private PrivateBlobPurgeRetryJob job;
    @Autowired private PrivateBlobPurgeQueue queue;
    @Autowired private ClientNoteService noteService;
    @Autowired private GuestPiiAnonymisationService anonymisation;
    @Autowired private PlatformTransactionManager transactionManager;
    @MockitoSpyBean private ClientNoteRepository repositorySpy;
    @MockitoSpyBean private PrivateBlobPurgeQueue queueSpy;

    private ControllableStorage r2() {
        return (ControllableStorage) storage;
    }

    @Override
    protected InMemoryPrivateBlobStorage fake() {
        return r2().delegate;
    }

    @BeforeEach
    void resetBucket() {
        r2().mode = Mode.OK;
        r2().deleteCalls.clear();
    }

    // ── helpers ──

    /** A text + {@code photos} photos note on {@code bookingId}; returns its photo keys. */
    private Set<String> note(Master master, UUID bookingId, int photos) {
        ResponseEntity<String> response = seedNote(master.actor(), bookingId, "нотатка " + bookingId, photos);
        assertThat(response.getStatusCode()).as("seed body=%s", response.getBody()).isEqualTo(HttpStatus.CREATED);
        return Set.copyOf(jdbcTemplate.queryForList("SELECT p.object_key FROM client_note_photos p "
                + "JOIN client_notes n ON n.id = p.note_id WHERE n.booking_id = ?", String.class, bookingId));
    }

    private Set<String> queuedKeys() {
        return Set.copyOf(jdbcTemplate.queryForList("SELECT key FROM private_blob_purge", String.class));
    }

    private void makeAllDue() {
        jdbcTemplate.update("UPDATE private_blob_purge SET next_attempt_at = now() - interval '1 minute'");
    }

    private Set<String> allDeletedKeys() {
        return r2().deleteCalls.stream().flatMap(Set::stream).collect(Collectors.toSet());
    }

    private static final Pattern UUID_SEGMENT =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    /** Private object keys are PII-adjacent: neither the full key nor either UUID path segment may reach the logs. */
    private static void assertNoKeyInLogs(CapturedOutput output, Collection<String> keys) {
        assertThat(keys).as("the test must know which keys to look for").isNotEmpty();
        String logs = output.getAll();
        for (String key : keys) {
            assertThat(logs).as("full key must not be logged").doesNotContain(key);
            Matcher m = UUID_SEGMENT.matcher(key);
            int segments = 0;
            while (m.find()) {
                segments++;
                assertThat(logs).as("key path segment must not be logged").doesNotContain(m.group());
            }
            assertThat(segments).as("key has two UUID segments: %s", key).isEqualTo(2);
        }
    }

    private static String freshKey() {
        return "client-notes/" + UUID.randomUUID() + "/" + UUID.randomUUID() + ".jpg";
    }

    // ── 1: R2 fails after commit -> row stays -> job removes key + row ──

    @Test
    @DisplayName("R2 delete fails after the erase commits: both keys stay queued (attempts 0), then one job run deletes the keys and the rows")
    void should_removeKeysAndRows_when_jobRunsAfterFailedAfterCommitDelete() {
        Master master = newMaster();
        Actor client = fixtures.seedUser(Role.CLIENT);
        Set<String> keys = note(master, completedBooking(master, client.userId(), daysAgo(3)), 2);
        assertThat(keys).hasSize(2);
        r2().mode = Mode.FAIL_ALL;

        ResponseEntity<String> erase = get(client, "/api/v1/users/me", HttpMethod.DELETE);

        assertThat(erase.getStatusCode()).as("body=%s", erase.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(queuedKeys()).as("failed fast path leaves both rows").isEqualTo(keys);
        assertThat(jdbcTemplate.queryForList("SELECT attempts FROM private_blob_purge", Integer.class))
                .containsExactly(0, 0);
        assertThat(fake().liveKeys()).as("blobs still in the bucket").containsAll(keys);

        r2().mode = Mode.OK;
        r2().deleteCalls.clear();
        makeAllDue();
        job.run();

        assertThat(queuedKeys()).as("job removed the rows").isEmpty();
        assertThat(allDeletedKeys()).as("job deleted both keys").isEqualTo(keys);
        assertThat(fake().liveKeys()).as("blobs gone from the bucket").doesNotContainAnyElementsOf(keys);
    }

    @Test
    @DisplayName("job run while R2 still fails (partial): rows stay with attempts 1, last_error PARTIAL and a backoff of about 5 minutes")
    void should_rescheduleWithPartialMarker_when_jobRunsAndR2StillFails() {
        Master master = newMaster();
        Actor client = fixtures.seedUser(Role.CLIENT);
        note(master, completedBooking(master, client.userId(), daysAgo(3)), 1);
        r2().mode = Mode.FAIL_ALL;
        get(client, "/api/v1/users/me", HttpMethod.DELETE);
        makeAllDue();

        job.run();

        Map<String, Object> row = jdbcTemplate.queryForMap("SELECT attempts, last_error, "
                + "extract(epoch FROM next_attempt_at - now()) AS secs FROM private_blob_purge");
        assertThat(row.get("attempts")).isEqualTo(1);
        assertThat(row.get("last_error")).isEqualTo("PARTIAL");
        assertThat(((Number) row.get("secs")).doubleValue()).as("backoff(1) = 5 min").isBetween(240.0, 300.0);
    }

    @Test
    @DisplayName("job run while R2 throws: the job does not throw, the row stays with attempts 1 and last_error = the exception class name")
    void should_recordExceptionClassName_when_r2ThrowsDuringJob(CapturedOutput output) {
        Master master = newMaster();
        Actor client = fixtures.seedUser(Role.CLIENT);
        Set<String> keys = note(master, completedBooking(master, client.userId(), daysAgo(3)), 1);
        r2().mode = Mode.FAIL_ALL;
        get(client, "/api/v1/users/me", HttpMethod.DELETE);
        makeAllDue();
        r2().mode = Mode.THROW;

        job.run();

        assertThat(jdbcTemplate.queryForMap("SELECT attempts, last_error FROM private_blob_purge"))
                .containsEntry("attempts", 1).containsEntry("last_error", "IllegalStateException");
        assertNoKeyInLogs(output, keys);
    }

    // ── 2: happy path ──

    @Test
    @DisplayName("R2 delete succeeds after the erase commits: the keys are deleted and no queue row is left")
    void should_leaveNoRow_when_afterCommitDeleteSucceeds() {
        Master master = newMaster();
        Actor client = fixtures.seedUser(Role.CLIENT);
        Set<String> keys = note(master, completedBooking(master, client.userId(), daysAgo(3)), 2);

        ResponseEntity<String> erase = get(client, "/api/v1/users/me", HttpMethod.DELETE);

        assertThat(erase.getStatusCode()).as("body=%s", erase.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(rows("private_blob_purge")).isZero();
        assertThat(allDeletedKeys()).isEqualTo(keys);
    }

    // ── 3: rollback ──

    @Test
    @DisplayName("the deleting transaction rolls back after the erase: no queue row, no R2 delete, note and blob untouched")
    void should_enqueueNothing_when_deletingTransactionRollsBack() {
        Master master = newMaster();
        UUID bookingId = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(3));
        Set<String> keys = note(master, bookingId, 1);

        try {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                noteService.deleteForBookings(List.of(bookingId));
                throw new IllegalStateException("force rollback");
            });
        } catch (IllegalStateException expected) {
            assertThat(expected).hasMessage("force rollback");
        }

        assertThat(rows("private_blob_purge")).as("rollback enqueues nothing").isZero();
        assertThat(r2().deleteCalls).as("rollback purges nothing").isEmpty();
        assertThat(noteRowsOf(bookingId)).isEqualTo(1);
        assertThat(fake().liveKeys()).containsAll(keys);
    }

    // ── 4: grace ──

    @Test
    @DisplayName("a fresh row is inside the 5-minute grace: the job claims nothing, never calls R2, and leaves attempts at 0")
    void should_notClaimFreshRow_when_insideGrace() {
        String key = freshKey();
        queue.enqueueStandalone(List.of(key));

        job.run();

        assertThat(r2().deleteCalls).isEmpty();
        assertThat(jdbcTemplate.queryForMap("SELECT attempts FROM private_blob_purge WHERE key = ?", key))
                .containsEntry("attempts", 0);
        assertThat(jdbcTemplate.queryForObject("SELECT next_attempt_at > now() + interval '4 minutes' "
                + "FROM private_blob_purge WHERE key = ?", Boolean.class, key)).isTrue();
    }

    // ── 5: lease exclusivity ──

    @Test
    @DisplayName("two overlapping claimers (the first still inside its transaction) get disjoint leases covering all 150 due rows (FOR UPDATE SKIP LOCKED)")
    void should_giveDisjointLeases_when_twoClaimersOverlap() throws Exception {
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < DUE_ROWS; i++) {
            keys.add(freshKey());
        }
        queue.enqueueStandalone(keys);
        makeAllDue();
        CountDownLatch firstHasClaimed = new CountDownLatch(1);
        CountDownLatch secondDone = new CountDownLatch(1);
        AtomicReference<List<Claimed>> first = new AtomicReference<>();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Claimed> second;
        try {
            Future<?> firstClaimer = pool.submit(() -> new TransactionTemplate(transactionManager)
                    .executeWithoutResult(status -> {
                        first.set(queue.claimDue(CLAIM_LIMIT));
                        firstHasClaimed.countDown();
                        awaitQuietly(secondDone); // hold the row locks until the second claimer has answered
                    }));
            assertThat(firstHasClaimed.await(30, TimeUnit.SECONDS)).isTrue();
            Future<List<Claimed>> secondClaimer = pool.submit(() -> {
                try {
                    return new TransactionTemplate(transactionManager).execute(status -> queue.claimDue(CLAIM_LIMIT));
                } finally {
                    secondDone.countDown();
                }
            });

            second = secondClaimer.get(60, TimeUnit.SECONDS);
            firstClaimer.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        Set<String> firstKeys = first.get().stream().map(Claimed::key).collect(Collectors.toSet());
        Set<String> secondKeys = second.stream().map(Claimed::key).collect(Collectors.toSet());
        assertThat(firstKeys).hasSize(CLAIM_LIMIT);
        assertThat(secondKeys).as("the second claimer got the remaining rows without waiting")
                .hasSize(DUE_ROWS - CLAIM_LIMIT);
        assertThat(firstKeys).as("leases are disjoint").doesNotContainAnyElementsOf(secondKeys);
        Set<String> union = new HashSet<>(firstKeys);
        union.addAll(secondKeys);
        assertThat(union).containsExactlyInAnyOrderElementsOf(keys);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM private_blob_purge WHERE attempts = 1 "
                + "AND next_attempt_at > now() + interval '9 minutes'", Integer.class))
                .as("every claimed row got attempts+1 and a 10-minute lease").isEqualTo(DUE_ROWS);
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(OVERLAP_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ── 6: every SUP-77 path enqueues ──

    @Test
    @DisplayName("salon deletion enqueues its notes' photo keys (R2 failing keeps them queued), and the job then purges them")
    void should_enqueueNoteKeys_when_salonDeleted() {
        SeededSalon salon = newSalon();
        Master salonMaster = salonMaster(salon);
        UUID bookingId = salonBooking(salon, salonMaster, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(5));
        Set<String> keys = note(salonMaster, bookingId, 2);
        r2().mode = Mode.FAIL_ALL;

        ResponseEntity<String> response = get(salon.owner(), "/api/v1/salons/" + salon.salonId(), HttpMethod.DELETE);

        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(noteRowsOf(bookingId)).isZero();
        assertThat(queuedKeys()).isEqualTo(keys);
        r2().mode = Mode.OK;
        makeAllDue();
        job.run();
        assertThat(queuedKeys()).isEmpty();
        assertThat(fake().liveKeys()).doesNotContainAnyElementsOf(keys);
    }

    @Test
    @DisplayName("guest anonymisation enqueues the photo keys of the anonymised visit only (R2 failing keeps them queued)")
    void should_enqueueNoteKeys_when_guestAnonymised() {
        Master master = newMaster();
        Instant cutoff = OffsetDateTime.now(ZoneOffset.UTC).minusMonths(12).toInstant();
        UUID older = guestBooking(master, "LINK", "+380501234567", cutoff.atOffset(ZoneOffset.UTC).minusHours(5));
        UUID younger = guestBooking(master, "LINK", "+380501234567", cutoff.atOffset(ZoneOffset.UTC).plusDays(20));
        Set<String> olderKeys = note(master, older, 1);
        note(master, younger, 1);
        r2().mode = Mode.FAIL_ALL;

        anonymisation.anonymiseDue(cutoff);

        assertThat(noteRowsOf(older)).isZero();
        assertThat(queuedKeys()).as("only the anonymised visit's key is queued").isEqualTo(olderKeys);
    }

    // ── D15: failed-add discard ──

    @Test
    @DisplayName("D15 — a photo POST whose write fails while R2 delete also fails: the uploaded key is queued standalone and the job deletes it later")
    void should_enqueueStandalone_when_failedAddDiscardCannotDeleteDirectly(CapturedOutput output) {
        Master master = newMaster();
        UUID bookingId = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        Mockito.doThrow(new QueryTimeoutException("boom")).when(repositorySpy).saveAndFlush(Mockito.any());
        r2().mode = Mode.FAIL_ALL;

        ResponseEntity<String> response = addPhoto(master.actor(), bookingId, null);

        assertThat(response.getStatusCode().is5xxServerError()).as("body=%s", response.getBody()).isTrue();
        assertThat(rows("client_note_photos")).isZero();
        Set<String> orphan = fake().liveKeys();
        assertThat(orphan).as("the blob is still in the bucket").hasSize(1);
        assertThat(queuedKeys()).as("durable retry row for the discarded key").isEqualTo(orphan);
        r2().mode = Mode.OK;
        makeAllDue();
        job.run();
        assertThat(queuedKeys()).isEmpty();
        assertThat(fake().liveKeys()).isEmpty();
        assertNoKeyInLogs(output, orphan);
    }

    @Test
    @DisplayName("D15 — a photo POST whose write fails and R2 delete works: the key is deleted and its standalone queue row is dropped")
    void should_leaveNoRow_when_failedAddDiscardDeletesDirectly() {
        Master master = newMaster();
        UUID bookingId = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        Mockito.doThrow(new QueryTimeoutException("boom")).when(repositorySpy).saveAndFlush(Mockito.any());

        ResponseEntity<String> response = addPhoto(master.actor(), bookingId, null);

        assertThat(response.getStatusCode().is5xxServerError()).as("body=%s", response.getBody()).isTrue();
        assertThat(fake().liveKeys()).isEmpty();
        assertThat(rows("private_blob_purge")).isZero();
    }

    @Test
    @DisplayName("D15 — the standalone enqueue itself fails: the discard still attempts the direct delete and the request ends in the original 5xx")
    void should_stillDeleteDirectly_when_standaloneEnqueueFails(CapturedOutput output) {
        Master master = newMaster();
        UUID bookingId = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        Mockito.doThrow(new QueryTimeoutException("boom")).when(repositorySpy).saveAndFlush(Mockito.any());
        Mockito.doThrow(new QueryTimeoutException("queue down")).when(queueSpy).enqueueStandalone(Mockito.any());

        ResponseEntity<String> response = addPhoto(master.actor(), bookingId, null);

        assertThat(response.getStatusCode().is5xxServerError()).as("body=%s", response.getBody()).isTrue();
        assertThat(fake().liveKeys()).as("direct delete still ran").isEmpty();
        assertThat(rows("private_blob_purge")).isZero();
        assertThat(output.getAll()).contains("enqueue failed; deleting directly");
        assertNoKeyInLogs(output, allDeletedKeys());
    }
}
