package com.beautica.auth.social;

import com.beautica.auth.social.support.AbstractSocialAuthIT;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("POST /auth/social/register — one transaction: a late failure leaves no user and both tickets usable (B672, D16)")
class SocialRegisterAtomicityIT extends AbstractSocialAuthIT {

    @Test
    @DisplayName("an identity-link failure after the user insert rolls back the user, the refresh token and both tickets")
    void should_rollBackEverything_when_identityLinkFails() {
        String phone = newPhone();
        String registrationTicket = ticketFor(phone);
        String social = signupTicket("g-" + UUID.randomUUID());
        String sub = (String) ticketRow(social).get("subject");
        UUID squatter = seedAccount("CLIENT", null, false, newPhone(), null);
        linkIdentity(squatter, sub, "x@example.com");
        Map<String, Object> body = new HashMap<>(consent(Map.of("socialTicket", social,
                "registrationTicket", registrationTicket, "role", "CLIENT", "firstName", "Олена")));

        ResponseEntity<String> failed = post(REGISTER_URL, body);
        assertThat(count("SELECT count(*) FROM users WHERE phone_number = ?", phone)).isZero();
        assertThat(ticketRow(social).get("consumed_at")).isNull();
        jdbcTemplate.update("DELETE FROM user_identity WHERE user_id = ?", squatter);
        ResponseEntity<String> retried = post(REGISTER_URL, body);

        assertThat(failed.getStatusCode().value()).isEqualTo(409);
        assertThat(retried.getStatusCode().value()).as(retried.getBody()).isEqualTo(201);
        assertThat(count("SELECT count(*) FROM users WHERE phone_number = ?", phone)).isOne();
        assertThat(count("SELECT count(*) FROM user_identity WHERE subject = ?", sub)).isOne();
    }
}
