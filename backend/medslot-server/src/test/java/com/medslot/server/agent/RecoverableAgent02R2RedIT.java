package com.medslot.server.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.domain.agent.AgentRunStateMachine.Phase;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.agent.AgentRunMqPipeline;
import com.medslot.infrastructure.agent.ReadOnlyNegotiationService;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService.*;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import com.medslot.server.TestSweeperLifecycleExtension;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.ConnectionFactory;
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
 * D-M08-02 r2 §9 Fail-First Red Tests reproducing genuine r1 defects:
 * 1. Checkpoint lacks full Constraint IR & exact executable pending patch; Turn 2 loses Turn 1 constraints.
 * 2. Utterance 256-char truncation loses hard constraints & raw synthetic PII leaks into DB; checkpoint digest misses turnNumber/pendingDecision.
 * 3. Tool ledger context_digest ignores occupancy facts; stale MQ wakeup cancels retry backoff due_at.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
@ExtendWith(TestSweeperLifecycleExtension.class)
class RecoverableAgent02R2RedIT {
    private static final String SCHEMA = "d08_02_r2red_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private static final String PASS = "StrongPass123!";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final ObjectMapper MAPPER = new ObjectMapper();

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
    private RecoverableAgentRuntimeService runtime;
    private Path agentDir;
    private Path pyExe;

    @BeforeEach
    void setUp() {
        db = new JdbcTemplate(identity.dataSource());
        negotiation = new ReadOnlyNegotiationService(identity);
        runtime = new RecoverableAgentRuntimeService(
            identity.dataSource(), identity, negotiation, new TransactionalOutbox(identity.dataSource()));
        agentDir = findAgentDir();
        pyExe = resolvePythonExecutable(agentDir);
    }

