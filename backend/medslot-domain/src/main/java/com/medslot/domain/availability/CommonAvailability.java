package com.medslot.domain.availability;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Exact time intersection for ONE caller-selected resource combination, not business approval. */
public final class CommonAvailability {
    public List<TimeInterval> findWindows(List<List<TimeInterval>> resourceWindows, Duration minimumDuration) {
        Objects.requireNonNull(resourceWindows, "resourceWindows");
        Objects.requireNonNull(minimumDuration, "minimumDuration");
        if (minimumDuration.isZero() || minimumDuration.isNegative()) {
            throw new IllegalArgumentException("minimumDuration must be positive");
        }
        if (resourceWindows.isEmpty()) throw new IllegalArgumentException("at least one resource is required");
        // Validate every resource even when an earlier resource has no windows.
        var normalized = new ArrayList<List<TimeInterval>>();
        var single = new ExactAvailability();
        for (var windows : resourceWindows) {
            normalized.add(single.findWindows(windows, List.of(), minimumDuration));
        }
        var common = normalized.getFirst();
        for (int r = 1; r < normalized.size(); r++) {
            common = intersect(common, normalized.get(r), minimumDuration);
        }
        return List.copyOf(common);
    }

    private static List<TimeInterval> intersect(List<TimeInterval> left, List<TimeInterval> right,
                                               Duration minimum) {
        var result = new ArrayList<TimeInterval>();
        int i = 0, j = 0;
        while (i < left.size() && j < right.size()) {
            var a = left.get(i);
            var b = right.get(j);
            Instant start = a.start().isAfter(b.start()) ? a.start() : b.start();
            Instant end = a.end().isBefore(b.end()) ? a.end() : b.end();
            if (start.isBefore(end) && Duration.between(start, end).compareTo(minimum) >= 0) {
                result.add(new TimeInterval(start, end));
            }
            int order = a.end().compareTo(b.end());
            if (order <= 0) i++;
            if (order >= 0) j++;
        }
        return result;
    }
}
