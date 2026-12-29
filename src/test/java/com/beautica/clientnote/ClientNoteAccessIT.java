package com.beautica.clientnote;

import com.beautica.auth.Role;
import com.beautica.support.ScheduleTestFixtures.Actor;
import tools.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 622 access matrix A1-A8 (every route x every role) plus CLI-E17 (decline / cancel after a note: the note stays
 * and the author can still edit it). Real stack, real Postgres, in-memory private bucket.
 */
@Import(AbstractClientNoteIT.FakePrivateStorage.class)
@DisplayName("Client notes access control — phase 622 rows A1-A8, CLI-E17")
class ClientNoteAccessIT extends AbstractClientNoteIT {

    private static final String SECRET = "Секретна нотатка про алергію";

    /** The seven routes of the phase, as {@code (method, url)} for a booking and its client. */
    private List<ResponseEntity<String>> callAllRoutes(Actor actor, UUID bookingId, UUID clientUserId,
                                                       UUID guestAnchorBookingId) {
        List<ResponseEntity<String>> responses = new ArrayList<>();
        responses.add(noteCall(actor, bookingId, HttpMethod.GET));
        responses.add(putText(actor, bookingId, "x"));
        responses.add(addPhoto(actor, bookingId, null));
        responses.add(deletePhoto(actor, bookingId, UUID.randomUUID(), 0L));
        responses.add(noteCall(actor, bookingId, HttpMethod.DELETE));
        responses.add(listForUser(actor, clientUserId));
        responses.add(listForGuest(actor, guestAnchorBookingId));
        return responses;
    }

    // ── A1 / A2 ──

