package com.beautica.auth.social;

import com.beautica.auth.social.support.LockOrderRaceHarness;
import com.beautica.user.User;
import com.beautica.user.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

@DisplayName("A changed email voids what was sent to the old one (B689 D22)")
class ResetCredentialsAfterEmailChangeIT extends AbstractAppleIT {

    @Autowired
    private UserRepository userRepository;
    @Autowired
    private PlatformTransactionManager transactionManager;

    /** A password account (own confirmed email, verified phone), signed in. */
    private record Owner(UUID id, String email, String phone, String accessToken) {
    }

    private Owner owner(String email) {
        String phone = newPhone();
        UUID id = seedAccount("CLIENT", email, true, phone, FIXTURE_PASSWORD);
        return new Owner(id, email, phone, accessToken(email));
    }

    private static String gmail() {
        return "y-" + UUID.randomUUID() + "@gmail.com";
    }

    private void linkGoogleAs(Owner owner, String googleEmail) {
        ResponseEntity<String> linked = link(owner.accessToken(),
                googleToken().claim("email", googleEmail).rs256(), FIXTURE_PASSWORD, null);
        assertThat(linked.getStatusCode().value()).as(linked.getBody()).isEqualTo(201);
        assertThat(data(linked).at("/emailOutcome").asText()).isEqualTo("ADOPTED");
    }

    private void unlinkAs(Owner owner, String provider) {
        clock.advance(Duration.ofSeconds(1));
        assertThat200(unlink(owner.accessToken(), provider, FIXTURE_PASSWORD, null));
    }

    /** Forgot-password by email → the code mailed there. */
    private String mailedResetCode(String email) {
        clearInvocations(emailNotificationService);
        assertThat200(post(FORGOT_URL, Map.of("identifier", email)));
        ArgumentCaptor<String> code = ArgumentCaptor.forClass(String.class);
        verify(emailNotificationService, timeout(MAIL_WAIT_MS))
                .sendPasswordResetOtpEmail(any(User.class), code.capture());
        return code.getValue();
    }

    private ResponseEntity<String> verifyOtp(String identifier, String code) {
        return post(VERIFY_OTP_URL, Map.of("identifier", identifier, "code", code));
    }

    private void assertNoActiveCode(String identifier, String code) {
        ResponseEntity<String> response = verifyOtp(identifier, code);
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(400);
        assertThat(errorCode(json(response))).isEqualTo("CODE_EXPIRED");
    }

    private void assertSignsInWithOldPassword(String email) {
        assertThat200(post(LOGIN_URL, Map.of("identifier", email, "password", FIXTURE_PASSWORD)));
    }

    private void assertDeadTicket(ResponseEntity<String> reset) {
        assertThat(reset.getStatusCode().value()).as(reset.getBody()).isEqualTo(400);
        assertThat(json(reset).at("/message").asText()).isEqualTo("Invalid request");
    }

    @Test
    @DisplayName("unlink kills the code sent to the provider email")
    void should_killCodeSentToProviderEmail_when_providerUnlinked() {
        Owner owner = owner(newEmail());
        String googleEmail = gmail();
        linkGoogleAs(owner, googleEmail);
        String code = mailedResetCode(googleEmail);

        unlinkAs(owner, "GOOGLE");

        assertNoActiveCode(owner.email(), code);
        assertNoActiveCode(owner.phone(), code);
        assertSignsInWithOldPassword(owner.email());
    }

    @Test
    @DisplayName("unlink kills the reset ticket obtained at the provider email")
    void should_killTicketObtainedAtProviderEmail_when_providerUnlinked() {
        Owner owner = owner(newEmail());
        String googleEmail = gmail();
        linkGoogleAs(owner, googleEmail);
        String ticket = verifyResetCode(googleEmail, mailedResetCode(googleEmail));

        unlinkAs(owner, "GOOGLE");

        assertDeadTicket(resetPassword(ticket, NEW_PASSWORD));
        assertSignsInWithOldPassword(owner.email());
    }

