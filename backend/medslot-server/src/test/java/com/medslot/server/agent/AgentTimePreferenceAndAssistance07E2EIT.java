package com.medslot.server.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.infrastructure.agent.PatientTimePreferenceService;
import com.medslot.infrastructure.agent.ReadOnlyNegotiationService;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import java.io.InputStream;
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
 * D-M08-07 r1 §4 Real PostgreSQL + HTTP + SSE + Restart Verification Suite:
 * 1) Preference CRUD, explicit consent, strict JSON/ETag/If-Match, 2-thread concurrency,
 *    REVOKE/DELETE tombstones, stale PUT anti-resurrection, re-consent, cross-tenant/cross-patient/role/logout.
 * 2) Single real 2-candidate TRIAL_READY Run (morning + afternoon via disjoint calendar windows):
 *    save AFTERNOON -> hint reorders ["cand-2","cand-1"] with unchanged headSeq/rank/digest/0 booking writes;
 *    switch MORNING -> []; revoke -> []; restart GET & SSE reset -> []; terminal 204 + GET sync;
 *    explicit constraint overrides saved preference; formal POST /bookings binds by real planId/optionId.
 * 3) F12-15 offline service-desk assistance guidance on PROVEN_INFEASIBLE and BUDGET_EXCEEDED/UNKNOWN,
 *    absent on TRIAL_READY / INTEGRITY_ERROR / unauthorized, and identical between GET and SSE reset.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
        "medslot.agent.ro-stream.enabled=true",
        "medslot.agent.ro-stream.mq-enabled=false",
        "medslot.agent.ro-stream.pg-scan-ms=200",
        "medslot.agent.ro-stream.max-concurrent=2",
        "medslot.agent.patient-execution.enabled=true",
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
class AgentTimePreferenceAndAssistance07E2EIT {

    private static final String SCHEMA = "d0807_e2e_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private static final String PASS = "StrongPass0807!";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @LocalServerPort int port;
    @Autowired IdentityService identity;
    @Autowired ReadOnlyNegotiationService negotiation;
    @Autowired RecoverableAgentRuntimeService runtime;
    @Autowired PatientTimePreferenceService prefService;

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

    private record Env(
        UUID tid, String tk, Actor admin, String adminToken,
        Actor patA, String patAToken, UUID patAId,
        Actor patB, String patBToken, UUID patBId,
        UUID exA, UUID exB, UUID order1
    ) {}

