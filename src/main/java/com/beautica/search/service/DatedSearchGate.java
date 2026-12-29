package com.beautica.search.service;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Who may compute a dated search (phase 757 D6). Two fair semaphores, taken in this order: the one of the
 * account ({@value #ACCOUNT_SLOTS} computation at a time, {@value #PER_ACCOUNT_INSIDE} requests of one account
 * inside, running or waiting), then the one of the application ({@value #APP_SLOTS} computations at a time).
 * A request asks for an application slot only when it holds its account slot, so one account never has more than
 * one request in that queue. At most {@value #MAX_WAITING} requests wait in the whole application, and both
 * steps together wait at most {@code maxWait}.
 *
 * <p>Every refusal is reported with its {@link Refusal} to the consumer given to the constructor.
 *
 * <p>Only the timed {@code tryAcquire} is used: the untimed one barges even on a fair semaphore. A waiting request
 * holds nothing but its thread. The counters live in memory, so with N instances every limit is N times larger.
 */
public final class DatedSearchGate {

    static final int APP_SLOTS = 2;
    static final int ACCOUNT_SLOTS = 1;
    static final int PER_ACCOUNT_INSIDE = 4;
    static final int MAX_WAITING = 16;
    static final Duration MAX_WAIT = Duration.ofSeconds(4);

    /** Why {@link #tryEnter} returned empty. */
    public enum Refusal { ACCOUNT_FULL, APP_FULL, WAIT_OVER, INTERRUPTED }

    private final Duration maxWait;
    private final Consumer<Refusal> refusals;
    private final Semaphore appSlots = new Semaphore(APP_SLOTS, true);
    /**
     * Ref-counted through {@code compute} and removed only at zero users. Never an expiring or evicting cache: a
     * new semaphore beside a held one would give the account a second slot.
     */
    private final ConcurrentHashMap<UUID, Account> accounts = new ConcurrentHashMap<>();
    private final AtomicInteger waiting = new AtomicInteger();

    public DatedSearchGate(Consumer<Refusal> refusals) {
        this(MAX_WAIT, refusals);
    }

    /** Test seam: a shorter (or longer) wait. */
    DatedSearchGate(Duration maxWait, Consumer<Refusal> refusals) {
        this.maxWait = maxWait;
        this.refusals = refusals;
    }

    /**
     * @return a permit holding both slots, to be closed when the computation ends; empty when the request is
     *         refused at once (limits above), the wait ran out, or the thread was interrupted
     */
    public Optional<Permit> tryEnter(UUID accountId) {
        Account account = join(accountId);
        if (account == null) {
            refusals.accept(Refusal.ACCOUNT_FULL);
            return Optional.empty();
        }
        long deadline = System.nanoTime() + maxWait.toNanos();
        Seat seat = new Seat();
        boolean holdsAccountSlot = false;
        boolean entered = false;
        Refusal refusal = null;
        try {
            holdsAccountSlot = acquire(account.slot, deadline, seat);
            entered = holdsAccountSlot && acquire(appSlots, deadline, seat);
            if (entered) {
                return Optional.of(new Permit(accountId, account));
            }
            // Without a seat the request never waited: the waiting places were all taken.
            refusal = seat.taken ? Refusal.WAIT_OVER : Refusal.APP_FULL;
            return Optional.empty();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            refusal = Refusal.INTERRUPTED;
            return Optional.empty();
        } finally {
            seat.leave();
            if (!entered) {
                if (holdsAccountSlot) {
                    account.slot.release();
                }
                leave(accountId);
            }
            // After the slots and counters are given back.
            if (refusal != null) {
                refusals.accept(refusal);
            }
        }
    }

    /** A free slot is taken at once (still in arrival order); otherwise the request needs a waiting seat. */
    private boolean acquire(Semaphore slots, long deadline, Seat seat) throws InterruptedException {
        if (slots.tryAcquire(0L, TimeUnit.NANOSECONDS)) {
            return true;
        }
        return seat.take() && slots.tryAcquire(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
    }

    private Account join(UUID accountId) {
        Account[] joined = new Account[1];
        accounts.compute(accountId, (id, existing) -> {
            Account account = existing == null ? new Account() : existing;
            if (account.users < PER_ACCOUNT_INSIDE) {
                account.users++;
                joined[0] = account;
            }
            return account;
        });
        return joined[0];
    }

    private void leave(UUID accountId) {
        accounts.computeIfPresent(accountId, (id, account) -> --account.users == 0 ? null : account);
    }

    int waitingCount() {
        return waiting.get();
    }

    int accountCount() {
        return accounts.size();
    }

    int freeAppSlots() {
        return appSlots.availablePermits();
    }

    private static final class Account {
        private final Semaphore slot = new Semaphore(ACCOUNT_SLOTS, true);
        /** Guarded by the map's per-key {@code compute}. */
        private int users;
    }

    /** One request counts once among the waiting ones, whichever step it waits in. */
    private final class Seat {
        private boolean taken;

        boolean take() {
            if (!taken) {
                taken = waiting.getAndUpdate(n -> n < MAX_WAITING ? n + 1 : n) < MAX_WAITING;
            }
            return taken;
        }

        void leave() {
            if (taken) {
                waiting.decrementAndGet();
                taken = false;
            }
        }
    }

    /** Both slots of one computation; closing twice releases once. */
    public final class Permit implements AutoCloseable {
        private final UUID accountId;
        private final Account account;
        private final AtomicBoolean closed = new AtomicBoolean();

        private Permit(UUID accountId, Account account) {
            this.accountId = accountId;
            this.account = account;
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                // Application slot first: it goes to whoever already queues for it, not to this account again.
                appSlots.release();
                account.slot.release();
                leave(accountId);
            }
        }
    }
}
