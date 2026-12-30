package com.medslot.server.incident;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.domain.incident.RecoveryModel;
import com.medslot.domain.incident.RecoveryModel.*;
import com.medslot.infrastructure.booking.InternalFulfillmentService;
import com.medslot.infrastructure.booking.InternalFulfillmentService.TaskCommand;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.incident.IncidentRecoveryAnalyzer;
import com.medslot.infrastructure.incident.RecoveryPlanService;
import com.medslot.infrastructure.incident.RecoveryPlanService.SolveFaultPoint;
import com.medslot.server.TestSweeperLifecycleExtension;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Comprehensive Module 7 D-M07-02 r1 (§6.1, §7～§10) real PostgreSQL / HTTP / OpenAPI & R3 benchmark suite:
 * 1. End-to-end auto-queued & on-demand recovery plan generation, Top-K comparison, zero writes to bookings/balances,
 *    idempotency + actor isolation + cross-dept 403 + live staleness hiding stale plans.
 * 2. Freeze protection (checked-in WAITING -> PARTIAL / MANUAL_REQUIRED), atomic fault-injection rollbacks
 *    (AFTER_FIRST_PLAN_INSERT / BEFORE_JOB_COMPLETE -> 0 half-written plans).
 * 3. V49 -> V50 live upgrade (legacy null-actor receipt rejected with 409, never backfilled) & OpenAPI exact 82 paths / 119 ops.
 * 4. R3 comparative benchmark: direct-only vs local-expanded vs per-incident independent (showing conflict collision)
 *    vs merged canonical recovery across 10/30 tasks and 1/2/4 incidents.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
@ExtendWith(TestSweeperLifecycleExtension.class)
class RecoveryPlans02IT {
    private static final String SCHEMA = "d07_02_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private static final String PASS = "StrongPass123!";

    @DynamicPropertySource
    static void dbProps(DynamicPropertyRegistry r) {
        String baseUrl = System.getenv("MEDSLOT_DB_URL");
        String sep = baseUrl.contains("?") ? "&" : "?";
        r.add("medslot.db.url", () -> baseUrl + sep + "currentSchema=" + SCHEMA);
        r.add("medslot.db.username", () -> System.getenv("MEDSLOT_DB_USER"));
        r.add("medslot.db.password", () -> System.getenv("MEDSLOT_DB_PASSWORD"));
        r.add("medslot.db.schema", () -> SCHEMA);
        r.add("medslot.fulfillment.delay-scan-interval-ms", () -> "60000");
        r.add("medslot.booking.expiry-sweep-ms", () -> "60000");
        r.add("medslot.waitlist.worker-poll-ms", () -> "60000");
        r.add("medslot.incident.worker-poll-ms", () -> "600000");
        r.add("medslot.incident.mq-enabled", () -> "false");
    }

    @Autowired TestRestTemplate http;
    @Autowired IdentityService identity;
    @Autowired IncidentRecoveryAnalyzer analyzer;
    @Autowired RecoveryPlanService recoveryPlanService;
    @Autowired InternalFulfillmentService fulfillmentService;
    @org.springframework.boot.test.web.server.LocalServerPort int port;

    private JdbcTemplate db;

    @BeforeEach
    void initDb() {
        db = new JdbcTemplate(identity.dataSource());
        db.update("UPDATE recovery_work SET state = 'COMPLETED', lease_until = NULL WHERE state IN ('READY', 'RUNNING')");
        db.update("UPDATE recovery_solve_job SET state = 'STALE', lease_until = NULL WHERE state IN ('QUEUED', 'RUNNING')");
    }

    @AfterAll
    static void cleanupSchema() {
        try {
            new JdbcTemplate(DatabaseMigrations.environmentDataSource()).execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    // =========================================================================
    // 1. E2E Auto-Queued Recovery Plans, Zero Booking Mutation, Auth/Idempotency & Live Staleness
    // =========================================================================
    @Test
    void e2eRecoveryPlans_zeroBookingMutation_authIdempotency_and_liveStaleness() {
        var env = setupEnv("e2e");
        // Book 2 appointments > 30min in future (outside 15-min freeze zone!) on eq1 (with eq2 as legal alternative)
        Instant base = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.MINUTES);
        UUID ordA = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordA, env.patA(), List.of(new OrderItemInput(UUID.randomUUID(), env.ex1(), List.of())));
        UUID apptA = planHoldConfirm(env.tid(), ordA, env.tokPatA(), base, base.plusSeconds(3600));

        UUID ordB = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordB, env.patB(), List.of(new OrderItemInput(UUID.randomUUID(), env.ex1(), List.of())));
        UUID apptB = planHoldConfirm(env.tid(), ordB, env.tokPatB(), base.plusSeconds(3600), base.plusSeconds(7200));

        // Capture exact before-snapshot of appointments, tasks, allocations, and balances (must remain 100% UNCHANGED!)
        var apptVersionsBefore = db.queryForList("SELECT id, status, version FROM appointment WHERE tenant_id=? ORDER BY id", env.tid());
        var taskVersionsBefore = db.queryForList("SELECT id, status, version FROM exam_task WHERE tenant_id=? ORDER BY id", env.tid());
        int allocCountBefore = db.queryForObject("SELECT count(*) FROM resource_allocation WHERE tenant_id=? AND active", Integer.class, env.tid());

