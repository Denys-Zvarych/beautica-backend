package com.beautica.media.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Phase 771 (D2, D3, D5) — addresses cleared from the edge cache that still owe a second clearing. In memory only.
 *
 * <p>An address is finished after {@value #NEEDED_CONFIRMATIONS} confirmed clearings at least {@link #DELAY} apart,
 * or given up after {@value #MAX_TRIES} further tries. Every insert goes to the end with {@code now + DELAY}, read
 * under the lock, so insertion order is due order. One lock guards all state.
 */
final class SecondPurgeQueue {

    static final Duration DELAY = Duration.ofSeconds(90);
    static final int CAPACITY = 10_000;
    static final int MAX_TRIES = 20;
    static final int NEEDED_CONFIRMATIONS = 2;

    private final Clock clock;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private boolean closed;

    SecondPurgeQueue(Clock clock) {
        this.clock = clock;
    }

    /**
     * @param confirmed whether Cloudflare confirmed the clearing just sent; it then counts as the first one
     * @return how many addresses were not taken (queue full or closed)
     */
    synchronized int add(Collection<String> urls, boolean confirmed) {
        if (closed) {
            return urls.size();
        }
        int notTaken = 0;
        for (String url : urls) {
            boolean known = entries.remove(url) != null;
            if (!known && entries.size() >= CAPACITY) {
                notTaken++;
                continue;
            }
            insert(new Entry(url, confirmed ? 1 : 0, MAX_TRIES, null));
        }
        return notTaken;
    }

    /** Removes and returns at most {@code max} due entries, oldest first. */
    synchronized List<Entry> takeDue(int max) {
        Instant now = clock.instant();
        List<Entry> due = new ArrayList<>();
        Iterator<Entry> oldestFirst = entries.values().iterator();
        while (due.size() < max && oldestFirst.hasNext()) {
            Entry entry = oldestFirst.next();
            if (entry.due().isAfter(now)) {
                break;
            }
            due.add(entry);
            oldestFirst.remove();
        }
        return due;
    }

    /**
     * Books the result of one try for a batch taken with {@link #takeDue}. Entries that come back are taken above
     * {@link #CAPACITY}; a newer entry of the same address is never replaced.
     */
    synchronized Settled settle(List<Entry> batch, Set<String> notConfirmed) {
        int again = 0;
        int outOfTries = 0;
        int lost = 0;
        for (Entry entry : batch) {
            int confirmed = entry.confirmed() + (notConfirmed.contains(entry.url()) ? 0 : 1);
            int triesLeft = entry.triesLeft() - 1;
            if (confirmed >= NEEDED_CONFIRMATIONS) {
                continue;
            }
            if (triesLeft <= 0) {
                outOfTries++;
            } else if (closed) {
                lost++;
            } else {
                again++;
                if (!entries.containsKey(entry.url())) {
                    insert(new Entry(entry.url(), confirmed, triesLeft, null));
                }
            }
        }
        return new Settled(again, outOfTries, lost);
    }

    /** Returns an untried batch without using a try; returns how many were lost because the queue is closed. */
    synchronized int putBack(List<Entry> batch) {
        if (closed) {
            return batch.size();
        }
        for (Entry entry : batch) {
            if (!entries.containsKey(entry.url())) {
                insert(entry);
            }
        }
        return 0;
    }

    /** Closes the queue for good and returns the addresses still waiting, due or not. */
    synchronized List<String> close() {
        closed = true;
        List<String> rest = List.copyOf(entries.keySet());
        entries.clear();
        return rest;
    }

    synchronized boolean isClosed() {
        return closed;
    }

    synchronized int size() {
        return entries.size();
    }

    private void insert(Entry entry) {
        entries.put(entry.url(), new Entry(entry.url(), entry.confirmed(), entry.triesLeft(),
                clock.instant().plus(DELAY)));
    }

    record Entry(String url, int confirmed, int triesLeft, Instant due) {}

    record Settled(int again, int outOfTries, int lostClosed) {}
}
