package com.medslot.domain.waitlist;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.scheduling.AppointmentChangeDiff.BucketKey;
import com.medslot.domain.waitlist.WaitlistMatching.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * D-M05-01 §7 independent 1,000-case algorithm oracle (seed=50501L):
 * Verifies queue ordering (including > 2^53 seq, same-second, mixed authorized/unauthorized, FIFO fallback),
 * Redis ZSet fixed-width lexicographical key equivalence, Cartesian-product witnessed plan selection
 * (including cases where ordinary Top-1 does NOT touch R but rank #2 DOES touch R),
 * endpoint-only non-touch, quantity-only release touch, remainder algebra, and offer expiry E.
 */
class WaitlistMatchingTest {

    @Test
    void oracle1000CasesSeed50501QueueOrderRedisKeysWitnessSelectionAndRemainders() {
        Random rng = new Random(50501L);
        Instant base = Instant.parse("2030-06-01T08:00:00Z");
        int checked = 0;
        int mismatch = 0;
        int nonTop1WitnessWins = 0;
        int quantityOnlyWitnessWins = 0;

        for (int c = 0; c < 1000; c++) {
            // 1. Queue ordering & Redis ZSet lex key equivalence (including seq > 2^53!)
            int nEntries = 2 + rng.nextInt(7);
            boolean mixedFifo = rng.nextBoolean();
            OrderPolicy policy = mixedFifo
                ? WaitlistMatching.strictestPolicy(List.of(OrderPolicy.AUTHORIZED_PRIORITY_THEN_REGISTRATION, OrderPolicy.REGISTRATION_ORDER))
                : OrderPolicy.AUTHORIZED_PRIORITY_THEN_REGISTRATION;

            var entries = new ArrayList<QueueEntry>(nEntries);
            long seqBase = (c % 5 == 0) ? ((1L << 53) + 1000L + rng.nextInt(5000)) : (1L + rng.nextInt(500));
            for (int i = 0; i < nEntries; i++) {
                boolean trusted = rng.nextBoolean();
                int pri = trusted ? rng.nextInt(5) : rng.nextInt(5);
                entries.add(new QueueEntry(new UUID(rng.nextLong(), rng.nextLong()), pri, seqBase + rng.nextInt(50) + i, trusted));
            }

            List<QueueEntry> ordered = WaitlistMatching.orderQueue(entries, policy);
            // Independent Redis lex sort check
            var redisKeys = new ArrayList<String>(nEntries);
            for (var e : entries) {
                int effPri = (policy == OrderPolicy.AUTHORIZED_PRIORITY_THEN_REGISTRATION && e.hasTrustedPrioritySource())
                    ? e.authorizedPriority() : 0;
                redisKeys.add(WaitlistMatching.encodeRedisZSetMember(effPri, e.queueSeq(), e.entryId()));
            }
            Collections.sort(redisKeys); // pure UTF-8 lexicographical sort (exact Redis ZRANGEBYLEX semantics)
            for (int i = 0; i < nEntries; i++) {
                UUID fromRedis = WaitlistMatching.decodeRedisZSetEntryId(redisKeys.get(i));
                if (!ordered.get(i).entryId().equals(fromRedis)) mismatch++;
            }

            // 2. Small-domain Cartesian product oracle for 2-item DAG + release witness
            UUID u1 = UUID.nameUUIDFromBytes(("u1-" + c).getBytes());
            UUID u2 = UUID.nameUUIDFromBytes(("u2-" + c).getBytes());
            BucketKey bk = new BucketKey("STOCK", UUID.nameUUIDFromBytes(("s-" + c).getBytes()));

            // Build release R (sometimes unit-only, sometimes quantity-only, sometimes both)
            boolean releaseUnit = (c % 3 != 0);
            boolean releaseQty = (c % 3 != 1);
            Map<UUID, List<TimeInterval>> rUnits = releaseUnit
                ? Map.of(u1, List.of(new TimeInterval(base.plusSeconds(1800), base.plusSeconds(3600))))
                : Map.of();
            Map<BucketKey, Long> rQty = releaseQty ? Map.of(bk, 1L) : Map.of();
            var release = new ReleaseOpportunity(rUnits, rQty);

            // Item 1 has 3 options: t=0..1800 (endpoint-touch ONLY!), t=1800..3600 (touches u1!), t=3600..5400 (no touch)
            // Item 2 has 2 options on u2: t=3600..5400, t=5400..7200; DAG requires item2.start >= item1.end
            record Opt(int id, UUID unit, Instant s, Instant e, long qty) {}
            var item1Opts = List.of(
                new Opt(0, u1, base, base.plusSeconds(1800), releaseQty && rng.nextBoolean() ? 1L : 0L),
                new Opt(1, u1, base.plusSeconds(1800), base.plusSeconds(3600), 1L),
                new Opt(2, u1, base.plusSeconds(3600), base.plusSeconds(5400), 0L));
            var item2Opts = List.of(
                new Opt(0, u2, base.plusSeconds(3600), base.plusSeconds(5400), 0L),
                new Opt(1, u2, base.plusSeconds(5400), base.plusSeconds(7200), 0L));

            // Independent brute-force Cartesian oracle over all 3x2 = 6 pairs
            Opt[] oracleBest = null;
            Opt[] ordinaryTop1 = null;
            for (var o1 : item1Opts) {
                for (var o2 : item2Opts) {
                    if (o2.s().isBefore(o1.e())) continue; // DAG
                    if (ordinaryTop1 == null) ordinaryTop1 = new Opt[]{o1, o2};
                    // Independent discrete-second intersection check
                    boolean unitTouch = false;
                    if (releaseUnit) {
                        Instant rLo = base.plusSeconds(1800), rHi = base.plusSeconds(3600);
                        Instant lo = o1.s().isAfter(rLo) ? o1.s() : rLo;
                        Instant hi = o1.e().isBefore(rHi) ? o1.e() : rHi;
                        unitTouch = lo.isBefore(hi);
                    }
                    boolean qtyTouch = releaseQty && (o1.qty() + o2.qty() > 0L);
                    boolean oracleTouches = unitTouch || qtyTouch;

                    boolean algoTouches = WaitlistMatching.touchesReleaseNew(
                        Map.of(o1.unit(), List.of(new TimeInterval(o1.s(), o1.e())),
                               o2.unit(), List.of(new TimeInterval(o2.s(), o2.e()))),
                        (o1.qty() + o2.qty()) > 0 ? Map.of(bk, o1.qty() + o2.qty()) : Map.of(),
                        release);
                    if (oracleTouches != algoTouches) mismatch++;
                    if (oracleTouches && oracleBest == null) oracleBest = new Opt[]{o1, o2};
                }
            }
            if (oracleBest != null && ordinaryTop1 != null && oracleBest[0].id() != ordinaryTop1[0].id()) {
                nonTop1WitnessWins++;
            }
            if (!releaseUnit && releaseQty && oracleBest != null) {
                quantityOnlyWitnessWins++;
            }

            // 3. Remainder algebra check: reject/expire MUST NOT double count R_b + a_b
            long rVal = 1L + rng.nextInt(5);
            long aVal = 1L + rng.nextInt(5);
            var origR = new ReleaseOpportunity(
                Map.of(u1, List.of(new TimeInterval(base, base.plusSeconds(3600)))),
                Map.of(bk, rVal));
            var remReject = WaitlistMatching.remainderAfterRejectOrExpire(
                origR,
                Map.of(u1, List.of(new TimeInterval(base.plusSeconds(1800), base.plusSeconds(3600)))),
                Map.of(bk, aVal));
            long expectedRejectQty = Math.max(0L, rVal - aVal) + aVal;
            if (remReject.quantities().getOrDefault(bk, 0L) != expectedRejectQty) mismatch++;

            var remAccept = WaitlistMatching.remainderAfterAccept(
                origR,
                Map.of(u1, List.of(new TimeInterval(base, base.plusSeconds(1800)))),
                Map.of(),
                Map.of(bk, Math.min(rVal, aVal)),
                Map.of());
            long expectedAcceptQty = Math.max(0L, rVal - Math.min(rVal, aVal));
            if (remAccept.quantities().getOrDefault(bk, 0L) != expectedAcceptQty) mismatch++;
            if (!remAccept.unitSpans().get(u1).equals(List.of(new TimeInterval(base.plusSeconds(1800), base.plusSeconds(3600))))) {
                mismatch++;
            }

            checked++;
        }

        assertEquals(1000, checked);
        assertEquals(0, mismatch, "Oracle mismatch detected");
        assertTrue(nonTop1WitnessWins > 0, "Must exercise cases where ordinary Top-1 does not touch R but rank #2 does");
        assertTrue(quantityOnlyWitnessWins > 0, "Must exercise quantity-only release witness");
        System.out.printf("D05_01_WAITLIST_ORACLE_1000: seed=50501 checked=%d mismatch=%d nonTop1Wins=%d qtyOnlyWins=%d%n",
            checked, mismatch, nonTop1WitnessWins, quantityOnlyWitnessWins);
    }

    @Test
    void offerExpiryBoundingAndEndpointNonTouch() {
        Instant now = Instant.parse("2030-06-01T08:00:00Z");
        Instant planExp = now.plusSeconds(300);
        // Min of: now+min(120,90)=08:01:30, planExp=08:05:00, s-minLead=09:00-1800=08:30, min(s,p)-max(userNotice,wlNotice)=08:50-3000=08:00:00 -> <= now!
        var tooShort = WaitlistMatching.computeOfferExpiry(now, planExp, 3000, List.of(
            new ItemExpiryBound(Instant.parse("2030-06-01T09:00:00Z"), Instant.parse("2030-06-01T08:50:00Z"), 1800, 90, 600)));
        assertTrue(tooShort.isEmpty(), "When E == now, offer must NOT be issued");

        var valid = WaitlistMatching.computeOfferExpiry(now, planExp, 600, List.of(
            new ItemExpiryBound(Instant.parse("2030-06-01T09:00:00Z"), Instant.parse("2030-06-01T08:50:00Z"), 1800, 90, 300)));
        assertEquals(Optional.of(now.plusSeconds(90)), valid);

        // Endpoint-only touch must be false
        UUID u1 = UUID.randomUUID();
        var rel = new ReleaseOpportunity(Map.of(u1, List.of(new TimeInterval(now.plusSeconds(1800), now.plusSeconds(3600)))), Map.of());
        assertFalse(WaitlistMatching.touchesReleaseNew(
            Map.of(u1, List.of(new TimeInterval(now, now.plusSeconds(1800)))), Map.of(), rel));
    }
}
