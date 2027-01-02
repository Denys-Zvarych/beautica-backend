package com.beautica.common.observability;

import java.time.Clock;

import static org.mockito.Mockito.mock;

/** A real {@link JobHeartbeats} over a mocked table: the job's body runs, nothing is stored. */
public final class JobHeartbeatsTestSupport {

    private JobHeartbeatsTestSupport() {
    }

    public static JobHeartbeats heartbeats() {
        return heartbeats(mock(WatchState.class));
    }

    /** The same over {@code table}, so a test can see which run was recorded. */
    public static JobHeartbeats heartbeats(WatchState table) {
        return new JobHeartbeats(table, Clock.systemUTC());
    }
}
