package com.beautica.auth.social;

import com.beautica.auth.social.apple.AppleNotificationController;
import com.beautica.auth.social.apple.AppleNotificationService;
import com.beautica.auth.social.apple.dto.AppleNotificationRequest;
import com.beautica.common.exception.NotFoundException;
import com.beautica.config.SocialAuthProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@TestPropertySource(properties = "app.auth.social.apple.enabled=false")
@DisplayName("Apple OFF but configured — every sign-in and link path is 403; notifications and the revocation job keep running (B674, D9, AUTH-119)")
class AppleDisabledIT extends AbstractAppleIT {

    @Autowired
    private SocialSignupTicketService ticketService;

    @Autowired
    private ProviderRevocationJob job;

    @Autowired
    private AppleNotificationService notificationService;

    private static String sub() {
        return "apple-" + UUID.randomUUID();
    }

    private void assertDisabled(ResponseEntity<String> response) {
        assertThat(response.getStatusCode().value()).as("body: %s", response.getBody()).isEqualTo(403);
        assertThat(errorCode(json(response))).isEqualTo("SOCIAL_PROVIDER_DISABLED");
    }

    private SocialTicketIdentity identity(String sub) {
        return SocialTicketIdentity.of(new SocialProfile(SocialProvider.APPLE, sub, null, false, null, null, null,
                clock.instant(), clock.instant().plus(Duration.ofHours(1))));
    }

    @Test
    @DisplayName("nonce is 403 and issues nothing")
    void should_return403AndIssueNothing_when_nonceRequestedWhileOff() {
        ResponseEntity<String> response = post(APPLE_NONCE_URL, Map.of());

        assertDisabled(response);
        assertThat(count("SELECT count(*) FROM auth_replay_guard")).isZero();
    }

    @Test
    @DisplayName("sign-in is 403 BEFORE any verification: Apple's JWKS and token endpoint are untouched, nothing is written")
    void should_return403BeforeVerification_when_signInWhileOff() {
        Map<String, Object> body = new HashMap<>();
        body.put("identityToken", appleToken(sub(), "n").rs256());
        body.put("authorizationCode", "code-1");
        body.put("rawNonce", "n");

        ResponseEntity<String> response = post(APPLE_URL, body);

        assertDisabled(response);
        assertThat(APPLE.jwksCount()).isZero();
        assertThat(APPLE.tokenCount()).isZero();
        assertThat(count("SELECT count(*) FROM auth_replay_guard")).isZero();
        assertThat(count("SELECT count(*) FROM social_signup_ticket")).isZero();
    }

    @Test
    @DisplayName("the Settings link is 403 and links nothing")
    void should_return403_when_linkWhileOff() {
        Account account = passwordAccount("CLIENT");
        Map<String, Object> body = new HashMap<>();
        body.put("identityToken", "t");
        body.put("rawNonce", "n");
        body.put("currentPassword", FIXTURE_PASSWORD);

        ResponseEntity<String> response = postAs(account.accessToken(), APPLE_LINK_URL, body);

        assertDisabled(response);
        assertThat(identityCount(account.id())).isZero();
        assertThat(APPLE.jwksCount()).isZero();
    }

    @Test
    @DisplayName("register and link-login with an Apple ticket are 403 and consume no ticket")
    void should_return403AndKeepTickets_when_appleTicketUsedWhileOff() {
        String signup = ticketService.issueSignup(identity(sub()));
        String email = newEmail();
        UUID owner = seedAccount("CLIENT", email, true, null, FIXTURE_PASSWORD);
        String accountExists = ticketService.issueAccountExists(identity(sub()), owner);

        ResponseEntity<String> register = post(REGISTER_URL, consent(Map.of("socialTicket", signup,
                "registrationTicket", "ignored", "role", "CLIENT", "firstName", "Олена")));
        ResponseEntity<String> link = post(LINK_LOGIN_URL, Map.of("socialTicket", accountExists, "identifier", email,
                "password", FIXTURE_PASSWORD));

        assertDisabled(register);
        assertDisabled(link);
        assertThat(ticketRow(signup).get("consumed_at")).isNull();
        assertThat(ticketRow(accountExists).get("consumed_at")).isNull();
        assertThat(ticketRow(accountExists).get("failed_attempts")).isEqualTo(0);
        assertThat(identityCount(owner)).isZero();
    }

