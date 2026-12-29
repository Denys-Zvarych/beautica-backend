package com.beautica.auth.social;

import com.beautica.auth.social.dto.EmailOutcome;
import com.beautica.auth.social.support.LockOrderRaceHarness;
import com.beautica.notification.service.ContactChangeKind;
import com.beautica.user.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * B689 (D3) — the adopter against every writer of the same {@code users} row, in both orders. The order is forced by
 * {@link LockOrderRaceHarness} (both sides proven queued on the row lock); the adopter is called directly (QA2-M2).
 */
@ExtendWith(OutputCaptureExtension.class)
// The prod level (application-prod.yml): Hibernate's JDBC error logger would print the pgjdbc Detail with the address.
@TestPropertySource(properties = {
        "logging.level.org.hibernate.orm.jdbc.error=OFF",
        "logging.level.org.hibernate.orm.jdbc.warn=OFF"})
@DisplayName("Email adoption vs AUTH-50, unlink, reset, deletion, the other provider and another account (B689 D3)")
class EmailAdoptionRaceIT extends AbstractAppleIT {

    enum Order { ADOPT_FIRST, ADOPT_SECOND }

    private static final String VERIFY_EMAIL_URL = ME_URL + "/email/verify";

    @Autowired
    private ProviderEmailAdopter adopter;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private DataSource dataSource;

    /** A password account with its own confirmed email X, a verified phone and a seeded (not yet adopted) Gmail Y. */
    private record Owner(UUID id, String own, String gmail, String token) {
    }

    private Owner owner() {
        String own = newEmail();
        UUID id = seedAccount("CLIENT", own, true, newPhone(), FIXTURE_PASSWORD);
        String token = accessToken(own);
        String gmail = "y-" + UUID.randomUUID() + "@gmail.com";
        linkIdentity(id, "g-" + UUID.randomUUID(), gmail, clock.instant());
        clock.advance(Duration.ofSeconds(1));
        return new Owner(id, own, gmail, token);
    }

    private ProviderEmailAdopter.Adoption adopt(UUID id, SocialProvider provider) {
        return adopter.adopt(id, provider, ProviderEmailAdopter.Mode.SETTINGS_LINK);
    }

    private <A, B> LockOrderRaceHarness.Race<A, B> queued(UUID userId, Supplier<A> first, Supplier<B> second)
            throws Exception {
        LockOrderRaceHarness.Race<A, B> race =
                new LockOrderRaceHarness(jdbcTemplate, new TransactionTemplate(transactionManager))
                        .run(() -> userRepository.findByIdForUpdate(userId).orElseThrow(), first, second);
        assertThat(race.bothQueued()).as("both sides wait on the users row lock").isTrue();
        return race;
    }

    private Map<String, Object> user(UUID id) {
        return jdbcTemplate.queryForMap("SELECT email, email_source, manual_email FROM users WHERE id = ?", id);
    }

    private void assertManagedBy(UUID id, String email, SocialProvider provider, String parked) {
        assertThat(user(id)).containsEntry("email", email).containsEntry("email_source", provider.name())
                .containsEntry("manual_email", parked);
    }

    private void verifyChangeMailTo(String previous) {
        verify(emailNotificationService, timeout(MAIL_WAIT_MS))
                .sendContactChangedEmail(eq(previous), eq(ContactChangeKind.EMAIL), any());
    }

    private String requestEmailCode(Owner owner, String newAddress) {
        assertThat200(postAs(owner.token(), ME_URL + "/email/request-code", Map.of("email", newAddress)));
        return mailedCodeTo(newAddress);
    }

    private ResponseEntity<String> verifyEmail(Owner owner, String address, String code) {
        return postAs(owner.token(), VERIFY_EMAIL_URL,
                Map.of("email", address, "code", code, "currentPassword", FIXTURE_PASSWORD));
    }

    @Test
    @DisplayName("M14: AUTH-50 to Z queued first — the adopter reads Z under the lock, parks it and notifies Z")
    void should_replaceTheJustVerifiedAddress_when_auth50QueuedFirst() throws Exception {
        Owner owner = owner();
        String z = newEmail();
        String code = requestEmailCode(owner, z);

        LockOrderRaceHarness.Race<ResponseEntity<String>, ProviderEmailAdopter.Adoption> race = queued(owner.id(),
                () -> verifyEmail(owner, z, code),
                () -> adopt(owner.id(), SocialProvider.GOOGLE));

        assertThat(race.first().getStatusCode().is2xxSuccessful()).as(race.first().getBody()).isTrue();
        assertThat(race.second().outcome()).isEqualTo(EmailOutcome.ADOPTED);
        assertManagedBy(owner.id(), owner.gmail(), SocialProvider.GOOGLE, z);
        verifyChangeMailTo(z);
    }

