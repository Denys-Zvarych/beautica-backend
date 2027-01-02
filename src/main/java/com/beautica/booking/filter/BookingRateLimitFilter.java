package com.beautica.booking.filter;

import com.beautica.auth.Role;
import com.beautica.auth.filter.AuthRateLimitFilter;
import com.beautica.auth.filter.RateLimitName;
import com.beautica.auth.filter.RateLimitRefusals;
import com.beautica.auth.filter.ClientIpResolver;
import com.beautica.common.ApiResponse;
import tools.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.LoadingCache;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpMethod;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

import java.io.IOException;
import java.util.UUID;

/**
 * Per-authenticated-user rate limit on the booking write endpoints that either take a real row
 * lock (the per-client advisory lock, or — since track 27.x's multi-service visit family — a
 * {@code SELECT ... FOR UPDATE} on the {@code appointments} header) or dispatch a note into a
 * client-facing notification channel: {@code POST /api/v1/bookings}, {@code POST
 * /api/v1/appointments} (BE-3 multi-service visit create), {@code POST
 * /api/v1/masters/&#123;masterId&#125;/bookings} (Phase 22.4 staff walk-in create), {@code PATCH
 * /api/v1/bookings/{bookingId}/{reschedule,cancel}}, {@code PATCH
 * /api/v1/bookings/{bookingId}/decline}, the per-service {@code PATCH
 * /api/v1/appointments/{appointmentId}/services/{bookingId}/{decline,reschedule,cancel,complete}}
 * family (phase 475 removed the whole-visit {@code /appointments/{appointmentId}/&lt;verb&gt;} routes and
 * every {@code /not-complete} route, and their matchers with them) — and {@code PUT
 * /api/v1/masters/{masterId}/overrides/{date}} (the schedule-override write, which can bulk-decline
 * every conflicting booking on a date). These map to FOUR independent buckets with different
 * capacities, because they close different threat models:
 *
 * <ul>
 *   <li><b>{@code bookingWriteBuckets}:</b> create/appointment-create/reschedule
 *   (both paths), plus cancel (both paths) and per-service appointment-complete. All of these take a real row
 *   lock that can
 *   pin a Hikari connection under contention — either the per-client advisory lock
 *   ({@code BookingRepository.acquireClientAdvisoryLockWithTimeout}, salted by the CALLER'S OWN
 *   authenticated user id, so a single CLIENT account needs no IP diversity at all to serialize
 *   every one of its own requests on the identical lock) or, for every {@code /appointments/**}
 *   route in this bucket, the {@code appointments} header's {@code SELECT ... FOR UPDATE}
 *   ({@code AppointmentRepository.lockHeaderRegardlessOfStatus} /
 *   {@code lockHeaderIfConfirmed}) plus the 5-way {@code JOIN FETCH} item load that follows it.
 *   Without a per-user throttle, N concurrent requests from one account (N greater than Hikari's
 *   {@code maximum-pool-size: 10}) park connections on the lock wait until the pool is exhausted
 *   and the whole app 503s for every other tenant — the lock-contention DoS this bucket closes
 *   (paired with the bounded {@code lock_timeout} fused into every lock query above, the second,
 *   independent half of the same fix). {@code PATCH .../cancel} and {@code PATCH
 *   .../services/{bookingId}/complete} are ordinary, infrequent user actions (a client cancelling
 *   their own booking; a provider closing out a visit), so they share the generous
 *   create/reschedule budget rather than the tighter decline budget below — nothing about them is
 *   an abuse signal on its own, only the row lock they take is the concern.
 *   {@code PATCH /bookings/{bookingId}/complete} is deliberately NOT in this bucket (see the
 *   still-unthrottled-route test below): a single-booking complete touches only the
 *   {@code bookings} table, never {@code appointments}, so it carries none of the lock-contention
 *   risk above.</li>
 *   <li><b>{@code bookingDeclineBuckets}:</b> decline on both paths (the single-booking route and
 *   the PER-SERVICE {@code /appointments/{id}/services/{bookingId}/decline} variant). {@code decline}
 *   substitutes the calling provider's free-text note into a Beautica-branded SMS sent to a real,
 *   OTP-verified guest phone number ({@code NotificationService.buildGuestDeclineSms}, Phase
 *   25.7). A single compromised/malicious
 *   provider account could otherwise fire either endpoint against every booking (or every
 *   service line of every visit) they own back-to-back, mass-dispatching an attacker-controlled
 *   message to many real phone numbers in one burst (a smishing/SMS-bomb concern, NOT a
 *   connection-pool concern) — a separate, smaller bucket with its own {@code Retry-After} bounds
 *   that bursts independently of the create/reschedule/cancel budget. {@code complete} carries no
 *   free-text note field at all (see {@code AppointmentTransitionService#completeAppointmentItem}),
 *   so it is never grouped here.</li>
 *   <li><b>{@code scheduleOverrideWriteBuckets}:</b> {@code PUT
 *   /api/v1/masters/{masterId}/overrides/{date}} — its OWN bucket, not shared with either bucket
 *   above (2026-07-26 product decision reversal, D6). This route used to share
 *   {@code bookingDeclineBuckets} (plus an additional proportional per-conflict charge) because an
 *   override write could fan a provider-authored note out to guest phones as SMS, exactly like
 *   {@code decline}. That vector no longer exists: an override-driven decline carries no note and
 *   dispatches no notification at all — see {@code ScheduleOverrideConflictService}'s and
 *   {@code ScheduleOverrideRequest}'s javadoc. What remains is an ordinary destructive-bulk-write
 *   concern (each request can mass-decline up to
 *   {@code ScheduleOverrideConflictService.MAX_CONFLICTS_PER_WRITE} bookings) with its OWN fan-out
 *   pattern — the mobile client expands a multi-day save into one PUT per date, so a legitimate
 *   month-long vacation is realistically ~31 consecutive requests from one actor — which neither
 *   sibling bucket was sized for. See {@code RateLimitConfig#scheduleOverrideWriteCapacity}'s
 *   javadoc for the exact capacity and its justification.</li>
 *   <li><b>{@code staffBookingSmsBuckets}:</b> {@code POST
 *   /api/v1/masters/&#123;masterId&#125;/bookings} — the Phase 22.4 staff walk-in create, moved off
 *   {@code bookingWriteBuckets} in Phase 22.7 (SEC MEDIUM, 2026-08-18). Two threat models overlap on
 *   this one route and the tighter budget covers both: it takes the PER-MASTER advisory lock
 *   ({@code BookingSlotLockGuard.lockMasterAndAssertFree}), keyed on the TARGET master rather than
 *   the caller, so an unthrottled staff token degrades availability for every real CLIENT booking
 *   that master; AND since 22.7 every success dispatches a Beautica-branded SMS to a staff-TYPED
 *   number that never consented (no provider text in it since phase 693). The second
 *   is a strictly worse smishing surface than {@code bookingDeclineBuckets}' — decline at least
 *   targets an already-OTP-verified guest — so it gets the same 10/60s shape, which being 3x tighter
 *   than the create budget it left also still bounds the lock contention. Per-ACTOR only; the
 *   per-RECIPIENT half lives in {@code StaffBookingService#assertWalkInSmsBudgetForPhone}, because
 *   no per-actor bucket can bound an attacker holding several staff accounts.</li>
 *   <li><b>{@code selfDeleteBuckets}:</b> {@code DELETE /api/v1/users/me} — the CLIENT
 *   self-deletion endpoint (Phase 300, perf finding 2, 2026-09 audit). NOT a booking route,
 *   but throttled through this filter rather than a second, parallel per-user mechanism —
 *   see {@code USERS_ME_PATH}'s own javadoc. Bounds a token-holder retrying the hard-delete
 *   cascade, which opens a real row lock on the caller's OWN {@code users} row for up to
 *   30s per attempt; a legitimate CLIENT self-deletes once, so the budget is small and
 *   hourly rather than shaped like the other, more frequent booking-write buckets above.</li>
 *   <li><b>{@code portfolioUploadUserBuckets}:</b> portfolio add/delete (POST/DELETE
 *   {@code /api/v1/media/portfolio[/{id}]} and {@code /api/v1/salons/{salonId}/portfolio[/{id}]}), phase 618
 *   (MED-52): 45 burst per user id, greedy refill one per 20 s; the per-IP backstop is in
 *   {@code AuthRateLimitFilter}. 429 body/headers come from that filter's shared writer (MED-53).</li>
 *   <li><b>{@code clientNoteWriteBuckets}:</b> the four client-note writes (text PUT, note DELETE, photo POST, photo DELETE under {@code /api/v1/bookings/{id}/client-note}),
 *   phase 622 (D12): 30 burst per user id, greedy refill over 15 minutes (one per 30 s); the per-IP backstop is the
 *   portfolio one in {@code AuthRateLimitFilter}. Same 429 writer as the portfolio bucket.</li>
 *   <li><b>{@code identityWriteUserBuckets}:</b> the identity link / unlink POSTs under
 *   {@code /api/v1/users/me/identities/} (B673, D8): 10 per 15 min per (user id, client network /64) (S1, S5); there is no per-IP twin. Same 429 writer as the portfolio bucket.</li>
 *   <li><b>{@code catalogueBrowsePrincipalBuckets}:</b> the {@code permitAll} catalogue-browse and
 *   public-profile GETs ({@code /salons/{id}}, {@code /salons/{id}/masters},
 *   {@code /salons/{id}/services}, {@code /masters/{id}}, {@code /masters/by-salon/{id}},
 *   {@code /masters/{id}/services}) when — and only when — they carry a {@code Bearer} token and
 *   {@code AuthRateLimitFilter} therefore deferred them here (B8 regression fix, 2026-10-05). An
 *   authenticated caller is charged on the per-IP ceiling {@code catalogueBrowseAuthenticatedIpBuckets}
 *   and then per principal; a token that did not authenticate falls back to the anonymous per-IP
 *   {@code catalogueBrowseBuckets} only. See
 *   {@code applyDeferredCatalogueBrowseLimit}.</li>
 * </ul>
 *
 * <p>Phase 772 (D23): the three {@code /api/v1/users/me/telegram} calls have one bucket each.
 *
 * <p><b>Why user-keyed, unlike every bucket in {@link com.beautica.auth.filter.AuthRateLimitFilter}:</b>
 * that filter is IP-keyed because it runs BEFORE {@code JwtAuthenticationFilter} on mostly
 * {@code permitAll} surfaces, so no principal is available yet. Every endpoint this filter covers
 * requires authentication, so keying by the caller's own user id is both available and the
 * correct scope for each threat model above.
 *
 * <p><b>Must run AFTER {@code JwtAuthenticationFilter}</b> — see
 * {@code SecurityConfig#securityFilterChain}'s {@code addFilterAfter} — so
 * {@link Authentication#getDetails()} (the JWT subject / user id, set by
 * {@code JwtAuthenticationFilter}) is already populated by the time this filter runs. An
 * unauthenticated request (no principal, or a non-UUID details value — see Anti-Bug §B, never
 * a raw cast) is passed through untouched: this filter has no user id to key a bucket on, and
 * the downstream {@code anyRequest().authenticated()} rule / controller
 * {@code @PreAuthorize} rejects it with 401/403 regardless.
 *
 * <p><b>Deliberately NOT a {@code @Component}</b> — it is declared as an explicit {@code @Bean} in
 * {@code RateLimitConfig#bookingRateLimitFilter}, right next to the {@link LoadingCache} buckets
 * it consumes. {@code @WebMvcTest} includes {@link jakarta.servlet.Filter} in
 * its component-scan type filter, so a {@code @Component} filter is auto-detected by EVERY narrow
 * slice, while the {@code @Configuration} that supplies its buckets ({@code RateLimitConfig}) is
 * not — which is exactly how this filter broke unrelated slices ({@code InternalApiKeyFilterTest},
 * {@code InternalCategoryControllerTest}) with
 * {@code No qualifying bean of type LoadingCache<String, Bucket>}. Declaring the filter and its
 * buckets in ONE non-scanned {@code @Configuration} makes them all-or-nothing: the full application
 * context loads both (production rate limit fully active, unchanged), and a slice loads neither
 * (context refreshes cleanly). No slice can be broken by this filter merely existing, and no
 * per-test mock or import is required.
 */
