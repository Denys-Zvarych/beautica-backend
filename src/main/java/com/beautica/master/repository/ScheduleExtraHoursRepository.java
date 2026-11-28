package com.beautica.master.repository;

import com.beautica.master.entity.ScheduleExtraHours;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Phase 561: data access for {@link ScheduleExtraHours}. Graph-only finders (Anti-Bug §E): every one fetch-joins
 * both child collections in the ONE statement, so no caller can lazy-load them (no N+1, no
 * {@code LazyInitializationException}). Both collections are {@code Set}s and only one is non-empty per row, so
 * the double fetch-join never multiplies rows. Unscoped by design — the service enforces ownership first.
 */
public interface ScheduleExtraHoursRepository extends JpaRepository<ScheduleExtraHours, UUID> {

    @Query("""
            SELECT e FROM ScheduleExtraHours e
            LEFT JOIN FETCH e.intervals
            LEFT JOIN FETCH e.times
            WHERE e.master.id = :masterId
              AND e.date = :date
            """)
    Optional<ScheduleExtraHours> findByMasterIdAndDate(
            @Param("masterId") UUID masterId, @Param("date") LocalDate date);

    /** One statement per range (no per-date round-trip), children fetch-joined. */
    @Query("""
            SELECT e FROM ScheduleExtraHours e
            LEFT JOIN FETCH e.intervals
            LEFT JOIN FETCH e.times
            WHERE e.master.id = :masterId
              AND e.date BETWEEN :from AND :to
            ORDER BY e.date ASC
            """)
    List<ScheduleExtraHours> findByMasterIdAndDateBetween(
            @Param("masterId") UUID masterId, @Param("from") LocalDate from, @Param("to") LocalDate to);

    /**
     * The multi-master sibling for the batched resolver ({@code MasterScheduleService#reduceEffectiveRangeBatch}):
     * every master's extras for the window in ONE statement, however many masters.
     */
    @Query("""
            SELECT e FROM ScheduleExtraHours e
            LEFT JOIN FETCH e.intervals
            LEFT JOIN FETCH e.times
            WHERE e.master.id IN :masterIds
              AND e.date BETWEEN :from AND :to
            ORDER BY e.master.id, e.date ASC
            """)
    List<ScheduleExtraHours> findByMasterIdsAndDateBetween(
            @Param("masterIds") Collection<UUID> masterIds,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to);
}
