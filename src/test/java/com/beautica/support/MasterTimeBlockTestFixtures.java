package com.beautica.support;

import com.beautica.master.timeblock.entity.MasterTimeBlock;
import com.beautica.master.timeblock.repository.MasterTimeBlockRepository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

/**
 * Phase 611 — the one place tests seed calendar notes outside the HTTP write path (slot-path tests where a validation
 * rule must not mask a merge bug, and the 500-note cap). Goes through the entity factory + repository, never raw SQL,
 * so a column or constraint change breaks here once instead of in every suite.
 */
public final class MasterTimeBlockTestFixtures {

    public static final String DEFAULT_DESCRIPTION = "Стоматолог";

    private final MasterTimeBlockRepository repository;

    public MasterTimeBlockTestFixtures(MasterTimeBlockRepository repository) {
        this.repository = repository;
    }

    public UUID save(UUID masterId, OffsetDateTime from, OffsetDateTime to) {
        return save(masterId, from, to, DEFAULT_DESCRIPTION);
    }

    public UUID save(UUID masterId, OffsetDateTime from, OffsetDateTime to, String description) {
        return save(masterId, from.toInstant(), to.toInstant(), description);
    }

    public UUID save(UUID masterId, Instant from, Instant to, String description) {
        return repository.saveAndFlush(MasterTimeBlock.create(masterId, from, to, description, null)).getId();
    }

    /** {@code count} non-overlapping 30-minute notes starting {@code firstStartInHours} from now, one per hour. */
    public void saveFutureNotes(UUID masterId, int count, int firstStartInHours) {
        Instant base = Instant.now().plus(firstStartInHours, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MINUTES);
        List<MasterTimeBlock> notes = IntStream.range(0, count)
                .mapToObj(i -> MasterTimeBlock.create(masterId, base.plus(i, ChronoUnit.HOURS),
                        base.plus(i, ChronoUnit.HOURS).plus(30, ChronoUnit.MINUTES), "n", null))
                .toList();
        repository.saveAllAndFlush(notes);
    }
}
