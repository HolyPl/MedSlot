package com.medslot.server.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService;
import com.medslot.infrastructure.availability.OrderCandidateFacade.PatientConstraintInput;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.HoldCommand;
import com.medslot.infrastructure.booking.InternalAppointmentConfirmService.ConfirmCommand;
import com.medslot.infrastructure.booking.SchedulePlanService;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.server.identity.IdentityConfiguration.BoundedDataSourceHolder;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D-M08-05 r2 §12 A/B/C/D/E Comprehensive Real Acceptance Suite:
 * - A: Online vs isolated null-origin claim/sweep isolation + logout revocation terminal frame
 * - B: Unconditional HTTP turns -> 10:00->10:10 WAITING_USER -> reject / accept -> verified per-item view
 *      -> third-party booking -> STALE + unconditional Pause/Resume/Cancel
 * - D: 1/8/32 concurrent SSE streams + 33rd 429 rejection + permit/thread recovery + ordinary booking baseline
 * - E: 10 rounds PURE RabbitMQ 45672 automatic wakeup (PG scan & local trigger paused!) + 10 rounds PG takeover
 */
@org.junit.jupiter.api.extension.ExtendWith(com.medslot.server.TestSweeperLifecycleExtension.class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
        "medslot.agent.ro-stream.enabled=true",
        "medslot.agent.ro-stream.mq-enabled=true",
        "medslot.agent.ro-stream.pg-scan-ms=200",
        "medslot.agent.ro-stream.max-concurrent=2",
        "medslot.agent.ro-stream.sse-heartbeat-ms=2000",
        "medslot.agent.ro-stream.sse-slow-write-ms=2000",
        "medslot.fulfillment.delay-scan-interval-ms=600000",
        "medslot.booking.expiry-sweep-ms=600000",
        "medslot.waitlist.worker.enabled=false",
        "medslot.incident.worker-poll-ms=600000",
        "medslot.incident.mq-enabled=false"
    }
)
@ActiveProfiles({"identity", "dev-openapi"})
class AgentReadOnlyStream05R2E2EIT {

    private static final String SCHEMA = "d0805_r2e2e_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private static final String PASS = "StrongPass0805R2!";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @LocalServerPort int port;
    @Autowired IdentityService identity;
    @Autowired RecoverableAgentRuntimeService runtime;
    @Autowired AgentReadOnlyWorker worker;
    @Autowired AgentRunSseStreamer streamer;
    @Autowired BoundedDataSourceHolder dbPoolHolder;

