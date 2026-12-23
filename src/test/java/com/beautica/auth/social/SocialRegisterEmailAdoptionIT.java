package com.beautica.auth.social;

import com.beautica.user.User;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

@DisplayName("POST /auth/social/register — the provider email of a new account (B689 D4)")
class SocialRegisterEmailAdoptionIT extends AbstractAppleIT {

    @MockitoSpyBean
    private SocialProviderGate gate;
    @MockitoSpyBean
    private ProviderEmailPolicy policy;

    private record Registered(UUID id, String phone, ResponseEntity<String> response) {
    }

    private String googleTicket(String email, boolean verified) {
        ResponseEntity<String> response = googleSignIn(googleToken()
                .claim("email", email).claim("email_verified", verified).rs256());
        return data(response).at("/socialTicket").asText();
    }

    private String appleTicket(String email) {
        String sub = "a-" + UUID.randomUUID();
        String nonce = issueNonce();
        exchangeReturns(sub, CLIENT_ID, REFRESH_TOKEN);
        ResponseEntity<String> response = appleSignIn(appleToken(sub, nonce).claim("email", email).rs256(),
                "code-" + UUID.randomUUID(), nonce, null, null);
        return data(response).at("/socialTicket").asText();
    }

    private Registered register(String socialTicket, Map<String, Object> extra) {
        assertThat(socialTicket).as("sign-up ticket").isNotBlank();
        String phone = newPhone();
        Map<String, Object> body = new HashMap<>(consent(Map.of("socialTicket", socialTicket,
                "registrationTicket", ticketFor(phone), "role", "CLIENT", "firstName", "Олена")));
        body.putAll(extra);
        ResponseEntity<String> response = post(REGISTER_URL, body);
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
        return new Registered(UUID.fromString(data(response).at("/userId").asText()), phone, response);
    }

    private Registered register(String socialTicket) {
        return register(socialTicket, Map.of());
    }

    private Map<String, Object> user(UUID id) {
        return jdbcTemplate.queryForMap(
                "SELECT email, email_verified, email_source, manual_email FROM users WHERE id = ?", id);
    }

    private JsonNode profile(Registered registered) {
        return data(me(data(registered.response()).at("/accessToken").asText()));
    }

    private static String gmail() {
        return "y-" + UUID.randomUUID() + "@gmail.com";
    }

    private static String relay() {
        return "r-" + UUID.randomUUID() + "@privaterelay.appleid.com";
    }

    private void assertNoChangeNotice(UUID id) {
        assertThat(count("SELECT count(*) FROM in_app_notification WHERE recipient_user_id = ? "
                + "AND type = 'SECURITY_EMAIL_CHANGED'", id)).isZero();
        verify(emailNotificationService, never()).sendContactChangedEmail(any(), any(), any());
    }

    private void forgotByPhone(Registered registered) {
        assertThat200(post(FORGOT_URL, Map.of("identifier", registered.phone())));
    }

    @Test
    @DisplayName("a Google sign-up adopts the Gmail address")
    void should_adoptGmail_when_googleSignUp() {
        String email = gmail();

        Registered registered = register(googleTicket(email, true));

        assertThat(user(registered.id())).containsEntry("email", email).containsEntry("email_verified", true)
                .containsEntry("email_source", "GOOGLE").containsEntry("manual_email", null);
        assertThat(data(registered.response()).at("/email").asText()).isEqualTo(email);
        assertThat(profile(registered).at("/emailManagedBy").asText()).isEqualTo("GOOGLE");
        assertNoChangeNotice(registered.id());
        int smsBefore = smsCountTo(registered.phone());
        forgotByPhone(registered);
        verify(emailNotificationService, timeout(MAIL_WAIT_MS)).sendPasswordResetOtpEmail(any(User.class), anyString());
        assertThat(smsCountTo(registered.phone())).isEqualTo(smsBefore);
    }

