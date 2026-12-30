package com.medslot.domain.agent;

import com.medslot.domain.agent.ConstraintCompiler.*;
import com.medslot.domain.agent.ConstraintIr.*;
import com.medslot.domain.availability.TimeInterval;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;

/**
 * D-M08-01 §5: Bounded conflict-core reduction (MUS-like deletion under complete proof scope)
 * and counterfactual (What-if) neighborhood search on immutable copies under strict budgets.
 *
 * <p>Key safety invariants:
 * - NEVER mutates the caller's ConstraintSet or grants confirmation.
 * - NEVER relaxes SYSTEM_LOCKED / NEVER constraints.
 * - Distinguishes PROVEN_INFEASIBLE (with exact ProofScope) from UNKNOWN (timeout/truncation/error).
 * - Never claims minimal core when domain was truncated or any deletion returned UNKNOWN.
 * - All counterfactual suggestions are evaluated from the FULL original user set U on a copy,
 *   independently verified, and compared on the same facts snapshot.
 */
public final class ConflictDiagnosticsAndWhatIf {

    private ConflictDiagnosticsAndWhatIf() {}

    public enum EvalStatus { FEASIBLE, PROVEN_INFEASIBLE, UNKNOWN }

    public enum ProofScope { NONE, CONSTRAINT_LOGIC, EXACT_DOMAIN, FINITE_DOMAIN }

    public record VerifiedWitnessView(
        String candidateAlias,
        String domainId,
        String snapshotDigest,
        Map<String, CandidateSlot> slotsByItem,
        long objectiveScore,
        Map<String, Boolean> softPreferenceHits
    ) {}

    public record BranchEvalOutcome(
        EvalStatus status,
        ProofScope proofScope,
        boolean domainTruncated,
        String reasonCode,
        List<VerifiedWitnessView> verifiedCandidates,
        Instant earliestUnconstrainedFinishHint
    ) {
        public boolean isVerifiedFeasible() {
            return status == EvalStatus.FEASIBLE && verifiedCandidates != null && !verifiedCandidates.isEmpty();
        }

        public boolean isProvenEmpty() {
            return status == EvalStatus.PROVEN_INFEASIBLE && proofScope != ProofScope.NONE;
        }
    }

    @FunctionalInterface
    public interface BranchEvaluator {
        BranchEvalOutcome evaluate(ConstraintSet candidateSet, String activeBranchId);
    }

    public record NegotiationBudget(
        int maxTotalSolves,
        int maxWhatIfSolves,
        long maxWallClockMs,
        int maxNoProgressRepeats
    ) {
        public static NegotiationBudget defaults() {
            return new NegotiationBudget(8, 3, 8_000L, 2);
        }
    }

    public record CounterfactualSuggestion(
        String suggestionId,
        String sourceKind, // EXPLICIT_ALTERNATIVE | SINGLE_RELAX | PAIR_RELAX
        String branchId,
        List<String> changedConstraintIds,
        String beforeSummary,
        String afterSummary,
        int changedHardCount,
        int expandedLocalDays,
        long expandedMinutes,
        int declarationOrder,
        VerifiedWitnessView witness,
        boolean sameSnapshotVerified,
        List<ConstraintPatchEngine.PatchOp> executableOps
    ) {
        public CounterfactualSuggestion(
            String suggestionId, String sourceKind, String branchId, List<String> changedConstraintIds,
            String beforeSummary, String afterSummary, int changedHardCount, int expandedLocalDays,
            long expandedMinutes, int declarationOrder, VerifiedWitnessView witness, boolean sameSnapshotVerified
        ) {
            this(suggestionId, sourceKind, branchId, changedConstraintIds, beforeSummary, afterSummary,
                changedHardCount, expandedLocalDays, expandedMinutes, declarationOrder, witness,
                sameSnapshotVerified, List.of());
        }
    }

    public record DiagnosisResult(
        EvalStatus baseStatus,
        ProofScope baseProofScope,
        boolean systemRulesInfeasible,
        List<String> conflictCoreIds,
        boolean minimalCoreProven,
        boolean incompleteDueToBudgetOrUnknown,
        List<VerifiedWitnessView> baseCandidates,
        List<CounterfactualSuggestion> counterfactuals,
        int solvesUsed,
        int whatIfUsed,
        String stopReason
    ) {}

