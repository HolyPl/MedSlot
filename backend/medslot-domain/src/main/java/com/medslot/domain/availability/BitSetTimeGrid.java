package com.medslot.domain.availability;

import com.medslot.domain.availability.OffsetAvailability.StartRange;
import java.time.Instant;
import java.util.*;

/**
 * Pure Java request-scoped BitSet time grid, consecutive-k algorithms, and ALL/MAY dual-bitset
 * exact microsecond start-domain recovery (D-M03-02 §4.1–§4.3).
 *
 * <p>All timestamps are exact UTC microseconds (epsilon = 1us); sub-microsecond nanos are rejected.
 * Negative grid indices (halo before origin O) are preserved via floorDiv/ceilDiv and shifted by j0.
 */
public final class BitSetTimeGrid {
    public static final long EPSILON_MICROS = 1L;
    public static final int MAX_GRID_BITS = 1_000_000;

    private final Instant origin;
    private final long deltaMicros;
    private final long j0;
    private final long j1;
    private final int length;

    public BitSetTimeGrid(Instant origin, long deltaMicros, Instant readStart, Instant readEnd) {
        this.origin = Objects.requireNonNull(origin, "origin");
        if (deltaMicros <= 0) throw new IllegalArgumentException("deltaMicros must be > 0");
        Objects.requireNonNull(readStart, "readStart");
        Objects.requireNonNull(readEnd, "readEnd");
        if (readEnd.isBefore(readStart)) throw new IllegalArgumentException("readEnd < readStart");
        validateMicros(origin);
        validateMicros(readStart);
        validateMicros(readEnd);
        this.deltaMicros = deltaMicros;
        long startOffset = microsBetween(origin, readStart);
        long endOffset = microsBetween(origin, readEnd);
        this.j0 = Math.floorDiv(startOffset, deltaMicros);
        this.j1 = ceilDiv(endOffset, deltaMicros);
        long lenLong = Math.subtractExact(j1, j0);
        if (lenLong < 0 || lenLong > MAX_GRID_BITS) {
            throw new IllegalArgumentException("grid length out of bounds: " + lenLong);
        }
        this.length = (int) lenLong;
    }

    public Instant origin() { return origin; }
    public long deltaMicros() { return deltaMicros; }
    public long j0() { return j0; }
    public long j1() { return j1; }
    public int length() { return length; }
    public int wordCount() { return (length + 63) >>> 6; }

    public Instant slotStart(long mathJ) {
        long micros = Math.multiplyExact(mathJ, deltaMicros);
        return addMicros(origin, micros);
    }

    public Instant slotClosedEnd(long mathJ) {
        long micros = Math.subtractExact(Math.multiplyExact(Math.addExact(mathJ, 1L), deltaMicros), EPSILON_MICROS);
        return addMicros(origin, micros);
    }

    public static void validateMicros(Instant t) {
        if (t.getNano() % 1000 != 0) {
            throw new IllegalArgumentException("sub-microsecond precision not supported: " + t);
        }
    }

    public static long microsBetween(Instant base, Instant target) {
        validateMicros(base);
        validateMicros(target);
        long secDiff = Math.subtractExact(target.getEpochSecond(), base.getEpochSecond());
        long microDiff = (target.getNano() - base.getNano()) / 1000L;
        return Math.addExact(Math.multiplyExact(secDiff, 1_000_000L), microDiff);
    }

    public static Instant addMicros(Instant base, long micros) {
        validateMicros(base);
        long sec = Math.floorDiv(micros, 1_000_000L);
        long remMicros = Math.floorMod(micros, 1_000_000L);
        return base.plusSeconds(sec).plusNanos(remMicros * 1000L);
    }

    public static long ceilDiv(long x, long y) {
        if (y <= 0) throw new IllegalArgumentException("divisor must be > 0");
        long q = Math.floorDiv(x, y);
        long r = Math.floorMod(x, y);
        return r == 0 ? q : Math.addExact(q, 1L);
    }

    /** Projects half-open free intervals [l, r) onto conservative full-slot free and touch BitSets (§4.1). */
    public record FreeProjection(BitSet free, BitSet touch, int length) {}

    public FreeProjection projectFreeIntervals(List<TimeInterval> freeIntervals) {
        BitSet free = new BitSet(length);
        BitSet touch = new BitSet(length);
        for (TimeInterval iv : freeIntervals) {
            long lOff = microsBetween(origin, iv.start());
            long rOff = microsBetween(origin, iv.end());
            long fLo = ceilDiv(lOff, deltaMicros);
            long fHi = Math.floorDiv(rOff, deltaMicros);
            setClamped(free, fLo, fHi);
            long tLo = Math.floorDiv(lOff, deltaMicros);
            long tHi = ceilDiv(rOff, deltaMicros);
            setClamped(touch, tLo, tHi);
        }
        return new FreeProjection(free, touch, length);
    }

