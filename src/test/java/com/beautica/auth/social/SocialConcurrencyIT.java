package com.beautica.auth.social;

import com.beautica.auth.social.support.AbstractSocialAuthIT;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties = "spring.datasource.hikari.maximum-pool-size=40")
@DisplayName("Social sign-in under a race — one winner, no duplicates, no 500 (B672)")
class SocialConcurrencyIT extends AbstractSocialAuthIT {

    @Test
    @DisplayName("the same ID token sent twice at once is accepted exactly once")
    void should_acceptSameTokenOnce_whenSentTwiceAtOnce() throws Exception {
        String sub = "g-" + UUID.randomUUID();
        linkIdentity(seedAccount("CLIENT", null, false, newPhone(), null), sub, "a@example.com");
        String token = googleToken(sub).rs256();

        List<ResponseEntity<String>> out = together(List.of(() -> googleSignIn(token), () -> googleSignIn(token)));

        assertThat(out).extracting(r -> r.getStatusCode().value()).containsExactlyInAnyOrder(200, 401);
    }

    @Test
    @DisplayName("one SIGNUP ticket registered twice at once creates exactly one account and one identity")
    void should_createOneAccount_whenSameSocialTicketRegisteredTwice() throws Exception {
        String sub = "g-" + UUID.randomUUID();
        String social = signupTicket(sub);
        String phoneA = newPhone();
        String phoneB = newPhone();
        Map<String, Object> a = registerBody(social, ticketFor(phoneA));
        Map<String, Object> b = registerBody(social, ticketFor(phoneB));

        List<ResponseEntity<String>> out = together(List.of(() -> post(REGISTER_URL, a), () -> post(REGISTER_URL, b)));

        assertThat(out).extracting(r -> r.getStatusCode().value()).containsOnlyOnce(201)
                .allMatch(code -> code == 201 || code == 400 || code == 409);
        assertThat(count("SELECT count(*) FROM user_identity WHERE subject = ?", sub)).isOne();
    }

    @Test
    @DisplayName("one ACCOUNT_EXISTS ticket link-logged-in twice at once links once")
    void should_linkOnce_whenLinkLoginSentTwice() throws Exception {
        String email = "cc-" + UUID.randomUUID() + "@example.com";
        UUID owner = seedAccount("CLIENT", email, true, null, FIXTURE_PASSWORD);
        String ticket = data(googleSignIn(googleToken().claim("email", email).rs256())).at("/socialTicket").asText();
        Map<String, String> body = Map.of("socialTicket", ticket, "identifier", email, "password", FIXTURE_PASSWORD);

        List<ResponseEntity<String>> out = together(List.of(() -> post(LINK_LOGIN_URL, body),
                () -> post(LINK_LOGIN_URL, body)));

        assertThat(out).extracting(r -> r.getStatusCode().value()).containsOnlyOnce(200)
                .allMatch(code -> code == 200 || code == 400 || code == 409);
        assertThat(count("SELECT count(*) FROM user_identity WHERE user_id = ?", owner)).isOne();
    }

    @Test
    @DisplayName("two sign-ups with two tickets of the SAME sub at once: one 201, one 409 IDENTITY_IN_USE, one account, one identity, no orphan user")
    void should_createOneAccount_whenSameSubRegisteredTwiceAtOnce() throws Exception {
        String sub = "g-" + UUID.randomUUID();
        String ticketA = signupTicket(sub);
        String ticketB = signupTicket(sub);
        String phoneA = newPhone();
        String phoneB = newPhone();
        Map<String, Object> a = registerBody(ticketA, ticketFor(phoneA));
        Map<String, Object> b = registerBody(ticketB, ticketFor(phoneB));

        List<ResponseEntity<String>> out = together(List.of(() -> post(REGISTER_URL, a), () -> post(REGISTER_URL, b)));

        assertThat(out).extracting(r -> r.getStatusCode().value()).as("bodies: %s", out)
                .containsExactlyInAnyOrder(201, 409);
        assertThat(out).filteredOn(r -> r.getStatusCode().value() == 409)
                .extracting(r -> errorCode(json(r))).containsExactly("IDENTITY_IN_USE");
        assertThat(count("SELECT count(*) FROM user_identity WHERE subject = ?", sub)).isOne();
        assertThat(count("SELECT count(*) FROM users WHERE phone_number IN (?, ?)", phoneA, phoneB))
                .as("no orphan users row from the loser").isOne();
    }

    private Map<String, Object> registerBody(String social, String registrationTicket) {
        return new HashMap<>(consent(Map.of("socialTicket", social, "registrationTicket", registrationTicket,
                "role", "CLIENT", "firstName", "Олена")));
    }
}
