package com.medslot.domain.incident;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.*;

/**
 * Pure domain model, independent verifier, direct-greedy baseline, and exhaustive brute-force oracle
 * for D-M07-02 r1 multi-appointment minimum-perturbation local recovery (ADR-004 #recovery-solve, §7 & §8).
 *
 * <p>7-layer lexicographic objective (strictly minimized in order):
 * <ol>
 *   <li>{@code unresolvedAppointments}: sum(u_a) — maximize completely recovered damaged appointments</li>
 *   <li>{@code unresolvedTargetTasks}: sum(|R ∩ a| * u_a) — maximize recovered original target tasks</li>
 *   <li>{@code changedPatients}: sum(m_p) — minimize distinct affected patients (deduplicated per patient)</li>
 *   <li>{@code totalAbsTimeShiftUs}: sum(|s_i - s_i^orig|) — minimize total absolute time displacement</li>
 *   <li>{@code changedResourceSlots}: sum(changedResourceSlots_i) — minimize resource switches</li>
 *   <li>{@code sameDayWaitingUs}: sum of non-negative same-day adjacent service gaps per (patient, localDay)</li>
 *   <li>{@code totalSoftPenalty}: sum(softPenalty_i) — minimize original soft preference penalties</li>
 * </ol>
 */
public final class RecoveryModel {
    public static final int DEFAULT_MAX_TOTAL_CANDIDATES = 16_384;
    public static final int DEFAULT_MAX_CLIQUE_MEMBERS = 500_000;

    private RecoveryModel() {}

    public enum RecoveryStatus {
        OPTIMAL, FEASIBLE, DOMAIN_INFEASIBLE, TRUNCATED, UNKNOWN, SOLVER_FAULT
    }

    public record SpanUs(long startUs, long endUs) {
        public SpanUs {
            if (startUs >= endUs) {
                throw new IllegalArgumentException("half-open SpanUs requires startUs < endUs: " + startUs + ".." + endUs);
            }
        }
        public boolean overlaps(SpanUs other) {
            return this.startUs < other.endUs && other.startUs < this.endUs;
        }
    }

    public record RecoveryOption(
        String choiceId,
        boolean originalSentinel,
        long startUs,
        long durationUs,
        LocalDate localServiceDay,
        SpanUs patientSpan,
        Map<String, SpanUs> unitSpans,
        Map<String, Long> quantityDemands,
        long absTimeShiftUs,
        int changedResourceSlots,
        int softPenalty,
        boolean changedFromOriginal
    ) {
        public RecoveryOption {
            Objects.requireNonNull(choiceId, "choiceId");
            Objects.requireNonNull(localServiceDay, "localServiceDay");
            Objects.requireNonNull(patientSpan, "patientSpan");
            unitSpans = unitSpans == null ? Map.of() : Map.copyOf(unitSpans);
            quantityDemands = quantityDemands == null ? Map.of() : Map.copyOf(quantityDemands);
            if (durationUs <= 0) throw new IllegalArgumentException("durationUs must be > 0");
            if (absTimeShiftUs < 0 || changedResourceSlots < 0 || softPenalty < 0) {
                throw new IllegalArgumentException("penalties/shifts must be >= 0");
            }
        }
        public long endUs() { return startUs + durationUs; }
    }

    public record RecoveryTask(
        String taskId,
        String appointmentId,
        String patientId,
        boolean inOriginalTargetR,
        boolean frozen,
        boolean directlyDamaged,
        long originalStartUs,
        long originalDurationUs,
        LocalDate originalLocalDay,
        List<RecoveryOption> options
    ) {
        public RecoveryTask {
            Objects.requireNonNull(taskId, "taskId");
            Objects.requireNonNull(appointmentId, "appointmentId");
            Objects.requireNonNull(patientId, "patientId");
            Objects.requireNonNull(originalLocalDay, "originalLocalDay");
            options = options == null ? List.of() : List.copyOf(options);
        }
    }

    public record RecoveryAppointment(
        String appointmentId,
        String patientId,
        boolean damaged,
        boolean allowUnresolved,
        boolean forceUnresolved,
        int targetTaskCountInR,
        String unresolvedReason
    ) {}

    public record RecoveryDagEdge(String fromTaskId, String toTaskId, long minGapUs) {}

