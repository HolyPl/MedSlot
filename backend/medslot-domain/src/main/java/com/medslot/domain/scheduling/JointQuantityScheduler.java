package com.medslot.domain.scheduling;

import com.medslot.domain.scheduling.FiniteOrderModel.*;
import java.time.LocalDate;
import java.util.*;

/**
 * Pure Java finite-candidate schedulers with deepened pruning and bounded memory (D-M03-04 §4, D-M03-06 §4):
 * - Single-item exact sort fast path (zero DFS/JNI)
 * - Independent Earliest baseline
 * - Topological MRV Greedy baseline (no backtracking)
 * - Deepened Backtracking DFS:
 *   * Half-open sweep-line BitSet conflict sets (patient, unit, DAG, strictSameDay)
 *   * Dynamic MRV + conflict-degree variable ordering over ready tasks
 *   * Forward checking with LIFO undo stack (exact conflictRemoved / quantityRemoved restoration)
 *   * Admissible lexicographic branch-and-bound (D_lb, P_lb, W_lb=0, H_lb)
 *   * Bounded worst-first Top-K heap + in-heap canonicalKey index (maxHeap <= K)
 */
public final class JointQuantityScheduler {
    public static final long DEFAULT_MAX_DFS_NODES = 200_000L;

    private JointQuantityScheduler() {}

    /** Single-item fast path: filters single-task quantity feasibility, ranks by (D, P, W, H) + canonicalKey, takes top-K. */
    public static SolveReport solveSingleTask(OrderProblem rawProblem, int topK, long deadlineNanos) {
        long t0 = System.nanoTime();
        if (topK < 1) throw new IllegalArgumentException("topK must be >= 1");
        if (rawProblem.tasks().size() != 1) {
            throw new IllegalArgumentException("solveSingleTask requires exactly 1 task");
        }
        TaskSpec task = rawProblem.tasks().getFirst();
        var heap = new TopKHeap(topK);
        long nodes = 0;
        long qtyRemoved = 0;
        for (CandidateOption opt : task.options()) {
            if (System.nanoTime() >= deadlineNanos) {
                var ranked = heap.toSortedList();
                var metrics = new SolveMetrics(nodes, 0, qtyRemoved, 0, heap.maxSize(), ranked.isEmpty() ? 0 : 1);
                return new SolveReport(ranked.isEmpty() ? SolveStatus.UNKNOWN : SolveStatus.FEASIBLE,
                    ranked, false, nodes, System.nanoTime() - t0, "SINGLE_TASK_BUDGET_EXHAUSTED", metrics);
            }
            nodes++;
            boolean qtyOk = true;
            for (var q : opt.quantityDemands().entrySet()) {
                Long bal = rawProblem.quantityBalances().get(q.getKey());
                if (bal == null || q.getValue() > bal) {
                    qtyOk = false;
                    break;
                }
            }
            if (!qtyOk) {
                qtyRemoved++;
                continue;
            }
            Map<String, CandidateOption> chosen = Map.of(task.taskId(), opt);
            var ver = IndependentScheduleVerifier.verify(rawProblem, chosen);
            if (ver.valid()) {
                heap.offer(new ScheduleWitness(chosen, ver.objective()));
            }
        }
        var ranked = heap.toSortedList();
        var metrics = new SolveMetrics(nodes, 0, qtyRemoved, 0, heap.maxSize(), ranked.isEmpty() ? 0 : 1);
        if (!ranked.isEmpty()) {
            return new SolveReport(SolveStatus.FEASIBLE, ranked, true, nodes,
                System.nanoTime() - t0, "SINGLE_TASK_EXACT", metrics);
        }
        return new SolveReport(SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN, List.of(), true, nodes,
            System.nanoTime() - t0, "SINGLE_TASK_INFEASIBLE", metrics);
    }

    /** Independent Earliest: picks earliest option per task independently, then verifies via IndependentScheduleVerifier. */
    public static SolveReport solveEarliest(OrderProblem rawProblem) {
        long t0 = System.nanoTime();
        OrderProblem problem = DagConstraintPropagator.prune(rawProblem);
        var chosen = new LinkedHashMap<String, CandidateOption>();
        for (TaskSpec t : problem.tasks()) {
            if (t.options().isEmpty()) {
                return new SolveReport(SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN, List.of(), false,
                    chosen.size(), System.nanoTime() - t0, "empty domain for " + t.taskId());
            }
            CandidateOption best = t.options().stream()
                .min(Comparator.comparingLong(CandidateOption::startUs).thenComparing(CandidateOption::choiceId))
                .orElseThrow();
            chosen.put(t.taskId(), best);
        }
        var ver = IndependentScheduleVerifier.verify(rawProblem, chosen);
        if (ver.valid()) {
            return new SolveReport(SolveStatus.FEASIBLE, List.of(new ScheduleWitness(chosen, ver.objective())),
                false, chosen.size(), System.nanoTime() - t0, "EARLIEST_FEASIBLE");
        }
        return new SolveReport(SolveStatus.LIMITED, List.of(), false, chosen.size(),
            System.nanoTime() - t0, "EARLIEST_CONFLICT:" + String.join(";", ver.violations()));
    }

