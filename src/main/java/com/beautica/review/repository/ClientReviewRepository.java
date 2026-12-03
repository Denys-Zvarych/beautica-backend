package com.beautica.review.repository;

import com.beautica.common.repository.TransactionLockTimeout;
import com.beautica.review.entity.ClientReview;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Data access for {@link ClientReview} — the master&rarr;client review direction (Phase 27.4-27.6).
 *
 * <p>Phase 396 D3: the client's rating aggregate ({@link #recalculateClientRating}) and its histogram
 * ({@link #countBySubjectClientIdGroupByRating}) count only {@code moderation_status = 'VISIBLE'} rows; the
 * existence probes stay unfiltered (a removed review still occupies its booking).
 */
public interface ClientReviewRepository extends JpaRepository<ClientReview, UUID>, TransactionLockTimeout {

    /** Phase 396 — the row locked {@code FOR UPDATE} for a moderation transition. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT cr FROM ClientReview cr WHERE cr.id = :id")
    Optional<ClientReview> findByIdForUpdateNoLockTimeout(@Param("id") UUID id);

    /** {@link #findByIdForUpdateNoLockTimeout} bounded by the transaction-local 3s {@code lock_timeout} ({@link TransactionLockTimeout}). */
    default Optional<ClientReview> findByIdForUpdate(UUID id) {
        applyTransactionLockTimeout();
        return findByIdForUpdateNoLockTimeout(id);
    }

    // Duplicate-review guard (Phase 27.5) — cheaper than findByBookingId(...).isPresent(),
    // mirrors ReviewRepository#existsByBookingId.
    boolean existsByBookingId(UUID bookingId);

    /**
     * Batch existence check: the subset of the supplied booking ids that already carry a
     * provider&rarr;client review. Mirrors {@code ReviewRepository#findReviewedBookingIds}
     * (the client&rarr;provider direction) exactly — same shape, same purpose.
     *
     * <p>Used by {@code BookingService#listProviderBookings} to compute
     * {@code providerCanReviewClient} for a page of provider-scoped bookings in ONE statement
     * instead of a per-row {@link #existsByBookingId} (anti-bug §E: no N+1). The caller narrows
     * the id list to the rows that are still candidates (review-eligible, with a registered
     * client, and inside the actor's provider authority) before calling, so the {@code IN} list
     * is bounded by the page and the statement is skipped entirely when no row qualifies —
     * the same "only query when it can flip the result" short-circuit
     * {@code BookingService#getBooking} applies on the single-row path.
     *
     * @implNote <b>UNSCOPED — the caller MUST pre-narrow {@code bookingIds} to bookings the actor
     * holds provider authority over</b> (anti-bug §E-4: repository finders are unscoped by default).
     * This query has no actor predicate whatsoever: it answers "which of these bookings carry a
     * provider&rarr;client review" for ANY id list handed to it, including bookings belonging to a
     * different salon or master. That is deliberate — the authority decision is not the repository's
     * to make, and folding an {@code actorId} in here would duplicate, in JPQL, the ownership rule
     * {@code AuthorizationService#filterBookingIdsWithProviderAuthority} owns, giving two
     * implementations that can drift — the rule now lives in
     * {@code AuthorizationService#canProviderReviewClient} (Phase 355: the booking's salon
     * owner/admin, or the independent master on their own booking). It is safe ONLY because <b>every</b> caller passes
     * ids already narrowed to bookings the actor holds provider authority over, and skips the call
     * when that set is empty. There are TWO, not one:
     * <ul>
     *   <li>{@code BookingService#loadProviderReviewBatch} — passes exactly the
     *       {@code withAuthority} set it computed from that predicate ({@code GET /bookings/me}).</li>
     *   <li>{@code BookingService#listSalonBookings} — passes the page's review candidates
     *       intersected with {@code resolveSalonPageProviderAuthority}'s result
     *       ({@code GET /bookings/salon/&#123;salonId&#125;}).</li>
     * </ul>
     * The salon caller did NOT narrow until the unscoped client-review probe finding
     * (backend-security 2026-09-20) — it passed every review
     * candidate on the page — so this paragraph named one caller and was, for the other,
     * <b>provably false</b>. It was not exploitable (salon-scoped ids the caller had already
     * cleared via {@code canManageSalon}, a page-bounded {@code IN} list, and a
     * {@code providerCanReviewClient} conjunction that short-circuits before the boolean can reach
     * the response), but an invariant that is silently false for one of its callers cannot be
     * relied on by the next one. Review-existence is a weak signal
     * (a boolean per id, no review content), but it is still information about a stranger's booking,
     * and a caller that skipped the narrowing would additionally hand attacker-chosen ids straight
     * into an unbounded {@code IN} list. Any NEW caller must narrow first, or this method must gain
     * its own scoping before that caller lands. Contrast {@code SalonRepository#findIdsByIdInAndOwnerId},
     * which IS actor-scoped ({@code s.owner.id = :ownerId}) and needs no such contract.
     */
    @Query("SELECT cr.booking.id FROM ClientReview cr WHERE cr.booking.id IN :bookingIds")
    List<UUID> findReviewedBookingIds(@Param("bookingIds") List<UUID> bookingIds);

    /**
     * Recalculates {@code users.avg_rating}/{@code users.review_count} for one client, mirroring
     * {@code ReviewRepository#recalculateMasterRating}'s single-pass native aggregate exactly
     * (same {@code COALESCE}-to-{@code NULL} no-reviews handling — unlike the master/salon
     * variants, which COALESCE to 0.00, {@code users.avg_rating} stays {@code NULL} with zero
     * reviews per this migration's locked "nullable, no default" contract, mirroring
     * {@code Salon#avgRating}'s V103 precedent, not {@code Master#avgRating}'s NOT NULL DEFAULT
     * 0.00 one).
     *
     * <p>{@code flushAutomatically = true}: flush the pending {@code client_reviews} INSERT before
     * this UPDATE runs, so the just-created review is included in the aggregate.
     * {@code clearAutomatically = true}: evict {@code User} from the L1 cache so a subsequent read
     * in the same persistence context sees the updated {@code avgRating}/{@code reviewCount}.
     *
     * <p>Called only from the {@code AFTER_COMMIT}/{@code REQUIRES_NEW} event listener — never
     * inline in the review-creation transaction (Anti-Bug §F.2/§F.8).
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE users u
               SET avg_rating   = agg.avg_rating,
                   review_count = agg.cnt
              FROM (SELECT AVG(cr.rating::numeric) AS avg_rating,
                           COUNT(*) AS cnt
                      FROM client_reviews cr
                     WHERE cr.subject_client_id = :clientId
                       AND cr.moderation_status = 'VISIBLE') agg
             WHERE u.id = :clientId
            """, nativeQuery = true)
    void recalculateClientRating(@Param("clientId") UUID clientId);

    /**
     * Rating-bucket counts for a client's received reviews, backing
     * {@code UserRatingResponse}'s {@code ratingDistribution} (Phase 27.x, {@code GET
     * /users/me/rating}). Only buckets with at least one review are returned — {@code
     * UserService.getMyRating} zero-fills the missing 1-5 buckets so every star rating is
     * present in the response, mirroring {@code ReviewRepository#countByMasterIdGroupByRating}
     * exactly. No new index needed: {@code client_reviews.subject_client_id} is already indexed
     * ({@code idx_client_reviews_subject_client}, created in {@code
     * V128__create_client_reviews_and_user_rating.sql:33}, declared on the entity too), and this
     * query reuses the very same column {@link #recalculateClientRating} filters on. That index
     * covers the {@code WHERE subject_client_id = :clientId} predicate but not the {@code GROUP BY
     * cr.rating}, so Postgres runs a small Hash Aggregate over the filtered rows — deliberate, and
     * no composite index is warranted: the aggregated set is bounded by a single client's own
     * lifetime review count, not by table-wide growth, and the master/salon twins ({@code
     * ReviewRepository#countByMasterIdGroupByRating} / {@code #countBySalonIdGroupByRating}) take
     * the same approach.
     */
    @Query("SELECT cr.rating AS rating, COUNT(cr) AS count FROM ClientReview cr WHERE cr.subjectClient.id = :clientId"
            + " AND cr.moderationStatus = com.beautica.review.entity.ModerationStatus.VISIBLE GROUP BY cr.rating")
    List<RatingCountProjection> countBySubjectClientIdGroupByRating(@Param("clientId") UUID clientId);

    /**
     * Purges every provider&rarr;client review authored ABOUT {@code subjectClientId} — the CLIENT
     * account self-deletion cascade (Phase 300 D3/D4). Unlike the client&rarr;provider direction
     * ({@code reviews}, detached and kept), these rows are DELETED outright: they rate the
     * *client*, the aggregate they feed ({@code users.avg_rating}/{@code review_count}) dies with
     * the row being deleted anyway, and by the locked two-sided-ratings decision the client is the
     * only reader of their own rating — a detached {@code client_review} would have no subject, no
     * aggregate and no reader, so retaining it would relax {@code subject_client_id}'s NOT NULL
     * (V128:19) for nobody. Must run BEFORE the {@code users} row is deleted — see {@code
     * ClientAccountDeletionService}.
     */
    @Modifying
    @Query("DELETE FROM ClientReview cr WHERE cr.subjectClient.id = :subjectClientId")
    void deleteBySubjectClientId(@Param("subjectClientId") UUID subjectClientId);

    /**
     * B546 (REV-39, REV-D11) — moves the phone-keyed ratings of the account's bookings to the account: every
     * {@code client_reviews} row anchored to a booking now owned by {@code clientId} that is still phone-keyed. Keyed on
     * the BOOKINGS (through {@code bookings.client_id}), never on the bare phone, so an anonymised (GST-51) or detached
     * (CLI-66) booking, which never attaches, keeps its rating off the account, and a walk-in on an old phone after a
     * phone change stays phone-keyed (AUTH-D22). The comment moves with the row. Runs in the attach transaction right
     * after the bookings UPDATE, so the just-attached bookings are exactly the new matches; idempotent otherwise.
     *
     * @return rows moved
     */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            UPDATE client_reviews cr
               SET subject_client_id = :clientId,
                   subject_guest_phone = NULL,
                   updated_at = now()
              FROM bookings b
             WHERE b.id = cr.booking_id
               AND b.client_id = :clientId
               AND cr.subject_guest_phone IS NOT NULL
            """, nativeQuery = true)
    int moveGuestRatingsToAccount(@Param("clientId") UUID clientId);

    /**
     * B546 (REV-40) — deletes the phone-keyed ratings of the given (just anonymised) bookings; a rating dies with its
     * subject's data (privacy 188). Account-keyed rows are untouched: they belong to an account, not to guest PII.
     *
     * @return rows deleted
     */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            DELETE FROM client_reviews
             WHERE booking_id IN (:bookingIds)
               AND subject_guest_phone IS NOT NULL
            """, nativeQuery = true)
    int deleteGuestRatingsOfBookings(@Param("bookingIds") Collection<UUID> bookingIds);

    /**
     * B546 (CLI-66) — the phone-keyed ratings of the bookings an account still owns, deleted before the account's
     * self-delete detaches them: such a row exists only when a rating raced the attach move, and it would otherwise
     * outlive its subject on a detached booking.
     */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            DELETE FROM client_reviews cr
             USING bookings b
             WHERE b.id = cr.booking_id
               AND b.client_id = :clientId
               AND cr.subject_guest_phone IS NOT NULL
            """, nativeQuery = true)
    int deleteGuestRatingsOfAccountBookings(@Param("clientId") UUID clientId);

    /**
     * B546 (REV-D10, CLI-43) — a guest phone's visible star counts (the card's 5-to-1 distribution), computed on read
     * (guests have no stored aggregate). Served by {@code idx_client_reviews_subject_guest_phone} (V269).
     */
    @Query(value = """
            SELECT CAST(cr.rating AS integer) AS rating, COUNT(*) AS count
              FROM client_reviews cr
             WHERE cr.subject_guest_phone = :phone
               AND cr.moderation_status = 'VISIBLE'
            """ + ReviewSideSql.AUTHOR_ON_BOUND_BOOKING_SIDE + """
             GROUP BY cr.rating
            """, nativeQuery = true)
    List<RatingCountProjection> countByGuestPhoneGroupByRating(@Param("phone") String phone,
                                                               @Param("bookingId") UUID bookingId);

    /** B546 — a guest phone's computed rating: {@code avgRating} null and {@code reviewCount} 0 when unrated. */
    interface GuestRatingProjection {
        java.math.BigDecimal getAvgRating();

        Integer getReviewCount();
    }

    /**
     * B546 (BOOK-78, REV-D10, REV-36) — the provider booking detail's guest rating: the SAME {@link GuestRatingSql}
     * computation as the client card and list. Always exactly one row.
     */
    @Query(value = "SELECT g.avg_rating AS avgRating, g.review_count AS reviewCount FROM ("
            + GuestRatingSql.AGGREGATE + "   AND cr.subject_guest_phone = :phone\n"
            + ReviewSideSql.AUTHOR_ON_BOUND_BOOKING_SIDE + ") g", nativeQuery = true)
    GuestRatingProjection guestRatingByPhone(@Param("phone") String phone, @Param("bookingId") UUID bookingId);

    /**
     * Phase 415 — the parties of a client review: who answers for it (the salon when the review's own {@code salon_id}
     * is set, else the author master's account — a NULL salon_id is an independent-period review, so a master who has
     * since joined a salon still answers for it; audit-fix SEC 2) and the reviewed client.
     */
    interface ClientReviewAuthorRef {
        UUID getMasterUserId();

        UUID getSalonId();

        UUID getSubjectClientId();
    }

    /** Phase 415 — scalar author lookup (nothing enters the persistence context). */
    @Query(value = """
            SELECT m.user_id AS masterUserId, cr.salon_id AS salonId,
                   cr.subject_client_id AS subjectClientId
              FROM client_reviews cr
              JOIN masters m ON m.id = cr.author_master_id
             WHERE cr.id = :clientReviewId
            """, nativeQuery = true)
    Optional<ClientReviewAuthorRef> findAuthorRefById(@Param("clientReviewId") UUID clientReviewId);
}
