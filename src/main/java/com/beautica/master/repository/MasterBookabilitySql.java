package com.beautica.master.repository;

import java.util.regex.Pattern;

/**
 * The ONE SQL definition of "a structurally bookable master" (MAS-02) — locked product decision
 * 2026-10-05: a master is bookable when they offer at least one active service AND have a schedule;
 * a salon is bookable when at least one of its active masters is. This is the cheap STRUCTURAL rule:
 * it never walks the free-slot calendar (a master who is merely fully booked right now passes).
 * It is the visibility verdict for search suggestions, favourites and the home rail.
 *
 * <p><b>Search and the public salon roster no longer use it as their verdict (SRCH-30, SRCH-31,
 * SAL-09, 2026-11-18).</b> There it is only the cheap PRE-filter that narrows the candidate set
 * ({@code SearchService} candidate queries, {@code MasterRepository#findBookableIdsBySalonId});
 * membership is then decided by the strict free-slot verdict
 * ({@code StrictBookableResolver} → {@code BookingMasterService#computeBookableAssignmentIds} /
 * the salon catalogue's batch gate). Every strictly bookable master also passes this predicate, so
 * the pre-filter can never hide a bookable master.
 *
 * <p><b>Wider horizon, still a cheap pre-filter (730 days).</b> The pre-filter now passes a schedule that starts
 * up to two years out, so the strict resolver can meet a master whose first {@code NO_SCHEDULE}-free date is far
 * from today. That costs nothing per day: the batched gate's lazy day view jumps to the first dated row
 * ({@code SpanBoundedDays#firstScheduledIndex}: earliest template {@code valid_from}, override or extra-hours
 * date) instead of folding the ~700 leading {@code NO_SCHEDULE} dates, and a master with no row at all in the
 * horizon is skipped before any fold ({@code SpanBoundedDays#longestPossibleSpan} is exactly zero). Pinned by
 * {@code SalonCatalogueBatchLoadIT} cases 15c/15d/15g.
 *
 * <h3>What counts as a schedule</h3>
 * Override beats template beats gap ({@code MasterScheduleService#foldDates}), so both sources are
 * represented, each over the booking horizon {@code [today, today + 730]}:
 * <ul>
 *   <li><b>Template arm</b> — a {@code weekly_schedules} row whose validity range overlaps the
 *       horizon AND that carries at least one working hour: a {@code working_intervals} row
 *       (INTERVAL weekday) or a {@code working_interval_times} row (EXPLICIT_TIMES weekday, V84).
 *       An empty template ({@code {"days":[]}} is reachable over the API) is NOT a schedule.</li>
 *   <li><b>Override arm</b> — a future {@code CUSTOM_HOURS} {@code schedule_exceptions} row inside
 *       the horizon with at least one {@code schedule_exception_intervals} /
 *       {@code schedule_exception_times} row. Matched POSITIVELY on {@code CUSTOM_HOURS} (never
 *       {@code <> 'DAY_OFF'}), so a future non-working kind is inert here.</li>
 * </ul>
 * There is no soft-delete on any of these tables (deletion is a real {@code DELETE}), and
 * cross-midnight intervals cannot exist: {@code chk_interval_order} / {@code chk_exc_interval_order}
 * pin {@code end_time > start_time} at the DB level.
 *
 * <p>"Today" is the Europe/Kyiv civil date, BOUND as the {@value #TODAY_PARAM} parameter from the
 * application clock ({@code ScheduleDateMath#today()}) — never read from the database clock. Bare
 * {@code CURRENT_DATE} resolves against the JDBC session zone (UTC on Railway), and even the
 * Kyiv-spelled {@code CURRENT_TIMESTAMP} form reads the DB clock while the strict slot verdict reads
 * the app's {@code kyivClock}: binding the date makes both halves of the bookability contract agree
 * on what "today" is, and lets a fixed {@code Clock} pin it in tests. Every query that splices a
 * form below must bind {@link #TODAY_PARAM}; dynamic callers use {@link #referencesToday} to decide.
 * Guarded by {@code SalonSearchTodayResolutionIT}.
 *
 * <h3>What counts as offering a service</h3>
 * An active {@code master_services} row on an active {@code service_definitions} row the master's
 * CURRENT context owns: a salon-attached master's definition must be SALON-owned by that same salon,
 * a salon-less (independent) master's must be INDEPENDENT_MASTER-owned by that master. A stale
 * cross-owner assignment (a master who moved between solo practice and a salon) never counts —
 * the same ownership rule {@code MasterServiceRepository#findBookableAssignmentDurationsByMasterIds} applies
 * to the strict verdict.
 *
 * <h3>Forms</h3>
 * {@code @Query} values must be compile-time constants, so each form is assembled from constant
 * chunks around an alias and exposed per alias the static queries use; dynamic builders call the
 * {@code String}-returning methods. Every form below is built from the same chunks, so they cannot
 * drift. Internal aliases ({@code ws}, {@code wi}, {@code wit}, {@code se}, {@code sei}, {@code sxt},
 * {@code bms}, {@code bsd}, {@code bkm}) are subquery-scoped; the correlated master alias must not be
 * one of them.
 */
