package com.beautica.auth.social;

import com.beautica.auth.social.support.AbstractSocialAuthIT;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import com.beautica.user.User;
import com.beautica.user.security.CurrentPasswordCheck;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Shares its Spring context with {@code SocialLinkLoginIT}: the same {@code @MockitoSpyBean PasswordEncoder} and the
 * same pool property (one context boot for both classes).
 */
@TestPropertySource(properties = "spring.datasource.hikari.maximum-pool-size=40")
@DisplayName("Null-password accounts — password login is the same 401 as a wrong password, never a 500 (B672, D7)")
class NullPasswordHardeningIT extends AbstractSocialAuthIT {

    private static final String FORGOT_URL = "/api/v1/auth/forgot-password";
    private static final String VERIFY_OTP_URL = "/api/v1/auth/verify-password-reset-otp";
    private static final String RESET_URL = "/api/v1/auth/reset-password";
    private static final String CHANGE_OTP_URL = "/api/v1/users/me/change-password/request-otp";
    private static final String REFRESH_URL = "/api/v1/auth/refresh";
    private static final String NEW_PASSWORD = "N3w!Passw0rd#x";

    @MockitoSpyBean
    private PasswordEncoder passwordEncoder;

    @Autowired
    private CurrentPasswordCheck currentPasswordCheck;

    private ResponseEntity<String> resetPasswordWithCode(String phone, String code) {
        ResponseEntity<String> verified = post(VERIFY_OTP_URL, Map.of("identifier", phone, "code", code));
        assertThat(verified.getStatusCode().value()).as("verify body: %s", verified.getBody()).isEqualTo(200);
        return post(RESET_URL, Map.of("resetTicket", json(verified).at("/data/resetTicket").asText(),
                "newPassword", NEW_PASSWORD));
    }

    private ResponseEntity<String> loginWithNewPassword(String identifier) {
        return post(LOGIN_URL, Map.of("identifier", identifier, "password", NEW_PASSWORD));
    }

    /** A no-password account with a verified phone and a linked Google identity, signed in through Google. */
    private record SocialOnly(UUID id, String phone, String access, String refresh) {
    }

    private SocialOnly socialOnlyAccount() {
        String sub = "g-" + UUID.randomUUID();
        String phone = newPhone();
        UUID id = seedAccount("CLIENT", null, false, phone, null);
        linkIdentity(id, sub, "a@example.com");
        ResponseEntity<String> signIn = googleSignIn(freshToken(sub));
        return new SocialOnly(id, phone, data(signIn).at("/auth/accessToken").asText(),
                data(signIn).at("/auth/refreshToken").asText());
    }

    @Test
    @DisplayName("password login on a no-password account is the generic 401, identical to an unknown account's")
    void should_return401_when_noPasswordAccountLogsInWithPassword() {
        String phone = newPhone();
        seedAccount("CLIENT", null, false, phone, null);

        ResponseEntity<String> noPassword = post(LOGIN_URL, Map.of("identifier", phone, "password", FIXTURE_PASSWORD));
        ResponseEntity<String> unknown = post(LOGIN_URL, Map.of("identifier", newPhone(), "password", FIXTURE_PASSWORD));

        assertThat(noPassword.getStatusCode().value()).isEqualTo(401);
        assertThat(json(noPassword).at("/message").asText()).isEqualTo(json(unknown).at("/message").asText());
        assertThat(json(noPassword).at("/data")).isEqualTo(json(unknown).at("/data"));
    }

    @Test
    @DisplayName("repeated attempts on a no-password account lock like any other account (failure is recorded)")
    void should_recordFailure_when_noPasswordAccountAttacked() {
        String phone = newPhone();
        seedAccount("CLIENT", null, false, phone, null);
        int last = 0;

        for (int i = 0; i < 12; i++) {
            last = post(LOGIN_URL, Map.of("identifier", phone, "password", "Wrong!Passw0rd#" + UUID.randomUUID()))
                    .getStatusCode().value();
        }

        assertThat(last).isIn(401, 429);
        assertThat(last).isNotEqualTo(500);
    }

    @Test
    @DisplayName("an empty-string password hash never authenticates and never 500s")
    void should_return401_when_hashBlank() {
        String phone = newPhone();
        UUID id = seedAccount("CLIENT", null, false, phone, null);
        jdbcTemplate.update("UPDATE users SET password_hash = '' WHERE id = ?", id);

        ResponseEntity<String> response = post(LOGIN_URL, Map.of("identifier", phone, "password", FIXTURE_PASSWORD));

        assertThat(response.getStatusCode().value()).isEqualTo(401);
    }

    @Test
    @DisplayName("password login on a no-password account runs exactly ONE BCrypt compare (against the dummy hash)")
    void should_runOneBcryptCompare_when_noPasswordAccountLogsIn() {
        String phone = newPhone();
        seedAccount("CLIENT", null, false, phone, null);

        post(LOGIN_URL, Map.of("identifier", phone, "password", FIXTURE_PASSWORD));

        verify(passwordEncoder, times(1)).matches(any(), any());
    }