    /** Topological MRV Greedy: picks ready task with fewest options (tie: taskId), earliest incrementally feasible option, no backtracking. */
    public static SolveReport solveGreedy(OrderProblem rawProblem) {
        long t0 = System.nanoTime();
        OrderProblem problem = DagConstraintPropagator.prune(rawProblem);
        var taskById = new LinkedHashMap<String, TaskSpec>();
        for (TaskSpec t : problem.tasks()) taskById.put(t.taskId(), t);

        var inDeg = new HashMap<String, Integer>();
        var inEdges = new HashMap<String, List<DagEdge>>();
        var outEdges = new HashMap<String, List<DagEdge>>();
        for (String id : taskById.keySet()) {
            inDeg.put(id, 0);
            inEdges.put(id, new ArrayList<>());
            outEdges.put(id, new ArrayList<>());
        }
        for (DagEdge e : problem.edges()) {
            inDeg.merge(e.toTaskId(), 1, Integer::sum);
            inEdges.get(e.toTaskId()).add(e);
            outEdges.get(e.fromTaskId()).add(e);
        }

        var ready = new PriorityQueue<String>(Comparator
            .comparingInt((String id) -> taskById.get(id).options().size())
            .thenComparing(Comparator.naturalOrder()));
        for (var e : inDeg.entrySet()) {
            if (e.getValue() == 0) ready.add(e.getKey());
        }

        var chosen = new LinkedHashMap<String, CandidateOption>();
        var remBal = new HashMap<String, Long>(problem.quantityBalances());
        long nodes = 0;

        while (!ready.isEmpty()) {
            String tid = ready.poll();
            var opts = new ArrayList<>(taskById.get(tid).options());
            opts.sort(Comparator.comparingInt(CandidateOption::softPenalty)
                .thenComparingLong(CandidateOption::startUs)
                .thenComparing(CandidateOption::choiceId));
            CandidateOption picked = null;
            for (CandidateOption opt : opts) {
                nodes++;
                if (isIncrementallyFeasible(opt, chosen, inEdges.get(tid), remBal, problem.strictSameDay())) {
                    picked = opt;
                    break;
                }
            }
            if (picked == null) {
                return new SolveReport(SolveStatus.LIMITED, List.of(), false, nodes,
                    System.nanoTime() - t0, "GREEDY_DEAD_END:" + tid);
            }
            chosen.put(tid, picked);
            for (var q : picked.quantityDemands().entrySet()) {
                remBal.merge(q.getKey(), -q.getValue(), Long::sum);
            }
            for (DagEdge e : outEdges.get(tid)) {
                if (inDeg.merge(e.toTaskId(), -1, Integer::sum) == 0) ready.add(e.toTaskId());
            }
        }

        var ver = IndependentScheduleVerifier.verify(rawProblem, chosen);
        if (!ver.valid()) {
            return new SolveReport(SolveStatus.UNKNOWN, List.of(), false, nodes,
                System.nanoTime() - t0, "VERIFIER_REJECTED:" + String.join(";", ver.violations()));
        }
        return new SolveReport(SolveStatus.FEASIBLE, List.of(new ScheduleWitness(chosen, ver.objective())),
            false, nodes, System.nanoTime() - t0, "GREEDY_FEASIBLE");
    }

    /**
     * Deepened Exact Backtracking DFS with BitSet conflict propagation, dynamic MRV,
     * admissible lexicographic branch-and-bound, and worst-first bounded Top-K heap.
     */
    public static SolveReport solveDfs(OrderProblem rawProblem, int topK, long maxNodes, long timeoutMillis) {
        long t0 = System.nanoTime();
        long deadline = t0 + Math.multiplyExact(Math.max(0L, timeoutMillis), 1_000_000L);
        return solveDfsWithDeadline(rawProblem, topK, maxNodes, deadline);
    }

