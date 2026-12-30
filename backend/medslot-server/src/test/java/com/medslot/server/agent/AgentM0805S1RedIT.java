package com.medslot.server.agent;

import com.medslot.domain.agent.AgentChangeAuthStateMachine.ChangeStage;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.agent.AgentChangeExecutionService;
import com.medslot.infrastructure.agent.AgentChangeExecutionService.ChangeGrantChallenge;
import com.medslot.infrastructure.agent.AgentChangeExecutionService.PreparedChangeResult;
import com.medslot.infrastructure.agent.ReadOnlyNegotiationService;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService.RuntimeExceptionEx;
import com.medslot.infrastructure.availability.AvailabilitySnapshotReader;
import com.medslot.infrastructure.availability.OrderCandidateFacade;
import com.medslot.infrastructure.availability.OrderCandidateFacade.PatientConstraintInput;
import com.medslot.infrastructure.booking.AppointmentChangeService;
import com.medslot.infrastructure.booking.AppointmentChangeService.ChangePlanCandidateView;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.HoldCommand;
import com.medslot.infrastructure.booking.InternalAppointmentConfirmService.ConfirmCommand;
import com.medslot.infrastructure.booking.SchedulePlanService;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D-M08-05 r1 §1 Fail-First Red -> Green verification for D-M08-04 r3 review findings
 * and RecoverableAgentRuntimeService session/receipt/run_kind isolation.
 */
@Tag("postgres-it")
class AgentM0805S1RedIT {

    private static final String SCHEMA = "d0805_s1_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private static final String PASS = "Synthetic-Pass-0805!";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private static javax.sql.DataSource ds;
    private static JdbcTemplate db;
    private static IdentityService identity;
    private static SchedulePlanService planService;
    private static AppointmentChangeService changeService;
    private static AgentChangeExecutionService agentChange;
    private static RecoverableAgentRuntimeService roRuntime;

    @BeforeAll
    static void init() {
        var raw = DatabaseMigrations.environmentDataSource();
        DatabaseMigrations.configure(raw, SCHEMA).migrate();
        raw.setCurrentSchema(SCHEMA + ",public");
        ds = raw;
        db = new JdbcTemplate(ds);
        identity = new IdentityService(ds);
        var outbox = new TransactionalOutbox(ds);
        planService = new SchedulePlanService(ds, identity, null);
        changeService = new AppointmentChangeService(ds, identity, null, 2_000L);
        agentChange = new AgentChangeExecutionService(ds, identity, changeService);
        var roNeg = new ReadOnlyNegotiationService(identity);
        roRuntime = new RecoverableAgentRuntimeService(ds, identity, roNeg, outbox);
    }

    @AfterAll
    static void tearDown() {
        if (db != null) db.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }

    private record Env(
        UUID tid, String tk, Actor admin, Actor patA, UUID patAId,
        Actor patB, UUID patBId, UUID eq1Id, UUID eq2Id, UUID exA, UUID exB
    ) {}

    private record BookedAppt(UUID orderId, UUID appointmentId, List<UUID> taskIds) {}

    private Env setupEnv(String tag) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "d0805s1-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "S1 " + tag, "admin", PASS).id();
        Actor admin = identity.authenticate(identity.login(tk, "admin", PASS).token());
        UUID dept = identity.createDepartment(admin, tid, "rad", "Radiology").id();

        UUID stM1 = identity.createStaff(admin, tid, dept, "st1", "王技师").id();
        UUID stR1 = identity.createStaffResource(admin, tid, dept, stM1, StaffResourceKind.TECHNICIAN).id();
        var eq1 = identity.createEquipment(admin, tid, dept, "ct1", "甲设备", "ct");
        long eq1V = identity.replaceEquipmentCapabilities(admin, tid, dept, eq1.id(), eq1.version(), List.of("ct")).version();
        var eq2 = identity.createEquipment(admin, tid, dept, "ct2", "乙设备", "ct");
        long eq2V = identity.replaceEquipmentCapabilities(admin, tid, dept, eq2.id(), eq2.version(), List.of("ct")).version();
        var rm1 = identity.createRoom(admin, tid, dept, "rm1", "检查室1");
        long rm1V = identity.replaceRoomEquipment(admin, tid, dept, rm1.id(), rm1.version(), List.of(eq1.id(), eq2.id())).version();
        UUID consId = UUID.randomUUID();
        identity.createConsumable(admin, tid, consId, dept, "dye", "造影剂", "ml", 500);

