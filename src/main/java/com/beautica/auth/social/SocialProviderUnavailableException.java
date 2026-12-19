package com.beautica.auth.social;

/**
 * B671 (D10) — the provider's signing keys could not be fetched and nothing usable is cached. B672 maps it to
 * {@code 503 SOCIAL_PROVIDER_UNAVAILABLE} with {@code Retry-After: 30}; no replay row is written.
 */
public class SocialProviderUnavailableException extends RuntimeException {

    public SocialProviderUnavailableException() {
        super("social provider unavailable", null, false, false);
    }
}