    public static SolveReport solveDfsWithDeadline(OrderProblem rawProblem, int topK, long maxNodes, long deadlineNanos) {
        long t0 = System.nanoTime();
        if (topK < 1) throw new IllegalArgumentException("topK must be >= 1");
        if (rawProblem.tasks().isEmpty()) {
            return new SolveReport(SolveStatus.UNKNOWN, List.of(), false, 0,
                System.nanoTime() - t0, "EMPTY_ORDER", SolveMetrics.ZERO);
        }
        if (rawProblem.tasks().size() == 1) {
            return solveSingleTask(rawProblem, topK, deadlineNanos);
        }

        OrderProblem problem = DagConstraintPropagator.prune(rawProblem);
        int n = problem.tasks().size();
        // Sort tasks deterministically by taskId
        var sortedTasks = new ArrayList<TaskSpec>(n);
        for (TaskSpec t : problem.tasks()) {
            if (t.options().isEmpty()) {
                return new SolveReport(SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN, List.of(), true,
                    0, System.nanoTime() - t0, "EMPTY_DOMAIN_AFTER_DAG_PRUNE:" + t.taskId(), SolveMetrics.ZERO);
            }
            var sortedOpts = new ArrayList<>(t.options());
            sortedOpts.sort(Comparator.comparingInt(CandidateOption::softPenalty)
                .thenComparingLong(CandidateOption::startUs)
                .thenComparing(CandidateOption::choiceId));
            sortedTasks.add(new TaskSpec(t.taskId(), sortedOpts));
        }
        sortedTasks.sort(Comparator.comparing(TaskSpec::taskId));

        // Index tasks & flattened options
        var taskIdxById = new HashMap<String, Integer>(n * 2);
        int[] taskStart = new int[n];
        int[] taskSize = new int[n];
        int totalOpts = 0;
        for (int i = 0; i < n; i++) {
            taskIdxById.put(sortedTasks.get(i).taskId(), i);
            taskStart[i] = totalOpts;
            taskSize[i] = sortedTasks.get(i).options().size();
            totalOpts += taskSize[i];
        }
        CandidateOption[] allOpts = new CandidateOption[totalOpts];
        int[] optTask = new int[totalOpts];
        int[] optLocal = new int[totalOpts];
        for (int i = 0; i < n; i++) {
            List<CandidateOption> list = sortedTasks.get(i).options();
            for (int l = 0; l < list.size(); l++) {
                int g = taskStart[i] + l;
                allOpts[g] = list.get(l);
                optTask[g] = i;
                optLocal[g] = l;
            }
        }

        // Index quantity buckets
        var bucketIdxById = new HashMap<String, Integer>();
        long[] remBal = new long[problem.quantityBalances().size()];
        int bSeq = 0;
        for (var e : problem.quantityBalances().entrySet()) {
            bucketIdxById.put(e.getKey(), bSeq);
            remBal[bSeq] = e.getValue();
            bSeq++;
        }
        int[][] optBucketIds = new int[totalOpts][];
        long[][] optBucketDemands = new long[totalOpts][];
        boolean[] optHasMissingBucket = new boolean[totalOpts];
        for (int g = 0; g < totalOpts; g++) {
            var qm = allOpts[g].quantityDemands();
            int sz = qm.size();
            optBucketIds[g] = new int[sz];
            optBucketDemands[g] = new long[sz];
            int k = 0;
            for (var e : qm.entrySet()) {
                Integer bi = bucketIdxById.get(e.getKey());
                if (bi == null) {
                    optHasMissingBucket[g] = true;
                    break;
                }
                optBucketIds[g][k] = bi;
                optBucketDemands[g][k] = e.getValue();
                k++;
            }
        }

        // Build DAG adjacency & initial in-degrees
        int[] remInDeg = new int[n];
        @SuppressWarnings("unchecked")
        List<Integer>[] outAdj = new List[n];
        for (int i = 0; i < n; i++) outAdj[i] = new ArrayList<>();
        for (DagEdge e : problem.edges()) {
            int u = taskIdxById.get(e.fromTaskId());
            int v = taskIdxById.get(e.toTaskId());
            outAdj[u].add(v);
            remInDeg[v]++;
        }

        // Build BitSet conflict matrix using half-open sweep-line (patient + concrete units) + DAG + strictSameDay
        BitSet[] conflicts = buildConflictBitSets(problem, sortedTasks, taskIdxById, taskStart, allOpts, optTask, totalOpts);
        int[] taskConflictDeg = new int[n];
        for (int i = 0; i < n; i++) {
            int deg = 0;
            for (int l = 0; l < taskSize[i]; l++) {
                deg += conflicts[taskStart[i] + l].cardinality();
            }
            taskConflictDeg[i] = deg;
        }

        // Initial live domains (filter single-option impossible quantities and EARLIER hard upper bounds)
        WaitlistSolveSpec ws = problem.waitlistSpec();
        if (ws != null && !ws.hasTouchConstraint()) {
            return new SolveReport(SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN, List.of(), true,
                0, System.nanoTime() - t0, "EMPTY_WAITLIST_TOUCH_WITNESS", SolveMetrics.ZERO);
        }
        ImprovementSpec impSpec = ws == null ? null : ws.improvement();
        BitSet[] live = new BitSet[n];
        long initQtyRemoved = 0;
        for (int i = 0; i < n; i++) {
            String tid = sortedTasks.get(i).taskId();
            Long earlierOldStart = (impSpec != null && impSpec.mode() == ImprovementMode.EARLIER)
                ? impSpec.oldStartUsByTask().get(tid) : null;
            live[i] = new BitSet(taskSize[i]);
            for (int l = 0; l < taskSize[i]; l++) {
                int g = taskStart[i] + l;
                if (optHasMissingBucket[g] || !fitsRemaining(optBucketIds[g], optBucketDemands[g], remBal)) {
                    initQtyRemoved++;
                } else if (earlierOldStart != null && allOpts[g].startUs() > earlierOldStart) {
                    initQtyRemoved++;
                } else {
                    live[i].set(l);
                }
            }
            if (live[i].isEmpty()) {
                var metrics = new SolveMetrics(0, 0, initQtyRemoved, 0, 0, 0);
                return new SolveReport(SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN, List.of(), true,
                    0, System.nanoTime() - t0, "EMPTY_DOMAIN_AFTER_QTY_FILTER:" + tid, metrics);
            }
        }

        // Precompute waitlist witness & improvement pruning tables when waitlistSpec is present
        boolean[] optIsUnitWitness = null;
        long[] relThresholds = null;
        long[][] optRelDemands = null;
        boolean[] optStrictlyEarlier = null;
        if (ws != null) {
            optIsUnitWitness = new boolean[totalOpts];
            for (int g = 0; g < totalOpts; g++) {
                optIsUnitWitness[g] = ws.witnessChoiceIds().contains(allOpts[g].choiceId());
            }
            int rbCount = ws.releaseBucketThresholds().size();
            relThresholds = new long[rbCount];
            String[] rbKeys = new String[rbCount];
            int ri = 0;
            for (var re : ws.releaseBucketThresholds().entrySet()) {
                rbKeys[ri] = re.getKey();
                relThresholds[ri] = re.getValue();
                ri++;
            }
            optRelDemands = new long[totalOpts][rbCount];
            for (int g = 0; g < totalOpts; g++) {
                var qm = allOpts[g].quantityDemands();
                for (int r = 0; r < rbCount; r++) {
                    optRelDemands[g][r] = qm.getOrDefault(rbKeys[r], 0L);
                }
            }
            if (impSpec != null && impSpec.mode() == ImprovementMode.EARLIER) {
                optStrictlyEarlier = new boolean[totalOpts];
                for (int i = 0; i < n; i++) {
                    Long oldS = impSpec.oldStartUsByTask().get(sortedTasks.get(i).taskId());
                    if (oldS != null) {
                        for (int l = 0; l < taskSize[i]; l++) {
                            int g = taskStart[i] + l;
                            if (allOpts[g].startUs() < oldS) optStrictlyEarlier[g] = true;
                        }
                    }
                }
            }
        }

        var state = new DfsState(
            n, rawProblem, sortedTasks, taskStart, taskSize, allOpts, conflicts,
            optBucketIds, optBucketDemands, remBal, remInDeg, outAdj, taskConflictDeg,
            live, new TopKHeap(topK), maxNodes, deadlineNanos, initQtyRemoved,
            ws, optIsUnitWitness, relThresholds, optRelDemands, optStrictlyEarlier
        );
        state.search(0);

        var ranked = state.heap.toSortedList();
        var metrics = new SolveMetrics(
            state.nodes, state.conflictRemoved, state.quantityRemoved,
            state.boundPrunes, state.heap.maxSize(), state.maxDepth);
        if (!ranked.isEmpty()) {
            return new SolveReport(SolveStatus.FEASIBLE, ranked, !state.truncated,
                state.nodes, System.nanoTime() - t0,
                state.truncated ? "FEASIBLE_TRUNCATED" : "FEASIBLE_EXHAUSTED", metrics);
        }
        return new SolveReport(
            state.truncated ? SolveStatus.UNKNOWN : SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN,
            List.of(), !state.truncated, state.nodes, System.nanoTime() - t0,
            state.truncated ? "DFS_BUDGET_EXHAUSTED" : "PROVEN_INFEASIBLE_IN_DOMAIN", metrics);
    }