    @Test
    @DisplayName("M30: adopter queued first — the AUTH-50 verify that passed its pre-lock check is refused under the lock")
    void should_refuseAuth50_when_adopterQueuedFirst() throws Exception {
        Owner owner = owner();
        String z = newEmail();
        String code = requestEmailCode(owner, z);

        LockOrderRaceHarness.Race<ProviderEmailAdopter.Adoption, ResponseEntity<String>> race = queued(owner.id(),
                () -> adopt(owner.id(), SocialProvider.GOOGLE),
                () -> verifyEmail(owner, z, code));

        assertThat(race.first().outcome()).isEqualTo(EmailOutcome.ADOPTED);
        assertThat(race.second().getStatusCode().value()).as(race.second().getBody()).isEqualTo(409);
        assertThat(errorCode(json(race.second()))).isEqualTo("EMAIL_MANAGED_BY_PROVIDER");
        assertManagedBy(owner.id(), owner.gmail(), SocialProvider.GOOGLE, owner.own());
    }

    @Test
    @DisplayName("M16: unlink queued first — the adopter reads the identities after the lock and writes nothing")
    void should_writeNothing_when_unlinkQueuedFirst(CapturedOutput output) throws Exception {
        Owner owner = owner();

        LockOrderRaceHarness.Race<ResponseEntity<String>, ProviderEmailAdopter.Adoption> race = queued(owner.id(),
                () -> unlink(owner.token(), "GOOGLE", FIXTURE_PASSWORD, null),
                () -> adopt(owner.id(), SocialProvider.GOOGLE));

        assertThat200(race.first());
        assertThat(race.second().outcome()).isEqualTo(EmailOutcome.UNCHANGED);
        assertThat(user(owner.id())).containsEntry("email", owner.own()).containsEntry("email_source", null);
        assertThat(output).contains("reason=NOT_ELIGIBLE");
    }

    @Test
    @DisplayName("an unlink queued after the adopter restores the user's own email")
    void should_restoreOwnEmail_when_unlinkQueuedAfterAdopter() throws Exception {
        Owner owner = owner();

        LockOrderRaceHarness.Race<ProviderEmailAdopter.Adoption, ResponseEntity<String>> race = queued(owner.id(),
                () -> adopt(owner.id(), SocialProvider.GOOGLE),
                () -> unlink(owner.token(), "GOOGLE", FIXTURE_PASSWORD, null));

        assertThat(race.first().outcome()).isEqualTo(EmailOutcome.ADOPTED);
        assertThat200(race.second());
        assertThat(user(owner.id())).containsEntry("email", owner.own()).containsEntry("email_source", null)
                .containsEntry("manual_email", null);
    }

    @ParameterizedTest
    @EnumSource(Order.class)
    @DisplayName("reset ∥ adopter: both succeed in adopting; D22 voids the ticket only when the adopter committed first")
    void should_adoptAndNeverFail_when_racingPasswordReset(Order order) throws Exception {
        Owner owner = owner();
        String ticket = forgotTicket(owner.own(), null, true);
        Supplier<ProviderEmailAdopter.Adoption> adoption = () -> adopt(owner.id(), SocialProvider.GOOGLE);
        Supplier<ResponseEntity<String>> reset = () -> resetPassword(ticket, NEW_PASSWORD);

        ProviderEmailAdopter.Adoption adopted;
        ResponseEntity<String> answered;
        if (order == Order.ADOPT_FIRST) {
            var race = queued(owner.id(), adoption, reset);
            adopted = race.first();
            answered = race.second();
        } else {
            var race = queued(owner.id(), reset, adoption);
            answered = race.first();
            adopted = race.second();
        }

        assertThat(adopted.outcome()).isEqualTo(EmailOutcome.ADOPTED);
        assertManagedBy(owner.id(), owner.gmail(), SocialProvider.GOOGLE, owner.own());
        boolean resetWon = order == Order.ADOPT_SECOND;
        assertThat(answered.getStatusCode().value()).as(answered.getBody()).isEqualTo(resetWon ? 200 : 400);
        assertThat(post(LOGIN_URL, Map.of("identifier", owner.gmail(),
                "password", resetWon ? NEW_PASSWORD : FIXTURE_PASSWORD)).getStatusCode().value()).isEqualTo(200);
    }

