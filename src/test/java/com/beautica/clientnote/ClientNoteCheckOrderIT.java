package com.beautica.clientnote;

import com.beautica.auth.Role;
import com.beautica.support.ScheduleTestFixtures.Actor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 622 D8 — the per-call check order, pinned over real HTTP: role -> 429 -> 404 -> version -> window (create only)
 * -> 400 (text / empty) -> photo limit -> file. Each case makes TWO rules fail at once and asserts the EARLIER one wins,
 * so swapping any adjacent pair of rules turns a test red. Also pins the photo POST file checks (non-image -> 400) and
 * {@code no-store} on the photo DELETE 200 and on the 400 / 409 answers of the write routes.
 *
 * <p>The write bucket is lowered to {@value #BURST} on a frozen meter so the 429 cases need a handful of calls; every
 * test uses its own fresh masters, and none spends more than {@value #BURST} writes on one of them.
 */
@Import({AbstractClientNoteIT.FakePrivateStorage.class, ClientNoteRateLimitIT.FrozenClockConfig.class})
@TestPropertySource(properties = "app.rate-limit.client-note-write-capacity=" + ClientNoteCheckOrderIT.BURST)
@DisplayName("Client notes check order and file checks — phase 622 D8")
class ClientNoteCheckOrderIT extends AbstractClientNoteIT {

    static final int BURST = 12;

    private static final long STALE = 99L;

    private record Setup(Master master, UUID clientId, UUID bookingId) {
        Actor actor() {
            return master.actor();
        }
    }

    private Setup completed() {
        Master master = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        return new Setup(master, clientId, completedBooking(master, clientId, daysAgo(2)));
    }

    private UUID notStartedBooking(Master master) {
        return booking(master, fixtures.seedUser(Role.CLIENT).userId(), "CONFIRMED", OffsetDateTime.now().plusHours(3));
    }

    private static String code(ResponseEntity<String> response, com.fasterxml.jackson.databind.ObjectMapper mapper) {
        try {
            return mapper.readTree(response.getBody()).path("data").path("code").asText();
        } catch (Exception e) {
            throw new IllegalStateException(response.getBody(), e);
        }
    }

    private String code(ResponseEntity<String> response) {
        return code(response, objectMapper);
    }

    // ── role -> 429 -> 404 ──

    @Test
    @DisplayName("429 beats 404: once the bucket is spent, a write on an unknown booking is 429 on all four write routes (the 404 calls spent the tokens)")
    void should_return429Before404_when_bucketSpentOnUnknownBooking() {
        Master master = newMaster();
        UUID unknown = UUID.randomUUID();
        for (int i = 0; i < BURST; i++) {
            assertThat(putText(master.actor(), unknown, "x").getStatusCode()).as("write %d", i + 1)
                    .isEqualTo(HttpStatus.NOT_FOUND);
        }

        List<ResponseEntity<String>> throttled = List.of(
                putText(master.actor(), unknown, "x"),
                addPhoto(master.actor(), unknown, null),
                deletePhoto(master.actor(), unknown, UUID.randomUUID(), 0L),
                noteCall(master.actor(), unknown, HttpMethod.DELETE));

        assertThat(throttled).extracting(r -> r.getStatusCode().value()).containsOnly(429);
    }

    @Test
    @DisplayName("role beats 429: a salon admin (never a note writer, 624 D1) who spams writes past the burst still gets the plain 403, never 429")
    void should_return403Before429_when_wrongRoleSpamsWrites() {
        Setup s = completed();
        Actor owner = fixtures.seedUser(Role.SALON_ADMIN);
        for (int i = 0; i < BURST; i++) {
            assertThat(putText(owner, s.bookingId(), "x").getStatusCode()).as("write %d", i + 1)
                    .isEqualTo(HttpStatus.FORBIDDEN);
        }

        List<ResponseEntity<String>> after = List.of(
                putText(owner, s.bookingId(), "x"),
                addPhoto(owner, s.bookingId(), null),
                deletePhoto(owner, s.bookingId(), UUID.randomUUID(), 0L),
                noteCall(owner, s.bookingId(), HttpMethod.DELETE));

        assertThat(after).extracting(r -> r.getStatusCode().value()).containsOnly(403);
    }

    @Test
    @DisplayName("404 beats version: a foreign booking with a stale or missing version is 404 on PUT, photo POST and photo DELETE, never 409")
    void should_return404Before409_when_foreignBookingWithStaleVersion() {
        Setup owner = completed();
        Master stranger = newMaster();
        seedNote(owner.actor(), owner.bookingId(), "чужа", 0);

        List<ResponseEntity<String>> responses = List.of(
                putText(stranger.actor(), owner.bookingId(), "x", STALE),
                putText(stranger.actor(), owner.bookingId(), "x", null),
                addPhoto(stranger.actor(), owner.bookingId(), STALE),
                deletePhoto(stranger.actor(), owner.bookingId(), UUID.randomUUID(), STALE));

        assertThat(responses).extracting(r -> r.getStatusCode().value()).containsOnly(404);
    }

    // ── version -> window ──

    @Test
    @DisplayName("version beats window: a version on a booking with no note and not started is CLIENT_NOTE_CONFLICT (PUT and photo POST), not NOT_WRITABLE")
    void should_returnConflict_when_versionSetOnMissingNoteOfNotStartedBooking() {
        Master master = newMaster();
        UUID bookingId = notStartedBooking(master);

        ResponseEntity<String> put = putText(master.actor(), bookingId, "x", 0L);
        ResponseEntity<String> post = addPhoto(master.actor(), bookingId, 0L);

        assertThat(put.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(code(put)).isEqualTo("CLIENT_NOTE_CONFLICT");
        assertThat(post.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(code(post)).isEqualTo("CLIENT_NOTE_CONFLICT");
    }

    // ── window -> 400 / file ──

    @Test
    @DisplayName("window beats empty: a blank PUT creating on a not-started booking is NOT_WRITABLE, not EMPTY")
    void should_returnNotWritable_when_blankPutCreatesOnNotStartedBooking() {
        Master master = newMaster();

        ResponseEntity<String> put = putText(master.actor(), notStartedBooking(master), "   ");

        assertThat(put.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(code(put)).isEqualTo("CLIENT_NOTE_NOT_WRITABLE");
    }

    @Test
    @DisplayName("window beats file: a non-image photo POST creating on a not-started booking is NOT_WRITABLE, nothing uploaded")
    void should_returnNotWritable_when_garbageFileCreatesOnNotStartedBooking() {
        Master master = newMaster();

        ResponseEntity<String> post = addPhoto(master.actor(), notStartedBooking(master), null, textBytes());

        assertThat(post.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(code(post)).isEqualTo("CLIENT_NOTE_NOT_WRITABLE");
        assertThat(fake().liveKeys()).isEmpty();
    }

    // ── version -> 400 text ──

    @Test
    @DisplayName("version beats text validation: a stale version with a 2001-char text or a control character is 409 CLIENT_NOTE_CONFLICT, not 400")
    void should_returnConflict_when_staleVersionWithInvalidText() {
        Setup s = completed();
        seedNote(s.actor(), s.bookingId(), "перший", 0);

        ResponseEntity<String> tooLong = putText(s.actor(), s.bookingId(), "я".repeat(2001), STALE);
        ResponseEntity<String> control = putText(s.actor(), s.bookingId(), "a\u0007b", STALE);

        assertThat(tooLong.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(code(tooLong)).isEqualTo("CLIENT_NOTE_CONFLICT");
        assertThat(control.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    // ── version -> photo limit -> file ──

    @Test
    @DisplayName("photo limit beats file: the 3rd photo POST carrying a non-image is 409 CLIENT_NOTE_PHOTO_LIMIT_REACHED, not 400")
    void should_returnPhotoLimit_when_thirdPhotoIsGarbage() {
        Setup s = completed();
        long version = data(seedNote(s.actor(), s.bookingId(), null, 2)).path("version").asLong();

        ResponseEntity<String> post = addPhoto(s.actor(), s.bookingId(), version, textBytes());

        assertThat(post.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(code(post)).isEqualTo("CLIENT_NOTE_PHOTO_LIMIT_REACHED");
        assertThat(rows("client_note_photos")).isEqualTo(2);
    }

    @Test
    @DisplayName("version beats photo limit: the 3rd photo POST with a stale version is CLIENT_NOTE_CONFLICT, not PHOTO_LIMIT_REACHED")
    void should_returnConflict_when_thirdPhotoHasStaleVersion() {
        Setup s = completed();
        seedNote(s.actor(), s.bookingId(), null, 2);

        ResponseEntity<String> post = addPhoto(s.actor(), s.bookingId(), STALE);

        assertThat(post.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(code(post)).isEqualTo("CLIENT_NOTE_CONFLICT");
    }

    @Test
    @DisplayName("version beats the photo lookup: a stale version with an unknown photoId is 409 CLIENT_NOTE_CONFLICT; the right version with it is 404")
    void should_returnConflictThenNotFound_when_photoDeleteVersionThenPhotoChecked() {
        Setup s = completed();
        long version = data(seedNote(s.actor(), s.bookingId(), "текст", 1)).path("version").asLong();

        ResponseEntity<String> stale = deletePhoto(s.actor(), s.bookingId(), UUID.randomUUID(), version + 5);
        ResponseEntity<String> unknownPhoto = deletePhoto(s.actor(), s.bookingId(), UUID.randomUUID(), version);

        assertThat(stale.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(code(stale)).isEqualTo("CLIENT_NOTE_CONFLICT");
        assertThat(unknownPhoto.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ── file checks on the photo POST ──

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"plain text", "svg", "pdf"})
    @DisplayName("photo POST rejects a non-image (text / SVG / PDF bytes) with 400: no row, no blob, and an existing note is untouched")
    void should_return400_when_photoIsNotAnImage(String kind) {
        Setup s = completed();
        byte[] bytes = switch (kind) {
            case "svg" -> "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>"
                    .repeat(5).getBytes(StandardCharsets.UTF_8);
            case "pdf" -> ("%PDF-1.4\n" + "1 0 obj << /Type /Catalog >> endobj\n".repeat(10))
                    .getBytes(StandardCharsets.UTF_8);
            default -> textBytes();
        };
        long version = data(putText(s.actor(), s.bookingId(), "є текст")).path("version").asLong();

        ResponseEntity<String> post = addPhoto(s.actor(), s.bookingId(), version, bytes);

        assertThat(post.getStatusCode()).as("body=%s", post.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rows("client_note_photos")).isZero();
        assertThat(fake().liveKeys()).isEmpty();
        assertThat(data(noteCall(s.actor(), s.bookingId(), HttpMethod.GET)).path("note").path("version").asLong())
                .as("a rejected file does not bump the version").isEqualTo(version);
    }

    @Test
    @DisplayName("photo POST creating a photo-only note with a non-image -> 400 and no note row is created")
    void should_createNoNote_when_firstPhotoIsNotAnImage() {
        Setup s = completed();

        ResponseEntity<String> post = addPhoto(s.actor(), s.bookingId(), null, textBytes());

        assertThat(post.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(noteRowsOf(s.bookingId())).isZero();
        assertThat(fake().liveKeys()).isEmpty();
    }

    // ── no-store on the remaining routes / outcomes ──

    @Test
    @DisplayName("Cache-Control no-store on the photo DELETE 200 and on the 400 / 409 answers of PUT, photo POST and photo DELETE")
    void should_sendNoStore_when_writeRoutesAnswerPhotoDeleteOrAnError() {
        Setup s = completed();
        JsonNodeHolder created = new JsonNodeHolder(seedNote(s.actor(), s.bookingId(), "текст", 1));

        ResponseEntity<String> badPut = putText(s.actor(), s.bookingId(), "a\u0007b", created.version());
        ResponseEntity<String> stalePut = putText(s.actor(), s.bookingId(), "x", STALE);
        ResponseEntity<String> badFile = addPhoto(s.actor(), s.bookingId(), created.version(), textBytes());
        ResponseEntity<String> staleDelete = deletePhoto(s.actor(), s.bookingId(), created.photoId(), STALE);
        ResponseEntity<String> photoDelete = deletePhoto(s.actor(), s.bookingId(), created.photoId(), created.version());

        assertThat(List.of(badPut, badFile)).extracting(r -> r.getStatusCode().value()).containsOnly(400);
        assertThat(List.of(stalePut, staleDelete)).extracting(r -> r.getStatusCode().value()).containsOnly(409);
        assertThat(photoDelete.getStatusCode()).as("body=%s", photoDelete.getBody()).isEqualTo(HttpStatus.OK);
        List.of(badPut, stalePut, badFile, staleDelete, photoDelete).forEach(r ->
                assertThat(r.getHeaders().getCacheControl()).as("status=%s", r.getStatusCode()).contains("no-store"));
        assertThat(photoDelete.getHeaders().getVary()).as("per-viewer body")
                .anyMatch("Authorization"::equalsIgnoreCase);
    }

    private static byte[] textBytes() {
        return "це точно не картинка, а просто текст, який довший за дванадцять байтів".repeat(4)
                .getBytes(StandardCharsets.UTF_8);
    }

    /** Version and the first photo id of a note response. */
    private final class JsonNodeHolder {
        private final com.fasterxml.jackson.databind.JsonNode note;

        JsonNodeHolder(ResponseEntity<String> response) {
            this.note = data(response);
        }

        long version() {
            return note.path("version").asLong();
        }

        String photoId() {
            return note.path("photos").get(0).path("id").asText();
        }
    }
}
