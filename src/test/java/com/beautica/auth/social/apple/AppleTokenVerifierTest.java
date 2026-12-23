package com.beautica.auth.social.apple;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.beautica.auth.social.OidcIdTokenVerifier;
import com.beautica.auth.social.OidcSpec;
import com.beautica.auth.social.SocialTokenInvalidException;
import com.beautica.auth.social.SocialTokenInvalidException.Reason;
import com.beautica.common.security.jwks.JwksKeyCache;
import com.beautica.config.SocialAuthProperties;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("AppleTokenVerifier — which refusal reason a multi-bundle-ID verification reports (B687, Q3)")
class AppleTokenVerifierTest {

    private final OidcIdTokenVerifier oidc = mock(OidcIdTokenVerifier.class);

    private AppleTokenVerifier verifier() {
        SocialAuthProperties properties = mock(SocialAuthProperties.class);
        when(properties.apple()).thenReturn(new SocialAuthProperties.Apple(false, List.of("a", "b", "c"), "", "", "",
                SocialAuthProperties.APPLE_JWKS_URL, "http://localhost/token", "http://localhost/revoke"));
        when(properties.maxTokenAge()).thenReturn(Duration.ofMinutes(10));
        when(properties.reauthMaxAge()).thenReturn(Duration.ofMinutes(5));
        return new AppleTokenVerifier(oidc, properties, Clock.fixed(Instant.EPOCH, ZoneOffset.UTC),
                mock(JwksKeyCache.class));
    }

    private void refuse(String audience, Reason reason) {
        doThrow(new SocialTokenInvalidException(reason)).when(oidc)
                .verify(eq("jwt"), argThat((OidcSpec spec) -> spec != null && audience.equals(spec.audience())));
    }

    private void assertReason(Reason expected) {
        assertThatThrownBy(() -> verifier().verifyForReauth("jwt"))
                .isInstanceOfSatisfying(SocialTokenInvalidException.class,
                        e -> assertThat(e.reason()).isEqualTo(expected));
    }

    @Test
    void should_reportFirstNonAudReason_when_bundleIdsDisagree() {
        refuse("a", Reason.AUD);
        refuse("b", Reason.IAT_STALE);
        refuse("c", Reason.EXPIRED);

        assertReason(Reason.IAT_STALE);
    }

    @Test
    void should_reportAud_when_everyBundleIdRefusesTheAudience() {
        refuse("a", Reason.AUD);
        refuse("b", Reason.AUD);
        refuse("c", Reason.AUD);

        assertReason(Reason.AUD);
    }
}
