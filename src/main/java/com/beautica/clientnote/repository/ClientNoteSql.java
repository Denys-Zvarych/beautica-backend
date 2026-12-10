package com.beautica.clientnote.repository;

/**
 * Phase 622 (CLI-108/109) — the tail of the two "viewer's readable notes about one client" statements. The head is
 * {@code ClientCardSql.VISIT_BOOKINGS_*}: the client card's own identity predicate (CLI-99), so the notes reads share it
 * instead of forking it. The author filter, the order and the cap live here, in SQL.
 *
 * <p>One row per note (newest booking first, tie booking id) carrying {@code total} = COUNT(*) OVER () of ALL the
 * viewer's readable notes (computed before the LIMIT), plus {@code clientInScope} = the client has a visit in scope.
 * Always at least one row (an empty page is one row with a null note id), so the scope flag and total always travel.
 * Binds: :masterId, :userId | :bookingId, :authorId, :limit.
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

    static final String USER_NOTES = com.beautica.client.provider.repository.ClientCardSql.VISIT_BOOKINGS_USER_MASTER
            + NOTE_PAGE;
    static final String GUEST_NOTES = com.beautica.client.provider.repository.ClientCardSql.VISIT_BOOKINGS_GUEST_MASTER
            + NOTE_PAGE;
}
