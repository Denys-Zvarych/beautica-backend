package com.beautica.clientnote;

import com.beautica.auth.Role;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 622 (CLI-108, CLI-109, CLI-99) — the notes list of a client and the booking-detail block, over real HTTP and
 * Postgres: a registered client's list includes an attached STAFF walk-in, a guest is identified by any of their
 * bookings, the order is newest BOOKING first (not newest write first), and the block's {@code latestNote} /
 * {@code notesCount} follow the same readable set.
 */
@Import(AbstractClientNoteIT.FakePrivateStorage.class)
@DisplayName("Client notes list and block — phase 622 (CLI-108, CLI-109, CLI-99)")
class ClientNoteListIT extends AbstractClientNoteIT {

    private static final String GUEST_PHONE = "+380501234500";
    private static final String OTHER_GUEST_PHONE = "+380671234500";

    private static List<String> bookingIds(JsonNode items) {
        List<String> ids = new ArrayList<>();
        items.forEach(i -> ids.add(i.path("bookingId").asText()));
        return ids;
    }

    @Test
    @DisplayName("registered client: the APP visit and the attached STAFF walk-in both list, newest booking first, with item fields")
    void should_listAppAndAttachedStaffNotesNewestFirst_when_registeredClient() {
        Master master = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID older = completedBooking(master, clientId, daysAgo(10));
        UUID staffWalkIn = staffBooking(master, clientId, daysAgo(3));
        putText(master.actor(), older, "старий візит");
        putText(master.actor(), staffWalkIn, "walk-in");

        ResponseEntity<String> response = listForUser(master.actor(), clientId);

        JsonNode body = data(response);
        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(bookingIds(body.path("items"))).containsExactly(staffWalkIn.toString(), older.toString());
        assertThat(body.path("items")).extracting(i -> i.path("text").asText())
                .containsExactly("walk-in", "старий візит");
        JsonNode first = body.path("items").get(0);
        assertThat(first.path("serviceName").asText()).isEqualTo("Манікюр");
        assertThat(first.path("editable").asBoolean()).isTrue();
        assertThat(first.path("author").path("userId").asText()).isEqualTo(master.actor().userId().toString());
        assertThat(first.path("author").path("fullName").asText()).isNotBlank();
        assertThat(first.path("author").path("left").asBoolean()).isFalse();
        assertThat(first.path("bookingStartsAt").asText()).isNotBlank();
        assertThat(body.path("viewerRole").asText()).isEqualTo("MASTER");
        assertThat(body.path("authors")).hasSize(1);
        assertThat(body.path("authors").get(0).path("userId").asText()).isEqualTo(master.actor().userId().toString());
    }

    @Test
    @DisplayName("order follows the booking start, not the write order: a note written first on the NEWER booking still leads")
    void should_orderByBookingStart_when_notesWrittenOutOfOrder() {
        Master master = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID older = completedBooking(master, clientId, daysAgo(20));
        UUID middle = completedBooking(master, clientId, daysAgo(10));
        UUID newest = completedBooking(master, clientId, daysAgo(1));
        putText(master.actor(), newest, "3");
        putText(master.actor(), older, "1");
        putText(master.actor(), middle, "2");

        JsonNode items = data(listForUser(master.actor(), clientId)).path("items");

        assertThat(bookingIds(items)).containsExactly(newest.toString(), middle.toString(), older.toString());
    }

    @Test
    @DisplayName("a client with bookings but no notes lists an empty 200, not a 404")
    void should_returnEmptyList_when_clientHasNoNotes() {
        Master master = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        completedBooking(master, clientId, daysAgo(2));

        ResponseEntity<String> response = listForUser(master.actor(), clientId);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(data(response).path("items")).isEmpty();
        assertThat(data(response).path("authors")).isEmpty();
    }