    public record RecoveryProblem(
        String domainId,
        long t0Us,
        List<RecoveryAppointment> appointments,
        List<RecoveryTask> tasks,
        List<RecoveryDagEdge> edges,
        Map<String, Long> totalBucketCapacityByKey,
        int maxTotalCandidates,
        int maxCliqueMembers
    ) {
        public RecoveryProblem {
            Objects.requireNonNull(domainId, "domainId");
            appointments = appointments == null ? List.of() : List.copyOf(appointments);
            tasks = tasks == null ? List.of() : List.copyOf(tasks);
            edges = edges == null ? List.of() : List.copyOf(edges);
            totalBucketCapacityByKey = totalBucketCapacityByKey == null ? Map.of() : Map.copyOf(totalBucketCapacityByKey);
        }
    }

    public record RecoveryObjective(
        int unresolvedAppointments,
        int unresolvedTargetTasks,
        int changedPatients,
        long totalAbsTimeShiftUs,
        int changedResourceSlots,
        long sameDayWaitingUs,
        long totalSoftPenalty
    ) implements Comparable<RecoveryObjective> {
        @Override
        public int compareTo(RecoveryObjective o) {
            int c = Integer.compare(this.unresolvedAppointments, o.unresolvedAppointments);
            if (c != 0) return c;
            c = Integer.compare(this.unresolvedTargetTasks, o.unresolvedTargetTasks);
            if (c != 0) return c;
            c = Integer.compare(this.changedPatients, o.changedPatients);
            if (c != 0) return c;
            c = Long.compare(this.totalAbsTimeShiftUs, o.totalAbsTimeShiftUs);
            if (c != 0) return c;
            c = Integer.compare(this.changedResourceSlots, o.changedResourceSlots);
            if (c != 0) return c;
            c = Long.compare(this.sameDayWaitingUs, o.sameDayWaitingUs);
            if (c != 0) return c;
            return Long.compare(this.totalSoftPenalty, o.totalSoftPenalty);
        }
    }

    public record RecoverySolution(
        Map<String, String> chosenChoiceIdByTask,
        Set<String> unresolvedAppointmentIds,
        RecoveryObjective objective,
        String changeSignature
    ) {}

    public record RecoverySolveResult(
        String domainId,
        RecoveryStatus status,
        boolean domainExhausted,
        int layersOptimal,
        long elapsedNanos,
        String reason,
        List<RecoverySolution> solutions,
        int cliqueCount,
        int totalCliqueMembers
    ) {}

    public record VerificationResult(boolean valid, String reason, RecoveryObjective recomputedObjective) {
        public static VerificationResult ok(RecoveryObjective obj) { return new VerificationResult(true, "OK", obj); }
        public static VerificationResult fail(String reason) { return new VerificationResult(false, reason, null); }
    }

    /** Computes deterministic SHA-256 signature of the actual business change (for Top-K deduplication). */
    public static String computeChangeSignature(Map<String, String> chosenByTask, Set<String> unresolvedAppts) {
        var sb = new StringBuilder(256);
        var sortedUnres = new TreeSet<>(unresolvedAppts);
        sb.append("U:").append(sortedUnres.size()).append('|');
        for (String a : sortedUnres) sb.append(a.length()).append(':').append(a).append('|');
        var sortedTasks = new TreeMap<>(chosenByTask);
        sb.append("T:").append(sortedTasks.size()).append('|');
        for (var e : sortedTasks.entrySet()) {
            sb.append(e.getKey().length()).append(':').append(e.getKey())
              .append('=').append(e.getValue().length()).append(':').append(e.getValue()).append('|');
        }
        return sha256Hex(sb.toString());
    }

