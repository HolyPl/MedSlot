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
import com.medslot.server.TestSweeperLifecycleExtension;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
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
 * D-M08-01 §1 Red-Baseline & Verification Suite for D-M07-03B r2 residual issues:
 * 1. P0: Prior incident's RECOVERY_COMMITTED commitId MUST NOT close a subsequent incident's case or resolve it;
 *        PATIENT_RESCHEDULED MUST reject purpose='RECOVERY' rows; revoked/deactivated operator handoff MUST NOT resolve.
 * 2. P1: Task-less incident-level recovery_case (task_id IS NULL) MUST have a valid UNCHANGED_VERIFIED close path
 *        when the group analysis is INPUT_READY with zero open obligations and resource recovered, while rejecting TRUNCATED/unrecovered.
 * 3. P1: Latest patient constraints selection MUST order by appointment_change.result_version DESC (NOT applied_at / UUID),
 *        handling identical applied_at timestamps, reverse UUID order, and clock skew, and NEVER silently falling back to looser initial plan constraints.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
@ExtendWith(TestSweeperLifecycleExtension.class)
class RecoveryM08S1RedIT {
    private static final String SCHEMA = "d08_s1_red_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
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
    void s1P0_priorCommitCannotCloseSubsequentIncident_andPurposeAndDeactivatedAssigneeRejected() throws Exception {
        var env = setupEnv("p0");
        Instant base = Instant.now().plusSeconds(10800).truncatedTo(ChronoUnit.HOURS);

        // Book PatA on eq1
        UUID itemA = UUID.randomUUID(), ordA = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordA, env.patA(), List.of(new OrderItemInput(itemA, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordA, env.tokPatA(), base, base.plusSeconds(3600),
            Map.of("constraints", Map.of("preferredEquipmentIds", Map.of(itemA.toString(), List.of(env.eq1().toString())))));
        UUID taskA = db.queryForObject("SELECT id FROM exam_task WHERE tenant_id=? AND patient_id=?", UUID.class, env.tid(), env.patA());

        RecoveryAuthorizationService.setApprovalPolicyForFixture(db, env.tid(), true, env.admin().id());

        // --- Incident A: eq1 fails -> commit moves taskA to eq2 ---
        var repA = postJson("/api/tenants/" + env.tid() + "/incidents", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("kind", "EQUIPMENT_FAILURE", "resourceKind", "EQUIPMENT", "resourceId", env.eq1().toString(),
                "effectiveFrom", base.minusSeconds(60).toString(), "reason", "Incident A eq1 fault"));
        assertEquals(201, repA.getStatusCode().value());
        UUID incA = UUID.fromString(repA.getBody().path("incidentId").asText());
        assertEquals(1, analyzer.runOneTick().completed());
        UUID jobA = UUID.fromString(getJson("/api/tenants/" + env.tid() + "/incidents/" + incA, env.tokOp1())
            .getBody().path("latestRecoveryJobId").asText());
        assertEquals(1, recoveryPlanService.runOneSolveTick().ready());
        var plansA = getJson("/api/tenants/" + env.tid() + "/incidents/" + incA + "/recovery-plans/" + jobA, env.tokOp1()).getBody();
        JsonNode pA0 = plansA.path("plans").get(0);

        var subA = postJson("/api/tenants/" + env.tid() + "/recovery-reviews", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("incidentId", incA.toString(), "jobId", jobA.toString(),
                "planId", pA0.path("planId").asText(), "planDigest", pA0.path("planDigest").asText(),
                "expectedGeneration", plansA.path("generation").asLong()));
        UUID revA = UUID.fromString(subA.getBody().path("reviewId").asText());
        String digA = subA.getBody().path("authDigest").asText();
        postJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + revA + "/decisions", env.tokOp2(), UUID.randomUUID().toString(),
            Map.of("action", "APPROVE", "authDigest", digA, "expectedVersion", 1));
        JsonNode consentA = getJson("/api/tenants/" + env.tid() + "/me/recovery-consents", env.tokPatA()).getBody().path("items").get(0);
        var accA = postJson("/api/tenants/" + env.tid() + "/me/recovery-consents/" + consentA.path("requestId").asText() + "/decisions",
            env.tokPatA(), UUID.randomUUID().toString(),
            Map.of("action", "ACCEPT", "viewDigest", consentA.path("viewDigest").asText(), "expectedVersion", 1));
        assertEquals(200, accA.getStatusCode().value(), "consentA=" + accA.getBody());
        var commitA = postJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + revA + "/commit", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("authDigest", digA, "expectedVersion", 3));
        assertEquals(200, commitA.getStatusCode().value(), "commitA=" + commitA.getBody());
        UUID commitIdA = UUID.fromString(commitA.getBody().path("commitId").asText());
        UUID changeIdA = db.queryForObject(
            "SELECT id FROM appointment_change WHERE tenant_id=? AND recovery_commit_id=?",
            UUID.class, env.tid(), commitIdA);

