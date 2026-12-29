package com.beautica.media;

import com.beautica.config.TestSecurityConfig;
import com.beautica.media.repository.MediaRepository;
import com.beautica.media.service.MediaService;
import com.beautica.media.service.R2StorageService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.UUID;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Phase 362 D4/D5 — the independent-master portfolio ({@code /media/portfolio}) against the real stack: the
 * 30-photo cap (boundary 30th → 201, 31st → 409 PORTFOLIO_LIMIT_REACHED, rejected before any R2 PUT), and the narrowed delete —
 * MASTER rows only (a salon row → 404), authorized by owning entity (another master's row → 404 since audit H3, 2026-10-12: a uniform 404
 * avoids an existence oracle).
 *
 * <p>Same context as {@link MediaIntegrationTest} ({@code @MockitoBean R2StorageService} + {@code @MockitoSpyBean MediaRepository}) — no new context.
 */
@Import(TestSecurityConfig.class)
@DisplayName("Master portfolio — 30-photo cap and MASTER-row-only delete on /media/portfolio (Phase 362)")
class MasterPortfolioIT extends AbstractMediaIntegrationTest {

    private static final String PORTFOLIO_URL = "/api/v1/media/portfolio";

    @Autowired private TestRestTemplate restTemplate;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private PasswordEncoder passwordEncoder;

    @MockitoBean private R2StorageService r2;
    // G4: spied so the 503 path can assert the reference probe is skipped. Same mock/spy set as
    // MediaIntegrationTest, so this joins that cached context rather than creating a new one.
    @MockitoSpyBean private MediaRepository mediaRepository;

    @Override protected TestRestTemplate restTemplate() { return restTemplate; }
    @Override protected ObjectMapper objectMapper() { return objectMapper; }
    @Override protected PasswordEncoder passwordEncoder() { return passwordEncoder; }

    private record MasterFixture(UUID userId, UUID masterId, String token) {}

    private MasterFixture master;

    @BeforeEach
    void seedMasterAndStubR2() throws Exception {
        reset(r2);
        when(r2.isEnabled()).thenReturn(true);
        when(r2.buildPublicUrl(anyString())).thenAnswer(inv -> "https://cdn.example/" + inv.getArgument(0));
        doNothing().when(r2).uploadFile(anyString(), any(byte[].class), org.mockito.ArgumentMatchers.anyInt(), anyString());
        doNothing().when(r2).deleteFile(anyString());
        master = independentMaster("a");
    }

