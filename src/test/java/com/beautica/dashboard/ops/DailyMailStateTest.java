package com.beautica.dashboard.ops;

import com.beautica.common.observability.WatchState;
import com.beautica.support.MutableTestClock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("DailyMailState — the 5 minutes without a good read (phase 795 D6)")
class DailyMailStateTest {

    private final MutableTestClock clock = new MutableTestClock(Instant.parse("2027-01-02T10:00:00Z"));
    private final WatchState watchState = mock(WatchState.class);
    private final DailyMailState state = new DailyMailState(watchState, clock);

    @Test
    @DisplayName("just started and not read yet: UP; still not read after 5 min: STALE")
    void should_beStaleAfterFiveMinutes_when_neverRead() {
        assertThat(state.isStale()).isFalse();
        clock.advance(Duration.ofMinutes(5));
        assertThat(state.isStale()).isFalse();
        clock.advance(Duration.ofSeconds(1));

        assertThat(state.isStale()).isTrue();
    }

    @Test
    @DisplayName("a fresh mail, then no good read for more than 5 min: STALE")
    void should_beStale_when_lastGoodReadIsOld() {
        when(watchState.row(DailyMailState.ROW)).thenReturn(Optional.of(
                new WatchState.Row(DailyMailState.ROW, clock.instant(), 0, null, null)));
        state.refresh();
        clock.advance(Duration.ofMinutes(5));
        assertThat(state.isStale()).isFalse();
        clock.advance(Duration.ofSeconds(1));

        assertThat(state.isStale()).isTrue();
    }

    @Test
    @DisplayName("D12: a good read that finds no accepted mail ever is STALE")
    void should_beStale_when_goodReadFindsNoMail() {
        when(watchState.row(DailyMailState.ROW)).thenReturn(Optional.empty());

        state.refresh();

        assertThat(state.isStale()).isTrue();
    }

}
