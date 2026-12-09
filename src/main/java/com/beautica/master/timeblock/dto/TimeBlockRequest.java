package com.beautica.master.timeblock.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.OffsetDateTime;

/**
 * Body of {@code POST/PUT /masters/{masterId}/time-blocks} (SCH-71). Instants may carry any offset. The time rules
 * (end after start, end in the future, within the booking horizon, zero seconds) need the clock and are enforced in
 * {@code MasterTimeBlockService}; the description is trimmed and re-checked there (1-200 characters after trimming).
 */
public record TimeBlockRequest(
        @NotNull OffsetDateTime startsAt,
        @NotNull OffsetDateTime endsAt,
        @NotBlank @Size(max = 1000) // raw cap only; the 200-char limit applies to the trimmed value in the service
        @Pattern(regexp = "^[^\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\x7F]*$",
                message = "Description must not contain control characters")
        String description
) {
}
