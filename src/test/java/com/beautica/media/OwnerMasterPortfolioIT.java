package com.beautica.media;

import com.beautica.config.TestSecurityConfig;
import com.beautica.media.service.R2StorageService;
import com.beautica.service.ServiceTestFixtures;
import com.beautica.support.R2DeleteLedger;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

/**
 * Phase 620 (MED-10, MED-61, MED-E14) — the salon owner's personal portfolio on {@code /media/portfolio}, stored on the
 * owner-as-master row: add/delete, the separate 30-photo cap, the stranded-row 403, re-home on salon delete and the
 * owner self-delete purge. Real Postgres; R2 is a recording mock.
 */
@Import(TestSecurityConfig.class)
@DisplayName("Owner-as-master portfolio on /media/portfolio (phase 620)")
class OwnerMasterPortfolioIT extends AbstractMediaIntegrationTest {

    private static final String MASTER_URL = "/api/v1/media/portfolio";
    private static final int CAP = 30;

    @Autowired private TestRestTemplate restTemplate;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private PasswordEncoder passwordEncoder;
    @MockitoBean private R2StorageService r2;

    @Override protected TestRestTemplate restTemplate() { return restTemplate; }
    @Override protected ObjectMapper objectMapper() { return objectMapper; }
    @Override protected PasswordEncoder passwordEncoder() { return passwordEncoder; }

    private ServiceTestFixtures fixtures;

    private record Owner(String token, UUID userId, UUID salonId, UUID masterId) {}

