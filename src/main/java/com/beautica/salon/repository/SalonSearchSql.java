package com.beautica.salon.repository;

import java.util.List;
import com.beautica.search.service.NormalizedSearchQuery;
import com.beautica.master.repository.MasterBookabilitySql;

/**
 * The <b>single</b> definition of the salon free-text ({@code q}) SQL, shared by
 * the two code paths that filter salons by {@code q}:
 *
 * <ol>
 *   <li>the <b>static</b> projection queries in {@link SalonRepository} (six SQL
 *       bodies, one per location/price overload), assembled by concatenating the
 *       {@code STATIC_*} fragments below around a one-line location predicate;</li>
 *   <li>the <b>dynamic</b> per-service-filtered builder in
 *       {@code SearchService.buildSalonSearchSql}, which appends
 *       {@link #dynamicQGroupPredicate(List, int)} and
 *       {@link #dynamicMatchedNamesPredicate(String, List, int)}.</li>
 * </ol>
 *
 * <h3>Single-query pagination (perf audit 2026-07-29)</h3>
 * The static bodies used to be Spring Data {@code Page} queries: a data statement
 * plus a hand-written {@code countQuery}, <b>both</b> carrying the full correlated
 * group {@code EXISTS}, so every free-text salon search evaluated it twice
 * (measured surcharge 15–40 % on the already-slower salon path). They now mirror
 * the master path and the dynamic builder instead: ONE statement carrying
 * {@code COUNT(*) OVER()} — Postgres computes window functions before
 * {@code LIMIT}, so the full filtered count rides along in every paged row — and
 * {@code LIMIT :limit OFFSET :offset} bound <em>inside</em> the derived table
 * {@code t}. The inner {@code LIMIT} is what actually restores the post-{@code LIMIT}
 * property the {@code pn} / {@code mnq} laterals were always documented to have and
 * never had (see {@link #STATIC_MATCHED_NAMES_LATERAL}). Both changes require
 * dropping {@code Page<>} for {@code List<>}: a Spring Data {@code Pageable} can
 * express neither an inner {@code LIMIT} nor a windowed count.</p>
 *
 * <h3>Why this class exists (defect E)</h3>
 * The two paths were hand-written copies and they <b>drifted</b>: the static
 * path gated the service-name branch on the bookable-master {@code EXISTS}
 * ("an active master of this salon actually performs this service"), the
 * dynamic path did not. That silently violated the locked domain rule —
 * <em>a salon's client-visible offering is only what an active master
 * performs; orphan salon services are hidden everywhere</em> — the moment a
 * request combined {@code q} with {@code serviceTypeSlugs} and the dynamic
 * builder took over. Both forms are now derived from the same
 * {@link #BOOKABLE_SERVICE_MATCH_HEAD} body, so an edit cannot desynchronise
 * them again.
 *
 * <h3>Group-scoped token matching (the {@code q} semantics)</h3>
 * A salon matches {@code q} when <b>every</b> token is satisfied by the salon
 * name <em>or by one single bookable service</em> — the <em>same</em> service
 * for all service-satisfied tokens:
 *
 * <pre>
 *   matches(salon) :=  ( &forall; token : token matches s.name )
 *                   OR ( &exist; bookable service sdq of this salon :
 *                        &forall; token : token matches s.name OR sdq.name )
 * </pre>
 *
 * The second disjunct subsumes the first whenever the salon has at least one
 * bookable service; the first is kept so a salon with <em>no</em> bookable
 * service is still findable by its own name. Because the salon name is re-tested
 * inside the {@code EXISTS}, a mixed query such as
 * {@code "Aura манікюр"} (one token by salon name, one by a service) still
 * matches — a naive "all tokens must hit one service" form would not.
 *
 * <p><b>What this replaced.</b> The predicate used to be emitted <em>per
 * token</em> and ANDed at the salon level
 * ({@code AND (s.name ILIKE :qN OR EXISTS(… sdq.name ILIKE :qN))} once per
 * token). Tokens could then be satisfied by <em>different</em> services of the
 * same salon: {@code q=Ботокс для волосся} matched a salon offering
 * «Ботокс вій» <em>plus</em> «Щастя для волосся», which jointly contain all
 * three tokens while neither is the service the user asked for. Measured on the
 * local demo dataset: 30 salons returned, of which 4 were such cross-service
 * false positives.</p>
 *
 * <p><b>No redundant per-token pre-filter here (measured).</b> The master path
 * (see {@code SearchService.appendQPredicate}) additionally emits the old
 * per-token predicates as a logically implied, index-servable pre-filter,
 * because on {@code users}/{@code service_definitions} they collapse into
 * <em>hashed</em> sub-plans that the V98 {@code idx_service_definitions_name_trgm}
 * trigram index serves, cutting the candidate set before the exact group
 * {@code EXISTS} runs. The salon {@code EXISTS} is correlated on
 * {@code sdq.owner_id = s.id} and is served by
 * {@code ux_service_def_owner_type_duration_name_active} (V233) — never by the trigram index,
 * in <em>any</em> formulation — so a pre-filter here only adds three more
 * per-row sub-plan evaluations. The two forms are semantically identical (the
 * per-token predicate is strictly implied by the group predicate), so this is a pure
 * plan choice, not a behaviour difference.
 *
 * <p><b>The numbers that used to be quoted here are withdrawn, not updated.</b> This
 * paragraph carried "group-only 5.3 ms / 6 246 shared buffers vs pre-filter + group
 * 7.4 ms / 7 813 buffers" for {@code q=Ботокс для волосся}. Those were measured
 * against the <em>Spring Data {@code Pageable}</em> shape of these queries — a data
 * statement plus a separate {@code countQuery}, both carrying the full correlated
 * group {@code EXISTS}, with the {@code LIMIT} applied at the OUTERMOST level so the
 * {@code pn} / {@code mnq} laterals ran over the whole candidate set. The
 * single-query rewrite (see the class Javadoc) changed all three of those properties,
 * so the figures no longer describe either side of the comparison and cannot be
 * reconciled with the current plan — they are removed rather than restated, because a
 * stale measurement that still reads as current is worse than none. The
 * <em>qualitative</em> conclusion is unchanged and is what this decision rests on: the
 * salon {@code EXISTS} is correlated on {@code sdq.owner_id = s.id} and cannot be
 * served by a trigram index in any formulation, so a per-token pre-filter here can
 * only add work. Re-measure both arms in one session against one plan before quoting
 * a delta again.</p>
 *
 * <h3>Why two forms and not one string</h3>
 * The static queries are Spring Data {@code @Query} annotations: their value
 * must be a compile-time constant, and an absent token has to be expressed as a
 * null-gated {@code CAST(:qN AS text) IS NULL OR …} branch because a fixed SQL
 * body cannot drop a parameter. The dynamic builder appends a predicate only
 * when the token exists, so it must NOT emit the {@code CAST(:p …)} idiom (the
 * builder deliberately binds typed objects — {@code SearchServiceTest} asserts
 * the generated SQL contains no {@code "CAST(:"}). Only the wrapper differs;
 * the semantic body — including the bookable-master gate — is defined once.
 *
 * <h3>The ONE sanctioned asymmetry: the category disjunct</h3>
 * The dynamic form carries a {@code sdq.category IN (:qcat…)} disjunct (free-text
 * search by <em>category display name</em>); the static form does not, because a
 * {@code @Query} body declares a fixed bind arity and cannot express a
 * variable-length {@code IN} list. This is <b>not</b> defect-E drift, because the two
 * forms are never both eligible for the same input: {@code SearchService.searchSalons}
 * routes to the dynamic builder whenever the query resolved to any category, so the
 * static form is only ever reached with an empty category set — where the disjunct is
 * the empty string and the two forms are byte-identical again. The whole safety of
 * this arrangement rests on that dispatch condition; see
 * {@link #dynamicQGroupPredicate(List, int)}.
 *
 * <h3>Alias contract</h3>
 * The predicate forms assume the salon row is aliased {@code s}. That holds in
 * the static queries' inner derived table and in the
 * dynamic builder's inner Top-N ({@code FROM salons s}). The matched-names
 * lateral instead correlates to the <em>outer derived table</em> aliased
 * {@code t} (post-{@code LIMIT}), so it reads {@code t.id} / {@code t.name}.
 * The fragments introduce their own aliases {@code sdq} / {@code msq} /
 * {@code mmq} / {@code sd4} / {@code mnq}, which must not collide with the
 * surrounding query.
 */
