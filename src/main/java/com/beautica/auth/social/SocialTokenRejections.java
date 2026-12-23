package com.beautica.auth.social;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.lang.Nullable;

/**
 * B682 (D3) — makes a refused provider token visible: one INFO line and one {@code social.token.rejected} count per
 * rejection, recorded only at the boundary that answers the request (never inside a verifier). Enum names only; never
 * a token, {@code sub}, {@code aud} or email.
 */
public final class SocialTokenRejections {

    static final String METRIC = "social.token.rejected";
    private static final Logger log = LoggerFactory.getLogger(SocialTokenRejections.class);

    /** The kind of endpoint that refused the token. */
    public enum Route {
        PUBLIC,
        REAUTH,
        LINK
    }

    private SocialTokenRejections() {
    }

    /** @param registry null only where no registry bean exists (web slices); the log line is still written */
    public static void record(@Nullable MeterRegistry registry, Route route, SocialTokenInvalidException.Reason reason) {
        log.info("social_token_rejected reason={} route={}", reason, route);
        if (registry != null) {
            registry.counter(METRIC, "reason", reason.name(), "route", route.name()).increment();
        }
    }
}
