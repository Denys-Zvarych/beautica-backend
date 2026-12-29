package com.beautica.auth.social;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.ResponseEntity;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("POST /auth/apple/notifications — server-to-server events (B674, D8, AUTH-110, AUTH-D34, R-BQ27)")
class AppleNotificationIT extends AbstractAppleIT {

    private static String sub() {
        return "apple-" + UUID.randomUUID();
    }

    private int notices(UUID userId) {
        return count("SELECT count(*) FROM in_app_notification WHERE recipient_user_id = ? "
                + "AND type = 'SECURITY_IDENTITY_UNLINKED'", userId);
    }

    private ResponseEntity<String> assertOk(ResponseEntity<String> response) {
        assertThat(response.getStatusCode().value()).as("body: %s", response.getBody()).isEqualTo(200);
        return response;
    }

    private void assertBadPayload(ResponseEntity<String> response) {
        assertThat(response.getStatusCode().value()).as("body: %s", response.getBody()).isEqualTo(400);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"consent-revoked", "account-delete", "account-deleted"})
    @DisplayName("a revoking event removes the identity, ends every session, keeps the account and records the notice")
    void should_unlinkAndEndSessionsAndKeepAccount_when_revokingEvent(String type) {
        String sub = sub();
        Account account = passwordAppleAccount(sub, CLIENT_ID, REFRESH_TOKEN);
        assertThat(list(account.accessToken()).getStatusCode().value()).as("session valid before").isEqualTo(200);
        assertThat(refreshTokenRows(account.id())).isOne();
        clock.advance(Duration.ofSeconds(5));

        assertOk(notify(notification(type, sub).rs256()));

        assertThat(identityCount(account.id())).as("Apple identity gone").isZero();
        assertThat(refreshTokenRows(account.id())).as("refresh tokens gone").isZero();
        assertThat(list(account.accessToken()).getStatusCode().value()).as("access token issued before the event").isEqualTo(401);
        assertThat(count("SELECT count(*) FROM users WHERE id = ?", account.id())).as("the account stays").isOne();
        assertThat(notices(account.id())).isOne();
        assertThat(queueSize()).as("Apple already revoked the token, nothing is queued").isZero();
        assertThat(APPLE.revokeCount()).isZero();
    }

    @Test
    @DisplayName("the same event (with a jti) delivered four times in parallel is processed once: one notice, one dedupe row")
    void should_processOnce_when_sameEventDeliveredInParallel() throws Exception {
        String sub = sub();
        Account account = passwordAppleAccount(sub, CLIENT_ID, REFRESH_TOKEN);
        String jwt = notification("consent-revoked", sub).claim("jti", UUID.randomUUID().toString()).rs256();
        List<Callable<ResponseEntity<String>>> calls = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            calls.add(() -> notify(jwt));
        }

        List<ResponseEntity<String>> responses = together(calls);

        assertThat(responses).allSatisfy(r -> assertThat(r.getStatusCode().value()).isEqualTo(200));
        assertThat(identityCount(account.id())).isZero();
        assertThat(notices(account.id())).isOne();
        assertThat(count("SELECT count(*) FROM auth_replay_guard WHERE kind = 'APPLE_EVENT'")).isOne();
    }

    @Test
    @DisplayName("without a jti the dedupe key is sha256(sub|type|event_time): a repeat is ignored, one notice")
    void should_dedupeByHash_when_noJti() {
        String sub = sub();
        Account account = passwordAppleAccount(sub, CLIENT_ID, REFRESH_TOKEN);
        String jwt = notification("consent-revoked", sub).rs256();

        assertOk(notify(jwt));
        linkAppleIdentityWithToken(account.id(), sub, CLIENT_ID, REFRESH_TOKEN);
        assertOk(notify(jwt));

        assertThat(identityCount(account.id())).as("the duplicate did nothing: the re-linked identity stays").isOne();
        assertThat(notices(account.id())).isOne();
    }

    @Test
    @DisplayName("email-disabled sets the relay flag, email-enabled clears it")
    void should_toggleRelayFlag_when_emailEvents() {
        String sub = sub();
        Account account = passwordAppleAccount(sub, CLIENT_ID, REFRESH_TOKEN);

        assertOk(notify(notification("email-disabled", sub).claim("jti", "j1").rs256()));
        Object disabled = jdbcTemplate.queryForObject("SELECT email_relay_disabled FROM user_identity WHERE subject = ?",
                Object.class, sub);
        clock.advance(java.time.Duration.ofSeconds(1)); // B689 (D10): a relay event must be later than the last one
        assertOk(notify(notification("email-enabled", sub).claim("jti", "j2").rs256()));
        Object enabled = jdbcTemplate.queryForObject("SELECT email_relay_disabled FROM user_identity WHERE subject = ?",
                Object.class, sub);

        assertThat(disabled).isEqualTo(true);
        assertThat(enabled).isEqualTo(false);
        assertThat(identityCount(account.id())).as("an email event never unlinks").isOne();
        assertThat(refreshTokenRows(account.id())).isOne();
    }

    @Test
    @DisplayName("an unknown sub is 200 and changes nothing")
    void should_return200AndChangeNothing_when_unknownSub() {
        Account account = passwordAppleAccount(sub(), CLIENT_ID, REFRESH_TOKEN);

        assertOk(notify(notification("consent-revoked", "no-such-sub").rs256()));

        assertThat(identityCount(account.id())).isOne();
        assertThat(notices(account.id())).isZero();
    }

    @Test
    @DisplayName("DV3: an event without a sub is 200 and changes nothing")
    void should_return200AndChangeNothing_when_eventHasNoSub() {
        Account account = passwordAppleAccount(sub(), CLIENT_ID, REFRESH_TOKEN);

        assertOk(notify(notification("consent-revoked", null).rs256()));

        assertThat(identityCount(account.id())).isOne();
    }

    @Test
    @DisplayName("an unknown type of a known sub is 200 and changes nothing")
    void should_return200AndChangeNothing_when_unknownType() {
        String sub = sub();
        Account account = passwordAppleAccount(sub, CLIENT_ID, REFRESH_TOKEN);

        assertOk(notify(notification("something-new", sub).rs256()));

        assertThat(identityCount(account.id())).isOne();
        assertThat(refreshTokenRows(account.id())).isOne();
        assertThat(notices(account.id())).isZero();
    }

    // ── 400s: nothing changes ───────────────────────────────────────────────

    private void assertUntouched(Account account) {
        assertThat(identityCount(account.id())).isOne();
        assertThat(refreshTokenRows(account.id())).isOne();
        assertThat(count("SELECT count(*) FROM auth_replay_guard WHERE kind = 'APPLE_EVENT'")).isZero();
    }

    @Test
    @DisplayName("a body without payload and a payload that is not a JWT are 400")
    void should_return400_when_bodyMalformed() {
        Account account = passwordAppleAccount(sub(), CLIENT_ID, REFRESH_TOKEN);

        assertBadPayload(post(NOTIFICATIONS_URL, Map.of()));
        assertBadPayload(notify("not-a-jwt"));
        assertBadPayload(notify(notification("consent-revoked", "s").algNone()));

        assertUntouched(account);
    }

    @Test
    @DisplayName("a wrong aud is 400")
    void should_return400_when_audienceWrong() {
        String sub = sub();
        Account account = passwordAppleAccount(sub, CLIENT_ID, REFRESH_TOKEN);

        assertBadPayload(notify(notification("consent-revoked", sub).claim("aud", "com.other.app").rs256()));

        assertUntouched(account);
    }

    @Test
    @DisplayName("a wrong iss is 400")
    void should_return400_when_issuerWrong() {
        String sub = sub();
        Account account = passwordAppleAccount(sub, CLIENT_ID, REFRESH_TOKEN);

        assertBadPayload(notify(notification("consent-revoked", sub).claim("iss", "https://evil.example").rs256()));

        assertUntouched(account);
    }

    @Test
    @DisplayName("an expired token is 400")
    void should_return400_when_tokenExpired() {
        String sub = sub();
        Account account = passwordAppleAccount(sub, CLIENT_ID, REFRESH_TOKEN);
        long now = clock.instant().getEpochSecond();

        assertBadPayload(notify(notification("consent-revoked", sub).claim("iat", now - 7200).claim("exp", now - 3600).rs256()));

        assertUntouched(account);
    }

    @Test
    @DisplayName("iat older than 24 h is 400 even with a valid exp; 23 h is accepted")
    void should_return400_when_iatOlderThan24Hours() {
        String sub = sub();
        Account account = passwordAppleAccount(sub, CLIENT_ID, REFRESH_TOKEN);
        long now = clock.instant().getEpochSecond();

        assertBadPayload(notify(notification("consent-revoked", sub).claim("iat", now - 25 * 3600).claim("exp", now + 3600).rs256()));
        assertUntouched(account);
        assertOk(notify(notification("consent-revoked", sub).claim("iat", now - 23 * 3600).claim("exp", now + 3600).rs256()));

        assertThat(identityCount(account.id())).isZero();
    }

    @Test
    @DisplayName("a bad signature is 400")
    void should_return400_when_signatureBad() {
        String sub = sub();
        Account account = passwordAppleAccount(sub, CLIENT_ID, REFRESH_TOKEN);

        assertBadPayload(notify(notification("consent-revoked", sub).rs256ByForeignKey()));

        assertUntouched(account);
    }

    @Test
    @DisplayName("a verified token without an events claim is 400")
    void should_return400_when_eventsMissing() {
        Account account = passwordAppleAccount(sub(), CLIENT_ID, REFRESH_TOKEN);

        assertBadPayload(notify(notification("consent-revoked", "s").without("events").rs256()));

        assertUntouched(account);
    }

    @Test
    @DisplayName("the 121st call within a minute is 429 (120 per minute per IP)")
    void should_return429_when_121CallsPerMinute() {
        String garbage = "not-a-jwt";
        for (int i = 1; i <= 120; i++) {
            assertThat(notify(garbage).getStatusCode().value()).as("call %d", i).isEqualTo(400);
        }

        ResponseEntity<String> limited = notify(garbage);

        assertThat(limited.getStatusCode().value()).as(limited.getBody()).isEqualTo(429);
    }

    // ── B687: exp is optional for notifications, iat stays bounded ───────────────

    @Test
    @DisplayName("a payload without exp is processed")
    void should_process_when_notificationHasNoExp() {
        String sub = sub();
        Account account = passwordAppleAccount(sub, CLIENT_ID, REFRESH_TOKEN);

        assertOk(notify(notification("consent-revoked", sub).without("exp").rs256()));

        assertThat(identityCount(account.id())).isZero();
    }

    @Test
    @DisplayName("without exp, iat 24 h + 1 s old and iat 61 s in the future are 400")
    void should_return400_when_iatOutOfBoundsWithoutExp() {
        String sub = sub();
        long now = clock.instant().getEpochSecond();

        assertBadPayload(notify(notification("consent-revoked", sub).without("exp").claim("iat", now - 24 * 3600 - 1)
                .rs256()));
        assertBadPayload(notify(notification("consent-revoked", sub).without("exp").claim("iat", now + 61).rs256()));
    }

    @Test
    @DisplayName("an Apple-only account after consent-revoked: no methods, sessions ended, SMS forgot-password sets a password")
    void should_recoverByPassword_when_onlyAppleMethodRevoked() {
        String phone = newPhone();
        UUID userId = seedAccount("CLIENT", null, false, phone, null);
        String sub = sub();
        linkAppleIdentityWithToken(userId, sub, CLIENT_ID, REFRESH_TOKEN);

        assertOk(notify(notification("consent-revoked", sub).rs256()));

        assertThat(identityCount(userId)).isZero();
        assertThat(refreshTokenRows(userId)).isZero();
        assertThat(resetPassword(forgotTicket(phone, phone, false), NEW_PASSWORD).getStatusCode().value())
                .isEqualTo(200);
        assertThat(post(LOGIN_URL, Map.of("identifier", phone, "password", NEW_PASSWORD)).getStatusCode().value())
                .isEqualTo(200);
    }

    @Test
    @DisplayName("Apple keys unavailable: notification is 503 + Retry-After and nothing is consumed (B687, B-Q4)")
    void should_return503_when_appleKeysUnavailableForNotification() {
        String sub = sub();
        Account account = passwordAppleAccount(sub, CLIENT_ID, REFRESH_TOKEN);
        APPLE.jwksFails();

        ResponseEntity<String> response = notify(notification("consent-revoked", sub).rs256());

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getHeaders().getFirst("Retry-After")).isNotBlank();
        assertThat(identityCount(account.id())).isOne();
        assertThat(count("SELECT count(*) FROM auth_replay_guard")).isZero();
    }

    @Test
    @DisplayName("an Apple revoke mails a confirmed email (B687, B-Q11)")
    void should_mailConfirmedEmail_when_consentRevoked() {
        String sub = sub();
        Account account = passwordAppleAccount(sub, CLIENT_ID, REFRESH_TOKEN);

        assertOk(notify(notification("consent-revoked", sub).rs256()));

        org.mockito.Mockito.verify(emailNotificationService, org.mockito.Mockito.timeout(MAIL_WAIT_MS))
                .sendContactChangedEmail(org.mockito.ArgumentMatchers.eq(account.email()),
                        org.mockito.ArgumentMatchers.eq(com.beautica.notification.service.ContactChangeKind.IDENTITY_UNLINKED),
                        org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    @DisplayName("phase 710: an events claim that is not JSON is 400")
    void should_return400_when_eventsClaimIsBrokenJson() {
        Account account = passwordAppleAccount(sub(), CLIENT_ID, REFRESH_TOKEN);

        assertBadPayload(notify(notification("consent-revoked", "s").claim("events", "{not json").rs256()));

        assertUntouched(account);
    }
}
