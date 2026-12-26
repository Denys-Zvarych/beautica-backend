package com.beautica.auth.social;

import com.beautica.auth.social.support.AbstractSocialAuthIT;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("POST /auth/invite/accept with a social ticket — no password, identity linked (B672, D3)")
class InviteAcceptSocialIT extends AbstractSocialAuthIT {

    private static final String ACCEPT_URL = "/api/v1/auth/invite/accept";

    private Map<String, Object> accept(Invite invite, String registrationTicket) {
        Map<String, Object> body = new HashMap<>(consent(Map.of("token", invite.rawToken(),
                "firstName", "Олена", "lastName", "Коваль", "registrationTicket", registrationTicket)));
        return body;
    }

    @Test
    @DisplayName("accepts with a SIGNUP ticket and no password: account has no password, identity is linked")
    void should_acceptInvite_withSocialTicketAndNoPassword() {
        Invite invite = seedInvite();
        String sub = "g-" + UUID.randomUUID();
        Map<String, Object> body = accept(invite, ticketFor(invite.phone()));
        body.put("socialTicket", signupTicket(sub));

        ResponseEntity<String> response = post(ACCEPT_URL, body);

        assertThat(response.getStatusCode().value()).as(response.getBody()).isIn(200, 201);
        assertThat(jdbcTemplate.queryForObject("SELECT password_hash FROM users WHERE phone_number = ?",
                String.class, invite.phone())).isNull();
        assertThat(count("SELECT count(*) FROM user_identity WHERE subject = ?", sub)).isOne();
        assertThat(count("SELECT count(*) FROM invite_tokens WHERE phone = ? AND is_used", invite.phone())).isOne();
    }

    @Test
    @DisplayName("both a password and a social ticket, or neither, is a 400")
    void should_return400_when_notExactlyOneCredential() {
        Invite invite = seedInvite();
        Map<String, Object> both = accept(invite, ticketFor(invite.phone()));
        both.put("socialTicket", signupTicket("g-" + UUID.randomUUID()));
        both.put("password", FIXTURE_PASSWORD);
        Map<String, Object> neither = accept(invite, "ignored");

        assertThat(post(ACCEPT_URL, both).getStatusCode().value()).isEqualTo(400);
        assertThat(post(ACCEPT_URL, neither).getStatusCode().value()).isEqualTo(400);
        assertThat(count("SELECT count(*) FROM users WHERE phone_number = ?", invite.phone())).isZero();
    }

    @Test
    @DisplayName("an ACCOUNT_EXISTS ticket is the generic ticket 400 and the invite stays unused")
    void should_return400_when_ticketIsAccountExists() {
        Invite invite = seedInvite();
        String email = "inv-" + UUID.randomUUID() + "@example.com";
        seedAccount("CLIENT", email, true, null, FIXTURE_PASSWORD);
        Map<String, Object> body = accept(invite, ticketFor(invite.phone()));
        body.put("socialTicket", data(googleSignIn(googleToken().claim("email", email).rs256())).at("/socialTicket").asText());

        ResponseEntity<String> response = post(ACCEPT_URL, body);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(errorCode(json(response))).isEqualTo("SOCIAL_TICKET_INVALID");
        assertThat(count("SELECT count(*) FROM invite_tokens WHERE phone = ? AND is_used", invite.phone())).isZero();
    }

    /** Accepts {@code invite} with a fresh SIGNUP ticket; returns the response and the ticket for the row checks. */
    private record Attempt(ResponseEntity<String> response, String socialTicket, String sub) {
    }

    private Attempt acceptWithFreshTicket(Invite invite, String registrationPhone) {
        String sub = "g-" + UUID.randomUUID();
        String social = signupTicket(sub);
        Map<String, Object> body = accept(invite, ticketFor(registrationPhone));
        body.put("socialTicket", social);
        return new Attempt(post(ACCEPT_URL, body), social, sub);
    }

    private void assertNothingCreatedAndTicketUnconsumed(Invite invite, Attempt attempt) {
        assertThat(count("SELECT count(*) FROM users WHERE phone_number = ?", invite.phone())).isZero();
        assertThat(count("SELECT count(*) FROM user_identity WHERE subject = ?", attempt.sub())).isZero();
        assertThat(ticketRow(attempt.socialTicket()).get("consumed_at")).as("social ticket unconsumed").isNull();
    }

    @Test
    @DisplayName("an expired invite is the typed INVITE_EXPIRED 400 and the social ticket stays unconsumed")
    void should_returnInviteExpired_andKeepTicket_when_inviteExpired() {
        Invite invite = seedInvite();
        jdbcTemplate.update("UPDATE invite_tokens SET expires_at = now() - interval '1 hour' WHERE phone = ?",
                invite.phone());

        Attempt attempt = acceptWithFreshTicket(invite, invite.phone());

        assertThat(attempt.response().getStatusCode().value()).isEqualTo(400);
        assertThat(errorCode(json(attempt.response()))).isEqualTo("INVITE_EXPIRED");
        assertNothingCreatedAndTicketUnconsumed(invite, attempt);
    }

