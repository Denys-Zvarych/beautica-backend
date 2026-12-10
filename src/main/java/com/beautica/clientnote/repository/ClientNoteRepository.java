package com.beautica.clientnote.repository;

import com.beautica.clientnote.entity.ClientNote;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Phase 622 — data access for client notes. Every finder is UNSCOPED: the service proves ownership first (Anti-Bug
 * §E4). Collection finders fetch the photos in the same statement (§E2); there is no non-graph twin (§E1).
 */
public interface ClientNoteRepository extends JpaRepository<ClientNote, UUID> {

    @EntityGraph(attributePaths = "photos")
    Optional<ClientNote> findByBookingId(UUID bookingId);

    /** PK lookup with the photos in the same statement (the write transaction's managed row). */
    @Override
    @EntityGraph(attributePaths = "photos")
    Optional<ClientNote> findById(UUID id);

    /** The notes with these ids (bounded by the SQL cap of the notes page), photos fetched. */
    @EntityGraph(attributePaths = "photos")
    List<ClientNote> findByIdIn(Collection<UUID> ids);

    /**
     * The viewer's readable notes about a REGISTERED client in the master scope: newest booking first, at most
     * {@code limit}, with the total and the scope flag on every row (see {@link ClientNoteSql}).
     */
    @Query(value = ClientNoteSql.USER_NOTES, nativeQuery = true)
    List<ClientNoteRowProjection> findReadableNotesOfUser(
            @Param("masterId") UUID masterId, @Param("userId") UUID userId, @Param("authorId") UUID authorId,
            @Param("limit") int limit);

    /** Same for a GUEST identified by an anchor booking. */
    @Query(value = ClientNoteSql.GUEST_NOTES, nativeQuery = true)
    List<ClientNoteRowProjection> findReadableNotesOfGuest(
            @Param("masterId") UUID masterId, @Param("bookingId") UUID bookingId, @Param("authorId") UUID authorId,
            @Param("limit") int limit);

    /** Phase 624 (D5) — the SALON-wide notes of a registered client for the OWNER (every note of the salon). */
    @Query(value = ClientNoteSql.SALON_USER_NOTES, nativeQuery = true)
    List<ClientNoteRowProjection> findReadableNotesOfUserInSalon(
            @Param("salonId") UUID salonId, @Param("userId") UUID userId, @Param("limit") int limit);

    /** Same for the ADMIN: without the notes whose booking's master row is the owner's. */
    @Query(value = ClientNoteSql.SALON_USER_NOTES_WITHOUT_OWNER, nativeQuery = true)
    List<ClientNoteRowProjection> findReadableNotesOfUserInSalonWithoutOwner(
            @Param("salonId") UUID salonId, @Param("userId") UUID userId, @Param("limit") int limit);

    @Query(value = ClientNoteSql.SALON_GUEST_NOTES, nativeQuery = true)
    List<ClientNoteRowProjection> findReadableNotesOfGuestInSalon(
            @Param("salonId") UUID salonId, @Param("bookingId") UUID bookingId, @Param("limit") int limit);

    @Query(value = ClientNoteSql.SALON_GUEST_NOTES_WITHOUT_OWNER, nativeQuery = true)
    List<ClientNoteRowProjection> findReadableNotesOfGuestInSalonWithoutOwner(
            @Param("salonId") UUID salonId, @Param("bookingId") UUID bookingId, @Param("limit") int limit);

    /** Booking facts for the ownership / window / identity rules, one statement, {@code null} row when unknown. */
    @Query("""
            SELECT new com.beautica.clientnote.repository.NoteBookingContext(
                   b.id, m.id, mu.id, m.masterType, b.salon.id, b.status, b.startsAt, c.id, b.guestPhone,
                   b.guestPiiAnonymisedAt, b.clientDetachedAt, sd.name, sd.category, m.isActive, m.salon.id,
                   m.detachedFirstName, m.detachedLastName, COALESCE(bs.isActive, TRUE))
              FROM Booking b
              JOIN b.master m
              LEFT JOIN b.salon bs
              LEFT JOIN m.user mu
              LEFT JOIN b.client c
              JOIN b.masterService ms
              JOIN ms.serviceDefinition sd
             WHERE b.id = :bookingId
            """)
    Optional<NoteBookingContext> findBookingContext(@Param("bookingId") UUID bookingId);

    /** Same shape for a set of bookings (the notes list). */
    @Query("""
            SELECT new com.beautica.clientnote.repository.NoteBookingContext(
                   b.id, m.id, mu.id, m.masterType, b.salon.id, b.status, b.startsAt, c.id, b.guestPhone,
                   b.guestPiiAnonymisedAt, b.clientDetachedAt, sd.name, sd.category, m.isActive, m.salon.id,
                   m.detachedFirstName, m.detachedLastName, COALESCE(bs.isActive, TRUE))
              FROM Booking b
              JOIN b.master m
              LEFT JOIN b.salon bs
              LEFT JOIN m.user mu
              LEFT JOIN b.client c
              JOIN b.masterService ms
              JOIN ms.serviceDefinition sd
             WHERE b.id IN :bookingIds
            """)
    List<NoteBookingContext> findBookingContexts(@Param("bookingIds") Collection<UUID> bookingIds);

    /** Display names of note authors (one statement for the whole page). */
    @Query("""
            SELECT new com.beautica.clientnote.repository.AuthorName(u.id, u.firstName, u.lastName)
              FROM User u WHERE u.id IN :userIds
            """)
    List<AuthorName> findAuthorNames(@Param("userIds") Collection<UUID> userIds);

    @Query("SELECT COUNT(p) > 0 FROM ClientNotePhoto p WHERE p.objectKey = :objectKey")
    boolean existsPhotoKey(@Param("objectKey") String objectKey);

