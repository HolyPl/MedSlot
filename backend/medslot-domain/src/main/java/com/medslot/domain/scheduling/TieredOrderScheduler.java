package com.medslot.domain.scheduling;

import com.medslot.domain.scheduling.FiniteOrderModel.*;
import java.util.*;

/**
 * Tiered finite-candidate scheduler (D-M03-05 §4, D-M03-06 §4, ADR-004 tiered decision):
 * - Computes saturated product P, pairwise conflict density rho, and tight/negative quantity buckets.
 * - Single-task fast path (pure Java sort, zero DFS/JNI).
 * - Unified monotonic deadline (no Math.max(50,...) extension).
 * - Classified CP-SAT exceptions: only UNAVAILABLE / TIMEOUT / QUEUE_FULL allow one bounded degradation;
 *   PROTOCOL_CORRUPT / DOMAIN_MISMATCH / ILLEGAL_RESULT / MODEL_ERROR propagate without silent fallback.
 * - Detects CP-SAT vs Java divergence and merges non-optimal CP-SAT results with verified Java incumbents.
 */
public final class TieredOrderScheduler {
    public enum RoutingMode { AUTO, FORCE_JAVA, FORCE_CPSAT }

    public enum CpSatFaultKind {
        UNAVAILABLE,
        TIMEOUT,
        QUEUE_FULL,
        PROTOCOL_CORRUPT,
        DOMAIN_MISMATCH,
        ILLEGAL_RESULT,
        MODEL_ERROR
    }

    public static final class CpSatFaultException extends RuntimeException {
        private final CpSatFaultKind kind;

        public CpSatFaultException(CpSatFaultKind kind, String message) {
            super(message);
            this.kind = Objects.requireNonNull(kind);
        }

        public CpSatFaultException(CpSatFaultKind kind, String message, Throwable cause) {
            super(message, cause);
            this.kind = Objects.requireNonNull(kind);
        }

        public CpSatFaultKind kind() { return kind; }

        public boolean isDegradable() {
            return kind == CpSatFaultKind.UNAVAILABLE
                || kind == CpSatFaultKind.TIMEOUT
                || kind == CpSatFaultKind.QUEUE_FULL;
        }
    }

    @FunctionalInterface
    public interface CpSatDelegate {
        SolveReport solve(OrderProblem problem, int topK, long remainingMillis);
    }

    public record ComplexityProfile(
        int taskCount,
        int totalOptions,
        long productUpperBound,
        double conflictDensity,
        boolean hasTightBucket,
        boolean hasNegativeSlack,
        boolean isComplex
    ) {}

    public record TieredResult(
        SolveReport report,
        ComplexityProfile profile,
        String selectedPath,
        boolean degraded,
        String degradeReason,
        int escalations,
        int degradations
    ) {
        public TieredResult(SolveReport report, ComplexityProfile profile, String selectedPath,
                            boolean degraded, String degradeReason) {
            this(report, profile, selectedPath, degraded, degradeReason, 0, degraded ? 1 : 0);
        }
    }

    private static final long P_SATURATION = 200_001L;

    private TieredOrderScheduler() {}

