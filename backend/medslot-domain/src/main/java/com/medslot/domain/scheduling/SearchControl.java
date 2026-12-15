package com.medslot.domain.scheduling;

import java.util.function.LongSupplier;
import java.util.function.Supplier;
import com.medslot.domain.scheduling.FiniteCandidateScheduler.Budget;

/** Per-call cooperative control. Input validation precedes this clock; not a Job/Fence engine. */
final class SearchControl {
    static final class Stopped extends RuntimeException {
        final String reason;
        Stopped(String reason) { super(reason, null, false, false); this.reason = reason; }
    }
    private final LongSupplier clock;
    private final long began, limit;
    private long attempts;
    SearchControl(LongSupplier clock, Budget budget) {
        this.clock = clock; this.limit = budget.maxSearchTime().toNanos(); this.began = clock.getAsLong();
    }
    void checkpoint() {
        if (Thread.currentThread().isInterrupted()) throw new Stopped("INTERRUPTED");
        long elapsed = clock.getAsLong() - began;
        // Check again in case cancellation arrived while reading the clock.
        if (Thread.currentThread().isInterrupted()) throw new Stopped("INTERRUPTED");
        if (elapsed >= limit) throw new Stopped("TIME_BUDGET");
    }
    void attempted() { attempts++; }
    long attempts() { return attempts; }
    <T> T checked(Supplier<T> validation) {
        checkpoint();
        T result = validation.get();
        checkpoint();
        return result;
    }
}
