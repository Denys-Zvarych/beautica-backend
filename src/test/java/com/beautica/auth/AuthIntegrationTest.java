package com.beautica.auth;

import com.beautica.auth.dto.RegisterRequest;
import com.beautica.auth.dto.RegistrationResponse;
import com.beautica.auth.dto.SelfRegistrationRole;
import com.beautica.common.ApiResponse;
import com.beautica.common.exception.EmailAlreadyRegisteredException;
import com.beautica.user.RefreshTokenRepository;
import com.beautica.user.UserRepository;
import com.beautica.AbstractIntegrationTest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Auth — registration integration")
class AuthIntegrationTest extends AbstractIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(AuthIntegrationTest.class);

    // ── Spring beans ───────────────────────────────────────────────────────────
    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private RefreshTokenRepository refreshTokenRepository;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    // ── test-local state ───────────────────────────────────────────────────────
    // Tracks every email registered during a test so @AfterEach can remove it.
    // Using a single String field is sufficient — each @Test creates at most one
    // new user. A second registration attempt in the duplicate-email test is
    // intentionally rejected by the service, so no second row is ever written.
    private String registeredEmail;

    // ── constants ──────────────────────────────────────────────────────────────
    private static final String REGISTER_URL = "/api/v1/auth/register";
    private static final String TEST_PASSWORD = "SecurePass1!";
    private static final String TEST_FIRST    = "Taras";
    private static final String TEST_LAST     = "Shevchenko";
    private static final String TEST_PHONE    = "+380501234567";

    // ── fixtures ───────────────────────────────────────────────────────────────
    private RegisterRequest validRequest;

    @BeforeEach
    void setUp() {
        // Use a unique email per test run to guarantee no cross-test contamination
        // even if @AfterEach is skipped due to a test failure mid-run.
        registeredEmail = "integration-test-" + System.nanoTime() + "@beautica.test";
        validRequest = new RegisterRequest(
                registeredEmail,
                TEST_PASSWORD,
                SelfRegistrationRole.CLIENT,
                TEST_FIRST,
                TEST_LAST,
                TEST_PHONE,
                null
        );
        log.debug("setUp: email={}", registeredEmail);
    }

    // ── cleanup ────────────────────────────────────────────────────────────────
    // Explicit delete (not @Transactional rollback) so the test exercises a real
    // DB commit path. Refresh tokens are deleted first to satisfy the FK
    // constraint on refresh_tokens.user_id before the user row is removed.
    //
    // TransactionTemplate is used instead of @Transactional because Spring does
    // not proxy JUnit lifecycle callbacks (@AfterEach) in RANDOM_PORT tests —
    // @Transactional on @AfterEach is silently ignored, leaving the @Modifying
    // JPQL delete without an active transaction and causing
    // TransactionRequiredException. TransactionTemplate wraps the block
    // programmatically and guarantees a real transaction is active.
    @AfterEach
    void cleanUp() {
        if (registeredEmail == null) return;
        transactionTemplate.executeWithoutResult(status -> {
            userRepository.findByEmail(registeredEmail).ifPresent(user -> {
                log.debug("cleanUp: deleting refresh tokens for userId={}", user.getId());
                refreshTokenRepository.deleteByUserId(user.getId());
                log.debug("cleanUp: deleting user email={}", registeredEmail);
                userRepository.delete(user);
            });
        });
        registeredEmail = null;
    }

    // ── POST /auth/register — happy path ───────────────────────────────────────
    @Nested
    @DisplayName("POST /auth/register — happy path")
    class HappyPath {

        @Test
        @DisplayName("returns 200 with RegistrationResponse email and message (no tokens at registration)")
        void should_return201WithTokensAndUserMetadata_when_requestIsValid() {
            log.debug("Act: POST {} to register CLIENT with all required and optional fields, email={}", REGISTER_URL, registeredEmail);

            var response = post(validRequest);

            assertThat(response.getStatusCode())
                    .as("status for valid CLIENT registration with all fields")
                    .isEqualTo(HttpStatus.OK);

            var body = response.getBody();
            assertThat(body).isNotNull();
            assertThat(body.success()).isTrue();

            var data = body.data();
            assertThat(data).isNotNull();
            assertThat(data.email()).isEqualTo(registeredEmail);
            assertThat(data.message()).isNotBlank();
        }

        @Test
        @DisplayName("persists the user row to the database")
        void should_persistUserInDatabase_when_registrationSucceeds() {
            log.debug("Act: POST {} to persist CLIENT user row, email={}", REGISTER_URL, registeredEmail);

            post(validRequest);

            var saved = userRepository.findByEmail(registeredEmail);
            assertThat(saved).isPresent();

            var user = saved.get();
            assertThat(user.getId()).isNotNull();
            assertThat(user.getEmail()).isEqualTo(registeredEmail);
            assertThat(user.getRole()).isEqualTo(Role.CLIENT);
            assertThat(user.getFirstName()).isEqualTo(TEST_FIRST);
            assertThat(user.getLastName()).isEqualTo(TEST_LAST);
            assertThat(user.getPhoneNumber()).isEqualTo(TEST_PHONE);
            assertThat(user.isActive()).isTrue();
        }

        @Test
        @DisplayName("stores password as a bcrypt hash, never plaintext")
        void should_hashPassword_when_userIsRegistered() {
            log.debug("Act: POST {} — verifying password is stored as bcrypt hash, not plaintext", REGISTER_URL);

            post(validRequest);

            var user = userRepository.findByEmail(registeredEmail).orElseThrow();
            assertThat(user.getPasswordHash())
                    .as("stored password hash must not equal plaintext and must be bcrypt")
                    .isNotEqualTo(TEST_PASSWORD)
                    .startsWith("$2a$");
        }

        @Test
        @DisplayName("does not create a refresh token row on registration (tokens issued only after email verification)")
        void should_notCreateRefreshToken_when_registrationSucceeds() {
            log.debug("Act: POST {} — verifying no refresh token row is created at registration time", REGISTER_URL);

            post(validRequest);

            var persisted = userRepository.findByEmail(registeredEmail).orElseThrow();
            long tokenCount = refreshTokenRepository.countByUserId(persisted.getId());
            assertThat(tokenCount)
                    .as("no refresh token should be created at registration time")
                    .isZero();
        }
    }

    // ── POST /auth/register — duplicate email ──────────────────────────────────
    @Nested
    @DisplayName("POST /auth/register — duplicate email")
    class DuplicateEmail {

        @Test
        @DisplayName("returns 409 with EMAIL_ALREADY_REGISTERED code for duplicate email")
        void should_return409_when_emailIsAlreadyRegistered() throws Exception {
            log.debug("Arrange: register email={} for the first time", registeredEmail);
            post(validRequest);

            log.debug("Act: register email={} a second time — must surface as 409 Conflict", registeredEmail);
            var secondResponse = postRaw(validRequest);

            assertThat(secondResponse.getStatusCode())
                    .as("duplicate registration must surface as 409, email=%s", registeredEmail)
                    .isEqualTo(HttpStatus.CONFLICT);

            // Parse via ObjectMapper so a body-shape regression fails fast rather than
            // passing a loose substring assertion that a malformed JSON body could satisfy.
            String rawBody = secondResponse.getBody();
            assertThat(rawBody).as("409 response body must be present").isNotNull();

            JsonNode body = objectMapper.readTree(rawBody);

            assertThat(body.path("success").asBoolean())
                    .as("success must be false on the 409 duplicate-email path")
                    .isFalse();

            assertThat(body.path("data").path("code").asText())
                    .as("data.code must be the stable EMAIL_ALREADY_REGISTERED constant")
                    .isEqualTo(EmailAlreadyRegisteredException.ERROR_CODE);

            assertThat(body.path("message").asText())
                    .as("message must be the stable wire-contract string")
                    .isEqualTo("Email already registered");
        }

        @Test
        @DisplayName("does not create a duplicate user row on second registration attempt")
        void should_notCreateDuplicateRow_when_emailIsAlreadyRegistered() {
            log.debug("Arrange: register email={} for the first time", registeredEmail);
            post(validRequest);

            long countAfterFirst = userRepository.count();
            log.debug("Arrange: user count after first registration = {}", countAfterFirst);

            log.debug("Act: attempt to register email={} a second time and verify no duplicate row is created", registeredEmail);
            postRaw(validRequest);

            assertThat(userRepository.count())
                    .as("user count must not increase after rejected duplicate registration")
                    .isEqualTo(countAfterFirst);
        }

        @Test
        @DisplayName("does not issue tokens on the 409 duplicate-email path")
        void should_notReturnTokens_when_duplicateEmailRejected() {
            log.debug("Arrange: register email={} for the first time", registeredEmail);
            post(validRequest);

            log.debug("Act: POST with already-registered email={} — must reject without issuing tokens", registeredEmail);
            var response = postRaw(validRequest);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            // Refresh-token table must remain empty — tokens are issued only after verifyEmail,
            // and a duplicate-email registration never reaches that path.
            assertThat(refreshTokenRepository.count())
                    .as("no refresh token must be persisted by a rejected duplicate registration")
                    .isZero();
        }
    }

    // ── POST /auth/register — request validation ───────────────────────────────
    @Nested
    @DisplayName("POST /auth/register — request validation")
    class RequestValidation {

        @Test
        @DisplayName("returns 400 when email is blank")
        void should_return400_when_emailIsBlank() {
            // Email is blank — @NotBlank fires before the service is ever called,
            // so no user is created and @AfterEach will find nothing to clean up.
            registeredEmail = null;
            var request = new RegisterRequest("", TEST_PASSWORD, SelfRegistrationRole.CLIENT, TEST_FIRST, TEST_LAST, TEST_PHONE, null);

            log.debug("Act: POST {} with blank email", REGISTER_URL);
            var response = post(request);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody().success()).isFalse();
        }

        @Test
        @DisplayName("returns 400 when email format is invalid")
        void should_return400_when_emailFormatIsInvalid() {
            registeredEmail = null;
            var request = new RegisterRequest("not-an-email", TEST_PASSWORD, SelfRegistrationRole.CLIENT, TEST_FIRST, TEST_LAST, TEST_PHONE, null);

            log.debug("Act: POST {} with malformed email", REGISTER_URL);
            var response = post(request);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody().success()).isFalse();
        }

        @Test
        @DisplayName("returns 400 when password is shorter than 8 characters")
        void should_return400_when_passwordTooShort() {
            registeredEmail = null;
            var request = new RegisterRequest(
                    "valid@beautica.test", "short", SelfRegistrationRole.CLIENT, TEST_FIRST, TEST_LAST, TEST_PHONE, null);

            log.debug("Act: POST {} with password shorter than 8 chars", REGISTER_URL);
            var response = post(request);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody().success()).isFalse();
        }

        @Test
        @DisplayName("returns 400 (never 500) when password is 73 UTF-8 bytes — BCrypt's limit is 72 (AUTH-11)")
        void should_return400_when_password73Bytes() {
            registeredEmail = null;
            var request = new RegisterRequest(
                    "bytes73@beautica.test", "A1" + "b".repeat(71), SelfRegistrationRole.CLIENT, TEST_FIRST, TEST_LAST, TEST_PHONE, null);

            var response = post(request);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody().success()).isFalse();
        }

        @Test
        @DisplayName("returns 400 when password is blank")
        void should_return400_when_passwordIsBlank() {
            registeredEmail = null;
            var request = new RegisterRequest(
                    "valid2@beautica.test", "", SelfRegistrationRole.CLIENT, TEST_FIRST, TEST_LAST, TEST_PHONE, null);

            log.debug("Act: POST {} with blank password", REGISTER_URL);
            var response = post(request);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody().success()).isFalse();
        }

        @Test
        @DisplayName("returns 200 when optional field businessName is absent")
        void should_return200_when_businessNameIsAbsent() {
            // businessName is optional for CLIENT (it applies to SALON_OWNER only).
            // phoneNumber is required for CLIENT — include it so validation passes.
            var minimalRequest = new RegisterRequest(
                    registeredEmail, TEST_PASSWORD, SelfRegistrationRole.CLIENT,
                    TEST_FIRST, TEST_LAST, TEST_PHONE, null);

            log.debug("Act: POST {} with CLIENT required fields + no businessName", REGISTER_URL);
            var response = post(minimalRequest);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody().success()).isTrue();
        }

        @Test
        @DisplayName("returns 400 when firstName exceeds 100 characters")
        void should_return400_when_firstNameExceedsMaxLength() {
            registeredEmail = null;
            var oversizedFirstName = "A".repeat(101);
            var request = new RegisterRequest(
                    "oversize@beautica.test", TEST_PASSWORD, SelfRegistrationRole.CLIENT, oversizedFirstName, TEST_LAST, TEST_PHONE, null);

            log.debug("Act: POST {} with firstName of {} chars", REGISTER_URL, oversizedFirstName.length());
            var response = post(request);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody().success()).isFalse();
        }
    }

    // ── helper ─────────────────────────────────────────────────────────────────

    private ResponseEntity<ApiResponse<RegistrationResponse>> post(RegisterRequest request) {
        return restTemplate.exchange(
                REGISTER_URL,
                HttpMethod.POST,
                new HttpEntity<>(request),
                new ParameterizedTypeReference<>() {}
        );
    }

    /**
     * Raw-String variant used by the duplicate-email tests. The 409 path returns
     * {@code ApiResponse<EmailAlreadyRegisteredResponse>}, which would deserialize
     * into a {@code RegistrationResponse} with null fields under the parameterized
     * helper. Asserting on the raw body avoids that coercion and lets the test
     * pin the {@code EMAIL_ALREADY_REGISTERED} error-code constant directly.
     */
    private ResponseEntity<String> postRaw(RegisterRequest request) {
        return restTemplate.exchange(
                REGISTER_URL,
                HttpMethod.POST,
                new HttpEntity<>(request),
                String.class
        );
    }
}
