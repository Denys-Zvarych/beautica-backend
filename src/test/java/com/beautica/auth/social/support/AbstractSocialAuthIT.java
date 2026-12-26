package com.beautica.auth.social.support;

import com.beautica.auth.registration.AbstractPhoneIdentityIT;
import com.beautica.auth.social.GoogleTokenVerifier;
import com.beautica.auth.social.OidcSpec;
import com.beautica.common.security.jwks.JwksKeyCache;
import com.beautica.support.MutableTestClock;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B672 shared wiring for the social sign-in ITs (one cached context): Google ON with the fixture's client ID and a
 * WireMock JWKS (never the real Google), the application clock replaced by a {@link MutableTestClock} that every test
 * resets to the real "now" (so access tokens, OTP rows and DB defaults agree), and helpers to mint Google tokens,
 * seed accounts and read ticket rows. Builds on {@link AbstractPhoneIdentityIT} (SMS mock, per-test client IP, HTTP
 * helpers) — REUSE-FIRST.
 */
@Import(MutableTestClockConfig.class)
public abstract class AbstractSocialAuthIT extends AbstractPhoneIdentityIT {

    protected static final String GOOGLE_URL = "/api/v1/auth/social/google";
    protected static final String REGISTER_URL = "/api/v1/auth/social/register";
    protected static final String LINK_LOGIN_URL = "/api/v1/auth/social/link-login";
    protected static final String APP_CONFIG_URL = "/api/v1/app/config";
    protected static final String FIXTURE_PASSWORD = PASSWORD;

    /** The only network a social IT touches; one per JVM, stopped with it. */
    protected static final JwksWireMockSupport JWKS = startJwks();

    private static final BCryptPasswordEncoder ENCODER = new BCryptPasswordEncoder(4);

    @Autowired
    protected MutableTestClock clock;

    @Autowired
    private GoogleTokenVerifier googleTokenVerifier;

    private static JwksWireMockSupport startJwks() {
        JwksWireMockSupport support = new JwksWireMockSupport();
        Runtime.getRuntime().addShutdownHook(new Thread(support::stop));
        return support;
    }

    @DynamicPropertySource
    static void socialProperties(DynamicPropertyRegistry registry) {
        registry.add("app.auth.social.google.enabled", () -> "true");
        registry.add("app.auth.social.google.client-id", () -> OidcTokenFixture.GOOGLE_CLIENT_ID);
        registry.add("app.auth.social.google.jwks-url", JWKS::url);
    }

    @BeforeEach
    protected void resetSocialFixtures() {
        clock.set(Instant.now().truncatedTo(ChronoUnit.SECONDS));
        JWKS.serve(OidcTokenFixture.jwksJson());
        resetGoogleKeyCache();
    }

    /**
     * The Google key cache is context-shared and stamps its key set and its once-per-60 s refetch gate with the
     * clock. A test that moved the clock forward (e.g. +61 min) leaves both in the future of the clock just rewound
     * above, so the next class's unknown-{@code kid} refetch was silently gated (order-dependent). Every test starts
     * cold instead.
     */
    private void resetGoogleKeyCache() {
        coldKeyCache((OidcSpec) ReflectionTestUtils.getField(googleTokenVerifier, "spec"));
    }

    /** B674: the same cold start for any provider's key cache (Apple's, in {@code AbstractAppleIT}). */
    protected static void coldKeyCache(OidcSpec spec) {
        JwksKeyCache keys = spec.keys();
        keys.clearForTest();
        ReflectionTestUtils.setField(keys, "lastFetchAttempt", null);
    }

    // ── tokens ──────────────────────────────────────────────────────────────

    /** A Google token builder valid right now, for a fresh unique {@code sub}. */
    protected OidcTokenFixture.Builder googleToken() {
        return googleToken("g-" + UUID.randomUUID());
    }

    protected OidcTokenFixture.Builder googleToken(String sub) {
        return OidcTokenFixture.google(clock.instant()).claim("sub", sub);
    }

