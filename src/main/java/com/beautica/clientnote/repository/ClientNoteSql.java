package com.beautica.clientnote.repository;

/**
 * Phase 622 (CLI-108/109) — the tail of the two "viewer's readable notes about one client" statements. The head is
 * {@code ClientCardSql.VISIT_BOOKINGS_*}: the client card's own identity predicate (CLI-99), so the notes reads share it
 * instead of forking it. The author filter, the order and the cap live here, in SQL.
 *
 * <p>One row per note (newest booking first, tie booking id) carrying {@code total} = COUNT(*) OVER () of ALL the
 * viewer's readable notes (computed before the LIMIT), plus {@code clientInScope} = the client has a visit in scope.
 * Always at least one row (an empty page is one row with a null note id), so the scope flag and total always travel.
 * Binds: :masterId, :userId | :bookingId, :authorId, :limit (salon variants: :salonId instead of :masterId, no :authorId).
 */
final class ClientNoteSql {

    private ClientNoteSql() {
    }

    static final String NOTE_PAGE = """
            SELECT p.note_id AS noteId, COALESCE(p.total, 0) AS total,
                   EXISTS (SELECT 1 FROM scoped) AS clientInScope
              FROM (SELECT 1) one
              LEFT JOIN (SELECT n.id AS note_id, n.booking_id AS booking_id, nb.starts_at AS starts_at,
                                COUNT(*) OVER () AS total
                           FROM visit_bookings vb
                           JOIN client_notes n ON n.booking_id = vb.id
                           JOIN bookings nb ON nb.id = n.booking_id
                          WHERE n.author_user_id = :authorId
                          ORDER BY nb.starts_at DESC, n.booking_id DESC
                          LIMIT :limit) p ON TRUE
             ORDER BY p.starts_at DESC, p.booking_id DESC
            """;

    /**
     * Phase 624 (D2, D5) — the salon-wide page: every note of the salon's visits of this client, newest booking first.
     * Two constant statements: the OWNER reads all (no {@code masters} join); the ADMIN never sees the owner's own notes
     * (the booking's master row {@code master_type}, stable after the author account is gone) — joined on this path only.
     * {@code total} counts the same filtered set.
     */
    private static final String SALON_NOTE_PAGE_HEAD = """
            SELECT p.note_id AS noteId, COALESCE(p.total, 0) AS total,
                   EXISTS (SELECT 1 FROM scoped) AS clientInScope
              FROM (SELECT 1) one
              LEFT JOIN (SELECT n.id AS note_id, n.booking_id AS booking_id, nb.starts_at AS starts_at,
                                COUNT(*) OVER () AS total
                           FROM visit_bookings vb
                           JOIN client_notes n ON n.booking_id = vb.id
                           JOIN bookings nb ON nb.id = n.booking_id
            """;
    private static final String SALON_NOTE_PAGE_ADMIN_JOIN = """
                           JOIN masters nm ON nm.id = nb.master_id
            """;
    private static final String SALON_NOTE_PAGE_WHERE = """
                          WHERE n.salon_id = :salonId
            """;
    private static final String SALON_NOTE_PAGE_ADMIN_FILTER = """
                            AND nm.master_type <> 'SALON_OWNER'
            """;
    private static final String SALON_NOTE_PAGE_TAIL = """
                          ORDER BY nb.starts_at DESC, n.booking_id DESC
                          LIMIT :limit) p ON TRUE
             ORDER BY p.starts_at DESC, p.booking_id DESC
            """;

    private static final String SALON_NOTE_PAGE_OWNER =
            SALON_NOTE_PAGE_HEAD + SALON_NOTE_PAGE_WHERE + SALON_NOTE_PAGE_TAIL;
    private static final String SALON_NOTE_PAGE_ADMIN = SALON_NOTE_PAGE_HEAD + SALON_NOTE_PAGE_ADMIN_JOIN
            + SALON_NOTE_PAGE_WHERE + SALON_NOTE_PAGE_ADMIN_FILTER + SALON_NOTE_PAGE_TAIL;

    static final String SALON_USER_NOTES =
            com.beautica.client.provider.repository.ClientCardSql.VISIT_BOOKINGS_USER_SALON + SALON_NOTE_PAGE_OWNER;
    static final String SALON_USER_NOTES_WITHOUT_OWNER =
            com.beautica.client.provider.repository.ClientCardSql.VISIT_BOOKINGS_USER_SALON + SALON_NOTE_PAGE_ADMIN;
    static final String SALON_GUEST_NOTES =
            com.beautica.client.provider.repository.ClientCardSql.VISIT_BOOKINGS_GUEST_SALON + SALON_NOTE_PAGE_OWNER;
    static final String SALON_GUEST_NOTES_WITHOUT_OWNER =
            com.beautica.client.provider.repository.ClientCardSql.VISIT_BOOKINGS_GUEST_SALON + SALON_NOTE_PAGE_ADMIN;

    static final String USER_NOTES = com.beautica.client.provider.repository.ClientCardSql.VISIT_BOOKINGS_USER_MASTER
            + NOTE_PAGE;
    static final String GUEST_NOTES = com.beautica.client.provider.repository.ClientCardSql.VISIT_BOOKINGS_GUEST_MASTER
            + NOTE_PAGE;
}
