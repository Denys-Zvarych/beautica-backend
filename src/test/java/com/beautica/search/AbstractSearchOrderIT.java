package com.beautica.search;

import com.beautica.support.BookableMasterSeeder;
import com.beautica.support.ClientIpHeaders;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 756 — shared seeding and reads of the search order / rating / filter ITs. Providers are seeded on
 * {@link BookableMasterSeeder} rows with their own service prices; a master's and a salon's name is the key the
 * assertions read back.
 */
abstract class AbstractSearchOrderIT extends AbstractSearchCardPhotosIT {

    static final String CITY = "Вінниця";

    private static final AtomicInteger IP_SEQ = new AtomicInteger();

    /** A catalogue service type: its id, slug and platform category. */
    record Type(UUID id, String slug, String category, String categoryLabel) {
    }

    @Autowired private CacheManager caches;

    // ── catalogue ────────────────────────────────────────────────────────────

    private List<Type> types(String where, Object... args) {
        return jdbcTemplate.query(
                "SELECT st.id, st.slug, pc.name, pc.display_name FROM service_types st "
                        + "JOIN platform_categories pc ON pc.name = st.platform_category_name "
                        + "WHERE st.is_active = TRUE AND pc.active = TRUE AND pc.status = 'APPROVED' "
                        + where + " ORDER BY pc.name, st.slug",
                (rs, i) -> new Type((UUID) rs.getObject(1), rs.getString(2), rs.getString(3), rs.getString(4)),
                args);
    }

    /** The searched type. */
    protected Type typeA() {
        return types("").get(0);
    }

    /** A second type of the SAME category as {@link #typeA()}. */
    protected Type typeSameCategory() {
        return types("AND pc.name = ?", typeA().category()).get(1);
    }

    /** A type of another category. */
    protected Type typeOtherCategory() {
        return types("AND pc.name <> ?", typeA().category()).get(0);
    }

    // ── providers ────────────────────────────────────────────────────────────

    /** A bookable-capable independent master (schedule, no service yet); {@code rating} never null in the DB. */
    protected UUID master(String name, String rating, int reviewCount) {
        UUID id = BookableMasterSeeder.insertIndependentMaster(jdbcTemplate, name);
        BookableMasterSeeder.seedUsableSchedule(jdbcTemplate, id);
        jdbcTemplate.update("UPDATE masters SET avg_rating = ?, review_count = ? WHERE id = ?",
                new BigDecimal(rating), reviewCount, id);
        return id;
    }

    /** A salon with one scheduled master (no service yet); {@code rating} null = never reviewed. */
    protected UUID salon(String name, String rating, int reviewCount) {
        UUID id = BookableMasterSeeder.insertSalon(jdbcTemplate, name);
        UUID masterId = BookableMasterSeeder.insertSalonMaster(jdbcTemplate, id);
        BookableMasterSeeder.seedUsableSchedule(jdbcTemplate, masterId);
        jdbcTemplate.update("UPDATE salons SET avg_rating = ?, review_count = ? WHERE id = ?",
                rating == null ? null : new BigDecimal(rating), reviewCount, id);
        return id;
    }

    protected UUID salonMasterOf(UUID salonId) {
        return jdbcTemplate.queryForObject("SELECT id FROM masters WHERE salon_id = ? LIMIT 1", UUID.class, salonId);
    }

