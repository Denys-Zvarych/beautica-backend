package com.beautica.booking;

import com.beautica.AbstractIntegrationTest;
import com.beautica.common.TimeZones;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B589 (BOOK-90, AUTH-90) — the review wall on every booking write path. {@code users.is_review_account} is set by raw
 * SQL here, exactly as the operator does it (the JPA mapping is read-only). A crossing answers the SAME 404 as an unknown
 * master (body equal bar the timestamp) and writes nothing.
 */
@DisplayName("B589 — review account booking wall (create, reschedule, staff walk-in)")
class ReviewAccountBookingWallIT extends AbstractIntegrationTest {

    @Autowired private TestRestTemplate restTemplate;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private jakarta.persistence.EntityManagerFactory emf;
    @Autowired private com.beautica.review.invite.repository.ReviewInviteRepository reviewInviteRepository;

    private BookingTestFixtures fx;

    @BeforeEach
    void setUp() {
        fx = new BookingTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder);
    }

    // ── create ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("flagged client -> real master: POST /bookings and POST /appointments answer the unknown-master 404, nothing written")
    void should_answerUnknownMaster404_when_flaggedClientBooksRealMaster() throws Exception {
        Provider master = independentMaster(false);
        UUID clientId = fx.createUser(email("client"), "CLIENT", null);
        flag(clientId);
        String token = fx.tokenFor(emailOf(clientId));

        ResponseEntity<String> booking = postBooking(token, master);
        ResponseEntity<String> visit = postAppointment(token, master);
        ResponseEntity<String> unknownBooking = postBooking(token, new Provider(UUID.randomUUID(), UUID.randomUUID(), null));
        ResponseEntity<String> unknownVisit = postAppointment(token, new Provider(UUID.randomUUID(), UUID.randomUUID(), null));

        assertThat(booking.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(visit.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(body(booking)).isEqualTo(body(unknownBooking));
        assertThat(body(visit)).isEqualTo(body(unknownVisit));
        assertNothingWritten();
    }

    @Test
    @DisplayName("flagged client -> real master with a start inside the lead-time floor: 404, never the 400 that would reveal the master")
    void should_answer404Not400_when_flaggedClientSendsTooEarlyStartToRealMaster() throws Exception {
        Provider master = independentMaster(false);
        UUID clientId = fx.createUser(email("client"), "CLIENT", null);
        flag(clientId);
        String token = fx.tokenFor(emailOf(clientId));
        String body = objectMapper.writeValueAsString(Map.of("masterId", master.masterId().toString(),
                "masterServiceId", master.serviceId().toString(),
                "startsAt", OffsetDateTime.now().plusMinutes(5).toString()));

        ResponseEntity<String> resp = restTemplate.exchange("/api/v1/bookings", HttpMethod.POST,
                new HttpEntity<>(body, fx.bearerHeaders(token)), String.class);

        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertNothingWritten();
    }

    @Test
    @DisplayName("real client -> review master (independent): both create paths answer the unknown-master 404, nothing written")
    void should_answerUnknownMaster404_when_realClientBooksReviewMaster() throws Exception {
        Provider master = independentMaster(true);
        UUID clientId = fx.createUser(email("client"), "CLIENT", null);
        String token = fx.tokenFor(emailOf(clientId));

        ResponseEntity<String> booking = postBooking(token, master);
        ResponseEntity<String> visit = postAppointment(token, master);
        ResponseEntity<String> unknown = postBooking(token, new Provider(UUID.randomUUID(), UUID.randomUUID(), null));

        assertThat(booking.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(visit.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(body(booking)).isEqualTo(body(unknown));
        assertNothingWritten();
    }

    @Test
    @DisplayName("real client -> master of a review SALON (owner flagged): the unknown-master 404 (D3 inheritance)")
    void should_answerUnknownMaster404_when_realClientBooksMasterOfReviewSalon() throws Exception {
        BookingTestFixtures.SalonFixture salon = fx.createSalon(email("owner"));
        UUID serviceId = fx.createSalonService(salon.salonId(), salon.masterId());
        flag(userIdOfEmail(salon.ownerEmail()));
        UUID clientId = fx.createUser(email("client"), "CLIENT", null);
        String token = fx.tokenFor(emailOf(clientId));

        ResponseEntity<String> booking = postBooking(token, new Provider(salon.masterId(), serviceId, null));

        assertThat(booking.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertNothingWritten();
    }

    @Test
    @DisplayName("flagged client -> review master: both create paths succeed (201)")
    void should_create201_when_flaggedClientBooksReviewMaster() throws Exception {
        Provider master = independentMaster(true);
        UUID clientId = fx.createUser(email("client"), "CLIENT", null);
        flag(clientId);
        String token = fx.tokenFor(emailOf(clientId));

        ResponseEntity<String> booking = postBooking(token, master);
        ResponseEntity<String> visit = postAppointment(token, master, 4);

        assertThat(booking.getStatusCode()).as(booking.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(visit.getStatusCode()).as(visit.getBody()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    @DisplayName("neither side flagged: create is unchanged (201)")
    void should_create201_when_neitherSideIsFlagged() throws Exception {
        Provider master = independentMaster(false);
        UUID clientId = fx.createUser(email("client"), "CLIENT", null);
        String token = fx.tokenFor(emailOf(clientId));

        assertThat(postBooking(token, master).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    // ── reschedule (legacy rows across the wall) ──────────────────────────────

    @Test
    @DisplayName("legacy mixed booking: reschedule by the client AND by the provider answers 404, the row is unchanged")
    void should_answer404AndKeepRow_when_rescheduleCrossesTheWall() throws Exception {
        Provider master = independentMaster(false);
        UUID clientId = fx.createUser(email("client"), "CLIENT", null);
        flag(clientId);
        UUID bookingId = seedBooking(clientId, master);
        OffsetDateTime before = startsAtOf(bookingId);

        ResponseEntity<String> byClient = patch("/api/v1/bookings/" + bookingId + "/reschedule",
                fx.tokenFor(emailOf(clientId)), reschedBody());
        ResponseEntity<String> byProvider = patch("/api/v1/bookings/" + bookingId + "/reschedule",
                fx.tokenFor(master.email()), reschedBody());

        assertThat(byClient.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(byProvider.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(startsAtOf(bookingId)).isEqualTo(before);
    }

    @Test
    @DisplayName("legacy mixed visit: per-service reschedule by the client AND by the provider answers 404, the row is unchanged")
    void should_answer404AndKeepRow_when_itemRescheduleCrossesTheWall() throws Exception {
        BookingTestFixtures.VisitFixture visit = fx.createConfirmedVisit("b589-item", 1);
        flag(visit.clientId());
        UUID itemId = jdbcTemplate.queryForObject(
                "SELECT id FROM bookings WHERE appointment_id = ? LIMIT 1", UUID.class, visit.id());
        OffsetDateTime before = startsAtOf(itemId);
        String url = "/api/v1/appointments/" + visit.id() + "/services/" + itemId + "/reschedule";

        ResponseEntity<String> byClient = patch(url, visit.clientToken(), reschedBody());
        ResponseEntity<String> byProvider = patch(url, visit.masterToken(), reschedBody());

        assertThat(byClient.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(byProvider.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(startsAtOf(itemId)).isEqualTo(before);
    }

    // ── staff walk-in ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("real salon owner -> a master of the salon whose user is flagged: walk-in answers the unknown-master 404, nothing written")
    void should_answerUnknownMaster404_when_realActorWalksInOnReviewMaster() throws Exception {
        BookingTestFixtures.SalonFixture salon = fx.createSalon(email("owner"));
        UUID serviceId = fx.createSalonService(salon.salonId(), salon.masterId());
        flag(userIdOfEmail(salon.masterEmail()));
        String ownerToken = fx.tokenFor(salon.ownerEmail());
        String body = """
                {"masterServiceIds":["%s"],"startsAt":"%s","guest":{"name":"Оксана","surname":"Гончар","phone":"050 123 45 67"}}
                """.formatted(serviceId, ZonedDateTime.now(TimeZones.KYIV).plusDays(2).withHour(10).withMinute(0)
                .withSecond(0).withNano(0).toOffsetDateTime());

        ResponseEntity<String> resp = restTemplate.exchange("/api/v1/masters/" + salon.masterId() + "/bookings",
                HttpMethod.POST, new HttpEntity<>(body, fx.bearerHeaders(ownerToken)), String.class);

        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertNothingWritten();
    }

    @Test
    @DisplayName("legacy mixed booking: provider decline / client cancel / provider complete / client review all answer 404, rows unchanged")
    void should_answer404AndKeepRow_when_legacyTransitionsCrossTheWall() throws Exception {
        Provider master = independentMaster(false);
        UUID clientId = fx.createUser(email("client"), "CLIENT", null);
        flag(clientId);
        String clientToken = fx.tokenFor(emailOf(clientId));
        String masterToken = fx.tokenFor(master.email());
        UUID toDecline = seedBookingWithStatus(clientId, master, "CONFIRMED", 3);
        UUID toCancel = seedBookingWithStatus(clientId, master, "CONFIRMED", 4);
        UUID toComplete = seedBookingWithStatus(clientId, master, "CONFIRMED", -2);
        UUID toReview = seedBookingWithStatus(clientId, master, "COMPLETED", -3);

        ResponseEntity<String> decline = patch("/api/v1/bookings/" + toDecline + "/decline", masterToken,
                "{\"cancellationReason\":\"PROVIDER_UNAVAILABLE\"}");
        ResponseEntity<String> cancel = patch("/api/v1/bookings/" + toCancel + "/cancel", clientToken,
                "{\"cancellationReason\":\"CLIENT_CANCELLED\"}");
        ResponseEntity<String> complete = patch("/api/v1/bookings/" + toComplete + "/complete", masterToken, "{}");
        ResponseEntity<String> review = restTemplate.exchange("/api/v1/reviews", HttpMethod.POST,
                new HttpEntity<>("{\"bookingId\":\"" + toReview + "\",\"rating\":5,\"comment\":\"ok\"}",
                        fx.bearerHeaders(clientToken)), String.class);

        assertThat(decline.getStatusCode()).as(decline.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(cancel.getStatusCode()).as(cancel.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(complete.getStatusCode()).as(complete.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(review.getStatusCode()).as(review.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(statusOf(toDecline)).isEqualTo("CONFIRMED");
        assertThat(statusOf(toCancel)).isEqualTo("CONFIRMED");
        assertThat(statusOf(toComplete)).isEqualTo("CONFIRMED");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM reviews", Integer.class)).isZero();
    }

    @Test
    @DisplayName("same-side legacy booking still transitions: a real client's booking with a real master declines (control)")
    void should_decline_when_bothSidesAreReal() throws Exception {
        Provider master = independentMaster(false);
        UUID clientId = fx.createUser(email("client"), "CLIENT", null);
        UUID bookingId = seedBooking(clientId, master);

        ResponseEntity<String> decline = patch("/api/v1/bookings/" + bookingId + "/decline",
                fx.tokenFor(master.email()), "{\"cancellationReason\":\"PROVIDER_UNAVAILABLE\"}");

        assertThat(decline.getStatusCode()).as(decline.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(statusOf(bookingId)).isEqualTo("DECLINED");
    }

    @Test
    @DisplayName("review-invite visit view: reviewProvider is true for a flagged master's booking, false for a real one")
    void should_flagReviewProvider_when_inviteViewReadsAFlaggedMastersBooking() {
        Provider review = independentMaster(true);
        Provider real = independentMaster(false);
        UUID clientId = fx.createUser(email("client"), "CLIENT", null);
        UUID reviewBooking = seedBooking(clientId, review);
        UUID realBooking = seedBooking(clientId, real);

        var views = reviewInviteRepository.findBookingViews(java.util.List.of(reviewBooking, realBooking));

        assertThat(views).hasSize(2);
        assertThat(views).filteredOn(v -> reviewBooking.equals(v.getBookingId()))
                .singleElement().satisfies(v -> assertThat(v.getReviewProvider()).isTrue());
        assertThat(views).filteredOn(v -> realBooking.equals(v.getBookingId()))
                .singleElement().satisfies(v -> assertThat(v.getReviewProvider()).isFalse());
    }

    private String statusOf(UUID bookingId) {
        return jdbcTemplate.queryForObject("SELECT status FROM bookings WHERE id = ?", String.class, bookingId);
    }

    private UUID seedBookingWithStatus(UUID clientId, Provider master, String status, int daysFromNow) {
        return fx.seedBooking(clientId, master.masterId(), master.serviceId(), null, status, daysFromNow);
    }

    /**
     * B589 statement pin (perf): a salon-master {@code POST /bookings} with the review wall in place. The wall's lazy
     * {@code salon.getOwner()} read is NOT an extra statement here (measured: the same 21 with and without a fetch join,
     * the owner row is loaded once in the transaction either way), so the shared master lookup stays unchanged.
     * Pre-wall baseline: also 21 - the wall only moves the client load ahead of planning, it adds no statement to
     * {@code POST /bookings}. Any added per-request probe turns this red.
     */
    private static final long SALON_MASTER_CREATE_STATEMENTS = 22L; // B611: 21 -> 22, the calendar-notes read (one fixed SELECT)

    @Test
    @DisplayName("salon-master POST /bookings keeps its statement count with the review wall")
    void should_notLazyLoadSalonOwner_when_salonMasterBookingIsCreated() throws Exception {
        BookingTestFixtures.SalonFixture salon = fx.createSalon(email("owner"));
        UUID serviceId = fx.createSalonService(salon.salonId(), salon.masterId());
        fx.addWorkingHoursForEveryDay(salon.masterId());
        UUID clientId = fx.createUser(email("client"), "CLIENT", null);
        String token = fx.tokenFor(emailOf(clientId));
        org.hibernate.stat.Statistics statistics = emf.unwrap(org.hibernate.SessionFactory.class).getStatistics();
        statistics.setStatisticsEnabled(true);
        statistics.clear();

        ResponseEntity<String> resp = postBooking(token, new Provider(salon.masterId(), serviceId, salon.masterEmail()));

        long statements = statistics.getPrepareStatementCount();
        statistics.setStatisticsEnabled(false);
        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(statements).as("statements for a salon-master POST /bookings").isEqualTo(SALON_MASTER_CREATE_STATEMENTS);
    }

    private record Provider(UUID masterId, UUID serviceId, String email) {
    }

    private String email(String tag) {
        return fx.reviewTestEmail(tag);
    }

    private String emailOf(UUID userId) {
        return jdbcTemplate.queryForObject("SELECT email FROM users WHERE id = ?", String.class, userId);
    }

    private UUID userIdOfEmail(String email) {
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", UUID.class, email);
    }

    private void flag(UUID userId) {
        fx.flagReviewAccount(userId);
    }

    private Provider independentMaster(boolean review) {
        String email = email("master");
        UUID masterId = fx.createIndependentMaster(email);
        UUID serviceId = fx.createIndependentMasterService(masterId);
        fx.addWorkingHoursForEveryDay(masterId);
        if (review) {
            flag(userIdOfEmail(email));
        }
        return new Provider(masterId, serviceId, email);
    }

    private OffsetDateTime slot(int daysAhead) {
        return fx.kyivSlot(daysAhead);
    }

    private UUID seedBooking(UUID clientId, Provider master) {
        return seedBookingWithStatus(clientId, master, "CONFIRMED", 3);
    }

    private OffsetDateTime startsAtOf(UUID bookingId) {
        return jdbcTemplate.queryForObject("SELECT starts_at FROM bookings WHERE id = ?", OffsetDateTime.class, bookingId);
    }

    private ResponseEntity<String> postBooking(String token, Provider master) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of("masterId", master.masterId().toString(),
                "masterServiceId", master.serviceId().toString(), "startsAt", slot(2).toString()));
        return restTemplate.exchange("/api/v1/bookings", HttpMethod.POST,
                new HttpEntity<>(body, fx.bearerHeaders(token)), String.class);
    }

    private ResponseEntity<String> postAppointment(String token, Provider master) throws Exception {
        return postAppointment(token, master, 3);
    }

    private ResponseEntity<String> postAppointment(String token, Provider master, int daysAhead) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of("masterId", master.masterId().toString(),
                "masterServiceIds", List.of(master.serviceId().toString()), "startsAt", slot(daysAhead).toString()));
        return restTemplate.exchange("/api/v1/appointments", HttpMethod.POST,
                new HttpEntity<>(body, fx.bearerHeaders(token)), String.class);
    }

    private String reschedBody() {
        return "{\"newStartsAt\":\"" + slot(5) + "\",\"allowClientOverlap\":false}";
    }

    private ResponseEntity<String> patch(String url, String token, String body) {
        return restTemplate.exchange(url, HttpMethod.PATCH, new HttpEntity<>(body, fx.bearerHeaders(token)), String.class);
    }

    /** The response body minus its volatile timestamp / requestId, so two 404s compare byte for byte otherwise. */
    private String body(ResponseEntity<String> resp) throws Exception {
        JsonNode node = objectMapper.readTree(resp.getBody());
        stripTimestamps(node);
        return objectMapper.writeValueAsString(node);
    }

    private void stripTimestamps(JsonNode node) {
        if (node instanceof ObjectNode obj) {
            obj.remove("timestamp");
            obj.remove("requestId");
            obj.elements().forEachRemaining(this::stripTimestamps);
        }
    }

    private void assertNothingWritten() {
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM bookings", Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM appointments", Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM notification_outbox", Integer.class)).isZero();
    }
}
