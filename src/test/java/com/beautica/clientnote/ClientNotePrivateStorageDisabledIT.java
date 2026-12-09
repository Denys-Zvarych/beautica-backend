package com.beautica.clientnote;

import com.beautica.auth.Role;
import com.beautica.media.service.PrivateR2StorageService;
import com.beautica.support.InMemoryPrivateBlobStorage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 622 D7 — the REAL {@code PrivateS3Config} on the {@code test} (non-prod) profile with R2 enabled and the private
 * bucket credentials blank: the context loads, the private store is the disabled stub, a photo POST answers 503 with the
 * allow-listed media-storage message, and the text note keeps working.
 */
@TestPropertySource(properties = {
        "app.cloudflare-r2.enabled=true",
        "app.cloudflare-r2.account-id=test-account",
        "app.cloudflare-r2.access-key-id=AKIATESTPUBLIC",
        "app.cloudflare-r2.secret-access-key=test-public-secret",
        "app.cloudflare-r2.bucket=beautica-media-test",
        "app.cloudflare-r2.public-url=https://media.beautica.test",
        "app.cloudflare-r2-private.access-key-id=",
        "app.cloudflare-r2-private.secret-access-key="})
@DisplayName("Client notes with the private bucket unconfigured (non-prod) — phase 622 D7")
class ClientNotePrivateStorageDisabledIT extends AbstractClientNoteIT {

    @Override
    protected InMemoryPrivateBlobStorage fake() {
        return new InMemoryPrivateBlobStorage();
    }

    @Test
    @DisplayName("context loads with R2 on and no private credentials: the private store is the disabled stub")
    void should_bootWithDisabledPrivateStore_when_privateCredentialsBlankOffProd() {
        assertThat(storage).isInstanceOf(PrivateR2StorageService.class);
        assertThat(storage.isEnabled()).isFalse();
    }

    @Test
    @DisplayName("photo POST -> 503 with the media-storage-not-configured message; nothing persisted")
    void should_answer503_when_photoPostedWithPrivateStorageDisabled() {
        Master master = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID booking = completedBooking(master, clientId, daysAgo(2));

        ResponseEntity<String> response = addPhoto(master.actor(), booking, null);

        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody()).contains("Media storage is not configured");
        assertThat(rows("client_note_photos")).isZero();
    }

    @Test
    @DisplayName("text PUT still answers 200 while photos are disabled")
    void should_saveTextNote_when_privateStorageDisabled() {
        Master master = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID booking = completedBooking(master, clientId, daysAgo(2));

        ResponseEntity<String> response = putText(master.actor(), booking, "Алергія на латекс");

        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(rows("client_notes")).isEqualTo(1);
    }
}
