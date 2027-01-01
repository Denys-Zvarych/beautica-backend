package com.beautica.search.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Phase 757 D6. No database, no sleeping: threads are observed through the gate's own counters. */
@DisplayName("DatedSearchGate — who may compute a dated search")
@Timeout(60)
class DatedSearchGateTest {

    private static final Duration LONG_WAIT = Duration.ofSeconds(30);
    private static final Duration AT_ONCE = Duration.ofSeconds(1);

    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final List<DatedSearchGate.Refusal> refused = new CopyOnWriteArrayList<>();

    @AfterEach
    void stopThreads() throws InterruptedException {
        pool.shutdownNow();
        assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }

    private Future<Optional<DatedSearchGate.Permit>> enter(DatedSearchGate gate, UUID account) {
        return pool.submit(() -> gate.tryEnter(account));
    }

    /** Submits and returns only once the request is counted as waiting. */
    private Future<Optional<DatedSearchGate.Permit>> enterAndWait(DatedSearchGate gate, UUID account) {
        int before = gate.waitingCount();
        Future<Optional<DatedSearchGate.Permit>> future = enter(gate, account);
        await(() -> gate.waitingCount() == before + 1);
        return future;
    }

    private static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("condition not reached").isLessThan(deadline);
            Thread.onSpinWait();
        }
    }

    private static DatedSearchGate.Permit permit(Future<Optional<DatedSearchGate.Permit>> future) throws Exception {
        return future.get(5, TimeUnit.SECONDS).orElseThrow();
    }

    private static void assertIdle(DatedSearchGate gate) {
        assertThat(gate.freeAppSlots()).isEqualTo(DatedSearchGate.APP_SLOTS);
        assertThat(gate.waitingCount()).isZero();
        assertThat(gate.accountCount()).isZero();
    }

    private static void assertRefusedAtOnce(DatedSearchGate gate, UUID account) {
        long start = System.nanoTime();
        assertThat(gate.tryEnter(account)).isEmpty();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(AT_ONCE);
    }

    @Test
    void should_runTwoAtMost_when_threeAccountsAsk() throws Exception {
        DatedSearchGate gate = new DatedSearchGate(LONG_WAIT, refused::add);
        DatedSearchGate.Permit first = gate.tryEnter(UUID.randomUUID()).orElseThrow();
        DatedSearchGate.Permit second = gate.tryEnter(UUID.randomUUID()).orElseThrow();

        Future<Optional<DatedSearchGate.Permit>> third = enterAndWait(gate, UUID.randomUUID());

        assertThat(third.isDone()).isFalse();
        first.close();
        permit(third).close();
        second.close();
        assertIdle(gate);
    }

    @Test
    void should_runOneAtATime_when_sameAccountAsksTwice() throws Exception {
        DatedSearchGate gate = new DatedSearchGate(LONG_WAIT, refused::add);
        UUID account = UUID.randomUUID();
        DatedSearchGate.Permit first = gate.tryEnter(account).orElseThrow();

        Future<Optional<DatedSearchGate.Permit>> second = enterAndWait(gate, account);

        assertThat(gate.freeAppSlots()).isEqualTo(1);
        assertThat(second.isDone()).isFalse();
        first.close();
        permit(second).close();
        assertIdle(gate);
    }

    @Test
    void should_giveOtherAccountTheNextSlot_when_oneAccountFloods() throws Exception {
        DatedSearchGate gate = new DatedSearchGate(LONG_WAIT, refused::add);
        UUID flooder = UUID.randomUUID();
        DatedSearchGate.Permit running = gate.tryEnter(flooder).orElseThrow();
        DatedSearchGate.Permit other = gate.tryEnter(UUID.randomUUID()).orElseThrow();
        List<Future<Optional<DatedSearchGate.Permit>>> flood = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            flood.add(enterAndWait(gate, flooder));
        }
        Future<Optional<DatedSearchGate.Permit>> victim = enterAndWait(gate, UUID.randomUUID());

        running.close();

        DatedSearchGate.Permit victimPermit = permit(victim);
        assertThat(flood).noneMatch(Future::isDone);
        victimPermit.close();
        other.close();
    }

    @Test
    void should_refuseAtOnce_when_accountAlreadyHasFourInside() {
        DatedSearchGate gate = new DatedSearchGate(LONG_WAIT, refused::add);
        UUID account = UUID.randomUUID();
        gate.tryEnter(account).orElseThrow();
        for (int i = 0; i < 3; i++) {
            enterAndWait(gate, account);
        }

        assertRefusedAtOnce(gate, account);
        assertThat(gate.waitingCount()).isEqualTo(3);
        assertThat(refused).containsExactly(DatedSearchGate.Refusal.ACCOUNT_FULL);
    }

    @Test
    void should_refuseTheSeventeenthAtOnceAndTheOthersAfterTheWait_when_gateStaysFull() throws Exception {
        Duration wait = Duration.ofSeconds(2);
        DatedSearchGate gate = new DatedSearchGate(wait, refused::add);
        DatedSearchGate.Permit first = gate.tryEnter(UUID.randomUUID()).orElseThrow();
        DatedSearchGate.Permit second = gate.tryEnter(UUID.randomUUID()).orElseThrow();
        long start = System.nanoTime();
        List<Future<Optional<DatedSearchGate.Permit>>> waiters = new ArrayList<>();
        for (int i = 0; i < DatedSearchGate.MAX_WAITING; i++) {
            waiters.add(enterAndWait(gate, UUID.randomUUID()));
        }

        assertRefusedAtOnce(gate, UUID.randomUUID());
        assertThat(refused).containsExactly(DatedSearchGate.Refusal.APP_FULL);

        for (Future<Optional<DatedSearchGate.Permit>> waiter : waiters) {
            assertThat(waiter.get(10, TimeUnit.SECONDS)).isEmpty();
        }
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(wait);
        assertThat(refused).filteredOn(DatedSearchGate.Refusal.WAIT_OVER::equals)
                .hasSize(DatedSearchGate.MAX_WAITING);
        first.close();
        second.close();
        assertIdle(gate);
    }

    @Test
    void should_serveInOrderOfArrival_when_lateRequestComesAsSlotFrees() throws Exception {
        DatedSearchGate gate = new DatedSearchGate(LONG_WAIT, refused::add);
        DatedSearchGate.Permit first = gate.tryEnter(UUID.randomUUID()).orElseThrow();
        DatedSearchGate.Permit second = gate.tryEnter(UUID.randomUUID()).orElseThrow();
        Future<Optional<DatedSearchGate.Permit>> earlier = enterAndWait(gate, UUID.randomUUID());
        Future<Optional<DatedSearchGate.Permit>> later = enterAndWait(gate, UUID.randomUUID());

        first.close();
        Future<Optional<DatedSearchGate.Permit>> latest = enter(gate, UUID.randomUUID());

        DatedSearchGate.Permit earlierPermit = permit(earlier);
        assertThat(later.isDone()).isFalse();
        assertThat(latest.isDone()).isFalse();
        earlierPermit.close();
        DatedSearchGate.Permit laterPermit = permit(later);
        assertThat(latest.isDone()).isFalse();
        laterPermit.close();
        permit(latest).close();
        second.close();
        assertIdle(gate);
    }

    @Test
    void should_shareOneDeadline_when_bothStepsWait() throws Exception {
        Duration wait = DatedSearchGate.MAX_WAIT;
        assertThat(wait).isEqualTo(Duration.ofSeconds(4));
        DatedSearchGate gate = new DatedSearchGate(wait, refused::add);
        UUID account = UUID.randomUUID();
        DatedSearchGate.Permit own = gate.tryEnter(account).orElseThrow();
        gate.tryEnter(UUID.randomUUID()).orElseThrow();
        long start = System.nanoTime();
        Future<Optional<DatedSearchGate.Permit>> second = enterAndWait(gate, account);
        // Takes the slot freed below, so the second step has to wait too.
        enterAndWait(gate, UUID.randomUUID());
        assertThatThrownBy(() -> second.get(2, TimeUnit.SECONDS)).isInstanceOf(TimeoutException.class);

        own.close();

        assertThat(second.get(10, TimeUnit.SECONDS)).isEmpty();
        assertThat(Duration.ofNanos(System.nanoTime() - start))
                .isGreaterThanOrEqualTo(wait)
                .isLessThan(wait.plusMillis(1_500));
    }

    @Test
    void should_keepOneSemaphorePerAccount_when_aWaiterTimesOutBesideAHolder() {
        DatedSearchGate gate = new DatedSearchGate(Duration.ofMillis(100), refused::add);
        UUID account = UUID.randomUUID();
        DatedSearchGate.Permit held = gate.tryEnter(account).orElseThrow();

        assertThat(gate.tryEnter(account)).isEmpty();
        assertThat(gate.tryEnter(account)).isEmpty();

        assertThat(gate.accountCount()).isEqualTo(1);
        held.close();
        held.close();
        assertIdle(gate);
    }

    @Test
    void should_leaveNothingBehind_when_workFails() {
        DatedSearchGate gate = new DatedSearchGate(LONG_WAIT, refused::add);

        assertThatThrownBy(() -> {
            try (DatedSearchGate.Permit ignored = gate.tryEnter(UUID.randomUUID()).orElseThrow()) {
                throw new IllegalStateException("computation failed");
            }
        }).isInstanceOf(IllegalStateException.class);

        assertIdle(gate);
    }

    @Test
    void should_leaveNothingBehind_when_waiterIsInterrupted() throws Exception {
        DatedSearchGate gate = new DatedSearchGate(LONG_WAIT, refused::add);
        DatedSearchGate.Permit first = gate.tryEnter(UUID.randomUUID()).orElseThrow();
        DatedSearchGate.Permit second = gate.tryEnter(UUID.randomUUID()).orElseThrow();
        Thread waiter = new Thread(() -> gate.tryEnter(UUID.randomUUID()));
        waiter.start();
        await(() -> gate.waitingCount() == 1);

        waiter.interrupt();
        waiter.join(5_000);

        assertThat(waiter.isAlive()).isFalse();
        assertThat(refused).containsExactly(DatedSearchGate.Refusal.INTERRUPTED);
        assertThat(gate.waitingCount()).isZero();
        assertThat(gate.accountCount()).isEqualTo(2);
        first.close();
        second.close();
        assertIdle(gate);
    }
}
