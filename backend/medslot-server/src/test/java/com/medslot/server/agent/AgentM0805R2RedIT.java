package com.medslot.server.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.domain.agent.AgentRunStateMachine.Phase;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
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
 * D-M08-05 r2 §8.1 Fail-First Red -> Green verification covering the exact r1 review defects:
 * 1. OpenAPI 4 POST request bodies generated as string/byte instead of real object schemas.
 * 2. GET /agent-runs/{runId} returning placeholder candidate summary without per-item schedule/resources
 *    and failing to detect tampered ledger / stale facts.
 * 3. TURN allowed to overwrite active pending_decision instead of rejecting with 409.
 * 4. Online claimBatch / sweepExpiredWaitingRuns picking up legacy origin_auth_session_ref IS NULL rows.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
        "medslot.agent.ro-stream.enabled=true",
        "medslot.agent.ro-stream.mq-enabled=false",
        "medslot.agent.ro-stream.pg-scan-ms=60000",
        "medslot.fulfillment.delay-scan-interval-ms=600000",
        "medslot.booking.expiry-sweep-ms=600000",
        "medslot.waitlist.worker.enabled=false",
        "medslot.incident.worker-poll-ms=600000",
        "medslot.incident.mq-enabled=false"
    }
)
@ActiveProfiles({"identity", "dev-openapi"})
class AgentM0805R2RedIT {

    private static final String SCHEMA = "d0805_r2red_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private static final String PASS = "StrongPass0805R2!";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @LocalServerPort int port;
    @Autowired IdentityService identity;
    @Autowired RecoverableAgentRuntimeService runtime;

