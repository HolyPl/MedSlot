package com.medslot.server.incident;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.incident.IncidentRecoveryAnalyzer;
import com.medslot.infrastructure.incident.IncidentService;
import com.medslot.infrastructure.incident.RecoveryPlanService;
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
 * D-M07-02 r2 (§11.1 & §14.1) authentic red-baseline & regression verification suite targeting the exact r1 gaps:
 * 1. Non-empty stock/quota balance versions & V40 quota_balance(tenant_id, bucket_id) staleness check (positive + drift).
 * 2. Trusted patient hard constraint persistence (requiredEquipmentIds) across plan -> hold -> confirm -> recovery.
 * 3. Active unconfirmed booking_hold exclusion so recovery never double-books on top of an active Hold.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
@ExtendWith(TestSweeperLifecycleExtension.class)
class RecoveryPlans02R2RedIT {
    private static final String SCHEMA = "d07_02r2_red_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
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
    void r2Gap1_stockQuotaVersionsAndQuotaBalanceSchemaCheck() {
        var env = setupEnvWithQuantities("qty");
        Instant base = Instant.now().plusSeconds(7200).truncatedTo(ChronoUnit.HOURS);
        UUID itemA = UUID.randomUUID();
        UUID ordA = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordA, env.patA(), List.of(new OrderItemInput(itemA, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordA, env.tokPatA(), base, base.plusSeconds(3600),
            Map.of("constraints", Map.of("preferredEquipmentIds", Map.of(itemA.toString(), List.of(env.eq1().toString())))));

        var rep = postJson("/api/tenants/" + env.tid() + "/incidents", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("kind", "EQUIPMENT_FAILURE", "resourceKind", "EQUIPMENT", "resourceId", env.eq1().toString(),
                "effectiveFrom", base.minusSeconds(60).toString(), "reason", "CT1 fault"));
        assertEquals(201, rep.getStatusCode().value());
        UUID incId = UUID.fromString(rep.getBody().path("incidentId").asText());
        assertEquals(1, analyzer.runOneTick().completed());

        var det = getJson("/api/tenants/" + env.tid() + "/incidents/" + incId, env.tokOp1());
        UUID jobId = UUID.fromString(det.getBody().path("latestRecoveryJobId").asText());
        assertEquals(1, recoveryPlanService.runOneSolveTick().ready());

        String vsnap = db.queryForObject("SELECT version_snapshot::text FROM recovery_solve_job WHERE tenant_id=? AND id=?",
            String.class, env.tid(), jobId);
        assertNotNull(vsnap);
        assertTrue(vsnap.contains(env.consumableId().toString()),
            "version_snapshot MUST record real stockBalanceVersions for consumable " + env.consumableId() + " but was: " + vsnap);
        assertTrue(vsnap.contains(env.quotaBucketEq2Id().toString()),
            "version_snapshot MUST record real quotaBalanceVersions for bucket " + env.quotaBucketEq2Id() + " but was: " + vsnap);

        // Positive check: unchanged snapshot MUST NOT be stale (r1 SQL failed on quota_balance.resource_kind!)
        assertFalse(IncidentService.isVersionSnapshotStaleInTx(db, env.tid(), vsnap),
            "Unchanged version_snapshot with real quotaBalanceVersions must NOT report stale!");

        // Drift check: bumping stock_balance version MUST make GET return STALE
        db.update("UPDATE stock_balance SET version = version + 1 WHERE tenant_id = ? AND consumable_id = ?",
            env.tid(), env.consumableId());
        var afterDrift = getJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/recovery-plans/" + jobId, env.tokOp1());
        assertEquals("STALE", afterDrift.getBody().path("effectiveState").asText(),
            "Stock balance version drift MUST mark recovery job STALE!");
    }

    @Test
    void r2Gap2_requiredEquipmentConstraintPreservedAndRespected() {
        var env = setupEnvWithQuantities("const");
        Instant base = Instant.now().plusSeconds(7200).truncatedTo(ChronoUnit.HOURS);

        UUID itemA = UUID.randomUUID();
        UUID ordA = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordA, env.patA(), List.of(new OrderItemInput(itemA, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordA, env.tokPatA(), base, base.plusSeconds(3600),
            Map.of("constraints", Map.of("requiredEquipmentIds", Map.of(itemA.toString(), List.of(env.eq1().toString())))));

        String persistedConstraints = db.queryForObject(
            "SELECT constraints::text FROM schedule_plan WHERE tenant_id=? AND order_id=? AND state='SELECTED'",
            String.class, env.tid(), ordA);
        assertTrue(persistedConstraints.contains(env.eq1().toString()),
            "schedule_plan.constraints must preserve exact requiredEquipmentIds UUID, not only count! got: " + persistedConstraints);

        var rep = postJson("/api/tenants/" + env.tid() + "/incidents", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("kind", "EQUIPMENT_FAILURE", "resourceKind", "EQUIPMENT", "resourceId", env.eq1().toString(),
                "effectiveFrom", base.minusSeconds(60).toString(), "reason", "CT1 fault"));
        UUID incId = UUID.fromString(rep.getBody().path("incidentId").asText());
        assertEquals(1, analyzer.runOneTick().completed());
        UUID jobId = UUID.fromString(getJson("/api/tenants/" + env.tid() + "/incidents/" + incId, env.tokOp1())
            .getBody().path("latestRecoveryJobId").asText());
        recoveryPlanService.runOneSolveTick();

        var getResp = getJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/recovery-plans/" + jobId, env.tokOp1());
        assertEquals("MANUAL_REQUIRED", getResp.getBody().path("effectiveState").asText(),
            "Patient A required eq1; recovery MUST NOT illegally move Patient A to eq2! resp=" + getResp.getBody());
    }

    @Test
    void r2Gap3_unconfirmedHoldBlocksRecoverySlot() {
        var env = setupEnvWithQuantities("hold");
        Instant base = Instant.now().plusSeconds(7200).truncatedTo(ChronoUnit.HOURS);

        // Patient A confirms on eq1 at [base, base+30m)
        UUID itemA = UUID.randomUUID();
        UUID ordA = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordA, env.patA(), List.of(new OrderItemInput(itemA, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordA, env.tokPatA(), base, base.plusSeconds(3600),
            Map.of("constraints", Map.of("preferredEquipmentIds", Map.of(itemA.toString(), List.of(env.eq1().toString())))));

        // Patient B creates an UNCONFIRMED Hold on eq2 at [base, base+30m) (no exam_task yet!)
        UUID itemB = UUID.randomUUID();
        UUID ordB = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordB, env.patB(), List.of(new OrderItemInput(itemB, env.ex1(), List.of())));
        var planB = postJson("/api/tenants/" + env.tid() + "/exam-orders/" + ordB + "/plans", env.tokPatB(), null,
            Map.of("expectedRevision", 1, "windowStart", base.toString(), "windowEnd", base.plusSeconds(3600).toString(), "topK", 1,
                "constraints", Map.of("requiredEquipmentIds", Map.of(itemB.toString(), List.of(env.eq2().toString())))));
        assertEquals(200, planB.getStatusCode().value(), "planB=" + planB.getBody());
        JsonNode p0 = planB.getBody().path("plans").get(0);
        var holdB = postJson("/api/tenants/" + env.tid() + "/holds", env.tokPatB(), UUID.randomUUID().toString(),
            Map.of("planId", p0.path("planId").asText(), "planDigest", p0.path("planDigest").asText()));
        assertEquals(201, holdB.getStatusCode().value(), "holdB=" + holdB.getBody());
        Instant holdBStart = Instant.parse(p0.path("items").get(0).path("serviceStart").asText());
        Instant holdBEnd = Instant.parse(p0.path("items").get(0).path("serviceEnd").asText());

        // Report eq1 fault
        var rep = postJson("/api/tenants/" + env.tid() + "/incidents", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("kind", "EQUIPMENT_FAILURE", "resourceKind", "EQUIPMENT", "resourceId", env.eq1().toString(),
                "effectiveFrom", base.minusSeconds(60).toString(), "reason", "CT1 fault"));
        UUID incId = UUID.fromString(rep.getBody().path("incidentId").asText());
        assertEquals(1, analyzer.runOneTick().completed());
        UUID jobId = UUID.fromString(getJson("/api/tenants/" + env.tid() + "/incidents/" + incId, env.tokOp1())
            .getBody().path("latestRecoveryJobId").asText());
        recoveryPlanService.runOneSolveTick();

        var getResp = getJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/recovery-plans/" + jobId, env.tokOp1());
        assertEquals("READY", getResp.getBody().path("effectiveState").asText());
        JsonNode assign = getResp.getBody().path("plans").get(0).path("assignments").get(0);
        Instant propStart = Instant.parse(assign.path("proposedStart").asText());
        Instant propEnd = Instant.parse(assign.path("proposedEnd").asText());
        boolean overlapsHold = propStart.isBefore(holdBEnd) && holdBStart.isBefore(propEnd);
        assertFalse(overlapsHold, "Recovery MUST NOT overlap active unconfirmed Hold [" + holdBStart + "," + holdBEnd + "), got [" + propStart + "," + propEnd + ")");
    }

    private record Env(UUID tid, UUID dept1, Actor admin, String tokOp1,
                       UUID patA, String tokPatA, UUID patB, String tokPatB,
                       UUID eq1, UUID eq2, UUID rm1, UUID stR1, UUID ex1,
                       UUID consumableId, UUID quotaBucketEq2Id) {}

    private Env setupEnvWithQuantities(String tag) {
        LocalDate day = LocalDate.now(ZoneOffset.UTC);
        String tk = "d072r2-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "Rec " + tag, "admin", PASS).id();
        String tokAdmin = identity.login(tk, "admin", PASS).token();
        Actor admin = identity.authenticate(tokAdmin);
        UUID dept1 = identity.createDepartment(admin, tid, "rad", "Radiology").id();

        UUID opS1 = identity.createStaff(admin, tid, dept1, "op1", "Op 1").id();
        var opA1 = identity.createStaffAccount(admin, tid, opS1, "op1", PASS);
        identity.replaceAccountRoles(admin, tid, opA1.principalId(), List.of("OPERATOR"), opA1.version());
        String tokOp1 = identity.login(tk, "op1", PASS).token();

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

        UUID consId = UUID.randomUUID();
        identity.createConsumable(admin, tid, consId, dept1, "dye", "Contrast Dye", "ml", 10);

        UUID quotaBucketEq2Id = null;
        for (int off = -1; off <= 3; off++) {
            LocalDate d = day.plusDays(off);
            Instant s = d.atStartOfDay(ZoneOffset.UTC).toInstant();
            Instant e = d.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
            eq1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq1.id(), d, eq1V, "UTC", List.of(new CalendarWindow(s, e)), List.of()).version();
            eq2V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq2.id(), d, eq2V, "UTC", List.of(new CalendarWindow(s, e)), List.of()).version();
            rm1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm1.id(), d, rm1V, "UTC", List.of(new CalendarWindow(s, e)), List.of()).version();
            long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR1, d, sv1, "UTC", List.of(new CalendarWindow(s, e)), List.of());
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq1.id(), d, "UTC", 10, 0, 0);
            var qb2 = identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq2.id(), d, "UTC", 10, 0, 0);
            if (d.equals(day)) quotaBucketEq2Id = qb2.id();
            identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rm1.id(), d, "UTC", 10, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stR1, d, "UTC", 10, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.CONSUMABLE, consId, d, "UTC", 10, 0, 0);
        }

        ExamItem ex1 = identity.createExamItem(admin, tid, "ex1", "CT 1", "imaging", "");
        identity.replaceRoomExamItems(admin, tid, dept1, rm1.id(), rm1V, List.of(ex1.id()));
        long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
        identity.replaceStaffQualifications(admin, tid, dept1, stM1, sv1, List.of(ex1.id()), List.of(eq1.id(), eq2.id()));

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
            new ResourceCombination(UUID.randomUUID(), List.of(eq2.id()), List.of(stR1), List.of(rm1.id()))), List.of()).version();
        v1 = identity.replaceBookingPolicy(admin, tid, ex1.id(), v1, new BookingRules("UTC", day.minusDays(1), day.plusDays(30), 0, 86400 * 3650, true, 0, true, 0, true, true, 120, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
        identity.publishExamRule(admin, tid, ex1.id(), v1, "pub ex1");

        return new Env(tid, dept1, admin, tokOp1, patA, tokPatA, patB, tokPatB,
            eq1.id(), eq2.id(), rm1.id(), stR1, ex1.id(), consId, quotaBucketEq2Id);
    }

    private UUID planHoldConfirm(UUID tid, UUID ordId, String tok, Instant s, Instant e, Map<String, Object> extra) {
        var req = new LinkedHashMap<String, Object>();
        req.put("expectedRevision", 1);
        req.put("windowStart", s.toString());
        req.put("windowEnd", e.toString());
        req.put("topK", 1);
        req.putAll(extra);
        var pr = postJson("/api/tenants/" + tid + "/exam-orders/" + ordId + "/plans", tok, null, req);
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
