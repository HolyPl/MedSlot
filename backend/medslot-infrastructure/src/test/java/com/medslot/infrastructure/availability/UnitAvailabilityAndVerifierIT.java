package com.medslot.infrastructure.availability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.domain.availability.OffsetAvailability;
import com.medslot.domain.availability.SingleExamTimeVerifier;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.infrastructure.availability.AvailabilityFacts.*;
import com.medslot.infrastructure.availability.AvailabilitySnapshot.ResourceKey;
import com.medslot.infrastructure.availability.FixedScheduleVerifier.*;
import com.medslot.infrastructure.availability.UnitAvailabilityBaseline.UnitParentMapping;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase II read-side verification (r3 §8.1, §8.2, §8.6):
 * - 1000-case seed=20261214 PG parameterized SQL vs independent Java ExactAvailability differential
 * - Per-unit free domains, open actual usage, patient blocks, stock & general-quota filtering
 * - Independent deterministic whole-order FixedScheduleVerifier (DAG, offsets, aggregated stock/quota, stale, unknown)
 */
class UnitAvailabilityAndVerifierIT {
    private static final long SEED = 20261214L;
    private static final String PASSWORD = "SyntheticPassword!2026";
    private static final LocalDate DAY = LocalDate.of(2030, 3, 10);

    private PGSimpleDataSource ds;
    private JdbcTemplate jdbc;
    private String schema;
    private IdentityService identity;
    private Actor admin;
    private UUID tenantId;
    private UUID deptId;
    private UUID patientId;

    @BeforeEach
    void setup() {
        ds = DatabaseMigrations.environmentDataSource();
        schema = "r3_read_" + UUID.randomUUID().toString().replace("-", "");
        DatabaseMigrations.configure(ds, schema).migrate();
        ds.setCurrentSchema(schema + ",public");
        jdbc = new JdbcTemplate(ds);
        identity = new IdentityService(ds);
        var tenant = identity.bootstrap("r3-" + UUID.randomUUID().toString().substring(0, 8), "R3 Read Center", "admin", PASSWORD);
        tenantId = tenant.id();
        String token = identity.login(tenant.key(), "admin", PASSWORD).token();
        admin = identity.authenticate(token);
        deptId = identity.createDepartment(admin, tenantId, "imaging", "Imaging").id();
        patientId = identity.createPatient(admin, tenantId, "pat-a", "Synthetic Patient A").id();
    }

