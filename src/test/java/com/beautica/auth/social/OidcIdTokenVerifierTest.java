package com.beautica.auth.social;

import com.beautica.auth.social.support.JwksWireMockSupport;
import com.beautica.auth.social.support.OidcTokenFixture;
import com.beautica.common.security.jwks.JwksKeyCache;
import com.beautica.support.MutableTestClock;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Jwks;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("OidcIdTokenVerifier — hardened OIDC ID-token checks (B671, D7/D9)")
class OidcIdTokenVerifierTest {

    private static final Instant NOW = Instant.parse("2026-12-19T12:00:00Z");
    private static final String CLIENT = OidcTokenFixture.GOOGLE_CLIENT_ID;

    private final MutableTestClock clock = new MutableTestClock(NOW);
    private final AtomicInteger fetches = new AtomicInteger();
    private final OidcIdTokenVerifier verifier = new OidcIdTokenVerifier();

    private JwksKeyCache keys(JwksKeyCache.KeySource source) {
        return new JwksKeyCache("test", source, JwksKeyCache.Options.cacheControl(), clock);
    }

    private OidcSpec spec(String nonce) {
        JwksKeyCache cache = keys(() -> {
            fetches.incrementAndGet();
            return JwksKeyCache.Fetched.withoutMaxAge(Map.of(OidcTokenFixture.KID, OidcTokenFixture.publicKey()));
        });
        return new OidcSpec(Set.of("accounts.google.com", OidcTokenFixture.GOOGLE_ISSUER), cache, CLIENT,
                Duration.ofMinutes(10), nonce, clock);
    }

    private OidcSpec spec() {
        return spec(null);
    }

    private void assertRejected(String jwt) {
        assertThatThrownBy(() -> verifier.verify(jwt, spec())).isInstanceOf(SocialTokenInvalidException.class);
    }

    @Test
    @DisplayName("a valid token yields its subject, times and claims")
    void should_returnClaims_when_tokenValid() {
        String jwt = OidcTokenFixture.google(NOW).rs256();

        VerifiedIdToken token = verifier.verify(jwt, spec());

        assertThat(token.subject()).isEqualTo("google-sub-1");
        assertThat(token.issuedAt()).isEqualTo(NOW);
        assertThat(token.expiresAt()).isEqualTo(NOW.plusSeconds(3600));
        assertThat(token.stringClaim("email")).isEqualTo("ann@example.com");
    }

    @Test
    @DisplayName("a wrong issuer is rejected")
    void should_reject_when_issuerWrong() {
        assertRejected(OidcTokenFixture.google(NOW).claim("iss", "https://evil.example").rs256());
    }

    @Test
    @DisplayName("a wrong audience is rejected")
    void should_reject_when_audienceWrong() {
        assertRejected(OidcTokenFixture.google(NOW).claim("aud", "someone-else").rs256());
    }

    @Test
    @DisplayName("an aud array of two values is rejected even when one equals the client ID")
    void should_reject_when_audienceArrayHasTwoValues() {
        assertRejected(OidcTokenFixture.google(NOW).claim("aud", List.of(CLIENT, "other")).rs256());
    }

    @Test
    @DisplayName("an aud array of exactly the client ID is accepted")
    void should_accept_when_audienceArrayHasOnlyTheClientId() {
        String jwt = OidcTokenFixture.google(NOW).claim("aud", List.of(CLIENT)).rs256();

        assertThat(verifier.verify(jwt, spec()).subject()).isEqualTo("google-sub-1");
    }

    @Test
    @DisplayName("azp is ignored")
    void should_accept_when_azpIsAnythingAtAll() {
        String jwt = OidcTokenFixture.google(NOW).claim("azp", "another-client").rs256();

        assertThat(verifier.verify(jwt, spec()).subject()).isEqualTo("google-sub-1");
    }

    @Test
    @DisplayName("exp 61 s ago is rejected, 59 s ago is accepted (60 s skew)")
    void should_applySkewToExpiry() {
        assertRejected(OidcTokenFixture.google(NOW).claim("exp", NOW.minusSeconds(61).getEpochSecond()).rs256());

        String ok = OidcTokenFixture.google(NOW).claim("exp", NOW.minusSeconds(59).getEpochSecond()).rs256();
        assertThat(verifier.verify(ok, spec()).subject()).isEqualTo("google-sub-1");
    }

