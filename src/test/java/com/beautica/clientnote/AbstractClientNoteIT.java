package com.beautica.clientnote;

import com.beautica.AbstractIntegrationTest;
import com.beautica.auth.JwtTokenProvider;
import com.beautica.auth.Role;
import com.beautica.common.TimeZones;
import com.beautica.media.ImageFixtures;
import com.beautica.media.service.PrivateBlobStorage;
import com.beautica.support.InMemoryPrivateBlobStorage;
import com.beautica.support.ScheduleTestFixtures;
import com.beautica.support.ScheduleTestFixtures.Actor;
import com.beautica.support.ScheduleTestFixtures.SeededMaster;
import com.beautica.support.ScheduleTestFixtures.SeededSalon;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Phase 622 — shared fixture of the client-note ITs (three-plus classes use the same seed / HTTP helpers, so one base
 * instead of copies). Real Postgres, the real controller and service; only the private R2 bucket is the in-memory fake
 * ({@link FakePrivateStorage}). Concrete classes {@code @Import(AbstractClientNoteIT.FakePrivateStorage.class)} (an
 * {@code @Import} on a superclass is not merged into the test context). The nested class must stay without
 * {@code @TestConfiguration}: Spring 7.1 (gh-31456) also picks up nested configuration of superclasses, which would
 * register the fake twice. Rows are seeded with raw SQL because the
 * tests need bookings in every status and months in the past.
 */
abstract class AbstractClientNoteIT extends AbstractIntegrationTest {

    static class FakePrivateStorage {
        @Bean
        @Primary
        InMemoryPrivateBlobStorage inMemoryPrivateBlobStorage() {
            return new InMemoryPrivateBlobStorage();
        }
    }

    protected static final String NOTE_URL = "/api/v1/bookings/%s/client-note";

    @Autowired protected TestRestTemplate restTemplate;
    @Autowired protected JwtTokenProvider jwtTokenProvider;
    @Autowired protected ObjectMapper objectMapper;
    @Autowired protected PrivateBlobStorage storage;

    protected ScheduleTestFixtures fixtures;

    /** A seeded independent master with one service. */
    protected record Master(SeededMaster seeded, UUID serviceId) {
        Actor actor() {
            return seeded.user();
        }

        UUID masterId() {
            return seeded.masterId();
        }
    }

    @BeforeEach
    void initFixtures() {
        fixtures = new ScheduleTestFixtures(jdbcTemplate, "cn", this::testCityId, this::resolveUnusedServiceTypeId);
        fake().clear();
    }

    /** The fake bucket; ITs whose storage is a different bean override this. */
    protected InMemoryPrivateBlobStorage fake() {
        return (InMemoryPrivateBlobStorage) storage;
    }

    protected Master newMaster() {
        SeededMaster master = fixtures.seedIndependentMaster();
        return new Master(master, fixtures.createMasterService(master, "Манікюр"));
    }

    /** A CONFIRMED booking of {@code clientId} with {@code master} starting at {@code start}, forced to {@code status}. */
    protected UUID booking(Master master, UUID clientId, String status, OffsetDateTime start) {
        UUID id = fixtures.insertConfirmedBooking(clientId, master.masterId(), master.serviceId(), start,
                start.plusMinutes(60));
        if (!"CONFIRMED".equals(status)) {
            jdbcTemplate.update("UPDATE bookings SET status = ? WHERE id = ?", status, id);
        }
        return id;
    }

    protected UUID completedBooking(Master master, UUID clientId, OffsetDateTime start) {
        return booking(master, clientId, "COMPLETED", start);
    }

    protected OffsetDateTime daysAgo(int days) {
        return OffsetDateTime.now(TimeZones.KYIV).minusDays(days);
    }

    /**
     * A STAFF walk-in booking attached to a registered client (CLI-99): {@code client_id} set, created by the master's
     * user, no guest columns.
     */
    protected UUID staffBooking(Master master, UUID clientId, OffsetDateTime start) {
        UUID id = completedBooking(master, clientId, start);
        jdbcTemplate.update("UPDATE bookings SET booking_source = 'STAFF', created_by_user_id = ? WHERE id = ?",
                master.actor().userId(), id);
        return id;
    }

