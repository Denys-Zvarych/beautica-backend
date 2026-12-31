package com.beautica.notification.telegram.account;

import com.beautica.auth.Role;
import com.beautica.config.TelegramAccountProperties;
import com.beautica.config.TelegramProperties;
import com.beautica.notification.inapp.entity.InAppNotificationType;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * Phase 772 (D15) — the two facts the feed write needs: whether the role setting is filled (then the fan-out statement
 * is used even with push off) and whether an event of a type can reach any switched-on role while the channel is on.
 */
@Component
public class TelegramAccountFanOut {

    private final boolean channelOn;
    private final Set<Role> roles;

    @Autowired
    public TelegramAccountFanOut(TelegramProperties properties, TelegramAccountProperties accountProperties) {
        this(properties.enabled(), accountProperties.roles());
    }

    private TelegramAccountFanOut(boolean channelOn, Set<Role> roles) {
        this.channelOn = channelOn;
        this.roles = roles;
    }

    /** Role setting empty: the feed write never touches Telegram. */
    public static TelegramAccountFanOut off() {
        return new TelegramAccountFanOut(false, Set.of());
    }

    /** A fan-out with the channel on for {@code roles}; for wiring tests. */
    public static TelegramAccountFanOut forRoles(Set<Role> roles) {
        return new TelegramAccountFanOut(true, Set.copyOf(roles));
    }

    public boolean configured() {
        return !roles.isEmpty();
    }

    public boolean enqueues(InAppNotificationType type) {
        return channelOn && roles.stream().anyMatch(role -> TelegramAccountEvents.allows(type, role));
    }
}