    public static ComplexityProfile analyze(OrderProblem pruned) {
        int n = pruned.tasks().size();
        int mTotal = 0;
        long prod = 1L;
        for (TaskSpec t : pruned.tasks()) {
            int mi = t.options().size();
            mTotal += mi;
            if (mi == 0) {
                prod = 0L;
            } else if (prod < P_SATURATION) {
                prod = (prod > 200_000L / mi) ? P_SATURATION : prod * mi;
            }
        }

        long totalPairs = 0L, conflictPairs = 0L;
        var edgeMap = new HashMap<String, Long>();
        for (DagEdge e : pruned.edges()) {
            edgeMap.put(e.fromTaskId() + "->" + e.toTaskId(), e.minGapUs());
        }
        for (int i = 0; i < n; i++) {
            TaskSpec ti = pruned.tasks().get(i);
            for (int j = i + 1; j < n; j++) {
                TaskSpec tj = pruned.tasks().get(j);
                Long gapIJ = edgeMap.get(ti.taskId() + "->" + tj.taskId());
                Long gapJI = edgeMap.get(tj.taskId() + "->" + ti.taskId());
                for (CandidateOption a : ti.options()) {
                    for (CandidateOption b : tj.options()) {
                        totalPairs++;
                        boolean bad = a.patientSpan().overlaps(b.patientSpan());
                        if (!bad && pruned.strictSameDay() && !a.serviceStartDay().equals(b.serviceStartDay())) bad = true;
                        if (!bad && gapIJ != null && Math.addExact(a.endUs(), gapIJ) > b.startUs()) bad = true;
                        if (!bad && gapJI != null && Math.addExact(b.endUs(), gapJI) > a.startUs()) bad = true;
                        if (!bad) {
                            for (var ue : a.unitSpans().entrySet()) {
                                IntervalMicros bs = b.unitSpans().get(ue.getKey());
                                if (bs != null && ue.getValue().overlaps(bs)) { bad = true; break; }
                            }
                        }
                        if (bad) conflictPairs++;
                    }
                }
            }
        }
        double rho = totalPairs == 0 ? 0.0 : (double) conflictPairs / totalPairs;

        boolean negSlack = false, tightBucket = false;
        for (var be : pruned.quantityBalances().entrySet()) {
            String bk = be.getKey();
            long bal = be.getValue();
            long minSum = 0L;
            int competingTasks = 0;
            for (TaskSpec t : pruned.tasks()) {
                long minTaskDemand = Long.MAX_VALUE;
                boolean touches = false;
                for (CandidateOption opt : t.options()) {
                    long d = opt.quantityDemands().getOrDefault(bk, 0L);
                    if (d > 0) touches = true;
                    minTaskDemand = Math.min(minTaskDemand, d);
                }
                if (touches) competingTasks++;
                if (minTaskDemand < Long.MAX_VALUE) minSum = Math.addExact(minSum, minTaskDemand);
            }
            long slack = bal - minSum;
            if (slack < 0) negSlack = true;
            if (slack == 0 && competingTasks >= 2) tightBucket = true;
        }

        boolean complex = prod > 200_000L || (prod > 50_000L && (rho >= 0.25 || tightBucket));
        return new ComplexityProfile(n, mTotal, prod, rho, tightBucket, negSlack, complex);
    }

    public static TieredResult solve(OrderProblem rawProblem, int topK, long totalBudgetMs,
                                     RoutingMode mode, CpSatDelegate cpSat) {
        long t0 = System.nanoTime();
        long deadlineNanos = t0 + Math.multiplyExact(Math.max(0L, totalBudgetMs), 1_000_000L);
        return solveWithDeadline(rawProblem, topK, deadlineNanos, mode, cpSat);
    }

