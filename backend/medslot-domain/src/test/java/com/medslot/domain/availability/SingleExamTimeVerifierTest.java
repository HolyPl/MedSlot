package com.medslot.domain.availability;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import com.medslot.domain.availability.CombinationAvailability.Combination;
import com.medslot.domain.availability.OffsetAvailability.Requirement;
import com.medslot.domain.availability.PatientCombinationAvailability.Patient;
class SingleExamTimeVerifierTest {
    static final Instant T=Instant.parse("2026-12-09T23:59:55Z");
    static TimeInterval w(int a,int b){return new TimeInterval(T.plusSeconds(a),T.plusSeconds(b));}
    static Requirement r(String id,int a,int b,List<TimeInterval> ws){return new Requirement(id,Duration.ofSeconds(a),Duration.ofSeconds(b),ws);}
    final SingleExamTimeVerifier v=new SingleExamTimeVerifier();
    final Combination c=new Combination("A",List.of("E"));
    @Test void expandsPreparationAndCleanupAndFindsFailure() {
        var report=v.verify(c,Map.of("E",r("E",-5,15,List.of(w(0,20)))),new Patient("P",List.of()),w(5,15),Duration.ofSeconds(10),T.plusSeconds(5));
        assertTrue(report.timeValid()); assertEquals(w(0,20),report.resourceOccupancies().get("E")); assertEquals(w(5,15),report.patientOccupancy());
        var bad=v.verify(c,Map.of("E",r("E",-5,15,List.of(w(0,19)))),new Patient("P",List.of(w(14,16))),w(5,15),Duration.ofSeconds(10),T.plusSeconds(5));
        assertEquals(Set.of("RESOURCE_NOT_FREE","PATIENT_CONFLICT"),new HashSet<>(bad.violations().stream().map(SingleExamTimeVerifier.Violation::code).toList()));
    }
    @Test void adjacentUnsortedCoverageButNanosecondGapRejected() {
        assertTrue(v.verify(c,Map.of("E",r("E",0,10,List.of(w(5,10),w(0,5)))),new Patient("P",List.of(w(10,20))),w(0,10),Duration.ofSeconds(10),T).timeValid());
        var gap=List.of(w(0,5),new TimeInterval(T.plusSeconds(5).plusNanos(1),T.plusSeconds(10)));
        assertFalse(v.verify(c,Map.of("E",r("E",0,10,gap)),new Patient("P",List.of()),w(0,10),Duration.ofSeconds(10),T).timeValid());
    }
    @Test void missingInputsWindowAndImmutableEvidence() {
        var report=v.verify(c,Map.of(),new Patient("P",List.of()),w(0,5),Duration.ofSeconds(10),T);
        assertEquals(List.of("SERVICE_OUTSIDE_WINDOW","MISSING_REQUIREMENT"),report.violations().stream().map(SingleExamTimeVerifier.Violation::code).toList());
        assertThrows(UnsupportedOperationException.class,()->report.violations().clear());
        assertThrows(UnsupportedOperationException.class,()->report.resourceOccupancies().clear());
        assertThrows(IllegalArgumentException.class,()->v.verify(c,Map.of(),new Patient("P",List.of()),w(0,5),Duration.ZERO,T));
    }
    @Test void independentCellExpectation() {
        var random=new Random(10606);
        for(int trial=0;trial<1500;trial++) {
            var ws=new ArrayList<TimeInterval>(); for(int i=0;i<5;i++){int a=random.nextInt(20);ws.add(w(a,a+1+random.nextInt(8)));}
            int start=random.nextInt(15),duration=1+random.nextInt(6);
            boolean expected=true;
            for(int cell=start-2;cell<start+duration+2;cell++){
                var point=T.plusSeconds(cell);
                if(ws.stream().noneMatch(x->!point.isBefore(x.start())&&point.isBefore(x.end())))expected=false;
            }
            var result=v.verify(c,Map.of("E",r("E",-2,duration+2,ws)),new Patient("P",List.of()),w(0,30),Duration.ofSeconds(duration),T.plusSeconds(start));
            assertEquals(expected,result.timeValid(),"trial="+trial);
        }
    }
}
