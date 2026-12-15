package com.medslot.domain.scheduling;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.scheduling.FiniteOrderModel.*;
import com.medslot.domain.scheduling.TieredOrderScheduler.*;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * Verifies D-M03-06 §4 deepened Java scheduler:
 * - Single-task fast path (no DFS/JNI)
 * - BitSet conflict pruning, quantity forward checking, lexicographic branch-and-bound, bounded K-heap (maxHeap <= K)
 * - Classified CP-SAT fault handling, divergence detection, non-optimal merge, and strict monotonic deadline
 */
class DeepenedSchedulerTest {
    private static final LocalDate DAY1 = LocalDate.of(2026, 12, 20);
    private static final LocalDate DAY2 = LocalDate.of(2026, 12, 21);

    @Test
    void pruningCountersAndBoundedHeapTriggerOnRealInstance() {
        // 4 tasks x 6 options each (1,296 combinations), shared unit u1 & stock S1=4, varying softPenalty
        // Guarantees conflictRemoved > 0, quantityRemoved > 0, boundPrunes > 0, maxHeap <= K=2
        var tasks = new ArrayList<TaskSpec>();
        long hour = 3_600_000_000L;
        for (int t = 0; t < 4; t++) {
            var opts = new ArrayList<CandidateOption>();
            for (int k = 0; k < 6; k++) {
                long start = k * hour;
                long end = start + 1_800_000_000L; // 30 min
                LocalDate day = (k < 4) ? DAY1 : DAY2;
                int penalty = (t + k) % 4; // varying soft penalties
                long qty = (k % 2 == 0) ? 1L : 2L;
                opts.add(new CandidateOption(
                    "t" + t + "_c" + k, "T" + t, start, 1_800_000_000L, day, day,
                    new IntervalMicros(start, end),
                    Map.of("U1", new IntervalMicros(start, end)),
                    Map.of("S1", qty),
                    penalty));
            }
            tasks.add(new TaskSpec("T" + t, opts));
        }
        var problem = new OrderProblem("dom-prune", tasks, List.of(), Map.of("S1", 5L), false, 0L, 10 * hour);

        int topK = 2;
        SolveReport dfs = JointQuantityScheduler.solveDfs(problem, topK, 200_000L, 5_000L);
        assertEquals(SolveStatus.FEASIBLE, dfs.status());
        assertTrue(dfs.domainExhausted());
        assertEquals(topK, dfs.solutions().size());

        SolveMetrics m = dfs.metrics();
        assertTrue(m.nodes() > 0, "expected nodes > 0");
        assertTrue(m.conflictRemoved() > 0, "expected BitSet conflictRemoved > 0, got " + m.conflictRemoved());
        assertTrue(m.quantityRemoved() > 0, "expected quantityRemoved > 0, got " + m.quantityRemoved());
        assertTrue(m.boundPrunes() > 0, "expected branch-and-bound boundPrunes > 0, got " + m.boundPrunes());
        assertTrue(m.maxHeap() <= topK && m.maxHeap() > 0, "expected 0 < maxHeap <= K, got " + m.maxHeap());
        assertEquals(4, m.maxDepth());

        // Cross-check against independent brute-force enumeration (no pruning) for K=1, 2, 5
        var allFeasible = bruteForceAll(problem);
        assertTrue(allFeasible.size() > 10, "expected many feasible solutions to exercise heap eviction");
        for (int k : new int[]{1, 2, 5}) {
            SolveReport r = JointQuantityScheduler.solveDfs(problem, k, 200_000L, 5_000L);
            assertEquals(Math.min(k, allFeasible.size()), r.solutions().size());
            assertTrue(r.metrics().maxHeap() <= k);
            for (int i = 0; i < r.solutions().size(); i++) {
                assertEquals(allFeasible.get(i).objective(), r.solutions().get(i).objective(), "rank " + i + " objective mismatch for K=" + k);
                assertEquals(allFeasible.get(i).canonicalKey(), r.solutions().get(i).canonicalKey(), "rank " + i + " key mismatch for K=" + k);
            }
        }
        System.out.printf("D06_PRUNE_METRICS: nodes=%d conflictRemoved=%d qtyRemoved=%d boundPrunes=%d maxHeap=%d maxDepth=%d totalFeasible=%d%n",
            m.nodes(), m.conflictRemoved(), m.quantityRemoved(), m.boundPrunes(), m.maxHeap(), m.maxDepth(), allFeasible.size());
    }

