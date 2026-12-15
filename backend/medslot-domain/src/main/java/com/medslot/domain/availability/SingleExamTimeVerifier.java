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
        return verify(combination, requirements, patient, serviceWindow, serviceDuration, proposedStart,
            Duration.ZERO, serviceDuration);
    }

    /**
     * Independent TIME validation including the patient's configured preparation/cleanup occupancy.
     * patientFromStart is <= 0 (preparation) and patientUntilStart is duration + cleanup, so the full
     * patient interval [start+fromStart, start+untilStart) must lie inside the request window and avoid blocked periods.
     * This is still time-only; it never proves authorization, quota, version freshness or a new commitment.
     */
    public Report verify(Combination combination, Map<String,Requirement> requirements, Patient patient,
                         TimeInterval serviceWindow, Duration serviceDuration, Instant proposedStart,
                         Duration patientFromStart, Duration patientUntilStart) {
        Objects.requireNonNull(combination); Objects.requireNonNull(requirements); Objects.requireNonNull(patient);
        Objects.requireNonNull(serviceWindow); Objects.requireNonNull(serviceDuration); Objects.requireNonNull(proposedStart);
        Objects.requireNonNull(patientFromStart); Objects.requireNonNull(patientUntilStart);
        if(serviceDuration.isZero()||serviceDuration.isNegative())throw new IllegalArgumentException("positive duration required");
        var service=new TimeInterval(proposedStart,proposedStart.plus(serviceDuration));
        var patientOccupancy=new TimeInterval(proposedStart.plus(patientFromStart),proposedStart.plus(patientUntilStart));
        var errors=new ArrayList<Violation>(); var occupied=new LinkedHashMap<String,TimeInterval>();
        if(service.start().isBefore(serviceWindow.start())||service.end().isAfter(serviceWindow.end()))errors.add(new Violation("SERVICE_OUTSIDE_WINDOW",patient.id()));
        boolean extendedPatient=!patientFromStart.isZero()||!patientUntilStart.equals(serviceDuration);
        if(extendedPatient&&(patientOccupancy.start().isBefore(serviceWindow.start())||patientOccupancy.end().isAfter(serviceWindow.end())))errors.add(new Violation("PATIENT_OUTSIDE_WINDOW",patient.id()));
        for(var block:patient.blocked())if(patientOccupancy.start().isBefore(block.end())&&block.start().isBefore(patientOccupancy.end()))errors.add(new Violation("PATIENT_CONFLICT",patient.id()));
        for(var id:combination.resourceIds()) {
            if(id.equals(patient.id())) {errors.add(new Violation("PATIENT_RESOURCE_COLLISION",id));continue;}
            var r=requirements.get(id);
            if(r==null){errors.add(new Violation("MISSING_REQUIREMENT",id));continue;}
            if(!id.equals(r.resourceId())){errors.add(new Violation("RESOURCE_ID_MISMATCH",id));continue;}
            var period=new TimeInterval(proposedStart.plus(r.fromStart()),proposedStart.plus(r.untilStart()));
            occupied.put(id,period);
            if(!covered(period,r.freeWindows()))errors.add(new Violation("RESOURCE_NOT_FREE",id));
        }
        return new Report(combination.id(),patientOccupancy,occupied,errors);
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
