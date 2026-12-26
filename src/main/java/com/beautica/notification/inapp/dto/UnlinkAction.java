package com.beautica.notification.inapp.dto;

import com.beautica.auth.social.SocialProvider;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * B673 (D9, AUTH-118) — one «Це не я — відключити» action on the password-reset notice, for ONE sign-in provider that
 * is still linked to the recipient's account. {@code path} is the app route that opens the unlink confirmation of
 * that provider ({@code /settings/sign-in-methods?unlink=GOOGLE}); the unlink itself still needs the usual step-up.
 * The email copy of the notice has no such action: an email is never an unlink credential.
 *
 * @param maskedEmail the provider email, masked ({@code o***@gmail.com}); null when the provider sent none
 */
public record UnlinkAction(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) SocialProvider provider,
        @Schema(types = {"string", "null"}, nullable = true) String maskedEmail,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String path
) {

    static final String PATH_PREFIX = "/settings/sign-in-methods?unlink=";

    public static UnlinkAction of(SocialProvider provider, String maskedEmail) {
        return new UnlinkAction(provider, maskedEmail, PATH_PREFIX + provider.name());
    }
}
