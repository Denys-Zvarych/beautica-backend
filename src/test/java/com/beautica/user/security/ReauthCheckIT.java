package com.beautica.user.security;

import com.beautica.auth.social.SocialProvider;
import com.beautica.auth.social.dto.ReauthTokenDto;
import com.beautica.auth.social.AbstractAppleIT;
import com.beautica.auth.social.SocialProviderGate;
import com.beautica.auth.social.support.OidcTokenFixture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.reset;

@DisplayName("ReauthCheck — password or fresh provider token proves the caller (B672, D8)")
class ReauthCheckIT extends AbstractAppleIT {

    @Autowired
    private ReauthCheck reauthCheck;

    @MockitoSpyBean
    private SocialProviderGate gate;

    @AfterEach
    void flagBackOn() {
        reset(gate);
    }

    private UUID linked(String sub, String password) {
        UUID id = seedAccount("CLIENT", null, false, newPhone(), password);
        linkIdentity(id, sub, "a@example.com");
        return id;
    }

    private static ReauthTokenDto google(String token) {
        return new ReauthTokenDto(SocialProvider.GOOGLE, token);
    }

    @Test
    @DisplayName("a fresh token of an identity linked to the account is accepted for a no-password account, once")
    void should_accept_freshLinkedToken_once() {
        String sub = "g-" + UUID.randomUUID();
        UUID id = linked(sub, null);
        String token = googleToken(sub).rs256();

        ReauthCheck.Result first = reauthCheck.verify(id, null, null, google(token));
        ReauthCheck.Result replay = reauthCheck.verify(id, null, null, google(token));

        assertThat(first).isEqualTo(ReauthCheck.Result.OK);
        assertThat(replay).isEqualTo(ReauthCheck.Result.REAUTH_INVALID);
    }

    @Test
    @DisplayName("a token of an identity linked to ANOTHER account is refused")
    void should_refuse_tokenOfOtherAccount() {
        String sub = "g-" + UUID.randomUUID();
        linked(sub, null);
        UUID other = seedAccount("CLIENT", null, false, newPhone(), null);

        ReauthCheck.Result result = reauthCheck.verify(other, null, null, google(googleToken(sub).rs256()));

        assertThat(result).isEqualTo(ReauthCheck.Result.REAUTH_INVALID);
    }

    @Test
    @DisplayName("a token older than the 5-minute re-auth window is refused")
    void should_refuse_staleToken() {
        String sub = "g-" + UUID.randomUUID();
        UUID id = linked(sub, null);
        long now = clock.instant().getEpochSecond();
        String stale = googleToken(sub).claim("iat", now - 6 * 60).claim("exp", now + 600).rs256();

        assertThat(reauthCheck.verify(id, null, null, google(stale))).isEqualTo(ReauthCheck.Result.REAUTH_INVALID);
    }

    @Test
    @DisplayName("a forged token is refused")
    void should_refuse_forgedToken() {
        String sub = "g-" + UUID.randomUUID();
        UUID id = linked(sub, null);

        assertThat(reauthCheck.verify(id, null, null, google(googleToken(sub).rs256ByForeignKey())))
                .isEqualTo(ReauthCheck.Result.REAUTH_INVALID);
    }

    @Test
    @DisplayName("a no-password account sending nothing fails closed as REAUTH_INVALID")
    void should_failClosed_when_noPasswordAndNoProof() {
        UUID id = linked("g-" + UUID.randomUUID(), null);

        assertThat(reauthCheck.verify(id, null, null, null)).isEqualTo(ReauthCheck.Result.REAUTH_INVALID);
        assertThat(reauthCheck.verify(id, null, "", null)).isEqualTo(ReauthCheck.Result.REAUTH_INVALID);
    }