public class BookingRateLimitFilter extends OncePerRequestFilter {

    private static final String BOOKINGS_PATH = "/api/v1/bookings";
    private static final String BOOKINGS_PATH_PREFIX = "/api/v1/bookings/";
    /**
     * {@code DELETE /api/v1/users/me} — the CLIENT self-deletion endpoint (Phase 300, perf finding
     * 2, 2026-09 audit — MEDIUM, raised independently by both security and perf). Not a booking
     * route at all, but throttled here anyway rather than through a second, parallel per-user
     * filter: this class is the ONLY per-authenticated-user Bucket4j mechanism in the app (see the
     * class Javadoc's "why user-keyed" note), and {@code JwtAuthenticationFilter} has already run by
     * the time this filter sees the request, so the principal is available exactly as it is for
     * every other route below. A legitimate CLIENT self-deletes once; the tight
     * {@code selfDeleteBuckets} budget exists only to bound a token-holder retrying (or scripting)
     * the irreversible hard-delete cascade, which opens a real {@code PESSIMISTIC_WRITE} row lock on
     * the caller's own {@code users} row for up to the 30s transaction timeout on every attempt.
     */
    private static final String USERS_ME_PATH = "/api/v1/users/me";
    /** Phase 772 (D23): the app's Telegram switch, matched by exact path and method; three own buckets. */
    private static final String ACCOUNT_TELEGRAM_PATH = "/api/v1/users/me/telegram";
    private static final String ACCOUNT_TELEGRAM_LINK_PATH = ACCOUNT_TELEGRAM_PATH + "/link-token";
    private static final int ACCOUNT_TELEGRAM_WRITE_RETRY_AFTER_SECONDS = 600;
    private static final int ACCOUNT_TELEGRAM_READ_RETRY_AFTER_SECONDS = 60;
    /** BE-3: the multi-service single-visit create endpoint, throttled on the create/reschedule budget. */
    private static final String APPOINTMENTS_PATH = "/api/v1/appointments";
    /** Prefix for the whole {@code /appointments/{id}/*} PATCH mutation family — see class Javadoc. */
    private static final String APPOINTMENTS_PATH_PREFIX = "/api/v1/appointments/";
    /**
     * Prefix shared by the TWO routes this filter covers under {@code /masters/}: the {@code PUT
     * .../overrides/{date}} schedule-override write (security audit finding 5) and the {@code POST
     * .../bookings} staff walk-in create (Phase 22.4). {@code GET .../overrides} (list) and
     * {@code POST .../overrides/conflicts} (read-only preview) never decline anything and are
     * deliberately left unmatched by {@link #selectRoute}'s method/suffix checks below.
     */
    private static final String MASTERS_PATH_PREFIX = "/api/v1/masters/";
    private static final String OVERRIDES_SEGMENT = "/overrides/";
    private static final String WEEKLY_SCHEDULES_SEGMENT = "/weekly-schedules";
    /** B561: {@code /masters/{masterId}/extra-hours/{date}} — the extras PUT/DELETE share the override write budget. */
    private static final String EXTRA_HOURS_SEGMENT = "/extra-hours/";
    private static final String TIME_BLOCKS_SEGMENT = "/time-blocks";
    private static final String EXTRA_HOURS_ADD_SUFFIX = "/add";
    /**
     * Suffix of {@code POST /api/v1/masters/&#123;masterId&#125;/bookings} — Phase 22.4's staff
     * walk-in create, throttled on the create/reschedule budget. Matched as
     * {@code startsWith(MASTERS_PATH_PREFIX) && endsWith(BOOKINGS_SUFFIX)} rather than by segment
     * count, consistent with every other route in {@link #selectRoute}.
     *
     * <p><b>Any future sub-path under {@code /masters/&#123;masterId&#125;/bookings} needs its own
     * route entry in {@link #selectRoute}</b> — this suffix match ends at {@code "/bookings"}, so a
     * hypothetical {@code POST .../bookings/bulk} (no such route exists today) would be silently
     * unbucketed rather than inheriting this one.
     */
    private static final String BOOKINGS_SUFFIX = "/bookings";
    /**
     * Prefix/suffix pair of {@code GET /api/v1/salons/&#123;salonId&#125;/masters/&#123;masterId&#125;/services}
     * — Phase 309/310's AUTHENTICATED salon-management read (cycle-2 audit, B8).
     *
     * <p><b>Why a read, and why here.</b> Cycle 1 gave this route its first bucket by matching it
     * in {@code AuthRateLimitFilter} against {@code catalogueBrowseBuckets} — an ANONYMOUS per-IP
     * bucket shared with the two {@code permitAll} catalogue GETs. Under carrier-grade NAT (the
     * norm on Ukrainian mobile networks) the aggregate anonymous browse traffic from one egress IP
     * can exhaust that 60/min budget and 429 a salon owner's management UI sharing the same IP.
     * The route is authenticated, so the correct key is the PRINCIPAL, not the IP — and
     * {@code AuthRateLimitFilter} runs BEFORE {@code JwtAuthenticationFilter}, so no principal
     * exists there. This filter runs after it, and is the app's only per-authenticated-user
     * Bucket4j mechanism, exactly as for {@link #USERS_ME_PATH}.
     *
     * <p>Matched by prefix + suffix + a middle segment of {@code {salonId}/masters/{masterId}}, so
     * it can never swallow the sibling public read {@code GET /api/v1/salons/{salonId}/services}
     * (which keeps its IP bucket in {@code AuthRateLimitFilter}).
     */
    private static final String SALON_MASTER_SERVICES_PREFIX = "/api/v1/salons/";
    private static final String SALON_MASTER_SERVICES_SUFFIX = "/services";
    /**
     * The three EXPENSIVE authenticated reads behind the mobile salon «Записи» / «Архів» board
     * (the unthrottled salon-board reads finding, backend-security 2026-09-20). All are keyed on
     * the PRINCIPAL from one shared per-user budget — see
     * {@code RateLimitConfig#salonBoardReadCapacity} for why they are a bucket of their own rather
     * than folded into {@code catalogueBrowseBuckets} (per-IP, shared with anonymous reads, and
     * evaluated in a filter that runs before authentication) or into
     * {@link #SALON_MASTER_SERVICES_PREFIX}'s bucket (a different screen's budget).
     *
     * <p>{@code /api/v1/salons/&#123;salonId&#125;/masters/effective-schedule} is matched by the
     * SAME prefix as the salon-master-services read above and a literal final pair of segments, so
     * the two cannot collide: that one ends {@code /masters/&#123;masterId&#125;/services}, this one
     * ends {@code /masters/effective-schedule}. Neither can swallow the {@code permitAll}
     * {@code /api/v1/salons/&#123;salonId&#125;/services} catalogue read, which keeps its per-IP
     * bucket in {@code AuthRateLimitFilter}.
     *
     * <p>The two booking routes are matched under {@link #SALON_BOOKINGS_PREFIX}
     * ({@code /api/v1/bookings/salon/}) by segment COUNT, never by {@code startsWith} alone:
     * {@code &#123;salonId&#125;} is the list, {@code &#123;salonId&#125;/booked-days} the dots.
     * A deeper path is deliberately left unmatched so a future sub-route is unbucketed and loud
     * rather than silently inheriting this budget — the same discipline {@link #BOOKINGS_SUFFIX}
     * documents.
     */
    private static final String SALON_MASTERS_EFFECTIVE_SCHEDULE_SUFFIX = "/masters/effective-schedule";
    private static final String SALON_BOOKINGS_PREFIX = "/api/v1/bookings/salon/";
    private static final String BOOKED_DAYS_SEGMENT = "booked-days";
    /** Phase 357: the «Архів» badge count — {@code /bookings/me/pending-actions/count} and {@code /bookings/salon/{id}/pending-actions/count}. */
    private static final String PENDING_ACTIONS_ME_PATH = "/api/v1/bookings/me/pending-actions/count";
    private static final java.util.regex.Pattern SALON_ID_SHAPE = java.util.regex.Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final String PENDING_ACTIONS_SEGMENT = "pending-actions";
    private static final String COUNT_SEGMENT = "count";
    private static final String RESCHEDULE_SUFFIX = "/reschedule";
    private static final String CANCEL_SUFFIX = "/cancel";
    private static final String COMPLETE_SUFFIX = "/complete";
    private static final String DECLINE_SUFFIX = "/decline";
    /** Every remaining appointment PATCH route is per-service: {@code /{appointmentId}/services/{bookingId}/&lt;verb&gt;}. */
    private static final String SERVICES_SEGMENT = "/services/";

