package com.beautica.notification.telegram.account;

import com.beautica.common.security.PhoneHasher;
import com.beautica.config.TelegramProperties;
import com.beautica.notification.telegram.TelegramMessenger;
import com.beautica.notification.telegram.webhook.TelegramWebhookTestSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.task.TaskExecutor;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@DisplayName("/api/v1/users/me/telegram — the app settings switch (phase 772 D23, D24)")
@TestPropertySource(properties =
        "app.telegram.account.roles=CLIENT,SALON_OWNER,SALON_ADMIN,SALON_MASTER,INDEPENDENT_MASTER")
class AccountTelegramControllerIT extends AbstractTelegramAccountFlowIT {

    private static final String PATH = "/users/me/telegram";
    private static final String LINK_PATH = PATH + "/link-token";
    private static final String OFF_MESSAGE = "Telegram-сповіщення вимкнено в застосунку Beautica.";
    private static final long CHAT = 7_724_000_001L;
    private static final long OTHER_CHAT = 7_724_000_002L;
    private static final AtomicInteger PHONE = new AtomicInteger(1_000);

    @Autowired private PhoneHasher phoneHasher;
    @Autowired private TransactionTemplate transactions;
    @Autowired private TelegramProperties telegramProperties;

    private ResponseEntity<String> send(HttpMethod method, String path, String token) {
        HttpHeaders headers = token == null ? new HttpHeaders() : fixtures.bearerHeaders(token);
        return restTemplate.exchange("/api/v1" + path, method, new HttpEntity<>(headers), String.class);
    }

    private JsonNode dataOf(ResponseEntity<String> response, long chat, String phone) throws Exception {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(response.getBody()).doesNotContain(String.valueOf(chat)).doesNotContain(phone.substring(4));
        return objectMapper.readTree(response.getBody()).path("data");
    }

    private void assertState(String token, boolean available, boolean linked) throws Exception {
        ResponseEntity<String> response = send(HttpMethod.GET, PATH, token);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
        JsonNode data = objectMapper.readTree(response.getBody()).path("data");
        assertThat(data.size()).as("two booleans, no phone or chat id").isEqualTo(2);
        assertThat(data.path("available").asBoolean()).as("available").isEqualTo(available);
        assertThat(data.path("linked").asBoolean()).as("linked").isEqualTo(linked);
    }

    /** An account of {@code role} with a verified phone, or without one. */
    private record Account(UUID id, String phone, String token) {
    }

    private Account account(String role, boolean verified) throws Exception {
        UUID salonId = role.equals("SALON_ADMIN") || role.equals("SALON_MASTER") ? rig().salonId() : null;
        String email = "tg772-a-" + UUID.randomUUID() + "@beautica.test";
        UUID id = fixtures.createUser(email, role, salonId);
        String phone = "+38095" + String.format("%07d", PHONE.getAndIncrement());
        jdbcTemplate.update("UPDATE users SET phone_number = ?, phone_verified_at = "
                + (verified ? "NOW()" : "NULL") + " WHERE id = ?", phone, id);
        return new Account(id, phone, fixtures.tokenFor(email));
    }

    private void insertLink(Account account, long chat) {
        jdbcTemplate.update("INSERT INTO telegram_account_links (user_id, phone_hash, chat_id, status, linked_at, "
                        + "status_changed_at) VALUES (?, ?, ?, 'ACTIVE', NOW(), NOW())",
                account.id(), phoneHasher.hash(account.phone()).hash(), chat);
    }

    private String settingsToken(String token) throws Exception {
        String body = send(HttpMethod.POST, LINK_PATH, token).getBody();
        return TelegramAccountTestSupport.rawToken(objectMapper.readTree(body).path("data").path("url").asText());
    }