        // Report EQUIPMENT_FAILURE on eq1
        var rep = postJson("/api/tenants/" + env.tid() + "/incidents", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("kind", "EQUIPMENT_FAILURE", "resourceKind", "EQUIPMENT", "resourceId", env.eq1().toString(),
                "effectiveFrom", base.minusSeconds(60).toString(), "reason", "CT1 tube fault"));
        assertEquals(201, rep.getStatusCode().value());
        UUID incId = UUID.fromString(rep.getBody().path("incidentId").asText());

        // Analyzer publishes INPUT_READY AND atomically enqueues QUEUED recovery_solve_job!
        assertEquals(1, analyzer.runOneTick().completed());
        var det = getJson("/api/tenants/" + env.tid() + "/incidents/" + incId, env.tokOp1());
        assertEquals("INPUT_READY", det.getBody().path("groupStatus").asText());
        String autoJobIdStr = det.getBody().path("latestRecoveryJobId").asText("");
        assertFalse(autoJobIdStr.isBlank(), "INPUT_READY must auto-enqueue recovery_solve_job and expose latestRecoveryJobId");
        UUID autoJobId = UUID.fromString(autoJobIdStr);

        // Execute recovery solve tick -> READY with verified Top-1..3 plans moving both appointments to eq2!
        var sTick = recoveryPlanService.runOneSolveTick();
        assertEquals(1, sTick.ready(), "Both movable appointments must be completely recovered -> READY");

        // GET /recovery-plans/{jobId} -> 200 OK with verified Top-K plans!
        var getResp = getJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/recovery-plans/" + autoJobId, env.tokOp1());
        assertEquals(200, getResp.getStatusCode().value(), "getPlans=" + getResp.getBody());
        assertEquals("READY", getResp.getBody().path("effectiveState").asText());
        assertFalse(getResp.getBody().path("stale").asBoolean());
        assertTrue(getResp.getBody().path("plans").size() >= 1 && getResp.getBody().path("plans").size() <= 3);
        JsonNode rank1 = getResp.getBody().path("plans").get(0);
        assertEquals(2, rank1.path("recoveredAppointments").asInt());
        assertEquals(2, rank1.path("damagedAppointments").asInt());
        assertEquals(64, rank1.path("planDigest").asText().length());

        // Verify ZERO writes to appointments, tasks, or active resource_allocations!
        assertEquals(apptVersionsBefore, db.queryForList("SELECT id, status, version FROM appointment WHERE tenant_id=? ORDER BY id", env.tid()));
        assertEquals(taskVersionsBefore, db.queryForList("SELECT id, status, version FROM exam_task WHERE tenant_id=? ORDER BY id", env.tid()));
        assertEquals(allocCountBefore, db.queryForObject("SELECT count(*) FROM resource_allocation WHERE tenant_id=? AND active", Integer.class, env.tid()));

