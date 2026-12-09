package com.beautica.clientnote;

import com.beautica.auth.Role;
import com.beautica.config.PrivateR2Properties;
import com.beautica.config.PrivateS3Config;
import com.beautica.media.service.PrivateBlobStorage;
import com.beautica.support.InMemoryPrivateBlobStorage;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 622 (MED-66, D7) — the signed URLs come from the REAL {@code S3Presigner} that {@link PrivateS3Config} builds
 * (dummy credentials, no network: presigning is a local HMAC). The in-memory fake only takes over {@code put} / {@code
 * delete}, so the URL assertions here run against production wiring, not against a fake that prints whatever the test
 * expects. Also pins {@code Cache-Control: no-store} on every route over real HTTP.
 */
@Import(ClientNoteSignedUrlIT.RealPresignerStorage.Config.class)
@TestPropertySource(properties = "app.cloudflare-r2.public-url=https://media.public-cdn.example")
@DisplayName("Client notes signed URLs (real presigner) and no-store — phase 622 (MED-66, D7)")
class ClientNoteSignedUrlIT extends AbstractClientNoteIT {

    private static final String PRIVATE_BUCKET = "beautica-notes-it";
    private static final String PUBLIC_BUCKET = "beautica-media-it";
    private static final String ACCOUNT = "dummyacct";
    private static final String ACCESS_KEY_ID = "AKIADUMMYPRIVATEKEY";
    private static final String PRIVATE_HOST = ACCOUNT + ".r2.cloudflarestorage.com";

    /** Real presigner from the production factory; put / delete go to memory so no request leaves the JVM. */
    static final class RealPresignerStorage {

        static final class Storage implements PrivateBlobStorage, AutoCloseable {
            private final PrivateBlobStorage real = new PrivateS3Config().privateBlobStorage(
                    new PrivateR2Properties(PRIVATE_BUCKET, ACCESS_KEY_ID, "dummy-secret-access-key"),
                    true, ACCOUNT, "", false, PUBLIC_BUCKET, "AKIADUMMYPUBLICKEY", "5s", "30s", true);
            private final InMemoryPrivateBlobStorage memory = new InMemoryPrivateBlobStorage();

            @Override public boolean isEnabled() {
                return real.isEnabled();
            }

            @Override public void put(String key, byte[] bytes, int length, String contentType) {
                memory.put(key, bytes, length, contentType);
            }

            @Override public Set<String> deleteFiles(Collection<String> keys) {
                return memory.deleteFiles(keys);
            }

            @Override public String presignGet(String key, Duration ttl) {
                return real.presignGet(key, ttl);
            }

            @Override public void close() throws Exception {
                ((AutoCloseable) real).close();
            }
        }

        @TestConfiguration(proxyBeanMethods = false)
        static class Config {
            @Bean
            @Primary
            Storage realPresignerStorage() {
                return new Storage();
            }
        }
    }

    @Override
    protected InMemoryPrivateBlobStorage fake() {
        return ((RealPresignerStorage.Storage) storage).memory;
    }

    private UUID bookingWithTwoPhotos(Master master, UUID clientId) {
        UUID bookingId = completedBooking(master, clientId, daysAgo(2));
        ResponseEntity<String> put = seedNote(master.actor(), bookingId, "фото", 2);
        assertThat(put.getStatusCode()).as("seed body=%s", put.getBody()).isEqualTo(HttpStatus.CREATED);
        return bookingId;
    }

    private void assertPrivatePresigned(String url, String noteId) {
        URI uri = URI.create(url);
        assertThat(uri.getHost()).as("host of %s", uri.getHost()).isEqualTo(PRIVATE_HOST);
        assertThat(uri.getScheme()).isEqualTo("https");
        assertThat(uri.getPath()).startsWith("/" + PRIVATE_BUCKET + "/client-notes/" + noteId + "/");
        assertThat(uri.getQuery()).contains("X-Amz-Expires=900").contains("X-Amz-Signature=")
                .contains("X-Amz-Algorithm=AWS4-HMAC-SHA256").contains("X-Amz-Credential=" + ACCESS_KEY_ID);
        assertThat(url).doesNotContain("public-cdn.example").doesNotContain(PUBLIC_BUCKET);
    }

    @Test
    @DisplayName("PUT response and block: every photo URL is signed by the private endpoint with X-Amz-Expires=900, never the public URL")
    void should_presignWithPrivateEndpointAndFifteenMinutes_when_photosRead() {
        Master master = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID bookingId = completedBooking(master, clientId, daysAgo(2));

        JsonNode put = data(seedNote(master.actor(), bookingId, "фото", 2));
        JsonNode block = data(noteCall(master.actor(), bookingId, HttpMethod.GET)).path("note");

        assertThat(put.path("photos")).hasSize(2);
        for (JsonNode note : List.of(put, block)) {
            assertThat(note.path("photos")).hasSize(2);
            note.path("photos").forEach(p -> assertPrivatePresigned(p.path("url").asText(), note.path("id").asText()));
        }
        assertThat(put.path("photos").get(0).path("url").asText())
                .as("each photo has its own key, so its own URL")
                .isNotEqualTo(put.path("photos").get(1).path("url").asText());
    }

