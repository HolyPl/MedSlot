package com.medslot.server.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.agent.AgentChangeAuthStateMachine.ChangeStage;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.agent.AgentChangeExecutionService;
import com.medslot.infrastructure.agent.AgentChangeExecutionService.*;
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
import com.medslot.server.TestSweeperLifecycleExtension;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * D-M08-04 r3 §13.1 Fail-First Red Baseline reproducing r2 review P0 defects:
 * 1. Scope conflict: "只取消第二项" + caller passes ALL 2 taskIds -> must NOT expand to full cancel!
 * 2. Dropped hard constraints & empty window intersection:
 *    (a) original appointment required eq1 (with eq2 available earlier), reschedule utterance omits eq1 -> must inherit eq1!
 *    (b) afternoon utterance with morning-only query window -> empty intersection must NOT degrade to unrestricted!
 * 3. Privacy leak: unique sentinels in utterance must NEVER be persisted in appointment_change.reason or agent tables.
 * 4. Preview replay after appointment version advance & STOP_RUN on existing persisted Run.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
@ExtendWith(TestSweeperLifecycleExtension.class)
class AgentM0804R3RedIT {

    private static final String SCHEMA = "d08_04_r3red_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private static final String PASS = "StrongPass123!";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @DynamicPropertySource
    static void dbProps(DynamicPropertyRegistry r) {
        String baseUrl = System.getenv("MEDSLOT_DB_URL");
        String sep = baseUrl.contains("?") ? "&" : "?";
        r.add("medslot.db.url", () -> baseUrl + sep + "currentSchema=" + SCHEMA);
        r.add("medslot.db.username", () -> System.getenv("MEDSLOT_DB_USER"));
        r.add("medslot.db.password", () -> System.getenv("MEDSLOT_DB_PASSWORD"));
        r.add("medslot.db.schema", () -> SCHEMA);
        r.add("medslot.fulfillment.delay-scan-interval-ms", () -> "600000");
        r.add("medslot.booking.expiry-sweep-ms", () -> "600000");
        r.add("medslot.waitlist.worker-poll-ms", () -> "600000");
        r.add("medslot.incident.worker-poll-ms", () -> "600000");
        r.add("medslot.incident.mq-enabled", () -> "false");
    }

    @Autowired IdentityService identity;
    private JdbcTemplate db;
    private SchedulePlanService planService;
    private AppointmentChangeService changeService;
    private AgentChangeExecutionService agentChange;

    @BeforeEach
    void setUp() {
        db = new JdbcTemplate(identity.dataSource());
        planService = new SchedulePlanService(identity.dataSource(), identity, null);
        changeService = new AppointmentChangeService(identity.dataSource(), identity, null, 30_000L);
        agentChange = new AgentChangeExecutionService(
            identity.dataSource(), identity, changeService, resolvePythonExecutable(), resolveAgentDir());
    }

    @AfterAll
    static void cleanupSchema() {
        try {
            new JdbcTemplate(DatabaseMigrations.environmentDataSource())
                .execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    @Test
    void r3red1_scopeConflict_textSubsetVsFullStructuredListMustClarifyAndNotExpand() {
        Env env = setupTwoEquipEnv("s1");
        BookedAppt appt = bookTwoItemAppt(env, false);
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant winS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant winE = ZonedDateTime.of(tomorrow, LocalTime.of(18, 0), SHANGHAI).toInstant();

        // Text says "只取消第二项", caller passes BOTH task IDs -> MUST clarify with 0 plans!
        PreparedChangeResult res = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
            "r3red1-cancel-conflict", "只取消第二项", appt.taskIds(), winS, winE, null, RoutingMode.FORCE_JAVA);
        assertEquals(ChangeStage.NEEDS_CLARIFICATION, res.stage(),
            "Text '只取消第二项' + full structured task list MUST enter NEEDS_CLARIFICATION, not full cancel!");
        assertTrue(res.plans().isEmpty(), "Conflicting scope must produce 0 authorizable plans");

        // Text says "把第二项改到下午", caller passes FIRST task ID -> set mismatch MUST clarify with 0 plans!
        PreparedChangeResult res2 = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
            "r3red1-resched-conflict", "把第二项改到下午", List.of(appt.taskIds().get(0)), winS, winE, null, RoutingMode.FORCE_JAVA);
        assertEquals(ChangeStage.NEEDS_CLARIFICATION, res2.stage(),
            "Text '把第二项改到下午' + structured task[0] set mismatch MUST enter NEEDS_CLARIFICATION!");
        assertTrue(res2.plans().isEmpty(), "Mismatched reschedule scope must produce 0 authorizable plans");
    }

