package com.beautica.contract;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 702 — what the API accepts or refuses TODAY, status and body per case. Each accepted body also shows what was
 * understood (which duplicate key won, what {@code 60.9} became), which is what Jackson 3 could silently change.
 */
@DisplayName("Phase 702 — request leniency is frozen before the Boot upgrades")
class WireRequestLeniencyIT extends AbstractWireContractIT {

    private static final String SERVICES = "/api/v1/independent-masters/me/services";
    private static final String DAY_OFF = "\"kind\":\"DAY_OFF\"";

    @Test
    @DisplayName("profile body leniency is kept when the JSON is unusual")
    void should_keepProfileBodyLeniency_when_jsonIsUnusual() throws Exception {
        WireSeed seed = seed();
        seed.client(WireSeed.CLIENT_EMAIL);
        String client = seed.token(WireSeed.CLIENT_EMAIL);

        patchMe("leniency-unknown-field", client, "{\"firstName\":\"Інна\",\"bogus\":1}");
        patchMe("leniency-duplicate-key", client, "{\"firstName\":\"Анна\",\"firstName\":\"Яна\"}");
        patchMe("leniency-text-after-json", client, "{\"firstName\":\"Ольга\"} trailing");
        // A city is set first, so "ignored" (kept) and "cleared" (null) give different bodies.
        jdbcTemplate.update("UPDATE users SET city_id = ?, city = 'Вінниця' WHERE email = ?", testCityId(), WireSeed.CLIENT_EMAIL);
        patchMe("leniency-empty-uuid", client, "{\"cityId\":\"\"}");
        patchMe("leniency-number-as-string-field", client, "{\"firstName\":\"Ліна\",\"lastName\":123}");
    }

    @Test
    @DisplayName("typed body leniency is kept when values have the wrong type")
    void should_keepTypedBodyLeniency_when_valuesHaveTheWrongType() throws Exception {
        WireSeed seed = seed();
        seed.soloMaster();
        String master = seed.token(WireSeed.SOLO_EMAIL);
        UUID type = jdbcTemplate.queryForObject(
                "SELECT id FROM service_types WHERE slug = 'lash-extensions-2d'", UUID.class);
        String category = jdbcTemplate.queryForObject(
                "SELECT platform_category_name FROM service_types WHERE id = ?", String.class, type);

        Map<String, Map<String, String>> cases = new LinkedHashMap<>();
        cases.put("leniency-null-primitive", Map.of("bufferMinutesAfter", "null"));
        cases.put("leniency-number-as-text", Map.of("baseDurationMinutes", "\"60\""));
        cases.put("leniency-fraction-for-whole-number", Map.of("baseDurationMinutes", "60.9"));
        cases.put("leniency-empty-enum", Map.of("priceType", "\"\""));
        cases.put("leniency-lower-case-enum", Map.of("priceType", "\"fixed\""));
        // Ordinal 1 is RANGE, not the FIXED every other case sends, so "mapped by number" is visible.
        cases.put("leniency-number-for-enum",
                Map.of("priceType", "1", "price", "null", "priceMin", "100.50", "priceMax", "200"));
        cases.put("leniency-empty-service-type-uuid", Map.of("serviceTypeId", "\"\""));
        cases.put("leniency-price-as-text", Map.of("price", "\"100\""));

        int index = 0;
        for (Map.Entry<String, Map<String, String>> testCase : cases.entrySet()) {
            Map<String, String> body = new LinkedHashMap<>();
            body.put("name", "\"Послуга " + (char) ('А' + index++) + "\"");
            body.put("category", "\"" + category + "\"");
            body.put("baseDurationMinutes", "60");
            body.put("bufferMinutesAfter", "0");
            body.put("priceType", "\"FIXED\"");
            body.put("price", "100.50");
            body.put("serviceTypeId", "\"" + type + "\"");
            body.putAll(testCase.getValue());
            String json = body.entrySet().stream()
                    .map(e -> "\"" + e.getKey() + "\":" + e.getValue())
                    .collect(java.util.stream.Collectors.joining(",", "{", "}"));
            assertWire(testCase.getKey(), call(HttpMethod.POST, SERVICES, bearer(master), json));
        }
    }

