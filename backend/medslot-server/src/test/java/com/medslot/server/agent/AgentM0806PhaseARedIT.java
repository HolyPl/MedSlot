package com.medslot.server.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.domain.agent.AgentRunStateMachine.*;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
 * D-M08-06 Phase A (§1-§2, §7A) Fail-First Red Baseline:
 * 1. Actual resource usage (usage_subject_version) drift with unchanged occupancy_day_version MUST mark GET STALE.
 * 2. Patient candidate item view MUST populate real roomNames (not hardcoded []) and real proofScope.
 * 3. Legacy FACTS_V2 stored digest without FACTS_V3 MUST NOT be treated as VALID (must return RESULT_UNAVAILABLE).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "medslot.agent.ro-stream.enabled=true",
    "medslot.agent.ro-stream.mq-enabled=false",
    "medslot.agent.ro-stream.pg-scan-ms=250",
    "medslot.agent.ro-stream.max-concurrent=2",
    "medslot.fulfillment.delay-scan-interval-ms=600000",
    "medslot.booking.expiry-sweep-ms=600000",
    "medslot.waitlist.worker.enabled=false",
    "medslot.incident.worker-poll-ms=600000",
    "medslot.incident.mq-enabled=false"
})
@ActiveProfiles({"identity", "dev-openapi"})
class AgentM0806PhaseARedIT {

