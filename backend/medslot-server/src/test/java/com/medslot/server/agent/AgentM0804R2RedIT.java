package com.medslot.server.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.agent.AgentChangeAuthStateMachine.ChangeIntent;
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
 * D-M08-04 r2 §8.1 Fail-First Red Baseline reproducing r1 review defects:
 * 1. Negation / question / partial cancel ("不要取消预约" / "取消预约会怎样" / "只取消第二项" with empty taskIds) misclassified as CANCEL_APPOINTMENT.
 * 2. Preview commandId replay & cross-patient sessionId hijack (r1 ignores commandId idempotency and uses ON CONFLICT DO NOTHING on agent_session).
 * 3. Trusted view V leaks raw oldSnapshot/newSnapshot JSON strings instead of whitelist human-readable DTO.
 * 4. Same-fence ticket re-entry (r1 allows calling executeChangeWithLease twice on the SAME fence after TB rollback without blocking re-entry).
 * 5. Caller explicitConstraints bypasses negotiated utterance constraints (e.g., passing unrestricted PCI drops 甲设备 constraint).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
@ExtendWith(TestSweeperLifecycleExtension.class)
class AgentM0804R2RedIT {

    private static final String SCHEMA = "d08_04_r2red_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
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
        agentChange = new AgentChangeExecutionService(identity.dataSource(), identity, changeService);
    }

    @AfterAll
    static void cleanupSchema() {
        try {
            new JdbcTemplate(DatabaseMigrations.environmentDataSource())
                .execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    @Test
    void r2red1_negationQuestionAndPartialCancelTextMustNeverProduceCancelPreview() {
        Env env = setupEnv("r1");
        BookedAppt appt = bookTwoItemAppt(env);
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant winS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant winE = ZonedDateTime.of(tomorrow, LocalTime.of(18, 0), SHANGHAI).toInstant();

        // (a) "不要取消预约" MUST NOT classify as CANCEL_APPOINTMENT or generate a cancel preview!
        PreparedChangeResult neg = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
            "r2red1-neg", "不要取消预约", List.of(), winS, winE, null, RoutingMode.FORCE_JAVA);
        assertNotEquals(ChangeIntent.CANCEL_APPOINTMENT, neg.intent(), "Negation '不要取消预约' must NEVER classify as CANCEL_APPOINTMENT");
        assertTrue(neg.plans().isEmpty(), "Negation must NEVER generate executable cancel preview");

        // (b) "取消预约会怎样" (question) MUST NOT generate cancel preview!
        PreparedChangeResult q = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
            "r2red1-q", "取消预约会怎样？", List.of(), winS, winE, null, RoutingMode.FORCE_JAVA);
        assertNotEquals(ChangeIntent.CANCEL_APPOINTMENT, q.intent(), "Question '取消预约会怎样' must NEVER classify as CANCEL_APPOINTMENT");
        assertTrue(q.plans().isEmpty(), "Question must NEVER generate executable cancel preview");

        // (c) "只取消第二项" with empty requestedTaskIds MUST enter NEEDS_CLARIFICATION (never silently expand to full cancel!)
        PreparedChangeResult partial = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
            "r2red1-partial", "只取消第二项", List.of(), winS, winE, null, RoutingMode.FORCE_JAVA);
        assertEquals(ChangeStage.NEEDS_CLARIFICATION, partial.stage(), "'只取消第二项' with empty taskIds must clarify, never generate full cancel");
        assertTrue(partial.plans().isEmpty());
    }

    @Test
    void r2red2_previewCommandIdempotencyAndCrossPatientSessionOwnership() {
        Env env = setupEnv("r2");
        BookedAppt apptA = bookTwoItemAppt(env);
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant winS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant winE = ZonedDateTime.of(tomorrow, LocalTime.of(18, 0), SHANGHAI).toInstant();

        UUID sessA = UUID.randomUUID();
        PreparedChangeResult p1 = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), sessA, apptA.appointmentId(),
            "r2red2-idem", "取消全部剩余检查", List.of(), winS, winE, null, RoutingMode.FORCE_JAVA);

        // (a) Same (tenant, session, commandId) with same payload MUST replay exact same runId & groupId (no second preview!)
        PreparedChangeResult p2 = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), sessA, apptA.appointmentId(),
            "r2red2-idem", "取消全部剩余检查", List.of(), winS, winE, null, RoutingMode.FORCE_JAVA);
        assertTrue(p2.replayed(), "Same preview commandId must replay");
        assertEquals(p1.executionRunId(), p2.executionRunId(), "Replay must return exact same executionRunId");
        assertEquals(p1.groupId(), p2.groupId(), "Replay must return exact same groupId");

        // (b) Patient B reusing Patient A's sessionId MUST fail with 404 OUT_OF_SCOPE!
        BookedAppt apptB = bookTwoItemApptFor(env, env.patB(), env.patBId());
        ChangeAgentException exCross = assertThrows(ChangeAgentException.class, () ->
            agentChange.startAndPreviewChange(
                env.patB(), env.tid(), sessA, apptB.appointmentId(),
                "r2red2-hijack", "取消全部剩余检查", List.of(), winS, winE, null, RoutingMode.FORCE_JAVA));
        assertEquals(404, exCross.httpStatus(), "Cross-patient reuse of another patient's sessionId must fail 404");
    }

    @Test
    void r2red3_trustedViewMustNotLeakRawSnapshotJsonStrings_andSameFenceCannotReenterTb() {
        Env env = setupEnv("r3");
        BookedAppt appt = bookTwoItemAppt(env);
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant winS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant winE = ZonedDateTime.of(tomorrow, LocalTime.of(18, 0), SHANGHAI).toInstant();

        PreparedChangeResult prep = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
            "r2red3-prep", "取消全部剩余检查", List.of(), winS, winE, null, RoutingMode.FORCE_JAVA);
        ChangePlanCandidateView plan = prep.plans().getFirst();
        Instant exp = Instant.now().plusSeconds(300);
        ChangeGrantChallenge ch = agentChange.renderChangeChallenge(
            env.patA(), env.tid(), prep.executionRunId(), plan.planId(), "r2red3-act", exp);

        // (a) View V MUST use whitelist DTO, NEVER raw oldSnapshot/newSnapshot JSON blobs!
        assertFalse(ch.viewJson().contains("\"oldSnapshot\""), "Trusted view V must not embed raw oldSnapshot JSON string");
        assertFalse(ch.viewJson().contains("\"newSnapshot\""), "Trusted view V must not embed raw newSnapshot JSON string");

        // (b) Same-fence re-entry: after 1st TB rollback on fence F, calling executeChangeWithLease AGAIN with SAME fence F
        // MUST NOT re-enter TB kernel (must reject or require a new lease/fence)!
        agentChange.authorizeChange(env.patA(), env.tid(), prep.executionRunId(), "r2red3-cmd", "r2red3-act",
            plan.planId(), ch.grantDigestG(), ch.viewDigestV(), ch.expiresAt(), exp);
        ClaimedChangeLease lease = agentChange.claimChangeJob(env.tid(), prep.executionRunId(), "w-same-fence", Duration.ofSeconds(30)).orElseThrow();
        assertThrows(RuntimeException.class, () ->
            agentChange.executeChangeWithLease(env.patA(), env.tid(), prep.executionRunId(), lease.workerId(), lease.fence(), pt -> {
                if (pt == ChangeExecFaultPoint.BEFORE_TB_COMMIT) throw new RuntimeException("ROLLBACK_ONCE");
            }));

        ChangeAgentException reenterEx = assertThrows(ChangeAgentException.class, () ->
            agentChange.executeChangeWithLease(env.patA(), env.tid(), prep.executionRunId(), lease.workerId(), lease.fence(), pt -> {}));
        assertEquals("FENCE_TICKET_ALREADY_USED", reenterEx.code(),
            "Re-entering executeChangeWithLease with SAME fence after ticket already reserved MUST be rejected");
    }

    // ---- Fixture Helpers ----
    private record Env(UUID tid, Actor admin, Actor patA, UUID patAId, Actor patB, UUID patBId,
                       UUID eq1Id, UUID eq2Id, UUID exA, UUID exB) {}
    private record BookedAppt(UUID appointmentId, UUID holdId, List<UUID> taskIds) {}

    private Env setupEnv(String tag) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "d0804r2-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "R2Red " + tag, "admin", PASS).id();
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
            Instant ds = ZonedDateTime.of(d, LocalTime.of(8, 0), SHANGHAI).toInstant();
            Instant de = ZonedDateTime.of(d, LocalTime.of(18, 0), SHANGHAI).toInstant();
            eq1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq1.id(), d, eq1V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            eq2V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq2.id(), d, eq2V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            rm1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm1.id(), d, rm1V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR1, d, sv1, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of());
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq1.id(), d, "Asia/Shanghai", 100, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq2.id(), d, "Asia/Shanghai", 100, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rm1.id(), d, "Asia/Shanghai", 100, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stR1, d, "Asia/Shanghai", 100, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.CONSUMABLE, consId, d, "Asia/Shanghai", 100, 0, 0);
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

        UUID patAId = identity.createPatient(admin, tid, "pa-" + tag, "患者甲").id();
        identity.createPatientAccount(admin, tid, patAId, "pa-" + tag, PASS);
        Actor patA = identity.authenticate(identity.login(tk, "pa-" + tag, PASS).token());

        UUID patBId = identity.createPatient(admin, tid, "pb-" + tag, "患者乙").id();
        identity.createPatientAccount(admin, tid, patBId, "pb-" + tag, PASS);
        Actor patB = identity.authenticate(identity.login(tk, "pb-" + tag, PASS).token());

        return new Env(tid, admin, patA, patAId, patB, patBId, eq1.id(), eq2.id(), exA.id(), exB.id());
    }

    private BookedAppt bookTwoItemAppt(Env env) {
        return bookTwoItemApptFor(env, env.patA(), env.patAId());
    }

    private BookedAppt bookTwoItemApptFor(Env env, Actor pat, UUID patId) {
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant winS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant winE = ZonedDateTime.of(tomorrow, LocalTime.of(12, 0), SHANGHAI).toInstant();
        UUID ordId = UUID.randomUUID(), ia = UUID.randomUUID(), ib = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordId, patId, List.of(
            new OrderItemInput(ia, env.exA(), List.of()), new OrderItemInput(ib, env.exB(), List.of(ia))));
        var pci = new PatientConstraintInput(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), null, false, true, SHANGHAI, 5, List.of());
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
        return new BookedAppt(cr.appointmentId(), hr.holdId(), tasks);
    }
}
