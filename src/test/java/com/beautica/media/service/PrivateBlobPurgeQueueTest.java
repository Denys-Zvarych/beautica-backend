package com.beautica.media.service;

import com.beautica.media.repository.PrivateBlobPurgeRepository;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

@DisplayName("PrivateBlobPurgeQueue")
class PrivateBlobPurgeQueueTest {

    @ParameterizedTest
    @CsvSource({"1,5", "2,10", "3,20", "4,40", "5,80", "6,160", "7,320", "8,360", "9,360", "10,360", "11,360",
            "12,360", "1000,360"})
    void should_followBackoffTable_when_attemptsGrow(int attempts, long expectedMinutes) {
        assertThat(PrivateBlobPurgeQueue.backoff(attempts)).isEqualTo(Duration.ofMinutes(expectedMinutes));
    }

    @Test
    void should_dropFailedKeys_when_completeKeysComputed() {
        Set<String> remaining = PrivateBlobPurgeQueue.keysMinus(List.of("a", "b", "c"), Set.of("b"));

        assertThat(remaining).containsExactlyInAnyOrder("a", "c");
    }

    @Test
    void should_deleteRows_when_completeCalled() {
        PrivateBlobPurgeRepository repository = mock(PrivateBlobPurgeRepository.class);
        PrivateBlobPurgeQueue queue = new PrivateBlobPurgeQueue(repository);

        queue.complete(List.of("a", "b"));

        verify(repository).deleteKeys(List.of("a", "b"));
    }

    @Test
    void should_delegateToRepository_when_enqueueStandalone() {
        PrivateBlobPurgeRepository repository = mock(PrivateBlobPurgeRepository.class);
        PrivateBlobPurgeQueue queue = new PrivateBlobPurgeQueue(repository);

        queue.enqueueStandalone(List.of("a", "b"));

        verify(repository).enqueue(List.of("a", "b"));
    }

    @Test
    void should_insertKeysInSortedOrder_when_enqueueCalled() {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        PrivateBlobPurgeRepository repository = new PrivateBlobPurgeRepository(jdbc);

        repository.enqueue(List.of("client-notes/c", "client-notes/a", "client-notes/b"));

        ArgumentCaptor<SqlParameterSource[]> batch = ArgumentCaptor.forClass(SqlParameterSource[].class);
        verify(jdbc).batchUpdate(org.mockito.ArgumentMatchers.anyString(), batch.capture());
        assertThat(java.util.Arrays.stream(batch.getValue()).map(p -> p.getValue("key")))
                .containsExactly("client-notes/a", "client-notes/b", "client-notes/c");
    }
}