    private Env setupEnv(String tag, boolean disjointMorningAfternoon) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "p7-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "P7 " + tag, "admin", PASS).id();
        String adminToken = identity.login(tk, "admin", PASS).token();
        Actor admin = identity.authenticate(adminToken);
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
            List<CalendarWindow> windows;
            if (disjointMorningAfternoon) {
                // Clock-independent fixture: ONLY tomorrow has disjoint [09:00,09:25) and [13:00,13:30) windows
                // so real solver ALWAYS returns morning rank 1 and afternoon rank 2 regardless of wall-clock hour!
                if (off == 1) {
                    windows = List.of(
                        new CalendarWindow(
                            ZonedDateTime.of(d, LocalTime.of(9, 0), SHANGHAI).toInstant(),
                            ZonedDateTime.of(d, LocalTime.of(9, 25), SHANGHAI).toInstant()),
                        new CalendarWindow(
                            ZonedDateTime.of(d, LocalTime.of(13, 0), SHANGHAI).toInstant(),
                            ZonedDateTime.of(d, LocalTime.of(13, 30), SHANGHAI).toInstant()));
                } else {
                    windows = List.of();
                }
            } else {
                windows = List.of(new CalendarWindow(
                    ZonedDateTime.of(d, LocalTime.of(8, 0), SHANGHAI).toInstant(),
                    ZonedDateTime.of(d, LocalTime.of(18, 0), SHANGHAI).toInstant()));
            }
            eq1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq1.id(), d, eq1V, "Asia/Shanghai", windows, List.of()).version();
            rm1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm1.id(), d, rm1V, "Asia/Shanghai", windows, List.of()).version();
            long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR1, d, sv1, "Asia/Shanghai", windows, List.of());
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
            v = identity.replaceExamResourceRequirements(admin, tid, ex.id(), v, 1,
                List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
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

        UUID patAId = identity.createPatient(admin, tid, "pa", "患者甲").id();
        identity.createPatientAccount(admin, tid, patAId, "pa", PASS);
        String patAToken = identity.login(tk, "pa", PASS).token();
        Actor patA = identity.authenticate(patAToken);

        UUID patBId = identity.createPatient(admin, tid, "pb", "患者乙").id();
        identity.createPatientAccount(admin, tid, patBId, "pb", PASS);
        String patBToken = identity.login(tk, "pb", PASS).token();
        Actor patB = identity.authenticate(patBToken);

        UUID ord1 = createTwoItemOrder(admin, tid, patAId, exA.id(), exB.id());
        return new Env(tid, tk, admin, adminToken, patA, patAToken, patAId, patB, patBToken, patBId, exA.id(), exB.id(), ord1);
    }

    private UUID createTwoItemOrder(Actor admin, UUID tid, UUID patId, UUID exA, UUID exB) {
        UUID ord = UUID.randomUUID(), i1 = UUID.randomUUID(), i2 = UUID.randomUUID();
        identity.createExamOrder(admin, tid, ord, patId, List.of(
            new OrderItemInput(i1, exA, List.of()),
            new OrderItemInput(i2, exB, List.of(i1))));
        return ord;
    }

    private String prefUrl(UUID tid) {
        return "http://127.0.0.1:" + port + "/api/tenants/" + tid + "/preferences/time-of-day";
    }

    private String roUrl(UUID tid) {
        return "http://127.0.0.1:" + port + "/api/tenants/" + tid + "/agent-runs";
    }

    private String exUrl(UUID tid) {
        return "http://127.0.0.1:" + port + "/api/tenants/" + tid + "/agent-executions";
    }

    private HttpResponse<String> send(String method, String url, String token, String body, Map<String, String> headers) throws Exception {
        var b = HttpRequest.newBuilder(URI.create(url));
        if (token != null) b.header("Authorization", "Bearer " + token);
        headers.forEach(b::header);
        if (body != null) {
            b.header("Content-Type", "application/json");
            b.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private JsonNode pollRoTerminalOrReady(UUID tid, UUID runId, String token, Set<String> phases) throws Exception {
        long deadline = System.currentTimeMillis() + 30_000;
        JsonNode last = null;
        while (System.currentTimeMillis() < deadline) {
            var r = send("GET", roUrl(tid) + "/" + runId, token, null, Map.of());
            assertEquals(200, r.statusCode());
            last = MAPPER.readTree(r.body());
            if (phases.contains(last.path("phase").asText())) return last;
            Thread.sleep(100);
        }
        fail("Timed out waiting for phases " + phases + ", last=" + last);
        return last;
    }

    private JsonNode readSseFirstJsonFrame(UUID tid, UUID runId, String token, String lastEventId) throws Exception {
        var b = HttpRequest.newBuilder(URI.create(roUrl(tid) + "/" + runId + "/events"))
            .header("Authorization", "Bearer " + token).GET();
        if (lastEventId != null) b.header("Last-Event-ID", lastEventId);
        var resp = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, resp.statusCode());
        try (InputStream is = resp.body()) {
            String raw = new String(is.readNBytes(16384), StandardCharsets.UTF_8);
            for (String line : raw.split("\n")) {
                if (line.startsWith("data:")) {
                    return MAPPER.readTree(line.substring(5).trim());
                }
            }
            fail("No SSE data frame received, raw=" + raw);
            return null;
        }
    }

    // =========================================================================
    // Test 1: Preference CRUD, explicit consent, concurrency, revoke/delete, isolation
    // =========================================================================

    @Test
    void t1_preferenceCrudConsentConcurrencyRevokeDeleteAndIsolation() throws Exception {
        Env envA = setupEnv("t1a", false);
        Env envB = setupEnv("t1b", false);
        UUID tidA = envA.tid();
        String tokA = envA.patAToken();
        String tokB = envA.patBToken();

        // 1. Unauthenticated / cross-tenant / wrong role
        assertEquals(401, send("GET", prefUrl(tidA), null, null, Map.of()).statusCode());
        assertEquals(403, send("GET", prefUrl(tidA), envA.adminToken(), null, Map.of()).statusCode());
        assertEquals(403, send("GET", prefUrl(envB.tid()), tokA, null, Map.of()).statusCode());

        // 2. Unset GET -> 200 UNSET v0 ETag="0" Cache-Control: no-store
        var g0 = send("GET", prefUrl(tidA), tokA, null, Map.of());
        assertEquals(200, g0.statusCode());
        assertEquals("\"0\"", g0.headers().firstValue("ETag").orElse(""));
        assertTrue(g0.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        JsonNode g0j = MAPPER.readTree(g0.body());
        assertEquals("UNSET", g0j.path("state").asText());
        assertTrue(g0j.path("value").isNull());
        assertEquals("0", g0j.path("version").asText());
        assertTrue(g0j.path("usageNotice").asText().contains("[00:00,12:00)"));

        // 3. Reject missing/false consent, bad enum, unknown field, client-supplied patientId, duplicate key, scalar coercion, >4 KiB
        assertEquals(400, send("PUT", prefUrl(tidA), tokA, "{\"expectedVersion\":\"0\",\"value\":\"MORNING\",\"consent\":false}", Map.of()).statusCode());
        assertEquals(400, send("PUT", prefUrl(tidA), tokA, "{\"expectedVersion\":\"0\",\"value\":\"MORNING\"}", Map.of()).statusCode());
        assertEquals(400, send("PUT", prefUrl(tidA), tokA, "{\"expectedVersion\":\"0\",\"value\":\"NIGHT\",\"consent\":true}", Map.of()).statusCode());
        assertEquals(400, send("PUT", prefUrl(tidA), tokA, "{\"expectedVersion\":\"0\",\"value\":\"MORNING\",\"consent\":true,\"patientId\":\"" + envA.patBId() + "\"}", Map.of()).statusCode());
        assertEquals(400, send("PUT", prefUrl(tidA), tokA, "{\"expectedVersion\":\"0\",\"value\":\"MORNING\",\"value\":\"AFTERNOON\",\"consent\":true}", Map.of()).statusCode());
        // D-M08-08 §1.3: Reject JSON scalar coercions for consent & expectedVersion; state/version stay UNSET/"0".
        for (String badScalar : List.of(
            "{\"expectedVersion\":\"0\",\"value\":\"MORNING\",\"consent\":\"true\"}",
            "{\"expectedVersion\":\"0\",\"value\":\"MORNING\",\"consent\":1}",
            "{\"expectedVersion\":0,\"value\":\"MORNING\",\"consent\":true}")) {
            assertEquals(400, send("PUT", prefUrl(tidA), tokA, badScalar, Map.of()).statusCode(),
                "Scalar coercion MUST be rejected with 400: " + badScalar);
        }
        JsonNode stillUnset = MAPPER.readTree(send("GET", prefUrl(tidA), tokA, null, Map.of()).body());
        assertEquals("UNSET", stillUnset.path("state").asText());
        assertEquals("0", stillUnset.path("version").asText());
        assertEquals(413, send("PUT", prefUrl(tidA), tokA, "{\"pad\":\"" + "x".repeat(4200) + "\"}", Map.of()).statusCode());

        // 4. First PUT v0 -> v1 MORNING
        var p1 = send("PUT", prefUrl(tidA), tokA, "{\"expectedVersion\":\"0\",\"value\":\"MORNING\",\"consent\":true}", Map.of());
        assertEquals(200, p1.statusCode());
        assertEquals("\"1\"", p1.headers().firstValue("ETag").orElse(""));
        assertTrue(p1.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        JsonNode p1j = MAPPER.readTree(p1.body());
        assertEquals("ACTIVE", p1j.path("state").asText());
        assertEquals("MORNING", p1j.path("value").asText());
        assertEquals("1", p1j.path("version").asText());

        // Stale PUT v0 -> 409
        assertEquals(409, send("PUT", prefUrl(tidA), tokA, "{\"expectedVersion\":\"0\",\"value\":\"AFTERNOON\",\"consent\":true}", Map.of()).statusCode());

        // Patient B in same tenant sees its own UNSET v0 (strict isolation)
        var gPatB = send("GET", prefUrl(tidA), tokB, null, Map.of());
        assertEquals(200, gPatB.statusCode());
        assertEquals("UNSET", MAPPER.readTree(gPatB.body()).path("state").asText());

        // 5. Two-thread concurrent PUT at expectedVersion="1" -> strictly 1x200 + 1x409
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CyclicBarrier barrier = new CyclicBarrier(2);
        AtomicInteger c200 = new AtomicInteger(), c409 = new AtomicInteger(), cOther = new AtomicInteger();
        try {
            List<Future<?>> futs = List.of(
                pool.submit(() -> {
                    try {
                        barrier.await();
                        int s = send("PUT", prefUrl(tidA), tokA, "{\"expectedVersion\":\"1\",\"value\":\"MORNING\",\"consent\":true}", Map.of()).statusCode();
                        if (s == 200) c200.incrementAndGet(); else if (s == 409) c409.incrementAndGet(); else cOther.incrementAndGet();
                    } catch (Exception e) { cOther.incrementAndGet(); }
                }),
                pool.submit(() -> {
                    try {
                        barrier.await();
                        int s = send("PUT", prefUrl(tidA), tokA, "{\"expectedVersion\":\"1\",\"value\":\"AFTERNOON\",\"consent\":true}", Map.of()).statusCode();
                        if (s == 200) c200.incrementAndGet(); else if (s == 409) c409.incrementAndGet(); else cOther.incrementAndGet();
                    } catch (Exception e) { cOther.incrementAndGet(); }
                }));
            for (var f : futs) f.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, c200.get(), "Exactly one concurrent PUT must win");
        assertEquals(1, c409.get(), "Exactly one concurrent PUT must conflict (409)");
        assertEquals(0, cOther.get());

        // 6. DELETE preconditions: missing 428, weak/wildcard 400, wrong mode 400, stale version 412
        assertEquals(428, send("DELETE", prefUrl(tidA) + "?mode=REVOKE", tokA, null, Map.of()).statusCode());
        assertEquals(400, send("DELETE", prefUrl(tidA) + "?mode=REVOKE", tokA, null, Map.of("If-Match", "W/\"2\"")).statusCode());
        assertEquals(400, send("DELETE", prefUrl(tidA) + "?mode=REVOKE", tokA, null, Map.of("If-Match", "*")).statusCode());
        assertEquals(400, send("DELETE", prefUrl(tidA) + "?mode=BAD", tokA, null, Map.of("If-Match", "\"2\"")).statusCode());
        assertEquals(412, send("DELETE", prefUrl(tidA) + "?mode=REVOKE", tokA, null, Map.of("If-Match", "\"1\"")).statusCode());

        // 7. REVOKE v2 -> v3 clears value & consent metadata; stale PUT cannot resurrect
        var rev = send("DELETE", prefUrl(tidA) + "?mode=REVOKE", tokA, null, Map.of("If-Match", "\"2\""));
        assertEquals(200, rev.statusCode());
        assertEquals("\"3\"", rev.headers().firstValue("ETag").orElse(""));
        JsonNode revJ = MAPPER.readTree(rev.body());
        assertEquals("REVOKED", revJ.path("state").asText());
        assertTrue(revJ.path("value").isNull());
        Map<String, Object> dbRev = db.queryForMap(
            "SELECT state, value, version, consented_at, consent_principal_id FROM patient_booking_preference WHERE tenant_id=? AND patient_id=?",
            tidA, envA.patAId());
        assertEquals("REVOKED", dbRev.get("state"));
        assertNull(dbRev.get("value"));
        assertNull(dbRev.get("consented_at"));
        assertNull(dbRev.get("consent_principal_id"));
        assertEquals(409, send("PUT", prefUrl(tidA), tokA, "{\"expectedVersion\":\"1\",\"value\":\"MORNING\",\"consent\":true}", Map.of()).statusCode());
        assertEquals(409, send("PUT", prefUrl(tidA), tokA, "{\"expectedVersion\":\"2\",\"value\":\"MORNING\",\"consent\":true}", Map.of()).statusCode());

        // 8. Re-enable v3 -> v4, DELETE v4 -> v5 tombstone, re-enable v5 -> v6 AFTERNOON
        assertEquals(200, send("PUT", prefUrl(tidA), tokA, "{\"expectedVersion\":\"3\",\"value\":\"MORNING\",\"consent\":true}", Map.of()).statusCode());
        var del = send("DELETE", prefUrl(tidA) + "?mode=DELETE", tokA, null, Map.of("If-Match", "\"4\""));
        assertEquals(200, del.statusCode());
        assertEquals("DELETED", MAPPER.readTree(del.body()).path("state").asText());
        assertEquals("5", MAPPER.readTree(del.body()).path("version").asText());
        Map<String, Object> dbDel = db.queryForMap(
            "SELECT state, value, version, consented_at, consent_principal_id FROM patient_booking_preference WHERE tenant_id=? AND patient_id=?",
            tidA, envA.patAId());
        assertEquals("DELETED", dbDel.get("state"));
        assertNull(dbDel.get("value"));
        assertNull(dbDel.get("consented_at"));
        assertNull(dbDel.get("consent_principal_id"));
        assertEquals(200, send("PUT", prefUrl(tidA), tokA, "{\"expectedVersion\":\"5\",\"value\":\"AFTERNOON\",\"consent\":true}", Map.of()).statusCode());

        // 9. Logout invalidates token
        assertEquals(204, send("POST", "http://127.0.0.1:" + port + "/api/auth/logout", tokA, "{}", Map.of()).statusCode());
        assertEquals(401, send("GET", prefUrl(tidA), tokA, null, Map.of()).statusCode());
        System.out.println("D08_07_T1_PREF_CRUD_CONC_REVOKE_DELETE_ISO_PASS: conc=1x200+1x409 revoke=v3 delete=v5 reenable=v6 logout=401");
    }

    // =========================================================================
    // Test 2: Same real 2-candidate Run -> reorder -> switch -> revoke -> restart -> SSE reset -> 204 -> override -> real planId
    // =========================================================================

    @Test
    void t2_sameRunPreferenceReorderOverrideRestartSseResetTerminal204AndRealPlanId() throws Exception {
        Env env = setupEnv("t2", true);
        UUID tid = env.tid();
        String tok = env.patAToken();

        // Start a real run with ONLY a hard device constraint (no date/window/branch/soft-preference override!)
        var cr = send("POST", roUrl(tid), tok,
            MAPPER.writeValueAsString(Map.of("orderId", env.order1().toString(), "utterance", "只能用甲设备")),
            Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        assertEquals(202, cr.statusCode());
        UUID runId = UUID.fromString(MAPPER.readTree(cr.body()).path("run").path("runId").asText());
        JsonNode baseSnap = pollRoTerminalOrReady(tid, runId, tok, Set.of("TRIAL_READY"));
        assertEquals("VALID", baseSnap.path("validityState").asText());
        JsonNode baseCands = baseSnap.path("trialCandidates");
        assertTrue(baseCands.size() >= 2, "Expected >=2 candidates spanning morning & afternoon, got: " + baseCands);

        // Record authoritative baseline invariants that preference MUST NEVER alter!
        String baseHeadSeq = baseSnap.path("headSeq").asText();
        String baseRunVer = baseSnap.path("runVersion").asText();
        List<String> baseAliases = new ArrayList<>();
        List<Integer> baseRanks = new ArrayList<>();
        boolean hasMorningFirst = false;
        boolean hasAfternoonLater = false;
        for (int i = 0; i < baseCands.size(); i++) {
            JsonNode c = baseCands.get(i);
            baseAliases.add(c.path("candidateAlias").asText());
            baseRanks.add(c.path("rank").asInt());
            String s0 = c.path("items").get(0).path("serviceStart").asText();
            int hour = OffsetDateTime.parse(s0).atZoneSameInstant(SHANGHAI).getHour();
            if (i == 0 && hour < 12) hasMorningFirst = true;
            if (i > 0 && hour >= 12 && hour < 18) hasAfternoonLater = true;
        }
        String baseLedgerDigest = db.queryForObject(
            "SELECT result_digest FROM agent_tool_execution WHERE tenant_id=? AND run_id=? AND tool_name='evaluate_read_only' AND status='VERIFIED' ORDER BY updated_at DESC LIMIT 1",
            String.class, tid, runId);
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM booking_hold WHERE tenant_id=?", Integer.class, tid));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM appointment WHERE tenant_id=?", Integer.class, tid));
        assertTrue(hasMorningFirst && hasAfternoonLater,
            "Real solver candidates must include morning rank 1 and afternoon later slot: " + baseCands);

        // Unset preference -> empty orderedCandidateAliases
        assertEquals("0", baseSnap.path("preferenceHint").path("version").asText());
        assertEquals(0, baseSnap.path("preferenceHint").path("orderedCandidateAliases").size());

        // 1. Save AFTERNOON -> hint moves afternoon candidate ahead of morning!
        var putAft = send("PUT", prefUrl(tid), tok, "{\"expectedVersion\":\"0\",\"value\":\"AFTERNOON\",\"consent\":true}", Map.of());
        assertEquals(200, putAft.statusCode());
        JsonNode aftSnap = MAPPER.readTree(send("GET", roUrl(tid) + "/" + runId, tok, null, Map.of()).body());
        assertEquals("1", aftSnap.path("preferenceHint").path("version").asText());
        JsonNode aftOrder = aftSnap.path("preferenceHint").path("orderedCandidateAliases");
        assertTrue(aftOrder.size() == baseAliases.size(), "AFTERNOON must reorder candidates: " + aftOrder + " base=" + baseAliases);
        assertNotEquals(baseAliases.get(0), aftOrder.get(0).asText(), "Afternoon candidate must move ahead of rank 1 morning");
        // Verify original rank, headSeq, runVersion, ledger digest, and zero booking writes!
        assertEquals(baseHeadSeq, aftSnap.path("headSeq").asText());
        assertEquals(baseRunVer, aftSnap.path("runVersion").asText());
        assertEquals(baseRanks, extractRanks(aftSnap.path("trialCandidates")));
        assertEquals(baseAliases, extractAliases(aftSnap.path("trialCandidates")));
        assertEquals(baseLedgerDigest, db.queryForObject(
            "SELECT result_digest FROM agent_tool_execution WHERE tenant_id=? AND run_id=? AND tool_name='evaluate_read_only' AND status='VERIFIED' ORDER BY updated_at DESC LIMIT 1",
            String.class, tid, runId));

        // 2. Switch to MORNING -> matches base order, so orderedCandidateAliases MUST be empty!
        assertEquals(200, send("PUT", prefUrl(tid), tok, "{\"expectedVersion\":\"1\",\"value\":\"MORNING\",\"consent\":true}", Map.of()).statusCode());
        JsonNode mornSnap = MAPPER.readTree(send("GET", roUrl(tid) + "/" + runId, tok, null, Map.of()).body());
        assertEquals("2", mornSnap.path("preferenceHint").path("version").asText());
        assertEquals(0, mornSnap.path("preferenceHint").path("orderedCandidateAliases").size());

        // 3. Re-enable AFTERNOON v3, then REVOKE v4 -> empty order
        assertEquals(200, send("PUT", prefUrl(tid), tok, "{\"expectedVersion\":\"2\",\"value\":\"AFTERNOON\",\"consent\":true}", Map.of()).statusCode());
        assertEquals(200, send("DELETE", prefUrl(tid) + "?mode=REVOKE", tok, null, Map.of("If-Match", "\"3\"")).statusCode());

        // 4. Restart simulation (fresh RecoverableAgentRuntimeService + fresh PatientTimePreferenceService on same PG)
        var freshPref = new PatientTimePreferenceService(identity);
        var freshRuntime = new RecoverableAgentRuntimeService(
            identity.dataSource(), identity, negotiation, new TransactionalOutbox(identity.dataSource()),
            null, null, freshPref);
        var restartSnap = freshRuntime.readSafeSnapshot(env.patA(), tid, runId);
        assertEquals("4", restartSnap.preferenceHint().version());
        assertTrue(restartSnap.preferenceHint().orderedCandidateAliases().isEmpty(), "Revoked preference MUST NOT resurrect after restart!");
        // HTTP GET & SSE initial snapshot frame also reflect v4 empty!
        JsonNode httpAfterRev = MAPPER.readTree(send("GET", roUrl(tid) + "/" + runId, tok, null, Map.of()).body());
        assertEquals("4", httpAfterRev.path("preferenceHint").path("version").asText());
        assertEquals(0, httpAfterRev.path("preferenceHint").path("orderedCandidateAliases").size());
        JsonNode sseSnap = readSseFirstJsonFrame(tid, runId, tok, null);
        assertEquals("4", sseSnap.path("preferenceHint").path("version").asText());
        assertEquals(0, sseSnap.path("preferenceHint").path("orderedCandidateAliases").size());

        // 5. SSE terminal 204 when client already at headSeq, then PUT v5 AFTERNOON -> GET syncs v5!
        var sse204 = send("GET", roUrl(tid) + "/" + runId + "/events", tok, null,
            Map.of("Last-Event-ID", runId + "/" + baseHeadSeq));
        assertEquals(204, sse204.statusCode());
        assertEquals(200, send("PUT", prefUrl(tid), tok, "{\"expectedVersion\":\"4\",\"value\":\"AFTERNOON\",\"consent\":true}", Map.of()).statusCode());
        JsonNode synced = MAPPER.readTree(send("GET", roUrl(tid) + "/" + runId, tok, null, Map.of()).body());
        assertEquals("5", synced.path("preferenceHint").path("version").asText());
        assertEquals(baseAliases.size(), synced.path("preferenceHint").path("orderedCandidateAliases").size());

        // 6. Explicit constraint in another run overrides saved AFTERNOON preference!
        UUID ord2 = createTwoItemOrder(env.admin(), tid, env.patAId(), env.exA(), env.exB());
        var crExp = send("POST", roUrl(tid), tok,
            MAPPER.writeValueAsString(Map.of("orderId", ord2.toString(), "utterance", "明天上午")),
            Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        assertEquals(202, crExp.statusCode());
        UUID expRunId = UUID.fromString(MAPPER.readTree(crExp.body()).path("run").path("runId").asText());
        JsonNode expSnap = pollRoTerminalOrReady(tid, expRunId, tok, Set.of("TRIAL_READY"));
        assertEquals("5", expSnap.path("preferenceHint").path("version").asText());
        assertEquals(0, expSnap.path("preferenceHint").path("orderedCandidateAliases").size(),
            "Explicit morning constraint MUST override saved AFTERNOON display preference!");

        // 7. Formal execution still binds by real planId/optionId (never display index "0"/"1").
        var prep = send("POST", exUrl(tid) + "/bookings", tok,
            MAPPER.writeValueAsString(Map.of("sourceRunId", runId.toString(), "expectedRunVersion", baseRunVer)),
            Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        assertEquals(201, prep.statusCode());
        JsonNode exSnap = MAPPER.readTree(prep.body()).path("execution");
        String exId = exSnap.path("executionId").asText();
        assertTrue(exSnap.path("options").size() >= 1);
        // Display index "1" rejected (not a UUID optionId)
        assertEquals(400, send("POST", exUrl(tid) + "/" + exId + "/challenges", tok,
            MAPPER.writeValueAsString(Map.of("expectedStageVersion", exSnap.path("stageVersion").asText(), "action", "CREATE_HOLD", "optionId", "1")),
            Map.of("Idempotency-Key", UUID.randomUUID().toString())).statusCode());
        // Still zero holds/appointments created by preference or failed challenge
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM booking_hold WHERE tenant_id=?", Integer.class, tid));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM appointment WHERE tenant_id=?", Integer.class, tid));
        System.out.printf("D08_07_T2_SAME_RUN_HINT_RESTART_OVERRIDE_PASS: base=%s aftOrder=%s headSeq=%s%n",
            baseAliases, aftOrder, baseHeadSeq);
    }

    // =========================================================================
    // Test 3: F12-15 offline service-desk guidance (infeasible / timeout / success / corrupt / auth)
    // =========================================================================

    @Test
    void t3_assistanceGuidanceForInfeasibleTimeoutSuccessIntegrityAndAuth() throws Exception {
        Env env = setupEnv("t3", false);
        UUID tid = env.tid();
        String tok = env.patAToken();

        // 1. Real PROVEN_INFEASIBLE run on a tenant whose calendar window (5m) is strictly shorter than a single 10m item
        Env envInf = setupEnv("t3inf", false);
        LocalDate infToday = LocalDate.now(SHANGHAI);
        UUID infEq = db.queryForObject("SELECT id FROM equipment WHERE tenant_id=? LIMIT 1", UUID.class, envInf.tid());
        UUID infRm = db.queryForObject("SELECT id FROM exam_room WHERE tenant_id=? LIMIT 1", UUID.class, envInf.tid());
        UUID infSt = db.queryForObject("SELECT id FROM staff_resource WHERE tenant_id=? LIMIT 1", UUID.class, envInf.tid());
        for (int off = 0; off <= 4; off++) {
            LocalDate d = infToday.plusDays(off);
            List<CalendarWindow> tiny = List.of(new CalendarWindow(
                ZonedDateTime.of(d, LocalTime.of(9, 0), SHANGHAI).toInstant(),
                ZonedDateTime.of(d, LocalTime.of(9, 5), SHANGHAI).toInstant()));
            long ev = db.queryForObject("SELECT version FROM equipment WHERE tenant_id=? AND id=?", Long.class, envInf.tid(), infEq);
            identity.replaceResourceCalendar(envInf.admin(), envInf.tid(), CalendarResourceKind.EQUIPMENT, infEq, d, ev, "Asia/Shanghai", tiny, List.of());
            long rv = db.queryForObject("SELECT version FROM exam_room WHERE tenant_id=? AND id=?", Long.class, envInf.tid(), infRm);
            identity.replaceResourceCalendar(envInf.admin(), envInf.tid(), CalendarResourceKind.ROOM, infRm, d, rv, "Asia/Shanghai", tiny, List.of());
            long sv = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, envInf.tid(), infSt);
            identity.replaceResourceCalendar(envInf.admin(), envInf.tid(), CalendarResourceKind.STAFF, infSt, d, sv, "Asia/Shanghai", tiny, List.of());
        }
        UUID infOrderId = envInf.order1();
        var crInf = send("POST", roUrl(envInf.tid()), envInf.patAToken(),
            MAPPER.writeValueAsString(Map.of("orderId", infOrderId.toString(), "utterance", "只能用甲设备")),
            Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        assertEquals(202, crInf.statusCode());
        UUID infRunId = UUID.fromString(MAPPER.readTree(crInf.body()).path("run").path("runId").asText());
        JsonNode infSnap = pollRoTerminalOrReady(envInf.tid(), infRunId, envInf.patAToken(), Set.of("PROVEN_INFEASIBLE"));
        assertEquals("PROVEN_INFEASIBLE", infSnap.path("phase").asText());
        assertNotEquals("INTEGRITY_ERROR", infSnap.path("validityState").asText());
        JsonNode assist = infSnap.path("assistance");
        assertEquals("OFFLINE_SERVICE_DESK", assist.path("channel").asText());
        assertEquals(infOrderId.toString(), assist.path("orderId").asText());
        assertTrue(assist.path("instructions").asText().contains("当前证明范围"));
        assertTrue(assist.path("instructions").asText().contains("本机构预约服务台"));
        assertNotEquals("NONE", assist.path("proofScope").asText());
        assertFalse(assist.path("instructions").asText().matches(".*\\d{7,}.*"), "No fabricated phone number!");
        // SSE initial snapshot emits identical assistance
        JsonNode sseInf = readSseFirstJsonFrame(envInf.tid(), infRunId, envInf.patAToken(), null);
        assertEquals(assist, sseInf.path("assistance"));

        // 2. Normal TRIAL_READY run MUST have assistance=null
        UUID ordOk = createTwoItemOrder(env.admin(), tid, env.patAId(), env.exA(), env.exB());
        var crOk = send("POST", roUrl(tid), tok,
            MAPPER.writeValueAsString(Map.of("orderId", ordOk.toString(), "utterance", "明天上午")),
            Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        assertEquals(202, crOk.statusCode());
        UUID okRunId = UUID.fromString(MAPPER.readTree(crOk.body()).path("run").path("runId").asText());
        JsonNode okSnap = pollRoTerminalOrReady(tid, okRunId, tok, Set.of("TRIAL_READY"));
        assertTrue(okSnap.path("assistance").isNull(), "TRIAL_READY MUST NOT show assistance guidance");

        // 3a. D-M08-08 §1.1 counterexample: single-row DB overwrite TRIAL_READY -> BUDGET_EXCEEDED MUST yield INTEGRITY_ERROR!
        UUID ordUnk = createTwoItemOrder(env.admin(), tid, env.patAId(), env.exA(), env.exB());
        var crUnk = send("POST", roUrl(tid), tok,
            MAPPER.writeValueAsString(Map.of("orderId", ordUnk.toString(), "utterance", "明天上午")),
            Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        UUID unkRunId = UUID.fromString(MAPPER.readTree(crUnk.body()).path("run").path("runId").asText());
        pollRoTerminalOrReady(tid, unkRunId, tok, Set.of("TRIAL_READY"));
        db.update("UPDATE agent_run SET phase='BUDGET_EXCEEDED', outcome_code='BUDGET_EXCEEDED' WHERE tenant_id=? AND id=?",
            tid, unkRunId);
        JsonNode tamperedBudgetSnap = MAPPER.readTree(send("GET", roUrl(tid) + "/" + unkRunId, tok, null, Map.of()).body());
        assertEquals("INTEGRITY_ERROR", tamperedBudgetSnap.path("validityState").asText(),
            "Tampered BUDGET_EXCEEDED phase disagreeing with CKPT_V2 MUST be rejected as INTEGRITY_ERROR");
        assertTrue(tamperedBudgetSnap.path("assistance").isNull(), "Tampered BUDGET_EXCEEDED MUST NOT expose assistance");
        assertEquals(0, tamperedBudgetSnap.path("trialCandidates").size(), "Tampered BUDGET_EXCEEDED MUST NOT expose candidates");

        // 3b. D-M08-08 §1.1 positive: REAL worker-triggered BUDGET_EXCEEDED via maxSolves=0 chains CKPT_V2 cleanly!
        UUID ordBud = createTwoItemOrder(env.admin(), tid, env.patAId(), env.exA(), env.exB());
        // Pause worker briefly by draining or directly creating run with maxSolves=0 right before worker claim:
        UUID budSess = UUID.randomUUID();
        var budStart = runtime.startRunHttp(env.patA(), tid, ordBud, budSess, "明天上午");
        UUID budRunId = budStart.snapshot().runId();
        db.update("UPDATE agent_run SET budget = jsonb_set(budget, '{maxSolves}', '0'::jsonb) WHERE tenant_id=? AND id=? AND phase='RUNNING'",
            tid, budRunId);
        JsonNode realBudSnap = pollRoTerminalOrReady(tid, budRunId, tok, Set.of("BUDGET_EXCEEDED", "TRIAL_READY"));
        if ("TRIAL_READY".equals(realBudSnap.path("phase").asText())) {
            // Worker beat the budget patch; use a second isolated order + direct claim so maxSolves=0 is strictly pre-solve.
            UUID ordBud2 = createTwoItemOrder(env.admin(), tid, env.patAId(), env.exA(), env.exB());
            var budStart2 = runtime.startRunHttp(env.patA(), tid, ordBud2, UUID.randomUUID(), "明天上午");
            budRunId = budStart2.snapshot().runId();
            db.update("UPDATE agent_run_job SET due_at = clock_timestamp() + interval '1 hour' WHERE tenant_id=? AND run_id=? AND state='READY'",
                tid, budRunId);
            db.update("UPDATE agent_run SET budget = jsonb_set(budget, '{maxSolves}', '0'::jsonb) WHERE tenant_id=? AND id=?",
                tid, budRunId);
            db.update("UPDATE agent_run_job SET due_at = clock_timestamp() - interval '1 second' WHERE tenant_id=? AND run_id=? AND state='READY'",
                tid, budRunId);
            realBudSnap = pollRoTerminalOrReady(tid, budRunId, tok, Set.of("BUDGET_EXCEEDED"));
        }
        assertEquals("BUDGET_EXCEEDED", realBudSnap.path("phase").asText());
        assertNotEquals("INTEGRITY_ERROR", realBudSnap.path("validityState").asText());
        JsonNode realBudAssist = realBudSnap.path("assistance");
        assertEquals("OFFLINE_SERVICE_DESK", realBudAssist.path("channel").asText());
        assertEquals("BUDGET_EXCEEDED", realBudAssist.path("reasonCode").asText());
        assertTrue(realBudAssist.path("instructions").asText().contains("不代表无可用号源"));
        assertFalse(realBudAssist.path("instructions").asText().contains("未找到满足全部条件的可用组合"));
        JsonNode sseBud = readSseFirstJsonFrame(tid, budRunId, tok, null);
        assertEquals(realBudAssist, sseBud.path("assistance"));
        // Cross-patient & unauthenticated cannot see assistance
        assertEquals(404, send("GET", roUrl(tid) + "/" + budRunId, env.patBToken(), null, Map.of()).statusCode());
        assertEquals(401, send("GET", roUrl(tid) + "/" + budRunId, null, null, Map.of()).statusCode());

        // 3c. D-M08-08 §1.2 negative: PROVEN_INFEASIBLE tampered ledger payload MUST yield INTEGRITY_ERROR & no assistance/proofScope!
        String origPayload = db.queryForObject("""
            SELECT result_payload::text FROM agent_tool_execution
            WHERE tenant_id=? AND run_id=? AND tool_name='evaluate_read_only' AND status='VERIFIED'
            ORDER BY updated_at DESC LIMIT 1
            """, String.class, envInf.tid(), infRunId);
        db.update("""
            UPDATE agent_tool_execution SET result_payload = jsonb_set(result_payload, '{proofScope}', '"TAMPERED_SCOPE"'::jsonb)
            WHERE tenant_id=? AND run_id=? AND tool_name='evaluate_read_only' AND status='VERIFIED'
            """, envInf.tid(), infRunId);
        JsonNode tamperedInfSnap = MAPPER.readTree(send("GET", roUrl(envInf.tid()) + "/" + infRunId, envInf.patAToken(), null, Map.of()).body());
        assertEquals("INTEGRITY_ERROR", tamperedInfSnap.path("validityState").asText());
        assertEquals("NONE", tamperedInfSnap.path("proofScope").asText());
        assertTrue(tamperedInfSnap.path("assistance").isNull(), "Tampered PROVEN_INFEASIBLE ledger MUST NOT expose assistance");
        // Restore original payload so later checks/cleanup stay clean.
        db.update("""
            UPDATE agent_tool_execution SET result_payload = ?::jsonb
            WHERE tenant_id=? AND run_id=? AND tool_name='evaluate_read_only' AND status='VERIFIED'
            """, origPayload, envInf.tid(), infRunId);

        // 4. INTEGRITY_ERROR run (run phase disagrees with append-only checkpoint state) MUST NOT expose assistance!
        db.update("UPDATE agent_run SET phase='PROVEN_INFEASIBLE', outcome_code='PROVEN_INFEASIBLE' WHERE tenant_id=? AND id=?",
            tid, okRunId);
        JsonNode corruptSnap = MAPPER.readTree(send("GET", roUrl(tid) + "/" + okRunId, tok, null, Map.of()).body());
        assertEquals("INTEGRITY_ERROR", corruptSnap.path("validityState").asText());
        assertTrue(corruptSnap.path("assistance").isNull(), "INTEGRITY_ERROR MUST NOT expose assistance guidance");
        System.out.printf("D08_07_T3_ASSISTANCE_PASS: infPhase=%s okNull=true budgetMsg=NON_INFEASIBLE corruptNull=true authBlocked=true%n",
            infSnap.path("phase").asText());
    }

    private static List<Integer> extractRanks(JsonNode cands) {
        List<Integer> out = new ArrayList<>();
        for (JsonNode c : cands) out.add(c.path("rank").asInt());
        return out;
    }

    private static List<String> extractAliases(JsonNode cands) {
        List<String> out = new ArrayList<>();
        for (JsonNode c : cands) out.add(c.path("candidateAlias").asText());
        return out;
    }
}
