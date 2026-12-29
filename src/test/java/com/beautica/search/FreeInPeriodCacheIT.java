package com.beautica.search;

import com.beautica.auth.Role;
import com.beautica.booking.dto.CancelBookingRequest;
import com.beautica.booking.dto.RescheduleBookingRequest;
import com.beautica.booking.enums.CancellationReason;
import com.beautica.booking.service.BookingMasterService;
import com.beautica.common.DateRange;
import com.beautica.master.dto.AddExtraHoursRequest;
import com.beautica.master.entity.WeekdayMode;
import com.beautica.master.service.MasterService;
import com.beautica.service.dto.UpdateServiceDefinitionRequest;
import com.beautica.service.service.ServiceCatalogService;
import com.beautica.support.BookableMasterSeeder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Every write that can change a period verdict evicts it, for the written master only. Each case caches the verdict of
 * two masters, writes through the real service, and waits far less than the 50 s shortest expiry; the untouched
 * master's entry, written at the same moment, proves neither expiry nor a blanket clear did the work.
 */
@DisplayName("Free in a period — the cached verdict follows every write (phase 766)")
class FreeInPeriodCacheIT extends AbstractFreeInPeriodIT {

    private static final LocalDate D = LocalDate.of(2027, 3, 8);
    private static final DateRange PERIOD = new DateRange(D, D.plusDays(2));
    private static final Duration EVICTION_BOUND = Duration.ofSeconds(5);

    @Autowired
    private ServiceCatalogService serviceCatalogService;

    @Autowired
    private MasterService masterService;

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    /** The service writes read their actor from the security context, as behind the controller. */
    private static void signInAsIndependentMaster(UUID userId) {
        UsernamePasswordAuthenticationToken token = new UsernamePasswordAuthenticationToken(
                "free-in-period-it", null,
                List.of(new SimpleGrantedAuthority("ROLE_" + Role.INDEPENDENT_MASTER.name())));
        token.setDetails(userId);
        SecurityContextHolder.getContext().setAuthentication(token);
    }

    /** A master whose only time in the period is 09:00-10:00 on D. */
    private Pro oneSlot() {
        Pro pro = pro();
        hours(pro, D, window("09:00", "10:00"));
        return pro;
    }

    private Object cachedVerdict(UUID masterId) {
        Cache cache = caches.getCache(BookingMasterService.BOOKABLE_ASSIGNMENTS_WINDOW_CACHE);
        Cache.ValueWrapper wrapper =
                cache.get(BookingMasterService.bookableAssignmentsWindowCacheKey(masterId, PERIOD));
        return wrapper == null ? null : wrapper.get();
    }

    private void assertRefreshed(Pro target, boolean freeBefore, Runnable write, boolean freeAfter) {
        Pro other = oneSlot();
        assertThat(resolve(PERIOD, target, other).masterIds())
                .as("before the write")
                .contains(other.masterId())
                .matches(ids -> ids.contains(target.masterId()) == freeBefore, "target free = " + freeBefore);
        Object targetEntry = cachedVerdict(target.masterId());
        Object otherEntry = cachedVerdict(other.masterId());
        assertThat(targetEntry).as("the target's verdict is cached").isNotNull();
        assertThat(otherEntry).as("the other master's verdict is cached").isNotNull();

        write.run();

        await().atMost(EVICTION_BOUND).untilAsserted(() ->
                assertThat(cachedVerdict(target.masterId())).as("the written master's entry is gone").isNull());
        assertThat(cachedVerdict(other.masterId())).as("the other master's entry survives").isSameAs(otherEntry);
        assertThat(resolve(PERIOD, target, other).masterIds().contains(target.masterId()))
                .as("verdict after the write").isEqualTo(freeAfter);
    }

    @Test
    @DisplayName("booking the last free time removes the master")
    void should_refresh_when_booked() {
        Pro pro = oneSlot();
        UUID client = client();

        assertRefreshed(pro, true, () -> book(client, pro, kyiv(D, 9, 0)), false);
    }

