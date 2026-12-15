package com.medslot.domain.waitlist;

import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.scheduling.AppointmentChangeDiff;
import com.medslot.domain.scheduling.AppointmentChangeDiff.BucketKey;
import com.medslot.domain.scheduling.AppointmentChangeDiff.SubjectKey;
import java.time.Instant;
import java.util.*;

/**
 * Pure domain algorithms for D-M05-01 r1 Waitlist matching, deterministic queue ordering,
 * Redis ZSet fixed-width lexicographical key encoding, net-release touch/witness verification,
 * release remainder algebra, and offer expiration bounding (docs/项目设计/智能候补与链式补位.md §4-5).
 */
public final class WaitlistMatching {
    public static final int MAX_AUTHORIZED_PRIORITY = 999_999_999;
    public static final int MAX_OFFER_TTL_SECONDS = 120;

    private WaitlistMatching() {}

    public enum OrderPolicy {
        REGISTRATION_ORDER,
        AUTHORIZED_PRIORITY_THEN_REGISTRATION
    }

    /** Normalized non-empty net release opportunity R (units + positive stock/quota buckets). */
    public record ReleaseOpportunity(
        Map<UUID, List<TimeInterval>> unitSpans,
        Map<BucketKey, Long> quantities
    ) {
        public ReleaseOpportunity {
            var normUnits = new TreeMap<UUID, List<TimeInterval>>(Comparator.comparing(UUID::toString));
            if (unitSpans != null) {
                for (var e : unitSpans.entrySet()) {
                    List<TimeInterval> merged = AppointmentChangeDiff.sortAndMerge(e.getValue());
                    if (!merged.isEmpty()) normUnits.put(e.getKey(), merged);
                }
            }
            var normQty = new TreeMap<BucketKey, Long>();
            if (quantities != null) {
                for (var e : quantities.entrySet()) {
                    if (e.getValue() != null && e.getValue() > 0L) {
                        normQty.merge(e.getKey(), e.getValue(), Math::addExact);
                    }
                }
            }
            unitSpans = Collections.unmodifiableMap(normUnits);
            quantities = Collections.unmodifiableMap(normQty);
        }

        public static ReleaseOpportunity empty() {
            return new ReleaseOpportunity(Map.of(), Map.of());
        }

        public boolean isEmpty() {
            return unitSpans.isEmpty() && quantities.isEmpty();
        }
    }

    /** Queue entry descriptor for deterministic ordering across a competing candidate set. */
    public record QueueEntry(
        UUID entryId,
        int authorizedPriority,
        long queueSeq,
        boolean hasTrustedPrioritySource
    ) {
        public QueueEntry {
            Objects.requireNonNull(entryId);
            if (authorizedPriority < 0 || authorizedPriority > MAX_AUTHORIZED_PRIORITY) {
                throw new IllegalArgumentException("authorizedPriority out of bounds: " + authorizedPriority);
            }
            if (queueSeq <= 0L) {
                throw new IllegalArgumentException("queueSeq must be positive: " + queueSeq);
            }
        }
    }

    /**
     * Authoritative queue ordering (§4.2):
     * - If ANY involved item requires REGISTRATION_ORDER (FIFO), or if there is no trusted priority source,
     *   the ENTIRE competing set falls back to strict FIFO (effectivePriority = 0), guaranteeing transitivity.
     * - Effective sort order: (-effectivePriority, queueSeq, entryId).
     */
    public static List<QueueEntry> orderQueue(List<QueueEntry> entries, OrderPolicy effectiveSetPolicy) {
        if (entries == null || entries.isEmpty()) return List.of();
        boolean usePriority = effectiveSetPolicy == OrderPolicy.AUTHORIZED_PRIORITY_THEN_REGISTRATION;
        var out = new ArrayList<QueueEntry>(entries);
        out.sort((a, b) -> {
            int pa = (usePriority && a.hasTrustedPrioritySource()) ? a.authorizedPriority() : 0;
            int pb = (usePriority && b.hasTrustedPrioritySource()) ? b.authorizedPriority() : 0;
            int cmp = Integer.compare(pb, pa); // descending priority
            if (cmp != 0) return cmp;
            cmp = Long.compare(a.queueSeq(), b.queueSeq()); // ascending bigint seq (safe beyond 2^53)
            if (cmp != 0) return cmp;
            return a.entryId().toString().compareTo(b.entryId().toString());
        });
        return Collections.unmodifiableList(out);
    }

