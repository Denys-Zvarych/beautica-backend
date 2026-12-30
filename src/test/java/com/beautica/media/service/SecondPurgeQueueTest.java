package com.beautica.media.service;

import com.beautica.support.MutableTestClock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("SecondPurgeQueue — addresses that still owe a second edge-cache clearing")
class SecondPurgeQueueTest {

    private final MutableTestClock clock = new MutableTestClock(Instant.parse("2026-12-31T10:00:00Z"));
    private final SecondPurgeQueue queue = new SecondPurgeQueue(clock);

    private void advance(int seconds) {
        clock.advance(Duration.ofSeconds(seconds));
    }

    private static List<String> urls(int from, int count) {
        return IntStream.range(from, from + count).mapToObj(i -> "u-" + i).toList();
    }

    private static List<String> urlsOf(List<SecondPurgeQueue.Entry> batch) {
        return batch.stream().map(SecondPurgeQueue.Entry::url).toList();
    }

    private List<SecondPurgeQueue.Entry> addAndTake(boolean confirmed, String... added) {
        queue.add(List.of(added), confirmed);
        advance(90);
        return queue.takeDue(1000);
    }

    @Test
    @DisplayName("an address is due after exactly 90 seconds, not one second earlier")
    void should_beDue_when_exactly90SecondsPassed() {
        queue.add(List.of("a"), true);

        advance(89);
        assertThat(queue.takeDue(1000)).isEmpty();
        advance(1);

        assertThat(urlsOf(queue.takeDue(1000))).containsExactly("a");
    }

    @Test
    @DisplayName("one take returns at most 1000 addresses and leaves the rest for the next")
    void should_takeAtMost1000_when_1001Due() {
        queue.add(urls(0, 1001), true);
        advance(90);

        assertThat(queue.takeDue(1000)).hasSize(1000);
        assertThat(urlsOf(queue.takeDue(1000))).containsExactly("u-1000");
    }

    @Test
    @DisplayName("adding an address again restarts its own wait and does not delay the others")
    void should_keepOthersOnTime_when_urlIsAddedAgain() {
        queue.add(List.of("a"), true);
        advance(10);
        queue.add(List.of("b"), true);
        advance(10);
        queue.add(List.of("a"), true);

        assertThat(queue.size()).isEqualTo(2);
        advance(80);
        assertThat(urlsOf(queue.takeDue(1000))).containsExactly("b");
        advance(9);
        assertThat(queue.takeDue(1000)).isEmpty();
        advance(1);
        assertThat(urlsOf(queue.takeDue(1000))).containsExactly("a");
    }

    @Test
    @DisplayName("an address that comes back waits 90 seconds from the end of the try")
    void should_count90SecondsFromSettle_when_comingBack() {
        List<SecondPurgeQueue.Entry> batch = addAndTake(true, "a");
        advance(30);

        queue.settle(batch, Set.of("a"));

        advance(89);
        assertThat(queue.takeDue(1000)).isEmpty();
        advance(1);
        assertThat(urlsOf(queue.takeDue(1000))).containsExactly("a");
    }

    @Test
    @DisplayName("an address is finished after two confirmed clearings")
    void should_finish_when_twoConfirmed() {
        List<SecondPurgeQueue.Entry> batch = addAndTake(true, "a");

        SecondPurgeQueue.Settled settled = queue.settle(batch, Set.of());

        assertThat(settled).isEqualTo(new SecondPurgeQueue.Settled(0, 0, 0));
        assertThat(queue.size()).isZero();
    }

    @Test
    @DisplayName("an address that was not confirmed comes back 90 seconds later")
    void should_comeBack_when_notConfirmed() {
        List<SecondPurgeQueue.Entry> batch = addAndTake(true, "a");

        SecondPurgeQueue.Settled settled = queue.settle(batch, Set.of("a"));

        assertThat(settled.again()).isEqualTo(1);
        advance(90);
        assertThat(urlsOf(queue.takeDue(1000))).containsExactly("a");
    }

    @Test
    @DisplayName("an address whose first clearing failed needs two more confirmed ones")
    void should_needTwoMore_when_firstFailed() {
        List<SecondPurgeQueue.Entry> batch = addAndTake(false, "a");

        SecondPurgeQueue.Settled first = queue.settle(batch, Set.of());

        assertThat(first.again()).isEqualTo(1);
        advance(90);
        assertThat(queue.settle(queue.takeDue(1000), Set.of()).again()).isZero();
        assertThat(queue.size()).isZero();
    }

    @Test
    @DisplayName("an address is given up after 20 further tries")
    void should_giveUp_when_20TriesUsed() {
        queue.add(List.of("a"), true);
        int tries = 0;
        SecondPurgeQueue.Settled last = null;
        while (tries < 25) {
            advance(90);
            List<SecondPurgeQueue.Entry> batch = queue.takeDue(1000);
            if (batch.isEmpty()) {
                break;
            }
            tries++;
            last = queue.settle(batch, Set.of("a"));
        }

        assertThat(tries).isEqualTo(20);
        assertThat(last).isEqualTo(new SecondPurgeQueue.Settled(0, 1, 0));
    }