    @Test
    @DisplayName("an account with a password: right password OK, wrong PASSWORD_INVALID")
    void should_checkPassword_forPasswordAccount() {
        UUID id = seedAccount("CLIENT", null, false, newPhone(), FIXTURE_PASSWORD);
        String hash = jdbcTemplate.queryForObject("SELECT password_hash FROM users WHERE id = ?", String.class, id);

        assertThat(reauthCheck.verify(id, hash, FIXTURE_PASSWORD, null)).isEqualTo(ReauthCheck.Result.OK);
        assertThat(reauthCheck.verify(id, hash, "Wrong!Passw0rd#", null))
                .isEqualTo(ReauthCheck.Result.PASSWORD_INVALID);
    }

    // ── Apple (B674, ruling X5d): the Apple verifier, replay kind APPLE_ID_TOKEN ───────────────────────────────

    private static ReauthTokenDto apple(String token) {
        return new ReauthTokenDto(SocialProvider.APPLE, token);
    }

    private UUID appleLinked(String sub) {
        UUID id = seedAccount("CLIENT", null, false, newPhone(), null);
        linkAppleIdentity(id, sub, "a-" + UUID.randomUUID() + "@privaterelay.appleid.com");
        return id;
    }

    private String appleTokenIssuedSecondsAgo(String sub, long secondsAgo) {
        long now = clock.instant().getEpochSecond();
        return OidcTokenFixture.apple(clock.instant()).claim("sub", sub).claim("iat", now - secondsAgo)
                .claim("exp", now + 600).claim("jti", UUID.randomUUID().toString()).rs256();
    }

    @Test
    @DisplayName("Apple: a fresh token of an identity linked to the account is accepted for a no-password account")
    void should_acceptAppleToken_when_freshAndLinked() {
        String sub = "apple-" + UUID.randomUUID();
        UUID id = appleLinked(sub);

        ReauthCheck.Result result = reauthCheck.verify(id, null, null, apple(appleTokenIssuedSecondsAgo(sub, 0)));

        assertThat(result).isEqualTo(ReauthCheck.Result.OK);
        assertThat(count("SELECT count(*) FROM auth_replay_guard WHERE kind = 'APPLE_ID_TOKEN'")).isOne();
    }

    @Test
    @DisplayName("Apple: 4:59 old is accepted, 5:01 old is REAUTH_INVALID (5-minute window)")
    void should_applyFiveMinuteWindow_when_appleToken() {
        String sub = "apple-" + UUID.randomUUID();
        UUID id = appleLinked(sub);

        ReauthCheck.Result stale = reauthCheck.verify(id, null, null, apple(appleTokenIssuedSecondsAgo(sub, 5 * 60 + 1)));
        ReauthCheck.Result edge = reauthCheck.verify(id, null, null, apple(appleTokenIssuedSecondsAgo(sub, 4 * 60 + 59)));

        assertThat(stale).isEqualTo(ReauthCheck.Result.REAUTH_INVALID);
        assertThat(edge).isEqualTo(ReauthCheck.Result.OK);
    }

    @Test
    @DisplayName("Apple: a token whose sub is linked to ANOTHER account is REAUTH_INVALID and is not remembered")
    void should_refuseAppleToken_when_subBelongsToAnotherAccount() {
        String sub = "apple-" + UUID.randomUUID();
        appleLinked(sub);
        UUID other = seedAccount("CLIENT", null, false, newPhone(), null);

        ReauthCheck.Result result = reauthCheck.verify(other, null, null, apple(appleTokenIssuedSecondsAgo(sub, 0)));

        assertThat(result).isEqualTo(ReauthCheck.Result.REAUTH_INVALID);
        assertThat(count("SELECT count(*) FROM auth_replay_guard WHERE kind = 'APPLE_ID_TOKEN'")).isZero();
    }

    @Test
    @DisplayName("Apple: a token whose sub is not linked at all is REAUTH_INVALID")
    void should_refuseAppleToken_when_subNotLinked() {
        UUID id = appleLinked("apple-" + UUID.randomUUID());

        ReauthCheck.Result result = reauthCheck.verify(id, null, null,
                apple(appleTokenIssuedSecondsAgo("apple-" + UUID.randomUUID(), 0)));

        assertThat(result).isEqualTo(ReauthCheck.Result.REAUTH_INVALID);
    }

