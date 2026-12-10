package com.beautica.clientnote.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

/**
 * Who wrote a note. In phase 622 the author is always the viewing independent master and {@code left} is always
 * {@code false}; both fields exist now so the salon stage (624) adds no field.
 */
public record ClientNoteAuthorResponse(
        @Schema(nullable = true, description = "null once the author's account is gone")
        UUID userId,
        String fullName,
        @Schema(description = "true when the author has left the salon (always false in this release)")
        boolean left
) {
}
