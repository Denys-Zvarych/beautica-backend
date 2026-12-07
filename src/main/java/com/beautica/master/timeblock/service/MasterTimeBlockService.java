package com.beautica.master.timeblock.service;

import com.beautica.booking.service.MasterTimeBlockBookingGate;
import com.beautica.booking.service.SlotCalculationService;
import com.beautica.common.TimeZones;
import com.beautica.common.exception.FieldValidationException;
import com.beautica.common.exception.NotFoundException;
import com.beautica.common.exception.TimeBlockLimitReachedException;
import com.beautica.common.security.AuthorizationService;
import com.beautica.config.BookingSmsProperties;
import com.beautica.master.entity.Master;
import com.beautica.master.repository.MasterRepository;
import com.beautica.master.timeblock.dto.TimeBlockRequest;
import com.beautica.master.timeblock.dto.TimeBlockResponse;
import com.beautica.master.timeblock.entity.MasterTimeBlock;
import com.beautica.master.timeblock.repository.MasterTimeBlockRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Phase 611 (SCH-70..73) — master calendar notes. Every write: authorize (role gate on the controller, ownership via
 * {@code enforceCanManageMasterSchedule} after one master load), take the per-master booking advisory lock, validate,
 * refuse with 409 when a booking holding its slot overlaps the new range, persist, and evict the master's slot caches
 * after commit. The notes themselves reach every slot path through {@code SlotCalculationService}'s busy-interval
 * merge and the post-lock overlap SQL — this class adds no slot logic.
 */
@Service
public class MasterTimeBlockService {

    static final int MAX_DESCRIPTION_LENGTH = 200;
    static final Duration MAX_READ_WINDOW = Duration.ofDays(93);
    /** Per-master cap on notes that have not yet ended (counted under the per-master lock). */
    static final int MAX_FUTURE_NOTES = 500;
    /** Lower bound for {@code startsAt}: a note may begin at most this long before now. */
    static final Duration MAX_START_IN_PAST = Duration.ofDays(366);

    static final String MSG_END_AFTER_START = "Must be after the start";
    static final String MSG_END_IN_PAST = "Must be in the future";
    static final String MSG_BEYOND_HORIZON = "Is beyond the booking horizon";
    static final String MSG_START_TOO_OLD = "Is too far in the past";
    static final String MSG_SECONDS = "Seconds must be zero";
    static final String MSG_DESCRIPTION = "Must be 1-200 characters";
    static final String MSG_WINDOW = "Window must be positive and at most 93 days";

    private final MasterTimeBlockRepository repository;
    private final MasterRepository masterRepository;
    private final AuthorizationService authz;
    private final MasterTimeBlockBookingGate bookingGate;
    private final SlotCalculationService slotCalculationService;
    private final BookingSmsProperties bookingProperties;
    private final Clock kyivClock;

    public MasterTimeBlockService(
            MasterTimeBlockRepository repository, MasterRepository masterRepository, AuthorizationService authz,
            MasterTimeBlockBookingGate bookingGate, SlotCalculationService slotCalculationService,
            BookingSmsProperties bookingProperties, Clock clock) {
        this.repository = repository;
        this.masterRepository = masterRepository;
        this.authz = authz;
        this.bookingGate = bookingGate;
        this.slotCalculationService = slotCalculationService;
        this.bookingProperties = bookingProperties;
        this.kyivClock = clock.withZone(TimeZones.KYIV);
    }

    /** Role gate on the controller; ownership read check here ({@code enforceCanReadMasterSchedule}), then the window bound. */
    @Transactional(readOnly = true)
    public List<TimeBlockResponse> list(UUID actorId, UUID masterId, OffsetDateTime from, OffsetDateTime to) {
        Master master = loadMaster(masterId);
        authz.enforceCanReadMasterSchedule(actorId, master);
        Duration window = Duration.between(from, to);
        if (window.isNegative() || window.isZero() || window.compareTo(MAX_READ_WINDOW) > 0) {
            throw new FieldValidationException(Map.of("to", MSG_WINDOW));
        }
        return repository.findOverlapping(masterId, from.toInstant(), to.toInstant()).stream()
                .map(TimeBlockResponse::from)
                .toList();
    }

    @Transactional
    public TimeBlockResponse create(UUID actorId, UUID masterId, TimeBlockRequest request) {
        loadManageable(actorId, masterId);
        ValidRange range = validate(request);
        bookingGate.lockMaster(masterId);
        assertBelowFutureCap(masterId);
        bookingGate.assertNoHeldBooking(masterId, range.startsAt(), range.endsAt());
        MasterTimeBlock saved = repository.save(
                MasterTimeBlock.create(masterId, range.startsAt(), range.endsAt(), range.description(), actorId));
        evictAfterCommit(masterId);
        return TimeBlockResponse.from(saved);
    }

