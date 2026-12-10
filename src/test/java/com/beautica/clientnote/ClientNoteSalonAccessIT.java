package com.beautica.clientnote;

import com.beautica.auth.Role;
import com.beautica.support.ScheduleTestFixtures.Actor;
import com.beautica.support.ScheduleTestFixtures.SeededSalon;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 624 access matrix S1-S12 (D1, D2, D5-D7, D9): salon masters and the owner-as-master write; the owner and admin
 * read read-only; the admin never sees the owner's own notes. Real stack, real Postgres, in-memory private bucket.
 */
@Import(AbstractClientNoteIT.FakePrivateStorage.class)
@DisplayName("Client notes salon access control — phase 624 rows S1-S12")
class ClientNoteSalonAccessIT extends AbstractClientNoteIT {

    private static final String MASTER_NOTE = "Алергія на гель-лак";
    private static final String OWNER_NOTE = "Власна нотатка власниці";

    private JsonNode block(Actor actor, UUID bookingId) {
        ResponseEntity<String> response = noteCall(actor, bookingId, HttpMethod.GET);
        assertThat(response.getStatusCode()).as("block body=%s", response.getBody()).isEqualTo(HttpStatus.OK);
        return data(response);
    }

    private ResponseEntity<String> writeNote(Actor actor, UUID bookingId, String text) {
        ResponseEntity<String> response = putText(actor, bookingId, text);
        assertThat(response.getStatusCode()).as("seed body=%s", response.getBody()).isEqualTo(HttpStatus.OK);
        return response;
    }

    // ── S1 ──

    @Test
    @DisplayName("S1 — SALON_MASTER, own booking: PUT 200 stores the salon id, block shows the note editable + writable, DELETE 204")
    void should_writeReadDelete_when_salonMasterOwnBooking() {
        SeededSalon salon = newSalon();
        Master master = salonMaster(salon);
        UUID bookingId = salonBooking(salon, master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));

        writeNote(master.actor(), bookingId, MASTER_NOTE);
        JsonNode block = block(master.actor(), bookingId);
        ResponseEntity<String> delete = noteCall(master.actor(), bookingId, HttpMethod.DELETE);

        assertThat(block.path("note").path("text").asText()).isEqualTo(MASTER_NOTE);
        assertThat(block.path("note").path("editable").asBoolean()).isTrue();
        assertThat(block.path("note").path("author").path("left").asBoolean()).isFalse();
        assertThat(block.path("writable").asBoolean()).isTrue();
        assertThat(delete.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(noteRowsOf(bookingId)).isZero();
    }

    @Test
    @DisplayName("D3 — the note stores the booking's salon id; an independent master's note stores none")
    void should_storeSalonId_when_salonMasterWrites() {
        SeededSalon salon = newSalon();
        Master master = salonMaster(salon);
        UUID bookingId = salonBooking(salon, master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        Master independent = newMaster();
        UUID independentBooking = completedBooking(independent, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));

        writeNote(master.actor(), bookingId, MASTER_NOTE);
        writeNote(independent.actor(), independentBooking, MASTER_NOTE);

        assertThat(jdbcTemplate.queryForObject("SELECT salon_id FROM client_notes WHERE booking_id = ?", UUID.class,
                bookingId)).isEqualTo(salon.salonId());
        assertThat(jdbcTemplate.queryForObject("SELECT salon_id FROM client_notes WHERE booking_id = ?", UUID.class,
                independentBooking)).isNull();
    }

    // ── S2 ──

