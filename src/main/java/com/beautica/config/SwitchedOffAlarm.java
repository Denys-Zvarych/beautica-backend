package com.beautica.config;

import com.beautica.common.observability.ExternalCallFailure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * Phase 791 D1 (REL-42) — something important is switched off on prod: one ERROR per switch shortly after start and
 * then once a day. An alarm, not a refused start: each switch is also an emergency lever. A missing variable counts as
 * off (the defaults below equal those of {@code application.yml}). The lines carry the switch name only.
 */
@Component
@Profile("prod & !staging")
public class SwitchedOffAlarm {

    private static final Logger log = LoggerFactory.getLogger(SwitchedOffAlarm.class);

    private final boolean phoneRegistration;
    private final boolean verifiedPhone;
    private final boolean push;
    private final boolean bookingSms;
    private final boolean googleSignIn;

    public SwitchedOffAlarm(
            @Value("${app.auth.require-phone-registration:false}") boolean phoneRegistration,
            @Value("${app.auth.require-verified-phone:false}") boolean verifiedPhone,
            @Value("${FIREBASE_ENABLED:false}") boolean push,
            @Value("${app.booking.sms.enabled:false}") boolean bookingSms,
            @Value("${app.auth.social.google.enabled:false}") boolean googleSignIn) {
        this.phoneRegistration = phoneRegistration;
        this.verifiedPhone = verifiedPhone;
        this.push = push;
        this.bookingSms = bookingSms;
        this.googleSignIn = googleSignIn;
    }

    @Scheduled(initialDelay = 1, fixedDelay = 24 * 60, timeUnit = TimeUnit.MINUTES)
    public void check() {
        report(phoneRegistration, "switch", "phone_registration_off");
        report(verifiedPhone, "switch", "verified_phone_off");
        report(push, "fcm", "disabled");
        report(bookingSms, "switch", "booking_sms_off");
        report(googleSignIn, "switch", "google_sign_in_off");
    }

    private static void report(boolean on, String service, String reason) {
        if (!on) {
            ExternalCallFailure.of(service, "config").reason(reason).log(log);
        }
    }
}
