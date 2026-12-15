package com.medslot.domain.availability;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.availability.BitSetTimeGrid.DualStartMask;
import com.medslot.domain.availability.OffsetAvailability.StartRange;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * Independent correctness oracle & property tests for {@link BitSetTimeGrid} (D-M03-02 §5.1).
 * Seeds: 20261215 (dev), 20261216 / 20261217 (acceptance).
 */
class BitSetTimeGridTest {

    @Test
    void exhaustiveSmallBitstringsAllN1To10AndAllPQ() {
        int cases = 0;
        for (int n = 1; n <= 10; n++) {
            int totalMasks = 1 << n;
            for (int mask = 0; mask < totalMasks; mask++) {
                BitSet free = new BitSet(n);
                for (int b = 0; b < n; b++) {
                    if (((mask >>> b) & 1) != 0) free.set(b);
                }
                for (int p = 0; p <= n + 1; p++) {
                    for (int q = 0; q <= n + 1 - p; q++) {
                        if (p + q == 0) continue;
                        BitSet oracle = BitSetTimeGrid.consecutiveKBruteForce(free, n, p, q);
                        BitSet slide = BitSetTimeGrid.consecutiveKSlidingWindow(free, n, p, q);
                        BitSet jump = BitSetTimeGrid.consecutiveKRunJump(free, n, p, q);
                        assertEquals(oracle, slide, "slide mismatch n=" + n + " mask=" + mask + " p=" + p + " q=" + q);
                        assertEquals(oracle, jump, "jump mismatch n=" + n + " mask=" + mask + " p=" + p + " q=" + q);
                        cases++;
                    }
                }
            }
        }
        assertTrue(cases > 50_000, "expected >50k exhaustive cases, got " + cases);
    }

    @Test
    void randomBitVectors10000PlusIncluding64BitWordBoundaries() {
        Random rnd = new Random(20261216L);
        int[] lengths = {0, 1, 63, 64, 65, 127, 128, 129, 276, 288, 300, 2016};
        int total = 0;
        for (int trial = 0; trial < 10_500; trial++) {
            int n = lengths[trial % lengths.length];
            BitSet free = new BitSet(n);
            int mode = trial % 5;
            if (mode == 0) {
                // empty
            } else if (mode == 1) {
                free.set(0, n);
            } else if (mode == 2 && n > 0) {
                free.set(0);
                free.set(n - 1);
            } else {
                double density = (mode == 3) ? 0.25 : 0.80;
                for (int i = 0; i < n; i++) {
                    if (rnd.nextDouble() < density) free.set(i);
                }
            }
            int p = n == 0 ? 0 : rnd.nextInt(Math.min(n + 2, 20));
            int q = n == 0 ? 1 : 1 + rnd.nextInt(Math.min(n + 2, 20));
            BitSet oracle = BitSetTimeGrid.consecutiveKBruteForce(free, n, p, q);
            BitSet slide = BitSetTimeGrid.consecutiveKSlidingWindow(free, n, p, q);
            BitSet jump = BitSetTimeGrid.consecutiveKRunJump(free, n, p, q);
            assertEquals(oracle, slide, "seed=20261216 trial=" + trial + " n=" + n + " p=" + p + " q=" + q);
            assertEquals(oracle, jump, "seed=20261216 trial=" + trial + " n=" + n + " p=" + p + " q=" + q);
            total++;
        }
        assertEquals(10_500, total);
    }