public final class SalonSearchSql {

    private SalonSearchSql() {
        // static SQL-fragment holder
    }

    /**
     * Number of {@code :qN} bind parameters the static projection queries
     * declare ({@code :q0} … {@code :q3}).
     *
     * <p><b>Must stay equal to</b>
     * {@code NormalizedSearchQuery.MAX_TOKENS}. The static queries cannot size
     * themselves at runtime, so {@code SearchService} pads the normalised token
     * list out to exactly this many arguments (unused slots bound as
     * {@code null}, which short-circuits their branch to TRUE).</p>
     */
    public static final int STATIC_TOKEN_PARAM_COUNT = 4;

    /**
     * Bind name of the strict-bookable {@code master_services} id array (SRCH-31) every salon search
     * form reads: the static {@code pr} lateral (membership gate + price band), the q gate and the
     * dynamic builder's strict {@code EXISTS}. Bound as a {@code UUID[]} — one bind whatever its size.
     */
    public static final String STRICT_ASSIGNMENT_IDS_PARAM = "strictAssignmentIds";

    /**
     * Tail of the strict assignment membership test, the one definition every search statement uses
     * (both salon forms here and {@code SearchService}): write {@code (<alias>.id} then this.
     *
     * <p>The {@code IS TRUE} is load-bearing (Phase 768). A bare {@code IN (SELECT unnest(...))} in a
     * {@code WHERE} is pulled up into a semi-join inside every correlated sub-query and lateral, so
     * the id list is read and hashed again for every outer row (measured: 12 000 ids, 2 000 salons,
     * 975 ms custom plan / 4 910 ms generic plan). Under {@code IS TRUE} it stays a hashed sub-plan,
     * read once per textual occurrence per statement, in both plan modes. Not {@code = ANY(:ids)}:
     * that hashes only when the array is known at planning time, so a generic plan of the
     * server-side prepared statement scans the list linearly.
     * {@code LocalityDiscoveryPerfHardeningTest} pins the plan shape. JIT is off on the application pool
     * (Phase 768 D6, {@code application.yml}), so the custom plan of the static salon page takes 35 ms.</p>
     */
    public static final String IN_STRICT_ASSIGNMENTS_IS_TRUE =
            " IN (SELECT unnest(:" + STRICT_ASSIGNMENT_IDS_PARAM + "))) IS TRUE ";

    // ── bookable-master gate (alias-parameterised via constant concatenation) ──

    /*
     * The gate: this salon-owned service is performed by at least one ACTIVE
     * master currently attached to THIS salon. `mmq.salon_id = <salon>.id` closes
     * the rotated-master leak (a master who moved to another salon must not keep
     * the old salon's service bookable).
     *
     * Split into three constant chunks so the same body can be re-aliased for the
     * WHERE-clause form (salon `s`, definition `sdq`) and for the post-LIMIT
     * matched-names lateral (salon `t`, definition `sd4`) while remaining a
     * compile-time constant expression, which a @Query value must be.
     */
    private static final String GATE_HEAD =
            "AND EXISTS (SELECT 1 FROM master_services msq "
                    + "JOIN masters mmq ON mmq.id = msq.master_id AND mmq.is_active = true "
                    + "AND mmq.salon_id = ";
    private static final String GATE_MID = ".id WHERE msq.service_def_id = ";
    private static final String GATE_TAIL_STRUCTURAL = ".id AND msq.is_active = true AND "
            + MasterBookabilitySql.HAS_SCHEDULE_MMQ;
    private static final String GATE_TAIL = GATE_TAIL_STRUCTURAL
            // SRCH-31 (2026-11-18): the performing assignment must pass the strict free-slot
            // verdict — a q match is only explained by a service a client can actually book.
            // Hashed sub-plan, id list read once per statement (see IN_STRICT_ASSIGNMENTS_IS_TRUE).
            + " AND (msq.id" + IN_STRICT_ASSIGNMENTS_IS_TRUE + ") ";

    /** Bookable gate for the WHERE-clause form: salon {@code s}, definition {@code sdq}. */
    private static final String BOOKABLE_MASTER_GATE = GATE_HEAD + "s" + GATE_MID + "sdq" + GATE_TAIL;

    /**
     * Structural twin of {@link #BOOKABLE_MASTER_GATE} (no strict id set) — only for the salon
     * search CANDIDATE query, which runs before the strict set exists ({@link #structuralQGroupPredicate}).
     */
    private static final String BOOKABLE_MASTER_GATE_STRUCTURAL =
            GATE_HEAD + "s" + GATE_MID + "sdq" + GATE_TAIL_STRUCTURAL + ") ";

    /** Bookable gate for the matched-names lateral: salon {@code t}, definition {@code sd4}. */
    private static final String BOOKABLE_MASTER_GATE_MATCHED = GATE_HEAD + "t" + GATE_MID + "sd4" + GATE_TAIL;

    /**
     * Correlated {@code EXISTS} over the salon's <em>bookable</em> owned
     * services, up to (but excluding) the per-token conjunction — callers append
     * the token conditions and the closing parenthesis.
     */
    private static final String SERVICE_MATCH_HEAD_PREFIX =
            "EXISTS (SELECT 1 FROM service_definitions sdq "
                    + "WHERE sdq.owner_type = 'SALON' AND sdq.owner_id = s.id AND sdq.is_active = true ";
    private static final String BOOKABLE_SERVICE_MATCH_HEAD =
            SERVICE_MATCH_HEAD_PREFIX + BOOKABLE_MASTER_GATE + "AND ";

    /** {@link #BOOKABLE_SERVICE_MATCH_HEAD} on the structural gate — candidate query only. */
    private static final String STRUCTURAL_SERVICE_MATCH_HEAD =
            SERVICE_MATCH_HEAD_PREFIX + BOOKABLE_MASTER_GATE_STRUCTURAL + "AND ";

