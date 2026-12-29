package com.beautica.notification.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 710 — outbox rows written before the deploy are read after it, and after a rollback the other way round.
 * This test keeps Jackson 2 on purpose (the D7 script skips files that say so).
 */
@DisplayName("Outbox payload — written by one Jackson version, read by the other")
class OutboxPayloadJacksonVersionsTest {

    private final com.fasterxml.jackson.databind.ObjectMapper jackson2 =
            new com.fasterxml.jackson.databind.ObjectMapper();
    private final JsonMapper jackson3 = JsonMapper.builderWithJackson2Defaults().build();

    private static Map<String, String> payload() {
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("to", "+380501112233");
        payload.put("text", "Запис \uD83D\uDC85 \"о 10:00\"\n\\ кінець");
        payload.put("empty", "");
        payload.put("absent", null);
        return payload;
    }

    @Test
    @DisplayName("should read a Jackson 2 row with Jackson 3")
    void should_readOldRow_when_writtenByJackson2() throws Exception {
        String row = jackson2.writeValueAsString(payload());

        Map<String, String> read = jackson3.readValue(row,
                new tools.jackson.core.type.TypeReference<Map<String, String>>() { });

        assertThat(read).containsExactlyEntriesOf(payload());
    }

    @Test
    @DisplayName("should read a Jackson 3 row with Jackson 2 (rollback)")
    void should_readNewRow_when_writtenByJackson3() throws Exception {
        String row = jackson3.writeValueAsString(payload());

        Map<String, String> read = jackson2.readValue(row,
                new com.fasterxml.jackson.core.type.TypeReference<Map<String, String>>() { });

        assertThat(read).containsExactlyEntriesOf(payload());
    }
}
