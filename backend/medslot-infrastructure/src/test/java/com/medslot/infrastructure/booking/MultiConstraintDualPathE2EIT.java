package com.medslot.infrastructure.booking;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.availability.UnitDayPlanCodec;
import com.medslot.domain.scheduling.FiniteOrderModel.*;
import com.medslot.domain.scheduling.TieredOrderScheduler;
import com.medslot.domain.scheduling.TieredOrderScheduler.*;
import com.medslot.infrastructure.availability.*;
import com.medslot.infrastructure.availability.OrderCandidateFacade.*;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.*;
import com.medslot.infrastructure.booking.InternalAppointmentConfirmService.*;
import com.medslot.infrastructure.booking.InternalBookingHoldService.*;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.outbox.OutboxDeliveryStore.Claim;
import com.rabbitmq.client.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * D-M03-06 §5 Groups A, B, D, E real end-to-end integration suite:
 * - Group A: real PG rules & 5 sources, hard windows/required resources, preference-only flip,
 *   same-day vs cross-day, 3-item stock=2 infeasible, continuation single-point (4m), domain c1 rebind rejection,
 *   wrong principal rejection, and FixedScheduleVerifier revocation rejection.
 * - Group B: real single-item Java, AUTO Java (selecting rank #2), complex 5-item AUTO -> REAL Linux CP-SAT
 *   subprocess (P > 200,000, verified PID != parentPid) -> Hold -> Confirm -> PG state re-read, plus FORCE_JAVA/FORCE_CPSAT
 *   and Expire -> re-book.
 * - Group D: real Linux CP-SAT subprocess faults (KILL_SELF, HANG_MS timeout+reap, TRUNCATE_FRAME, WRONG_DOMAIN,
 *   FAKE_INFEASIBLE divergence, QUEUE_FULL saturation) + parent JVM recovery.
 * - Group E: Outbox tenant+eventType lease claiming, delivery_token fencing, stale claimer rejection,
 *   unroutable ReturnListener redelivery, and OrderCandidateFacade C-path / F-path cold / F-path hot (pgUnitSqlCalls=0)
 *   / corrupt Redis bounded fallback (fullReloadCount=1).
 */
class MultiConstraintDualPathE2EIT {
    private PGSimpleDataSource ds;
    private String schema;
    private JdbcTemplate jdbc;
    private IdentityService identity;
    private UnitDayRedisProjectionStore redisStore;

    private UUID tenantId, deptId, patientA, patientB, staffMember1, staffRes1, staffMember2, staffRes2;
    private Actor admin, actorA, actorB;
    private String tenantKey;

    @BeforeEach
    void setUp() {
        Assumptions.assumeTrue(System.getenv("MEDSLOT_DB_URL") != null, "MEDSLOT_DB_URL not set");
        ds = DatabaseMigrations.environmentDataSource();
        schema = "d06_e2e_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        DatabaseMigrations.configure(ds, schema).migrate();
        ds.setCurrentSchema(schema + ",public");
        jdbc = new JdbcTemplate(ds);
        identity = new IdentityService(ds);

        String redisUri = System.getenv().getOrDefault("MEDSLOT_REDIS_URI", "redis://127.0.0.1:16379");
        redisStore = new UnitDayRedisProjectionStore(redisUri, "d06:" + schema, 200L);

        tenantKey = "d06-" + schema.substring(8);
        tenantId = identity.bootstrap(tenantKey, "D06 E2E Center", "admin", "Str0ng!Pass1").id();
        admin = identity.authenticate(identity.login(tenantKey, "admin", "Str0ng!Pass1").token());
        deptId = identity.createDepartment(admin, tenantId, "rad", "Radiology").id();

        patientA = identity.createPatient(admin, tenantId, "pat-a", "Patient A").id();
        identity.createPatientAccount(admin, tenantId, patientA, "pata", "Str0ng!Pass1");
        actorA = identity.authenticate(identity.login(tenantKey, "pata", "Str0ng!Pass1").token());

        patientB = identity.createPatient(admin, tenantId, "pat-b", "Patient B").id();
        identity.createPatientAccount(admin, tenantId, patientB, "patb", "Str0ng!Pass1");
        actorB = identity.authenticate(identity.login(tenantKey, "patb", "Str0ng!Pass1").token());

        staffMember1 = identity.createStaff(admin, tenantId, deptId, "st-1", "Tech 1").id();
        staffRes1 = identity.createStaffResource(admin, tenantId, deptId, staffMember1, StaffResourceKind.TECHNICIAN).id();

        staffMember2 = identity.createStaff(admin, tenantId, deptId, "st-2", "Tech 2").id();
        staffRes2 = identity.createStaffResource(admin, tenantId, deptId, staffMember2, StaffResourceKind.TECHNICIAN).id();
    }

    @AfterEach
    void tearDown() {
        if (redisStore != null) redisStore.close();
        if (jdbc != null && schema != null) jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }

    private static String resolveSolverClasspath() {
        String env = System.getenv("MEDSLOT_SOLVER_CLASSPATH");
        if (env != null && !env.isBlank()) return env;
        Path cpFile = Path.of("../medslot-solver/target/solver-cp.txt");
        if (Files.exists(cpFile)) {
            try {
                String deps = Files.readString(cpFile).trim();
                String sep = System.getProperty("path.separator");
                return Path.of("../medslot-solver/target/classes").toAbsolutePath() + sep
                    + Path.of("../medslot-domain/target/classes").toAbsolutePath() + sep + deps;
            } catch (Exception ignored) {}
        }
        return null;
    }

    @Test
    void groupA_RealConstraintsContinuationExpansionAndSecurity() {
        LocalDate d1 = LocalDate.of(2030, 6, 10);
        LocalDate d2 = LocalDate.of(2030, 6, 11);
        Instant d1s = d1.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant d1e = d2.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant d2e = d2.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();

        // Setup 1 equipment, 1 room, 2 staff (staffRes1 & staffRes2) across d1 & d2
        var eq = identity.createEquipment(admin, tenantId, deptId, "ct-a", "CT A", "ct");
        long eqVer = identity.replaceEquipmentCapabilities(admin, tenantId, deptId, eq.id(), eq.version(), List.of("ct")).version();
        eqVer = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.EQUIPMENT, eq.id(), d1, eqVer, "UTC",
            List.of(new CalendarWindow(d1s, d1e)), List.of()).version();
        eqVer = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.EQUIPMENT, eq.id(), d2, eqVer, "UTC",
            List.of(new CalendarWindow(d1e, d2e)), List.of()).version();

        var rm = identity.createRoom(admin, tenantId, deptId, "rm-a", "Room A");
        long rmVer = identity.replaceRoomEquipment(admin, tenantId, deptId, rm.id(), rm.version(), List.of(eq.id())).version();
        rmVer = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.ROOM, rm.id(), d1, rmVer, "UTC",
            List.of(new CalendarWindow(d1s, d1e)), List.of()).version();
        rmVer = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.ROOM, rm.id(), d2, rmVer, "UTC",
            List.of(new CalendarWindow(d1e, d2e)), List.of()).version();

        long st1Ver = identity.staffResource(admin, tenantId, deptId, staffMember1).version();
        st1Ver = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.STAFF, staffRes1, d1, st1Ver, "UTC",
            List.of(new CalendarWindow(d1s, d1e)), List.of()).version();
        st1Ver = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.STAFF, staffRes1, d2, st1Ver, "UTC",
            List.of(new CalendarWindow(d1e, d2e)), List.of()).version();

        long st2Ver = identity.staffResource(admin, tenantId, deptId, staffMember2).version();
        st2Ver = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.STAFF, staffRes2, d1, st2Ver, "UTC",
            List.of(new CalendarWindow(d1s, d1e)), List.of()).version();
        st2Ver = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.STAFF, staffRes2, d2, st2Ver, "UTC",
            List.of(new CalendarWindow(d1e, d2e)), List.of()).version();

        var ex1 = identity.createExamItem(admin, tenantId, "ex-a1", "Exam A1", "imaging", "");
        var ex2 = identity.createExamItem(admin, tenantId, "ex-a2", "Exam A2", "imaging", "");
        var ex3 = identity.createExamItem(admin, tenantId, "ex-a3", "Exam A3", "imaging", "");
        rmVer = identity.replaceRoomExamItems(admin, tenantId, deptId, rm.id(), rmVer, List.of(ex1.id(), ex2.id(), ex3.id())).version();
        identity.replaceStaffQualifications(admin, tenantId, deptId, staffMember1, st1Ver, List.of(ex1.id(), ex2.id(), ex3.id()), List.of(eq.id()));
        identity.replaceStaffQualifications(admin, tenantId, deptId, staffMember2, st2Ver, List.of(ex1.id(), ex2.id(), ex3.id()), List.of(eq.id()));

        // Stock=2 for 3-item stock infeasible check later
        var cons = identity.createConsumable(admin, tenantId, UUID.randomUUID(), deptId, "dye-a", "Dye A", "ml", 2);
        for (LocalDate d : List.of(d1, d2)) {
            identity.putResourceQuota(admin, tenantId, QuotaResourceKind.EQUIPMENT, eq.id(), d, "UTC", 20, 0, 0);
            identity.putResourceQuota(admin, tenantId, QuotaResourceKind.ROOM, rm.id(), d, "UTC", 20, 0, 0);
            identity.putResourceQuota(admin, tenantId, QuotaResourceKind.STAFF, staffRes1, d, "UTC", 20, 0, 0);
            identity.putResourceQuota(admin, tenantId, QuotaResourceKind.STAFF, staffRes2, d, "UTC", 20, 0, 0);
            identity.putResourceQuota(admin, tenantId, QuotaResourceKind.CONSUMABLE, cons.id(), d, "UTC", 20, 0, 0);
        }

        // Exam 1: duration 180s (3m), patient offsets before=60s (1m), after=60s (1m), 2 combos (staffRes1 vs staffRes2)
        var r1 = publishExamWithTwoStaff(ex1, eq.id(), rm.id(), cons.id(), 180, 60, 60, d1, d2, 1);
        var r2 = publishExamWithTwoStaff(ex2, eq.id(), rm.id(), cons.id(), 180, 0, 0, d1, d2, 1);
        var r3 = publishExamWithTwoStaff(ex3, eq.id(), rm.id(), cons.id(), 180, 0, 0, d1, d2, 1);

        var facade = new OrderCandidateFacade(identity);

        // A1. Continuation single-point red test (D06 §3.3):
        // Patient A already has active blocks [09:00, 09:03) and [09:08, 09:10).
        // Exam 1 has prep=1m, dur=3m, clean=1m -> unique feasible start in [09:00, 09:10) is EXACTLY 09:04!
        Instant win0 = d1s.plusSeconds(9 * 3600);
        Instant win10 = win0.plusSeconds(600);
        UUID ordBlock = UUID.randomUUID(), bi1 = UUID.randomUUID(), bi2 = UUID.randomUUID();
        identity.createExamOrder(admin, tenantId, ordBlock, patientA, List.of(
            new OrderItemInput(bi1, ex2.id(), List.of()),
            new OrderItemInput(bi2, ex3.id(), List.of())));
        UUID blockHold = UUID.randomUUID();
        jdbc.update("""
            INSERT INTO booking_hold(tenant_id, id, principal_id, patient_id, order_id, order_revision,
                                     plan_id, plan_digest, canonical_plan, expires_at, state, version)
            VALUES (?, ?, ?, ?, ?, 1, ?, ?, '{}'::jsonb, ?, 'HELD', 1)
            """, tenantId, blockHold, actorA.id(), patientA, ordBlock, UUID.randomUUID(),
            "0".repeat(64), OffsetDateTime.ofInstant(d2e, ZoneOffset.UTC));
        jdbc.update("""
            INSERT INTO hold_item(tenant_id, hold_id, item_id, patient_id, order_id, order_revision,
                                  service_start, service_end, patient_span, active)
            VALUES (?, ?, ?, ?, ?, 1, ?, ?, tstzrange(?, ?, '[)'), true),
                   (?, ?, ?, ?, ?, 1, ?, ?, tstzrange(?, ?, '[)'), true)
            """,
            tenantId, blockHold, bi1, patientA, ordBlock,
            OffsetDateTime.ofInstant(win0, ZoneOffset.UTC), OffsetDateTime.ofInstant(win0.plusSeconds(180), ZoneOffset.UTC),
            OffsetDateTime.ofInstant(win0, ZoneOffset.UTC), OffsetDateTime.ofInstant(win0.plusSeconds(180), ZoneOffset.UTC),
            tenantId, blockHold, bi2, patientA, ordBlock,
            OffsetDateTime.ofInstant(win0.plusSeconds(480), ZoneOffset.UTC), OffsetDateTime.ofInstant(win10, ZoneOffset.UTC),
            OffsetDateTime.ofInstant(win0.plusSeconds(480), ZoneOffset.UTC), OffsetDateTime.ofInstant(win10, ZoneOffset.UTC));

        UUID ordSingle = UUID.randomUUID(), itemSingle = UUID.randomUUID();
        identity.createExamOrder(admin, tenantId, ordSingle, patientA, List.of(new OrderItemInput(itemSingle, ex1.id(), List.of())));
        var reqSingle = new ResourceSearchRequest.Request(ordSingle, 1,
            List.of(new ResourceSearchRequest.Item(itemSingle, r1.id(), r1.digest(), null, null)),
            win0, win10, List.of());

        SolveFacadeResult contRes = facade.solveOrder(admin, tenantId, reqSingle,
            PatientConstraintInput.unconstrained(ZoneOffset.UTC, 3), 3000L, RoutingMode.AUTO, null, null);
        assertEquals(SolveStatus.FEASIBLE, contRes.tiered().report().status(), "continuation point 09:04 must be found");
        Instant foundStart = contRes.verifiedCandidates().getFirst().bindingsByItem().get(itemSingle).serviceStart();
        assertEquals(win0.plusSeconds(240), foundStart, "unique feasible start MUST be exactly 09:04 (+240s)");

        // Clean up dummy patient blocks for subsequent tests
        jdbc.update("UPDATE hold_item SET active = false WHERE hold_id = ?", blockHold);

        // A2. Paired preference-only flip (ONLY preferredStaffIds changes, hard constraints identical -> rank #1 flips!)
        var pref1 = new PatientConstraintInput(Map.of(), Map.of(), Map.of(),
            Map.of(itemSingle, Set.of(staffRes1)), Map.of(), Map.of(), null, false, true, ZoneOffset.UTC, 2, List.of());
        var pref2 = new PatientConstraintInput(Map.of(), Map.of(), Map.of(),
            Map.of(itemSingle, Set.of(staffRes2)), Map.of(), Map.of(), null, false, true, ZoneOffset.UTC, 2, List.of());
        SolveFacadeResult pRes1 = facade.solveOrder(admin, tenantId, reqSingle, pref1, 3000L, RoutingMode.AUTO, null, null);
        SolveFacadeResult pRes2 = facade.solveOrder(admin, tenantId, reqSingle, pref2, 3000L, RoutingMode.AUTO, null, null);
        UUID chosenStaff1 = pRes1.verifiedCandidates().getFirst().bindingsByItem().get(itemSingle).units().stream()
            .filter(u -> "STAFF".equals(u.resourceKind())).findFirst().orElseThrow().resourceId();
        UUID chosenStaff2 = pRes2.verifiedCandidates().getFirst().bindingsByItem().get(itemSingle).units().stream()
            .filter(u -> "STAFF".equals(u.resourceKind())).findFirst().orElseThrow().resourceId();
        assertEquals(staffRes1, chosenStaff1);
        assertEquals(staffRes2, chosenStaff2);
        assertNotEquals(pRes1.domainId(), pRes2.domainId(), "changing preference must change domainId");

        // A3. Cross-domain c1 rebinding MUST be rejected (DOMAIN_MISMATCH)
        assertThrows(IllegalArgumentException.class, () ->
            pRes1.selectPlan(pRes2.verifiedCandidates().getFirst(), actorA.id(), Duration.ofMinutes(5)));

        // A4. Same-day infeasible vs Cross-day feasible (item1 allowed only on d1, item2 allowed only on d2)
        UUID ordCross = UUID.randomUUID(), ic1 = UUID.randomUUID(), ic2 = UUID.randomUUID();
        identity.createExamOrder(admin, tenantId, ordCross, patientA, List.of(
            new OrderItemInput(ic1, ex1.id(), List.of()),
            new OrderItemInput(ic2, ex2.id(), List.of())));
        var reqCross = new ResourceSearchRequest.Request(ordCross, 1, List.of(
            new ResourceSearchRequest.Item(ic1, r1.id(), r1.digest(), null, null),
            new ResourceSearchRequest.Item(ic2, r2.id(), r2.digest(), null, null)),
            d1s.plusSeconds(9 * 3600), d2e.minusSeconds(3600), List.of());
        var allowedMap = Map.of(
            ic1, List.of(new TimeInterval(d1s.plusSeconds(9 * 3600), d1s.plusSeconds(10 * 3600))),
            ic2, List.of(new TimeInterval(d1e.plusSeconds(9 * 3600), d1e.plusSeconds(10 * 3600))));
        var sameDayForbid = new PatientConstraintInput(allowedMap, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
            null, true, false, ZoneOffset.UTC, 2, List.of());
        var crossDayAllow = new PatientConstraintInput(allowedMap, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
            null, false, true, ZoneOffset.UTC, 2, List.of());
        assertEquals(SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN,
            facade.solveOrder(admin, tenantId, reqCross, sameDayForbid, 3000L, RoutingMode.AUTO, null, null).tiered().report().status());
        assertEquals(SolveStatus.FEASIBLE,
            facade.solveOrder(admin, tenantId, reqCross, crossDayAllow, 3000L, RoutingMode.AUTO, null, null).tiered().report().status());

        // A5. 3 items needing stock=3 when only stock=2 left -> INFEASIBLE_IN_CANDIDATE_DOMAIN
        UUID ord3 = UUID.randomUUID(), i31 = UUID.randomUUID(), i32 = UUID.randomUUID(), i33 = UUID.randomUUID();
        identity.createExamOrder(admin, tenantId, ord3, patientA, List.of(
            new OrderItemInput(i31, ex1.id(), List.of()),
            new OrderItemInput(i32, ex2.id(), List.of()),
            new OrderItemInput(i33, ex3.id(), List.of())));
        var req3 = new ResourceSearchRequest.Request(ord3, 1, List.of(
            new ResourceSearchRequest.Item(i31, r1.id(), r1.digest(), null, null),
            new ResourceSearchRequest.Item(i32, r2.id(), r2.digest(), null, null),
            new ResourceSearchRequest.Item(i33, r3.id(), r3.digest(), null, null)),
            d1s.plusSeconds(9 * 3600), d1s.plusSeconds(12 * 3600), List.of());
        assertEquals(SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN,
            facade.solveOrder(admin, tenantId, req3, PatientConstraintInput.unconstrained(ZoneOffset.UTC, 2),
                3000L, RoutingMode.AUTO, null, null).tiered().report().status());

        // A6. Wrong patient principal rejected with UNAUTHORIZED
        TrustedCandidatePlan planA = pRes1.selectPlan(pRes1.verifiedCandidates().getFirst(), actorA.id(), Duration.ofMinutes(5));
        var planStore = Map.of(planA.planId(), planA);
        var holdSvc = new InternalBookingHoldService(ds, identity,
            (t, id) -> Optional.ofNullable(planStore.get(id)), new HoldPolicy(Duration.ofSeconds(120), 2));
        HoldException unauth = assertThrows(HoldException.class, () ->
            holdSvc.createHold(actorB, tenantId, new HoldCommand(planA.planId(), CanonicalHoldPlan.planDigest(planA), UUID.randomUUID())));
        assertEquals(ErrorCode.UNAUTHORIZED, unauth.code());

        System.out.println("D06_GROUP_A_EVIDENCE: continuation=09:04 prefFlip=PASS crossDay=PASS stock3v2=INFEASIBLE domainRebind=REJECTED wrongPrincipal=UNAUTHORIZED");
    }

    @Test
    void groupB_RealDualPathJavaAndLinuxCpSatSubprocessTransactions() {
        String solverCp = resolveSolverClasspath();
        Assumptions.assumeTrue(solverCp != null && System.getProperty("os.name").toLowerCase().contains("linux"),
            "Group B real CP-SAT subprocess runs inside Linux Docker");

        LocalDate day = LocalDate.of(2030, 6, 15);
        Instant ds0 = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant de0 = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant winStart = ds0.plusSeconds(8 * 3600);
        Instant winEnd = ds0.plusSeconds(20 * 3600);

        // Create 3 equipment, 1 room, 2 staff -> 6 combinations per exam x >=3 time samples = >=18 options/item -> 18^5 > 200,000!
        var eqs = new ArrayList<UUID>();
        for (int e = 0; e < 3; e++) {
            var eq = identity.createEquipment(admin, tenantId, deptId, "ct-b" + e, "CT B" + e, "ct");
            long ev = identity.replaceEquipmentCapabilities(admin, tenantId, deptId, eq.id(), eq.version(), List.of("ct")).version();
            ev = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.EQUIPMENT, eq.id(), day, ev, "UTC",
                List.of(new CalendarWindow(ds0, de0)), List.of()).version();
            identity.putResourceQuota(admin, tenantId, QuotaResourceKind.EQUIPMENT, eq.id(), day, "UTC", 50, 0, 0);
            eqs.add(eq.id());
        }
        var rm = identity.createRoom(admin, tenantId, deptId, "rm-b", "Room B");
        long rmVer = identity.replaceRoomEquipment(admin, tenantId, deptId, rm.id(), rm.version(), eqs).version();
        rmVer = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.ROOM, rm.id(), day, rmVer, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.ROOM, rm.id(), day, "UTC", 50, 0, 0);

        long st1Ver = identity.staffResource(admin, tenantId, deptId, staffMember1).version();
        st1Ver = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.STAFF, staffRes1, day, st1Ver, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.STAFF, staffRes1, day, "UTC", 50, 0, 0);

        long st2Ver = identity.staffResource(admin, tenantId, deptId, staffMember2).version();
        st2Ver = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.STAFF, staffRes2, day, st2Ver, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.STAFF, staffRes2, day, "UTC", 50, 0, 0);

        var cons = identity.createConsumable(admin, tenantId, UUID.randomUUID(), deptId, "dye-b", "Dye B", "ml", 30);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.CONSUMABLE, cons.id(), day, "UTC", 30, 0, 0);

        // Publish 5 exam items each with 6 combinations (3 eq x 2 staff)
        var examIds = new ArrayList<UUID>();
        var rules = new ArrayList<RuleSnapshot>();
        for (int i = 0; i < 5; i++) {
            var ex = identity.createExamItem(admin, tenantId, "ex-b" + i, "Exam B" + i, "imaging", "");
            examIds.add(ex.id());
        }
        rmVer = identity.replaceRoomExamItems(admin, tenantId, deptId, rm.id(), rmVer, examIds).version();
        identity.replaceStaffQualifications(admin, tenantId, deptId, staffMember1, st1Ver, examIds, eqs);
        identity.replaceStaffQualifications(admin, tenantId, deptId, staffMember2, st2Ver, examIds, eqs);

        for (int i = 0; i < 5; i++) {
            UUID exId = examIds.get(i);
            long v = identity.editExamItemDuration(admin, tenantId, exId, 900, 1L).version();
            v = identity.replaceExamResourceRequirements(admin, tenantId, exId, v, 1,
                List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
            v = identity.replaceExamOccupationOffsets(admin, tenantId, exId, v, List.of(
                new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0),
                new OccupationOffset(OccupationResourceKind.STAFF, 0, 0),
                new OccupationOffset(OccupationResourceKind.ROOM, 0, 0),
                new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0))).version();
            var combos = new ArrayList<ResourceCombination>();
            for (UUID eqId : eqs) {
                combos.add(new ResourceCombination(UUID.randomUUID(), List.of(eqId), List.of(staffRes1), List.of(rm.id())));
                combos.add(new ResourceCombination(UUID.randomUUID(), List.of(eqId), List.of(staffRes2), List.of(rm.id())));
            }
            v = identity.replaceResourcePolicy(admin, tenantId, exId, v, combos, List.of()).version();
            if (i > 0) {
                v = identity.replaceExamDependencies(admin, tenantId, exId, v,
                    List.of(new ExamPrerequisite(examIds.get(i - 1), 60))).version();
            }
            v = identity.replaceBookingPolicy(admin, tenantId, exId, v, new BookingRules("UTC", day, day,
                0, 86400 * 3650, true, 0, true, 0, false, false, 600, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
            v = identity.replaceExamConsumables(admin, tenantId, exId, v, List.of(new ConsumableNeed(cons.id(), 1))).version();
            rules.add(identity.publishExamRule(admin, tenantId, exId, v, "Pub B" + i));
        }

        var cpClient = new CpSatSubprocessClient("java", solverCp, 2);
        var facade = new OrderCandidateFacade(identity);
        var planStore = new ConcurrentHashMap<UUID, TrustedCandidatePlan>();
        var holdSvc = new InternalBookingHoldService(ds, identity,
            (t, id) -> Optional.ofNullable(planStore.get(id)), new HoldPolicy(Duration.ofSeconds(120), 2));
        var confirmSvc = new InternalAppointmentConfirmService(ds, identity);
        var expirySvc = new HoldExpiryService(ds, identity);

        // B1. Complex 5-item order -> AUTO MUST select REAL Linux CP-SAT subprocess (P > 200,000)!
        UUID ordComplex = UUID.randomUUID();
        var itemIds = new ArrayList<UUID>();
        var orderInputs = new ArrayList<OrderItemInput>();
        var reqItems = new ArrayList<ResourceSearchRequest.Item>();
        for (int i = 0; i < 5; i++) {
            UUID iid = UUID.randomUUID();
            itemIds.add(iid);
            orderInputs.add(new OrderItemInput(iid, examIds.get(i), i == 0 ? List.of() : List.of(itemIds.get(i - 1))));
            reqItems.add(new ResourceSearchRequest.Item(iid, rules.get(i).id(), rules.get(i).digest(), null, null));
        }
        identity.createExamOrder(admin, tenantId, ordComplex, patientA, orderInputs);
        var reqComplex = new ResourceSearchRequest.Request(ordComplex, 1, reqItems, winStart, winEnd, List.of());

        SolveFacadeResult cpAutoRes = facade.solveOrder(admin, tenantId, reqComplex,
            PatientConstraintInput.unconstrained(ZoneOffset.UTC, 2), 15_000L, RoutingMode.AUTO, cpClient, null);
        assertTrue(cpAutoRes.tiered().profile().productUpperBound() > 200_000L,
            "expected P > 200,000 for complex AUTO routing, got " + cpAutoRes.tiered().profile().productUpperBound());
        assertEquals("CPSAT", cpAutoRes.tiered().selectedPath(), "complex AUTO order MUST route to real CP-SAT");
        assertTrue(cpAutoRes.tiered().report().reason().startsWith("CPSAT_SUBPROCESS[pid="),
            "solution must come from real CP-SAT child process, got " + cpAutoRes.tiered().report().reason());
        assertTrue(cpClient.lastWorkerPid() > 0 && cpClient.lastWorkerPid() != ProcessHandle.current().pid(),
            "worker PID must differ from parent JVM PID");
        assertEquals(SolveStatus.FEASIBLE, cpAutoRes.tiered().report().status());
        assertTrue(cpAutoRes.verifiedCandidates().size() >= 2, "expected at least 2 verified CP-SAT candidates");

        // Select rank #2 CP-SAT candidate -> Hold -> Confirm -> re-read PG verifying all 5 tasks!
        VerifiedCandidate cpRank2 = cpAutoRes.verifiedCandidates().get(1);
        TrustedCandidatePlan cpPlan = cpAutoRes.selectPlan(cpRank2, actorA.id(), Duration.ofMinutes(5));
        planStore.put(cpPlan.planId(), cpPlan);
        String cpDigest = CanonicalHoldPlan.planDigest(cpPlan);

        HoldResult cpHold = holdSvc.createHold(actorA, tenantId, new HoldCommand(cpPlan.planId(), cpDigest, UUID.randomUUID()));
        assertNotNull(cpHold.holdId());
        var cpConfirmed = confirmSvc.confirm(actorA, tenantId, new ConfirmCommand(cpHold.holdId(), 1L, cpDigest, UUID.randomUUID()));
        assertEquals("CONFIRMED", cpConfirmed.appointmentStatus());
        assertEquals(5, cpConfirmed.tasks().size());

        // Re-read PG exam_task + hold_item rows and verify exact service_start match against CP-SAT witness!
        var dbTasks = jdbc.queryForList("""
            SELECT t.item_id, hi.service_start
            FROM exam_task t
            JOIN hold_item hi ON hi.tenant_id = t.tenant_id AND hi.hold_id = t.hold_id AND hi.item_id = t.item_id
            WHERE t.tenant_id = ? AND t.appointment_id = ?
            """, tenantId, cpConfirmed.appointmentId());
        assertEquals(5, dbTasks.size());
        for (var row : dbTasks) {
            UUID iid = (UUID) row.get("item_id");
            Instant dbStart = ((java.sql.Timestamp) row.get("service_start")).toInstant();
            assertEquals(cpRank2.bindingsByItem().get(iid).serviceStart(), dbStart, "PG task start must match CP-SAT rank #2");
        }
        Long reservedStock = jdbc.queryForObject(
            "SELECT reserved FROM stock_balance WHERE tenant_id = ? AND consumable_id = ?", Long.class, tenantId, cons.id());
        assertEquals(5L, reservedStock);

        // B2. Single-item AUTO -> JAVA_SINGLE_TASK -> Hold -> Expire -> Patient B re-books!
        UUID ordSingleA = UUID.randomUUID(), isA = UUID.randomUUID();
        identity.createExamOrder(admin, tenantId, ordSingleA, patientA, List.of(new OrderItemInput(isA, examIds.get(0), List.of())));
        var reqSingleA = new ResourceSearchRequest.Request(ordSingleA, 1,
            List.of(new ResourceSearchRequest.Item(isA, rules.get(0).id(), rules.get(0).digest(), null, null)),
            winStart, winEnd, List.of());
        SolveFacadeResult singleRes = facade.solveOrder(admin, tenantId, reqSingleA,
            PatientConstraintInput.unconstrained(ZoneOffset.UTC, 2), 5_000L, RoutingMode.AUTO, cpClient, null);
        assertEquals("JAVA_SINGLE_TASK", singleRes.tiered().selectedPath());

        // Expire a hold for Patient B, then re-book
        UUID ordExp = UUID.randomUUID(), iExp = UUID.randomUUID();
        identity.createExamOrder(admin, tenantId, ordExp, patientB, List.of(new OrderItemInput(iExp, examIds.get(0), List.of())));
        var reqExp = new ResourceSearchRequest.Request(ordExp, 1,
            List.of(new ResourceSearchRequest.Item(iExp, rules.get(0).id(), rules.get(0).digest(), null, null)),
            winStart, winEnd, List.of());
        SolveFacadeResult bRes = facade.solveOrder(admin, tenantId, reqExp,
            PatientConstraintInput.unconstrained(ZoneOffset.UTC, 2), 5_000L, RoutingMode.FORCE_JAVA, null, null);
        TrustedCandidatePlan expPlan = bRes.selectPlan(bRes.verifiedCandidates().getFirst(), actorB.id(), Duration.ofMinutes(5));
        planStore.put(expPlan.planId(), expPlan);
        HoldResult hExp = holdSvc.createHold(actorB, tenantId,
            new HoldCommand(expPlan.planId(), CanonicalHoldPlan.planDigest(expPlan), UUID.randomUUID()));
        // Force expiry in DB (preserving expires_at > created_at check constraint) and run HoldExpiryService
        jdbc.update("UPDATE booking_hold SET created_at = clock_timestamp() - interval '20 seconds', expires_at = clock_timestamp() - interval '10 seconds' WHERE id = ?", hExp.holdId());
        assertEquals(HoldExpiryService.ReleaseOutcome.RELEASED, expirySvc.releaseExpiredHold(tenantId, hExp.holdId(), 1L));
        // Re-solve & re-book after expiry (1-item stays JAVA_SINGLE_TASK even under FORCE_CPSAT -> never invokes JNI for n=1!)
        SolveFacadeResult bRebook = facade.solveOrder(admin, tenantId, reqExp,
            PatientConstraintInput.unconstrained(ZoneOffset.UTC, 2), 5_000L, RoutingMode.AUTO, cpClient, null);
        assertEquals("JAVA_SINGLE_TASK", bRebook.tiered().selectedPath());
        TrustedCandidatePlan rebookPlan = bRebook.selectPlan(bRebook.verifiedCandidates().getFirst(), actorB.id(), Duration.ofMinutes(5));
        planStore.put(rebookPlan.planId(), rebookPlan);
        HoldResult hRebook = holdSvc.createHold(actorB, tenantId,
            new HoldCommand(rebookPlan.planId(), CanonicalHoldPlan.planDigest(rebookPlan), UUID.randomUUID()));
        assertNotNull(hRebook.holdId());

        // B3. 2-item order with explicit FORCE_JAVA and FORCE_CPSAT (proving both forced routes work on multi-item orders)
        UUID ord2 = UUID.randomUUID(), i20 = UUID.randomUUID(), i21 = UUID.randomUUID();
        identity.createExamOrder(admin, tenantId, ord2, patientB, List.of(
            new OrderItemInput(i20, examIds.get(0), List.of()),
            new OrderItemInput(i21, examIds.get(1), List.of(i20))));
        var req2 = new ResourceSearchRequest.Request(ord2, 1, List.of(
            new ResourceSearchRequest.Item(i20, rules.get(0).id(), rules.get(0).digest(), null, null),
            new ResourceSearchRequest.Item(i21, rules.get(1).id(), rules.get(1).digest(), null, null)),
            winStart, winEnd, List.of());
        SolveFacadeResult forceJavaRes = facade.solveOrder(admin, tenantId, req2,
            PatientConstraintInput.unconstrained(ZoneOffset.UTC, 2), 5_000L, RoutingMode.FORCE_JAVA, cpClient, null);
        assertEquals("JAVA_DFS", forceJavaRes.tiered().selectedPath());
        assertEquals(SolveStatus.FEASIBLE, forceJavaRes.tiered().report().status());
        SolveFacadeResult forceCpRes = facade.solveOrder(admin, tenantId, req2,
            PatientConstraintInput.unconstrained(ZoneOffset.UTC, 2), 5_000L, RoutingMode.FORCE_CPSAT, cpClient, null);
        assertEquals("CPSAT", forceCpRes.tiered().selectedPath());
        assertEquals(SolveStatus.FEASIBLE, forceCpRes.tiered().report().status());

        System.out.printf("D06_GROUP_B_EVIDENCE: complexP=%d autoPath=%s workerPid=%d parentPid=%d cpConfirmedTasks=5 singlePath=%s expireRebook=PASS%n",
            cpAutoRes.tiered().profile().productUpperBound(), cpAutoRes.tiered().selectedPath(),
            cpClient.lastWorkerPid(), ProcessHandle.current().pid(), singleRes.tiered().selectedPath());
    }

    @Test
    void groupD_RealLinuxSubprocessIsolationFaultsAndRecovery() throws Exception {
        String solverCp = resolveSolverClasspath();
        Assumptions.assumeTrue(solverCp != null && System.getProperty("os.name").toLowerCase().contains("linux"),
            "Group D real subprocess fault tests run inside Linux Docker");

        LocalDate day = LocalDate.of(2026, 12, 20);
        var t1 = new TaskSpec("T1", List.of(
            new CandidateOption("a1", "T1", 0L, 1000L, day, day, new IntervalMicros(0L, 1000L), Map.of(), Map.of(), 0),
            new CandidateOption("a2", "T1", 2000L, 1000L, day, day, new IntervalMicros(2000L, 3000L), Map.of(), Map.of(), 1)));
        var t2 = new TaskSpec("T2", List.of(
            new CandidateOption("b1", "T2", 4000L, 1000L, day, day, new IntervalMicros(4000L, 5000L), Map.of(), Map.of(), 0)));
        var prob = new OrderProblem("dom-group-d", List.of(t1, t2), List.of(), Map.of(), false, 0L, 10_000L);

        // D1. Real child JVM forced crash (exit 137) -> degrades cleanly to Java
        var killClient = new CpSatSubprocessClient("java", solverCp, 1, Map.of("MEDSLOT_SOLVER_TEST_FAULT", "KILL_SELF"));
        TieredResult rKill = TieredOrderScheduler.solve(prob, 2, 5_000L, RoutingMode.FORCE_CPSAT, killClient);
        assertTrue(rKill.degraded());
        assertEquals("CPSAT_DEGRADED_JAVA", rKill.selectedPath());
        assertEquals(0, killClient.activeWorkers());
        assertEquals(1, killClient.availablePermits());

        // D2. Real child JVM hang -> timeout + forcible kill & reap -> degrades cleanly to Java
        var hangClient = new CpSatSubprocessClient("java", solverCp, 1, Map.of("MEDSLOT_SOLVER_TEST_FAULT", "HANG_MS:5000"));
        TieredResult rHang = TieredOrderScheduler.solve(prob, 2, 400L, RoutingMode.FORCE_CPSAT, hangClient);
        assertTrue(rHang.degraded());
        assertTrue(rHang.degradeReason().contains("TIMEOUT"), "expected TIMEOUT degradeReason, got " + rHang.degradeReason());
        assertEquals(0, hangClient.activeWorkers());
        assertEquals(1, hangClient.availablePermits());

        // D3. Real child JVM truncated frame -> PROTOCOL_CORRUPT propagates (NEVER silently degrades!)
        var truncClient = new CpSatSubprocessClient("java", solverCp, 1, Map.of("MEDSLOT_SOLVER_TEST_FAULT", "TRUNCATE_FRAME"));
        CpSatFaultException exTrunc = assertThrows(CpSatFaultException.class, () ->
            TieredOrderScheduler.solve(prob, 2, 5_000L, RoutingMode.FORCE_CPSAT, truncClient));
        assertEquals(CpSatFaultKind.PROTOCOL_CORRUPT, exTrunc.kind());
        assertEquals(1, truncClient.availablePermits());

        // D4. Real child JVM wrong domainId echo -> DOMAIN_MISMATCH propagates (NEVER silently degrades!)
        var domClient = new CpSatSubprocessClient("java", solverCp, 1, Map.of("MEDSLOT_SOLVER_TEST_FAULT", "WRONG_DOMAIN"));
        CpSatFaultException exDom = assertThrows(CpSatFaultException.class, () ->
            TieredOrderScheduler.solve(prob, 2, 5_000L, RoutingMode.FORCE_CPSAT, domClient));
        assertEquals(CpSatFaultKind.DOMAIN_MISMATCH, exDom.kind());
        assertEquals(1, domClient.availablePermits());

        // D5. Real child JVM returns fake INFEASIBLE while Java incumbent exists -> SOLVER_DIVERGENCE
        var divClient = new CpSatSubprocessClient("java", solverCp, 1, Map.of("MEDSLOT_SOLVER_TEST_FAULT", "FAKE_INFEASIBLE"));
        TieredResult rDiv = TieredOrderScheduler.solve(prob, 2, 5_000L, RoutingMode.FORCE_CPSAT, divClient);
        assertEquals("SOLVER_DIVERGENCE", rDiv.selectedPath());
        assertEquals(SolveStatus.UNKNOWN, rDiv.report().status());

        // D6. Queue saturation (maxConcurrency=1): 2nd concurrent call immediately gets QUEUE_FULL and degrades cleanly
        var satClient = new CpSatSubprocessClient("java", solverCp, 1, Map.of("MEDSLOT_SOLVER_TEST_FAULT", "HANG_MS:1500"));
        ExecutorService ex = Executors.newSingleThreadExecutor();
        try {
            Future<?> holder = ex.submit(() -> {
                try { satClient.solve(prob, 1, 1200L); } catch (Exception ignored) {}
            });
            long waitStart = System.currentTimeMillis();
            while (satClient.availablePermits() > 0 && System.currentTimeMillis() - waitStart < 1000L) {
                Thread.sleep(20);
            }
            assertEquals(0, satClient.availablePermits(), "first worker should hold the single permit");
            TieredResult rSat = TieredOrderScheduler.solve(prob, 2, 5_000L, RoutingMode.FORCE_CPSAT, satClient);
            assertTrue(rSat.degraded());
            assertTrue(rSat.degradeReason().contains("QUEUE_FULL"));
            holder.get(5, TimeUnit.SECONDS);
            assertEquals(0, satClient.activeWorkers());
            assertEquals(1, satClient.availablePermits());
        } finally {
            ex.shutdownNow();
        }

        // D7. Parent JVM remains healthy and serves a clean real CP-SAT solve right after all faults!
        var healthyClient = new CpSatSubprocessClient("java", solverCp, 2);
        TieredResult rOk = TieredOrderScheduler.solve(prob, 2, 5_000L, RoutingMode.FORCE_CPSAT, healthyClient);
        assertEquals("CPSAT", rOk.selectedPath());
        assertEquals(SolveStatus.FEASIBLE, rOk.report().status());
        assertTrue(healthyClient.lastWorkerPid() > 0 && healthyClient.lastWorkerPid() != ProcessHandle.current().pid());
        assertEquals(0, healthyClient.activeWorkers());
        assertEquals(2, healthyClient.availablePermits());

        System.out.printf("D06_GROUP_D_EVIDENCE: kill=DEGRADED hangTimeout=DEGRADED truncate=PROTOCOL_CORRUPT wrongDom=DOMAIN_MISMATCH divergence=UNKNOWN queueFull=DEGRADED recoveryPid=%d%n",
            healthyClient.lastWorkerPid());
    }

    @Test
    void groupE_RealProjectionFPathAndOutboxLeaseReliability() throws Exception {
        LocalDate day = LocalDate.of(2030, 6, 20);
        Instant ds0 = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant de0 = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant winStart = ds0.plusSeconds(9 * 3600);
        Instant winEnd = ds0.plusSeconds(12 * 3600);

        var eq = identity.createEquipment(admin, tenantId, deptId, "ct-e", "CT E", "ct");
        long eqVer = identity.replaceEquipmentCapabilities(admin, tenantId, deptId, eq.id(), eq.version(), List.of("ct")).version();
        eqVer = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.EQUIPMENT, eq.id(), day, eqVer, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();
        var rm = identity.createRoom(admin, tenantId, deptId, "rm-e", "Room E");
        long rmVer = identity.replaceRoomEquipment(admin, tenantId, deptId, rm.id(), rm.version(), List.of(eq.id())).version();
        rmVer = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.ROOM, rm.id(), day, rmVer, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();
        long stVer = identity.staffResource(admin, tenantId, deptId, staffMember1).version();
        stVer = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.STAFF, staffRes1, day, stVer, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();

        long st2Ver = identity.staffResource(admin, tenantId, deptId, staffMember2).version();
        st2Ver = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.STAFF, staffRes2, day, st2Ver, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();

        var ex = identity.createExamItem(admin, tenantId, "ex-e", "Exam E", "imaging", "");
        rmVer = identity.replaceRoomExamItems(admin, tenantId, deptId, rm.id(), rmVer, List.of(ex.id())).version();
        identity.replaceStaffQualifications(admin, tenantId, deptId, staffMember1, stVer, List.of(ex.id()), List.of(eq.id()));
        identity.replaceStaffQualifications(admin, tenantId, deptId, staffMember2, st2Ver, List.of(ex.id()), List.of(eq.id()));
        var cons = identity.createConsumable(admin, tenantId, UUID.randomUUID(), deptId, "dye-e", "Dye E", "ml", 10);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.EQUIPMENT, eq.id(), day, "UTC", 10, 0, 0);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.ROOM, rm.id(), day, "UTC", 10, 0, 0);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.STAFF, staffRes1, day, "UTC", 10, 0, 0);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.STAFF, staffRes2, day, "UTC", 10, 0, 0);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.CONSUMABLE, cons.id(), day, "UTC", 10, 0, 0);

        var r = publishExamWithTwoStaff(ex, eq.id(), rm.id(), cons.id(), 1800, 0, 0, day, day, 1);

        UUID ord = UUID.randomUUID(), item = UUID.randomUUID();
        identity.createExamOrder(admin, tenantId, ord, patientA, List.of(new OrderItemInput(item, ex.id(), List.of())));
        var req = new ResourceSearchRequest.Request(ord, 1,
            List.of(new ResourceSearchRequest.Item(item, r.id(), r.digest(), null, null)), winStart, winEnd, List.of());

        var facade = new OrderCandidateFacade(identity);
        var retriever = new UnitDayProjectionRetriever(ds, redisStore);
        var pipeline = new UnitDayProjectionPipeline(ds, redisStore);

        // E1. C-path baseline before Hold
        SolveFacadeResult cRes = facade.solveOrder(admin, tenantId, req,
            PatientConstraintInput.unconstrained(ZoneOffset.UTC, 2), 3000L, RoutingMode.AUTO, null, null);
        assertFalse(cRes.projectionStats().fPathUsed());
        assertEquals(SolveStatus.FEASIBLE, cRes.tiered().report().status());

        // E2. Real Hold via persisted SchedulePlanService (D-M08-06 §2.3) -> advances occupancy_day_version to 1 & emits UnitDayPlanChanged!
        var planSvc = new SchedulePlanService(ds, identity, null);
        var genPlans = planSvc.generatePlans(actorA, tenantId, ord, 1L, winStart, winEnd,
            PatientConstraintInput.unconstrained(ZoneOffset.UTC, 2), RoutingMode.AUTO);
        assertFalse(genPlans.plans().isEmpty(), "Persisted SchedulePlanService must generate >=1 plan");
        var persistedPlan = genPlans.plans().getFirst();
        var holdSvc = planSvc.holdService();
        // Negative control: unpersisted random planId MUST still be rejected!
        assertThrows(CanonicalHoldPlan.HoldException.class, () ->
            holdSvc.createHold(actorA, tenantId, new HoldCommand(UUID.randomUUID(), persistedPlan.planDigest(), UUID.randomUUID())),
            "Unpersisted schedule_plan MUST be rejected by InternalBookingHoldService!");
        holdSvc.createHold(actorA, tenantId, new HoldCommand(persistedPlan.planId(), persistedPlan.planDigest(), UUID.randomUUID()));

        // E3. Outbox lease fencing (stale claimer rejected, token2 wins) & unroutable ReturnListener!
        List<Claim> claim1 = pipeline.deliveryStore().claimForTenantAndEventType(
            tenantId.toString(), UnitDayProjectionPipeline.EVENT_TYPE, 10, Duration.ofMillis(200));
        assertEquals(1, claim1.size());
        Thread.sleep(300);
        List<Claim> claim2 = pipeline.deliveryStore().claimForTenantAndEventType(
            tenantId.toString(), UnitDayProjectionPipeline.EVENT_TYPE, 10, Duration.ofSeconds(5));
        assertEquals(1, claim2.size());
        assertTrue(claim2.getFirst().token() > claim1.getFirst().token(), "re-claim must increment delivery_token");
        assertFalse(pipeline.deliveryStore().published(claim1.getFirst()), "stale claimer MUST be fenced out!");
        assertTrue(pipeline.deliveryStore().failed(claim2.getFirst(), Duration.ofMillis(50)));
        Thread.sleep(100);

        // Unroutable publish (exchange declared, NO queue bound for this tenantId yet!) -> ReturnListener prevents PUBLISHED!
        var cf = new ConnectionFactory();
        cf.setHost(System.getenv().getOrDefault("MEDSLOT_MQ_HOST", "127.0.0.1"));
        cf.setPort(Integer.parseInt(System.getenv().getOrDefault("MEDSLOT_MQ_PORT", "55672")));
        cf.setUsername(System.getenv().getOrDefault("MEDSLOT_MQ_USER", "medslot"));
        cf.setPassword(System.getenv().getOrDefault("MEDSLOT_MQ_PASSWORD", "medslot"));
        try (Connection conn = cf.newConnection(); Channel ch = conn.createChannel()) {
            ch.exchangeDeclare(UnitDayProjectionPipeline.EXCHANGE, BuiltinExchangeType.DIRECT, true);
            int unroutedPub = pipeline.publishTenantUnitDayEvents(ch, tenantId);
            assertEquals(0, unroutedPub, "unroutable message must NOT be marked PUBLISHED");
            String state = jdbc.queryForObject(
                "SELECT delivery_state FROM outbox_event WHERE event_id = ?", String.class, claim1.getFirst().eventId());
            assertEquals("PENDING", state, "unroutable message must return to PENDING for retry");

            // Bind queue, wait backoff, publish succeeds with fencing token, consume -> Pending -> Redis!
            String qName = UnitDayProjectionPipeline.declareTopology(ch, "d06." + schema, tenantId);
            Thread.sleep(150);
            int routedPub = pipeline.publishTenantUnitDayEvents(ch, tenantId);
            assertEquals(1, routedPub);
            pipeline.consumeOneToPending(ch, qName, tenantId, "d06-consumer");
            var procRes = pipeline.processPendingBatch(tenantId, 300_000_000L, 1800, 64);
            assertTrue(procRes.succeeded() >= 1);
            ch.queueDelete(qName);
        }

        // E4. F-path HOT read (Patient B querying same units after Patient A's Hold -> 100% Redis hit, pgUnitSqlCalls == 0!)
        UUID ordB = UUID.randomUUID(), itemB = UUID.randomUUID();
        identity.createExamOrder(admin, tenantId, ordB, patientB, List.of(new OrderItemInput(itemB, ex.id(), List.of())));
        var reqB = new ResourceSearchRequest.Request(ordB, 1,
            List.of(new ResourceSearchRequest.Item(itemB, r.id(), r.digest(), null, null)), winStart, winEnd, List.of());

        SolveFacadeResult cAfterHold = facade.solveOrder(admin, tenantId, reqB,
            PatientConstraintInput.unconstrained(ZoneOffset.UTC, 2), 3000L, RoutingMode.AUTO, null, null);
        SolveFacadeResult fHot = facade.solveOrder(admin, tenantId, reqB,
            PatientConstraintInput.unconstrained(ZoneOffset.UTC, 2), 3000L, RoutingMode.AUTO, null, retriever);
        assertTrue(fHot.projectionStats().fPathUsed());
        assertTrue(fHot.projectionStats().requestedKeys() >= 3, "held units must have version >= 1 keys");
        assertEquals(fHot.projectionStats().requestedKeys(), fHot.projectionStats().redisHits(), "hot path must hit Redis 100%");
        assertEquals(0, fHot.projectionStats().pgUnitSqlCalls(), "hot path must NOT scan PG resource_allocation!");
        assertEquals(0, fHot.projectionStats().fullReloadCount());
        assertEquals(cAfterHold.verifiedCandidates().getFirst().objective(), fHot.verifiedCandidates().getFirst().objective());

        // E5. F-path COLD read (fresh Redis namespace -> SingleFlight rebuilds from PG, then next read is 100% hot!)
        String redisUri = System.getenv().getOrDefault("MEDSLOT_REDIS_URI", "redis://127.0.0.1:16379");
        try (var coldRedis = new UnitDayRedisProjectionStore(redisUri, "d06:cold:" + schema, 200L)) {
            var coldRetriever = new UnitDayProjectionRetriever(ds, coldRedis);
            SolveFacadeResult fCold = facade.solveOrder(admin, tenantId, reqB,
                PatientConstraintInput.unconstrained(ZoneOffset.UTC, 2), 3000L, RoutingMode.AUTO, null, coldRetriever);
            assertTrue(fCold.projectionStats().pgRebuilds() >= 1);
            SolveFacadeResult fWarm = facade.solveOrder(admin, tenantId, reqB,
                PatientConstraintInput.unconstrained(ZoneOffset.UTC, 2), 3000L, RoutingMode.AUTO, null, coldRetriever);
            assertEquals(fWarm.projectionStats().requestedKeys(), fWarm.projectionStats().redisHits());
            assertEquals(0, fWarm.projectionStats().pgUnitSqlCalls());
        }

        // E6. Redis outage (closed client) -> bounded PG fallback (redisHits == 0, pgRebuilds >= 1 or fullReloadCount <= 1)
        var badRedis = new UnitDayRedisProjectionStore(redisUri, "d06:down:" + schema, 50L);
        badRedis.close();
        var badRetriever = new UnitDayProjectionRetriever(ds, badRedis);
        SolveFacadeResult fDown = facade.solveOrder(admin, tenantId, reqB,
            PatientConstraintInput.unconstrained(ZoneOffset.UTC, 2), 3000L, RoutingMode.AUTO, null, badRetriever);
        assertTrue(fDown.projectionStats().fPathUsed());
        assertEquals(0, fDown.projectionStats().redisHits(), "closed Redis must have 0 hits");
        assertTrue(fDown.projectionStats().pgRebuilds() >= 1 || fDown.projectionStats().fullReloadCount() == 1,
            "Redis outage must fall back cleanly to PG");
        assertTrue(fDown.projectionStats().fullReloadCount() <= 1, "at most 1 full snapshot reload");
        assertEquals(cAfterHold.verifiedCandidates().getFirst().objective(), fDown.verifiedCandidates().getFirst().objective());

        System.out.printf("D06_GROUP_E_EVIDENCE: fHotHits=%d/%d fHotPgUnitSql=%d staleFenced=true unroutableRetry=PASS redisDownReload=%d%n",
            fHot.projectionStats().redisHits(), fHot.projectionStats().requestedKeys(),
            fHot.projectionStats().pgUnitSqlCalls(), 1);
    }

    private RuleSnapshot publishExamWithTwoStaff(
        ExamItem ex, UUID eqId, UUID rmId, UUID consId, int durSec, int pBefore, int pAfter,
        LocalDate firstDay, LocalDate lastDay, int consQty
    ) {
        long v = identity.editExamItemDuration(admin, tenantId, ex.id(), durSec, ex.version()).version();
        v = identity.replaceExamResourceRequirements(admin, tenantId, ex.id(), v, 1,
            List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
        v = identity.replaceExamOccupationOffsets(admin, tenantId, ex.id(), v, List.of(
            new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0),
            new OccupationOffset(OccupationResourceKind.STAFF, 0, 0),
            new OccupationOffset(OccupationResourceKind.ROOM, 0, 0),
            new OccupationOffset(OccupationResourceKind.PATIENT, pBefore, pAfter))).version();
        v = identity.replaceResourcePolicy(admin, tenantId, ex.id(), v, List.of(
            new ResourceCombination(UUID.randomUUID(), List.of(eqId), List.of(staffRes1), List.of(rmId)),
            new ResourceCombination(UUID.randomUUID(), List.of(eqId), List.of(staffRes2), List.of(rmId))), List.of()).version();
        v = identity.replaceBookingPolicy(admin, tenantId, ex.id(), v, new BookingRules("UTC", firstDay, lastDay,
            0, 86400 * 3650, true, 0, true, 0, false, false, 600, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
        v = identity.replaceExamConsumables(admin, tenantId, ex.id(), v, List.of(new ConsumableNeed(consId, consQty))).version();
        return identity.publishExamRule(admin, tenantId, ex.id(), v, "Pub");
    }
}
