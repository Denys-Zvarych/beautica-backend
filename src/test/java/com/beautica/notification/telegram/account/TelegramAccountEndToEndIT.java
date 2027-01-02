package com.beautica.notification.telegram.account;

import com.beautica.support.ClientIpHeaders;
import com.beautica.auth.phoneotp.GuestTokenProvider;
import com.beautica.common.TimeZones;
import com.beautica.common.security.ReviewAccountRegistry;
import com.beautica.notification.telegram.webhook.TelegramWebhookTestSupport;
import com.beautica.support.ReviewAccountFixtures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

import java.time.ZonedDateTime;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/** Phase 772 — a registered client from the link booking page to every later event, with booking SMS switched on. */
@TestPropertySource(properties = {"app.booking.sms.enabled=true", "app.booking.reminder-2h.enabled=true"})
@DisplayName("Telegram account — end to end, never an SMS (phase 772)")
class TelegramAccountEndToEndIT extends AbstractTelegramAccountFlowIT {

    private static final long CHAT = 7_726_000_001L;

    @Autowired private GuestTokenProvider guestTokenProvider;
    @Autowired private ReviewAccountRegistry reviewAccounts;
    @Autowired private com.beautica.booking.job.BookingReminderJob reminderJob;

    @Test
    @DisplayName("link booking, connect, confirmation; then a move, a salon booking and a second link booking")
    void should_deliverEveryEventOnce_when_clientConnectsAfterLinkBooking() throws Exception {
        Rig rig = rig();
        var client = signedInClient();
        var master = new ReviewAccountFixtures(fixtures, jdbcTemplate, objectMapper, reviewAccounts)
                .independentMaster(false);
        JsonNode first = linkBooking(master, client.phone(), 3);
        String cancelToken = first.path("cancelUrl").asText().replaceAll(".*/c/", "");
        ResponseEntity<String> link = restTemplate.exchange("/api/v1/book/telegram/link-token", HttpMethod.POST,
                new HttpEntity<>(objectMapper.writeValueAsString(Map.of("cancelToken", cancelToken)), pageHeaders()),
                String.class);
        clock.set(java.time.Instant.now());
        // Through the real webhook: the bot itself schedules the confirmation (D9), about 2 s after "connected".
        webhook(TelegramWebhookTestSupport.text(CHAT, "/start " + TelegramAccountTestSupport.rawToken(
                objectMapper.readTree(link.getBody()).path("url").asText())));
        webhook(TelegramWebhookTestSupport.contact(CHAT, client.contact(), CHAT));
        assertThat(data.chatOf(client.id())).isEqualTo(CHAT);
        verify(telegram, timeout(5_000)).sendWaiting(eq(CHAT), anyString());
        drainWorker.drain();
        clearInvocations(telegram);

        var appResponse = call(HttpMethod.POST, "/bookings", clientToken(client),
                "{\"masterId\":\"" + rig.masterId() + "\",\"masterServiceId\":\"" + rig.masterServiceId()
                        + "\",\"startsAt\":\"" + at(2, 12).toOffsetDateTime() + "\"}");
        UUID appBooking = UUID.fromString(
                objectMapper.readTree(appResponse.getBody()).path("data").path("id").asText());
        assertThat(delivered()).isEmpty();

        call(HttpMethod.PATCH, "/bookings/" + appBooking + "/reschedule", fixtures.tokenFor(rig.ownerEmail()),
                "{\"newStartsAt\":\"" + at(2, 15).toOffsetDateTime() + "\"}");
        assertThat(delivered()).singleElement().asString()
                .startsWith("Ваш запис перенесено\n")
                .endsWith("/bookings/" + appBooking);

        UUID salonVisit = staffBooking(rig, client, at(3, 12), rig.masterServiceId());
        assertThat(delivered()).singleElement().asString()
                .startsWith("Вас записано\n")
                .endsWith("/bookings/" + itemOf(salonVisit));

        linkBooking(master, client.phone(), 4);
        assertThat(delivered()).singleElement().asString().startsWith("Вас записано\n");
    }

    @Test
    @DisplayName("a visit of three services: one message with the push text and no link; nothing from before the link")
    void should_sendOneMessageWithoutLink_when_visitHasThreeServices() throws Exception {
        Rig rig = rig();
        var client = signedInClient();
        staffBooking(rig, client, at(4, 12), rig.masterServiceId());
        clock.set(java.time.Instant.now());
        connect(client, data.booking(client), CHAT);
        assertThat(delivered()).as("events from before the link").isEmpty();
        UUID second = fixtures.createSalonService(rig.salonId(), rig.masterId());
        UUID third = fixtures.createSalonService(rig.salonId(), rig.masterId());

        staffBooking(rig, client, at(2, 10), rig.masterServiceId(), second, third);

        assertThat(delivered()).singleElement().asString()
                .startsWith("Вас записано\n")
                .contains(" +2, ")
                .doesNotContain("/bookings/");
    }