    /** A Google token that is unique even within one second (the replay guard hashes the whole token string). */
    protected String freshToken(String sub) {
        return googleToken(sub).claim("nonce", UUID.randomUUID().toString()).rs256();
    }

    protected ResponseEntity<String> googleSignIn(String idToken) {
        return post(GOOGLE_URL, Map.of("idToken", idToken));
    }

    /** SIGNUP_REQUIRED for a fresh Google identity (unverified, unmatched email); returns its raw social ticket. */
    protected String signupTicket(String sub) {
        ResponseEntity<String> response = googleSignIn(googleToken(sub)
                .claim("email", "new-" + UUID.randomUUID() + "@example.com").rs256());
        assertThat200(response);
        assertThat(json(response).at("/data/outcome").asText()).isEqualTo("SIGNUP_REQUIRED");
        return json(response).at("/data/socialTicket").asText();
    }

    protected static void assertThat200(ResponseEntity<String> response) {
        assertThat(response.getStatusCode().value()).as("body: %s", response.getBody()).isEqualTo(200);
    }

    // ── accounts ────────────────────────────────────────────────────────────

    /**
     * Inserts an account. {@code email} / {@code verifiedPhone} may be null (not both); {@code password} null = a
     * no-password (social-only) account.
     */
    protected UUID seedAccount(String role, String email, boolean emailVerified, String verifiedPhone,
                               String password) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO users (id, email, password_hash, role, first_name, phone_number, "
                        + "phone_verified_at, is_active, email_verified) VALUES (?, ?, ?, ?, 'Тест', ?, ?, true, ?)",
                id, email, password == null ? null : ENCODER.encode(password), role, verifiedPhone,
                verifiedPhone == null ? null : Timestamp.from(Instant.now().minus(1, ChronoUnit.DAYS)), emailVerified);
        return id;
    }

    protected void linkIdentity(UUID userId, String sub, String email) {
        jdbcTemplate.update("INSERT INTO user_identity (id, user_id, provider, subject, email, email_verified, "
                        + "created_at, updated_at) VALUES (?, ?, 'GOOGLE', ?, ?, true, now(), now())",
                UUID.randomUUID(), userId, sub, email);
    }

    /** B689 — as {@link #linkIdentity(UUID, String, String)} with an explicit link time (D19 orders by it). */
    protected void linkIdentity(UUID userId, String sub, String email, Instant createdAt) {
        jdbcTemplate.update("INSERT INTO user_identity (id, user_id, provider, subject, email, email_verified, "
                        + "created_at, updated_at) VALUES (?, ?, 'GOOGLE', ?, ?, true, ?, ?)",
                UUID.randomUUID(), userId, sub, email, Timestamp.from(createdAt), Timestamp.from(createdAt));
    }

    // ── concurrency ─────────────────────────────────────────────────────────

    /** Runs every call on its own thread, released together by one latch; results in submission order. */
    protected List<ResponseEntity<String>> together(List<Callable<ResponseEntity<String>>> calls) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(calls.size());
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
            for (Callable<ResponseEntity<String>> call : calls) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return call.call();
                }));
            }
            start.countDown();
            List<ResponseEntity<String>> out = new ArrayList<>();
            for (Future<ResponseEntity<String>> f : futures) {
                out.add(f.get(60, TimeUnit.SECONDS));
            }
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    // ── rows ────────────────────────────────────────────────────────────────

    protected int count(String sql, Object... args) {
        return jdbcTemplate.queryForObject(sql, Integer.class, args);
    }

    protected Map<String, Object> ticketRow(String rawTicket) {
        return jdbcTemplate.queryForMap("SELECT * FROM social_signup_ticket WHERE token_hash = ?",
                sha256Hex(rawTicket));
    }

    protected JsonNode data(ResponseEntity<String> response) {
        return json(response).get("data");
    }

    protected static String errorCode(JsonNode body) {
        return body.at("/data/code").asText();
    }
}