    // ── static (@Query) form: null-gated, one branch per bind slot ────────────

    // Each slot is spelled out as a compile-time constant expression — a
    // Spring Data @Query value must be one, so these cannot be generated by a
    // helper method. Only the null-gate wrapper is repeated; the semantic body
    // (BOOKABLE_SERVICE_MATCH_HEAD, incl. the bookable-master gate) is shared,
    // which is what actually drifted before.
    //
    // NAME_ONLY_n  — token n satisfied by the salon name (TRUE when the slot is unbound).
    // WITH_SVC_n   — token n satisfied by the salon name OR by the single service `sdq`.
    private static final String NAME_ONLY_0 =
            "(CAST(:q0 AS text) IS NULL OR s.name ILIKE CAST(:q0 AS text))";
    private static final String NAME_ONLY_1 =
            "(CAST(:q1 AS text) IS NULL OR s.name ILIKE CAST(:q1 AS text))";
    private static final String NAME_ONLY_2 =
            "(CAST(:q2 AS text) IS NULL OR s.name ILIKE CAST(:q2 AS text))";
    private static final String NAME_ONLY_3 =
            "(CAST(:q3 AS text) IS NULL OR s.name ILIKE CAST(:q3 AS text))";

    /**
     * Guard that switches the row-invariant {@code s.name} disjunct <em>inside</em>
     * the correlated {@code EXISTS} on only when the query carries MORE than one
     * token.
     *
     * <h4>Why it is sound</h4>
     * Slots are filled in order, so {@code :q1} is bound iff at least two tokens
     * exist. That left-packing is not merely conventional: it is asserted as a
     * postcondition by {@code SearchService.requireLeftPacked}, invoked from the
     * sole producer of these four values ({@code paddedSalonTokenPatterns}). A
     * future caller that bound {@code :q1} without {@code :q0} would invert this
     * guard silently — dropping the {@code s.name} disjunct from a query that needs
     * it — so it fails loudly there instead. With exactly one token the predicate is
     * {@code s.name ILIKE :q0 OR EXISTS(bookable sdq: s.name ILIKE :q0 OR sdq.name ILIKE :q0)}
     * — the inner {@code s.name ILIKE :q0} is row-invariant, so whenever it is TRUE
     * the leading disjunct has already short-circuited the whole predicate, and
     * whenever it is FALSE it contributes nothing. Removing it is therefore an
     * identity, not an approximation. With two or more tokens the guard is TRUE and
     * the form is byte-identical to before — which it must be, because the inner
     * {@code s.name} re-test is exactly what makes a mixed query such as
     * {@code "Aura манікюр"} (one token by salon name, one by a service) match.
     *
     * <h4>Why it pays</h4>
     * The single-token case is the dominant traffic shape (an incremental search box
     * sends a request per settled keystroke, and every one is single-token until the
     * user types a space). Dropping the disjunct stops the correlated sub-plan
     * re-evaluating a condition that cannot change across the services it walks.
     */
    private static final String MULTI_TOKEN_GUARD = "CAST(:q1 AS text) IS NOT NULL AND ";

    private static final String WITH_SVC_0 =
            "(CAST(:q0 AS text) IS NULL OR (" + MULTI_TOKEN_GUARD
                    + "s.name ILIKE CAST(:q0 AS text)) OR sdq.name ILIKE CAST(:q0 AS text))";
    private static final String WITH_SVC_1 =
            "(CAST(:q1 AS text) IS NULL OR s.name ILIKE CAST(:q1 AS text) OR sdq.name ILIKE CAST(:q1 AS text))";
    private static final String WITH_SVC_2 =
            "(CAST(:q2 AS text) IS NULL OR s.name ILIKE CAST(:q2 AS text) OR sdq.name ILIKE CAST(:q2 AS text))";
    private static final String WITH_SVC_3 =
            "(CAST(:q3 AS text) IS NULL OR s.name ILIKE CAST(:q3 AS text) OR sdq.name ILIKE CAST(:q3 AS text))";

    /**
     * The single group-scoped {@code q} predicate, spliced verbatim into every
     * static salon projection query (data <em>and</em> count).
     *
     * <p>Every {@code :qN} slot must be bound; an unbound slot binds {@code null},
     * whose null gate makes its branch trivially TRUE. Binding
     * {@code (pattern, null, null, null)} therefore reproduces the single-token
     * behaviour, and binding all four {@code null} makes the <em>name-only</em>
     * disjunct unconditionally TRUE — which short-circuits the whole predicate to
     * TRUE without ever touching {@code service_definitions}, i.e. "no {@code q}
     * filter" costs nothing.</p>
     *
     * <p>Leading and trailing newlines let this be concatenated between two
     * text blocks without gluing tokens together.</p>
     */
    public static final String STATIC_Q_GROUP_PREDICATE =
            "\n  AND (\n"
                    + "        (" + NAME_ONLY_0 + " AND " + NAME_ONLY_1
                    + " AND " + NAME_ONLY_2 + " AND " + NAME_ONLY_3 + ")\n"
                    + "     OR " + BOOKABLE_SERVICE_MATCH_HEAD
                    + WITH_SVC_0 + " AND " + WITH_SVC_1
                    + " AND " + WITH_SVC_2 + " AND " + WITH_SVC_3 + ")\n"
                    + "  )\n";

