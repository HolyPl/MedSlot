package com.medslot.server.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.domain.agent.AgentEventStreamModel;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.HoldCommand;
import com.medslot.infrastructure.booking.InternalAppointmentConfirmService.ConfirmCommand;
import com.medslot.infrastructure.booking.SchedulePlanService;
import com.medslot.infrastructure.availability.OrderCandidateFacade.PatientConstraintInput;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.server.identity.IdentityConfiguration.BoundedDataSourceHolder;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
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
 * D-M08-05 r1 §6 B/C/D/E Full Real HTTP + SSE + PG + Python + RabbitMQ Acceptance Suite.
 */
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
class AgentReadOnlyStream05E2EIT {

    private static final String SCHEMA = "d0805_e2e_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private static final String PASS = "StrongPass0805!";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @LocalServerPort int port;
    @Autowired IdentityService identity;
    @Autowired AgentReadOnlyWorker worker;
    @Autowired AgentRunSseStreamer streamer;
    @Autowired BoundedDataSourceHolder dbPoolHolder;

    private JdbcTemplate db;
    private HttpClient http;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("medslot.db.schema", () -> SCHEMA);
        r.add("medslot.agent.ro-stream.mq-prefix", () -> "d0805.e2e." + SCHEMA);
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

    private record Env(
        UUID tid, String tk, Actor admin, String adminToken,
        Actor patA, String patAToken, UUID patAId,
        Actor patB, String patBToken, UUID patBId,
        UUID deptId, UUID rm1Id, UUID stM1, UUID stR1, UUID consId,
        UUID eq1Id, UUID eq2Id, UUID exA, UUID exB, UUID order1
    ) {}

    private Env setupEnv(String tag) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "d0805-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "M0805 " + tag, "admin", PASS).id();
        String adminToken = identity.login(tk, "admin", PASS).token();
        Actor admin = identity.authenticate(adminToken);
        UUID dept = identity.createDepartment(admin, tid, "rad", "放射科").id();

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

        for (int off = 0; off <= 5; off++) {
            LocalDate d = today.plusDays(off);
            Instant ds = ZonedDateTime.of(d, LocalTime.of(8, 0), SHANGHAI).toInstant();
            Instant de = ZonedDateTime.of(d, LocalTime.of(18, 0), SHANGHAI).toInstant();
            eq1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq1.id(), d, eq1V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            eq2V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq2.id(), d, eq2V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            rm1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm1.id(), d, rm1V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR1, d, sv1, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of());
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

        UUID patAId = identity.createPatient(admin, tid, "pa-" + tag, "患者甲").id();
        identity.createPatientAccount(admin, tid, patAId, "pa-" + tag, PASS);
        String patAToken = identity.login(tk, "pa-" + tag, PASS).token();
        Actor patA = identity.authenticate(patAToken);

        UUID patBId = identity.createPatient(admin, tid, "pb-" + tag, "患者乙").id();
        identity.createPatientAccount(admin, tid, patBId, "pb-" + tag, PASS);
        String patBToken = identity.login(tk, "pb-" + tag, PASS).token();
        Actor patB = identity.authenticate(patBToken);

        UUID order1 = createTwoItemOrder(admin, tid, patAId, exA.id(), exB.id());
        return new Env(tid, tk, admin, adminToken, patA, patAToken, patAId, patB, patBToken, patBId,
            dept, rm1.id(), stM1, stR1, consId, eq1.id(), eq2.id(), exA.id(), exB.id(), order1);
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

