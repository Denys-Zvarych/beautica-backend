package com.beautica.auth.social;

import com.beautica.auth.social.crypto.SocialTokenCipher;
import com.beautica.auth.social.apple.AppleTokenVerifier;
import com.beautica.auth.social.support.AppleWireMockSupport;
import com.beautica.auth.social.support.OidcTokenFixture;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B674 shared wiring for the Apple ITs (one cached context per flag setting): Apple CONFIGURED and ON with two bundle
 * IDs, its JWKS / {@code /auth/token} / {@code /auth/revoke} on {@link AppleWireMockSupport} (never the real Apple),
 * the clock and Google wiring of {@link AbstractSocialAuthIT}. A subclass flips the switch with its own
 * {@code @TestPropertySource(properties = "app.auth.social.apple.enabled=false")}. Helpers cover the nonce → token →
 * sign-in round trip, the seeded Apple identity (sealed token) and the seeded queue row — REUSE-FIRST on
 * {@link AbstractIdentityIT}.
 */
@TestPropertySource(properties = {
        "app.auth.social.apple.enabled=true",
        "app.auth.social.apple.team-id=TEAM123456",
        "app.auth.social.apple.key-id=KEYID12345",
        "app.auth.social.apple.client-ids=" + OidcTokenFixture.APPLE_CLIENT_ID + "," + AbstractAppleIT.CLIENT_ID_2})
public abstract class AbstractAppleIT extends AbstractIdentityIT {

    public static final String CLIENT_ID = OidcTokenFixture.APPLE_CLIENT_ID;
    public static final String CLIENT_ID_2 = "app.beautica.test.second";
    protected static final String APPLE_URL = "/api/v1/auth/social/apple";
    protected static final String APPLE_NONCE_URL = APPLE_URL + "/nonce";
    protected static final String APPLE_LINK_URL = IDENTITIES_URL + "/apple";
    protected static final String NOTIFICATIONS_URL = "/api/v1/auth/apple/notifications";
    protected static final String REFRESH_TOKEN = "r-apple-refresh-token-1";

    /** The only Apple network a test touches; one per JVM. */
    protected static final AppleWireMockSupport APPLE = startApple();

    private static final String PRIVATE_KEY_PEM = newPrivateKeyPem();

    @Autowired
    private AppleTokenVerifier appleTokenVerifier;

    @Autowired
    protected SocialTokenCipher cipher;

    private static AppleWireMockSupport startApple() {
        AppleWireMockSupport support = new AppleWireMockSupport();
        Runtime.getRuntime().addShutdownHook(new Thread(support::stop));
        return support;
    }

    private static String newPrivateKeyPem() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair pair = generator.generateKeyPair();
            return "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                    .encodeToString(pair.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n";
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void appleProperties(DynamicPropertyRegistry registry) {
        registry.add("app.auth.social.apple.private-key", () -> PRIVATE_KEY_PEM);
        registry.add("app.auth.social.apple.jwks-url", APPLE::jwksUrl);
        registry.add("app.auth.social.apple.token-url", APPLE::tokenUrl);
        registry.add("app.auth.social.apple.revoke-url", APPLE::revokeUrl);
    }

    @BeforeEach
    protected void resetAppleFixtures() {
        APPLE.reset(OidcTokenFixture.jwksJson());
        @SuppressWarnings("unchecked")
        Map<String, OidcSpec> specs = (Map<String, OidcSpec>) ReflectionTestUtils.getField(appleTokenVerifier, "specs");
        coldKeyCache(specs.values().iterator().next());
    }

    // ── nonce / tokens / sign-in ────────────────────────────────────────────

    protected String issueNonce() {
        ResponseEntity<String> response = post(APPLE_NONCE_URL, Map.of());
        assertThat200(response);
        return data(response).at("/nonce").asText();
    }

