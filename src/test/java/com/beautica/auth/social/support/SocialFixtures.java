package com.beautica.auth.social.support;

import java.util.ArrayList;
import java.util.List;

/** B687 shared fixtures that no single IT owns. */
public final class SocialFixtures {

    private static final String BASE64URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

    private SocialFixtures() {
    }

    /**
     * All 16 spellings of the last signature character that share its leading 2 bits (a 2048-bit RS256 signature is
     * 256 bytes, so the last base64url character carries 4 unused bits). The first element is {@code token} itself.
     */
    public static List<String> signatureVariants(String token) {
        int last = BASE64URL.indexOf(token.charAt(token.length() - 1));
        String head = token.substring(0, token.length() - 1);
        List<String> variants = new ArrayList<>();
        variants.add(token);
        for (int low = 0; low < 16; low++) {
            int index = (last & ~0x0F) | low;
            if (index != last) {
                variants.add(head + BASE64URL.charAt(index));
            }
        }
        return variants;
    }

    /** Other spellings of the same token that must never sign in twice: padding, standard alphabet, whitespace. */
    public static List<String> otherEncodings(String token) {
        int dot = token.lastIndexOf('.');
        String signature = token.substring(dot + 1);
        String head = token.substring(0, dot + 1);
        return List.of(token + "==", head + signature.replace('-', '+').replace('_', '/') + "=",
                " " + token, token + " ");
    }
}