        // Recover eq1 & resolve Incident A
        long eq1Ver = db.queryForObject("SELECT version FROM equipment WHERE tenant_id=? AND id=?", Long.class, env.tid(), env.eq1());
        var rec1 = postJson("/api/tenants/" + env.tid() + "/incidents/" + incA + "/resource-recovery", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("targetStatus", "RECOVERY_PENDING", "expectedIncidentVersion", 1, "expectedResourceVersion", eq1Ver, "reason", "inspect"));
        assertEquals(200, rec1.getStatusCode().value(), "rec1=" + rec1.getBody());
        long eq1Ver2 = db.queryForObject("SELECT version FROM equipment WHERE tenant_id=? AND id=?", Long.class, env.tid(), env.eq1());
        var rec2 = postJson("/api/tenants/" + env.tid() + "/incidents/" + incA + "/resource-recovery", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("targetStatus", "AVAILABLE", "expectedIncidentVersion", 2, "expectedResourceVersion", eq1Ver2, "reason", "fixed"));
        assertEquals(200, rec2.getStatusCode().value(), "rec2=" + rec2.getBody());
        var incADetail = getJson("/api/tenants/" + env.tid() + "/incidents/" + incA, env.tokOp1()).getBody();
        var resA = postJson("/api/tenants/" + env.tid() + "/incidents/" + incA + "/resolve", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("expectedFactVersion", incADetail.path("factVersion").asLong(), "expectedGeneration", incADetail.path("groupGeneration").asLong()));
        assertEquals(200, resA.getStatusCode().value(), "resolveA=" + resA.getBody());

        // --- Incident B: eq2 fails (affecting the SAME taskA!) ---
        Thread.sleep(50);
        var repB = postJson("/api/tenants/" + env.tid() + "/incidents", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("kind", "EQUIPMENT_FAILURE", "resourceKind", "EQUIPMENT", "resourceId", env.eq2().toString(),
                "effectiveFrom", base.minusSeconds(60).toString(), "reason", "Incident B eq2 fault"));
        assertEquals(201, repB.getStatusCode().value());
        UUID incB = UUID.fromString(repB.getBody().path("incidentId").asText());
        assertTrue(analyzer.runOneTick().completed() >= 1);
        UUID jobB = UUID.fromString(getJson("/api/tenants/" + env.tid() + "/incidents/" + incB, env.tokOp1())
            .getBody().path("latestRecoveryJobId").asText());
        for (int i = 0; i < 4; i++) {
            recoveryPlanService.runOneSolveTick();
        }
        var plansB = getJson("/api/tenants/" + env.tid() + "/incidents/" + incB + "/recovery-plans/" + jobB, env.tokOp1()).getBody();
        assertEquals("READY", plansB.path("state").asText(), "plansB=" + plansB);
        JsonNode pB0 = plansB.path("plans").get(0);

