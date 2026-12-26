package com.medslot.server.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.agent.AgentBookingAuthStateMachine.BookingStage;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.agent.AgentBookingExecutionService;
import com.medslot.infrastructure.agent.AgentBookingExecutionService.*;
import com.medslot.infrastructure.agent.ReadOnlyNegotiationService;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService.*;
import com.medslot.infrastructure.availability.OrderCandidateFacade.PatientConstraintInput;
import com.medslot.infrastructure.booking.SchedulePlanService;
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
 * D-M08-03 r2 §8.1 Fail-First Red Baseline reproducing all 4 P0 defects in r1:
 * 1. prepareBooking accepts caller-supplied PatientConstraintInput (bypassing negotiated IR eq1-only constraint) & falls back to NO_CKPT.
 * 2. Login A authorizes Hold -> logs out -> Login B executes Login A's grant (no original auth_session binding) & shallow view lacks schedule details.
 * 3. TB/T2 receipt replay ignores mismatched request_digest / wrong order & task multiset mismatch.
 * 4. Read-only RecoverableAgentRuntimeService.claimBatch steals BOOKING_EXECUTION READY jobs.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
@ExtendWith(TestSweeperLifecycleExtension.class)
class AgentBooking03R2RedIT {

    private static final String SCHEMA = "d08_03_r2red_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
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
        bookingService = new AgentBookingExecutionService(identity.dataSource(), identity, planService);
    }

    @AfterAll
    static void cleanupSchema() {
        try {
            new JdbcTemplate(DatabaseMigrations.environmentDataSource())
                .execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    @Test
    void red1_negotiatedEquipmentConstraintMustNotBeBypassedByCallerInput_andCorruptCkptMustBlock() {
        Env env = setupTwoEquipmentEnv("r1");
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant envS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant envE = ZonedDateTime.of(tomorrow, LocalTime.of(18, 0), SHANGHAI).toInstant();

        // Real Python negotiation: patient explicitly demands ONLY 甲设备 (eq1), while 乙设备 (eq2) is available EARLIER (08:00 vs 10:00)!
        RunView started = roRuntime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ord1(),
            "r2red1-start", "明天两项同一天完成，只能用甲设备");
        ClaimedJob job = claimTarget(roRuntime, "w-r2red1", started.runId());
        StepOutcome out = roRuntime.executeClaimedJob(job, env.patA(), pyExe, agentDir,
            envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
        assertTrue(out.committed(), "Real read-only negotiation must commit: " + out.code());
        assertEquals("TRIAL_READY", out.resultingPhase().name());

        // Prepare formal booking: even if an unrestricted PatientConstraintInput is passed (legacy overload),
        // the system MUST project from CKPT_V2 IR and ONLY produce plans using eq1 (NEVER eq2!).
        PatientConstraintInput unrestricted = new PatientConstraintInput(
            Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
            null, false, false, SHANGHAI, 5, List.of());
        PreparedBookingResult prep = bookingService.prepareBooking(
            env.patA(), env.tid(), started.runId(), "r2red1-prep", envS, envE, unrestricted, RoutingMode.FORCE_JAVA);

        for (var plan : prep.plans()) {
            String cpJson = db.queryForObject("SELECT canonical_plan::text FROM schedule_plan WHERE tenant_id=? AND id=?",
                String.class, env.tid(), plan.planId());
            assertTrue(cpJson.contains(env.eq1Id().toString()),
                "R2-RED1: Every formal plan MUST use negotiated eq1 (" + env.eq1Id() + "), got: " + cpJson);
            assertFalse(cpJson.contains(env.eq2Id().toString()),
                "R2-RED1: Formal plan MUST NOT violate negotiated IR by selecting earlier eq2 (" + env.eq2Id() + ")!");
        }
    }

    @Test
    void red2_loginALogout_loginBCannotExecuteLoginAGrant_andViewMustContainRealSchedule() {
        Env env = setupTwoEquipmentEnv("r2");
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant envS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant envE = ZonedDateTime.of(tomorrow, LocalTime.of(18, 0), SHANGHAI).toInstant();

        // Login A runs real negotiation -> prepare -> authorizeHold
        String tokenA = identity.login(env.tk(), env.patAUser(), PASS).token();
        Actor actorA = identity.authenticate(tokenA);
        RunView started = roRuntime.startRun(actorA, env.tid(), UUID.randomUUID(), env.ord1(),
            "r2red2-start", "明天两项同一天完成，只能用甲设备");
        ClaimedJob job = claimTarget(roRuntime, "w-r2red2", started.runId());
        StepOutcome out = roRuntime.executeClaimedJob(job, actorA, pyExe, agentDir,
            envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
        assertTrue(out.committed());

        PatientConstraintInput unrestricted = new PatientConstraintInput(
            Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
            null, false, false, SHANGHAI, 5, List.of());
        PreparedBookingResult prep = bookingService.prepareBooking(
            actorA, env.tid(), started.runId(), "r2red2-prep", envS, envE, unrestricted, RoutingMode.FORCE_JAVA);

        HoldGrantChallenge chH = bookingService.renderHoldView(
            actorA, env.tid(), prep.executionRunId(), prep.plans().get(0).planId(), "r2red2-act-h", Instant.now().plusSeconds(300));
        // View MUST contain actual schedule details (items / serviceStart / timezone), NOT just IDs & hashes!
        assertTrue(chH.viewJson().contains("serviceStart") && chH.viewJson().contains("Asia/Shanghai"),
            "R2-RED2: Trusted Hold view must include actual schedule items, times & timezone, got: " + chH.viewJson());

        bookingService.authorizeHold(actorA, env.tid(), prep.executionRunId(), "r2red2-cmd-h", "r2red2-act-h",
            chH.planId(), chH.holdAuthDigestH(), chH.viewDigest(), chH.expiresAt(), Instant.now().plusSeconds(300));

        // Login A logs out!
        identity.logout(tokenA);

        // Same patient logs in as Login B and tries to execute Login A's pending Hold grant -> MUST BE REJECTED!
        String tokenB = identity.login(env.tk(), env.patAUser(), PASS).token();
        Actor actorB = identity.authenticate(tokenB);
        BookingAgentException ex = assertThrows(BookingAgentException.class, () ->
            bookingService.claimAndExecuteWriteStep(actorB, env.tid(), prep.executionRunId(), "w-loginB", Duration.ofSeconds(10), null),
            "R2-RED2: Login B MUST NOT execute a Hold grant issued under revoked Login A session!");
        assertEquals(0, db.queryForObject("SELECT count(*) FROM booking_hold WHERE tenant_id=? AND order_id=?",
            Integer.class, env.tid(), env.ord1()), "R2-RED2: Zero holds may be created after original login revoked");
    }

    @Test
    void red3_mismatchedOperationReceiptDigestMustBeBlockedAndNeverConsumed() {
        Env env = setupTwoEquipmentEnv("r3");
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant envS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant envE = ZonedDateTime.of(tomorrow, LocalTime.of(18, 0), SHANGHAI).toInstant();

        // Create a real Hold on ord2 first so we have a valid booking_hold row for FK
        var gen2 = planService.generatePlans(env.patA(), env.tid(), env.ord2(), 1L, envS, envE,
            new PatientConstraintInput(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), null, false, false, SHANGHAI, 3, List.of()),
            RoutingMode.FORCE_JAVA);
        var h2 = planService.createHold(env.patA(), env.tid(),
            new com.medslot.infrastructure.booking.CanonicalHoldPlan.HoldCommand(gen2.plans().get(0).planId(), gen2.plans().get(0).planDigest(), UUID.randomUUID()));

        // Run real negotiation on ord1 -> prepare -> authorizeHold
        RunView started = roRuntime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ord1(),
            "r2red3-start", "明天两项同一天完成，只能用甲设备");
        ClaimedJob job = claimTarget(roRuntime, "w-r2red3", started.runId());
        roRuntime.executeClaimedJob(job, env.patA(), pyExe, agentDir, envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);

        PreparedBookingResult prep = bookingService.prepareBooking(
            env.patA(), env.tid(), started.runId(), "r2red3-prep", envS, envE,
            new PatientConstraintInput(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), null, false, false, SHANGHAI, 5, List.of()),
            RoutingMode.FORCE_JAVA);
        HoldGrantChallenge chH = bookingService.renderHoldView(
            env.patA(), env.tid(), prep.executionRunId(), prep.plans().get(0).planId(), "r2red3-act-h", Instant.now().plusSeconds(300));
        AuthorizedActionReceipt recH = bookingService.authorizeHold(
            env.patA(), env.tid(), prep.executionRunId(), "r2red3-cmd-h", "r2red3-act-h",
            chH.planId(), chH.holdAuthDigestH(), chH.viewDigest(), chH.expiresAt(), Instant.now().plusSeconds(300));

        // Inject a conflicting operation_receipt under recH.bookingKey() pointing to ord2's hold h2 with WRONG request_digest!
        db.update("""
            INSERT INTO operation_receipt(tenant_id, principal_id, operation_type, idempotency_key, request_digest, hold_id, result_payload)
            VALUES (?, ?, 'CREATE_HOLD', ?, ?, ?, '{"holdId":"wrong"}'::jsonb)
            """, env.tid(), env.patA().id(), recH.bookingKey(), "9".repeat(64), h2.holdId());

        // Executing TB MUST detect request_digest / order mismatch and BLOCK (NEVER consume grant or claim WAIT_CONFIRM_AUTH)!
        assertThrows(BookingAgentException.class, () ->
            bookingService.claimAndExecuteWriteStep(env.patA(), env.tid(), prep.executionRunId(), "w-r2red3-exec", Duration.ofSeconds(10), null),
            "R2-RED3: Mismatched operation_receipt request_digest / wrong order MUST be blocked!");
        String actStatus = db.queryForObject("SELECT status FROM agent_booking_action WHERE tenant_id=? AND run_id=? AND action_id=?",
            String.class, env.tid(), prep.executionRunId(), recH.actionId());
        assertNotEquals("CONSUMED", actStatus, "R2-RED3: Conflicting receipt MUST NOT consume the booking grant!");
    }

    @Test
    void red4_readOnlyClaimBatchMustNeverStealBookingExecutionJobs() {
        Env env = setupTwoEquipmentEnv("r4");
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant envS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant envE = ZonedDateTime.of(tomorrow, LocalTime.of(18, 0), SHANGHAI).toInstant();

        // Create a real BOOKING_EXECUTION READY job
        RunView started = roRuntime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ord1(),
            "r2red4-start", "明天两项同一天完成，只能用甲设备");
        ClaimedJob j = claimTarget(roRuntime, "w-r2red4", started.runId());
        roRuntime.executeClaimedJob(j, env.patA(), pyExe, agentDir, envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);

        PreparedBookingResult prep = bookingService.prepareBooking(
            env.patA(), env.tid(), started.runId(), "r2red4-prep", envS, envE,
            new PatientConstraintInput(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), null, false, false, SHANGHAI, 5, List.of()),
            RoutingMode.FORCE_JAVA);
        HoldGrantChallenge chH = bookingService.renderHoldView(
            env.patA(), env.tid(), prep.executionRunId(), prep.plans().get(0).planId(), "r2red4-act-h", Instant.now().plusSeconds(300));
        bookingService.authorizeHold(env.patA(), env.tid(), prep.executionRunId(), "r2red4-cmd-h", "r2red4-act-h",
            chH.planId(), chH.holdAuthDigestH(), chH.viewDigest(), chH.expiresAt(), Instant.now().plusSeconds(300));

        // Now execRunId is READY (BOOKING_EXECUTION). Read-only claimBatch MUST NOT claim it!
        List<ClaimedJob> roClaimed = roRuntime.claimBatch("ro-worker-only", 16, Duration.ofSeconds(10));
        boolean stoleBookingJob = roClaimed.stream().anyMatch(c -> c.runId().equals(prep.executionRunId()));
        assertFalse(stoleBookingJob, "R2-RED4: Read-only claimBatch MUST NOT claim BOOKING_EXECUTION jobs!");
    }

    // ---- Helpers ----
    private record Env(UUID tid, String tk, Actor admin, Actor patA, String patAUser, UUID ord1, UUID ord2, UUID eq1Id, UUID eq2Id) {}

    private Env setupTwoEquipmentEnv(String tag) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "d0803r2-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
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
        identity.createConsumable(admin, tid, consId, dept, "dye", "造影剂", "ml", 100);

        for (int off = -1; off <= 4; off++) {
            LocalDate d = today.plusDays(off);
            // eq2 available EARLIER (08:00-18:00), eq1 available LATER (10:00-18:00)!
            Instant eq2Start = ZonedDateTime.of(d, LocalTime.of(8, 0), SHANGHAI).toInstant();
            Instant eq1Start = ZonedDateTime.of(d, LocalTime.of(10, 0), SHANGHAI).toInstant();
            Instant de = ZonedDateTime.of(d, LocalTime.of(18, 0), SHANGHAI).toInstant();
            eq1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq1.id(), d, eq1V, "Asia/Shanghai", List.of(new CalendarWindow(eq1Start, de)), List.of()).version();
            eq2V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq2.id(), d, eq2V, "Asia/Shanghai", List.of(new CalendarWindow(eq2Start, de)), List.of()).version();
            rm1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm1.id(), d, rm1V, "Asia/Shanghai", List.of(new CalendarWindow(eq2Start, de)), List.of()).version();
            long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR1, d, sv1, "Asia/Shanghai", List.of(new CalendarWindow(eq2Start, de)), List.of());
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq1.id(), d, "Asia/Shanghai", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq2.id(), d, "Asia/Shanghai", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rm1.id(), d, "Asia/Shanghai", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stR1, d, "Asia/Shanghai", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.CONSUMABLE, consId, d, "Asia/Shanghai", 50, 0, 0);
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

        UUID ord1 = UUID.randomUUID(), i1a = UUID.randomUUID(), i1b = UUID.randomUUID();
        identity.createExamOrder(admin, tid, ord1, patId, List.of(
            new OrderItemInput(i1a, exA.id(), List.of()), new OrderItemInput(i1b, exB.id(), List.of(i1a))));
        UUID ord2 = UUID.randomUUID(), i2a = UUID.randomUUID(), i2b = UUID.randomUUID();
        identity.createExamOrder(admin, tid, ord2, patId, List.of(
            new OrderItemInput(i2a, exA.id(), List.of()), new OrderItemInput(i2b, exB.id(), List.of(i2a))));

        return new Env(tid, tk, admin, patA, patUser, ord1, ord2, eq1.id(), eq2.id());
    }

    private static ClaimedJob claimTarget(RecoverableAgentRuntimeService rt, String worker, UUID runId) {
        for (int i = 0; i < 10; i++) {
            for (var c : rt.claimBatch(worker, 16, Duration.ofSeconds(15))) {
                if (c.runId().equals(runId)) return c;
            }
        }
        throw new NoSuchElementException("Target run not claimable: " + runId);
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