    @Test
    @DisplayName("date and boolean leniency is kept when values are unusual")
    void should_keepDateAndBooleanLeniency_when_valuesAreUnusual() throws Exception {
        WireSeed seed = seed();
        WireSeed.Graph graph = seed.salonGraph();
        String owner = seed.token(WireSeed.OWNER_EMAIL);
        String url = "/api/v1/masters/" + graph.masterId() + "/overrides/conflicts";

        // 10:00 is inside the weekly hours; 20:30 only inside the date's extra hours.
        seed.conflictDay(graph, "2035-03-20");

        assertWire("leniency-empty-date", preview(url, owner, "\"\"", DAY_OFF));
        assertWire("leniency-array-date", preview(url, owner, "[2035,3,20]", DAY_OFF));

        // replaceExtraHours = true judges the edited hours alone, so the 20:30 booking becomes a conflict.
        String date = "\"2035-03-20\"";
        ResponseEntity<byte[]> whenTrue = preview(url, owner, date, customHours("true"));
        ResponseEntity<byte[]> whenFalse = preview(url, owner, date, customHours("false"));
        assertThat(wireText(whenTrue, Map.of())).as("true and false are told apart")
                .isNotEqualTo(wireText(whenFalse, Map.of()));
        assertWire("leniency-null-boolean-primitive", preview(url, owner, date, customHours("null")));
        assertWire("leniency-text-for-boolean", preview(url, owner, date, customHours("\"true\"")));
        assertWire("leniency-number-for-boolean", preview(url, owner, date, customHours("1")));
    }

    private static String customHours(String replaceExtraHours) {
        return "\"kind\":\"CUSTOM_HOURS\",\"intervals\":[{\"startTime\":\"08:00\",\"endTime\":\"20:00\"}],"
                + "\"replaceExtraHours\":" + replaceExtraHours;
    }

    private ResponseEntity<byte[]> preview(String url, String token, String from, String edit) {
        return call(HttpMethod.POST, url, bearer(token),
                "{\"from\":" + from + ",\"to\":\"2035-03-20\"," + edit + "}");
    }

    @Test
    @DisplayName("upload JSON part leniency is kept when the part is unusual")
    void should_keepUploadJsonPartLeniency_when_partIsUnusual() throws Exception {
        WireSeed seed = seed();
        seed.client(WireSeed.CLIENT_EMAIL);
        String client = seed.token(WireSeed.CLIENT_EMAIL);
        String message = "{\"message\":\"Не можу записатися на манікюр\"";

        upload("leniency-part-json", client, MediaType.APPLICATION_JSON, message + "}");
        upload("leniency-part-unknown-field", client, MediaType.APPLICATION_JSON, message + ",\"bogus\":1}");
        upload("leniency-part-text-after-json", client, MediaType.APPLICATION_JSON, message + "} trailing");
        upload("leniency-part-text-plain", client, MediaType.TEXT_PLAIN, message + "}");
        upload("leniency-part-octet-stream", client, MediaType.APPLICATION_OCTET_STREAM, message + "}");
    }

    @Test
    @DisplayName("query leniency is kept when parameters are wrong or missing")
    void should_keepQueryLeniency_when_parametersAreWrongOrMissing() throws Exception {
        WireSeed seed = seed();
        WireSeed.Graph graph = seed.salonGraph();
        String client = seed.token(WireSeed.CLIENT_EMAIL);
        String slots = "/api/v1/masters/" + graph.masterId() + "/slots";

        assertWire("leniency-query-missing", get(slots + "?serviceId=" + graph.serviceId(), client));
        assertWire("leniency-query-wrong-date",
                get(slots + "?date=tomorrow&serviceId=" + graph.serviceId(), client));
        assertWire("leniency-query-wrong-uuid", get(slots + "?date=2035-03-12&serviceId=abc", client));
        assertWire("leniency-query-page-not-a-number", get("/api/v1/bookings/me?page=abc&size=1", client));
        assertWire("leniency-query-negative-page", get("/api/v1/bookings/me?page=-1&size=1", client));
        assertWire("leniency-query-size-1000", get("/api/v1/bookings/me?page=1&size=1000", client));
        assertWire("leniency-query-search-size-1000", get("/api/v1/search/salons?size=1000", null));
        assertWire("leniency-query-unknown-sort", get("/api/v1/search/salons?sort=NOPE", null));
        assertWire("leniency-query-unknown-parameter", get("/api/v1/search/salons?bogus=1&size=1", null));
    }

    private void patchMe(String name, String token, String body) {
        assertWire(name, call(HttpMethod.PATCH, "/api/v1/users/me", bearer(token), body));
    }

    private void upload(String name, String token, MediaType partType, String json) {
        HttpHeaders part = new HttpHeaders();
        part.setContentType(partType);
        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("request", new HttpEntity<>(new ByteArrayResource(json.getBytes(
                java.nio.charset.StandardCharsets.UTF_8)), part));
        HttpHeaders headers = bearer(token);
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        assertWire(name, call(HttpMethod.POST, "/api/v1/support/contact", headers, body));
    }
}
