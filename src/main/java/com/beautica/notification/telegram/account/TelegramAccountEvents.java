package com.beautica.notification.telegram.account;

import com.beautica.auth.Role;
import com.beautica.notification.inapp.entity.InAppNotificationType;

import java.util.EnumSet;
import java.util.Set;

/**
 * Phase 772 (D16) — which feed events reach a role's account Telegram. An allow-list: every other type, and every new
 * one, stays out. Part 1 fills the CLIENT column only; the provider columns come with part 2.
 */
public final class TelegramAccountEvents {

    private static final Set<InAppNotificationType> CLIENT_EVENTS = EnumSet.of(
            InAppNotificationType.BOOKING_CREATED,
            InAppNotificationType.BOOKING_RESCHEDULED,
            InAppNotificationType.BOOKING_DECLINED,
            InAppNotificationType.BOOKING_CANCELLED_SALON_CLOSED,
            InAppNotificationType.BOOKING_CANCELLED_MASTER_REMOVED,
            InAppNotificationType.BOOKING_REMINDER);

    private TelegramAccountEvents() {
    }

    public static boolean allows(InAppNotificationType type, Role role) {
        return role == Role.CLIENT && CLIENT_EVENTS.contains(type);
    }
}
