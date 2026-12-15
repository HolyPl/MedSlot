package com.medslot.domain.scheduling;

import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.scheduling.FiniteCandidateScheduler.*;
import java.time.*;
import java.util.*;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CooperativeSearchBudgetTest {
    static final Instant T=Instant.parse("2026-12-09T00:00:00Z");
    static final Budget B=new Budget(1000,Duration.ofNanos(10));
    static Choice c(String id,int start) {
        var w=new TimeInterval(T.plusSeconds(start),T.plusSeconds(start+10));
        return new Choice(id,"C",w,Map.of("E",w));
    }
    static List<Task> one(){return List.of(new Task("A",List.of(c("a",0),c("b",10))));}
    // Clock only advances at a named semantic checkpoint. No sleeps or processor-speed assumptions.
    static LongSupplier atBoundary(String method,int occurrence,boolean interrupt) {
        return new LongSupplier(){int hits;long now;
            public long getAsLong(){
                if(Arrays.stream(Thread.currentThread().getStackTrace()).anyMatch(f->f.getMethodName().equals(method))) {
                    if(++hits==occurrence){now=10;if(interrupt)Thread.currentThread().interrupt();}
                }
                return now;
            }
        };
    }
    @Test void greedyChecksInsideRejectedCandidateLoop() {
        var tasks=List.of(new Task("A",List.of(c("a",0))),new Task("B",List.of(c("b0",0),c("b1",0),c("b2",0))));
        var result=new FiniteBaselineScheduler(atBoundary("rejectionReason",2,false)).run(FiniteBaselineScheduler.Strategy.DAG_GREEDY,"D",Set.of("A","B"),tasks,List.of(),B);
        assertEquals(FiniteBaselineScheduler.Status.UNKNOWN,result.status());assertEquals("TIME_BUDGET",result.stopReason());
        assertEquals(3,result.attempts());assertTrue(result.selected().isEmpty());
    }
    @Test void referenceAndEnumeratorCheckDuringCompatibility() {
        var tasks=List.of(new Task("A",List.of(c("a",0))),new Task("B",List.of(c("b",10))));
        // Fifth solve clock read is the first compatibility-prefix check after two attempts.
        var reference=new FiniteCandidateScheduler(atBoundary("solve",5,false)).solve("D",Set.of("A","B"),tasks,List.of(),B);
        assertEquals("TIME_BUDGET",reference.stopReason());assertEquals(2,reference.attempts());
        var enumeration=new FinitePlanEnumerator(atBoundary("compatible",1,false)).enumerate("D",2,Set.of("A","B"),tasks,List.of(),B);
        assertEquals("TIME_BUDGET",enumeration.stopReason());assertTrue(enumeration.plans().isEmpty());
    }
    @Test void stopAfterVerifierCannotPublishWitnessForAnyStrategy() {
        var tasks=one();var ids=Set.of("A");
        var reference=new FiniteCandidateScheduler(atBoundary("checked",2,false)).solve("D",ids,tasks,List.of(),B);
        assertEquals(FiniteCandidateScheduler.Status.UNKNOWN,reference.status());assertTrue(reference.selected().isEmpty());
        for(var strategy:FiniteBaselineScheduler.Strategy.values()) {
            var result=new FiniteBaselineScheduler(atBoundary("checked",2,false)).run(strategy,"D",ids,tasks,List.of(),B);
            assertEquals(FiniteBaselineScheduler.Status.UNKNOWN,result.status());assertTrue(result.selected().isEmpty());
        }
        var enumeration=new FinitePlanEnumerator(atBoundary("checked",2,false)).enumerate("D",1,ids,tasks,List.of(),B);
        assertEquals(FinitePlanEnumerator.Status.UNKNOWN,enumeration.status());assertEquals(0,enumeration.count());
    }
    @Test void enumeratorKeepsOnlyEarlierAcceptedPlansOnStopDuringNextVerification() {
        var result=new FinitePlanEnumerator(atBoundary("checked",4,false)).enumerate("D",3,Set.of("A"),one(),List.of(),B);
        assertEquals(FinitePlanEnumerator.Status.UNKNOWN,result.status());assertEquals(1,result.count());
        assertEquals("a",result.plans().getFirst().get("A").id());assertEquals(2,result.attempts());
    }
    @Test void interruptWinsOverDeadlineAndFlagIsRetained() {
        try {
            var result=new FinitePlanEnumerator(atBoundary("checked",2,true)).enumerate("D",1,Set.of("A"),one(),List.of(),B);
            assertEquals("INTERRUPTED",result.stopReason());assertEquals(0,result.count());assertTrue(Thread.currentThread().isInterrupted());
        } finally {Thread.interrupted();}
    }
    @Test void exactLastAttemptCanFinishAndInvalidInputIsNotUnknown() {
        var tasks=List.of(new Task("A",List.of(c("a",0))));var budget=new Budget(1,Duration.ofSeconds(5));
        assertEquals(FiniteCandidateScheduler.Status.FEASIBLE,new FiniteCandidateScheduler().solve("D",Set.of("A"),tasks,List.of(),budget).status());
        assertEquals(FinitePlanEnumerator.Status.CANDIDATE_LIMITED,new FinitePlanEnumerator().enumerate("D",1,Set.of("A"),tasks,List.of(),budget).status());
        for(var strategy:FiniteBaselineScheduler.Strategy.values())assertEquals(FiniteBaselineScheduler.Status.FEASIBLE,new FiniteBaselineScheduler().run(strategy,"D",Set.of("A"),tasks,List.of(),budget).status());
        assertThrows(IllegalArgumentException.class,()->new FiniteCandidateScheduler(()->Long.MAX_VALUE).solve("D",Set.of("missing"),tasks,List.of(),budget));
    }
    @Test void checkedValidationPropagatesRealErrorsInsteadOfBudgetUnknown() {
        var control=new SearchControl(()->0,B);
        assertThrows(IllegalStateException.class,()->control.checked(()->{throw new IllegalStateException("model error");}));
    }

    @Test void earliestStopsDuringItsLocalMinimumScanWithoutCommittingTask() {
        var result=new FiniteBaselineScheduler(atBoundary("independentEarliest",3,false)).run(
                FiniteBaselineScheduler.Strategy.INDEPENDENT_EARLIEST,"D",Set.of("A"),one(),List.of(),B);
        assertEquals(FiniteBaselineScheduler.Status.UNKNOWN,result.status());
        assertEquals("TIME_BUDGET",result.stopReason()); assertEquals(0,result.attempts());
    }
    @Test void cancellationOrDeadlineBeforeAttemptWinsOverZeroAttemptAllowance() {
        var timed=new FiniteCandidateScheduler(atBoundary("solve",2,false)).solve(
                "D",Set.of("A"),one(),List.of(),new Budget(0,Duration.ofNanos(10)));
        assertEquals("TIME_BUDGET",timed.stopReason());assertEquals(0,timed.attempts());
        try {
            Thread.currentThread().interrupt();
            var stopped=new FiniteBaselineScheduler().run(FiniteBaselineScheduler.Strategy.DAG_GREEDY,
                    "D",Set.of("A"),one(),List.of(),new Budget(0,Duration.ofNanos(1)));
            assertEquals("INTERRUPTED",stopped.stopReason());assertTrue(Thread.currentThread().isInterrupted());
        } finally {Thread.interrupted();}
    }
}
