package com.beautica.clientnote;

import com.beautica.auth.Role;
import com.beautica.support.ScheduleTestFixtures.Actor;
import com.beautica.support.ScheduleTestFixtures.SeededSalon;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 624 (D2, D5, CLI-124) — the salon-wide notes lists: the owner reads the masters', the departed masters' and his
 * own notes (his own shows his name, never «Ви»); the admin reads all but the owner's; {@code authors} are distinct and
 * include a departed master with {@code left=true}; newest booking first.
 */
@Import(AbstractClientNoteIT.FakePrivateStorage.class)
@DisplayName("Client notes salon lists — phase 624 (D5, CLI-124)")
class ClientNoteSalonListIT extends AbstractClientNoteIT {

    private SeededSalon salon;
    private Master anna;
    private Master olena;
    private Master departed;
    private Master owner;
    private UUID clientId;
    private UUID annaOld;
    private UUID departedBooking;
    private UUID olenaBooking;
    private UUID ownerBooking;
    private UUID annaNew;

    @BeforeEach
    void seedSalonNotes() {
        salon = newSalon();
        anna = salonMaster(salon);
        olena = salonMaster(salon);
        departed = salonMaster(salon);
        owner = ownerMaster(salon);
        rename(anna.actor(), "Анна", "Коваль");
        rename(olena.actor(), "Олена", "Шевчук");
        rename(salon.owner(), "Марія", "Власниця");
        clientId = fixtures.seedUser(Role.CLIENT).userId();
        annaOld = salonBooking(salon, anna, clientId, daysAgo(40));
        departedBooking = salonBooking(salon, departed, clientId, daysAgo(30));
        olenaBooking = salonBooking(salon, olena, clientId, daysAgo(20));
        ownerBooking = salonBooking(salon, owner, clientId, daysAgo(10));
        annaNew = salonBooking(salon, anna, clientId, daysAgo(2));
        seed(anna.actor(), annaOld, "анна-стара");
        seed(departed.actor(), departedBooking, "відійшла-майстриня");
        seed(olena.actor(), olenaBooking, "олена");
        seed(salon.owner(), ownerBooking, "власниця");
        seed(anna.actor(), annaNew, "анна-нова");
        detachAndDeleteAccount(departed, "Ірина", "Мельник");
    }