    /**
     * Resolves the strictest policy across a set of exam item policies (§4.2):
     * any REGISTRATION_ORDER forces the whole competing set to REGISTRATION_ORDER.
     */
    public static OrderPolicy strictestPolicy(Collection<OrderPolicy> itemPolicies) {
        if (itemPolicies == null || itemPolicies.isEmpty()) return OrderPolicy.REGISTRATION_ORDER;
        for (var p : itemPolicies) {
            if (p != OrderPolicy.AUTHORIZED_PRIORITY_THEN_REGISTRATION) {
                return OrderPolicy.REGISTRATION_ORDER;
            }
        }
        return OrderPolicy.AUTHORIZED_PRIORITY_THEN_REGISTRATION;
    }

    /**
     * Fixed-width lexicographical Redis ZSet member key (score fixed at 0.0, §4.2):
     * Format: "{10-digit inverted priority}:{19-digit zero-padded queueSeq}:{canonical-uuid}".
     * Preserves exact (-effectivePriority, queueSeq, entryId) order even for queueSeq > 2^53.
     */
    public static String encodeRedisZSetMember(int effectivePriority, long queueSeq, UUID entryId) {
        if (effectivePriority < 0 || effectivePriority > MAX_AUTHORIZED_PRIORITY) {
            throw new IllegalArgumentException("effectivePriority out of bounds");
        }
        if (queueSeq <= 0L) throw new IllegalArgumentException("queueSeq must be positive");
        Objects.requireNonNull(entryId);
        int invPriority = MAX_AUTHORIZED_PRIORITY - effectivePriority;
        return String.format(Locale.ROOT, "%010d:%019d:%s", invPriority, queueSeq, entryId);
    }

    public static UUID decodeRedisZSetEntryId(String member) {
        if (member == null) throw new IllegalArgumentException("null member");
        int lastColon = member.lastIndexOf(':');
        if (lastColon < 0 || lastColon + 1 >= member.length()) {
            throw new IllegalArgumentException("malformed member: " + member);
        }
        return UUID.fromString(member.substring(lastColon + 1));
    }

    /**
     * Checks whether a candidate plan's net added resource intervals A_u = N_u \ O_u or net added quantities
     * a_b = max(0, n_b - o_b) positively intersect the release opportunity R (§4.3).
     * Endpoint-only touching ([s1, e1) with e1 == s2) does NOT count as positive intersection.
     */
    public static boolean touchesRelease(
        Map<UUID, List<TimeInterval>> oldUnitSpans,
        Map<UUID, List<TimeInterval>> newUnitSpans,
        Map<BucketKey, Long> oldQuantities,
        Map<BucketKey, Long> newQuantities,
        ReleaseOpportunity release
    ) {
        if (release == null || release.isEmpty()) return false;

        // 1. Check unit span positive-length intersection: A_u = N_u \ O_u, then A_u ∩ R_u != ∅
        for (var re : release.unitSpans().entrySet()) {
            UUID unitId = re.getKey();
            List<TimeInterval> newSpans = AppointmentChangeDiff.sortAndMerge(newUnitSpans.getOrDefault(unitId, List.of()));
            if (newSpans.isEmpty()) continue;
            List<TimeInterval> oldSpans = AppointmentChangeDiff.sortAndMerge(oldUnitSpans.getOrDefault(unitId, List.of()));
            List<TimeInterval> added = AppointmentChangeDiff.subtract(newSpans, oldSpans);
            if (!AppointmentChangeDiff.intersect(added, re.getValue()).isEmpty()) {
                return true;
            }
        }

        // 2. Check positive net added quantity on any released bucket: a_b = max(0, n_b - o_b) > 0 && R_b > 0
        for (var rq : release.quantities().entrySet()) {
            if (rq.getValue() <= 0L) continue;
            long o = oldQuantities.getOrDefault(rq.getKey(), 0L);
            long n = newQuantities.getOrDefault(rq.getKey(), 0L);
            if (n - o > 0L) return true;
        }
        return false;
    }