    /**
     * Post-{@code LIMIT} correlated lateral producing {@code matched_names} — the
     * capped, DISTINCT bookable service names of the paged salon that
     * <em>explain</em> the {@code q} match.
     *
     * <p>A service is reported when it (a) satisfies the same group-scoped
     * condition the WHERE clause used, and (b) contributes at least one token
     * <em>through its own name</em>. Condition (b) is what keeps a pure
     * salon-name match (e.g. {@code q=Aura Corner}) from listing an arbitrary
     * alphabetical slice of the salon's whole catalogue: every service trivially
     * satisfies (a) in that case, but none satisfies (b), so
     * {@code matchedServiceNames} is empty and the card falls back to the
     * {@code serviceNames} preview.</p>
     *
     * <p>Condition (b) also doubles as the "no {@code q}" short-circuit: with
     * every slot bound {@code null} the contribution disjunction is
     * {@code NULL} → not TRUE → no rows → {@code array_agg} returns {@code NULL}
     * → an empty list. The leading {@code CAST(:q0 AS text) IS NOT NULL} guard
     * references no column, so Postgres folds it into a <em>one-time filter</em>
     * and skips the sub-plan entirely when no query was supplied (slots are
     * filled in order, so {@code q0} is bound iff any token exists).</p>
     *
     * <p><b>Correlation and cardinality — corrected (perf audit 2026-07-29).</b>
     * This lateral correlates to the outer derived table {@code t}. An earlier
     * revision of this Javadoc concluded from that alone that it "runs for only the
     * ~{@code pageSize} paged rows — never the whole candidate set". <b>That was
     * false while the static queries paged through a Spring Data {@code Pageable}</b>:
     * Spring owned the {@code LIMIT} and appended it to the OUTERMOST block, the
     * planner flattened {@code t}, and the measured plan was
     * {@code Limit → Sort → NestLoop(pr, pn, mnq)} with {@code mnq} at
     * {@code loops=296} for a 20-row page — a 14.8× overcount ({@code q=ння}, 296
     * candidate salons). The claim is true again only because the six static
     * projection queries now bind {@code LIMIT :limit OFFSET :offset} <em>inside</em>
     * {@code t} (mirroring {@code SearchService.buildSalonSearchSql}, which never had
     * the defect). If any caller ever reverts to a {@code Pageable}-driven
     * {@code LIMIT}, this lateral — and the sibling {@code pn} preview — silently
     * expand back to the whole candidate set.</p>
     *
     * <h4>Why there is no {@code ORDER BY} / {@code LIMIT} here</h4>
     * Spring Data decides whether to append its {@link org.springframework.data.domain.Sort}
     * as {@code " order by …"} or {@code ", …"} using
     * {@code QueryUtils.hasOrderByClause}, which compares
     * {@code count(/order\\s+by\\s+/)} against
     * {@code count(/\\([\\s\\S]*order\\s+by\\s[\\s\\S]*\\)/)}. The second pattern is
     * greedy, so it can only ever match <b>once</b> per query. A native query may
     * therefore contain <b>at most one</b> literal {@code ORDER BY}; a second one —
     * even nested inside a lateral — flips the heuristic and Spring emits
     * {@code ") mnq ON true, name asc fetch first ? rows only"}, a hard Postgres
     * syntax error. The one {@code ORDER BY} budget is already spent by the
     * {@code pn} service-name preview lateral. So this aggregate is emitted
     * unordered and unbounded, and {@code SearchService.toMatchedServiceNames}
     * applies the deterministic sort and the {@code SERVICE_NAME_CAP} slice when
     * mapping the row. The set is bounded by the salon's own bookable catalogue
     * and is computed for only the paged rows, so the un-capped aggregate is
     * cheap — and it never reaches the wire.
     */
    public static final String STATIC_MATCHED_NAMES_LATERAL = """

            LEFT JOIN LATERAL (
                SELECT array_agg(DISTINCT sd4.name) AS matched_names
                FROM service_definitions sd4
                WHERE CAST(:q0 AS text) IS NOT NULL
                  AND sd4.owner_type = 'SALON'
                  AND sd4.owner_id = t.id
                  AND sd4.is_active = true
                  """ + BOOKABLE_MASTER_GATE_MATCHED + """

                  AND (CAST(:category AS text) IS NULL OR sd4.category = CAST(:category AS text))
                  AND (sd4.name ILIKE CAST(:q0 AS text)
                    OR sd4.name ILIKE CAST(:q1 AS text)
                    OR sd4.name ILIKE CAST(:q2 AS text)
                    OR sd4.name ILIKE CAST(:q3 AS text))
                  AND (CAST(:q0 AS text) IS NULL OR t.name ILIKE CAST(:q0 AS text) OR sd4.name ILIKE CAST(:q0 AS text))
                  AND (CAST(:q1 AS text) IS NULL OR t.name ILIKE CAST(:q1 AS text) OR sd4.name ILIKE CAST(:q1 AS text))
                  AND (CAST(:q2 AS text) IS NULL OR t.name ILIKE CAST(:q2 AS text) OR sd4.name ILIKE CAST(:q2 AS text))
                  AND (CAST(:q3 AS text) IS NULL OR t.name ILIKE CAST(:q3 AS text) OR sd4.name ILIKE CAST(:q3 AS text))
                ) mnq ON true
            """;

    // ── static (@Query) body fragments ────────────────────────────────────────

    /*
     * The six static overloads differ ONLY in their one-line location predicate and
     * in whether the price band-overlap predicate is present. Everything else used
     * to be copy-pasted twelve times (data + count for each overload) — 700 lines in
     * which the rotated-master correlation, the bookable gate and the category gate
     * had to be kept identical by hand. They are defined once here and concatenated;
     * a @Query value must be a compile-time constant expression, and concatenation
     * of static final Strings is one.
     */

    /**
     * Ceiling of a salon price band: the performing master's effective own range (override) over the
     * definition's. ONE definition for the static projection and the dynamic builder (756 D8) — the dynamic
     * copy once read an own «400–600» range as 400.
     */
    public static final String BAND_CEILING =
            "MAX(CASE WHEN COALESCE(ms.price_type_override, sd.price_type) = 'RANGE' "
                    + "THEN COALESCE(ms.price_max_override, sd.price_max) "
                    + "ELSE COALESCE(ms.price_override, sd.base_price) END)";

    // A salon without reviews holds NULL (never reviewed) or 0.00 (last review removed), both with count 0.
    // Both are "no rating" in every sort (756 D2).
    private static final String RATED_HEAD = "CASE WHEN ";
    private static final String RATED_MID = ".review_count = 0 THEN NULL ELSE ";
    private static final String RATED_TAIL = ".avg_rating END";

    /** The rating a salon is sorted by: its stored average, or NULL when it has no reviews. */
    public static String ratedOnly(String alias) {
        return RATED_HEAD + alias + RATED_MID + alias + RATED_TAIL;
    }

