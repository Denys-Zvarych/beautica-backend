package com.beautica.auth.social;

import com.beautica.user.User;
import org.mockito.ArgumentCaptor;
import com.beautica.auth.social.support.AbstractSocialAuthIT;
import com.beautica.notification.service.ContactChangeKind;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * B672 link-login (D5, X6). Own Spring context (a {@code @MockitoSpyBean} on the password encoder, a larger pool for the
 * 10-thread burst): the spy counts every BCrypt check and records, per call, whether a transaction was active.
 */
@TestPropertySource(properties = "spring.datasource.hikari.maximum-pool-size=40")
@DisplayName("POST /auth/social/link-login — ACCOUNT_EXISTS ticket + the account's password (B672, D5, D8, X6)")
class SocialLinkLoginIT extends AbstractSocialAuthIT {

    private static final String WRONG_PASSWORD = "Wrong!Passw0rd#";
    private static final int CAP = 5;

    @MockitoSpyBean
    private PasswordEncoder passwordEncoder;

    @MockitoSpyBean
    private SocialProviderGate gate;

    /** One entry per {@code passwordEncoder.matches} call: was a transaction active while BCrypt ran. */
    private final List<Boolean> transactionActiveDuringBcrypt = new CopyOnWriteArrayList<>();

    private record Fixture(UUID userId, String email, String ticket, String sub) {
    }

    @BeforeEach
    void recordTransactionStateOnEveryBcryptCheck() {
        doAnswer(invocation -> {
            transactionActiveDuringBcrypt.add(TransactionSynchronizationManager.isActualTransactionActive());
            return invocation.callRealMethod();
        }).when(passwordEncoder).matches(any(), any());
    }

    private Fixture fixture() {
        String email = "ll-" + UUID.randomUUID() + "@example.com";
        String sub = "g-" + UUID.randomUUID();
        UUID userId = seedAccount("CLIENT", email, true, null, FIXTURE_PASSWORD);
        String ticket = data(googleSignIn(googleToken(sub).claim("email", email).rs256())).at("/socialTicket").asText();
        return new Fixture(userId, email, ticket, sub);
    }

    private ResponseEntity<String> linkLogin(String ticket, String identifier, String password) {
        return post(LINK_LOGIN_URL, Map.of("socialTicket", ticket, "identifier", identifier, "password", password));
    }

    private int failedAttempts(String ticket) {
        return (Integer) ticketRow(ticket).get("failed_attempts");
    }

    private int bcryptChecks() {
        return transactionActiveDuringBcrypt.size();
    }

    // ── happy path + single failures ────────────────────────────────────────

    @Test
    @DisplayName("the right password links the identity, signs in, consumes the ticket and writes a security notice")
    void should_linkAndSignIn_when_passwordCorrect() {
        Fixture f = fixture();

        ResponseEntity<String> response = linkLogin(f.ticket(), f.email(), FIXTURE_PASSWORD);

        assertThat200(response);
        assertThat(data(response).at("/userId").asText()).isEqualTo(f.userId().toString());
        assertThat(data(response).at("/accessToken").asText()).isNotBlank();
        assertThat(count("SELECT count(*) FROM user_identity WHERE user_id = ? AND subject = ?", f.userId(), f.sub()))
                .isOne();
        assertThat(ticketRow(f.ticket()).get("consumed_at")).isNotNull();
        assertThat(count("SELECT count(*) FROM in_app_notification WHERE recipient_user_id = ? "
                + "AND type = 'SECURITY_IDENTITY_LINKED'", f.userId())).isOne();
    }

    @Test
    @DisplayName("the notice names the provider and the masked provider email, and the confirmed email gets the IDENTITY_LINKED mail")
    void should_recordMaskedProviderNoticeAndMailConfirmedEmail_when_linked() {
        String email = "olena-" + UUID.randomUUID() + "@example.com";
        UUID userId = seedAccount("CLIENT", email, true, null, FIXTURE_PASSWORD);
        String ticket = data(googleSignIn(googleToken().claim("email", email).rs256())).at("/socialTicket").asText();

        ResponseEntity<String> response = linkLogin(ticket, email, FIXTURE_PASSWORD);

        assertThat200(response);
        String maskedContact = jdbcTemplate.queryForObject("SELECT masked_contact FROM in_app_notification "
                + "WHERE recipient_user_id = ? AND type = 'SECURITY_IDENTITY_LINKED'", String.class, userId);
        assertThat(maskedContact).isEqualTo("Google o***@example.com");
        verify(emailNotificationService, timeout(MAIL_WAIT_MS)).sendContactChangedEmail(eq(email),
                eq(ContactChangeKind.IDENTITY_LINKED), eq(maskedContact), anyString());
    }