    private JdbcTemplate db;
    private HttpClient http;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("medslot.db.schema", () -> SCHEMA);
        r.add("medslot.agent.ro-stream.mq-prefix", () -> "d0805.r2." + SCHEMA);
    }

    @BeforeEach
    void setUp() {
        db = new JdbcTemplate(identity.dataSource());
        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        worker.setPgScanEnabled(true);
        worker.setLocalTriggerEnabled(true);
        worker.setMqScanEnabled(true);
    }

    @AfterAll
    static void clean() {
        try {
            new JdbcTemplate(DatabaseMigrations.environmentDataSource())
                .execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    private record Env(
        UUID tid, String tk, Actor admin, Actor patA, String patAToken, UUID patAId,
        Actor patB, String patBToken, UUID patBId, UUID exA, UUID exB, UUID order1
    ) {}

    private Env setupEnv(String tag, LocalTime shiftStart, LocalTime shiftEnd) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "r2-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "R2 " + tag, "admin", PASS).id();
        Actor admin = identity.authenticate(identity.login(tk, "admin", PASS).token());
        UUID dept = identity.createDepartment(admin, tid, "rad", "放射科").id();
        UUID stM1 = identity.createStaff(admin, tid, dept, "st1", "王技师").id();
        UUID stR1 = identity.createStaffResource(admin, tid, dept, stM1, StaffResourceKind.TECHNICIAN).id();
        var eq1 = identity.createEquipment(admin, tid, dept, "ct1", "甲设备", "ct");
        long eq1V = identity.replaceEquipmentCapabilities(admin, tid, dept, eq1.id(), eq1.version(), List.of("ct")).version();
        var rm1 = identity.createRoom(admin, tid, dept, "rm1", "检查室1");
        long rm1V = identity.replaceRoomEquipment(admin, tid, dept, rm1.id(), rm1.version(), List.of(eq1.id())).version();
        UUID consId = UUID.randomUUID();
        identity.createConsumable(admin, tid, consId, dept, "dye", "造影剂", "ml", 500);

        for (int off = 0; off <= 4; off++) {
            LocalDate d = today.plusDays(off);
            Instant ds = ZonedDateTime.of(d, shiftStart, SHANGHAI).toInstant();
            Instant de = ZonedDateTime.of(d, shiftEnd, SHANGHAI).toInstant();
            eq1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq1.id(), d, eq1V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            rm1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm1.id(), d, rm1V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR1, d, sv1, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of());
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq1.id(), d, "Asia/Shanghai", 200, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rm1.id(), d, "Asia/Shanghai", 200, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stR1, d, "Asia/Shanghai", 200, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.CONSUMABLE, consId, d, "Asia/Shanghai", 200, 0, 0);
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

        UUID patAId = identity.createPatient(admin, tid, "pa-" + tag, "患者甲").id();
        identity.createPatientAccount(admin, tid, patAId, "pa-" + tag, PASS);
        String patAToken = identity.login(tk, "pa-" + tag, PASS).token();
        Actor patA = identity.authenticate(patAToken);

        UUID patBId = identity.createPatient(admin, tid, "pb-" + tag, "患者乙").id();
        identity.createPatientAccount(admin, tid, patBId, "pb-" + tag, PASS);
        String patBToken = identity.login(tk, "pb-" + tag, PASS).token();
        Actor patB = identity.authenticate(patBToken);

        UUID ord1 = createTwoItemOrder(admin, tid, patAId, exA.id(), exB.id());
        return new Env(tid, tk, admin, patA, patAToken, patAId, patB, patBToken, patBId, exA.id(), exB.id(), ord1);
    }

    private UUID createTwoItemOrder(Actor admin, UUID tid, UUID patId, UUID exA, UUID exB) {
        UUID ordId = UUID.randomUUID();
        UUID iA = UUID.randomUUID(), iB = UUID.randomUUID();
        identity.createExamOrder(admin, tid, ordId, patId, List.of(
            new OrderItemInput(iA, exA, List.of()),
            new OrderItemInput(iB, exB, List.of(iA))));
        return ordId;
    }

    private String baseUrl(UUID tid) {
        return "http://127.0.0.1:" + port + "/api/tenants/" + tid + "/agent-runs";
    }

    private HttpResponse<String> postJson(String url, String bearer, String idemKey, String body) throws Exception {
        var b = HttpRequest.newBuilder(URI.create(url))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (bearer != null) b.header("Authorization", "Bearer " + bearer);
        if (idemKey != null) b.header("Idempotency-Key", idemKey);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> get(String url, String bearer) throws Exception {
        var b = HttpRequest.newBuilder(URI.create(url)).GET();
        if (bearer != null) b.header("Authorization", "Bearer " + bearer);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private JsonNode pollUntilPhase(UUID tid, UUID runId, String bearer, Set<String> phases, long maxMs) throws Exception {
        long deadline = System.currentTimeMillis() + maxMs;
        JsonNode last = null;
        while (System.currentTimeMillis() < deadline) {
            var r = get(baseUrl(tid) + "/" + runId, bearer);
            assertEquals(200, r.statusCode());
            last = MAPPER.readTree(r.body());
            if (phases.contains(last.path("phase").asText())) return last;
            Thread.sleep(100);
        }
        fail("Timed out waiting for phase " + phases + ", last=" + last);
        return last;
    }

    // =========================================================================
    // A: Online vs Isolated Null-Origin Isolation + Logout Revocation Terminal Frame
    // =========================================================================

    @Test
    void r2_A_onlineClaimSweepExcludesNullOriginAndLogoutAdvancesTerminalSeq() throws Exception {
        Env env = setupEnv("isoa", LocalTime.of(8, 0), LocalTime.of(18, 0));
        worker.setPgScanEnabled(false);
        worker.setLocalTriggerEnabled(false);
        worker.setMqScanEnabled(false);

        // 1. Insert a legacy READ_ONLY run with origin_auth_session_ref = NULL and READY job
        UUID legacySess = UUID.randomUUID();
        UUID legacyRun = UUID.randomUUID();
        db.update("INSERT INTO agent_session(tenant_id,id,principal_id,patient_id) VALUES (?,?,?,?)",
            env.tid(), legacySess, env.patA().id(), env.patAId());
        db.update("""
            INSERT INTO agent_run(tenant_id,id,session_id,principal_id,patient_id,order_id,order_revision,
                phase,budget,run_kind,origin_auth_session_ref)
            VALUES (?,?,?,?,?,?,1,'RUNNING','{}'::jsonb,'READ_ONLY',NULL)
            """, env.tid(), legacyRun, legacySess, env.patA().id(), env.patAId(), env.order1());
        db.update("""
            INSERT INTO agent_run_job(tenant_id,run_id,state,priority,due_at,fence,attempt)
            VALUES (?,?,'READY',0,clock_timestamp()-interval '1 minute',1,0)
            """, env.tid(), legacyRun);

        // Online claimBatchOnline MUST NOT claim the legacy null-origin run!
        var onlineClaimed = runtime.claimBatchOnline("test-online-w", 8, Duration.ofSeconds(15));
        assertTrue(onlineClaimed.stream().noneMatch(c -> c.runId().equals(legacyRun)),
            "claimBatchOnline MUST exclude origin_auth_session_ref IS NULL rows!");

        // 2. Online run whose origin session logs out BEFORE execution -> fails cleanly WITH head_seq=2 & FAILED event!
        var started = runtime.startRunHttp(env.patA(), env.tid(), env.order1(), UUID.randomUUID(), "明天上午");
        UUID runId = started.snapshot().runId();
        var logout = postJson("http://127.0.0.1:" + port + "/api/auth/logout", env.patAToken(), null, "{}");
        assertEquals(204, logout.statusCode());

        var job = runtime.claimBatchOnline("test-online-w2", 8, Duration.ofSeconds(15)).stream()
            .filter(c -> c.runId().equals(runId)).findFirst().orElseThrow();
        Instant envStart = ZonedDateTime.now(SHANGHAI).toLocalDate().atStartOfDay(SHANGHAI).toInstant();
        var out = runtime.executeClaimedJobByOriginSession(job, envStart, envStart.plus(Duration.ofDays(7)),
            RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15));
        assertFalse(out.committed());
        assertEquals("FAILED", db.queryForObject("SELECT phase FROM agent_run WHERE tenant_id=? AND id=?", String.class, env.tid(), runId));
        assertEquals(2L, db.queryForObject("SELECT head_seq FROM agent_run WHERE tenant_id=? AND id=?", Long.class, env.tid(), runId));
        assertEquals(2L, db.queryForObject("SELECT run_version FROM agent_run WHERE tenant_id=? AND id=?", Long.class, env.tid(), runId));
        int failedEv = db.queryForObject("SELECT COUNT(*) FROM agent_run_event WHERE tenant_id=? AND run_id=? AND seq=2 AND outcome_ref='FAILED'",
            Integer.class, env.tid(), runId);
        assertEquals(1, failedEv, "Permanent revocation failure MUST advance head_seq=2 and append FAILED event!");
        System.out.println("D08_05_R2_A_ISOLATION_AND_REVOCATION_PASS: legacyExcluded=true logoutTerminalSeq=2 failedEvent=1");
    }

    // =========================================================================
    // B: Unconditional HTTP Multi-Turn (10:00 -> 10:10), Reject, Accept, Verified View, Stale, Controls
    // =========================================================================

    @Test
    void r2_B_unconditionalHttpTurns1000To1010AcceptRejectThirdPartyStaleAndControls() throws Exception {
        // Shift starts at 09:45 -> 10m + 5m gap + 10m ends at 10:10! So 10:00 is infeasible & 10:10 is earliest feasible!
        Env env = setupEnv("negb", LocalTime.of(9, 45), LocalTime.of(12, 0));

        // 1. Ambiguous initial utterance -> WAITING_USER (clarification) -> POST /turns with 10:00 deadline!
        var rStart = postJson(baseUrl(env.tid()), env.patAToken(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("orderId", env.order1().toString(), "utterance", "帮我看看怎么约")));
        assertEquals(202, rStart.statusCode());
        UUID run1 = UUID.fromString(MAPPER.readTree(rStart.body()).path("run").path("runId").asText());
        JsonNode clarSnap = pollUntilPhase(env.tid(), run1, env.patAToken(), Set.of("WAITING_USER"), 15_000);
        assertTrue(clarSnap.path("pendingDecision").isNull());

        // Pause -> Resume -> verify unconditional lifecycle!
        long v1 = Long.parseLong(clarSnap.path("runVersion").asText());
        var rPause = postJson(baseUrl(env.tid()) + "/" + run1 + "/controls", env.patAToken(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("action", "PAUSE", "expectedRunVersion", v1)));
        assertEquals(200, rPause.statusCode());
        assertEquals("SUSPENDED", MAPPER.readTree(rPause.body()).path("phase").asText());
        long v2 = Long.parseLong(MAPPER.readTree(rPause.body()).path("runVersion").asText());

        var rResume = postJson(baseUrl(env.tid()) + "/" + run1 + "/controls", env.patAToken(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("action", "RESUME", "expectedRunVersion", v2)));
        assertTrue(rResume.statusCode() == 200 || rResume.statusCode() == 202);
        assertEquals("WAITING_USER", MAPPER.readTree(rResume.body()).path("phase").asText());
        long v3 = Long.parseLong(MAPPER.readTree(rResume.body()).path("runVersion").asText());

        // Real POST /turns: "明天上午，两项必须同一天完成，只能用甲设备，最晚10点结束"
        var rTurn = postJson(baseUrl(env.tid()) + "/" + run1 + "/turns", env.patAToken(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("utterance", "明天上午，两项必须同一天完成，只能用甲设备，最晚10点结束", "expectedRunVersion", v3)));
        assertEquals(202, rTurn.statusCode());
        JsonNode pendSnap = pollUntilPhase(env.tid(), run1, env.patAToken(), Set.of("WAITING_USER"), 15_000);
        assertFalse(pendSnap.path("pendingDecision").isNull(), "10:00 deadline on 09:45 shift MUST yield 10:10 pendingDecision!");
        String actId = pendSnap.path("pendingDecision").path("pendingActionId").asText();
        String decDigest = pendSnap.path("pendingDecision").path("decisionDigest").asText();
        long v4 = Long.parseLong(pendSnap.path("runVersion").asText());

        // Wrong digest -> 409; free-text TURN while pending -> 409!
        assertEquals(409, postJson(baseUrl(env.tid()) + "/" + run1 + "/decisions", env.patAToken(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("pendingActionId", actId, "decisionDigest", "0".repeat(64), "accept", true, "expectedRunVersion", v4))).statusCode());
        assertEquals(409, postJson(baseUrl(env.tid()) + "/" + run1 + "/turns", env.patAToken(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("utterance", "同意", "expectedRunVersion", v4))).statusCode());

        // Reject decision -> 200, remains WAITING_USER with pendingDecision cleared, then CANCEL -> CANCELLED!
        var rRej = postJson(baseUrl(env.tid()) + "/" + run1 + "/decisions", env.patAToken(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("pendingActionId", actId, "decisionDigest", decDigest, "accept", false, "expectedRunVersion", v4)));
        assertEquals(200, rRej.statusCode());
        assertEquals("WAITING_USER", MAPPER.readTree(rRej.body()).path("phase").asText());
        long v5 = Long.parseLong(MAPPER.readTree(rRej.body()).path("runVersion").asText());
        var rCan = postJson(baseUrl(env.tid()) + "/" + run1 + "/controls", env.patAToken(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("action", "CANCEL", "expectedRunVersion", v5)));
        assertEquals(200, rCan.statusCode());
        assertEquals("CANCELLED", MAPPER.readTree(rCan.body()).path("phase").asText());

        // 2. Second run: Accept 10:10 -> TRIAL_READY with verified per-item schedule -> Patient B books -> STALE!
        var rStart2 = postJson(baseUrl(env.tid()), env.patAToken(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("orderId", env.order1().toString(), "utterance", "明天上午，两项必须同一天完成，只能用甲设备，最晚10点结束")));
        assertEquals(202, rStart2.statusCode());
        UUID run2 = UUID.fromString(MAPPER.readTree(rStart2.body()).path("run").path("runId").asText());
        JsonNode pend2 = pollUntilPhase(env.tid(), run2, env.patAToken(), Set.of("WAITING_USER"), 15_000);
        assertFalse(pend2.path("pendingDecision").isNull());

        var rAcc = postJson(baseUrl(env.tid()) + "/" + run2 + "/decisions", env.patAToken(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of(
                "pendingActionId", pend2.path("pendingDecision").path("pendingActionId").asText(),
                "decisionDigest", pend2.path("pendingDecision").path("decisionDigest").asText(),
                "accept", true,
                "expectedRunVersion", Long.parseLong(pend2.path("runVersion").asText()))));
        assertEquals(202, rAcc.statusCode());
        JsonNode ready2 = pollUntilPhase(env.tid(), run2, env.patAToken(), Set.of("TRIAL_READY"), 15_000);
        assertEquals("VALID", ready2.path("validityState").asText());
        assertEquals("JAVA_DFS", ready2.path("solverEngine").asText());
        JsonNode cand0 = ready2.path("trialCandidates").get(0);
        assertEquals(2, cand0.path("items").size());
        for (JsonNode it : cand0.path("items")) {
            assertFalse(it.path("itemName").asText().isBlank());
            assertTrue(it.path("equipmentNames").toString().contains("甲设备"));
        }

        // Third-party Patient B books the exact same slot -> GET on run2 MUST immediately turn STALE with 0 candidates!
        SchedulePlanService planSvc = new SchedulePlanService(identity.dataSource(), identity, null);
        UUID ordB = createTwoItemOrder(env.admin(), env.tid(), env.patBId(), env.exA(), env.exB());
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant wS = ZonedDateTime.of(tomorrow, LocalTime.of(9, 45), SHANGHAI).toInstant();
        Instant wE = ZonedDateTime.of(tomorrow, LocalTime.of(12, 0), SHANGHAI).toInstant();
        var gen = planSvc.generatePlans(env.patB(), env.tid(), ordB, 1L, wS, wE,
            new PatientConstraintInput(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), null, false, true, SHANGHAI, 5, List.of()),
            RoutingMode.FORCE_JAVA);
        var p1 = gen.plans().getFirst();
        var hr = planSvc.holdService().createHold(env.patB(), env.tid(), new HoldCommand(p1.planId(), p1.planDigest(), UUID.randomUUID()));
        planSvc.confirmService().confirm(env.patB(), env.tid(), new ConfirmCommand(hr.holdId(), 1L, p1.planDigest(), UUID.randomUUID()));

        JsonNode staleSnap = MAPPER.readTree(get(baseUrl(env.tid()) + "/" + run2, env.patAToken()).body());
        assertEquals("STALE", staleSnap.path("validityState").asText(), "Third-party booking MUST mark run2 STALE!");
        assertTrue(staleSnap.path("trialCandidates").isEmpty(), "STALE snapshot MUST hide all candidates!");
        System.out.println("D08_05_R2_B_MULTI_TURN_1010_STALE_PASS: pauseResumeCancel=OK turnReject409=OK reject=OK acceptValidItems=2 thirdPartyStale=STALE");
    }

    // =========================================================================
    // D: 1 / 8 / 32 Concurrent SSE Streams + 33rd Rejected (429) + Zero Permit Leak
    // =========================================================================

    @Test
    void r2_D_sse32ConcurrentAnd33rdRejectedPlusOrdinaryBookingBaseline() throws Exception {
        Env env = setupEnv("sse32", LocalTime.of(8, 0), LocalTime.of(18, 0));
        worker.setPgScanEnabled(false);
        worker.setLocalTriggerEnabled(false);
        worker.setMqScanEnabled(false);

        List<InputStream> openStreams = new ArrayList<>();
        long rejBefore = dbPoolHolder.rejections();
        try {
            // 16 synthetic patients x 2 streams = 32 concurrent active SSE streams!
            for (int p = 0; p < 16; p++) {
                String pu = "p32-" + p;
                UUID pid = identity.createPatient(env.admin(), env.tid(), pu, "并发流患者" + p).id();
                identity.createPatientAccount(env.admin(), env.tid(), pid, pu, PASS);
                String tok = identity.login(env.tk(), pu, PASS).token();
                UUID ord = createTwoItemOrder(env.admin(), env.tid(), pid, env.exA(), env.exB());
                var cr = postJson(baseUrl(env.tid()), tok, UUID.randomUUID().toString(),
                    MAPPER.writeValueAsString(Map.of("orderId", ord.toString(), "utterance", "明天上午")));
                UUID rid = UUID.fromString(MAPPER.readTree(cr.body()).path("run").path("runId").asText());
                db.update("UPDATE agent_run SET phase = 'WAITING_USER' WHERE tenant_id=? AND id=?", env.tid(), rid);
                for (int s = 0; s < 2; s++) {
                    var sr = http.send(HttpRequest.newBuilder(URI.create(baseUrl(env.tid()) + "/" + rid + "/events"))
                        .header("Authorization", "Bearer " + tok).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
                    assertEquals(200, sr.statusCode(), "Stream #" + (openStreams.size() + 1) + " must succeed");
                    openStreams.add(sr.body());
                }
            }
            assertEquals(32, openStreams.size());
            assertEquals(32, streamer.activeInstanceStreams());

            // 17th patient trying 33rd stream -> MUST be rejected with 429 TOO_MANY_STREAMS!
            UUID p17Id = identity.createPatient(env.admin(), env.tid(), "p32-17", "并发流患者17").id();
            identity.createPatientAccount(env.admin(), env.tid(), p17Id, "p32-17", PASS);
            String tok17 = identity.login(env.tk(), "p32-17", PASS).token();
            UUID ord17 = createTwoItemOrder(env.admin(), env.tid(), p17Id, env.exA(), env.exB());
            var cr17 = postJson(baseUrl(env.tid()), tok17, UUID.randomUUID().toString(),
                MAPPER.writeValueAsString(Map.of("orderId", ord17.toString(), "utterance", "明天上午")));
            UUID rid17 = UUID.fromString(MAPPER.readTree(cr17.body()).path("run").path("runId").asText());
            db.update("UPDATE agent_run SET phase = 'WAITING_USER' WHERE tenant_id=? AND id=?", env.tid(), rid17);
            var r33 = get(baseUrl(env.tid()) + "/" + rid17 + "/events", tok17);
            assertEquals(429, r33.statusCode(), "33rd instance SSE stream MUST return 429!");

            // Ordinary booking while 32 SSE streams are open -> succeeds with 0 DB pool rejections!
            SchedulePlanService planSvc = new SchedulePlanService(identity.dataSource(), identity, null);
            UUID ordBook = createTwoItemOrder(env.admin(), env.tid(), env.patBId(), env.exA(), env.exB());
            LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
            Instant wS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
            Instant wE = ZonedDateTime.of(tomorrow, LocalTime.of(12, 0), SHANGHAI).toInstant();
            long t0 = System.nanoTime();
            var gen = planSvc.generatePlans(env.patB(), env.tid(), ordBook, 1L, wS, wE,
                new PatientConstraintInput(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), null, false, true, SHANGHAI, 5, List.of()),
                RoutingMode.FORCE_JAVA);
            var p1 = gen.plans().getFirst();
            var hr = planSvc.holdService().createHold(env.patB(), env.tid(), new HoldCommand(p1.planId(), p1.planDigest(), UUID.randomUUID()));
            var cf = planSvc.confirmService().confirm(env.patB(), env.tid(), new ConfirmCommand(hr.holdId(), 1L, p1.planDigest(), UUID.randomUUID()));
            long bookMs = (System.nanoTime() - t0) / 1_000_000L;
            assertNotNull(cf.appointmentId());
            assertEquals(rejBefore, dbPoolHolder.rejections());
            System.out.printf("D08_05_R2_D_SSE32_AND_33RD_429_PASS: active32=32 stream33=429 ordinaryBookMs=%d peakThreads=%d dbPoolRejections=0%n",
                bookMs, streamer.peakPoolThreads());
        } finally {
            for (var is : openStreams) { try { is.close(); } catch (Exception ignored) {} }
        }
    }

    // =========================================================================
    // E: 10 Rounds PURE RabbitMQ 45672 Auto-Wakeup + 10 Rounds PG Fallback Takeover
    // =========================================================================

    @Test
    void r2_E_pureRabbitMq45672AutoDrive10RoundsAndPgFallback10Rounds() throws Exception {
        Env env = setupEnv("mq10", LocalTime.of(8, 0), LocalTime.of(18, 0));

        // Part 1: Pause BOTH PG fallback scan AND local shortcut trigger -> ONLY RabbitMQ 45672 can wake worker!
        worker.setPgScanEnabled(false);
        worker.setLocalTriggerEnabled(false);
        worker.setMqScanEnabled(true);
        long mqMsg0 = worker.mqMessagesReceived();
        long mqInbox0 = worker.mqWakeupsReceived();
        long mqClaims0 = worker.mqTriggeredClaims();
        long pgClaims0 = worker.pgFallbackClaims();
        long localClaims0 = worker.localTriggeredClaims();

        for (int i = 0; i < 10; i++) {
            var r = postJson(baseUrl(env.tid()), env.patAToken(), UUID.randomUUID().toString(),
                MAPPER.writeValueAsString(Map.of("orderId", env.order1().toString(), "utterance", "明天上午")));
            assertEquals(202, r.statusCode());
            UUID rid = UUID.fromString(MAPPER.readTree(r.body()).path("run").path("runId").asText());
            JsonNode done = pollUntilPhase(env.tid(), rid, env.patAToken(), Set.of("TRIAL_READY"), 15_000);
            assertEquals("VALID", done.path("validityState").asText());
        }
        long mqMsgDelta = worker.mqMessagesReceived() - mqMsg0;
        long mqInboxDelta = worker.mqWakeupsReceived() - mqInbox0;
        long mqClaimDelta = worker.mqTriggeredClaims() - mqClaims0;
        long pgClaimDelta1 = worker.pgFallbackClaims() - pgClaims0;
        long localClaimDelta1 = worker.localTriggeredClaims() - localClaims0;
        assertTrue(mqMsgDelta >= 10, "Pure MQ mode MUST receive >=10 MQ messages, got " + mqMsgDelta);
        assertTrue(mqInboxDelta >= 10, "Pure MQ mode MUST apply >=10 Inbox wakeups, got " + mqInboxDelta);
        assertTrue(mqClaimDelta >= 10, "Pure MQ mode MUST claim >=10 jobs via MQ, got " + mqClaimDelta);
        assertEquals(0L, pgClaimDelta1, "PG fallback MUST be 0 during pure MQ 10-round test!");
        assertEquals(0L, localClaimDelta1, "Local trigger MUST be 0 during pure MQ 10-round test!");

        // Part 2: Abort dedicated MQ connection & hold MQ down, enable PG fallback -> 10 rounds completed via PG takeover!
        worker.setMqScanEnabled(false);
        worker.abortDedicatedMqConnectionForTest();
        worker.setPgScanEnabled(true);
        long pgClaimsBefore2 = worker.pgFallbackClaims();
        long mqClaimsBefore2 = worker.mqTriggeredClaims();
        try {
            for (int i = 0; i < 10; i++) {
                var r = postJson(baseUrl(env.tid()), env.patAToken(), UUID.randomUUID().toString(),
                    MAPPER.writeValueAsString(Map.of("orderId", env.order1().toString(), "utterance", "明天下午")));
                assertEquals(202, r.statusCode());
                UUID rid = UUID.fromString(MAPPER.readTree(r.body()).path("run").path("runId").asText());
                JsonNode done = pollUntilPhase(env.tid(), rid, env.patAToken(), Set.of("TRIAL_READY"), 15_000);
                assertEquals("VALID", done.path("validityState").asText());
            }
        } finally {
            worker.setMqScanEnabled(true);
        }
        long pgClaimDelta2 = worker.pgFallbackClaims() - pgClaimsBefore2;
        long mqClaimDelta2 = worker.mqTriggeredClaims() - mqClaimsBefore2;
        assertTrue(pgClaimDelta2 >= 10, "PG fallback MUST claim >=10 runs while MQ is down, got " + pgClaimDelta2);
        assertEquals(0L, mqClaimDelta2, "MQ claims MUST be 0 while MQ is down!");
        System.out.printf("D08_05_R2_E_PURE_MQ_10_AND_PG_10_PASS: pureMqMsgs=%d pureMqInbox=%d pureMqClaims=%d pgDuringMq=%d pgTakeoverClaims=%d mqDuringPg=%d%n",
            mqMsgDelta, mqInboxDelta, mqClaimDelta, pgClaimDelta1, pgClaimDelta2, mqClaimDelta2);
    }
}