    protected static String sha256Hex(String raw) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** An Apple identity-token builder valid now: unique {@code sub}-given, {@code nonce = sha256(rawNonce)}, aud {@link #CLIENT_ID}. */
    protected OidcTokenFixture.Builder appleToken(String sub, String rawNonce) {
        return OidcTokenFixture.apple(clock.instant()).claim("sub", sub).claim("nonce", sha256Hex(rawNonce));
    }

    /** The {@code id_token} Apple's {@code /auth/token} returns: same shape, issued to {@code clientId}, no nonce. */
    protected String exchangeIdToken(String sub, String clientId) {
        return OidcTokenFixture.apple(clock.instant()).claim("sub", sub).claim("aud", clientId).rs256();
    }

    /** {@code /auth/token} answers 200: a valid id_token for {@code sub} and {@code refreshToken}. */
    protected void exchangeReturns(String sub, String clientId, String refreshToken) {
        APPLE.tokenReturns(exchangeIdToken(sub, clientId), refreshToken);
    }

    protected ResponseEntity<String> appleSignIn(String identityToken, String code, String rawNonce, String given,
                                                 String family) {
        Map<String, Object> body = new HashMap<>();
        body.put("identityToken", identityToken);
        body.put("authorizationCode", code);
        body.put("rawNonce", rawNonce);
        body.put("givenName", given);
        body.put("familyName", family);
        return post(APPLE_URL, body);
    }

    /** nonce → exchange stub → sign-in for {@code sub} issued to {@code clientId}; returns the raw response. */
    protected ResponseEntity<String> appleSignInOf(String sub, String clientId, String refreshToken) {
        String nonce = issueNonce();
        exchangeReturns(sub, clientId, refreshToken);
        String token = appleToken(sub, nonce).claim("aud", clientId).rs256();
        return appleSignIn(token, "code-" + UUID.randomUUID(), nonce, null, null);
    }

    /** SIGNUP_REQUIRED for a fresh Apple {@code sub} (token {@code refreshToken}); returns its raw social ticket. */
    protected String appleSignupTicket(String sub, String refreshToken) {
        ResponseEntity<String> response = appleSignInOf(sub, CLIENT_ID, refreshToken);
        assertThat200(response);
        assertThat(data(response).at("/outcome").asText()).isEqualTo("SIGNUP_REQUIRED");
        return data(response).at("/socialTicket").asText();
    }

    /** POST /users/me/identities/apple with a fresh nonce, a matching token and the exchange stubbed. */
    protected ResponseEntity<String> linkApple(String accessToken, String sub, String clientId, String refreshToken,
                                               String currentPassword) {
        String nonce = issueNonce();
        exchangeReturns(sub, clientId, refreshToken);
        Map<String, Object> body = new HashMap<>();
        body.put("identityToken", appleToken(sub, nonce).claim("aud", clientId).rs256());
        body.put("authorizationCode", "code-" + UUID.randomUUID());
        body.put("rawNonce", nonce);
        body.put("currentPassword", currentPassword);
        return postAs(accessToken, APPLE_LINK_URL, body);
    }

    // ── server notifications ────────────────────────────────────────────────

    /**
     * A signed notification JWT builder valid now: no top-level {@code sub} (Apple sends none), {@code events} as the
     * JSON string Apple sends. A null {@code sub} leaves the sub out of the events.
     */
    protected OidcTokenFixture.Builder notification(String type, String sub) {
        return notification(type, sub, clock.millis());
    }

    /** B689 — as above with a chosen {@code event_time} (number, string, or {@code null} to leave it out). */
    protected OidcTokenFixture.Builder notification(String type, String sub, Object eventTime) {
        Map<String, Object> events = new java.util.LinkedHashMap<>();
        events.put("type", type);
        if (sub != null) {
            events.put("sub", sub);
        }
        if (eventTime != null) {
            events.put("event_time", eventTime);
        }
        try {
            return OidcTokenFixture.apple(clock.instant()).without("sub").without("email").without("email_verified")
                    .without("is_private_email").claim("events", objectMapper.writeValueAsString(events));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    protected ResponseEntity<String> notify(String jwt) {
        return post(NOTIFICATIONS_URL, Map.of("payload", jwt));
    }

    // ── seeded rows ─────────────────────────────────────────────────────────

    /** An Apple identity holding {@code plainToken} sealed for {@code provider|sub}, issued to {@code clientId}. */
    protected void linkAppleIdentityWithToken(UUID userId, String sub, String clientId, String plainToken) {
        jdbcTemplate.update("INSERT INTO user_identity (id, user_id, provider, subject, email, email_verified, "
                        + "apple_refresh_token_enc, apple_client_id, created_at, updated_at) "
                        + "VALUES (?, ?, 'APPLE', ?, ?, true, ?, ?, now(), now())",
                UUID.randomUUID(), userId, sub, "ap-" + UUID.randomUUID() + "@privaterelay.appleid.com",
                cipher.seal(plainToken, SocialTokenCipher.aad(SocialProvider.APPLE, sub)), clientId);
    }

    /** B689 — as above with an explicit link time. */
    protected void linkAppleIdentityWithToken(UUID userId, String sub, String clientId, String plainToken,
                                              java.time.Instant createdAt) {
        linkAppleIdentityWithToken(userId, sub, clientId, plainToken);
        jdbcTemplate.update("UPDATE user_identity SET created_at = ? WHERE provider = 'APPLE' AND subject = ?",
                java.sql.Timestamp.from(createdAt), sub);
    }

    /** A signed-in password account that also holds the Apple identity {@code sub} with a sealed token. */
    protected Account passwordAppleAccount(String sub, String clientId, String plainToken) {
        Account account = passwordAccount("CLIENT");
        linkAppleIdentityWithToken(account.id(), sub, clientId, plainToken);
        return new Account(account.id(), account.accessToken(), sub, account.email());
    }

    /** A due queue row exactly as {@code ProviderRevocationQueue} writes it (token and sub sealed for the client ID). */
    protected UUID queueRow(String clientId, String sub, String plainToken, int attempts) {
        UUID id = UUID.randomUUID();
        String aad = SocialTokenCipher.aad(SocialProvider.APPLE, clientId);
        jdbcTemplate.update("INSERT INTO pending_provider_revocation (id, provider, client_id, token_enc, subject_enc, "
                        + "attempts, next_attempt_at, created_at) VALUES (?, 'APPLE', ?, ?, ?, ?, ?, ?)",
                id, clientId, cipher.seal(plainToken, aad),
                cipher.seal(sub, aad + ProviderRevocationQueue.SUBJECT_AAD_SUFFIX), attempts,
                java.sql.Timestamp.from(clock.instant()), java.sql.Timestamp.from(clock.instant()));
        return id;
    }

    protected int queueSize() {
        return count("SELECT count(*) FROM pending_provider_revocation");
    }

    protected byte[] identityTokenBytes(String sub) {
        return jdbcTemplate.queryForObject("SELECT apple_refresh_token_enc FROM user_identity "
                + "WHERE provider = 'APPLE' AND subject = ?", byte[].class, sub);
    }
}
