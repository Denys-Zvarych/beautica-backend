package com.beautica.clientnote.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

/**
 * Who wrote a note (CLI-108, CLI-123). For an independent master the author is always the viewer, {@code left} and
 * {@code isOwner} are {@code false}. In a salon the author is the performing master: {@code left} once the master row
 * is detached, inactive or moved to another salon (D4), {@code isOwner} for the owner's own notes (the owner-as-master row).
 */
public record ClientNoteAuthorResponse(
        @Schema(nullable = true, description = "null once the author's account is gone")
        UUID userId,
        String fullName,
        @Schema(description = "true when the author has left the salon (detached, deactivated or moved away)")
        boolean left,
        @JsonProperty("isOwner")
        @Schema(description = "true when the author is the salon owner (the owner-as-master row)")
        boolean isOwner
) {
}