    /**
     * Builds symmetric pairwise cross-task conflict BitSets via half-open sweep-line (end before start)
     * plus DAG edge and strictSameDay incompatibility.
     */
    static BitSet[] buildConflictBitSets(
        OrderProblem problem, List<TaskSpec> sortedTasks, Map<String, Integer> taskIdxById,
        int[] taskStart, CandidateOption[] allOpts, int[] optTask, int totalOpts
    ) {
        BitSet[] conflicts = new BitSet[totalOpts];
        for (int g = 0; g < totalOpts; g++) conflicts[g] = new BitSet(totalOpts);

        // 1. Patient span half-open sweep-line (END=0 before START=1 at equal timestamp)
        sweepLineConflicts(allOpts, optTask, conflicts, null);

        // 2. Concrete resource unit spans half-open sweep-line grouped by unitId
        var byUnit = new HashMap<String, List<Integer>>();
        for (int g = 0; g < totalOpts; g++) {
            for (String uid : allOpts[g].unitSpans().keySet()) {
                byUnit.computeIfAbsent(uid, k -> new ArrayList<>()).add(g);
            }
        }
        for (var ue : byUnit.entrySet()) {
            if (ue.getValue().size() >= 2) {
                sweepLineConflictsSubset(ue.getKey(), ue.getValue(), allOpts, optTask, conflicts);
            }
        }

        // 3. DAG edge conflicts
        for (DagEdge e : problem.edges()) {
            int u = taskIdxById.get(e.fromTaskId());
            int v = taskIdxById.get(e.toTaskId());
            int uStart = taskStart[u], uEnd = uStart + sortedTasks.get(u).options().size();
            int vStart = taskStart[v], vEnd = vStart + sortedTasks.get(v).options().size();
            for (int gu = uStart; gu < uEnd; gu++) {
                long minVStart = Math.addExact(allOpts[gu].endUs(), e.minGapUs());
                for (int gv = vStart; gv < vEnd; gv++) {
                    if (minVStart > allOpts[gv].startUs()) {
                        conflicts[gu].set(gv);
                        conflicts[gv].set(gu);
                    }
                }
            }
        }

        // 4. strictSameDay conflicts
        if (problem.strictSameDay()) {
            int n = sortedTasks.size();
            for (int i = 0; i < n; i++) {
                int iStart = taskStart[i], iEnd = iStart + sortedTasks.get(i).options().size();
                for (int j = i + 1; j < n; j++) {
                    int jStart = taskStart[j], jEnd = jStart + sortedTasks.get(j).options().size();
                    for (int gi = iStart; gi < iEnd; gi++) {
                        LocalDate di = allOpts[gi].serviceStartDay();
                        for (int gj = jStart; gj < jEnd; gj++) {
                            if (!di.equals(allOpts[gj].serviceStartDay())) {
                                conflicts[gi].set(gj);
                                conflicts[gj].set(gi);
                            }
                        }
                    }
                }
            }
        }
        return conflicts;
    }