    public static TieredResult solveWithDeadline(OrderProblem rawProblem, int topK, long deadlineNanos,
                                                 RoutingMode mode, CpSatDelegate cpSat) {
        long t0 = System.nanoTime();
        if (rawProblem.tasks().isEmpty()) {
            var rep = new SolveReport(SolveStatus.UNKNOWN, List.of(), false, 0, System.nanoTime() - t0, "EMPTY_ORDER");
            return new TieredResult(rep, new ComplexityProfile(0, 0, 0, 0.0, false, false, false), "REJECTED", false, "EMPTY_ORDER", 0, 0);
        }
        if (System.nanoTime() >= deadlineNanos) {
            var rep = new SolveReport(SolveStatus.UNKNOWN, List.of(), false, 0, System.nanoTime() - t0, "BUDGET_EXHAUSTED_BEFORE_SOLVE");
            return new TieredResult(rep, new ComplexityProfile(rawProblem.tasks().size(), 0, 0, 0.0, false, false, false),
                "BUDGET_EXHAUSTED", false, "BUDGET_EXHAUSTED", 0, 0);
        }

        OrderProblem pruned = DagConstraintPropagator.prune(rawProblem);
        ComplexityProfile prof = analyze(pruned);
        if (prof.productUpperBound() == 0L || prof.hasNegativeSlack()) {
            var rep = new SolveReport(SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN, List.of(), true,
                0, System.nanoTime() - t0, prof.hasNegativeSlack() ? "NEGATIVE_QUANTITY_SLACK" : "EMPTY_DOMAIN");
            return new TieredResult(rep, prof, "JAVA_PRUNE", false, null, 0, 0);
        }

        // n == 1: dedicated pure Java single-task sort (zero DFS, zero JNI)
        if (prof.taskCount() == 1) {
            SolveReport single = JointQuantityScheduler.solveSingleTask(rawProblem, topK, deadlineNanos);
            return new TieredResult(single, prof, "JAVA_SINGLE_TASK", false, null, 0, 0);
        }

        // Run MRV Greedy once to get a verified incumbent
        SolveReport greedy = JointQuantityScheduler.solveGreedy(rawProblem);
        boolean useCpFirst = (mode == RoutingMode.FORCE_CPSAT) || (mode == RoutingMode.AUTO && prof.isComplex());

        if (!useCpFirst) {
            long remMs = remainingMillis(deadlineNanos);
            if (remMs <= 0) {
                return budgetExhaustedResult(greedy, prof, t0, "JAVA_GREEDY_BUDGET_END");
            }
            long dfsBudgetNs = (mode == RoutingMode.FORCE_JAVA)
                ? (deadlineNanos - System.nanoTime())
                : Math.min(500_000_000L, deadlineNanos - System.nanoTime());
            SolveReport dfs = JointQuantityScheduler.solveDfsWithDeadline(rawProblem, topK, 50_000L, System.nanoTime() + Math.max(0L, dfsBudgetNs));
            SolveReport bestJava = mergeVerified(rawProblem, topK, dfs, greedy);
            if (dfs.domainExhausted() || mode == RoutingMode.FORCE_JAVA || cpSat == null) {
                return new TieredResult(bestJava, prof, "JAVA_DFS", false, null, 0, 0);
            }
            // Truncated DFS -> escalate once to CP-SAT if budget remains
            long cpRemMs = remainingMillis(deadlineNanos);
            if (cpRemMs > 50L) {
                try {
                    SolveReport cpRes = cpSat.solve(rawProblem, topK, cpRemMs);
                    return reconcileCpSatResult(rawProblem, topK, cpRes, bestJava, prof, "JAVA_ESCALATED_CPSAT", 1, 0, t0);
                } catch (CpSatFaultException ex) {
                    if (!ex.isDegradable()) throw ex;
                    return new TieredResult(bestJava, prof, "JAVA_DFS_AFTER_CP_FAIL", true,
                        "CP_ESCALATION_FAILED:" + ex.kind(), 1, 1);
                }
            }
            return new TieredResult(bestJava, prof, "JAVA_DFS", false, null, 0, 0);
        } else {
            // Complex or FORCE_CPSAT -> try CP-SAT first, degrade once on classified degradable fault only
            long cpRemMs = remainingMillis(deadlineNanos);
            String degradeReason = "CPSAT_DELEGATE_NULL";
            if (cpSat != null && cpRemMs > 0) {
                try {
                    SolveReport cpRes = cpSat.solve(rawProblem, topK, cpRemMs);
                    return reconcileCpSatResult(rawProblem, topK, cpRes, greedy, prof, "CPSAT", 0, 0, t0);
                } catch (CpSatFaultException ex) {
                    if (!ex.isDegradable()) throw ex;
                    degradeReason = "CPSAT_FAULT:" + ex.kind();
                }
            } else if (cpRemMs <= 0) {
                return budgetExhaustedResult(greedy, prof, t0, "CPSAT_NO_REMAINING_BUDGET");
            }
            // Bounded degradation to Java DFS using STRICT remaining deadline (no extension!)
            if (remainingMillis(deadlineNanos) <= 0) {
                if (greedy.status() == SolveStatus.FEASIBLE) {
                    return new TieredResult(greedy, prof, "CPSAT_DEGRADED_GREEDY", true, degradeReason, 0, 1);
                }
                var rep = new SolveReport(SolveStatus.UNKNOWN, List.of(), false, greedy.nodesExplored(),
                    System.nanoTime() - t0, degradeReason + "|NO_FALLBACK_BUDGET");
                return new TieredResult(rep, prof, "CPSAT_DEGRADED_TIMEOUT", true, degradeReason, 0, 1);
            }
            SolveReport fallback = JointQuantityScheduler.solveDfsWithDeadline(rawProblem, topK, 50_000L, deadlineNanos);
            SolveReport merged = mergeVerified(rawProblem, topK, fallback, greedy);
            if (merged.status() == SolveStatus.FEASIBLE) {
                String path = fallback.status() == SolveStatus.FEASIBLE ? "CPSAT_DEGRADED_JAVA" : "CPSAT_DEGRADED_GREEDY";
                return new TieredResult(merged, prof, path, true, degradeReason, 0, 1);
            }
            return new TieredResult(fallback, prof, "CPSAT_DEGRADED_JAVA", true, degradeReason, 0, 1);
        }
    }

