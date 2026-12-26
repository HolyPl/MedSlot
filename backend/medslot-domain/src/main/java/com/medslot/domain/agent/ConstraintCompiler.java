package com.medslot.domain.agent;

import com.medslot.domain.agent.ConstraintIr.*;
import com.medslot.domain.availability.TimeInterval;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

/**
 * D-M08-01 §4: Deterministic Constraint IR compiler, bidirectional DAG propagator,
 * and independent IR-level candidate replay verifier.
 *
 * <p>Exact microsecond closed start intervals [a, b - d_i] preserve single points (a == b - d_i)
 * and strict upper bounds (L - 1us). Explicit empty intersections return PROVEN_INFEASIBLE
 * with exact evidence rather than silently passing empty sets as "unrestricted".
 */
public final class ConstraintCompiler {

    private ConstraintCompiler() {}

    /** Closed microsecond interval [minStartUs, maxStartUs] (inclusive on both ends; min == max is a valid single point). */
    public record ClosedStartSpan(long minStartUs, long maxStartUs) implements Comparable<ClosedStartSpan> {
        public ClosedStartSpan {
            if (minStartUs > maxStartUs) {
                throw new IllegalArgumentException("empty closed span: " + minStartUs + " > " + maxStartUs);
            }
        }

        public boolean contains(long startUs) {
            return startUs >= minStartUs && startUs <= maxStartUs;
        }

        @Override
        public int compareTo(ClosedStartSpan o) {
            int c = Long.compare(minStartUs, o.minStartUs);
            return c != 0 ? c : Long.compare(maxStartUs, o.maxStartUs);
        }
    }

    public record DagEdge(String fromItem, String toItem, long minGapUs) {
        public DagEdge {
            Objects.requireNonNull(fromItem);
            Objects.requireNonNull(toItem);
            if (minGapUs < 0) throw new IllegalArgumentException("minGapUs < 0");
        }
    }

    public record CompileContext(
        Map<String, Long> serviceDurationUsByItem,
        List<DagEdge> dagEdges,
        TimeInterval baseWindow,
        ZoneId institutionZone
    ) {
        public CompileContext {
            serviceDurationUsByItem = Map.copyOf(serviceDurationUsByItem);
            dagEdges = dagEdges == null ? List.of() : List.copyOf(dagEdges);
            Objects.requireNonNull(baseWindow, "baseWindow");
            Objects.requireNonNull(institutionZone, "institutionZone");
        }
    }

    public record CompiledBranch(
        String branchId,
        boolean feasible,
        String conflictCode,
        String conflictDetail,
        Set<String> conflictingConstraintIds,
        Map<String, List<ClosedStartSpan>> feasibleStartSpansByItem,
        Map<String, List<TimeInterval>> serviceWindowsByItem,
        Map<String, Set<String>> requiredEquipmentByItem,
        Map<String, Set<String>> requiredStaffByItem,
        Map<String, Set<String>> preferredEquipmentByItem,
        Map<String, Set<String>> preferredStaffByItem,
        Map<String, List<TimeInterval>> preferredWindowsByItem,
        Instant latestServiceEnd,
        boolean latestServiceEndInclusive,
        boolean sameDayRequired,
        boolean allowCrossDay
    ) {}

