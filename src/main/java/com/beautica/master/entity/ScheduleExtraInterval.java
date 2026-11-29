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
 * Phase 561: one extra window of an {@link WeekdayMode#INTERVAL} {@link ScheduleExtraHours} row. Mirrors
 * {@link ScheduleExceptionInterval}: wall-clock Kyiv times, single calendar day only
 * ({@code end_time > start_time}, DB {@code chk_extra_interval_order}, SCH-09).
 */
@Entity
@Table(name = "schedule_extra_hours_intervals")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ScheduleExtraInterval {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "extra_id", nullable = false)
    private ScheduleExtraHours extra;

    @Column(name = "start_time", nullable = false)
    private LocalTime startTime;

    @Column(name = "end_time", nullable = false)
    private LocalTime endTime;

    static ScheduleExtraInterval of(ScheduleExtraHours extra, LocalTime startTime, LocalTime endTime) {
        ScheduleExtraInterval interval = new ScheduleExtraInterval();
        interval.extra = extra;
        interval.startTime = startTime;
        interval.endTime = endTime;
        return interval;
    }
}
