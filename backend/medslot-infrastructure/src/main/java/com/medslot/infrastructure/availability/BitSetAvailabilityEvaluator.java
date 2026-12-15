package com.medslot.infrastructure.availability;

import com.medslot.domain.availability.BitSetTimeGrid;
import com.medslot.domain.availability.BitSetTimeGrid.DualStartMask;
import com.medslot.domain.availability.OffsetAvailability;
import com.medslot.domain.availability.OffsetAvailability.Requirement;
import com.medslot.domain.availability.OffsetAvailability.StartRange;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.infrastructure.availability.AvailabilityFacts.AuthorityFacts;
import com.medslot.infrastructure.availability.AvailabilitySnapshot.Snapshot;
import com.medslot.infrastructure.availability.InternalAvailabilityEvaluator.EvaluationResult;
import com.medslot.infrastructure.availability.UnitAvailabilityBaseline.UnitFreeResult;
import java.time.*;
import java.util.*;

/**
 * Request-scoped JVM BitSet availability evaluator with ALL/MAY dual-mask exact microsecond
 * recovery and bounded same-snapshot exact fallback (D-M03-02 §3–§4).
 *
 * <p>Strictly request-scoped and patient-private: never shares BitSets across requests, tenants,
 * snapshots, or patients. Reuses {@link InternalAvailabilityEvaluator} for combination legality,
 * substitutions, unit expansion, date slicing, and stock/quota filtering.
 */
public final class BitSetAvailabilityEvaluator {
    public static final long DEFAULT_DELTA_MICROS = 300_000_000L; // 5 minutes
    public static final long DEFAULT_MEMORY_CAP_BYTES = 32L * 1024L * 1024L; // 32 MiB

    public record Options(
        long deltaMicros,
        long memoryCapBytes,
        boolean injectMaskCorruption,
        boolean forceExactFallback
    ) {
        public static Options defaults() {
            return new Options(DEFAULT_DELTA_MICROS, DEFAULT_MEMORY_CAP_BYTES, false, false);
        }

        public static Options withDelta(long deltaMicros) {
            return new Options(deltaMicros, DEFAULT_MEMORY_CAP_BYTES, false, false);
        }
    }

    public record BitSetDiagnostics(
        UUID snapshotScopeId,
        long deltaMicros,
        int gridBits,
        int masksBuilt,
        int maskCacheHits,
        long estimatedMemoryBytes,
        long certainSlots,
        long uncertainSlots,
        long possibleSlots,
        long exactProbes,
        boolean fallbackTriggered,
        String fallbackReason,
        long buildNanos,
        long andRecoverNanos,
        long totalNanos
    ) {}

    public record BitSetEvaluationResult(
        EvaluationResult evaluation,
        BitSetDiagnostics diagnostics
    ) {}

    private record MaskKey(UUID snapshotScopeId, UUID tenantId, UUID patientId,
                           String subjectKey, Duration startOffset, Duration endOffset) {}
    private record CachedMask(DualStartMask mask, List<StartRange> exactRanges) {}

    private BitSetAvailabilityEvaluator() {}

