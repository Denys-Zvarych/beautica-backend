package com.beautica.booking;

import com.beautica.AbstractIntegrationTest;
import com.beautica.auth.phoneotp.GuestTokenProvider;
import com.beautica.config.TestSecurityConfig;
import com.beautica.notification.telegram.TelegramMessenger;
import com.beautica.notification.telegram.account.TelegramAccountLinkService;
import com.beautica.notification.telegram.account.TelegramAccountTestSupport;
import com.beautica.notification.telegram.link.TelegramLinkTestSupport;
import com.beautica.support.ClientIpHeaders;
import com.beautica.support.MutableTestClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Phase 772 (D6, D8) — the three link calls and the create response for bookings attached to a client account. */
@Import({TestSecurityConfig.class, TelegramLinkTestSupport.ClockConfig.class})
@TestPropertySource(properties = {
        TelegramLinkTestSupport.BOT_USERNAME_PROPERTY,
        "app.telegram.enabled=true",
        "app.telegram.mode=capture",
        "app.telegram.webhook-secret=it-webhook-secret-0123456789abcdef0123456789abcdef0123456789abcdefzz",
        TelegramAccountTestSupport.ROLES_PROPERTY})
@DisplayName("Guest Telegram link API — bookings attached to an account (phase 772)")
class GuestTelegramLinkAttachedIT extends AbstractIntegrationTest {

    private static final String BASE = "/api/v1/book/telegram";
    private static final long CHAT = 7_724_000_001L;
    private static final AtomicInteger IP = new AtomicInteger(1);

    @Autowired private TestRestTemplate restTemplate;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private MutableTestClock clock;
    @Autowired private GuestTokenProvider guestTokenProvider;
    @Autowired private TelegramAccountLinkService accountLinks;
    @MockitoBean private TelegramMessenger telegram;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    private com.beautica.config.TelegramAccountProperties accountProperties;
    @Autowired private com.beautica.notification.telegram.account.TelegramAccountRetentionService retention;
    @Autowired private com.beautica.common.security.ReviewAccountRegistry reviewRegistry;

    private TelegramAccountTestSupport data;

    @BeforeEach
    void setUp() {
        clock.set(Instant.now());
        data = new TelegramAccountTestSupport(jdbcTemplate, passwordEncoder);
    }

    private ResponseEntity<String> post(String op, UUID cancelToken, String startToken) {
        return postRaw(op, cancelToken.toString(), startToken);
    }

    /** As the pages send it: a new guest token is 16 characters, not a UUID. */
    private ResponseEntity<String> postRaw(String op, String cancelToken, String startToken) {
        Map<String, String> body = startToken == null
                ? Map.of("cancelToken", cancelToken)
                : Map.of("cancelToken", cancelToken, "startToken", startToken);
        return restTemplate.exchange(BASE + "/" + op, HttpMethod.POST,
                new HttpEntity<>(objectMapper.writeValueAsString(body), jsonHeaders()), String.class);
    }

