package com.beautica.dashboard.ops;

import com.beautica.AbstractIntegrationTest;
import com.beautica.booking.BookingTestFixtures;
import com.beautica.common.TimeZones;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Phase 795 (D2, D3, D8) — the counts on real PostgreSQL. */
@DisplayName("DailyNumbersRepository — windows, review accounts, code rows, pauses (phase 795)")
class DailyNumbersRepositoryIT extends AbstractIntegrationTest {

    private static final Instant NOW = Instant.parse("2027-01-02T06:30:00Z");
    private static final Duration SECOND = Duration.ofSeconds(1);
    private static final Duration DAY = Duration.ofHours(24);

    @Autowired
    private DailyNumbersRepository repository;

    private int slot;

    private BookingTestFixtures fixtures() {
        return new BookingTestFixtures(null, jdbcTemplate, null, new BCryptPasswordEncoder(4));
    }

    private static OffsetDateTime utc(Instant at) {
        return OffsetDateTime.ofInstant(at, ZoneOffset.UTC);
    }

    private UUID user(String role, Instant createdAt, boolean review) {
        UUID id = fixtures().createUser(UUID.randomUUID() + "@beautica.test", role, null);
        jdbcTemplate.update("UPDATE users SET created_at = ?, is_review_account = ? WHERE id = ?",
                utc(createdAt), review, id);
        return id;
    }

    private void booking(UUID masterId, UUID masterServiceId, UUID clientId, String source, Instant createdAt) {
        OffsetDateTime starts = utc(NOW).plusDays(1).plusHours(2L * slot++);
        boolean guest = clientId == null;
        jdbcTemplate.update("INSERT INTO bookings (id, client_id, master_id, master_service_id, status, starts_at, "
                        + "ends_at, price_at_booking, duration_minutes_at_booking, buffer_minutes_at_booking, "
                        + "booking_source, guest_name, guest_surname, guest_phone, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, 500.00, 60, 0, ?, ?, ?, ?, ?, ?)",
                UUID.randomUUID(), clientId, masterId, masterServiceId, guest ? "COMPLETED" : "CONFIRMED", starts, starts.plusHours(1), source,
                guest ? "Guest" : null, guest ? "Guest" : null, guest ? "+380500000001" : null,
                utc(createdAt), utc(createdAt));
    }

    private void push(UUID userId, Instant createdAt) {
        jdbcTemplate.update("INSERT INTO device_tokens (id, user_id, token, platform, is_active, created_at, updated_at)"
                + " VALUES (?, ?, ?, 'ANDROID', true, ?, ?)",
                UUID.randomUUID(), userId, UUID.randomUUID().toString(), utc(createdAt), utc(createdAt));
    }

    private void code(String phone, Instant createdAt, int attempts, int failed, boolean used) {
        jdbcTemplate.update("INSERT INTO phone_otps (phone, code_hash, purpose, created_at, expires_at, attempts, "
                        + "failed_attempts, used) VALUES (?, repeat('a', 64), 'GUEST_BOOKING', ?, ?, ?, ?, ?)",
                phone, utc(createdAt), utc(createdAt.plusSeconds(600)), attempts, failed, used);
    }

    @ParameterizedTest(name = "now = {0} Kyiv")
    @CsvSource({"2027-01-02T08:30:00", "2027-03-28T08:30:00", "2027-10-31T08:30:00"})
    void should_countTheLast24Hours_when_atTheEdges(String local) {
        Instant now = LocalDateTime.parse(local).atZone(TimeZones.KYIV).toInstant();
        user("CLIENT", now.minus(DAY), false);
        user("CLIENT", now.minus(DAY).plus(SECOND), false);
        user("SALON_OWNER", now, false);
        user("CLIENT", now.plus(SECOND), false);

        assertThat(repository.newUsersByRole(now.minus(DAY), now))
                .isEqualTo(Map.of("CLIENT", 1L, "SALON_OWNER", 1L));
    }

