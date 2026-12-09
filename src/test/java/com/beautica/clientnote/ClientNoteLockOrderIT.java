package com.beautica.clientnote;

import com.beautica.auth.Role;
import com.beautica.support.ScheduleTestFixtures.Actor;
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
            awaitBlockedOnLock(erasing);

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
                awaitWaitingBackends(1, erasing);
                Future<ResponseEntity<String>> deleting = pool.submit(
                        () -> get(master.actor(), "/api/v1/users/me", HttpMethod.DELETE));
                awaitWaitingBackends(2, erasing, deleting);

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
            awaitBlockedOnLock(deleting);

            writer.commit();

            return deleting.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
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
    private void awaitBlockedOnLock(Future<?> deleting) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            assertThat(deleting.isDone()).as("the account delete must queue behind the writer's locks").isFalse();
            Integer waiting = jdbcTemplate.queryForObject("SELECT count(*) FROM pg_stat_activity "
                    + "WHERE wait_event_type = 'Lock' AND datname = current_database()", Integer.class);
            if (waiting != null && waiting > 0) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        throw new AssertionError("the account delete never queued behind the writer");
    }

    /**
     * Polls pg_stat_activity (bounded) until {@code count} backends wait on a lock, i.e. the deletes are queued behind the
     * gate. The client erase is started first and awaited alone, so it is first in the header row's lock queue and wins
     * it on release, the order that deadlocks if the master side already holds the note rows.
     */
    private void awaitWaitingBackends(int count, Future<?>... deletes) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            for (Future<?> delete : deletes) {
                assertThat(delete.isDone()).as("the deletes must queue behind the gate").isFalse();
            }
            Integer waiting = jdbcTemplate.queryForObject("SELECT count(*) FROM pg_stat_activity "
                    + "WHERE wait_event_type = 'Lock' AND datname = current_database()", Integer.class);
            if (waiting != null && waiting >= count) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        throw new AssertionError("the deletes never queued behind the gate");
    }
}