    @Test
    @DisplayName("an already used invite is the typed INVITE_USED 400 and the social ticket stays unconsumed")
    void should_returnInviteUsed_andKeepTicket_when_inviteUsed() {
        Invite invite = seedInvite();
        jdbcTemplate.update("UPDATE invite_tokens SET is_used = true WHERE phone = ?", invite.phone());

        Attempt attempt = acceptWithFreshTicket(invite, invite.phone());

        assertThat(attempt.response().getStatusCode().value()).isEqualTo(400);
        assertThat(errorCode(json(attempt.response()))).isEqualTo("INVITE_USED");
        assertNothingCreatedAndTicketUnconsumed(invite, attempt);
    }

    @Test
    @DisplayName("a revoked invite is the typed INVITE_REVOKED 400 and the social ticket stays unconsumed")
    void should_returnInviteRevoked_andKeepTicket_when_inviteRevoked() {
        Invite invite = seedInvite();
        jdbcTemplate.update("UPDATE invite_tokens SET revoked_at = now(), revoked_reason = 'CANCELLED' "
                + "WHERE phone = ?", invite.phone());

        Attempt attempt = acceptWithFreshTicket(invite, invite.phone());

        assertThat(attempt.response().getStatusCode().value()).isEqualTo(400);
        assertThat(errorCode(json(attempt.response()))).isEqualTo("INVITE_REVOKED");
        assertNothingCreatedAndTicketUnconsumed(invite, attempt);
    }

    @Test
    @DisplayName("a deactivated salon is the typed INVITE_SALON_INACTIVE 409, the invite stays unused and the social ticket unconsumed")
    void should_returnSalonInactive_andKeepTicket_when_salonDeactivated() {
        Invite invite = seedInvite();
        jdbcTemplate.update("UPDATE salons SET is_active = false WHERE id = ?", invite.salonId());

        Attempt attempt = acceptWithFreshTicket(invite, invite.phone());

        assertThat(attempt.response().getStatusCode().value()).isEqualTo(409);
        assertThat(errorCode(json(attempt.response()))).isEqualTo("INVITE_SALON_INACTIVE");
        assertThat(count("SELECT count(*) FROM invite_tokens WHERE phone = ? AND is_used", invite.phone())).isZero();
        assertNothingCreatedAndTicketUnconsumed(invite, attempt);
    }

    @Test
    @DisplayName("a registration ticket for another phone is INVITE_PHONE_MISMATCH, unchanged by the social ticket, which stays unconsumed")
    void should_returnPhoneMismatch_andKeepTicket_when_registrationPhoneDiffers() {
        Invite invite = seedInvite();

        Attempt attempt = acceptWithFreshTicket(invite, newPhone());

        assertThat(attempt.response().getStatusCode().value()).isEqualTo(400);
        assertThat(errorCode(json(attempt.response()))).isEqualTo("INVITE_PHONE_MISMATCH");
        assertNothingCreatedAndTicketUnconsumed(invite, attempt);
        assertThat(count("SELECT count(*) FROM invite_tokens WHERE phone = ? AND is_used", invite.phone())).isZero();
    }

    @Test
    @DisplayName("the invited staff member later signs in with the same Google account: SIGNED_IN as that user")
    void should_signInWithGoogle_afterSocialInviteAccept() {
        Invite invite = seedInvite();
        Attempt attempt = acceptWithFreshTicket(invite, invite.phone());
        assertThat(attempt.response().getStatusCode().value()).as(attempt.response().getBody()).isIn(200, 201);
        UUID staffId = jdbcTemplate.queryForObject("SELECT id FROM users WHERE phone_number = ?", UUID.class,
                invite.phone());

        ResponseEntity<String> signIn = googleSignIn(googleToken(attempt.sub()).rs256());

        assertThat200(signIn);
        assertThat(data(signIn).at("/outcome").asText()).isEqualTo("SIGNED_IN");
        assertThat(data(signIn).at("/auth/userId").asText()).isEqualTo(staffId.toString());
    }

    @Test
    @DisplayName("accepting an invite sends no security notice or mail (B687, B-Q12)")
    void should_recordNoNotice_when_inviteAcceptedSocially() {
        Invite invite = seedInvite();
        Map<String, Object> body = accept(invite, ticketFor(invite.phone()));
        body.put("socialTicket", signupTicket("g-" + UUID.randomUUID()));

        assertThat(post(ACCEPT_URL, body).getStatusCode().value()).isIn(200, 201);

        assertThat(count("SELECT count(*) FROM in_app_notification WHERE type LIKE 'SECURITY_%'")).isZero();
        org.mockito.Mockito.verify(emailNotificationService, org.mockito.Mockito.after(1_000).never())
                .sendContactChangedEmail(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }
}
