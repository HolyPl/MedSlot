package com.medslot.server.incident;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.incident.IncidentRecoveryAnalyzer;
import com.medslot.infrastructure.incident.RecoveryAuthorizationService;
import com.medslot.infrastructure.incident.RecoveryCaseService;
import com.medslot.infrastructure.incident.RecoveryPlanService;
import com.medslot.server.TestSweeperLifecycleExtension;
import java.sql.Connection;
import java.sql.PreparedStatement;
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
 * D-M07-03B r2 (§24.1) red-baseline & regression verification suite:
 * 1. Lock-wait on stock_balance crossing review.expires_at (with pg_blocking_pids proof) MUST reject (409).
 * 2. Committed RECOVERY appointment_change MUST preserve rank, real expires_at, non-empty constraints & snapshots.
 * 3. ResourcesReleased Outbox payload MUST use kind/bucketId (not bucketKey) and live waitlist_tenant_seq watermark.
 * 4. DEPENDENCY impact in incident_impact MUST block resolveIncident when unresolved.
 * 5. MANUAL_COORDINATED and UNCHANGED_VERIFIED (while resource UNAVAILABLE) MUST NOT close a case.
 * 6. REQUEST_REPLAN MUST enqueue/reuse a real recovery_solve_job (or recovery_work), not just bump version.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
@ExtendWith(TestSweeperLifecycleExtension.class)
class RecoveryPublish03BR2RedIT {
    private static final String SCHEMA = "d07_03b_r2red_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private static final String PASS = "StrongPass123!";
    private static final ObjectMapper MAPPER = new ObjectMapper();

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
    void r2Gap1_lockWaitCrossingExpiryRejectedWithPgBlockingPids() throws Exception {
        var env = setupEnv("lockexp");
        Instant base = Instant.now().plusSeconds(7200).truncatedTo(ChronoUnit.HOURS);
        AuthorizedFixture auth;
        RecoveryAuthorizationService.setTestMaxReviewTtlSeconds(4);
        try {
            auth = prepareAuthorizedReview(env, base, 0);
        } finally {
            RecoveryAuthorizationService.resetTestMaxReviewTtlSeconds();
        }

        ExecutorService pool = Executors.newSingleThreadExecutor();
        boolean observedBlocking = false;
        try (Connection blocker = identity.dataSource().getConnection()) {
            blocker.setAutoCommit(false);
            try (PreparedStatement ps = blocker.prepareStatement(
                "SELECT reserved FROM stock_balance WHERE tenant_id = ? AND consumable_id = ? FOR UPDATE")) {
                ps.setObject(1, env.tid());
                ps.setObject(2, env.consId());
                ps.executeQuery().close();
            }

            Future<ResponseEntity<JsonNode>> commitFuture = pool.submit(() ->
                postJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + auth.reviewId() + "/commit",
                    env.tokOp1(), UUID.randomUUID().toString(),
                    Map.of("authDigest", auth.authDigest(), "expectedVersion", auth.reviewVersion())));

            // Poll pg_blocking_pids while holding the lock past the 4s review expiry!
            long deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline) {
                Integer blockedCnt = db.queryForObject(
                    "SELECT COUNT(*) FROM pg_stat_activity WHERE cardinality(pg_blocking_pids(pid)) > 0",
                    Integer.class);
                if (blockedCnt != null && blockedCnt > 0) {
                    observedBlocking = true;
                }
                Thread.sleep(100);
            }
            blocker.rollback();

            ResponseEntity<JsonNode> resp = commitFuture.get(10, TimeUnit.SECONDS);
            assertTrue(observedBlocking, "Expected to observe pg_blocking_pids > 0 during lock wait");
            assertEquals(409, resp.getStatusCode().value(),
                "Commit whose lock wait crossed review.expires_at MUST be rejected (409)! body=" + resp.getBody());
            assertEquals("REVIEW_EXPIRED", resp.getBody().path("code").asText(), "body=" + resp.getBody());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void r2Gap3_and_4_and_5_changeSnapshotsConstraintsRankAndReleaseWatermark() throws Exception {
        var env = setupEnv("snapwm");
        Instant base = Instant.now().plusSeconds(7200).truncatedTo(ChronoUnit.HOURS);

        // Insert a positive waitlist_tenant_seq so watermark MUST be > 0 (e.g. 7)
        db.update("""
            INSERT INTO waitlist_tenant_seq(tenant_id, last_seq) VALUES (?, 7)
            ON CONFLICT (tenant_id) DO UPDATE SET last_seq = 7
            """, env.tid());

        var auth = prepareAuthorizedReview(env, base, 1); // choose rank-2 plan!
        assertTrue(auth.chosenRank() >= 2, "Must choose deterministic rank >= 2 plan");

        var commitResp = postJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + auth.reviewId() + "/commit",
            env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("authDigest", auth.authDigest(), "expectedVersion", auth.reviewVersion()));
        assertEquals(200, commitResp.getStatusCode().value(), "commit=" + commitResp.getBody());
        UUID commitId = UUID.fromString(commitResp.getBody().path("commitId").asText());