    @Test
    @DisplayName("guest by bookingId: any booking of the guest anchors the list, LINK and STAFF rows with the same phone both show, another guest's note does not")
    void should_listGuestNotes_when_anchoredOnAnyOfTheirBookings() {
        Master master = newMaster();
        UUID linkOlder = guestBooking(master, "LINK", GUEST_PHONE, daysAgo(9));
        UUID staffNewer = guestBooking(master, "STAFF", GUEST_PHONE, daysAgo(2));
        UUID otherGuest = guestBooking(master, "LINK", OTHER_GUEST_PHONE, daysAgo(1));
        putText(master.actor(), linkOlder, "гість link");
        putText(master.actor(), staffNewer, "гість staff");
        putText(master.actor(), otherGuest, "інший гість");

        JsonNode fromOlder = data(listForGuest(master.actor(), linkOlder)).path("items");
        JsonNode fromNewer = data(listForGuest(master.actor(), staffNewer)).path("items");

        assertThat(bookingIds(fromOlder)).containsExactly(staffNewer.toString(), linkOlder.toString());
        assertThat(bookingIds(fromNewer)).isEqualTo(bookingIds(fromOlder));
        assertThat(fromOlder.toString()).doesNotContain("інший гість");
    }

    @Test
    @DisplayName("unknown client id and unknown guest booking id are 404")
    void should_return404_when_clientOrGuestAnchorUnknown() {
        Master master = newMaster();

        ResponseEntity<String> user = listForUser(master.actor(), UUID.randomUUID());
        ResponseEntity<String> guest = listForGuest(master.actor(), UUID.randomUUID());

        assertThat(user.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(guest.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    @DisplayName("block on a booking WITHOUT a note: note null, latestNote = the newest readable note, notesCount = all, writable")
    void should_returnLatestNoteAndCount_when_bookingHasNoNote() {
        Master master = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID oldest = completedBooking(master, clientId, daysAgo(30));
        UUID middle = completedBooking(master, clientId, daysAgo(15));
        UUID noNote = completedBooking(master, clientId, daysAgo(1));
        putText(master.actor(), oldest, "найстаріша");
        putText(master.actor(), middle, "середня");

        JsonNode block = data(noteCall(master.actor(), noNote, HttpMethod.GET));

        assertThat(block.path("note").isNull()).as("block=%s", block).isTrue();
        assertThat(block.path("latestNote").path("text").asText()).isEqualTo("середня");
        assertThat(block.path("latestNote").path("bookingId").asText()).isEqualTo(middle.toString());
        assertThat(block.path("notesCount").asInt()).isEqualTo(2);
        assertThat(block.path("writable").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("block on a booking WITH a note: note is that booking's, latestNote is null, notesCount counts all")
    void should_returnOwnNoteAndNoLatest_when_bookingHasNote() {
        Master master = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID older = completedBooking(master, clientId, daysAgo(10));
        UUID withNote = completedBooking(master, clientId, daysAgo(5));
        UUID newest = completedBooking(master, clientId, daysAgo(1));
        putText(master.actor(), older, "минула");
        putText(master.actor(), withNote, "ця");
        putText(master.actor(), newest, "найновіша");

        JsonNode block = data(noteCall(master.actor(), withNote, HttpMethod.GET));

        assertThat(block.path("note").path("text").asText()).isEqualTo("ця");
        assertThat(block.path("note").path("bookingId").asText()).isEqualTo(withNote.toString());
        assertThat(block.path("latestNote").isNull()).as("latestNote only when there is no own note").isTrue();
        assertThat(block.path("notesCount").asInt()).isEqualTo(3);
    }

    @Test
    @DisplayName("block on a guest booking counts the guest's other bookings' notes by phone identity")
    void should_countGuestNotesByPhone_when_guestBlockRead() {
        Master master = newMaster();
        UUID first = guestBooking(master, "LINK", GUEST_PHONE, daysAgo(8));
        UUID second = guestBooking(master, "LINK", GUEST_PHONE, daysAgo(2));
        putText(master.actor(), first, "перший візит");

        JsonNode block = data(noteCall(master.actor(), second, HttpMethod.GET));

        assertThat(block.path("note").isNull()).isTrue();
        assertThat(block.path("latestNote").path("text").asText()).isEqualTo("перший візит");
        assertThat(block.path("notesCount").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("block on a client's first booking with no notes anywhere: null / null / 0")
    void should_returnZeroCount_when_noNotesAtAll() {
        Master master = newMaster();
        UUID booking = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(1));

        JsonNode block = data(noteCall(master.actor(), booking, HttpMethod.GET));

        assertThat(block.path("note").isNull()).isTrue();
        assertThat(block.path("latestNote").isNull()).isTrue();
        assertThat(block.path("notesCount").asInt()).isZero();
    }
}
