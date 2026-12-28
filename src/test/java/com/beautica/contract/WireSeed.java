package com.beautica.contract;

import com.beautica.booking.BookingTestFixtures;
import com.beautica.booking.dto.BookingLinkKind;
import com.beautica.booking.service.RetiredSlugHasher;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Phase 702 — one fixed graph on top of {@link BookingTestFixtures}: every name, price and date that reaches a response
 * is a literal (dates are in 2035, after the pinned test clock or just before it), so the goldens never age.
 */
final class WireSeed {

    static final String CLIENT_EMAIL = "wire-client@beautica.test";
    static final String OWNER_EMAIL = "wire-owner@beautica.test";
    static final String SOLO_EMAIL = "wire-solo@beautica.test";
    private static final OffsetDateTime CREATED = OffsetDateTime.parse("2035-01-10T09:30:00Z");

    private final BookingTestFixtures fixtures;
    private final JdbcTemplate jdbc;

    record Graph(UUID clientId, UUID salonId, UUID masterId, UUID serviceId, UUID pastBooking, UUID nextBooking) {
    }

    WireSeed(TestRestTemplate rest, JdbcTemplate jdbc, ObjectMapper mapper, PasswordEncoder encoder) {
        this.fixtures = new BookingTestFixtures(rest, jdbc, mapper, encoder);
        this.jdbc = jdbc;
    }

    String token(String email) throws Exception {
        return fixtures.tokenFor(email);
    }

    UUID client(String email) {
        UUID id = fixtures.createUser(email, "CLIENT", null);
        name(id, "Марія", "Коваленко");
        return id;
    }

    Graph salonGraph() {
        UUID clientId = client(CLIENT_EMAIL);
        BookingTestFixtures.SalonFixture salon = fixtures.createSalon(OWNER_EMAIL);
        UUID ownerId = jdbc.queryForObject("SELECT id FROM users WHERE email = ?", UUID.class, OWNER_EMAIL);
        name(ownerId, "Олена", "Шевченко");
        UUID masterUserId = jdbc.queryForObject("SELECT user_id FROM masters WHERE id = ?", UUID.class, salon.masterId());
        jdbc.update("UPDATE users SET email = 'wire-master@beautica.test' WHERE id = ?", masterUserId);
        name(masterUserId, "Ірина", "Бойко");
        jdbc.update("UPDATE salons SET name = 'Салон «Веснянка»', description = 'Манікюр та догляд 💅 — щодня', "
                        + "street = 'вулиця Соборна', building_no = '12а', created_at = ?, updated_at = ? WHERE id = ?",
                CREATED, CREATED, salon.salonId());
        jdbc.update("UPDATE masters SET created_at = ?, updated_at = ? WHERE id = ?", CREATED, CREATED, salon.masterId());
        fixtures.addWorkingHoursForEveryDay(salon.masterId());
        UUID serviceId = fixtures.createSalonService(salon.salonId(), salon.masterId());
        jdbc.update("UPDATE service_definitions SET name = 'Манікюр класичний', created_at = ?, updated_at = ? "
                        + "WHERE owner_id = ?", CREATED, CREATED, salon.salonId());

        UUID past = booking(clientId, salon, serviceId, "COMPLETED", "2035-02-12T10:00:00+02:00", "500.00");
        UUID next = booking(clientId, salon, serviceId, "CONFIRMED", "2035-03-12T10:00:00+02:00", "100.50");
        booking(clientId, salon, serviceId, "CONFIRMED", "2035-03-13T14:30:00+02:00", "100");
        return new Graph(clientId, salon.salonId(), salon.masterId(), serviceId, past, next);
    }

    /** An independent master with no services yet; returns the masters.id. */
    UUID soloMaster() {
        UUID masterId = fixtures.createIndependentMaster(SOLO_EMAIL);
        UUID userId = jdbc.queryForObject("SELECT user_id FROM masters WHERE id = ?", UUID.class, masterId);
        name(userId, "Софія", "Мельник");
        return masterId;
    }

    /** Gives the solo master one priced service and hours, so the master search has a row to show. */
    UUID soloService(UUID masterId) {
        fixtures.addWorkingHoursForEveryDay(masterId);
        UUID serviceId = fixtures.createIndependentMasterService(masterId, "Педикюр", 90);
        jdbc.update("UPDATE service_definitions SET base_price = 100.50, created_at = ?, updated_at = ? "
                + "WHERE owner_id = ?", CREATED, CREATED, masterId);
        // The write path keeps this denormalised search column; a raw seed has to set it too.
        jdbc.update("UPDATE masters SET min_effective_price = 100.50 WHERE id = ?", masterId);
        return serviceId;
    }

