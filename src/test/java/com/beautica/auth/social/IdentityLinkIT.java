package com.beautica.auth.social;

import com.beautica.auth.social.support.OidcTokenFixture;
import com.beautica.notification.service.ContactChangeKind;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

@DisplayName("POST /users/me/identities/google — link Google with step-up (B673, D2)")
class IdentityLinkIT extends AbstractIdentityIT {

    @MockitoSpyBean
    private SocialProviderGate gate;

    private String newGoogleToken(String sub, String email) {
        return googleToken(sub).claim("email", email).claim("nonce", UUID.randomUUID().toString()).rs256();
    }

    @Test
    @DisplayName("a password account links with the right password: 201, masked email, notice recorded, no session ended, Google signs in")
    void should_link_when_passwordCorrect() {
        Account account = passwordAccount("CLIENT");
        String sub = "g-" + UUID.randomUUID();

        ResponseEntity<String> response = link(account.accessToken(), newGoogleToken(sub, "olena@gmail.com"),
                FIXTURE_PASSWORD, null);

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
        assertThat(data(response).at("/provider").asText()).isEqualTo("GOOGLE");
        assertThat(data(response).at("/email").asText()).isEqualTo("o***@gmail.com");
        assertThat(data(response).at("/linkedAt").asText()).isNotBlank();
        assertThat(identityCount(account.id())).isOne();
        assertThat(count("SELECT count(*) FROM in_app_notification WHERE recipient_user_id = ? "
                + "AND type = 'SECURITY_IDENTITY_LINKED'", account.id())).isOne();
        verify(emailNotificationService, timeout(MAIL_WAIT_MS)).sendContactChangedEmail(eq(account.email()),
                eq(ContactChangeKind.IDENTITY_LINKED), eq("Google o***@gmail.com"), anyString());
        assertThat(list(account.accessToken()).getStatusCode().value()).as("link ends no session").isEqualTo(200);
        ResponseEntity<String> signIn = googleSignIn(newGoogleToken(sub, "olena@gmail.com"));
        assertThat(data(signIn).at("/outcome").asText()).isEqualTo("SIGNED_IN");
        assertThat(data(signIn).at("/auth/userId").asText()).isEqualTo(account.id().toString());
    }

    @ParameterizedTest(name = "role {0} can link")
    @ValueSource(strings = {"CLIENT", "SALON_OWNER", "SALON_ADMIN", "SALON_MASTER", "INDEPENDENT_MASTER"})
    @DisplayName("every role can link")
    void should_link_when_anyRole(String role) {
        Account account = passwordAccount(role);

        ResponseEntity<String> response = link(account.accessToken(),
                newGoogleToken("g-" + UUID.randomUUID(), "role@gmail.com"), FIXTURE_PASSWORD, null);

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
    }

    @Test
    @DisplayName("a wrong password is 400 CURRENT_PASSWORD_INVALID and links nothing")
    void should_return400_when_passwordWrong() {
        Account account = passwordAccount("CLIENT");

        ResponseEntity<String> response = link(account.accessToken(),
                newGoogleToken("g-" + UUID.randomUUID(), "x@gmail.com"), "Wrong!Passw0rd#", null);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(errorCode(json(response))).isEqualTo("CURRENT_PASSWORD_INVALID");
        assertThat(identityCount(account.id())).isZero();
    }

    @Test
    @DisplayName("a bad Google token on this signed-in route is 400 SOCIAL_TOKEN_INVALID, never 401")
    void should_return400NotUnauthorized_when_tokenInvalid() {
        Account account = passwordAccount("CLIENT");
        String sub = "g-" + UUID.randomUUID();
        String wrongAudience = googleToken(sub).claim("aud", "someone-else").rs256();
        String expired = OidcTokenFixture.google(clock.instant().minus(Duration.ofHours(3))).claim("sub", sub).rs256();
        String algNone = googleToken(sub).algNone();

        for (String bad : new String[]{wrongAudience, expired, algNone, "not-a-jwt"}) {
            ResponseEntity<String> response = link(account.accessToken(), bad, FIXTURE_PASSWORD, null);

            assertThat(response.getStatusCode().value()).isEqualTo(400);
            assertThat(errorCode(json(response))).isEqualTo("SOCIAL_TOKEN_INVALID");
        }
        assertThat(identityCount(account.id())).isZero();
    }

