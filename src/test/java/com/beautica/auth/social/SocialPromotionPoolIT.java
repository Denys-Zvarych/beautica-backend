package com.beautica.auth.social;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;

import com.beautica.auth.social.support.AbstractSocialAuthIT;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = {
        "spring.datasource.hikari.maximum-pool-size=2",
        "spring.datasource.hikari.connection-timeout=5000"})
@DisplayName("phone-verify 409 promotes the social ticket without holding two connections (B687, D3)")
class SocialPromotionPoolIT extends AbstractSocialAuthIT {

    @MockitoSpyBean
    private SocialTicketPromoter socialTicketPromoter;

    private record Attempt(String phone, UUID owner, String ticket, Map<String, String> body) {
    }

    private Attempt attempt() {
        String phone = newPhone();
        UUID owner = seedAccount("CLIENT", null, false, phone, FIXTURE_PASSWORD);
        String ticket = signupTicket("g-" + UUID.randomUUID());
        sendCode(phone);
        return new Attempt(phone, owner, ticket,
                Map.of("phone", phone, "code", lastCodeSentTo(phone), "socialTicket", ticket));
    }

    @Test
    void should_answer409ToEveryone_when_fourPromotionsRunOnATwoConnectionPool() throws Exception {
        List<Attempt> attempts = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            attempts.add(attempt());
        }
        List<Callable<ResponseEntity<String>>> calls = new ArrayList<>();
        attempts.forEach(a -> calls.add(() -> post(VERIFY_URL, a.body())));

        List<ResponseEntity<String>> results = together(calls);

        assertThat(results).extracting(r -> r.getStatusCode().value()).containsOnly(409);
        attempts.forEach(a -> assertThat(ticketRow(a.ticket()))
                .containsEntry("purpose", "ACCOUNT_EXISTS").containsEntry("matched_user_id", a.owner()));
        assertThat(post(VERIFY_URL, attempts.get(0).body()).getStatusCode().value()).as("same code retried")
                .isEqualTo(409);
    }

    @Test
    void should_keepTheSame409_when_promotionThrows(CapturedOutput output) {
        Attempt plain = attempt();
        ResponseEntity<String> expected = post(VERIFY_URL, Map.of("phone", plain.phone(), "code", plain.body().get("code")));
        Attempt failing = attempt();
        doThrow(new IllegalStateException("boom")).when(socialTicketPromoter).promote(anyString(), any());

        ResponseEntity<String> response = post(VERIFY_URL, failing.body());

        assertThat(response.getStatusCode()).isEqualTo(expected.getStatusCode());
        assertThat(json(response).at("/data")).isEqualTo(json(expected).at("/data"));
        assertThat(json(response).at("/message")).isEqualTo(json(expected).at("/message"));
        assertThat(ticketRow(failing.ticket())).containsEntry("purpose", "SIGNUP");
        assertThat(output).contains("social_ticket_promote_failed reason=IllegalStateException");
    }
}
