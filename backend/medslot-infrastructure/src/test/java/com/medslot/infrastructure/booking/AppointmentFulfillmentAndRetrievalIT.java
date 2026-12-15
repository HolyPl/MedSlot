package com.medslot.infrastructure.booking;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.infrastructure.availability.*;
import com.medslot.infrastructure.availability.AvailabilityFacts.*;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.*;
import com.medslot.infrastructure.booking.HoldExpiryService.ReleaseOutcome;
import com.medslot.infrastructure.booking.InternalAppointmentConfirmService.*;
import com.medslot.infrastructure.booking.InternalFulfillmentService.*;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.timer.DurableTimer;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * r4 Phase III end-to-end verification (r4 §9.1–§9.7, ADR-002 r4 limited decision):
 * - §9.1 rule selection clock-uncertainty guard (no fallback to older rule version) + v2 canonical digest
 * - §9.7 full two-exam lifecycle: Hold -> Confirm -> CheckIn -> Start1 -> Complete1 -> Start2 -> Complete2 + late expiry NOOP
 * - Confirm vs Expire race in both winning orders + fault rollback
 * - Staff/patient authorization, downtime completion protection, delay impact detection & closed actual_usage immutability
 */
class AppointmentFulfillmentAndRetrievalIT {
    private static final String PASSWORD = "SyntheticPassword!2026";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private PGSimpleDataSource ds;
    private JdbcTemplate jdbc;
    private String schema;
    private IdentityService identity;
    private Actor admin;
    private UUID tenantId;
    private String tenantKey;
    private UUID deptId;
    private UUID otherDeptId;

    private UUID patientA;
    private Actor actorA;
    private UUID patientB;
    private Actor actorB;

    private UUID staffMember1;
    private UUID staffRes1;
    private Actor staffActor1;
    private UUID staffMemberOtherDept;
    private Actor staffActorOtherDept;

    @BeforeEach
    void setup() {
        ds = DatabaseMigrations.environmentDataSource();
        schema = "r4_fulfill_" + UUID.randomUUID().toString().replace("-", "");
        DatabaseMigrations.configure(ds, schema).migrate();
        ds.setCurrentSchema(schema + ",public");
        jdbc = new JdbcTemplate(ds);
        identity = new IdentityService(ds);

        tenantKey = "r4f-" + UUID.randomUUID().toString().substring(0, 8);
        var tenant = identity.bootstrap(tenantKey, "R4 Fulfillment Center", "admin", PASSWORD);
        tenantId = tenant.id();
        admin = identity.authenticate(identity.login(tenantKey, "admin", PASSWORD).token());
        deptId = identity.createDepartment(admin, tenantId, "imaging", "Imaging").id();
        otherDeptId = identity.createDepartment(admin, tenantId, "lab", "Lab").id();

        patientA = identity.createPatient(admin, tenantId, "pat-a", "Patient A").id();
        identity.createPatientAccount(admin, tenantId, patientA, "pat-a", PASSWORD);
        actorA = identity.authenticate(identity.login(tenantKey, "pat-a", PASSWORD).token());

        patientB = identity.createPatient(admin, tenantId, "pat-b", "Patient B").id();
        identity.createPatientAccount(admin, tenantId, patientB, "pat-b", PASSWORD);
        actorB = identity.authenticate(identity.login(tenantKey, "pat-b", PASSWORD).token());

        staffMember1 = identity.createStaff(admin, tenantId, deptId, "st-1", "Tech 1").id();
        staffRes1 = identity.createStaffResource(admin, tenantId, deptId, staffMember1, StaffResourceKind.TECHNICIAN).id();
        identity.createStaffAccount(admin, tenantId, staffMember1, "tech1", PASSWORD);
        staffActor1 = identity.authenticate(identity.login(tenantKey, "tech1", PASSWORD).token());

        staffMemberOtherDept = identity.createStaff(admin, tenantId, otherDeptId, "st-2", "Tech 2").id();
        identity.createStaffResource(admin, tenantId, otherDeptId, staffMemberOtherDept, StaffResourceKind.TECHNICIAN);
        identity.createStaffAccount(admin, tenantId, staffMemberOtherDept, "tech2", PASSWORD);
        staffActorOtherDept = identity.authenticate(identity.login(tenantKey, "tech2", PASSWORD).token());
    }