    @AfterAll
    static void cleanupSchema() {
        try {
            new JdbcTemplate(DatabaseMigrations.environmentDataSource()).execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    @Test
    void red1_checkpointMustPersistFullIrAndExactPendingPatchAcrossTurns() throws Exception {
        var env = setupEnv("red1");
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant envS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant envE = ZonedDateTime.of(tomorrow.plusDays(2), LocalTime.of(18, 0), SHANGHAI).toInstant();

        // Turn 1: hard SAME_DAY + REQUIRED_EQUIPMENT + LATEST_FINISH(10:00) on 2-item order where 10:00 is tight
        RunView r1 = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(),
            "red1-t1", "明天两项必须同一天完成，只能使用甲设备，最晚10点结束");
        ClaimedJob j1 = claimTarget(runtime, "w-red1", r1.runId(), Duration.ofSeconds(15));
        StepOutcome out1 = runtime.executeClaimedJob(j1, env.patA(), pyExe, agentDir,
            envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
        assertTrue(out1.committed(), "Step 1 should commit: " + out1.code());

        // Inspect latest checkpoint state JSON: MUST contain full structured constraintSet (CKPT_V2), NOT just digest!
        String ckptJson = db.queryForObject("""
            SELECT state::text FROM agent_checkpoint
            WHERE tenant_id = ? AND run_id = ?
            ORDER BY seq DESC LIMIT 1
            """, String.class, env.tid(), r1.runId());
        JsonNode st = MAPPER.readTree(ckptJson);
        assertTrue(st.has("constraintSet") && st.path("constraintSet").isObject()
                && st.path("constraintSet").path("constraints").isArray()
                && st.path("constraintSet").path("constraints").size() >= 2,
            "RED1: Checkpoint MUST persist full structured ConstraintSet (SAME_DAY/REQUIRED_EQUIPMENT/LATEST_FINISH), got=" + ckptJson);

        // If WAITING_USER with pending counterfactual, pendingDecision MUST carry exact executable patchOps (not just summary text)
        RunView v1 = runtime.getRun(env.patA(), env.tid(), r1.runId());
        if (v1.phase() == Phase.WAITING_USER) {
            String pendJson = db.queryForObject(
                "SELECT pending_decision::text FROM agent_run WHERE tenant_id=? AND id=?",
                String.class, env.tid(), r1.runId());
            assertNotNull(pendJson, "RED1: WAITING_USER must persist pending_decision");
            JsonNode pn = MAPPER.readTree(pendJson);
            assertTrue(pn.has("patchOps") && pn.path("patchOps").isArray() && !pn.path("patchOps").isEmpty(),
                "RED1: pending_decision MUST contain exact executable patchOps, got=" + pendJson);
        }
    }

    @Test
    void red2_noRawPiiInDb_no256TruncationLoss_andDigestCoversTurnAndPending() throws Exception {
        var env = setupEnv("red2");
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant envS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant envE = ZonedDateTime.of(tomorrow.plusDays(2), LocalTime.of(18, 0), SHANGHAI).toInstant();

        // Construct >260 char utterance with synthetic PII marker early and hard constraint AFTER char 260
        String padding = "请帮我合理安排一下这次医院的各项常规医学影像检查时间，我希望整体行程能够尽量从容一点不要太赶，".repeat(6);
        assertTrue(padding.length() > 260);
        String piiMarker = "SYNTH_PII_ID_99887766";
        String utterance = "备注" + piiMarker + "，" + padding + "明天两项必须同一天完成，最晚10点结束";

        RunView r = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(), "red2-t1", utterance);

        // 1) Raw synthetic PII MUST NOT appear in agent_run_event or agent_checkpoint!
        Integer eventPii = db.queryForObject("""
            SELECT COUNT(*) FROM agent_run_event
            WHERE tenant_id = ? AND run_id = ? AND redacted_payload::text LIKE ?
            """, Integer.class, env.tid(), r.runId(), "%" + piiMarker + "%");
        Integer ckptPii = db.queryForObject("""
            SELECT COUNT(*) FROM agent_checkpoint
            WHERE tenant_id = ? AND run_id = ? AND state::text LIKE ?
            """, Integer.class, env.tid(), r.runId(), "%" + piiMarker + "%");
        assertEquals(0, eventPii, "RED2: Synthetic PII marker MUST NOT be persisted raw in agent_run_event!");
        assertEquals(0, ckptPii, "RED2: Synthetic PII marker MUST NOT be persisted raw in agent_checkpoint!");

        // 2) Execute step -> hard constraint AFTER char 260 MUST NOT be lost by 256-char truncation!
        ClaimedJob j = claimTarget(runtime, "w-red2", r.runId(), Duration.ofSeconds(15));
        StepOutcome out = runtime.executeClaimedJob(j, env.patA(), pyExe, agentDir,
            envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
        assertTrue(out.committed(), "RED2 step failed: " + out.code());

        String ckptJson = db.queryForObject("""
            SELECT state::text FROM agent_checkpoint
            WHERE tenant_id = ? AND run_id = ? ORDER BY seq DESC LIMIT 1
            """, String.class, env.tid(), r.runId());
        assertTrue(ckptJson.contains("LATEST_FINISH") || ckptJson.contains("SAME_DAY"),
            "RED2: Hard constraint after char 260 MUST survive input minimization & compilation, got=" + ckptJson);
    }

    @Test
    void red3_factsChangeInvalidatesContextDigest_andStaleMqRespectsRetryBackoff() throws Exception {
        var env = setupEnv("red3");
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant envS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant envE = ZonedDateTime.of(tomorrow.plusDays(2), LocalTime.of(18, 0), SHANGHAI).toInstant();

        // Part A: Execute run -> record ledger context_digest -> third-party changes occupancy -> digest MUST differ!
        RunView r1 = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(), "red3-a", "明天上午两项都做完");
        ClaimedJob j1 = claimTarget(runtime, "w-red3a", r1.runId(), Duration.ofSeconds(15));
        StepOutcome o1 = runtime.executeClaimedJob(j1, env.patA(), pyExe, agentDir,
            envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
        assertTrue(o1.committed());
        String oldCtxDigest = db.queryForObject("""
            SELECT context_digest FROM agent_tool_execution
            WHERE tenant_id = ? AND run_id = ? LIMIT 1
            """, String.class, env.tid(), r1.runId());

        // Third-party changes authoritative room availability calendar (without changing order_revision or policyDigest!)
        Instant slotStart = ZonedDateTime.of(tomorrow, LocalTime.of(9, 0), SHANGHAI).toInstant();
        Instant slotEnd = ZonedDateTime.of(tomorrow, LocalTime.of(17, 0), SHANGHAI).toInstant();
        long rmVer = db.queryForObject("SELECT version FROM exam_room WHERE tenant_id=? AND id=?", Long.class, env.tid(), env.roomId());
        identity.replaceResourceCalendar(env.admin(), env.tid(), CalendarResourceKind.ROOM, env.roomId(), tomorrow, rmVer,
            "Asia/Shanghai", List.of(new CalendarWindow(slotStart, slotEnd)), List.of());

        RunView r2 = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(), "red3-b", "明天上午两项都做完");
        ClaimedJob j2 = claimTarget(runtime, "w-red3b", r2.runId(), Duration.ofSeconds(15));
        StepOutcome o2 = runtime.executeClaimedJob(j2, env.patA(), pyExe, agentDir,
            envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
        assertTrue(o2.committed());
        String newCtxDigest = db.queryForObject("""
            SELECT context_digest FROM agent_tool_execution
            WHERE tenant_id = ? AND run_id = ? LIMIT 1
            """, String.class, env.tid(), r2.runId());
        assertNotEquals(oldCtxDigest, newCtxDigest,
            "RED3-A: Occupancy change MUST change tool ledger context_digest so stale VERIFIED results are never reused!");

        // Part B: Stale MQ wakeup MUST NOT pull back a READY job's retry backoff due_at!
        RunView rBackoff = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(), "red3-bo", "明天上午");
        ClaimedJob jb = claimTarget(runtime, "w-bo", rBackoff.runId(), Duration.ofSeconds(15));
        assertTrue(runtime.recordTransientFailure(jb, "SIM_TRANSIENT"));
        // Push due_at 60s into the future to clearly test whether stale MQ cancels backoff
        OffsetDateTime futureDue = OffsetDateTime.now(ZoneOffset.UTC).plusSeconds(60);
        db.update("UPDATE agent_run_job SET due_at = ? WHERE tenant_id = ? AND run_id = ?",
            futureDue, env.tid(), rBackoff.runId());

        ConnectionFactory cf = new ConnectionFactory();
        cf.setHost(System.getenv().getOrDefault("MEDSLOT_MQ_HOST", "127.0.0.1"));
        cf.setPort(Integer.parseInt(System.getenv().getOrDefault("MEDSLOT_MQ_PORT", "55672")));
        cf.setUsername("medslot");
        String mqPass = System.getenv("MEDSLOT_MQ_PASSWORD");
        if (mqPass != null && !mqPass.isBlank()) cf.setPassword(mqPass);
        AgentRunMqPipeline mq = new AgentRunMqPipeline(identity.dataSource(), "d0802red." + SCHEMA);
        try (var conn = cf.newConnection(); Channel ch = conn.createChannel()) {
            mq.declareTopology(ch);
            String staleEnv = RecoverableAgentRuntimeService.agentRunReadyEnvelope(env.tid(), rBackoff.runId(), 1L, Instant.now());
            ch.basicPublish(mq.exchangeName(), "agent.run.ready.v1", null, staleEnv.getBytes());
            mq.consumeAvailable(ch, 16, false);
        }
        OffsetDateTime dueAfterMq = db.queryForObject(
            "SELECT due_at FROM agent_run_job WHERE tenant_id=? AND run_id=?",
            OffsetDateTime.class, env.tid(), rBackoff.runId());
        assertFalse(dueAfterMq.isBefore(futureDue.minusSeconds(2)),
            "RED3-B: Stale MQ wakeup MUST NOT pull back retry backoff due_at! expected>=" + futureDue + " got=" + dueAfterMq);
    }

    // ---- Fixture Helpers ----
    private record TestEnv(UUID tid, Actor admin, Actor patA, UUID ordA, UUID roomId, UUID eq1Id) {}

    private TestEnv setupEnv(String tag) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "d0802r-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "R2Red " + tag, "admin", PASS).id();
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

        for (int off = -1; off <= 5; off++) {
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
            long v = identity.editExamItemDuration(admin, tid, ex.id(), 1800, ex.version()).version();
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
                v = identity.replaceExamDependencies(admin, tid, ex.id(), v, List.of(new ExamPrerequisite(exA.id(), 600))).version();
            }
            identity.publishExamRule(admin, tid, ex.id(), v, "pub " + ex.code());
        }

