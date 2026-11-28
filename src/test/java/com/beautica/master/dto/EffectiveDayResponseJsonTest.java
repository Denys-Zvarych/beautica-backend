package com.beautica.master.dto;

import com.beautica.master.entity.WeekdayMode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.beautica.master.service.ExtraHoursMerger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("EffectiveDayResponse JSON — additive extra-hours fields (B562 D1)")
class EffectiveDayResponseJsonTest {

    private static final ObjectMapper MAPPER = JsonMapper.builder().findAndAddModules()
            .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build();
    private static final LocalDate DATE = LocalDate.of(2027, 3, 10);

    private static WorkIntervalDto w(int fromH, int toH) {
        return new WorkIntervalDto(LocalTime.of(fromH, 0), LocalTime.of(toH, 0));
    }

    @Test
    @DisplayName("should keep base fields and mirror them in available when day has no extras")
    void should_keepBaseFieldsAndMirrorThemInAvailable_when_dayHasNoExtras() throws Exception {
        EffectiveDayResponse day = new EffectiveDayResponse(DATE, EffectiveDaySource.TEMPLATE, List.of(w(9, 18)));

        JsonNode json = MAPPER.valueToTree(day);

        assertThat(json.path("date").asText()).isEqualTo("2027-03-10");
        assertThat(json.path("source").asText()).isEqualTo("TEMPLATE");
        assertThat(json.path("intervals")).hasSize(1);
        assertThat(json.path("intervals").get(0).path("startTime").asText()).isEqualTo("09:00:00");
        assertThat(json.path("times").isNull()).isTrue();
        assertThat(json.path("extra").isNull()).isTrue();
        assertThat(json.path("availableIntervals")).isEqualTo(json.path("intervals"));
        assertThat(json.path("availableTimes").isNull()).isTrue();
    }

    @Test
    @DisplayName("should never serialize internal fields when response is written")
    void should_neverSerializeInternalFields_when_responseIsWritten() {
        EffectiveDayResponse day = new EffectiveDayResponse(DATE, EffectiveDaySource.TEMPLATE, List.of(w(9, 18)));

        JsonNode json = MAPPER.valueToTree(day);

        assertThat(json.has("availableWindows")).isFalse();
        assertThat(json.has("workingDay")).isFalse();
    }

    @Test
    @DisplayName("should carry extra and merged view when day has extras")
    void should_carryExtraAndMergedView_when_dayHasExtras() {
        EffectiveDayResponse base = new EffectiveDayResponse(DATE, EffectiveDaySource.TEMPLATE, List.of(w(9, 18)));
        ExtraHoursDto extra = new ExtraHoursDto(WeekdayMode.INTERVAL, List.of(w(18, 20)), List.of());

        JsonNode json = MAPPER.valueToTree(ExtraHoursMerger.apply(base, extra));

        assertThat(json.path("intervals")).as("base fields stay the base").hasSize(1);
        assertThat(json.path("intervals").get(0).path("endTime").asText()).isEqualTo("18:00:00");
        assertThat(json.path("extra").path("mode").asText()).isEqualTo("INTERVAL");
        assertThat(json.path("extra").path("intervals").get(0).path("startTime").asText()).isEqualTo("18:00:00");
        assertThat(json.path("availableIntervals")).hasSize(1);
        assertThat(json.path("availableIntervals").get(0).path("endTime").asText()).isEqualTo("20:00:00");
    }
}
