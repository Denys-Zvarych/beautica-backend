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
import com.beautica.common.exception.ForbiddenException;
import com.beautica.common.exception.NotFoundException;
import com.beautica.common.security.AuthorizationService;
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
 * <p><b>Phase 624 (salon).</b> The writer is always the booking's performing master ({@link ClientNoteAccessPolicy});
 * the salon owner / admin read through {@link #getBlock} and {@link #listForSalon} (D2, D5, D6), never write (D7).
 *
 * <p>Reads and every other write are {@code @Transactional} methods; the retention hooks ({@link #deleteForBookings},
 * {@link #deleteForClient}, {@link #deleteForMaster}, {@link #deleteForSalon}) join the caller's transaction and hand the photo keys to the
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
    private static final String ACCESS_DENIED = "Access denied";

    private final ClientNoteRepository repository;
    private final ClientNoteAccessPolicy policy;
    private final ClientNoteAssembler assembler;
    private final ClientNotePhotoStore photoStore;
    private final ClientNoteCipher cipher;
    private final ProviderClientScopeResolver scopeResolver;
    private final AuthorizationService authz;
    private final Clock clock;
    private final TransactionTemplate txWrite;
    private final EntityManager entityManager;

    public ClientNoteService(ClientNoteRepository repository, ClientNoteAccessPolicy policy,
                             ClientNoteAssembler assembler, ClientNotePhotoStore photoStore, ClientNoteCipher cipher,
                             ProviderClientScopeResolver scopeResolver, AuthorizationService authz,
                             Clock clock, PlatformTransactionManager transactionManager,
                             EntityManager entityManager) {
        this.repository = repository;
        this.policy = policy;
        this.assembler = assembler;
        this.photoStore = photoStore;
        this.cipher = cipher;
        this.scopeResolver = scopeResolver;
        this.authz = authz;
        this.clock = clock;
        this.txWrite = new TransactionTemplate(transactionManager);
        this.entityManager = entityManager;
    }

    // ── reads ──

    /**
     * CLI-109 / 624 D6 — the booking-detail block: this booking's note when the viewer may read it (D2), else the newest
     * readable note about the client, how many the viewer can read, and {@code writable} (the performing master only).
     * A master reads only a booking they performed (404 otherwise); the salon owner / admin must manage the booking's
     * salon (403 otherwise) and read the booking whoever performed it.
     */
    @Transactional(readOnly = true)
    public ClientNoteBlockResponse getBlock(UUID actorId, Role role, UUID bookingId) {
        NoteBookingContext booking = repository.findBookingContext(bookingId)
                .orElseThrow(() -> new NotFoundException("Booking not found"));
        UUID salonId = requireBlockAccess(actorId, role, booking);
        ClientNote readable = repository.findByBookingId(bookingId)
                .filter(n -> policy.canRead(actorId, role, n.getAuthorUserId(), booking)).orElse(null);
        NoteSlice slice = booking.hasClientIdentity() ? readableSlice(actorId, role, refOf(booking), salonId, 1)
                : NoteSlice.OUT_OF_SCOPE;
        int count = slice.inScope() ? (int) Math.min(slice.total(), Integer.MAX_VALUE) : (readable == null ? 0 : 1);
        ClientNote latestNote = readable != null || slice.noteIds().isEmpty() ? null
                : repository.findById(slice.noteIds().get(0)).orElse(null);
        List<ClientNote> shown = new ArrayList<>(2);
        if (readable != null) {
            shown.add(readable);
        }
        if (latestNote != null) {
            shown.add(latestNote);
        }
        Map<UUID, AuthorName> authors = assembler.authorNames(shown);
        ClientNoteResponse note = readable == null ? null : assembler.toResponse(readable, booking, authors,
                policy.isEditable(actorId, role, readable.getAuthorUserId(), booking));
        ClientNoteResponse latest = null;
        if (latestNote != null) {
            latest = contextsOf(List.of(latestNote)).values().stream().findFirst()
                    .map(ctx -> assembler.toResponse(latestNote, ctx, authors,
                            policy.isEditable(actorId, role, latestNote.getAuthorUserId(), ctx))).orElse(null);
        }
        boolean own = readable != null && actorId.equals(readable.getAuthorUserId());
        boolean writable = policy.isWriter(actorId, booking) && (own || policy.canCreate(booking, clock.instant()));
        return new ClientNoteBlockResponse(note, latest, count, writable);
    }

    /** CLI-108 — a master's own notes about one client, newest booking first, capped at 200. */
    @Transactional(readOnly = true)
    public ClientNotesListResponse listForClient(UUID actorId, Role role, ClientRef ref) {
        NoteSlice slice = readableSlice(actorId, role, ref, null, ClientNotesListResponse.MAX_ITEMS);
        return toList(actorId, role, slice, ClientNotesListResponse.ViewerRole.MASTER);
    }

    /**
     * CLI-124 / 624 D5 — the salon-wide readable notes about one client (owner: all; admin: all but the owner's own),
     * with the distinct authors incl. former masters. No master filter here: the app filters on the device.
     */
    @Transactional(readOnly = true)
    public ClientNotesListResponse listForSalon(UUID actorId, Role role, UUID salonId, ClientRef ref) {
        ClientNotesListResponse.ViewerRole viewerRole = switch (role) {
            case SALON_OWNER -> ClientNotesListResponse.ViewerRole.OWNER;
            case SALON_ADMIN -> ClientNotesListResponse.ViewerRole.ADMIN;
            default -> throw new ForbiddenException(ACCESS_DENIED);
        };
        NoteSlice slice = readableSlice(actorId, role, ref, salonId, ClientNotesListResponse.MAX_ITEMS);
        return toList(actorId, role, slice, viewerRole);
    }

    private ClientNotesListResponse toList(UUID actorId, Role role, NoteSlice slice,
                                           ClientNotesListResponse.ViewerRole viewerRole) {
        if (!slice.inScope()) {
            throw new NotFoundException(CLIENT_NOT_FOUND);
        }
        List<ClientNote> notes = slice.noteIds().isEmpty() ? List.of() : repository.findByIdIn(slice.noteIds());
        Map<UUID, NoteBookingContext> contexts = contextsOf(notes);
        Map<UUID, AuthorName> authors = assembler.authorNames(notes);
        List<ClientNoteResponse> items = notes.stream()
                .filter(n -> contexts.containsKey(n.getBookingId()))
                .sorted(newestFirst(contexts))
                .map(n -> assembler.toResponse(n, contexts.get(n.getBookingId()), authors,
                        policy.isEditable(actorId, role, n.getAuthorUserId(), contexts.get(n.getBookingId()))))
                .toList();
        List<ClientNoteAuthorResponse> authorList = items.stream().map(ClientNoteResponse::author).distinct().toList();
        return new ClientNotesListResponse(items, authorList, viewerRole);
    }

    /** @return the booking's salon id when the viewer reads salon-wide (OWNER / ADMIN), {@code null} for a master */
    private UUID requireBlockAccess(UUID actorId, Role role, NoteBookingContext booking) {
        if (role == Role.SALON_OWNER || role == Role.SALON_ADMIN) {
            if (booking.salonId() == null) {
                throw new ForbiddenException(ACCESS_DENIED);
            }
            authz.enforceCanManageSalon(actorId, booking.salonId());
            return booking.salonId();
        }
        policy.requirePerformingMaster(actorId, booking);
        return null;
    }

    // ── writes ──

    /** D8 — sets the note text only (photos untouched); creates the note on the first non-blank text (D4 window). */
    public ClientNoteResponse saveText(UUID actorId, Role role, UUID bookingId, String rawText, Long version) {
        NoteBookingContext booking = writableBooking(actorId, role, bookingId);
        ClientNote saved = inWriteTx(() -> {
            ClientNote existing = loadChecked(actorId, role, booking, version, true);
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
    public ClientNoteResponse addPhoto(UUID actorId, Role role, UUID bookingId, MultipartFile file, Long version) {
        NoteBookingContext booking = writableBooking(actorId, role, bookingId);
        ClientNote existing = loadChecked(actorId, role, booking, version, false);
        requirePhotoSlot(existing);
        photoStore.requireEnabled();
        SniffedUpload upload = photoStore.validate(file);

        UUID noteId = existing != null ? existing.getId() : UUID.randomUUID();
        ClientNotePhotoStore.Stored blob = photoStore.put(noteId, upload);
        ClientNote saved;
        try {
            saved = inWriteTx(() -> {
                ClientNote current = loadChecked(actorId, role, booking, version, true);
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
    public ClientNoteResponse deletePhoto(UUID actorId, Role role, UUID bookingId, UUID photoId, Long version) {
        NoteBookingContext booking = writableBooking(actorId, role, bookingId);
        ClientNote saved = inWriteTx(() -> {
            ClientNote note = loadChecked(actorId, role, booking, version, false);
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
    public void delete(UUID actorId, Role role, UUID bookingId) {
        writableBooking(actorId, role, bookingId);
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
    //   * First-note CREATE:  1 SHARED client (registered booking only) -> 2 SHARED master -> salon row FOR SHARE (salon
    //                         booking; deactivateSalon holds it FOR NO KEY UPDATE, order salon -> bookings -> notes) -> 4 booking
    //                         FOR SHARE (re-read). NO users-row lock up front: it would wait while holding the users lock and
    //                         cycle with deactivateSalon / master self-delete. The FK key-share on author_user_id is taken at insert.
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

    /**
     * Phase 624 (D8, CLI-123) — deletes every note of {@code salonId} (the salon is deleted; the {@code salons} row is only
     * deactivated, so the FK cascade never fires) and hands the photo keys to the after-commit purger. Master departures
     * and account deletions do NOT come here: those notes stay. Joins the caller's transaction (lock order 5, notes last).
     */
    @Transactional
    public int deleteForSalon(UUID salonId) {
        int deleted = 0;
        // Bounded: ordered batches of DELETE_CHUNK, never a lock-all. The salon row is already locked by the caller.
        List<UUID> batch = repository.lockNotesBySalonIdBatch(salonId, DELETE_CHUNK);
        while (!batch.isEmpty()) {
            int erased = eraseLocked(batch);
            deleted += erased;
            if (erased == 0) {
                break;
            }
            batch = repository.lockNotesBySalonIdBatch(salonId, DELETE_CHUNK);
        }
        return deleted;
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
    private ClientNote loadChecked(UUID actorId, Role role, NoteBookingContext booking, Long version,
                                   boolean lockBooking) {
        ClientNote existing = repository.findByBookingId(booking.bookingId()).orElse(null);
        if (existing == null) {
            if (version != null) {
                throw new ClientNoteException(Code.CLIENT_NOTE_CONFLICT);
            }
            NoteBookingContext current = lockBooking ? lockedBooking(booking) : booking;
            if (lockBooking) {
                // the locked re-read: a salon delete / rotation / deactivation that committed meanwhile makes the caller
                // no longer the writer -> 404, nothing saved (D1)
                policy.requireWriter(actorId, role, current);
            }
            if (!policy.canCreate(current, clock.instant())) {
                throw new ClientNoteException(Code.CLIENT_NOTE_NOT_WRITABLE);
            }
        } else if (!isAuthor(actorId, existing) || version == null || version != existing.getVersion().longValue()) {
            throw new ClientNoteException(Code.CLIENT_NOTE_CONFLICT);
        }
        return existing;
    }

    /** Create-path locks in the global order client -> master -> salon (salon bookings) -> booking row (see the retention section), then the re-read. */
    private NoteBookingContext lockedBooking(NoteBookingContext booking) {
        if (booking.clientId() != null) {
            repository.lockClientShared(booking.clientId());
        }
        repository.lockMasterShared(booking.masterId());
        if (booking.salonId() != null) {
            repository.lockSalonShared(booking.salonId());
        }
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

    private NoteBookingContext writableBooking(UUID actorId, Role role, UUID bookingId) {
        NoteBookingContext booking = repository.findBookingContext(bookingId)
                .orElseThrow(() -> new NotFoundException("Booking not found"));
        policy.requireWriter(actorId, role, booking);
        return booking;
    }

    private static ClientRef refOf(NoteBookingContext booking) {
        return booking.clientId() != null
                ? new ClientRef.Registered(booking.clientId()) : new ClientRef.GuestAnchor(booking.bookingId());
    }

    private static boolean isAuthor(UUID actorId, ClientNote note) {
        return actorId.equals(note.getAuthorUserId());
    }

    /** Result of the readable-notes statement: up to {@code limit} note ids, the total, and whether the client is in scope. */
    private record NoteSlice(List<UUID> noteIds, long total, boolean inScope) {
        static final NoteSlice OUT_OF_SCOPE = new NoteSlice(List.of(), 0, false);
    }

    /**
     * The viewer's readable notes about the client, newest booking first, capped at {@code limit}: ONE statement that
     * reuses the client card's visit predicate (CLI-99 identity incl. attached LINK/STAFF bookings). {@code salonId}
     * {@code null} = a master's own notes (author filtered in SQL); else the salon-wide set, the admin without the
     * owner's own notes (D2). The block read treats "no identity in scope" as an empty set, the list as 404.
     */
    private NoteSlice readableSlice(UUID actorId, Role role, ClientRef ref, UUID salonId, int limit) {
        ClientScope scope = salonId != null ? scopeResolver.forSalon(salonId, null)
                : scopeResolver.forMasterMe(actorId, role);
        List<ClientNoteRowProjection> rows = switch (scope) {
            case ClientScope.MasterScope(UUID masterId, UUID ignoredSalonId) -> switch (ref) {
                case ClientRef.Registered(UUID userId) ->
                        repository.findReadableNotesOfUser(masterId, userId, actorId, limit);
                case ClientRef.GuestAnchor(UUID anchorId) ->
                        repository.findReadableNotesOfGuest(masterId, anchorId, actorId, limit);
            };
            case ClientScope.SalonScope(UUID scopedSalonId, UUID ignoredMasterId) -> {
                boolean hideOwnerNotes = role != Role.SALON_OWNER; // fail closed: only the owner reads the owner's notes
                yield switch (ref) {
                    case ClientRef.Registered(UUID userId) -> hideOwnerNotes
                            ? repository.findReadableNotesOfUserInSalonWithoutOwner(scopedSalonId, userId, limit)
                            : repository.findReadableNotesOfUserInSalon(scopedSalonId, userId, limit);
                    case ClientRef.GuestAnchor(UUID anchorId) -> hideOwnerNotes
                            ? repository.findReadableNotesOfGuestInSalonWithoutOwner(scopedSalonId, anchorId, limit)
                            : repository.findReadableNotesOfGuestInSalon(scopedSalonId, anchorId, limit);
                };
            }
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