    /** A guest (no account) booking identified by {@code phone}; {@code source} is {@code LINK} or {@code STAFF}. */
    protected UUID guestBooking(Master master, String source, String phone, OffsetDateTime start) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO bookings (id, master_id, master_service_id, client_id, status, starts_at, "
                        + "ends_at, price_at_booking, duration_minutes_at_booking, buffer_minutes_at_booking, "
                        + "booking_source, guest_name, guest_surname, guest_phone, created_by_user_id, reminder_sent, "
                        + "created_at, updated_at) VALUES (?, ?, ?, NULL, 'COMPLETED', ?, ?, 350.00, 60, 0, ?, "
                        + "'Олена', 'Шевчук', ?, ?, false, NOW(), NOW())",
                id, master.masterId(), master.serviceId(), start, start.plusMinutes(60), source, phone,
                "STAFF".equals(source) ? master.actor().userId() : null);
        return id;
    }

    // ── Phase 624: salon fixtures ──

    protected SeededSalon newSalon() {
        return fixtures.seedSalon();
    }

    /** A salon master (user + active master row in {@code salon}) with one service. */
    protected Master salonMaster(SeededSalon salon) {
        SeededMaster master = fixtures.seedSalonMaster(salon);
        return new Master(master, fixtures.createMasterService(master, "Манікюр"));
    }

    /** The owner-as-master row (SAL-D01): the salon owner's own user, {@code SALON_OWNER}-typed master row. */
    protected Master ownerMaster(SeededSalon salon) {
        SeededMaster master = fixtures.seedSalonMaster(salon, Role.SALON_OWNER, "SALON_OWNER", salon.owner());
        return new Master(master, fixtures.createMasterService(master, "Стрижка"));
    }

    /** A COMPLETED booking of {@code master} in {@code salon} (the seed helper leaves {@code bookings.salon_id} NULL). */
    protected UUID salonBooking(SeededSalon salon, Master master, UUID clientId, OffsetDateTime start) {
        UUID id = completedBooking(master, clientId, start);
        jdbcTemplate.update("UPDATE bookings SET salon_id = ? WHERE id = ?", salon.salonId(), id);
        return id;
    }

    /** Gives the user a recognisable display name (the seeded one is the same {@code Fn Ln} for everybody). */
    protected void rename(Actor actor, String first, String last) {
        jdbcTemplate.update("UPDATE users SET first_name = ?, last_name = ? WHERE id = ?", first, last, actor.userId());
    }

    /**
     * A second salon of the SAME owner (a master rotation is legal only inside one owner's portfolio), with its OWN admin
     * (the owner is shared).
     */
    protected SeededSalon siblingSalon(SeededSalon salon) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO salons (id, owner_id, name, is_active, created_at, updated_at, city_id) "
                        + "VALUES (?, ?, ?, true, NOW(), NOW(), ?)",
                id, salon.owner().userId(), "cn sibling " + id, testCityId());
        UUID adminId = UUID.randomUUID();
        String adminEmail = "siblingadmin-cn-" + adminId + "@beautica.test";
        jdbcTemplate.update("INSERT INTO users (id, email, password_hash, role, salon_id, first_name, last_name, "
                + "is_active, email_verified) VALUES (?, ?, 'x', 'SALON_ADMIN', ?, 'Fn', 'Ln', true, true)",
                adminId, adminEmail, id);
        return new SeededSalon(id, salon.owner(), new Actor(adminId, adminEmail, Role.SALON_ADMIN));
    }

    /** The real rotation: {@code PATCH /api/v1/masters/{id}/salon} by the owner; asserts 200. */
    protected void rotateMaster(Actor owner, UUID masterId, UUID destinationSalonId) {
        HttpHeaders headers = auth(owner);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> response = restTemplate.exchange("/api/v1/masters/" + masterId + "/salon",
                HttpMethod.PATCH, new HttpEntity<>(objectMapper.createObjectNode()
                        .put("destinationSalonId", destinationSalonId.toString()).toString(), headers), String.class);
        org.assertj.core.api.Assertions.assertThat(response.getStatusCode().value())
                .as("rotate body=%s", response.getBody()).isEqualTo(200);
    }

    protected ResponseEntity<String> listForSalonUser(Actor actor, UUID salonId, UUID clientUserId) {
        return get(actor, "/api/v1/salons/" + salonId + "/clients/users/" + clientUserId + "/notes");
    }

    protected ResponseEntity<String> listForSalonGuest(Actor actor, UUID salonId, UUID anchorBookingId) {
        return get(actor, "/api/v1/salons/" + salonId + "/clients/guests/" + anchorBookingId + "/notes");
    }

    /**
     * The master leaves the way {@code Master.detach} leaves a master row (V157): account gone (the note's author is nulled
     * by the FK), row detached + inactive, name kept as a snapshot.
     */
    protected void detachAndDeleteAccount(Master master, String first, String last) {
        jdbcTemplate.update("UPDATE masters SET user_id = NULL, is_active = false, detached_first_name = ?, "
                + "detached_last_name = ?, detached_at = NOW() WHERE id = ?", first, last, master.masterId());
        jdbcTemplate.update("DELETE FROM users WHERE id = ?", master.actor().userId());
    }

    // ── HTTP ──

    protected HttpHeaders auth(Actor actor) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(jwtTokenProvider.generateAccessToken(actor.userId(), actor.email(), actor.role()));
        return headers;
    }

    /** {@code PUT …/client-note}, JSON {@code {text, version}} (D8). */
    protected ResponseEntity<String> putText(Actor actor, UUID bookingId, String text, Long version) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("text", text);
        if (version == null) {
            body.putNull("version");
        } else {
            body.put("version", version);
        }
        HttpHeaders headers = actor == null ? new HttpHeaders() : auth(actor);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restTemplate.exchange(NOTE_URL.formatted(bookingId), HttpMethod.PUT,
                new HttpEntity<>(body.toString(), headers), String.class);
    }

    protected ResponseEntity<String> putText(Actor actor, UUID bookingId, String text) {
        return putText(actor, bookingId, text, null);
    }

    /** {@code POST …/client-note/photos} with one valid JPEG; {@code version} omitted when {@code null}. */
    protected ResponseEntity<String> addPhoto(Actor actor, UUID bookingId, Long version) {
        return addPhoto(actor, bookingId, version, ImageFixtures.jpeg());
    }

    protected ResponseEntity<String> addPhoto(Actor actor, UUID bookingId, Long version, byte[] bytes) {
        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("file", fileResource(bytes));
        if (version != null) {
            body.add("version", version.toString());
        }
        return postPhoto(actor, bookingId, body);
    }

    /** A raw multipart POST to the photo route (for 0 / 2+ file parts and other malformed shapes). */
    protected ResponseEntity<String> postPhoto(Actor actor, UUID bookingId, MultiValueMap<String, Object> body) {
        HttpHeaders headers = actor == null ? new HttpHeaders() : auth(actor);
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        return restTemplate.exchange(NOTE_URL.formatted(bookingId) + "/photos", HttpMethod.POST,
                new HttpEntity<>(body, headers), String.class);
    }

    protected static ByteArrayResource fileResource(byte[] bytes) {
        return new ByteArrayResource(bytes) {
            @Override
            public String getFilename() {
                return "p.jpg";
            }
        };
    }

    /** {@code DELETE …/client-note/photos/{photoId}?version=}; the query is omitted when {@code version} is null. */
    protected ResponseEntity<String> deletePhoto(Actor actor, UUID bookingId, Object photoId, Long version) {
        String url = NOTE_URL.formatted(bookingId) + "/photos/" + photoId + (version == null ? "" : "?version=" + version);
        return get(actor, url, HttpMethod.DELETE);
    }

    /**
     * Creates a note the way the app saves it: text first (when given), then {@code photos} single-photo adds, each
     * sending the previous response's version. Returns the LAST response (a photo-only note starts by a photo POST).
     */
    protected ResponseEntity<String> seedNote(Actor actor, UUID bookingId, String text, int photos) {
        ResponseEntity<String> last = null;
        Long version = null;
        if (text != null) {
            last = putText(actor, bookingId, text, null);
            version = data(last).path("version").asLong();
        }
        for (int i = 0; i < photos; i++) {
            last = addPhoto(actor, bookingId, version);
            version = data(last).path("version").asLong();
        }
        return last;
    }

    protected ResponseEntity<String> noteCall(Actor actor, UUID bookingId, HttpMethod method) {
        return get(actor, NOTE_URL.formatted(bookingId), method);
    }

    protected ResponseEntity<String> get(Actor actor, String url) {
        return get(actor, url, HttpMethod.GET);
    }

    protected ResponseEntity<String> get(Actor actor, String url, HttpMethod method) {
        HttpHeaders headers = actor == null ? new HttpHeaders() : auth(actor);
        return restTemplate.exchange(url, method, new HttpEntity<>(headers), String.class);
    }

    protected ResponseEntity<String> listForUser(Actor actor, UUID clientUserId) {
        return get(actor, "/api/v1/masters/me/clients/users/" + clientUserId + "/notes");
    }

    protected ResponseEntity<String> listForGuest(Actor actor, UUID anchorBookingId) {
        return get(actor, "/api/v1/masters/me/clients/guests/" + anchorBookingId + "/notes");
    }

    protected JsonNode data(ResponseEntity<String> response) {
        try {
            return objectMapper.readTree(response.getBody()).path("data");
        } catch (Exception e) {
            throw new IllegalStateException("unparseable body: " + response.getBody(), e);
        }
    }

    protected int rows(String table) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    protected int noteRowsOf(UUID bookingId) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM client_notes WHERE booking_id = ?", Integer.class,
                bookingId);
    }
}
