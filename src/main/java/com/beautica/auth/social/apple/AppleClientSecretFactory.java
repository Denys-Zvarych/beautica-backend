package com.beautica.auth.social.apple;

import com.beautica.config.SocialAuthProperties;
import io.jsonwebtoken.Jwts;
import org.springframework.stereotype.Component;

import java.security.interfaces.ECPrivateKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;

/**
 * B674 (D5) — Apple's {@code client_secret}: an ES256 JWT signed with the .p8 key. Header {@code kid} = key ID;
 * {@code iss} = Team ID; {@code sub} = the client ID the token was issued to; {@code aud} =
 * {@code https://appleid.apple.com}; {@code exp} = now + 5 min. Generated per call (never cached or logged).
 * The key is parsed once at construction; with no key configured the factory exists but {@link #create} refuses.
 */
@Component
public class AppleClientSecretFactory {

    static final Duration LIFETIME = Duration.ofMinutes(5);

    private final String teamId;
    private final String keyId;
    private final ECPrivateKey key;
    private final Clock clock;

    public AppleClientSecretFactory(SocialAuthProperties properties, Clock clock) {
        SocialAuthProperties.Apple apple = properties.apple();
        this.teamId = apple.teamId();
        this.keyId = apple.keyId();
        this.key = apple.privateKey().isBlank() ? null : ApplePrivateKeys.parse(apple.privateKey());
        this.clock = clock;
    }

    /**
     * @param clientId the bundle ID the Apple token was issued to
     * @throws IllegalStateException when no private key is configured
     */
    public String create(String clientId) {
        if (key == null || teamId.isEmpty() || keyId.isEmpty() || clientId == null || clientId.isBlank()) {
            throw new IllegalStateException("Apple client secret is not configured");
        }
        Instant now = clock.instant();
        return Jwts.builder()
                .header().keyId(keyId).and()
                .issuer(teamId)
                .subject(clientId)
                .audience().add(SocialAuthProperties.APPLE_ISSUER).and()
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plus(LIFETIME)))
                .signWith(key, Jwts.SIG.ES256)
                .compact();
    }
}
