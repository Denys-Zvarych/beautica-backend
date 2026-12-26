package com.beautica.auth.social;

import com.beautica.notification.service.ContactChangeKind;
import com.beautica.user.security.ContactChangeNotifier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

@ExtendWith(OutputCaptureExtension.class)
@DisplayName("POST /auth/social/link-login — the Gmail becomes the notifications email (B689 D4/D5)")
class LinkLoginEmailAdoptionIT extends AbstractIdentityIT {

    @MockitoSpyBean
    private SocialProviderGate gate;
    @MockitoSpyBean
    private ContactChangeNotifier notifier;

    private record Bound(UUID id, String phone, String email, String ticket) {
    }

    private static String gmail() {
        return "y-" + UUID.randomUUID() + "@gmail.com";
    }

    private String signUpTicket(String googleEmail) {
        return data(googleSignIn(googleToken().claim("email", googleEmail).rs256())).at("/socialTicket").asText();
    }

    /** AUTH-E08: a sign-up ticket becomes ACCOUNT_EXISTS because the SMS-proved phone already has an account. */
    private Bound boundByPhone(String ownEmail, String googleEmail) {
        String phone = newPhone();
        UUID id = seedAccount("CLIENT", ownEmail, ownEmail != null, phone, FIXTURE_PASSWORD);
        String ticket = signUpTicket(googleEmail);
        assertThat(sendCode(phone).getStatusCode().value()).isEqualTo(200);
        ResponseEntity<String> promoted = post(VERIFY_URL,
                Map.of("phone", phone, "code", lastCodeSentTo(phone), "socialTicket", ticket));
        assertThat(promoted.getStatusCode().value()).as(promoted.getBody()).isEqualTo(409);
        return new Bound(id, phone, ownEmail, ticket);
    }

    private ResponseEntity<String> linkLogin(Bound bound) {
        ResponseEntity<String> response = post(LINK_LOGIN_URL, Map.of("socialTicket", bound.ticket(),
                "identifier", bound.phone(), "password", FIXTURE_PASSWORD));
        return response;
    }

    private Map<String, Object> user(UUID id) {
        return jdbcTemplate.queryForMap("SELECT email, email_source, manual_email FROM users WHERE id = ?", id);
    }

    private int feedRows(UUID id, String type) {
        return count("SELECT count(*) FROM in_app_notification WHERE recipient_user_id = ? AND type = ?", id, type);
    }

    @Test
    @DisplayName("an account without an email adopts it: two feed rows, no mail")
    void should_adoptWithTwoFeedRowsAndNoMail_when_accountHasNoEmail() {
        String google = gmail();
        Bound bound = boundByPhone(null, google);

        ResponseEntity<String> response = linkLogin(bound);

        assertThat200(response);
        assertThat(data(response).at("/email").asText()).isEqualTo(google);
        assertThat(user(bound.id())).containsEntry("email", google).containsEntry("email_source", "GOOGLE");
        assertThat(feedRows(bound.id(), "SECURITY_IDENTITY_LINKED")).isOne();
        assertThat(feedRows(bound.id(), "SECURITY_EMAIL_CHANGED")).isOne();
        verify(emailNotificationService, never()).sendContactChangedEmail(any(), any(), any());
        verify(emailNotificationService, never()).sendContactChangedEmail(any(), any(), any(), any());
    }

    @Test
    @DisplayName("another email is replaced and only the previous address is mailed")
    void should_replaceAndNotifyOnlyThePreviousAddress_when_accountHasAnotherEmail() {
        String own = newEmail();
        String google = gmail();
        Bound bound = boundByPhone(own, google);

        ResponseEntity<String> response = linkLogin(bound);

        assertThat200(response);
        assertThat(data(response).at("/email").asText()).isEqualTo(google);
        assertThat(user(bound.id())).containsEntry("email", google).containsEntry("manual_email", own);
        verify(emailNotificationService, timeout(MAIL_WAIT_MS))
                .sendContactChangedEmail(eq(own), eq(ContactChangeKind.EMAIL), any());
        verify(emailNotificationService, timeout(MAIL_WAIT_MS))
                .sendContactChangedEmail(eq(own), eq(ContactChangeKind.IDENTITY_LINKED), any(), any());
        verify(emailNotificationService, never()).sendContactChangedEmail(eq(google), any(), any());
        verify(emailNotificationService, never()).sendContactChangedEmail(eq(google), any(), any(), any());
    }