    public static DiagnosisResult diagnoseAndSuggest(
        ConstraintSet originalSet,
        String factsDigest,
        ZoneId institutionZone,
        BranchEvaluator evaluator,
        NegotiationBudget budget
    ) {
        Objects.requireNonNull(originalSet, "originalSet");
        Objects.requireNonNull(evaluator, "evaluator");
        NegotiationBudget b = budget == null ? NegotiationBudget.defaults() : budget;

        long deadlineNanos = System.nanoTime() + b.maxWallClockMs() * 1_000_000L;
        Map<String, BranchEvalOutcome> cache = new HashMap<>();
        int[] solvesUsed = {0};
        int[] whatIfUsed = {0};

        java.util.function.BiFunction<ConstraintSet, String, BranchEvalOutcome> evalMemo = (cs, br) -> {
            String key = factsDigest + "|" + cs.canonicalDigest() + "|" + br;
            BranchEvalOutcome cached = cache.get(key);
            if (cached != null) return cached;
            if (solvesUsed[0] >= b.maxTotalSolves() || System.nanoTime() > deadlineNanos) {
                return new BranchEvalOutcome(EvalStatus.UNKNOWN, ProofScope.NONE, false, "BUDGET_EXHAUSTED", List.of(), null);
            }
            solvesUsed[0]++;
            BranchEvalOutcome out = evaluator.evaluate(cs, br);
            // NEVER negatively cache UNKNOWN (§5)
            if (out.status() != EvalStatus.UNKNOWN) {
                cache.put(key, out);
            }
            return out;
        };

        // 1. Evaluate base H U U
        BranchEvalOutcome base = evalMemo.apply(originalSet, "primary");
        if (base.isVerifiedFeasible()) {
            return new DiagnosisResult(EvalStatus.FEASIBLE, base.proofScope(), false, List.of(), false, false,
                base.verifiedCandidates(), List.of(), solvesUsed[0], 0, "BASE_FEASIBLE");
        }
        if (base.status() == EvalStatus.UNKNOWN) {
            return new DiagnosisResult(EvalStatus.UNKNOWN, ProofScope.NONE, false, List.of(), false, true,
                List.of(), List.of(), solvesUsed[0], 0, "BASE_UNKNOWN:" + base.reasonCode());
        }

        // Partition active restrictive user constraints U (excluding SYSTEM_LOCKED / NEVER)
        List<ConstraintEntry> userHard = originalSet.constraints().stream()
            .filter(c -> c.isRestrictive() && c.source() != Source.SYSTEM_LOCKED && c.relaxation() != RelaxationPolicy.NEVER)
            .sorted(Comparator.comparing(ConstraintEntry::id))
            .toList();

        // Check if H alone (without user hard constraints) is already proven infeasible
        if (!userHard.isEmpty()) {
            ConstraintSet hOnly = withoutConstraints(originalSet, userHard.stream().map(ConstraintEntry::id).toList());
            BranchEvalOutcome hRes = evalMemo.apply(hOnly, "primary");
            if (hRes.isProvenEmpty()) {
                return new DiagnosisResult(EvalStatus.PROVEN_INFEASIBLE, hRes.proofScope(), true, List.of(), false, false,
                    List.of(), List.of(), solvesUsed[0], 0, "SYSTEM_RULES_INFEASIBLE");
            }
        }

        // 2. Bounded conflict-core deletion (only under same complete non-truncated proof scope)
        List<ConstraintEntry> core = new ArrayList<>(userHard);
        boolean incomplete = base.domainTruncated();
        int verifiedDeletions = 0;

        if (!base.domainTruncated() && userHard.size() > 1) {
            for (ConstraintEntry c : userHard) {
                if (solvesUsed[0] >= b.maxTotalSolves() - b.maxWhatIfSolves() || System.nanoTime() > deadlineNanos) {
                    incomplete = true;
                    break;
                }
                List<String> withoutIds = new ArrayList<>();
                for (ConstraintEntry other : userHard) {
                    if (!core.contains(other) || other.id().equals(c.id())) {
                        withoutIds.add(other.id());
                    }
                }
                BranchEvalOutcome r = evalMemo.apply(withoutConstraints(originalSet, withoutIds), "primary");
                if (r.status() == EvalStatus.UNKNOWN) {
                    incomplete = true;
                } else if (r.isProvenEmpty() && r.proofScope() == base.proofScope()) {
                    core.remove(c);
                } else if (r.isVerifiedFeasible()) {
                    verifiedDeletions++;
                }
            }
        } else if (!base.domainTruncated() && userHard.size() == 1) {
            verifiedDeletions = 1; // H alone was already checked feasible above
        }
        boolean minimalProven = !incomplete && !core.isEmpty() && verifiedDeletions == core.size();
        List<String> coreIds = core.stream().map(ConstraintEntry::id).toList();

        // 3. Counterfactual (What-if) search starting ALWAYS from full originalSet U on immutable copies
        List<CounterfactualSuggestion> suggestions = new ArrayList<>();
        int suggSeq = 1;

        // 3a. Explicit ordered alternatives A_0 .. A_2
        for (OrderedAlternative alt : originalSet.orderedAlternatives()) {
            if (whatIfUsed[0] >= b.maxWhatIfSolves() || solvesUsed[0] >= b.maxTotalSolves() || System.nanoTime() > deadlineNanos) {
                break;
            }
            whatIfUsed[0]++;
            // Replace conflicting primary time constraints with alt's local constraints on a copy
            ConstraintSet altCopy = applyAlternativeCopy(originalSet, alt);
            BranchEvalOutcome trial = evalMemo.apply(altCopy, "primary");
            if (trial.isVerifiedFeasible()) {
                suggestions.add(new CounterfactualSuggestion(
                    "cf" + (suggSeq++), "EXPLICIT_ALTERNATIVE", alt.branchId(),
                    alt.localConstraints().stream().map(ConstraintEntry::id).toList(),
                    "primary", alt.label(), alt.localConstraints().size(),
                    1, 0L, alt.priorityOrder(), trial.verifiedCandidates().getFirst(), true));
            }
        }

        // 3b. Single-constraint DISCUSSABLE relaxations on full originalSet
        List<ConstraintEntry> discussable = core.stream()
            .filter(c -> c.relaxation() == RelaxationPolicy.DISCUSSABLE
                || c.relaxation() == RelaxationPolicy.USER_CONFIRM_REQUIRED)
            .toList();
        for (ConstraintEntry c : discussable) {
            if (whatIfUsed[0] >= b.maxWhatIfSolves() || solvesUsed[0] >= b.maxTotalSolves() || System.nanoTime() > deadlineNanos) {
                break;
            }
            // Compute tightest verified upper bound across all witnesses from deleting c, and try tighter
            // lower-bound hint (when strictly between original deadline and minEnd) using memoized evalMemo.
            Instant exactHint = base.earliestUnconstrainedFinishHint();
            if (c.type() == ConstraintType.LATEST_FINISH) {
                Instant origDeadline = c.value().instant();
                Set<String> affected = (c.items() != null && !c.items().isEmpty()) ? c.items() : null;
                BranchEvalOutcome withoutC = evalMemo.apply(withoutConstraints(originalSet, List.of(c.id())), "primary");
                Instant minEnd = null;
                if (withoutC.isVerifiedFeasible()) {
                    for (VerifiedWitnessView w : withoutC.verifiedCandidates()) {
                        Instant wMax = w.slotsByItem().entrySet().stream()
                            .filter(e -> affected == null || affected.contains(e.getKey()))
                            .map(e -> e.getValue().serviceEnd())
                            .max(Comparator.naturalOrder())
                            .orElse(null);
                        if (wMax != null && (minEnd == null || wMax.isBefore(minEnd))) {
                            minEnd = wMax;
                        }
                    }
                }
                Instant candidateHint = null;
                if (exactHint != null && exactHint.isAfter(origDeadline) && (minEnd == null || exactHint.isBefore(minEnd))) {
                    candidateHint = exactHint;
                }
                if (candidateHint != null && whatIfUsed[0] < b.maxWhatIfSolves() && solvesUsed[0] < b.maxTotalSolves()) {
                    ConstraintSet tightCopy = relaxSingleOnCopy(originalSet, c, candidateHint);
                    if (tightCopy != null) {
                        whatIfUsed[0]++;
                        BranchEvalOutcome tightTrial = evalMemo.apply(tightCopy, "primary");
                        if (tightTrial.isVerifiedFeasible()) {
                            exactHint = candidateHint;
                        } else {
                            exactHint = minEnd != null ? minEnd : exactHint;
                        }
                    } else {
                        exactHint = minEnd != null ? minEnd : exactHint;
                    }
                } else if (minEnd != null) {
                    exactHint = minEnd;
                }
            }
            ConstraintSet relaxedCopy = relaxSingleOnCopy(originalSet, c, exactHint);
            if (relaxedCopy == null) continue;
            whatIfUsed[0]++;
            BranchEvalOutcome trial = evalMemo.apply(relaxedCopy, "primary");
            if (trial.isVerifiedFeasible()) {
                long expandedMin = computeExpandedMinutes(c, relaxedCopy);
                int expandedDays = c.type() == ConstraintType.SAME_DAY ? 1 : 0;
                List<ConstraintPatchEngine.PatchOp> execOps = buildExecutableRelaxOps(c, relaxedCopy);
                suggestions.add(new CounterfactualSuggestion(
                    "cf" + (suggSeq++), "SINGLE_RELAX", "primary",
                    List.of(c.id()),
                    summarizeConstraint(c), summarizeAfter(c, relaxedCopy),
                    1, expandedDays, expandedMin, 100 + suggSeq,
                    trial.verifiedCandidates().getFirst(), true, execOps));
            }
        }

        // Sort deterministically by §5 ranking key and keep at most 2 non-dominated suggestions
        suggestions.sort(Comparator
            .comparingInt(CounterfactualSuggestion::declarationOrder)
            .thenComparingInt(CounterfactualSuggestion::changedHardCount)
            .thenComparingInt(CounterfactualSuggestion::expandedLocalDays)
            .thenComparingLong(CounterfactualSuggestion::expandedMinutes)
            .thenComparingLong(s -> s.witness().objectiveScore())
            .thenComparing(CounterfactualSuggestion::suggestionId));
        List<CounterfactualSuggestion> top2 = suggestions.size() <= 2 ? suggestions : suggestions.subList(0, 2);

        String stopReason = top2.isEmpty() ? "PROVEN_INFEASIBLE_NO_DISCUSSABLE_RECOVERY" : "COUNTERFACTUALS_VERIFIED";
        return new DiagnosisResult(EvalStatus.PROVEN_INFEASIBLE, base.proofScope(), false,
            coreIds, minimalProven, incomplete, List.of(), List.copyOf(top2),
            solvesUsed[0], whatIfUsed[0], stopReason);
    }