    @Transactional
    public TimeBlockResponse update(UUID actorId, UUID masterId, UUID blockId, TimeBlockRequest request) {
        loadManageable(actorId, masterId);
        ValidRange range = validate(request);
        bookingGate.lockMaster(masterId);
        MasterTimeBlock block = repository.findByIdAndMasterId(blockId, masterId)
                .orElseThrow(() -> new NotFoundException("Time block not found"));
        // SCH-D19: re-activating an ended note (ends_at <= now -> future) adds to the future count, so it is capped like create.
        Instant now = kyivClock.instant();
        if (!block.getEndsAt().isAfter(now) && range.endsAt().isAfter(now)) {
            assertBelowFutureCap(masterId);
        }
        // The conflict check covers the NEW interval only: shrinking a note over an existing booking never fails.
        bookingGate.assertNoHeldBooking(masterId, range.startsAt(), range.endsAt());
        block.reschedule(range.startsAt(), range.endsAt(), range.description());
        MasterTimeBlock saved = repository.saveAndFlush(block);
        evictAfterCommit(masterId);
        return TimeBlockResponse.from(saved);
    }

    @Transactional
    public void delete(UUID actorId, UUID masterId, UUID blockId) {
        loadManageable(actorId, masterId);
        bookingGate.lockMaster(masterId);
        MasterTimeBlock block = repository.findByIdAndMasterId(blockId, masterId)
                .orElseThrow(() -> new NotFoundException("Time block not found"));
        repository.delete(block);
        repository.flush();
        evictAfterCommit(masterId);
    }

    private void loadManageable(UUID actorId, UUID masterId) {
        authz.enforceCanManageMasterTimeBlocks(actorId, loadMaster(masterId));
    }

    private Master loadMaster(UUID masterId) {
        return masterRepository.findByIdWithUserAndSalon(masterId)
                .orElseThrow(() -> new NotFoundException("Master not found"));
    }

    /** Must run while holding the per-master lock, so two concurrent creates cannot both pass the count. */
    private void assertBelowFutureCap(UUID masterId) {
        if (repository.countByMasterIdAndEndsAtAfter(masterId, kyivClock.instant()) >= MAX_FUTURE_NOTES) {
            throw new TimeBlockLimitReachedException();
        }
    }

    private record ValidRange(Instant startsAt, Instant endsAt, String description) {
    }

    /** SCH-72: end after start, end in the future, end within the horizon, zero seconds, trimmed 1-200 description. */
    private ValidRange validate(TimeBlockRequest request) {
        Map<String, String> errors = new LinkedHashMap<>();
        Instant startsAt = request.startsAt().toInstant();
        Instant endsAt = request.endsAt().toInstant();
        if (!hasZeroSeconds(request.startsAt())) {
            errors.put("startsAt", MSG_SECONDS);
        } else if (startsAt.isBefore(kyivClock.instant().minus(MAX_START_IN_PAST))) {
            errors.put("startsAt", MSG_START_TOO_OLD);
        }
        if (!hasZeroSeconds(request.endsAt())) {
            errors.put("endsAt", MSG_SECONDS);
        } else if (!endsAt.isAfter(startsAt)) {
            errors.put("endsAt", MSG_END_AFTER_START);
        } else if (!endsAt.isAfter(kyivClock.instant())) {
            errors.put("endsAt", MSG_END_IN_PAST);
        } else if (endsAt.isAfter(horizonEnd())) {
            errors.put("endsAt", MSG_BEYOND_HORIZON);
        }
        String description = request.description() == null ? "" : request.description().trim();
        if (description.isEmpty() || description.length() > MAX_DESCRIPTION_LENGTH) {
            errors.put("description", MSG_DESCRIPTION);
        }
        if (!errors.isEmpty()) {
            throw new FieldValidationException(errors);
        }
        return new ValidRange(startsAt, endsAt, description);
    }

    private static boolean hasZeroSeconds(OffsetDateTime value) {
        return value.getSecond() == 0 && value.getNano() == 0;
    }

    /** End of (today + {@code app.booking.max-days-ahead}) in Kyiv — the BOOK-D15 horizon. */
    private Instant horizonEnd() {
        LocalDate lastDay = LocalDate.now(kyivClock).plusDays(bookingProperties.getMaxDaysAhead());
        return lastDay.plusDays(1).atStartOfDay(TimeZones.KYIV).toInstant();
    }

    private void evictAfterCommit(UUID masterId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    slotCalculationService.evictMasterAvailabilityCaches(masterId);
                }
            });
        } else {
            slotCalculationService.evictMasterAvailabilityCaches(masterId);
        }
    }
}
