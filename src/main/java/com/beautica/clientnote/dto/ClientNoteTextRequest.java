package com.beautica.clientnote.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Phase 622 (D8) — {@code PUT /api/v1/bookings/{bookingId}/client-note} body: the note text only (photos have their own
 * routes). {@code text} {@code null}/blank clears the text (allowed only while a photo remains, D5); {@code version} is the
 * version of the last response, {@code null} meaning "I expect no note yet". The text is sensitive: {@link #toString()}
 * prints nothing of it. Length (2000) and control-character rules are NOT Bean Validation here: Spring logs the rejected
 * value of a failed {@code @RequestBody} field (BOOK-45 parity), so {@code ClientNoteService} enforces them, in D8 order,
 * with a fixed message.
 */
public record ClientNoteTextRequest(
        @Schema(nullable = true, maxLength = 2000)
        String text,
        @Schema(nullable = true) Long version
) {

    @Override
    public String toString() {
        return "ClientNoteTextRequest[redacted]";
    }
}
