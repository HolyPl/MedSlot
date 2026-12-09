package com.medslot.domain.scheduling;

import com.medslot.domain.availability.TimeInterval;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import com.medslot.domain.scheduling.FiniteCandidateScheduler.*;

class FiniteCandidateSchedulerTest {
    static final Instant T = Instant.parse("2026-12-09T23:59:50Z");
    static TimeInterval w(int a, int b) { return new TimeInterval(T.plusSeconds(a), T.plusSeconds(b)); }
    static Choice c(String id, int a, int b) { return new Choice(id, "combo-" + id, w(a,b), Map.of("E",w(a,b))); }
    static final Budget LARGE = new Budget(100000, Duration.ofSeconds(5));
    final FiniteCandidateScheduler scheduler = new FiniteCandidateScheduler();
    @Test void backtracksWhenFirstLocalChoiceBlocksOtherTask() {
        var a = new Task("A",List.of(c("early",0,10),c("late",10,20)));
        var b = new Task("B",List.of(c("only",0,10)));
        var result = scheduler.solve("limited-v1",Set.of("A","B"),List.of(a,b),List.of(),LARGE);
        assertEquals(Status.FEASIBLE,result.status()); assertEquals("late",result.selected().get("A").id());
        assertEquals(Set.of("A","B"),result.selected().keySet());
        assertThrows(UnsupportedOperationException.class,()->result.selected().clear());
        assertEquals(List.of(c("early",0,10),c("late",10,20)),a.choices());
    }
    @Test void dependencyGapWorksEvenInReverseTaskOrderAndAcrossMidnight() {
        var a=new Task("A",List.of(c("a",0,10))); var b=new Task("B",List.of(c("b",15,20)));
        assertEquals(Status.FEASIBLE,scheduler.solve("D",Set.of("A","B"),List.of(b,a),List.of(new Dependency("A","B",Duration.ofSeconds(5))),LARGE).status());
        assertEquals(Status.INFEASIBLE_IN_CANDIDATE_DOMAIN,scheduler.solve("D",Set.of("A","B"),List.of(b,a),List.of(new Dependency("A","B",Duration.ofSeconds(6))),LARGE).status());
    }
    @Test void resourceCleanupOverlapIsSeparateFromPatientService() {
        var a=new Choice("a","C",w(0,10),Map.of("E",w(0,15)));
        var b=new Choice("b","C",w(10,20),Map.of("E",w(10,20)));
        assertEquals(Status.INFEASIBLE_IN_CANDIDATE_DOMAIN,scheduler.solve("limited",Set.of("A","B"),List.of(new Task("A",List.of(a)),new Task("B",List.of(b))),List.of(),LARGE).status());
        var n=new Choice("n","N",new TimeInterval(T.plusSeconds(15),T.plusSeconds(20).plusNanos(1)),Map.of("E",w(15,25)));
        assertEquals(Status.FEASIBLE,scheduler.solve("D",Set.of("A","B"),List.of(new Task("A",List.of(a)),new Task("B",List.of(n))),List.of(),LARGE).status());
    }
    @Test void exhaustionBudgetTimeoutAndInterruptAreDifferent() {
        var tasks=List.of(new Task("A",List.of(c("a",0,10))),new Task("B",List.of(c("b",0,10))));
        var exhausted=scheduler.solve("TopK-2",Set.of("A","B"),tasks,List.of(),new Budget(2,Duration.ofSeconds(5)));
        assertEquals(Status.INFEASIBLE_IN_CANDIDATE_DOMAIN,exhausted.status()); assertEquals("TopK-2",exhausted.domainId());
        var limited=scheduler.solve("TopK-2",Set.of("A","B"),tasks,List.of(),new Budget(1,Duration.ofSeconds(5)));
        assertEquals(Status.UNKNOWN,limited.status()); assertEquals("ATTEMPT_BUDGET",limited.stopReason()); assertTrue(limited.selected().isEmpty());
        var ticks=new AtomicLong(); var timed=new FiniteCandidateScheduler(ticks::getAndIncrement);
        assertEquals("TIME_BUDGET",timed.solve("D",Set.of("A","B"),tasks,List.of(),new Budget(100,Duration.ofNanos(1))).stopReason());
        try { Thread.currentThread().interrupt(); assertEquals("INTERRUPTED",scheduler.solve("D",Set.of("A","B"),tasks,List.of(),LARGE).stopReason()); }
        finally { Thread.interrupted(); }
    }
    @Test void rejectsMissingTasksCyclesAndMalformedDomains() {
        var a=new Task("A",List.of(c("a",0,10))); var b=new Task("B",List.of(c("b",10,20)));
        assertThrows(IllegalArgumentException.class,()->scheduler.solve("D",Set.of("A","B"),List.of(a),List.of(),LARGE));
        assertThrows(IllegalArgumentException.class,()->scheduler.solve("D",Set.of("A"),List.of(a,a),List.of(),LARGE));
        assertThrows(IllegalArgumentException.class,()->scheduler.solve("D",Set.of("A","B"),List.of(a,b),List.of(new Dependency("A","B",Duration.ZERO),new Dependency("B","A",Duration.ZERO)),LARGE));
        assertThrows(IllegalArgumentException.class,()->scheduler.solve("D",Set.of("A"),List.of(a),List.of(new Dependency("A","X",Duration.ZERO)),LARGE));
        assertThrows(IllegalArgumentException.class,()->new Dependency("A","B",Duration.ofSeconds(-1)));
        assertThrows(IllegalArgumentException.class,()->new Task("A",List.of(c("a",0,1),c("a",1,2))));
        assertEquals(Status.INFEASIBLE_IN_CANDIDATE_DOMAIN,scheduler.solve("D",Set.of("A"),List.of(new Task("A",List.of())),List.of(),LARGE).status());
        assertEquals(Status.UNKNOWN,scheduler.solve("D",Set.of("A"),List.of(a),List.of(),new Budget(0,Duration.ofSeconds(5))).status());
    }
    @Test void fullCartesianProductOracleWithTickCells() {
        var random=new Random(30301);
        for(int trial=0;trial<500;trial++) {
            var tasks=new ArrayList<Task>();
            for(int ti=0;ti<3;ti++) {
                var choices=new ArrayList<Choice>();
                for(int ci=0;ci<3;ci++){int start=random.nextInt(12); int length=1+random.nextInt(4);
                    choices.add(new Choice("C"+ci,"G"+ci,w(start,start+length),Map.of("E"+random.nextInt(2),w(start-1,start+length+1))));}
                tasks.add(new Task("T"+ti,choices));
            }
            var edges=List.of(new Dependency("T0","T2",Duration.ofSeconds(1)));
            boolean expected=false;
            for(var a:tasks.get(0).choices())for(var b:tasks.get(1).choices())for(var c:tasks.get(2).choices()) {
                boolean ok=true;
                var selected=List.of(a,b,c);
                // Independent bounded cell oracle: count each patient's and unit's usage per second.
                for(int cell=-1;cell<18;cell++) {
                    var time=T.plusSeconds(cell); int patientCount=0; var resourceCount=new HashMap<String,Integer>();
                    for(var choice:selected) {
                        if(!time.isBefore(choice.service().start())&&time.isBefore(choice.service().end()))patientCount++;
                        for(var entry:choice.resources().entrySet())if(!time.isBefore(entry.getValue().start())&&time.isBefore(entry.getValue().end()))resourceCount.merge(entry.getKey(),1,Integer::sum);
                    }
                    if(patientCount>1||resourceCount.values().stream().anyMatch(n->n>1))ok=false;
                }
                if(c.service().start().isBefore(a.service().end().plusSeconds(1)))ok=false;
                expected|=ok;
            }
            var result=scheduler.solve("seed30301-trial"+trial,Set.of("T0","T1","T2"),tasks,edges,LARGE);
            assertEquals(expected?Status.FEASIBLE:Status.INFEASIBLE_IN_CANDIDATE_DOMAIN,result.status(),"trial="+trial);
            if(result.status()==Status.FEASIBLE)assertEquals(3,result.selected().size());
        }
    }
    @Test void independentVerifierRejectsMissingForgedAndConflictingWitnesses() {
        var a = c("a",0,10); var b = c("b",10,20);
        var tasks = List.of(new Task("A",List.of(a)),new Task("B",List.of(b)));
        var verifier = new FinitePlanTimeVerifier();
        assertEquals(List.of(),verifier.verify(tasks,List.of(),Map.of("A",a,"B",b)));
        assertTrue(verifier.verify(tasks,List.of(),Map.of("A",a)).contains("TASK_SET_MISMATCH"));
        assertTrue(verifier.verify(tasks,List.of(),Map.of("A",a,"B",a)).contains("CHOICE_OUTSIDE_DOMAIN:B"));
        assertTrue(verifier.verify(tasks,List.of(),Map.of("A",a,"B",a)).contains("PATIENT_OVERLAP"));
        assertTrue(verifier.verify(tasks,List.of(new Dependency("A","B",Duration.ofSeconds(1))),Map.of("A",a,"B",b)).contains("DEPENDENCY_GAP:A:B"));
        var cleanup = new Choice("a","C",w(0,10),Map.of("E",w(0,15)));
        assertTrue(verifier.verify(List.of(new Task("A",List.of(cleanup)),tasks.get(1)),List.of(),Map.of("A",cleanup,"B",b)).contains("RESOURCE_OVERLAP:E"));
    }
}
