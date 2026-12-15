package com.medslot.domain.scheduling;

import com.medslot.domain.availability.TimeInterval;
import java.util.*;

/**
 * Pure mathematical interval and quantity diff engine for appointment cancel & atomic reschedule (D-M04-02 §4).
 *
 * <p>For each subject k = (kind, subjectId):
 * <ul>
 *   <li>Retained K_k = O_k ∩ N_k</li>
 *   <li>Released R_k = O_k − N_k</li>
 *   <li>Added    A_k = N_k − O_k</li>
 *   <li>Identities: O_k = K_k ⊎ R_k, N_k = K_k ⊎ A_k, and (K_k, R_k, A_k) are pairwise disjoint.</li>
 * </ul>
 * Pre-merge internal overlap check on N_k guarantees union cannot hide duplicate/conflicting new allocations.
 *
 * <p>For each quantity bucket b = (kind, bucketId):
 * <ul>
 *   <li>freeForSolve_b = C_b − H_b − U_b + o_b</li>
 *   <li>delta_b = n_b − o_b</li>
 *   <li>H'_b = H_b + delta_b, requiring H_b >= o_b and 0 <= H'_b <= C_b − U_b</li>
 *   <li>releasedQty_b = max(0, −delta_b)</li>
 * </ul>
 */
public final class AppointmentChangeDiff {
    private AppointmentChangeDiff() {}

    public record SubjectKey(String kind, UUID subjectId) implements Comparable<SubjectKey> {
        public SubjectKey {
            if (kind == null || kind.isBlank() || subjectId == null) {
                throw new IllegalArgumentException("SubjectKey requires non-blank kind and subjectId");
            }
        }
        @Override
        public int compareTo(SubjectKey o) {
            int c = kind.compareTo(o.kind);
            if (c != 0) return c;
            return subjectId.toString().toLowerCase(Locale.ROOT)
                .compareTo(o.subjectId.toString().toLowerCase(Locale.ROOT));
        }
    }

    public record BucketKey(String kind, UUID bucketId) implements Comparable<BucketKey> {
        public BucketKey {
            if (kind == null || kind.isBlank() || bucketId == null) {
                throw new IllegalArgumentException("BucketKey requires non-blank kind and bucketId");
            }
        }
        @Override
        public int compareTo(BucketKey o) {
            int c = kind.compareTo(o.kind);
            if (c != 0) return c;
            return bucketId.toString().toLowerCase(Locale.ROOT)
                .compareTo(o.bucketId.toString().toLowerCase(Locale.ROOT));
        }
    }

    public record SubjectIntervalDiff(
        SubjectKey subject,
        List<TimeInterval> retained,
        List<TimeInterval> released,
        List<TimeInterval> added
    ) {}

    public record BucketState(long capacity, long held, long used) {
        public BucketState {
            if (capacity < 0 || held < 0 || used < 0) {
                throw new IllegalArgumentException("negative bucket state");
            }
        }
    }

    public record BucketDelta(
        BucketKey bucket,
        long oldTargetQty,
        long newTargetQty,
        long delta,
        long newHeld,
        long freeForSolve,
        long releasedQty,
        boolean feasible
    ) {}

    public record ChangeDiffResult(
        Map<SubjectKey, SubjectIntervalDiff> bySubject,
        Map<BucketKey, BucketDelta> byBucket,
        boolean allBucketsFeasible
    ) {
        public boolean hasAnyRealRelease() {
            for (var s : bySubject.values()) {
                if (!s.released().isEmpty()) return true;
            }
            for (var b : byBucket.values()) {
                if (b.releasedQty() > 0) return true;
            }
            return false;
        }
    }

