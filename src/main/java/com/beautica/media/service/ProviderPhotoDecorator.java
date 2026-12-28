package com.beautica.media.service;

import com.beautica.common.repository.ConnectionPoolProbe;
import com.beautica.media.repository.MediaRepository;
import com.beautica.media.repository.MediaRepository.CardPhotoRow;
import com.beautica.search.dto.MasterSearchResult;
import com.beautica.search.dto.SalonSearchResult;
import com.beautica.search.dto.SearchCardPhoto;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Adds each master/salon search card's newest work photos and their total (phase 755), per request, AFTER the
 * shared {@code search:*} cache read — the same shape as {@code ProviderFavoriteDecorator}. Never call it from a
 * cached method: a photo removed by its owner or by moderation must be gone from the very next answer.
 *
 * <p>One query per page. Photos never hold up or break a search (D6): on a saturated pool, a query over 1 s or
 * any failure the cards are returned without photos and {@value #SKIPPED_COUNTER} counts it by reason.</p>
 */
@Slf4j
@Component
public class ProviderPhotoDecorator {

    static final int MAX_PHOTOS = 10;
    static final String SKIPPED_COUNTER = "beautica.search.photos.skipped";
    static final String REASON_POOL_EXHAUSTED = "pool_exhausted";
    static final String REASON_QUERY_FAILED = "query_failed";

    private final MediaRepository mediaRepository;
    private final ConnectionPoolProbe poolProbe;
    private final MeterRegistry meterRegistry;
    private final TransactionTemplate readTx;

    public ProviderPhotoDecorator(MediaRepository mediaRepository, ConnectionPoolProbe poolProbe,
                                  MeterRegistry meterRegistry, PlatformTransactionManager transactionManager) {
        this.mediaRepository = mediaRepository;
        this.poolProbe = poolProbe;
        this.meterRegistry = meterRegistry;
        // Programmatic (not @Transactional) so the pool check runs BEFORE a connection is acquired.
        this.readTx = new TransactionTemplate(transactionManager);
        this.readTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.readTx.setReadOnly(true);
    }

    /** A master search page with each master's personal portfolio photos. */
    public List<MasterSearchResult> decorateMasters(List<MasterSearchResult> results) {
        return decorateAll(results, MasterSearchResult::masterId,
                mediaRepository::findMasterCardPhotos, MasterSearchResult::withPhotos);
    }

    /** A salon search page with each salon's own portfolio photos. */
    public List<SalonSearchResult> decorateSalons(List<SalonSearchResult> results) {
        return decorateAll(results, SalonSearchResult::salonId,
                mediaRepository::findSalonCardPhotos, SalonSearchResult::withPhotos);
    }

    /** Returns {@code items} untouched for an empty page, a skipped read or a page without photos. */
    private <T> List<T> decorateAll(List<T> items, Function<T, UUID> idOf,
                                    BiFunction<UUID[], Integer, List<CardPhotoRow>> query,
                                    WithPhotos<T> withPhotos) {
        if (items.isEmpty()) {
            return items;
        }
        Map<UUID, List<CardPhotoRow>> photos = readPhotos(items.stream().map(idOf).toArray(UUID[]::new), query);
        if (photos.isEmpty()) {
            return items;
        }
        return items.stream()
                .map(item -> {
                    List<CardPhotoRow> rows = photos.get(idOf.apply(item));
                    return rows == null ? item : withPhotos.apply(item, toPhotos(rows), totalOf(rows));
                })
                .toList();
    }

    private Map<UUID, List<CardPhotoRow>> readPhotos(UUID[] ids,
                                                     BiFunction<UUID[], Integer, List<CardPhotoRow>> query) {
        if (!poolProbe.canAcquireWithoutWaiting()) {
            countSkipped(REASON_POOL_EXHAUSTED);
            return Map.of();
        }
        try {
            List<CardPhotoRow> rows = readTx.execute(status -> query.apply(ids, MAX_PHOTOS));
            // groupingBy keeps the query's newest-first order inside each provider's list.
            return rows.stream().collect(Collectors.groupingBy(CardPhotoRow::getEntityId));
        } catch (RuntimeException failure) {
            countSkipped(REASON_QUERY_FAILED);
            // Class only: a driver message can carry SQL and ids.
            log.warn("Search card photos skipped: {}", failure.getClass().getSimpleName());
            return Map.of();
        }
    }

    private void countSkipped(String reason) {
        meterRegistry.counter(SKIPPED_COUNTER, "reason", reason).increment();
    }

    private static List<SearchCardPhoto> toPhotos(List<CardPhotoRow> rows) {
        return rows.stream().map(row -> new SearchCardPhoto(row.getId(), row.getUrl())).toList();
    }

    private static int totalOf(List<CardPhotoRow> rows) {
        return Math.toIntExact(rows.get(0).getTotal());
    }

    @FunctionalInterface
    private interface WithPhotos<T> {
        T apply(T item, List<SearchCardPhoto> photos, int photoCount);
    }
}
