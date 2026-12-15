package com.medslot.infrastructure.availability;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.domain.availability.BitSetTimeGrid;
import com.medslot.domain.availability.OffsetAvailability;
import com.medslot.domain.availability.OffsetAvailability.Requirement;
import com.medslot.domain.availability.OffsetAvailability.StartRange;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.infrastructure.availability.AvailabilityFacts.*;
import com.medslot.infrastructure.availability.BitSetAvailabilityEvaluator.Options;
import com.medslot.infrastructure.booking.AuthorityFactsReader;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * D-M03-02 §5.2 R2 Performance Benchmark (explicitly invoked via -Dit.test=R2BitSetBenchmarkIT).
 *
 * <p>Measures both pure-compute (Groups C/D/E across Small/Medium/Stress x Low/High fragmentation)
 * and real PostgreSQL end-to-end (Groups A/B/C/D at concurrency 1 & 4), enforcing 0 symmetric
 * difference between exact and BitSet full-domain recovery.
 */
class R2BitSetBenchmarkIT {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long SEED = 20261215L;

    @Test
    void runR2PureComputeAndRealPgBenchmarks() throws Exception {
        System.out.println("=== R2_ENV: jdk=" + System.getProperty("java.version")
            + " os=" + System.getProperty("os.name")
            + " cpus=" + Runtime.getRuntime().availableProcessors()
            + " maxHeapMB=" + (Runtime.getRuntime().maxMemory() / (1024 * 1024))
            + " seed=" + SEED + " ===");

        // 1. Pure-Compute Benchmark (C vs D vs E)
        runPureComputeScenario("SMALL_LOW_5M", 1, 8, 1, 2, 300_000_000L, 100, 3, 200);
        runPureComputeScenario("SMALL_HIGH_5M", 1, 8, 1, 24, 300_000_000L, 100, 3, 200);
        runPureComputeScenario("SMALL_LOW_1M", 1, 8, 1, 2, 60_000_000L, 50, 3, 100);
        runPureComputeScenario("SMALL_LOW_15M", 1, 8, 1, 2, 900_000_000L, 50, 3, 100);
        runPureComputeScenario("MEDIUM_LOW_5M", 4, 128, 3, 2, 300_000_000L, 50, 3, 100);
        runPureComputeScenario("MEDIUM_HIGH_5M", 4, 128, 3, 24, 300_000_000L, 50, 3, 100);
        runPureComputeScenario("STRESS_LOW_5M", 8, 1024, 7, 2, 300_000_000L, 20, 3, 30);
        runPureComputeScenario("STRESS_HIGH_5M", 8, 1024, 7, 24, 300_000_000L, 20, 3, 30);

        // 2. Real PostgreSQL End-to-End Benchmark (A vs B vs C vs D, concurrency 1 & 4)
        runRealPgBenchmark();
    }

