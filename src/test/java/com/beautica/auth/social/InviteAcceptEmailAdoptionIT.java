package com.beautica.auth.social;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@DisplayName("POST /auth/invite/accept — the provider email of an invited account (B689 D4)")
class InviteAcceptEmailAdoptionIT extends AbstractAppleIT {

    private static final String ACCEPT_URL = "/api/v1/auth/invite/accept";

    @MockitoSpyBean
    private SocialProviderGate gate;
    @MockitoSpyBean
    private ProviderEmailPolicy policy;

    private record Accepted(Invite invite, ResponseEntity<String> response) {
    }

    private Accepted accept(String credentialKey, String credential) {
        Invite invite = seedInvite();
        Map<String, Object> body = new HashMap<>(consent(Map.of("token", invite.rawToken(), "firstName", "Олена",
                "lastName", "Коваль", "registrationTicket", ticketFor(invite.phone()))));
        body.put(credentialKey, credential);
        ResponseEntity<String> response = post(ACCEPT_URL, body);
        assertThat(response.getStatusCode().is2xxSuccessful()).as(response.getBody()).isTrue();
        return new Accepted(invite, response);
    }

    private Accepted acceptWithGoogle(String email) {
        return accept("socialTicket", data(googleSignIn(googleToken().claim("email", email).rs256()))
                .at("/socialTicket").asText());
    }

    private Map<String, Object> user(Accepted accepted) {
        return jdbcTemplate.queryForMap("SELECT email, email_source FROM users WHERE phone_number = ?",
                accepted.invite().phone());
    }

    private static String gmail() {
        return "y-" + UUID.randomUUID() + "@gmail.com";
    }

    private void assertNoEmail(Accepted accepted) {
        assertThat(user(accepted)).containsEntry("email", null).containsEntry("email_source", null);
        assertThat(data(accepted.response()).at("/email").isNull()).isTrue();
    }

    @Test
    @DisplayName("an invite accepted with Google adopts the Gmail address")
    void should_adoptGmail_when_acceptedWithGoogle() {
        String email = gmail();

        Accepted accepted = acceptWithGoogle(email);

        assertThat(user(accepted)).containsEntry("email", email).containsEntry("email_source", "GOOGLE");
        assertThat(data(accepted.response()).at("/email").asText()).isEqualTo(email);
        verify(emailNotificationService, never()).sendContactChangedEmail(any(), any(), any());
    }

    @Test
    @DisplayName("an invite accepted with Apple adopts the relay address")
    void should_adoptRelay_when_acceptedWithApple() {
        String relay = "r-" + UUID.randomUUID() + "@privaterelay.appleid.com";
        String sub = "a-" + UUID.randomUUID();
        String nonce = issueNonce();
        exchangeReturns(sub, CLIENT_ID, REFRESH_TOKEN);
        String ticket = data(appleSignIn(appleToken(sub, nonce).claim("email", relay).rs256(), "code-1", nonce,
                null, null)).at("/socialTicket").asText();

        Accepted accepted = accept("socialTicket", ticket);

        assertThat(user(accepted)).containsEntry("email", relay).containsEntry("email_source", "APPLE");
        assertThat(data(accepted.response()).at("/email").asText()).isEqualTo(relay);
    }

    @Test
    @DisplayName("a Workspace address leaves the account without an email")
    void should_leaveNoEmail_when_workspaceAddress() {
        assertNoEmail(acceptWithGoogle("y-" + UUID.randomUUID() + "@salon.ua"));
    }

    @Test
    @DisplayName("with the adoption flag off the account gets no email")
    void should_leaveNoEmail_when_adoptionFlagOff() {
        doReturn(false).when(gate).isEmailAdoptionEnabled(SocialProvider.GOOGLE);

        assertNoEmail(acceptWithGoogle(gmail()));
    }

    @Test
    @DisplayName("a failed adoption does not fail the accept")
    void should_stillAccept_when_adoptionFails() {
        doThrow(new IllegalStateException("boom")).when(policy).winner(any());

        Accepted accepted = acceptWithGoogle(gmail());

        assertThat(accepted.response().getStatusCode().is2xxSuccessful()).isTrue();
        assertNoEmail(accepted);
    }

    @Test
    @DisplayName("a password invite adopts no email")
    void should_leaveNoEmail_when_passwordInvite() {
        assertNoEmail(accept("password", FIXTURE_PASSWORD));
    }
}
