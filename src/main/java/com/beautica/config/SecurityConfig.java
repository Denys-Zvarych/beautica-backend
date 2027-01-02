package com.beautica.config;

import com.beautica.auth.JwtAuthenticationFilter;
import com.beautica.auth.filter.AuthRateLimitFilter;
import com.beautica.booking.filter.BookingRateLimitFilter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.access.AccessDeniedHandlerImpl;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.firewall.RequestRejectedHandler;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.List;
import java.util.UUID;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);

    /** BCrypt cost factor; {@code AuthService.DUMMY_PASSWORD_HASH} must be hashed at the same cost. */
    public static final int BCRYPT_STRENGTH = 10;

    /**
     * Phase 414: the moderation-action confirm form (moderation-action-confirm.html) posts here. Own CORS entry that
     * admits ONLY the API's public origin (the page is served by this backend; the website never posts here).
     */
    private static final String MODERATION_ACTION_CONFIRM_PATH = "/api/v1/moderation/actions/confirm";

    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final AuthRateLimitFilter authRateLimitFilter;
    private final BookingRateLimitFilter bookingRateLimitFilter;
    private final InternalApiKeyFilter internalApiKeyFilter;
    private final Environment environment;
    private final PublicBaseUrlProperties publicBaseUrlProperties;

    @Value("${app.frontend.base-url}")
    private String frontendBaseUrl;

    public SecurityConfig(JwtAuthenticationFilter jwtAuthenticationFilter,
                          AuthRateLimitFilter authRateLimitFilter,
                          BookingRateLimitFilter bookingRateLimitFilter,
                          InternalApiKeyFilter internalApiKeyFilter,
                          Environment environment,
                          PublicBaseUrlProperties publicBaseUrlProperties) {
        this.publicBaseUrlProperties = publicBaseUrlProperties;
        this.jwtAuthenticationFilter = jwtAuthenticationFilter;
        this.authRateLimitFilter = authRateLimitFilter;
        this.bookingRateLimitFilter = bookingRateLimitFilter;
        this.internalApiKeyFilter = internalApiKeyFilter;
        this.environment = environment;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        boolean isDevProfile = environment.acceptsProfiles(Profiles.of("local | test"));
        // Staging keeps /api-docs public (mobile regen fetches the spec) but never swagger-ui.
        boolean exposeApiDocs = environment.acceptsProfiles(Profiles.of("local | test | staging"));

        var authorizeConfig = http
                .csrf(AbstractHttpConfigurer::disable)
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .sessionManagement(session ->
                        session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(unauthorizedEntryPoint())
                        .accessDeniedHandler(accessDeniedHandler()))
                .authorizeHttpRequests(auth -> {
                    // Phase 750 D1 — MUST stay FIRST. A server error in a filter is forwarded by the container to
                    // /error; refusing that forward turned every such 500 into a 401. A client cannot start an ERROR
                    // dispatch, and a direct GET /error still needs a login.
                    auth.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll();
                    auth.requestMatchers(
                            "/api/v1/auth/register",
                            "/api/v1/auth/register/independent-master",
                            // B514 (AUTH-41) — phone step of registration; the caller has no account yet.
                            "/api/v1/auth/register/phone/otp/send",
                            "/api/v1/auth/register/phone/otp/verify",
                            "/api/v1/auth/login",
                            // B672 (AUTH-98) — social sign-in: the caller has no session yet. Apple joins in B674.
                            "/api/v1/auth/social/google",
                            // B674 — Apple (built, flag-gated in the controller) and its server-to-server notifications.
                            "/api/v1/auth/social/apple",
                            "/api/v1/auth/social/apple/nonce",
                            "/api/v1/auth/apple/notifications",
                            "/api/v1/auth/social/register",
                            "/api/v1/auth/social/link-login",
                            "/api/v1/auth/refresh",
                            // B687 (D11): the refresh token in the body is the credential; a dead access token must
                            // not stop a device from signing out.
                            "/api/v1/auth/logout",
                            "/api/v1/auth/invite/accept",
                            "/api/v1/auth/verify-email",
                            "/api/v1/auth/resend-verification",
                            // Phase 11.2 / 11.3 / A3 — password-reset OTP flow is unauthenticated by
                            // design. The caller holds no JWT (that is why they are resetting the
                            // password). Deliberately does NOT include
                            // /api/v1/users/me/change-password/request-otp — that authenticated
                            // entry point must fall through to anyRequest().authenticated() below.
                            "/api/v1/auth/forgot-password",
                            "/api/v1/auth/verify-password-reset-otp",
                            "/api/v1/auth/reset-password"
                    ).permitAll();
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/auth/invite/validate").permitAll();
                    if (isDevProfile) {
                        auth.requestMatchers("/swagger-ui/**", "/swagger-ui.html").permitAll();
                    }
                    if (exposeApiDocs) {
                        auth.requestMatchers("/api-docs/**", "/api-docs").permitAll();
                    }
                    auth.requestMatchers(HttpMethod.GET, "/actuator/health").permitAll();
                    // Phase 668 D8: Railway deploy healthcheck group — exact path, no wildcard (outboxBacklog stays closed).
                    auth.requestMatchers(HttpMethod.GET, "/actuator/health/deploy").permitAll();
                    // Phase 795 D6: "was the morning mail sent" for UptimeRobot — exact path, one status word.
                    auth.requestMatchers(HttpMethod.GET, "/actuator/health/daily").permitAll();
                    // Audit cycle-3 (finding 3) — MUST stay ABOVE the "/salons/{salonId}" matcher
                    // below, for the same reason "/masters/me" and "/reviews/me" stay above their
                    // wildcard siblings: a PathPattern "{var}" matches ANY single segment, so
                    // "/api/v1/salons/{salonId}" pattern-matches the literal "/api/v1/salons/mine"
                    // too. Spring Security takes the FIRST matching rule, so without this line an
                    // anonymous request for an owner's full salon list is permitAll at the filter
                    // chain and @PreAuthorize("hasRole('SALON_OWNER')") (SalonController#getOwnedSalons)
                    // is its SOLE gate. MVC still routes "mine" to getOwnedSalons (a literal
                    // @GetMapping beats "/{salonId}"), so the mismatch stays invisible until method
                    // security is loosened or fails open. Defense in depth (§K): the chain rejects
                    // anonymous callers BEFORE the DispatcherServlet.
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/salons/mine").authenticated();
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/salons/{salonId}").permitAll();
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/salons/{salonId}/masters").permitAll();
                    // Audit fix (finding 5) — MUST stay ABOVE the "{masterId}" matcher below.
                    // A PathPattern "{var}" matches ANY single segment, so
                    // "/api/v1/masters/{masterId}" pattern-matches the literal
                    // "/api/v1/masters/me" as well. Spring Security takes the FIRST matching
                    // rule, so without this line the authenticated self-read GET /masters/me is
                    // permitAll at the filter-chain level and its @PreAuthorize is the SOLE gate
                    // — the endpoint Phase 265 just widened to SALON_OWNER. MVC still routes
                    // "me" to getMyProfile (a literal @GetMapping beats "/{masterId}"), so the
                    // mismatch is invisible until method security is loosened or fails open.
                    // Defense in depth (§K): the chain now rejects anonymous callers BEFORE the
                    // DispatcherServlet, instead of relying on the annotation alone.
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/masters/me").authenticated();
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/masters/{masterId}").permitAll();
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/masters/{masterId}/services").permitAll();
                    // Phase 8.10 — master review summary. Needs its own matcher: the
                    // "/masters/{masterId}/reviews" pattern below is an exact-segment-count
                    // match (no trailing **), so it does NOT cover the extra "/summary" segment.
                    // Mirrors the salon "/reviews/summary" precedent further down.
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/masters/{masterId}/reviews/summary").permitAll();
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/masters/{masterId}/reviews").permitAll();
                    // Audit cycle-2 (finding 4) — MUST stay ABOVE the "/reviews/**" matcher below,
                    // for the same reason "/masters/me" stays above "/masters/{masterId}": a
                    // trailing "**" matches "/api/v1/reviews/me" too, Spring Security takes the
                    // FIRST matching rule, and the self-read would then be permitAll at the filter
                    // chain with @PreAuthorize("hasRole('CLIENT')") (ReviewController#getMyReviews)
                    // as its SOLE gate. MVC still routes "me" to getMyReviews (a literal
                    // @GetMapping beats "/reviews/{reviewId}"), so the mismatch stays invisible
                    // until method security is loosened or fails open. Defense in depth (§K): the
                    // chain rejects anonymous callers BEFORE the DispatcherServlet. It matters more
                    // since V157 — a detached master's snapshotted name is reachable through this
                    // endpoint's review rows.
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/reviews/me").authenticated();
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/reviews/**").permitAll();
                    // Phase 13.6 (Public Salon Profile). "/reviews/summary" is registered
                    // BEFORE "/reviews" defensively; in practice PathPattern matching for
                    // "/api/v1/salons/{salonId}/reviews" is an exact-segment-count match (no
                    // trailing **), so it does not match the extra "/summary" segment either
                    // way — order does not actually change behaviour here.
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/salons/{salonId}/reviews/summary").permitAll();
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/salons/{salonId}/reviews").permitAll();
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/salons/{salonId}/services").permitAll();
                    // Phase 23.x — booking-flow master selection. Mirrors the same-domain public
                    // reads above (salon masters roster, master's service menu): clients browse
                    // bookable masters before authenticating to book.
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/salons/{salonId}/services/{serviceDefId}/masters").permitAll();
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/service-categories").permitAll();
                    // B539 / W050 — the approved category picker list {name, displayName, iconUrl} is public catalogue
                    // data (no id, requester or owner field); the website's booking pages read it anonymously for
                    // the category icons. Exact path, GET only; anonymous callers are throttled per IP on
                    // catalogueBrowseBuckets (AuthRateLimitFilter), the result is the sync=true approved-categories
                    // cache. POST /requests stays authenticated (role-gated).
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/service-categories/approved").permitAll();
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/service-types").permitAll();
                    // Phase 437 — app version compatibility config (env-backed, no PII, identical for every
                    // caller). Exact path; anonymous callers are throttled per IP on catalogueBrowseBuckets.
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/app/config").permitAll();
                    // B545 (SVC-61) — the retired emailed category-request review / approve / reject links. They
                    // stay anonymous so a link in an email sent before the deploy reaches the 410 «use the portal»
                    // page (RetiredCatalogRequestLinksController); the handlers read no token and take no decision.
                    // POST /requests (provider role-gated) is NOT listed here and falls through to
                    // anyRequest().authenticated(); GET /approved is public since B539 (above).
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/service-categories/requests/review/*").permitAll();
                    auth.requestMatchers(HttpMethod.POST, "/api/v1/service-categories/requests/approve").permitAll();
                    auth.requestMatchers(HttpMethod.POST, "/api/v1/service-categories/requests/reject").permitAll();
                    // B545 — the retired service-type suggestion links, same 410 treatment as above.
                    // POST /service-types/suggest (provider role-gated) is NOT listed and falls through to
                    // authenticated().
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/service-types/suggestions/review").permitAll();
                    auth.requestMatchers(HttpMethod.POST, "/api/v1/service-types/suggestions/approve").permitAll();
                    auth.requestMatchers(HttpMethod.POST, "/api/v1/service-types/suggestions/reject").permitAll();
                    // Phase 414 D14 — one-click moderation links from the support report e-mail. The single-use
                    // token (path segment on the GET, form field + confirm nonce on the POST) IS the credential.
                    // GET only renders a confirm page; only the POST acts. Exact shapes only: /internal/** stays
                    // behind X-Internal-Key.
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/moderation/actions/*").permitAll();
                    auth.requestMatchers(HttpMethod.POST, MODERATION_ACTION_CONFIRM_PATH).permitAll();
                    // Phase 10.4 KATOTTH locality reference reads — DELIBERATE
                    // public allow-list (not incidental). These three GETs
                    // expose only non-sensitive reference data (oblast/city/
                    // district name_uk/name_en + stable KATOTTH codes + a
                    // boolean hasDistricts) — no provider counts, no PII, no
                    // owner UUIDs — and back the unauthenticated mobile
                    // cascading picker, exactly like /service-categories and
                    // /service-types above. GET-only and path-scoped: writes
                    // are Flyway-only (no controller mutation surface).
                    //
                    // Rate-limit posture (Phase 10.7 Step 1 decision): NOT
                    // added to the Bucket4j per-IP throttle (AuthRateLimitFilter,
                    // scoped to /auth/*, /devices/token, /media/*, /slots).
                    // Rationale: the taxonomy is a tiny, fully static dataset
                    // (V53 seed) served by LocationQueryService behind a
                    // long-lived @Cacheable with NO write/eviction path — after
                    // a single cold miss per JVM every response is cache-served
                    // with zero DB cost, so the uncached-miss surface is bounded
                    // by deploy frequency, not request volume. This matches the
                    // existing un-throttled public reference reads
                    // (/service-categories, /service-types); a dedicated bucket
                    // would be wasted state. Revisit only if Part B adds a
                    // dynamic/parameterised locality query.
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/locations/oblasts").permitAll();
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/locations/oblasts/{oblastId}/cities").permitAll();
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/locations/cities/{cityId}/districts").permitAll();
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/search/**").permitAll();

                    // Phase 326 settlement autocomplete — GET /api/v1/settlements?query=...
                    // This is the "dynamic/parameterised locality query" the Phase 10.7 note
                    // above says to revisit on, and it is revisited: unlike the three cascade
                    // GETs, this endpoint IS throttled per IP (AuthRateLimitFilter's
                    // SETTLEMENT_SEARCH_PATH branch).
                    //
                    // permitAll because the «Населений пункт» field is reached during
                    // registration, before any token exists (phase-326 D7). The response is a
                    // public government reference list — settlement id + name + type + the
                    // parent oblast's name — with no owner UUIDs, no provider counts and no PII
                    // (§I). GET-only and exact-path scoped; settlement rows are written by
                    // Flyway alone (V53 / V170 / V171), so there is no mutation surface to
                    // widen onto.
                    //
                    // Why it is not covered by the cascade's exemption: that argument rests on
                    // a fully static dataset behind a long-lived @Cacheable, so the uncached
                    // surface is bounded by deploy frequency. Here only the pre-typing major
                    // list is cached — the per-keystroke results deliberately are not (the key
                    // space is every prefix a user can type), so request volume DOES reach the
                    // database and a per-IP ceiling is the right control.
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/settlements").permitAll();
                    // Phase 13.1 — Guest Booking Link. The public booking page
                    // (beautica.app/book/{slug}) is opened by unauthenticated clients
                    // from a shared link, so GET /api/v1/book/** is permitAll. Placed
                    // before anyRequest().authenticated() below. CSRF is already disabled
                    // on /api/** and the response carries no owner identifiers (§I-2).
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/book/**").permitAll();
                    // Phase 379 D3 — HEAD is routed to the same @GetMapping handlers (and already throttled
                    // exactly like GET by AuthRateLimitFilter), so it gets the same anonymous access: a
                    // crawler's HEAD on a retired link must see the 410, not a 401. No body, no new surface.
                    auth.requestMatchers(HttpMethod.HEAD, "/api/v1/book/**").permitAll();
                    // Phase 13.2 — Phone OTP & Guest Token. Unauthenticated clients on the
                    // public booking page request and verify an SMS code before they hold any
                    // JWT, so POST /api/v1/book/otp/{send,verify} must be permitAll. Scoped
                    // tightly to /otp/** (not all POST /book/**) so future authenticated
                    // booking-write endpoints under /book are not accidentally opened. A
                    // dedicated per-IP Bucket4j throttle guards /send (AuthRateLimitFilter);
                    // the per-phone limit + generic-401 verify guard live in PhoneOtpService.
                    auth.requestMatchers(HttpMethod.POST, "/api/v1/book/otp/**").permitAll();
                    // Phase 13.3 — Guest Booking Creation. An unauthenticated client on the
                    // public booking page holds only a guest JWT (type=GUEST, no Spring
                    // principal), so the create-booking POST must be permitAll at the filter
                    // chain; GuestBookingService validates the guest token itself. Scoped
                    // tightly to POST /api/v1/book/*/booking (single path segment for the slug,
                    // then literal /booking) so no other authenticated POST under /book is opened.
                    auth.requestMatchers(HttpMethod.POST, "/api/v1/book/*/booking").permitAll();
                    // Phase 393 — the salon twin: POST /api/v1/book/s/{salonSlug}/masters/{masterId}/booking.
                    // Same guest-JWT-in-service model; exact segment shape, so nothing else under /book/s opens.
                    auth.requestMatchers(HttpMethod.POST, "/api/v1/book/s/*/masters/*/booking").permitAll();
                    // Phase 13.4 — Guest Booking Cancellation by Link. The cancel link in
                    // the confirmation SMS is opened by an unauthenticated guest holding no
                    // JWT; the one-time cancel_token in the path is the credential. GET is
                    // already covered by the /api/v1/book/** permitAll above; the cancel POST
                    // must also be permitAll. Scoped tightly to POST /api/v1/book/cancel/*
                    // (literal "cancel" segment, then exactly one token segment) — a different
                    // path shape from POST /api/v1/book/*/booking (slug, then literal
                    // "booking"), so the two matchers cannot shadow or collide with each other.
                    auth.requestMatchers(HttpMethod.POST, "/api/v1/book/cancel/*").permitAll();
                    // Phase 407 D3 — guest Telegram link API (website success screen + cancel page). No JWT: the
                    // booking's cancel token in the body is the credential, resolved by GuestTelegramLinkService;
                    // per-IP + per-token buckets guard it. Exact paths, POST only — distinct from */booking.
                    auth.requestMatchers(HttpMethod.POST, "/api/v1/book/telegram/link-token",
                            "/api/v1/book/telegram/status", "/api/v1/book/telegram/unlink").permitAll();
                    // Phase 401 — guest review page (beautica.app/r/{token}). No account and no OTP: the one-time
                    // invite token in the path is the credential, validated in GuestReviewService; Turnstile + the
                    // per-IP AuthRateLimitFilter buckets guard it. Exact shapes only: the read, the submit, the opt-out.
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/public/review-invites/*").permitAll();
                    auth.requestMatchers(HttpMethod.HEAD, "/api/v1/public/review-invites/*").permitAll();
                    auth.requestMatchers(HttpMethod.POST, "/api/v1/public/review-invites/*/reviews").permitAll();
                    auth.requestMatchers(HttpMethod.POST, "/api/v1/public/review-invites/*/opt-out").permitAll();
                    // Phase 406 D1/D2 — Telegram Bot API webhook. Telegram holds no JWT; the controller authenticates
                    // every call by the X-Telegram-Bot-Api-Secret-Token header (constant-time) and throttles failed
                    // ones per IP. Exact path, POST only; the controller bean exists only with app.telegram.enabled,
                    // so a dark deploy answers 404.
                    auth.requestMatchers(HttpMethod.POST, "/api/v1/telegram/webhook").permitAll();
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/salons/{salonId}/portfolio").permitAll();
                    auth.requestMatchers(HttpMethod.GET, "/api/v1/masters/{masterId}/portfolio").permitAll();
                    // Internal management API — authenticated by InternalApiKeyFilter (X-Internal-Key header),
                    // not by JWT. Spring Security must not reject these as unauthenticated; the filter handles
                    // all access control. See InternalApiKeyFilter for the key-comparison logic.
                    auth.requestMatchers("/api/v1/internal/**").permitAll();
                    auth.anyRequest().authenticated();
                })
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(authRateLimitFilter, JwtAuthenticationFilter.class)
                // Runs AFTER JwtAuthenticationFilter so Authentication.getDetails() (the JWT
                // subject / user id) is already populated — this filter is user-keyed, not
                // IP-keyed (see BookingRateLimitFilter javadoc).
                .addFilterAfter(bookingRateLimitFilter, JwtAuthenticationFilter.class)
                .addFilterBefore(internalApiKeyFilter, UsernamePasswordAuthenticationFilter.class);

        return authorizeConfig.build();
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(List.of(frontendBaseUrl));
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("Authorization", "Content-Type"));
        config.setAllowCredentials(false);
        config.setMaxAge(3600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        // Registered BEFORE "/**": UrlBasedCorsConfigurationSource uses the first matching pattern.
        // The server-rendered moderation confirm page posts to a relative path, so the browser sends
        // Origin = this API's own public origin. Behind Railway's TLS proxy the app sees http
        // (forward-headers-strategy is deliberately unset), so CorsUtils treats it as cross-origin.
        // (B545 removed the former admin review-page POST entry: those pages are gone and the retired
        // POSTs answer 410 under the default "/**" policy.)
        CorsConfiguration moderationConfirm = new CorsConfiguration();
        moderationConfirm.setAllowedOrigins(List.of(publicBaseUrlProperties.getPublicBaseUrl()));
        moderationConfirm.setAllowedMethods(List.of("POST"));
        moderationConfirm.setAllowCredentials(false);
        source.registerCorsConfiguration(MODERATION_ACTION_CONFIRM_PATH, moderationConfirm);
        source.registerCorsConfiguration("/**", config);
        return source;
    }

    /**
     * The filter-chain 401: status only, empty body. Phase 750 D2 — deliberately {@code setStatus}, not
     * {@code sendError}: the latter forwards to {@code /error}, which the ERROR-dispatch rule now lets through, and
     * the 401 would gain Boot's JSON error body.
     */
    @Bean
    public AuthenticationEntryPoint unauthorizedEntryPoint() {
        return (request, response, authException) ->
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
    }

    /**
     * Phase 750 D5 — an address refused by the firewall answers an empty 400. {@code setStatus}, not the default
     * {@code sendError}: no forward to {@code /error}, so no body repeating the refused path.
     */
    @Bean
    public RequestRejectedHandler requestRejectedHandler() {
        return (request, response, rejection) ->
                response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
    }

    /**
     * Filter-chain (pre-controller) access-denied handler for already-authenticated
     * principals whose request is rejected by {@code ExceptionTranslationFilter} (e.g. a
     * URL-matcher authorization rule). Method-security ({@code @PreAuthorize}) denials are
     * handled by {@code GlobalExceptionHandler#handleAuthorizationDenied} instead.
     *
     * <p>Logs the same self-diagnosing line — HTTP method + request URI + the principal's
     * authorities + the non-PII subject (the user id in {@link Authentication#getDetails()},
     * set by {@code JwtAuthenticationFilter}) — then delegates to the default 403 response so
     * the wire contract is unchanged. Never logs the email ({@code getName()}), the JWT, or
     * the query string.
     */
    @Bean
    public AccessDeniedHandler accessDeniedHandler() {
        AccessDeniedHandlerImpl delegate = new AccessDeniedHandlerImpl();
        return (request, response, accessDeniedException) -> {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            Object subject = (auth != null && auth.getDetails() instanceof UUID userId)
                    ? userId
                    : "[unknown]";
            log.warn("Access denied: {} {} for authorities={} (subject={})",
                    request.getMethod(),
                    request.getRequestURI(),
                    auth != null ? auth.getAuthorities() : "[none]",
                    subject);
            delegate.handle(request, response, accessDeniedException);
        };
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(BCRYPT_STRENGTH);
    }

    @Bean
    public AuthenticationManager authenticationManager(
            AuthenticationConfiguration authenticationConfiguration) throws Exception {
        return authenticationConfiguration.getAuthenticationManager();
    }
}
