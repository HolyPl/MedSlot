package com.medslot.server.incident;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.incident.IncidentRecoveryAnalyzer;
import com.medslot.infrastructure.incident.RecoveryAuthorizationService;
import com.medslot.infrastructure.incident.RecoveryCaseService;
import com.medslot.infrastructure.incident.RecoveryPlanService;
import com.medslot.infrastructure.incident.RecoveryPublishService;
import com.medslot.infrastructure.incident.RecoveryPublishService.*;
import com.medslot.server.TestSweeperLifecycleExtension;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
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
 * D-M07-03B §23 Full Real PG / Real HTTP / Real Linux Docker CP-SAT E2E Verification Suite:
 * 1. Full lifecycle: confirm -> fault -> solve -> dual-operator approval -> patient consent
 *    -> atomic commit -> verify RECOVERY appointment_change & Outbox -> staged resource recovery -> explicit resolve.
 * 2. All 8 CommitFaultPoint rollback stages with zero DB drift, followed by clean commit.
 * 3. Real 2-thread CyclicBarrier race (commit vs patient revoke) + manual recovery_case lifecycle & handoff resolution.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
@ExtendWith(TestSweeperLifecycleExtension.class)
class RecoveryPublish03BE2EIT {
    private static final String SCHEMA = "d07_03b_e2e_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private static final String PASS = "StrongPass123!";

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

    @Autowired TestRestTemplate http;
    @Autowired IdentityService identity;
    @Autowired IncidentRecoveryAnalyzer analyzer;
    @Autowired RecoveryPlanService recoveryPlanService;
    @Autowired RecoveryPublishService publishService;
    @Autowired RecoveryCaseService caseService;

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

    @Test
    void s23_fullLifecycle_commit_outbox_resourceRecovery_explicitResolve() {
        var env = setupEnv("full");
        Instant base = Instant.now().plusSeconds(7200).truncatedTo(ChronoUnit.HOURS);

        UUID itemA = UUID.randomUUID(), ordA = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordA, env.patA(), List.of(new OrderItemInput(itemA, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordA, env.tokPatA(), base, base.plusSeconds(3600),
            Map.of("constraints", Map.of("preferredEquipmentIds", Map.of(itemA.toString(), List.of(env.eq1().toString())))));

        UUID itemB = UUID.randomUUID(), ordB = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordB, env.patB(), List.of(new OrderItemInput(itemB, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordB, env.tokPatB(), base.plusSeconds(1800), base.plusSeconds(5400),
            Map.of("constraints", Map.of("preferredEquipmentIds", Map.of(itemB.toString(), List.of(env.eq1().toString())))));

        RecoveryAuthorizationService.setApprovalPolicyForFixture(db, env.tid(), true, env.admin().id());
        var rep = postJson("/api/tenants/" + env.tid() + "/incidents", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("kind", "EQUIPMENT_FAILURE", "resourceKind", "EQUIPMENT", "resourceId", env.eq1().toString(),
                "effectiveFrom", base.minusSeconds(60).toString(), "reason", "CT1 fault"));
        assertEquals(201, rep.getStatusCode().value());
        UUID incId = UUID.fromString(rep.getBody().path("incidentId").asText());
        assertEquals(1, analyzer.runOneTick().completed());
        UUID jobId = UUID.fromString(getJson("/api/tenants/" + env.tid() + "/incidents/" + incId, env.tokOp1())
            .getBody().path("latestRecoveryJobId").asText());
        assertEquals(1, recoveryPlanService.runOneSolveTick().ready());

        var plansResp = getJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/recovery-plans/" + jobId, env.tokOp1());
        JsonNode plans = plansResp.getBody().path("plans");
        JsonNode chosen = plans.size() >= 2 ? plans.get(1) : plans.get(0);
        long gen = plansResp.getBody().path("generation").asLong();

        // Submit -> Approve -> Both patients Accept
        var sub = postJson("/api/tenants/" + env.tid() + "/recovery-reviews", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("incidentId", incId.toString(), "jobId", jobId.toString(),
                "planId", chosen.path("planId").asText(), "planDigest", chosen.path("planDigest").asText(),
                "expectedGeneration", gen));
        assertEquals(201, sub.getStatusCode().value());
        UUID reviewId = UUID.fromString(sub.getBody().path("reviewId").asText());
        String authDigest = sub.getBody().path("authDigest").asText();

        var app = postJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + reviewId + "/decisions",
            env.tokOp2(), UUID.randomUUID().toString(),
            Map.of("action", "APPROVE", "authDigest", authDigest, "expectedVersion", 1));
        assertEquals(200, app.getStatusCode().value());

        for (String tok : List.of(env.tokPatA(), env.tokPatB())) {
            JsonNode c = getJson("/api/tenants/" + env.tid() + "/me/recovery-consents", tok).getBody().path("items").get(0);
            var acc = postJson("/api/tenants/" + env.tid() + "/me/recovery-consents/" + c.path("requestId").asText() + "/decisions",
                tok, UUID.randomUUID().toString(),
                Map.of("action", "ACCEPT", "viewDigest", c.path("viewDigest").asText(), "expectedVersion", 1));
            assertEquals(200, acc.getStatusCode().value());
        }

        var revReady = getJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + reviewId, env.tokOp1()).getBody();
        assertEquals("AUTHORIZED_PENDING_COMMIT", revReady.path("status").asText());
        long revVer = revReady.path("version").asLong();

        // Resolving BEFORE commit must be rejected (409 ACTIVE_REVIEW_IN_FLIGHT)
        var resBefore = postJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/resolve",
            env.tokOp1(), UUID.randomUUID().toString(), Map.of("expectedFactVersion", 1, "expectedGeneration", gen));
        assertEquals(409, resBefore.getStatusCode().value());