    /**
     * Compiles {@code set} (optionally augmented with local constraints of {@code activeBranchId},
     * never flattening alternatives into OR) into exact per-item closed start domains + DAG bounds.
     */
    public static CompiledBranch compile(ConstraintSet set, CompileContext ctx, String activeBranchId) {
        Objects.requireNonNull(set, "set");
        Objects.requireNonNull(ctx, "ctx");

        List<ConstraintEntry> activeEntries = new ArrayList<>();
        for (ConstraintEntry c : set.constraints()) {
            if (c.isActive()) activeEntries.add(c);
        }
        String branchLabel = "primary";
        if (activeBranchId != null && !"primary".equals(activeBranchId)) {
            OrderedAlternative alt = set.orderedAlternatives().stream()
                .filter(a -> a.branchId().equals(activeBranchId))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown branchId: " + activeBranchId));
            branchLabel = alt.branchId();
            for (ConstraintEntry lc : alt.localConstraints()) {
                if (lc.isActive()) activeEntries.add(lc);
            }
        }

        long baseStartUs = ConstraintIr.toEpochMicros(ctx.baseWindow().start());
        long baseEndUs = ConstraintIr.toEpochMicros(ctx.baseWindow().end());

        // 1. Initialize per-item start domains from baseWindow [baseStartUs, baseEndUs - d_i]
        Map<String, List<ClosedStartSpan>> startSpans = new LinkedHashMap<>();
        Map<String, List<TimeInterval>> serviceWindows = new LinkedHashMap<>();
        Map<String, Set<String>> reqEq = new LinkedHashMap<>();
        Map<String, Set<String>> reqSt = new LinkedHashMap<>();
        Map<String, Set<String>> prefEq = new LinkedHashMap<>();
        Map<String, Set<String>> prefSt = new LinkedHashMap<>();
        Map<String, List<TimeInterval>> prefWin = new LinkedHashMap<>();
        Set<String> contributingIds = new LinkedHashSet<>();

        for (String item : set.itemRefs()) {
            Long d = ctx.serviceDurationUsByItem().get(item);
            if (d == null || d <= 0) {
                return infeasible(branchLabel, "MISSING_ITEM_DURATION", "Missing duration for " + item, Set.of());
            }
            if (baseEndUs - d < baseStartUs) {
                return infeasible(branchLabel, "BASE_WINDOW_TOO_SHORT", "Base window shorter than service duration of " + item, Set.of());
            }
            startSpans.put(item, List.of(new ClosedStartSpan(baseStartUs, baseEndUs - d)));
            serviceWindows.put(item, List.of(ctx.baseWindow()));
        }

        boolean sameDayReq = false;
        boolean allowCrossDay = true;
        boolean explicitSameDayTrue = false;
        boolean explicitSameDayFalse = false;
        Long globalLatestFinishUs = null;
        boolean globalLatestInclusive = true;

        // 2. Apply all active restrictive constraints (HARD + PENDING; never omit PENDING to widen!)
        for (ConstraintEntry c : activeEntries) {
            if (!c.isRestrictive()) {
                // Collect SOFT preferences without ever narrowing hard domain
                if (c.strength() == Strength.SOFT) {
                    switch (c.type()) {
                        case PREFERRED_EQUIPMENT -> {
                            for (String it : c.items()) {
                                prefEq.computeIfAbsent(it, k -> new TreeSet<>()).addAll(c.value().resourceAliases());
                            }
                        }
                        case PREFERRED_STAFF -> {
                            for (String it : c.items()) {
                                prefSt.computeIfAbsent(it, k -> new TreeSet<>()).addAll(c.value().resourceAliases());
                            }
                        }
                        case PREFERRED_WINDOWS -> {
                            List<TimeInterval> norm = ConstraintIr.normalizeWindows(c.value().windows());
                            for (String it : c.items()) {
                                prefWin.computeIfAbsent(it, k -> new ArrayList<>()).addAll(norm);
                            }
                        }
                        case LATEST_FINISH -> {
                            // Soft latest finish maps to preferred service window [baseStart, L]
                            long lUs = ConstraintPatchEngine.effectiveUpperUs(c.value());
                            if (lUs > baseStartUs) {
                                TimeInterval pw = new TimeInterval(ctx.baseWindow().start(), ConstraintIr.fromEpochMicros(lUs));
                                for (String it : c.items()) {
                                    prefWin.computeIfAbsent(it, k -> new ArrayList<>()).add(pw);
                                }
                            }
                        }
                        default -> {}
                    }
                }
                continue;
            }

            contributingIds.add(c.id());
            switch (c.type()) {
                case ALLOWED_WINDOWS -> {
                    List<TimeInterval> norm = ConstraintIr.normalizeWindows(c.value().windows());
                    for (String it : c.items()) {
                        long d = ctx.serviceDurationUsByItem().get(it);
                        List<ClosedStartSpan> candStarts = windowsToClosedStarts(norm, d);
                        List<ClosedStartSpan> inter = intersectClosed(startSpans.get(it), candStarts);
                        if (inter.isEmpty()) {
                            return infeasible(branchLabel, "EMPTY_TIME_WINDOW_INTERSECTION",
                                "Item " + it + " has empty feasible start window after constraint " + c.id(), contributingIds);
                        }
                        startSpans.put(it, inter);
                        serviceWindows.put(it, intersectHalfOpen(serviceWindows.get(it), norm));
                    }
                }
                case LATEST_FINISH -> {
                    long effUpperUs = ConstraintPatchEngine.effectiveUpperUs(c.value());
                    if (c.items().containsAll(set.itemRefs())) {
                        if (globalLatestFinishUs == null || effUpperUs < globalLatestFinishUs) {
                            globalLatestFinishUs = effUpperUs;
                            globalLatestInclusive = Boolean.TRUE.equals(c.value().inclusive());
                        }
                    }
                    for (String it : c.items()) {
                        long d = ctx.serviceDurationUsByItem().get(it);
                        long maxStart = effUpperUs - d;
                        if (maxStart < baseStartUs) {
                            return infeasible(branchLabel, "LATEST_FINISH_BEFORE_START",
                                "Item " + it + " cannot finish by constraint " + c.id(), contributingIds);
                        }
                        List<ClosedStartSpan> inter = intersectClosed(startSpans.get(it),
                            List.of(new ClosedStartSpan(baseStartUs, maxStart)));
                        if (inter.isEmpty()) {
                            return infeasible(branchLabel, "EMPTY_TIME_WINDOW_INTERSECTION",
                                "Item " + it + " violates LATEST_FINISH " + c.id(), contributingIds);
                        }
                        startSpans.put(it, inter);
                    }
                }
                case EARLIEST_START -> {
                    long effLowerUs = ConstraintPatchEngine.effectiveLowerUs(c.value());
                    for (String it : c.items()) {
                        long d = ctx.serviceDurationUsByItem().get(it);
                        long maxPossible = baseEndUs - d;
                        if (effLowerUs > maxPossible) {
                            return infeasible(branchLabel, "EARLIEST_START_AFTER_WINDOW",
                                "Item " + it + " earliest start exceeds window under " + c.id(), contributingIds);
                        }
                        List<ClosedStartSpan> inter = intersectClosed(startSpans.get(it),
                            List.of(new ClosedStartSpan(effLowerUs, maxPossible)));
                        if (inter.isEmpty()) {
                            return infeasible(branchLabel, "EMPTY_TIME_WINDOW_INTERSECTION",
                                "Item " + it + " violates EARLIEST_START " + c.id(), contributingIds);
                        }
                        startSpans.put(it, inter);
                    }
                }
                case REQUIRED_EQUIPMENT -> {
                    for (String it : c.items()) {
                        Set<String> existing = reqEq.get(it);
                        if (existing == null) {
                            reqEq.put(it, new TreeSet<>(c.value().resourceAliases()));
                        } else {
                            Set<String> inter = new TreeSet<>(existing);
                            inter.retainAll(c.value().resourceAliases());
                            if (inter.isEmpty()) {
                                return infeasible(branchLabel, "EMPTY_EQUIPMENT_INTERSECTION",
                                    "Contradictory required equipment for " + it + " at " + c.id(), contributingIds);
                            }
                            reqEq.put(it, inter);
                        }
                    }
                }
                case REQUIRED_STAFF -> {
                    for (String it : c.items()) {
                        Set<String> existing = reqSt.get(it);
                        if (existing == null) {
                            reqSt.put(it, new TreeSet<>(c.value().resourceAliases()));
                        } else {
                            Set<String> inter = new TreeSet<>(existing);
                            inter.retainAll(c.value().resourceAliases());
                            if (inter.isEmpty()) {
                                return infeasible(branchLabel, "EMPTY_STAFF_INTERSECTION",
                                    "Contradictory required staff for " + it + " at " + c.id(), contributingIds);
                            }
                            reqSt.put(it, inter);
                        }
                    }
                }
                case SAME_DAY -> {
                    if (Boolean.TRUE.equals(c.value().flag())) {
                        sameDayReq = true;
                        allowCrossDay = false;
                        explicitSameDayTrue = true;
                    } else {
                        explicitSameDayFalse = true;
                    }
                }
                case ALLOW_CROSS_DAY -> {
                    if (Boolean.FALSE.equals(c.value().flag())) {
                        sameDayReq = true;
                        allowCrossDay = false;
                        explicitSameDayTrue = true;
                    } else {
                        explicitSameDayFalse = true;
                    }
                }
                default -> {}
            }
        }

        if (explicitSameDayTrue && explicitSameDayFalse) {
            return infeasible(branchLabel, "CONTRADICTORY_SAME_DAY",
                "Conflicting SAME_DAY and ALLOW_CROSS_DAY hard constraints", contributingIds);
        }

        // 3. Bidirectional DAG propagation with projection onto exact closed start spans
        if (!ctx.dagEdges().isEmpty()) {
            List<String> topo = topologicalSort(set.itemRefs(), ctx.dagEdges());
            if (topo == null) {
                return infeasible(branchLabel, "DAG_CYCLE", "Dependency graph contains a cycle", contributingIds);
            }
            // Forward pass: e_j = max(e_j, e_i + d_i + gap_ij)
            for (String u : topo) {
                List<ClosedStartSpan> uSpans = startSpans.get(u);
                if (uSpans.isEmpty()) {
                    return infeasible(branchLabel, "DAG_EMPTY_DOMAIN", "Item " + u + " domain empty", contributingIds);
                }
                long eU = uSpans.getFirst().minStartUs();
                long dU = ctx.serviceDurationUsByItem().get(u);
                for (DagEdge edge : ctx.dagEdges()) {
                    if (!edge.fromItem().equals(u)) continue;
                    String v = edge.toItem();
                    long minStartV = eU + dU + edge.minGapUs();
                    List<ClosedStartSpan> clipped = clipLower(startSpans.get(v), minStartV);
                    if (clipped.isEmpty()) {
                        return infeasible(branchLabel, "DAG_PRECEDENCE_CONFLICT",
                            "Forward DAG propagation emptied domain of " + v + " from " + u, contributingIds);
                    }
                    startSpans.put(v, clipped);
                }
            }
            // Backward pass: l_i = min(l_i, l_j - gap_ij - d_i)
            List<String> revTopo = new ArrayList<>(topo);
            Collections.reverse(revTopo);
            for (String v : revTopo) {
                List<ClosedStartSpan> vSpans = startSpans.get(v);
                if (vSpans.isEmpty()) {
                    return infeasible(branchLabel, "DAG_EMPTY_DOMAIN", "Item " + v + " domain empty", contributingIds);
                }
                long lV = vSpans.getLast().maxStartUs();
                for (DagEdge edge : ctx.dagEdges()) {
                    if (!edge.toItem().equals(v)) continue;
                    String u = edge.fromItem();
                    long dU = ctx.serviceDurationUsByItem().get(u);
                    long maxStartU = lV - edge.minGapUs() - dU;
                    List<ClosedStartSpan> clipped = clipUpper(startSpans.get(u), maxStartU);
                    if (clipped.isEmpty()) {
                        return infeasible(branchLabel, "DAG_PRECEDENCE_CONFLICT",
                            "Backward DAG propagation emptied domain of " + u + " from " + v, contributingIds);
                    }
                    startSpans.put(u, clipped);
                }
            }
        }

        // 4. Same-day feasibility quick check in institution ZoneId
        if (sameDayReq && set.itemRefs().size() > 1) {
            Set<LocalDate> commonDays = null;
            for (String it : set.itemRefs()) {
                Set<LocalDate> itemDays = coveredLocalDates(startSpans.get(it), ctx.institutionZone());
                if (commonDays == null) commonDays = new TreeSet<>(itemDays);
                else commonDays.retainAll(itemDays);
            }
            if (commonDays == null || commonDays.isEmpty()) {
                return infeasible(branchLabel, "SAME_DAY_NO_COMMON_LOCAL_DATE",
                    "No single institution local date covers all items", contributingIds);
            }
        }

        // Reconstruct tightest service windows [minStart, maxStart + d_i] (never double-shortened!)
        Map<String, List<TimeInterval>> tightServiceWins = new LinkedHashMap<>();
        for (String it : set.itemRefs()) {
            long d = ctx.serviceDurationUsByItem().get(it);
            List<TimeInterval> wins = new ArrayList<>();
            for (ClosedStartSpan sp : startSpans.get(it)) {
                wins.add(new TimeInterval(
                    ConstraintIr.fromEpochMicros(sp.minStartUs()),
                    ConstraintIr.fromEpochMicros(sp.maxStartUs() + d)));
            }
            tightServiceWins.put(it, ConstraintIr.normalizeWindows(wins));
        }

        Instant latestEnd = globalLatestFinishUs == null ? null : ConstraintIr.fromEpochMicros(globalLatestFinishUs);
        return new CompiledBranch(branchLabel, true, null, null, Set.of(),
            Collections.unmodifiableMap(startSpans),
            Collections.unmodifiableMap(tightServiceWins),
            toUnmodifiableSetMap(reqEq),
            toUnmodifiableSetMap(reqSt),
            toUnmodifiableSetMap(prefEq),
            toUnmodifiableSetMap(prefSt),
            Collections.unmodifiableMap(prefWin),
            latestEnd, globalLatestInclusive, sameDayReq, allowCrossDay);
    }