    @Test
    @DisplayName("Apple: a reused token is REAUTH_INVALID the second time")
    void should_refuseAppleToken_when_reused() {
        String sub = "apple-" + UUID.randomUUID();
        UUID id = appleLinked(sub);
        String token = appleTokenIssuedSecondsAgo(sub, 0);

        ReauthCheck.Result first = reauthCheck.verify(id, null, null, apple(token));
        ReauthCheck.Result replay = reauthCheck.verify(id, null, null, apple(token));

        assertThat(first).isEqualTo(ReauthCheck.Result.OK);
        assertThat(replay).isEqualTo(ReauthCheck.Result.REAUTH_INVALID);
    }

    @Test
    @DisplayName("Apple: a forged signature and a foreign audience are REAUTH_INVALID")
    void should_refuseAppleToken_when_forgedOrWrongAudience() {
        String sub = "apple-" + UUID.randomUUID();
        UUID id = appleLinked(sub);
        OidcTokenFixture.Builder forged = OidcTokenFixture.apple(clock.instant()).claim("sub", sub);
        OidcTokenFixture.Builder foreignAud = OidcTokenFixture.apple(clock.instant()).claim("sub", sub)
                .claim("aud", "com.other.app");

        assertThat(reauthCheck.verify(id, null, null, apple(forged.rs256ByForeignKey())))
                .isEqualTo(ReauthCheck.Result.REAUTH_INVALID);
        assertThat(reauthCheck.verify(id, null, null, apple(foreignAud.rs256())))
                .isEqualTo(ReauthCheck.Result.REAUTH_INVALID);
    }

    @Test
    @DisplayName("Apple: with the Apple flag OFF a fresh linked token is still accepted (AUTH-119: re-auth is not a sign-in path)")
    void should_acceptAppleToken_when_flagOff() {
        String sub = "apple-" + UUID.randomUUID();
        UUID id = appleLinked(sub);
        doReturn(false).when(gate).isEnabled(SocialProvider.APPLE);

        ReauthCheck.Result result = reauthCheck.verify(id, null, null, apple(appleTokenIssuedSecondsAgo(sub, 0)));

        assertThat(result).isEqualTo(ReauthCheck.Result.OK);
    }

    // ── HTTP level: /users/me/phone/otp/verify and /users/me/email/verify (D8, AUTH-108, AUTH-D19) ─────────────────

    private static final String PHONE_SEND_URL = "/api/v1/users/me/phone/otp/send";
    private static final String PHONE_VERIFY_URL = "/api/v1/users/me/phone/otp/verify";
    private static final String EMAIL_REQUEST_URL = "/api/v1/users/me/email/request-code";
    private static final String EMAIL_VERIFY_URL = "/api/v1/users/me/email/verify";
    private static final String WRONG_PASSWORD = "Wrong!Passw0rd#";

    /** A signed-in account: id, its Google {@code sub}, current phone and a bearer token. */
    private record Account(UUID id, String sub, String phone, String access) {
    }

    private String tokenIssuedSecondsAgo(String sub, long secondsAgo) {
        long now = clock.instant().getEpochSecond();
        return googleToken(sub).claim("iat", now - secondsAgo).claim("exp", now + 600)
                .claim("nonce", UUID.randomUUID().toString()).rs256();
    }

    /** A no-password account with a verified phone and a linked Google identity, signed in through Google. */
    private Account noPasswordAccount() {
        String sub = "g-" + UUID.randomUUID();
        String phone = newPhone();
        UUID id = seedAccount("CLIENT", null, false, phone, null);
        linkIdentity(id, sub, "a@example.com");
        String access = data(googleSignIn(freshToken(sub))).at("/auth/accessToken").asText();
        return new Account(id, sub, phone, access);
    }

