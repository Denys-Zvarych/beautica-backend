package com.beautica.auth.social;

import com.beautica.auth.social.dto.EmailOutcome;
import com.beautica.common.cache.UserProfileCacheEvictor;
import com.beautica.notification.service.ContactChangeKind;
import com.beautica.user.security.ContactChangeNotifier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

@ExtendWith(OutputCaptureExtension.class)
@DisplayName("ProviderEmailAdopter — the provider email becomes the notifications email (B689 D3)")
class ProviderEmailAdopterIT extends AbstractIdentityIT {

    private static final String RELAY = "relay-%s@privaterelay.appleid.com";

    @MockitoSpyBean
    private SocialProviderGate gate;
    @MockitoSpyBean
    private UserProfileCacheEvictor evictor;
    @MockitoSpyBean
    private ContactChangeNotifier notifier;

    @Autowired
    private ProviderEmailAdopter adopter;
    @Autowired
    private PlatformTransactionManager transactionManager;

    private static String eligible(SocialProvider provider) {
        String id = UUID.randomUUID().toString();
        return provider == SocialProvider.GOOGLE ? "y-" + id + "@gmail.com" : RELAY.formatted(id);
    }

    private void seedIdentity(UUID userId, SocialProvider provider, String email) {
        if (provider == SocialProvider.GOOGLE) {
            linkIdentity(userId, "g-" + UUID.randomUUID(), email, clock.instant());
        } else {
            linkAppleIdentity(userId, "a-" + UUID.randomUUID(), email, false, clock.instant());
        }
    }

    private UUID account(String email, boolean confirmed) {
        return seedAccount("CLIENT", email, confirmed, newPhone(), FIXTURE_PASSWORD);
    }

    private Map<String, Object> user(UUID id) {
        return jdbcTemplate.queryForMap(
                "SELECT email, email_verified, email_source, manual_email FROM users WHERE id = ?", id);
    }

    private int feedRows(UUID id) {
        return count("SELECT count(*) FROM in_app_notification WHERE recipient_user_id = ? "
                + "AND type = 'SECURITY_EMAIL_CHANGED'", id);
    }

    private EmailOutcome adopt(UUID id, SocialProvider provider) {
        return adopter.adopt(id, provider, ProviderEmailAdopter.Mode.SETTINGS_LINK).outcome();
    }

    @ParameterizedTest
    @DisplayName("an account without an email gets the provider's, with one feed row")
    @EnumSource(SocialProvider.class)
    void should_add_when_noEmail(SocialProvider provider) {
        UUID id = account(null, false);
        String email = eligible(provider);
        seedIdentity(id, provider, email);

        EmailOutcome outcome = adopt(id, provider);

        assertThat(outcome).isEqualTo(EmailOutcome.ADOPTED);
        assertThat(user(id)).containsEntry("email", email).containsEntry("email_verified", true)
                .containsEntry("email_source", provider.name()).containsEntry("manual_email", null);
        assertThat(feedRows(id)).isOne();
    }

    @ParameterizedTest
    @DisplayName("another confirmed email is replaced and parked")
    @EnumSource(SocialProvider.class)
    void should_replaceAndParkOwnEmail_when_otherConfirmedEmail(SocialProvider provider) {
        String own = newEmail();
        UUID id = account(own, true);
        String email = eligible(provider);
        seedIdentity(id, provider, email);

        assertThat(adopt(id, provider)).isEqualTo(EmailOutcome.ADOPTED);

        assertThat(user(id)).containsEntry("email", email).containsEntry("manual_email", own);
        verify(emailNotificationService, timeout(MAIL_WAIT_MS))
                .sendContactChangedEmail(eq(own), eq(ContactChangeKind.EMAIL), any());
        verify(emailNotificationService, never()).sendContactChangedEmail(eq(email), any(), any());
    }

