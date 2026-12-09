package com.beautica.clientnote.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import org.hibernate.annotations.CreationTimestamp;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

/**
 * Phase 622 (MED-66) — one photo of a {@link ClientNote} in the PRIVATE bucket. Only the object key is stored, never
 * a URL; reads get 15-minute presigned URLs. {@code position} (0 or 1) keeps the order and caps a note at two photos
 * ({@code UNIQUE (note_id, position)}).
 */
@Entity
@Table(name = "client_note_photos")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ClientNotePhoto {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "note_id", nullable = false, updatable = false)
    @JsonIgnore
    private ClientNote note;

    @Column(nullable = false)
    private short position;

    @Column(name = "object_key", nullable = false, updatable = false)
    @Getter(onMethod_ = @JsonIgnore)
    private String objectKey;

    @Column(name = "content_type", nullable = false, updatable = false)
    private String contentType;

    @Column(name = "size_bytes", nullable = false, updatable = false)
    private int sizeBytes;

    /** Response order is {@code createdAt}, then {@code id} (D8): a replaced photo shows last, as in the editor. */
    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    private ClientNotePhoto(ClientNote note, int position, String objectKey, String contentType, int sizeBytes) {
        this.note = note;
        this.position = (short) position;
        this.objectKey = objectKey;
        this.contentType = contentType;
        this.sizeBytes = sizeBytes;
    }

    static ClientNotePhoto create(ClientNote note, int position, String objectKey, String contentType, int sizeBytes) {
        return new ClientNotePhoto(note, position, objectKey, contentType, sizeBytes);
    }
}
