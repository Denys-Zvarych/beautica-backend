package com.beautica.review.repository;

/**
 * B589 (CLI-104, BOOK-90) — SQL fragments of the review-account wall. A master is a review provider when its OWN user
 * or its salon's owner carries {@code users.is_review_account} (the one rule of {@code ReviewAccountWall}); a
 * cross-provider read (guest-phone ratings, comments) keeps only reviews whose author master is on the viewer's side.
 * All fragments are compile-time constants so they can sit inside {@code @Query} annotations.
 */
public final class ReviewSideSql {

    private ReviewSideSql() {
    }

    private static final String HEAD = "COALESCE((SELECT (COALESCE(smu.is_review_account, FALSE)"
            + " OR COALESCE(sso.is_review_account, FALSE))"
            + " FROM masters sm LEFT JOIN users smu ON smu.id = sm.user_id"
            + " LEFT JOIN salons sms ON sms.id = sm.salon_id LEFT JOIN users sso ON sso.id = sms.owner_id"
            + " WHERE sm.id = ";
    private static final String TAIL = "), FALSE)";
    private static final String OF_BOOKING_HEAD = "(SELECT sb.master_id FROM bookings sb WHERE sb.id = ";

    /**
     * Uncorrelated set of every review-provider master id (own user OR salon owner flagged), driven by the tiny flagged
     * user set (partial index {@code ix_users_is_review_account}): planned once as a hashed subplan, so a per-row
     * {@code b.master_id IN (...)} costs a hash probe, not a subquery per bookings row.
     */
    public static final String FLAGGED_MASTERS =
            "(SELECT fm.id FROM masters fm WHERE fm.user_id IN (SELECT fu.id FROM users fu WHERE fu.is_review_account)"
            + " UNION SELECT sm2.id FROM masters sm2 JOIN salons fs ON fs.id = sm2.salon_id"
            + " WHERE fs.owner_id IN (SELECT fo.id FROM users fo WHERE fo.is_review_account))";

    /** Scalar boolean: is the master of {@code bookings b} (the enclosing row) a review provider. */
    public static final String SIDE_OF_BOOKING_ROW_MASTER = HEAD + "b.master_id" + TAIL;

    /** Scalar boolean: is the master of {@code bookings rb} (a visit item inside a subquery) a review provider. */
    public static final String SIDE_OF_VISIT_ITEM_MASTER = HEAD + "rb.master_id" + TAIL;

    /** Scalar boolean: is the author master of {@code client_reviews cr} a review provider. */
    public static final String SIDE_OF_REVIEW_AUTHOR = HEAD + "cr.author_master_id" + TAIL;

    /** Scalar boolean: the side of the master of the booking bound as {@code :bookingId}. */
    public static final String SIDE_OF_BOUND_BOOKING = HEAD + OF_BOOKING_HEAD + ":bookingId)" + TAIL;

    /** Scalar boolean: the side of the master of the booking {@code p.anchor_booking_id} (the list's page row). */
    public static final String SIDE_OF_PAGE_ANCHOR = HEAD + OF_BOOKING_HEAD + "p.anchor_booking_id)" + TAIL;

    /** Predicate for a query over {@code client_reviews cr}: author on the side of the bound {@code :bookingId}. */
    public static final String AUTHOR_ON_BOUND_BOOKING_SIDE =
            "   AND " + SIDE_OF_REVIEW_AUTHOR + " = " + SIDE_OF_BOUND_BOOKING + "\n";

    /** The list's variant: author on the side of the page row's anchor booking. */
    public static final String AUTHOR_ON_PAGE_ANCHOR_SIDE =
            "   AND " + SIDE_OF_REVIEW_AUTHOR + " = " + SIDE_OF_PAGE_ANCHOR + "\n";

    /** Bind name of the in-memory review-provider master id array (B590 discovery side predicate). */
    public static final String REVIEW_MASTER_IDS_PARAM = "reviewMasterIds";

    /** Bind name of the in-memory review-salon id array (B590 discovery side predicate). */
    public static final String REVIEW_SALON_IDS_PARAM = "reviewSalonIds";

    /**
     * B590 (SRCH-34/35) — discovery side predicate over a master alias (appended inside a WHERE chain), built from the
     * registry's BOUND id array — no subplan, no NULL-fragile {@code NOT IN}. A review viewer keeps only masters inside
     * the array; a real viewer keeps masters outside it, and when nothing is flagged ({@code anyFlagged == false}) the
     * real side emits <b>nothing</b>, so a real viewer runs the exact pre-B590 SQL.
     */
    public static String discoverySideOfMaster(String masterAlias, boolean reviewViewer, boolean anyFlagged) {
        return side(masterAlias, REVIEW_MASTER_IDS_PARAM, reviewViewer, anyFlagged);
    }

    /** B590 — the same predicate over a salon alias, bound to the review-salon id array. */
    public static String discoverySideOfSalon(String salonAlias, boolean reviewViewer, boolean anyFlagged) {
        return side(salonAlias, REVIEW_SALON_IDS_PARAM, reviewViewer, anyFlagged);
    }

    private static String side(String alias, String param, boolean reviewViewer, boolean anyFlagged) {
        if (reviewViewer) {
            return "AND " + alias + ".id = ANY(:" + param + ") ";
        }
        return anyFlagged ? "AND NOT (" + alias + ".id = ANY(:" + param + ")) " : "";
    }
}