    // ---- Independent IR-level Candidate Replay Verifier (§4.3) ----

    public record CandidateSlot(
        String itemRef,
        Instant serviceStart,
        Instant serviceEnd,
        Set<String> equipmentAliases,
        Set<String> staffAliases
    ) {}

    public record IrReplayResult(
        boolean valid,
        List<String> hardViolations,
        Map<String, Boolean> softPreferenceHits
    ) {}

    /**
     * Independently replays EVERY active constraint in {@code set} (and optional active branch)
     * directly against a proposed schedule. Zero tolerance for missed hard constraints or wrong items.
     */
    public static IrReplayResult verifyCandidateAgainstIr(ConstraintSet set, String activeBranchId,
                                                          CompileContext ctx, Map<String, CandidateSlot> slotsByItem) {
        List<String> violations = new ArrayList<>();
        Map<String, Boolean> softHits = new LinkedHashMap<>();

        if (slotsByItem == null || !slotsByItem.keySet().equals(set.itemRefs())) {
            violations.add("ITEM_SET_MISMATCH");
            return new IrReplayResult(false, List.copyOf(violations), Map.of());
        }

        // Check service durations and DAG edges
        for (String it : set.itemRefs()) {
            CandidateSlot slot = slotsByItem.get(it);
            long expectedDur = ctx.serviceDurationUsByItem().getOrDefault(it, -1L);
            long actualDur = ConstraintIr.toEpochMicros(slot.serviceEnd()) - ConstraintIr.toEpochMicros(slot.serviceStart());
            if (actualDur != expectedDur) {
                violations.add("DURATION_MISMATCH:" + it);
            }
        }
        for (DagEdge e : ctx.dagEdges()) {
            CandidateSlot u = slotsByItem.get(e.fromItem());
            CandidateSlot v = slotsByItem.get(e.toItem());
            if (u != null && v != null) {
                long gap = ConstraintIr.toEpochMicros(v.serviceStart()) - ConstraintIr.toEpochMicros(u.serviceEnd());
                if (gap < e.minGapUs()) {
                    violations.add("DAG_VIOLATION:" + e.fromItem() + "->" + e.toItem());
                }
            }
        }

        List<ConstraintEntry> entries = new ArrayList<>();
        for (ConstraintEntry c : set.constraints()) if (c.isActive()) entries.add(c);
        if (activeBranchId != null && !"primary".equals(activeBranchId)) {
            set.orderedAlternatives().stream()
                .filter(a -> a.branchId().equals(activeBranchId))
                .findFirst()
                .ifPresent(a -> a.localConstraints().stream().filter(ConstraintEntry::isActive).forEach(entries::add));
        }

        for (ConstraintEntry c : entries) {
            boolean satisfied = evaluateSingleConstraint(c, slotsByItem, ctx.institutionZone());
            if (c.isRestrictive()) {
                if (!satisfied) {
                    violations.add("HARD_VIOLATION:" + c.id() + ":" + c.type());
                }
            } else if (c.strength() == Strength.SOFT) {
                softHits.put(c.id(), satisfied);
            }
        }
        return new IrReplayResult(violations.isEmpty(), List.copyOf(violations), Collections.unmodifiableMap(softHits));
    }

