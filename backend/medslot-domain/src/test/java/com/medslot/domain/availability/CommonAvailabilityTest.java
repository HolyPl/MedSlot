package com.medslot.domain.availability;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import static org.junit.jupiter.api.Assertions.*;

class CommonAvailabilityTest {
    private static final Instant BASE = Instant.parse("2026-12-09T00:00:00Z");
    private final CommonAvailability algorithm = new CommonAvailability();
    private static TimeInterval w(int a, int b) { return new TimeInterval(BASE.plusSeconds(a), BASE.plusSeconds(b)); }
    @Test void selectedDeviceStaffRoomHaveTwoCommonWindows() {
        assertEquals(List.of(w(10, 20), w(40, 50)), algorithm.findWindows(List.of(
                List.of(w(0, 30), w(40, 60)), List.of(w(10, 25), w(35, 55)),
                List.of(w(5, 20), w(40, 50))), Duration.ofSeconds(10)));
    }
    @Test void normalizesAdjacentOverlappingUnsortedAndDuplicateWindows() {
        assertEquals(List.of(w(5, 25)), algorithm.findWindows(List.of(
                List.of(w(10, 20), w(0, 10), w(15, 30), w(0, 10)), List.of(w(5, 25))), Duration.ofSeconds(20)));
    }
    @Test void touchingEndpointsAndEmptyResourceProduceNoWindow() {
        assertEquals(List.of(), algorithm.findWindows(List.of(List.of(w(0, 10)), List.of(w(10, 20))), Duration.ofNanos(1)));
        assertEquals(List.of(), algorithm.findWindows(List.of(List.of(w(0, 10)), List.of()), Duration.ofSeconds(1)));
        assertEquals(List.of(), algorithm.findWindows(List.of(List.of(w(0, 10)), List.of(w(5, 15))), Duration.ofSeconds(6)));
        assertEquals(List.of(w(0, 10)), algorithm.findWindows(List.of(List.of(w(0, 10))), Duration.ofSeconds(10)));
    }
    @Test void exactNanosecondIntersectionAcrossMidnight() {
        Instant t = Instant.parse("2026-12-09T23:59:59.999999999Z");
        var expected = new TimeInterval(t, t.plusNanos(2));
        assertEquals(List.of(expected), algorithm.findWindows(List.of(
                List.of(new TimeInterval(t.minusSeconds(1), t.plusNanos(2))),
                List.of(new TimeInterval(t, t.plusSeconds(1)))), Duration.ofNanos(2)));
    }
    @Test void rejectsMalformedInputEvenAfterEmptyResourceAndPreservesInputs() {
        assertThrows(IllegalArgumentException.class, () -> algorithm.findWindows(List.of(), Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> algorithm.findWindows(List.of(List.of()), Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> algorithm.findWindows(List.of(List.of()), Duration.ofSeconds(-1)));
        assertThrows(NullPointerException.class, () -> algorithm.findWindows(null, Duration.ofSeconds(1)));
        assertThrows(NullPointerException.class, () -> algorithm.findWindows(List.of(List.of()), null));
        assertThrows(NullPointerException.class, () -> algorithm.findWindows(Arrays.asList(List.of(), null), Duration.ofSeconds(1)));
        assertThrows(NullPointerException.class, () -> algorithm.findWindows(List.of(List.of(), Arrays.asList((TimeInterval)null)), Duration.ofSeconds(1)));
        var inner = new ArrayList<>(List.of(w(20, 30), w(0, 10)));
        var outer = new ArrayList<List<TimeInterval>>(List.of(inner));
        var result = algorithm.findWindows(outer, Duration.ofSeconds(1));
        assertEquals(List.of(w(20, 30), w(0, 10)), inner);
        assertEquals(List.of(inner), outer);
        assertThrows(UnsupportedOperationException.class, () -> result.add(w(40, 50)));
        assertEquals(List.of(), algorithm.findWindows(outer, Duration.ofSeconds(Long.MAX_VALUE)));
    }
    @Test void independentCellOracleAndResourcePermutation() {
        var random = new Random(20261209L);
        for (int trial = 0; trial < 3000; trial++) {
            var resources = new ArrayList<List<TimeInterval>>();
            for (int r = 0, count = 1 + random.nextInt(5); r < count; r++) {
                var windows = new ArrayList<TimeInterval>();
                for (int n = 0, size = random.nextInt(8); n < size; n++) {
                    int a = random.nextInt(30); windows.add(w(a, a + 1 + random.nextInt(30 - a)));
                }
                resources.add(windows);
            }
            int minimum = 1 + random.nextInt(8);
            var expected = new ArrayList<TimeInterval>();
            int run = -1;
            for (int cell = 0; cell <= 30; cell++) {
                final Instant t = BASE.plusSeconds(cell);
                boolean free = cell < 30 && resources.stream().allMatch(ws -> ws.stream().anyMatch(
                        v -> !t.isBefore(v.start()) && t.isBefore(v.end())));
                if (free && run < 0) run = cell;
                if (!free && run >= 0) { if (cell - run >= minimum) expected.add(w(run, cell)); run = -1; }
            }
            assertEquals(expected, algorithm.findWindows(resources, Duration.ofSeconds(minimum)), "trial=" + trial);
            java.util.Collections.reverse(resources);
            assertEquals(expected, algorithm.findWindows(resources, Duration.ofSeconds(minimum)));
        }
    }
}
