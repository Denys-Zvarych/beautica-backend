package com.beautica.auth.filter;

import java.util.Locale;

/**
 * Phase 794 (D1, D3, REL-44) — the fixed name of every request limit: the metric tag, the log word and the alarm
 * reason. Never built from request data. The groups alarm differently ({@link RateLimitRefusals}).
 */
public enum RateLimitName {

    // Registration, sign-in, session, codes: one client refused often is exactly the case we look for.
    REGISTER(Group.CORE),
    LOGIN(Group.CORE),
    REFRESH(Group.CORE),
    SOCIAL_SIGNIN(Group.CORE),
    OTP_SEND(Group.CORE),
    OTP_VERIFY(Group.CORE),

    // The other sign-in, code and invite limits, and Apple's notifications (one real sender: D12).
    APPLE_NONCE(Group.SIGN_IN),
    VERIFY_EMAIL(Group.SIGN_IN),
    RESEND_VERIFICATION(Group.SIGN_IN),
    FORGOT_PASSWORD(Group.SIGN_IN),
    VERIFY_PASSWORD_RESET_OTP(Group.SIGN_IN),
    RESET_PASSWORD(Group.SIGN_IN),
    CHANGE_PASSWORD_OTP(Group.SIGN_IN),
    INVITE(Group.SIGN_IN),
    SALON_INVITE(Group.SIGN_IN),
    INVITE_VALIDATE(Group.SIGN_IN),
    INVITE_ACCEPT(Group.SIGN_IN),
    APPLE_NOTIFICATION(Group.SIGN_IN),

    // Everything else: a single scraper never trips it.
    LOGOUT(Group.OTHER),
    REVIEW_DECISION(Group.OTHER),
    REVIEW_PAGE(Group.OTHER),
    CATEGORY_REQUEST(Group.OTHER),
    SUGGEST_SERVICE_TYPE(Group.OTHER),
    SUPPORT_CONTACT(Group.OTHER),
    REVIEW_INVITE_READ(Group.OTHER),
    REVIEW_INVITE_WRITE(Group.OTHER),
    DEVICE_TOKEN(Group.OTHER),
    PORTFOLIO_UPLOAD_IP(Group.OTHER),
    MEDIA_UPLOAD(Group.OTHER),
    SLOTS(Group.OTHER),
    GUEST_AVAILABILITY(Group.OTHER),
    GUEST_INFO(Group.OTHER),
    GUEST_BOOKING(Group.OTHER),
    CANCEL_BOOKING(Group.OTHER),
    CANCEL_INFO(Group.OTHER),
    SEARCH(Group.OTHER),
    SEARCH_SUGGESTIONS(Group.OTHER),
    SETTLEMENT_SEARCH(Group.OTHER),
    DATED_SEARCH(Group.OTHER),
    CATALOGUE_BROWSE(Group.OTHER),
    CATALOGUE_BROWSE_USER(Group.OTHER),
    CATALOGUE_BROWSE_SIGNED_IN_IP(Group.OTHER),
    PROFILE_UPDATE(Group.OTHER),
    BULK_SERVICE_SETUP(Group.OTHER),
    SERVICE_WRITE(Group.OTHER),
    TELEGRAM_LINK_ISSUE(Group.OTHER),
    TELEGRAM_LINK_READ(Group.OTHER),
    REMOVE_ADMIN(Group.OTHER),
    ROTATE_STAFF(Group.OTHER),
    MODERATION_DECISION(Group.OTHER),
    MODERATION_PAGE(Group.OTHER),
    SELF_DELETE(Group.OTHER),
    BOOKING_WRITE(Group.OTHER),
    BOOKING_DECLINE(Group.OTHER),
    SCHEDULE_WRITE(Group.OTHER),
    STAFF_BOOKING_SMS(Group.OTHER),
    SALON_MASTER_SERVICES_READ(Group.OTHER),
    SALON_BOARD_READ(Group.OTHER),
    NOTIFICATION_FEED(Group.OTHER),
    PROVIDER_CLIENT_READ(Group.OTHER),
    FAVORITES_READ(Group.OTHER),
    BOOKING_LINK(Group.OTHER),
    PORTFOLIO_UPLOAD_USER(Group.OTHER),
    CLIENT_NOTE_WRITE(Group.OTHER),
    IDENTITY_WRITE(Group.OTHER),
    ACCOUNT_TELEGRAM_LINK(Group.OTHER),
    ACCOUNT_TELEGRAM_SWITCH_OFF(Group.OTHER),
    ACCOUNT_TELEGRAM_READ(Group.OTHER);

    /**
     * D3, D9 — refusals within ten minutes that raise the alarm, from how many clients at least, and how many alarms
     * the whole group may raise in any 6 h ({@code 0}: no limit over the names).
     */
    public enum Group {
        CORE(20, 1, 0),
        SIGN_IN(20, 1, 2),
        OTHER(50, 5, 2);

        private final int refusals;
        private final int clients;
        private final int places;

        Group(int refusals, int clients, int places) {
            this.refusals = refusals;
            this.clients = clients;
            this.places = places;
        }

        int refusals() {
            return refusals;
        }

        int clients() {
            return clients;
        }

        int places() {
            return places;
        }
    }

    private final Group group;
    private final String key;

    RateLimitName(Group group) {
        this.group = group;
        this.key = name().toLowerCase(Locale.ROOT);
    }

    public Group group() {
        return group;
    }

    /** The lower-case form used as metric tag, log word and alarm reason. */
    public String key() {
        return key;
    }
}
