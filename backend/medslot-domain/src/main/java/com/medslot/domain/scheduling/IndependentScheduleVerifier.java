package com.medslot.domain.scheduling;

import com.medslot.domain.scheduling.FiniteOrderModel.*;
import java.time.LocalDate;
import java.util.*;

/**
 * Independent schedule verifier & metric recomputer (D-M03-04 §6).
 * Never shares conflict tables or solver feasibility flags; checks every hard constraint from scratch.
 */
public final class IndependentScheduleVerifier {
    public record VerificationResult(boolean valid, List<String> violations, LexObjective objective) {}

    private IndependentScheduleVerifier() {}

    public static VerificationResult verify(OrderProblem problem, Map<String, CandidateOption> chosen) {
        var violations = new ArrayList<String>();
        if (problem == null || chosen == null) {
            return new VerificationResult(false, List.of("null problem or solution"), null);
        }

        // 1. All tasks covered with valid options from their declared domains
        var optionLookup = new HashMap<String, Map<String, CandidateOption>>();
        for (TaskSpec t : problem.tasks()) {
            var byId = new HashMap<String, CandidateOption>();
            for (CandidateOption opt : t.options()) byId.put(opt.choiceId(), opt);
            optionLookup.put(t.taskId(), byId);
        }
        if (chosen.size() != problem.tasks().size()) {
            violations.add("task count mismatch: expected " + problem.tasks().size() + ", got " + chosen.size());
        }
        var verifiedChoices = new ArrayList<CandidateOption>(problem.tasks().size());
        for (TaskSpec t : problem.tasks()) {
            CandidateOption opt = chosen.get(t.taskId());
            if (opt == null) {
                violations.add("missing task: " + t.taskId());
                continue;
            }
            CandidateOption domainOpt = optionLookup.getOrDefault(t.taskId(), Map.of()).get(opt.choiceId());
            if (domainOpt == null || !domainOpt.equals(opt)) {
                violations.add("choice not in task domain: " + t.taskId() + "/" + opt.choiceId());
                continue;
            }
            if (opt.startUs() < problem.hardWindowStartUs() || opt.endUs() > problem.hardWindowEndUs()) {
                violations.add("service outside hard window: " + t.taskId());
            }
            verifiedChoices.add(opt);
        }
        if (!violations.isEmpty()) {
            return new VerificationResult(false, List.copyOf(violations), null);
        }

        // 2. DAG prerequisite edges + minGapUs
        for (DagEdge edge : problem.edges()) {
            CandidateOption from = chosen.get(edge.fromTaskId());
            CandidateOption to = chosen.get(edge.toTaskId());
            if (from == null || to == null) {
                violations.add("DAG references unknown task: " + edge);
            } else if (Math.addExact(from.endUs(), edge.minGapUs()) > to.startUs()) {
                violations.add("DAG violated: " + edge.fromTaskId() + "->" + edge.toTaskId());
            }
        }

        // 3. Strict same-day check
        if (problem.strictSameDay() && !verifiedChoices.isEmpty()) {
            LocalDate firstDay = verifiedChoices.getFirst().serviceStartDay();
            for (CandidateOption opt : verifiedChoices) {
                if (!firstDay.equals(opt.serviceStartDay())) {
                    violations.add("strictSameDay violated: " + opt.taskId());
                }
            }
        }

        // 4. Patient & concrete unit half-open non-overlap
        for (int i = 0; i < verifiedChoices.size(); i++) {
            CandidateOption a = verifiedChoices.get(i);
            for (int j = i + 1; j < verifiedChoices.size(); j++) {
                CandidateOption b = verifiedChoices.get(j);
                if (a.patientSpan().overlaps(b.patientSpan())) {
                    violations.add("patient overlap: " + a.taskId() + " & " + b.taskId());
                }
                for (var ue : a.unitSpans().entrySet()) {
                    IntervalMicros bSpan = b.unitSpans().get(ue.getKey());
                    if (bSpan != null && ue.getValue().overlaps(bSpan)) {
                        violations.add("unit overlap on " + ue.getKey() + ": " + a.taskId() + " & " + b.taskId());
                    }
                }
            }
        }

        // 5. Joint stock & general quota balances (missing != 0!)
        var usedByBucket = new HashMap<String, Long>();
        for (CandidateOption opt : verifiedChoices) {
            for (var q : opt.quantityDemands().entrySet()) {
                usedByBucket.merge(q.getKey(), q.getValue(), Math::addExact);
            }
        }
        for (var e : usedByBucket.entrySet()) {
            Long bal = problem.quantityBalances().get(e.getKey());
            if (bal == null) {
                violations.add("missing quantity balance for bucket: " + e.getKey());
            } else if (e.getValue() > bal) {
                violations.add("quantity exceeded for bucket " + e.getKey() + ": " + e.getValue() + " > " + bal);
            }
        }

        // 5b. Waitlist release-touch witness and strict improvement constraints (§8.2, §8.4)
        WaitlistSolveSpec ws = problem.waitlistSpec();
        if (ws != null) {
            // Release touch: at least one chosen option in witnessChoiceIds OR at least one bucket meets threshold
            boolean touched = false;
            if (!ws.hasTouchConstraint()) {
                violations.add("waitlist release touch impossible: empty witness set and empty bucket thresholds");
            } else {
                for (CandidateOption opt : verifiedChoices) {
                    if (ws.witnessChoiceIds().contains(opt.choiceId())) {
                        touched = true;
                        break;
                    }
                }
                if (!touched) {
                    for (var be : ws.releaseBucketThresholds().entrySet()) {
                        long used = usedByBucket.getOrDefault(be.getKey(), 0L);
                        if (used >= be.getValue()) {
                            touched = true;
                            break;
                        }
                    }
                }
                if (!touched) {
                    violations.add("waitlist release touch witness violated");
                }
            }

            // Strict improvement (EARLIER / BETTER)
            ImprovementSpec imp = ws.improvement();
            if (imp != null && imp.mode() == ImprovementMode.EARLIER) {
                boolean anyStrictlyEarlier = false;
                for (var te : imp.oldStartUsByTask().entrySet()) {
                    CandidateOption opt = chosen.get(te.getKey());
                    if (opt == null) {
                        violations.add("EARLIER missing target task: " + te.getKey());
                    } else if (opt.startUs() > te.getValue()) {
                        violations.add("EARLIER violated (later start) for " + te.getKey()
                            + ": " + opt.startUs() + " > " + te.getValue());
                    } else if (opt.startUs() < te.getValue()) {
                        anyStrictlyEarlier = true;
                    }
                }
                if (!anyStrictlyEarlier) {
                    violations.add("EARLIER violated: no target task strictly earlier");
                }
            } else if (imp != null && imp.mode() == ImprovementMode.BETTER) {
                BetterMetrics bm = computeBetterMetrics(verifiedChoices, imp.fixedMaxServiceEndUs(), imp.fixedPatientSpans());
                boolean improved = bm.softPenaltyP() < imp.oldSoftPenaltyP0()
                    || (bm.softPenaltyP() == imp.oldSoftPenaltyP0() && bm.maxServiceEndUsH() < imp.oldMaxServiceEndUsH0())
                    || (bm.softPenaltyP() == imp.oldSoftPenaltyP0()
                        && bm.maxServiceEndUsH() == imp.oldMaxServiceEndUsH0()
                        && bm.patientGapUsW() < imp.oldPatientGapUsW0());
                if (!improved) {
                    violations.add("BETTER violated: (" + bm.softPenaltyP() + "," + bm.maxServiceEndUsH() + ","
                        + bm.patientGapUsW() + ") not strictly better than (" + imp.oldSoftPenaltyP0() + ","
                        + imp.oldMaxServiceEndUsH0() + "," + imp.oldPatientGapUsW0() + ")");
                }
            }
        }

        if (!violations.isEmpty()) {
            return new VerificationResult(false, List.copyOf(violations), null);
        }

        // 6. Independently recompute lexicographic objective (D, P, W, H)
        LexObjective obj = computeObjective(verifiedChoices);
        return new VerificationResult(true, List.of(), obj);
    }