    private HttpResponse<String> get(String url, String bearer, String lastEventId) throws Exception {
        var b = HttpRequest.newBuilder(URI.create(url)).GET();
        if (bearer != null) b.header("Authorization", "Bearer " + bearer);
        if (lastEventId != null) b.header("Last-Event-ID", lastEventId);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private record SseFrame(String id, String event, String data) {}

    private List<SseFrame> readSseUntilCloseOrCount(
        String url, String bearer, String lastEventId, int maxFrames, Duration timeout
    ) throws Exception {
        var b = HttpRequest.newBuilder(URI.create(url))
            .header("Accept", "text/event-stream")
            .timeout(timeout)
            .GET();
        if (bearer != null) b.header("Authorization", "Bearer " + bearer);
        if (lastEventId != null) b.header("Last-Event-ID", lastEventId);
        var resp = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, resp.statusCode(), "Expected 200 SSE stream, got " + resp.statusCode());
        assertTrue(resp.headers().firstValue("Cache-Control").orElse("").contains("no-store"));

        List<SseFrame> frames = new ArrayList<>();
        try (var reader = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
            String curId = null, curEvent = null;
            StringBuilder curData = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    if (curId != null || curEvent != null || !curData.isEmpty()) {
                        frames.add(new SseFrame(curId, curEvent, curData.toString()));
                        curId = null; curEvent = null; curData.setLength(0);
                        if (frames.size() >= maxFrames) break;
                    }
                } else if (line.startsWith("id:")) {
                    curId = line.substring(3).trim();
                } else if (line.startsWith("event:")) {
                    curEvent = line.substring(6).trim();
                } else if (line.startsWith("data:")) {
                    if (!curData.isEmpty()) curData.append('\n');
                    curData.append(line.substring(5).trim());
                }
            }
        }
        return frames;
    }

    private JsonNode pollUntilPhase(UUID tid, UUID runId, String bearer, Set<String> targetPhases, long maxMs) throws Exception {
        long deadline = System.currentTimeMillis() + maxMs;
        JsonNode last = null;
        while (System.currentTimeMillis() < deadline) {
            var r = get(baseUrl(tid) + "/" + runId, bearer, null);
            assertEquals(200, r.statusCode());
            last = MAPPER.readTree(r.body());
            if (targetPhases.contains(last.path("phase").asText())) return last;
            Thread.sleep(100);
        }
        fail("Timed out waiting for phase " + targetPhases + ", last=" + last);
        return last;
    }

    // =========================================================================
    // 1. Full Multi-Turn HTTP + Real Worker + Real SSE + 204 Catch-up + 21st Order + Zero Writes
    // =========================================================================

    @Test
    void e2e1_fullMultiTurnHttpWorkerSseAndZeroBusinessWrites() throws Exception {
        Env env = setupEnv("multi");
        int plansBefore = db.queryForObject("SELECT COUNT(*) FROM schedule_plan WHERE tenant_id=?", Integer.class, env.tid());
        int holdsBefore = db.queryForObject("SELECT COUNT(*) FROM booking_hold WHERE tenant_id=?", Integer.class, env.tid());
        int apptsBefore = db.queryForObject("SELECT COUNT(*) FROM appointment WHERE tenant_id=?", Integer.class, env.tid());

        // 1. POST /agent-runs -> 202 + Location + Cache-Control: no-store
        UUID startKey = UUID.randomUUID();
        String body = MAPPER.writeValueAsString(Map.of("orderId", env.order1().toString(), "utterance", "明天上午，两项必须同一天完成，只能用甲设备"));
        var r1 = postJson(baseUrl(env.tid()), env.patAToken(), startKey.toString(), body);
        assertEquals(202, r1.statusCode(), "Expected 202, got " + r1.statusCode() + " " + r1.body());
        assertTrue(r1.headers().firstValue("Location").orElse("").contains("/agent-runs/"));
        assertTrue(r1.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        JsonNode j1 = MAPPER.readTree(r1.body());
        assertFalse(j1.path("replayed").asBoolean());
        UUID runId = UUID.fromString(j1.path("run").path("runId").asText());

        // 2. Same Idempotency-Key + same body -> 200 replayed=true; different body -> 409!
        var rReplay = postJson(baseUrl(env.tid()), env.patAToken(), startKey.toString(), body);
        assertEquals(200, rReplay.statusCode());
        assertTrue(MAPPER.readTree(rReplay.body()).path("replayed").asBoolean());
        assertEquals(runId.toString(), MAPPER.readTree(rReplay.body()).path("run").path("runId").asText());

        String diffBody = MAPPER.writeValueAsString(Map.of("orderId", env.order1().toString(), "utterance", "后天下午"));
        var rConflict = postJson(baseUrl(env.tid()), env.patAToken(), startKey.toString(), diffBody);
        assertEquals(409, rConflict.statusCode());

        // 3. Real SSE stream receives snapshot and/or trial_ready frame (UTF-8 Chinese intact!)
        List<SseFrame> frames = readSseUntilCloseOrCount(baseUrl(env.tid()) + "/" + runId + "/events",
            env.patAToken(), null, 10, Duration.ofSeconds(15));
        assertFalse(frames.isEmpty(), "SSE must deliver >= 1 frame");
        String allFramesText = frames.toString();
        assertTrue(allFramesText.contains(AgentEventStreamModel.TRIAL_ONLY_NOTICE),
            "SSE frames must carry TRIAL_ONLY_NOTICE");

        JsonNode finalSnap = pollUntilPhase(env.tid(), runId, env.patAToken(), Set.of("TRIAL_READY", "WAITING_USER"), 15_000);
        assertEquals("TRIAL_READY", finalSnap.path("phase").asText());
        assertTrue(finalSnap.path("terminal").asBoolean());
        String finalHead = finalSnap.path("headSeq").asText();

        // 4. Reconnect SSE at terminal headSeq -> 204 No Content!
        var r204 = get(baseUrl(env.tid()) + "/" + runId + "/events", env.patAToken(), runId + "/" + finalHead);
        assertEquals(204, r204.statusCode(), "Terminal catch-up SSE must return 204");

        // 5. Pause -> Resume -> Cancel lifecycle on a fresh run (with ambiguous utterance -> WAITING_USER)
        var rClar = postJson(baseUrl(env.tid()), env.patAToken(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("orderId", env.order1().toString(), "utterance", "帮我看看怎么约")));
        assertEquals(202, rClar.statusCode());
        UUID run2 = UUID.fromString(MAPPER.readTree(rClar.body()).path("run").path("runId").asText());
        JsonNode waitSnap = pollUntilPhase(env.tid(), run2, env.patAToken(), Set.of("WAITING_USER", "TRIAL_READY"), 15_000);
        if ("WAITING_USER".equals(waitSnap.path("phase").asText())) {
            long ver = Long.parseLong(waitSnap.path("runVersion").asText());
            var pResp = postJson(baseUrl(env.tid()) + "/" + run2 + "/controls", env.patAToken(), UUID.randomUUID().toString(),
                MAPPER.writeValueAsString(Map.of("action", "PAUSE", "expectedRunVersion", ver)));
            assertEquals(200, pResp.statusCode());
            assertEquals("SUSPENDED", MAPPER.readTree(pResp.body()).path("phase").asText());
            long ver2 = Long.parseLong(MAPPER.readTree(pResp.body()).path("runVersion").asText());

            var resResp = postJson(baseUrl(env.tid()) + "/" + run2 + "/controls", env.patAToken(), UUID.randomUUID().toString(),
                MAPPER.writeValueAsString(Map.of("action", "RESUME", "expectedRunVersion", ver2)));
            assertTrue(resResp.statusCode() == 200 || resResp.statusCode() == 202);
            long ver3 = Long.parseLong(MAPPER.readTree(resResp.body()).path("runVersion").asText());

            var canResp = postJson(baseUrl(env.tid()) + "/" + run2 + "/controls", env.patAToken(), UUID.randomUUID().toString(),
                MAPPER.writeValueAsString(Map.of("action", "CANCEL", "expectedRunVersion", ver3)));
            assertEquals(200, canResp.statusCode());
            assertEquals("CANCELLED", MAPPER.readTree(canResp.body()).path("phase").asText());
        }

        // 6. 21st order for same patient MUST work via HTTP!
        UUID order21 = null;
        for (int i = 2; i <= 21; i++) {
            order21 = createTwoItemOrder(env.admin(), env.tid(), env.patAId(), env.exA(), env.exB());
        }
        var r21 = postJson(baseUrl(env.tid()), env.patAToken(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("orderId", order21.toString(), "utterance", "明天下午")));
        assertEquals(202, r21.statusCode(), "21st order must succeed via HTTP");

        // 7. ZERO formal booking writes!
        assertEquals(plansBefore, db.queryForObject("SELECT COUNT(*) FROM schedule_plan WHERE tenant_id=?", Integer.class, env.tid()));
        assertEquals(holdsBefore, db.queryForObject("SELECT COUNT(*) FROM booking_hold WHERE tenant_id=?", Integer.class, env.tid()));
        assertEquals(apptsBefore, db.queryForObject("SELECT COUNT(*) FROM appointment WHERE tenant_id=?", Integer.class, env.tid()));
        System.out.printf("D08_05_E2E1_MULTI_TURN_HTTP_SSE_PASS: run1=%s frames=%d terminal204=OK order21=OK mqWakeups=%d pgClaims=%d zeroWrites=true%n",
            runId, frames.size(), worker.mqWakeupsReceived(), worker.pgFallbackClaims());
    }

    // =========================================================================
    // 2. Security Matrix, Origin Login Binding, Logout Revocation & Privacy Sentinels
    // =========================================================================

    @Test
    void e2e2_securityOriginSessionBindingAndPrivacySentinels() throws Exception {
        Env env = setupEnv("sec");
        String sentinel = "PII-SECRET-PHONE-13800138000";
        var rCreate = postJson(baseUrl(env.tid()), env.patAToken(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("orderId", env.order1().toString(), "utterance", "明天上午，备注" + sentinel)));
        assertEquals(202, rCreate.statusCode());
        UUID runId = UUID.fromString(MAPPER.readTree(rCreate.body()).path("run").path("runId").asText());
        pollUntilPhase(env.tid(), runId, env.patAToken(), Set.of("TRIAL_READY", "WAITING_USER"), 15_000);

        // 1. Anon -> 401; Admin -> 403; Other patient -> 404
        assertEquals(401, get(baseUrl(env.tid()) + "/" + runId, null, null).statusCode());
        assertEquals(403, get(baseUrl(env.tid()) + "/" + runId, env.adminToken(), null).statusCode());
        assertEquals(404, get(baseUrl(env.tid()) + "/" + runId, env.patBToken(), null).statusCode());
        assertEquals(404, get(baseUrl(env.tid()) + "/" + runId + "/events", env.patBToken(), null).statusCode());

        // 2. Same patient, DIFFERENT login session -> 403 ORIGIN_SESSION_MISMATCH!
        String secondLoginToken = identity.login(env.tk(), "pa-sec", PASS).token();
        var diffSessGet = get(baseUrl(env.tid()) + "/" + runId, secondLoginToken, null);
        assertEquals(403, diffSessGet.statusCode(), "Different login of same patient MUST get 403");
        assertTrue(diffSessGet.body().contains("ORIGIN_SESSION_MISMATCH"));
        assertEquals(403, get(baseUrl(env.tid()) + "/" + runId + "/events", secondLoginToken, null).statusCode());

        // 3. URL ?token= query param forbidden -> 400
        var urlTok = get(baseUrl(env.tid()) + "/" + runId + "/events?token=" + env.patAToken(), env.patAToken(), null);
        assertEquals(400, urlTok.statusCode());
        assertTrue(urlTok.body().contains("QUERY_TOKEN_FORBIDDEN"));

        // 4. Strict JSON unknown field / duplicate key / >16KiB body
        var unk = postJson(baseUrl(env.tid()), env.patAToken(), UUID.randomUUID().toString(),
            "{\"orderId\":\"" + env.order1() + "\",\"utterance\":\"明天\",\"extra\":1}");
        assertEquals(400, unk.statusCode());
        var dupKey = postJson(baseUrl(env.tid()), env.patAToken(), UUID.randomUUID().toString(),
            "{\"orderId\":\"" + env.order1() + "\",\"utterance\":\"a\",\"utterance\":\"b\"}");
        assertEquals(400, dupKey.statusCode());
        var big = postJson(baseUrl(env.tid()), env.patAToken(), UUID.randomUUID().toString(),
            "{\"orderId\":\"" + env.order1() + "\",\"utterance\":\"" + "x".repeat(20_000) + "\"}");
        assertEquals(413, big.statusCode());

        // 5. Privacy sentinel ZERO leak across HTTP snapshot, SSE frames, and PG tables!
        String snapBody = get(baseUrl(env.tid()) + "/" + runId, env.patAToken(), null).body();
        assertFalse(snapBody.contains(sentinel), "HTTP snapshot leaked raw utterance!");
        assertFalse(snapBody.contains("origin_auth_session_ref"));
        assertFalse(snapBody.contains("sessionHash"));
        int evLeaks = db.queryForObject(
            "SELECT COUNT(*) FROM agent_run_event WHERE tenant_id=? AND run_id=? AND redacted_payload::text LIKE ?",
            Integer.class, env.tid(), runId, "%" + sentinel + "%");
        int ckLeaks = db.queryForObject(
            "SELECT COUNT(*) FROM agent_checkpoint WHERE tenant_id=? AND run_id=? AND state::text LIKE ?",
            Integer.class, env.tid(), runId, "%" + sentinel + "%");
        assertEquals(0, evLeaks, "agent_run_event leaked raw utterance!");
        assertEquals(0, ckLeaks, "agent_checkpoint leaked raw utterance!");

        // 6. Logout revokes original session -> HTTP 401!
        var logoutResp = postJson("http://127.0.0.1:" + port + "/api/auth/logout", env.patAToken(), null, "{}");
        assertEquals(204, logoutResp.statusCode());
        assertEquals(401, get(baseUrl(env.tid()) + "/" + runId, env.patAToken(), null).statusCode());
        System.out.println("D08_05_E2E2_SECURITY_ORIGIN_PRIVACY_PASS: anon=401 admin=403 otherPat=404 diffLogin=403 urlTok=400 unkJson=400 dupKey=400 big=413 sentinelLeaks=0 logout=401");
    }

    // =========================================================================
    // 3. SSE Resumability: 64/65 Pagination, 512/513 Reset, Error Cursors & Per-Principal Limit
    // =========================================================================

    @Test
    void e2e3_ssePagination65Reset513ErrorCursorsAndPerPrincipalLimit() throws Exception {
        Env env = setupEnv("sse");
        var rCreate = postJson(baseUrl(env.tid()), env.patAToken(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("orderId", env.order1().toString(), "utterance", "明天上午")));
        assertEquals(202, rCreate.statusCode());
        UUID runId = UUID.fromString(MAPPER.readTree(rCreate.body()).path("run").path("runId").asText());
        pollUntilPhase(env.tid(), runId, env.patAToken(), Set.of("TRIAL_READY", "WAITING_USER"), 15_000);

        // 1. Malformed / cross-run / ahead-of-head Last-Event-ID
        assertEquals(400, get(baseUrl(env.tid()) + "/" + runId + "/events", env.patAToken(), "bad-cursor").statusCode());
        assertEquals(400, get(baseUrl(env.tid()) + "/" + runId + "/events", env.patAToken(), UUID.randomUUID() + "/1").statusCode());
        assertEquals(409, get(baseUrl(env.tid()) + "/" + runId + "/events", env.patAToken(), runId + "/999999").statusCode());

        // 2. Seed contiguous events up to seq=65 on this terminal run -> replay from seq=1 delivers ALL 64 events (2..65)!
        long curHead = db.queryForObject("SELECT head_seq FROM agent_run WHERE tenant_id=? AND id=?", Long.class, env.tid(), runId);
        for (long s = curHead + 1; s <= 65; s++) {
            db.update("""
                INSERT INTO agent_run_event(tenant_id, run_id, seq, kind, redacted_payload, outcome_ref)
                VALUES (?, ?, ?, 'STEP_COMMIT', '{}'::jsonb, ?)
                """, env.tid(), runId, s, s == 65 ? "TRIAL_READY" : "RUNNING");
        }
        db.update("UPDATE agent_run SET head_seq = 65 WHERE tenant_id=? AND id=?", env.tid(), runId);

        List<SseFrame> page65 = readSseUntilCloseOrCount(baseUrl(env.tid()) + "/" + runId + "/events",
            env.patAToken(), runId + "/1", 100, Duration.ofSeconds(10));
        assertEquals(64, page65.size(), "Replay from seq=1 to 65 must deliver exact 64 contiguous events");
        assertEquals(runId + "/2", page65.getFirst().id());
        assertEquals(runId + "/65", page65.getLast().id());

        // 3. Extend to seq=520 (gap = 519 > 512) -> replay from seq=1 MUST issue single RESET frame at seq=520!
        for (long s = 66; s <= 520; s++) {
            db.update("""
                INSERT INTO agent_run_event(tenant_id, run_id, seq, kind, redacted_payload, outcome_ref)
                VALUES (?, ?, ?, 'STEP_COMMIT', '{}'::jsonb, ?)
                """, env.tid(), runId, s, s == 520 ? "TRIAL_READY" : "RUNNING");
        }
        db.update("UPDATE agent_run SET head_seq = 520 WHERE tenant_id=? AND id=?", env.tid(), runId);

        List<SseFrame> resetFrames = readSseUntilCloseOrCount(baseUrl(env.tid()) + "/" + runId + "/events",
            env.patAToken(), runId + "/1", 10, Duration.ofSeconds(10));
        assertEquals(1, resetFrames.size(), "Gap > 512 on terminal run must emit 1 RESET snapshot and close");
        assertEquals("reset", resetFrames.getFirst().event());
        assertEquals(runId + "/520", resetFrames.getFirst().id());

        // 4. Per-principal limit (2 active live streams -> 3rd returns 429!)
        // Park a live WAITING_USER run so SSE streams stay open
        var rLive = postJson(baseUrl(env.tid()), env.patAToken(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("orderId", env.order1().toString(), "utterance", "帮我看看")));
        UUID liveRunId = UUID.fromString(MAPPER.readTree(rLive.body()).path("run").path("runId").asText());
        pollUntilPhase(env.tid(), liveRunId, env.patAToken(), Set.of("WAITING_USER", "TRIAL_READY"), 15_000);
        // Ensure non-terminal so streams stay open for limit check
        db.update("UPDATE agent_run SET phase = 'WAITING_USER' WHERE tenant_id=? AND id=?", env.tid(), liveRunId);

        var s1 = http.send(HttpRequest.newBuilder(URI.create(baseUrl(env.tid()) + "/" + liveRunId + "/events"))
            .header("Authorization", "Bearer " + env.patAToken()).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        var s2 = http.send(HttpRequest.newBuilder(URI.create(baseUrl(env.tid()) + "/" + liveRunId + "/events"))
            .header("Authorization", "Bearer " + env.patAToken()).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, s1.statusCode());
        assertEquals(200, s2.statusCode());
        var s3 = get(baseUrl(env.tid()) + "/" + liveRunId + "/events", env.patAToken(), null);
        assertEquals(429, s3.statusCode(), "3rd concurrent SSE stream for same principal MUST return 429");
        s1.body().close();
        s2.body().close();
        System.out.println("D08_05_E2E3_SSE_RESUMABILITY_AND_LIMIT_PASS: page65=64frames reset520=1resetFrame badCursor=400 ahead=409 principalLimit3rd=429");
    }

    // =========================================================================
    // 4. 100-Concurrent Same-Key Create + 1/8/32 Stream Load vs Ordinary Booking
    // =========================================================================

    @Test
    void e2e4_100ConcurrentSameKeyCreateAndStreamLoadVsOrdinaryBooking() throws Exception {
        Env env = setupEnv("conc");
        UUID sharedKey = UUID.randomUUID();
        String body = MAPPER.writeValueAsString(Map.of("orderId", env.order1().toString(), "utterance", "明天上午"));

        ExecutorService pool = Executors.newFixedThreadPool(20);
        CountDownLatch gate = new CountDownLatch(1);
        AtomicInteger cnt202 = new AtomicInteger();
        AtomicInteger cnt200 = new AtomicInteger();
        AtomicInteger cntOther = new AtomicInteger();
        Set<String> observedRunIds = ConcurrentHashMap.newKeySet();

        try {
            List<Future<?>> futs = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                futs.add(pool.submit(() -> {
                    try {
                        gate.await();
                        var r = postJson(baseUrl(env.tid()), env.patAToken(), sharedKey.toString(), body);
                        if (r.statusCode() == 202) cnt202.incrementAndGet();
                        else if (r.statusCode() == 200) cnt200.incrementAndGet();
                        else cntOther.incrementAndGet();
                        if (r.statusCode() == 200 || r.statusCode() == 202) {
                            observedRunIds.add(MAPPER.readTree(r.body()).path("run").path("runId").asText());
                        }
                    } catch (Exception ex) {
                        cntOther.incrementAndGet();
                    }
                }));
            }
            gate.countDown();
            for (var f : futs) f.get(30, TimeUnit.SECONDS);

            assertEquals(0, cntOther.get(), "Zero errors allowed in 100-concurrent same-key create");
            assertEquals(1, cnt202.get(), "Exactly 1 request must create (202)");
            assertEquals(99, cnt200.get(), "Exactly 99 requests must replay (200)");
            assertEquals(1, observedRunIds.size(), "All 100 requests must observe the exact same runId");
            UUID onlyRunId = UUID.fromString(observedRunIds.iterator().next());
            int seq1Count = db.queryForObject(
                "SELECT COUNT(*) FROM agent_run_event WHERE tenant_id=? AND run_id=? AND seq=1",
                Integer.class, env.tid(), onlyRunId);
            assertEquals(1, seq1Count);

            // Ordinary booking alongside 16 active SSE streams (8 synthetic patients x 2 streams)
            List<java.io.InputStream> openStreams = new ArrayList<>();
            long rejectionsBefore = dbPoolHolder.rejections();
            try {
                for (int p = 0; p < 8; p++) {
                    String pu = "psse-" + p;
                    UUID pid = identity.createPatient(env.admin(), env.tid(), pu, "流患者" + p).id();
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
                        assertEquals(200, sr.statusCode());
                        openStreams.add(sr.body());
                    }
                }
                // Execute real ordinary booking while 16 SSE streams are open -> must succeed with 0 DB pool rejections!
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
                assertEquals(rejectionsBefore, dbPoolHolder.rejections(), "SSE streams MUST NOT exhaust DB connection pool!");
                System.out.printf("D08_05_E2E4_100CONC_AND_SSE_VS_BOOKING_PASS: create202=%d replay200=%d activeSse=%d ordinaryBookMs=%d dbPoolRejections=0%n",
                    cnt202.get(), cnt200.get(), openStreams.size(), bookMs);
            } finally {
                for (var is : openStreams) { try { is.close(); } catch (Exception ignored) {} }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // =========================================================================
    // 5. Linux Docker Real 5-Item Complex Order CP-SAT via Real HTTP + Worker + SSE
    // =========================================================================

    @Test
    void e2e5_linuxDockerCpSatFiveItemHttpNegotiation() throws Exception {
        String solverCp = System.getenv("MEDSLOT_SOLVER_CLASSPATH");
        Assumptions.assumeTrue(solverCp != null && !solverCp.isBlank(),
            "PLATFORM_SKIP: OR-Tools CP-SAT runs in Linux Docker with MEDSLOT_SOLVER_CLASSPATH");
        Env env = setupEnv("cpsat5");
        // Create 3 additional distinct exam items (exC, exD, exE) so all 5 items in the complex order are distinct!
        LocalDate today = LocalDate.now(SHANGHAI);
        UUID dept = env.deptId();
        UUID rm1Id = env.rm1Id();
        long rm1V = db.queryForObject("SELECT version FROM exam_room WHERE tenant_id=? AND id=?", Long.class, env.tid(), rm1Id);
        UUID stM1 = env.stM1();
        UUID stR1 = env.stR1();
        long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, env.tid(), stR1);
        UUID consId = env.consId();

        ExamItem exC = identity.createExamItem(env.admin(), env.tid(), "exc", "头部CT", "imaging", "");
        ExamItem exD = identity.createExamItem(env.admin(), env.tid(), "exd", "颈部CT", "imaging", "");
        ExamItem exE = identity.createExamItem(env.admin(), env.tid(), "exe", "盆腔CT", "imaging", "");
        identity.replaceRoomExamItems(env.admin(), env.tid(), dept, rm1Id, rm1V,
            List.of(env.exA(), env.exB(), exC.id(), exD.id(), exE.id()));
        identity.replaceStaffQualifications(env.admin(), env.tid(), dept, stM1, sv1,
            List.of(env.exA(), env.exB(), exC.id(), exD.id(), exE.id()), List.of(env.eq1Id(), env.eq2Id()));
        for (ExamItem ex : List.of(exC, exD, exE)) {
            long v = identity.editExamItemDuration(env.admin(), env.tid(), ex.id(), 600, ex.version()).version();
            v = identity.replaceExamResourceRequirements(env.admin(), env.tid(), ex.id(), v, 1,
                List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
            v = identity.replaceExamConsumables(env.admin(), env.tid(), ex.id(), v, List.of(new ConsumableNeed(consId, 1))).version();
            v = identity.replaceExamOccupationOffsets(env.admin(), env.tid(), ex.id(), v, List.of(
                new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.STAFF, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.ROOM, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0, 0))).version();
            v = identity.replaceResourcePolicy(env.admin(), env.tid(), ex.id(), v, List.of(
                new ResourceCombination(UUID.randomUUID(), List.of(env.eq1Id()), List.of(stR1), List.of(rm1Id)),
                new ResourceCombination(UUID.randomUUID(), List.of(env.eq2Id()), List.of(stR1), List.of(rm1Id))), List.of()).version();
            v = identity.replaceBookingPolicy(env.admin(), env.tid(), ex.id(), v,
                new BookingRules("Asia/Shanghai", today.minusDays(1), today.plusDays(30), 0, 86400 * 3650,
                    true, 0, true, 0, true, true, 120, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
            identity.publishExamRule(env.admin(), env.tid(), ex.id(), v, "pub " + ex.code());
        }

        // Create a 5-item complex chain order (A -> B -> C -> D -> E) that triggers TieredOrderScheduler -> CP-SAT!
        UUID ord5 = UUID.randomUUID();
        UUID i1 = UUID.randomUUID(), i2 = UUID.randomUUID(), i3 = UUID.randomUUID(), i4 = UUID.randomUUID(), i5 = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ord5, env.patAId(), List.of(
            new OrderItemInput(i1, env.exA(), List.of()),
            new OrderItemInput(i2, env.exB(), List.of(i1)),
            new OrderItemInput(i3, exC.id(), List.of()),
            new OrderItemInput(i4, exD.id(), List.of()),
            new OrderItemInput(i5, exE.id(), List.of())));

        var r = postJson(baseUrl(env.tid()), env.patAToken(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("orderId", ord5.toString(), "utterance", "明天上午，必须同一天完成")));
        assertEquals(202, r.statusCode());
        UUID runId = UUID.fromString(MAPPER.readTree(r.body()).path("run").path("runId").asText());
        JsonNode done = pollUntilPhase(env.tid(), runId, env.patAToken(), Set.of("TRIAL_READY", "WAITING_USER"), 30_000);
        assertEquals("TRIAL_READY", done.path("phase").asText());
        assertEquals("VALID", done.path("validityState").asText());
        assertEquals("CPSAT", done.path("solverEngine").asText(), "5-item complex order MUST use real CP-SAT engine!");
        assertTrue(done.path("terminal").asBoolean());
        assertTrue(done.path("trialCandidates").size() >= 1);
        JsonNode cand0 = done.path("trialCandidates").get(0);
        assertEquals("CPSAT", cand0.path("solverPath").asText());
        assertEquals(5, cand0.path("items").size(), "Candidate MUST contain all 5 distinct items with real schedule!");
        for (JsonNode item : cand0.path("items")) {
            assertFalse(item.path("itemName").asText().isBlank());
            assertFalse(item.path("serviceStart").asText().isBlank());
            assertFalse(item.path("serviceEnd").asText().isBlank());
            assertTrue(item.path("equipmentNames").size() >= 1);
        }
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM booking_hold WHERE tenant_id=?", Integer.class, env.tid()));
        System.out.printf("D08_05_E2E5_LINUX_CPSAT_5ITEM_HTTP_PASS: runId=%s phase=%s engine=%s validity=%s candidates=%d itemsPerCand=%d%n",
            runId, done.path("phase").asText(), done.path("solverEngine").asText(),
            done.path("validityState").asText(), done.path("trialCandidates").size(), cand0.path("items").size());
    }
}