    @Test
    @DisplayName("a wrong password is the login 401, counts one attempt durably, links nothing and leaves the ticket usable")
    void should_return401AndCountAttempt_when_passwordWrong() {
        Fixture f = fixture();

        ResponseEntity<String> response = linkLogin(f.ticket(), f.email(), WRONG_PASSWORD);

        assertThat(response.getStatusCode().value()).isEqualTo(401);
        assertThat(failedAttempts(f.ticket())).isEqualTo(1);
        assertThat(ticketRow(f.ticket()).get("consumed_at")).isNull();
        assertThat(count("SELECT count(*) FROM user_identity")).isZero();
        assertThat(linkLogin(f.ticket(), f.email(), FIXTURE_PASSWORD).getStatusCode().value()).isEqualTo(200);
    }

    // ── X6: the cap of 5 ────────────────────────────────────────────────────

    @Test
    @DisplayName("cap through HTTP: 5 wrong passwords are 401 with failed_attempts 1..5; the 6th, with the RIGHT password, is the ticket 400")
    void should_refuseSixthAttempt_afterFiveWrongPasswords() {
        Fixture f = fixture();
        List<Integer> statuses = new ArrayList<>();
        List<Integer> counted = new ArrayList<>();
        for (int i = 0; i < CAP; i++) {
            statuses.add(linkLogin(f.ticket(), f.email(), WRONG_PASSWORD).getStatusCode().value());
            counted.add(failedAttempts(f.ticket()));
        }
        int bcryptBeforeSixth = bcryptChecks();

        ResponseEntity<String> sixth = linkLogin(f.ticket(), f.email(), FIXTURE_PASSWORD);

        assertThat(statuses).containsExactly(401, 401, 401, 401, 401);
        assertThat(counted).containsExactly(1, 2, 3, 4, 5);
        assertThat(sixth.getStatusCode().value()).isEqualTo(400);
        assertThat(errorCode(json(sixth))).isEqualTo("SOCIAL_TICKET_INVALID");
        assertThat(bcryptChecks()).as("the capped ticket is refused before any BCrypt").isEqualTo(bcryptBeforeSixth);
        assertThat(count("SELECT count(*) FROM user_identity")).isZero();
    }

    @Test
    @DisplayName("cap through HTTP with the wrong-account password: it counts the same way, and the 6th is the ticket 400")
    void should_countWrongAccountPasswordsTowardCap() {
        Fixture f = fixture();
        String otherEmail = "other-" + UUID.randomUUID() + "@example.com";
        UUID other = seedAccount("CLIENT", otherEmail, true, null, FIXTURE_PASSWORD);
        List<Integer> counted = new ArrayList<>();
        for (int i = 0; i < CAP; i++) {
            assertThat(linkLogin(f.ticket(), otherEmail, FIXTURE_PASSWORD).getStatusCode().value()).isEqualTo(401);
            counted.add(failedAttempts(f.ticket()));
        }

        ResponseEntity<String> sixth = linkLogin(f.ticket(), f.email(), FIXTURE_PASSWORD);

        assertThat(counted).containsExactly(1, 2, 3, 4, 5);
        assertThat(sixth.getStatusCode().value()).isEqualTo(400);
        assertThat(errorCode(json(sixth))).isEqualTo("SOCIAL_TICKET_INVALID");
        assertThat(count("SELECT count(*) FROM user_identity WHERE user_id IN (?, ?)", other, f.userId())).isZero();
    }