    @ParameterizedTest
    @DisplayName("an own email equal to the provider's is claimed without a notice")
    @EnumSource(SocialProvider.class)
    void should_claimWithoutNotice_when_ownEmailEqualsProviders(SocialProvider provider) {
        String email = eligible(provider);
        UUID id = account(email, true);
        seedIdentity(id, provider, email);

        assertThat(adopt(id, provider)).isEqualTo(EmailOutcome.ADOPTED);

        assertThat(user(id)).containsEntry("email_source", provider.name()).containsEntry("manual_email", email);
        assertThat(feedRows(id)).isZero();
        verify(emailNotificationService, never()).sendContactChangedEmail(any(), any(), any());
        assertThat(adopt(id, provider)).as("idempotent").isEqualTo(EmailOutcome.UNCHANGED);
    }

    @ParameterizedTest
    @DisplayName("a legacy unconfirmed email is kept")
    @EnumSource(SocialProvider.class)
    void should_keepLegacyUnconfirmedEmail(SocialProvider provider) {
        String legacy = newEmail();
        UUID id = account(legacy, false);
        seedIdentity(id, provider, eligible(provider));

        assertThat(adopt(id, provider)).isEqualTo(EmailOutcome.UNCHANGED);

        assertThat(user(id)).containsEntry("email", legacy).containsEntry("email_source", null);
    }

    @ParameterizedTest
    @DisplayName("a provider email that does not qualify leaves the own email")
    @EnumSource(SocialProvider.class)
    void should_keepOwnEmail_when_providerEmailNotEligible(SocialProvider provider) {
        String own = newEmail();
        UUID id = account(own, true);
        seedIdentity(id, provider, "real-" + UUID.randomUUID() + "@salon.ua");

        assertThat(adopt(id, provider)).isEqualTo(EmailOutcome.UNCHANGED);

        assertThat(user(id)).containsEntry("email", own).containsEntry("email_source", null);
    }

    @Test
    @DisplayName("a blocked identity changes nothing")
    void should_stayUnchanged_when_identityBlocked(CapturedOutput output) {
        UUID id = account(null, false);
        seedIdentity(id, SocialProvider.GOOGLE, eligible(SocialProvider.GOOGLE));
        jdbcTemplate.update("UPDATE user_identity SET email_adoption_blocked = true WHERE user_id = ?", id);

        assertThat(adopt(id, SocialProvider.GOOGLE)).isEqualTo(EmailOutcome.UNCHANGED);

        assertThat(output).contains("reason=BLOCKED");
    }

    @Test
    @DisplayName("QA4-M2: another provider's qualifying address is never written for a non-qualifying linked one")
    void should_notWriteOtherProvidersEmail_when_linkedDoesNotQualify() {
        String own = newEmail();
        UUID id = account(own, true);
        seedIdentity(id, SocialProvider.APPLE, "real@icloud.com");
        linkIdentity(id, "g-" + UUID.randomUUID(), eligible(SocialProvider.GOOGLE), clock.instant().plusSeconds(1));

        assertThat(adopt(id, SocialProvider.APPLE)).isEqualTo(EmailOutcome.UNCHANGED);

        assertThat(user(id)).containsEntry("email", own).containsEntry("email_source", null);
    }

    @Test
    @DisplayName("Apple alone without a verified phone adopts nothing")
    void should_gateAppleOnly_when_noVerifiedPhone() {
        String own = newEmail();
        UUID appleUser = seedAccount("CLIENT", own, true, null, FIXTURE_PASSWORD);
        seedIdentity(appleUser, SocialProvider.APPLE, eligible(SocialProvider.APPLE));
        UUID googleUser = seedAccount("CLIENT", newEmail(), true, null, FIXTURE_PASSWORD);
        seedIdentity(googleUser, SocialProvider.GOOGLE, eligible(SocialProvider.GOOGLE));

        assertThat(adopt(appleUser, SocialProvider.APPLE)).isEqualTo(EmailOutcome.UNCHANGED);
        assertThat(adopt(googleUser, SocialProvider.GOOGLE)).isEqualTo(EmailOutcome.ADOPTED);
        assertThat(user(appleUser)).containsEntry("email", own);
    }

