package com.beautica.booking;

import com.fasterxml.jackson.databind.JsonNode;
import com.beautica.notification.service.NotificationOutboxDrainWorker;
import com.beautica.review.invite.service.ReviewInviteSendJob;
import com.beautica.review.invite.support.ReviewInviteTestProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.beautica.booking.GuestMessageExpectedCopy.CANCEL_LINK_SUFFIX_REGEX;
import static com.beautica.booking.GuestMessageExpectedCopy.CONFIRMATION_HEADLINE;
import static com.beautica.booking.GuestMessageExpectedCopy.providerCancellationWithDetails;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * B589 (D5) — the proof that REAL accounts are unaffected: no account is flagged anywhere, and every flow the review
 * wall touches answers and writes exactly what it did before the wall. Covers a real CLIENT against (a) an independent
 * master and (b) a salon master who is not the owner: create, client cancel, provider decline, complete, reschedule,
 * client review, provider-to-client rating, the provider client list and card; plus the walk-in phone attach, the
 * walk-in / guest confirmation SMS, the guest reminder and decline SMS, and the review invite, at the Turbosms wire.
 * Expected guest copy comes from {@link GuestMessageExpectedCopy}, never a re-typed literal.
 */
@TestPropertySource(properties = {
        "app.booking.sms.enabled=true",
        "app.frontend.base-url=https://beautica.app",
        "app.booking.review-invite.enabled=true",
        "app.booking.review-invite.min-policy-version=2026-10-20"
})
@DisplayName("B589 — real accounts: every booking flow is unchanged by the review wall (nothing flagged)")
class ReviewAccountRealFlowsUnchangedIT extends AbstractWalkInBookingSmsIT {

    private static final String CANCEL_BODY = "{\"cancellationReason\":\"CLIENT_CANCELLED\"}";
    private static final String DECLINE_BODY = "{\"cancellationReason\":\"PROVIDER_UNAVAILABLE\"}";
    private static final int PROVIDER_RATING = 4;

    /** The two provider shapes the wall reads differently: the master's own user vs the salon owner's flag. */
    enum ProviderKind { INDEPENDENT_MASTER, SALON_MASTER }

    @Autowired private PasswordEncoder fixturePasswordEncoder;
    @Autowired private NotificationOutboxDrainWorker outboxDrain;
    @Autowired private ReviewInviteSendJob inviteJob;

    private BookingTestFixtures fx;

    @BeforeEach
    void setUpFixtures() {
        fx = new BookingTestFixtures(restTemplate, jdbcTemplate, objectMapper, fixturePasswordEncoder);
    }

    private record Provider(UUID masterId, UUID serviceId, UUID salonId, String token, String clientListUrl) {
    }

    private record Client(UUID id, String token) {
    }

    // ── client <-> provider lifecycle (parameterised over both provider shapes) ───────────────

