package com.beautica.salon.repository;

import com.beautica.salon.dto.SiblingSalonOption;
import com.beautica.salon.entity.Salon;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import jakarta.persistence.QueryHint;
import org.hibernate.jpa.HibernateHints;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Salon data access, including the six native discovery projections behind
 * {@code SearchService.findSalonsByLocation} (the salon name / category / price
 * search facets — the per-service-type facet is built dynamically in
 * {@code SearchService}).
 *
 * <p><b>Bookable row-source (salon service-type fix).</b> A salon's client-visible
 * offering is <em>only</em> what its masters actually perform — it mirrors the
 * booking catalogue ({@code ServiceRepository.findBookableServicesBySalon}). So
 * every salon-owned {@code service_definitions} row that feeds discovery (the
 * category-match gate, the {@code ?q} service-name gate, the {@code serviceNames}
 * preview and the price band) is additionally gated by
 * {@code EXISTS(active master_services on an active master)}. A salon that owns a
 * service no active master performs must not match, must not price off it, and
 * must not list its name. The price band itself is the MIN–MAX of the performing
 * masters' EFFECTIVE prices ({@code COALESCE(price_override, base_price)} floor,
 * {@code COALESCE(price_override, RANGE ceiling)} ceiling) — never the raw
 * salon-owned {@code base_price} — so a per-master override shows through and an
 * unbookable owned service never drags the band.
 *
 * <p><b>Rotated-master correlation (HIGH leak fix).</b> Every {@code masters} join that
 * gates a salon's services carries the salon correlation ({@code mad.salon_id = s.id} in
 * the price-band lateral, {@code mmc/mmq.salon_id = s.id} in the category/{@code ?q}
 * {@code EXISTS} sub-selects, {@code mm2.salon_id = t.id} in the {@code serviceNames}
 * preview lateral). It can no longer drift between a data and a count statement because
 * there is no second statement: the six bodies are assembled from the shared
 * {@code SalonSearchSql.STATIC_*} fragments and paginate through {@code COUNT(*) OVER()}
 * plus an inner {@code LIMIT}. Without the correlation a master who
 * left the salon (or belongs to another salon) but still holds an active assignment to
 * this salon's owned definition would leak that definition's {@code serviceNames} / price
 * band into this salon's discovery card. The performing master must belong to the salon
 * that owns the definition, matching {@code SearchService.appendSalonBookableGate}'s
 * filtered path and {@code MasterServiceRepository.findBookableAssignmentsBySalon}.
 */
public interface SalonRepository extends JpaRepository<Salon, UUID> {

    /**
     * The owner's active salons: main salon first, then oldest first, then id. The same three keys as
     * {@link #findFirstByOwnerIdAndIsActiveTrueOrderByIsPrimaryDescCreatedAtAscIdAsc}, which picks the next
     * main salon on delete, so the list does not reshuffle after a reload.
     */
    @Query("""
            SELECT s FROM Salon s
             WHERE s.owner.id = :ownerId AND s.isActive = true
             ORDER BY s.isPrimary DESC, s.createdAt ASC, s.id ASC
            """)
    List<Salon> findAllByOwnerIdAndIsActiveTrue(@Param("ownerId") UUID ownerId);

    /**
     * Returns the IDs of all active salons owned by the given owner.
     *
     * <p>Used by {@code DashboardService.resolveScope} to collect every salon the SALON_OWNER
     * is allowed to see so that multi-salon owners receive revenue data across all their salons,
     * not just the oldest one (FIX 1 — HIGH security/correctness finding).
     */
    @Query("SELECT s.id FROM Salon s WHERE s.owner.id = :ownerId AND s.isActive = true")
    List<UUID> findIdsByOwnerIdAndIsActiveTrue(@Param("ownerId") UUID ownerId);

    /** One (owner, active salon) pair — the projection of {@link #findOwnedActiveSalonPairs}. */
    interface OwnerSalonPair {
        UUID getOwnerId();

        UUID getSalonId();
    }

    /**
     * Batch sibling of {@link #findIdsByOwnerIdAndIsActiveTrue}: the active salons of EVERY owner in
     * {@code ownerIds} in ONE statement (same predicate), for the push drain's multi-recipient
     * assemble. Owners with no active salon simply contribute no pair.
     */
    @Query("SELECT s.owner.id AS ownerId, s.id AS salonId FROM Salon s "
            + "WHERE s.owner.id IN :ownerIds AND s.isActive = true")
    List<OwnerSalonPair> findOwnedActiveSalonPairs(@Param("ownerIds") Collection<UUID> ownerIds);

    /**
     * "Is {@code id} a salon owned by {@code ownerId}?" — the hottest authorization predicate in
     * the application: every {@code @PreAuthorize("@authz.canManageSalon(...)")} endpoint reaches
     * it through {@code AuthorizationService#hasManagementAccess}'s {@code SALON_OWNER} arm, and
     * {@code isOwnerOf} / {@code salonsShareOwner} call it too.
     *
     * <p><b>Why an explicit query (Phase 283 perf).</b> Left derived, Spring Data emitted
     * {@code select s1_0.id from salons s1_0 left join users o1_0 on o1_0.id=s1_0.owner_id where
     * s1_0.id=? and o1_0.id=? fetch first ? rows only} — the {@code OwnerId} path expression made
     * it join {@code users} purely to read back {@code users.id}, a value already sitting on the
     * {@code salons} row as the {@code owner_id} FK. The join can never change the result:
     * {@code salons.owner_id} is {@code UUID NOT NULL REFERENCES users(id)} (V3; later migrations
     * only touch <em>indexes</em> and a dropped UNIQUE, never the nullability or the FK), so every
     * {@code salons} row has exactly one matching {@code users} row and a {@code LEFT JOIN} on it
     * is a pure no-op. Dropping it leaves a single-table lookup on the {@code salons} PK.
     *
     * <p><b>The existential-probe shape is preserved deliberately.</b> This is {@code SELECT EXISTS
     * (SELECT 1 ...)}, NOT {@code count(...) > 0}: Postgres stops at the first qualifying row and
     * returns a bare boolean, exactly like the derived form's {@code fetch first 1 rows only}
     * probe. A count rewrite would have been a regression on the app's hottest gate, which is why
     * the previous pass declined the change outright. Native SQL because HQL has no way to express
     * a top-level {@code EXISTS} projection without either a {@code count} aggregate or a dummy
     * {@code FROM} — and the method signature (name, params, {@code boolean} return) is unchanged,
     * so every one of its ~40 call sites and mocks is untouched.
     *
     * <p><b>No {@code is_active} predicate</b>, matching the pre-existing behaviour exactly: a
     * deactivated salon still answers {@code true} for its owner. {@link
     * #findIdsByIdInAndOwnerId}'s Javadoc explains why that asymmetry with
     * {@link #findIdsByOwnerIdAndIsActiveTrue} is load-bearing; do not "tidy" it here.
     */
    @Query(
            value = "SELECT EXISTS (SELECT 1 FROM salons s WHERE s.id = :id AND s.owner_id = :ownerId)",
            nativeQuery = true)
    boolean existsByIdAndOwnerId(@Param("id") UUID id, @Param("ownerId") UUID ownerId);