    private void runPureComputeScenario(String label, int items, int totalMappings, int days,
                                        int blocksPerDay, long deltaMicros,
                                        int warmup, int rounds, int perRound) {
        Random rnd = new Random(SEED + label.hashCode());
        Instant origin = Instant.parse("2026-12-15T00:00:00Z");
        Instant winStart = origin;
        Instant winEnd = origin.plusSeconds(days * 86400L);
        StartRange winRange = new StartRange(winStart, winEnd.minusSeconds(1800));

        // Create shared pool of 16 resources (eq/room/staff) + 1 patient to model realistic resource sharing across mappings.
        int poolSize = 16;
        List<List<TimeInterval>> poolFree = new ArrayList<>();
        for (int r = 0; r < poolSize; r++) {
            poolFree.add(generateFreeWindows(rnd, winStart, days, blocksPerDay));
        }
        List<TimeInterval> patientFree = generateFreeWindows(rnd, winStart, days, Math.min(blocksPerDay, 4));

        // Build mapping list: each mapping uses patient + 3 resources (eq, room, staff).
        List<List<Requirement>> mappings = new ArrayList<>(totalMappings);
        for (int m = 0; m < totalMappings; m++) {
            int eIdx = m % 6;
            int rIdx = 6 + (m / 6) % 5;
            int sIdx = 11 + (m / 30) % 5;
            mappings.add(List.of(
                new Requirement("PATIENT", Duration.ofSeconds(-300), Duration.ofSeconds(1800 + 300), patientFree),
                new Requirement("EQ-" + eIdx, Duration.ofSeconds(0), Duration.ofSeconds(1800 + 300), poolFree.get(eIdx)),
                new Requirement("RM-" + rIdx, Duration.ofSeconds(0), Duration.ofSeconds(1800), poolFree.get(rIdx)),
                new Requirement("ST-" + sIdx, Duration.ofSeconds(0), Duration.ofSeconds(1800), poolFree.get(sIdx))
            ));
        }

        // Verify 0 symmetric difference BEFORE timing!
        List<List<StartRange>> exactRef = evalGroupC(mappings, winRange);
        var dCheck = evalGroupD(mappings, origin, winStart, winEnd, winRange, deltaMicros);
        assertEquals(exactRef.size(), dCheck.results().size());
        long totalExactMicros = 0L, totalMissing = 0L, totalExtra = 0L;
        for (int i = 0; i < exactRef.size(); i++) {
            totalExactMicros += BitSetTimeGrid.totalMicros(exactRef.get(i));
            totalMissing += BitSetTimeGrid.totalMicros(BitSetTimeGrid.subtractClosed(exactRef.get(i), dCheck.results().get(i)));
            totalExtra += BitSetTimeGrid.totalMicros(BitSetTimeGrid.subtractClosed(dCheck.results().get(i), exactRef.get(i)));
        }
        assertEquals(0L, totalMissing, "Group D missing micros in " + label);
        assertEquals(0L, totalExtra, "Group D extra micros in " + label);

        // Warmup
        for (int i = 0; i < warmup; i++) {
            evalGroupC(mappings, winRange);
            evalGroupD(mappings, origin, winStart, winEnd, winRange, deltaMicros);
            evalGroupE(mappings, origin, winStart, winEnd, winRange, deltaMicros);
        }

        long[] latC = new long[rounds * perRound];
        long[] latD = new long[rounds * perRound];
        long[] latE = new long[rounds * perRound];
        long sumBuildD = 0, sumAndRecD = 0, sumUncertain = 0, sumPossible = 0;
        long sink = 0;

        int idx = 0;
        for (int r = 0; r < rounds; r++) {
            for (int i = 0; i < perRound; i++) {
                long t0 = System.nanoTime();
                var rc = evalGroupC(mappings, winRange);
                latC[idx] = System.nanoTime() - t0;
                sink ^= rc.size();

                long t1 = System.nanoTime();
                var rd = evalGroupD(mappings, origin, winStart, winEnd, winRange, deltaMicros);
                latD[idx] = System.nanoTime() - t1;
                sumBuildD += rd.buildNanos();
                sumAndRecD += rd.andRecNanos();
                sumUncertain += rd.uncertainSlots();
                sumPossible += rd.possibleSlots();
                sink ^= rd.results().size();

                long t2 = System.nanoTime();
                var re = evalGroupE(mappings, origin, winStart, winEnd, winRange, deltaMicros);
                latE[idx] = System.nanoTime() - t2;
                sink ^= re;
                idx++;
            }
        }
        assertNotEquals(Long.MIN_VALUE, sink);

        double cP50 = percentileMs(latC, 50), cP95 = percentileMs(latC, 95), cP99 = percentileMs(latC, 99);
        double dP50 = percentileMs(latD, 50), dP95 = percentileMs(latD, 95), dP99 = percentileMs(latD, 99);
        double eP50 = percentileMs(latE, 50), eP95 = percentileMs(latE, 95);
        double uncertainRatio = sumPossible == 0 ? 0.0 : (100.0 * sumUncertain / sumPossible);
        double avgBuildMs = (sumBuildD / (double) idx) / 1e6;
        double avgAndRecMs = (sumAndRecD / (double) idx) / 1e6;

        System.out.printf(Locale.ROOT,
            "R2_PURE[%s] n=%d mappings=%d days=%d blocks=%d | C(p50=%.3fms p95=%.3fms p99=%.3fms) | D(p50=%.3fms p95=%.3fms p99=%.3fms build=%.3fms andRec=%.3fms unc=%.1f%%) | E(p50=%.3fms p95=%.3fms) | C/D_p50=%.2fx | err=0%n",
            label, idx, totalMappings, days, blocksPerDay,
            cP50, cP95, cP99, dP50, dP95, dP99, avgBuildMs, avgAndRecMs, uncertainRatio, eP50, eP95,
            cP50 / Math.max(0.0001, dP50));
    }

