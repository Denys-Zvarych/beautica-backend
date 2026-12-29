package com.beautica.auth.social.support;

import tools.jackson.databind.ObjectMapper;
import io.jsonwebtoken.security.Jwks;
import io.jsonwebtoken.security.PublicJwk;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * B671 shared fixture (used by B672–B674) — signs Google-shaped and Apple-shaped OIDC ID tokens with local RSA keys.
 * Tokens are assembled by hand (header + payload JSON), so any claim or header can be absent, mistyped or hostile:
 * {@code alg=none}, HS256 keyed with the RSA public key, unsigned, array/missing {@code aud}, rogue {@code jku}.
 * One key pair per JVM; {@link #foreignKey()} is a second pair for bad-signature cases.
 */
public final class OidcTokenFixture {

    public static final String KID = "oidc-test-kid";
    public static final String GOOGLE_CLIENT_ID = "123456789-web.apps.googleusercontent.com";
    public static final String APPLE_CLIENT_ID = "app.beautica.test";
    public static final String GOOGLE_ISSUER = "https://accounts.google.com";
    public static final String APPLE_ISSUER = "https://appleid.apple.com";

    private static final ObjectMapper JSON = tools.jackson.databind.json.JsonMapper.builderWithJackson2Defaults().build();
    private static final KeyPair KEY = newKeyPair();
    private static final KeyPair FOREIGN_KEY = newKeyPair();

    private OidcTokenFixture() {
    }

    private static KeyPair newKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static KeyPair key() {
        return KEY;
    }

    public static KeyPair foreignKey() {
        return FOREIGN_KEY;
    }

    public static PublicKey publicKey() {
        return KEY.getPublic();
    }

    /** {@code {"keys":[<the test public key under KID>]}} — what a JWKS stub serves. */
    public static String jwksJson() {
        return jwksJson(KID, KEY);
    }

    public static String jwksJson(String kid, KeyPair pair) {
        PublicJwk<RSAPublicKey> jwk = Jwks.builder().key((RSAPublicKey) pair.getPublic()).id(kid)
                .algorithm("RS256").publicKeyUse("sig").build();
        return "{\"keys\":[" + Jwks.json(jwk) + "]}";
    }

    /** A Google-shaped token builder that passes every check at {@code now}. */
    public static Builder google(Instant now) {
        return new Builder(now).claim("iss", GOOGLE_ISSUER).claim("aud", GOOGLE_CLIENT_ID)
                .claim("sub", "google-sub-1").claim("email", "ann@example.com").claim("email_verified", true)
                .claim("given_name", "Ann").claim("family_name", "Koval").claim("name", "Ann Koval");
    }

    /** An Apple-shaped token builder that passes every check at {@code now}. */
    public static Builder apple(Instant now) {
        return new Builder(now).claim("iss", APPLE_ISSUER).claim("aud", APPLE_CLIENT_ID)
                .claim("sub", "apple-sub-1").claim("email", "ann@privaterelay.appleid.com")
                .claim("email_verified", "true").claim("is_private_email", "true");
    }

    /** Mutable claim/header set; the terminal methods pick how the token is signed. */
    public static final class Builder {
        private final Map<String, Object> header = new LinkedHashMap<>();
        private final Map<String, Object> payload = new LinkedHashMap<>();

        private Builder(Instant now) {
            header.put("alg", "RS256");
            header.put("typ", "JWT");
            header.put("kid", KID);
            payload.put("iat", now.getEpochSecond());
            payload.put("exp", now.plusSeconds(3600).getEpochSecond());
        }

        public Builder claim(String name, Object value) {
            payload.put(name, value);
            return this;
        }

        public Builder without(String name) {
            payload.remove(name);
            return this;
        }

        public Builder header(String name, Object value) {
            header.put(name, value);
            return this;
        }

        public Builder kid(String kid) {
            return header("kid", kid);
        }

        /** Signed RS256 with the fixture key. */
        public String rs256() {
            return signedWith(KEY);
        }

        /** Signed RS256 with a key the JWKS does not publish (bad signature). */
        public String rs256ByForeignKey() {
            return signedWith(FOREIGN_KEY);
        }

        /** {@code alg=none}, empty signature. */
        public String algNone() {
            header.put("alg", "none");
            return signingInput() + ".";
        }

        /** Header says RS256 but the signature segment is missing entirely. */
        public String unsigned() {
            return signingInput();
        }

        /** Algorithm-confusion attack: HS256, MAC key = the RSA public key's encoding. */
        public String hs256WithPublicKey() {
            header.put("alg", "HS256");
            String input = signingInput();
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(KEY.getPublic().getEncoded(), "HmacSHA256"));
                return input + "." + b64(mac.doFinal(input.getBytes(StandardCharsets.US_ASCII)));
            } catch (java.security.GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }

        private String signedWith(KeyPair pair) {
            String input = signingInput();
            try {
                Signature signature = Signature.getInstance("SHA256withRSA");
                signature.initSign(pair.getPrivate());
                signature.update(input.getBytes(StandardCharsets.US_ASCII));
                return input + "." + b64(signature.sign());
            } catch (java.security.GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }

        private String signingInput() {
            return b64(toJson(header)) + "." + b64(toJson(payload));
        }
    }

    private static byte[] toJson(Map<String, Object> map) {
        try {
            return JSON.writeValueAsBytes(map);
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String b64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
