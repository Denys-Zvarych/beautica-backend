package com.beautica.config;

import com.beautica.auth.filter.ClientIpResolver;
import com.beautica.auth.filter.RateLimitRefusals;
import com.beautica.booking.filter.BookingRateLimitFilter;
import com.beautica.booking.service.ScheduleOverrideConflictService;
import tools.jackson.databind.ObjectMapper;
import com.beautica.search.service.DatedSearchGate;
import com.beautica.search.service.DatedSearchRefusals;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.BandwidthBuilder;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.TimeMeter;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

@Configuration
public class RateLimitConfig {

    /**
     * Entry cap of every bucket cache: how many distinct keys (clients, accounts) are retained, NOT the rate limit.
     * Phase 525 D9: the caches hold real client addresses and nothing limits their sum, so the cap is small. A
     * dropped idle counter only starts again; it never blocks anybody.
     */
    public static final long DEFAULT_BUCKET_CACHE_SIZE = 3_000;
    // Phase 406 perf audit: only callers that FAIL the webhook secret land here (guessers / scanners), never
    // Telegram itself, so a small dedicated cap bounds the memory an IP-rotating flood can pin.
    private static final long TELEGRAM_WEBHOOK_REJECT_BUCKET_CACHE_SIZE = 10_000;

    private static final Duration STANDARD_EVICTION = Duration.ofHours(1);
    private static final Duration ONE_MINUTE = Duration.ofMinutes(1);

    @Value("${app.rate-limit.register-capacity:3}")
    private long registerCapacity;

    @Value("${app.rate-limit.login-capacity:5}")
    private long loginCapacity;

    @Value("${app.rate-limit.refresh-capacity:20}")
    private long refreshCapacity;

    @Value("${app.rate-limit.slots-capacity:60}")
    private long slotsCapacity;

    /**
     * Per-IP cap for the two public catalogue-browse reads (60-second window):
     * <ul>
     *   <li>{@code GET /api/v1/salons/{salonId}/services}</li>
     *   <li>{@code GET /api/v1/masters/{masterId}/services}</li>
     * </ul>
     * and, since the bookability audit (2026-10-05, finding 2), the {@code permitAll} public
     * profile/roster reads {@code GET /api/v1/masters/{id}},
     * {@code GET /api/v1/masters/by-salon/{salonId}}, {@code GET /api/v1/salons/{id}} and
     * {@code GET /api/v1/salons/{id}/masters} — one bucket, so a full profile visit spends ~3 tokens.
     * The throttle caps id-sweeps against these permitAll reads; the two roster reads additionally
     * run an UNCACHED bookability {@code EXISTS} gate on every request
     * ({@code MasterRepository#findBookableIdsBySalonId}).
     * Phase 314 audit finding (MEDIUM). Both are {@code permitAll()} in {@code SecurityConfig}.
     * {@code ServiceCatalogService}'s {@code @Cacheable(key = "#salonId"/"#masterId")} only
     * absorbs repeat hits on the SAME id — a caller sweeping distinct salon/master ids forces a
     * cache miss plus a full per-master N+1 read (3 SQL statements per master) on every request,
     * previously with no throttle anywhere in {@link com.beautica.auth.filter.AuthRateLimitFilter}
     * at all. The per-master N+1 itself is a separate, already-tracked fix (Phase 315) — this
     * bucket bounds the RATE at which one source can trigger it in the meantime.
     *
     * <p>Deliberately does NOT cover {@code GET /api/v1/salons/{salonId}/masters/{masterId}/services}
     * (Phase 309's authenticated salon-management read) — that route stays the documented
     * ACCEPTED RISK on {@link #serviceWriteCapacity}'s javadoc, unthrottled like every other
     * authenticated GET in this class. It is a different route (4 path segments after
     * {@code /salons/}, not 2) reachable only by an already-authorized SALON_OWNER/SALON_ADMIN/
     * self-SALON_MASTER, not the anonymous catalogue read this bucket protects — see
     * {@code AuthRateLimitFilter#isSalonCatalogueServicesPath} for how the matcher tells the two
     * apart despite both ending in the literal {@code "/services"}. It has its OWN per-principal
     * bucket, {@link #salonMasterServicesReadCapacity}, and must never rejoin this one: a per-IP
     * budget shared with anonymous traffic starves authenticated tenants behind a CGNAT egress
     * (cycle-2 audit, B8).
     *
     * <p><b>Sizing (60/min, same as {@link #slotsCapacity}).</b> Both target reads are
     * ONE-PER-PAGE-VIEW on the mobile client: opening a salon's detail page fetches its service
     * catalogue exactly once, and opening a master's public profile fetches theirs exactly once
     * (unlike the discovery search box, which fires a request per settled keystroke — see
     * {@code searchBandwidth}'s {@code SEARCH_CAPACITY} javadoc for that different traffic shape).
     * A human rapidly opening a dozen distinct salon/master pages in one minute — an aggressive
     * browsing session, not a realistic one — still uses well under a fifth of this budget. 60/min
     * mirrors {@code slotsCapacity}'s own reasoning (a user paging months + tapping days makes a
     * handful of requests per minute, nowhere near the cap) and is generous enough that it should
     * never surface to a real user; it exists to cap sustained per-IP enumeration across many
     * distinct ids, not to throttle legitimate page views. IP-keyed for consistency with every
     * other bucket in this filter (JWT is not yet parsed when AuthRateLimitFilter runs, and both
     * routes are permitAll anyway) — Ukrainian mobile users sharing one CGNAT egress still fit
     * comfortably under this ceiling for the same reason a shared booking link does (see
     * {@code GUEST_AVAILABILITY_CAPACITY}). Configurable so integration tests on 127.0.0.1 (which
     * fire many real HTTP GETs against these two paths, e.g. {@code ServicesIntegrationTest},
     * {@code SalonCatalogueAggregatePriceIT}, {@code SalonSearchPriceBandIT}) can raise the cap —
     * see {@code application-test.yml}'s {@code catalogue-browse-capacity} override, mirroring
     * {@code service-write-capacity}.
     */
    @Value("${app.rate-limit.catalogue-browse-capacity:60}")
    private long catalogueBrowseCapacity;

    /**
     * Per-AUTHENTICATED-USER cap (60 s window) for
     * {@code GET /api/v1/salons/&#123;salonId&#125;/masters/&#123;masterId&#125;/services} — Phase
     * 309/310's salon-management read, consumed by {@link BookingRateLimitFilter}.
     *
     * <p><b>Why not {@link #catalogueBrowseCapacity} (2026-09-13 cycle-2 audit, B8).</b> Cycle 1
     * gave this route its first bucket by pointing it at {@code catalogueBrowseBuckets}, which is
     * keyed on the client IP and shared with two {@code permitAll} anonymous reads. Under
     * carrier-grade NAT — the norm on Ukrainian mobile networks — every subscriber behind one
     * egress IP draws from the same 60/min budget, so ordinary anonymous browsing could 429 a
     * salon owner's management UI that happened to share that IP. This route is authenticated, so
     * it is keyed on the principal instead and one tenant's traffic can no longer starve another's.
     *
     * <p><b>Sizing: 60/min, identical to {@code catalogueBrowseCapacity}</b> — the unit of work is
     * unchanged (one authorization traversal plus one graph fetch of a master's active menu), only
     * the key is. A salon owner opening a dozen staff menus in a minute uses a fifth of it.
     */
    @Value("${app.rate-limit.salon-master-services-read-capacity:60}")
    private long salonMasterServicesReadCapacity;

    /**
     * Per-AUTHENTICATED-USER cap (60 s window) for the {@code permitAll} catalogue-browse and
     * public-profile GETs ({@link #catalogueBrowseCapacity}'s routes) when the caller presents a
     * token that authenticates — consumed by {@link BookingRateLimitFilter} (B8 regression fix,
     * 2026-10-05).
     *
     * <p><b>Why.</b> The bookability audit (2026-10-05, finding 2) put {@code GET /salons/{id}} and
     * {@code GET /masters/{id}} on the anonymous per-IP {@code catalogueBrowseBuckets}. The mobile
     * salon owner/admin management screen ({@code salonManagementProfileProvider}) and the
     * master/owner own-profile screens call those same routes with a token, so under carrier-grade
     * NAT anonymous browse traffic from one egress IP would 429 a tenant's management UI — the
     * exact starvation {@link #salonMasterServicesReadCapacity} records (cycle-2 audit, B8).
     * {@code AuthRateLimitFilter} cannot key on the principal (it runs before the JWT filter), so a
     * Bearer-carrying request is deferred and charged here; a token that does NOT authenticate
     * falls back to the per-IP bucket, so a forged bearer buys no budget.
     *
     * <p><b>Sizing: 60/min, identical to {@code catalogueBrowseCapacity}</b> — the unit of work
     * (a permitAll profile read; for the roster, an uncached bookability {@code EXISTS} gate via
     * {@code MasterRepository#findBookableIdsBySalonId}) is unchanged, only the key is. One management-screen load spends one token; a full profile visit ~3.
     */
    @Value("${app.rate-limit.catalogue-browse-principal-capacity:60}")
    private long catalogueBrowsePrincipalCapacity;

    /**
     * Per-IP CEILING (60 s window) on Bearer-carrying catalogue-browse / public-profile GETs
     * ({@link #catalogueBrowseCapacity}'s routes), charged by {@link BookingRateLimitFilter} AFTER the
     * JWT filter, only for a token that authenticated, and BEFORE
     * {@link #catalogueBrowsePrincipalCapacity}'s per-user bucket (security re-audit 2026-10-05, LOW).
     * Never charged pre-JWT: a forged-bearer flood from a shared CGNAT IP would otherwise drain it and
     * 429 every genuine signed-in user behind that IP — forged/invalid bearers spend only the
     * anonymous per-IP bucket.
     *
     * <p><b>Why.</b> The per-principal bucket alone is keyed on the user id, so a crawler that mints
     * many CLIENT accounts behind one IP got a fresh 60/min budget per account — the throttle scaled
     * with account creation instead of capping the source. This ceiling bounds the aggregate
     * authenticated browse rate of one IP regardless of how many principals it rotates through.
     *
     * <p><b>Sizing: 600/min, 10× {@code catalogueBrowseCapacity}.</b> It must never bite real users
     * behind carrier-grade NAT (the norm on Ukrainian mobile networks), where many genuine signed-in
     * subscribers share one egress IP — the very starvation B8 moved authenticated traffic off the
     * anonymous bucket to avoid. At ~3 tokens per profile visit, 600/min is ~200 profile visits a
     * minute from one egress: ten simultaneously very active browsers, or dozens of ordinary ones.
     * The per-principal bucket still caps each individual account at 60/min; this only caps the
     * multiplication. Configurable so ITs and local seeding on 127.0.0.1 can raise it.
     */
    @Value("${app.rate-limit.catalogue-browse-authenticated-ip-capacity:600}")
    private long catalogueBrowseAuthenticatedIpCapacity;

    /**
     * Per-AUTHENTICATED-USER cap (60 s window) for the three EXPENSIVE reads behind the mobile salon
     * «Записи» / «Архів» board, consumed by {@link BookingRateLimitFilter} (the unthrottled
     * salon-board reads finding, backend-security 2026-09-20 —
     * backend-security):
     * <ul>
     *   <li>{@code GET /api/v1/salons/&#123;salonId&#125;/masters/effective-schedule} (phase 321) —
     *       materialises {@code |roster| x up-to-62} {@code EffectiveDayResponse} objects into one
     *       response body, at 9-19 statements per call.</li>
     *   <li>{@code GET /api/v1/bookings/salon/&#123;salonId&#125;/booked-days} (phase 319) — a
     *       status-unfiltered {@code SELECT DISTINCT} over every booking the salon has inside the
     *       window.</li>
     *   <li>{@code GET /api/v1/bookings/salon/&#123;salonId&#125;} (phase 23.4, widened by 319 and
     *       322) — the board/archive list, whose {@code COUNT} companion runs on every FULL page.</li>
     * </ul>
     *
     * <p><b>Why a separate bucket rather than folding into {@link #catalogueBrowseCapacity}</b> —
     * the same reasoning {@link #salonMasterServicesReadCapacity} records, and it applies here
     * verbatim. {@code catalogueBrowseBuckets} is keyed on the client IP and shared with two
     * {@code permitAll} anonymous reads. Under carrier-grade NAT — the norm on Ukrainian mobile
     * networks — every subscriber behind one egress IP draws from the same 60/min budget, so
     * ordinary anonymous browsing could 429 a salon owner's board that happened to share that IP.
     * All three routes here are authenticated, so they are keyed on the PRINCIPAL instead and one
     * tenant's traffic can no longer starve another's. (Mechanically it could not live there
     * anyway: {@code AuthRateLimitFilter} runs BEFORE {@code JwtAuthenticationFilter}, so no
     * principal exists at that point.)
     *
     * <p><b>Why not fold into {@link #salonMasterServicesReadCapacity} either.</b> That bucket is
     * one salon owner opening staff menus; these three are one screen's periodic refresh. Sharing
     * would make a board refresh and a menu tap contend for the same 60 tokens, so a busy board
     * could 429 an unrelated management action — the same starvation argument, one level down.
     *
     * <p><b>Sizing: 60/min, identical to {@code catalogueBrowseCapacity} and
     * {@code slotsCapacity}.</b> One board refresh spends at most three tokens (schedule + dots +
     * first page), so 60/min is twenty full refreshes a minute per account — far beyond any human
     * scroll, and beyond the client's own refresh cadence, while still bounding the roster
     * {@code |masters| x |days|} product and the booked-days scan that are the reason this bucket
     * exists. Overridden to {@code 100000} in {@code application-test.yml} for the same reason its
     * two siblings are: ITs drive many real GETs as one owner token.
     */
    @Value("${app.rate-limit.salon-board-read-capacity:60}")
    private long salonBoardReadCapacity;

