package com.beautica.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.beautica.TestPostgresImage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Phase 770 — V287 copies the client's note from the {@code appointments} header to its bookings. Own container: the
 * shared one is already past V287, so no un-backfilled row could be shown to the migration. Migrates to 286, seeds
 * the production shapes, then migrates to 287.
 */
@DisplayName("V287 migration — the visit's note is copied to its bookings, never onto erased or detached rows")
class V287BookingNoteBackfillMigrationTest {

    private static final String SCRIPT = "db/migration/V287__backfill_booking_client_comment.sql";
    private static final OffsetDateTime SEEDED_AT = OffsetDateTime.parse("2026-01-01T10:00:00Z");

    private static PostgreSQLContainer<?> postgres;
    private static DataSource dataSource;
    private static JdbcTemplate jdbc;

    private static UUID masterId;
    private static UUID masterServiceId;
    private static UUID client;
    private static UUID otherClient;
    private static int hour;

    /** Booking id → the {@code client_comment} it must hold after the migration ({@code null} = none). */
    private static final Map<UUID, String> EXPECTED = new LinkedHashMap<>();
    private static final Map<UUID, String> LABELS = new LinkedHashMap<>();

    @BeforeAll
    static void seedUnderV286AndMigrate() {
        postgres = new PostgreSQLContainer<>(TestPostgresImage.IMAGE);
        postgres.start();
        dataSource = new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        migrateTo("286");
        seedProvider();

        UUID visitA = appHeader(client, "Нотатка А");
        for (String status : new String[] {"CONFIRMED", "CANCELLED", "DECLINED", "COMPLETED", "NOT_COMPLETED"}) {
            expect("app " + status, appBooking(visitA, client, status, null), "Нотатка А");
        }
        UUID visitB = appHeader(client, "Нотатка Б");
        expect("second app visit", appBooking(visitB, client, "CONFIRMED", null), "Нотатка Б");

        UUID guest = guestHeader("Нотатка гостя");
        expect("guest, first", guestBooking(guest, null), "Нотатка гостя");
        expect("guest, second", guestBooking(guest, null), "Нотатка гостя");

        UUID attached = guestHeader("Нотатка прив'язаного");
        jdbc.update("UPDATE appointments SET client_id = ?, client_link_reason = 'BOOKING', client_linked_at = now(), "
                + "guest_phone = NULL WHERE id = ?", client, attached);
        UUID attachedBooking = guestBooking(attached, null);
        jdbc.update("UPDATE bookings SET client_id = ?, client_link_reason = 'BOOKING', client_linked_at = now(), "
                + "guest_phone = NULL WHERE id = ?", client, attachedBooking);
        expect("attached guest", attachedBooking, "Нотатка прив'язаного");

        UUID staff = header("STAFF", null, null, "Гість", "Гончар", "+380501110000", "CONFIRMED");
        expect("staff visit without a note", insertBooking(
                staff, null, "STAFF", "CONFIRMED", "Гість", "Гончар", "+380501110000", null, null), null);

        // Not copied — one row per condition of the WHERE.
        UUID underLiveNote = guestHeader("Нотатка стертого");
        UUID anonymised = guestBooking(underLiveNote, null);
        jdbc.update("UPDATE bookings SET guest_name = 'Видалений гість', guest_surname = NULL, guest_phone = NULL, "
                + "cancel_token_hash = NULL, cancel_token_sealed = NULL, guest_pii_anonymised_at = now(), "
                + "status = 'COMPLETED' WHERE id = ?", anonymised);
        expect("anonymised booking", anonymised, null);

        UUID liveGuest = guestHeader("Нотатка від'єднаного запису");
        UUID detachedBooking = guestBooking(liveGuest, null);
        detach("bookings", detachedBooking);
        expect("detached booking, live header", detachedBooking, null);

        UUID detachedHeader = guestHeader("Нотатка від'єднаного візиту");
        UUID underDetached = guestBooking(detachedHeader, null);
        detach("appointments", detachedHeader);
        expect("booking under a detached header", underDetached, null);

        UUID foreign = appHeader(client, "Чужа нотатка");
        expect("booking of another client", appBooking(foreign, otherClient, "CONFIRMED", null), null);

        UUID own = appHeader(client, "Нотатка візиту");
        expect("booking with its own note", appBooking(own, client, "CONFIRMED", "Власна"), "Власна");

        migrateTo("287");
    }

