package com.beautica.auth.social;

import com.beautica.auth.social.support.AbstractSocialAuthIT;
import com.beautica.auth.social.support.OidcTokenFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("POST /auth/social/google — negative token matrix: one byte-identical 401, nothing written (B672, R-BQ2)")
class GoogleSignInNegativeTokenIT extends AbstractSocialAuthIT {

    /** The error envelope minus the per-request {@code requestId}. */
    private JsonNode stable(ResponseEntity<String> response) {
        ObjectNode body = (ObjectNode) json(response);
        body.remove("requestId");
        return body;
    }

    @Test
    @DisplayName("every invalid token shape gets the same 401 body, and writes no ticket and no replay row")
    void should_return401WithIdenticalBody_when_tokenInvalid() {
        long now = clock.instant().getEpochSecond();
        Map<String, Supplier<String>> cases = new LinkedHashMap<>();
        cases.put("wrong aud", () -> googleToken().claim("aud", "someone-else").rs256());
        cases.put("aud array of 2", () -> googleToken()
                .claim("aud", List.of(OidcTokenFixture.GOOGLE_CLIENT_ID, "other")).rs256());
        cases.put("wrong iss", () -> googleToken().claim("iss", "https://evil.example.com").rs256());
        cases.put("expired", () -> googleToken().claim("exp", now - 3600).rs256());
        cases.put("future iat", () -> googleToken().claim("iat", now + 3600).rs256());
        cases.put("iat older than 10 min", () -> googleToken().claim("iat", now - 11 * 60).rs256());
        cases.put("bad signature", () -> googleToken().rs256ByForeignKey());
        cases.put("alg none", () -> googleToken().algNone());
        cases.put("unsigned", () -> googleToken().unsigned());
        cases.put("HS256 with the public key", () -> googleToken().hs256WithPublicKey());
        cases.put("missing sub", () -> googleToken().without("sub").rs256());
        cases.put("missing exp", () -> googleToken().without("exp").rs256());
        cases.put("garbage", () -> "not-a-jwt");

        JsonNode reference = null;
        for (Map.Entry<String, Supplier<String>> entry : cases.entrySet()) {
            ResponseEntity<String> response = googleSignIn(entry.getValue().get());

            assertThat(response.getStatusCode().value()).as(entry.getKey()).isEqualTo(401);
            assertThat(errorCode(json(response))).as(entry.getKey()).isEqualTo("SOCIAL_TOKEN_INVALID");
            reference = reference == null ? stable(response) : reference;
            assertThat(stable(response)).as(entry.getKey()).isEqualTo(reference);
        }

        assertThat(count("SELECT count(*) FROM social_signup_ticket")).isZero();
        assertThat(count("SELECT count(*) FROM auth_replay_guard")).isZero();
        assertThat(count("SELECT count(*) FROM users")).isZero();
    }

    @Test
    @DisplayName("an unknown kid refetches the JWKS exactly once, then is the same 401")
    void should_refetchJwksOnce_when_kidUnknown() {
        int beforeWarmUp = JWKS.requestCount();
        googleSignIn(googleToken().claim("aud", "someone-else").rs256()); // known kid: the cold fetch, nothing written
        assertThat(JWKS.requestCount() - beforeWarmUp).as("warm-up fetched the key set").isEqualTo(1);
        clock.advance(Duration.ofSeconds(61)); // past the once-per-60 s refetch gate; the 1 h key set is still fresh
        String token = googleToken().kid("rotated-away-kid").rs256();
        int before = JWKS.requestCount();

        ResponseEntity<String> response = googleSignIn(token);

        assertThat(response.getStatusCode().value()).isEqualTo(401);
        assertThat(errorCode(json(response))).isEqualTo("SOCIAL_TOKEN_INVALID");
        assertThat(JWKS.requestCount() - before).isEqualTo(1);
    }

    @Test
    @DisplayName("email_verified absent is treated as false: SIGNUP_REQUIRED, not an error")
    void should_returnSignupRequired_when_emailVerifiedAbsent() {
        String confirmed = "ev-" + java.util.UUID.randomUUID() + "@example.com";
        seedAccount("CLIENT", confirmed, true, null, FIXTURE_PASSWORD);

        ResponseEntity<String> response = googleSignIn(
                googleToken().claim("email", confirmed).without("email_verified").rs256());

        assertThat200(response);
        assertThat(data(response).at("/outcome").asText()).isEqualTo("SIGNUP_REQUIRED");
    }