    @Test
    void singleTaskFastPathAndClassifiedCpSatFaults() {
        // 1. Single task fast path: filters out over-budget option, never calls CP-SAT
        var opts = List.of(
            new CandidateOption("c1", "T1", 1000L, 500L, DAY1, DAY1, new IntervalMicros(1000L, 1500L), Map.of(), Map.of("S1", 5L), 0), // exceeds balance=2
            new CandidateOption("c2", "T1", 2000L, 500L, DAY1, DAY1, new IntervalMicros(2000L, 2500L), Map.of(), Map.of("S1", 1L), 2),
            new CandidateOption("c3", "T1", 3000L, 500L, DAY1, DAY1, new IntervalMicros(3000L, 3500L), Map.of(), Map.of("S1", 1L), 0)
        );
        var singleProb = new OrderProblem("dom-single", List.of(new TaskSpec("T1", opts)), List.of(), Map.of("S1", 2L), false, 0L, 10_000L);
        TieredResult singleRes = TieredOrderScheduler.solve(singleProb, 2, 1_000L, RoutingMode.AUTO,
            (p, k, ms) -> { throw new AssertionError("CP-SAT must NEVER be invoked for n=1"); });
        assertEquals("JAVA_SINGLE_TASK", singleRes.selectedPath());
        assertEquals(SolveStatus.FEASIBLE, singleRes.report().status());
        assertEquals(2, singleRes.report().solutions().size());
        assertEquals("c3", singleRes.report().solutions().getFirst().chosenByTask().get("T1").choiceId());
        assertEquals(1, singleRes.report().metrics().quantityRemoved());

        // 2. Multi-task problem for classified CP-SAT fault & divergence checks
        var t1 = new TaskSpec("T1", List.of(
            new CandidateOption("a1", "T1", 0L, 100L, DAY1, DAY1, new IntervalMicros(0L, 100L), Map.of(), Map.of(), 1),
            new CandidateOption("a2", "T1", 200L, 100L, DAY1, DAY1, new IntervalMicros(200L, 300L), Map.of(), Map.of(), 0)
        ));
        var t2 = new TaskSpec("T2", List.of(
            new CandidateOption("b1", "T2", 400L, 100L, DAY1, DAY1, new IntervalMicros(400L, 500L), Map.of(), Map.of(), 0)
        ));
        var multiProb = new OrderProblem("dom-multi", List.of(t1, t2), List.of(), Map.of(), false, 0L, 1000L);

        // 2a. Degradable fault (QUEUE_FULL) -> bounded degradation to Java
        TieredResult degRes = TieredOrderScheduler.solve(multiProb, 2, 1_000L, RoutingMode.FORCE_CPSAT,
            (p, k, ms) -> { throw new CpSatFaultException(CpSatFaultKind.QUEUE_FULL, "saturated"); });
        assertTrue(degRes.degraded());
        assertEquals("CPSAT_DEGRADED_JAVA", degRes.selectedPath());
        assertEquals(SolveStatus.FEASIBLE, degRes.report().status());

        // 2b. Non-degradable fault (PROTOCOL_CORRUPT / DOMAIN_MISMATCH) -> MUST propagate, never silently degrade!
        for (CpSatFaultKind fatal : List.of(CpSatFaultKind.PROTOCOL_CORRUPT, CpSatFaultKind.DOMAIN_MISMATCH, CpSatFaultKind.MODEL_ERROR)) {
            CpSatFaultException ex = assertThrows(CpSatFaultException.class, () ->
                TieredOrderScheduler.solve(multiProb, 2, 1_000L, RoutingMode.FORCE_CPSAT,
                    (p, k, ms) -> { throw new CpSatFaultException(fatal, "fatal " + fatal); }));
            assertEquals(fatal, ex.kind());
        }

        // 2c. CP-SAT reports INFEASIBLE while verified Java witness exists -> SOLVER_DIVERGENCE
        TieredResult divRes = TieredOrderScheduler.solve(multiProb, 2, 1_000L, RoutingMode.FORCE_CPSAT,
            (p, k, ms) -> new SolveReport(SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN, List.of(), true, 1, 1000L, "FAKE_INFEASIBLE"));
        assertEquals("SOLVER_DIVERGENCE", divRes.selectedPath());
        assertEquals(SolveStatus.UNKNOWN, divRes.report().status());

        // 2d. Non-optimal CP-SAT returns worse solution (a1+b1 penalty=1) while Java Greedy found better (a2+b1 penalty=0) -> merge keeps better!
        var worseMap = Map.of("T1", t1.options().get(0), "T2", t2.options().get(0));
        var worseWitness = new ScheduleWitness(worseMap, IndependentScheduleVerifier.verify(multiProb, worseMap).objective());
        TieredResult mergedRes = TieredOrderScheduler.solve(multiProb, 1, 1_000L, RoutingMode.FORCE_CPSAT,
            (p, k, ms) -> new SolveReport(SolveStatus.FEASIBLE, List.of(worseWitness), false, 1, 1000L, "SUBOPTIMAL_CP"));
        assertEquals(SolveStatus.FEASIBLE, mergedRes.report().status());
        assertEquals("a2", mergedRes.report().solutions().getFirst().chosenByTask().get("T1").choiceId(),
            "merged result must not discard better Java incumbent");

        // 2e. Zero remaining budget -> immediate BUDGET_EXHAUSTED (no Math.max(50,...) extension)
        TieredResult zeroBudget = TieredOrderScheduler.solve(multiProb, 1, 0L, RoutingMode.AUTO, null);
        assertEquals(SolveStatus.UNKNOWN, zeroBudget.report().status());
        assertEquals("BUDGET_EXHAUSTED", zeroBudget.selectedPath());
    }

    private static List<ScheduleWitness> bruteForceAll(OrderProblem p) {
        var res = new ArrayList<ScheduleWitness>();
        enumerate(p, 0, new LinkedHashMap<>(), res);
        res.sort(Comparator.comparing(ScheduleWitness::objective).thenComparing(ScheduleWitness::canonicalKey));
        return res;
    }

    private static void enumerate(OrderProblem p, int idx, Map<String, CandidateOption> cur, List<ScheduleWitness> out) {
        if (idx == p.tasks().size()) {
            var ver = IndependentScheduleVerifier.verify(p, cur);
            if (ver.valid()) out.add(new ScheduleWitness(cur, ver.objective()));
            return;
        }
        TaskSpec t = p.tasks().get(idx);
        for (CandidateOption opt : t.options()) {
            cur.put(t.taskId(), opt);
            enumerate(p, idx + 1, cur, out);
            cur.remove(t.taskId());
        }
    }
}