    @Test
    @DisplayName("review accounts and their bookings are left out, also a guest booking at a review master")
    void should_leaveOutReviewAccounts() {
        Instant at = NOW.minusSeconds(60);
        UUID master = fixtures().createIndependentMaster("real-master@beautica.test");
        UUID service = fixtures().createIndependentMasterService(master);
        UUID reviewMaster = fixtures().createIndependentMaster("review-master@beautica.test");
        UUID reviewService = fixtures().createIndependentMasterService(reviewMaster);
        jdbcTemplate.update("UPDATE users SET created_at = ?", utc(NOW.minus(Duration.ofDays(90))));
        fixtures().flagMasterUser(reviewMaster);
        UUID client = user("CLIENT", at, false);
        UUID reviewClient = user("CLIENT", at, true);
        booking(master, service, client, "APP", at);
        booking(master, service, null, "LINK", at);
        booking(master, service, null, "STAFF", at);
        booking(master, service, reviewClient, "APP", at);
        booking(reviewMaster, reviewService, null, "LINK", at);
        push(client, at);
        push(reviewClient, at);

        assertThat(repository.newUsersByRole(NOW.minus(DAY), NOW)).isEqualTo(Map.of("CLIENT", 1L));
        assertThat(repository.newBookingsBySource(NOW.minus(DAY), NOW))
                .isEqualTo(Map.of("APP", 1L, "LINK", 1L, "STAFF", 1L));
        assertThat(repository.newPushPhones(NOW.minus(DAY), NOW)).isEqualTo(1);
        assertThat(repository.bookingActivity("LINK", NOW.minus(Duration.ofDays(60)), NOW).successes()).isEqualTo(1);
    }

    @Test
    @DisplayName("code rows as in 788: confirmed counts at once, fresh and replaced codes are left out")
    void should_readCodesAsIn788() {
        code("+380501111101", NOW.minus(Duration.ofHours(1)), 1, 0, true);
        code("+380501111102", NOW.minus(Duration.ofHours(1)), 1, 1, false);
        code("+380501111103", NOW.minus(Duration.ofMinutes(5)), 0, 0, false);
        code("+380501111104", NOW.minus(Duration.ofHours(1)), 0, 0, true);
        code("+380501111105", NOW.minus(Duration.ofHours(25)), 0, 0, false);
        UUID reviewer = user("CLIENT", NOW.minus(Duration.ofDays(9)), true);
        jdbcTemplate.update("UPDATE users SET phone_number = '+380501111106' WHERE id = ?", reviewer);
        code("+380501111106", NOW.minus(Duration.ofHours(1)), 0, 0, false);

        assertThat(repository.codeNumbers(NOW.minus(DAY), NOW.minus(Duration.ofMinutes(20))))
                .isEqualTo(new DailyNumbersRepository.CodeNumbers(2, 1));
    }

    @Test
    @DisplayName("one outage of 10 days does not hide a new one: the second longest pause is used, not the silence")
    void should_takeSecondLongestPause() {
        Instant start = NOW.minus(Duration.ofDays(30));
        user("CLIENT", start, false);
        Instant at = start.plus(Duration.ofDays(10));
        for (int i = 0; i < 10; i++) {
            user("CLIENT", at.plus(Duration.ofHours(30L * i)), false);
        }

        DailyNumbersRepository.Activity activity = repository.userActivity(NOW.minus(Duration.ofDays(60)), NOW);

        assertThat(activity.successes()).isEqualTo(11);
        assertThat(activity.secondPause()).isEqualTo(Duration.ofHours(30));
        assertThat(activity.lastAt()).isEqualTo(at.plus(Duration.ofHours(270)));
    }

    @Test
    @DisplayName("given up messages of the last 24 h only")
    void should_countDeadMessages() {
        for (Instant at : new Instant[] {NOW.minus(DAY), NOW.minusSeconds(60)}) {
            jdbcTemplate.update("INSERT INTO notification_outbox (id, event_type, aggregate_id, status, attempts, created_at, "
                    + "updated_at) VALUES (?, 'NEW_BOOKING', ?, 'DEAD', 5, ?, ?)",
                    UUID.randomUUID(), UUID.randomUUID(), utc(at), utc(at));
        }

        assertThat(repository.givenUpMessages(NOW.minus(DAY), NOW)).isEqualTo(1);
    }

    private void dead(String type, UUID aggregateId) {
        jdbcTemplate.update("INSERT INTO notification_outbox (id, event_type, aggregate_id, payload, status, attempts, "
                + "created_at, updated_at) VALUES (?, ?, ?, '{}', 'DEAD', 5, ?, ?)",
                UUID.randomUUID(), type, aggregateId, utc(NOW.minusSeconds(60)), utc(NOW.minusSeconds(60)));
    }

