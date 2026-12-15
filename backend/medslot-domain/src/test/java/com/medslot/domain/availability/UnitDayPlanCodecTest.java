package com.medslot.domain.availability;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.availability.UnitDayPlanCodec.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * Independent correctness tests for {@link UnitDayPlanCodec} (D-M03-03 §3.1 & §6).
 */
class UnitDayPlanCodecTest {

    @Test
    void goldenRedisBitOrderAndSlot108Example() {
        // Golden vector: bits {0, 7, 8, 63, 64} -> first 9 bytes = 81 80 00 00 00 00 00 01 80
        byte[] bits = new byte[9];
        for (int idx : new int[]{0, 7, 8, 63, 64}) {
            UnitDayPlanCodec.setRedisBit(bits, idx);
        }
        byte[] expected = new byte[]{
            (byte) 0x81, (byte) 0x80, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01, (byte) 0x80
        };
        assertArrayEquals(expected, bits);

        // §3.1 example: busy [09:01, 09:31) on 5-minute grid (delta=300s, slot 108 = 09:00..09:05, slot 114 = 09:30..09:35)
        UUID tid = UUID.randomUUID(), uid = UUID.randomUUID();
        LocalDate day = LocalDate.of(2026, 12, 15);
        Instant dayStart = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        var busy = List.of(new TimeInterval(dayStart.plusSeconds(9 * 3600 + 60), dayStart.plusSeconds(9 * 3600 + 31 * 60)));
        EncodedSlice enc = UnitDayPlanCodec.encodeFromBusy(tid, uid, day, 300_000_000L, 103L, busy);
        DecodedSlice dec = UnitDayPlanCodec.decode(enc.bytes(), tid, uid, day, 300_000_000L, 103L);

        var expectedFree = new ExactAvailability().findWindows(
            List.of(new TimeInterval(dayStart, dayStart.plusSeconds(86400))), busy, Duration.ofNanos(1));
        assertEquals(expectedFree, dec.freeSegments());
        // Verify F=0, P=1 at slots 108 and 114, and F=P=0 at 109..113 directly in raw bytes
        int fOff = UnitDayPlanCodec.HEADER_BYTES;
        int pOff = fOff + 36; // ceil(288/8) = 36 bytes
        byte[] fArr = Arrays.copyOfRange(enc.bytes(), fOff, fOff + 36);
        byte[] pArr = Arrays.copyOfRange(enc.bytes(), pOff, pOff + 36);
        assertFalse(UnitDayPlanCodec.getRedisBit(fArr, 108));
        assertTrue(UnitDayPlanCodec.getRedisBit(pArr, 108));
        assertFalse(UnitDayPlanCodec.getRedisBit(fArr, 114));
        assertTrue(UnitDayPlanCodec.getRedisBit(pArr, 114));
        for (int s = 109; s <= 113; s++) {
            assertFalse(UnitDayPlanCodec.getRedisBit(fArr, s));
            assertFalse(UnitDayPlanCodec.getRedisBit(pArr, s));
        }
        assertTrue(UnitDayPlanCodec.getRedisBit(fArr, 107));
        assertTrue(UnitDayPlanCodec.getRedisBit(fArr, 115));
    }

    @Test
    void roundTrip10000SlicesAcrossThreeDeltasAndLargeVersions() {
        Random rnd = new Random(20261215L);
        long[] deltas = {60_000_000L, 300_000_000L, 900_000_000L};
        long[] versions = {1L, (1L << 53) - 1, 1L << 53, (1L << 53) + 1, Long.MAX_VALUE};
        UUID tid = UUID.randomUUID(), uid = UUID.randomUUID();
        LocalDate day = LocalDate.of(2026, 12, 15);
        Instant dayStart = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant dayEnd = dayStart.plusSeconds(86400);

        for (int t = 0; t < 10_000; t++) {
            long delta = deltas[t % deltas.length];
            long ver = versions[t % versions.length];
            int mode = t % 5;
            List<TimeInterval> busy = new ArrayList<>();
            if (mode == 0) {
                // empty busy (full free)
            } else if (mode == 1) {
                // full busy
                busy.add(new TimeInterval(dayStart, dayEnd));
            } else if (mode == 2) {
                // multi-fragment inside single slot
                long base = 10 * delta;
                busy.add(new TimeInterval(BitSetTimeGrid.addMicros(dayStart, base + 10_000_000L),
                    BitSetTimeGrid.addMicros(dayStart, base + 20_000_000L)));
                busy.add(new TimeInterval(BitSetTimeGrid.addMicros(dayStart, base + 30_000_000L),
                    BitSetTimeGrid.addMicros(dayStart, base + 40_000_000L)));
            } else {
                int count = 1 + rnd.nextInt(12);
                for (int k = 0; k < count; k++) {
                    long s = Math.abs(rnd.nextLong()) % (UnitDayPlanCodec.UTC_DAY_MICROS - 1000L);
                    long dur = 1L + (Math.abs(rnd.nextLong()) % 7_200_000_000L);
                    long e = Math.min(UnitDayPlanCodec.UTC_DAY_MICROS, s + dur);
                    busy.add(new TimeInterval(BitSetTimeGrid.addMicros(dayStart, s), BitSetTimeGrid.addMicros(dayStart, e)));
                }
            }
            var expectedFree = new ExactAvailability().findWindows(List.of(new TimeInterval(dayStart, dayEnd)), busy, Duration.ofNanos(1));
            EncodedSlice enc = UnitDayPlanCodec.encodeFromBusy(tid, uid, day, delta, ver, busy);
            DecodedSlice dec = UnitDayPlanCodec.decode(enc.bytes(), tid, uid, day, delta, ver);
            assertEquals(expectedFree, dec.freeSegments(), "round-trip mismatch at trial=" + t);
            assertEquals(enc.sha256Hex(), dec.sha256Hex());
        }
    }

    @Test
    void version19FormattingAndCorruptionRejection() {
        assertEquals("0000000000000000001", UnitDayPlanCodec.formatVersion19(1L));
        assertEquals("9223372036854775807", UnitDayPlanCodec.formatVersion19(Long.MAX_VALUE));
        assertTrue(UnitDayPlanCodec.formatVersion19((1L << 53) + 1)
            .compareTo(UnitDayPlanCodec.formatVersion19(1L << 53)) > 0);

        UUID tid = UUID.randomUUID(), uid = UUID.randomUUID();
        LocalDate day = LocalDate.of(2026, 12, 15);
        EncodedSlice enc = UnitDayPlanCodec.encodeFromBusy(tid, uid, day, 300_000_000L, 5L, List.of());

        // Wrong version rejected
        assertThrows(IllegalArgumentException.class, () ->
            UnitDayPlanCodec.decode(enc.bytes(), tid, uid, day, 300_000_000L, 6L));
        // Corrupted byte rejected
        byte[] bad = enc.bytes().clone();
        bad[UnitDayPlanCodec.HEADER_BYTES] ^= 0x01;
        assertThrows(IllegalArgumentException.class, () ->
            UnitDayPlanCodec.decode(bad, tid, uid, day, 300_000_000L, 5L));
    }
}
