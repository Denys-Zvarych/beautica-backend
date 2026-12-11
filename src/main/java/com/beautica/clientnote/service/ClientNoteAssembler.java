package com.beautica.clientnote.service;

import com.beautica.client.service.ClientPassportService;
import com.beautica.clientnote.crypto.ClientNoteCipher;
import com.beautica.clientnote.dto.ClientNoteAuthorResponse;
import com.beautica.clientnote.dto.ClientNotePhotoResponse;
import com.beautica.clientnote.dto.ClientNoteResponse;
import com.beautica.clientnote.entity.ClientNote;
import com.beautica.clientnote.entity.ClientNotePhoto;
import com.beautica.clientnote.repository.AuthorName;
import com.beautica.clientnote.repository.ClientNoteRepository;
import com.beautica.clientnote.repository.NoteBookingContext;
import com.beautica.master.entity.MasterType;
import com.beautica.media.service.PrivateBlobStorage;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Phase 622 (D6, D7, D9) / 624 (D4) — entity to response. Opens the sealed text and presigns the photo URLs (15 minutes); the
 * plaintext lives only in the response record. Called inside the read / write transaction (the photos are lazy).
 */
@Component
@RequiredArgsConstructor
class ClientNoteAssembler {

    private static final Comparator<ClientNotePhoto> PHOTO_ORDER = Comparator
            .comparing(ClientNotePhoto::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(ClientNotePhoto::getId);

    private final ClientNoteCipher cipher;
    private final PrivateBlobStorage storage;
    private final ClientNoteRepository repository;
    private final Clock clock;

    /** The author names of {@code notes}, one statement. */
    Map<UUID, AuthorName> authorNames(Collection<ClientNote> notes) {
        Set<UUID> ids = notes.stream().map(ClientNote::getAuthorUserId).filter(java.util.Objects::nonNull)
                .collect(Collectors.toSet());
        Map<UUID, AuthorName> names = new HashMap<>();
        if (!ids.isEmpty()) {
            repository.findAuthorNames(ids).forEach(n -> names.put(n.userId(), n));
        }
        return names;
    }

    ClientNoteResponse toResponse(ClientNote note, NoteBookingContext booking, Map<UUID, AuthorName> authors,
                                  boolean editable) {
        List<ClientNotePhotoResponse> photos = note.getPhotos().stream()
                .sorted(PHOTO_ORDER)
                .map(p -> new ClientNotePhotoResponse(p.getId(),
                        storage.presignGet(p.getObjectKey(), PrivateBlobStorage.PRESIGN_TTL)))
                .toList();
        Instant expiresAt = photos.isEmpty() ? null : clock.instant().plus(PrivateBlobStorage.PRESIGN_TTL);
        String text = note.getTextSealed() == null ? null : cipher.open(note.getId(), note.getTextSealed());
        return new ClientNoteResponse(note.getId(), note.getBookingId(), booking.startsAt().toInstant(),
                booking.serviceName(), ClientPassportService.categoryKey(booking.categoryRaw()), text, photos,
                expiresAt, author(note, booking, authors), editable, note.getVersion());
    }

    /**
     * D4 — the author as the viewer sees them. Name: the live account while it exists, else the master row's detach
     * snapshot (an account that was disposed nulls {@code author_user_id}); blank when neither is known. {@code left}: a
     * salon note whose master row is detached, inactive, or now on another salon (never the owner). {@code isOwner}: the
     * booking's master row is the owner-as-master row.
     */
    private static ClientNoteAuthorResponse author(ClientNote note, NoteBookingContext booking,
                                                   Map<UUID, AuthorName> authors) {
        AuthorName live = note.getAuthorUserId() == null ? null : authors.get(note.getAuthorUserId());
        String name = live != null ? live.fullName()
                : new AuthorName(null, booking.masterDetachedFirstName(), booking.masterDetachedLastName()).fullName();
        boolean owner = booking.masterType() == MasterType.SALON_OWNER;
        boolean left = note.getSalonId() != null && !owner
                && (booking.masterUserId() == null || !booking.masterActive()
                    || !note.getSalonId().equals(booking.masterSalonId()));
        return new ClientNoteAuthorResponse(note.getAuthorUserId(), name, left, owner);
    }
}
