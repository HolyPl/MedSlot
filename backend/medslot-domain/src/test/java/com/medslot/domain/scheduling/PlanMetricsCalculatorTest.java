package com.medslot.domain.scheduling;

import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.scheduling.FiniteCandidateScheduler.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PlanMetricsCalculatorTest {
    final PlanMetricsCalculator calculator = new PlanMetricsCalculator();
    static Choice choice(String id, String start, String end) {
        var time = new TimeInterval(Instant.parse(start), Instant.parse(end));
        return new Choice(id, "combo", time, Map.of("E", time));
    }
    PlanMetricsCalculator.Metrics measure(Map<String, Choice> selected, List<Dependency> edges, String zone) {
        var tasks = selected.entrySet().stream().map(e -> new Task(e.getKey(), List.of(e.getValue()))).toList();
        return calculator.calculate(selected.keySet(), tasks, edges, selected, zone);
    }
    @Test void singleAndMidnightExclusiveEnd() {
        var result = measure(Map.of("A",choice("a","2026-12-09T15:40:00Z","2026-12-09T16:00:00Z")),List.of(),"Asia/Shanghai");
        assertEquals(Duration.ofMinutes(20),result.span()); assertEquals(result.span(),result.serviceTime());
        assertEquals(Duration.ZERO,result.sameDateIdle()); assertEquals(Duration.ZERO,result.overnightIdle());
        assertEquals(1,result.serviceStartDateCount()); assertEquals(1,result.calendarSpanDays()); assertTrue(result.gaps().isEmpty());
    }
    @Test void sameDayAndNonAdjacentDependencyNotDoubleCounted() {
        var a=choice("a","2026-12-09T00:00:00Z","2026-12-09T00:20:00Z");
        var b=choice("b","2026-12-09T00:40:00Z","2026-12-09T01:00:00Z");
        var c=choice("c","2026-12-09T01:30:00Z","2026-12-09T02:00:00Z");
        var selected=new LinkedHashMap<String,Choice>(); selected.put("C",c); selected.put("A",a); selected.put("B",b);
        var edges=List.of(new Dependency("A","C",Duration.ofMinutes(40)),new Dependency("A","B",Duration.ofMinutes(15)));
        var result=measure(selected,edges,"Asia/Shanghai");
        assertEquals(Duration.ofHours(2),result.span()); assertEquals(Duration.ofMinutes(70),result.serviceTime());
        assertEquals(Duration.ofMinutes(50),result.sameDateIdle()); assertEquals(Duration.ofMinutes(15),result.adjacentSameDateMinimum());
        assertEquals(List.of("A","B","C"),result.chronologicalTaskIds());
        assertFalse(result.dependencyGaps().get(1).adjacentInServiceOrder());
        assertEquals(Duration.ofMinutes(70),result.dependencyGaps().get(1).actual());
        assertEquals(List.of("C","A","B"),new ArrayList<>(selected.keySet()));
        assertThrows(UnsupportedOperationException.class,()->result.gaps().clear());
    }
    @Test void overnightIsNotSameDayWaitingAndCountsAreSeparate() {
        var result=measure(Map.of("A",choice("a","2026-12-09T15:00:00Z","2026-12-09T15:30:00Z"),
                "B",choice("b","2026-12-10T00:00:00Z","2026-12-10T00:30:00Z")),List.of(),"Asia/Shanghai");
        assertEquals(Duration.ZERO,result.sameDateIdle()); assertEquals(Duration.ofMinutes(510),result.overnightIdle());
        assertEquals(Duration.ofMinutes(570),result.span()); assertEquals(2,result.serviceStartDateCount()); assertEquals(2,result.calendarSpanDays());
        var cross=measure(Map.of("A",choice("a","2026-12-09T15:50:00Z","2026-12-09T16:10:00Z")),List.of(),"Asia/Shanghai");
        assertEquals(1,cross.serviceStartDateCount()); assertEquals(2,cross.calendarSpanDays());
    }
    @Test void springDstUsesElapsedInstantTime() {
        var result=measure(Map.of("A",choice("a","2026-03-08T06:00:00Z","2026-03-08T06:30:00Z"),
                "B",choice("b","2026-03-08T07:30:00Z","2026-03-08T08:00:00Z")),List.of(),"America/New_York");
        // Local 01:30 to 03:30 spans only one real hour, not two.
        assertEquals(Duration.ofHours(1),result.sameDateIdle()); assertEquals(Duration.ofHours(2),result.span());
        assertEquals(1,result.calendarSpanDays());
    }
    @Test void fallDstRepeatingLocalHourStillHasPositiveGap() {
        var result=measure(Map.of("A",choice("a","2026-11-01T05:00:00Z","2026-11-01T05:30:00Z"),
                "B",choice("b","2026-11-01T06:30:00Z","2026-11-01T07:00:00Z")),List.of(),"America/New_York");
        assertEquals(Duration.ofHours(1),result.sameDateIdle()); assertEquals(Duration.ofHours(2),result.span());
    }
    @Test void adjacentAndNanosecondAndCrossingServiceClassification() {
        var result=measure(Map.of("A",choice("a","2026-12-09T15:59:59Z","2026-12-09T16:00:00Z"),
                "B",choice("b","2026-12-09T16:00:00Z","2026-12-09T16:00:00.000000001Z")),List.of(),"Asia/Shanghai");
        assertEquals(Duration.ZERO,result.sameDateIdle()); assertEquals(Duration.ZERO,result.overnightIdle());
        assertEquals(Duration.ofSeconds(1).plusNanos(1),result.span());
        var crossing=measure(Map.of("A",choice("a","2026-12-09T15:50:00Z","2026-12-09T16:10:00Z"),
                "B",choice("b","2026-12-09T16:20:00Z","2026-12-09T16:30:00Z")),List.of(),"Asia/Shanghai");
        assertEquals(Duration.ofMinutes(10),crossing.sameDateIdle()); // Gap is 00:10–00:20 despite distinct service start dates.
    }
    @Test void missingUnknownInvalidWitnessAndTimezoneRejected() {
        var a=choice("a","2026-12-09T00:00:00Z","2026-12-09T00:10:00Z");
        var task=new Task("A",List.of(a));
        assertThrows(IllegalArgumentException.class,()->calculator.calculate(Set.of("A"),List.of(task),List.of(),Map.of(),"UTC"));
        assertThrows(IllegalArgumentException.class,()->calculator.calculate(Set.of("A"),List.of(task),List.of(),Map.of("X",a),"UTC"));
        assertThrows(NullPointerException.class,()->measure(Map.of("A",a),List.of(),null));
        assertThrows(IllegalArgumentException.class,()->measure(Map.of("A",a),List.of(),"+08:00"));
        assertThrows(IllegalArgumentException.class,()->measure(Map.of("A",a),List.of(new Dependency("A","X",Duration.ZERO)),"UTC"));
        assertThrows(IllegalArgumentException.class,()->measure(Map.of("A",a,"B",a),List.of(),"UTC"));
    }
}