    @Test
    @DisplayName("adopting another email kills the code sent to the own email")
    void should_killCodeSentToOwnEmail_when_linkAdoptsAnother() {
        Owner owner = owner(newEmail());
        String code = mailedResetCode(owner.email());
        String googleEmail = gmail();

        linkGoogleAs(owner, googleEmail);

        assertThat(verifyOtp(googleEmail, code).getStatusCode().value()).isEqualTo(400);
        assertThat(verifyOtp(owner.phone(), code).getStatusCode().value()).isEqualTo(400);
    }

    @Test
    @DisplayName("an unchanged address keeps the code")
    void should_keepCode_when_addressUnchanged() {
        String email = gmail();
        Owner owner = owner(email);
        String code = mailedResetCode(email);

        linkGoogleAs(owner, email);

        assertThat200(verifyOtp(email, code));
    }

    @Test
    @DisplayName("a switch from Apple to Google kills the code sent to the relay")
    void should_killCodeSentToRelay_when_unlinkSwitchesToGoogle() {
        String relay = "r-" + UUID.randomUUID() + "@privaterelay.appleid.com";
        Owner owner = owner(relay);
        String googleEmail = gmail();
        linkAppleIdentity(owner.id(), "a-" + UUID.randomUUID(), relay, false, clock.instant());
        linkIdentity(owner.id(), "g-" + UUID.randomUUID(), googleEmail, clock.instant());
        jdbcTemplate.update("UPDATE users SET email_source = 'APPLE' WHERE id = ?", owner.id());
        String code = mailedResetCode(relay);

        unlinkAs(owner, "APPLE");

        assertThat(jdbcTemplate.queryForObject("SELECT email FROM users WHERE id = ?", String.class, owner.id()))
                .isEqualTo(googleEmail);
        assertNoActiveCode(googleEmail, code);
        assertNoActiveCode(owner.phone(), code);
    }

    // ── lock order: users row first, tickets second ─────────────────────────

    private <A, B> LockOrderRaceHarness.Race<A, B> queued(UUID userId, Supplier<A> first, Supplier<B> second)
            throws Exception {
        LockOrderRaceHarness.Race<A, B> race =
                new LockOrderRaceHarness(jdbcTemplate, new TransactionTemplate(transactionManager))
                        .run(() -> userRepository.findByIdForUpdate(userId).orElseThrow(), first, second);
        assertThat(race.bothQueued()).as("both requests wait on a row lock").isTrue();
        return race;
    }

    @Test
    @DisplayName("unlink and reset queued on the users row do not deadlock")
    void should_notDeadlock_when_unlinkThenResetQueueOnTheUsersRow() throws Exception {
        Owner owner = owner(newEmail());
        String googleEmail = gmail();
        linkGoogleAs(owner, googleEmail);
        String ticket = verifyResetCode(googleEmail, mailedResetCode(googleEmail));
        clock.advance(Duration.ofSeconds(1));

        LockOrderRaceHarness.Race<ResponseEntity<String>, ResponseEntity<String>> race = queued(owner.id(),
                () -> unlink(owner.accessToken(), "GOOGLE", FIXTURE_PASSWORD, null),
                () -> resetPassword(ticket, NEW_PASSWORD));

        assertThat200(race.first());
        assertDeadTicket(race.second());
    }

    @Test
    @DisplayName("verify and reset queued on the users row do not deadlock")
    void should_notDeadlock_when_verifyThenResetQueueOnTheUsersRow() throws Exception {
        Owner owner = owner(newEmail());
        String ticket = verifyResetCode(owner.email(), mailedResetCode(owner.email()));
        clock.advance(Duration.ofMinutes(2));
        String secondCode = mailedResetCode(owner.email());

        LockOrderRaceHarness.Race<ResponseEntity<String>, ResponseEntity<String>> race = queued(owner.id(),
                () -> verifyOtp(owner.email(), secondCode),
                () -> resetPassword(ticket, NEW_PASSWORD));

        assertThat200(race.first());
        assertDeadTicket(race.second());
    }
}
