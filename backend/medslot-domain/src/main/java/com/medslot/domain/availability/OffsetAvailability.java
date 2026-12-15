package com.medslot.domain.availability;

import java.time.*;
import java.util.*;

/** Converts exact resource occupancy offsets to closed service-start ranges. No authority or writes. */
public final class OffsetAvailability {
    public record StartRange(Instant earliest, Instant latest) {
        public StartRange {
            Objects.requireNonNull(earliest); Objects.requireNonNull(latest);
            if (earliest.isAfter(latest)) throw new IllegalArgumentException("inverted start range");
        }
    }
    public record Requirement(String resourceId, Duration fromStart, Duration untilStart,
                              List<TimeInterval> freeWindows) {
        public Requirement {
            Objects.requireNonNull(resourceId); Objects.requireNonNull(fromStart); Objects.requireNonNull(untilStart);
            if (resourceId.isBlank() || fromStart.compareTo(untilStart) >= 0) throw new IllegalArgumentException("invalid requirement");
            freeWindows = List.copyOf(freeWindows);
        }
    }
    public record Candidate(String combinationId, List<String> resourceIds, List<StartRange> starts) {
        public Candidate { resourceIds = List.copyOf(resourceIds); starts = List.copyOf(starts); }
    }
    /** startBounds is CLOSED; caller includes patient's free time as another requirement. */
    public Candidate findStarts(String combinationId, List<Requirement> requirements, StartRange startBounds) {
        Objects.requireNonNull(combinationId); Objects.requireNonNull(startBounds);
        var inputs = List.copyOf(requirements);
        if (combinationId.isBlank() || inputs.isEmpty()) throw new IllegalArgumentException("combination and requirements required");
        var ids = new HashSet<String>();
        var all = new ArrayList<List<StartRange>>();
        for (var r : inputs) {
            if (!ids.add(r.resourceId())) throw new IllegalArgumentException("duplicate resource");
            var ranges = new ArrayList<StartRange>();
            // Merge adjacent free windows BEFORE fitting the occupied duration.
            var normalized = new ExactAvailability().findWindows(r.freeWindows(), List.of(), Duration.ofNanos(1));
            for (var w : normalized) {
                Instant low = w.start().minus(r.fromStart());
                Instant high = w.end().minus(r.untilStart());
                if (!low.isAfter(high)) ranges.add(new StartRange(low, high));
            }
            all.add(ranges);
        }
        List<StartRange> common = List.of(startBounds);
        for (var ranges : all) {
            common = intersect(common, ranges);
        }
        return new Candidate(combinationId,inputs.stream().map(Requirement::resourceId).toList(),common);
    }

    /** Closed-range intersection used by all staged availability composition. Empty result stays explicit. */
    public static List<StartRange> intersect(List<StartRange> left, List<StartRange> right) {
        Objects.requireNonNull(left); Objects.requireNonNull(right);
        var next = new ArrayList<StartRange>();
        int i = 0, j = 0;
        while (i < left.size() && j < right.size()) {
            var a = Objects.requireNonNull(left.get(i));
            var b = Objects.requireNonNull(right.get(j));
            Instant lo = a.earliest().isAfter(b.earliest()) ? a.earliest() : b.earliest();
            Instant hi = a.latest().isBefore(b.latest()) ? a.latest() : b.latest();
            // Equal endpoints are a real single-instant start domain and must be preserved.
            if (!lo.isAfter(hi)) next.add(new StartRange(lo, hi));
            int c = a.latest().compareTo(b.latest());
            if (c <= 0) i++;
            if (c >= 0) j++;
        }
        return List.copyOf(next);
    }
}
