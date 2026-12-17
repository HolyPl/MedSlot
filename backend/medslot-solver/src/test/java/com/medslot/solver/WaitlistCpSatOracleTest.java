package com.medslot.solver;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.scheduling.FiniteOrderModel.*;
import com.medslot.domain.scheduling.JointQuantityScheduler;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * D-M05-02 r2 §8.5 #2: Real Linux Docker OR-Tools CP-SAT vs Production Java DFS vs
 * Independent Small-Domain Cartesian Brute-Force Oracle (seed=50502, 1000 cases).
 */
class WaitlistCpSatOracleTest {
    private static final long SEED_50502 = 50502L;
    private static final LocalDate DAY1 = LocalDate.of(2026, 12, 20);
    private static final LocalDate DAY2 = LocalDate.of(2026, 12, 21);

    @Test
    void seed50502_1000Cases_JavaAndLinuxCpSatMatchIndependentOracle() {
        var rng = new Random(SEED_50502);
        int total = 1000;
        int feasible = 0, infeasible = 0, mismatches = 0;

        for (int i = 0; i < total; i++) {
            OrderProblem p = generateCase(rng, i);
            OracleRes oracle = bruteForceOracle(p);
            SolveReport dfs = JointQuantityScheduler.solveDfs(p, 3, 200_000L, 5000L);
            SolveReport cpsat = CpSatOrderSolver.solve(p, 1, 2.0);

            if (oracle.feasible) {
                feasible++;
                if (dfs.status() != SolveStatus.FEASIBLE || cpsat.status() != SolveStatus.FEASIBLE) {
                    mismatches++;
                    fail("Case " + i + ": oracle feasible but dfs=" + dfs.status() + " cpsat=" + cpsat.status()
                        + " (" + cpsat.reason() + ")");
                }
                assertEquals(oracle.bestObj, dfs.solutions().getFirst().objective(), "Case " + i + " DFS obj mismatch");
                assertEquals(oracle.bestObj, cpsat.solutions().getFirst().objective(), "Case " + i + " CPSAT obj mismatch");
                assertTrue(oracle.optimalKeys.contains(dfs.solutions().getFirst().canonicalKey()),
                    "Case " + i + " DFS key not in optimal set");
                assertTrue(oracle.optimalKeys.contains(cpsat.solutions().getFirst().canonicalKey()),
                    "Case " + i + " CPSAT key not in optimal set");
            } else {
                infeasible++;
                assertEquals(SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN, dfs.status(),
                    "Case " + i + " DFS expected infeasible");
                assertEquals(SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN, cpsat.status(),
                    "Case " + i + " CPSAT expected infeasible but got " + cpsat.status() + " (" + cpsat.reason() + ")");
            }
        }
        System.out.printf("D05_02_LINUX_CPSAT_ORACLE_1000: seed=%d checked=%d feasible=%d infeasible=%d mismatch=%d%n",
            SEED_50502, total, feasible, infeasible, mismatches);
        assertEquals(0, mismatches);
    }

