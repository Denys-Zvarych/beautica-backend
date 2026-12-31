package com.beautica.config;

import com.beautica.auth.Role;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.EnumSet;
import java.util.Set;

/**
 * Phase 772 (D13) — which roles may use an account Telegram link. Prefix {@code app.telegram.account}, env
 * {@code APP_TELEGRAM_ACCOUNT_ROLES} (comma list, default empty = the feature is off). An unknown role fails the
 * binding and therefore the boot. {@code app.telegram.enabled=false} wins over any value here.
 *
 * @param roles    roles switched on
 * @param question D25/D27 — the bot question and every text that names the app settings, env
 *                 {@code APP_TELEGRAM_ACCOUNT_QUESTION}, default off (on only after the app version with the settings row
 *                 is live)
 */
@ConfigurationProperties(prefix = "app.telegram.account")
public record TelegramAccountProperties(@DefaultValue Set<Role> roles,
                                        @DefaultValue("false") boolean question) {

    public TelegramAccountProperties {
        roles = roles == null || roles.isEmpty() ? Set.of() : Set.copyOf(EnumSet.copyOf(roles));
    }

    public boolean allows(Role role) {
        return roles.contains(role);
    }

    /** D27 — whether the bot and emails may name the app settings: question on and clients switched on. */
    public boolean appSettingsLive() {
        return question && allows(Role.CLIENT);
    }
}
