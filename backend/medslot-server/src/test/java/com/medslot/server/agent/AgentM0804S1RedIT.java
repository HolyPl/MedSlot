package com.medslot.server.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.agent.AgentRunStateMachine.Phase;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.agent.AgentBookingExecutionService;
import com.medslot.infrastructure.agent.AgentBookingExecutionService.*;
import com.medslot.infrastructure.agent.ReadOnlyNegotiationService;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService.*;
import com.medslot.infrastructure.booking.SchedulePlanService;
import com.medslot.infrastructure.booking.SchedulePlanService.PlanCandidateView;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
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
 * D-M08-04 r1 §1 Fail-First Red Baseline reproducing D-M08-03 r2 review findings:
 * 1. §1.1: verifyTrialReadySourceInTx picks evaluate_read_only by created_at DESC LIMIT 1 instead of exact operation_key.
 * 2. §1.2: prepareBooking accepts wider window outside confirmed negotiation window, AND 21st order fails due to LIMIT 20.
 * 3. §1.3: business_attempts increments only inside TB so 3 consecutive TB rollbacks leave business_attempts=0 and never trigger RETRY_BUDGET_EXHAUSTED.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
@ExtendWith(TestSweeperLifecycleExtension.class)
class AgentM0804S1RedIT {

    private static final String SCHEMA = "d08_04_s1red_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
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
    private ReadOnlyNegotiationService negotiation;
    private RecoverableAgentRuntimeService roRuntime;
    private SchedulePlanService planService;
    private AgentBookingExecutionService bookingService;
    private Path agentDir;
    private Path pyExe;

    @BeforeEach
    void setUp() {
        db = new JdbcTemplate(identity.dataSource());
        negotiation = new ReadOnlyNegotiationService(identity);
        agentDir = findAgentDir();
        pyExe = resolvePythonExecutable(agentDir);
        roRuntime = new RecoverableAgentRuntimeService(
            identity.dataSource(), identity, negotiation, new TransactionalOutbox(identity.dataSource()), pyExe, agentDir);
        planService = new SchedulePlanService(identity.dataSource(), identity, null);
        bookingService = new AgentBookingExecutionService(identity.dataSource(), identity, planService, negotiation, roRuntime);
    }

