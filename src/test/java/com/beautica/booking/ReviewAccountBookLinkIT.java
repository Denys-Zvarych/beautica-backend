package com.beautica.booking;

import com.beautica.AbstractIntegrationTest;
import com.beautica.auth.phoneotp.GuestTokenProvider;
import com.beautica.common.security.ReviewAccountRegistry;
import com.beautica.support.ClientIpHeaders;
import com.beautica.support.ReviewAccountFixtures;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B590 (GST-90, D4) — booking links of a review provider are dead for everyone: every read and the guest create of a
 * review master ({@code /book/{slug}}) and a review salon ({@code /book/s/{slug}}) answer the unknown-slug 404 (body
 * equal bar the timestamp), consume nothing and write no booking. A real provider's link is unchanged.
 */
@DisplayName("B590 — review provider booking links answer the unknown-slug 404 (GST-90)")
class ReviewAccountBookLinkIT extends AbstractIntegrationTest {

    private static final ZoneId KYIV = ZoneId.of("Europe/Kyiv");

    @Autowired private TestRestTemplate restTemplate;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private ReviewAccountRegistry registry;
    @Autowired private GuestTokenProvider guestTokenProvider;
    @Autowired private jakarta.persistence.EntityManagerFactory emf;

    private ReviewAccountFixtures fixtures;

