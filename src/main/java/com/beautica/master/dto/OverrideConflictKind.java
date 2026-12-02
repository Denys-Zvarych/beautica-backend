package com.beautica.master.dto;

import com.beautica.master.entity.ScheduleExceptionKind;

/**
 * Phase 580: the intended change a {@code POST /overrides/conflicts} preview judges. The two override kinds mirror
 * {@link ScheduleExceptionKind}; {@link #CLEAR} ("Повернути до графіка", SCH-51) is request-only — it is never a
 * stored override kind, which is why it lives here and not on the persisted enum (whose exact constants are pinned
 * by {@code ScheduleExceptionKindLedgerTest} and consumed by the search SQL).
 */
public enum OverrideConflictKind {
    DAY_OFF,
    CUSTOM_HOURS,
    CLEAR;

    /** The override kind this maps to, or {@code null} for {@link #CLEAR}. */
    public ScheduleExceptionKind toScheduleExceptionKind() {
        return switch (this) {
            case DAY_OFF -> ScheduleExceptionKind.DAY_OFF;
            case CUSTOM_HOURS -> ScheduleExceptionKind.CUSTOM_HOURS;
            case CLEAR -> null;
        };
    }

    public static OverrideConflictKind of(ScheduleExceptionKind kind) {
        return kind == null ? null : valueOf(kind.name());
    }
}