    @Test
    @DisplayName("an iat older than max age (10 min 1 s) is rejected; 9 min 59 s is accepted")
    void should_rejectStaleIat() {
        long tooOld = NOW.minusSeconds(601).getEpochSecond();
        long fresh = NOW.minusSeconds(599).getEpochSecond();

        assertRejected(OidcTokenFixture.google(NOW).claim("iat", tooOld).rs256());
        assertThat(verifier.verify(OidcTokenFixture.google(NOW).claim("iat", fresh).rs256(), spec()).subject())
                .isEqualTo("google-sub-1");
    }

    @Test
    @DisplayName("iat 61 s in the future is rejected, 59 s is accepted")
    void should_applySkewToFutureIat() {
        assertRejected(OidcTokenFixture.google(NOW).claim("iat", NOW.plusSeconds(61).getEpochSecond()).rs256());

        String ok = OidcTokenFixture.google(NOW).claim("iat", NOW.plusSeconds(59).getEpochSecond()).rs256();
        assertThat(verifier.verify(ok, spec()).subject()).isEqualTo("google-sub-1");
    }

    @Test
    @DisplayName("nbf 61 s in the future is rejected, 59 s is accepted")
    void should_applySkewToNbf() {
        assertRejected(OidcTokenFixture.google(NOW).claim("nbf", NOW.plusSeconds(61).getEpochSecond()).rs256());

        String ok = OidcTokenFixture.google(NOW).claim("nbf", NOW.plusSeconds(59).getEpochSecond()).rs256();
        assertThat(verifier.verify(ok, spec()).subject()).isEqualTo("google-sub-1");
    }

    @Test
    @DisplayName("a signature by a key the JWKS does not publish is rejected")
    void should_reject_when_signatureBad() {
        assertRejected(OidcTokenFixture.google(NOW).rs256ByForeignKey());
    }