    /** A booking-link slug that was revoked: the public page answers 410 for it. */
    void retireMasterSlug(String slug) {
        jdbc.update("INSERT INTO retired_booking_slugs (kind, slug_hash, reason, retired_at) "
                + "VALUES ('MASTER', ?, 'REVOKED', ?)", RetiredSlugHasher.hash(BookingLinkKind.MASTER, slug), CREATED);
    }

    /** More future bookings than one account self-delete may cancel (the cap is 50). */
    void futureBookingsOverDeletionCap(Graph graph) {
        BookingTestFixtures.SalonFixture salon =
                new BookingTestFixtures.SalonFixture(graph.salonId(), OWNER_EMAIL, graph.masterId(), null);
        for (int day = 0; day < 51; day++) {
            booking(graph.clientId(), salon, graph.serviceId(), "CONFIRMED",
                    OffsetDateTime.parse("2035-04-02T10:00:00+03:00").plusDays(day).toString(), "500.00");
        }
    }

    /** Extra hours 20:00-22:00 on {@code date}, one booking inside the weekly hours and one inside the extras. */
    void conflictDay(Graph graph, String date) {
        BookingTestFixtures.SalonFixture salon =
                new BookingTestFixtures.SalonFixture(graph.salonId(), OWNER_EMAIL, graph.masterId(), null);
        UUID extra = UUID.randomUUID();
        jdbc.update("INSERT INTO schedule_extra_hours (id, master_id, date, mode, created_at, updated_at) "
                + "VALUES (?, ?, ?::date, 'INTERVAL', ?, ?)", extra, graph.masterId(), date, CREATED, CREATED);
        jdbc.update("INSERT INTO schedule_extra_hours_intervals (extra_id, start_time, end_time) "
                + "VALUES (?, '20:00', '22:00')", extra);
        booking(graph.clientId(), salon, graph.serviceId(), "CONFIRMED", date + "T10:00:00+02:00", "500.00");
        booking(graph.clientId(), salon, graph.serviceId(), "CONFIRMED", date + "T20:30:00+02:00", "500.00");
    }

    /** One 4-star review of the finished booking; the caller recalculates the aggregates. */
    void review(Graph graph) {
        jdbc.update("INSERT INTO reviews (id, booking_id, client_id, master_id, salon_id, rating, created_at, "
                        + "updated_at) VALUES (?, ?, ?, ?, ?, 4, ?, ?)",
                UUID.randomUUID(), graph.pastBooking(), graph.clientId(), graph.masterId(), graph.salonId(),
                CREATED, CREATED);
    }

    /** Rows of the legacy {@code working_hours} table, the only source of the master profile's {@code workingHours}. */
    void legacyWorkingHours(UUID masterId) {
        for (int day = 1; day <= 2; day++) {
            jdbc.update("INSERT INTO working_hours (id, master_id, day_of_week, start_time, end_time) "
                    + "VALUES (?, ?, ?, '09:00', '18:30')", UUID.randomUUID(), masterId, day);
        }
    }

    void notifications(UUID recipientId, UUID firstBooking, UUID secondBooking) {
        notification(recipientId, "BOOKING_RESCHEDULED", firstBooking, "2035-03-01T12:00:00Z", null);
        notification(recipientId, "BOOKING_DECLINED", secondBooking, "2035-03-02T08:15:30.250Z",
                "2035-03-02T09:00:00Z");
    }

    private void notification(UUID recipient, String type, UUID bookingId, String createdAt, String readAt) {
        jdbc.update("INSERT INTO in_app_notification (id, recipient_user_id, type, booking_id, dedup_key, created_at, "
                        + "read_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                UUID.randomUUID(), recipient, type, bookingId, type + ":" + bookingId, OffsetDateTime.parse(createdAt),
                readAt == null ? null : OffsetDateTime.parse(readAt));
    }

    private UUID booking(UUID clientId, BookingTestFixtures.SalonFixture salon, UUID serviceId, String status,
                         String startsAt, String price) {
        UUID id = UUID.randomUUID();
        OffsetDateTime start = OffsetDateTime.parse(startsAt);
        jdbc.update("INSERT INTO bookings (id, client_id, master_id, master_service_id, salon_id, status, starts_at, "
                        + "ends_at, price_at_booking, duration_minutes_at_booking, buffer_minutes_at_booking, "
                        + "booking_source, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::numeric, 60, 0, "
                        + "'APP', ?, ?)",
                id, clientId, salon.masterId(), serviceId, salon.salonId(), status, start, start.plusMinutes(60),
                price, CREATED, CREATED);
        return id;
    }

    private void name(UUID userId, String first, String last) {
        jdbc.update("UPDATE users SET first_name = ?, last_name = ?, created_at = ?, updated_at = ? WHERE id = ?",
                first, last, CREATED, CREATED, userId);
    }
}
