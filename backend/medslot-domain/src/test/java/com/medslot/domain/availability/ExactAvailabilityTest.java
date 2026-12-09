package com.medslot.domain.availability;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** Exact boundary cases and an independent bounded cell oracle. */
class ExactAvailabilityTest {
    private final ExactAvailability algorithm = new ExactAvailability();
    private static final Instant BASE = Instant.parse("2026-12-09T00:00:00Z");
    private static TimeInterval interval(long start, long end) {
        return new TimeInterval(BASE.plusSeconds(start), BASE.plusSeconds(end));
    }
    private static void equal(Object expected, Object actual) {
        if (!expected.equals(actual)) throw new AssertionError("expected=" + expected + ", actual=" + actual);
    }
    private static void rejects(Class<? extends Throwable> type, Runnable operation) {
        try { operation.run(); } catch (Throwable e) {
            if (type.isInstance(e)) return;
            throw new AssertionError("wrong exception", e);
        }
        throw new AssertionError("expected " + type.getSimpleName());
    }
    @Test void noOccupancyAndExactDuration() {
        equal(List.of(interval(0, 20)), algorithm.findWindows(List.of(interval(0, 20)), List.of(), Duration.ofSeconds(20)));
        equal(List.of(), algorithm.findWindows(List.of(interval(0, 20)), List.of(), Duration.ofSeconds(21)));
    }
    @Test void overlappingAndAdjacentOpeningsAreContinuous() {
        equal(List.of(interval(0, 50)), algorithm.findWindows(
                List.of(interval(20, 40), interval(0, 20), interval(10, 30), interval(40, 50)), List.of(), Duration.ofSeconds(45)));
    }
    @Test void overlappingAdjacentAndContainedBlocks() {
        equal(List.of(interval(0, 10), interval(40, 60)), algorithm.findWindows(List.of(interval(0, 60)),
                List.of(interval(20, 30), interval(10, 25), interval(30, 40), interval(12, 18)), Duration.ofSeconds(10)));
    }
    @Test void blocksOutsideAndAcrossOpeningBoundaries() {
        equal(List.of(interval(10, 20), interval(40, 50)), algorithm.findWindows(
                List.of(interval(0, 20), interval(30, 60)),
                List.of(interval(-20, 10), interval(20, 40), interval(50, 80)), Duration.ofSeconds(10)));
    }
    @Test void adjacentBlockDoesNotOverlap() {
        equal(List.of(interval(0, 20)), algorithm.findWindows(List.of(interval(0, 20)),
                List.of(interval(-10, 0), interval(20, 30)), Duration.ofSeconds(1)));
    }
    @Test void emptyAndFullyBlocked() {
        equal(List.of(), algorithm.findWindows(List.of(), List.of(interval(0, 10)), Duration.ofSeconds(1)));
        equal(List.of(), algorithm.findWindows(List.of(interval(0, 10)), List.of(interval(-1, 11)), Duration.ofSeconds(1)));
    }
    @Test void preservesNanosecondsAndCrossMidnight() {
        Instant start = Instant.parse("2026-12-09T23:59:59.123456789Z");
        TimeInterval full = new TimeInterval(start, start.plusSeconds(2));
        TimeInterval block = new TimeInterval(start.plusNanos(1), start.plusSeconds(1));
        equal(List.of(new TimeInterval(start, start.plusNanos(1)), new TimeInterval(start.plusSeconds(1), start.plusSeconds(2))),
                algorithm.findWindows(List.of(full), List.of(block), Duration.ofNanos(1)));
    }
    @Test void rejectsInvalidIntervalsAndDurationEvenWithEmptyInput() {
        rejects(IllegalArgumentException.class, () -> interval(1, 1));
        rejects(IllegalArgumentException.class, () -> interval(2, 1));
        rejects(NullPointerException.class, () -> new TimeInterval(null, BASE));
        rejects(IllegalArgumentException.class, () -> algorithm.findWindows(List.of(), List.of(), Duration.ZERO));
        rejects(IllegalArgumentException.class, () -> algorithm.findWindows(List.of(), List.of(), Duration.ofSeconds(-1)));
        rejects(NullPointerException.class, () -> algorithm.findWindows(null, List.of(), Duration.ofSeconds(1)));
        rejects(NullPointerException.class, () -> algorithm.findWindows(List.of(), null, Duration.ofSeconds(1)));
        rejects(NullPointerException.class, () -> algorithm.findWindows(List.of(), List.of(), null));
        var bad = new ArrayList<TimeInterval>(); bad.add(null);
        rejects(NullPointerException.class, () -> algorithm.findWindows(bad, List.of(), Duration.ofSeconds(1)));
    }
    @Test void doesNotMutateInputsAndReturnsImmutableOutput() {
        var opens = new ArrayList<>(List.of(interval(20, 40), interval(0, 10)));
        var blocks = new ArrayList<>(List.of(interval(25, 30)));
        var before = List.copyOf(opens);
        var result = algorithm.findWindows(opens, blocks, Duration.ofSeconds(1));
        equal(before, opens); equal(List.of(interval(25, 30)), blocks);
        rejects(UnsupportedOperationException.class, () -> result.add(interval(80, 90)));
    }
    @Test void hugeDurationDoesNotOverflowEndpointArithmetic() {
        equal(List.of(), algorithm.findWindows(List.of(interval(0, 10)), List.of(), Duration.ofSeconds(Long.MAX_VALUE)));
    }
    @Test void fixedSeedMatchesIndependentCellOracle() {
        Random random = new Random(20261208L);
        for (int trial = 0; trial < 5000; trial++) {
            var opens = randomIntervals(random);
            var blocks = randomIntervals(random);
            int minimum = 1 + random.nextInt(10);
            // Independent bounded oracle: check each one-second cell, never sort/merge/subtract intervals.
            var expected = new ArrayList<TimeInterval>();
            int runStart = -1;
            for (int cell = 0; cell <= 60; cell++) {
                final int c = cell;
                boolean free = cell < 60 && opens.stream().anyMatch(i -> covers(i, c))
                        && blocks.stream().noneMatch(i -> covers(i, c));
                if (free && runStart < 0) runStart = cell;
                if (!free && runStart >= 0) {
                    if (cell - runStart >= minimum) expected.add(interval(runStart, cell));
                    runStart = -1;
                }
            }
            equal(expected, algorithm.findWindows(opens, blocks, Duration.ofSeconds(minimum)));
        }
    }
    private static boolean covers(TimeInterval i, int cell) {
        return !BASE.plusSeconds(cell).isBefore(i.start()) && BASE.plusSeconds(cell).isBefore(i.end());
    }
    private static List<TimeInterval> randomIntervals(Random r) {
        var result = new ArrayList<TimeInterval>();
        int size = r.nextInt(10);
        for (int i = 0; i < size; i++) {
            int start = r.nextInt(60); result.add(interval(start, start + 1 + r.nextInt(60 - start)));
        }
        return result;
    }
}

