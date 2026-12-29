package com.beautica.search.service;

import com.beautica.common.exception.SearchBusyException;
import com.beautica.common.repository.ConnectionPoolProbe;
import com.beautica.common.security.ReviewViewerSide;
import com.beautica.search.dto.MasterSearchRequest;
import com.beautica.search.dto.SearchPeriod;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionTimedOutException;

import java.time.LocalDate;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@DisplayName("DatedSearchService — which refusal reason a failed computation records (phase 757 D16)")
class DatedSearchServiceTest {

    private final SearchService searchService = mock(SearchService.class);
    private final ConnectionPoolProbe probe = mock(ConnectionPoolProbe.class);
    private final DatedSearchRefusals refusals = mock(DatedSearchRefusals.class);
    private final DatedSearchService service = new DatedSearchService(
            searchService, new ConcurrentMapCacheManager(), new DatedSearchGate(refusal -> { }), probe,
            mock(ReviewViewerSide.class), refusals);

    @BeforeEach
    void freeConnection() {
        when(probe.canAcquireWithoutWaiting()).thenReturn(true);
    }

    private void assertBusyWith(RuntimeException failure, DatedSearchRefusals.Reason reason) {
        when(searchService.loadMastersInPeriod(any(), any(), any())).thenThrow(failure);

        assertBusy(reason);
    }

    private void assertBusy(DatedSearchRefusals.Reason reason) {
        MasterSearchRequest request = new MasterSearchRequest(
                null, null, null, null, null, null, null, null, null, null, null, null);
        SearchPeriod period = new SearchPeriod(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 1));

        assertThatThrownBy(() -> service.searchMasters(request, period, PageRequest.of(0, 20), UUID.randomUUID()))
                .isInstanceOf(SearchBusyException.class);

        verify(refusals).record(reason);
        verifyNoMoreInteractions(refusals);
    }

    @Test
    void should_recordNoConnection_when_transactionCannotBeCreated() {
        assertBusyWith(new CannotCreateTransactionException("no connection"),
                DatedSearchRefusals.Reason.NO_CONNECTION);
    }

    @Test
    void should_recordTimeout_when_transactionTimesOut() {
        assertBusyWith(new TransactionTimedOutException("expired"), DatedSearchRefusals.Reason.TIMEOUT);
    }

    @Test
    void should_recordTimeout_when_statementTimesOut() {
        assertBusyWith(new QueryTimeoutException("cancelled"), DatedSearchRefusals.Reason.TIMEOUT);
    }

    @Test
    void should_recordNoConnection_when_poolHasNoFreeConnection() {
        when(probe.canAcquireWithoutWaiting()).thenReturn(false);

        assertBusy(DatedSearchRefusals.Reason.NO_CONNECTION);
    }
}
