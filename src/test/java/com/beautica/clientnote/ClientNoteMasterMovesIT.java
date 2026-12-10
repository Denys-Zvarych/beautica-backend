package com.beautica.clientnote;

import com.beautica.auth.Role;
import com.beautica.support.ScheduleTestFixtures.SeededSalon;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 624 (D3, CLI-E20) — a salon master who moves to another salon leaves their old notes in the old salon: keyed by
 * the booking, not by the master's current salon. The old salon's owner and admin keep reading them (author shown as a
 * former master), the new salon's never do; the master keeps their own notes.
 */
@Import(AbstractClientNoteIT.FakePrivateStorage.class)
@DisplayName("Client notes — master moves between salons — phase 624 (D3, CLI-E20)")
class ClientNoteMasterMovesIT extends AbstractClientNoteIT {

    private static final String OLD_NOTE = "стара нотатка салону A";
    private static final String NEW_NOTE = "нова нотатка салону B";

    @Test
    @DisplayName("CLI-E20 — after the move the old note is readable in salon A only (flagged left=true), a new note lands in salon B only")
    void should_keepOldNotesInOldSalonOnly_when_masterMoves() {
        SeededSalon salonA = newSalon();
        SeededSalon salonB = siblingSalon(salonA);
        Master master = salonMaster(salonA);
        rename(master.actor(), "Анна", "Коваль");
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID oldBooking = salonBooking(salonA, master, clientId, daysAgo(10));
        assertThat(putText(master.actor(), oldBooking, OLD_NOTE).getStatusCode()).isEqualTo(HttpStatus.OK);

        rotateMaster(salonA.owner(), master.masterId(), salonB.salonId());
        UUID newBooking = salonBooking(salonB, master, clientId, daysAgo(2));
        assertThat(putText(master.actor(), newBooking, NEW_NOTE).getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode inA = data(listForSalonUser(salonA.owner(), salonA.salonId(), clientId));
        JsonNode inB = data(listForSalonUser(salonB.owner(), salonB.salonId(), clientId));
        JsonNode adminA = data(listForSalonUser(salonA.admin(), salonA.salonId(), clientId));

        assertThat(inA.path("items")).hasSize(1);
        assertThat(inA.path("items").get(0).path("text").asText()).isEqualTo(OLD_NOTE);
        assertThat(inA.path("items").get(0).path("author").path("left").asBoolean())
                .as("moved away from salon A = a former master there").isTrue();
        assertThat(inA.path("items").get(0).path("author").path("fullName").asText()).isEqualTo("Анна Коваль");
        assertThat(inB.path("items")).hasSize(1);
        assertThat(inB.path("items").get(0).path("text").asText()).isEqualTo(NEW_NOTE);
        assertThat(inB.path("items").get(0).path("author").path("left").asBoolean()).isFalse();
        assertThat(adminA.path("items")).hasSize(1);
        assertThat(jdbcTemplate.queryForObject("SELECT salon_id FROM client_notes WHERE booking_id = ?", UUID.class,
                oldBooking)).isEqualTo(salonA.salonId());
        assertThat(jdbcTemplate.queryForObject("SELECT salon_id FROM client_notes WHERE booking_id = ?", UUID.class,
                newBooking)).isEqualTo(salonB.salonId());
    }

    @Test
    @DisplayName("CLI-E20 / D1 — after the REAL rotation (PATCH /masters/{id}/salon) the master's PUT, photo POST and DELETE on an old salon-A booking are 404; reading their own old note still works")
    void should_blockWritesOnOldSalonBookings_when_masterRotatedViaService() {
        SeededSalon salonA = newSalon();
        SeededSalon salonB = siblingSalon(salonA);
        Master master = salonMaster(salonA);
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID withNote = salonBooking(salonA, master, clientId, daysAgo(10));
        UUID withoutNote = salonBooking(salonA, master, clientId, daysAgo(9));
        ResponseEntity<String> seeded = putText(master.actor(), withNote, OLD_NOTE);
        assertThat(seeded.getStatusCode()).isEqualTo(HttpStatus.OK);
        long version = data(seeded).path("version").asLong();
        rotateMaster(salonA.owner(), master.masterId(), salonB.salonId());

        ResponseEntity<String> update = putText(master.actor(), withNote, "змінено після переходу", version);
        ResponseEntity<String> create = putText(master.actor(), withoutNote, "нова на старому візиті");
        ResponseEntity<String> photo = addPhoto(master.actor(), withNote, version);
        ResponseEntity<String> delete = noteCall(master.actor(), withNote, HttpMethod.DELETE);
        ResponseEntity<String> read = noteCall(master.actor(), withNote, HttpMethod.GET);

        assertThat(update.getStatusCode()).as("PUT existing body=%s", update.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(create.getStatusCode()).as("PUT create body=%s", create.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(photo.getStatusCode()).as("POST photo body=%s", photo.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(delete.getStatusCode()).as("DELETE body=%s", delete.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(noteRowsOf(withNote)).isEqualTo(1);
        assertThat(noteRowsOf(withoutNote)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT salon_id FROM client_notes WHERE booking_id = ?", UUID.class,
                withNote)).isEqualTo(salonA.salonId());
        assertThat(read.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(data(read).path("note").path("text").asText()).isEqualTo(OLD_NOTE);
        assertThat(data(read).path("writable").asBoolean()).isFalse();
        assertThat(data(read).path("note").path("editable").asBoolean()).as("old note is read-only after the move").isFalse();
    }

    @Test
    @DisplayName("CLI-E20 — salon B's admin cannot reach salon A's old booking or its note (403), salon B's list has no visit of the client, the master still reads their own")
    void should_denyNewSalon_when_readingOldSalonNote() {
        SeededSalon salonA = newSalon();
        SeededSalon salonB = siblingSalon(salonA);
        Master master = salonMaster(salonA);
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID oldBooking = salonBooking(salonA, master, clientId, daysAgo(10));
        assertThat(putText(master.actor(), oldBooking, OLD_NOTE).getStatusCode()).isEqualTo(HttpStatus.OK);
        rotateMaster(salonA.owner(), master.masterId(), salonB.salonId());

        ResponseEntity<String> adminBBlock = noteCall(salonB.admin(), oldBooking, HttpMethod.GET);
        ResponseEntity<String> ownerBList = listForSalonUser(salonB.owner(), salonB.salonId(), clientId);
        ResponseEntity<String> masterList = listForUser(master.actor(), clientId);
        ResponseEntity<String> masterBlock = noteCall(master.actor(), oldBooking, HttpMethod.GET);

        assertThat(adminBBlock.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(ownerBList.getStatusCode()).as("no visit of this client in salon B yet").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(ownerBList.getBody()).doesNotContain(OLD_NOTE);
        assertThat(data(masterList).path("items")).hasSize(1);
        assertThat(data(masterBlock).path("note").path("text").asText()).isEqualTo(OLD_NOTE);
    }
}