    public static BitSetEvaluationResult evaluate(Snapshot snapshot, ResourceSearchRequest.Request request,
                                                  AuthorityFacts facts, SearchBudgets budgets,
                                                  UnitFreeResult precomputedFree, Options options) {
        long tStart = System.nanoTime();
        Options opt = options == null ? Options.defaults() : options;
        UUID scopeId = UUID.randomUUID();

        // Compute origin O = first policy day local midnight (UTC fallback if no policy zone).
        ZoneId primaryZone = snapshot.rulesByItem().values().stream()
            .map(r -> r.policy())
            .filter(Objects::nonNull)
            .map(p -> ZoneId.of(p.zoneId()))
            .findFirst()
            .orElse(ZoneOffset.UTC);
        Instant origin = request.windowStart().atZone(primaryZone).toLocalDate()
            .atStartOfDay(primaryZone).toInstant();

        // Fast-path fallback if forced or grid construction exceeds limits.
        if (opt.forceExactFallback()) {
            EvaluationResult exact = InternalAvailabilityEvaluator.evaluate(snapshot, request, facts, budgets, precomputedFree);
            return new BitSetEvaluationResult(exact, new BitSetDiagnostics(
                scopeId, opt.deltaMicros(), 0, 0, 0, 0, 0, 0, 0, 0,
                true, "FORCED_EXACT_FALLBACK", 0, 0, System.nanoTime() - tStart));
        }

        BitSetTimeGrid grid;
        try {
            grid = new BitSetTimeGrid(origin, opt.deltaMicros(), snapshot.readStart(), snapshot.readEnd());
        } catch (IllegalArgumentException | ArithmeticException ex) {
            EvaluationResult exact = InternalAvailabilityEvaluator.evaluate(snapshot, request, facts, budgets, precomputedFree);
            return new BitSetEvaluationResult(exact, new BitSetDiagnostics(
                scopeId, opt.deltaMicros(), 0, 0, 0, 0, 0, 0, 0, 0,
                true, "GRID_OUT_OF_BOUNDS:" + ex.getMessage(), 0, 0, System.nanoTime() - tStart));
        }

        // Per-mask bare data = 2 * ceil(N/64) * 8 bytes + overhead (~128 bytes).
        long bytesPerMask = 16L * grid.wordCount() + 128L;
        var maskCache = new HashMap<MaskKey, CachedMask>();
        long[] stats = new long[8]; // [0]=masksBuilt, [1]=cacheHits, [2]=memBytes, [3]=certain, [4]=uncertain, [5]=possible, [6]=probes, [7]=buildNanos
        long[] andRecoverNanos = {0L};
        boolean[] corruptedOnce = {false};

        try {
            InternalAvailabilityEvaluator.StartDomainStrategy bitSetStrategy = (key, requirements, window) -> {
                var masks = new ArrayList<DualStartMask>(requirements.size() + 1);
                var exactLists = new ArrayList<List<StartRange>>(requirements.size() + 1);

                // 1. Window constraint as an exact StartRange + DualStartMask
                long tb0 = System.nanoTime();
                var winList = List.of(window);
                var winMask = grid.buildDualStartMask(winList);
                stats[7] += (System.nanoTime() - tb0);
                masks.add(winMask);
                exactLists.add(winList);

                // 2. Per-subject (patient or concrete unit) DualStartMask, cached within this request & snapshot scope only.
                for (Requirement req : requirements) {
                    MaskKey mk = new MaskKey(scopeId, snapshot.tenantId(), snapshot.patientId(),
                        req.resourceId(), req.fromStart(), req.untilStart());
                    CachedMask cached = maskCache.get(mk);
                    if (cached != null) {
                        stats[1]++;
                    } else {
                        long b0 = System.nanoTime();
                        List<StartRange> exactRanges = deriveSubjectStartRanges(req);
                        // Include mask bare bytes + cached exact ranges + key/object overhead (D-M03-02 r2.1).
                        long entryMem = bytesPerMask + 48L * exactRanges.size() + 256L;
                        long projectedMem = stats[2] + entryMem;
                        if (projectedMem > opt.memoryCapBytes()) {
                            throw new BitSetFallbackTrigger("INDEX_MEMORY_CAP_EXCEEDED");
                        }
                        DualStartMask dm = grid.buildDualStartMask(exactRanges);
                        if (opt.injectMaskCorruption() && !corruptedOnce[0] && grid.length() > 0) {
                            corruptedOnce[0] = true;
                            dm = dm.withCorruptedBit(false, 0);
                        }
                        // Verify integrity ONCE at trust boundary (not on every AND in the hot loop).
                        if (!dm.verifyIntegrity()) {
                            throw new BitSetFallbackTrigger("MASK_INTEGRITY_CHECK_FAILED");
                        }
                        stats[7] += (System.nanoTime() - b0);
                        cached = new CachedMask(dm, exactRanges);
                        maskCache.put(mk, cached);
                        stats[0]++;
                        stats[2] = projectedMem;
                    }
                    masks.add(cached.mask());
                    exactLists.add(cached.exactRanges());
                }

                long ta0 = System.nanoTime();
                var rec = grid.intersectAndRecover(masks, exactLists, false);
                andRecoverNanos[0] += (System.nanoTime() - ta0);
                stats[3] += rec.stats().certainSlots();
                stats[4] += rec.stats().uncertainSlots();
                stats[5] += rec.stats().possibleSlots();
                stats[6] += rec.stats().exactProbes();
                return rec.ranges();
            };

            EvaluationResult res = InternalAvailabilityEvaluator.evaluate(
                snapshot, request, facts, budgets, precomputedFree, bitSetStrategy);
            return new BitSetEvaluationResult(res, new BitSetDiagnostics(
                scopeId, opt.deltaMicros(), grid.length(), (int) stats[0], (int) stats[1], stats[2],
                stats[3], stats[4], stats[5], stats[6],
                false, null, stats[7], andRecoverNanos[0], System.nanoTime() - tStart));
        } catch (BitSetFallbackTrigger | IllegalStateException fallback) {
            // Bounded: at most 1 full exact fallback per request on the SAME immutable snapshot facts (zero extra SQL).
            EvaluationResult exact = InternalAvailabilityEvaluator.evaluate(snapshot, request, facts, budgets, precomputedFree);
            return new BitSetEvaluationResult(exact, new BitSetDiagnostics(
                scopeId, opt.deltaMicros(), grid.length(), (int) stats[0], (int) stats[1], stats[2],
                stats[3], stats[4], stats[5], stats[6],
                true, fallback.getMessage(), stats[7], andRecoverNanos[0], System.nanoTime() - tStart));
        }
    }

