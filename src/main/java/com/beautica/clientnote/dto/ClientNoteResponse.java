package com.beautica.clientnote.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * One client note as the viewing provider reads it (CLI-108). Provider-private: never part of any client-facing
 * payload (CLI-107). {@code text} and the photo URLs are sensitive, so {@link #toString()} prints ids only.
 *
 * @param version            optimistic-concurrency token: send it back on {@code PUT} (D8)
 * @param photoUrlsExpireAt  when the presigned photo URLs stop working (UTC); {@code null} without photos
 * @param editable           whether the viewer may edit or delete it ({@code false} for the owner on a salon master's note and for the admin)
 */
public record ClientNoteResponse(
        UUID id,
        UUID bookingId,
        Instant bookingStartsAt,
        String serviceName,
        String categoryKey,
        @Schema(nullable = true) String text,
        List<ClientNotePhotoResponse> photos,
        @Schema(nullable = true) Instant photoUrlsExpireAt,
        ClientNoteAuthorResponse author,
        boolean editable,
        long version
) {

    @Override
    public String toString() {
        return "ClientNoteResponse[id=" + id + ", bookingId=" + bookingId + "]";
    }
}
