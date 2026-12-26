package com.medslot.domain.incident;

import java.util.*;

/**
 * D-M07-03B §20.2: Pure domain multi-appointment global interval and quantity net-delta algorithm.
 * Computes exact per-subject (PATIENT | UNIT) merged intervals O_s, N_s, retained = O_s ∩ N_s,
 * released = O_s \ N_s, added = N_s \ O_s, verifies internal & external non-overlap,
 * and computes exact cross-bucket net quantity deltas Δ_q = new_q - old_q with B_q >= max(0, Δ_q).
 */
public final class MultiAppointmentNetDelta {

    private MultiAppointmentNetDelta() {}

    public record SubjectKey(String kind, UUID id) implements Comparable<SubjectKey> {
        public SubjectKey {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(id, "id");
            if (!"PATIENT".equals(kind) && !"UNIT".equals(kind)) {
                throw new IllegalArgumentException("Unsupported subject kind: " + kind);
            }
        }

        @Override
        public int compareTo(SubjectKey o) {
            int c = this.kind.compareTo(o.kind);
            return c != 0 ? c : this.id.compareTo(o.id);
        }
    }

    public record HalfOpenSpan(long startUs, long endUs) implements Comparable<HalfOpenSpan> {
        public HalfOpenSpan {
            if (endUs <= startUs) {
                throw new IllegalArgumentException("Invalid half-open span [" + startUs + ", " + endUs + ")");
            }
        }

        @Override
        public int compareTo(HalfOpenSpan o) {
            int c = Long.compare(this.startUs, o.startUs);
            return c != 0 ? c : Long.compare(this.endUs, o.endUs);
        }
    }

    public record SpanBinding(SubjectKey subject, HalfOpenSpan span) {}

    public record TaskTransition(
        UUID appointmentId,
        UUID taskId,
        List<SpanBinding> oldSpans,
        List<SpanBinding> newSpans,
        Map<String, Long> oldQuantities,
        Map<String, Long> newQuantities
    ) {}

    public record SubjectDiff(
        SubjectKey subject,
        List<HalfOpenSpan> oldMerged,
        List<HalfOpenSpan> newMerged,
        List<HalfOpenSpan> retained,
        List<HalfOpenSpan> released,
        List<HalfOpenSpan> added
    ) {}

    public record BucketDelta(
        String bucketKey,
        long oldTotal,
        long newTotal,
        long netDelta,
        long remainingRelease,
        long availableBefore,
        long availableAfter
    ) {}

    public record NetDeltaResult(
        boolean valid,
        String rejectionCode,
        String rejectionDetail,
        Map<SubjectKey, SubjectDiff> subjectDiffs,
        Map<String, BucketDelta> bucketDeltas,
        Map<SubjectKey, List<HalfOpenSpan>> publicUnitReleases,
        Map<String, Long> publicQuantityReleases
    ) {
        public static NetDeltaResult reject(String code, String detail) {
            return new NetDeltaResult(false, code, detail, Map.of(), Map.of(), Map.of(), Map.of());
        }
    }

