package com.beautica.contract;

import com.beautica.booking.enums.BookingStatus;
import com.beautica.common.ApiResponse;
import com.beautica.common.PageResponse;
import com.beautica.config.JsonConfig;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.json.JsonTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 702 — how the application's {@code ObjectMapper} writes each value type. Serialised to BYTES, as the HTTP
 * converter does: Jackson's byte and char writers treat an emoji differently.
 */
@JsonTest
@ActiveProfiles("test")
@Import(JsonConfig.class)
@ExtendWith(WireGolden.FailAfterRewrite.class)
@DisplayName("Phase 702 — value formats are frozen as wire text before the Boot upgrades")
class WireValueFormatTest {

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    @DisplayName("price scale is kept when BigDecimals are written")
    void should_keepPriceScale_when_bigDecimalsAreWritten() throws IOException {
        assertValues("value-prices", "whole", new BigDecimal("100"), "twoZeros", new BigDecimal("100.00"),
                "half", new BigDecimal("100.50"), "exponent", new BigDecimal("1E+3"), "zero", new BigDecimal("0.00"));
    }

    @Test
    @DisplayName("time formats are kept when temporal values are written")
    void should_keepTimeFormats_when_temporalValuesAreWritten() throws IOException {
        assertValues("value-times",
                "instant", Instant.parse("2035-03-12T08:00:00Z"),
                "instantMillis", Instant.parse("2035-03-12T08:00:00.250Z"),
                "instantNanos", Instant.parse("2035-03-12T08:00:00.000000001Z"),
                "offsetUtc", OffsetDateTime.parse("2035-03-12T08:00:00Z"),
                "offsetMicros", OffsetDateTime.parse("2035-03-12T10:00:00.123456+02:00"),
                "zonedKyiv", ZonedDateTime.of(2035, 7, 1, 10, 0, 0, 0, ZoneId.of("Europe/Kyiv")),
                "localDate", LocalDate.parse("2035-03-12"),
                "localTime", LocalTime.of(9, 0),
                "localTimeSeconds", LocalTime.of(9, 0, 5),
                "localDateTime", LocalDateTime.of(2035, 3, 12, 9, 30));
    }

    @Test
    @DisplayName("text, enum, null and empty forms are kept")
    void should_keepTextEnumNullAndEmptyForms_when_written() throws IOException {
        assertValues("value-text-enum-empty",
                "status", BookingStatus.CONFIRMED,
                "nothing", null,
                "emptyList", List.of(),
                "emptyMap", Map.of(),
                "ukrainian", "Їжак, ґанок, об’єм — «Манікюр»",
                "emoji", "Нігті 💅✨",
                "escapes", "a/b \"c\" \\ \n \u2028 <x>");
    }

    @Test
    @DisplayName("envelope shapes are kept when wrappers are written")
    void should_keepEnvelopeShapes_when_wrappersAreWritten() throws IOException {
        assertValues("value-envelopes",
                "ok", ApiResponse.ok(List.of()),
                "error", ApiResponse.error("Resource not found"),
                "page", PageResponse.of(List.of(1), 0, 20, 1L, 1));
    }

    /**
     * Phase 710 (D1). Records keep their declared order under any setting, so only a plain bean shows that the
     * application mapper does not sort fields by name (the Jackson 3 default).
     */
    @Test
    @DisplayName("fields are written in declared order, not sorted by name")
    void should_keepDeclaredFieldOrder_when_answerIsNotARecord() {
        String written = new String(objectMapper.writeValueAsBytes(new DeclaredOrder()), StandardCharsets.UTF_8);

        assertThat(written).isEqualTo("{\"zeta\":1,\"alpha\":2,\"middle\":3}");
    }

    private static final class DeclaredOrder {
        public final int zeta = 1;
        public final int alpha = 2;
        public final int middle = 3;
    }

    private void assertValues(String name, Object... pairs) throws IOException {
        Map<String, Object> values = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            values.put((String) pairs[i], pairs[i + 1]);
        }
        WireGolden.assertMatches(name,
                new String(objectMapper.writeValueAsBytes(values), StandardCharsets.UTF_8));
    }
}
