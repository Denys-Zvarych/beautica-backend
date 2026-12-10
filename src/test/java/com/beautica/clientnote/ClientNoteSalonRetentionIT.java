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

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 624 (D4, D8, CLI-123, SAL-56) — a salon master leaving or deleting their account keeps the note (author nulled,
 * name from the detach snapshot); deleting the salon deletes its notes and, after commit, their private-bucket photos,
 * leaving other salons and independent masters untouched; the owner's account deletion path is the same salon deletion.
 * (The test profile's blob purge is synchronous, so the keys are gone right after the commit.)
 */
@Import(AbstractClientNoteIT.FakePrivateStorage.class)
@DisplayName("Client notes salon retention — phase 624 (D4, D8, CLI-123, SAL-56)")
class ClientNoteSalonRetentionIT extends AbstractClientNoteIT {

    /** A text + one photo note on {@code bookingId}; returns the photo's object key. */
    private String note(Master master, UUID bookingId) {
        ResponseEntity<String> response = seedNote(master.actor(), bookingId, "нотатка " + bookingId, 1);
        assertThat(response.getStatusCode()).as("seed body=%s", response.getBody()).isEqualTo(HttpStatus.CREATED);
        return jdbcTemplate.queryForObject("SELECT p.object_key FROM client_note_photos p "
                + "JOIN client_notes n ON n.id = p.note_id WHERE n.booking_id = ?", String.class, bookingId);
    }

    @Test
    @DisplayName("D8 — a salon master deletes their account: the note stays, author_user_id is null, owner and admin still read it with the master's name and left=true")
    void should_keepNote_when_salonMasterDeletesAccount() {
        SeededSalon salon = newSalon();
        Master master = salonMaster(salon);
        rename(master.actor(), "Ірина", "Мельник");
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID bookingId = salonBooking(salon, master, clientId, daysAgo(3));
        String key = note(master, bookingId);

        ResponseEntity<String> deletion = get(master.actor(), "/api/v1/users/me", HttpMethod.DELETE);

        assertThat(deletion.getStatusCode()).as("body=%s", deletion.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(noteRowsOf(bookingId)).as("note kept").isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT author_user_id FROM client_notes WHERE booking_id = ?",
                UUID.class, bookingId)).isNull();
        assertThat(fake().liveKeys()).as("photo kept").contains(key);
        for (Actor viewer : new Actor[]{salon.owner(), salon.admin()}) {
            JsonNode list = data(listForSalonUser(viewer, salon.salonId(), clientId));
            assertThat(list.path("items")).hasSize(1);
            JsonNode author = list.path("items").get(0).path("author");
            assertThat(author.path("fullName").asText()).isEqualTo("Ірина Мельник");
            assertThat(author.path("left").asBoolean()).isTrue();
            assertThat(author.path("userId").isNull()).isTrue();
            assertThat(list.path("items").get(0).path("editable").asBoolean()).isFalse();
        }
    }

    @Test
    @DisplayName("SAL-56 — deleting a salon deletes all its notes (masters', departed, owner's) and their photos after commit; another salon and an independent master's notes are untouched")
    void should_deleteSalonNotesAndPhotos_when_salonDeleted() {
        SeededSalon doomed = newSalon();
        SeededSalon kept = newSalon();
        Master doomedMaster = salonMaster(doomed);
        Master doomedGone = salonMaster(doomed);
        Master doomedOwner = ownerMaster(doomed);
        Master keptMaster = salonMaster(kept);
        Master independent = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID b1 = salonBooking(doomed, doomedMaster, clientId, daysAgo(8));
        UUID b2 = salonBooking(doomed, doomedGone, clientId, daysAgo(7));
        UUID b3 = salonBooking(doomed, doomedOwner, clientId, daysAgo(6));
        UUID b4 = salonBooking(kept, keptMaster, clientId, daysAgo(5));
        UUID b5 = completedBooking(independent, clientId, daysAgo(4));
        String k1 = note(doomedMaster, b1);
        String k2 = note(doomedGone, b2);
        String k3 = note(doomedOwner, b3);
        String k4 = note(keptMaster, b4);
        String k5 = note(independent, b5);
        detachAndDeleteAccount(doomedGone, "Ірина", "Мельник");
        assertThat(rows("client_notes")).isEqualTo(5);

        ResponseEntity<String> response = get(doomed.owner(), "/api/v1/salons/" + doomed.salonId(), HttpMethod.DELETE);

        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(noteRowsOf(b1) + noteRowsOf(b2) + noteRowsOf(b3)).as("the doomed salon's notes").isZero();
        assertThat(noteRowsOf(b4)).as("other salon").isEqualTo(1);
        assertThat(noteRowsOf(b5)).as("independent master").isEqualTo(1);
        assertThat(fake().liveKeys()).doesNotContain(k1, k2, k3).contains(k4, k5);
        assertThat(rows("client_note_photos")).as("photo rows go with the notes").isEqualTo(2);
    }

    @Test
    @DisplayName("D8 — the owner's account deletion is refused (409 OWNER_HAS_ACTIVE_SALONS) while a salon is active and touches no note; once the salon is deleted the account deletion (204) leaves no note or photo")
    void should_refuseThenDeleteNothingLeft_when_ownerSelfDeletes() {
        SeededSalon salon = newSalon();
        Master owner = ownerMaster(salon);
        UUID bookingId = salonBooking(salon, owner, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(3));
        String key = note(owner, bookingId);

        ResponseEntity<String> refused = get(salon.owner(), "/api/v1/users/me", HttpMethod.DELETE);
        assertThat(refused.getStatusCode()).as("body=%s", refused.getBody()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(noteRowsOf(bookingId)).as("a refused delete changes nothing").isEqualTo(1);
        assertThat(fake().liveKeys()).contains(key);

        ResponseEntity<String> salonDeletion = get(salon.owner(), "/api/v1/salons/" + salon.salonId(), HttpMethod.DELETE);
        ResponseEntity<String> accountDeletion = get(salon.owner(), "/api/v1/users/me", HttpMethod.DELETE);

        assertThat(salonDeletion.getStatusCode()).as("body=%s", salonDeletion.getBody()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(accountDeletion.getStatusCode()).as("body=%s", accountDeletion.getBody())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(noteRowsOf(bookingId)).isZero();
        assertThat(fake().liveKeys()).doesNotContain(key);
    }

    @Test
    @DisplayName("SAL-56 — every note of a salon with several notes and bookings is deleted by the batched sweep")
    void should_deleteEveryNote_when_salonHasSeveralNotes() {
        SeededSalon salon = newSalon();
        Master master = salonMaster(salon);
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        for (int i = 0; i < 3; i++) {
            UUID booking = salonBooking(salon, master, clientId, daysAgo(10 + i));
            assertThat(putText(master.actor(), booking, "n" + i).getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        ResponseEntity<String> response = get(salon.owner(), "/api/v1/salons/" + salon.salonId(), HttpMethod.DELETE);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(rows("client_notes")).isZero();
    }
}