    /**
     * Outer projection + the head of the inner Top-N derived table {@code t}, up to
     * and including the salon-membership gate. Callers append the location predicate, then
     * {@link #STATIC_Q_GROUP_PREDICATE}, optionally {@link #STATIC_PRICE_PREDICATE}, then
     * {@link #STATIC_ORDER_LIMIT_TAIL}.
     *
     * <p>{@code COUNT(*) OVER()} is the single-query pagination window (see the class
     * Javadoc): Postgres evaluates it before the {@code LIMIT} on the same query
     * level, so it reports the FULL filtered count in every paged row and replaces
     * the second {@code countQuery} statement.</p>
     *
     * <p>The {@code pr} price-band lateral stays <em>inside</em> {@code t} because
     * {@code pmin}/{@code pmax} feed the price {@code WHERE} and the {@code ORDER BY}.
     * The two name laterals do not, so they are attached outside — see
     * {@link #STATIC_NAME_PREVIEW_LATERAL}.</p>
     *
     * <h2>Salon membership and the category gate — computed ONCE, by {@code pr} (perf audit
     * 2026-10-05)</h2>
     * <p>A salon is listed only when at least one active master of it performs an active salon
     * service AND has a schedule ({@link MasterBookabilitySql}) — for browse, {@code q} and every
     * filter alike — and, with {@code :category} bound, only when such a service is in that
     * category. The {@code pr} lateral aggregates EXACTLY that row set: active
     * {@code master_services} on an active, salon-owned definition, performed by an active master
     * attached to this salon whose schedule passes {@link MasterBookabilitySql#HAS_SCHEDULE_MAD},
     * narrowed to {@code :category} when bound. So {@code pr.bookable_rows > 0} IS the
     * salon-membership gate ({@code MasterBookabilitySql#bookableSalon}: owner-type SALON and owner
     * = the master's own salon is the same ownership rule) and, with a category, the category gate
     * too. Both used to be separate correlated {@code EXISTS} blocks that re-ran the schedule check
     * for the same masters 2–3 times per candidate salon; folding them into the aggregate the query
     * already computes cut the measured inner Top-N by 25–55 % (5 000 salons / 30 000 masters,
     * {@code EXPLAIN ANALYZE}, result sets proven identical with {@code EXCEPT} both ways for
     * no-category and two categories). The {@code q} gate keeps its own {@code EXISTS}: it matches
     * service NAMES across all categories, which a category-narrowed {@code pr} cannot answer.</p>
     *
     * <h2>The {@code pr} lateral's schedule gate (2026-09-13 audit, H4)</h2>
     * <p>The salon catalogue ({@code ServiceCatalogService#getSalonServiceCatalog}) prices a salon
     * from the hull of its <em>bookable</em> masters' bands: a master whose schedule resolves no
     * effective working day is dropped entirely by
     * {@code SlotCalculationService#filterBookableAssignmentsBatch}, so NONE of their services
     * reach the catalogue (Phase 305 D1, pinned by
     * {@code SalonCatalogueVisibilityIT#should_notBeVisible_when_masterHasNoWorkingHours_pinningD1AsDeliberate}).
     * This lateral had no gate at all, so exactly that master still set the salon's advertised
     * search band — a salon could be found at a price nothing in its catalogue offers.</p>
     *
     * <p>The two-armed {@code EXISTS} narrows the STRUCTURAL half of that divergence — it does not
     * close it, and it is not the only thing SQL could express (see the occupancy paragraph below
     * for what is deliberately left out). A master contributes only if the catalogue's own
     * <em>window</em> predicate could resolve them a working day, and that predicate is
     * <b>override beats template beats gap</b> ({@code MasterScheduleService#foldDates}), so BOTH
     * sources must be represented:</p>
     * <ul>
     *   <li><b>Template arm</b> — mirrors the <em>range</em> half of {@code WeeklyScheduleRepository
     *       #findOverlappingRangeWithIntervalsByMasterIds}: {@code validFrom <= to AND
     *       (validTo IS NULL OR validTo >= from)}, with {@code from = today} and {@code to = today
     *       + }{@code BookingWindow#DEFAULT_MAX_DAYS_AHEAD} (730) — the range
     *       {@code SlotCalculationService#filterBookableAssignmentsBatch} folds over. The
     *       {@code valid_from} upper bound is load-bearing, not decoration:
     *       {@code WeeklyScheduleRequest#validFrom} is only {@code @FutureOrPresent}, so a template
     *       starting in 2030 is reachable over the public API and the catalogue drops it.
     *       <p><b>Both bounds resolve "today" as the <em>Europe/Kyiv</em> civil date, BOUND as
     *       {@code :}{@value MasterBookabilitySql#TODAY_PARAM} from {@code ScheduleDateMath#today()}
     *       (and likewise for the exception arm below) — never bare {@code CURRENT_DATE}, and no
     *       longer the DB clock at all.</b> {@code CURRENT_DATE} resolves against the JDBC session's
     *       {@code TimeZone} (UTC on Railway), so between 00:00 and 03:00 Kyiv the session
     *       date is still <em>yesterday</em> in Kyiv and a master whose template expired
     *       yesterday-Kyiv kept pricing the salon (shipped in PR #125, caught only by a 21:22Z CI
     *       run). The intermediate fix spelled {@code (CURRENT_TIMESTAMP AT TIME ZONE
     *       'Europe/Kyiv')::date}, which got the zone right but still read the DATABASE clock while
     *       the catalogue half of this contract reads the app's {@code kyivClock}; binding the
     *       date from the same {@code Clock} makes the two halves agree by construction and lets a
     *       fixed {@code Clock} pin it. Every {@code @Query} that splices this head therefore
     *       declares the parameter. {@code SalonSearchTodayResolutionIT} pins that no SQL
     *       now-source survives in any bookability form and that the bound value is the Kyiv civil
     *       date of the app clock at every quarter-hour of four reference days; case 22 of
     *       {@code SalonSearchPriceBandIT} stays the end-to-end behavioural proof. <b>CI must still
     *       never be pinned to {@code TZ=Europe/Kyiv}.</b></p>
     *       <p><b>Working hours are required (bookability decision 2026-10-05).</b> The arm also
     *       demands at least one {@code working_intervals} OR {@code working_interval_times} row on
     *       the template — both, because an {@code EXPLICIT_TIMES} weekday (V84) has zero
     *       {@code working_intervals}. An empty template ({@code {"days":[]}}) is no longer a
     *       schedule, closing the gap this paragraph used to pin as deliberate. The predicate lives
     *       in {@link MasterBookabilitySql} and is the SAME one the salon-level membership gate, the
     *       category gate, the name previews and favourites apply.</p></li>
     *   <li><b>Exception arm</b> — a master with ZERO {@code weekly_schedules} rows but a future
     *       working {@code schedule_exceptions} row (a {@code CUSTOM_HOURS} override) IS bookable
     *       and DOES reach the catalogue, because the override branch of the fold never consults a
     *       template. Without this arm such a master would be dropped from {@code pr}; if they were
     *       the salon's only master, {@code pr.pmin}/{@code pr.pmax} would go NULL and
     *       {@link #STATIC_PRICE_PREDICATE} would then filter the salon out of EVERY price-bounded
     *       search on NULL semantics — a silent omission strictly worse than the divergence this
     *       gate set out to narrow. {@code idx_schedule_exceptions_master (master_id, date)} (V4)
     *       covers it.
     *       <p><b>Matched POSITIVELY on {@code CUSTOM_HOURS}, never negatively on
     *       {@code <> 'DAY_OFF'} (2026-09-13 cycle-3 audit, A3).</b> The negative form was
     *       fail-OPEN on the enum: today {@code ScheduleExceptionKind} has exactly two constants
     *       and V71's {@code chk_exc_kind} pins the column to the same pair, so the two forms are
     *       equivalent — but the instant a third, NON-working kind is added (vacation, sick leave,
     *       a closure), every master holding one would silently re-enter the price hull and could
     *       set a salon's advertised band from a master nobody can book. The positive form admits
     *       only the kind that is actually bookable, so a new kind is inert here until someone
     *       deliberately adds it. {@code ScheduleExceptionKindLedgerTest} pins the enum's exact
     *       constant set so a third kind turns RED and forces this predicate to be revisited.</p></li>
     * </ul>
     * <p>The {@code OR} between the two arms blocks sublink pull-up, so Postgres evaluates them as
     * per-row subplans rather than one hashed semi-join; the recorded {@code EXPLAIN (ANALYZE,
     * BUFFERS)} plans for this lateral live in {@code docs/backend-phases/} (Phase 315 perf
     * appendix).</p>
     *
     * <p><b>The OCCUPANCY half is now closed by the strict id gate (SRCH-31, 2026-11-18).</b> The
     * catalogue's gate also walks the free-slot calendar — day-off overrides, CONFIRMED bookings
     * filling a day, {@code EXPLICIT_TIMES} whose declared times have all elapsed — over a 730-day
     * window, per master, in Java. That walk is still not re-implemented in SQL: {@code SearchService}
     * resolves it up front through {@code StrictBookableResolver} (the catalogue's own
     * {@code filterBookableAssignmentsBatch} verdict, cached per master) and binds the surviving
     * {@code master_services} ids as {@code :strictAssignmentIds}. The {@link #IN_STRICT_ASSIGNMENTS_IS_TRUE}
     * test (the id list is read once per statement, not once per salon) then makes
     * {@code pr.bookable_rows > 0} a strict membership gate and prices the band from bookable
     * assignments only, so a fully occupied salon leaves search instead of keeping its band
     * ({@code SalonSearchPriceBandIT} pins the new rule; the previous deliberate-divergence pin was
     * inverted with this change).</p>
     */
    public static final String STATIC_PROJECTION_HEAD = """
            SELECT t.id           AS id,
                   t.name         AS name,
                   t.city_id      AS city_id,
                   t.district_id  AS district_id,
                   t.avatar_url   AS avatar_url,
                   t.price_min    AS price_min,
                   t.price_max    AS price_max,
                   pn.pnames      AS service_names,
                   t.street       AS street,
                   t.building_no  AS building_no,
                   t.location_note AS location_note,
                   mnq.matched_names AS matched_service_names,
                   t.avg_rating   AS avg_rating,
                   t.review_count AS review_count,
                   t.total_count  AS total_count
            FROM (
                SELECT s.id           AS id,
                       s.name         AS name,
                       s.city_id      AS city_id,
                       s.district_id  AS district_id,
                       s.avatar_url   AS avatar_url,
                       pr.pmin        AS price_min,
                       pr.pmax        AS price_max,
                       s.street       AS street,
                       s.building_no  AS building_no,
                       s.location_note AS location_note,
                       s.avg_rating   AS avg_rating,
                       s.review_count AS review_count,
                       COUNT(*) OVER() AS total_count
                FROM salons s
                LEFT JOIN LATERAL (
                    SELECT MIN(COALESCE(ms.price_override, sd.base_price)) AS pmin,
                           """ + BAND_CEILING + """
                            AS pmax,
                           COUNT(*) AS bookable_rows
                    FROM master_services ms
                    JOIN service_definitions sd ON sd.id = ms.service_def_id AND sd.is_active = true
                    JOIN masters mad ON mad.id = ms.master_id AND mad.is_active = true AND mad.salon_id = s.id
                    WHERE sd.owner_type = 'SALON'
                      AND sd.owner_id = s.id
                      AND ms.is_active = true
                      AND """ + MasterBookabilitySql.HAS_SCHEDULE_MAD + """
                      AND (ms.id""" + IN_STRICT_ASSIGNMENTS_IS_TRUE + """
                      AND (CAST(:category AS text) IS NULL OR sd.category = CAST(:category AS text))
                ) pr ON true
                WHERE s.is_active = true
                  AND pr.bookable_rows > 0
            """;

