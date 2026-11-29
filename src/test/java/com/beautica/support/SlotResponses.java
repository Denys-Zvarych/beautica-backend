package com.beautica.support;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;

/** Parses the {@code data} node of a {@code GET /masters/{id}/slots} response shared by the slot ITs. */
public final class SlotResponses {

    private SlotResponses() {
    }

    public static List<ZonedDateTime> startsAt(JsonNode data) {
        List<ZonedDateTime> starts = new ArrayList<>();
        for (JsonNode slot : data.path("slots")) {
            starts.add(ZonedDateTime.parse(slot.path("startsAt").asText()));
        }
        return starts;
    }
}
