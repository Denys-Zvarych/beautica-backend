package com.beautica.auth.social;

import com.beautica.auth.social.dto.EmailOutcome;
import com.beautica.common.cache.UserProfileCacheEvictor;
import com.beautica.user.PasswordResetTicketRepository;
import com.beautica.user.User;
import com.beautica.user.UserRepository;
import com.beautica.user.security.ContactChangeNotifier;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

/**
 * B689 — the Google / Apple email as the account's notifications email.
 *
 * <p>{@link #adopt} (D3) runs at the link moments, in its own transaction AFTER the caller's commit: the account and
 * the link never fail because of the email. {@link #reconcileInTx} (D18) runs inside the transaction that removes or
 * changes an identity, so {@code users.email_source} never points at a provider that left.
 *
 * <p>Logs and metrics carry enum values only, never an address or a user id.
 */
@Component
public class ProviderEmailAdopter {

    private static final Logger log = LoggerFactory.getLogger(ProviderEmailAdopter.class);
    /** Postgres default name of {@code users.email UNIQUE} (V1). */
    private static final String USERS_EMAIL_UNIQUE = "users_email_key";
    private static final String METRIC = "provider_email.adoption";

    /** The link moment. */
    public enum Mode {
        SIGNUP, INVITE, LINK_LOGIN, SETTINGS_LINK;

        /** A new account gets no notice for a first email (AUTH-117). */
        private boolean noticesFirstEmail() {
            return this == LINK_LOGIN || this == SETTINGS_LINK;
        }
    }

    /** What removed or changed an identity. */
    public enum Trigger {
        UNLINK, APPLE_REVOKED, APPLE_RELAY_DISABLED, APPLE_RELAY_ENABLED
    }

    enum Reason {
        GONE, FLAG_OFF, HAS_UNCONFIRMED, NOT_ELIGIBLE, BLOCKED, TOO_LONG, TAKEN, OUTRANKED, SAME, ADDED, CLAIMED,
        REPLACED, RACE, ERROR
    }

    /**
     * @param outcome whether the email is now managed by the linked provider
     * @param email   the adopted address when {@code ADOPTED}, else {@code null}
     */
    public record Adoption(EmailOutcome outcome, String email) {

        public boolean adopted() {
            return outcome == EmailOutcome.ADOPTED;
        }

        /** Never the address. */
        @Override
        public String toString() {
            return "Adoption[outcome=" + outcome + "]";
        }
    }

    private record Result(SocialProvider provider, Reason reason, String email) {

        private static Result unchanged(SocialProvider provider, Reason reason) {
            return new Result(provider, reason, null);
        }

        private Adoption toAdoption() {
            return new Adoption(email == null ? EmailOutcome.UNCHANGED : EmailOutcome.ADOPTED, email);
        }
    }

    private final UserRepository userRepository;
    private final UserIdentityRepository identityRepository;
    private final PasswordResetTicketRepository passwordResetTicketRepository;
    private final ProviderEmailPolicy policy;
    private final SocialProviderGate gate;
    private final ContactChangeNotifier contactChangeNotifier;
    private final UserProfileCacheEvictor userProfileCacheEvictor;
    private final MeterRegistry meterRegistry;
    private final TransactionTemplate tx;

    public ProviderEmailAdopter(UserRepository userRepository, UserIdentityRepository identityRepository,
                                ProviderEmailPolicy policy, SocialProviderGate gate,
                                ContactChangeNotifier contactChangeNotifier,
                                UserProfileCacheEvictor userProfileCacheEvictor, MeterRegistry meterRegistry,
                                PlatformTransactionManager txManager,
                                PasswordResetTicketRepository passwordResetTicketRepository) {
        this.passwordResetTicketRepository = passwordResetTicketRepository;
        this.userRepository = userRepository;
        this.identityRepository = identityRepository;
        this.policy = policy;
        this.gate = gate;
        this.contactChangeNotifier = contactChangeNotifier;
        this.userProfileCacheEvictor = userProfileCacheEvictor;
        this.meterRegistry = meterRegistry;
        this.tx = new TransactionTemplate(txManager);
    }

    /**
     * Makes {@code linked}'s email the notifications email when D1 / D19 allow it. Never fails the caller, except when
     * called inside a transaction.
     *
     * @throws IllegalTransactionStateException when a transaction is active
     */
    public Adoption adopt(UUID userId, SocialProvider linked, Mode mode) {
        requireNoTransaction();
        return run(mode, linked, user -> adoptLocked(user, linked, mode), userId);
    }

    /** As {@link #adopt} for a just-created account (sign-up, invite accept), whose only identity is the new one. */
    public Adoption adoptNewAccount(UUID userId, Mode mode) {
        requireNoTransaction();
        return run(mode, null, user -> identityRepository.findAllByUserId(user.getId()).stream()
                .findFirst()
                .map(identity -> adoptLocked(user, identity.getProvider(), mode))
                .orElseGet(() -> Result.unchanged(null, Reason.NOT_ELIGIBLE)), userId);
    }