    private static TieredResult reconcileCpSatResult(
        OrderProblem rawProblem, int topK, SolveReport cpRes, SolveReport javaIncumbent,
        ComplexityProfile prof, String successPath, int escalations, int degradations, long t0
    ) {
        if (cpRes == null) {
            throw new CpSatFaultException(CpSatFaultKind.PROTOCOL_CORRUPT, "CP-SAT delegate returned null report");
        }
        // Divergence check: CP-SAT claims INFEASIBLE while a verified Java witness already exists on the same domain!
        if (cpRes.status() == SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN
            && javaIncumbent.status() == SolveStatus.FEASIBLE && !javaIncumbent.solutions().isEmpty()) {
            var rep = new SolveReport(SolveStatus.UNKNOWN, List.of(), false,
                cpRes.nodesExplored() + javaIncumbent.nodesExplored(), System.nanoTime() - t0,
                "SOLVER_DIVERGENCE:CPSAT_INFEASIBLE_WITH_JAVA_WITNESS");
            return new TieredResult(rep, prof, "SOLVER_DIVERGENCE", false, "SOLVER_DIVERGENCE", escalations, degradations);
        }
        if (cpRes.status() == SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN) {
            return new TieredResult(cpRes, prof, successPath, false, null, escalations, degradations);
        }
        if (cpRes.status() == SolveStatus.FEASIBLE) {
            // Re-verify all CP-SAT returned witnesses against rawProblem; illegal witness is a hard protocol error!
            for (ScheduleWitness w : cpRes.solutions()) {
                var ver = IndependentScheduleVerifier.verify(rawProblem, w.chosenByTask());
                if (!ver.valid()) {
                    throw new CpSatFaultException(CpSatFaultKind.ILLEGAL_RESULT,
                        "CP-SAT returned illegal witness: " + String.join(";", ver.violations()));
                }
            }
            SolveReport merged = mergeVerified(rawProblem, topK, cpRes, javaIncumbent);
            return new TieredResult(merged, prof, successPath, false, null, escalations, degradations);
        }
        // CP-SAT returned UNKNOWN/LIMITED (e.g. timeout inside worker) -> merge with Java incumbent if any
        if (javaIncumbent.status() == SolveStatus.FEASIBLE) {
            return new TieredResult(javaIncumbent, prof, "CPSAT_DEGRADED_GREEDY", true,
                "CPSAT_STATUS:" + cpRes.status(), escalations, degradations + 1);
        }
        return new TieredResult(cpRes, prof, successPath, false, cpRes.reason(), escalations, degradations);
    }

    private static SolveReport mergeVerified(OrderProblem rawProblem, int topK, SolveReport primary, SolveReport secondary) {
        var heap = new JointQuantityScheduler.TopKHeap(topK);
        if (primary != null) {
            for (ScheduleWitness w : primary.solutions()) heap.offer(w);
        }
        if (secondary != null) {
            for (ScheduleWitness w : secondary.solutions()) heap.offer(w);
        }
        var ranked = heap.toSortedList();
        if (!ranked.isEmpty()) {
            return new SolveReport(SolveStatus.FEASIBLE, ranked,
                primary != null && primary.domainExhausted(),
                (primary == null ? 0 : primary.nodesExplored()),
                (primary == null ? 0 : primary.elapsedNanos()),
                primary == null ? "MERGED" : primary.reason(),
                primary == null ? SolveMetrics.ZERO : primary.metrics());
        }
        return primary != null ? primary : secondary;
    }

    private static TieredResult budgetExhaustedResult(SolveReport greedy, ComplexityProfile prof, long t0, String reason) {
        if (greedy.status() == SolveStatus.FEASIBLE) {
            return new TieredResult(greedy, prof, "JAVA_GREEDY", true, reason, 0, 1);
        }
        var rep = new SolveReport(SolveStatus.UNKNOWN, List.of(), false, greedy.nodesExplored(),
            System.nanoTime() - t0, reason);
        return new TieredResult(rep, prof, "BUDGET_EXHAUSTED", true, reason, 0, 1);
    }

    private static long remainingMillis(long deadlineNanos) {
        long remNs = deadlineNanos - System.nanoTime();
        return remNs <= 0 ? 0L : remNs / 1_000_000L;
    }
}
