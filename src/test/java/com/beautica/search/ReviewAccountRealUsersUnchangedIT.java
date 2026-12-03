package com.beautica.search;

import com.beautica.AbstractIntegrationTest;
import com.beautica.booking.BookingTestFixtures;
import com.beautica.common.security.ReviewAccountRegistry;
import com.beautica.support.HibernateStatistics;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.cache.CacheManager;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B590 (D1, "real users completely unaffected") — the dedicated proof. NOTHING is flagged anywhere (no review account
 * exists), and every discovery read a real viewer makes must answer exactly what it answered before B590, at exactly
 * the same prepared-statement cost: master and salon search (results, totals, page 2, free-text q), suggestions, master
 * and salon profile, slots, the {@code /book/{slug}} and {@code /book/s/{slug}} info pages, and the favourites list
 * and add. Statement counts are absolute pins measured on the pre-B590 commit 0a8109cc (B589, no hiding code) with an
 * identical fixture; bodies are compared before and after review providers appear elsewhere (a real viewer never
 * notices), with ids, timestamps and relative dates normalised so the two runs are comparable byte for byte.
 */
@DisplayName("B590 — real users unchanged: discovery bodies and statement counts equal pre-B590 (nothing flagged)")
class ReviewAccountRealUsersUnchangedIT extends AbstractIntegrationTest {

    private static final ZoneId KYIV = ZoneId.of("Europe/Kyiv");
    private static final String MASTERS = "/api/v1/search/masters";
    private static final String SALONS = "/api/v1/search/salons";
    private static final String SUGGESTIONS = "/api/v1/search/suggestions";
    private static final String FAVORITES = "/api/v1/favorites";

    @Autowired private TestRestTemplate restTemplate;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private CacheManager cacheManager;
    @Autowired private EntityManagerFactory emf;
    @Autowired private ReviewAccountRegistry registry;

    private BookingTestFixtures fx;

    private record Master(UUID masterId, UUID serviceId, String email, String slug) {
    }

    private record Salon(UUID salonId, UUID masterId, UUID serviceId, String slug) {
    }

    private record TypeRow(UUID id, String slug, String nameUk) {
    }