    private List<List<StartRange>> evalGroupC(List<List<Requirement>> mappings, StartRange win) {
        var oa = new OffsetAvailability();
        var out = new ArrayList<List<StartRange>>(mappings.size());
        for (int i = 0; i < mappings.size(); i++) {
            out.add(oa.findStarts("m" + i, mappings.get(i), win).starts());
        }
        return out;
    }

    private record GroupDOut(List<List<StartRange>> results, long buildNanos, long andRecNanos, long uncertainSlots, long possibleSlots) {}

    private GroupDOut evalGroupD(List<List<Requirement>> mappings, Instant origin, Instant winStart,
                                 Instant winEnd, StartRange win, long deltaMicros) {
        BitSetTimeGrid grid = new BitSetTimeGrid(origin, deltaMicros, winStart, winEnd);
        var winList = List.of(win);
        long tb0 = System.nanoTime();
        var winMask = grid.buildDualStartMask(winList);
        long buildNanos = System.nanoTime() - tb0;

        var cache = new HashMap<String, BitSetTimeGrid.DualStartMask>();
        var exactCache = new HashMap<String, List<StartRange>>();
        long andRecNanos = 0, uncertain = 0, possible = 0;
        var out = new ArrayList<List<StartRange>>(mappings.size());

        for (var reqs : mappings) {
            var masks = new ArrayList<BitSetTimeGrid.DualStartMask>(reqs.size() + 1);
            var exacts = new ArrayList<List<StartRange>>(reqs.size() + 1);
            masks.add(winMask);
            exacts.add(winList);
            for (var r : reqs) {
                String k = r.resourceId() + "|" + r.fromStart() + "|" + r.untilStart();
                var dm = cache.get(k);
                if (dm == null) {
                    long b0 = System.nanoTime();
                    var normalized = new com.medslot.domain.availability.ExactAvailability()
                        .findWindows(r.freeWindows(), List.of(), Duration.ofNanos(1));
                    var sr = new ArrayList<StartRange>(normalized.size());
                    for (var iv : normalized) {
                        Instant l = iv.start().minus(r.fromStart());
                        Instant u = iv.end().minus(r.untilStart());
                        if (!l.isAfter(u)) sr.add(new StartRange(l, u));
                    }
                    var merged = BitSetTimeGrid.mergeClosed(sr);
                    dm = grid.buildDualStartMask(merged);
                    buildNanos += (System.nanoTime() - b0);
                    cache.put(k, dm);
                    exactCache.put(k, merged);
                }
                masks.add(dm);
                exacts.add(exactCache.get(k));
            }
            long a0 = System.nanoTime();
            var rec = grid.intersectAndRecover(masks, exacts);
            andRecNanos += (System.nanoTime() - a0);
            uncertain += rec.stats().uncertainSlots();
            possible += rec.stats().possibleSlots();
            out.add(rec.ranges());
        }
        return new GroupDOut(out, buildNanos, andRecNanos, uncertain, possible);
    }

