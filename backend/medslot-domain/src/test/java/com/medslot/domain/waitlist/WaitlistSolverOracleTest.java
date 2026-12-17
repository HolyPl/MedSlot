package com.medslot.domain.waitlist;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.scheduling.AppointmentChangeDiff.BucketKey;
import com.medslot.domain.scheduling.CpSatWireProtocol;
import com.medslot.domain.scheduling.CpSatWireProtocol.WireRequest;
import com.medslot.domain.scheduling.FiniteOrderModel.*;
import com.medslot.domain.scheduling.IndependentScheduleVerifier;
import com.medslot.domain.scheduling.JointQuantityScheduler;
import com.medslot.domain.waitlist.WaitlistMatching.ReleaseOpportunity;
import com.medslot.domain.waitlist.WaitlistMatching.WatermarkedBatch;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * D-M05-02 r2 §8.5 #2 Independent small-domain Cartesian brute-force oracle (seed=50502, >=1000 cases)
 * verifying production JointQuantityScheduler with native release-touch witness (unit + joint quantity buckets)
 * and strict EARLIER / BETTER improvement constraints, plus rank-#6+ witness, quantity-only release,
 * microsecond witness window, watermarked batch algebra, and CpSatWireProtocol round-trip.
 */
public class WaitlistSolverOracleTest {
    public static final long SEED_50502 = 50502L;
    private static final LocalDate DAY1 = LocalDate.of(2026, 12, 20);
    private static final LocalDate DAY2 = LocalDate.of(2026, 12, 21);

    /** Generates deterministic small-domain Waitlist OrderProblem for seed=50502 (shared by Java & Linux CP-SAT tests). */
    public static OrderProblem generateCase(Random rng, int idx) {
        int n = 2 + rng.nextInt(2); // 2 or 3 tasks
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
            int m = 2 + rng.nextInt(3); // 2..4 options per task
            var opts = new ArrayList<CandidateOption>(m);
            long minOptStart = Long.MAX_VALUE;
            long maxOptStart = Long.MIN_VALUE;
            for (int c = 0; c < m; c++) {
                String cid = tid + "_c" + c;
                boolean day2 = rng.nextInt(4) == 0;
                LocalDate day = day2 ? DAY2 : DAY1;
                long baseUs = day2 ? 86_400_000_000L : 0L;
                long startUs = baseUs + (rng.nextInt(12) * 1_800_000_000L); // 30-min slots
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
                maxOptStart = Math.max(maxOptStart, startUs);
            }
            tasks.add(new TaskSpec(tid, opts));
            oldStarts.put(tid, minOptStart + (rng.nextInt(3) * 1_800_000_000L));
        }

        var edges = new ArrayList<DagEdge>();
        if (rng.nextBoolean()) {
            edges.add(new DagEdge("t0", "t1", rng.nextInt(2) * 1_800_000_000L));
        }
        boolean strictSameDay = rng.nextInt(3) == 0;

        var relBuckets = new LinkedHashMap<String, Long>();
        if (rng.nextBoolean()) {
            relBuckets.put(buckets[0], 1L + rng.nextInt(3));
        }
        if (rng.nextInt(3) == 0) {
            relBuckets.put(buckets[1], 1L + rng.nextInt(3));
        }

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

    /** Completely independent Cartesian brute-force oracle (never calls JointQuantityScheduler or IndependentScheduleVerifier). */
    public record OracleResult(boolean feasible, LexObjective bestObjective, Set<String> optimalKeys, int totalFeasible) {}

    public static OracleResult bruteForceOracle(OrderProblem p) {
        int n = p.tasks().size();
        int[] idx = new int[n];
        for (TaskSpec t : p.tasks()) {
            if (t.options().isEmpty()) return new OracleResult(false, null, Set.of(), 0);
        }
        LexObjective bestObj = null;
        var optKeys = new LinkedHashSet<String>();
        int feasibleCount = 0;

        while (true) {
            var chosen = new LinkedHashMap<String, CandidateOption>();
            for (int i = 0; i < n; i++) {
                TaskSpec t = p.tasks().get(i);
                chosen.put(t.taskId(), t.options().get(idx[i]));
            }
            if (isIndependentlyValid(p, chosen)) {
                feasibleCount++;
                LexObjective obj = computeIndependentObjective(chosen.values());
                String key = canonicalKey(chosen);
                if (bestObj == null || obj.compareTo(bestObj) < 0) {
                    bestObj = obj;
                    optKeys.clear();
                    optKeys.add(key);
                } else if (obj.compareTo(bestObj) == 0) {
                    optKeys.add(key);
                }
            }
            // Increment odometer
            int pos = n - 1;
            while (pos >= 0) {
                idx[pos]++;
                if (idx[pos] < p.tasks().get(pos).options().size()) break;
                idx[pos] = 0;
                pos--;
            }
            if (pos < 0) break;
        }
        return new OracleResult(feasibleCount > 0, bestObj, Set.copyOf(optKeys), feasibleCount);
    }

