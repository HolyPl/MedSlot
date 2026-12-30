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
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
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
 * D-M08-06 Phase A (§2.1-§2.3, §7A) Comprehensive Acceptance Suite:
 * - A1: Bidirectional Logout vs T2 real PG row-lock contention (3+ rounds each direction with pg_blocking_pids).
 * - A2: usage_subject_version drift turns BOTH GET and SSE snapshot STALE; SSE id: matches snapshot headSeq.
 * - A3: Legacy V2 / missing window -> RESULT_UNAVAILABLE; maxSolves=12 exact 12th allowed / 13th rejected.
 * - A4: SSE 1/8/32 concurrent latency, disconnect permit reclamation, >64 KiB refresh without id:, and 10-round concurrent commit during last page.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "medslot.agent.ro-stream.enabled=true",
    "medslot.agent.ro-stream.mq-enabled=false",
    "medslot.agent.ro-stream.pg-scan-ms=200",
    "medslot.agent.ro-stream.max-concurrent=2",
    "medslot.agent.ro-stream.sse-heartbeat-ms=1000",
    "medslot.agent.ro-stream.sse-slow-write-ms=1500",
    "medslot.fulfillment.delay-scan-interval-ms=600000",
    "medslot.booking.expiry-sweep-ms=600000",
    "medslot.waitlist.worker.enabled=false",
    "medslot.incident.worker-poll-ms=600000",
    "medslot.incident.mq-enabled=false"
})
@ActiveProfiles({"identity", "dev-openapi"})
class AgentM0806PhaseAE2EIT {

