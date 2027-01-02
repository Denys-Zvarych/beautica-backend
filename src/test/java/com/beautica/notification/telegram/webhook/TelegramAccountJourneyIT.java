package com.beautica.notification.telegram.webhook;

import com.beautica.auth.phoneotp.GuestTokenProvider;
import com.beautica.auth.social.support.AbstractSocialAuthIT;
import com.beautica.booking.BookingTestFixtures;
import com.beautica.support.BookableMasterSeeder;
import com.beautica.common.TimeZones;
import com.beautica.notification.service.NotificationOutboxDrainWorker;
import com.beautica.notification.sms.SmsService;
import com.beautica.notification.telegram.TelegramMessenger;
import com.beautica.notification.telegram.account.TelegramAccountTestSupport;
import com.beautica.notification.telegram.link.TelegramLinkTestSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Phase 772 QA — one story over real HTTP, webhook, outbox drain and Postgres: a guest books and connects Telegram,
 * registers, is asked, taps, books in the app, both sides are told, both switch off and nothing more is sent. The Bot
 * API and the SMS provider are the only mocks. The nested class replays the path with every new setting off.
 */
@TestPropertySource(properties = {
        TelegramLinkTestSupport.BOT_USERNAME_PROPERTY,
        TelegramWebhookTestSupport.ENABLED_PROPERTY,
        TelegramWebhookTestSupport.CAPTURE_MODE_PROPERTY,
        TelegramWebhookTestSupport.SECRET_PROPERTY,
        "app.telegram.account.roles=CLIENT,INDEPENDENT_MASTER,SALON_MASTER,SALON_OWNER,SALON_ADMIN",
        "app.telegram.account.question=true",
        "app.booking.sms.enabled=true"})
@DisplayName("Telegram account — guest to client, the whole story (phase 772)")
class TelegramAccountJourneyIT extends AbstractSocialAuthIT {

    private static final AtomicLong CHATS = new AtomicLong(7_728_000_000L);
    private static final String OFF_MESSAGE = "Telegram-сповіщення вимкнено в застосунку Beautica.";

    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private GuestTokenProvider guestTokenProvider;
    @Autowired private NotificationOutboxDrainWorker drainWorker;
    @MockitoBean private TelegramMessenger telegram;
    @MockitoBean private SmsService sms;

    /** An independent master with a bookable service and a public booking page. */
    record Provider(UUID masterId, UUID userId, UUID serviceId, String slug, String token) {
    }