    @Test
    @DisplayName("A1 — INDEPENDENT_MASTER, own COMPLETED booking: PUT 200, photo POST 201, GET 200 with the text, photo DELETE 200, DELETE 204")
    void should_allowPutGetDelete_when_ownCompletedBooking() {
        Master master = newMaster();
        UUID bookingId = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));

        ResponseEntity<String> put = putText(master.actor(), bookingId, SECRET);
        ResponseEntity<String> post = addPhoto(master.actor(), bookingId, data(put).path("version").asLong());
        ResponseEntity<String> get = noteCall(master.actor(), bookingId, HttpMethod.GET);
        ResponseEntity<String> photoDelete = deletePhoto(master.actor(), bookingId,
                data(post).path("photos").get(0).path("id").asText(), data(post).path("version").asLong());
        ResponseEntity<String> delete = noteCall(master.actor(), bookingId, HttpMethod.DELETE);

        assertThat(put.getStatusCode()).as("put body=%s", put.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(post.getStatusCode()).as("post body=%s", post.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(photoDelete.getStatusCode()).as("photo delete body=%s", photoDelete.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(get.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(data(get).path("note").path("text").asText()).isEqualTo(SECRET);
        assertThat(delete.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(noteRowsOf(bookingId)).isZero();
    }

    @Test
    @DisplayName("A2 — own CONFIRMED booking that has started: PUT create 200; photo POST create 201")
    void should_allowCreate_when_confirmedBookingHasStarted() {
        Master master = newMaster();
        UUID textBooking = booking(master, fixtures.seedUser(Role.CLIENT).userId(), "CONFIRMED",
                OffsetDateTime.now().minusMinutes(30));
        UUID photoBooking = booking(master, fixtures.seedUser(Role.CLIENT).userId(), "CONFIRMED",
                OffsetDateTime.now().minusHours(5));

        ResponseEntity<String> put = putText(master.actor(), textBooking, SECRET);
        ResponseEntity<String> post = addPhoto(master.actor(), photoBooking, null);

        assertThat(put.getStatusCode()).as("put body=%s", put.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(post.getStatusCode()).as("post body=%s", post.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(noteRowsOf(textBooking)).isEqualTo(1);
        assertThat(noteRowsOf(photoBooking)).isEqualTo(1);
    }

    // ── A3 ──

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"CANCELLED", "DECLINED"})
    @DisplayName("A3 — own CANCELLED / DECLINED booking: create is 409 CLIENT_NOTE_NOT_WRITABLE and nothing is stored")
    void should_return409_when_createOnCancelledOrDeclinedBooking(String status) {
        Master master = newMaster();
        UUID bookingId = booking(master, fixtures.seedUser(Role.CLIENT).userId(), status, daysAgo(2));

        ResponseEntity<String> put = putText(master.actor(), bookingId, SECRET);
        ResponseEntity<String> post = addPhoto(master.actor(), bookingId, null);

        assertThat(put.getStatusCode()).as("body=%s", put.getBody()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(data(put).path("code").asText()).isEqualTo("CLIENT_NOTE_NOT_WRITABLE");
        assertThat(post.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(data(post).path("code").asText()).isEqualTo("CLIENT_NOTE_NOT_WRITABLE");
        assertThat(rows("client_notes")).isZero();
        assertThat(fake().liveKeys()).isEmpty();
    }

    @Test
    @DisplayName("A3 — own CONFIRMED booking that has not started yet: create is 409 CLIENT_NOTE_NOT_WRITABLE")
    void should_return409_when_createBeforeConfirmedBookingStarts() {
        Master master = newMaster();
        UUID bookingId = booking(master, fixtures.seedUser(Role.CLIENT).userId(), "CONFIRMED",
                OffsetDateTime.now().plusHours(2));

        ResponseEntity<String> put = putText(master.actor(), bookingId, SECRET);
        ResponseEntity<String> post = addPhoto(master.actor(), bookingId, null);
        ResponseEntity<String> block = noteCall(master.actor(), bookingId, HttpMethod.GET);

        assertThat(post.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(put.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(data(put).path("code").asText()).isEqualTo("CLIENT_NOTE_NOT_WRITABLE");
        assertThat(data(block).path("writable").asBoolean()).as("block says not writable yet").isFalse();
        assertThat(rows("client_notes")).isZero();
    }

    // ── A4 ──

    @Test
    @DisplayName("A4 — another independent master: GET / PUT / DELETE on the booking are 404 and the owner's note is untouched")
    void should_return404_when_bookingBelongsToAnotherMaster() {
        Master owner = newMaster();
        Master stranger = newMaster();
        UUID bookingId = completedBooking(owner, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        JsonNode created = data(putText(owner.actor(), bookingId, SECRET));

        ResponseEntity<String> get = noteCall(stranger.actor(), bookingId, HttpMethod.GET);
        ResponseEntity<String> put = putText(stranger.actor(), bookingId, "hijack",
                created.path("version").asLong());
        ResponseEntity<String> delete = noteCall(stranger.actor(), bookingId, HttpMethod.DELETE);
        ResponseEntity<String> post = addPhoto(stranger.actor(), bookingId, created.path("version").asLong());
        ResponseEntity<String> photoDelete = deletePhoto(stranger.actor(), bookingId, UUID.randomUUID(),
                created.path("version").asLong());
        assertThat(post.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(photoDelete.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(get.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(put.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(delete.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(get.getBody()).as("no existence or content leak").doesNotContain(SECRET);
        assertThat(data(noteCall(owner.actor(), bookingId, HttpMethod.GET)).path("note").path("text").asText())
                .isEqualTo(SECRET);
    }

    @Test
    @DisplayName("A4 — an unknown booking id is the same 404 as a foreign one")
    void should_return404_when_bookingDoesNotExist() {
        Master master = newMaster();

        ResponseEntity<String> get = noteCall(master.actor(), UUID.randomUUID(), HttpMethod.GET);

        assertThat(get.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ── A5 ──

    @Test
    @DisplayName("A5 — the list of a client with notes by two masters holds only the caller's own note, block count too")
    void should_listOnlyOwnNotes_when_anotherMasterAlsoNotedTheSameClient() {
        Master mine = newMaster();
        Master other = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID myBooking = completedBooking(mine, clientId, daysAgo(5));
        UUID otherBooking = completedBooking(other, clientId, daysAgo(4));
        String myNoteId = data(putText(mine.actor(), myBooking, "моя")).path("id").asText();
        putText(other.actor(), otherBooking, "чужа");

        ResponseEntity<String> list = listForUser(mine.actor(), clientId);
        ResponseEntity<String> block = noteCall(mine.actor(), myBooking, HttpMethod.GET);

        assertThat(list.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(data(list).path("items")).hasSize(1);
        assertThat(data(list).path("items").get(0).path("id").asText()).isEqualTo(myNoteId);
        assertThat(list.getBody()).doesNotContain("чужа");
        assertThat(data(block).path("notesCount").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("A5 — a master with no booking of the client gets 404 on that client's list, never the other master's notes")
    void should_return404_when_clientNotInCallersScope() {
        Master mine = newMaster();
        Master other = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID otherBooking = completedBooking(other, clientId, daysAgo(4));
        putText(other.actor(), otherBooking, "чужа");

        ResponseEntity<String> list = listForUser(mine.actor(), clientId);

        assertThat(list.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(list.getBody()).doesNotContain("чужа");
    }

    // ── A6 ──

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Role.class, names = {"SALON_OWNER", "SALON_ADMIN"})
    @DisplayName("A6 (624 D9) — a salon owner / admin who is not the booking's master (here: an independent master's booking) gets the plain 403 on all 7 routes, same body, nothing written or leaked")
    void should_return403OnAllRoutes_when_salonRole(Role role) {
        Master master = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID bookingId = completedBooking(master, clientId, daysAgo(2));
        putText(master.actor(), bookingId, SECRET);
        Actor salonRole = fixtures.seedUser(role);

        List<ResponseEntity<String>> responses = callAllRoutes(salonRole, bookingId, clientId, bookingId);

        assertThat(responses).extracting(r -> r.getStatusCode().value()).containsOnly(403);
        Set<String> bodies = new HashSet<>();
        responses.forEach(r -> bodies.add(r.getBody().replaceAll("\"requestId\":\"[^\"]*\"", "\"requestId\":\"-\"")));
        assertThat(bodies).as("one plain 403 body (modulo requestId) for every route, role=%s", role).hasSize(1);
        assertThat(bodies.iterator().next()).doesNotContain(SECRET);
        assertThat(data(noteCall(master.actor(), bookingId, HttpMethod.GET)).path("note").path("text").asText())
                .as("the note survived the salon role's PUT / DELETE").isEqualTo(SECRET);
    }

    // ── A7 ──

    @Test
    @DisplayName("A7 — the booking's own CLIENT gets 403 on all 7 routes and the note is never reachable by them")
    void should_return403OnAllRoutes_when_callerIsTheBookingsClient() {
        Master master = newMaster();
        Actor client = fixtures.seedUser(Role.CLIENT);
        UUID bookingId = completedBooking(master, client.userId(), daysAgo(2));
        putText(master.actor(), bookingId, SECRET);

        List<ResponseEntity<String>> responses = callAllRoutes(client, bookingId, client.userId(), bookingId);

        assertThat(responses).extracting(r -> r.getStatusCode().value()).containsOnly(403);
        responses.forEach(r -> assertThat(r.getBody()).doesNotContain(SECRET));
        assertThat(noteRowsOf(bookingId)).as("the CLIENT's DELETE did not remove the note").isEqualTo(1);
    }

    @Test
    @DisplayName("A7 / BOOK-94 — GET /bookings/{id} for the CLIENT has no note field and never carries the note text")
    void should_exposeNoNoteField_when_clientReadsBookingDetail() throws Exception {
        Master master = newMaster();
        Actor client = fixtures.seedUser(Role.CLIENT);
        UUID bookingId = completedBooking(master, client.userId(), daysAgo(2));
        putText(master.actor(), bookingId, SECRET);

        ResponseEntity<String> detail = get(client, "/api/v1/bookings/" + bookingId);

        assertThat(detail.getStatusCode()).as("body=%s", detail.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(detail.getBody()).doesNotContain(SECRET);
        List<String> names = new ArrayList<>();
        collectFieldNames(objectMapper.readTree(detail.getBody()), names);
        assertThat(names).as("field names of the booking detail")
                .noneMatch(n -> n.toLowerCase(Locale.ROOT).matches(".*(clientnote|latestnote|notescount|notetext|textsealed).*"))
                .doesNotContain("note", "notes");
    }

    @Test
    @DisplayName("A7 — the master's own view of GET /bookings/{id} carries no note field either (the block is its own route)")
    void should_exposeNoNoteField_when_masterReadsBookingDetail() throws Exception {
        Master master = newMaster();
        UUID bookingId = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        putText(master.actor(), bookingId, SECRET);

        ResponseEntity<String> detail = get(master.actor(), "/api/v1/bookings/" + bookingId);

        assertThat(detail.getStatusCode()).as("body=%s", detail.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(detail.getBody()).doesNotContain(SECRET);
    }

    // ── A8 ──

    @Test
    @DisplayName("A8 — anonymous: all 7 routes are 401")
    void should_return401OnAllRoutes_when_anonymous() {
        Master master = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID bookingId = completedBooking(master, clientId, daysAgo(2));
        putText(master.actor(), bookingId, SECRET);

        List<ResponseEntity<String>> responses = callAllRoutes(null, bookingId, clientId, bookingId);

        assertThat(responses).extracting(r -> r.getStatusCode().value()).containsOnly(401);
        responses.forEach(r -> assertThat(r.getBody() == null ? "" : r.getBody()).doesNotContain(SECRET));
        assertThat(noteRowsOf(bookingId)).isEqualTo(1);
    }

    // ── CLI-E17 ──

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"DECLINED", "CANCELLED"})
    @DisplayName("CLI-E17 — a booking declined / cancelled after a note: the note stays, is listed, editable and deletable")
    void should_keepNoteEditable_when_bookingDeclinedOrCancelledLater(String laterStatus) {
        Master master = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID bookingId = booking(master, clientId, "CONFIRMED", OffsetDateTime.now().minusHours(1));
        JsonNode created = data(putText(master.actor(), bookingId, "до скасування"));
        jdbcTemplate.update("UPDATE bookings SET status = ? WHERE id = ?", laterStatus, bookingId);

        ResponseEntity<String> block = noteCall(master.actor(), bookingId, HttpMethod.GET);
        ResponseEntity<String> list = listForUser(master.actor(), clientId);
        ResponseEntity<String> edit = putText(master.actor(), bookingId, "після скасування",
                created.path("version").asLong());

        assertThat(data(block).path("note").path("text").asText()).isEqualTo("до скасування");
        assertThat(data(block).path("note").path("editable").asBoolean()).isTrue();
        assertThat(data(block).path("writable").asBoolean()).as("an existing note stays writable").isTrue();
        assertThat(data(list).path("items")).hasSize(1);
        assertThat(edit.getStatusCode()).as("edit body=%s", edit.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(data(edit).path("text").asText()).isEqualTo("після скасування");
        assertThat(noteCall(master.actor(), bookingId, HttpMethod.DELETE).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
    }

    private static void collectFieldNames(JsonNode node, List<String> out) {
        if (node.isObject()) {
            node.properties().iterator().forEachRemaining(e -> {
                out.add(e.getKey());
                collectFieldNames(e.getValue(), out);
            });
        } else if (node.isArray()) {
            node.forEach(child -> collectFieldNames(child, out));
        }
    }
}