    private record SweepEvent(long timeUs, int kind, int optIdx) {} // kind: 0=END, 1=START

    private static void sweepLineConflicts(CandidateOption[] allOpts, int[] optTask, BitSet[] conflicts, String unitId) {
        int m = allOpts.length;
        var events = new ArrayList<SweepEvent>(m * 2);
        for (int g = 0; g < m; g++) {
            IntervalMicros iv = (unitId == null) ? allOpts[g].patientSpan() : allOpts[g].unitSpans().get(unitId);
            if (iv == null) continue;
            events.add(new SweepEvent(iv.endUs(), 0, g));
            events.add(new SweepEvent(iv.startUs(), 1, g));
        }
        runSweep(events, optTask, conflicts);
    }

    private static void sweepLineConflictsSubset(String unitId, List<Integer> indices,
                                                 CandidateOption[] allOpts, int[] optTask, BitSet[] conflicts) {
        var events = new ArrayList<SweepEvent>(indices.size() * 2);
        for (int g : indices) {
            IntervalMicros iv = allOpts[g].unitSpans().get(unitId);
            if (iv == null) continue;
            events.add(new SweepEvent(iv.endUs(), 0, g));
            events.add(new SweepEvent(iv.startUs(), 1, g));
        }
        runSweep(events, optTask, conflicts);
    }

    private static void runSweep(List<SweepEvent> events, int[] optTask, BitSet[] conflicts) {
        events.sort(Comparator.comparingLong(SweepEvent::timeUs).thenComparingInt(SweepEvent::kind));
        var active = new ArrayList<Integer>();
        for (SweepEvent ev : events) {
            if (ev.kind() == 0) {
                active.remove(Integer.valueOf(ev.optIdx()));
            } else {
                int g = ev.optIdx();
                int tg = optTask[g];
                for (int a : active) {
                    if (optTask[a] != tg) {
                        conflicts[g].set(a);
                        conflicts[a].set(g);
                    }
                }
                active.add(g);
            }
        }
    }

    private static boolean fitsRemaining(int[] bucketIds, long[] demands, long[] remBal) {
        for (int k = 0; k < bucketIds.length; k++) {
            if (demands[k] > remBal[bucketIds[k]]) return false;
        }
        return true;
    }

    private static final class DfsState {
        final int n;
        final OrderProblem rawProblem;
        final List<TaskSpec> sortedTasks;
        final int[] taskStart;
        final int[] taskSize;
        final CandidateOption[] allOpts;
        final BitSet[] conflicts;
        final int[][] optBucketIds;
        final long[][] optBucketDemands;
        final long[] remBal;
        final int[] remInDeg;
        final List<Integer>[] outAdj;
        final int[] taskConflictDeg;
        final BitSet[] live;
        final boolean[] assigned;
        final int[] chosenGlobal;
        final TopKHeap heap;
        final long maxNodes;
        final long deadlineNanos;

        // Waitlist witness & improvement pruning state (§8.2, §8.4)
        final WaitlistSolveSpec waitlistSpec;
        final boolean[] optIsUnitWitness;
        final long[] relThresholds;
        final long[][] optRelDemands;
        final long[] curRelDemands;
        final boolean[] optStrictlyEarlier;
        int curUnitWitnessHits = 0;
        int curStrictlyEarlierHits = 0;

        // Incremental objective tracking for admissible lower bound
        final Map<LocalDate, Integer> dayRefCount = new HashMap<>();
        int curSoftPenalty = 0;
        long curMinStart = Long.MAX_VALUE;
        long curMaxEnd = Long.MIN_VALUE;

        // Metrics
        long nodes = 0;
        long conflictRemoved = 0;
        long quantityRemoved;
        long boundPrunes = 0;
        int maxDepth = 0;
        boolean truncated = false;

