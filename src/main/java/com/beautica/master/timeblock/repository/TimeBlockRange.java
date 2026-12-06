package com.beautica.master.timeblock.repository;

import java.time.Instant;
import java.util.UUID;

/** Description-free projection of a calendar note for the slot busy-interval merge (Phase 611). */
public record TimeBlockRange(UUID masterId, Instant startsAt, Instant endsAt) {
}