    @AfterAll
    static void stopContainer() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    @Test
    @DisplayName("every row holds exactly its expected note and updated_at is untouched")
    void should_copyNoteOnlyToEligibleBookings_when_migrated() {
        for (Map.Entry<UUID, String> row : EXPECTED.entrySet()) {
            Map<String, Object> actual = jdbc.queryForMap(
                    "SELECT client_comment, updated_at FROM bookings WHERE id = ?", row.getKey());
            assertThat(actual.get("client_comment")).as(LABELS.get(row.getKey())).isEqualTo(row.getValue());
            assertThat(((java.sql.Timestamp) actual.get("updated_at")).toInstant())
                    .as("updated_at, %s", LABELS.get(row.getKey()))
                    .isEqualTo(SEEDED_AT.toInstant());
        }
    }

    @Test
    @DisplayName("running the file again changes 0 rows")
    void should_changeNothing_when_fileRunsAgain() throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            assertThat(runScript(connection)).isZero();
        }
    }

    @Test
    @DisplayName("an erase that holds the row wins: the waiting backfill re-checks it and restores no note")
    void should_notRestoreNote_when_eraseHoldsTheRow() throws Exception {
        UUID visit = guestHeader("Нотатка під стиранням");
        UUID bookingId = guestBooking(visit, null);
        try (Connection erase = dataSource.getConnection(); Connection backfill = dataSource.getConnection()) {
            erase.setAutoCommit(false);
            try (Statement statement = erase.createStatement()) {
                statement.executeUpdate("UPDATE bookings SET guest_name = 'Видалений гість', guest_surname = NULL, "
                        + "guest_phone = NULL, client_comment = NULL, cancel_token_hash = NULL, "
                        + "cancel_token_sealed = NULL, guest_pii_anonymised_at = now(), status = 'COMPLETED' "
                        + "WHERE id = '" + bookingId + "'");
            }
            int backfillPid = pidOf(backfill);
            CompletableFuture<Integer> updated = CompletableFuture.supplyAsync(() -> {
                try {
                    return runScript(backfill);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            await().atMost(Duration.ofSeconds(2)).pollInterval(Duration.ofMillis(20)).until(() ->
                    Boolean.TRUE.equals(jdbc.queryForObject("SELECT count(*) > 0 FROM pg_stat_activity "
                            + "WHERE pid = ? AND wait_event_type = 'Lock'", Boolean.class, backfillPid)));

            erase.commit();

            assertThat(updated.get(10, TimeUnit.SECONDS)).isZero();
        }
        assertThat(jdbc.queryForObject("SELECT client_comment FROM bookings WHERE id = ?", String.class, bookingId))
                .isNull();
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private static void migrateTo(String target) {
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").target(target).load().migrate();
    }

    /** Executes the migration file itself in one transaction and returns its total update count. */
    private static int runScript(Connection connection) throws SQLException, IOException {
        String sql;
        try (InputStream in = V287BookingNoteBackfillMigrationTest.class.getClassLoader().getResourceAsStream(SCRIPT)) {
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        connection.setAutoCommit(false);
        int total = 0;
        try (Statement statement = connection.createStatement()) {
            boolean resultSet = statement.execute(sql);
            while (resultSet || statement.getUpdateCount() != -1) {
                total += resultSet ? 0 : statement.getUpdateCount();
                resultSet = statement.getMoreResults();
            }
        }
        connection.commit();
        return total;
    }

    private static int pidOf(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT pg_backend_pid()")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static void expect(String label, UUID bookingId, String note) {
        EXPECTED.put(bookingId, note);
        LABELS.put(bookingId, label);
    }

    private static UUID user(String role) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash, role, is_active, created_at, updated_at) "
                + "VALUES (?, ?, 'x', ?, true, now(), now())", id, "v287-" + id + "@example.com", role);
        return id;
    }

    private static void seedProvider() {
        client = user("CLIENT");
        otherClient = user("CLIENT");
        UUID masterUser = user("INDEPENDENT_MASTER");
        masterId = UUID.randomUUID();
        jdbc.update("INSERT INTO masters (id, user_id, master_type, is_active, created_at, updated_at) "
                + "VALUES (?, ?, 'INDEPENDENT_MASTER', true, now(), now())", masterId, masterUser);
        UUID serviceDefId = UUID.randomUUID();
        jdbc.update("INSERT INTO service_definitions (id, owner_type, owner_id, name, service_type_id, "
                + "base_duration_minutes, price_type, base_price, buffer_minutes_after, is_active, created_at, "
                + "updated_at) VALUES (?, 'INDEPENDENT_MASTER', ?, 'Svc', (SELECT id FROM service_types LIMIT 1), "
                + "60, 'FIXED', 500, 0, true, now(), now())", serviceDefId, masterUser);
        masterServiceId = UUID.randomUUID();
        jdbc.update("INSERT INTO master_services (id, master_id, service_def_id, is_active, created_at, updated_at) "
                + "VALUES (?, ?, ?, true, now(), now())", masterServiceId, masterId, serviceDefId);
    }

    private static UUID header(String source, UUID clientId, String note, String guestName, String guestSurname,
                               String guestPhone, String status) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO appointments (id, client_id, status, client_comment, booking_source, guest_name, "
                + "guest_surname, guest_phone, cancel_token, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, clientId, status, note, source, guestName, guestSurname, guestPhone,
                "LINK".equals(source) ? UUID.randomUUID() : null, SEEDED_AT, SEEDED_AT);
        return id;
    }

    private static UUID appHeader(UUID clientId, String note) {
        return header("APP", clientId, note, null, null, null, "CONFIRMED");
    }

    private static UUID guestHeader(String note) {
        return header("LINK", null, note, "Олена", "Коваль", "+380509998877", "CONFIRMED");
    }

    private static UUID appBooking(UUID appointmentId, UUID clientId, String status, String note) {
        return insertBooking(appointmentId, clientId, "APP", status, null, null, null, null, note);
    }

    private static UUID guestBooking(UUID appointmentId, String note) {
        return insertBooking(appointmentId, null, "LINK", "CONFIRMED", "Олена", "Коваль", "+380509998877",
                UUID.randomUUID(), note);
    }

    private static UUID insertBooking(UUID appointmentId, UUID clientId, String source, String status,
                                      String guestName, String guestSurname, String guestPhone, UUID cancelToken,
                                      String note) {
        UUID id = UUID.randomUUID();
        OffsetDateTime start = SEEDED_AT.plusHours(2L * hour++);
        jdbc.update("INSERT INTO bookings (id, appointment_id, client_id, master_id, master_service_id, status, "
                + "booking_source, guest_name, guest_surname, guest_phone, cancel_token, client_comment, starts_at, "
                + "ends_at, price_at_booking, duration_minutes_at_booking, buffer_minutes_at_booking, created_at, "
                + "updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 500.00, 60, 0, ?, ?)",
                id, appointmentId, clientId, masterId, masterServiceId, status, source, guestName, guestSurname,
                guestPhone, cancelToken, note, start, start.plusHours(1), SEEDED_AT, SEEDED_AT);
        return id;
    }

    private static void detach(String table, UUID id) {
        jdbc.update("UPDATE " + table + " SET client_detached_at = now(), client_id = NULL, "
                + "guest_name = 'Видалений клієнт', guest_surname = NULL, guest_phone = NULL, "
                + "cancel_token_hash = NULL, cancel_token_sealed = NULL WHERE id = ?", id);
    }
}
