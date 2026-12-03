package com.beautica.client;

import com.beautica.AbstractIntegrationTest;
import com.beautica.booking.BookingTestFixtures;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B589 (CLI-104) — a provider's client list, search and card never include a registered client on the other side of the
 * review wall (legacy mixed rows are seeded by SQL; the wall now refuses to create new ones). The card answers 404.
 */
@DisplayName("B589 — review wall on the provider client list and card")
class ReviewAccountClientListIT extends AbstractIntegrationTest {

    @Autowired private TestRestTemplate restTemplate;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private PasswordEncoder passwordEncoder;

    private BookingTestFixtures fx;

    @BeforeEach
    void setUp() {
        fx = new BookingTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder);
    }

    @Test
    @DisplayName("real master: a seeded legacy booking of a flagged client is omitted from list, search and card (404); a real client stays")
    void should_omitFlaggedClient_when_providerIsReal() throws Exception {
        String masterEmail = email("master");
        UUID masterId = fx.createIndependentMaster(masterEmail);
        UUID serviceId = fx.createIndependentMasterService(masterId);
        UUID realClient = namedClient("Realklient");
        UUID flaggedClient = namedClient("Flagklient");
        flag(flaggedClient);
        seedBooking(realClient, masterId, serviceId, null);
        seedBooking(flaggedClient, masterId, serviceId, null);
        String token = fx.tokenFor(masterEmail);

        assertThat(listUserIds("/api/v1/masters/me/clients", token)).containsExactly(realClient);
        assertThat(listUserIds("/api/v1/masters/me/clients?q=Flagklient", token)).isEmpty();
        assertThat(get("/api/v1/masters/me/clients/users/" + flaggedClient, token).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(get("/api/v1/masters/me/clients/users/" + realClient, token).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("review master: a real client's legacy booking is omitted from list, search and card (404); a flagged client stays")
    void should_omitRealClient_when_providerIsAReviewAccount() throws Exception {
        String masterEmail = email("master");
        UUID masterId = fx.createIndependentMaster(masterEmail);
        UUID serviceId = fx.createIndependentMasterService(masterId);
        flag(userIdOfEmail(masterEmail));
        UUID realClient = namedClient("Realklient");
        UUID flaggedClient = namedClient("Flagklient");
        flag(flaggedClient);
        seedBooking(realClient, masterId, serviceId, null);
        seedBooking(flaggedClient, masterId, serviceId, null);
        String token = fx.tokenFor(masterEmail);

        assertThat(listUserIds("/api/v1/masters/me/clients", token)).containsExactly(flaggedClient);
        assertThat(listUserIds("/api/v1/masters/me/clients?q=Realklient", token)).isEmpty();
        assertThat(get("/api/v1/masters/me/clients/users/" + realClient, token).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    @DisplayName("review salon (owner flagged): the salon client list omits a real client")
    void should_omitRealClient_when_salonOwnerIsAReviewAccount() throws Exception {
        BookingTestFixtures.SalonFixture salon = fx.createSalon(email("owner"));
        UUID serviceId = fx.createSalonService(salon.salonId(), salon.masterId());
        flag(userIdOfEmail(salon.ownerEmail()));
        UUID realClient = namedClient("Realklient");
        UUID flaggedClient = namedClient("Flagklient");
        flag(flaggedClient);
        seedBooking(realClient, salon.masterId(), serviceId, salon.salonId());
        seedBooking(flaggedClient, salon.masterId(), serviceId, salon.salonId());
        String token = fx.tokenFor(salon.ownerEmail());

        assertThat(listUserIds("/api/v1/salons/" + salon.salonId() + "/clients", token)).containsExactly(flaggedClient);
    }


    @Test
    @DisplayName("guest phone shared by a real and a review provider: each card and comments page shows only its own side's ratings")
    void should_poolGuestRatingsPerSide_when_phoneIsSharedAcrossTheWall() throws Exception {
        String realEmail = email("real");
        UUID realMaster = fx.createIndependentMaster(realEmail);
        UUID realService = fx.createIndependentMasterService(realMaster);
        String flaggedEmail = email("flagged");
        UUID flaggedMaster = fx.createIndependentMaster(flaggedEmail);
        UUID flaggedService = fx.createIndependentMasterService(flaggedMaster);
        flag(userIdOfEmail(flaggedEmail));
        String phone = "+380509990011";
        UUID realBooking = seedGuestBooking(realMaster, realService, phone);
        UUID flaggedBooking = seedGuestBooking(flaggedMaster, flaggedService, phone);
        seedGuestReview(realBooking, realMaster, phone, 1, "real-side comment");
        seedGuestReview(flaggedBooking, flaggedMaster, phone, 5, "review-side comment");
        String realToken = fx.tokenFor(realEmail);
        String flaggedToken = fx.tokenFor(flaggedEmail);

        JsonNode realCard = json(get("/api/v1/masters/me/clients/guests/" + realBooking, realToken)).path("data");
        JsonNode flaggedCard = json(get("/api/v1/masters/me/clients/guests/" + flaggedBooking, flaggedToken)).path("data");
        JsonNode realComments = json(get("/api/v1/masters/me/clients/guests/" + realBooking + "/comments", realToken))
                .path("data").path("data");
        JsonNode flaggedComments = json(get("/api/v1/masters/me/clients/guests/" + flaggedBooking + "/comments",
                flaggedToken)).path("data").path("data");

        assertThat(realCard.path("ratingCount").asInt()).isEqualTo(1);
        assertThat(realCard.path("ratingAvg").asDouble()).isEqualTo(1.0);
        assertThat(flaggedCard.path("ratingCount").asInt()).isEqualTo(1);
        assertThat(flaggedCard.path("ratingAvg").asDouble()).isEqualTo(5.0);
        assertThat(realComments).hasSize(1);
        assertThat(realComments.get(0).path("comment").asText()).isEqualTo("real-side comment");
        assertThat(flaggedComments).hasSize(1);
        assertThat(flaggedComments.get(0).path("comment").asText()).isEqualTo("review-side comment");
    }

    @Test
    @DisplayName("real salon with a flagged salon master: the owner's list omits that master's guest, keeps a real master's")
    void should_omitFlaggedSalonMastersGuest_when_ownerIsReal() throws Exception {
        BookingTestFixtures.SalonFixture salon = fx.createSalon(email("owner"));
        UUID realService = fx.createSalonService(salon.salonId(), salon.masterId());
        UUID flaggedMaster = fx.createExtraSalonMaster(salon.salonId(), "b589-flagged");
        UUID flaggedService = fx.createSalonService(salon.salonId(), flaggedMaster);
        jdbcTemplate.update("UPDATE users SET is_review_account = true WHERE id = (SELECT user_id FROM masters WHERE id = ?)",
                flaggedMaster);
        UUID realGuest = seedGuestBooking(salon.masterId(), realService, "+380509990022", salon.salonId());
        seedGuestBooking(flaggedMaster, flaggedService, "+380509990033", salon.salonId());
        String token = fx.tokenFor(salon.ownerEmail());

        JsonNode items = json(get("/api/v1/salons/" + salon.salonId() + "/clients", token)).path("data").path("data");

        assertThat(items).hasSize(1);
        assertThat(items.get(0).path("guestBookingId").asText()).isEqualTo(realGuest.toString());
    }

    private JsonNode json(ResponseEntity<String> resp) throws Exception {
        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.OK);
        return objectMapper.readTree(resp.getBody());
    }

    private UUID seedGuestBooking(UUID masterId, UUID serviceId, String phone) {
        return seedGuestBooking(masterId, serviceId, phone, null);
    }

    private UUID seedGuestBooking(UUID masterId, UUID serviceId, String phone, UUID salonId) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO bookings (id, client_id, master_id, master_service_id, salon_id, status, starts_at, ends_at, "
                        + "price_at_booking, duration_minutes_at_booking, buffer_minutes_at_booking, booking_source, "
                        + "guest_name, guest_phone, cancel_token_hash, created_at, updated_at) VALUES (?, NULL, ?, ?, ?, "
                        + "'COMPLETED', NOW() - interval '3 days', NOW() - interval '3 days' + interval '1 hour', 500.00, "
                        + "60, 0, 'LINK', 'Guest', ?, ?, NOW(), NOW())",
                id, masterId, serviceId, salonId, phone, id.toString().replace("-", "").repeat(2));
        return id;
    }

    private void seedGuestReview(UUID bookingId, UUID authorMasterId, String phone, int rating, String comment) {
        jdbcTemplate.update(
                "INSERT INTO client_reviews (id, booking_id, subject_guest_phone, author_master_id, rating, comment, "
                        + "moderation_status, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, 'VISIBLE', NOW(), NOW())",
                UUID.randomUUID(), bookingId, phone, authorMasterId, rating, comment);
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private String email(String tag) {
        return fx.reviewTestEmail(tag);
    }

    private UUID userIdOfEmail(String email) {
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", UUID.class, email);
    }

    private void flag(UUID userId) {
        fx.flagReviewAccount(userId);
    }

    private UUID namedClient(String firstName) {
        UUID id = fx.createUser(email("client"), "CLIENT", null);
        jdbcTemplate.update("UPDATE users SET first_name = ?, last_name = 'Test' WHERE id = ?", firstName, id);
        return id;
    }

    private void seedBooking(UUID clientId, UUID masterId, UUID serviceId, UUID salonId) {
        fx.seedBooking(clientId, masterId, serviceId, salonId, "COMPLETED", -3);
    }

    private ResponseEntity<String> get(String url, String token) {
        return restTemplate.exchange(url, HttpMethod.GET, new HttpEntity<>(fx.bearerHeaders(token)), String.class);
    }

    private List<UUID> listUserIds(String url, String token) throws Exception {
        ResponseEntity<String> resp = get(url, token);
        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.OK);
        List<UUID> ids = new ArrayList<>();
        for (JsonNode item : objectMapper.readTree(resp.getBody()).path("data").path("data")) {
            ids.add(UUID.fromString(item.path("userId").asText()));
        }
        return ids;
    }
}
