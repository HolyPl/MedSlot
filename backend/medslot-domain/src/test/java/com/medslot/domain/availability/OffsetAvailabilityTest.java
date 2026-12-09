package com.medslot.domain.availability;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import com.medslot.domain.availability.OffsetAvailability.*;
class OffsetAvailabilityTest {
    static final Instant T=Instant.parse("2026-12-09T23:59:50Z");
    static TimeInterval w(int a,int b){return new TimeInterval(T.plusSeconds(a),T.plusSeconds(b));}
    static Requirement r(String id,int a,int b,List<TimeInterval> ws){return new Requirement(id,Duration.ofSeconds(a),Duration.ofSeconds(b),ws);}
    final OffsetAvailability q=new OffsetAvailability();
    @Test void preparationCleanupAndPatientGiveSingleton() {
        var c=q.findStarts("A",List.of(r("device",-5,20,List.of(w(0,25))),r("room",0,25,List.of(w(5,30))),r("patient",0,20,List.of(w(5,25)))),new StartRange(T,T.plusSeconds(60)));
        assertEquals(List.of(new StartRange(T.plusSeconds(5),T.plusSeconds(5))),c.starts());
        assertEquals("A",c.combinationId()); assertEquals(List.of("device","room","patient"),c.resourceIds());
    }
    @Test void mergesAdjacentWindowsAndPreservesNanoseconds() {
        Instant a=T.plusNanos(1);
        var c=q.findStarts("A",List.of(new Requirement("E",Duration.ZERO,Duration.ofSeconds(20),List.of(new TimeInterval(a,a.plusSeconds(10)),new TimeInterval(a.plusSeconds(10),a.plusSeconds(20))))),new StartRange(a,a.plusSeconds(100)));
        assertEquals(List.of(new StartRange(a,a)),c.starts());
        assertThrows(UnsupportedOperationException.class,()->c.starts().clear());
    }
    @Test void invalidEmptyAndOverflowAreNotAvailability() {
        assertThrows(IllegalArgumentException.class,()->new StartRange(T.plusSeconds(1),T));
        assertThrows(IllegalArgumentException.class,()->r("E",1,1,List.of()));
        assertThrows(IllegalArgumentException.class,()->q.findStarts("A",List.of(),new StartRange(T,T)));
        var r=r("E",0,2,List.of());
        assertTrue(q.findStarts("A",List.of(r),new StartRange(T,T)).starts().isEmpty());
        assertThrows(IllegalArgumentException.class,()->q.findStarts("A",List.of(r,r),new StartRange(T,T)));
        assertThrows(DateTimeException.class,()->q.findStarts("A",List.of(new Requirement("E",Duration.ofSeconds(1),Duration.ofSeconds(3),List.of(new TimeInterval(Instant.MIN,Instant.MIN.plusSeconds(2))))),new StartRange(T,T)));
    }
    @Test void independentOccupancyOracle() {
        var random=new Random(10404);
        for(int trial=0;trial<1500;trial++) {
            var requirements=new ArrayList<Requirement>();
            for(int i=0;i<3;i++) {
                var ws=new ArrayList<TimeInterval>(); for(int n=0;n<4;n++){int a=random.nextInt(20);ws.add(w(a,a+1+random.nextInt(10)));}
                int from=random.nextInt(7)-3; requirements.add(r("R"+i,from,from+1+random.nextInt(8),ws));
            }
            var result=q.findStarts("A",requirements,new StartRange(T,T.plusSeconds(20)));
            for(int start=0;start<=20;start++) {
                final int s=start;
                boolean expected=true;
                for(var requirement:requirements) {
                    for(long cell=s+requirement.fromStart().getSeconds();cell<s+requirement.untilStart().getSeconds();cell++) {
                        final Instant point=T.plusSeconds(cell);
                        if(requirement.freeWindows().stream().noneMatch(v->!point.isBefore(v.start())&&point.isBefore(v.end())))expected=false;
                    }
                }
                var point=T.plusSeconds(start);
                boolean actual=result.starts().stream().anyMatch(v->!point.isBefore(v.earliest())&&!point.isAfter(v.latest()));
                assertEquals(expected,actual,"trial="+trial+" start="+start);
            }
        }
    }
}

