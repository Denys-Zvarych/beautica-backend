package com.beautica.auth.social;

import com.beautica.auth.social.support.AbstractSocialAuthIT;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.reset;

@DisplayName("Provider flag matrix — a disabled provider refuses before anything is verified or consumed (B672, D15)")
class SocialFlagMatrixIT extends AbstractSocialAuthIT {

    @MockitoSpyBean
    private SocialProviderGate gate;

    @AfterEach
    void flagBackOn() {
        reset(gate);
    }

    private void flagOff() {
        doReturn(false).when(gate).isEnabled(SocialProvider.GOOGLE);
    }

    private void assertDisabled(ResponseEntity<String> response) {
        assertThat(response.getStatusCode().value()).as("body: %s", response.getBody()).isEqualTo(403);
        assertThat(errorCode(json(response))).isEqualTo("SOCIAL_PROVIDER_DISABLED");
    }

    @Test
    @DisplayName("sign-in with the flag off is 403 BEFORE verification (JWKS untouched) and writes nothing")
    void should_return403BeforeVerification_when_flagOff() {
        flagOff();
        int before = JWKS.requestCount();

        ResponseEntity<String> response = googleSignIn(googleToken().rs256());

        assertDisabled(response);
        assertThat(JWKS.requestCount()).isEqualTo(before);
        assertThat(count("SELECT count(*) FROM auth_replay_guard")).isZero();
        assertThat(count("SELECT count(*) FROM social_signup_ticket")).isZero();
    }

    @Test
    @DisplayName("register, link-login and invite accept with a social ticket are 403 and consume no ticket")
    void should_return403AndKeepTicket_when_flagOffOnTicketRoutes() {
        String signup = signupTicket("g-" + UUID.randomUUID());
        String email = "flag-" + UUID.randomUUID() + "@example.com";
        UUID owner = seedAccount("CLIENT", email, true, null, FIXTURE_PASSWORD);
        String accountExists = data(googleSignIn(googleToken().claim("email", email).rs256())).at("/socialTicket").asText();
        Invite invite = seedInvite();
        String registrationTicket = ticketFor(invite.phone());
        flagOff();

        ResponseEntity<String> register = post(REGISTER_URL, consent(Map.of("socialTicket", signup,
                "registrationTicket", "ignored", "role", "CLIENT", "firstName", "Олена")));
        ResponseEntity<String> link = post(LINK_LOGIN_URL, Map.of("socialTicket", accountExists, "identifier", email,
                "password", FIXTURE_PASSWORD));
        ResponseEntity<String> accept = post("/api/v1/auth/invite/accept", consent(Map.of("token", invite.rawToken(),
                "socialTicket", signup, "firstName", "Олена", "lastName", "Коваль",
                "registrationTicket", registrationTicket)));

        assertDisabled(register);
        assertDisabled(link);
        assertDisabled(accept);
        assertThat(count("SELECT count(*) FROM users WHERE phone_number = ?", invite.phone())).isZero();
        assertThat(ticketRow(signup).get("consumed_at")).isNull();
        assertThat(ticketRow(accountExists).get("consumed_at")).isNull();
        assertThat(ticketRow(accountExists).get("failed_attempts")).isEqualTo(0);
        assertThat(count("SELECT count(*) FROM user_identity WHERE user_id = ?", owner)).isZero();
    }

    @Test
    @DisplayName("a ticket issued before the flag flip is refused 403 while off and works again once the flag is back on")
    void should_workAgain_when_flagSwitchedBackOnWithinTtl() {
        String email = "flip-" + UUID.randomUUID() + "@example.com";
        UUID owner = seedAccount("CLIENT", email, true, null, FIXTURE_PASSWORD);
        String ticket = data(googleSignIn(googleToken().claim("email", email).rs256())).at("/socialTicket").asText();
        Map<String, String> body = Map.of("socialTicket", ticket, "identifier", email, "password", FIXTURE_PASSWORD);
        flagOff();

        ResponseEntity<String> refused = post(LINK_LOGIN_URL, body);
        reset(gate);
        ResponseEntity<String> accepted = post(LINK_LOGIN_URL, body);

        assertDisabled(refused);
        assertThat200(accepted);
        assertThat(count("SELECT count(*) FROM user_identity WHERE user_id = ?", owner)).isOne();
    }

    @Test
    @DisplayName("the phone OTP verify ignores a social ticket while its provider is off: the 409 is unchanged")
    void should_ignoreTicket_when_flagOffOnOtpVerify() {
        String ticket = signupTicket("g-" + UUID.randomUUID());
        String phone = newPhone();
        seedAccount("CLIENT", null, false, phone, FIXTURE_PASSWORD);
        sendCode(phone);
        flagOff();

        ResponseEntity<String> verify = post(VERIFY_URL, Map.of("phone", phone, "code", lastCodeSentTo(phone),
                "socialTicket", ticket));

        assertThat(verify.getStatusCode().value()).isEqualTo(409);
        assertThat(ticketRow(ticket)).containsEntry("purpose", "SIGNUP");
    }

    @Test
    @DisplayName("GET /app/config lists the enabled providers; empty when the flag is off")
    void should_listOnlyEnabledProviders_inAppConfig() {
        JsonNode on = data(restTemplate.getForEntity(APP_CONFIG_URL, String.class));
        flagOff();
        JsonNode off = data(restTemplate.getForEntity(APP_CONFIG_URL, String.class));

        assertThat(on.at("/socialProviders").toString()).isEqualTo("[\"GOOGLE\"]");
        assertThat(off.at("/socialProviders").toString()).isEqualTo("[]");
    }

    @Test
    @DisplayName("reauth with the flag off is allowed (AUTH-119): a no-password account still changes its phone with a fresh Google token")
    void should_allowReauth_when_flagOff() {
        String sub = "g-" + UUID.randomUUID();
        String oldPhone = newPhone();
        String newPhone = newPhone();
        UUID id = seedAccount("CLIENT", null, false, oldPhone, null);
        linkIdentity(id, sub, "a@example.com");
        String access = data(googleSignIn(freshToken(sub))).at("/auth/accessToken").asText();
        postAs(access, "/api/v1/users/me/phone/otp/send", Map.of("phone", newPhone));
        String code = lastCodeSentTo(newPhone);
        String token = freshToken(sub);
        flagOff();

        ResponseEntity<String> response = postAs(access, "/api/v1/users/me/phone/otp/verify", Map.of("phone", newPhone,
                "code", code, "reauthToken", Map.of("provider", "GOOGLE", "token", token)));

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
        assertThat(jdbcTemplate.queryForObject("SELECT phone_number FROM users WHERE id = ?", String.class, id))
                .isEqualTo(newPhone);
        assertThat(googleSignIn(freshToken(sub)).getStatusCode().value()).as("sign-in stays refused").isEqualTo(403);
    }
}