    private void setClamped(BitSet bs, long mathLo, long mathHi) {
        if (mathLo >= mathHi) return;
        long lo = Math.max(mathLo, j0);
        long hi = Math.min(mathHi, j1);
        if (lo < hi) {
            bs.set((int) (lo - j0), (int) (hi - j0));
        }
    }

    // ==================== §4.2 Consecutive-k Algorithms ====================

    /** Independent O(N*k) brute-force oracle: bit j is set iff [j-p, j+q) are all 1 in [0, n). */
    public static BitSet consecutiveKBruteForce(BitSet free, int n, int p, int q) {
        if (n < 0 || p < 0 || q < 0) throw new IllegalArgumentException("invalid n/p/q");
        int k = Math.addExact(p, q);
        BitSet out = new BitSet(n);
        if (k == 0 || k > n) return out;
        for (int j = p; j + q <= n; j++) {
            boolean ok = true;
            for (int t = j - p; t < j + q; t++) {
                if (!free.get(t)) { ok = false; break; }
            }
            if (ok) out.set(j);
        }
        return out;
    }

    /** O(N) sliding-window zero-counter reference implementation. */
    public static BitSet consecutiveKSlidingWindow(BitSet free, int n, int p, int q) {
        if (n < 0 || p < 0 || q < 0) throw new IllegalArgumentException("invalid n/p/q");
        int k = Math.addExact(p, q);
        BitSet out = new BitSet(n);
        if (k == 0 || k > n) return out;
        int zeros = 0;
        for (int i = 0; i < k; i++) {
            if (!free.get(i)) zeros++;
        }
        if (zeros == 0) out.set(p);
        for (int start = 1; start + k <= n; start++) {
            if (!free.get(start - 1)) zeros--;
            if (!free.get(start + k - 1)) zeros++;
            if (zeros == 0) out.set(start + p);
        }
        return out;
    }

    /** Optimized nextSetBit/nextClearBit run-jumping algorithm (§4.2). */
    public static BitSet consecutiveKRunJump(BitSet free, int n, int p, int q) {
        if (n < 0 || p < 0 || q < 0) throw new IllegalArgumentException("invalid n/p/q");
        int k = Math.addExact(p, q);
        BitSet out = new BitSet(n);
        if (k == 0 || k > n) return out;
        int u = free.nextSetBit(0);
        while (u >= 0 && u < n) {
            int v = free.nextClearBit(u);
            if (v > n) v = n;
            if (v - u >= k) {
                int jLo = u + p;
                int jHi = v - q;
                if (jLo <= jHi) {
                    out.set(jLo, jHi + 1);
                }
            }
            u = (v < n) ? free.nextSetBit(v) : -1;
        }
        return out;
    }

    // ==================== §4.3 ALL/MAY Dual-BitSet Exact Recovery ====================

    public static final class DualStartMask {
        private final BitSet allMask;
        private final BitSet mayMask;
        private final int length;
        private final long checksum;

        public DualStartMask(BitSet allMask, BitSet mayMask, int length) {
            this.allMask = (BitSet) allMask.clone();
            this.mayMask = (BitSet) mayMask.clone();
            this.length = length;
            this.checksum = computeChecksum(this.allMask, this.mayMask, length);
        }

        public int length() { return length; }
        public long checksum() { return checksum; }

        /** Verifies internal integrity against bit/length corruption (D-M03-02 §4.4). */
        public boolean verifyIntegrity() {
            return computeChecksum(allMask, mayMask, length) == checksum
                && allMask.length() <= length
                && mayMask.length() <= length;
        }

        BitSet copyAll() { return (BitSet) allMask.clone(); }
        BitSet copyMay() { return (BitSet) mayMask.clone(); }
        void andAllInto(BitSet target) { target.and(allMask); }
        void andMayInto(BitSet target) { target.and(mayMask); }

        public boolean allBit(int idx) { return allMask.get(idx); }
        public boolean mayBit(int idx) { return mayMask.get(idx); }

        /** Package-private test hook for bit-corruption injection (§4.4). */
        public DualStartMask withCorruptedBit(boolean corruptAll, int bitIndex) {
            DualStartMask copy = new DualStartMask(allMask, mayMask, length);
            if (corruptAll) copy.allMask.flip(bitIndex);
            else copy.mayMask.flip(bitIndex);
            return copy;
        }