    /**
     * Per-AUTHENTICATED-USER cap (60 s window) shared by all FOUR in-app notification feed
     * endpoints (phase 334): {@code GET /api/v1/notifications}, {@code GET
     * /api/v1/notifications/unread-count}, {@code PATCH /api/v1/notifications/&#123;id&#125;/read},
     * {@code PATCH /api/v1/notifications/read-all} — consumed by {@link BookingRateLimitFilter}.
     *
     * <p>Own bucket, NOT shared with {@link #salonBoardReadCapacity} (phase-334 doc: "does not
     * share the salon-board budget") — different screen, different recipient population (every
     * role, not just salon staff), different refresh cadence. Mobile polls unread-count at 1/min
     * (mobile phase 360), so 60/min leaves &ge;50 req/min of headroom for the feed screen's own
     * list/mark-read traffic on top of that steady poll.
     */
    @Value("${app.rate-limit.notification-feed-capacity:60}")
    private long notificationFeedCapacity;

    /**
     * Per-AUTHENTICATED-USER cap (60 s window) shared by the twelve provider client reads (B507 list, B508 card +
     * visits, B526 ratings; salon and independent-master routes, user and guest variants) — consumed by
     * {@link BookingRateLimitFilter}. Each is an aggregate over the provider's booking history; own bucket so a busy
     * client tab never contends with the salon board or the notification poll. Sizing 120/min: one card open spends
     * ~3 tokens (card + first visits page + list refresh), so 40 card opens a minute — beyond any human browsing.
     * Overridden in {@code application-test.yml} (ITs drive many reads as one token).
     */
    @Value("${app.rate-limit.provider-client-read-capacity:120}")
    private long providerClientReadCapacity;

    /**
     * Per-AUTHENTICATED-USER cap (60 s window) on the three wish-list reads, {@code GET /api/v1/favorites/**}
     * (masters / salons / services) — consumed by {@link BookingRateLimitFilter}. Replaces the 2026-09-15
     * "accepted risk, no bucket" sign-off, whose own premise ("~362 000 day checks per request is tolerable on a
     * CLIENT-only route") stopped holding when the booking horizon went 180 -> 730 days.
     *
     * <p><b>The re-sized worst case.</b> The wish list's SALON arm prices each saved row by the salon-catalogue
     * hull, which runs the bookability gate over every candidate master of every salon on the page. Favouriting
     * requires no bookability, so a client may save 100 services of salons whose masters are scheduled but never
     * bookable (a negative verdict has no shorter proof than the whole horizon). At the 100-row page cap
     * ({@code spring.data.web.pageable.max-page-size}) that is ~100 salons x ~20 masters x 731 dates
     * ≈ 1 462 000 day checks in ONE request — 4x the 362 000 (181-date) figure the old sign-off accepted.
     * What the fold bound already removes from that figure: a bookable master stops at its first bookable day,
     * and a master with NO schedule row / override / extra hours in the horizon is skipped before any day is
     * folded ({@code SpanBoundedDays#longestPossibleSpan} is exactly zero) and a schedule that starts later
     * jumps to its first dated row ({@code SpanBoundedDays#firstScheduledIndex}). Neither helps the
     * scheduled-but-never-bookable worst case, hence the bucket (the "more than ~2x" trigger of the audit fix).
     *
     * <p><b>Sizing 30/min.</b> A wish-list screen open is one to three GETs (one per tab, plus pagination); 30/min
     * is 10x a human's refresh rate and caps one account at ~30 x 1.46 M ≈ 44 M day checks/min worst case,
     * down from unbounded. Per-PRINCIPAL (JWT user id; the route is {@code hasRole('CLIENT')}, never anonymous),
     * own bucket — not shared with the catalogue or provider-client buckets, whose populations and cadence
     * differ. Overridden in {@code application-test.yml} (ITs drive many reads as one token); the 429 itself is
     * pinned by {@code BookingRateLimitFilterTest} against a hand-built single-slot cache.
     */
    @Value("${app.rate-limit.favorites-read-capacity:30}")
    private long favoritesReadCapacity;

    /**
     * Per-AUTHENTICATED-USER cap (24-hour window) on NEW content reports, {@code POST /api/v1/reports} (phase 395
     * D6: 20 per 24 h). Consumed directly by {@code ContentReportService} rather than by a servlet filter: an
     * idempotent repeat of an existing report (D4) must answer 200 without spending a token, and only the service
     * knows whether the report already exists. Every new report e-mails the support inbox, so this is also the
     * inbox-flood bound for the endpoint. Configurable so tests can lower or raise it.
     */
    @Value("${app.rate-limit.content-report-capacity:20}")
    private long contentReportCapacity;

    private static final Duration CONTENT_REPORT_WINDOW = Duration.ofHours(24);

    /**
     * Phase 397 audit-fix — per-AUTHENTICATED-USER cap (1-hour window) shared by {@code POST /api/v1/blocks} and
     * {@code DELETE /api/v1/blocks/{blockId}}. Consumed by {@code ClientBlockService} (bound by field name
     * {@code clientBlockWriteBuckets}) after the role gate, one token per call, repeats included: it bounds
     * booking-id probing through the 404 path and block/unblock churn. Legitimate use is a handful a month.
     * Configurable so tests can pin it.
     */
    @Value("${app.rate-limit.client-block-write-capacity:30}")
    private long clientBlockWriteCapacity;

    /** Window of {@link #clientBlockWriteCapacity}; {@code ClientBlockService} answers 429 with this Retry-After. */
    public static final Duration CLIENT_BLOCK_WRITE_WINDOW = Duration.ofHours(1);

    /**
     * Phase 757 D5 — per-AUTHENTICATED-USER cap (1-minute window) on search with days chosen, one token per
     * request whatever the period. Consumed by {@code DatedSearchLimiter}.
     */
    @Value("${app.rate-limit.dated-search-capacity:60}")
    private long datedSearchCapacity;

    @Value("${app.rate-limit.device-token-capacity:30}")
    private long deviceTokenCapacity;

    // Per-IP cap for POST/DELETE /api/v1/media/* (60 s window). Phase 7.2 backlog
    // originally suggested 5/min; 10/min is the chosen ceiling because legitimate
    // clients may retry after a 400 (wrong MIME, oversize) or replace an avatar
    // immediately after upload — keeping headroom prevents false-positive lockouts
    // while still blocking sustained abuse.
    @Value("${app.rate-limit.media-upload-capacity:10}")
    private long mediaUploadCapacity;

    /** Phase 618 (MED-52) defaults: per-user portfolio burst, per-IP backstop burst, shared refill period. */
    public static final long PORTFOLIO_UPLOAD_USER_DEFAULT_CAPACITY = 45;
    public static final long PORTFOLIO_UPLOAD_IP_DEFAULT_CAPACITY = 120;
    public static final long PORTFOLIO_UPLOAD_DEFAULT_REFILL_MINUTES = 15;

    // Portfolio add/delete (POST/DELETE /media/portfolio[/{id}], /salons/{id}/portfolio[/{id}]) — MED-52.
    // Per-user bucket (BookingRateLimitFilter, after JWT): 45 burst, greedy refill (one token per 20 s).
    @Value("${app.rate-limit.portfolio-upload-user-capacity:" + PORTFOLIO_UPLOAD_USER_DEFAULT_CAPACITY + "}")
    private long portfolioUploadUserCapacity;

    // Per-IP backstop (AuthRateLimitFilter, before JWT): 120 burst, same refill period.
    @Value("${app.rate-limit.portfolio-upload-ip-capacity:" + PORTFOLIO_UPLOAD_IP_DEFAULT_CAPACITY + "}")
    private long portfolioUploadIpCapacity;

    @Value("${app.rate-limit.portfolio-upload-refill-minutes:" + PORTFOLIO_UPLOAD_DEFAULT_REFILL_MINUTES + "}")
    private long portfolioUploadRefillMinutes;

    /** Phase 622 (D12) defaults: per-user client-note write burst and its refill period. */
    public static final long CLIENT_NOTE_WRITE_DEFAULT_CAPACITY = 60;
    public static final long CLIENT_NOTE_WRITE_DEFAULT_REFILL_MINUTES = 15;

    // All 4 client-note writes (/bookings/{id}/client-note: text PUT, note DELETE, photo POST, photo DELETE) — per-user bucket (BookingRateLimitFilter, after JWT): 60 burst,
    // greedy refill over 15 minutes. The per-IP backstop is the portfolio one (AuthRateLimitFilter).
    @Value("${app.rate-limit.client-note-write-capacity:" + CLIENT_NOTE_WRITE_DEFAULT_CAPACITY + "}")
    private long clientNoteWriteCapacity;

    @Value("${app.rate-limit.client-note-write-refill-minutes:" + CLIENT_NOTE_WRITE_DEFAULT_REFILL_MINUTES + "}")
    private long clientNoteWriteRefillMinutes;

    // Per-IP cap for POST /api/v1/auth/verify-email (15-minute window).
    // 10 attempts per window is generous for legitimate users while still
    // preventing brute-force of the 6-digit OTP space (1,000,000 combinations).
    // Configurable so integration tests running on 127.0.0.1 can raise the cap.
    @Value("${app.rate-limit.verify-email-capacity:10}")
    private long verifyEmailCapacity;

    private static final Duration VERIFY_EMAIL_WINDOW = Duration.ofMinutes(15);

    // Per-IP cap for POST /api/v1/auth/resend-verification (60-second window).
    // Configurable so integration tests running on 127.0.0.1 can raise the cap.
    @Value("${app.rate-limit.resend-verification-capacity:3}")
    private long resendVerificationCapacity;

    private static final Duration RESEND_VERIFICATION_WINDOW = Duration.ofSeconds(60);

    // Per-IP cap for POST /api/v1/auth/forgot-password (60-minute window).
    // forgot-password is the email-bomb surface — keep it low (3/hr). The 60-minute
    // window matches the token TTL so a user who exhausts their budget at the start of
    // a reset session can always retry when the token would have expired anyway.
    // Configurable so integration tests can raise the cap.
    @Value("${app.rate-limit.forgot-password-capacity:3}")
    private long forgotPasswordCapacity;

    // Per-IP cap for POST /api/v1/auth/reset-password (60-minute window).
    // Decoupled from forgot-password so a user behind NAT who spams forgot-password
    // does NOT block their own (or a co-located user's) reset-password submit. A
    // legitimate user may retry a new-password typo / network error several times
    // against one emailed token, so the cap is higher (10/hr) than the email-bomb
    // surface. reset-password sends no email, so a higher cap carries no spam risk.
    // Configurable so integration tests can raise the cap.
    @Value("${app.rate-limit.reset-password-capacity:10}")
    private long resetPasswordCapacity;

    private static final Duration PASSWORD_RESET_WINDOW = Duration.ofMinutes(60);

    // Per-IP cap for POST /api/v1/auth/verify-password-reset-otp (15-minute window).
    // Mirrors verify-email-capacity exactly (10/15min): both endpoints brute-force-guard
    // a 6-digit OTP (1,000,000 combinations) at the IP layer, complementing the per-account
    // attempt cap + cumulative lockout enforced inside PasswordResetOtpProcessor.
    // Configurable so integration tests running on 127.0.0.1 can raise the cap.
    @Value("${app.rate-limit.verify-password-reset-otp-capacity:10}")
    private long verifyPasswordResetOtpCapacity;