    /**
     * Batched twin of {@link #existsByIdAndOwnerId}: of the supplied salon ids, the subset owned
     * by {@code ownerId}. ONE statement for a whole page of bookings instead of one
     * {@code existsByIdAndOwnerId} per row (anti-bug §E: no N+1). Cost is flat in page size: the
     * caller de-duplicates the page's salon ids first, and a page with no salon-employed master
     * skips the call entirely.
     *
     * <p><b>Phase 355 — caller restored:</b>
     * {@code AuthorizationService#filterBookingIdsWithProviderAuthority}, the page-scoped batched
     * provider-authority filter behind the {@code providerCanReviewClient} listing flag.
     *
     * <p><b>Deliberately carries no {@code isActive} predicate</b>, unlike
     * {@link #findIdsByOwnerIdAndIsActiveTrue}. The per-row predicate this batches — the
     * {@code master.getSalon().getOwner().getId().equals(actorId)} arm of
     * {@code AuthorizationService#hasProviderAuthorityOverBooking(UUID, Booking)} and its
     * {@link #existsByIdAndOwnerId} fallback — has none either, and neither does the
     * {@code POST /client-reviews} write gate. Adding one here would make the listing's
     * {@code providerCanReviewClient} flag disagree with both {@code GET /bookings/&#123;id&#125;}
     * and the write endpoint for an owner whose salon has been deactivated.
     */
    @Query("SELECT s.id FROM Salon s WHERE s.id IN :salonIds AND s.owner.id = :ownerId")
    List<UUID> findIdsByIdInAndOwnerId(
            @Param("salonIds") Collection<UUID> salonIds, @Param("ownerId") UUID ownerId);

    /**
     * Lightweight owner-id projection (Phase 21.3 rotation PERF fix). Used by
     * {@code AuthorizationService.salonsShareOwner} to resolve the source salon's owner without
     * hydrating the full {@code Salon} entity (~20 columns) for a single FK read — mirrors the
     * existing {@code findOwnerUserId}-style projection pattern used elsewhere in this repository
     * layer (e.g. {@code ServiceRepository.findOwnerUserId}).
     */
    @Query("SELECT s.owner.id FROM Salon s WHERE s.id = :salonId")
    Optional<UUID> findOwnerIdById(@Param("salonId") UUID salonId);

    /** Owner id + active flag, read before {@code SalonService#updateSalon} takes the owner lock. */
    record SalonOwnerState(UUID ownerId, boolean active) {
    }

    /**
     * Scalar pre-lock read for {@code SalonService#updateSalon}: the owner to lock (owner → salon
     * order) and whether the salon was active before the wait, so a delete committed during the
     * wait answers 404. No entity is hydrated — the salon is loaded only after the lock.
     */
    @Query("SELECT new com.beautica.salon.repository.SalonRepository$SalonOwnerState(s.owner.id, s.isActive) "
            + "FROM Salon s WHERE s.id = :salonId")
    Optional<SalonOwnerState> findOwnerStateById(@Param("salonId") UUID salonId);

    /**
     * Active salons sharing {@code salonId}'s owner, <b>excluding {@code salonId} itself</b>
     * (Phase 21.3b — {@code GET /salons/{salonId}/sibling-salons}). This is the destination
     * candidate set for the rotate-admin mutation
     * ({@code PATCH /salons/{salonId}/admins/{userId}/salon}), so its predicate is deliberately
     * the exact complement of what {@code SalonService.rotateAdmin} accepts:
     * {@code AuthorizationService.salonsShareOwner} (same owner) AND
     * {@link #existsByIdAndIsActiveTrue} (active) AND {@code destinationSalonId != salonId}
     * (the no-op 400 guard). A row this query returns is a legal rotation destination; a row it
     * omits would be rejected by that mutation. The two must not drift — pinned by
     * {@code SalonSiblingRotationParityIT}.
     *
     * <p><b>ONE statement (§E — no N+1).</b> The owner is resolved by a scalar sub-select on the
     * {@code salons} PK rather than a caller-side {@code findOwnerIdById} round-trip, so no
     * "resolve owner, then list" two-query chain exists. {@code salonId} not resolving to a salon
     * yields an empty list (the sub-select produces no row), never an error; the controller's
     * {@code @authz.canManageSalon} gate already denies that case with 403 before this runs.
     *
     * <p><b>No {@code JOIN FETCH s.owner} (Perf MEDIUM-1).</b> It was present to serve
     * {@code SalonResponse.from}'s {@code salon.getOwner().getId()} read, and cost 38 {@code users}
     * columns per row — including {@code password_hash} and every verification/password-reset code
     * hash — to produce one UUID that is already on the {@code salons} row as the FK. The response
     * shape is now {@code SiblingSalonOption}, which reads no association at all, so nothing here
     * touches the owner proxy. Even under the old DTO the fetch was unnecessary: {@code /salons/mine}
     * maps the identical {@code SalonResponse.from} off {@link #findAllByOwnerIdAndIsActiveTrue} with
     * no {@code JOIN FETCH} and emits no follow-up {@code users} select — Hibernate reads the
     * identifier straight off the uninitialised proxy.
     *
     * <p>The owner predicate is expressed as {@code s.owner.id} (not an explicit join), matching
     * {@link #findIdsByOwnerIdAndIsActiveTrue} and {@link #findIdsByIdInAndOwnerId} in this same
     * interface: an {@code @ManyToOne} identifier dereference compiles to the {@code owner_id} FK
     * column with no {@code users} join at all.
     *
     * <p>Ordered by {@code created_at ASC, id ASC} — index-aligned with the partial
     * {@code idx_salons_owner_active_created} ({@code owner_id, created_at WHERE is_active = true},
     * V46) that already serves the {@code owner_id + is_active} predicate, and matching the
     * existing owner-salon {@code created_at ASC} ordering convention. No new index is needed. The
     * trailing {@code id} is a UNIQUE tiebreaker (Perf MEDIUM-2): {@code created_at} alone is not
     * unique — two salons created in the same statement/tick share a timestamp and would come back
     * in an arbitrary, run-to-run-unstable order, which the picker renders as a jumping list. The
     * index still drives the scan; the tiebreaker only resolves ties <em>within</em> an equal
     * {@code created_at} group (Postgres Incremental Sort), bounded by
     * {@code SalonService.MAX_ACTIVE_SALONS_PER_OWNER} rows.
     *
     * <p><b>Constructor projection, not an entity (Perf LOW-B).</b> Returning {@code Salon} made
     * Hibernate select all 22 {@code salons} columns and hydrate one managed entity per row just to
     * build a 5-field {@code SiblingSalonOption}. {@code SELECT new …} emits exactly the five
     * columns the DTO carries ({@code avatar_url} included, {@code avatar_r2_key} never) and hydrates nothing into the persistence context, so this finder is
     * structurally incapable of dragging an association (or a widened row) back in — see
     * {@code SalonSiblingProjectionShapeIT}.
     *
     * <p>{@code createdAt} is ordered on but not selected. That is legal — the query has no
     * {@code DISTINCT} and no {@code GROUP BY}, so Postgres may order by any column of the scanned
     * relation whether or not it is in the target list — and it is what keeps the plan on
     * {@code idx_salons_owner_active_created}: the index supplies {@code created_at} pre-sorted and
     * the {@code id} tiebreaker is resolved by an Incremental Sort within each equal-timestamp
     * group, exactly as under the entity form. Projecting fewer columns cannot change the access
     * path; it only narrows the heap fetch.
     */
    @Query("""
            SELECT new com.beautica.salon.dto.SiblingSalonOption(
                    s.id, s.name, s.street, s.buildingNo, s.avatarUrl)
            FROM Salon s
            WHERE s.isActive = true
              AND s.id <> :salonId
              AND s.owner.id = (SELECT src.owner.id FROM Salon src WHERE src.id = :salonId)
            ORDER BY s.createdAt ASC, s.id ASC
            """)
    List<SiblingSalonOption> findActiveSiblingsBySalonId(@Param("salonId") UUID salonId);

    /**
     * Active-salon headcount for one owner — backs the per-owner portfolio cap enforced by
     * {@code SalonService.createSalon} ({@code MAX_ACTIVE_SALONS_PER_OWNER}, Perf LOW-3).
     *
     * <p>Also decides the first-salon path ({@code is_primary} + owner-as-master, SAL-04): zero
     * ACTIVE salons = first salon, so an owner who deleted their only salon starts over cleanly.
     * Index-served by the partial {@code idx_salons_owner_active_created} (V46).
     */
    long countByOwnerIdAndIsActiveTrue(UUID ownerId);