    @Test
    void cpSatCounterexamples_rank9WitnessAndJointQuantityOnlyRelease() {
        var opts = new ArrayList<CandidateOption>();
        for (int k = 0; k < 10; k++) {
            long s = k * 3_600_000_000L;
            opts.add(new CandidateOption("c" + k, "t0", s, 1_800_000_000L, DAY1, DAY1,
                new IntervalMicros(s, s + 1_800_000_000L),
                Map.of("u1", new IntervalMicros(s, s + 1_800_000_000L)), Map.of(), 0));
        }
        var pRank9 = new OrderProblem("cpsat-rank9", List.of(new TaskSpec("t0", opts)), List.of(),
            Map.of(), false, 0L, 50_000_000_000L,
            new WaitlistSolveSpec(Set.of("c8"), Map.of(), null));
        SolveReport rRank9 = CpSatOrderSolver.solve(pRank9, 1, 2.0);
        assertEquals(SolveStatus.FEASIBLE, rRank9.status());
        assertEquals("c8", rRank9.solutions().getFirst().chosenByTask().get("t0").choiceId());

        var t0 = new TaskSpec("t0", List.of(
            new CandidateOption("t0_q1", "t0", 0L, 1_800_000_000L, DAY1, DAY1,
                new IntervalMicros(0L, 1_800_000_000L), Map.of("u1", new IntervalMicros(0L, 1_800_000_000L)),
                Map.of("STOCK:dye", 1L), 0),
            new CandidateOption("t0_q2", "t0", 0L, 1_800_000_000L, DAY1, DAY1,
                new IntervalMicros(0L, 1_800_000_000L), Map.of("u1", new IntervalMicros(0L, 1_800_000_000L)),
                Map.of("STOCK:dye", 2L), 1)
        ));
        var t1 = new TaskSpec("t1", List.of(
            new CandidateOption("t1_q1", "t1", 3_600_000_000L, 1_800_000_000L, DAY1, DAY1,
                new IntervalMicros(3_600_000_000L, 5_400_000_000L), Map.of("u2", new IntervalMicros(3_600_000_000L, 5_400_000_000L)),
                Map.of("STOCK:dye", 1L), 0)
        ));
        var pQtyOnly = new OrderProblem("cpsat-qty-only", List.of(t0, t1), List.of(),
            Map.of("STOCK:dye", 3L), false, 0L, 20_000_000_000L,
            new WaitlistSolveSpec(Set.of(), Map.of("STOCK:dye", 3L), null));
        SolveReport rQty = CpSatOrderSolver.solve(pQtyOnly, 1, 2.0);
        assertEquals(SolveStatus.FEASIBLE, rQty.status());
        assertEquals("t0_q2", rQty.solutions().getFirst().chosenByTask().get("t0").choiceId());
    }

    private record OracleRes(boolean feasible, LexObjective bestObj, Set<String> optimalKeys) {}

    private static OrderProblem generateCase(Random rng, int idx) {
        int n = 2 + rng.nextInt(2);
        String[] units = {"u1", "u2", "u3"};
        String[] buckets = {"STOCK:b1", "QUOTA:b2"};
        var balances = new LinkedHashMap<String, Long>();
        balances.put(buckets[0], 1L + rng.nextInt(5));
        balances.put(buckets[1], 1L + rng.nextInt(5));

        var tasks = new ArrayList<TaskSpec>(n);
        var witnessIds = new LinkedHashSet<String>();
        var oldStarts = new LinkedHashMap<String, Long>();

        for (int i = 0; i < n; i++) {
            String tid = "t" + i;
            int m = 2 + rng.nextInt(3);
            var opts = new ArrayList<CandidateOption>(m);
            long minOptStart = Long.MAX_VALUE;
            for (int c = 0; c < m; c++) {
                String cid = tid + "_c" + c;
                boolean day2 = rng.nextInt(4) == 0;
                LocalDate day = day2 ? DAY2 : DAY1;
                long baseUs = day2 ? 86_400_000_000L : 0L;
                long startUs = baseUs + (rng.nextInt(12) * 1_800_000_000L);
                long durUs = (1 + rng.nextInt(2)) * 1_800_000_000L;
                var pSpan = new IntervalMicros(startUs, startUs + durUs);
                String u = units[rng.nextInt(units.length)];
                var uSpans = Map.of(u, new IntervalMicros(startUs, startUs + durUs));
                var qDem = new LinkedHashMap<String, Long>();
                if (rng.nextBoolean()) qDem.put(buckets[0], 1L + rng.nextInt(2));
                if (rng.nextBoolean()) qDem.put(buckets[1], 1L + rng.nextInt(2));
                int pen = rng.nextInt(4);
                opts.add(new CandidateOption(cid, tid, startUs, durUs, day, day, pSpan, uSpans, qDem, pen));
                if (rng.nextInt(3) == 0) witnessIds.add(cid);
                minOptStart = Math.min(minOptStart, startUs);
            }
            tasks.add(new TaskSpec(tid, opts));
            oldStarts.put(tid, minOptStart + (rng.nextInt(3) * 1_800_000_000L));
        }

        var edges = new ArrayList<DagEdge>();
        if (rng.nextBoolean()) edges.add(new DagEdge("t0", "t1", rng.nextInt(2) * 1_800_000_000L));
        boolean strictSameDay = rng.nextInt(3) == 0;

        var relBuckets = new LinkedHashMap<String, Long>();
        if (rng.nextBoolean()) relBuckets.put(buckets[0], 1L + rng.nextInt(3));
        if (rng.nextInt(3) == 0) relBuckets.put(buckets[1], 1L + rng.nextInt(3));

        ImprovementSpec imp = null;
        int modePick = idx % 3;
        if (modePick == 1) {
            imp = ImprovementSpec.earlier(oldStarts);
        } else if (modePick == 2) {
            int p0 = 1 + rng.nextInt(5);
            long h0 = (rng.nextInt(14) + 2) * 1_800_000_000L;
            long w0 = (rng.nextInt(8) + 1) * 1_800_000_000L;
            List<IntervalMicros> fixedSpans = rng.nextBoolean()
                ? List.of(new IntervalMicros(25_200_000_000L, 27_000_000_000L))
                : List.of();
            long fixedMaxEnd = fixedSpans.isEmpty() ? Long.MIN_VALUE : 27_000_000_000L;
            imp = ImprovementSpec.better(p0, h0, w0, fixedMaxEnd, fixedSpans);
        }

        var ws = new WaitlistSolveSpec(witnessIds, relBuckets, imp);
        return new OrderProblem("wl-50502-" + idx, tasks, edges, balances, strictSameDay,
            0L, 200_000_000_000L, ws);
    }