    private static final Duration VERIFY_PASSWORD_RESET_OTP_WINDOW = Duration.ofMinutes(15);

    // Per-IP cap for POST /api/v1/users/me/change-password/request-otp (60-minute window).
    // Mirrors forgot-password-capacity exactly (3/hr): every successful request emails an
    // OTP, so this is the same email-bomb surface as forgot-password, just for the
    // authenticated entry point. Configurable so integration tests can raise the cap.
    @Value("${app.rate-limit.change-password-otp-capacity:3}")
    private long changePasswordOtpCapacity;

    // Per-IP cap for PATCH /api/v1/independent-masters/me/profile (60-second window).
    // 10/min prevents unbounded DB writes and cache churn from a token-holding client
    // while remaining generous enough for a legitimate profile-edit retry.
    @Value("${app.rate-limit.profile-update-capacity:10}")
    private long profileUpdateCapacity;

    // Per-IP cap for POST /api/v1/service-categories/requests (60-minute window).
    // This path sends an admin email on every successful request, so it is an
    // inbox-flood surface — kept low (5/hr) to match the forgot-password email-bomb
    // posture. IP-keyed for consistency with every other bucket in this filter
    // (JWT is not yet parsed when AuthRateLimitFilter runs). Configurable so
    // integration tests on 127.0.0.1 can raise the cap.
    @Value("${app.rate-limit.category-request-capacity:5}")
    private long categoryRequestCapacity;

    private static final Duration CATEGORY_REQUEST_WINDOW = Duration.ofMinutes(60);

    // Per-IP cap for the four retired (B545) admin review POSTs (60-minute window):
    // /service-categories/requests/{approve,reject} and /service-types/suggestions/{approve,reject}.
    // They are permitAll and answer a static 410 «use the portal» page (no token read, no DB, no decision);
    // they stay throttled like every anonymous route. ONE shared bucket for all four paths; 20/hr is ample
    // for an operator clicking an old e-mail link. Configurable so ITs on 127.0.0.1 can raise the cap.
    @Value("${app.rate-limit.review-decision-capacity:20}")
    private long reviewDecisionCapacity;

    private static final Duration REVIEW_DECISION_WINDOW = Duration.ofMinutes(60);
    private static final Duration REVIEW_PAGE_WINDOW = Duration.ofMinutes(60);

    // Per-IP cap for the two retired (B545) admin review GET links (60-minute window):
    // /service-categories/requests/review/{token} and /service-types/suggestions/review — a static 410 «use the
    // portal» page, the token is never read and no DB is touched. Own bucket, a SIBLING of reviewDecisionCapacity;
    // 60/hr leaves room for reloads. Configurable so ITs on 127.0.0.1 can raise the cap.
    @Value("${app.rate-limit.review-page-capacity:60}")
    private long reviewPageCapacity;

    // Phase 414 D13 — per-IP caps for the support e-mail's one-click moderation pages (10-minute window). The GET
    // confirm page and the POST decision get SEPARATE buckets (not shared with the category review buckets above), so
    // opening a page never spends the decision budget. One support person clicks a handful of links; a garbage-token
    // flood still hits the DB, hence the caps. Configurable so ITs on 127.0.0.1 can raise / lower them.
    @Value("${app.rate-limit.moderation-action-page-capacity:30}")
    private long moderationActionPageCapacity;

    @Value("${app.rate-limit.moderation-action-decision-capacity:10}")
    private long moderationActionDecisionCapacity;

    /** Window of both moderation-action buckets (D13: 10 minutes). */
    public static final Duration MODERATION_ACTION_WINDOW = Duration.ofMinutes(10);

    // Per-IP cap for POST /api/v1/service-types/suggest (60-minute window).
    // Like the category-request path, every successful suggestion emails the admin,
    // so this is an inbox-flood surface — kept low (5/hr) to match that posture.
    // IP-keyed for consistency with every other bucket in this filter (JWT is not yet
    // parsed when AuthRateLimitFilter runs). Configurable so integration tests on
    // 127.0.0.1 can raise the cap.
    @Value("${app.rate-limit.suggest-service-type-capacity:5}")
    private long suggestServiceTypeCapacity;

    private static final Duration SUGGEST_SERVICE_TYPE_WINDOW = Duration.ofMinutes(60);

    // Per-IP cap for the two bulk-service-create endpoints (60-second window):
    //   - POST /api/v1/independent-masters/me/services/bulk
    //   - POST /api/v1/salons/{salonId}/masters/{masterId}/services/bulk
    // Every call runs full 100-item validation + persistence, and the path is additive (no
    // cheap precondition rejects repeat calls), so this is an authenticated DoS-amplifier
    // surface — kept low (10/min) to match the other write
    // buckets (media, profile-update, device-token). IP-keyed for consistency with every
    // other bucket in this filter (JWT is not yet parsed when AuthRateLimitFilter runs).
    // Configurable so integration tests on 127.0.0.1 can raise the cap.
    @Value("${app.rate-limit.bulk-service-setup-capacity:10}")
    private long bulkServiceSetupCapacity;

    // Per-IP cap for the SINGLE-item service write endpoints on ServiceController
    // (60-second window):
    //   - POST   /api/v1/independent-masters/me/services
    //   - POST   /api/v1/salons/{salonId}/services
    //   - POST   /api/v1/salons/{salonId}/masters/{masterId}/services
    //   - PATCH  /api/v1/services/{serviceDefId}
    //   - PATCH  /api/v1/services/{serviceDefId}/photo
    //   - DELETE /api/v1/services/{serviceDefId}
    //
    // Phase 309 added GET /api/v1/salons/{salonId}/masters/{masterId}/services (the salon
    // management read) at this same path+suffix, but it is a read — AuthRateLimitFilter's
    // method-gated match on this prefix+suffix rule is POST-only, so the GET does NOT share
    // this bucket.
    //
    // IT IS NO LONGER UNTHROTTLED (2026-09-13 audit, P5/S3). It used to be carried here as an
    // ACCEPTED RISK (2026-09-10, Phase 309 audit-fix cycle 1, LOW-2) on two stated grounds, and
    // BOTH have since become false:
    //
    //   (a) "Trusted callers: only SALON_OWNER or SALON_ADMIN for the target salonId — both gated
    //       by @PreAuthorize's role check + @authz.canManageSalon." Factually wrong since Phase
    //       310: the gate is @authz.canReadSalonMasterServices, not canManageSalon, and it
    //       deliberately admits the SALON_MASTER whose own masters row is {masterId}.
    //   (b) "What would flip this decision: ... this route (or its authorization predicate) ever
    //       opening to a less-trusted role than SALON_OWNER/SALON_ADMIN, e.g. exposing it to
    //       SALON_MASTER." That is precisely what (a) describes, so the acceptance's own
    //       flip-condition had already fired and the acceptance had lapsed.
    //
    // The route therefore now consumes salonMasterServicesReadBuckets (see
    // salonMasterServicesReadCapacity), matched in BookingRateLimitFilter — NOT here, and NOT in
    // catalogueBrowseBuckets. Cycle 1 of the audit-fix put it in catalogueBrowseBuckets, which is
    // keyed on the client IP and shared with two permitAll anonymous reads; under carrier-grade NAT
    // (the norm on Ukrainian mobile networks) anonymous browse traffic from one egress IP could
    // exhaust that budget and 429 a salon owner's management UI behind the same address (cycle-2
    // audit, B8). The route is authenticated, so it is keyed on the PRINCIPAL, at the same 60/min
    // capacity; AuthRateLimitFilter runs before JwtAuthenticationFilter and has no principal to key
    // on, which is why the bucket lives in the per-user filter alongside DELETE /api/v1/users/me.
    //
    // Listed here only so this inventory stays truthful about every route living at this path.
    //
    // Phase 314 audit added catalogueBrowseCapacity (see that field's javadoc) for the SIBLING
    // public reads GET /api/v1/salons/{salonId}/services and GET /api/v1/masters/{masterId}/services;
    // the management read above joined them in the 2026-09-13 audit-fix cycle.
    //
    // Every one of these fell through to the unmatched else/non-POST branch of
    // AuthRateLimitFilter with NO bucket at all, which undercut bulkServiceSetupCapacity's own
    // stated rationale: the bulk bucket is capped to bound service_definitions row growth, but an
    // attacker wanting that growth simply looped the unthrottled single-create instead — the
    // strictly better lever, since it also skipped the per-master advisory lock the bulk path
    // takes. Closing it makes bulk the tighter path again, as intended.
    //
    // SEPARATE bucket from bulkServiceSetupCapacity, deliberately: a bulk request does up to 100
    // items of work, a single write does one. Sharing the bulk bucket would either impose its
    // tight 10/min on legitimate per-item usage, or force that cap up and re-loosen exactly the
    // DoS amplifier the bulk bucket exists to bound. Each is sized for its own unit of work.
    //
    // Sizing (60/min). The bulk endpoint already accepts a 100-item catalogue in ONE request, so
    // a provider who works through the per-item forms instead — building out a menu service by
    // service, or sweeping prices across an existing one with PATCH, each service costing a
    // create plus a photo PATCH — must not be throttled into a 60-second stall for preferring
    // that UX. 60/min covers a 30-service build-out (create + photo per service) in one sitting
    // with no 429, well past the realistic per-master catalogue size, while still capping
    // sustained row growth at 60 rows/min — 16x BELOW what the already-accepted bulk ceiling
    // permits (10 req/min x 100 items = 1000 rows/min). IP-keyed for consistency with every other
    // bucket in this filter (JWT is not yet parsed when AuthRateLimitFilter runs). Configurable so
    // integration tests on 127.0.0.1 can raise the cap.
    @Value("${app.rate-limit.service-write-capacity:60}")
    private long serviceWriteCapacity;

    // Per-IP cap for GET /api/v1/auth/invite/validate (60-second window). This permitAll() read
    // is the FIRST thing an invitee's browser hits from the emailed link, and previously had no
    // throttle at all — it fell through AuthRateLimitFilter's unconditional non-POST early return.
    // previewInvite is a single row lookup keyed by a SHA-256-hashed 256-bit SecureRandom token
    // (InviteService / SecureTokenGenerator), so brute force is infeasible regardless of any rate
    // limit — this bucket bounds LOAD and unlimited-speed REPLAY of an already-leaked link, not
    // guessing. Sized for the real traffic this endpoint serves: one page load per invitee, plus
    // the occasional refresh after a network blip, with several people at the SAME office/family
    // behind one NAT egress doing that for their own separate invites within the same minute.
    // 30/min clears that comfortably while still capping a scripted flood to half a request per
    // second. @Value-configurable (unlike the sibling salonInviteBuckets, which stays
    // internal to the filter) because InviteControllerIT alone drives several dozen real HTTP
    // calls against this exact path from 127.0.0.1 across its test methods — a fixed cap would
    // make the test suite itself trip the throttle. Raised in application-test.yml, mirroring
    // register-capacity/login-capacity/etc. above.
    @Value("${app.rate-limit.invite-validate-capacity:30}")
    private long inviteValidateCapacity;

    private static final Duration INVITE_VALIDATE_WINDOW = Duration.ofMinutes(1);

    // Per-IP cap for POST /api/v1/auth/invite/accept (15-minute window). Same permitAll(),
    // previously-unthrottled gap as invite-validate-capacity above (this write fell through to
    // AuthRateLimitFilter's unmatched-POST else branch). acceptInvite sends no email or SMS
    // (verification here is structural, not mailed — see InviteService#acceptInvite's Javadoc)
    // and the token is single-use (a second attempt against the same token fails fast with
    // INVITE_USED, before any write), so this is purely a load/replay bound too — the 256-bit
    // hashed token already makes guessing infeasible.
    //
    // 15-minute window, not the 60-second window the SEND-invite buckets use, because the
    // legitimate traffic here is an ONBOARDING SESSION rather than a rapid-fire admin action:
    // several staff at one salon, behind one shared NAT egress, each tapping their OWN emailed
    // link and accepting it (plus the occasional retry after a network blip or a duplicate
    // submit) within the same sitting. 20 requests / 15 min clears a realistic multi-person
    // office onboarding burst with comfortable headroom while still bounding a scripted replay
    // of one leaked accept-link to roughly one attempt every 45 seconds. @Value-configurable for
    // the same InviteControllerIT reason as invite-validate-capacity above.
    @Value("${app.rate-limit.invite-accept-capacity:20}")
    private long inviteAcceptCapacity;

