package com.beautica.clientnote;

import com.beautica.auth.Role;
import com.beautica.support.ScheduleTestFixtures.Actor;
import com.beautica.support.ScheduleTestFixtures.SeededSalon;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 622 (D4, D11) — deadlock regression for the note retention steps of the account deletes. The documented lock
 * order is client advisory -> master advisory -> appointment header -> booking rows -> note rows; the erase's note step
 * locks ONLY note rows, so a concurrent status change / reschedule that holds its usual locks and then reaches for a
 * booking row can never close a cycle with it. Each test parks a "other writer" connection on the locks it holds first,
 * lets the account delete run into them, then lets the writer take its next lock: both must finish, no 40P01, no 500.
 *
 * <p>Phase 624: a first-note CREATE takes client advisory -> master advisory -> salon row (FOR SHARE, salon bookings) -> booking
 * row. It takes NO users-row lock up front (an up-front users FOR KEY SHARE held while waiting on the master advisory lock
 * deadlocks with the staff disposal's users FOR UPDATE, which runs under that advisory lock). SalonService's
 * {@code lockOwnerForCreate} is FOR NO KEY UPDATE, which does not conflict with the note's FK key-share.
 */
@Import(AbstractClientNoteIT.FakePrivateStorage.class)
@DisplayName("Client notes lock order — account delete vs concurrent booking writes (phase 622, D4/D11)")
class ClientNoteLockOrderIT extends AbstractClientNoteIT {

    private static final int RACE_ROUNDS = 3;

    @Test
    @DisplayName("client erase vs a provider completion (header -> booking rows): no deadlock, erase 204, writer not aborted")
    void should_finishBoth_when_clientEraseRunsAgainstHeaderThenBookingWriter() throws Exception {
        Master master = newMaster();
        Actor client = fixtures.seedUser(Role.CLIENT);
        UUID bookingId = completedBooking(master, client.userId(), daysAgo(2));
        UUID headerId = attachToVisitHeader(client.userId(), bookingId);
        assertThat(seedNote(master.actor(), bookingId, "нотатка", 1).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        ResponseEntity<String> erased;
        try (Connection writer = jdbcTemplate.getDataSource().getConnection()) {
            writer.setAutoCommit(false);
            lockRows(writer, "SELECT id FROM appointments WHERE id = ? FOR UPDATE", headerId);
            Future<ResponseEntity<String>> erasing = pool.submit(() -> get(client, "/api/v1/users/me", HttpMethod.DELETE));
            awaitBlockedOnLock(erasing, "the account delete");

            lockRows(writer, "SELECT id FROM bookings WHERE id = ? FOR UPDATE", bookingId);
            writer.commit();

            erased = erasing.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(erased.getStatusCode()).as("body=%s", erased.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(noteRowsOf(bookingId)).isZero();
    }

    @Test
    @DisplayName("client erase vs a client/master write (client lock -> master lock -> booking row): no deadlock, erase 204")
    void should_finishBoth_when_clientEraseRunsAgainstClientRescheduleLocks() throws Exception {
        Master master = newMaster();
        Actor client = fixtures.seedUser(Role.CLIENT);
        UUID bookingId = completedBooking(master, client.userId(), daysAgo(2));
        assertThat(seedNote(master.actor(), bookingId, "нотатка", 1).getStatusCode()).isEqualTo(HttpStatus.CREATED);

        ResponseEntity<String> erased = runAgainstReschedulePattern(client, client.userId(), master.masterId(), bookingId);

        assertThat(erased.getStatusCode()).as("body=%s", erased.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(noteRowsOf(bookingId)).isZero();
    }

    @Test
    @DisplayName("master self-delete vs a client/master write (client lock -> master lock -> booking row): no deadlock, delete 204")
    void should_finishBoth_when_masterSelfDeleteRunsAgainstClientRescheduleLocks() throws Exception {
        Master master = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID bookingId = completedBooking(master, clientId, daysAgo(2));
        assertThat(seedNote(master.actor(), bookingId, "нотатка", 1).getStatusCode()).isEqualTo(HttpStatus.CREATED);

        ResponseEntity<String> deleted = runAgainstReschedulePattern(master.actor(), clientId, master.masterId(), bookingId);

        assertThat(deleted.getStatusCode()).as("body=%s", deleted.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    @Test
    @DisplayName("client erase vs master self-delete (future booking + past noted booking): both 204 (no deadlock), no note row/key left")
    void should_neverDeadlock_when_clientEraseRacesMasterSelfDeleteWithFutureAndNotedBookings() throws Exception {
        for (int round = 0; round < RACE_ROUNDS; round++) {
            fake().clear();
            Master master = newMaster();
            Actor client = fixtures.seedUser(Role.CLIENT);
            UUID pastBookingId = completedBooking(master, client.userId(), daysAgo(2));
            UUID futureBookingId = booking(master, client.userId(), "CONFIRMED", daysAgo(-3));
            UUID headerId = attachToVisitHeader(client.userId(), futureBookingId);
            assertThat(seedNote(master.actor(), pastBookingId, "нотатка", 1).getStatusCode()).isEqualTo(HttpStatus.CREATED);
            assertThat(fake().liveKeys()).hasSize(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            ResponseEntity<String> erased;
            ResponseEntity<String> selfDeleted;
            try (Connection gate = jdbcTemplate.getDataSource().getConnection()) {
                gate.setAutoCommit(false);
                lockRows(gate, "SELECT id FROM appointments WHERE id = ? FOR UPDATE", headerId);
                Future<ResponseEntity<String>> erasing = pool.submit(() -> get(client, "/api/v1/users/me", HttpMethod.DELETE));
                awaitWaitingBackends(1, "the client erase", erasing);
                Future<ResponseEntity<String>> deleting = pool.submit(
                        () -> get(master.actor(), "/api/v1/users/me", HttpMethod.DELETE));
                awaitWaitingBackends(2, "the client erase and the master self-delete", erasing, deleting);

                gate.commit();

                erased = erasing.get(30, TimeUnit.SECONDS);
                selfDeleted = deleting.get(30, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }
            // The client queued first, so it wins the header and the master waits behind it; with the global order
            // (header -> booking -> notes on both sides) neither can close a cycle: both 204, never a 40P01 -> 409 / 500.
            assertThat(erased.getStatusCode()).as("erase body=%s", erased.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
            assertThat(selfDeleted.getStatusCode()).as("self-delete body=%s", selfDeleted.getBody())
                    .isEqualTo(HttpStatus.NO_CONTENT);
            assertThat(noteRowsOf(pastBookingId)).isZero();
            assertThat(fake().liveKeys()).isEmpty();
        }
    }

    /**
     * A reschedule's usual locks (exclusive per-client advisory, exclusive per-master advisory, then the booking row, in
     * that order) are held by {@code writer}; {@code deleter}'s account delete queues behind them; the writer then
     * finishes. Returns the delete's response.
     */
    private ResponseEntity<String> runAgainstReschedulePattern(Actor deleter, UUID clientId, UUID masterId, UUID bookingId)
            throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection writer = jdbcTemplate.getDataSource().getConnection()) {
            writer.setAutoCommit(false);
            lockRows(writer, "SELECT pg_advisory_xact_lock(hashtextextended(CAST(? AS text), 1))", clientId);
            lockRows(writer, "SELECT pg_advisory_xact_lock(hashtextextended(CAST(? AS text), 0))", masterId);
            lockRows(writer, "SELECT id FROM bookings WHERE id = ? FOR UPDATE", bookingId);
            Future<ResponseEntity<String>> deleting = pool.submit(() -> get(deleter, "/api/v1/users/me", HttpMethod.DELETE));
            awaitBlockedOnLock(deleting, "the master self-delete");

            writer.commit();

            return deleting.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("D8 / CLI-123 — a first note racing the salon deletion: the create waits on the salon row (FOR SHARE vs the delete's FOR NO KEY UPDATE), then sees the salon inactive: 404 and no note row survives")
    void should_return404AndKeepNoNote_when_firstNoteRacesSalonDeletion() throws Exception {
        SeededSalon salon = newSalon();
        Master master = salonMaster(salon);
        UUID bookingId = salonBooking(salon, master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        ResponseEntity<String> put;
        try (Connection deleter = jdbcTemplate.getDataSource().getConnection()) {
            deleter.setAutoCommit(false);
            lockRows(deleter, "SELECT id FROM salons WHERE id = ? FOR NO KEY UPDATE", salon.salonId());
            Future<ResponseEntity<String>> putting = pool.submit(() -> putText(master.actor(), bookingId, "гонка"));
            awaitBlockedOnLock(putting, "the first-note PUT");

            lockRows(deleter, "UPDATE salons SET is_active = false WHERE id = ?", salon.salonId());
            deleter.commit();

            put = putting.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(put.getStatusCode()).as("body=%s", put.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM client_notes WHERE salon_id = ?", Integer.class,
                salon.salonId())).isZero();
    }

    @Test
    @DisplayName("D8 lock order guard — the owner-as-master's first note on their own salon booking vs the REAL salon deletion (owner row FOR NO KEY UPDATE -> salon row): no deadlock, no orphan note")
    void should_finishBoth_when_ownerFirstNoteRacesRealSalonDeletion() throws Exception {
        SeededSalon salon = newSalon();
        Master owner = ownerMaster(salon);
        UUID bookingId = salonBooking(salon, owner, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        ResponseEntity<String> put;
        ResponseEntity<String> deletion;
        try (Connection gate = jdbcTemplate.getDataSource().getConnection()) {
            gate.setAutoCommit(false);
            lockRows(gate, "SELECT id FROM bookings WHERE id = ? FOR UPDATE", bookingId);
            Future<ResponseEntity<String>> putting = pool.submit(() -> putText(salon.owner(), bookingId, "власна"));
            awaitWaitingBackends(1, "the owner's first-note PUT", putting);
            Future<ResponseEntity<String>> deleting = pool.submit(
                    () -> get(salon.owner(), "/api/v1/salons/" + salon.salonId(), HttpMethod.DELETE));
            awaitWaitingBackends(2, "the owner's PUT and the salon deletion", putting, deleting);

            gate.commit();

            put = putting.get(30, TimeUnit.SECONDS);
            deletion = deleting.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(deletion.getStatusCode()).as("deletion body=%s", deletion.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(put.getStatusCode().value()).as("put body=%s", put.getBody()).isIn(200, 404);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM client_notes WHERE salon_id = ?", Integer.class,
                salon.salonId())).as("no note survives the salon").isZero();
    }

    @Test
    @DisplayName("lock order guard — a salon master's first note vs their OWN account self-delete (master advisory -> users row FOR UPDATE): both finish, no 40P01; the PUT is 200 or 404")
    void should_finishBoth_when_salonMasterFirstNoteRacesSelfDelete() throws Exception {
        SeededSalon salon = newSalon();
        Master master = salonMaster(salon);
        UUID bookingId = salonBooking(salon, master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        ResponseEntity<String> put;
        ResponseEntity<String> deletion;
        try (Connection gate = jdbcTemplate.getDataSource().getConnection()) {
            gate.setAutoCommit(false);
            lockRows(gate, "SELECT id FROM bookings WHERE id = ? FOR UPDATE", bookingId);
            Future<ResponseEntity<String>> putting = pool.submit(() -> putText(master.actor(), bookingId, "гонка"));
            awaitWaitingBackends(1, "the master's first-note PUT", putting);
            Future<ResponseEntity<String>> deleting = pool.submit(
                    () -> get(master.actor(), "/api/v1/users/me", HttpMethod.DELETE));
            awaitWaitingBackends(2, "the master's PUT and self-delete", putting, deleting);

            gate.commit();

            put = putting.get(30, TimeUnit.SECONDS);
            deletion = deleting.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(deletion.getStatusCode()).as("deletion body=%s", deletion.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(put.getStatusCode().value()).as("put body=%s", put.getBody()).isIn(200, 404);
    }

    @Test
    @DisplayName("no up-front users lock — while a first note waits on the master advisory lock it holds nothing on the users row: a FOR UPDATE on it (staff disposal) neither blocks nor deadlocks")
    void should_notHoldUsersRowLock_when_firstNoteWaitsOnMasterAdvisoryLock() throws Exception {
        SeededSalon salon = newSalon();
        Master master = salonMaster(salon);
        UUID bookingId = salonBooking(salon, master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        ResponseEntity<String> put;
        try (Connection gate = jdbcTemplate.getDataSource().getConnection()) {
            gate.setAutoCommit(false);
            // the staff disposal's order: master advisory (exclusive, same key as the service: salt 0) -> users row
            lockRows(gate, "SELECT pg_advisory_xact_lock(hashtextextended(CAST(? AS text), 0))", master.masterId());
            lockRows(gate, "SELECT id FROM users WHERE id = ? FOR NO KEY UPDATE", master.actor().userId());
            Future<ResponseEntity<String>> putting = pool.submit(() -> putText(master.actor(), bookingId, "гонка"));
            awaitBlockedOnLock(putting, "the first-note PUT");

            // an up-front users FOR KEY SHARE (held by the waiting PUT) would make this block -> 40P01 / lock timeout
            gate.createStatement().execute("SET LOCAL lock_timeout = '2s'");
            lockRows(gate, "SELECT id FROM users WHERE id = ? FOR UPDATE", master.actor().userId());
            gate.commit();

            put = putting.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(put.getStatusCode().value()).as("put body=%s", put.getBody()).isIn(200, 404);
    }

    /** A CONFIRMED visit header for {@code clientId} that now owns {@code bookingId}. */
    private UUID attachToVisitHeader(UUID clientId, UUID bookingId) {
        UUID headerId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO appointments (id, client_id, salon_id, status, booking_source, created_at, "
                + "updated_at) VALUES (?, ?, NULL, 'CONFIRMED', 'APP', NOW(), NOW())", headerId, clientId);
        jdbcTemplate.update("UPDATE bookings SET appointment_id = ? WHERE id = ?", headerId, bookingId);
        return headerId;
    }

    private static void lockRows(Connection connection, String sql, UUID id) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, id);
            statement.execute();
        }
    }

    /** Polls pg_stat_activity (bounded) until some backend waits on a lock, i.e. the delete is queued behind the writer. */
    private void awaitBlockedOnLock(Future<?> blocked, String what) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            assertThat(blocked.isDone()).as("%s must queue behind the lock holder", what).isFalse();
            Integer waiting = jdbcTemplate.queryForObject("SELECT count(*) FROM pg_stat_activity "
                    + "WHERE wait_event_type = 'Lock' AND datname = current_database()", Integer.class);
            if (waiting != null && waiting > 0) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        throw new AssertionError(what + " never queued behind the lock holder");
    }

    /**
     * Polls pg_stat_activity (bounded) until {@code count} backends wait on a lock, i.e. the deletes are queued behind the
     * gate. The client erase is started first and awaited alone, so it is first in the header row's lock queue and wins
     * it on release, the order that deadlocks if the master side already holds the note rows.
     */
    private void awaitWaitingBackends(int count, String what, Future<?>... blocked) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            for (Future<?> waiter : blocked) {
                assertThat(waiter.isDone()).as("%s must queue behind the gate", what).isFalse();
            }
            Integer waiting = jdbcTemplate.queryForObject("SELECT count(*) FROM pg_stat_activity "
                    + "WHERE wait_event_type = 'Lock' AND datname = current_database()", Integer.class);
            if (waiting != null && waiting >= count) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        throw new AssertionError(what + " never queued behind the gate");
    }
}