    /**
     * True iff the owner has an ACTIVE primary salon — {@code SalonService.createSalon} makes the new
     * salon primary when the owner-master is stranded and no active salon is primary (SAL-04).
     */
    boolean existsByOwnerIdAndIsActiveTrueAndIsPrimaryTrue(UUID ownerId);

    /**
     * Clears {@code is_primary} on the owner's DEACTIVATED salons — called by
     * {@code SalonService.createSalon} before inserting a new primary row,
     * because {@code idx_salons_owner_primary} (V56) also covers inactive rows. Bulk update without
     * {@code clearAutomatically}: the caller holds the managed owner {@code User} it later mutates.
     */
    @Modifying
    @Query("UPDATE Salon s SET s.isPrimary = false "
            + "WHERE s.owner.id = :ownerId AND s.isActive = false AND s.isPrimary = true")
    int clearPrimaryOnInactiveSalons(@Param("ownerId") UUID ownerId);

    /**
     * The owner's re-home target after a salon deletion (SAL-04): the ACTIVE primary salon if one
     * exists, else the oldest active salon (created_at, then id — the same deterministic tie-break as
     * V235). Empty iff the owner has no active salon. Used by {@code SalonService.deactivateSalon}.
     */
    Optional<Salon> findFirstByOwnerIdAndIsActiveTrueOrderByIsPrimaryDescCreatedAtAscIdAsc(UUID ownerId);

    /**
     * Lightweight existence + active-flag check (Phase 21.3 rotation PERF fix). Used by
     * {@code SalonService.rotateAdmin} to validate the destination salon without loading the full
     * entity — the destination UUID is written directly onto {@code User.salonId} and no entity
     * fields are otherwise needed. Returns {@code false} for both "does not exist" and "exists but
     * inactive", which the caller treats identically (Anti-Bug §D — no destination-status oracle).
     */
    boolean existsByIdAndIsActiveTrue(UUID id);

    /**
     * Nulls both image-URL pointer columns for a deleted salon (Phase 268 D2/D4) — called by
     * {@code SalonService} strictly AFTER {@code MediaService#deleteBySalon} has attempted the R2
     * deletes for the corresponding blobs, never before (D4's R2-first-then-DB ordering; the DB
     * pointer is dropped whether or not the R2 call succeeded — a retained pointer would re-publish
     * a deleted salon's photo at a live public URL, which is the outcome D4 exists to prevent).
     *
     * <p>Runs OUTSIDE the salon-deletion transaction — after commit, on the same thread as the R2
     * sweep (D8) — so this is its own tiny transaction, not a mutation the caller's {@code @Transactional}
     * boundary covers.
     */
    /*
     * Phase 343: also nulls both R2-key columns (V189). Native, because the four image columns are
     * updatable = false on the entity (see Salon's image field block) — the targeted native statements
     * in this file are their only writers.
     */
    @Modifying
    @QueryHints(@QueryHint(name = HibernateHints.HINT_NATIVE_SPACES, value = "salons"))
    @Query(value = """
            UPDATE salons
            SET avatar_url = NULL, avatar_r2_key = NULL, cover_image_url = NULL, cover_r2_key = NULL
            WHERE id = :salonId
            """, nativeQuery = true)
    int nullImageUrls(@Param("salonId") UUID salonId);

    /**
     * Phase 343 read-gate in ONE statement: the salon's {@code is_active} flag, present only when
     * {@code ownerId} owns it. Empty = not the owner (or no such salon) → 403; {@code false} = owned but
     * deactivated → 404 — the same 403-before-404 order as the locked re-check.
     */
    @Query("SELECT s.isActive FROM Salon s WHERE s.id = :salonId AND s.owner.id = :ownerId")
    Optional<Boolean> findIsActiveByIdAndOwnerId(@Param("salonId") UUID salonId, @Param("ownerId") UUID ownerId);

    /**
     * Row-locks a salon for the Phase 343 logo/cover write, so two concurrent uploads/deletes — or an upload
     * and {@code deactivateSalon} (whose {@code is_active} UPDATE takes the same lock) — serialise and each
     * reads the pointer the other committed.
     *
     * <p><b>{@code FOR NO KEY UPDATE}, never {@code FOR UPDATE} / {@code PESSIMISTIC_WRITE}</b> (perf audit
     * cycle 1). {@code FOR UPDATE} conflicts with the {@code FOR KEY SHARE} every FK check takes on the
     * referenced row, so it would stall each concurrent booking/appointment/review/notification insert that
     * references this salon for as long as the upload transaction holds the lock. {@code NO KEY UPDATE} still
     * conflicts with itself (and with a plain non-key {@code UPDATE}), which is all the serialisation needs.
     * Pinned by {@code SalonImageIT#should_notBlockAppointmentInsert_when_uploadHoldsSalonLock}.
     *
     * <p><b>3s {@code lock_timeout}, fused into the same round trip</b> — the
     * {@code set_config('lock_timeout', '3s', true)} shape of {@code BookingRepository
     * #acquireAdvisoryLockWithTimeout} (transaction-scoped, reset at commit/rollback). A wait beyond it fails
     * with {@code 55P03} → {@code CannotAcquireLockException} → 409 via
     * {@code GlobalExceptionHandler#handlePessimisticLockingFailure}. The one-row config subquery is joined,
     * so it is evaluated before {@code LockRows} attempts the row lock ({@code FOR NO KEY UPDATE OF s} locks
     * only the salon row).
     */
    @QueryHints(@QueryHint(name = HibernateHints.HINT_NATIVE_SPACES, value = "salons"))
    @Query(value = """
            SELECT s.* FROM salons s
            CROSS JOIN (SELECT set_config('lock_timeout', '3s', true)) lock_cfg
            WHERE s.id = :salonId
            FOR NO KEY UPDATE OF s
            """, nativeQuery = true)
    Optional<Salon> findByIdForUpdate(@Param("salonId") UUID salonId);

    /**
     * Phase 362 portfolio cap lock (audit cycle 1, F5): the same {@code FOR NO KEY UPDATE OF s} row lock and the
     * same fused 3s {@code lock_timeout} as {@link #findByIdForUpdate}, but selecting only {@code is_active} —
     * the portfolio path needs the lock plus the active flag, never a managed {@code Salon} (no dirty check at
     * commit). Empty for an unknown id. {@code 55P03} surfaces as {@code CannotAcquireLockException}, which the
     * portfolio path translates to 503 + {@code Retry-After}.
     */
    @QueryHints(@QueryHint(name = HibernateHints.HINT_NATIVE_SPACES, value = "salons"))
    @Query(value = """
            SELECT s.is_active FROM salons s
            CROSS JOIN (SELECT set_config('lock_timeout', '3s', true)) lock_cfg
            WHERE s.id = :salonId
            FOR NO KEY UPDATE OF s
            """, nativeQuery = true)
    Optional<Boolean> lockIsActiveForUpdate(@Param("salonId") UUID salonId);

    /** Phase 343 — persists the logo pointers. Caller holds the {@link #findByIdForUpdate} lock. */
    @Modifying
    @QueryHints(@QueryHint(name = HibernateHints.HINT_NATIVE_SPACES, value = "salons"))
    @Query(value = "UPDATE salons SET avatar_url = :url, avatar_r2_key = :r2Key WHERE id = :salonId",
            nativeQuery = true)
    int writeLogoPointers(@Param("salonId") UUID salonId, @Param("url") String url, @Param("r2Key") String r2Key);

    /** Phase 343 — persists the cover pointers. Caller holds the {@link #findByIdForUpdate} lock. */
    @Modifying
    @QueryHints(@QueryHint(name = HibernateHints.HINT_NATIVE_SPACES, value = "salons"))
    @Query(value = "UPDATE salons SET cover_image_url = :url, cover_r2_key = :r2Key WHERE id = :salonId",
            nativeQuery = true)
    int writeCoverPointers(@Param("salonId") UUID salonId, @Param("url") String url, @Param("r2Key") String r2Key);