    @Test
    @DisplayName("link-login into the ticket's own no-password account is 409 PASSWORD_NOT_SET with no BCrypt and nothing linked (B687, D9)")
    void should_return409WithoutBcrypt_when_linkLoginTargetsNoPasswordAccount() {
        String email = "np-" + UUID.randomUUID() + "@example.com";
        UUID id = seedAccount("CLIENT", email, true, null, null);
        String ticket = data(googleSignIn(googleToken().claim("email", email).rs256())).at("/socialTicket").asText();

        ResponseEntity<String> response = post(LINK_LOGIN_URL, Map.of("socialTicket", ticket, "identifier", email,
                "password", FIXTURE_PASSWORD));

        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(errorCode(json(response))).isEqualTo("PASSWORD_NOT_SET");
        verify(passwordEncoder, never()).matches(any(), any());
        assertThat(count("SELECT count(*) FROM user_identity WHERE user_id = ?", id)).isZero();
    }

    @Test
    @DisplayName("CurrentPasswordCheck with a NULL hash is false without BCrypt, and still counts the attempt toward the account lockout")
    void should_returnFalseWithoutBcryptAndCount_when_hashNull() {
        UUID id = seedAccount("CLIENT", null, false, newPhone(), FIXTURE_PASSWORD);
        String realHash = jdbcTemplate.queryForObject("SELECT password_hash FROM users WHERE id = ?", String.class, id);

        boolean first = currentPasswordCheck.verify(id, null, FIXTURE_PASSWORD);

        assertThat(first).isFalse();
        verify(passwordEncoder, never()).matches(any(), any());
        for (int i = 1; i < 10; i++) {
            currentPasswordCheck.verify(id, null, FIXTURE_PASSWORD);
        }
        assertThat(currentPasswordCheck.verify(id, realHash, FIXTURE_PASSWORD))
                .as("10 counted NULL-hash attempts lock the account: even the right password is now refused").isFalse();
    }

    @Test
    @DisplayName("forgot-password by SMS (no confirmed email) sets the first password, then password login works")
    void should_setFirstPassword_when_forgotBySms() {
        String phone = newPhone();
        UUID id = seedAccount("CLIENT", null, false, phone, null);

        assertThat(post(FORGOT_URL, Map.of("identifier", phone)).getStatusCode().value()).isEqualTo(200);
        ResponseEntity<String> reset = resetPasswordWithCode(phone, lastCodeSentTo(phone));

        assertThat(reset.getStatusCode().value()).as(reset.getBody()).isEqualTo(200);
        assertThat(jdbcTemplate.queryForObject("SELECT password_hash FROM users WHERE id = ?", String.class, id))
                .isNotBlank();
        assertThat(loginWithNewPassword(phone).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    @DisplayName("forgot-password by email (confirmed email) sets the first password, then password login works")
    void should_setFirstPassword_when_forgotByEmail() {
        String phone = newPhone();
        String email = "np-" + UUID.randomUUID() + "@example.com";
        seedAccount("CLIENT", email, true, phone, null);
        assertThat(post(FORGOT_URL, Map.of("identifier", email)).getStatusCode().value()).isEqualTo(200);
        ArgumentCaptor<String> code = ArgumentCaptor.forClass(String.class);
        verify(emailNotificationService, timeout(MAIL_WAIT_MS)).sendPasswordResetOtpEmail(any(User.class), code.capture());

        ResponseEntity<String> reset = resetPasswordWithCode(phone, code.getValue());

        assertThat(reset.getStatusCode().value()).as(reset.getBody()).isEqualTo(200);
        assertThat(loginWithNewPassword(email).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    @DisplayName("AUTH-15: a signed-in no-password account requests the change-password code, verifies it and writes its first password")
    void should_writeFirstPassword_when_changePasswordChainRunOnNoPasswordAccount() {
        SocialOnly account = socialOnlyAccount();

        ResponseEntity<String> requested = postAs(account.access(), CHANGE_OTP_URL, Map.of());
        ResponseEntity<String> reset = resetPasswordWithCode(account.phone(), lastCodeSentTo(account.phone()));

        assertThat(requested.getStatusCode().value()).as(requested.getBody()).isEqualTo(200);
        assertThat(reset.getStatusCode().value()).as(reset.getBody()).isEqualTo(200);
        assertThat(loginWithNewPassword(account.phone()).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    @DisplayName("refresh is unaffected: a no-password account's refresh token still rotates to a new access token")
    void should_refreshTokens_when_accountHasNoPassword() {
        SocialOnly account = socialOnlyAccount();

        ResponseEntity<String> refreshed = post(REFRESH_URL, Map.of("refreshToken", account.refresh()));

        assertThat(refreshed.getStatusCode().value()).as(refreshed.getBody()).isEqualTo(200);
        assertThat(data(refreshed).at("/accessToken").asText()).isNotBlank();
        assertThat(data(refreshed).at("/userId").asText()).isEqualTo(account.id().toString());
    }

    @Test
    @DisplayName("a phone change with currentPassword on a no-password account is 400 CURRENT_PASSWORD_INVALID and changes nothing")
    void should_return400CurrentPasswordInvalid_when_noPasswordAccountSendsPasswordOnPhoneChange() {
        SocialOnly account = socialOnlyAccount();
        String newPhone = newPhone();
        postAs(account.access(), "/api/v1/users/me/phone/otp/send", Map.of("phone", newPhone));

        ResponseEntity<String> response = postAs(account.access(), "/api/v1/users/me/phone/otp/verify",
                Map.of("phone", newPhone, "code", lastCodeSentTo(newPhone), "currentPassword", FIXTURE_PASSWORD));

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(errorCode(json(response))).isEqualTo("CURRENT_PASSWORD_INVALID");
        assertThat(jdbcTemplate.queryForObject("SELECT phone_number FROM users WHERE id = ?", String.class,
                account.id())).isEqualTo(account.phone());
    }
}
