package com.medslot.domain.availability;

import java.time.Duration;
import java.util.*;

/** Candidate windows only: declared combinations must come from an authorized caller. */
public final class CombinationAvailability {
    public record Combination(String id, List<String> resourceIds) {
        public Combination {
            requireId(id);
            resourceIds = List.copyOf(resourceIds);
            if (resourceIds.isEmpty()) throw new IllegalArgumentException("combination must have resources");
            var seen = new HashSet<String>();
            for (var resource : resourceIds) {
                requireId(resource);
                if (!seen.add(resource)) throw new IllegalArgumentException("duplicate resource");
            }
        }
    }
    public record Candidate(Combination combination, TimeInterval scope, List<TimeInterval> windows) {
        public Candidate {
            Objects.requireNonNull(combination);
            Objects.requireNonNull(scope);
            windows = List.copyOf(windows);
        }
    }
    public List<Candidate> findWindows(List<Combination> combinations,
                                       Map<String, List<TimeInterval>> resourceWindows,
                                       List<TimeInterval> patientBlocked, TimeInterval scope,
                                       Duration minimumDuration) {
        Objects.requireNonNull(combinations);
        Objects.requireNonNull(resourceWindows);
        Objects.requireNonNull(scope);
        // Snapshot all referenced input, rejecting missing resources even if another one is empty.
        var declared = List.copyOf(combinations);
        var ids = new HashSet<String>();
        var windows = new HashMap<String, List<TimeInterval>>();
        for (var combination : declared) {
            if (!ids.add(combination.id())) throw new IllegalArgumentException("duplicate combination id");
            for (var resource : combination.resourceIds()) {
                if (!resourceWindows.containsKey(resource)) throw new IllegalArgumentException("missing resource windows: " + resource);
                windows.put(resource, List.copyOf(Objects.requireNonNull(resourceWindows.get(resource))));
            }
        }
        var single = new ExactAvailability();
        var patientFree = single.findWindows(List.of(scope), patientBlocked, minimumDuration);
        var result = new ArrayList<Candidate>();
        var common = new CommonAvailability();
        for (var combination : declared) {
            var inputs = new ArrayList<List<TimeInterval>>();
            inputs.add(patientFree); // Both query boundary and patient's own conflicts are mandatory.
            for (var resource : combination.resourceIds()) inputs.add(windows.get(resource));
            result.add(new Candidate(combination, scope, common.findWindows(inputs, minimumDuration)));
        }
        return List.copyOf(result);
    }
    private static void requireId(String id) {
        Objects.requireNonNull(id);
        if (id.isBlank()) throw new IllegalArgumentException("id must not be blank");
    }
}
