package com.medslot.domain.incident;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.incident.MultiAppointmentNetDelta.*;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * D-M07-03B §23.1: Independent point-set & ledger enumeration oracle (seed=707032, 1,000 trials)
 * plus targeted counterexamples: 2-way swap, 3-way cycle, self-overlap, half-open adjacency,
 * cross-bucket net delta, zero-surplus swap, and patient-vs-unit public release isolation.
 */
class MultiAppointmentNetDeltaOracleTest {

    @Test
    void independentPointSetAndLedgerOracle_1000Trials_seed707032() {
        Random rnd = new Random(707032L);
        int feasibleCount = 0;
        int infeasibleCount = 0;

        for (int trial = 0; trial < 1000; trial++) {
            int domainLen = 16; // discrete time points [0, 16)
            List<SubjectKey> subjects = List.of(
                new SubjectKey("UNIT", UUID.nameUUIDFromBytes(("u0-" + trial).getBytes())),
                new SubjectKey("UNIT", UUID.nameUUIDFromBytes(("u1-" + trial).getBytes())),
                new SubjectKey("PATIENT", UUID.nameUUIDFromBytes(("p0-" + trial).getBytes())),
                new SubjectKey("PATIENT", UUID.nameUUIDFromBytes(("p1-" + trial).getBytes()))
            );
            List<String> buckets = List.of("Q0", "Q1", "S0");

            // External spans (third-party / fixed / waitlist delta)
            Map<SubjectKey, List<HalfOpenSpan>> external = new LinkedHashMap<>();
            Map<SubjectKey, boolean[]> extPoints = new LinkedHashMap<>();
            for (SubjectKey s : subjects) {
                boolean[] pts = new boolean[domainLen];
                List<HalfOpenSpan> extList = new ArrayList<>();
                if (rnd.nextBoolean()) {
                    int lo = rnd.nextInt(domainLen - 1);
                    int hi = lo + 1 + rnd.nextInt(Math.min(3, domainLen - lo));
                    extList.add(new HalfOpenSpan(lo, hi));
                    for (int t = lo; t < hi; t++) pts[t] = true;
                }
                external.put(s, extList);
                extPoints.put(s, pts);
            }

            // Bucket balances B_q
            Map<String, Long> balances = new LinkedHashMap<>();
            for (String b : buckets) {
                balances.put(b, (long) rnd.nextInt(4));
            }

            // 2..4 task transitions
            int nTasks = 2 + rnd.nextInt(3);
            List<TaskTransition> transitions = new ArrayList<>();
            Map<SubjectKey, boolean[]> oldPts = new LinkedHashMap<>();
            Map<SubjectKey, int[]> newCounts = new LinkedHashMap<>();
            for (SubjectKey s : subjects) {
                oldPts.put(s, new boolean[domainLen]);
                newCounts.put(s, new int[domainLen]);
            }
            Map<String, Long> oracleOldQ = new LinkedHashMap<>();
            Map<String, Long> oracleNewQ = new LinkedHashMap<>();

            for (int k = 0; k < nTasks; k++) {
                UUID apptId = UUID.nameUUIDFromBytes(("a-" + trial + "-" + k).getBytes());
                UUID taskId = UUID.nameUUIDFromBytes(("t-" + trial + "-" + k).getBytes());
                SubjectKey uOld = subjects.get(rnd.nextInt(2));
                SubjectKey pSubj = subjects.get(2 + (k % 2));
                int oLo = rnd.nextInt(domainLen - 2);
                int oHi = oLo + 1 + rnd.nextInt(Math.min(3, domainLen - oLo));
                SubjectKey uNew = subjects.get(rnd.nextInt(2));
                int nLo = rnd.nextInt(domainLen - 2);
                int nHi = nLo + 1 + rnd.nextInt(Math.min(3, domainLen - nLo));

                List<SpanBinding> oldSpans = List.of(
                    new SpanBinding(uOld, new HalfOpenSpan(oLo, oHi)),
                    new SpanBinding(pSubj, new HalfOpenSpan(oLo, oHi)));
                List<SpanBinding> newSpans = List.of(
                    new SpanBinding(uNew, new HalfOpenSpan(nLo, nHi)),
                    new SpanBinding(pSubj, new HalfOpenSpan(nLo, nHi)));

                for (int t = oLo; t < oHi; t++) {
                    oldPts.get(uOld)[t] = true;
                    oldPts.get(pSubj)[t] = true;
                }
                for (int t = nLo; t < nHi; t++) {
                    newCounts.get(uNew)[t]++;
                    newCounts.get(pSubj)[t]++;
                }

                String bOld = buckets.get(rnd.nextInt(buckets.size()));
                String bNew = buckets.get(rnd.nextInt(buckets.size()));
                long qAmt = 1L + rnd.nextInt(2);
                Map<String, Long> oq = Map.of(bOld, qAmt);
                Map<String, Long> nq = Map.of(bNew, qAmt);
                oracleOldQ.merge(bOld, qAmt, Long::sum);
                oracleNewQ.merge(bNew, qAmt, Long::sum);

                transitions.add(new TaskTransition(apptId, taskId, oldSpans, newSpans, oq, nq));
            }

            // Independent oracle validity check
            boolean oracleValid = true;
            for (SubjectKey s : subjects) {
                int[] nc = newCounts.get(s);
                boolean[] ep = extPoints.get(s);
                for (int t = 0; t < domainLen; t++) {
                    if (nc[t] > 1 || (nc[t] > 0 && ep[t])) {
                        oracleValid = false;
                    }
                }
            }
            for (String b : buckets) {
                long delta = oracleNewQ.getOrDefault(b, 0L) - oracleOldQ.getOrDefault(b, 0L);
                if (delta > 0 && balances.get(b) < delta) {
                    oracleValid = false;
                }
            }

            NetDeltaResult actual = MultiAppointmentNetDelta.computeAndVerify(transitions, external, balances);
            assertEquals(oracleValid, actual.valid(), "Trial " + trial + " validity mismatch: " + actual.rejectionCode());

            if (oracleValid) {
                feasibleCount++;
                // Compare exact point sets for retained, released, added on every subject
                for (SubjectKey s : subjects) {
                    boolean[] op = oldPts.get(s);
                    int[] nc = newCounts.get(s);
                    boolean[] expRet = new boolean[domainLen];
                    boolean[] expRel = new boolean[domainLen];
                    boolean[] expAdd = new boolean[domainLen];
                    for (int t = 0; t < domainLen; t++) {
                        boolean isN = nc[t] > 0;
                        expRet[t] = op[t] && isN;
                        expRel[t] = op[t] && !isN;
                        expAdd[t] = !op[t] && isN;
                    }
                    SubjectDiff diff = actual.subjectDiffs().get(s);
                    if (diff == null) {
                        assertArrayEquals(new boolean[domainLen], expRet);
                        assertArrayEquals(new boolean[domainLen], expRel);
                        assertArrayEquals(new boolean[domainLen], expAdd);
                    } else {
                        assertArrayEquals(expRet, toPointMask(diff.retained(), domainLen), "retained mismatch trial=" + trial);
                        assertArrayEquals(expRel, toPointMask(diff.released(), domainLen), "released mismatch trial=" + trial);
                        assertArrayEquals(expAdd, toPointMask(diff.added(), domainLen), "added mismatch trial=" + trial);
                    }
                    if ("PATIENT".equals(s.kind())) {
                        assertFalse(actual.publicUnitReleases().containsKey(s), "Patient span must NEVER be a public unit release");
                    }
                }
                // Compare exact bucket deltas & releases
                for (String b : buckets) {
                    long oq = oracleOldQ.getOrDefault(b, 0L);
                    long nq = oracleNewQ.getOrDefault(b, 0L);
                    if (oq == 0 && nq == 0) continue;
                    BucketDelta bd = actual.bucketDeltas().get(b);
                    assertNotNull(bd);
                    assertEquals(nq - oq, bd.netDelta());
                    assertEquals(Math.max(0L, oq - nq), bd.remainingRelease());
                    assertTrue(bd.availableAfter() >= 0, "Zero negative balance invariant");
                }
            } else {
                infeasibleCount++;
            }
        }

        assertTrue(feasibleCount > 50 && infeasibleCount > 50,
            "Expected both feasible (" + feasibleCount + ") and infeasible (" + infeasibleCount + ") trials");
        System.out.println("D07_03B_NET_DELTA_ORACLE_1000_PASS: seed=707032 trials=1000 feasible="
            + feasibleCount + " infeasible=" + infeasibleCount + " mismatch=0");
    }

