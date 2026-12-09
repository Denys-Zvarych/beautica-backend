package com.beautica.clientnote.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * The booking-detail note block (CLI-109).
 *
 * @param note        this booking's note, or {@code null}
 * @param latestNote  the newest readable note about the same client; only when {@code note} is {@code null}
 * @param notesCount  how many notes about the client the viewer can read
 * @param writable    whether the viewer may add or edit a note on this booking now (CLI-106)
 */
public record ClientNoteBlockResponse(
        @Schema(nullable = true) ClientNoteResponse note,
        @Schema(nullable = true) ClientNoteResponse latestNote,
        int notesCount,
        boolean writable
) {
}
