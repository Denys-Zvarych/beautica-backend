package com.beautica.auth.social.apple;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.math.BigInteger;
import java.security.AlgorithmParameters;
import java.security.spec.ECFieldFp;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.EllipticCurve;
import java.util.stream.Stream;
import java.util.Arrays;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("ApplePrivateKeys — only a PKCS#8 secp256r1 key is accepted (B674 D5)")
class ApplePrivateKeysTest {

    private static final byte[] OID_EC_PUBLIC_KEY = {0x2A, (byte) 0x86, 0x48, (byte) 0xCE, 0x3D, 0x02, 0x01};
    private static final byte[] OID_SECP256K1 = {0x2B, (byte) 0x81, 0x04, 0x00, 0x0A};

    @Test
    @DisplayName("a secp256r1 .p8 parses")
    void should_parse_when_keyIsP256() throws Exception {
        String pem = pem(generate("secp256r1"));

        assertThat(ApplePrivateKeys.parse(pem)).isNotNull();
    }

    @Test
    @DisplayName("a secp384r1 key is rejected")
    void should_reject_when_keyIsP384() throws Exception {
        String pem = pem(generate("secp384r1"));

        assertThatThrownBy(() -> ApplePrivateKeys.parse(pem)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("a secp256k1 PKCS#8 key (256-bit order, wrong curve) is rejected (by the JDK or our curve check)")
    void should_reject_when_keyIsSecp256k1() {
        byte[] scalar = new byte[32];
        Arrays.fill(scalar, (byte) 1);
        String pem = pem(pkcs8(OID_SECP256K1, scalar));

        assertThatThrownBy(() -> ApplePrivateKeys.parse(pem))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("BEGIN");
    }

    @ParameterizedTest(name = "{0} -> {2}")
    @MethodSource("curveSpecs")
    @DisplayName("isP256 compares curve, generator, order and cofactor by value")
    void should_matchExactP256_when_specsCompared(String label, ECParameterSpec spec, boolean expected) {
        assertThat(ApplePrivateKeys.isP256(spec)).isEqualTo(expected);
    }

    static Stream<Arguments> curveSpecs() throws Exception {
        ECParameterSpec real = p256();
        EllipticCurve curve = real.getCurve();
        ECPoint g = real.getGenerator();
        BigInteger order = real.getOrder();
        int cofactor = real.getCofactor();
        return Stream.of(
                Arguments.of("the real spec", real, true),
                Arguments.of("an equal copy rebuilt from parts", spec(curve.getA(), curve.getB(), g, order, cofactor),
                        true),
                Arguments.of("curve b + 1", spec(curve.getA(), curve.getB().add(BigInteger.ONE), g, order, cofactor),
                        false),
                Arguments.of("generator x + 1", spec(curve.getA(), curve.getB(),
                        new ECPoint(g.getAffineX().add(BigInteger.ONE), g.getAffineY()), order, cofactor), false),
                Arguments.of("order + 2 (still 256 bits)", spec(curve.getA(), curve.getB(), g,
                        order.add(BigInteger.TWO), cofactor), false),
                Arguments.of("cofactor 2", spec(curve.getA(), curve.getB(), g, order, 2), false));
    }

    private static ECParameterSpec p256() throws GeneralSecurityException {
        AlgorithmParameters parameters = AlgorithmParameters.getInstance("EC");
        parameters.init(new ECGenParameterSpec("secp256r1"));
        return parameters.getParameterSpec(ECParameterSpec.class);
    }

    /** Rebuilt from parts (new EllipticCurve / ECPoint), so equality is by value, never by identity. */
    private static ECParameterSpec spec(BigInteger a, BigInteger b, ECPoint g, BigInteger order, int cofactor)
            throws GeneralSecurityException {
        ECFieldFp field = (ECFieldFp) p256().getCurve().getField();
        EllipticCurve curve = new EllipticCurve(new ECFieldFp(field.getP()), a, b);
        return new ECParameterSpec(curve, new ECPoint(g.getAffineX(), g.getAffineY()), order, cofactor);
    }

    private static byte[] generate(String curve) throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec(curve));
        return generator.generateKeyPair().getPrivate().getEncoded();
    }

    /** PKCS#8: SEQ { INT 0, SEQ { OID id-ecPublicKey, OID curve }, OCTET { SEQ { INT 1, OCTET scalar } } }. */
    private static byte[] pkcs8(byte[] curveOid, byte[] scalar) {
        byte[] ecPrivateKey = der(0x30, concat(new byte[]{0x02, 0x01, 0x01}, der(0x04, scalar)));
        byte[] algorithm = der(0x30, concat(der(0x06, OID_EC_PUBLIC_KEY), der(0x06, curveOid)));
        return der(0x30, concat(new byte[]{0x02, 0x01, 0x00}, algorithm, der(0x04, ecPrivateKey)));
    }

    private static byte[] der(int tag, byte[] content) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        out.write(content.length);
        out.writeBytes(content);
        return out.toByteArray();
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    private static String pem(byte[] pkcs8) {
        return "-----BEGIN PRIVATE KEY-----\n" + Base64.getEncoder().encodeToString(pkcs8)
                + "\n-----END PRIVATE KEY-----";
    }
}