    public static NetDeltaResult computeAndVerify(
        List<TaskTransition> transitions,
        Map<SubjectKey, List<HalfOpenSpan>> externalSpansBySubject,
        Map<String, Long> availableByBucket
    ) {
        if (transitions == null || transitions.isEmpty()) {
            return NetDeltaResult.reject("EMPTY_TRANSITIONS", "No task transitions provided");
        }
        List<TaskTransition> sorted = transitions.stream()
            .sorted(Comparator.comparing(TaskTransition::appointmentId).thenComparing(TaskTransition::taskId))
            .toList();

        Map<SubjectKey, List<HalfOpenSpan>> oldBySubj = new TreeMap<>();
        Map<SubjectKey, List<HalfOpenSpan>> newBySubj = new TreeMap<>();
        Map<String, Long> oldQty = new TreeMap<>();
        Map<String, Long> newQty = new TreeMap<>();

        for (TaskTransition t : sorted) {
            if (t.oldSpans() != null) {
                for (SpanBinding b : t.oldSpans()) {
                    oldBySubj.computeIfAbsent(b.subject(), k -> new ArrayList<>()).add(b.span());
                }
            }
            if (t.newSpans() != null) {
                for (SpanBinding b : t.newSpans()) {
                    newBySubj.computeIfAbsent(b.subject(), k -> new ArrayList<>()).add(b.span());
                }
            }
            if (t.oldQuantities() != null) {
                for (var e : t.oldQuantities().entrySet()) {
                    long amt = e.getValue();
                    if (amt < 0) return NetDeltaResult.reject("NEGATIVE_QUANTITY", "Negative old qty for " + e.getKey());
                    oldQty.put(e.getKey(), Math.addExact(oldQty.getOrDefault(e.getKey(), 0L), amt));
                }
            }
            if (t.newQuantities() != null) {
                for (var e : t.newQuantities().entrySet()) {
                    long amt = e.getValue();
                    if (amt < 0) return NetDeltaResult.reject("NEGATIVE_QUANTITY", "Negative new qty for " + e.getKey());
                    newQty.put(e.getKey(), Math.addExact(newQty.getOrDefault(e.getKey(), 0L), amt));
                }
            }
        }

        // 1. Validate internal non-overlap of newSpans per subject and non-overlap with external spans
        Set<SubjectKey> allSubjects = new TreeSet<>();
        allSubjects.addAll(oldBySubj.keySet());
        allSubjects.addAll(newBySubj.keySet());

        Map<SubjectKey, SubjectDiff> subjectDiffs = new TreeMap<>();
        Map<SubjectKey, List<HalfOpenSpan>> publicUnitReleases = new TreeMap<>();

        for (SubjectKey subj : allSubjects) {
            List<HalfOpenSpan> rawNew = new ArrayList<>(newBySubj.getOrDefault(subj, List.of()));
            Collections.sort(rawNew);
            for (int i = 1; i < rawNew.size(); i++) {
                if (rawNew.get(i).startUs() < rawNew.get(i - 1).endUs()) {
                    return NetDeltaResult.reject("INTERNAL_NEW_SPAN_OVERLAP",
                        "Subject " + subj + " has overlapping proposed spans");
                }
            }

            List<HalfOpenSpan> extMerged = merge(externalSpansBySubject == null ? List.of()
                : externalSpansBySubject.getOrDefault(subj, List.of()));
            if (hasOverlap(rawNew, extMerged)) {
                return NetDeltaResult.reject("EXTERNAL_SPAN_CONFLICT",
                    "Subject " + subj + " overlaps with external/fixed/actual/waitlist span");
            }

            List<HalfOpenSpan> oMerged = merge(oldBySubj.getOrDefault(subj, List.of()));
            List<HalfOpenSpan> nMerged = merge(rawNew);
            List<HalfOpenSpan> retained = intersect(oMerged, nMerged);
            List<HalfOpenSpan> released = subtract(oMerged, nMerged);
            List<HalfOpenSpan> added = subtract(nMerged, oMerged);

            subjectDiffs.put(subj, new SubjectDiff(subj, oMerged, nMerged, retained, released, added));
            if ("UNIT".equals(subj.kind()) && !released.isEmpty()) {
                publicUnitReleases.put(subj, released);
            }
        }

        // 2. Compute exact net quantity deltas per bucket
        Set<String> allBuckets = new TreeSet<>();
        allBuckets.addAll(oldQty.keySet());
        allBuckets.addAll(newQty.keySet());

        Map<String, BucketDelta> bucketDeltas = new TreeMap<>();
        Map<String, Long> publicQuantityReleases = new TreeMap<>();

        for (String bucket : allBuckets) {
            if (availableByBucket == null || !availableByBucket.containsKey(bucket)) {
                return NetDeltaResult.reject("MISSING_BUCKET_BALANCE", "Missing authoritative balance for " + bucket);
            }
            long availBefore = availableByBucket.get(bucket);
            if (availBefore < 0) {
                return NetDeltaResult.reject("NEGATIVE_BUCKET_BALANCE", "Negative balance for " + bucket);
            }
            long oldTotal = oldQty.getOrDefault(bucket, 0L);
            long newTotal = newQty.getOrDefault(bucket, 0L);
            long netDelta = Math.subtractExact(newTotal, oldTotal);
            long needed = Math.max(0L, netDelta);
            if (availBefore < needed) {
                return NetDeltaResult.reject("INSUFFICIENT_BUCKET_BALANCE",
                    "Bucket " + bucket + " needs " + needed + " net additional units but only " + availBefore + " available");
            }
            long remainingRelease = Math.max(0L, Math.negateExact(netDelta));
            long availAfter = Math.subtractExact(availBefore, netDelta);
            bucketDeltas.put(bucket, new BucketDelta(bucket, oldTotal, newTotal, netDelta, remainingRelease, availBefore, availAfter));
            if (remainingRelease > 0) {
                publicQuantityReleases.put(bucket, remainingRelease);
            }
        }

        return new NetDeltaResult(true, null, null,
            Collections.unmodifiableMap(subjectDiffs),
            Collections.unmodifiableMap(bucketDeltas),
            Collections.unmodifiableMap(publicUnitReleases),
            Collections.unmodifiableMap(publicQuantityReleases));
    }

