package com.beautica.common.exception;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.auth.Role;
import com.beautica.auth.dto.EmailAlreadyRegisteredResponse;
import com.beautica.auth.dto.EmailNotVerifiedResponse;
import com.beautica.booking.dto.ClientBookingConflictResponse;
import com.beautica.booking.entity.Booking;
import com.beautica.booking.enums.BookingStatus;
import com.beautica.common.ApiResponse;
import com.beautica.master.entity.Master;
import com.beautica.master.entity.MasterType;
import com.beautica.salon.dto.SalonDeletionBlockedResponse;
import com.beautica.service.dto.ServicePriceShapeMismatchResponse;
import com.beautica.service.entity.MasterServiceAssignment;
import com.beautica.service.entity.PriceType;
import com.beautica.service.entity.ServiceDefinition;
import com.beautica.user.User;
import tools.jackson.databind.exc.InvalidFormatException;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Path;
import jakarta.validation.constraints.NotNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.slf4j.LoggerFactory;
import org.springframework.core.MethodParameter;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.mock.http.MockHttpInputMessage;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authorization.AuthorizationDeniedException;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.firewall.RequestRejectedException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.InvalidMimeTypeException;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.servlet.NoHandlerFoundException;

import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("GlobalExceptionHandler — unit")
class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    // ── Logback ListAppender wiring ───────────────────────────────────────────
    // Attached to the GlobalExceptionHandler logger so tests can assert
    // that DEBUG-level messages are emitted without leaking to the client.

    private ListAppender<ILoggingEvent> listAppender;

    @BeforeEach
    void attachListAppender() {
        Logger handlerLogger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
        // Force DEBUG so the appender receives events regardless of the active log profile.
        // CI runs with -PtestLogLevel=INFO which would suppress debug() calls otherwise.
        handlerLogger.setLevel(Level.DEBUG);
        listAppender = new ListAppender<>();
        listAppender.start();
        handlerLogger.addAppender(listAppender);
    }

    @AfterEach
    void detachListAppender() {
        Logger handlerLogger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
        handlerLogger.detachAppender(listAppender);
        handlerLogger.setLevel(null);
        listAppender.stop();
        // handleAuthorizationDenied reads SecurityContextHolder — always clear it so a
        // populated context never bleeds into the next test (isolation, no order coupling).
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("Should return safe message when enum error occurs on array element")
    void should_returnSafeMessage_when_enumErrorOnArrayElement() {
        // Arrange — build an InvalidFormatException whose path contains an index-based
        // Reference (getFieldName() == null), simulating an error at e.g. roles[0].
        InvalidFormatException ife = new InvalidFormatException(
                (tools.jackson.core.JsonParser) null,
                "Cannot deserialise value",
                "INVALID_ENUM_VALUE",
                SelfRegistrationRoleStub.class
        );
        // Index-based reference: getFieldName() returns null for these.
        ife.prependPath(new Object(), 0);

        @SuppressWarnings("deprecation")
        HttpMessageNotReadableException ex = new HttpMessageNotReadableException(
                "JSON parse error", ife, new MockHttpInputMessage(new byte[0])
        );

        // Act
        ResponseEntity<ApiResponse<Void>> response = handler.handleMessageNotReadable(ex);

        // Assert
        assertThat(response.getStatusCode())
                .as("status must be 400")
                .isEqualTo(HttpStatus.BAD_REQUEST);

        String message = response.getBody().message();

        assertThat(message)
                .as("message must not contain the string 'null' as a field name")
                .doesNotContain("'null'");

        assertThat(message)
                .as("message must use the fallback field name 'a field'")
                .contains("a field");

        assertThat(message)
                .as("message must use the exact safe wording")
                .isEqualTo("Invalid value for field 'a field': not a recognised option");
    }

    @Test
    @DisplayName("Should not leak exception message when unhandled exception is thrown")
    void should_notLeakExceptionMessage_when_unhandledExceptionThrown() {
        // Arrange
        var ex = new RuntimeException("internal DB password is abc123");

        // Act
        ResponseEntity<ApiResponse<Void>> response = handler.handleGeneric(ex);

        // Assert
        assertThat(response.getStatusCode())
                .as("status must be 500 for an unhandled exception")
                .isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);

        String message = response.getBody().message();

        assertThat(message)
                .as("response must not leak the sensitive token 'abc123'")
                .doesNotContain("abc123");

        assertThat(message)
                .as("response must not leak the phrase 'DB password'")
                .doesNotContain("DB password");

        assertThat(message)
                .as("response must be exactly the generic safe message")
                .isEqualTo("An unexpected error occurred");
    }

    @Test
    @DisplayName("Phase 379 — GoneException → 410, data.code BOOKING_LINK_RETIRED, constant message, no slug")
    void should_return410WithStableCode_when_goneExceptionThrown() {
        // Arrange
        var ex = GoneException.bookingLinkRetired();

        // Act
        ResponseEntity<ApiResponse<GoneErrorResponse>> response = handler.handleGone(ex);

        // Assert
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(response.getBody().success()).isFalse();
        assertThat(response.getBody().data()).isEqualTo(new GoneErrorResponse("BOOKING_LINK_RETIRED"));
        assertThat(response.getBody().message()).isEqualTo("Booking link is no longer valid");
        assertThat(response.getBody().errors()).isNull();
    }

    @Test
    @DisplayName("Phase 379 audit (perf F1) — 410 is immutable → Cache-Control public, max-age=0, s-maxage=3600")
    void should_setEdgeCacheableCacheControl_when_goneExceptionThrown() {
        // Arrange
        var ex = GoneException.bookingLinkRetired();

        // Act
        ResponseEntity<ApiResponse<GoneErrorResponse>> response = handler.handleGone(ex);

        // Assert
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("max-age=0, public, s-maxage=3600");
    }

    @Test
    @DisplayName("Phase 379 D9 — the 404 body is untouched by the 410 handler: data null, generic message")
    void should_keep404BodyUnchanged_when_goneHandlerAdded() {
        // Arrange
        var ex = new NotFoundException("Booking page not found");

        // Act
        ResponseEntity<ApiResponse<Void>> response = handler.handleNotFound(ex);

        // Assert
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody().data()).isNull();
        assertThat(response.getBody().message()).isEqualTo("Resource not found");
    }

    @Test
    @DisplayName("Should return 404 with generic message when NotFoundException is thrown")
    void should_return404_when_notFoundExceptionThrown() {
        // Arrange — internal message "Master not found" must NOT be echoed in the response
        // (it leaks internal data model structure e.g. "Salon not found for owner").
        var ex = new NotFoundException("Master not found");

        // Act
        ResponseEntity<ApiResponse<Void>> response = handler.handleNotFound(ex);

        // Assert
        assertThat(response.getStatusCode())
                .as("status must be 404")
                .isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(response.getBody().success())
                .as("success must be false")
                .isFalse();

        assertThat(response.getBody().message())
                .as("message must be the generic safe string — never ex.getMessage()")
                .isEqualTo("Resource not found");

        assertThat(response.getBody().message())
                .as("message must NOT leak the internal exception text")
                .doesNotContain("Master not found");
    }

    @Test
    @DisplayName("Should return 403 with generic message when ForbiddenException is thrown")
    void should_return403_when_forbiddenExceptionThrown() {
        // Arrange — use an internal message that must NOT be echoed to the client
        var ex = new ForbiddenException("Access denied");

        // Act
        ResponseEntity<ApiResponse<Void>> response = handler.handleForbidden(ex);

        // Assert
        assertThat(response.getStatusCode())
                .as("status must be 403")
                .isEqualTo(HttpStatus.FORBIDDEN);

        assertThat(response.getBody().success())
                .as("success must be false")
                .isFalse();

        assertThat(response.getBody().message())
                .as("response body must be the generic 'Access denied' string")
                .isEqualTo("Access denied");
    }

    @Test
    @DisplayName("Should not leak internal UUID when ForbiddenException carries master UUID")
    void should_notLeakUuid_when_forbiddenExceptionContainsMasterUuid() {
        // Arrange — simulates ForbiddenException("Master " + uuid + " does not own ...") pattern
        var internalUuid = "550e8400-e29b-41d4-a716-446655440000";
        var ex = new ForbiddenException("Master " + internalUuid + " does not own this booking");

        // Act
        ResponseEntity<ApiResponse<Void>> response = handler.handleForbidden(ex);

        // Assert
        assertThat(response.getStatusCode())
                .as("status must be 403")
                .isEqualTo(HttpStatus.FORBIDDEN);

        assertThat(response.getBody().message())
                .as("response must not leak the UUID from the internal exception message")
                .doesNotContain(internalUuid)
                .isEqualTo("Access denied");
    }

    @Test
    @DisplayName("handleForbidden — emits static DEBUG marker without leaking ex.getMessage() PII")
    void should_emitDebugLog_when_forbiddenExceptionThrown() {
        // Arrange — the message intentionally contains PII-like content to verify it is NEVER logged.
        // Anti-Bug Playbook § I: a future dev may write new ForbiddenException("Master " + uuid + "...")
        // so the log line must use the static class name, not ex.getMessage().
        String piiMessage = "Master 550e8400-e29b-41d4-a716-446655440000 does not own salon abc";
        var ex = new ForbiddenException(piiMessage);
        listAppender.list.clear();

        // Act
        handler.handleForbidden(ex);

        // Assert — exactly one DEBUG event was emitted
        List<ILoggingEvent> debugEvents = listAppender.list.stream()
                .filter(e -> e.getLevel() == Level.DEBUG)
                .toList();
        assertThat(debugEvents)
                .as("handleForbidden must emit exactly one DEBUG log for server-side triage")
                .hasSize(1);

        String logLine = debugEvents.get(0).getFormattedMessage();
        // Static marker — class name only, never the message content
        assertThat(logLine)
                .as("DEBUG log must contain the static class-name marker")
                .contains("ForbiddenException");
        // PII guard — message text must not appear in the log (Anti-Bug § I)
        assertThat(logLine)
                .as("DEBUG log must NOT echo ex.getMessage() which may carry PII")
                .doesNotContain(piiMessage);
    }

    // ── AuthorizationDeniedException — enriched 403 WARN (method-security path) ────
    // Regression guard for the access-denied logging enrichment: when a wrong-role
    // principal is denied, the WARN line MUST carry the HTTP method + request URI +
    // authorities (so a future 403 is self-diagnosing) and the non-PII subject (the
    // user id from Authentication.getDetails()), while the 403/401 body stays unchanged.
    //
    // Against the PRE-enrichment code (which logged nothing — Spring's opaque
    // "Resolved [AuthorizationDeniedException: Access Denied]" carried no path/principal)
    // every "log must contain method/uri/authorities" assertion below FAILS, because no
    // WARN event is emitted by the handler at all. That is the regression these pin.

    /** A wrong-role authentication: CLIENT principal carrying the user id in getDetails(). */
    private static UsernamePasswordAuthenticationToken clientAuth(UUID userId, String email) {
        var auth = new UsernamePasswordAuthenticationToken(
                email, "N/A", List.of(new SimpleGrantedAuthority("ROLE_CLIENT")));
        auth.setDetails(userId); // mirrors JwtAuthenticationFilter.setDetails(userId)
        return auth;
    }

    private static AuthorizationDeniedException accessDenied() {
        return new AuthorizationDeniedException("Access Denied", new AuthorizationDecision(false));
    }

    @Test
    @DisplayName("handleAuthorizationDenied — 403 unchanged body + WARN carries method, URI, authorities, non-PII subject")
    void should_logEnrichedWarnAndReturn403_when_clientDeniedByMethodSecurity() {
        // Arrange — a CLIENT principal denied at a SALON_MASTER/INDEPENDENT_MASTER-only
        // endpoint (e.g. GET /api/v1/masters/me). The email is PII and must NEVER be logged;
        // the user id (getDetails()) is the non-PII subject that MUST be logged.
        UUID userId = UUID.randomUUID();
        String email = "pii-canary-deny-9c1f@beautica.test";
        SecurityContextHolder.getContext().setAuthentication(clientAuth(userId, email));

        var request = new MockHttpServletRequest("GET", "/api/v1/masters/me");
        request.setQueryString("secretToken=leak-me"); // query string must NOT be logged
        listAppender.list.clear();

        // Act
        ResponseEntity<ApiResponse<Void>> response =
                handler.handleAuthorizationDenied(accessDenied(), request);

        // Assert — HTTP contract unchanged: 403 with the generic "Access denied" body
        assertThat(response.getStatusCode())
                .as("an authenticated wrong-role caller must get 403")
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(response.getBody().success())
                .as("success must be false")
                .isFalse();
        assertThat(response.getBody().message())
                .as("body must remain the generic 'Access denied' string")
                .isEqualTo("Access denied");

        // Assert — exactly one WARN event was emitted (pre-enrichment: zero → FAILS here)
        List<ILoggingEvent> warnEvents = listAppender.list.stream()
                .filter(e -> e.getLevel() == Level.WARN)
                .toList();
        assertThat(warnEvents)
                .as("handleAuthorizationDenied must emit exactly one enriched WARN for triage")
                .hasSize(1);

        String logLine = warnEvents.get(0).getFormattedMessage();
        // The three diagnostic anchors that make a 403 self-diagnosing.
        assertThat(logLine)
                .as("WARN must carry the HTTP method so the denied request is identifiable")
                .contains("GET");
        assertThat(logLine)
                .as("WARN must carry the request URI so the denied endpoint is identifiable")
                .contains("/api/v1/masters/me");
        assertThat(logLine)
                .as("WARN must carry the principal's authorities so the missing role is obvious")
                .contains("ROLE_CLIENT");
        // Non-PII subject present (the user id), PII (email) absent.
        assertThat(logLine)
                .as("WARN must carry the non-PII subject (user id from getDetails())")
                .contains(userId.toString());

        // PII / secret guard — neither the email nor the query string may appear anywhere.
        assertThat(logLine)
                .as("WARN must NOT log the email (PII) — getName() is the email")
                .doesNotContain(email);
        assertThat(logLine)
                .as("WARN must NOT log the query string (may carry tokens/secrets)")
                .doesNotContain("secretToken")
                .doesNotContain("leak-me");

        // No JWT-shaped substring may leak into the log (three dot-separated base64 segments).
        boolean jwtShaped = listAppender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .anyMatch(m -> m.matches(".*[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}.*"));
        assertThat(jwtShaped)
                .as("no log event may contain a JWT-shaped token")
                .isFalse();
    }

    @Test
    @DisplayName("handleAuthorizationDenied — 401 + WARN authorities=[none], subject=[anonymous] for an unauthenticated caller")
    void should_logEnrichedWarnAndReturn401_when_unauthenticatedCallerDenied() {
        // Arrange — an anonymous principal (filter-chain / pre-auth denial). The body must
        // be 401 "Authentication required" (NOT 403), and the WARN must still carry the
        // method + URI but redact authorities/subject to safe placeholders.
        var anon = new AnonymousAuthenticationToken(
                "key", "anonymousUser",
                List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS")));
        SecurityContextHolder.getContext().setAuthentication(anon);

        var request = new MockHttpServletRequest("DELETE", "/api/v1/masters/me");
        listAppender.list.clear();

        // Act
        ResponseEntity<ApiResponse<Void>> response =
                handler.handleAuthorizationDenied(accessDenied(), request);

        // Assert — unauthenticated callers get 401, not 403
        assertThat(response.getStatusCode())
                .as("an unauthenticated caller must get 401, not 403")
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(response.getBody().message())
                .as("401 body must be the generic 'Authentication required' string")
                .isEqualTo("Authentication required");

        // Assert — WARN still carries method + URI, with redacted principal fields
        List<ILoggingEvent> warnEvents = listAppender.list.stream()
                .filter(e -> e.getLevel() == Level.WARN)
                .toList();
        assertThat(warnEvents)
                .as("an unauthenticated denial must still emit exactly one WARN for triage")
                .hasSize(1);

        String logLine = warnEvents.get(0).getFormattedMessage();
        assertThat(logLine)
                .as("WARN must carry the HTTP method even for anonymous denials")
                .contains("DELETE");
        assertThat(logLine)
                .as("WARN must carry the request URI even for anonymous denials")
                .contains("/api/v1/masters/me");
        assertThat(logLine)
                .as("authorities must be redacted to [none] for an unauthenticated caller")
                .contains("[none]");
        assertThat(logLine)
                .as("subject must be redacted to [anonymous] — the real ROLE_ANONYMOUS authority must not leak")
                .contains("[anonymous]")
                .doesNotContain("ROLE_ANONYMOUS");
    }

    @Test
    @DisplayName("Should return 409 with generic message and NOT echo internal message when CONFLICT BusinessException")
    void should_return409_when_conflictExceptionThrown() {
        // Arrange — internal message must NOT appear in the response body (Finding 1 fix)
        var ex = new BusinessException(HttpStatus.CONFLICT, "User already holds a master profile of a different type");

        // Act
        ResponseEntity<ApiResponse<Void>> response = handler.handleBusiness(ex);

        // Assert
        assertThat(response.getStatusCode())
                .as("status must be 409")
                .isEqualTo(HttpStatus.CONFLICT);

        assertThat(response.getBody().success())
                .as("success must be false")
                .isFalse();

        assertThat(response.getBody().message())
                .as("response must use the generic conflict message — never echo internal state")
                .isEqualTo("Request could not be completed due to a conflict");

        assertThat(response.getBody().message())
                .as("internal master-type detail must not reach the caller")
                .doesNotContain("master profile");
    }

    @Test
    @DisplayName("Should return 400 with generic message and NOT echo internal message when BAD_REQUEST BusinessException")
    void should_return400_with_genericMessage_when_badRequestBusinessException() {
        // Arrange
        var ex = new BusinessException(HttpStatus.BAD_REQUEST, "Salon is not active");

        // Act
        ResponseEntity<ApiResponse<Void>> response = handler.handleBusiness(ex);

        // Assert
        assertThat(response.getStatusCode())
                .as("status must be 400")
                .isEqualTo(HttpStatus.BAD_REQUEST);

        assertThat(response.getBody().message())
                .as("message must be the generic 'Invalid request' string")
                .isEqualTo("Invalid request");

        assertThat(response.getBody().message())
                .as("internal salon-state detail must not reach the caller")
                .doesNotContain("Salon is not active");
    }

    @Test
    @DisplayName("Should return 400 'Verification failed' (not the generic 'Invalid request') when Turnstile rejects (phase 382)")
    void should_return400_withVerificationFailed_when_turnstileRejected() {
        ResponseEntity<ApiResponse<Void>> response = handler.handleTurnstileRejected(new TurnstileRejectedException());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().success()).isFalse();
        assertThat(response.getBody().message()).isEqualTo("Verification failed");
    }

    @Test
    @DisplayName("Should echo the allow-listed Turnstile-unavailable 503 message (phase 382)")
    void should_return503_withAllowListedMessage_when_turnstileUnavailable() {
        var response = handler.handleBusiness(new BusinessException(
                HttpStatus.SERVICE_UNAVAILABLE, ServiceUnavailableMessages.TURNSTILE_UNAVAILABLE));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody().message()).isEqualTo(ServiceUnavailableMessages.TURNSTILE_UNAVAILABLE);
    }

    @Test
    @DisplayName("Should return 422 and SURFACE the user-facing message when UNPROCESSABLE_ENTITY BusinessException")
    void should_return422_with_message_when_unprocessableEntityBusinessException() {
        // Arrange — 422 carries deliberate, user-facing domain copy (Phase 13.4 cancel
        // window). Unlike CONFLICT/BAD_REQUEST, this message must reach the client verbatim.
        var ex = new BusinessException(
                HttpStatus.UNPROCESSABLE_ENTITY,
                "Скасування недоступне — менше ніж 2 год до запису");

        // Act
        ResponseEntity<ApiResponse<Void>> response = handler.handleBusiness(ex);

        // Assert
        assertThat(response.getStatusCode())
                .as("status must be 422")
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        assertThat(response.getBody().message())
                .as("422 user-facing copy must be surfaced verbatim")
                .isEqualTo("Скасування недоступне — менше ніж 2 год до запису");
    }

    @Test
    @DisplayName("Should return 422 and SURFACE the message when UNPROCESSABLE_CONTENT BusinessException (B709 D22)")
    void should_return422_with_message_when_unprocessableContentBusinessException() {
        var ex = new BusinessException(HttpStatus.UNPROCESSABLE_CONTENT, "Скасування недоступне");

        ResponseEntity<ApiResponse<Void>> response = handler.handleBusiness(ex);

        assertThat(response.getStatusCode().value()).isEqualTo(422);
        assertThat(response.getBody().message()).isEqualTo("Скасування недоступне");
    }

    @ParameterizedTest(name = "503 echoes allow-listed message: {0}")
    @MethodSource("allowListedServiceUnavailableMessages")
    @DisplayName("503 echoes every allow-listed fixed message unchanged")
    void should_echoMessage_when_serviceUnavailableMessageIsAllowListed(String message) {
        var response = handler.handleBusiness(new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, message));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody().message()).isEqualTo(message);
    }

    static java.util.stream.Stream<String> allowListedServiceUnavailableMessages() {
        return ServiceUnavailableMessages.ALLOWED.stream();
    }

    @Test
    @DisplayName("the 503 allow-list contains exactly the expected set")
    void should_containExactlyExpectedMessages_when_inspectingServiceUnavailableAllowList() {
        assertThat(ServiceUnavailableMessages.ALLOWED).containsExactlyInAnyOrder(
                "Media storage is not configured",
                "Service setup is busy for this master, please retry",
                "Support channel is not configured",
                "Could not send the verification code",
                "Portfolio is busy, please retry",
                "Verification is temporarily unavailable, please retry",
                "Search is busy, please retry");
    }

    @Test
    @DisplayName("503 with a non-allow-listed message returns the generic string and leaks nothing")
    void should_returnGenericMessage_when_serviceUnavailableMessageNotAllowListed() {
        var ex = new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "jdbc:postgresql://db:5432 refused");

        var response = handler.handleBusiness(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody().message()).isEqualTo("Service temporarily unavailable");
    }

    @Test
    @DisplayName("503 with a null message returns the generic string")
    void should_returnGenericMessage_when_serviceUnavailableMessageNull() {
        var response = handler.handleBusiness(new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, null));

        assertThat(response.getBody().message()).isEqualTo("Service temporarily unavailable");
    }

    @Test
    @DisplayName("handleBusiness — a 409's internal message is emitted at WARN for server-side triage (phase 500)")
    void should_emitWarnLog_when_conflictBusinessExceptionThrown() {
        // Arrange
        String internalMessage = "Owner master profile already exists in a different salon";
        var ex = new ConflictException(internalMessage);
        listAppender.list.clear();

        // Act
        handler.handleBusiness(ex);

        // Assert — exactly one WARN event containing the internal message
        List<ILoggingEvent> warnEvents = listAppender.list.stream()
                .filter(e -> e.getLevel() == Level.WARN)
                .toList();
        assertThat(warnEvents)
                .as("handleBusiness must emit exactly one WARN log for a 409")
                .hasSize(1);
        assertThat(warnEvents.get(0).getFormattedMessage())
                .as("WARN log must contain the original internal message")
                .contains(internalMessage);
    }

    @Test
    @DisplayName("handleDataIntegrityViolation — returns 409 with static message and never leaks the DB constraint cause")
    void should_return409StaticMessage_when_dataIntegrityViolationThrown() {
        // Arrange — a DataIntegrityViolationException whose most-specific cause carries a
        // leaky DB constraint name (the kind Postgres emits: "duplicate key value violates
        // unique constraint \"uq_users_email\""). The handler must collapse every variant —
        // unique violation, FK violation, NOT-NULL violation — to one static body so the
        // client cannot use the message as an enumeration oracle (which constraint fired),
        // and the constraint/column/value detail must never reach the caller (§I/§N).
        String leakyCause = "duplicate key value violates unique constraint \"uq_users_email\"";
        var ex = new DataIntegrityViolationException("could not execute statement",
                new RuntimeException(leakyCause));

        // Act
        ResponseEntity<ApiResponse<Void>> response = handler.handleDataIntegrityViolation(ex);

        // Assert — HTTP contract
        assertThat(response.getStatusCode())
                .as("data-integrity violation must map to 409")
                .isEqualTo(HttpStatus.CONFLICT);

        assertThat(response.getBody().success())
                .as("success must be false")
                .isFalse();

        assertThat(response.getBody().message())
                .as("message must be the single static conflict string")
                .isEqualTo("Request conflicts with existing data");

        // Assert — no leak of the underlying constraint detail in the response body
        assertThat(response.getBody().message())
                .as("response must NOT leak the constraint name 'uq_users_email'")
                .doesNotContain("uq_users_email");

        assertThat(response.getBody().message())
                .as("response must NOT leak the raw DB error phrase")
                .doesNotContain("duplicate key")
                .doesNotContain("unique constraint");
    }

    @Test
    @DisplayName("handleDataIntegrityViolation — DEBUG log carries cause class + constraint name only, never the PgJDBC detail")
    void should_logConstraintNameButNotDetail_when_dataIntegrityViolationThrown() {
        // Arrange — PgJDBC renders the DETAIL line (the caller's own input) into the SQLException
        // message; Hibernate exposes the constraint NAME structurally. Only the latter may be logged (§B8).
        String userInput = "victim@example.com";
        var sqlCause = new java.sql.SQLException("ERROR: insert or update on table \"bookings\" violates foreign key "
                + "constraint \"fk_bookings_master\"\n  Detail: Key (email)=(" + userInput + ") is not present.");
        var ex = new DataIntegrityViolationException("could not execute statement",
                new org.hibernate.exception.ConstraintViolationException(
                        "could not execute statement", sqlCause, "fk_bookings_master"));
        listAppender.list.clear();

        // Act
        handler.handleDataIntegrityViolation(ex);

        // Assert — exactly one DEBUG event: constraint name + cause class, no user input
        List<ILoggingEvent> debugEvents = listAppender.list.stream()
                .filter(e -> e.getLevel() == Level.DEBUG)
                .toList();
        assertThat(debugEvents)
                .as("handleDataIntegrityViolation must emit exactly one DEBUG log for triage")
                .hasSize(1);
        assertThat(debugEvents.get(0).getFormattedMessage())
                .as("DEBUG log names the constraint and the cause class for ops triage")
                .contains("constraint=fk_bookings_master")
                .contains("cause=SQLException")
                .doesNotContain(userInput)
                .doesNotContain("Detail");
        boolean nonDebugEvent = listAppender.list.stream().anyMatch(e -> e.getLevel() != Level.DEBUG);
        assertThat(nonDebugEvent).as("nothing logged above DEBUG").isFalse();
    }

    @Test
    @DisplayName("handleDataIntegrityViolation — no structured constraint name → logs 'unknown', never the raw message")
    void should_logUnknownConstraint_when_noHibernateCauseInChain() {
        // Arrange — a bare cause whose message carries user data and no structured constraint name.
        String userInput = "Failing row contains (secret-name)";
        var ex = new DataIntegrityViolationException("could not execute statement",
                new RuntimeException(userInput));
        listAppender.list.clear();

        // Act
        handler.handleDataIntegrityViolation(ex);

        // Assert
        assertThat(listAppender.list)
                .singleElement()
                .extracting(ILoggingEvent::getFormattedMessage)
                .asString()
                .contains("constraint=unknown")
                .contains("cause=RuntimeException")
                .doesNotContain("secret-name");
    }

    @Test
    @DisplayName("Should return 400 with non-blank message when @Valid constraint violation occurs")
    void should_return400_with_nonBlankMessage_when_validationFails() throws NoSuchMethodException {
        // Arrange — build a MethodArgumentNotValidException with one field error
        MethodParameter param = new MethodParameter(
                GlobalExceptionHandlerTest.class.getDeclaredMethod("dummyMethod", String.class), 0);
        var bindingResult = new BeanPropertyBindingResult(new Object(), "target");
        bindingResult.addError(new FieldError("target", "email", "must not be blank"));
        var ex = new MethodArgumentNotValidException(param, bindingResult);

        // Act
        ResponseEntity<ApiResponse<Void>> response = handler.handleValidation(ex);

        // Assert
        assertThat(response.getStatusCode())
                .as("status must be 400")
                .isEqualTo(HttpStatus.BAD_REQUEST);

        assertThat(response.getBody().success())
                .as("success must be false")
                .isFalse();

        assertThat(response.getBody().message())
                .as("message must be the generic sentinel — constraint text must not be echoed to clients")
                .isEqualTo("Validation failed — check request parameters");
    }

    @Test
    @DisplayName("handleValidation — populates top-level errors map (field → message) for the mobile client")
    void should_populateErrorsMap_when_validationFails() throws NoSuchMethodException {
        // Arrange — two field errors so the map shape is exercised; the mobile
        // ErrorMapperInterceptor reads this top-level `errors` key to render inline errors.
        MethodParameter param = new MethodParameter(
                GlobalExceptionHandlerTest.class.getDeclaredMethod("dummyMethod", String.class), 0);
        var bindingResult = new BeanPropertyBindingResult(new Object(), "target");
        bindingResult.addError(new FieldError("target", "instagram",
                "Instagram must be a handle (e.g. @username) or a full instagram.com URL"));
        bindingResult.addError(new FieldError("target", "bio", "Bio must not exceed 2000 characters"));
        var ex = new MethodArgumentNotValidException(param, bindingResult);

        // Act
        ResponseEntity<ApiResponse<Void>> response = handler.handleValidation(ex);

        // Assert
        assertThat(response.getBody().errors())
                .as("errors map must carry the per-field messages keyed by field name")
                .containsEntry("instagram",
                        "Instagram must be a handle (e.g. @username) or a full instagram.com URL")
                .containsEntry("bio", "Bio must not exceed 2000 characters");

        assertThat(response.getBody().message())
                .as("top-level message must remain the generic sentinel")
                .isEqualTo("Validation failed — check request parameters");
    }

    @Test
    @DisplayName("handleValidation — a typeMismatch field error (failed type conversion) never echoes the "
            + "raw rejected value; a genuine @Pattern/@Size message on another field is untouched (Phase 331 audit)")
    void should_genericizeTypeMismatchMessage_butKeepBeanValidationMessagesVerbatim_when_validationFails()
            throws NoSuchMethodException {
        // Arrange — mirrors what Spring's DataBinder actually produces for a malformed
        // @ModelAttribute-bound UUID field (e.g. GET .../suggestions?location.cityId=not-a-uuid):
        // code "typeMismatch", rejectedValue the raw string, and a Spring-generated default
        // message that embeds it verbatim — exactly the shape that leaked "not-a-uuid" into the
        // response body before this fix (SearchSuggestionIT.should_return400_when_cityIdIsMalformed).
        MethodParameter param = new MethodParameter(
                GlobalExceptionHandlerTest.class.getDeclaredMethod("dummyMethod", String.class), 0);
        var bindingResult = new BeanPropertyBindingResult(new Object(), "target");
        bindingResult.addError(new FieldError(
                "target", "location.cityId", "not-a-uuid", true, new String[]{"typeMismatch"}, null,
                "Failed to convert value of type 'java.lang.String' to required type "
                        + "'java.util.UUID'; Invalid UUID string: not-a-uuid"));
        // A genuine Bean Validation message on a sibling field — must stay verbatim (it is
        // developer-authored, declared-field-name-safe text, never a bound-value echo).
        bindingResult.addError(new FieldError("target", "q", "q must be at most 50 characters"));
        var ex = new MethodArgumentNotValidException(param, bindingResult);

        ResponseEntity<ApiResponse<Void>> response = handler.handleValidation(ex);

        assertThat(response.getBody().errors().get("location.cityId"))
                .as("the raw rejected value must never reach the client")
                .isEqualTo("Invalid value")
                .doesNotContain("not-a-uuid");
        assertThat(response.getBody().errors())
                .as("a genuine Bean Validation message on another field is unaffected")
                .containsEntry("q", "q must be at most 50 characters");
    }

    @Test
    @DisplayName("Should return 400 with static message when MissingServletRequestPartException is thrown")
    void should_return400_when_missingRequestPart() {
        // Arrange — multipart endpoint called without the required 'file' part
        var ex = new MissingServletRequestPartException("file");

        // Act
        ResponseEntity<ApiResponse<Void>> response = handler.handleMissingPart(ex);

        // Assert
        assertThat(response.getStatusCode())
                .as("status must be 400 for missing multipart part")
                .isEqualTo(HttpStatus.BAD_REQUEST);

        assertThat(response.getBody().success())
                .as("success must be false")
                .isFalse();

        assertThat(response.getBody().message())
                .as("message must be the static string — part name must not be interpolated")
                .isEqualTo("Required file part is missing");
    }

    @Test
    @DisplayName("Should not echo attacker-controlled part name in response")
    void should_notEchoPartName_when_partNameIsAttackerControlled() {
        // Arrange — simulate an attacker-supplied part name that should never reach the response
        var ex = new MissingServletRequestPartException("<script>alert(1)</script>");

        // Act
        ResponseEntity<ApiResponse<Void>> response = handler.handleMissingPart(ex);

        // Assert — the attacker string must not appear anywhere in the message
        assertThat(response.getBody().message())
                .as("attacker-controlled part name must not be echoed in the response body")
                .doesNotContain("<script>")
                .isEqualTo("Required file part is missing");
    }

    @Test
    @DisplayName("should return 400 with safe param name when UUID request param is malformed")
    void should_return400_with_safe_param_name_when_UUID_param_is_malformed() {
        // Arrange — mock avoids the complex MethodParameter constructor setup
        MethodArgumentTypeMismatchException ex = mock(MethodArgumentTypeMismatchException.class);
        when(ex.getName()).thenReturn("filterMasterId");

        // Act
        ResponseEntity<ApiResponse<Void>> response = handler.handleTypeMismatch(ex);

        // Assert
        assertThat(response.getStatusCode())
                .as("status must be 400 for a malformed request parameter")
                .isEqualTo(HttpStatus.BAD_REQUEST);

        assertThat(response.getBody().success())
                .as("success must be false")
                .isFalse();

        assertThat(response.getBody().message())
                .as("message must contain the safe parameter name")
                .contains("filterMasterId");

        assertThat(response.getBody().message())
                .as("message must not echo any user-supplied value")
                .doesNotContain("not-a-uuid");
    }

    @Test
    @DisplayName("Should NOT log the email at any level when handling EmailNotVerifiedException (PII)")
    void should_notLogEmail_when_handlingEmailNotVerified() {
        // Arrange — a recognisably-unique email so a leak is unambiguous.
        String email = "pii-leak-canary-7f3a@beautica.test";
        var ex = new EmailNotVerifiedException(email);

        // Act
        ResponseEntity<ApiResponse<EmailNotVerifiedResponse>> response =
                handler.handleEmailNotVerified(ex);

        // Assert — status + body contract preserved (email returned BY DESIGN
        // in the body so the account owner can route to the verify screen).
        assertThat(response.getStatusCode())
                .as("unverified login must map to 403")
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(response.getBody().data().email())
                .as("email is intentionally returned in the response body")
                .isEqualTo(email);

        // The log MUST NOT contain the email at any level (the §I regression).
        boolean leaked = listAppender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .anyMatch(m -> m.contains(email));
        assertThat(leaked)
                .as("no log event may contain the email address — PII at any level")
                .isFalse();

        // A non-PII marker IS logged for server-side triage.
        boolean markerLogged = listAppender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .anyMatch(m -> m.contains("EmailNotVerifiedException"));
        assertThat(markerLogged)
                .as("a non-PII exception marker should still be logged at DEBUG")
                .isTrue();
    }

    @Test
    @DisplayName("Should return 409 with EMAIL_ALREADY_REGISTERED code when EmailAlreadyRegisteredException is thrown")
    void should_return409WithEmailAlreadyRegisteredCode_when_emailAlreadyRegisteredExceptionThrown() {
        // Arrange — the toggle-on branch of AuthService.register throws this exception.
        // The handler must emit the structured EmailAlreadyRegisteredResponse body
        // (with the EMAIL_ALREADY_REGISTERED code) instead of letting handleBusiness
        // catch it and return the generic "Request could not be completed due to a conflict".
        var ex = new EmailAlreadyRegisteredException();

        // Act
        ResponseEntity<ApiResponse<EmailAlreadyRegisteredResponse>> response =
                handler.handleEmailAlreadyRegistered(ex);

        // Assert
        assertThat(response.getStatusCode())
                .as("duplicate-email disclosure must map to 409")
                .isEqualTo(HttpStatus.CONFLICT);

        assertThat(response.getBody().success())
                .as("success must be false")
                .isFalse();

        // Reference the constant — a rename of EmailAlreadyRegisteredException.ERROR_CODE
        // must fail this test, not silently break the mobile client's routing logic.
        assertThat(response.getBody().data().code())
                .as("code must be the stable EMAIL_ALREADY_REGISTERED constant")
                .isEqualTo(EmailAlreadyRegisteredException.ERROR_CODE);

        assertThat(response.getBody().message())
                .as("message must be the stable wire-contract string the mobile client may surface")
                .isEqualTo("Email already registered");
    }

    @Test
    @DisplayName("handleEmailAlreadyRegistered — emits DEBUG log marker without leaking email PII")
    void should_emitDebugLog_when_emailAlreadyRegisteredExceptionThrown() {
        // Arrange — the exception itself carries no email field, but this test guards
        // against future changes that add a payload field (mirrors the PII regression
        // suite for EmailNotVerifiedException).
        var ex = new EmailAlreadyRegisteredException();
        listAppender.list.clear();

        // Act
        handler.handleEmailAlreadyRegistered(ex);

        // Assert — exactly one DEBUG event was emitted carrying the non-PII class marker
        List<ILoggingEvent> debugEvents = listAppender.list.stream()
                .filter(e -> e.getLevel() == Level.DEBUG)
                .toList();
        assertThat(debugEvents)
                .as("handleEmailAlreadyRegistered must emit exactly one DEBUG log for server-side triage")
                .hasSize(1);
        assertThat(debugEvents.get(0).getFormattedMessage())
                .as("DEBUG log must contain the non-PII exception class marker")
                .contains("EmailAlreadyRegisteredException");

        // No log event at any level may contain something that looks like an email
        // address. The exception is email-less today, but this assertion guards a
        // future maintainer who adds an email payload field from leaking PII (§I).
        boolean emailShapedLogged = listAppender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .anyMatch(m -> m.matches(".*\\S+@\\S+.*"));
        assertThat(emailShapedLogged)
                .as("no log event may contain an email-shaped substring — PII at any level")
                .isFalse();
    }

    @Test
    @DisplayName("handleInviteToken (phase 285) — status reads ex.getStatus(), not a hardcoded value, "
            + "and the body carries the typed InviteTokenException.Code")
    void should_returnExStatusWithCode_when_inviteTokenExceptionThrown() {
        // Arrange — accept's token-not-found case: 404, NOT 400, and this handler must honour that
        // per-throw-site status rather than fixing one status the way handleVerification fixes 400.
        var ex = new InviteTokenException(
                InviteTokenException.Code.INVITE_NOT_FOUND, HttpStatus.NOT_FOUND, "Invite token not found");

        // Act
        ResponseEntity<ApiResponse<com.beautica.auth.dto.InviteErrorResponse>> response =
                handler.handleInviteToken(ex);

        // Assert
        assertThat(response.getStatusCode())
                .as("handleInviteToken must read ex.getStatus(), not hardcode 400/404/409")
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody().success()).isFalse();
        assertThat(response.getBody().data().code())
                .as("code must be the stable INVITE_NOT_FOUND constant the mobile client branches on")
                .isEqualTo(InviteTokenException.Code.INVITE_NOT_FOUND.name());
        // Message is now hardcoded per Code in the handler, not echoed from ex.getMessage()
        // (structural guard against a future dynamic detail reaching the wire) — the exception
        // was constructed above with a distinct message ("Invite token not found") specifically
        // to prove the handler does NOT echo it.
        assertThat(response.getBody().message()).isEqualTo("Invalid or expired invite token");
    }

    @Test
    @DisplayName("handleInviteToken — honours a 409 CONFLICT status (INVITE_SALON_INACTIVE) exactly "
            + "as it honours 400/404, proving the status is not hardcoded per-status either")
    void should_return409_when_inviteTokenExceptionCarriesConflictStatus() {
        var ex = new InviteTokenException(
                InviteTokenException.Code.INVITE_SALON_INACTIVE, "This salon is no longer active");

        ResponseEntity<ApiResponse<com.beautica.auth.dto.InviteErrorResponse>> response =
                handler.handleInviteToken(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().data().code())
                .isEqualTo(InviteTokenException.Code.INVITE_SALON_INACTIVE.name());
    }

    @Test
    @DisplayName("handleInviteToken — emits DEBUG log marker carrying the code, no email/PII")
    void should_emitDebugLog_when_inviteTokenExceptionThrown() {
        var ex = new InviteTokenException(InviteTokenException.Code.INVITE_USED, "This invite has already been used");
        listAppender.list.clear();

        handler.handleInviteToken(ex);

        List<ILoggingEvent> debugEvents = listAppender.list.stream()
                .filter(e -> e.getLevel() == Level.DEBUG)
                .toList();
        assertThat(debugEvents)
                .as("handleInviteToken must emit exactly one DEBUG log for server-side triage")
                .hasSize(1);
        assertThat(debugEvents.get(0).getFormattedMessage())
                .as("DEBUG log must carry the code, not a raw message that might one day include PII")
                .contains("INVITE_USED");
        boolean emailShapedLogged = listAppender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .anyMatch(m -> m.matches(".*\\S+@\\S+.*"));
        assertThat(emailShapedLogged)
                .as("no log event may contain an email-shaped substring — PII at any level")
                .isFalse();
    }

    /**
     * Minimal, fully-hydrated {@link Booking} fixture used to construct a
     * {@link ClientBookingConflictException} — mirrors the fixture style in
     * {@code BookingServiceTest}. No lazy fields are touched by the exception constructor
     * beyond master.user and masterService.serviceDefinition, both set here.
     */
    private Booking buildConflictingBooking(UUID id) {
        User masterUser = new User(
                "master@example.com", "hash", Role.INDEPENDENT_MASTER, "Olena", "Kovalenko", "+380501234567");
        Master master = Master.builder()
                .user(masterUser)
                .masterType(MasterType.INDEPENDENT_MASTER)
                .isActive(true)
                .build();
        ServiceDefinition serviceDef = ServiceDefinition.builder()
                .name("Manicure")
                .priceType(PriceType.FIXED)
                .basePrice(new BigDecimal("500.00"))
                .baseDurationMinutes(90)
                .bufferMinutesAfter(0)
                .isActive(true)
                .build();
        MasterServiceAssignment msa = MasterServiceAssignment.builder()
                .master(master)
                .serviceDefinition(serviceDef)
                .isActive(true)
                .build();
        User client = new User(
                "client@example.com", "hash", Role.CLIENT, "Client", "Test", "+380631234567");
        Booking booking = Booking.builder()
                .client(client)
                .master(master)
                .masterService(msa)
                .status(BookingStatus.CONFIRMED)
                .startsAt(OffsetDateTime.parse("2026-07-15T14:00:00+03:00"))
                .endsAt(OffsetDateTime.parse("2026-07-15T15:30:00+03:00"))
                .priceAtBooking(new BigDecimal("500.00"))
                .durationMinutesAtBooking(90)
                .bufferMinutesAtBooking(0)
                .build();
        ReflectionTestUtils.setField(booking, "id", id);
        return booking;
    }

    @Test
    @DisplayName("Should return 409 with CLIENT_BOOKING_CONFLICT code and conflicting-booking details "
            + "when ClientBookingConflictException is thrown")
    void should_return409WithClientBookingConflictCode_when_clientBookingConflictExceptionThrown() {
        // Arrange — BookingService throws this when the client already holds an overlapping
        // PENDING/CONFIRMED booking with a different master/salon. The handler must emit the
        // structured ClientBookingConflictResponse body (code + conflict details) instead of
        // letting handleBusiness catch it and return the generic master-busy conflict message.
        UUID conflictingBookingId = UUID.randomUUID();
        Booking conflicting = buildConflictingBooking(conflictingBookingId);
        var ex = new ClientBookingConflictException(conflicting);

        // Act
        ResponseEntity<ApiResponse<ClientBookingConflictResponse>> response =
                handler.handleClientBookingConflict(ex);

        // Assert
        assertThat(response.getStatusCode())
                .as("a client double-booking themselves must map to 409")
                .isEqualTo(HttpStatus.CONFLICT);

        assertThat(response.getBody().success())
                .as("success must be false")
                .isFalse();

        // Reference the constant — a rename of ClientBookingConflictException.ERROR_CODE must
        // fail this test, not silently break the mobile client's routing between this and the
        // generic "Slot not available" (master-busy) 409.
        assertThat(response.getBody().data().code())
                .as("code must be the stable CLIENT_BOOKING_CONFLICT constant")
                .isEqualTo(ClientBookingConflictException.ERROR_CODE);

        assertThat(response.getBody().data().conflictingBookingId()).isEqualTo(conflictingBookingId);
        assertThat(response.getBody().data().serviceName()).isEqualTo("Manicure");
        assertThat(response.getBody().data().masterName()).isEqualTo("Olena Kovalenko");
        assertThat(response.getBody().data().startsAt()).isNotNull();
        assertThat(response.getBody().data().endsAt()).isNotNull();

        assertThat(response.getBody().message())
                .as("message must be the stable wire-contract string")
                .isEqualTo("Client already has an overlapping booking");
    }

    @Test
    @DisplayName("handleClientBookingConflict — provider-initiated exception yields window-only body "
            + "(no booking id / service / master), same 409 + code + message")
    void should_return409WithWindowOnly_when_providerInitiatedClientBookingConflictThrown() {
        Booking conflicting = buildConflictingBooking(UUID.randomUUID());
        var ex = ClientBookingConflictException.windowOnly(conflicting.getStartsAt(), conflicting.getEndsAt());

        ResponseEntity<ApiResponse<ClientBookingConflictResponse>> response =
                handler.handleClientBookingConflict(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().message()).isEqualTo("Client already has an overlapping booking");
        ClientBookingConflictResponse data = response.getBody().data();
        assertThat(data.code()).isEqualTo(ClientBookingConflictException.ERROR_CODE);
        assertThat(data.conflictingBookingId()).as("provider must not learn the booking id").isNull();
        assertThat(data.serviceName()).as("provider must not learn the service").isNull();
        assertThat(data.masterName()).as("provider must not learn the master").isNull();
        assertThat(data.startsAt().toInstant()).isEqualTo(conflicting.getStartsAt().toInstant());
        assertThat(data.endsAt().toInstant()).isEqualTo(conflicting.getEndsAt().toInstant());
    }

    @Test
    @DisplayName("handleClientBookingConflict — emits DEBUG log marker only")
    void should_emitDebugLog_when_clientBookingConflictExceptionThrown() {
        Booking conflicting = buildConflictingBooking(UUID.randomUUID());
        var ex = new ClientBookingConflictException(conflicting);
        listAppender.list.clear();

        handler.handleClientBookingConflict(ex);

        List<ILoggingEvent> debugEvents = listAppender.list.stream()
                .filter(e -> e.getLevel() == Level.DEBUG)
                .toList();
        assertThat(debugEvents)
                .as("handleClientBookingConflict must emit exactly one DEBUG log for server-side triage")
                .hasSize(1);
        assertThat(debugEvents.get(0).getFormattedMessage())
                .as("DEBUG log must contain the non-PII exception class marker")
                .contains("ClientBookingConflictException");
    }

    // ── handleServicePriceShapeMismatch (Phase 302 re-audit MEDIUM-1) ───────────
    // The typed 400 must NOT fall through to handleBusiness, which genericises every BAD_REQUEST
    // to a payload-less "Invalid request" — that body would give the mobile setup screen nothing
    // to branch on and nothing to tell the owner. Spring dispatches by exception-hierarchy depth,
    // so this handler wins over handleBusiness for the subclass; §N requires the mapping itself
    // be pinned here rather than only through the endpoint.

    @Test
    @DisplayName("Should return 400 with SERVICE_PRICE_SHAPE_MISMATCH code and the salon's "
            + "governing shape when ServicePriceShapeMismatchException is thrown")
    void should_return400WithServicePriceShapeMismatchCode_when_servicePriceShapeMismatchThrown() {
        // Arrange
        UUID defId = UUID.randomUUID();
        var ex = new ServicePriceShapeMismatchException(
                "Манікюр", defId, PriceType.RANGE, new BigDecimal("400.00"), new BigDecimal("900.00"));

        // Act
        ResponseEntity<ApiResponse<ServicePriceShapeMismatchResponse>> response =
                handler.handleServicePriceShapeMismatch(ex);

        // Assert
        assertThat(response.getStatusCode())
                .as("an unrepresentable price shape is a payload problem — 400, not the 409 this "
                        + "endpoint reserves for DUPLICATE_SERVICE")
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().success()).isFalse();

        // Reference the constant — a rename must fail this test, not silently break the mobile
        // client's branch on data.code.
        assertThat(response.getBody().data().code())
                .isEqualTo(ServicePriceShapeMismatchException.ERROR_CODE);
        assertThat(response.getBody().data().salonPriceType()).isEqualTo(PriceType.RANGE);
        assertThat(response.getBody().data().salonPriceMin()).isEqualByComparingTo("400.00");
        assertThat(response.getBody().data().salonPriceMax()).isEqualByComparingTo("900.00");
        assertThat(response.getBody().data().existingServiceDefId()).isEqualTo(defId);
        assertThat(response.getBody().data().serviceName()).isEqualTo("Манікюр");

        assertThat(response.getBody().message())
                .as("the top-level message is hardcoded by the handler, never ex.getMessage() — "
                        + "the same discipline handleBusiness applies to every other BAD_REQUEST")
                .isEqualTo("Service price does not match the salon's existing service");
    }

    // ── handleSalonDeletionBlocked (Phase 290) ──────────────────────────────────
    // QA audit (2026-09-03) gap fix — GlobalExceptionHandlerTest had zero coverage of this
    // handler despite testing every other typed exception's DTO mapping (see the
    // ClientBookingConflict pair immediately above, whose shape this mirrors). Without this test,
    // a bug in SalonDeletionBlockedResponse.from(ex) — or a stray HttpStatus.BAD_REQUEST typo —
    // could ship with the WHOLE suite green: SalonStaffDeactivationCascadeIT only asserts the
    // exception TYPE thrown by the service (isInstanceOf(SalonDeletionBlockedException.class)),
    // never what the handler turns it into on the wire.

    @Test
    @DisplayName("Should return 409 with SALON_DELETION_BLOCKED code and affectedStaffCount "
            + "when SalonDeletionBlockedException is thrown")
    void should_return409WithSalonDeletionBlockedCode_when_salonDeletionBlockedExceptionThrown() {
        // Arrange
        var ex = new SalonDeletionBlockedException(2);

        // Act
        ResponseEntity<ApiResponse<SalonDeletionBlockedResponse>> response =
                handler.handleSalonDeletionBlocked(ex);

        // Assert
        assertThat(response.getStatusCode())
                .as("a blocked salon deletion must map to 409")
                .isEqualTo(HttpStatus.CONFLICT);

        assertThat(response.getBody().success())
                .as("success must be false")
                .isFalse();

        // Reference the constant — a rename of SalonDeletionBlockedException.ERROR_CODE must fail
        // this test, not silently break the mobile client's branch on this 409's data.code.
        assertThat(response.getBody().data().code())
                .as("code must be the stable SALON_DELETION_BLOCKED constant")
                .isEqualTo(SalonDeletionBlockedException.ERROR_CODE);

        assertThat(response.getBody().data().affectedStaffCount())
                .as("the DISTINCT-staff count computed by the service must reach the wire unchanged")
                .isEqualTo(2);

        assertThat(response.getBody().message())
                .as("the top-level message must never echo internal audit detail — code carries "
                        + "the machine-readable signal")
                .isEqualTo("Salon cannot be deleted — contact support");
    }

    @Test
    @DisplayName("handleSalonDeletionBlocked — emits WARN log, not DEBUG, with affectedStaffCount")
    void should_emitWarnLog_when_salonDeletionBlockedExceptionThrown() {
        var ex = new SalonDeletionBlockedException(3);
        listAppender.list.clear();

        handler.handleSalonDeletionBlocked(ex);

        // This 409 is deliberately logged at WARN, not DEBUG like the other typed 409s (the
        // handler's own javadoc: "NOT expected user input ... an operational signal worth
        // surfacing"). A regression to log.debug(...) would silently drop this from default
        // production log levels — worth its own assertion, not just "some log line exists".
        List<ILoggingEvent> warnEvents = listAppender.list.stream()
                .filter(e -> e.getLevel() == Level.WARN)
                .toList();
        assertThat(warnEvents)
                .as("handleSalonDeletionBlocked must emit exactly one WARN log")
                .hasSize(1);
        assertThat(warnEvents.get(0).getFormattedMessage())
                .as("WARN log must carry the affected-staff count for operator triage")
                .contains("affectedStaffCount=3");
    }

    // ── portfolio upload (Phase 362 audit cycle 1, F6) ─────────────────────────

    @Test
    @DisplayName("handlePortfolioLimitReached — 409 with data.code PORTFOLIO_LIMIT_REACHED, success=false")
    void should_return409WithPortfolioLimitCode_when_portfolioLimitReached() {
        var ex = new PortfolioLimitReachedException();

        ResponseEntity<ApiResponse<com.beautica.media.dto.PortfolioLimitReachedResponse>> response =
                handler.handlePortfolioLimitReached(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().success()).isFalse();
        assertThat(response.getBody().data().code())
                .isEqualTo(PortfolioLimitReachedException.ERROR_CODE)
                .isEqualTo("PORTFOLIO_LIMIT_REACHED");
        assertThat(response.getBody().message())
                .as("the cap's own copy, not handleBusiness's genericised CONFLICT message")
                .isEqualTo("Portfolio photo limit reached");
    }

    // ── catalog-admin request edit (B502) ──────────────────────────────────────

    @ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(CatalogRequestConflictException.Code.class)
    @DisplayName("handleCatalogRequestConflict — 409 with the code under data.code and a fixed message")
    void should_return409WithCatalogRequestCode_when_catalogRequestEditRefused(
            CatalogRequestConflictException.Code code) {
        var ex = new CatalogRequestConflictException(code);

        ResponseEntity<ApiResponse<CatalogRequestConflictResponse>> response = handler.handleCatalogRequestConflict(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().success()).isFalse();
        assertThat(response.getBody().data().code()).isEqualTo(code.name());
        assertThat(response.getBody().errors()).as("the code lives in data, errors stays absent").isNull();
        assertThat(response.getBody().message())
                .as("fixed copy, never ex.getMessage()")
                .isNotEqualTo(ex.getMessage())
                .isNotBlank();
    }

    @Test
    @DisplayName("handleCatalogRequestConflict — a fixed wireMessage override replaces the per-code text; data.code kept")
    void should_useWireMessage_when_catalogConflictCarriesOverride() {
        var ex = CatalogRequestConflictException.withFixedMessages(
                CatalogRequestConflictException.Code.DUPLICATE_PENDING,
                GlobalExceptionHandler.GENERIC_CONFLICT_MESSAGE, "internal text");

        ResponseEntity<ApiResponse<CatalogRequestConflictResponse>> response = handler.handleCatalogRequestConflict(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().data().code()).isEqualTo("DUPLICATE_PENDING");
        assertThat(response.getBody().message()).isEqualTo("Request could not be completed due to a conflict");
    }

    // ── guest reschedule cap (Phase 431, D4b) ──────────────────────────────────

    @Test
    @DisplayName("handleRescheduleLimitReached — 409 with the exact coded body the mobile app branches on")
    void should_return409WithExactRescheduleLimitBody_when_rescheduleLimitReached() throws Exception {
        var ex = new RescheduleLimitReachedException();

        ResponseEntity<ApiResponse<com.beautica.booking.dto.RescheduleLimitReachedResponse>> response =
                handler.handleRescheduleLimitReached(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(tools.jackson.databind.json.JsonMapper.builderWithJackson2Defaults().build().writeValueAsString(response.getBody()))
                .as("wire body; data.code is the mobile contract, message is the cap's own copy")
                .isEqualTo("{\"success\":false,\"data\":{\"code\":\"RESCHEDULE_LIMIT_REACHED\"},"
                        + "\"message\":\"Reschedule limit reached for this booking\"}");
    }

    // ── extra hours mode mismatch (B561, SCH-43) ────────────────────────────────

    @Test
    @DisplayName("handleExtraModeMismatch — 400 with the exact coded body the mobile editor branches on")
    void should_return400WithExactExtraModeMismatchBody_when_extraModeMismatch() throws Exception {
        var ex = new ExtraModeMismatchException();

        ResponseEntity<ApiResponse<com.beautica.master.dto.ExtraModeMismatchResponse>> response =
                handler.handleExtraModeMismatch(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(tools.jackson.databind.json.JsonMapper.builderWithJackson2Defaults().build().writeValueAsString(response.getBody()))
                .as("wire body; data.code is the mobile contract, the message is the generic 400 copy")
                .isEqualTo("{\"success\":false,\"data\":{\"code\":\"EXTRA_MODE_MISMATCH\"},"
                        + "\"message\":\"Invalid request\"}");
    }

    // ── weekly-schedule error codes (B582, SCH-54) ──────────────────────────────

    @Test
    @DisplayName("ScheduleErrorCode — the wire vocabulary is exactly the five SCH-54 codes")
    void should_exposeExactlyTheFiveSpecCodes_when_scheduleErrorCodeEnumRead() {
        assertThat(java.util.Arrays.stream(ScheduleErrorCode.values()).map(Enum::name))
                .containsExactlyInAnyOrder("SCHEDULE_WINDOW_OVERLAP", "SCHEDULE_RANGE_START_PAST",
                        "SCHEDULE_RANGE_END_TOO_FAR", "SCHEDULE_RANGE_INVERTED", "SCHEDULE_DAY_INVALID");
    }

    @ParameterizedTest
    @EnumSource(ScheduleErrorCode.class)
    @DisplayName("handleScheduleValidation — 400 with the exact coded body, one per code")
    void should_return400WithExactCodedBody_when_scheduleValidationException(ScheduleErrorCode code)
            throws Exception {
        var ex = new ScheduleValidationException(code);

        ResponseEntity<ApiResponse<com.beautica.master.dto.ScheduleErrorResponse>> response =
                handler.handleScheduleValidation(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(tools.jackson.databind.json.JsonMapper.builderWithJackson2Defaults().build().writeValueAsString(response.getBody()))
                .isEqualTo("{\"success\":false,\"data\":{\"code\":\"" + code.name() + "\"},"
                        + "\"message\":\"Invalid request\"}");
    }

    @Test
    @DisplayName("handleFieldValidation — 400 carrying the per-field errors map, generic message")
    void should_return400WithErrorsMap_when_fieldValidationException() {
        var ex = new FieldValidationException(java.util.Map.of("endsAt", "Must be in the future"));

        ResponseEntity<ApiResponse<Void>> response = handler.handleFieldValidation(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().errors()).containsEntry("endsAt", "Must be in the future");
        assertThat(response.getBody().message()).isEqualTo("Validation failed — check request parameters");
    }

    @Test
    @DisplayName("handleTimeBlockBookingConflict — 409 with the code and the conflicting bookings")
    void should_return409WithConflicts_when_timeBlockBookingConflict() {
        var conflict = new TimeBlockBookingConflictException.Conflict(java.util.UUID.randomUUID(),
                java.time.OffsetDateTime.parse("2026-12-08T10:00:00Z"),
                java.time.OffsetDateTime.parse("2026-12-08T11:00:00Z"), "Манікюр", "Оксана");

        ResponseEntity<ApiResponse<TimeBlockConflictResponse>> response =
                handler.handleTimeBlockBookingConflict(new TimeBlockBookingConflictException(java.util.List.of(conflict)));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().data().code()).isEqualTo("TIME_BLOCK_BOOKING_CONFLICT");
        assertThat(response.getBody().data().conflicts()).containsExactly(conflict);
    }

    @Test
    @DisplayName("handleTimeBlockLimitReached — 409 with the fixed TIME_BLOCK_LIMIT_REACHED code and constant message")
    void should_return409WithLimitCode_when_timeBlockLimitReached() {
        ResponseEntity<ApiResponse<TimeBlockLimitReachedResponse>> response =
                handler.handleTimeBlockLimitReached(new TimeBlockLimitReachedException());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().success()).isFalse();
        assertThat(response.getBody().data().code()).isEqualTo("TIME_BLOCK_LIMIT_REACHED");
        assertThat(response.getBody().message()).isEqualTo(TimeBlockLimitReachedException.MESSAGE);
    }

    @Test
    @DisplayName("handleTimeBlockBookingConflict — success=false, fixed message, every conflict field carried through")
    void should_carryEveryConflictField_when_timeBlockBookingConflict() {
        var bookingId = java.util.UUID.randomUUID();
        var starts = java.time.OffsetDateTime.parse("2026-12-08T10:00:00Z");
        var ends = java.time.OffsetDateTime.parse("2026-12-08T11:00:00Z");
        var conflict = new TimeBlockBookingConflictException.Conflict(bookingId, starts, ends, "Манікюр", "Оксана");

        ResponseEntity<ApiResponse<TimeBlockConflictResponse>> response =
                handler.handleTimeBlockBookingConflict(new TimeBlockBookingConflictException(java.util.List.of(conflict)));

        assertThat(response.getBody().success()).isFalse();
        assertThat(response.getBody().message()).isEqualTo("Time block overlaps an existing booking");
        assertThat(response.getBody().data().conflicts())
                .extracting(TimeBlockBookingConflictException.Conflict::bookingId,
                        TimeBlockBookingConflictException.Conflict::startsAt,
                        TimeBlockBookingConflictException.Conflict::endsAt,
                        TimeBlockBookingConflictException.Conflict::serviceName,
                        TimeBlockBookingConflictException.Conflict::clientDisplayName)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(bookingId, starts, ends, "Манікюр", "Оксана"));
    }

    @Test
    @DisplayName("handlePortfolioBusy — 503 + Retry-After, allow-listed message, no data")
    void should_return503WithRetryAfter_when_portfolioBusy() {
        var ex = new PortfolioBusyException();

        ResponseEntity<ApiResponse<Void>> response = handler.handlePortfolioBusy(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getHeaders().getFirst("Retry-After"))
                .isEqualTo(String.valueOf(PortfolioBusyException.RETRY_AFTER_SECONDS));
        assertThat(response.getBody().success()).isFalse();
        assertThat(response.getBody().data()).isNull();
        assertThat(response.getBody().message()).isEqualTo(ServiceUnavailableMessages.PORTFOLIO_BUSY);
    }

    @Test
    @DisplayName("handleQueryTimeout — statement_timeout (57014) is a 503 with the generic 503 body, no SQL echoed")
    void should_return503WithGenericBody_when_queryTimeoutException() throws Exception {
        var ex = new org.springframework.dao.QueryTimeoutException(
                "JDBC exception executing SQL [SELECT s.* FROM salons s FOR UPDATE] [ERROR: canceling statement "
                        + "due to statement timeout]",
                new java.sql.SQLException("canceling statement due to statement timeout", "57014"));

        ResponseEntity<ApiResponse<Void>> response = handler.handleQueryTimeout(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(tools.jackson.databind.json.JsonMapper.builderWithJackson2Defaults().build().writeValueAsString(response.getBody()))
                .as("same wire shape as every other 503 (ApiResponse.error), generic text, nothing from the cause")
                .isEqualTo("{\"success\":false,\"data\":null,\"message\":\"Service temporarily unavailable\"}");
        assertThat(listAppender.list)
                .extracting(ILoggingEvent::getFormattedMessage)
                .noneMatch(m -> m.contains("SELECT") || m.contains("57014") || m.contains("salons"));
    }

    private static final String TIMEOUT_LINE =
            "External call failed service=postgres op=query http=- reason=statement_timeout to=- detail=";

    @Test
    @DisplayName("repeated query timeouts are ERROR lines that open one capped Sentry issue, without SQL")
    void should_openOneCappedSentryIssue_when_queryTimeoutsRepeat() {
        String sql = "SELECT s.* FROM salons s";
        var cause = new java.sql.SQLException("canceling statement due to statement timeout", "57014");
        var spring = new org.springframework.dao.QueryTimeoutException("could not execute [" + sql + "]", cause);
        var hibernate = new org.hibernate.QueryTimeoutException("could not execute [" + sql + "]", cause, sql);
        listAppender.list.clear();

        try (var sentry = com.beautica.common.observability.SentryEventCapture.attach(
                (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class))) {
            for (int i = 0; i < 5; i++) {
                handler.handleQueryTimeout(spring);
                handler.handleQueryTimeout(hibernate);
            }

            assertThat(listAppender.list).hasSize(10).allMatch(event -> event.getLevel() == Level.ERROR);
            assertThat(sentry.forwarded()).hasSize(5).allSatisfy(event -> {
                assertThat(event.getFingerprints()).containsExactly("external-call", "postgres", "statement_timeout");
                assertThat(event.getThrowable()).isNull();
                assertThat(event.getExceptions()).isNullOrEmpty();
                assertThat(event.getMessage().getFormatted()).doesNotContain("SELECT", "salons", "57014");
                assertThat(event.getMessage().getParams()).noneMatch(p -> p.contains("SELECT"));
            });
        }
    }

    static List<RuntimeException> untranslatedQueryTimeouts() {
        String sql = "SELECT s.* FROM salons s";
        var cause = new java.sql.SQLException("canceling statement due to statement timeout", "57014");
        String message = "could not execute [" + cause.getMessage() + " 57014] [" + sql + "]";
        return List.of(new org.hibernate.QueryTimeoutException(message, cause, sql));
    }

    @ParameterizedTest
    @MethodSource("untranslatedQueryTimeouts")
    @DisplayName("an untranslated query timeout is the same 503, with one ERROR naming class and line, never the SQL")
    void should_return503WithGenericBody_when_untranslatedQueryTimeout(RuntimeException ex) throws Exception {
        listAppender.list.clear();

        ResponseEntity<ApiResponse<Void>> response = handler.handleQueryTimeout(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(tools.jackson.databind.json.JsonMapper.builderWithJackson2Defaults().build().writeValueAsString(response.getBody()))
                .isEqualTo("{\"success\":false,\"data\":null,\"message\":\"" + ServiceUnavailableMessages.GENERIC + "\"}");
        assertThat(listAppender.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.ERROR);
            assertThat(event.getFormattedMessage())
                    .matches(java.util.regex.Pattern.quote(TIMEOUT_LINE)
                            + "QueryTimeoutException at GlobalExceptionHandlerTest\\.untranslatedQueryTimeouts\\(\\d+\\)")
                    .doesNotContain("SELECT", "57014", "salons");
            assertThat(event.getThrowableProxy()).isNull();
        });
    }

    @Test
    @DisplayName("a bare PersistenceException caused by a query timeout is 503; any other cause stays 500")
    void should_return503Only_when_persistenceExceptionIsCausedByQueryTimeout() {
        var sqlCause = new java.sql.SQLException("canceling statement due to statement timeout", "57014");
        var timeout = new jakarta.persistence.PersistenceException("wrapped",
                new org.hibernate.QueryTimeoutException("timeout", sqlCause, "SELECT 1"));
        var other = new jakarta.persistence.PersistenceException("wrapped", sqlCause);

        listAppender.list.clear();
        assertThat(handler.handlePersistence(timeout).getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(listAppender.list).singleElement().extracting(ILoggingEvent::getFormattedMessage).asString()
                .startsWith(TIMEOUT_LINE + "QueryTimeoutException at ");
        assertThat(handler.handlePersistence(other).getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
    }

    static List<RuntimeException> dispatchedQueryTimeouts() {
        var sqlCause = new java.sql.SQLException("canceling statement due to statement timeout", "57014");
        var hibernate = new org.hibernate.QueryTimeoutException("timeout", sqlCause, "SELECT 1");
        return List.of(
                new org.springframework.dao.QueryTimeoutException("timeout"),
                hibernate,
                new jakarta.persistence.QueryTimeoutException("timeout", hibernate),
                new jakarta.persistence.PersistenceException("wrapped", hibernate));
    }

    @ParameterizedTest
    @MethodSource("dispatchedQueryTimeouts")
    @DisplayName("the @ExceptionHandler annotations send every query timeout form to the 503 answer")
    void should_dispatchTo503_when_anyQueryTimeoutForm(RuntimeException ex) throws Exception {
        ResponseEntity<?> response = dispatch(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(((ApiResponse<?>) response.getBody()).message()).isEqualTo(ServiceUnavailableMessages.GENERIC);
    }

    @Test
    @DisplayName("a PersistenceException that is no timeout is dispatched to a 500 with an ERROR log and its trace")
    void should_dispatchTo500WithErrorLog_when_persistenceExceptionIsNotATimeout() throws Exception {
        var ex = new jakarta.persistence.PersistenceException("wrapped",
                new java.sql.SQLException("syntax error", "42601"));
        listAppender.list.clear();

        ResponseEntity<?> response = dispatch(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(listAppender.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.ERROR);
            assertThat(event.getThrowableProxy()).isNotNull();
        });
    }

    /** Picks the handler method as Spring MVC does, from the annotations, then calls it. */
    private ResponseEntity<?> dispatch(RuntimeException ex) throws Exception {
        var method = new org.springframework.web.method.annotation.ExceptionHandlerMethodResolver(
                GlobalExceptionHandler.class).resolveMethodByThrowable(ex);
        assertThat(method).isNotNull();
        return (ResponseEntity<?>) method.invoke(handler, ex);
    }

    @Test
    @DisplayName("the timeout line skips generated frames and its place survives redaction")
    void should_logFirstSourceFrame_when_generatedProxyFrameComesFirst() {
        var ex = new jakarta.persistence.QueryTimeoutException("timeout");
        ex.setStackTrace(new StackTraceElement[] {
                new StackTraceElement("com.beautica.booking.entity.Booking$HibernateProxy", "getStatus", null, -1),
                new StackTraceElement("com.beautica.search.service.SearchService", "searchSalonsWithServiceFilter",
                        "SearchService.java", 658)});
        listAppender.list.clear();

        handler.handleQueryTimeout(ex);

        assertThat(listAppender.list).extracting(ILoggingEvent::getFormattedMessage).containsExactly(
                TIMEOUT_LINE + "QueryTimeoutException at SearchService.searchSalonsWithServiceFilter(658)");
    }

    @Test
    @DisplayName("the timeout line says «unknown» without an application frame")
    void should_logUnknownLocation_when_noApplicationFrame() {
        var ex = new jakarta.persistence.QueryTimeoutException("timeout");
        ex.setStackTrace(new StackTraceElement[0]);
        listAppender.list.clear();

        handler.handleQueryTimeout(ex);

        assertThat(listAppender.list).extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly(TIMEOUT_LINE + "QueryTimeoutException at unknown");
    }

    @Test
    @DisplayName("F6a scope: the GLOBAL 55P03 mapping is unchanged — a lock failure outside the portfolio path is "
            + "still 409")
    void should_keepGlobalLockTimeoutAt409_when_notPortfolioPath() {
        var ex = new org.springframework.dao.CannotAcquireLockException("55P03");

        ResponseEntity<ApiResponse<Void>> response = handler.handlePessimisticLockingFailure(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    // ── handleBookingElapsed (track 24.x read-only-after-elapse) ───────────────

    @Test
    @DisplayName("handleBookingElapsed — 409 with BOOKING_ALREADY_ELAPSED code, success=false, and the stable wire message")
    void should_return409WithBookingAlreadyElapsedCode_when_bookingElapsedExceptionThrown() {
        // BookingService throws this when a CLIENT cancels/reschedules a booking whose window has
        // already fully elapsed. The dedicated handler must emit the structured BookingElapsedResponse
        // (data.code) rather than letting handleBusiness genericise it into the shared "conflict"
        // message the mobile app also uses for master-busy / slot-not-available 409s.
        var ex = new com.beautica.common.exception.BookingElapsedException();

        ResponseEntity<ApiResponse<com.beautica.booking.dto.BookingElapsedResponse>> response =
                handler.handleBookingElapsed(ex);

        assertThat(response.getStatusCode())
                .as("a client mutation on an elapsed booking must map to 409")
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().success())
                .as("success must be false")
                .isFalse();
        // Reference the constant — a rename must fail this test, not silently break mobile routing
        // between this and the generic 409s.
        assertThat(response.getBody().data().code())
                .as("data.code must be the stable BOOKING_ALREADY_ELAPSED constant")
                .isEqualTo(com.beautica.common.exception.BookingElapsedException.ERROR_CODE);
        assertThat(response.getBody().data().code()).isEqualTo("BOOKING_ALREADY_ELAPSED");
        assertThat(response.getBody().message())
                .as("message must be the stable wire-contract string")
                .isEqualTo("This booking's time has already passed");
    }

    @Test
    @DisplayName("handleBookingElapsed — emits DEBUG log marker only (non-PII exception class)")
    void should_emitDebugLog_when_bookingElapsedExceptionThrown() {
        var ex = new com.beautica.common.exception.BookingElapsedException();
        listAppender.list.clear();

        handler.handleBookingElapsed(ex);

        List<ILoggingEvent> debugEvents = listAppender.list.stream()
                .filter(e -> e.getLevel() == Level.DEBUG)
                .toList();
        assertThat(debugEvents)
                .as("handleBookingElapsed must emit exactly one DEBUG log for server-side triage")
                .hasSize(1);
        assertThat(debugEvents.get(0).getFormattedMessage())
                .as("DEBUG log must contain the non-PII exception class marker")
                .contains("BookingElapsedException");
    }

    @Test
    @DisplayName("should return 400 with generic message when ConstraintViolationException is thrown")
    void should_return400_withGenericMessage_when_constraintViolationExceptionThrown() {
        // Arrange — construct a ConstraintViolationException with a real ConstraintViolation
        // whose property path is "size" and whose message discloses bound limits ("size must be
        // between 1 and 200").  Neither the path name nor the bound values may reach the client
        // (Anti-Bug §A/§N).
        ConstraintViolation<?> violation = mock(ConstraintViolation.class);
        Path path = mock(Path.class);
        when(path.toString()).thenReturn("size");
        when(violation.getPropertyPath()).thenReturn(path);
        when(violation.getMessage()).thenReturn("size must be between 1 and 200");

        ConstraintViolationException ex =
                new ConstraintViolationException(java.util.Set.of(violation));

        listAppender.list.clear();

        // Act
        ResponseEntity<ApiResponse<Void>> response = handler.handleConstraintViolation(ex);

        // Assert — HTTP contract
        assertThat(response.getStatusCode())
                .as("status must be 400")
                .isEqualTo(HttpStatus.BAD_REQUEST);

        assertThat(response.getBody().success())
                .as("success must be false")
                .isFalse();

        assertThat(response.getBody().message())
                .as("message must be the generic sentinel — no constraint detail leaked to client")
                .isEqualTo("Validation failed — check request parameters");

        // Assert — no detail leak in the response body
        assertThat(response.getBody().message())
                .as("message must NOT contain the field name 'size'")
                .doesNotContain("size");

        assertThat(response.getBody().message())
                .as("message must NOT contain the bound value '200'")
                .doesNotContain("200");

        // Assert — DEBUG log contains the detail so ops can triage without client exposure
        List<ILoggingEvent> debugEvents = listAppender.list.stream()
                .filter(e -> e.getLevel() == Level.DEBUG)
                .toList();
        assertThat(debugEvents)
                .as("handleConstraintViolation must emit at least one DEBUG log for server-side triage")
                .isNotEmpty();
        assertThat(debugEvents.get(0).getFormattedMessage())
                .as("DEBUG log must contain the constraint violation detail for ops visibility")
                .contains("size must be between 1 and 200");
    }

    @Test
    @DisplayName("should return 400 with generic message when MissingServletRequestParameterException is thrown")
    void should_return400_withGenericMessage_when_missingServletRequestParameterExceptionThrown() {
        // Arrange — simulates a caller omitting the required ?page= query parameter.
        // The parameter name ("page") and type ("Integer") must NOT appear in the response
        // body — they disclose internal controller parameter names on permitAll endpoints
        // (Anti-Bug §I/§N).
        MissingServletRequestParameterException ex =
                new MissingServletRequestParameterException("page", "Integer");

        // Act
        ResponseEntity<ApiResponse<Void>> response = handler.handleMissingParam(ex);

        // Assert — HTTP contract
        assertThat(response.getStatusCode())
                .as("status must be 400")
                .isEqualTo(HttpStatus.BAD_REQUEST);

        assertThat(response.getBody().success())
                .as("success must be false")
                .isFalse();

        assertThat(response.getBody().message())
                .as("message must be the generic sentinel")
                .isEqualTo("A required query parameter is missing");

        // Assert — no detail leak in the response body
        assertThat(response.getBody().message())
                .as("message must NOT contain the parameter name 'page'")
                .doesNotContain("page");

        assertThat(response.getBody().message())
                .as("message must NOT contain the parameter type 'Integer'")
                .doesNotContain("Integer");
    }

    @Test
    @DisplayName("handleNoResourceFound — returns 404 with generic message when static resource is not found")
    void should_return404_when_noResourceFoundException() {
        // Arrange — Spring MVC 6.x throws this when a static resource path does not exist
        // (e.g. /swagger-ui/index.html when Swagger is disabled in production).
        // The exception should NOT be logged at ERROR; DEBUG is sufficient.
        var ex = new org.springframework.web.servlet.resource.NoResourceFoundException(
                org.springframework.http.HttpMethod.GET,
                "/swagger-ui/index.html",
                "/swagger-ui/index.html");

        listAppender.list.clear();

        // Act
        ResponseEntity<ApiResponse<Void>> response = handler.handleNoResourceFound(ex);

        // Assert — HTTP contract
        assertThat(response.getStatusCode())
                .as("status must be 404 for a missing static resource")
                .isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(response.getBody().success())
                .as("success must be false")
                .isFalse();

        assertThat(response.getBody().message())
                .as("message must be the generic safe string")
                .isEqualTo("Resource not found");

        // Assert — logging contract: DEBUG level (not ERROR)
        List<ILoggingEvent> allEvents = listAppender.list;
        List<ILoggingEvent> errorEvents = allEvents.stream()
                .filter(e -> e.getLevel() == Level.ERROR)
                .toList();
        assertThat(errorEvents)
                .as("handleNoResourceFound must NOT emit any ERROR logs")
                .isEmpty();

        List<ILoggingEvent> debugEvents = allEvents.stream()
                .filter(e -> e.getLevel() == Level.DEBUG)
                .toList();
        assertThat(debugEvents)
                .as("handleNoResourceFound must emit exactly one DEBUG log")
                .hasSize(1);

        assertThat(debugEvents.get(0).getFormattedMessage())
                .as("DEBUG log must reference the resource path")
                .contains("/swagger-ui/index.html");
    }

    // ── handlePessimisticLockingFailure (Phase 19.4 — 55P03 lock_timeout → 409; widened cycle-2
    //    audit finding 2 — 40P01 deadlock_detected → the SAME 409, not a 500) ──────────
    //
    // CannotAcquireLockException is Spring's SQLState translation of Postgres 55P03
    // (lock_not_available), raised when a lock wait exceeds the 3s lock_timeout fused into
    // BookingRepository.acquireClientAdvisoryLockWithTimeout / acquireAdvisoryLockWithTimeout /
    // AppointmentRepository.lockHeaderIfConfirmed / lockHeaderRegardlessOfStatus.
    // DeadlockLoserDataAccessException is Spring's translation of Postgres 40P01
    // (deadlock_detected) — a SIBLING of CannotAcquireLockException under the shared
    // PessimisticLockingFailureException superclass, NOT a subtype of it, so a handler scoped to
    // ONLY CannotAcquireLockException never matched a real deadlock — it fell through to the
    // generic handleGeneric(Exception) fallback and surfaced as a bare 500. These tests pin the
    // 409 mapping for BOTH exception shapes via the shared superclass handler.

    @Test
    @DisplayName("handlePessimisticLockingFailure — returns 409 with the standard conflict message when a "
            + "lock wait exceeds lock_timeout")
    void should_return409_when_cannotAcquireLockExceptionThrown() {
        // Arrange — mirrors the real translation path: Hibernate/Spring wraps the Postgres
        // 55P03 SQLState into CannotAcquireLockException with a driver-shaped cause message
        // that must never reach the client.
        var ex = new CannotAcquireLockException(
                "could not execute statement",
                new RuntimeException("ERROR: canceling statement due to lock timeout"));

        // Act
        ResponseEntity<ApiResponse<Void>> response = handler.handlePessimisticLockingFailure(ex);

        // Assert — same "try again" semantics as the existing master/client-busy 409s
        assertThat(response.getStatusCode())
                .as("a lock_timeout wait must map to 409, not the 500 the generic handler would produce")
                .isEqualTo(HttpStatus.CONFLICT);

        assertThat(response.getBody().success())
                .as("success must be false")
                .isFalse();

        assertThat(response.getBody().message())
                .as("message must be the shared static conflict string — same wording as handleBusiness's "
                        + "CONFLICT branch, so the mobile client treats both identically")
                .isEqualTo("Request could not be completed due to a conflict");
    }

    @Test
    @DisplayName("handlePessimisticLockingFailure — returns the SAME 409 for DeadlockLoserDataAccessException "
            + "— cycle-2 audit finding 2, defensive coverage: this exception is a SIBLING of "
            + "CannotAcquireLockException, not a subtype, so a handler scoped to only that subtype would miss "
            + "it. A real reproduced 40P01 deadlock in THIS codebase actually surfaces as "
            + "CannotAcquireLockException (Hibernate's LockAcquisitionException classification covers the "
            + "whole lock/deadlock SQLSTATE class, and HibernateJpaDialect maps it there uniformly — verified "
            + "empirically) — DeadlockLoserDataAccessException is a latent-gap guard against a plain-JDBC "
            + "translation path this JPA-only codebase does not currently exercise, not today's live path")
    void should_return409_when_deadlockLoserExceptionThrown() {
        // Arrange — a DeadlockLoserDataAccessException shaped as Spring's plain-JDBC translator would
        // produce for Postgres 40P01 (not this codebase's live JPA path today — see DisplayName).
        var ex = new DeadlockLoserDataAccessException(
                "could not execute statement",
                new RuntimeException("ERROR: deadlock detected"));

        // Act
        ResponseEntity<ApiResponse<Void>> response = handler.handlePessimisticLockingFailure(ex);

        // Assert — identical "try again" semantics to the lock-timeout case, not a 500
        assertThat(response.getStatusCode())
                .as("a genuine deadlock must map to 409, not the 500 the generic handler would produce")
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().success()).isFalse();
        assertThat(response.getBody().message())
                .isEqualTo("Request could not be completed due to a conflict");
    }

    @Test
    @DisplayName("handlePessimisticLockingFailure — never echoes the SQL state, driver cause, or lock detail "
            + "in the response body")
    void should_notLeakLockDetail_when_cannotAcquireLockExceptionThrown() {
        // Arrange — a cause message shaped like the real Postgres 55P03 error text, which
        // names the lock class and the timed-out statement — must never reach the client.
        String leakyCause = "ERROR: canceling statement due to lock timeout — "
                + "pg_advisory_xact_lock(hashtextextended(...))";
        var ex = new CannotAcquireLockException("could not execute statement", new RuntimeException(leakyCause));

        // Act
        ResponseEntity<ApiResponse<Void>> response = handler.handlePessimisticLockingFailure(ex);

        // Assert — no internal detail leaks into the HTTP body
        assertThat(response.getBody().message())
                .as("response must not leak the lock-wait cause text")
                .doesNotContain("pg_advisory_xact_lock")
                .doesNotContain("lock timeout")
                .doesNotContain("hashtextextended");
    }

    @Test
    @DisplayName("handlePessimisticLockingFailure — emits the real cause only at DEBUG, never at a louder level")
    void should_logCauseAtDebugOnly_when_cannotAcquireLockExceptionThrown() {
        // Arrange
        var ex = new CannotAcquireLockException("could not execute statement",
                new RuntimeException("55P03 lock_not_available"));
        listAppender.list.clear();

        // Act
        handler.handlePessimisticLockingFailure(ex);

        // Assert — exactly one DEBUG event, no louder-level event at all (this handler never
        // needs ERROR/WARN — a bounded lock-wait timeout is an expected, self-healing condition)
        List<ILoggingEvent> debugEvents = listAppender.list.stream()
                .filter(e -> e.getLevel() == Level.DEBUG)
                .toList();
        assertThat(debugEvents)
                .as("handlePessimisticLockingFailure must emit exactly one DEBUG log for server-side triage")
                .hasSize(1);

        boolean anyLouderLevel = listAppender.list.stream()
                .anyMatch(e -> e.getLevel() == Level.WARN || e.getLevel() == Level.ERROR);
        assertThat(anyLouderLevel)
                .as("a bounded lock-wait timeout must never be logged at WARN/ERROR")
                .isFalse();
    }

    // ── 405 / 406 / 404 — the resolver-shadowing family ───────────────────────

    /**
     * Anti-Bug §N: every handler in this advice is unit-tested. The ORDERING half — that Spring
     * reaches this method at all rather than {@code handleGeneric} — cannot be asserted here and
     * is pinned by {@code GlobalExceptionHandlerResolverOrderTest}; the two are a pair.
     */
    @Test
    @DisplayName("handleMethodNotSupported returns 405 with an Allow header and no leaked detail")
    void should_return405WithAllowHeader_when_methodNotSupported() {
        var ex = new HttpRequestMethodNotSupportedException("GET", Set.of("POST"));

        ResponseEntity<ApiResponse<Void>> response = handler.handleMethodNotSupported(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().success()).isFalse();
        assertThat(response.getHeaders().get(HttpHeaders.ALLOW))
                .as("RFC 9110 §15.5.6 requires Allow on every 405 — this is what "
                        + "DefaultHandlerExceptionResolver used to emit before the catch-all "
                        + "shadowed it")
                .containsExactly("POST");
    }

    @Test
    @DisplayName("handleMethodNotSupported logs at DEBUG with no throwable attached")
    void should_logAtDebugWithoutStackTrace_when_methodNotSupported() {
        handler.handleMethodNotSupported(new HttpRequestMethodNotSupportedException("GET", Set.of("POST")));

        assertThat(listAppender.list)
                .as("this is client error on an unauthenticated-reachable surface; an ERROR-level "
                        + "stack trace per request is a log-volume amplifier")
                .allMatch(e -> e.getLevel() == Level.DEBUG && e.getThrowableProxy() == null);
    }

    /**
     * A 405 with no {@code supportedMethods} is possible (Spring's own constructor allows it), and
     * an unguarded {@code toArray} on a null set would turn the handler ITSELF into the 500 it
     * exists to prevent.
     */
    @Test
    @DisplayName("handleMethodNotSupported still returns 405 when no supported methods are known")
    void should_return405WithoutAllowHeader_when_supportedMethodsAreUnknown() {
        var ex = new HttpRequestMethodNotSupportedException("GET");

        ResponseEntity<ApiResponse<Void>> response = handler.handleMethodNotSupported(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
        assertThat(response.getHeaders().get(HttpHeaders.ALLOW)).isNull();
    }

    /**
     * The body MUST be null: the empty 406 is the wire contract ({@code error-406.txt}). JSON could be written, since
     * every handler body is negotiated as JSON since Phase 750, but a caller that refused JSON gets no envelope. The
     * wire-level proof lives in {@code GlobalExceptionHandlerResolverOrderTest}; this asserts the contract at the source.
     */
    @Test
    @DisplayName("handleMediaTypeNotAcceptable returns 406 with an empty body")
    void should_return406_when_acceptHeaderUnsatisfiable() {
        var ex = new HttpMediaTypeNotAcceptableException(List.of(org.springframework.http.MediaType.APPLICATION_JSON));

        ResponseEntity<ApiResponse<Void>> response = handler.handleMediaTypeNotAcceptable(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_ACCEPTABLE);
        assertThat(response.getBody())
                .as("a non-null body cannot be serialised to a client that refuses JSON and costs "
                        + "a WARN-level stack trace per request")
                .isNull();
        assertThat(listAppender.list).allMatch(e -> e.getLevel() == Level.DEBUG);
    }

    @Test
    @DisplayName("an InvalidMimeTypeException other than an over-long list stays a 500 logged at ERROR")
    void should_return500_when_invalidMimeTypeIsNotATooLongList() {
        var ex = new InvalidMimeTypeException("nonsense", "does not contain '/'");

        ResponseEntity<ApiResponse<Void>> response = handler.handleInvalidMimeType(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().message()).doesNotContain("nonsense");
        assertThat(listAppender.list)
                .anyMatch(e -> e.getLevel() == Level.ERROR && e.getThrowableProxy() != null);
    }

    @Test
    @DisplayName("an over-long Accept list is a 406 logged at DEBUG with no throwable")
    void should_logAtDebugWithoutStackTrace_when_mimeTypeListIsTooLong() {
        var ex = new InvalidMimeTypeException("*/*", "Too many elements");

        ResponseEntity<ApiResponse<Void>> response = handler.handleInvalidMimeType(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_ACCEPTABLE);
        assertThat(listAppender.list)
                .isNotEmpty()
                .allMatch(e -> e.getLevel() == Level.DEBUG && e.getThrowableProxy() == null);
    }

    @Test
    @DisplayName("a firewall refusal is an empty 400 logged at DEBUG without the refused bytes")
    void should_logAtDebugWithoutRefusedValue_when_requestIsRejected() {
        var ex = new RequestRejectedException("header value \"refused-bytes\" is not allowed");

        ResponseEntity<Void> response = handler.handleRequestRejected(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).isNull();
        assertThat(listAppender.list)
                .isNotEmpty()
                .allMatch(e -> e.getLevel() == Level.DEBUG && e.getThrowableProxy() == null
                        && !e.getFormattedMessage().contains("refused-bytes"));
    }

    /**
     * {@link NoHandlerFoundException} cannot fire in the current configuration — it is handled
     * defensively so that flipping {@code spring.web.resources.add-mappings} to false (a normal
     * thing to do on an API-only service) cannot silently reopen a 500-with-stack-trace path for
     * every unmatched URL. The handler is therefore unreachable-by-configuration, not dead: this
     * test is what keeps it correct until the day it becomes reachable.
     */
    @Test
    @DisplayName("handleNoHandlerFound returns 404 at DEBUG and echoes no request detail to the client")
    void should_return404_when_noHandlerFound() {
        var ex = new NoHandlerFoundException(HttpMethod.GET.name(), "/api/v1/nope", HttpHeaders.EMPTY);

        ResponseEntity<ApiResponse<Void>> response = handler.handleNoHandlerFound(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().message())
                .as("the requested URL must not be reflected back into the response body")
                .doesNotContain("/api/v1/nope");
        assertThat(listAppender.list).allMatch(e -> e.getLevel() == Level.DEBUG);
    }

    /**
     * Dummy target method whose sole purpose is to supply a MethodParameter
     * for constructing MethodArgumentNotValidException in tests.
     * Never invoked at runtime.
     */
    @SuppressWarnings("unused")
    private void dummyMethod(@NotNull String value) {}

    /**
     * Stub enum used only to satisfy the InvalidFormatException targetType parameter.
     * The actual enum members are irrelevant to this test — only the null-field-name
     * guard in handleMessageNotReadable is exercised.
     */
    private enum SelfRegistrationRoleStub {
        CLIENT, INDEPENDENT_MASTER
    }

    @Test
    @DisplayName("ContentReportRateLimitedException → 429 with Retry-After and a generic message (phase 395 D6)")
    void should_return429WithRetryAfter_when_contentReportRateLimited() {
        ContentReportRateLimitedException ex = new ContentReportRateLimitedException(86_400);

        ResponseEntity<ApiResponse<Void>> response = handler.handleContentReportRateLimited(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("86400");
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().success()).isFalse();
        assertThat(response.getBody().message())
                .isEqualTo("Too many reports — please try again later")
                .doesNotContain("20")
                .doesNotContain("86400");
    }

    @Test
    @DisplayName("ClientBlockRateLimitedException → standard 429 with Retry-After, no budget figures (phase 397)")
    void should_return429WithRetryAfter_when_clientBlockRateLimited() {
        ClientBlockRateLimitedException ex = new ClientBlockRateLimitedException(3_600);

        ResponseEntity<ApiResponse<Void>> response = handler.handleClientBlockRateLimited(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("3600");
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().success()).isFalse();
        assertThat(response.getBody().message())
                .isEqualTo("Too many requests — please slow down")
                .doesNotContain("30")
                .doesNotContain("3600");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(IdentityException.Code.class)
    @DisplayName("handleIdentity — B514: status, data.code and the fixed message come from the code")
    void should_renderCodeStatusAndFixedMessage_when_identityExceptionThrown(IdentityException.Code code) {
        ResponseEntity<ApiResponse<IdentityErrorResponse>> response = handler.handleIdentity(new IdentityException(code));

        assertThat(response.getStatusCode()).isEqualTo(code.status());
        assertThat(response.getBody().success()).isFalse();
        assertThat(response.getBody().data().code()).isEqualTo(code.name());
        assertThat(response.getBody().message()).isEqualTo(code.clientMessage());
    }

    @Test
    @DisplayName("B682: rejections for different reasons give byte-identical bodies")
    void should_returnIdenticalBody_when_reasonsDiffer() throws Exception {
        var mapper = tools.jackson.databind.json.JsonMapper.builderWithJackson2Defaults().build();
        var bodies = java.util.stream.Stream.of(
                        com.beautica.auth.social.SocialTokenInvalidException.Reason.EXPIRED,
                        com.beautica.auth.social.SocialTokenInvalidException.Reason.SIGNATURE,
                        com.beautica.auth.social.SocialTokenInvalidException.Reason.REPLAY)
                .map(r -> handler.handleSocialTokenInvalid(
                        new com.beautica.auth.social.SocialTokenInvalidException(r)))
                .map(r -> {
                    try {
                        return r.getStatusCode().value() + mapper.writeValueAsString(r.getBody());
                    } catch (tools.jackson.core.JacksonException e) {
                        throw new IllegalStateException(e);
                    }
                })
                .distinct().toList();

        org.assertj.core.api.Assertions.assertThat(bodies).hasSize(1);
    }

    @Test
    @DisplayName("757: a busy dated search is 503 with Retry-After 2 and the fixed message")
    void should_return503WithRetryAfter_when_searchIsBusy() {
        var response = handler.handleSearchBusy(new SearchBusyException());

        org.assertj.core.api.Assertions.assertThat(response.getStatusCode().value()).isEqualTo(503);
        org.assertj.core.api.Assertions.assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("2");
        org.assertj.core.api.Assertions.assertThat(response.getBody().message())
                .isEqualTo(ServiceUnavailableMessages.SEARCH_BUSY);
    }

    @Test
    @DisplayName("757: the dated-search budget is 429 with Retry-After and a generic message")
    void should_return429WithRetryAfter_when_searchIsRateLimited() {
        var response = handler.handleSearchRateLimited(new SearchRateLimitedException(17));

        org.assertj.core.api.Assertions.assertThat(response.getStatusCode().value()).isEqualTo(429);
        org.assertj.core.api.Assertions.assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("17");
        org.assertj.core.api.Assertions.assertThat(response.getBody().message())
                .isEqualTo("Too many requests — please slow down");
    }
}