    @ParameterizedTest(name = "{0}")
    @EnumSource(ProviderKind.class)
    @DisplayName("POST /bookings: a real client books a real provider -> 201, a CONFIRMED row for exactly that client and master")
    void should_createConfirmedBooking_when_realClientBooksRealProvider(ProviderKind kind) throws Exception {
        Provider provider = provider(kind);
        Client client = client("Realklient");

        ResponseEntity<String> resp = postBooking(client, provider, 2);

        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.CREATED);
        UUID bookingId = UUID.fromString(readJson(resp.getBody()).path("data").path("id").asText());
        Map<String, Object> row = jdbcTemplate.queryForMap("SELECT * FROM bookings WHERE id = ?", bookingId);
        assertThat(row).extracting("client_id", "master_id", "master_service_id", "status")
                .containsExactly(client.id(), provider.masterId(), provider.serviceId(), "CONFIRMED");
        assertThat(jdbcTemplate.queryForList("SELECT DISTINCT event_type FROM notification_outbox WHERE aggregate_id = ?",
                String.class, bookingId))
                .as("the create still enqueues its provider notification rows")
                .containsExactlyInAnyOrder("NEW_BOOKING", "STATUS_CHANGED");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ProviderKind.class)
    @DisplayName("PATCH cancel: a real client cancels their own booking -> 204, CANCELLED")
    void should_cancelBooking_when_realClientCancelsBookingOfRealProvider(ProviderKind kind) throws Exception {
        Provider provider = provider(kind);
        Client client = client("Realklient");
        UUID bookingId = createdBooking(client, provider, 3);

        ResponseEntity<String> resp = patch("/api/v1/bookings/" + bookingId + "/cancel", client.token(), CANCEL_BODY);

        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(statusOf(bookingId)).isEqualTo("CANCELLED");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ProviderKind.class)
    @DisplayName("PATCH decline: a real provider declines a real client's booking -> 204, DECLINED, the client is notified")
    void should_declineBooking_when_realProviderDeclinesRealClientsBooking(ProviderKind kind) throws Exception {
        Provider provider = provider(kind);
        Client client = client("Realklient");
        UUID bookingId = createdBooking(client, provider, 3);
        int statusChangedBefore = statusChangedRows(bookingId);

        ResponseEntity<String> resp = patch("/api/v1/bookings/" + bookingId + "/decline", provider.token(), DECLINE_BODY);

        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(statusOf(bookingId)).isEqualTo("DECLINED");
        assertThat(statusChangedRows(bookingId) - statusChangedBefore)
                .as("the decline enqueues its own STATUS_CHANGED row for the client").isEqualTo(1);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ProviderKind.class)
    @DisplayName("PATCH reschedule: a real client moves their booking with a real provider -> 200, the new start is stored")
    void should_rescheduleBooking_when_realClientReschedulesBookingOfRealProvider(ProviderKind kind) throws Exception {
        Provider provider = provider(kind);
        Client client = client("Realklient");
        UUID bookingId = createdBooking(client, provider, 3);
        OffsetDateTime newStart = fx.kyivSlot(5);

        ResponseEntity<String> resp = patch("/api/v1/bookings/" + bookingId + "/reschedule", client.token(),
                "{\"newStartsAt\":\"" + newStart + "\",\"allowClientOverlap\":false}");

        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(startsAtOf(bookingId).toInstant()).isEqualTo(newStart.toInstant());
        assertThat(statusOf(bookingId)).isEqualTo("CONFIRMED");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ProviderKind.class)
    @DisplayName("PATCH complete: a real provider completes a past booking of a real client -> 204, COMPLETED")
    void should_completeBooking_when_realProviderCompletesRealClientsBooking(ProviderKind kind) throws Exception {
        Provider provider = provider(kind);
        Client client = client("Realklient");
        UUID bookingId = seedBooking(client.id(), provider, "CONFIRMED", -2);

        ResponseEntity<String> resp = patch("/api/v1/bookings/" + bookingId + "/complete", provider.token(), "{}");

        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(statusOf(bookingId)).isEqualTo("COMPLETED");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ProviderKind.class)
    @DisplayName("POST /reviews: a real client reviews a completed booking of a real provider -> 201, the review row is stored")
    void should_storeReview_when_realClientReviewsCompletedBookingOfRealProvider(ProviderKind kind) throws Exception {
        Provider provider = provider(kind);
        Client client = client("Realklient");
        UUID bookingId = seedBooking(client.id(), provider, "COMPLETED", -3);

        ResponseEntity<String> resp = post("/api/v1/reviews", client.token(),
                "{\"bookingId\":\"" + bookingId + "\",\"rating\":5,\"comment\":\"Чудово\"}");

        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> review = jdbcTemplate.queryForMap(
                "SELECT client_id, rating, comment FROM reviews WHERE booking_id = ?", bookingId);
        assertThat(review).extracting("client_id", "rating", "comment").containsExactly(client.id(), 5, "Чудово");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ProviderKind.class)
    @DisplayName("POST /client-reviews: a real provider rates a real client after a completed booking -> 201, the rating row is stored")
    void should_storeClientRating_when_realProviderRatesRealClient(ProviderKind kind) throws Exception {
        Provider provider = provider(kind);
        Client client = client("Realklient");
        UUID bookingId = seedBooking(client.id(), provider, "COMPLETED", -3);

        ResponseEntity<String> resp = post("/api/v1/client-reviews", provider.token(),
                "{\"bookingId\":\"" + bookingId + "\",\"rating\":" + PROVIDER_RATING + ",\"comment\":\"Пунктуальна\"}");

        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT subject_client_id, author_master_id, rating, comment FROM client_reviews WHERE booking_id = ?",
                bookingId);
        assertThat(row).extracting("subject_client_id", "author_master_id", "rating", "comment")
                .containsExactly(client.id(), provider.masterId(), PROVIDER_RATING, "Пунктуальна");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ProviderKind.class)
    @DisplayName("provider client list + card: a real client appears, with the provider's rating of them")
    void should_listAndShowRatedClient_when_providerAndClientAreReal(ProviderKind kind) throws Exception {
        Provider provider = provider(kind);
        Client client = client("Realklient");
        UUID bookingId = seedBooking(client.id(), provider, "COMPLETED", -3);
        assertThat(post("/api/v1/client-reviews", provider.token(),
                "{\"bookingId\":\"" + bookingId + "\",\"rating\":" + PROVIDER_RATING + ",\"comment\":\"Ок\"}")
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);

        JsonNode list = json(get(provider.clientListUrl(), provider.token())).path("data").path("data");
        JsonNode card = json(get(cardUrl(provider, client), provider.token())).path("data");
        JsonNode comments = json(get(cardUrl(provider, client) + "/comments", provider.token())).path("data").path("data");

        assertThat(userIds(list)).containsExactly(client.id());
        assertThat(card.path("userId").asText()).isEqualTo(client.id().toString());
        assertThat(card.path("ratingCount").asInt()).isEqualTo(1);
        assertThat(card.path("ratingAvg").asDouble()).isEqualTo((double) PROVIDER_RATING);
        assertThat(comments).hasSize(1);
        assertThat(comments.get(0).path("comment").asText()).isEqualTo("Ок");
    }

    // ── walk-in: phone attach + confirmation SMS ──────────────────────────────────────────────

    @Test
    @DisplayName("walk-in with a real client's verified phone -> attached to that client, no guest SMS")
    void should_attachWalkInToRealClientAndSendNoSms_when_phoneBelongsToARealAccount() {
        UUID clientId = realClientWithVerifiedPhone();

        ResponseEntity<String> resp = createWalkIn(tomorrowAtNoon());

        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> booking = onlyBooking();
        assertThat(booking.get("client_id")).isEqualTo(clientId);
        assertThat(booking.get("master_id")).isEqualTo(salon.masterId());
        assertThat(booking.get("booking_source")).isEqualTo("STAFF");
        TURBOSMS.verify(0, postRequestedFor(urlEqualTo(TURBOSMS_PATH)));
        JsonNode mine = json(get("/api/v1/bookings/me", tokenFor(emailOfUser(clientId)))).path("data").path("data");
        assertThat(mine).as("the attached client sees the walk-in in GET /bookings/me").hasSize(1);
        assertThat(mine.get(0).path("status").asText()).isEqualTo("CONFIRMED");
    }

    @Test
    @DisplayName("walk-in with a phone no account owns -> stays a guest and ONE confirmation SMS reaches that phone")
    void should_sendConfirmationSmsToGuest_when_noAccountOwnsTheWalkInPhone() throws Exception {
        OffsetDateTime startsAt = tomorrowAtNoon();

        ResponseEntity<String> resp = createWalkIn(startsAt);

        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> booking = onlyBooking();
        assertThat(booking.get("client_id")).isNull();
        assertThat(booking.get("guest_phone")).isEqualTo(E164_PHONE);
        assertThat(sentTurbosmsPayload().path("recipients").get(0).asText()).isEqualTo(E164_PHONE);
        assertThat(sentText())
                .startsWith(CONFIRMATION_HEADLINE)
                .containsPattern(CANCEL_LINK_SUFFIX_REGEX);
    }

    // ── guest reminder + provider decline SMS ─────────────────────────────────────────────────

    @Test
    @DisplayName("24h reminder of a real salon's guest booking -> ONE reminder SMS to the guest phone")
    void should_sendGuestReminder_when_realSalonGuestBookingDueTomorrow() throws Exception {
        UUID bookingId = createGuestBookingAndSettle(tomorrowAtNoon());

        runReminderSweep(bookingId);

        assertThat(sentText()).matches("(?s)Beautica: завтра у Вас запис о \\d{2}:\\d{2}\n.*")
                // The fixture's 38-char salon name does not fit two SMS parts next to the link: the master stays.
                .contains("\n" + MASTER_NAME + "\n")
                .doesNotContain(fixtureSalonName(salon.salonId()));
        assertThat(sentTurbosmsPayload().path("recipients").get(0).asText()).isEqualTo(LINK_PHONE);
        assertThat(onlyBooking().get("reminder_sent")).isEqualTo(true);
    }

    @Test
    @DisplayName("provider declines a real salon's guest booking -> ONE cancellation SMS carrying the guest's own page link")
    void should_sendCancellationSms_when_realProviderDeclinesGuestBooking() throws Exception {
        OffsetDateTime startsAt = tomorrowAtNoon();
        SettledGuest guest = createGuestBookingSettled(startsAt);

        ResponseEntity<String> resp = patch("/api/v1/bookings/" + guest.id() + "/decline",
                tokenFor(salon.ownerEmail()), DECLINE_BODY);
        outboxDrain.drain();

        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(sentText()).isEqualTo(providerCancellationWithDetails(startsAt, guest.cancelUrl()));
        assertThat(sentTurbosmsPayload().path("recipients").get(0).asText()).isEqualTo(LINK_PHONE);
    }

    // ── review invite ─────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("walk-in visit completed by a real provider -> a SCHEDULED invite row, one tick sends ONE review-link SMS, row SENT")
    void should_createAndSendReviewInvite_when_realProviderCompletesWalkInVisit() throws Exception {
        UUID appointmentId = postWalkIn(salon.masterId(), List.of(salon.masterServiceId()),
                tokenFor(salon.ownerEmail()), tomorrowAtNoon()).appointmentId();
        UUID item = jdbcTemplate.queryForObject(
                "SELECT id FROM bookings WHERE appointment_id = ?", UUID.class, appointmentId);
        jdbcTemplate.update("UPDATE bookings SET starts_at = NOW() - interval '3 hours', "
                + "ends_at = NOW() - interval '2 hours' WHERE id = ?", item);
        outboxDrain.drain();
        resetTurbosms();

        ResponseEntity<String> resp = patch("/api/v1/appointments/" + appointmentId + "/services/" + item + "/complete",
                tokenFor(salon.ownerEmail()), "{}");
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("SELECT * FROM review_invites");
        Instant sendAfter = ((Timestamp) rows.get(0).get("send_after")).toInstant();
        inviteJob.tick(sendAfter);

        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("status")).isEqualTo("SCHEDULED");
        assertThat(rows.get(0).get("appointment_id")).isEqualTo(appointmentId);
        assertThat(sentTurbosmsPayload().path("recipients").get(0).asText()).isEqualTo(E164_PHONE);
        assertThat(sentText()).startsWith(ReviewInviteTestProperties.PROD_SMS_PREFIX);
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM review_invites WHERE id = ?", String.class,
                rows.get(0).get("id"))).isEqualTo("SENT");
    }

    // ── a flagged pair elsewhere hides nothing between real accounts ──────────────────────────

    @Test
    @DisplayName("a flagged client/provider pair exists elsewhere: real<->real still books and lists, the wall only bites across sides")
    void should_keepRealPairWorking_when_aFlaggedPairExistsElsewhere() throws Exception {
        Provider reviewProvider = provider(ProviderKind.INDEPENDENT_MASTER);
        fx.flagMasterUser(reviewProvider.masterId());
        Client flaggedClient = client("Flagklient");
        fx.flagReviewAccount(flaggedClient.id());
        Provider realProvider = provider(ProviderKind.INDEPENDENT_MASTER);
        Client realClient = client("Realklient");

        ResponseEntity<String> flaggedPair = postBooking(flaggedClient, reviewProvider, 2);
        ResponseEntity<String> realPair = postBooking(realClient, realProvider, 2);
        ResponseEntity<String> crossing = postBooking(realClient, reviewProvider, 3);
        completeAllBookings();

        assertThat(flaggedPair.getStatusCode()).as(flaggedPair.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(realPair.getStatusCode()).as(realPair.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(crossing.getStatusCode()).as("the wall still bites across the sides").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(userIds(json(get(realProvider.clientListUrl(), realProvider.token())).path("data").path("data")))
                .containsExactly(realClient.id());
        assertThat(userIds(json(get(reviewProvider.clientListUrl(), reviewProvider.token())).path("data").path("data")))
                .containsExactly(flaggedClient.id());
    }

    // ── statement count ───────────────────────────────────────────────────────────────────────

    /**
     * B589 statement pin for a real client booking an INDEPENDENT master via {@code POST /bookings}. Pre-B589 baseline
     * (19, measured 2026-12-03 on a clean HEAD worktree without the wall, same fixture and request) equals the
     * with-wall count: the wall adds zero statements to this path, so any added per-request probe turns this red. The salon-master twin (21) is pinned in
     * {@link ReviewAccountBookingWallIT}.
     */
    private static final long INDEPENDENT_MASTER_CREATE_STATEMENTS = 20L; // B611: 19 -> 20, the calendar-notes read (one fixed SELECT)

    @Test
    @DisplayName("independent-master POST /bookings keeps the pre-wall statement count for real accounts")
    void should_keepPreWallStatementCount_when_realClientBooksIndependentMaster() throws Exception {
        Provider provider = provider(ProviderKind.INDEPENDENT_MASTER);
        Client client = client("Realklient");
        org.hibernate.stat.Statistics statistics = emfStatistics();
        statistics.clear();

        ResponseEntity<String> resp = postBooking(client, provider, 2);

        long statements = statistics.getPrepareStatementCount();
        statistics.setStatisticsEnabled(false);
        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(statements).as("statements for an independent-master POST /bookings")
                .isEqualTo(INDEPENDENT_MASTER_CREATE_STATEMENTS);
    }

    // ── fixtures ──────────────────────────────────────────────────────────────────────────────

    @Autowired private jakarta.persistence.EntityManagerFactory emf;

    private org.hibernate.stat.Statistics emfStatistics() {
        org.hibernate.stat.Statistics statistics = emf.unwrap(org.hibernate.SessionFactory.class).getStatistics();
        statistics.setStatisticsEnabled(true);
        return statistics;
    }

    private Provider provider(ProviderKind kind) {
        if (kind == ProviderKind.SALON_MASTER) {
            BookingTestFixtures.SalonFixture s = fx.createSalon(fx.reviewTestEmail("owner"));
            UUID serviceId = fx.createSalonService(s.salonId(), s.masterId());
            fx.addWorkingHoursForEveryDay(s.masterId());
            return new Provider(s.masterId(), serviceId, s.salonId(), tokenOfFixture(s.ownerEmail()),
                    "/api/v1/salons/" + s.salonId() + "/clients");
        }
        String masterEmail = fx.reviewTestEmail("master");
        UUID masterId = fx.createIndependentMaster(masterEmail);
        UUID serviceId = fx.createIndependentMasterService(masterId);
        fx.addWorkingHoursForEveryDay(masterId);
        return new Provider(masterId, serviceId, null, tokenOfFixture(masterEmail), "/api/v1/masters/me/clients");
    }

    private String tokenOfFixture(String email) {
        try {
            return fx.tokenFor(email);
        } catch (Exception e) {
            throw new IllegalStateException("login failed for " + email, e);
        }
    }

    private Client client(String firstName) {
        UUID id = fx.createUser(fx.reviewTestEmail("client"), "CLIENT", null);
        jdbcTemplate.update("UPDATE users SET first_name = ?, last_name = 'Test' WHERE id = ?", firstName, id);
        String email = jdbcTemplate.queryForObject("SELECT email FROM users WHERE id = ?", String.class, id);
        return new Client(id, tokenOfFixture(email));
    }

    private ResponseEntity<String> postBooking(Client client, Provider provider, int daysAhead) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of("masterId", provider.masterId().toString(),
                "masterServiceId", provider.serviceId().toString(), "startsAt", fx.kyivSlot(daysAhead).toString()));
        return post("/api/v1/bookings", client.token(), body);
    }

    private UUID createdBooking(Client client, Provider provider, int daysAhead) throws Exception {
        ResponseEntity<String> resp = postBooking(client, provider, daysAhead);
        assertThat(resp.getStatusCode()).as("setup booking: %s", resp.getBody()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString(readJson(resp.getBody()).path("data").path("id").asText());
    }

    private UUID seedBooking(UUID clientId, Provider provider, String status, int daysFromNow) {
        return fx.seedBooking(clientId, provider.masterId(), provider.serviceId(), provider.salonId(), status, daysFromNow);
    }

    private void completeAllBookings() {
        jdbcTemplate.update("UPDATE bookings SET status = 'COMPLETED', starts_at = NOW() - interval '3 days', "
                + "ends_at = NOW() - interval '3 days' + interval '1 hour'");
    }

    private String emailOfUser(UUID userId) {
        return jdbcTemplate.queryForObject("SELECT email FROM users WHERE id = ?", String.class, userId);
    }

    private String statusOf(UUID bookingId) {
        return jdbcTemplate.queryForObject("SELECT status FROM bookings WHERE id = ?", String.class, bookingId);
    }

    private OffsetDateTime startsAtOf(UUID bookingId) {
        return jdbcTemplate.queryForObject("SELECT starts_at FROM bookings WHERE id = ?", OffsetDateTime.class, bookingId);
    }

    private int statusChangedRows(UUID bookingId) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM notification_outbox WHERE event_type = 'STATUS_CHANGED' AND aggregate_id = ?",
                Integer.class, bookingId);
    }

    private String cardUrl(Provider provider, Client client) {
        return provider.clientListUrl() + "/users/" + client.id();
    }

    private List<UUID> userIds(JsonNode items) {
        List<UUID> ids = new ArrayList<>();
        items.forEach(item -> ids.add(UUID.fromString(item.path("userId").asText())));
        return ids;
    }

    private ResponseEntity<String> get(String url, String token) {
        return restTemplate.exchange(url, HttpMethod.GET, new HttpEntity<>(bearerHeaders(token)), String.class);
    }

    private ResponseEntity<String> post(String url, String token, String body) {
        return restTemplate.exchange(url, HttpMethod.POST, new HttpEntity<>(body, bearerHeaders(token)), String.class);
    }

    private ResponseEntity<String> patch(String url, String token, String body) {
        return restTemplate.exchange(url, HttpMethod.PATCH, new HttpEntity<>(body, bearerHeaders(token)), String.class);
    }

    private JsonNode json(ResponseEntity<String> resp) {
        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.OK);
        return readJson(resp.getBody());
    }
}