    private static boolean evaluateSingleConstraint(ConstraintEntry c, Map<String, CandidateSlot> slots, ZoneId zone) {
        return switch (c.type()) {
            case ALLOWED_WINDOWS, PREFERRED_WINDOWS -> {
                List<TimeInterval> norm = ConstraintIr.normalizeWindows(c.value().windows());
                for (String it : c.items()) {
                    CandidateSlot s = slots.get(it);
                    boolean inside = norm.stream().anyMatch(w -> !s.serviceStart().isBefore(w.start()) && !s.serviceEnd().isAfter(w.end()));
                    if (!inside) yield false;
                }
                yield true;
            }
            case LATEST_FINISH -> {
                long effUpper = ConstraintPatchEngine.effectiveUpperUs(c.value());
                for (String it : c.items()) {
                    if (ConstraintIr.toEpochMicros(slots.get(it).serviceEnd()) > effUpper) yield false;
                }
                yield true;
            }
            case EARLIEST_START -> {
                long effLower = ConstraintPatchEngine.effectiveLowerUs(c.value());
                for (String it : c.items()) {
                    if (ConstraintIr.toEpochMicros(slots.get(it).serviceStart()) < effLower) yield false;
                }
                yield true;
            }
            case SAME_DAY -> {
                if (!Boolean.TRUE.equals(c.value().flag())) yield true;
                LocalDate first = null;
                for (String it : c.items()) {
                    LocalDate d = slots.get(it).serviceStart().atZone(zone).toLocalDate();
                    if (first == null) first = d;
                    else if (!first.equals(d)) yield false;
                }
                yield true;
            }
            case ALLOW_CROSS_DAY -> {
                if (Boolean.TRUE.equals(c.value().flag())) yield true;
                LocalDate first = null;
                for (String it : c.items()) {
                    LocalDate d = slots.get(it).serviceStart().atZone(zone).toLocalDate();
                    if (first == null) first = d;
                    else if (!first.equals(d)) yield false;
                }
                yield true;
            }
            case REQUIRED_EQUIPMENT, PREFERRED_EQUIPMENT -> {
                for (String it : c.items()) {
                    boolean hit = slots.get(it).equipmentAliases().stream().anyMatch(c.value().resourceAliases()::contains);
                    if (!hit) yield false;
                }
                yield true;
            }
            case REQUIRED_STAFF, PREFERRED_STAFF -> {
                for (String it : c.items()) {
                    boolean hit = slots.get(it).staffAliases().stream().anyMatch(c.value().resourceAliases()::contains);
                    if (!hit) yield false;
                }
                yield true;
            }
        };
    }