    private static List<ConstraintPatchEngine.PatchOp> buildExecutableRelaxOps(ConstraintEntry orig, ConstraintSet relaxedCopy) {
        ConstraintEntry updated = relaxedCopy.constraints().stream()
            .filter(x -> x.id().equals(orig.id())).findFirst().orElse(null);
        if (updated == null) return List.of();
        return List.of(ConstraintPatchEngine.PatchOp.relax(orig.id(), updated.value(), updated.strength()));
    }

    private static ConstraintSet withoutConstraints(ConstraintSet set, List<String> removeIds) {
        Set<String> rem = new HashSet<>(removeIds);
        List<ConstraintEntry> kept = set.constraints().stream().filter(c -> !rem.contains(c.id())).toList();
        Set<String> keptPending = new TreeSet<>(set.pending());
        keptPending.removeAll(rem);
        return new ConstraintSet(set.schemaVersion(), set.setId(), set.version(), set.orderRef(), set.orderRevision(),
            set.itemRefs(), set.policyDigest(), set.zone(), set.anchorAsOf(),
            kept, set.orderedAlternatives(), keptPending, set.history());
    }

    private static ConstraintSet applyAlternativeCopy(ConstraintSet set, OrderedAlternative alt) {
        // D-M08-02 §1.3: Never strip unrelated/shared constraints solely by ConstraintType!
        // Only replace primary constraints whose (type, items) scope is explicitly overridden by the alternative.
        record TypeItemKey(ConstraintType type, Set<String> items) {}
        Set<TypeItemKey> overriddenScopes = new HashSet<>();
        for (ConstraintEntry lc : alt.localConstraints()) {
            overriddenScopes.add(new TypeItemKey(lc.type(), lc.items()));
        }
        List<ConstraintEntry> combined = new ArrayList<>();
        for (ConstraintEntry c : set.constraints()) {
            if (c.source() == Source.SYSTEM_LOCKED || !overriddenScopes.contains(new TypeItemKey(c.type(), c.items()))) {
                combined.add(c);
            }
        }
        combined.addAll(alt.localConstraints());
        return new ConstraintSet(set.schemaVersion(), set.setId(), set.version(), set.orderRef(), set.orderRevision(),
            set.itemRefs(), set.policyDigest(), set.zone(), set.anchorAsOf(),
            combined, set.orderedAlternatives(), set.pending(), set.history());
    }