    @Test
    void microsecondSmallDomain2000CasesIndependentPointOracle() {
        Random rnd = new Random(20261217L);
        long[] deltas = {1L, 3L, 7L, 64L};
        Instant origin = Instant.parse("2026-12-15T00:00:00Z");
        int cases = 2_200;
        for (int c = 0; c < cases; c++) {
            long delta = deltas[c % deltas.length];
            int winLen = 64 + rnd.nextInt(449); // <= 512us
            int haloBefore = rnd.nextInt(32); // negative j0 test!
            Instant readStart = BitSetTimeGrid.addMicros(origin, -haloBefore);
            Instant readEnd = BitSetTimeGrid.addMicros(origin, winLen);
            BitSetTimeGrid grid = new BitSetTimeGrid(origin, delta, readStart, readEnd);

            int numSubjects = 2 + rnd.nextInt(3);
            List<DualStartMask> masks = new ArrayList<>();
            List<List<StartRange>> exactLists = new ArrayList<>();
            // Independent point-by-point truth array over [0, winLen]
            boolean[] truth = new boolean[winLen + 1];
            Arrays.fill(truth, true);

            for (int s = 0; s < numSubjects; s++) {
                int segCount = rnd.nextInt(5);
                List<StartRange> segs = new ArrayList<>();
                boolean[] subjTruth = new boolean[winLen + 1];
                for (int k = 0; k < segCount; k++) {
                    int l = rnd.nextInt(winLen + 1);
                    int u = l + rnd.nextInt(Math.min(64, winLen - l + 1));
                    segs.add(new StartRange(
                        BitSetTimeGrid.addMicros(origin, l),
                        BitSetTimeGrid.addMicros(origin, u)));
                    for (int t = l; t <= u; t++) subjTruth[t] = true;
                }
                List<StartRange> merged = BitSetTimeGrid.mergeClosed(segs);
                DualStartMask dm = grid.buildDualStartMask(merged);
                // Verify ALL <= truth <= MAY for every slot of this subject
                for (int idx = 0; idx < grid.length(); idx++) {
                    long mathJ = grid.j0() + idx;
                    long sLo = mathJ * delta;
                    long sHi = (mathJ + 1) * delta - 1;
                    boolean allIn = true, anyIn = false;
                    for (long t = sLo; t <= sHi; t++) {
                        boolean in = (t >= 0 && t <= winLen) && subjTruth[(int) t];
                        if (!in) allIn = false;
                        if (in) anyIn = true;
                    }
                    if (dm.allBit(idx)) assertTrue(allIn, "ALL false positive at case=" + c + " slot=" + idx);
                    if (anyIn) assertTrue(dm.mayBit(idx), "MAY false negative at case=" + c + " slot=" + idx);
                }
                for (int t = 0; t <= winLen; t++) truth[t] &= subjTruth[t];
                masks.add(dm);
                exactLists.add(merged);
            }

            var rec = grid.intersectAndRecover(masks, exactLists);
            // Convert truth[] to expected closed ranges independently
            List<StartRange> expected = new ArrayList<>();
            int t = 0;
            while (t <= winLen) {
                if (!truth[t]) { t++; continue; }
                int u = t;
                while (u + 1 <= winLen && truth[u + 1]) u++;
                expected.add(new StartRange(
                    BitSetTimeGrid.addMicros(origin, t),
                    BitSetTimeGrid.addMicros(origin, u)));
                t = u + 1;
            }
            assertEquals(expected, rec.ranges(), "symmetric diff != 0 at case=" + c + " delta=" + delta);
            assertEquals(0L, BitSetTimeGrid.totalMicros(BitSetTimeGrid.subtractClosed(expected, rec.ranges())));
            assertEquals(0L, BitSetTimeGrid.totalMicros(BitSetTimeGrid.subtractClosed(rec.ranges(), expected)));
        }
    }

    @Test
    void singletonMicrosecondSolutionNonGridDstAndCorruptionDetection() {
        // 1. Single microsecond solution at 09:02:00.000001Z (5-minute grid has 0 conservative points, must still recover!)
        Instant origin = Instant.parse("2026-12-15T00:00:00Z");
        Instant readStart = Instant.parse("2026-12-15T08:00:00Z");
        Instant readEnd = Instant.parse("2026-12-15T12:00:00Z");
        BitSetTimeGrid grid = new BitSetTimeGrid(origin, 300_000_000L, readStart, readEnd);

        Instant p1 = Instant.parse("2026-12-15T09:01:00Z");
        Instant p2 = Instant.parse("2026-12-15T09:02:00.000001Z");
        Instant p3 = Instant.parse("2026-12-15T09:04:00Z");
        var listA = List.of(new StartRange(p1, p2));
        var listB = List.of(new StartRange(p2, p3));
        var rec = grid.intersectAndRecover(
            List.of(grid.buildDualStartMask(listA), grid.buildDualStartMask(listB)),
            List.of(listA, listB));
        assertEquals(List.of(new StartRange(p2, p2)), rec.ranges());

        // 2. DST 23h and 25h days in America/New_York
        ZoneId ny = ZoneId.of("America/New_York");
        Instant springStart = LocalDate.of(2026, 3, 8).atStartOfDay(ny).toInstant();
        Instant springEnd = LocalDate.of(2026, 3, 9).atStartOfDay(ny).toInstant();
        assertEquals(276, new BitSetTimeGrid(springStart, 300_000_000L, springStart, springEnd).length());

        Instant fallStart = LocalDate.of(2026, 11, 1).atStartOfDay(ny).toInstant();
        Instant fallEnd = LocalDate.of(2026, 11, 2).atStartOfDay(ny).toInstant();
        assertEquals(300, new BitSetTimeGrid(fallStart, 300_000_000L, fallStart, fallEnd).length());

        // 3. Corruption detection
        DualStartMask clean = grid.buildDualStartMask(listA);
        assertTrue(clean.verifyIntegrity());
        DualStartMask corrupted = clean.withCorruptedBit(false, 0);
        assertFalse(corrupted.verifyIntegrity());
        assertThrows(IllegalStateException.class, () ->
            grid.intersectAndRecover(List.of(corrupted), List.of(listA)));
    }
}
