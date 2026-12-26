package com.beautica.auth.social;

/**
 * B671 (D9) — the ID token failed verification. ONE response type for every cause (signature, claims, freshness,
 * nonce, format), so a caller cannot become an oracle for which check failed. Carries no token or claim data;
 * B672 maps it to a 401.
 *
 * <p>B682 (D1): the {@link Reason} is for the server log and the metric only — it never reaches a response.
 */
public class SocialTokenInvalidException extends RuntimeException {

    /** Why a token was refused; enum names only are ever logged or tagged. */
    public enum Reason {
        MALFORMED,
        ALG,
        KID_UNKNOWN,
        SIGNATURE,
        EXPIRED,
        ISS,
        AUD,
        CLAIM_MISSING,
        IAT_STALE,
        IAT_FUTURE,
        NONCE_MISSING,
        NONCE_MISMATCH,
        NONCE_REPLAY,
        REPLAY,
        SUBJECT_NOT_LINKED
    }

    private final Reason reason;

    public SocialTokenInvalidException(Reason reason) {
        super("social token invalid", null, false, false);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
