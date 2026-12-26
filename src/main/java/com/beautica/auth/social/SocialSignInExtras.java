package com.beautica.auth.social;

import java.util.Arrays;
import java.util.Objects;

/**
 * B674 — what an Apple sign-in carries beyond {@link SocialProfile}: the private-relay flag (D2) and the sealed refresh
 * token of the code exchange (D4, null when the exchange failed) with the client ID it was issued to (DV1). Google passes {@link #NONE}.
 */
public record SocialSignInExtras(boolean privateEmail, byte[] refreshTokenEnc, String appleClientId) {

    public static final SocialSignInExtras NONE = new SocialSignInExtras(false, null, null);

    @Override
    public boolean equals(Object o) {
        return o instanceof SocialSignInExtras other && privateEmail == other.privateEmail
                && Arrays.equals(refreshTokenEnc, other.refreshTokenEnc)
                && Objects.equals(appleClientId, other.appleClientId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(privateEmail, appleClientId) * 31 + Arrays.hashCode(refreshTokenEnc);
    }

    /** Never the sealed token. */
    @Override
    public String toString() {
        return "SocialSignInExtras[privateEmail=" + privateEmail + "]";
    }
}
