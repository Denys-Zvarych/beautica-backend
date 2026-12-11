package com.beautica.clientnote.service;

import com.beautica.clientnote.repository.ClientNoteRepository;
import com.beautica.media.service.AfterCommitBlobPurger;
import com.beautica.media.service.MediaService;
import com.beautica.media.service.PrivateBlobPurgeQueue;
import com.beautica.media.service.PrivateBlobStorage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("ClientNotePhotoStore — purgeAfterCommit (phase 627)")
class ClientNotePhotoStoreTest {

    private final MediaService mediaService = mock(MediaService.class);
    private final PrivateBlobStorage storage = mock(PrivateBlobStorage.class);
    private final AfterCommitBlobPurger purger = mock(AfterCommitBlobPurger.class);
    private final PrivateBlobPurgeQueue queue = mock(PrivateBlobPurgeQueue.class);
    private final ClientNoteRepository repository = mock(ClientNoteRepository.class);
    private final ClientNotePhotoStore store =
            new ClientNotePhotoStore(mediaService, storage, purger, queue, repository);

    @Test
    void should_enqueueBeforeRegisteringAfterCommit_when_keysGiven() {
        List<String> keys = List.of("client-notes/a/1.jpg", "client-notes/a/2.jpg");

        store.purgeAfterCommit(keys);

        InOrder order = inOrder(queue, purger);
        order.verify(queue).enqueue(keys);
        order.verify(purger).purgeAfterCommit(eq(keys), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void should_completeOnlySucceededKeys_when_wrapperRuns() {
        List<String> keys = List.of("k1", "k2", "k3");
        when(storage.deleteFiles(keys)).thenReturn(Set.of("k2"));
        ArgumentCaptor<Function<Collection<String>, Set<String>>> deleter = ArgumentCaptor.forClass(Function.class);
        store.purgeAfterCommit(keys);
        verify(purger).purgeAfterCommit(eq(keys), any(), deleter.capture());

        Set<String> failed = deleter.getValue().apply(keys);

        assertThat(failed).containsExactly("k2");
        ArgumentCaptor<Collection<String>> completed = ArgumentCaptor.forClass(Collection.class);
        verify(queue).complete(completed.capture());
        assertThat(completed.getValue()).containsExactlyInAnyOrder("k1", "k3");
    }

    @Test
    void should_doNothing_when_keysEmpty() {
        store.purgeAfterCommit(List.of());

        verify(queue, never()).enqueue(any());
        verify(purger, never()).purgeAfterCommit(any(), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void should_enqueueThenDeleteThenComplete_when_discardingUnreferencedKey() {
        when(repository.existsPhotoKey("k1")).thenReturn(false);
        when(storage.deleteFiles(any())).thenReturn(Set.of());

        store.discardUnlessReferenced("k1");

        InOrder order = inOrder(queue, storage);
        order.verify(queue).enqueueStandalone(List.of("k1"));
        order.verify(storage).deleteFiles(List.of("k1"));
        order.verify(queue).complete(any());
    }

    @Test
    void should_deleteDirectlyWithoutThrowing_when_enqueueFails() {
        when(repository.existsPhotoKey("k1")).thenReturn(false);
        org.mockito.Mockito.doThrow(new IllegalStateException("db")).when(queue).enqueueStandalone(any());
        when(storage.deleteFiles(any())).thenReturn(Set.of());

        store.discardUnlessReferenced("k1");

        verify(storage).deleteFiles(List.of("k1"));
        verify(queue, never()).complete(any());
    }

    @Test
    void should_keepRowAndNotThrow_when_directDeleteFails() {
        when(repository.existsPhotoKey("k1")).thenReturn(false);
        when(storage.deleteFiles(any())).thenThrow(new IllegalStateException("r2"));

        store.discardUnlessReferenced("k1");

        verify(queue).enqueueStandalone(List.of("k1"));
        verify(queue, never()).complete(any());
    }

    @Test
    void should_notEnqueueOrDelete_when_keyReferenced() {
        when(repository.existsPhotoKey("k1")).thenReturn(true);

        store.discardUnlessReferenced("k1");

        verify(queue, never()).enqueueStandalone(any());
        verify(storage, never()).deleteFiles(any());
    }
}