    /**
     * Base path covering all FOUR in-app notification feed endpoints (phase 334): {@code GET
     * /api/v1/notifications}, {@code GET /api/v1/notifications/unread-count}, {@code PATCH
     * /api/v1/notifications/&#123;id&#125;/read}, {@code PATCH /api/v1/notifications/read-all} —
     * every method on this path shares ONE bucket, per the phase-334 doc. Matched by exact
     * equality OR a {@code "/"}-bounded prefix ({@link #isNotificationsPath}), never by a bare
     * {@code startsWith}, so a hypothetical future {@code /api/v1/notifications-legacy} route
     * could never be silently swallowed into this budget.
     */
    private static final String NOTIFICATIONS_PATH = "/api/v1/notifications";
    private static final String NOTIFICATIONS_PATH_PREFIX = NOTIFICATIONS_PATH + "/";

    /**
     * B507/B508/B526 — the twelve provider client reads ({@code GET /api/v1/salons/&#123;salonId&#125;/clients/**}
     * and {@code GET /api/v1/masters/me/clients/**}: list, card, visits, ratings, user and guest variants) share ONE
     * per-user bucket ({@code RateLimitConfig#providerClientReadCapacity}). Each is an aggregate over the provider's
     * whole booking history, so an unthrottled loop is a cheap DB-load lever. Matched as {@code /clients} exactly or a
     * {@code "/"}-bounded prefix beneath it, so a sibling route can never be swallowed into this budget.
     */
    private static final String SALONS_PATH_PREFIX = "/api/v1/salons/";
    private static final String MASTERS_ME_CLIENTS_PATH = "/api/v1/masters/me/clients";
    private static final String CLIENTS_SEGMENT = "clients";

    // Resolves the DECODED + NORMALIZED request path for rule matching (see resolveMatchPath).
    // urlDecode + removeSemicolonContent are UrlPathHelper defaults; set explicitly so the
    // security-critical decode step is self-documenting and cannot be silently disabled by a
    // future default change. Stateless after construction and thread-safe for the read-only
    // getPathWithinApplication call, so a single shared static instance is correct.
    // Identical to AuthRateLimitFilter#MATCH_PATH_HELPER — deliberately duplicated rather than
    // hoisted to a shared util so each filter's security-critical matching input is visible at
    // the site that depends on it; the two are named identically so they read as one pattern.
    private static final UrlPathHelper MATCH_PATH_HELPER = createMatchPathHelper();

    private static UrlPathHelper createMatchPathHelper() {
        UrlPathHelper helper = new UrlPathHelper();
        helper.setUrlDecode(true);
        helper.setRemoveSemicolonContent(true);
        return helper;
    }

    /** {@code Retry-After} for the create/reschedule bucket — matches its 10s refill window. */
    private static final int CREATE_RESCHEDULE_RETRY_AFTER_SECONDS = 10;

    /** {@code Retry-After} for the decline bucket — matches its 60s refill window. */
    private static final int DECLINE_RETRY_AFTER_SECONDS = 60;

    /**
     * {@code Retry-After} for the schedule-override-write bucket — matches its own 60s refill
     * window (see {@code RateLimitConfig#scheduleOverrideWriteBuckets}).
     */
    private static final int SCHEDULE_OVERRIDE_RETRY_AFTER_SECONDS = 60;

    /** {@code Retry-After} for the staff walk-in SMS-spend bucket — matches its 60s refill window. */
    private static final int STAFF_BOOKING_SMS_RETRY_AFTER_SECONDS = 60;

    /** {@code Retry-After} for the salon-master-services management read — matches its 60s window. */
    private static final int SALON_MASTER_SERVICES_READ_RETRY_AFTER_SECONDS = 60;

    /** {@code Retry-After} for the salon-board read bucket — matches its 60s refill window. */
    private static final int SALON_BOARD_READ_RETRY_AFTER_SECONDS = 60;

    /** {@code Retry-After} for the notification-feed bucket (phase 334) — matches its 60s window. */
    private static final int NOTIFICATION_FEED_RETRY_AFTER_SECONDS = 60;

