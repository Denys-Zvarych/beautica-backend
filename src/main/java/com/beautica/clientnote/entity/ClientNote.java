package com.beautica.clientnote.entity;

import com.beautica.common.AuditableEntity;
import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Phase 622 (CLI-105) — a provider-private note about the client of ONE booking (one row per booking).
 *
 * <p>The text is held sealed ({@code v1:<base64>}, {@code ClientNoteCipher}); this entity never sees the plaintext.
 * No {@code toString}, and the sealed text and the booking/author ids are {@link JsonIgnore}d, so an accidental log
 * or serialisation of the entity cannot leak the note (D6). The id is assigned up front ({@link #create}) because the
 * private-bucket key prefix {@code client-notes/<noteId>/} is needed before the first upload. {@code version} is a
 * boxed {@link Version} so Spring Data sees a never-saved row as new (a persist, not a merge).
 *
 * <p><b>External-storage contract.</b> Its photos point into the PRIVATE R2 bucket; the FK cascade removes rows only,
 * so every delete path hands the keys to {@code AfterCommitBlobPurger} after commit.
 */
@Entity
@Table(name = "client_notes")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ClientNote extends AuditableEntity {

    @Id
    private UUID id;

    @Getter(onMethod_ = @JsonIgnore)
    @Column(name = "booking_id", nullable = false, updatable = false)
    private UUID bookingId;

    @Getter(onMethod_ = @JsonIgnore)
    @Column(name = "salon_id", updatable = false)
    private UUID salonId;

    @Getter(onMethod_ = @JsonIgnore)
    @Column(name = "author_user_id")
    private UUID authorUserId;

    @Getter(onMethod_ = @JsonIgnore)
    @Column(name = "text_sealed")
    private String textSealed;

    @Version
    private Long version;

    @OneToMany(mappedBy = "note", cascade = CascadeType.ALL, orphanRemoval = true, fetch = FetchType.LAZY)
    @OrderBy("position ASC")
    @Getter(onMethod_ = @JsonIgnore)
    private List<ClientNotePhoto> photos = new ArrayList<>();

    private ClientNote(UUID id, UUID bookingId, UUID salonId, UUID authorUserId) {
        this.id = id;
        this.bookingId = bookingId;
        this.salonId = salonId;
        this.authorUserId = authorUserId;
    }

    public static ClientNote create(UUID id, UUID bookingId, UUID salonId, UUID authorUserId) {
        return new ClientNote(id, bookingId, salonId, authorUserId);
    }

    public void replaceText(String sealedTextOrNull) {
        this.textSealed = sealedTextOrNull;
    }

    /** Appends a photo at the first free position (0 or 1); the caller already enforced the two-photo cap. */
    public ClientNotePhoto addPhoto(String objectKey, String contentType, int sizeBytes) {
        ClientNotePhoto photo = ClientNotePhoto.create(this, firstFreePosition(), objectKey, contentType, sizeBytes);
        photos.add(photo);
        return photo;
    }

    /** The photo with this id of THIS note, if any. */
    public java.util.Optional<ClientNotePhoto> findPhoto(UUID photoId) {
        return photos.stream().filter(p -> p.getId().equals(photoId)).findFirst();
    }

    /** Removes one photo (orphan removal deletes the row); the caller purges its blob after commit. */
    public void removePhoto(ClientNotePhoto photo) {
        photos.remove(photo);
    }

    @Override
    public String toString() {
        return "ClientNote[redacted]";
    }

    private int firstFreePosition() {
        return photos.stream().anyMatch(p -> p.getPosition() == 0) ? 1 : 0;
    }
}