    private static boolean isIndependentlyValid(OrderProblem p, Map<String, CandidateOption> chosen) {
        var list = new ArrayList<>(chosen.values());
        for (CandidateOption o : list) {
            if (o.startUs() < p.hardWindowStartUs() || o.endUs() > p.hardWindowEndUs()) return false;
        }
        for (DagEdge e : p.edges()) {
            CandidateOption f = chosen.get(e.fromTaskId());
            CandidateOption t = chosen.get(e.toTaskId());
            if (f.endUs() + e.minGapUs() > t.startUs()) return false;
        }
        if (p.strictSameDay()) {
            LocalDate d0 = list.getFirst().serviceStartDay();
            for (CandidateOption o : list) if (!d0.equals(o.serviceStartDay())) return false;
        }
        for (int i = 0; i < list.size(); i++) {
            for (int j = i + 1; j < list.size(); j++) {
                CandidateOption a = list.get(i), b = list.get(j);
                if (a.patientSpan().startUs() < b.patientSpan().endUs()
                    && b.patientSpan().startUs() < a.patientSpan().endUs()) return false;
                for (var ue : a.unitSpans().entrySet()) {
                    IntervalMicros bs = b.unitSpans().get(ue.getKey());
                    if (bs != null && ue.getValue().startUs() < bs.endUs() && bs.startUs() < ue.getValue().endUs()) {
                        return false;
                    }
                }
            }
        }
        var used = new HashMap<String, Long>();
        for (CandidateOption o : list) {
            for (var q : o.quantityDemands().entrySet()) used.merge(q.getKey(), q.getValue(), Long::sum);
        }
        for (var e : used.entrySet()) {
            Long bal = p.quantityBalances().get(e.getKey());
            if (bal == null || e.getValue() > bal) return false;
        }
        WaitlistSolveSpec ws = p.waitlistSpec();
        if (ws != null) {
            boolean touched = false;
            for (CandidateOption o : list) {
                if (ws.witnessChoiceIds().contains(o.choiceId())) { touched = true; break; }
            }
            if (!touched) {
                for (var be : ws.releaseBucketThresholds().entrySet()) {
                    if (used.getOrDefault(be.getKey(), 0L) >= be.getValue()) { touched = true; break; }
                }
            }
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

    private static LexObjective computeIndependentObjective(Collection<CandidateOption> vals) {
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

    private static String canonicalKey(Map<String, CandidateOption> chosen) {
        var sorted = new TreeMap<>(chosen);
        var sb = new StringBuilder();
        for (var e : sorted.entrySet()) sb.append(e.getKey()).append('=').append(e.getValue().choiceId()).append(';');
        return sb.toString();
    }

    @Test
    void oracle1000CasesSeed50502ProductionJavaMatchesIndependentBruteForce() {
        var rng = new Random(SEED_50502);
        int total = 1000;
        int feasible = 0, infeasible = 0, earlierCases = 0, betterCases = 0, newTouchCases = 0;
        int mismatches = 0;

        for (int i = 0; i < total; i++) {
            OrderProblem p = generateCase(rng, i);
            OracleResult oracle = bruteForceOracle(p);
            SolveReport dfs = JointQuantityScheduler.solveDfs(p, 5, 200_000L, 5000L);

            if (i % 3 == 0) newTouchCases++;
            else if (i % 3 == 1) earlierCases++;
            else betterCases++;

            if (oracle.feasible()) {
                feasible++;
                if (dfs.status() != SolveStatus.FEASIBLE || dfs.solutions().isEmpty()) {
                    mismatches++;
                    fail("Case " + i + ": oracle feasible (" + oracle.totalFeasible() + ") but DFS returned " + dfs.status());
                }
                ScheduleWitness best = dfs.solutions().getFirst();
                assertEquals(oracle.bestObjective(), best.objective(), "Case " + i + " objective mismatch");
                assertTrue(oracle.optimalKeys().contains(best.canonicalKey()),
                    "Case " + i + " witness key not in optimal set");
            } else {
                infeasible++;
                assertEquals(SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN, dfs.status(),
                    "Case " + i + ": oracle infeasible but DFS returned " + dfs.status());
                assertTrue(dfs.domainExhausted(), "Case " + i + " must prove exhaustion");
            }
        }
        System.out.printf("D05_02_JAVA_ORACLE_1000: seed=%d checked=%d feasible=%d infeasible=%d new=%d earlier=%d better=%d mismatch=%d%n",
            SEED_50502, total, feasible, infeasible, newTouchCases, earlierCases, betterCases, mismatches);
        assertEquals(0, mismatches);
        assertTrue(feasible > 150 && infeasible > 150, "Expected balanced feasible/infeasible mix");
    }

    @Test
    void counterexamples_rank6PlusWitnessAndJointQuantityOnlyReleaseAndWireRoundTrip() throws IOException {
        // Counterexample 1 (§8.1): Top-8 earlier options do NOT touch release; only option #9 (rank #9) touches R!
        var opts = new ArrayList<CandidateOption>();
        for (int k = 0; k < 10; k++) {
            long s = k * 3_600_000_000L; // 0h, 1h, ..., 9h (offset > 1 hour!)
            opts.add(new CandidateOption("c" + k, "t0", s, 1_800_000_000L, DAY1, DAY1,
                new IntervalMicros(s, s + 1_800_000_000L),
                Map.of("u1", new IntervalMicros(s, s + 1_800_000_000L)), Map.of(), 0));
        }
        var pRank9 = new OrderProblem("rank9-witness", List.of(new TaskSpec("t0", opts)), List.of(),
            Map.of(), false, 0L, 50_000_000_000L,
            new WaitlistSolveSpec(Set.of("c8"), Map.of(), null));
        SolveReport rRank9 = JointQuantityScheduler.solveDfs(pRank9, 3, 10_000L, 2000L);
        assertEquals(SolveStatus.FEASIBLE, rRank9.status());
        assertEquals("c8", rRank9.solutions().getFirst().chosenByTask().get("t0").choiceId());

        // Counterexample 2 (§8.1): Joint quantity-only release (no unit witness at all; t0 + t1 together reach threshold 3 > old 2)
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
        var pQtyOnly = new OrderProblem("qty-only-joint", List.of(t0, t1), List.of(),
            Map.of("STOCK:dye", 3L), false, 0L, 20_000_000_000L,
            new WaitlistSolveSpec(Set.of(), Map.of("STOCK:dye", 3L), null));
        SolveReport rQty = JointQuantityScheduler.solveDfs(pQtyOnly, 3, 10_000L, 2000L);
        assertEquals(SolveStatus.FEASIBLE, rQty.status());
        assertEquals("t0_q2", rQty.solutions().getFirst().chosenByTask().get("t0").choiceId());
        assertTrue(IndependentScheduleVerifier.verify(pQtyOnly, rQty.solutions().getFirst().chosenByTask()).valid());

        // Counterexample 3: Wire protocol round-trip preserves waitlistSpec (witness + bucket + BETTER)
        var impBetter = ImprovementSpec.better(5, 10_000_000_000L, 5_000_000_000L,
            8_000_000_000L, List.of(new IntervalMicros(6_000_000_000L, 8_000_000_000L)));
        var pWire = new OrderProblem("wire-wl", List.of(t0, t1), List.of(), Map.of("STOCK:dye", 3L),
            false, 0L, 20_000_000_000L, new WaitlistSolveSpec(Set.of("t0_q2"), Map.of("STOCK:dye", 3L), impBetter));
        byte[] encoded = CpSatWireProtocol.encodeRequest(new WireRequest("req-1", pWire, 3, 2000L));
        WireRequest decoded = CpSatWireProtocol.decodeRequest(encoded);
        assertEquals(pWire.waitlistSpec(), decoded.problem().waitlistSpec());

        // Counterexample 4: Exact microsecond witnessStartWindow (§8.2) & WatermarkedBatch visibility (§8.5)
        Instant t10 = Instant.parse("2026-12-20T10:00:00Z");
        Instant t11 = Instant.parse("2026-12-20T11:00:00Z");
        // Unit offset [t - 300s, t + 1800s): alpha = -300s, beta = +1800s
        var win = WaitlistMatching.witnessStartWindow(new TimeInterval(t10, t11), -300_000_000L, 1_800_000_000L).orElseThrow();
        assertEquals(t10.minusSeconds(1800).plusNanos(1000L), win.start());
        assertEquals(t11.plusSeconds(300), win.end());

        UUID u1 = UUID.randomUUID();
        BucketKey bk = new BucketKey("STOCK", UUID.randomUUID());
        var b1 = new WatermarkedBatch(10L, new ReleaseOpportunity(Map.of(u1, List.of(new TimeInterval(t10, t11))), Map.of(bk, 2L)));
        var b2 = new WatermarkedBatch(20L, new ReleaseOpportunity(Map.of(), Map.of(bk, 3L)));
        // Entry with seq=15 can ONLY see b2 (watermark 20), NOT b1 (watermark 10)
        ReleaseOpportunity vis15 = WaitlistMatching.visibleOpportunityForSeq(List.of(b1, b2), 15L);
        assertTrue(vis15.unitSpans().isEmpty());
        assertEquals(3L, vis15.quantities().get(bk));
        // Entry with seq=5 sees both b1 and b2 (total qty 5); consuming 3 consumes b1's 2 first then 1 from b2!
        var rem = WaitlistMatching.remainderBatchesAfterAccept(List.of(b1, b2), 5L,
            Map.of(u1, List.of(new TimeInterval(t10, t10.plusSeconds(1800)))), Map.of(),
            Map.of(bk, 3L), Map.of(), 25L);
        assertEquals(2, rem.size());
        assertEquals(10L, rem.get(0).watermark());
        assertNull(rem.get(0).opportunity().quantities().get(bk)); // b1's 2 fully consumed first
        assertEquals(20L, rem.get(1).watermark());
        assertEquals(2L, rem.get(1).opportunity().quantities().get(bk)); // b2 has 3 - 1 = 2 left
    }
}
