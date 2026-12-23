package com.beautica.auth.social;

import com.beautica.user.email.EmailNormaliser;

/**
 * B689 (D1) — which provider emails qualify as the notifications email: only a mailbox the provider itself hosts and
 * never reassigns. Reads the stored identity row only, never request fields.
 */
public final class ProviderEmailAuthority {

    private static final String GOOGLE_DOMAIN = "gmail.com";
    private static final String APPLE_RELAY_DOMAIN = "privaterelay.appleid.com";

    private ProviderEmailAuthority() {
    }

    public static boolean isAdoptable(UserIdentity identity) {
        if (identity.getEmail() == null || !identity.isEmailVerified()) {
            return false;
        }
        String domain = domainOf(EmailNormaliser.normalise(identity.getEmail()));
        return switch (identity.getProvider()) {
            case GOOGLE -> GOOGLE_DOMAIN.equals(domain);
            case APPLE -> APPLE_RELAY_DOMAIN.equals(domain) && !identity.isEmailRelayDisabled();
        };
    }

    /** The part after the last {@code @}; empty when there is no local part or no {@code @}. */
    private static String domainOf(String email) {
        int at = email.lastIndexOf('@');
        return at < 1 ? "" : email.substring(at + 1);
    }
}