    @BeforeEach
    void setUp() {
        fx = new BookingTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder);
        unflagEveryone();
        clearCaches();
    }

    @AfterEach
    void tearDown() {
        unflagEveryone();
    }

    private void unflagEveryone() {
        jdbcTemplate.update("UPDATE users SET is_review_account = false WHERE is_review_account");
        registry.refresh();
    }

    private void clearCaches() {
        cacheManager.getCacheNames().forEach(name -> cacheManager.getCache(name).clear());
    }

    private Master master() {
        String email = fx.reviewTestEmail("master");
        UUID masterId = fx.createIndependentMaster(email);
        fx.nameMaster(masterId);
        UUID serviceId = fx.createIndependentMasterService(masterId);
        fx.addWorkingHoursForEveryDay(masterId);
        String slug = "b590-m-" + Long.toString(System.nanoTime(), 36);
        jdbcTemplate.update("UPDATE masters SET booking_slug = ? WHERE id = ?", slug, masterId);
        return new Master(masterId, serviceId, email, slug);
    }

    private Salon salon() {
        BookingTestFixtures.SalonFixture salon = fx.createSalon(fx.reviewTestEmail("owner"));
        fx.nameMaster(salon.masterId());
        UUID serviceId = fx.createSalonService(salon.salonId(), salon.masterId());
        fx.addWorkingHoursForEveryDay(salon.masterId());
        String slug = "b590-s-" + Long.toString(System.nanoTime(), 36);
        jdbcTemplate.update("UPDATE salons SET booking_slug = ?, name = ? WHERE id = ?", slug, "Salon " + slug, salon.salonId());
        return new Salon(salon.salonId(), salon.masterId(), serviceId, slug);
    }

    private String clientToken() throws Exception {
        String email = fx.reviewTestEmail("client");
        fx.createUser(email, "CLIENT", null);
        return fx.tokenFor(email);
    }

    private ResponseEntity<String> get(String path, String tokenOrNull) {
        return restTemplate.exchange(path, HttpMethod.GET,
                tokenOrNull == null ? HttpEntity.EMPTY : new HttpEntity<>(fx.bearerHeaders(tokenOrNull)), String.class);
    }

    private ResponseEntity<String> post(String path, String token, String body) {
        return restTemplate.exchange(path, HttpMethod.POST, new HttpEntity<>(body, fx.bearerHeaders(token)), String.class);
    }

    private String slotsUrl(UUID masterId, UUID serviceId) {
        return "/api/v1/masters/" + masterId + "/slots?date=" + LocalDate.now(KYIV).plusDays(2) + "&serviceId=" + serviceId;
    }

    private List<TypeRow> selectableTypes() {
        return jdbcTemplate.query(
                "SELECT st.id, st.slug, st.name_uk FROM service_types st "
                        + "JOIN platform_categories pc ON pc.name = st.platform_category_name "
                        + "WHERE st.is_active = TRUE AND pc.active = TRUE AND pc.status = 'APPROVED' "
                        + "AND st.name_uk ~ '^[А-Яа-яІіЇїЄєҐґ ]{6,20}$' ORDER BY st.name_uk LIMIT 2",
                (rs, i) -> new TypeRow((UUID) rs.getObject("id"), rs.getString("slug"), rs.getString("name_uk")));
    }

    /** A request of the real viewer's: its path + token, measured and compared as one unit. */
    private record Read(String name, String path, String token) {
    }

    /** Rank + name that make search order a real sort, not an id tie: A outranks B (default RATING_DESC) and sorts first by name. */
    private void rank(Master a, Master b) {
        jdbcTemplate.update("UPDATE masters SET avg_rating = 4.80, review_count = 7 WHERE id = ?", a.masterId());
        jdbcTemplate.update("UPDATE masters SET avg_rating = 4.20, review_count = 3 WHERE id = ?", b.masterId());
    }

    /** status + body with timestamp / requestId dropped, every known id named, other uuids and dates made relative. */
    private String normalised(ResponseEntity<String> response, Map<UUID, String> names) throws Exception {
        String raw = response.getBody() == null || response.getBody().isBlank() ? "" : response.getBody();
        if (!raw.isBlank()) {
            JsonNode node = objectMapper.readTree(raw);
            strip(node);
            raw = objectMapper.writeValueAsString(node);
        }
        for (Map.Entry<UUID, String> e : names.entrySet()) {
            raw = raw.replace(e.getKey().toString(), "<" + e.getValue() + ">");
        }
        raw = raw.replaceAll("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "<uuid>");
        for (int d = -3; d <= 14; d++) {
            raw = raw.replace(LocalDate.now(KYIV).plusDays(d).toString(), "<D" + d + ">");
        }
        raw = raw.replaceAll("b589-[a-z]+-<uuid>@beautica\\.test", "<email>");
        raw = raw.replaceAll("[+]0[23]:00", "<tz>");
        raw = raw.replaceAll("b590-[ms]-[0-9a-z]+", "<slug>");
        raw = raw.replaceAll("\\b(fn|ln)[0-9a-f]{8}\\b", "<name>");
        raw = raw.replaceAll("<D-?\\d+>T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?Z", "<instant>");
        return response.getStatusCode().value() + " " + raw;
    }

    /** Catalogue / locality-derived text: a seed migration may rename it, B590 cannot; presence (null vs text) stays pinned. */
    private static final java.util.Set<String> CATALOGUE_FIELDS = java.util.Set.of(
            "categoryKey", "serviceTypeSlug", "categoryDisplayName", "category", "label", "cityLabel", "districtLabel",
            "citySettlementType", "cityHromadaNameUk", "region");

    private void strip(JsonNode node) {
        if (node instanceof ObjectNode obj) {
            obj.remove("timestamp");
            obj.remove("requestId");
            for (String field : CATALOGUE_FIELDS) {
                if (obj.path(field).isTextual()) {
                    obj.put(field, "<catalogue>");
                }
            }
            JsonNode categories = obj.path("categories");
            if (categories.isArray()) {
                categories.forEach(c -> {
                    if (c instanceof ObjectNode category) {
                        category.put("id", "<catalogue>");
                        category.put("name", "<catalogue>");
                        category.put("key", "<catalogue>");
                    }
                });
            }
            obj.elements().forEachRemaining(this::strip);
        } else if (node instanceof com.fasterxml.jackson.databind.node.ArrayNode array) {
            array.elements().forEachRemaining(this::strip);
        }
    }

    private long statementsOf(Read read, Statistics statistics) {
        get(read.path(), read.token()); // warm-up: one-time first-use statements are not the per-request cost
        clearCaches();
        long before = statistics.getPrepareStatementCount();
        ResponseEntity<String> response = get(read.path(), read.token());
        long used = statistics.getPrepareStatementCount() - before;
        assertThat(response.getStatusCode()).as(read.name() + " " + response.getBody()).isEqualTo(HttpStatus.OK);
        return used;
    }


    /** name -> {statements, body} of every read as a real viewer got it on the pre-B590 commit 0a8109cc. */
    private Map<String, String[]> preB590Golden() throws Exception {
        Map<String, String[]> golden = new LinkedHashMap<>();
        try (var in = getClass().getResourceAsStream("/b590/real-users-pre-b590.golden")) {
            assertThat(in).as("golden resource present").isNotNull();
            for (String line : new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).split("\n")) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] parts = line.split("\\|", 3);
                golden.put(parts[0], new String[] {parts[1], parts[2]});
            }
        }
        return golden;
    }

    /** Every read taken with nothing flagged must equal, byte for byte and statement for statement, the pre-B590 golden. */
    private void assertMatchesPreB590Golden(Map<String, String> bodies, Map<String, Long> statements) throws Exception {
        Map<String, String[]> golden = preB590Golden();
        bodies.forEach((name, body) -> {
            String[] expected = golden.get(name);
            assertThat(expected).as("golden entry for " + name).isNotNull();
            assertThat(statements.get(name)).as(name + " prepared statements vs pre-B590").isEqualTo(Long.parseLong(expected[0]));
            assertThat(body).as(name + " body vs pre-B590").isEqualTo(expected[1]);
        });
    }

    @Test
    @DisplayName("search + suggestions + profiles + slots + book links + favourites list: same bodies and same statements with nothing flagged, and unchanged when review providers appear elsewhere")
    void should_answerPreB590Bodies_andCostPreB590Statements_when_nothingIsFlagged() throws Exception {
        Master m1 = master();
        Master m2 = master();
        Salon s1 = salon();
        Salon s2 = salon();
        rank(m1, m2);
        jdbcTemplate.update("UPDATE salons SET name = 'Salon Alpha' WHERE id = ?", s1.salonId());
        jdbcTemplate.update("UPDATE salons SET name = 'Salon Beta' WHERE id = ?", s2.salonId());
        String client = clientToken();
        List<TypeRow> types = selectableTypes();
        jdbcTemplate.update("UPDATE service_definitions SET service_type_id = ? WHERE owner_id = ?", types.get(0).id(), m1.masterId());
        Map<UUID, String> names = new LinkedHashMap<>();
        names.put(m1.masterId(), "masterA");
        names.put(m2.masterId(), "masterB");
        names.put(s1.salonId(), "salonA");
        names.put(s2.salonId(), "salonB");
        names.put(s1.masterId(), "salonMasterA");
        names.put(s2.masterId(), "salonMasterB");
        names.put(m1.serviceId(), "masterServiceA");
        names.put(m2.serviceId(), "masterServiceB");
        names.put(s1.serviceId(), "salonServiceA");
        names.put(s2.serviceId(), "salonServiceB");
        List<Read> reads = List.of(
                new Read("masters anon", MASTERS + "?page=0&size=20", null),
                new Read("masters client", MASTERS + "?page=0&size=20", client),
                new Read("masters page 2", MASTERS + "?page=1&size=1", null),
                new Read("masters q", MASTERS + "?q=Tes&page=0&size=20", null),
                new Read("salons anon", SALONS + "?page=0&size=20", null),
                new Read("salons client", SALONS + "?page=0&size=20", client),
                new Read("salons page 2", SALONS + "?page=1&size=1", null),
                new Read("salons q", SALONS + "?q=Salon&page=0&size=20", null),
                new Read("suggestions", SUGGESTIONS + "?q=" + types.get(0).nameUk(), null),
                new Read("master profile", "/api/v1/masters/" + m1.masterId(), null),
                new Read("salon profile", "/api/v1/salons/" + s1.salonId(), null),
                new Read("salon master profile", "/api/v1/masters/" + s1.masterId(), null),
                new Read("slots", slotsUrl(m1.masterId(), m1.serviceId()), client),
                new Read("book master info", "/api/v1/book/" + m1.slug() + "/info", null),
                new Read("book salon info", "/api/v1/book/s/" + s1.slug() + "/info", null));
        Statistics statistics = HibernateStatistics.enabledOn(emf);

        Map<String, String> bodiesBefore = new LinkedHashMap<>();
        Map<String, Long> statementsBefore = new LinkedHashMap<>();
        for (Read read : reads) {
            statementsBefore.put(read.name(), statementsOf(read, statistics));
            clearCaches();
            bodiesBefore.put(read.name(), normalised(get(read.path(), read.token()), names));
        }
        assertMatchesPreB590Golden(bodiesBefore, statementsBefore);

        // review providers appear elsewhere: a real viewer must notice nothing (same body, same cost)
        Master reviewMaster = master();
        Salon reviewSalon = salon();
        fx.flagMasterUser(reviewMaster.masterId());
        fx.flagReviewAccount(jdbcTemplate.queryForObject("SELECT owner_id FROM salons WHERE id = ?", UUID.class, reviewSalon.salonId()));
        registry.refresh();
        for (Read read : reads) {
            clearCaches();
            assertThat(statementsOf(read, statistics)).as(read.name() + " statements after review providers appeared")
                    .isEqualTo(statementsBefore.get(read.name()));
            clearCaches();
            assertThat(normalised(get(read.path(), read.token()), names)).as(read.name() + " body after review providers appeared")
                    .isEqualTo(bodiesBefore.get(read.name()));
        }
    }

    private UUID userIdOf(String email) {
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", UUID.class, email);
    }

    private UUID serviceDefOf(UUID masterServiceId) {
        return jdbcTemplate.queryForObject("SELECT service_def_id FROM master_services WHERE id = ?", UUID.class, masterServiceId);
    }

    /** One add of {@code type}/{@code target} as a fresh client: statements of the add and its normalised body. */
    private record Added(long statements, String body) {
    }

    private Added addFavourite(String token, String type, UUID warmUp, UUID target, Statistics statistics,
                               Map<UUID, String> names) throws Exception {
        String payload = "{\"targetType\":\"%s\",\"targetId\":\"%s\"}";
        assertThat(post(FAVORITES, token, payload.formatted(type, warmUp)).getStatusCode()).isEqualTo(HttpStatus.OK);
        clearCaches();
        long before = statistics.getPrepareStatementCount();
        ResponseEntity<String> response = post(FAVORITES, token, payload.formatted(type, target));
        long used = statistics.getPrepareStatementCount() - before;
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return new Added(used, normalised(response, names));
    }

    @Test
    @DisplayName("favourites: list (masters, salons, services) and add (master, salon, service) cost and answer the same with nothing flagged and with review providers elsewhere")
    void should_answerPreB590Favourites_when_nothingIsFlagged() throws Exception {
        Master m1 = master();
        Master m2 = master();
        Salon s1 = salon();
        Salon s2 = salon();
        rank(m1, m2);
        jdbcTemplate.update("UPDATE salons SET name = 'Salon Alpha' WHERE id = ?", s1.salonId());
        jdbcTemplate.update("UPDATE salons SET name = 'Salon Beta' WHERE id = ?", s2.salonId());
        Map<UUID, String> names = new LinkedHashMap<>();
        names.put(m1.masterId(), "masterA");
        names.put(m2.masterId(), "masterB");
        names.put(s1.salonId(), "salonA");
        names.put(s2.salonId(), "salonB");
        names.put(m1.serviceId(), "masterServiceA");
        names.put(m2.serviceId(), "masterServiceB");
        Statistics statistics = HibernateStatistics.enabledOn(emf);

        Map<String, String> bodies = new LinkedHashMap<>();
        Map<String, Long> statements = new LinkedHashMap<>();
        collectFavourites("before", m1, m2, s1, s2, statistics, names, bodies, statements);
        assertMatchesPreB590Golden(bodies, statements);

        Master reviewMaster = master();
        Salon reviewSalon = salon();
        fx.flagMasterUser(reviewMaster.masterId());
        fx.flagReviewAccount(jdbcTemplate.queryForObject("SELECT owner_id FROM salons WHERE id = ?", UUID.class, reviewSalon.salonId()));
        registry.refresh();
        Map<String, String> bodiesAfter = new LinkedHashMap<>();
        Map<String, Long> statementsAfter = new LinkedHashMap<>();
        collectFavourites("after", m1, m2, s1, s2, statistics, names, bodiesAfter, statementsAfter);

        assertThat(statementsAfter).as("favourite statements after review providers appeared").isEqualTo(statements);
        assertThat(bodiesAfter).as("favourite bodies after review providers appeared").isEqualTo(bodies);
    }

    private void collectFavourites(String phase, Master m1, Master m2, Salon s1, Salon s2, Statistics statistics,
                                   Map<UUID, String> names, Map<String, String> bodies, Map<String, Long> statements)
            throws Exception {
        String email = fx.reviewTestEmail("fav-" + phase);
        UUID clientId = fx.createUser(email, "CLIENT", null);
        String token = fx.tokenFor(email);
        for (Object[] add : new Object[][] {
                {"MASTER", m2.masterId(), m1.masterId()},
                {"SALON", s2.salonId(), s1.salonId()},
                {"SERVICE", m2.serviceId(), m1.serviceId()}}) {
            Added added = addFavourite(token, (String) add[0], (UUID) add[1], (UUID) add[2], statistics, names);
            bodies.put("add " + add[0], added.body());
            statements.put("add " + add[0], added.statements());
        }
        for (String arm : new String[] {"masters", "salons", "services"}) {
            Read read = new Read("favourites " + arm, FAVORITES + "/" + arm, token);
            statements.put(read.name(), statementsOf(read, statistics));
            clearCaches();
            bodies.put(read.name(), normalised(get(read.path(), token), names));
        }
        assertThat(clientId).isNotNull();
    }
}
