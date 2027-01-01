package com.beautica.common.exception;

import com.beautica.auth.dto.EmailAlreadyRegisteredResponse;
import com.beautica.auth.dto.EmailNotVerifiedResponse;
import com.beautica.auth.dto.InviteErrorResponse;
import com.beautica.auth.social.SocialProviderUnavailableException;
import com.beautica.auth.social.SocialTicketInvalidException;
import com.beautica.auth.social.SocialTokenInvalidException;
import com.beautica.auth.social.SocialTokenRejections;
import com.beautica.booking.dto.BookingElapsedResponse;
import com.beautica.booking.dto.ClientBookingConflictResponse;
import com.beautica.common.ApiResponse;
import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.booking.dto.RescheduleLimitReachedResponse;
import com.beautica.master.dto.ExtraModeMismatchResponse;
import com.beautica.master.dto.ScheduleErrorResponse;
import com.beautica.media.dto.PortfolioLimitReachedResponse;
import com.beautica.salon.dto.SalonDeletionBlockedResponse;
import com.beautica.service.dto.DuplicateServiceResponse;
import com.beautica.service.dto.ServicePriceShapeMismatchResponse;
import com.beautica.user.OwnerAccountDeletionBlockedResponse;
import tools.jackson.databind.exc.InvalidFormatException;
import io.jsonwebtoken.JwtException;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import com.beautica.clientnote.exception.ClientNoteException;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authorization.AuthorizationDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.firewall.RequestRejectedException;
import org.springframework.util.InvalidMimeTypeException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Central {@code @ExceptionHandler} advice. Every handler below returns the wire contract
 * directly; handlers for ordinary, expected user-level rejections (a duplicate email, a
 * client double-booking themselves) log at DEBUG on purpose — they are flow control, not
 * operational events.
 *
 * <h2>Do NOT try to suppress Spring's {@code WARN ... Resolved [SomeException: ...]} line</h2>
 * That line is emitted by {@code AbstractHandlerExceptionResolver#logException} on the shared
 * {@code ExceptionHandlerExceptionResolver}, and ONLY when its {@code warnLogCategory} has been
 * set — which Spring Boot does solely when {@code spring.mvc.log-resolved-exception=true}.
 * That property is <strong>not set anywhere in this repository</strong> and its framework
 * default is {@code false}. The single thing that turns it on is
 * <strong>spring-boot-devtools</strong>, whose {@code devtools-property-defaults.properties}
 * ships {@code spring.mvc.log-resolved-exception=true} deliberately, so a developer running
 * the app sees every exception the advice swallowed.
 *
 * <p>Consequences, verified empirically on 2026-08-23 by booting the {@code local} profile twice
 * and firing the same two failing requests at it:
 * <ul>
 *   <li>plain {@code bootRun} &rarr; {@code WARN c.b.c.JsonErrorResponseConfig$JsonExceptionHandlerResolver
 *       - Resolved [...]} for every handled exception;</li>
 *   <li>{@code bootRun --spring.devtools.add-properties=false} &rarr; identical responses,
 *       <em>no</em> {@code Resolved} line at all.</li>
 * </ul>
 *
 * <p>DevTools is declared {@code developmentOnly} and the {@code verifyNoDevtoolsInProd} Gradle
 * task (wired into {@code check}) fails the build if it ever reaches
 * {@code productionRuntimeClasspath}. So this WARN <strong>cannot occur on Railway</strong>, it
 * does not fire under {@code @SpringBootTest} either (DevTools' {@code Restarter} is never
 * initialised there, so the property defaults are not applied), and it therefore cannot be
 * pinned by any test — a test asserting its absence would be green no matter what the code did.
 *
 * <p>A previous attempt added a {@code HIGHEST_PRECEDENCE HandlerExceptionResolver} that
 * pre-empted Spring's resolver for {@link ClientBookingConflictException} and serialised the
 * body by hand. It was reverted: it shipped production machinery to mute a developer-only log
 * line, bypassed the {@code HttpMessageConverter} chain, and wrote the response without a
 * charset — which would have turned the Cyrillic {@code serviceName}/{@code masterName} in
 * {@link ClientBookingConflictResponse} into mojibake for the mobile conflict dialog.
 *
 * <p>If the local {@code Resolved [...]} chatter bothers you, silence it in your OWN
 * environment — {@code --spring.devtools.add-properties=false}, or
 * {@code logging.level.com.beautica.config.JsonErrorResponseConfig$JsonExceptionHandlerResolver=ERROR} (Phase 750:
 * the logger is named after our subclass of {@code ExceptionHandlerExceptionResolver})
 * in a personal config. Do not add application code for it.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final String APPLICATION_PACKAGE = "com.beautica.";
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private static final String MALFORMED_MULTIPART_CODE = "MALFORMED_MULTIPART";
    /** Message suffix of the {@code MimeTypeUtils} specificity sort when the list exceeds its size limit. */
    private static final String TOO_MANY_MIME_TYPES = "Too many elements";
    static final String SOCIAL_TICKET_INVALID_CODE = "SOCIAL_TICKET_INVALID";
    static final String SOCIAL_TICKET_INVALID_MESSAGE = "Invalid or expired sign-in ticket";
    static final String SOCIAL_TOKEN_INVALID_CODE = "SOCIAL_TOKEN_INVALID";
    static final String SOCIAL_TOKEN_INVALID_MESSAGE = "Invalid sign-in token";
    static final String SOCIAL_PROVIDER_UNAVAILABLE_CODE = "SOCIAL_PROVIDER_UNAVAILABLE";
    static final String SOCIAL_PROVIDER_UNAVAILABLE_MESSAGE = "Sign-in is temporarily unavailable, please retry";
    static final int SOCIAL_PROVIDER_RETRY_AFTER_SECONDS = 30;

    /** The generic 409 text ({@link #handleBusiness}, {@link #handlePessimisticLockingFailure}); byte-stable. */
    public static final String GENERIC_CONFLICT_MESSAGE = "Request could not be completed due to a conflict";

    /** Phase 500 business 4xx line: status value, status name, HTTP method, path template, message. */
    private static final String BUSINESS_LOG_FORMAT = "Business {} {} on {} {}: {}";
    private static final String UNKNOWN_REQUEST_PART = "[unknown]";
    /** Phase 500 audit — one line per throttled window: suppressed count, HTTP method, path template. */
    private static final String BUSINESS_SUPPRESSED_FORMAT = "Business 4xx suppressed {} lines on {} {}";

    private final BusinessLogThrottle businessLogThrottle;
    private final MeterRegistry meterRegistry;

    /** Direct instantiation (standalone MockMvc / unit tests); Spring uses the {@link Clock}-bean constructor. */
    public GlobalExceptionHandler() {
        this(new BusinessLogThrottle(Clock.systemUTC()));
    }

    /**
     * Spring entry point — the shared {@link Clock} bean and the {@link MeterRegistry} when present (absent in some
     * {@code @WebMvcTest} slices).
     */
    @Autowired
    public GlobalExceptionHandler(ObjectProvider<Clock> clock, ObjectProvider<MeterRegistry> meterRegistry) {
        this(new BusinessLogThrottle(clock.getIfAvailable(Clock::systemUTC)), meterRegistry.getIfAvailable());
    }

    GlobalExceptionHandler(BusinessLogThrottle businessLogThrottle) {
        this(businessLogThrottle, null);
    }

    private GlobalExceptionHandler(BusinessLogThrottle businessLogThrottle, MeterRegistry meterRegistry) {
        this.businessLogThrottle = businessLogThrottle;
        this.meterRegistry = meterRegistry;
    }

    /**
     * Phase 379 audit (perf LOW F1) — a retired booking link is never re-issued, so its 410 is immutable:
     * {@code public, max-age=0, s-maxage=3600} lets a shared cache/CDN absorb repeated dead-link hits for an
     * hour while a browser still revalidates. Same shape as {@code PublicBookingController#INFO_CACHE_CONTROL}.
     * Set on the {@code ResponseEntity} so Spring Security's default {@code no-cache} header writer stays off.
     */
    static final CacheControl GONE_CACHE_CONTROL =
            CacheControl.maxAge(Duration.ZERO).sMaxAge(Duration.ofHours(1)).cachePublic();

    @ExceptionHandler(VerificationException.class)
    public ResponseEntity<ApiResponse<VerificationErrorResponse>> handleVerification(VerificationException ex) {
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(new ApiResponse<>(false, new VerificationErrorResponse(ex.getCode().name()), "Verification failed"));
    }

    /**
     * Honest 409 for duplicate-email registration.
     *
     * <p>{@code AuthService} throws {@link EmailAlreadyRegisteredException} on every
     * duplicate-email registration in every profile. The previous anti-enumeration
     * silent-200 branch was removed because it created an undebuggable "we sent a
     * code, but it never comes" footgun; the per-IP rate limit on {@code /auth/*}
     * bounds the enumeration surface.
     *
     * <p>Must be declared BEFORE / alongside {@link #handleBusiness} so the structured
     * {@link EmailAlreadyRegisteredResponse} body (with the {@code EMAIL_ALREADY_REGISTERED}
     * code) is emitted instead of the generic conflict message.
     */
    @ExceptionHandler(EmailAlreadyRegisteredException.class)
    public ResponseEntity<ApiResponse<EmailAlreadyRegisteredResponse>> handleEmailAlreadyRegistered(
            EmailAlreadyRegisteredException ex) {
        log.debug("Registration rejected — {}", ex.getClass().getSimpleName());
        return ResponseEntity
                .status(HttpStatus.CONFLICT)
                .body(new ApiResponse<>(false,
                        new EmailAlreadyRegisteredResponse(EmailAlreadyRegisteredException.ERROR_CODE),
                        "Email already registered"));
    }

    /**
     * Distinct 409 for a client double-booking themselves across masters/salons.
     *
     * <p>Must be declared alongside (Spring dispatches by exception-hierarchy depth, not
     * declaration order) {@link #handleBusiness} so the structured
     * {@link ClientBookingConflictResponse} body — carrying the {@code CLIENT_BOOKING_CONFLICT}
     * code plus the conflicting booking's id/service/master/time — is emitted instead of the
     * generic conflict message the mobile app also uses for "master busy" 409s. The two are
     * distinguished by {@code data.code}, never by the top-level {@code message} string.
     */
    @ExceptionHandler(ClientBookingConflictException.class)
    public ResponseEntity<ApiResponse<ClientBookingConflictResponse>> handleClientBookingConflict(
            ClientBookingConflictException ex) {
        log.debug("Client booking conflict: {}", ex.getClass().getSimpleName());
        return ResponseEntity
                .status(HttpStatus.CONFLICT)
                .body(new ApiResponse<>(false,
                        ClientBookingConflictResponse.from(ex),
                        "Client already has an overlapping booking"));
    }

    /**
     * Distinct 409 for a client attempting to reschedule/cancel a booking whose appointment
     * window has already elapsed (track 24.x read-only-after-elapse rule).
     *
     * <p>Must be declared alongside (Spring dispatches by exception-hierarchy depth, not
     * declaration order) {@link #handleBusiness} so the structured {@link BookingElapsedResponse}
     * body — carrying the {@code BOOKING_ALREADY_ELAPSED} code — is emitted instead of the
     * generic conflict message the mobile app also uses for "master busy" / "slot not available"
     * 409s. The cases are distinguished by {@code data.code}, never by the top-level
     * {@code message} string.
     */
    @ExceptionHandler(BookingElapsedException.class)
    public ResponseEntity<ApiResponse<BookingElapsedResponse>> handleBookingElapsed(
            BookingElapsedException ex) {
        log.debug("Booking already elapsed: {}", ex.getClass().getSimpleName());
        return ResponseEntity
                .status(HttpStatus.CONFLICT)
                .body(new ApiResponse<>(false,
                        new BookingElapsedResponse(BookingElapsedException.ERROR_CODE),
                        "This booking's time has already passed"));
    }

    /**
     * Distinct 409 for a provider adding a service copy they already offer — one ACTIVE service per
     * {@code (owner, service type, base duration, canonical name)}, the name compared
     * {@code lower(btrim(name))}; price never participates (V233's partial unique index
     * {@code ux_service_def_owner_type_duration_name_active}, phase 464, replacing V121's per-type one).
     *
     * <p>Must be declared alongside (Spring dispatches by exception-hierarchy depth, not
     * declaration order) {@link #handleBusiness} so the structured {@link DuplicateServiceResponse}
     * body — carrying the {@code DUPLICATE_SERVICE} code plus the existing service's name and id —
     * is emitted instead of the generic conflict message. The mobile "add service" screen branches
     * on {@code data.code} to highlight the existing row rather than showing a dead-end error.
     *
     * <p>Deliberately NOT folded into {@link #handleDataIntegrityViolation}: that handler stays
     * generic on purpose (anti-enumeration). This one is reachable only from an authenticated,
     * ownership-checked write on the caller's OWN menu, so naming the caller's own service is not
     * a disclosure.
     */
    @ExceptionHandler(DuplicateServiceException.class)
    public ResponseEntity<ApiResponse<DuplicateServiceResponse>> handleDuplicateService(
            DuplicateServiceException ex) {
        log.debug("Duplicate service rejected: {}", ex.getClass().getSimpleName());
        return ResponseEntity
                .status(HttpStatus.CONFLICT)
                .body(new ApiResponse<>(false,
                        DuplicateServiceResponse.from(ex),
                        "This service already exists"));
    }

    /**
     * Distinct 400 for a Phase 302 bulk item whose price SHAPE cannot be represented against the
     * salon definition it would reuse — {@code master_services} carries a {@code price_override}
     * floor but no per-master ceiling and no per-master price type (see
     * {@link ServicePriceShapeMismatchException}).
     *
     * <p>Must be declared alongside (Spring dispatches by exception-hierarchy depth, not
     * declaration order) {@link #handleBusiness} so the structured
     * {@link ServicePriceShapeMismatchResponse} body — carrying the
     * {@code SERVICE_PRICE_SHAPE_MISMATCH} code plus the salon's governing shape — is emitted
     * instead of {@code handleBusiness}'s genericised, payload-less "Invalid request". The setup
     * screen branches on {@code data.code} to show the owner what band the salon actually offers.
     *
     * <p><b>The client-facing message is hardcoded here, never {@code ex.getMessage()}</b> — the
     * same discipline {@link #handleInviteToken} applies, and the same one
     * {@link #handleBusiness} applies to every other {@code BAD_REQUEST}. The salon's numbers
     * travel in the typed payload, where they are structured data the client formats, not prose
     * that a future throw site could accidentally widen.
     *
     * @deprecated Retired by Phase 312 D3 — {@link ServicePriceShapeMismatchException}'s only
     *     throw site is gone (Phase 311's V165 makes every batch item's shape representable), so
     *     this arm is UNREACHABLE in production. Kept wired, not deleted, because Phase 312 Step 0
     *     found a live mobile consumer of the wire contract (D4); delete alongside the exception
     *     and its DTOs in the mobile follow-up phase that removes that client branch.
     */
    @Deprecated
    @ExceptionHandler(ServicePriceShapeMismatchException.class)
    public ResponseEntity<ApiResponse<ServicePriceShapeMismatchResponse>> handleServicePriceShapeMismatch(
            ServicePriceShapeMismatchException ex) {
        log.debug("Service price shape mismatch rejected: {}", ex.getClass().getSimpleName());
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(new ApiResponse<>(false,
                        ServicePriceShapeMismatchResponse.from(ex),
                        "Service price does not match the salon's existing service"));
    }

    /**
     * Distinct 409 for a salon deletion Phase 289's staff-as-client safety audit blocks (Phase
     * 290) — the fail-closed precondition on {@code SalonService.deactivateSalon} found a
     * violation for the salon being deleted and aborted before any mutation ran.
     *
     * <p>Must be declared alongside (Spring dispatches by exception-hierarchy depth, not
     * declaration order) {@link #handleBusiness} so the structured
     * {@link SalonDeletionBlockedResponse} body — carrying the {@code SALON_DELETION_BLOCKED}
     * code — is emitted instead of the generic conflict message. Logged at WARN, not DEBUG like
     * the other typed 409s above: this one is NOT expected user input (a violating row can only
     * exist via a seed/fixture script bypassing the service layer — see the phase 289 doc's
     * {@code ## Background}), so it is an operational signal worth surfacing, not ordinary flow
     * control.
     */
    @ExceptionHandler(SalonDeletionBlockedException.class)
    public ResponseEntity<ApiResponse<SalonDeletionBlockedResponse>> handleSalonDeletionBlocked(
            SalonDeletionBlockedException ex) {
        log.warn("Salon deletion blocked by staff-as-client safety audit: affectedStaffCount={}",
                ex.getAffectedStaffCount());
        return ResponseEntity
                .status(HttpStatus.CONFLICT)
                .body(new ApiResponse<>(false,
                        SalonDeletionBlockedResponse.from(ex),
                        "Salon cannot be deleted — contact support"));
    }

    /**
     * Typed invite-token failure codes (phase 285) — distinguishes token-not-found / used /
     * expired / revoked / salon-inactive via {@code data.code}, replacing the single genericised
     * BAD_REQUEST/CONFLICT body {@link #handleBusiness} used to emit for every one of them
     * (see {@link InviteTokenException}'s javadoc for why the codes were previously collapsed and
     * why that is reversed as of phase 285).
     *
     * <p>Unlike every other typed handler in this class, the status is NOT hardcoded here — the
     * case space genuinely spans 400/404/409 (again, see {@link InviteTokenException}), so this
     * reads {@code ex.getStatus()} rather than fixing one status the way {@link #handleVerification}
     * fixes 400 for every {@code VerificationException.Code}.
     *
     * <p>Must be declared alongside (Spring dispatches by exception-hierarchy depth, not
     * declaration order) {@link #handleBusiness} so the structured {@link InviteErrorResponse}
     * body is emitted instead of the generic status-genericised message.
     *
     * <p><strong>The client-facing {@code message} is hardcoded per {@link InviteTokenException.Code}
     * here, never {@code ex.getMessage()}.</strong> Every current {@code InviteService} throw site
     * happens to pass a static literal, but nothing stops a future contributor from interpolating a
     * salon name, invitee email, or token fragment into one of those messages — which would ship
     * straight to the wire the way {@link #handleBusiness} deliberately avoids for its
     * {@code CONFLICT}/{@code BAD_REQUEST} branches. Reading {@code ex.getMessage()} here would
     * defeat that same discipline for this handler alone, so the mapping below is a structural
     * guard, not a convention: the wire message cannot vary with what a throw site passes, no
     * matter what future code does. {@code data.code} — the discriminator the mobile client
     * actually branches on (phase 285/304) — is unaffected; these strings are human prose only.
     */
    @ExceptionHandler(InviteTokenException.class)
    public ResponseEntity<ApiResponse<InviteErrorResponse>> handleInviteToken(InviteTokenException ex) {
        log.debug("Invite token rejected: {}", ex.getCode());
        String clientMessage = switch (ex.getCode()) {
            case INVITE_NOT_FOUND -> "Invalid or expired invite token";
            case INVITE_EXPIRED -> "This invite has expired";
            case INVITE_USED -> "This invite has already been used";
            case INVITE_REVOKED -> "This invite is no longer valid";
            case INVITE_SALON_INACTIVE -> "This salon is no longer active";
        };
        return ResponseEntity
                .status(ex.getStatus())
                .body(new ApiResponse<>(false, new InviteErrorResponse(ex.getCode().name()), clientMessage));
    }

    /**
     * Distinct 409 for the portfolio cap (Phase 362 D5, audit cycle 1 F6b): the
     * {@link PortfolioLimitReachedResponse} body carries {@code PORTFOLIO_LIMIT_REACHED} under
     * {@code data.code}, which {@link #handleBusiness}'s genericised CONFLICT branch would otherwise drop.
     */
    @ExceptionHandler(PortfolioLimitReachedException.class)
    public ResponseEntity<ApiResponse<PortfolioLimitReachedResponse>> handlePortfolioLimitReached(
            PortfolioLimitReachedException ex) {
        log.debug("Portfolio upload rejected: {}", ex.getClass().getSimpleName());
        return ResponseEntity
                .status(HttpStatus.CONFLICT)
                .body(new ApiResponse<>(false,
                        new PortfolioLimitReachedResponse(PortfolioLimitReachedException.ERROR_CODE),
                        "Portfolio photo limit reached"));
    }

    /**
     * Phase 488 — distinct 409 for a refused {@code SALON_OWNER} self-delete ({@code DELETE /users/me}):
     * the {@link OwnerAccountDeletionBlockedResponse} body carries {@code OWNER_HAS_ACTIVE_SALONS} /
     * {@code OWNER_SALON_HAS_STAFF} under {@code data.code}, which {@link #handleBusiness}'s genericised
     * CONFLICT branch would otherwise drop. The message is fixed here, never {@code ex.getMessage()}.
     * A new code; no existing body changes.
     */
    @ExceptionHandler(OwnerAccountDeletionBlockedException.class)
    public ResponseEntity<ApiResponse<OwnerAccountDeletionBlockedResponse>> handleOwnerAccountDeletionBlocked(
            OwnerAccountDeletionBlockedException ex) {
        log.debug("Owner account deletion refused: {}", ex.getCode());
        return ResponseEntity
                .status(HttpStatus.CONFLICT)
                .body(new ApiResponse<>(false,
                        new OwnerAccountDeletionBlockedResponse(ex.getCode().name()),
                        switch (ex.getCode()) {
                            case OWNER_HAS_ACTIVE_SALONS -> "Спочатку видаліть усі свої салони";
                            case OWNER_SALON_HAS_STAFF -> "Спочатку видаліть усіх працівників своїх салонів";
                        }));
    }

    /**
     * B502 (SVC-55) — distinct 409 for a refused catalog-admin request edit: the
     * {@link CatalogRequestConflictResponse} body carries {@code REQUEST_NOT_PENDING} / {@code DUPLICATE_PENDING} /
     * {@code TYPE_EXISTS} (B504 adds {@code CATEGORY_NAME_EXISTS} / {@code CATEGORY_NOT_APPROVED}; B505 adds
     * {@code CATALOG_IN_USE} with its usage counts next to the code, and {@code CATEGORY_BUSY}) under
     * {@code data.code}, which {@link #handleBusiness}'s genericised CONFLICT branch would
     * otherwise drop. The message is fixed here, never {@code ex.getMessage()}: the per-code text below, or the
     * exception's fixed {@code wireMessage} constant (B505: the provider-path {@code DUPLICATE_PENDING} keeps its
     * pre-existing generic text byte-identical). A new code; no existing body changes.
     */
    @ExceptionHandler(CatalogRequestConflictException.class)
    public ResponseEntity<ApiResponse<CatalogRequestConflictResponse>> handleCatalogRequestConflict(
            CatalogRequestConflictException ex) {
        // Phase 500: a typed catalog 409 keeps the WARN «Business 409» line handleBusiness would have written (the
        // provider-path DUPLICATE_PENDING was a plain BusinessException before B505). Messages are fixed constants.
        logBusiness(ex);
        return ResponseEntity
                .status(HttpStatus.CONFLICT)
                .body(new ApiResponse<>(false,
                        CatalogRequestConflictResponse.of(ex.getCode().name(), ex.getUsage()),
                        ex.getWireMessage() != null ? ex.getWireMessage() : switch (ex.getCode()) {
                            case REQUEST_NOT_PENDING -> "Request is no longer pending";
                            case DUPLICATE_PENDING -> "A matching request is already pending";
                            case TYPE_EXISTS -> "A service type with this name already exists";
                            case CATEGORY_NAME_EXISTS -> "A category with this name already exists";
                            case CATEGORY_NOT_APPROVED -> "Category is not approved";
                            case CATALOG_IN_USE -> "Catalog entry is in use; hide it instead";
                            case CATEGORY_BUSY -> "Category is being updated; please try again";
                            case CATEGORY_REJECTED -> "Category request was rejected";
                            case CATEGORY_ICON_REQUIRED -> "Category needs an icon first";
                        }));
    }

    /**
     * B539 (SVC-59) — a rejected category icon upload: 400 with {@code data = {"code":"ICON_INVALID","reason":"…"}},
     * which {@link #handleBusiness}'s genericised BAD_REQUEST branch would drop. Fixed message, never the SVG.
     */
    @ExceptionHandler(CategoryIconInvalidException.class)
    public ResponseEntity<ApiResponse<CategoryIconInvalidResponse>> handleCategoryIconInvalid(
            CategoryIconInvalidException ex) {
        logBusiness(ex);
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(new ApiResponse<>(false,
                        new CategoryIconInvalidResponse(CategoryIconInvalidException.ERROR_CODE, ex.getReason().name()),
                        "Invalid category icon"));
    }

    /**
     * Phase 615 (MED-41) — an uploaded image over the header pixel cap (4096 px per side, 16 777 216 px): 400 with
     * {@code data = {"code":"IMAGE_DIMENSIONS_TOO_LARGE"}}, which {@link #handleBusiness}'s genericised BAD_REQUEST
     * branch would drop. Fixed message, no dimensions echoed.
     */
    @ExceptionHandler(ImageDimensionsTooLargeException.class)
    public ResponseEntity<ApiResponse<ErrorCodeResponse>> handleImageDimensionsTooLarge(
            ImageDimensionsTooLargeException ex) {
        logBusiness(ex);
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(new ApiResponse<>(false,
                        new ErrorCodeResponse(ImageDimensionsTooLargeException.ERROR_CODE),
                        "Invalid request"));
    }

    /**
     * Phase 615 (MED-43) — a malformed multipart body (bad boundary, truncated stream): 400
     * {@code data.code = MALFORMED_MULTIPART}, fixed message, DEBUG line without a stack trace. The more specific
     * {@link #handleMaxUploadSize} (413) still wins for {@code MaxUploadSizeExceededException}.
     */
    @ExceptionHandler(MultipartException.class)
    public ResponseEntity<ApiResponse<ErrorCodeResponse>> handleMalformedMultipart(MultipartException ex) {
        log.debug("Malformed multipart request: {}", ex.getClass().getSimpleName());
        return ResponseEntity
                .badRequest()
                .body(new ApiResponse<>(false, new ErrorCodeResponse(MALFORMED_MULTIPART_CODE), "Malformed multipart request"));
    }

    /**
     * B561 (SCH-43) — extra hours in the wrong mode for the day: 400 with
     * {@code data = {"code":"EXTRA_MODE_MISMATCH"}}, which {@link #handleBusiness}'s genericised BAD_REQUEST
     * branch would drop. Fixed message, no request values.
     */
    @ExceptionHandler(ExtraModeMismatchException.class)
    public ResponseEntity<ApiResponse<ExtraModeMismatchResponse>> handleExtraModeMismatch(
            ExtraModeMismatchException ex) {
        logBusiness(ex);
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(new ApiResponse<>(false,
                        new ExtraModeMismatchResponse(ExtraModeMismatchException.ERROR_CODE),
                        "Invalid request"));
    }

    /**
     * B582 (SCH-54) — a rejected weekly-template write: 400 with {@code data = {"code":"SCHEDULE_..."}}, which
     * {@link #handleBusiness}'s genericised BAD_REQUEST branch would drop. Fixed message, no bound values.
     */
    @ExceptionHandler(ScheduleValidationException.class)
    public ResponseEntity<ApiResponse<ScheduleErrorResponse>> handleScheduleValidation(
            ScheduleValidationException ex) {
        logBusiness(ex);
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(new ApiResponse<>(false, new ScheduleErrorResponse(ex.getCode()), "Invalid request"));
    }

    /**
     * Phase 611 (SCH-72) — a service-level field validation failure: 400 with the same top-level {@code errors}
     * map a {@code @Valid} failure carries, so the client renders inline field errors. Fixed messages only.
     */
    @ExceptionHandler(FieldValidationException.class)
    public ResponseEntity<ApiResponse<Void>> handleFieldValidation(FieldValidationException ex) {
        logBusiness(ex);
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.validationError("Validation failed — check request parameters", ex.getErrors()));
    }

    /**
     * Phase 611 (SCH-73) — a calendar-note write overlapping a booking that holds its slot: 409 with
     * {@code data = {"code":"TIME_BLOCK_BOOKING_CONFLICT","conflicts":[…]}}, which {@link #handleBusiness}'s
     * genericised CONFLICT branch would drop. Fixed message.
     */
    @ExceptionHandler(TimeBlockBookingConflictException.class)
    public ResponseEntity<ApiResponse<TimeBlockConflictResponse>> handleTimeBlockBookingConflict(
            TimeBlockBookingConflictException ex) {
        logBusiness(ex);
        return ResponseEntity
                .status(HttpStatus.CONFLICT)
                .body(new ApiResponse<>(false,
                        new TimeBlockConflictResponse(TimeBlockBookingConflictException.ERROR_CODE, ex.getConflicts()),
                        "Time block overlaps an existing booking"));
    }

    /**
     * Phase 622 (CLI-105, CLI-106, D8) — a client-note rule rejection: {@code data = {"code": "CLIENT_NOTE_EMPTY" |
     * "CLIENT_NOTE_NOT_WRITABLE" | "CLIENT_NOTE_CONFLICT"}} at the code's own status (400 / 409), fixed message; note
     * content is never echoed.
     */
    @ExceptionHandler(ClientNoteException.class)
    public ResponseEntity<ApiResponse<ErrorCodeResponse>> handleClientNote(ClientNoteException ex) {
        logBusiness(ex);
        return ResponseEntity
                .status(ex.getStatus())
                .body(new ApiResponse<>(false, new ErrorCodeResponse(ex.getCode().name()), ex.getMessage()));
    }

    /** Phase 611 — the per-master cap on future calendar notes: 409 with the fixed {@code TIME_BLOCK_LIMIT_REACHED} code. */
    @ExceptionHandler(TimeBlockLimitReachedException.class)
    public ResponseEntity<ApiResponse<TimeBlockLimitReachedResponse>> handleTimeBlockLimitReached(
            TimeBlockLimitReachedException ex) {
        logBusiness(ex);
        return ResponseEntity
                .status(HttpStatus.CONFLICT)
                .body(new ApiResponse<>(false,
                        new TimeBlockLimitReachedResponse(TimeBlockLimitReachedException.ERROR_CODE),
                        TimeBlockLimitReachedException.MESSAGE));
    }

    /**
     * Phase 431 — distinct 409 for the guest-booking reschedule cap (5 provider reschedules per guest
     * booking/visit per rolling 24 h): the {@link RescheduleLimitReachedResponse} body carries
     * {@code RESCHEDULE_LIMIT_REACHED} under {@code data.code}, which {@link #handleBusiness}'s
     * genericised CONFLICT branch would otherwise drop. A new code; no existing body changes.
     */
    @ExceptionHandler(RescheduleLimitReachedException.class)
    public ResponseEntity<ApiResponse<RescheduleLimitReachedResponse>> handleRescheduleLimitReached(
            RescheduleLimitReachedException ex) {
        log.debug("Reschedule rejected: {}", ex.getClass().getSimpleName());
        return ResponseEntity
                .status(HttpStatus.CONFLICT)
                .body(new ApiResponse<>(false,
                        new RescheduleLimitReachedResponse(RescheduleLimitReachedException.ERROR_CODE),
                        "Reschedule limit reached for this booking"));
    }

    /**
     * 503 + {@code Retry-After} for a portfolio upload that lost the owning row lock (audit cycle 1 F6a).
     * Only {@code MediaService}'s portfolio path throws it; the global {@code 55P03 -> 409} mapping in
     * {@link #handlePessimisticLockingFailure} is unchanged for every other endpoint.
     */
    @ExceptionHandler(PortfolioBusyException.class)
    public ResponseEntity<ApiResponse<Void>> handlePortfolioBusy(PortfolioBusyException ex) {
        log.debug("Portfolio upload lock contention: {}", ex.getClass().getSimpleName());
        return ResponseEntity
                .status(HttpStatus.SERVICE_UNAVAILABLE)
                .header("Retry-After", String.valueOf(ex.getRetryAfterSeconds()))
                .body(ApiResponse.error(ServiceUnavailableMessages.PORTFOLIO_BUSY));
    }

    /** 503 + {@code Retry-After} for a dated search that cannot be computed now (phase 757 D6). */
    @ExceptionHandler(SearchBusyException.class)
    public ResponseEntity<ApiResponse<Void>> handleSearchBusy(SearchBusyException ex) {
        logBusiness(ex);
        return ResponseEntity
                .status(HttpStatus.SERVICE_UNAVAILABLE)
                .header("Retry-After", String.valueOf(ex.getRetryAfterSeconds()))
                .body(ApiResponse.error(ServiceUnavailableMessages.SEARCH_BUSY));
    }

    /** 429 for the phase-757 per-account dated-search budget; no budget figures echoed. */
    @ExceptionHandler(SearchRateLimitedException.class)
    public ResponseEntity<ApiResponse<Void>> handleSearchRateLimited(SearchRateLimitedException ex) {
        return ResponseEntity
                .status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", String.valueOf(ex.getRetryAfterSeconds()))
                .body(ApiResponse.error("Too many requests — please slow down"));
    }

    /**
     * 400 for a rejected Turnstile verification (phase 382 D3): the fixed "Verification failed" text,
     * which {@link #handleBusiness}'s genericised BAD_REQUEST branch ("Invalid request") would replace.
     * The most specific handler wins, so declaration order relative to {@link #handleBusiness} is irrelevant.
     */
    /**
     * B514 — phone-first identity / App Check rejections ({@link IdentityException}): status and message both come
     * from the {@link IdentityException.Code}, never from {@code ex.getMessage()}, and {@code data.code} carries the
     * code the app branches on ({@code PHONE_NOT_UA_MOBILE}, {@code PHONE_ALREADY_REGISTERED},
     * {@code REGISTRATION_TICKET_INVALID}, {@code APP_CHECK_FAILED}, {@code APP_CHECK_UNAVAILABLE}).
     */
    @ExceptionHandler(IdentityException.class)
    public ResponseEntity<ApiResponse<IdentityErrorResponse>> handleIdentity(IdentityException ex) {
        log.debug("Identity request rejected: {}", ex.getCode());
        IdentityException.Code code = ex.getCode();
        return ResponseEntity
                .status(code.status())
                .body(new ApiResponse<>(false, new IdentityErrorResponse(code.name()), code.clientMessage()));
    }

    /**
     * B672 — social sign-in rejections ({@link SocialAuthException}): status and message come from the
     * {@link SocialAuthException.Code}, {@code data.code} is what the app branches on.
     */
    @ExceptionHandler(SocialAuthException.class)
    public ResponseEntity<ApiResponse<ErrorCodeResponse>> handleSocialAuth(SocialAuthException ex) {
        log.debug("Social auth request rejected: {}", ex.getCode());
        SocialAuthException.Code code = ex.getCode();
        return ResponseEntity
                .status(code.status())
                .body(new ApiResponse<>(false, new ErrorCodeResponse(code.name()), code.clientMessage()));
    }

    /**
     * B672 D4d — every unredeemable social ticket (used, expired, unknown, malformed, burned, wrong purpose, wrong
     * provider) is ONE fixed 400 body, so the endpoint is no oracle for which tickets exist (AUTH-14 pattern).
     */
    @ExceptionHandler(SocialTicketInvalidException.class)
    public ResponseEntity<ApiResponse<ErrorCodeResponse>> handleSocialTicketInvalid(SocialTicketInvalidException ex) {
        log.debug("Social ticket rejected");
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(new ApiResponse<>(false, new ErrorCodeResponse(SOCIAL_TICKET_INVALID_CODE),
                        SOCIAL_TICKET_INVALID_MESSAGE));
    }

    /**
     * B672 D6 / D17 — a provider ID token that failed verification: 401 on the public {@code /auth/social/*} routes.
     * Signed-in routes translate it to their own 400 before it reaches here (never 401 there: the app would refresh).
     */
    @ExceptionHandler(SocialTokenInvalidException.class)
    public ResponseEntity<ApiResponse<ErrorCodeResponse>> handleSocialTokenInvalid(SocialTokenInvalidException ex) {
        SocialTokenRejections.record(meterRegistry, SocialTokenRejections.Route.PUBLIC, ex.reason());
        return ResponseEntity
                .status(HttpStatus.UNAUTHORIZED)
                .body(new ApiResponse<>(false, new ErrorCodeResponse(SOCIAL_TOKEN_INVALID_CODE),
                        SOCIAL_TOKEN_INVALID_MESSAGE));
    }

    /** B672 D18 / AUTH-120 — the provider's signing keys are unreachable and nothing is cached: 503 + Retry-After. */
    @ExceptionHandler(SocialProviderUnavailableException.class)
    public ResponseEntity<ApiResponse<ErrorCodeResponse>> handleSocialProviderUnavailable(
            SocialProviderUnavailableException ex) {
        return ResponseEntity
                .status(HttpStatus.SERVICE_UNAVAILABLE)
                .header("Retry-After", String.valueOf(SOCIAL_PROVIDER_RETRY_AFTER_SECONDS))
                .body(new ApiResponse<>(false, new ErrorCodeResponse(SOCIAL_PROVIDER_UNAVAILABLE_CODE),
                        SOCIAL_PROVIDER_UNAVAILABLE_MESSAGE));
    }

    @ExceptionHandler(TurnstileRejectedException.class)
    public ResponseEntity<ApiResponse<Void>> handleTurnstileRejected(TurnstileRejectedException ex) {
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(TurnstileRejectedException.CLIENT_MESSAGE));
    }

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ApiResponse<Void>> handleBusiness(BusinessException ex) {
        logBusiness(ex);
        String clientMessage = switch (ex.getStatus()) {
            case CONFLICT -> GENERIC_CONFLICT_MESSAGE;
            case BAD_REQUEST -> "Invalid request";
            // 422 carries deliberate, user-facing domain copy (e.g. the Ukrainian
            // cancel-window-closed message in Phase 13.4) that the client must display
            // verbatim. These messages are non-sensitive product strings — no enum
            // constants, SQL, IDs, or bound values — so echoing ex.getMessage() here is
            // safe and intended, unlike the genericised CONFLICT/BAD_REQUEST branches.
            case UNPROCESSABLE_ENTITY, UNPROCESSABLE_CONTENT -> ex.getMessage();
            // 503: echo only allow-listed fixed strings (ServiceUnavailableMessages); anything
            // else collapses to a generic message so an ad-hoc 503 can never leak internals.
            case SERVICE_UNAVAILABLE -> ServiceUnavailableMessages.safe(ex.getMessage());
            default -> "Request could not be completed";
        };
        return ResponseEntity
                .status(ex.getStatus())
                .body(ApiResponse.error(clientMessage));
    }

    /**
     * Phase 500 — a 4xx business rejection leaves a line on prod/staging (both log {@code com.beautica} at INFO),
     * so a user report can be traced: 409 at WARN, every other 4xx at INFO, as
     * {@code Business {status} {code} on {METHOD} {path-template}: {message}}. Only the handler's path TEMPLATE
     * ({@link HandlerMapping#BEST_MATCHING_PATTERN_ATTRIBUTE}) is logged, never the raw URI or query string, so
     * tokens and ids in the path stay out of the line. WARN is below Sentry's {@code minimum-event-level: error},
     * so no Sentry event is raised (D2).
     *
     * <p>5xx keeps the previous DEBUG line, and so does any message built with
     * {@link BusinessException#withUserInput} (it interpolates caller input).
     *
     * <p>Audit (perf LOW): capped per {@code METHOD template} by {@link BusinessLogThrottle} — at most
     * {@value BusinessLogThrottle#LINES_PER_WINDOW} lines a minute, then one
     * {@code Business 4xx suppressed {n} lines on {METHOD} {template}} WARN line at the next window's first hit.
     * The response body is unaffected.
     */
    private void logBusiness(BusinessException ex) {
        HttpStatus status = ex.getStatus();
        if (!status.is4xxClientError() || ex.messageCarriesUserInput()) {
            log.debug("Business exception: {}", ex.getMessage());
            return;
        }
        HttpServletRequest request = currentRequest();
        String method = request != null ? request.getMethod() : UNKNOWN_REQUEST_PART;
        String template = pathTemplateOf(request);
        BusinessLogThrottle.Decision decision = businessLogThrottle.acquire(method, template);
        if (decision.suppressedInPreviousWindow() > 0) {
            log.warn(BUSINESS_SUPPRESSED_FORMAT, decision.suppressedInPreviousWindow(), method, template);
        }
        if (!decision.logLine()) {
            return;
        }
        if (status == HttpStatus.CONFLICT) {
            log.warn(BUSINESS_LOG_FORMAT, status.value(), status.name(), method, template, ex.getMessage());
        } else {
            log.info(BUSINESS_LOG_FORMAT, status.value(), status.name(), method, template, ex.getMessage());
        }
    }

    private static HttpServletRequest currentRequest() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                ? attributes.getRequest()
                : null;
    }

    /** The matched handler's path template, or {@code [unknown]} — never the raw request URI. */
    private static String pathTemplateOf(HttpServletRequest request) {
        if (request == null) {
            return UNKNOWN_REQUEST_PART;
        }
        return request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE) instanceof String template
                ? template
                : UNKNOWN_REQUEST_PART;
    }

    @ExceptionHandler(ResendThrottledException.class)
    public ResponseEntity<ApiResponse<Void>> handleResendThrottled(ResendThrottledException ex) {
        return ResponseEntity
                .status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", String.valueOf(ex.getRetryAfterSeconds()))
                .body(ApiResponse.error("Please wait before requesting another code"));
    }

    /**
     * 429 for the aggregate schedule-override decline budget (2026-07-26 security audit finding
     * 1) — see {@link ScheduleOverrideDeclineBudgetExceededException}'s class javadoc for why this
     * is thrown from the service rather than caught by a servlet filter. No conflict count or
     * budget figure is echoed to the caller — a generic message, same posture as
     * {@link #handleResendThrottled}.
     */
    @ExceptionHandler(ScheduleOverrideDeclineBudgetExceededException.class)
    public ResponseEntity<ApiResponse<Void>> handleScheduleOverrideDeclineBudgetExceeded(
            ScheduleOverrideDeclineBudgetExceededException ex) {
        return ResponseEntity
                .status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", String.valueOf(ex.getRetryAfterSeconds()))
                .body(ApiResponse.error("Too many bookings declined recently — please wait before retrying"));
    }

    /**
     * 429 for the phase-395 per-user content-report budget — see {@link ContentReportRateLimitedException}. Generic
     * message, no budget figures echoed (same posture as {@link #handleResendThrottled}).
     */
    @ExceptionHandler(ContentReportRateLimitedException.class)
    public ResponseEntity<ApiResponse<Void>> handleContentReportRateLimited(ContentReportRateLimitedException ex) {
        return ResponseEntity
                .status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", String.valueOf(ex.getRetryAfterSeconds()))
                .body(ApiResponse.error("Too many reports — please try again later"));
    }

    /**
     * 429 for the phase-397 per-user block/unblock budget — see {@link ClientBlockRateLimitedException}. The same
     * generic body {@code BookingRateLimitFilter} writes for its per-user buckets; no budget figures echoed.
     */
    @ExceptionHandler(ClientBlockRateLimitedException.class)
    public ResponseEntity<ApiResponse<Void>> handleClientBlockRateLimited(ClientBlockRateLimitedException ex) {
        return ResponseEntity
                .status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", String.valueOf(ex.getRetryAfterSeconds()))
                .body(ApiResponse.error("Too many requests — please slow down"));
    }

    /**
     * 429 for the phase-407 per-cancel-token link-token budget — see {@link TelegramLinkRateLimitedException}. Same
     * generic body as {@link #handleClientBlockRateLimited}; no budget figures echoed.
     */
    @ExceptionHandler(TelegramLinkRateLimitedException.class)
    public ResponseEntity<ApiResponse<Void>> handleTelegramLinkRateLimited(TelegramLinkRateLimitedException ex) {
        return ResponseEntity
                .status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", String.valueOf(ex.getRetryAfterSeconds()))
                .body(ApiResponse.error("Too many requests — please slow down"));
    }

    @ExceptionHandler(NotFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleNotFound(NotFoundException ex) {
        // Return a generic message — do not echo ex.getMessage() which may reveal internal
        // data model structure (e.g. "Salon not found for owner", "Master not found for user").
        return ResponseEntity
                .status(HttpStatus.NOT_FOUND)
                .body(ApiResponse.error("Resource not found"));
    }

    /**
     * Phase 379 D6 — {@code 410 Gone} for a retired public resource (a regenerated / revoked / deleted
     * booking link). Body: {@code data.code} = {@link GoneException#getCode()} plus the exception's constant
     * client message; nothing request-derived is echoed (same no-echo policy as {@link #handleNotFound}).
     * A separate exception type, so the 404 body above is untouched (D9).
     */
    @ExceptionHandler(GoneException.class)
    public ResponseEntity<ApiResponse<GoneErrorResponse>> handleGone(GoneException ex) {
        log.debug("Gone [{}]", ex.getCode());
        return ResponseEntity
                .status(HttpStatus.GONE)
                .cacheControl(GONE_CACHE_CONTROL)
                .body(new ApiResponse<>(false, new GoneErrorResponse(ex.getCode()), ex.getMessage()));
    }

    /**
     * Phase 398 D3 — {@code 409} for a booking create the provider's client block refuses. Body:
     * {@code data.code} = {@link BookingUnavailableException#BOOKING_UNAVAILABLE} plus the exception's constant,
     * neutral message; identical for the app and LINK guest paths. A separate exception type (not a
     * {@link BusinessException}), so every existing 409 body is untouched. Never cached: unlike a retired link,
     * an unblock makes the same request succeed.
     */
    @ExceptionHandler(BookingUnavailableException.class)
    public ResponseEntity<ApiResponse<BookingUnavailableResponse>> handleBookingUnavailable(
            BookingUnavailableException ex) {
        log.debug("Booking unavailable [{}]", ex.getCode());
        return ResponseEntity
                .status(HttpStatus.CONFLICT)
                .body(new ApiResponse<>(false, new BookingUnavailableResponse(ex.getCode()), ex.getMessage()));
    }

    @ExceptionHandler(ForbiddenException.class)
    public ResponseEntity<ApiResponse<Void>> handleForbidden(ForbiddenException ex) {
        // Log the exception type only — never ex.getMessage() which may carry internal UUIDs
        // or user data if a future dev writes new ForbiddenException("Master " + userId + " ...").
        // getSimpleName() is always the constant "ForbiddenException"; no PII risk (Anti-Bug § I).
        log.debug("Forbidden access denied [{}]", ex.getClass().getSimpleName());
        return ResponseEntity
                .status(HttpStatus.FORBIDDEN)
                .body(ApiResponse.error("Access denied"));
    }

    /**
     * Method-security denial (a {@code @PreAuthorize}/{@code @PostAuthorize} check failed),
     * surfaced by Spring's {@code AuthorizationManagerBeforeMethodInterceptor}. Without an
     * explicit WARN line here a 403 is untriageable in production: there is no trace at all,
     * because Spring's {@code Resolved [AuthorizationDeniedException: Access Denied]} line —
     * which carries no path or principal anyway — is DevTools-only and never reaches Railway
     * (see the class javadoc).
     *
     * <p>Logs HTTP method + request URI + the principal's authorities + the non-PII subject
     * (the user id held in {@link Authentication#getDetails()}, set by
     * {@code JwtAuthenticationFilter}). Never logs the email ({@code getName()}), the JWT,
     * or the query string — only the role/authorities, path, and user id (§I / Security rules).
     * The response body is unchanged: 403 for an authenticated caller, 401 for an
     * unauthenticated one.
     */
    @ExceptionHandler(AuthorizationDeniedException.class)
    public ResponseEntity<ApiResponse<Void>> handleAuthorizationDenied(
            AuthorizationDeniedException ex, HttpServletRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean isUnauthenticated = auth == null
                || !auth.isAuthenticated()
                || auth instanceof AnonymousAuthenticationToken;

        log.warn("Access denied: {} {} for authorities={} (subject={})",
                request.getMethod(),
                request.getRequestURI(),
                isUnauthenticated || auth == null ? "[none]" : auth.getAuthorities(),
                subjectOf(auth, isUnauthenticated));

        if (isUnauthenticated) {
            return ResponseEntity
                    .status(HttpStatus.UNAUTHORIZED)
                    .body(ApiResponse.error("Authentication required"));
        }
        return ResponseEntity
                .status(HttpStatus.FORBIDDEN)
                .body(ApiResponse.error("Access denied"));
    }

    /**
     * Returns a non-PII principal identifier for diagnostic logging: the user id (UUID)
     * stored in {@link Authentication#getDetails()} by {@code JwtAuthenticationFilter}.
     * Never returns {@code auth.getName()} — that is the email (PII). Falls back to
     * {@code "[anonymous]"} / {@code "[unknown]"} rather than risk leaking anything else.
     */
    private static String subjectOf(Authentication auth, boolean isUnauthenticated) {
        if (isUnauthenticated || auth == null) {
            return "[anonymous]";
        }
        return auth.getDetails() instanceof UUID userId ? userId.toString() : "[unknown]";
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleValidation(MethodArgumentNotValidException ex) {
        // Top-level message stays a generic sentinel; the per-field detail lives in the
        // `errors` map (field → message) so the mobile client can surface inline field
        // errors (ErrorMapperInterceptor._extractFieldErrors reads the top-level `errors`
        // key). Echoing the Bean Validation message for a known request-body field name is
        // safe: the DTO field names are part of the public API contract. The §A/§N leak
        // concern is enum constants, SQL fragments, and bound-value disclosure — those come
        // from HttpMessageNotReadableException / DataIntegrityViolationException, not from a
        // developer-authored @Size/@Pattern message on a declared field.
        //
        // ONE EXCEPTION (Phase 331 audit): a FieldError whose code is "typeMismatch" was NOT
        // authored by a @Size/@Pattern message — it is Spring's DataBinder auto-generating a
        // PropertyAccessException-derived default message that embeds the raw rejected value
        // verbatim, e.g. malformed `location.cityId=not-a-uuid` on an @ModelAttribute-bound
        // LocationFilter produced "...Invalid UUID string: not-a-uuid" in the response body —
        // a bound-value echo the ConstraintViolationException handler two methods below
        // explicitly promises NEVER to do (see its comment), and the same promise every
        // MethodArgumentTypeMismatchException-bound caller relies on. This branch closes that
        // gap without touching genuine Bean Validation messages, which stay verbatim.
        var fieldErrors = ex.getBindingResult().getFieldErrors();
        log.debug("Validation failed: {}", fieldErrors.stream()
                .map(FieldError::getDefaultMessage)
                .collect(Collectors.joining("; ")));

        Map<String, String> errors = fieldErrors.stream()
                .collect(Collectors.toMap(
                        FieldError::getField,
                        GlobalExceptionHandler::fieldErrorMessage,
                        // Two violations on the same field: keep the first, deterministic.
                        (first, second) -> first,
                        LinkedHashMap::new));

        String message = "Validation failed — check request parameters";
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.validationError(message, errors));
    }

    /**
     * The client-facing message for one {@link FieldError} — the caller's own {@code @Size}/
     * {@code @Pattern}/etc. message verbatim, EXCEPT a {@code "typeMismatch"}-coded error (a
     * failed type conversion, never a Bean Validation annotation), whose Spring-generated default
     * message embeds the raw rejected value and must not reach the client (§A/§N).
     */
    private static String fieldErrorMessage(FieldError fe) {
        if ("typeMismatch".equals(fe.getCode())) {
            return "Invalid value";
        }
        return fe.getDefaultMessage() != null ? fe.getDefaultMessage() : "Invalid value";
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiResponse<Void>> handleConstraintViolation(ConstraintViolationException ex) {
        // Detail logged at DEBUG only. Unlike @RequestBody validation, the property path here
        // includes the controller method + parameter name (e.g. "search.q") which is internal
        // API surface — so the `errors` map is keyed by the LEAF property name only (e.g. "q"),
        // and the bound values from ex.getMessage() are never echoed to the caller (§A/§N).
        log.debug("Constraint violation: {}", ex.getMessage());

        Map<String, String> errors = ex.getConstraintViolations().stream()
                .collect(Collectors.toMap(
                        v -> leafPropertyName(v.getPropertyPath().toString()),
                        v -> v.getMessage() != null ? v.getMessage() : "Invalid value",
                        (first, second) -> first,
                        LinkedHashMap::new));

        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.validationError("Validation failed — check request parameters", errors));
    }

    /**
     * Returns the last segment of a Bean Validation property path so the client sees the
     * caller-facing parameter name ({@code "q"}) rather than the internal
     * {@code methodName.paramName} path that {@link ConstraintViolationException} carries.
     */
    private static String leafPropertyName(String propertyPath) {
        int lastDot = propertyPath.lastIndexOf('.');
        return lastDot >= 0 ? propertyPath.substring(lastDot + 1) : propertyPath;
    }

    /**
     * A DB-level pessimistic lock attempt failed — either a wait exceeded {@code lock_timeout}
     * (transaction-scoped, set via {@code set_config('lock_timeout', '3s', true)} fused into the
     * same statement as the lock acquisition — Postgres {@code 55P03 lock_not_available}), or the
     * lock manager aborted this transaction to break a genuine deadlock (Postgres
     * {@code 40P01 deadlock_detected}).
     *
     * <p><b>Widened from {@code CannotAcquireLockException} to the common
     * {@link PessimisticLockingFailureException} superclass</b> (cycle-2 audit finding 2) — but with
     * a correction to the finding's premise, made after empirically reproducing a real {@code 40P01}
     * deadlock (a genuine two-transaction race, forced deterministically via {@code @MockitoSpyBean} +
     * {@code CyclicBarrier} against the pre-fix code) and inspecting the actual translation path: in
     * THIS codebase, every write goes through Spring Data JPA / Hibernate, and
     * {@code HibernateJpaDialect#convertHibernateAccessException} maps {@code
     * org.hibernate.exception.LockAcquisitionException} — Hibernate's classification for the WHOLE
     * Postgres lock/deadlock SQLSTATE class, {@code 40}/{@code 55}, covering BOTH a bare
     * {@code lock_timeout} wait AND a genuine deadlock — uniformly to {@link CannotAcquireLockException}.
     * {@link org.springframework.dao.DeadlockLoserDataAccessException} (what the finding assumed a
     * deadlock would surface as) is produced by Spring's plain-JDBC {@code SQLErrorCodeSQLExceptionTranslator}
     * path, which this JPA-only codebase never exercises — so the reproduced deadlock in fact mapped
     * to a 409 via the PRE-existing {@code CannotAcquireLockException}-only handler, with zero code
     * changes. The widening is kept anyway, as defense-in-depth against a LATENT rather than an
     * already-reachable gap: {@code DeadlockLoserDataAccessException} is a real sibling under
     * {@code PessimisticLockingFailureException} that a future direct {@code JdbcTemplate} call, or a
     * Hibernate/Spring version change to this classification, could still produce — handling the
     * shared superclass here catches that case too (and any other subtype, e.g.
     * {@link org.springframework.dao.LockTimeoutException}) with the identical "try again" semantics,
     * at zero cost to the currently-reachable case.
     *
     * <p>Lock-timeout sources: currently only
     * {@code BookingRepository.acquireClientAdvisoryLockWithTimeout} /
     * {@code acquireAdvisoryLock} / {@code acquireAdvisoryLockWithTimeout} /
     * {@code acquireWalkInPhoneLock},
     * {@code MasterServiceRepository.acquireBulkSetupLockWithTimeout} and
     * {@code AppointmentRepository.lockHeaderIfConfirmed} / {@code lockHeaderRegardlessOfStatus}, so
     * a flood of concurrent requests fails fast instead of parking a Hikari connection for the full
     * pool connection-timeout (booking advisory-lock DoS fix). This covers the authenticated booking
     * path ({@code BookingService.acquireClientLock}, before the client/master locks in
     * {@code doCreateBooking}/{@code rescheduleBooking}), the public guest-booking path
     * ({@code GuestBookingService.persistBooking}, before its master-only lock), and the visit-header
     * locks in {@code AppointmentTransitionService} — not an exhaustive list of every call site.
     * Mapped here to a clean 409 (the same "try again" semantics as the existing master/client-busy
     * 409s) rather than the 500 the generic handler would otherwise produce. No internal detail (SQL
     * state, query, timeout value) is echoed to the caller — only the exception's simple class name
     * is logged, at DEBUG (§I/§N).
     */
    @ExceptionHandler(PessimisticLockingFailureException.class)
    public ResponseEntity<ApiResponse<Void>> handlePessimisticLockingFailure(PessimisticLockingFailureException ex) {
        log.debug("Pessimistic locking failure (lock_timeout wait or deadlock): {}", ex.getClass().getSimpleName());
        return ResponseEntity
                .status(HttpStatus.CONFLICT)
                .body(ApiResponse.error(GENERIC_CONFLICT_MESSAGE));
    }

    /**
     * 503 for a statement the server cancelled at the pool's {@code statement_timeout} (SQLState {@code 57014}).
     * The type depends on where the query ran: Spring's {@link QueryTimeoutException} from repositories, commit and
     * {@code JdbcTemplate}; {@code org.hibernate.QueryTimeoutException} from a lazy load outside a repository.
     * Neither extends the other, so both are named (the wrapped form a Postgres cancel takes on a direct
     * {@code EntityManager} query is {@link #handlePersistence}). The app pool deliberately sets no session {@code lock_timeout},
     * so a lock wait that does not bound itself (every lock query is meant to fuse the transaction-local
     * {@code set_config('lock_timeout', '3s', true)}) and any runaway statement end here instead of in
     * {@link #handleGeneric}'s 500. Transient and retryable, hence 503 with the fixed
     * {@link ServiceUnavailableMessages#GENERIC} text.
     *
     * <p>A lock query belongs in a repository: outside one, a lock timeout ({@code 55P03}) or deadlock
     * ({@code 40P01}) is not translated and answers 500, not 409.
     *
     * <p>Each timeout is one ERROR line ({@code service=postgres}, {@code reason=statement_timeout}), so Sentry raises
     * one issue and {@code ExternalCallSentryThrottle} caps its volume. The detail names the exception class and the
     * line that ran the query. Never the exception, its message or the SQL (§I/§N).
     */
    @ExceptionHandler({
            QueryTimeoutException.class,
            org.hibernate.QueryTimeoutException.class})
    public ResponseEntity<ApiResponse<Void>> handleQueryTimeout(RuntimeException ex) {
        Throwable timeout = ex.getCause() instanceof org.hibernate.QueryTimeoutException cause ? cause : ex;
        ExternalCallFailure.of("postgres", "query")
                .reason("statement_timeout")
                .detail(timeout.getClass().getSimpleName() + " at " + applicationLocation(ex))
                .log(log);
        return ResponseEntity
                .status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(ApiResponse.error(ServiceUnavailableMessages.GENERIC));
    }

    /**
     * A direct {@code EntityManager} query cancelled by Postgres arrives as a bare {@code PersistenceException}
     * (the transaction is marked for rollback) with Hibernate's {@code QueryTimeoutException} as its cause: the same
     * 503. Every other persistence error keeps the 500 of {@link #handleGeneric}.
     */
    @ExceptionHandler(jakarta.persistence.PersistenceException.class)
    public ResponseEntity<ApiResponse<Void>> handlePersistence(jakarta.persistence.PersistenceException ex) {
        return ex.getCause() instanceof org.hibernate.QueryTimeoutException
                ? handleQueryTimeout(ex)
                : handleGeneric(ex);
    }

    /**
     * {@code Class.method(line)} of the first application stack frame, or {@code "unknown"}. Frames without a line
     * number are generated code (lazy-load and CGLIB proxies), not the place that ran the query. Brackets, not a
     * colon: {@code PiiRedactor} hides an unbroken run of 32 or more letters, digits and colons.
     */
    private static String applicationLocation(Throwable ex) {
        return Arrays.stream(ex.getStackTrace())
                .filter(frame -> frame.getClassName().startsWith(APPLICATION_PACKAGE) && frame.getLineNumber() > 0)
                .findFirst()
                .map(frame -> frame.getClassName().substring(frame.getClassName().lastIndexOf('.') + 1)
                        + "." + frame.getMethodName() + "(" + frame.getLineNumber() + ")")
                .orElse("unknown");
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiResponse<Void>> handleDataIntegrityViolation(DataIntegrityViolationException ex) {
        // Single static message — distinguishing "duplicate" from "foreign key" in the
        // HTTP body is an enumeration oracle (reveals which constraint fired). The real
        // cause is logged at DEBUG only, never echoed to the caller (§I/§N). Only the cause's class
        // and the constraint NAME are logged — never getMessage(): PgJDBC renders the
        // "Detail: Key (...)=(...)" / "Failing row contains (...)" line into it, i.e. user input (§B8).
        log.debug("Data integrity violation: cause={}, constraint={}",
                ex.getMostSpecificCause().getClass().getSimpleName(), violatedConstraintName(ex));
        return ResponseEntity
                .status(HttpStatus.CONFLICT)
                .body(ApiResponse.error("Request conflicts with existing data"));
    }

    /**
     * The violated constraint's name from Hibernate's structured {@code getConstraintName()} (a
     * schema identifier, never user data), or {@code "unknown"} when the chain carries none.
     */
    private static String violatedConstraintName(DataIntegrityViolationException ex) {
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (cause instanceof org.hibernate.exception.ConstraintViolationException hce
                    && hce.getConstraintName() != null) {
                return hce.getConstraintName();
            }
        }
        return "unknown";
    }

    @ExceptionHandler(JwtException.class)
    public ResponseEntity<ApiResponse<Void>> handleJwt(JwtException ex) {
        return ResponseEntity
                .status(HttpStatus.UNAUTHORIZED)
                .body(ApiResponse.error("Invalid or expired token"));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponse<Void>> handleMessageNotReadable(HttpMessageNotReadableException ex) {
        Throwable cause = ex.getMostSpecificCause();
        String safeMessage;

        if (cause instanceof InvalidFormatException ife
                && ife.getTargetType() != null
                && ife.getTargetType().isEnum()) {
            String rawName = ife.getPath().isEmpty() ? null
                    : ife.getPath().get(ife.getPath().size() - 1).getPropertyName();
            String fieldName = (rawName != null) ? rawName : "a field";
            safeMessage = "Invalid value for field '" + fieldName + "': not a recognised option";
        } else {
            safeMessage = "Request body is malformed or missing required fields";
        }

        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(safeMessage));
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ApiResponse<Void>> handleMissingParam(
            MissingServletRequestParameterException ex) {
        // Parameter name is not echoed — it discloses internal controller parameter names
        // on permitAll endpoints (Anti-Bug §I/§N).
        return ResponseEntity
                .badRequest()
                .body(ApiResponse.error("A required query parameter is missing"));
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleUnsupportedMediaType(HttpMediaTypeNotSupportedException ex) {
        return ResponseEntity
                .status(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
                .body(ApiResponse.error("Content-Type not supported. Use application/json"));
    }

    /**
     * Multipart upload endpoints (e.g. {@code POST /api/v1/media/avatar}) throw this
     * when the caller omits the required {@code file} part. Without an explicit mapping
     * the generic {@code Exception} fallback turns the missing-part error into a 500.
     * Closes the Anti-Bug Playbook § N gap for multipart endpoints.
     */
    @ExceptionHandler(MissingServletRequestPartException.class)
    public ResponseEntity<ApiResponse<Void>> handleMissingPart(MissingServletRequestPartException ex) {
        // Static message — the part name comes from server-side annotations today, but could
        // be attacker-influenced in future endpoints, so it is not interpolated anywhere
        // (neither the HTTP body nor the log). The client only needs to know to send
        // multipart/form-data with a 'file' field; the part name adds no diagnostic value (§I).
        log.debug("Missing required multipart request part");
        return ResponseEntity
                .badRequest()
                .body(ApiResponse.error("Required file part is missing"));
    }

    /**
     * Handles type-conversion failures for {@code @RequestParam} values.
     *
     * <p>When a caller passes a malformed value for a typed request parameter (e.g.
     * {@code ?filterMasterId=not-a-uuid}), Spring throws
     * {@link MethodArgumentTypeMismatchException} before the controller method is invoked.
     * Without this handler the exception falls through to {@link #handleGeneric}, producing
     * HTTP 500 and an "Unhandled exception" log entry. The correct status is 400.
     *
     * <p>{@link MethodArgumentTypeMismatchException#getName()} returns the parameter name
     * defined in the controller source (e.g. {@code "filterMasterId"}) — it is
     * framework-controlled, not user-supplied, so interpolating it into the response is safe.
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiResponse<Void>> handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
        String paramName = ex.getName() != null ? ex.getName() : "parameter";
        return ResponseEntity
                .badRequest()
                .body(ApiResponse.error("Invalid value for parameter '" + paramName + "'"));
    }

    @ExceptionHandler(EmailNotVerifiedException.class)
    public ResponseEntity<ApiResponse<EmailNotVerifiedResponse>> handleEmailNotVerified(
            EmailNotVerifiedException ex) {
        // No PII at any log level — log only the non-PII exception marker.
        // The email is still returned in the response body by design (the
        // authenticating account owner needs it to route to the verify screen).
        log.debug("Login rejected — {}", ex.getClass().getSimpleName());
        return ResponseEntity
                .status(HttpStatus.FORBIDDEN)
                .body(new ApiResponse<>(false,
                        new EmailNotVerifiedResponse("EMAIL_NOT_VERIFIED", ex.getEmail()),
                        "Email not verified"));
    }

    /**
     * Handles Spring MVC 6.x {@link NoResourceFoundException}, thrown when a request
     * targets a static resource path that does not exist (e.g. {@code /swagger-ui/index.html}
     * in production where Swagger is disabled). Without this handler the generic
     * {@link #handleGeneric} catch-all fires, logging at ERROR and returning HTTP 500.
     * The correct status is 404 and the log noise belongs at DEBUG.
     */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleNoResourceFound(NoResourceFoundException ex) {
        log.debug("Static resource not found: {}", ex.getResourcePath());
        return ResponseEntity
                .status(HttpStatus.NOT_FOUND)
                .body(ApiResponse.error("Resource not found"));
    }

    /**
     * Thrown by the multipart resolver when an uploaded request body exceeds the
     * configured {@code spring.servlet.multipart.max-*-size} (5 MB per file, 6 MB per request) or a Tomcat part limit:
     * more than {@code max-part-count} parts (default 50) or part headers over {@code max-part-header-size}. Without this
     * mapping the generic {@code Exception} fallback turns an oversized upload into
     * a 500. The correct status is 413 Payload Too Large. The static message does
     * not echo the configured limit (no internal-config disclosure, §I).
     */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiResponse<Void>> handleMaxUploadSize(MaxUploadSizeExceededException ex) {
        log.debug("Upload rejected — request body exceeds a multipart size or part limit");
        return ResponseEntity
                .status(HttpStatus.PAYLOAD_TOO_LARGE)
                .body(ApiResponse.error("Upload exceeds the maximum allowed size"));
    }

    /**
     * Wrong HTTP verb on an existing path — e.g. {@code GET /api/v1/book/{slug}/booking}, which
     * only maps {@code POST}.
     *
     * <h3>Why this handler is load-bearing and not cosmetic</h3>
     * Spring resolves handler exceptions through an ordered chain:
     * {@code ExceptionHandlerExceptionResolver} (order 0, i.e. THIS advice) runs BEFORE
     * {@code DefaultHandlerExceptionResolver} (order 2), which is the component that would
     * otherwise turn {@link HttpRequestMethodNotSupportedException} into a proper 405. With no
     * handler here, {@link #handleGeneric}'s {@code @ExceptionHandler(Exception.class)} matched
     * first and SHADOWED the framework's mapping: every wrong-verb request returned HTTP 500 and
     * wrote {@code log.error("Unhandled exception", ex)} with a full stack trace.
     *
     * <p>That was reachable without credentials. {@code /api/v1/book/**} is {@code permitAll} for
     * the guest-booking flow, so an anonymous caller looping {@code GET /api/v1/book/x/booking}
     * produced an unbounded stream of ERROR-level stack traces — log-volume exhaustion on a
     * metered host, and noise that buries real incidents. A wrong verb is client error, so it
     * belongs at DEBUG.
     *
     * <p>The {@code Allow} header is required by RFC 9110 §15.5.6 on every 405 and is exactly what
     * {@code DefaultHandlerExceptionResolver} would have emitted; it discloses nothing an
     * {@code OPTIONS} request would not.
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodNotSupported(
            HttpRequestMethodNotSupportedException ex) {
        log.debug("Method not allowed: {}", ex.getMethod());
        var response = ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED);
        var supported = ex.getSupportedHttpMethods();
        if (supported != null && !supported.isEmpty()) {
            response.allow(supported.toArray(new org.springframework.http.HttpMethod[0]));
        }
        return response.body(ApiResponse.error("Request method not supported"));
    }

    /**
     * The caller's {@code Accept} header matches nothing this endpoint can produce. Shadowed into
     * a 500 by {@link #handleGeneric} for exactly the same resolver-ordering reason as
     * {@link #handleMethodNotSupported} — and reachable from the same unauthenticated surface,
     * since {@code Accept} is caller-controlled on every request including {@code permitAll} ones.
     * 406 is the correct status; the response carries no body, so it discloses nothing about what
     * the endpoint does produce.
     *
     * <p><strong>The empty body is the contract, not an oversight</strong> (frozen in the {@code error-406.txt} wire
     * golden). JSON could be written here — every handler body is negotiated as JSON since Phase 750
     * ({@code JsonErrorResponseConfig}) — but a caller that refused JSON gets no envelope.
     */
    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<ApiResponse<Void>> handleMediaTypeNotAcceptable(
            HttpMediaTypeNotAcceptableException ex) {
        log.debug("Not acceptable — {}", ex.getClass().getSimpleName());
        return ResponseEntity.status(HttpStatus.NOT_ACCEPTABLE).build();
    }

    /**
     * Defensive companion to {@link #handleNoResourceFound}. {@link NoHandlerFoundException}
     * CANNOT fire in the current configuration — Spring only throws it when
     * {@code spring.mvc.throw-exception-if-no-handler-found} is on AND
     * {@code spring.web.resources.add-mappings} is off, and this repository sets neither (the
     * default resource mapping catches every unmatched path and raises
     * {@link NoResourceFoundException} instead).
     *
     * <p>It exists anyway because the day someone disables {@code add-mappings} — a normal thing
     * to do on an API-only service — the unmatched-path branch would silently move onto
     * {@link #handleGeneric} and start returning HTTP 500 with a stack trace for every 404-shaped
     * request, i.e. the exact defect {@link #handleMethodNotSupported} documents, re-opened by a
     * one-line property change. Three lines now cost less than that regression.
     */
    @ExceptionHandler(NoHandlerFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleNoHandlerFound(NoHandlerFoundException ex) {
        log.debug("No handler for {} {}", ex.getHttpMethod(), ex.getRequestURL());
        return ResponseEntity
                .status(HttpStatus.NOT_FOUND)
                .body(ApiResponse.error("Resource not found"));
    }

    /**
     * Phase 750 — the firewall validates header values lazily, so a refused one surfaces only when Spring MVC reads it.
     * The same empty 400 as the filter-chain refusal ({@code SecurityConfig#requestRejectedHandler}), and no ERROR
     * log: the bytes are caller-controlled.
     */
    @ExceptionHandler(RequestRejectedException.class)
    public ResponseEntity<Void> handleRequestRejected(RequestRejectedException ex) {
        log.debug("Request rejected by the firewall — {}", ex.getClass().getSimpleName());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).build();
    }

    /**
     * Phase 750 — an {@code Accept} list too long to negotiate is a 406. Only that case: Spring throws this type
     * (message ending {@code "Too many elements"}) from its specificity sort; any other invalid MIME type is our own
     * defect and stays a 500.
     */
    @ExceptionHandler(InvalidMimeTypeException.class)
    public ResponseEntity<ApiResponse<Void>> handleInvalidMimeType(InvalidMimeTypeException ex) {
        if (!String.valueOf(ex.getMessage()).endsWith(TOO_MANY_MIME_TYPES)) {
            return handleGeneric(ex);
        }
        log.debug("Not acceptable — {}", ex.getClass().getSimpleName());
        return ResponseEntity.status(HttpStatus.NOT_ACCEPTABLE).build();
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleGeneric(Exception ex) {
        log.error("Unhandled exception", ex);
        return ResponseEntity
                .status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ApiResponse.error("An unexpected error occurred"));
    }
}
