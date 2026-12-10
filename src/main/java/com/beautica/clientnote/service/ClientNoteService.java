package com.beautica.clientnote.service;

import com.beautica.auth.Role;
import com.beautica.client.provider.service.ClientRef;
import com.beautica.client.provider.service.ClientScope;
import com.beautica.client.provider.service.ProviderClientScopeResolver;
import com.beautica.booking.service.BookingComments;
import com.beautica.clientnote.crypto.ClientNoteCipher;
import com.beautica.clientnote.dto.ClientNoteAuthorResponse;
import com.beautica.clientnote.dto.ClientNoteBlockResponse;
import com.beautica.clientnote.dto.ClientNoteResponse;
import com.beautica.clientnote.dto.ClientNotesListResponse;
import com.beautica.clientnote.entity.ClientNote;
import com.beautica.clientnote.entity.ClientNotePhoto;
import com.beautica.clientnote.exception.ClientNoteException;
import com.beautica.clientnote.exception.ClientNoteException.Code;
import com.beautica.clientnote.repository.AuthorName;
import com.beautica.clientnote.repository.ClientNoteRepository;
import com.beautica.clientnote.repository.ClientNoteRowProjection;
import com.beautica.clientnote.repository.NoteBookingContext;
import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.NotFoundException;
import com.beautica.media.service.MediaService.SniffedUpload;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Phase 622 (CLI-105..111) — provider-private client notes for the independent master. One note per booking: text
 * ({@code BookingComments.normalize}, sealed at rest) and/or up to two photos in the private bucket.
 *
 * <p><b>Write path (D8).</b> Text ({@link #saveText}), each photo ({@link #addPhoto}) and each photo removal
 * ({@link #deletePhoto}) are separate calls, one photo per request, each returning the whole note with its new
 * {@code version}. The booking is read and every rule that needs no write is checked first (ownership 404, version 409,
 * write window 409 on create, empty 400, photo cap 409, file checks); the blob goes to the private bucket only after all
 * of them pass, and only then does one short {@code TransactionTemplate} transaction write the rows (photo add and delete
 * force a version increment on the parent). A failed add discards its uploaded key unless a committed row references it;
 * a removed photo is purged after commit only. Text is never logged (BOOK-45 parity).
 *
 * <p>Reads and every other write are {@code @Transactional} methods; the retention hooks ({@link #deleteForBookings},
 * {@link #deleteForClient}, {@link #deleteForMaster}) join the caller's transaction and hand the photo keys to the
 * after-commit purger.
 */
@Slf4j
@Service
public class ClientNoteService {

    static final int MAX_PHOTOS = 2;
    static final int MAX_TEXT_LENGTH = 2000;
    private static final Pattern CONTROL_CHARS = Pattern.compile("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\x7F]");
    private static final String INVALID_TEXT =
            "Note text must be at most 2000 characters and contain no control characters other than line breaks and tabs";
    private static final int DELETE_CHUNK = 1000;
    private static final String NOTE_NOT_FOUND = "Note not found";
    private static final String PHOTO_NOT_FOUND = "Photo not found";
    private static final String CLIENT_NOT_FOUND = "CLIENT_NOT_FOUND";

    private final ClientNoteRepository repository;
    private final ClientNoteAccessPolicy policy;
    private final ClientNoteAssembler assembler;
    private final ClientNotePhotoStore photoStore;
    private final ClientNoteCipher cipher;
    private final ProviderClientScopeResolver scopeResolver;
    private final Clock clock;
    private final TransactionTemplate txWrite;
    private final EntityManager entityManager;

    public ClientNoteService(ClientNoteRepository repository, ClientNoteAccessPolicy policy,
                             ClientNoteAssembler assembler, ClientNotePhotoStore photoStore, ClientNoteCipher cipher,
                             ProviderClientScopeResolver scopeResolver,
                             Clock clock, PlatformTransactionManager transactionManager,
                             EntityManager entityManager) {
        this.repository = repository;
        this.policy = policy;
        this.assembler = assembler;
        this.photoStore = photoStore;
        this.cipher = cipher;
        this.scopeResolver = scopeResolver;
        this.clock = clock;
        this.txWrite = new TransactionTemplate(transactionManager);
        this.entityManager = entityManager;
    }

    // ── reads ──

    /** CLI-109 — the booking-detail block: this booking's note, else the newest one about the client, count, writable. */
    @Transactional(readOnly = true)
    public ClientNoteBlockResponse getBlock(UUID actorId, UUID bookingId) {
        NoteBookingContext booking = ownedBooking(actorId, bookingId);
        ClientNote own = repository.findByBookingId(bookingId).filter(n -> isAuthor(actorId, n)).orElse(null);
        NoteSlice slice = booking.hasClientIdentity() ? readableSlice(actorId, booking, 1) : NoteSlice.OUT_OF_SCOPE;
        int count = slice.inScope() ? (int) Math.min(slice.total(), Integer.MAX_VALUE) : (own == null ? 0 : 1);
        ClientNote latestNote = own != null || slice.noteIds().isEmpty() ? null
                : repository.findById(slice.noteIds().get(0)).orElse(null);
        List<ClientNote> shown = new ArrayList<>(2);
        if (own != null) {
            shown.add(own);
        }
        if (latestNote != null) {
            shown.add(latestNote);
        }
        Map<UUID, AuthorName> authors = assembler.authorNames(shown);
        ClientNoteResponse note = own == null ? null : assembler.toResponse(own, booking, authors, true);
        ClientNoteResponse latest = null;
        if (latestNote != null) {
            latest = contextsOf(List.of(latestNote)).values().stream().findFirst()
                    .map(ctx -> assembler.toResponse(latestNote, ctx, authors, true)).orElse(null);
        }
        boolean writable = own != null || policy.canCreate(booking, clock.instant());
        return new ClientNoteBlockResponse(note, latest, count, writable);
    }

    /** CLI-108 — the viewer's readable notes about one client, newest booking first, capped at 200. */
    @Transactional(readOnly = true)
    public ClientNotesListResponse listForClient(UUID actorId, ClientRef ref) {
        NoteSlice slice = readableSlice(actorId, ref, ClientNotesListResponse.MAX_ITEMS);
        if (!slice.inScope()) {
            throw new NotFoundException(CLIENT_NOT_FOUND);
        }
        List<ClientNote> notes = slice.noteIds().isEmpty() ? List.of() : repository.findByIdIn(slice.noteIds());
        Map<UUID, NoteBookingContext> contexts = contextsOf(notes);
        Map<UUID, AuthorName> authors = assembler.authorNames(notes);
        List<ClientNoteResponse> items = notes.stream()
                .filter(n -> contexts.containsKey(n.getBookingId()))
                .sorted(newestFirst(contexts))
                .map(n -> assembler.toResponse(n, contexts.get(n.getBookingId()), authors, true))
                .toList();
        List<ClientNoteAuthorResponse> authorList = items.stream().map(ClientNoteResponse::author).distinct().toList();
        return new ClientNotesListResponse(items, authorList, ClientNotesListResponse.ViewerRole.MASTER);
    }

    // ── writes ──

    /** D8 — sets the note text only (photos untouched); creates the note on the first non-blank text (D4 window). */
    public ClientNoteResponse saveText(UUID actorId, UUID bookingId, String rawText, Long version) {
        NoteBookingContext booking = ownedBooking(actorId, bookingId);
        ClientNote saved = inWriteTx(() -> {
            ClientNote existing = loadChecked(actorId, booking, version, true);
            String text = validatedText(rawText);
            if (text == null && (existing == null || existing.getPhotos().isEmpty())) {
                throw new ClientNoteException(Code.CLIENT_NOTE_EMPTY);
            }
            ClientNote note = existing != null ? existing
                    : ClientNote.create(UUID.randomUUID(), booking.bookingId(), booking.salonId(), actorId);
            note.replaceText(text == null ? null : cipher.seal(note.getId(), text));
            return repository.saveAndFlush(note);
        });
        return assembler.toResponse(saved, booking, assembler.authorNames(List.of(saved)), true);
    }

    /**
     * D8 — adds ONE photo (a note with no row yet becomes a photo-only note). The blob is stored only after every rule
     * and file check passed; the rows are written in one short transaction, and a failed add deletes its uploaded key.
     */
    public ClientNoteResponse addPhoto(UUID actorId, UUID bookingId, MultipartFile file, Long version) {
        NoteBookingContext booking = ownedBooking(actorId, bookingId);
        ClientNote existing = loadChecked(actorId, booking, version, false);
        requirePhotoSlot(existing);
        photoStore.requireEnabled();
        SniffedUpload upload = photoStore.validate(file);

        UUID noteId = existing != null ? existing.getId() : UUID.randomUUID();
        ClientNotePhotoStore.Stored blob = photoStore.put(noteId, upload);
        ClientNote saved;
        try {
            saved = inWriteTx(() -> {
                ClientNote current = loadChecked(actorId, booking, version, true);
                requirePhotoSlot(current);
                ClientNote note = current != null ? current
                        : ClientNote.create(noteId, booking.bookingId(), booking.salonId(), actorId);
                note.addPhoto(blob.key(), blob.contentType(), blob.sizeBytes());
                if (current != null) {
                    entityManager.lock(note, LockModeType.OPTIMISTIC_FORCE_INCREMENT);
                }
                return repository.saveAndFlush(note);
            });
        } catch (RuntimeException ex) {
            photoStore.discardUnlessReferenced(blob.key());
            throw ex;
        }
        return assembler.toResponse(saved, booking, assembler.authorNames(List.of(saved)), true);
    }

    /** D8 — removes ONE photo; never the last one of a text-less note (D5). The blob is purged after commit. */
    public ClientNoteResponse deletePhoto(UUID actorId, UUID bookingId, UUID photoId, Long version) {
        NoteBookingContext booking = ownedBooking(actorId, bookingId);
        ClientNote saved = inWriteTx(() -> {
            ClientNote note = loadChecked(actorId, booking, version, false);
            ClientNotePhoto photo = note == null ? null : note.findPhoto(photoId).orElse(null);
            if (photo == null) {
                throw new NotFoundException(PHOTO_NOT_FOUND);
            }
            if (note.getTextSealed() == null && note.getPhotos().size() == 1) {
                throw new ClientNoteException(Code.CLIENT_NOTE_EMPTY);
            }
            note.removePhoto(photo);
            entityManager.lock(note, LockModeType.OPTIMISTIC_FORCE_INCREMENT);
            ClientNote flushed = repository.saveAndFlush(note);
            photoStore.purgeAfterCommit(List.of(photo.getObjectKey()));
            return flushed;
        });
        return assembler.toResponse(saved, booking, assembler.authorNames(List.of(saved)), true);
    }

    /** D4/D11 — the author deletes the note; its photos are purged after commit. */
    @Transactional
    public void delete(UUID actorId, UUID bookingId) {
        ownedBooking(actorId, bookingId);
        ClientNote note = repository.findByBookingId(bookingId).filter(n -> isAuthor(actorId, n))
                .orElseThrow(() -> new NotFoundException(NOTE_NOT_FOUND));
        List<String> keys = note.getPhotos().stream().map(ClientNotePhoto::getObjectKey).toList();
        repository.delete(note);
        photoStore.purgeAfterCommit(keys);
    }

    // ── retention hooks (D11): join the caller's transaction, hand the photo keys to the after-commit purger ──
    //
    // FINAL LOCK ORDER (one global order; every path takes its locks in this order, never backwards):
    //   1. per-client advisory lock (salt 1)   2. per-master advisory lock (salt 0)   3. appointment (visit) header row
    //   4. booking rows   5. note rows (ORDER BY n.id).
    //   * First-note CREATE:  1 SHARED client (registered booking only) -> 2 SHARED master -> 4 booking FOR SHARE (re-read).
    //   * Client erase:       1 EXCLUSIVE client (acquireClientLockForSelfDelete) -> 3 header -> 4 booking rows (the cancel
    //                         cascade takes header -> booking only, NO master lock) -> 5 deleteForClient (notes only) -> header detach.
    //   * Master self-delete: 2 EXCLUSIVE master (acquireMasterLockForSelfDelete) -> 3 header -> 4 booking rows (decline
    //                         cascade) -> 5 deleteForMaster (notes only, LAST: same header -> booking -> notes order as client erase).
    //   * Guest anonymise / eraseByPhone: 4 the claim UPDATE / FOR UPDATE already holds the booking rows -> 5 deleteForBookings.
    // Why no booking-row locks here: a first note has no row to lock, so it is fenced by the exclusive advisory lock the
    // erase already holds (a create waits for the erase, an erase for an in-flight create; guest rows by the booking row the
    // claim holds, which the create's FOR SHARE conflicts with). Locking every booking of a client/master only to fence that
    // blocked their status / reschedule / reminder writes and inverted the header -> booking order. Every wait is bounded by
    // the 3 s lock_timeout the advisory acquisition (or the fused note lock) sets for the transaction (55P03 -> 409). ──

    /**
     * Deletes the notes of {@code bookingIds} (guest anonymisation); no-op for an empty collection. The caller's
     * transaction already holds the booking rows (the anonymise claim UPDATE / the erase's FOR UPDATE), so none is re-locked.
     */
    @Transactional
    public int deleteForBookings(Collection<UUID> bookingIds) {
        if (bookingIds == null || bookingIds.isEmpty()) {
            return 0;
        }
        List<UUID> ids = List.copyOf(new LinkedHashSet<>(bookingIds));
        int deleted = 0;
        for (int from = 0; from < ids.size(); from += DELETE_CHUNK) {
            List<UUID> chunk = ids.subList(from, Math.min(from + DELETE_CHUNK, ids.size()));
            deleted += eraseLocked(repository.lockNotesByBookingIdIn(chunk));
        }
        return deleted;
    }

    /**
     * Deletes the notes on every booking still attached to {@code clientId} (client erase, before the detach). The caller
     * holds the exclusive per-client advisory lock, which fences a concurrent first-note create.
     */
    @Transactional
    public int deleteForClient(UUID clientId) {
        return eraseLocked(repository.lockNotesByClientId(clientId));
    }

    /**
     * Deletes the notes on every booking of {@code masterId} (the independent master deletes their account). The caller
     * holds the exclusive per-master advisory lock, which fences a concurrent first-note create.
     */
    @Transactional
    public int deleteForMaster(UUID masterId) {
        return eraseLocked(repository.lockNotesByMasterId(masterId));
    }

    /** Photo keys (read after the note lock) -> after-commit purge -> rows; {@code noteBookingIds} are the locked notes' bookings. */
    private int eraseLocked(List<UUID> noteBookingIds) {
        int deleted = 0;
        for (int from = 0; from < noteBookingIds.size(); from += DELETE_CHUNK) {
            List<UUID> chunk = noteBookingIds.subList(from, Math.min(from + DELETE_CHUNK, noteBookingIds.size()));
            photoStore.purgeAfterCommit(repository.findPhotoKeysByBookingIdIn(chunk));
            deleted += repository.deleteByBookingIdIn(chunk);
        }
        return deleted;
    }

    // ── write helpers ──

    /**
     * Steps shared by the three writes, in D8 order: the current note (or {@code null}) after the version check
     * ({@code null} version = "expect no note"; a note by another author counts as stale), then the D4 write window on a
     * create only. {@code lockBooking} (inside the write transaction only): a create takes the SHARED per-client then
     * per-master advisory locks (the keys an erase / master self-delete hold exclusively), share-locks the booking row,
     * re-reads it and re-checks the window AND the erased/anonymised rule, so a retention run that holds or just released
     * them is never raced by a first note (CLI-110; lock order at the retention section); a booking gone meanwhile is a 404.
     */
    private ClientNote loadChecked(UUID actorId, NoteBookingContext booking, Long version, boolean lockBooking) {
        ClientNote existing = repository.findByBookingId(booking.bookingId()).orElse(null);
        if (existing == null) {
            if (version != null) {
                throw new ClientNoteException(Code.CLIENT_NOTE_CONFLICT);
            }
            NoteBookingContext current = lockBooking ? lockedBooking(booking) : booking;
            if (!policy.canCreate(current, clock.instant())) {
                throw new ClientNoteException(Code.CLIENT_NOTE_NOT_WRITABLE);
            }
        } else if (!isAuthor(actorId, existing) || version == null || version != existing.getVersion().longValue()) {
            throw new ClientNoteException(Code.CLIENT_NOTE_CONFLICT);
        }
        return existing;
    }

    /** Create-path locks in the global order client -> master -> booking row (see the retention section), then the re-read. */
    private NoteBookingContext lockedBooking(NoteBookingContext booking) {
        if (booking.clientId() != null) {
            repository.lockClientShared(booking.clientId());
        }
        repository.lockMasterShared(booking.masterId());
        repository.lockBookingForCreate(booking.bookingId());
        return repository.findBookingContext(booking.bookingId())
                .orElseThrow(() -> new NotFoundException("Booking not found"));
    }

    /** D8 "400 text": at most 2000 characters, no control character but line break / tab; fixed message, never the text. */
    private static String validatedText(String rawText) {
        if (rawText != null && (rawText.length() > MAX_TEXT_LENGTH || CONTROL_CHARS.matcher(rawText).find())) {
            throw new BusinessException(INVALID_TEXT);
        }
        return BookingComments.normalize(rawText);
    }

    private static void requirePhotoSlot(ClientNote existing) {
        if (existing != null && existing.getPhotos().size() >= MAX_PHOTOS) {
            throw new ClientNoteException(Code.CLIENT_NOTE_PHOTO_LIMIT_REACHED);
        }
    }

    /**
     * One short write transaction. A lost optimistic race (stale row, forced version increment at commit) or a unique-key
     * race ({@code booking_id}, {@code (note_id, position)}) is the same 409 the stale-version check gives, never a 500.
     */
    private ClientNote inWriteTx(java.util.function.Supplier<ClientNote> body) {
        try {
            return txWrite.execute(status -> body.get());
        } catch (ObjectOptimisticLockingFailureException | DataIntegrityViolationException ex) {
            throw new ClientNoteException(Code.CLIENT_NOTE_CONFLICT);
        }
    }

    // ── read helpers ──

    private NoteBookingContext ownedBooking(UUID actorId, UUID bookingId) {
        NoteBookingContext booking = repository.findBookingContext(bookingId)
                .orElseThrow(() -> new NotFoundException("Booking not found"));
        policy.requireOwner(actorId, booking);
        return booking;
    }

    private static boolean isAuthor(UUID actorId, ClientNote note) {
        return actorId.equals(note.getAuthorUserId());
    }

    /** Result of the readable-notes statement: up to {@code limit} note ids, the total, and whether the client is in scope. */
    private record NoteSlice(List<UUID> noteIds, long total, boolean inScope) {
        static final NoteSlice OUT_OF_SCOPE = new NoteSlice(List.of(), 0, false);
    }

    private NoteSlice readableSlice(UUID actorId, NoteBookingContext booking, int limit) {
        ClientRef ref = booking.clientId() != null
                ? new ClientRef.Registered(booking.clientId()) : new ClientRef.GuestAnchor(booking.bookingId());
        try {
            return readableSlice(actorId, ref, limit);
        } catch (NotFoundException noIdentityInScope) {
            return NoteSlice.OUT_OF_SCOPE;
        }
    }

    /**
     * The viewer's own notes about the client (CLI-99 identity incl. attached LINK/STAFF bookings), newest booking first,
     * capped at {@code limit}: ONE statement that reuses the client card's visit predicate and filters the author in SQL.
     */
    private NoteSlice readableSlice(UUID actorId, ClientRef ref, int limit) {
        ClientScope scope = scopeResolver.forMasterMe(actorId, Role.INDEPENDENT_MASTER);
        if (!(scope instanceof ClientScope.MasterScope(UUID masterId, UUID ignoredSalonId))) {
            throw new NotFoundException(CLIENT_NOT_FOUND);
        }
        List<ClientNoteRowProjection> rows = switch (ref) {
            case ClientRef.Registered(UUID userId) -> repository.findReadableNotesOfUser(masterId, userId, actorId, limit);
            case ClientRef.GuestAnchor(UUID anchorId) ->
                    repository.findReadableNotesOfGuest(masterId, anchorId, actorId, limit);
        };
        if (rows.isEmpty() || !Boolean.TRUE.equals(rows.get(0).getClientInScope())) {
            return NoteSlice.OUT_OF_SCOPE;
        }
        List<UUID> ids = rows.stream().map(ClientNoteRowProjection::getNoteId).filter(Objects::nonNull).toList();
        Long total = rows.get(0).getTotal();
        return new NoteSlice(ids, total == null ? 0 : total, true);
    }

    private Map<UUID, NoteBookingContext> contextsOf(Collection<ClientNote> notes) {
        if (notes.isEmpty()) {
            return Map.of();
        }
        return repository.findBookingContexts(notes.stream().map(ClientNote::getBookingId).toList()).stream()
                .collect(Collectors.toMap(NoteBookingContext::bookingId, c -> c));
    }

    /** Newest booking start first; ties by booking id so the order is total. */
    private static Comparator<ClientNote> newestFirst(Map<UUID, NoteBookingContext> contexts) {
        return Comparator
                .comparing((ClientNote n) -> startsAt(contexts, n), Comparator.reverseOrder())
                .thenComparing(ClientNote::getBookingId, Comparator.reverseOrder());
    }

    private static Instant startsAt(Map<UUID, NoteBookingContext> contexts, ClientNote note) {
        NoteBookingContext context = contexts.get(note.getBookingId());
        return context == null ? Instant.EPOCH : context.startsAt().toInstant();
    }
}
