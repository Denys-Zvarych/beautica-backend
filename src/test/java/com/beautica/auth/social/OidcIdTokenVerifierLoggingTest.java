package com.beautica.auth.social;

import com.beautica.auth.social.support.OidcTokenFixture;
import com.beautica.common.security.jwks.JwksKeyCache;
import com.beautica.support.MutableTestClock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(OutputCaptureExtension.class)
@DisplayName("OidcIdTokenVerifier — no token, subject, email or claim value is ever logged (B671, D9)")
class OidcIdTokenVerifierLoggingTest {

    private static final Instant NOW = Instant.parse("2026-12-19T12:00:00Z");
    private static final String SECRET_SUB = "sub-secret-4711";
    private static final String SECRET_EMAIL = "private.person@example.com";

    private final MutableTestClock clock = new MutableTestClock(NOW);
    private final OidcIdTokenVerifier verifier = new OidcIdTokenVerifier();

    private OidcSpec spec(JwksKeyCache.KeySource source) {
        JwksKeyCache cache = new JwksKeyCache("google", source, JwksKeyCache.Options.cacheControl(), clock);
        return new OidcSpec(Set.of(OidcTokenFixture.GOOGLE_ISSUER), cache, OidcTokenFixture.GOOGLE_CLIENT_ID,
                Duration.ofMinutes(10), null, clock);
    }

    private OidcSpec workingSpec() {
        return spec(() -> JwksKeyCache.Fetched.withoutMaxAge(
                Map.of(OidcTokenFixture.KID, OidcTokenFixture.publicKey())));
    }

    private OidcTokenFixture.Builder token() {
        return OidcTokenFixture.google(NOW).claim("sub", SECRET_SUB).claim("email", SECRET_EMAIL);
    }

    @Test
    @DisplayName("every kind of failure leaves no token bytes, sub or email in the output")
    void should_logNothingSensitive_when_verificationFails(CapturedOutput output) {
        String[] failing = {
                token().claim("aud", "other").rs256(),
                token().rs256ByForeignKey(),
                token().algNone(),
                token().hs256WithPublicKey(),
                token().claim("exp", NOW.minusSeconds(3600).getEpochSecond()).rs256(),
                token().without("iat").rs256(),
                token().kid("unknown").rs256()
        };
        OidcSpec spec = workingSpec();

        for (String jwt : failing) {
            assertThatThrownBy(() -> verifier.verify(jwt, spec)).isInstanceOf(SocialTokenInvalidException.class);
        }

        assertThat(output.getAll()).doesNotContain(SECRET_SUB).doesNotContain(SECRET_EMAIL)
                .doesNotContain("eyJ");
        for (String jwt : failing) {
            assertThat(output.getAll()).doesNotContain(jwt.substring(0, 40));
        }
    }

    @Test
    @DisplayName("a JWKS outage logs the failure class only — no token, sub or email")
    void should_logNothingSensitive_when_jwksUnavailable(CapturedOutput output) {
        OidcSpec spec = spec(() -> {
            throw new IllegalStateException("boom " + SECRET_SUB);
        });
        String jwt = token().rs256();

        assertThatThrownBy(() -> verifier.verify(jwt, spec)).isInstanceOf(SocialProviderUnavailableException.class);

        assertThat(output.getAll()).contains("IllegalStateException").doesNotContain(SECRET_SUB)
                .doesNotContain(SECRET_EMAIL).doesNotContain(jwt.substring(0, 40));
    }
}