    @AfterEach
    void cleanup() {
        if (jdbc != null && schema != null) {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test
    void sqlAndJavaUnitDifferenceMatchAcross1000SeededCasesAndIndependentMicrosecondVerifier() {
        var rng = new Random(SEED);
        Instant baseDayStart = DAY.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant readStart = baseDayStart.plusSeconds(8 * 3600);
        Instant readEnd = baseDayStart.plusSeconds(18 * 3600);
        Instant winStart = baseDayStart.plusSeconds(9 * 3600);
        Instant winEnd = baseDayStart.plusSeconds(17 * 3600);

        // Create 500 parent rooms, each with 2 concrete capacity units = 1000 distinct unit cases.
        var mappings = new ArrayList<UnitParentMapping>(1000);
        var unitBusy = new ArrayList<UnitBusy>();
        var actualUsage = new ArrayList<ActualUsage>();
        var roomIds = new ArrayList<UUID>(500);
        var openByRoom = new HashMap<UUID, List<TimeInterval>>();
        var blockByRoom = new HashMap<UUID, List<TimeInterval>>();

        for (int i = 0; i < 500; i++) {
            var room = identity.createRoom(admin, tenantId, deptId, "r-" + i, "Room " + i);
            UUID roomId = room.id();
            roomIds.add(roomId);
            var cap = identity.increaseResourceCapacity(admin, tenantId, CalendarResourceKind.ROOM, roomId, room.version(), 2);
            long ver = cap.version();

            // Random OPEN and BREAK windows with microsecond precision.
            Instant o1Start = baseDayStart.plusSeconds(8 * 3600 + rng.nextInt(1800)).plusNanos(rng.nextInt(5) * 1000L);
            Instant o1End = o1Start.plusSeconds(3600 + rng.nextInt(7200)).plusNanos(rng.nextInt(5) * 1000L);
            Instant o2Start = o1End.plusSeconds(rng.nextInt(1800)); // Sometimes adjacent (0s gap)!
            Instant o2End = o2Start.plusSeconds(3600 + rng.nextInt(7200));
            var opens = new ArrayList<CalendarWindow>();
            opens.add(new CalendarWindow(o1Start, o1End));
            opens.add(new CalendarWindow(o2Start, o2End));
            var breaks = new ArrayList<CalendarWindow>();
            if (rng.nextBoolean()) {
                Instant bStart = o1Start.plusSeconds(600 + rng.nextInt(600));
                Instant bEnd = bStart.plusSeconds(300 + rng.nextInt(600));
                if (bEnd.isBefore(o1End)) breaks.add(new CalendarWindow(bStart, bEnd));
            }
            var cal = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.ROOM, roomId, DAY, ver, "UTC", opens, breaks);
            ver = cal.version();

            var roomBlocks = new ArrayList<TimeInterval>();
            for (var b : breaks) roomBlocks.add(new TimeInterval(b.start(), b.end()));
            if (rng.nextInt(3) == 0) {
                Instant mStart = baseDayStart.plusSeconds(9 * 3600 + rng.nextInt(14400)).plusNanos(rng.nextInt(3) * 1000L);
                Instant mEnd = mStart.plusSeconds(600 + rng.nextInt(1800));
                identity.replaceResourceMaintenance(admin, tenantId, CalendarResourceKind.ROOM, roomId, ver,
                    List.of(new ResourceMaintenance(UUID.randomUUID(), mStart, mEnd, "Synthetic maint")));
                roomBlocks.add(new TimeInterval(mStart, mEnd));
            }
            openByRoom.put(roomId, opens.stream().map(w -> new TimeInterval(w.start(), w.end())).toList());
            blockByRoom.put(roomId, roomBlocks);

            var key = new ResourceKey(CalendarResourceKind.ROOM, roomId);
            for (var u : cap.units()) {
                mappings.add(new UnitParentMapping(u.id(), key));
                // Random active & inactive allocations per unit (testing unit isolation).
                int busyCount = rng.nextInt(3);
                for (int b = 0; b < busyCount; b++) {
                    Instant bs = baseDayStart.plusSeconds(8 * 3600 + rng.nextInt(28800)).plusNanos(rng.nextInt(7) * 1000L);
                    Instant be = bs.plusSeconds(60 + rng.nextInt(2400)).plusNanos(rng.nextInt(7) * 1000L);
                    boolean active = rng.nextInt(4) != 0; // 25% inactive must NOT block
                    unitBusy.add(new UnitBusy(tenantId, u.id(), UUID.randomUUID(), bs, be, active));
                }
                // Random actual usage (closed or open-ended, including started before window).
                if (rng.nextInt(4) == 0) {
                    Instant us = baseDayStart.plusSeconds(7 * 3600 + rng.nextInt(28800)).plusNanos(rng.nextInt(5) * 1000L);
                    Instant ue = rng.nextBoolean() ? null : us.plusSeconds(300 + rng.nextInt(3600));
                    actualUsage.add(new ActualUsage(tenantId, u.id(), us, ue));
                }
            }
        }
        assertEquals(1000, mappings.size());

        var patientBusy = List.of(
            new PatientBusy(tenantId, patientId, UUID.randomUUID(),
                baseDayStart.plusSeconds(10 * 3600 + 1), baseDayStart.plusSeconds(10 * 3600 + 1800), true),
            new PatientBusy(tenantId, patientId, UUID.randomUUID(),
                baseDayStart.plusSeconds(11 * 3600), baseDayStart.plusSeconds(11 * 3600 + 900), false) // inactive
        );

        var parentConfig = ConfigurationIntervalBaseline.read(jdbc, tenantId, readStart, readEnd,
            List.of(), List.of(), roomIds, 200_000);
        assertFalse(parentConfig.budgetExceeded());

        var sqlRes = UnitAvailabilityBaseline.computeSql(jdbc, tenantId, readStart, readEnd, winStart, winEnd,
            mappings, unitBusy, actualUsage, patientBusy, 200_000);
        var javaRes = UnitAvailabilityBaseline.computeJava(parentConfig.windows(), readStart, readEnd, winStart, winEnd,
            mappings, unitBusy, actualUsage, patientBusy, 200_000);

        assertFalse(sqlRes.budgetExceeded());
        assertFalse(javaRes.budgetExceeded());
        assertEquals(1000, sqlRes.unitFreeWindows().size());
        assertEquals(javaRes.unitFreeWindows(), sqlRes.unitFreeWindows(), "SQL and Java unit free windows diverged");
        assertEquals(javaRes.patientFreeWindows(), sqlRes.patientFreeWindows(), "SQL and Java patient free windows diverged");

        // Independent microsecond endpoint +/- 1us verification via SingleExamTimeVerifier on representative units.
        var verifier = new SingleExamTimeVerifier();
        Duration svcDur = Duration.ofSeconds(1200);
        Duration before = Duration.ofSeconds(-300);
        Duration until = svcDur.plusSeconds(300);
        var windowIv = new TimeInterval(winStart, winEnd);
        int verifiedEndpoints = 0;
        var busyByUnit = new HashMap<UUID, List<TimeInterval>>();
        for (var b : unitBusy) if (b.active()) busyByUnit.computeIfAbsent(b.unitId(), k -> new ArrayList<>()).add(new TimeInterval(b.start(), b.end()));
        for (var u : actualUsage) busyByUnit.computeIfAbsent(u.unitId(), k -> new ArrayList<>()).add(new TimeInterval(u.actualStart(), u.actualEnd() == null ? readEnd : u.actualEnd()));
        var patBlocked = patientBusy.stream().filter(PatientBusy::active).map(p -> new TimeInterval(p.start(), p.end())).toList();

        var patientObj = new com.medslot.domain.availability.PatientCombinationAvailability.Patient("PATIENT", patBlocked);
        var combo = new com.medslot.domain.availability.CombinationAvailability.Combination("c1", List.of("UNIT"));
        for (int i = 0; i < 100; i++) {
            var m = mappings.get(i);
            var free = sqlRes.unitFreeWindows().get(m.unitId());
            var starts = new OffsetAvailability().findStarts("u-" + i, List.of(
                new OffsetAvailability.Requirement("PATIENT", Duration.ZERO, svcDur, sqlRes.patientFreeWindows()),
                new OffsetAvailability.Requirement("UNIT", before, until, free)),
                new OffsetAvailability.StartRange(winStart, winEnd)).starts();
            var reqMap = Map.of("UNIT", new OffsetAvailability.Requirement("UNIT", before, until, free));
            for (var sr : starts) {
                assertTrue(verifier.verify(combo, reqMap, patientObj, windowIv, svcDur, sr.earliest(), Duration.ZERO, svcDur).timeValid(),
                    "earliest must be valid");
                assertTrue(verifier.verify(combo, reqMap, patientObj, windowIv, svcDur, sr.latest(), Duration.ZERO, svcDur).timeValid(),
                    "latest must be valid");
                // -1 microsecond before earliest and +1 microsecond after latest must fail.
                assertFalse(verifier.verify(combo, reqMap, patientObj, windowIv, svcDur, sr.earliest().minusNanos(1000), Duration.ZERO, svcDur).timeValid(),
                    "earliest - 1us must be invalid");
                assertFalse(verifier.verify(combo, reqMap, patientObj, windowIv, svcDur, sr.latest().plusNanos(1000), Duration.ZERO, svcDur).timeValid(),
                    "latest + 1us must be invalid");
                verifiedEndpoints++;
            }
        }
        assertTrue(verifiedEndpoints > 50, "expected >50 verified start ranges, got " + verifiedEndpoints);

        // EXPLAIN (ANALYZE, BUFFERS) evidence on parameterized unit SQL.
        var explain = UnitAvailabilityBaseline.explainUnitFreeSql(jdbc, tenantId, readStart, readEnd,
            mappings.subList(0, 20), unitBusy.subList(0, Math.min(20, unitBusy.size())),
            actualUsage.subList(0, Math.min(10, actualUsage.size())), 100);
        assertFalse(explain.isEmpty());
        System.out.println("UNIT_FREE_EXPLAIN:\n" + String.join("\n", explain));
    }

    @Test
    void unitIsolationOpenUsageStockAndQuotaFilteringMatchSpecExample() {
        // Spec §8.1.3 example:
        // OPEN 09:00..10:30, service 20m (1200s), before 5m (300s), after 5m (300s).
        // Unit1 busy [09:30, 09:45) => closed starts [09:05, 09:05] and [09:50, 10:05].
        // Unit2 unblocked => [09:05, 10:05].
        // Open actual usage on unit1 from 09:20 (actualEnd=null) => both ranges disappear on unit1, unit2 intact!
        Instant t0900 = DAY.atTime(9, 0).toInstant(ZoneOffset.UTC);
        Instant t0905 = DAY.atTime(9, 5).toInstant(ZoneOffset.UTC);
        Instant t0920 = DAY.atTime(9, 20).toInstant(ZoneOffset.UTC);
        Instant t0930 = DAY.atTime(9, 30).toInstant(ZoneOffset.UTC);
        Instant t0945 = DAY.atTime(9, 45).toInstant(ZoneOffset.UTC);
        Instant t0950 = DAY.atTime(9, 50).toInstant(ZoneOffset.UTC);
        Instant t1005 = DAY.atTime(10, 5).toInstant(ZoneOffset.UTC);
        Instant t1030 = DAY.atTime(10, 30).toInstant(ZoneOffset.UTC);

        var eq = identity.createEquipment(admin, tenantId, deptId, "ct-1", "CT 1", "ct");
        var cap = identity.increaseResourceCapacity(admin, tenantId, CalendarResourceKind.EQUIPMENT, eq.id(), eq.version(), 2);
        UUID unit1 = cap.units().get(0).id();
        UUID unit2 = cap.units().get(1).id();
        long eqVer = identity.replaceEquipmentCapabilities(admin, tenantId, deptId, eq.id(), cap.version(), List.of("ct")).version();
        identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.EQUIPMENT, eq.id(), DAY, eqVer, "UTC",
            List.of(new CalendarWindow(t0900, t1030)), List.of());

        var cons = identity.createConsumable(admin, tenantId, UUID.randomUUID(), deptId, "dye-1", "Contrast Dye", "ml", 3);
        var eqQuota = identity.putResourceQuota(admin, tenantId, QuotaResourceKind.EQUIPMENT, eq.id(), DAY, "UTC", 2, 1, 0);
        var consQuota = identity.putResourceQuota(admin, tenantId, QuotaResourceKind.CONSUMABLE, cons.id(), DAY, "UTC", 3, 0, 0);

        var exam = identity.createExamItem(admin, tenantId, "ct-exam", "CT Exam", "imaging", "");
        long v = identity.editExamItemDuration(admin, tenantId, exam.id(), 1200, exam.version()).version();
        v = identity.replaceExamResourceRequirements(admin, tenantId, exam.id(), v, 0, List.of(new EquipmentNeed("ct", 1)), List.of()).version();
        v = identity.replaceExamOccupationOffsets(admin, tenantId, exam.id(), v, List.of(
            new OccupationOffset(OccupationResourceKind.EQUIPMENT, 300, 300),
            new OccupationOffset(OccupationResourceKind.STAFF, 0, 0),
            new OccupationOffset(OccupationResourceKind.ROOM, 0, 0),
            new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0))).version();
        UUID comboId = UUID.randomUUID();
        v = identity.replaceResourcePolicy(admin, tenantId, exam.id(), v,
            List.of(new ResourceCombination(comboId, List.of(eq.id()), List.of(), List.of())), List.of()).version();
        v = identity.replaceBookingPolicy(admin, tenantId, exam.id(), v, new BookingRules("UTC", DAY, DAY, 0, 365 * 86400 * 10,
            true, 0, true, 0, false, false, 600, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
        v = identity.replaceExamConsumables(admin, tenantId, exam.id(), v, List.of(new ConsumableNeed(cons.id(), 2))).version();
        var rule = identity.publishExamRule(admin, tenantId, exam.id(), v, "Initial");

        UUID orderId = UUID.randomUUID(), itemId = UUID.randomUUID();
        identity.createExamOrder(admin, tenantId, orderId, patientId, List.of(new OrderItemInput(itemId, exam.id(), List.of())));
        var req = new ResourceSearchRequest.Request(orderId, 1,
            List.of(new ResourceSearchRequest.Item(itemId, rule.id(), rule.digest(), null, null)),
            t0900, t1030, List.of());

        var reader = new AvailabilitySnapshotReader(new ObjectMapper());
        var snap = identity.withReadOnlySnapshot(admin, tenantId, ctx -> reader.read(ctx, req, SearchBudgets.defaults()));

        var ready = new SourceMeta(SourceState.READY, "test-scope", 1L);
        var stockOk = List.of(new StockBalance(tenantId, cons.id(), "ml", 3, 0, 0, 1));
        var quotaOk = List.of(
            new QuotaBalance(tenantId, eqQuota.id(), QuotaResourceKind.EQUIPMENT, eq.id(), DAY, "UTC", 2, 0, 0, 1, eqQuota.version(), 1),
            new QuotaBalance(tenantId, consQuota.id(), QuotaResourceKind.CONSUMABLE, cons.id(), DAY, "UTC", 3, 0, 0, 0, consQuota.version(), 1));

        // Case 1: unit1 busy [09:30, 09:45), unit2 free.
        var facts1 = new AuthorityFacts(ready, List.of(new UnitBusy(tenantId, unit1, UUID.randomUUID(), t0930, t0945, true)),
            ready, List.of(), ready, List.of(), ready, stockOk, ready, quotaOk, Map.of());
        var res1 = InternalAvailabilityEvaluator.evaluate(snap, req, facts1, SearchBudgets.defaults());
        assertEquals("EVALUATED", res1.status());
        assertTrue(res1.completeWithinRequest());
        var cUnit1 = res1.candidates().stream().filter(c -> c.units().getFirst().unitId().equals(unit1)).findFirst().orElseThrow();
        var cUnit2 = res1.candidates().stream().filter(c -> c.units().getFirst().unitId().equals(unit2)).findFirst().orElseThrow();
        assertEquals(2, cUnit1.timeStartDomains().size());
        assertEquals(t0905, cUnit1.timeStartDomains().get(0).earliest());
        assertEquals(t0905, cUnit1.timeStartDomains().get(0).latest()); // single point [09:05, 09:05]
        assertEquals(t0950, cUnit1.timeStartDomains().get(1).earliest());
        assertEquals(t1005, cUnit1.timeStartDomains().get(1).latest());
        assertEquals(cUnit1.timeStartDomains(), cUnit1.remainingStartDomains());
        assertEquals(1, cUnit2.remainingStartDomains().size());
        assertEquals(t0905, cUnit2.remainingStartDomains().get(0).earliest());
        assertEquals(t1005, cUnit2.remainingStartDomains().get(0).latest());

        // Case 2: open actualUsage starting at 09:20 (actualEnd=null) wipes out both ranges on unit1, unit2 remains intact.
        var facts2 = new AuthorityFacts(ready, List.of(new UnitBusy(tenantId, unit1, UUID.randomUUID(), t0930, t0945, true)),
            ready, List.of(), ready, List.of(new ActualUsage(tenantId, unit1, t0920, null)),
            ready, stockOk, ready, quotaOk, Map.of());
        var res2 = InternalAvailabilityEvaluator.evaluate(snap, req, facts2, SearchBudgets.defaults());
        assertEquals("EVALUATED", res2.status());
        assertTrue(res2.candidates().stream().noneMatch(c -> c.units().getFirst().unitId().equals(unit1)));
        assertTrue(res2.candidates().stream().anyMatch(c -> c.units().getFirst().unitId().equals(unit2)));

        // Case 3: stock available = 1 (< need 2) or general quota = 0 (even with reserved = 1):
        // timeStartDomains stays non-empty while remainingStartDomains becomes empty!
        var stockLow = List.of(new StockBalance(tenantId, cons.id(), "ml", 3, 2, 0, 1)); // avail=1 < 2
        var facts3 = new AuthorityFacts(ready, List.of(), ready, List.of(), ready, List.of(), ready, stockLow, ready, quotaOk, Map.of());
        var res3 = InternalAvailabilityEvaluator.evaluate(snap, req, facts3, SearchBudgets.defaults());
        assertEquals("EVALUATED", res3.status());
        for (var c : res3.candidates()) {
            assertFalse(c.timeStartDomains().isEmpty());
            assertTrue(c.remainingStartDomains().isEmpty());
            assertEquals(List.of(DAY), c.quantityExcludedDates());
        }

        // General quota 0, reserved 1 must NOT be borrowed.
        var quotaZeroGeneral = List.of(
            new QuotaBalance(tenantId, eqQuota.id(), QuotaResourceKind.EQUIPMENT, eq.id(), DAY, "UTC", 2, 2, 0, 1, eqQuota.version(), 1),
            new QuotaBalance(tenantId, consQuota.id(), QuotaResourceKind.CONSUMABLE, cons.id(), DAY, "UTC", 3, 0, 0, 0, consQuota.version(), 1));
        var facts4 = new AuthorityFacts(ready, List.of(), ready, List.of(), ready, List.of(), ready, stockOk, ready, quotaZeroGeneral, Map.of());
        var res4 = InternalAvailabilityEvaluator.evaluate(snap, req, facts4, SearchBudgets.defaults());
        for (var c : res4.candidates()) {
            assertFalse(c.timeStartDomains().isEmpty());
            assertTrue(c.remainingStartDomains().isEmpty());
        }

        // Missing source keeps status UNKNOWN.
        var missingMeta = new SourceMeta(SourceState.MISSING, "usage-missing", null);
        var factsMissing = new AuthorityFacts(ready, List.of(), ready, List.of(), missingMeta, List.of(), ready, stockOk, ready, quotaOk, Map.of());
        var resMissing = InternalAvailabilityEvaluator.evaluate(snap, req, factsMissing, SearchBudgets.defaults());
        assertEquals("UNKNOWN", resMissing.status());
        assertFalse(resMissing.completeWithinRequest());

        // Cross-tenant & duplicate key data errors must throw, never silently ignore.
        assertThrows(IllegalArgumentException.class, () -> InternalAvailabilityEvaluator.evaluate(snap, req,
            new AuthorityFacts(ready, List.of(new UnitBusy(UUID.randomUUID(), unit1, UUID.randomUUID(), t0930, t0945, true)),
                ready, List.of(), ready, List.of(), ready, stockOk, ready, quotaOk, Map.of()), SearchBudgets.defaults()));
    }

    @Test
    void fixedScheduleVerifierEnforcesDagGapPatientOffsetsAggregatedBalancesAndStaleUnknown() {
        // Spec §8.2 reference schedule:
        // Two items on same day: 09:00..09:20 and 09:30..09:50, min_gap=600s, same equipment sequentially,
        // equipment general quota=2 (+ reserved 1), consumable stock=3 (item1 needs 2, item2 needs 1).
        Instant t0900 = DAY.atTime(9, 0).toInstant(ZoneOffset.UTC);
        Instant t0930 = DAY.atTime(9, 30).toInstant(ZoneOffset.UTC);
        Instant t1030 = DAY.atTime(10, 30).toInstant(ZoneOffset.UTC);

        var eq = identity.createEquipment(admin, tenantId, deptId, "ct-v", "CT V", "ct");
        var cap = identity.increaseResourceCapacity(admin, tenantId, CalendarResourceKind.EQUIPMENT, eq.id(), eq.version(), 2);
        UUID unit1 = cap.units().get(0).id();
        long eqVer = identity.replaceEquipmentCapabilities(admin, tenantId, deptId, eq.id(), cap.version(), List.of("ct")).version();
        eqVer = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.EQUIPMENT, eq.id(), DAY, eqVer, "UTC",
            List.of(new CalendarWindow(t0900, t1030)), List.of()).version();

        var cons = identity.createConsumable(admin, tenantId, UUID.randomUUID(), deptId, "dye-v", "Dye V", "ml", 3);
        var eqQuota = identity.putResourceQuota(admin, tenantId, QuotaResourceKind.EQUIPMENT, eq.id(), DAY, "UTC", 2, 1, 0);
        var consQuota = identity.putResourceQuota(admin, tenantId, QuotaResourceKind.CONSUMABLE, cons.id(), DAY, "UTC", 3, 0, 0);

        var exam1 = identity.createExamItem(admin, tenantId, "ex-1", "Exam 1", "imaging", "");
        long v1 = identity.editExamItemDuration(admin, tenantId, exam1.id(), 1200, exam1.version()).version();
        v1 = identity.replaceExamResourceRequirements(admin, tenantId, exam1.id(), v1, 0, List.of(new EquipmentNeed("ct", 1)), List.of()).version();
        v1 = identity.replaceExamOccupationOffsets(admin, tenantId, exam1.id(), v1, List.of(
            new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0),
            new OccupationOffset(OccupationResourceKind.STAFF, 0, 0),
            new OccupationOffset(OccupationResourceKind.ROOM, 0, 0),
            new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0))).version();
        UUID combo1 = UUID.randomUUID();
        v1 = identity.replaceResourcePolicy(admin, tenantId, exam1.id(), v1,
            List.of(new ResourceCombination(combo1, List.of(eq.id()), List.of(), List.of())), List.of()).version();
        v1 = identity.replaceBookingPolicy(admin, tenantId, exam1.id(), v1, new BookingRules("UTC", DAY, DAY, 0, 365 * 86400 * 10,
            true, 0, true, 0, false, false, 600, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
        v1 = identity.replaceExamConsumables(admin, tenantId, exam1.id(), v1, List.of(new ConsumableNeed(cons.id(), 2))).version();
        var rule1 = identity.publishExamRule(admin, tenantId, exam1.id(), v1, "Pub 1");

        var exam2 = identity.createExamItem(admin, tenantId, "ex-2", "Exam 2", "imaging", "");
        long v2 = identity.editExamItemDuration(admin, tenantId, exam2.id(), 1200, exam2.version()).version();
        v2 = identity.replaceExamResourceRequirements(admin, tenantId, exam2.id(), v2, 0, List.of(new EquipmentNeed("ct", 1)), List.of()).version();
        v2 = identity.replaceExamOccupationOffsets(admin, tenantId, exam2.id(), v2, List.of(
            new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0),
            new OccupationOffset(OccupationResourceKind.STAFF, 0, 0),
            new OccupationOffset(OccupationResourceKind.ROOM, 0, 0),
            new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0))).version();
        UUID combo2 = UUID.randomUUID();
        v2 = identity.replaceResourcePolicy(admin, tenantId, exam2.id(), v2,
            List.of(new ResourceCombination(combo2, List.of(eq.id()), List.of(), List.of())), List.of()).version();
        v2 = identity.replaceExamDependencies(admin, tenantId, exam2.id(), v2, List.of(new ExamPrerequisite(exam1.id(), 600))).version();
        v2 = identity.replaceBookingPolicy(admin, tenantId, exam2.id(), v2, new BookingRules("UTC", DAY, DAY, 0, 365 * 86400 * 10,
            true, 0, true, 0, false, false, 600, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
        v2 = identity.replaceExamConsumables(admin, tenantId, exam2.id(), v2, List.of(new ConsumableNeed(cons.id(), 1))).version();
        var rule2 = identity.publishExamRule(admin, tenantId, exam2.id(), v2, "Pub 2");

        UUID orderId = UUID.randomUUID(), item1 = UUID.randomUUID(), item2 = UUID.randomUUID();
        identity.createExamOrder(admin, tenantId, orderId, patientId, List.of(
            new OrderItemInput(item1, exam1.id(), List.of()),
            new OrderItemInput(item2, exam2.id(), List.of(item1))));

        var searchReq = new ResourceSearchRequest.Request(orderId, 1, List.of(
            new ResourceSearchRequest.Item(item1, rule1.id(), rule1.digest(), null, null),
            new ResourceSearchRequest.Item(item2, rule2.id(), rule2.digest(), null, null)),
            t0900, t1030, List.of());
        var reader = new AvailabilitySnapshotReader(new ObjectMapper());
        var snap = identity.withReadOnlySnapshot(admin, tenantId, ctx -> reader.read(ctx, searchReq, SearchBudgets.defaults()));

        var ready = new SourceMeta(SourceState.READY, "test-scope", 1L);
        var stock3 = List.of(new StockBalance(tenantId, cons.id(), "ml", 3, 0, 0, 1));
        var quotaOk = List.of(
            new QuotaBalance(tenantId, eqQuota.id(), QuotaResourceKind.EQUIPMENT, eq.id(), DAY, "UTC", 2, 0, 0, 1, eqQuota.version(), 1),
            new QuotaBalance(tenantId, consQuota.id(), QuotaResourceKind.CONSUMABLE, cons.id(), DAY, "UTC", 3, 0, 0, 0, consQuota.version(), 1));
        var fullFacts = new AuthorityFacts(ready, List.of(), ready, List.of(), ready, List.of(), ready, stock3, ready, quotaOk, Map.of());

        var unitChoices = List.of(new UnitChoice(CalendarResourceKind.EQUIPMENT, eq.id(), unit1));
        var validSchedule = new ScheduleInput(tenantId, orderId, 1, patientId, t0900, t1030, List.of(), List.of(
            new ItemAssignment(item1, rule1.id(), rule1.digest(), combo1, List.of(), unitChoices, t0900),
            new ItemAssignment(item2, rule2.id(), rule2.digest(), combo2, List.of(), unitChoices, t0930)),
            new ExpectedVersions(Map.of(new ResourceKey(CalendarResourceKind.EQUIPMENT, eq.id()), eqVer),
                Map.of(), Map.of(cons.id(), 1L), Map.of(eqQuota.id(), eqQuota.version()),
                Map.of(cons.id(), 1L), Map.of(eqQuota.id(), 1L), Map.of()));

        // 1. Valid schedule passes.
        var ok = FixedScheduleVerifier.verify(snap, fullFacts, validSchedule, SearchBudgets.defaults());
        assertEquals(Outcome.VALID, ok.outcome(), () -> "violations=" + ok.violations() + " missing=" + ok.missingSources());

        // 2. Item 2 starts 1 microsecond earlier => DAG_GAP_VIOLATION.
        var earlySchedule = new ScheduleInput(tenantId, orderId, 1, patientId, t0900, t1030, List.of(), List.of(
            new ItemAssignment(item1, rule1.id(), rule1.digest(), combo1, List.of(), unitChoices, t0900),
            new ItemAssignment(item2, rule2.id(), rule2.digest(), combo2, List.of(), unitChoices, t0930.minusNanos(1000))),
            validSchedule.expectedVersions());
        var earlyRes = FixedScheduleVerifier.verify(snap, fullFacts, earlySchedule, SearchBudgets.defaults());
        assertEquals(Outcome.REJECTED, earlyRes.outcome());
        assertTrue(earlyRes.violations().stream().anyMatch(v -> v.category().equals("DAG_GAP_VIOLATION")));

        // 3. Aggregated stock = 2 (each item individually fits: 2<=2 and 1<=2, but whole order needs 3) => INSUFFICIENT_STOCK.
        var stock2 = List.of(new StockBalance(tenantId, cons.id(), "ml", 3, 1, 0, 1)); // avail=2
        var stock2Res = FixedScheduleVerifier.verify(snap,
            new AuthorityFacts(ready, List.of(), ready, List.of(), ready, List.of(), ready, stock2, ready, quotaOk, Map.of()),
            validSchedule, SearchBudgets.defaults());
        assertEquals(Outcome.REJECTED, stock2Res.outcome());
        assertTrue(stock2Res.violations().stream().anyMatch(v -> v.category().equals("INSUFFICIENT_STOCK")));

        // 4. Equipment general quota = 1 (reserved = 1) => whole order needs 2 => INSUFFICIENT_QUOTA.
        var quota1 = List.of(
            new QuotaBalance(tenantId, eqQuota.id(), QuotaResourceKind.EQUIPMENT, eq.id(), DAY, "UTC", 2, 1, 0, 1, eqQuota.version(), 1),
            new QuotaBalance(tenantId, consQuota.id(), QuotaResourceKind.CONSUMABLE, cons.id(), DAY, "UTC", 3, 0, 0, 0, consQuota.version(), 1));
        var quota1Res = FixedScheduleVerifier.verify(snap,
            new AuthorityFacts(ready, List.of(), ready, List.of(), ready, List.of(), ready, stock3, ready, quota1, Map.of()),
            validSchedule, SearchBudgets.defaults());
        assertEquals(Outcome.REJECTED, quota1Res.outcome());
        assertTrue(quota1Res.violations().stream().anyMatch(v -> v.category().equals("INSUFFICIENT_QUOTA")));

        // 5. Missing any source => UNKNOWN, never VALID.
        var unknownRes = FixedScheduleVerifier.verify(snap,
            new AuthorityFacts(ready, List.of(), ready, List.of(), new SourceMeta(SourceState.MISSING, "no-usage", null), List.of(),
                ready, stock3, ready, quotaOk, Map.of()),
            validSchedule, SearchBudgets.defaults());
        assertEquals(Outcome.UNKNOWN, unknownRes.outcome());

        // 6. Stale version => STALE.
        var staleSchedule = new ScheduleInput(tenantId, orderId, 1, patientId, t0900, t1030, List.of(), validSchedule.items(),
            new ExpectedVersions(Map.of(new ResourceKey(CalendarResourceKind.EQUIPMENT, eq.id()), eqVer + 99),
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of()));
        assertEquals(Outcome.STALE, FixedScheduleVerifier.verify(snap, fullFacts, staleSchedule, SearchBudgets.defaults()).outcome());

        // 7. Item 1 patient cleanup = 11 minutes (660s) => patient occupies [09:00, 09:31) overlapping item 2 at 09:30!
        long v1b = identity.replaceExamOccupationOffsets(admin, tenantId, exam1.id(), v1, List.of(
            new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0),
            new OccupationOffset(OccupationResourceKind.STAFF, 0, 0),
            new OccupationOffset(OccupationResourceKind.ROOM, 0, 0),
            new OccupationOffset(OccupationResourceKind.PATIENT, 0, 660))).version();
        var rule1b = identity.publishExamRule(admin, tenantId, exam1.id(), v1b, "Patient after 11m");
        var refreshed = identity.refreshExamOrderRules(admin, tenantId, orderId, 1, List.of(
            new OrderItemInput(item1, exam1.id(), List.of()),
            new OrderItemInput(item2, exam2.id(), List.of(item1))));
        var searchReq2 = new ResourceSearchRequest.Request(orderId, refreshed.revision(), List.of(
            new ResourceSearchRequest.Item(item1, rule1b.id(), rule1b.digest(), null, null),
            new ResourceSearchRequest.Item(item2, rule2.id(), rule2.digest(), null, null)),
            t0900, t1030, List.of());
        var snap2 = identity.withReadOnlySnapshot(admin, tenantId, ctx -> reader.read(ctx, searchReq2, SearchBudgets.defaults()));
        var overlapSchedule = new ScheduleInput(tenantId, orderId, refreshed.revision(), patientId, t0900, t1030, List.of(), List.of(
            new ItemAssignment(item1, rule1b.id(), rule1b.digest(), combo1, List.of(), unitChoices, t0900),
            new ItemAssignment(item2, rule2.id(), rule2.digest(), combo2, List.of(), unitChoices, t0930)),
            ExpectedVersions.empty());
        var overlapRes = FixedScheduleVerifier.verify(snap2, fullFacts, overlapSchedule, SearchBudgets.defaults());
        assertEquals(Outcome.REJECTED, overlapRes.outcome());
        assertTrue(overlapRes.violations().stream().anyMatch(v -> v.category().equals("INTRA_ORDER_PATIENT_OVERLAP")));
    }
}
