package com.beautica.auth.social;

import com.beautica.notification.inapp.push.SecurityNoticeExpectedCopy;
import com.beautica.notification.service.ContactChangeKind;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.ResponseEntity;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * B673 (D9, AUTH-118, R-BS1, R-BQ23) — a forgot-password reset KEEPS the linked identities, ends every session, and
 * tells the owner which providers are still linked with a one-tap unlink per provider (in-app only; the email names
 * them and never carries an unlink link). Ruling I1: the in-app actions are resolved when the feed is read.
 *
 * <p>The clock is advanced 5 s after the fixture's sign-in so the reset's {@code tokens_valid_after} stamp is strictly
 * after the old access token's {@code iat}. Mutation (QA, once): drop the stamp in
 * {@code PasswordResetService#resetPassword} and {@link #should_endEverySession_when_forgotReset} goes red.
 */
@DisplayName("forgot-password reset keeps identities, ends sessions, lists providers in the notice (B673, D9, AUTH-118)")
class ForgotPasswordKeepsIdentitiesIT extends AbstractIdentityIT {

    private static final String SMS = "SMS";
    private static final String EMAIL = "EMAIL";

    /** The account after a completed forgot-password reset on {@code channel}. */
    private record Reset(ResetAccount account, ResponseEntity<String> response) {
    }

    private Reset resetThrough(String channel) {
        boolean byEmail = EMAIL.equals(channel);
        ResetAccount account = passwordGoogleAccount(byEmail);
        clock.advance(Duration.ofSeconds(5));
        String ticket = forgotTicket(account.loginIdentifier(), account.phone(), byEmail);
        ResponseEntity<String> response = resetPassword(ticket, NEW_PASSWORD);
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
        return new Reset(account, response);
    }

    private String loginWithNewPassword(ResetAccount account) {
        ResponseEntity<String> login = post(LOGIN_URL, Map.of("identifier", account.loginIdentifier(),
                "password", NEW_PASSWORD));
        assertThat(login.getStatusCode().value()).as(login.getBody()).isEqualTo(200);
        return json(login).at("/data/accessToken").asText();
    }

    @ParameterizedTest(name = "channel {0}")
    @ValueSource(strings = {SMS, EMAIL})
    @DisplayName("the Google identity is still linked after the reset and Google sign-in still signs the account in")
    void should_keepIdentityAndGoogleSignIn_when_forgotReset(String channel) {
        ResetAccount account = resetThrough(channel).account();

        ResponseEntity<String> signIn = googleSignIn(freshToken(account.googleSub()));

        assertThat(identityCount(account.id())).isOne();
        assertThat(data(signIn).at("/outcome").asText()).isEqualTo("SIGNED_IN");
        assertThat(data(signIn).at("/auth/userId").asText()).isEqualTo(account.id().toString());
    }

    @ParameterizedTest(name = "channel {0}")
    @ValueSource(strings = {SMS, EMAIL})
    @DisplayName("every refresh token is gone, the old refresh token is 401 and an access token from before the reset is 401")
    void should_endEverySession_when_forgotReset(String channel) {
        ResetAccount account = resetThrough(channel).account();

        ResponseEntity<String> oldRefresh = post("/api/v1/auth/refresh", Map.of("refreshToken", account.refreshToken()));

        assertThat(refreshTokenRows(account.id())).as("every refresh token revoked").isZero();
        assertThat(oldRefresh.getStatusCode().value()).isEqualTo(401);
        assertThat(me(account.accessToken()).getStatusCode().value())
                .as("tokens_valid_after rejects the pre-reset access token").isEqualTo(401);
    }

    @ParameterizedTest(name = "channel {0}")
    @ValueSource(strings = {SMS, EMAIL})
    @DisplayName("the in-app reset notice carries exactly one unlink action: GOOGLE, masked provider email, /settings/sign-in-methods?unlink=GOOGLE")
    void should_offerOneUnlinkAction_when_resetNoticeRead(String channel) {
        Reset reset = resetThrough(channel);

        JsonNode notice = resetNotice(loginWithNewPassword(reset.account()));

        JsonNode actions = notice.at("/params/unlinkActions");
        assertThat(actions).hasSize(1);
        assertThat(actions.get(0).at("/provider").asText()).isEqualTo("GOOGLE");
        assertThat(actions.get(0).at("/maskedEmail").asText()).isEqualTo(RESET_GOOGLE_EMAIL_MASKED);
        assertThat(actions.get(0).at("/path").asText()).isEqualTo(SecurityNoticeExpectedCopy.unlinkActionPath("GOOGLE"));
        assertThat(notice.toString()).as("the feed row never carries the full provider email")
                .doesNotContain(RESET_GOOGLE_EMAIL);
    }

    @Test
    @DisplayName("SMS channel (no confirmed email): no notice email is sent")
    void should_sendNoEmail_when_accountHasNoConfirmedEmail() {
        resetThrough(SMS);

        verify(emailNotificationService, never()).sendContactChangedEmail(anyString(), eq(ContactChangeKind.PASSWORD), anyString());
    }

    @Test
    @DisplayName("email channel: the notice email lists Google with its masked email and carries no unlink link")
    void should_listProvidersInEmailWithoutActionLink_when_confirmedEmail() {
        ResetAccount account = resetThrough(EMAIL).account();

        ArgumentCaptor<String> providers = ArgumentCaptor.forClass(String.class);
        verify(emailNotificationService, timeout(MAIL_WAIT_MS)).sendContactChangedEmail(eq(account.email()),
                eq(ContactChangeKind.PASSWORD), providers.capture());
        assertThat(providers.getValue())
                .isEqualTo(SecurityNoticeExpectedCopy.RESET_EMAIL_PROVIDER_GOOGLE + " " + RESET_GOOGLE_EMAIL_MASKED)
                .doesNotContain("/settings").doesNotContain("http").doesNotContain("unlink");
    }

    @Test
    @DisplayName("a no-password Google account that uses forgot-password gets a first password and keeps Google")
    void should_setFirstPasswordAndKeepGoogle_when_noPasswordAccountForgets() {
        String phone = newPhone();
        UUID id = seedAccount("CLIENT", null, false, phone, null);
        String sub = "g-" + UUID.randomUUID();
        linkIdentity(id, sub, RESET_GOOGLE_EMAIL);
        googleAccessToken(sub);
        clock.advance(Duration.ofSeconds(5));
        String ticket = forgotTicket(phone, phone, false);

        ResponseEntity<String> reset = resetPassword(ticket, NEW_PASSWORD);

        assertThat(reset.getStatusCode().value()).as(reset.getBody()).isEqualTo(200);
        assertThat(hasPasswordHash(id)).isTrue();
        assertThat(identityCount(id)).as("Google kept").isOne();
        ResponseEntity<String> login = post(LOGIN_URL, Map.of("identifier", phone, "password", NEW_PASSWORD));
        assertThat(login.getStatusCode().value()).as("the new first password logs in").isEqualTo(200);
        ResponseEntity<String> signIn = googleSignIn(freshToken(sub));
        assertThat(data(signIn).at("/outcome").asText()).isEqualTo("SIGNED_IN");
        assertThat(json(me(json(login).at("/data/accessToken").asText())).at("/data/hasPassword").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("the notice's unlink works with the new password: 200, every session ends, AUTH-117 notice + email, and the feed then offers no action for that provider (I1)")
    void should_unlinkEndSessionsAndDropAction_when_resetNoticeActionFollowed() {
        ResetAccount account = resetThrough(EMAIL).account();
        String afterReset = loginWithNewPassword(account);
        assertThat(resetNotice(afterReset).at("/params/unlinkActions")).as("action offered before the unlink").hasSize(1);
        clock.advance(Duration.ofSeconds(5));

        ResponseEntity<String> unlinked = unlink(afterReset, "GOOGLE", NEW_PASSWORD, null);

        assertThat(unlinked.getStatusCode().value()).as(unlinked.getBody()).isEqualTo(200);
        String newAccess = data(unlinked).at("/accessToken").asText();
        assertThat(identityCount(account.id())).isZero();
        assertThat(me(afterReset).getStatusCode().value()).as("the session that followed the action is replaced").isEqualTo(401);
        assertThat(refreshTokenRows(account.id())).as("only the caller's fresh refresh token").isOne();
        assertThat(count("SELECT count(*) FROM in_app_notification WHERE recipient_user_id = ? "
                + "AND type = 'SECURITY_IDENTITY_UNLINKED'", account.id())).isOne();
        verify(emailNotificationService, timeout(MAIL_WAIT_MS)).sendContactChangedEmail(eq(account.email()),
                eq(ContactChangeKind.IDENTITY_UNLINKED), anyString(), anyString());
        JsonNode notice = resetNotice(newAccess);
        assertThat(notice.at("/params/unlinkActions")).as("I1: read-time resolution, no action for the unlinked provider")
                .isEmpty();
    }
}
