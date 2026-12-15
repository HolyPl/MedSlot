package com.medslot.solver;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.scheduling.*;
import com.medslot.domain.scheduling.FiniteOrderModel.*;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * Group F & Group G(R3) Linux Docker verification (D-M03-06 §5):
 * 1. Truly independent 1,000-case brute-force oracle written directly in this test class:
 *    - ZERO calls to IndependentScheduleVerifier, DagConstraintPropagator, or PlanMetricsCalculator!
 *    - Runs ALL 1,000 cases through BOTH JointQuantityScheduler.solveDfs AND CpSatOrderSolver.solve
 *      across K in {1, 3, 5}.
 *    - Real dynamic counters (checked, feasible, infeasible, mismatch, hardViolations, timeout, skipped)
 *      with strict accounting identity checked + timeout + skipped == total and zero violations/mismatches.
 * 2. Fair R3 benchmark (n=1, 3, 6, 10, fixed seed=40402) comparing Earliest, Greedy, Deepened DFS, and CP-SAT.
 */
class CpSatOrderSolverTest {
    private static final LocalDate DAY1 = LocalDate.of(2026, 12, 20);
    private static final LocalDate DAY2 = LocalDate.of(2026, 12, 21);

    @Test
    void independentOracle1000CasesBothDfsAndCpSatZeroViolations() {
        var rng = new Random(40401L);
        final int total = 1000;
        int checked = 0;
        int feasible = 0;
        int infeasible = 0;
        int mismatch = 0;
        int hardViolations = 0;
        int timeout = 0;
        int skipped = 0;
        int[] kValues = {1, 3, 5};

        for (int tc = 0; tc < total; tc++) {
            int n = 2 + rng.nextInt(2); // 2 or 3 tasks
            int m = 2 + rng.nextInt(3); // 2..4 options per task (small domain for exact independent enumeration)
            int topK = kValues[tc % kValues.length];
            OrderProblem problem = generateInstance(rng, "oracle-" + tc, n, m, 3);

            // 1. Truly independent brute-force oracle (no production verifier, propagator, or metrics calculator!)
            List<OracleWitness> oracleAll = independentBruteForce(problem);
            boolean oracleFeasible = !oracleAll.isEmpty();

            // 2. Run BOTH Deepened Java DFS and real Linux OR-Tools CP-SAT on EVERY instance!
            SolveReport dfs = JointQuantityScheduler.solveDfs(problem, topK, 200_000L, 5_000L);
            SolveReport cp = CpSatOrderSolver.solve(problem, topK, 5_000L);

            if (dfs.status() == SolveStatus.UNKNOWN || cp.status() == SolveStatus.UNKNOWN) {
                timeout++;
                continue;
            }
            checked++;
            if (oracleFeasible) feasible++; else infeasible++;

            boolean dfsFeas = (dfs.status() == SolveStatus.FEASIBLE);
            boolean cpFeas = (cp.status() == SolveStatus.FEASIBLE);
            if (dfsFeas != oracleFeasible || cpFeas != oracleFeasible) {
                mismatch++;
                fail("Feasibility mismatch tc=" + tc + " oracle=" + oracleFeasible + " dfs=" + dfs.status() + " cp=" + cp.status());
            }

            if (oracleFeasible) {
                int expectedCount = Math.min(topK, oracleAll.size());
                if (dfs.solutions().size() != expectedCount || cp.solutions().size() != expectedCount) {
                    mismatch++;
                    fail("Top-K count mismatch tc=" + tc + " K=" + topK + " expected=" + expectedCount
                        + " dfs=" + dfs.solutions().size() + " cp=" + cp.solutions().size());
                }
                // Independently verify EVERY returned witness from BOTH DFS and CP-SAT!
                for (int r = 0; r < expectedCount; r++) {
                    OracleWitness oracleRank = oracleAll.get(r);
                    ScheduleWitness dfsW = dfs.solutions().get(r);
                    ScheduleWitness cpW = cp.solutions().get(r);

                    LexObjective dfsRawObj = independentCheckAndScore(problem, dfsW.chosenByTask());
                    if (dfsRawObj == null) {
                        hardViolations++;
                        fail("DFS hard constraint violation at tc=" + tc + " rank=" + r);
                    }
                    LexObjective cpRawObj = independentCheckAndScore(problem, cpW.chosenByTask());
                    if (cpRawObj == null) {
                        hardViolations++;
                        fail("CP-SAT hard constraint violation at tc=" + tc + " rank=" + r);
                    }
                    if (!dfsRawObj.equals(oracleRank.objective()) || !cpRawObj.equals(oracleRank.objective())) {
                        mismatch++;
                        fail("Objective mismatch tc=" + tc + " rank=" + r
                            + " oracle=" + oracleRank.objective() + " key=" + oracleRank.canonicalKey()
                            + " dfs=" + dfsRawObj + " key=" + dfsW.canonicalKey()
                            + " cp=" + cpRawObj + " key=" + cpW.canonicalKey()
                            + " cpReason=" + cp.reason() + " cpExh=" + cp.domainExhausted()
                            + " problem=" + problem);
                    }
                }
            }
        }

        assertEquals(total, checked + timeout + skipped, "accounting identity must hold");
        assertEquals(total, checked, "all 1,000 instances must complete without timeout or skip");
        assertEquals(0, mismatch, "zero oracle mismatches allowed");
        assertEquals(0, hardViolations, "zero hard constraint violations allowed");
        assertTrue(feasible > 100 && infeasible > 100, "balanced feasible/infeasible mix required");

        System.out.printf(
            "D06_GROUP_F_ORACLE_1000: total=%d checked=%d feasible=%d infeasible=%d mismatch=%d hardViolations=%d timeout=%d skipped=%d%n",
            total, checked, feasible, infeasible, mismatch, hardViolations, timeout, skipped);
    }