    @BeforeEach
    void stubR2() {
        reset(r2);
        when(r2.isEnabled()).thenReturn(true);
        when(r2.buildPublicUrl(anyString())).thenAnswer(inv -> "https://cdn.example/" + inv.getArgument(0));
        doNothing().when(r2).uploadFile(anyString(), any(byte[].class), org.mockito.ArgumentMatchers.anyInt(), anyString());
        doNothing().when(r2).deleteFile(anyString());
        when(r2.deleteFiles(anyCollection())).thenReturn(Set.of());
        fixtures = new ServiceTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder);
    }

    @Test
    @DisplayName("owner uploads and deletes own master photo (201/204, row on the owner-master); another master's photo "
            + "is 404; SALON_ADMIN is 403")
    void should_manageOwnPhotoOnly_when_ownerUsesMediaPortfolio() throws Exception {
        // Arrange
        Owner owner = owner("a");
        UUID foreignPhoto = seedRow("MASTER", seedIndependentMaster());
        String adminToken = fixtures.createSalonAdminAndGetToken(owner.salonId(), "p620-adm-" + System.nanoTime() + "@beautica.test");

        // Act
        ResponseEntity<String> created = upload(owner.token());
        UUID photoId = UUID.fromString(objectMapper.readTree(created.getBody()).path("data").path("id").asText());
        ResponseEntity<String> deleteForeign = delete(foreignPhoto, owner.token());
        ResponseEntity<String> adminPost = upload(adminToken);
        ResponseEntity<String> deleteOwn = delete(photoId, owner.token());

        // Assert
        assertThat(created.getStatusCode()).as("body=%s", created.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(deleteForeign.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(adminPost.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(deleteOwn.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(count("MASTER", owner.masterId())).isZero();
    }

    @Test
    @DisplayName("IDOR: owner deleting a SALON_MASTER's photo (own salon) via /media/portfolio is 404 and the row stays")
    void should_return404_when_ownerDeletesSalonMasterPhotoViaMediaPortfolio() throws Exception {
        // Arrange
        Owner owner = owner("idor");
        UUID salonMasterId = seedSalonMaster(owner.salonId());
        UUID foreignPhoto = seedRow("MASTER", salonMasterId);

        // Act
        ResponseEntity<String> response = delete(foreignPhoto, owner.token());

        // Assert
        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(count("MASTER", salonMasterId)).isEqualTo(1);
    }

    @Test
    @DisplayName("stranded owner (no active master row) deleting their own photo gets 404, photo kept")
    void should_return404_when_strandedOwnerDeletesOwnPhoto() throws Exception {
        // Arrange
        Owner owner = owner("strdel");
        ResponseEntity<String> created = upload(owner.token());
        UUID photoId = UUID.fromString(objectMapper.readTree(created.getBody()).path("data").path("id").asText());
        deleteSalon(owner.token(), owner.salonId());

        // Act
        ResponseEntity<String> response = delete(photoId, owner.token());

        // Assert
        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(count("MASTER", owner.masterId())).as("photo kept").isEqualTo(1);
    }

    @Test
    @DisplayName("master and salon portfolios are separate and never mixed: public listings show each its own photo")
    void should_keepListingsSeparate_when_ownerHasMasterAndSalonPhotos() throws Exception {
        // Arrange
        Owner owner = owner("sep");
        UUID salonPhoto = seedRow("SALON", owner.salonId());

        // Act
        ResponseEntity<String> created = upload(owner.token());
        UUID masterPhoto = UUID.fromString(objectMapper.readTree(created.getBody()).path("data").path("id").asText());

        // Assert
        assertThat(listing("/api/v1/masters/" + owner.masterId() + "/portfolio")).containsExactly(masterPhoto);
        assertThat(listing("/api/v1/salons/" + owner.salonId() + "/portfolio")).containsExactly(salonPhoto);
    }

    @Test
    @DisplayName("cap: master and salon portfolios hold 30 each independently; the 31st master upload is 409 "
            + "PORTFOLIO_LIMIT_REACHED")
    void should_capMasterAndSalonSeparately_when_bothPortfoliosFill() throws Exception {
        // Arrange
        Owner owner = owner("cap");
        for (int i = 0; i < CAP - 1; i++) {
            seedRow("MASTER", owner.masterId());
            seedRow("SALON", owner.salonId());
        }

        // Act
        ResponseEntity<String> masterThirtieth = upload(owner.token());
        ResponseEntity<String> salonThirtieth = restTemplate.exchange("/api/v1/salons/" + owner.salonId() + "/portfolio",
                HttpMethod.POST, new HttpEntity<>(jpegMultipartBody(), bearerMultipartHeaders(owner.token())), String.class);
        ResponseEntity<String> masterThirtyFirst = upload(owner.token());

        // Assert
        assertThat(masterThirtieth.getStatusCode()).as("body=%s", masterThirtieth.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(salonThirtieth.getStatusCode()).as("body=%s", salonThirtieth.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(masterThirtyFirst.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(objectMapper.readTree(masterThirtyFirst.getBody()).path("data").path("code").asText())
                .isEqualTo("PORTFOLIO_LIMIT_REACHED");
    }

    @Test
    @DisplayName("stranded owner row (only salon deleted) -> POST 403, photo kept; a new salon re-homes the row and the "
            + "photo is listed again")
    void should_return403ThenListAgain_when_ownerRowStrandedThenRehomed() throws Exception {
        // Arrange
        Owner owner = owner("strand");
        ResponseEntity<String> created = upload(owner.token());
        UUID photoId = UUID.fromString(objectMapper.readTree(created.getBody()).path("data").path("id").asText());

        // Act
        deleteSalon(owner.token(), owner.salonId());
        ResponseEntity<String> stranded = upload(owner.token());
        fixtures.createSalon(owner.token(), "P620 Rehome " + System.nanoTime());

        // Assert
        assertThat(stranded.getStatusCode()).as("body=%s", stranded.getBody()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(count("MASTER", owner.masterId())).as("photo kept while stranded").isEqualTo(1);
        assertThat(listing("/api/v1/masters/" + owner.masterId() + "/portfolio")).containsExactly(photoId);
    }

    @Test
    @DisplayName("deleting the salon that carries the owner-master row (2 salons) re-homes it: same master id, photos "
            + "still listed, no R2 delete for the master keys")
    void should_keepPhotos_when_carryingSalonDeletedAndRowRehomed() throws Exception {
        // Arrange
        Owner owner = owner("rehome");
        fixtures.createSalon(owner.token(), "P620 Second " + System.nanoTime());
        ResponseEntity<String> created = upload(owner.token());
        UUID photoId = UUID.fromString(objectMapper.readTree(created.getBody()).path("data").path("id").asText());

        // Act
        deleteSalon(owner.token(), owner.salonId());

        // Assert
        assertThat(listing("/api/v1/masters/" + owner.masterId() + "/portfolio")).containsExactly(photoId);
        assertThat(R2DeleteLedger.purgedKeys(r2)).noneMatch(key -> key.contains(owner.masterId().toString()));
    }

    @Test
    @DisplayName("owner self-delete removes the master portfolio rows and purges their keys after commit (SUP-67)")
    void should_purgeMasterPortfolio_when_ownerDeletesAccount() throws Exception {
        // Arrange
        Owner owner = owner("selfdel");
        upload(owner.token());
        upload(owner.token());
        List<String> keys = jdbcTemplate.queryForList(
                "SELECT r2_key FROM media_files WHERE entity_type = 'MASTER' AND entity_id = ?", String.class, owner.masterId());
        deleteSalon(owner.token(), owner.salonId());

        // Act
        ResponseEntity<String> deleted = restTemplate.exchange("/api/v1/users/me", HttpMethod.DELETE,
                new HttpEntity<>(authHeaders(owner.token())), String.class);

        // Assert
        assertThat(deleted.getStatusCode()).as("body=%s", deleted.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(keys).hasSize(2);
        assertThat(count("MASTER", owner.masterId())).isZero();
        assertThat(R2DeleteLedger.purgedKeys(r2)).containsAll(keys);
    }

    private Owner owner(String tag) throws Exception {
        String email = "p620-" + tag + "-" + System.nanoTime() + "@beautica.test";
        String token = fixtures.createSalonOwnerAndGetToken(email);
        UUID salonId = fixtures.createSalon(token, "P620 Salon " + tag + System.nanoTime());
        UUID userId = jdbcTemplate.queryForObject("SELECT owner_id FROM salons WHERE id = ?", UUID.class, salonId);
        UUID masterId = jdbcTemplate.queryForObject("SELECT id FROM masters WHERE user_id = ?", UUID.class, userId);
        return new Owner(token, userId, salonId, masterId);
    }

    private ResponseEntity<String> upload(String token) {
        return restTemplate.exchange(MASTER_URL, HttpMethod.POST,
                new HttpEntity<>(jpegMultipartBody(), bearerMultipartHeaders(token)), String.class);
    }

    private ResponseEntity<String> delete(UUID mediaId, String token) {
        return restTemplate.exchange(MASTER_URL + "/" + mediaId, HttpMethod.DELETE,
                new HttpEntity<>(authHeaders(token)), String.class);
    }

    private void deleteSalon(String token, UUID salonId) {
        ResponseEntity<String> resp = restTemplate.exchange("/api/v1/salons/" + salonId, HttpMethod.DELETE,
                new HttpEntity<>(authHeaders(token)), String.class);
        assertThat(resp.getStatusCode()).as("salon delete body=%s", resp.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    private List<UUID> listing(String url) throws Exception {
        ResponseEntity<String> resp = restTemplate.exchange(url, HttpMethod.GET,
                new HttpEntity<>(new HttpHeaders()), String.class);
        assertThat(resp.getStatusCode()).as("GET %s body=%s", url, resp.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode content = objectMapper.readTree(resp.getBody()).path("data").path("content");
        List<UUID> ids = new ArrayList<>();
        content.forEach(n -> ids.add(UUID.fromString(n.path("id").asText())));
        return ids;
    }

    private int count(String entityType, UUID entityId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM media_files WHERE entity_type = ? AND entity_id = ?", Integer.class, entityType, entityId);
    }

    private UUID seedRow(String entityType, UUID entityId) {
        UUID id = UUID.randomUUID();
        String root = "SALON".equals(entityType) ? "portfolio/salons/" : "portfolio/independent/";
        String key = root + entityId + "/seed-" + id + ".jpg";
        UUID uploader = jdbcTemplate.queryForObject(
                "SELECT id FROM users ORDER BY created_at LIMIT 1", UUID.class);
        jdbcTemplate.update("INSERT INTO media_files (id, uploader_id, entity_type, entity_id, media_type, r2_key, "
                        + "r2_url, created_at, updated_at) VALUES (?, ?, ?, ?, 'PORTFOLIO', ?, ?, NOW(), NOW())",
                id, uploader, entityType, entityId, key, "https://cdn.example/" + key);
        return id;
    }

    private UUID seedIndependentMaster() {
        UUID userId = insertUser("p620-im-" + System.nanoTime() + "@beautica.test", "INDEPENDENT_MASTER", null);
        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO masters (id, user_id, salon_id, master_type, avg_rating, review_count, "
                        + "is_active, created_at, updated_at) VALUES (?, ?, NULL, 'INDEPENDENT_MASTER', 0, 0, true, NOW(), NOW())",
                masterId, userId);
        return masterId;
    }

    private UUID seedSalonMaster(UUID salonId) {
        UUID userId = insertUser("p620-sm-" + System.nanoTime() + "@beautica.test", "SALON_MASTER", salonId);
        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO masters (id, user_id, salon_id, master_type, avg_rating, review_count, "
                        + "is_active, created_at, updated_at) VALUES (?, ?, ?, 'SALON_MASTER', 0, 0, true, NOW(), NOW())",
                masterId, userId, salonId);
        return masterId;
    }
}