    @ParameterizedTest
    @DisplayName("racing the account deletion leaves no row behind")
    @EnumSource(Order.class)
    void should_endWithoutARow_when_racingAccountDeletion(Order order, CapturedOutput output) throws Exception {
        Owner owner = owner();
        Supplier<ProviderEmailAdopter.Adoption> adoption = () -> adopt(owner.id(), SocialProvider.GOOGLE);
        Supplier<ResponseEntity<String>> delete =
                () -> exchangeAs(owner.token(), HttpMethod.DELETE, ME_URL, null);

        ProviderEmailAdopter.Adoption adopted;
        ResponseEntity<String> answered;
        if (order == Order.ADOPT_FIRST) {
            var race = queued(owner.id(), adoption, delete);
            adopted = race.first();
            answered = race.second();
        } else {
            var race = queued(owner.id(), delete, adoption);
            answered = race.first();
            adopted = race.second();
        }

        assertThat(answered.getStatusCode().value()).as(answered.getBody()).isEqualTo(204);
        assertThat(adopted.outcome())
                .isEqualTo(order == Order.ADOPT_FIRST ? EmailOutcome.ADOPTED : EmailOutcome.UNCHANGED);
        assertThat(count("SELECT count(*) FROM users WHERE id = ?", owner.id())).isZero();
        assertThat(output).contains(order == Order.ADOPT_FIRST ? "reason=REPLACED" : "reason=GONE");
    }

    /** The Apple "link-commit": the users row lock plus the identity row, never the API (which adopts by itself). */
    private Supplier<String> appleLinkCommit(UUID userId) {
        String relay = "r-" + UUID.randomUUID() + "@privaterelay.appleid.com";
        return () -> new TransactionTemplate(transactionManager).execute(status -> {
            userRepository.findByIdForUpdate(userId).orElseThrow();
            linkAppleIdentity(userId, "a-" + UUID.randomUUID(), relay, false, clock.instant());
            return relay;
        });
    }

    @Test
    @DisplayName("Google adopts before the Apple link commits, then Apple takes over")
    void should_letAppleTakeOver_when_googleAdoptsBeforeTheAppleLinkCommits() throws Exception {
        Owner owner = owner();

        var race = queued(owner.id(), () -> adopt(owner.id(), SocialProvider.GOOGLE), appleLinkCommit(owner.id()));

        assertThat(race.first().outcome()).isEqualTo(EmailOutcome.ADOPTED);
        assertThat(adopt(owner.id(), SocialProvider.APPLE).outcome()).isEqualTo(EmailOutcome.ADOPTED);
        assertManagedBy(owner.id(), race.second(), SocialProvider.APPLE, owner.own());
        verifyChangeMailTo(owner.gmail());
    }

    @Test
    @DisplayName("the Apple link commits before Google adopts: Google is outranked")
    void should_logOutranked_when_appleLinkCommitsBeforeGoogleAdopts(CapturedOutput output) throws Exception {
        Owner owner = owner();

        var race = queued(owner.id(), appleLinkCommit(owner.id()), () -> adopt(owner.id(), SocialProvider.GOOGLE));

        assertThat(race.second().outcome()).isEqualTo(EmailOutcome.UNCHANGED);
        assertThat(output).contains("reason=OUTRANKED");
        assertThat(user(owner.id())).containsEntry("email", owner.own()).containsEntry("email_source", null);
        verify(emailNotificationService, never()).sendContactChangedEmail(any(), eq(ContactChangeKind.EMAIL), any());

        assertThat(adopt(owner.id(), SocialProvider.APPLE).outcome()).isEqualTo(EmailOutcome.ADOPTED);
        assertManagedBy(owner.id(), race.first(), SocialProvider.APPLE, owner.own());
        verifyChangeMailTo(owner.own());
    }

    @Test
    @DisplayName("another account takes Y while the adopter writes it: UNCHANGED (RACE), no address in any log")
    void should_reportRace_when_anotherAccountClaimsTheAddress(CapturedOutput output) throws Exception {
        Owner owner = owner();
        UUID other = seedAccount("CLIENT", null, false, newPhone(), FIXTURE_PASSWORD);

        CompletableFuture<ProviderEmailAdopter.Adoption> adoption;
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (PreparedStatement update = holder.prepareStatement("UPDATE users SET email = ? WHERE id = ?")) {
                update.setString(1, owner.gmail());
                update.setObject(2, other);
                update.executeUpdate();
            }
            adoption = CompletableFuture.supplyAsync(() -> adopt(owner.id(), SocialProvider.GOOGLE));
            await().atMost(Duration.ofSeconds(3)).until(() -> jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM pg_locks WHERE NOT granted", Integer.class) > 0);
            holder.commit();
        }

        assertThat(adoption.get(10, TimeUnit.SECONDS).outcome()).isEqualTo(EmailOutcome.UNCHANGED);
        assertThat(user(owner.id())).containsEntry("email", owner.own()).containsEntry("email_source", null);
        assertThat(output).contains("reason=RACE").doesNotContain(owner.gmail()).doesNotContain(owner.own());
    }
}
