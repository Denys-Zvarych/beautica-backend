package com.beautica.master.timeblock.repository;

import com.beautica.master.timeblock.entity.MasterTimeBlock;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Phase 611 data access. Every finder is scoped by {@code masterId}; the service enforces that the caller may reach
 * that master before calling (Anti-Bug §E-4). Window finders are bounded by the caller's window (read window ≤ 93
 * days, slot windows ≤ the booking horizon).
 */
public interface MasterTimeBlockRepository extends JpaRepository<MasterTimeBlock, UUID> {

    /** Notes that have not yet ended — the per-master cap's counter; rides the {@code (master_id, ends_at, ...)} index. */
    long countByMasterIdAndEndsAtAfter(UUID masterId, Instant endsAfter);

    Optional<MasterTimeBlock> findByIdAndMasterId(UUID id, UUID masterId);

    /** Notes overlapping {@code [windowStart, windowEnd)} (half-open), earliest first. Rides the V274 index. */
    @Query("""
            SELECT t FROM MasterTimeBlock t
            WHERE t.masterId = :masterId
              AND t.startsAt < :windowEnd
              AND t.endsAt   > :windowStart
            ORDER BY t.startsAt ASC, t.id ASC
            """)
    List<MasterTimeBlock> findOverlapping(
            @Param("masterId") UUID masterId,
            @Param("windowStart") Instant windowStart,
            @Param("windowEnd") Instant windowEnd);

    /** Slot busy-interval merge for one master: the projection only, no description. */
    @Query("""
            SELECT new com.beautica.master.timeblock.repository.TimeBlockRange(t.masterId, t.startsAt, t.endsAt)
            FROM MasterTimeBlock t
            WHERE t.masterId = :masterId
              AND t.startsAt < :windowEnd
              AND t.endsAt   > :windowStart
            ORDER BY t.startsAt ASC
            """)
    List<TimeBlockRange> findRangesOverlapping(
            @Param("masterId") UUID masterId,
            @Param("windowStart") Instant windowStart,
            @Param("windowEnd") Instant windowEnd);

    /**
     * Batch sibling for the multi-master bookability gate: ONE statement for every requested master, bound as a single
     * {@code uuid[]} (same shape as {@code BookingRepository#findActiveTimeRangesByMasterIdsInRange}). Callers
     * short-circuit an empty array.
     */
    @Query(value = """
            SELECT t.master_id AS masterId, t.starts_at AS startsAt, t.ends_at AS endsAt
            FROM unnest(CAST(:masterIds AS uuid[])) AS req(master_id)
            JOIN master_time_blocks t ON t.master_id = req.master_id
            WHERE t.starts_at < :windowEnd
              AND t.ends_at   > :windowStart
            ORDER BY t.master_id, t.starts_at ASC
            """, nativeQuery = true)
    List<TimeBlockMasterRange> findRangesOverlappingForMasters(
            @Param("masterIds") UUID[] masterIds,
            @Param("windowStart") Instant windowStart,
            @Param("windowEnd") Instant windowEnd);
}
