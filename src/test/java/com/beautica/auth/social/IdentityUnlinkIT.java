package com.beautica.auth.social;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.after;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import com.beautica.notification.service.ContactChangeKind;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.reset;

@DisplayName("POST /users/me/identities/{provider}/unlink — unlink with step-up, ends every session (B673, D3)")
class IdentityUnlinkIT extends AbstractIdentityIT {

    @MockitoSpyBean
    private SocialProviderGate gate;

    @Test
    @DisplayName("password + Google: unlink is 200 with a new pair; old access token and refresh tokens are dead, the new pair works, notice recorded, Google then needs sign-up")
    void should_unlinkAndEndAllSessions_when_passwordAndGoogle() {
        Account account = passwordAndGoogleAccount();
        String oldToken = account.accessToken();
        assertThat(list(oldToken).getStatusCode().value()).as("old token valid before").isEqualTo(200);
        assertThat(count("SELECT count(*) FROM refresh_tokens WHERE user_id = ?", account.id())).isOne();
        clock.advance(Duration.ofSeconds(5));

        ResponseEntity<String> response = unlink(account.accessToken(), "GOOGLE", FIXTURE_PASSWORD, null);

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
        String newAccess = data(response).at("/accessToken").asText();
        assertThat(newAccess).isNotBlank().isNotEqualTo(account.accessToken());
        assertThat(data(response).at("/userId").asText()).isEqualTo(account.id().toString());
        assertThat(identityCount(account.id())).isZero();
        assertThat(count("SELECT count(*) FROM refresh_tokens WHERE user_id = ?", account.id()))
                .as("old refresh tokens gone, exactly the new one issued").isOne();
        assertThat(list(oldToken).getStatusCode().value()).as("old access token rejected").isEqualTo(401);
        assertThat(list(newAccess).getStatusCode().value()).as("new pair works").isEqualTo(200);
        assertThat(count("SELECT count(*) FROM in_app_notification WHERE recipient_user_id = ? "
                + "AND type = 'SECURITY_IDENTITY_UNLINKED'", account.id())).isOne();
        ResponseEntity<String> signIn = googleSignIn(freshToken(account.sub()));
        assertThat(data(signIn).at("/outcome").asText()).isEqualTo("SIGNUP_REQUIRED");
    }

    @Test
    @DisplayName("I4: the provider path value is case-insensitive: /google/unlink is 200 like /GOOGLE/unlink")
    void should_unlink_when_providerPathIsLowerCase() {
        Account account = passwordAndGoogleAccount();
        clock.advance(Duration.ofSeconds(5));

        ResponseEntity<String> response = unlink(account.accessToken(), "google", FIXTURE_PASSWORD, null);

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
        assertThat(identityCount(account.id())).isZero();
    }

    @Test
    @DisplayName("I5: an access token minted at T.000 is rejected by an unlink at T.500; the fresh pair is accepted")
    void should_rejectSameSecondOldToken_when_unlinkAtHalfSecond() {
        Account account = passwordAndGoogleAccount();
        String oldToken = account.accessToken();
        clock.advance(Duration.ofMillis(500));

        ResponseEntity<String> response = unlink(oldToken, "GOOGLE", FIXTURE_PASSWORD, null);

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
        String newAccess = data(response).at("/accessToken").asText();
        assertThat(list(oldToken).getStatusCode().value()).as("old token (same wall-second as sign-in)").isEqualTo(401);
        assertThat(list(newAccess).getStatusCode().value()).as("fresh token, iat rounded up").isEqualTo(200);
    }