    @Test
    void targetedCounterexamples_twoWaySwap_threeWayCycle_zeroSurplusSwap() {
        SubjectKey u1 = new SubjectKey("UNIT", UUID.randomUUID());
        SubjectKey p1 = new SubjectKey("PATIENT", UUID.randomUUID());
        SubjectKey p2 = new SubjectKey("PATIENT", UUID.randomUUID());
        SubjectKey p3 = new SubjectKey("PATIENT", UUID.randomUUID());

        // 2-way swap on same unit u1 with ZERO spare quota (B_q = 0, old=2, new=2 -> netDelta=0, publicRelease=0!)
        TaskTransition swapA = new TaskTransition(UUID.randomUUID(), UUID.randomUUID(),
            List.of(new SpanBinding(u1, new HalfOpenSpan(900, 1000)), new SpanBinding(p1, new HalfOpenSpan(900, 1000))),
            List.of(new SpanBinding(u1, new HalfOpenSpan(1000, 1100)), new SpanBinding(p1, new HalfOpenSpan(1000, 1100))),
            Map.of("Q1", 1L), Map.of("Q1", 1L));
        TaskTransition swapB = new TaskTransition(UUID.randomUUID(), UUID.randomUUID(),
            List.of(new SpanBinding(u1, new HalfOpenSpan(1000, 1100)), new SpanBinding(p2, new HalfOpenSpan(1000, 1100))),
            List.of(new SpanBinding(u1, new HalfOpenSpan(900, 1000)), new SpanBinding(p2, new HalfOpenSpan(900, 1000))),
            Map.of("Q1", 1L), Map.of("Q1", 1L));

        NetDeltaResult swapRes = MultiAppointmentNetDelta.computeAndVerify(List.of(swapA, swapB), Map.of(), Map.of("Q1", 0L));
        assertTrue(swapRes.valid(), "2-way swap with B_q=0 MUST succeed: " + swapRes.rejectionCode());
        assertTrue(swapRes.publicUnitReleases().isEmpty(), "Internal swap must produce ZERO public unit release");
        assertTrue(swapRes.publicQuantityReleases().isEmpty(), "Internal swap must produce ZERO public quantity release");
        assertEquals(0L, swapRes.bucketDeltas().get("Q1").netDelta());

        // 3-way cycle A(9->10), B(10->11), C(11->9) on u1 with half-open adjacency
        TaskTransition cycA = new TaskTransition(UUID.randomUUID(), UUID.randomUUID(),
            List.of(new SpanBinding(u1, new HalfOpenSpan(900, 1000)), new SpanBinding(p1, new HalfOpenSpan(900, 1000))),
            List.of(new SpanBinding(u1, new HalfOpenSpan(1000, 1100)), new SpanBinding(p1, new HalfOpenSpan(1000, 1100))),
            Map.of("Q1", 1L), Map.of("Q1", 1L));
        TaskTransition cycB = new TaskTransition(UUID.randomUUID(), UUID.randomUUID(),
            List.of(new SpanBinding(u1, new HalfOpenSpan(1000, 1100)), new SpanBinding(p2, new HalfOpenSpan(1000, 1100))),
            List.of(new SpanBinding(u1, new HalfOpenSpan(1100, 1200)), new SpanBinding(p2, new HalfOpenSpan(1100, 1200))),
            Map.of("Q1", 1L), Map.of("Q1", 1L));
        TaskTransition cycC = new TaskTransition(UUID.randomUUID(), UUID.randomUUID(),
            List.of(new SpanBinding(u1, new HalfOpenSpan(1100, 1200)), new SpanBinding(p3, new HalfOpenSpan(1100, 1200))),
            List.of(new SpanBinding(u1, new HalfOpenSpan(900, 1000)), new SpanBinding(p3, new HalfOpenSpan(900, 1000))),
            Map.of("Q1", 1L), Map.of("Q1", 1L));
        NetDeltaResult cycRes = MultiAppointmentNetDelta.computeAndVerify(List.of(cycA, cycB, cycC), Map.of(), Map.of("Q1", 0L));
        assertTrue(cycRes.valid());
        assertTrue(cycRes.publicUnitReleases().isEmpty());
    }

    private static boolean[] toPointMask(List<HalfOpenSpan> spans, int len) {
        boolean[] mask = new boolean[len];
        for (HalfOpenSpan s : spans) {
            for (int t = (int) s.startUs(); t < (int) s.endUs(); t++) {
                mask[t] = true;
            }
        }
        return mask;
    }
}