    // ── the ONE ORDER BY definition, re-aliased for the inner and outer levels ────
    //
    // The inner Top-N (STATIC_ORDER_LIMIT_TAIL) and the outer restatement
    // (STATIC_OUTER_ORDER_BY) MUST stay column-for-column identical: a LEFT JOIN LATERAL
    // does not preserve the inner ordering, so the outer ORDER BY is what the client
    // actually receives, while the inner one decides WHICH rows the page contains. If they
    // drift, the page holds the right rows in the wrong order — a wrong-page-order bug with
    // NO failing test, because every count, total and membership assertion still passes.
    // They were two hand-maintained text blocks; they are now one definition, split into
    // constant chunks so each level can substitute its own price expressions
    // (pr.pmin/pr.pmax vs t.price_min/t.price_max) and row alias (s vs t) while staying a
    // compile-time constant expression, which a @Query value must be. Same technique, and
    // same reason, as GATE_HEAD/GATE_MID/GATE_TAIL above.
    private static final String ORDER_BY_HEAD =
            "            ORDER BY CASE WHEN CAST(:sortMode AS text) = 'PRICE_ASC' THEN ";
    private static final String ORDER_BY_MID =
            " END ASC NULLS LAST,\n"
                    + "                     CASE WHEN CAST(:sortMode AS text) = 'PRICE_DESC' THEN ";
    private static final String ORDER_BY_TAIL = " END DESC NULLS LAST,\n                     ";
    // RATING_DESC: rating, count. REVIEWS_DESC: count, rating. Price sorts leave all three NULL.
    private static final String ORDER_BY_REVIEWS_FIRST =
            "CASE WHEN CAST(:sortMode AS text) = 'REVIEWS_DESC' THEN ";
    private static final String ORDER_BY_REVIEWS_FIRST_END =
            ".review_count END DESC NULLS LAST,\n                     "
                    + "CASE WHEN CAST(:sortMode AS text) IN ('RATING_DESC', 'REVIEWS_DESC') THEN " + RATED_HEAD;
    private static final String ORDER_BY_REVIEWS_SECOND =
            " END DESC NULLS LAST,\n                     CASE WHEN CAST(:sortMode AS text) = 'RATING_DESC' THEN ";
    private static final String ORDER_BY_REVIEWS_SECOND_END =
            ".review_count END DESC NULLS LAST,\n                     ";
    private static final String ORDER_BY_NAME = ".name COLLATE \"uk-x-icu\", ";
    private static final String ORDER_BY_ID = ".id\n";

    /** District-primary location predicate for the inner Top-N. */
    public static final String STATIC_DISTRICT_PREDICATE = "      AND s.district_id = :districtId\n";

    /** City-level location predicate for the inner Top-N. */
    public static final String STATIC_CITY_PREDICATE = "      AND s.city_id = :cityId\n";

    /** Price band-overlap predicate — spliced in only by the price-bound overloads. */
    public static final String STATIC_PRICE_PREDICATE = """
                  AND (CAST(:minPrice AS numeric) IS NULL OR pr.pmax >= CAST(:minPrice AS numeric))
                  AND (CAST(:maxPrice AS numeric) IS NULL OR pr.pmin <= CAST(:maxPrice AS numeric))
            """;

