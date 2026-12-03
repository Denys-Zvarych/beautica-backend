package com.beautica.common.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * B590 (SRCH-34/35, GST-90) — hiding of review providers on every public read. A hidden provider is turned into an
 * <b>unknown id</b> before the handler runs: the matched path variable ({@code masterId} / {@code salonId} /
 * {@code slug}) is replaced by a value that exists nowhere, so the endpoint answers exactly as it does for any unknown
 * id — same status, body, validation order and cache behaviour, by construction, with no per-endpoint message copy to
 * drift. Nothing reaches a service or a repository for the real id, so no OTP is consumed and no row is written.
 *
 * <p>The rule is generic, keyed on the matched handler pattern's variables — not on a hand-picked route list, so a new
 * public endpoint carrying one of these variables is covered without touching this class:
 * <ul>
 *   <li><b>{@code GET}/{@code HEAD} under {@code /api/v1/masters/**} and {@code /api/v1/salons/**}</b> (profile, slots,
 *       working days, services, reviews, summaries, portfolio, salon masters/services, {@code /masters/by-salon/{salonId}}
 *       …): every {@code masterId} / {@code salonId} variable is hidden when the id's side differs from the viewer's — a
 *       real or anonymous viewer never sees a review provider, a review viewer sees only review providers. A provider's
 *       own read is on its own side.</li>
 *   <li><b>Booking links</b> ({@code /api/v1/book/{slug}/**}, {@code /book/s/{slug}/**}, any method): dead for everyone for
 *       a review provider (guests are always real side, D4); a {@code masterId} variable naming a review master is dead too.</li>
 * </ul>
 * {@code /reviews/{reviewId}} resolves its provider from the review it loads anyway, so it is guarded in
 * {@code ReviewViewerService} (no extra statement here).
 *
 * <p>Side lookups are memory-only ({@link ReviewAccountRegistry}); with no account flagged the interceptor returns at once
 * and touches nothing. Deliberately NOT a bean ({@code @WebMvcTest} loads every {@code HandlerInterceptor} bean): it is
 * built by {@code ReviewVisibilityWebConfig} only when the registry exists.
 */
public class ReviewVisibilityInterceptor implements HandlerInterceptor {

    /** A master / salon id that no row carries (the nil UUID) — what a hidden id is replaced with. */
    static final UUID UNKNOWN_ID = new UUID(0L, 0L);

    /**
     * A booking slug no provider can own: it satisfies the public slug pattern but has consecutive hyphens, which the slug
     * generator never emits.
     */
    static final String UNKNOWN_SLUG = "hidden--review--provider";

    private static final String BOOK_PREFIX = "/api/v1/book/";
    private static final String SALON_LINK_PREFIX = "/api/v1/book/s/";
    private static final String MASTERS_PREFIX = "/api/v1/masters/";
    private static final String SALONS_PREFIX = "/api/v1/salons/";

    private final ReviewAccountRegistry registry;
    private final ReviewViewerSide viewerSide;

    public ReviewVisibilityInterceptor(ReviewAccountRegistry registry, ReviewViewerSide viewerSide) {
        this.registry = registry;
        this.viewerSide = viewerSide;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (registry.isEmpty()) {
            // Nothing flagged: no provider is hidden and no viewer is a review viewer — every response is untouched.
            return true;
        }
        Object matched = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (matched == null) {
            return true;
        }
        String pattern = matched.toString();
        boolean link = pattern.startsWith(BOOK_PREFIX);
        boolean read = ("GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod()))
                && (pattern.startsWith(MASTERS_PREFIX) || pattern.startsWith(SALONS_PREFIX));
        if (!link && !read) {
            return true;
        }
        @SuppressWarnings("unchecked")
        Map<String, String> original =
                (Map<String, String>) request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        if (original == null) {
            return true;
        }
        if (!original.containsKey("masterId") && !original.containsKey("salonId") && !original.containsKey("slug")) {
            return true;
        }
        Map<String, String> vars = new HashMap<>(original);
        boolean hidden = link ? hideLink(pattern.startsWith(SALON_LINK_PREFIX), vars) : hideRead(vars);
        if (hidden) {
            request.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, Map.copyOf(vars));
        }
        return true;
    }

    /** Public read: every master / salon id variable whose side differs from the viewer's becomes the unknown id. */
    private boolean hideRead(Map<String, String> vars) {
        boolean review = viewerSide.reviewViewer();
        boolean masterHidden = hideId(vars, "masterId", review, registry::isReviewMaster);
        boolean salonHidden = hideId(vars, "salonId", review, registry::isReviewSalon);
        return masterHidden || salonHidden;
    }

    /** Booking link: dead for everyone when the slug (or the addressed master) is a review provider's. */
    private boolean hideLink(boolean salonLink, Map<String, String> vars) {
        String slug = vars.get("slug");
        boolean deadSlug = slug != null
                && (salonLink ? registry.isReviewSalonSlug(slug) : registry.isReviewMasterSlug(slug));
        boolean deadMaster = registry.isReviewMaster(uuid(vars.get("masterId")));
        if (deadMaster) {
            vars.put("masterId", UNKNOWN_ID.toString());
        }
        if (deadSlug || deadMaster) {
            if (slug != null) {
                vars.put("slug", UNKNOWN_SLUG);
            }
            return true;
        }
        return false;
    }

    /** Side check: hidden when the id's side differs from the viewer's. A missing or non-UUID id is left alone. */
    private static boolean hideId(Map<String, String> vars, String name, boolean reviewViewer,
                                  Predicate<UUID> isReview) {
        UUID id = uuid(vars.get(name));
        if (id == null || isReview.test(id) == reviewViewer) {
            return false;
        }
        vars.put(name, UNKNOWN_ID.toString());
        return true;
    }

    /**
     * Parses exactly the way Spring's String-to-UUID converter does ({@code trim()} then {@code UUID.fromString}), so a
     * non-canonical spelling the handler would accept ({@code " <uuid>"}, {@code "aabbccdd-1-2-3-4"}) cannot slip past the
     * hiding. {@link #parseable} only skips values {@code UUID.fromString} would throw on anyway.
     */
    private static UUID uuid(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (!parseable(trimmed)) {
            return null;
        }
        try {
            return UUID.fromString(trimmed);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    /** {@code UUID.fromString} throws for any value over 36 chars or without exactly four hyphens: skip those up front. */
    private static boolean parseable(String value) {
        if (value.length() < 5 || value.length() > 36) {
            return false;
        }
        int hyphens = 0;
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) == '-') {
                hyphens++;
            }
        }
        return hyphens == 4;
    }
}