    @Test
    @DisplayName("cap boundary: 29 photos → upload 201 (30th, row on the master); 30 photos → upload 409 "
            + "PORTFOLIO_LIMIT_REACHED, count stays 30, the 31st never reaches R2 (F2 pre-check)")
    void should_acceptThirtiethAndReject31st_when_masterPortfolioAtCap() throws Exception {
        // Arrange
        for (int i = 0; i < MediaService.MAX_PORTFOLIO_PHOTOS - 1; i++) {
            insertMasterRow(master.userId(), master.masterId());
        }

        // Act
        ResponseEntity<String> thirtieth = upload(master.token());
        ResponseEntity<String> thirtyFirst = upload(master.token());

        // Assert
        assertThat(thirtieth.getStatusCode()).as("body=%s", thirtieth.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(objectMapper.readTree(thirtieth.getBody()).path("data").path("entityId").asText())
                .isEqualTo(master.masterId().toString());
        assertThat(thirtyFirst.getStatusCode()).as("body=%s", thirtyFirst.getBody()).isEqualTo(HttpStatus.CONFLICT);
        // Audit F6b: the cap carries a machine-readable data.code — mobile branches on it, never on the text.
        assertThat(objectMapper.readTree(thirtyFirst.getBody()).path("success").asBoolean(true)).isFalse();
        assertThat(objectMapper.readTree(thirtyFirst.getBody()).path("data").path("code").asText())
                .isEqualTo("PORTFOLIO_LIMIT_REACHED");
        assertThat(objectMapper.readTree(thirtyFirst.getBody()).path("message").asText())
                .isEqualTo("Portfolio photo limit reached");
        assertThat(masterCount(master.masterId())).isEqualTo(MediaService.MAX_PORTFOLIO_PHOTOS);
        // Audit F2: the unlocked pre-check rejects before the R2 PUT — only the 30th was uploaded, nothing deleted.
        ArgumentCaptor<String> uploaded = ArgumentCaptor.forClass(String.class);
        verify(r2, times(1)).uploadFile(uploaded.capture(), any(byte[].class), org.mockito.ArgumentMatchers.anyInt(), anyString());
        assertThat(uploaded.getValue()).startsWith("portfolio/independent/" + master.masterId() + "/");
        verify(r2, never()).deleteFile(anyString());
    }

    @Test
    @DisplayName("F6a: another transaction holds the master row lock past the 3s lock_timeout → 503 + Retry-After "
            + "(never the cap's 409), no row, the uploaded blob discarded directly — no reference probe (G4)")
    void should_return503WithRetryAfter_when_masterRowLockHeldElsewhere() throws Exception {
        // Arrange
        ResponseEntity<String> resp;

        // Act — a raw connection holds the same FOR NO KEY UPDATE row lock lockIdForUpdate needs.
        try (java.sql.Connection holder = jdbcTemplate.getDataSource().getConnection()) {
            holder.setAutoCommit(false);
            try (var st = holder.prepareStatement("SELECT id FROM masters WHERE id = ? FOR NO KEY UPDATE")) {
                st.setObject(1, master.masterId());
                try (var rs = st.executeQuery()) {
                    assertThat(rs.next()).as("the holder really locked the master row").isTrue();
                }
            }
            try {
                resp = upload(master.token());
            } finally {
                holder.rollback();
            }
        }

        // Assert
        assertThat(resp.getStatusCode()).as("body=%s", resp.getBody()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(resp.getHeaders().getFirst("Retry-After")).isEqualTo("2");
        var body = objectMapper.readTree(resp.getBody());
        assertThat(body.path("message").asText())
                .isEqualTo(com.beautica.common.exception.ServiceUnavailableMessages.PORTFOLIO_BUSY);
        assertThat(body.path("data").path("code").isMissingNode()).as("body=%s", resp.getBody()).isTrue();
        assertThat(masterCount(master.masterId())).isZero();
        ArgumentCaptor<String> uploaded = ArgumentCaptor.forClass(String.class);
        verify(r2).uploadFile(uploaded.capture(), any(byte[].class), org.mockito.ArgumentMatchers.anyInt(), anyString());
        assertThat(uploaded.getValue()).startsWith("portfolio/independent/" + master.masterId() + "/");
        verify(r2).deleteFile(uploaded.getValue());
        // Positive control: the spy records this path's repository calls, so the never() below is not vacuous.
        verify(mediaRepository).countByEntityTypeAndEntityIdAndMediaType(
                com.beautica.media.entity.EntityType.MASTER, master.masterId(),
                com.beautica.media.entity.MediaType.PORTFOLIO);
        verify(mediaRepository, never()).existsByEntityTypeAndEntityIdAndR2Key(any(), any(), anyString());
    }

    @Test
    @DisplayName("DELETE /media/portfolio/{id} of a SALON row → 404 (salon rows use the salon endpoint); row kept")
    void should_return404_when_masterDeletesSalonRow() throws Exception {
        // Arrange
        UUID ownerId = insertSalonOwner("p362-mp-owner-" + System.nanoTime() + "@beautica.test");
        UUID salonId = insertSalon(ownerId, "P362 MP Salon");
        UUID salonRow = insertRow(ownerId, "SALON", salonId, "portfolio/salons/");

        // Act
        ResponseEntity<String> resp = delete(salonRow, master.token());

        // Assert
        assertThat(resp.getStatusCode()).as("body=%s", resp.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(rowCount(salonRow)).isEqualTo(1);
        verify(r2, never()).deleteFile(anyString());
    }

    @Test
    @DisplayName("DELETE /media/portfolio/{id} of ANOTHER master's row → 404 (H3: same as unknown id); row kept, R2 untouched")
    void should_return404_when_masterDeletesAnotherMastersRow() throws Exception {
        // Arrange
        MasterFixture other = independentMaster("b");
        UUID otherRow = insertMasterRow(other.userId(), other.masterId());

        // Act
        ResponseEntity<String> resp = delete(otherRow, master.token());

        // Assert
        assertThat(resp.getStatusCode()).as("body=%s", resp.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(rowCount(otherRow)).isEqualTo(1);
        verify(r2, never()).deleteFile(anyString());
    }

    @Test
    @DisplayName("DELETE /media/portfolio/{id} of the master's OWN row → 204, row gone (positive control for the 404s)")
    void should_return204_when_masterDeletesOwnRow() throws Exception {
        // Arrange
        UUID ownRow = insertMasterRow(master.userId(), master.masterId());

        // Act
        ResponseEntity<String> resp = delete(ownRow, master.token());

        // Assert
        assertThat(resp.getStatusCode()).as("body=%s", resp.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(rowCount(ownRow)).isZero();
    }

    // ── phase 614: SALON_MASTER personal portfolio ───────────────────────────

    @Test
    @DisplayName("614: a salon master uploads (201, row on THEIR master, independent key root) and "
            + "GET /masters/{id}/portfolio lists it")
    void should_uploadAndList_when_salonMasterUploads() throws Exception {
        // Arrange
        MasterFixture sm = salonWithMaster("s1");

        // Act
        ResponseEntity<String> resp = upload(sm.token());
        ResponseEntity<String> list = restTemplate.getForEntity(
                "/api/v1/masters/" + sm.masterId() + "/portfolio", String.class);

        // Assert
        assertThat(resp.getStatusCode()).as("body=%s", resp.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(objectMapper.readTree(resp.getBody()).path("data").path("entityId").asText())
                .isEqualTo(sm.masterId().toString());
        assertThat(masterCount(sm.masterId())).isEqualTo(1);
        assertThat(list.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(objectMapper.readTree(list.getBody()).path("data").path("content")).hasSize(1);
        ArgumentCaptor<String> uploaded = ArgumentCaptor.forClass(String.class);
        verify(r2).uploadFile(uploaded.capture(), any(byte[].class), org.mockito.ArgumentMatchers.anyInt(), anyString());
        assertThat(uploaded.getValue()).startsWith("portfolio/independent/" + sm.masterId() + "/");
    }

    @Test
    @DisplayName("614: a salon master at 30 photos → 31st upload 409 PORTFOLIO_LIMIT_REACHED, no R2 PUT")
    void should_return409_when_salonMasterPortfolioAtCap() throws Exception {
        // Arrange
        MasterFixture sm = salonWithMaster("s2");
        for (int i = 0; i < MediaService.MAX_PORTFOLIO_PHOTOS; i++) {
            insertMasterRow(sm.userId(), sm.masterId());
        }

        // Act
        ResponseEntity<String> resp = upload(sm.token());

        // Assert
        assertThat(resp.getStatusCode()).as("body=%s", resp.getBody()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(objectMapper.readTree(resp.getBody()).path("data").path("code").asText())
                .isEqualTo("PORTFOLIO_LIMIT_REACHED");
        verify(r2, never()).uploadFile(anyString(), any(byte[].class), org.mockito.ArgumentMatchers.anyInt(), anyString());
    }

    @Test
    @DisplayName("614: a salon master deletes their OWN photo → 204; another salon master's photo → 404, row kept")
    void should_deleteOwnAndRejectOthers_when_salonMasterDeletes() throws Exception {
        // Arrange
        UUID salonId = newSalon("3").salonId();
        MasterFixture sm = salonMaster("s3", salonId);
        MasterFixture colleague = salonMaster("s4", salonId);
        UUID own = insertMasterRow(sm.userId(), sm.masterId());
        UUID colleagueRow = insertMasterRow(colleague.userId(), colleague.masterId());

        // Act
        ResponseEntity<String> foreign = delete(colleagueRow, sm.token());
        ResponseEntity<String> mine = delete(own, sm.token());

        // Assert
        assertThat(foreign.getStatusCode()).as("body=%s", foreign.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(rowCount(colleagueRow)).isEqualTo(1);
        assertThat(mine.getStatusCode()).as("body=%s", mine.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(rowCount(own)).isZero();
    }

    @Test
    @DisplayName("614: a salon master cannot delete the SALON's portfolio row via /media/portfolio → 404, row kept")
    void should_return404_when_salonMasterDeletesSalonRow() throws Exception {
        // Arrange
        Salon salon = newSalon("5");
        UUID ownerId = salon.ownerId();
        UUID salonId = salon.salonId();
        MasterFixture sm = salonMaster("s5", salonId);
        UUID salonRow = insertRow(ownerId, "SALON", salonId, "portfolio/salons/");

        // Act
        ResponseEntity<String> resp = delete(salonRow, sm.token());

        // Assert
        assertThat(resp.getStatusCode()).as("body=%s", resp.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(rowCount(salonRow)).isEqualTo(1);
    }

    @Test
    @DisplayName("614: a SALON_MASTER user with no masters row → 403 on upload, nothing stored")
    void should_return403_when_salonMasterHasNoMasterRow() throws Exception {
        // Arrange
        UUID salonId = newSalon("6").salonId();
        String email = "p614-nomaster-" + System.nanoTime() + "@beautica.test";
        insertUser(email, "SALON_MASTER", salonId);
        String token = loginAndGetToken(email);

        // Act
        ResponseEntity<String> resp = upload(token);

        // Assert
        assertThat(resp.getStatusCode()).as("body=%s", resp.getBody()).isEqualTo(HttpStatus.FORBIDDEN);
        verify(r2, never()).uploadFile(anyString(), any(byte[].class), org.mockito.ArgumentMatchers.anyInt(), anyString());
    }

    @Test
    @DisplayName("B614 L1: a DEACTIVATED salon master → upload 403 with no R2 PUT; delete of their own photo 404 "
            + "(uniform not-yours 404); public GET /masters/{id}/portfolio → 200 with an EMPTY page (B614 L1b)")
    void should_denyWrites_when_salonMasterDeactivated() throws Exception {
        // Arrange
        UUID salonId = newSalon("8").salonId();
        MasterFixture sm = salonMaster("s8", salonId);
        UUID own = insertMasterRow(sm.userId(), sm.masterId());
        jdbcTemplate.update("UPDATE masters SET is_active = false WHERE id = ?", sm.masterId());

        // Act
        ResponseEntity<String> up = upload(sm.token());
        ResponseEntity<String> del = delete(own, sm.token());
        ResponseEntity<String> list = restTemplate.getForEntity(
                "/api/v1/masters/" + sm.masterId() + "/portfolio", String.class);

        // Assert
        assertThat(up.getStatusCode()).as("body=%s", up.getBody()).isEqualTo(HttpStatus.FORBIDDEN);
        verify(r2, never()).uploadFile(anyString(), any(byte[].class), org.mockito.ArgumentMatchers.anyInt(), anyString());
        assertThat(del.getStatusCode()).as("body=%s", del.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(rowCount(own)).isEqualTo(1);
        verify(r2, never()).deleteFile(anyString());
        assertThat(list.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(objectMapper.readTree(list.getBody()).path("data").path("content")).isEmpty();
    }

    @Test
    @DisplayName("614: removing a salon master from the salon (DELETE /salons/{S}/masters/{M}) deletes their personal "
            + "portfolio rows and their R2 blob; the public list is empty")
    void should_deletePortfolioRows_when_salonMasterRemovedFromSalon() throws Exception {
        // Arrange
        Salon salon = newSalon("rm");
        String ownerEmail = jdbcTemplate.queryForObject(
                "SELECT email FROM users WHERE id = ?", String.class, salon.ownerId());
        String ownerToken = loginAndGetToken(ownerEmail);
        MasterFixture sm = salonMaster("rm", salon.salonId());
        assertThat(upload(sm.token()).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(masterCount(sm.masterId())).as("fixture: the photo exists before removal").isEqualTo(1);
        ArgumentCaptor<String> uploadedKey = ArgumentCaptor.forClass(String.class);
        verify(r2).uploadFile(uploadedKey.capture(), any(byte[].class), org.mockito.ArgumentMatchers.anyInt(), anyString());

        // Act
        ResponseEntity<String> removal = restTemplate.exchange(
                "/api/v1/salons/" + salon.salonId() + "/masters/" + sm.masterId(), HttpMethod.DELETE,
                new HttpEntity<>(authHeaders(ownerToken)), String.class);
        ResponseEntity<String> list = restTemplate.getForEntity(
                "/api/v1/masters/" + sm.masterId() + "/portfolio", String.class);

        // Assert
        assertThat(removal.getStatusCode()).as("body=%s", removal.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(masterCount(sm.masterId())).isZero();
        assertThat(objectMapper.readTree(list.getBody()).path("data").path("content")).isEmpty();
        // The blob purge runs after commit on the purge executor — Mockito's timeout() polls, no sleep.
        ArgumentCaptor<java.util.Collection<String>> purged = ArgumentCaptor.forClass(java.util.Collection.class);
        verify(r2, timeout(5000).atLeastOnce()).deleteFiles(purged.capture());
        assertThat(purged.getAllValues()).anyMatch(keys -> keys.contains(uploadedKey.getValue()));
    }

    @Test
    @DisplayName("614 MED-38 pin: GET /salons/{S}/portfolio lists the salon's own photo and never a salon master's")
    void should_excludeSalonMasterPhotos_when_salonPortfolioRead() throws Exception {
        // Sibling pin for the booking page: PublicSalonBookingInfoIT.should_excludeSalonMasterPhotos_when_salonPageRendered.
        // Arrange
        Salon salon = newSalon("7");
        UUID ownerId = salon.ownerId();
        UUID salonId = salon.salonId();
        MasterFixture sm = salonMaster("s7", salonId);
        UUID masterRow = insertMasterRow(sm.userId(), sm.masterId());
        UUID salonRow = insertRow(ownerId, "SALON", salonId, "portfolio/salons/");

        // Act
        ResponseEntity<String> resp = restTemplate.getForEntity("/api/v1/salons/" + salonId + "/portfolio", String.class);

        // Assert
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        var content = objectMapper.readTree(resp.getBody()).path("data").path("content");
        assertThat(content).hasSize(1);
        assertThat(content.get(0).path("id").asText()).isEqualTo(salonRow.toString());
        assertThat(resp.getBody()).doesNotContain(masterRow.toString());
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private MasterFixture independentMaster(String tag) throws Exception {
        String email = "p362-mp-im-" + tag + "-" + System.nanoTime() + "@beautica.test";
        UUID userId = insertUser(email, "INDEPENDENT_MASTER", null);
        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO masters (id, user_id, salon_id, master_type, avg_rating, review_count, "
                        + "is_active, created_at, updated_at) VALUES (?, ?, NULL, 'INDEPENDENT_MASTER', 0, 0, true, NOW(), NOW())",
                masterId, userId);
        return new MasterFixture(userId, masterId, loginAndGetToken(email));
    }

    private record Salon(UUID ownerId, UUID salonId) {}

    private Salon newSalon(String tag) {
        UUID ownerId = insertSalonOwner("p614-o" + tag + "-" + System.nanoTime() + "@beautica.test");
        return new Salon(ownerId, insertSalon(ownerId, "P614 S" + tag));
    }

    /** A fresh salon with one logged-in salon master. */
    private MasterFixture salonWithMaster(String tag) throws Exception {
        return salonMaster(tag, newSalon(tag).salonId());
    }

    private MasterFixture salonMaster(String tag, UUID salonId) throws Exception {
        String email = "p614-sm-" + tag + "-" + System.nanoTime() + "@beautica.test";
        UUID userId = insertUser(email, "SALON_MASTER", salonId);
        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO masters (id, user_id, salon_id, master_type, avg_rating, review_count, "
                        + "is_active, created_at, updated_at) VALUES (?, ?, ?, 'SALON_MASTER', 0, 0, true, NOW(), NOW())",
                masterId, userId, salonId);
        return new MasterFixture(userId, masterId, loginAndGetToken(email));
    }

    private UUID insertMasterRow(UUID uploaderId, UUID masterId) {
        return insertRow(uploaderId, "MASTER", masterId, "portfolio/independent/");
    }

    private UUID insertRow(UUID uploaderId, String entityType, UUID entityId, String root) {
        UUID id = UUID.randomUUID();
        String key = root + entityId + "/seed-" + id + ".jpg";
        jdbcTemplate.update("INSERT INTO media_files (id, uploader_id, entity_type, entity_id, media_type, r2_key, "
                        + "r2_url, created_at, updated_at) VALUES (?, ?, ?, ?, 'PORTFOLIO', ?, ?, NOW(), NOW())",
                id, uploaderId, entityType, entityId, key, "https://cdn.example/" + key);
        return id;
    }

    private ResponseEntity<String> upload(String token) {
        return restTemplate.exchange(PORTFOLIO_URL, HttpMethod.POST,
                new HttpEntity<>(jpegMultipartBody(), bearerMultipartHeaders(token)), String.class);
    }

    private ResponseEntity<String> delete(UUID mediaId, String token) {
        return restTemplate.exchange(PORTFOLIO_URL + "/" + mediaId, HttpMethod.DELETE,
                new HttpEntity<>(authHeaders(token)), String.class);
    }

    private int masterCount(UUID masterId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM media_files WHERE entity_type = 'MASTER' AND entity_id = ?", Integer.class, masterId);
    }

    private int rowCount(UUID mediaId) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM media_files WHERE id = ?", Integer.class, mediaId);
    }
}
