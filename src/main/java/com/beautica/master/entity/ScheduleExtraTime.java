package com.beautica.master.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalTime;
import java.util.UUID;

/**
 * Phase 561: one discrete bookable start time of an {@link WeekdayMode#EXPLICIT_TIMES}
 * {@link ScheduleExtraHours} row. Mirrors {@link OverrideDiscreteTime}: a POINT, not a span, so the
 * no-cross-midnight contract holds by construction; de-duplication is a DB constraint ({@code uq_extra_time}).
 */
@Entity
@Table(name = "schedule_extra_hours_times")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ScheduleExtraTime {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "extra_id", nullable = false)
    private ScheduleExtraHours extra;

    @Column(name = "slot_time", nullable = false)
    private LocalTime slotTime;

    static ScheduleExtraTime of(ScheduleExtraHours extra, LocalTime slotTime) {
        ScheduleExtraTime time = new ScheduleExtraTime();
        time.extra = extra;
        time.slotTime = slotTime;
        return time;
    }
}