    private static final Duration INVITE_ACCEPT_WINDOW = Duration.ofMinutes(15);

    // Per-IP cap for POST /api/v1/auth/invite (60-second window) — the compensating control for
    // the residual timing/enumeration oracle in InviteService.sendInvite (the already-registered
    // and active-invite branches do measurably less work) AND an invite-email flood guard (the
    // happy path enqueues an outbox e-mail). 15/min is generous for a human onboarding their team
    // one invite at a time. Previously a hardcoded constant inside AuthRateLimitFilter; now
    // @Value-configurable (same pattern as invite-validate-capacity above) so the local demo-fleet
    // seeder, which creates many salon masters through the real invite flow from one IP, can raise
    // it via scripts/start-backend.sh. The production default is unchanged at 15.
    @Value("${app.rate-limit.invite-capacity:15}")
    private long inviteCapacity;

    private static final Duration INVITE_WINDOW = Duration.ofMinutes(1);

    // Per-IP cap for POST /api/v1/support/contact (60-minute window).
    // Each successful call sends an email to the support inbox, so this is an
    // email-bomb / outbound-quota DoS surface — kept low (5/hr) to mirror the
    // category-request and suggest-service-type inbox-flood posture. IP-keyed for
    // consistency with every other bucket in this filter (JWT is not yet parsed when
    // AuthRateLimitFilter runs). Configurable so integration tests on 127.0.0.1 can
    // raise the cap.
    @Value("${app.rate-limit.support-contact-capacity:5}")
    private long supportContactCapacity;

    private static final Duration SUPPORT_CONTACT_WINDOW = Duration.ofMinutes(60);

    // Phase 406 D4 — per-IP cap on POST /api/v1/telegram/webhook calls that FAIL the secret check (60-second
    // window). Charged by TelegramWebhookSecretVerifier only on a rejected call, so genuine Telegram traffic (which
    // carries the secret) is never throttled; past the cap a guesser gets 429 instead of 401.
    @Value("${app.rate-limit.telegram-webhook-capacity:60}")
    private long telegramWebhookCapacity;

    // Phase 407 D5 — the guest Telegram link API (POST /api/v1/book/telegram/{link-token,status,unlink}), permitAll and
    // keyed by the booking's cancel token. link-token: 5 / 10 min per IP (telegramLinkIssueBuckets, AuthRateLimitFilter)
    // PLUS 3 / 10 min per cancel-token hash (telegramLinkTokenBuckets, GuestTelegramLinkService — the token is in the
    // body, which the filter does not read); each issue writes a token row under a per-phone advisory lock.
    // status + unlink share 30 / 10 min per IP (telegramLinkReadBuckets): one read per page open / tab return.
    /** Production default of {@code app.rate-limit.telegram-link-capacity}; also AuthRateLimitFilter's test default. */
    public static final long TELEGRAM_LINK_DEFAULT_CAPACITY = 5;
    /** Production default of {@code app.rate-limit.telegram-link-token-capacity}. */
    public static final long TELEGRAM_LINK_TOKEN_DEFAULT_CAPACITY = 3;
    /** Production default of {@code app.rate-limit.telegram-link-read-capacity}; also AuthRateLimitFilter's. */
    public static final long TELEGRAM_LINK_READ_DEFAULT_CAPACITY = 30;
    // Per-token keys are 64-char hashes of one-off cancel tokens: few live at once, so a small cap bounds the memory a
    // flood of random tokens can pin (phase 407 perf audit; same reasoning as the webhook reject cache).
    private static final long TELEGRAM_LINK_TOKEN_BUCKET_CACHE_SIZE = 10_000;
    /** Entry cap of the two per-IP telegram-link caches; shared with AuthRateLimitFilter's test-constructor defaults. */
    public static final long TELEGRAM_LINK_IP_BUCKET_CACHE_SIZE = DEFAULT_BUCKET_CACHE_SIZE;

    @Value("${app.rate-limit.telegram-link-capacity:" + TELEGRAM_LINK_DEFAULT_CAPACITY + "}")
    private long telegramLinkCapacity;

    @Value("${app.rate-limit.telegram-link-token-capacity:" + TELEGRAM_LINK_TOKEN_DEFAULT_CAPACITY + "}")
    private long telegramLinkTokenCapacity;

    @Value("${app.rate-limit.telegram-link-read-capacity:" + TELEGRAM_LINK_READ_DEFAULT_CAPACITY + "}")
    private long telegramLinkReadCapacity;

    /** Window of every phase 407 bucket; {@code GuestTelegramLinkService} derives its Retry-After fallback from it. */
    public static final Duration TELEGRAM_LINK_WINDOW = Duration.ofMinutes(10);

    /** B672 (D9, AUTH-98) — {@code POST /auth/social/google|apple}: 20 per 15 min per client IP. */
    public static final long SOCIAL_SIGNIN_CAPACITY = 20;
    public static final Duration SOCIAL_SIGNIN_WINDOW = Duration.ofMinutes(15);
    public static final long SOCIAL_SIGNIN_BUCKET_CACHE_SIZE = DEFAULT_BUCKET_CACHE_SIZE;

    /** B674 (D1, R-BS18) — {@code POST /auth/social/apple/nonce}: 20 per 15 min per client. */
    public static final long APPLE_NONCE_CAPACITY = 20;
    public static final Duration APPLE_NONCE_WINDOW = Duration.ofMinutes(15);
    /** B674 (D8, R-BS17) — {@code POST /auth/apple/notifications}: 120 per minute per IP. */
    public static final long APPLE_NOTIFICATION_CAPACITY = 120;
    public static final Duration APPLE_NOTIFICATION_WINDOW = Duration.ofMinutes(1);

    /**
     * B673 (D8, S1, S5) — {@code POST /users/me/identities/**} (link, unlink): 10 per 15 min per (account, client
     * network), in {@code BookingRateLimitFilter} (post-JWT) only.
     */
    public static final long IDENTITY_WRITE_CAPACITY = 10;
    public static final Duration IDENTITY_WRITE_WINDOW = Duration.ofMinutes(15);
    public static final long IDENTITY_WRITE_BUCKET_CACHE_SIZE = DEFAULT_BUCKET_CACHE_SIZE;

    /**
     * Phase 772 (D23) — the app's Telegram switch, per account, in {@code BookingRateLimitFilter}. Three own buckets,
     * so link requests or reads never use up the switch-off.
     */
    public static final long ACCOUNT_TELEGRAM_LINK_CAPACITY = 5;
    public static final long ACCOUNT_TELEGRAM_SWITCH_OFF_CAPACITY = 10;
    public static final long ACCOUNT_TELEGRAM_READ_CAPACITY = 60;
    public static final Duration ACCOUNT_TELEGRAM_WRITE_WINDOW = Duration.ofMinutes(10);
    public static final Duration ACCOUNT_TELEGRAM_READ_WINDOW = Duration.ofMinutes(1);

    // Per-IP cap for POST /api/v1/book/otp/send (15-minute window). Every successful
    // request dispatches an SMS via Turbosms — a billable, outbound-quota / SMS-bomb
    // surface — so this is the IP-layer defence that complements the per-phone rate
    // limit inside PhoneOtpService (dual-layer). Cap mirrors the per-phone service cap
    // (3 / 15 min) so a single IP cannot out-pace what one phone is allowed. IP-keyed
    // for consistency with every other bucket in this filter (JWT is not parsed when
    // AuthRateLimitFilter runs — and this is a permitAll endpoint anyway). Configurable
    // so integration tests on 127.0.0.1 can raise the cap.
    @Value("${app.rate-limit.otp-send-capacity:3}")
    private long otpSendCapacity;

    private static final Duration OTP_SEND_WINDOW = Duration.ofMinutes(15);

    // Per-user cap for the two authenticated booking-conflict write endpoints that take the
    // per-client advisory lock (BookingRepository.acquireClientAdvisoryLockWithTimeout):
    //   - POST /api/v1/bookings
    //   - PATCH /api/v1/bookings/{bookingId}/reschedule
    // Unlike every other bucket in this class (IP-keyed, because AuthRateLimitFilter runs
    // BEFORE JwtAuthenticationFilter on permitAll surfaces), this bucket is keyed by the
    // authenticated user id — see BookingRateLimitFilter, which runs AFTER
    // JwtAuthenticationFilter so the principal is available. The advisory lock is salted by
    // the caller's OWN user id, so a single authenticated CLIENT needs no IP diversity to
    // serialize N concurrent requests on the identical lock; without this bucket, N > Hikari's
    // maximum-pool-size (10) concurrent requests from one free account can exhaust the pool
    // and 503 the whole app for every other tenant (booking advisory-lock DoS fix). 5/10s is
    // generous for a legitimate client retrying a declined slot while bounding a scripted
    // flood. Both endpoints share ONE bucket — same "shared bucket for one class of endpoint"
    // pattern as rotateStaffBuckets in AuthRateLimitFilter. Configurable so integration tests
    // (e.g. the 10-concurrent-request BookingConcurrencyTest) can raise the cap.
    @Value("${app.rate-limit.booking-write-capacity:5}")
    private long bookingWriteCapacity;

    private static final Duration BOOKING_WRITE_WINDOW = Duration.ofSeconds(10);

    // Per-user cap for the SMS/notification-triggering booking-write endpoint
    // PATCH /api/v1/bookings/{bookingId}/decline (and the per-service visit decline routed here by
    // BookingRateLimitFilter). The single-booking not-complete route was removed in phase 475.
    // Deliberately a SEPARATE bucket from bookingWriteCapacity above (different threat model —
    // see BookingRateLimitFilter's class javadoc): declineBooking substitutes the provider's own
    // free text into a Beautica-branded SMS sent to a real, OTP-verified guest phone number
    // (NotificationService.buildGuestDeclineSms, Phase 25.7); an unthrottled provider account
    // could otherwise mass-dispatch that SMS across every booking they own in one burst
    // (smishing / SMS-bomb concern), which the tight 5-per-10s create/reschedule budget was never
    // sized to bound. 10 requests / 60s mirrors the other authenticated-write buckets in this
    // class (media upload, profile update, bulk service setup) — generous enough for a provider
    // clearing a backlog of declines in one sitting. Configurable so integration tests
    // can raise the cap.
    //
    // NOT shared with PUT /api/v1/masters/{masterId}/overrides/{date} (2026-07-26 product decision
    // reversal, D6) — that route used to share this bucket (plus a proportional per-conflict charge
    // via the now-deleted BookingDeclineRateLimiter) because an override write could fan a
    // provider-authored note out to guest phones as SMS. An override-driven decline now carries no
    // note and dispatches no notification at all, so it has its own dedicated bucket instead —
    // see {@link #scheduleOverrideWriteBuckets()}.
    @Value("${app.rate-limit.booking-decline-capacity:10}")
    private long bookingDeclineCapacity;

    private static final Duration BOOKING_DECLINE_WINDOW = Duration.ofSeconds(60);

    // Per-user cap for POST /api/v1/masters/{masterId}/bookings (the Phase 22.4 staff walk-in
    // create). Its OWN bucket since Phase 22.7 made the route an SMS-SPEND path (SEC MEDIUM,
    // 2026-08-18) — it used to share bookingWriteBuckets.
    //
    // Why it can no longer share bookingWriteBuckets: that budget (5/10s => 30/min) is sized for
    // ADVISORY-LOCK CONTENTION, i.e. for bounding how many Hikari connections one account can park
    // on a row lock. It is not an SMS budget, and 30 attacker-chosen SMS per minute per account is
    // not one either. This route is a strictly worse smishing surface than the decline path that
    // already has its own tighter bucket: decline targets an already-OTP-VERIFIED guest phone,
    // whereas here a self-registered INDEPENDENT_MASTER with a 24/7 schedule can loop create/cancel
    // and push Beautica-branded copy at any Ukrainian number that never consented. Since phase 693 the
    // SMS carries no provider text at creation; the limit stays because it is still a Beautica SMS to a
    // number that never consented.
    //
    // Sizing mirrors bookingDeclineCapacity exactly (10/60s), and for the same reason: it is the
    // established shape for "an authenticated write that dispatches an SMS to a phone the caller
    // chose", generous for a provider keying in a morning's walk-ins in one sitting while removing
    // the loop. Being 3x tighter than the create budget it replaced, it BINDS on this route, so the
    // "one staff user's create budget must not be evadable by alternating POST /bookings with POST
    // /masters/{id}/bookings" argument the shared bucket was chosen for still holds: alternating now
    // buys the attacker the LOOSER of the two only for the non-spending route.
    //
    // This is the per-ACTOR half only. The per-RECIPIENT half — which no per-actor bucket can
    // provide, since an attacker may hold several staff accounts — is
    // StaffBookingService#assertWalkInSmsBudgetForPhone. Configurable so integration tests can raise
    // the cap.
    @Value("${app.rate-limit.staff-booking-sms-capacity:10}")
    private long staffBookingSmsCapacity;

