package com.beautica.master.timeblock.dto;

import com.beautica.master.timeblock.entity.MasterTimeBlock;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/** A calendar note as its provider sees it. Never part of any public or client response (SCH-71). */
public record TimeBlockResponse(UUID id, OffsetDateTime startsAt, OffsetDateTime endsAt, String description) {

    public static TimeBlockResponse from(MasterTimeBlock block) {
        return new TimeBlockResponse(
                block.getId(),
                OffsetDateTime.ofInstant(block.getStartsAt(), ZoneOffset.UTC),
                OffsetDateTime.ofInstant(block.getEndsAt(), ZoneOffset.UTC),
                block.getDescription());
    }
}