    @Test
    @DisplayName("S2 — a SALON_MASTER on another master's booking of the same salon: 404 on block, PUT, photo POST and DELETE; the note is untouched")
    void should_return404_when_salonMasterOnAnotherMastersBooking() {
        SeededSalon salon = newSalon();
        Master mine = salonMaster(salon);
        Master other = salonMaster(salon);
        UUID otherBooking = salonBooking(salon, other, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        writeNote(other.actor(), otherBooking, MASTER_NOTE);

        List<ResponseEntity<String>> responses = List.of(
                noteCall(mine.actor(), otherBooking, HttpMethod.GET),
                putText(mine.actor(), otherBooking, "x"),
                addPhoto(mine.actor(), otherBooking, null),
                noteCall(mine.actor(), otherBooking, HttpMethod.DELETE));

        assertThat(responses).extracting(r -> r.getStatusCode().value()).containsOnly(404);
        responses.forEach(r -> assertThat(r.getBody()).doesNotContain(MASTER_NOTE));
        assertThat(noteRowsOf(otherBooking)).isEqualTo(1);
    }

    // ── S3 ──

    @Test
    @DisplayName("S3 — SALON_OWNER on a booking of his owner-as-master row: PUT 200, block editable + writable, DELETE 204")
    void should_writeReadDelete_when_ownerOnOwnBooking() {
        SeededSalon salon = newSalon();
        Master owner = ownerMaster(salon);
        UUID bookingId = salonBooking(salon, owner, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));

        writeNote(salon.owner(), bookingId, OWNER_NOTE);
        JsonNode block = block(salon.owner(), bookingId);
        ResponseEntity<String> delete = noteCall(salon.owner(), bookingId, HttpMethod.DELETE);

        assertThat(block.path("note").path("text").asText()).isEqualTo(OWNER_NOTE);
        assertThat(block.path("note").path("editable").asBoolean()).isTrue();
        assertThat(block.path("note").path("author").path("isOwner").asBoolean()).isTrue();
        assertThat(block.path("writable").asBoolean()).isTrue();
        assertThat(delete.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    // ── S4 ──

    @Test
    @DisplayName("S4 / D7 — SALON_OWNER on a salon master's note: block reads it (editable=false, writable=false); PUT, photo POST, photo DELETE and DELETE are 403 and the note is untouched")
    void should_readOnly_when_ownerOnSalonMastersNote() {
        SeededSalon salon = newSalon();
        Master master = salonMaster(salon);
        UUID bookingId = salonBooking(salon, master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        writeNote(master.actor(), bookingId, MASTER_NOTE);

        JsonNode block = block(salon.owner(), bookingId);
        List<ResponseEntity<String>> writes = List.of(
                putText(salon.owner(), bookingId, "x"),
                addPhoto(salon.owner(), bookingId, null),
                deletePhoto(salon.owner(), bookingId, UUID.randomUUID(), 0L),
                noteCall(salon.owner(), bookingId, HttpMethod.DELETE));

        assertThat(block.path("note").path("text").asText()).isEqualTo(MASTER_NOTE);
        assertThat(block.path("note").path("editable").asBoolean()).isFalse();
        assertThat(block.path("writable").asBoolean()).isFalse();
        assertThat(block.path("notesCount").asInt()).isEqualTo(1);
        assertThat(writes).extracting(r -> r.getStatusCode().value()).containsOnly(403);
        assertThat(noteRowsOf(bookingId)).isEqualTo(1);
    }

    @Test
    @DisplayName("S4 — an owner with no note on a booking does not become the writer of a salon master's booking (PUT 403, nothing created)")
    void should_return403AndCreateNothing_when_ownerPutsOnMastersBookingWithoutNote() {
        SeededSalon salon = newSalon();
        Master master = salonMaster(salon);
        UUID bookingId = salonBooking(salon, master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));

        ResponseEntity<String> put = putText(salon.owner(), bookingId, "x");
        JsonNode block = block(salon.owner(), bookingId);

        assertThat(put.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(noteRowsOf(bookingId)).isZero();
        assertThat(block.path("writable").asBoolean()).isFalse();
    }

    // ── S5 / S9 ──

    @Test
    @DisplayName("S5 / S9 — SALON_ADMIN reads a salon master's note read-only; every write route is 403 (no master row), the note is untouched")
    void should_readOnly_when_adminOnSalonMastersNote() {
        SeededSalon salon = newSalon();
        Master master = salonMaster(salon);
        UUID bookingId = salonBooking(salon, master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        writeNote(master.actor(), bookingId, MASTER_NOTE);

        JsonNode block = block(salon.admin(), bookingId);
        List<ResponseEntity<String>> writes = List.of(
                putText(salon.admin(), bookingId, "x"),
                addPhoto(salon.admin(), bookingId, null),
                deletePhoto(salon.admin(), bookingId, UUID.randomUUID(), 0L),
                noteCall(salon.admin(), bookingId, HttpMethod.DELETE));

        assertThat(block.path("note").path("text").asText()).isEqualTo(MASTER_NOTE);
        assertThat(block.path("note").path("editable").asBoolean()).isFalse();
        assertThat(block.path("writable").asBoolean()).isFalse();
        assertThat(writes).extracting(r -> r.getStatusCode().value()).containsOnly(403);
        assertThat(noteRowsOf(bookingId)).isEqualTo(1);
    }

    @Test
    @DisplayName("S9 — SALON_ADMIN cannot create a note on any booking, even a COMPLETED one nobody wrote on")
    void should_return403_when_adminCreates() {
        SeededSalon salon = newSalon();
        Master master = salonMaster(salon);
        Master owner = ownerMaster(salon);
        UUID mastersBooking = salonBooking(salon, master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        UUID ownersBooking = salonBooking(salon, owner, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));

        assertThat(putText(salon.admin(), mastersBooking, "x").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(putText(salon.admin(), ownersBooking, "x").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(rows("client_notes")).isZero();
    }

    // ── S6 ──

    @Test
    @DisplayName("S6 / D6 — the admin never sees the owner's own note: block on the owner's booking has note=null and the count excludes it; the owner counts both; PUT is 403")
    void should_hideOwnersNote_when_adminReadsBlock() {
        SeededSalon salon = newSalon();
        Master master = salonMaster(salon);
        Master owner = ownerMaster(salon);
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID mastersBooking = salonBooking(salon, master, clientId, daysAgo(6));
        UUID ownersBooking = salonBooking(salon, owner, clientId, daysAgo(2));
        writeNote(master.actor(), mastersBooking, MASTER_NOTE);
        writeNote(salon.owner(), ownersBooking, OWNER_NOTE);

        JsonNode adminOnOwners = block(salon.admin(), ownersBooking);
        JsonNode ownerOnOwners = block(salon.owner(), ownersBooking);
        ResponseEntity<String> adminPut = putText(salon.admin(), ownersBooking, "x");

        assertThat(adminOnOwners.path("note").isNull()).as("note=null for the admin").isTrue();
        assertThat(adminOnOwners.path("notesCount").asInt()).as("owner's note not counted").isEqualTo(1);
        assertThat(adminOnOwners.path("latestNote").path("text").asText()).isEqualTo(MASTER_NOTE);
        assertThat(adminOnOwners.toString()).doesNotContain(OWNER_NOTE);
        assertThat(ownerOnOwners.path("notesCount").asInt()).isEqualTo(2);
        assertThat(adminPut.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ── S7 ──

    @Test
    @DisplayName("S7 — the owner and the admin of ANOTHER salon get 403 on the block, both salon lists and every write; nothing leaks")
    void should_return403_when_ownerOrAdminOfAnotherSalon() {
        SeededSalon salonA = newSalon();
        SeededSalon salonB = newSalon();
        Master master = salonMaster(salonA);
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID bookingId = salonBooking(salonA, master, clientId, daysAgo(2));
        writeNote(master.actor(), bookingId, MASTER_NOTE);

        List<ResponseEntity<String>> responses = new ArrayList<>();
        for (Actor outsider : List.of(salonB.owner(), salonB.admin())) {
            responses.add(noteCall(outsider, bookingId, HttpMethod.GET));
            responses.add(putText(outsider, bookingId, "x"));
            responses.add(noteCall(outsider, bookingId, HttpMethod.DELETE));
            responses.add(listForSalonUser(outsider, salonA.salonId(), clientId));
            responses.add(listForSalonGuest(outsider, salonA.salonId(), bookingId));
        }

        assertThat(responses).extracting(r -> r.getStatusCode().value()).containsOnly(403);
        responses.forEach(r -> assertThat(r.getBody()).doesNotContain(MASTER_NOTE));
        assertThat(noteRowsOf(bookingId)).isEqualTo(1);
    }

    // ── S8 ──

    @Test
    @DisplayName("S8 — SALON_OWNER on a departed master's note: readable with author.left=true and the name kept; PUT and DELETE are 403")
    void should_readDepartedMastersNote_when_owner() {
        SeededSalon salon = newSalon();
        Master master = salonMaster(salon);
        UUID bookingId = salonBooking(salon, master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(20));
        writeNote(master.actor(), bookingId, MASTER_NOTE);
        detachAndDeleteAccount(master, "Ірина", "Мельник");

        JsonNode block = block(salon.owner(), bookingId);
        ResponseEntity<String> put = putText(salon.owner(), bookingId, "x");
        ResponseEntity<String> delete = noteCall(salon.owner(), bookingId, HttpMethod.DELETE);

        assertThat(block.path("note").path("text").asText()).isEqualTo(MASTER_NOTE);
        assertThat(block.path("note").path("editable").asBoolean()).isFalse();
        assertThat(block.path("note").path("author").path("left").asBoolean()).isTrue();
        assertThat(block.path("note").path("author").path("fullName").asText()).isEqualTo("Ірина Мельник");
        assertThat(block.path("note").path("author").path("userId").isNull()).isTrue();
        assertThat(put.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(delete.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(noteRowsOf(bookingId)).isEqualTo(1);
    }

    @Test
    @DisplayName("D1 — a deactivated master row (the account still exists) no longer writes; the owner still reads the note as a former master's")
    void should_refuseWrites_when_masterRowDeactivated() {
        SeededSalon salon = newSalon();
        Master master = salonMaster(salon);
        UUID bookingId = salonBooking(salon, master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        writeNote(master.actor(), bookingId, MASTER_NOTE);
        jdbcTemplate.update("UPDATE masters SET is_active = false WHERE id = ?", master.masterId());

        ResponseEntity<String> put = putText(master.actor(), bookingId, "x");
        JsonNode ownerBlock = block(salon.owner(), bookingId);

        assertThat(put.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(ownerBlock.path("note").path("author").path("left").asBoolean()).isTrue();
    }

    // ── S10 ──

    @Test
    @DisplayName("S10 — SALON_MASTER creating on a CONFIRMED booking that has not started: 409 CLIENT_NOTE_NOT_WRITABLE, nothing written")
    void should_return409_when_salonMasterCreatesOnNotStartedBooking() {
        SeededSalon salon = newSalon();
        Master master = salonMaster(salon);
        UUID bookingId = booking(master, fixtures.seedUser(Role.CLIENT).userId(), "CONFIRMED",
                OffsetDateTime.now().plusHours(5));
        jdbcTemplate.update("UPDATE bookings SET salon_id = ? WHERE id = ?", salon.salonId(), bookingId);

        ResponseEntity<String> put = putText(master.actor(), bookingId, "x");
        JsonNode block = block(master.actor(), bookingId);

        assertThat(put.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(data(put).path("code").asText()).isEqualTo("CLIENT_NOTE_NOT_WRITABLE");
        assertThat(block.path("writable").asBoolean()).isFalse();
        assertThat(noteRowsOf(bookingId)).isZero();
    }

    // ── S11 ──

    @Test
    @DisplayName("S11 — CLIENT (the booking's own client) gets 403 on every route, salon routes included, and never reaches the note")
    void should_return403OnEveryRoute_when_client() {
        SeededSalon salon = newSalon();
        Master master = salonMaster(salon);
        Actor client = fixtures.seedUser(Role.CLIENT);
        UUID bookingId = salonBooking(salon, master, client.userId(), daysAgo(2));
        writeNote(master.actor(), bookingId, MASTER_NOTE);

        List<ResponseEntity<String>> responses = List.of(
                noteCall(client, bookingId, HttpMethod.GET),
                putText(client, bookingId, "x"),
                addPhoto(client, bookingId, null),
                deletePhoto(client, bookingId, UUID.randomUUID(), 0L),
                noteCall(client, bookingId, HttpMethod.DELETE),
                listForUser(client, client.userId()),
                listForGuest(client, bookingId),
                listForSalonUser(client, salon.salonId(), client.userId()),
                listForSalonGuest(client, salon.salonId(), bookingId));

        assertThat(responses).extracting(r -> r.getStatusCode().value()).containsOnly(403);
        responses.forEach(r -> assertThat(r.getBody()).doesNotContain(MASTER_NOTE));
        assertThat(noteRowsOf(bookingId)).isEqualTo(1);
    }

    @Test
    @DisplayName("an owner / admin / salon master hitting the /masters/me lists: owner and admin 403 (role gate); the salon master reads only own")
    void should_scopeMasterLists_when_salonRoles() {
        SeededSalon salon = newSalon();
        Master master = salonMaster(salon);
        Master other = salonMaster(salon);
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID mine = salonBooking(salon, master, clientId, daysAgo(4));
        UUID theirs = salonBooking(salon, other, clientId, daysAgo(2));
        writeNote(master.actor(), mine, MASTER_NOTE);
        writeNote(other.actor(), theirs, "чужа нотатка");

        ResponseEntity<String> ownerList = listForUser(salon.owner(), clientId);
        ResponseEntity<String> adminList = listForUser(salon.admin(), clientId);
        ResponseEntity<String> masterList = listForUser(master.actor(), clientId);

        assertThat(ownerList.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(adminList.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(masterList.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(data(masterList).path("viewerRole").asText()).isEqualTo("MASTER");
        assertThat(data(masterList).path("items")).hasSize(1);
        assertThat(masterList.getBody()).doesNotContain("чужа нотатка");
    }

    // ── S12 ──

    @Test
    @DisplayName("S12 — INDEPENDENT_MASTER unchanged: write, block, own list; another independent master is 404; the response keeps the 622 shape plus the author flags")
    void should_stayUnchanged_when_independentMaster() {
        Master master = newMaster();
        Master other = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID bookingId = completedBooking(master, clientId, daysAgo(2));

        writeNote(master.actor(), bookingId, MASTER_NOTE);
        JsonNode block = block(master.actor(), bookingId);
        JsonNode list = data(listForUser(master.actor(), clientId));
        ResponseEntity<String> foreign = putText(other.actor(), bookingId, "x");

        assertThat(block.path("note").path("editable").asBoolean()).isTrue();
        assertThat(block.path("writable").asBoolean()).isTrue();
        assertThat(block.path("notesCount").asInt()).isEqualTo(1);
        assertThat(list.path("viewerRole").asText()).isEqualTo("MASTER");
        assertThat(list.path("authors")).hasSize(1);
        assertThat(list.path("authors").get(0).path("left").asBoolean()).isFalse();
        assertThat(list.path("authors").get(0).path("isOwner").asBoolean()).isFalse();
        assertThat(foreign.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    @DisplayName("an owner or admin on an independent master's booking (no salon) is 403 on the block")
    void should_return403_when_ownerOrAdminOnIndependentBooking() {
        Master master = newMaster();
        UUID bookingId = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        writeNote(master.actor(), bookingId, MASTER_NOTE);
        SeededSalon salon = newSalon();

        ResponseEntity<String> owner = noteCall(salon.owner(), bookingId, HttpMethod.GET);
        ResponseEntity<String> admin = noteCall(salon.admin(), bookingId, HttpMethod.GET);

        assertThat(owner.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(admin.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(owner.getBody()).doesNotContain(MASTER_NOTE);
    }
}