public final class MasterBookabilitySql {

    private MasterBookabilitySql() {
        // static SQL-fragment holder
    }

    /**
     * Name of the bound Europe/Kyiv civil date every form below reads — see the class Javadoc for why
     * it is bound from the app clock and never read from the database clock.
     */
    public static final String TODAY_PARAM = "bookableToday";

    /**
     * The bound "today" operand. Deliberately a BARE parameter compared directly against a date
     * column, never {@code CAST(:p AS date)} nor {@code :p + n}: a bare comparison lets Postgres type
     * the parameter from the column whatever the binder sends (Hibernate binds a {@code LocalDate} as
     * an untyped JDBC date), and keeps the fragments free of the {@code CAST(:p …)} idiom the dynamic
     * builders forbid. The horizon arithmetic therefore sits on the COLUMN side
     * ({@code col - 730 <= today} ⇔ {@code col <= today + 730}).
     */
    private static final String KYIV_TODAY = ":" + TODAY_PARAM;

    /**
     * Aliases the dynamic builders accept: a lower-case SQL identifier of at most 16 characters. The
     * alias is spliced into SQL text, so anything else — quotes, spaces, operators, comments — is a
     * programming error, rejected loudly rather than emitted.
     */
    private static final Pattern ALIAS = Pattern.compile("^[a-z][a-z0-9_]{0,15}$");

    /** Horizon in days — {@code BookingWindow.DEFAULT_MAX_DAYS_AHEAD} (730 = 2 years), spelled as a literal so
     *  every form below stays a compile-time constant usable in a {@code @Query}. It is the CEILING of
     *  {@code app.booking.max-days-ahead} (validated {@code @Max}), so this pre-filter is always a superset of
     *  the strict verdict that reads the configured value. Pinned equal by {@code MasterBookabilitySqlTest}. */
    static final int HORIZON_DAYS = 730;