    @Test
    @DisplayName("a blank token is a 400 validation error, never a verifier call")
    void should_return400_when_tokenBlank() {
        int before = JWKS.requestCount();

        ResponseEntity<String> response = googleSignIn("  ");

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(JWKS.requestCount()).isEqualTo(before);
    }

    @Test
    @DisplayName("an over-length token (8193) or ticket (129) is a 400 validation error, never a verifier or ticket lookup")
    void should_return400_when_fieldOverLength() {
        int before = JWKS.requestCount();

        ResponseEntity<String> token = googleSignIn("a".repeat(8193));
        ResponseEntity<String> register = post(REGISTER_URL, java.util.Map.of("socialTicket", "a".repeat(129),
                "registrationTicket", "x", "role", "CLIENT", "firstName", "Олена"));
        ResponseEntity<String> link = post(LINK_LOGIN_URL, java.util.Map.of("socialTicket", "a".repeat(129),
                "identifier", "x@example.com", "password", FIXTURE_PASSWORD));

        assertThat(token.getStatusCode().value()).isEqualTo(400);
        assertThat(register.getStatusCode().value()).isEqualTo(400);
        assertThat(link.getStatusCode().value()).isEqualTo(400);
        assertThat(errorCode(json(token))).isNotEqualTo("SOCIAL_TOKEN_INVALID");
        assertThat(errorCode(json(link))).isNotEqualTo("SOCIAL_TICKET_INVALID");
        assertThat(JWKS.requestCount()).isEqualTo(before);
    }

    @Test
    @DisplayName("X5b — phone OTP verify and invite accept reject a 129-char socialTicket as a validation 400 naming the field")
    void should_return400_when_socialTicketOverLengthOnOtpVerifyAndInviteAccept() {
        String tooLong = "a".repeat(129);

        ResponseEntity<String> otp = post(VERIFY_URL, Map.of("phone", newPhone(), "code", "123456",
                "socialTicket", tooLong));
        ResponseEntity<String> invite = post("/api/v1/auth/invite/accept", consent(Map.of("token", "x",
                "firstName", "Олена", "lastName", "Коваль", "registrationTicket", "x", "socialTicket", tooLong)));

        assertThat(otp.getStatusCode().value()).isEqualTo(400);
        assertThat(otp.getBody()).as("otp body").contains("Social ticket is invalid");
        assertThat(invite.getStatusCode().value()).isEqualTo(400);
        assertThat(invite.getBody()).as("invite body").contains("Social ticket is invalid");
    }

    @Test
    @DisplayName("X5b — a 128-char socialTicket is within the bound: it reaches the service, never a validation 400")
    void should_notFailValidation_when_socialTicketExactlyAtLimit() {
        ResponseEntity<String> response = post(LINK_LOGIN_URL, Map.of("socialTicket", "a".repeat(128),
                "identifier", "x@example.com", "password", FIXTURE_PASSWORD));

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(errorCode(json(response))).isEqualTo("SOCIAL_TICKET_INVALID");
    }

    @Test
    @DisplayName("X5b — a reauthToken.token over 8192 chars is a validation 400 on phone verify and email verify")
    void should_return400_when_reauthTokenOverLengthOnSignedInRoutes() {
        String email = newEmail();
        seedAccount("CLIENT", email, true, null, FIXTURE_PASSWORD);
        String access = accessToken(email);
        Map<String, Object> tooLong = Map.of("provider", "GOOGLE", "token", "a".repeat(8193));

        ResponseEntity<String> phone = postAs(access, "/api/v1/users/me/phone/otp/verify",
                Map.of("phone", newPhone(), "code", "123456", "reauthToken", tooLong));
        ResponseEntity<String> mail = postAs(access, "/api/v1/users/me/email/verify",
                Map.of("email", newEmail(), "code", "123456", "reauthToken", tooLong));

        assertThat(phone.getStatusCode().value()).isEqualTo(400);
        assertThat(phone.getBody()).as("phone body").contains("Token is too long");
        assertThat(mail.getStatusCode().value()).isEqualTo(400);
        assertThat(mail.getBody()).as("email body").contains("Token is too long");
    }

    @Test
    @DisplayName("an unknown /auth/social/x route is not public: anonymous gets 401")
    void should_notBePublic_when_unknownSocialRoute() {
        ResponseEntity<String> response = post("/api/v1/auth/social/x", java.util.Map.of("a", "b"));

        assertThat(response.getStatusCode().value()).isEqualTo(401);
    }
}
