package com.medslot.domain.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.scheduling.FiniteOrderModel.*;
import com.medslot.domain.scheduling.JointQuantityScheduler;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * D-M08-04 r3 §16.1: True Independent Small-Domain Oracle vs Production JointQuantityScheduler.solveDfs.
 *
 * <p>Feeds the EXACT SAME raw small-domain problem (seed=808042, 1,000 trials, 1..4 items, <=5 candidates/item,
 * <=625 combinations, optional fixed item, 2 branches, DAG edges, resource exclusivity, joint stock & quota balances,
 * strictSameDay) into two completely independent pipelines:
 * <ol>
 *   <li>Independent raw Cartesian enumerator computing exact {@link LexObjective}(distinctDays, softPenalty,
 *       sameDayIdleUs, makespanUs) directly from raw candidate attributes without pre-filtering.</li>
 *   <li>Production {@link OrderProblem} + {@link JointQuantityScheduler#solveDfs(OrderProblem, int, long, long)}.</li>
 * </ol>
 * Every returned production solution is independently re-verified from raw inputs; {@code exactOptMatches} is ONLY
 * incremented when truth is non-empty, the actual solution passes all raw hard predicates, AND its independently
 * recomputed {@link LexObjective} equals {@code min(truth)}.
 *
 * <p>Also executes 4 negative controls through the EXACT SAME {@link #scoreTrial} scorer, proving both illegal
 * same/better-objective candidates AND feasible suboptimal candidates are deterministically caught.
 */
class AgentChangeProductionOracleTest {

    private static final long TICK_US = 1_800_000_000L; // 30 minutes in microseconds
    private static final LocalDate BASE_DAY = LocalDate.of(2030, 7, 1);

    private record RawSlot(
        String choiceId, int taskIdx, int startTick, int durTicks, int equipId, int dayIdx,
        long stockNeed, long quotaNeed, int softPenalty
    ) {
        long startUs() { return startTick * TICK_US; }
        long durUs() { return durTicks * TICK_US; }
        long endUs() { return (startTick + durTicks) * TICK_US; }
        LocalDate day() { return BASE_DAY.plusDays(dayIdx); }
    }

    private record RawDagEdge(int from, int to, int minGapTicks) {}
    private record RawBranch(int branchId, Set<Integer> allowedDays, Set<Integer> allowedEquips) {}

    private record RawInstance(
        int trialId, int nItems, int fixedCount,
        List<List<RawSlot>> rawDomains,
        List<RawDagEdge> edges,
        List<RawBranch> branches,
        boolean strictSameDay,
        long stockBal, long quotaBal
    ) {}

    enum ScoreVerdict {
        EXACT_OPT_MATCH,
        CORRECT_INFEASIBLE,
        ILLEGAL_SOLUTION,
        SUBOPTIMAL_SOLUTION,
        FALSE_INFEASIBLE,
        UNKNOWN_OR_TIMEOUT
    }

    private record ScoredOutcome(ScoreVerdict verdict, String detail, LexObjective truthMin, LexObjective actualRecomputed) {}

    @Test
    void oracle1000ProductionDfs_seed808042_exactLexObjectiveZeroDivergence() {
        Random rnd = new Random(808042L);
        int sentToProd = 0;
        int truthFeasible = 0, truthInfeasible = 0;
        int exactOptMatches = 0, correctInfeasible = 0;
        int illegalCount = 0, suboptimalCount = 0, falseInfeasibleCount = 0, unknownCount = 0;
        int topKSeqMatched = 0;

        for (int trial = 0; trial < 1000; trial++) {
            RawInstance inst = generateRawInstance(rnd, trial);
            sentToProd++;

            // Pipeline A: Independent raw Cartesian truth enumerator (NO pre-filtering!)
            List<LexObjective> truthObjs = enumerateRawTruthObjectives(inst);
            if (!truthObjs.isEmpty()) truthFeasible++; else truthInfeasible++;

            // Pipeline B: Production OrderProblem + JointQuantityScheduler.solveDfs (per branch, deduplicated)
            ProdResult prod = solveWithProductionDfs(inst, 3);

            // Independent Scorer comparing raw truth vs independently recomputed actual solutions
            ScoredOutcome scored = scoreTrial(inst, truthObjs, prod);
            switch (scored.verdict()) {
                case EXACT_OPT_MATCH -> {
                    exactOptMatches++;
                    // Also check deduplicated Top-K objective sequence prefix against truth sorted distinct objectives
                    List<LexObjective> truthDistinct = truthObjs.stream().distinct().toList();
                    List<LexObjective> actualRecomputedSeq = prod.solutions().stream()
                        .map(sol -> recomputeLexObjectiveFromRaw(inst, sol))
                        .distinct().toList();
                    int kCheck = Math.min(3, Math.min(truthDistinct.size(), actualRecomputedSeq.size()));
                    boolean seqEq = true;
                    for (int k = 0; k < kCheck; k++) {
                        if (!truthDistinct.get(k).equals(actualRecomputedSeq.get(k))) { seqEq = false; break; }
                    }
                    assertTrue(seqEq, "Trial " + trial + " Top-K objective sequence mismatch: truth=" + truthDistinct + " actual=" + actualRecomputedSeq);
                    topKSeqMatched++;
                }
                case CORRECT_INFEASIBLE -> correctInfeasible++;
                case ILLEGAL_SOLUTION -> illegalCount++;
                case SUBOPTIMAL_SOLUTION -> suboptimalCount++;
                case FALSE_INFEASIBLE -> falseInfeasibleCount++;
                case UNKNOWN_OR_TIMEOUT -> unknownCount++;
            }
        }

        assertEquals(1000, sentToProd);
        assertEquals(truthFeasible, exactOptMatches, "Every truth-feasible instance must match exact production LexObjective");
        assertEquals(truthInfeasible, correctInfeasible, "Every truth-infeasible instance must be proven infeasible by production DFS");
        assertEquals(0, illegalCount);
        assertEquals(0, suboptimalCount);
        assertEquals(0, falseInfeasibleCount);
        assertEquals(0, unknownCount);
        assertEquals(1000, exactOptMatches + correctInfeasible);
        System.out.printf(
            "D08_04_R3_PROD_DFS_ORACLE_PASS: seed=808042 sent=%d feasible=%d infeasible=%d exactOpt=%d correctInfeasible=%d topKSeqMatched=%d illegal=%d suboptimal=%d falseInf=%d unknown=%d%n",
            sentToProd, truthFeasible, truthInfeasible, exactOptMatches, correctInfeasible, topKSeqMatched,
            illegalCount, suboptimalCount, falseInfeasibleCount, unknownCount);
    }

    @Test
    void negativeControls_sameScorerCatchesIllegalSameObjAndFeasibleSuboptimalAndSpliceAndOverdraw() {
        // Construct a clean 2-item instance with 2 feasible solutions (opt penalty=0, subopt penalty=5)
        // plus an illegal dropped-equipment solution with penalty=0 (same/better objective!).
        RawSlot t0Good = new RawSlot("t0-good", 0, 2, 2, 1, 0, 1, 1, 0);
        RawSlot t0Sub = new RawSlot("t0-sub", 0, 2, 2, 1, 0, 1, 1, 5);
        RawSlot t0BadEq = new RawSlot("t0-badeq", 0, 2, 2, 2, 0, 1, 1, 0); // equip=2 illegal on day=0 branch0!
        RawSlot t1Good = new RawSlot("t1-good", 1, 5, 2, 1, 0, 1, 1, 0);
        RawSlot t1Day1Eq2 = new RawSlot("t1-d1e2", 1, 26, 2, 2, 1, 1, 1, 0); // branch1 slot -> splice with t0Good!
        RawSlot t1DagViol = new RawSlot("t1-dag", 1, 4, 2, 1, 0, 1, 1, 0);   // gap=0 < minGap=1!

        RawInstance inst = new RawInstance(
            9999, 2, 0,
            List.of(List.of(t0Good, t0Sub, t0BadEq), List.of(t1Good, t1Day1Eq2, t1DagViol)),
            List.of(new RawDagEdge(0, 1, 1)),
            List.of(new RawBranch(0, Set.of(0), Set.of(1)), new RawBranch(1, Set.of(1), Set.of(2))),
            false, 2L, 2L);

        List<LexObjective> truth = enumerateRawTruthObjectives(inst);
        assertEquals(2, truth.size(), "Instance must have exactly 2 feasible solutions (opt + subopt)");

        // Control 0: Production DFS itself -> EXACT_OPT_MATCH
        ScoredOutcome baseScore = scoreTrial(inst, truth, solveWithProductionDfs(inst, 3));
        assertEquals(ScoreVerdict.EXACT_OPT_MATCH, baseScore.verdict());

        // NegControl-1: Illegal solution with SAME optimal objective (dropped equipment constraint) -> ILLEGAL_SOLUTION!
        ProdResult neg1 = new ProdResult(List.of(List.of(t0BadEq, t1Good)), true, false);
        assertEquals(ScoreVerdict.ILLEGAL_SOLUTION, scoreTrial(inst, truth, neg1).verdict(),
            "Scorer MUST catch illegal dropped-equipment candidate even when its objective equals optimal!");

        // NegControl-2: 100% FEASIBLE but strictly SUBOPTIMAL solution -> SUBOPTIMAL_SOLUTION!
        ProdResult neg2 = new ProdResult(List.of(List.of(t0Sub, t1Good)), true, false);
        assertEquals(ScoreVerdict.SUBOPTIMAL_SOLUTION, scoreTrial(inst, truth, neg2).verdict(),
            "Scorer MUST catch feasible suboptimal candidate!");

        // NegControl-3: Cross-branch splice (day0/eq1 + day1/eq2) -> ILLEGAL_SOLUTION!
        ProdResult neg3 = new ProdResult(List.of(List.of(t0Good, t1Day1Eq2)), true, false);
        assertEquals(ScoreVerdict.ILLEGAL_SOLUTION, scoreTrial(inst, truth, neg3).verdict(),
            "Scorer MUST catch cross-branch splice!");

        // NegControl-4: DAG minGap violation -> ILLEGAL_SOLUTION!
        ProdResult neg4 = new ProdResult(List.of(List.of(t0Good, t1DagViol)), true, false);
        assertEquals(ScoreVerdict.ILLEGAL_SOLUTION, scoreTrial(inst, truth, neg4).verdict(),
            "Scorer MUST catch DAG minGap violation!");

        // NegControl-5: False infeasible on feasible instance -> FALSE_INFEASIBLE!
        ProdResult neg5 = new ProdResult(List.of(), true, false);
        assertEquals(ScoreVerdict.FALSE_INFEASIBLE, scoreTrial(inst, truth, neg5).verdict(),
            "Scorer MUST catch false infeasible!");

        System.out.println("D08_04_R3_PROD_ORACLE_NEG_CONTROLS_5_PASS: illegalSameObj=CAUGHT feasibleSuboptimal=CAUGHT crossBranch=CAUGHT dagViol=CAUGHT falseInf=CAUGHT");
    }

    // =========================================================================
    // Pipeline A: Independent Raw Cartesian Enumerator
    // =========================================================================

    private static List<LexObjective> enumerateRawTruthObjectives(RawInstance inst) {
        List<LexObjective> objs = new ArrayList<>();
        RawSlot[] cur = new RawSlot[inst.nItems()];
        dfsRawEnum(inst, 0, cur, objs);
        Collections.sort(objs);
        return objs;
    }

    private static void dfsRawEnum(RawInstance inst, int idx, RawSlot[] cur, List<LexObjective> out) {
        if (idx == inst.nItems()) {
            List<RawSlot> combo = Arrays.asList(cur);
            if (isRawComboFeasible(inst, combo)) {
                out.add(recomputeLexObjectiveFromRaw(inst, combo));
            }
            return;
        }
        for (RawSlot s : inst.rawDomains().get(idx)) {
            cur[idx] = s;
            dfsRawEnum(inst, idx + 1, cur, out);
        }
    }

    private static boolean isRawComboFeasible(RawInstance inst, List<RawSlot> combo) {
        if (combo == null || combo.size() != inst.nItems()) return false;
        // 1. Verify each chosen slot actually exists in its raw domain
        for (int i = 0; i < inst.nItems(); i++) {
            if (!inst.rawDomains().get(i).contains(combo.get(i))) return false;
        }
        // 2. Patient non-overlap & unit (equipment) non-overlap across ALL items (fixed + moved)
        for (int i = 0; i < inst.nItems(); i++) {
            RawSlot a = combo.get(i);
            for (int j = i + 1; j < inst.nItems(); j++) {
                RawSlot b = combo.get(j);
                boolean overlap = a.startUs() < b.endUs() && b.startUs() < a.endUs();
                if (overlap) return false; // Patient overlap (and also prevents same-equip overlap)
            }
        }
        // 3. DAG prerequisite edges + minGap
        for (RawDagEdge e : inst.edges()) {
            RawSlot f = combo.get(e.from());
            RawSlot t = combo.get(e.to());
            if (f.endUs() + e.minGapTicks() * TICK_US > t.startUs()) return false;
        }
        // 4. strictSameDay check across all items
        if (inst.strictSameDay()) {
            int firstDay = combo.get(0).dayIdx();
            for (RawSlot s : combo) {
                if (s.dayIdx() != firstDay) return false;
            }
        }
        // 5. Single-branch satisfaction for ALL moved items (never splice across branches!)
        boolean branchOk = false;
        for (RawBranch b : inst.branches()) {
            boolean ok = true;
            for (int i = inst.fixedCount(); i < inst.nItems(); i++) {
                RawSlot s = combo.get(i);
                if (!b.allowedDays().contains(s.dayIdx()) || !b.allowedEquips().contains(s.equipId())) {
                    ok = false;
                    break;
                }
            }
            if (ok) { branchOk = true; break; }
        }
        if (!branchOk) return false;
        // 6. Joint stock & quota balances across all items
        long totalStock = 0, totalQuota = 0;
        for (RawSlot s : combo) {
            totalStock += s.stockNeed();
            totalQuota += s.quotaNeed();
        }
        return totalStock <= inst.stockBal() && totalQuota <= inst.quotaBal();
    }

    private static LexObjective recomputeLexObjectiveFromRaw(RawInstance inst, List<RawSlot> combo) {
        Set<Integer> days = new HashSet<>();
        int penalty = 0;
        long minStart = Long.MAX_VALUE, maxEnd = Long.MIN_VALUE;
        List<RawSlot> ordered = new ArrayList<>(combo);
        ordered.sort(Comparator.comparingLong(RawSlot::startUs).thenComparingInt(RawSlot::taskIdx));
        for (RawSlot s : ordered) {
            days.add(s.dayIdx());
            penalty += s.softPenalty();
            if (s.startUs() < minStart) minStart = s.startUs();
            if (s.endUs() > maxEnd) maxEnd = s.endUs();
        }
        long sameDayIdle = 0;
        for (int i = 0; i + 1 < ordered.size(); i++) {
            RawSlot cur = ordered.get(i), nxt = ordered.get(i + 1);
            if (cur.dayIdx() == nxt.dayIdx()) {
                long gap = nxt.startUs() - cur.endUs();
                if (gap > 0) sameDayIdle += gap;
            }
        }
        return new LexObjective(days.size(), penalty, sameDayIdle, maxEnd - minStart);
    }

    // =========================================================================
    // Pipeline B: Production OrderProblem + JointQuantityScheduler.solveDfs
    // =========================================================================

    private record ProdResult(List<List<RawSlot>> solutions, boolean exhausted, boolean unknownOrTimeout) {}

    private static ProdResult solveWithProductionDfs(RawInstance inst, int topK) {
        Map<String, RawSlot> slotByChoiceId = new HashMap<>();
        for (var dom : inst.rawDomains()) {
            for (var s : dom) slotByChoiceId.put(s.choiceId(), s);
        }

        List<DagEdge> edges = new ArrayList<>();
        for (RawDagEdge e : inst.edges()) {
            edges.add(new DagEdge("T" + e.from(), "T" + e.to(), e.minGapTicks() * TICK_US));
        }
        Map<String, Long> balances = Map.of("STOCK", inst.stockBal(), "QUOTA", inst.quotaBal());

        record BranchWitness(List<RawSlot> rawCombo, LexObjective obj, String key) {}
        List<BranchWitness> all = new ArrayList<>();
        boolean allExhausted = true;
        boolean anyUnknown = false;

        for (RawBranch b : inst.branches()) {
            List<TaskSpec> taskSpecs = new ArrayList<>();
            boolean emptyTask = false;
            for (int i = 0; i < inst.nItems(); i++) {
                List<CandidateOption> opts = new ArrayList<>();
                for (RawSlot s : inst.rawDomains().get(i)) {
                    boolean inBranch = (i < inst.fixedCount())
                        || (b.allowedDays().contains(s.dayIdx()) && b.allowedEquips().contains(s.equipId()));
                    if (!inBranch) continue;
                    IntervalMicros span = new IntervalMicros(s.startUs(), s.endUs());
                    opts.add(new CandidateOption(
                        s.choiceId(), "T" + i, s.startUs(), s.durUs(), s.day(), s.day(),
                        span, Map.of("EQ" + s.equipId(), span),
                        Map.of("STOCK", s.stockNeed(), "QUOTA", s.quotaNeed()),
                        s.softPenalty()));
                }
                if (opts.isEmpty()) { emptyTask = true; break; }
                taskSpecs.add(new TaskSpec("T" + i, opts));
            }
            if (emptyTask) continue;

            OrderProblem problem = new OrderProblem(
                "r3-t" + inst.trialId() + "-b" + b.branchId(),
                taskSpecs, edges, balances, inst.strictSameDay(),
                0L, 100L * TICK_US);
            SolveReport rep = JointQuantityScheduler.solveDfs(problem, topK, 200_000L, 5_000L);
            if (!rep.domainExhausted()) allExhausted = false;
            if (rep.status() == SolveStatus.UNKNOWN || rep.status() == SolveStatus.LIMITED) anyUnknown = true;
            for (ScheduleWitness w : rep.solutions()) {
                List<RawSlot> combo = new ArrayList<>(inst.nItems());
                for (int i = 0; i < inst.nItems(); i++) {
                    combo.add(slotByChoiceId.get(w.chosenByTask().get("T" + i).choiceId()));
                }
                all.add(new BranchWitness(combo, w.objective(), w.canonicalKey()));
            }
        }

        all.sort(Comparator.comparing(BranchWitness::obj).thenComparing(BranchWitness::key));
        Map<String, List<RawSlot>> dedup = new LinkedHashMap<>();
        for (var bw : all) {
            dedup.putIfAbsent(bw.key(), bw.rawCombo());
            if (dedup.size() >= topK) break;
        }
        return new ProdResult(List.copyOf(dedup.values()), allExhausted, anyUnknown);
    }

    // =========================================================================
    // Unified Independent Scorer (used for BOTH 1,000 trials AND negative controls)
    // =========================================================================

    private static ScoredOutcome scoreTrial(RawInstance inst, List<LexObjective> truthObjs, ProdResult prod) {
        if (prod.unknownOrTimeout() || !prod.exhausted()) {
            return new ScoredOutcome(ScoreVerdict.UNKNOWN_OR_TIMEOUT, "solver did not exhaust domain", null, null);
        }
        if (truthObjs.isEmpty()) {
            if (prod.solutions().isEmpty()) {
                return new ScoredOutcome(ScoreVerdict.CORRECT_INFEASIBLE, "proven infeasible", null, null);
            }
            return new ScoredOutcome(ScoreVerdict.ILLEGAL_SOLUTION, "solver returned solution on infeasible instance", null, null);
        }
        LexObjective truthMin = truthObjs.getFirst();
        if (prod.solutions().isEmpty()) {
            return new ScoredOutcome(ScoreVerdict.FALSE_INFEASIBLE, "missed feasible truthMin=" + truthMin, truthMin, null);
        }
        // Re-verify EVERY returned solution from raw inputs!
        LexObjective bestActual = null;
        for (List<RawSlot> sol : prod.solutions()) {
            if (!isRawComboFeasible(inst, sol)) {
                return new ScoredOutcome(ScoreVerdict.ILLEGAL_SOLUTION, "returned solution violated raw hard constraint", truthMin, null);
            }
            LexObjective obj = recomputeLexObjectiveFromRaw(inst, sol);
            if (bestActual == null || obj.compareTo(bestActual) < 0) bestActual = obj;
        }
        if (!bestActual.equals(truthMin)) {
            return new ScoredOutcome(ScoreVerdict.SUBOPTIMAL_SOLUTION,
                "actual=" + bestActual + " != truthMin=" + truthMin, truthMin, bestActual);
        }
        return new ScoredOutcome(ScoreVerdict.EXACT_OPT_MATCH, "exact LexObjective match", truthMin, bestActual);
    }

    private static RawInstance generateRawInstance(Random rnd, int trial) {
        int nItems = 1 + rnd.nextInt(4); // 1..4 items
        int fixedCount = (nItems >= 2 && rnd.nextBoolean()) ? 1 : 0;
        boolean strictSameDay = rnd.nextBoolean();
        List<RawDagEdge> edges = new ArrayList<>();
        for (int i = 0; i < nItems - 1; i++) {
            if (rnd.nextBoolean()) edges.add(new RawDagEdge(i, i + 1, rnd.nextInt(2)));
        }
        List<RawBranch> branches = List.of(
            new RawBranch(0, Set.of(0), Set.of(1)),
            new RawBranch(1, Set.of(1), Set.of(2)));

        List<List<RawSlot>> domains = new ArrayList<>();
        for (int i = 0; i < nItems; i++) {
            if (i < fixedCount) {
                domains.add(List.of(new RawSlot("t" + i + "-fix", i, 1, 2, 1, 0, 1L, 1L, 0)));
            } else {
                int k = 1 + rnd.nextInt(5); // <=5 candidates/item -> <= 625 total combinations
                List<RawSlot> opts = new ArrayList<>();
                for (int c = 0; c < k; c++) {
                    int day = rnd.nextInt(2);
                    int st = day * 24 + 1 + rnd.nextInt(16);
                    int eq = 1 + rnd.nextInt(2);
                    long stk = 1 + rnd.nextInt(3);
                    long qta = 1 + rnd.nextInt(2);
                    int pen = rnd.nextInt(6);
                    opts.add(new RawSlot("t" + i + "-c" + c, i, st, 2, eq, day, stk, qta, pen));
                }
                domains.add(opts);
            }
        }
        long stockBal = nItems + rnd.nextInt(5);
        long quotaBal = nItems + rnd.nextInt(4);
        return new RawInstance(trial, nItems, fixedCount, domains, edges, branches, strictSameDay, stockBal, quotaBal);
    }
}
