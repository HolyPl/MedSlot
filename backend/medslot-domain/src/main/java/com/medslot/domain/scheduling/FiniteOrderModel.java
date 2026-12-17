package com.medslot.domain.scheduling;

import java.time.LocalDate;
import java.util.*;

/**
 * Pure Java finite-candidate multi-item order scheduling model (D-M03-04 §3–§6).
 * Zero JNI/DB/Redis/MQ dependencies; all times are exact integer microseconds relative to window origin.
 */
public final class FiniteOrderModel {
    private FiniteOrderModel() {}

    public record IntervalMicros(long startUs, long endUs) {
        public IntervalMicros {
            if (endUs <= startUs) throw new IllegalArgumentException("half-open interval must have startUs < endUs");
        }

        public boolean overlaps(IntervalMicros other) {
            return this.startUs < other.endUs && other.startUs < this.endUs;
        }
    }

    public record CandidateOption(
        String choiceId,
        String taskId,
        long startUs,
        long durationUs,
        LocalDate serviceStartDay,
        LocalDate serviceEndDay,
        IntervalMicros patientSpan,
        Map<String, IntervalMicros> unitSpans,
        Map<String, Long> quantityDemands,
        int softPenalty
    ) {
        public CandidateOption {
            Objects.requireNonNull(choiceId);
            Objects.requireNonNull(taskId);
            Objects.requireNonNull(serviceStartDay);
            Objects.requireNonNull(serviceEndDay);
            Objects.requireNonNull(patientSpan);
            if (durationUs <= 0 || softPenalty < 0) throw new IllegalArgumentException("invalid duration or softPenalty");
            unitSpans = Map.copyOf(unitSpans);
            quantityDemands = Map.copyOf(quantityDemands);
        }

        public long endUs() {
            return Math.addExact(startUs, durationUs);
        }
    }

    public record TaskSpec(String taskId, List<CandidateOption> options) {
        public TaskSpec {
            Objects.requireNonNull(taskId);
            options = List.copyOf(options);
        }
    }

    public record DagEdge(String fromTaskId, String toTaskId, long minGapUs) {
        public DagEdge {
            Objects.requireNonNull(fromTaskId);
            Objects.requireNonNull(toTaskId);
            if (fromTaskId.equals(toTaskId) || minGapUs < 0) throw new IllegalArgumentException("invalid DAG edge");
        }
    }

    public enum ImprovementMode {
        NONE,
        EARLIER,
        BETTER
    }

    /**
     * Strict improvement hard constraint for CHANGE waitlist solving (§8.4):
     * - EARLIER: for every movable task i in oldStartUsByTask, start_i <= oldStart_i AND at least one start_i < oldStart_i.
     * - BETTER: over the complete comparable set (movable + fixed), strict lexicographic decrease in
     *   (totalSoftPenalty P, latestServiceEndUs H, totalAdjacentPatientGapUs W).
     */
    public record ImprovementSpec(
        ImprovementMode mode,
        Map<String, Long> oldStartUsByTask,
        int oldSoftPenaltyP0,
        long oldMaxServiceEndUsH0,
        long oldPatientGapUsW0,
        long fixedMaxServiceEndUs,
        List<IntervalMicros> fixedPatientSpans
    ) {
        public ImprovementSpec {
            Objects.requireNonNull(mode);
            oldStartUsByTask = oldStartUsByTask == null ? Map.of() : Map.copyOf(oldStartUsByTask);
            fixedPatientSpans = fixedPatientSpans == null ? List.of() : List.copyOf(fixedPatientSpans);
        }

        public static ImprovementSpec earlier(Map<String, Long> oldStartUsByTask) {
            return new ImprovementSpec(ImprovementMode.EARLIER, oldStartUsByTask, 0, 0L, 0L, Long.MIN_VALUE, List.of());
        }

        public static ImprovementSpec better(
            int oldP0, long oldH0, long oldW0,
            long fixedMaxServiceEndUs, List<IntervalMicros> fixedPatientSpans
        ) {
            return new ImprovementSpec(ImprovementMode.BETTER, Map.of(), oldP0, oldH0, oldW0,
                fixedMaxServiceEndUs, fixedPatientSpans);
        }
    }

