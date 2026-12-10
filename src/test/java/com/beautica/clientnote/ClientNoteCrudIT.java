package com.beautica.clientnote;

import com.beautica.auth.Role;
import com.beautica.booking.retention.GuestPiiAnonymisationService;
import com.beautica.clientnote.repository.ClientNoteRepository;
import com.beautica.media.ImageFixtures;
import com.beautica.support.ScheduleTestFixtures.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

@Import(AbstractClientNoteIT.FakePrivateStorage.class)
@DisplayName("Client notes CRUD over HTTP — phase 622 D8 (text PUT, one photo per request), real Postgres, in-memory private bucket")
class ClientNoteCrudIT extends AbstractClientNoteIT {

    @MockitoSpyBean private ClientNoteRepository repositorySpy;
    @Autowired private GuestPiiAnonymisationService anonymisation;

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

    private long version(ResponseEntity<String> response) {
        return data(response).path("version").asLong();
    }

    private String code(ResponseEntity<String> response) {
        return data(response).path("code").asText();
    }

    // ── create ──

    @Test
    @DisplayName("text-only create by PUT: 200, sealed v1: in the DB, readable back, no-store, version 0")
    void should_createTextNote_when_textOnly() {
        Setup s = completed();

        ResponseEntity<String> created = putText(s.actor(), s.bookingId(), "Алергія на латекс");

        assertThat(created.getStatusCode()).as("body=%s", created.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(created.getHeaders().getCacheControl()).contains("no-store");
        assertThat(data(created).path("version").asLong()).isZero();
        String sealed = jdbcTemplate.queryForObject("SELECT text_sealed FROM client_notes", String.class);
        assertThat(sealed).startsWith("v1:").doesNotContain("Алергія");
        JsonNode block = data(noteCall(s.actor(), s.bookingId(), HttpMethod.GET));
        assertThat(block.path("note").path("text").asText()).isEqualTo("Алергія на латекс");
        assertThat(block.path("writable").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("photo-only create by photo POST (no version): 201, no text, one presigned 900 s URL, one live blob")
    void should_createPhotoOnlyNote_when_photoPostedFirst() {
        Setup s = completed();

        ResponseEntity<String> created = addPhoto(s.actor(), s.bookingId(), null);

        assertThat(created.getStatusCode()).as("body=%s", created.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(created.getHeaders().getCacheControl()).contains("no-store");
        assertThat(data(created).path("text").isNull()).isTrue();
        assertThat(data(created).path("photos")).hasSize(1);
        assertThat(data(created).path("photos").get(0).path("url").asText()).contains("X-Amz-Expires=900");
        assertThat(data(created).path("photoUrlsExpireAt").isNull()).isFalse();
        assertThat(fake().liveKeys()).hasSize(1);
        assertThat(rows("client_note_photos")).isEqualTo(1);
    }

    @Test
    @DisplayName("text + 2 photos by PUT, POST, POST, each sending the previous version: the version grows on every write, photo add and delete included")
    void should_growVersionOnEveryWrite_when_textAndPhotosSaved() {
        Setup s = completed();

        ResponseEntity<String> text = putText(s.actor(), s.bookingId(), "Фото", null);
        ResponseEntity<String> first = addPhoto(s.actor(), s.bookingId(), version(text));
        ResponseEntity<String> second = addPhoto(s.actor(), s.bookingId(), version(first));
        String firstPhotoId = data(second).path("photos").get(0).path("id").asText();
        ResponseEntity<String> removed = deletePhoto(s.actor(), s.bookingId(), firstPhotoId, version(second));

        assertThat(text.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(removed.getStatusCode()).as("body=%s", removed.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(List.of(version(text), version(first), version(second), version(removed)))
                .isSorted().doesNotHaveDuplicates();
        assertThat(data(second).path("photos")).hasSize(2);
        assertThat(data(removed).path("photos")).hasSize(1);
        assertThat(jdbcTemplate.queryForObject("SELECT version FROM client_notes", Long.class))
                .isEqualTo(version(removed));
    }

    // ── D5 content rule ──

    @Test
    @DisplayName("D5: blank PUT with no note -> 400 CLIENT_NOTE_EMPTY and no row")
    void should_return400Empty_when_blankTextAndNoNote() {
        Setup s = completed();

        ResponseEntity<String> blank = putText(s.actor(), s.bookingId(), "   ", null);

        assertThat(blank.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(code(blank)).isEqualTo("CLIENT_NOTE_EMPTY");
        assertThat(rows("client_notes")).isZero();
    }

    @Test
    @DisplayName("D5: blank PUT on a note with a photo -> 200, text null, photo kept; blank PUT on a text-only note -> 400")
    void should_clearTextOnlyWhilePhotoRemains_when_blankPut() {
        Setup withPhoto = completed();
        Setup textOnly = completed();
        long photoNote = version(seedNote(withPhoto.actor(), withPhoto.bookingId(), "t", 1));
        long textNote = version(putText(textOnly.actor(), textOnly.bookingId(), "t"));

        ResponseEntity<String> cleared = putText(withPhoto.actor(), withPhoto.bookingId(), "  ", photoNote);
        ResponseEntity<String> rejected = putText(textOnly.actor(), textOnly.bookingId(), "  ", textNote);

        assertThat(cleared.getStatusCode()).as("body=%s", cleared.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(data(cleared).path("text").isNull()).isTrue();
        assertThat(data(cleared).path("photos")).hasSize(1);
        assertThat(rejected.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(code(rejected)).isEqualTo("CLIENT_NOTE_EMPTY");
        assertThat(data(noteCall(textOnly.actor(), textOnly.bookingId(), HttpMethod.GET)).path("note").path("text")
                .asText()).isEqualTo("t");
    }

    @Test
    @DisplayName("D5: deleting the last photo of a text-less note -> 400 CLIENT_NOTE_EMPTY, photo row and blob kept; the note is never deleted implicitly")
    void should_keepLastPhoto_when_noteHasNoText() {
        Setup s = completed();
        JsonNode note = data(addPhoto(s.actor(), s.bookingId(), null));

        ResponseEntity<String> response = deletePhoto(s.actor(), s.bookingId(),
                note.path("photos").get(0).path("id").asText(), note.path("version").asLong());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(code(response)).isEqualTo("CLIENT_NOTE_EMPTY");
        assertThat(rows("client_note_photos")).isEqualTo(1);
        assertThat(rows("client_notes")).isEqualTo(1);
        assertThat(fake().liveKeys()).hasSize(1);
    }

    @Test
    @DisplayName("photo DELETE on a note with text -> 200; the blob is gone from the bucket only after commit")
    void should_purgeBlobAfterCommit_when_photoDeletedFromTextNote() {
        Setup s = completed();
        JsonNode note = data(seedNote(s.actor(), s.bookingId(), "текст", 1));
        String key = jdbcTemplate.queryForObject("SELECT object_key FROM client_note_photos", String.class);
        assertThat(fake().liveKeys()).contains(key);

        ResponseEntity<String> removed = deletePhoto(s.actor(), s.bookingId(),
                note.path("photos").get(0).path("id").asText(), note.path("version").asLong());

        assertThat(removed.getStatusCode()).as("body=%s", removed.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(data(removed).path("photos")).isEmpty();
        assertThat(data(removed).path("photoUrlsExpireAt").isNull()).isTrue();
        assertThat(rows("client_note_photos")).isZero();
        assertThat(fake().liveKeys()).isEmpty();
    }

    // ── cap and malformed photo requests ──

    @Test
    @DisplayName("cap: the 3rd photo POST -> 409 CLIENT_NOTE_PHOTO_LIMIT_REACHED and nothing is stored")
    void should_return409PhotoLimit_when_thirdPhoto() {
        Setup s = completed();
        long version = version(seedNote(s.actor(), s.bookingId(), "t", 2));

        ResponseEntity<String> third = addPhoto(s.actor(), s.bookingId(), version);

        assertThat(third.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(code(third)).isEqualTo("CLIENT_NOTE_PHOTO_LIMIT_REACHED");
        assertThat(rows("client_note_photos")).isEqualTo(2);
        assertThat(fake().liveKeys()).hasSize(2);
    }

    @Test
    @DisplayName("photo POST with 2 file parts or none -> 400, nothing stored")
    void should_return400_when_zeroOrTwoFileParts() {
        Setup s = completed();
        MultiValueMap<String, Object> two = new LinkedMultiValueMap<>();
        two.add("file", fileResource(ImageFixtures.jpeg()));
        two.add("file", fileResource(ImageFixtures.jpeg()));
        MultiValueMap<String, Object> none = new LinkedMultiValueMap<>();
        none.add("version", "0");

        ResponseEntity<String> twoFiles = postPhoto(s.actor(), s.bookingId(), two);
        ResponseEntity<String> noFile = postPhoto(s.actor(), s.bookingId(), none);

        assertThat(twoFiles.getStatusCode()).as("body=%s", twoFiles.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(noFile.getStatusCode()).as("body=%s", noFile.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rows("client_notes")).isZero();
        assertThat(fake().liveKeys()).isEmpty();
    }

    @Test
    @DisplayName("a 4.9 MB photo POST succeeds under the untouched 6 MB multipart cap: 201")
    void should_acceptLargePhoto_when_withinFiveMegabytes() {
        Setup s = completed();

        ResponseEntity<String> response = addPhoto(s.actor(), s.bookingId(), null, ImageFixtures.jpegOfSize(4_900_000));

        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(rows("client_note_photos")).isEqualTo(1);
    }

    @Test
    @DisplayName("a photo over 5 MB -> 413 (as the portfolio add), nothing stored")
    void should_return413_when_photoOverFiveMegabytes() {
        Setup s = completed();

        ResponseEntity<String> response = addPhoto(s.actor(), s.bookingId(), null,
                ImageFixtures.jpegOfSize(5 * 1024 * 1024 + 1));

        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
        assertThat(rows("client_notes")).isZero();
        assertThat(fake().liveKeys()).isEmpty();
    }

    // ── version ──

    @Test
    @DisplayName("stale version on PUT, photo POST and photo DELETE -> 409 CLIENT_NOTE_CONFLICT; nothing changes")
    void should_return409_when_versionStale() {
        Setup s = completed();
        JsonNode first = data(seedNote(s.actor(), s.bookingId(), "one", 1));
        long stale = first.path("version").asLong();
        String photoId = first.path("photos").get(0).path("id").asText();
        putText(s.actor(), s.bookingId(), "two", stale);

        ResponseEntity<String> put = putText(s.actor(), s.bookingId(), "three", stale);
        ResponseEntity<String> post = addPhoto(s.actor(), s.bookingId(), stale);
        ResponseEntity<String> delete = deletePhoto(s.actor(), s.bookingId(), photoId, stale);

        for (ResponseEntity<String> response : List.of(put, post, delete)) {
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(code(response)).isEqualTo("CLIENT_NOTE_CONFLICT");
        }
        JsonNode note = data(noteCall(s.actor(), s.bookingId(), HttpMethod.GET)).path("note");
        assertThat(note.path("text").asText()).isEqualTo("two");
        assertThat(note.path("photos")).hasSize(1);
        assertThat(fake().liveKeys()).hasSize(1);
    }

    @Test
    @DisplayName("null version on an existing note -> 409 on PUT and photo POST; the photo DELETE without version -> 400")
    void should_return409_when_versionNullOnExistingNote() {
        Setup s = completed();
        JsonNode note = data(seedNote(s.actor(), s.bookingId(), "t", 1));

        ResponseEntity<String> put = putText(s.actor(), s.bookingId(), "x", null);
        ResponseEntity<String> post = addPhoto(s.actor(), s.bookingId(), null);
        ResponseEntity<String> delete = deletePhoto(s.actor(), s.bookingId(),
                note.path("photos").get(0).path("id").asText(), null);

        assertThat(put.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(code(put)).isEqualTo("CLIENT_NOTE_CONFLICT");
        assertThat(post.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(code(post)).isEqualTo("CLIENT_NOTE_CONFLICT");
        assertThat(delete.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rows("client_note_photos")).isEqualTo(1);
    }

    @Test
    @DisplayName("version set on a missing note -> 409 CLIENT_NOTE_CONFLICT on PUT, photo POST and photo DELETE, nothing stored")
    void should_return409_when_versionSetOnMissingNote() {
        Setup s = completed();

        ResponseEntity<String> put = putText(s.actor(), s.bookingId(), "x", 0L);
        ResponseEntity<String> post = addPhoto(s.actor(), s.bookingId(), 0L);
        ResponseEntity<String> delete = deletePhoto(s.actor(), s.bookingId(), UUID.randomUUID(), 0L);

        for (ResponseEntity<String> response : List.of(put, post, delete)) {
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(code(response)).isEqualTo("CLIENT_NOTE_CONFLICT");
        }
        assertThat(rows("client_notes")).isZero();
        assertThat(fake().liveKeys()).isEmpty();
    }

    @Test
    @DisplayName("two concurrent creating photo POSTs: one 201 and one 409, never a 500; exactly one note and one blob survive")
    void should_returnOne201AndOne409_when_twoCreatingPhotoPostsRace() throws Exception {
        Setup s = completed();
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Future<ResponseEntity<String>>> calls = new ArrayList<>();
        try {
            for (int i = 0; i < 2; i++) {
                calls.add(pool.submit(() -> {
                    go.await();
                    return addPhoto(s.actor(), s.bookingId(), null);
                }));
            }
            go.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<ResponseEntity<String>> call : calls) {
                statuses.add(call.get().getStatusCode().value());
            }

            assertThat(statuses).containsExactlyInAnyOrder(201, 409);
        } finally {
            pool.shutdownNow();
        }
        assertThat(rows("client_notes")).isEqualTo(1);
        assertThat(rows("client_note_photos")).isEqualTo(1);
        assertThat(fake().liveKeys()).as("the loser's uploaded blob is discarded").hasSize(1);
    }

    // ── write window ──

    @Test
    @DisplayName("window: a creating PUT or photo POST on a CONFIRMED booking that has not started -> 409 CLIENT_NOTE_NOT_WRITABLE")
    void should_return409NotWritable_when_createOnNotStartedBooking() {
        Master master = newMaster();
        UUID booking = booking(master, fixtures.seedUser(Role.CLIENT).userId(), "CONFIRMED", daysAgo(-2));

        ResponseEntity<String> put = putText(master.actor(), booking, "рано");
        ResponseEntity<String> post = addPhoto(master.actor(), booking, null);

        assertThat(put.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(code(put)).isEqualTo("CLIENT_NOTE_NOT_WRITABLE");
        assertThat(post.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(code(post)).isEqualTo("CLIENT_NOTE_NOT_WRITABLE");
        assertThat(rows("client_notes")).isZero();
        assertThat(fake().liveKeys()).isEmpty();
    }

    @Test
    @DisplayName("CLI-106: a creating PUT or photo POST on a booking whose client erased their account -> 409 CLIENT_NOTE_NOT_WRITABLE")
    void should_return409NotWritable_when_createAfterClientErased() {
        Master master = newMaster();
        Actor client = fixtures.seedUser(Role.CLIENT);
        UUID booking = completedBooking(master, client.userId(), daysAgo(2));
        assertThat(get(client, "/api/v1/users/me", HttpMethod.DELETE).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        ResponseEntity<String> put = putText(master.actor(), booking, "після видалення");
        ResponseEntity<String> post = addPhoto(master.actor(), booking, null);

        assertThat(put.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(code(put)).isEqualTo("CLIENT_NOTE_NOT_WRITABLE");
        assertThat(post.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(code(post)).isEqualTo("CLIENT_NOTE_NOT_WRITABLE");
        assertThat(rows("client_notes")).isZero();
        assertThat(fake().liveKeys()).isEmpty();
    }

    @Test
    @DisplayName("CLI-106: a creating PUT or photo POST on a booking whose guest PII was anonymised -> 409 CLIENT_NOTE_NOT_WRITABLE")
    void should_return409NotWritable_when_createAfterGuestAnonymised() {
        Master master = newMaster();
        Instant cutoff = OffsetDateTime.now(ZoneOffset.UTC).minusMonths(12).toInstant();
        UUID booking = guestBooking(master, "LINK", "+380501234567", cutoff.atOffset(ZoneOffset.UTC).minusDays(30));
        anonymisation.anonymiseDue(cutoff);
        assertThat(jdbcTemplate.queryForObject("SELECT guest_pii_anonymised_at IS NOT NULL FROM bookings WHERE id = ?",
                Boolean.class, booking)).as("the run anonymised the guest").isTrue();

        ResponseEntity<String> put = putText(master.actor(), booking, "після анонімізації");
        ResponseEntity<String> post = addPhoto(master.actor(), booking, null);

        assertThat(put.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(code(put)).isEqualTo("CLIENT_NOTE_NOT_WRITABLE");
        assertThat(post.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(code(post)).isEqualTo("CLIENT_NOTE_NOT_WRITABLE");
        assertThat(rows("client_notes")).isZero();
    }

    @Test
    @DisplayName("CLI-106: a walk-in booking with no phone (STAFF, attached client, guest_phone NULL) is still writable")
    void should_createNote_when_walkInHasNoPhone() {
        Master master = newMaster();
        UUID booking = staffBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));

        ResponseEntity<String> put = putText(master.actor(), booking, "без телефону");

        assertThat(put.getStatusCode()).as("body=%s", put.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(rows("client_notes")).isEqualTo(1);
    }

    @Test
    @DisplayName("CLI-E17: a photo POST on an existing note of a since-DECLINED booking -> 201")
    void should_addPhoto_when_bookingDeclinedAfterNoteExisted() {
        Setup s = completed();
        long version = version(putText(s.actor(), s.bookingId(), "до відмови"));
        jdbcTemplate.update("UPDATE bookings SET status = 'DECLINED' WHERE id = ?", s.bookingId());

        ResponseEntity<String> response = addPhoto(s.actor(), s.bookingId(), version);

        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(data(response).path("photos")).hasSize(1);
    }

    // ── swap, text rules ──

    @Test
    @DisplayName("swap on a full text-less note [A, B]: delete A, add C, delete B ends with [C]; photos are ordered by created_at")
    void should_endWithC_when_swapOnFullTextlessNote() {
        Setup s = completed();
        JsonNode a = data(addPhoto(s.actor(), s.bookingId(), null));
        JsonNode ab = data(addPhoto(s.actor(), s.bookingId(), a.path("version").asLong()));
        String idA = ab.path("photos").get(0).path("id").asText();
        String idB = ab.path("photos").get(1).path("id").asText();

        JsonNode noA = data(deletePhoto(s.actor(), s.bookingId(), idA, ab.path("version").asLong()));
        JsonNode withC = data(addPhoto(s.actor(), s.bookingId(), noA.path("version").asLong()));
        String idC = withC.path("photos").get(1).path("id").asText();
        ResponseEntity<String> noB = deletePhoto(s.actor(), s.bookingId(), idB, withC.path("version").asLong());

        assertThat(withC.path("photos").get(0).path("id").asText()).as("B was added before C").isEqualTo(idB);
        assertThat(noB.getStatusCode()).as("body=%s", noB.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(data(noB).path("photos")).hasSize(1);
        assertThat(data(noB).path("photos").get(0).path("id").asText()).isEqualTo(idC);
        assertThat(fake().liveKeys()).hasSize(1);
    }

    @Test
    @DisplayName("text: 2001 chars -> 400, control characters -> 400, a multipart PUT -> 415; no row")
    void should_return400Or415_when_textInvalid() {
        Setup s = completed();

        ResponseEntity<String> tooLong = putText(s.actor(), s.bookingId(), "a".repeat(2001));
        ResponseEntity<String> control = putText(s.actor(), s.bookingId(), "a\u0007b");
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("text", "x");
        org.springframework.http.HttpHeaders headers = auth(s.actor());
        headers.setContentType(org.springframework.http.MediaType.MULTIPART_FORM_DATA);
        ResponseEntity<String> multipart = restTemplate.exchange(NOTE_URL.formatted(s.bookingId()), HttpMethod.PUT,
                new org.springframework.http.HttpEntity<>(form, headers), String.class);

        assertThat(tooLong.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(control.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(multipart.getStatusCode()).isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
        assertThat(rows("client_notes")).isZero();
    }

    @Test
    @DisplayName("an unknown photoId -> 404")
    void should_return404_when_photoUnknown() {
        Setup s = completed();
        long version = version(seedNote(s.actor(), s.bookingId(), "t", 1));

        ResponseEntity<String> response = deletePhoto(s.actor(), s.bookingId(), UUID.randomUUID(), version);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(rows("client_note_photos")).isEqualTo(1);
    }

    @Test
    @DisplayName("IDOR: DELETE of a REAL photoId that belongs to the caller's OTHER note -> 404, both notes' rows and blobs unchanged")
    void should_return404_when_photoIdBelongsToCallersOtherNote() {
        Setup s = completed();
        UUID otherBooking = completedBooking(s.master(), s.clientId(), daysAgo(3));
        long version = version(seedNote(s.actor(), s.bookingId(), "t", 1));
        String foreignPhotoId = data(seedNote(s.actor(), otherBooking, "u", 1)).path("photos").get(0).path("id").asText();
        java.util.Set<String> blobsBefore = new java.util.HashSet<>(fake().liveKeys());

        ResponseEntity<String> response = deletePhoto(s.actor(), s.bookingId(), foreignPhotoId, version);

        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(rows("client_note_photos")).isEqualTo(2);
        assertThat(fake().liveKeys()).isEqualTo(blobsBefore);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM client_note_photos WHERE id = ?::uuid",
                Integer.class, foreignPhotoId)).isEqualTo(1);
    }

    @Test
    @DisplayName("IDOR: DELETE of a REAL photoId that belongs to ANOTHER master's note, via the caller's own booking -> 404, rows and blobs unchanged")
    void should_return404_when_photoIdBelongsToAnotherMastersNote() {
        Setup s = completed();
        Setup other = completed();
        long version = version(seedNote(s.actor(), s.bookingId(), "t", 1));
        String foreignPhotoId = data(seedNote(other.actor(), other.bookingId(), "u", 1)).path("photos").get(0).path("id")
                .asText();
        java.util.Set<String> blobsBefore = new java.util.HashSet<>(fake().liveKeys());

        ResponseEntity<String> response = deletePhoto(s.actor(), s.bookingId(), foreignPhotoId, version);

        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(rows("client_note_photos")).isEqualTo(2);
        assertThat(fake().liveKeys()).isEqualTo(blobsBefore);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM client_note_photos WHERE id = ?::uuid",
                Integer.class, foreignPhotoId)).isEqualTo(1);
    }

    @Test
    @DisplayName("D5 race: two concurrent photo DELETEs on a text-less note with 2 photos: one 200 and one 409 (never 500), exactly one photo and one blob survive")
    void should_neverLeaveEmptyNote_when_twoPhotoDeletesRace() throws Exception {
        Setup s = completed();
        JsonNode note = data(seedNote(s.actor(), s.bookingId(), null, 2));
        long version = note.path("version").asLong();
        List<String> photoIds = List.of(note.path("photos").get(0).path("id").asText(),
                note.path("photos").get(1).path("id").asText());
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<ResponseEntity<String>>> calls = new ArrayList<>();
            for (String photoId : photoIds) {
                calls.add(pool.submit(() -> {
                    go.await();
                    return deletePhoto(s.actor(), s.bookingId(), photoId, version);
                }));
            }
            go.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<ResponseEntity<String>> call : calls) {
                statuses.add(call.get().getStatusCode().value());
            }

            assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        } finally {
            pool.shutdownNow();
        }
        assertThat(rows("client_notes")).isEqualTo(1);
        assertThat(rows("client_note_photos")).as("a text-less note is never left empty").isEqualTo(1);
        assertThat(fake().liveKeys()).hasSize(1);
    }

    @Test
    @DisplayName("cap race: two concurrent photo POSTs on a note with 1 photo: one 201 and one 409 (never 500), never 3 photos; the loser's blob is discarded")
    void should_neverExceedTwoPhotos_when_twoPhotoPostsRace() throws Exception {
        Setup s = completed();
        long version = version(seedNote(s.actor(), s.bookingId(), "t", 1));
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<ResponseEntity<String>>> calls = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                calls.add(pool.submit(() -> {
                    go.await();
                    return addPhoto(s.actor(), s.bookingId(), version);
                }));
            }
            go.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<ResponseEntity<String>> call : calls) {
                statuses.add(call.get().getStatusCode().value());
            }

            assertThat(statuses).containsExactlyInAnyOrder(201, 409);
        } finally {
            pool.shutdownNow();
        }
        assertThat(rows("client_note_photos")).isEqualTo(2);
        assertThat(fake().liveKeys()).as("the loser's uploaded blob is discarded").hasSize(2);
    }

    @Test
    @DisplayName("DELETE note 204 removes rows and blobs; a second DELETE is 404")
    void should_deleteRowsAndBlobs_when_noteDeleted() {
        Setup s = completed();
        seedNote(s.actor(), s.bookingId(), "bye", 2);
        assertThat(fake().liveKeys()).hasSize(2);

        ResponseEntity<String> deleted = noteCall(s.actor(), s.bookingId(), HttpMethod.DELETE);
        ResponseEntity<String> again = noteCall(s.actor(), s.bookingId(), HttpMethod.DELETE);

        assertThat(deleted.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(rows("client_notes")).isZero();
        assertThat(rows("client_note_photos")).isZero();
        assertThat(fake().liveKeys()).isEmpty();
    }

    @Test
    @DisplayName("another independent master gets 404 on PUT, photo POST and photo DELETE; a CLIENT gets 403")
    void should_hideBooking_when_notOwner() {
        Setup s = completed();
        Actor stranger = newMaster().actor();
        Actor client = fixtures.seedUser(Role.CLIENT);

        ResponseEntity<String> put = putText(stranger, s.bookingId(), "x");
        ResponseEntity<String> post = addPhoto(stranger, s.bookingId(), null);
        ResponseEntity<String> delete = deletePhoto(stranger, s.bookingId(), UUID.randomUUID(), 0L);
        ResponseEntity<String> asClient = noteCall(client, s.bookingId(), HttpMethod.GET);

        assertThat(put.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(post.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(delete.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(asClient.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(rows("client_notes")).isZero();
        assertThat(fake().liveKeys()).isEmpty();
    }

    // ── rollback ──

    @Test
    @DisplayName("a photo POST whose write transaction fails removes the uploaded key from the bucket and leaves no row")
    void should_removeUploadedKey_when_photoWriteFails() {
        Setup s = completed();
        Mockito.doThrow(new QueryTimeoutException("boom")).when(repositorySpy).saveAndFlush(Mockito.any());

        ResponseEntity<String> response = addPhoto(s.actor(), s.bookingId(), null);

        assertThat(response.getStatusCode().is5xxServerError()).as("body=%s", response.getBody()).isTrue();
        assertThat(rows("client_notes")).isZero();
        assertThat(rows("client_note_photos")).isZero();
        assertThat(fake().liveKeys()).as("the uploaded blob is discarded").isEmpty();
    }
}
