package com.beautica.master.timeblock.repository;

import java.time.Instant;
import java.util.UUID;

/** One note's master and range — the row of {@link MasterTimeBlockRepository#findRangesOverlappingForMasters}. */
public interface TimeBlockMasterRange {

    UUID getMasterId();

    Instant getStartsAt();

    Instant getEndsAt();
}