    @Test
    @DisplayName("boundary: 4 wrong passwords then the right one is 200 — the reservation made it 5 and step 3 does not re-check the cap")
    void should_link_when_correctPasswordIsTheFifthAttempt() {
        Fixture f = fixture();
        for (int i = 0; i < CAP - 1; i++) {
            assertThat(linkLogin(f.ticket(), f.email(), WRONG_PASSWORD).getStatusCode().value()).isEqualTo(401);
        }

        ResponseEntity<String> response = linkLogin(f.ticket(), f.email(), FIXTURE_PASSWORD);

        assertThat200(response);
        assertThat(count("SELECT count(*) FROM user_identity WHERE user_id = ? AND subject = ?", f.userId(), f.sub()))
                .isOne();
        assertThat(failedAttempts(f.ticket())).isEqualTo(CAP);
        assertThat(ticketRow(f.ticket()).get("consumed_at")).isNotNull();
    }

    @Test
    @DisplayName("a correct password ending in 409 IDENTITY_IN_USE still counts: ticket unconsumed, no link, no notice, and the 6th attempt is the ticket 400")
    void should_countAttempt_when_identityInUse409() {
        Fixture f = fixture();
        linkIdentity(seedAccount("CLIENT", null, false, newPhone(), null), f.sub(), "x@example.com");

        ResponseEntity<String> first = linkLogin(f.ticket(), f.email(), FIXTURE_PASSWORD);

        assertThat(first.getStatusCode().value()).isEqualTo(409);
        assertThat(errorCode(json(first))).isEqualTo("IDENTITY_IN_USE");
        assertThat(failedAttempts(f.ticket())).isEqualTo(1);
        assertThat(ticketRow(f.ticket()).get("consumed_at")).isNull();
        assertThat(count("SELECT count(*) FROM user_identity WHERE user_id = ?", f.userId())).isZero();
        assertThat(count("SELECT count(*) FROM in_app_notification WHERE recipient_user_id = ? "
                + "AND type = 'SECURITY_IDENTITY_LINKED'", f.userId())).isZero();
        for (int i = 1; i < CAP; i++) {
            assertThat(linkLogin(f.ticket(), f.email(), FIXTURE_PASSWORD).getStatusCode().value()).isEqualTo(409);
        }
        assertThat(failedAttempts(f.ticket())).isEqualTo(CAP);
        ResponseEntity<String> sixth = linkLogin(f.ticket(), f.email(), FIXTURE_PASSWORD);
        assertThat(sixth.getStatusCode().value()).isEqualTo(400);
        assertThat(errorCode(json(sixth))).isEqualTo("SOCIAL_TICKET_INVALID");
    }

    @Test
    @DisplayName("an account that already has another Google is 409 IDENTITY_ALREADY_LINKED: ticket unconsumed, no extra identity, no notice, attempt counted")
    void should_countAttempt_when_identityAlreadyLinked409() {
        Fixture f = fixture();
        linkIdentity(f.userId(), "g-other-" + UUID.randomUUID(), "else@example.com");

        ResponseEntity<String> response = linkLogin(f.ticket(), f.email(), FIXTURE_PASSWORD);

        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(errorCode(json(response))).isEqualTo("IDENTITY_ALREADY_LINKED");
        assertThat(failedAttempts(f.ticket())).isEqualTo(1);
        assertThat(ticketRow(f.ticket()).get("consumed_at")).isNull();
        assertThat(count("SELECT count(*) FROM user_identity WHERE user_id = ?", f.userId())).isOne();
        assertThat(count("SELECT count(*) FROM in_app_notification WHERE recipient_user_id = ? "
                + "AND type = 'SECURITY_IDENTITY_LINKED'", f.userId())).isZero();
    }

    @Test
    @DisplayName("parallel burst: 10 simultaneous wrong passwords on one ticket give exactly 5 x 401 and 5 x ticket 400, 5 BCrypt checks, failed_attempts 5")
    void should_admitExactlyFiveAttempts_when_tenWrongPasswordsRace() throws Exception {
        Fixture f = fixture();
        List<Callable<ResponseEntity<String>>> calls = new ArrayList<>();
        for (int i = 0; i < 2 * CAP; i++) {
            calls.add(() -> linkLogin(f.ticket(), f.email(), WRONG_PASSWORD));
        }

        List<ResponseEntity<String>> out = together(calls);

        assertThat(out).filteredOn(r -> r.getStatusCode().value() == 401).hasSize(CAP);
        assertThat(out).filteredOn(r -> r.getStatusCode().value() == 400
                && "SOCIAL_TICKET_INVALID".equals(errorCode(json(r)))).hasSize(CAP);
        assertThat(out).extracting(r -> r.getStatusCode().value()).doesNotContain(500);
        assertThat(failedAttempts(f.ticket())).isEqualTo(CAP);
        verify(passwordEncoder, times(CAP)).matches(any(), any());
        assertThat(count("SELECT count(*) FROM user_identity")).isZero();
    }