        DfsState(
            int n, OrderProblem rawProblem, List<TaskSpec> sortedTasks, int[] taskStart, int[] taskSize,
            CandidateOption[] allOpts, BitSet[] conflicts, int[][] optBucketIds, long[][] optBucketDemands,
            long[] remBal, int[] remInDeg, List<Integer>[] outAdj, int[] taskConflictDeg,
            BitSet[] live, TopKHeap heap, long maxNodes, long deadlineNanos, long initQtyRemoved,
            WaitlistSolveSpec waitlistSpec, boolean[] optIsUnitWitness, long[] relThresholds,
            long[][] optRelDemands, boolean[] optStrictlyEarlier
        ) {
            this.n = n;
            this.rawProblem = rawProblem;
            this.sortedTasks = sortedTasks;
            this.taskStart = taskStart;
            this.taskSize = taskSize;
            this.allOpts = allOpts;
            this.conflicts = conflicts;
            this.optBucketIds = optBucketIds;
            this.optBucketDemands = optBucketDemands;
            this.remBal = remBal;
            this.remInDeg = remInDeg;
            this.outAdj = outAdj;
            this.taskConflictDeg = taskConflictDeg;
            this.live = live;
            this.assigned = new boolean[n];
            this.chosenGlobal = new int[n];
            Arrays.fill(this.chosenGlobal, -1);
            this.heap = heap;
            this.maxNodes = maxNodes;
            this.deadlineNanos = deadlineNanos;
            this.quantityRemoved = initQtyRemoved;
            this.waitlistSpec = waitlistSpec;
            this.optIsUnitWitness = optIsUnitWitness;
            this.relThresholds = relThresholds;
            this.optRelDemands = optRelDemands;
            this.curRelDemands = relThresholds == null ? null : new long[relThresholds.length];
            this.optStrictlyEarlier = optStrictlyEarlier;
        }

        void search(int depth) {
            if (truncated) return;
            if (depth > maxDepth) maxDepth = depth;
            if (nodes >= maxNodes || System.nanoTime() >= deadlineNanos) {
                truncated = true;
                return;
            }
            if (depth == n) {
                var chosenMap = new LinkedHashMap<String, CandidateOption>(n * 2);
                for (int i = 0; i < n; i++) {
                    chosenMap.put(sortedTasks.get(i).taskId(), allOpts[chosenGlobal[i]]);
                }
                var ver = IndependentScheduleVerifier.verify(rawProblem, chosenMap);
                if (ver.valid()) {
                    heap.offer(new ScheduleWitness(chosenMap, ver.objective()));
                }
                return;
            }

            // Waitlist admissible pruning: release-touch witness + EARLIER / BETTER feasibility (§8.2, §8.4)
            if (waitlistSpec != null && isWaitlistPrunable()) {
                boundPrunes++;
                return;
            }

            // Admissible lexicographic branch-and-bound when heap is full
            if (heap.isFull() && depth > 0 && isStrictlyWorseThanWorst()) {
                boundPrunes++;
                return;
            }

            // Dynamic MRV over ready (remInDeg == 0) unassigned tasks:
            // smallest live[i].cardinality(), tie: highest conflict degree, tie: smallest task index (taskId asc)
            int bestTask = -1;
            int bestCard = Integer.MAX_VALUE;
            int bestDeg = -1;
            for (int i = 0; i < n; i++) {
                if (!assigned[i] && remInDeg[i] == 0) {
                    int card = live[i].cardinality();
                    if (card == 0) return; // dead-end
                    if (card < bestCard || (card == bestCard && taskConflictDeg[i] > bestDeg)) {
                        bestTask = i;
                        bestCard = card;
                        bestDeg = taskConflictDeg[i];
                    }
                }
            }
            if (bestTask < 0) return;

            // Snapshot current live local indices for bestTask (sorted by softPenalty, startUs, choiceId)
            int[] candidates = new int[bestCard];
            int idx = 0;
            for (int l = live[bestTask].nextSetBit(0); l >= 0; l = live[bestTask].nextSetBit(l + 1)) {
                candidates[idx++] = l;
            }

            assigned[bestTask] = true;
            for (int nxt : outAdj[bestTask]) remInDeg[nxt]--;

            long prevMinStart = curMinStart;
            long prevMaxEnd = curMaxEnd;
            int prevSoft = curSoftPenalty;

            // Per-level undo buffers: only bits actually removed at this decision level
            BitSet[] removedAtLevel = new BitSet[n];

            for (int l : candidates) {
                nodes++;
                if (nodes > maxNodes || System.nanoTime() >= deadlineNanos) {
                    truncated = true;
                    break;
                }
                int g = taskStart[bestTask] + l;
                CandidateOption opt = allOpts[g];

                // Apply quantity deduction
                int[] bIds = optBucketIds[g];
                long[] bDem = optBucketDemands[g];
                for (int k = 0; k < bIds.length; k++) remBal[bIds[k]] -= bDem[k];

                // Apply waitlist witness & improvement counters
                if (waitlistSpec != null) {
                    if (optIsUnitWitness[g]) curUnitWitnessHits++;
                    for (int r = 0; r < curRelDemands.length; r++) curRelDemands[r] += optRelDemands[g][r];
                    if (optStrictlyEarlier != null && optStrictlyEarlier[g]) curStrictlyEarlierHits++;
                }

                // Update incremental objective bounds
                chosenGlobal[bestTask] = g;
                curSoftPenalty = prevSoft + opt.softPenalty();
                curMinStart = Math.min(prevMinStart, opt.startUs());
                curMaxEnd = Math.max(prevMaxEnd, opt.endUs());
                LocalDate day = opt.serviceStartDay();
                dayRefCount.merge(day, 1, Integer::sum);

                // Forward-check all unassigned tasks: conflict BitSet + remaining quantity
                boolean wipeout = false;
                BitSet conf = conflicts[g];
                for (int j = 0; j < n; j++) {
                    if (assigned[j]) continue;
                    BitSet lj = live[j];
                    BitSet rem = null;
                    int jBase = taskStart[j];
                    for (int bit = lj.nextSetBit(0); bit >= 0; bit = lj.nextSetBit(bit + 1)) {
                        int gj = jBase + bit;
                        if (conf.get(gj)) {
                            if (rem == null) rem = new BitSet(taskSize[j]);
                            rem.set(bit);
                            conflictRemoved++;
                        } else if (!fitsRemaining(optBucketIds[gj], optBucketDemands[gj], remBal)) {
                            if (rem == null) rem = new BitSet(taskSize[j]);
                            rem.set(bit);
                            quantityRemoved++;
                        }
                    }
                    if (rem != null) {
                        lj.andNot(rem);
                        removedAtLevel[j] = rem;
                        if (lj.isEmpty()) {
                            wipeout = true;
                            break;
                        }
                    }
                }

                if (!wipeout) {
                    search(depth + 1);
                }

                // Strictly restore in LIFO order: never restore bits removed by ancestors
                for (int j = 0; j < n; j++) {
                    if (removedAtLevel[j] != null) {
                        live[j].or(removedAtLevel[j]);
                        removedAtLevel[j] = null;
                    }
                }
                int dc = dayRefCount.get(day) - 1;
                if (dc == 0) dayRefCount.remove(day); else dayRefCount.put(day, dc);
                curSoftPenalty = prevSoft;
                curMinStart = prevMinStart;
                curMaxEnd = prevMaxEnd;
                chosenGlobal[bestTask] = -1;
                if (waitlistSpec != null) {
                    if (optIsUnitWitness[g]) curUnitWitnessHits--;
                    for (int r = 0; r < curRelDemands.length; r++) curRelDemands[r] -= optRelDemands[g][r];
                    if (optStrictlyEarlier != null && optStrictlyEarlier[g]) curStrictlyEarlierHits--;
                }
                for (int k = 0; k < bIds.length; k++) remBal[bIds[k]] += bDem[k];

                if (truncated) break;
            }

            for (int nxt : outAdj[bestTask]) remInDeg[nxt]++;
            assigned[bestTask] = false;
        }

