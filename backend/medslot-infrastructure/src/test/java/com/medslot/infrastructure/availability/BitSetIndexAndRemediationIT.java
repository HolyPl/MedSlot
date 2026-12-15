package com.medslot.infrastructure.availability;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.domain.availability.BitSetTimeGrid;
import com.medslot.infrastructure.availability.AvailabilityFacts.*;
import com.medslot.infrastructure.availability.BitSetAvailabilityEvaluator.Options;
import com.medslot.infrastructure.booking.*;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.*;
import com.medslot.infrastructure.booking.DelayImpactDetector.PageCursor;
import com.medslot.infrastructure.booking.HoldExpiryService.ReleaseOutcome;
import com.medslot.infrastructure.booking.InternalAppointmentConfirmService.*;
import com.medslot.infrastructure.booking.InternalBookingHoldService.*;
import com.medslot.infrastructure.booking.InternalFulfillmentService.*;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import java.sql.Connection;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/**
 * D-M03-02 §2 remediation & §5.1 V41 lifecycle + JVM BitSet exact-equivalence integration tests.
 */
class BitSetIndexAndRemediationIT {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private String schema;
    private PGSimpleDataSource ds;
    private JdbcTemplate jdbc;
    private IdentityService identity;
    private UUID tenantId, deptId, dept2Id, patientA, patientB, staffMember1, staffRes1;
    private Actor admin, actorA, actorB, staffActor1;

    @BeforeEach
    void setUp() {
        ds = DatabaseMigrations.environmentDataSource();
        schema = "bitset_it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        DatabaseMigrations.configure(ds, schema).migrate();
        ds.setCurrentSchema(schema + ",public");
        this.jdbc = new JdbcTemplate(ds);
        this.identity = new IdentityService(ds);

        String tenantKey = "bs-" + schema.substring(10);
        var t = identity.bootstrap(tenantKey, "BitSet Tenant", "admin1", "Str0ng!Pass1");
        tenantId = t.id();
        admin = identity.authenticate(identity.login(tenantKey, "admin1", "Str0ng!Pass1").token());
        deptId = identity.createDepartment(admin, tenantId, "rad", "Radiology").id();
        dept2Id = identity.createDepartment(admin, tenantId, "lab", "Lab").id();

        var pA = identity.createPatient(admin, tenantId, "pat-a", "Patient A");
        patientA = pA.id();
        identity.createPatientAccount(admin, tenantId, patientA, "pata1", "Str0ng!Pass1");
        actorA = identity.authenticate(identity.login(tenantKey, "pata1", "Str0ng!Pass1").token());

        var pB = identity.createPatient(admin, tenantId, "pat-b", "Patient B");
        patientB = pB.id();
        identity.createPatientAccount(admin, tenantId, patientB, "patb1", "Str0ng!Pass1");
        actorB = identity.authenticate(identity.login(tenantKey, "patb1", "Str0ng!Pass1").token());

        var sm1 = identity.createStaff(admin, tenantId, deptId, "tech-1", "Tech One");
        staffMember1 = sm1.id();
        staffRes1 = identity.createStaffResource(admin, tenantId, deptId, staffMember1, StaffResourceKind.TECHNICIAN).id();
        identity.createStaffAccount(admin, tenantId, staffMember1, "tech1", "Str0ng!Pass1");
        staffActor1 = identity.authenticate(identity.login(tenantKey, "tech1", "Str0ng!Pass1").token());
    }