    /**
     * D18 — re-applies D19 after an identity was removed or changed: switches to the other provider, or releases the
     * email back to the user's own (or none).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void reconcileInTx(User lockedUser, Trigger trigger) {
        String previous = lockedUser.getEmail();
        if (previous != null && !lockedUser.isEmailVerified()) {
            return;
        }
        ProviderEmailPolicy.Selection selection = policy.winner(lockedUser);
        if (!selection.isEmpty()) {
            switchTo(lockedUser, selection, previous, trigger);
        } else if (lockedUser.getEmailSource() != null) {
            release(lockedUser, previous, trigger);
        }
    }

    private static void requireNoTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalTransactionStateException("adopt runs after the caller's commit");
        }
    }

    /** One transaction under the users row lock; every failure is swallowed, the email stays. */
    private Adoption run(Mode mode, SocialProvider linked, Function<User, Result> step, UUID userId) {
        Result result;
        try {
            // D3 step 0a: with the flag off, no transaction and no row lock.
            result = isAdoptionOff(linked)
                    ? Result.unchanged(linked, Reason.FLAG_OFF)
                    : tx.execute(status -> userRepository.findByIdForUpdate(userId)
                            .map(step)
                            .orElseGet(() -> Result.unchanged(linked, Reason.GONE)));
        } catch (DataIntegrityViolationException e) {
            result = isEmailTaken(e) ? Result.unchanged(linked, Reason.RACE) : failed(linked, e);
        } catch (RuntimeException e) {
            result = failed(linked, e);
        }
        record(mode, result);
        return result.toAdoption();
    }

    /** {@code linked == null} (a new account, provider not read yet): off only when every provider is off. */
    private boolean isAdoptionOff(SocialProvider linked) {
        return linked == null
                ? Arrays.stream(SocialProvider.values()).noneMatch(gate::isEmailAdoptionEnabled)
                : !gate.isEmailAdoptionEnabled(linked);
    }

    private Result adoptLocked(User user, SocialProvider linked, Mode mode) {
        if (!gate.isEmailAdoptionEnabled(linked)) {
            return Result.unchanged(linked, Reason.FLAG_OFF);
        }
        String previous = user.getEmail();
        if (previous != null && !user.isEmailVerified()) {
            return Result.unchanged(linked, Reason.HAS_UNCONFIRMED);
        }
        ProviderEmailPolicy.Selection selection = policy.winner(user);
        if (selection.provider() != linked) {
            return Result.unchanged(linked, Reason.valueOf(selection.rejectionOf(linked).name()));
        }
        String next = selection.email();
        if (next.equals(previous) && user.getEmailSource() == linked) {
            return Result.unchanged(linked, Reason.SAME);
        }
        write(user, linked, previous, next);
        if (!next.equals(previous) && (previous != null || mode.noticesFirstEmail())) {
            contactChangeNotifier.emailChanged(user.getId(), previous, next);
        }
        userProfileCacheEvictor.evictAfterCommit(user.getId());
        return new Result(linked, addedOrReplaced(previous, next), next);
    }

    private static Reason addedOrReplaced(String previous, String next) {
        if (previous == null) {
            return Reason.ADDED;
        }
        return previous.equals(next) ? Reason.CLAIMED : Reason.REPLACED;
    }

    private void switchTo(User user, ProviderEmailPolicy.Selection selection, String previous, Trigger trigger) {
        String next = selection.email();
        if (user.getEmailSource() == selection.provider() && next.equals(previous)) {
            return;
        }
        write(user, selection.provider(), previous, next);
        if (!next.equals(previous)) {
            contactChangeNotifier.emailChanged(user.getId(), previous, next);
        }
        userProfileCacheEvictor.evictAfterCommit(user.getId());
        log.info("provider_email_reconcile trigger={} result=SWITCHED provider={}", trigger, selection.provider());
    }

    private void release(User user, String previous, Trigger trigger) {
        String parked = user.getManualEmail();
        String next = parked != null && !userRepository.existsByEmailOnOtherUser(parked, user.getId())
                ? parked : null;
        user.releaseProviderEmail(next);
        userRepository.saveAndFlush(user);
        voidResetTickets(user, previous, next);
        if (next == null) {
            contactChangeNotifier.emailRemoved(user.getId(), previous);
        } else if (!Objects.equals(next, previous)) {
            contactChangeNotifier.emailChanged(user.getId(), previous, next);
        }
        userProfileCacheEvictor.evictAfterCommit(user.getId());
        log.info("provider_email_reconcile trigger={} result={}", trigger, next == null ? "REMOVED" : "RESTORED");
    }

    private void write(User user, SocialProvider provider, String previous, String email) {
        user.takeOverEmail(provider, email);
        userRepository.saveAndFlush(user);
        voidResetTickets(user, previous, email);
    }

    /** D22: a ticket obtained through the old mailbox dies with it (users row locked first). */
    private void voidResetTickets(User user, String previous, String next) {
        if (!Objects.equals(previous, next)) {
            passwordResetTicketRepository.markAllUsedByUserId(user.getId());
        }
    }

    private static boolean isEmailTaken(DataIntegrityViolationException e) {
        return Objects.toString(e.getMostSpecificCause().getMessage()).contains(USERS_EMAIL_UNIQUE);
    }

    private static Result failed(SocialProvider linked, RuntimeException e) {
        // Class name only: the message may carry the address.
        log.warn("provider_email_adopt_failed reason={}", e.getClass().getSimpleName());
        return Result.unchanged(linked, Reason.ERROR);
    }

    private void record(Mode mode, Result result) {
        try {
            String provider = result.provider() == null ? "NONE" : result.provider().name();
            String outcome = result.toAdoption().outcome().name();
            log.info("provider_email_adoption mode={} provider={} outcome={} reason={}",
                    mode, provider, outcome, result.reason());
            meterRegistry.counter(METRIC, "mode", mode.name(), "provider", provider, "outcome", outcome,
                    "reason", result.reason().name()).increment();
        } catch (RuntimeException e) {
            log.warn("provider_email_adopt_failed reason={}", e.getClass().getSimpleName());
        }
    }
}