    @Test
    @DisplayName("a replayed Google token is 400 SOCIAL_TOKEN_INVALID")
    void should_return400_when_tokenReplayed() {
        Account first = passwordAccount("CLIENT");
        Account second = passwordAccount("CLIENT");
        String token = newGoogleToken("g-" + UUID.randomUUID(), "r@gmail.com");
        assertThat(link(first.accessToken(), token, FIXTURE_PASSWORD, null).getStatusCode().value()).isEqualTo(201);

        ResponseEntity<String> replay = link(second.accessToken(), token, FIXTURE_PASSWORD, null);

        assertThat(replay.getStatusCode().value()).isEqualTo(400);
        assertThat(errorCode(json(replay))).isEqualTo("SOCIAL_TOKEN_INVALID");
    }

    @Test
    @DisplayName("a sub already on another account is 409 IDENTITY_IN_USE")
    void should_return409InUse_when_subOnAnotherAccount() {
        Account owner = passwordAccount("CLIENT");
        String sub = "g-" + UUID.randomUUID();
        linkIdentity(owner.id(), sub, "owner@gmail.com");
        Account other = passwordAccount("CLIENT");

        ResponseEntity<String> response = link(other.accessToken(), newGoogleToken(sub, "owner@gmail.com"),
                FIXTURE_PASSWORD, null);

        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(errorCode(json(response))).isEqualTo("IDENTITY_IN_USE");
        assertThat(identityCount(other.id())).isZero();
    }

    @Test
    @DisplayName("a second Google on the same account is 409 IDENTITY_ALREADY_LINKED")
    void should_return409AlreadyLinked_when_accountHasGoogle() {
        Account account = passwordAndGoogleAccount();

        ResponseEntity<String> response = link(account.accessToken(),
                newGoogleToken("g-" + UUID.randomUUID(), "second@gmail.com"), FIXTURE_PASSWORD, null);

        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(errorCode(json(response))).isEqualTo("IDENTITY_ALREADY_LINKED");
        assertThat(identityCount(account.id())).isOne();
    }

    @Test
    @DisplayName("a no-password account with a stale reauth token is 400 REAUTH_INVALID")
    void should_return400Reauth_when_reauthTokenStale() {
        Account account = googleOnlyAccount();
        String stale = OidcTokenFixture.google(clock.instant().minus(Duration.ofMinutes(7)))
                .claim("sub", account.sub()).claim("nonce", UUID.randomUUID().toString()).rs256();

        ResponseEntity<String> response = link(account.accessToken(),
                newGoogleToken("g-" + UUID.randomUUID(), "new@gmail.com"), null, googleReauth(stale));

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(errorCode(json(response))).isEqualTo("REAUTH_INVALID");
    }

    @Test
    @DisplayName("with the flag off the link is 403 SOCIAL_PROVIDER_DISABLED and writes nothing")
    void should_return403_when_flagOff() {
        Account account = passwordAccount("CLIENT");
        doReturn(false).when(gate).isEnabled(SocialProvider.GOOGLE);
        try {
            ResponseEntity<String> response = link(account.accessToken(),
                    newGoogleToken("g-" + UUID.randomUUID(), "off@gmail.com"), FIXTURE_PASSWORD, null);

            assertThat(response.getStatusCode().value()).isEqualTo(403);
            assertThat(errorCode(json(response))).isEqualTo("SOCIAL_PROVIDER_DISABLED");
            assertThat(identityCount(account.id())).isZero();
        } finally {
            reset(gate);
        }
    }

    @Test
    @DisplayName("without a token the link is 401")
    void should_return401_when_notSignedIn() {
        ResponseEntity<String> response = post(LINK_URL, java.util.Map.of("idToken", "x"));

        assertThat(response.getStatusCode().value()).isEqualTo(401);
    }

    @org.springframework.beans.factory.annotation.Autowired
    private io.micrometer.core.instrument.MeterRegistry meterRegistry;

    @Test
    @DisplayName("B682: a bad token on link is counted on the LINK route")
    void should_countLinkRoute_when_tokenBad() {
        Account account = passwordAccount("CLIENT");
        var before = meterRegistry.find("social.token.rejected").tags("route", "LINK").counters().stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count).sum();

        assertThat(link(account.accessToken(), "garbage", FIXTURE_PASSWORD, null).getStatusCode().value())
                .isEqualTo(400);

        assertThat(meterRegistry.find("social.token.rejected").tags("route", "LINK").counters().stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count).sum() - before).isEqualTo(1);
    }
}