    @Test
    void oracle54TwoByTwoAttributionAndR3ExtendedEvidence() {
        // Reconstruct exact oracle-54 instance from seed=40401L
        var rng = new Random(40401L);
        OrderProblem oracle54 = null;
        int oracle54K = 1;
        int[] kValues = {1, 3, 5};
        for (int tc = 0; tc <= 54; tc++) {
            int n = 2 + rng.nextInt(2);
            int m = 2 + rng.nextInt(3);
            int topK = kValues[tc % kValues.length];
            OrderProblem p = generateInstance(rng, "oracle-" + tc, n, m, 3);
            if (tc == 54) {
                oracle54 = p;
                oracle54K = topK;
            }
        }
        assertNotNull(oracle54);
        List<OracleWitness> oracleAll = independentBruteForce(oracle54);
        assertFalse(oracleAll.isEmpty());
        LexObjective truthObj = oracleAll.getFirst().objective();

        // 2x2 grid: {legacyDayMaxEquality=true/false} x {presolve=true/false}
        for (boolean legacyDay : new boolean[]{true, false}) {
            for (boolean presolve : new boolean[]{true, false}) {
                SolveReport rep = CpSatOrderSolver.solveDiagnostic(oracle54, oracle54K, 5.0, presolve, legacyDay);
                String objStr = rep.solutions().isEmpty() ? "NONE" : rep.solutions().getFirst().objective().toString();
                boolean matchesOracle = !rep.solutions().isEmpty()
                    && rep.solutions().getFirst().objective().equals(truthObj);
                System.out.printf("ORACLE54_2X2: legacyDay=%s presolve=%s status=%s optimal=%s obj=%s oracle=%s match=%s%n",
                    legacyDay, presolve, rep.status(), rep.domainExhausted(), objStr, truthObj, matchesOracle);
                if (!presolve) {
                    assertTrue(matchesOracle, "presolve=false MUST match independent oracle on oracle-54");
                }
            }
        }

        // Held-out seed=40499L + complex m=16, 32 candidate domains + n=10 full feasibility accounting
        var heldRng = new Random(40499L);
        for (int m : new int[]{16, 32}) {
            int inst = 15;
            int dFeas = 0, dInfeas = 0, dUnk = 0, cFeas = 0, cInfeas = 0, cUnk = 0;
            long dNs = 0, cNs = 0;
            for (int i = 0; i < inst; i++) {
                OrderProblem p = generateInstance(heldRng, "r3-m" + m + "-" + i, 5, m, 4);
                long t0 = System.nanoTime();
                var dr = JointQuantityScheduler.solveDfs(p, 3, 50_000L, 1_500L);
                dNs += System.nanoTime() - t0;
                if (dr.status() == SolveStatus.FEASIBLE) dFeas++;
                else if (dr.status() == SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN) dInfeas++;
                else dUnk++;

                t0 = System.nanoTime();
                var cr = CpSatOrderSolver.solve(p, 3, 1_500L);
                cNs += System.nanoTime() - t0;
                if (cr.status() == SolveStatus.FEASIBLE) cFeas++;
                else if (cr.status() == SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN) cInfeas++;
                else cUnk++;
            }
            System.out.printf("D04_01B_R3_COMPLEX[seed=40499 n=5 m=%d inst=%d]: DFS(feas=%d infeas=%d unk=%d avgMs=%.2f) CPSAT(feas=%d infeas=%d unk=%d avgMs=%.2f)%n",
                m, inst, dFeas, dInfeas, dUnk, dNs / 1e6 / inst, cFeas, cInfeas, cUnk, cNs / 1e6 / inst);
        }
    }