    Provider provider() throws Exception {
        var fixtures = new BookingTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder);
        String email = "tg772-story-" + UUID.randomUUID() + "@beautica.test";
        UUID masterId = fixtures.createIndependentMaster(email);
        String slug = "story-" + masterId.toString().substring(0, 8);
        jdbcTemplate.update("UPDATE masters SET booking_slug = ? WHERE id = ?", slug, masterId);
        UUID definition = BookableMasterSeeder.assignNewIndependentService(jdbcTemplate, masterId);
        jdbcTemplate.update("UPDATE service_definitions SET category = (SELECT platform_category_name "
                + "FROM service_types WHERE id = service_type_id) WHERE id = ?", definition);
        BookableMasterSeeder.seedUsableSchedule(jdbcTemplate, masterId);
        UUID serviceId = jdbcTemplate.queryForObject("SELECT id FROM master_services WHERE service_def_id = ?",
                UUID.class, definition);
        UUID userId = jdbcTemplate.queryForObject("SELECT user_id FROM masters WHERE id = ?", UUID.class, masterId);
        jdbcTemplate.update("UPDATE users SET phone_number = ?, phone_verified_at = NOW(), first_name = 'Марія', "
                + "last_name = 'Левченко' WHERE id = ?", newPhone(), userId);
        return new Provider(masterId, userId, serviceId, slug, fixtures.tokenFor(email));
    }

    private static String slot(int daysAhead, int hour) {
        return LocalDate.now(TimeZones.KYIV).plusDays(daysAhead).atTime(hour, 0).atZone(TimeZones.KYIV)
                .toOffsetDateTime().toString();
    }

    private ResponseEntity<String> publicPost(String url, Object body, String bearer) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearer != null) {
            headers.setBearerAuth(bearer);
        }
        return restTemplate.exchange(url, HttpMethod.POST,
                new HttpEntity<>(objectMapper.writeValueAsString(body), headers), String.class);
    }

    /** A guest LINK booking through the public page; returns the response data. */
    JsonNode guestBooks(Provider provider, String phone, int daysAhead) {
        ResponseEntity<String> response = publicPost("/api/v1/book/" + provider.slug() + "/booking",
                Map.of("serviceId", provider.serviceId().toString(), "startsAt", slot(daysAhead, 12),
                        "name", "Зореслава", "surname", "Унікаленко", "privacyAccepted", true,
                        "privacyPolicyVersion", "2025-02-03"),
                guestTokenProvider.generate(phone));
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
        return objectMapper.readTree(response.getBody());
    }

    JsonNode bot(String update) throws Exception {
        ResponseEntity<String> response = new TelegramWebhookTestSupport(restTemplate).post(update);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return response.getBody() == null ? objectMapper.createObjectNode() : objectMapper.readTree(response.getBody());
    }

    private void share(String url, long chat, String phone, String expectedReply) throws Exception {
        assertThat(url).contains("?start=");
        bot(TelegramWebhookTestSupport.text(chat, "/start " + TelegramAccountTestSupport.rawToken(url)));
        assertThat(bot(TelegramWebhookTestSupport.contact(chat, phone.substring(1), chat)).path("text").asText())
                .isEqualTo(expectedReply);
    }

    /** The guest's Telegram button on the booking page. */
    void guestConnects(JsonNode created, long chat, String phone, String expectedReply) throws Exception {
        String cancelUrl = created.path("cancelUrl").asText();
        ResponseEntity<String> issued = publicPost("/api/v1/book/telegram/link-token",
                Map.of("cancelToken", cancelUrl.substring(cancelUrl.lastIndexOf('/') + 1)), null);
        assertThat(issued.getStatusCode().value()).as(issued.getBody()).isEqualTo(200);
        share(objectMapper.readTree(issued.getBody()).path("url").asText(), chat, phone, expectedReply);
    }

    /** Registers the guest's phone as a CLIENT and signs in; returns the access token. */
    String registers(String phone) {
        ResponseEntity<String> registered = post("/api/v1/auth/register", consent(Map.of("password", PASSWORD,
                "registrationTicket", ticketFor(phone), "role", "CLIENT", "firstName", "Зореслава")));
        assertThat(registered.getStatusCode().value()).as(registered.getBody()).isEqualTo(200);
        return accessToken(phone);
    }

    UUID appBooks(String client, Provider provider, int daysAhead) {
        ResponseEntity<String> response = postAs(client, "/api/v1/bookings", Map.of("masterId",
                provider.masterId().toString(), "masterServiceId", provider.serviceId().toString(),
                "startsAt", slot(daysAhead, 12)));
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
        return UUID.fromString(json(response).at("/data/id").asText());
    }

    void change(String bearer, UUID booking, String action, Map<String, String> body) {
        ResponseEntity<String> response = exchangeAs(bearer, HttpMethod.PATCH,
                "/api/v1/bookings/" + booking + "/" + action, body);
        assertThat(response.getStatusCode().is2xxSuccessful()).as("%s %s", action, response.getBody()).isTrue();
    }

    /** Drains the outbox and returns what each chat got since the last call. */
    Map<Long, List<String>> byChat() {
        drainWorker.drain();
        Map<Long, List<String>> sent = mockingDetails(telegram).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("sendWaiting"))
                .collect(Collectors.groupingBy(i -> i.getArgument(0, Long.class),
                        Collectors.mapping(i -> i.getArgument(1, String.class), Collectors.toList())));
        clearInvocations(telegram);
        return sent;
    }

    private static void assertOne(Map<Long, List<String>> sent, long chat, String title) {
        assertThat(sent).containsOnlyKeys(chat);
        assertThat(sent.get(chat)).singleElement().asString().startsWith(title + "\n");
    }

    @Test
    @DisplayName("book as guest, connect, register, tap, book in the app, both told, both switch off, silence")
    void should_followTheGuestIntoTheApp_untilBothSwitchOff() throws Exception {
        Provider master = provider();
        long masterChat = CHATS.incrementAndGet();
        long chat = CHATS.incrementAndGet();
        String phone = newPhone();
        ResponseEntity<String> own = postAs(master.token(), "/api/v1/users/me/telegram/link-token", Map.of());
        share(json(own).at("/data/url").asText(), masterChat,
                jdbcTemplate.queryForObject("SELECT phone_number FROM users WHERE id = ?", String.class,
                        master.userId()), TelegramBotReplies.ACCOUNT_LINKED);
        byChat();

        JsonNode created = guestBooks(master, phone, 3);
        Map<Long, List<String>> booked = byChat();
        assertOne(booked, masterChat, "Новий запис");
        assertThat(booked.get(masterChat).get(0)).doesNotContain("Зореслава", "Унікаленко", "http");

        guestConnects(created, chat, phone, TelegramBotReplies.LINKED);
        clearInvocations(telegram);
        String client = registers(phone);
        verify(telegram).sendWaiting(eq(chat), org.mockito.ArgumentMatchers.startsWith("У вас тепер є акаунт"),
                eq(List.of("Так, надсилати", "Відписатися від Telegram")));
        assertThat(bot(TelegramWebhookTestSupport.text(chat, "Так, надсилати")).path("text").asText())
                .isEqualTo(TelegramBotReplies.ACCOUNT_LINKED);
        byChat();

        UUID booking = appBooks(client, master, 5);
        assertOne(byChat(), masterChat, "Новий запис");
        change(client, booking, "reschedule", Map.of("newStartsAt", slot(5, 14)));
        assertOne(byChat(), masterChat, "Запис перенесено");
        change(master.token(), booking, "reschedule", Map.of("newStartsAt", slot(5, 16)));
        assertOne(byChat(), chat, "Ваш запис перенесено");
        change(master.token(), booking, "decline", Map.of("cancellationReason", "PROVIDER_UNAVAILABLE"));
        assertOne(byChat(), chat, "Ваш запис скасовано");

        for (String bearer : List.of(client, master.token())) {
            assertThat(exchangeAs(bearer, HttpMethod.DELETE, "/api/v1/users/me/telegram", null)
                    .getStatusCode().value()).isEqualTo(204);
        }
        assertThat(byChat()).containsOnly(Map.entry(chat, List.of(OFF_MESSAGE)),
                Map.entry(masterChat, List.of(OFF_MESSAGE)));
        clearInvocations(sms);

        UUID later = appBooks(client, master, 7);
        change(master.token(), later, "decline", Map.of("cancellationReason", "PROVIDER_UNAVAILABLE"));
        assertThat(byChat()).as("nothing after switch-off").isEmpty();
        verify(sms, never()).send(eq(phone), anyString());
    }

    @Nested
    @DisplayName("every new setting off (rollout step 1)")
    @TestPropertySource(properties = {"app.telegram.account.roles=", "app.telegram.account.question=false"})
    class EverythingOff {

        @Test
        @DisplayName("guest book and connect work as before; after registering nothing new is offered, asked or sent")
        void should_behaveAsBefore_when_rolesEmptyAndQuestionOff() throws Exception {
            Provider master = provider();
            String phone = newPhone();
            long chat = CHATS.incrementAndGet();

            JsonNode first = guestBooks(master, phone, 3);
            assertThat(first.path("telegram").toString()).isEqualTo("{\"available\":true,\"linked\":false}");
            verify(sms, atLeastOnce()).send(eq(phone), anyString());
            guestConnects(first, chat, phone, TelegramBotReplies.LINKED);
            clearInvocations(telegram, sms);

            assertThat(guestBooks(master, phone, 4).path("telegram").toString())
                    .isEqualTo("{\"available\":true,\"linked\":true}");
            assertThat(byChat().get(chat)).as("the guest channel is unchanged").hasSize(1);
            verify(sms, never()).send(eq(phone), anyString());

            String client = registers(phone);
            assertThat(byChat()).isEmpty();
            verify(telegram, never()).sendWaiting(eq(chat), anyString(), org.mockito.ArgumentMatchers.anyList());
            UUID booking = appBooks(client, master, 6);
            change(master.token(), booking, "decline", Map.of("cancellationReason", "PROVIDER_UNAVAILABLE"));
            assertThat(byChat()).isEmpty();
            assertThat(count("SELECT count(*) FROM notification_outbox WHERE event_type IN "
                    + "('INAPP_TELEGRAM', 'TELEGRAM_LINKED_EMAIL')")).isZero();
            assertThat(count("SELECT count(*) FROM telegram_account_link_tokens")).isZero();
            assertThat(count("SELECT count(*) FROM telegram_account_links")).isZero();

            for (String bearer : List.of(client, master.token())) {
                ResponseEntity<String> state = exchangeAs(bearer, HttpMethod.GET, "/api/v1/users/me/telegram", null);
                assertThat(json(state).at("/data").toString())
                        .isEqualTo("{\"available\":false,\"linked\":false}");
                assertThat(postAs(bearer, "/api/v1/users/me/telegram/link-token", Map.of())
                        .getStatusCode().value()).isEqualTo(404);
            }
            assertThat(bot(TelegramWebhookTestSupport.text(chat, "привіт")).path("text").asText())
                    .isEqualTo(TelegramBotReplies.HELP);
        }
    }
}
