package com.beautica.config.appcheck;

import com.beautica.common.observability.ExternalCallFailure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * B514 (AUTH-54) — prod may run App Check in {@code LOG_ONLY} as the incident lever, but it must never be left on
 * silently. Phase 793 (D6): while it is on, {@code AppCheckProofs} raises this every 6 hours (service
 * {@code app-check}, reason {@code log_only}); the bean exists on prod only, so staging may run any mode quietly.
 */
@Component
@Profile("prod & !staging")
public class AppCheckLogOnlyAlarm {

    private static final Logger log = LoggerFactory.getLogger(AppCheckLogOnlyAlarm.class);

    /** D9: the code does not check that a good token is newer than the repair; the line says it. */
    private static final String BACK_TO_ENFORCE = "ENFORCE only if last_ok is newer than the repair; ";

    /** @param detail ages and counts only — never a token, a phone or a whole app id */
    public void raise(String detail) {
        ExternalCallFailure.of("app-check", "proof")
                .reason("log_only")
                .detail(BACK_TO_ENFORCE + detail)
                .log(log);
    }
}