    private JsonNode webhook(String update) throws Exception {
        String body = new TelegramWebhookTestSupport(restTemplate).post(update,
                "it-webhook-secret-0123456789abcdef0123456789abcdef0123456789abcdefzz", "198.51.100.7").getBody();
        return objectMapper.readTree(body);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CLIENT", "SALON_OWNER", "SALON_ADMIN", "SALON_MASTER", "INDEPENDENT_MASTER"})
    @DisplayName("every role: connect from the settings, read it, switch it off")
    void should_connectAndSwitchOff_when_anyRole(String role) throws Exception {
        Account me = account(role, true);
        assertState(me.token(), true, false);
        JsonNode link = dataOf(send(HttpMethod.POST, LINK_PATH, me.token()), CHAT, me.phone());
        assertThat(link.path("alreadyLinked").asBoolean()).isFalse();
        assertThat(link.path("expiresAt").asText()).isNotBlank();
        String raw = TelegramAccountTestSupport.rawToken(link.path("url").asText());

        assertThat(webhook(TelegramWebhookTestSupport.text(CHAT, "/start " + raw)).path("text").asText())
                .isEqualTo("Сюди надходитимуть сповіщення про всі ваші записи в Beautica та зміни в них. Щоб "
                        + "підключити, підтвердьте номер телефону вашого акаунта: натисніть «Поділитися номером» "
                        + "нижче.");
        webhook(TelegramWebhookTestSupport.contact(CHAT, me.phone().substring(1), CHAT));

        assertState(me.token(), true, true);
        assertThat(send(HttpMethod.DELETE, PATH, me.token()).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertState(me.token(), true, false);
    }

    @Test
    @DisplayName("a wrong number on the settings path names the account's number")
    void should_nameTheAccountNumber_when_settingsShareMismatches() throws Exception {
        Account me = account("CLIENT", true);
        webhook(TelegramWebhookTestSupport.text(CHAT, "/start " + settingsToken(me.token())));

        JsonNode reply = webhook(TelegramWebhookTestSupport.contact(CHAT, "380990000000", CHAT));

        assertThat(reply.path("text").asText())
                .isEqualTo("Цей номер не збігається з номером вашого акаунта, тому Telegram не підключено.");
        assertState(me.token(), true, false);
    }

    @Test
    @DisplayName("401 without a session on all three calls")
    void should_return401_when_anonymous() {
        assertThat(send(HttpMethod.GET, PATH, null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(send(HttpMethod.POST, LINK_PATH, null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(send(HttpMethod.DELETE, PATH, null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("A never sees or removes B's link, whatever the request says")
    void should_touchOnlyOwnLink_when_anotherIdIsSent() throws Exception {
        Account a = account("CLIENT", true);
        Account b = account("CLIENT", true);
        insertLink(b, CHAT);

        assertState(a.token(), true, false);
        String foreign = "?userId=" + b.id();
        assertThat(dataOf(send(HttpMethod.GET, PATH + foreign, a.token()), CHAT, b.phone()).path("linked")
                .asBoolean()).as("GET reads the caller, not the parameter").isFalse();
        JsonNode link = dataOf(send(HttpMethod.POST, LINK_PATH + foreign, a.token()), CHAT, b.phone());
        assertThat(link.path("alreadyLinked").asBoolean()).as("POST asks for the caller").isFalse();
        assertThat(data.tokens(a.id())).isEqualTo(1);
        assertThat(data.tokens(b.id())).isZero();
        assertThat(send(HttpMethod.DELETE, PATH + foreign, a.token()).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);

        assertThat(data.links(b.id())).isEqualTo(1);
        assertState(b.token(), true, true);
        verifyNoInteractions(telegram);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CLIENT", "SALON_MASTER"})
    @DisplayName("an unverified phone: 409 PHONE_NOT_VERIFIED with the global gate off, and no token")
    void should_return409_when_phoneUnverified(String role) throws Exception {
        Account me = account(role, false);

        ResponseEntity<String> response = send(HttpMethod.POST, LINK_PATH, me.token());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody()).contains("PHONE_NOT_VERIFIED");
        assertThat(data.tokens(me.id())).isZero();
        assertThat(send(HttpMethod.DELETE, PATH, me.token()).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    @Test
    @DisplayName("a review account: not available, 404 before 409")
    void should_return404_when_reviewAccount() throws Exception {
        Account me = account("CLIENT", false);
        jdbcTemplate.update("UPDATE users SET is_review_account = true WHERE id = ?", me.id());

        assertState(me.token(), false, false);
        assertThat(send(HttpMethod.POST, LINK_PATH, me.token()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    @DisplayName("the sixth link request in ten minutes: 429 with Retry-After")
    void should_return429_when_sixthLinkRequest() throws Exception {
        Account me = account("CLIENT", true);
        for (int i = 0; i < 5; i++) {
            assertThat(send(HttpMethod.POST, LINK_PATH, me.token()).getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        ResponseEntity<String> refused = send(HttpMethod.POST, LINK_PATH, me.token());

        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(refused.getHeaders().getFirst("Retry-After")).isEqualTo("600");
    }

    @Test
    @DisplayName("a link made on the booking page: linked, alreadyLinked with null url, no new token row")
    void should_answerAlreadyLinked_when_connectedOnTheWebsite() throws Exception {
        var client = signedInClient();
        connect(client, data.booking(client), CHAT);
        String token = clientToken(client);
        int before = data.tokens(client.id());

        JsonNode link = dataOf(send(HttpMethod.POST, LINK_PATH, token), CHAT, client.phone());

        assertThat(link.path("alreadyLinked").asBoolean()).isTrue();
        assertThat(link.path("url").isNull()).isTrue();
        assertThat(link.path("expiresAt").isNull()).isTrue();
        assertThat(data.tokens(client.id())).isEqualTo(before);
        assertState(token, true, true);
    }

    @Test
    @DisplayName("a blocked link reads linked:false and gets a fresh link")
    void should_giveFreshLink_when_blocked() throws Exception {
        var client = signedInClient();
        connect(client, data.booking(client), CHAT);
        accountLinks.markBlocked(CHAT);
        String token = clientToken(client);

        assertState(token, true, false);
        JsonNode link = dataOf(send(HttpMethod.POST, LINK_PATH, token), CHAT, client.phone());

        assertThat(link.path("alreadyLinked").asBoolean()).isFalse();
        assertThat(link.path("url").asText()).contains("?start=acc_");
    }

    @Test
    @DisplayName("website tokens never push out a settings token, and the other way round")
    void should_keepFivePerPlace_when_bothPlacesIssue() {
        var client = data.client();
        var booking = data.booking(client);
        accountLinks.issueForSettings(client.id()).orElseThrow();
        for (int i = 0; i < 6; i++) {
            clock.advance(Duration.ofSeconds(1));
            issueRaw(booking);
        }
        assertThat(placeTokens(client.id(), true)).isEqualTo(1);
        assertThat(placeTokens(client.id(), false)).isEqualTo(5);

        for (int i = 0; i < 6; i++) {
            clock.advance(Duration.ofSeconds(1));
            accountLinks.issueForSettings(client.id()).orElseThrow();
        }

        assertThat(placeTokens(client.id(), true)).isEqualTo(5);
        assertThat(placeTokens(client.id(), false)).isEqualTo(5);
    }

    private int placeTokens(UUID userId, boolean settings) {
        return data.count("SELECT count(*) FROM telegram_account_link_tokens WHERE user_id = ? "
                + "AND (booking_id IS NULL) = ?", userId, settings);
    }

    @Test
    @DisplayName("DELETE twice: 204 both times, one message with the exact text; guest link stays, old startToken 404")
    void should_tellTheChatOnce_when_switchedOffTwice() throws Exception {
        var client = signedInClient();
        var booking = data.booking(client);
        String startToken = issueRaw(booking);
        accountLinks.claim(startToken, CHAT);
        share(client, CHAT);
        jdbcTemplate.update("INSERT INTO telegram_links (id, phone_hash, chat_id, status, linked_at, "
                        + "status_changed_at) VALUES (?, ?, ?, 'ACTIVE', NOW(), NOW())",
                UUID.randomUUID(), phoneHasher.hash(client.phone()).hash(), CHAT);
        jdbcTemplate.update("INSERT INTO telegram_account_link_tokens (token_hash, user_id, expires_at, "
                + "claimed_chat_id, claimed_at, question_phone_hash, question_phone_proved_at) "
                + "VALUES (?, ?, NOW() + interval '7 days', ?, NOW(), ?, NOW())",
                new byte[32], client.id(), OTHER_CHAT, new byte[32]);
        String statusBody = "{\"cancelToken\":\"" + booking.cancelToken() + "\",\"startToken\":\"" + startToken + "\"}";
        assertThat(guestStatus(statusBody).getStatusCode()).isEqualTo(HttpStatus.OK);
        String token = clientToken(client);
        clearInvocations(telegram);

        assertThat(send(HttpMethod.DELETE, PATH, token).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        ResponseEntity<String> second = send(HttpMethod.DELETE, PATH, token);

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(second.getHeaders().getCacheControl()).isEqualTo("no-store");
        verify(telegram).sendWaiting(CHAT, OFF_MESSAGE);
        assertThat(data.links(client.id())).isZero();
        assertThat(data.tokens(client.id())).isZero();
        assertThat(data.count("SELECT count(*) FROM telegram_links WHERE chat_id = ?", CHAT)).isEqualTo(1);
        assertThat(guestStatus(statusBody).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    private ResponseEntity<String> guestStatus(String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restTemplate.exchange("/api/v1/book/telegram/status", HttpMethod.POST,
                new HttpEntity<>(body, headers), String.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("DELETE with a blocked or no link: 204 and no message")
    void should_stayQuiet_when_blockedOrNeverLinked(boolean blocked) throws Exception {
        var client = signedInClient();
        if (blocked) {
            connect(client, data.booking(client), CHAT);
            accountLinks.markBlocked(CHAT);
            clearInvocations(telegram);
        }

        assertThat(send(HttpMethod.DELETE, PATH, clientToken(client)).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);

        assertThat(data.links(client.id())).isZero();
        verifyNoInteractions(telegram);
    }

    @Test
    @DisplayName("a failed send, or a full executor, still answers 204")
    void should_return204_when_theMessageCannotGoOut() throws Exception {
        Account me = account("CLIENT", true);
        insertLink(me, CHAT);
        doThrow(new IllegalStateException("down")).when(telegram).sendWaiting(anyLong(), anyString());

        assertThat(send(HttpMethod.DELETE, PATH, me.token()).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        TaskExecutor full = task -> {
            throw new RejectedExecutionException("full");
        };
        var refusing = new AccountBookingDetailsSender(null, null, null, org.mockito.Mockito.mock(TelegramMessenger.class),
                telegramProperties, null, full, null);
        assertThatCode(() -> refusing.sendNotice(CHAT, OFF_MESSAGE)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @CsvSource({"DELETE, /users/me/telegram", "POST, /users/me/telegram/link-token"})
    @DisplayName("the user row held: 409 without a code after 3 s, nothing changed")
    void should_return409WithoutCode_when_rowBusy(String method, String path) throws Exception {
        Account me = account("CLIENT", true);
        if (method.equals("DELETE")) {
            insertLink(me, CHAT);
        }

        ResponseEntity<String> response = transactions.execute(status -> {
            jdbcTemplate.queryForObject("SELECT id FROM users WHERE id = ? FOR UPDATE", UUID.class, me.id());
            return send(HttpMethod.valueOf(method), path, me.token());
        });

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(objectMapper.readTree(response.getBody()).path("data").isNull()).isTrue();
        assertThat(data.links(me.id())).isEqualTo(method.equals("DELETE") ? 1 : 0);
        assertThat(data.tokens(me.id())).isZero();
    }

    @Nested
    @TestPropertySource(properties = "app.telegram.account.roles=INDEPENDENT_MASTER")
    @DisplayName("role off")
    class RoleOff {

        @Test
        void should_return404Before409_andStillSwitchOff_when_roleOff() throws Exception {
            assertOffCase(true);
        }
    }

    @Nested
    @TestPropertySource(properties = "app.telegram.enabled=false")
    @DisplayName("channel off")
    class ChannelOff {

        @Test
        void should_return404Before409_andStillSwitchOff_when_channelOff() throws Exception {
            assertOffCase(false);
        }
    }

    /** 404 before 409, linked still true, DELETE 204; the chat is told only while the channel is on. */
    private void assertOffCase(boolean channelOn) throws Exception {
        Account unverified = account("CLIENT", false);
        assertThat(send(HttpMethod.POST, LINK_PATH, unverified.token()).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        Account me = account("CLIENT", true);
        insertLink(me, CHAT);

        assertState(me.token(), false, true);
        assertThat(send(HttpMethod.POST, LINK_PATH, me.token()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(send(HttpMethod.DELETE, PATH, me.token()).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(data.links(me.id())).isZero();
        if (!channelOn) {
            verifyNoInteractions(telegram);
        }
    }

    @Nested
    @TestPropertySource(properties = "app.auth.require-verified-phone=true")
    @DisplayName("the global phone gate on")
    class PhoneGateOn {

        @Test
        void should_return409_when_unverifiedClientOrProvider() throws Exception {
            Account client = account("CLIENT", false);
            Account provider = account("SALON_MASTER", false);

            for (Account me : new Account[] {client, provider}) {
                ResponseEntity<String> response = send(HttpMethod.POST, LINK_PATH, me.token());
                assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
                assertThat(response.getBody()).contains("PHONE_NOT_VERIFIED");
            }
            assertThat(send(HttpMethod.DELETE, PATH, client.token()).getStatusCode())
                    .isEqualTo(HttpStatus.NO_CONTENT);
            ResponseEntity<String> off = send(HttpMethod.DELETE, PATH, provider.token());
            assertThat(off.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(off.getBody()).contains("PHONE_NOT_VERIFIED");
        }
    }
}