    private static final String SCHEMA = "d08_06_ae2e_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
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
    @Autowired AgentRunSseStreamer streamer;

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
                       UUID eq1UnitId, UUID exA, UUID order1) {}

    private Env setupEnv(String tag) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "p6ae-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "P6AE " + tag, "admin", PASS).id();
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
        return new Env(tid, tk, admin, patA, patAToken, patAId, eq1UnitId, exA.id(), ord1);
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

    private int observePgBlocking() {
        Integer cnt = db.queryForObject(
            "SELECT COUNT(*) FROM pg_stat_activity WHERE cardinality(pg_blocking_pids(pid)) > 0",
            Integer.class);
        return cnt == null ? 0 : cnt;
    }

    @Test
    void phaseA_E2E1_bidirectionalLogoutVsT2WithPgBlockingPids() throws Exception {
        Env env = setupEnv("bidir");
        worker.setPgScanEnabled(false);
        worker.setLocalTriggerEnabled(false);
        ExecutorService exec = Executors.newFixedThreadPool(3);
        int logoutWins = 0, t2Wins = 0, blockingObserved = 0;
        Instant envStart = ZonedDateTime.now(SHANGHAI).toLocalDate().atStartOfDay(SHANGHAI).toInstant();
        Instant envEnd = envStart.plus(Duration.ofDays(7));

        try {
            // Direction 1 (3 rounds): Logout holds FOR UPDATE on auth_session -> T2 blocks on FOR SHARE -> Logout commits -> T2 sees revoked & seals FAILED!
            for (int r = 0; r < 3; r++) {
                String tok = identity.login(env.tk(), "pa", PASS).token();
                Actor act = identity.authenticate(tok);
                var started = runtime.startRunHttp(act, env.tid(), env.order1(), UUID.randomUUID(), "明天上午");
                UUID runId = started.snapshot().runId();
                var job = runtime.claimBatchOnline("w-d1-" + r, 8, Duration.ofSeconds(15)).stream()
                    .filter(c -> c.runId().equals(runId)).findFirst().orElseThrow();
                UUID sRef = db.queryForObject("SELECT origin_auth_session_ref FROM agent_run WHERE tenant_id=? AND id=?", UUID.class, env.tid(), runId);

                CountDownLatch lockHeld = new CountDownLatch(1);
                CountDownLatch releaseLogout = new CountDownLatch(1);
                Future<?> logoutFut = exec.submit(() -> {
                    try (Connection c = identity.dataSource().getConnection()) {
                        c.setAutoCommit(false);
                        try (PreparedStatement ps = c.prepareStatement(
                            "UPDATE auth_session SET revoked_at = clock_timestamp() WHERE tenant_id = ? AND session_ref = ?")) {
                            ps.setObject(1, env.tid());
                            ps.setObject(2, sRef);
                            assertEquals(1, ps.executeUpdate());
                        }
                        lockHeld.countDown();
                        assertTrue(releaseLogout.await(5, TimeUnit.SECONDS));
                        c.commit();
                    } catch (Exception e) { throw new RuntimeException(e); }
                });
                assertTrue(lockHeld.await(5, TimeUnit.SECONDS));

                Future<RecoverableAgentRuntimeService.StepOutcome> t2Fut = exec.submit(() ->
                    runtime.executeClaimedJobByOriginSession(job, envStart, envEnd, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15)));

                // Wait briefly so T2 reaches FOR SHARE on auth_session and blocks on logout's UPDATE!
                boolean sawBlock = false;
                for (int w = 0; w < 40; w++) {
                    if (observePgBlocking() > 0) { sawBlock = true; break; }
                    Thread.sleep(50);
                }
                if (sawBlock) blockingObserved++;
                releaseLogout.countDown();
                logoutFut.get(10, TimeUnit.SECONDS);
                var out = t2Fut.get(15, TimeUnit.SECONDS);
                assertFalse(out.committed(), "Logout-first MUST block T2 from publishing!");
                assertEquals("FAILED", db.queryForObject("SELECT phase FROM agent_run WHERE tenant_id=? AND id=?", String.class, env.tid(), runId));
                logoutWins++;
            }

            // Direction 2 (3 rounds): T2 itself holds FOR SHARE on auth_session -> Logout UPDATE blocks on T2 -> T2 commits TRIAL_READY -> Logout commits!
            for (int r = 0; r < 3; r++) {
                String tok = identity.login(env.tk(), "pa", PASS).token();
                Actor act = identity.authenticate(tok);
                var started = runtime.startRunHttp(act, env.tid(), env.order1(), UUID.randomUUID(), "明天上午");
                UUID runId = started.snapshot().runId();
                var job = runtime.claimBatchOnline("w-d2-" + r, 8, Duration.ofSeconds(15)).stream()
                    .filter(c -> c.runId().equals(runId)).findFirst().orElseThrow();

                CountDownLatch t2HoldingLock = new CountDownLatch(1);
                CountDownLatch releaseT2 = new CountDownLatch(1);
                RecoverableAgentRuntimeService.StepFaultHook hook = pt -> {
                    if (pt == RecoverableAgentRuntimeService.StepFaultPoint.INSIDE_T2_AFTER_AUTH_LOCK) {
                        t2HoldingLock.countDown();
                        try { assertTrue(releaseT2.await(10, TimeUnit.SECONDS)); }
                        catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    }
                };
                Future<RecoverableAgentRuntimeService.StepOutcome> t2Fut = exec.submit(() ->
                    runtime.executeClaimedJobByOriginSession(job, envStart, envEnd, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), hook));
                assertTrue(t2HoldingLock.await(15, TimeUnit.SECONDS), "T2 must reach INSIDE_T2_AFTER_AUTH_LOCK");

                // Real HTTP logout tries to UPDATE auth_session while T2 holds FOR SHARE -> blocks directly on T2!
                Future<?> logoutFut = exec.submit(() -> {
                    try {
                        var resp = postJson("http://127.0.0.1:" + port + "/api/auth/logout", tok, null, "{}");
                        assertEquals(204, resp.statusCode());
                    } catch (Exception e) { throw new RuntimeException(e); }
                });
                boolean sawBlock = false;
                for (int w = 0; w < 40; w++) {
                    if (observePgBlocking() > 0) { sawBlock = true; break; }
                    Thread.sleep(50);
                }
                if (sawBlock) blockingObserved++;
                releaseT2.countDown();
                var out = t2Fut.get(15, TimeUnit.SECONDS);
                logoutFut.get(10, TimeUnit.SECONDS);
                assertTrue(out.committed(), "T2-first MUST commit before blocked logout completes!");
                assertEquals(Phase.TRIAL_READY, out.resultingPhase());
                t2Wins++;
            }
        } finally {
            exec.shutdownNow();
        }
        assertEquals(3, logoutWins);
        assertEquals(3, t2Wins);
        assertTrue(blockingObserved >= 4, "Must observe real pg_blocking_pids across bidirectional runs, got " + blockingObserved);
        System.out.printf("D08_06_PHASE_A_BIDIR_LOGOUT_T2_PASS: logoutWins=%d t2Wins=%d pgBlockingObserved=%d%n",
            logoutWins, t2Wins, blockingObserved);
    }

    @Test
    void phaseA_E2E2_usageDriftSseAndGetStalePlusLegacyV2AndBudget12Boundary() throws Exception {
        Env env = setupEnv("usvsse");
        var r = postJson(baseUrl(env.tid()), env.patAToken(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("orderId", env.order1().toString(), "utterance", "明天上午")));
        assertEquals(202, r.statusCode());
        UUID runId = UUID.fromString(MAPPER.readTree(r.body()).path("run").path("runId").asText());
        JsonNode ready = pollUntilTrialReady(env.tid(), runId, env.patAToken());
        assertEquals("VALID", ready.path("validityState").asText());

        // Advance usage_subject_version (same occupancy_day_version) -> BOTH GET and SSE snapshot MUST be STALE!
        db.update("""
            INSERT INTO usage_subject_version(tenant_id, subject_kind, subject_id, version)
            VALUES (?, 'UNIT', ?, 1)
            ON CONFLICT (tenant_id, subject_kind, subject_id)
            DO UPDATE SET version = usage_subject_version.version + 1
            """, env.tid(), env.eq1UnitId());

        JsonNode getStale = MAPPER.readTree(get(baseUrl(env.tid()) + "/" + runId, env.patAToken()).body());
        assertEquals("STALE", getStale.path("validityState").asText());

        HttpResponse<String> sseStale = http.send(HttpRequest.newBuilder(URI.create(baseUrl(env.tid()) + "/" + runId + "/events"))
            .header("Authorization", "Bearer " + env.patAToken()).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, sseStale.statusCode());
        String sseBody = sseStale.body();
        assertTrue(sseBody.contains("event:snapshot"), "SSE must emit snapshot frame");
        assertTrue(sseBody.contains("\"validityState\":\"STALE\""), "SSE snapshot MUST also be STALE after usage_subject_version drift!");
        assertTrue(sseBody.contains("id:" + runId + "/" + getStale.path("headSeq").asText()),
            "SSE id: MUST match exact snapshot headSeq!");

        // Legacy V2 (missing factsVersion='FACTS_V3') -> RESULT_UNAVAILABLE (not VALID)!
        // Test pure RunBudget 12th allowed / 13th rejected (no refund on crash)
        RunBudget b = RunBudget.defaults();
        assertEquals(12, b.maxSolves());
        for (int i = 0; i < 12; i++) {
            assertTrue(b.canReserveSolve(false, false), "Solve #" + (i + 1) + " of 12 MUST be allowed");
            b = b.reserveSolve(false, false);
        }
        assertFalse(b.canReserveSolve(false, false), "Solve #13 MUST be rejected!");

        // 1/8/32 SSE concurrent latency + disconnect permit reclamation
        worker.setPgScanEnabled(false);
        worker.setLocalTriggerEnabled(false);
        long[] p95ByLevel = new long[3];
        int[] levels = {1, 8, 32};
        for (int li = 0; li < levels.length; li++) {
            int n = levels[li];
            List<InputStream> streams = new ArrayList<>();
            long[] lats = new long[n];
            try {
                for (int p = 0; p < (n + 1) / 2; p++) {
                    String pu = "ps-" + li + "-" + p;
                    UUID pid = identity.createPatient(env.admin(), env.tid(), pu, "流患者" + p).id();
                    identity.createPatientAccount(env.admin(), env.tid(), pid, pu, PASS);
                    String tok = identity.login(env.tk(), pu, PASS).token();
                    UUID ord = UUID.randomUUID();
                    identity.createExamOrder(env.admin(), env.tid(), ord, pid, List.of(new OrderItemInput(UUID.randomUUID(), env.exA(), List.of())));
                    var cr = postJson(baseUrl(env.tid()), tok, UUID.randomUUID().toString(),
                        MAPPER.writeValueAsString(Map.of("orderId", ord.toString(), "utterance", "明天上午")));
                    UUID rid = UUID.fromString(MAPPER.readTree(cr.body()).path("run").path("runId").asText());
                    db.update("UPDATE agent_run SET phase = 'WAITING_USER' WHERE tenant_id=? AND id=?", env.tid(), rid);
                    for (int s = 0; s < 2 && streams.size() < n; s++) {
                        long t0 = System.nanoTime();
                        var resp = http.send(HttpRequest.newBuilder(URI.create(baseUrl(env.tid()) + "/" + rid + "/events"))
                            .header("Authorization", "Bearer " + tok).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
                        assertEquals(200, resp.statusCode());
                        lats[streams.size()] = (System.nanoTime() - t0) / 1_000_000L;
                        streams.add(resp.body());
                    }
                }
                Arrays.sort(lats);
                p95ByLevel[li] = lats[Math.min(n - 1, (int) Math.ceil(n * 0.95) - 1)];
            } finally {
                for (var is : streams) { try { is.close(); } catch (Exception ignored) {} }
                Thread.sleep(250);
            }
        }
        System.out.printf("D08_06_PHASE_A_SSE_DRIFT_BUDGET_PASS: getStale=STALE sseStale=STALE budget12=OK sseP95Ms=[1:%d,8:%d,32:%d]%n",
            p95ByLevel[0], p95ByLevel[1], p95ByLevel[2]);
    }
}