    private long evalGroupE(List<List<Requirement>> mappings, Instant origin, Instant winStart,
                            Instant winEnd, StartRange win, long deltaMicros) {
        BitSetTimeGrid grid = new BitSetTimeGrid(origin, deltaMicros, winStart, winEnd);
        var freeCache = new HashMap<String, BitSet>();
        long totalPts = 0;
        for (var reqs : mappings) {
            BitSet acc = null;
            for (var r : reqs) {
                BitSet free = freeCache.computeIfAbsent(r.resourceId(), k -> grid.projectFreeIntervals(r.freeWindows()).free());
                int p = (int) BitSetTimeGrid.ceilDiv(Math.max(0L, -r.fromStart().toNanos() / 1000L), deltaMicros);
                int q = (int) BitSetTimeGrid.ceilDiv(Math.max(0L, r.untilStart().toNanos() / 1000L), deltaMicros);
                BitSet v = BitSetTimeGrid.consecutiveKRunJump(free, grid.length(), p, q);
                if (acc == null) acc = v;
                else acc.and(v);
            }
            if (acc != null) totalPts += acc.cardinality();
        }
        return totalPts;
    }

    private List<TimeInterval> generateFreeWindows(Random rnd, Instant start, int days, int blocksPerDay) {
        var free = new ArrayList<TimeInterval>();
        for (int d = 0; d < days; d++) {
            Instant dayStart = start.plusSeconds(d * 86400L);
            int stepSec = 86400 / (blocksPerDay + 1);
            Instant cur = dayStart;
            for (int b = 0; b < blocksPerDay; b++) {
                int blockStartOffset = b * stepSec + 120 + rnd.nextInt(Math.max(1, stepSec / 3));
                int blockDur = 300 + rnd.nextInt(600);
                // Non-grid-aligned microsecond offset!
                Instant bStart = dayStart.plusSeconds(blockStartOffset).plusNanos((1 + rnd.nextInt(999)) * 1000L);
                Instant bEnd = bStart.plusSeconds(blockDur);
                Instant dayEnd = dayStart.plusSeconds(86400L);
                if (bEnd.isAfter(dayEnd)) bEnd = dayEnd;
                if (cur.isBefore(bStart)) free.add(new TimeInterval(cur, bStart));
                if (bEnd.isAfter(cur)) cur = bEnd;
            }
            Instant dayEnd = dayStart.plusSeconds(86400L);
            if (cur.isBefore(dayEnd)) free.add(new TimeInterval(cur, dayEnd));
        }
        return free;
    }

    private void runRealPgBenchmark() throws Exception {
        PGSimpleDataSource ds = DatabaseMigrations.environmentDataSource();
        String schema = "r2_bench_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        DatabaseMigrations.configure(ds, schema).migrate();
        ds.setCurrentSchema(schema + ",public");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        IdentityService identity = new IdentityService(ds);
        try {
            String tKey = "r2-" + schema.substring(9);
            var tenant = identity.bootstrap(tKey, "R2 Bench", "admin", "Str0ng!Pass1");
            UUID tid = tenant.id();
            Actor admin = identity.authenticate(identity.login(tKey, "admin", "Str0ng!Pass1").token());
            UUID dept = identity.createDepartment(admin, tid, "rad", "Radiology").id();
            UUID pat = identity.createPatient(admin, tid, "pat1", "Patient 1").id();

            LocalDate day = LocalDate.of(2030, 3, 10);
            Instant ds0 = day.atStartOfDay(ZoneOffset.UTC).toInstant();
            Instant de0 = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();

            var eq = identity.createEquipment(admin, tid, dept, "ct-1", "CT 1", "ct");
            var eqCap = identity.increaseResourceCapacity(admin, tid, CalendarResourceKind.EQUIPMENT, eq.id(), eq.version(), 2);
            long eqVer = identity.replaceEquipmentCapabilities(admin, tid, dept, eq.id(), eqCap.version(), List.of("ct")).version();
            eqVer = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq.id(), day, eqVer, "UTC",
                List.of(new CalendarWindow(ds0, de0)), List.of()).version();

            var room = identity.createRoom(admin, tid, dept, "rm-1", "Room 1");
            long rmVer = identity.replaceRoomEquipment(admin, tid, dept, room.id(), room.version(), List.of(eq.id())).version();
            rmVer = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, room.id(), day, rmVer, "UTC",
                List.of(new CalendarWindow(ds0, de0)), List.of()).version();