    @Test
    @DisplayName("no transaction is active while BCrypt runs (checked on every link-login call: wrong, wrong-account and right password)")
    void should_runBcryptWithoutTransaction_onEveryLinkLoginCall() {
        Fixture f = fixture();
        String otherEmail = "other-" + UUID.randomUUID() + "@example.com";
        seedAccount("CLIENT", otherEmail, true, null, FIXTURE_PASSWORD);

        linkLogin(f.ticket(), f.email(), WRONG_PASSWORD);
        linkLogin(f.ticket(), otherEmail, FIXTURE_PASSWORD);
        linkLogin(f.ticket(), f.email(), FIXTURE_PASSWORD);

        assertThat(transactionActiveDuringBcrypt).as("one entry per BCrypt check").hasSize(3).containsOnly(false);
    }

    // ── binding, identifiers, ticket purpose, lockout ───────────────────────

    @Test
    @DisplayName("another account's correct password is a wrong password (D5 matched-user binding)")
    void should_return401_when_otherAccountsPasswordUsed() {
        Fixture f = fixture();
        String otherEmail = "other-" + UUID.randomUUID() + "@example.com";
        UUID other = seedAccount("CLIENT", otherEmail, true, null, FIXTURE_PASSWORD);

        ResponseEntity<String> response = linkLogin(f.ticket(), otherEmail, FIXTURE_PASSWORD);

        assertThat(response.getStatusCode().value()).isEqualTo(401);
        assertThat(count("SELECT count(*) FROM user_identity WHERE user_id = ?", other)).isZero();
        assertThat(failedAttempts(f.ticket())).isEqualTo(1);
    }

    @Test
    @DisplayName("an unknown identifier is the login 401 and counts an attempt")
    void should_return401_when_identifierUnknown() {
        Fixture f = fixture();

        ResponseEntity<String> response = linkLogin(f.ticket(), "nobody-" + UUID.randomUUID() + "@example.com",
                FIXTURE_PASSWORD);

        assertThat(response.getStatusCode().value()).isEqualTo(401);
        assertThat(failedAttempts(f.ticket())).isEqualTo(1);
    }

    @Test
    @DisplayName("an identifier whose email is unconfirmed is the login 401 even with its right password")
    void should_return401_when_identifierEmailUnconfirmed() {
        Fixture f = fixture();
        String unconfirmed = "unc-" + UUID.randomUUID() + "@example.com";
        seedAccount("CLIENT", unconfirmed, false, newPhone(), FIXTURE_PASSWORD);

        ResponseEntity<String> response = linkLogin(f.ticket(), unconfirmed, FIXTURE_PASSWORD);

        assertThat(response.getStatusCode().value()).isEqualTo(401);
        assertThat(count("SELECT count(*) FROM user_identity")).isZero();
    }

    @Test
    @DisplayName("an account deactivated after the ticket was issued is the login 401 (AUTH-111) and links nothing")
    void should_return401_when_matchedAccountInactive() {
        Fixture f = fixture();
        jdbcTemplate.update("UPDATE users SET is_active = false WHERE id = ?", f.userId());

        ResponseEntity<String> response = linkLogin(f.ticket(), f.email(), FIXTURE_PASSWORD);

        assertThat(response.getStatusCode().value()).isEqualTo(401);
        assertThat(count("SELECT count(*) FROM user_identity")).isZero();
        assertThat(ticketRow(f.ticket()).get("consumed_at")).isNull();
    }

    // ── B687 (D9): a bound account with no password ────────────────────────

    private Fixture passwordlessFixture() {
        Fixture f = fixture();
        jdbcTemplate.update("UPDATE users SET password_hash = NULL WHERE id = ?", f.userId());
        linkIdentity(f.userId(), "g-other-" + UUID.randomUUID(), "else@example.com");
        return f;
    }