    // Plain strings, not text blocks: a text block strips the trailing space before its closing
    // delimiter, and every chunk here is spliced mid-line. Each public form starts with a space so
    // it can follow a text block that ends in "AND" (whose trailing space was likewise stripped).
    private static final String SCHEDULE_HEAD = " (EXISTS (SELECT 1 FROM weekly_schedules ws\n"
            + "                      WHERE ws.master_id = ";
    private static final String SCHEDULE_MID = ".id\n"
            + "                        AND ws.valid_from - " + HORIZON_DAYS + " <= " + KYIV_TODAY + "\n"
            + "                        AND (ws.valid_to IS NULL OR ws.valid_to >= " + KYIV_TODAY + ")\n"
            + "                        AND (EXISTS (SELECT 1 FROM working_intervals wi WHERE wi.schedule_id = ws.id)\n"
            + "                             OR EXISTS (SELECT 1 FROM working_interval_times wit WHERE wit.schedule_id = ws.id)))\n"
            + "             OR EXISTS (SELECT 1 FROM schedule_exceptions se\n"
            + "                         WHERE se.master_id = ";
    private static final String SCHEDULE_TAIL = ".id\n"
            + "                           AND se.date >= " + KYIV_TODAY + "\n"
            + "                           AND se.date - " + HORIZON_DAYS + " <= " + KYIV_TODAY + "\n"
            + "                           AND se.kind = 'CUSTOM_HOURS'\n"
            + "                           AND (EXISTS (SELECT 1 FROM schedule_exception_intervals sei WHERE sei.exception_id = se.id)\n"
            + "                                OR EXISTS (SELECT 1 FROM schedule_exception_times sxt WHERE sxt.exception_id = se.id)))\n"
            // B562 Scope 8: the third arm — a future extra-hours row inside the horizon with at least one window
            // or time. No DAY_OFF anti-join: a DAY_OFF override write deletes the date's extras (B561 D7).
            + "             OR EXISTS (SELECT 1 FROM schedule_extra_hours seh\n"
            + "                         WHERE seh.master_id = ";
    private static final String SCHEDULE_EXTRAS_TAIL = ".id\n"
            + "                           AND seh.date >= " + KYIV_TODAY + "\n"
            // Horizon on the COLUMN side, like every other arm: `seh.date <= :today + 730` does not type-check
            // (the bare bind is untyped, Postgres reads `$1 + 730` as integer: "date <= integer"), and the
            // CAST(:p AS date) fix is forbidden in these fragments (SearchServiceTest). The predicate stays
            // index-assisted on the leading master_id of uq_schedule_extra_hours_master_date.
            + "                           AND seh.date - " + HORIZON_DAYS + " <= " + KYIV_TODAY + "\n"
            + "                           AND (EXISTS (SELECT 1 FROM schedule_extra_hours_intervals sehi WHERE sehi.extra_id = seh.id)\n"
            + "                                OR EXISTS (SELECT 1 FROM schedule_extra_hours_times seht WHERE seht.extra_id = seh.id))))\n";

    private static final String OFFERS_HEAD = " EXISTS (SELECT 1 FROM master_services bms\n"
            + "                     JOIN service_definitions bsd ON bsd.id = bms.service_def_id AND bsd.is_active = true\n"
            + "                     WHERE bms.is_active = true\n"
            + "                       AND bms.master_id = ";
    private static final String OFFERS_OWNER_SALON = ".id\n"
            + "                       AND ((";
    private static final String OFFERS_OWNER_SALON_TAIL = ".salon_id IS NOT NULL AND bsd.owner_type = 'SALON' AND bsd.owner_id = ";
    private static final String OFFERS_OWNER_INDEPENDENT = ".salon_id)\n"
            + "                         OR (";
    private static final String OFFERS_OWNER_INDEPENDENT_TAIL =
            ".salon_id IS NULL AND bsd.owner_type = 'INDEPENDENT_MASTER' AND bsd.owner_id = ";
    private static final String OFFERS_TAIL = ".id)))\n";

    private static final String SALON_HEAD = " EXISTS (SELECT 1 FROM masters bkm\n"
            + "                     WHERE bkm.salon_id = ";
    private static final String SALON_TAIL = ".id\n"
            + "                       AND bkm.is_active = true\n"
            + "                       AND "
            + OFFERS_HEAD + "bkm" + OFFERS_OWNER_SALON + "bkm" + OFFERS_OWNER_SALON_TAIL + "bkm"
            + OFFERS_OWNER_INDEPENDENT + "bkm" + OFFERS_OWNER_INDEPENDENT_TAIL + "bkm" + OFFERS_TAIL
            + "  AND " + SCHEDULE_HEAD + "bkm" + SCHEDULE_MID + "bkm" + SCHEDULE_TAIL + "bkm" + SCHEDULE_EXTRAS_TAIL
            + "            )\n";

    // ── compile-time constant forms (for @Query bodies) ─────────────────────────────────────

