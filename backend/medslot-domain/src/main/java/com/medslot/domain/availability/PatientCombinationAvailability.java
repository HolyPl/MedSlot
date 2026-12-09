package com.medslot.domain.availability;

import java.time.Duration;
import java.util.*;
import com.medslot.domain.availability.CombinationAvailability.Combination;
import com.medslot.domain.availability.OffsetAvailability.*;

/** Read-only adapter for declared combinations and mandatory patient service occupancy. */
public final class PatientCombinationAvailability {
    public record Patient(String id, List<TimeInterval> blocked) {
        public Patient {
            Objects.requireNonNull(id);
            if (id.isBlank()) throw new IllegalArgumentException("patient id required");
            blocked = List.copyOf(blocked);
        }
    }
    public record Result(Combination combination, TimeInterval serviceWindow, List<StartRange> starts) {
        public Result { starts = List.copyOf(starts); }
    }
    public List<Result> findStarts(List<Combination> combinations, Map<String, Requirement> requirements,
                                   Patient patient, TimeInterval serviceWindow, Duration serviceDuration) {
        Objects.requireNonNull(patient); Objects.requireNonNull(serviceWindow); Objects.requireNonNull(requirements);
        Objects.requireNonNull(serviceDuration);
        if (serviceDuration.isZero() || serviceDuration.isNegative()) throw new IllegalArgumentException("positive service duration required");
        var declared = List.copyOf(combinations);
        var ids = new HashSet<String>();
        var snapshot = new HashMap<String, Requirement>();
        for (var c : declared) {
            if (!ids.add(c.id())) throw new IllegalArgumentException("duplicate combination id");
            for (var id : c.resourceIds()) {
                if (id.equals(patient.id())) throw new IllegalArgumentException("patient must not be a service resource");
                var r = Objects.requireNonNull(requirements.get(id), "missing resource occupancy requirement");
                if (!r.resourceId().equals(id)) throw new IllegalArgumentException("resource key mismatch");
                snapshot.put(id,r);
            }
        }
        var free = new ExactAvailability().findWindows(List.of(serviceWindow), patient.blocked(), serviceDuration);
        var patientRequirement = new Requirement(patient.id(), Duration.ZERO, serviceDuration, free);
        var bounds = new StartRange(serviceWindow.start(), serviceWindow.end());
        var result = new ArrayList<Result>();
        for (var c : declared) {
            var selected = new ArrayList<Requirement>();
            selected.add(patientRequirement);
            for (var id : c.resourceIds()) selected.add(snapshot.get(id));
            var starts = new OffsetAvailability().findStarts(c.id(), selected, bounds).starts();
            result.add(new Result(c,serviceWindow,starts));
        }
        return List.copyOf(result);
    }
}