    @AfterEach
    void cleanup() {
        if (jdbc != null && schema != null) {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    private record FullFixture(
        LocalDate day, Instant winStart, Instant winEnd, Instant s1Start, Instant s2Start,
        UUID eqId, long eqVer, UUID eqUnit1, UUID eqUnit2,
        UUID roomId, long roomVer, UUID roomUnit1,
        UUID staffResId, long staffVer, UUID staffUnit1,
        UUID consId,
        UUID eqQId, UUID rmQId, UUID stQId, UUID consQId,
        UUID exam1Id, UUID combo1, RuleSnapshot rule1,
        UUID exam2Id, UUID combo2, RuleSnapshot rule2,
        UUID orderId, UUID item1, UUID item2
    ) {}

    private FullFixture setupLiveFulfillmentFixture(int serviceSeconds, int gapSeconds, int cleanupSeconds) {
        return setupLiveFulfillmentFixture(serviceSeconds, gapSeconds, cleanupSeconds, 3);
    }

    private FullFixture setupLiveFulfillmentFixture(int serviceSeconds, int gapSeconds, int cleanupSeconds, int leadSeconds) {
        Instant dbNow = CanonicalHoldPlan.truncateToMicros(
            jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
        Instant winStart = dbNow.minusSeconds(60);
        Instant winEnd = dbNow.plusSeconds(3600);
        LocalDate day = dbNow.atOffset(ZoneOffset.UTC).toLocalDate();
        LocalDate endDay = winEnd.atOffset(ZoneOffset.UTC).toLocalDate();

        String tag = UUID.randomUUID().toString().substring(0, 8);
        var eq = identity.createEquipment(admin, tenantId, deptId, "ct-" + tag, "CT Live " + tag, "ct");
        var eqCap = identity.increaseResourceCapacity(admin, tenantId, CalendarResourceKind.EQUIPMENT, eq.id(), eq.version(), 2);
        long eqVer = identity.replaceEquipmentCapabilities(admin, tenantId, deptId, eq.id(), eqCap.version(), List.of("ct")).version();

        var room = identity.createRoom(admin, tenantId, deptId, "rm-" + tag, "Room Live " + tag);
        long rmVer = identity.replaceRoomEquipment(admin, tenantId, deptId, room.id(), room.version(), List.of(eq.id())).version();
        UUID roomUnit1 = identity.resourceCapacity(admin, tenantId, CalendarResourceKind.ROOM, room.id()).units().getFirst().id();
        UUID staffUnit1 = identity.resourceCapacity(admin, tenantId, CalendarResourceKind.STAFF, staffRes1).units().getFirst().id();

        var ex1 = identity.createExamItem(admin, tenantId, "ex1-" + tag, "Live Exam 1 " + tag, "imaging", "");
        var ex2 = identity.createExamItem(admin, tenantId, "ex2-" + tag, "Live Exam 2 " + tag, "imaging", "");
        rmVer = identity.replaceRoomExamItems(admin, tenantId, deptId, room.id(), rmVer, List.of(ex1.id(), ex2.id())).version();
        long stVer = identity.staffResource(admin, tenantId, deptId, staffMember1).version();
        stVer = identity.replaceStaffQualifications(admin, tenantId, deptId, staffMember1, stVer,
            List.of(ex1.id(), ex2.id()), List.of(eq.id())).version();

        // Open calendars across day (and endDay if crossing UTC midnight).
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

        var cons = identity.createConsumable(admin, tenantId, UUID.randomUUID(), deptId, "dye-" + tag, "Dye Live " + tag, "ml", 3);
        var eqQ = identity.putResourceQuota(admin, tenantId, QuotaResourceKind.EQUIPMENT, eq.id(), day, "UTC", 2, 1, 0);
        var rmQ = identity.putResourceQuota(admin, tenantId, QuotaResourceKind.ROOM, room.id(), day, "UTC", 10, 0, 0);
        var stQRows = jdbc.queryForList("SELECT version FROM resource_quota_bucket WHERE tenant_id=? AND resource_kind='STAFF' AND resource_id=? AND business_date=?",
            tenantId, staffRes1, day);
        long stQVer = stQRows.isEmpty() ? 0L : ((Number) stQRows.getFirst().get("version")).longValue();
        var stQ = identity.putResourceQuota(admin, tenantId, QuotaResourceKind.STAFF, staffRes1, day, "UTC", 10, 0, stQVer);
        var consQ = identity.putResourceQuota(admin, tenantId, QuotaResourceKind.CONSUMABLE, cons.id(), day, "UTC", 3, 0, 0);

        UUID combo1 = UUID.randomUUID();
        long v1 = identity.editExamItemDuration(admin, tenantId, ex1.id(), serviceSeconds, ex1.version()).version();
        v1 = identity.replaceExamResourceRequirements(admin, tenantId, ex1.id(), v1, 1,
            List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
        v1 = identity.replaceExamOccupationOffsets(admin, tenantId, ex1.id(), v1, List.of(
            new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, cleanupSeconds),
            new OccupationOffset(OccupationResourceKind.STAFF, 0, 0),
            new OccupationOffset(OccupationResourceKind.ROOM, 0, 0),
            new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0))).version();
        v1 = identity.replaceResourcePolicy(admin, tenantId, ex1.id(), v1,
            List.of(new ResourceCombination(combo1, List.of(eq.id()), List.of(staffRes1), List.of(room.id()))), List.of()).version();
        v1 = identity.replaceBookingPolicy(admin, tenantId, ex1.id(), v1, new BookingRules("UTC", day, endDay,
            0, 86400 * 30, true, 0, true, 0, false, false, 600, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
        v1 = identity.replaceExamConsumables(admin, tenantId, ex1.id(), v1, List.of(new ConsumableNeed(cons.id(), 2))).version();
        var rule1 = identity.publishExamRule(admin, tenantId, ex1.id(), v1, "Pub 1");

        UUID combo2 = UUID.randomUUID();
        long v2 = identity.editExamItemDuration(admin, tenantId, ex2.id(), serviceSeconds, ex2.version()).version();
        v2 = identity.replaceExamResourceRequirements(admin, tenantId, ex2.id(), v2, 1,
            List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
        v2 = identity.replaceExamOccupationOffsets(admin, tenantId, ex2.id(), v2, List.of(
            new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, cleanupSeconds),
            new OccupationOffset(OccupationResourceKind.STAFF, 0, 0),
            new OccupationOffset(OccupationResourceKind.ROOM, 0, 0),
            new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0))).version();
        v2 = identity.replaceResourcePolicy(admin, tenantId, ex2.id(), v2,
            List.of(new ResourceCombination(combo2, List.of(eq.id()), List.of(staffRes1), List.of(room.id()))), List.of()).version();
        v2 = identity.replaceExamDependencies(admin, tenantId, ex2.id(), v2, List.of(new ExamPrerequisite(ex1.id(), gapSeconds))).version();
        v2 = identity.replaceBookingPolicy(admin, tenantId, ex2.id(), v2, new BookingRules("UTC", day, endDay,
            0, 86400 * 30, true, 0, true, 0, false, false, 600, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
        v2 = identity.replaceExamConsumables(admin, tenantId, ex2.id(), v2, List.of(new ConsumableNeed(cons.id(), 1))).version();
        var rule2 = identity.publishExamRule(admin, tenantId, ex2.id(), v2, "Pub 2");

        UUID orderId = UUID.randomUUID(), item1 = UUID.randomUUID(), item2 = UUID.randomUUID();
        identity.createExamOrder(admin, tenantId, orderId, patientA, List.of(
            new OrderItemInput(item1, ex1.id(), List.of()),
            new OrderItemInput(item2, ex2.id(), List.of(item1))));

        Instant freshNow = CanonicalHoldPlan.truncateToMicros(
            jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
        Instant s1Start = freshNow.plusSeconds(leadSeconds);
        Instant s2Start = s1Start.plusSeconds(serviceSeconds + gapSeconds + cleanupSeconds + 1);

        return new FullFixture(day, winStart, winEnd, s1Start, s2Start,
            eq.id(), eqVer, eqCap.units().get(0).id(), eqCap.units().get(1).id(),
            room.id(), rmVer, roomUnit1, staffRes1, stVer, staffUnit1,
            cons.id(), eqQ.id(), rmQ.id(), stQ.id(), consQ.id(),
            ex1.id(), combo1, rule1, ex2.id(), combo2, rule2, orderId, item1, item2);
    }

    private TrustedCandidatePlan buildV2Plan(FullFixture f, Instant planExpiry) {
        var rVers = List.of(
            new ResourceVersion(CalendarResourceKind.EQUIPMENT, f.eqId(), f.eqVer()),
            new ResourceVersion(CalendarResourceKind.ROOM, f.roomId(), f.roomVer()),
            new ResourceVersion(CalendarResourceKind.STAFF, f.staffResId(), f.staffVer()));
        long stQVer = jdbc.queryForObject("SELECT version FROM resource_quota_bucket WHERE tenant_id=? AND id=?", Long.class, tenantId, f.stQId());
        var qExps = List.of(
            new QuotaExpectation(f.eqQId(), 1L),
            new QuotaExpectation(f.rmQId(), 1L),
            new QuotaExpectation(f.stQId(), stQVer),
            new QuotaExpectation(f.consQId(), 1L));
        var units = List.of(
            new ResourceUnitChoice(CalendarResourceKind.EQUIPMENT, f.eqId(), f.eqUnit1()),
            new ResourceUnitChoice(CalendarResourceKind.ROOM, f.roomId(), f.roomUnit1()),
            new ResourceUnitChoice(CalendarResourceKind.STAFF, f.staffResId(), f.staffUnit1()));

        var real = readRealFacts(f);
        var occDays = new LinkedHashMap<OccupancyDayKey, Long>();
        for (var k : List.of(
            new OccupancyDayKey("PATIENT", patientA, f.day()),
            new OccupancyDayKey("UNIT", f.eqUnit1(), f.day()),
            new OccupancyDayKey("UNIT", f.roomUnit1(), f.day()),
            new OccupancyDayKey("UNIT", f.staffUnit1(), f.day()))) {
            occDays.put(k, real.occupancyDayVersions().getOrDefault(k, 0L));
        }

        var usageSubjs = new LinkedHashMap<UsageSubjectKey, Long>();
        for (var u : List.of(
            new UsageSubjectKey("PATIENT", patientA),
            new UsageSubjectKey("UNIT", f.eqUnit1()),
            new UsageSubjectKey("UNIT", f.roomUnit1()),
            new UsageSubjectKey("UNIT", f.staffUnit1()))) {
            usageSubjs.put(u, real.usageSubjectVersions().getOrDefault(u, 0L));
        }

        var stockVerMap = new LinkedHashMap<UUID, Long>();
        for (var sb : real.stockBalances()) stockVerMap.put(sb.consumableId(), sb.version());
        var quotaVerMap = new LinkedHashMap<UUID, Long>();
        for (var qb : real.quotaBalances()) quotaVerMap.put(qb.bucketId(), qb.usageVersion());

        var fv = new ExpectedFactVersions(
            Map.of(f.consId(), stockVerMap.get(f.consId())),
            Map.of(
                f.eqQId(), quotaVerMap.get(f.eqQId()),
                f.rmQId(), quotaVerMap.get(f.rmQId()),
                f.stQId(), quotaVerMap.get(f.stQId()),
                f.consQId(), quotaVerMap.get(f.consQId())),
            occDays, usageSubjs);

        return new TrustedCandidatePlan(tenantId, actorA.id(), patientA, f.orderId(), 1, UUID.randomUUID(),
            CanonicalHoldPlan.truncateToMicros(planExpiry), f.winStart(), f.winEnd(), List.of(),
            List.of(
                new PlanItem(f.item1(), f.rule1().id(), f.rule1().digest(), f.combo1(), List.of(), units, rVers, qExps, f.s1Start()),
                new PlanItem(f.item2(), f.rule2().id(), f.rule2().digest(), f.combo2(), List.of(), units, rVers, qExps, f.s2Start())),
            fv);
    }

    @Test
    void ruleSelectionClockUncertaintyNeverFallsBackToOlderVersionAndV2DigestIsOrderInvariant() {
        var f = setupLiveFulfillmentFixture(20, 2, 1);
        // Build v2 plan BEFORE injecting the synthetic future rule anomaly (exam_rule_snapshot is append-only).
        var plan = buildV2Plan(f, Instant.now().plusSeconds(300));
        // Publish a newer rule version 2 whose effective_at is artificially 60s in the future (simulating clock anomaly).
        long curVer = identity.examItem(admin, tenantId, f.exam1Id()).version();
        curVer = identity.editExamItemDuration(admin, tenantId, f.exam1Id(), 25, curVer).version();
        UUID futureRuleId = UUID.randomUUID();
        String payload = f.rule1().payload();
        jdbc.update("""
            INSERT INTO exam_rule_snapshot(tenant_id,id,exam_item_id,source_version,format_version,payload,digest,published_by,effective_at,change_reason)
            VALUES (?,?,?,?,2,?::jsonb,?,?,clock_timestamp()+interval '60 seconds','Synthetic future clock anomaly')
            """, tenantId, futureRuleId, f.exam1Id(), curVer, payload, IdentityService.digest(payload), admin.id());

        // ExamOrderSupport.latest MUST throw ClockUncertain (never silently fall back to rule1!).
        var writeEx = assertThrows(IdentityService.ClockUncertain.class, () ->
            identity.examOrder(admin, tenantId, f.orderId(), null));
        assertEquals(curVer, writeEx.sourceVersion());
        assertTrue(writeEx.diffMicros() > 0);
        System.out.println("CLOCK_UNCERTAIN_WRITE_EVIDENCE: " + writeEx.getMessage());

        // AvailabilitySnapshotReader.read MUST also throw ClockUncertain (never fall back to rule1!).
        var req = new ResourceSearchRequest.Request(f.orderId(), 1, List.of(
            new ResourceSearchRequest.Item(f.item1(), f.rule1().id(), f.rule1().digest(), null, null),
            new ResourceSearchRequest.Item(f.item2(), f.rule2().id(), f.rule2().digest(), null, null)),
            f.winStart(), f.winEnd(), List.of());
        var readEx = assertThrows(IdentityService.ClockUncertain.class, () ->
            identity.withReadOnlySnapshot(admin, tenantId, ctx -> new AvailabilitySnapshotReader(MAPPER).read(ctx, req, SearchBudgets.defaults())));
        assertEquals(curVer, readEx.sourceVersion());
        System.out.println("CLOCK_UNCERTAIN_READ_EVIDENCE: " + readEx.getMessage());

        // Verify v2 canonical digest: reordered lists produce identical digest, any version change changes digest.
        String d1 = CanonicalHoldPlan.planDigest(plan);
        var reordered = new TrustedCandidatePlan(plan.tenantId(), plan.principalId(), plan.patientId(),
            plan.orderId(), plan.expectedRevision(), plan.planId(), plan.planExpiresAt(),
            plan.windowStart(), plan.windowEnd(), plan.allowedSubstitutions(),
            List.of(plan.items().get(1), plan.items().get(0)), plan.expectedFactVersions());
        assertEquals(d1, CanonicalHoldPlan.planDigest(reordered), "reordered items must have identical v2 digest");
        var mutatedUsage = new LinkedHashMap<>(plan.expectedFactVersions().usageSubjectVersions());
        mutatedUsage.put(new UsageSubjectKey("PATIENT", patientA), 1L);
        var mutated = new TrustedCandidatePlan(plan.tenantId(), plan.principalId(), plan.patientId(),
            plan.orderId(), plan.expectedRevision(), plan.planId(), plan.planExpiresAt(),
            plan.windowStart(), plan.windowEnd(), plan.allowedSubstitutions(), plan.items(),
            new ExpectedFactVersions(plan.expectedFactVersions().stockBalanceVersions(),
                plan.expectedFactVersions().quotaUsageVersions(),
                plan.expectedFactVersions().occupancyDayVersions(), mutatedUsage));
        assertNotEquals(d1, CanonicalHoldPlan.planDigest(mutated), "changing usageSubjectVersion must change v2 digest");
    }

    @Test
    void fullTwoExamFulfillmentLifecycleConservationAndLateExpiryNoop() throws Exception {
        // Spec §9.7 full lifecycle: service=15s, gap=1s, cleanup=1s; stock=3 (2+1), eq general=2 (+1 reserved), cons general=3.
        var f = setupLiveFulfillmentFixture(15, 1, 1);
        var planStore = new ConcurrentHashMap<UUID, TrustedCandidatePlan>();
        var holdService = new InternalBookingHoldService(ds, identity,
            (t, id) -> Optional.ofNullable(planStore.get(id)), new HoldPolicy(Duration.ofSeconds(120), 2));
        var confirmService = new InternalAppointmentConfirmService(ds, identity);
        var fulfillService = new InternalFulfillmentService(ds, identity);
        var expiryService = new HoldExpiryService(ds, identity);

        Instant dbNow = jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
        var plan = buildV2Plan(f, dbNow.plusSeconds(300));
        planStore.put(plan.planId(), plan);
        String digest = CanonicalHoldPlan.planDigest(plan);

        // 1. Hold -> Confirm -> CheckIn both tasks
        var hold = holdService.createHold(actorA, tenantId, new HoldCommand(plan.planId(), digest, UUID.randomUUID()));
        var confirmed = confirmService.confirm(actorA, tenantId, new ConfirmCommand(hold.holdId(), 1L, digest, UUID.randomUUID()));
        assertEquals("CONFIRMED", confirmed.appointmentStatus());
        assertEquals(2, confirmed.tasks().size());
        UUID task1 = confirmed.tasks().stream().filter(t -> t.itemId().equals(f.item1())).findFirst().orElseThrow().taskId();
        UUID task2 = confirmed.tasks().stream().filter(t -> t.itemId().equals(f.item2())).findFirst().orElseThrow().taskId();

        var ci1 = fulfillService.checkIn(actorA, tenantId, new TaskCommand(task1, 1L, UUID.randomUUID()));
        assertEquals("WAITING", ci1.taskStatus());
        assertEquals("CHECKED_IN", ci1.appointmentStatus());
        var ci2 = fulfillService.checkIn(actorA, tenantId, new TaskCommand(task2, 1L, UUID.randomUUID()));
        assertEquals("WAITING", ci2.taskStatus());

        // State 1 check: Hold->Confirm->CheckIn: activePatientPlans=2, openUnit1Actual=0, stock 3/0, eqQ 2/0, consQ 3/0, completed=0.
        assertStateRow(f, 2, 0, 3, 0, 2, 0, 3, 0, 0);

        // Wait until s1Start so L <= t < plannedEnd.
        waitUntilDbClockPasses(f.s1Start());

        // Prerequisite not completed => task2 start MUST be rejected with DEPENDENCY_NOT_READY.
        var depEx = assertThrows(HoldException.class, () ->
            fulfillService.start(staffActor1, tenantId, new TaskCommand(task2, 2L, UUID.randomUUID())));
        assertEquals(ErrorCode.DEPENDENCY_NOT_READY, depEx.code());

        // 2. Start Task 1 -> irreversible stock (2) & quota (1 eq, 2 cons) consumption + open actual_usage!
        var st1 = fulfillService.start(staffActor1, tenantId, new TaskCommand(task1, 2L, UUID.randomUUID()));
        assertEquals("IN_SERVICE", st1.taskStatus());
        assertEquals("IN_PROGRESS", st1.appointmentStatus());
        assertStateRow(f, 2, 1, 1, 2, 1, 1, 1, 2, 0);

        // Verify AuthorityFactsReader in RR snapshot immediately sees open actual_usage & bumped usage_subject_version!
        var factsMid = readRealFacts(f);
        assertEquals(SourceState.READY, factsMid.actualUsageMeta().state());
        assertEquals(1, factsMid.actualUsage().stream().filter(u -> u.unitId().equals(f.eqUnit1()) && u.actualEnd() == null).count());
        assertEquals(1L, factsMid.usageSubjectVersions().get(new UsageSubjectKey("UNIT", f.eqUnit1())));

        // 3. Complete Task 1 -> closes actual_usage with protected_until, logically releases plan, keeps consumed!
        Thread.sleep(150);
        var cp1 = fulfillService.complete(staffActor1, tenantId, new TaskCommand(task1, 3L, UUID.randomUUID()));
        assertEquals("COMPLETED", cp1.taskStatus());
        assertEquals("IN_PROGRESS", cp1.appointmentStatus());
        assertStateRow(f, 1, 0, 1, 2, 1, 1, 1, 2, 1);

        // Closed actual_usage cannot be modified or deleted (DB trigger protection).
        assertThrows(DataAccessException.class, () ->
            jdbc.update("DELETE FROM actual_usage WHERE tenant_id=? AND task_id=?", tenantId, task1));
        assertThrows(DataAccessException.class, () ->
            jdbc.update("UPDATE actual_usage SET ended_at=clock_timestamp() WHERE tenant_id=? AND task_id=?", tenantId, task1));

        // 4. Wait until s2Start (after task1 ended_at + gap + cleanup), Start Task 2 -> consumes remaining 1 stock & 1 eq/cons quota!
        waitUntilDbClockPasses(f.s2Start());
        var st2 = fulfillService.start(staffActor1, tenantId, new TaskCommand(task2, 2L, UUID.randomUUID()));
        assertEquals("IN_SERVICE", st2.taskStatus());
        assertStateRow(f, 1, 1, 0, 3, 0, 2, 0, 3, 1);

        // Device downtime AFTER start MUST NOT block authorized staff from recording completion!
        identity.setResourceOperatingStatus(admin, tenantId, CalendarResourceKind.EQUIPMENT, f.eqId(), f.eqVer(), ResourceOperatingStatus.UNAVAILABLE);

        // 5. Complete Task 2 -> Appointment becomes COMPLETED; late expiry reminder is strictly NOOP!
        Thread.sleep(150);
        var cp2 = fulfillService.complete(staffActor1, tenantId, new TaskCommand(task2, 3L, UUID.randomUUID()));
        assertEquals("COMPLETED", cp2.taskStatus());
        assertEquals("COMPLETED", cp2.appointmentStatus());
        assertStateRow(f, 0, 0, 0, 3, 0, 2, 0, 3, 2);

        // Late expiry reminder on CONFIRMED hold is NOOP.
        assertEquals(ReleaseOutcome.NOOP, expiryService.releaseExpiredHold(tenantId, hold.holdId(), 1L));
        assertEquals(ReleaseOutcome.NOOP, expiryService.releaseExpiredHold(tenantId, hold.holdId(), 2L));

        // Independent SQL conservation & zero-overlap checks (r4 §9.7).
        assertEquals(0L, jdbc.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, tenantId, f.consId()));
        assertEquals(3L, jdbc.queryForObject("SELECT consumed FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, tenantId, f.consId()));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM actual_usage WHERE tenant_id=? AND ended_at IS NULL", Integer.class, tenantId));
        assertEquals(0, jdbc.queryForObject("""
            SELECT count(*) FROM actual_usage a JOIN actual_usage b
              ON a.tenant_id=b.tenant_id AND a.unit_id=b.unit_id AND a.task_id < b.task_id
             AND a.usage_span && b.usage_span WHERE a.tenant_id=?
            """, Integer.class, tenantId));
        var progress = fulfillService.getAppointmentProgress(actorA, tenantId, confirmed.appointmentId());
        assertEquals("COMPLETED", progress.status());
        assertEquals(2, progress.completedCount());
        assertEquals(2, progress.totalCount());

        System.out.println("R4_FULL_LIFECYCLE_EVIDENCE: appt=" + confirmed.appointmentId()
            + " status=" + progress.status() + " stock=0/3 eqQ=0/2 consQ=0/3 completed=2/2");
    }

    @Test
    void confirmVsExpireBothWinningOrdersAndFaultRollbacks() throws Exception {
        // Winning order 1: Confirm wins even when commit returns AFTER expiresAt (decision tick < expiresAt), Expire is NOOP!
        var f1 = setupLiveFulfillmentFixture(30, 1, 1);
        var planStore = new ConcurrentHashMap<UUID, TrustedCandidatePlan>();
        var shortHoldService = new InternalBookingHoldService(ds, identity,
            (t, id) -> Optional.ofNullable(planStore.get(id)), new HoldPolicy(Duration.ofSeconds(3), 2));
        var confirmService = new InternalAppointmentConfirmService(ds, identity);
        var expiryService = new HoldExpiryService(ds, identity);

        Instant dbNow = jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
        var plan1 = buildV2Plan(f1, dbNow.plusSeconds(300));
        planStore.put(plan1.planId(), plan1);
        String d1 = CanonicalHoldPlan.planDigest(plan1);
        var hold1 = shortHoldService.createHold(actorA, tenantId, new HoldCommand(plan1.planId(), d1, UUID.randomUUID()));

        // Pause AFTER_HOLD_UPDATE until DB clock passes expiresAt, then commit -> Confirm still wins!
        var confirmed = confirmService.confirm(actorA, tenantId, new ConfirmCommand(hold1.holdId(), 1L, d1, UUID.randomUUID()),
            stage -> {
                if (stage == ConfirmFaultPoint.AFTER_HOLD_UPDATE) {
                    try { waitUntilDbClockPasses(hold1.expiresAt()); } catch (InterruptedException e) { throw new RuntimeException(e); }
                }
            });
        assertEquals("CONFIRMED", confirmed.appointmentStatus());
        assertEquals(ReleaseOutcome.NOOP, expiryService.releaseExpiredHold(tenantId, hold1.holdId(), 1L));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM appointment WHERE tenant_id=? AND hold_id=?", Integer.class, tenantId, hold1.holdId()));

        // Winning order 2: Confirm fault rollback -> Expire wins cleanly!
        var f2 = setupLiveFulfillmentFixture(30, 1, 1, 120);
        // Use a fresh patient B order on a fresh fixture via tenant B or simply test fault rollback on a new schema-isolated hold:
        // Since f2 created a new order for patientA, create hold2 on f2.
        Instant dbNow2 = jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
        var plan2 = buildV2Plan(f2, dbNow2.plusSeconds(300));
        planStore.put(plan2.planId(), plan2);
        String d2 = CanonicalHoldPlan.planDigest(plan2);
        var hold2 = shortHoldService.createHold(actorA, tenantId, new HoldCommand(plan2.planId(), d2, UUID.randomUUID()));

        assertThrows(IllegalStateException.class, () -> confirmService.confirm(actorA, tenantId,
            new ConfirmCommand(hold2.holdId(), 1L, d2, UUID.randomUUID()),
            stage -> { if (stage == ConfirmFaultPoint.AFTER_LAST_TASK) throw new IllegalStateException("injected confirm fail"); }));
        assertEquals("HELD", jdbc.queryForObject("SELECT state FROM booking_hold WHERE tenant_id=? AND id=?", String.class, tenantId, hold2.holdId()));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM appointment WHERE tenant_id=? AND hold_id=?", Integer.class, tenantId, hold2.holdId()));

        // Wait past expiresAt -> Confirm MUST fail (INVALID_STATE), Expire wins!
        waitUntilDbClockPasses(hold2.expiresAt());
        var lateConfirm = assertThrows(HoldException.class, () -> confirmService.confirm(actorA, tenantId,
            new ConfirmCommand(hold2.holdId(), 1L, d2, UUID.randomUUID())));
        assertEquals(ErrorCode.INVALID_STATE, lateConfirm.code());
        assertEquals(ReleaseOutcome.RELEASED, expiryService.releaseExpiredHold(tenantId, hold2.holdId(), 1L));
    }

    @Test
    void staffAuthorizationDelayImpactDetectionAndStartRollback() throws Exception {
        var f = setupLiveFulfillmentFixture(2, 0, 1);
        var planStore = new ConcurrentHashMap<UUID, TrustedCandidatePlan>();
        var holdService = new InternalBookingHoldService(ds, identity,
            (t, id) -> Optional.ofNullable(planStore.get(id)), HoldPolicy.testBaselineDefault());
        var confirmService = new InternalAppointmentConfirmService(ds, identity);
        var fulfillService = new InternalFulfillmentService(ds, identity);
        var delayDetector = new DelayImpactDetector(ds, identity);

        Instant dbNow = jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
        var plan = buildV2Plan(f, dbNow.plusSeconds(300));
        planStore.put(plan.planId(), plan);
        String d = CanonicalHoldPlan.planDigest(plan);
        var hold = holdService.createHold(actorA, tenantId, new HoldCommand(plan.planId(), d, UUID.randomUUID()));
        var confirmed = confirmService.confirm(actorA, tenantId, new ConfirmCommand(hold.holdId(), 1L, d, UUID.randomUUID()));
        UUID task1 = confirmed.tasks().stream().filter(t -> t.itemId().equals(f.item1())).findFirst().orElseThrow().taskId();
        UUID task2 = confirmed.tasks().stream().filter(t -> t.itemId().equals(f.item2())).findFirst().orElseThrow().taskId();

        // Authorization rejections: ADMIN cannot checkIn or start; Patient B cannot checkIn; other-dept staff cannot start.
        assertEquals(ErrorCode.UNAUTHORIZED, assertThrows(HoldException.class, () ->
            fulfillService.checkIn(admin, tenantId, new TaskCommand(task1, 1L, UUID.randomUUID()))).code());
        assertEquals(ErrorCode.UNAUTHORIZED, assertThrows(HoldException.class, () ->
            fulfillService.checkIn(actorB, tenantId, new TaskCommand(task1, 1L, UUID.randomUUID()))).code());
        assertEquals(ErrorCode.UNAUTHORIZED, assertThrows(HoldException.class, () ->
            fulfillService.start(admin, tenantId, new TaskCommand(task1, 1L, UUID.randomUUID()))).code());
        assertEquals(ErrorCode.UNAUTHORIZED, assertThrows(HoldException.class, () ->
            fulfillService.start(staffActorOtherDept, tenantId, new TaskCommand(task1, 1L, UUID.randomUUID()))).code());

        // Start before checkIn rejected.
        assertEquals(ErrorCode.INVALID_STATE, assertThrows(HoldException.class, () ->
            fulfillService.start(staffActor1, tenantId, new TaskCommand(task1, 1L, UUID.randomUUID()))).code());

        fulfillService.checkIn(actorA, tenantId, new TaskCommand(task1, 1L, UUID.randomUUID()));
        waitUntilDbClockPasses(f.s1Start());

        // Fault injection AFTER_START_BALANCE rolls back actual_usage, stock/quota consumption, and task status completely!
        assertThrows(IllegalStateException.class, () -> fulfillService.start(staffActor1, tenantId,
            new TaskCommand(task1, 2L, UUID.randomUUID()),
            stage -> { if (stage == FulfillmentFaultPoint.AFTER_START_BALANCE) throw new IllegalStateException("injected start fail"); }));
        assertEquals("WAITING", jdbc.queryForObject("SELECT status FROM exam_task WHERE tenant_id=? AND id=?", String.class, tenantId, task1));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM actual_usage WHERE tenant_id=? AND task_id=?", Integer.class, tenantId, task1));
        assertEquals(3L, jdbc.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, tenantId, f.consId()));
        assertEquals(0L, jdbc.queryForObject("SELECT consumed FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, tenantId, f.consId()));

        // Start task1 cleanly, then simulate overrun past task2 start -> DelayImpactDetector marks task2 AT_RISK idempotently!
        fulfillService.start(staffActor1, tenantId, new TaskCommand(task1, 2L, UUID.randomUUID()));
        Instant overrunCutoff = f.s2Start().plusSeconds(10);
        var page1 = delayDetector.detectAndMark(tenantId, task1, overrunCutoff, null, 100);
        assertTrue(page1.sourceOverrun());
        assertEquals(List.of(task2), page1.markedTaskIds());
        assertFalse(page1.hasMore());
        long verAfterMark = jdbc.queryForObject("SELECT version FROM exam_task WHERE tenant_id=? AND id=?", Long.class, tenantId, task2);
        assertEquals("AT_RISK", jdbc.queryForObject("SELECT recovery_status FROM exam_task WHERE tenant_id=? AND id=?", String.class, tenantId, task2));

        // Repeated detection with same source & reason MUST NOT bump task2 version again!
        var page2 = delayDetector.detectAndMark(tenantId, task1, overrunCutoff, null, 100);
        assertEquals(verAfterMark, jdbc.queryForObject("SELECT version FROM exam_task WHERE tenant_id=? AND id=?", Long.class, tenantId, task2));
    }

    private void assertStateRow(FullFixture f, int activePatPlans, int openUnit1Actual,
                                long stockRes, long stockCons, long eqHeld, long eqUsed,
                                long consHeld, long consUsed, int completedTasks) {
        assertEquals(activePatPlans, jdbc.queryForObject("SELECT count(*) FROM hold_item WHERE tenant_id=? AND patient_id=? AND active", Integer.class, tenantId, patientA));
        assertEquals(openUnit1Actual, jdbc.queryForObject("SELECT count(*) FROM actual_usage WHERE tenant_id=? AND unit_id=? AND ended_at IS NULL", Integer.class, tenantId, f.eqUnit1()));
        var sb = jdbc.queryForMap("SELECT reserved, consumed FROM stock_balance WHERE tenant_id=? AND consumable_id=?", tenantId, f.consId());
        assertEquals(stockRes, ((Number) sb.get("reserved")).longValue());
        assertEquals(stockCons, ((Number) sb.get("consumed")).longValue());
        var eqB = jdbc.queryForMap("SELECT general_held, general_used FROM quota_balance WHERE tenant_id=? AND bucket_id=?", tenantId, f.eqQId());
        assertEquals(eqHeld, ((Number) eqB.get("general_held")).longValue());
        assertEquals(eqUsed, ((Number) eqB.get("general_used")).longValue());
        var cB = jdbc.queryForMap("SELECT general_held, general_used FROM quota_balance WHERE tenant_id=? AND bucket_id=?", tenantId, f.consQId());
        assertEquals(consHeld, ((Number) cB.get("general_held")).longValue());
        assertEquals(consUsed, ((Number) cB.get("general_used")).longValue());
        assertEquals(completedTasks, jdbc.queryForObject("SELECT count(*) FROM exam_task WHERE tenant_id=? AND status='COMPLETED'", Integer.class, tenantId));
    }

    private AuthorityFacts readRealFacts(FullFixture f) {
        var req = new ResourceSearchRequest.Request(f.orderId(), 1, List.of(
            new ResourceSearchRequest.Item(f.item1(), f.rule1().id(), f.rule1().digest(), null, null),
            new ResourceSearchRequest.Item(f.item2(), f.rule2().id(), f.rule2().digest(), null, null)),
            f.winStart(), f.winEnd(), List.of());
        return identity.withReadOnlySnapshot(admin, tenantId, ctx -> {
            var cfg = new AvailabilitySnapshotReader(MAPPER).read(ctx, req, SearchBudgets.defaults());
            return AuthorityFactsReader.readInSameSnapshot(ctx, cfg, f.winStart(), f.winEnd());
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