    /** A password account (signed in with the password) that also has a Google identity linked. */
    private Account passwordAccountWithGoogle() {
        String sub = "g-" + UUID.randomUUID();
        String phone = newPhone();
        UUID id = seedAccount("CLIENT", null, false, phone, FIXTURE_PASSWORD);
        linkIdentity(id, sub, "a@example.com");
        return new Account(id, sub, phone, accessToken(phone));
    }

    private static Map<String, Object> reauth(String token) {
        return Map.of("provider", "GOOGLE", "token", token);
    }

    private String sendPhoneCode(Account account, String newPhone) {
        assertThat(postAs(account.access(), PHONE_SEND_URL, Map.of("phone", newPhone)).getStatusCode().value())
                .isEqualTo(200);
        return lastCodeSentTo(newPhone);
    }

    private ResponseEntity<String> verifyPhone(Account account, String newPhone, String code, Map<String, Object> proof) {
        Map<String, Object> body = new java.util.HashMap<>(Map.of("phone", newPhone, "code", code));
        body.putAll(proof);
        return postAs(account.access(), PHONE_VERIFY_URL, body);
    }

    private String phoneOf(UUID id) {
        return jdbcTemplate.queryForObject("SELECT phone_number FROM users WHERE id = ?", String.class, id);
    }