        // Reject Incident B's review to open manual caseB for taskA
        var subB = postJson("/api/tenants/" + env.tid() + "/recovery-reviews", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("incidentId", incB.toString(), "jobId", jobB.toString(),
                "planId", pB0.path("planId").asText(), "planDigest", pB0.path("planDigest").asText(),
                "expectedGeneration", plansB.path("generation").asLong()));
        UUID revB = UUID.fromString(subB.getBody().path("reviewId").asText());
        String digB = subB.getBody().path("authDigest").asText();
        postJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + revB + "/decisions", env.tokOp2(), UUID.randomUUID().toString(),
            Map.of("action", "REJECT", "authDigest", digB, "expectedVersion", 1, "reasonCode", "REJECT_B"));

        var casesB = getJson("/api/tenants/" + env.tid() + "/recovery-cases?incidentId=" + incB, env.tokOp1()).getBody();
        assertTrue(casesB.path("items").size() >= 1);
        UUID caseBId = UUID.fromString(casesB.path("items").get(0).path("caseId").asText());
        postJson("/api/tenants/" + env.tid() + "/recovery-cases/" + caseBId + "/actions", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("action", "ASSIGN", "expectedVersion", 1, "targetPrincipalId", env.op2PrincipalId().toString()));
        postJson("/api/tenants/" + env.tid() + "/recovery-cases/" + caseBId + "/actions", env.tokOp2(), UUID.randomUUID().toString(),
            Map.of("action", "ACCEPT", "expectedVersion", 2));

        // P0-1: Attempting to CLOSE Incident B's case using Incident A's prior commitIdA MUST BE REJECTED (409)!
        var closeWithPriorCommit = postJson("/api/tenants/" + env.tid() + "/recovery-cases/" + caseBId + "/actions",
            env.tokOp2(), UUID.randomUUID().toString(),
            Map.of("action", "CLOSE", "expectedVersion", 3,
                "resolutionType", "RECOVERY_COMMITTED", "resolutionRefId", commitIdA.toString(),
                "note", "attempting to reuse prior incident A commit"));
        assertEquals(409, closeWithPriorCommit.getStatusCode().value(),
            "P0 VIOLATION: Prior incident A commitId MUST NOT close subsequent incident B case! body=" + closeWithPriorCommit.getBody());

        // P0-2: Attempting to CLOSE with PATIENT_RESCHEDULED pointing at a purpose='RECOVERY' change MUST BE REJECTED (409)!
        var closeWithRecoveryAsPatient = postJson("/api/tenants/" + env.tid() + "/recovery-cases/" + caseBId + "/actions",
            env.tokOp2(), UUID.randomUUID().toString(),
            Map.of("action", "CLOSE", "expectedVersion", 3,
                "resolutionType", "PATIENT_RESCHEDULED", "resolutionRefId", changeIdA.toString(),
                "note", "attempting to pass RECOVERY change as PATIENT_RESCHEDULED"));
        assertEquals(409, closeWithRecoveryAsPatient.getStatusCode().value(),
            "P0 VIOLATION: purpose='RECOVERY' change MUST NOT satisfy PATIENT_RESCHEDULED! body=" + closeWithRecoveryAsPatient.getBody());

        // P0-3: Deactivating assignee op2 (loss of authority) MUST block resolveIncident even if eq2 is recovered!
        long eq2Ver = db.queryForObject("SELECT version FROM equipment WHERE tenant_id=? AND id=?", Long.class, env.tid(), env.eq2());
        var r2a = postJson("/api/tenants/" + env.tid() + "/incidents/" + incB + "/resource-recovery", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("targetStatus", "RECOVERY_PENDING", "expectedIncidentVersion", 1, "expectedResourceVersion", eq2Ver, "reason", "inspect2"));
        assertEquals(200, r2a.getStatusCode().value(), "r2a=" + r2a.getBody());
        long eq2Ver2 = db.queryForObject("SELECT version FROM equipment WHERE tenant_id=? AND id=?", Long.class, env.tid(), env.eq2());
        var r2b = postJson("/api/tenants/" + env.tid() + "/incidents/" + incB + "/resource-recovery", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("targetStatus", "AVAILABLE", "expectedIncidentVersion", 2, "expectedResourceVersion", eq2Ver2, "reason", "fixed2"));
        assertEquals(200, r2b.getStatusCode().value(), "r2b=" + r2b.getBody());

        // Deactivate op2 staff member -> handoff is no longer held by an active operator!
        db.update("UPDATE staff_member SET active = false WHERE tenant_id = ? AND id = ?", env.tid(), env.op2StaffId());
        var incBDetail = getJson("/api/tenants/" + env.tid() + "/incidents/" + incB, env.tokOp1()).getBody();
        var resB = postJson("/api/tenants/" + env.tid() + "/incidents/" + incB + "/resolve", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("expectedFactVersion", incBDetail.path("factVersion").asLong(), "expectedGeneration", incBDetail.path("groupGeneration").asLong()));
        assertEquals(409, resB.getStatusCode().value(),
            "P0 VIOLATION: Deactivated assignee handoff MUST NOT resolve incident B! body=" + resB.getBody());
    }

    @Test
    void s1P1_tasklessIncidentCaseHasLegalClosePathWhenCleanAndRejectsTruncated() {
        var env = setupEnv("taskless");
        Instant base = Instant.now().plusSeconds(10800).truncatedTo(ChronoUnit.HOURS);

        // Report equipment failure with NO booked tasks -> 0 impacts
        var rep = postJson("/api/tenants/" + env.tid() + "/incidents", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("kind", "EQUIPMENT_FAILURE", "resourceKind", "EQUIPMENT", "resourceId", env.eq1().toString(),
                "effectiveFrom", base.minusSeconds(60).toString(), "reason", "empty incident"));
        assertEquals(201, rep.getStatusCode().value());
        UUID incId = UUID.fromString(rep.getBody().path("incidentId").asText());
        assertEquals(1, analyzer.runOneTick().completed());
        UUID groupId = db.queryForObject("SELECT group_id FROM incident WHERE tenant_id=? AND id=?", UUID.class, env.tid(), incId);

        // Open an incident-level task-less case (task_id IS NULL) as happens when impacts.isEmpty()
        RecoveryCaseService.openManualCasesForGroupInTx(db, env.tid(), groupId, 1L, "MANUAL_REQUIRED", null, null, null);
        var casesResp = getJson("/api/tenants/" + env.tid() + "/recovery-cases?incidentId=" + incId, env.tokOp1()).getBody();
        assertEquals(1, casesResp.path("items").size());
        assertTrue(casesResp.path("items").get(0).path("taskId").isNull(), "Expected task-less case");
        UUID caseId = UUID.fromString(casesResp.path("items").get(0).path("caseId").asText());

        postJson("/api/tenants/" + env.tid() + "/recovery-cases/" + caseId + "/actions", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("action", "ASSIGN", "expectedVersion", 1, "targetPrincipalId", env.op1PrincipalId().toString()));
        postJson("/api/tenants/" + env.tid() + "/recovery-cases/" + caseId + "/actions", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("action", "ACCEPT", "expectedVersion", 2));

        // While resource is NOT recovered, closing task-less case MUST fail (409)
        var closeBeforeRecover = postJson("/api/tenants/" + env.tid() + "/recovery-cases/" + caseId + "/actions",
            env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("action", "CLOSE", "expectedVersion", 3, "resolutionType", "UNCHANGED_VERIFIED", "note", "too early"));
        assertEquals(409, closeBeforeRecover.getStatusCode().value(), "Must reject before resource recovery");

        // Recover resource -> still reject if group is TRUNCATED
        long eq1Ver = db.queryForObject("SELECT version FROM equipment WHERE tenant_id=? AND id=?", Long.class, env.tid(), env.eq1());
        var tr1 = postJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/resource-recovery", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("targetStatus", "RECOVERY_PENDING", "expectedIncidentVersion", 1, "expectedResourceVersion", eq1Ver, "reason", "inspect"));
        assertEquals(200, tr1.getStatusCode().value(), "tr1=" + tr1.getBody());
        long eq1Ver2 = db.queryForObject("SELECT version FROM equipment WHERE tenant_id=? AND id=?", Long.class, env.tid(), env.eq1());
        var tr2 = postJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/resource-recovery", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("targetStatus", "AVAILABLE", "expectedIncidentVersion", 2, "expectedResourceVersion", eq1Ver2, "reason", "fixed"));
        assertEquals(200, tr2.getStatusCode().value(), "tr2=" + tr2.getBody());

        db.update("UPDATE incident_group SET status = 'TRUNCATED' WHERE tenant_id = ? AND id = ?", env.tid(), groupId);
        var closeTruncated = postJson("/api/tenants/" + env.tid() + "/recovery-cases/" + caseId + "/actions",
            env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("action", "CLOSE", "expectedVersion", 3, "resolutionType", "UNCHANGED_VERIFIED", "note", "truncated"));
        assertEquals(409, closeTruncated.getStatusCode().value(), "Must reject when group analysis is TRUNCATED");

        // Restore INPUT_READY -> now task-less case MUST have a legal UNCHANGED_VERIFIED close path (200)!
        db.update("UPDATE incident_group SET status = 'INPUT_READY' WHERE tenant_id = ? AND id = ?", env.tid(), groupId);
        var closeClean = postJson("/api/tenants/" + env.tid() + "/recovery-cases/" + caseId + "/actions",
            env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("action", "CLOSE", "expectedVersion", 3, "resolutionType", "UNCHANGED_VERIFIED", "note", "verified clean"));
        assertEquals(200, closeClean.getStatusCode().value(),
            "P1 VIOLATION: Task-less case with INPUT_READY + 0 impacts + recovered resource MUST close cleanly! body=" + closeClean.getBody());

        // Drain any auto-enqueued solve job so no active solve is in flight, then resolve incident
        recoveryPlanService.runOneSolveTick();
        var incDetail = getJson("/api/tenants/" + env.tid() + "/incidents/" + incId, env.tokOp1()).getBody();
        var res = postJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/resolve", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("expectedFactVersion", incDetail.path("factVersion").asLong(), "expectedGeneration", incDetail.path("groupGeneration").asLong()));
        assertEquals(200, res.getStatusCode().value(), "resolve=" + res.getBody());
    }

    @Test
    void s1P1_latestConstraintsUsesResultVersionNotAppliedAtOrUuidOrder() {
        var env = setupEnv("cver");
        Instant base = Instant.now().plusSeconds(10800).truncatedTo(ChronoUnit.HOURS);

        UUID itemA = UUID.randomUUID(), ordA = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordA, env.patA(), List.of(new OrderItemInput(itemA, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordA, env.tokPatA(), base, base.plusSeconds(3600),
            Map.of("constraints", Map.of("preferredEquipmentIds", Map.of(itemA.toString(), List.of(env.eq1().toString())))));
        var apptRow = db.queryForMap("SELECT id, hold_id FROM appointment WHERE tenant_id=? AND patient_id=?", env.tid(), env.patA());
        UUID apptId = (UUID) apptRow.get("id");
        UUID holdId = (UUID) apptRow.get("hold_id");
        UUID sourcePlanId = db.queryForObject("SELECT plan_id FROM booking_hold WHERE tenant_id=? AND id=?", UUID.class, env.tid(), holdId);
        UUID taskA = db.queryForObject("SELECT id FROM exam_task WHERE tenant_id=? AND appointment_id=?", UUID.class, env.tid(), apptId);

        // Insert two APPLIED RESCHEDULE rows with IDENTICAL applied_at (and reverse UUID order: v2 has bigger UUID than v3!)
        OffsetDateTime sameAppliedAt = OffsetDateTime.ofInstant(base.minusSeconds(300), ZoneOffset.UTC);
        OffsetDateTime created = sameAppliedAt.minusSeconds(60);
        OffsetDateTime expires = sameAppliedAt.plusSeconds(300);
        UUID idOlderV2 = UUID.fromString("ffffffff-ffff-4fff-8fff-ffffffffffff");
        UUID idNewerV3 = UUID.fromString("00000000-0000-4000-8000-000000000001");
        String digest = "0".repeat(64);
        String oldConstraints = "{\"formatVersion\":2,\"requiredEquipmentIds\":{\"" + itemA + "\":[\"" + env.eq1() + "\"]}}";
        String newConstraints = "{\"formatVersion\":2,\"requiredEquipmentIds\":{\"" + itemA + "\":[\"" + env.eq2() + "\"]}}";

        db.update("""
            INSERT INTO appointment_change(
                tenant_id, id, principal_id, patient_id, appointment_id, hold_id, action, group_id, rank,
                expected_version, format_version, old_snapshot, new_snapshot, constraints, affected_task_ids,
                reason, plan_digest, created_at, expires_at, state, applied_at, result_version, purpose
            ) VALUES (?, ?, ?, ?, ?, ?, 'RESCHEDULE', ?, 1, 1, 1, '{}'::jsonb, '{}'::jsonb, ?::jsonb, ?::jsonb,
                'v2 change', ?, ?, ?, 'APPLIED', ?, 2, 'BOOKING')
            """, env.tid(), idOlderV2, env.patAPrincipalId(), env.patA(), apptId, holdId, UUID.randomUUID(),
            oldConstraints, "[\"" + taskA + "\"]", digest, created, expires, sameAppliedAt);

        // Newer version v3 has SMALLER UUID AND slightly earlier applied_at (simulating clock backward step!)
        db.update("""
            INSERT INTO appointment_change(
                tenant_id, id, principal_id, patient_id, appointment_id, hold_id, action, group_id, rank,
                expected_version, format_version, old_snapshot, new_snapshot, constraints, affected_task_ids,
                reason, plan_digest, created_at, expires_at, state, applied_at, result_version, purpose
            ) VALUES (?, ?, ?, ?, ?, ?, 'RESCHEDULE', ?, 1, 2, 1, '{}'::jsonb, '{}'::jsonb, ?::jsonb, ?::jsonb,
                'v3 change', ?, ?, ?, 'APPLIED', ?, 3, 'BOOKING')
            """, env.tid(), idNewerV3, env.patAPrincipalId(), env.patA(), apptId, holdId, UUID.randomUUID(),
            newConstraints, "[\"" + taskA + "\"]", digest, created, expires, sameAppliedAt.minusNanos(50_000_000L));

        String resolved = RecoveryPublishService.resolvePreservedConstraintsInTx(db, env.tid(), apptId, sourcePlanId);
        assertTrue(resolved.contains(env.eq2().toString()),
            "P1 VIOLATION: Must pick result_version=3 constraints (eq2), NOT result_version=2 (eq1) by applied_at/UUID! got=" + resolved);
    }

    // ---- Fixture Helpers ----

    private record Env(UUID tid, UUID dept, Actor admin, String tokOp1, String tokOp2,
                       UUID op1PrincipalId, UUID op2PrincipalId, UUID op2StaffId,
                       UUID patA, UUID patAPrincipalId, String tokPatA,
                       UUID eq1, UUID eq2, UUID ex1) {}

    private Env setupEnv(String tag) {
        LocalDate day = LocalDate.now(ZoneOffset.UTC);
        String tk = "d08s1-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "S1 " + tag, "admin", PASS).id();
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
        var eq1 = identity.createEquipment(admin, tid, dept, "ct1", "CT 1", "ct");
        long eq1V = identity.replaceEquipmentCapabilities(admin, tid, dept, eq1.id(), eq1.version(), List.of("ct")).version();
        var eq2 = identity.createEquipment(admin, tid, dept, "ct2", "CT 2", "ct");
        long eq2V = identity.replaceEquipmentCapabilities(admin, tid, dept, eq2.id(), eq2.version(), List.of("ct")).version();
        var rm1 = identity.createRoom(admin, tid, dept, "rm1", "Room 1");
        long rm1V = identity.replaceRoomEquipment(admin, tid, dept, rm1.id(), rm1.version(), List.of(eq1.id(), eq2.id())).version();
        var rm2 = identity.createRoom(admin, tid, dept, "rm2", "Room 2");
        long rm2V = identity.replaceRoomEquipment(admin, tid, dept, rm2.id(), rm2.version(), List.of(eq1.id(), eq2.id())).version();

        UUID consId = UUID.randomUUID();
        identity.createConsumable(admin, tid, consId, dept, "dye", "Contrast Dye", "ml", 100);

        for (int off = -1; off <= 3; off++) {
            LocalDate d = day.plusDays(off);
            Instant ds = d.atStartOfDay(ZoneOffset.UTC).toInstant();
            Instant de = d.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
            eq1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq1.id(), d, eq1V, "UTC", List.of(new CalendarWindow(ds, de)), List.of()).version();
            eq2V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq2.id(), d, eq2V, "UTC", List.of(new CalendarWindow(ds, de)), List.of()).version();
            rm1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm1.id(), d, rm1V, "UTC", List.of(new CalendarWindow(ds, de)), List.of()).version();
            rm2V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm2.id(), d, rm2V, "UTC", List.of(new CalendarWindow(ds, de)), List.of()).version();
            long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR1, d, sv1, "UTC", List.of(new CalendarWindow(ds, de)), List.of());
            long sv2 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR2);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR2, d, sv2, "UTC", List.of(new CalendarWindow(ds, de)), List.of());
            for (UUID eqId : List.of(eq1.id(), eq2.id())) identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eqId, d, "UTC", 50, 0, 0);
            for (UUID rmId : List.of(rm1.id(), rm2.id())) identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rmId, d, "UTC", 50, 0, 0);
            for (UUID stId : List.of(stR1, stR2)) identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stId, d, "UTC", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.CONSUMABLE, consId, d, "UTC", 50, 0, 0);
        }

        ExamItem ex1 = identity.createExamItem(admin, tid, "ex1", "CT Scan", "imaging", "");
        identity.replaceRoomExamItems(admin, tid, dept, rm1.id(), rm1V, List.of(ex1.id()));
        identity.replaceRoomExamItems(admin, tid, dept, rm2.id(), rm2V, List.of(ex1.id()));
        long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
        identity.replaceStaffQualifications(admin, tid, dept, stM1, sv1, List.of(ex1.id()), List.of(eq1.id(), eq2.id()));
        long sv2 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR2);
        identity.replaceStaffQualifications(admin, tid, dept, stM2, sv2, List.of(ex1.id()), List.of(eq1.id(), eq2.id()));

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
            new ResourceCombination(UUID.randomUUID(), List.of(eq2.id()), List.of(stR2), List.of(rm2.id()))), List.of()).version();
        v1 = identity.replaceBookingPolicy(admin, tid, ex1.id(), v1,
            new BookingRules("UTC", day.minusDays(1), day.plusDays(30), 0, 86400 * 3650, true, 0, true, 0, true, true, 120, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
        identity.publishExamRule(admin, tid, ex1.id(), v1, "pub ex1");

        UUID patA = identity.createPatient(admin, tid, "pa-" + tag, "Patient A").id();
        var patAAcct = identity.createPatientAccount(admin, tid, patA, "pa-" + tag, PASS);
        String tokPatA = identity.login(tk, "pa-" + tag, PASS).token();

        return new Env(tid, dept, admin, tokOp1, tokOp2, opA1.principalId(), opA2.principalId(), opS2,
            patA, patAAcct.principalId(), tokPatA, eq1.id(), eq2.id(), ex1.id());
    }

    private void planHoldConfirm(UUID tid, UUID ordId, String tok, Instant wStart, Instant wEnd, Map<String, Object> extra) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("expectedRevision", 1);
        body.put("windowStart", wStart.toString());
        body.put("windowEnd", wEnd.toString());
        body.put("topK", 1);
        body.putAll(extra);
        var pr = postJson("/api/tenants/" + tid + "/exam-orders/" + ordId + "/plans", tok, null, body);
        assertEquals(200, pr.getStatusCode().value(), "plans=" + pr.getBody());
        JsonNode p0 = pr.getBody().path("plans").get(0);
        var hr = postJson("/api/tenants/" + tid + "/holds", tok, UUID.randomUUID().toString(),
            Map.of("planId", p0.path("planId").asText(), "planDigest", p0.path("planDigest").asText()));
        assertEquals(201, hr.getStatusCode().value(), "hold=" + hr.getBody());
        String holdId = hr.getBody().path("holdId").asText();
        var cr = postJson("/api/tenants/" + tid + "/holds/" + holdId + "/confirm", tok, UUID.randomUUID().toString(),
            Map.of("expectedHoldVersion", 1, "planDigest", p0.path("planDigest").asText()));
        assertEquals(201, cr.getStatusCode().value(), "confirm=" + cr.getBody());
    }

    private ResponseEntity<JsonNode> postJson(String path, String token, String idemKey, Map<String, Object> body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(token);
        if (idemKey != null) h.set("Idempotency-Key", idemKey);
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, h), JsonNode.class);
    }

    private ResponseEntity<JsonNode> getJson(String path, String token) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        return http.exchange(path, HttpMethod.GET, new HttpEntity<>(h), JsonNode.class);
    }
}