    /**
     * Row-locks the salon and returns its CURRENT image pointers (Phase 343 D8) — {@code deactivateSalon}'s
     * pre-read for the after-commit R2 purge. A plain entity read would return the persistence context's
     * snapshot, which a logo/cover upload committed in between could have superseded (its new blob would then
     * be orphaned); the locking read waits for that upload and reads what it committed, and any later upload
     * blocks until the deletion commits, then finds the salon inactive (404, new blob discarded).
     *
     * <p>{@code FOR NO KEY UPDATE}, the lock {@code deactivateSalon} already held before Phase 343 via its
     * non-key {@code is_active} UPDATE (auto-flushed just before this query by the declared query space) —
     * so this read adds no lock strength and FK inserts referencing the salon are never blocked by it. Fused
     * transaction-local 3s {@code lock_timeout} (same shape as {@link #findByIdForUpdate}): the app pool sets no
     * session {@code lock_timeout}, so without it a wait would hit the 5s {@code statement_timeout} (503) instead
     * of {@code 55P03} → 409. It also bounds every later lock wait in the deletion transaction.
     * Query space declared so Hibernate auto-flushes only pending {@code salons} changes (perf P-L3).
     */
    @QueryHints(@QueryHint(name = HibernateHints.HINT_NATIVE_SPACES, value = "salons"))
    @Query(value = """
            SELECT s.avatar_url AS "avatarUrl", s.avatar_r2_key AS "avatarR2Key",
                   s.cover_image_url AS "coverImageUrl", s.cover_r2_key AS "coverR2Key"
            FROM salons s
            CROSS JOIN (SELECT set_config('lock_timeout', '3s', true)) lock_cfg
            WHERE s.id = :salonId
            FOR NO KEY UPDATE OF s
            """, nativeQuery = true)
    Optional<SalonImagePointers> lockImagePointers(@Param("salonId") UUID salonId);

    // True iff the given owner already has at least one salon (primary or not, active or not).
    boolean existsByOwnerId(UUID ownerId);

    /**
     * Phase 488 (SUP-11) — the owner self-delete precondition: an owner with at least one ACTIVE salon is
     * refused 409 {@code OWNER_HAS_ACTIVE_SALONS}. Served by {@code idx_salons_owner_active_created}.
     */
    boolean existsByOwnerIdAndIsActiveTrue(UUID ownerId);

    /** Phase 488 — every salon the owner holds, active or not, id-ordered. */
    @Query("SELECT s.id FROM Salon s WHERE s.owner.id = :ownerId ORDER BY s.id")
    List<UUID> findAllIdsByOwnerId(@Param("ownerId") UUID ownerId);

    /**
     * Phase 488 — mirrors the SQL guard of {@code docs/release/delete-owner-account-template.sql} Part B:
     * is any OTHER account still linked to one of the owner's salons ({@code users.salon_id} or an attached
     * {@code masters} row)? Unreachable after SAL-21 (salon deletion disposes the staff), enforced anyway so
     * a detached salon can never keep a live staff account pointing at it.
     */
    @Query(value = """
            SELECT EXISTS (
                SELECT 1 FROM salons s
                WHERE s.owner_id = :ownerId
                  AND (EXISTS (SELECT 1 FROM users u WHERE u.salon_id = s.id AND u.id <> :ownerId)
                       OR EXISTS (SELECT 1 FROM masters m
                                  WHERE m.salon_id = s.id AND m.user_id IS NOT NULL AND m.user_id <> :ownerId)))
            """, nativeQuery = true)
    boolean existsOtherAccountLinkedToOwnerSalons(@Param("ownerId") UUID ownerId);