    /**
     * Computes exact interval diffs across all subjects and exact quantity deltas across all buckets.
     * Throws IllegalArgumentException if newSpans contains any internal overlap for the same subject (pre-merge mutex).
     */
    public static ChangeDiffResult compute(
        Map<SubjectKey, List<TimeInterval>> oldSpans,
        Map<SubjectKey, List<TimeInterval>> newSpans,
        Map<BucketKey, BucketState> currentBuckets,
        Map<BucketKey, Long> oldTargetQty,
        Map<BucketKey, Long> newTargetQty
    ) {
        var allSubjects = new TreeSet<SubjectKey>();
        if (oldSpans != null) allSubjects.addAll(oldSpans.keySet());
        if (newSpans != null) allSubjects.addAll(newSpans.keySet());

        var subjectDiffs = new LinkedHashMap<SubjectKey, SubjectIntervalDiff>();
        for (SubjectKey k : allSubjects) {
            List<TimeInterval> rawOld = oldSpans == null ? List.of() : oldSpans.getOrDefault(k, List.of());
            List<TimeInterval> rawNew = newSpans == null ? List.of() : newSpans.getOrDefault(k, List.of());

            // Pre-merge strict mutual exclusion check on N_k: union MUST NOT mask overlapping new assignments!
            verifyNoInternalOverlap(k, rawNew);

            List<TimeInterval> mergedOld = sortAndMerge(rawOld);
            List<TimeInterval> mergedNew = sortAndMerge(rawNew);

            List<TimeInterval> retained = intersect(mergedOld, mergedNew);
            List<TimeInterval> released = subtract(mergedOld, mergedNew);
            List<TimeInterval> added = subtract(mergedNew, mergedOld);
            subjectDiffs.put(k, new SubjectIntervalDiff(k, retained, released, added));
        }

        var allBuckets = new TreeSet<BucketKey>();
        if (currentBuckets != null) allBuckets.addAll(currentBuckets.keySet());
        if (oldTargetQty != null) allBuckets.addAll(oldTargetQty.keySet());
        if (newTargetQty != null) allBuckets.addAll(newTargetQty.keySet());

        var bucketDeltas = new LinkedHashMap<BucketKey, BucketDelta>();
        boolean allFeasible = true;
        for (BucketKey b : allBuckets) {
            BucketState st = currentBuckets == null ? null : currentBuckets.get(b);
            long o = oldTargetQty == null ? 0L : oldTargetQty.getOrDefault(b, 0L);
            long n = newTargetQty == null ? 0L : newTargetQty.getOrDefault(b, 0L);
            if (o < 0 || n < 0) throw new IllegalArgumentException("negative target quantity for " + b);

            long delta = Math.subtractExact(n, o);
            long releasedQty = delta < 0 ? Math.negateExact(delta) : 0L;
            if (st == null) {
                if (o == 0 && n == 0) {
                    bucketDeltas.put(b, new BucketDelta(b, 0, 0, 0, 0, 0, 0, true));
                } else {
                    allFeasible = false;
                    bucketDeltas.put(b, new BucketDelta(b, o, n, delta, -1, -1, releasedQty, false));
                }
                continue;
            }
            long capMinusUsed = Math.subtractExact(st.capacity(), st.used());
            long freeForSolve = Math.addExact(Math.subtractExact(capMinusUsed, st.held()), o);
            long newHeld = Math.addExact(st.held(), delta);
            boolean feasible = st.held() >= o && newHeld >= 0 && newHeld <= capMinusUsed;
            if (!feasible) allFeasible = false;
            bucketDeltas.put(b, new BucketDelta(b, o, n, delta, newHeld, freeForSolve, releasedQty, feasible));
        }

        return new ChangeDiffResult(
            Collections.unmodifiableMap(subjectDiffs),
            Collections.unmodifiableMap(bucketDeltas),
            allFeasible);
    }

    public static void verifyNoInternalOverlap(SubjectKey subject, List<TimeInterval> intervals) {
        if (intervals == null || intervals.size() <= 1) return;
        var sorted = new ArrayList<>(intervals);
        sorted.sort(Comparator.comparing(TimeInterval::start).thenComparing(TimeInterval::end));
        for (int i = 1; i < sorted.size(); i++) {
            if (sorted.get(i).start().isBefore(sorted.get(i - 1).end())) {
                throw new IllegalArgumentException("internal overlap in new spans for " + subject);
            }
        }
    }

    public static List<TimeInterval> sortAndMerge(List<TimeInterval> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        var sorted = new ArrayList<>(raw);
        sorted.sort(Comparator.comparing(TimeInterval::start).thenComparing(TimeInterval::end));
        var merged = new ArrayList<TimeInterval>(sorted.size());
        TimeInterval cur = sorted.getFirst();
        for (int i = 1; i < sorted.size(); i++) {
            TimeInterval next = sorted.get(i);
            if (!next.start().isAfter(cur.end())) {
                if (next.end().isAfter(cur.end())) {
                    cur = new TimeInterval(cur.start(), next.end());
                }
            } else {
                merged.add(cur);
                cur = next;
            }
        }
        merged.add(cur);
        return List.copyOf(merged);
    }

    /** Two-pointer O(L) exact intersection of two sorted disjoint half-open interval lists. */
    public static List<TimeInterval> intersect(List<TimeInterval> a, List<TimeInterval> b) {
        if (a.isEmpty() || b.isEmpty()) return List.of();
        var out = new ArrayList<TimeInterval>();
        int i = 0, j = 0;
        while (i < a.size() && j < b.size()) {
            var ia = a.get(i);
            var ib = b.get(j);
            var lo = ia.start().isAfter(ib.start()) ? ia.start() : ib.start();
            var hi = ia.end().isBefore(ib.end()) ? ia.end() : ib.end();
            if (lo.isBefore(hi)) {
                out.add(new TimeInterval(lo, hi));
            }
            if (ia.end().isBefore(ib.end())) i++;
            else j++;
        }
        return List.copyOf(out);
    }

    /** Two-pointer O(L) exact set difference (a \ b) of two sorted disjoint half-open interval lists. */
    public static List<TimeInterval> subtract(List<TimeInterval> a, List<TimeInterval> b) {
        if (a.isEmpty()) return List.of();
        if (b.isEmpty()) return List.copyOf(a);
        var out = new ArrayList<TimeInterval>();
        int j = 0;
        for (var ia : a) {
            var curStart = ia.start();
            var aEnd = ia.end();
            while (j < b.size() && !b.get(j).end().isAfter(curStart)) {
                j++;
            }
            int k = j;
            while (k < b.size() && b.get(k).start().isBefore(aEnd)) {
                var ib = b.get(k);
                if (ib.start().isAfter(curStart)) {
                    out.add(new TimeInterval(curStart, ib.start()));
                }
                if (ib.end().isAfter(curStart)) {
                    curStart = ib.end();
                }
                if (!curStart.isBefore(aEnd)) break;
                k++;
            }
            if (curStart.isBefore(aEnd)) {
                out.add(new TimeInterval(curStart, aEnd));
            }
        }
        return List.copyOf(out);
    }
}