    // ---- Interval Arithmetic Helpers ----

    static List<ClosedStartSpan> windowsToClosedStarts(List<TimeInterval> normWindows, long durationUs) {
        List<ClosedStartSpan> out = new ArrayList<>();
        for (TimeInterval w : normWindows) {
            long s = ConstraintIr.toEpochMicros(w.start());
            long e = ConstraintIr.toEpochMicros(w.end()) - durationUs;
            if (s <= e) {
                out.add(new ClosedStartSpan(s, e));
            }
        }
        return mergeClosed(out);
    }

    static List<ClosedStartSpan> intersectClosed(List<ClosedStartSpan> a, List<ClosedStartSpan> b) {
        List<ClosedStartSpan> out = new ArrayList<>();
        int i = 0, j = 0;
        while (i < a.size() && j < b.size()) {
            long lo = Math.max(a.get(i).minStartUs(), b.get(j).minStartUs());
            long hi = Math.min(a.get(i).maxStartUs(), b.get(j).maxStartUs());
            if (lo <= hi) out.add(new ClosedStartSpan(lo, hi));
            if (a.get(i).maxStartUs() < b.get(j).maxStartUs()) i++; else j++;
        }
        return out;
    }

    static List<ClosedStartSpan> mergeClosed(List<ClosedStartSpan> spans) {
        if (spans.isEmpty()) return List.of();
        List<ClosedStartSpan> sorted = spans.stream().sorted().toList();
        List<ClosedStartSpan> res = new ArrayList<>();
        ClosedStartSpan cur = sorted.getFirst();
        for (int i = 1; i < sorted.size(); i++) {
            ClosedStartSpan nx = sorted.get(i);
            if (nx.minStartUs() <= cur.maxStartUs()) {
                cur = new ClosedStartSpan(cur.minStartUs(), Math.max(cur.maxStartUs(), nx.maxStartUs()));
            } else {
                res.add(cur);
                cur = nx;
            }
        }
        res.add(cur);
        return List.copyOf(res);
    }

