package com.beautica.auth.social;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * B671 — data access for {@link UserIdentity}. Unscoped: callers own the authorisation (a user may only list or
 * unlink their own identities). Entity has no associations, so no graph is needed; per-user lists are at most one
 * row per provider (2).
 */
public interface UserIdentityRepository extends JpaRepository<UserIdentity, UUID> {

    Optional<UserIdentity> findByProviderAndSubject(SocialProvider provider, String subject);

    List<UserIdentity> findAllByUserId(UUID userId);

    long countByUserId(UUID userId);

    /** B673 — the caller's identity of {@code provider} (at most one: {@code ux_user_identity_user_provider}). */
    Optional<UserIdentity> findByUserIdAndProvider(UUID userId, SocialProvider provider);

    /** B673 (D9) — the linked identities of the recipients of a page of feed rows; at most 2 per user. */
    List<UserIdentity> findAllByUserIdIn(java.util.Collection<UUID> userIds);

    /** B674 (ruling M1) — the revocation job's grant-in-use check. */
    boolean existsByProviderAndSubject(SocialProvider provider, String subject);

    /** B672 (D16) — the account already has an identity of {@code provider} (fast path before the unique index). */
    boolean existsByUserIdAndProvider(UUID userId, SocialProvider provider);
}