    /**
     * Group E (§5.2): Conservative grid-point lower bound using §4.2 consecutive-k run-jump.
     * Reported separately for decomposition/recall analysis; NEVER used as an equivalent replacement for Group D.
     */
    public static BitSetEvaluationResult evaluateConservativeGridPoints(
        Snapshot snapshot, ResourceSearchRequest.Request request,
        AuthorityFacts facts, SearchBudgets budgets,
        UnitFreeResult precomputedFree, long deltaMicros
    ) {
        long tStart = System.nanoTime();
        UUID scopeId = UUID.randomUUID();
        ZoneId primaryZone = snapshot.rulesByItem().values().stream()
            .map(r -> r.policy())
            .filter(Objects::nonNull)
            .map(p -> ZoneId.of(p.zoneId()))
            .findFirst()
            .orElse(ZoneOffset.UTC);
        Instant origin = request.windowStart().atZone(primaryZone).toLocalDate()
            .atStartOfDay(primaryZone).toInstant();
        BitSetTimeGrid grid = new BitSetTimeGrid(origin, deltaMicros, snapshot.readStart(), snapshot.readEnd());
        var freeCache = new HashMap<String, BitSet>();
        long[] buildNanos = {0L};
        long[] andNanos = {0L};

        InternalAvailabilityEvaluator.StartDomainStrategy gridPointStrategy = (key, requirements, window) -> {
            BitSet acc = null;
            for (Requirement req : requirements) {
                BitSet free = freeCache.computeIfAbsent(req.resourceId(), k -> {
                    long b0 = System.nanoTime();
                    BitSet f = grid.projectFreeIntervals(req.freeWindows()).free();
                    buildNanos[0] += (System.nanoTime() - b0);
                    return f;
                });
                long a0 = System.nanoTime();
                long beforeMicros = Math.max(0L, -req.fromStart().toNanos() / 1000L);
                long afterMicros = Math.max(0L, req.untilStart().toNanos() / 1000L);
                int p = (int) BitSetTimeGrid.ceilDiv(beforeMicros, deltaMicros);
                int q = (int) BitSetTimeGrid.ceilDiv(afterMicros, deltaMicros);
                BitSet valid = BitSetTimeGrid.consecutiveKRunJump(free, grid.length(), p, q);
                if (acc == null) acc = valid;
                else acc.and(valid);
                andNanos[0] += (System.nanoTime() - a0);
            }
            if (acc == null || acc.isEmpty()) return List.of();
            var pts = new ArrayList<StartRange>();
            for (int bit = acc.nextSetBit(0); bit >= 0 && bit < grid.length(); bit = acc.nextSetBit(bit + 1)) {
                Instant g = grid.slotStart(grid.j0() + bit);
                if (!g.isBefore(window.earliest()) && !g.isAfter(window.latest())) {
                    pts.add(new StartRange(g, g));
                }
            }
            return pts;
        };

        EvaluationResult res = InternalAvailabilityEvaluator.evaluate(
            snapshot, request, facts, budgets, precomputedFree, gridPointStrategy);
        return new BitSetEvaluationResult(res, new BitSetDiagnostics(
            scopeId, deltaMicros, grid.length(), freeCache.size(), 0,
            8L * grid.wordCount() * freeCache.size(), 0, 0, 0, 0,
            false, "CONSERVATIVE_GRID_LOWER_BOUND", buildNanos[0], andNanos[0], System.nanoTime() - tStart));
    }

    /** Derives sorted, merged closed start ranges [l - fromStart, r - untilStart] for a single subject. */
    private static List<StartRange> deriveSubjectStartRanges(Requirement req) {
        var normalized = new com.medslot.domain.availability.ExactAvailability()
            .findWindows(req.freeWindows(), List.of(), Duration.ofNanos(1));
        var out = new ArrayList<StartRange>(normalized.size());
        for (TimeInterval iv : normalized) {
            Instant l = iv.start().minus(req.fromStart());
            Instant u = iv.end().minus(req.untilStart());
            if (!l.isAfter(u)) {
                out.add(new StartRange(l, u));
            }
        }
        return BitSetTimeGrid.mergeClosed(out);
    }

    private static final class BitSetFallbackTrigger extends RuntimeException {
        BitSetFallbackTrigger(String reason) { super(reason); }
    }
}
