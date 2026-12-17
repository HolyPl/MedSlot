package com.medslot.domain.fulfillment;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.fulfillment.FulfillmentTimeModel.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * Independent 1,000-case oracle (seed=60601) + exact §4/§5 edge cases for FulfillmentTimeModel (D-M06-01 §6).
 */
class FulfillmentTimeModelTest {

    @Test
    void specExampleAndMicrosecondBoundaryCases() {
        // §4 exact example: 09:00 start, d=20m, equipment cleanup c=5m, buffer b=3m -> Uj=09:28
        Instant s = Instant.parse("2026-12-20T09:00:00Z");
        UUID pat = UUID.randomUUID(), eq = UUID.randomUUID();
        var bounds = List.of(
            new SubjectBound("PATIENT", pat, s.plusSeconds(20 * 60 + 3 * 60), 0), // U=09:23, c=0 -> Bj=09:23
            new SubjectBound("UNIT", eq, s.plusSeconds(20 * 60 + 5 * 60 + 3 * 60), 5 * 60)); // U=09:28, c=5m -> Bj=09:23

        // 09:23:00.000000 -> absorbed exactly!
        var absorbed = FulfillmentTimeModel.derive(s, 1200, s, s, s.plusSeconds(23 * 60), null, false, s.plusSeconds(23 * 60), bounds);
        assertEquals(s.plusSeconds(23 * 60), absorbed.latestAllowedEnd());
        assertEquals(180_000_000L, absorbed.absorbableBufferMicros());
        assertFalse(absorbed.exceedsBuffer());
        assertTrue(absorbed.extensions().isEmpty());

        // 09:23:00.000001 (+1us!) -> exceeds buffer by 1us!
        Instant plus1Us = s.plusSeconds(23 * 60).plusNanos(1_000);
        var spill1Us = FulfillmentTimeModel.derive(s, 1200, s, s, plus1Us, null, false, plus1Us, bounds);
        assertTrue(spill1Us.exceedsBuffer());
        assertEquals(2, spill1Us.extensions().size());
        assertEquals(1L, spill1Us.extensions().get(1).extensionMicros());
        assertEquals(new TimeInterval(s.plusSeconds(28 * 60), s.plusSeconds(28 * 60).plusNanos(1_000)),
            spill1Us.extensions().get(1).extensionInterval());

        // 09:24:00 -> equipment extension [09:28, 09:29); next task at 09:29 does NOT overlap [09:28, 09:29)!
        Instant end24 = s.plusSeconds(24 * 60);
        var spill1m = FulfillmentTimeModel.derive(s, 1200, s, s, end24, null, false, end24, bounds);
        TimeInterval eqExt = spill1m.extensions().get(1).extensionInterval();
        assertEquals(new TimeInterval(s.plusSeconds(28 * 60), s.plusSeconds(29 * 60)), eqExt);
        TimeInterval nextSlot = new TimeInterval(s.plusSeconds(29 * 60), s.plusSeconds(35 * 60));
        assertFalse(eqExt.start().isBefore(nextSlot.end()) && nextSlot.start().isBefore(eqExt.end()));

        // Negative elapsed/actual duration must throw (never clamped to 0!)
        assertThrows(IllegalStateException.class, () ->
            FulfillmentTimeModel.derive(s, 1200, s, s.plusSeconds(10), null, null, false, s.plusSeconds(5), bounds));
        assertThrows(IllegalStateException.class, () ->
            FulfillmentTimeModel.derive(s, 1200, s, s.plusSeconds(10), s.plusSeconds(10), null, false, s.plusSeconds(20), bounds));

        // Attendance rules: unconfigured vs 5m late vs 15m no-show review (checked-in never no-show)
        assertEquals(AttendanceStatus.UNCONFIGURED,
            FulfillmentTimeModel.evaluateAttendance(s, null, s.plusSeconds(900), false, 300, 900));
        assertEquals(AttendanceStatus.ON_TIME,
            FulfillmentTimeModel.evaluateAttendance(s, s.plusSeconds(300), s.plusSeconds(300), true, 300, 900));
        assertEquals(AttendanceStatus.LATE,
            FulfillmentTimeModel.evaluateAttendance(s, s.plusSeconds(300).plusNanos(1_000), s.plusSeconds(301), true, 300, 900));
        assertEquals(AttendanceStatus.LATE,
            FulfillmentTimeModel.evaluateAttendance(s, s.plusSeconds(1000), s.plusSeconds(1200), true, 300, 900));
        assertEquals(AttendanceStatus.PENDING_CHECK_IN,
            FulfillmentTimeModel.evaluateAttendance(s, null, s.plusSeconds(900).minusNanos(1_000), true, 300, 900));
        assertEquals(AttendanceStatus.NO_SHOW_REVIEW_REQUIRED,
            FulfillmentTimeModel.evaluateAttendance(s, null, s.plusSeconds(900), true, 300, 900));

        // Combined progress: C < N with U == 0 must NEVER report FULLY_COMPLETED
        var partial = FulfillmentTimeModel.deriveCombinedProgress(3, 2, 1, 0, 0);
        assertEquals(CombinedProgressStatus.PARTIALLY_COMPLETED_REMAINING_CANCELLED, partial.status());
        assertEquals(0, partial.pendingTasks());
        assertEquals(CombinedProgressStatus.FULLY_COMPLETED,
            FulfillmentTimeModel.deriveCombinedProgress(3, 3, 0, 0, 0).status());
        assertEquals(CombinedProgressStatus.ALL_CANCELLED,
            FulfillmentTimeModel.deriveCombinedProgress(3, 0, 3, 0, 0).status());
    }