    @Test
    @DisplayName("I5: an unlink at an exact whole second rejects the older token and accepts the fresh one")
    void should_rejectOldAndAcceptNew_when_unlinkAtWholeSecond() {
        Account account = passwordAndGoogleAccount();
        String oldToken = account.accessToken();
        clock.advance(Duration.ofSeconds(1));

        ResponseEntity<String> response = unlink(oldToken, "GOOGLE", FIXTURE_PASSWORD, null);

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
        String newAccess = data(response).at("/accessToken").asText();
        assertThat(list(oldToken).getStatusCode().value()).isEqualTo(401);
        assertThat(list(newAccess).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    @DisplayName("Google is the only method: 409 LAST_SIGN_IN_METHOD and nothing changes")
    void should_return409_when_lastMethod() {
        Account account = googleOnlyAccount();

        ResponseEntity<String> response = unlink(account.accessToken(), "GOOGLE", null,
                googleReauth(freshToken(account.sub())));

        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(errorCode(json(response))).isEqualTo("LAST_SIGN_IN_METHOD");
        assertThat(identityCount(account.id())).isOne();
        assertThat(list(account.accessToken()).getStatusCode().value()).as("session intact").isEqualTo(200);
    }

    @Test
    @DisplayName("a provider that is not linked is 404 IDENTITY_NOT_FOUND")
    void should_return404_when_notLinked() {
        Account account = passwordAccount("CLIENT");

        ResponseEntity<String> response = unlink(account.accessToken(), "GOOGLE", FIXTURE_PASSWORD, null);

        assertThat(response.getStatusCode().value()).isEqualTo(404);
        assertThat(errorCode(json(response))).isEqualTo("IDENTITY_NOT_FOUND");
    }

    @Test
    @DisplayName("an unknown provider value in the path is 404")
    void should_return404_when_unknownProvider() {
        Account account = passwordAndGoogleAccount();

        ResponseEntity<String> response = unlink(account.accessToken(), "foo", FIXTURE_PASSWORD, null);

        assertThat(response.getStatusCode().value()).isEqualTo(404);
        assertThat(identityCount(account.id())).isOne();
    }

    @Test
    @DisplayName("step-up mismatches: wrong password, only a reauthToken on a password account, a wrong-provider token on a no-password account")
    void should_return400_when_stepUpMismatched() {
        Account passwordAccount = passwordAndGoogleAccount();
        Account noPassword = googleOnlyAccount();

        ResponseEntity<String> wrongPassword = unlink(passwordAccount.accessToken(), "GOOGLE", "Wrong!Passw0rd#", null);
        ResponseEntity<String> onlyToken = unlink(passwordAccount.accessToken(), "GOOGLE", null,
                googleReauth(freshToken(passwordAccount.sub())));
        ResponseEntity<String> wrongProvider = unlink(noPassword.accessToken(), "GOOGLE", null,
                java.util.Map.of("provider", "APPLE", "token", freshToken(noPassword.sub())));

        assertThat(wrongPassword.getStatusCode().value()).isEqualTo(400);
        assertThat(errorCode(json(wrongPassword))).isEqualTo("CURRENT_PASSWORD_INVALID");
        assertThat(onlyToken.getStatusCode().value()).isEqualTo(400);
        assertThat(errorCode(json(onlyToken))).isEqualTo("CURRENT_PASSWORD_INVALID");
        assertThat(wrongProvider.getStatusCode().value()).isEqualTo(400);
        assertThat(errorCode(json(wrongProvider))).isEqualTo("REAUTH_INVALID");
        assertThat(identityCount(passwordAccount.id())).isOne();
        assertThat(identityCount(noPassword.id())).isOne();
    }

    @Test
    @DisplayName("unlink is allowed while the provider flag is off (AUTH-119)")
    void should_unlink_when_flagOff() {
        Account account = passwordAndGoogleAccount();
        doReturn(false).when(gate).isEnabled(SocialProvider.GOOGLE);
        try {
            ResponseEntity<String> response = unlink(account.accessToken(), "GOOGLE", FIXTURE_PASSWORD, null);

            assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
            assertThat(identityCount(account.id())).isZero();
        } finally {
            reset(gate);
        }
    }

    @Test
    @DisplayName("GET /identities lists only the caller's identities with the masked email; user B's call never touches A")
    void should_listOnlyOwnMasked_andNeverTouchAnotherAccount() {
        Account a = passwordAndGoogleAccount();
        Account b = passwordAccount("CLIENT");

        ResponseEntity<String> listA = list(a.accessToken());
        ResponseEntity<String> listB = list(b.accessToken());
        ResponseEntity<String> bUnlinks = unlink(b.accessToken(), "GOOGLE", FIXTURE_PASSWORD, null);

        assertThat(listA.getStatusCode().value()).isEqualTo(200);
        assertThat(data(listA)).hasSize(1);
        assertThat(data(listA).get(0).at("/provider").asText()).isEqualTo("GOOGLE");
        assertThat(data(listA).get(0).at("/email").asText()).contains("***@gmail.com");
        assertThat(data(listA).get(0).has("subject")).isFalse();
        assertThat(data(listB)).isEmpty();
        assertThat(bUnlinks.getStatusCode().value()).isEqualTo(404);
        assertThat(identityCount(a.id())).isOne();
    }

    // ── B687 (B-Q11): the AUTH-117 mail ───────────────

    @Test
    @DisplayName("Settings link and unlink send the security mail to a confirmed email")
    void should_mailConfirmedEmail_when_linkedAndUnlinked() {
        Account account = passwordAccount("CLIENT");

        assertThat(link(account.accessToken(), googleToken().rs256(), FIXTURE_PASSWORD, null).getStatusCode().value())
                .isEqualTo(201);
        verify(emailNotificationService, timeout(MAIL_WAIT_MS)).sendContactChangedEmail(eq(account.email()),
                eq(ContactChangeKind.IDENTITY_LINKED), anyString(), anyString());
        assertThat200(unlink(account.accessToken(), "GOOGLE", FIXTURE_PASSWORD, null));
        verify(emailNotificationService, timeout(MAIL_WAIT_MS)).sendContactChangedEmail(eq(account.email()),
                eq(ContactChangeKind.IDENTITY_UNLINKED), anyString(), anyString());
    }

    @Test
    @DisplayName("no confirmed email, no mail")
    void should_sendNoMail_when_accountHasNoConfirmedEmail() {
        Account account = googleAndAppleAccount();

        assertThat200(unlink(account.accessToken(), "APPLE", null, googleReauth(freshToken(account.sub()))));

        verify(emailNotificationService, after(1_000).never()).sendContactChangedEmail(anyString(), any(), any(), any());
    }
}
