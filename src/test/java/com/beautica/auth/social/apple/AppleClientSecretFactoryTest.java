package com.beautica.auth.social.apple;

import com.beautica.config.SocialAuthProperties;
import com.beautica.support.MutableTestClock;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("AppleClientSecretFactory — the ES256 client_secret (B674 D5)")
class AppleClientSecretFactoryTest {

    private static final Instant NOW = Instant.parse("2026-12-20T12:00:00Z");
    private static final String TEAM = "TEAM123456";
    private static final String KEY_ID = "KEYID12345";
    private static final String CLIENT_ID = "com.beautica.app";

    private static KeyPair keyPair;
    private static String pem;

    @BeforeAll
    static void generateKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        keyPair = generator.generateKeyPair();
        pem = "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64, "\n".getBytes())
                .encodeToString(keyPair.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n";
    }

    private static SocialAuthProperties properties(String privateKey) {
        SocialAuthProperties.Apple apple = new SocialAuthProperties.Apple(false, List.of(CLIENT_ID), TEAM, KEY_ID,
                privateKey, SocialAuthProperties.APPLE_JWKS_URL, SocialAuthProperties.APPLE_TOKEN_URL,
                SocialAuthProperties.APPLE_REVOKE_URL);
        return new SocialAuthProperties(new SocialAuthProperties.Google(false, "",
                SocialAuthProperties.GOOGLE_JWKS_URL), apple, Duration.ofMinutes(10), Duration.ofMinutes(5),
                Duration.ofMinutes(15), 5, "", "", 1, false, false);
    }

    /** A team-id without a key no longer boots, so "no key" means Apple unconfigured. */
    private static SocialAuthProperties unconfigured() {
        return new SocialAuthProperties(new SocialAuthProperties.Google(false, "",
                SocialAuthProperties.GOOGLE_JWKS_URL), SocialAuthProperties.Apple.off(), Duration.ofMinutes(10),
                Duration.ofMinutes(5), Duration.ofMinutes(15), 5, "", "", 1, false, false);
    }

    @Test
    @DisplayName("header kid, the claims, an ES256 signature verifiable with the public key, exp at most 5 minutes")
    void should_signEs256Jwt_when_created() {
        AppleClientSecretFactory factory = new AppleClientSecretFactory(properties(pem), new MutableTestClock(NOW));

        String secret = factory.create(CLIENT_ID);

        Jws<Claims> jws = Jwts.parser().verifyWith((ECPublicKey) keyPair.getPublic())
                .clock(() -> java.util.Date.from(NOW)).build().parseSignedClaims(secret);
        assertThat(jws.getHeader().getKeyId()).isEqualTo(KEY_ID);
        assertThat(jws.getHeader().getAlgorithm()).isEqualTo("ES256");
        assertThat(jws.getPayload().getIssuer()).isEqualTo(TEAM);
        assertThat(jws.getPayload().getSubject()).isEqualTo(CLIENT_ID);
        assertThat(jws.getPayload().getAudience()).containsExactly("https://appleid.apple.com");
        assertThat(jws.getPayload().getIssuedAt().toInstant()).isEqualTo(NOW);
        assertThat(Duration.between(NOW, jws.getPayload().getExpiration().toInstant()))
                .isLessThanOrEqualTo(Duration.ofMinutes(5));
    }

    @Test
    @DisplayName("a single-line key with literal \\n escapes (an env var) parses")
    void should_parseKey_when_newlinesEscaped() {
        AppleClientSecretFactory factory = new AppleClientSecretFactory(
                properties(pem.replace("\n", "\\n")), new MutableTestClock(NOW));

        assertThat(factory.create(CLIENT_ID)).isNotBlank();
    }

    @Test
    @DisplayName("without a key the factory builds but refuses to sign")
    void should_refuse_when_noKey() {
        AppleClientSecretFactory factory = new AppleClientSecretFactory(unconfigured(), new MutableTestClock(NOW));

        assertThatThrownBy(() -> factory.create(CLIENT_ID)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("a key that is not a PKCS#8 EC P-256 PEM fails the boot without echoing it")
    void should_failBoot_when_keyUnparsable() {
        assertThatThrownBy(() -> properties("-----BEGIN PRIVATE KEY-----\nbm90IGEga2V5\n-----END PRIVATE KEY-----"))
                .isInstanceOf(IllegalStateException.class).hasMessageNotContaining("bm90IGEga2V5");
    }
}