    /** {@code Retry-After} for the provider client reads bucket — matches its 60s refill window. */
    private static final int PROVIDER_CLIENT_READ_RETRY_AFTER_SECONDS = 60;

    /** {@code Retry-After} for the wish-list reads bucket — matches its 60s refill window. */
    private static final int FAVORITES_READ_RETRY_AFTER_SECONDS = 60;

    /**
     * The wish-list reads, {@code GET /api/v1/favorites/**} (masters / salons / services) share ONE per-user bucket
     * ({@code RateLimitConfig#favoritesReadCapacity}): the services list runs the bookability gate over every
     * candidate master of every saved salon. Matched as {@code /favorites} exactly or a {@code "/"}-bounded prefix.
     */
    private static final String FAVORITES_PATH = "/api/v1/favorites";

    /**
     * {@code Retry-After} for the deferred catalogue-browse / public-profile reads (B8 regression
     * fix) — matches both the per-principal and the per-IP fallback bucket's 60s refill window,
     * and {@code AuthRateLimitFilter}'s own catalogue-browse {@code Retry-After}.
     */
    private static final int CATALOGUE_BROWSE_RETRY_AFTER_SECONDS = 60;

    /**
     * {@code Retry-After} for the CLIENT self-delete bucket — matches its 60-minute refill window
     * (see {@code RateLimitConfig#selfDeleteCapacity}'s javadoc for the sizing rationale).
     */
    private static final int SELF_DELETE_RETRY_AFTER_SECONDS = 3600;

    /** Phase 378 D10 — the booking-link mutation routes and their shared bucket's 1-hour Retry-After. */
    private static final String BOOKING_LINKS_MASTER_PATH = "/api/v1/booking-links/master";
    private static final String BOOKING_LINKS_MASTER_REGENERATE_PATH = BOOKING_LINKS_MASTER_PATH + "/regenerate";
    private static final String BOOKING_LINKS_SALONS_PREFIX = "/api/v1/booking-links/salons/";
    private static final String REGENERATE_SEGMENT = "regenerate";
    private static final int BOOKING_LINK_MUTATION_RETRY_AFTER_SECONDS = 3600;

    /** Defensive fallback only; the real Retry-After comes from the greedy bucket's probe (at most ~20 s). */
    private static final int PORTFOLIO_RETRY_AFTER_FALLBACK_SECONDS = 20;

    private final LoadingCache<String, Bucket> bookingWriteBuckets;
    private final LoadingCache<String, Bucket> bookingDeclineBuckets;
    private final LoadingCache<String, Bucket> scheduleOverrideWriteBuckets;
    private final LoadingCache<String, Bucket> staffBookingSmsBuckets;
    private final LoadingCache<String, Bucket> selfDeleteBuckets;
    private final LoadingCache<String, Bucket> salonMasterServicesReadBuckets;
    private final LoadingCache<String, Bucket> salonBoardReadBuckets;
    private final LoadingCache<String, Bucket> notificationFeedBuckets;
    private final LoadingCache<String, Bucket> catalogueBrowsePrincipalBuckets;
    private final LoadingCache<String, Bucket> catalogueBrowseBuckets;
    private final LoadingCache<String, Bucket> catalogueBrowseAuthenticatedIpBuckets;
    private final LoadingCache<String, Bucket> bookingLinkMutationBuckets;
    private final LoadingCache<String, Bucket> providerClientReadBuckets;
    private final LoadingCache<String, Bucket> favoritesReadBuckets;
    private final LoadingCache<String, Bucket> portfolioUploadUserBuckets;
    private final LoadingCache<String, Bucket> clientNoteWriteBuckets;
    private final LoadingCache<String, Bucket> identityWriteUserBuckets;
    private final LoadingCache<String, Bucket> accountTelegramLinkBuckets;
    private final LoadingCache<String, Bucket> accountTelegramSwitchOffBuckets;
    private final LoadingCache<String, Bucket> accountTelegramReadBuckets;
    private final ClientIpResolver clientIpResolver;
    private final ObjectMapper objectMapper;
    /** Phase 794 — {@code null} where no refusal is watched (the filter built alone). */
    private final RateLimitRefusals rateLimitRefusals;

    /** Without refusal recording. */
    public BookingRateLimitFilter(
            LoadingCache<String, Bucket> bookingWriteBuckets,
            LoadingCache<String, Bucket> bookingDeclineBuckets,
            LoadingCache<String, Bucket> scheduleOverrideWriteBuckets,
            LoadingCache<String, Bucket> staffBookingSmsBuckets,
            LoadingCache<String, Bucket> selfDeleteBuckets,
            LoadingCache<String, Bucket> salonMasterServicesReadBuckets,
            LoadingCache<String, Bucket> salonBoardReadBuckets,
            LoadingCache<String, Bucket> notificationFeedBuckets,
            LoadingCache<String, Bucket> catalogueBrowsePrincipalBuckets,
            LoadingCache<String, Bucket> catalogueBrowseBuckets,
            LoadingCache<String, Bucket> catalogueBrowseAuthenticatedIpBuckets,
            LoadingCache<String, Bucket> bookingLinkMutationBuckets,
            LoadingCache<String, Bucket> providerClientReadBuckets,
            LoadingCache<String, Bucket> favoritesReadBuckets,
            LoadingCache<String, Bucket> portfolioUploadUserBuckets,
            LoadingCache<String, Bucket> clientNoteWriteBuckets,
            LoadingCache<String, Bucket> identityWriteUserBuckets,
            LoadingCache<String, Bucket> accountTelegramLinkBuckets,
            LoadingCache<String, Bucket> accountTelegramSwitchOffBuckets,
            LoadingCache<String, Bucket> accountTelegramReadBuckets,
            ClientIpResolver clientIpResolver,
            ObjectMapper objectMapper) {
        this(bookingWriteBuckets, bookingDeclineBuckets, scheduleOverrideWriteBuckets, staffBookingSmsBuckets,
                selfDeleteBuckets, salonMasterServicesReadBuckets, salonBoardReadBuckets, notificationFeedBuckets,
                catalogueBrowsePrincipalBuckets, catalogueBrowseBuckets, catalogueBrowseAuthenticatedIpBuckets,
                bookingLinkMutationBuckets, providerClientReadBuckets, favoritesReadBuckets,
                portfolioUploadUserBuckets, clientNoteWriteBuckets, identityWriteUserBuckets,
                accountTelegramLinkBuckets, accountTelegramSwitchOffBuckets, accountTelegramReadBuckets,
                clientIpResolver, objectMapper, null);
    }