    @Test
    @DisplayName("an unknown kid is rejected after exactly one (throttled) refetch")
    void should_rejectAfterOneRefetch_when_kidUnknown() {
        OidcSpec spec = spec();
        String jwt = OidcTokenFixture.google(NOW).kid("rotated-away").rs256();

        assertThatThrownBy(() -> verifier.verify(jwt, spec)).isInstanceOf(SocialTokenInvalidException.class);
        assertThatThrownBy(() -> verifier.verify(jwt, spec)).isInstanceOf(SocialTokenInvalidException.class);

        assertThat(fetches.get()).as("cold fetch only; the unknown-kid refetch is throttled to 1 per 60 s").isEqualTo(1);

        clock.advance(Duration.ofSeconds(61));
        assertThatThrownBy(() -> verifier.verify(OidcTokenFixture.google(clock.instant()).kid("rotated-away").rs256(),
                spec)).isInstanceOf(SocialTokenInvalidException.class);
        assertThat(fetches.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("a token without kid is rejected")
    void should_reject_when_kidMissing() {
        assertRejected(OidcTokenFixture.google(NOW).header("kid", null).rs256());
    }

    @Test
    @DisplayName("nonce: missing or wrong is rejected when expected, matching is accepted")
    void should_checkNonce_when_expected() {
        OidcSpec spec = spec("n-123");

        assertThatThrownBy(() -> verifier.verify(OidcTokenFixture.google(NOW).rs256(), spec))
                .isInstanceOf(SocialTokenInvalidException.class);
        assertThatThrownBy(() -> verifier.verify(OidcTokenFixture.google(NOW).claim("nonce", "n-999").rs256(), spec))
                .isInstanceOf(SocialTokenInvalidException.class);
        assertThat(verifier.verify(OidcTokenFixture.google(NOW).claim("nonce", "n-123").rs256(), spec).subject())
                .isEqualTo("google-sub-1");
    }

    @Test
    @DisplayName("alg=none is rejected")
    void should_reject_when_algNone() {
        assertRejected(OidcTokenFixture.google(NOW).algNone());
    }

    @Test
    @DisplayName("HS256 signed with the RSA public key (algorithm confusion) is rejected")
    void should_reject_when_hs256WithPublicKey() {
        assertRejected(OidcTokenFixture.google(NOW).hs256WithPublicKey());
    }

    @Test
    @DisplayName("an unsigned JWT (no signature segment) is rejected")
    void should_reject_when_unsigned() {
        assertRejected(OidcTokenFixture.google(NOW).unsigned());
    }

    private static Map<String, Object> foreignPublicJwk() {
        return new java.util.LinkedHashMap<>(Jwks.builder().key((RSAPublicKey) OidcTokenFixture.foreignKey().getPublic())
                .id(OidcTokenFixture.KID).algorithm("RS256").publicKeyUse("sig").build());
    }

    private String signedWith(java.security.KeyPair pair, io.jsonwebtoken.security.SecureDigestAlgorithm<java.security.PrivateKey, ?> alg) {
        return Jwts.builder().header().keyId(OidcTokenFixture.KID).and().issuer(OidcTokenFixture.GOOGLE_ISSUER)
                .audience().add(CLIENT).and().subject("google-sub-1").issuedAt(java.util.Date.from(NOW))
                .expiration(java.util.Date.from(NOW.plusSeconds(3600))).signWith(pair.getPrivate(), alg).compact();
    }

    @ParameterizedTest(name = "{0} header pointing at a URL serving the foreign key is never fetched; "
            + "foreign-signed token rejected, configured-key token accepted")
    @ValueSource(strings = {"jku", "x5u"})
    void should_ignoreUrlHeaders(String header) {
        JwksWireMockSupport attacker = new JwksWireMockSupport();
        try {
            attacker.serve(OidcTokenFixture.jwksJson(OidcTokenFixture.KID, OidcTokenFixture.foreignKey()));
            String url = attacker.url();

            assertRejected(OidcTokenFixture.google(NOW).header(header, url).rs256ByForeignKey());
            assertThat(verifier.verify(OidcTokenFixture.google(NOW).header(header, url).rs256(), spec()).subject())
                    .isEqualTo("google-sub-1");
            assertThat(attacker.requestCount()).as("the verifier never fetched the header URL").isZero();
        } finally {
            attacker.stop();
        }
    }

    @Test
    @DisplayName("an embedded foreign jwk header: foreign-signed token rejected, configured-key token accepted")
    void should_ignoreEmbeddedJwkHeader() {
        Map<String, Object> embedded = foreignPublicJwk();

        assertRejected(OidcTokenFixture.google(NOW).header("jwk", embedded).rs256ByForeignKey());
        assertThat(verifier.verify(OidcTokenFixture.google(NOW).header("jwk", embedded).rs256(), spec()).subject())
                .isEqualTo("google-sub-1");
    }

    @Test
    @DisplayName("RS256 is pinned: RS384 and RS512 tokens signed with the configured key and kid are rejected")
    void should_rejectOtherRsaAlgorithms_when_signedWithConfiguredKey() {
        assertThat(verifier.verify(signedWith(OidcTokenFixture.key(), Jwts.SIG.RS256), spec()).subject())
                .as("control: same builder with RS256 is accepted").isEqualTo("google-sub-1");

        assertRejected(signedWith(OidcTokenFixture.key(), Jwts.SIG.RS384));
        assertRejected(signedWith(OidcTokenFixture.key(), Jwts.SIG.RS512));
    }

    @ParameterizedTest(name = "missing {0} is rejected")
    @ValueSource(strings = {"sub", "exp", "iat", "iss", "aud"})
    void should_reject_when_requiredClaimMissing(String claim) {
        assertRejected(OidcTokenFixture.google(NOW).without(claim).rs256());
    }

    @Test
    @DisplayName("a blank sub is rejected")
    void should_reject_when_subBlank() {
        assertRejected(OidcTokenFixture.google(NOW).claim("sub", " ").rs256());
    }

    @Test
    @DisplayName("a non-string sub is rejected")
    void should_reject_when_subNotString() {
        assertRejected(OidcTokenFixture.google(NOW).claim("sub", 12345).rs256());
    }

    @Test
    @DisplayName("an oversize token is rejected")
    void should_reject_when_tokenOversize() {
        assertRejected("a".repeat(OidcIdTokenVerifier.MAX_TOKEN_CHARS + 1));
    }

    @ParameterizedTest(name = "malformed token \"{0}\" is rejected")
    @ValueSource(strings = {"", "not.a.jwt"})
    void should_reject_when_tokenMalformed(String jwt) {
        assertRejected(jwt);
    }

    @Test
    @DisplayName("an unreachable JWKS with a cold cache is SocialProviderUnavailableException, not an invalid token")
    void should_reportUnavailable_when_jwksUnreachable() {
        JwksKeyCache cache = keys(() -> {
            throw new IllegalStateException("down");
        });
        OidcSpec spec = new OidcSpec(Set.of(OidcTokenFixture.GOOGLE_ISSUER), cache, CLIENT, Duration.ofMinutes(10),
                null, clock);

        assertThatThrownBy(() -> verifier.verify(OidcTokenFixture.google(NOW).rs256(), spec))
                .isInstanceOf(SocialProviderUnavailableException.class);
    }

    // ── B682: one row per refusal reason ───────────────

    private void assertReason(String jwt, OidcSpec spec, SocialTokenInvalidException.Reason reason) {
        assertThatThrownBy(() -> verifier.verify(jwt, spec))
                .isInstanceOfSatisfying(SocialTokenInvalidException.class,
                        e -> assertThat(e.reason()).isEqualTo(reason));
    }

    private void assertReason(OidcTokenFixture.Builder token, SocialTokenInvalidException.Reason reason) {
        assertReason(token.rs256(), spec(), reason);
    }

    @Test
    @DisplayName("every rejection carries its own reason")
    void should_reportReason_when_rejected() {
        long now = NOW.getEpochSecond();
        OidcSpec spec = spec();
        assertReason(" ", spec, SocialTokenInvalidException.Reason.MALFORMED);
        assertReason("a".repeat(9000), spec, SocialTokenInvalidException.Reason.MALFORMED);
        assertReason(OidcTokenFixture.google(NOW).hs256WithPublicKey(), spec, SocialTokenInvalidException.Reason.ALG);
        assertReason(OidcTokenFixture.google(NOW).kid("nope").rs256(), spec,
                SocialTokenInvalidException.Reason.KID_UNKNOWN);
        assertReason(OidcTokenFixture.google(NOW).rs256ByForeignKey(), spec,
                SocialTokenInvalidException.Reason.SIGNATURE);
        assertReason(OidcTokenFixture.google(NOW).claim("exp", now - 61), SocialTokenInvalidException.Reason.EXPIRED);
        assertReason(OidcTokenFixture.google(NOW).claim("iss", "x"), SocialTokenInvalidException.Reason.ISS);
        assertReason(OidcTokenFixture.google(NOW).claim("aud", "x"), SocialTokenInvalidException.Reason.AUD);
        for (String claim : List.of("sub", "exp", "iat")) {
            assertReason(OidcTokenFixture.google(NOW).without(claim),
                    SocialTokenInvalidException.Reason.CLAIM_MISSING);
        }
        assertReason(OidcTokenFixture.google(NOW).claim("iat", now - 601), SocialTokenInvalidException.Reason.IAT_STALE);
        assertReason(OidcTokenFixture.google(NOW).claim("iat", now + 61), SocialTokenInvalidException.Reason.IAT_FUTURE);
        assertReason(OidcTokenFixture.google(NOW).claim("nonce", "other").rs256(), spec("expected"),
                SocialTokenInvalidException.Reason.NONCE_MISMATCH);
        assertThat(verifier.verify(OidcTokenFixture.google(NOW).claim("iat", now - 600).rs256(), spec()).subject())
                .isEqualTo("google-sub-1");
        assertThat(verifier.verify(OidcTokenFixture.google(NOW).claim("iat", now + 60).rs256(), spec()).subject())
                .isEqualTo("google-sub-1");
    }

    @Test
    @DisplayName("an empty configured audience rejects with AUD")
    void should_reportAud_when_audienceNotConfigured() {
        OidcSpec base = spec();
        OidcSpec empty = new OidcSpec(Set.of(OidcTokenFixture.GOOGLE_ISSUER), base.keys(), "",
                Duration.ofMinutes(10), null, clock);

        assertReason(OidcTokenFixture.google(NOW).rs256(), empty, SocialTokenInvalidException.Reason.AUD);
    }

    @Test
    @DisplayName("B687: a sign-in token without exp is CLAIM_MISSING unless the spec drops the requirement")
    void should_requireExp_byDefault() {
        String jwt = OidcTokenFixture.google(NOW).without("exp").rs256();

        assertReason(jwt, spec(), SocialTokenInvalidException.Reason.CLAIM_MISSING);
        assertThat(verifier.verify(jwt, spec().withoutRequiredExpiry()).subject()).isEqualTo("google-sub-1");
    }
}