        private static long computeChecksum(BitSet a, BitSet m, int len) {
            long h = 0xcbf29ce484222325L;
            h = (h ^ len) * 0x100000001b3L;
            for (long w : a.toLongArray()) h = (h ^ w) * 0x100000001b3L;
            h = (h ^ 0x9e3779b97f4a7c15L) * 0x100000001b3L;
            for (long w : m.toLongArray()) h = (h ^ w) * 0x100000001b3L;
            return h;
        }
    }

    /** Builds immutable ALL/MAY dual mask from merged closed start ranges [L, U] (§4.3). */
    public DualStartMask buildDualStartMask(List<StartRange> exactStartRanges) {
        BitSet all = new BitSet(length);
        BitSet may = new BitSet(length);
        for (StartRange r : exactStartRanges) {
            long lo = microsBetween(origin, r.earliest());
            long end = Math.addExact(microsBetween(origin, r.latest()), EPSILON_MICROS);
            long mayLo = Math.floorDiv(lo, deltaMicros);
            long mayHi = ceilDiv(end, deltaMicros);
            setClamped(may, mayLo, mayHi);
            long allLo = ceilDiv(lo, deltaMicros);
            long allHi = Math.floorDiv(end, deltaMicros);
            setClamped(all, allLo, allHi);
        }
        return new DualStartMask(all, may, length);
    }

    public record RecoveryStats(int certainSlots, int uncertainSlots, int possibleSlots, int exactProbes) {}
    public record RecoveryResult(List<StartRange> ranges, RecoveryStats stats) {}

    /**
     * Intersects multiple DualStartMasks and recovers the exact closed microsecond start domain:
     * - certain = AND(ALL_x) -> directly emit [g_u, g_v - 1us]
     * - uncertain = AND(MAY_x) AND NOT certain -> exact closed-interval intersection clipped to [g_u, g_v - 1us]
     * - merges overlapping or 1us-adjacent closed intervals.
     *
     * <p>Caller verifies mask integrity at the trust boundary (or via {@code verifyEachMask=true}).
     */
    public RecoveryResult intersectAndRecover(List<DualStartMask> masks, List<List<StartRange>> exactLists) {
        return intersectAndRecover(masks, exactLists, true);
    }

    public RecoveryResult intersectAndRecover(List<DualStartMask> masks, List<List<StartRange>> exactLists, boolean verifyEachMask) {
        if (masks.isEmpty() || masks.size() != exactLists.size()) {
            throw new IllegalArgumentException("masks and exactLists must be non-empty and equal size");
        }
        for (DualStartMask m : masks) {
            if (m.length() != length || (verifyEachMask && !m.verifyIntegrity())) {
                throw new IllegalStateException("corrupted or mismatched DualStartMask");
            }
        }
        BitSet possible = masks.getFirst().copyMay();
        BitSet certain = masks.getFirst().copyAll();
        for (int i = 1; i < masks.size(); i++) {
            masks.get(i).andMayInto(possible);
            masks.get(i).andAllInto(certain);
        }
        BitSet uncertain = (BitSet) possible.clone();
        uncertain.andNot(certain);

        int certainSlots = certain.cardinality();
        int uncertainSlots = uncertain.cardinality();
        int possibleSlots = possible.cardinality();
        if (possibleSlots == 0) {
            return new RecoveryResult(List.of(), new RecoveryStats(0, 0, 0, 0));
        }

        List<StartRange> raw = new ArrayList<>();
        // 1. Emit certain runs directly without touching exact lists.
        int u = certain.nextSetBit(0);
        while (u >= 0 && u < length) {
            int v = certain.nextClearBit(u);
            if (v > length) v = length;
            raw.add(new StartRange(slotStart(j0 + u), slotClosedEnd(j0 + v - 1L)));
            u = (v < length) ? certain.nextSetBit(v) : -1;
        }

        // 2. For uncertain runs, use monotonic cursor across sorted exactLists clipped to [g_u, g_v - 1us].
        int[] cursors = new int[exactLists.size()];
        int exactProbes = 0;
        u = uncertain.nextSetBit(0);
        while (u >= 0 && u < length) {
            int v = uncertain.nextClearBit(u);
            if (v > length) v = length;
            exactProbes++;
            Instant runStart = slotStart(j0 + u);
            Instant runEnd = slotClosedEnd(j0 + v - 1L);
            List<StartRange> acc = List.of(new StartRange(runStart, runEnd));
            for (int k = 0; k < exactLists.size() && !acc.isEmpty(); k++) {
                List<StartRange> list = exactLists.get(k);
                int idx = cursors[k];
                while (idx < list.size() && list.get(idx).latest().isBefore(runStart)) {
                    idx++;
                }
                cursors[k] = idx;
                List<StartRange> slice = new ArrayList<>();
                for (int t = idx; t < list.size(); t++) {
                    StartRange sr = list.get(t);
                    if (sr.earliest().isAfter(runEnd)) break;
                    Instant cs = sr.earliest().isAfter(runStart) ? sr.earliest() : runStart;
                    Instant ce = sr.latest().isBefore(runEnd) ? sr.latest() : runEnd;
                    if (!cs.isAfter(ce)) slice.add(new StartRange(cs, ce));
                }
                acc = intersectClosed(acc, slice);
            }
            raw.addAll(acc);
            u = (v < length) ? uncertain.nextSetBit(v) : -1;
        }

        return new RecoveryResult(mergeClosed(raw), new RecoveryStats(certainSlots, uncertainSlots, possibleSlots, exactProbes));
    }