    @AfterEach
    void tearDown() {
        if (jdbc != null && schema != null) {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    private record Fixture(
        LocalDate day, Instant winStart, Instant winEnd, Instant s1Start,
        UUID eqId, long eqVer, UUID eqUnit1,
        UUID roomId, long roomVer, UUID roomUnit1,
        UUID staffResId, long staffVer, UUID staffUnit1,
        UUID consId, UUID eqQId, UUID rmQId, UUID stQId, UUID consQId,
        UUID exam1Id, UUID combo1, RuleSnapshot rule1, UUID orderId, UUID item1
    ) {}

    private Fixture setupSingleExamFixture(int serviceSeconds, int leadSeconds) {
        Instant dbNow = CanonicalHoldPlan.truncateToMicros(
            jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
        Instant winStart = dbNow.minusSeconds(60);
        Instant winEnd = dbNow.plusSeconds(3600);
        LocalDate day = dbNow.atOffset(ZoneOffset.UTC).toLocalDate();
        LocalDate endDay = winEnd.atOffset(ZoneOffset.UTC).toLocalDate();
        String tag = UUID.randomUUID().toString().substring(0, 8);

        var eq = identity.createEquipment(admin, tenantId, deptId, "ct-" + tag, "CT " + tag, "ct");
        long eqVer = identity.replaceEquipmentCapabilities(admin, tenantId, deptId, eq.id(), eq.version(), List.of("ct")).version();
        UUID eqUnit1 = identity.resourceCapacity(admin, tenantId, CalendarResourceKind.EQUIPMENT, eq.id()).units().getFirst().id();

        var room = identity.createRoom(admin, tenantId, deptId, "rm-" + tag, "Room " + tag);
        long rmVer = identity.replaceRoomEquipment(admin, tenantId, deptId, room.id(), room.version(), List.of(eq.id())).version();
        UUID roomUnit1 = identity.resourceCapacity(admin, tenantId, CalendarResourceKind.ROOM, room.id()).units().getFirst().id();
        UUID staffUnit1 = identity.resourceCapacity(admin, tenantId, CalendarResourceKind.STAFF, staffRes1).units().getFirst().id();

        var ex1 = identity.createExamItem(admin, tenantId, "ex-" + tag, "Exam " + tag, "imaging", "");
        rmVer = identity.replaceRoomExamItems(admin, tenantId, deptId, room.id(), rmVer, List.of(ex1.id())).version();
        long stVer = identity.staffResource(admin, tenantId, deptId, staffMember1).version();
        stVer = identity.replaceStaffQualifications(admin, tenantId, deptId, staffMember1, stVer, List.of(ex1.id()), List.of(eq.id())).version();

        for (LocalDate d = day; !d.isAfter(endDay); d = d.plusDays(1)) {
            Instant ds0 = d.atStartOfDay(ZoneOffset.UTC).toInstant();
            Instant de0 = d.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
            eqVer = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.EQUIPMENT, eq.id(), d, eqVer, "UTC",
                List.of(new CalendarWindow(ds0, de0)), List.of()).version();
            rmVer = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.ROOM, room.id(), d, rmVer, "UTC",
                List.of(new CalendarWindow(ds0, de0)), List.of()).version();
            stVer = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.STAFF, staffRes1, d, stVer, "UTC",
                List.of(new CalendarWindow(ds0, de0)), List.of()).version();
        }

        var cons = identity.createConsumable(admin, tenantId, UUID.randomUUID(), deptId, "dye-" + tag, "Dye " + tag, "ml", 5);
        var eqQ = identity.putResourceQuota(admin, tenantId, QuotaResourceKind.EQUIPMENT, eq.id(), day, "UTC", 5, 0, 0);
        var rmQ = identity.putResourceQuota(admin, tenantId, QuotaResourceKind.ROOM, room.id(), day, "UTC", 10, 0, 0);
        var stQRows = jdbc.queryForList("SELECT version FROM resource_quota_bucket WHERE tenant_id=? AND resource_kind='STAFF' AND resource_id=? AND business_date=?",
            tenantId, staffRes1, day);
        long stQVer = stQRows.isEmpty() ? 0L : ((Number) stQRows.getFirst().get("version")).longValue();
        var stQ = identity.putResourceQuota(admin, tenantId, QuotaResourceKind.STAFF, staffRes1, day, "UTC", 10, 0, stQVer);
        var consQ = identity.putResourceQuota(admin, tenantId, QuotaResourceKind.CONSUMABLE, cons.id(), day, "UTC", 5, 0, 0);

        UUID combo1 = UUID.randomUUID();
        long v1 = identity.editExamItemDuration(admin, tenantId, ex1.id(), serviceSeconds, ex1.version()).version();
        v1 = identity.replaceExamResourceRequirements(admin, tenantId, ex1.id(), v1, 1,
            List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
        v1 = identity.replaceExamOccupationOffsets(admin, tenantId, ex1.id(), v1, List.of(
            new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 2),
            new OccupationOffset(OccupationResourceKind.STAFF, 0, 0),
            new OccupationOffset(OccupationResourceKind.ROOM, 0, 0),
            new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0))).version();
        v1 = identity.replaceResourcePolicy(admin, tenantId, ex1.id(), v1,
            List.of(new ResourceCombination(combo1, List.of(eq.id()), List.of(staffRes1), List.of(room.id()))), List.of()).version();
        v1 = identity.replaceBookingPolicy(admin, tenantId, ex1.id(), v1, new BookingRules("UTC", day, endDay,
            0, 86400 * 30, true, 0, true, 0, false, false, 600, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
        v1 = identity.replaceExamConsumables(admin, tenantId, ex1.id(), v1, List.of(new ConsumableNeed(cons.id(), 1))).version();
        var rule1 = identity.publishExamRule(admin, tenantId, ex1.id(), v1, "Pub 1");

        UUID orderId = UUID.randomUUID(), item1 = UUID.randomUUID();
        identity.createExamOrder(admin, tenantId, orderId, patientA, List.of(new OrderItemInput(item1, ex1.id(), List.of())));
        Instant freshNow = CanonicalHoldPlan.truncateToMicros(
            jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
        return new Fixture(day, winStart, winEnd, freshNow.plusSeconds(leadSeconds),
            eq.id(), eqVer, eqUnit1, room.id(), rmVer, roomUnit1, staffRes1, stVer, staffUnit1,
            cons.id(), eqQ.id(), rmQ.id(), stQ.id(), consQ.id(),
            ex1.id(), combo1, rule1, orderId, item1);
    }

    private TrustedCandidatePlan buildPlan(Fixture f) {
        var req = new ResourceSearchRequest.Request(f.orderId(), 1,
            List.of(new ResourceSearchRequest.Item(f.item1(), f.rule1().id(), f.rule1().digest(), null, null)),
            f.winStart(), f.winEnd(), List.of());
        var real = identity.withReadOnlySnapshot(admin, tenantId, ctx -> {
            var cfg = new AvailabilitySnapshotReader(MAPPER).read(ctx, req, SearchBudgets.defaults());
            return AuthorityFactsReader.readInSameSnapshot(ctx, cfg, f.winStart(), f.winEnd());
        });
        long stQVer = jdbc.queryForObject("SELECT version FROM resource_quota_bucket WHERE tenant_id=? AND id=?", Long.class, tenantId, f.stQId());
        var stockMap = new HashMap<UUID, Long>();
        for (var sb : real.stockBalances()) stockMap.put(sb.consumableId(), sb.version());
        var quotaMap = new HashMap<UUID, Long>();
        for (var qb : real.quotaBalances()) quotaMap.put(qb.bucketId(), qb.usageVersion());

        var rVers = List.of(
            new ResourceVersion(CalendarResourceKind.EQUIPMENT, f.eqId(), f.eqVer()),
            new ResourceVersion(CalendarResourceKind.ROOM, f.roomId(), f.roomVer()),
            new ResourceVersion(CalendarResourceKind.STAFF, f.staffResId(), f.staffVer()));
        var qExps = List.of(
            new QuotaExpectation(f.eqQId(), 1L), new QuotaExpectation(f.rmQId(), 1L),
            new QuotaExpectation(f.stQId(), stQVer), new QuotaExpectation(f.consQId(), 1L));
        var units = List.of(
            new ResourceUnitChoice(CalendarResourceKind.EQUIPMENT, f.eqId(), f.eqUnit1()),
            new ResourceUnitChoice(CalendarResourceKind.ROOM, f.roomId(), f.roomUnit1()),
            new ResourceUnitChoice(CalendarResourceKind.STAFF, f.staffResId(), f.staffUnit1()));
        var occ = new LinkedHashMap<OccupancyDayKey, Long>();
        for (var k : List.of(new OccupancyDayKey("PATIENT", patientA, f.day()),
            new OccupancyDayKey("UNIT", f.eqUnit1(), f.day()),
            new OccupancyDayKey("UNIT", f.roomUnit1(), f.day()),
            new OccupancyDayKey("UNIT", f.staffUnit1(), f.day()))) {
            occ.put(k, real.occupancyDayVersions().getOrDefault(k, 0L));
        }
        var usg = new LinkedHashMap<UsageSubjectKey, Long>();
        for (var u : List.of(new UsageSubjectKey("PATIENT", patientA),
            new UsageSubjectKey("UNIT", f.eqUnit1()),
            new UsageSubjectKey("UNIT", f.roomUnit1()),
            new UsageSubjectKey("UNIT", f.staffUnit1()))) {
            usg.put(u, real.usageSubjectVersions().getOrDefault(u, 0L));
        }
        var fv = new ExpectedFactVersions(
            Map.of(f.consId(), stockMap.get(f.consId())),
            Map.of(f.eqQId(), quotaMap.get(f.eqQId()), f.rmQId(), quotaMap.get(f.rmQId()),
                f.stQId(), quotaMap.get(f.stQId()), f.consQId(), quotaMap.get(f.consQId())),
            occ, usg);
        Instant dbNow = jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
        return new TrustedCandidatePlan(tenantId, actorA.id(), patientA, f.orderId(), 1, UUID.randomUUID(),
            CanonicalHoldPlan.truncateToMicros(dbNow.plusSeconds(300)), f.winStart(), f.winEnd(), List.of(),
            List.of(new PlanItem(f.item1(), f.rule1().id(), f.rule1().digest(), f.combo1(), List.of(), units, rVers, qExps, f.s1Start())),
            fv);
    }

    @Test
    void remediationStartSafetyCheckAuthorizationBeforeReplayAndConfirmBidirectionalVerification() throws Exception {
        var f = setupSingleExamFixture(10, 2);
        var planStore = new ConcurrentHashMap<UUID, TrustedCandidatePlan>();
        var holdSvc = new InternalBookingHoldService(ds, identity, (t, id) -> Optional.ofNullable(planStore.get(id)), new HoldPolicy(Duration.ofSeconds(120), 2));
        var confirmSvc = new InternalAppointmentConfirmService(ds, identity);
        var fulfillSvc = new InternalFulfillmentService(ds, identity);

        var plan = buildPlan(f);
        planStore.put(plan.planId(), plan);
        String digest = CanonicalHoldPlan.planDigest(plan);
        var hold = holdSvc.createHold(actorA, tenantId, new HoldCommand(plan.planId(), digest, UUID.randomUUID()));

        // §2.3: Tampering resource_allocation row must cause Confirm to reject without releasing hold!
        UUID fakeUnit = UUID.randomUUID();
        jdbc.update("UPDATE resource_allocation SET span = tstzrange(lower(span) + interval '1 second', upper(span) + interval '1 second', '[)') WHERE tenant_id=? AND hold_id=? AND resource_kind='EQUIPMENT'",
            tenantId, hold.holdId());
        assertThrows(HoldException.class, () -> confirmSvc.confirm(actorA, tenantId, new ConfirmCommand(hold.holdId(), 1L, digest, UUID.randomUUID())));
        assertEquals("HELD", jdbc.queryForObject("SELECT state FROM booking_hold WHERE tenant_id=? AND id=?", String.class, tenantId, hold.holdId()));
        // Restore span and confirm normally
        jdbc.update("UPDATE resource_allocation SET span = tstzrange(lower(span) - interval '1 second', upper(span) - interval '1 second', '[)') WHERE tenant_id=? AND hold_id=? AND resource_kind='EQUIPMENT'",
            tenantId, hold.holdId());

        UUID confirmKey = UUID.randomUUID();
        var confirmed = confirmSvc.confirm(actorA, tenantId, new ConfirmCommand(hold.holdId(), 1L, digest, confirmKey));
        // §2.2: Unauthorized replay by patientB with SAME idempotencyKey MUST be rejected (not return early)!
        var unauthConfirm = assertThrows(HoldException.class, () ->
            confirmSvc.confirm(actorB, tenantId, new ConfirmCommand(hold.holdId(), 1L, digest, confirmKey)));
        assertEquals(ErrorCode.UNAUTHORIZED, unauthConfirm.code());

        UUID task1 = confirmed.tasks().getFirst().taskId();
        UUID checkInKey = UUID.randomUUID();
        fulfillSvc.checkIn(actorA, tenantId, new TaskCommand(task1, 1L, checkInKey));
        // Unauthorized replay of checkIn by patientB MUST be rejected!
        assertEquals(ErrorCode.UNAUTHORIZED, assertThrows(HoldException.class, () ->
            fulfillSvc.checkIn(actorB, tenantId, new TaskCommand(task1, 1L, checkInKey))).code());

        // §2.1: Wait until s1Start, revoke equipment capability -> Start MUST reject with 0 actual_usage!
        waitUntilDbClockPasses(f.s1Start());
        identity.replaceEquipmentCapabilities(admin, tenantId, deptId, f.eqId(), f.eqVer(), List.of());
        var startEx = assertThrows(HoldException.class, () ->
            fulfillSvc.start(staffActor1, tenantId, new TaskCommand(task1, 2L, UUID.randomUUID())));
        assertEquals(ErrorCode.RESOURCE_CONFLICT, startEx.code());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM actual_usage WHERE tenant_id=? AND task_id=?", Integer.class, tenantId, task1));
    }

    @Test
    void remediationTwoConnectionConfirmVsExpireLockContentionWithPgBlockingPids() throws Exception {
        var f = setupSingleExamFixture(20, 3);
        var planStore = new ConcurrentHashMap<UUID, TrustedCandidatePlan>();
        var holdSvc = new InternalBookingHoldService(ds, identity, (t, id) -> Optional.ofNullable(planStore.get(id)),
            new HoldPolicy(Duration.ofSeconds(3), 2));
        var confirmSvc = new InternalAppointmentConfirmService(ds, identity);
        var expirySvc = new HoldExpiryService(ds, identity);

        var plan = buildPlan(f);
        planStore.put(plan.planId(), plan);
        String digest = CanonicalHoldPlan.planDigest(plan);
        var hold = holdSvc.createHold(actorA, tenantId, new HoldCommand(plan.planId(), digest, UUID.randomUUID()));

        // Real 2-connection contention: Confirm acquires lock & pauses at AFTER_HOLD_UPDATE; Expire blocks on booking_hold!
        CountDownLatch confirmLocked = new CountDownLatch(1);
        CountDownLatch releaseConfirm = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ConfirmResult> confirmFuture = pool.submit(() ->
                confirmSvc.confirm(actorA, tenantId, new ConfirmCommand(hold.holdId(), 1L, digest, UUID.randomUUID()),
                    stage -> {
                        if (stage == ConfirmFaultPoint.AFTER_HOLD_UPDATE) {
                            confirmLocked.countDown();
                            try { releaseConfirm.await(15, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                        }
                    }));

            assertTrue(confirmLocked.await(10, TimeUnit.SECONDS), "confirm did not reach lock point");
            waitUntilDbClockPasses(hold.expiresAt());

            Future<ReleaseOutcome> expireFuture = pool.submit(() ->
                expirySvc.releaseExpiredHold(tenantId, hold.holdId(), 1L));

            // 3rd connection inspects pg_stat_activity / pg_blocking_pids to prove real DB lock wait!
            boolean observedBlocking = false;
            for (int i = 0; i < 40; i++) {
                Integer blocked = jdbc.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE datname = current_database() AND cardinality(pg_blocking_pids(pid)) > 0
                    """, Integer.class);
                if (blocked != null && blocked > 0) { observedBlocking = true; break; }
                Thread.sleep(50);
            }
            assertTrue(observedBlocking, "expected pg_blocking_pids to observe real DB lock contention between Confirm and Expire");
            releaseConfirm.countDown();

            var cRes = confirmFuture.get(15, TimeUnit.SECONDS);
            var eRes = expireFuture.get(15, TimeUnit.SECONDS);
            assertEquals("CONFIRMED", cRes.appointmentStatus());
            assertEquals(ReleaseOutcome.NOOP, eRes);
            System.out.println("LOCK_CONTENTION_EVIDENCE: confirmWon=true expireOutcome=NOOP pg_blocking_pids_observed=true");
        } finally {
            releaseConfirm.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void bitSetExactEquivalenceAcrossFullV41LifecycleAndFaultFallback() throws Exception {
        var f = setupSingleExamFixture(4, 2);
        var planStore = new ConcurrentHashMap<UUID, TrustedCandidatePlan>();
        var holdSvc = new InternalBookingHoldService(ds, identity, (t, id) -> Optional.ofNullable(planStore.get(id)), new HoldPolicy(Duration.ofSeconds(120), 2));
        var confirmSvc = new InternalAppointmentConfirmService(ds, identity);
        var fulfillSvc = new InternalFulfillmentService(ds, identity);

        // Stage 1: Pre-Hold — verify Exact Java == BitSet ALL/MAY, plus corruption & memory-cap fallback!
        assertExactEqualsBitSet(f, "PRE_HOLD", true);

        // Stage 2: Hold created
        var plan = buildPlan(f);
        planStore.put(plan.planId(), plan);
        String digest = CanonicalHoldPlan.planDigest(plan);
        var hold = holdSvc.createHold(actorA, tenantId, new HoldCommand(plan.planId(), digest, UUID.randomUUID()));
        assertExactEqualsBitSet(f, "HELD", false);

        // Stage 3: Confirmed
        var confirmed = confirmSvc.confirm(actorA, tenantId, new ConfirmCommand(hold.holdId(), 1L, digest, UUID.randomUUID()));
        assertExactEqualsBitSet(f, "CONFIRMED", false);

        // Stage 4: CheckIn -> Start (open actual_usage!)
        UUID task1 = confirmed.tasks().getFirst().taskId();
        fulfillSvc.checkIn(actorA, tenantId, new TaskCommand(task1, 1L, UUID.randomUUID()));
        waitUntilDbClockPasses(f.s1Start());
        fulfillSvc.start(staffActor1, tenantId, new TaskCommand(task1, 2L, UUID.randomUUID()));
        assertExactEqualsBitSet(f, "IN_SERVICE", false);

        // Stage 5: Complete (closed actual_usage with cleanup protected_until!)
        Thread.sleep(150);
        fulfillSvc.complete(staffActor1, tenantId, new TaskCommand(task1, 3L, UUID.randomUUID()));
        assertExactEqualsBitSet(f, "COMPLETED", false);

        // Verify DelayImpactDetector rejects stale cursor version
        var detector = new DelayImpactDetector(ds, identity);
        Instant cutoff = jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
        var page = detector.detectAndMark(tenantId, task1, cutoff, null, 50);
        assertFalse(page.hasMore());
        assertThrows(IllegalArgumentException.class, () ->
            detector.detectAndMark(tenantId, task1, cutoff,
                new PageCursor(task1, page.sourceTaskVersion() + 99, cutoff, cutoff, UUID.randomUUID()), 50));
    }

    private void assertExactEqualsBitSet(Fixture f, String stage, boolean testFaults) {
        var req = new ResourceSearchRequest.Request(f.orderId(), 1,
            List.of(new ResourceSearchRequest.Item(f.item1(), f.rule1().id(), f.rule1().digest(), null, null)),
            f.winStart(), f.winEnd(), List.of());
        identity.withReadOnlySnapshot(admin, tenantId, ctx -> {
            var cfg = new AvailabilitySnapshotReader(MAPPER).read(ctx, req, SearchBudgets.defaults());
            var facts = AuthorityFactsReader.readInSameSnapshot(ctx, cfg, f.winStart(), f.winEnd());
            var exact = InternalAvailabilityEvaluator.evaluate(cfg, req, facts, SearchBudgets.defaults());
            var bs = BitSetAvailabilityEvaluator.evaluate(cfg, req, facts, SearchBudgets.defaults(), null, Options.defaults());

            assertFalse(bs.diagnostics().fallbackTriggered(), "unexpected fallback at " + stage);
            assertEquals(exact.status(), bs.evaluation().status(), "status mismatch at " + stage);
            assertEquals(exact.completeWithinRequest(), bs.evaluation().completeWithinRequest(), "complete mismatch at " + stage);
            assertEquals(exact.candidates(), bs.evaluation().candidates(), "candidate domain mismatch at " + stage);

            if (testFaults) {
                var corrupted = BitSetAvailabilityEvaluator.evaluate(cfg, req, facts, SearchBudgets.defaults(), null,
                    new Options(BitSetAvailabilityEvaluator.DEFAULT_DELTA_MICROS, BitSetAvailabilityEvaluator.DEFAULT_MEMORY_CAP_BYTES, true, false));
                assertTrue(corrupted.diagnostics().fallbackTriggered(), "corruption must trigger exact fallback");
                assertEquals(exact.candidates(), corrupted.evaluation().candidates());

                var memCap = BitSetAvailabilityEvaluator.evaluate(cfg, req, facts, SearchBudgets.defaults(), null,
                    new Options(BitSetAvailabilityEvaluator.DEFAULT_DELTA_MICROS, 16L, false, false));
                assertTrue(memCap.diagnostics().fallbackTriggered(), "memory cap must trigger exact fallback");
                assertEquals(exact.candidates(), memCap.evaluation().candidates());
            }
            return null;
        });
    }

    private void waitUntilDbClockPasses(Instant target) throws InterruptedException {
        for (int i = 0; i < 300; i++) {
            Instant dbNow = jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
            if (!dbNow.isBefore(target)) return;
            Thread.sleep(100);
        }
        fail("DB clock did not pass " + target);
    }
}
