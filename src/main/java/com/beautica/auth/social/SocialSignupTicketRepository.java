package com.beautica.auth.social;

import com.beautica.common.repository.TransactionLockTimeout;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** B671 — data access for {@link SocialSignupTicket}; mirrors {@code RegistrationTicketRepository}. */
public interface SocialSignupTicketRepository
        extends JpaRepository<SocialSignupTicket, UUID>, TransactionLockTimeout {

    /** {@code SELECT … FOR UPDATE}: two concurrent redeems cannot both pass the used-check. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM SocialSignupTicket t WHERE t.tokenHash = :tokenHash")
    Optional<SocialSignupTicket> findByTokenHashForUpdateNoLockTimeout(@Param("tokenHash") String tokenHash);

    /** {@link #findByTokenHashForUpdateNoLockTimeout} bounded by the transaction-local 3s {@code lock_timeout}. */
    default Optional<SocialSignupTicket> findByTokenHashForUpdate(String tokenHash) {
        applyTransactionLockTimeout();
        return findByTokenHashForUpdateNoLockTimeout(tokenHash);
    }

    /** Id + encrypted Apple token only (no full entity). */
    interface AppleTokenRow {
        UUID getId();

        String getSubject();

        byte[] getToken();

        String getClientId();
    }

    /** Cleanup: expired, UNCONSUMED tickets (N1: a consumed ticket's token was copied to the identity and is live) that still hold an Apple refresh token (handed to the B674 revocation hook), paged. */
    @Query("""
            SELECT t.id AS id, t.subject AS subject, t.appleRefreshTokenEnc AS token,
                   t.appleClientId AS clientId FROM SocialSignupTicket t
            WHERE t.expiresAt < :cutoff AND t.appleRefreshTokenEnc IS NOT NULL AND t.consumedAt IS NULL
            ORDER BY t.id
            """)
    Slice<AppleTokenRow> findExpiredWithAppleToken(@Param("cutoff") Instant cutoff, Pageable pageable);

    /** B674 (ruling M1) — an unconsumed, unexpired ticket of {@code (provider, subject)} exists: its token is still redeemable. */
    @Query("""
            SELECT COUNT(t) > 0 FROM SocialSignupTicket t
            WHERE t.provider = :provider AND t.subject = :subject AND t.consumedAt IS NULL AND t.expiresAt > :now
            """)
    boolean existsRedeemableBySubject(@Param("provider") SocialProvider provider, @Param("subject") String subject,
                                      @Param("now") Instant now);

    /** Cleanup: hard-deletes tickets that expired before {@code cutoff}; rides the expires_at index. */
    @Modifying
    @Query("DELETE FROM SocialSignupTicket t WHERE t.expiresAt < :cutoff")
    int deleteByExpiresAtBefore(@Param("cutoff") Instant cutoff);
}