    /** Convenience overload for NEW mode where O_u = ∅ and o_b = 0. */
    public static boolean touchesReleaseNew(
        Map<UUID, List<TimeInterval>> newUnitSpans,
        Map<BucketKey, Long> newQuantities,
        ReleaseOpportunity release
    ) {
        return touchesRelease(Map.of(), newUnitSpans, Map.of(), newQuantities, release);
    }

    /**
     * Computes next step's opportunity after OFFER ACCEPTED (§5.2):
     * (R \ A) ∪ L for unit spans; max(0, R_b - a_b) + l_b for quantities.
     */
    public static ReleaseOpportunity remainderAfterAccept(
        ReleaseOpportunity originalR,
        Map<UUID, List<TimeInterval>> addedA,
        Map<UUID, List<TimeInterval>> releasedL,
        Map<BucketKey, Long> addedQtyA,
        Map<BucketKey, Long> releasedQtyL
    ) {
        var nextUnits = new TreeMap<UUID, List<TimeInterval>>(Comparator.comparing(UUID::toString));
        var allUnits = new TreeSet<UUID>(Comparator.comparing(UUID::toString));
        allUnits.addAll(originalR.unitSpans().keySet());
        if (releasedL != null) allUnits.addAll(releasedL.keySet());
        for (UUID uid : allUnits) {
            List<TimeInterval> r = originalR.unitSpans().getOrDefault(uid, List.of());
            List<TimeInterval> a = addedA == null ? List.of() : AppointmentChangeDiff.sortAndMerge(addedA.getOrDefault(uid, List.of()));
            List<TimeInterval> l = releasedL == null ? List.of() : AppointmentChangeDiff.sortAndMerge(releasedL.getOrDefault(uid, List.of()));
            List<TimeInterval> rem = AppointmentChangeDiff.subtract(r, a);
            var combined = new ArrayList<TimeInterval>(rem.size() + l.size());
            combined.addAll(rem);
            combined.addAll(l);
            List<TimeInterval> norm = AppointmentChangeDiff.sortAndMerge(combined);
            if (!norm.isEmpty()) nextUnits.put(uid, norm);
        }

        var nextQty = new TreeMap<BucketKey, Long>();
        var allBuckets = new TreeSet<BucketKey>();
        allBuckets.addAll(originalR.quantities().keySet());
        if (releasedQtyL != null) allBuckets.addAll(releasedQtyL.keySet());
        for (BucketKey bk : allBuckets) {
            long r = originalR.quantities().getOrDefault(bk, 0L);
            long a = addedQtyA == null ? 0L : addedQtyA.getOrDefault(bk, 0L);
            long l = releasedQtyL == null ? 0L : releasedQtyL.getOrDefault(bk, 0L);
            long val = Math.addExact(Math.max(0L, r - a), Math.max(0L, l));
            if (val > 0L) nextQty.put(bk, val);
        }
        return new ReleaseOpportunity(nextUnits, nextQty);
    }