    private UUID feedRow(UUID recipient) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO in_app_notification (id, recipient_user_id, subject_user_id, type, dedup_key) "
                + "VALUES (?, ?, ?, 'INVITE_ACCEPTED', ?)", id, recipient, recipient, "INVITE_ACCEPTED:" + id);
        return id;
    }

    @Test
    @DisplayName("given up messages about a review account or its booking are not counted; one without an id is")
    void should_leaveOutDeadMessages_when_aboutReviewAccounts() {
        UUID master = fixtures().createIndependentMaster("real-master@beautica.test");
        UUID service = fixtures().createIndependentMasterService(master);
        UUID reviewMaster = fixtures().createIndependentMaster("review-master@beautica.test");
        UUID reviewService = fixtures().createIndependentMasterService(reviewMaster);
        fixtures().flagMasterUser(reviewMaster);
        UUID reviewer = user("CLIENT", NOW.minus(Duration.ofDays(9)), true);
        UUID client = user("CLIENT", NOW.minus(Duration.ofDays(9)), false);
        booking(master, service, client, "APP", NOW);
        booking(reviewMaster, reviewService, client, "APP", NOW);
        dead("NEW_BOOKING", bookingOf(master));
        dead("NEW_BOOKING", bookingOf(reviewMaster));
        dead("REQUEST_DECIDED", client);
        dead("REQUEST_DECIDED", reviewer);
        dead("INAPP_PUSH", feedRow(client));
        dead("INAPP_PUSH", feedRow(reviewer));
        dead("INVITE", null);
        dead("INAPP_PUSH", bookingFeedRow(client, bookingOf(master)));
        dead("INAPP_PUSH", bookingFeedRow(client, bookingOf(reviewMaster)));

        assertThat(repository.givenUpMessages(NOW.minus(DAY), NOW)).isEqualTo(5);
    }

    private UUID bookingFeedRow(UUID recipient, UUID bookingId) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO in_app_notification (id, recipient_user_id, booking_id, type, dedup_key) "
                + "VALUES (?, ?, ?, 'BOOKING_CREATED', ?)", id, recipient, bookingId, "BOOKING_CREATED:" + id);
        return id;
    }

    @Test
    @DisplayName("a booking at a review owner's salon is left out")
    void should_leaveOutBooking_when_salonOwnerIsReviewAccount() {
        Instant at = NOW.minusSeconds(60);
        BookingTestFixtures.SalonFixture salon = fixtures().createSalon("review-owner@beautica.test");
        UUID service = fixtures().createSalonService(salon.salonId(), salon.masterId());
        booking(salon.masterId(), service, null, "LINK", at);
        assertThat(repository.newBookingsBySource(NOW.minus(DAY), NOW)).isEqualTo(Map.of("LINK", 1L));

        jdbcTemplate.update("UPDATE users SET is_review_account = true WHERE email = ?", salon.ownerEmail());

        assertThat(repository.newBookingsBySource(NOW.minus(DAY), NOW)).isEmpty();
    }

    private UUID bookingOf(UUID masterId) {
        return jdbcTemplate.queryForObject("SELECT id FROM bookings WHERE master_id = ?", UUID.class, masterId);
    }

    @Test
    @DisplayName("empty tables: zeros and no pauses")
    void should_returnZeros_when_tablesEmpty() {
        assertThat(repository.newUsersByRole(NOW.minus(DAY), NOW)).isEmpty();
        assertThat(repository.newBookingsBySource(NOW.minus(DAY), NOW)).isEmpty();
        assertThat(repository.newPushPhones(NOW.minus(DAY), NOW)).isZero();
        assertThat(repository.givenUpMessages(NOW.minus(DAY), NOW)).isZero();
        assertThat(repository.codeNumbers(NOW.minus(DAY), NOW))
                .isEqualTo(new DailyNumbersRepository.CodeNumbers(0, 0));
        assertThat(repository.pushActivity(NOW.minus(DAY), NOW))
                .isEqualTo(new DailyNumbersRepository.Activity(0, null, null));
    }
}