    private void seed(Actor actor, UUID bookingId, String text) {
        assertThat(putText(actor, bookingId, text).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private static List<String> texts(JsonNode data) {
        List<String> texts = new ArrayList<>();
        data.path("items").forEach(i -> texts.add(i.path("text").asText()));
        return texts;
    }

    @Test
    @DisplayName("owner list: every note of the salon newest first (masters, the departed one, his own), editable only on his own, viewerRole OWNER, no-store")
    void should_listAllSalonNotes_when_owner() {
        ResponseEntity<String> response = listForSalonUser(salon.owner(), salon.salonId(), clientId);
        JsonNode data = data(response);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getCacheControl()).contains("no-store");
        assertThat(data.path("viewerRole").asText()).isEqualTo("OWNER");
        assertThat(texts(data)).containsExactly("анна-нова", "власниця", "олена", "відійшла-майстриня", "анна-стара");
        for (JsonNode item : data.path("items")) {
            assertThat(item.path("editable").asBoolean()).as(item.path("text").asText())
                    .isEqualTo("власниця".equals(item.path("text").asText()));
        }
    }

    @Test
    @DisplayName("owner list: his own note shows his own name (the app shows «Ви» only on the master's own page), isOwner=true")
    void should_showOwnersName_when_ownersOwnNote() {
        JsonNode data = data(listForSalonUser(salon.owner(), salon.salonId(), clientId));

        JsonNode own = data.path("items").get(1).path("author");

        assertThat(own.path("fullName").asText()).isEqualTo("Марія Власниця");
        assertThat(own.path("isOwner").asBoolean()).isTrue();
        assertThat(own.path("left").asBoolean()).isFalse();
        assertThat(own.path("userId").asText()).isEqualTo(salon.owner().userId().toString());
    }

    @Test
    @DisplayName("authors are distinct and include the departed master (left=true, userId null, snapshot name) and the owner (isOwner)")
    void should_listDistinctAuthorsIncludingDeparted_when_owner() {
        JsonNode authors = data(listForSalonUser(salon.owner(), salon.salonId(), clientId)).path("authors");

        List<String> names = new ArrayList<>();
        authors.forEach(a -> names.add(a.path("fullName").asText()));

        assertThat(authors).as("Анна appears on two bookings but once in the chips").hasSize(4);
        assertThat(names).containsExactlyInAnyOrder("Анна Коваль", "Ірина Мельник", "Олена Шевчук", "Марія Власниця");
        authors.forEach(a -> {
            if ("Ірина Мельник".equals(a.path("fullName").asText())) {
                assertThat(a.path("left").asBoolean()).isTrue();
                assertThat(a.path("userId").isNull()).isTrue();
            } else {
                assertThat(a.path("left").asBoolean()).as(a.path("fullName").asText()).isFalse();
            }
        });
    }

    @Test
    @DisplayName("admin list: the owner's own note is absent and not counted; viewerRole ADMIN; nothing editable; the authors exclude the owner")
    void should_excludeOwnersNotes_when_admin() {
        JsonNode data = data(listForSalonUser(salon.admin(), salon.salonId(), clientId));

        assertThat(data.path("viewerRole").asText()).isEqualTo("ADMIN");
        assertThat(texts(data)).containsExactly("анна-нова", "олена", "відійшла-майстриня", "анна-стара");
        data.path("items").forEach(i -> assertThat(i.path("editable").asBoolean()).isFalse());
        data.path("authors").forEach(a -> assertThat(a.path("isOwner").asBoolean()).isFalse());
        assertThat(data.toString()).doesNotContain("власниця").doesNotContain("Марія");
    }

    @Test
    @DisplayName("the guest route: the guest is identified by an anchor booking in the salon, same wrapper, the admin still without the owner's note")
    void should_listGuestNotes_when_guestAnchor() {
        String phone = "+380501112233";
        UUID masterGuest = guestBooking(anna, "STAFF", phone, daysAgo(8));
        UUID ownerGuest = guestBooking(owner, "STAFF", phone, daysAgo(5));
        jdbcTemplate.update("UPDATE bookings SET salon_id = ? WHERE id IN (?, ?)", salon.salonId(), masterGuest, ownerGuest);
        seed(anna.actor(), masterGuest, "гостя-майстер");
        seed(salon.owner(), ownerGuest, "гостя-власниця");

        JsonNode ownerView = data(listForSalonGuest(salon.owner(), salon.salonId(), masterGuest));
        JsonNode adminView = data(listForSalonGuest(salon.admin(), salon.salonId(), ownerGuest));

        assertThat(texts(ownerView)).containsExactly("гостя-власниця", "гостя-майстер");
        assertThat(texts(adminView)).containsExactly("гостя-майстер");
    }

    @Test
    @DisplayName("guest route cross-salon: a guest anchor booking of salon B under salon A's route is 404 and leaks neither B's notes nor its existence; same for a registered client who only visited B")
    void should_return404AndLeakNothing_when_anchorBelongsToOtherSalon() {
        SeededSalon salonB = newSalon();
        Master bMaster = salonMaster(salonB);
        String secret = "секрет-салону-B";
        String phone = "+380509998877";
        UUID bGuest = guestBooking(bMaster, "STAFF", phone, daysAgo(4));
        jdbcTemplate.update("UPDATE bookings SET salon_id = ? WHERE id = ?", salonB.salonId(), bGuest);
        seed(bMaster.actor(), bGuest, secret);
        UUID bOnlyClient = fixtures.seedUser(Role.CLIENT).userId();
        UUID bVisit = salonBooking(salonB, bMaster, bOnlyClient, daysAgo(3));
        seed(bMaster.actor(), bVisit, secret);

        ResponseEntity<String> guestInA = listForSalonGuest(salon.owner(), salon.salonId(), bGuest);
        ResponseEntity<String> adminGuestInA = listForSalonGuest(salon.admin(), salon.salonId(), bGuest);
        ResponseEntity<String> userInA = listForSalonUser(salon.owner(), salon.salonId(), bOnlyClient);

        assertThat(guestInA.getStatusCode()).as("body=%s", guestInA.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(adminGuestInA.getStatusCode()).as("body=%s", adminGuestInA.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(userInA.getStatusCode()).as("body=%s", userInA.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(guestInA.getBody() + adminGuestInA.getBody() + userInA.getBody()).doesNotContain(secret);
    }

    @Test
    @DisplayName("a client with no booking in the salon is 404 (uniform), an unknown guest anchor too; the other salon's owner is 403")
    void should_return404Or403_when_clientNotInSalonOrOtherSalon() {
        SeededSalon other = newSalon();

        ResponseEntity<String> noVisit = listForSalonUser(salon.owner(), salon.salonId(), UUID.randomUUID());
        ResponseEntity<String> noGuest = listForSalonGuest(salon.owner(), salon.salonId(), UUID.randomUUID());
        ResponseEntity<String> foreign = listForSalonUser(other.owner(), salon.salonId(), clientId);

        assertThat(noVisit.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(noGuest.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(foreign.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @DisplayName("a salon client with visits but no readable note: 200 with an empty list (admin, when the only note is the owner's)")
    void should_returnEmptyList_when_noReadableNote() {
        UUID otherClient = fixtures.seedUser(Role.CLIENT).userId();
        UUID booking = salonBooking(salon, owner, otherClient, daysAgo(3));
        seed(salon.owner(), booking, "тільки-власниця");

        ResponseEntity<String> admin = listForSalonUser(salon.admin(), salon.salonId(), otherClient);

        assertThat(admin.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(data(admin).path("items")).isEmpty();
        assertThat(data(admin).path("authors")).isEmpty();
    }

    @Test
    @DisplayName("a salon master's own /masters/me list is still only their own notes (622 scope), viewerRole MASTER")
    void should_keepMasterScopeUnchanged_when_salonMasterLists() {
        JsonNode data = data(listForUser(anna.actor(), clientId));

        assertThat(data.path("viewerRole").asText()).isEqualTo("MASTER");
        assertThat(texts(data)).containsExactly("анна-нова", "анна-стара");
        data.path("items").forEach(i -> assertThat(i.path("editable").asBoolean()).isTrue());
    }
}