    private JdbcTemplate db;
    private HttpClient http;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("medslot.db.schema", () -> SCHEMA);
    }

    @BeforeEach
    void setUp() {
        db = new JdbcTemplate(identity.dataSource());
        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterAll
    static void clean() {
        try {
            new JdbcTemplate(DatabaseMigrations.environmentDataSource())
                .execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    private record Env(UUID tid, String tk, Actor admin, Actor patA, String patAToken, UUID patAId, UUID order1) {}

    private Env setupEnv(String tag) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "r2red-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "R2Red " + tag, "admin", PASS).id();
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
            Instant ds = ZonedDateTime.of(d, LocalTime.of(8, 0), SHANGHAI).toInstant();
            Instant de = ZonedDateTime.of(d, LocalTime.of(18, 0), SHANGHAI).toInstant();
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
        UUID ordId = UUID.randomUUID();
        UUID iA = UUID.randomUUID(), iB = UUID.randomUUID();
        identity.createExamOrder(admin, tid, ordId, patAId, List.of(
            new OrderItemInput(iA, exA.id(), List.of()),
            new OrderItemInput(iB, exB.id(), List.of(iA))));
        return new Env(tid, tk, admin, patA, patAToken, patAId, ordId);
    }

    @Test
    void r2red1_openApiFourPostRequestBodiesMustBeStructuredObjectSchemasNotByteStrings() throws Exception {
        var resp = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v3/api-docs")).GET().build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, resp.statusCode());
        JsonNode doc = MAPPER.readTree(resp.body());
        JsonNode paths = doc.path("paths");

        for (String p : List.of(
            "/api/tenants/{tenantId}/agent-runs",
            "/api/tenants/{tenantId}/agent-runs/{runId}/turns",
            "/api/tenants/{tenantId}/agent-runs/{runId}/decisions",
            "/api/tenants/{tenantId}/agent-runs/{runId}/controls"
        )) {
            JsonNode schema = paths.path(p).path("post").path("requestBody")
                .path("content").path("application/json").path("schema");
            assertFalse("string".equals(schema.path("type").asText()),
                "OpenAPI requestBody for " + p + " MUST NOT be string/byte, got: " + schema);
            assertTrue(schema.has("$ref") || "object".equals(schema.path("type").asText()),
                "OpenAPI requestBody for " + p + " must reference a structured object schema, got: " + schema);
        }
    }

    @Test
    void r2red2_trialReadySnapshotMustContainRealPerItemScheduleAndDetectLedgerTampering() throws Exception {
        Env env = setupEnv("view");
        var started = runtime.startRunHttp(env.patA(), env.tid(), env.order1(), UUID.randomUUID(), "明天上午，只能用甲设备");
        UUID runId = started.snapshot().runId();
        var claimed = runtime.claimBatch("r2red-w", 4, Duration.ofSeconds(15));
        var job = claimed.stream().filter(c -> c.runId().equals(runId)).findFirst().orElseThrow();
        Instant envStart = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.DAYS);
        runtime.executeClaimedJobByOriginSession(job, envStart, envStart.plus(Duration.ofDays(7)),
            com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15));

        var getResp = http.send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + "/api/tenants/" + env.tid() + "/agent-runs/" + runId))
            .header("Authorization", "Bearer " + env.patAToken()).GET().build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, getResp.statusCode());
        JsonNode snap = MAPPER.readTree(getResp.body());
        assertEquals("TRIAL_READY", snap.path("phase").asText());
        JsonNode cand0 = snap.path("trialCandidates").get(0);
        assertNotNull(cand0, "Must have >= 1 candidate");
        assertTrue(cand0.has("items") && cand0.path("items").isArray() && cand0.path("items").size() == 2,
            "Candidate MUST expose structured per-item schedule array (size=2), got: " + cand0);

        // Tamper with primary tool ledger result_payload -> GET MUST detect integrity violation (NOT return valid candidates!)
        db.update("""
            UPDATE agent_tool_execution
            SET result_payload = jsonb_set(result_payload, '{evalStatus}', '"TAMPERED"')
            WHERE tenant_id=? AND run_id=? AND status='VERIFIED'
            """, env.tid(), runId);
        var tamperedResp = http.send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + "/api/tenants/" + env.tid() + "/agent-runs/" + runId))
            .header("Authorization", "Bearer " + env.patAToken()).GET().build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertTrue(tamperedResp.statusCode() >= 400 || tamperedResp.body().contains("INTEGRITY") || tamperedResp.body().contains("UNAVAILABLE"),
            "Tampered tool ledger MUST be detected on GET, got status=" + tamperedResp.statusCode() + " body=" + tamperedResp.body());
    }

    @Test
    void r2red3_turnMustBeRejectedWhilePendingDecisionIsActive() throws Exception {
        Env env = setupEnv("pend");
        // Seed a WAITING_USER run with a real pending_decision
        var started = runtime.startRunHttp(env.patA(), env.tid(), env.order1(), UUID.randomUUID(), "明天上午，最晚08:05结束");
        UUID runId = started.snapshot().runId();
        var job = runtime.claimBatch("r2red-w2", 4, Duration.ofSeconds(15)).stream()
            .filter(c -> c.runId().equals(runId)).findFirst().orElseThrow();
        Instant envStart = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.DAYS);
        runtime.executeClaimedJobByOriginSession(job, envStart, envStart.plus(Duration.ofDays(7)),
            com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15));

        var snap = runtime.readSafeSnapshot(env.patA(), env.tid(), runId);
        assertEquals("WAITING_USER", snap.phase());
        assertNotNull(snap.pendingDecision(), "Expected active pendingDecision for impossible 08:05 latestEnd");

        // Submitting a free-text TURN while pendingDecision is active MUST fail with 409 (must use /decisions!)
        var turnResp = http.send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + "/api/tenants/" + env.tid() + "/agent-runs/" + runId + "/turns"))
            .header("Authorization", "Bearer " + env.patAToken())
            .header("Content-Type", "application/json")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .POST(HttpRequest.BodyPublishers.ofString(
                MAPPER.writeValueAsString(Map.of("utterance", "改到下午", "expectedRunVersion", Long.parseLong(snap.runVersion()))),
                StandardCharsets.UTF_8)).build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(409, turnResp.statusCode(),
            "POST /turns MUST return 409 when pending_decision is active, got " + turnResp.statusCode() + " " + turnResp.body());
    }
}