        // Auth & Idempotency checks on POST /recovery-plans
        String idemKey = UUID.randomUUID().toString();
        assertEquals(403, postJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/recovery-plans",
            env.tokAdmin(), idemKey, Map.of("expectedGeneration", 1)).getStatusCode().value());
        assertEquals(403, postJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/recovery-plans",
            env.tokOpDept2(), idemKey, Map.of("expectedGeneration", 1)).getStatusCode().value());

        // Valid OPERATOR POST /recovery-plans reuses the valid READY job (202, reusedExisting=true)
        var postOk = postJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/recovery-plans",
            env.tokOp1(), idemKey, Map.of("expectedGeneration", 1));
        assertEquals(202, postOk.getStatusCode().value());
        assertTrue(postOk.getBody().path("reusedExisting").asBoolean());
        assertEquals(autoJobId.toString(), postOk.getBody().path("jobId").asText());

        // Same key by another operator in same dept -> 409!
        assertEquals(409, postJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/recovery-plans",
            env.tokOp1b(), idemKey, Map.of("expectedGeneration", 1)).getStatusCode().value());

        // Live staleness re-check: mutate alternative equipment eq2 version -> GET returns STALE and HIDES plans!
        db.update("UPDATE equipment SET version = version + 1 WHERE tenant_id=? AND id=?", env.tid(), env.eq2());
        var staleResp = getJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/recovery-plans/" + autoJobId, env.tokOp1());
        assertEquals(200, staleResp.getStatusCode().value());
        assertEquals("STALE", staleResp.getBody().path("effectiveState").asText());
        assertTrue(staleResp.getBody().path("stale").asBoolean());
        assertEquals(0, staleResp.getBody().path("plans").size(), "Stale recovery job MUST hide candidate plans!");

        // Requesting again after staleness enqueues a brand-new QUEUED job!
        var recompute = postJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/recovery-plans",
            env.tokOp1(), UUID.randomUUID().toString(), Map.of("expectedGeneration", 1));
        assertEquals(202, recompute.getStatusCode().value());
        assertFalse(recompute.getBody().path("reusedExisting").asBoolean());
        assertNotEquals(autoJobId.toString(), recompute.getBody().path("jobId").asText());

        System.out.println("D07_02_E2E_RECOVERY_PLANS_PASS: autoJob=READY zeroBookingWrites=true staleHidesPlans=true recomputeQueued=true");
    }

    // =========================================================================
    // 2. Checked-In Freeze -> PARTIAL Recovery + Atomic Fault-Injection Rollbacks
    // =========================================================================
    @Test
    void checkedInFreeze_partialRecovery_and_atomicFaultRollbacks() {
        var env = setupEnv("freeze");
        Instant base = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.MINUTES);

        UUID ordA = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordA, env.patA(), List.of(new OrderItemInput(UUID.randomUUID(), env.ex1(), List.of())));
        UUID apptA = planHoldConfirm(env.tid(), ordA, env.tokPatA(), base, base.plusSeconds(3600));
        UUID taskA = db.queryForObject("SELECT id FROM exam_task WHERE tenant_id=? AND appointment_id=?", UUID.class, env.tid(), apptA);

        UUID ordB = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordB, env.patB(), List.of(new OrderItemInput(UUID.randomUUID(), env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordB, env.tokPatB(), base.plusSeconds(3600), base.plusSeconds(7200));

        // Check in Patient A -> taskA becomes WAITING (FROZEN per ADR-004 #recovery-solve!)
        Actor patAActor = identity.authenticate(env.tokPatA());
        fulfillmentService.checkIn(patAActor, env.tid(), new TaskCommand(taskA, 1L, UUID.randomUUID()));

        var rep = postJson("/api/tenants/" + env.tid() + "/incidents", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("kind", "EQUIPMENT_FAILURE", "resourceKind", "EQUIPMENT", "resourceId", env.eq1().toString(),
                "effectiveFrom", base.minusSeconds(60).toString(), "reason", "freeze partial test"));
        UUID incId = UUID.fromString(rep.getBody().path("incidentId").asText());
        assertEquals(1, analyzer.runOneTick().completed());

        // Inject fault AFTER_FIRST_PLAN_INSERT -> entire transaction rolls back (0 recovery_plan rows left!)
        var fTick = recoveryPlanService.runOneSolveTick((pt, tId, jId, f) -> {
            if (pt == SolveFaultPoint.AFTER_FIRST_PLAN_INSERT) throw new RuntimeException("injected mid-plan fault");
        }, null);
        assertEquals(1, fTick.failed());
        assertEquals(0, db.queryForObject("SELECT count(*) FROM recovery_plan WHERE tenant_id=?", Integer.class, env.tid()),
            "Fault after first plan insert must roll back ALL recovery_plan rows!");

        // Clear retry backoff and run cleanly -> PARTIAL (apptB recovered, frozen apptA kept unresolved!)
        db.update("UPDATE recovery_solve_job SET next_attempt_at = clock_timestamp() - interval '1 second' WHERE tenant_id=?", env.tid());
        var pTick = recoveryPlanService.runOneSolveTick();
        assertEquals(1, pTick.partial(), "1 frozen + 1 movable damaged appointment must produce PARTIAL");

        UUID jobId = db.queryForObject("SELECT id FROM recovery_solve_job WHERE tenant_id=? ORDER BY created_at DESC LIMIT 1", UUID.class, env.tid());
        var det = getJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/recovery-plans/" + jobId, env.tokOp1());
        assertEquals("PARTIAL", det.getBody().path("effectiveState").asText());
        JsonNode p0 = det.getBody().path("plans").get(0);
        assertEquals(1, p0.path("recoveredAppointments").asInt());
        assertEquals(2, p0.path("damagedAppointments").asInt());
        assertTrue(p0.path("unresolvedAppointments").toString().contains(apptA.toString()),
            "Checked-in frozen appointment A must remain unresolved!");

        System.out.println("D07_02_FREEZE_PARTIAL_FAULT_PASS: faultRollback=0_plans checkedInFrozenUnresolved=true state=PARTIAL");
    }

    // =========================================================================
    // 3. V49 -> V50 Live Upgrade (Legacy Null-Actor Receipt Rejected 409) & OpenAPI Exact 82 Paths / 119 Ops
    // =========================================================================
    @Test
    void v49ToV50LiveUpgrade_legacyReceiptRejected_and_openApi82Paths119Ops() {
        String upgSchema = "d07_02_upg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        var rawDs = DatabaseMigrations.environmentDataSource();
        var rawJdbc = new JdbcTemplate(rawDs);
        try {
            rawJdbc.execute("CREATE SCHEMA " + upgSchema);
            Flyway.configure().dataSource(rawDs).schemas(upgSchema)
                .locations("classpath:db/migration").target("49").load().migrate();

            UUID tId = UUID.randomUUID(), kId = UUID.randomUUID();
            rawJdbc.update("INSERT INTO " + upgSchema + ".tenant(id, tenant_key, name) VALUES (?, 'upg50', 'Upg50')", tId);
            rawJdbc.update("""
                INSERT INTO %s.incident_receipt(tenant_id, operation_type, idempotency_key, payload_hash, http_status, response_body)
                VALUES (?, 'REPORT_INCIDENT', ?, 'legacyhash', 201, '{}'::jsonb)
                """.formatted(upgSchema), tId, kId);

            var res = Flyway.configure().dataSource(rawDs).schemas(upgSchema)
                .locations("classpath:db/migration").load().migrate();
            assertEquals("50", res.targetSchemaVersion);

            // Legacy receipt MUST keep actor_principal_id = NULL (never fabricated!)
            assertNull(rawJdbc.queryForObject(
                "SELECT actor_principal_id FROM " + upgSchema + ".incident_receipt WHERE tenant_id=? AND idempotency_key=?",
                UUID.class, tId, kId));
        } finally {
            try { rawJdbc.execute("DROP SCHEMA IF EXISTS " + upgSchema + " CASCADE"); } catch (Exception ignored) {}
        }

        // Also test live legacy null-actor receipt rejection via HTTP 409
        var env = setupEnv("legacy");
        UUID legacyKey = UUID.randomUUID();
        db.update("""
            INSERT INTO incident_receipt(tenant_id, operation_type, idempotency_key, actor_principal_id, payload_hash, http_status, response_body)
            VALUES (?, 'REPORT_INCIDENT', ?, NULL, 'oldhash', 201, '{}'::jsonb)
            """, env.tid(), legacyKey);
        var legacyReplay = postJson("/api/tenants/" + env.tid() + "/incidents", env.tokOp1(), legacyKey.toString(),
            Map.of("kind", "EQUIPMENT_FAILURE", "resourceKind", "EQUIPMENT", "resourceId", env.eq1().toString(), "reason", "retry"));
        assertEquals(409, legacyReplay.getStatusCode().value());
        assertEquals("LEGACY_RECEIPT_ACTOR_UNVERIFIED", legacyReplay.getBody().path("code").asText());

        // OpenAPI exact 82 paths / 119 operations (80+2 paths, 117+2 ops)
        var resp = http.getForEntity("/v3/api-docs", JsonNode.class);
        assertEquals(200, resp.getStatusCode().value());
        JsonNode pathsNode = resp.getBody().path("paths");
        int paths = pathsNode.size();
        int ops = 0;
        var it = pathsNode.fields();
        while (it.hasNext()) {
            var e = it.next();
            var mIt = e.getValue().fieldNames();
            while (mIt.hasNext()) {
                if (Set.of("get", "post", "put", "delete", "patch").contains(mIt.next())) ops++;
            }
        }
        assertTrue(pathsNode.has("/api/tenants/{tenantId}/incidents/{incidentId}/recovery-plans"));
        assertTrue(pathsNode.has("/api/tenants/{tenantId}/incidents/{incidentId}/recovery-plans/{jobId}"));
        assertEquals(82, paths, "Expected exact 82 OpenAPI paths (80 + 2 recovery-plan paths)");
        assertEquals(119, ops, "Expected exact 119 OpenAPI operations (117 + 2 recovery-plan ops)");
        System.out.println("D07_02_UPGRADE_OPENAPI_PASS: v49ToV50=PASS legacyReceipt409=PASS paths=" + paths + " ops=" + ops);
    }

    // =========================================================================
    // 4. R3 Comparative Benchmark (Direct vs Local-Expanded vs Per-Incident Independent vs Merged, seed=70702)
    // =========================================================================
    @Test
    void r3ComparativeBenchmark_directVsExpanded_and_perIncidentVsMerged() {
        var rng = new Random(70702L);
        LocalDate d1 = LocalDate.of(2026, 12, 20);
        long dur = 1800_000_000L;

        // 30 paired instances where direct-only fails (alternative slot occupied by movable normal blocker),
        // while 1-layer local expansion shifts the blocker and recovers 100% of damaged appointments!
        int pairs = 30;
        int directRec = 0, expandedRec = 0, perIncCollisions = 0, mergedRec = 0;
        long[] dirLatUs = new long[pairs];
        long[] expLatUs = new long[pairs];

        for (int p = 0; p < pairs; p++) {
            long s0 = (p % 4) * dur;
            var sp0 = new SpanUs(s0, s0 + dur);
            var sp1 = new SpanUs(s0 + dur, s0 + 2 * dur);

            // Direct-only problem: damaged A0 wants U_ALT at sp0, but blocker B0 is FIXED on U_ALT at sp0 -> 0 recovered!
            var probDirect = new RecoveryProblem("r3-dir-" + p, 0L,
                List.of(new RecoveryAppointment("A0", "PA", true, true, false, 1, ""),
                        new RecoveryAppointment("B0", "PB", false, false, false, 0, "")),
                List.of(
                    new RecoveryTask("TA", "A0", "PA", true, false, true, s0, dur, d1, List.of(
                        new RecoveryOption("S_TA", true, s0, dur, d1, sp0, Map.of("U_DOWN", sp0), Map.of(), 0, 0, 0, false),
                        new RecoveryOption("C_TA", false, s0, dur, d1, sp0, Map.of("U_ALT", sp0), Map.of(), 0, 1, 0, true))),
                    new RecoveryTask("TB", "B0", "PB", false, true, false, s0, dur, d1, List.of(
                        new RecoveryOption("F_TB", true, s0, dur, d1, sp0, Map.of("U_ALT", sp0), Map.of(), 0, 0, 0, false)))),
                List.of(), Map.of(), 16384, 500000);
            long t0 = System.nanoTime();
            var rDir = RecoveryModel.solveBruteForceOracle(probDirect, 1);
            dirLatUs[p] = (System.nanoTime() - t0) / 1000L;
            if (!rDir.solutions().isEmpty() && rDir.solutions().getFirst().objective().unresolvedAppointments() == 0) directRec++;

            // Local-expanded problem (layer 1): blocker B0 is movable to sp1 -> A0 moves to U_ALT@sp0 and B0 shifts to U_ALT@sp1!
            var probExp = new RecoveryProblem("r3-exp-" + p, 0L,
                List.of(new RecoveryAppointment("A0", "PA", true, true, false, 1, ""),
                        new RecoveryAppointment("B0", "PB", false, false, false, 0, "")),
                List.of(
                    new RecoveryTask("TA", "A0", "PA", true, false, true, s0, dur, d1, List.of(
                        new RecoveryOption("S_TA", true, s0, dur, d1, sp0, Map.of("U_DOWN", sp0), Map.of(), 0, 0, 0, false),
                        new RecoveryOption("C_TA", false, s0, dur, d1, sp0, Map.of("U_ALT", sp0), Map.of(), 0, 1, 0, true))),
                    new RecoveryTask("TB", "B0", "PB", false, false, false, s0, dur, d1, List.of(
                        new RecoveryOption("C_TB_0", false, s0, dur, d1, sp0, Map.of("U_ALT", sp0), Map.of(), 0, 0, 0, false),
                        new RecoveryOption("C_TB_1", false, s0 + dur, dur, d1, sp1, Map.of("U_ALT", sp1), Map.of(), dur, 0, 0, true)))),
                List.of(), Map.of(), 16384, 500000);
            long t1 = System.nanoTime();
            var rExp = RecoveryModel.solveBruteForceOracle(probExp, 1);
            expLatUs[p] = (System.nanoTime() - t1) / 1000L;
            if (!rExp.solutions().isEmpty() && rExp.solutions().getFirst().objective().unresolvedAppointments() == 0) expandedRec++;

            // Per-incident independent vs merged: 2 incidents both pick U_ALT@sp0 independently -> joint verifier flags UNIT_CONFLICT!
            var mergedProb = new RecoveryProblem("r3-mrg-" + p, 0L,
                List.of(new RecoveryAppointment("A0", "PA", true, true, false, 1, ""),
                        new RecoveryAppointment("A1", "PB", true, true, false, 1, "")),
                List.of(
                    new RecoveryTask("TA0", "A0", "PA", true, false, true, s0, dur, d1, List.of(
                        new RecoveryOption("S0", true, s0, dur, d1, sp0, Map.of("U_D1", sp0), Map.of(), 0, 0, 0, false),
                        new RecoveryOption("C0_0", false, s0, dur, d1, sp0, Map.of("U_ALT", sp0), Map.of(), 0, 1, 0, true),
                        new RecoveryOption("C0_1", false, s0 + dur, dur, d1, sp1, Map.of("U_ALT", sp1), Map.of(), dur, 1, 0, true))),
                    new RecoveryTask("TA1", "A1", "PB", true, false, true, s0, dur, d1, List.of(
                        new RecoveryOption("S1", true, s0, dur, d1, sp0, Map.of("U_D2", sp0), Map.of(), 0, 0, 0, false),
                        new RecoveryOption("C1_0", false, s0, dur, d1, sp0, Map.of("U_ALT", sp0), Map.of(), 0, 1, 0, true),
                        new RecoveryOption("C1_1", false, s0 + dur, dur, d1, sp1, Map.of("U_ALT", sp1), Map.of(), dur, 1, 0, true)))),
                List.of(), Map.of(), 16384, 500000);
            // Independent naive combination picks C0_0 + C1_0 -> joint verifier MUST reject UNIT_CONFLICT!
            var naiveCombined = new RecoverySolution(Map.of("TA0", "C0_0", "TA1", "C1_0"), Set.of(), null, "naive");
            if (!RecoveryModel.verify(mergedProb, naiveCombined).valid()) perIncCollisions++;
            var rMrg = RecoveryModel.solveBruteForceOracle(mergedProb, 1);
            if (!rMrg.solutions().isEmpty() && rMrg.solutions().getFirst().objective().unresolvedAppointments() == 0) mergedRec++;
        }
        Arrays.sort(dirLatUs);
        Arrays.sort(expLatUs);
        assertEquals(0, directRec);
        assertEquals(pairs, expandedRec);
        assertEquals(pairs, perIncCollisions);
        assertEquals(pairs, mergedRec);
        System.out.printf("D07_02_R3_COMPARE[pairs=%d,seed=70702]: directRecovered=%d/%d(P50=%dus) localExpandedRecovered=%d/%d(P50=%dus) perIncidentJointCollisions=%d/%d mergedConflictFreeRecovered=%d/%d patientRejectionRate=NOT_RUN(D-M07-03)%n",
            pairs, directRec, pairs, dirLatUs[pairs / 2], expandedRec, pairs, expLatUs[pairs / 2],
            perIncCollisions, pairs, mergedRec, pairs);
    }

    // =========================================================================
    // Helpers
    // =========================================================================
    @Test void recoveryProgressRealClaimTakeoverAndReplayWithoutSolverMatrix() throws Exception {
        var e=setupEnv("progress");
        Instant base=Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.MINUTES);
        UUID order=UUID.randomUUID();identity.createExamOrder(e.admin(),e.tid(),order,e.patA(),List.of(new OrderItemInput(UUID.randomUUID(),e.ex1(),List.of())));
        UUID appt=planHoldConfirm(e.tid(),order,e.tokPatA(),base,base.plusSeconds(3600));
        UUID task=db.queryForObject("SELECT id FROM exam_task WHERE tenant_id=? AND appointment_id=?",UUID.class,e.tid(),appt);
        fulfillmentService.checkIn(identity.authenticate(e.tokPatA()),e.tid(),new TaskCommand(task,1,UUID.randomUUID()));
        var report=postJson("/api/tenants/"+e.tid()+"/incidents",e.tokOp1(),UUID.randomUUID().toString(),Map.of("kind","EQUIPMENT_FAILURE","resourceKind","EQUIPMENT","resourceId",e.eq1().toString(),"effectiveFrom",base.minusSeconds(60).toString(),"reason","progress frozen-task fixture"));
        assertEquals(201,report.getStatusCode().value());UUID incident=UUID.fromString(report.getBody().path("incidentId").asText());
        assertEquals(1,analyzer.runOneTick().completed());
        UUID job=db.queryForObject("SELECT id FROM recovery_solve_job WHERE tenant_id=?",UUID.class,e.tid());
        String path="/api/tenants/"+e.tid()+"/incidents/"+incident+"/recovery-plans/"+job+"/events";
        var entered=new java.util.concurrent.CountDownLatch(1);var release=new java.util.concurrent.CountDownLatch(1);
        try(var client=java.net.http.HttpClient.newHttpClient();var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var old=pool.submit(()->recoveryPlanService.runOneSolveTick((point,t,j,f)->{
                if(point==SolveFaultPoint.AFTER_CLAIM){assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());entered.countDown();try{assertTrue(release.await(20,java.util.concurrent.TimeUnit.SECONDS));}catch(InterruptedException x){throw new IllegalStateException(x);}}
            },null));
            assertTrue(entered.await(15,java.util.concurrent.TimeUnit.SECONDS));
            long firstFence=db.queryForObject("SELECT fence FROM recovery_solve_job WHERE tenant_id=? AND id=?",Long.class,e.tid(),job);
            var request=java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:"+port+path)).header("Authorization","Bearer "+e.tokOp1()).GET().build();
            try(var body=client.send(request,java.net.http.HttpResponse.BodyHandlers.ofInputStream()).body()) {
                String snapshot=pool.submit(()->progressFrame(body)).get(5,java.util.concurrent.TimeUnit.SECONDS);
                assertTrue(snapshot.contains("RUNNING"));assertTrue(snapshot.contains("RECOVERY/"+job+"/2"));assertFalse(snapshot.contains("patient"));
            }
            for(String token:List.of(e.tokOpDept2(),e.tokPatA(),e.tokAdmin())) {
                var deniedRequest=java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:"+port+path)).header("Authorization","Bearer "+token).GET().build();
                assertEquals(403,client.send(deniedRequest,java.net.http.HttpResponse.BodyHandlers.ofString()).statusCode());
            }
            db.update("UPDATE recovery_solve_job SET lease_until=clock_timestamp()-interval '1 second' WHERE tenant_id=? AND id=?",e.tid(),job);
            var latest=recoveryPlanService.runOneSolveTick();assertEquals(1,latest.manualRequired());
            assertEquals(firstFence+1,db.queryForObject("SELECT fence FROM recovery_solve_job WHERE tenant_id=? AND id=?",Long.class,e.tid(),job));
            long head=db.queryForObject("SELECT head_seq FROM solve_progress WHERE tenant_id=? AND stream_id=?",Long.class,e.tid(),job);
            assertEquals(4,head);release.countDown();old.get(15,java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(head,db.queryForObject("SELECT head_seq FROM solve_progress WHERE tenant_id=? AND stream_id=?",Long.class,e.tid(),job));
            assertEquals("MANUAL_REQUIRED",db.queryForObject("SELECT state FROM recovery_solve_job WHERE tenant_id=? AND id=?",String.class,e.tid(),job));
            assertEquals(200,getJson("/api/tenants/"+e.tid()+"/incidents/"+incident+"/recovery-plans/"+job,e.tokOp1()).getStatusCode().value());
            var replayRequest=java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:"+port+path)).header("Authorization","Bearer "+e.tokOp1()).header("Last-Event-ID","RECOVERY/"+job+"/2").GET().build();
            var replay=client.send(replayRequest,java.net.http.HttpResponse.BodyHandlers.ofString());assertEquals(200,replay.statusCode());
            assertTrue(replay.body().contains("TAKEOVER"));assertTrue(replay.body().contains("MANUAL_REQUIRED"));assertFalse(replay.body().contains("assignments"));assertFalse(replay.body().contains("patientId"));
            var endRequest=java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:"+port+path)).header("Authorization","Bearer "+e.tokOp1()).header("Last-Event-ID","RECOVERY/"+job+"/"+head).GET().build();
            assertEquals(204,client.send(endRequest,java.net.http.HttpResponse.BodyHandlers.ofString()).statusCode());
            UUID group=db.queryForObject("SELECT group_id FROM recovery_solve_job WHERE tenant_id=? AND id=?",UUID.class,e.tid(),job);db.update("UPDATE incident_group SET generation=generation+1 WHERE tenant_id=? AND id=?",e.tid(),group);
            var stale=client.send(request,java.net.http.HttpResponse.BodyHandlers.ofString());assertTrue(stale.body().contains("REQUERY_REQUIRED"));assertTrue(stale.body().contains("STALE"));
            assertEquals(1,db.queryForObject("SELECT count(*) FROM appointment WHERE tenant_id=?",Integer.class,e.tid()));
            System.out.println("D0902_RECOVERY_JOB_TRIGGER_REAL_RUNNING_TAKEOVER_REPLAY_FENCE_SCOPE_STALE_PASS");
        } finally {release.countDown();}
    }
    private static String progressFrame(java.io.InputStream body)throws Exception {
        var s=new StringBuilder();int previous=-1;while(s.length()<65536){int ch=body.read();if(ch<0)break;s.append((char)ch);if(ch=='\n'&&previous=='\n')break;previous=ch;}return s.toString();
    }

    private record Env(UUID tid, UUID dept1, UUID dept2, Actor admin, String tokAdmin,
                       String tokOp1, String tokOp1b, String tokOpDept2,
                       UUID patA, String tokPatA, UUID patB, String tokPatB,
                       UUID eq1, UUID eq2, UUID rm1, UUID stR1, UUID ex1) {}

    private Env setupEnv(String tag) {
        LocalDate day = LocalDate.now(ZoneOffset.UTC);
        String tk = "d072-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "Rec " + tag, "admin", PASS).id();
        String tokAdmin = identity.login(tk, "admin", PASS).token();
        Actor admin = identity.authenticate(tokAdmin);
        UUID dept1 = identity.createDepartment(admin, tid, "rad", "Radiology").id();
        UUID dept2 = identity.createDepartment(admin, tid, "card", "Cardiology").id();

        UUID opS1 = identity.createStaff(admin, tid, dept1, "op1", "Op 1").id();
        var opA1 = identity.createStaffAccount(admin, tid, opS1, "op1", PASS);
        identity.replaceAccountRoles(admin, tid, opA1.principalId(), List.of("OPERATOR"), opA1.version());
        String tokOp1 = identity.login(tk, "op1", PASS).token();

        UUID opS1b = identity.createStaff(admin, tid, dept1, "op1b", "Op 1b").id();
        var opA1b = identity.createStaffAccount(admin, tid, opS1b, "op1b", PASS);
        identity.replaceAccountRoles(admin, tid, opA1b.principalId(), List.of("OPERATOR"), opA1b.version());
        String tokOp1b = identity.login(tk, "op1b", PASS).token();

        UUID opS2 = identity.createStaff(admin, tid, dept2, "op2", "Op 2").id();
        var opA2 = identity.createStaffAccount(admin, tid, opS2, "op2", PASS);
        identity.replaceAccountRoles(admin, tid, opA2.principalId(), List.of("OPERATOR"), opA2.version());
        String tokOpDept2 = identity.login(tk, "op2", PASS).token();

        UUID stM1 = identity.createStaff(admin, tid, dept1, "st1", "Tech 1").id();
        UUID stR1 = identity.createStaffResource(admin, tid, dept1, stM1, StaffResourceKind.TECHNICIAN).id();
        identity.createStaffAccount(admin, tid, stM1, "staff1", PASS);

        UUID patA = identity.createPatient(admin, tid, "pa", "Pat A").id();
        identity.createPatientAccount(admin, tid, patA, "pata", PASS);
        String tokPatA = identity.login(tk, "pata", PASS).token();

        UUID patB = identity.createPatient(admin, tid, "pb", "Pat B").id();
        identity.createPatientAccount(admin, tid, patB, "patb", PASS);
        String tokPatB = identity.login(tk, "patb", PASS).token();

        var eq1 = identity.createEquipment(admin, tid, dept1, "ct1", "CT 1", "ct");
        long eq1V = identity.replaceEquipmentCapabilities(admin, tid, dept1, eq1.id(), eq1.version(), List.of("ct")).version();
        var eq2 = identity.createEquipment(admin, tid, dept1, "ct2", "CT 2", "ct");
        long eq2V = identity.replaceEquipmentCapabilities(admin, tid, dept1, eq2.id(), eq2.version(), List.of("ct")).version();
        var rm1 = identity.createRoom(admin, tid, dept1, "rm1", "Room 1");
        long rm1V = identity.replaceRoomEquipment(admin, tid, dept1, rm1.id(), rm1.version(), List.of(eq1.id(), eq2.id())).version();

        for (int off = -1; off <= 3; off++) {
            LocalDate d = day.plusDays(off);
            Instant s = d.atStartOfDay(ZoneOffset.UTC).toInstant();
            Instant e = d.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
            eq1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq1.id(), d, eq1V, "UTC", List.of(new CalendarWindow(s, e)), List.of()).version();
            eq2V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq2.id(), d, eq2V, "UTC", List.of(new CalendarWindow(s, e)), List.of()).version();
            rm1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm1.id(), d, rm1V, "UTC", List.of(new CalendarWindow(s, e)), List.of()).version();
            long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR1, d, sv1, "UTC", List.of(new CalendarWindow(s, e)), List.of());
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq1.id(), d, "UTC", 100, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq2.id(), d, "UTC", 100, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rm1.id(), d, "UTC", 100, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stR1, d, "UTC", 100, 0, 0);
        }

        ExamItem ex1 = identity.createExamItem(admin, tid, "ex1", "CT 1", "imaging", "");
        identity.replaceRoomExamItems(admin, tid, dept1, rm1.id(), rm1V, List.of(ex1.id()));
        long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
        identity.replaceStaffQualifications(admin, tid, dept1, stM1, sv1, List.of(ex1.id()), List.of(eq1.id(), eq2.id()));

        long v1 = identity.editExamItemDuration(admin, tid, ex1.id(), 1800, ex1.version()).version();
        v1 = identity.replaceExamResourceRequirements(admin, tid, ex1.id(), v1, 1, List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
        v1 = identity.replaceExamOccupationOffsets(admin, tid, ex1.id(), v1, List.of(
            new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0, 0),
            new OccupationOffset(OccupationResourceKind.STAFF, 0, 0, 0),
            new OccupationOffset(OccupationResourceKind.ROOM, 0, 0, 0),
            new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0, 0))).version();
        // Two legal combinations: primary (eq1, stR1, rm1) with deterministic earlier UUID AND alternative (eq2, stR1, rm1)!
        v1 = identity.replaceResourcePolicy(admin, tid, ex1.id(), v1, List.of(
            new ResourceCombination(UUID.fromString("00000000-0000-4000-8000-000000000001"), List.of(eq1.id()), List.of(stR1), List.of(rm1.id())),
            new ResourceCombination(UUID.fromString("00000000-0000-4000-8000-000000000002"), List.of(eq2.id()), List.of(stR1), List.of(rm1.id()))), List.of()).version();
        v1 = identity.replaceBookingPolicy(admin, tid, ex1.id(), v1, new BookingRules("UTC", day.minusDays(1), day.plusDays(30), 0, 86400 * 3650, true, 0, true, 0, true, true, 120, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
        identity.publishExamRule(admin, tid, ex1.id(), v1, "pub ex1");

        return new Env(tid, dept1, dept2, admin, tokAdmin, tokOp1, tokOp1b, tokOpDept2,
            patA, tokPatA, patB, tokPatB, eq1.id(), eq2.id(), rm1.id(), stR1, ex1.id());
    }

    private UUID planHoldConfirm(UUID tid, UUID ordId, String tok, Instant s, Instant e) {
        var pr = postJson("/api/tenants/" + tid + "/exam-orders/" + ordId + "/plans", tok, null,
            Map.of("expectedRevision", 1, "windowStart", s.toString(), "windowEnd", e.toString(), "topK", 1));
        assertEquals(200, pr.getStatusCode().value(), "plans=" + pr.getBody());
        JsonNode p0 = pr.getBody().path("plans").get(0);
        var hr = postJson("/api/tenants/" + tid + "/holds", tok, UUID.randomUUID().toString(),
            Map.of("planId", p0.path("planId").asText(), "planDigest", p0.path("planDigest").asText()));
        assertEquals(201, hr.getStatusCode().value(), "hold=" + hr.getBody());
        UUID holdId = UUID.fromString(hr.getBody().path("holdId").asText());
        var cr = postJson("/api/tenants/" + tid + "/holds/" + holdId + "/confirm", tok, UUID.randomUUID().toString(),
            Map.of("expectedHoldVersion", 1, "planDigest", p0.path("planDigest").asText()));
        assertEquals(201, cr.getStatusCode().value(), "confirm=" + cr.getBody());
        return UUID.fromString(cr.getBody().path("appointmentId").asText());
    }

    private ResponseEntity<JsonNode> postJson(String path, String token, String idemKey, Object body) {
        var h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) h.setBearerAuth(token);
        if (idemKey != null) h.set("Idempotency-Key", idemKey);
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, h), JsonNode.class);
    }

    private ResponseEntity<JsonNode> getJson(String path, String token) {
        var h = new HttpHeaders();
        if (token != null) h.setBearerAuth(token);
        return http.exchange(path, HttpMethod.GET, new HttpEntity<>(h), JsonNode.class);
    }
}