    static List<ClosedStartSpan> clipLower(List<ClosedStartSpan> spans, long minStartUs) {
        List<ClosedStartSpan> out = new ArrayList<>();
        for (ClosedStartSpan sp : spans) {
            if (sp.maxStartUs() < minStartUs) continue;
            out.add(new ClosedStartSpan(Math.max(sp.minStartUs(), minStartUs), sp.maxStartUs()));
        }
        return out;
    }

    static List<ClosedStartSpan> clipUpper(List<ClosedStartSpan> spans, long maxStartUs) {
        List<ClosedStartSpan> out = new ArrayList<>();
        for (ClosedStartSpan sp : spans) {
            if (sp.minStartUs() > maxStartUs) continue;
            out.add(new ClosedStartSpan(sp.minStartUs(), Math.min(sp.maxStartUs(), maxStartUs)));
        }
        return out;
    }

    private static List<TimeInterval> intersectHalfOpen(List<TimeInterval> a, List<TimeInterval> b) {
        List<TimeInterval> out = new ArrayList<>();
        for (TimeInterval ia : a) {
            for (TimeInterval ib : b) {
                Instant lo = ia.start().isAfter(ib.start()) ? ia.start() : ib.start();
                Instant hi = ia.end().isBefore(ib.end()) ? ia.end() : ib.end();
                if (lo.isBefore(hi)) out.add(new TimeInterval(lo, hi));
            }
        }
        return ConstraintIr.normalizeWindows(out);
    }

