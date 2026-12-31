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
 * @param roles roles switched on
 */
@ConfigurationProperties(prefix = "app.telegram.account")
public record TelegramAccountProperties(@DefaultValue Set<Role> roles) {

    public TelegramAccountProperties {
        roles = roles == null || roles.isEmpty() ? Set.of() : Set.copyOf(EnumSet.copyOf(roles));
    }

    public boolean allows(Role role) {
        return roles.contains(role);
    }
}