    @Test
    void r3red2_historicalHardEquipInherited_andEmptyWindowIntersectionNeverDegrades() {
        Env env = setupTwoEquipEnv("s2");
        // Book original appointment with hard required equipment = eq1 (甲设备); eq2 (乙设备) opens earlier!
        BookedAppt appt = bookTwoItemAppt(env, true);
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);

        // (a) Empty window intersection: utterance asks for "明天下午" (13:00-17:30) while caller window is morning-only (08:00-12:00)
        Instant morningS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant morningE = ZonedDateTime.of(tomorrow, LocalTime.of(12, 0), SHANGHAI).toInstant();
        PreparedChangeResult emptyWin = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
            "r3red2-empty-win", "改到明天下午", appt.taskIds(), morningS, morningE, null, RoutingMode.FORCE_JAVA);
        assertTrue(emptyWin.plans().isEmpty(),
            "Empty intersection between '明天下午' and [08:00,12:00] MUST NOT degrade to unrestricted morning plans!");

        // (b) Reschedule to tomorrow afternoon WITHOUT repeating "甲设备": MUST inherit original required eq1, NOT pick earlier eq2!
        Instant fullS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant fullE = ZonedDateTime.of(tomorrow, LocalTime.of(18, 0), SHANGHAI).toInstant();
        PreparedChangeResult res = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
            "r3red2-inherit-eq", "改到明天下午", appt.taskIds(), fullS, fullE, null, RoutingMode.FORCE_JAVA);
        assertEquals(ChangeStage.PREVIEW_READY, res.stage());
        assertFalse(res.plans().isEmpty());
        for (ChangePlanCandidateView p : res.plans()) {
            String newSnap = db.queryForObject(
                "SELECT new_snapshot::text FROM appointment_change WHERE tenant_id=? AND id=?",
                String.class, env.tid(), p.planId());
            assertTrue(newSnap.contains(env.eq1Id().toString()),
                "Inherited required eq1 MUST be used in every candidate, got: " + newSnap);
            assertFalse(newSnap.contains(env.eq2Id().toString()),
                "Candidate MUST NOT switch to eq2 when original appointment required eq1, got: " + newSnap);
        }
    }

    @Test
    void r3red3_privacySentinelsMustNeverBePersistedInReasonOrAgentTables() {
        Env env = setupTwoEquipEnv("s3");
        BookedAppt appt = bookTwoItemAppt(env, false);
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant winS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant winE = ZonedDateTime.of(tomorrow, LocalTime.of(18, 0), SHANGHAI).toInstant();

        String headSentinel = "PRIV_HEAD_99173";
        String tailSentinel = "PRIV_TAIL_88241";
        PreparedChangeResult res = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
            "r3red3-priv", headSentinel + " 把两项改到明天下午 " + tailSentinel,
            appt.taskIds(), winS, winE, null, RoutingMode.FORCE_JAVA);
        assertEquals(ChangeStage.PREVIEW_READY, res.stage());

        List<String> reasons = db.queryForList(
            "SELECT reason FROM appointment_change WHERE tenant_id=? AND agent_run_id=?",
            String.class, env.tid(), res.executionRunId());
        for (String r : reasons) {
            assertEquals("AGENT_RESCHEDULE", r, "appointment_change.reason MUST be whitelist code AGENT_RESCHEDULE, got: " + r);
            assertFalse(r.contains(headSentinel) || r.contains(tailSentinel));
        }
        String runDump = db.queryForObject("""
            SELECT coalesce(outcome_code,'') || ' ' || coalesce(
                (SELECT string_agg(row_to_json(e)::text, ' ') FROM agent_run_event e WHERE e.tenant_id=? AND e.run_id=?), '')
                || ' ' || coalesce(
                (SELECT string_agg(row_to_json(c)::text, ' ') FROM agent_checkpoint c WHERE c.tenant_id=? AND c.run_id=?), '')
                || ' ' || coalesce(
                (SELECT string_agg(row_to_json(t)::text, ' ') FROM agent_tool_execution t WHERE t.tenant_id=? AND t.run_id=?), '')
            FROM agent_run WHERE tenant_id=? AND id=?
            """, String.class, env.tid(), res.executionRunId(), env.tid(), res.executionRunId(),
            env.tid(), res.executionRunId(), env.tid(), res.executionRunId());
        assertFalse(runDump.contains(headSentinel) || runDump.contains(tailSentinel),
            "Privacy sentinels MUST NOT appear in agent_run/event/checkpoint: " + runDump);
    }

    @Test
    void r3red4_previewReplayAfterVersionAdvance_andStopRunStopsExistingPersistedRun() {
        Env env = setupTwoEquipEnv("s4");
        BookedAppt appt = bookTwoItemAppt(env, false);
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant winS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant winE = ZonedDateTime.of(tomorrow, LocalTime.of(18, 0), SHANGHAI).toInstant();

        UUID sessionId = UUID.randomUUID();
        PreparedChangeResult p1 = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), sessionId, appt.appointmentId(),
            "r3red4-cmd1", "改到明天下午", appt.taskIds(), winS, winE, null, RoutingMode.FORCE_JAVA);
        assertEquals(ChangeStage.PREVIEW_READY, p1.stage());

        // Authorize p1 so there is a real READY CHANGE_EXECUTION job + AUTHORIZED grant
        ChangePlanCandidateView plan1 = p1.plans().getFirst();
        Instant exp = Instant.now().plusSeconds(300);
        ChangeGrantChallenge ch = agentChange.renderChangeChallenge(env.patA(), env.tid(), p1.executionRunId(), plan1.planId(), "r3red4-act", exp);
        agentChange.authorizeChange(env.patA(), env.tid(), p1.executionRunId(), "r3red4-auth", "r3red4-act",
            plan1.planId(), ch.grantDigestG(), ch.viewDigestV(), ch.expiresAt(), exp);

        // STOP_RUN utterance on the SAME sessionId MUST stop that real persisted Run & revoke grant/job!
        PreparedChangeResult stopRes = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), sessionId, appt.appointmentId(),
            "r3red4-stop-utterance", "停止这次对话", List.of(), winS, winE, null, RoutingMode.FORCE_JAVA);
        assertEquals(ChangeStage.STOPPED, stopRes.stage());
        assertEquals(p1.executionRunId(), stopRes.executionRunId(), "STOP_RUN must target and stop the real persisted Run");
        assertTrue(agentChange.claimChangeJob(env.tid(), p1.executionRunId(), "w-after-stop", Duration.ofSeconds(10)).isEmpty(),
            "Stopped Run's job MUST NOT remain claimable!");

        // Now advance appointment version via ordinary reschedule, then replay original preview commandId -> MUST replay without 409 conflict!
        var ordPlans = changeService.generateChangePlans(env.patA(), env.tid(), appt.appointmentId(),
            new AppointmentChangeService.ChangePlanRequest("RESCHEDULE", 1L, "ord", appt.taskIds(), winS, winE, null), RoutingMode.FORCE_JAVA);
        var op = ordPlans.plans().getFirst();
        changeService.reschedule(env.patA(), env.tid(), appt.appointmentId(),
            new AppointmentChangeService.ChangeCommitCommand(op.planId(), op.planDigest(), 1L, UUID.randomUUID()));

        PreparedChangeResult replayed = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), sessionId, appt.appointmentId(),
            "r3red4-cmd1", "改到明天下午", appt.taskIds(), winS, winE, null, RoutingMode.FORCE_JAVA);
        assertTrue(replayed.replayed(), "Replaying original preview commandId after version advance MUST replay historical result, not throw 409!");
        assertEquals(p1.executionRunId(), replayed.executionRunId());
    }

    // =========================================================================
    // Helpers (2-equipment env: eq2 opens at 13:00, eq1 opens at 14:00 in afternoon so eq2 is strictly earlier!)
    // =========================================================================

    private record Env(UUID tid, String tk, Actor admin, Actor patA, UUID patId, UUID eq1Id, UUID eq2Id, UUID consId, UUID exA, UUID exB) {}
    private record BookedAppt(UUID appointmentId, UUID holdId, List<UUID> taskIds) {}

    private Env setupTwoEquipEnv(String tag) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "d0804r3r-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "R3Red " + tag, "admin", PASS).id();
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
            Instant mS = ZonedDateTime.of(d, LocalTime.of(8, 0), SHANGHAI).toInstant();
            Instant mE = ZonedDateTime.of(d, LocalTime.of(12, 0), SHANGHAI).toInstant();
            Instant a1S = ZonedDateTime.of(d, LocalTime.of(14, 0), SHANGHAI).toInstant(); // eq1 opens 14:00
            Instant a2S = ZonedDateTime.of(d, LocalTime.of(13, 0), SHANGHAI).toInstant(); // eq2 opens 13:00 (EARLIER!)
            Instant aE = ZonedDateTime.of(d, LocalTime.of(18, 0), SHANGHAI).toInstant();
            eq1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq1.id(), d, eq1V, "Asia/Shanghai",
                List.of(new CalendarWindow(mS, mE), new CalendarWindow(a1S, aE)), List.of()).version();
            eq2V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq2.id(), d, eq2V, "Asia/Shanghai",
                List.of(new CalendarWindow(mS, mE), new CalendarWindow(a2S, aE)), List.of()).version();
            rm1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm1.id(), d, rm1V, "Asia/Shanghai",
                List.of(new CalendarWindow(mS, aE)), List.of()).version();
            long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR1, d, sv1, "Asia/Shanghai",
                List.of(new CalendarWindow(mS, aE)), List.of());
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq1.id(), d, "Asia/Shanghai", 200, 0, 0);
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

        String patUser = "pa-" + tag;
        UUID patId = identity.createPatient(admin, tid, patUser, "患者甲").id();
        identity.createPatientAccount(admin, tid, patId, patUser, PASS);
        Actor patA = identity.authenticate(identity.login(tk, patUser, PASS).token());
        return new Env(tid, tk, admin, patA, patId, eq1.id(), eq2.id(), consId, exA.id(), exB.id());
    }

    private BookedAppt bookTwoItemAppt(Env env, boolean requireEq1) {
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant winS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant winE = ZonedDateTime.of(tomorrow, LocalTime.of(12, 0), SHANGHAI).toInstant();
        UUID ordId = UUID.randomUUID();
        UUID itemA = UUID.randomUUID(), itemB = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordId, env.patId(), List.of(
            new OrderItemInput(itemA, env.exA(), List.of()),
            new OrderItemInput(itemB, env.exB(), List.of(itemA))));
        Map<UUID, Set<UUID>> reqEq = requireEq1
            ? Map.of(itemA, Set.of(env.eq1Id()), itemB, Set.of(env.eq1Id()))
            : Map.of();
        var pci = new PatientConstraintInput(Map.of(), Map.of(), reqEq, Map.of(), Map.of(), Map.of(), null, false, true, SHANGHAI, 5, List.of());
        var gen = planService.generatePlans(env.patA(), env.tid(), ordId, 1L, winS, winE, pci, RoutingMode.FORCE_JAVA);
        var p1 = gen.plans().getFirst();
        var hr = planService.holdService().createHold(env.patA(), env.tid(), new HoldCommand(p1.planId(), p1.planDigest(), UUID.randomUUID()));
        var cr = planService.confirmService().confirm(env.patA(), env.tid(), new ConfirmCommand(hr.holdId(), 1L, p1.planDigest(), UUID.randomUUID()));
        List<UUID> tasks = db.query("""
            SELECT et.id FROM exam_task et
            JOIN hold_item hi ON hi.tenant_id = et.tenant_id AND hi.hold_id = et.hold_id AND hi.item_id = et.item_id
            WHERE et.tenant_id = ? AND et.appointment_id = ?
            ORDER BY hi.service_start ASC
            """, (rs, n) -> rs.getObject(1, UUID.class), env.tid(), cr.appointmentId());
        return new BookedAppt(cr.appointmentId(), hr.holdId(), tasks);
    }

    private static Path resolvePythonExecutable() {
        Path root = Path.of("").toAbsolutePath();
        for (int i = 0; i < 4; i++) {
            Path win = root.resolve("agent/.venv/Scripts/python.exe");
            if (Files.isRegularFile(win)) return win;
            Path unix = root.resolve("agent/.venv/bin/python");
            if (Files.isRegularFile(unix)) return unix;
            if (root.getParent() == null) break;
            root = root.getParent();
        }
        throw new IllegalStateException("Cannot locate agent/.venv python executable");
    }

    private static Path resolveAgentDir() {
        Path root = Path.of("").toAbsolutePath();
        for (int i = 0; i < 4; i++) {
            Path d = root.resolve("agent");
            if (Files.isDirectory(d.resolve("medslot_agent"))) return d;
            if (root.getParent() == null) break;
            root = root.getParent();
        }
        throw new IllegalStateException("Cannot locate agent/ directory");
    }
}