    /** Schedule predicate for the search price lateral's master alias {@code mad}. */
    public static final String HAS_SCHEDULE_MAD = SCHEDULE_HEAD + "mad" + SCHEDULE_MID + "mad" + SCHEDULE_TAIL + "mad" + SCHEDULE_EXTRAS_TAIL;

    /** Schedule predicate for the salon-search bookable-service gate's master alias {@code mmq}. */
    public static final String HAS_SCHEDULE_MMQ = SCHEDULE_HEAD + "mmq" + SCHEDULE_MID + "mmq" + SCHEDULE_TAIL + "mmq" + SCHEDULE_EXTRAS_TAIL;

    /** Schedule predicate for the salon-search name-preview lateral's master alias {@code mm2}. */
    public static final String HAS_SCHEDULE_MM2 = SCHEDULE_HEAD + "mm2" + SCHEDULE_MID + "mm2" + SCHEDULE_TAIL + "mm2" + SCHEDULE_EXTRAS_TAIL;

    /** Bookable-master predicate (offers + schedule) for a master aliased {@code m}. */
    public static final String BOOKABLE_MASTER_M =
            OFFERS_HEAD + "m" + OFFERS_OWNER_SALON + "m" + OFFERS_OWNER_SALON_TAIL + "m"
                    + OFFERS_OWNER_INDEPENDENT + "m" + OFFERS_OWNER_INDEPENDENT_TAIL + "m" + OFFERS_TAIL
                    + "  AND " + SCHEDULE_HEAD + "m" + SCHEDULE_MID + "m" + SCHEDULE_TAIL + "m" + SCHEDULE_EXTRAS_TAIL;

    /** Bookable-salon predicate (at least one active bookable master) for a salon aliased {@code s}. */
    public static final String BOOKABLE_SALON_S = SALON_HEAD + "s" + SALON_TAIL;

    // ── dynamic forms (for StringBuilder query builders) ────────────────────────────────────

    /**
     * The schedule predicate (no leading {@code AND}) correlated to the master aliased
     * {@code masterAlias}.
     */
    public static String hasSchedule(String masterAlias) {
        requireAlias(masterAlias);
        return SCHEDULE_HEAD + masterAlias + SCHEDULE_MID + masterAlias + SCHEDULE_TAIL + masterAlias + SCHEDULE_EXTRAS_TAIL;
    }

    /**
     * The full bookable-master predicate — offers ≥1 active, correctly-owned service AND has a
     * schedule — (no leading {@code AND}) correlated to the master aliased {@code masterAlias}.
     * Does NOT test {@code is_active}; every caller already filters active masters.
     */
    public static String bookableMaster(String masterAlias) {
        requireAlias(masterAlias);
        return OFFERS_HEAD + masterAlias + OFFERS_OWNER_SALON + masterAlias + OFFERS_OWNER_SALON_TAIL
                + masterAlias + OFFERS_OWNER_INDEPENDENT + masterAlias + OFFERS_OWNER_INDEPENDENT_TAIL
                + masterAlias + OFFERS_TAIL
                + "  AND " + hasSchedule(masterAlias);
    }

    /**
     * The bookable-salon predicate — at least one ACTIVE master of the salon satisfies
     * {@link #bookableMaster} — (no leading {@code AND}) correlated to the salon aliased
     * {@code salonAlias}.
     */
    public static String bookableSalon(String salonAlias) {
        requireAlias(salonAlias);
        return SALON_HEAD + salonAlias + SALON_TAIL;
    }

    /**
     * True when {@code sql} splices any form above and therefore needs {@link #TODAY_PARAM} bound —
     * for dynamic builders whose fragments are optional. Binding a parameter the query does not
     * declare is an error in Hibernate, so callers bind it only when this holds.
     */
    public static boolean referencesToday(String sql) {
        return sql.contains(":" + TODAY_PARAM);
    }

    private static void requireAlias(String alias) {
        if (alias == null || !ALIAS.matcher(alias).matches()) {
            throw new IllegalArgumentException("Illegal SQL alias for a bookability fragment");
        }
    }
}
