package com.beautica.master.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * OpenAPI declaration of the complete wire shape of the weekly-template {@code 400} (the
 * {@code ApiResponse} envelope with a {@link ScheduleErrorResponse} under {@code data}). Documentation-only —
 * springdoc cannot see {@code GlobalExceptionHandler}, and an annotation cannot carry
 * {@code ApiResponse<ScheduleErrorResponse>}; same pattern as {@code DuplicateServiceErrorResponse}.
 */
@Schema(name = "ScheduleErrorEnvelope",
        description = "400 body when a weekly-template write is rejected. Branch on `data.code`, never on "
                + "`message`.")
public record ScheduleErrorEnvelope(

        @Schema(description = "Always false on this response.", example = "false")
        boolean success,

        @Schema(description = "The stable rejection reason.")
        ScheduleErrorResponse data,

        @Schema(description = "Generic copy. Not branchable.", example = "Invalid request")
        String message) {
}
