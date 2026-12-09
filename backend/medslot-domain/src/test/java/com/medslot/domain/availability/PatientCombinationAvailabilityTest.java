package com.medslot.domain.availability;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import com.medslot.domain.availability.CombinationAvailability.Combination;
import com.medslot.domain.availability.OffsetAvailability.*;
import com.medslot.domain.availability.PatientCombinationAvailability.Patient;
class PatientCombinationAvailabilityTest {
    static final Instant T=Instant.parse("2026-12-09T23:59:50Z");
    static TimeInterval w(int a,int b){return new TimeInterval(T.plusSeconds(a),T.plusSeconds(b));}
    static Requirement r(String id,int from,int until,List<TimeInterval> ws){return new Requirement(id,Duration.ofSeconds(from),Duration.ofSeconds(until),ws);}
    final PatientCombinationAvailability q=new PatientCombinationAvailability();
    @Test void patientIsMandatoryAndLatestSingletonSurvives() {
        var c=new Combination("A",List.of("E","R"));
        var map=Map.of("E",r("E",-5,20,List.of(w(0,25))),"R",r("R",0,25,List.of(w(5,30))));
        var result=q.findStarts(List.of(c),map,new Patient("P",List.of()),w(5,25),Duration.ofSeconds(20));
        assertEquals(List.of(new StartRange(T.plusSeconds(5),T.plusSeconds(5))),result.getFirst().starts());
        assertEquals(c,result.getFirst().combination());
        assertTrue(q.findStarts(List.of(c),map,new Patient("P",List.of(w(5,6))),w(5,25),Duration.ofSeconds(20)).getFirst().starts().isEmpty());
        assertThrows(NullPointerException.class,()->q.findStarts(List.of(c),map,null,w(5,25),Duration.ofSeconds(20)));
    }
    @Test void missingAndMismatchedRequirementsCannotHideBehindBusyPatient() {
        var c=new Combination("A",List.of("E")); var p=new Patient("P",List.of(w(0,30)));
        assertThrows(NullPointerException.class,()->q.findStarts(List.of(c),Map.of(),p,w(0,20),Duration.ofSeconds(10)));
        assertThrows(IllegalArgumentException.class,()->q.findStarts(List.of(c),Map.of("E",r("X",0,10,List.of())),p,w(0,20),Duration.ofSeconds(10)));
        assertThrows(IllegalArgumentException.class,()->q.findStarts(List.of(c),Map.of(),p,w(0,20),Duration.ZERO));
        assertThrows(IllegalArgumentException.class,()->q.findStarts(List.of(new Combination("A",List.of("P"))),Map.of(),p,w(0,20),Duration.ofSeconds(1)));
    }
    @Test void precisePatientBoundaryAndImmutableResults() {
        var c=new Combination("A",List.of("E"));
        Instant end=T.plusSeconds(10).plusNanos(1);
        var scope=new TimeInterval(T,end);
        var result=q.findStarts(List.of(c),Map.of("E",r("E",0,5,List.of(w(-5,30)))),new Patient("P",List.of(new TimeInterval(end,end.plusSeconds(1)))),scope,Duration.ofSeconds(5));
        assertEquals(end.minusSeconds(5),result.getFirst().starts().getLast().latest());
        assertThrows(UnsupportedOperationException.class,()->result.clear());
        assertThrows(UnsupportedOperationException.class,()->result.getFirst().starts().clear());
    }
    @Test void independentCombinedOccupancyOracle() {
        var random=new Random(10505);
        var cs=List.of(new Combination("A",List.of("E1","S")),new Combination("B",List.of("E2","S")));
        for(int trial=0;trial<1000;trial++) {
            int duration=1+random.nextInt(5);
            var map=new HashMap<String,Requirement>();
            for(var id:List.of("E1","E2","S"))map.put(id,r(id,-random.nextInt(3),duration+random.nextInt(3),windows(random)));
            var blocked=windows(random);
            var actual=q.findStarts(cs,map,new Patient("P",blocked),w(0,20),Duration.ofSeconds(duration));
            for(int ci=0;ci<2;ci++)for(int s=0;s<=20;s++) {
                boolean expected=s+duration<=20;
                for(int t=s;t<s+duration;t++)if(covers(blocked,t))expected=false;
                for(var id:cs.get(ci).resourceIds()){
                    var req=map.get(id);
                    for(long t=s+req.fromStart().getSeconds();t<s+req.untilStart().getSeconds();t++)if(!covers(req.freeWindows(),t))expected=false;
                }
                var point=T.plusSeconds(s);
                boolean found=actual.get(ci).starts().stream().anyMatch(v->!point.isBefore(v.earliest())&&!point.isAfter(v.latest()));
                assertEquals(expected,found,"trial="+trial+" combination="+ci+" start="+s);
            }
        }
    }
    static boolean covers(List<TimeInterval> ws,long second){var t=T.plusSeconds(second);return ws.stream().anyMatch(v->!t.isBefore(v.start())&&t.isBefore(v.end()));}
    static List<TimeInterval> windows(Random r){var ws=new ArrayList<TimeInterval>();for(int i=0;i<4;i++){int a=r.nextInt(25)-3;ws.add(w(a,a+1+r.nextInt(12)));}return ws;}
}
