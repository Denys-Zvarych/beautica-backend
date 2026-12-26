package com.beautica.auth.social.apple;

import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.interfaces.ECPrivateKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;

/**
 * B674 (D5, D10) — parses the Apple {@code .p8} (PKCS#8 PEM, EC P-256). Used at boot (a bad key fails the start) and
 * by {@link AppleClientSecretFactory}. The key text never appears in a message.
 */
public final class ApplePrivateKeys {

    private static final ECParameterSpec P256 = p256();

    private ApplePrivateKeys() {
    }

    /**
     * @param pem the PEM text; literal {@code \n} escapes (a single-line env var) are accepted
     * @throws IllegalStateException when it is not a PKCS#8 EC P-256 private key
     */
    public static ECPrivateKey parse(String pem) {
        try {
            String body = pem.replace("\\n", "\n")
                    .replaceAll("-----(BEGIN|END) [A-Z ]+-----", "")
                    .replaceAll("\\s", "");
            PrivateKey key = KeyFactory.getInstance("EC")
                    .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(body)));
            if (key instanceof ECPrivateKey ec && isP256(ec.getParams())) {
                return ec;
            }
        } catch (InvalidKeySpecException | IllegalArgumentException | java.security.NoSuchAlgorithmException e) {
            // fall through: one message, no key material
        }
        throw new IllegalStateException(
                "app.auth.social.apple.private-key (APP_AUTH_APPLE_PRIVATE_KEY) must be a PKCS#8 EC P-256 PEM (.p8)");
    }

    /** Exactly secp256r1: curve (field, a, b), generator, order and cofactor — not merely a 256-bit order. */
    static boolean isP256(ECParameterSpec params) {
        return P256.getCurve().equals(params.getCurve())
                && P256.getGenerator().equals(params.getGenerator())
                && P256.getOrder().equals(params.getOrder())
                && P256.getCofactor() == params.getCofactor();
    }

    private static ECParameterSpec p256() {
        try {
            AlgorithmParameters parameters = AlgorithmParameters.getInstance("EC");
            parameters.init(new ECGenParameterSpec("secp256r1"));
            return parameters.getParameterSpec(ECParameterSpec.class);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("secp256r1 is unavailable in this JVM", e);
        }
    }
}