    /**
     * Computes deterministic SHA-256 business change signature independent of local {@code choiceId} (§11.1 & §13).
     * Encodes unresolved appointments + per-task (startUs, endUs, sentinel, patientSpan, sorted unitSpans, sorted quantityDemands).
     */
    public static String computeCanonicalBusinessChangeSignature(
        RecoveryProblem problem, Map<String, String> chosenByTask, Set<String> unresolvedAppts
    ) {
        var optLookup = new HashMap<String, RecoveryOption>();
        for (var t : problem.tasks()) {
            for (var o : t.options()) optLookup.put(t.taskId() + "|" + o.choiceId(), o);
        }
        var sb = new StringBuilder(512);
        sb.append("BIZ_SIG_V2|");
        var sortedUnres = new TreeSet<>(unresolvedAppts);
        sb.append("U:").append(sortedUnres.size()).append('|');
        for (String a : sortedUnres) sb.append(a.length()).append(':').append(a).append('|');
        var sortedTasks = new TreeMap<>(chosenByTask);
        sb.append("T:").append(sortedTasks.size()).append('|');
        for (var e : sortedTasks.entrySet()) {
            RecoveryOption o = optLookup.get(e.getKey() + "|" + e.getValue());
            sb.append(e.getKey().length()).append(':').append(e.getKey()).append('=');
            if (o == null) {
                sb.append("MISSING|");
                continue;
            }
            sb.append(o.originalSentinel() ? "S" : "M")
              .append(':').append(o.startUs()).append(':').append(o.endUs())
              .append(':').append(o.localServiceDay())
              .append(':').append(o.patientSpan().startUs()).append('-').append(o.patientSpan().endUs());
            var sortedUnits = new TreeMap<>(o.unitSpans());
            sb.append("|US:").append(sortedUnits.size());
            for (var u : sortedUnits.entrySet()) {
                sb.append(',').append(u.getKey()).append('=')
                  .append(u.getValue().startUs()).append('-').append(u.getValue().endUs());
            }
            var sortedQty = new TreeMap<>(o.quantityDemands());
            sb.append("|QD:").append(sortedQty.size());
            for (var q : sortedQty.entrySet()) {
                sb.append(',').append(q.getKey()).append('=').append(q.getValue());
            }
            sb.append('|');
        }
        return sha256Hex(sb.toString());
    }