        for (int off = -1; off <= 4; off++) {
            LocalDate d = today.plusDays(off);
            Instant dsI = ZonedDateTime.of(d, LocalTime.of(8, 0), SHANGHAI).toInstant();
            Instant deI = ZonedDateTime.of(d, LocalTime.of(18, 0), SHANGHAI).toInstant();
            // dayAfter (off == 2): ONLY eq2 has shifts; eq1 has NO shift so any candidate on dayAfter MUST NOT use eq1!
            if (off != 2) {
                eq1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq1.id(), d, eq1V, "Asia/Shanghai", List.of(new CalendarWindow(dsI, deI)), List.of()).version();
                identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq1.id(), d, "Asia/Shanghai", 200, 0, 0);
            }
            eq2V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq2.id(), d, eq2V, "Asia/Shanghai", List.of(new CalendarWindow(dsI, deI)), List.of()).version();
            rm1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm1.id(), d, rm1V, "Asia/Shanghai", List.of(new CalendarWindow(dsI, deI)), List.of()).version();
            long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR1, d, sv1, "Asia/Shanghai", List.of(new CalendarWindow(dsI, deI)), List.of());
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq2.id(), d, "Asia/Shanghai", 200, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rm1.id(), d, "Asia/Shanghai", 200, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stR1, d, "Asia/Shanghai", 200, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.CONSUMABLE, consId, d, "Asia/Shanghai", 200, 0, 0);
        }

        ExamItem exA = identity.createExamItem(admin, tid, "exa", "胸部CT", "imaging", "");
        ExamItem exB = identity.createExamItem(admin, tid, "exb", "腹部CT", "imaging", "");
        identity.replaceRoomExamItems(admin, tid, dept, rm1.id(), rm1V, List.of(exA.id(), exB.id()));
        long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
        identity.replaceStaffQualifications(admin, tid, dept, stM1, sv1, List.of(exA.id(), exB.id()), List.of(eq1.id(), eq2.id()));

        for (ExamItem ex : List.of(exA, exB)) {
            long v = identity.editExamItemDuration(admin, tid, ex.id(), 600, ex.version()).version();
            v = identity.replaceExamResourceRequirements(admin, tid, ex.id(), v, 1, List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
            v = identity.replaceExamConsumables(admin, tid, ex.id(), v, List.of(new ConsumableNeed(consId, 1))).version();
            v = identity.replaceExamOccupationOffsets(admin, tid, ex.id(), v, List.of(
                new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.STAFF, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.ROOM, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0, 0))).version();
            v = identity.replaceResourcePolicy(admin, tid, ex.id(), v, List.of(
                new ResourceCombination(UUID.randomUUID(), List.of(eq1.id()), List.of(stR1), List.of(rm1.id())),
                new ResourceCombination(UUID.randomUUID(), List.of(eq2.id()), List.of(stR1), List.of(rm1.id()))), List.of()).version();
            v = identity.replaceBookingPolicy(admin, tid, ex.id(), v,
                new BookingRules("Asia/Shanghai", today.minusDays(1), today.plusDays(30), 0, 86400 * 3650,
                    true, 0, true, 0, true, true, 120, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
            if (ex.id().equals(exB.id())) {
                v = identity.replaceExamDependencies(admin, tid, ex.id(), v, List.of(new ExamPrerequisite(exA.id(), 300))).version();
            }
            identity.publishExamRule(admin, tid, ex.id(), v, "pub " + ex.code());
        }

        String paUser = "pa-" + tag;
        UUID patAId = identity.createPatient(admin, tid, paUser, "患者甲").id();
        identity.createPatientAccount(admin, tid, patAId, paUser, PASS);
        Actor patA = identity.authenticate(identity.login(tk, paUser, PASS).token());

        String pbUser = "pb-" + tag;
        UUID patBId = identity.createPatient(admin, tid, pbUser, "患者乙").id();
        identity.createPatientAccount(admin, tid, patBId, pbUser, PASS);
        Actor patB = identity.authenticate(identity.login(tk, pbUser, PASS).token());

        return new Env(tid, tk, admin, patA, patAId, patB, patBId, eq1.id(), eq2.id(), exA.id(), exB.id());
    }

    private UUID createTwoItemOrder(Env env, UUID patId) {
        UUID ordId = UUID.randomUUID();
        UUID itemA = UUID.randomUUID(), itemB = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordId, patId, List.of(
            new OrderItemInput(itemA, env.exA(), List.of()),
            new OrderItemInput(itemB, env.exB(), List.of(itemA))));
        return ordId;
    }

    private BookedAppt bookTwoItemAppt(Env env, Actor pat, UUID patId) {
        // Book initial appointment on day +3 afternoon so tomorrow morning/afternoon is 100% free for Step 1 & Step 2!
        LocalDate initDay = LocalDate.now(SHANGHAI).plusDays(3);
        Instant winS = ZonedDateTime.of(initDay, LocalTime.of(13, 0), SHANGHAI).toInstant();
        Instant winE = ZonedDateTime.of(initDay, LocalTime.of(18, 0), SHANGHAI).toInstant();
        UUID ordId = createTwoItemOrder(env, patId);
        var pci = new PatientConstraintInput(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
            null, false, true, SHANGHAI, 5, List.of());
        var gen = planService.generatePlans(pat, env.tid(), ordId, 1L, winS, winE, pci, RoutingMode.FORCE_JAVA);
        var p1 = gen.plans().getFirst();
        var hr = planService.holdService().createHold(pat, env.tid(), new HoldCommand(p1.planId(), p1.planDigest(), UUID.randomUUID()));
        var cr = planService.confirmService().confirm(pat, env.tid(), new ConfirmCommand(hr.holdId(), 1L, p1.planDigest(), UUID.randomUUID()));
        List<UUID> tasks = db.query("""
            SELECT et.id FROM exam_task et
            JOIN hold_item hi ON hi.tenant_id = et.tenant_id AND hi.hold_id = et.hold_id AND hi.item_id = et.item_id
            WHERE et.tenant_id = ? AND et.appointment_id = ?
            ORDER BY hi.service_start ASC
            """, (rs, n) -> rs.getObject(1, UUID.class), env.tid(), cr.appointmentId());
        return new BookedAppt(ordId, cr.appointmentId(), tasks);
    }

    @Test
    void s1_1_multiStepPartialRescheduleMustInheritPriorItemConstraintsAndBlockUnrecoverableHistory() {
        Env env = setupEnv("hist");
        BookedAppt appt = bookTwoItemAppt(env, env.patA(), env.patAId());
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant winS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant winE = ZonedDateTime.of(tomorrow.plusDays(2), LocalTime.of(18, 0), SHANGHAI).toInstant();
        Instant exp = Instant.now().plusSeconds(300);

        // Step 1: Reschedule task[0] (item A) ONLY with "只能用甲设备" -> commits result_version=2
        PreparedChangeResult p1 = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
            "hist-step1", "改到明天上午，只能用甲设备", List.of(appt.taskIds().get(0)), winS, winE, null, RoutingMode.FORCE_JAVA);
        assertEquals(ChangeStage.PREVIEW_READY, p1.stage());
        ChangePlanCandidateView pl1 = p1.plans().getFirst();
        ChangeGrantChallenge ch1 = agentChange.renderChangeChallenge(env.patA(), env.tid(), p1.executionRunId(), pl1.planId(), "act1", exp);
        agentChange.authorizeChange(env.patA(), env.tid(), p1.executionRunId(), "auth1", "act1",
            pl1.planId(), ch1.grantDigestG(), ch1.viewDigestV(), ch1.expiresAt(), exp);
        var res1 = agentChange.claimAndExecuteChangeStep(env.patA(), env.tid(), p1.executionRunId(), "w1", Duration.ofSeconds(15), p -> {});
        assertEquals(ChangeStage.CHANGE_APPLIED, res1.stage());
        assertEquals(2L, res1.resultVersion());

        // Step 2: Reschedule task[1] (item B) ONLY without mentioning equipment -> commits result_version=3
        PreparedChangeResult p2 = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
            "hist-step2", "改到明天下午", List.of(appt.taskIds().get(1)), winS, winE, null, RoutingMode.FORCE_JAVA);
        assertEquals(ChangeStage.PREVIEW_READY, p2.stage());
        ChangePlanCandidateView pl2 = p2.plans().getFirst();
        ChangeGrantChallenge ch2 = agentChange.renderChangeChallenge(env.patA(), env.tid(), p2.executionRunId(), pl2.planId(), "act2", exp);
        agentChange.authorizeChange(env.patA(), env.tid(), p2.executionRunId(), "auth2", "act2",
            pl2.planId(), ch2.grantDigestG(), ch2.viewDigestV(), ch2.expiresAt(), exp);
        var res2 = agentChange.claimAndExecuteChangeStep(env.patA(), env.tid(), p2.executionRunId(), "w2", Duration.ofSeconds(15), p -> {});
        assertEquals(ChangeStage.CHANGE_APPLIED, res2.stage());
        assertEquals(3L, res2.resultVersion());

        // Step 3: Reschedule BOTH tasks to dayAfter (where ONLY eq2 is available, eq1 has NO shift!).
        // Because item A inherited hard eq1 from result_version=2, there MUST be ZERO feasible candidates on dayAfter!
        AgentChangeExecutionService.ChangeAgentException p3Ex = assertThrows(
            AgentChangeExecutionService.ChangeAgentException.class, () ->
            agentChange.startAndPreviewChange(
                env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
                "hist-step3", "改到后天下午", appt.taskIds(), winS, winE, null, RoutingMode.FORCE_JAVA));
        assertTrue(Objects.toString(p3Ex.getMessage(), "").contains("INFEASIBLE"),
            "Item A MUST inherit eq1 from result_version=2 even after step 2 only touched item B; got: " + p3Ex.getMessage());

        // Step 4: Insert a legacy unrecoverable APPLIED RESCHEDULE row (without mutating existing immutable rows)
        // -> MUST return NEEDS_CLARIFICATION (HISTORICAL_CONSTRAINTS_UNRECOVERABLE), NEVER silently fall back!
        UUID holdId = db.queryForObject("SELECT hold_id FROM appointment WHERE tenant_id=? AND id=?", UUID.class, env.tid(), appt.appointmentId());
        db.update("""
            INSERT INTO appointment_change(
                tenant_id, id, principal_id, patient_id, appointment_id, hold_id, action,
                group_id, rank, expected_version, old_snapshot, new_snapshot, constraints,
                affected_task_ids, reason, plan_digest, expires_at, state, applied_at, result_version, purpose)
            VALUES (?,?,?,?,?,?,'RESCHEDULE',?,1,3,'{}'::jsonb,'{}'::jsonb,'{"requiredEquipmentCount":1}'::jsonb,
                '[]'::jsonb,'LEGACY_TEST',?,clock_timestamp()+interval '1 hour','APPLIED',clock_timestamp(),4,'BOOKING')
            """, env.tid(), UUID.randomUUID(), env.patA().id(), env.patAId(), appt.appointmentId(), holdId,
            UUID.randomUUID(), "a".repeat(64));
        PreparedChangeResult p4 = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
            "hist-step4-corrupt", "改到明天下午", appt.taskIds(), winS, winE, null, RoutingMode.FORCE_JAVA);
        assertEquals(ChangeStage.NEEDS_CLARIFICATION, p4.stage(),
            "Unrecoverable historical constraints MUST block with NEEDS_CLARIFICATION!");
        assertTrue(Objects.toString(p4.clarificationMessage(), "").contains("HISTORICAL_CONSTRAINTS_UNRECOVERABLE"),
            "Expected HISTORICAL_CONSTRAINTS_UNRECOVERABLE, got: " + p4.clarificationMessage());
    }

    @Test
    void s1_2_multipleActiveChangeRunsInSameSessionStopRunMustClarify() {
        Env env = setupEnv("multistop");
        BookedAppt appt = bookTwoItemAppt(env, env.patA(), env.patAId());
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant winS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant winE = ZonedDateTime.of(tomorrow, LocalTime.of(18, 0), SHANGHAI).toInstant();
        UUID sharedSessionId = UUID.randomUUID();

        // Create TWO active PREVIEW_READY runs under the SAME sessionId
        PreparedChangeResult r1 = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), sharedSessionId, appt.appointmentId(),
            "ms-cmd-1", "改到明天下午", appt.taskIds(), winS, winE, null, RoutingMode.FORCE_JAVA);
        PreparedChangeResult r2 = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), sharedSessionId, appt.appointmentId(),
            "ms-cmd-2", "取消全部预约", List.of(), winS, winE, null, RoutingMode.FORCE_JAVA);
        assertEquals(ChangeStage.PREVIEW_READY, r1.stage());
        assertEquals(ChangeStage.PREVIEW_READY, r2.stage());

        // Ambiguous STOP_RUN without explicit runId MUST clarify and leave BOTH active runs untouched!
        PreparedChangeResult stopRes = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), sharedSessionId, appt.appointmentId(),
            "ms-stop-ambig", "停止这次对话", List.of(), winS, winE, null, RoutingMode.FORCE_JAVA);
        assertEquals(ChangeStage.NEEDS_CLARIFICATION, stopRes.stage(),
            "STOP_RUN with >=2 active runs in same session MUST clarify instead of silently stopping latest!");
        assertTrue(Objects.toString(stopRes.clarificationMessage(), "").contains("AMBIGUOUS_ACTIVE_CHANGE_RUNS"));
        assertEquals(ChangeStage.PREVIEW_READY,
            agentChange.getChangeStatus(env.patA(), env.tid(), r1.executionRunId()).stage());
        assertEquals(ChangeStage.PREVIEW_READY,
            agentChange.getChangeStatus(env.patA(), env.tid(), r2.executionRunId()).stage());
    }

    @Test
    void s1_3_readOnlyRuntimeMustCheckSessionOwnershipBeforeReceiptAndRejectWriteRunIds() {
        Env env = setupEnv("roiso");
        UUID ordA = createTwoItemOrder(env, env.patAId());
        UUID ordB = createTwoItemOrder(env, env.patBId());
        UUID sessA = UUID.randomUUID();

        // Patient A starts a READ_ONLY run
        var runA = roRuntime.startRun(env.patA(), env.tid(), sessA, ordA, "ro-iso-cmd-1", "明天上午");
        assertNotNull(runA.runId());

        // Patient B attempts to call startRun with Patient A's sessionId and SAME commandId!
        // MUST fail with 404 SESSION_NOT_FOUND (checking ownership BEFORE receipt table!), NOT 409 COMMAND_PAYLOAD_CONFLICT!
        RuntimeExceptionEx ex = assertThrows(RuntimeExceptionEx.class, () ->
            roRuntime.startRun(env.patB(), env.tid(), sessA, ordB, "ro-iso-cmd-1", "明天下午"));
        assertEquals(404, ex.status(),
            "Cross-patient sessionId probe with same commandId MUST return 404 SESSION_NOT_FOUND before receipt check, got " + ex.status() + " " + ex.code());

        // Patient A creates a CHANGE_EXECUTION run -> calling roRuntime.getRun on that write-run ID MUST fail with 404!
        BookedAppt appt = bookTwoItemAppt(env, env.patA(), env.patAId());
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant winS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant winE = ZonedDateTime.of(tomorrow, LocalTime.of(18, 0), SHANGHAI).toInstant();
        PreparedChangeResult chg = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
            "chg-iso-1", "改到明天下午", appt.taskIds(), winS, winE, null, RoutingMode.FORCE_JAVA);

        RuntimeExceptionEx writeRunEx = assertThrows(RuntimeExceptionEx.class, () ->
            roRuntime.getRun(env.patA(), env.tid(), chg.executionRunId()));
        assertEquals(404, writeRunEx.status(),
            "Read-only runtime MUST reject CHANGE_EXECUTION runId with 404, got " + writeRunEx.status());
    }
}
