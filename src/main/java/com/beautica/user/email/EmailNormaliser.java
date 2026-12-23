package com.beautica.user.email;

import java.util.Locale;

/**
 * B689 (D2) — the one normalisation of an email address: stripped and lower-cased with {@link Locale#ROOT}. Every
 * writer of {@code users.email} goes through it (CHECK {@code users_email_lower_ascii}).
 */
public final class EmailNormaliser {

    private EmailNormaliser() {
    }

    public static String normalise(String rawEmail) {
        return rawEmail.strip().toLowerCase(Locale.ROOT);
    }
}