    private static String errorCodeOf(ResponseEntity<String> response, com.fasterxml.jackson.databind.ObjectMapper om) {
        try {
            return om.readTree(response.getBody()).at("/data/code").asText();
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("HTTP: a token issued 4:59 ago changes the phone of a no-password account (200)")
    void should_changePhone_when_tokenIsFourFiftyNineOld() {
        Account account = noPasswordAccount();
        String newPhone = newPhone();
        String code = sendPhoneCode(account, newPhone);

        ResponseEntity<String> response = verifyPhone(account, newPhone, code,
                Map.of("reauthToken", reauth(tokenIssuedSecondsAgo(account.sub(), 299))));

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
        assertThat(phoneOf(account.id())).isEqualTo(newPhone);
    }

    @Test
    @DisplayName("HTTP: a token issued 5:01 ago is 400 REAUTH_INVALID and the phone does not change")
    void should_return400ReauthInvalid_when_tokenIsFiveOhOneOld() {
        Account account = noPasswordAccount();
        String newPhone = newPhone();
        String code = sendPhoneCode(account, newPhone);

        ResponseEntity<String> response = verifyPhone(account, newPhone, code,
                Map.of("reauthToken", reauth(tokenIssuedSecondsAgo(account.sub(), 301))));

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(errorCodeOf(response, objectMapper)).isEqualTo("REAUTH_INVALID");
        assertThat(phoneOf(account.id())).isEqualTo(account.phone());
    }

    @Test
    @DisplayName("HTTP: a token of a provider the account has NOT linked, or the sub of another account, is 400 REAUTH_INVALID")
    void should_return400ReauthInvalid_when_providerNotLinkedToAccount() {
        Account account = passwordAccountWithGoogle();
        jdbcTemplate.update("DELETE FROM user_identity WHERE user_id = ?", account.id());
        jdbcTemplate.update("UPDATE users SET password_hash = NULL WHERE id = ?", account.id());
        String otherSub = "g-" + UUID.randomUUID();
        linkIdentity(seedAccount("CLIENT", null, false, newPhone(), null), otherSub, "b@example.com");
        String newPhone = newPhone();
        String code = sendPhoneCode(account, newPhone);

        ResponseEntity<String> unlinked = verifyPhone(account, newPhone, code,
                Map.of("reauthToken", reauth(freshToken("g-" + UUID.randomUUID()))));
        ResponseEntity<String> foreign = verifyPhone(account, newPhone, code,
                Map.of("reauthToken", reauth(freshToken(otherSub))));

        assertThat(unlinked.getStatusCode().value()).isEqualTo(400);
        assertThat(errorCodeOf(unlinked, objectMapper)).isEqualTo("REAUTH_INVALID");
        assertThat(errorCodeOf(foreign, objectMapper)).isEqualTo("REAUTH_INVALID");
        assertThat(phoneOf(account.id())).isEqualTo(account.phone());
    }

    @Test
    @DisplayName("HTTP: a bad token counts as a failed try on the code like a wrong password; after 5 the code is gone (AUTH-D19)")
    void should_countFailedAttemptAndBurnCode_when_badTokensSentFiveTimes() {
        Account account = noPasswordAccount();
        String newPhone = newPhone();
        String code = sendPhoneCode(account, newPhone);

        ResponseEntity<String> first = verifyPhone(account, newPhone, code,
                Map.of("reauthToken", reauth(tokenIssuedSecondsAgo(account.sub(), 400))));
        int afterOne = count("SELECT attempts FROM phone_otps WHERE phone = ?", newPhone);
        for (int i = 1; i < 5; i++) {
            verifyPhone(account, newPhone, code, Map.of("reauthToken", reauth(tokenIssuedSecondsAgo(account.sub(), 400))));
        }
        ResponseEntity<String> sixth = verifyPhone(account, newPhone, code,
                Map.of("reauthToken", reauth(freshToken(account.sub()))));

        assertThat(errorCodeOf(first, objectMapper)).isEqualTo("REAUTH_INVALID");
        assertThat(afterOne).isEqualTo(1);
        assertThat(sixth.getStatusCode().value()).isEqualTo(400);
        assertThat(errorCodeOf(sixth, objectMapper)).as("a valid token cannot revive a burnt code").isEqualTo("INVALID_CODE");
        assertThat(phoneOf(account.id())).isEqualTo(account.phone());
    }

    @Test
    @DisplayName("HTTP: a password account sending only a reauthToken is 400 CURRENT_PASSWORD_INVALID (a provider token never replaces a password)")
    void should_return400CurrentPasswordInvalid_when_passwordAccountSendsOnlyToken() {
        Account account = passwordAccountWithGoogle();
        String newPhone = newPhone();
        String code = sendPhoneCode(account, newPhone);

        ResponseEntity<String> response = verifyPhone(account, newPhone, code,
                Map.of("reauthToken", reauth(freshToken(account.sub()))));

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(errorCodeOf(response, objectMapper)).isEqualTo("CURRENT_PASSWORD_INVALID");
        assertThat(phoneOf(account.id())).isEqualTo(account.phone());
    }

    @Test
    @DisplayName("HTTP: a password account sending both uses the password path: right password wins over a junk token, wrong password loses despite a valid one")
    void should_usePasswordPath_when_passwordAccountSendsBoth() {
        Account account = passwordAccountWithGoogle();
        String wrongPhone = newPhone();
        String wrongCode = sendPhoneCode(account, wrongPhone);
        ResponseEntity<String> wrongPassword = verifyPhone(account, wrongPhone, wrongCode,
                Map.of("currentPassword", WRONG_PASSWORD, "reauthToken", reauth(freshToken(account.sub()))));
        String rightPhone = newPhone();
        String rightCode = sendPhoneCode(account, rightPhone);

        ResponseEntity<String> rightPassword = verifyPhone(account, rightPhone, rightCode,
                Map.of("currentPassword", FIXTURE_PASSWORD, "reauthToken", reauth("not-a-jwt")));

        assertThat(errorCodeOf(wrongPassword, objectMapper)).isEqualTo("CURRENT_PASSWORD_INVALID");
        assertThat(rightPassword.getStatusCode().value()).as(rightPassword.getBody()).isEqualTo(200);
        assertThat(phoneOf(account.id())).isEqualTo(rightPhone);
    }

    @Test
    @DisplayName("HTTP: one token cannot prove two endpoints: after a phone change it is 400 REAUTH_INVALID on /email/verify")
    void should_refuseToken_when_reusedAcrossPhoneAndEmailEndpoints() {
        Account account = noPasswordAccount();
        String newPhone = newPhone();
        String phoneCode = sendPhoneCode(account, newPhone);
        String email = newEmail();
        assertThat(postAs(account.access(), EMAIL_REQUEST_URL, Map.of("email", email)).getStatusCode().value())
                .isEqualTo(200);
        String emailCode = mailedCodeTo(email);
        String token = freshToken(account.sub());
        assertThat(verifyPhone(account, newPhone, phoneCode, Map.of("reauthToken", reauth(token)))
                .getStatusCode().value()).isEqualTo(200);

        ResponseEntity<String> reused = postAs(account.access(), EMAIL_VERIFY_URL,
                Map.of("email", email, "code", emailCode, "reauthToken", reauth(token)));

        assertThat(reused.getStatusCode().value()).isEqualTo(400);
        assertThat(errorCodeOf(reused, objectMapper)).isEqualTo("REAUTH_INVALID");
        assertThat(count("SELECT count(*) FROM users WHERE id = ? AND email IS NOT NULL", account.id())).isZero();
    }

    @Test
    @DisplayName("HTTP: /email/verify with a fresh token on a no-password account confirms the email (200); a stale token is 400 REAUTH_INVALID")
    void should_confirmEmail_when_freshToken_andRefuseStale() {
        Account account = noPasswordAccount();
        String email = newEmail();
        assertThat(postAs(account.access(), EMAIL_REQUEST_URL, Map.of("email", email)).getStatusCode().value())
                .isEqualTo(200);
        String code = mailedCodeTo(email);

        ResponseEntity<String> stale = postAs(account.access(), EMAIL_VERIFY_URL, Map.of("email", email, "code", code,
                "reauthToken", reauth(tokenIssuedSecondsAgo(account.sub(), 301))));
        ResponseEntity<String> fresh = postAs(account.access(), EMAIL_VERIFY_URL, Map.of("email", email, "code", code,
                "reauthToken", reauth(freshToken(account.sub()))));

        assertThat(stale.getStatusCode().value()).isEqualTo(400);
        assertThat(errorCodeOf(stale, objectMapper)).isEqualTo("REAUTH_INVALID");
        assertThat(fresh.getStatusCode().value()).as(fresh.getBody()).isEqualTo(200);
        assertThat(count("SELECT count(*) FROM users WHERE id = ? AND email = ? AND email_verified", account.id(),
                email)).isOne();
    }

    @Test
    @DisplayName("HTTP race: two first-add verifies of a no-password account, each with its own valid token, never 500; the JWKS is not fetched while they run")
    void should_neverReturn500_when_firstAddRacesWithValidTokens() throws Exception {
        String sub = "g-" + UUID.randomUUID();
        UUID id = seedAccount("CLIENT", "race-" + UUID.randomUUID() + "@example.com", true, null, null);
        linkIdentity(id, sub, "a@example.com");
        Account account = new Account(id, sub, null, data(googleSignIn(freshToken(sub))).at("/auth/accessToken").asText());
        String phoneA = newPhone();
        String phoneB = newPhone();
        String codeA = sendPhoneCode(account, phoneA);
        String codeB = sendPhoneCode(account, phoneB);
        String tokenA = freshToken(sub);
        String tokenB = freshToken(sub);
        int jwksBefore = JWKS.requestCount();
        List<Callable<ResponseEntity<String>>> calls = new ArrayList<>();
        calls.add(() -> verifyPhone(account, phoneA, codeA, Map.of("reauthToken", reauth(tokenA))));
        calls.add(() -> verifyPhone(account, phoneB, codeB, Map.of("reauthToken", reauth(tokenB))));

        List<ResponseEntity<String>> out = together(calls);

        assertThat(out).extracting(r -> r.getStatusCode().value()).doesNotContain(500).contains(200);
        assertThat(out).filteredOn(r -> r.getStatusCode().value() == 400)
                .extracting(r -> errorCodeOf(r, objectMapper)).isSubsetOf("INVALID_CODE", "REAUTH_INVALID");
        assertThat(phoneOf(id)).isIn(phoneA, phoneB);
        assertThat(JWKS.requestCount()).as("both tokens verified against the warm key cache, no refetch").isEqualTo(jwksBefore);
    }

    // ── B682: REAUTH rejections are counted with their reason ───────────────

    @org.springframework.beans.factory.annotation.Autowired
    private io.micrometer.core.instrument.MeterRegistry meterRegistry;

    private double rejected(String reason) {
        var counter = meterRegistry.find("social.token.rejected").tags("reason", reason, "route", "REAUTH").counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    @org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
    @DisplayName("stale is IAT_STALE, replayed REPLAY, unlinked sub SUBJECT_NOT_LINKED; a valid one counts nothing")
    void should_countReason_when_reauthRefused(org.springframework.boot.test.system.CapturedOutput output) {
        String sub = "g-" + UUID.randomUUID();
        UUID id = linked(sub, null);
        double stale = rejected("IAT_STALE");
        double replay = rejected("REPLAY");
        double unlinked = rejected("SUBJECT_NOT_LINKED");
        long now = clock.instant().getEpochSecond();
        String staleToken = googleToken(sub).claim("iat", now - 6 * 60).claim("exp", now + 600).rs256();
        String valid = googleToken(sub).claim("nonce", "n1").rs256();

        reauthCheck.verify(id, null, null, google(staleToken));
        assertThat(rejected("IAT_STALE") - stale).isEqualTo(1);
        String out = output.getAll();
        assertThat(out.lines().filter(l -> l.contains("social_token_rejected")))
                .singleElement().satisfies(line -> assertThat(line)
                        .endsWith("social_token_rejected reason=IAT_STALE route=REAUTH")
                        .doesNotContain(sub).doesNotContain(staleToken));
        assertThat(reauthCheck.verify(id, null, null, google(valid))).isEqualTo(ReauthCheck.Result.OK);
        assertThat(rejected("REPLAY") - replay).isZero();
        reauthCheck.verify(id, null, null, google(valid));
        reauthCheck.verify(id, null, null, google(googleToken("g-other-" + UUID.randomUUID()).rs256()));

        assertThat(rejected("REPLAY") - replay).isEqualTo(1);
        assertThat(rejected("SUBJECT_NOT_LINKED") - unlinked).isEqualTo(1);
    }

    // ── B687 (B-Q4, AUTH-120): Apple step-up while Apple's keys are unreachable ───────────────

    @Test
    @DisplayName("Apple step-up with unreachable keys is 503 + Retry-After; the identity, sessions and replay guard are untouched")
    void should_return503AndConsumeNothing_when_appleStepUpDuringKeyOutage() {
        var account = googleAndAppleAccount();
        String appleSub = jdbcTemplate.queryForObject("SELECT subject FROM user_identity WHERE user_id = ? "
                + "AND provider = 'APPLE'", String.class, account.id());
        String proof = appleTokenIssuedSecondsAgo(appleSub, 0);
        int replayRows = count("SELECT count(*) FROM auth_replay_guard");
        int sessions = refreshTokenRows(account.id());
        APPLE.jwksFails();

        ResponseEntity<String> response = unlink(account.accessToken(), "GOOGLE", null,
                Map.of("provider", "APPLE", "token", proof));

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(503);
        assertThat(errorCode(json(response))).isEqualTo("SOCIAL_PROVIDER_UNAVAILABLE");
        assertThat(response.getHeaders().getFirst("Retry-After")).isNotBlank();
        assertThat(identityCount(account.id())).isEqualTo(2);
        assertThat(refreshTokenRows(account.id())).isEqualTo(sessions);
        assertThat(count("SELECT count(*) FROM auth_replay_guard")).isEqualTo(replayRows);
    }
}
