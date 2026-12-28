package com.beautica.search;

import com.beautica.booking.BookingTestFixtures;
import com.beautica.common.security.ReviewAccountRegistry;
import com.beautica.media.service.MediaService;
import com.beautica.media.service.ProviderPhotoDecorator;
import com.beautica.search.dto.MasterSearchResult;
import com.beautica.support.BookableMasterSeeder;
import com.beautica.support.HibernateStatistics;
import com.beautica.support.LocalityTestLookup;
import com.beautica.support.ReviewAccountFixtures;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** Phase 755 — work photos on search cards against a real Postgres and the real search caches. */
class SearchCardPhotosIT extends AbstractSearchCardPhotosIT {

    @Autowired private MediaService mediaService;
    @Autowired private ProviderPhotoDecorator decorator;
    @Autowired private EntityManagerFactory entityManagerFactory;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private ReviewAccountRegistry registry;
    @Autowired private CacheManager cacheManager;

    private ReviewAccountFixtures reviewFixtures;

    @BeforeEach
    void setUp() {
        BookingTestFixtures fx = new BookingTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder);
        reviewFixtures = new ReviewAccountFixtures(fx, jdbcTemplate, objectMapper, registry);
        reviewFixtures.clearFlags();
        cacheManager.getCacheNames().forEach(name -> cacheManager.getCache(name).clear());
    }

    @AfterEach
    void tearDown() {
        reviewFixtures.clearFlags();
    }

    @Test
    void should_returnTenNewestAndTotal_when_masterHasEleven() throws Exception {
        for (int count : new int[] {0, 1, 10, 11, 30}) {
            UUID master = bookableMaster("Count" + count + "x");
            List<UUID> newestFirst = portfolio("MASTER", master, count);

            JsonNode card = masterCard(MASTERS + "?q=Count" + count + "x", master);

            assertPhotos(card, newestFirst.subList(0, Math.min(count, 10)), count);
        }
    }

    @Test
    void should_orderById_when_createdAtIsEqual() throws Exception {
        UUID master = bookableMaster("Tiemaster");
        List<UUID> ascending = IntStream.rangeClosed(1, 12)
                .mapToObj(i -> UUID.fromString("00000000-0000-0000-0000-0000000000%02d".formatted(i)))
                .toList();
        ascending.forEach(id -> insertMedia(id, "MASTER", master, "PORTFOLIO", BASE));
        List<UUID> expected = new ArrayList<>(ascending);
        Collections.reverse(expected);

        JsonNode card = masterCard(MASTERS + "?q=Tiemaster", master);

        assertPhotos(card, expected.subList(0, 10), 12);
    }

    @Test
    void should_returnTenNewestAndTotal_when_salonHasMoreThanTen() throws Exception {
        for (int count : new int[] {10, 11, 30}) {
            UUID salon = bookableSalon("Salcount" + count + "x");
            List<UUID> newestFirst = portfolio("SALON", salon, count);

            JsonNode card = salonCard(SALONS + "?q=Salcount" + count + "x", salon);

            assertPhotos(card, newestFirst.subList(0, 10), count);
        }
    }

    @Test
    void should_orderSalonPhotosById_when_createdAtIsEqual() throws Exception {
        UUID salon = bookableSalon("Tiesalon");
        List<UUID> ascending = IntStream.rangeClosed(1, 12)
                .mapToObj(i -> UUID.fromString("00000000-0000-0000-0001-0000000000%02d".formatted(i)))
                .toList();
        ascending.forEach(id -> insertMedia(id, "SALON", salon, "PORTFOLIO", BASE));
        List<UUID> expected = new ArrayList<>(ascending);
        Collections.reverse(expected);

        JsonNode card = salonCard(SALONS + "?q=Tiesalon", salon);

        assertPhotos(card, expected.subList(0, 10), 12);
    }

    @Test
    void should_capAndCountPerProvider_when_pageHasSeveralProviders() throws Exception {
        UUID bigMaster = bookableMaster("Pairmaster");
        UUID smallMaster = bookableMaster("Pairmaster");
        UUID bigSalon = bookableSalon("Pairsalon Big");
        UUID smallSalon = bookableSalon("Pairsalon Small");
        List<UUID> bigMasterPhotos = portfolio("MASTER", bigMaster, 12);
        List<UUID> smallMasterPhotos = portfolio("MASTER", smallMaster, 3);
        List<UUID> bigSalonPhotos = portfolio("SALON", bigSalon, 12);
        List<UUID> smallSalonPhotos = portfolio("SALON", smallSalon, 3);

        assertPhotos(masterCard(MASTERS + "?q=Pairmaster", bigMaster), bigMasterPhotos.subList(0, 10), 12);
        assertPhotos(masterCard(MASTERS + "?q=Pairmaster", smallMaster), smallMasterPhotos, 3);
        assertPhotos(salonCard(SALONS + "?q=Pairsalon", bigSalon), bigSalonPhotos.subList(0, 10), 12);
        assertPhotos(salonCard(SALONS + "?q=Pairsalon", smallSalon), smallSalonPhotos, 3);
    }

    @Test
    void should_returnOnlySalonPhotos_when_itsMastersHavePhotos() throws Exception {
        UUID shared = bookableMaster("Sharedid");
        insertSalonWithId(shared, "Sharedid Salon");
        UUID salonMaster = BookableMasterSeeder.addBookableSalonMaster(jdbcTemplate, shared);
        portfolio("MASTER", salonMaster, 2);
        List<UUID> salonPhotos = portfolio("SALON", shared, 1);
        portfolio("MASTER", shared, 3);
        UUID bare = bookableSalon("Bare Studio");
        portfolio("MASTER", jdbcTemplate.queryForObject(
                "SELECT id FROM masters WHERE salon_id = ?", UUID.class, bare), 2);

        assertPhotos(salonCard(SALONS + "?q=Sharedid", shared), salonPhotos, 1);
        assertPhotos(salonCard(SALONS + "?q=Bare", bare), List.of(), 0);
    }

    @Test
    void should_returnOnlyMasterPhotos_when_salonSharesTheId() throws Exception {
        UUID shared = bookableMaster("Mirrorid");
        insertSalonWithId(shared, "Mirrorid Salon");
        BookableMasterSeeder.addBookableSalonMaster(jdbcTemplate, shared);
        List<UUID> masterPhotos = portfolio("MASTER", shared, 1);
        portfolio("SALON", shared, 3);

        assertPhotos(masterCard(MASTERS + "?q=Mirrorid", shared), masterPhotos, 1);
    }

    @Test
    void should_ignoreAvatarRows() throws Exception {
        UUID master = bookableMaster("Avatarmaster");
        UUID salon = bookableSalon("Avatar Studio");
        insertMedia(UUID.randomUUID(), "MASTER", master, "AVATAR", BASE.plusSeconds(100));
        insertMedia(UUID.randomUUID(), "SALON", salon, "AVATAR", BASE.plusSeconds(100));
        List<UUID> masterPhotos = portfolio("MASTER", master, 1);
        List<UUID> salonPhotos = portfolio("SALON", salon, 1);

        assertPhotos(masterCard(MASTERS + "?q=Avatarmaster", master), masterPhotos, 1);
        assertPhotos(salonCard(SALONS + "?q=Avatar", salon), salonPhotos, 1);
    }

    @Test
    void should_showNoPhotos_when_providerIsDeactivatedWhilePageIsCached() throws Exception {
        UUID master = bookableMaster("Gonemaster");
        UUID salon = bookableSalon("Gonesalon");
        List<UUID> masterPhotos = portfolio("MASTER", master, 2);
        List<UUID> salonPhotos = portfolio("SALON", salon, 2);
        assertPhotos(masterCard(MASTERS + "?q=Gonemaster", master), masterPhotos, 2);
        assertPhotos(salonCard(SALONS + "?q=Gonesalon", salon), salonPhotos, 2);

        jdbcTemplate.update("UPDATE masters SET is_active = FALSE WHERE id = ?", master);
        jdbcTemplate.update("UPDATE salons SET is_active = FALSE WHERE id = ?", salon);

        assertPhotos(masterCard(MASTERS + "?q=Gonemaster", master), List.of(), 0);
        assertPhotos(salonCard(SALONS + "?q=Gonesalon", salon), List.of(), 0);
    }

    @Test
    void should_dropPhotoAtOnce_when_removedWhilePageIsCached() throws Exception {
        UUID master = bookableMaster("Removemaster");
        UUID salon = bookableSalon("Removesalon");
        List<UUID> masterPhotos = portfolio("MASTER", master, 3);
        List<UUID> salonPhotos = portfolio("SALON", salon, 2);
        String masterUrl = MASTERS + "?q=Removemaster";
        String salonUrl = SALONS + "?q=Removesalon";
        assertPhotos(masterCard(masterUrl, master), masterPhotos, 3);
        assertPhotos(salonCard(salonUrl, salon), salonPhotos, 2);
        UUID masterUser = jdbcTemplate.queryForObject("SELECT user_id FROM masters WHERE id = ?", UUID.class, master);
        UUID owner = jdbcTemplate.queryForObject("SELECT owner_id FROM salons WHERE id = ?", UUID.class, salon);

        mediaService.deletePortfolioPhoto(masterUser, masterPhotos.get(0));
        assertPhotos(masterCard(masterUrl, master), masterPhotos.subList(1, 3), 2);
        assertThat(mediaService.deletePortfolioPhotoForModeration(masterPhotos.get(1))).isTrue();
        assertPhotos(masterCard(masterUrl, master), masterPhotos.subList(2, 3), 1);

        var ownerAuthentication = new UsernamePasswordAuthenticationToken(
                "owner", null, List.of(new SimpleGrantedAuthority("ROLE_SALON_OWNER")));
        ownerAuthentication.setDetails(owner);
        SecurityContextHolder.getContext().setAuthentication(ownerAuthentication);
        try {
            mediaService.deleteSalonPortfolioPhoto(owner, salon, salonPhotos.get(0));
        } finally {
            SecurityContextHolder.clearContext();
        }
        assertPhotos(salonCard(salonUrl, salon), salonPhotos.subList(1, 2), 1);
        assertThat(mediaService.deletePortfolioPhotoForModeration(salonPhotos.get(1))).isTrue();
        assertPhotos(salonCard(salonUrl, salon), List.of(), 0);
    }

    @Test
    void should_issueOneStatement_when_pageHasManyCards() throws Exception {
        List<UUID> many = IntStream.range(0, 20).mapToObj(i -> bookableMaster("Manycards")).toList();
        UUID single = bookableMaster("Onecard");
        many.forEach(id -> portfolio("MASTER", id, 2));
        portfolio("MASTER", single, 2);
        get(MASTERS + "?q=Manycards", null);
        get(MASTERS + "?q=Onecard", null);
        Statistics statistics = HibernateStatistics.enabledOn(entityManagerFactory);

        long beforeMany = statistics.getPrepareStatementCount();
        get(MASTERS + "?q=Manycards", null);
        long manyStatements = statistics.getPrepareStatementCount() - beforeMany;
        long beforeOne = statistics.getPrepareStatementCount();
        get(MASTERS + "?q=Onecard", null);
        long oneStatements = statistics.getPrepareStatementCount() - beforeOne;
        long beforeDirect = statistics.getPrepareStatementCount();
        List<MasterSearchResult> decorated = decorator.decorateMasters(many.stream()
                .map(id -> new MasterSearchResult(id, "M", "M", null, null, null, 0, null,
                        BigDecimal.ONE, BigDecimal.ONE, List.of(), null, null, null, List.of()))
                .toList());
        long directStatements = statistics.getPrepareStatementCount() - beforeDirect;

        assertThat(manyStatements).as("20 cards cost what 1 card costs").isEqualTo(oneStatements);
        assertThat(oneStatements).as("a cached page costs only the photo query").isEqualTo(1);
        assertThat(directStatements).isEqualTo(1);
        assertThat(decorated).hasSize(20).allSatisfy(card -> assertThat(card.photos()).hasSize(2));
    }

    @Test
    void should_neverShowPhotosOfHiddenProviders() throws Exception {
        ReviewAccountFixtures.IndependentMaster realMaster = reviewFixtures.independentMaster(false);
        ReviewAccountFixtures.IndependentMaster reviewMaster = reviewFixtures.independentMaster(true);
        ReviewAccountFixtures.SalonProvider realSalon = reviewFixtures.salon(false);
        ReviewAccountFixtures.SalonProvider reviewSalon = reviewFixtures.salon(true);
        List<UUID> realMasterPhotos = portfolio("MASTER", realMaster.masterId(), 1);
        List<UUID> reviewMasterPhotos = portfolio("MASTER", reviewMaster.masterId(), 1);
        List<UUID> realSalonPhotos = portfolio("SALON", realSalon.salonId(), 1);
        List<UUID> reviewSalonPhotos = portfolio("SALON", reviewSalon.salonId(), 1);
        String reviewClient = reviewFixtures.clientToken(true);
        reviewFixtures.publishFlags();

        assertPhotos(card(MASTERS, "masterId", realMaster.masterId(), null), realMasterPhotos, 1);
        assertPhotos(card(SALONS, "salonId", realSalon.salonId(), null), realSalonPhotos, 1);
        assertThat(get(MASTERS, null).getBody() + get(SALONS, null).getBody())
                .doesNotContain(reviewMasterPhotos.get(0).toString(), reviewSalonPhotos.get(0).toString());
        assertPhotos(card(MASTERS, "masterId", reviewMaster.masterId(), reviewClient), reviewMasterPhotos, 1);
        assertPhotos(card(SALONS, "salonId", reviewSalon.salonId(), reviewClient), reviewSalonPhotos, 1);
        assertThat(get(MASTERS, reviewClient).getBody() + get(SALONS, reviewClient).getBody())
                .doesNotContain(realMasterPhotos.get(0).toString(), realSalonPhotos.get(0).toString());
    }

    private void insertSalonWithId(UUID salonId, String name) {
        UUID owner = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, is_active, email_verified) "
                        + "VALUES (?, ?, ?, 'SALON_OWNER', true, true)",
                owner, "owner-" + owner + "@beautica.test", passwordEncoder.encode("test-password"));
        jdbcTemplate.update(
                "INSERT INTO salons (id, owner_id, name, city_id, is_active, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, true, NOW(), NOW())",
                salonId, owner, name, LocalityTestLookup.majorCityIdByName(jdbcTemplate, "Вінниця"));
    }
}
