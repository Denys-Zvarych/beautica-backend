package com.beautica.auth;

import com.beautica.auth.appcheck.AppCheckJwks;
import com.beautica.auth.appcheck.AppCheckTestTokens;
import com.beautica.auth.appcheck.AppCheckVerifier;
import com.beautica.auth.phoneotp.GuestTokenProvider;
import com.beautica.auth.social.OidcIdTokenVerifier;
import com.beautica.auth.social.OidcSpec;
import com.beautica.auth.social.SocialTokenInvalidException;
import com.beautica.auth.social.support.OidcTokenFixture;
import com.beautica.common.security.jwks.JwksKeyCache;
import com.beautica.config.JwtConfig;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwe;
import io.jsonwebtoken.JwtBuilder;
import io.jsonwebtoken.JwtParser;
import io.jsonwebtoken.JwtParserBuilder;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.UnsupportedJwtException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.util.ReflectionTestUtils;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * B700 — the proof behind dismissing CVE-2026-142242 (jjwt decompression of an encrypted token): every parser in
 * main code refuses a compressed JWE at key lookup, before decryption or decompression. {@code
 * JwtParserArchitectureTest} keeps the list of parsers closed.
 */
@DisplayName("Every JWT parser refuses a compressed encrypted token (B700)")
class JweRefusedTest {

    private static final Instant NOW = Instant.parse("2026-12-19T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String NO_KEY_FOR_JWE = "unable to locate key for JWE";

    /** Random per run; 32 ASCII bytes, so the same material is a valid HS256 secret and an A256GCM key. */
    private final String secret = UUID.randomUUID().toString().replace("-", "");
    private final SecretKey directKey = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "AES");
    private static final KeyPair RSA_KEY = Jwts.SIG.RS256.keyPair().build();
    private final JwtConfig jwtConfig = new JwtConfig(secret, 900_000L, 2_592_000_000L);

    /** Both key styles: the shared secret, and a key pair a key locator could look up by {@code kid}. */
    private enum Encryption { DIRECT, RSA_OAEP }

    @ParameterizedTest
    @EnumSource(Encryption.class)
    @DisplayName("the access-token parser has no key for a JWE")
    void should_refuseAtKeyLookup_when_accessParserGetsJwe(Encryption encryption) {
        JwtTokenProvider provider = new JwtTokenProvider(jwtConfig, CLOCK);
        String token = encrypted(encryption, "any-kid", claims().subject(UUID.randomUUID().toString())
                .claim("email", "ann@example.com")
                .claim("role", Role.CLIENT.name())
                .claim("type", "access"));

        assertThatThrownBy(() -> provider.parseAllClaims(token))
                .isInstanceOf(UnsupportedJwtException.class)
                .hasMessageContaining(NO_KEY_FOR_JWE);
    }

    @ParameterizedTest
    @EnumSource(Encryption.class)
    @DisplayName("the guest-token parser has no key for a JWE")
    void should_refuseAtKeyLookup_when_guestParserGetsJwe(Encryption encryption) {
        GuestTokenProvider provider = new GuestTokenProvider(jwtConfig, CLOCK);
        String token = encrypted(encryption, "any-kid",
                claims().subject("+380671234567").claim("type", "GUEST"));

        assertThatThrownBy(() -> provider.validate(token))
                .isInstanceOf(UnsupportedJwtException.class)
                .hasMessageContaining(NO_KEY_FOR_JWE);
    }