        private boolean isWaitlistPrunable() {
            // 1. Release-touch reachability check: if unit witness already hit, touch is satisfied.
            boolean touchPossible = curUnitWitnessHits > 0;
            if (!touchPossible) {
                for (int j = 0; j < n && !touchPossible; j++) {
                    if (assigned[j]) continue;
                    int jBase = taskStart[j];
                    for (int bit = live[j].nextSetBit(0); bit >= 0; bit = live[j].nextSetBit(bit + 1)) {
                        if (optIsUnitWitness[jBase + bit]) {
                            touchPossible = true;
                            break;
                        }
                    }
                }
            }
            if (!touchPossible && relThresholds.length > 0) {
                for (int r = 0; r < relThresholds.length; r++) {
                    long maxReach = curRelDemands[r];
                    for (int j = 0; j < n; j++) {
                        if (assigned[j]) continue;
                        long bestJ = 0L;
                        int jBase = taskStart[j];
                        for (int bit = live[j].nextSetBit(0); bit >= 0; bit = live[j].nextSetBit(bit + 1)) {
                            long d = optRelDemands[jBase + bit][r];
                            if (d > bestJ) bestJ = d;
                        }
                        maxReach += bestJ;
                    }
                    if (maxReach >= relThresholds[r]) {
                        touchPossible = true;
                        break;
                    }
                }
            }
            if (!touchPossible) return true;

            // 2. Improvement reachability check (EARLIER / BETTER)
            ImprovementSpec imp = waitlistSpec.improvement();
            if (imp == null || imp.mode() == ImprovementMode.NONE) return false;
            if (imp.mode() == ImprovementMode.EARLIER) {
                if (curStrictlyEarlierHits > 0) return false;
                for (int j = 0; j < n; j++) {
                    if (assigned[j]) continue;
                    int jBase = taskStart[j];
                    for (int bit = live[j].nextSetBit(0); bit >= 0; bit = live[j].nextSetBit(bit + 1)) {
                        if (optStrictlyEarlier[jBase + bit]) return false;
                    }
                }
                return true;
            }
            if (imp.mode() == ImprovementMode.BETTER) {
                int pLb = curSoftPenalty;
                for (int j = 0; j < n; j++) {
                    if (assigned[j]) continue;
                    int minP = Integer.MAX_VALUE;
                    int jBase = taskStart[j];
                    for (int bit = live[j].nextSetBit(0); bit >= 0; bit = live[j].nextSetBit(bit + 1)) {
                        int p = allOpts[jBase + bit].softPenalty();
                        if (p < minP) minP = p;
                        if (minP == 0) break;
                    }
                    if (minP == Integer.MAX_VALUE) return true;
                    pLb += minP;
                }
                if (pLb > imp.oldSoftPenaltyP0()) return true;
                if (pLb == imp.oldSoftPenaltyP0()) {
                    long hLb = Math.max(curMaxEnd, imp.fixedMaxServiceEndUs());
                    if (hLb > imp.oldMaxServiceEndUsH0()) return true;
                }
            }
            return false;
        }