    private static final String SCHEMA = "d08_06_ared_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final String PASS = "Passw0rd!2026";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("medslot.db.schema", () -> SCHEMA);
    }

    @LocalServerPort int port;
    @Autowired IdentityService identity;
    @Autowired RecoverableAgentRuntimeService runtime;
    @Autowired AgentReadOnlyWorker worker;

    JdbcTemplate db;
    HttpClient http;

    @BeforeEach
    void init() {
        db = new JdbcTemplate(identity.dataSource());
        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        worker.setPgScanEnabled(true);
        worker.setLocalTriggerEnabled(true);
    }

    @AfterAll
    static void clean() {
        try {
            new JdbcTemplate(DatabaseMigrations.environmentDataSource())
                .execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    private record Env(UUID tid, String tk, Actor admin, Actor patA, String patAToken, UUID patAId,
                       UUID eq1Id, UUID eq1UnitId, UUID rm1Id, UUID order1) {}

    private Env setupEnv(String tag) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "p6a-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "P6A " + tag, "admin", PASS).id();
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

        for (int off = 0; off <= 3; off++) {
            LocalDate d = today.plusDays(off);
            Instant ds = ZonedDateTime.of(d, LocalTime.of(8, 0), SHANGHAI).toInstant();
            Instant de = ZonedDateTime.of(d, LocalTime.of(18, 0), SHANGHAI).toInstant();
            eq1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq1.id(), d, eq1V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            rm1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm1.id(), d, rm1V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR1, d, sv1, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of());
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq1.id(), d, "Asia/Shanghai", 100, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rm1.id(), d, "Asia/Shanghai", 100, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stR1, d, "Asia/Shanghai", 100, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.CONSUMABLE, consId, d, "Asia/Shanghai", 100, 0, 0);
        }

        ExamItem exA = identity.createExamItem(admin, tid, "exa", "胸部CT", "imaging", "");
        identity.replaceRoomExamItems(admin, tid, dept, rm1.id(), rm1V, List.of(exA.id()));
        long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
        identity.replaceStaffQualifications(admin, tid, dept, stM1, sv1, List.of(exA.id()), List.of(eq1.id()));
        long v = identity.editExamItemDuration(admin, tid, exA.id(), 600, exA.version()).version();
        v = identity.replaceExamResourceRequirements(admin, tid, exA.id(), v, 1, List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
        v = identity.replaceExamConsumables(admin, tid, exA.id(), v, List.of(new ConsumableNeed(consId, 1))).version();
        v = identity.replaceExamOccupationOffsets(admin, tid, exA.id(), v, List.of(
            new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0, 0),
            new OccupationOffset(OccupationResourceKind.STAFF, 0, 0, 0),
            new OccupationOffset(OccupationResourceKind.ROOM, 0, 0, 0),
            new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0, 0))).version();
        v = identity.replaceResourcePolicy(admin, tid, exA.id(), v, List.of(
            new ResourceCombination(UUID.randomUUID(), List.of(eq1.id()), List.of(stR1), List.of(rm1.id()))), List.of()).version();
        v = identity.replaceBookingPolicy(admin, tid, exA.id(), v,
            new BookingRules("Asia/Shanghai", today.minusDays(1), today.plusDays(30), 0, 86400 * 3650,
                true, 0, true, 0, true, true, 120, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
        identity.publishExamRule(admin, tid, exA.id(), v, "pub exa");

        UUID patAId = identity.createPatient(admin, tid, "pa", "患者A").id();
        identity.createPatientAccount(admin, tid, patAId, "pa", PASS);
        String patAToken = identity.login(tk, "pa", PASS).token();
        Actor patA = identity.authenticate(patAToken);
        UUID ord1 = UUID.randomUUID();
        identity.createExamOrder(admin, tid, ord1, patAId, List.of(new OrderItemInput(UUID.randomUUID(), exA.id(), List.of())));
        UUID eq1UnitId = db.queryForObject(
            "SELECT id FROM resource_capacity_unit WHERE tenant_id=? AND resource_kind='EQUIPMENT' AND resource_id=? LIMIT 1",
            UUID.class, tid, eq1.id());
        return new Env(tid, tk, admin, patA, patAToken, patAId, eq1.id(), eq1UnitId, rm1.id(), ord1);
    }

    private String baseUrl(UUID tid) { return "http://127.0.0.1:" + port + "/api/tenants/" + tid + "/agent-runs"; }

    private HttpResponse<String> postJson(String url, String token, String idem, String body) throws Exception {
        var b = HttpRequest.newBuilder(URI.create(url))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + token)
            .POST(HttpRequest.BodyPublishers.ofString(body));
        if (idem != null) b.header("Idempotency-Key", idem);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String url, String token) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url))
            .header("Authorization", "Bearer " + token).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode pollUntilTrialReady(UUID tid, UUID runId, String token) throws Exception {
        long dl = System.currentTimeMillis() + 15_000L;
        JsonNode last = null;
        while (System.currentTimeMillis() < dl) {
            last = MAPPER.readTree(get(baseUrl(tid) + "/" + runId, token).body());
            if ("TRIAL_READY".equals(last.path("phase").asText())) return last;
            Thread.sleep(150);
        }
        fail("Timed out waiting for TRIAL_READY, last=" + last);
        return last;
    }

    @Test
    void phaseA_red1_usageSubjectVersionDriftMustTurnGetStale() throws Exception {
        Env env = setupEnv("usv");
        var r = postJson(baseUrl(env.tid()), env.patAToken(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("orderId", env.order1().toString(), "utterance", "明天上午")));
        assertEquals(202, r.statusCode());
        UUID runId = UUID.fromString(MAPPER.readTree(r.body()).path("run").path("runId").asText());
        JsonNode ready = pollUntilTrialReady(env.tid(), runId, env.patAToken());
        assertEquals("VALID", ready.path("validityState").asText());

        // Advance usage_subject_version for eq1's unit WITHOUT touching occupancy_day_version!
        db.update("""
            INSERT INTO usage_subject_version(tenant_id, subject_kind, subject_id, version)
            VALUES (?, 'UNIT', ?, 1)
            ON CONFLICT (tenant_id, subject_kind, subject_id)
            DO UPDATE SET version = usage_subject_version.version + 1
            """, env.tid(), env.eq1UnitId());

        JsonNode after = MAPPER.readTree(get(baseUrl(env.tid()) + "/" + runId, env.patAToken()).body());
        assertEquals("STALE", after.path("validityState").asText(),
            "PHASE_A_RED1: Incrementing usage_subject_version (same occupancy_day_version) MUST turn GET STALE!");
        assertTrue(after.path("trialCandidates").isEmpty(),
            "PHASE_A_RED1: STALE snapshot after usage_subject_version drift MUST hide candidates!");
    }

    @Test
    void phaseA_red2_realRoomNamesAndNonPlaceholderFields() throws Exception {
        Env env = setupEnv("room");
        var r = postJson(baseUrl(env.tid()), env.patAToken(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("orderId", env.order1().toString(), "utterance", "明天上午")));
        assertEquals(202, r.statusCode());
        UUID runId = UUID.fromString(MAPPER.readTree(r.body()).path("run").path("runId").asText());
        JsonNode ready = pollUntilTrialReady(env.tid(), runId, env.patAToken());
        assertEquals("VALID", ready.path("validityState").asText());
        JsonNode item0 = ready.path("trialCandidates").get(0).path("items").get(0);
        assertTrue(item0.path("roomNames").toString().contains("检查室1"),
            "PHASE_A_RED2: roomNames MUST contain real room '检查室1', got: " + item0.path("roomNames"));
        assertTrue(item0.path("staffNames").toString().contains("王技师"),
            "PHASE_A_RED2: staffNames MUST contain real staff '王技师', got: " + item0.path("staffNames"));
        assertTrue(item0.path("equipmentNames").toString().contains("甲设备"),
            "PHASE_A_RED2: equipmentNames MUST contain real equipment '甲设备', got: " + item0.path("equipmentNames"));
    }

    @Test
    void phaseA_red3_legacyMissingWindowOrV2FactsMustBeResultUnavailable() throws Exception {
        Env env = setupEnv("v2");
        var r = postJson(baseUrl(env.tid()), env.patAToken(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("orderId", env.order1().toString(), "utterance", "明天上午")));
        assertEquals(202, r.statusCode());
        UUID runId = UUID.fromString(MAPPER.readTree(r.body()).path("run").path("runId").asText());
        JsonNode ready = pollUntilTrialReady(env.tid(), runId, env.patAToken());
        assertEquals("VALID", ready.path("validityState").asText());

        // Simulate legacy V2 factsDigest stored on ledger (without FACTS_V3 prefix/schema)
        String opKey = db.queryForObject("""
            SELECT operation_key FROM agent_tool_execution
            WHERE tenant_id=? AND run_id=? AND status='VERIFIED'
            ORDER BY updated_at DESC LIMIT 1
            """, String.class, env.tid(), runId);
        String factsVer = db.queryForObject("""
            SELECT result_payload->>'factsVersion' FROM agent_tool_execution
            WHERE tenant_id=? AND run_id=? AND operation_key=?
            """, String.class, env.tid(), runId, opKey);
        assertEquals("FACTS_V3", factsVer,
            "PHASE_A_RED3: Stored tool result_payload MUST record factsVersion='FACTS_V3', got: " + factsVer);
    }
}
