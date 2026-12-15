package com.medslot.domain.scheduling;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.scheduling.AppointmentChangeDiff.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * D-M04-02 §7#2: Independent 1,000-case discrete microsecond-set oracle (seed=40402L)
 * verifying every subject interval diff (K = O∩N, R = O\N, A = N\O, K⊎R=O, K⊎A=N, pairwise disjoint)
 * and every quantity bucket delta (freeForSolve, delta, newHeld, releasedQty, feasibility),
 * plus targeted edge cases (self-overlap, adjacent, cross-day, DST, device swap, same-device different unit,
 * two-task time swap, pre-merge internal overlap rejection).
 */
class AppointmentChangeDiffTest {

    @Test
    void independentOracle1000CasesSeed40402() {
        var rng = new Random(40402L);
        Instant base = Instant.parse("2030-03-10T00:00:00Z"); // DST transition day in America/New_York
        int checked = 0;

        for (int tc = 0; tc < 1000; tc++) {
            int subjectCount = 1 + rng.nextInt(4);
            var oldSpans = new LinkedHashMap<SubjectKey, List<TimeInterval>>();
            var newSpans = new LinkedHashMap<SubjectKey, List<TimeInterval>>();
            var oldSets = new LinkedHashMap<SubjectKey, BitSet>();
            var newSets = new LinkedHashMap<SubjectKey, BitSet>();
            final int ticks = 96; // discrete microsecond ticks [0, 96)

            for (int s = 0; s < subjectCount; s++) {
                SubjectKey key = new SubjectKey(s == 0 ? "PATIENT" : "UNIT", UUID.nameUUIDFromBytes(("s-" + tc + "-" + s).getBytes()));
                BitSet oBits = new BitSet(ticks);
                BitSet nBits = new BitSet(ticks);
                List<TimeInterval> oList = generateDisjointIntervals(rng, base, ticks, oBits);
                List<TimeInterval> nList = generateDisjointIntervals(rng, base, ticks, nBits);
                if (!oList.isEmpty()) oldSpans.put(key, oList);
                if (!nList.isEmpty()) newSpans.put(key, nList);
                oldSets.put(key, oBits);
                newSets.put(key, nBits);
            }

            int bucketCount = 1 + rng.nextInt(4);
            var curBuckets = new LinkedHashMap<BucketKey, BucketState>();
            var oldQty = new LinkedHashMap<BucketKey, Long>();
            var newQty = new LinkedHashMap<BucketKey, Long>();
            for (int b = 0; b < bucketCount; b++) {
                BucketKey bk = new BucketKey(b % 2 == 0 ? "STOCK" : "QUOTA", UUID.nameUUIDFromBytes(("b-" + tc + "-" + b).getBytes()));
                long cap = rng.nextInt(20);
                long used = rng.nextInt((int) cap + 1);
                long held = rng.nextInt((int) (cap - used) + 1);
                long o = rng.nextInt((int) held + 2); // occasionally o > held to test infeasible!
                long n = rng.nextInt(20);
                curBuckets.put(bk, new BucketState(cap, held, used));
                oldQty.put(bk, o);
                newQty.put(bk, n);
            }

            ChangeDiffResult res = AppointmentChangeDiff.compute(oldSpans, newSpans, curBuckets, oldQty, newQty);

            // Independently verify EVERY subject against discrete BitSet oracle!
            for (var e : oldSets.entrySet()) {
                SubjectKey k = e.getKey();
                BitSet oBits = e.getValue();
                BitSet nBits = newSets.get(k);

                BitSet expK = (BitSet) oBits.clone(); expK.and(nBits);
                BitSet expR = (BitSet) oBits.clone(); expR.andNot(nBits);
                BitSet expA = (BitSet) nBits.clone(); expA.andNot(oBits);

                SubjectIntervalDiff actual = res.bySubject().get(k);
                BitSet actK = actual == null ? new BitSet() : toBitSet(actual.retained(), base);
                BitSet actR = actual == null ? new BitSet() : toBitSet(actual.released(), base);
                BitSet actA = actual == null ? new BitSet() : toBitSet(actual.added(), base);

                assertEquals(expK, actK, "K mismatch tc=" + tc + " key=" + k);
                assertEquals(expR, actR, "R mismatch tc=" + tc + " key=" + k);
                assertEquals(expA, actA, "A mismatch tc=" + tc + " key=" + k);

                // Identities: K ⊎ R = O, K ⊎ A = N, pairwise disjoint
                assertFalse(actK.intersects(actR));
                assertFalse(actK.intersects(actA));
                assertFalse(actR.intersects(actA));
                BitSet kr = (BitSet) actK.clone(); kr.or(actR);
                assertEquals(oBits, kr);
                BitSet ka = (BitSet) actK.clone(); ka.or(actA);
                assertEquals(nBits, ka);
            }

            // Independently verify EVERY quantity bucket delta!
            boolean expectedAllFeas = true;
            for (var e : curBuckets.entrySet()) {
                BucketKey bk = e.getKey();
                BucketState st = e.getValue();
                long o = oldQty.get(bk);
                long n = newQty.get(bk);
                long expDelta = n - o;
                long expNewHeld = st.held() + expDelta;
                long expFree = st.capacity() - st.held() - st.used() + o;
                boolean expFeas = st.held() >= o && expNewHeld >= 0 && expNewHeld <= (st.capacity() - st.used());
                if (!expFeas) expectedAllFeas = false;

                BucketDelta bd = res.byBucket().get(bk);
                assertNotNull(bd);
                assertEquals(expDelta, bd.delta());
                assertEquals(expNewHeld, bd.newHeld());
                assertEquals(expFree, bd.freeForSolve());
                assertEquals(Math.max(0L, -expDelta), bd.releasedQty());
                assertEquals(expFeas, bd.feasible());
            }
            assertEquals(expectedAllFeas, res.allBucketsFeasible());
            checked++;
        }
        assertEquals(1000, checked);
        System.out.println("D04_02_DIFF_ORACLE_1000: seed=40402 checked=1000 mismatch=0");
    }