    @Test
    void r3FairBenchmarkDfsVsCpSatVsBaselines() {
        var rng = new Random(40402L);
        int[] sizes = {1, 3, 6, 10};
        for (int n : sizes) {
            int instances = 30;
            int eOk = 0, gOk = 0, dOk = 0, dInfeas = 0, dUnk = 0, cOk = 0, cInfeas = 0, cUnk = 0;
            long eNs = 0, gNs = 0, dNs = 0, cNs = 0;
            long dNodes = 0, dPrunes = 0;
            int cBetterThanG = 0;

            for (int i = 0; i < instances; i++) {
                OrderProblem p = generateInstance(rng, "r3-" + n + "-" + i, n, 5, 4);
                long t0 = System.nanoTime();
                var er = JointQuantityScheduler.solveEarliest(p);
                eNs += System.nanoTime() - t0;
                if (er.status() == SolveStatus.FEASIBLE) eOk++;

                t0 = System.nanoTime();
                var gr = JointQuantityScheduler.solveGreedy(p);
                gNs += System.nanoTime() - t0;
                if (gr.status() == SolveStatus.FEASIBLE) gOk++;

                t0 = System.nanoTime();
                var dr = JointQuantityScheduler.solveDfs(p, 3, 50_000L, 1_500L);
                dNs += System.nanoTime() - t0;
                if (dr.status() == SolveStatus.FEASIBLE) dOk++;
                else if (dr.status() == SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN) dInfeas++;
                else dUnk++;
                dNodes += dr.metrics().nodes();
                dPrunes += dr.metrics().boundPrunes();

                t0 = System.nanoTime();
                var cr = CpSatOrderSolver.solve(p, 3, 1_500L);
                cNs += System.nanoTime() - t0;
                if (cr.status() == SolveStatus.FEASIBLE) {
                    cOk++;
                    if (gr.status() == SolveStatus.FEASIBLE
                        && cr.solutions().getFirst().objective().compareTo(gr.solutions().getFirst().objective()) < 0) {
                        cBetterThanG++;
                    }
                } else if (cr.status() == SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN) {
                    cInfeas++;
                } else {
                    cUnk++;
                }
            }
            System.out.printf(
                "D06_R3_BENCH[n=%d inst=%d] | Earliest=%d (%.2fms) | Greedy=%d (%.2fms) | DFS=%d/infeas=%d/unk=%d (%.2fms nodes=%d boundPrunes=%d) | CPSAT=%d/infeas=%d/unk=%d (%.2fms betterThanGreedy=%d)%n",
                n, instances,
                eOk, eNs / 1e6 / instances,
                gOk, gNs / 1e6 / instances,
                dOk, dInfeas, dUnk, dNs / 1e6 / instances, dNodes, dPrunes,
                cOk, cInfeas, cUnk, cNs / 1e6 / instances, cBetterThanG);
            assertTrue(dOk >= eOk && cOk >= eOk);
        }
    }

    // --- Truly Independent Brute-Force Oracle (ZERO calls to production Verifier / Propagator / Metrics) ---

    private record OracleWitness(Map<String, CandidateOption> chosen, LexObjective objective, String canonicalKey) {}

    private static List<OracleWitness> independentBruteForce(OrderProblem problem) {
        var out = new ArrayList<OracleWitness>();
        enumerateRaw(problem, 0, new LinkedHashMap<>(), out);
        out.sort(Comparator.comparing(OracleWitness::objective).thenComparing(OracleWitness::canonicalKey));
        return out;
    }

    private static void enumerateRaw(OrderProblem p, int idx, Map<String, CandidateOption> cur, List<OracleWitness> out) {
        if (idx == p.tasks().size()) {
            LexObjective obj = independentCheckAndScore(p, cur);
            if (obj != null) {
                var sorted = new TreeMap<>(cur);
                var sb = new StringBuilder();
                for (var e : sorted.entrySet()) sb.append(e.getKey()).append('=').append(e.getValue().choiceId()).append(';');
                out.add(new OracleWitness(Map.copyOf(sorted), obj, sb.toString()));
            }
            return;
        }
        TaskSpec t = p.tasks().get(idx);
        for (CandidateOption o : t.options()) {
            cur.put(t.taskId(), o);
            enumerateRaw(p, idx + 1, cur, out);
            cur.remove(t.taskId());
        }
    }

