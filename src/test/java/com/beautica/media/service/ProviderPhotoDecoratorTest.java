package com.beautica.media.service;

import com.beautica.common.repository.ConnectionPoolProbe;
import com.beautica.media.repository.MediaRepository;
import com.beautica.media.repository.MediaRepository.CardPhotoRow;
import com.beautica.search.dto.MasterSearchResult;
import com.beautica.search.dto.SalonSearchResult;
import com.beautica.search.dto.SearchCardPhoto;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ProviderPhotoDecoratorTest {

    @Mock private MediaRepository mediaRepository;
    @Mock private ConnectionPoolProbe poolProbe;
    @Mock private PlatformTransactionManager transactionManager;

    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private ProviderPhotoDecorator decorator;

    private record Row(UUID getEntityId, UUID id, String url, long total) implements CardPhotoRow {
        @Override public UUID getId() { return id; }
        @Override public String getUrl() { return url; }
        @Override public long getTotal() { return total; }
    }

    @BeforeEach
    void setUp() {
        decorator = new ProviderPhotoDecorator(mediaRepository, poolProbe, meterRegistry, transactionManager);
    }

    @Test
    void should_runNoQuery_when_pageIsEmpty() {
        List<MasterSearchResult> masters = decorator.decorateMasters(List.of());
        List<SalonSearchResult> salons = decorator.decorateSalons(List.of());

        assertThat(masters).isEmpty();
        assertThat(salons).isEmpty();
        verifyNoInteractions(mediaRepository, poolProbe, transactionManager);
    }

    @Test
    void should_returnCardsWithoutPhotos_when_queryFails() {
        List<MasterSearchResult> cards = List.of(card(UUID.randomUUID()));
        poolAndTransactionAvailable();
        when(mediaRepository.findMasterCardPhotos(any(), anyInt())).thenThrow(new QueryTimeoutException("secret"));

        List<MasterSearchResult> result = decorator.decorateMasters(cards);

        assertThat(result).isEqualTo(cards);
        assertThat(result.get(0).photos()).isEmpty();
        assertThat(result.get(0).photoCount()).isZero();
        assertThat(skipped(ProviderPhotoDecorator.REASON_QUERY_FAILED)).isEqualTo(1);
    }

    @Test
    void should_keepOrderAndOtherFields_when_decorating() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        UUID third = UUID.randomUUID();
        Row newer = new Row(third, UUID.randomUUID(), "https://m/a", 14);
        Row older = new Row(third, UUID.randomUUID(), "https://m/b", 14);
        List<MasterSearchResult> cards = List.of(card(first).withIsFavorite(true), card(second), card(third));
        poolAndTransactionAvailable();
        when(mediaRepository.findMasterCardPhotos(any(), anyInt())).thenReturn(List.of(newer, older));

        List<MasterSearchResult> result = decorator.decorateMasters(cards);

        assertThat(result).extracting(MasterSearchResult::masterId).containsExactly(first, second, third);
        assertThat(result.get(0)).isEqualTo(cards.get(0));
        assertThat(result.get(2).photos()).containsExactly(
                new SearchCardPhoto(newer.id(), newer.url()), new SearchCardPhoto(older.id(), older.url()));
        assertThat(result.get(2).photoCount()).isEqualTo(14);
        assertThat(result.get(2).withPhotos(List.of(), 0)).isEqualTo(cards.get(2));
    }

    @Test
    void should_keepEveryOtherField_when_copyingBothCardTypes() {
        MasterSearchResult master = new MasterSearchResult(UUID.randomUUID(), "first", "last", "city",
                "district", 4.5, 7, "avatar", BigDecimal.ONE, BigDecimal.TEN, List.of("service"), "street",
                "building", "note", List.of("matched"), true, List.of(), 0);
        SalonSearchResult salon = new SalonSearchResult(UUID.randomUUID(), "name", "city", "district",
                "avatar", BigDecimal.ONE, BigDecimal.TEN, List.of("service"), "street", "building", "note",
                List.of("matched"), true, List.of(), 0, new BigDecimal("4.50"), 3);
        List<SearchCardPhoto> photos = List.of(new SearchCardPhoto(UUID.randomUUID(), "https://m/a"));

        MasterSearchResult masterCopy = master.withPhotos(photos, 14);
        SalonSearchResult salonCopy = salon.withPhotos(photos, 14);

        assertOnlyPhotosChanged(masterCopy, master, photos);
        assertOnlyPhotosChanged(salonCopy, salon, photos);
        assertThat(masterCopy.withIsFavorite(true)).isEqualTo(masterCopy);
        assertThat(salonCopy.withIsFavorite(true)).isEqualTo(salonCopy);
        assertThat(masterCopy.withoutStreetAddress().photos()).isEqualTo(photos);
        assertThat(salonCopy.withoutStreetAddress().photos()).isEqualTo(photos);
        assertThat(masterCopy.withoutStreetAddress().photoCount()).isEqualTo(14);
        assertThat(salonCopy.withoutStreetAddress().photoCount()).isEqualTo(14);
    }

    private static void assertOnlyPhotosChanged(Record copy, Record original, List<SearchCardPhoto> photos) {
        assertThat(copy).usingRecursiveComparison().ignoringFields("photos", "photoCount").isEqualTo(original);
        assertThat(copy).hasFieldOrPropertyWithValue("photos", photos)
                .hasFieldOrPropertyWithValue("photoCount", 14);
    }

    @Test
    void should_skipQuery_when_poolIsExhausted() {
        List<SalonSearchResult> cards = List.of(new SalonSearchResult(UUID.randomUUID(), "S", null, null, null,
                null, null, List.of(), null, null, null, List.of()));
        when(poolProbe.canAcquireWithoutWaiting()).thenReturn(false);

        List<SalonSearchResult> result = decorator.decorateSalons(cards);

        assertThat(result).isEqualTo(cards);
        verify(mediaRepository, never()).findSalonCardPhotos(any(), anyInt());
        verifyNoInteractions(transactionManager);
        assertThat(skipped(ProviderPhotoDecorator.REASON_POOL_EXHAUSTED)).isEqualTo(1);
    }

    private void poolAndTransactionAvailable() {
        when(poolProbe.canAcquireWithoutWaiting()).thenReturn(true);
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus(true));
    }

    private double skipped(String reason) {
        return meterRegistry.counter(ProviderPhotoDecorator.SKIPPED_COUNTER, "reason", reason).count();
    }

    private static MasterSearchResult card(UUID masterId) {
        return new MasterSearchResult(masterId, "Olha", "M", "Київ", null, null, 0, null,
                BigDecimal.TEN, BigDecimal.TEN, List.of(), null, null, null, List.of());
    }
}
