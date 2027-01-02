package com.beautica.auth.filter;

import com.beautica.common.security.BearerTokenExtractor;
import com.beautica.common.security.ConstantTimeSecrets;
import com.beautica.config.AuthLimitsProperties;
import com.beautica.config.BookingInfoWorkerProperties;
import com.beautica.config.ClientIpProperties;
import com.beautica.config.RateLimitConfig;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.BandwidthBuilder;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import com.beautica.common.web.RequestMatchPath;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class AuthRateLimitFilter extends OncePerRequestFilter {

    private static final byte[] TOO_MANY_REQUESTS_BODY =
            "{\"error\":\"Too many requests\"}".getBytes(StandardCharsets.UTF_8);

    /**
     * Request attribute set on a catalogue-browse / public-profile GET that carries a
     * {@code Bearer} token (B8 regression fix, 2026-10-05). This filter runs BEFORE
     * {@code JwtAuthenticationFilter}, so it cannot tell a real owner's token from a forged one;
     * instead of charging the anonymous per-IP {@code catalogueBrowseBuckets} it DEFERS the
     * decision, storing the already-resolved, length-clamped client-IP bucket key under this
     * attribute. {@code BookingRateLimitFilter} (after the JWT filter) then charges the caller's
     * per-PRINCIPAL bucket when the token authenticated, or falls back to
     * {@code catalogueBrowseBuckets} under this exact IP key when it did not (forged, expired,
     * revoked, refresh-token-as-bearer, …) — so presenting a bogus bearer never skips throttling.
     * Request attributes are server-side only; a client cannot set one.
     */
    public static final String CATALOGUE_BROWSE_DEFERRED_IP_KEY_ATTRIBUTE =
            AuthRateLimitFilter.class.getName() + ".catalogueBrowseDeferredIpKey";

    private static final String REGISTER_PATH = "/api/v1/auth/register";
    private static final String REGISTER_IM_PATH = "/api/v1/auth/register/independent-master";
    private static final String LOGIN_PATH = "/api/v1/auth/login";
    // B672 (D9, AUTH-98) — social sign-in. google / apple share ONE per-IP bucket (20 / 15 min); register shares the
    // /auth/register bucket and link-login shares the /auth/login bucket, so a client cannot dodge a limit by switching
    // endpoint (a link-login is a password guess, exactly like a login).
    private static final String SOCIAL_GOOGLE_PATH = "/api/v1/auth/social/google";
    private static final String SOCIAL_APPLE_PATH = "/api/v1/auth/social/apple";
    // B674 (D1, D8, R-BS17/R-BS18) — Apple nonce (20 / 15 min per client) and server-to-server notifications (120 / min per IP).
    private static final String SOCIAL_APPLE_NONCE_PATH = "/api/v1/auth/social/apple/nonce";
    private static final String APPLE_NOTIFICATIONS_PATH = "/api/v1/auth/apple/notifications";
    private static final int APPLE_NOTIFICATION_RETRY_AFTER_SECONDS = 60;
    private static final String SOCIAL_REGISTER_PATH = "/api/v1/auth/social/register";
    private static final String SOCIAL_LINK_LOGIN_PATH = "/api/v1/auth/social/link-login";
    private static final int SOCIAL_SIGNIN_RETRY_AFTER_SECONDS = 900;
    // B673 (D8, S5) — the identity link / unlink POSTs are limited ONLY post-JWT, per (account, network), in
    // BookingRateLimitFilter; there is no pre-JWT per-IP bucket (unauthenticated POSTs could drain it). The matcher below
    // is shared with that filter.
    private static final String IDENTITIES_PATH_PREFIX = "/api/v1/users/me/identities/";
    private static final String REFRESH_PATH = "/api/v1/auth/refresh";
    private static final String VERIFY_EMAIL_PATH = "/api/v1/auth/verify-email";
    private static final String RESEND_VERIFICATION_PATH = "/api/v1/auth/resend-verification";
    private static final String FORGOT_PASSWORD_PATH = "/api/v1/auth/forgot-password";
    private static final String VERIFY_PASSWORD_RESET_OTP_PATH = "/api/v1/auth/verify-password-reset-otp";
    private static final String RESET_PASSWORD_PATH = "/api/v1/auth/reset-password";
    private static final String CHANGE_PASSWORD_OTP_PATH = "/api/v1/users/me/change-password/request-otp";
    private static final String INVITE_PATH = "/api/v1/auth/invite";
    // The two invite-TOKEN endpoints an invitee (not the inviting SALON_OWNER/SALON_ADMIN) hits
    // directly from the emailed link — both permitAll() in SecurityConfig, both exact matches so
    // neither can collide with INVITE_PATH ("/api/v1/auth/invite", no trailing segment) or with
    // each other. See INVITE_VALIDATE_CAPACITY / INVITE_ACCEPT_CAPACITY for why each has its own
    // bucket and sizing rather than sharing inviteBuckets above (that bucket protects an
    // AUTHENTICATED admin's send-invite action; these protect an UNAUTHENTICATED invitee's
    // read-then-write flow — different actor population, different risk).
    private static final String INVITE_VALIDATE_PATH = "/api/v1/auth/invite/validate";
    private static final String INVITE_ACCEPT_PATH = "/api/v1/auth/invite/accept";
    private static final String LOGOUT_PATH = "/api/v1/auth/logout";
    // The two master-availability READ endpoints, which share ONE bucket (slotsBuckets) because they are
    // the same class of request from the same screen: the client booking calendar fetches
    // /working-days for the visible month, then /slots for the tapped day. Same technique as
    // rotateStaffBuckets (one bucket for one class of endpoint).
    //
    // /working-days was previously UNTHROTTLED — nothing in this filter matched /api/v1/masters/** except
    // /slots, and the booking-write bucket only covers /api/v1/bookings. That mattered because its
    // master-bookable-days cache is keyed on the RAW client-supplied {from, to}: an authenticated caller
    // rotating `from` by a day could force an unbounded stream of cache misses, evicting every legitimate
    // entry (2 000-entry cache) and turning each miss into 4 DB queries + a full slot walk. The other half
    // of that fix is the ≤63-day window cap in SlotCalculationService#assertBookableSpan, which bounds the
    // COST and SIZE of a single miss; this bucket bounds the RATE.
    private static final String MASTER_AVAILABILITY_PATH_PREFIX = "/api/v1/masters/";
    private static final String SLOTS_PATH_SUFFIX = "/slots";
    private static final String WORKING_DAYS_PATH_SUFFIX = "/working-days";
    private static final String DEVICE_TOKEN_PATH = "/api/v1/devices/token";
    private static final String MEDIA_PATH_PREFIX = "/api/v1/media/";
    // Phase 343 salon logo/cover: POST/DELETE /api/v1/salons/{salonId}/media/{slot}. Same R2 upload cost
    // class as /api/v1/media/*, so it shares mediaUploadBuckets (see isSalonImagePath).
    private static final String SALON_IMAGE_PATH_PREFIX = "/api/v1/salons/";
    private static final String SALON_IMAGE_SEGMENT = "/media/";
    // Phase 362 salon portfolio: POST /api/v1/salons/{salonId}/portfolio and
    // DELETE /api/v1/salons/{salonId}/portfolio/{mediaId}. Same R2 cost class — shares mediaUploadBuckets
    // (see isSalonPortfolioPath). The public GET on the same path is never matched (POST/DELETE branch only).
    private static final String SALON_PORTFOLIO_SEGMENT = "/portfolio";
    private static final String PROFILE_UPDATE_PATH = "/api/v1/independent-masters/me/profile";
    private static final String USER_ME_PATH = "/api/v1/users/me";
    private static final String IM_LOCALITY_PATH = "/api/v1/independent-masters/me";
    private static final String MASTERS_ME_PROFILE_PATH = "/api/v1/masters/me/profile";
    private static final String CATEGORY_REQUEST_PATH = "/api/v1/service-categories/requests";
    private static final String SUGGEST_SERVICE_TYPE_PATH = "/api/v1/service-types/suggest";
    // Bulk-service-create endpoints. The independent path is an exact match;
    // the salon path carries {salonId}/{masterId} variables, so it is matched by prefix +
    // suffix (same technique as the parameterized SLOTS_PATH below).
    private static final String BULK_IM_SERVICES_PATH = "/api/v1/independent-masters/me/services/bulk";
    private static final String BULK_SALON_SERVICES_PREFIX = "/api/v1/salons/";
    private static final String BULK_SALON_SERVICES_SUFFIX = "/services/bulk";
    // SINGLE-item service write routes (ServiceController), all sharing serviceWriteBuckets.
    // Three shapes:
    //   1. exact  POST   /api/v1/independent-masters/me/services            (IM single-create)
    //   2. prefix+suffix POST /api/v1/salons/{salonId}/services  AND
    //                    POST /api/v1/salons/{salonId}/masters/{masterId}/services
    //      — both carry path variables and both end in the literal "/services", so one
    //        prefix+suffix rule covers the salon-side single-creates (same technique as
    //        BULK_SALON_SERVICES above). It cannot collide with the bulk route, which ends in
    //        "/services/bulk", nor with the salon-invite route, which ends in "/invite".
    //   3. prefix PATCH/DELETE /api/v1/services/{serviceDefId}
    //      — one prefix covers the update and deactivate routes. It cannot collide
    //        with /api/v1/service-categories/** or /api/v1/service-types/**, which do not start
    //        with the literal "services/" segment.
    //      The photo routes POST/DELETE /api/v1/services/{serviceDefId}/photo are NOT in this
    //      bucket: they are R2 image writes and share mediaUploadBuckets (see isServicePhotoPath),
    //      matched by the earlier media branch so this prefix rule never sees them.
    //
    // Phase 309 added GET /api/v1/salons/{salonId}/masters/{masterId}/services (the salon
    // management read) at the SAME prefix+suffix as shape 2's salon single-create POST. It does
    // NOT join serviceWriteBuckets: every branch below that matches SALON_SINGLE_SERVICE_PREFIX/
    // SUFFIX is additionally gated on HttpMethod.POST.matches(method), so the GET falls through
    // unthrottled, same as every other authenticated read on this controller. Noted here only so
    // this inventory stays truthful about every route living at this path.
    //
    // Phase 314 audit gave the SIBLING public read — GET /api/v1/salons/{salonId}/services (shape
    // 2's OTHER route, the 2-segment one) — its own bucket, catalogueBrowseBuckets (see that
    // field's javadoc + RateLimitConfig#catalogueBrowseCapacity). It reuses these SAME
    // SALON_SINGLE_SERVICE_PREFIX/SUFFIX constants but is matched via
    // isSalonCatalogueServicesPath, which additionally checks the middle segment is a bare
    // {salonId} with no further "/" — precisely so it does NOT also catch the Phase 309 GET two
    // paragraphs above, which stays the documented accepted-risk exception it always was.
    private static final String IM_SINGLE_SERVICE_PATH = "/api/v1/independent-masters/me/services";
    private static final String SALON_SINGLE_SERVICE_PREFIX = "/api/v1/salons/";
    private static final String SALON_SINGLE_SERVICE_SUFFIX = "/services";
    // GET /api/v1/masters/{masterId}/services — the public master-catalogue read, matched by
    // prefix + suffix (same technique as SALON_SINGLE_SERVICE, {masterId} is one path segment).
    // Reuses MASTER_AVAILABILITY_PATH_PREFIX ("/api/v1/masters/") for the prefix half. No other
    // route under that prefix ends in the literal "/services" (unlike the salon side), so a plain
    // prefix+suffix check is unambiguous here — no disambiguation helper needed.
    private static final String MASTER_SERVICES_PATH_SUFFIX = "/services";
    // Phase 437 — GET /api/v1/app/config, the public app compatibility config. Joins the catalogue-browse
    // branch (decision 4): anonymous callers are charged per IP on catalogueBrowseBuckets, a Bearer-carrying
    // call is deferred exactly like the other routes there. No new bucket bean.
    static final String APP_CONFIG_PATH = "/api/v1/app/config";
    // B539 / W050 — GET /api/v1/service-categories/approved became permitAll (website booking pages read the category
    // icons anonymously). Same catalogue-browse treatment as APP_CONFIG_PATH: anonymous per IP, Bearer deferred.
    static final String APPROVED_CATEGORIES_PATH = "/api/v1/service-categories/approved";
    // permitAll public profile/roster reads, throttled to cap id-sweeps (audit 2026-10-05,
    // finding 2; the roster reads run an uncached bookability EXISTS gate per request via
    // MasterRepository#findBookableIdsBySalonId): GET /api/v1/masters/{id}, GET /api/v1/masters/by-salon/{salonId},
    // GET /api/v1/salons/{id} and GET /api/v1/salons/{id}/masters. The {id} segment is captured as
    // ANY single segment ([^/]+) and accepted only if it parses as a UUID exactly the way Spring's
    // router does (see isUuidPathVariable) — NOT a bare prefix, so the authenticated siblings at the
    // same prefix (/masters/me, /salons/mine, /masters/by-salon, …) never enter the anonymous per-IP
    // bucket (cycle-2 B8), and NOT a strict canonical-36-char regex either: Spring trims the path
    // variable and UUID.fromString accepts short forms, so "%20<uuid>", "<uuid>%20" and
    // "a1b2c3d-e4f-…" all reach the handler and used to skip the throttle (re-audit 2026-10-05).
    // Group 1 = the {id} of the single-segment reads, group 2 = the {id} of /salons/{id}/masters.
    private static final Pattern PUBLIC_PROFILE_READ_PATH = Pattern.compile(
            "^/api/v1/(?:masters/(?:by-salon/)?|salons/)([^/]+)$"
                    + "|^/api/v1/salons/([^/]+)/masters$");
    private static final String SERVICE_DEF_WRITE_PATH_PREFIX = "/api/v1/services/";
    // Phase 342 service photo: POST/DELETE /api/v1/services/{serviceDefId}/photo. Same R2 upload cost
    // class as /api/v1/media/*, so it shares mediaUploadBuckets (see isServicePhotoPath).
    private static final String SERVICE_PHOTO_SEGMENT = "/photo";
    // Salon-scoped invite POST carries the {salonId} variable, so it is matched by prefix +
    // suffix (same technique as BULK_SALON_SERVICES above): /api/v1/salons/{salonId}/invite.
    // This is the actual HTTP path SalonController.inviteMaster exposes to SALON_OWNER and
    // (Phase 21.1 multi-admin relaxation) SALON_ADMIN callers; it delegates to the same
    // InviteService.sendInvite as POST /api/v1/auth/invite (see INVITE_PATH below) and so
    // carries the identical residual timing/enumeration side-channel — it needs its own bucket
    // because it is a distinct HTTP path.
    private static final String SALON_INVITE_PATH_PREFIX = "/api/v1/salons/";
    private static final String SALON_INVITE_PATH_SUFFIX = "/invite";
    private static final String SUPPORT_CONTACT_PATH = "/api/v1/support/contact";
    private static final String OTP_SEND_PATH = "/api/v1/book/otp/send";
    private static final String OTP_VERIFY_PATH = "/api/v1/book/otp/verify";
    // B514 (AUTH-41, AUTH-D14) — the registration phone OTP shares the guest OTP per-IP buckets: same SMS cost class
    // (3 sends / 15 min per IP across both flows) and the same brute-force class (10 verifies / 15 min per IP).
    private static final String REGISTER_OTP_SEND_PATH = "/api/v1/auth/register/phone/otp/send";
    private static final String REGISTER_OTP_VERIFY_PATH = "/api/v1/auth/register/phone/otp/verify";
    // B516 (AUTH-44) — signed-in add / change phone: same SMS cost class and brute-force class as the two above, so the
    // same per-IP buckets (3 sends / 15 min, 10 verifies / 15 min per IP across all three flows).
    private static final String USER_PHONE_OTP_SEND_PATH = "/api/v1/users/me/phone/otp/send";
    private static final String USER_PHONE_OTP_VERIFY_PATH = "/api/v1/users/me/phone/otp/verify";
    // B516 (AUTH-50) — notifications email code: the email-verification resend / verify buckets (same mail class).
    private static final String USER_EMAIL_REQUEST_CODE_PATH = "/api/v1/users/me/email/request-code";
    private static final String USER_EMAIL_VERIFY_PATH = "/api/v1/users/me/email/verify";
    // Guest-booking POST carries the {slug} variable, so it is matched by prefix + suffix
    // (same technique as BULK_SALON_SERVICES / SLOTS): /api/v1/book/{slug}/booking. The suffix
    // /booking does not collide with the OTP paths (/send, /verify) nor with the public GET
    // availability read, so only the booking POST consumes this bucket.
    //
    // Phases 392/393: the SALON twins /api/v1/book/s/{slug}/masters/{masterId}/{availability,bookable-days,booking}
    // share the same prefix and suffixes, so they deliberately land in the SAME buckets at the SAME price
    // (incl. bookableDaysTokenCost) — no separate budget a caller could add on top of the master routes.
    // Pinned by GuestAvailabilityGetRateLimitTest / AuthRateLimitFilterTest salon-route cases.
    private static final String GUEST_BOOKING_PATH_PREFIX = "/api/v1/book/";
    private static final String GUEST_BOOKING_PATH_SUFFIX = "/booking";
    // Guest availability READ: GET /api/v1/book/{slug}/availability — the public booking page's slot
    // list, matched by the same prefix + a distinct suffix. It is deliberately NOT part of
    // guestBookingBuckets (that bucket's own comment says "only the booking POST consumes this bucket"),
    // because a legitimate guest issues MANY availability GETs per single booking POST — sharing one
    // 10/15min bucket would make browsing dates impossible. See GUEST_AVAILABILITY_CAPACITY.
    private static final String GUEST_AVAILABILITY_PATH_SUFFIX = "/availability";
    // Phase 387: GET /api/v1/book/{slug}/bookable-days — the public calendar day-gate. Shares the
    // availability bucket, exactly as the authenticated twin /masters/{id}/working-days shares slotsBuckets
    // with /slots: both answer from the same SlotCalculationService oracle, and one budget per guest page
    // keeps a rotating-window probe bounded by the same 60/min as rotating dates.
    private static final String GUEST_BOOKABLE_DAYS_PATH_SUFFIX = "/bookable-days";
    // Guest page-info READS (phase 377 audit): GET /api/v1/book/{slug}/info (master page) and
    // GET /api/v1/book/s/{slug}/info (salon page) — the same prefix + a distinct suffix. Their own
    // bucket (guestInfoBuckets), see GUEST_INFO_CAPACITY.
    private static final String GUEST_INFO_PATH_SUFFIX = "/info";
    // Phase 383/384: GET /book/{slug}/reviews and /book/s/{slug}/reviews share the page-info bucket — one
    // per-IP (worker-key aware) budget for everything an SSR page render of a booking page reads.
    private static final String GUEST_REVIEWS_PATH_SUFFIX = "/reviews";
    // Guest cancel-by-link POST carries the {token} variable as a single path segment, so it
    // is matched by prefix only: /api/v1/book/cancel/{token}. The prefix /api/v1/book/cancel/
    // does not collide with the guest-booking POST (which ends in /booking) nor with the OTP
    // exact paths (/book/otp/send, /book/otp/verify), and the GET cancel-info read is excluded
    // by the POST-method guard, so only the cancel POST consumes this bucket.
    private static final String CANCEL_POST_PATH_PREFIX = "/api/v1/book/cancel/";
    // Discovery search read paths (all GET, all permitAll): /api/v1/search/masters and
    // /api/v1/search/salons. Matched by prefix so any future /search/* read inherits the
    // same throttle. These endpoints now surface authed-only street addresses for
    // independent masters, so an unthrottled crawler could bulk-harvest home addresses;
    // this is the IP-layer defence against that scraping.
    private static final String SEARCH_PATH_PREFIX = "/api/v1/search/";
    // Phase 326 settlement autocomplete (GET, permitAll): GET /api/v1/settlements.
    // Matched EXACTLY, not by prefix: there is one route here and no /settlements/** subtree,
    // so a prefix match would silently adopt any future child route into this bucket's budget.
    private static final String SETTLEMENT_SEARCH_PATH = "/api/v1/settlements";
    // Phase 331 search-suggestions autocomplete (GET, permitAll): GET /api/v1/search/suggestions.
    // Matched EXACTLY and checked BEFORE the SEARCH_PATH_PREFIX branch below — this path also
    // starts with "/api/v1/search/", so if this check ran AFTER the prefix branch it would never
    // be reached (the prefix branch returns unconditionally) and suggestions would silently spend
    // the results-search (searchBuckets) budget instead of its own. See the SEARCH_PATH_PREFIX
    // branch's amended comment in doFilterInternal.
    private static final String SEARCH_SUGGESTIONS_PATH = "/api/v1/search/suggestions";
    // Remove-admin DELETE carries both {salonId} and {userId} path variables, with the literal
    // "/admins/" segment between them: /api/v1/salons/{salonId}/admins/{userId}. Neither variable
    // can itself contain a "/" (both are UUIDs), so prefix + contains(segment) uniquely identifies
    // this route — it does not collide with the sibling DELETE /api/v1/salons/{salonId}
    // (deactivateSalon), which has no "/admins/" segment at all.
    private static final String REMOVE_ADMIN_PATH_PREFIX = "/api/v1/salons/";
    private static final String REMOVE_ADMIN_PATH_SEGMENT = "/admins/";
    // Phase 21.3 staff-rotation PATCH endpoints share ONE bucket (rotateStaffBuckets below) — both
    // are the same class of low-frequency admin action. PATCH /api/v1/salons/{salonId}/admins/{userId}/salon
    // (SalonController#rotateAdmin) carries both {salonId} and {userId} variables with the literal
    // "/admins/" segment between them, same as REMOVE_ADMIN above, plus a literal "/salon" suffix —
    // matched by prefix + REMOVE_ADMIN_PATH_SEGMENT + suffix so it does not collide with the sibling
    // DELETE /api/v1/salons/{salonId}/admins/{userId} (no suffix) nor with PATCH /api/v1/salons/{salonId}
    // (updateSalon — a bare UUID path, which can never contain the literal substring "salon" since
    // UUIDs are hex-only). PATCH /api/v1/masters/{masterId}/salon (MasterController#rotateMasterSalon)
    // carries the {masterId} variable, matched by prefix + suffix only (no "/admins/" segment applies).
    private static final String ROTATE_ADMIN_SALON_PATH_PREFIX = "/api/v1/salons/";
    private static final String ROTATE_MASTER_SALON_PATH_PREFIX = "/api/v1/masters/";
    private static final String ROTATE_STAFF_SALON_PATH_SUFFIX = "/salon";
    private static final int RETRY_AFTER_SECONDS = 60;
    // review-decision bucket window is 60 minutes — Retry-After reflects the window.
    private static final int REVIEW_DECISION_RETRY_AFTER_SECONDS = 3600;
    // The four retired (B545, 410), permitAll admin review POSTs.
    // They touch no DB any more but stay throttled as anonymous routes, so they share ONE per-IP bucket
    // (reviewDecisionBuckets); capacity: RateLimitConfig#reviewDecisionCapacity.
    private static final java.util.Set<String> REVIEW_DECISION_PATHS = java.util.Set.of(
            "/api/v1/service-categories/requests/approve",
            "/api/v1/service-categories/requests/reject",
            "/api/v1/service-types/suggestions/approve",
            "/api/v1/service-types/suggestions/reject");
    // The two retired admin review GET links (B545, RetiredCatalogRequestLinksController: 410 portal page; token as
    // trailing path segment / exact path + ?token=, never read). Still anonymous, so still throttled, on a
    // SIBLING per-IP bucket (reviewPageBuckets) kept apart from the POST bucket. Window is 60 minutes.
    private static final int REVIEW_PAGE_RETRY_AFTER_SECONDS = 3600;
    private static final String CATEGORY_REVIEW_PAGE_PATH_PREFIX = "/api/v1/service-categories/requests/review/";
    private static final String SUGGESTION_REVIEW_PAGE_PATH = "/api/v1/service-types/suggestions/review";
    // Phase 414 D13 — the support e-mail's one-click moderation pages (ModerationActionLinkController): the GET confirm
    // page (token as trailing path segment) and the POST decision. Own per-IP buckets (moderationActionPageBuckets /
    // moderationActionDecisionBuckets, RateLimitConfig), never the category review buckets. The 429 is an HTML page:
    // these routes are opened in a browser from an e-mail, so a JSON body would be the only non-HTML page they serve.
    private static final String MODERATION_ACTION_PAGE_PATH_PREFIX = "/api/v1/moderation/actions/";
    private static final String MODERATION_ACTION_CONFIRM_PATH = "/api/v1/moderation/actions/confirm";
    private static final long MODERATION_ACTION_PAGE_DEFAULT_CAPACITY = 30;
    // Phase 407 D5 — guest Telegram link API (permitAll, cancel token in the BODY). Exact paths; the per-IP buckets are
    // injected from RateLimitConfig (telegramLinkIssueBuckets 5 / 10 min, telegramLinkReadBuckets 30 / 10 min shared by
    // status + unlink); the public (test) constructor builds them at RateLimitConfig's defaults. The per-cancel-token
    // bucket (3 / 10 min) lives in GuestTelegramLinkService, which is the first place the token is parsed.
    static final String TELEGRAM_LINK_TOKEN_PATH = "/api/v1/book/telegram/link-token";
    static final String TELEGRAM_LINK_STATUS_PATH = "/api/v1/book/telegram/status";
    static final String TELEGRAM_LINK_UNLINK_PATH = "/api/v1/book/telegram/unlink";
    private static final int TELEGRAM_LINK_RETRY_AFTER_SECONDS =
            (int) RateLimitConfig.TELEGRAM_LINK_WINDOW.toSeconds();
    private static final long MODERATION_ACTION_DECISION_DEFAULT_CAPACITY = 10;
    private static final Duration MODERATION_ACTION_WINDOW = Duration.ofMinutes(10);
    private static final int MODERATION_ACTION_RETRY_AFTER_SECONDS = 600;
    private static final byte[] TOO_MANY_REQUESTS_HTML = ("<!DOCTYPE html><html lang=\"uk\"><head><meta charset=\"UTF-8\"/>"
            + "<meta name=\"robots\" content=\"noindex,nofollow\"/><title>Забагато запитів</title></head>"
            + "<body style=\"font-family:Arial,sans-serif;background:#E6DDD0;margin:0;padding:48px 16px;\">"
            + "<div style=\"max-width:480px;margin:0 auto;background:#FDFAF7;border-radius:16px;padding:40px;"
            + "text-align:center;\"><h1 style=\"font-size:22px;\">Забагато запитів</h1>"
            + "<p>Зачекайте кілька хвилин і спробуйте ще раз.</p></div></body></html>")
            .getBytes(StandardCharsets.UTF_8);
    // category-request bucket window is 60 minutes — Retry-After reflects the window.
    private static final int CATEGORY_REQUEST_RETRY_AFTER_SECONDS = 3600;
    // suggest-service-type bucket window is 60 minutes — Retry-After reflects the window.
    private static final int SUGGEST_SERVICE_TYPE_RETRY_AFTER_SECONDS = 3600;
    // support-contact bucket window is 60 minutes — Retry-After reflects the window.
    private static final int SUPPORT_CONTACT_RETRY_AFTER_SECONDS = 3600;
    // verify-email bucket window is 15 minutes — Retry-After must reflect the actual window
    // so clients do not spin-retry every 60 s and waste their remaining IP quota.
    private static final int VERIFY_EMAIL_RETRY_AFTER_SECONDS = 900;
    // forgot-password / reset-password / change-password-otp bucket window is 60 minutes.
    private static final int FORGOT_PASSWORD_RETRY_AFTER_SECONDS = 3600;
    // verify-password-reset-otp bucket window is 15 minutes — mirrors VERIFY_EMAIL.
    private static final int VERIFY_PASSWORD_RESET_OTP_RETRY_AFTER_SECONDS = 900;
    // otp-send bucket window is 15 minutes — Retry-After reflects the actual window.
    private static final int OTP_SEND_RETRY_AFTER_SECONDS = 900;
    // otp-verify bucket window is 15 minutes — Retry-After reflects the actual window.
    private static final int OTP_VERIFY_RETRY_AFTER_SECONDS = 900;
    // guest-booking-POST bucket window is 15 minutes — Retry-After reflects the actual window.
    private static final int GUEST_BOOKING_RETRY_AFTER_SECONDS = 900;
    // cancel-POST bucket window is 15 minutes — Retry-After reflects the actual window.
    private static final int CANCEL_POST_RETRY_AFTER_SECONDS = 900;
    // Per-IP cap for POST /api/v1/book/otp/verify (10 / 15 min). Higher than /send (3)
    // since a legitimate guest may retype a code, but bounded so a single IP cannot pour
    // unlimited verify attempts at freshly-sent OTPs and defeat the per-OTP attempt cap by
    // re-sending. This bucket is built internally (not an injected @Qualifier bean) so the
    // existing 16-arg constructor — depended on by several slice/regression tests — is
    // unchanged.
    // Production default of app.auth-limits.otp-verify-ip-capacity (the Spring constructor binds AuthLimitsProperties).
    public static final long OTP_VERIFY_CAPACITY = 10;
    private static final Duration OTP_VERIFY_WINDOW = Duration.ofMinutes(15);
    // Per-IP cap for POST /api/v1/book/{slug}/booking AND its salon twin
    // /api/v1/book/s/{slug}/masters/{masterId}/booking (10 / 15 min, shared bucket). The endpoint is
    // permitAll() — the guest JWT is validated inside GuestBookingService, not the Spring
    // filter chain — so without this an attacker holding (or replaying) one valid guest token
    // could pour unlimited CONFIRMED bookings + billable confirmation SMS at a master. Built
    // internally (not an injected @Qualifier bean) so the public 16-arg constructor stays stable
    // for the slice/regression tests that construct this filter directly.
    //
    // Phase 393 audit: raised from 5 to 10. A salon visit is ONE POST PER MASTER, so 5 blocked a legitimate
    // visit split across >5 masters from one IP. 10 = one maximum-size visit (10 services, one master each). The
    // per-IP bucket is no longer the only replay bound: GuestTokenBookingCap caps every guest token at 10
    // committed bookings regardless of source IP, so IP rotation no longer multiplies one token's reach.
    // Production default of app.auth-limits.guest-booking-ip-capacity.
    public static final long GUEST_BOOKING_CAPACITY = 10;
    private static final Duration GUEST_BOOKING_WINDOW = Duration.ofMinutes(15);
    // Per-IP cap for POST /api/v1/book/cancel/{token} (10 / 15 min). The endpoint is
    // permitAll() — the guest holds only the one-time cancel token, validated inside the
    // booking service, not the Spring filter chain — so without this a single source IP can
    // pour cancel attempts: each accepted POST runs a findByCancelTokenHashWithGraph JOIN-FETCH +
    // conditional UPDATE, and a successful cancel dispatches a billable SMS. The token is
    // 122-bit (not brute-forceable), so the cap is generous enough for a legitimate guest
    // retrying their own cancel. Built internally (not an injected @Qualifier bean) so the
    // public 16-arg constructor stays stable for the slice/regression tests that construct
    // this filter directly.
    private static final long CANCEL_POST_CAPACITY = 10;
    private static final Duration CANCEL_POST_WINDOW = Duration.ofMinutes(15);
    // Per-IP cap for GET /api/v1/book/cancel/{token} (10 / 60 s) — the cancel PAGE's info read
    // (review-trust phase 1). Until this cap the read fell through the unconditional non-POST bypass
    // with no throttle at all, so one IP could replay token lookups at line rate (each a SHA-256 +
    // index probe + graph load). The page makes one read per open, so 10 / min never touches a guest
    // reloading their own link. Separate from cancelPostBuckets so reads never spend the POST budget.
    // Internal (not an injected @Qualifier bean) for the same constructor-stability reason as above.
    private static final long CANCEL_INFO_CAPACITY = 10;
    private static final Duration CANCEL_INFO_WINDOW = Duration.ofSeconds(60);
    // Per-IP cap for GET /api/v1/book/{slug}/availability (60 / 60 s) — the LOW-fix flood guard for the
    // last unthrottled permitAll() surface under /book. Deliberately the SAME budget as slotsBuckets
    // (the authenticated twin, GET /masters/{id}/slots + /working-days, default 60/60s): the two answer
    // the very same question from the same SlotCalculationService oracle, so the guest page must not be
    // throttled harder than the in-app calendar that costs the server exactly as much.
    //
    // Why it needed one at all: the endpoint drives resolveEffectiveDay + the booking-overlap query + the
    // full slot walk per distinct `date`, at zero auth cost, and the create gate now calls that same
    // oracle. An attacker rotating `date` could sustain that work unbounded. The cap bounds the RATE (the
    // configured horizon (730 days by default) in SlotCalculationService already bounds how many distinct dates exist to rotate,
    // and the available-slots Caffeine cache absorbs repeats of one date).
    //
    // 730-day re-check (guest window 60 -> 730): 60/min is still right, and the numbers say why. A cache
    // MISS costs one resolveEffectiveDay + one single-day booking query + one slot walk (O(1) in the horizon
    // — the date is a point lookup, not a range fold), so widening the window multiplies the number of
    // distinct cacheable keys, never the cost per request. At 60/min one IP generates <= 60 misses/min, the
    // same ceiling as before; sweeping all 731 dates of one master now takes >= 12.2 min of sustained 60/min
    // instead of 1 min, so the wider window makes a full sweep SLOWER per IP, not cheaper. The
    // available-slots cache (2500 entries, 60 s TTL, see CacheConfig) holds 40 distinct lookups/s, and one
    // scanning IP occupies <= 60 of its slots per TTL window.
    //
    // Why 60/min does not throttle legitimate browsing: a real client hits this once per DATE TAP on the
    // public booking page — a human picking a day makes single-digit requests per minute, and even an
    // impatient user tapping through a whole visible week is ~7. 60/min leaves an order of magnitude of
    // headroom, which matters because this bucket is IP-keyed and Ukrainian mobile users share
    // carrier-grade NAT (the availability regression documented at length on SEARCH_CAPACITY). A shared
    // booking link opened by several people behind one CGNAT egress still fits comfortably.
    //
    // Built internally (not an injected @Qualifier bean) so the public 19-arg constructor — depended on
    // by several slice/regression tests — stays unchanged, mirroring guestBookingBuckets/cancelPostBuckets.
    private static final long GUEST_AVAILABILITY_CAPACITY = 60;
    private static final Duration GUEST_AVAILABILITY_WINDOW = Duration.ofMinutes(1);
    // Per-IP cap for the two public booking-page info reads, GET /api/v1/book/{slug}/info and
    // GET /api/v1/book/s/{slug}/info (60 / 60 s) — phase 377 audit (MEDIUM): both are permitAll() and were
    // unthrottled, so a caller sweeping distinct slugs forced a cache miss (salon page: two statements
    // incl. the bookable-master batch) per request. Same size as catalogueBrowseCapacity, but a DEDICATED
    // bucket: sharing catalogueBrowseBuckets would let guest page loads drain the anonymous catalogue /
    // public-profile budget (and vice versa) — a behaviour change for those existing routes; sharing
    // guestAvailabilityBuckets would do the same to the date-browsing budget. A page open costs one token,
    // so 60/min is far above human use even behind carrier-grade NAT. Built internally like
    // guestAvailabilityBuckets so the public constructor stays unchanged.
    // Phase 401 D1 — the guest review page's public routes (/api/v1/public/review-invites/{token}...). No OTP: the
    // 128-bit token in the path is the credential, so these per-IP buckets (plus Turnstile on the POSTs) are the
    // flood guard. GET (the page read, SSR via the website Worker — keyed like the /book info reads, see
    // resolveGuestInfoBucketKey): 30 / 10 min. POST (submit + opt-out share ONE bucket — a guest needs at most a
    // couple, and each runs a locked lookup plus up to 10 review inserts): 5 / 10 min. Built internally like the
    // other guest buckets so the public constructor stays unchanged.
    private static final String REVIEW_INVITE_PATH_PREFIX = "/api/v1/public/review-invites/";
    private static final long REVIEW_INVITE_GET_CAPACITY = 30;
    private static final long REVIEW_INVITE_POST_CAPACITY = 5;
    private static final Duration REVIEW_INVITE_WINDOW = Duration.ofMinutes(10);
    private static final int REVIEW_INVITE_RETRY_AFTER_SECONDS = 600;
    private static final long GUEST_INFO_CAPACITY = 60;
    private static final Duration GUEST_INFO_WINDOW = Duration.ofMinutes(1);
    // Website SSR Worker identification on the info reads (see BookingInfoWorkerProperties). The Worker
    // calls from one egress IP; with a matching secret its forwarded visitor IP keys the bucket instead.
    private static final String WORKER_KEY_HEADER = "X-Beautica-Worker-Key";
    private static final String CF_CONNECTING_IP_HEADER = "CF-Connecting-IP";
    // Phase 401 (website audit 2026-10-28): Cloudflare drops CF-Connecting-IP on a Workers subrequest, so the Worker
    // forwards the visitor IP in this header. Trusted ONLY with a matching worker key (like CF-Connecting-IP) and
    // preferred over CF-Connecting-IP when both hold a valid IP literal.
    private static final String CLIENT_IP_HEADER = "X-Beautica-Client-IP";
    // IP-literal parsing and the IPv6 /64 keying moved to ClientIpResolver (phone-first hardening B10) so the
    // login lockout keys an address exactly as the login bucket does.
    // Per-IP cap for GET /api/v1/search/** (240 / 60 s). These permitAll() discovery reads
    // expose authed-only street addresses for independent masters, so the throttle bounds the
    // RATE at which a single source can page through every district/city and the DB work each
    // request costs.
    //
    // RAISED from 40 (perf/security audit 2026-07-29) — 40/min was an availability regression
    // for legitimate users, not a meaningful anti-enumeration control:
    //
    //  * The bucket bounds rate, never total. `size` is capped at 100 and there are low
    //    thousands of active providers, so a crawler drains the whole catalogue in a couple of
    //    dozen requests either way — 40/min made that take ~35 s instead of ~6 s. What the cap
    //    actually buys is a ceiling on sustained DB amplification per source, and 4 req/s is a
    //    firm one for a query whose heaviest measured shape is tens of milliseconds.
    //  * 40/min was below real usage. The client search box is incremental: it issues a request
    //    per settled keystroke, and the discovery screen queries masters AND salons, so ~2
    //    requests per settled keystroke. One user typing two queries («ламінування вій» ≈ 13
    //    settle points) consumes the entire minute's budget on their own.
    //  * The key makes that worse in exactly the market this serves. The client address
    //    (ClientIpResolver) is the only spoof-resistant key, but
    //    Ukrainian mobile users sit behind carrier-grade NAT, so thousands of unrelated
    //    subscribers resolve to ONE bucket and the whole pool 429s permanently.
    //
    // NOT switched to principal keying. Doing so would mean parsing the JWT here, in a filter
    // that runs BEFORE JwtAuthenticationFilter and deliberately knows nothing about the auth
    // subsystem (see the comment on deviceTokenBuckets) — and it would not fix the case that
    // motivates the change, since /search/** is permitAll and the CGNAT-shared callers being
    // locked out are precisely the anonymous ones with no principal to key on. IP-keyed for
    // consistency with every other bucket in this filter. Built internally (not an injected
    // @Qualifier bean) so the public 16-arg constructor — depended on by several
    // slice/regression tests — stays unchanged.
    private static final long SEARCH_CAPACITY = 240;
    private static final Duration SEARCH_WINDOW = Duration.ofMinutes(1);
    // Token cost per search request — see searchTokenCost() for why a deep page costs 2.
    // The capacity above is deliberately UNCHANGED: this corrects the accounting, not the cap.
    private static final long SEARCH_TOKENS_FIRST_PAGE = 1;
    private static final long SEARCH_TOKENS_DEEP_PAGE = 2;
    private static final String SEARCH_PAGE_PARAM = "page";
    // Token cost of GET /api/v1/book/{slug}/bookable-days (phase 387 audit) — see bookableDaysTokenCost().
    // Base 1, +1 per FULL 14-day block of the inclusive [from, to] span, +1 per extra
    // serviceId. The span is clamped to BOOKABLE_DAYS_MAX_CHARGED_SPAN (the core's own 63-date cap) and the
    // service count to BOOKABLE_DAYS_MAX_CHARGED_SERVICES (MAX_SERVICES_PER_VISIT), so the dearest request
    // costs 1 + 63/14 + 9 = 14 tokens — always < GUEST_AVAILABILITY_CAPACITY, never an unpayable 429.
    private static final long BOOKABLE_DAYS_TOKENS_BASE = 1;
    private static final long BOOKABLE_DAYS_SPAN_BLOCK_DAYS = 14;
    private static final long BOOKABLE_DAYS_MAX_CHARGED_SPAN = 63;
    private static final int BOOKABLE_DAYS_MAX_CHARGED_SERVICES = 10;
    private static final String BOOKABLE_DAYS_FROM_PARAM = "from";
    private static final String BOOKABLE_DAYS_TO_PARAM = "to";
    private static final String BOOKABLE_DAYS_SERVICE_PARAM = "serviceId";
    // Per-IP cap for GET /api/v1/settlements (240 / 60 s) — the Phase 326 settlement
    // autocomplete. permitAll, because the «Населений пункт» field is reached during
    // registration before a token exists (phase-326 D7).
    //
    // WHY IT NEEDS A BUCKET AT ALL, when the sibling locality cascade has none. The cascade's
    // documented exemption (SecurityConfig, Phase 10.7) rests on a fully static dataset served
    // behind a long-lived @Cacheable with no write path: after one cold miss per JVM its
    // uncached surface is bounded by deploy frequency, not request volume. That argument ends
    // exactly where a caller-supplied parameter begins. Only the pre-typing major list is
    // cached here; every typed keystroke runs a real GIN bitmap scan over 25 698 rows, and the
    // key space is every prefix a user can type, so caching the results is not an option
    // either (it would be an anonymous-fillable Caffeine cache). The per-IP ceiling is the
    // control that fits that shape. The cascade's note anticipated this: "revisit only if Part
    // B adds a dynamic/parameterised locality query."
    //
    // WHY NOT FOLD INTO searchBuckets. Same starvation argument salonBoardReadCapacity records,
    // one level over: /search/** is a DISCOVERY search the user runs while browsing, and this
    // is an ADDRESS field the user fills while registering or editing a profile. Sharing one
    // 240-token budget would let a long browsing session 429 an unrelated registration from
    // the same carrier-grade-NAT egress — and CGNAT is the norm on Ukrainian mobile networks,
    // so "same IP" says nothing about "same person". searchBuckets' own comment forbids a
    // second bucket for /search/**; this is not one, it is a different route.
    //
    // SIZING: 240/min, deliberately identical to SEARCH_CAPACITY, because the traffic SHAPE is
    // identical — an incremental field that fires a request per settled keystroke. The reasoning
    // recorded there transfers verbatim: 40/min was measured to be below real usage for a box
    // that emits ~1 request per settle point, and a shared CGNAT egress multiplies that across
    // unrelated subscribers. There is no token-cost function here — every request costs 1 —
    // because this endpoint has no COUNT companion and no deep-paging surcharge.
    //
    // WHAT "CHEAPER PER REQUEST" IS WORTH, MEASURED ADVERSARIALLY. The original note asserted this
    // endpoint was cheaper per request than discovery search and derived 240 from that, on FRIENDLY
    // inputs only. The arithmetic under that heading has now been restated twice and been wrong
    // twice — both times for the same two reasons, which is why this block records the INVARIANT
    // and not only the numbers:
    //
    //  * THE BENIGN WORST CASE WAS THE WRONG TERM. «нов» was chosen for having the most PREFIX
    //    hits (1 065). The cost does not live in the prefix tier. It lives in the SIMILARITY
    //    tier's candidate count, where every candidate pays a similarity() recheck: «вка» alone
    //    yields 6 672 candidates, and the measured benign worst is «іванівка» — 5 102 rechecks,
    //    10.9 ms — roughly 3x the term that was being quoted as the ceiling.
    //  * THE ADVERSARIAL WORST WAS MEASURED AGAINST WHATEVER ATTACK WAS KNOWN THAT WEEK. Each
    //    revision re-measured the input the previous fix had just closed: 119 ms for a zero-trigram
    //    term, then 52 ms for «ка »x17 once a whole-term trigram guard landed, then 22 ms for
    //    «•к»x25 once a per-token floor landed. Three proxies, three bypasses, three sizing notes
    //    that were stale the day after they were written.
    //
    // CURRENT SIZING:
    //
    //   benign worst       «іванівка»   5 102 similarity rechecks        10.9 ms
    //   adversarial worst  best input still admitted by the run guard    10.1 ms
    //   240 x ~10 ms                                                   ~ 2.4 s of DB time /IP-minute
    //
    // The two worst cases are now within 10 % OF EACH OTHER, and that is the durable part of this
    // note rather than a coincidence to re-measure next time. Admission is decided by ONE property:
    // the term must carry an uninterrupted alphanumeric RUN of at least MIN_QUERY_LENGTH characters
    // (NormalizedSearchQuery#hasIndexServableRun). pg_trgm's key set — hence the candidate count,
    // hence the recheck cost — is a function of the DISTINCT trigrams in the term, and repeating a
    // fragment contributes no distinct key. Padding therefore cannot buy an attacker a statement
    // more expensive than some real Ukrainian word of the same run length already costs: the
    // adversarial ceiling is pinned to the benign one BY CONSTRUCTION. ~2.4 s per IP-minute is
    // stable for as long as that predicate is what admits a term.
    //
    // 240 is KEPT at that cost. 2.4 s of statement time is bounded to ~4 % of one connection
    // because the greedy refill spreads it across the 60 s window it was sized for, and the
    // first-contact burst is separately bounded to a quarter of the budget — see
    // settlementSearchBandwidth for both. The @Size(50) ceiling still does independent work: it
    // bounds normalisation and the bound-parameter size, and once bounded the run guard is what
    // bounds the STATEMENT.
    //
    // IF YOU ARE ABOUT TO RE-DERIVE THIS NUMBER: do not re-measure "the worst attack I can think of
    // today", and do not pick the benign term with the most prefix hits. Measure the highest-
    // candidate SIMILARITY term, and then check whether the run-length invariant above still holds —
    // if it does, the adversarial figure follows from the benign one and needs no fresh attack. Both
    // earlier revisions failed by measuring correctly on the wrong input.
    private static final long SETTLEMENT_SEARCH_CAPACITY = 240;
    private static final Duration SETTLEMENT_SEARCH_WINDOW = Duration.ofMinutes(1);
    // FIRST-CONTACT BUDGET — a quarter of the capacity. Bucket4j initialises a bandwidth FULL
    // unless told otherwise, so without this a never-seen IP holds all 240 tokens the instant it
    // arrives and can spend ~2.4 s of database work in one breath at pool-limited concurrency. The
    // greedy refill alone does not fix that; it only governs what happens after the first budget is
    // spent, so it bought roughly 2x, not the ~35x the older note implied.
    //
    // WHY A QUARTER rather than a smaller slice. The drip is SETTLEMENT_SEARCH_CAPACITY per window
    // = 4 tokens/s, which already exceeds the ~1 request/settled-keystroke a human generates, so the
    // initial grant is pure burst headroom, not throughput. 60 tokens covers several settlement
    // names typed end to end plus a mistyped retry before the drip has to carry the session — while
    // capping the cold-start burst at ~0.6 s of database time, a quarter of what it was.
    private static final long SETTLEMENT_SEARCH_INITIAL_TOKENS = SETTLEMENT_SEARCH_CAPACITY / 4;
    // Per-IP cap for GET /api/v1/search/suggestions (Phase 331) — its OWN bucket, a clone of
    // settlementSearchBuckets' shape (same capacity, same greedy refill, same quarter first-
    // contact grant), because the traffic SHAPE is identical: an incremental autocomplete box
    // that fires roughly one request per settled keystroke. Not folded into searchBuckets
    // (SEARCH_CAPACITY) — that bucket's own comment ("This is the ONLY search bucket") is about
    // /search/masters and /search/salons sharing ONE result-page budget; typing traffic on the
    // suggestions box must not starve a concurrent results-page read from the same IP, the exact
    // reasoning settlementSearchBuckets already records for why it is not folded into
    // searchBuckets either. 240/60s per IP.
    private static final long SEARCH_SUGGESTIONS_CAPACITY = 240;
    private static final Duration SEARCH_SUGGESTIONS_WINDOW = Duration.ofMinutes(1);
    private static final long SEARCH_SUGGESTIONS_INITIAL_TOKENS = SEARCH_SUGGESTIONS_CAPACITY / 4;
    // Per-IP cap for POST /api/v1/auth/invite (15 / 60 s) — the FIRST bound on a previously
    // unthrottled surface. This is both the residual enumeration/timing surface left after the
    // InviteService 409->idempotent fix (the already-registered and active-invite branches do
    // measurably less work — no token gen, hash, persist or outbox encrypt — so an unthrottled
    // authenticated SALON_OWNER could gather enough timing samples to infer registration
    // status) AND an invite-email surface (the happy path enqueues an outbox e-mail). 15/min
    // is generous for a human onboarding their team one invite at a time while bounding both
    // automated probing and e-mail abuse; any abuse is still attributable to the authenticated
    // SALON_OWNER principal. IP-keyed for consistency with every other bucket here (JWT is
    // parsed in JwtAuthenticationFilter, which runs AFTER this filter). The capacity/window now
    // live in RateLimitConfig#inviteBuckets() (app.rate-limit.invite-capacity, default 15 / 60 s)
    // so local seeding can raise it; the 429 path reuses RETRY_AFTER_SECONDS (60-second window).
    // Capacity/window for GET /api/v1/auth/invite/validate and POST /api/v1/auth/invite/accept
    // are @Value-configurable in RateLimitConfig (inviteValidateBuckets() / inviteAcceptBuckets(),
    // defaults 30/60s and 20/15min) — UNLIKE salonInviteBuckets below, which is built internally. Reason for the split: InviteControllerIT alone drives dozens of real HTTP
    // calls against these two exact endpoints from 127.0.0.1 across its test methods (unlike the
    // send-invite path, which existing integration coverage reaches only a handful of times), so a
    // fixed low cap would make the test suite itself trip the throttle. Making the cap
    // @Value-configurable lets application-test.yml raise it the same way it already does for
    // register/login/service-write/etc., without weakening the production default. See
    // RateLimitConfig#inviteValidateCapacity / #inviteAcceptCapacity for the full sizing rationale
    // (both are pure load/replay bounds — the 256-bit hashed token makes guessing infeasible
    // regardless, and acceptInvite sends no email/SMS).
    //
    // Retry-After for the accept bucket must reflect its OWN 15-minute window (mirrors
    // CANCEL_POST_RETRY_AFTER_SECONDS / GUEST_BOOKING_RETRY_AFTER_SECONDS below) — otherwise a
    // client honouring Retry-After would spin-retry every 60 s against a budget that will not
    // have refilled. The validate bucket reuses RETRY_AFTER_SECONDS (its window is 60 s).
    private static final int INVITE_ACCEPT_RETRY_AFTER_SECONDS = 900;
    // Per-IP cap for POST /api/v1/salons/{salonId}/invite (15 / 60 s) — mirrors the
    // app.rate-limit.invite-capacity default for POST /auth/invite (kept as its own dedicated
    // constants, not shared, so the two endpoints can be tuned independently). Phase 21.1 (multi-admin relaxation) widened the
    // population that can reach InviteService.sendInvite through this path from SALON_OWNER-only
    // to SALON_OWNER + SALON_ADMIN, so the residual already-registered/active-invite timing
    // side-channel documented on InviteService.sendInvite is now reachable by more principals.
    // This bucket is the compensating control for that path, exactly as inviteBuckets is for
    // POST /api/v1/auth/invite.
    private static final long SALON_INVITE_CAPACITY = 15;
    private static final Duration SALON_INVITE_WINDOW = Duration.ofMinutes(1);
    // Per-IP cap for POST /api/v1/auth/logout (30 / 60 s) — SEC-fix regression net: logout
    // was previously not covered by this filter at all, an unbounded surface on an otherwise
    // fully-throttled /auth/* namespace. Logout carries no email/SMS cost and is the
    // lowest-risk auth mutation in this filter (it can only ever narrow what the calling
    // token can do — revoke its own session), so the cap is deliberately generous: at or
    // above the refreshBuckets ceiling (20/min default) rather than the tighter email-bomb
    // buckets, while still bounding a pathological client-side retry loop hammering the
    // denylist-write + refresh-token-delete path. Built internally (not an injected
    // @Qualifier bean) so the public 16-arg constructor — depended on by several
    // slice/regression tests — stays unchanged.
    private static final long LOGOUT_CAPACITY = 30;
    private static final Duration LOGOUT_WINDOW = Duration.ofMinutes(1);
    // Per-IP cap for DELETE /api/v1/salons/{salonId}/admins/{userId} (10 / 60 s) — Phase 21.2
    // SEC-fix regression net. This is the actual HTTP path SalonController.removeAdmin exposes to
    // SALON_OWNER and SALON_ADMIN callers (canManageSalon + adminBelongsToSalon compose correctly
    // in the @PreAuthorize SpEL, so cross-salon IDOR is not the concern here); without this bucket
    // it fell through to the unmatched-DELETE branch with zero throttling, letting an authorized
    // actor script rapid-fire admin removals or probe many {userId} values within their own salon.
    // Mirrors the salonInviteBuckets pattern (Phase 21.1): built internally (not an injected
    // @Qualifier bean) so the public 16-arg constructor — depended on by several slice/regression
    // tests — stays unchanged.
    private static final long REMOVE_ADMIN_CAPACITY = 10;
    private static final Duration REMOVE_ADMIN_WINDOW = Duration.ofMinutes(1);
    // Per-IP cap for the two Phase 21.3 staff-rotation PATCH endpoints, SHARED as one bucket
    // (30 / 60 s) — mirrors logoutBuckets' reasoning (30/min, "generous cap, at or above the
    // refreshBuckets ceiling") rather than the tighter removeAdminBuckets/salonInviteBuckets
    // ceilings (10-15/min). The security audit that requested this bucket assessed it as
    // LOW/optional defense-in-depth, not a strict abuse-prevention requirement — staff rotation
    // has no email/SMS cost and is bounded by the same-owner authorization check regardless of
    // request volume, so 10/min was too tight: a SALON_OWNER doing a busy day of reshuffling
    // staff across several owned salons can easily exceed 10 combined admin+master rotations
    // within 60 s, and clients that honour Retry-After (Apache HttpClient5's default retry
    // strategy, common in Retrofit/OkHttp mobile stacks) will block for the full 60 s window
    // rather than failing fast. 30/min comfortably absorbs a realistic bulk-reshuffle session
    // while still bounding a scripted rapid-fire probe of destination-salon ids.
    private static final long ROTATE_STAFF_CAPACITY = 30;
    private static final Duration ROTATE_STAFF_WINDOW = Duration.ofMinutes(1);

    private final LoadingCache<String, Bucket> registerBuckets;
    private final LoadingCache<String, Bucket> loginBuckets;
    private final LoadingCache<String, Bucket> refreshBuckets;
    private final LoadingCache<String, Bucket> verifyEmailBuckets;
    private final LoadingCache<String, Bucket> slotsBuckets;
    // IP-keyed (not user-keyed): JWT parsing is the responsibility of JwtAuthenticationFilter
    // which runs *after* this filter; resolving the principal here would duplicate that work
    // and couple the rate limiter to the auth subsystem.
    private final LoadingCache<String, Bucket> deviceTokenBuckets;
    // Same IP-keyed rationale applies to media uploads — JwtAuthenticationFilter
    // runs after this one, so the rate limiter sees only the network identity.
    private final LoadingCache<String, Bucket> mediaUploadBuckets;
    // Phase 618 (MED-52): per-IP backstop for portfolio add/delete (the per-USER bucket lives in
    // BookingRateLimitFilter, after JWT). These routes are NOT charged to mediaUploadBuckets.
    private final LoadingCache<String, Bucket> portfolioUploadIpBuckets;
    // Per-IP bucket for PATCH /api/v1/independent-masters/me/profile — prevents
    // unbounded DB writes and cache churn from a token-holding client (10/min).
    private final LoadingCache<String, Bucket> profileUpdateBuckets;
    private final LoadingCache<String, Bucket> resendVerificationBuckets;
    // Separate per-IP buckets for forgot-password and reset-password (each 60-minute
    // window). Decoupled (SEC fix): a NAT-shared client spamming forgot-password must
    // not deplete the reset-confirm budget. forgot-password is the email-bomb surface
    // (low cap); reset-password sends no email (higher cap, tolerant of typo retries).
    private final LoadingCache<String, Bucket> forgotPasswordBuckets;
    private final LoadingCache<String, Bucket> resetPasswordBuckets;
    // Per-IP bucket for POST /api/v1/auth/verify-password-reset-otp — mirrors
    // verifyEmailBuckets (10/15min), the IP-layer brute-force guard on the 6-digit OTP.
    private final LoadingCache<String, Bucket> verifyPasswordResetOtpBuckets;
    // Per-IP bucket for POST /api/v1/users/me/change-password/request-otp — mirrors
    // forgotPasswordBuckets (3/hr), the email-bomb guard for the authenticated
    // change-password-from-settings entry point. Kept separate from forgotPasswordBuckets
    // so a NAT-shared client cannot deplete one flow's budget and lock out the other.
    private final LoadingCache<String, Bucket> changePasswordOtpBuckets;
    // Per-IP bucket for POST /api/v1/service-categories/requests — every successful
    // request emails the admin, so this is an inbox-flood surface (5/hr).
    private final LoadingCache<String, Bucket> categoryRequestBuckets;
    // Per-IP bucket for POST /api/v1/service-types/suggest — every successful
    // suggestion emails the admin, so this is an inbox-flood surface (5/hr).
    private final LoadingCache<String, Bucket> suggestServiceTypeBuckets;
    // Per-IP bucket for the two bulk-service-create endpoints. Every call runs full
    // 100-item validation + persistence (the path is additive — no cheap precondition
    // rejects a repeat caller), so an authenticated token-holder is a DoS amplifier
    // without this guard (10/min).
    private final LoadingCache<String, Bucket> bulkServiceSetupBuckets;
    // Per-IP bucket for the SINGLE-item service write routes (create / update / delete). The
    // service photo routes are R2 uploads and draw on mediaUploadBuckets instead.
    // Every one of them was previously unthrottled, which made single-create a strictly BETTER
    // service_definitions row-growth lever than the bulk endpoint bulkServiceSetupBuckets caps —
    // and one that skips the per-master advisory lock too. 60/min; see
    // RateLimitConfig#serviceWriteCapacity for the sizing arithmetic and for why this is a
    // separate bucket rather than a share of bulkServiceSetupBuckets.
    private final LoadingCache<String, Bucket> serviceWriteBuckets;
    // Per-IP bucket for POST /api/v1/support/contact — every successful request emails
    // the support inbox, so this is an email-bomb / outbound-quota surface (5/hr).
    private final LoadingCache<String, Bucket> supportContactBuckets;
    // Per-IP bucket for POST /api/v1/book/otp/send — every successful request sends a
    // billable SMS, so this is an SMS-bomb / outbound-quota surface (3 / 15 min). This is
    // the IP-layer defence complementing the per-phone rate limit in PhoneOtpService.
    private final LoadingCache<String, Bucket> otpSendBuckets;
    // Per-IP bucket for POST /api/v1/book/otp/verify — the IP-layer half of the CRITICAL
    // brute-force fix (the per-OTP attempt counter in PhoneOtpService is the other half).
    // Built internally rather than injected so the public 16-arg constructor stays stable
    // for the slice/regression tests that construct this filter directly.
    private final LoadingCache<String, Bucket> otpVerifyBuckets;
    // Per-IP bucket for POST /api/v1/book/{slug}/booking — the HIGH-fix flood guard for the
    // permitAll() guest-booking endpoint (each accepted POST persists a CONFIRMED booking and
    // sends a billable SMS). Built internally rather than injected so the public 16-arg
    // constructor stays stable for the slice/regression tests that construct this filter directly.
    private final LoadingCache<String, Bucket> guestBookingBuckets;
    // Per-IP bucket for POST /api/v1/book/cancel/{token} — the LOW-fix flood guard for the
    // permitAll() guest cancel-by-link endpoint (each accepted POST runs a JOIN-FETCH graph
    // load + conditional UPDATE and a successful cancel sends a billable SMS). Built internally
    // rather than injected so the public 16-arg constructor stays stable for the slice/regression
    // tests that construct this filter directly.
    private final LoadingCache<String, Bucket> cancelPostBuckets;
    // Per-IP bucket for GET/HEAD /api/v1/book/cancel/{token} — see CANCEL_INFO_CAPACITY.
    private final LoadingCache<String, Bucket> cancelInfoBuckets;
    // Per-IP bucket for GET /api/v1/book/{slug}/availability — the LOW-fix flood guard for the public
    // booking page's slot read, the one permitAll() surface under /book that had no bucket at all. Built
    // internally rather than injected so the public 19-arg constructor stays stable for the
    // slice/regression tests that construct this filter directly.
    private final LoadingCache<String, Bucket> guestAvailabilityBuckets;
    // Per-IP bucket for GET /api/v1/book/{slug}/info + GET /api/v1/book/s/{slug}/info (phase 377 audit),
    // see GUEST_INFO_CAPACITY. Built internally, like guestAvailabilityBuckets.
    private final LoadingCache<String, Bucket> guestInfoBuckets;
    // Phase 401 D1 — per-IP buckets for the guest review page, see REVIEW_INVITE_GET_CAPACITY.
    private final LoadingCache<String, Bucket> reviewInviteGetBuckets;
    private final LoadingCache<String, Bucket> reviewInvitePostBuckets;
    // Per-IP bucket for GET /api/v1/search/** — the SEC-fix scraping guard for the permitAll()
    // discovery reads (which now surface authed-only independent-master street addresses).
    // Built internally rather than injected so the public 16-arg constructor stays stable for
    // the slice/regression tests that construct this filter directly.
    private final LoadingCache<String, Bucket> searchBuckets;
    // Per-IP bucket for GET /api/v1/settlements — the Phase 326 settlement autocomplete's
    // flood/enumeration guard. Built internally rather than injected so the public constructor
    // stays stable for the slice/regression tests that construct this filter directly.
    private final LoadingCache<String, Bucket> settlementSearchBuckets;
    // Per-IP bucket for GET /api/v1/search/suggestions — the Phase 331 search-suggestions
    // autocomplete's own budget, carved out of searchBuckets so typing in the suggestions box
    // cannot starve a concurrent /search/masters or /search/salons read from the same IP. Built
    // internally rather than injected so the public constructor stays stable for the
    // slice/regression tests that construct this filter directly.
    private final LoadingCache<String, Bucket> searchSuggestionBuckets;
    // Per-IP bucket for POST /api/v1/auth/invite — the compensating control for the residual
    // timing oracle in InviteService.sendInvite (the already-registered / active-invite
    // branches return fast). An injected @Qualifier bean (RateLimitConfig#inviteBuckets) so the
    // capacity is configurable via app.rate-limit.invite-capacity (default 15 / 60 s).
    private final LoadingCache<String, Bucket> inviteBuckets;
    // Per-IP bucket for GET /api/v1/auth/invite/validate — the LOW-fix flood guard for the
    // permitAll() invite-preview read that previously fell through the unconditional non-POST
    // early return with no throttle at all. UNLIKE most buckets below, this one IS an injected
    // @Qualifier bean (RateLimitConfig#inviteValidateBuckets) rather than built internally — see
    // the comment on INVITE_ACCEPT_RETRY_AFTER_SECONDS above for why.
    private final LoadingCache<String, Bucket> inviteValidateBuckets;
    // Per-IP bucket for POST /api/v1/auth/invite/accept — the LOW-fix flood guard for the
    // permitAll() invite-acceptance write that previously fell through to the unmatched-POST
    // else branch with no throttle at all. UNLIKE most buckets below, this one IS an injected
    // @Qualifier bean (RateLimitConfig#inviteAcceptBuckets) — same reason as inviteValidateBuckets
    // above.
    private final LoadingCache<String, Bucket> inviteAcceptBuckets;
    // Per-IP bucket for the two public catalogue-browse reads — GET /api/v1/salons/{salonId}/services
    // and GET /api/v1/masters/{masterId}/services (Phase 314 audit finding, MEDIUM). Both are
    // permitAll() and were previously unthrottled anywhere in this filter: ServiceCatalogService's
    // @Cacheable only absorbs repeat hits on the SAME id, so a caller sweeping distinct ids forced
    // an unbounded stream of cache misses plus a full per-master N+1 read on every request. Like
    // inviteValidateBuckets/inviteAcceptBuckets above, this is an injected @Qualifier bean
    // (RateLimitConfig#catalogueBrowseBuckets) rather than built internally, so integration tests
    // hitting these paths many times from 127.0.0.1 can raise the cap via
    // app.rate-limit.catalogue-browse-capacity — see that field's javadoc for the full sizing
    // rationale (60/min, mirroring slotsBuckets).
    private final LoadingCache<String, Bucket> catalogueBrowseBuckets;
    // Per-IP bucket for POST /api/v1/salons/{salonId}/invite — the SEC-fix compensating control
    // closing the gap left when this path (the actual HTTP surface for SalonController.inviteMaster,
    // reachable by SALON_OWNER and, since Phase 21.1, SALON_ADMIN) fell through to the unmatched
    // else branch with no throttle at all, even though it delegates to the same
    // InviteService.sendInvite timing-oracle surface as inviteBuckets above. Built internally
    // rather than injected so the public 16-arg constructor stays stable for the slice/regression
    // tests that construct this filter directly.
    private final LoadingCache<String, Bucket> salonInviteBuckets;
    // Per-IP bucket for POST /api/v1/auth/logout — the SEC-fix regression net closing the
    // previously-unthrottled /auth/logout surface. Built internally rather than injected so
    // the public 16-arg constructor stays stable for the slice/regression tests that
    // construct this filter directly.
    private final LoadingCache<String, Bucket> logoutBuckets;
    // Per-IP bucket for DELETE /api/v1/salons/{salonId}/admins/{userId} — the SEC-fix compensating
    // control closing the gap left when this destructive route (Phase 21.2) fell through to the
    // unmatched-DELETE branch with no throttle at all. Built internally rather than injected so
    // the public 16-arg constructor stays stable for the slice/regression tests that construct
    // this filter directly.
    private final LoadingCache<String, Bucket> removeAdminBuckets;
    // Per-IP bucket shared by BOTH Phase 21.3 staff-rotation PATCH endpoints — the SEC-fix
    // compensating control closing the gap left when these routes fell through to the
    // unmatched-PATCH branch with no throttle at all. Built internally (like removeAdminBuckets)
    // so the public 18-arg constructor stays stable for the slice/regression tests that
    // construct this filter directly. Cap is 30/60s — see ROTATE_STAFF_CAPACITY for the
    // reasoning behind the generous ceiling (raised from an initial 10/60s that regressed both
    // realistic bulk-reshuffle usage and CI test isolation).
    private final LoadingCache<String, Bucket> rotateStaffBuckets;

    // Per-IP bucket shared by the four admin review-decision POSTs. Injected from
    // RateLimitConfig#reviewDecisionBuckets (app.rate-limit.review-decision-capacity).
    private final LoadingCache<String, Bucket> reviewDecisionBuckets;

    // Sibling per-IP bucket for the two admin review GET pages. Injected from
    // RateLimitConfig#reviewPageBuckets (app.rate-limit.review-page-capacity).
    private final LoadingCache<String, Bucket> reviewPageBuckets;

    // Phase 414 D13 — moderation-action page / decision buckets. Injected from RateLimitConfig on the Spring
    // constructor; the public (test) constructor builds them at the production defaults.
    private final LoadingCache<String, Bucket> moderationActionPageBuckets;
    private final LoadingCache<String, Bucket> moderationActionDecisionBuckets;

    // Phase 407 D5 — guest Telegram link API per-IP buckets, see TELEGRAM_LINK_TOKEN_PATH.
    private final LoadingCache<String, Bucket> telegramLinkIssueBuckets;
    private final LoadingCache<String, Bucket> telegramLinkReadBuckets;

    // B672 (D9) — per-IPv6-/64 bucket of POST /auth/social/google|apple, capacity app.auth-limits.social-signin-ip-capacity.
    private final LoadingCache<String, Bucket> socialSignInBuckets;

    // B674 (D1, D8) — Apple nonce and notification buckets, fixed capacities (RateLimitConfig.APPLE_*).
    private final LoadingCache<String, Bucket> appleNonceBuckets = fixedBuckets(
            RateLimitConfig.APPLE_NONCE_CAPACITY, RateLimitConfig.APPLE_NONCE_WINDOW);
    private final LoadingCache<String, Bucket> appleNotificationBuckets = fixedBuckets(
            RateLimitConfig.APPLE_NOTIFICATION_CAPACITY, RateLimitConfig.APPLE_NOTIFICATION_WINDOW);

    private final RateLimitRefusals rateLimitRefusals;

    // Configured website-Worker secret for the info reads, or null when the feature is off (blank config).
    // A secret: never logged.
    private final String bookingInfoWorkerKey;

    // Bound to app.rate-limit.trust-forwarded-headers — false (local profile) keys every bucket on the socket address only.
    private final ClientIpResolver clientIpResolver;

    /**
     * Feature-off constructor: identical to the Spring constructor with no website-Worker key configured.
     * The only PUBLIC constructor, so the slice/regression tests that build this filter directly (and the
     * qualifier-indexed {@code AuthRateLimitFilterTestFactory}, which requires exactly one) stay unchanged.
     */
    public AuthRateLimitFilter(
            @Qualifier("registerBuckets") LoadingCache<String, Bucket> registerBuckets,
            @Qualifier("loginBuckets") LoadingCache<String, Bucket> loginBuckets,
            @Qualifier("refreshBuckets") LoadingCache<String, Bucket> refreshBuckets,
            @Qualifier("verifyEmailBuckets") LoadingCache<String, Bucket> verifyEmailBuckets,
            @Qualifier("slotsBuckets") LoadingCache<String, Bucket> slotsBuckets,
            @Qualifier("deviceTokenBuckets") LoadingCache<String, Bucket> deviceTokenBuckets,
            @Qualifier("mediaUploadBuckets") LoadingCache<String, Bucket> mediaUploadBuckets,
            @Qualifier("profileUpdateBuckets") LoadingCache<String, Bucket> profileUpdateBuckets,
            @Qualifier("resendVerificationBuckets") LoadingCache<String, Bucket> resendVerificationBuckets,
            @Qualifier("forgotPasswordBuckets") LoadingCache<String, Bucket> forgotPasswordBuckets,
            @Qualifier("resetPasswordBuckets") LoadingCache<String, Bucket> resetPasswordBuckets,
            @Qualifier("categoryRequestBuckets") LoadingCache<String, Bucket> categoryRequestBuckets,
            @Qualifier("suggestServiceTypeBuckets") LoadingCache<String, Bucket> suggestServiceTypeBuckets,
            @Qualifier("bulkServiceSetupBuckets") LoadingCache<String, Bucket> bulkServiceSetupBuckets,
            @Qualifier("supportContactBuckets") LoadingCache<String, Bucket> supportContactBuckets,
            @Qualifier("otpSendBuckets") LoadingCache<String, Bucket> otpSendBuckets,
            @Qualifier("verifyPasswordResetOtpBuckets") LoadingCache<String, Bucket> verifyPasswordResetOtpBuckets,
            @Qualifier("changePasswordOtpBuckets") LoadingCache<String, Bucket> changePasswordOtpBuckets,
            @Qualifier("serviceWriteBuckets") LoadingCache<String, Bucket> serviceWriteBuckets,
            @Qualifier("inviteValidateBuckets") LoadingCache<String, Bucket> inviteValidateBuckets,
            @Qualifier("inviteAcceptBuckets") LoadingCache<String, Bucket> inviteAcceptBuckets,
            @Qualifier("catalogueBrowseBuckets") LoadingCache<String, Bucket> catalogueBrowseBuckets,
            @Qualifier("inviteBuckets") LoadingCache<String, Bucket> inviteBuckets,
            @Qualifier("reviewDecisionBuckets") LoadingCache<String, Bucket> reviewDecisionBuckets,
            @Qualifier("reviewPageBuckets") LoadingCache<String, Bucket> reviewPageBuckets) {
        this(registerBuckets,
                loginBuckets,
                refreshBuckets,
                verifyEmailBuckets,
                slotsBuckets,
                deviceTokenBuckets,
                mediaUploadBuckets,
                profileUpdateBuckets,
                resendVerificationBuckets,
                forgotPasswordBuckets,
                resetPasswordBuckets,
                categoryRequestBuckets,
                suggestServiceTypeBuckets,
                bulkServiceSetupBuckets,
                supportContactBuckets,
                otpSendBuckets,
                verifyPasswordResetOtpBuckets,
                changePasswordOtpBuckets,
                serviceWriteBuckets,
                inviteValidateBuckets,
                inviteAcceptBuckets,
                catalogueBrowseBuckets,
                inviteBuckets,
                reviewDecisionBuckets,
                reviewPageBuckets,
                moderationActionBuckets(MODERATION_ACTION_PAGE_DEFAULT_CAPACITY),
                moderationActionBuckets(MODERATION_ACTION_DECISION_DEFAULT_CAPACITY),
                telegramLinkBuckets(RateLimitConfig.TELEGRAM_LINK_DEFAULT_CAPACITY),
                telegramLinkBuckets(RateLimitConfig.TELEGRAM_LINK_READ_DEFAULT_CAPACITY),
                new BookingInfoWorkerProperties(),
                new ClientIpResolver(ClientIpProperties.trustingForwardedHeaders()));
    }

    /**
     * Pre-407 package-private shape (website-Worker key, no Telegram link buckets) kept for the same-package
     * filter tests that build it directly; the phase 407 buckets get their production defaults.
     */
    AuthRateLimitFilter(
            @Qualifier("registerBuckets") LoadingCache<String, Bucket> registerBuckets,
            @Qualifier("loginBuckets") LoadingCache<String, Bucket> loginBuckets,
            @Qualifier("refreshBuckets") LoadingCache<String, Bucket> refreshBuckets,
            @Qualifier("verifyEmailBuckets") LoadingCache<String, Bucket> verifyEmailBuckets,
            @Qualifier("slotsBuckets") LoadingCache<String, Bucket> slotsBuckets,
            @Qualifier("deviceTokenBuckets") LoadingCache<String, Bucket> deviceTokenBuckets,
            @Qualifier("mediaUploadBuckets") LoadingCache<String, Bucket> mediaUploadBuckets,
            @Qualifier("profileUpdateBuckets") LoadingCache<String, Bucket> profileUpdateBuckets,
            @Qualifier("resendVerificationBuckets") LoadingCache<String, Bucket> resendVerificationBuckets,
            @Qualifier("forgotPasswordBuckets") LoadingCache<String, Bucket> forgotPasswordBuckets,
            @Qualifier("resetPasswordBuckets") LoadingCache<String, Bucket> resetPasswordBuckets,
            @Qualifier("categoryRequestBuckets") LoadingCache<String, Bucket> categoryRequestBuckets,
            @Qualifier("suggestServiceTypeBuckets") LoadingCache<String, Bucket> suggestServiceTypeBuckets,
            @Qualifier("bulkServiceSetupBuckets") LoadingCache<String, Bucket> bulkServiceSetupBuckets,
            @Qualifier("supportContactBuckets") LoadingCache<String, Bucket> supportContactBuckets,
            @Qualifier("otpSendBuckets") LoadingCache<String, Bucket> otpSendBuckets,
            @Qualifier("verifyPasswordResetOtpBuckets") LoadingCache<String, Bucket> verifyPasswordResetOtpBuckets,
            @Qualifier("changePasswordOtpBuckets") LoadingCache<String, Bucket> changePasswordOtpBuckets,
            @Qualifier("serviceWriteBuckets") LoadingCache<String, Bucket> serviceWriteBuckets,
            @Qualifier("inviteValidateBuckets") LoadingCache<String, Bucket> inviteValidateBuckets,
            @Qualifier("inviteAcceptBuckets") LoadingCache<String, Bucket> inviteAcceptBuckets,
            @Qualifier("catalogueBrowseBuckets") LoadingCache<String, Bucket> catalogueBrowseBuckets,
            @Qualifier("inviteBuckets") LoadingCache<String, Bucket> inviteBuckets,
            @Qualifier("reviewDecisionBuckets") LoadingCache<String, Bucket> reviewDecisionBuckets,
            @Qualifier("reviewPageBuckets") LoadingCache<String, Bucket> reviewPageBuckets,
            @Qualifier("moderationActionPageBuckets") LoadingCache<String, Bucket> moderationActionPageBuckets,
            @Qualifier("moderationActionDecisionBuckets") LoadingCache<String, Bucket> moderationActionDecisionBuckets,
            BookingInfoWorkerProperties bookingInfoWorker) {
        this(registerBuckets,
                loginBuckets,
                refreshBuckets,
                verifyEmailBuckets,
                slotsBuckets,
                deviceTokenBuckets,
                mediaUploadBuckets,
                profileUpdateBuckets,
                resendVerificationBuckets,
                forgotPasswordBuckets,
                resetPasswordBuckets,
                categoryRequestBuckets,
                suggestServiceTypeBuckets,
                bulkServiceSetupBuckets,
                supportContactBuckets,
                otpSendBuckets,
                verifyPasswordResetOtpBuckets,
                changePasswordOtpBuckets,
                serviceWriteBuckets,
                inviteValidateBuckets,
                inviteAcceptBuckets,
                catalogueBrowseBuckets,
                inviteBuckets,
                reviewDecisionBuckets,
                reviewPageBuckets,
                moderationActionPageBuckets,
                moderationActionDecisionBuckets,
                telegramLinkBuckets(RateLimitConfig.TELEGRAM_LINK_DEFAULT_CAPACITY),
                telegramLinkBuckets(RateLimitConfig.TELEGRAM_LINK_READ_DEFAULT_CAPACITY),
                bookingInfoWorker,
                new ClientIpResolver(ClientIpProperties.trustingForwardedHeaders()));
    }

    /** Pre-2026-11-19 Spring shape, kept for same-package tests: the auth limits get their production defaults. */
    AuthRateLimitFilter(
            @Qualifier("registerBuckets") LoadingCache<String, Bucket> registerBuckets,
            @Qualifier("loginBuckets") LoadingCache<String, Bucket> loginBuckets,
            @Qualifier("refreshBuckets") LoadingCache<String, Bucket> refreshBuckets,
            @Qualifier("verifyEmailBuckets") LoadingCache<String, Bucket> verifyEmailBuckets,
            @Qualifier("slotsBuckets") LoadingCache<String, Bucket> slotsBuckets,
            @Qualifier("deviceTokenBuckets") LoadingCache<String, Bucket> deviceTokenBuckets,
            @Qualifier("mediaUploadBuckets") LoadingCache<String, Bucket> mediaUploadBuckets,
            @Qualifier("profileUpdateBuckets") LoadingCache<String, Bucket> profileUpdateBuckets,
            @Qualifier("resendVerificationBuckets") LoadingCache<String, Bucket> resendVerificationBuckets,
            @Qualifier("forgotPasswordBuckets") LoadingCache<String, Bucket> forgotPasswordBuckets,
            @Qualifier("resetPasswordBuckets") LoadingCache<String, Bucket> resetPasswordBuckets,
            @Qualifier("categoryRequestBuckets") LoadingCache<String, Bucket> categoryRequestBuckets,
            @Qualifier("suggestServiceTypeBuckets") LoadingCache<String, Bucket> suggestServiceTypeBuckets,
            @Qualifier("bulkServiceSetupBuckets") LoadingCache<String, Bucket> bulkServiceSetupBuckets,
            @Qualifier("supportContactBuckets") LoadingCache<String, Bucket> supportContactBuckets,
            @Qualifier("otpSendBuckets") LoadingCache<String, Bucket> otpSendBuckets,
            @Qualifier("verifyPasswordResetOtpBuckets") LoadingCache<String, Bucket> verifyPasswordResetOtpBuckets,
            @Qualifier("changePasswordOtpBuckets") LoadingCache<String, Bucket> changePasswordOtpBuckets,
            @Qualifier("serviceWriteBuckets") LoadingCache<String, Bucket> serviceWriteBuckets,
            @Qualifier("inviteValidateBuckets") LoadingCache<String, Bucket> inviteValidateBuckets,
            @Qualifier("inviteAcceptBuckets") LoadingCache<String, Bucket> inviteAcceptBuckets,
            @Qualifier("catalogueBrowseBuckets") LoadingCache<String, Bucket> catalogueBrowseBuckets,
            @Qualifier("inviteBuckets") LoadingCache<String, Bucket> inviteBuckets,
            @Qualifier("reviewDecisionBuckets") LoadingCache<String, Bucket> reviewDecisionBuckets,
            @Qualifier("reviewPageBuckets") LoadingCache<String, Bucket> reviewPageBuckets,
            @Qualifier("moderationActionPageBuckets") LoadingCache<String, Bucket> moderationActionPageBuckets,
            @Qualifier("moderationActionDecisionBuckets") LoadingCache<String, Bucket> moderationActionDecisionBuckets,
            @Qualifier("telegramLinkIssueBuckets") LoadingCache<String, Bucket> telegramLinkIssueBuckets,
            @Qualifier("telegramLinkReadBuckets") LoadingCache<String, Bucket> telegramLinkReadBuckets,
            BookingInfoWorkerProperties bookingInfoWorker,
            ClientIpResolver clientIpResolver) {
        this(registerBuckets,
                loginBuckets,
                refreshBuckets,
                verifyEmailBuckets,
                slotsBuckets,
                deviceTokenBuckets,
                mediaUploadBuckets,
                profileUpdateBuckets,
                resendVerificationBuckets,
                forgotPasswordBuckets,
                resetPasswordBuckets,
                categoryRequestBuckets,
                suggestServiceTypeBuckets,
                bulkServiceSetupBuckets,
                supportContactBuckets,
                otpSendBuckets,
                verifyPasswordResetOtpBuckets,
                changePasswordOtpBuckets,
                serviceWriteBuckets,
                inviteValidateBuckets,
                inviteAcceptBuckets,
                catalogueBrowseBuckets,
                inviteBuckets,
                reviewDecisionBuckets,
                reviewPageBuckets,
                moderationActionPageBuckets,
                moderationActionDecisionBuckets,
                telegramLinkIssueBuckets,
                telegramLinkReadBuckets,
                bookingInfoWorker,
                clientIpResolver,
                AuthLimitsProperties.defaults(),
                RateLimitConfig.portfolioBuckets(RateLimitConfig.PORTFOLIO_UPLOAD_IP_DEFAULT_CAPACITY,
                        Duration.ofMinutes(RateLimitConfig.PORTFOLIO_UPLOAD_DEFAULT_REFILL_MINUTES)));
    }

    /** Spring shape without the refusal recorder, kept for same-package tests. */
    AuthRateLimitFilter(
            @Qualifier("registerBuckets") LoadingCache<String, Bucket> registerBuckets,
            @Qualifier("loginBuckets") LoadingCache<String, Bucket> loginBuckets,
            @Qualifier("refreshBuckets") LoadingCache<String, Bucket> refreshBuckets,
            @Qualifier("verifyEmailBuckets") LoadingCache<String, Bucket> verifyEmailBuckets,
            @Qualifier("slotsBuckets") LoadingCache<String, Bucket> slotsBuckets,
            @Qualifier("deviceTokenBuckets") LoadingCache<String, Bucket> deviceTokenBuckets,
            @Qualifier("mediaUploadBuckets") LoadingCache<String, Bucket> mediaUploadBuckets,
            @Qualifier("profileUpdateBuckets") LoadingCache<String, Bucket> profileUpdateBuckets,
            @Qualifier("resendVerificationBuckets") LoadingCache<String, Bucket> resendVerificationBuckets,
            @Qualifier("forgotPasswordBuckets") LoadingCache<String, Bucket> forgotPasswordBuckets,
            @Qualifier("resetPasswordBuckets") LoadingCache<String, Bucket> resetPasswordBuckets,
            @Qualifier("categoryRequestBuckets") LoadingCache<String, Bucket> categoryRequestBuckets,
            @Qualifier("suggestServiceTypeBuckets") LoadingCache<String, Bucket> suggestServiceTypeBuckets,
            @Qualifier("bulkServiceSetupBuckets") LoadingCache<String, Bucket> bulkServiceSetupBuckets,
            @Qualifier("supportContactBuckets") LoadingCache<String, Bucket> supportContactBuckets,
            @Qualifier("otpSendBuckets") LoadingCache<String, Bucket> otpSendBuckets,
            @Qualifier("verifyPasswordResetOtpBuckets") LoadingCache<String, Bucket> verifyPasswordResetOtpBuckets,
            @Qualifier("changePasswordOtpBuckets") LoadingCache<String, Bucket> changePasswordOtpBuckets,
            @Qualifier("serviceWriteBuckets") LoadingCache<String, Bucket> serviceWriteBuckets,
            @Qualifier("inviteValidateBuckets") LoadingCache<String, Bucket> inviteValidateBuckets,
            @Qualifier("inviteAcceptBuckets") LoadingCache<String, Bucket> inviteAcceptBuckets,
            @Qualifier("catalogueBrowseBuckets") LoadingCache<String, Bucket> catalogueBrowseBuckets,
            @Qualifier("inviteBuckets") LoadingCache<String, Bucket> inviteBuckets,
            @Qualifier("reviewDecisionBuckets") LoadingCache<String, Bucket> reviewDecisionBuckets,
            @Qualifier("reviewPageBuckets") LoadingCache<String, Bucket> reviewPageBuckets,
            @Qualifier("moderationActionPageBuckets") LoadingCache<String, Bucket> moderationActionPageBuckets,
            @Qualifier("moderationActionDecisionBuckets") LoadingCache<String, Bucket> moderationActionDecisionBuckets,
            @Qualifier("telegramLinkIssueBuckets") LoadingCache<String, Bucket> telegramLinkIssueBuckets,
            @Qualifier("telegramLinkReadBuckets") LoadingCache<String, Bucket> telegramLinkReadBuckets,
            BookingInfoWorkerProperties bookingInfoWorker,
            ClientIpResolver clientIpResolver,
            AuthLimitsProperties authLimits,
            @Qualifier("portfolioUploadIpBuckets") LoadingCache<String, Bucket> portfolioUploadIpBuckets) {
        this(registerBuckets,
                loginBuckets,
                refreshBuckets,
                verifyEmailBuckets,
                slotsBuckets,
                deviceTokenBuckets,
                mediaUploadBuckets,
                profileUpdateBuckets,
                resendVerificationBuckets,
                forgotPasswordBuckets,
                resetPasswordBuckets,
                categoryRequestBuckets,
                suggestServiceTypeBuckets,
                bulkServiceSetupBuckets,
                supportContactBuckets,
                otpSendBuckets,
                verifyPasswordResetOtpBuckets,
                changePasswordOtpBuckets,
                serviceWriteBuckets,
                inviteValidateBuckets,
                inviteAcceptBuckets,
                catalogueBrowseBuckets,
                inviteBuckets,
                reviewDecisionBuckets,
                reviewPageBuckets,
                moderationActionPageBuckets,
                moderationActionDecisionBuckets,
                telegramLinkIssueBuckets,
                telegramLinkReadBuckets,
                bookingInfoWorker,
                clientIpResolver,
                authLimits,
                portfolioUploadIpBuckets,
                new RateLimitRefusals(new SimpleMeterRegistry(), Clock.systemUTC()));
    }

    /**
     * Spring constructor: as the public one, plus the optional website-Worker key (feature off when blank) and the
     * client-IP resolver bound to the forwarded-header trust flag (the other constructors trust the header, the prod rule), and the
     * {@code app.auth-limits} OTP-verify / guest-booking per-IP capacities (defaults = the old constants).
     */
    @Autowired
    AuthRateLimitFilter(
            @Qualifier("registerBuckets") LoadingCache<String, Bucket> registerBuckets,
            @Qualifier("loginBuckets") LoadingCache<String, Bucket> loginBuckets,
            @Qualifier("refreshBuckets") LoadingCache<String, Bucket> refreshBuckets,
            @Qualifier("verifyEmailBuckets") LoadingCache<String, Bucket> verifyEmailBuckets,
            @Qualifier("slotsBuckets") LoadingCache<String, Bucket> slotsBuckets,
            @Qualifier("deviceTokenBuckets") LoadingCache<String, Bucket> deviceTokenBuckets,
            @Qualifier("mediaUploadBuckets") LoadingCache<String, Bucket> mediaUploadBuckets,
            @Qualifier("profileUpdateBuckets") LoadingCache<String, Bucket> profileUpdateBuckets,
            @Qualifier("resendVerificationBuckets") LoadingCache<String, Bucket> resendVerificationBuckets,
            @Qualifier("forgotPasswordBuckets") LoadingCache<String, Bucket> forgotPasswordBuckets,
            @Qualifier("resetPasswordBuckets") LoadingCache<String, Bucket> resetPasswordBuckets,
            @Qualifier("categoryRequestBuckets") LoadingCache<String, Bucket> categoryRequestBuckets,
            @Qualifier("suggestServiceTypeBuckets") LoadingCache<String, Bucket> suggestServiceTypeBuckets,
            @Qualifier("bulkServiceSetupBuckets") LoadingCache<String, Bucket> bulkServiceSetupBuckets,
            @Qualifier("supportContactBuckets") LoadingCache<String, Bucket> supportContactBuckets,
            @Qualifier("otpSendBuckets") LoadingCache<String, Bucket> otpSendBuckets,
            @Qualifier("verifyPasswordResetOtpBuckets") LoadingCache<String, Bucket> verifyPasswordResetOtpBuckets,
            @Qualifier("changePasswordOtpBuckets") LoadingCache<String, Bucket> changePasswordOtpBuckets,
            @Qualifier("serviceWriteBuckets") LoadingCache<String, Bucket> serviceWriteBuckets,
            @Qualifier("inviteValidateBuckets") LoadingCache<String, Bucket> inviteValidateBuckets,
            @Qualifier("inviteAcceptBuckets") LoadingCache<String, Bucket> inviteAcceptBuckets,
            @Qualifier("catalogueBrowseBuckets") LoadingCache<String, Bucket> catalogueBrowseBuckets,
            @Qualifier("inviteBuckets") LoadingCache<String, Bucket> inviteBuckets,
            @Qualifier("reviewDecisionBuckets") LoadingCache<String, Bucket> reviewDecisionBuckets,
            @Qualifier("reviewPageBuckets") LoadingCache<String, Bucket> reviewPageBuckets,
            @Qualifier("moderationActionPageBuckets") LoadingCache<String, Bucket> moderationActionPageBuckets,
            @Qualifier("moderationActionDecisionBuckets") LoadingCache<String, Bucket> moderationActionDecisionBuckets,
            @Qualifier("telegramLinkIssueBuckets") LoadingCache<String, Bucket> telegramLinkIssueBuckets,
            @Qualifier("telegramLinkReadBuckets") LoadingCache<String, Bucket> telegramLinkReadBuckets,
            BookingInfoWorkerProperties bookingInfoWorker,
            ClientIpResolver clientIpResolver,
            AuthLimitsProperties authLimits,
            @Qualifier("portfolioUploadIpBuckets") LoadingCache<String, Bucket> portfolioUploadIpBuckets,
            RateLimitRefusals rateLimitRefusals) {
        this.rateLimitRefusals = rateLimitRefusals;
        this.portfolioUploadIpBuckets = portfolioUploadIpBuckets;
        this.registerBuckets = registerBuckets;
        this.loginBuckets = loginBuckets;
        this.refreshBuckets = refreshBuckets;
        this.verifyEmailBuckets = verifyEmailBuckets;
        this.slotsBuckets = slotsBuckets;
        this.deviceTokenBuckets = deviceTokenBuckets;
        this.mediaUploadBuckets = mediaUploadBuckets;
        this.profileUpdateBuckets = profileUpdateBuckets;
        this.resendVerificationBuckets = resendVerificationBuckets;
        this.forgotPasswordBuckets = forgotPasswordBuckets;
        this.resetPasswordBuckets = resetPasswordBuckets;
        this.categoryRequestBuckets = categoryRequestBuckets;
        this.suggestServiceTypeBuckets = suggestServiceTypeBuckets;
        this.bulkServiceSetupBuckets = bulkServiceSetupBuckets;
        this.supportContactBuckets = supportContactBuckets;
        this.otpSendBuckets = otpSendBuckets;
        this.verifyPasswordResetOtpBuckets = verifyPasswordResetOtpBuckets;
        this.changePasswordOtpBuckets = changePasswordOtpBuckets;
        this.serviceWriteBuckets = serviceWriteBuckets;
        this.inviteValidateBuckets = inviteValidateBuckets;
        this.inviteAcceptBuckets = inviteAcceptBuckets;
        this.catalogueBrowseBuckets = catalogueBrowseBuckets;
        this.inviteBuckets = inviteBuckets;
        this.reviewDecisionBuckets = reviewDecisionBuckets;
        this.reviewPageBuckets = reviewPageBuckets;
        this.moderationActionPageBuckets = moderationActionPageBuckets;
        this.moderationActionDecisionBuckets = moderationActionDecisionBuckets;
        this.telegramLinkIssueBuckets = telegramLinkIssueBuckets;
        this.telegramLinkReadBuckets = telegramLinkReadBuckets;
        this.bookingInfoWorkerKey = bookingInfoWorker.isEnabled() ? bookingInfoWorker.getWorkerKey() : null;
        this.clientIpResolver = clientIpResolver;
        this.otpVerifyBuckets = Caffeine.newBuilder()
                .maximumSize(RateLimitConfig.DEFAULT_BUCKET_CACHE_SIZE)
                .expireAfterAccess(OTP_VERIFY_WINDOW.plusMinutes(5))
                .build(key -> Bucket.builder()
                        .addLimit(otpVerifyBandwidth(authLimits.otpVerifyIpCapacity()))
                        .build());
        this.socialSignInBuckets = socialSignInBuckets(authLimits.socialSigninIpCapacity());
        this.guestBookingBuckets = Caffeine.newBuilder()
                .maximumSize(RateLimitConfig.DEFAULT_BUCKET_CACHE_SIZE)
                .expireAfterAccess(GUEST_BOOKING_WINDOW.plusMinutes(5))
                .build(key -> Bucket.builder()
                        .addLimit(guestBookingBandwidth(authLimits.guestBookingIpCapacity()))
                        .build());
        this.cancelPostBuckets = Caffeine.newBuilder()
                .maximumSize(RateLimitConfig.DEFAULT_BUCKET_CACHE_SIZE)
                .expireAfterAccess(CANCEL_POST_WINDOW.plusMinutes(5))
                .build(key -> Bucket.builder()
                        .addLimit(cancelPostBandwidth())
                        .build());
        this.cancelInfoBuckets = Caffeine.newBuilder()
                .maximumSize(RateLimitConfig.DEFAULT_BUCKET_CACHE_SIZE)
                .expireAfterAccess(CANCEL_INFO_WINDOW.plusMinutes(5))
                .build(key -> Bucket.builder()
                        .addLimit(cancelInfoBandwidth())
                        .build());
        this.guestAvailabilityBuckets = Caffeine.newBuilder()
                .maximumSize(RateLimitConfig.DEFAULT_BUCKET_CACHE_SIZE)
                .expireAfterAccess(GUEST_AVAILABILITY_WINDOW.plusMinutes(5))
                .build(key -> Bucket.builder()
                        .addLimit(guestAvailabilityBandwidth())
                        .build());
        this.guestInfoBuckets = Caffeine.newBuilder()
                .maximumSize(RateLimitConfig.DEFAULT_BUCKET_CACHE_SIZE)
                .expireAfterAccess(GUEST_INFO_WINDOW.plusMinutes(5))
                .build(key -> Bucket.builder()
                        .addLimit(guestInfoBandwidth())
                        .build());
        this.reviewInviteGetBuckets = Caffeine.newBuilder()
                .maximumSize(RateLimitConfig.DEFAULT_BUCKET_CACHE_SIZE)
                .expireAfterAccess(REVIEW_INVITE_WINDOW.plusMinutes(5))
                .build(key -> Bucket.builder()
                        .addLimit(reviewInviteBandwidth(REVIEW_INVITE_GET_CAPACITY))
                        .build());
        this.reviewInvitePostBuckets = Caffeine.newBuilder()
                .maximumSize(RateLimitConfig.DEFAULT_BUCKET_CACHE_SIZE)
                .expireAfterAccess(REVIEW_INVITE_WINDOW.plusMinutes(5))
                .build(key -> Bucket.builder()
                        .addLimit(reviewInviteBandwidth(REVIEW_INVITE_POST_CAPACITY))
                        .build());
        this.searchBuckets = Caffeine.newBuilder()
                .maximumSize(RateLimitConfig.DEFAULT_BUCKET_CACHE_SIZE)
                .expireAfterAccess(SEARCH_WINDOW.plusMinutes(5))
                .build(key -> Bucket.builder()
                        .addLimit(searchBandwidth())
                        .build());
        this.settlementSearchBuckets = Caffeine.newBuilder()
                .maximumSize(RateLimitConfig.DEFAULT_BUCKET_CACHE_SIZE)
                .expireAfterAccess(SETTLEMENT_SEARCH_WINDOW.plusMinutes(5))
                .build(key -> Bucket.builder()
                        .addLimit(settlementSearchBandwidth())
                        .build());
        this.searchSuggestionBuckets = Caffeine.newBuilder()
                .maximumSize(RateLimitConfig.DEFAULT_BUCKET_CACHE_SIZE)
                .expireAfterAccess(SEARCH_SUGGESTIONS_WINDOW.plusMinutes(5))
                .build(key -> Bucket.builder()
                        .addLimit(searchSuggestionBandwidth())
                        .build());
        this.salonInviteBuckets = Caffeine.newBuilder()
                .maximumSize(RateLimitConfig.DEFAULT_BUCKET_CACHE_SIZE)
                .expireAfterAccess(SALON_INVITE_WINDOW.plusMinutes(5))
                .build(key -> Bucket.builder()
                        .addLimit(salonInviteBandwidth())
                        .build());
        this.logoutBuckets = Caffeine.newBuilder()
                .maximumSize(RateLimitConfig.DEFAULT_BUCKET_CACHE_SIZE)
                .expireAfterAccess(LOGOUT_WINDOW.plusMinutes(5))
                .build(key -> Bucket.builder()
                        .addLimit(logoutBandwidth())
                        .build());
        this.removeAdminBuckets = Caffeine.newBuilder()
                .maximumSize(RateLimitConfig.DEFAULT_BUCKET_CACHE_SIZE)
                .expireAfterAccess(REMOVE_ADMIN_WINDOW.plusMinutes(5))
                .build(key -> Bucket.builder()
                        .addLimit(removeAdminBandwidth())
                        .build());
        this.rotateStaffBuckets = Caffeine.newBuilder()
                .maximumSize(RateLimitConfig.DEFAULT_BUCKET_CACHE_SIZE)
                .expireAfterAccess(ROTATE_STAFF_WINDOW.plusMinutes(5))
                .build(key -> Bucket.builder()
                        .addLimit(rotateStaffBandwidth())
                        .build());
    }

    /** Default-capacity moderation-action bucket cache for the public (test) constructor; same shape as RateLimitConfig. */
    private static LoadingCache<String, Bucket> moderationActionBuckets(long capacity) {
        return Caffeine.newBuilder()
                .maximumSize(RateLimitConfig.DEFAULT_BUCKET_CACHE_SIZE)
                .expireAfterAccess(MODERATION_ACTION_WINDOW.plusMinutes(5))
                .build(key -> Bucket.builder()
                        .addLimit(BandwidthBuilder.builder()
                                .capacity(capacity)
                                .refillIntervally(capacity, MODERATION_ACTION_WINDOW)
                                .build())
                        .build());
    }

    /** B674: a per-client bucket cache of {@code capacity} per {@code window}. */
    private static LoadingCache<String, Bucket> fixedBuckets(long capacity, java.time.Duration window) {
        return Caffeine.newBuilder()
                .maximumSize(RateLimitConfig.SOCIAL_SIGNIN_BUCKET_CACHE_SIZE)
                .expireAfterAccess(window.plusMinutes(5))
                .build(key -> Bucket.builder()
                        .addLimit(BandwidthBuilder.builder().capacity(capacity).refillIntervally(capacity, window)
                                .build())
                        .build());
    }

    /** B672 (D9): the social sign-in bucket cache — {@code capacity} per 15 min per client key. */
    private static LoadingCache<String, Bucket> socialSignInBuckets(long capacity) {
        return Caffeine.newBuilder()
                .maximumSize(RateLimitConfig.SOCIAL_SIGNIN_BUCKET_CACHE_SIZE)
                .expireAfterAccess(RateLimitConfig.SOCIAL_SIGNIN_WINDOW.plusMinutes(5))
                .build(key -> Bucket.builder()
                        .addLimit(BandwidthBuilder.builder()
                                .capacity(capacity)
                                .refillIntervally(capacity,
                                        RateLimitConfig.SOCIAL_SIGNIN_WINDOW)
                                .build())
                        .build());
    }

    /**
     * B673 (D8, S5): POST under {@code /api/v1/users/me/identities/} (link, unlink) — the route
     * {@code BookingRateLimitFilter} throttles post-JWT, matched on the normalised path.
     */
    public static boolean isIdentityWrite(String method, String path) {
        return HttpMethod.POST.matches(method) && path != null && path.startsWith(IDENTITIES_PATH_PREFIX);
    }

    /** Default-capacity phase 407 bucket cache for the public (test) constructor; same shape as RateLimitConfig. */
    private static LoadingCache<String, Bucket> telegramLinkBuckets(long capacity) {
        return Caffeine.newBuilder()
                .maximumSize(RateLimitConfig.TELEGRAM_LINK_IP_BUCKET_CACHE_SIZE)
                .expireAfterAccess(RateLimitConfig.TELEGRAM_LINK_WINDOW.plusMinutes(5))
                .build(key -> Bucket.builder()
                        .addLimit(BandwidthBuilder.builder()
                                .capacity(capacity)
                                .refillIntervally(capacity, RateLimitConfig.TELEGRAM_LINK_WINDOW)
                                .build())
                        .build());
    }

    private static Bandwidth reviewInviteBandwidth(long capacity) {
        return BandwidthBuilder.builder()
                .capacity(capacity)
                .refillIntervally(capacity, REVIEW_INVITE_WINDOW)
                .build();
    }

    private static Bandwidth otpVerifyBandwidth(long capacity) {
        return BandwidthBuilder.builder()
                .capacity(capacity)
                .refillIntervally(capacity, OTP_VERIFY_WINDOW)
                .build();
    }

    private static Bandwidth guestBookingBandwidth(long capacity) {
        return BandwidthBuilder.builder()
                .capacity(capacity)
                .refillIntervally(capacity, GUEST_BOOKING_WINDOW)
                .build();
    }

    private static Bandwidth cancelPostBandwidth() {
        return BandwidthBuilder.builder()
                .capacity(CANCEL_POST_CAPACITY)
                .refillIntervally(CANCEL_POST_CAPACITY, CANCEL_POST_WINDOW)
                .build();
    }

    private static Bandwidth cancelInfoBandwidth() {
        return BandwidthBuilder.builder()
                .capacity(CANCEL_INFO_CAPACITY)
                .refillIntervally(CANCEL_INFO_CAPACITY, CANCEL_INFO_WINDOW)
                .build();
    }

    private static Bandwidth guestAvailabilityBandwidth() {
        return BandwidthBuilder.builder()
                .capacity(GUEST_AVAILABILITY_CAPACITY)
                .refillIntervally(GUEST_AVAILABILITY_CAPACITY, GUEST_AVAILABILITY_WINDOW)
                .build();
    }

    private static Bandwidth guestInfoBandwidth() {
        return BandwidthBuilder.builder()
                .capacity(GUEST_INFO_CAPACITY)
                .refillIntervally(GUEST_INFO_CAPACITY, GUEST_INFO_WINDOW)
                .build();
    }

    /**
     * Step refill and a full initial budget, unlike its {@link #settlementSearchBandwidth()}
     * neighbour. That asymmetry is deliberate and the reason is a property of the route, not an
     * unmeasured surface.
     *
     * <p>{@code /search/**} parses its {@code q} through
     * {@link com.beautica.search.service.NormalizedSearchQuery#of(String)}, which keeps at most
     * {@link com.beautica.search.service.NormalizedSearchQuery#MAX_TOKENS} (4) whitespace tokens and
     * runs nothing at all unless one of those four is trigram-servable — at least
     * {@link com.beautica.search.service.NormalizedSearchQuery#MIN_QUERY_LENGTH} (3) characters AND
     * trigram-bearing. So the predicate this route can be made to issue is bounded at four terms no
     * matter how long the input is, and the padding shapes that drove the settlement fix («ка »x17
     * and friends) are refused before any SQL: repeating a 2-character fragment produces four
     * unservable tokens and an empty page. Its tables are also low thousands of providers, orders of
     * magnitude under the 25 698-row settlement taxonomy.
     *
     * <p>Both halves of the settlement problem — a worst-case statement far above the benign one,
     * and a per-request cost an attacker could inflate with input length — are therefore absent
     * here, which is what a burst control would have been bounding. "Not measured" was the reason
     * recorded previously and it was the wrong one.
     */
    private static Bandwidth searchBandwidth() {
        return BandwidthBuilder.builder()
                .capacity(SEARCH_CAPACITY)
                .refillIntervally(SEARCH_CAPACITY, SEARCH_WINDOW)
                .build();
    }

    /**
     * GREEDY and NOT initially full, unlike every sibling here — the one bucket in this filter that
     * is neither a step refill nor a full first-contact grant. Both departures bound the same thing,
     * the instantaneous BURST, and neither is sufficient alone.
     *
     * <p><b>Greedy refill</b> — {@code refillIntervally} hands the whole capacity back at once when
     * the window rolls, so a recharged budget is spendable as fast as the client can open sockets.
     * For a 15-token invite bucket that is irrelevant; for 240 tokens against this endpoint it is
     * the attack. {@code refillGreedy} drips the same 240/min back continuously — ~1 token per
     * 250 ms — so a recharged budget is spent over the minute it was sized for. The sustained rate,
     * and therefore every legitimate typing session, is unchanged.
     *
     * <p><b>{@link #SETTLEMENT_SEARCH_INITIAL_TOKENS}</b> — greedy refill governs only the SECOND
     * budget onward. Bucket4j initialises a bandwidth at full capacity, so without an explicit
     * initial-token count a first-seen IP still holds all 240 tokens the moment it arrives and
     * spends ~2.4 s of database work in one breath at pool-limited concurrency — and a rotating
     * source address is free. Greedy refill alone was therefore worth roughly 2x, not the ~35x the
     * earlier note here implied. A quarter of the capacity caps that cold-start burst at ~0.6 s
     * while leaving more headroom than a human typist can consume; the sizing argument is on the
     * constant.
     */
    // Package-private, unlike its siblings: SettlementSearchGetRateLimitRegressionTest builds a
    // bucket from this EXACT Bandwidth over a controllable TimeMeter to assert the greedy drip and
    // the first-contact grant, neither of which is observable through doFilterInternal without
    // sleeping (banned) or waiting out a real 60-second window. Widening the method is cheaper than
    // a reflective read and says out loud that the refill strategy is a tested property, not an
    // incidental one.
    static Bandwidth settlementSearchBandwidth() {
        return BandwidthBuilder.builder()
                .capacity(SETTLEMENT_SEARCH_CAPACITY)
                .refillGreedy(SETTLEMENT_SEARCH_CAPACITY, SETTLEMENT_SEARCH_WINDOW)
                .initialTokens(SETTLEMENT_SEARCH_INITIAL_TOKENS)
                .build();
    }

    /**
     * A clone of {@link #settlementSearchBandwidth()}'s shape (greedy refill + a quarter
     * first-contact grant) for the same reason: {@code GET /api/v1/search/suggestions} is another
     * per-settled-keystroke autocomplete box, so the same burst-vs-sustained-rate argument
     * applies verbatim. Package-private for the same reason as its sibling —
     * {@code SearchSuggestionsGetRateLimitRegressionTest} builds a bucket from this EXACT
     * Bandwidth over a controllable {@code TimeMeter} to assert the refill strategy, which is not
     * observable through {@code doFilterInternal} without a banned sleep or a real 60s wait.
     */
    static Bandwidth searchSuggestionBandwidth() {
        return BandwidthBuilder.builder()
                .capacity(SEARCH_SUGGESTIONS_CAPACITY)
                .refillGreedy(SEARCH_SUGGESTIONS_CAPACITY, SEARCH_SUGGESTIONS_WINDOW)
                .initialTokens(SEARCH_SUGGESTIONS_INITIAL_TOKENS)
                .build();
    }

    private static Bandwidth salonInviteBandwidth() {
        return BandwidthBuilder.builder()
                .capacity(SALON_INVITE_CAPACITY)
                .refillIntervally(SALON_INVITE_CAPACITY, SALON_INVITE_WINDOW)
                .build();
    }

    private static Bandwidth logoutBandwidth() {
        return BandwidthBuilder.builder()
                .capacity(LOGOUT_CAPACITY)
                .refillIntervally(LOGOUT_CAPACITY, LOGOUT_WINDOW)
                .build();
    }

    private static Bandwidth removeAdminBandwidth() {
        return BandwidthBuilder.builder()
                .capacity(REMOVE_ADMIN_CAPACITY)
                .refillIntervally(REMOVE_ADMIN_CAPACITY, REMOVE_ADMIN_WINDOW)
                .build();
    }

    private static Bandwidth rotateStaffBandwidth() {
        return BandwidthBuilder.builder()
                .capacity(ROTATE_STAFF_CAPACITY)
                .refillIntervally(ROTATE_STAFF_CAPACITY, ROTATE_STAFF_WINDOW)
                .build();
    }

    private static final String MEDIA_PORTFOLIO_PATH = "/api/v1/media/portfolio";
    /** Defensive fallback only: the real Retry-After comes from the greedy bucket's probe (at most ~20 s). */
    private static final int PORTFOLIO_UPLOAD_RETRY_AFTER_FALLBACK_SECONDS = 20;

    /**
     * True for the four portfolio add/delete routes of phase 618 (D5): {@code /api/v1/media/portfolio},
     * {@code /api/v1/media/portfolio/{mediaId}}, {@code /api/v1/salons/{salonId}/portfolio} and
     * {@code /api/v1/salons/{salonId}/portfolio/{mediaId}}. Method-agnostic; callers pair it with POST/DELETE.
     * Shared with {@code BookingRateLimitFilter} so both filters agree on the route set.
     */
    public static boolean isPortfolioWritePath(String path) {
        if (path == null) {
            return false;
        }
        if (path.equals(MEDIA_PORTFOLIO_PATH)) {
            return true;
        }
        String itemPrefix = MEDIA_PORTFOLIO_PATH + "/";
        if (path.startsWith(itemPrefix)) {
            String id = path.substring(itemPrefix.length());
            return !id.isEmpty() && id.indexOf('/') < 0;
        }
        return isSalonPortfolioPath(path);
    }

    private static final String BOOKINGS_PATH_PREFIX = "/api/v1/bookings/";
    private static final String CLIENT_NOTE_SEGMENT = "/client-note";

    private static final String CLIENT_NOTE_PHOTOS_SEGMENT = "/client-note/photos";

    /**
     * Phase 622 — true for exactly {@code /api/v1/bookings/{bookingId}/client-note} (one non-empty id segment, the
     * literal {@code client-note}). Method-agnostic; the photo sub-paths do NOT match (the provider-read GET branch in
     * {@code BookingRateLimitFilter} relies on that). Shared with {@code BookingRateLimitFilter}.
     */
    public static boolean isClientNoteBasePath(String path) {
        if (path == null || !path.startsWith(BOOKINGS_PATH_PREFIX) || !path.endsWith(CLIENT_NOTE_SEGMENT)) {
            return false;
        }
        String id = path.substring(BOOKINGS_PATH_PREFIX.length(), path.length() - CLIENT_NOTE_SEGMENT.length());
        return !id.isEmpty() && id.indexOf('/') < 0;
    }

    /**
     * Phase 622 (D8, D12) — true for the four client-note write routes: {@code PUT} / {@code DELETE
     * /api/v1/bookings/{id}/client-note}, {@code POST /api/v1/bookings/{id}/client-note/photos} and {@code DELETE
     * /api/v1/bookings/{id}/client-note/photos/{photoId}} (non-empty single segments). Shared with
     * {@code BookingRateLimitFilter}, so both filters charge the same routes.
     */
    public static boolean isClientNoteWrite(String method, String path) {
        if (path == null || method == null) {
            return false;
        }
        if (isClientNoteBasePath(path)) {
            return HttpMethod.PUT.matches(method) || HttpMethod.DELETE.matches(method);
        }
        if (!path.startsWith(BOOKINGS_PATH_PREFIX)) {
            return false;
        }
        String rest = path.substring(BOOKINGS_PATH_PREFIX.length());
        int photos = rest.indexOf(CLIENT_NOTE_PHOTOS_SEGMENT);
        if (photos <= 0 || rest.lastIndexOf('/', photos - 1) >= 0) {
            return false;
        }
        String tail = rest.substring(photos + CLIENT_NOTE_PHOTOS_SEGMENT.length());
        if (tail.isEmpty()) {
            return HttpMethod.POST.matches(method);
        }
        return HttpMethod.DELETE.matches(method) && tail.length() > 1 && tail.charAt(0) == '/'
                && tail.indexOf('/', 1) < 0;
    }

    /**
     * True for exactly {@code /api/v1/salons/{salonId}/portfolio} or
     * {@code /api/v1/salons/{salonId}/portfolio/{mediaId}} — one non-empty {@code {salonId}} segment, the literal
     * {@code portfolio} segment and at most one further non-empty segment (Phase 362).
     */
    static boolean isSalonPortfolioPath(String path) {
        if (path == null || !path.startsWith(SALON_IMAGE_PATH_PREFIX)) {
            return false;
        }
        String rest = path.substring(SALON_IMAGE_PATH_PREFIX.length());
        int idEnd = rest.indexOf('/');
        if (idEnd <= 0) {
            return false;
        }
        String tail = rest.substring(idEnd);
        if (tail.equals(SALON_PORTFOLIO_SEGMENT)) {
            return true;
        }
        String itemPrefix = SALON_PORTFOLIO_SEGMENT + "/";
        return tail.startsWith(itemPrefix)
                && tail.length() > itemPrefix.length()
                && tail.indexOf('/', itemPrefix.length()) < 0;
    }

    /**
     * True for exactly {@code /api/v1/salons/{salonId}/media/{slot}} — one non-empty {@code {salonId}} segment,
     * the literal {@code media} segment, one non-empty {@code {slot}} segment and nothing after it (Phase 343).
     */
    static boolean isSalonImagePath(String path) {
        if (path == null || !path.startsWith(SALON_IMAGE_PATH_PREFIX)) {
            return false;
        }
        String rest = path.substring(SALON_IMAGE_PATH_PREFIX.length());
        int idEnd = rest.indexOf('/');
        if (idEnd <= 0) {
            return false;
        }
        String tail = rest.substring(idEnd);
        return tail.startsWith(SALON_IMAGE_SEGMENT)
                && tail.length() > SALON_IMAGE_SEGMENT.length()
                && tail.indexOf('/', SALON_IMAGE_SEGMENT.length()) < 0;
    }

    /**
     * True for exactly {@code /api/v1/services/{serviceDefId}/photo} — one non-empty {@code {serviceDefId}}
     * segment followed by the literal {@code photo} segment, tolerating one trailing {@code /} (Phase 342).
     * The input is the already decoded/normalized match path (see {@link #resolveMatchPath}), so
     * {@code %2F}, {@code ;matrix} and {@code ./} spellings arrive here in canonical form.
     */
    static boolean isServicePhotoPath(String path) {
        if (path == null || !path.startsWith(SERVICE_DEF_WRITE_PATH_PREFIX)) {
            return false;
        }
        String rest = path.substring(SERVICE_DEF_WRITE_PATH_PREFIX.length());
        if (rest.endsWith("/")) {
            rest = rest.substring(0, rest.length() - 1);
        }
        int idEnd = rest.indexOf('/');
        return idEnd > 0 && rest.substring(idEnd).equals(SERVICE_PHOTO_SEGMENT);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String path = resolveMatchPath(request);
        String method = request.getMethod();

        // Phase 401 D1 — guest review page: GET/HEAD /api/v1/public/review-invites/{token} (keyed on the visitor IP
        // forwarded by the website Worker when it carries the worker key, else the client IP) and the two POSTs
        // (/reviews, /opt-out) on a shared POST bucket. No other route starts with this prefix.
        if (path.startsWith(REVIEW_INVITE_PATH_PREFIX)) {
            if (isGetOrHead(method)) {
                applyRateLimit(request, response, filterChain, RateLimitName.REVIEW_INVITE_READ, reviewInviteGetBuckets,
                        REVIEW_INVITE_RETRY_AFTER_SECONDS, 1L, resolveGuestInfoBucketKey(request));
                return;
            }
            if (HttpMethod.POST.matches(method)) {
                applyRateLimit(request, response, filterChain, RateLimitName.REVIEW_INVITE_WRITE, reviewInvitePostBuckets,
                        REVIEW_INVITE_RETRY_AFTER_SECONDS, 1L, resolveBucketKey(request));
                return;
            }
        }

        // Device-token rate-limit: POST or DELETE /api/v1/devices/token — checked before
        // the POST-only branch so DELETE is also covered.
        if (DEVICE_TOKEN_PATH.equals(path)
                && (HttpMethod.POST.matches(method) || HttpMethod.DELETE.matches(method))) {
            applyRateLimit(request, response, filterChain, RateLimitName.DEVICE_TOKEN, deviceTokenBuckets, RETRY_AFTER_SECONDS);
            return;
        }

        // Media rate-limit: POST or DELETE /api/v1/media/* (avatar + portfolio).
        // Checked before the POST-only branch so DELETE /api/v1/media/avatar and
        // DELETE /api/v1/media/portfolio/{id} are also covered. Public GET
        // listings (/api/v1/salons/{id}/portfolio etc.) are intentionally NOT
        // rate-limited here — they're read-only and cached behind R2/CDN.
        // Phase 343: the salon logo/cover routes (/api/v1/salons/{salonId}/media/{slot}) share the same
        // bucket — one R2 upload per call, same abuse profile as the avatar.
        // Phase 342: the service photo routes (/api/v1/services/{serviceDefId}/photo) join it too —
        // POST uploads up to 6 MB to R2 and DELETE removes the R2 object, mirroring avatar POST/DELETE.
        // Matched here, before the service-write PATCH/DELETE prefix branch, so DELETE .../photo is
        // charged to the media bucket rather than serviceWriteBuckets.
        // Phase 618 (MED-52): portfolio add/delete leave the 10/min media bucket — per-IP backstop here,
        // per-user bucket in BookingRateLimitFilter. Checked FIRST so the media branch below never sees them.
        // Phase 622 (D12): the four client-note writes (text PUT, note DELETE, photo POST, photo DELETE) share this per-IP backstop (each write also spends a per-user token in
        // BookingRateLimitFilter); a photo POST carries a 5 MB image, the same abuse profile as a portfolio upload.
        if (((HttpMethod.POST.matches(method) || HttpMethod.DELETE.matches(method)) && isPortfolioWritePath(path))
                || isClientNoteWrite(method, path)) {
            applyRateLimit(request, response, filterChain, RateLimitName.PORTFOLIO_UPLOAD_IP, portfolioUploadIpBuckets,
                    PORTFOLIO_UPLOAD_RETRY_AFTER_FALLBACK_SECONDS, 1L, resolveBucketKey(request));
            return;
        }
        if ((HttpMethod.POST.matches(method) || HttpMethod.DELETE.matches(method))
                && (path.startsWith(MEDIA_PATH_PREFIX) || isSalonImagePath(path)
                        || isServicePhotoPath(path))) {
            applyRateLimit(request, response, filterChain, RateLimitName.MEDIA_UPLOAD, mediaUploadBuckets, RETRY_AFTER_SECONDS);
            return;
        }

        // Master-availability read rate-limit: GET /api/v1/masters/{masterId}/slots AND
        // GET /api/v1/masters/{masterId}/working-days — checked before the POST guard. Both are the
        // client booking calendar's reads and share slotsBuckets (default 60 / 60 s per IP; a user
        // paging months + tapping days makes a handful of requests per minute, nowhere near the cap).
        // See MASTER_AVAILABILITY_PATH_PREFIX for why /working-days must be throttled.
        if (isGetOrHead(method)
                && path.startsWith(MASTER_AVAILABILITY_PATH_PREFIX)
                && (path.endsWith(SLOTS_PATH_SUFFIX) || path.endsWith(WORKING_DAYS_PATH_SUFFIX))) {
            applyRateLimit(request, response, filterChain, RateLimitName.SLOTS, slotsBuckets, RETRY_AFTER_SECONDS);
            return;
        }

        // Guest-availability read rate-limit: GET /api/v1/book/{slug}/availability — matched by
        // prefix + suffix (the {slug} is one path segment), checked before the POST-only guard so this
        // GET is covered. The /availability suffix cannot collide with the sibling public reads under
        // /book: /{slug}/info, /cancel/{token} (GET cancel-info) and the OTP/booking/cancel POSTs all
        // end in something else, so ONLY the availability GET and its calendar twin
        // GET /{slug}/bookable-days (phase 387, see GUEST_BOOKABLE_DAYS_PATH_SUFFIX) consume this bucket.
        //
        // Until this branch the endpoint fell through to the unmatched-GET path with no throttle at all —
        // the LINK counterpart of the slots branch immediately above, driving the same
        // SlotCalculationService oracle at zero auth cost. Cap: 60 / 60 s per IP, deliberately the same
        // budget as slotsBuckets (see GUEST_AVAILABILITY_CAPACITY for the sizing and for why it does not
        // throttle a guest tapping through dates).
        //
        // Phase 387 audit (security MEDIUM): the two routes share the bucket but NOT the price. One
        // /availability call walks ONE date; one /bookable-days call walks up to the whole guest window
        // (61 dates) — so /bookable-days is charged span- and service-weighted tokens, see
        // bookableDaysTokenCost(). Same 60-token capacity for both: the accounting changes, not the cap.
        if (isGetOrHead(method)
                && path.startsWith(GUEST_BOOKING_PATH_PREFIX)
                && path.endsWith(GUEST_AVAILABILITY_PATH_SUFFIX)) {
            applyRateLimit(request, response, filterChain, RateLimitName.GUEST_AVAILABILITY, guestAvailabilityBuckets, RETRY_AFTER_SECONDS);
            return;
        }
        if (isGetOrHead(method)
                && path.startsWith(GUEST_BOOKING_PATH_PREFIX)
                && path.endsWith(GUEST_BOOKABLE_DAYS_PATH_SUFFIX)) {
            applyRateLimit(request, response, filterChain, RateLimitName.GUEST_AVAILABILITY, guestAvailabilityBuckets, RETRY_AFTER_SECONDS,
                    bookableDaysTokenCost(request));
            return;
        }

        // Guest page-info read rate-limit (phase 377 audit): GET /api/v1/book/{slug}/info (master page)
        // and GET /api/v1/book/s/{slug}/info (salon page) — prefix + suffix, exactly like the
        // availability branch above; the /info suffix matches no other route under /book. Cap: 60 / 60 s
        // per IP on a dedicated bucket (see GUEST_INFO_CAPACITY for why not catalogueBrowseBuckets).
        if (isGetOrHead(method)
                && path.startsWith(GUEST_BOOKING_PATH_PREFIX)
                && (path.endsWith(GUEST_INFO_PATH_SUFFIX) || path.endsWith(GUEST_REVIEWS_PATH_SUFFIX))) {
            applyRateLimit(request, response, filterChain, RateLimitName.GUEST_INFO, guestInfoBuckets, RETRY_AFTER_SECONDS, 1L,
                    resolveGuestInfoBucketKey(request));
            return;
        }

        // Search-suggestions rate-limit: GET /api/v1/search/suggestions (Phase 331) — checked
        // BEFORE the SEARCH_PATH_PREFIX branch below on purpose. That branch matches by prefix on
        // "/api/v1/search/", which this exact path also starts with; if this check ran after it,
        // the prefix branch would already have returned and this one would NEVER run, silently
        // spending the results-search (searchBuckets) budget instead of its own. Cap: 240 / 60 s
        // per IP, its own bucket (searchSuggestionBuckets) — see SEARCH_SUGGESTIONS_CAPACITY for
        // why it is a separate budget from searchBuckets.
        // FALSIFY: move this branch after the SEARCH_PATH_PREFIX branch below and
        // SearchSuggestionsGetRateLimitRegressionTest's carve-out test must go red.
        if (isGetOrHead(method)
                && path.equals(SEARCH_SUGGESTIONS_PATH)) {
            applyRateLimit(request, response, filterChain, RateLimitName.SEARCH_SUGGESTIONS, searchSuggestionBuckets, RETRY_AFTER_SECONDS);
            return;
        }

        // Search rate-limit: GET /api/v1/search/** (discovery of masters + salons) — checked
        // before the POST-only guard so these GET reads are covered. These permitAll() paths
        // expose authed-only independent-master street addresses, so the throttle is the
        // IP-layer ceiling on sustained scraping and DB amplification. Cap: 240 / 60 s per IP
        // (see SEARCH_CAPACITY for why 40 was too low). This is the ONLY bucket for RESULT reads
        // — do not add a second one for /search/masters or /search/salons, which still share it
        // by design. GET /api/v1/search/suggestions is deliberately carved OUT of this prefix by
        // the branch above: it is typing traffic, not a result-page read, and must not compete
        // with it for the same 240-token budget (Phase 331).
        if (isGetOrHead(method)
                && path.startsWith(SEARCH_PATH_PREFIX)) {
            applyRateLimit(request, response, filterChain, RateLimitName.SEARCH, searchBuckets, RETRY_AFTER_SECONDS,
                    searchTokenCost(request));
            return;
        }

        // Settlement-autocomplete rate-limit: GET /api/v1/settlements (Phase 326) — checked
        // before the POST-only guard so this GET read is covered at all. permitAll, reached
        // during registration, and unlike the locality cascade its response depends on caller
        // input, so request volume reaches the database instead of a static cache. Cap:
        // 240 / 60 s per IP, one token per request (see SETTLEMENT_SEARCH_CAPACITY for why it
        // matches /search/**'s cap and why it is nevertheless a SEPARATE bucket).
        if (isGetOrHead(method)
                && path.equals(SETTLEMENT_SEARCH_PATH)) {
            applyRateLimit(request, response, filterChain, RateLimitName.SETTLEMENT_SEARCH, settlementSearchBuckets,
                    RETRY_AFTER_SECONDS);
            return;
        }

        // Catalogue-browse rate-limit: GET /api/v1/salons/{salonId}/services AND
        // GET /api/v1/masters/{masterId}/services — checked before the POST-only guard so these
        // GET reads are covered. Phase 314 audit finding (MEDIUM): both are permitAll() and were
        // previously unthrottled anywhere in this filter, letting a caller sweeping distinct
        // salon/master ids force a cache miss plus a full per-master N+1 read on every request.
        // Cap: 60 / 60 s per IP (catalogueBrowseBuckets) — see RateLimitConfig#catalogueBrowseCapacity
        // for the sizing.
        //
        // The salon half is matched via isSalonCatalogueServicesPath rather than a bare
        // prefix+suffix check, because the THIRD route living at this prefix+suffix —
        // GET /api/v1/salons/{salonId}/masters/{masterId}/services (Phase 309/310's salon-management
        // read, TWO path variables not one) — is matched by its own named helper below. The master
        // half needs no such helper: no other route under MASTER_AVAILABILITY_PATH_PREFIX ends in
        // "/services".
        //
        // 2026-09-13 audit (P5/S3): the management read
        // GET /api/v1/salons/{salonId}/masters/{masterId}/services is no longer the "accepted
        // risk" exception it was documented as on RateLimitConfig#serviceWriteCapacity — but it is
        // NOT throttled here. Cycle 1 routed it into catalogueBrowseBuckets, an ANONYMOUS per-IP
        // bucket; under carrier-grade NAT (the norm on Ukrainian mobile networks) the aggregate
        // anonymous browse traffic leaving one egress IP would then 429 a salon owner's management
        // UI (cycle-2 audit, B8). It is an AUTHENTICATED route, so it belongs on a per-PRINCIPAL
        // bucket, and this filter runs BEFORE JwtAuthenticationFilter — the principal does not
        // exist yet here. It is therefore throttled by BookingRateLimitFilter, which runs AFTER
        // the JWT filter and is the app's only per-authenticated-user Bucket4j mechanism (the same
        // reason DELETE /api/v1/users/me lives there), against its own salonMasterServicesRead
        // bucket at the same 60/min capacity.
        //
        // Audit 2026-10-05 (finding 2) widened the bucket to the public PROFILE reads
        // (PUBLIC_PROFILE_READ_PATH): GET /masters/{id}, GET /salons/{id}, GET /salons/{id}/masters
        // and GET /masters/by-salon/{id} are permitAll, so the bucket caps id-sweeps against them;
        // the two roster reads also run an UNCACHED bookability EXISTS gate on every request
        // (MasterRepository#findBookableIdsBySalonId), which a sweep would otherwise drive. Same
        // per-IP capacity (app.rate-limit.catalogue-browse-capacity), deliberately ONE bucket: a
        // profile visit spends ~3 tokens (detail + services + roster), so a crawler is capped at
        // ~20 profiles/min per IP while a human never notices.
        //
        // B8 regression fix (2026-10-05): GET /salons/{id} is ALSO the salon owner/admin management
        // screen's read (mobile salonManagementProfileProvider), and GET /salons/{id} +
        // GET /masters/{id}/services back the master/owner own-profile screens — all with a token.
        // A request carrying a Bearer token is therefore NOT charged here: it is deferred to
        // BookingRateLimitFilter (post-JWT), which charges the PRINCIPAL's
        // catalogueBrowsePrincipalBuckets when the token authenticated and falls back to THIS
        // per-IP bucket (key handed over via CATALOGUE_BROWSE_DEFERRED_IP_KEY_ATTRIBUTE) when it
        // did not — so a forged bearer cannot be used to skip throttling. Anonymous callers are
        // charged here exactly as before.
        if (isGetOrHead(method)
                && (isSalonCatalogueServicesPath(path)
                        || (path.startsWith(MASTER_AVAILABILITY_PATH_PREFIX)
                                && path.endsWith(MASTER_SERVICES_PATH_SUFFIX))
                        || isPublicProfileReadPath(path)
                        || path.equals(APP_CONFIG_PATH)
                        || path.equals(APPROVED_CATEGORIES_PATH))) {
            if (BearerTokenExtractor.extract(request) != null) {
                // NOT charged on any bucket here — not even the authenticated per-IP ceiling. This
                // filter runs before JWT validation, so charging the ceiling here let a junk
                // "Bearer x" flood from a shared CGNAT IP drain it and 429 every real signed-in user
                // behind that IP (re-audit 2026-10-05 follow-up, LOW). BookingRateLimitFilter charges
                // the ceiling post-JWT, for authenticated principals only.
                request.setAttribute(CATALOGUE_BROWSE_DEFERRED_IP_KEY_ATTRIBUTE, resolveBucketKey(request));
                filterChain.doFilter(request, response);
                return;
            }
            applyRateLimit(request, response, filterChain, RateLimitName.CATALOGUE_BROWSE, catalogueBrowseBuckets, RETRY_AFTER_SECONDS);
            return;
        }

        // Profile-update rate-limit: PATCH /me endpoints — checked before the POST-only
        // guard so PATCH is covered. Cap: 10 requests/min per IP (shared profileUpdateBuckets).
        // JWT is not yet parsed at this point; rate limiting is IP-keyed for consistency
        // with all other buckets in this filter (see comment on deviceTokenBuckets field).
        // Covers three paths:
        //   - /api/v1/independent-masters/me/profile (bio, phone, instagram)
        //   - /api/v1/users/me                       (first/last name, phone, locality — all roles)
        //   - /api/v1/independent-masters/me          (locality-only — INDEPENDENT_MASTER)
        if (HttpMethod.PATCH.matches(method)
                && (PROFILE_UPDATE_PATH.equals(path)
                        || USER_ME_PATH.equals(path)
                        || IM_LOCALITY_PATH.equals(path)
                        || MASTERS_ME_PROFILE_PATH.equals(path))) {
            applyRateLimit(request, response, filterChain, RateLimitName.PROFILE_UPDATE, profileUpdateBuckets, RETRY_AFTER_SECONDS);
            return;
        }

        // Bulk-service-setup rate-limit: POST on either bulk route. The independent route
        // is an exact path; the salon route carries {salonId}/{masterId} variables, so it is
        // matched by prefix + suffix (same technique as the SLOTS_PATH branch above). Cap:
        // 10 requests/min per IP (shared bulkServiceSetupBuckets).
        if (HttpMethod.POST.matches(method)
                && (BULK_IM_SERVICES_PATH.equals(path)
                        || (path.startsWith(BULK_SALON_SERVICES_PREFIX)
                                && path.endsWith(BULK_SALON_SERVICES_SUFFIX)))) {
            applyRateLimit(request, response, filterChain, RateLimitName.BULK_SERVICE_SETUP, bulkServiceSetupBuckets, RETRY_AFTER_SECONDS);
            return;
        }

        // Single-service-CREATE rate-limit: POST on any of the three non-bulk create routes —
        // /api/v1/independent-masters/me/services (exact) and the two salon-side routes matched by
        // prefix + the literal "/services" suffix. Placed AFTER the bulk branch above so ordering
        // is self-evidently safe, though the two rules are disjoint anyway (bulk ends in
        // "/services/bulk", never "/services"). Cap: 60 / 60 s per IP (serviceWriteBuckets).
        //
        // Why this branch exists: without it these creates fell through to the unmatched else
        // branch with NO throttle, so an attacker chasing service_definitions row growth just
        // looped single-create instead of the rate-limited bulk endpoint — the strictly better
        // lever, and one that skips the per-master advisory lock as well.
        if (HttpMethod.POST.matches(method)
                && (IM_SINGLE_SERVICE_PATH.equals(path)
                        || (path.startsWith(SALON_SINGLE_SERVICE_PREFIX)
                                && path.endsWith(SALON_SINGLE_SERVICE_SUFFIX)))) {
            applyRateLimit(request, response, filterChain, RateLimitName.SERVICE_WRITE, serviceWriteBuckets, RETRY_AFTER_SECONDS);
            return;
        }

        // Service-definition MUTATE rate-limit: PATCH /api/v1/services/{serviceDefId} and
        // DELETE /api/v1/services/{serviceDefId} — matched by prefix, which covers both and cannot
        // reach the sibling /api/v1/service-categories/** or /api/v1/service-types/** namespaces.
        // DELETE .../photo never reaches here: the media branch above claims it. Checked before the
        // POST-only guard below so these PATCH/DELETE routes are covered; without this branch they
        // fell through to it entirely unthrottled, the same gap as the creates above. They share
        // ONE bucket with the creates by design — same class of single-item catalogue write.
        if ((HttpMethod.PATCH.matches(method) || HttpMethod.DELETE.matches(method))
                && path.startsWith(SERVICE_DEF_WRITE_PATH_PREFIX)) {
            applyRateLimit(request, response, filterChain, RateLimitName.SERVICE_WRITE, serviceWriteBuckets, RETRY_AFTER_SECONDS);
            return;
        }

        // Salon-invite rate-limit: POST /api/v1/salons/{salonId}/invite — matched by prefix +
        // suffix (the {salonId} is one path segment, same technique as the bulk-service-setup
        // branch above). This is the actual HTTP path through which SalonController.inviteMaster
        // reaches InviteService.sendInvite for SALON_OWNER and (Phase 21.1 multi-admin relaxation)
        // SALON_ADMIN callers; without this bucket it fell through to the unmatched else branch
        // below with no throttle at all, unlike its sibling POST /api/v1/auth/invite. Cap: 15 / 60 s
        // per IP (salonInviteBuckets).
        if (HttpMethod.POST.matches(method)
                && path.startsWith(SALON_INVITE_PATH_PREFIX)
                && path.endsWith(SALON_INVITE_PATH_SUFFIX)) {
            applyRateLimit(request, response, filterChain, RateLimitName.SALON_INVITE, salonInviteBuckets, RETRY_AFTER_SECONDS);
            return;
        }

        // Cancel-POST rate-limit: POST /api/v1/book/cancel/{token} — matched by prefix only
        // (the {token} is one path segment). Placed before the guest-booking and exact-path POST
        // branches below. The /book/cancel/ prefix does not match the guest-booking suffix
        // (/booking) nor the OTP exact paths (/send, /verify), and the GET cancel-info read is
        // excluded by the POST-method guard, so only the cancel POST consumes this bucket.
        // Cap: 10 / 15 min per IP.
        if (HttpMethod.POST.matches(method)
                && path.startsWith(CANCEL_POST_PATH_PREFIX)) {
            applyRateLimit(request, response, filterChain, RateLimitName.CANCEL_BOOKING, cancelPostBuckets,
                    CANCEL_POST_RETRY_AFTER_SECONDS);
            return;
        }

        // Cancel-info read rate-limit: GET/HEAD /api/v1/book/cancel/{token} — the same prefix as the
        // POST branch above, split by method onto its own bucket (cancelInfoBuckets, 10 / 60 s per IP).
        // Checked before the unconditional non-POST bypass below, which it previously fell through.
        // HEAD is routed by Spring to the @GetMapping handler, so it is throttled identically.
        if (isGetOrHead(method)
                && path.startsWith(CANCEL_POST_PATH_PREFIX)) {
            applyRateLimit(request, response, filterChain, RateLimitName.CANCEL_INFO, cancelInfoBuckets, RETRY_AFTER_SECONDS);
            return;
        }

        // Phase 407 D5 — guest Telegram link API: exact POST paths, before the guest-booking prefix branch below (no
        // overlap: none of these ends in /booking). link-token on its own bucket; status + unlink share one. Keyed per
        // IPv6 /64 like the review-invite routes, so one host cannot rotate addresses inside its prefix.
        if (HttpMethod.POST.matches(method) && TELEGRAM_LINK_TOKEN_PATH.equals(path)) {
            applyRateLimit(request, response, filterChain, RateLimitName.TELEGRAM_LINK_ISSUE, telegramLinkIssueBuckets,
                    TELEGRAM_LINK_RETRY_AFTER_SECONDS, 1L, resolveBucketKey(request));
            return;
        }
        if (HttpMethod.POST.matches(method)
                && (TELEGRAM_LINK_STATUS_PATH.equals(path) || TELEGRAM_LINK_UNLINK_PATH.equals(path))) {
            applyRateLimit(request, response, filterChain, RateLimitName.TELEGRAM_LINK_READ, telegramLinkReadBuckets,
                    TELEGRAM_LINK_RETRY_AFTER_SECONDS, 1L, resolveBucketKey(request));
            return;
        }

        // Guest-booking-POST rate-limit: POST /api/v1/book/{slug}/booking — matched by
        // prefix + suffix (the {slug} is one path segment). Placed before the exact-path POST
        // branch below. The /booking suffix does not match the OTP exact paths (/send, /verify),
        // and the GET availability read is excluded by the POST-method guard, so only the
        // booking POST consumes this bucket. Cap: 10 / 15 min per IP (phase 393 audit — one max-size salon
        // visit; see GUEST_BOOKING_CAPACITY).
        if (HttpMethod.POST.matches(method)
                && path.startsWith(GUEST_BOOKING_PATH_PREFIX)
                && path.endsWith(GUEST_BOOKING_PATH_SUFFIX)) {
            applyRateLimit(request, response, filterChain, RateLimitName.GUEST_BOOKING, guestBookingBuckets,
                    GUEST_BOOKING_RETRY_AFTER_SECONDS);
            return;
        }

        // Remove-admin rate-limit: DELETE /api/v1/salons/{salonId}/admins/{userId} — Phase 21.2
        // SEC-fix regression net. Checked before the POST-only guard below so this DELETE is
        // covered; without it, this destructive endpoint fell through to the unmatched-DELETE
        // branch with zero throttling. Cap: 10 / 60 s per IP (removeAdminBuckets).
        if (HttpMethod.DELETE.matches(method)
                && path.startsWith(REMOVE_ADMIN_PATH_PREFIX)
                && path.contains(REMOVE_ADMIN_PATH_SEGMENT)) {
            applyRateLimit(request, response, filterChain, RateLimitName.REMOVE_ADMIN, removeAdminBuckets, RETRY_AFTER_SECONDS);
            return;
        }

        // Staff-rotation rate-limit: PATCH /api/v1/salons/{salonId}/admins/{userId}/salon
        // (SalonController#rotateAdmin) and PATCH /api/v1/masters/{masterId}/salon
        // (MasterController#rotateMasterSalon) — Phase 21.3 SEC-fix regression net, mirroring the
        // removeAdminBuckets pattern (Phase 21.2). Both routes are the same class of
        // low-frequency admin action, so they share ONE bucket rather than two. Checked before
        // the POST-only guard so these PATCHes are covered; without this bucket they fell through
        // to the unmatched branch below with zero throttling. Cap: 30 / 60 s per IP (raised from
        // an initial 10/60s — see ROTATE_STAFF_CAPACITY).
        if (HttpMethod.PATCH.matches(method)
                && ((path.startsWith(ROTATE_ADMIN_SALON_PATH_PREFIX)
                        && path.contains(REMOVE_ADMIN_PATH_SEGMENT)
                        && path.endsWith(ROTATE_STAFF_SALON_PATH_SUFFIX))
                    || (path.startsWith(ROTATE_MASTER_SALON_PATH_PREFIX)
                        && path.endsWith(ROTATE_STAFF_SALON_PATH_SUFFIX)))) {
            applyRateLimit(request, response, filterChain, RateLimitName.ROTATE_STAFF, rotateStaffBuckets, RETRY_AFTER_SECONDS);
            return;
        }

        // Invite-validate rate-limit: GET /api/v1/auth/invite/validate — a single literal
        // equality check on the exact path, checked before the unconditional non-POST bypass
        // immediately below. Before this branch the endpoint fell straight through that bypass
        // with NO throttle at all (backlog LOW finding). This does NOT widen the bypass itself —
        // every other GET in the app still falls through unmatched, exactly as before; this rule
        // can only ever match the one literal path. See INVITE_VALIDATE_CAPACITY for sizing.
        if (isGetOrHead(method) && INVITE_VALIDATE_PATH.equals(path)) {
            applyRateLimit(request, response, filterChain, RateLimitName.INVITE_VALIDATE, inviteValidateBuckets, RETRY_AFTER_SECONDS);
            return;
        }

        // Phase 414 D13 — moderation-action pages: the POST decision first (its exact path also starts with the page
        // prefix), then any other GET/HEAD under the prefix (the token page). Both answer 429 as an HTML page.
        if (path.startsWith(MODERATION_ACTION_PAGE_PATH_PREFIX)) {
            if (HttpMethod.POST.matches(method) && MODERATION_ACTION_CONFIRM_PATH.equals(path)) {
                applyHtmlRateLimit(request, response, filterChain, RateLimitName.MODERATION_DECISION, moderationActionDecisionBuckets);
                return;
            }
            if (isGetOrHead(method)) {
                applyHtmlRateLimit(request, response, filterChain, RateLimitName.MODERATION_PAGE, moderationActionPageBuckets);
                return;
            }
        }

        // Admin review-page rate-limit: GET /api/v1/service-categories/requests/review/{token} and
        // GET /api/v1/service-types/suggestions/review — both permitAll, retired (B545, 410 page, no DB) but still
        // throttled as anonymous routes. Matched on the normalised path (encoded variants
        // collapse), checked before the unconditional non-POST bypass below, and charged to the
        // sibling reviewPageBuckets so it never drains the POST reviewDecisionBuckets.
        // HEAD is routed by Spring to the @GetMapping handler, so it must be throttled identically.
        if (isGetOrHead(method)
                && (path.startsWith(CATEGORY_REVIEW_PAGE_PATH_PREFIX)
                    || SUGGESTION_REVIEW_PAGE_PATH.equals(path))) {
            applyRateLimit(request, response, filterChain, RateLimitName.REVIEW_PAGE, reviewPageBuckets,
                    REVIEW_PAGE_RETRY_AFTER_SECONDS);
            return;
        }

        if (!HttpMethod.POST.matches(method)) {
            filterChain.doFilter(request, response);
            return;
        }

        LoadingCache<String, Bucket> cache;
        RateLimitName limit;

        int retryAfterSeconds = RETRY_AFTER_SECONDS;

        if (REGISTER_PATH.equals(path) || REGISTER_IM_PATH.equals(path) || SOCIAL_REGISTER_PATH.equals(path)) {
            cache = registerBuckets;
            limit = RateLimitName.REGISTER;
        } else if (SOCIAL_APPLE_NONCE_PATH.equals(path)) {
            applyRateLimit(request, response, filterChain, RateLimitName.APPLE_NONCE, appleNonceBuckets,
                    SOCIAL_SIGNIN_RETRY_AFTER_SECONDS, 1L, resolveBucketKey(request));
            return;
        } else if (APPLE_NOTIFICATIONS_PATH.equals(path)) {
            applyRateLimit(request, response, filterChain, RateLimitName.APPLE_NOTIFICATION, appleNotificationBuckets,
                    APPLE_NOTIFICATION_RETRY_AFTER_SECONDS, 1L, resolveBucketKey(request));
            return;
        } else if (SOCIAL_GOOGLE_PATH.equals(path) || SOCIAL_APPLE_PATH.equals(path)) {
            applyRateLimit(request, response, filterChain, RateLimitName.SOCIAL_SIGNIN, socialSignInBuckets,
                    SOCIAL_SIGNIN_RETRY_AFTER_SECONDS, 1L, resolveBucketKey(request));
            return;
        } else if (LOGIN_PATH.equals(path) || SOCIAL_LINK_LOGIN_PATH.equals(path)) {
            // AUTH-D27 (e): the same per-/64 key the AUTH-08 lockout uses.
            applyRateLimit(request, response, filterChain, RateLimitName.LOGIN, loginBuckets,
                    RETRY_AFTER_SECONDS, 1L, resolveBucketKey(request));
            return;
        } else if (REFRESH_PATH.equals(path)) {
            cache = refreshBuckets;
            limit = RateLimitName.REFRESH;
        } else if (VERIFY_EMAIL_PATH.equals(path) || USER_EMAIL_VERIFY_PATH.equals(path)) {
            cache = verifyEmailBuckets;
            limit = RateLimitName.VERIFY_EMAIL;
            retryAfterSeconds = VERIFY_EMAIL_RETRY_AFTER_SECONDS;
        } else if (RESEND_VERIFICATION_PATH.equals(path) || USER_EMAIL_REQUEST_CODE_PATH.equals(path)) {
            cache = resendVerificationBuckets;
            limit = RateLimitName.RESEND_VERIFICATION;
        } else if (FORGOT_PASSWORD_PATH.equals(path)) {
            cache = forgotPasswordBuckets;
            limit = RateLimitName.FORGOT_PASSWORD;
            retryAfterSeconds = FORGOT_PASSWORD_RETRY_AFTER_SECONDS;
        } else if (VERIFY_PASSWORD_RESET_OTP_PATH.equals(path)) {
            cache = verifyPasswordResetOtpBuckets;
            limit = RateLimitName.VERIFY_PASSWORD_RESET_OTP;
            retryAfterSeconds = VERIFY_PASSWORD_RESET_OTP_RETRY_AFTER_SECONDS;
        } else if (RESET_PASSWORD_PATH.equals(path)) {
            cache = resetPasswordBuckets;
            limit = RateLimitName.RESET_PASSWORD;
            retryAfterSeconds = FORGOT_PASSWORD_RETRY_AFTER_SECONDS;
        } else if (CHANGE_PASSWORD_OTP_PATH.equals(path)) {
            cache = changePasswordOtpBuckets;
            limit = RateLimitName.CHANGE_PASSWORD_OTP;
            retryAfterSeconds = FORGOT_PASSWORD_RETRY_AFTER_SECONDS;
        } else if (INVITE_PATH.equals(path)) {
            cache = inviteBuckets;
            limit = RateLimitName.INVITE;
        } else if (INVITE_ACCEPT_PATH.equals(path)) {
            cache = inviteAcceptBuckets;
            limit = RateLimitName.INVITE_ACCEPT;
            retryAfterSeconds = INVITE_ACCEPT_RETRY_AFTER_SECONDS;
        } else if (LOGOUT_PATH.equals(path)) {
            cache = logoutBuckets;
            limit = RateLimitName.LOGOUT;
        } else if (REVIEW_DECISION_PATHS.contains(path)) {
            cache = reviewDecisionBuckets;
            limit = RateLimitName.REVIEW_DECISION;
            retryAfterSeconds = REVIEW_DECISION_RETRY_AFTER_SECONDS;
        } else if (CATEGORY_REQUEST_PATH.equals(path)) {
            cache = categoryRequestBuckets;
            limit = RateLimitName.CATEGORY_REQUEST;
            retryAfterSeconds = CATEGORY_REQUEST_RETRY_AFTER_SECONDS;
        } else if (SUGGEST_SERVICE_TYPE_PATH.equals(path)) {
            cache = suggestServiceTypeBuckets;
            limit = RateLimitName.SUGGEST_SERVICE_TYPE;
            retryAfterSeconds = SUGGEST_SERVICE_TYPE_RETRY_AFTER_SECONDS;
        } else if (SUPPORT_CONTACT_PATH.equals(path)) {
            cache = supportContactBuckets;
            limit = RateLimitName.SUPPORT_CONTACT;
            retryAfterSeconds = SUPPORT_CONTACT_RETRY_AFTER_SECONDS;
        } else if (OTP_SEND_PATH.equals(path) || REGISTER_OTP_SEND_PATH.equals(path)
                || USER_PHONE_OTP_SEND_PATH.equals(path)) {
            // Keyed per IPv6 /64 like the review-invite and Telegram-link routes: one host rotating the low 64 bits
            // of its address must not mint a fresh 3-SMS budget per address. IPv4 keys are unchanged.
            applyRateLimit(request, response, filterChain, RateLimitName.OTP_SEND, otpSendBuckets,
                    OTP_SEND_RETRY_AFTER_SECONDS, 1L, resolveBucketKey(request));
            return;
        } else if (OTP_VERIFY_PATH.equals(path) || REGISTER_OTP_VERIFY_PATH.equals(path)
                || USER_PHONE_OTP_VERIFY_PATH.equals(path)) {
            applyRateLimit(request, response, filterChain, RateLimitName.OTP_VERIFY, otpVerifyBuckets,
                    OTP_VERIFY_RETRY_AFTER_SECONDS, 1L, resolveBucketKey(request));
            return;
        } else {
            filterChain.doFilter(request, response);
            return;
        }

        applyRateLimit(request, response, filterChain, limit, cache, retryAfterSeconds);
    }

    /**
     * The path used for throttle-rule matching: the request's DECODED and NORMALIZED path, as Spring MVC routes it —
     * never the raw percent-encoded {@code getRequestURI()} (e.g. {@code logi%6e} must match the login rule). The
     * implementation lives in {@link RequestMatchPath} (promoted, phase 436), shared with every path-scoped filter.
     */
    private String resolveMatchPath(HttpServletRequest request) {
        return RequestMatchPath.of(request);
    }

    /**
     * Tokens a {@code GET /api/v1/search/**} request costs: {@link #SEARCH_TOKENS_FIRST_PAGE}
     * for {@code page=0}, {@link #SEARCH_TOKENS_DEEP_PAGE} for any deeper page.
     *
     * <h4>Why the flat 1-token charge understated the work by 2×</h4>
     * {@link #SEARCH_CAPACITY} was sized as "4 req/s of a query whose heaviest measured shape
     * is tens of milliseconds". But a request with {@code offset > 0} can execute <b>two</b>
     * statements, not one: {@code COUNT(*) OVER()} rides on the returned rows, so an
     * out-of-range page has no row to carry the total and {@code SearchService} recovers it
     * with a first-page probe. And {@code @Cacheable(condition = "#pageable.pageNumber < 5")}
     * means every page ≥ 5 is an unconditional miss, so the deep pages are exactly the ones
     * that always reach the DB. A caller sweeping page indices therefore bought up to 8
     * statements/s against a cap sized for 4. Charging 2 for those makes the number mean what
     * it was sized to mean, without changing the capacity — which both audits agreed is the
     * right value for availability behind carrier-grade NAT (see {@link #SEARCH_CAPACITY}).
     *
     * <p>Reads the {@code page} query parameter directly. Safe here: the branch is GET-only, so
     * {@code getParameter} cannot consume a request body. An absent, blank or negative value is
     * charged the cheap first-page price. A value {@code Long.parseLong} cannot read is charged the
     * deep-page price (phase 757 D8): Spring's binder also accepts {@code 0x5}, {@code #5} and
     * {@code 1 0}, so "unreadable here" does not mean "first page there". Rejecting malformed
     * paging stays the job of the DTO's own constraints, not of this filter. The reachable window is bounded by {@code SearchResultWindow} (10 000 rows), so
     * the deep-page population this surcharges is itself finite.</p>
     */
    private static long searchTokenCost(HttpServletRequest request) {
        String page = request.getParameter(SEARCH_PAGE_PARAM);
        if (page == null || page.isBlank()) {
            return SEARCH_TOKENS_FIRST_PAGE;
        }
        try {
            return Long.parseLong(page.trim()) > 0
                    ? SEARCH_TOKENS_DEEP_PAGE
                    : SEARCH_TOKENS_FIRST_PAGE;
        } catch (NumberFormatException ex) {
            // Unreadable here, maybe a deep page to the binder (0x5): charge the deep price.
            return SEARCH_TOKENS_DEEP_PAGE;
        }
    }

    /**
     * Token cost of one {@code GET /api/v1/book/{slug}/bookable-days} (phase 387 audit, security MEDIUM):
     * {@code 1 + spanDays / 14 + (serviceCount - 1)}. The route shares {@code guestAvailabilityBuckets}
     * with {@code /availability}, where one call walks ONE date; a flat 1-token charge let a caller buy up
     * to 61 dates of slot computation per token. Weighting mirrors {@link #searchTokenCost}: the capacity
     * stays 60/min, the accounting is what changes.
     *
     * <p>Real-guest budget: a 7-day week view costs 1 (60/min), a 31-day single-service month view costs
     * {@code 1 + 31/14 = 3} (20 month views/min), a full 61-day window with one service costs 5 (12/min).
     * The website fetches one month per page turn, so 20/min is far above human paging.
     *
     * <p>Defensive like {@link #searchTokenCost}: GET-only, so {@code getParameter} cannot consume a body.
     * A missing or inverted range charges the base cost — the controller and service 400 it anyway, and
     * the 400 never reaches the slot oracle; a present-but-unparsable date fails CLOSED at the max span
     * (see {@link #bookableDaysSpan}). The span is clamped to
     * {@link #BOOKABLE_DAYS_MAX_CHARGED_SPAN} and the service count to
     * {@link #BOOKABLE_DAYS_MAX_CHARGED_SERVICES}, so an out-of-range request is never priced above the
     * bucket's capacity (an unpayable charge would turn its clean 400 into a 429). The service count
     * counts comma-separated values too, because Spring binds {@code ?serviceId=a,b} to a 2-element list.
     */
    static long bookableDaysTokenCost(HttpServletRequest request) {
        return BOOKABLE_DAYS_TOKENS_BASE
                + bookableDaysSpan(request) / BOOKABLE_DAYS_SPAN_BLOCK_DAYS
                + (bookableDaysServiceCount(request) - 1);
    }

    /**
     * Inclusive {@code [from, to]} day count, clamped to {@code [0, MAX]}.
     *
     * <p>Parses with {@link DateTimeFormatter#ISO_DATE} — the SAME formatter the controller's
     * {@code @DateTimeFormat(iso = ISO.DATE)} binder uses — so an offset-suffixed date
     * ({@code 2026-11-01Z}, {@code 2026-11-01+02:00}) that the binder accepts is charged its real span
     * (phase 387 audit cycle 2: an {@code ISO_LOCAL_DATE} parse rejected it, charged 1 token, while the
     * binder still computed the full window). FAIL CLOSED: a {@code from}/{@code to} that is present but
     * unparsable here charges {@link #BOOKABLE_DAYS_MAX_CHARGED_SPAN}, so any future parser drift between
     * filter and binder over-charges rather than under-charges. Absent params charge 0 (the controller 400s
     * on {@code @NotNull}); an inverted range clamps to 0 (the service 400s it).
     */
    private static long bookableDaysSpan(HttpServletRequest request) {
        String from = request.getParameter(BOOKABLE_DAYS_FROM_PARAM);
        String to = request.getParameter(BOOKABLE_DAYS_TO_PARAM);
        Optional<LocalDate> fromDate = parseBookableDaysDate(from);
        Optional<LocalDate> toDate = parseBookableDaysDate(to);
        if ((from != null && fromDate.isEmpty()) || (to != null && toDate.isEmpty())) {
            return BOOKABLE_DAYS_MAX_CHARGED_SPAN;
        }
        if (fromDate.isEmpty() || toDate.isEmpty()) {
            return 0;
        }
        long span = ChronoUnit.DAYS.between(fromDate.get(), toDate.get()) + 1;
        return Math.max(0, Math.min(span, BOOKABLE_DAYS_MAX_CHARGED_SPAN));
    }

    /**
     * {@code ISO_DATE} parse of the RAW query value; empty when absent or unparsable. Deliberately NOT trimmed:
     * the Spring binder does not trim either, so a padded date ({@code " 2026-11-01"}) is unparsable on both
     * sides — the controller 400s it and the filter charges the fail-closed max span (phase 387 audit cycle 3).
     */
    private static Optional<LocalDate> parseBookableDaysDate(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(LocalDate.parse(raw, DateTimeFormatter.ISO_DATE));
        } catch (DateTimeParseException ex) {
            return Optional.empty();
        }
    }

    /** Number of {@code serviceId} values (repeated and/or comma-separated), clamped to {@code [1, MAX]}. */
    private static int bookableDaysServiceCount(HttpServletRequest request) {
        String[] values = request.getParameterValues(BOOKABLE_DAYS_SERVICE_PARAM);
        if (values == null) {
            return 1;
        }
        int count = 0;
        for (String value : values) {
            for (String part : value.split(",", -1)) {
                if (!part.isBlank() && ++count >= BOOKABLE_DAYS_MAX_CHARGED_SERVICES) {
                    return BOOKABLE_DAYS_MAX_CHARGED_SERVICES;
                }
            }
        }
        return Math.max(count, 1);
    }

    /**
     * True for the four public profile reads ({@link #PUBLIC_PROFILE_READ_PATH}) when — and only
     * when — the {@code {id}} segment would bind to a {@code UUID} path variable in Spring MVC.
     *
     * <p>{@code path} is already percent-decoded by {@link #resolveMatchPath} (via
     * {@code UrlPathHelper}, as Spring's router decodes path variables), so {@code %20} arrives
     * here as a literal space. Spring's {@code StringToUUIDConverter} binds
     * {@code UUID.fromString(source.trim())} after a {@code hasText} guard, and
     * {@code UUID.fromString} accepts non-canonical short spellings — so this applies that exact
     * parse instead of a canonical-only regex that a padded or short spelling slipped past. The
     * literal siblings ({@code me}, {@code mine}, {@code by-salon}) never parse, so they stay out.
     */
    static boolean isPublicProfileReadPath(String path) {
        Matcher matcher = PUBLIC_PROFILE_READ_PATH.matcher(path);
        if (!matcher.matches()) {
            return false;
        }
        String segment = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
        return isUuidPathVariable(segment);
    }

    /** Spring routes HEAD to @GetMapping handlers, so HEAD must be throttled exactly like GET. */
    private static boolean isGetOrHead(String method) {
        return HttpMethod.GET.matches(method) || HttpMethod.HEAD.matches(method);
    }

    private static boolean isUuidPathVariable(String segment) {
        if (!StringUtils.hasText(segment)) {
            return false;
        }
        try {
            UUID.fromString(segment.trim());
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    /**
     * True only for {@code /api/v1/salons/{salonId}/services} — the public catalogue-browse GET —
     * never for {@code /api/v1/salons/{salonId}/masters/{masterId}/services} (Phase 309's
     * authenticated salon-management read), even though both share the literal
     * {@link #SALON_SINGLE_SERVICE_PREFIX} prefix and {@link #SALON_SINGLE_SERVICE_SUFFIX} suffix.
     * The two are told apart by the segment BETWEEN prefix and suffix: for the catalogue route it
     * is a bare {@code {salonId}} (no further "/"); for the management route it is
     * {@code {salonId}/masters/{masterId}} (contains "/"). Callers must still check
     * {@code startsWith}/{@code endsWith} themselves — this method assumes both already hold.
     */
    private static boolean isSalonCatalogueServicesPath(String path) {
        if (!path.startsWith(SALON_SINGLE_SERVICE_PREFIX) || !path.endsWith(SALON_SINGLE_SERVICE_SUFFIX)) {
            return false;
        }
        String middle = path.substring(
                SALON_SINGLE_SERVICE_PREFIX.length(),
                path.length() - SALON_SINGLE_SERVICE_SUFFIX.length());
        return !middle.isEmpty() && middle.indexOf('/') < 0;
    }

    private void applyRateLimit(HttpServletRequest request,
                                HttpServletResponse response,
                                FilterChain filterChain,
                                RateLimitName limit,
                                LoadingCache<String, Bucket> cache,
                                int retryAfterSeconds) throws ServletException, IOException {
        applyRateLimit(request, response, filterChain, limit, cache, retryAfterSeconds, 1L);
    }

    private void applyRateLimit(HttpServletRequest request,
                                HttpServletResponse response,
                                FilterChain filterChain,
                                RateLimitName limit,
                                LoadingCache<String, Bucket> cache,
                                int retryAfterSeconds,
                                long tokens) throws ServletException, IOException {
        applyRateLimit(request, response, filterChain, limit, cache, retryAfterSeconds, tokens,
                resolveBucketKey(request));
    }

    /** The one place a JSON 429 of this filter comes from: every refusal is recorded here (phase 794 D1). */
    private void applyRateLimit(HttpServletRequest request,
                                HttpServletResponse response,
                                FilterChain filterChain,
                                RateLimitName limit,
                                LoadingCache<String, Bucket> cache,
                                int retryAfterSeconds,
                                long tokens,
                                String bucketKey) throws ServletException, IOException {
        Bucket bucket = cache.get(bucketKey);

        // Retry-After is the bucket's REAL time-to-refill for the requested tokens (rounded up,
        // minimum 1 s), not the window length: a bucket that refills in 20 s must not tell the
        // client to wait the full window. retryAfterSeconds is only a defensive fallback.
        ConsumptionProbe probe = bucket.tryConsumeAndReturnRemaining(tokens);
        if (probe.isConsumed()) {
            filterChain.doFilter(request, response);
            return;
        }
        rateLimitRefusals.record(limit, bucketKey);
        writeTooManyRequests(response, computeRetryAfterSeconds(probe, retryAfterSeconds));
    }

    /** Per-IP limit whose 429 is the HTML page (phase 414 moderation-action routes). */
    private void applyHtmlRateLimit(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain,
                                    RateLimitName limit,
                                    LoadingCache<String, Bucket> cache) throws ServletException, IOException {
        String bucketKey = resolveBucketKey(request);
        ConsumptionProbe probe = cache.get(bucketKey).tryConsumeAndReturnRemaining(1L);
        if (probe.isConsumed()) {
            filterChain.doFilter(request, response);
            return;
        }
        rateLimitRefusals.record(limit, bucketKey);
        response.setStatus(429);
        response.setContentType("text/html;charset=UTF-8");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Robots-Tag", "noindex, nofollow");
        // The 429 page has no form, so no-referrer cannot break a same-origin POST here (unlike the confirm page).
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; "
                + "frame-ancestors 'none'; base-uri 'none'");
        response.setHeader("Retry-After",
                String.valueOf(computeRetryAfterSeconds(probe, MODERATION_ACTION_RETRY_AFTER_SECONDS)));
        response.setContentLength(TOO_MANY_REQUESTS_HTML.length);
        response.getOutputStream().write(TOO_MANY_REQUESTS_HTML);
    }

    public static int computeRetryAfterSeconds(ConsumptionProbe probe, int fallbackSeconds) {
        long nanos = probe.getNanosToWaitForRefill();
        // Bucket4j reports Long.MAX_VALUE for "never refills"; guard before any arithmetic (overflow).
        if (nanos <= 0 || nanos == Long.MAX_VALUE) {
            return fallbackSeconds;
        }
        long seconds = nanos / 1_000_000_000L + (nanos % 1_000_000_000L == 0 ? 0 : 1);
        long cap = Math.max(fallbackSeconds, 86_400L);
        return (int) Math.min(Math.max(seconds, 1L), cap);
    }

    public static void writeTooManyRequests(HttpServletResponse response, int retryAfterSeconds)
            throws IOException {
        response.setStatus(429);
        response.setContentType("application/json");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Retry-After", String.valueOf(retryAfterSeconds));
        response.setContentLength(TOO_MANY_REQUESTS_BODY.length);
        response.getOutputStream().write(TOO_MANY_REQUESTS_BODY);
    }

    /**
     * The per-IP bucket key: the resolved client IP (an IPv6 client per /64, {@link ClientIpResolver#prefixKey}),
     * clamped to the max IPv6 length (45 chars) before that so a socket address can never make an oversized key. Also
     * the key handed to BookingRateLimitFilter via {@link #CATALOGUE_BROWSE_DEFERRED_IP_KEY_ATTRIBUTE},
     * so both filters charge the identical per-IP bucket entry.
     */
    private String resolveBucketKey(HttpServletRequest request) {
        String ip = resolveClientIp(request);
        return ClientIpResolver.prefixKey(ip.length() > 45 ? request.getRemoteAddr() : ip);
    }

    /**
     * Bucket key for the booking-page info reads. With the website-Worker feature on, a request carrying a
     * matching {@value #WORKER_KEY_HEADER} (constant-time compare) is keyed on the visitor IP in
     * {@value #CLIENT_IP_HEADER} (phase 401) or, failing that, {@value #CF_CONNECTING_IP_HEADER}, so the Worker's single egress IP does not pool every visitor into one
     * bucket. Anything else — feature off, no header, wrong key, missing or non-IP-literal
     * CF-Connecting-IP — falls back to {@link #resolveBucketKey} exactly as before.
     */
    private String resolveGuestInfoBucketKey(HttpServletRequest request) {
        if (bookingInfoWorkerKey == null) {
            return resolveBucketKey(request);
        }
        String supplied = request.getHeader(WORKER_KEY_HEADER);
        if (supplied == null || !ConstantTimeSecrets.matches(supplied, bookingInfoWorkerKey)) {
            return resolveBucketKey(request);
        }
        String visitorKey = visitorIpBucketKey(request.getHeader(CLIENT_IP_HEADER));
        if (visitorKey == null) {
            visitorKey = visitorIpBucketKey(request.getHeader(CF_CONNECTING_IP_HEADER));
        }
        return visitorKey != null ? visitorKey : resolveBucketKey(request);
    }

    /** Delegates to {@link ClientIpResolver#visitorIpBucketKey} (moved there, B10). */
    static String visitorIpBucketKey(String value) {
        return ClientIpResolver.visitorIpBucketKey(value);
    }

    /** Delegates to {@link ClientIpResolver#parseIpLiteral} (moved there, B10). */
    static InetAddress parseIpLiteral(String value) {
        return ClientIpResolver.parseIpLiteral(value);
    }

    private String resolveClientIp(HttpServletRequest request) {
        return clientIpResolver.resolve(request);
    }
}