    @Test
    @DisplayName("a full queue reports what it did not take and a closed one takes nothing")
    void should_returnNotTaken_when_fullAndAcceptNothingAfterClose() {
        queue.add(urls(0, 9_900), true);

        assertThat(queue.add(urls(9_900, 500), true)).isEqualTo(400);
        assertThat(queue.size()).isEqualTo(10_000);

        advance(90);
        queue.takeDue(1000);
        assertThat(queue.add(List.of("new"), true)).isZero();
        queue.close();
        assertThat(queue.add(List.of("late"), true)).isEqualTo(1);
        assertThat(queue.size()).isZero();
    }

    @Test
    @DisplayName("addresses that come back are taken even when the queue has filled up again")
    void should_takeBackAboveTheCap_when_queueIsRefilled() {
        for (boolean viaSettle : new boolean[] {true, false}) {
            SecondPurgeQueue full = new SecondPurgeQueue(clock);
            full.add(urls(0, 1000), true);
            advance(90);
            List<SecondPurgeQueue.Entry> out = full.takeDue(1000);
            full.add(urls(1000, 10_000), true);

            if (viaSettle) {
                full.settle(out, new HashSet<>(urlsOf(out)));
            } else {
                assertThat(full.putBack(out)).isZero();
            }

            assertThat(full.size()).isEqualTo(11_000);
        }
    }

    @Test
    @DisplayName("an older batch that comes back does not replace the newer entry of the same address")
    void should_keepNewerEntry_when_olderBatchComesBack() {
        for (boolean viaSettle : new boolean[] {true, false}) {
            SecondPurgeQueue own = new SecondPurgeQueue(clock);
            own.add(List.of("a"), true);
            advance(90);
            List<SecondPurgeQueue.Entry> older = own.takeDue(10);
            own.add(List.of("a"), false);

            if (viaSettle) {
                own.settle(older, Set.of("a"));
            } else {
                own.putBack(older);
            }

            advance(90);
            assertThat(own.takeDue(10)).extracting(SecondPurgeQueue.Entry::confirmed).containsExactly(0);
        }
    }

    @Test
    @DisplayName("addresses that come back after the queue was closed are counted as lost")
    void should_returnLostCount_when_comingBackAfterClose() {
        List<SecondPurgeQueue.Entry> batch = addAndTake(true, "a", "b");
        queue.close();

        assertThat(queue.settle(batch, Set.of("a", "b")).lostClosed()).isEqualTo(2);
        assertThat(queue.putBack(batch)).isEqualTo(2);
        assertThat(queue.size()).isZero();
    }

    @Test
    @DisplayName("adding, taking and closing at the same time loses no address and repeats none")
    @Timeout(120)
    void should_loseNoUrl_when_addTakeAndCloseRunInParallel() throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(4);
        try {
            for (int round = 0; round < 200; round++) {
                runRound(threads);
            }
        } finally {
            threads.shutdownNow();
        }
    }

    private void runRound(ExecutorService threads) throws Exception {
        SecondPurgeQueue shared = new SecondPurgeQueue(clock);
        List<String> prefill = urls(0, 9_990);
        shared.add(prefill, true);
        advance(90);
        CountDownLatch go = new CountDownLatch(1);
        Callable<List<String>> adder = () -> {
            go.await();
            List<String> accepted = new ArrayList<>();
            for (String url : urls(20_000, 40)) {
                if (shared.add(List.of(url), true) == 0) {
                    accepted.add(url);
                }
                assertThat(shared.size()).isLessThanOrEqualTo(10_000);
            }
            return accepted;
        };
        Callable<List<String>> taker = () -> {
            go.await();
            List<String> taken = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                taken.addAll(urlsOf(shared.takeDue(7)));
            }
            return taken;
        };
        Future<List<String>> added = threads.submit(adder);
        Future<List<String>> firstTaken = threads.submit(taker);
        Future<List<String>> secondTaken = threads.submit(taker);
        Future<List<String>> closed = threads.submit(() -> {
            go.await();
            Thread.yield();
            return shared.close();
        });
        go.countDown();

        List<String> out = new ArrayList<>(firstTaken.get());
        out.addAll(secondTaken.get());
        out.addAll(closed.get());
        List<String> accepted = new ArrayList<>(prefill);
        accepted.addAll(added.get());
        assertThat(out).doesNotHaveDuplicates();
        assertThat(out.size()).isEqualTo(accepted.size());
        assertThat(new HashSet<>(out)).isEqualTo(new HashSet<>(accepted));
    }
}