    /**
     * Waitlist solver-native witness & improvement specification (§8.2, §8.4):
     * - witnessChoiceIds: choices whose net-added unit spans (N_u \ O_u) positively intersect R_u.
     * - releaseBucketThresholds: released quantity buckets b -> (o_b + 1), requiring sum(q_icb * x_ic) >= o_b + 1.
     *   A solution satisfies release touch iff it picks >= 1 choice in witnessChoiceIds OR satisfies >= 1 bucket threshold.
     * - improvement: optional EARLIER / BETTER strict improvement hard constraint.
     */
    public record WaitlistSolveSpec(
        Set<String> witnessChoiceIds,
        Map<String, Long> releaseBucketThresholds,
        ImprovementSpec improvement
    ) {
        public WaitlistSolveSpec {
            witnessChoiceIds = witnessChoiceIds == null ? Set.of() : Set.copyOf(witnessChoiceIds);
            releaseBucketThresholds = releaseBucketThresholds == null ? Map.of() : Map.copyOf(releaseBucketThresholds);
        }

        public boolean hasTouchConstraint() {
            return !witnessChoiceIds.isEmpty() || !releaseBucketThresholds.isEmpty();
        }
    }

    public record OrderProblem(
        String domainId,
        List<TaskSpec> tasks,
        List<DagEdge> edges,
        Map<String, Long> quantityBalances,
        boolean strictSameDay,
        long hardWindowStartUs,
        long hardWindowEndUs,
        WaitlistSolveSpec waitlistSpec
    ) {
        public OrderProblem(
            String domainId,
            List<TaskSpec> tasks,
            List<DagEdge> edges,
            Map<String, Long> quantityBalances,
            boolean strictSameDay,
            long hardWindowStartUs,
            long hardWindowEndUs
        ) {
            this(domainId, tasks, edges, quantityBalances, strictSameDay, hardWindowStartUs, hardWindowEndUs, null);
        }

        public OrderProblem {
            Objects.requireNonNull(domainId);
            tasks = List.copyOf(tasks);
            edges = List.copyOf(edges);
            quantityBalances = Map.copyOf(quantityBalances);
        }
    }

    /** Lexicographic experimental objective (D, P, W, H) per ADR-004 r1 & D-M03-04 §5. */
    public record LexObjective(int distinctDays, int softPenalty, long sameDayIdleUs, long makespanUs)
        implements Comparable<LexObjective> {
        @Override
        public int compareTo(LexObjective o) {
            int c = Integer.compare(this.distinctDays, o.distinctDays);
            if (c != 0) return c;
            c = Integer.compare(this.softPenalty, o.softPenalty);
            if (c != 0) return c;
            c = Long.compare(this.sameDayIdleUs, o.sameDayIdleUs);
            if (c != 0) return c;
            return Long.compare(this.makespanUs, o.makespanUs);
        }
    }

    public enum SolveStatus {
        FEASIBLE,
        INFEASIBLE_IN_CANDIDATE_DOMAIN,
        LIMITED,
        UNKNOWN,
        STALE
    }

    public record ScheduleWitness(Map<String, CandidateOption> chosenByTask, LexObjective objective) {
        public ScheduleWitness {
            chosenByTask = Collections.unmodifiableMap(new TreeMap<>(chosenByTask));
            Objects.requireNonNull(objective);
        }

        public String canonicalKey() {
            var sb = new StringBuilder();
            for (var e : chosenByTask.entrySet()) {
                sb.append(e.getKey()).append('=').append(e.getValue().choiceId()).append(';');
            }
            return sb.toString();
        }
    }

    public record SolveMetrics(
        long nodes,
        long conflictRemoved,
        long quantityRemoved,
        long boundPrunes,
        int maxHeap,
        int maxDepth
    ) {
        public static final SolveMetrics ZERO = new SolveMetrics(0, 0, 0, 0, 0, 0);
    }

    public record SolveReport(
        SolveStatus status,
        List<ScheduleWitness> solutions,
        boolean domainExhausted,
        long nodesExplored,
        long elapsedNanos,
        String reason,
        SolveMetrics metrics
    ) {
        public SolveReport(
            SolveStatus status,
            List<ScheduleWitness> solutions,
            boolean domainExhausted,
            long nodesExplored,
            long elapsedNanos,
            String reason
        ) {
            this(status, solutions, domainExhausted, nodesExplored, elapsedNanos, reason,
                new SolveMetrics(nodesExplored, 0, 0, 0, solutions == null ? 0 : solutions.size(), 0));
        }

        public SolveReport {
            solutions = List.copyOf(solutions);
            metrics = metrics == null ? SolveMetrics.ZERO : metrics;
        }
    }
}