    public BookingRateLimitFilter(
            LoadingCache<String, Bucket> bookingWriteBuckets,
            LoadingCache<String, Bucket> bookingDeclineBuckets,
            LoadingCache<String, Bucket> scheduleOverrideWriteBuckets,
            LoadingCache<String, Bucket> staffBookingSmsBuckets,
            LoadingCache<String, Bucket> selfDeleteBuckets,
            LoadingCache<String, Bucket> salonMasterServicesReadBuckets,
            LoadingCache<String, Bucket> salonBoardReadBuckets,
            LoadingCache<String, Bucket> notificationFeedBuckets,
            LoadingCache<String, Bucket> catalogueBrowsePrincipalBuckets,
            LoadingCache<String, Bucket> catalogueBrowseBuckets,
            LoadingCache<String, Bucket> catalogueBrowseAuthenticatedIpBuckets,
            LoadingCache<String, Bucket> bookingLinkMutationBuckets,
            LoadingCache<String, Bucket> providerClientReadBuckets,
            LoadingCache<String, Bucket> favoritesReadBuckets,
            LoadingCache<String, Bucket> portfolioUploadUserBuckets,
            LoadingCache<String, Bucket> clientNoteWriteBuckets,
            LoadingCache<String, Bucket> identityWriteUserBuckets,
            LoadingCache<String, Bucket> accountTelegramLinkBuckets,
            LoadingCache<String, Bucket> accountTelegramSwitchOffBuckets,
            LoadingCache<String, Bucket> accountTelegramReadBuckets,
            ClientIpResolver clientIpResolver,
            ObjectMapper objectMapper,
            RateLimitRefusals rateLimitRefusals) {
        this.rateLimitRefusals = rateLimitRefusals;
        this.identityWriteUserBuckets = identityWriteUserBuckets;
        this.accountTelegramLinkBuckets = accountTelegramLinkBuckets;
        this.accountTelegramSwitchOffBuckets = accountTelegramSwitchOffBuckets;
        this.accountTelegramReadBuckets = accountTelegramReadBuckets;
        this.clientIpResolver = clientIpResolver;
        this.portfolioUploadUserBuckets = portfolioUploadUserBuckets;
        this.clientNoteWriteBuckets = clientNoteWriteBuckets;
        this.bookingWriteBuckets = bookingWriteBuckets;
        this.bookingDeclineBuckets = bookingDeclineBuckets;
        this.scheduleOverrideWriteBuckets = scheduleOverrideWriteBuckets;
        this.staffBookingSmsBuckets = staffBookingSmsBuckets;
        this.selfDeleteBuckets = selfDeleteBuckets;
        this.salonMasterServicesReadBuckets = salonMasterServicesReadBuckets;
        this.salonBoardReadBuckets = salonBoardReadBuckets;
        this.notificationFeedBuckets = notificationFeedBuckets;
        this.catalogueBrowsePrincipalBuckets = catalogueBrowsePrincipalBuckets;
        this.catalogueBrowseBuckets = catalogueBrowseBuckets;
        this.catalogueBrowseAuthenticatedIpBuckets = catalogueBrowseAuthenticatedIpBuckets;
        this.bookingLinkMutationBuckets = bookingLinkMutationBuckets;
        this.providerClientReadBuckets = providerClientReadBuckets;
        this.favoritesReadBuckets = favoritesReadBuckets;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if (request.getAttribute(AuthRateLimitFilter.CATALOGUE_BROWSE_DEFERRED_IP_KEY_ATTRIBUTE)
                instanceof String deferredIpKey) {
            applyDeferredCatalogueBrowseLimit(request, response, filterChain, deferredIpKey);
            return;
        }
        if (isPortfolioWrite(request)) {
            applyGreedyUserLimit(
                    RateLimitName.PORTFOLIO_UPLOAD_USER, portfolioUploadUserBuckets, request, response, filterChain);
            return;
        }
        if (isClientNoteWrite(request)) {
            applyClientNoteWriteLimit(request, response, filterChain);
            return;
        }
        if (AuthRateLimitFilter.isIdentityWrite(request.getMethod(), resolveMatchPath(request))) {
            // B673 (D8, S1, S5): the ONLY identity limit, post-JWT, keyed (account, network): a session holder on another
            // network cannot drain the owner's budget. No pre-JWT per-IP bucket exists, so unauthenticated POSTs never
            // count here.
            applyGreedyUserLimit(RateLimitName.IDENTITY_WRITE, identityWriteUserBuckets, request, response, filterChain,
                    identityBucketKey(request));
            return;
        }
        BucketRoute route = selectRoute(request);
        if (route == null) {
            filterChain.doFilter(request, response);
            return;
        }

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (!(auth != null && auth.getDetails() instanceof UUID userId)) {
            filterChain.doFilter(request, response);
            return;
        }

        Bucket bucket = route.buckets().get(userId.toString());
        if (bucket.tryConsume(1)) {
            filterChain.doFilter(request, response);
        } else {
            refused(route.limit(), userId.toString());
            writeTooManyRequests(response, route.retryAfterSeconds());
        }
    }

    /** Phase 622 (D8, D12): the four client-note writes (text PUT, note DELETE, photo POST, photo DELETE). */
    private boolean isClientNoteWrite(HttpServletRequest request) {
        return AuthRateLimitFilter.isClientNoteWrite(request.getMethod(), resolveMatchPath(request));
    }