    /** The 404 of {@code response} equals, body for body, the one an unknown (guest) cancel token gets. */
    private void assertNotFound(ResponseEntity<String> response) {
        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        ResponseEntity<String> guest = post("status", UUID.randomUUID(), null);
        assertThat(guest.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(stripVolatile(response)).isEqualTo(stripVolatile(guest));
        assertThat(objectMapper.readTree(response.getBody()).path("message").asText()).isEqualTo("Resource not found");
    }

    private String stripVolatile(ResponseEntity<String> response) {
        var body = (tools.jackson.databind.node.ObjectNode) objectMapper.readTree(response.getBody());
        body.remove("timestamp");
        body.remove("requestId");
        return body.toString();
    }

    private String issuedToken(TelegramAccountTestSupport.Attached booking) {
        ResponseEntity<String> response = post("link-token", booking.cancelToken(), null);
        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode body = objectMapper.readTree(response.getBody());
        assertThat(body.path("alreadyLinked").asBoolean()).isFalse();
        String raw = TelegramAccountTestSupport.rawToken(body.path("url").asText());
        assertThat(raw).matches("^acc_[A-Za-z0-9_-]{43}$");
        return raw;
    }

    private void connect(TelegramAccountTestSupport.Client client, String raw) {
        accountLinks.claim(raw, CHAT);
        accountLinks.proveContact(CHAT, client.contact(), CHAT, CHAT);
    }

    @Test
    @DisplayName("status: 404 without startToken before and after; 200 only with the token that connected")
    void should_answerStatusOnlyForTheUsedToken_when_attached() {
        var client = data.client();
        var booking = data.booking(client);
        var other = data.booking(client);
        String raw = issuedToken(booking);
        assertNotFound(post("status", booking.cancelToken(), null));
        assertNotFound(post("status", booking.cancelToken(), raw));

        connect(client, raw);

        assertNotFound(post("status", booking.cancelToken(), null));
        ResponseEntity<String> used = post("status", booking.cancelToken(), raw);
        assertThat(used.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode body = objectMapper.readTree(used.getBody());
        assertThat(body.path("linked").asBoolean()).isTrue();
        assertThat(body.path("available").asBoolean()).isTrue();
        assertThat(body.path("offerChoice").asBoolean()).isFalse();
        assertNotFound(post("status", other.cancelToken(), raw));
        assertNotFound(post("status", booking.cancelToken(), "acc_" + "A".repeat(43)));
        issuedToken(booking);

        accountLinks.stopChat(CHAT);
        assertNotFound(post("status", booking.cancelToken(), raw));
    }

    @Test
    @DisplayName("/stop and a reconnect in the same chat: the old startToken stays 404, the new one is 200")
    void should_return404ForOldStartToken_when_reconnectedAfterStop() {
        var client = data.client();
        var booking = data.booking(client);
        String old = issuedToken(booking);
        connect(client, old);
        accountLinks.stopChat(CHAT);

        String fresh = issuedToken(booking);
        connect(client, fresh);

        assertNotFound(post("status", booking.cancelToken(), old));
        assertThat(post("status", booking.cancelToken(), fresh).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"link-token", "status", "unlink"})
    @DisplayName("a malformed startToken is 400 on every call and is not echoed")
    void should_return400_when_startTokenMalformed(String op) {
        var booking = data.booking(data.client());

        ResponseEntity<String> response = post(op, booking.cancelToken(), "acc_short-secret");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).doesNotContain("acc_short-secret");
    }

    @Test
    @DisplayName("a well-formed startToken changes nothing for link-token and unlink of an attached booking")
    void should_ignoreStartToken_when_attachedLinkTokenOrUnlink() {
        var client = data.client();
        var booking = data.booking(client);
        connect(client, issuedToken(booking));
        String startToken = "acc_" + "A".repeat(43);

        ResponseEntity<String> link = post("link-token", booking.cancelToken(), startToken);

        assertThat(link.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(objectMapper.readTree(link.getBody()).path("alreadyLinked").asBoolean()).isFalse();
        assertThat(TelegramAccountTestSupport.rawToken(objectMapper.readTree(link.getBody()).path("url").asText()))
                .matches("^acc_[A-Za-z0-9_-]{43}$");
        assertNotFound(post("unlink", booking.cancelToken(), startToken));
        assertThat(data.links(client.id())).isEqualTo(1);
    }

    @Test
    @DisplayName("a well-formed startToken changes nothing for a guest booking")
    void should_ignoreStartToken_when_guestBooking() {
        PublicBookingPageFixtures pages =
                new PublicBookingPageFixtures(jdbcTemplate, restTemplate, objectMapper, passwordEncoder);
        JsonNode created = create(pages.independentMaster(true), "+380639990772", 3);
        assertThat(created.path("attachedToAccount").asBoolean()).isFalse();
        String cancelToken = created.path("cancelUrl").asText().replaceAll(".*/c/", "");
        String startToken = "acc_" + "A".repeat(43);

        ResponseEntity<String> plain = postRaw("status", cancelToken, null);
        ResponseEntity<String> withToken = postRaw("status", cancelToken, startToken);

        assertThat(plain.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(withToken.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(withToken.getBody()).isEqualTo(plain.getBody());
        ResponseEntity<String> link = postRaw("link-token", cancelToken, startToken);
        assertThat(link.getStatusCode()).as("body=%s", link.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(TelegramAccountTestSupport.rawToken(objectMapper.readTree(link.getBody()).path("url").asText()))
                .doesNotStartWith("acc_");
        assertThat(postRaw("unlink", cancelToken, startToken).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    @Test
    @DisplayName("unlink by cancel link is 404 and the account link stays")
    void should_keepAccountLink_when_unlinkCalled() {
        var client = data.client();
        var booking = data.booking(client);
        connect(client, issuedToken(booking));

        assertNotFound(post("unlink", booking.cancelToken(), null));

        assertThat(data.links(client.id())).isEqualTo(1);
    }

    @Test
    @DisplayName("a visit is judged over all services: first one cancelled or started still offers")
    void should_offer_when_anyServiceOfTheVisitIsUpcoming() {
        var client = data.client();

        issuedToken(data.visit(client, 200, List.of("CANCELLED", "CONFIRMED", "CONFIRMED")));
        var started = data.visit(client, -1, List.of("CONFIRMED", "CONFIRMED"));
        String raw = issuedToken(started);
        connect(client, raw);
        jdbcTemplate.update("UPDATE bookings SET status = 'CANCELLED' WHERE id = ?", started.bookingId());

        assertThat(post("status", started.cancelToken(), raw).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "UPDATE users SET is_active = false WHERE id = ?",
            "UPDATE users SET phone_verified_at = NULL WHERE id = ?",
            "UPDATE users SET is_review_account = true WHERE id = ?",
            "UPDATE users SET role = 'SALON_MASTER' WHERE id = ?",
            "UPDATE bookings SET status = 'CANCELLED' WHERE client_id = ?",
            "UPDATE bookings SET starts_at = NOW() - interval '3 hours', ends_at = NOW() - interval '2 hours' "
                    + "WHERE client_id = ?"})
    @DisplayName("not offered: the same 404 body")
    void should_return404_when_notOffered(String change) {
        var client = data.client();
        var booking = data.booking(client);
        jdbcTemplate.update(change, client.id());

        assertNotFound(post("link-token", booking.cancelToken(), null));
    }

    @Test
    @DisplayName("create: a master link booking attached to an account says available, then linked")
    void should_fillTelegramBlock_when_linkBookingIsAttached() throws Exception {
        PublicBookingPageFixtures pages =
                new PublicBookingPageFixtures(jdbcTemplate, restTemplate, objectMapper, passwordEncoder);
        var master = pages.independentMaster(true);
        var client = data.client();

        JsonNode first = create(master, client.phone(), 3);
        assertThat(first.path("attachedToAccount").asBoolean()).isTrue();
        assertThat(first.path("telegram").toString()).isEqualTo("{\"available\":true,\"linked\":false}");

        String cancelToken = first.path("cancelUrl").asText().replaceAll(".*/c/", "");
        ResponseEntity<String> link = restTemplate.exchange(BASE + "/link-token", HttpMethod.POST,
                new HttpEntity<>(objectMapper.writeValueAsString(Map.of("cancelToken", cancelToken)), jsonHeaders()),
                String.class);
        connect(client, TelegramAccountTestSupport.rawToken(
                objectMapper.readTree(link.getBody()).path("url").asText()));

        assertThat(create(master, client.phone(), 4).path("telegram").toString())
                .isEqualTo("{\"available\":true,\"linked\":true}");
    }

    private static HttpHeaders jsonHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        int n = IP.getAndIncrement();
        ClientIpHeaders.set(headers, "198.19." + (n / 250) + "." + (n % 250 + 1));
        return headers;
    }

    private JsonNode create(PublicBookingPageFixtures.IndependentMaster master, String phone, int daysAhead) {
        UUID serviceId = jdbcTemplate.queryForObject("SELECT id FROM master_services WHERE service_def_id = ?",
                UUID.class, master.serviceDefId());
        HttpHeaders headers = jsonHeaders();
        headers.setBearerAuth(guestTokenProvider.generate(phone));
        ZonedDateTime startsAt = ZonedDateTime.now(com.beautica.common.TimeZones.KYIV).plusDays(daysAhead)
                .withHour(12).withMinute(0).withSecond(0).withNano(0);
        String body = "{\"serviceId\":\"" + serviceId + "\",\"startsAt\":\"" + startsAt.toOffsetDateTime()
                + "\",\"name\":\"Олена\",\"surname\":\"Коваль\",\"privacyAccepted\":true,"
                + "\"privacyPolicyVersion\":\"2025-02-03\"}";
        ResponseEntity<String> response = restTemplate.exchange("/api/v1/book/" + master.slug() + "/booking",
                HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.CREATED);
        return objectMapper.readTree(response.getBody());
    }

    @Test
    @DisplayName("status: a purged startToken is 404")
    void should_return404_when_startTokenPurged() {
        var client = data.client();
        var booking = data.booking(client);
        String raw = issuedToken(booking);
        connect(client, raw);
        assertThat(post("status", booking.cancelToken(), raw).getStatusCode()).isEqualTo(HttpStatus.OK);

        retention.purgeExpiredTokens(Instant.now().plus(java.time.Duration.ofDays(2)), 100, 5);

        assertThat(data.tokens(client.id())).isZero();
        assertNotFound(post("status", booking.cancelToken(), raw));
    }

    @Test
    @DisplayName("status: a token burnt by a wrong number is 404, also after a later good connect")
    void should_return404_when_startTokenUsedWithWrongNumber() {
        var client = data.client();
        var stranger = data.client();
        var booking = data.booking(client);
        String burnt = issuedToken(booking);
        connect(stranger, burnt);
        assertNotFound(post("status", booking.cancelToken(), burnt));

        connect(client, issuedToken(booking));

        assertNotFound(post("status", booking.cancelToken(), burnt));
    }

    @Test
    @DisplayName("status: another account's used startToken is 404 on this account's cancel link")
    void should_return404_when_startTokenBelongsToAnotherAccount() {
        var owner = data.client();
        var other = data.client();
        var ownersBooking = data.booking(owner);
        var othersBooking = data.booking(other);
        String raw = issuedToken(othersBooking);
        connect(other, raw);
        assertThat(post("status", othersBooking.cancelToken(), raw).getStatusCode()).isEqualTo(HttpStatus.OK);

        assertNotFound(post("status", ownersBooking.cancelToken(), raw));
    }

    @Test
    @DisplayName("status and link-token: 404 when the role is switched off after connecting")
    void should_return404_when_roleSwitchedOffAfterConnecting() {
        var client = data.client();
        var booking = data.booking(client);
        String raw = issuedToken(booking);
        connect(client, raw);
        assertThat(post("status", booking.cancelToken(), raw).getStatusCode()).isEqualTo(HttpStatus.OK);

        org.mockito.Mockito.doReturn(false).when(accountProperties).allows(org.mockito.ArgumentMatchers.any());

        assertNotFound(post("status", booking.cancelToken(), raw));
        assertNotFound(post("link-token", booking.cancelToken(), null));
    }

    @Test
    @DisplayName("not offered for a review provider's booking")
    void should_return404_when_reviewProviderBooking() {
        var reviews = new com.beautica.support.ReviewAccountFixtures(
                new BookingTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder),
                jdbcTemplate, objectMapper, reviewRegistry);
        var client = data.client();
        var booking = data.booking(client);
        issuedToken(booking);
        var review = reviews.independentMaster(true);
        jdbcTemplate.update("UPDATE bookings SET master_id = ?, master_service_id = ? WHERE id = ?",
                review.masterId(), review.serviceId(), booking.bookingId());
        try {
            assertNotFound(post("link-token", booking.cancelToken(), null));
        } finally {
            reviews.clearFlags();
        }
    }

    @Test
    @DisplayName("salon checkout with three services: offered, also when the first is cancelled or started")
    void should_offerForSalonVisit_when_firstServiceCancelledOrStarted() {
        var fx = new BookingTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder);
        var salon = fx.createSalon("tg772-salon-" + UUID.randomUUID() + "@beautica.test");
        String slug = "tg772-" + salon.salonId().toString().substring(0, 8);
        jdbcTemplate.update("UPDATE salons SET booking_slug = ? WHERE id = ?", slug, salon.salonId());
        List<String> services = java.util.stream.IntStream.range(0, 3)
                .mapToObj(i -> fx.createSalonService(salon.salonId(), salon.masterId()).toString()).toList();
        fx.addWorkingHoursForEveryDay(salon.masterId());
        var client = data.client();
        HttpHeaders headers = jsonHeaders();
        headers.setBearerAuth(guestTokenProvider.generate(client.phone()));
        ZonedDateTime startsAt = ZonedDateTime.now(com.beautica.common.TimeZones.KYIV).plusDays(3)
                .withHour(10).withMinute(0).withSecond(0).withNano(0);
        String body = objectMapper.writeValueAsString(Map.of("masterServiceIds", services,
                "startsAt", startsAt.toOffsetDateTime().toString(), "name", "Олена", "surname", "Коваль",
                "privacyAccepted", true, "privacyPolicyVersion", "2025-02-03"));
        ResponseEntity<String> response = restTemplate.exchange(
                "/api/v1/book/s/" + slug + "/masters/" + salon.masterId() + "/booking", HttpMethod.POST,
                new HttpEntity<>(body, headers), String.class);
        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.CREATED);
        JsonNode created = objectMapper.readTree(response.getBody());
        assertThat(created.path("attachedToAccount").asBoolean()).isTrue();
        assertThat(created.path("telegram").toString()).isEqualTo("{\"available\":true,\"linked\":false}");
        String token = created.path("cancelUrl").asText().replaceAll(".*/c/", "");
        List<UUID> ids = jdbcTemplate.queryForList(
                "SELECT id FROM bookings WHERE client_id = ? ORDER BY starts_at", UUID.class, client.id());
        assertThat(ids).hasSize(3);

        jdbcTemplate.update("UPDATE bookings SET status = 'CANCELLED' WHERE id = ?", ids.get(0));
        ResponseEntity<String> afterCancel = postRaw("link-token", token, null);
        jdbcTemplate.update("UPDATE bookings SET status = 'CONFIRMED', starts_at = NOW() - interval '5 minutes', "
                + "ends_at = NOW() + interval '30 minutes' WHERE id = ?", ids.get(0));
        ResponseEntity<String> afterStart = postRaw("link-token", token, null);

        assertThat(afterCancel.getStatusCode()).as("body=%s", afterCancel.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(afterStart.getStatusCode()).as("body=%s", afterStart.getBody()).isEqualTo(HttpStatus.OK);
        String raw = TelegramAccountTestSupport.rawToken(
                objectMapper.readTree(afterStart.getBody()).path("url").asText());
        connect(client, raw);
        assertThat(postRaw("status", token, raw).getStatusCode()).isEqualTo(HttpStatus.OK);
    }
}
