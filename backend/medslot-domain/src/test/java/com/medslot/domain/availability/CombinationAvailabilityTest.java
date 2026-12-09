package com.medslot.domain.availability;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import com.medslot.domain.availability.CombinationAvailability.Combination;

class CombinationAvailabilityTest {
    private static final Instant BASE = Instant.parse("2026-12-09T00:00:00Z");
    private static TimeInterval w(int a,int b) { return new TimeInterval(BASE.plusSeconds(a), BASE.plusSeconds(b)); }
    private final CombinationAvailability query = new CombinationAvailability();
    @Test void separateCombinationsPatientConflictAndScope() {
        var a = new Combination("A", List.of("E1","S1"));
        var b = new Combination("B", List.of("E2","S2"));
        var result = query.findWindows(List.of(a,b), Map.of("E1",List.of(w(0,30)),"S1",List.of(w(0,20)),
                "E2",List.of(w(10,40)),"S2",List.of(w(20,40))), List.of(w(15,25)), w(5,35), Duration.ofSeconds(5));
        assertEquals(a,result.get(0).combination()); assertEquals(b,result.get(1).combination());
        assertEquals(w(5,35),result.get(0).scope());
        assertEquals(List.of(w(5,15)),result.get(0).windows());
        assertEquals(List.of(w(25,35)),result.get(1).windows());
    }
    @Test void neverMixesResourcesAndKeepsIdenticalWindowIdentities() {
        var a = new Combination("A",List.of("E1","S1"));
        var b = new Combination("B",List.of("E2","S2"));
        var map = Map.of("E1",List.of(w(0,10)),"S1",List.of(w(10,20)),"E2",List.of(w(10,20)),"S2",List.of(w(0,10)));
        var no = query.findWindows(List.of(a,b),map,List.of(),w(0,20),Duration.ofSeconds(1));
        assertTrue(no.stream().allMatch(c -> c.windows().isEmpty()));
        var yes = query.findWindows(List.of(a,b),Map.of("E1",List.of(w(0,20)),"S1",List.of(w(0,20)),
                "E2",List.of(w(0,20)),"S2",List.of(w(0,20))),List.of(),w(0,20),Duration.ofSeconds(1));
        assertEquals(2,yes.size()); assertNotEquals(yes.get(0).combination(),yes.get(1).combination());
    }
    @Test void adjacentPatientBlockAndNanosecondSplit() {
        var c = new Combination("C",List.of("E"));
        var result = query.findWindows(List.of(c),Map.of("E",List.of(w(0,20))), List.of(w(-5,0),w(20,25)),w(0,20),Duration.ofSeconds(20));
        assertEquals(List.of(w(0,20)),result.getFirst().windows());
        var block = new TimeInterval(BASE.plusNanos(1),BASE.plusNanos(2));
        var split = query.findWindows(List.of(c),Map.of("E",List.of(w(0,1))),List.of(block),w(0,1),Duration.ofNanos(1));
        assertEquals(2,split.getFirst().windows().size());
        assertEquals(BASE.plusNanos(1),split.getFirst().windows().getFirst().end());
    }
    @Test void invalidAndIncompleteInputIsNotNoAvailability() {
        var c = new Combination("C",List.of("E","S"));
        assertThrows(IllegalArgumentException.class, () -> query.findWindows(List.of(c),Map.of("E",List.of()),List.of(),w(0,20),Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new Combination(" ",List.of("E")));
        assertThrows(IllegalArgumentException.class, () -> new Combination("C",List.of("E","E")));
        assertThrows(IllegalArgumentException.class, () -> new Combination("C",List.of()));
        assertThrows(IllegalArgumentException.class, () -> query.findWindows(List.of(c,c),Map.of("E",List.of(),"S",List.of()),List.of(),w(0,20),Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> query.findWindows(List.of(),Map.of(),List.of(),w(0,20),Duration.ZERO));
        assertThrows(NullPointerException.class, () -> query.findWindows(List.of(),Map.of(),null,w(0,20),Duration.ofSeconds(1)));
        assertEquals(List.of(),query.findWindows(List.of(),Map.of(),List.of(),w(0,20),Duration.ofSeconds(1)));
    }
    @Test void inputAndResultsRemainImmutableAndFullBlockIsExplicit() {
        var ids = new ArrayList<>(List.of("E")); var c = new Combination("C",ids); ids.clear();
        var windows = new ArrayList<>(List.of(w(0,20))); var blocked = new ArrayList<>(List.of(w(0,20)));
        var result = query.findWindows(List.of(c),Map.of("E",windows),blocked,w(0,20),Duration.ofSeconds(1));
        assertEquals(List.of("E"),c.resourceIds()); assertTrue(result.getFirst().windows().isEmpty());
        assertEquals(List.of(w(0,20)),windows); assertEquals(List.of(w(0,20)),blocked);
        assertThrows(UnsupportedOperationException.class, () -> result.clear());
        assertThrows(UnsupportedOperationException.class, () -> result.getFirst().windows().add(w(30,40)));
    }
    @Test void independentOracleForTwoCombinationsAndPatient() {
        var random = new Random(20261210L);
        var combinations = List.of(new Combination("A",List.of("E1","S")),new Combination("B",List.of("E2","S")));
        for(int trial=0;trial<2000;trial++) {
            var map = Map.of("E1",randomWindows(random),"E2",randomWindows(random),"S",randomWindows(random));
            var blocked = randomWindows(random); int min = 1 + random.nextInt(5);
            var actual = query.findWindows(combinations,map,blocked,w(2,18),Duration.ofSeconds(min));
            for(int c=0;c<2;c++) {
                var expected = new ArrayList<TimeInterval>(); int run=-1;
                for(int cell=2;cell<=18;cell++) {
                    final var t=BASE.plusSeconds(cell);
                    boolean free=cell<18 && combinations.get(c).resourceIds().stream().allMatch(id -> contains(map.get(id),t)) && !contains(blocked,t);
                    if(free && run<0) run=cell;
                    if(!free && run>=0) { if(cell-run>=min) expected.add(w(run,cell)); run=-1; }
                }
                assertEquals(expected,actual.get(c).windows(),"trial="+trial+", combination="+c);
            }
        }
    }
    private static boolean contains(List<TimeInterval> ws, Instant t) { return ws.stream().anyMatch(w -> !t.isBefore(w.start()) && t.isBefore(w.end())); }
    private static List<TimeInterval> randomWindows(Random r) {
        var result=new ArrayList<TimeInterval>();
        for(int i=0,n=r.nextInt(6);i<n;i++){int a=r.nextInt(20);result.add(w(a,a+1+r.nextInt(20-a)));} return result;
    }
}