    private static OracleRes bruteForceOracle(OrderProblem p) {
        int n = p.tasks().size();
        int[] idx = new int[n];
        LexObjective bestObj = null;
        var optKeys = new LinkedHashSet<String>();
        boolean any = false;
        while (true) {
            var chosen = new LinkedHashMap<String, CandidateOption>();
            for (int i = 0; i < n; i++) chosen.put(p.tasks().get(i).taskId(), p.tasks().get(i).options().get(idx[i]));
            if (isValid(p, chosen)) {
                any = true;
                LexObjective obj = score(chosen.values());
                String key = ckey(chosen);
                if (bestObj == null || obj.compareTo(bestObj) < 0) {
                    bestObj = obj;
                    optKeys.clear();
                    optKeys.add(key);
                } else if (obj.compareTo(bestObj) == 0) {
                    optKeys.add(key);
                }
            }
            int pos = n - 1;
            while (pos >= 0) {
                idx[pos]++;
                if (idx[pos] < p.tasks().get(pos).options().size()) break;
                idx[pos] = 0;
                pos--;
            }
            if (pos < 0) break;
        }
        return new OracleRes(any, bestObj, optKeys);
    }

    private static boolean isValid(OrderProblem p, Map<String, CandidateOption> chosen) {
        var list = new ArrayList<>(chosen.values());
        for (CandidateOption o : list) if (o.startUs() < p.hardWindowStartUs() || o.endUs() > p.hardWindowEndUs()) return false;
        for (DagEdge e : p.edges()) if (chosen.get(e.fromTaskId()).endUs() + e.minGapUs() > chosen.get(e.toTaskId()).startUs()) return false;
        if (p.strictSameDay()) {
            LocalDate d0 = list.getFirst().serviceStartDay();
            for (CandidateOption o : list) if (!d0.equals(o.serviceStartDay())) return false;
        }
        for (int i = 0; i < list.size(); i++) {
            for (int j = i + 1; j < list.size(); j++) {
                CandidateOption a = list.get(i), b = list.get(j);
                if (a.patientSpan().startUs() < b.patientSpan().endUs() && b.patientSpan().startUs() < a.patientSpan().endUs()) return false;
                for (var ue : a.unitSpans().entrySet()) {
                    IntervalMicros bs = b.unitSpans().get(ue.getKey());
                    if (bs != null && ue.getValue().startUs() < bs.endUs() && bs.startUs() < ue.getValue().endUs()) return false;
                }
            }
        }
        var used = new HashMap<String, Long>();
        for (CandidateOption o : list) for (var q : o.quantityDemands().entrySet()) used.merge(q.getKey(), q.getValue(), Long::sum);
        for (var e : used.entrySet()) {
            Long bal = p.quantityBalances().get(e.getKey());
            if (bal == null || e.getValue() > bal) return false;
        }
        WaitlistSolveSpec ws = p.waitlistSpec();
        if (ws != null) {
            boolean touched = false;
            for (CandidateOption o : list) if (ws.witnessChoiceIds().contains(o.choiceId())) { touched = true; break; }
            if (!touched) for (var be : ws.releaseBucketThresholds().entrySet()) if (used.getOrDefault(be.getKey(), 0L) >= be.getValue()) { touched = true; break; }
            if (!touched) return false;
            ImprovementSpec imp = ws.improvement();
            if (imp != null && imp.mode() == ImprovementMode.EARLIER) {
                boolean anyLess = false;
                for (var oe : imp.oldStartUsByTask().entrySet()) {
                    CandidateOption o = chosen.get(oe.getKey());
                    if (o.startUs() > oe.getValue()) return false;
                    if (o.startUs() < oe.getValue()) anyLess = true;
                }
                if (!anyLess) return false;
            } else if (imp != null && imp.mode() == ImprovementMode.BETTER) {
                int sumP = 0;
                long maxE = imp.fixedMaxServiceEndUs();
                var pSpans = new ArrayList<IntervalMicros>(imp.fixedPatientSpans());
                for (CandidateOption o : list) {
                    sumP += o.softPenalty();
                    if (o.endUs() > maxE) maxE = o.endUs();
                    pSpans.add(o.patientSpan());
                }
                pSpans.sort(Comparator.comparingLong(IntervalMicros::startUs).thenComparingLong(IntervalMicros::endUs));
                long gapW = 0L;
                for (int i = 0; i + 1 < pSpans.size(); i++) {
                    long g = pSpans.get(i + 1).startUs() - pSpans.get(i).endUs();
                    if (g > 0) gapW += g;
                }
                boolean better = sumP < imp.oldSoftPenaltyP0()
                    || (sumP == imp.oldSoftPenaltyP0() && maxE < imp.oldMaxServiceEndUsH0())
                    || (sumP == imp.oldSoftPenaltyP0() && maxE == imp.oldMaxServiceEndUsH0() && gapW < imp.oldPatientGapUsW0());
                if (!better) return false;
            }
        }
        return true;
    }

