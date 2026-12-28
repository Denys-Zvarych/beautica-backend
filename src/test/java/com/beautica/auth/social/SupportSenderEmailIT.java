package com.beautica.auth.social;

import com.beautica.support.ClientIpHeaders;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;

@DisplayName("Support form: the sender is the account's confirmed email at send time, not the token's (B689 D13)")
class SupportSenderEmailIT extends AbstractIdentityIT {

    private String senderOf(String token) {
        clearInvocations(emailService);
        HttpHeaders headers = bearer(token);
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        ClientIpHeaders.set(headers, clientIp());
        HttpHeaders part = new HttpHeaders();
        part.setContentType(MediaType.APPLICATION_JSON);
        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("request", new HttpEntity<>(new ByteArrayResource(
                "{\"subject\":\"Booking\",\"message\":\"Please help me, my booking is stuck.\"}"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)), part));
        ResponseEntity<String> response = restTemplate.exchange("/api/v1/support/contact", HttpMethod.POST,
                new HttpEntity<>(body, headers), String.class);
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(202);
        ArgumentCaptor<String> sender = ArgumentCaptor.forClass(String.class);
        verify(emailService).sendSupportContactEmail(eq(SUPPORT_INBOX), any(), sender.capture(), any(), any(), any());
        return sender.getValue();
    }

    @Test
    @DisplayName("a token issued before the link sends from the adopted email")
    void should_useTheAdoptedEmail_when_tokenWasIssuedBeforeTheLink() {
        Account account = passwordAccount("CLIENT");
        String google = "y-" + UUID.randomUUID() + "@gmail.com";
        assertThat(senderOf(account.accessToken())).isEqualTo(account.email());

        assertThat(link(account.accessToken(), googleToken().claim("email", google).rs256(), FIXTURE_PASSWORD, null)
                .getStatusCode().value()).isEqualTo(201);
        clock.advance(Duration.ofSeconds(1));

        assertThat(senderOf(account.accessToken())).isEqualTo(google);
    }

    @Test
    @DisplayName("the sign-up token sends from the email adopted after it was issued")
    void should_useTheAdoptedEmail_when_sentWithTheSignUpToken() {
        String google = "y-" + UUID.randomUUID() + "@gmail.com";
        String socialTicket = data(googleSignIn(googleToken()
                .claim("email", google).claim("email_verified", true).rs256())).at("/socialTicket").asText();
        ResponseEntity<String> registered = post(REGISTER_URL, consent(Map.of("socialTicket", socialTicket,
                "registrationTicket", ticketFor(newPhone()), "role", "CLIENT", "firstName", "Олена")));
        assertThat(registered.getStatusCode().value()).as(registered.getBody()).isEqualTo(201);

        assertThat(senderOf(data(registered).at("/accessToken").asText())).isEqualTo(google);
    }

    @Test
    @DisplayName("an unconfirmed email is not used as the sender")
    void should_sendNoAddress_when_emailIsUnconfirmed() {
        Account account = passwordAccount("CLIENT");
        jdbcTemplate.update("UPDATE users SET email_verified = false WHERE id = ?", account.id());

        assertThat(senderOf(account.accessToken())).isNull();
    }
}