    /**
     * Computes deterministic SHA-256 domain digest binding EVERY task, option timing/spans/units/quantities,
     * DAG edges, and bucket capacities (§11.1 & §13). Changing any unit or microsecond offset MUST change domainDigest.
     */
    public static String computeDomainDigest(String factsDigest, RecoveryProblem problem) {
        var sb = new StringBuilder(1024);
        sb.append("DOMAIN_V2|F:").append(factsDigest == null ? "" : factsDigest)
          .append("|T0:").append(problem.t0Us());
        var appts = new ArrayList<>(problem.appointments());
        appts.sort(Comparator.comparing(RecoveryAppointment::appointmentId));
        sb.append("|A:").append(appts.size());
        for (var a : appts) {
            sb.append(';').append(a.appointmentId()).append(':').append(a.patientId())
              .append(':').append(a.damaged()).append(':').append(a.allowUnresolved())
              .append(':').append(a.forceUnresolved()).append(':').append(a.targetTaskCountInR());
        }
        var tasks = new ArrayList<>(problem.tasks());
        tasks.sort(Comparator.comparing(RecoveryTask::taskId));
        sb.append("|T:").append(tasks.size());
        for (var t : tasks) {
            sb.append(';').append(t.taskId()).append(':').append(t.appointmentId())
              .append(':').append(t.frozen()).append(':').append(t.directlyDamaged())
              .append(':').append(t.originalStartUs()).append(':').append(t.originalDurationUs())
              .append("|O:").append(t.options().size());
            for (var o : t.options()) {
                sb.append('[').append(o.originalSentinel() ? "S" : "M")
                  .append(',').append(o.startUs()).append(',').append(o.endUs())
                  .append(',').append(o.localServiceDay())
                  .append(',').append(o.patientSpan().startUs()).append('-').append(o.patientSpan().endUs());
                for (var u : new TreeMap<>(o.unitSpans()).entrySet()) {
                    sb.append('|').append(u.getKey()).append('=').append(u.getValue().startUs()).append('-').append(u.getValue().endUs());
                }
                for (var q : new TreeMap<>(o.quantityDemands()).entrySet()) {
                    sb.append('#').append(q.getKey()).append('=').append(q.getValue());
                }
                sb.append(',').append(o.absTimeShiftUs()).append(',').append(o.changedResourceSlots())
                  .append(',').append(o.softPenalty()).append(']');
            }
        }
        var edges = new ArrayList<>(problem.edges());
        edges.sort(Comparator.comparing(RecoveryDagEdge::fromTaskId).thenComparing(RecoveryDagEdge::toTaskId));
        sb.append("|E:").append(edges.size());
        for (var e : edges) {
            sb.append(';').append(e.fromTaskId()).append("->").append(e.toTaskId()).append(':').append(e.minGapUs());
        }
        var caps = new TreeMap<>(problem.totalBucketCapacityByKey());
        sb.append("|B:").append(caps.size());
        for (var b : caps.entrySet()) {
            sb.append(';').append(b.getKey()).append('=').append(b.getValue());
        }
        return sha256Hex(sb.toString());
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(input.getBytes(StandardCharsets.UTF_8));
            var hex = new StringBuilder(64);
            for (byte b : d) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    /**
     * Independent RecoveryVerifier (§8.2): reconstructs and checks EVERY hard constraint and ALL 7 objective layers
     * directly from raw {@link RecoveryProblem} + returned assignment. Never relies on solver cliques or solver scores.
     */
    public static VerificationResult verify(RecoveryProblem problem, RecoverySolution solution) {
        if (problem == null || solution == null || solution.chosenChoiceIdByTask() == null) {
            return VerificationResult.fail("NULL_PROBLEM_OR_SOLUTION");
        }
        var apptMap = new HashMap<String, RecoveryAppointment>();
        for (var a : problem.appointments()) apptMap.put(a.appointmentId(), a);

        var taskMap = new HashMap<String, RecoveryTask>();
        for (var t : problem.tasks()) taskMap.put(t.taskId(), t);

        if (solution.chosenChoiceIdByTask().size() != taskMap.size()) {
            return VerificationResult.fail("TASK_COUNT_MISMATCH:expected=" + taskMap.size()
                + ",got=" + solution.chosenChoiceIdByTask().size());
        }

        // 1. Validate every task has a valid choice from its own domain & check frozen protection
        var chosenOptByTask = new LinkedHashMap<String, RecoveryOption>(taskMap.size());
        var tasksByAppt = new HashMap<String, List<RecoveryTask>>();
        for (var t : problem.tasks()) {
            String cid = solution.chosenChoiceIdByTask().get(t.taskId());
            if (cid == null) return VerificationResult.fail("MISSING_TASK:" + t.taskId());
            RecoveryOption found = null;
            for (var o : t.options()) {
                if (o.choiceId().equals(cid)) { found = o; break; }
            }
            if (found == null) return VerificationResult.fail("UNKNOWN_CHOICE:" + t.taskId() + ":" + cid);
            if (t.frozen() && (!found.originalSentinel() || found.changedFromOriginal())) {
                return VerificationResult.fail("FROZEN_TASK_TAMPERED:" + t.taskId());
            }
            chosenOptByTask.put(t.taskId(), found);
            tasksByAppt.computeIfAbsent(t.appointmentId(), k -> new ArrayList<>()).add(t);
        }

        // 2. Validate appointment-level unresolved sentinel consistency
        Set<String> unres = solution.unresolvedAppointmentIds() == null ? Set.of() : solution.unresolvedAppointmentIds();
        for (var a : problem.appointments()) {
            boolean isUnres = unres.contains(a.appointmentId());
            if (a.forceUnresolved() && !isUnres) {
                return VerificationResult.fail("FORCED_UNRESOLVED_VIOLATED:" + a.appointmentId());
            }
            if (!a.allowUnresolved() && isUnres) {
                return VerificationResult.fail("NON_DAMAGED_APPT_MARKED_UNRESOLVED:" + a.appointmentId());
            }
            for (var t : tasksByAppt.getOrDefault(a.appointmentId(), List.of())) {
                RecoveryOption opt = chosenOptByTask.get(t.taskId());
                if (!t.frozen()) {
                    if (isUnres && !opt.originalSentinel()) {
                        return VerificationResult.fail("UNRESOLVED_APPT_HAS_MOVED_TASK:" + t.taskId());
                    }
                    if (!isUnres && opt.originalSentinel()) {
                        return VerificationResult.fail("RESOLVED_APPT_HAS_SENTINEL_TASK:" + t.taskId());
                    }
                }
            }
        }
        for (String ua : unres) {
            if (!apptMap.containsKey(ua)) return VerificationResult.fail("UNKNOWN_UNRESOLVED_APPT:" + ua);
        }

        // 3. Pairwise subject conflict checks (concrete unitId AND patientId)
        var byPatient = new HashMap<String, List<PlacedSpan>>();
        var byUnit = new HashMap<String, List<PlacedSpan>>();
        for (var t : problem.tasks()) {
            RecoveryOption opt = chosenOptByTask.get(t.taskId());
            boolean isSent = opt.originalSentinel();
            byPatient.computeIfAbsent(t.patientId(), k -> new ArrayList<>())
                .add(new PlacedSpan(t.taskId(), isSent, opt.patientSpan()));
            for (var ue : opt.unitSpans().entrySet()) {
                byUnit.computeIfAbsent(ue.getKey(), k -> new ArrayList<>())
                    .add(new PlacedSpan(t.taskId(), isSent, ue.getValue()));
            }
        }
        String patConflict = checkPairwiseNoOverlap("PATIENT", byPatient);
        if (patConflict != null) return VerificationResult.fail(patConflict);
        String unitConflict = checkPairwiseNoOverlap("UNIT", byUnit);
        if (unitConflict != null) return VerificationResult.fail(unitConflict);

        // 4. DAG precedence check (for all non-unresolved appointments)
        for (var e : problem.edges()) {
            RecoveryTask u = taskMap.get(e.fromTaskId());
            RecoveryTask v = taskMap.get(e.toTaskId());
            if (u == null || v == null) continue;
            if (unres.contains(v.appointmentId())) continue; // original exception applies only inside unresolved appt
            RecoveryOption uo = chosenOptByTask.get(u.taskId());
            RecoveryOption vo = chosenOptByTask.get(v.taskId());
            if (vo.startUs() < uo.endUs() + e.minGapUs()) {
                return VerificationResult.fail("DAG_VIOLATION:" + u.taskId() + "->" + v.taskId());
            }
        }

        // 5. Joint inventory & daily-quota bucket conservation: sum(demand) <= B_q + O_q
        var usedByBucket = new HashMap<String, Long>();
        for (var t : problem.tasks()) {
            RecoveryOption opt = chosenOptByTask.get(t.taskId());
            for (var qe : opt.quantityDemands().entrySet()) {
                usedByBucket.merge(qe.getKey(), qe.getValue(), Long::sum);
            }
        }
        for (var e : usedByBucket.entrySet()) {
            long cap = problem.totalBucketCapacityByKey().getOrDefault(e.getKey(), 0L);
            if (e.getValue() > cap) {
                return VerificationResult.fail("BUCKET_OVERFLOW:" + e.getKey() + ":used=" + e.getValue() + ",cap=" + cap);
            }
        }

        // 6. Independently recompute all 7 objective layers
        int unresAppts = 0;
        int unresTargetTasks = 0;
        for (var a : problem.appointments()) {
            if (a.damaged() && unres.contains(a.appointmentId())) {
                unresAppts++;
                unresTargetTasks += a.targetTaskCountInR();
            }
        }
        var changedPatientSet = new HashSet<String>();
        long totalShiftUs = 0L;
        int totalChangedSlots = 0;
        long totalSoftPen = 0L;

        record DayService(long startUs, long endUs) {}
        var patDayServices = new HashMap<String, List<DayService>>();

        for (var t : problem.tasks()) {
            RecoveryOption opt = chosenOptByTask.get(t.taskId());
            if (!opt.originalSentinel() && opt.changedFromOriginal()) {
                changedPatientSet.add(t.patientId());
                totalShiftUs += opt.absTimeShiftUs();
                totalChangedSlots += opt.changedResourceSlots();
            }
            totalSoftPen += opt.softPenalty();
            String pdKey = t.patientId() + "|" + opt.localServiceDay();
            patDayServices.computeIfAbsent(pdKey, k -> new ArrayList<>())
                .add(new DayService(opt.startUs(), opt.endUs()));
        }

        long totalWaitUs = 0L;
        for (var list : patDayServices.values()) {
            if (list.size() < 2) continue;
            list.sort(Comparator.comparingLong(DayService::startUs).thenComparingLong(DayService::endUs));
            for (int i = 1; i < list.size(); i++) {
                long gap = list.get(i).startUs() - list.get(i - 1).endUs();
                if (gap > 0) totalWaitUs += gap;
            }
        }

        var recomputed = new RecoveryObjective(
            unresAppts, unresTargetTasks, changedPatientSet.size(),
            totalShiftUs, totalChangedSlots, totalWaitUs, totalSoftPen);

        if (solution.objective() != null && !recomputed.equals(solution.objective())) {
            return VerificationResult.fail("OBJECTIVE_MISMATCH:reported=" + solution.objective() + ",recomputed=" + recomputed);
        }
        return VerificationResult.ok(recomputed);
    }

    private record PlacedSpan(String taskId, boolean sentinel, SpanUs span) {}

    private static String checkPairwiseNoOverlap(String kind, Map<String, List<PlacedSpan>> bySubject) {
        for (var e : bySubject.entrySet()) {
            var list = e.getValue();
            for (int i = 0; i < list.size(); i++) {
                for (int j = i + 1; j < list.size(); j++) {
                    var a = list.get(i);
                    var b = list.get(j);
                    if (a.sentinel() && b.sentinel()) continue; // original unresolved/fixed overlap preserved as-is
                    if (a.span().overlaps(b.span())) {
                        return kind + "_CONFLICT:" + e.getKey() + ":" + a.taskId() + "<->" + b.taskId();
                    }
                }
            }
        }
        return null;
    }

    /**
     * Independent brute-force exhaustive Cartesian-product oracle for small domains (§10 seed=70702 verification).
     * Never shares CP-SAT sweep-line or clique construction; evaluates every valid combination via {@link #verify}.
     */
    public static RecoverySolveResult solveBruteForceOracle(RecoveryProblem problem, int topK) {
        long t0 = System.nanoTime();
        int kLim = Math.max(1, Math.min(3, topK));
        var tasks = problem.tasks();
        var bestBySig = new LinkedHashMap<String, RecoverySolution>();
        var current = new LinkedHashMap<String, String>(tasks.size());
        var apptById = new HashMap<String, RecoveryAppointment>();
        for (var a : problem.appointments()) apptById.put(a.appointmentId(), a);

        dfsOracle(problem, tasks, 0, current, apptById, bestBySig);

        var sorted = new ArrayList<>(bestBySig.values());
        sorted.sort(Comparator.comparing(RecoverySolution::objective).thenComparing(RecoverySolution::changeSignature));
        var top = sorted.size() > kLim ? List.copyOf(sorted.subList(0, kLim)) : List.copyOf(sorted);
        long elapsed = System.nanoTime() - t0;
        RecoveryStatus st = top.isEmpty() ? RecoveryStatus.DOMAIN_INFEASIBLE : RecoveryStatus.OPTIMAL;
        return new RecoverySolveResult(problem.domainId(), st, true, top.isEmpty() ? 0 : 7, elapsed, "ORACLE_EXHAUSTIVE", top, 0, 0);
    }

    private static void dfsOracle(
        RecoveryProblem problem, List<RecoveryTask> tasks, int idx,
        Map<String, String> chosen, Map<String, RecoveryAppointment> apptById,
        Map<String, RecoverySolution> bestBySig
    ) {
        if (idx == tasks.size()) {
            // Infer unresolved appointment set from chosen sentinels on movable tasks + forced unresolved
            var unres = new TreeSet<String>();
            for (var a : problem.appointments()) {
                if (a.forceUnresolved()) unres.add(a.appointmentId());
            }
            for (var t : tasks) {
                if (t.frozen()) continue;
                String cid = chosen.get(t.taskId());
                for (var o : t.options()) {
                    if (o.choiceId().equals(cid) && o.originalSentinel()) {
                        unres.add(t.appointmentId());
                    }
                }
            }
            var probe = new RecoverySolution(Map.copyOf(chosen), Set.copyOf(unres), null, "");
            var ver = verify(problem, probe);
            if (ver.valid()) {
                String sig = computeChangeSignature(chosen, unres);
                var sol = new RecoverySolution(Map.copyOf(chosen), Set.copyOf(unres), ver.recomputedObjective(), sig);
                bestBySig.merge(sig, sol, (a, b) -> a.objective().compareTo(b.objective()) <= 0 ? a : b);
            }
            return;
        }
        RecoveryTask t = tasks.get(idx);
        for (var o : t.options()) {
            chosen.put(t.taskId(), o.choiceId());
            dfsOracle(problem, tasks, idx + 1, chosen, apptById, bestBySig);
        }
        chosen.remove(t.taskId());
    }
}