    @AfterAll
    static void cleanupSchema() {
        try {
            new JdbcTemplate(DatabaseMigrations.environmentDataSource())
                .execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    @Test
    void s1_1_exactPrimaryLedgerBinding_ignoresLaterUnrelatedLedger() {
        Env f = setupEnv("s11");
        RunView run = runRealTrialReady(f, f.ord1(), "用甲设备，明天上午做检查");

        // Insert a NEWER VERIFIED evaluate_read_only row with PROVEN_INFEASIBLE (simulating secondary/stale ledger).
        // Old code (ORDER BY created_at DESC LIMIT 1) picks this newer row and fails with SOURCE_LEDGER_NOT_FEASIBLE!
        String fakePayload = "{\"evalStatus\":\"PROVEN_INFEASIBLE\",\"witnesses\":[]}";
        db.update("""
            INSERT INTO agent_tool_execution(
                tenant_id, run_id, action_id, operation_key, tool_name, input_digest,
                ir_version, context_digest, status, attempt, fence, result_ref, result_digest, result_payload, created_at)
            VALUES (?,?,?,?, 'evaluate_read_only', ?, 1, ?, 'VERIFIED', 1, 1, 'sim-fake', ?, ?::jsonb,
                    clock_timestamp() + interval '10 seconds')
            """, f.tid(), run.runId(), "sim-extra-later", IdentityService.digest("op-sim-extra-" + UUID.randomUUID()),
            IdentityService.digest("in-fake"), IdentityService.digest("ctx-fake"),
            IdentityService.digest("TOOL_RES_V2:" + fakePayload), fakePayload);

        PreparedBookingResult prep = bookingService.prepareBooking(
            f.patA(), f.tid(), run.runId(), "cmd-s11-ok", f.winStart(), f.winEnd(), RoutingMode.FORCE_JAVA);
        assertFalse(prep.plans().isEmpty(), "§1.1 exact primary ledger binding must ignore unrelated newer row");
        System.out.println("D08_04_S1_1_EXACT_LEDGER_PASS: runId=" + run.runId() + " plans=" + prep.plans().size());
    }

    @Test
    void s1_2_windowMismatchRejected_and21stOrderAuthorizedLookupSucceeds() {
        Env f = setupEnv("s12");
        RunView run = runRealTrialReady(f, f.ord1(), "用甲设备，明天上午做检查");

        // (a) Caller tries to widen window beyond confirmed negotiation window -> MUST reject with 409 WINDOW_MISMATCH
        BookingAgentException ex = assertThrows(BookingAgentException.class, () ->
            bookingService.prepareBooking(f.patA(), f.tid(), run.runId(), "cmd-s12-wide",
                f.winStart(), f.winEnd().plus(Duration.ofHours(24)), RoutingMode.FORCE_JAVA));
        assertEquals(409, ex.httpStatus());
        assertEquals("WINDOW_MISMATCH", ex.code());

        // (b) Create 20 more unbooked orders so total = 21 orders, and run TRIAL_READY + prepareBooking on the 21st!
        UUID order21 = null;
        for (int i = 2; i <= 21; i++) {
            UUID oid = UUID.randomUUID();
            order21 = oid;
            UUID ia = UUID.randomUUID(), ib = UUID.randomUUID();
            identity.createExamOrder(f.admin(), f.tid(), oid, f.patId(), List.of(
                new OrderItemInput(ia, f.exAId(), List.of()), new OrderItemInput(ib, f.exBId(), List.of(ia))));
        }
        RunView run21 = runRealTrialReady(f, order21, "用甲设备，明天上午做检查");
        PreparedBookingResult prep21 = bookingService.prepareBooking(
            f.patA(), f.tid(), run21.runId(), "cmd-s12-ord21", f.winStart(), f.winEnd(), RoutingMode.FORCE_JAVA);
        assertEquals(order21, prep21.orderId());
        assertFalse(prep21.plans().isEmpty());
        System.out.println("D08_04_S1_2_WINDOW_AND_ORD21_PASS: order21=" + order21 + " plans=" + prep21.plans().size());
    }

    @Test
    void s1_3_persistentBusinessAttemptsBlocks4thAttemptAfterThreeTbRollbacks() {
        Env f = setupEnv("s13");
        RunView run = runRealTrialReady(f, f.ord1(), "用甲设备，明天上午做检查");
        PreparedBookingResult prep = bookingService.prepareBooking(
            f.patA(), f.tid(), run.runId(), "cmd-s13-prep", f.winStart(), f.winEnd(), RoutingMode.FORCE_JAVA);
        PlanCandidateView p1 = prep.plans().getFirst();
        Instant authExp = Instant.now().plusSeconds(300);

        HoldGrantChallenge ch = bookingService.renderHoldView(
            f.patA(), f.tid(), prep.executionRunId(), p1.planId(), "act-s13-h", authExp);
        bookingService.authorizeHold(f.patA(), f.tid(), prep.executionRunId(), "cmd-s13-h",
            "act-s13-h", p1.planId(), ch.holdAuthDigestH(), ch.viewDigest(), ch.expiresAt(), authExp);

        // 3 consecutive TB rollbacks via BEFORE_TB_COMMIT
        for (int attempt = 1; attempt <= 3; attempt++) {
            ClaimedLease lease = bookingService.claimJob(f.tid(), prep.executionRunId(), "w-s13-" + attempt, Duration.ofSeconds(15))
                .orElseThrow();
            assertThrows(RuntimeException.class, () ->
                bookingService.executeWriteWithLease(f.patA(), f.tid(), prep.executionRunId(),
                    lease.workerId(), lease.fence(), pt -> {
                        if (pt == ExecFaultPoint.BEFORE_TB_COMMIT) {
                            throw new RuntimeException("SIMULATED_TB_ROLLBACK_" + lease.fence());
                        }
                    }));
            db.update("UPDATE agent_run_job SET lease_until = clock_timestamp() - interval '1 second' WHERE tenant_id=? AND run_id=?",
                f.tid(), prep.executionRunId());
        }

        int attempts = db.queryForObject(
            "SELECT business_attempts FROM agent_booking_action WHERE tenant_id=? AND run_id=? AND action_id='act-s13-h'",
            Integer.class, f.tid(), prep.executionRunId());
        assertEquals(3, attempts, "§1.3 persistent pre-TB reserve must record 3 attempts despite TB rollbacks");

        ClaimedLease lease4 = bookingService.claimJob(f.tid(), prep.executionRunId(), "w-s13-4", Duration.ofSeconds(15))
            .orElseThrow();
        BookingAgentException ex4 = assertThrows(BookingAgentException.class, () ->
            bookingService.executeWriteWithLease(f.patA(), f.tid(), prep.executionRunId(),
                lease4.workerId(), lease4.fence(), pt -> {}));
        assertEquals(409, ex4.httpStatus());
        assertEquals("RETRY_BUDGET_EXHAUSTED", ex4.code());
        System.out.println("D08_04_S1_3_PERSISTENT_ATTEMPTS_PASS: attempts=" + attempts + " 4thCode=" + ex4.code());
    }

    private RunView runRealTrialReady(Env f, UUID orderId, String utterance) {
        RunView started = roRuntime.startRun(f.patA(), f.tid(), UUID.randomUUID(), orderId,
            "cmd-start-" + UUID.randomUUID(), utterance);
        ClaimedJob cj = roRuntime.claimBatch("w-s1", 16, Duration.ofSeconds(30)).stream()
            .filter(j -> j.runId().equals(started.runId())).findFirst().orElseThrow();
        StepOutcome out = roRuntime.executeClaimedJob(cj, f.patA(), pyExe, agentDir,
            f.winStart(), f.winEnd(), RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
        assertTrue(out.committed(), "Expected commit, got: " + out.code());
        assertEquals(Phase.TRIAL_READY, out.resultingPhase());
        return started;
    }

    private record Env(UUID tid, Actor admin, Actor patA, UUID patId, UUID ord1, UUID exAId, UUID exBId,
                       Instant winStart, Instant winEnd) {}

    private Env setupEnv(String tag) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "d0804s1-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "S1Red " + tag, "admin", PASS).id();
        Actor admin = identity.authenticate(identity.login(tk, "admin", PASS).token());
        UUID dept = identity.createDepartment(admin, tid, "rad", "Radiology").id();

        UUID stM1 = identity.createStaff(admin, tid, dept, "st1", "王技师").id();
        UUID stR1 = identity.createStaffResource(admin, tid, dept, stM1, StaffResourceKind.TECHNICIAN).id();
        var eq1 = identity.createEquipment(admin, tid, dept, "ct1", "甲设备", "ct");
        long eq1V = identity.replaceEquipmentCapabilities(admin, tid, dept, eq1.id(), eq1.version(), List.of("ct")).version();
        var rm1 = identity.createRoom(admin, tid, dept, "rm1", "检查室1");
        long rm1V = identity.replaceRoomEquipment(admin, tid, dept, rm1.id(), rm1.version(), List.of(eq1.id())).version();
        UUID consId = UUID.randomUUID();
        identity.createConsumable(admin, tid, consId, dept, "dye", "造影剂", "ml", 100);

        for (int off = -1; off <= 4; off++) {
            LocalDate d = today.plusDays(off);
            Instant ds = ZonedDateTime.of(d, LocalTime.of(8, 0), SHANGHAI).toInstant();
            Instant de = ZonedDateTime.of(d, LocalTime.of(18, 0), SHANGHAI).toInstant();
            eq1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq1.id(), d, eq1V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            rm1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm1.id(), d, rm1V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR1, d, sv1, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of());
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq1.id(), d, "Asia/Shanghai", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rm1.id(), d, "Asia/Shanghai", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stR1, d, "Asia/Shanghai", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.CONSUMABLE, consId, d, "Asia/Shanghai", 50, 0, 0);
        }

        ExamItem exA = identity.createExamItem(admin, tid, "exa", "胸部CT", "imaging", "");
        ExamItem exB = identity.createExamItem(admin, tid, "exb", "腹部CT", "imaging", "");
        identity.replaceRoomExamItems(admin, tid, dept, rm1.id(), rm1V, List.of(exA.id(), exB.id()));
        long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
        identity.replaceStaffQualifications(admin, tid, dept, stM1, sv1, List.of(exA.id(), exB.id()), List.of(eq1.id()));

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
                new ResourceCombination(UUID.randomUUID(), List.of(eq1.id()), List.of(stR1), List.of(rm1.id()))), List.of()).version();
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

        UUID ord1 = UUID.randomUUID(), i1a = UUID.randomUUID(), i1b = UUID.randomUUID();
        identity.createExamOrder(admin, tid, ord1, patId, List.of(
            new OrderItemInput(i1a, exA.id(), List.of()), new OrderItemInput(i1b, exB.id(), List.of(i1a))));

        Instant winStart = ZonedDateTime.of(today.plusDays(1), LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant winEnd = ZonedDateTime.of(today.plusDays(1), LocalTime.of(18, 0), SHANGHAI).toInstant();
        return new Env(tid, admin, patA, patId, ord1, exA.id(), exB.id(), winStart, winEnd);
    }

    private static Path findAgentDir() {
        Path p = Path.of("").toAbsolutePath();
        for (int i = 0; i < 6 && p != null; i++) {
            Path cand = p.resolve("agent");
            if (Files.isDirectory(cand) && Files.isDirectory(cand.resolve("medslot_agent"))) return cand;
            p = p.getParent();
        }
        throw new IllegalStateException("agent/ directory not found");
    }

    private static Path resolvePythonExecutable(Path agentDir) {
        String envPy = System.getenv("MEDSLOT_PYTHON_EXE");
        if (envPy != null && !envPy.isBlank() && Files.isRegularFile(Path.of(envPy))) return Path.of(envPy);
        Path winVenv = agentDir.resolve(".venv").resolve("Scripts").resolve("python.exe");
        if (Files.isRegularFile(winVenv)) return winVenv;
        Path unixVenv = agentDir.resolve(".venv").resolve("bin").resolve("python");
        if (Files.isRegularFile(unixVenv)) return unixVenv;
        return Path.of("python");
    }
}