    private static Set<LocalDate> coveredLocalDates(List<ClosedStartSpan> spans, ZoneId zone) {
        Set<LocalDate> days = new TreeSet<>();
        for (ClosedStartSpan sp : spans) {
            LocalDate d = ConstraintIr.fromEpochMicros(sp.minStartUs()).atZone(zone).toLocalDate();
            LocalDate end = ConstraintIr.fromEpochMicros(sp.maxStartUs()).atZone(zone).toLocalDate();
            int guard = 0;
            while (!d.isAfter(end) && guard++ < 64) {
                days.add(d);
                d = d.plusDays(1);
            }
        }
        return days;
    }

    private static List<String> topologicalSort(Set<String> items, List<DagEdge> edges) {
        Map<String, Integer> indeg = new TreeMap<>();
        Map<String, List<String>> adj = new HashMap<>();
        for (String it : items) {
            indeg.put(it, 0);
            adj.put(it, new ArrayList<>());
        }
        for (DagEdge e : edges) {
            if (!indeg.containsKey(e.fromItem()) || !indeg.containsKey(e.toItem())) continue;
            adj.get(e.fromItem()).add(e.toItem());
            indeg.merge(e.toItem(), 1, Integer::sum);
        }
        PriorityQueue<String> q = new PriorityQueue<>();
        for (var entry : indeg.entrySet()) {
            if (entry.getValue() == 0) q.add(entry.getKey());
        }
        List<String> topo = new ArrayList<>(items.size());
        while (!q.isEmpty()) {
            String u = q.poll();
            topo.add(u);
            for (String v : adj.get(u)) {
                int rem = indeg.merge(v, -1, Integer::sum);
                if (rem == 0) q.add(v);
            }
        }
        return topo.size() == items.size() ? topo : null;
    }

    private static CompiledBranch infeasible(String branchId, String code, String detail, Set<String> ids) {
        return new CompiledBranch(branchId, false, code, detail, Set.copyOf(ids),
            Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), null, true, false, true);
    }

    private static Map<String, Set<String>> toUnmodifiableSetMap(Map<String, Set<String>> src) {
        Map<String, Set<String>> m = new LinkedHashMap<>();
        for (var e : src.entrySet()) m.put(e.getKey(), Collections.unmodifiableSet(e.getValue()));
        return Collections.unmodifiableMap(m);
    }
}