    private UUID definition(String ownerType, UUID ownerId, Type type, String name, BigDecimal price) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO service_definitions (id, owner_type, owner_id, name, service_type_id, category, "
                        + "base_duration_minutes, price_type, base_price, buffer_minutes_after, is_active, "
                        + "created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, 60, 'FIXED', ?, 0, true, NOW(), NOW())",
                id, ownerType, ownerId, name, type.id(), type.category(), price);
        return id;
    }

    /** An independent master's own service; also keeps {@code masters.min_effective_price} in step. */
    protected void offer(UUID masterId, Type type, String price) {
        offer(masterId, type, price, "Послуга " + type.slug());
    }

    protected void offer(UUID masterId, Type type, String price, String serviceName) {
        UUID definitionId = definition("INDEPENDENT_MASTER", masterId, type, serviceName, new BigDecimal(price));
        jdbcTemplate.update(
                "INSERT INTO master_services (id, master_id, service_def_id, is_active, created_at, updated_at) "
                        + "VALUES (?, ?, ?, true, NOW(), NOW())",
                UUID.randomUUID(), masterId, definitionId);
        jdbcTemplate.update("UPDATE masters SET min_effective_price = LEAST(min_effective_price, ?) WHERE id = ?",
                new BigDecimal(price), masterId);
    }

    /** A salon service performed by the salon's master. */
    protected void salonOffer(UUID salonId, Type type, String price) {
        salonOffer(salonId, type, price, "Послуга " + type.slug());
    }

    protected void salonOffer(UUID salonId, Type type, String price, String serviceName) {
        UUID definitionId = definition("SALON", salonId, type, serviceName, new BigDecimal(price));
        jdbcTemplate.update(
                "INSERT INTO master_services (id, master_id, service_def_id, is_active, created_at, updated_at) "
                        + "VALUES (?, ?, ?, true, NOW(), NOW())",
                UUID.randomUUID(), salonMasterOf(salonId), definitionId);
    }

    /** A salon service whose master holds his own «low–high» range over the salon's price. */
    protected void salonRangeOffer(UUID salonId, Type type, String low, String high) {
        salonOffer(salonId, type, low);
        jdbcTemplate.update(
                "UPDATE master_services SET price_type_override = 'RANGE', price_override = ?, "
                        + "price_max_override = ? WHERE master_id = ? AND service_def_id IN "
                        + "(SELECT id FROM service_definitions WHERE owner_id = ? AND service_type_id = ?)",
                new BigDecimal(low), new BigDecimal(high), salonMasterOf(salonId), salonId, type.id());
    }

    /**
     * {@code count} identical bookable providers for the candidate-cap tests, set-based so the fixture stays
     * inside the test time limit. Every name is {@code "<prefix> <n>"}, unrated, with {@code prices[i]} on
     * {@code typeList.get(i)}. Bulk salons share one owner, which keeps the cleanup short.
     */
    protected void bulkProviders(boolean salons, int count, String prefix, List<Type> typeList, List<String> prices) {
        UUID city = majorCityIdByName(CITY);
        UUID owner = UUID.randomUUID();
        BigDecimal min = prices.stream().map(BigDecimal::new).min(BigDecimal::compareTo).orElseThrow();
        String role = salons ? "SALON_MASTER" : "INDEPENDENT_MASTER";
        if (salons) {
            jdbcTemplate.update("INSERT INTO users (id, email, password_hash, role, is_active, email_verified) "
                    + "VALUES (?, ?, 'unused', 'SALON_OWNER', true, true)", owner, owner + "@beautica.test");
        }
        jdbcTemplate.update(
                "WITH seed AS MATERIALIZED (SELECT gen_random_uuid() AS uid, gen_random_uuid() AS mid, "
                        + "CASE WHEN ? THEN gen_random_uuid() END AS sid, gen_random_uuid() AS wid, "
                        + "? || ' ' || n AS name FROM generate_series(1, ?) n), "
                        + "u AS (INSERT INTO users (id, email, password_hash, role, first_name, last_name, city_id, "
                        + "is_active, email_verified) SELECT uid, uid || '@beautica.test', 'unused', ?, name, name, ?, "
                        + "true, true FROM seed), "
                        + "s AS (INSERT INTO salons (id, owner_id, name, city_id, is_active, created_at, updated_at) "
                        + "SELECT sid, ?, name, ?, true, NOW(), NOW() FROM seed WHERE sid IS NOT NULL), "
                        + "m AS (INSERT INTO masters (id, user_id, salon_id, master_type, min_effective_price, "
                        + "is_active, created_at, updated_at) SELECT mid, uid, sid, ?, ?, true, NOW(), NOW() "
                        + "FROM seed), "
                        + "w AS (INSERT INTO weekly_schedules (id, master_id, valid_from, created_at, updated_at) "
                        + "SELECT wid, mid, ?, NOW(), NOW() FROM seed) "
                        + "INSERT INTO working_intervals (id, schedule_id, day_of_week, start_time, end_time) "
                        + "SELECT gen_random_uuid(), wid, day, TIME '09:00', TIME '17:00' "
                        + "FROM seed, generate_series(1, 7) day",
                salons, prefix, count, role, city, owner, city, role, min,
                LocalDate.now(ZoneId.of("Europe/Kyiv")));
        for (int i = 0; i < typeList.size(); i++) {
            jdbcTemplate.update(
                    "WITH seed AS MATERIALIZED (SELECT gen_random_uuid() AS did, m.id AS mid, "
                            + "COALESCE(m.salon_id, m.id) AS owner_id FROM masters m "
                            + "JOIN users u ON u.id = m.user_id WHERE u.first_name LIKE ? || ' %'), "
                            + "d AS (INSERT INTO service_definitions (id, owner_type, owner_id, name, service_type_id, "
                            + "category, base_duration_minutes, price_type, base_price, buffer_minutes_after, "
                            + "is_active, created_at, updated_at) SELECT did, ?, owner_id, 'Послуга ' || did, ?, ?, 60, "
                            + "'FIXED', ?, 0, true, NOW(), NOW() FROM seed) "
                            + "INSERT INTO master_services (id, master_id, service_def_id, is_active, created_at, "
                            + "updated_at) SELECT gen_random_uuid(), mid, did, true, NOW(), NOW() FROM seed",
                    prefix, salons ? "SALON" : "INDEPENDENT_MASTER", typeList.get(i).id(), typeList.get(i).category(),
                    new BigDecimal(prices.get(i)));
        }
        // Fresh bulk rows have no planner statistics yet; prod has autovacuum.
        jdbcTemplate.execute("ANALYZE users, salons, masters, service_definitions, master_services, "
                + "weekly_schedules, working_intervals");
    }

    /**
     * A fresh source address per request: all ITs of one JVM share the loopback address and with it the 240/min
     * search bucket ({@code AuthRateLimitFilter}), which {@code SearchGetRateLimitRegressionTest} covers itself.
     */
    @Override
    protected ResponseEntity<String> get(String url, String tokenOrNull) {
        HttpHeaders headers = new HttpHeaders();
        if (tokenOrNull != null) {
            headers.setBearerAuth(tokenOrNull);
        }
        int n = IP_SEQ.incrementAndGet();
        ClientIpHeaders.set(headers, "10.75." + ((n >> 8) & 0xFF) + "." + (n & 0xFF));
        ResponseEntity<String> response =
                restTemplate.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), String.class);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return response;
    }

    // ── reads ────────────────────────────────────────────────────────────────

    protected void clearCaches() {
        caches.getCacheNames().forEach(name -> Objects.requireNonNull(caches.getCache(name)).clear());
    }

    /** {@code data} of one search page. {@code query} is raw ({@code "a=1&b=2"}), values unencoded. */
    protected JsonNode page(String base, String query) {
        try {
            return objectMapper.readTree(get(base + "?" + query, null).getBody()).path("data");
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new AssertionError(e);
        }
    }

    protected static List<String> names(String base, JsonNode page) {
        List<String> names = new ArrayList<>();
        page.path("data").forEach(card -> names.add(
                card.path(base.equals(SALONS) ? "name" : "firstName").asText()));
        return names;
    }

    protected static List<UUID> ids(String base, JsonNode page) {
        List<UUID> ids = new ArrayList<>();
        page.path("data").forEach(card -> ids.add(
                UUID.fromString(card.path(base.equals(SALONS) ? "salonId" : "masterId").asText())));
        return ids;
    }

    protected List<String> names(String base, String query) {
        return names(base, page(base, query));
    }
}
