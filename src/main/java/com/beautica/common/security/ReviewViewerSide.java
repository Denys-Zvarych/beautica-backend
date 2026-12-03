package com.beautica.common.security;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.UUID;

/**
 * B590 (SRCH-34/35) — which side of the review wall the current viewer is on: anonymous or unflagged = real,
 * flagged = review. Resolved from the optional authentication of the current thread (no principal → real, so an async
 * or job thread without a security context is always real side) and the in-memory {@link ReviewAccountRegistry}: no
 * statement is ever run. Also the SpEL bean ({@code @reviewViewerSide}) that puts the side into the search cache keys.
 */
@Component("reviewViewerSide")
public class ReviewViewerSide {

    private final ReviewAccountRegistry registry;

    public ReviewViewerSide(ReviewAccountRegistry registry) {
        this.registry = registry;
    }

    /** {@code true} when the current thread's viewer is a review account. */
    public boolean reviewViewer() {
        return reviewViewer(SecurityContextHolder.getContext().getAuthentication());
    }

    public boolean reviewViewer(Authentication authentication) {
        if (authentication == null) {
            return false;
        }
        return registry.isReviewAccount(AuthenticationUtils.userIdOrNull(authentication));
    }

    /** In-memory review-provider master ids, bound into the discovery side predicate (no statement). */
    public Set<UUID> reviewMasterIds() {
        return registry.reviewMasterIds();
    }

    /**
     * {@code true} when the master is on the OTHER side of the review wall from the current viewer — the provider must
     * answer like an unknown id. Memory-only; {@code false} for everyone while nothing is flagged.
     */
    public boolean hidesMaster(UUID masterId) {
        return reviewViewer() != registry.isReviewMaster(masterId);
    }
}