    /**
     * Closes the inner Top-N: the allow-listed {@code ORDER BY} and the
     * {@code LIMIT}/{@code OFFSET} that make {@code t} at most one page wide before
     * the name laterals are joined.
     *
     * <h4>Why the ordering is a CASE and not three query bodies</h4>
     * The sort is one of three shapes and the caller supplies it as an enum, but a
     * {@code @Query} value is a compile-time constant, so it cannot branch. Binding
     * the enum <em>name</em> and selecting the sort key with a {@code CASE} keeps ONE
     * body per overload instead of eighteen. The caller's raw text never reaches the
     * SQL — {@code :sortMode} is bound from {@code SearchSort.name()}, and an
     * unrecognised value simply leaves both {@code CASE}s NULL and falls through to
     * the {@code name}/{@code id} tiebreaker, so it is injection-safe and total.
     *
     * <p>Non-selected branches evaluate to NULL for every row, which ties and defers
     * to {@code s.name} (Ukrainian collation), {@code s.id}. {@code NULLS LAST} is explicit on both so a salon with
     * no priced service sorts last in either direction rather than flipping with the
     * direction default.</p>
     *
     * <p>This is not a plan regression: the previous form applied Spring Data's
     * {@code Sort} to the OUTERMOST block over the flattened candidate set, so the
     * static path never had an index-ordered Top-N to lose. It gains one bound sort
     * over ≤ pageSize+offset rows instead.</p>
     */
    public static final String STATIC_ORDER_LIMIT_TAIL =
            "    " + ORDER_BY_HEAD + "pr.pmin" + ORDER_BY_MID + "pr.pmin" + ORDER_BY_TAIL
                    + ORDER_BY_REVIEWS_FIRST + "s" + ORDER_BY_REVIEWS_FIRST_END + "s" + RATED_MID + "s" + RATED_TAIL
                    + ORDER_BY_REVIEWS_SECOND + "s" + ORDER_BY_REVIEWS_SECOND_END
                    + "s" + ORDER_BY_NAME + "s" + ORDER_BY_ID
                    + "                LIMIT :limit OFFSET :offset\n"
                    + "            ) t\n";

    /**
     * Post-{@code LIMIT} {@code pnames} preview lateral — the capped DISTINCT
     * bookable service names shown on the card when no {@code q} explains the match.
     * Correlated to {@code t.id}; now genuinely post-{@code LIMIT} because
     * {@link #STATIC_ORDER_LIMIT_TAIL} bounds {@code t}.
     *
     * <p>This lateral owns the query's ONE permitted literal {@code ORDER BY} budget
     * under Spring Data's {@code Sort}-append heuristic — see
     * {@link #STATIC_MATCHED_NAMES_LATERAL}. That budget no longer binds now that the
     * static queries take no {@code Pageable} (Spring appends nothing, so the
     * heuristic never runs), but the constraint is retained rather than relaxed:
     * re-introducing a {@code Pageable} would silently re-arm it.</p>
     */
    public static final String STATIC_NAME_PREVIEW_LATERAL = """
            LEFT JOIN LATERAL (
                SELECT array_agg(z.name) AS pnames
                  FROM (SELECT DISTINCT sd2.name AS name
                        FROM service_definitions sd2
                        WHERE sd2.owner_type = 'SALON'
                          AND sd2.owner_id = t.id
                          AND sd2.is_active = true
                          AND EXISTS (SELECT 1 FROM master_services ms2
                                      JOIN masters mm2 ON mm2.id = ms2.master_id AND mm2.is_active = true AND mm2.salon_id = t.id
                                      WHERE ms2.service_def_id = sd2.id AND ms2.is_active = true
                                        AND """ + MasterBookabilitySql.HAS_SCHEDULE_MM2 + """
                                        AND (ms2.id""" + IN_STRICT_ASSIGNMENTS_IS_TRUE + """
                                      )
                          AND (CAST(:category AS text) IS NULL OR sd2.category = CAST(:category AS text))
                        ORDER BY sd2.name
                        LIMIT 3) z) pn ON true
            """;

    /**
     * Outer {@code ORDER BY}, restated on {@code t} because a {@code LEFT JOIN
     * LATERAL} does not preserve the inner ordering. Over the already-bounded
     * ≤ pageSize rows.
     *
     * <p>Column-for-column identical to {@link #STATIC_ORDER_LIMIT_TAIL} <b>by
     * construction, not by hand</b>: both are assembled from the same
     * {@code ORDER_BY_*} chunks with only the price expressions
     * ({@code pr.pmin} → {@code t.price_min}) and
     * the row alias ({@code s} → {@code t}) substituted. The two used to be separate
     * text blocks — see the {@code ORDER_BY_HEAD} comment for what silent drift
     * between them would have cost.</p>
     */
    public static final String STATIC_OUTER_ORDER_BY =
            ORDER_BY_HEAD + "t.price_min" + ORDER_BY_MID + "t.price_min" + ORDER_BY_TAIL
                    + ORDER_BY_REVIEWS_FIRST + "t" + ORDER_BY_REVIEWS_FIRST_END + "t" + RATED_MID + "t" + RATED_TAIL
                    + ORDER_BY_REVIEWS_SECOND + "t" + ORDER_BY_REVIEWS_SECOND_END
                    + "t" + ORDER_BY_NAME + "t" + ORDER_BY_ID;

    // ── dynamic (StringBuilder) form: emitted only for tokens that exist ──────