    /**
     * Phase 488 (SAL-47 / SUP-67) — detaches the owner from every DEACTIVATED salon it holds when the owner
     * account is deleted: {@code owner_id = NULL}, the contact columns ({@code phone},
     * {@code instagram_url}) and the owner-written free text ({@code description}, {@code location_note})
     * blanked. Name, address, bookings, reviews and client_reviews stay on the row
     * (SAL-D05/SAL-D12). {@code is_active = false} in the predicate is belt-and-braces with
     * {@code chk_salons_ownerless_inactive} (V236): an active salon is never detached. The caller holds the
     * owner row lock (createSalon/updateSalon/deactivateSalon take it first), so no salon of this owner can
     * be created or reactivated concurrently. Flushes first so pending entity writes land before the bulk
     * statement; deliberately does NOT clear the persistence context (the caller still holds managed rows).
     *
     * @return number of salons detached
     */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            UPDATE salons
               SET owner_id = NULL, phone = NULL, instagram_url = NULL, description = NULL,
                   location_note = NULL, updated_at = :now
             WHERE owner_id = :ownerId AND is_active = false
            """, nativeQuery = true)
    int detachOwnerFromInactiveSalons(@Param("ownerId") UUID ownerId, @Param("now") java.time.Instant now);

    // Returns the owner's primary salon, if one exists.
    Optional<Salon> findByOwnerIdAndIsPrimaryTrue(UUID ownerId);

    Optional<Salon> findByIdAndOwnerId(UUID id, UUID ownerId);

    @Query("SELECT s FROM Salon s JOIN FETCH s.owner WHERE s.id = :id AND s.isActive = true")
    Optional<Salon> findByIdAndIsActiveTrueWithOwner(@Param("id") UUID id);

    /**
     * Active salons in a specific discovery district (district-primary branch
     * of the Phase 10.5 FK location filter).
     *
     * <p><b>Plan shape (Phase 10.8, MEDIUM-1):</b> a single-column equality on
     * {@code district_id} under a constant {@code is_active = true}. No
     * disjunctive NULL-guard OR-chain spanning two columns, so Postgres can
     * index-serve it via {@code idx_salons_district_id} (V54) at any scale —
     * the predicate is SARGable. {@link SearchService#searchSalons} dispatches
     * here when a districtId is resolved; the caller never passes
     * {@code null}.
     *
     * <p>Replaces the removed free-text {@code findByFilter} (exact
     * string-equality on {@code city}/{@code region} — the Phase 10.5 bug);
     * no legacy variant is kept alongside (§E). A salon's discovery locality
     * is its own {@code district_id} — there is no salon-to-salon link to
     * resolve through (that resolution is the master-only
     * {@code SALON_MASTER → salon} case). The {@code Page} return type makes
     * Spring Data emit the matching {@code COUNT(*)} companion.
     *
     * <p><b>§E — search path MUST use the projection overload.</b>
     * {@link SearchService} must call
     * {@link #findActiveByDistrictIdAsProjection} so
     * only the columns needed by {@link SalonSearchProjection} are fetched.
     * This full-entity overload remains for non-search callers that genuinely
     * need the full {@code Salon} graph.
     *
     * @param districtId resolved discovery district id (never {@code null})
     */
    @Query("""
            SELECT s FROM Salon s
            WHERE s.isActive = true
              AND s.districtId = :districtId
            """)
    Page<Salon> findActiveByDistrictId(
            @Param("districtId") UUID districtId,
            Pageable pageable
    );

    /**
     * Projection overload of {@link #findActiveByDistrictId}: fetches only the
     * columns needed for salon discovery plus the bookable price band and
     * category-scoped {@code serviceNames} preview — no full entity hydration,
     * no lazy proxy for the {@code owner} association.
     *
     * <p>Used exclusively by {@link SearchService#findSalonsByLocation} to
     * eliminate the LOW PERF finding ("Loads Salon entity then maps via
     * Page#map"). The price/name LATERAL and the category / {@code q}
     * service-name gates are all restricted to <em>bookable</em> salon-owned
     * services (see the interface-level Javadoc).
     *
     * <p><b>Free-text {@code q}:</b> the predicate is spliced in from
     * {@link SalonSearchSql#STATIC_Q_GROUP_PREDICATE} — the single definition
     * shared with the dynamic per-service-filtered builder in
     * {@code SearchService}, so the two can no longer drift apart. It declares
     * {@link SalonSearchSql#STATIC_TOKEN_PARAM_COUNT} bind slots
     * ({@code q0}…{@code q3}), one per whitespace token of the caller's query.
     * The tokens are <b>group-scoped</b>, not independently ANDed at the salon
     * level: every token must be satisfied by the salon name or by ONE single
     * bookable service — the same service for all service-satisfied tokens, so
     * tokens can no longer be spread across two different services. Every slot
     * must be bound; an unused slot is bound {@code null} (its branch
     * short-circuits to TRUE). All-null disables the filter.</p>
     *
     * <p><b>{@code matchedServiceNames}:</b> the post-{@code LIMIT}
     * {@link SalonSearchSql#STATIC_MATCHED_NAMES_LATERAL} adds the
     * {@code matched_service_names} column — the bookable services whose own name
     * explains the {@code q} match. Empty when no {@code q} was supplied or when
     * the salon's own name carried the whole match.</p>
     *
     * @param districtId resolved discovery district id (never {@code null})
     * @param q0 first {@code %token%} ILIKE pattern, or {@code null}
     * @param q1 second {@code %token%} ILIKE pattern, or {@code null}
     * @param q2 third {@code %token%} ILIKE pattern, or {@code null}
     * @param q3 fourth {@code %token%} ILIKE pattern, or {@code null}
     * @param sortMode {@code SearchSort.name()} — selects the {@code ORDER BY} key
     * @param limit page size (bound INSIDE the derived table, see the class Javadoc)
     * @param offset row offset
     */
    @Query(value = SalonSearchSql.STATIC_PROJECTION_HEAD
            + SalonSearchSql.STATIC_DISTRICT_PREDICATE
            + SalonSearchSql.STATIC_Q_GROUP_PREDICATE
            + SalonSearchSql.STATIC_PRICE_PREDICATE
            + SalonSearchSql.STATIC_ORDER_LIMIT_TAIL
            + SalonSearchSql.STATIC_NAME_PREVIEW_LATERAL
            + SalonSearchSql.STATIC_MATCHED_NAMES_LATERAL
            + SalonSearchSql.STATIC_OUTER_ORDER_BY,
            nativeQuery = true)
    List<SalonSearchProjection> findActiveByDistrictIdAsProjection(
            @Param("districtId") UUID districtId,
            @Param("category") String category,
            @Param("q0") String q0,
            @Param("q1") String q1,
            @Param("q2") String q2,
            @Param("q3") String q3,
            @Param("minPrice") java.math.BigDecimal minPrice,
            @Param("maxPrice") java.math.BigDecimal maxPrice,
            @Param("sortMode") String sortMode,
            @Param("limit") int limit,
            @Param("offset") long offset,
            @Param(com.beautica.master.repository.MasterBookabilitySql.TODAY_PARAM) java.time.LocalDate today,
            @Param(SalonSearchSql.STRICT_ASSIGNMENT_IDS_PARAM) UUID[] strictAssignmentIds
    );

    /**
     * No-price-bound variant of {@link #findActiveByDistrictIdAsProjection}
     * (HIGH PERF gate). Identical apart from omitting the price band-overlap
     * predicate — the price-range LATERAL still runs because
     * {@code priceMin}/{@code priceMax} are display columns on
     * {@link SalonSearchProjection}. {@link SearchService} dispatches here when
     * {@code minPrice == null && maxPrice == null}.
     *
     * <p>The gate used to be about the separate {@code countQuery}: the priced
     * overload's count re-ran the per-salon price LATERAL, the no-price one did not.
     * There is no second statement any more ({@code COUNT(*) OVER()} — see
     * {@link SalonSearchSql}), so the two overloads now differ only in the two
     * band-overlap lines, and the gate survives purely to keep those out of the
     * plan when no price filter was supplied.</p>
     *
     * @param districtId resolved discovery district id (never {@code null})
     */
    @Query(value = SalonSearchSql.STATIC_PROJECTION_HEAD
            + SalonSearchSql.STATIC_DISTRICT_PREDICATE
            + SalonSearchSql.STATIC_Q_GROUP_PREDICATE
            + SalonSearchSql.STATIC_ORDER_LIMIT_TAIL
            + SalonSearchSql.STATIC_NAME_PREVIEW_LATERAL
            + SalonSearchSql.STATIC_MATCHED_NAMES_LATERAL
            + SalonSearchSql.STATIC_OUTER_ORDER_BY,
            nativeQuery = true)
    List<SalonSearchProjection> findActiveByDistrictIdNoPriceAsProjection(
            @Param("districtId") UUID districtId,
            @Param("category") String category,
            @Param("q0") String q0,
            @Param("q1") String q1,
            @Param("q2") String q2,
            @Param("q3") String q3,
            @Param("sortMode") String sortMode,
            @Param("limit") int limit,
            @Param("offset") long offset,
            @Param(com.beautica.master.repository.MasterBookabilitySql.TODAY_PARAM) java.time.LocalDate today,
            @Param(SalonSearchSql.STRICT_ASSIGNMENT_IDS_PARAM) UUID[] strictAssignmentIds
    );

    /**
     * Active salons in a specific discovery city (city-only branch of the
     * Phase 10.5 FK location filter — a districted city without a resolved
     * district widens to city level on the read side).
     *
     * <p><b>Plan shape (Phase 10.8, MEDIUM-1):</b> a single-column equality on
     * {@code city_id} under a constant {@code is_active = true}, SARGable and
     * index-served by {@code idx_salons_city_id} (V54) at any scale.
     * {@link SearchService#searchSalons} dispatches here when no district was
     * resolved but a cityId is present; the caller never passes {@code null}.
     *
     * <p><b>§E — search path MUST use the projection overload.</b>
     * {@link SearchService} must call
     * {@link #findActiveByCityIdAsProjection}.
     * This full-entity overload remains for non-search callers.
     *
     * @param cityId resolved discovery city id (never {@code null})
     */
    @Query("""
            SELECT s FROM Salon s
            WHERE s.isActive = true
              AND s.cityId = :cityId
            """)
    Page<Salon> findActiveByCityId(
            @Param("cityId") UUID cityId,
            Pageable pageable
    );

    /**
     * Projection overload of {@link #findActiveByCityId}: fetches only the
     * columns needed for salon discovery plus the bookable price band and
     * category-scoped {@code serviceNames} preview.
     *
     * <p>Used exclusively by {@link SearchService#findSalonsByLocation}.
     *
     * @param cityId resolved discovery city id (never {@code null})
     */
    @Query(value = SalonSearchSql.STATIC_PROJECTION_HEAD
            + SalonSearchSql.STATIC_CITY_PREDICATE
            + SalonSearchSql.STATIC_Q_GROUP_PREDICATE
            + SalonSearchSql.STATIC_PRICE_PREDICATE
            + SalonSearchSql.STATIC_ORDER_LIMIT_TAIL
            + SalonSearchSql.STATIC_NAME_PREVIEW_LATERAL
            + SalonSearchSql.STATIC_MATCHED_NAMES_LATERAL
            + SalonSearchSql.STATIC_OUTER_ORDER_BY,
            nativeQuery = true)
    List<SalonSearchProjection> findActiveByCityIdAsProjection(
            @Param("cityId") UUID cityId,
            @Param("category") String category,
            @Param("q0") String q0,
            @Param("q1") String q1,
            @Param("q2") String q2,
            @Param("q3") String q3,
            @Param("minPrice") java.math.BigDecimal minPrice,
            @Param("maxPrice") java.math.BigDecimal maxPrice,
            @Param("sortMode") String sortMode,
            @Param("limit") int limit,
            @Param("offset") long offset,
            @Param(com.beautica.master.repository.MasterBookabilitySql.TODAY_PARAM) java.time.LocalDate today,
            @Param(SalonSearchSql.STRICT_ASSIGNMENT_IDS_PARAM) UUID[] strictAssignmentIds
    );

    /**
     * No-price-bound variant of {@link #findActiveByCityIdAsProjection}
     * (HIGH PERF gate). Plain {@code COUNT(*)} count query (no LATERAL) for the
     * common no-price-filter path; the data query keeps the LATERAL because the
     * price band is a display column. {@link SearchService} dispatches here when
     * both price bounds are null.
     *
     * @param cityId resolved discovery city id (never {@code null})
     */
    @Query(value = SalonSearchSql.STATIC_PROJECTION_HEAD
            + SalonSearchSql.STATIC_CITY_PREDICATE
            + SalonSearchSql.STATIC_Q_GROUP_PREDICATE
            + SalonSearchSql.STATIC_ORDER_LIMIT_TAIL
            + SalonSearchSql.STATIC_NAME_PREVIEW_LATERAL
            + SalonSearchSql.STATIC_MATCHED_NAMES_LATERAL
            + SalonSearchSql.STATIC_OUTER_ORDER_BY,
            nativeQuery = true)
    List<SalonSearchProjection> findActiveByCityIdNoPriceAsProjection(
            @Param("cityId") UUID cityId,
            @Param("category") String category,
            @Param("q0") String q0,
            @Param("q1") String q1,
            @Param("q2") String q2,
            @Param("q3") String q3,
            @Param("sortMode") String sortMode,
            @Param("limit") int limit,
            @Param("offset") long offset,
            @Param(com.beautica.master.repository.MasterBookabilitySql.TODAY_PARAM) java.time.LocalDate today,
            @Param(SalonSearchSql.STRICT_ASSIGNMENT_IDS_PARAM) UUID[] strictAssignmentIds
    );

    /**
     * All active salons (no-locality-filter branch of the Phase 10.5 FK
     * location filter — both cityId and districtId resolved to {@code null}).
     *
     * <p><b>Plan shape (Phase 10.8, MEDIUM-1):</b> a single constant predicate
     * {@code is_active = true} with no locality column reference — no
     * non-SARGable OR-chain. Spring Data derives the matching {@code COUNT(*)}
     * companion. {@link SearchService#searchSalons} dispatches here only when
     * no locality filter was supplied.
     *
     * <p><b>§E — search path MUST use the projection overload.</b>
     * {@link SearchService} must call
     * {@link #findByIsActiveTrueAsProjection}.
     * This full-entity overload remains for non-search callers.
     */
    Page<Salon> findByIsActiveTrue(Pageable pageable);

    /**
     * Projection overload of {@link #findByIsActiveTrue}: fetches only the
     * columns needed for salon discovery plus the bookable price band and
     * category-scoped {@code serviceNames} preview.
     *
     * <p>Used exclusively by {@link SearchService#findSalonsByLocation}.
     */
    @Query(value = SalonSearchSql.STATIC_PROJECTION_HEAD
            + SalonSearchSql.STATIC_Q_GROUP_PREDICATE
            + SalonSearchSql.STATIC_PRICE_PREDICATE
            + SalonSearchSql.STATIC_ORDER_LIMIT_TAIL
            + SalonSearchSql.STATIC_NAME_PREVIEW_LATERAL
            + SalonSearchSql.STATIC_MATCHED_NAMES_LATERAL
            + SalonSearchSql.STATIC_OUTER_ORDER_BY,
            nativeQuery = true)
    List<SalonSearchProjection> findByIsActiveTrueAsProjection(
            @Param("q0") String q0,
            @Param("q1") String q1,
            @Param("q2") String q2,
            @Param("q3") String q3,
            @Param("minPrice") java.math.BigDecimal minPrice,
            @Param("maxPrice") java.math.BigDecimal maxPrice,
            @Param("category") String category,
            @Param("sortMode") String sortMode,
            @Param("limit") int limit,
            @Param("offset") long offset,
            @Param(com.beautica.master.repository.MasterBookabilitySql.TODAY_PARAM) java.time.LocalDate today,
            @Param(SalonSearchSql.STRICT_ASSIGNMENT_IDS_PARAM) UUID[] strictAssignmentIds
    );

    /**
     * No-price-bound variant of {@link #findByIsActiveTrueAsProjection}
     * (HIGH PERF gate). Plain {@code COUNT(*)} count query (no LATERAL) for the
     * common no-price-filter path; the data query keeps the LATERAL because the
     * price band is a display column. {@link SearchService} dispatches here when
     * both price bounds are null and no locality filter was supplied.
     */
    @Query(value = SalonSearchSql.STATIC_PROJECTION_HEAD
            + SalonSearchSql.STATIC_Q_GROUP_PREDICATE
            + SalonSearchSql.STATIC_ORDER_LIMIT_TAIL
            + SalonSearchSql.STATIC_NAME_PREVIEW_LATERAL
            + SalonSearchSql.STATIC_MATCHED_NAMES_LATERAL
            + SalonSearchSql.STATIC_OUTER_ORDER_BY,
            nativeQuery = true)
    List<SalonSearchProjection> findByIsActiveTrueNoPriceAsProjection(
            @Param("q0") String q0,
            @Param("q1") String q1,
            @Param("q2") String q2,
            @Param("q3") String q3,
            @Param("category") String category,
            @Param("sortMode") String sortMode,
            @Param("limit") int limit,
            @Param("offset") long offset,
            @Param(com.beautica.master.repository.MasterBookabilitySql.TODAY_PARAM) java.time.LocalDate today,
            @Param(SalonSearchSql.STRICT_ASSIGNMENT_IDS_PARAM) UUID[] strictAssignmentIds
    );

    // ── Phase 376 — salon booking slug (beautica.app/book/s/{slug}) ─────────────────────────────

    /** Generator uniqueness probe for salon slugs (separate namespace from masters, D2). */
    boolean existsByBookingSlug(String bookingSlug);

    /**
     * Phase 392 — the miss-path probe of the salon-scoped guest routes: is {@code bookingSlug} the live slug of
     * an ACTIVE salon? Lets {@code SalonGuestMasterResolver} tell "salon gone" (→ 410 / 404) apart from
     * "salon live, master not in it" (→ 404) without hydrating the salon. Runs only after the master lookup
     * missed.
     */
    boolean existsByBookingSlugAndIsActiveTrue(String bookingSlug);

    /**
     * Resolves a public salon slug to its ACTIVE salon's public-page columns (phase 377,
     * {@code GET /book/s/{slug}/info}) in ONE statement — a projection, never the {@code Salon} entity
     * (376 audit: the page needs seven columns, and the entity drags owner proxy + every column). An
     * inactive salon's slug resolves to nothing, so its page 404s (D2). Backed by the unique partial
     * index {@code idx_salons_booking_slug} (V200).
     */
    @Query("SELECT s.id AS id, s.name AS name, s.city AS city, s.avatarUrl AS avatarUrl, "
            + "s.coverImageUrl AS coverImageUrl, s.avgRating AS avgRating, s.reviewCount AS reviewCount, "
            + "s.region AS region, s.street AS street, s.buildingNo AS buildingNo, s.address AS address, "
            + "s.updatedAt AS updatedAt, s.description AS description, s.locationNote AS locationNote "
            + "FROM Salon s WHERE s.bookingSlug = :slug AND s.isActive = true")
    Optional<SalonBookingPageRow> findBookingPageRowBySlug(@Param("slug") String slug);

    /** Row of {@link #findBookingPageRowBySlug} — the public salon booking page's salon columns. */
    interface SalonBookingPageRow {
        UUID getId();

        String getName();

        String getCity();

        String getAvatarUrl();

        String getCoverImageUrl();

        java.math.BigDecimal getAvgRating();

        int getReviewCount();

        String getRegion();

        String getStreet();

        String getBuildingNo();

        /** Legacy free-text address; only used as the {@code street} fallback (phase 380 D7). */
        String getAddress();

        java.time.Instant getUpdatedAt();

        /** Phase 384 — the "about" text, exactly as {@code PublicSalonResponse.description}. */
        String getDescription();

        /** Phase 384 — as {@code PublicSalonResponse.locationNote}. */
        String getLocationNote();
    }

    /**
     * Phase 384 — the id of the ACTIVE salon behind a public salon slug: the visibility rule of
     * {@link #findBookingPageRowBySlug} as one scalar statement, for {@code GET /book/s/{slug}/reviews}, which
     * needs the id only.
     */
    @Query("SELECT s.id AS id, s.reviewCount AS reviewCount FROM Salon s WHERE s.bookingSlug = :slug AND s.isActive = true")
    Optional<com.beautica.common.ReviewTarget> findActiveReviewTargetByBookingSlug(@Param("slug") String slug);

    /**
     * Phase 376 audit — serialises every salon-slug WRITER on the candidate value: a transaction-scoped
     * advisory lock per candidate ({@code pg_advisory_xact_lock}, seed {@value #BOOKING_SLUG_LOCK_SEED}),
     * taken in sorted order (deadlock-free between batches) and released only at COMMIT/ROLLBACK. Both
     * writers — {@code SalonService#createSalon} (one candidate, inside its own transaction) and the
     * batched lazy issue {@code BookingSlugService#issueMissingSalonSlugs} — take it BEFORE the existence
     * probe, so a probe that reports a candidate free stays true until the writer commits: two writers can
     * never both pick the same slug, and the {@code idx_salons_booking_slug} INSERT/UPDATE cannot collide.
     * The probe must be a SEPARATE statement issued after this one (READ COMMITTED: a statement's snapshot
     * is taken at its start, so a probe folded into the lock statement would miss a row committed while
     * waiting for the lock). Native: {@code pg_advisory_xact_lock} returns {@code void}, hence the count.
     *
     * <p><b>3s {@code lock_timeout}, fused into the same round trip</b> (376 audit cycle 2) — the
     * target-list shape of {@code BookingRepository#acquireAdvisoryLockWithTimeout}: {@code set_config}
     * sits BEFORE {@code pg_advisory_xact_lock} in the target list, so it is evaluated first (pinned by
     * {@code AdvisoryLockFusionOrderIT}); both are volatile, so they run after the {@code ORDER BY}
     * and the locks are still taken in sorted order. A wait beyond it fails with {@code 55P03} →
     * {@code CannotAcquireLockException} → 409 via {@code GlobalExceptionHandler#handlePessimisticLockingFailure}.
     *
     * <p>{@code MANDATORY}: an advisory xact lock taken outside a transaction is released at once, so a
     * caller without one would get no serialisation at all — fail loudly instead.
     *
     * <p><b>The 3s {@code lock_timeout} outlives this statement</b> (376 security audit, INFO — accepted):
     * {@code set_config(..., true)} is transaction-local, so it stays in force for the REST of the caller's
     * transaction. In {@code SalonService#createSalon} (via {@code BookingSlugService#generateSalonSlug})
     * every later lock wait in that transaction is bounded to 3s too and fails fast with 409 instead of
     * queueing. Accepted: the perf audit confirmed only already-held locks follow there, so no
     * legitimate wait is cut short. Re-check this if a new lock is added after slug generation.
     *
     * <p>Array parameters (not collections): Hibernate expands a collection inside {@code ARRAY[...]} to a
     * row constructor {@code (?,?)}, which Postgres cannot cast to an array.
     *
     * @return the number of locks taken (= distinct candidates)
     */
    @Transactional(propagation = Propagation.MANDATORY)
    @QueryHints(@QueryHint(name = HibernateHints.HINT_NATIVE_SPACES, value = "salons"))
    @Query(value = "SELECT count(*) FROM (SELECT set_config('lock_timeout', '3s', true), "
            + "pg_advisory_xact_lock(hashtextextended(c, " + BOOKING_SLUG_LOCK_SEED + ")) "
            + "FROM unnest(CAST(:slugs AS text[])) AS c ORDER BY c) AS l",
            nativeQuery = true)
    long lockBookingSlugCandidates(@Param("slugs") String[] slugs);

    /** Advisory-lock seed of the salon booking-slug namespace (0–3 are taken by booking/service locks). */
    int BOOKING_SLUG_LOCK_SEED = 4;

    /** Batched generator probe: which of {@code slugs} are already stored on some salon. */
    @Query("SELECT s.bookingSlug FROM Salon s WHERE s.bookingSlug IN :slugs")
    List<String> findExistingBookingSlugs(@Param("slugs") Collection<String> slugs);

    /**
     * Phase 376 audit — locks the caller's still-slugless salons (in id order so two concurrent batches over
     * overlapping salons cannot deadlock) and returns their ids. A salon a concurrent call issued meanwhile
     * is excluded (re-checked on the committed row version) and its slug is re-read via
     * {@link #findBookingSlugsByIds}.
     *
     * <p><b>{@code FOR NO KEY UPDATE}, not {@code FOR UPDATE}</b> (376 audit cycle 2) — the convention of
     * {@link #findByIdForUpdate}: {@code booking_slug} is no key column ({@code idx_salons_booking_slug} is a
     * partial unique index, which FK lock strength ignores), so FK inserts referencing the salon are never
     * blocked, while two issuers still serialise ({@code NO KEY UPDATE} conflicts with itself).
     *
     * <p><b>3s {@code lock_timeout}, fused</b> — the same {@code CROSS JOIN (SELECT set_config(...))
     * lock_cfg} join-source shape as {@link #findByIdForUpdate}; {@code 55P03} → 409. {@code MANDATORY}: a
     * row lock outside a transaction is released at once.
     *
     * <p>Phase 378 D4: a REVOKED salon ({@code booking_link_revoked_at} set) is never locked, so the share path
     * never re-issues its slug; only an explicit regenerate clears the flag. A salon revoked concurrently drops
     * out on the committed row version and is simply absent from the caller's result.
     *
     * <p>Like {@link #lockBookingSlugCandidates}, the transaction-local 3s {@code lock_timeout} stays in force
     * for the rest of the caller's transaction ({@code BookingSlugService#issueMissingSalonSlugs}), bounding
     * its later lock waits too — accepted (376 security audit, INFO): only already-held locks follow.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    @QueryHints(@QueryHint(name = HibernateHints.HINT_NATIVE_SPACES, value = "salons"))
    @Query(value = """
            SELECT s.id FROM salons s
            CROSS JOIN (SELECT set_config('lock_timeout', '3s', true)) lock_cfg
            WHERE s.id IN (:salonIds) AND s.booking_slug IS NULL AND s.booking_link_revoked_at IS NULL
            ORDER BY s.id
            FOR NO KEY UPDATE OF s
            """, nativeQuery = true)
    List<UUID> lockSalonIdsWithoutBookingSlug(@Param("salonIds") Collection<UUID> salonIds);

    /**
     * Phase 376 audit — writes every allocated slug in ONE statement ({@code salonIds[i]} gets
     * {@code slugs[i]}), still only where the row has none ({@code booking_slug IS NULL}, belt and braces
     * behind {@link #lockSalonIdsWithoutBookingSlug}). Native, because {@code Salon.bookingSlug} is
     * {@code updatable = false}.
     *
     * @return the number of rows written
     */
    @Modifying
    @QueryHints(@QueryHint(name = HibernateHints.HINT_NATIVE_SPACES, value = "salons"))
    @Query(value = "UPDATE salons s SET booking_slug = v.slug "
            + "FROM unnest(CAST(:salonIds AS uuid[]), CAST(:slugs AS text[])) AS v(id, slug) "
            + "WHERE s.id = v.id AND s.booking_slug IS NULL AND s.booking_link_revoked_at IS NULL",
            nativeQuery = true)
    int assignBookingSlugsIfAbsent(@Param("salonIds") UUID[] salonIds, @Param("slugs") String[] slugs);

    /**
     * The CURRENT committed slugs of {@code salonIds} (concurrent issuers' winners), read straight from the
     * table in ONE statement (376 audit cycle 2). A salon that no longer exists, or still has no slug, is
     * simply absent from the result.
     */
    @QueryHints(@QueryHint(name = HibernateHints.HINT_NATIVE_SPACES, value = "salons"))
    @Query(value = """
            SELECT id AS "id", booking_slug AS "bookingSlug" FROM salons
            WHERE id = ANY(CAST(:salonIds AS uuid[])) AND booking_slug IS NOT NULL
            """, nativeQuery = true)
    List<SalonSlugRow> findBookingSlugsByIds(@Param("salonIds") UUID[] salonIds);

    /** Row of {@link #findBookingSlugsByIds}. */
    interface SalonSlugRow {
        UUID getId();

        String getBookingSlug();
    }

    /**
     * Row of the caller-scoped booking-link reads below — no entity, no association to initialise.
     * {@code revoked} (phase 378 D4/D15) reads the unmapped {@code booking_link_revoked_at}, hence native SQL.
     */
    interface SalonBookingLinkRow {
        UUID getId();

        String getName();

        String getBookingSlug();

        Boolean getRevoked();

        default boolean revoked() {
            return Boolean.TRUE.equals(getRevoked());
        }
    }

    /**
     * Every ACTIVE salon the owner owns, in ONE statement, ordered by name in the Ukrainian alphabet (the link-list order).
     * Bounded by {@code SalonService.MAX_ACTIVE_SALONS_PER_OWNER}; backed by the V46 partial index
     * {@code idx_salons_owner_active_created}. Native since phase 378 (the revoke flag is unmapped).
     */
    @Query(value = """
            SELECT s.id AS "id", s.name AS "name", s.booking_slug AS "bookingSlug",
                   (s.booking_link_revoked_at IS NOT NULL) AS "revoked"
              FROM salons s
             WHERE s.owner_id = :ownerId AND s.is_active = true
             ORDER BY s.name COLLATE "uk-x-icu", s.id
            """, nativeQuery = true)
    List<SalonBookingLinkRow> findBookingLinkRowsByOwnerId(@Param("ownerId") UUID ownerId);

    /**
     * The ACTIVE salon a {@code SALON_ADMIN} is bound to ({@code users.salon_id}, the same assignment
     * {@code AuthorizationService#adminBelongsToSalon} reads), in ONE statement. The role predicate
     * runs against the stored row, so a stale token role cannot borrow another user's salon binding.
     * Native since phase 378 (the revoke flag is unmapped).
     */
    @Query(value = """
            SELECT s.id AS "id", s.name AS "name", s.booking_slug AS "bookingSlug",
                   (s.booking_link_revoked_at IS NOT NULL) AS "revoked"
              FROM salons s
             WHERE s.is_active = true
               AND s.id IN (SELECT u.salon_id FROM users u WHERE u.id = :userId AND u.role = 'SALON_ADMIN')
            """, nativeQuery = true)
    List<SalonBookingLinkRow> findBookingLinkRowsByAdminUserId(@Param("userId") UUID userId);

    /**
     * Phase 378 — the one salon a regenerate / revoke acts on: name, owner, activity, live slug and revoke
     * flag in ONE statement (any activity, so the service can answer 404 for an inactive salon only AFTER
     * the membership check — a foreign salon is always 403, never an existence oracle).
     */
    @Query(value = """
            SELECT s.id AS "id", s.name AS "name", s.owner_id AS "ownerId", s.is_active AS "active",
                   s.booking_slug AS "bookingSlug", (s.booking_link_revoked_at IS NOT NULL) AS "revoked"
              FROM salons s WHERE s.id = :salonId
            """, nativeQuery = true)
    Optional<SalonBookingLinkStateRow> findBookingLinkStateById(@Param("salonId") UUID salonId);

    /** Row of {@link #findBookingLinkStateById}. */
    interface SalonBookingLinkStateRow extends SalonBookingLinkRow {
        UUID getOwnerId();

        Boolean getActive();
    }

    /**
     * Phase 378 D7/D11a — salon regenerate: compare-and-swap twin of
     * {@code MasterRepository#replaceBookingSlug} ({@code expected} is {@code ""} for "no slug", never
     * {@code null}). Clears the revoke flag. Fused 3s {@code lock_timeout} (same shape as the master twin).
     *
     * @return 1 on success, 0 when the stored slug no longer equals {@code expected} (→ 409)
     */
    @Modifying
    @QueryHints(@QueryHint(name = HibernateHints.HINT_NATIVE_SPACES, value = "salons"))
    @Query(value = """
            UPDATE salons
               SET booking_slug = :newSlug,
                   booking_link_revoked_at = NULL
              FROM (SELECT set_config('lock_timeout', '3s', true)) AS lock_cfg
             WHERE salons.id = :salonId
               AND COALESCE(salons.booking_slug, '') = :expected
            """, nativeQuery = true)
    int replaceBookingSlug(
            @Param("salonId") UUID salonId, @Param("expected") String expected, @Param("newSlug") String newSlug);

    /**
     * Phase 378 D7/D11a — salon revoke: clears the slug and stamps the revoke flag (kept when already set).
     *
     * @return 1 on success, 0 when the stored slug no longer equals {@code expected} (→ 409)
     */
    @Modifying
    @QueryHints(@QueryHint(name = HibernateHints.HINT_NATIVE_SPACES, value = "salons"))
    @Query(value = """
            UPDATE salons
               SET booking_slug = NULL,
                   booking_link_revoked_at = COALESCE(salons.booking_link_revoked_at, :revokedAt)
              FROM (SELECT set_config('lock_timeout', '3s', true)) AS lock_cfg
             WHERE salons.id = :salonId
               AND COALESCE(salons.booking_slug, '') = :expected
            """, nativeQuery = true)
    int revokeBookingSlug(
            @Param("salonId") UUID salonId, @Param("expected") String expected,
            @Param("revokedAt") java.time.Instant revokedAt);

    /**
     * The subset of {@code salonIds} that is bookable, in ONE statement — the salon analogue of
     * {@code MasterRepository#findSearchBookability}. Reads the single shared rule
     * {@link com.beautica.master.repository.MasterBookabilitySql#BOOKABLE_SALON_S} (active salon with
     * ≥1 active bookable master) that discovery search and favourites list salons by.
     */
    @Query(value = "SELECT s.id FROM salons s WHERE s.id IN (:salonIds) AND s.is_active = true AND"
            + com.beautica.master.repository.MasterBookabilitySql.BOOKABLE_SALON_S,
            nativeQuery = true)
    List<UUID> findBookableSalonIds(
            @Param("salonIds") Collection<UUID> salonIds,
            @Param(com.beautica.master.repository.MasterBookabilitySql.TODAY_PARAM) java.time.LocalDate today);

    /**
     * Phase 415 — the salon's owner plus its active admins, as ids, in one statement and without loading a
     * {@code Salon} or {@code User} entity (the author recipients of removed salon content; same admin rule as
     * {@code UserRepository#findBySalonIdAndRoleAndIsActiveTrue}). Empty for an unknown or closed
     * ({@code is_active = false}) salon: a closed salon notifies nobody (audit-fix SEC 4).
     */
    @Query(value = """
            SELECT s.owner_id FROM salons s WHERE s.id = :salonId AND s.is_active
            UNION
            SELECT u.id FROM users u
              JOIN salons s ON s.id = u.salon_id
             WHERE s.id = :salonId AND s.is_active AND u.role = 'SALON_ADMIN' AND u.is_active
            """, nativeQuery = true)
    List<UUID> findOwnerAndActiveAdminIds(@Param("salonId") UUID salonId);
}
