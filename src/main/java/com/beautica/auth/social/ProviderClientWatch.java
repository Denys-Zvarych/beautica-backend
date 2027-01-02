package com.beautica.auth.social;

import com.beautica.auth.social.SocialTokenInvalidException.Reason;
import com.beautica.common.observability.SettingRefusalAlarm;

import java.util.List;
import java.util.function.Supplier;

/**
 * Phase 789 D2 — counts, per provider, tokens really signed by it but made for another client or issuer
 * ({@code wrong_client}); a success starts the count again. Every other refusal is the user's or an attacker's and is
 * not counted. The outcome of the check is passed on unchanged.
 */
public final class ProviderClientWatch {

    static final String WRONG_CLIENT = "wrong_client";
    static final int WRONG_CLIENT_LIMIT = 5;

    private final SettingRefusalAlarm alarm;
    private final String provider;

    /**
     * @param alarm     {@code null} to count nothing (tests)
     * @param provider  fixed word, the Sentry service
     * @param signingIn {@code false} while the provider is off or has no client: nothing is counted
     */
    public ProviderClientWatch(SettingRefusalAlarm alarm, String provider, boolean signingIn) {
        this.alarm = signingIn ? alarm : null;
        this.provider = provider;
    }

    public <T> T watch(Supplier<T> check) {
        T result;
        try {
            result = check.get();
        } catch (SocialTokenInvalidException e) {
            if (alarm != null && (e.reason() == Reason.AUD || e.reason() == Reason.ISS)) {
                alarm.refused(provider, null, WRONG_CLIENT, WRONG_CLIENT_LIMIT);
            }
            throw e;
        }
        if (alarm != null) {
            alarm.passed(provider, null, List.of(WRONG_CLIENT));
        }
        return result;
    }
}
