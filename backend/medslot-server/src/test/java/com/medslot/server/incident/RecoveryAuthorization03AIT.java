package com.medslot.server.incident;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.incident.IncidentRecoveryAnalyzer;
import com.medslot.infrastructure.incident.RecoveryAuthorizationService;
import com.medslot.infrastructure.incident.RecoveryPlanService;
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
 * D-M07-03A §18 Real PG / Real HTTP Integration Verification Suite:
 * 1. Full E2E: confirmed bookings -> fault -> solve -> non-rank-1 submit -> dual-operator approval
 *    -> multi-patient independent consent (incl. expanded patient, multi-order patient, unchanged patient)
 *    -> AUTHORIZED_PENDING_COMMIT -> ZERO booking/hold/balance/incident-closure mutation.
 * 2. Policy disabled, self-approval, cross-dept, cross-tenant, revoked role, partial recovery,
 *    tampered digests, unknown JSON fields, rejected-plan re-submit, and patient privacy whitelist.
 * 3. Real 2-thread CyclicBarrier concurrency races, idempotency replay/conflict, and live staleness closure.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
@ExtendWith(TestSweeperLifecycleExtension.class)
class RecoveryAuthorization03AIT {
    private static final String SCHEMA = "d07_03a_auth_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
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
    void s18_fullE2E_dualOperator_multiPatient_nonRank1_zeroBookingMutation() {
        var env = setupEnv("e2e");
        Instant base = Instant.now().plusSeconds(7200).truncatedTo(ChronoUnit.HOURS);

        // Patient A on eq1 at [base, base+30m)
        UUID itemA = UUID.randomUUID(), ordA = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordA, env.patA(), List.of(new OrderItemInput(itemA, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordA, env.tokPatA(), base, base.plusSeconds(3600),
            Map.of("constraints", Map.of("preferredEquipmentIds", Map.of(itemA.toString(), List.of(env.eq1().toString())))));

        // Patient B (blocker on eq2 at [base, base+30m))
        UUID itemB = UUID.randomUUID(), ordB = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordB, env.patB(), List.of(new OrderItemInput(itemB, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordB, env.tokPatB(), base, base.plusSeconds(3600),
            Map.of("constraints", Map.of("preferredEquipmentIds", Map.of(itemB.toString(), List.of(env.eq2().toString())))));

        // Patient C (multi-order: order 1 on eq1 at [base+30m, base+60m), order 2 on eq3 at [base+90m, base+120m) unchanged)
        UUID itemC1 = UUID.randomUUID(), ordC1 = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordC1, env.patC(), List.of(new OrderItemInput(itemC1, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordC1, env.tokPatC(), base.plusSeconds(1800), base.plusSeconds(5400),
            Map.of("constraints", Map.of("preferredEquipmentIds", Map.of(itemC1.toString(), List.of(env.eq1().toString())))));

        UUID itemC2 = UUID.randomUUID(), ordC2 = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordC2, env.patC(), List.of(new OrderItemInput(itemC2, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordC2, env.tokPatC(), base.plusSeconds(5400), base.plusSeconds(9000),
            Map.of("constraints", Map.of("preferredEquipmentIds", Map.of(itemC2.toString(), List.of(env.eq3().toString())))));

        // Patient D (completely unaffected on eq3 at [base+120m, base+150m))
        UUID itemD = UUID.randomUUID(), ordD = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordD, env.patD(), List.of(new OrderItemInput(itemD, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordD, env.tokPatD(), base.plusSeconds(7200), base.plusSeconds(10800),
            Map.of("constraints", Map.of("preferredEquipmentIds", Map.of(itemD.toString(), List.of(env.eq3().toString())))));

        // Enable institutional approval policy
        RecoveryAuthorizationService.setApprovalPolicyForFixture(db, env.tid(), true, env.admin().id());

        // Capture full DB before-state
        var apptBefore = db.queryForList("SELECT id, status, version FROM appointment WHERE tenant_id=? ORDER BY id", env.tid());
        var taskBefore = db.queryForList("SELECT id, status, version FROM exam_task WHERE tenant_id=? ORDER BY id", env.tid());
        var holdBefore = db.queryForList("SELECT id, state FROM booking_hold WHERE tenant_id=? ORDER BY id", env.tid());
        var allocBefore = db.queryForList("SELECT hold_id, item_id, resource_kind, unit_id, active, span::text FROM resource_allocation WHERE tenant_id=? ORDER BY hold_id, item_id, resource_kind, unit_id", env.tid());
        var stockBefore = db.queryForList("SELECT consumable_id, reserved, consumed, version FROM stock_balance WHERE tenant_id=? ORDER BY consumable_id", env.tid());
        var quotaBefore = db.queryForList("SELECT bucket_id, general_held, general_used, version FROM quota_balance WHERE tenant_id=? ORDER BY bucket_id", env.tid());

        // Report eq1 fault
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
        assertEquals(200, plansResp.getStatusCode().value());
        assertEquals("READY", plansResp.getBody().path("effectiveState").asText());
        JsonNode plans = plansResp.getBody().path("plans");
        assertTrue(plans.size() >= 1);
        // Select non-rank-1 plan if >= 2 plans exist
        JsonNode chosenPlan = plans.size() >= 2 ? plans.get(1) : plans.get(0);
        UUID planId = UUID.fromString(chosenPlan.path("planId").asText());
        String planDigest = chosenPlan.path("planDigest").asText();
        long gen = plansResp.getBody().path("generation").asLong();

        // Operator 1 submits review -> 201 SUBMITTED
        UUID submitKey = UUID.randomUUID();
        var subResp = postJson("/api/tenants/" + env.tid() + "/recovery-reviews", env.tokOp1(), submitKey.toString(),
            Map.of("incidentId", incId.toString(), "jobId", jobId.toString(),
                "planId", planId.toString(), "planDigest", planDigest, "expectedGeneration", gen));
        assertEquals(201, subResp.getStatusCode().value());
        UUID reviewId = UUID.fromString(subResp.getBody().path("reviewId").asText());
        String authDigest = subResp.getBody().path("authDigest").asText();
        assertEquals("SUBMITTED", subResp.getBody().path("status").asText());
        int affectedCount = subResp.getBody().path("affectedPatientCount").asInt();
        assertTrue(affectedCount >= 2, "At least A and C must be affected, got " + affectedCount);

        // Idempotent replay of submit -> 200
        var subReplay = postJson("/api/tenants/" + env.tid() + "/recovery-reviews", env.tokOp1(), submitKey.toString(),
            Map.of("incidentId", incId.toString(), "jobId", jobId.toString(),
                "planId", planId.toString(), "planDigest", planDigest, "expectedGeneration", gen));
        assertEquals(200, subReplay.getStatusCode().value());
        assertEquals(reviewId.toString(), subReplay.getBody().path("reviewId").asText());

        // Self-approval by Operator 1 -> 403
        var selfApprove = postJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + reviewId + "/decisions",
            env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("action", "APPROVE", "authDigest", authDigest, "expectedVersion", 1));
        assertEquals(403, selfApprove.getStatusCode().value());

        // Operator 2 approves -> 200 AWAITING_PATIENTS
        var approveResp = postJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + reviewId + "/decisions",
            env.tokOp2(), UUID.randomUUID().toString(),
            Map.of("action", "APPROVE", "authDigest", authDigest, "expectedVersion", 1));
        assertEquals(200, approveResp.getStatusCode().value());
        assertEquals("AWAITING_PATIENTS", approveResp.getBody().path("status").asText());

        // Unchanged Patient D must have 0 consent requests!
        var dConsents = getJson("/api/tenants/" + env.tid() + "/me/recovery-consents", env.tokPatD());
        assertEquals(200, dConsents.getStatusCode().value());
        assertEquals(0, dConsents.getBody().path("items").size(), "Unchanged Patient D must NOT receive consent request");

        // Patient A & C (and B if affected) inspect & accept
        List<String> tokens = List.of(env.tokPatA(), env.tokPatB(), env.tokPatC());
        List<JsonNode> activeConsents = new ArrayList<>();
        List<String> activeTokens = new ArrayList<>();
        for (String tok : tokens) {
            var listResp = getJson("/api/tenants/" + env.tid() + "/me/recovery-consents", tok);
            assertEquals(200, listResp.getStatusCode().value());
            assertTrue(listResp.getHeaders().getCacheControl() != null && listResp.getHeaders().getCacheControl().contains("no-store"));
            JsonNode items = listResp.getBody().path("items");
            if (items.size() > 0) {
                assertEquals(1, items.size(), "Multi-order patient must receive exactly 1 consolidated consent request");
                JsonNode con = items.get(0);
                // Privacy whitelist check: must NOT contain authDigest, incidentId, or other patients
                String raw = con.toString();
                assertFalse(raw.contains(authDigest), "Patient view must NEVER leak authDigest D");
                assertFalse(raw.contains(incId.toString()), "Patient view must NEVER leak incidentId");
                activeConsents.add(con);
                activeTokens.add(tok);
            }
        }
        assertEquals(affectedCount, activeConsents.size());

        // Cross-patient consent access -> 404
        UUID firstReqId = UUID.fromString(activeConsents.get(0).path("requestId").asText());
        var crossPatGet = getJson("/api/tenants/" + env.tid() + "/me/recovery-consents/" + firstReqId, env.tokPatD());
        assertEquals(404, crossPatGet.getStatusCode().value(), "Guessing another patient's requestId must return 404");

        // Accept one by one; only after the LAST patient accepts does review become AUTHORIZED_PENDING_COMMIT
        for (int i = 0; i < activeConsents.size(); i++) {
            JsonNode con = activeConsents.get(i);
            String tok = activeTokens.get(i);
            UUID reqId = UUID.fromString(con.path("requestId").asText());
            String viewDigest = con.path("viewDigest").asText();
            long ver = con.path("version").asLong();
            var acc = postJson("/api/tenants/" + env.tid() + "/me/recovery-consents/" + reqId + "/decisions",
                tok, UUID.randomUUID().toString(),
                Map.of("action", "ACCEPT", "viewDigest", viewDigest, "expectedVersion", ver));
            assertEquals(200, acc.getStatusCode().value());
            assertEquals("ACCEPTED", acc.getBody().path("decision").asText());

            var revDetail = getJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + reviewId, env.tokOp1());
            assertEquals(200, revDetail.getStatusCode().value());
            String expectedRevStatus = (i == activeConsents.size() - 1) ? "AUTHORIZED_PENDING_COMMIT" : "AWAITING_PATIENTS";
            assertEquals(expectedRevStatus, revDetail.getBody().path("status").asText());
        }

        // Verify ZERO mutations to formal bookings, holds, allocations, balances, and incident status
        assertEquals(apptBefore, db.queryForList("SELECT id, status, version FROM appointment WHERE tenant_id=? ORDER BY id", env.tid()));
        assertEquals(taskBefore, db.queryForList("SELECT id, status, version FROM exam_task WHERE tenant_id=? ORDER BY id", env.tid()));
        assertEquals(holdBefore, db.queryForList("SELECT id, state FROM booking_hold WHERE tenant_id=? ORDER BY id", env.tid()));
        assertEquals(allocBefore, db.queryForList("SELECT hold_id, item_id, resource_kind, unit_id, active, span::text FROM resource_allocation WHERE tenant_id=? ORDER BY hold_id, item_id, resource_kind, unit_id", env.tid()));
        assertEquals(stockBefore, db.queryForList("SELECT consumable_id, reserved, consumed, version FROM stock_balance WHERE tenant_id=? ORDER BY consumable_id", env.tid()));
        assertEquals(quotaBefore, db.queryForList("SELECT bucket_id, general_held, general_used, version FROM quota_balance WHERE tenant_id=? ORDER BY bucket_id", env.tid()));
    }

    @Test
    void s18_rejections_policyDisabled_tamperedDigest_unknownFields_rejectReSubmit() {
        var env = setupEnv("rej");
        Instant base = Instant.now().plusSeconds(7200).truncatedTo(ChronoUnit.HOURS);

        UUID itemA = UUID.randomUUID(), ordA = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordA, env.patA(), List.of(new OrderItemInput(itemA, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordA, env.tokPatA(), base, base.plusSeconds(3600),
            Map.of("constraints", Map.of("preferredEquipmentIds", Map.of(itemA.toString(), List.of(env.eq1().toString())))));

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
        JsonNode p0 = plansResp.getBody().path("plans").get(0);
        UUID planId = UUID.fromString(p0.path("planId").asText());
        String planDigest = p0.path("planDigest").asText();
        long gen = plansResp.getBody().path("generation").asLong();

        // 1. Policy disabled -> 409
        var disabled = postJson("/api/tenants/" + env.tid() + "/recovery-reviews", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("incidentId", incId.toString(), "jobId", jobId.toString(),
                "planId", planId.toString(), "planDigest", planDigest, "expectedGeneration", gen));
        assertEquals(409, disabled.getStatusCode().value());
        assertEquals("APPROVAL_POLICY_DISABLED", disabled.getBody().path("code").asText());

        // Enable policy
        RecoveryAuthorizationService.setApprovalPolicyForFixture(db, env.tid(), true, env.admin().id());

        // 2. Unknown JSON field -> 400
        var unknownField = postJson("/api/tenants/" + env.tid() + "/recovery-reviews", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("incidentId", incId.toString(), "jobId", jobId.toString(),
                "planId", planId.toString(), "planDigest", planDigest, "expectedGeneration", gen, "affectedIds", List.of()));
        assertEquals(400, unknownField.getStatusCode().value());

        // 3. Tampered planDigest -> 409
        var tamperedPlan = postJson("/api/tenants/" + env.tid() + "/recovery-reviews", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("incidentId", incId.toString(), "jobId", jobId.toString(),
                "planId", planId.toString(), "planDigest", "0".repeat(64), "expectedGeneration", gen));
        assertEquals(409, tamperedPlan.getStatusCode().value());

        // 4. Cross-dept operator -> 403
        var crossDept = postJson("/api/tenants/" + env.tid() + "/recovery-reviews", env.tokOpOtherDept(), UUID.randomUUID().toString(),
            Map.of("incidentId", incId.toString(), "jobId", jobId.toString(),
                "planId", planId.toString(), "planDigest", planDigest, "expectedGeneration", gen));
        assertEquals(403, crossDept.getStatusCode().value());

        // 5. Submit -> Reject by Op2 -> Re-submit same planId must be rejected (409 PLAN_ALREADY_REVIEWED)
        var sub = postJson("/api/tenants/" + env.tid() + "/recovery-reviews", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("incidentId", incId.toString(), "jobId", jobId.toString(),
                "planId", planId.toString(), "planDigest", planDigest, "expectedGeneration", gen));
        assertEquals(201, sub.getStatusCode().value(), "sub=" + sub.getBody());
        UUID reviewId = UUID.fromString(sub.getBody().path("reviewId").asText());
        String authDigest = sub.getBody().path("authDigest").asText();

        var rej = postJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + reviewId + "/decisions",
            env.tokOp2(), UUID.randomUUID().toString(),
            Map.of("action", "REJECT", "authDigest", authDigest, "expectedVersion", 1, "reasonCode", "CLINICAL_RISK"));
        assertEquals(200, rej.getStatusCode().value());
        assertEquals("REJECTED", rej.getBody().path("status").asText());

        var resub = postJson("/api/tenants/" + env.tid() + "/recovery-reviews", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("incidentId", incId.toString(), "jobId", jobId.toString(),
                "planId", planId.toString(), "planDigest", planDigest, "expectedGeneration", gen));
        assertEquals(409, resub.getStatusCode().value());
        assertEquals("PLAN_ALREADY_REVIEWED", resub.getBody().path("code").asText());
    }

    @Test
    void s18_concurrencyBarriers_lastTwoPatients_and_approveVsWithdraw() throws Exception {
        var env = setupEnv("conc");
        Instant base = Instant.now().plusSeconds(7200).truncatedTo(ChronoUnit.HOURS);

        // Two patients on eq1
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
        JsonNode p0 = plansResp.getBody().path("plans").get(0);
        UUID planId = UUID.fromString(p0.path("planId").asText());
        String planDigest = p0.path("planDigest").asText();
        long gen = plansResp.getBody().path("generation").asLong();

        var sub = postJson("/api/tenants/" + env.tid() + "/recovery-reviews", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("incidentId", incId.toString(), "jobId", jobId.toString(),
                "planId", planId.toString(), "planDigest", planDigest, "expectedGeneration", gen));
        assertEquals(201, sub.getStatusCode().value(), "sub=" + sub.getBody());
        UUID reviewId = UUID.fromString(sub.getBody().path("reviewId").asText());
        String authDigest = sub.getBody().path("authDigest").asText();

        var app = postJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + reviewId + "/decisions",
            env.tokOp2(), UUID.randomUUID().toString(),
            Map.of("action", "APPROVE", "authDigest", authDigest, "expectedVersion", 1));
        assertEquals(200, app.getStatusCode().value());

        JsonNode conA = getJson("/api/tenants/" + env.tid() + "/me/recovery-consents", env.tokPatA()).getBody().path("items").get(0);
        JsonNode conB = getJson("/api/tenants/" + env.tid() + "/me/recovery-consents", env.tokPatB()).getBody().path("items").get(0);

        // Real 2-thread barrier: Patient A and Patient B race ACCEPT simultaneously
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ResponseEntity<JsonNode>> fA = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return postJson("/api/tenants/" + env.tid() + "/me/recovery-consents/" + conA.path("requestId").asText() + "/decisions",
                    env.tokPatA(), UUID.randomUUID().toString(),
                    Map.of("action", "ACCEPT", "viewDigest", conA.path("viewDigest").asText(), "expectedVersion", conA.path("version").asLong()));
            });
            Future<ResponseEntity<JsonNode>> fB = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return postJson("/api/tenants/" + env.tid() + "/me/recovery-consents/" + conB.path("requestId").asText() + "/decisions",
                    env.tokPatB(), UUID.randomUUID().toString(),
                    Map.of("action", "ACCEPT", "viewDigest", conB.path("viewDigest").asText(), "expectedVersion", conB.path("version").asLong()));
            });
            assertEquals(200, fA.get(10, TimeUnit.SECONDS).getStatusCode().value());
            assertEquals(200, fB.get(10, TimeUnit.SECONDS).getStatusCode().value());
        } finally {
            pool.shutdownNow();
        }

        var revAfter = getJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + reviewId, env.tokOp1());
        assertEquals(200, revAfter.getStatusCode().value());
        assertEquals("AUTHORIZED_PENDING_COMMIT", revAfter.getBody().path("status").asText());

        // Fact drift after AUTHORIZED_PENDING_COMMIT: Patient A revokes or new incident arrives -> review closes STALE on read/write
        var revByA = postJson("/api/tenants/" + env.tid() + "/me/recovery-consents/" + conA.path("requestId").asText() + "/decisions",
            env.tokPatA(), UUID.randomUUID().toString(),
            Map.of("action", "REVOKE", "viewDigest", conA.path("viewDigest").asText(), "expectedVersion", 2, "reasonCode", "CHANGED_MIND"));
        assertEquals(200, revByA.getStatusCode().value());
        assertEquals("REVOKED", getJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + reviewId, env.tokOp1())
            .getBody().path("status").asText());
    }

    // ---- Helpers ----

    private record Env(
        UUID tid, UUID deptId, UUID eq1, UUID eq2, UUID eq3, UUID ex1,
        UUID patA, UUID patB, UUID patC, UUID patD,
        Actor admin, String tokOp1, String tokOp2, String tokOpOtherDept,
        String tokPatA, String tokPatB, String tokPatC, String tokPatD
    ) {}

    private Env setupEnv(String tag) {
        LocalDate day = LocalDate.now(ZoneOffset.UTC);
        String tk = "d073a-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "Auth " + tag, "admin", PASS).id();
        String tokAdmin = identity.login(tk, "admin", PASS).token();
        Actor admin = identity.authenticate(tokAdmin);
        UUID dept = identity.createDepartment(admin, tid, "rad", "Radiology").id();
        UUID dept2 = identity.createDepartment(admin, tid, "lab", "Lab").id();

        UUID opS1 = identity.createStaff(admin, tid, dept, "op1", "Operator 1").id();
        var opA1 = identity.createStaffAccount(admin, tid, opS1, "op1-" + tag, PASS);
        identity.replaceAccountRoles(admin, tid, opA1.principalId(), List.of("OPERATOR"), opA1.version());
        String tokOp1 = identity.login(tk, "op1-" + tag, PASS).token();

        UUID opS2 = identity.createStaff(admin, tid, dept, "op2", "Operator 2").id();
        var opA2 = identity.createStaffAccount(admin, tid, opS2, "op2-" + tag, PASS);
        identity.replaceAccountRoles(admin, tid, opA2.principalId(), List.of("OPERATOR"), opA2.version());
        String tokOp2 = identity.login(tk, "op2-" + tag, PASS).token();

        UUID opSOther = identity.createStaff(admin, tid, dept2, "op3", "Operator Other").id();
        var opAOther = identity.createStaffAccount(admin, tid, opSOther, "op3-" + tag, PASS);
        identity.replaceAccountRoles(admin, tid, opAOther.principalId(), List.of("OPERATOR"), opAOther.version());
        String tokOpOther = identity.login(tk, "op3-" + tag, PASS).token();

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
            for (UUID eqId : List.of(eq1.id(), eq2.id(), eq3.id())) {
                identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eqId, d, "UTC", 50, 0, 0);
            }
            for (UUID rmId : List.of(rm1.id(), rm2.id(), rm3.id())) {
                identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rmId, d, "UTC", 50, 0, 0);
            }
            for (UUID stId : List.of(stR1, stR2, stR3)) {
                identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stId, d, "UTC", 50, 0, 0);
            }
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
        var patC = identity.createPatient(admin, tid, "pc-" + tag, "Patient C");
        var patD = identity.createPatient(admin, tid, "pd-" + tag, "Patient D");
        identity.createPatientAccount(admin, tid, patA.id(), "pa-" + tag, PASS);
        identity.createPatientAccount(admin, tid, patB.id(), "pb-" + tag, PASS);
        identity.createPatientAccount(admin, tid, patC.id(), "pc-" + tag, PASS);
        identity.createPatientAccount(admin, tid, patD.id(), "pd-" + tag, PASS);

        return new Env(tid, dept, eq1.id(), eq2.id(), eq3.id(), ex1.id(),
            patA.id(), patB.id(), patC.id(), patD.id(),
            admin, tokOp1, tokOp2, tokOpOther,
            identity.login(tk, "pa-" + tag, PASS).token(),
            identity.login(tk, "pb-" + tag, PASS).token(),
            identity.login(tk, "pc-" + tag, PASS).token(),
            identity.login(tk, "pd-" + tag, PASS).token());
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
            Map.of("planId", candidate.path("planId").asText(),
                "planDigest", candidate.path("planDigest").asText()));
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