    @Test
    void independentOracleSeed60601OneThousandCases() {
        var rng = new Random(60601L);
        int absorbedCount = 0;
        int spilledCount = 0;
        int multiSubjectSameTargetHits = 0;
        int crossDayCases = 0;
        int zeroBufferCases = 0;

        for (int trial = 0; trial < 1000; trial++) {
            // Alternate near midnight to force cross-day cases
            Instant base = (trial % 4 == 0)
                ? Instant.parse("2026-12-20T23:45:00Z").plusNanos(rng.nextInt(999_999) * 1_000L)
                : Instant.parse("2026-12-20T08:00:00Z").plusSeconds(rng.nextInt(3600)).plusNanos(rng.nextInt(999_999) * 1_000L);
            if (trial % 4 == 0) crossDayCases++;

            int d = 600 + rng.nextInt(1800); // 10..40 min
            int subjectCount = 2 + rng.nextInt(3); // patient + 1..3 units
            boolean zeroBuf = (trial % 5 == 0);
            if (zeroBuf) zeroBufferCases++;

            var bounds = new ArrayList<SubjectBound>();
            var subjectIds = new ArrayList<UUID>();
            long minBjUs = Long.MAX_VALUE;
            for (int j = 0; j < subjectCount; j++) {
                UUID sid = UUID.randomUUID();
                subjectIds.add(sid);
                int cj = j == 0 ? rng.nextInt(120) : rng.nextInt(600);
                int bj = zeroBuf ? 0 : rng.nextInt(600);
                Instant uj = base.plusSeconds((long) d + cj + bj);
                bounds.add(new SubjectBound(j == 0 ? "PATIENT" : "UNIT", sid, uj, cj));
                long bjUs = FulfillmentTimeModel.microsBetween(Instant.EPOCH, uj) - cj * 1_000_000L;
                if (bjUs < minBjUs) minBjUs = bjUs;
            }

            boolean started = rng.nextBoolean();
            boolean ended = started && rng.nextBoolean();
            Instant startedAt = started ? base.plusSeconds(rng.nextInt(600)).plusNanos(rng.nextInt(1000) * 1_000L) : null;
            Instant endedAt = ended ? startedAt.plusSeconds(d - 120 + rng.nextInt(900)).plusNanos(rng.nextInt(1000) * 1_000L) : null;
            Instant asOf;
            if (ended) {
                asOf = endedAt.plusSeconds(rng.nextInt(60));
            } else if (started) {
                asOf = startedAt.plusSeconds(rng.nextInt(d + 900)).plusNanos(rng.nextInt(1000) * 1_000L);
            } else {
                asOf = base.plusSeconds(rng.nextInt(900));
            }

            // Generate 6 downstream candidate tasks spanning various subjects and +/-1us boundaries
            record DownstreamTask(UUID id, Map<UUID, TimeInterval> spansBySubject) {}
            var downstream = new ArrayList<DownstreamTask>();
            for (int k = 0; k < 6; k++) {
                var spans = new LinkedHashMap<UUID, TimeInterval>();
                int hitSubjects = 1 + rng.nextInt(subjectCount);
                for (int h = 0; h < hitSubjects; h++) {
                    SubjectBound sb = bounds.get(h);
                    // Place right at Uj, Uj - 1us, Uj + 1us, or random offset
                    long offsetUs = switch (k % 4) {
                        case 0 -> 0L;
                        case 1 -> -1L;
                        case 2 -> 1L;
                        default -> rng.nextInt(900) * 1_000_000L;
                    };
                    Instant ds = sb.occupiedUpper().plusNanos(offsetUs * 1_000L);
                    spans.put(sb.subjectId(), new TimeInterval(ds, ds.plusSeconds(600)));
                }
                downstream.add(new DownstreamTask(UUID.randomUUID(), spans));
            }

            // System under test
            var res = FulfillmentTimeModel.derive(base, d, started ? base : null, startedAt, endedAt, null, false, asOf, bounds);

            // Independent oracle (recomputed from scratch in pure epoch microseconds, never calling FulfillmentTimeModel helpers)
            long baseUs = base.getEpochSecond() * 1_000_000L + base.getNano() / 1_000L;
            long asOfUs = asOf.getEpochSecond() * 1_000_000L + asOf.getNano() / 1_000L;
            long pUs;
            if (ended) {
                pUs = endedAt.getEpochSecond() * 1_000_000L + endedAt.getNano() / 1_000L;
            } else if (started) {
                long stUs = startedAt.getEpochSecond() * 1_000_000L + startedAt.getNano() / 1_000L;
                pUs = Math.max(stUs + d * 1_000_000L, asOfUs);
            } else {
                pUs = Math.max(baseUs, asOfUs) + d * 1_000_000L;
            }

            assertEquals(minBjUs, res.latestAllowedEnd().getEpochSecond() * 1_000_000L + res.latestAllowedEnd().getNano() / 1_000L);
            assertEquals(pUs, res.expectedEnd().getEpochSecond() * 1_000_000L + res.expectedEnd().getNano() / 1_000L);

            var oracleImpacted = new LinkedHashSet<UUID>();
            var sutImpacted = new LinkedHashSet<UUID>();
            var hitCountByTask = new HashMap<UUID, Integer>();

            for (SubjectBound sb : bounds) {
                long ujUs = sb.occupiedUpper().getEpochSecond() * 1_000_000L + sb.occupiedUpper().getNano() / 1_000L;
                long protEndUs = pUs + sb.cleanupSeconds() * 1_000_000L;
                if (protEndUs > ujUs) {
                    for (var dt : downstream) {
                        TimeInterval sp = dt.spansBySubject().get(sb.subjectId());
                        if (sp != null) {
                            long dsUs = sp.start().getEpochSecond() * 1_000_000L + sp.start().getNano() / 1_000L;
                            long deUs = sp.end().getEpochSecond() * 1_000_000L + sp.end().getNano() / 1_000L;
                            if (ujUs < deUs && dsUs < protEndUs) {
                                oracleImpacted.add(dt.id());
                                hitCountByTask.merge(dt.id(), 1, Integer::sum);
                            }
                        }
                    }
                }
            }
            for (var ext : res.extensions()) {
                for (var dt : downstream) {
                    TimeInterval sp = dt.spansBySubject().get(ext.subjectId());
                    if (sp != null && ext.extensionInterval().start().isBefore(sp.end()) && sp.start().isBefore(ext.extensionInterval().end())) {
                        sutImpacted.add(dt.id());
                    }
                }
            }

            assertEquals(oracleImpacted, sutImpacted, "Downstream impact mismatch on trial " + trial);
            if (res.exceedsBuffer()) spilledCount++; else absorbedCount++;
            if (hitCountByTask.values().stream().anyMatch(c -> c >= 2)) multiSubjectSameTargetHits++;
        }

        assertTrue(absorbedCount > 0 && spilledCount > 0 && multiSubjectSameTargetHits > 0);
        System.out.println("D06_01_FULFILLMENT_ORACLE_1000: seed=60601 checked=1000 absorbed=" + absorbedCount
            + " spilled=" + spilledCount + " crossDay=" + crossDayCases + " zeroBuffer=" + zeroBufferCases
            + " multiSubjectSameTarget=" + multiSubjectSameTargetHits + " mismatch=0");
    }
}