    @Test
    @DisplayName("a link booking with booking SMS on: 24 h and 2 h reminders and the master's cancel, no SMS")
    void should_sendRemindersAndCancelWithoutSms_when_linkBookingWithSmsOn() throws Exception {
        var client = signedInClient();
        var master = new ReviewAccountFixtures(fixtures, jdbcTemplate, objectMapper, reviewAccounts)
                .independentMaster(false);
        linkBooking(master, client.phone(), 3);
        UUID booking = jdbcTemplate.queryForObject("SELECT id FROM bookings WHERE client_id = ?", UUID.class,
                client.id());
        drainWorker.drain();
        clearInvocations(telegram);
        // Noon Kyiv: outside the 2 h leg's quiet hours whenever the suite runs.
        java.time.Instant noon = at(0, 12).toInstant();
        clock.set(noon);
        connect(client, data.booking(client, "CONFIRMED", 200), CHAT);
        drainWorker.drain();
        clearInvocations(telegram);

        moveTo(booking, noon.plus(java.time.Duration.ofHours(24)), noon.minus(java.time.Duration.ofDays(2)));
        reminderJob.sendReminders();
        pinFeedRows(noon);
        assertThat(delivered()).singleElement().asString().startsWith("Нагадування про візит\n");

        moveTo(booking, noon.plus(java.time.Duration.ofMinutes(110)), noon.minus(java.time.Duration.ofDays(1)));
        reminderJob.sweepTwoHour();
        pinFeedRows(noon);
        assertThat(delivered()).singleElement().asString().startsWith("Нагадування про візит\n");

        clock.set(java.time.Instant.now());
        jdbcTemplate.update("UPDATE telegram_account_links SET linked_at = NOW() - interval '1 day'");
        call(HttpMethod.PATCH, "/bookings/" + booking + "/decline", fixtures.tokenFor(master.email()),
                "{\"cancellationReason\":\"PROVIDER_UNAVAILABLE\"}");
        assertThat(delivered()).singleElement().asString().startsWith("Ваш запис скасовано\n");
    }

    private void moveTo(UUID booking, java.time.Instant startsAt, java.time.Instant createdAt) {
        jdbcTemplate.update("UPDATE bookings SET starts_at = ?, ends_at = ?, created_at = ? WHERE id = ?",
                java.sql.Timestamp.from(startsAt), java.sql.Timestamp.from(startsAt.plusSeconds(1800)),
                java.sql.Timestamp.from(createdAt), booking);
    }

    @Test
    @DisplayName("connecting from another chat tells the old chat once (D4)")
    void should_tellTheOldChat_when_anotherChatConnects() {
        var client = data.client();
        var booking = data.booking(client);
        connect(client, booking, CHAT);
        clearInvocations(telegram);

        webhook(TelegramWebhookTestSupport.text(CHAT + 1, "/start " + issueRaw(booking)));
        webhook(TelegramWebhookTestSupport.contact(CHAT + 1, client.contact(), CHAT + 1));

        verify(telegram).sendWaiting(CHAT,
                "Підключено інший чат, тому сповіщення про записи сюди більше не надходять.");
        assertThat(data.chatOf(client.id())).isEqualTo(CHAT + 1);
    }

    private void webhook(String update) {
        assertThat(new TelegramWebhookTestSupport(restTemplate).post(update,
                "it-webhook-secret-0123456789abcdef0123456789abcdef0123456789abcdefzz", "198.51.100.72")
                .getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private HttpHeaders pageHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ClientIpHeaders.set(headers, "198.20." + (int) (Math.random() * 250) + "." + (1 + (int) (Math.random() * 250)));
        return headers;
    }

    private JsonNode linkBooking(ReviewAccountFixtures.IndependentMaster master, String phone, int daysAhead)
            throws Exception {
        HttpHeaders headers = pageHeaders();
        headers.setBearerAuth(guestTokenProvider.generate(phone));
        ZonedDateTime startsAt = ZonedDateTime.now(TimeZones.KYIV).plusDays(daysAhead)
                .withHour(12).withMinute(0).withSecond(0).withNano(0);
        String body = "{\"serviceId\":\"" + master.serviceId() + "\",\"startsAt\":\"" + startsAt.toOffsetDateTime()
                + "\",\"name\":\"Олена\",\"surname\":\"Коваль\",\"privacyAccepted\":true,"
                + "\"privacyPolicyVersion\":\"2025-02-03\"}";
        ResponseEntity<String> response = restTemplate.exchange("/api/v1/book/" + master.slug() + "/booking",
                HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.CREATED);
        return objectMapper.readTree(response.getBody());
    }
}
