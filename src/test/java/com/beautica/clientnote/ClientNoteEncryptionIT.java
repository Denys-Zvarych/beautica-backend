package com.beautica.clientnote;

import com.beautica.auth.Role;
import com.beautica.clientnote.crypto.ClientNoteCipher;
import com.beautica.clientnote.crypto.ClientNoteCipherProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 622 (D6, SUP-78) — the text is sealed at rest. The raw column is read with JDBC (never through the entity), and
 * a value sealed with another key, or copied from another note, must fail LOUDLY (5xx, no plaintext in the body), never
 * silently read back as null or garbage.
 */
@Import(AbstractClientNoteIT.FakePrivateStorage.class)
@DisplayName("Client notes encryption at rest — phase 622 (D6, SUP-78)")
class ClientNoteEncryptionIT extends AbstractClientNoteIT {

    private static final String PLAINTEXT = "Алергія на латекс, не фарбувати брови";
    /** Base64 of 32 0x03 bytes: a valid key that is NOT the test profile's one. */
    private static final String OTHER_KEY = "AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=";

    private String sealedOf(UUID bookingId) {
        return jdbcTemplate.queryForObject("SELECT text_sealed FROM client_notes WHERE booking_id = ?", String.class,
                bookingId);
    }

    @Test
    @DisplayName("the raw text_sealed starts with v1:, is not the plaintext, and the plaintext is in no column of the row")
    void should_storeSealedText_when_noteCreated() {
        Master master = newMaster();
        UUID bookingId = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));

        putText(master.actor(), bookingId, PLAINTEXT);

        String sealed = sealedOf(bookingId);
        assertThat(sealed).startsWith("v1:").isNotEqualTo(PLAINTEXT).doesNotContain(PLAINTEXT);
        assertThat(sealed.length()).as("IV + tag + ciphertext, Base64").isGreaterThan(PLAINTEXT.length());
        String wholeRow = jdbcTemplate.queryForObject(
                "SELECT n::text FROM client_notes n WHERE booking_id = ?", String.class, bookingId);
        assertThat(wholeRow).doesNotContain(PLAINTEXT).doesNotContain("латекс");
    }

    @Test
    @DisplayName("the same text sealed on two notes yields two different stored values (fresh IV, note-bound)")
    void should_storeDifferentSealedValues_when_sameTextOnTwoNotes() {
        Master master = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID first = completedBooking(master, clientId, daysAgo(3));
        UUID second = completedBooking(master, clientId, daysAgo(2));

        putText(master.actor(), first, PLAINTEXT);
        putText(master.actor(), second, PLAINTEXT);

        assertThat(sealedOf(first)).isNotEqualTo(sealedOf(second));
    }

    @Test
    @DisplayName("an edit re-seals: the stored value changes and still never holds the new plaintext")
    void should_reSeal_when_noteEdited() {
        Master master = newMaster();
        UUID bookingId = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        long version = data(putText(master.actor(), bookingId, PLAINTEXT)).path("version").asLong();
        String before = sealedOf(bookingId);

        putText(master.actor(), bookingId, "нова нотатка про клієнта", version);

        assertThat(sealedOf(bookingId)).startsWith("v1:").isNotEqualTo(before).doesNotContain("нова");
    }

    @Test
    @DisplayName("a value sealed with a DIFFERENT key fails loudly on read: 5xx on the block and the list, no plaintext, no sealed value")
    void should_failLoudly_when_sealedWithWrongKey() {
        Master master = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID bookingId = completedBooking(master, clientId, daysAgo(2));
        String noteId = data(putText(master.actor(), bookingId, PLAINTEXT)).path("id").asText();
        String foreign = new ClientNoteCipher(new ClientNoteCipherProperties(OTHER_KEY))
                .seal(UUID.fromString(noteId), PLAINTEXT);
        jdbcTemplate.update("UPDATE client_notes SET text_sealed = ? WHERE booking_id = ?", foreign, bookingId);

        ResponseEntity<String> block = noteCall(master.actor(), bookingId, HttpMethod.GET);
        ResponseEntity<String> list = listForUser(master.actor(), clientId);

        assertThat(block.getStatusCode().is5xxServerError()).as("block status=%s body=%s", block.getStatusCode(),
                block.getBody()).isTrue();
        assertThat(list.getStatusCode().is5xxServerError()).as("list status=%s", list.getStatusCode()).isTrue();
        assertThat(block.getBody()).doesNotContain(PLAINTEXT).doesNotContain(foreign);
        assertThat(list.getBody()).doesNotContain(PLAINTEXT).doesNotContain(foreign);
    }

    @Test
    @DisplayName("a sealed value copied from ANOTHER note does not open (AAD binds the note id): 5xx, no plaintext")
    void should_failLoudly_when_sealedValueMovedToAnotherNote() {
        Master master = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID source = completedBooking(master, clientId, daysAgo(3));
        UUID target = completedBooking(master, clientId, daysAgo(2));
        putText(master.actor(), source, PLAINTEXT);
        putText(master.actor(), target, "інший текст");
        jdbcTemplate.update("UPDATE client_notes SET text_sealed = ? WHERE booking_id = ?", sealedOf(source), target);

        ResponseEntity<String> block = noteCall(master.actor(), target, HttpMethod.GET);

        assertThat(block.getStatusCode().is5xxServerError()).as("status=%s body=%s", block.getStatusCode(),
                block.getBody()).isTrue();
        assertThat(block.getBody()).doesNotContain(PLAINTEXT);
    }

    @Test
    @DisplayName("a tampered ciphertext (one flipped Base64 char) fails loudly, never reads back as text")
    void should_failLoudly_when_ciphertextTampered() {
        Master master = newMaster();
        UUID bookingId = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        putText(master.actor(), bookingId, PLAINTEXT);
        String sealed = sealedOf(bookingId);
        int at = sealed.length() - 6;
        char flipped = sealed.charAt(at) == 'A' ? 'B' : 'A';
        jdbcTemplate.update("UPDATE client_notes SET text_sealed = ? WHERE booking_id = ?",
                sealed.substring(0, at) + flipped + sealed.substring(at + 1), bookingId);

        ResponseEntity<String> block = noteCall(master.actor(), bookingId, HttpMethod.GET);

        assertThat(block.getStatusCode().is5xxServerError()).as("status=%s", block.getStatusCode()).isTrue();
        assertThat(block.getStatusCode()).isNotEqualTo(HttpStatus.OK);
    }
}
