package com.beautica.auth.social;

import com.beautica.auth.social.support.AbstractSocialAuthIT;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Registration OTP verify with a social ticket — a taken phone promotes the ticket to ACCOUNT_EXISTS (B672, D4b)")
class RegistrationOtpPromotesTicketIT extends AbstractSocialAuthIT {

    private ResponseEntity<String> verifyWithTicket(String phone, String socialTicket) {
        sendCode(phone);
        return post(VERIFY_URL, Map.of("phone", phone, "code", lastCodeSentTo(phone), "socialTicket", socialTicket));
    }

    @Test
    @DisplayName("the 409 is unchanged and the SIGNUP ticket becomes ACCOUNT_EXISTS bound to the phone's owner")
    void should_promoteTicketAndKeep409_when_phoneTaken() {
        String phone = newPhone();
        UUID owner = seedAccount("CLIENT", null, false, phone, FIXTURE_PASSWORD);
        String ticket = signupTicket("g-" + UUID.randomUUID());

        ResponseEntity<String> response = verifyWithTicket(phone, ticket);

        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(ticketRow(ticket)).containsEntry("purpose", "ACCOUNT_EXISTS").containsEntry("matched_user_id", owner);
    }

    @Test
    @DisplayName("the 409 body is identical with and without a social ticket (no oracle)")
    void should_return409IdenticalBody_withAndWithoutTicket() {
        String phone = newPhone();
        seedAccount("CLIENT", null, false, phone, FIXTURE_PASSWORD);
        sendCode(phone);
        ResponseEntity<String> plain = post(VERIFY_URL, Map.of("phone", phone, "code", lastCodeSentTo(phone)));

        ResponseEntity<String> withTicket = verifyWithTicket(phone, signupTicket("g-" + UUID.randomUUID()));

        assertThat(withTicket.getStatusCode()).isEqualTo(plain.getStatusCode());
        assertThat(json(withTicket).at("/data")).isEqualTo(json(plain).at("/data"));
    }

    @Test
    @DisplayName("an unknown or already-linked ticket changes nothing: still the plain 409")
    void should_ignoreBadTicket_andKeep409() {
        String phone = newPhone();
        seedAccount("CLIENT", null, false, phone, FIXTURE_PASSWORD);

        ResponseEntity<String> response = verifyWithTicket(phone, "no-such-ticket");

        assertThat(response.getStatusCode().value()).isEqualTo(409);
    }

    @Test
    @DisplayName("a free phone with a social ticket verifies normally and leaves the ticket SIGNUP")
    void should_verifyNormally_when_phoneFree() {
        String phone = newPhone();
        String ticket = signupTicket("g-" + UUID.randomUUID());

        ResponseEntity<String> response = verifyWithTicket(phone, ticket);

        assertThat200(response);
        assertThat(ticketRow(ticket)).containsEntry("purpose", "SIGNUP");
    }
}
