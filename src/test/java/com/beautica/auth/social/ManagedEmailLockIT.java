package com.beautica.auth.social;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("A provider-managed email cannot be changed by hand (B689 D17)")
class ManagedEmailLockIT extends AbstractIdentityIT {

    private static final String REQUEST_URL = ME_URL + "/email/request-code";
    private static final String VERIFY_URL = ME_URL + "/email/verify";
    private static final String PHONE_SEND_URL = ME_URL + "/phone/otp/send";
    private static final String PHONE_VERIFY_URL = ME_URL + "/phone/otp/verify";
    private static final String WRONG = "Wr0ng!Passw0rd#";

    private static String gmail() {
        return "y-" + UUID.randomUUID() + "@gmail.com";
    }

    private void linkEmail(Account account, String email) {
        ResponseEntity<String> response = link(account.accessToken(),
                googleToken().claim("email", email).rs256(), FIXTURE_PASSWORD, null);
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
        clock.advance(Duration.ofSeconds(1));
    }

    private ResponseEntity<String> requestCode(Account account, String email) {
        return postAs(account.accessToken(), REQUEST_URL, Map.of("email", email));
    }

    private ResponseEntity<String> verifyEmail(Account account, String email, String code, String password) {
        return postAs(account.accessToken(), VERIFY_URL,
                Map.of("email", email, "code", code, "currentPassword", password));
    }

    private void assertManaged(ResponseEntity<String> response) {
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(409);
        assertThat(errorCode(json(response))).isEqualTo("EMAIL_MANAGED_BY_PROVIDER");
    }

    @Test
    @DisplayName("request-code and verify are 409 while the email is managed")
    void should_answer409_when_requestCodeAndVerifyWhileManaged() {
        Account account = passwordAccount("CLIENT");
        linkEmail(account, gmail());
        String other = newEmail();

        assertManaged(requestCode(account, other));
        assertManaged(verifyEmail(account, other, "123456", FIXTURE_PASSWORD));
        assertThat(count("SELECT count(*) FROM user_pending_emails WHERE user_id = ?", account.id())).isZero();
    }

    @Test
    @DisplayName("verify is refused when a link adopted an email after request-code")
    void should_refuseVerify_when_linkAdoptedAfterRequestCode() {
        Account account = passwordAccount("CLIENT");
        String other = newEmail();
        assertThat(requestCode(account, other).getStatusCode().value()).isEqualTo(200);
        String code = mailedCodeTo(other);
        String provider = gmail();
        linkEmail(account, provider);

        assertManaged(verifyEmail(account, other, code, FIXTURE_PASSWORD));
        assertThat(jdbcTemplate.queryForObject("SELECT email FROM users WHERE id = ?", String.class, account.id()))
                .isEqualTo(provider);
    }

    @Test
    @DisplayName("a linked Workspace account can still change its email")
    void should_keepEmailEditable_when_linkedWorkspaceAccount() {
        Account account = passwordAccount("CLIENT");
        linkEmail(account, "y-" + UUID.randomUUID() + "@salon.ua");

        assertThat(requestCode(account, newEmail()).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    @DisplayName("a refused verify on a managed email does not feed the current-password lockout")
    void should_notEngageCurrentPasswordLockout_when_managedVerifyRefused() {
        Account account = passwordAccount("CLIENT");
        linkEmail(account, gmail());
        // AUTH-D19 guards a phone CHANGE only: without a verified phone the last verify asks for no password at all.
        jdbcTemplate.update("UPDATE users SET phone_number = ?, phone_verified_at = now() WHERE id = ?",
                newPhone(), account.id());
        for (int i = 0; i < 10; i++) {
            assertManaged(verifyEmail(account, newEmail(), "123456", WRONG));
        }
        String phone = newPhone();
        assertThat(postAs(account.accessToken(), PHONE_SEND_URL, Map.of("phone", phone)).getStatusCode().value())
                .isEqualTo(200);

        ResponseEntity<String> response = postAs(account.accessToken(), PHONE_VERIFY_URL,
                Map.of("phone", phone, "code", lastCodeSentTo(phone), "currentPassword", FIXTURE_PASSWORD));

        assertThat200(response);
    }

    @Test
    @DisplayName("a changed Google email at sign-in leaves the old address managed")
    void should_stayManagedOnOldAddress_when_googleEmailChangedAtSignIn() {
        Account account = passwordAccount("CLIENT");
        String adopted = gmail();
        String sub = "g-" + UUID.randomUUID();
        assertThat(link(account.accessToken(), googleToken(sub).claim("email", adopted).rs256(), FIXTURE_PASSWORD,
                null).getStatusCode().value()).isEqualTo(201);
        clock.advance(Duration.ofSeconds(1));

        assertThat200(googleSignIn(googleToken(sub).claim("email", gmail()).rs256()));

        assertThat(jdbcTemplate.queryForMap("SELECT email, email_source FROM users WHERE id = ?", account.id()))
                .containsEntry("email", adopted).containsEntry("email_source", "GOOGLE");
    }

    @Test
    @DisplayName("a later sign-in without an email leaves the old address managed")
    void should_stayManagedOnOldAddress_when_laterSignInCarriesNoEmail() {
        Account account = passwordAccount("CLIENT");
        String adopted = gmail();
        String sub = "g-" + UUID.randomUUID();
        assertThat(link(account.accessToken(), googleToken(sub).claim("email", adopted).rs256(), FIXTURE_PASSWORD,
                null).getStatusCode().value()).isEqualTo(201);
        clock.advance(Duration.ofSeconds(1));

        assertThat200(googleSignIn(googleToken(sub).without("email").without("email_verified").rs256()));

        assertThat(jdbcTemplate.queryForMap("SELECT email, email_source FROM users WHERE id = ?", account.id()))
                .containsEntry("email", adopted).containsEntry("email_source", "GOOGLE");
    }
}
