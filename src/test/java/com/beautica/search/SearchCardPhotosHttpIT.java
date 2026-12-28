package com.beautica.search;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.booking.BookingTestFixtures;
import com.beautica.common.security.ReviewAccountRegistry;
import com.beautica.media.repository.MediaRepository;
import com.beautica.media.service.ProviderPhotoDecorator;
import com.beautica.support.ReviewAccountFixtures;
import com.fasterxml.jackson.databind.JsonNode;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;

/** Phase 755 — both search endpoints over HTTP: audience, favourites, and the degraded photo read. */
class SearchCardPhotosHttpIT extends AbstractSearchCardPhotosIT {

    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private ReviewAccountRegistry registry;
    @Autowired private MeterRegistry meterRegistry;
    @Autowired private DataSource dataSource;

    @MockitoSpyBean private MediaRepository mediaRepository;

    private ReviewAccountFixtures accounts;
    private UUID master;
    private UUID salon;
    private List<UUID> masterPhotos;
    private List<UUID> salonPhotos;
    private String masterUrl;
    private String salonUrl;

    @BeforeEach
    void setUp() {
        BookingTestFixtures fx = new BookingTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder);
        accounts = new ReviewAccountFixtures(fx, jdbcTemplate, objectMapper, registry);
        String term = "Web" + UUID.randomUUID().toString().substring(0, 8).replace('-', 'x');
        master = bookableMaster(term);
        salon = bookableSalon(term + " Studio");
        jdbcTemplate.update("UPDATE users SET street = 'Test street', building_no = '1' "
                + "WHERE id = (SELECT user_id FROM masters WHERE id = ?)", master);
        jdbcTemplate.update("UPDATE salons SET street = 'Test street', building_no = '1' WHERE id = ?", salon);
        masterPhotos = portfolio("MASTER", master, 2);
        salonPhotos = portfolio("SALON", salon, 2);
        masterUrl = MASTERS + "?q=" + term;
        salonUrl = SALONS + "?q=" + term;
    }

    @Test
    void should_returnPhotosWithoutStreet_when_anonymous() throws Exception {
        JsonNode masterCard = masterCard(masterUrl, master);
        JsonNode salonCard = salonCard(salonUrl, salon);

        assertPhotos(masterCard, masterPhotos, 2);
        assertPhotos(salonCard, salonPhotos, 2);
        assertThat(masterCard.path("photos").get(0).path("url").asText())
                .isEqualTo("https://media.test/" + masterPhotos.get(0) + ".jpg");
        assertThat(masterCard.path("street").isNull()).isTrue();
        assertThat(salonCard.path("street").isNull()).isTrue();
    }

    @Test
    void should_returnPhotosAndFavourite_when_client() throws Exception {
        String token = favouritingClient();

        JsonNode masterCard = card(masterUrl, "masterId", master, token);
        JsonNode salonCard = card(salonUrl, "salonId", salon, token);

        assertPhotos(masterCard, masterPhotos, 2);
        assertPhotos(salonCard, salonPhotos, 2);
        assertThat(masterCard.path("isFavorite").asBoolean()).isTrue();
        assertThat(salonCard.path("isFavorite").asBoolean()).isTrue();
        assertThat(masterCard.path("street").asText()).isEqualTo("Test street");
    }

    @Test
    void should_answer200WithFavourites_when_photoQueryFails() throws Exception {
        String token = favouritingClient();
        doThrow(new DataAccessResourceFailureException("secret-detail"))
                .when(mediaRepository).findMasterCardPhotos(any(), anyInt());
        doThrow(new DataAccessResourceFailureException("secret-detail"))
                .when(mediaRepository).findSalonCardPhotos(any(), anyInt());
        Logger logger = (Logger) LoggerFactory.getLogger(ProviderPhotoDecorator.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        double before = skipped("query_failed");
        try {
            JsonNode masterCard = card(masterUrl, "masterId", master, token);

            assertPhotos(masterCard, List.of(), 0);
            assertThat(masterCard.path("isFavorite").asBoolean()).isTrue();
            assertThat(skipped("query_failed") - before).isEqualTo(1);
            assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage).singleElement()
                    .satisfies(message -> assertThat(message)
                            .contains("DataAccessResourceFailureException").doesNotContain("secret-detail"));
            assertThat(appender.list.get(0).getThrowableProxy()).isNull();

            JsonNode salonCard = card(salonUrl, "salonId", salon, token);

            assertPhotos(salonCard, List.of(), 0);
            assertThat(salonCard.path("isFavorite").asBoolean()).isTrue();
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void should_answerWithoutPhotosQuickly_when_poolIsExhausted() throws Exception {
        assertPhotos(masterCard(masterUrl, master), masterPhotos, 2);
        assertPhotos(salonCard(salonUrl, salon), salonPhotos, 2);
        double before = skipped("pool_exhausted");
        int maximum = dataSource.unwrap(HikariDataSource.class).getMaximumPoolSize();
        List<Connection> held = new ArrayList<>();
        try {
            for (int i = 0; i < maximum; i++) {
                held.add(dataSource.getConnection());
            }
            long start = System.nanoTime();

            JsonNode masterCard = masterCard(masterUrl, master);
            JsonNode salonCard = salonCard(salonUrl, salon);

            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
            assertPhotos(masterCard, List.of(), 0);
            assertPhotos(salonCard, List.of(), 0);
            assertThat(skipped("pool_exhausted") - before).isEqualTo(2);
        } finally {
            for (Connection connection : held) {
                connection.close();
            }
        }
    }

    @Test
    void should_answerWithoutPhotosWithinTimeout_when_photoTableIsLocked() throws Exception {
        assertPhotos(masterCard(masterUrl, master), masterPhotos, 2);
        assertPhotos(salonCard(salonUrl, salon), salonPhotos, 2);
        try (Connection locker = dataSource.getConnection()) {
            locker.setAutoCommit(false);
            try (Statement lock = locker.createStatement()) {
                lock.execute("LOCK TABLE media_files IN ACCESS EXCLUSIVE MODE");

                assertTimedOutRead(() -> masterCard(masterUrl, master));
                assertTimedOutRead(() -> salonCard(salonUrl, salon));
            } finally {
                locker.rollback();
                locker.setAutoCommit(true);
            }
        }
    }

    /** The pool's statement_timeout is 5 s, so only the query's own 1 s hint can answer in under 3 s. */
    private void assertTimedOutRead(Callable<JsonNode> read) throws Exception {
        double before = skipped("query_failed");
        long start = System.nanoTime();

        JsonNode card = read.call();

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
        assertPhotos(card, List.of(), 0);
        assertThat(skipped("query_failed") - before).isEqualTo(1);
    }

    private String favouritingClient() throws Exception {
        String token = accounts.clientToken(false);
        UUID client = jdbcTemplate.queryForObject(
                "SELECT id FROM users WHERE role = 'CLIENT' ORDER BY created_at DESC LIMIT 1", UUID.class);
        String sql = "INSERT INTO favorites (client_id, target_type, target_id) VALUES (?, ?, ?)";
        jdbcTemplate.update(sql, client, "MASTER", master);
        jdbcTemplate.update(sql, client, "SALON", salon);
        return token;
    }

    private double skipped(String reason) {
        return meterRegistry.counter("beautica.search.photos.skipped", "reason", reason).count();
    }
}