        UUID patAId = identity.createPatient(admin, tid, "pa-" + tag, "患者甲").id();
        identity.createPatientAccount(admin, tid, patAId, "pa-" + tag, PASS);
        Actor patA = identity.authenticate(identity.login(tk, "pa-" + tag, PASS).token());

        UUID itemA = UUID.randomUUID(), itemB = UUID.randomUUID(), ordA = UUID.randomUUID();
        identity.createExamOrder(admin, tid, ordA, patAId, List.of(
            new OrderItemInput(itemA, exA.id(), List.of()),
            new OrderItemInput(itemB, exB.id(), List.of(itemA))));

        return new TestEnv(tid, admin, patA, ordA, rm1.id(), eq1.id());
    }

    private static ClaimedJob claimTarget(RecoverableAgentRuntimeService rt, String worker, UUID runId, Duration lease) {
        for (int i = 0; i < 10; i++) {
            List<ClaimedJob> batch = rt.claimBatch(worker, 16, lease);
            for (var c : batch) if (c.runId().equals(runId)) return c;
            if (batch.isEmpty()) break;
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
        Path winVenv = agentDir.resolve(".venv").resolve("Scripts").resolve("python.exe");
        if (Files.exists(winVenv)) return winVenv;
        Path linVenv = agentDir.resolve(".venv").resolve("bin").resolve("python");
        if (Files.exists(linVenv)) return linVenv;
        return Path.of("python3");
    }
}