    /**
     * The {@code " OR <alias>.category IN (:qcat0, …)"} disjunct — the category half
     * of free-text search — or the <b>empty string</b> when the query matched no
     * platform category.
     *
     * <h4>Why the empty case matters more than the non-empty one</h4>
     * Returning {@code ""} makes every fragment below <em>byte-identical</em> to its
     * pre-fix form for any query that did not name a category, which is the
     * overwhelming majority of traffic. That is the query-plan protection: the hot
     * path is not merely "equivalent", it is the same SQL string, so it hits the same
     * server-side plan cache entry and cannot regress. Only a query that actually
     * named a category pays for the extra disjunct.
     *
     * <p>{@code categoryCount} is bounded by the number of approved+active
     * {@code platform_categories} rows (admin-gated reference data, a couple of
     * dozen) — never by anything the caller can inflate through query text.
     *
     * <p><b>Bind-name contract:</b> the {@code qcat} prefix must stay equal to
     * {@code SearchService.Q_CATEGORY_PARAM_PREFIX}, which binds these slots. The
     * same split-brain applies to {@code :qN} / {@code SearchService.Q_PARAM_PREFIX}
     * and exists for the same reason — a {@code @Query} value must be a compile-time
     * constant, so this class cannot import the constant.
     */
    private static String categoryDisjunct(String alias, int categoryCount) {
        if (categoryCount <= 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder(" OR ").append(alias).append(".category IN (");
        for (int i = 0; i < categoryCount; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(":qcat").append(i);
        }
        return sb.append(")").toString();
    }

    /**
     * The one name condition of both dynamic builders (salon and master, SRCH-60):
     * {@code column ILIKE :qN}, or {@code column ILIKE ANY (:qN)} when the token carries an
     * apostrophe. In the second case {@code :qN} is bound to a {@code String[]} holding the
     * pattern in every apostrophe form; without an apostrophe the SQL text is unchanged.
     */
    public static String nameMatches(String column, int index, String token) {
        String param = ":q" + index;
        return NormalizedSearchQuery.hasApostrophe(token)
                ? column + " ILIKE ANY (" + param + ")"
                : column + " ILIKE " + param;
    }

    /**
     * The group-scoped {@code q} predicate for the dynamic builder: no
     * {@code CAST(:p …)} wrapper and no null gate, because the builder emits this
     * only when at least one token exists and binds each pattern as a plain
     * {@code String}.
     *
     * <p><b>Single-token short-circuit.</b> For {@code tokenCount == 1} the
     * row-invariant {@code s.name ILIKE :q0} disjunct inside the {@code EXISTS} is
     * omitted, producing
     * {@code AND (s.name ILIKE :q0 OR EXISTS(bookable sdq: sdq.name ILIKE :q0))}.
     * That is an <em>identity</em>, not an approximation — see
     * {@link #MULTI_TOKEN_GUARD}, which achieves the same thing in the static form
     * (where the token count cannot be known at compile time). Single-token is the
     * dominant traffic shape from an incremental search box.</p>
     *
     * <h4>Category half — and why the static form does not carry it</h4>
     * When the query resolved to one or more platform categories, each per-token
     * clause gains {@code OR sdq.category IN (:qcat…)}. Placing it per-token rather
     * than as a whole-group disjunct does <b>not</b> loosen the group semantics:
     * membership in the resolved set already proves the category's display name
     * contained EVERY token (see {@code QueryCategoryMatcher}), so whenever the
     * disjunct is true it is true for all tokens simultaneously — the two placements
     * are the same predicate. Crucially the disjunct sits <em>inside</em>
     * {@link #BOOKABLE_SERVICE_MATCH_HEAD}, so a category match still has to be
     * carried by a salon-owned service an ACTIVE master of THIS salon performs: the
     * locked "salon offering = master-performed only" rule is enforced by the same
     * gate as before, and the category disjunct cannot route around it.
     *
     * <p><b>The static ({@code @Query}) form deliberately has no category half, and
     * that is NOT the drift this class exists to prevent.</b> A static body declares a
     * fixed bind arity and cannot express a variable-length {@code IN} list, so the
     * category path is instead routed to this dynamic builder:
     * {@code SearchService.searchSalons} dispatches to
     * {@code searchSalonsWithServiceFilter} whenever the query resolved to any
     * category, exactly as it already does for a {@code serviceTypeSlugs} filter. The
     * two forms therefore remain interchangeable on every input either one can
     * actually receive — the static form is never reached with a non-empty category
     * set. <b>If that dispatch condition is ever narrowed, salon category search
     * silently returns to zero results</b>; it is pinned by an integration test.
     *
     * @param tokens        the query tokens, one per bound {@code :q{n}} slot
     * @param categoryCount number of bound {@code :qcat0}…{@code :qcat{n-1}} slots, {@code >= 0}
     * @return the {@code AND (…)} predicate, or the empty string when there is no token
     */
    public static String dynamicQGroupPredicate(List<String> tokens, int categoryCount) {
        return qGroupPredicate(BOOKABLE_SERVICE_MATCH_HEAD, tokens, categoryCount);
    }

    /**
     * {@link #dynamicQGroupPredicate} on the STRUCTURAL bookable gate (no strict id set) — for the
     * salon search candidate query only ({@code SearchService#resolveStrictSalonMasters}), which runs
     * before the strict set is known. It matches a superset of the strict form; the main query then
     * applies the strict form.
     */
    public static String structuralQGroupPredicate(List<String> tokens, int categoryCount) {
        return qGroupPredicate(STRUCTURAL_SERVICE_MATCH_HEAD, tokens, categoryCount);
    }

    private static String qGroupPredicate(String serviceMatchHead, List<String> tokens, int categoryCount) {
        int tokenCount = tokens.size();
        if (tokenCount == 0) {
            return "";
        }
        boolean multiToken = tokenCount > 1;
        String categories = categoryDisjunct("sdq", categoryCount);
        StringBuilder sb = new StringBuilder("AND ((");
        for (int i = 0; i < tokenCount; i++) {
            if (i > 0) {
                sb.append(" AND ");
            }
            sb.append(nameMatches("s.name", i, tokens.get(i)));
        }
        sb.append(") OR ").append(serviceMatchHead);
        for (int i = 0; i < tokenCount; i++) {
            if (i > 0) {
                sb.append(" AND ");
            }
            sb.append("(");
            if (multiToken) {
                sb.append(nameMatches("s.name", i, tokens.get(i))).append(" OR ");
            }
            sb.append(nameMatches("sdq.name", i, tokens.get(i))).append(categories).append(")");
        }
        return sb.append(")) ").toString();
    }

    /**
     * The matched-names condition for the dynamic builder, in the same semantics
     * as {@link #STATIC_MATCHED_NAMES_LATERAL} — the service must satisfy the
     * group condition <em>and</em> contribute at least one token through its own
     * name. Emitted inside the caller's own lateral (which owns the
     * {@code FROM} / {@code ORDER BY} / {@code LIMIT}), correlated to the outer
     * derived table {@code t}.
     *
     * <h4>PRECONDITION — the caller MUST emit the bookable-master gate</h4>
     * Unlike {@link #STATIC_MATCHED_NAMES_LATERAL}, which embeds
     * {@code BOOKABLE_MASTER_GATE_MATCHED} itself, this fragment carries <b>no</b>
     * bookable gate: it emits only the token conditions, and relies on its caller
     * ({@code SearchService.appendSalonMatchedNamesLateral}, via
     * {@code appendSalonBookableGate(sb, defAlias, "t")}) to have already restricted
     * {@code defAlias} to services an ACTIVE master of THIS salon performs. Omitting
     * that call would list orphan salon services as the explanation of a match —
     * violating the locked rule that a salon's client-visible offering is
     * master-performed only, and re-opening exactly the static-vs-dynamic drift this
     * class exists to prevent (see the class Javadoc, defect E). The precondition
     * cannot be enforced here because the caller owns the surrounding
     * {@code FROM}/alias, so it is stated as a contract instead.
     *
     * <h4>Category half</h4>
     * When the query resolved to platform categories, a service ALSO explains the
     * match by belonging to one of them — so the disjunct is added to the
     * own-contribution condition as well as to the group condition. Without it a
     * category-name search would return providers whose cards list an arbitrary
     * alphabetical slice of their catalogue, because no service name contains any
     * token and the "contributes through its own name" test would reject every
     * candidate. This is a scoped explanation, not the arbitrary slice condition (b)
     * was written to prevent: the services surfaced are exactly the ones in the
     * category the user typed.
     *
     * @param defAlias      alias of the {@code service_definitions} row in the caller's
     *                      lateral, already gated to bookable services by the caller
     * @param tokens        the query tokens, one per bound {@code :q{n}} slot
     * @param categoryCount number of bound {@code :qcat0}…{@code :qcat{n-1}} slots, {@code >= 0}
     * @return the {@code AND …} conditions, or the empty string when there is no token
     */
    public static String dynamicMatchedNamesPredicate(String defAlias, List<String> tokens, int categoryCount) {
        int tokenCount = tokens.size();
        if (tokenCount == 0) {
            return "";
        }
        String categories = categoryDisjunct(defAlias, categoryCount);
        StringBuilder sb = new StringBuilder("AND (");
        for (int i = 0; i < tokenCount; i++) {
            if (i > 0) {
                sb.append(" OR ");
            }
            sb.append(nameMatches(defAlias + ".name", i, tokens.get(i)));
        }
        sb.append(categories).append(") ");
        for (int i = 0; i < tokenCount; i++) {
            sb.append("AND (").append(nameMatches("t.name", i, tokens.get(i)))
                    .append(" OR ").append(nameMatches(defAlias + ".name", i, tokens.get(i)))
                    .append(categories).append(") ");
        }
        return sb.toString();
    }
}
