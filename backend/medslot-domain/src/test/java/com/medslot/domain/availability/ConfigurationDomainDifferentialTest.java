package com.medslot.domain.availability;

import com.medslot.domain.availability.CombinationAvailability.Combination;
import com.medslot.domain.availability.OffsetAvailability.Requirement;
import com.medslot.domain.availability.OffsetAvailability.StartRange;
import com.medslot.domain.availability.PatientCombinationAvailability.Patient;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConfigurationDomainDifferentialTest {
    static final Instant T = Instant.parse("2030-01-15T00:00:00Z");

    static Instant us(long micros) { return T.plusNanos(micros * 1000); }
    static TimeInterval interval(long a, long b) { return new TimeInterval(us(a), us(b)); }
    static Requirement req(String id, long fromMicros, long untilMicros, List<TimeInterval> windows) {
        return new Requirement(id, Duration.ofNanos(fromMicros * 1000), Duration.ofNanos(untilMicros * 1000), windows);
    }

    @Test void independentVerifierRejectsPatientPreparationAndCleanupOccupancyViolations() {
        var combination = new Combination("C", List.of("E"));
        var requirement = req("E", 0, 10_000_000, List.of(interval(0, 30_000_000)));
        var window = interval(0, 30_000_000);
        var duration = Duration.ofSeconds(10);
        var verifier = new SingleExamTimeVerifier();
        // Service [5s,15s) is inside window and does not overlap [17s,19s), but patient cleanup occupancy [5s,18s) does.
        var blockedCleanup = new Patient("P", List.of(interval(17_000_000, 19_000_000)));
        var rejected = verifier.verify(combination, Map.of("E", requirement), blockedCleanup, window, duration,
            us(5_000_000), Duration.ofSeconds(-5), Duration.ofSeconds(18));
        assertFalse(rejected.timeValid());
        assertTrue(rejected.violations().stream().anyMatch(v -> v.code().equals("PATIENT_CONFLICT")));
        // Swapping in the old service-only patient occupancy would incorrectly accept the same start.
        var wrongOffsets = verifier.verify(combination, Map.of("E", requirement), blockedCleanup, window, duration, us(5_000_000));
        assertTrue(wrongOffsets.timeValid());
        // Patient preparation occupancy before the service also conflicts with an earlier blocked interval.
        var blockedPreparation = new Patient("P", List.of(interval(0, 3_000_000)));
        var prepViolation = verifier.verify(combination, Map.of("E", requirement), blockedPreparation, window, duration,
            us(5_000_000), Duration.ofSeconds(-5), Duration.ofSeconds(18));
        assertFalse(prepViolation.timeValid());
        assertTrue(prepViolation.violations().stream().anyMatch(v -> v.code().equals("PATIENT_CONFLICT")));
        // Patient full occupancy leaving the request window is rejected too.
        var outside = verifier.verify(combination, Map.of("E", requirement), new Patient("P", List.of()), window, duration,
            us(0), Duration.ofSeconds(-5), Duration.ofSeconds(10));
        assertTrue(outside.violations().stream().anyMatch(v -> v.code().equals("PATIENT_OUTSIDE_WINDOW")));
    }

    @Test void fixedSeedMicrosecondDomainsMatchIndependentCellOracleIncludingPatientOffsets() {
        var random = new Random(20261214L);
        var offset = new OffsetAvailability();
        for (int trial = 0; trial < 1000; trial++) {
            long min = -150, max = 650;
            var requirements = new ArrayList<Requirement>();
            for (int r = 0; r < 4; r++) {
                var windows = new ArrayList<TimeInterval>();
                for (int n = 0; n < 1 + random.nextInt(3); n++) {
                    long start = -40 + random.nextInt(420);
                    long end = start + 1 + random.nextInt(140);
                    windows.add(interval(start, end));
                }
                long from = -random.nextInt(31);
                long until = from + 1 + random.nextInt(60);
                String id = r == 0 ? "PATIENT" : "R" + r;
                requirements.add(req(id, from, until, windows));
            }
            var bounds = new StartRange(us(-60), us(460));
            var result = offset.findStarts("C", requirements, bounds);

            // Independent microsecond-cell oracle with prefix sums over each requirement's free windows.
            int size = (int) (max - min);
            var coverage = new int[requirements.size()][];
            for (int r = 0; r < requirements.size(); r++) {
                var cells = new int[size + 1];
                var raw = new boolean[size];
                for (var w : requirements.get(r).freeWindows()) {
                    long s = Duration.between(T, w.start()).toNanos() / 1000;
                    long e = Duration.between(T, w.end()).toNanos() / 1000;
                    for (long cell = Math.max(min, s); cell < Math.min(max, e); cell++) raw[(int) (cell - min)] = true;
                }
                for (int i = 0; i < size; i++) cells[i + 1] = cells[i] + (raw[i] ? 1 : 0);
                coverage[r] = cells;
            }
            for (long start = -60; start <= 460; start++) {
                boolean expected = true;
                for (int r = 0; r < requirements.size(); r++) {
                    var requirement = requirements.get(r);
                    long fromMicros = requirement.fromStart().toNanos() / 1000;
                    long untilMicros = requirement.untilStart().toNanos() / 1000;
                    long occupiedFrom = start + fromMicros, occupiedUntil = start + untilMicros;
                    if (occupiedFrom < min || occupiedUntil > max
                        || coverage[r][(int) (occupiedUntil - min)] - coverage[r][(int) (occupiedFrom - min)] != occupiedUntil - occupiedFrom) {
                        expected = false;
                        break;
                    }
                }
                Instant point = us(start);
                boolean actual = result.starts().stream().anyMatch(v -> !point.isBefore(v.earliest()) && !point.isAfter(v.latest()));
                assertEquals(expected, actual, "trial=" + trial + " startUs=" + start);
            }
        }
    }

    @Test void independentVerifierAcceptsRepresentativeEndpointsAndRejectsNeighbours() {
        var random = new Random(20261214L);
        var offset = new OffsetAvailability();
        var verifier = new SingleExamTimeVerifier();
        for (int trial = 0; trial < 1000; trial++) {
            long durationUnits = 1 + random.nextInt(8);
            var resource = req("E", -random.nextInt(4) * 1_000_000L, durationUnits * 1_000_000L + random.nextInt(4) * 1_000_000L,
                List.of(interval(-5_000_000, 20_000_000 + random.nextInt(8) * 1_000_000L)));
            var resource2 = req("R", -random.nextInt(4) * 1_000_000L, durationUnits * 1_000_000L + random.nextInt(4) * 1_000_000L,
                List.of(interval(0, 25_000_000 + random.nextInt(8) * 1_000_000L)));
            long patientBefore = random.nextInt(5) * 1_000_000L;
            long patientAfter = random.nextInt(5) * 1_000_000L;
            var patientRequirement = req("PATIENT", -patientBefore, durationUnits * 1_000_000L + patientAfter,
                List.of(interval(-20_000_000, 30_000_000)));
            var requirements = List.of(resource, resource2, patientRequirement);
            var starts = offset.findStarts("C", requirements, new StartRange(us(-10_000_000), us(30_000_000))).starts();
            var combination = new Combination("C", List.of("E", "R"));
            var patient = new Patient("PATIENT", List.of());
            var window = interval(-20_000_000, 30_000_000);
            var duration = Duration.ofNanos(durationUnits * 1_000_000_000L);
            var byId = new HashMap<String, Requirement>();
            byId.put("E", resource); byId.put("R", resource2);
            for (var range : starts) {
                var atEarliest = verifier.verify(combination, byId, patient, window, duration, range.earliest(),
                    Duration.ofNanos(-patientBefore * 1000), duration.plusNanos(patientAfter * 1000));
                var atLatest = verifier.verify(combination, byId, patient, window, duration, range.latest(),
                    Duration.ofNanos(-patientBefore * 1000), duration.plusNanos(patientAfter * 1000));
                assertTrue(atEarliest.timeValid(), "trial=" + trial + " earliest=" + range.earliest());
                assertTrue(atLatest.timeValid(), "trial=" + trial + " latest=" + range.latest());
                var before = verifier.verify(combination, byId, patient, window, duration, range.earliest().minusNanos(1000),
                    Duration.ofNanos(-patientBefore * 1000), duration.plusNanos(patientAfter * 1000));
                var after = verifier.verify(combination, byId, patient, window, duration, range.latest().plusNanos(1000),
                    Duration.ofNanos(-patientBefore * 1000), duration.plusNanos(patientAfter * 1000));
                assertFalse(before.timeValid(), "trial=" + trial + " before earliest should fail");
                assertFalse(after.timeValid(), "trial=" + trial + " after latest should fail");
            }
        }
    }

    @Test void singleClosedPointAndMicrosecondGapAreNeverDroppedOrRounded() {
        var offset = new OffsetAvailability();
        // Free window [0,25s), duration 10s, preparation 5s, cleanup 10s -> exactly one start at 5s.
        var singleton = offset.findStarts("C", List.of(req("E", -5_000_000_000L, 20_000_000_000L, List.of(interval(0, 25_000_000_000L)))),
            new StartRange(us(0), us(100_000_000_000L))).starts();
        assertEquals(List.of(new StartRange(us(5_000_000_000L), us(5_000_000_000L))), singleton);
        // A one-microsecond gap between two windows must not be bridged.
        var gap = offset.findStarts("C", List.of(req("E", 0, 5_000_000L,
                List.of(interval(0, 10_000_000L), interval(10_000_001L, 20_000_000L)))),
            new StartRange(us(0), us(20_000_000L))).starts();
        assertEquals(2, gap.size());
        assertTrue(gap.getFirst().latest().isBefore(gap.getLast().earliest()));
    }
}
