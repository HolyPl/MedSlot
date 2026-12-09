package com.medslot.domain.availability;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** Pure single-resource reference algorithm, not a booking or multi-resource feasibility check. */
public final class ExactAvailability {
    /**
     * Returns maximal free half-open windows whose length is at least minimumDuration.
     * A returned [a,b) permits starts from a through b-minimumDuration (inclusive).
     * Inputs must already be authorized, bounded, exact intervals for ONE resource unit.
     * Adjacent openings form a continuous union. No caller data is modified.
     */
    public List<TimeInterval> findWindows(List<TimeInterval> openings,
                                          List<TimeInterval> blocked,
                                          Duration minimumDuration) {
        Objects.requireNonNull(minimumDuration, "minimumDuration");
        if (minimumDuration.isZero() || minimumDuration.isNegative()) {
            throw new IllegalArgumentException("minimumDuration must be positive");
        }
        var openUnion = union(openings);
        var blockUnion = union(blocked);
        var result = new ArrayList<TimeInterval>();
        int blockIndex = 0;
        for (var opening : openUnion) {
            Instant cursor = opening.start();
            while (blockIndex < blockUnion.size()
                    && !blockUnion.get(blockIndex).end().isAfter(cursor)) blockIndex++;
            while (blockIndex < blockUnion.size()
                    && blockUnion.get(blockIndex).start().isBefore(opening.end())) {
                var block = blockUnion.get(blockIndex);
                if (block.start().isAfter(cursor)) {
                    addIfLongEnough(result, cursor, block.start(), minimumDuration);
                }
                if (block.end().isAfter(cursor)) cursor = block.end();
                // Retain a block spanning the next opening; it may still obstruct it.
                if (!cursor.isBefore(opening.end())) break;
                blockIndex++;
            }
            if (cursor.isBefore(opening.end())) {
                addIfLongEnough(result, cursor, opening.end(), minimumDuration);
            }
        }
        return List.copyOf(result);
    }

    private static void addIfLongEnough(List<TimeInterval> result, Instant start,
                                        Instant end, Duration minimum) {
        if (Duration.between(start, end).compareTo(minimum) >= 0) {
            result.add(new TimeInterval(start, end));
        }
    }

    private static List<TimeInterval> union(List<TimeInterval> intervals) {
        Objects.requireNonNull(intervals, "intervals");
        var sorted = new ArrayList<TimeInterval>(intervals.size());
        for (var interval : intervals) sorted.add(Objects.requireNonNull(interval, "interval"));
        sorted.sort(Comparator.comparing(TimeInterval::start).thenComparing(TimeInterval::end));
        var merged = new ArrayList<TimeInterval>();
        for (var next : sorted) {
            if (merged.isEmpty() || merged.getLast().end().isBefore(next.start())) {
                merged.add(next);
            } else {
                var previous = merged.getLast();
                if (next.end().isAfter(previous.end())) {
                    merged.set(merged.size() - 1, new TimeInterval(previous.start(), next.end()));
                }
            }
        }
        return merged;
    }
}
