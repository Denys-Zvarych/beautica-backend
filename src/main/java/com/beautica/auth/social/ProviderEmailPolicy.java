package com.beautica.auth.social;

import com.beautica.user.User;
import com.beautica.user.UserRepository;
import com.beautica.user.email.EmailNormaliser;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * B689 (D19, UD4) — which linked identity's email should be the notifications email: the most recently linked one that
 * qualifies ({@code GOOGLE} on a tie). Call only under the {@code users} row lock.
 */
@Component
public class ProviderEmailPolicy {

    /** Width of {@code users.email}. */
    static final int MAX_EMAIL_LENGTH = 255;

    private static final Comparator<UserIdentity> MOST_RECENT_FIRST = Comparator
            .comparing(UserIdentity::getCreatedAt, Comparator.reverseOrder())
            .thenComparing(identity -> identity.getProvider() == SocialProvider.GOOGLE ? 0 : 1);

    private final UserIdentityRepository identityRepository;
    private final UserRepository userRepository;
    private final SocialProviderGate gate;

    public ProviderEmailPolicy(UserIdentityRepository identityRepository, UserRepository userRepository,
                               SocialProviderGate gate) {
        this.identityRepository = identityRepository;
        this.userRepository = userRepository;
        this.gate = gate;
    }

    /** Why a provider is not the winner. */
    public enum Rejection {
        FLAG_OFF, BLOCKED, NOT_ELIGIBLE, TOO_LONG, TAKEN, OUTRANKED
    }

    /**
     * @param provider   the winning provider, or {@code null} when none qualifies
     * @param email      the winner's normalised address, or {@code null}
     * @param rejections why each other linked provider did not win
     */
    public record Selection(SocialProvider provider, String email, Map<SocialProvider, Rejection> rejections) {

        public boolean isEmpty() {
            return provider == null;
        }

        /** A provider with no identity is {@link Rejection#NOT_ELIGIBLE}. */
        public Rejection rejectionOf(SocialProvider candidate) {
            return rejections.getOrDefault(candidate, Rejection.NOT_ELIGIBLE);
        }

        /** Never the address. */
        @Override
        public String toString() {
            return "Selection[provider=" + provider + ", rejections=" + rejections + "]";
        }
    }

    public Selection winner(User lockedUser) {
        List<UserIdentity> identities = identityRepository.findAllByUserId(lockedUser.getId()).stream()
                .sorted(MOST_RECENT_FIRST)
                .toList();
        SocialProvider winner = null;
        String email = null;
        Map<SocialProvider, Rejection> rejections = new EnumMap<>(SocialProvider.class);
        for (UserIdentity identity : identities) {
            Rejection rejection = rejectionOf(identity, lockedUser);
            if (rejection == null && winner == null) {
                winner = identity.getProvider();
                email = EmailNormaliser.normalise(identity.getEmail());
            } else {
                rejections.put(identity.getProvider(), rejection == null ? Rejection.OUTRANKED : rejection);
            }
        }
        return new Selection(winner, email, rejections);
    }

    private Rejection rejectionOf(UserIdentity identity, User user) {
        if (!gate.isEmailAdoptionEnabled(identity.getProvider())) {
            return Rejection.FLAG_OFF;
        }
        if (identity.isEmailAdoptionBlocked()) {
            return Rejection.BLOCKED;
        }
        if (!ProviderEmailAuthority.isAdoptable(identity)) {
            return Rejection.NOT_ELIGIBLE;
        }
        // SEC5-L1: Apple only with a verified phone — the SMS fallback a relay break needs.
        if (identity.getProvider() == SocialProvider.APPLE && !user.isPhoneVerified()) {
            return Rejection.NOT_ELIGIBLE;
        }
        String email = EmailNormaliser.normalise(identity.getEmail());
        if (email.length() > MAX_EMAIL_LENGTH) {
            return Rejection.TOO_LONG;
        }
        return userRepository.existsByEmailOnOtherUser(email, user.getId()) ? Rejection.TAKEN : null;
    }
}
