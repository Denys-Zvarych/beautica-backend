package com.beautica.master.dto;

import com.beautica.common.exception.ScheduleErrorCode;

/**
 * B582: the {@code data} of the 400 for a rejected weekly-template write — {@code code} is the
 * {@link ScheduleErrorCode} name the mobile editor branches on.
 */
public record ScheduleErrorResponse(ScheduleErrorCode code) {
}