    // ── retention (D11). Lock order of every note path is documented at the top of ClientNoteService's retention section.
    // The notes (and ONLY the notes — never the client's/master's booking rows) are row-locked: FOR UPDATE conflicts with
    // the FOR KEY SHARE a concurrent photo insert takes on its parent, so every photo key is read after the lock. The lock
    // is taken ORDER BY n.id (Postgres locks in output order), so two overlapping runs cannot deadlock. Each query returns
    // the ids of the note-bearing bookings — the caller reuses them for the key read and the delete, so the notes are not
    // re-joined to bookings. A first note (no row yet to lock) is fenced by the advisory locks below, not by booking rows.
    // Each query fuses a transaction-local 3 s lock_timeout (same shape as SalonRepository#findByIdForUpdate): a wait
    // longer than that aborts with 55P03 (→ 409) instead of parking the erase transaction. ──

    @Query(value = """
            SELECT n.booking_id FROM (SELECT set_config('lock_timeout', '3s', true)) lock_cfg
              CROSS JOIN client_notes n
             WHERE n.booking_id IN (:bookingIds) ORDER BY n.id FOR UPDATE OF n
            """, nativeQuery = true)
    List<UUID> lockNotesByBookingIdIn(@Param("bookingIds") Collection<UUID> bookingIds);

    @Query(value = """
            SELECT n.booking_id FROM (SELECT set_config('lock_timeout', '3s', true)) lock_cfg
              CROSS JOIN client_notes n JOIN bookings b ON b.id = n.booking_id
             WHERE b.client_id = :clientId ORDER BY n.id FOR UPDATE OF n
            """, nativeQuery = true)
    List<UUID> lockNotesByClientId(@Param("clientId") UUID clientId);

    @Query(value = """
            SELECT n.booking_id FROM (SELECT set_config('lock_timeout', '3s', true)) lock_cfg
              CROSS JOIN client_notes n JOIN bookings b ON b.id = n.booking_id
             WHERE b.master_id = :masterId ORDER BY n.id FOR UPDATE OF n
            """, nativeQuery = true)
    List<UUID> lockNotesByMasterId(@Param("masterId") UUID masterId);

    // ── create path (first-note race, CLI-110): SHARED advisory locks on the SAME keys the erase / master self-delete take
    // EXCLUSIVELY — the per-client key (salt 1, BookingRepository#acquireClientAdvisoryLockWithTimeout) and the per-master
    // key (salt 0, BookingRepository#acquireAdvisoryLockWithTimeout). A first-note create waits for a running erase (and an
    // erase waits for an in-flight create), so no note appears mid-erase. Many creates share the lock without blocking each
    // other. Transaction-scoped; each fuses the 3 s lock_timeout. Taken client → master (the documented global order). ──

    @Query(value = """
            SELECT 1 FROM (
                SELECT set_config('lock_timeout', '3s', true),
                       pg_advisory_xact_lock_shared(hashtextextended(CAST(:clientId AS text), 1))
            ) sub
            """, nativeQuery = true)
    Integer lockClientShared(@Param("clientId") UUID clientId);

    @Query(value = """
            SELECT 1 FROM (
                SELECT set_config('lock_timeout', '3s', true),
                       pg_advisory_xact_lock_shared(hashtextextended(CAST(:masterId AS text), 0))
            ) sub
            """, nativeQuery = true)
    Integer lockMasterShared(@Param("masterId") UUID masterId);

    /**
     * Create path: share-locks the booking row so a guest anonymisation claim (its UPDATE holds the row) waits; the caller
     * then re-reads it. Registered-client / master erases are fenced by the advisory locks above instead.
     */
    @Query(value = "SELECT b.id FROM bookings b WHERE b.id = :bookingId FOR SHARE", nativeQuery = true)
    List<UUID> lockBookingForCreate(@Param("bookingId") UUID bookingId);

    /**
     * Phase 624 (D8) — one ordered batch of a deleted salon's notes, row-locked (lock order 5). NO lock_timeout is set here
     * on purpose: it is transaction-local and the caller ({@code deactivateSalon}) keeps running after this; the salon
     * row is already locked and its bookings declined, so the only possible wait is a concurrent note write's last moments.
     */
    @Query(value = """
            SELECT n.booking_id FROM client_notes n
             WHERE n.salon_id = :salonId ORDER BY n.id LIMIT :batch FOR UPDATE OF n
            """, nativeQuery = true)
    List<UUID> lockNotesBySalonIdBatch(@Param("salonId") UUID salonId, @Param("batch") int batch);

    /**
     * Phase 624 (D8) — create path for a SALON booking: share-locks the salon row BEFORE the booking row (order salon ->
     * bookings -> notes, the one {@code SalonService#deactivateSalon} takes). Its {@code FOR NO KEY UPDATE} on the salon row
     * conflicts with this {@code FOR SHARE} (a note insert's own FK key-share would not), so a first note either commits
     * before the salon delete (and is swept by it) or waits and then sees {@code is_active = false} on the re-read (404).
     */
    @Query(value = "SELECT s.id FROM salons s WHERE s.id = :salonId FOR SHARE", nativeQuery = true)
    List<UUID> lockSalonShared(@Param("salonId") UUID salonId);

    @Query("SELECT p.objectKey FROM ClientNotePhoto p WHERE p.note.bookingId IN :bookingIds")
    List<String> findPhotoKeysByBookingIdIn(@Param("bookingIds") Collection<UUID> bookingIds);

    /** Bulk delete; the photo rows go with their note through the {@code ON DELETE CASCADE} FK. */
    @Modifying
    @Query("DELETE FROM ClientNote n WHERE n.bookingId IN :bookingIds")
    int deleteByBookingIdIn(@Param("bookingIds") Collection<UUID> bookingIds);
}