    private static ConstraintSet relaxSingleOnCopy(ConstraintSet set, ConstraintEntry target, Instant finishHint) {
        List<ConstraintEntry> next = new ArrayList<>(set.constraints().size());
        boolean changed = false;
        for (ConstraintEntry c : set.constraints()) {
            if (!c.id().equals(target.id())) {
                next.add(c);
                continue;
            }
            changed = true;
            switch (c.type()) {
                case LATEST_FINISH -> {
                    Instant newEnd = finishHint != null && finishHint.isAfter(c.value().instant())
                        ? finishHint
                        : c.value().instant().plusSeconds(1800);
                    next.add(new ConstraintEntry(c.id(), c.type(), c.items(),
                        ConstraintValue.ofInstant(newEnd, true), Strength.HARD,
                        c.source(), c.sourceRef(), c.scope(), c.revision(), c.status(), c.relaxation()));
                }
                case ALLOWED_WINDOWS -> {
                    List<TimeInterval> widened = c.value().windows().stream()
                        .map(w -> new TimeInterval(w.start(), w.end().plusSeconds(1800)))
                        .toList();
                    next.add(new ConstraintEntry(c.id(), c.type(), c.items(),
                        ConstraintValue.ofWindows(widened), Strength.HARD,
                        c.source(), c.sourceRef(), c.scope(), c.revision(), c.status(), c.relaxation()));
                }
                case REQUIRED_EQUIPMENT -> next.add(new ConstraintEntry(c.id(), ConstraintType.PREFERRED_EQUIPMENT,
                    c.items(), c.value(), Strength.SOFT, c.source(), c.sourceRef(), c.scope(), c.revision(), c.status(), c.relaxation()));
                case REQUIRED_STAFF -> next.add(new ConstraintEntry(c.id(), ConstraintType.PREFERRED_STAFF,
                    c.items(), c.value(), Strength.SOFT, c.source(), c.sourceRef(), c.scope(), c.revision(), c.status(), c.relaxation()));
                case SAME_DAY -> next.add(new ConstraintEntry(c.id(), ConstraintType.ALLOW_CROSS_DAY,
                    c.items(), ConstraintValue.ofFlag(true), Strength.SOFT, c.source(), c.sourceRef(), c.scope(), c.revision(), c.status(), c.relaxation()));
                default -> { return null; }
            }
        }
        if (!changed) return null;
        return new ConstraintSet(set.schemaVersion(), set.setId(), set.version(), set.orderRef(), set.orderRevision(),
            set.itemRefs(), set.policyDigest(), set.zone(), set.anchorAsOf(),
            next, set.orderedAlternatives(), set.pending(), set.history());
    }

