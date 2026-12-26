package com.medslot.server.incident;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.incident.IncidentRecoveryAnalyzer;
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
 * D-M07-03A §15.1 red-baseline & regression verification suite:
 * 1. Missing required quota bucket (or zone mismatch) must NOT be treated as unlimited.
 * 2. True L2 expansion: A -> B -> C (A needs B's slot, B needs C's slot, C moves later -> scopeLayers=2).
 * 3. Canonical digest recomputation on GET / reuse: tampering persisted plan metrics/assignments must be rejected.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
@ExtendWith(TestSweeperLifecycleExtension.class)
class RecoveryPlans03ARedIT {
    private static final String SCHEMA = "d07_03a_s15_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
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
    void s15Gap1_missingQuotaBucketNotTreatedAsUnlimited() {
        var env = setupEnv("qmiss", false);
        Instant base = Instant.now().plusSeconds(7200).truncatedTo(ChronoUnit.HOURS);

        UUID itemA = UUID.randomUUID(), ordA = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordA, env.patA(), List.of(new OrderItemInput(itemA, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordA, env.tokPatA(), base, base.plusSeconds(1800),
            Map.of("constraints", Map.of("preferredEquipmentIds", Map.of(itemA.toString(), List.of(env.eq1().toString())))));

        // Close eq2 calendar on today (day 0) so recovery MUST try tomorrow (day + 1), where eq2 has NO quota bucket!
        LocalDate d0 = base.atZone(ZoneOffset.UTC).toLocalDate();
        long eq2Ver = db.queryForObject("SELECT version FROM equipment WHERE tenant_id=? AND id=?", Long.class, env.tid(), env.eq2());
        identity.replaceResourceCalendar(env.admin(), env.tid(), CalendarResourceKind.EQUIPMENT, env.eq2(), d0, eq2Ver, "UTC", List.of(), List.of());

        var rep = postJson("/api/tenants/" + env.tid() + "/incidents", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("kind", "EQUIPMENT_FAILURE", "resourceKind", "EQUIPMENT", "resourceId", env.eq1().toString(),
                "effectiveFrom", base.minusSeconds(60).toString(), "reason", "CT1 fault missing tomorrow quota"));
        UUID incId = UUID.fromString(rep.getBody().path("incidentId").asText());
        assertEquals(1, analyzer.runOneTick().completed());
        UUID jobId = UUID.fromString(getJson("/api/tenants/" + env.tid() + "/incidents/" + incId, env.tokOp1())
            .getBody().path("latestRecoveryJobId").asText());
        recoveryPlanService.runOneSolveTick();

        var getResp = getJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/recovery-plans/" + jobId, env.tokOp1());
        String eff = getResp.getBody().path("effectiveState").asText();
        assertNotEquals("READY", eff, "Missing tomorrow eq2 quota bucket must NEVER produce READY! resp=" + getResp.getBody());
        assertEquals(0, getResp.getBody().path("plans").size(), "No plans may be returned when eq2 quota bucket is missing!");
    }

    @Test
    void s15Gap2_trueL2Expansion_A_needs_B_needs_C() {
        var env = setupEnv("l2exp");
        Instant base = Instant.now().plusSeconds(7200).truncatedTo(ChronoUnit.HOURS);

        // Restrict eq2 calendar to [base, base+90m) so ONLY 3 slots exist: [0,30m), [30m,60m), [60m,90m)
        LocalDate d = base.atZone(ZoneOffset.UTC).toLocalDate();
        long eq2Ver = db.queryForObject("SELECT version FROM equipment WHERE tenant_id=? AND id=?", Long.class, env.tid(), env.eq2());
        identity.replaceResourceCalendar(env.admin(), env.tid(), CalendarResourceKind.EQUIPMENT, env.eq2(), d, eq2Ver, "UTC",
            List.of(new CalendarWindow(base, base.plusSeconds(90 * 60L))), List.of());

        // Patient A books eq1 at [base, base+30m) with HARD window [base, base+30m)
        UUID itemA = UUID.randomUUID(), ordA = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordA, env.patA(), List.of(new OrderItemInput(itemA, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordA, env.tokPatA(), base, base.plusSeconds(1800),
            Map.of("constraints", Map.of(
                "preferredEquipmentIds", Map.of(itemA.toString(), List.of(env.eq1().toString())),
                "perItemAllowedWindows", Map.of(itemA.toString(), List.of(Map.of("start", base.toString(), "end", base.plusSeconds(1800).toString()))))));

        // Patient B books eq2 at [base, base+30m) with HARD window [base, base+60m) -> can only move to [30m, 60m)!
        UUID itemB = UUID.randomUUID(), ordB = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordB, env.patB(), List.of(new OrderItemInput(itemB, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordB, env.tokPatB(), base, base.plusSeconds(1800),
            Map.of("constraints", Map.of(
                "requiredEquipmentIds", Map.of(itemB.toString(), List.of(env.eq2().toString())),
                "perItemAllowedWindows", Map.of(itemB.toString(), List.of(Map.of("start", base.toString(), "end", base.plusSeconds(3600).toString()))))));

        // Patient C books eq2 at [base+30m, base+60m) with window [base+30m, base+90m) -> can move to [60m, 90m)!
        UUID itemC = UUID.randomUUID(), ordC = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordC, env.patC(), List.of(new OrderItemInput(itemC, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordC, env.tokPatC(), base.plusSeconds(1800), base.plusSeconds(3600),
            Map.of("constraints", Map.of(
                "requiredEquipmentIds", Map.of(itemC.toString(), List.of(env.eq2().toString())),
                "perItemAllowedWindows", Map.of(itemC.toString(), List.of(Map.of("start", base.plusSeconds(1800).toString(), "end", base.plusSeconds(5400).toString()))))));

        // Report eq1 fault -> L0 (A) fails, L1 (A,B) fails because C blocks [30m,60m), L2 (A,B,C) MUST succeed!
        var rep = postJson("/api/tenants/" + env.tid() + "/incidents", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("kind", "EQUIPMENT_FAILURE", "resourceKind", "EQUIPMENT", "resourceId", env.eq1().toString(),
                "effectiveFrom", base.minusSeconds(60).toString(), "reason", "CT1 fault L2"));
        UUID incId = UUID.fromString(rep.getBody().path("incidentId").asText());
        assertEquals(1, analyzer.runOneTick().completed());
        UUID jobId = UUID.fromString(getJson("/api/tenants/" + env.tid() + "/incidents/" + incId, env.tokOp1())
            .getBody().path("latestRecoveryJobId").asText());
        var tick = recoveryPlanService.runOneSolveTick();
        assertEquals(1, tick.ready(), "True L2 expansion A->B->C must achieve READY!");

        var getResp = getJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/recovery-plans/" + jobId, env.tokOp1());
        assertEquals("READY", getResp.getBody().path("effectiveState").asText());
        assertEquals(2, getResp.getBody().path("scopeLayers").asInt(), "Must require L2 expansion (scopeLayers=2)!");
        JsonNode rank1 = getResp.getBody().path("plans").get(0);
        assertEquals(3, rank1.path("changedPatients").asInt(), "All 3 patients A, B, C must move!");
    }

    @Test
    void s15Gap3_tamperedPlanRejectedOnGet() {
        var env = setupEnv("tamp");
        Instant base = Instant.now().plusSeconds(7200).truncatedTo(ChronoUnit.HOURS);

        UUID itemA = UUID.randomUUID(), ordA = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordA, env.patA(), List.of(new OrderItemInput(itemA, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordA, env.tokPatA(), base, base.plusSeconds(1800),
            Map.of("constraints", Map.of("preferredEquipmentIds", Map.of(itemA.toString(), List.of(env.eq1().toString())))));

        var rep = postJson("/api/tenants/" + env.tid() + "/incidents", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("kind", "EQUIPMENT_FAILURE", "resourceKind", "EQUIPMENT", "resourceId", env.eq1().toString(),
                "effectiveFrom", base.minusSeconds(60).toString(), "reason", "CT1 fault tamper"));
        UUID incId = UUID.fromString(rep.getBody().path("incidentId").asText());
        assertEquals(1, analyzer.runOneTick().completed());
        UUID jobId = UUID.fromString(getJson("/api/tenants/" + env.tid() + "/incidents/" + incId, env.tokOp1())
            .getBody().path("latestRecoveryJobId").asText());
        assertEquals(1, recoveryPlanService.runOneSolveTick().ready());

        // Tamper recovery_plan.total_abs_shift_us in DB without changing plan_digest!
        db.update("UPDATE recovery_plan SET total_abs_shift_us = total_abs_shift_us + 999 WHERE tenant_id=? AND job_id=?",
            env.tid(), jobId);

        var afterTamper = getJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/recovery-plans/" + jobId, env.tokOp1());
        assertEquals("STALE", afterTamper.getBody().path("effectiveState").asText(),
            "Tampered recovery_plan row MUST be rejected as STALE on GET! resp=" + afterTamper.getBody());
        assertEquals(0, afterTamper.getBody().path("plans").size());
    }

    private record Env(UUID tid, UUID dept1, Actor admin, String tokOp1,
                       UUID patA, String tokPatA, UUID patB, String tokPatB, UUID patC, String tokPatC,
                       UUID eq1, UUID eq2, UUID rm1, UUID rm2, UUID stR1, UUID stR2, UUID ex1, UUID consId) {}

    private Env setupEnv(String tag) {
        return setupEnv(tag, true);
    }

    private Env setupEnv(String tag, boolean createEq2Quota) {
        LocalDate day = LocalDate.now(ZoneOffset.UTC);
        String tk = "d073s15-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "S15 " + tag, "admin", PASS).id();
        String tokAdmin = identity.login(tk, "admin", PASS).token();
        Actor admin = identity.authenticate(tokAdmin);
        UUID dept1 = identity.createDepartment(admin, tid, "rad", "Radiology").id();

        UUID opS1 = identity.createStaff(admin, tid, dept1, "op1", "Op 1").id();
        var opA1 = identity.createStaffAccount(admin, tid, opS1, "op1", PASS);
        identity.replaceAccountRoles(admin, tid, opA1.principalId(), List.of("OPERATOR"), opA1.version());
        String tokOp1 = identity.login(tk, "op1", PASS).token();

        UUID stM1 = identity.createStaff(admin, tid, dept1, "st1", "Tech 1").id();
        UUID stR1 = identity.createStaffResource(admin, tid, dept1, stM1, StaffResourceKind.TECHNICIAN).id();
        UUID stM2 = identity.createStaff(admin, tid, dept1, "st2", "Tech 2").id();
        UUID stR2 = identity.createStaffResource(admin, tid, dept1, stM2, StaffResourceKind.TECHNICIAN).id();

        UUID patA = identity.createPatient(admin, tid, "pa", "Pat A").id();
        identity.createPatientAccount(admin, tid, patA, "pata", PASS);
        String tokPatA = identity.login(tk, "pata", PASS).token();

        UUID patB = identity.createPatient(admin, tid, "pb", "Pat B").id();
        identity.createPatientAccount(admin, tid, patB, "patb", PASS);
        String tokPatB = identity.login(tk, "patb", PASS).token();

        UUID patC = identity.createPatient(admin, tid, "pc", "Pat C").id();
        identity.createPatientAccount(admin, tid, patC, "patc", PASS);
        String tokPatC = identity.login(tk, "patc", PASS).token();

        var eq1 = identity.createEquipment(admin, tid, dept1, "ct1", "CT 1", "ct");
        long eq1V = identity.replaceEquipmentCapabilities(admin, tid, dept1, eq1.id(), eq1.version(), List.of("ct")).version();
        var eq2 = identity.createEquipment(admin, tid, dept1, "ct2", "CT 2", "ct");
        long eq2V = identity.replaceEquipmentCapabilities(admin, tid, dept1, eq2.id(), eq2.version(), List.of("ct")).version();
        var rm1 = identity.createRoom(admin, tid, dept1, "rm1", "Room 1");
        long rm1V = identity.replaceRoomEquipment(admin, tid, dept1, rm1.id(), rm1.version(), List.of(eq1.id(), eq2.id())).version();
        var rm2 = identity.createRoom(admin, tid, dept1, "rm2", "Room 2");
        long rm2V = identity.replaceRoomEquipment(admin, tid, dept1, rm2.id(), rm2.version(), List.of(eq1.id(), eq2.id())).version();

        UUID consId = UUID.randomUUID();
        identity.createConsumable(admin, tid, consId, dept1, "dye", "Contrast Dye", "ml", 20);

        for (int off = -1; off <= 3; off++) {
            LocalDate d = day.plusDays(off);
            Instant s = d.atStartOfDay(ZoneOffset.UTC).toInstant();
            Instant e = d.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
            eq1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq1.id(), d, eq1V, "UTC", List.of(new CalendarWindow(s, e)), List.of()).version();
            eq2V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq2.id(), d, eq2V, "UTC", List.of(new CalendarWindow(s, e)), List.of()).version();
            rm1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm1.id(), d, rm1V, "UTC", List.of(new CalendarWindow(s, e)), List.of()).version();
            rm2V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm2.id(), d, rm2V, "UTC", List.of(new CalendarWindow(s, e)), List.of()).version();
            long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR1, d, sv1, "UTC", List.of(new CalendarWindow(s, e)), List.of());
            long sv2 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR2);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR2, d, sv2, "UTC", List.of(new CalendarWindow(s, e)), List.of());
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq1.id(), d, "UTC", 50, 0, 0);
            if (createEq2Quota || off <= 0) {
                identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq2.id(), d, "UTC", 50, 0, 0);
            }
            identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rm1.id(), d, "UTC", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rm2.id(), d, "UTC", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stR1, d, "UTC", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stR2, d, "UTC", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.CONSUMABLE, consId, d, "UTC", 50, 0, 0);
        }

        ExamItem ex1 = identity.createExamItem(admin, tid, "ex1", "CT 1", "imaging", "");
        identity.replaceRoomExamItems(admin, tid, dept1, rm1.id(), rm1V, List.of(ex1.id()));
        identity.replaceRoomExamItems(admin, tid, dept1, rm2.id(), rm2V, List.of(ex1.id()));
        long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
        identity.replaceStaffQualifications(admin, tid, dept1, stM1, sv1, List.of(ex1.id()), List.of(eq1.id(), eq2.id()));
        long sv2 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR2);
        identity.replaceStaffQualifications(admin, tid, dept1, stM2, sv2, List.of(ex1.id()), List.of(eq1.id(), eq2.id()));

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
        v1 = identity.replaceBookingPolicy(admin, tid, ex1.id(), v1, new BookingRules("UTC", day.minusDays(1), day.plusDays(30), 0, 86400 * 3650, true, 0, true, 0, true, true, 120, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
        identity.publishExamRule(admin, tid, ex1.id(), v1, "pub ex1");

        return new Env(tid, dept1, admin, tokOp1, patA, tokPatA, patB, tokPatB, patC, tokPatC,
            eq1.id(), eq2.id(), rm1.id(), rm2.id(), stR1, stR2, ex1.id(), consId);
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