    /** Exact closed-interval intersection of two sorted, disjoint lists of StartRange. */
    public static List<StartRange> intersectClosed(List<StartRange> a, List<StartRange> b) {
        if (a.isEmpty() || b.isEmpty()) return List.of();
        List<StartRange> out = new ArrayList<>();
        int i = 0, j = 0;
        while (i < a.size() && j < b.size()) {
            StartRange x = a.get(i), y = b.get(j);
            Instant s = x.earliest().isAfter(y.earliest()) ? x.earliest() : y.earliest();
            Instant e = x.latest().isBefore(y.latest()) ? x.latest() : y.latest();
            if (!s.isAfter(e)) out.add(new StartRange(s, e));
            if (x.latest().isBefore(y.latest())) i++;
            else j++;
        }
        return out;
    }

    /** Sorts and merges overlapping or 1-microsecond-adjacent closed intervals [L, U]. */
    public static List<StartRange> mergeClosed(List<StartRange> ranges) {
        if (ranges.isEmpty()) return List.of();
        List<StartRange> sorted = new ArrayList<>(ranges);
        sorted.sort(Comparator.comparing(StartRange::earliest).thenComparing(StartRange::latest));
        List<StartRange> merged = new ArrayList<>();
        StartRange cur = sorted.getFirst();
        for (int i = 1; i < sorted.size(); i++) {
            StartRange next = sorted.get(i);
            // Adjacent if next.earliest <= cur.latest + 1us
            if (!next.earliest().isAfter(cur.latest().plusNanos(1000L))) {
                Instant maxEnd = next.latest().isAfter(cur.latest()) ? next.latest() : cur.latest();
                cur = new StartRange(cur.earliest(), maxEnd);
            } else {
                merged.add(cur);
                cur = next;
            }
        }
        merged.add(cur);
        return List.copyOf(merged);
    }

    /** Computes total microsecond count sum(U - L + 1) across disjoint closed ranges (for exact diff metrics). */
    public static long totalMicros(List<StartRange> ranges) {
        long total = 0L;
        for (StartRange r : ranges) {
            long span = Math.addExact(microsBetween(r.earliest(), r.latest()), 1L);
            total = Math.addExact(total, span);
        }
        return total;
    }

    /** Computes exact set difference A \ B for sorted disjoint closed StartRange lists. */
    public static List<StartRange> subtractClosed(List<StartRange> a, List<StartRange> b) {
        if (a.isEmpty() || b.isEmpty()) return a;
        List<StartRange> out = new ArrayList<>();
        int j = 0;
        for (StartRange x : a) {
            Instant curStart = x.earliest();
            Instant curEnd = x.latest();
            while (j < b.size() && b.get(j).latest().isBefore(curStart)) j++;
            int k = j;
            while (k < b.size() && !b.get(k).earliest().isAfter(curEnd)) {
                StartRange y = b.get(k);
                if (y.earliest().isAfter(curStart)) {
                    out.add(new StartRange(curStart, y.earliest().minusNanos(1000L)));
                }
                if (!y.latest().isBefore(curEnd)) {
                    curStart = null;
                    break;
                }
                curStart = y.latest().plusNanos(1000L);
                k++;
            }
            if (curStart != null && !curStart.isAfter(curEnd)) {
                out.add(new StartRange(curStart, curEnd));
            }
        }
        return out;
    }
}