    private static final Duration STAFF_BOOKING_SMS_WINDOW = Duration.ofSeconds(60);

    // B527 audit — per-ACTOR cap on staff walk-in creates. A create whose phone resolves to an existing CLIENT account
    // answers "attached", so an unbounded loop of walk-ins is a phone-number -> "is a Beautica client" oracle. A bucket
    // charged only on a match would leak the same bit through its own 429, so it is charged on EVERY create in
    // StaffBookingService (after the per-phone cap). The route's flat bucket (10/60s) is sized for SMS spend and cannot
    // see the match. 30 per hour per staff user: ample for a day's keying-in, too few to enumerate a number range.
    @Value("${app.rate-limit.staff-walk-in-create-capacity:30}")
    private long staffWalkInCreateCapacity;

    private static final Duration STAFF_WALK_IN_CREATE_WINDOW = Duration.ofHours(1);

    /**
     * Per-user cap for {@code DELETE /api/v1/users/me} (Phase 300, perf/security finding 2, 2026-09
     * audit — MEDIUM, raised independently by both auditors). Before this the endpoint had NO rate
     * limit at all: {@link com.beautica.auth.filter.AuthRateLimitFilter} only covers {@code
     * /auth/*}, so a handful of authenticated CLIENTs could each repeatedly open the self-delete
     * cascade's {@code PESSIMISTIC_WRITE} lock on their own {@code users} row and hold a Hikari
     * connection for up to the 30s transaction timeout, on the 10-connection pool
     * ({@code application.yml}) shared by every other tenant.
     *
     * <p>User-keyed (not IP-keyed), unlike every bucket built directly in
     * {@code AuthRateLimitFilter}: this route requires authentication, so — exactly like every other
     * bucket in {@link #bookingRateLimitFilter}'s {@code BookingRateLimitFilter} — it is throttled
     * per CALLER, never per source IP (which an authenticated attacker can rotate trivially and which
     * would incorrectly co-throttle unrelated CLIENTs sharing one NAT egress).
     *
     * <p>Sized deliberately small and hourly: a legitimate CLIENT self-deletes their account exactly
     * ONCE. 3/hour comfortably covers a legitimate retry after a transient failure (network blip, the
     * {@link com.beautica.user.ClientAccountDeletionService#MAX_FUTURE_BOOKINGS_PER_SELF_DELETE}
     * cap rejecting a first attempt while the client cancels bookings and retries) without leaving
     * meaningful headroom for scripted abuse of an irreversible, lock-holding cascade. Configurable
     * so integration tests can raise the cap.
     */
    @Value("${app.rate-limit.self-delete-capacity:3}")
    private long selfDeleteCapacity;

    private static final Duration SELF_DELETE_WINDOW = Duration.ofMinutes(60);

    /**
     * Phase 378 D10 — per-USER cap shared by the four booking-link mutations
     * ({@code POST /api/v1/booking-links/master/regenerate}, {@code DELETE /api/v1/booking-links/master},
     * {@code POST /api/v1/booking-links/salons/{salonId}/regenerate},
     * {@code DELETE /api/v1/booking-links/salons/{salonId}}), consumed by {@link BookingRateLimitFilter}.
     * Each successful regenerate burns a slug forever (tombstone) — the cap bounds tombstone flooding and
     * slug-space burn; legitimate use is a few times a year. Configurable so tests can pin it.
     */
    @Value("${app.rate-limit.booking-link-mutation-capacity:10}")
    private long bookingLinkMutationCapacity;

    private static final Duration BOOKING_LINK_MUTATION_WINDOW = Duration.ofHours(1);

    // Per-user cap for PUT /api/v1/masters/{masterId}/overrides/{date} (the schedule-override
    // write). Own bucket, deliberately NOT shared with bookingDeclineBuckets above (2026-07-26
    // product decision reversal, D6 — see that field's javadoc for why the two used to be one
    // bucket and no longer are).
    //
    // Sized for the mobile client's real fan-out, not for one logical action: a multi-day
    // save (e.g. a vacation) is expanded CLIENT-SIDE into one PUT per date, so a month-long
    // vacation is realistically ~31 consecutive requests from one actor in a single save flow.
    // 50/60s gives that legitimate worst case comfortable headroom (19 requests, ~60% margin) —
    // enough to also absorb the occasional 409-then-retry round trip (a PUT that 409s because a
    // booking was created between preview and confirm re-submits with cancelOverlapping=true) —
    // while still meaningfully bounding a scripted loop far beyond what any real save flow needs.
    // This is still a destructive bulk write (each request can mass-decline up to
    // ScheduleOverrideConflictService.MAX_CONFLICTS_PER_WRITE bookings), so it is throttled like
    // every other authenticated write in this class — just sized for its own fan-out pattern
    // rather than borrowed from a sibling bucket. Configurable so integration tests can raise
    // the cap.
    @Value("${app.rate-limit.schedule-override-write-capacity:50}")
    private long scheduleOverrideWriteCapacity;

    /**
     * Per-actor AGGREGATE decline-count budget for {@code PUT /api/v1/masters/{masterId}/overrides/{date}}
     * (2026-07-26 security audit finding 1 — MEDIUM). {@link #scheduleOverrideWriteCapacity} above and
     * {@code ScheduleOverrideConflictService.MAX_CONFLICTS_PER_WRITE} (100) are INDEPENDENT caps — one
     * bounds request frequency, the other bounds conflicts declined per request — so nothing bounds
     * their PRODUCT: an already-authorized ({@code canManageMasterSchedule}) but compromised account
     * could mass-decline on the order of 50 req/min &times; 100 conflicts/req = 5,000 {@code CONFIRMED}
     * bookings per minute across every master it manages, with D6 removing the one signal (a client
     * notification) that would otherwise surface the damage quickly. This bucket closes that gap by
     * charging {@code conflicts.size()} tokens per write (not the flat 1-per-request charge every other
     * bucket in this class uses) — see {@code ScheduleOverrideConflictService}'s consumption call,
     * placed in the same spot as its {@code MAX_CONFLICTS_PER_WRITE} check: before any decline executes,
     * all-or-nothing, nothing mutated on rejection.
     *
     * <p><b>Sizing arithmetic.</b> The legitimate worst case is a master saving a long vacation: the
     * mobile client expands a multi-day span into ONE {@code PUT} per date (see
     * {@link #scheduleOverrideWriteCapacity}'s javadoc), so a month-long holiday is realistically ~31
     * consecutive requests from one actor. Per date, the physical ceiling on a master's own confirmed
     * bookings is bounded by the calendar itself — a 10-hour working day at 20-minute slots is ~30
     * bookings, and {@code MAX_CONFLICTS_PER_WRITE} independently caps any single date at 100 regardless.
     * Taking the (deliberately unrealistic, upper-bound) case where EVERY one of the 31 dates is maximally
     * booked: 31 &times; 30 = 930 conflicts declined across the whole save flow. This bucket's capacity
     * (1500) clears that with the SAME ~61% headroom ratio {@link #scheduleOverrideWriteCapacity}
     * itself uses (50 vs. a 31-request legitimate worst case is also a ~61% margin: 50 / 31 &asymp; 1.61;
     * 1500 / 930 &asymp; 1.61) — comfortable room for the occasional 409-then-retry resubmit, while
     * remaining two orders of magnitude below the ~300,000 conflicts/hour (5,000/min &times; 60) the
     * uncapped product above would otherwise allow: an attacker sustaining the maximum per-request /
     * per-minute rate exhausts this budget in about 18 seconds (1500 &divide; 83.3 conflicts/sec) and is
     * then locked out of further schedule-override declines against this budget for the rest of the
     * hour, regardless of how many more {@code PUT} requests {@link #scheduleOverrideWriteCapacity}
     * would otherwise still allow.
     *
     * <p><b>Window (1 hour, not 1 minute).</b> A per-minute window would clip the legitimate vacation-save
     * burst described above if the mobile client fires its ~31 requests faster than tokens refill; a
     * longer, larger-capacity window absorbs that burst in full while still bounding sustained abuse — see
     * {@link #SCHEDULE_OVERRIDE_DECLINE_BUDGET_WINDOW}.
     *
     * <p><b>CRITICAL invariant (must never regress).</b> Bucket4j's {@code tryConsume(N)} can never
     * succeed when {@code N} exceeds the bucket's OWN capacity, even fully refilled — an earlier version
     * of this feature charged proportionally against a capacity-10 bucket and thereby PERMANENTLY 429'd
     * any override declining 11+ bookings. This capacity (1500) MUST exceed
     * {@code ScheduleOverrideConflictService.MAX_CONFLICTS_PER_WRITE} (100) so a single maximal
     * legitimate request (100 conflicts) can always be satisfied by a full bucket — pinned against the
     * production default by {@code ScheduleOverrideConflictServiceTest
     * #should_allowSingleRequestDecliningMaxConflictsPerWrite_when_budgetBucketIsFull} and enforced at
     * boot for ANY configured value (not just the default) by
     * {@link #validateScheduleOverrideDeclineBudgetCapacity()}, pinned by
     * {@code RateLimitConfigTest#should_failStartup_when_declineBudgetCapacityDoesNotExceedMaxConflictsPerWrite}.
     * Configurable so integration tests can raise the cap.
     */
    @Value("${app.rate-limit.schedule-override-decline-budget-capacity:1500}")
    private long scheduleOverrideDeclineBudgetCapacity;

    /** See {@link #scheduleOverrideDeclineBudgetCapacity}'s javadoc for why 1 hour, not 1 minute. */
    private static final Duration SCHEDULE_OVERRIDE_DECLINE_BUDGET_WINDOW = Duration.ofHours(1);

    /**
     * Boot-time guard for the CRITICAL invariant documented on
     * {@link #scheduleOverrideDeclineBudgetCapacity}: that field's capacity MUST exceed
     * {@link ScheduleOverrideConflictService#MAX_CONFLICTS_PER_WRITE} (100), because Bucket4j's
     * {@code tryConsume(N)} can never succeed for {@code N} greater than the bucket's OWN capacity,
     * even fully refilled. Both existing pin tests (this class's and
     * {@code ScheduleOverrideConflictServiceTest}'s) only ever exercise the hardcoded default (1500)
     * reflected into the field — neither reads whatever value is ACTUALLY configured at runtime — so
     * an operator setting {@code app.rate-limit.schedule-override-decline-budget-capacity} (e.g. via a
     * Railway env var) to anything at or below 100 would silently and PERMANENTLY 429 every legitimate
     * schedule-override write that declines 51-100 conflicts, with no test catching it. This method
     * fails application startup instead, referencing
     * {@link ScheduleOverrideConflictService#MAX_CONFLICTS_PER_WRITE} directly (never a duplicated
     * literal) so the guard cannot itself drift from the value it protects.
     */
    @PostConstruct
    void validateScheduleOverrideDeclineBudgetCapacity() {
        int maxConflictsPerWrite = ScheduleOverrideConflictService.MAX_CONFLICTS_PER_WRITE;
        if (scheduleOverrideDeclineBudgetCapacity <= maxConflictsPerWrite) {
            throw new IllegalStateException(
                    ("app.rate-limit.schedule-override-decline-budget-capacity is %d, but it must be "
                            + "strictly greater than ScheduleOverrideConflictService.MAX_CONFLICTS_PER_WRITE "
                            + "(%d). Bucket4j's tryConsume(N) can never succeed for N greater than a bucket's "
                            + "own capacity, even fully refilled, so a decline-budget capacity at or below "
                            + "the per-write conflict cap would permanently reject (HTTP 429) any legitimate "
                            + "schedule-override write that declines more conflicts than the configured "
                            + "capacity allows. Raise "
                            + "app.rate-limit.schedule-override-decline-budget-capacity to a value strictly "
                            + "greater than %d.")
                            .formatted(scheduleOverrideDeclineBudgetCapacity, maxConflictsPerWrite, maxConflictsPerWrite));
        }
    }