    @Test
    @DisplayName("the parked own email survives when the other provider takes over")
    void should_keepParkedEmail_when_otherProviderTakesOver() {
        String own = newEmail();
        UUID id = account(own, true);
        seedIdentity(id, SocialProvider.GOOGLE, eligible(SocialProvider.GOOGLE));
        adopt(id, SocialProvider.GOOGLE);
        clock.advance(java.time.Duration.ofSeconds(1));
        String relay = eligible(SocialProvider.APPLE);
        seedIdentity(id, SocialProvider.APPLE, relay);

        assertThat(adopt(id, SocialProvider.APPLE)).isEqualTo(EmailOutcome.ADOPTED);

        assertThat(user(id)).containsEntry("email", relay).containsEntry("manual_email", own);
    }

    @Test
    @DisplayName("an address held in another case is reported taken")
    void should_reportTaken_when_addressHeldInAnotherCase(CapturedOutput output) {
        String address = eligible(SocialProvider.GOOGLE);
        account(address, false);
        UUID id = account(null, false);
        seedIdentity(id, SocialProvider.GOOGLE, address.toUpperCase(java.util.Locale.ROOT));

        assertThat(adopt(id, SocialProvider.GOOGLE)).isEqualTo(EmailOutcome.UNCHANGED);

        assertThat(output).contains("reason=TAKEN");
    }

    @ParameterizedTest
    @DisplayName("an address is adopted up to 255 characters, not beyond")
    @org.junit.jupiter.params.provider.ValueSource(ints = {255, 256})
    void should_adoptUpTo255Characters(int length) {
        UUID id = account(null, false);
        seedIdentity(id, SocialProvider.GOOGLE, "a".repeat(length - "@gmail.com".length()) + "@gmail.com");

        assertThat(adopt(id, SocialProvider.GOOGLE))
                .isEqualTo(length == 255 ? EmailOutcome.ADOPTED : EmailOutcome.UNCHANGED);
    }

    @ParameterizedTest
    @DisplayName("with the adoption flag off nothing changes")
    @EnumSource(SocialProvider.class)
    void should_stayUnchanged_when_flagOff(SocialProvider provider) {
        doReturn(false).when(gate).isEmailAdoptionEnabled(provider);
        UUID id = account(null, false);
        seedIdentity(id, provider, eligible(provider));

        assertThat(adopt(id, provider)).isEqualTo(EmailOutcome.UNCHANGED);

        assertThat(user(id)).containsEntry("email", null);
    }

    @Autowired
    private com.beautica.user.UserRepository lockRepository;