        // Atomic multi-appointment commit -> 200 COMMITTED
        UUID commitKey = UUID.randomUUID();
        var commitResp = postJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + reviewId + "/commit",
            env.tokOp1(), commitKey.toString(), Map.of("authDigest", authDigest, "expectedVersion", revVer));
        assertEquals(200, commitResp.getStatusCode().value(), "commit failed: " + commitResp.getBody());
        assertEquals("COMMITTED", commitResp.getBody().path("status").asText());
        UUID commitId = UUID.fromString(commitResp.getBody().path("commitId").asText());
        assertEquals(2, commitResp.getBody().path("appointments").size());

        // Idempotent replay with same key -> 200 with same commitId
        var commitReplay = postJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + reviewId + "/commit",
            env.tokOp1(), commitKey.toString(), Map.of("authDigest", authDigest, "expectedVersion", revVer));
        assertEquals(200, commitReplay.getStatusCode().value());
        assertEquals(commitId.toString(), commitReplay.getBody().path("commitId").asText());

        // Different key -> 409 REVIEW_ALREADY_CONSUMED
        var commitDup = postJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + reviewId + "/commit",
            env.tokOp1(), UUID.randomUUID().toString(), Map.of("authDigest", authDigest, "expectedVersion", revVer));
        assertEquals(409, commitDup.getStatusCode().value());

        // GET review must show COMMITTED (never falsely STALE!) with commitId
        var revAfter = getJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + reviewId, env.tokOp1()).getBody();
        assertEquals("COMMITTED", revAfter.path("status").asText());
        assertEquals("COMMITTED", revAfter.path("effectiveState").asText());
        assertEquals(commitId.toString(), revAfter.path("commitId").asText());

        // Verify RECOVERY appointment_change rows & Outbox events
        Integer recChanges = db.queryForObject(
            "SELECT COUNT(*) FROM appointment_change WHERE tenant_id=? AND purpose='RECOVERY' AND recovery_commit_id=? AND state='APPLIED'",
            Integer.class, env.tid(), commitId);
        assertEquals(2, recChanges);
        Integer batchEvents = db.queryForObject(
            "SELECT COUNT(*) FROM outbox_event WHERE tenant_id=? AND envelope->>'eventType'='RecoveryBatchCommitted'",
            Integer.class, env.tid().toString());
        assertEquals(1, batchEvents);

        // Resolving while eq1 is STILL UNAVAILABLE must be rejected (409 RESOURCE_NOT_RECOVERED)
        var resWhileDown = postJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/resolve",
            env.tokOp1(), UUID.randomUUID().toString(), Map.of("expectedFactVersion", 1, "expectedGeneration", gen));
        assertEquals(409, resWhileDown.getStatusCode().value());
        assertEquals("RESOURCE_NOT_RECOVERED", resWhileDown.getBody().path("code").asText());

        // Staged resource recovery: UNAVAILABLE -> RECOVERY_PENDING -> AVAILABLE
        long eq1Ver = db.queryForObject("SELECT version FROM equipment WHERE tenant_id=? AND id=?", Long.class, env.tid(), env.eq1());
        var rec1 = postJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/resource-recovery",
            env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("targetStatus", "RECOVERY_PENDING", "expectedIncidentVersion", 1, "expectedResourceVersion", eq1Ver, "reason", "Tech dispatched"));
        assertEquals(200, rec1.getStatusCode().value());
        long eq1Ver2 = db.queryForObject("SELECT version FROM equipment WHERE tenant_id=? AND id=?", Long.class, env.tid(), env.eq1());
        var rec2 = postJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/resource-recovery",
            env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("targetStatus", "AVAILABLE", "expectedIncidentVersion", 2, "expectedResourceVersion", eq1Ver2, "reason", "Repaired & verified"));
        assertEquals(200, rec2.getStatusCode().value());

        // Now explicit resolve succeeds (reading live generation after staged resource recovery)!
        long liveGen = getJson("/api/tenants/" + env.tid() + "/incidents/" + incId, env.tokOp1())
            .getBody().path("groupGeneration").asLong();
        var resOk = postJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/resolve",
            env.tokOp1(), UUID.randomUUID().toString(), Map.of("expectedFactVersion", 3, "expectedGeneration", liveGen));
        assertEquals(200, resOk.getStatusCode().value(), "resolve failed: " + resOk.getBody());
        assertEquals("RESOLVED", resOk.getBody().path("status").asText());
        assertEquals(2, resOk.getBody().path("requiredTaskCount").asInt());
        assertEquals(2, resOk.getBody().path("resolvedTaskCount").asInt());
    }

    @Test
    void s23_faultInjectionRollback_all8Stages_zeroPartialMutation() {
        var env = setupEnv("fault");
        Instant base = Instant.now().plusSeconds(7200).truncatedTo(ChronoUnit.HOURS);

        UUID itemA = UUID.randomUUID(), ordA = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordA, env.patA(), List.of(new OrderItemInput(itemA, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordA, env.tokPatA(), base, base.plusSeconds(3600),
            Map.of("constraints", Map.of("preferredEquipmentIds", Map.of(itemA.toString(), List.of(env.eq1().toString())))));

        UUID itemB = UUID.randomUUID(), ordB = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordB, env.patB(), List.of(new OrderItemInput(itemB, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordB, env.tokPatB(), base.plusSeconds(1800), base.plusSeconds(5400),
            Map.of("constraints", Map.of("preferredEquipmentIds", Map.of(itemB.toString(), List.of(env.eq1().toString())))));

        RecoveryAuthorizationService.setApprovalPolicyForFixture(db, env.tid(), true, env.admin().id());
        var rep = postJson("/api/tenants/" + env.tid() + "/incidents", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("kind", "EQUIPMENT_FAILURE", "resourceKind", "EQUIPMENT", "resourceId", env.eq1().toString(),
                "effectiveFrom", base.minusSeconds(60).toString(), "reason", "CT1 fault"));
        UUID incId = UUID.fromString(rep.getBody().path("incidentId").asText());
        assertEquals(1, analyzer.runOneTick().completed());
        UUID jobId = UUID.fromString(getJson("/api/tenants/" + env.tid() + "/incidents/" + incId, env.tokOp1())
            .getBody().path("latestRecoveryJobId").asText());
        assertEquals(1, recoveryPlanService.runOneSolveTick().ready());

        var plansResp = getJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/recovery-plans/" + jobId, env.tokOp1());
        JsonNode p0 = plansResp.getBody().path("plans").get(0);
        long gen = plansResp.getBody().path("generation").asLong();

        var sub = postJson("/api/tenants/" + env.tid() + "/recovery-reviews", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("incidentId", incId.toString(), "jobId", jobId.toString(),
                "planId", p0.path("planId").asText(), "planDigest", p0.path("planDigest").asText(),
                "expectedGeneration", gen));
        UUID reviewId = UUID.fromString(sub.getBody().path("reviewId").asText());
        String authDigest = sub.getBody().path("authDigest").asText();

        postJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + reviewId + "/decisions",
            env.tokOp2(), UUID.randomUUID().toString(),
            Map.of("action", "APPROVE", "authDigest", authDigest, "expectedVersion", 1));
        for (String tok : List.of(env.tokPatA(), env.tokPatB())) {
            JsonNode c = getJson("/api/tenants/" + env.tid() + "/me/recovery-consents", tok).getBody().path("items").get(0);
            postJson("/api/tenants/" + env.tid() + "/me/recovery-consents/" + c.path("requestId").asText() + "/decisions",
                tok, UUID.randomUUID().toString(),
                Map.of("action", "ACCEPT", "viewDigest", c.path("viewDigest").asText(), "expectedVersion", 1));
        }
        long revVer = getJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + reviewId, env.tokOp1())
            .getBody().path("version").asLong();

        var apptSnap = db.queryForList("SELECT id, status, version FROM appointment WHERE tenant_id=? ORDER BY id", env.tid());
        var allocSnap = db.queryForList("SELECT hold_id, item_id, unit_id, active, span::text FROM resource_allocation WHERE tenant_id=? ORDER BY hold_id, item_id, unit_id", env.tid());
        var stockSnap = db.queryForList("SELECT consumable_id, reserved, consumed, version FROM stock_balance WHERE tenant_id=? ORDER BY consumable_id", env.tid());
        var quotaSnap = db.queryForList("SELECT bucket_id, general_held, general_used, version FROM quota_balance WHERE tenant_id=? ORDER BY bucket_id", env.tid());
        var outboxBefore = db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE tenant_id=?", Integer.class, env.tid().toString());

        Actor op1Actor = identity.authenticate(env.tokOp1());
        for (CommitFaultPoint fp : CommitFaultPoint.values()) {
            assertThrows(RuntimeException.class, () -> publishService.commitReview(
                op1Actor, env.tid(), reviewId, UUID.randomUUID(),
                new CommitReviewCommand(authDigest, revVer),
                stage -> { if (stage == fp) throw new RuntimeException("INJECTED_FAULT_" + fp); }));

            // Bidirectional full rollback check
            assertEquals("AUTHORIZED_PENDING_COMMIT",
                db.queryForObject("SELECT status FROM recovery_review WHERE tenant_id=? AND id=?", String.class, env.tid(), reviewId));
            assertEquals(apptSnap, db.queryForList("SELECT id, status, version FROM appointment WHERE tenant_id=? ORDER BY id", env.tid()));
            assertEquals(allocSnap, db.queryForList("SELECT hold_id, item_id, unit_id, active, span::text FROM resource_allocation WHERE tenant_id=? ORDER BY hold_id, item_id, unit_id", env.tid()));
            assertEquals(stockSnap, db.queryForList("SELECT consumable_id, reserved, consumed, version FROM stock_balance WHERE tenant_id=? ORDER BY consumable_id", env.tid()));
            assertEquals(quotaSnap, db.queryForList("SELECT bucket_id, general_held, general_used, version FROM quota_balance WHERE tenant_id=? ORDER BY bucket_id", env.tid()));
            assertEquals(outboxBefore, db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE tenant_id=?", Integer.class, env.tid().toString()));
        }

        // Clean commit after all 8 fault rollbacks succeeds!
        var cleanRes = publishService.commitReview(op1Actor, env.tid(), reviewId, UUID.randomUUID(),
            new CommitReviewCommand(authDigest, revVer));
        assertEquals(200, cleanRes.httpStatus());
        assertEquals("COMMITTED", cleanRes.status());
    }

    @Test
    void s23_concurrencyBarrier_commitVsPatientRevoke_and_manualCaseHandoff() throws Exception {
        var env = setupEnv("race");
        Instant base = Instant.now().plusSeconds(7200).truncatedTo(ChronoUnit.HOURS);

        UUID itemA = UUID.randomUUID(), ordA = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordA, env.patA(), List.of(new OrderItemInput(itemA, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordA, env.tokPatA(), base, base.plusSeconds(3600),
            Map.of("constraints", Map.of("preferredEquipmentIds", Map.of(itemA.toString(), List.of(env.eq1().toString())))));

        RecoveryAuthorizationService.setApprovalPolicyForFixture(db, env.tid(), true, env.admin().id());
        var rep = postJson("/api/tenants/" + env.tid() + "/incidents", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("kind", "EQUIPMENT_FAILURE", "resourceKind", "EQUIPMENT", "resourceId", env.eq1().toString(),
                "effectiveFrom", base.minusSeconds(60).toString(), "reason", "CT1 fault"));
        UUID incId = UUID.fromString(rep.getBody().path("incidentId").asText());
        assertEquals(1, analyzer.runOneTick().completed());
        UUID jobId = UUID.fromString(getJson("/api/tenants/" + env.tid() + "/incidents/" + incId, env.tokOp1())
            .getBody().path("latestRecoveryJobId").asText());
        assertEquals(1, recoveryPlanService.runOneSolveTick().ready());

        var plansResp = getJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/recovery-plans/" + jobId, env.tokOp1());
        JsonNode p0 = plansResp.getBody().path("plans").get(0);
        long gen = plansResp.getBody().path("generation").asLong();

        var sub = postJson("/api/tenants/" + env.tid() + "/recovery-reviews", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("incidentId", incId.toString(), "jobId", jobId.toString(),
                "planId", p0.path("planId").asText(), "planDigest", p0.path("planDigest").asText(),
                "expectedGeneration", gen));
        UUID reviewId = UUID.fromString(sub.getBody().path("reviewId").asText());
        String authDigest = sub.getBody().path("authDigest").asText();

        postJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + reviewId + "/decisions",
            env.tokOp2(), UUID.randomUUID().toString(),
            Map.of("action", "APPROVE", "authDigest", authDigest, "expectedVersion", 1));

        JsonNode conA = getJson("/api/tenants/" + env.tid() + "/me/recovery-consents", env.tokPatA()).getBody().path("items").get(0);
        UUID reqId = UUID.fromString(conA.path("requestId").asText());
        String viewDigest = conA.path("viewDigest").asText();
        postJson("/api/tenants/" + env.tid() + "/me/recovery-consents/" + reqId + "/decisions",
            env.tokPatA(), UUID.randomUUID().toString(),
            Map.of("action", "ACCEPT", "viewDigest", viewDigest, "expectedVersion", 1));
        long revVer = getJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + reviewId, env.tokOp1())
            .getBody().path("version").asLong();

        // Real 2-thread CyclicBarrier race: op1 COMMIT vs patA REVOKE
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        int commitStatus, revokeStatus;
        try {
            Future<ResponseEntity<JsonNode>> fCommit = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return postJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + reviewId + "/commit",
                    env.tokOp1(), UUID.randomUUID().toString(),
                    Map.of("authDigest", authDigest, "expectedVersion", revVer));
            });
            Future<ResponseEntity<JsonNode>> fRevoke = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return postJson("/api/tenants/" + env.tid() + "/me/recovery-consents/" + reqId + "/decisions",
                    env.tokPatA(), UUID.randomUUID().toString(),
                    Map.of("action", "REVOKE", "viewDigest", viewDigest, "expectedVersion", 2, "reasonCode", "CHANGED_MIND"));
            });
            commitStatus = fCommit.get(10, TimeUnit.SECONDS).getStatusCode().value();
            revokeStatus = fRevoke.get(10, TimeUnit.SECONDS).getStatusCode().value();
        } finally {
            pool.shutdownNow();
        }

        // Exactly ONE wins (200), the other loses (409)!
        assertTrue((commitStatus == 200 && revokeStatus == 409) || (commitStatus == 409 && revokeStatus == 200),
            "Expected exactly one winner (200 vs 409), got commit=" + commitStatus + " revoke=" + revokeStatus);

        // If revoke won, verify manual recovery_case was auto-opened and test ASSIGN -> ACCEPT -> CLOSE rejection -> resolve!
        if (revokeStatus == 200) {
            var casesResp = getJson("/api/tenants/" + env.tid() + "/recovery-cases?incidentId=" + incId, env.tokOp1());
            assertEquals(200, casesResp.getStatusCode().value());
            assertTrue(casesResp.getBody().path("items").size() >= 1);
            UUID caseId = UUID.fromString(casesResp.getBody().path("items").get(0).path("caseId").asText());

            var assignResp = postJson("/api/tenants/" + env.tid() + "/recovery-cases/" + caseId + "/actions",
                env.tokOp1(), UUID.randomUUID().toString(),
                Map.of("action", "ASSIGN", "expectedVersion", 1, "targetPrincipalId", env.op2PrincipalId().toString()));
            assertEquals(200, assignResp.getStatusCode().value());

            var acceptResp = postJson("/api/tenants/" + env.tid() + "/recovery-cases/" + caseId + "/actions",
                env.tokOp2(), UUID.randomUUID().toString(),
                Map.of("action", "ACCEPT", "expectedVersion", 2));
            assertEquals(200, acceptResp.getStatusCode().value());

            // Fake close without verified commit ref -> 409
            var fakeClose = postJson("/api/tenants/" + env.tid() + "/recovery-cases/" + caseId + "/actions",
                env.tokOp2(), UUID.randomUUID().toString(),
                Map.of("action", "CLOSE", "expectedVersion", 3, "resolutionType", "RECOVERY_COMMITTED",
                    "resolutionRefId", UUID.randomUUID().toString()));
            assertEquals(409, fakeClose.getStatusCode().value());
        }
    }

    // ---- Helpers ----

    private record Env(UUID tid, UUID dept, UUID op2PrincipalId, UUID eq1, UUID eq2, UUID ex1,
                       UUID patA, UUID patB, Actor admin, String tokOp1, String tokOp2,
                       String tokPatA, String tokPatB) {}

    private Env setupEnv(String tag) {
        LocalDate day = LocalDate.now(ZoneOffset.UTC);
        String tk = "d073be-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "03B " + tag, "admin", PASS).id();
        String tokAdmin = identity.login(tk, "admin", PASS).token();
        Actor admin = identity.authenticate(tokAdmin);
        UUID dept = identity.createDepartment(admin, tid, "rad", "Radiology").id();

        UUID opS1 = identity.createStaff(admin, tid, dept, "op1", "Operator 1").id();
        var opA1 = identity.createStaffAccount(admin, tid, opS1, "op1-" + tag, PASS);
        identity.replaceAccountRoles(admin, tid, opA1.principalId(), List.of("OPERATOR"), opA1.version());
        String tokOp1 = identity.login(tk, "op1-" + tag, PASS).token();

        UUID opS2 = identity.createStaff(admin, tid, dept, "op2", "Operator 2").id();
        var opA2 = identity.createStaffAccount(admin, tid, opS2, "op2-" + tag, PASS);
        identity.replaceAccountRoles(admin, tid, opA2.principalId(), List.of("OPERATOR"), opA2.version());
        String tokOp2 = identity.login(tk, "op2-" + tag, PASS).token();

        UUID stM1 = identity.createStaff(admin, tid, dept, "st1", "Tech 1").id();
        UUID stR1 = identity.createStaffResource(admin, tid, dept, stM1, StaffResourceKind.TECHNICIAN).id();
        UUID stM2 = identity.createStaff(admin, tid, dept, "st2", "Tech 2").id();
        UUID stR2 = identity.createStaffResource(admin, tid, dept, stM2, StaffResourceKind.TECHNICIAN).id();
        UUID stM3 = identity.createStaff(admin, tid, dept, "st3", "Tech 3").id();
        UUID stR3 = identity.createStaffResource(admin, tid, dept, stM3, StaffResourceKind.TECHNICIAN).id();

        var eq1 = identity.createEquipment(admin, tid, dept, "ct1", "CT 1", "ct");
        long eq1V = identity.replaceEquipmentCapabilities(admin, tid, dept, eq1.id(), eq1.version(), List.of("ct")).version();
        var eq2 = identity.createEquipment(admin, tid, dept, "ct2", "CT 2", "ct");
        long eq2V = identity.replaceEquipmentCapabilities(admin, tid, dept, eq2.id(), eq2.version(), List.of("ct")).version();
        var eq3 = identity.createEquipment(admin, tid, dept, "ct3", "CT 3", "ct");
        long eq3V = identity.replaceEquipmentCapabilities(admin, tid, dept, eq3.id(), eq3.version(), List.of("ct")).version();

        var rm1 = identity.createRoom(admin, tid, dept, "rm1", "Room 1");
        long rm1V = identity.replaceRoomEquipment(admin, tid, dept, rm1.id(), rm1.version(), List.of(eq1.id(), eq2.id(), eq3.id())).version();
        var rm2 = identity.createRoom(admin, tid, dept, "rm2", "Room 2");
        long rm2V = identity.replaceRoomEquipment(admin, tid, dept, rm2.id(), rm2.version(), List.of(eq1.id(), eq2.id(), eq3.id())).version();
        var rm3 = identity.createRoom(admin, tid, dept, "rm3", "Room 3");
        long rm3V = identity.replaceRoomEquipment(admin, tid, dept, rm3.id(), rm3.version(), List.of(eq1.id(), eq2.id(), eq3.id())).version();

        UUID consId = UUID.randomUUID();
        identity.createConsumable(admin, tid, consId, dept, "dye", "Contrast Dye", "ml", 100);

        for (int off = -1; off <= 3; off++) {
            LocalDate d = day.plusDays(off);
            Instant ds = d.atStartOfDay(ZoneOffset.UTC).toInstant();
            Instant de = d.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
            eq1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq1.id(), d, eq1V, "UTC", List.of(new CalendarWindow(ds, de)), List.of()).version();
            eq2V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq2.id(), d, eq2V, "UTC", List.of(new CalendarWindow(ds, de)), List.of()).version();
            eq3V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq3.id(), d, eq3V, "UTC", List.of(new CalendarWindow(ds, de)), List.of()).version();
            rm1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm1.id(), d, rm1V, "UTC", List.of(new CalendarWindow(ds, de)), List.of()).version();
            rm2V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm2.id(), d, rm2V, "UTC", List.of(new CalendarWindow(ds, de)), List.of()).version();
            rm3V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm3.id(), d, rm3V, "UTC", List.of(new CalendarWindow(ds, de)), List.of()).version();
            long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR1, d, sv1, "UTC", List.of(new CalendarWindow(ds, de)), List.of());
            long sv2 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR2);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR2, d, sv2, "UTC", List.of(new CalendarWindow(ds, de)), List.of());
            long sv3 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR3);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR3, d, sv3, "UTC", List.of(new CalendarWindow(ds, de)), List.of());
            for (UUID eqId : List.of(eq1.id(), eq2.id(), eq3.id())) identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eqId, d, "UTC", 50, 0, 0);
            for (UUID rmId : List.of(rm1.id(), rm2.id(), rm3.id())) identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rmId, d, "UTC", 50, 0, 0);
            for (UUID stId : List.of(stR1, stR2, stR3)) identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stId, d, "UTC", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.CONSUMABLE, consId, d, "UTC", 50, 0, 0);
        }

        ExamItem ex1 = identity.createExamItem(admin, tid, "ex1", "CT Scan", "imaging", "");
        identity.replaceRoomExamItems(admin, tid, dept, rm1.id(), rm1V, List.of(ex1.id()));
        identity.replaceRoomExamItems(admin, tid, dept, rm2.id(), rm2V, List.of(ex1.id()));
        identity.replaceRoomExamItems(admin, tid, dept, rm3.id(), rm3V, List.of(ex1.id()));
        long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
        identity.replaceStaffQualifications(admin, tid, dept, stM1, sv1, List.of(ex1.id()), List.of(eq1.id(), eq2.id(), eq3.id()));
        long sv2 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR2);
        identity.replaceStaffQualifications(admin, tid, dept, stM2, sv2, List.of(ex1.id()), List.of(eq1.id(), eq2.id(), eq3.id()));
        long sv3 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR3);
        identity.replaceStaffQualifications(admin, tid, dept, stM3, sv3, List.of(ex1.id()), List.of(eq1.id(), eq2.id(), eq3.id()));

        long v1 = identity.editExamItemDuration(admin, tid, ex1.id(), 1800, ex1.version()).version();
        v1 = identity.replaceExamResourceRequirements(admin, tid, ex1.id(), v1, 1, List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
        v1 = identity.replaceExamConsumables(admin, tid, ex1.id(), v1, List.of(new ConsumableNeed(consId, 1))).version();
        v1 = identity.replaceExamOccupationOffsets(admin, tid, ex1.id(), v1, List.of(
            new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0, 0),
            new OccupationOffset(OccupationResourceKind.STAFF, 0, 0, 0),
            new OccupationOffset(OccupationResourceKind.ROOM, 0, 0, 0),
            new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0, 0))).version();
        v1 = identity.replaceResourcePolicy(admin, tid, ex1.id(), v1, List.of(
            new ResourceCombination(UUID.randomUUID(), List.of(eq1.id()), List.of(stR1), List.of(rm1.id())),
            new ResourceCombination(UUID.randomUUID(), List.of(eq2.id()), List.of(stR2), List.of(rm2.id())),
            new ResourceCombination(UUID.randomUUID(), List.of(eq3.id()), List.of(stR3), List.of(rm3.id()))), List.of()).version();
        v1 = identity.replaceBookingPolicy(admin, tid, ex1.id(), v1, new BookingRules("UTC", day.minusDays(1), day.plusDays(30), 0, 86400 * 3650, true, 0, true, 0, true, true, 120, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
        identity.publishExamRule(admin, tid, ex1.id(), v1, "pub ex1");

        var patA = identity.createPatient(admin, tid, "pa-" + tag, "Patient A");
        var patB = identity.createPatient(admin, tid, "pb-" + tag, "Patient B");
        identity.createPatientAccount(admin, tid, patA.id(), "pa-" + tag, PASS);
        identity.createPatientAccount(admin, tid, patB.id(), "pb-" + tag, PASS);
        return new Env(tid, dept, opA2.principalId(), eq1.id(), eq2.id(), ex1.id(), patA.id(), patB.id(),
            admin, tokOp1, tokOp2,
            identity.login(tk, "pa-" + tag, PASS).token(),
            identity.login(tk, "pb-" + tag, PASS).token());
    }

    private void planHoldConfirm(UUID tid, UUID ordId, String patToken, Instant winStart, Instant winEnd, Map<String, Object> extra) {
        var req = new LinkedHashMap<String, Object>();
        req.put("expectedRevision", 1);
        req.put("windowStart", winStart.toString());
        req.put("windowEnd", winEnd.toString());
        req.put("topK", 1);
        req.putAll(extra);
        var planResp = postJson("/api/tenants/" + tid + "/exam-orders/" + ordId + "/plans", patToken, null, req);
        assertEquals(200, planResp.getStatusCode().value(), "plan failed: " + planResp.getBody());
        JsonNode candidate = planResp.getBody().path("plans").get(0);
        var holdResp = postJson("/api/tenants/" + tid + "/holds", patToken, UUID.randomUUID().toString(),
            Map.of("planId", candidate.path("planId").asText(), "planDigest", candidate.path("planDigest").asText()));
        assertEquals(201, holdResp.getStatusCode().value(), "hold failed: " + holdResp.getBody());
        String holdId = holdResp.getBody().path("holdId").asText();
        var confResp = postJson("/api/tenants/" + tid + "/holds/" + holdId + "/confirm", patToken, UUID.randomUUID().toString(),
            Map.of("expectedHoldVersion", 1, "planDigest", candidate.path("planDigest").asText()));
        assertEquals(201, confResp.getStatusCode().value(), "confirm failed: " + confResp.getBody());
    }

    private ResponseEntity<JsonNode> postJson(String path, String token, String idempotencyKey, Object body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(token);
        if (idempotencyKey != null) h.set("Idempotency-Key", idempotencyKey);
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, h), JsonNode.class);
    }

    private ResponseEntity<JsonNode> getJson(String path, String token) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        return http.exchange(path, HttpMethod.GET, new HttpEntity<>(h), JsonNode.class);
    }
}