    @Test
    @DisplayName("an Apple sign-up adopts the relay address")
    void should_adoptRelay_when_appleSignUp() {
        String email = relay();

        Registered registered = register(appleTicket(email));

        assertThat(user(registered.id())).containsEntry("email", email).containsEntry("email_source", "APPLE");
        assertThat(data(registered.response()).at("/email").asText()).isEqualTo(email);
        assertThat(profile(registered).at("/emailManagedBy").asText()).isEqualTo("APPLE");
        assertNoChangeNotice(registered.id());
    }

    @ParameterizedTest
    @DisplayName("a provider email that does not qualify is not stored and reset goes by SMS")
    @CsvSource({"GOOGLE, salon.ua, true", "GOOGLE, gmail.com, false", "APPLE, icloud.com, true"})
    void should_leaveNoEmailAndResetBySms_when_providerEmailDoesNotQualify(String provider, String domain,
                                                                           boolean verified) {
        String email = "y-" + UUID.randomUUID() + "@" + domain;

        Registered registered = register("GOOGLE".equals(provider) ? googleTicket(email, verified) : appleTicket(email));

        assertThat(user(registered.id())).containsEntry("email", null).containsEntry("email_source", null);
        assertThat(data(registered.response()).at("/email").isNull()).isTrue();
        int smsBefore = smsCountTo(registered.phone());
        forgotByPhone(registered);
        assertThat(smsCountTo(registered.phone())).isEqualTo(smsBefore + 1);
        verify(emailNotificationService, never()).sendPasswordResetOtpEmail(any(User.class), anyString());
    }

    @ParameterizedTest
    @DisplayName("with the adoption flag off no email is stored and reset goes by SMS")
    @CsvSource({"GOOGLE", "APPLE"})
    void should_leaveNoEmail_when_adoptionFlagOff(SocialProvider provider) {
        doReturn(false).when(gate).isEmailAdoptionEnabled(provider);

        Registered registered = register(provider == SocialProvider.GOOGLE
                ? googleTicket(gmail(), true) : appleTicket(relay()));

        assertThat(user(registered.id())).containsEntry("email", null).containsEntry("email_source", null);
        assertThat(data(registered.response()).at("/email").isNull()).isTrue();
        int smsBefore = smsCountTo(registered.phone());
        forgotByPhone(registered);
        assertThat(smsCountTo(registered.phone())).isEqualTo(smsBefore + 1);
        verify(emailNotificationService, never()).sendPasswordResetOtpEmail(any(User.class), anyString());
    }

    @Test
    @DisplayName("a taken address still signs up, without an email")
    void should_stillSignUpWithoutEmail_when_addressTaken() {
        String email = gmail();
        String socialTicket = googleTicket(email, true);
        seedAccount("CLIENT", email, false, newPhone(), FIXTURE_PASSWORD);

        Registered registered = register(socialTicket);

        assertThat(user(registered.id())).containsEntry("email", null);
        assertThat(data(registered.response()).at("/email").isNull()).isTrue();
    }

    @Test
    @DisplayName("extra request fields cannot claim an email")
    void should_ignoreExtraRequestFields_when_theyClaimAnEmail() {
        String email = gmail();

        Registered registered = register(googleTicket(email, true), Map.of("email", "attacker@gmail.com",
                "emailSource", "APPLE", "emailVerified", true));

        assertThat(user(registered.id())).containsEntry("email", email).containsEntry("email_source", "GOOGLE");
    }

    @Test
    @DisplayName("a failed adoption still signs up, without an email")
    void should_stillSignUpWithoutEmail_when_adoptionFails() {
        doThrow(new IllegalStateException("boom")).when(policy).winner(any());

        Registered registered = register(googleTicket(gmail(), true));

        assertThat(user(registered.id())).containsEntry("email", null).containsEntry("email_source", null);
        assertThat(data(registered.response()).at("/email").isNull()).isTrue();
    }
}
