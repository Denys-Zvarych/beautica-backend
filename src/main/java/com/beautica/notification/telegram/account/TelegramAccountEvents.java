package com.beautica.notification.telegram.account;

import com.beautica.auth.Role;
import com.beautica.notification.inapp.entity.InAppNotificationType;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Phase 772 (D16) — which feed events reach a role's account Telegram. An allow-list per role: every other type, and
 * every new one, stays out. Whether the person has the feed row at all is decided by the feed write.
 */
public final class TelegramAccountEvents {

    private static final Set<InAppNotificationType> CLIENT_EVENTS = EnumSet.of(
            InAppNotificationType.BOOKING_CREATED,
            InAppNotificationType.BOOKING_RESCHEDULED,
            InAppNotificationType.BOOKING_DECLINED,
            InAppNotificationType.BOOKING_CANCELLED_SALON_CLOSED,
            InAppNotificationType.BOOKING_CANCELLED_MASTER_REMOVED,
            InAppNotificationType.BOOKING_REMINDER);

    /** An independent master and a salon admin: a decline is never theirs to be told about. */
    private static final Set<InAppNotificationType> PROVIDER_EVENTS = EnumSet.of(
            InAppNotificationType.BOOKING_CREATED,
            InAppNotificationType.BOOKING_RESCHEDULED,
            InAppNotificationType.BOOKING_CANCELLED_BY_CLIENT);

    /** A performing salon master or owner also learns that the salon cancelled. */
    private static final Set<InAppNotificationType> PERFORMER_EVENTS = EnumSet.of(
            InAppNotificationType.BOOKING_CREATED,
            InAppNotificationType.BOOKING_RESCHEDULED,
            InAppNotificationType.BOOKING_CANCELLED_BY_CLIENT,
            InAppNotificationType.BOOKING_DECLINED);

    private static final Map<Role, Set<InAppNotificationType>> BY_ROLE = Map.of(
            Role.CLIENT, CLIENT_EVENTS,
            Role.INDEPENDENT_MASTER, PROVIDER_EVENTS,
            Role.SALON_MASTER, PERFORMER_EVENTS,
            Role.SALON_OWNER, PERFORMER_EVENTS,
            Role.SALON_ADMIN, PROVIDER_EVENTS);

    private TelegramAccountEvents() {
    }

    public static boolean allows(InAppNotificationType type, Role role) {
        return BY_ROLE.getOrDefault(role, Set.of()).contains(type);
    }
}