    @Test
    @DisplayName("the bound account has no password: 409 PASSWORD_NOT_SET, attempt counted, no BCrypt, no lockout failure; five then the ticket 400")
    void should_return409PasswordNotSet_when_boundAccountHasNoPassword() {
        Fixture f = passwordlessFixture();

        for (int i = 1; i <= CAP; i++) {
            ResponseEntity<String> response = linkLogin(f.ticket(), f.email(), FIXTURE_PASSWORD);
            assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(409);
            assertThat(errorCode(json(response))).isEqualTo("PASSWORD_NOT_SET");
            assertThat(failedAttempts(f.ticket())).isEqualTo(i);
        }
        ResponseEntity<String> sixth = linkLogin(f.ticket(), f.email(), FIXTURE_PASSWORD);

        assertThat(sixth.getStatusCode().value()).isEqualTo(400);
        assertThat(errorCode(json(sixth))).isEqualTo("SOCIAL_TICKET_INVALID");
        assertThat(bcryptChecks()).isZero();
        jdbcTemplate.update("UPDATE users SET password_hash = ? WHERE id = ?",
                new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder(4).encode(FIXTURE_PASSWORD),
                f.userId());
        assertThat(post(LOGIN_URL, Map.of("identifier", f.email(), "password", FIXTURE_PASSWORD))
                .getStatusCode().value()).as("no AUTH-08 failures were counted").isEqualTo(200);
    }

    @Test
    @DisplayName("six parallel submits on a passwordless account: five attempts reserved, one ticket 400")
    void should_reserveExactlyFive_when_sixPasswordlessSubmitsRace() throws Exception {
        Fixture f = passwordlessFixture();
        List<Callable<ResponseEntity<String>>> calls = new ArrayList<>();
        for (int i = 0; i < CAP + 1; i++) {
            calls.add(() -> linkLogin(f.ticket(), f.email(), FIXTURE_PASSWORD));
        }

        List<ResponseEntity<String>> out = together(calls);

        assertThat(out).filteredOn(r -> r.getStatusCode().value() == 409).hasSize(CAP);
        assertThat(out).filteredOn(r -> r.getStatusCode().value() == 400).hasSize(1);
        assertThat(failedAttempts(f.ticket())).isEqualTo(CAP);
    }

