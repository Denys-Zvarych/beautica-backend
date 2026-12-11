package com.beautica.clientnote.service;

import com.beautica.booking.enums.BookingStatus;
import com.beautica.client.provider.service.ProviderClientScopeResolver;
import com.beautica.auth.Role;
import com.beautica.client.provider.service.ClientRef;
import com.beautica.client.provider.service.ClientScope;
import com.beautica.clientnote.dto.ClientNoteBlockResponse;
import com.beautica.clientnote.dto.ClientNotesListResponse;
import com.beautica.clientnote.repository.ClientNoteRowProjection;
import com.beautica.common.exception.ForbiddenException;
import com.beautica.clientnote.crypto.ClientNoteCipher;
import com.beautica.clientnote.dto.ClientNoteResponse;
import com.beautica.clientnote.entity.ClientNote;
import com.beautica.clientnote.exception.ClientNoteException;
import com.beautica.clientnote.exception.ClientNoteException.Code;
import com.beautica.clientnote.repository.AuthorName;
import com.beautica.clientnote.repository.ClientNoteRepository;
import com.beautica.clientnote.repository.NoteBookingContext;
import com.beautica.common.exception.NotFoundException;
import com.beautica.common.security.AuthorizationService;
import com.beautica.master.entity.MasterType;
import com.beautica.media.service.MediaService.SniffedUpload;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("ClientNoteService writes — saveText / addPhoto / deletePhoto rule order and version semantics (phase 622, D5, D8)")
class ClientNoteServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-01T12:00:00Z");
    private static final String NEW_KEY = "client-notes/n/new.jpg";

    @Mock private ClientNoteRepository repository;
    @Mock private ClientNoteAccessPolicy policy;
    @Mock private ClientNoteAssembler assembler;
    @Mock private ClientNotePhotoStore photoStore;
    @Mock private ClientNoteCipher cipher;
    @Mock private ProviderClientScopeResolver scopeResolver;
    @Mock private AuthorizationService authz;
    @Mock private EntityManager entityManager;

    private ClientNoteService service;
    private final UUID actor = UUID.randomUUID();
    private final UUID bookingId = UUID.randomUUID();
    private NoteBookingContext booking;
    private final ClientNoteResponse response = mock(ClientNoteResponse.class);
    private final MockMultipartFile file = new MockMultipartFile("file", "a.jpg", "image/jpeg", new byte[]{1});
    private final SniffedUpload upload = new SniffedUpload("image/jpeg", new byte[]{1}, 1);

    @BeforeEach
    void setUp() {
        PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
        when(tm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        service = new ClientNoteService(repository, policy, assembler, photoStore, cipher, scopeResolver, authz,
                Clock.fixed(NOW, ZoneOffset.UTC), tm, entityManager);
        booking = new NoteBookingContext(bookingId, UUID.randomUUID(), actor, MasterType.INDEPENDENT_MASTER, null,
                BookingStatus.COMPLETED, OffsetDateTime.ofInstant(NOW.minusSeconds(3600), ZoneOffset.UTC), null, null,
                null, null, "Манікюр", "nails");
        when(repository.findBookingContext(bookingId)).thenReturn(Optional.of(booking));
        when(policy.canCreate(any(), any())).thenReturn(true);
        when(photoStore.validate(any(MockMultipartFile.class))).thenReturn(upload);
        when(photoStore.put(any(), eq(upload))).thenReturn(new ClientNotePhotoStore.Stored(NEW_KEY, "image/jpeg", 1));
        when(assembler.authorNames(anyList())).thenReturn(Map.<UUID, AuthorName>of());
        when(assembler.toResponse(any(), any(), anyMap(), anyBoolean())).thenReturn(response);
        when(cipher.seal(any(), any())).thenAnswer(inv -> "v1:" + inv.getArgument(1));
        when(repository.saveAndFlush(any(ClientNote.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    /** An existing note of {@code author} at {@code version} with {@code photos} photos (fresh ids) and optional sealed text. */
    private ClientNote existing(UUID author, long version, String sealedText, int photos) {
        ClientNote note = ClientNote.create(UUID.randomUUID(), bookingId, null, author);
        ReflectionTestUtils.setField(note, "version", version);
        note.replaceText(sealedText);
        for (int i = 0; i < photos; i++) {
            note.addPhoto("client-notes/x/" + i + ".jpg", "image/jpeg", 10);
            ReflectionTestUtils.setField(note.getPhotos().get(i), "id", UUID.randomUUID());
        }
        return note;
    }

    private static void assertCode(Throwable thrown, Code code) {
        assertThat(thrown).isInstanceOfSatisfying(ClientNoteException.class, e -> assertThat(e.getCode()).isEqualTo(code));
    }

    // ── shared: ownership first ──

    @Test
    @DisplayName("404 and nothing else when the booking is unknown (all three writes)")
    void should_throwNotFound_when_bookingUnknown() {
        when(repository.findBookingContext(bookingId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.saveText(actor, Role.INDEPENDENT_MASTER, bookingId, "x", null)).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> service.addPhoto(actor, Role.INDEPENDENT_MASTER, bookingId, file, null)).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> service.deletePhoto(actor, Role.INDEPENDENT_MASTER, bookingId, UUID.randomUUID(), 0L))
                .isInstanceOf(NotFoundException.class);

        verify(photoStore, never()).put(any(), any());
        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("404 when the ownership gate refuses the caller, before the version rule")
    void should_propagateNotFound_when_policyRefusesWriter() {
        org.mockito.Mockito.doThrow(new NotFoundException("Booking not found")).when(policy)
                .requireWriter(actor, Role.INDEPENDENT_MASTER, booking);

        assertThatThrownBy(() -> service.saveText(actor, Role.INDEPENDENT_MASTER, bookingId, null, 7L)).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> service.addPhoto(actor, Role.INDEPENDENT_MASTER, bookingId, file, 7L)).isInstanceOf(NotFoundException.class);
    }

    // ── saveText ──

    @Test
    @DisplayName("saveText: a version with no note is CLIENT_NOTE_CONFLICT before the window or empty rules")
    void should_throwConflict_when_textVersionSetOnMissingNote() {
        when(repository.findByBookingId(bookingId)).thenReturn(Optional.empty());
        when(policy.canCreate(any(), any())).thenReturn(false);

        assertThatThrownBy(() -> service.saveText(actor, Role.INDEPENDENT_MASTER, bookingId, null, 1L))
                .satisfies(t -> assertCode(t, Code.CLIENT_NOTE_CONFLICT));
    }

    @Test
    @DisplayName("saveText: a create outside the write window is CLIENT_NOTE_NOT_WRITABLE, before the empty rule")
    void should_throwNotWritable_when_windowClosedOnCreate() {
        when(repository.findByBookingId(bookingId)).thenReturn(Optional.empty());
        when(policy.canCreate(any(), any())).thenReturn(false);

        assertThatThrownBy(() -> service.saveText(actor, Role.INDEPENDENT_MASTER, bookingId, "  ", null))
                .satisfies(t -> assertCode(t, Code.CLIENT_NOTE_NOT_WRITABLE));
    }

    @Test
    @DisplayName("saveText: blank text with no note is CLIENT_NOTE_EMPTY (text normalised first), nothing saved")
    void should_throwEmpty_when_blankTextAndNoNote() {
        when(repository.findByBookingId(bookingId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.saveText(actor, Role.INDEPENDENT_MASTER, bookingId, "  \r\n ", null))
                .satisfies(t -> assertCode(t, Code.CLIENT_NOTE_EMPTY));

        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("saveText: blank text on a note without photos is CLIENT_NOTE_EMPTY; the note is not deleted")
    void should_throwEmpty_when_blankTextAndNoPhotos() {
        when(repository.findByBookingId(bookingId)).thenReturn(Optional.of(existing(actor, 2, "v1:old", 0)));

        assertThatThrownBy(() -> service.saveText(actor, Role.INDEPENDENT_MASTER, bookingId, " ", 2L))
                .satisfies(t -> assertCode(t, Code.CLIENT_NOTE_EMPTY));

        verify(repository, never()).delete(any());
        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("saveText: blank text on a note that has a photo clears the text and keeps the photo")
    void should_clearText_when_blankTextAndPhotoRemains() {
        ClientNote note = existing(actor, 2, "v1:old", 1);
        when(repository.findByBookingId(bookingId)).thenReturn(Optional.of(note));

        service.saveText(actor, Role.INDEPENDENT_MASTER, bookingId, " ", 2L);

        assertThat(note.getTextSealed()).isNull();
        assertThat(note.getPhotos()).hasSize(1);
        verify(repository).saveAndFlush(note);
    }

    @Test
    @DisplayName("saveText: stale, missing or foreign-author version is CLIENT_NOTE_CONFLICT")
    void should_throwConflict_when_versionStaleMissingOrForeign() {
        when(repository.findByBookingId(bookingId)).thenReturn(Optional.of(existing(actor, 5, "v1:t", 0)));
        assertThatThrownBy(() -> service.saveText(actor, Role.INDEPENDENT_MASTER, bookingId, "t", 4L))
                .satisfies(t -> assertCode(t, Code.CLIENT_NOTE_CONFLICT));
        assertThatThrownBy(() -> service.saveText(actor, Role.INDEPENDENT_MASTER, bookingId, "t", null))
                .satisfies(t -> assertCode(t, Code.CLIENT_NOTE_CONFLICT));

        when(repository.findByBookingId(bookingId))
                .thenReturn(Optional.of(existing(UUID.randomUUID(), 5, "v1:t", 0)));
        assertThatThrownBy(() -> service.saveText(actor, Role.INDEPENDENT_MASTER, bookingId, "t", 5L))
                .satisfies(t -> assertCode(t, Code.CLIENT_NOTE_CONFLICT));

        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("saveText: text over 2000 chars or with a control character is a 400 BusinessException (not a ClientNoteException) AFTER the version rule, never echoing the text")
    void should_throwBusiness_when_textTooLongOrHasControlChars() {
        when(repository.findByBookingId(bookingId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.saveText(actor, Role.INDEPENDENT_MASTER, bookingId, "a".repeat(2001), null))
                .isInstanceOf(com.beautica.common.exception.BusinessException.class)
                .isNotInstanceOf(ClientNoteException.class).hasMessageNotContaining("aaaa");
        assertThatThrownBy(() -> service.saveText(actor, Role.INDEPENDENT_MASTER, bookingId, "a\u0007b", null))
                .isInstanceOf(com.beautica.common.exception.BusinessException.class);
        assertThatThrownBy(() -> service.saveText(actor, Role.INDEPENDENT_MASTER, bookingId, "a".repeat(2001), 3L))
                .satisfies(t -> assertCode(t, Code.CLIENT_NOTE_CONFLICT));

        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("saveText: exactly 2000 chars, line breaks and tabs are accepted")
    void should_accept_when_textAtLimitWithLineBreaksAndTabs() {
        when(repository.findByBookingId(bookingId)).thenReturn(Optional.empty());

        service.saveText(actor, Role.INDEPENDENT_MASTER, bookingId, "a".repeat(1998) + "\n\t", null);

        verify(repository).saveAndFlush(any(ClientNote.class));
    }

    @Test
    @DisplayName("saveText: a create seals the normalised text and saves; the response is built after the write")
    void should_createNote_when_textValid() {
        when(repository.findByBookingId(bookingId)).thenReturn(Optional.empty());

        ClientNoteResponse result = service.saveText(actor, Role.INDEPENDENT_MASTER, bookingId, "  Привіт  ", null);

        assertThat(result).isSameAs(response);
        verify(cipher).seal(any(UUID.class), eq("Привіт"));
        verify(repository).saveAndFlush(any(ClientNote.class));
    }

    @Test
    @DisplayName("saveText: a lost unique-key race on create is CLIENT_NOTE_CONFLICT, never a raw DB exception")
    void should_throwConflict_when_createRaceHitsUniqueKey() {
        when(repository.findByBookingId(bookingId)).thenReturn(Optional.empty());
        when(repository.saveAndFlush(any(ClientNote.class))).thenThrow(new DataIntegrityViolationException("dup"));

        assertThatThrownBy(() -> service.saveText(actor, Role.INDEPENDENT_MASTER, bookingId, "t", null))
                .satisfies(t -> assertCode(t, Code.CLIENT_NOTE_CONFLICT));
    }

    // ── addPhoto ──

    @Test
    @DisplayName("addPhoto: version rule, then window on create, then photo cap; no file is validated or uploaded before them")
    void should_failBeforeAnyFileWork_when_versionWindowOrCapRefuse() {
        when(repository.findByBookingId(bookingId)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.addPhoto(actor, Role.INDEPENDENT_MASTER, bookingId, file, 3L))
                .satisfies(t -> assertCode(t, Code.CLIENT_NOTE_CONFLICT));

        when(policy.canCreate(any(), any())).thenReturn(false);
        assertThatThrownBy(() -> service.addPhoto(actor, Role.INDEPENDENT_MASTER, bookingId, file, null))
                .satisfies(t -> assertCode(t, Code.CLIENT_NOTE_NOT_WRITABLE));

        when(repository.findByBookingId(bookingId)).thenReturn(Optional.of(existing(actor, 4, null, 2)));
        assertThatThrownBy(() -> service.addPhoto(actor, Role.INDEPENDENT_MASTER, bookingId, file, 4L))
                .satisfies(t -> assertCode(t, Code.CLIENT_NOTE_PHOTO_LIMIT_REACHED));

        verify(photoStore, never()).validate(any(MockMultipartFile.class));
        verify(photoStore, never()).put(any(), any());
    }

    @Test
    @DisplayName("addPhoto: an invalid file propagates its 400 and nothing is uploaded")
    void should_notUpload_when_fileInvalid() {
        when(repository.findByBookingId(bookingId)).thenReturn(Optional.empty());
        when(photoStore.validate(any(MockMultipartFile.class))).thenThrow(new com.beautica.common.exception.BusinessException("bad image"));

        assertThatThrownBy(() -> service.addPhoto(actor, Role.INDEPENDENT_MASTER, bookingId, file, null))
                .isInstanceOf(com.beautica.common.exception.BusinessException.class);

        verify(photoStore, never()).put(any(), any());
    }

    @Test
    @DisplayName("addPhoto: a creating add stores the blob, saves a photo-only note and answers; no force-increment lock on a new row")
    void should_createPhotoOnlyNote_when_noNote() {
        when(repository.findByBookingId(bookingId)).thenReturn(Optional.empty());

        ClientNoteResponse result = service.addPhoto(actor, Role.INDEPENDENT_MASTER, bookingId, file, null);

        assertThat(result).isSameAs(response);
        verify(photoStore).put(any(UUID.class), eq(upload));
        verify(repository).saveAndFlush(any(ClientNote.class));
        verify(entityManager, never()).lock(any(), any());
        verify(photoStore, never()).discardUnlessReferenced(anyString());
    }

    @Test
    @DisplayName("addPhoto: an add on an existing note appends the photo and forces a version increment on the parent")
    void should_forceVersionIncrement_when_photoAddedToExistingNote() {
        ClientNote note = existing(actor, 4, "v1:t", 1);
        when(repository.findByBookingId(bookingId)).thenReturn(Optional.of(note));

        service.addPhoto(actor, Role.INDEPENDENT_MASTER, bookingId, file, 4L);

        assertThat(note.getPhotos()).hasSize(2);
        verify(entityManager).lock(note, LockModeType.OPTIMISTIC_FORCE_INCREMENT);
    }

    @Test
    @DisplayName("addPhoto: a failed write transaction discards the uploaded key; a unique-key race maps to CLIENT_NOTE_CONFLICT")
    void should_discardUploadedKey_when_writeFails() {
        when(repository.findByBookingId(bookingId)).thenReturn(Optional.empty());
        when(repository.saveAndFlush(any(ClientNote.class))).thenThrow(new DataIntegrityViolationException("dup"));

        assertThatThrownBy(() -> service.addPhoto(actor, Role.INDEPENDENT_MASTER, bookingId, file, null))
                .satisfies(t -> assertCode(t, Code.CLIENT_NOTE_CONFLICT));

        verify(photoStore).discardUnlessReferenced(NEW_KEY);
    }

    @Test
    @DisplayName("addPhoto: a note that gained its second photo meanwhile is CLIENT_NOTE_PHOTO_LIMIT_REACHED inside the transaction; the blob is discarded")
    void should_discardBlob_when_capReachedInsideTransaction() {
        ClientNote preRead = existing(actor, 4, "v1:t", 1);
        ClientNote current = existing(actor, 4, "v1:t", 2);
        when(repository.findByBookingId(bookingId)).thenReturn(Optional.of(preRead), Optional.of(current));

        assertThatThrownBy(() -> service.addPhoto(actor, Role.INDEPENDENT_MASTER, bookingId, file, 4L))
                .satisfies(t -> assertCode(t, Code.CLIENT_NOTE_PHOTO_LIMIT_REACHED));

        verify(photoStore).discardUnlessReferenced(NEW_KEY);
        verify(repository, never()).saveAndFlush(any());
    }

    // ── deletePhoto ──

    @Test
    @DisplayName("deletePhoto: no note, or a stale version, is CLIENT_NOTE_CONFLICT")
    void should_throwConflict_when_deleteHasNoNoteOrStaleVersion() {
        when(repository.findByBookingId(bookingId)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.deletePhoto(actor, Role.INDEPENDENT_MASTER, bookingId, UUID.randomUUID(), 0L))
                .satisfies(t -> assertCode(t, Code.CLIENT_NOTE_CONFLICT));

        when(repository.findByBookingId(bookingId)).thenReturn(Optional.of(existing(actor, 5, "v1:t", 1)));
        assertThatThrownBy(() -> service.deletePhoto(actor, Role.INDEPENDENT_MASTER, bookingId, UUID.randomUUID(), 4L))
                .satisfies(t -> assertCode(t, Code.CLIENT_NOTE_CONFLICT));
    }

    @Test
    @DisplayName("deletePhoto: a photo that is not on the note is 404")
    void should_throwNotFound_when_photoNotOnNote() {
        when(repository.findByBookingId(bookingId)).thenReturn(Optional.of(existing(actor, 5, "v1:t", 1)));

        assertThatThrownBy(() -> service.deletePhoto(actor, Role.INDEPENDENT_MASTER, bookingId, UUID.randomUUID(), 5L))
                .isInstanceOf(NotFoundException.class);

        verify(photoStore, never()).purgeAfterCommit(any());
    }

    @Test
    @DisplayName("deletePhoto: the last photo of a text-less note is CLIENT_NOTE_EMPTY; photo, row and blob stay")
    void should_throwEmpty_when_lastPhotoOfTextlessNote() {
        ClientNote note = existing(actor, 5, null, 1);
        when(repository.findByBookingId(bookingId)).thenReturn(Optional.of(note));

        assertThatThrownBy(() -> service.deletePhoto(actor, Role.INDEPENDENT_MASTER, bookingId, note.getPhotos().get(0).getId(), 5L))
                .satisfies(t -> assertCode(t, Code.CLIENT_NOTE_EMPTY));

        assertThat(note.getPhotos()).hasSize(1);
        verify(photoStore, never()).purgeAfterCommit(any());
        verify(repository, never()).delete(any());
        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("deletePhoto: removes the photo, forces a version increment and purges only that key after commit")
    void should_removePhotoAndPurgeKey_when_noteHasText() {
        ClientNote note = existing(actor, 5, "v1:t", 2);
        var photo = note.getPhotos().get(0);
        String key = photo.getObjectKey();
        when(repository.findByBookingId(bookingId)).thenReturn(Optional.of(note));

        ClientNoteResponse result = service.deletePhoto(actor, Role.INDEPENDENT_MASTER, bookingId, photo.getId(), 5L);

        assertThat(result).isSameAs(response);
        assertThat(note.getPhotos()).hasSize(1).doesNotContain(photo);
        verify(entityManager).lock(note, LockModeType.OPTIMISTIC_FORCE_INCREMENT);
        verify(photoStore).purgeAfterCommit(List.of(key));
    }

    // ── phase 624: salon reads (D2, D5, D6) and the salon retention hook (D8) ──

    private NoteBookingContext salonBooking(UUID salonId, MasterType type) {
        return new NoteBookingContext(bookingId, UUID.randomUUID(), UUID.randomUUID(), type, salonId,
                BookingStatus.COMPLETED, OffsetDateTime.ofInstant(NOW.minusSeconds(3600), ZoneOffset.UTC), UUID.randomUUID(),
                null, null, null, "Манікюр", "nails");
    }

    private static ClientNoteRowProjection row(UUID noteId, long total, boolean inScope) {
        return new ClientNoteRowProjection() {
            @Override
            public UUID getNoteId() {
                return noteId;
            }

            @Override
            public Long getTotal() {
                return total;
            }

            @Override
            public Boolean getClientInScope() {
                return inScope;
            }
        };
    }

    @Test
    @DisplayName("block, SALON_OWNER on a salon booking: the salon is proved first, the salon statement runs with the owner's notes included, writable only for the performing master")
    void should_readSalonWide_when_ownerBlock() {
        UUID salonId = UUID.randomUUID();
        NoteBookingContext salonBooking = salonBooking(salonId, MasterType.SALON_MASTER);
        when(repository.findBookingContext(bookingId)).thenReturn(Optional.of(salonBooking));
        when(scopeResolver.forSalon(salonId, null)).thenReturn(new ClientScope.SalonScope(salonId, null));
        when(repository.findReadableNotesOfUserInSalon(eq(salonId), any(), eq(1)))
                .thenReturn(List.of(row(null, 0, true)));
        when(policy.isPerformingMaster(actor, salonBooking)).thenReturn(false);

        ClientNoteBlockResponse block = service.getBlock(actor, Role.SALON_OWNER, bookingId);

        verify(authz).enforceCanManageSalon(actor, salonId);
        verify(policy, never()).requirePerformingMaster(any(), any());
        assertThat(block.writable()).isFalse();
        assertThat(block.notesCount()).isZero();
    }

    @Test
    @DisplayName("block, SALON_ADMIN: the salon statement hides the owner's notes (hideOwnerNotes=true) and counts the rest")
    void should_hideOwnerNotes_when_adminBlock() {
        UUID salonId = UUID.randomUUID();
        UUID noteId = UUID.randomUUID();
        NoteBookingContext salonBooking = salonBooking(salonId, MasterType.SALON_OWNER);
        when(repository.findBookingContext(bookingId)).thenReturn(Optional.of(salonBooking));
        when(scopeResolver.forSalon(salonId, null)).thenReturn(new ClientScope.SalonScope(salonId, null));
        when(repository.findReadableNotesOfUserInSalonWithoutOwner(eq(salonId), any(), eq(1)))
                .thenReturn(List.of(row(noteId, 3, true)));
        when(repository.findById(noteId)).thenReturn(Optional.empty());

        ClientNoteBlockResponse block = service.getBlock(actor, Role.SALON_ADMIN, bookingId);

        assertThat(block.note()).as("the policy refuses the owner's own booking note").isNull();
        assertThat(block.notesCount()).isEqualTo(3);
        verify(repository, never()).findReadableNotesOfUserInSalon(any(), any(), anyInt());
    }

    @Test
    @DisplayName("block, owner / admin on a booking without a salon is 403 and the salon check is never reached")
    void should_throwForbidden_when_ownerOrAdminBlockWithoutSalon() {
        assertThatThrownBy(() -> service.getBlock(actor, Role.SALON_OWNER, bookingId)).isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> service.getBlock(actor, Role.SALON_ADMIN, bookingId)).isInstanceOf(ForbiddenException.class);

        verify(authz, never()).enforceCanManageSalon(any(UUID.class), any(UUID.class));
    }

    @Test
    @DisplayName("block, a salon owner / admin of ANOTHER salon: the authz refusal (403) propagates before any read")
    void should_propagateForbidden_when_salonNotManaged() {
        UUID salonId = UUID.randomUUID();
        when(repository.findBookingContext(bookingId)).thenReturn(Optional.of(salonBooking(salonId, MasterType.SALON_MASTER)));
        org.mockito.Mockito.doThrow(new ForbiddenException("Access denied")).when(authz).enforceCanManageSalon(actor, salonId);

        assertThatThrownBy(() -> service.getBlock(actor, Role.SALON_OWNER, bookingId)).isInstanceOf(ForbiddenException.class);

        verify(repository, never()).findByBookingId(any());
    }

    @Test
    @DisplayName("block, SALON_MASTER: only the performing master passes the gate (404 otherwise) and reads the master scope, never the salon one")
    void should_useMasterScope_when_salonMasterBlock() {
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        NoteBookingContext salonBooking = salonBooking(salonId, MasterType.SALON_MASTER);
        when(repository.findBookingContext(bookingId)).thenReturn(Optional.of(salonBooking));
        when(scopeResolver.forMasterMe(actor, Role.SALON_MASTER)).thenReturn(new ClientScope.MasterScope(masterId, salonId));
        when(repository.findReadableNotesOfUser(eq(masterId), any(), eq(actor), eq(1)))
                .thenReturn(List.of(row(null, 0, true)));

        service.getBlock(actor, Role.SALON_MASTER, bookingId);

        verify(policy).requirePerformingMaster(actor, salonBooking);
        verify(authz, never()).enforceCanManageSalon(any(UUID.class), any(UUID.class));
        verify(repository, never()).findReadableNotesOfUserInSalon(any(), any(), anyInt());
        verify(repository, never()).findReadableNotesOfUserInSalonWithoutOwner(any(), any(), anyInt());
    }

    @Test
    @DisplayName("listForSalon (salon gate is the controller SpEL): ADMIN hides the owner's notes and is labelled ADMIN, an out-of-scope client is 404")
    void should_listForSalon_when_adminAndMap404() {
        UUID salonId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();
        when(scopeResolver.forSalon(salonId, null)).thenReturn(new ClientScope.SalonScope(salonId, null));
        when(repository.findReadableNotesOfUserInSalonWithoutOwner(eq(salonId), eq(clientId), anyInt()))
                .thenReturn(List.of(row(null, 0, true)));
        when(repository.findReadableNotesOfGuestInSalonWithoutOwner(eq(salonId), eq(bookingId), anyInt()))
                .thenReturn(List.of(row(null, 0, false)));

        ClientNotesListResponse list = service.listForSalon(actor, Role.SALON_ADMIN, salonId,
                new ClientRef.Registered(clientId));

        assertThat(list.viewerRole()).isEqualTo(ClientNotesListResponse.ViewerRole.ADMIN);
        assertThat(list.items()).isEmpty();
        verify(authz, never()).enforceCanManageSalon(any(UUID.class), any(UUID.class));
        assertThatThrownBy(() -> service.listForSalon(actor, Role.SALON_ADMIN, salonId, new ClientRef.GuestAnchor(bookingId)))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    @DisplayName("listForSalon: SALON_OWNER does not hide the owner's notes and is labelled OWNER")
    void should_listForSalon_when_ownerAndShortCircuitOnForbidden() {
        UUID salonId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();
        when(scopeResolver.forSalon(salonId, null)).thenReturn(new ClientScope.SalonScope(salonId, null));
        when(repository.findReadableNotesOfUserInSalon(eq(salonId), eq(clientId), anyInt()))
                .thenReturn(List.of(row(null, 0, true)));

        ClientNotesListResponse list = service.listForSalon(actor, Role.SALON_OWNER, salonId,
                new ClientRef.Registered(clientId));

        assertThat(list.viewerRole()).isEqualTo(ClientNotesListResponse.ViewerRole.OWNER);
        verify(authz, never()).enforceCanManageSalon(any(UUID.class), any(UUID.class));
    }

    @Test
    @DisplayName("D8 deleteForSalon: locks the salon's notes, hands their photo keys to the after-commit purger and deletes by booking")
    void should_deleteAndPurge_when_salonNotesDeleted() {
        UUID salonId = UUID.randomUUID();
        List<UUID> bookings = List.of(UUID.randomUUID(), UUID.randomUUID());
        when(repository.lockNotesBySalonIdBatch(eq(salonId), anyInt())).thenReturn(bookings, List.of());
        when(repository.findPhotoKeysByBookingIdIn(bookings)).thenReturn(List.of("client-notes/a/b.jpg"));
        when(repository.deleteByBookingIdIn(bookings)).thenReturn(2);

        int deleted = service.deleteForSalon(salonId);

        assertThat(deleted).isEqualTo(2);
        verify(photoStore).purgeAfterCommit(List.of("client-notes/a/b.jpg"));
        verify(repository, org.mockito.Mockito.times(2)).lockNotesBySalonIdBatch(eq(salonId), eq(1000));
    }

    @Test
    @DisplayName("D8 deleteForSalon: a salon without notes deletes nothing and purges nothing")
    void should_doNothing_when_salonHasNoNotes() {
        UUID salonId = UUID.randomUUID();
        when(repository.lockNotesBySalonIdBatch(eq(salonId), anyInt())).thenReturn(List.of());

        int deleted = service.deleteForSalon(salonId);

        assertThat(deleted).isZero();
        verify(repository, never()).deleteByBookingIdIn(any());
        verify(photoStore, never()).purgeAfterCommit(any());
    }

    @Test
    @DisplayName("D1 locked re-read: a create whose re-read booking is no longer the caller's (row deactivated / rotated / salon deleted meanwhile) is 404 and saves nothing")
    void should_throwNotFoundAndSaveNothing_when_lockedRereadNoLongerWriter() {
        NoteBookingContext changed = new NoteBookingContext(bookingId, booking.masterId(), actor,
                MasterType.SALON_MASTER, UUID.randomUUID(), BookingStatus.COMPLETED, booking.startsAt(), null, null,
                null, null, "Манікюр", "nails", false, null, null, null);
        when(repository.findBookingContext(bookingId)).thenReturn(Optional.of(booking), Optional.of(changed));
        org.mockito.Mockito.doThrow(new NotFoundException("Booking not found")).when(policy)
                .requireWriter(actor, Role.SALON_MASTER, changed);

        assertThatThrownBy(() -> service.saveText(actor, Role.SALON_MASTER, bookingId, "x", null))
                .isInstanceOf(NotFoundException.class);

        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("fail closed: the salon statement hides the owner's notes for every role but SALON_OWNER (SALON_MASTER with a salon id included)")
    void should_hideOwnerNotes_when_roleIsNotOwner() {
        UUID salonId = UUID.randomUUID();
        when(scopeResolver.forSalon(salonId, null)).thenReturn(new ClientScope.SalonScope(salonId, null));
        when(repository.findReadableNotesOfUserInSalonWithoutOwner(eq(salonId), any(), anyInt()))
                .thenReturn(List.of(row(null, 0, true)));

        Object slice = ReflectionTestUtils.invokeMethod(service, "readableSlice", actor, Role.SALON_MASTER,
                new ClientRef.Registered(UUID.randomUUID()), salonId, 1);

        assertThat(slice).isNotNull();
        verify(repository).findReadableNotesOfUserInSalonWithoutOwner(eq(salonId), any(), eq(1));
        verify(repository, never()).findReadableNotesOfUserInSalon(any(), any(), anyInt());
    }

    @Test
    @DisplayName("listForSalon rejects any role but SALON_OWNER / SALON_ADMIN (403) before touching the salon")
    void should_throwForbidden_when_listForSalonByOtherRole() {
        UUID salonId = UUID.randomUUID();

        assertThatThrownBy(() -> service.listForSalon(actor, Role.SALON_MASTER, salonId,
                new ClientRef.Registered(UUID.randomUUID()))).isInstanceOf(ForbiddenException.class);

        verify(authz, never()).enforceCanManageSalon(any(UUID.class), any(UUID.class));
        verify(repository, never()).findReadableNotesOfUserInSalonWithoutOwner(any(), any(), anyInt());
    }
}
