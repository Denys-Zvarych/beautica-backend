package com.beautica.common.security;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReviewAccountRegistryTest {

    private final ReviewAccountSnapshotRepository repository = mock(ReviewAccountSnapshotRepository.class);
    private final List<Long> sleeps = new ArrayList<>();

    private ReviewAccountRegistry registry() {
        return new ReviewAccountRegistry(repository, new SimpleMeterRegistry(), sleeps::add);
    }

    private static ReviewAccountRegistry.Snapshot snapshotWith(UUID masterId) {
        return new ReviewAccountRegistry.Snapshot(Set.of(), Set.of(masterId), Set.of(), Set.of(), Set.of());
    }

    @Test
    void should_loadSnapshotAndBecomeLoaded_when_firstLoadSucceeds() {
        UUID masterId = UUID.randomUUID();
        when(repository.load()).thenReturn(snapshotWith(masterId));
        ReviewAccountRegistry registry = registry();

        registry.afterSingletonsInstantiated();

        assertThat(registry.isLoaded()).isTrue();
        assertThat(registry.isReviewMaster(masterId)).isTrue();
        assertThat(sleeps).isEmpty();
    }

    @Test
    void should_retryWithBackoffAndRecover_when_firstLoadThrows() {
        UUID masterId = UUID.randomUUID();
        when(repository.load()).thenThrow(new IllegalStateException("db down")).thenReturn(snapshotWith(masterId));
        ReviewAccountRegistry registry = registry();
        assertThat(registry.isLoaded()).isFalse();

        registry.afterSingletonsInstantiated();

        assertThat(registry.isLoaded()).isTrue();
        assertThat(registry.isReviewMaster(masterId)).isTrue();
        assertThat(sleeps).containsExactly(250L);
        verify(repository, times(2)).load();
    }

    @Test
    void should_failStartup_when_everyAttemptFails() {
        when(repository.load()).thenThrow(new IllegalStateException("db down"));
        ReviewAccountRegistry registry = registry();

        assertThatThrownBy(registry::afterSingletonsInstantiated).isInstanceOf(IllegalStateException.class);

        assertThat(registry.isLoaded()).isFalse();
        verify(repository, times(ReviewAccountRegistry.STARTUP_ATTEMPTS)).load();
    }

    @Test
    void should_keepLastGoodSnapshot_when_laterRefreshFails() {
        UUID masterId = UUID.randomUUID();
        when(repository.load()).thenReturn(snapshotWith(masterId)).thenThrow(new IllegalStateException("db down"));
        ReviewAccountRegistry registry = registry();
        registry.refresh();

        boolean ok = registry.refresh();

        assertThat(ok).isFalse();
        assertThat(registry.isLoaded()).isTrue();
        assertThat(registry.isReviewMaster(masterId)).isTrue();
    }
}