    @Test
    @DisplayName("cancelling brings the master back")
    void should_refresh_when_bookingCancelled() {
        Pro pro = oneSlot();
        UUID client = client();
        UUID bookingId = book(client, pro, kyiv(D, 9, 0));

        assertRefreshed(pro, false, () -> bookingService.cancelBooking(
                client, bookingId, new CancelBookingRequest(CancellationReason.CLIENT_CANCELLED, null)), true);
    }

    @Test
    @DisplayName("rescheduling out of the period brings the master back")
    void should_refresh_when_bookingRescheduled() {
        Pro pro = oneSlot();
        hours(pro, D.plusDays(14), window("09:00", "10:00"));
        UUID client = client();
        UUID bookingId = book(client, pro, kyiv(D, 9, 0));

        assertRefreshed(pro, false, () -> bookingService.rescheduleBooking(client, Role.CLIENT, bookingId,
                new RescheduleBookingRequest(kyiv(D.plusDays(14), 9, 0).toOffsetDateTime(), false)), true);
    }

    @Test
    @DisplayName("creating a note over the only time removes the master")
    void should_refresh_when_noteCreated() {
        Pro pro = oneSlot();

        assertRefreshed(pro, true, () -> note(pro, kyiv(D, 9, 0), kyiv(D, 10, 0)), false);
    }

    @Test
    @DisplayName("deleting the note brings the master back")
    void should_refresh_when_noteDeleted() {
        Pro pro = oneSlot();
        UUID noteId = note(pro, kyiv(D, 9, 0), kyiv(D, 10, 0));

        assertRefreshed(pro, false,
                () -> timeBlockService.delete(pro.userId(), pro.masterId(), noteId), true);
    }

    @Test
    @DisplayName("a day off on the only working day removes the master")
    void should_refresh_when_dayOffSet() {
        Pro pro = oneSlot();

        assertRefreshed(pro, true, () -> dayOff(pro, D), false);
    }

    @Test
    @DisplayName("extra hours on a day without a schedule bring the master in")
    void should_refresh_when_extraHoursAdded() {
        Pro pro = pro();

        assertRefreshed(pro, false, () -> scheduleService.addExtraHoursUnderLock(pro.userId(), pro.masterId(), D,
                new AddExtraHoursRequest(WeekdayMode.INTERVAL, List.of(window("18:00", "19:00")), null)), true);
    }

    @Test
    @DisplayName("deleting the only service removes the master")
    void should_refresh_when_serviceDeleted() {
        Pro pro = oneSlot();
        signInAsIndependentMaster(pro.userId());

        assertRefreshed(pro, true,
                () -> serviceCatalogService.deactivateServiceDefinition(pro.userId(), pro.definitionId()), false);
    }

    @Test
    @DisplayName("a longer duration that no longer fits removes the master (only the service sweep evicts here)")
    void should_refresh_when_serviceDurationEdited() {
        Pro pro = oneSlot();
        signInAsIndependentMaster(pro.userId());

        assertRefreshed(pro, true, () -> serviceCatalogService.updateServiceDefinition(pro.userId(),
                pro.definitionId(), new UpdateServiceDefinitionRequest(
                        null, null, null, 61, null, null, null, null, null, null)), false);
    }

    @Test
    @DisplayName("deactivating a salon master removes them")
    void should_refresh_when_masterDeactivated() {
        UUID salonId = BookableMasterSeeder.insertSalon(jdbcTemplate, "Period Salon");
        UUID masterId = BookableMasterSeeder.insertSalonMaster(jdbcTemplate, salonId);
        UUID definitionId = BookableMasterSeeder.assignNewSalonService(jdbcTemplate, salonId, masterId);
        BookableMasterSeeder.seedCustomHoursOverride(jdbcTemplate, masterId, D);
        UUID ownerId = jdbcTemplate.queryForObject("SELECT owner_id FROM salons WHERE id = ?", UUID.class, salonId);
        UUID userId = jdbcTemplate.queryForObject("SELECT user_id FROM masters WHERE id = ?", UUID.class, masterId);
        Pro pro = new Pro(masterId, userId, assignmentOf(masterId, definitionId), definitionId);

        assertRefreshed(pro, true, () -> masterService.deactivateMaster(ownerId, masterId), false);
    }
}