    @BeforeEach
    void setUp() {
        fixtures = new ReviewAccountFixtures(
                new BookingTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder),
                jdbcTemplate, objectMapper, registry);
        fixtures.clearFlags();
    }

    @AfterEach
    void tearDown() {
        fixtures.clearFlags();
    }

    private ResponseEntity<String> get(String path) {
        return restTemplate.exchange(path, HttpMethod.GET, HttpEntity.EMPTY, String.class);
    }

    private ResponseEntity<String> guestCreate(String path, UUID serviceId) {
        return guestCreate(path, serviceId, 3);
    }

    private ResponseEntity<String> guestCreate(String path, UUID serviceId, int daysAhead) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(guestTokenProvider.generate("+380509998877"));
        headers.setContentType(MediaType.APPLICATION_JSON);
        // A fresh client IP per create: the per-IP guest-booking bucket (10 / 15 min) must not couple the tests.
        ClientIpHeaders.set(headers, PublicBookingPageFixtures.randomIp());
        ZonedDateTime startsAt = ZonedDateTime.now(KYIV).plusDays(daysAhead).withHour(15).withMinute(0).withSecond(0).withNano(0);
        String body = """
                {"serviceId":"%s","startsAt":"%s","name":"Оксана","surname":"Мельник","privacyAccepted":true,"privacyPolicyVersion":"2026-10-20"}
                """.formatted(serviceId, startsAt.toOffsetDateTime());
        return restTemplate.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    private String window() {
        LocalDate from = LocalDate.now(KYIV).plusDays(1);
        return "from=" + from + "&to=" + from.plusDays(7);
    }

    @Test
    @DisplayName("review master: info, reviews, availability, bookable-days and guest create answer the unknown-slug 404, no booking row")
    void should_answerUnknownSlug404_when_reviewMasterLinkIsUsed() throws Exception {
        ReviewAccountFixtures.IndependentMaster review = fixtures.independentMaster(true);
        fixtures.publishFlags();
        String unknown = "/api/v1/book/no-such-slug-b590";
        String date = LocalDate.now(KYIV).plusDays(2).toString();

        ResponseEntity<String> unknownInfo = get(unknown + "/info");
        ResponseEntity<String> info = get("/api/v1/book/" + review.slug() + "/info");
        ResponseEntity<String> reviews = get("/api/v1/book/" + review.slug() + "/reviews");
        ResponseEntity<String> availability = get("/api/v1/book/" + review.slug() + "/availability?date=" + date
                + "&serviceId=" + review.serviceId());
        ResponseEntity<String> days = get("/api/v1/book/" + review.slug() + "/bookable-days?" + window()
                + "&serviceId=" + review.serviceId());
        ResponseEntity<String> create = guestCreate("/api/v1/book/" + review.slug() + "/booking", review.serviceId());
        ResponseEntity<String> unknownCreate = guestCreate(unknown + "/booking", review.serviceId());

        assertThat(unknownInfo.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        for (ResponseEntity<String> hidden : new ResponseEntity[] {info, reviews, availability, days}) {
            assertThat(hidden.getStatusCode()).as(hidden.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(fixtures.body(hidden)).isEqualTo(fixtures.body(unknownInfo));
        }
        assertThat(create.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(fixtures.body(create)).isEqualTo(fixtures.body(unknownCreate));
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM bookings", Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM notification_outbox", Integer.class)).isZero();
    }

    @Test
    @DisplayName("review salon: info, reviews, per-master availability / bookable-days and guest create answer the unknown-slug 404")
    void should_answerUnknownSlug404_when_reviewSalonLinkIsUsed() throws Exception {
        ReviewAccountFixtures.SalonProvider review = fixtures.salon(true);
        fixtures.publishFlags();
        String unknown = "/api/v1/book/s/no-such-slug-b590";
        String date = LocalDate.now(KYIV).plusDays(2).toString();
        String base = "/api/v1/book/s/" + review.slug();
        String master = "/masters/" + review.masterId();

        ResponseEntity<String> unknownInfo = get(unknown + "/info");
        ResponseEntity<String> info = get(base + "/info");
        ResponseEntity<String> reviews = get(base + "/reviews");
        ResponseEntity<String> availability = get(base + master + "/availability?date=" + date
                + "&serviceId=" + review.serviceId());
        ResponseEntity<String> days = get(base + master + "/bookable-days?" + window() + "&serviceId=" + review.serviceId());
        ResponseEntity<String> create = guestCreate(base + master + "/booking", review.serviceId());
        ResponseEntity<String> unknownCreate = guestCreate(unknown + master + "/booking", review.serviceId());

        for (ResponseEntity<String> hidden : new ResponseEntity[] {info, reviews, availability, days}) {
            assertThat(hidden.getStatusCode()).as(hidden.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(fixtures.body(hidden)).isEqualTo(fixtures.body(unknownInfo));
        }
        assertThat(create.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(fixtures.body(create)).isEqualTo(fixtures.body(unknownCreate));
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM bookings", Integer.class)).isZero();
    }

    @Test
    @DisplayName("a real provider's links are unchanged next to a flagged one: info 200, availability 200, guest create 201")
    void should_serveRealLinks_when_reviewProvidersExistToo() throws Exception {
        fixtures.independentMaster(true);
        fixtures.salon(true);
        ReviewAccountFixtures.IndependentMaster real = fixtures.independentMaster(false);
        ReviewAccountFixtures.SalonProvider realSalon = fixtures.salon(false);
        fixtures.publishFlags();
        String date = LocalDate.now(KYIV).plusDays(2).toString();

        ResponseEntity<String> info = get("/api/v1/book/" + real.slug() + "/info");
        ResponseEntity<String> availability = get("/api/v1/book/" + real.slug() + "/availability?date=" + date
                + "&serviceId=" + real.serviceId());
        ResponseEntity<String> salonInfo = get("/api/v1/book/s/" + realSalon.slug() + "/info");
        ResponseEntity<String> create = guestCreate("/api/v1/book/" + real.slug() + "/booking", real.serviceId());

        assertThat(info.getStatusCode()).as(info.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(availability.getStatusCode()).as(availability.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(salonInfo.getStatusCode()).as(salonInfo.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(create.getStatusCode()).as(create.getBody()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    @DisplayName("S1: HEAD on a review provider's link info/reviews is the unknown-slug 404, a real link still 200")
    void should_answerUnknownSlug404OnHead_when_reviewLinkIsUsed() {
        ReviewAccountFixtures.IndependentMaster reviewMaster = fixtures.independentMaster(true);
        ReviewAccountFixtures.IndependentMaster realMaster = fixtures.independentMaster(false);
        ReviewAccountFixtures.SalonProvider reviewSalon = fixtures.salon(true);
        fixtures.publishFlags();

        for (String path : new String[] {"/api/v1/book/" + reviewMaster.slug() + "/info",
                "/api/v1/book/" + reviewMaster.slug() + "/reviews", "/api/v1/book/s/" + reviewSalon.slug() + "/info",
                "/api/v1/book/s/" + reviewSalon.slug() + "/reviews", "/api/v1/book/no-such-slug-b590/info"}) {
            assertThat(head(path).getStatusCode()).as(path).isEqualTo(HttpStatus.NOT_FOUND);
        }
        assertThat(head("/api/v1/book/" + realMaster.slug() + "/info").getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private ResponseEntity<String> head(String path) {
        return restTemplate.exchange(path, HttpMethod.HEAD, HttpEntity.EMPTY, String.class);
    }

    @Test
    @DisplayName("S1 (cycle 2): a freshly flagged provider's regenerated slug, inside the registry gap, is refused at create — unknown-slug 404, no row, no outbox")
    void should_refuseGuestCreate_when_providerFlaggedAndSlugRegeneratedBeforeRegistryRefresh() throws Exception {
        ReviewAccountFixtures.IndependentMaster master = fixtures.independentMaster(false);
        fixtures.publishFlags();
        BookingTestFixtures fx = new BookingTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder);
        fx.flagMasterUser(master.masterId());
        String freshSlug = "b590-regen-" + Long.toString(System.nanoTime(), 36);
        jdbcTemplate.update("UPDATE masters SET booking_slug = ? WHERE id = ?", freshSlug, master.masterId());
        // No registry refresh: the in-memory sets still call this master real, so the web layer lets the link through.

        ResponseEntity<String> create = guestCreate("/api/v1/book/" + freshSlug + "/booking", master.serviceId());
        ResponseEntity<String> unknownCreate = guestCreate("/api/v1/book/no-such-slug-b590/booking", master.serviceId());

        assertThat(create.getStatusCode()).as(create.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(fixtures.body(create)).isEqualTo(fixtures.body(unknownCreate));
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM bookings", Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM notification_outbox", Integer.class)).isZero();
    }

    @Test
    @DisplayName("real guest create costs exactly the pre-B589 statements (independent master and salon master), even with review providers flagged elsewhere")
    void should_costPreB589Statements_when_realGuestCreates() throws Exception {
        ReviewAccountFixtures.IndependentMaster master = fixtures.independentMaster(false);
        ReviewAccountFixtures.SalonProvider salon = fixtures.salon(false);
        fixtures.publishFlags();
        org.hibernate.stat.Statistics statistics = com.beautica.support.HibernateStatistics.enabledOn(emf);
        String masterPath = "/api/v1/book/" + master.slug() + "/booking";
        String salonPath = "/api/v1/book/s/" + salon.slug() + "/masters/" + salon.masterId() + "/booking";

        // Absolute pins: prepared-statement counts of the same two POSTs measured on origin/dev ec7eba3b (pre-B589, no
        // review wall at all) with the same fixtures and a warm-up create first (one-time first-use statements).
        long independentNothingFlagged = statementsOfCreate(masterPath, master.serviceId(), 4, statistics);
        long salonNothingFlagged = statementsOfCreate(salonPath, salon.serviceId(), 4, statistics);
        fixtures.independentMaster(true);
        fixtures.salon(true);
        fixtures.publishFlags();
        long independentFlaggedElsewhere = statementsOfCreate(masterPath, master.serviceId(), 5, statistics);
        long salonFlaggedElsewhere = statementsOfCreate(salonPath, salon.serviceId(), 5, statistics);

        // Measured baseline on origin/dev ec7eba3b: independent master 16, salon master 17 (B589 alone made the salon
        // route 18 through a lazy owner load; the owner now rides the master-resolving query).
        // B611: +1 on both (16 -> 17, 17 -> 18): the master's calendar-notes read, one fixed SELECT per create.
        assertThat(independentNothingFlagged).isEqualTo(17);
        assertThat(independentFlaggedElsewhere).isEqualTo(17);
        assertThat(salonNothingFlagged).isEqualTo(18);
        assertThat(salonFlaggedElsewhere).isEqualTo(18);
    }

    private long statementsOfCreate(String path, UUID serviceId, int firstDay, org.hibernate.stat.Statistics statistics) {
        assertThat(guestCreate(path, serviceId, firstDay).getStatusCode()).isEqualTo(HttpStatus.CREATED); // warm-up
        long before = statistics.getPrepareStatementCount();
        ResponseEntity<String> created = guestCreate(path, serviceId, firstDay + 10);
        assertThat(created.getStatusCode()).as(created.getBody()).isEqualTo(HttpStatus.CREATED);
        return statistics.getPrepareStatementCount() - before;
    }
}