    @Test
    @DisplayName("the list route signs the same way, and photoUrlsExpireAt is about now + 15 minutes")
    void should_presignAndStampExpiry_when_listed() {
        Master master = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        bookingWithTwoPhotos(master, clientId);
        Instant before = Instant.now();

        JsonNode item = data(listForUser(master.actor(), clientId)).path("items").get(0);

        item.path("photos").forEach(p -> assertPrivatePresigned(p.path("url").asText(), item.path("id").asText()));
        Instant expires = Instant.parse(item.path("photoUrlsExpireAt").asText());
        assertThat(expires).isBetween(before.plus(Duration.ofMinutes(14)), Instant.now().plus(Duration.ofMinutes(16)));
    }

    @Test
    @DisplayName("the guest list route signs with the private endpoint too")
    void should_presign_when_guestListed() {
        Master master = newMaster();
        UUID anchor = guestBooking(master, "LINK", "+380501112200", daysAgo(3));
        seedNote(master.actor(), anchor, "гість", 1);

        JsonNode item = data(listForGuest(master.actor(), anchor)).path("items").get(0);

        assertThat(item.path("photos")).hasSize(1);
        assertPrivatePresigned(item.path("photos").get(0).path("url").asText(), item.path("id").asText());
    }

    @Test
    @DisplayName("the stored key is never a URL: object_key is a bare client-notes/<noteId>/<uuid>.<ext> path")
    void should_storeOnlyTheKey_when_photoUploaded() {
        Master master = newMaster();
        UUID bookingId = bookingWithTwoPhotos(master, fixtures.seedUser(Role.CLIENT).userId());

        List<String> keys = jdbcTemplate.queryForList("SELECT object_key FROM client_note_photos", String.class);

        String noteId = jdbcTemplate.queryForObject("SELECT id FROM client_notes WHERE booking_id = ?", String.class,
                bookingId);
        assertThat(keys).hasSize(2).allSatisfy(k -> assertThat(k)
                .matches("client-notes/" + noteId + "/[0-9a-f-]{36}\\.(jpg|jpeg|png|webp)"));
    }

    @Test
    @DisplayName("Cache-Control no-store and Vary Authorization on the photo POST, PUT, block, both lists; no-store on the 204 DELETE (real HTTP, not the fake)")
    void should_sendNoStore_when_anyClientNoteRouteAnswers() {
        Master master = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID anchor = guestBooking(master, "LINK", "+380501112201", daysAgo(4));
        UUID bookingId = completedBooking(master, clientId, daysAgo(2));

        List<ResponseEntity<String>> responses = List.of(
                seedNote(master.actor(), bookingId, "no-store", 1),
                putText(master.actor(), anchor, "no-store гість"),
                noteCall(master.actor(), bookingId, HttpMethod.GET),
                listForUser(master.actor(), clientId),
                listForGuest(master.actor(), anchor),
                noteCall(master.actor(), bookingId, HttpMethod.DELETE));

        assertThat(responses).extracting(r -> r.getStatusCode().value()).containsExactly(201, 200, 200, 200, 200, 204);
        // Two layers send it: the controller (PerViewerResponses / CacheControl.noStore()) and Spring Security's default
        // header writer ("no-cache, no-store, ..."); the browser-visible value is whichever wins, so only "contains" is
        // stable. Falsified with BOTH layers removed (see the phase 622 QA report), never with one alone.
        responses.forEach(r -> assertThat(r.getHeaders().getCacheControl())
                .as("status=%s", r.getStatusCode()).contains("no-store"));
        responses.stream().filter(r -> r.getStatusCode().is2xxSuccessful() && r.getStatusCode().value() != 204).forEach(r ->
                assertThat(r.getHeaders().getVary()).as("per-viewer body").anyMatch("Authorization"::equalsIgnoreCase));
    }

    @Test
    @DisplayName("the 404 / 403 error answers are no-store as well, so a proxy cannot keep a refusal about a private route")
    void should_sendNoStore_when_routeRefuses() {
        Master master = newMaster();
        Master stranger = newMaster();
        UUID bookingId = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));

        ResponseEntity<String> notFound = noteCall(stranger.actor(), bookingId, HttpMethod.GET);
        ResponseEntity<String> forbidden = noteCall(fixtures.seedUser(Role.SALON_OWNER), bookingId, HttpMethod.GET);

        assertThat(notFound.getHeaders().getCacheControl()).contains("no-store");
        assertThat(forbidden.getHeaders().getCacheControl()).contains("no-store");
    }
}
