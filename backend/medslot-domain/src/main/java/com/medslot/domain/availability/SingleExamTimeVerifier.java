package com.medslot.domain.availability;

import java.time.*;
import java.util.*;
import com.medslot.domain.availability.CombinationAvailability.Combination;
import com.medslot.domain.availability.OffsetAvailability.Requirement;
import com.medslot.domain.availability.PatientCombinationAvailability.Patient;

/** Independent single-exam TIME validation. Never establishes authorization, quota or freshness. */
public final class SingleExamTimeVerifier {
    public record Violation(String code, String objectId) {}
    public record Report(String combinationId, TimeInterval patientOccupancy,
                         Map<String,TimeInterval> resourceOccupancies, List<Violation> violations) {
        public Report {
            resourceOccupancies=Map.copyOf(resourceOccupancies); violations=List.copyOf(violations);
        }
        public boolean timeValid() { return violations.isEmpty(); }
    }
    public Report verify(Combination combination, Map<String,Requirement> requirements, Patient patient,
                         TimeInterval serviceWindow, Duration serviceDuration, Instant proposedStart) {
        Objects.requireNonNull(combination); Objects.requireNonNull(requirements); Objects.requireNonNull(patient);
        Objects.requireNonNull(serviceWindow); Objects.requireNonNull(serviceDuration); Objects.requireNonNull(proposedStart);
        if(serviceDuration.isZero()||serviceDuration.isNegative())throw new IllegalArgumentException("positive duration required");
        var service=new TimeInterval(proposedStart,proposedStart.plus(serviceDuration));
        var errors=new ArrayList<Violation>(); var occupied=new LinkedHashMap<String,TimeInterval>();
        if(service.start().isBefore(serviceWindow.start())||service.end().isAfter(serviceWindow.end()))errors.add(new Violation("SERVICE_OUTSIDE_WINDOW",patient.id()));
        for(var block:patient.blocked())if(service.start().isBefore(block.end())&&block.start().isBefore(service.end()))errors.add(new Violation("PATIENT_CONFLICT",patient.id()));
        for(var id:combination.resourceIds()) {
            if(id.equals(patient.id())) {errors.add(new Violation("PATIENT_RESOURCE_COLLISION",id));continue;}
            var r=requirements.get(id);
            if(r==null){errors.add(new Violation("MISSING_REQUIREMENT",id));continue;}
            if(!id.equals(r.resourceId())){errors.add(new Violation("RESOURCE_ID_MISMATCH",id));continue;}
            var period=new TimeInterval(proposedStart.plus(r.fromStart()),proposedStart.plus(r.untilStart()));
            occupied.put(id,period);
            if(!covered(period,r.freeWindows()))errors.add(new Violation("RESOURCE_NOT_FREE",id));
        }
        return new Report(combination.id(),service,occupied,errors);
    }
    // Reachability over the unsorted input union: no normalization, difference or start-range code reused.
    private boolean covered(TimeInterval required,List<TimeInterval> free) {
        Instant reached=required.start();
        while(reached.isBefore(required.end())) {
            Instant next=reached;
            for(var window:free)if(!window.start().isAfter(reached)&&window.end().isAfter(next))next=window.end();
            if(next.equals(reached))return false;
            reached=next;
        }
        return true;
    }
}
