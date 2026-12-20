package com.beautica.auth.social.dto;

import com.beautica.auth.dto.AuthResponse;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * B672 (D1) — {@code data} of every social sign-in outcome, always HTTP 200. Fields that do not belong to the outcome
 * are omitted from the JSON: {@code SIGNED_IN} carries {@code auth}; {@code SIGNUP_REQUIRED} the ticket, the
 * suggested name and the masked email; {@code ACCOUNT_EXISTS} the ticket and the masked email.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SocialSignInResponse(
        Outcome outcome,
        AuthResponse auth,
        String socialTicket,
        String suggestedName,
        String maskedEmail
) {

    /** What the app does next. */
    public enum Outcome { SIGNED_IN, SIGNUP_REQUIRED, ACCOUNT_EXISTS }

    public static SocialSignInResponse signedIn(AuthResponse auth) {
        return new SocialSignInResponse(Outcome.SIGNED_IN, auth, null, null, null);
    }

    public static SocialSignInResponse signupRequired(String socialTicket, String suggestedName, String maskedEmail) {
        return new SocialSignInResponse(Outcome.SIGNUP_REQUIRED, null, socialTicket, suggestedName, maskedEmail);
    }

    public static SocialSignInResponse accountExists(String socialTicket, String maskedEmail) {
        return new SocialSignInResponse(Outcome.ACCOUNT_EXISTS, null, socialTicket, null, maskedEmail);
    }

    /** Carries tokens or a ticket — never in a log line. */
    @Override
    public String toString() {
        return "SocialSignInResponse[outcome=" + outcome + "]";
    }
}