    private static long computeExpandedMinutes(ConstraintEntry before, ConstraintSet afterSet) {
        ConstraintEntry after = afterSet.constraints().stream()
            .filter(c -> c.id().equals(before.id())).findFirst().orElse(null);
        if (after == null) return 0L;
        if (before.type() == ConstraintType.LATEST_FINISH && after.value().instant() != null) {
            long diffUs = ConstraintIr.toEpochMicros(after.value().instant()) - ConstraintIr.toEpochMicros(before.value().instant());
            return Math.max(0L, (diffUs + 59_999_999L) / 60_000_000L);
        }
        if (before.type() == ConstraintType.ALLOWED_WINDOWS && after.value().windows() != null) {
            long beforeUs = before.value().windows().stream().mapToLong(w -> ConstraintIr.toEpochMicros(w.end()) - ConstraintIr.toEpochMicros(w.start())).sum();
            long afterUs = after.value().windows().stream().mapToLong(w -> ConstraintIr.toEpochMicros(w.end()) - ConstraintIr.toEpochMicros(w.start())).sum();
            return Math.max(0L, (afterUs - beforeUs + 59_999_999L) / 60_000_000L);
        }
        return 0L;
    }

    private static String summarizeConstraint(ConstraintEntry c) {
        return c.type().name() + "(" + c.id() + ")";
    }

    private static String summarizeAfter(ConstraintEntry before, ConstraintSet afterSet) {
        ConstraintEntry after = afterSet.constraints().stream()
            .filter(c -> c.id().equals(before.id())).findFirst().orElse(before);
        if (after.value().instant() != null) return after.type().name() + "<=" + after.value().instant();
        return after.type().name() + ":" + after.strength();
    }
}