    @ParameterizedTest
    @EnumSource(Encryption.class)
    @DisplayName("the OIDC ID-token verifier refuses a JWE with reason ALG")
    void should_refuseWithAlgReason_when_oidcVerifierGetsJwe(Encryption encryption) {
        JwksKeyCache keys = new JwksKeyCache("test",
                () -> JwksKeyCache.Fetched.withoutMaxAge(
                        Map.of(OidcTokenFixture.KID, OidcTokenFixture.publicKey())),
                JwksKeyCache.Options.cacheControl(), CLOCK);
        OidcSpec spec = new OidcSpec(Set.of(OidcTokenFixture.GOOGLE_ISSUER), keys,
                OidcTokenFixture.GOOGLE_CLIENT_ID, Duration.ofMinutes(10), null, CLOCK);
        String token = encrypted(encryption, OidcTokenFixture.KID, claims()
                .issuer(OidcTokenFixture.GOOGLE_ISSUER)
                .audience().add(OidcTokenFixture.GOOGLE_CLIENT_ID).and()
                .subject("google-sub-1"));

        assertThatThrownBy(() -> new OidcIdTokenVerifier().verify(token, spec))
                .isInstanceOfSatisfying(SocialTokenInvalidException.class,
                        e -> assertThat(e.reason()).isEqualTo(SocialTokenInvalidException.Reason.ALG));
    }

    @ParameterizedTest
    @EnumSource(Encryption.class)
    @DisplayName("the App Check parser has no key for a JWE")
    void should_refuseAtKeyLookup_when_appCheckParserGetsJwe(Encryption encryption) {
        AppCheckJwks jwks = mock(AppCheckJwks.class);
        when(jwks.keyFor(AppCheckTestTokens.KID)).thenReturn(Optional.of(AppCheckTestTokens.publicKey()));
        AppCheckVerifier verifier = AppCheckTestTokens.verifier(jwks, CLOCK);
        // Proves the setup: verify() answers INVALID for many reasons, so the parser is then called directly.
        assertThat(verifier.verify(AppCheckTestTokens.valid(NOW))).isEqualTo(AppCheckVerifier.Result.VALID);
        JwtParser parser = (JwtParser) ReflectionTestUtils.getField(verifier, "parser");
        String token = encrypted(encryption, AppCheckTestTokens.KID, claims()
                .issuer("https://firebaseappcheck.googleapis.com/" + AppCheckTestTokens.PROJECT_NUMBER)
                .audience().add("projects/" + AppCheckTestTokens.PROJECT_NUMBER).and()
                .subject(AppCheckTestTokens.APP_ID));

        assertThatThrownBy(() -> parser.parseSignedClaims(token))
                .isInstanceOf(UnsupportedJwtException.class)
                .hasMessageContaining(NO_KEY_FOR_JWE);
    }

    @ParameterizedTest
    @EnumSource(Encryption.class)
    @DisplayName("control: a parser that has the key reads the same kind of token")
    void should_readCompressedToken_when_parserHasTheKey(Encryption encryption) {
        String token = encrypted(encryption, "any-kid", claims().subject("control-subject"));
        Key decryptionKey = encryption == Encryption.DIRECT ? directKey : RSA_KEY.getPrivate();
        JwtParserBuilder builder = Jwts.parser().clock(() -> Date.from(NOW));
        if (decryptionKey instanceof SecretKey secretKey) {
            builder.decryptWith(secretKey);
        } else {
            builder.decryptWith((PrivateKey) decryptionKey);
        }

        Jwe<Claims> jwe = builder.build().parseEncryptedClaims(token);

        assertThat(jwe.getHeader().getCompressionAlgorithm()).isEqualTo("DEF");
        assertThat(jwe.getPayload().getSubject()).isEqualTo("control-subject");
    }

    private static JwtBuilder claims() {
        return Jwts.builder()
                .issuedAt(Date.from(NOW))
                .expiration(Date.from(NOW.plusSeconds(600)));
    }

    private String encrypted(Encryption encryption, String kid, JwtBuilder builder) {
        JwtBuilder compressed = builder.header().keyId(kid).and().compressWith(Jwts.ZIP.DEF);
        return switch (encryption) {
            case DIRECT -> compressed.encryptWith(directKey, Jwts.ENC.A256GCM).compact();
            case RSA_OAEP -> compressed.encryptWith(RSA_KEY.getPublic(), Jwts.KEY.RSA_OAEP, Jwts.ENC.A256GCM)
                    .compact();
        };
    }
}