    /**
     * Computes next step's opportunity after OFFER DECLINED / EXPIRED / WITHDRAWN / INVALIDATED (§5.2):
     * R ∪ A for unit spans; max(0, R_b - a_b) + a_b = max(R_b, a_b) for quantities (never double-counting R_b + a_b!).
     */
    public static ReleaseOpportunity remainderAfterRejectOrExpire(
        ReleaseOpportunity originalR,
        Map<UUID, List<TimeInterval>> returnedA,
        Map<BucketKey, Long> returnedQtyA
    ) {
        var nextUnits = new TreeMap<UUID, List<TimeInterval>>(Comparator.comparing(UUID::toString));
        var allUnits = new TreeSet<UUID>(Comparator.comparing(UUID::toString));
        allUnits.addAll(originalR.unitSpans().keySet());
        if (returnedA != null) allUnits.addAll(returnedA.keySet());
        for (UUID uid : allUnits) {
            var combined = new ArrayList<TimeInterval>();
            combined.addAll(originalR.unitSpans().getOrDefault(uid, List.of()));
            if (returnedA != null) combined.addAll(returnedA.getOrDefault(uid, List.of()));
            List<TimeInterval> norm = AppointmentChangeDiff.sortAndMerge(combined);
            if (!norm.isEmpty()) nextUnits.put(uid, norm);
        }

        var nextQty = new TreeMap<BucketKey, Long>();
        var allBuckets = new TreeSet<BucketKey>();
        allBuckets.addAll(originalR.quantities().keySet());
        if (returnedQtyA != null) allBuckets.addAll(returnedQtyA.keySet());
        for (BucketKey bk : allBuckets) {
            long r = originalR.quantities().getOrDefault(bk, 0L);
            long a = returnedQtyA == null ? 0L : returnedQtyA.getOrDefault(bk, 0L);
            // §5.2 exact formula: max(0, R_b - a_b) + a_b (equals max(R_b, a_b), never R_b + a_b!)
            long val = Math.addExact(Math.max(0L, r - a), Math.max(0L, a));
            if (val > 0L) nextQty.put(bk, val);
        }
        return new ReleaseOpportunity(nextUnits, nextQty);
    }

    /** Per-item timing bounds for computing offer expiration E (§5.1 #2). */
    public record ItemExpiryBound(
        Instant serviceStart,
        Instant patientOccStart,
        int minLeadSeconds,
        int invitationTtlSeconds,
        int waitlistNoticeSeconds
    ) {}

    /**
     * Computes exact offer expiration E (§5.1 #2):
     * E = min(
     *   t + min(120s, min_i invitationTtlSeconds_i),
     *   planExpiresAt,
     *   min_i (s_i - minLeadSeconds_i),
     *   min_i (min(s_i, p_i) - max(userNoticeSeconds, waitlistNoticeSeconds_i))
     * )
     * Returns Optional.empty() if E <= t (offer cannot be legally issued).
     */
    public static Optional<Instant> computeOfferExpiry(
        Instant now,
        Instant planExpiresAt,
        int userNoticeSeconds,
        List<ItemExpiryBound> items
    ) {
        Objects.requireNonNull(now);
        Objects.requireNonNull(planExpiresAt);
        if (items == null || items.isEmpty()) return Optional.empty();

        int minTtl = MAX_OFFER_TTL_SECONDS;
        for (var it : items) {
            if (it.invitationTtlSeconds() <= 0) return Optional.empty();
            minTtl = Math.min(minTtl, it.invitationTtlSeconds());
        }
        Instant e = now.plusSeconds(minTtl);
        if (planExpiresAt.isBefore(e)) e = planExpiresAt;

        for (var it : items) {
            Instant leadCutoff = it.serviceStart().minusSeconds(Math.max(0, it.minLeadSeconds()));
            if (leadCutoff.isBefore(e)) e = leadCutoff;

            Instant earliestArrival = it.patientOccStart().isBefore(it.serviceStart())
                ? it.patientOccStart() : it.serviceStart();
            int effNotice = Math.max(Math.max(0, userNoticeSeconds), Math.max(0, it.waitlistNoticeSeconds()));
            Instant noticeCutoff = earliestArrival.minusSeconds(effNotice);
            if (noticeCutoff.isBefore(e)) e = noticeCutoff;
        }
        return now.isBefore(e) ? Optional.of(e) : Optional.empty();
    }

    /** Extracts only UNIT spans from a SubjectKey map (ignoring PATIENT spans for release opportunity). */
    public static Map<UUID, List<TimeInterval>> unitSpansOnly(Map<SubjectKey, List<TimeInterval>> spans) {
        if (spans == null || spans.isEmpty()) return Map.of();
        var out = new TreeMap<UUID, List<TimeInterval>>(Comparator.comparing(UUID::toString));
        for (var e : spans.entrySet()) {
            if ("UNIT".equals(e.getKey().kind())) {
                List<TimeInterval> norm = AppointmentChangeDiff.sortAndMerge(e.getValue());
                if (!norm.isEmpty()) out.put(e.getKey().subjectId(), norm);
            }
        }
        return out;
    }
}
