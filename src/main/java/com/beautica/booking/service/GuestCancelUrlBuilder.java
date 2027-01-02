package com.beautica.booking.service;

import com.beautica.booking.domain.GuestCancelToken;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Phase 412 — the guest's public cancel link, for the STAFF
 * walk-in confirmation SMS AND the LINK guest confirmation ({@code GuestBookingService}) — the single builder, so a
 * walk-in lands on the identical website cancel page (website 024). The raw token
 * only ever travels inside this URL; it is never logged.
 *
 * <p>Phase 435 follow-up — the link is {@code {app.frontend.base-url}/c/{token}} (was {@code /book/cancel/{token}},
 * ~70 chars = one whole UCS-2 SMS part). The website serves {@code /c/{token}} exactly like
 * {@code /book/cancel/{token}}; old links keep working there.
 */
@Component
public class GuestCancelUrlBuilder {

    /** Phase 435 follow-up — the short website alias; behaves exactly like {@code /book/cancel/{token}}. */
    private static final String CANCEL_PATH = "/c/";
    /** A short token or a legacy UUID after the path; what matched is still checked by {@link GuestCancelToken}. */
    private static final Pattern LINK = Pattern.compile(Pattern.quote(CANCEL_PATH) + "([0-9A-Za-z-]{16,36})");

    private final String frontendBaseUrl;

    public GuestCancelUrlBuilder(@Value("${app.frontend.base-url}") String frontendBaseUrl) {
        this.frontendBaseUrl = frontendBaseUrl;
    }

    /** {@code {base}/c/{token}} — for a short token AND a legacy UUID one (the website alias accepts both). */
    public String build(GuestCancelToken cancelToken) {
        return frontendBaseUrl + CANCEL_PATH + cancelToken.value();
    }

    /**
     * Phase 772 (D30) — the tokens of every guest page address in a rendered message; empty when it has none.
     *
     * @throws IllegalStateException when an address is there but its token cannot be read (never echoes either)
     */
    static List<GuestCancelToken> tokensIn(String text) {
        return LINK.matcher(text).results()
                .map(match -> GuestCancelToken.parse(match.group(1))
                        .orElseThrow(() -> new IllegalStateException("Unreadable guest page address")))
                .toList();
    }
}