    /** Returns exact (D, P, W, H) if and only if ALL raw hard constraints hold; null if any violation occurs. */
    private static LexObjective independentCheckAndScore(OrderProblem p, Map<String, CandidateOption> chosen) {
        if (chosen.size() != p.tasks().size()) return null;
        var list = new ArrayList<CandidateOption>(chosen.values());

        // 1. Window bounds
        for (CandidateOption o : list) {
            if (o.startUs() < p.hardWindowStartUs() || o.endUs() > p.hardWindowEndUs()) return null;
        }
        // 2. Pairwise patient overlap, unit overlap, and strictSameDay
        for (int i = 0; i < list.size(); i++) {
            CandidateOption a = list.get(i);
            for (int j = i + 1; j < list.size(); j++) {
                CandidateOption b = list.get(j);
                if (a.patientSpan().startUs() < b.patientSpan().endUs() && b.patientSpan().startUs() < a.patientSpan().endUs()) {
                    return null;
                }
                if (p.strictSameDay() && !a.serviceStartDay().equals(b.serviceStartDay())) {
                    return null;
                }
                for (var ue : a.unitSpans().entrySet()) {
                    IntervalMicros bs = b.unitSpans().get(ue.getKey());
                    if (bs != null && ue.getValue().startUs() < bs.endUs() && bs.startUs() < ue.getValue().endUs()) {
                        return null;
                    }
                }
            }
        }
        // 3. DAG edges
        for (DagEdge e : p.edges()) {
            CandidateOption from = chosen.get(e.fromTaskId());
            CandidateOption to = chosen.get(e.toTaskId());
            if (from == null || to == null) return null;
            if (from.endUs() + e.minGapUs() > to.startUs()) return null;
        }
        // 4. Joint quantity balances
        var usedQty = new HashMap<String, Long>();
        for (CandidateOption o : list) {
            for (var q : o.quantityDemands().entrySet()) {
                usedQty.merge(q.getKey(), q.getValue(), Long::sum);
            }
        }
        for (var u : usedQty.entrySet()) {
            Long bal = p.quantityBalances().get(u.getKey());
            if (bal == null || u.getValue() > bal) return null;
        }

        // 5. Raw (D, P, W, H) computation directly from chosen options
        var days = new HashSet<LocalDate>();
        int softSum = 0;
        long minStart = Long.MAX_VALUE, maxEnd = Long.MIN_VALUE;
        var byDay = new HashMap<LocalDate, List<CandidateOption>>();
        for (CandidateOption o : list) {
            days.add(o.serviceStartDay());
            softSum += o.softPenalty();
            if (o.startUs() < minStart) minStart = o.startUs();
            if (o.endUs() > maxEnd) maxEnd = o.endUs();
            byDay.computeIfAbsent(o.serviceStartDay(), k -> new ArrayList<>()).add(o);
        }
        long idleUs = 0L;
        for (var dayList : byDay.values()) {
            if (dayList.size() >= 2) {
                dayList.sort(Comparator.comparingLong(CandidateOption::startUs));
                for (int k = 1; k < dayList.size(); k++) {
                    long gap = dayList.get(k).startUs() - dayList.get(k - 1).endUs();
                    if (gap > 0) idleUs += gap;
                }
            }
        }
        return new LexObjective(days.size(), softSum, idleUs, maxEnd - minStart);
    }

    private static OrderProblem generateInstance(Random rng, String id, int n, int m, int unitCount) {
        var tasks = new ArrayList<TaskSpec>(n);
        long slot = 1_800_000_000L; // 30 min
        for (int i = 0; i < n; i++) {
            String tid = "T" + i;
            var opts = new ArrayList<CandidateOption>(m);
            for (int j = 0; j < m; j++) {
                boolean day2 = rng.nextInt(4) == 0;
                long base = day2 ? 86_400_000_000L : 0L;
                long start = base + rng.nextInt(12) * slot;
                long dur = (1 + rng.nextInt(2)) * 900_000_000L;
                LocalDate d = day2 ? DAY2 : DAY1;
                String unit = "U" + rng.nextInt(unitCount);
                var q = Map.of("S1", (long) (1 + rng.nextInt(2)));
                opts.add(new CandidateOption(
                    tid + "_c" + j, tid, start, dur, d, d,
                    new IntervalMicros(start, start + dur),
                    Map.of(unit, new IntervalMicros(start, start + dur)),
                    q, rng.nextInt(3)));
            }
            tasks.add(new TaskSpec(tid, opts));
        }
        var edges = new ArrayList<DagEdge>();
        for (int i = 0; i + 1 < n; i++) {
            if (rng.nextInt(3) == 0) {
                edges.add(new DagEdge("T" + i, "T" + (i + 1), 300_000_000L));
            }
        }
        long stockBal = Math.max(1L, n + rng.nextInt(Math.max(1, n / 2 + 1)));
        boolean strictSameDay = rng.nextInt(4) == 0;
        return new OrderProblem(id, tasks, edges, Map.of("S1", stockBal), strictSameDay, 0L, 200_000_000_000L);
    }
}