    @Test
    @DisplayName("a match by email is claimed without a change notice")
    void should_claimWithoutChangeNotice_when_matchedByEmail() {
        String email = gmail();
        UUID id = seedAccount("CLIENT", email, true, null, FIXTURE_PASSWORD);
        String ticket = signUpTicket(email);

        assertThat200(post(LINK_LOGIN_URL, Map.of("socialTicket", ticket, "identifier", email,
                "password", FIXTURE_PASSWORD)));

        assertThat(user(id)).containsEntry("email_source", "GOOGLE").containsEntry("manual_email", email);
        assertThat(feedRows(id, "SECURITY_EMAIL_CHANGED")).isZero();
        verify(emailNotificationService, never()).sendContactChangedEmail(any(), any(), any());
    }

    @Test
    @DisplayName("a bound account without a password answers password-not-set and adopts nothing")
    void should_answerPasswordNotSetAndAdoptNothing_when_boundAccountHasNoPassword(CapturedOutput output) {
        String own = newEmail();
        Bound bound = boundByPhone(own, gmail());
        jdbcTemplate.update("UPDATE users SET password_hash = NULL WHERE id = ?", bound.id());
        linkIdentity(bound.id(), "g-" + UUID.randomUUID(), "else@example.com");

        ResponseEntity<String> response = linkLogin(bound);

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(409);
        assertThat(errorCode(json(response))).isEqualTo("PASSWORD_NOT_SET");
        assertThat(user(bound.id())).containsEntry("email", own).containsEntry("email_source", null);
        assertThat(output).doesNotContain("provider_email_adoption mode=LINK_LOGIN");
    }

    @Test
    @DisplayName("D16 gates the Settings link only: link-login after ten wrong Settings step-ups still adopts")
    void should_adopt_when_stepUpCapWasReachedInSettings() {
        String google = gmail();
        String own = newEmail();
        Bound bound = boundByPhone(own, google);
        String token = accessToken(own);
        clock.advance(Duration.ofSeconds(1));
        for (int i = 0; i < 10; i++) {
            assertThat(linkFrom("198.51.100." + (i + 1), token, "unused", "Wr0ng!Passw0rd#")
                    .getStatusCode().value()).isEqualTo(400);
        }
        assertThat(me(token).getStatusCode().value()).as("cap ended the session").isEqualTo(401);
        clock.advance(Duration.ofSeconds(1));

        assertThat200(linkLogin(bound));

        assertThat(user(bound.id())).containsEntry("email", google).containsEntry("email_source", "GOOGLE");
    }

    @Test
    @DisplayName("a legacy unconfirmed email is kept")
    void should_keepLegacyUnconfirmedEmail() {
        String own = newEmail();
        Bound bound = boundByPhone(own, gmail());
        jdbcTemplate.update("UPDATE users SET email_verified = false WHERE id = ?", bound.id());

        assertThat200(linkLogin(bound));

        assertThat(user(bound.id())).containsEntry("email", own).containsEntry("email_source", null);
    }

    @Test
    @DisplayName("a failed change notice still signs in and keeps the email")
    void should_signInAndKeepEmail_when_changeNoticeFails() {
        ContactChangeNotifier target = AopTestUtils.getUltimateTargetObject(notifier);
        doThrow(new IllegalStateException("boom")).when(target).emailChanged(any(), any(), any());
        String own = newEmail();
        Bound bound = boundByPhone(own, gmail());

        ResponseEntity<String> response = linkLogin(bound);

        assertThat200(response);
        assertThat(data(response).at("/email").asText()).isEqualTo(own);
        assertThat(user(bound.id())).containsEntry("email", own).containsEntry("email_source", null);
        assertThat(identityCount(bound.id())).isOne();
    }

    @Test
    @DisplayName("with the adoption flag off the email is kept")
    void should_keepEmail_when_adoptionFlagOff() {
        doReturn(false).when(gate).isEmailAdoptionEnabled(SocialProvider.GOOGLE);
        String own = newEmail();
        Bound bound = boundByPhone(own, gmail());

        assertThat200(linkLogin(bound));

        assertThat(user(bound.id())).containsEntry("email", own).containsEntry("email_source", null);
    }
}
