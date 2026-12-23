package com.beautica.auth.social;

import com.beautica.auth.social.support.OidcTokenFixture;
import com.beautica.common.security.jwks.JwksKeyCache;
import com.beautica.config.SocialAuthProperties;
import com.beautica.support.MutableTestClock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("GoogleTokenVerifier — Google issuers, claim mapping, client-id binding (B671)")
class GoogleTokenVerifierTest {

    private static final Instant NOW = Instant.parse("2026-12-19T12:00:00Z");

    private final MutableTestClock clock = new MutableTestClock(NOW);

    private GoogleTokenVerifier verifier(String clientId) {
        SocialAuthProperties props = new SocialAuthProperties(
                new SocialAuthProperties.Google(false, clientId, SocialAuthProperties.GOOGLE_JWKS_URL),
                SocialAuthProperties.Apple.off(), Duration.ofMinutes(10), Duration.ofMinutes(5),
                Duration.ofMinutes(15), 5, "", "", 1, false, false);
        JwksKeyCache keys = new JwksKeyCache("google", () -> JwksKeyCache.Fetched.withoutMaxAge(
                Map.of(OidcTokenFixture.KID, OidcTokenFixture.publicKey())), JwksKeyCache.Options.cacheControl(),
                clock);
        return new GoogleTokenVerifier(new OidcIdTokenVerifier(), props, clock, keys);
    }

    private GoogleTokenVerifier verifier() {
        return verifier(OidcTokenFixture.GOOGLE_CLIENT_ID);
    }

    @ParameterizedTest(name = "issuer {0} is accepted")
    @ValueSource(strings = {"accounts.google.com", "https://accounts.google.com"})
    void should_acceptBothIssuerSpellings(String issuer) {
        SocialProfile profile = verifier().verify(OidcTokenFixture.google(NOW).claim("iss", issuer).rs256());

        assertThat(profile.provider()).isEqualTo(SocialProvider.GOOGLE);
        assertThat(profile.subject()).isEqualTo("google-sub-1");
    }

    @Test
    @DisplayName("an issuer that merely contains accounts.google.com is rejected")
    void should_rejectLookalikeIssuer() {
        String jwt = OidcTokenFixture.google(NOW).claim("iss", "https://accounts.google.com.evil.example").rs256();

        assertThatThrownBy(() -> verifier().verify(jwt)).isInstanceOf(SocialTokenInvalidException.class);
    }

    @Test
    @DisplayName("email, names and verified flag are mapped")
    void should_mapClaims() {
        SocialProfile profile = verifier().verify(OidcTokenFixture.google(NOW).rs256());

        assertThat(profile.email()).isEqualTo("ann@example.com");
        assertThat(profile.emailVerified()).isTrue();
        assertThat(profile.givenName()).isEqualTo("Ann");
        assertThat(profile.familyName()).isEqualTo("Koval");
        assertThat(profile.fullName()).isEqualTo("Ann Koval");
    }

    @Test
    @DisplayName("email_verified as the string \"true\" counts as verified")
    void should_treatStringTrueAsVerified() {
        assertThat(verifier().verify(OidcTokenFixture.google(NOW).claim("email_verified", "true").rs256())
                .emailVerified()).isTrue();
    }

    @Test
    @DisplayName("email_verified false, \"false\", absent or junk is not verified")
    void should_notTreatOtherValuesAsVerified() {
        assertThat(verifier().verify(OidcTokenFixture.google(NOW).claim("email_verified", false).rs256())
                .emailVerified()).isFalse();
        assertThat(verifier().verify(OidcTokenFixture.google(NOW).claim("email_verified", "false").rs256())
                .emailVerified()).isFalse();
        assertThat(verifier().verify(OidcTokenFixture.google(NOW).without("email_verified").rs256())
                .emailVerified()).isFalse();
        assertThat(verifier().verify(OidcTokenFixture.google(NOW).claim("email_verified", 1).rs256())
                .emailVerified()).isFalse();
    }

    @Test
    @DisplayName("missing email and names map to null")
    void should_mapMissingOptionalClaimsToNull() {
        SocialProfile profile = verifier().verify(OidcTokenFixture.google(NOW).without("email")
                .without("given_name").without("family_name").without("name").rs256());

        assertThat(profile.email()).isNull();
        assertThat(profile.givenName()).isNull();
        assertThat(profile.familyName()).isNull();
        assertThat(profile.fullName()).isNull();
    }

    @Test
    @DisplayName("hd is ignored")
    void should_ignoreHostedDomain() {
        SocialProfile profile = verifier().verify(OidcTokenFixture.google(NOW).claim("hd", "corp.example").rs256());

        assertThat(profile.subject()).isEqualTo("google-sub-1");
    }

    @Test
    @DisplayName("a token for another client ID is rejected; an unconfigured (empty) client ID rejects everything")
    void should_bindToConfiguredClientId() {
        String jwt = OidcTokenFixture.google(NOW).rs256();

        assertThatThrownBy(() -> verifier("another.apps.googleusercontent.com").verify(jwt))
                .isInstanceOf(SocialTokenInvalidException.class);
        assertThatThrownBy(() -> verifier("").verify(OidcTokenFixture.google(NOW).claim("aud", "").rs256()))
                .isInstanceOf(SocialTokenInvalidException.class);
    }
}
