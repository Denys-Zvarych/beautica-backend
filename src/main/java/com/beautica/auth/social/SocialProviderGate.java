package com.beautica.auth.social;

import com.beautica.common.exception.SocialAuthException;
import com.beautica.config.SocialAuthProperties;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;

/**
 * B672 (D15, AUTH-98 / AUTH-119) — the provider-flag matrix in ONE place. Each path asks the gate for the flag of the
 * provider it is about (for a ticket: the TICKET's provider, not the endpoint's) before it verifies or consumes
 * anything; a refusal is a 403 {@code SOCIAL_PROVIDER_DISABLED} and the caller's transaction writes nothing.
 * Step-up ({@code ReauthCheck}) and unlink never ask: AUTH-119 keeps them allowed while a provider is off.
 */
@Component
public class SocialProviderGate {

    private final SocialAuthProperties properties;

    public SocialProviderGate(SocialAuthProperties properties) {
        this.properties = properties;
    }

    public boolean isEnabled(SocialProvider provider) {
        return switch (provider) {
            case GOOGLE -> properties.google().enabled();
            case APPLE -> properties.apple().enabled();
        };
    }

    /**
     * B689 (D8) — whether {@code provider} may newly set the notifications email. Release of an already managed email
     * never asks.
     */
    public boolean isEmailAdoptionEnabled(SocialProvider provider) {
        return switch (provider) {
            case GOOGLE -> properties.googleEmailAdoption();
            case APPLE -> properties.appleEmailAdoption();
        };
    }

    /** @throws SocialAuthException 403 {@code SOCIAL_PROVIDER_DISABLED} */
    public void requireEnabled(SocialProvider provider) {
        if (!isEnabled(provider)) {
            throw new SocialAuthException(SocialAuthException.Code.SOCIAL_PROVIDER_DISABLED);
        }
    }

    /** D10 — the enabled providers, upper-case, for {@code GET /app/config}. */
    public List<String> enabledProviderNames() {
        return Arrays.stream(SocialProvider.values()).filter(this::isEnabled).map(Enum::name).toList();
    }
}