    // 5-minute eviction grace past the rate-limit window so a bucket entry is not
    // evicted the instant its window rolls over (avoids a false-start on the very
    // next request). Shared by every windowed bucket below.
    private static final Duration EVICTION_GRACE = Duration.ofMinutes(5);

    @Bean
    public LoadingCache<String, Bucket> registerBuckets() {
        return bucketCache(DEFAULT_BUCKET_CACHE_SIZE, STANDARD_EVICTION, registerCapacity, ONE_MINUTE);
    }

    @Bean
    public LoadingCache<String, Bucket> loginBuckets() {
        return bucketCache(DEFAULT_BUCKET_CACHE_SIZE, STANDARD_EVICTION, loginCapacity, ONE_MINUTE);
    }

    @Bean
    public LoadingCache<String, Bucket> refreshBuckets() {
        return bucketCache(DEFAULT_BUCKET_CACHE_SIZE, STANDARD_EVICTION, refreshCapacity, ONE_MINUTE);
    }

    @Bean
    public LoadingCache<String, Bucket> slotsBuckets() {
        return bucketCache(DEFAULT_BUCKET_CACHE_SIZE, STANDARD_EVICTION, slotsCapacity, ONE_MINUTE);
    }

    @Bean
    public LoadingCache<String, Bucket> catalogueBrowseBuckets() {
        return bucketCache(DEFAULT_BUCKET_CACHE_SIZE, STANDARD_EVICTION, catalogueBrowseCapacity, ONE_MINUTE);
    }

