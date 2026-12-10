package com.beautica.clientnote;

import com.beautica.auth.Role;
import com.beautica.booking.retention.GuestPiiAnonymisationService;
import com.beautica.booking.service.BookingService;
import com.beautica.clientnote.service.ClientNoteService;
import com.beautica.support.ScheduleTestFixtures.Actor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Phase 622 (CLI-110, D11) — every deletion trigger drops the note rows AND purges the private-bucket photos, and the
 * purge happens after commit only. (The test profile's {@code blobPurgeExecutor} is synchronous, so "after commit" is
 * observable deterministically: the key is still live inside the transaction and gone right after the commit.)
 */
@Import(AbstractClientNoteIT.FakePrivateStorage.class)
@DisplayName("Client notes retention — phase 622 (CLI-110, CLI-E18, D11)")
class ClientNoteRetentionIT extends AbstractClientNoteIT {

    private static final String PHONE = "+380501234567";
    private static final String PHONE_LOCAL = "0501234567";
    private static final String OTHER_PHONE = "+380671112233";

    @Autowired private GuestPiiAnonymisationService anonymisation;
    @Autowired private ClientNoteService noteService;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private BookingService bookingService;

    /** Salts of the advisory keys the create takes shared and the erase / self-delete take exclusively (BookingRepository). */
    private static final int CLIENT_SALT = 1;
    private static final int MASTER_SALT = 0;

    /** What a first-note create does after loading the booking: a SHARED advisory lock on {@code id}'s key. */
    private static void sharedAdvisory(Connection connection, UUID id, int salt) throws Exception {
        try (PreparedStatement lock = connection.prepareStatement(
                "SELECT pg_advisory_xact_lock_shared(hashtextextended(CAST(? AS text), " + salt + "))")) {
            lock.setObject(1, id);
            lock.execute();
        }
    }

    private static void exclusiveAdvisory(Connection connection, UUID id, int salt) throws Exception {
        try (PreparedStatement lock = connection.prepareStatement(
                "SELECT pg_advisory_xact_lock(hashtextextended(CAST(? AS text), " + salt + "))")) {
            lock.setObject(1, id);
            lock.execute();
        }
    }

    /** Writes a text + one photo note on {@code bookingId}; returns the note's photo key. */
    private String note(Master master, UUID bookingId) {
        ResponseEntity<String> response = seedNote(master.actor(), bookingId, "нотатка " + bookingId, 1);
        assertThat(response.getStatusCode()).as("seed body=%s", response.getBody()).isEqualTo(HttpStatus.CREATED);
        return jdbcTemplate.queryForObject("SELECT p.object_key FROM client_note_photos p "
                + "JOIN client_notes n ON n.id = p.note_id WHERE n.booking_id = ?", String.class, bookingId);
    }

    private Set<String> liveKeys() {
        return fake().liveKeys();
    }

    // ── client erase ──

    @Test
    @DisplayName("client erases their account: notes on that client's bookings and their photos are gone, another client's note is kept")
    void should_deleteOnlyThatClientsNotes_when_clientErasesAccount() {
        Master master = newMaster();
        Actor leaving = fixtures.seedUser(Role.CLIENT);
        Actor staying = fixtures.seedUser(Role.CLIENT);
        UUID leavingOne = completedBooking(master, leaving.userId(), daysAgo(9));
        UUID leavingTwo = completedBooking(master, leaving.userId(), daysAgo(3));
        UUID stayingBooking = completedBooking(master, staying.userId(), daysAgo(5));
        String goneKeyOne = note(master, leavingOne);
        String goneKeyTwo = note(master, leavingTwo);
        String keptKey = note(master, stayingBooking);
        assertThat(rows("client_notes")).isEqualTo(3);

        ResponseEntity<String> response = get(leaving, "/api/v1/users/me", HttpMethod.DELETE);

        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(noteRowsOf(leavingOne) + noteRowsOf(leavingTwo)).isZero();
        assertThat(noteRowsOf(stayingBooking)).as("another client's note kept").isEqualTo(1);
        assertThat(liveKeys()).doesNotContain(goneKeyOne, goneKeyTwo).contains(keptKey);
    }

