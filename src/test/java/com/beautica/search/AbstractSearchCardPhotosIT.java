package com.beautica.search;

import com.beautica.AbstractIntegrationTest;
import com.beautica.support.BookableMasterSeeder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Phase 755 — shared seeding and reads of the search card photo ITs. */
abstract class AbstractSearchCardPhotosIT extends AbstractIntegrationTest {

    static final String MASTERS = "/api/v1/search/masters";
    static final String SALONS = "/api/v1/search/salons";
    static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");

    @Autowired protected TestRestTemplate restTemplate;
    @Autowired protected ObjectMapper objectMapper;

    protected UUID bookableMaster(String name) {
        UUID id = BookableMasterSeeder.insertIndependentMaster(jdbcTemplate, name);
        BookableMasterSeeder.makeIndependentBookable(jdbcTemplate, id);
        return id;
    }

    protected UUID bookableSalon(String name) {
        UUID id = BookableMasterSeeder.insertSalon(jdbcTemplate, name);
        BookableMasterSeeder.addBookableSalonMaster(jdbcTemplate, id);
        return id;
    }

    protected void insertMedia(UUID id, String entityType, UUID entityId, String mediaType, Instant createdAt) {
        jdbcTemplate.update(
                "INSERT INTO media_files (id, entity_type, entity_id, media_type, r2_key, r2_url, created_at, "
                        + "updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                id, entityType, entityId, mediaType, "test/" + id + ".jpg", "https://media.test/" + id + ".jpg",
                Timestamp.from(createdAt), Timestamp.from(createdAt));
    }

    /** Inserts {@code count} portfolio photos, oldest first; returns their ids NEWEST first. */
    protected List<UUID> portfolio(String entityType, UUID entityId, int count) {
        List<UUID> newestFirst = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            UUID id = UUID.randomUUID();
            insertMedia(id, entityType, entityId, "PORTFOLIO", BASE.plusSeconds(i));
            newestFirst.add(0, id);
        }
        return newestFirst;
    }

    protected ResponseEntity<String> get(String url, String tokenOrNull) {
        HttpHeaders headers = new HttpHeaders();
        if (tokenOrNull != null) {
            headers.setBearerAuth(tokenOrNull);
        }
        ResponseEntity<String> response =
                restTemplate.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), String.class);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return response;
    }

    protected JsonNode card(String url, String idField, UUID id, String tokenOrNull) throws Exception {
        for (JsonNode card : objectMapper.readTree(get(url, tokenOrNull).getBody()).path("data").path("data")) {
            if (card.path(idField).asText().equals(id.toString())) {
                return card;
            }
        }
        throw new AssertionError("no card " + id + " on " + url);
    }

    protected JsonNode masterCard(String url, UUID id) throws Exception {
        return card(url, "masterId", id, null);
    }

    protected JsonNode salonCard(String url, UUID id) throws Exception {
        return card(url, "salonId", id, null);
    }

    protected static List<UUID> photoIds(JsonNode card) {
        assertThat(card.path("photos").isArray()).as("photos always a list").isTrue();
        List<UUID> ids = new ArrayList<>();
        card.path("photos").forEach(photo -> ids.add(UUID.fromString(photo.path("id").asText())));
        return ids;
    }

    protected static void assertPhotos(JsonNode card, List<UUID> expected, int total) {
        assertThat(photoIds(card)).containsExactlyElementsOf(expected);
        assertThat(card.path("photoCount").asInt()).isEqualTo(total);
    }
}
