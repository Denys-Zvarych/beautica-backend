package com.beautica.auth.social;

import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.common.observability.SettingRefusalAlarm;
import com.beautica.common.security.jwks.JwksHttpSource;
import com.beautica.common.security.jwks.JwksKeyCache;
import com.beautica.config.SocialAuthProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Clock;
import java.time.Duration;
import java.util.Set;

/**
 * B671 (D9) — verifies a Google ID token against this environment's single Web client ID. Issuers
 * {@code accounts.google.com} and {@code https://accounts.google.com}; keys from Google's JWKS. {@code hd} and
 * {@code azp} are ignored. Safe to construct while Google is disabled: no network until the first {@link #verify}.
 */
@Component
public class GoogleTokenVerifier {

    private static final Logger log = LoggerFactory.getLogger(GoogleTokenVerifier.class);
    static final Set<String> ISSUERS = Set.of("accounts.google.com", "https://accounts.google.com");
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(3);

    private final OidcIdTokenVerifier verifier;
    private final OidcSpec spec;
    private final OidcSpec reauthSpec;
    private final ProviderClientWatch watch;

    @Autowired
    public GoogleTokenVerifier(OidcIdTokenVerifier verifier, SocialAuthProperties properties,
                               RestClient.Builder restClientBuilder, Clock clock,
                               ObjectProvider<SettingRefusalAlarm> alarm) {
        this(verifier, properties, clock, new JwksKeyCache("google",
                JwksHttpSource.create(restClientBuilder, properties.google().jwksUrl(),
                        "app.auth.social.google", CONNECT_TIMEOUT, READ_TIMEOUT),
                JwksKeyCache.Options.cacheControl()
                        .withLockWait(CONNECT_TIMEOUT.plus(READ_TIMEOUT).plusSeconds(1)),
                clock,
                e -> ExternalCallFailure.of("google", "jwks").reason(ExternalCallFailure.transportReason(e))
                        .log(log, e)), alarm.getIfAvailable());
    }

    /** Test seam: a prepared key cache. */
    GoogleTokenVerifier(OidcIdTokenVerifier verifier, SocialAuthProperties properties, Clock clock,
                        JwksKeyCache keys) {
        this(verifier, properties, clock, keys, null);
    }

    GoogleTokenVerifier(OidcIdTokenVerifier verifier, SocialAuthProperties properties, Clock clock,
                        JwksKeyCache keys, SettingRefusalAlarm alarm) {
        this.watch = new ProviderClientWatch(alarm, "google", properties.google().enabled());
        this.verifier = verifier;
        this.spec = new OidcSpec(ISSUERS, keys, properties.google().clientId(), properties.maxTokenAge(), null, clock);
        this.reauthSpec = spec.withMaxAge(properties.reauthMaxAge());
    }

    /**
     * @throws SocialTokenInvalidException         the token is not a valid, fresh Google ID token for this client
     * @throws SocialProviderUnavailableException  Google's keys are unreachable and nothing is cached
     */
    public SocialProfile verify(String idToken) {
        return watch.watch(() -> profileOf(verifier.verify(idToken, spec)));
    }

    /** AUTH-108 step-up: as {@link #verify}, but the token must be at most {@code reauth-max-age} (5 min) old. */
    public SocialProfile verifyForReauth(String idToken) {
        return watch.watch(() -> profileOf(verifier.verify(idToken, reauthSpec)));
    }

    private static SocialProfile profileOf(VerifiedIdToken token) {
        return new SocialProfile(SocialProvider.GOOGLE, token.subject(), token.stringClaim("email"),
                emailVerified(token.claims().get("email_verified")), token.stringClaim("given_name"),
                token.stringClaim("family_name"), token.stringClaim("name"), token.issuedAt(), token.expiresAt(),
                token.signature());
    }

    /** Google sends a boolean, sometimes the string {@code "true"}; anything else, or absent, is false. */
    private static boolean emailVerified(Object raw) {
        return switch (raw) {
            case Boolean b -> b;
            case String s -> "true".equalsIgnoreCase(s);
            case null, default -> false;
        };
    }
}
