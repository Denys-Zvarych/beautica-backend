package com.beautica.auth.filter;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * TEMPORARY (phase B524, removed by phase 525). The one place that turns an untrusted header value into safe log
 * text: a masked address plus a keyed tag, or {@code bad(<length>)}. The raw value never leaves this class.
 */
final class MaskedIp {

    private static final String HMAC = "HmacSHA256";
    private static final int TAG_BYTES = 3;
    private static final Pattern WITH_PORT = Pattern.compile("(?:\\[([^\\]]*)]|([^:\\[\\]]*)):\\d{1,5}");

    private final SecretKeySpec key;

    MaskedIp() {
        byte[] secret = new byte[32];
        new SecureRandom().nextBytes(secret);
        this.key = new SecretKeySpec(secret, HMAC);
    }

    /** {@code -} for an absent value, the masked address (optionally {@code :port}), else {@code bad(<length>)}. */
    String render(String value) {
        if (value == null) {
            return "-";
        }
        InetAddress address = ClientIpResolver.parseIpLiteral(value);
        if (address != null) {
            return mask(address);
        }
        InetAddress hostPart = addressBeforePort(value);
        return hostPart != null ? mask(hostPart) + ":port" : "bad(" + value.length() + ")";
    }

    boolean isAddress(String value) {
        return ClientIpResolver.parseIpLiteral(value) != null || addressBeforePort(value) != null;
    }

    private static InetAddress addressBeforePort(String value) {
        if (value == null) {
            return null;
        }
        Matcher m = WITH_PORT.matcher(value.trim());
        if (!m.matches()) {
            return null;
        }
        return ClientIpResolver.parseIpLiteral(m.group(1) != null ? m.group(1) : m.group(2));
    }

    private String mask(InetAddress address) {
        byte[] b = address.getAddress();
        String prefix = address instanceof Inet4Address
                ? (b[0] & 0xff) + "." + (b[1] & 0xff) + "." + (b[2] & 0xff) + ".x"
                : group(b, 0) + ":" + group(b, 2) + ":" + group(b, 4) + ":" + group(b, 6) + "::x";
        return prefix + "#" + tag(b);
    }

    private static String group(byte[] b, int at) {
        return Integer.toHexString((b[at] & 0xff) << 8 | (b[at + 1] & 0xff));
    }

    private String tag(byte[] address) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(key);
            return HexFormat.of().formatHex(mac.doFinal(address), 0, TAG_BYTES);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC unavailable", e);
        }
    }
}
