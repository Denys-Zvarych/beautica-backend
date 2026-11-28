package com.beautica.master.entity;

import com.beautica.common.AuditableEntity;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.AccessLevel;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Phase 561: «додаткові години» — hours ADDED to one date of one master, stored apart from overrides
 * ({@link ScheduleException}) and weekly templates, so no later override, template or range apply drops them.
 *
 * <p>One row per {@code (master, date)} (DB {@code uq_schedule_extra_hours_master_date}), one {@link #mode}
 * per row: {@link WeekdayMode#INTERVAL} rows carry {@link #getIntervals()} windows, {@link
 * WeekdayMode#EXPLICIT_TIMES} rows carry {@link #getTimes()}. The children hold the canonical (sorted, merged,
 * de-duplicated) set — canonicalisation and the "empty set = row deleted" rule are the service's
 * ({@code ScheduleExtraHoursService}); mode exclusivity is likewise a service invariant (Postgres CHECK cannot
 * look into a child table).
 *
 * <p>Stored as local {@code time} per local {@code date} (Kyiv civil time), exactly like overrides (SCH-08).
 * Both child collections are {@link Set}s so a single {@code LEFT JOIN FETCH} of both is legal (no
 * {@code MultipleBagFetchException}); only one of them is ever non-empty per row, so the join never multiplies.
 *
 * <p>No public setters (project rule): state changes go through {@link #of}, {@link #changeMode}, {@link #clearChildren} and the add methods.
 */
@Entity
@Table(
        name = "schedule_extra_hours",
        indexes = {
                // Mirrors the (master_id, date) lookup index behind uq_schedule_extra_hours_master_date (V272).
                @Index(name = "uq_schedule_extra_hours_master_date", columnList = "master_id, date", unique = true)
        }
)
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ScheduleExtraHours extends AuditableEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "master_id", nullable = false, updatable = false)
    private Master master;

    @Column(nullable = false, updatable = false)
    private LocalDate date;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private WeekdayMode mode;

    /** The staff user who keyed the extras; {@code null} once that user is deleted (ON DELETE SET NULL). */
    @Column(name = "created_by_user_id")
    private UUID createdByUserId;

    @OneToMany(mappedBy = "extra", cascade = CascadeType.ALL, orphanRemoval = true, fetch = FetchType.LAZY)
    private Set<ScheduleExtraInterval> intervals = new LinkedHashSet<>();

    @OneToMany(mappedBy = "extra", cascade = CascadeType.ALL, orphanRemoval = true, fetch = FetchType.LAZY)
    private Set<ScheduleExtraTime> times = new LinkedHashSet<>();

    /** A new, empty extras row; the caller fills it through {@link #addInterval}/{@link #addTime}. */
    public static ScheduleExtraHours of(Master master, LocalDate date, UUID createdByUserId) {
        ScheduleExtraHours extra = new ScheduleExtraHours();
        extra.master = master;
        extra.date = date;
        extra.mode = WeekdayMode.INTERVAL;
        extra.createdByUserId = createdByUserId;
        return extra;
    }

    /**
     * Drops every stored window and time (orphanRemoval queues the DELETEs). The service flushes right after,
     * so the orphan DELETEs reach the DB before the refill's INSERTs — see
     * {@code ScheduleExtraHoursService#replaceStored}.
     */
    public void clearChildren() {
        intervals.clear();
        times.clear();
    }

    /** Sets the row's mode; only the matching child collection is refilled afterwards. */
    public void changeMode(WeekdayMode newMode) {
        this.mode = newMode;
    }

    public void addInterval(LocalTime startTime, LocalTime endTime) {
        intervals.add(ScheduleExtraInterval.of(this, startTime, endTime));
    }

    public void addTime(LocalTime slotTime) {
        times.add(ScheduleExtraTime.of(this, slotTime));
    }
}
