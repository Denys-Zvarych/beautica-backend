package com.beautica.migration;

import com.beautica.TestPostgresImage;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 772 (D30) — V294 and V295 are expand only: rows that existed before stay empty, a booking inserted by any
 * build afterwards gets {@code true}. Own container, seeded under V293.
 */
@DisplayName("V294 / V295 — guest page flag and SIM proof date (phase 772)")
class V294V295MigrationTest {

    private static PostgreSQLContainer<?> postgres;
    private static JdbcTemplate jdbc;
    private static BookingMigrationFixtures.Ids ids;
    private static UUID oldBooking;
    private static int day;

    @BeforeAll
    static void seedUnderV293AndMigrate() {
        postgres = new PostgreSQLContainer<>(TestPostgresImage.IMAGE);
        postgres.start();
        var dataSource = new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        migrateTo(dataSource, "293");
        ids = BookingMigrationFixtures.seedBookingGraph(jdbc);
        oldBooking = insertBooking();
        jdbc.update("INSERT INTO telegram_links (id, phone_hash, chat_id, status, linked_at, status_changed_at) "
                + "VALUES (?, ?, 42, 'ACTIVE', now(), now())", UUID.randomUUID(), new byte[32]);
        migrateTo(dataSource, "295");
    }

    @AfterAll
    static void stop() {
        postgres.stop();
    }

    private static void migrateTo(DriverManagerDataSource dataSource, String version) {
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").target(version).load().migrate();
    }

    /** Names no column of V294, like the previous build. */
    private static UUID insertBooking() {
        UUID id = UUID.randomUUID();
        day++;
        jdbc.update("INSERT INTO bookings (id, client_id, master_id, master_service_id, status, starts_at, ends_at, "
                        + "price_at_booking, duration_minutes_at_booking, buffer_minutes_at_booking, created_at, "
                        + "updated_at) VALUES (?, ?, ?, ?, 'CONFIRMED', now() + make_interval(days => ?), "
                        + "now() + make_interval(days => ?) + interval '1 hour', 350.00, 60, 0, now(), now())",
                id, ids.clientId(), ids.masterId(), ids.masterServiceId(), day, day);
        return id;
    }

    private Boolean flagOf(UUID booking) {
        return jdbc.queryForObject("SELECT guest_page_sms_only FROM bookings WHERE id = ?", Boolean.class, booking);
    }

    @Test
    @DisplayName("an old row stays empty (no proof)")
    void should_leaveOldRowEmpty_when_migrated() {
        assertThat(flagOf(oldBooking)).isNull();
    }

    @Test
    @DisplayName("an insert without the column gets true")
    void should_defaultToTrue_when_insertedWithoutTheColumn() {
        assertThat(flagOf(insertBooking())).isTrue();
    }

    @Test
    @DisplayName("an existing guest link has no proof date; the column has no default")
    void should_leaveLinkWithoutProof_when_migrated() {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM telegram_links WHERE sms_proved_at IS NULL",
                Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT column_default FROM information_schema.columns "
                + "WHERE table_name = 'telegram_links' AND column_name = 'sms_proved_at'", String.class)).isNull();
    }
}
