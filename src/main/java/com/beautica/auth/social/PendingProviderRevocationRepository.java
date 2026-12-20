package com.beautica.auth.social;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** B674 (D7) — data access for the revocation queue. */
public interface PendingProviderRevocationRepository extends JpaRepository<PendingProviderRevocation, UUID> {

    /**
     * Claims up to {@code limit} due rows: {@code FOR UPDATE SKIP LOCKED}, so two job instances never take the same row.
     * Entity-only, no associations.
     */
    @Query(value = """
            SELECT id, provider, client_id, token_enc, subject_enc, token_type_hint, attempts, next_attempt_at, created_at
            FROM pending_provider_revocation
            WHERE next_attempt_at <= :now
            ORDER BY next_attempt_at
            LIMIT :limit
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<PendingProviderRevocation> claimDue(@Param("now") Instant now, @Param("limit") int limit);
}
