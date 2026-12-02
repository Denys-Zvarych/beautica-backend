package com.beautica.common.exception;

/**
 * B582 (SCH-54) — the stable, branchable reason a weekly-template write (POST/PUT {@code /weekly-schedules})
 * was rejected with a 400. The enum name is the wire value of {@code data.code}; nothing else (no bound
 * values, no dates) ever accompanies it.
 */
public enum ScheduleErrorCode {
    SCHEDULE_WINDOW_OVERLAP,
    SCHEDULE_RANGE_START_PAST,
    SCHEDULE_RANGE_END_TOO_FAR,
    SCHEDULE_RANGE_INVERTED,
    SCHEDULE_DAY_INVALID
}