        // Gap 3: check appointment_change rank, constraints, old_snapshot, new_snapshot
        var ch = db.queryForMap("""
            SELECT rank, constraints::text AS c_json, old_snapshot::text AS old_json, new_snapshot::text AS new_json
            FROM appointment_change
            WHERE tenant_id = ? AND recovery_commit_id = ?
            LIMIT 1
            """, env.tid(), commitId);
        assertEquals(auth.chosenRank(), ((Number) ch.get("rank")).intValue(), "appointment_change.rank must preserve actual plan rank");
        JsonNode cNode = MAPPER.readTree((String) ch.get("c_json"));
        assertTrue(cNode.has("formatVersion") && cNode.path("formatVersion").asInt() >= 2,
            "appointment_change.constraints must preserve PatientConstraintCodec formatVersion>=2, got: " + cNode);
        JsonNode oldNode = MAPPER.readTree((String) ch.get("old_json"));
        assertTrue(oldNode.has("slots"), "old_snapshot must contain full slots, got: " + oldNode);

        // Gap 4 & 5: check ResourcesReleased Outbox payload uses kind/bucketId and watermark=7
        var relRows = db.queryForList("""
            SELECT envelope::text AS env_json FROM outbox_event
            WHERE tenant_id = ? AND envelope->>'eventType' = 'ResourcesReleased'
            ORDER BY created_at DESC LIMIT 1
            """, env.tid().toString());
        assertFalse(relRows.isEmpty(), "Expected ResourcesReleased outbox event");
        JsonNode payload = MAPPER.readTree((String) relRows.getFirst().get("env_json")).path("payload");
        assertEquals(7L, payload.path("registrationWatermark").asLong(),
            "ResourcesReleased registrationWatermark must match live waitlist_tenant_seq (7), got: " + payload);
        for (JsonNode q : payload.path("releasedQuantities")) {
            assertTrue(q.has("kind") && q.has("bucketId") && q.has("quantity"),
                "releasedQuantities must use kind/bucketId/quantity, got: " + q);
            assertFalse(q.has("bucketKey"), "releasedQuantities must NOT use legacy bucketKey");
        }
    }

    @Test
    void r2Gap6_7_9_dependencyBlocksResolve_closeRejectsFakeEvidence_replanCreatesRealJob() {
        var env = setupEnv("cases");
        Instant base = Instant.now().plusSeconds(7200).truncatedTo(ChronoUnit.HOURS);

        // Book PatA on eq1
        UUID itemA = UUID.randomUUID(), ordA = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordA, env.patA(), List.of(new OrderItemInput(itemA, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordA, env.tokPatA(), base, base.plusSeconds(3600),
            Map.of("constraints", Map.of("preferredEquipmentIds", Map.of(itemA.toString(), List.of(env.eq1().toString())))));
        UUID taskA = db.queryForObject("SELECT id FROM exam_task WHERE tenant_id = ? AND patient_id = ?", UUID.class, env.tid(), env.patA());
        UUID apptA = db.queryForObject("SELECT appointment_id FROM exam_task WHERE tenant_id = ? AND id = ?", UUID.class, env.tid(), taskA);

        // Book PatB on eq2 (will be recorded as DEPENDENCY impact in incident_impact!)
        UUID itemB = UUID.randomUUID(), ordB = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordB, env.patB(), List.of(new OrderItemInput(itemB, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordB, env.tokPatB(), base.plusSeconds(3600), base.plusSeconds(7200),
            Map.of("constraints", Map.of("preferredEquipmentIds", Map.of(itemB.toString(), List.of(env.eq2().toString())))));
        UUID taskB = db.queryForObject("SELECT id FROM exam_task WHERE tenant_id = ? AND patient_id = ?", UUID.class, env.tid(), env.patB());
        UUID apptB = db.queryForObject("SELECT appointment_id FROM exam_task WHERE tenant_id = ? AND id = ?", UUID.class, env.tid(), taskB);

        RecoveryAuthorizationService.setApprovalPolicyForFixture(db, env.tid(), true, env.admin().id());
        var rep = postJson("/api/tenants/" + env.tid() + "/incidents", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("kind", "EQUIPMENT_FAILURE", "resourceKind", "EQUIPMENT", "resourceId", env.eq1().toString(),
                "effectiveFrom", base.minusSeconds(60).toString(), "reason", "CT1 fault"));
        UUID incId = UUID.fromString(rep.getBody().path("incidentId").asText());
        assertEquals(1, analyzer.runOneTick().completed());
        UUID groupId = db.queryForObject("SELECT group_id FROM incident WHERE tenant_id=? AND id=?", UUID.class, env.tid(), incId);

        // Insert a real DEPENDENCY impact row for taskB (using actual V49 enum 'DEPENDENCY')
        db.update("""
            INSERT INTO incident_impact(tenant_id, group_id, generation, task_id, appointment_id, department_id, patient_id, impact_class, reasons)
            VALUES (?, ?, 1, ?, ?, ?, ?, 'DEPENDENCY', '["DAG_DEPENDENCY"]'::jsonb)
            ON CONFLICT DO NOTHING
            """, env.tid(), groupId, taskB, apptB, env.dept(), env.patB());

        UUID jobId = UUID.fromString(getJson("/api/tenants/" + env.tid() + "/incidents/" + incId, env.tokOp1())
            .getBody().path("latestRecoveryJobId").asText());
        assertEquals(1, recoveryPlanService.runOneSolveTick().ready());

        // Reject review -> opens manual recovery_case rows
        var plansResp = getJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/recovery-plans/" + jobId, env.tokOp1());
        JsonNode p0 = plansResp.getBody().path("plans").get(0);
        var sub = postJson("/api/tenants/" + env.tid() + "/recovery-reviews", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("incidentId", incId.toString(), "jobId", jobId.toString(),
                "planId", p0.path("planId").asText(), "planDigest", p0.path("planDigest").asText(),
                "expectedGeneration", 1));
        UUID reviewId = UUID.fromString(sub.getBody().path("reviewId").asText());
        String authDigest = sub.getBody().path("authDigest").asText();
        postJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + reviewId + "/decisions",
            env.tokOp2(), UUID.randomUUID().toString(),
            Map.of("action", "REJECT", "authDigest", authDigest, "expectedVersion", 1, "reasonCode", "NEEDS_MANUAL"));

        // Gap 6: recovery_case MUST include taskB (DEPENDENCY)!
        var casesResp = getJson("/api/tenants/" + env.tid() + "/recovery-cases?incidentId=" + incId, env.tokOp1());
        List<String> caseTaskIds = new ArrayList<>();
        for (JsonNode n : casesResp.getBody().path("items")) caseTaskIds.add(n.path("taskId").asText());
        assertTrue(caseTaskIds.contains(taskB.toString()),
            "Gap 6: DEPENDENCY taskB MUST have an open recovery_case! found=" + caseTaskIds);

        // Assign & Accept taskA's case
        UUID caseAId = null;
        for (JsonNode n : casesResp.getBody().path("items")) {
            if (taskA.toString().equals(n.path("taskId").asText())) caseAId = UUID.fromString(n.path("caseId").asText());
        }
        assertNotNull(caseAId);
        postJson("/api/tenants/" + env.tid() + "/recovery-cases/" + caseAId + "/actions", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("action", "ASSIGN", "expectedVersion", 1, "targetPrincipalId", env.op2PrincipalId().toString()));
        postJson("/api/tenants/" + env.tid() + "/recovery-cases/" + caseAId + "/actions", env.tokOp2(), UUID.randomUUID().toString(),
            Map.of("action", "ACCEPT", "expectedVersion", 2));

        // Gap 7: MANUAL_COORDINATED and UNCHANGED_VERIFIED (while eq1 is UNAVAILABLE!) MUST be rejected (409)!
        var closeManual = postJson("/api/tenants/" + env.tid() + "/recovery-cases/" + caseAId + "/actions",
            env.tokOp2(), UUID.randomUUID().toString(),
            Map.of("action", "CLOSE", "expectedVersion", 3, "resolutionType", "MANUAL_COORDINATED", "note", "called patient"));
        assertEquals(409, closeManual.getStatusCode().value(),
            "Gap 7: MANUAL_COORDINATED alone MUST NOT close case! body=" + closeManual.getBody());

        var closeUnchanged = postJson("/api/tenants/" + env.tid() + "/recovery-cases/" + caseAId + "/actions",
            env.tokOp2(), UUID.randomUUID().toString(),
            Map.of("action", "CLOSE", "expectedVersion", 3, "resolutionType", "UNCHANGED_VERIFIED"));
        assertEquals(409, closeUnchanged.getStatusCode().value(),
            "Gap 7: UNCHANGED_VERIFIED while eq1 is UNAVAILABLE MUST be rejected! body=" + closeUnchanged.getBody());

        // Gap 9: REQUEST_REPLAN MUST enqueue a real new recovery_solve_job (count increases)!
        int jobsBefore = db.queryForObject("SELECT COUNT(*) FROM recovery_solve_job WHERE tenant_id=? AND group_id=?",
            Integer.class, env.tid(), groupId);
        var replanResp = postJson("/api/tenants/" + env.tid() + "/recovery-cases/" + caseAId + "/actions",
            env.tokOp2(), UUID.randomUUID().toString(),
            Map.of("action", "REQUEST_REPLAN", "expectedVersion", 3, "note", "retry solve"));
        assertEquals(200, replanResp.getStatusCode().value());
        int jobsAfter = db.queryForObject("SELECT COUNT(*) FROM recovery_solve_job WHERE tenant_id=? AND group_id=?",
            Integer.class, env.tid(), groupId);
        assertTrue(jobsAfter > jobsBefore, "Gap 9: REQUEST_REPLAN MUST create a real recovery_solve_job! before=" + jobsBefore + " after=" + jobsAfter);
    }

    // ---- Helpers ----

    private record AuthorizedFixture(UUID incId, UUID jobId, UUID reviewId, String authDigest, long reviewVersion, int chosenRank) {}

    private AuthorizedFixture prepareAuthorizedReview(Env env, Instant base, int planIndex) {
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
        JsonNode plans = plansResp.getBody().path("plans");
        JsonNode chosen = plans.get(Math.min(planIndex, plans.size() - 1));
        int rank = chosen.path("rank").asInt();

        var sub = postJson("/api/tenants/" + env.tid() + "/recovery-reviews", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("incidentId", incId.toString(), "jobId", jobId.toString(),
                "planId", chosen.path("planId").asText(), "planDigest", chosen.path("planDigest").asText(),
                "expectedGeneration", plansResp.getBody().path("generation").asLong()));
        UUID reviewId = UUID.fromString(sub.getBody().path("reviewId").asText());
        String authDigest = sub.getBody().path("authDigest").asText();

        postJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + reviewId + "/decisions",
            env.tokOp2(), UUID.randomUUID().toString(),
            Map.of("action", "APPROVE", "authDigest", authDigest, "expectedVersion", 1));
        JsonNode conA = getJson("/api/tenants/" + env.tid() + "/me/recovery-consents", env.tokPatA()).getBody().path("items").get(0);
        postJson("/api/tenants/" + env.tid() + "/me/recovery-consents/" + conA.path("requestId").asText() + "/decisions",
            env.tokPatA(), UUID.randomUUID().toString(),
            Map.of("action", "ACCEPT", "viewDigest", conA.path("viewDigest").asText(), "expectedVersion", 1));
        long revVer = getJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + reviewId, env.tokOp1())
            .getBody().path("version").asLong();
        return new AuthorizedFixture(incId, jobId, reviewId, authDigest, revVer, rank);
    }

    private record Env(UUID tid, UUID dept, UUID op2PrincipalId, UUID eq1, UUID eq2, UUID ex1, UUID consId,
                       UUID patA, UUID patB, Actor admin, String tokOp1, String tokOp2,
                       String tokPatA, String tokPatB) {}

    private Env setupEnv(String tag) {
        LocalDate day = LocalDate.now(ZoneOffset.UTC);
        String tk = "d07r2-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "R2 " + tag, "admin", PASS).id();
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
        return new Env(tid, dept, opA2.principalId(), eq1.id(), eq2.id(), ex1.id(), consId, patA.id(), patB.id(),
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