    @Test
    @DisplayName("a wrong identifier on a passwordless ticket is still the plain 401, and an inactive one too")
    void should_return401_when_passwordlessButWrongIdentifierOrInactive() {
        Fixture f = passwordlessFixture();
        String otherEmail = "other-" + UUID.randomUUID() + "@example.com";
        seedAccount("CLIENT", otherEmail, true, null, null);

        assertThat(linkLogin(f.ticket(), otherEmail, FIXTURE_PASSWORD).getStatusCode().value()).isEqualTo(401);
        jdbcTemplate.update("UPDATE users SET is_active = false WHERE id = ?", f.userId());
        assertThat(linkLogin(f.ticket(), f.email(), FIXTURE_PASSWORD).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    @DisplayName("forgot-password then link-login with the new password links the identity")
    void should_link_when_passwordSetByResetAfterTicket() {
        String phone = newPhone();
        String email = "ll-" + UUID.randomUUID() + "@example.com";
        UUID userId = seedAccount("CLIENT", email, true, phone, null);
        String sub = "g-" + UUID.randomUUID();
        String ticket = data(googleSignIn(googleToken(sub).claim("email", email).rs256())).at("/socialTicket")
                .asText();
        assertThat(post("/api/v1/auth/forgot-password", Map.of("identifier", email)).getStatusCode().value())
                .isEqualTo(200);
        ArgumentCaptor<String> code = ArgumentCaptor.forClass(String.class);
        verify(emailNotificationService, timeout(MAIL_WAIT_MS)).sendPasswordResetOtpEmail(any(User.class),
                code.capture());
        ResponseEntity<String> verified = post("/api/v1/auth/verify-password-reset-otp",
                Map.of("identifier", email, "code", code.getValue()));
        post("/api/v1/auth/reset-password", Map.of("resetTicket", json(verified).at("/data/resetTicket").asText(),
                "newPassword", "N3w!Passw0rd#x"));

        ResponseEntity<String> response = linkLogin(ticket, email, "N3w!Passw0rd#x");

        assertThat200(response);
        assertThat(count("SELECT count(*) FROM user_identity WHERE user_id = ? AND subject = ?", userId, sub)).isOne();
    }

    @Test
    @DisplayName("phase 525: a lock from address A does not lock link-login from B behind the same hop")
    void should_link_when_otherClientBehindSameHopIsLocked() {
        Fixture f = fixture();
        String hop = "152.233.23.20";
        Map<String, String> wrong = Map.of("identifier", f.email(), "password", WRONG_PASSWORD);
        for (int i = 0; i < com.beautica.auth.LoginFailureLimiter.MAX_FAILURES; i++) {
            postBehindHop("203.0.113.71", hop, LOGIN_URL, wrong);
        }
        Map<String, String> right = Map.of("socialTicket", f.ticket(), "identifier", f.email(),
                "password", FIXTURE_PASSWORD);

        ResponseEntity<String> fromA = postBehindHop("203.0.113.71", hop, LINK_LOGIN_URL, right);
        ResponseEntity<String> fromB = postBehindHop("203.0.113.72", hop, LINK_LOGIN_URL, right);

        assertThat(fromA.getStatusCode().value()).as("A is locked: %s", fromA.getBody()).isEqualTo(401);
        assertThat200(fromB);
    }

    @Test
    @DisplayName("the lockout is shared with /auth/login: 5 failures there + 5 on link-login lock the pair, so even the right password is 401")
    void should_lockPair_when_failuresSplitBetweenLoginAndLinkLogin() {
        Fixture f = fixture();
        for (int i = 0; i < CAP; i++) {
            assertThat(post(LOGIN_URL, Map.of("identifier", f.email(), "password", WRONG_PASSWORD))
                    .getStatusCode().value()).isEqualTo(401);
        }
        for (int i = 0; i < CAP; i++) {
            assertThat(linkLogin(f.ticket(), f.email(), WRONG_PASSWORD).getStatusCode().value()).isEqualTo(401);
        }

        ResponseEntity<String> login = post(LOGIN_URL, Map.of("identifier", f.email(), "password", FIXTURE_PASSWORD));

        assertThat(login.getStatusCode().value()).as("locked pair: %s", login.getBody()).isEqualTo(401);
    }

    @Test
    @DisplayName("a SIGNUP ticket on link-login is the generic ticket 400")
    void should_return400_when_ticketIsSignup() {
        String signup = signupTicket("g-" + UUID.randomUUID());

        ResponseEntity<String> response = linkLogin(signup, "x@example.com", FIXTURE_PASSWORD);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(errorCode(json(response))).isEqualTo("SOCIAL_TICKET_INVALID");
        assertThat(bcryptChecks()).as("a refused ticket never reaches BCrypt").isZero();
    }

    @Test
    @DisplayName("a ticket reused after a successful link-login is the generic ticket 400")
    void should_return400_when_ticketReusedAfterSuccess() {
        Fixture f = fixture();
        assertThat200(linkLogin(f.ticket(), f.email(), FIXTURE_PASSWORD));

        ResponseEntity<String> again = linkLogin(f.ticket(), f.email(), FIXTURE_PASSWORD);

        assertThat(again.getStatusCode().value()).isEqualTo(400);
        assertThat(errorCode(json(again))).isEqualTo("SOCIAL_TICKET_INVALID");
        assertThat(count("SELECT count(*) FROM user_identity WHERE user_id = ?", f.userId())).isOne();
    }

    @Test
    @DisplayName("after linking, Google sign-in signs the account in")
    void should_signInWithGoogle_afterLink() {
        Fixture f = fixture();
        linkLogin(f.ticket(), f.email(), FIXTURE_PASSWORD);

        ResponseEntity<String> response = googleSignIn(googleToken(f.sub()).rs256());

        assertThat(data(response).at("/outcome").asText()).isEqualTo("SIGNED_IN");
    }

    @Test
    @DisplayName("provider switched off: 403 before the PASSWORD_NOT_SET 409 (B687)")
    void should_return403_when_providerOffOnPasswordlessTicket() {
        Fixture f = passwordlessFixture();
        org.mockito.Mockito.doReturn(false).when(gate).isEnabled(SocialProvider.GOOGLE);

        ResponseEntity<String> response = linkLogin(f.ticket(), f.email(), FIXTURE_PASSWORD);
        org.mockito.Mockito.reset(gate);

        assertThat(response.getStatusCode().value()).isEqualTo(403);
    }
}
