package com.beautica.ops;

import com.beautica.AbstractIntegrationTest;
import com.beautica.booking.BookingTestFixtures;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B590 (REL-28) — the three operator statistics scripts in {@code docs/release} run against the real schema and leave
 * review accounts, their masters and every booking that involves them out of the numbers.
 */
@DisplayName("B590 — operator statistics SQL excludes review traffic (REL-28)")
class ReviewAccountOperatorStatsSqlIT extends AbstractIntegrationTest {

    private static final Path RELEASE_DOCS = Path.of("..", "docs", "release");

    @Autowired private TestRestTemplate restTemplate;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private PasswordEncoder passwordEncoder;

    private BookingTestFixtures fx;

    @BeforeEach
    void setUp() {
        fx = new BookingTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder);
    }

    /**
     * Loads the CLASSPATH copy ({@code src/test/resources/release-sql}) so the IT is self-contained: CI checks out the
     * backend repo alone, with no root {@code docs/release}. {@link #should_matchRootDocs_when_rootCheckoutPresent} keeps
     * the copies from drifting from the operator's scripts.
     */
    private String script(String name) throws Exception {
        String sql = classpathCopy(name).strip();
        return sql.endsWith(";") ? sql.substring(0, sql.length() - 1) : sql;
    }

    private static String classpathCopy(String name) throws Exception {
        try (InputStream in = ReviewAccountOperatorStatsSqlIT.class.getResourceAsStream("/release-sql/" + name)) {
            assertThat(in).as("classpath copy release-sql/%s", name).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"daily-stats.sql", "tester-activity.sql", "tester-activity-daily.sql"})
    @DisplayName("drift guard: the classpath copy is byte-equal to ../docs/release (skipped when the root repo is absent, e.g. CI)")
    void should_matchRootDocs_when_rootCheckoutPresent(String name) throws Exception {
        Path root = RELEASE_DOCS.resolve(name);
        Assumptions.assumeTrue(Files.exists(root), "root docs/release not checked out");

        byte[] copy;
        try (InputStream in = ReviewAccountOperatorStatsSqlIT.class.getResourceAsStream("/release-sql/" + name)) {
            copy = in.readAllBytes();
        }

        assertThat(copy).as("src/test/resources/release-sql/%s drifted from docs/release/%s — re-copy it", name, name)
                .isEqualTo(Files.readAllBytes(root));
    }

    private Map<Integer, Long> dailyStats() throws Exception {
        String today = LocalDate.now(ZoneId.of("Europe/Kyiv")).toString();
        String sql = script("daily-stats.sql").replace("DATE '2026-11-28'", "DATE '" + today + "'");
        Map<Integer, Long> rows = new java.util.TreeMap<>();
        jdbcTemplate.query(sql, rs -> {
            rows.put(rs.getInt(1), rs.getLong(3));
        });
        return rows;
    }

    @Test
    @DisplayName("daily-stats: a review client, a review master, a review salon master and their bookings do not count; real ones do")
    void should_excludeReviewTraffic_when_dailyStatsRuns() throws Exception {
        UUID realMaster = fx.createIndependentMaster(fx.reviewTestEmail("rm"));
        UUID realService = fx.createIndependentMasterService(realMaster);
        UUID reviewMaster = fx.createIndependentMaster(fx.reviewTestEmail("vm"));
        UUID reviewService = fx.createIndependentMasterService(reviewMaster);
        fx.flagMasterUser(reviewMaster);
        BookingTestFixtures.SalonFixture salon = fx.createSalon(fx.reviewTestEmail("so"));
        UUID salonService = fx.createSalonService(salon.salonId(), salon.masterId());
        fx.flagReviewAccount(jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", UUID.class, salon.ownerEmail()));
        UUID realClient = fx.createUser(fx.reviewTestEmail("c1"), "CLIENT", null);
        UUID reviewClient = fx.createUser(fx.reviewTestEmail("c2"), "CLIENT", null);
        fx.flagReviewAccount(reviewClient);

        fx.seedBooking(realClient, realMaster, realService, null, "CONFIRMED", 3);
        fx.seedBooking(reviewClient, reviewMaster, reviewService, null, "CONFIRMED", 3);
        fx.seedBooking(realClient, reviewMaster, reviewService, null, "CONFIRMED", 4);   // legacy mixed
        fx.seedBooking(reviewClient, realMaster, realService, null, "CONFIRMED", 4);     // legacy mixed
        fx.seedBooking(realClient, salon.masterId(), salonService, salon.salonId(), "CONFIRMED", 3);

        Map<Integer, Long> stats = dailyStats();

        // users: real master + real client only (review master, flagged client, flagged salon owner and its master are out)
        assertThat(stats.get(1)).isEqualTo(2L);
        assertThat(stats.get(2)).isEqualTo(1L);
        assertThat(stats.get(3)).isEqualTo(1L);
        assertThat(stats.get(4)).isZero();
        assertThat(stats.get(6)).isZero();
        // bookings: only the real client with the real master
        assertThat(stats.get(7)).isEqualTo(1L);
        assertThat(stats.get(8)).isEqualTo(1L);
    }

    @Test
    @DisplayName("tester-activity and tester-activity-daily run on the real schema with no flagged account and with one")
    void should_run_when_testerScriptsExecute() throws Exception {
        UUID master = fx.createIndependentMaster(fx.reviewTestEmail("rm"));
        fx.flagMasterUser(master);
        List<String> names = List.of("tester-activity.sql", "tester-activity-daily.sql");

        for (String name : names) {
            String sql = script(name).replace("DATE '2026-11-12'", "DATE '2000-01-01'");
            jdbcTemplate.queryForList(sql);
        }

        String flaggedEmail = jdbcTemplate.queryForObject(
                "SELECT u.email FROM users u JOIN masters m ON m.user_id = u.id WHERE m.id = ?", String.class, master);
        String sql = script("tester-activity.sql").replace("DATE '2026-11-12'", "DATE '2000-01-01'");
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql);
        assertThat(rows.toString()).doesNotContain(flaggedEmail);
    }
}
