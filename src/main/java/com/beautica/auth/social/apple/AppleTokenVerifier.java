package com.beautica.auth.social.apple;

import com.beautica.auth.social.OidcIdTokenVerifier;
import com.beautica.auth.social.OidcSpec;
import com.beautica.auth.social.ProviderClientWatch;
import com.beautica.auth.social.SocialProfile;
import com.beautica.auth.social.SocialProvider;
import com.beautica.auth.social.SocialTokenInvalidException;
import com.beautica.auth.social.SocialTokenInvalidException.Reason;
import com.beautica.auth.social.VerifiedIdToken;
import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.common.observability.SettingRefusalAlarm;
import com.beautica.common.security.jwks.JwksHttpSource;
import com.beautica.common.security.jwks.JwksKeyCache;
import com.beautica.config.SocialAuthProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * B674 (D2, D8) — Apple identity-token and server-notification verification on B671's {@link OidcIdTokenVerifier}
 * (RS256 pinned). Issuer {@code https://appleid.apple.com}, keys from Apple's JWKS, {@code aud} one of the configured
 * bundle IDs: the verifier takes ONE audience per spec, so one spec per bundle ID is built at startup and a token is
 * accepted when exactly one of them accepts it. Safe to construct while Apple is off or unconfigured (no network until
 * the first verification; no client IDs = every token is refused).
 */
@Component
public class AppleTokenVerifier {

    private static final Logger log = LoggerFactory.getLogger(AppleTokenVerifier.class);
    static final Set<String> ISSUERS = Set.of(SocialAuthProperties.APPLE_ISSUER);
    /** R-BS17 — a server notification must have been issued within the last 24 h. */
    static final Duration NOTIFICATION_MAX_AGE = Duration.ofHours(24);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(3);

    /** A verified Apple identity token: the profile, the relay flag and the bundle ID it was issued to. */
    public record Verified(SocialProfile profile, boolean privateEmail, String clientId) {
    }

    private final OidcIdTokenVerifier verifier;
    private final Map<String, OidcSpec> specs = new LinkedHashMap<>();
    private final Map<String, OidcSpec> reauthSpecs = new LinkedHashMap<>();
    private final Map<String, OidcSpec> notificationSpecs = new LinkedHashMap<>();

    private final ProviderClientWatch watch;

    @org.springframework.beans.factory.annotation.Autowired
    public AppleTokenVerifier(OidcIdTokenVerifier verifier, SocialAuthProperties properties,
                              RestClient.Builder restClientBuilder, Clock clock,
                              ObjectProvider<SettingRefusalAlarm> alarm) {
        this(verifier, properties, clock, new JwksKeyCache("apple",
                JwksHttpSource.create(restClientBuilder, properties.apple().jwksUrl(),
                        "app.auth.social.apple", CONNECT_TIMEOUT, READ_TIMEOUT),
                JwksKeyCache.Options.cacheControl()
                        .withLockWait(CONNECT_TIMEOUT.plus(READ_TIMEOUT).plusSeconds(1)),
                clock,
                e -> ExternalCallFailure.of("apple", "jwks").reason(ExternalCallFailure.transportReason(e))
                        .log(log, e)), alarm.getIfAvailable());
    }

    /** Test seam: a prepared key cache. */
    AppleTokenVerifier(OidcIdTokenVerifier verifier, SocialAuthProperties properties, Clock clock,
                       JwksKeyCache keys) {
        this(verifier, properties, clock, keys, null);
    }

    AppleTokenVerifier(OidcIdTokenVerifier verifier, SocialAuthProperties properties, Clock clock,
                       JwksKeyCache keys, SettingRefusalAlarm alarm) {
        this.watch = new ProviderClientWatch(alarm, "apple",
                properties.apple().enabled() && !properties.apple().clientIds().isEmpty());
        this.verifier = verifier;
        for (String clientId : properties.apple().clientIds()) {
            OidcSpec spec = new OidcSpec(ISSUERS, keys, clientId, properties.maxTokenAge(), null, clock);
            specs.put(clientId, spec);
            reauthSpecs.put(clientId, spec.withMaxAge(properties.reauthMaxAge()));
            notificationSpecs.put(clientId,
                    spec.withMaxAge(NOTIFICATION_MAX_AGE).withoutRequiredSubject().withoutRequiredExpiry());
        }
    }

    /**
     * Sign-in / link: {@code nonce} claim must equal {@code expectedNonce} (the SHA-256 hex of the server-issued raw
     * nonce).
     *
     * @throws SocialTokenInvalidException        not a valid, fresh Apple token for one of our bundle IDs
     * @throws com.beautica.auth.social.SocialProviderUnavailableException Apple's keys are unreachable
     */
    public Verified verify(String identityToken, String expectedNonce) {
        return watch.watch(() -> firstAccepted(specs,
                spec -> verifier.verify(identityToken, spec.withExpectedNonce(expectedNonce))));
    }

    /** D4: the {@code id_token} of the code exchange — issued to {@code clientId}, no nonce required. */
    public Verified verifyExchangeToken(String idToken, String clientId) {
        OidcSpec spec = specs.get(clientId);
        if (spec == null) {
            throw new SocialTokenInvalidException(Reason.AUD);
        }
        return watch.watch(() -> verified(verifier.verify(idToken, spec), clientId));
    }

    /** AUTH-108 step-up: at most {@code reauth-max-age} old, no nonce. */
    public SocialProfile verifyForReauth(String idToken) {
        return watch.watch(() -> firstAccepted(reauthSpecs, spec -> verifier.verify(idToken, spec)).profile());
    }

    /** D8: a notification JWT (no top-level {@code sub}), issued within the last 24 h. */
    public VerifiedIdToken verifyNotification(String jwt) {
        return firstAccepted(notificationSpecs, spec -> verifier.verify(jwt, spec), (token, clientId) -> token);
    }

    private Verified firstAccepted(Map<String, OidcSpec> candidates, Function<OidcSpec, VerifiedIdToken> check) {
        return firstAccepted(candidates, check, AppleTokenVerifier::verified);
    }

    private static <T> T firstAccepted(Map<String, OidcSpec> candidates, Function<OidcSpec, VerifiedIdToken> check,
                                       java.util.function.BiFunction<VerifiedIdToken, String, T> mapper) {
        Reason failure = Reason.AUD;
        for (Map.Entry<String, OidcSpec> candidate : candidates.entrySet()) {
            try {
                return mapper.apply(check.apply(candidate.getValue()), candidate.getKey());
            } catch (SocialTokenInvalidException e) {
                // wrong audience for this bundle ID (or a bad token): try the next one. The reason worth logging is
                // the one that is not "other bundle's audience".
                if (failure == Reason.AUD) {
                    failure = e.reason();
                }
            }
        }
        throw new SocialTokenInvalidException(failure);
    }

    private static Verified verified(VerifiedIdToken token, String clientId) {
        SocialProfile profile = new SocialProfile(SocialProvider.APPLE, token.subject(), token.stringClaim("email"),
                flag(token.claims().get("email_verified")), null, null, null, token.issuedAt(), token.expiresAt(),
                token.signature());
        return new Verified(profile, flag(token.claims().get("is_private_email")), clientId);
    }

    /** Apple sends a boolean or the string {@code "true"}; anything else, or absent, is false. */
    private static boolean flag(Object raw) {
        return switch (raw) {
            case Boolean b -> b;
            case String s -> "true".equalsIgnoreCase(s);
            case null, default -> false;
        };
    }
}