            var sm = identity.createStaff(admin, tid, dept, "st-1", "Tech 1");
            var sr = identity.createStaffResource(admin, tid, dept, sm.id(), StaffResourceKind.TECHNICIAN);
            long stVer = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, sr.id(), day, sr.version(), "UTC",
                List.of(new CalendarWindow(ds0, de0)), List.of()).version();

            var ex = identity.createExamItem(admin, tid, "ex-1", "Exam 1", "imaging", "");
            rmVer = identity.replaceRoomExamItems(admin, tid, dept, room.id(), rmVer, List.of(ex.id())).version();
            identity.replaceStaffQualifications(admin, tid, dept, sm.id(), stVer, List.of(ex.id()), List.of(eq.id()));

            var cons = identity.createConsumable(admin, tid, UUID.randomUUID(), dept, "dye-1", "Dye 1", "ml", 10);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq.id(), day, "UTC", 10, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, room.id(), day, "UTC", 10, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, sr.id(), day, "UTC", 10, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.CONSUMABLE, cons.id(), day, "UTC", 10, 0, 0);

            UUID combo = UUID.randomUUID();
            long ev = identity.editExamItemDuration(admin, tid, ex.id(), 1800, ex.version()).version();
            ev = identity.replaceExamResourceRequirements(admin, tid, ex.id(), ev, 1,
                List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
            ev = identity.replaceExamOccupationOffsets(admin, tid, ex.id(), ev, List.of(
                new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 300),
                new OccupationOffset(OccupationResourceKind.STAFF, 0, 0),
                new OccupationOffset(OccupationResourceKind.ROOM, 0, 0),
                new OccupationOffset(OccupationResourceKind.PATIENT, 300, 0))).version();
            ev = identity.replaceResourcePolicy(admin, tid, ex.id(), ev,
                List.of(new ResourceCombination(combo, List.of(eq.id()), List.of(sr.id()), List.of(room.id()))), List.of()).version();
            ev = identity.replaceBookingPolicy(admin, tid, ex.id(), ev, new BookingRules("UTC", day, day,
                0, 86400 * 3650, true, 0, true, 0, false, false, 600, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
            ev = identity.replaceExamConsumables(admin, tid, ex.id(), ev, List.of(new ConsumableNeed(cons.id(), 1))).version();
            var rule = identity.publishExamRule(admin, tid, ex.id(), ev, "R2 Pub");

            UUID orderId = UUID.randomUUID(), itemId = UUID.randomUUID();
            identity.createExamOrder(admin, tid, orderId, pat, List.of(new OrderItemInput(itemId, ex.id(), List.of())));
            var req = new ResourceSearchRequest.Request(orderId, 1,
                List.of(new ResourceSearchRequest.Item(itemId, rule.id(), rule.digest(), null, null)),
                ds0, de0, List.of());

            // Verify B == C == D on same RR snapshot first!
            identity.withReadOnlySnapshot(admin, tid, ctx -> {
                var cfg = new AvailabilitySnapshotReader(MAPPER).read(ctx, req, SearchBudgets.defaults());
                var facts = AuthorityFactsReader.readInSameSnapshot(ctx, cfg, ds0, de0);
                var unitMappings = new ArrayList<UnitAvailabilityBaseline.UnitParentMapping>();
                cfg.capacityUnits().forEach((k, us) -> us.forEach(u -> unitMappings.add(new UnitAvailabilityBaseline.UnitParentMapping(u.id(), k))));
                var sqlFree = UnitAvailabilityBaseline.computeSql(ctx.jdbc(), tid,
                    cfg.readStart(), cfg.readEnd(), ds0, de0, unitMappings, facts.unitBusy(), facts.actualUsage(), facts.patientBusy(), 200_000);
                var resB = InternalAvailabilityEvaluator.evaluate(cfg, req, facts, SearchBudgets.defaults(), sqlFree);
                var resC = InternalAvailabilityEvaluator.evaluate(cfg, req, facts, SearchBudgets.defaults());
                var resD = BitSetAvailabilityEvaluator.evaluate(cfg, req, facts, SearchBudgets.defaults(), null, Options.defaults());
                assertEquals(resB.candidates(), resC.candidates());
                assertEquals(resC.candidates(), resD.evaluation().candidates());
                return null;
            });

            // Measure B, C, D end-to-end at concurrency 1 and 4 (20 warmup, 3x25 measured = 75 samples each)
            for (int conc : new int[]{1, 4}) {
                double[] statsB = measurePgGroup(identity, admin, tid, req, ds0, de0, "B", conc, 15, 60);
                double[] statsC = measurePgGroup(identity, admin, tid, req, ds0, de0, "C", conc, 15, 60);
                double[] statsD = measurePgGroup(identity, admin, tid, req, ds0, de0, "D", conc, 15, 60);
                System.out.printf(Locale.ROOT,
                    "R2_PG[conc=%d n=60] | B(p50=%.2fms p95=%.2fms qps=%.1f) | C(p50=%.2fms p95=%.2fms qps=%.1f) | D(p50=%.2fms p95=%.2fms qps=%.1f) | B/D=%.2fx C/D=%.2fx%n",
                    conc, statsB[0], statsB[1], statsB[2], statsC[0], statsC[1], statsC[2], statsD[0], statsD[1], statsD[2],
                    statsB[0] / Math.max(0.01, statsD[0]), statsC[0] / Math.max(0.01, statsD[0]));
            }
        } finally {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    private double[] measurePgGroup(IdentityService identity, Actor admin, UUID tid,
                                    ResourceSearchRequest.Request req, Instant ds0, Instant de0,
                                    String group, int conc, int warmup, int totalSamples) throws Exception {
        Runnable task = () -> identity.withReadOnlySnapshot(admin, tid, ctx -> {
            var cfg = new AvailabilitySnapshotReader(MAPPER).read(ctx, req, SearchBudgets.defaults());
            var facts = AuthorityFactsReader.readInSameSnapshot(ctx, cfg, ds0, de0);
            if ("B".equals(group)) {
                var unitMappings = new ArrayList<UnitAvailabilityBaseline.UnitParentMapping>();
                cfg.capacityUnits().forEach((k, us) -> us.forEach(u -> unitMappings.add(new UnitAvailabilityBaseline.UnitParentMapping(u.id(), k))));
                var sqlFree = UnitAvailabilityBaseline.computeSql(ctx.jdbc(), tid,
                    cfg.readStart(), cfg.readEnd(), ds0, de0, unitMappings, facts.unitBusy(), facts.actualUsage(), facts.patientBusy(), 200_000);
                return InternalAvailabilityEvaluator.evaluate(cfg, req, facts, SearchBudgets.defaults(), sqlFree).candidates().size();
            } else if ("C".equals(group)) {
                return InternalAvailabilityEvaluator.evaluate(cfg, req, facts, SearchBudgets.defaults()).candidates().size();
            } else {
                return BitSetAvailabilityEvaluator.evaluate(cfg, req, facts, SearchBudgets.defaults(), null, Options.defaults()).evaluation().candidates().size();
            }
        });

        for (int i = 0; i < warmup; i++) task.run();

        long[] lats = new long[totalSamples];
        ExecutorService pool = Executors.newFixedThreadPool(conc);
        long wall0 = System.nanoTime();
        try {
            List<Future<Long>> futs = new ArrayList<>(totalSamples);
            for (int i = 0; i < totalSamples; i++) {
                futs.add(pool.submit(() -> {
                    long t0 = System.nanoTime();
                    task.run();
                    return System.nanoTime() - t0;
                }));
            }
            for (int i = 0; i < totalSamples; i++) lats[i] = futs.get(i).get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        double wallSec = (System.nanoTime() - wall0) / 1e9;
        return new double[]{percentileMs(lats, 50), percentileMs(lats, 95), totalSamples / wallSec};
    }

    private static double percentileMs(long[] nanos, int p) {
        long[] copy = nanos.clone();
        Arrays.sort(copy);
        int idx = Math.min(copy.length - 1, Math.max(0, (int) Math.ceil(p / 100.0 * copy.length) - 1));
        return copy[idx] / 1e6;
    }
}