    @Test
    @DisplayName("notifications are still processed: consent-revoked removes the Apple identity")
    void should_processNotification_when_appleOffButConfigured() {
        String sub = sub();
        Account account = passwordAppleAccount(sub, CLIENT_ID, REFRESH_TOKEN);

        ResponseEntity<String> response = notify(notification("consent-revoked", sub).rs256());

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
        assertThat(identityCount(account.id())).isZero();
        assertThat(count("SELECT count(*) FROM users WHERE id = ?", account.id())).isOne();
    }

    @Test
    @DisplayName("the revocation job still runs on its schedule entry point: a due row is revoked at Apple and deleted")
    void should_revokeDueRow_when_scheduledRunWhileOff() {
        queueRow(CLIENT_ID, sub(), REFRESH_TOKEN, 0);

        job.scheduledRun();

        assertThat(APPLE.revokeCount()).isOne();
        assertThat(queueSize()).isZero();
    }

    @Test
    @DisplayName("Google ON with Apple OFF: /app/config lists only GOOGLE and Google sign-in works")
    void should_listOnlyGoogleAndKeepGoogleWorking_when_appleOff() {
        JsonNode config = data(restTemplate.getForEntity(APP_CONFIG_URL, String.class));

        ResponseEntity<String> google = googleSignIn(googleToken().rs256());

        assertThat(config.at("/socialProviders").toString()).isEqualTo("[\"GOOGLE\"]");
        assertThat200(google);
        assertThat(data(google).at("/outcome").asText()).isEqualTo("SIGNUP_REQUIRED");
    }

    @Test
    @DisplayName("Apple NOT configured (no team-id): the notifications endpoint is 404 Not Found")
    void should_throwNotFound_when_appleNotConfigured() {
        SocialAuthProperties unconfigured = new SocialAuthProperties(
                new SocialAuthProperties.Google(false, "", SocialAuthProperties.GOOGLE_JWKS_URL),
                SocialAuthProperties.Apple.off(), Duration.ofMinutes(10), Duration.ofMinutes(5),
                Duration.ofMinutes(15), 5, "", "", 1, false, false);
        AppleNotificationController controller = new AppleNotificationController(unconfigured, notificationService);

        assertThatThrownBy(() -> controller.receive(new AppleNotificationRequest(notification("consent-revoked", "s").rs256())))
                .isInstanceOf(NotFoundException.class);
        assertThat(APPLE.jwksCount()).as("the payload is never verified").isZero();
    }

    @Test
    @DisplayName("with Apple off an existing Apple identity is listed and can be unlinked (B687, B-Q13)")
    void should_listAndUnlinkApple_when_appleOff() {
        Account account = passwordAccount("CLIENT");
        linkAppleIdentity(account.id(), "a-" + java.util.UUID.randomUUID(), "x@privaterelay.appleid.com");

        assertThat(list(account.accessToken()).getBody()).contains("APPLE");
        assertThat200(unlink(account.accessToken(), "APPLE", FIXTURE_PASSWORD, null));
        assertThat(identityCount(account.id())).isZero();
    }

    @Test
    @DisplayName("with Apple off a notification without exp is still processed (B687)")
    void should_processNotificationWithoutExp_when_appleOff() {
        String sub = sub();
        Account account = passwordAppleAccount(sub, CLIENT_ID, REFRESH_TOKEN);

        ResponseEntity<String> response = notify(notification("consent-revoked", sub).without("exp").rs256());

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
        assertThat(identityCount(account.id())).isZero();
    }
}