    /** Runs {@code call} on another thread while this one holds the users row; a lock wait would time the get out. */
    private EmailOutcome whileRowLocked(UUID id, java.util.function.Supplier<ProviderEmailAdopter.Adoption> call) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            lockRepository.findByIdForUpdate(id).orElseThrow();
            try {
                return java.util.concurrent.CompletableFuture.supplyAsync(call)
                        .get(2, java.util.concurrent.TimeUnit.SECONDS).outcome();
            } catch (InterruptedException | java.util.concurrent.ExecutionException
                     | java.util.concurrent.TimeoutException e) {
                throw new AssertionError("adopter waited on the users row lock", e);
            }
        });
    }

    @Test
    @DisplayName("a flag that is off answers without taking the users row lock")
    void should_answerFlagOffWithoutRowLock_when_linkedProviderOff(CapturedOutput output) {
        doReturn(false).when(gate).isEmailAdoptionEnabled(SocialProvider.GOOGLE);
        UUID id = account(null, false);
        seedIdentity(id, SocialProvider.GOOGLE, eligible(SocialProvider.GOOGLE));

        EmailOutcome outcome = whileRowLocked(id,
                () -> adopter.adopt(id, SocialProvider.GOOGLE, ProviderEmailAdopter.Mode.SETTINGS_LINK));

        assertThat(outcome).isEqualTo(EmailOutcome.UNCHANGED);
        assertThat(output).contains("reason=FLAG_OFF");
    }

    @Test
    @DisplayName("a new account with every flag off answers without taking the users row lock")
    void should_answerFlagOffWithoutRowLock_when_everyProviderOffForNewAccount(CapturedOutput output) {
        doReturn(false).when(gate).isEmailAdoptionEnabled(any());
        UUID id = account(null, false);

        EmailOutcome outcome = whileRowLocked(id,
                () -> adopter.adoptNewAccount(id, ProviderEmailAdopter.Mode.SIGNUP));

        assertThat(outcome).isEqualTo(EmailOutcome.UNCHANGED);
        assertThat(output).contains("provider=NONE outcome=UNCHANGED reason=FLAG_OFF");
    }

    @Test
    @DisplayName("a new account whose own provider is off answers flag off")
    void should_answerFlagOff_when_onlyTheNewAccountsProviderIsOff(CapturedOutput output) {
        doReturn(true).when(gate).isEmailAdoptionEnabled(SocialProvider.APPLE);
        doReturn(false).when(gate).isEmailAdoptionEnabled(SocialProvider.GOOGLE);
        UUID id = account(null, false);
        seedIdentity(id, SocialProvider.GOOGLE, eligible(SocialProvider.GOOGLE));

        assertThat(adopter.adoptNewAccount(id, ProviderEmailAdopter.Mode.SIGNUP).outcome())
                .isEqualTo(EmailOutcome.UNCHANGED);

        assertThat(output).contains("provider=GOOGLE outcome=UNCHANGED reason=FLAG_OFF");
        assertThat(user(id)).containsEntry("email", null);
    }

    @Test
    @DisplayName("calling the adopter inside a transaction throws")
    void should_throw_when_calledInsideATransaction() {
        UUID id = account(null, false);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        assertThatThrownBy(() -> tx.execute(status -> adopt(id, SocialProvider.GOOGLE)))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    @DisplayName("a failing cache evictor rolls the adoption back")
    void should_keepEmail_when_evictorThrows() {
        doThrow(new IllegalStateException("boom")).when(evictor).evictAfterCommit(any());
        String own = newEmail();
        UUID id = account(own, true);
        seedIdentity(id, SocialProvider.GOOGLE, eligible(SocialProvider.GOOGLE));

        assertThat(adopt(id, SocialProvider.GOOGLE)).isEqualTo(EmailOutcome.UNCHANGED);

        assertThat(user(id)).containsEntry("email", own).containsEntry("email_source", null);
    }

    @Test
    @DisplayName("a failing notifier rolls the adoption back and logs no address")
    void should_keepEmail_when_notifierThrows(CapturedOutput output) {
        // Stub the target: stubbing through the MANDATORY proxy would itself need a transaction.
        ContactChangeNotifier target = AopTestUtils.getUltimateTargetObject(notifier);
        doThrow(new IllegalStateException("boom")).when(target).emailChanged(any(), any(), any());
        String own = newEmail();
        UUID id = account(own, true);
        seedIdentity(id, SocialProvider.GOOGLE, eligible(SocialProvider.GOOGLE));

        assertThat(adopt(id, SocialProvider.GOOGLE)).isEqualTo(EmailOutcome.UNCHANGED);

        assertThat(user(id)).containsEntry("email", own);
        assertThat(output).contains("reason=ERROR").doesNotContain(own);
    }

    @Test
    @DisplayName("a deleted account is reported gone")
    void should_reportGone_when_accountDeleted(CapturedOutput output) {
        assertThat(adopt(UUID.randomUUID(), SocialProvider.GOOGLE)).isEqualTo(EmailOutcome.UNCHANGED);

        assertThat(output).contains("reason=GONE");
    }

    @Test
    @DisplayName("a replacement logs no address")
    void should_logNoAddress_when_replaced(CapturedOutput output) {
        String own = newEmail();
        UUID id = account(own, true);
        String email = eligible(SocialProvider.GOOGLE);
        seedIdentity(id, SocialProvider.GOOGLE, email);

        adopt(id, SocialProvider.GOOGLE);

        assertThat(output).contains("reason=REPLACED").doesNotContain(own).doesNotContain(email);
    }

    @Test
    @DisplayName("invite mode mails the previous address when it replaces one")
    void should_noticePreviousAddress_when_inviteModeReplaces() {
        String own = newEmail();
        UUID id = account(own, true);
        seedIdentity(id, SocialProvider.GOOGLE, eligible(SocialProvider.GOOGLE));

        adopter.adopt(id, SocialProvider.GOOGLE, ProviderEmailAdopter.Mode.INVITE);

        verify(emailNotificationService, timeout(MAIL_WAIT_MS))
                .sendContactChangedEmail(eq(own), eq(ContactChangeKind.EMAIL), any());
    }
}