    /**
     * Per-IP ceiling (see {@link #catalogueBrowseAuthenticatedIpCapacity}) for Bearer-carrying
     * callers of the catalogue-browse / public-profile GETs, consumed by {@link BookingRateLimitFilter}
     * for authenticated principals only.
     */
    @Bean
    public LoadingCache<String, Bucket> catalogueBrowseAuthenticatedIpBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE, STANDARD_EVICTION, catalogueBrowseAuthenticatedIpCapacity, ONE_MINUTE);
    }

    /**
     * Per-user bucket (see {@link #catalogueBrowsePrincipalCapacity}) for authenticated callers of
     * the catalogue-browse / public-profile GETs, consumed by {@link BookingRateLimitFilter}.
     */
    @Bean
    public LoadingCache<String, Bucket> catalogueBrowsePrincipalBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE, STANDARD_EVICTION, catalogueBrowsePrincipalCapacity, ONE_MINUTE);
    }

    /**
     * Per-user bucket (see {@link #salonMasterServicesReadCapacity}) for the authenticated
     * salon-master-services management read, consumed by {@link BookingRateLimitFilter}.
     */
    @Bean
    public LoadingCache<String, Bucket> salonMasterServicesReadBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE, STANDARD_EVICTION, salonMasterServicesReadCapacity, ONE_MINUTE);
    }

    /**
     * Per-user bucket (see {@link #salonBoardReadCapacity}) for the three expensive authenticated
     * salon-board reads, consumed by {@link BookingRateLimitFilter}.
     */
    @Bean
    public LoadingCache<String, Bucket> salonBoardReadBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE, STANDARD_EVICTION, salonBoardReadCapacity, ONE_MINUTE);
    }

    /**
     * Per-user bucket (see {@link #notificationFeedCapacity}) shared by all four in-app
     * notification feed endpoints, consumed by {@link BookingRateLimitFilter}.
     */
    @Bean
    public LoadingCache<String, Bucket> notificationFeedBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE, STANDARD_EVICTION, notificationFeedCapacity, ONE_MINUTE);
    }

    /** Per-user bucket (see {@link #favoritesReadCapacity}) shared by the wish-list reads, consumed by {@link BookingRateLimitFilter}. */
    @Bean
    public LoadingCache<String, Bucket> favoritesReadBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE, STANDARD_EVICTION, favoritesReadCapacity, ONE_MINUTE);
    }

    /**
     * Per-user bucket (see {@link #providerClientReadCapacity}) shared by the twelve provider client reads, consumed
     * by {@link BookingRateLimitFilter}.
     */
    @Bean
    public LoadingCache<String, Bucket> providerClientReadBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE, STANDARD_EVICTION, providerClientReadCapacity, ONE_MINUTE);
    }

    /**
     * Per-user bucket (see {@link #contentReportCapacity}) consumed by {@code ContentReportService} (bound by
     * field name {@code contentReportBuckets}). {@code expireAfterAccess} gives the usual 5-minute grace past the
     * 24-hour window.
     */
    @Bean
    public LoadingCache<String, Bucket> contentReportBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                CONTENT_REPORT_WINDOW.plus(EVICTION_GRACE),
                contentReportCapacity,
                CONTENT_REPORT_WINDOW);
    }

    /**
     * Per-user bucket (see {@link #clientBlockWriteCapacity}) consumed by {@code ClientBlockService}.
     * {@code expireAfterAccess} gives the usual 5-minute grace past the 1-hour window.
     */
    @Bean
    public LoadingCache<String, Bucket> clientBlockWriteBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                CLIENT_BLOCK_WRITE_WINDOW.plus(EVICTION_GRACE),
                clientBlockWriteCapacity,
                CLIENT_BLOCK_WRITE_WINDOW);
    }

    /** Per-user bucket (see {@link #datedSearchCapacity}) consumed by {@code DatedSearchLimiter}. */
    @Bean
    public LoadingCache<String, Bucket> datedSearchBuckets() {
        return bucketCache(DEFAULT_BUCKET_CACHE_SIZE, STANDARD_EVICTION, datedSearchCapacity, ONE_MINUTE);
    }

    /** Phase 757 D6 — one gate per instance: who may compute a dated search. */
    @Bean
    public DatedSearchGate datedSearchGate(ObjectProvider<DatedSearchRefusals> refusals) {
        // Absent only where this config is loaded alone (rate-limit tests); resolved once, here.
        DatedSearchRefusals reporter = refusals.getIfAvailable();
        return new DatedSearchGate(reporter == null ? refusal -> { } : reporter::gateRefused);
    }

    @Bean
    public LoadingCache<String, Bucket> deviceTokenBuckets() {
        return bucketCache(DEFAULT_BUCKET_CACHE_SIZE, STANDARD_EVICTION, deviceTokenCapacity, ONE_MINUTE);
    }

    @Bean
    public LoadingCache<String, Bucket> mediaUploadBuckets() {
        return bucketCache(DEFAULT_BUCKET_CACHE_SIZE, STANDARD_EVICTION, mediaUploadCapacity, ONE_MINUTE);
    }

    /** Phase 618 (MED-52): per-USER portfolio add/delete bucket, consumed by {@link BookingRateLimitFilter}. */
    @Bean
    public LoadingCache<String, Bucket> portfolioUploadUserBuckets(ObjectProvider<TimeMeter> timeMeter) {
        return portfolioBuckets(portfolioUploadUserCapacity, Duration.ofMinutes(portfolioUploadRefillMinutes),
                timeMeter.getIfAvailable(() -> TimeMeter.SYSTEM_NANOTIME));
    }

    /** Phase 622 (D12): per-USER bucket shared by all 4 client-note writes, consumed by {@link BookingRateLimitFilter}. */
    @Bean
    public LoadingCache<String, Bucket> clientNoteWriteBuckets(ObjectProvider<TimeMeter> timeMeter) {
        return portfolioBuckets(clientNoteWriteCapacity, Duration.ofMinutes(clientNoteWriteRefillMinutes),
                timeMeter.getIfAvailable(() -> TimeMeter.SYSTEM_NANOTIME));
    }

    /** B673 (D8, S1): per-(account, network) bucket of the identity link / unlink POSTs, consumed by {@link BookingRateLimitFilter}. */
    @Bean
    public LoadingCache<String, Bucket> identityWriteUserBuckets() {
        return bucketCache(DEFAULT_BUCKET_CACHE_SIZE, IDENTITY_WRITE_WINDOW.plus(EVICTION_GRACE),
                IDENTITY_WRITE_CAPACITY, IDENTITY_WRITE_WINDOW);
    }

    /** Phase 772 (D23): {@code POST /users/me/telegram/link-token}, per account. */
    @Bean
    public LoadingCache<String, Bucket> accountTelegramLinkBuckets() {
        return bucketCache(DEFAULT_BUCKET_CACHE_SIZE, ACCOUNT_TELEGRAM_WRITE_WINDOW.plus(EVICTION_GRACE),
                ACCOUNT_TELEGRAM_LINK_CAPACITY, ACCOUNT_TELEGRAM_WRITE_WINDOW);
    }

    /** Phase 772 (D23): {@code DELETE /users/me/telegram}, per account. */
    @Bean
    public LoadingCache<String, Bucket> accountTelegramSwitchOffBuckets() {
        return bucketCache(DEFAULT_BUCKET_CACHE_SIZE, ACCOUNT_TELEGRAM_WRITE_WINDOW.plus(EVICTION_GRACE),
                ACCOUNT_TELEGRAM_SWITCH_OFF_CAPACITY, ACCOUNT_TELEGRAM_WRITE_WINDOW);
    }

    /** Phase 772 (D23): {@code GET /users/me/telegram}, per account. */
    @Bean
    public LoadingCache<String, Bucket> accountTelegramReadBuckets() {
        return bucketCache(DEFAULT_BUCKET_CACHE_SIZE, ACCOUNT_TELEGRAM_READ_WINDOW.plus(EVICTION_GRACE),
                ACCOUNT_TELEGRAM_READ_CAPACITY, ACCOUNT_TELEGRAM_READ_WINDOW);
    }

    /** Phase 618 (MED-52): per-IP backstop for portfolio add/delete, consumed by {@code AuthRateLimitFilter}. */
    @Bean
    public LoadingCache<String, Bucket> portfolioUploadIpBuckets(ObjectProvider<TimeMeter> timeMeter) {
        return portfolioBuckets(portfolioUploadIpCapacity, Duration.ofMinutes(portfolioUploadRefillMinutes),
                timeMeter.getIfAvailable(() -> TimeMeter.SYSTEM_NANOTIME));
    }

    /**
     * Greedy-refill bucket cache for the portfolio limits (one token per {@code period / capacity}, so a 429's
     * Retry-After is a few seconds, never a whole window). Static so the filters' non-Spring constructors build
     * the identical shape.
     */
    public static LoadingCache<String, Bucket> portfolioBuckets(long capacity, Duration period) {
        return portfolioBuckets(capacity, period, TimeMeter.SYSTEM_NANOTIME);
    }

    /**
     * Same as {@link #portfolioBuckets(long, Duration)} with an injectable {@link TimeMeter}: production uses the
     * system nano clock (the default); tests register a {@code TimeMeter} bean to freeze or advance refill time.
     */
    public static LoadingCache<String, Bucket> portfolioBuckets(long capacity, Duration period, TimeMeter timeMeter) {
        return Caffeine.newBuilder()
                .maximumSize(DEFAULT_BUCKET_CACHE_SIZE)
                .expireAfterAccess(period.plusMinutes(5))
                .build(key -> Bucket.builder()
                        .withCustomTimePrecision(timeMeter)
                        .addLimit(bandwidthGreedyOf(capacity, period))
                        .build());
    }

    @Bean
    public LoadingCache<String, Bucket> verifyEmailBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                VERIFY_EMAIL_WINDOW.plus(EVICTION_GRACE),
                verifyEmailCapacity,
                VERIFY_EMAIL_WINDOW);
    }

    /**
     * Per-IP bucket for {@code POST /api/v1/auth/resend-verification}.
     *
     * <p>3 requests per 60-second window matches the per-account RESEND_COOLDOWN (60 s)
     * and is generous enough for a legitimate retry (network hiccup, paste error) while
     * blocking rapid volumetric abuse from a single IP. {@code expireAfterAccess(90 s)}
     * gives a 30-second grace past the window so the entry is not evicted the instant the
     * window rolls over.
     */
    @Bean
    public LoadingCache<String, Bucket> resendVerificationBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                Duration.ofSeconds(90),
                resendVerificationCapacity,
                RESEND_VERIFICATION_WINDOW);
    }

    /**
     * Per-IP bucket for {@code POST /api/v1/auth/forgot-password}.
     *
     * <p>Window is 60 minutes — matching the 1-hour token TTL. A user who exhausts
     * the budget at the start of a reset flow will be able to retry when the issued
     * token has expired, naturally forcing a fresh forgot-password request.
     *
     * <p>Kept deliberately separate from {@link #resetPasswordBuckets()} so that
     * exhausting the email-bomb surface here cannot deplete the reset-confirm budget
     * for a user sharing the same NAT egress IP.
     *
     * <p>{@code expireAfterAccess(65 min)} gives a 5-minute grace so the bucket entry
     * is not evicted the moment the window rolls over (avoids a false-start on the
     * very next request).
     */
    @Bean
    public LoadingCache<String, Bucket> forgotPasswordBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                PASSWORD_RESET_WINDOW.plus(EVICTION_GRACE),
                forgotPasswordCapacity,
                PASSWORD_RESET_WINDOW);
    }

    /**
     * Per-IP bucket for {@code POST /api/v1/auth/verify-password-reset-otp}.
     *
     * <p>Mirrors {@link #verifyEmailBuckets()}: 10 requests per 15-minute window per source
     * IP. Generous for a legitimate user re-typing a 6-digit code while still bounding
     * brute-force of the 1,000,000-value OTP space at the IP layer.
     */
    @Bean
    public LoadingCache<String, Bucket> verifyPasswordResetOtpBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                VERIFY_PASSWORD_RESET_OTP_WINDOW.plus(EVICTION_GRACE),
                verifyPasswordResetOtpCapacity,
                VERIFY_PASSWORD_RESET_OTP_WINDOW);
    }

    /**
     * Per-IP bucket for {@code POST /api/v1/users/me/change-password/request-otp}.
     *
     * <p>Mirrors {@link #forgotPasswordBuckets()}: 3 requests per 60-minute window per source
     * IP — every successful request emails an OTP, so this is the same email-bomb surface,
     * just for the authenticated "change password from settings" entry point. Kept as its
     * own bucket (not shared with {@link #forgotPasswordBuckets()}) so a NAT-shared client
     * exhausting one flow's budget cannot lock out the other.
     */
    @Bean
    public LoadingCache<String, Bucket> changePasswordOtpBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                PASSWORD_RESET_WINDOW.plus(EVICTION_GRACE),
                changePasswordOtpCapacity,
                PASSWORD_RESET_WINDOW);
    }

    /**
     * Per-IP bucket for {@code PATCH /api/v1/independent-masters/me/profile}.
     *
     * <p>Cap: 10 requests per 60-second window per source IP. An authenticated
     * user with a valid JWT can send at most 10 profile-update writes per minute;
     * beyond that the bucket returns 429. This prevents sustained cache churn
     * ({@code master-detail-by-user} / {@code master-by-user} evictions) and
     * unbounded DB dirty-checking flushes without impacting legitimate usage.
     *
     * <p>IP-keyed (not user-keyed) for consistency with existing buckets: JWT
     * parsing happens in {@link com.beautica.auth.JwtAuthenticationFilter} which
     * runs after this filter, so the principal is not yet available here.
     */
    @Bean
    public LoadingCache<String, Bucket> profileUpdateBuckets() {
        return bucketCache(DEFAULT_BUCKET_CACHE_SIZE, STANDARD_EVICTION, profileUpdateCapacity, ONE_MINUTE);
    }

    /**
     * Per-IP bucket for {@code POST /api/v1/auth/reset-password}.
     *
     * <p>Decoupled from {@link #forgotPasswordBuckets()} (SEC fix): coupling the two
     * paths to one bucket meant a NAT-shared client spamming forgot-password could
     * lock out their own reset-password submit. reset-password sends no email, so a
     * higher cap (10/hr) carries no spam risk and tolerates legitimate new-password
     * typo retries against a single emailed token.
     *
     * <p>Same 60-minute window + 5-minute eviction grace as forgot-password.
     */
    @Bean
    public LoadingCache<String, Bucket> resetPasswordBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                PASSWORD_RESET_WINDOW.plus(EVICTION_GRACE),
                resetPasswordCapacity,
                PASSWORD_RESET_WINDOW);
    }

    /**
     * Per-IP bucket for {@code POST /api/v1/service-categories/requests}.
     *
     * <p>Cap: 5 requests per 60-minute window per source IP. Every successful
     * request triggers an admin notification email, so this is an inbox-flood
     * surface; the low cap mirrors the forgot-password email-bomb posture.
     * {@code expireAfterAccess(65 min)} gives a 5-minute grace past the window so
     * the entry is not evicted the instant the window rolls over.
     */
    @Bean
    public LoadingCache<String, Bucket> categoryRequestBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                CATEGORY_REQUEST_WINDOW.plus(EVICTION_GRACE),
                categoryRequestCapacity,
                CATEGORY_REQUEST_WINDOW);
    }

    /**
     * Per-IP bucket shared by the four retired (B545, 410) admin review-decision POSTs. See
     * {@link #reviewDecisionCapacity}. {@code expireAfterAccess(65 min)} gives a 5-minute grace
     * past the window.
     */
    @Bean
    public LoadingCache<String, Bucket> reviewDecisionBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                REVIEW_DECISION_WINDOW.plus(EVICTION_GRACE),
                reviewDecisionCapacity,
                REVIEW_DECISION_WINDOW);
    }

    /**
     * Per-IP bucket for the two retired (B545, 410) admin review GET links. See {@link #reviewPageCapacity}; separate
     * from {@link #reviewDecisionBuckets()}.
     */
    @Bean
    public LoadingCache<String, Bucket> reviewPageBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                REVIEW_PAGE_WINDOW.plus(EVICTION_GRACE),
                reviewPageCapacity,
                REVIEW_PAGE_WINDOW);
    }

    /** Phase 414 D13 — per-IP bucket for {@code GET /api/v1/moderation/actions/{token}}. */
    @Bean
    public LoadingCache<String, Bucket> moderationActionPageBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                MODERATION_ACTION_WINDOW.plus(EVICTION_GRACE),
                moderationActionPageCapacity,
                MODERATION_ACTION_WINDOW);
    }

    /** Phase 414 D13 — per-IP bucket for {@code POST /api/v1/moderation/actions/confirm}; separate from the page's. */
    @Bean
    public LoadingCache<String, Bucket> moderationActionDecisionBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                MODERATION_ACTION_WINDOW.plus(EVICTION_GRACE),
                moderationActionDecisionCapacity,
                MODERATION_ACTION_WINDOW);
    }

    /**
     * Per-IP bucket for {@code POST /api/v1/service-types/suggest}.
     *
     * <p>Cap: 5 requests per 60-minute window per source IP. Every successful
     * suggestion triggers an admin notification email, so this is an inbox-flood
     * surface; the low cap mirrors the {@link #categoryRequestBuckets()} posture.
     * {@code expireAfterAccess(65 min)} gives a 5-minute grace past the window so
     * the entry is not evicted the instant the window rolls over.
     */
    @Bean
    public LoadingCache<String, Bucket> suggestServiceTypeBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                SUGGEST_SERVICE_TYPE_WINDOW.plus(EVICTION_GRACE),
                suggestServiceTypeCapacity,
                SUGGEST_SERVICE_TYPE_WINDOW);
    }

    /**
     * Per-IP bucket for the two bulk-service-create endpoints
     * ({@code POST .../services/bulk}).
     *
     * <p>Cap: 10 requests per 60-second window per source IP — matching the other
     * authenticated write buckets ({@link #mediaUploadBuckets()},
     * {@link #profileUpdateBuckets()}, {@link #deviceTokenBuckets()}). Each request can
     * carry up to 100 items whose validation (type resolution, category checks,
     * persistence) runs in full on every call — the path is additive, so no cheap
     * precondition short-circuits a repeat caller. An unthrottled token-holder is
     * therefore a DoS amplifier; the low cap removes that lever while staying generous
     * for a legitimate retry.
     *
     * <p>IP-keyed (not user-keyed) for consistency with every other bucket in this
     * filter: JWT parsing happens in
     * {@link com.beautica.auth.JwtAuthenticationFilter} which runs after this filter.
     */
    @Bean
    public LoadingCache<String, Bucket> bulkServiceSetupBuckets() {
        return bucketCache(DEFAULT_BUCKET_CACHE_SIZE, STANDARD_EVICTION, bulkServiceSetupCapacity, ONE_MINUTE);
    }

    /**
     * Per-IP bucket for the SINGLE-item service write endpoints on
     * {@code ServiceController} — the create/update/delete/photo routes that are not the
     * {@code /bulk} pair (see {@link #serviceWriteCapacity}'s javadoc for the full route list,
     * why this is not shared with {@link #bulkServiceSetupBuckets()}, and the 60/min arithmetic).
     *
     * <p>Cap: 60 requests per 60-second window per source IP. Before this bucket these routes had
     * no throttle at all, which made single-create a strictly better row-growth lever than the
     * bulk endpoint the {@link #bulkServiceSetupBuckets()} cap was sized to bound.
     *
     * <p>IP-keyed (not user-keyed) for consistency with every other bucket in this filter: JWT
     * parsing happens in {@link com.beautica.auth.JwtAuthenticationFilter}, which runs after
     * {@code AuthRateLimitFilter}.
     */
    @Bean
    public LoadingCache<String, Bucket> serviceWriteBuckets() {
        return bucketCache(DEFAULT_BUCKET_CACHE_SIZE, STANDARD_EVICTION, serviceWriteCapacity, ONE_MINUTE);
    }

    /**
     * Per-IP bucket for {@code GET /api/v1/auth/invite/validate}. See
     * {@link #inviteValidateCapacity}'s field javadoc for sizing and for why this bucket is
     * {@code @Value}-configurable rather than built internally like its sibling
     * {@code salonInviteBuckets} in {@code AuthRateLimitFilter}.
     * {@code expireAfterAccess} gives a 5-minute grace past the 60-second window so a bucket
     * entry is not evicted the instant the window rolls over.
     */
    @Bean
    public LoadingCache<String, Bucket> inviteValidateBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                INVITE_VALIDATE_WINDOW.plus(EVICTION_GRACE),
                inviteValidateCapacity,
                INVITE_VALIDATE_WINDOW);
    }

    /**
     * Per-IP bucket for {@code POST /api/v1/auth/invite/accept}. See
     * {@link #inviteAcceptCapacity}'s field javadoc for sizing and for why this bucket is
     * {@code @Value}-configurable rather than built internally. {@code expireAfterAccess} gives
     * a 5-minute grace past the 15-minute window so a bucket entry is not evicted the instant
     * the window rolls over.
     */
    @Bean
    public LoadingCache<String, Bucket> inviteAcceptBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                INVITE_ACCEPT_WINDOW.plus(EVICTION_GRACE),
                inviteAcceptCapacity,
                INVITE_ACCEPT_WINDOW);
    }

    /**
     * Per-IP bucket for {@code POST /api/v1/auth/invite}. See {@link #inviteCapacity}'s field
     * comment for sizing. {@code expireAfterAccess} gives a 5-minute grace past the 60-second
     * window so a bucket entry is not evicted the instant the window rolls over.
     */
    @Bean
    public LoadingCache<String, Bucket> inviteBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                INVITE_WINDOW.plus(EVICTION_GRACE),
                inviteCapacity,
                INVITE_WINDOW);
    }

    /**
     * Per-IP bucket for {@code POST /api/v1/support/contact}.
     *
     * <p>Cap: 5 requests per 60-minute window per source IP. Every successful request
     * sends an email to the fixed support inbox, so this is an email-bomb / outbound-quota
     * surface; the low cap mirrors the {@link #categoryRequestBuckets()} and
     * {@link #suggestServiceTypeBuckets()} posture. {@code expireAfterAccess(65 min)} gives
     * a 5-minute grace past the window so the entry is not evicted the instant the window
     * rolls over.
     */
    @Bean
    public LoadingCache<String, Bucket> supportContactBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                SUPPORT_CONTACT_WINDOW.plus(EVICTION_GRACE),
                supportContactCapacity,
                SUPPORT_CONTACT_WINDOW);
    }

    /**
     * Phase 406 D4 — per-IP bucket for rejected Telegram webhook calls (bad / missing secret), consumed by
     * {@code TelegramWebhookSecretVerifier}, not by a filter: only the verifier knows whether the secret matched, and
     * a filter-level bucket would also count Telegram's own authenticated deliveries. Built only while the channel
     * is on ({@link TelegramEnabledCondition}); its sole consumer, the verifier, has the same condition.
     */
    @Bean
    @Conditional(TelegramEnabledCondition.class)
    public LoadingCache<String, Bucket> telegramWebhookRejectBuckets() {
        return bucketCache(
                TELEGRAM_WEBHOOK_REJECT_BUCKET_CACHE_SIZE,
                ONE_MINUTE.plus(EVICTION_GRACE),
                telegramWebhookCapacity,
                ONE_MINUTE);
    }

    /** Phase 407 D5 — per-IP bucket for {@code POST /api/v1/book/telegram/link-token} (AuthRateLimitFilter). */
    @Bean
    public LoadingCache<String, Bucket> telegramLinkIssueBuckets() {
        return bucketCache(
                TELEGRAM_LINK_IP_BUCKET_CACHE_SIZE,
                TELEGRAM_LINK_WINDOW.plus(EVICTION_GRACE),
                telegramLinkCapacity,
                TELEGRAM_LINK_WINDOW);
    }

    /**
     * Phase 407 D5 — per-cancel-token-hash bucket for {@code POST /api/v1/book/telegram/link-token}, consumed by
     * {@code GuestTelegramLinkService} (the token travels in the body). Keyed on the SHA-256 hex, never the raw token.
     */
    @Bean
    public LoadingCache<String, Bucket> telegramLinkTokenBuckets() {
        return bucketCache(
                TELEGRAM_LINK_TOKEN_BUCKET_CACHE_SIZE,
                TELEGRAM_LINK_WINDOW.plus(EVICTION_GRACE),
                telegramLinkTokenCapacity,
                TELEGRAM_LINK_WINDOW);
    }

    /** Phase 407 D5 — per-IP bucket shared by {@code POST /api/v1/book/telegram/status} and {@code /unlink}. */
    @Bean
    public LoadingCache<String, Bucket> telegramLinkReadBuckets() {
        return bucketCache(
                TELEGRAM_LINK_IP_BUCKET_CACHE_SIZE,
                TELEGRAM_LINK_WINDOW.plus(EVICTION_GRACE),
                telegramLinkReadCapacity,
                TELEGRAM_LINK_WINDOW);
    }

    /**
     * Per-IP bucket for {@code POST /api/v1/book/otp/send}.
     *
     * <p>Cap: 3 requests per 15-minute window per source IP — matching the per-phone
     * service-layer cap in {@code PhoneOtpService} so neither layer is the looser of the
     * two. Each successful request sends a billable SMS, so this is an SMS-bomb /
     * outbound-quota surface guarded at the IP layer (the per-phone check guards a single
     * number; this guards a single network identity rotating phones).
     * {@code expireAfterAccess(20 min)} gives a 5-minute grace past the window so the
     * entry is not evicted the instant the window rolls over.
     */
    @Bean
    public LoadingCache<String, Bucket> otpSendBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                OTP_SEND_WINDOW.plus(EVICTION_GRACE),
                otpSendCapacity,
                OTP_SEND_WINDOW);
    }

    /**
     * Per-USER bucket (see field javadoc above) shared by {@code POST /api/v1/bookings} and
     * {@code PATCH /api/v1/bookings/{bookingId}/reschedule}, consumed by
     * {@link com.beautica.booking.filter.BookingRateLimitFilter}. {@code expireAfterAccess}
     * gives a 5-minute grace past the 10-second window so a bucket entry is not evicted the
     * instant the window rolls over.
     */
    @Bean
    public LoadingCache<String, Bucket> bookingWriteBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                BOOKING_WRITE_WINDOW.plus(EVICTION_GRACE),
                bookingWriteCapacity,
                BOOKING_WRITE_WINDOW);
    }

    /**
     * Per-user bucket (see {@link #bookingDeclineCapacity} field javadoc) for
     * {@code PATCH /api/v1/bookings/{bookingId}/decline} and the per-service visit decline, consumed by
     * {@link com.beautica.booking.filter.BookingRateLimitFilter}'s flat one-token-per-request entry
     * charge. {@code expireAfterAccess} gives a 5-minute grace past the 60-second window so a bucket
     * entry is not evicted the instant the window rolls over.
     */
    @Bean
    public LoadingCache<String, Bucket> bookingDeclineBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                BOOKING_DECLINE_WINDOW.plus(EVICTION_GRACE),
                bookingDeclineCapacity,
                BOOKING_DECLINE_WINDOW);
    }

    /**
     * Per-user bucket (see {@link #staffBookingSmsCapacity} field javadoc) for {@code POST
     * /api/v1/masters/{masterId}/bookings} — the SMS-spend budget for the staff walk-in create,
     * consumed by {@link BookingRateLimitFilter}'s flat one-token-per-request entry charge.
     * {@code expireAfterAccess} gives a 5-minute grace past the 60-second window so a bucket entry
     * is not evicted the instant the window rolls over.
     */
    @Bean
    public LoadingCache<String, Bucket> staffBookingSmsBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                STAFF_BOOKING_SMS_WINDOW.plus(EVICTION_GRACE),
                staffBookingSmsCapacity,
                STAFF_BOOKING_SMS_WINDOW);
    }

    /** Per-staff-actor bucket (see {@link #staffWalkInCreateCapacity}); consumed by {@code WalkInCreateBudget}. */
    @Bean
    public LoadingCache<String, Bucket> staffWalkInCreateBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                STAFF_WALK_IN_CREATE_WINDOW.plus(EVICTION_GRACE),
                staffWalkInCreateCapacity,
                STAFF_WALK_IN_CREATE_WINDOW);
    }

    /**
     * Per-user bucket (see {@link #selfDeleteCapacity} field javadoc) for
     * {@code DELETE /api/v1/users/me}, consumed by {@link BookingRateLimitFilter}'s flat
     * one-token-per-request entry charge. {@code expireAfterAccess} gives a 5-minute grace past
     * the 60-minute window so a bucket entry is not evicted the instant the window rolls over.
     */
    @Bean
    public LoadingCache<String, Bucket> selfDeleteBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                SELF_DELETE_WINDOW.plus(EVICTION_GRACE),
                selfDeleteCapacity,
                SELF_DELETE_WINDOW);
    }

    /**
     * Per-user bucket (see {@link #bookingLinkMutationCapacity} field javadoc) for the four phase-378
     * booking-link mutations, consumed by {@link BookingRateLimitFilter}'s flat one-token-per-request entry
     * charge. {@code expireAfterAccess} gives a 5-minute grace past the 1-hour window.
     */
    @Bean
    public LoadingCache<String, Bucket> bookingLinkMutationBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                BOOKING_LINK_MUTATION_WINDOW.plus(EVICTION_GRACE),
                bookingLinkMutationCapacity,
                BOOKING_LINK_MUTATION_WINDOW);
    }

    /**
     * Per-user bucket (see {@link #scheduleOverrideWriteCapacity} field javadoc) for
     * {@code PUT /api/v1/masters/{masterId}/overrides/{date}}, consumed by
     * {@link com.beautica.booking.filter.BookingRateLimitFilter}'s flat one-token-per-request entry
     * charge — the SAME charging shape as every other bucket in this class; this route no longer
     * carries any additional proportional charge (see {@link #bookingDeclineCapacity}'s javadoc for
     * why that was removed). {@code expireAfterAccess} gives a 5-minute grace past the 60-second
     * window so a bucket entry is not evicted the instant the window rolls over.
     */
    @Bean
    public LoadingCache<String, Bucket> scheduleOverrideWriteBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                ONE_MINUTE.plus(EVICTION_GRACE),
                scheduleOverrideWriteCapacity,
                ONE_MINUTE);
    }

    /**
     * Per-actor bucket for {@link #scheduleOverrideDeclineBudgetCapacity} (security audit finding 1) —
     * consumed directly by {@code ScheduleOverrideConflictService}, NOT by {@link BookingRateLimitFilter}
     * (see that field's javadoc for why this cannot be a flat per-request filter charge). {@code
     * expireAfterAccess} gives a 5-minute grace past the 1-hour window so a bucket entry is not evicted
     * the instant the window rolls over.
     */
    @Bean
    public LoadingCache<String, Bucket> scheduleOverrideDeclineBudgetBuckets() {
        return bucketCache(
                DEFAULT_BUCKET_CACHE_SIZE,
                SCHEDULE_OVERRIDE_DECLINE_BUDGET_WINDOW.plus(EVICTION_GRACE),
                scheduleOverrideDeclineBudgetCapacity,
                SCHEDULE_OVERRIDE_DECLINE_BUDGET_WINDOW);
    }

    /**
     * {@link BookingRateLimitFilter} — declared here as an explicit {@code @Bean} rather than
     * annotated {@code @Component}, deliberately co-located with the {@link #bookingWriteBuckets()}
     * / {@link #bookingDeclineBuckets()} {@link LoadingCache} beans it consumes.
     *
     * <p><b>Why not {@code @Component}:</b> {@code @WebMvcTest} includes
     * {@link jakarta.servlet.Filter} in its component-scan type filter, so a {@code @Component}
     * filter is auto-detected by EVERY narrow slice — but this {@code @Configuration}, which
     * supplies the filter's buckets, is not loaded by a slice. That mismatch is what made every
     * unprotected slice fail to refresh with {@code No qualifying bean of type
     * LoadingCache<String, Bucket>} (e.g. {@code InternalApiKeyFilterTest},
     * {@code InternalCategoryControllerTest}). Binding filter + buckets into one non-scanned
     * {@code @Configuration} makes them all-or-nothing and therefore safe by construction: the
     * full application context loads all of them — so the production per-user rate limits that
     * close the advisory-lock connection-pool-exhaustion DoS, the guest-decline-SMS mass-burst
     * DoS, AND the schedule-override bulk-write DoS remain fully active and unchanged — while a
     * slice loads none of them and refreshes cleanly, with no per-test mock or import needed.
     */
    @Bean
    public BookingRateLimitFilter bookingRateLimitFilter(ObjectMapper objectMapper,
                                                        ObjectProvider<TimeMeter> portfolioTimeMeter,
                                                        ClientIpResolver clientIpResolver,
                                                        ObjectProvider<RateLimitRefusals> rateLimitRefusals) {
        // Direct call (not a LoadingCache<String, Bucket> parameter): this class declares many
        // beans of that exact generic type, so injecting by type would be ambiguous and resolve
        // only by lucky parameter-name matching. @Configuration is CGLIB-proxied, so this returns
        // the same bookingWriteBuckets/bookingDeclineBuckets/scheduleOverrideWriteBuckets
        // singletons — unambiguous by construction.
        return new BookingRateLimitFilter(
                bookingWriteBuckets(), bookingDeclineBuckets(), scheduleOverrideWriteBuckets(),
                staffBookingSmsBuckets(), selfDeleteBuckets(), salonMasterServicesReadBuckets(),
                salonBoardReadBuckets(), notificationFeedBuckets(), catalogueBrowsePrincipalBuckets(),
                catalogueBrowseBuckets(), catalogueBrowseAuthenticatedIpBuckets(), bookingLinkMutationBuckets(),
                providerClientReadBuckets(), favoritesReadBuckets(), portfolioUploadUserBuckets(portfolioTimeMeter),
                clientNoteWriteBuckets(portfolioTimeMeter), identityWriteUserBuckets(), accountTelegramLinkBuckets(),
                accountTelegramSwitchOffBuckets(), accountTelegramReadBuckets(), clientIpResolver, objectMapper,
                rateLimitRefusals.getIfAvailable());
    }

    /**
     * Shared builder for every per-IP {@link Bucket} cache in this filter. Each bean
     * keeps its OWN security-critical {@code capacity} / {@code refillPeriod} (the rate
     * limit) and its OWN {@code maxSize} / {@code evictAfterAccess} (Caffeine eviction
     * tuning); only the Caffeine + Bucket4j construction boilerplate is shared here.
     */
    private LoadingCache<String, Bucket> bucketCache(
            long maxSize, Duration evictAfterAccess, long capacity, Duration refillPeriod) {
        return Caffeine.newBuilder()
                .maximumSize(maxSize)
                .expireAfterAccess(evictAfterAccess)
                .build(key -> Bucket.builder()
                        .addLimit(bandwidthOf(capacity, refillPeriod))
                        .build());
    }

    /** Greedy twin of {@link #bandwidthOf}: tokens trickle back continuously instead of all at once per period. */
    static Bandwidth bandwidthGreedyOf(long capacity, Duration period) {
        return BandwidthBuilder.builder()
                .capacity(capacity)
                .refillGreedy(capacity, period)
                .build();
    }

    private Bandwidth bandwidthOf(long capacity, Duration period) {
        return BandwidthBuilder.builder()
                .capacity(capacity)
                .refillIntervally(capacity, period)
                .build();
    }
}