    private static LexObjective score(Collection<CandidateOption> vals) {
        var ordered = new ArrayList<>(vals);
        ordered.sort(Comparator.comparingLong(CandidateOption::startUs).thenComparing(CandidateOption::taskId));
        var days = new HashSet<LocalDate>();
        int p = 0;
        long minS = Long.MAX_VALUE, maxE = Long.MIN_VALUE;
        for (CandidateOption o : ordered) {
            days.add(o.serviceStartDay());
            p += o.softPenalty();
            minS = Math.min(minS, o.startUs());
            maxE = Math.max(maxE, o.endUs());
        }
        long idle = 0L;
        for (int i = 0; i + 1 < ordered.size(); i++) {
            if (ordered.get(i).serviceEndDay().equals(ordered.get(i + 1).serviceStartDay())) {
                long g = ordered.get(i + 1).startUs() - ordered.get(i).endUs();
                if (g > 0) idle += g;
            }
        }
        return new LexObjective(days.size(), p, idle, maxE - minS);
    }

    private static String ckey(Map<String, CandidateOption> chosen) {
        var sorted = new TreeMap<>(chosen);
        var sb = new StringBuilder();
        for (var e : sorted.entrySet()) sb.append(e.getKey()).append('=').append(e.getValue().choiceId()).append(';');
        return sb.toString();
    }
}
