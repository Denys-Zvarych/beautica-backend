package com.beautica.clientnote.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

/** One photo of a client note: its id (for {@code keepPhotoIds}) and a presigned read URL (15 minutes). */
public record ClientNotePhotoResponse(
        UUID id,
        @Schema(description = "Presigned GET URL, valid for 15 minutes (see photoUrlsExpireAt); never a public URL")
        String url
) {

    /** Never print the presigned URL (it is a bearer credential for the image). */
    @Override
    public String toString() {
        return "ClientNotePhotoResponse[id=" + id + "]";
    }
}