    /**
     * Phase 622 (D8, D10) / 624 (D1): the role gate runs BEFORE the 429, so only a role that may write a note
     * ({@code INDEPENDENT_MASTER}, {@code SALON_MASTER}, {@code SALON_OWNER}) is charged on the client-note bucket;
     * every other role passes through untouched to method security (403).
     */
    private void applyClientNoteWriteLimit(
            HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean noteWriter = auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> Role.INDEPENDENT_MASTER.springRole.equals(a.getAuthority())
                        || Role.SALON_MASTER.springRole.equals(a.getAuthority())
                        || Role.SALON_OWNER.springRole.equals(a.getAuthority()));
        if (!noteWriter) {
            filterChain.doFilter(request, response);
            return;
        }
        applyGreedyUserLimit(
                RateLimitName.CLIENT_NOTE_WRITE, clientNoteWriteBuckets, request, response, filterChain);
    }

    /** The caller's network: IPv6 /64 or IPv4, the same key the AUTH-08 login lockout uses. */
    private String identityBucketKey(HttpServletRequest request) {
        return ClientIpResolver.prefixKey(clientIpResolver.resolve(request));
    }

    private boolean isPortfolioWrite(HttpServletRequest request) {
        String method = request.getMethod();
        return (HttpMethod.POST.matches(method) || HttpMethod.DELETE.matches(method))
                && AuthRateLimitFilter.isPortfolioWritePath(resolveMatchPath(request));
    }

    /**
     * Phase 618 (MED-52) / 622 (D12): portfolio add/delete (and the client-note writes, on {@code clientNoteWriteBuckets}) charged on the caller's own {@code portfolioUploadUserBuckets}
     * entry (45 burst, greedy refill of one per 20 s). No principal -> pass through (security answers 401; the
     * per-IP backstop in {@code AuthRateLimitFilter} already counted the request). The 429 reuses
     * {@code AuthRateLimitFilter}'s writer and probe-based Retry-After so header and body match every other
     * media 429 (MED-53).
     */
    private void applyGreedyUserLimit(
            RateLimitName limit, LoadingCache<String, Bucket> buckets, HttpServletRequest request,
            HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        applyGreedyUserLimit(limit, buckets, request, response, filterChain, null);
    }

    /** {@code keySuffix} (nullable) narrows the bucket key to {@code <userId>:<keySuffix>}; null keeps {@code <userId>}. */
    private void applyGreedyUserLimit(
            RateLimitName limit, LoadingCache<String, Bucket> buckets, HttpServletRequest request,
            HttpServletResponse response, FilterChain filterChain, String keySuffix)
            throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (!(auth != null && auth.getDetails() instanceof UUID userId)) {
            filterChain.doFilter(request, response);
            return;
        }
        String key = keySuffix == null ? userId.toString() : userId + ":" + keySuffix;
        ConsumptionProbe probe = buckets.get(key).tryConsumeAndReturnRemaining(1L);
        if (probe.isConsumed()) {
            filterChain.doFilter(request, response);
        } else {
            refused(limit, key);
            AuthRateLimitFilter.writeTooManyRequests(
                    response, AuthRateLimitFilter.computeRetryAfterSeconds(probe, PORTFOLIO_RETRY_AFTER_FALLBACK_SECONDS));
        }
    }

    /**
     * Catalogue-browse / public-profile GETs that {@code AuthRateLimitFilter} DEFERRED because they
     * carried a {@code Bearer} token (B8 regression fix, 2026-10-05 — see
     * {@link AuthRateLimitFilter#CATALOGUE_BROWSE_DEFERRED_IP_KEY_ATTRIBUTE}). That filter already
     * did the path matching, so the attribute alone identifies the route here — no second matcher
     * to drift from the first.
     *
     * <ul>
     *   <li><b>Authenticated</b> (the JWT filter set a UUID principal): charged FIRST on the caller's
     *   own {@code catalogueBrowsePrincipalBuckets} entry, so anonymous browse traffic behind the same
     *   carrier-grade-NAT egress IP can never 429 an owner's management UI; THEN — only if the
     *   principal allowed it — on the per-IP ceiling {@code catalogueBrowseAuthenticatedIpBuckets}
     *   under the deferred IP key (re-audit 2026-10-05, LOW: bounds N accounts minted behind one IP).
     *   Principal-first matters: ceiling-first let ONE throttled account keep draining the shared
     *   ceiling after its own bucket was empty, 429ing every other signed-in user on that IP
     *   (follow-up LOW). When the ceiling then denies, the principal token just spent is REFUNDED
     *   ({@code Bucket#addTokens(1)}, capped at capacity): otherwise, on a saturated CGNAT IP a
     *   legitimate user stayed throttled on their own bucket for up to a minute after the ceiling
     *   refilled (follow-up INFO). The ceiling is charged
     *   HERE, post-JWT, and never in {@code AuthRateLimitFilter}: charged pre-JWT, a flood of junk
     *   {@code Bearer x} headers from a shared CGNAT IP drained it and 429'd every genuine
     *   signed-in user behind that IP (follow-up LOW).</li>
     *   <li><b>Not authenticated</b> (forged/expired/revoked token, refresh token as bearer, deleted
     *   account, …): charged on the ANONYMOUS per-IP {@code catalogueBrowseBuckets} under the IP key
     *   {@code AuthRateLimitFilter} resolved — exactly the charge it would have made itself, so a
     *   bogus bearer header buys no extra budget and never touches the authenticated ceiling.</li>
     * </ul>
     */
    private void applyDeferredCatalogueBrowseLimit(
            HttpServletRequest request, HttpServletResponse response, FilterChain filterChain,
            String deferredIpKey) throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean allowed;
        RateLimitName refusedBy = RateLimitName.CATALOGUE_BROWSE;
        String client = deferredIpKey;
        if (auth != null && auth.getDetails() instanceof UUID userId) {
            // Principal FIRST: a throttled account must not keep spending the shared per-IP ceiling
            // after its own bucket is empty (short-circuit leaves the ceiling untouched).
            client = userId.toString();
            Bucket principalBucket = catalogueBrowsePrincipalBuckets.get(client);
            if (!principalBucket.tryConsume(1)) {
                refusedBy = RateLimitName.CATALOGUE_BROWSE_USER;
                allowed = false;
            } else if (catalogueBrowseAuthenticatedIpBuckets.get(deferredIpKey).tryConsume(1)) {
                allowed = true;
            } else {
                // Ceiling denied AFTER the principal paid: refund it, so a saturated shared IP does
                // not keep a legitimate user throttled after the ceiling refills. addTokens caps at
                // capacity, so the refund can never over-credit.
                principalBucket.addTokens(1);
                refusedBy = RateLimitName.CATALOGUE_BROWSE_SIGNED_IN_IP;
                allowed = false;
            }
        } else {
            allowed = catalogueBrowseBuckets.get(deferredIpKey).tryConsume(1);
        }
        if (allowed) {
            filterChain.doFilter(request, response);
        } else {
            refused(refusedBy, client);
            writeTooManyRequests(response, CATALOGUE_BROWSE_RETRY_AFTER_SECONDS);
        }
    }

    private void refused(RateLimitName limit, String clientKey) {
        if (rateLimitRefusals != null) {
            rateLimitRefusals.record(limit, clientKey);
        }
    }

    /**
     * Resolves the path used for throttle-rule matching from the request's DECODED and
     * NORMALIZED path — mirroring how Spring MVC routes the request — instead of the raw,
     * percent-encoded, un-normalized {@link HttpServletRequest#getRequestURI()}. Ported verbatim
     * from {@code AuthRateLimitFilter#resolveMatchPath} (PR #95), which closed the identical
     * bypass on the auth buckets; see that method's javadoc for the full rationale.
     *
     * <p>The servlet container hands back {@code getRequestURI()} exactly as received: still
     * percent-encoded and not collapsed. Spring MVC, however, routes on the decoded/normalized
     * path, so matching a rule on the raw URI let a caller reach a throttled handler with an
     * equivalent spelling that skipped EVERY route in {@link #selectRoute} — e.g. {@code POST
     * /api/v1/masters/&#123;id&#125;/booking%73} (routes to {@code StaffBookingController}, but
     * {@code endsWith("/bookings")} is false, so no token is consumed), {@code PATCH
     * /api/v1/bookings/&#123;id&#125;/declin%65} (the SMS-spend budget from Phase 22.7), or
     * {@code PUT /api/v1/masters/&#123;id&#125;/override%73/&#123;date&#125;} (the bulk-decline
     * budget). {@code StrictHttpFirewall} does NOT reject these: {@code %73}/{@code %65} are
     * ordinary alphanumeric encodings, none of the trailing-slash / matrix-variable /
     * encoded-slash shapes the firewall actually blocks.
     *
     * <p>This filter runs after {@code JwtAuthenticationFilter} but still BEFORE the
     * {@code DispatcherServlet} parses and caches the request path, so
     * {@code ServletRequestPathUtils.getCachedPath(request)} is not yet populated here. We
     * therefore decode/normalize independently via {@link UrlPathHelper} (which percent-decodes
     * ONCE, strips {@code ;matrix} content, and collapses duplicate slashes) and then fold any
     * {@code .}/{@code ..} segments that survive decoding (e.g. {@code %2e%2e}) with
     * {@link StringUtils#cleanPath}. {@code cleanPath} performs no decoding, so there is no
     * double-decode (which would itself open a bypass), and unencoded paths pass through
     * byte-for-byte so every existing rule's spelling still matches.
     */
    private String resolveMatchPath(HttpServletRequest request) {
        return StringUtils.cleanPath(MATCH_PATH_HELPER.getPathWithinApplication(request));
    }

    /**
     * Maps a request to the bucket cache (and matching {@code Retry-After} value) it must be
     * throttled against, or {@code null} if this filter does not cover the request at all.
     *
     * <p>Matches on the DECODED + NORMALIZED path ({@link #resolveMatchPath}), never on the raw
     * {@code getRequestURI()} — see that method for the bypass this closes.
     */
    private BucketRoute selectRoute(HttpServletRequest request) {
        String path = resolveMatchPath(request);
        String method = request.getMethod();

        // DELETE /api/v1/users/me — the CLIENT self-deletion endpoint (Phase 300 perf finding 2).
        // See USERS_ME_PATH's javadoc for why this unrelated route lives in the booking filter.
        if (HttpMethod.DELETE.matches(method) && USERS_ME_PATH.equals(path)) {
            return new BucketRoute(RateLimitName.SELF_DELETE, selfDeleteBuckets, SELF_DELETE_RETRY_AFTER_SECONDS);
        }
        // Phase 772 D23 — the Telegram switch of the own account.
        if (ACCOUNT_TELEGRAM_PATH.equals(path)) {
            if (HttpMethod.DELETE.matches(method)) {
                return new BucketRoute(RateLimitName.ACCOUNT_TELEGRAM_SWITCH_OFF, accountTelegramSwitchOffBuckets, ACCOUNT_TELEGRAM_WRITE_RETRY_AFTER_SECONDS);
            }
            return isGetOrHead(method)
                    ? new BucketRoute(RateLimitName.ACCOUNT_TELEGRAM_READ, accountTelegramReadBuckets, ACCOUNT_TELEGRAM_READ_RETRY_AFTER_SECONDS) : null;
        }
        if (HttpMethod.POST.matches(method) && ACCOUNT_TELEGRAM_LINK_PATH.equals(path)) {
            return new BucketRoute(RateLimitName.ACCOUNT_TELEGRAM_LINK, accountTelegramLinkBuckets, ACCOUNT_TELEGRAM_WRITE_RETRY_AFTER_SECONDS);
        }
        // Phase 378 D10 — the four booking-link mutations share ONE per-user budget.
        if (isBookingLinkMutation(method, path)) {
            return new BucketRoute(RateLimitName.BOOKING_LINK, bookingLinkMutationBuckets, BOOKING_LINK_MUTATION_RETRY_AFTER_SECONDS);
        }
        // GET /api/v1/salons/{salonId}/masters/{masterId}/services — the authenticated management
        // read (cycle-2 audit, B8). See SALON_MASTER_SERVICES_PREFIX for why a GET is throttled
        // here on the PRINCIPAL rather than in AuthRateLimitFilter on the IP.
        if (isGetOrHead(method) && isSalonMasterServicesReadPath(path)) {
            return new BucketRoute(RateLimitName.SALON_MASTER_SERVICES_READ, salonMasterServicesReadBuckets, SALON_MASTER_SERVICES_READ_RETRY_AFTER_SECONDS);
        }
        // The three expensive authenticated salon-board reads (the unthrottled salon-board reads
        // finding, backend-security 2026-09-20). Evaluated
        // AFTER the salon-master-services branch above, which is the narrower match on the same
        // /api/v1/salons/ prefix; the two suffixes are disjoint, so the order is documentation of
        // intent rather than a correctness dependency.
        if (isGetOrHead(method) && isSalonBoardReadPath(path)) {
            return new BucketRoute(RateLimitName.SALON_BOARD_READ, salonBoardReadBuckets, SALON_BOARD_READ_RETRY_AFTER_SECONDS);
        }
        // All four in-app notification feed endpoints (phase 334) share ONE bucket regardless of
        // HTTP method — GET (list, unread-count) and PATCH (mark read, mark all read) alike.
        if (isNotificationsPath(path)) {
            return new BucketRoute(RateLimitName.NOTIFICATION_FEED, notificationFeedBuckets, NOTIFICATION_FEED_RETRY_AFTER_SECONDS);
        }
        // The twelve provider client reads (B507/B508/B526) share ONE per-user bucket.
        // Phase 622 audit-fix: the client-note block read (GET /bookings/{id}/client-note) runs the readable-notes
        // statement + presigns photo URLs, so it shares the same per-user budget as the client-list reads.
        if (isGetOrHead(method) && (isProviderClientReadPath(path) || AuthRateLimitFilter.isClientNoteBasePath(path))) {
            return new BucketRoute(RateLimitName.PROVIDER_CLIENT_READ, providerClientReadBuckets, PROVIDER_CLIENT_READ_RETRY_AFTER_SECONDS);
        }
        // The wish-list reads (GET only — toggling a favourite is two cheap statements and stays unthrottled).
        if (isGetOrHead(method) && isFavoritesPath(path)) {
            return new BucketRoute(RateLimitName.FAVORITES_READ, favoritesReadBuckets, FAVORITES_READ_RETRY_AFTER_SECONDS);
        }
        // POST /bookings (single-service create) and POST /appointments (BE-3 multi-service visit
        // create) share the bookingWriteBuckets budget: both take the per-client advisory lock, so a
        // visit create is one token on the same threat model as a single-service create.
        if (HttpMethod.POST.matches(method) && (BOOKINGS_PATH.equals(path) || APPOINTMENTS_PATH.equals(path))) {
            return new BucketRoute(RateLimitName.BOOKING_WRITE, bookingWriteBuckets, CREATE_RESCHEDULE_RETRY_AFTER_SECONDS);
        }
        // POST /masters/{masterId}/bookings (Phase 22.4 staff walk-in create) — its OWN
        // staffBookingSmsBuckets budget since Phase 22.7 made the route an SMS-SPEND path
        // (SEC MEDIUM, 2026-08-18). It used to share bookingWriteBuckets on the lock-contention
        // argument; that argument is still true and still covered, because the SMS budget (10/60s)
        // is 3x TIGHTER than the create budget (5/10s => 30/min) and therefore binds first on this
        // route. What the shared bucket did NOT cover is the money: 30 attacker-chosen, Beautica-
        // branded SMS per minute per account, aimed at numbers that never consented — a worse
        // surface than the decline path, which at least targets an OTP-verified guest and already
        // has its own tighter bucket. See RateLimitConfig#staffBookingSmsCapacity.
        if (HttpMethod.POST.matches(method) && path.startsWith(MASTERS_PATH_PREFIX)
                && path.endsWith(BOOKINGS_SUFFIX)) {
            return new BucketRoute(RateLimitName.STAFF_BOOKING_SMS, staffBookingSmsBuckets, STAFF_BOOKING_SMS_RETRY_AFTER_SECONDS);
        }
        // PUT /masters/{masterId}/overrides/{date} — its OWN bucket (2026-07-26 product decision
        // reversal, D6): an override-driven decline no longer carries a note or dispatches a
        // notification, so this route is throttled purely as a destructive bulk write, sized for its
        // own fan-out pattern (see class Javadoc's scheduleOverrideWriteBuckets bullet) rather than
        // sharing the SMS-driven decline budget.
        // DELETE .../overrides/{date} (phase 580) runs the same guarded bulk-decline write, so it shares the bucket;
        // POST .../overrides/conflicts is a read-only preview and stays unthrottled.
        if ((HttpMethod.PUT.matches(method) || HttpMethod.DELETE.matches(method))
                && path.startsWith(MASTERS_PATH_PREFIX) && path.contains(OVERRIDES_SEGMENT)) {
            return new BucketRoute(RateLimitName.SCHEDULE_WRITE, scheduleOverrideWriteBuckets, SCHEDULE_OVERRIDE_RETRY_AFTER_SECONDS);
        }
        // PUT/DELETE /masters/{masterId}/extra-hours/{date} and POST .../{date}/add (B561): the PUT/DELETE run the
        // same guarded bulk-decline write as the override, and every extras write takes the per-master advisory
        // lock, so all of them share the override write bucket. POST .../conflicts is a read-only preview that
        // takes no lock and declines nothing, so it stays unmatched.
        if (path.startsWith(MASTERS_PATH_PREFIX) && path.contains(EXTRA_HOURS_SEGMENT)
                && (HttpMethod.PUT.matches(method) || HttpMethod.DELETE.matches(method)
                || (HttpMethod.POST.matches(method) && path.endsWith(EXTRA_HOURS_ADD_SUFFIX)))) {
            return new BucketRoute(RateLimitName.SCHEDULE_WRITE, scheduleOverrideWriteBuckets, SCHEDULE_OVERRIDE_RETRY_AFTER_SECONDS);
        }
        // POST /masters/{masterId}/weekly-schedules and PUT .../weekly-schedules/{id} (B581): a template save now
        // deletes the overrides in its range under the per-master advisory lock, so it shares the override write
        // bucket. GET (list) stays unthrottled; DELETE takes no lock and is not routed.
        if ((HttpMethod.POST.matches(method) || HttpMethod.PUT.matches(method))
                && path.startsWith(MASTERS_PATH_PREFIX) && path.contains(WEEKLY_SCHEDULES_SEGMENT)) {
            return new BucketRoute(RateLimitName.SCHEDULE_WRITE, scheduleOverrideWriteBuckets, SCHEDULE_OVERRIDE_RETRY_AFTER_SECONDS);
        }
        // POST/PUT/DELETE /masters/{masterId}/time-blocks[/{id}] (phase 611): every note write takes the per-master
        // advisory lock and runs the held-booking overlap query, so it shares the override write bucket. GET stays free.
        if ((HttpMethod.POST.matches(method) || HttpMethod.PUT.matches(method) || HttpMethod.DELETE.matches(method))
                && path.startsWith(MASTERS_PATH_PREFIX)
                && (path.endsWith(TIME_BLOCKS_SEGMENT) || path.contains(TIME_BLOCKS_SEGMENT + "/"))) {
            return new BucketRoute(RateLimitName.SCHEDULE_WRITE, scheduleOverrideWriteBuckets, SCHEDULE_OVERRIDE_RETRY_AFTER_SECONDS);
        }
        if (!HttpMethod.PATCH.matches(method)) {
            return null;
        }
        if (path.startsWith(BOOKINGS_PATH_PREFIX)) {
            return selectBookingPatchRoute(path);
        }
        if (path.startsWith(APPOINTMENTS_PATH_PREFIX)) {
            return selectAppointmentPatchRoute(path);
        }
        return null;
    }

    /**
     * {@code PATCH /bookings/{bookingId}/*} routing. {@code /complete} is deliberately unmatched —
     * see the class Javadoc's {@code bookingWriteBuckets} bullet for why a single-booking complete
     * carries none of this filter's lock-contention concern.
     */
    private BucketRoute selectBookingPatchRoute(String path) {
        if (path.endsWith(RESCHEDULE_SUFFIX) || path.endsWith(CANCEL_SUFFIX)) {
            return new BucketRoute(RateLimitName.BOOKING_WRITE, bookingWriteBuckets, CREATE_RESCHEDULE_RETRY_AFTER_SECONDS);
        }
        if (path.endsWith(DECLINE_SUFFIX)) {
            return new BucketRoute(RateLimitName.BOOKING_DECLINE, bookingDeclineBuckets, DECLINE_RETRY_AFTER_SECONDS);
        }
        return null;
    }

    /**
     * {@code PATCH /appointments/{appointmentId}/services/{bookingId}/*} routing (SEC MEDIUM finding;
     * previously entirely unmatched by this filter). Phase 475 removed the whole-visit
     * {@code /{appointmentId}/&lt;verb&gt;} routes, so only the per-service shape (containing
     * {@link #SERVICES_SEGMENT}) is matched: per-service decline goes to the decline bucket (same
     * SMS/free-text-note threat model as the single-booking decline), per-service
     * reschedule/cancel/complete to the write bucket. {@code endsWith} keeps the suffix match
     * independent of the id segments.
     */
    private BucketRoute selectAppointmentPatchRoute(String path) {
        if (!path.contains(SERVICES_SEGMENT)) {
            return null;
        }
        if (path.endsWith(DECLINE_SUFFIX)) {
            return new BucketRoute(RateLimitName.BOOKING_DECLINE, bookingDeclineBuckets, DECLINE_RETRY_AFTER_SECONDS);
        }
        if (path.endsWith(RESCHEDULE_SUFFIX) || path.endsWith(CANCEL_SUFFIX) || path.endsWith(COMPLETE_SUFFIX)) {
            return new BucketRoute(RateLimitName.BOOKING_WRITE, bookingWriteBuckets, CREATE_RESCHEDULE_RETRY_AFTER_SECONDS);
        }
        return null;
    }

    /**
     * True only for {@code /api/v1/salons/&#123;salonId&#125;/masters/&#123;masterId&#125;/services}
     * — the exact complement, within the shared prefix/suffix pair, of the public
     * {@code /api/v1/salons/&#123;salonId&#125;/services} catalogue read that keeps its per-IP
     * bucket in {@code AuthRateLimitFilter#isSalonCatalogueServicesPath}. The middle segment must
     * be {@code &#123;salonId&#125;/masters/&#123;masterId&#125;}: two ids around the literal
     * {@code masters}, and nothing deeper.
     */
    private static boolean isSalonMasterServicesReadPath(String path) {
        if (!path.startsWith(SALON_MASTER_SERVICES_PREFIX)
                || !path.endsWith(SALON_MASTER_SERVICES_SUFFIX)) {
            return false;
        }
        String middle = path.substring(
                SALON_MASTER_SERVICES_PREFIX.length(),
                path.length() - SALON_MASTER_SERVICES_SUFFIX.length());
        String[] segments = middle.split("/", -1);
        return segments.length == 3
                && !segments[0].isEmpty()
                && "masters".equals(segments[1])
                && !segments[2].isEmpty();
    }

    /**
     * True for exactly the salon-board reads that {@link #SALON_MASTERS_EFFECTIVE_SCHEDULE_SUFFIX}
     * documents, plus the two phase-357 pending-actions counts (own scope and salon scope), and
     * nothing else.
     *
     * <p>Every arm is bounded by SEGMENT COUNT, not by {@code startsWith}/{@code endsWith} alone, so
     * a future deeper sub-route under either prefix is left unbucketed and visible rather than
     * silently inheriting this budget. {@code GET /api/v1/bookings/&#123;bookingId&#125;} — the
     * single-booking read — cannot match: it does not carry the literal {@code salon} segment.
     */
    private static boolean isSalonBoardReadPath(String path) {
        if (PENDING_ACTIONS_ME_PATH.equals(path)) {
            return true;                                                     // phase 357 badge, own scope
        }
        if (path.startsWith(SALON_MASTER_SERVICES_PREFIX)
                && path.endsWith(SALON_MASTERS_EFFECTIVE_SCHEDULE_SUFFIX)) {
            String salonId = path.substring(
                    SALON_MASTER_SERVICES_PREFIX.length(),
                    path.length() - SALON_MASTERS_EFFECTIVE_SCHEDULE_SUFFIX.length());
            return !salonId.isEmpty() && salonId.indexOf('/') < 0;
        }
        if (!path.startsWith(SALON_BOOKINGS_PREFIX)) {
            return false;
        }
        String[] segments = path.substring(SALON_BOOKINGS_PREFIX.length()).split("/", -1);
        if (segments.length == 1) {
            return !segments[0].isEmpty();                                   // the board/archive list
        }
        if (segments.length == 3) {                                          // phase 357 badge, salon scope
            return SALON_ID_SHAPE.matcher(segments[0]).matches()             // UUID-shaped: `me` etc. 400s unbucketed
                    && PENDING_ACTIONS_SEGMENT.equals(segments[1])
                    && COUNT_SEGMENT.equals(segments[2]);
        }
        return segments.length == 2
                && !segments[0].isEmpty()
                && BOOKED_DAYS_SEGMENT.equals(segments[1]);                  // the day-rail dots
    }

    /**
     * True for {@code /api/v1/notifications} itself and every path beneath it — see
     * {@link #NOTIFICATIONS_PATH_PREFIX}'s javadoc for why this is a {@code "/"}-bounded prefix
     * check, never a bare {@code startsWith}.
     */
    private static boolean isNotificationsPath(String path) {
        return NOTIFICATIONS_PATH.equals(path) || path.startsWith(NOTIFICATIONS_PATH_PREFIX);
    }

    /** True for {@code /api/v1/favorites} itself and every path beneath it ({@code "/"}-bounded, see {@link #FAVORITES_PATH}). */
    private static boolean isFavoritesPath(String path) {
        return FAVORITES_PATH.equals(path) || path.startsWith(FAVORITES_PATH + "/");
    }

    /** Spring routes HEAD to {@code @GetMapping} handlers, so HEAD must be throttled exactly like GET. */
    private static boolean isGetOrHead(String method) {
        return HttpMethod.GET.matches(method) || HttpMethod.HEAD.matches(method);
    }

    /**
     * True for {@code /api/v1/masters/me/clients[/**]} and {@code /api/v1/salons/&#123;salonId&#125;/clients[/**]}
     * (non-empty salon segment) — see {@link #CLIENTS_SEGMENT}'s javadoc.
     */
    private static boolean isProviderClientReadPath(String path) {
        if (MASTERS_ME_CLIENTS_PATH.equals(path) || path.startsWith(MASTERS_ME_CLIENTS_PATH + "/")) {
            return true;
        }
        if (!path.startsWith(SALONS_PATH_PREFIX)) {
            return false;
        }
        String[] segments = path.substring(SALONS_PATH_PREFIX.length()).split("/", -1);
        return segments.length >= 2 && !segments[0].isEmpty() && CLIENTS_SEGMENT.equals(segments[1]);
    }

    /**
     * Phase 378 — exactly {@code POST .../master/regenerate}, {@code DELETE .../master},
     * {@code POST .../salons/{salonId}/regenerate} and {@code DELETE .../salons/{salonId}}, matched on the
     * decoded + normalised path and bounded by segment count (a deeper sub-route stays unbucketed and
     * visible rather than silently inheriting this budget). {@code GET /booking-links/mine} never matches.
     */
    private static boolean isBookingLinkMutation(String method, String path) {
        boolean post = HttpMethod.POST.matches(method);
        boolean delete = HttpMethod.DELETE.matches(method);
        if (BOOKING_LINKS_MASTER_REGENERATE_PATH.equals(path)) {
            return post;
        }
        if (BOOKING_LINKS_MASTER_PATH.equals(path)) {
            return delete;
        }
        if (!path.startsWith(BOOKING_LINKS_SALONS_PREFIX)) {
            return false;
        }
        String[] segments = path.substring(BOOKING_LINKS_SALONS_PREFIX.length()).split("/", -1);
        if (segments.length == 1) {
            return delete && !segments[0].isEmpty();
        }
        return post && segments.length == 2 && !segments[0].isEmpty() && REGENERATE_SEGMENT.equals(segments[1]);
    }

    /** Pairs the bucket cache a request must consume from with its bucket-specific Retry-After. */
    private record BucketRoute(RateLimitName limit, LoadingCache<String, Bucket> buckets, int retryAfterSeconds) {}

    /**
     * Writes the project's standard {@link ApiResponse} error envelope
     * ({@code {"success":false,"data":null,"message":"..."}}) rather than the ad-hoc
     * {@code {"error":"..."}} body some legacy buckets in {@code AuthRateLimitFilter} use, so
     * the mobile client's shared error-mapping path handles this 429 identically to every
     * other endpoint's error responses.
     */
    private void writeTooManyRequests(HttpServletResponse response, int retryAfterSeconds) throws IOException {
        byte[] body = objectMapper.writeValueAsBytes(
                ApiResponse.error("Too many requests — please slow down"));
        response.setStatus(429);
        response.setContentType("application/json");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Retry-After", String.valueOf(retryAfterSeconds));
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
    }
}