    public static List<HalfOpenSpan> merge(List<HalfOpenSpan> spans) {
        if (spans == null || spans.isEmpty()) return List.of();
        List<HalfOpenSpan> sorted = new ArrayList<>(spans);
        Collections.sort(sorted);
        List<HalfOpenSpan> out = new ArrayList<>();
        long curS = sorted.getFirst().startUs();
        long curE = sorted.getFirst().endUs();
        for (int i = 1; i < sorted.size(); i++) {
            HalfOpenSpan next = sorted.get(i);
            if (next.startUs() <= curE) {
                curE = Math.max(curE, next.endUs());
            } else {
                out.add(new HalfOpenSpan(curS, curE));
                curS = next.startUs();
                curE = next.endUs();
            }
        }
        out.add(new HalfOpenSpan(curS, curE));
        return List.copyOf(out);
    }

    public static List<HalfOpenSpan> intersect(List<HalfOpenSpan> a, List<HalfOpenSpan> b) {
        List<HalfOpenSpan> out = new ArrayList<>();
        int i = 0, j = 0;
        while (i < a.size() && j < b.size()) {
            long lo = Math.max(a.get(i).startUs(), b.get(j).startUs());
            long hi = Math.min(a.get(i).endUs(), b.get(j).endUs());
            if (lo < hi) out.add(new HalfOpenSpan(lo, hi));
            if (a.get(i).endUs() <= b.get(j).endUs()) i++;
            else j++;
        }
        return List.copyOf(out);
    }

    public static List<HalfOpenSpan> subtract(List<HalfOpenSpan> a, List<HalfOpenSpan> b) {
        List<HalfOpenSpan> out = new ArrayList<>();
        int j = 0;
        for (HalfOpenSpan seg : a) {
            long cur = seg.startUs();
            long end = seg.endUs();
            while (j < b.size() && b.get(j).endUs() <= cur) j++;
            int k = j;
            while (k < b.size() && b.get(k).startUs() < end) {
                HalfOpenSpan cut = b.get(k);
                if (cut.startUs() > cur) {
                    out.add(new HalfOpenSpan(cur, cut.startUs()));
                }
                cur = Math.max(cur, cut.endUs());
                if (cur >= end) break;
                k++;
            }
            if (cur < end) out.add(new HalfOpenSpan(cur, end));
        }
        return List.copyOf(out);
    }

    private static boolean hasOverlap(List<HalfOpenSpan> sortedA, List<HalfOpenSpan> sortedB) {
        int i = 0, j = 0;
        while (i < sortedA.size() && j < sortedB.size()) {
            long lo = Math.max(sortedA.get(i).startUs(), sortedB.get(j).startUs());
            long hi = Math.min(sortedA.get(i).endUs(), sortedB.get(j).endUs());
            if (lo < hi) return true;
            if (sortedA.get(i).endUs() <= sortedB.get(j).endUs()) i++;
            else j++;
        }
        return false;
    }
}