    public record BetterMetrics(int softPenaltyP, long maxServiceEndUsH, long patientGapUsW) {}

    /**
     * Computes exact §8.4 BETTER comparison tuple (P, H, W) over the complete comparable set (movable + fixed):
     * - P: sum of non-negative softPenalty of movable targets
     * - H: latest service end (max of fixedMaxServiceEndUs and movable endUs)
     * - W: sum of positive gaps between consecutive patient spans sorted by patientSpan.startUs
     */
    public static BetterMetrics computeBetterMetrics(
        Collection<CandidateOption> movableChoices,
        long fixedMaxServiceEndUs,
        List<IntervalMicros> fixedPatientSpans
    ) {
        int p = 0;
        long maxEnd = fixedMaxServiceEndUs;
        var allPatientSpans = new ArrayList<IntervalMicros>(
            movableChoices.size() + (fixedPatientSpans == null ? 0 : fixedPatientSpans.size()));
        if (fixedPatientSpans != null) allPatientSpans.addAll(fixedPatientSpans);
        for (CandidateOption c : movableChoices) {
            p = Math.addExact(p, c.softPenalty());
            if (c.endUs() > maxEnd) maxEnd = c.endUs();
            allPatientSpans.add(c.patientSpan());
        }
        allPatientSpans.sort(Comparator.comparingLong(IntervalMicros::startUs).thenComparingLong(IntervalMicros::endUs));
        long totalGap = 0L;
        for (int i = 0; i + 1 < allPatientSpans.size(); i++) {
            long gap = Math.subtractExact(allPatientSpans.get(i + 1).startUs(), allPatientSpans.get(i).endUs());
            if (gap > 0L) totalGap = Math.addExact(totalGap, gap);
        }
        return new BetterMetrics(p, maxEnd, totalGap);
    }

    public static LexObjective computeObjective(Collection<CandidateOption> choices) {
        if (choices.isEmpty()) return new LexObjective(0, 0, 0L, 0L);
        var days = new HashSet<LocalDate>();
        int penalty = 0;
        long minStart = Long.MAX_VALUE;
        long maxEnd = Long.MIN_VALUE;
        var ordered = new ArrayList<>(choices);
        ordered.sort(Comparator.comparingLong(CandidateOption::startUs).thenComparing(CandidateOption::taskId));
        for (CandidateOption c : ordered) {
            days.add(c.serviceStartDay());
            penalty = Math.addExact(penalty, c.softPenalty());
            if (c.startUs() < minStart) minStart = c.startUs();
            if (c.endUs() > maxEnd) maxEnd = c.endUs();
        }
        long sameDayIdle = 0L;
        for (int i = 0; i + 1 < ordered.size(); i++) {
            CandidateOption cur = ordered.get(i);
            CandidateOption nxt = ordered.get(i + 1);
            // Overnight gaps across different days do NOT count as same-day idle (§5).
            if (cur.serviceEndDay().equals(nxt.serviceStartDay())) {
                long gap = Math.subtractExact(nxt.startUs(), cur.endUs());
                if (gap > 0) sameDayIdle = Math.addExact(sameDayIdle, gap);
            }
        }
        long makespan = Math.subtractExact(maxEnd, minStart);
        return new LexObjective(days.size(), penalty, sameDayIdle, makespan);
    }
}