    // ── guest anonymisation (anonymiseDue, CLI-E18) ──

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"LINK", "STAFF"})
    @DisplayName("CLI-E18 — guest with two visits, the older one past the GST-51 cutoff: only the older visit's note and photo are deleted")
    void should_deleteOnlyTheOlderVisitsNote_when_anonymiseDueCutoffSplitsTheGuest(String source) {
        Master master = newMaster();
        Instant cutoff = OffsetDateTime.now(ZoneOffset.UTC).minusMonths(12).toInstant();
        OffsetDateTime older = cutoff.atOffset(ZoneOffset.UTC).minusHours(5);
        OffsetDateTime younger = cutoff.atOffset(ZoneOffset.UTC).plusDays(20);
        UUID olderBooking = guestBooking(master, source, PHONE, older);
        UUID youngerBooking = guestBooking(master, source, PHONE, younger);
        String olderKey = note(master, olderBooking);
        String youngerKey = note(master, youngerBooking);

        anonymisation.anonymiseDue(cutoff);

        assertThat(noteRowsOf(olderBooking)).as("older visit's note deleted").isZero();
        assertThat(noteRowsOf(youngerBooking)).as("younger visit's note kept").isEqualTo(1);
        assertThat(liveKeys()).doesNotContain(olderKey).contains(youngerKey);
    }

    @Test
    @DisplayName("anonymiseDue leaves a REGISTERED client's note on an old booking alone (only guest rows are anonymised)")
    void should_keepRegisteredClientsNote_when_anonymiseDueRuns() {
        Master master = newMaster();
        Instant cutoff = OffsetDateTime.now(ZoneOffset.UTC).minusMonths(12).toInstant();
        UUID registered = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(),
                cutoff.atOffset(ZoneOffset.UTC).minusDays(30));
        UUID dueGuest = guestBooking(master, "LINK", PHONE, cutoff.atOffset(ZoneOffset.UTC).minusDays(30));
        String key = note(master, registered);
        String guestKey = note(master, dueGuest);

        anonymisation.anonymiseDue(cutoff);

        assertThat(noteRowsOf(dueGuest)).as("the run did anonymise a guest, so the hook ran").isZero();
        assertThat(liveKeys()).doesNotContain(guestKey);
        assertThat(noteRowsOf(registered)).isEqualTo(1);
        assertThat(liveKeys()).contains(key);
    }

    // ── eraseByPhone ──

    @Test
    @DisplayName("eraseByPhone: every note of that phone's bookings (LINK and STAFF) and its photos go, another phone's note stays")
    void should_deleteNotesOfThePhone_when_eraseByPhone() {
        Master master = newMaster();
        UUID link = guestBooking(master, "LINK", PHONE, daysAgo(4));
        UUID staff = guestBooking(master, "STAFF", PHONE, daysAgo(2));
        UUID other = guestBooking(master, "LINK", OTHER_PHONE, daysAgo(2));
        String linkKey = note(master, link);
        String staffKey = note(master, staff);
        String otherKey = note(master, other);

        anonymisation.eraseByPhone(PHONE_LOCAL, null);

        assertThat(noteRowsOf(link) + noteRowsOf(staff)).isZero();
        assertThat(noteRowsOf(other)).isEqualTo(1);
        assertThat(liveKeys()).doesNotContain(linkKey, staffKey).contains(otherKey);
    }

    // ── independent master self-delete ──

    @Test
    @DisplayName("an independent master deletes their account: all their notes and photos go, another master's note stays")
    void should_deleteAllOwnNotes_when_independentMasterDeletesAccount() {
        Master leaving = newMaster();
        Master staying = newMaster();
        Actor client = fixtures.seedUser(Role.CLIENT);
        UUID first = completedBooking(leaving, client.userId(), daysAgo(8));
        UUID second = completedBooking(leaving, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(3));
        UUID stayingBooking = completedBooking(staying, client.userId(), daysAgo(2));
        String goneOne = note(leaving, first);
        String goneTwo = note(leaving, second);
        String keptKey = note(staying, stayingBooking);

        ResponseEntity<String> response = get(leaving.actor(), "/api/v1/users/me", HttpMethod.DELETE);

        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(noteRowsOf(first) + noteRowsOf(second)).isZero();
        assertThat(noteRowsOf(stayingBooking)).isEqualTo(1);
        assertThat(liveKeys()).doesNotContain(goneOne, goneTwo).contains(keptKey);
    }

    // ── after-commit purge ──

    @Test
    @DisplayName("photo keys are purged AFTER commit: still live inside the transaction, gone right after it")
    void should_purgeKeysAfterCommitOnly_when_deletedInsideATransaction() {
        Master master = newMaster();
        UUID bookingId = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        String key = note(master, bookingId);
        List<Boolean> liveInsideTx = new java.util.ArrayList<>();

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            int deleted = noteService.deleteForBookings(List.of(bookingId));
            liveInsideTx.add(liveKeys().contains(key));
            assertThat(deleted).isEqualTo(1);
        });

        assertThat(liveInsideTx).as("key still live before the commit").containsExactly(true);
        assertThat(liveKeys()).as("key purged after the commit").doesNotContain(key);
        assertThat(noteRowsOf(bookingId)).isZero();
    }

    @Test
    @DisplayName("race: a photo row committed while the retention delete is waiting is still purged (notes are row-locked before the keys are read)")
    void should_purgeKeyOfPhotoCommittedMidDelete_when_photoInsertRacesTheRetentionDelete() throws Exception {
        Master master = newMaster();
        UUID bookingId = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));

        assertRacedPhotoPurged(master, bookingId, () -> noteService.deleteForBookings(List.of(bookingId)));
    }

    @Test
    @DisplayName("race (client erase): a photo row committed while deleteForClient is waiting is still purged")
    void should_purgeKeyOfPhotoCommittedMidDelete_when_photoInsertRacesTheClientErase() throws Exception {
        Master master = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID bookingId = completedBooking(master, clientId, daysAgo(2));

        assertRacedPhotoPurged(master, bookingId, () -> noteService.deleteForClient(clientId));
    }

    @Test
    @DisplayName("race (master self-delete): a photo row committed while deleteForMaster is waiting is still purged")
    void should_purgeKeyOfPhotoCommittedMidDelete_when_photoInsertRacesTheMasterSelfDelete() throws Exception {
        Master master = newMaster();
        UUID bookingId = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));

        assertRacedPhotoPurged(master, bookingId, () -> noteService.deleteForMaster(master.masterId()));
    }

    /**
     * Holds an uncommitted photo insert on the booking's note, starts {@code delete} in its own transaction (it must queue on
     * the note's row lock), commits the insert, and asserts the delete removed one note and purged the raced blob too.
     */
    private void assertRacedPhotoPurged(Master master, UUID bookingId, java.util.function.Supplier<Integer> delete)
            throws Exception {
        String firstKey = note(master, bookingId);
        UUID noteId = jdbcTemplate.queryForObject("SELECT id FROM client_notes WHERE booking_id = ?", UUID.class,
                bookingId);
        String racedKey = "client-notes/" + noteId + "/" + UUID.randomUUID() + ".jpg";
        fake().put(racedKey, new byte[]{1}, 1, "image/jpeg");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection inserter = jdbcTemplate.getDataSource().getConnection()) {
            inserter.setAutoCommit(false);
            try (PreparedStatement insert = inserter.prepareStatement("INSERT INTO client_note_photos (id, note_id, "
                    + "position, object_key, content_type, size_bytes) VALUES (?, ?, 1, ?, 'image/jpeg', 1)")) {
                insert.setObject(1, UUID.randomUUID());
                insert.setObject(2, noteId);
                insert.setString(3, racedKey);
                insert.executeUpdate();
            }
            Future<Integer> deleting = pool.submit(() -> new TransactionTemplate(transactionManager)
                    .execute(status -> delete.get()));
            awaitBlockedOnLock(deleting);

            inserter.commit();

            assertThat(deleting.get(30, TimeUnit.SECONDS)).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(noteRowsOf(bookingId)).isZero();
        assertThat(rows("client_note_photos")).isZero();
        assertThat(liveKeys()).as("the raced photo's blob is purged too").doesNotContain(firstKey, racedKey);
    }

    private static final String DETACH_SQL = "UPDATE bookings SET client_id = NULL, client_detached_at = now(), "
            + "guest_name = 'Видалений клієнт' WHERE id = ?";

    @Test
    @DisplayName("race (first note, client erase): a first-note insert holding the booking lock while deleteForClient + detach run -> no note row and no live key once both commit")
    void should_leaveNoNoteAndNoKey_when_firstNoteInsertRacesTheClientErase() throws Exception {
        Master master = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID bookingId = completedBooking(master, clientId, daysAgo(2));
        UUID noteId = UUID.randomUUID();
        String racedKey = "client-notes/" + noteId + "/" + UUID.randomUUID() + ".jpg";
        fake().put(racedKey, new byte[]{1}, 1, "image/jpeg");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection creator = jdbcTemplate.getDataSource().getConnection()) {
            creator.setAutoCommit(false);
            // the create transaction after its locks (shared client advisory, booking FOR SHARE) with its FIRST note + photo not yet committed
            sharedAdvisory(creator, clientId, CLIENT_SALT);
            try (PreparedStatement lock = creator.prepareStatement("SELECT id FROM bookings WHERE id = ? FOR SHARE")) {
                lock.setObject(1, bookingId);
                lock.executeQuery();
            }
            try (PreparedStatement insertNote = creator.prepareStatement(
                    "INSERT INTO client_notes (id, booking_id, version) VALUES (?, ?, 0)");
                 PreparedStatement insertPhoto = creator.prepareStatement("INSERT INTO client_note_photos (id, note_id, "
                         + "position, object_key, content_type, size_bytes) VALUES (?, ?, 0, ?, 'image/jpeg', 1)")) {
                insertNote.setObject(1, noteId);
                insertNote.setObject(2, bookingId);
                insertNote.executeUpdate();
                insertPhoto.setObject(1, UUID.randomUUID());
                insertPhoto.setObject(2, noteId);
                insertPhoto.setString(3, racedKey);
                insertPhoto.executeUpdate();
            }
            Future<?> erasing = pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                bookingService.acquireClientLockForSelfDelete(clientId);
                noteService.deleteForClient(clientId);
                jdbcTemplate.update(DETACH_SQL, bookingId);
            }));
            awaitBlockedOnLock(erasing);

            creator.commit();

            erasing.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(noteRowsOf(bookingId)).as("the first note created during the erase is purged").isZero();
        assertThat(rows("client_note_photos")).isZero();
        assertThat(liveKeys()).as("no live key left behind").doesNotContain(racedKey);
    }

    @Test
    @DisplayName("race (first note, create side): a create waiting behind a retention booking lock re-reads the booking after it commits -> 409 CLIENT_NOTE_NOT_WRITABLE, no note row")
    void should_return409AndCreateNothing_when_firstNoteCreateWaitsBehindTheClientErase() throws Exception {
        Master master = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID bookingId = completedBooking(master, clientId, daysAgo(2));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        ResponseEntity<String> created;
        try (Connection erase = jdbcTemplate.getDataSource().getConnection()) {
            erase.setAutoCommit(false);
            try (PreparedStatement lock = erase.prepareStatement(
                    "SELECT id FROM bookings WHERE id = ? FOR NO KEY UPDATE")) {
                lock.setObject(1, bookingId);
                lock.executeQuery();
            }
            Future<ResponseEntity<String>> creating = pool.submit(() -> putText(master.actor(), bookingId, "пізно"));
            awaitBlockedOnLock(creating);
            try (PreparedStatement detach = erase.prepareStatement(DETACH_SQL)) {
                detach.setObject(1, bookingId);
                detach.executeUpdate();
            }

            erase.commit();

            created = creating.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(created.getStatusCode()).as("body=%s", created.getBody()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(data(created).path("code").asText()).isEqualTo("CLIENT_NOTE_NOT_WRITABLE");
        assertThat(noteRowsOf(bookingId)).isZero();
    }

    // ── first-note races on the advisory-lock fence (CLI-110, D11) ──

    @Test
    @DisplayName("race (first note, master self-delete): a first-note insert holding the shared master lock while the self-delete takes its exclusive lock -> the delete waits, then removes the raced note and key")
    void should_leaveNoNoteAndNoKey_when_firstNoteInsertRacesTheMasterSelfDelete() throws Exception {
        Master master = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID bookingId = completedBooking(master, clientId, daysAgo(2));
        UUID noteId = UUID.randomUUID();
        String racedKey = "client-notes/" + noteId + "/" + UUID.randomUUID() + ".jpg";
        fake().put(racedKey, new byte[]{1}, 1, "image/jpeg");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection creator = jdbcTemplate.getDataSource().getConnection()) {
            creator.setAutoCommit(false);
            sharedAdvisory(creator, clientId, CLIENT_SALT);
            sharedAdvisory(creator, master.masterId(), MASTER_SALT);
            insertFirstNote(creator, noteId, bookingId, racedKey);
            Future<?> deleting = pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                bookingService.acquireMasterLockForSelfDelete(master.masterId());
                noteService.deleteForMaster(master.masterId());
            }));
            awaitBlockedOnLock(deleting);

            creator.commit();

            deleting.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(noteRowsOf(bookingId)).as("the first note created during the self-delete is deleted").isZero();
        assertThat(rows("client_note_photos")).isZero();
        assertThat(liveKeys()).as("no live key left behind").doesNotContain(racedKey);
    }

    @Test
    @DisplayName("race (first note, create side): a create waiting behind the master self-delete's exclusive lock -> 404 once the booking is gone, no note row")
    void should_return404AndCreateNothing_when_firstNoteCreateWaitsBehindTheMasterSelfDelete() throws Exception {
        Master master = newMaster();
        UUID bookingId = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        ResponseEntity<String> created;
        try (Connection erase = jdbcTemplate.getDataSource().getConnection()) {
            erase.setAutoCommit(false);
            exclusiveAdvisory(erase, master.masterId(), MASTER_SALT);
            Future<ResponseEntity<String>> creating = pool.submit(() -> putText(master.actor(), bookingId, "пізно"));
            awaitBlockedOnLock(creating);
            try (PreparedStatement delete = erase.prepareStatement("DELETE FROM bookings WHERE id = ?")) {
                delete.setObject(1, bookingId);
                delete.executeUpdate();
            }

            erase.commit();

            created = creating.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(created.getStatusCode()).as("body=%s", created.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(rows("client_notes")).isZero();
    }

    @Test
    @DisplayName("race (first note, anonymise): a first-note insert holding the booking lock -> the claim skips the row, the note survives with an un-anonymised booking; the next run deletes note and key")
    void should_deleteRacedNoteOnNextRun_when_firstNoteInsertRacesTheAnonymiseClaim() throws Exception {
        Master master = newMaster();
        Instant cutoff = OffsetDateTime.now(ZoneOffset.UTC).minusMonths(12).toInstant();
        UUID bookingId = guestBooking(master, "LINK", PHONE, cutoff.atOffset(ZoneOffset.UTC).minusDays(30));
        UUID noteId = UUID.randomUUID();
        String racedKey = "client-notes/" + noteId + "/" + UUID.randomUUID() + ".jpg";
        fake().put(racedKey, new byte[]{1}, 1, "image/jpeg");
        try (Connection creator = jdbcTemplate.getDataSource().getConnection()) {
            creator.setAutoCommit(false);
            sharedAdvisory(creator, master.masterId(), MASTER_SALT);
            try (PreparedStatement lock = creator.prepareStatement("SELECT id FROM bookings WHERE id = ? FOR SHARE")) {
                lock.setObject(1, bookingId);
                lock.executeQuery();
            }
            insertFirstNote(creator, noteId, bookingId, racedKey);

            anonymisation.anonymiseDue(cutoff);

            assertThat(jdbcTemplate.queryForObject("SELECT guest_pii_anonymised_at IS NULL FROM bookings WHERE id = ?",
                    Boolean.class, bookingId)).as("claim skipped the locked booking").isTrue();
            creator.commit();
        }
        assertThat(noteRowsOf(bookingId)).as("note committed, nothing erased behind its back").isEqualTo(1);

        anonymisation.anonymiseDue(cutoff);

        assertThat(noteRowsOf(bookingId)).isZero();
        assertThat(rows("client_note_photos")).isZero();
        assertThat(liveKeys()).doesNotContain(racedKey);
    }

    @Test
    @DisplayName("race (first note, create side): a create waiting behind the anonymise claim's booking lock -> 409 CLIENT_NOTE_NOT_WRITABLE, no note row")
    void should_return409AndCreateNothing_when_firstNoteCreateWaitsBehindTheAnonymiseClaim() throws Exception {
        Master master = newMaster();
        UUID bookingId = guestBooking(master, "LINK", PHONE, daysAgo(2));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        ResponseEntity<String> created;
        try (Connection claim = jdbcTemplate.getDataSource().getConnection()) {
            claim.setAutoCommit(false);
            try (PreparedStatement wipe = claim.prepareStatement("UPDATE bookings SET guest_name = 'Гість', "
                    + "guest_surname = NULL, guest_phone = NULL, guest_pii_anonymised_at = now() WHERE id = ?")) {
                wipe.setObject(1, bookingId);
                wipe.executeUpdate();
            }
            Future<ResponseEntity<String>> creating = pool.submit(() -> putText(master.actor(), bookingId, "пізно"));
            awaitBlockedOnLock(creating);

            claim.commit();

            created = creating.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(created.getStatusCode()).as("body=%s", created.getBody()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(data(created).path("code").asText()).isEqualTo("CLIENT_NOTE_NOT_WRITABLE");
        assertThat(noteRowsOf(bookingId)).isZero();
    }

    @Test
    @DisplayName("race (first note, create side): a create waits for the client erase's EXCLUSIVE client lock -> 409 CLIENT_NOTE_NOT_WRITABLE after the detach, no note row")
    void should_return409AndCreateNothing_when_firstNoteCreateWaitsBehindTheClientEraseAdvisoryLock() throws Exception {
        Master master = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID bookingId = completedBooking(master, clientId, daysAgo(2));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        ResponseEntity<String> created;
        try (Connection erase = jdbcTemplate.getDataSource().getConnection()) {
            erase.setAutoCommit(false);
            exclusiveAdvisory(erase, clientId, CLIENT_SALT);
            Future<ResponseEntity<String>> creating = pool.submit(() -> putText(master.actor(), bookingId, "пізно"));
            awaitBlockedOnLock(creating);
            try (PreparedStatement detach = erase.prepareStatement(DETACH_SQL)) {
                detach.setObject(1, bookingId);
                detach.executeUpdate();
            }

            erase.commit();

            created = creating.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(created.getStatusCode()).as("body=%s", created.getBody()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(data(created).path("code").asText()).isEqualTo("CLIENT_NOTE_NOT_WRITABLE");
        assertThat(noteRowsOf(bookingId)).isZero();
    }

    private void insertFirstNote(Connection creator, UUID noteId, UUID bookingId, String key) throws Exception {
        try (PreparedStatement insertNote = creator.prepareStatement(
                "INSERT INTO client_notes (id, booking_id, version) VALUES (?, ?, 0)");
             PreparedStatement insertPhoto = creator.prepareStatement("INSERT INTO client_note_photos (id, note_id, "
                     + "position, object_key, content_type, size_bytes) VALUES (?, ?, 0, ?, 'image/jpeg', 1)")) {
            insertNote.setObject(1, noteId);
            insertNote.setObject(2, bookingId);
            insertNote.executeUpdate();
            insertPhoto.setObject(1, UUID.randomUUID());
            insertPhoto.setObject(2, noteId);
            insertPhoto.setString(3, key);
            insertPhoto.executeUpdate();
        }
    }

    /** Polls pg_stat_activity (bounded) until some backend waits on a lock, i.e. the delete is queued behind the insert. */
    private void awaitBlockedOnLock(Future<?> deleting) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            assertThat(deleting.isDone()).as("the delete must wait for the uncommitted photo insert").isFalse();
            Integer waiting = jdbcTemplate.queryForObject("SELECT count(*) FROM pg_stat_activity "
                    + "WHERE wait_event_type = 'Lock' AND datname = current_database()", Integer.class);
            if (waiting != null && waiting > 0) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        throw new AssertionError("the retention delete never queued behind the photo insert");
    }

    @Test
    @DisplayName("nothing is purged on rollback: rows and photo keys of a rolled-back delete survive intact")
    void should_purgeNothing_when_transactionRollsBack() {
        Master master = newMaster();
        UUID bookingId = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        String key = note(master, bookingId);

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            noteService.deleteForBookings(List.of(bookingId));
            status.setRollbackOnly();
        });

        assertThat(noteRowsOf(bookingId)).as("row restored by the rollback").isEqualTo(1);
        assertThat(rows("client_note_photos")).isEqualTo(1);
        assertThat(liveKeys()).as("blob not purged on rollback").contains(key);
    }

    // ── booking hard delete ──

    @Test
    @DisplayName("deleting the booking row cascades to the note and its photo rows (ON DELETE CASCADE)")
    void should_cascadeNoteRows_when_bookingHardDeleted() {
        Master master = newMaster();
        UUID bookingId = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        note(master, bookingId);

        jdbcTemplate.update("DELETE FROM bookings WHERE id = ?", bookingId);

        assertThat(rows("client_notes")).isZero();
        assertThat(rows("client_note_photos")).isZero();
    }

    // ── V275 schema contract (Q21: the migration's outcome is the contract) ──

    @Test
    @DisplayName("V275: a second note row for the same booking violates UNIQUE(booking_id)")
    void should_rejectSecondNoteRow_when_bookingAlreadyHasOne() {
        Master master = newMaster();
        UUID bookingId = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        note(master, bookingId);

        assertThatThrownBy(() -> jdbcTemplate.update("INSERT INTO client_notes (id, booking_id, version) VALUES (?, ?, 0)",
                UUID.randomUUID(), bookingId)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("V275: text_sealed must carry the v1: prefix, photo position is 0 or 1, the key must be a client-notes/ path")
    void should_rejectMalformedRows_when_constraintsViolated() {
        Master master = newMaster();
        UUID bookingId = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        UUID otherBooking = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(3));
        note(master, otherBooking);
        UUID noteId = jdbcTemplate.queryForObject("SELECT id FROM client_notes WHERE booking_id = ?", UUID.class,
                otherBooking);

        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO client_notes (id, booking_id, text_sealed, version) VALUES (?, ?, 'plaintext', 0)",
                UUID.randomUUID(), bookingId)).as("plaintext text_sealed").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbcTemplate.update("INSERT INTO client_note_photos (id, note_id, position, object_key, "
                        + "content_type, size_bytes) VALUES (?, ?, 2, 'client-notes/a/b.jpg', 'image/jpeg', 1)",
                UUID.randomUUID(), noteId)).as("position 2").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbcTemplate.update("INSERT INTO client_note_photos (id, note_id, position, object_key, "
                        + "content_type, size_bytes) VALUES (?, ?, 1, 'https://cdn.example/x.jpg', 'image/jpeg', 1)",
                UUID.randomUUID(), noteId)).as("a URL instead of a key").isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("V275 / D3: deleting the author's user row keeps the note and nulls author_user_id (ON DELETE SET NULL)")
    void should_keepNoteWithNullAuthor_when_authorUserDeleted() {
        Master master = newMaster();
        UUID bookingId = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        note(master, bookingId);
        Actor departedAuthor = fixtures.seedUser(Role.SALON_MASTER);
        jdbcTemplate.update("UPDATE client_notes SET author_user_id = ? WHERE booking_id = ?", departedAuthor.userId(),
                bookingId);

        jdbcTemplate.update("DELETE FROM users WHERE id = ?", departedAuthor.userId());

        assertThat(noteRowsOf(bookingId)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT author_user_id FROM client_notes WHERE booking_id = ?",
                UUID.class, bookingId)).isNull();
    }

    @Test
    @DisplayName("V275 sets a lock_timeout before taking locks on bookings / users / salons")
    void should_setLockTimeout_when_migrationAddsForeignKeys() throws Exception {
        String sql = new ClassPathResource("db/migration/V275__client_notes.sql")
                .getContentAsString(java.nio.charset.StandardCharsets.UTF_8).toLowerCase(java.util.Locale.ROOT);

        assertThat(sql).contains("lock_timeout");
    }
}
