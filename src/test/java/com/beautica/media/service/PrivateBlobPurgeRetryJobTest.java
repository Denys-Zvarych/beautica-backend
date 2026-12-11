package com.beautica.media.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.media.repository.PrivateBlobPurgeRepository.Claimed;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("PrivateBlobPurgeRetryJob")
class PrivateBlobPurgeRetryJobTest {

    private final PrivateBlobPurgeQueue queue = mock(PrivateBlobPurgeQueue.class);
    private final PrivateBlobStorage storage = mock(PrivateBlobStorage.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final PrivateBlobPurgeRetryJob job = new PrivateBlobPurgeRetryJob(queue, storage, meters);
    private ListAppender<ILoggingEvent> logs;
    private Logger logger;

    @BeforeEach
    void setUp() {
        logger = (Logger) LoggerFactory.getLogger(PrivateBlobPurgeRetryJob.class);
        logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        when(storage.isEnabled()).thenReturn(true);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
    }

    private static List<Claimed> claims(int attempts, String... keys) {
        return java.util.Arrays.stream(keys).map(k -> new Claimed(k, attempts)).toList();
    }

    @Test
    void should_deleteAll_when_storageSucceeds() {
        List<Claimed> batch = claims(1, "k1", "k2");
        when(queue.claimDue(PrivateBlobPurgeRetryJob.BATCH_SIZE)).thenReturn(batch).thenReturn(List.of());
        when(storage.deleteFiles(anyCollection())).thenReturn(Set.of());

        int deleted = job.runOnce();

        assertThat(deleted).isEqualTo(2);
        verify(queue).finish(eq(batch), eq(List.of()), any());
    }

    @Test
    void should_rescheduleOnlyFailedAsPartial_when_storageReturnsSome() {
        List<Claimed> batch = claims(1, "k1", "k2", "k3");
        when(queue.claimDue(anyInt())).thenReturn(batch).thenReturn(List.of());
        when(storage.deleteFiles(anyCollection())).thenReturn(Set.of("k2"));

        int deleted = job.runOnce();

        assertThat(deleted).isEqualTo(2);
        verify(queue).finish(List.of(batch.get(0), batch.get(2)), List.of(batch.get(1)), "PARTIAL");
        assertThat(meters.counter(PrivateBlobPurgeRetryJob.FAILED_KEYS_METRIC).count()).isEqualTo(1.0);
    }

    @Test
    void should_rescheduleAllWithClassName_when_storageThrows() {
        List<Claimed> batch = claims(1, "k1", "k2");
        when(queue.claimDue(anyInt())).thenReturn(batch).thenReturn(List.of());
        when(storage.deleteFiles(anyCollection())).thenThrow(new IllegalStateException("bucket secret-bucket"));

        int deleted = job.runOnce();

        assertThat(deleted).isZero();
        verify(queue).finish(List.of(), batch, "IllegalStateException");
    }

    @Test
    void should_deleteAll_when_storageDisabledReturnsEmptySet() {
        List<Claimed> batch = claims(3, "k1");
        when(queue.claimDue(anyInt())).thenReturn(batch).thenReturn(List.of());
        when(storage.deleteFiles(anyCollection())).thenReturn(Set.of());

        assertThat(job.runOnce()).isEqualTo(1);
    }

    @Test
    void should_logOneErrorWithoutKeys_when_attemptsReachTenAndTwenty() {
        List<Claimed> batch = List.of(new Claimed("secret-key-a", 10), new Claimed("secret-key-b", 20),
                new Claimed("secret-key-c", 3));
        when(queue.claimDue(anyInt())).thenReturn(batch).thenReturn(List.of());
        when(storage.deleteFiles(anyCollection())).thenReturn(Set.of("secret-key-a", "secret-key-b", "secret-key-c"));
        when(queue.oldestEnqueuedAt()).thenReturn(Optional.of(Instant.parse("2026-12-01T00:00:00Z")));

        job.runOnce();

        List<ILoggingEvent> errors = logs.list.stream().filter(e -> e.getLevel().toString().equals("ERROR")).toList();
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0).getFormattedMessage()).contains("count=2").contains("attempts>=10")
                .doesNotContain("secret-key");
    }

    @Test
    void should_logNoError_when_failedAttemptsNotMultipleOfTen() {
        List<Claimed> batch = claims(9, "k1");
        when(queue.claimDue(anyInt())).thenReturn(batch).thenReturn(List.of());
        when(storage.deleteFiles(anyCollection())).thenReturn(Set.of("k1"));

        job.runOnce();

        assertThat(logs.list).noneMatch(e -> e.getLevel().toString().equals("ERROR"));
    }

    @Test
    void should_notCallStorage_when_claimEmpty() {
        when(queue.claimDue(anyInt())).thenReturn(List.of());

        int deleted = job.runOnce();

        assertThat(deleted).isZero();
        verify(storage, never()).deleteFiles(anyCollection());
    }

    @Test
    void should_stopAtMaxBatches_when_backlogIsLarge() {
        List<Claimed> batch = claims(1, IntStream.range(0, 100).mapToObj(i -> "k" + i).toArray(String[]::new));
        when(queue.claimDue(anyInt())).thenReturn(batch);
        when(storage.deleteFiles(anyCollection())).thenReturn(Set.of());

        int deleted = job.runOnce();

        verify(queue, times(PrivateBlobPurgeRetryJob.MAX_BATCHES_PER_TICK)).claimDue(PrivateBlobPurgeRetryJob.BATCH_SIZE);
        assertThat(deleted).isEqualTo(100 * PrivateBlobPurgeRetryJob.MAX_BATCHES_PER_TICK);
    }

    @Test
    void should_claimOnce_when_r2Throws() {
        when(queue.claimDue(anyInt())).thenReturn(claims(1, "k1", "k2"));
        when(storage.deleteFiles(anyCollection())).thenThrow(new IllegalStateException("r2 down"));

        int deleted = job.runOnce();

        assertThat(deleted).isZero();
        verify(queue, times(1)).claimDue(PrivateBlobPurgeRetryJob.BATCH_SIZE);
        verify(queue).finish(eq(List.of()), any(), any());
    }

    @Test
    void should_claimOnce_when_everyKeyFails() {
        when(queue.claimDue(anyInt())).thenReturn(claims(1, "k1", "k2"));
        when(storage.deleteFiles(anyCollection())).thenReturn(Set.of("k1", "k2"));

        job.runOnce();

        verify(queue, times(1)).claimDue(anyInt());
    }

    @Test
    void should_keepLooping_when_batchPartiallySucceeds() {
        when(queue.claimDue(anyInt())).thenReturn(claims(1, "k1", "k2"));
        when(storage.deleteFiles(anyCollection())).thenReturn(Set.of("k2"));

        job.runOnce();

        verify(queue, times(PrivateBlobPurgeRetryJob.MAX_BATCHES_PER_TICK)).claimDue(anyInt());
    }

    @Test
    void should_returnZeroWithoutClaiming_when_storageDisabled() {
        when(storage.isEnabled()).thenReturn(false);

        int deleted = job.runOnce();

        assertThat(deleted).isZero();
        verify(queue, never()).claimDue(anyInt());
        verify(storage, never()).deleteFiles(anyCollection());
    }
}
