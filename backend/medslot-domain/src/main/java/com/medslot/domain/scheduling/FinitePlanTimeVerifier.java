package com.medslot.domain.scheduling;

import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.scheduling.FiniteCandidateScheduler.*;
import java.time.Duration;
import java.util.*;

/** Independent complete-witness TIME check using sorted occupancy, not search pruning. */
public final class FinitePlanTimeVerifier {
    public List<String> verify(List<Task> tasks, List<Dependency> dependencies, Map<String, Choice> selected) {
        Objects.requireNonNull(selected);
        var errors = new ArrayList<String>(); var expected = new HashSet<String>();
        for (var task : tasks) if (!expected.add(task.id())) throw new IllegalArgumentException("duplicate task");
        if (!selected.keySet().equals(expected)) errors.add("TASK_SET_MISMATCH");
        var patient = new ArrayList<TimeInterval>(); var resources = new HashMap<String, List<TimeInterval>>();
        for (var task : tasks) {
            var choice = selected.get(task.id());
            if (choice == null) continue;
            if (!task.choices().contains(choice)) errors.add("CHOICE_OUTSIDE_DOMAIN:" + task.id());
            patient.add(choice.service());
            choice.resources().forEach((id, period) -> resources.computeIfAbsent(id, k -> new ArrayList<>()).add(period));
        }
        if (hasOverlap(patient)) errors.add("PATIENT_OVERLAP");
        resources.forEach((id, periods) -> { if (hasOverlap(periods)) errors.add("RESOURCE_OVERLAP:" + id); });
        for (var edge : dependencies) {
            var before = selected.get(edge.before()); var after = selected.get(edge.after());
            if (before == null || after == null) errors.add("DEPENDENCY_TASK_MISSING");
            else if (after.service().start().isBefore(before.service().end())
                    || Duration.between(before.service().end(), after.service().start()).compareTo(edge.minimumGap()) < 0) errors.add("DEPENDENCY_GAP:" + edge.before() + ":" + edge.after());
        }
        return List.copyOf(errors);
    }
    private boolean hasOverlap(List<TimeInterval> periods) {
        var sorted = new ArrayList<>(periods); sorted.sort(Comparator.comparing(TimeInterval::start));
        for (int i = 1; i < sorted.size(); i++) if (sorted.get(i).start().isBefore(sorted.get(i-1).end())) return true;
        return false;
    }
}
