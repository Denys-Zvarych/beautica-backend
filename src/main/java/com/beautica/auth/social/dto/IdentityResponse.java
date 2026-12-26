package com.beautica.auth.social.dto;

import com.beautica.auth.social.SocialProvider;
import com.beautica.auth.social.UserIdentity;
import com.beautica.common.util.ContactMask;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;

/**
 * B673 (D1) — one linked sign-in identity of the CALLER, as listed by {@code GET /users/me/identities} and returned by
 * the link call. The provider email is masked ({@code o***@gmail.com}); the full snapshot and the subject never leave
 * the server. Own record of the signed-in user, never a public response.
 */
public record IdentityResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) SocialProvider provider,
        @Schema(types = {"string", "null"}, nullable = true, description = "Masked provider email; null when the "
                + "provider sent none.") String email,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant linkedAt,
        @Schema(requiredMode = Schema.RequiredMode.NOT_REQUIRED, description = "ADOPTED when this link made the "
                + "provider email the notifications email, else UNCHANGED; the identities list always says UNCHANGED.")
        EmailOutcome emailOutcome
) {

    public static IdentityResponse from(UserIdentity identity) {
        return new IdentityResponse(identity.getProvider(), ContactMask.email(identity.getEmail()),
                identity.getCreatedAt(), EmailOutcome.UNCHANGED);
    }

    public IdentityResponse withEmailOutcome(EmailOutcome outcome) {
        return new IdentityResponse(provider, email, linkedAt, outcome);
    }
}