        private boolean isStrictlyWorseThanWorst() {
            LexObjective worst = heap.worstObjective();
            int dLb = dayRefCount.size();
            if (dLb > worst.distinctDays()) return true;
            if (dLb < worst.distinctDays()) return false;

            int pLb = curSoftPenalty;
            for (int j = 0; j < n; j++) {
                if (assigned[j]) continue;
                int minP = Integer.MAX_VALUE;
                int jBase = taskStart[j];
                for (int bit = live[j].nextSetBit(0); bit >= 0; bit = live[j].nextSetBit(bit + 1)) {
                    int p = allOpts[jBase + bit].softPenalty();
                    if (p < minP) minP = p;
                    if (minP == 0) break;
                }
                if (minP == Integer.MAX_VALUE) return true;
                pLb += minP;
            }
            if (pLb > worst.softPenalty()) return true;
            if (pLb < worst.softPenalty()) return false;

            // W_lb is strictly 0 per D06 §4 (waiting time can decrease or stay 0)
            if (0L < worst.sameDayIdleUs()) return false;

            long hLb = curMaxEnd - curMinStart;
            return hLb > worst.makespanUs();
        }
    }

    /** Worst-first bounded Top-K heap with in-heap canonicalKey deduplication (memory strictly O(K)). */
    static final class TopKHeap {
        private static final Comparator<ScheduleWitness> BEST_FIRST =
            Comparator.comparing(ScheduleWitness::objective).thenComparing(ScheduleWitness::canonicalKey);
        private static final Comparator<ScheduleWitness> WORST_FIRST = BEST_FIRST.reversed();

        private final int capacity;
        private final PriorityQueue<ScheduleWitness> pq;
        private final Set<String> keys;
        private int maxSize = 0;

        TopKHeap(int capacity) {
            this.capacity = capacity;
            this.pq = new PriorityQueue<>(capacity + 1, WORST_FIRST);
            this.keys = new HashSet<>(capacity * 2);
        }

        void offer(ScheduleWitness w) {
            String key = w.canonicalKey();
            if (keys.contains(key)) return;
            if (pq.size() < capacity) {
                pq.offer(w);
                keys.add(key);
                if (pq.size() > maxSize) maxSize = pq.size();
            } else if (BEST_FIRST.compare(w, pq.peek()) < 0) {
                ScheduleWitness evicted = pq.poll();
                if (evicted != null) keys.remove(evicted.canonicalKey());
                pq.offer(w);
                keys.add(key);
            }
        }

        boolean isFull() { return pq.size() >= capacity; }
        LexObjective worstObjective() { return pq.peek().objective(); }
        int maxSize() { return maxSize; }

        List<ScheduleWitness> toSortedList() {
            var list = new ArrayList<>(pq);
            list.sort(BEST_FIRST);
            return List.copyOf(list);
        }
    }

    private static boolean isIncrementallyFeasible(CandidateOption opt, Map<String, CandidateOption> chosen,
                                                   List<DagEdge> incoming, Map<String, Long> remBal,
                                                   boolean strictSameDay) {
        for (DagEdge e : incoming) {
            CandidateOption pre = chosen.get(e.fromTaskId());
            if (pre == null || Math.addExact(pre.endUs(), e.minGapUs()) > opt.startUs()) return false;
        }
        if (strictSameDay && !chosen.isEmpty()) {
            LocalDate firstDay = chosen.values().iterator().next().serviceStartDay();
            if (!firstDay.equals(opt.serviceStartDay())) return false;
        }
        for (var q : opt.quantityDemands().entrySet()) {
            Long rem = remBal.get(q.getKey());
            if (rem == null || q.getValue() > rem) return false;
        }
        for (CandidateOption other : chosen.values()) {
            if (opt.patientSpan().overlaps(other.patientSpan())) return false;
            for (var ue : opt.unitSpans().entrySet()) {
                IntervalMicros oSpan = other.unitSpans().get(ue.getKey());
                if (oSpan != null && ue.getValue().overlaps(oSpan)) return false;
            }
        }
        return true;
    }
}
