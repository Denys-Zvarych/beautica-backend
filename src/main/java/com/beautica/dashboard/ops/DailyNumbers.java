package com.beautica.dashboard.ops;

import com.beautica.common.observability.JobHeartbeats;
import com.beautica.common.observability.WatchState;
import com.beautica.config.appcheck.AppCheckMode;
import com.beautica.dashboard.ops.DailyNumbersRepository.Activity;
import com.beautica.dashboard.ops.DailyNumbersRepository.CodeNumbers;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Phase 795 (D2, D9) — the numbers of one morning mail. A {@code null} component could not be read.
 *
 * @param now    when they were read
 * @param alarms the {@code alarm:<service>} rows; {@code null} when not readable
 */
public record DailyNumbers(
        Instant now,
        Users users,
        Bookings bookings,
        Push push,
        CodeNumbers codes,
        AppCheck appCheck,
        Long givenUp,
        List<JobHeartbeats.Beat> jobs,
        List<WatchState.Tally> alarms) {

    public record Users(Map<String, Long> byRole, Activity activity) {
    }

    public record Bookings(Map<String, Long> bySource, Activity app, Activity link) {
    }

    public record Push(long added, Activity activity) {
    }

    /**
     * @param proven whether App Check has worked once (793); meaningless while {@code OFF}
     * @param builds the {@code app-check:<build>} rows, counted since the last mail; {@code null} while {@code OFF}
     */
    public record AppCheck(AppCheckMode mode, boolean proven, List<WatchState.Tally> builds) {
    }
}