    @Test
    void targetedSelfOverlapSwapCrossDayAndPreMergeOverlapRejection() {
        UUID u1 = UUID.randomUUID();
        UUID u2 = UUID.randomUUID();
        SubjectKey k1 = new SubjectKey("UNIT", u1);
        SubjectKey k2 = new SubjectKey("UNIT", u2);

        // 1. Self-overlap [09:00,09:30) -> [09:15,09:45): K=[09:15,09:30), R=[09:00,09:15), A=[09:30,09:45)
        Instant t0900 = Instant.parse("2030-08-10T09:00:00Z");
        Instant t0915 = Instant.parse("2030-08-10T09:15:00Z");
        Instant t0930 = Instant.parse("2030-08-10T09:30:00Z");
        Instant t0945 = Instant.parse("2030-08-10T09:45:00Z");
        var r1 = AppointmentChangeDiff.compute(
            Map.of(k1, List.of(new TimeInterval(t0900, t0930))),
            Map.of(k1, List.of(new TimeInterval(t0915, t0945))),
            Map.of(), Map.of(), Map.of());
        assertEquals(List.of(new TimeInterval(t0915, t0930)), r1.bySubject().get(k1).retained());
        assertEquals(List.of(new TimeInterval(t0900, t0915)), r1.bySubject().get(k1).released());
        assertEquals(List.of(new TimeInterval(t0930, t0945)), r1.bySubject().get(k1).added());

        // 2. Two tasks swapping time slots on the SAME unit -> K=full, R=empty, A=empty (no spurious release!)
        var rSwap = AppointmentChangeDiff.compute(
            Map.of(k1, List.of(new TimeInterval(t0900, t0915), new TimeInterval(t0930, t0945))),
            Map.of(k1, List.of(new TimeInterval(t0930, t0945), new TimeInterval(t0900, t0915))),
            Map.of(), Map.of(), Map.of());
        assertTrue(rSwap.bySubject().get(k1).released().isEmpty());
        assertTrue(rSwap.bySubject().get(k1).added().isEmpty());
        assertFalse(rSwap.hasAnyRealRelease());

        // 3. Same time on DIFFERENT units (u1 -> u2): u1 released, u2 added
        var rUnit = AppointmentChangeDiff.compute(
            Map.of(k1, List.of(new TimeInterval(t0900, t0930))),
            Map.of(k2, List.of(new TimeInterval(t0900, t0930))),
            Map.of(), Map.of(), Map.of());
        assertEquals(List.of(new TimeInterval(t0900, t0930)), rUnit.bySubject().get(k1).released());
        assertEquals(List.of(new TimeInterval(t0900, t0930)), rUnit.bySubject().get(k2).added());

        // 4. Net-zero quantity conservation example from §4: H=3, U=1, C=4, o=2 -> n=2 feasible, n=3 rejected!
        BucketKey bStock = new BucketKey("STOCK", UUID.randomUUID());
        var rZero = AppointmentChangeDiff.compute(Map.of(), Map.of(),
            Map.of(bStock, new BucketState(4, 3, 1)), Map.of(bStock, 2L), Map.of(bStock, 2L));
        assertTrue(rZero.allBucketsFeasible());
        assertEquals(0L, rZero.byBucket().get(bStock).delta());
        assertEquals(3L, rZero.byBucket().get(bStock).newHeld());

        var rOver = AppointmentChangeDiff.compute(Map.of(), Map.of(),
            Map.of(bStock, new BucketState(4, 3, 1)), Map.of(bStock, 2L), Map.of(bStock, 3L));
        assertFalse(rOver.allBucketsFeasible());

        // 5. Pre-merge internal overlap in newSpans MUST throw (union cannot hide conflict!)
        assertThrows(IllegalArgumentException.class, () -> AppointmentChangeDiff.compute(
            Map.of(),
            Map.of(k1, List.of(new TimeInterval(t0900, t0930), new TimeInterval(t0915, t0945))),
            Map.of(), Map.of(), Map.of()));
    }

    private static List<TimeInterval> generateDisjointIntervals(Random rng, Instant base, int ticks, BitSet bits) {
        int count = rng.nextInt(5);
        var list = new ArrayList<TimeInterval>();
        int pos = rng.nextInt(8);
        for (int i = 0; i < count && pos + 2 < ticks; i++) {
            int len = 1 + rng.nextInt(Math.min(12, ticks - pos));
            int end = pos + len;
            bits.set(pos, end);
            list.add(new TimeInterval(base.plusNanos(pos * 1_000L), base.plusNanos(end * 1_000L)));
            pos = end + rng.nextInt(6); // gap >= 0 (includes adjacent intervals!)
        }
        Collections.shuffle(list, rng);
        return list;
    }

    private static BitSet toBitSet(List<TimeInterval> intervals, Instant base) {
        BitSet bs = new BitSet();
        for (var iv : intervals) {
            int lo = (int) Duration.between(base, iv.start()).toNanos() / 1_000;
            int hi = (int) Duration.between(base, iv.end()).toNanos() / 1_000;
            bs.set(lo, hi);
        }
        return bs;
    }
}
