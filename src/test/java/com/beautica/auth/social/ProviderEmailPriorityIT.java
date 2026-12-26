package com.beautica.auth.social;

import com.beautica.auth.social.dto.EmailOutcome;
import com.beautica.notification.service.ContactChangeKind;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

@DisplayName("Google and Apple both linked — the most recently linked qualifying email wins (B689 UD4)")
class ProviderEmailPriorityIT extends AbstractAppleIT {

    @Autowired
    private ProviderEmailAdopter adopter;

    private Account account() {
        Account account = passwordAccount("CLIENT");
        jdbcTemplate.update("UPDATE users SET phone_number = ?, phone_verified_at = now() WHERE id = ?",
                newPhone(), account.id());
        return account;
    }

    private void linkGmail(Account account, String email) {
        ResponseEntity<String> response = link(account.accessToken(),
                googleToken().claim("email", email).rs256(), FIXTURE_PASSWORD, null);
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
        clock.advance(Duration.ofSeconds(1));
    }

    private void linkRelay(Account account, String email) {
        String sub = "a-" + UUID.randomUUID();
        String nonce = issueNonce();
        exchangeReturns(sub, CLIENT_ID, REFRESH_TOKEN);
        ResponseEntity<String> response = postAs(account.accessToken(), APPLE_LINK_URL, Map.of(
                "identityToken", appleToken(sub, nonce).claim("email", email).rs256(),
                "authorizationCode", "code-" + UUID.randomUUID(), "rawNonce", nonce,
                "currentPassword", FIXTURE_PASSWORD));
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
        clock.advance(Duration.ofSeconds(1));
    }

    private Map<String, Object> user(UUID id) {
        return jdbcTemplate.queryForMap("SELECT email, email_source, manual_email FROM users WHERE id = ?", id);
    }

    private static String gmail() {
        return "y-" + UUID.randomUUID() + "@gmail.com";
    }

    private static String relay() {
        return "r-" + UUID.randomUUID() + "@privaterelay.appleid.com";
    }

    private void assertTakenOver(Account account, String email, String source, String noticed) {
        assertThat(user(account.id())).containsEntry("email", email).containsEntry("email_source", source)
                .containsEntry("manual_email", account.email());
        verify(emailNotificationService, timeout(MAIL_WAIT_MS))
                .sendContactChangedEmail(eq(noticed), eq(ContactChangeKind.EMAIL), any());
    }

    @Test
    @DisplayName("Apple linked after Google takes the email")
    void should_useApple_when_appleLinkedAfterGoogle() {
        Account account = account();
        String google = gmail();
        String apple = relay();

        linkGmail(account, google);
        linkRelay(account, apple);

        assertTakenOver(account, apple, "APPLE", google);
    }

    @Test
    @DisplayName("Google linked after Apple takes the email")
    void should_useGoogle_when_googleLinkedAfterApple() {
        Account account = account();
        String google = gmail();
        String apple = relay();

        linkRelay(account, apple);
        linkGmail(account, google);

        assertTakenOver(account, google, "GOOGLE", apple);
    }

    @Test
    @DisplayName("a later Apple link with forwarding off leaves Google")
    void should_keepGoogle_when_laterAppleRelayIsDisabled() {
        Account account = account();
        String google = gmail();
        linkGmail(account, google);
        linkAppleIdentity(account.id(), "a-" + UUID.randomUUID(), relay(), true, clock.instant());

        EmailOutcome outcome = adopter.adopt(account.id(), SocialProvider.APPLE,
                ProviderEmailAdopter.Mode.SETTINGS_LINK).outcome();

        assertThat(outcome).isEqualTo(EmailOutcome.UNCHANGED);
        assertThat(user(account.id())).containsEntry("email", google).containsEntry("email_source", "GOOGLE");
    }

    @Test
    @DisplayName("a later Apple link with a real address leaves Google")
    void should_keepGoogle_when_laterAppleEmailIsARealAddress() {
        Account account = account();
        String google = gmail();
        linkGmail(account, google);

        linkRelay(account, "real-" + UUID.randomUUID() + "@icloud.com");

        assertThat(user(account.id())).containsEntry("email", google).containsEntry("email_source", "GOOGLE");
    }
}
