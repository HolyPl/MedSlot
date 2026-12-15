package com.medslot.server.booking;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.infrastructure.availability.OrderCandidateFacade;
import com.medslot.infrastructure.availability.OrderCandidateFacade.PatientConstraintInput;
import com.medslot.infrastructure.booking.CanonicalHoldPlan;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.*;
import com.medslot.infrastructure.booking.InternalBookingHoldService.FaultPoint;
import com.medslot.infrastructure.booking.SchedulePlanService;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * D-M04-01A end-to-end PG + HTTP + OpenAPI verification:
 * - V43 schedule_plan immutability trigger & v3 canonical JSONB round-trip golden vector
 * - 4 formal PATIENT-self HTTP endpoints (plans, holds, hold detail, booking-operations/CREATE_HOLD)
 * - Auth matrix (401/403/404/400/409), multi-tab supersession, rank #2 cross-restart hold
 * - Idempotent replay (200), same-key different-payload (409), lost-response receipt recovery
 * - Concurrent 2-patient stock contention, concurrent patient max-2 hold limit, AFTER_PLAN_CONSUME rollback
 * - Dual concurrent PG expiry sweep + re-plan + re-book (without MQ consumer)
 * - Real OpenAPI 3.0.1 contract verification (all 4 new endpoints + original 59 paths preserved)
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
class PatientBooking01AIT {
    static final String SCHEMA = "d04_01a_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    static final String PASS = "Str0ng!Pass1234";

    @Autowired IdentityService identity;
    @Autowired SchedulePlanService bookingService;
    @Autowired TestRestTemplate http;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("medslot.db.schema", () -> SCHEMA);
        r.add("medslot.booking.expiry-sweep-initial-ms", () -> "600000"); // controlled explicitly in test
    }

    static JdbcTemplate jdbc() {
        var ds = DatabaseMigrations.environmentDataSource();
        ds.setCurrentSchema(SCHEMA + ",public");
        return new JdbcTemplate(ds);
    }

    @AfterAll
    static void cleanup() {
        jdbc().execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }

    @Test
    void openApiContractForFour01AEndpointsAndPreservedBaseline() {
        var resp = http.getForEntity("/v3/api-docs", JsonNode.class);
        assertEquals(200, resp.getStatusCode().value());
        JsonNode doc = resp.getBody();
        assertNotNull(doc);
        JsonNode paths = doc.path("paths");

        // All 4 new D-M04-01A endpoints present with exact methods, auth, and error codes
        JsonNode genPlans = paths.path("/api/tenants/{tenantId}/exam-orders/{orderId}/plans").path("post");
        assertFalse(genPlans.isMissingNode());
        assertTrue(genPlans.path("description").asText().contains("PATIENT"));
        assertTrue(genPlans.path("responses").has("200"));
        assertTrue(genPlans.path("responses").has("409"));
        assertTrue(genPlans.path("responses").has("503"));

        JsonNode createHold = paths.path("/api/tenants/{tenantId}/holds").path("post");
        assertFalse(createHold.isMissingNode());
        assertTrue(createHold.path("responses").has("201"));
        assertTrue(createHold.path("responses").has("200"));
        assertTrue(createHold.path("responses").has("409"));
        assertTrue(createHold.path("parameters").toString().contains("Idempotency-Key"));

        JsonNode getHold = paths.path("/api/tenants/{tenantId}/holds/{holdId}").path("get");
        assertFalse(getHold.isMissingNode());
        assertTrue(getHold.path("responses").has("200"));
        assertTrue(getHold.path("responses").has("404"));

        JsonNode getOp = paths.path("/api/tenants/{tenantId}/booking-operations/{operationType}").path("get");
        assertFalse(getOp.isMissingNode());
        assertTrue(getOp.path("parameters").toString().contains("Idempotency-Key"));
        assertTrue(getOp.path("parameters").toString().contains("CREATE_HOLD"));

        // 01B adds confirm + appointment detail + appointment history (66 paths / 100 ops)
        assertFalse(paths.path("/api/tenants/{tenantId}/holds/{holdId}/confirm").isMissingNode());
        assertFalse(paths.path("/api/tenants/{tenantId}/appointments").isMissingNode());
        assertFalse(paths.path("/api/tenants/{tenantId}/appointments/{appointmentId}").isMissingNode());

        int pathCount = paths.size();
        int opCount = 0;
        var it = paths.elements();
        while (it.hasNext()) opCount += it.next().size();
        assertTrue(pathCount >= 66, "expected >= 66 paths (59 baseline + 7 booking), got " + pathCount);
        assertTrue(opCount >= 100, "expected >= 100 ops (93 baseline + 7 booking), got " + opCount);
        System.out.printf("D04_OPENAPI_EVIDENCE: paths=%d ops=%d%n", pathCount, opCount);
    }

    @Test
    void constraintDigestCanonicalDeterminism() {
        UUID i1 = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID i2 = UUID.fromString("00000000-0000-0000-0000-000000000002");
        UUID s1 = UUID.fromString("00000000-0000-0000-0000-000000000011");
        UUID s2 = UUID.fromString("00000000-0000-0000-0000-000000000012");
        Instant t1 = Instant.parse("2030-07-01T09:00:00Z");
        Instant t2 = Instant.parse("2030-07-01T10:00:00Z");

        var m1 = new LinkedHashMap<UUID, Set<UUID>>();
        m1.put(i1, new LinkedHashSet<>(List.of(s1, s2)));
        m1.put(i2, new LinkedHashSet<>(List.of(s2)));
        var m2 = new LinkedHashMap<UUID, Set<UUID>>();
        m2.put(i2, new LinkedHashSet<>(List.of(s2)));
        m2.put(i1, new LinkedHashSet<>(List.of(s2, s1)));

        var c1 = new PatientConstraintInput(
            Map.of(i1, List.of(new TimeInterval(t1, t2))), m1, Map.of(), Map.of(), Map.of(), Map.of(),
            t2, false, true, ZoneOffset.UTC, 3, List.of());
        var c2 = new PatientConstraintInput(
            Map.of(i1, List.of(new TimeInterval(t1, t2))), m2, Map.of(), Map.of(), Map.of(), Map.of(),
            t2, false, true, ZoneOffset.UTC, 3, List.of());
        var c3 = new PatientConstraintInput(
            Map.of(i1, List.of(new TimeInterval(t1, t2))), m2, Map.of(), Map.of(), Map.of(), Map.of(),
            t2, true, true, ZoneOffset.UTC, 3, List.of());

        String d1 = OrderCandidateFacade.computeConstraintDigest(c1, ZoneOffset.UTC);
        String d2 = OrderCandidateFacade.computeConstraintDigest(c2, ZoneOffset.UTC);
        String d3 = OrderCandidateFacade.computeConstraintDigest(c3, ZoneOffset.UTC);
        assertEquals(64, d1.length());
        assertEquals(d1, d2, "reordered maps/sets must produce identical constraintDigest");
        assertNotEquals(d1, d3, "single boolean field change must change constraintDigest");
    }

    @Test
    void fullHttp01ALifecycleSecuritySupersessionRestartReplayContentionRollbackAndExpiry() throws Exception {
        var db = jdbc();
        String t1Key = "t1-" + UUID.randomUUID().toString().substring(0, 6);
        String t2Key = "t2-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tenant1 = identity.bootstrap(t1Key, "Tenant 1", "admin1", PASS).id();
        String adminTok = identity.login(t1Key, "admin1", PASS).token();
        Actor admin1 = identity.authenticate(adminTok);

        UUID tenant2 = identity.bootstrap(t2Key, "Tenant 2", "admin2", PASS).id();
        Actor admin2 = identity.authenticate(identity.login(t2Key, "admin2", PASS).token());
        UUID patC = identity.createPatient(admin2, tenant2, "pat-c", "Patient C").id();
        identity.createPatientAccount(admin2, tenant2, patC, "patc", PASS);
        String tokC = identity.login(t2Key, "patc", PASS).token();

        UUID deptId = identity.createDepartment(admin1, tenant1, "rad", "Radiology").id();
        UUID patA = identity.createPatient(admin1, tenant1, "pat-a", "Patient A").id();
        identity.createPatientAccount(admin1, tenant1, patA, "pata", PASS);
        String tokA = identity.login(t1Key, "pata", PASS).token();
        Actor actorA = identity.authenticate(tokA);

        UUID patB = identity.createPatient(admin1, tenant1, "pat-b", "Patient B").id();
        identity.createPatientAccount(admin1, tenant1, patB, "patb", PASS);
        String tokB = identity.login(t1Key, "patb", PASS).token();

        UUID stM1 = identity.createStaff(admin1, tenant1, deptId, "st-1", "Tech 1").id();
        UUID stR1 = identity.createStaffResource(admin1, tenant1, deptId, stM1, StaffResourceKind.TECHNICIAN).id();

        LocalDate day = LocalDate.of(2030, 8, 10);
        Instant ds0 = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant de0 = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant winStart = ds0.plusSeconds(8 * 3600);
        Instant winEnd = ds0.plusSeconds(14 * 3600);

        var eq = identity.createEquipment(admin1, tenant1, deptId, "ct-1", "CT 1", "ct");
        long eqVer = identity.replaceEquipmentCapabilities(admin1, tenant1, deptId, eq.id(), eq.version(), List.of("ct")).version();
        eqVer = identity.replaceResourceCalendar(admin1, tenant1, CalendarResourceKind.EQUIPMENT, eq.id(), day, eqVer, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();

        var rm = identity.createRoom(admin1, tenant1, deptId, "rm-1", "Room 1");
        long rmVer = identity.replaceRoomEquipment(admin1, tenant1, deptId, rm.id(), rm.version(), List.of(eq.id())).version();
        rmVer = identity.replaceResourceCalendar(admin1, tenant1, CalendarResourceKind.ROOM, rm.id(), day, rmVer, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();

        long stVer = identity.staffResource(admin1, tenant1, deptId, stM1).version();
        stVer = identity.replaceResourceCalendar(admin1, tenant1, CalendarResourceKind.STAFF, stR1, day, stVer, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();

        var ex1 = identity.createExamItem(admin1, tenant1, "ex-1", "Exam 1", "imaging", "");
        rmVer = identity.replaceRoomExamItems(admin1, tenant1, deptId, rm.id(), rmVer, List.of(ex1.id())).version();
        identity.replaceStaffQualifications(admin1, tenant1, deptId, stM1, stVer, List.of(ex1.id()), List.of(eq.id()));

        // Stock = 3 (each exam needs 1; allows 3 total holds, then we test scarce stock=1 on ex2!)
        var cons = identity.createConsumable(admin1, tenant1, UUID.randomUUID(), deptId, "dye-1", "Dye 1", "ml", 10);
        var scarceCons = identity.createConsumable(admin1, tenant1, UUID.randomUUID(), deptId, "dye-scarce", "Scarce", "ml", 1);
        identity.putResourceQuota(admin1, tenant1, QuotaResourceKind.EQUIPMENT, eq.id(), day, "UTC", 20, 0, 0);
        identity.putResourceQuota(admin1, tenant1, QuotaResourceKind.ROOM, rm.id(), day, "UTC", 20, 0, 0);
        identity.putResourceQuota(admin1, tenant1, QuotaResourceKind.STAFF, stR1, day, "UTC", 20, 0, 0);
        identity.putResourceQuota(admin1, tenant1, QuotaResourceKind.CONSUMABLE, cons.id(), day, "UTC", 20, 0, 0);
        identity.putResourceQuota(admin1, tenant1, QuotaResourceKind.CONSUMABLE, scarceCons.id(), day, "UTC", 20, 0, 0);

        publishSimpleExam(admin1, tenant1, ex1, eq.id(), stR1, rm.id(), cons.id(), day);
        var exScarce = identity.createExamItem(admin1, tenant1, "ex-sc", "Scarce Exam", "imaging", "");
        rmVer = identity.replaceRoomExamItems(admin1, tenant1, deptId, rm.id(), rmVer, List.of(ex1.id(), exScarce.id())).version();
        long stVer2 = identity.staffResource(admin1, tenant1, deptId, stM1).version();
        identity.replaceStaffQualifications(admin1, tenant1, deptId, stM1, stVer2, List.of(ex1.id(), exScarce.id()), List.of(eq.id()));
        publishSimpleExam(admin1, tenant1, exScarce, eq.id(), stR1, rm.id(), scarceCons.id(), day);

        UUID orderA1 = UUID.randomUUID();
        identity.createExamOrder(admin1, tenant1, orderA1, patA, List.of(new OrderItemInput(UUID.randomUUID(), ex1.id(), List.of())));
        UUID orderA2 = UUID.randomUUID();
        identity.createExamOrder(admin1, tenant1, orderA2, patA, List.of(new OrderItemInput(UUID.randomUUID(), ex1.id(), List.of())));
        UUID orderA3 = UUID.randomUUID();
        identity.createExamOrder(admin1, tenant1, orderA3, patA, List.of(new OrderItemInput(UUID.randomUUID(), ex1.id(), List.of())));

        String plansUrl = "/api/tenants/" + tenant1 + "/exam-orders/" + orderA1 + "/plans";
        String holdsUrl = "/api/tenants/" + tenant1 + "/holds";
        Map<String, Object> planBody = Map.of("expectedRevision", 1, "windowStart", winStart.toString(), "windowEnd", winEnd.toString(), "topK", 3);

        // 1. Auth & input negative checks
        assertEquals(401, http.postForEntity(plansUrl, planBody, String.class).getStatusCode().value());
        assertEquals(403, postJson(plansUrl, adminTok, null, planBody).getStatusCode().value());
        assertEquals(403, postJson(plansUrl, tokC, null, planBody).getStatusCode().value());
        assertEquals(404, postJson(plansUrl, tokB, null, planBody).getStatusCode().value());
        assertEquals(400, postJson(plansUrl, tokA, null, Map.of("expectedRevision", 1, "windowStart", winStart.toString(),
            "windowEnd", winEnd.toString(), "institutionZone", "UTC")).getStatusCode().value()); // unknown client zone rejected!
        assertEquals(400, getJson("/api/tenants/" + tenant1 + "/booking-operations/UNKNOWN_OP", tokA, UUID.randomUUID().toString()).getStatusCode().value());
        assertEquals(200, getJson("/api/tenants/" + tenant1 + "/booking-operations/CONFIRM", tokA, UUID.randomUUID().toString()).getStatusCode().value());

        // 2. Multi-tab plan generation: Group 1 -> Group 2 supersedes Group 1!
        var g1Resp = postJson(plansUrl, tokA, null, planBody);
        assertEquals(200, g1Resp.getStatusCode().value());
        assertTrue(g1Resp.getHeaders().getCacheControl().contains("no-store"));
        JsonNode g1 = g1Resp.getBody();
        assertEquals("FEASIBLE", g1.path("status").asText());
        assertTrue(g1.path("plans").size() >= 2);
        String g1PlanId = g1.path("plans").get(0).path("planId").asText();
        String g1Digest = g1.path("plans").get(0).path("planDigest").asText();

        // Test V43 immutability trigger directly on PG: mutating plan_digest MUST fail!
        assertThrows(DataIntegrityViolationException.class, () ->
            db.update("UPDATE schedule_plan SET plan_digest = ? WHERE tenant_id = ? AND id = ?",
                "a".repeat(64), tenant1, UUID.fromString(g1PlanId)));

        // Second tab generates Group 2 -> Group 1 becomes SUPERSEDED!
        var g2Resp = postJson(plansUrl, tokA, null, planBody);
        assertEquals(200, g2Resp.getStatusCode().value());
        JsonNode g2 = g2Resp.getBody();
        assertNotEquals(g1.path("groupId").asText(), g2.path("groupId").asText());
        assertEquals("SUPERSEDED", db.queryForObject(
            "SELECT state FROM schedule_plan WHERE tenant_id = ? AND id = ?", String.class, tenant1, UUID.fromString(g1PlanId)));

        // Selecting superseded Group 1 plan -> 409 STALE with canReplan=true!
        var staleHold = postJson(holdsUrl, tokA, UUID.randomUUID().toString(), Map.of("planId", g1PlanId, "planDigest", g1Digest));
        assertEquals(409, staleHold.getStatusCode().value());
        assertEquals("STALE", staleHold.getBody().path("code").asText());
        assertTrue(staleHold.getBody().path("canReplan").asBoolean());

        // 3. Cross-restart v3 JSONB round-trip golden vector + FaultPoint.AFTER_PLAN_CONSUME full rollback!
        JsonNode rank2 = g2.path("plans").get(1);
        UUID rank2PlanId = UUID.fromString(rank2.path("planId").asText());
        String rank2Digest = rank2.path("planDigest").asText();

        // Fresh SchedulePlanService simulating JVM restart (zero in-memory cache!)
        var restartedSvc = new SchedulePlanService(identity.dataSource(), identity, null);
        TrustedCandidatePlan reloaded = restartedSvc.loadPersistedPlan(tenant1, rank2PlanId).orElseThrow();
        assertEquals(rank2Digest, CanonicalHoldPlan.planDigest(reloaded), "v3 golden vector digest must survive JSONB round-trip across restart");

        // Fault injection right after schedule_plan -> SELECTED: must roll back EVERYTHING!
        assertThrows(RuntimeException.class, () ->
            restartedSvc.createHold(actorA, tenant1, new HoldCommand(rank2PlanId, rank2Digest, UUID.randomUUID()),
                fp -> { if (fp == FaultPoint.AFTER_PLAN_CONSUME) throw new RuntimeException("INJECTED_FAULT_AFTER_PLAN_CONSUME"); }));
        assertEquals("VERIFIED", db.queryForObject(
            "SELECT state FROM schedule_plan WHERE tenant_id = ? AND id = ?", String.class, tenant1, rank2PlanId));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM booking_hold WHERE tenant_id = ? AND plan_id = ?",
            Integer.class, tenant1, rank2PlanId));

        // 4. Real HTTP Hold on rank #2 (201) -> Idempotent replay (200) -> Same-key different payload (409) -> Receipt recovery!
        UUID idemKey1 = UUID.randomUUID();
        var holdResp = postJson(holdsUrl, tokA, idemKey1.toString(), Map.of("planId", rank2PlanId.toString(), "planDigest", rank2Digest));
        assertEquals(201, holdResp.getStatusCode().value());
        assertFalse(holdResp.getBody().path("replayed").asBoolean());
        String holdId1 = holdResp.getBody().path("holdId").asText();
        assertEquals("SELECTED", db.queryForObject(
            "SELECT state FROM schedule_plan WHERE tenant_id = ? AND id = ?", String.class, tenant1, rank2PlanId));

        // Replay -> 200 OK, replayed=true, same holdId, stock reserved still 1!
        var replayResp = postJson(holdsUrl, tokA, idemKey1.toString(), Map.of("planId", rank2PlanId.toString(), "planDigest", rank2Digest));
        assertEquals(200, replayResp.getStatusCode().value());
        assertTrue(replayResp.getBody().path("replayed").asBoolean());
        assertEquals(holdId1, replayResp.getBody().path("holdId").asText());
        assertEquals(1L, db.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id = ? AND consumable_id = ?",
            Long.class, tenant1, cons.id()));

        // Same key, different payload -> 409 IDEMPOTENCY_KEY_REUSED!
        var diffPayload = postJson(holdsUrl, tokA, idemKey1.toString(), Map.of("planId", g1PlanId, "planDigest", g1Digest));
        assertEquals(409, diffPayload.getStatusCode().value());
        assertEquals("IDEMPOTENCY_KEY_REUSED", diffPayload.getBody().path("code").asText());

        // Lost-response receipt recovery via GET /booking-operations/CREATE_HOLD
        var opCommit = getJson("/api/tenants/" + tenant1 + "/booking-operations/CREATE_HOLD", tokA, idemKey1.toString());
        assertEquals(200, opCommit.getStatusCode().value());
        assertEquals("COMMITTED", opCommit.getBody().path("status").asText());
        assertEquals(holdId1, opCommit.getBody().path("holdId").asText());
        assertEquals("HELD", opCommit.getBody().path("currentHoldState").asText());
        assertTrue(opCommit.getBody().path("confirmable").asBoolean());

        // Unknown key or another patient querying Patient A's key -> UNKNOWN (no leak!)
        assertEquals("UNKNOWN", getJson("/api/tenants/" + tenant1 + "/booking-operations/CREATE_HOLD", tokA, UUID.randomUUID().toString()).getBody().path("status").asText());
        assertEquals("UNKNOWN", getJson("/api/tenants/" + tenant1 + "/booking-operations/CREATE_HOLD", tokB, idemKey1.toString()).getBody().path("status").asText());

        // GET /holds/{holdId}: Patient A gets 200, Patient B gets 404!
        var detailA = getJson("/api/tenants/" + tenant1 + "/holds/" + holdId1, tokA, null);
        assertEquals(200, detailA.getStatusCode().value());
        assertTrue(detailA.getBody().path("confirmable").asBoolean());
        assertEquals(404, getJson("/api/tenants/" + tenant1 + "/holds/" + holdId1, tokB, null).getStatusCode().value());

        // 5. Concurrent race for Patient A's last hold slot (max=2; already holds 1 -> orderA2 vs orderA3 -> exactly 1 wins, 1 gets 409 LIMIT_EXCEEDED!)
        JsonNode pA2 = postJson("/api/tenants/" + tenant1 + "/exam-orders/" + orderA2 + "/plans", tokA, null, planBody).getBody().path("plans").get(0);
        JsonNode pA3 = postJson("/api/tenants/" + tenant1 + "/exam-orders/" + orderA3 + "/plans", tokA, null, planBody).getBody().path("plans").get(0);
        var limitStatuses = runTwoConcurrentHolds(holdsUrl, tokA, pA2, tokA, pA3);
        assertEquals(List.of(201, 409), limitStatuses, "concurrent last-slot race must yield exactly one 201 and one 409");

        // 6. Dual concurrent PG expiry sweep + re-plan + re-book by Patient B!
        db.update("UPDATE booking_hold SET created_at = clock_timestamp() - interval '20 seconds', expires_at = clock_timestamp() - interval '10 seconds' WHERE tenant_id = ? AND state = 'HELD'", tenant1);
        var expiredDetail = getJson("/api/tenants/" + tenant1 + "/holds/" + holdId1, tokA, null);
        assertFalse(expiredDetail.getBody().path("confirmable").asBoolean());
        assertTrue(expiredDetail.getBody().path("expiredPendingRelease").asBoolean());

        ExecutorService sweepPool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch go = new CountDownLatch(1);
            Future<Integer> s1 = sweepPool.submit(() -> { go.await(5, TimeUnit.SECONDS); return bookingService.sweepDueHolds(50); });
            Future<Integer> s2 = sweepPool.submit(() -> { go.await(5, TimeUnit.SECONDS); return bookingService.sweepDueHolds(50); });
            go.countDown();
            int totalReleased = s1.get(10, TimeUnit.SECONDS) + s2.get(10, TimeUnit.SECONDS);
            assertEquals(2, totalReleased, "dual concurrent sweep must release each expired hold exactly once");
        } finally {
            sweepPool.shutdownNow();
        }
        assertEquals(0L, db.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id = ? AND consumable_id = ?",
            Long.class, tenant1, cons.id()));

        // 7. Two patients concurrently racing for scarce stock=1 -> exactly 1 wins (201), 1 rejected (409)!
        UUID ordScarceA = UUID.randomUUID(), ordScarceB = UUID.randomUUID();
        identity.createExamOrder(admin1, tenant1, ordScarceA, patA, List.of(new OrderItemInput(UUID.randomUUID(), exScarce.id(), List.of())));
        identity.createExamOrder(admin1, tenant1, ordScarceB, patB, List.of(new OrderItemInput(UUID.randomUUID(), exScarce.id(), List.of())));
        JsonNode pSA = postJson("/api/tenants/" + tenant1 + "/exam-orders/" + ordScarceA + "/plans", tokA, null, planBody).getBody().path("plans").get(0);
        JsonNode pSB = postJson("/api/tenants/" + tenant1 + "/exam-orders/" + ordScarceB + "/plans", tokB, null, planBody).getBody().path("plans").get(0);
        var scarceStatuses = runTwoConcurrentHolds(holdsUrl, tokA, pSA, tokB, pSB);
        assertEquals(List.of(201, 409), scarceStatuses, "2-patient scarce stock=1 race must yield exactly one 201 and one 409");
        assertEquals(1L, db.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id = ? AND consumable_id = ?",
            Long.class, tenant1, scarceCons.id()));

        System.out.println("D04_01A_HTTP_EVIDENCE: auth=PASS supersession=PASS v3RoundTrip=PASS faultRollback=PASS replay=200 recovery=COMMITTED limitRace=201/409 dualSweep=2 scarceRace=201/409");
    }

    @Test
    void linuxCpSatHttpComplexOrderPlansAndHold() {
        Assumptions.assumeTrue(
            System.getProperty("os.name", "").toLowerCase().contains("linux")
                && System.getenv("MEDSLOT_SOLVER_CLASSPATH") != null
                && !System.getenv("MEDSLOT_SOLVER_CLASSPATH").isBlank(),
            "Linux Docker CP-SAT HTTP test runs only when MEDSLOT_SOLVER_CLASSPATH is set on Linux");

        String tKey = "tcp-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tenantId = identity.bootstrap(tKey, "Linux CP Center", "admin", PASS).id();
        Actor admin = identity.authenticate(identity.login(tKey, "admin", PASS).token());
        UUID deptId = identity.createDepartment(admin, tenantId, "rad", "Radiology").id();
        UUID patId = identity.createPatient(admin, tenantId, "pat-cp", "CP Patient").id();
        identity.createPatientAccount(admin, tenantId, patId, "patcp", PASS);
        String patTok = identity.login(tKey, "patcp", PASS).token();

        LocalDate day = LocalDate.of(2030, 8, 20);
        Instant ds0 = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant de0 = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant winStart = ds0.plusSeconds(8 * 3600);
        Instant winEnd = ds0.plusSeconds(20 * 3600);

        // 3 equipment x 2 staff = 6 combos/item x >=3 time samples -> 5-item order P > 200,000 -> AUTO routes to Linux CP-SAT!
        var eqs = new ArrayList<UUID>();
        for (int e = 0; e < 3; e++) {
            var eq = identity.createEquipment(admin, tenantId, deptId, "ct-cp" + e, "CT " + e, "ct");
            long ev = identity.replaceEquipmentCapabilities(admin, tenantId, deptId, eq.id(), eq.version(), List.of("ct")).version();
            ev = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.EQUIPMENT, eq.id(), day, ev, "UTC",
                List.of(new CalendarWindow(ds0, de0)), List.of()).version();
            identity.putResourceQuota(admin, tenantId, QuotaResourceKind.EQUIPMENT, eq.id(), day, "UTC", 50, 0, 0);
            eqs.add(eq.id());
        }
        var rm = identity.createRoom(admin, tenantId, deptId, "rm-cp", "Room CP");
        long rmVer = identity.replaceRoomEquipment(admin, tenantId, deptId, rm.id(), rm.version(), eqs).version();
        rmVer = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.ROOM, rm.id(), day, rmVer, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.ROOM, rm.id(), day, "UTC", 50, 0, 0);

        UUID sm1 = identity.createStaff(admin, tenantId, deptId, "st-cp1", "Tech 1").id();
        UUID sr1 = identity.createStaffResource(admin, tenantId, deptId, sm1, StaffResourceKind.TECHNICIAN).id();
        long s1v = identity.staffResource(admin, tenantId, deptId, sm1).version();
        s1v = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.STAFF, sr1, day, s1v, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.STAFF, sr1, day, "UTC", 50, 0, 0);

        UUID sm2 = identity.createStaff(admin, tenantId, deptId, "st-cp2", "Tech 2").id();
        UUID sr2 = identity.createStaffResource(admin, tenantId, deptId, sm2, StaffResourceKind.TECHNICIAN).id();
        long s2v = identity.staffResource(admin, tenantId, deptId, sm2).version();
        s2v = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.STAFF, sr2, day, s2v, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.STAFF, sr2, day, "UTC", 50, 0, 0);

        var cons = identity.createConsumable(admin, tenantId, UUID.randomUUID(), deptId, "dye-cp", "Dye CP", "ml", 30);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.CONSUMABLE, cons.id(), day, "UTC", 30, 0, 0);

        var examIds = new ArrayList<UUID>();
        for (int i = 0; i < 5; i++) {
            examIds.add(identity.createExamItem(admin, tenantId, "ex-cp" + i, "Exam CP" + i, "imaging", "").id());
        }
        rmVer = identity.replaceRoomExamItems(admin, tenantId, deptId, rm.id(), rmVer, examIds).version();
        identity.replaceStaffQualifications(admin, tenantId, deptId, sm1, s1v, examIds, eqs);
        identity.replaceStaffQualifications(admin, tenantId, deptId, sm2, s2v, examIds, eqs);

        for (int i = 0; i < 5; i++) {
            UUID exId = examIds.get(i);
            long v = identity.editExamItemDuration(admin, tenantId, exId, 900, 1L).version();
            v = identity.replaceExamResourceRequirements(admin, tenantId, exId, v, 1,
                List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
            v = identity.replaceExamOccupationOffsets(admin, tenantId, exId, v, List.of(
                new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0),
                new OccupationOffset(OccupationResourceKind.STAFF, 0, 0),
                new OccupationOffset(OccupationResourceKind.ROOM, 0, 0),
                new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0))).version();
            var combos = new ArrayList<ResourceCombination>();
            for (UUID eqId : eqs) {
                combos.add(new ResourceCombination(UUID.randomUUID(), List.of(eqId), List.of(sr1), List.of(rm.id())));
                combos.add(new ResourceCombination(UUID.randomUUID(), List.of(eqId), List.of(sr2), List.of(rm.id())));
            }
            v = identity.replaceResourcePolicy(admin, tenantId, exId, v, combos, List.of()).version();
            if (i > 0) {
                v = identity.replaceExamDependencies(admin, tenantId, exId, v,
                    List.of(new ExamPrerequisite(examIds.get(i - 1), 60))).version();
            }
            v = identity.replaceBookingPolicy(admin, tenantId, exId, v, new BookingRules("UTC", day, day,
                0, 86400 * 3650, true, 0, true, 0, false, false, 600, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
            v = identity.replaceExamConsumables(admin, tenantId, exId, v, List.of(new ConsumableNeed(cons.id(), 1))).version();
            identity.publishExamRule(admin, tenantId, exId, v, "Pub CP" + i);
        }

        UUID ordId = UUID.randomUUID();
        var itemIds = new ArrayList<UUID>();
        var inputs = new ArrayList<OrderItemInput>();
        for (int i = 0; i < 5; i++) {
            UUID iid = UUID.randomUUID();
            itemIds.add(iid);
            inputs.add(new OrderItemInput(iid, examIds.get(i), i == 0 ? List.of() : List.of(itemIds.get(i - 1))));
        }
        identity.createExamOrder(admin, tenantId, ordId, patId, inputs);

        var plansResp = postJson("/api/tenants/" + tenantId + "/exam-orders/" + ordId + "/plans", patTok, null,
            Map.of("expectedRevision", 1, "windowStart", winStart.toString(), "windowEnd", winEnd.toString(), "topK", 2));
        assertEquals(200, plansResp.getStatusCode().value());
        JsonNode body = plansResp.getBody();
        assertEquals("FEASIBLE", body.path("status").asText());
        assertEquals("CPSAT", body.path("solverPath").asText(), "complex 5-item HTTP order MUST route to Linux CP-SAT");
        assertTrue(body.path("plans").size() >= 2);

        JsonNode rank2 = body.path("plans").get(1);
        var holdResp = postJson("/api/tenants/" + tenantId + "/holds", patTok, UUID.randomUUID().toString(),
            Map.of("planId", rank2.path("planId").asText(), "planDigest", rank2.path("planDigest").asText()));
        assertEquals(201, holdResp.getStatusCode().value());
        assertEquals(5L, jdbc().queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id = ? AND consumable_id = ?",
            Long.class, tenantId, cons.id()));

        System.out.printf("D04_01A_LINUX_CPSAT_HTTP_EVIDENCE: solverPath=%s plans=%d holdId=%s stockReserved=5%n",
            body.path("solverPath").asText(), body.path("plans").size(), holdResp.getBody().path("holdId").asText());
    }

    private List<Integer> runTwoConcurrentHolds(String url, String tok1, JsonNode p1, String tok2, JsonNode p2) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            Future<Integer> f1 = pool.submit(() -> {
                ready.countDown(); go.await(5, TimeUnit.SECONDS);
                return postJson(url, tok1, UUID.randomUUID().toString(),
                    Map.of("planId", p1.path("planId").asText(), "planDigest", p1.path("planDigest").asText())).getStatusCode().value();
            });
            Future<Integer> f2 = pool.submit(() -> {
                ready.countDown(); go.await(5, TimeUnit.SECONDS);
                return postJson(url, tok2, UUID.randomUUID().toString(),
                    Map.of("planId", p2.path("planId").asText(), "planDigest", p2.path("planDigest").asText())).getStatusCode().value();
            });
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            var list = new ArrayList<>(List.of(f1.get(15, TimeUnit.SECONDS), f2.get(15, TimeUnit.SECONDS)));
            list.sort(Integer::compareTo);
            return list;
        } finally {
            pool.shutdownNow();
        }
    }

    private ResponseEntity<JsonNode> postJson(String url, String token, String idemKey, Object body) {
        var h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) h.setBearerAuth(token);
        if (idemKey != null) h.set("Idempotency-Key", idemKey);
        return http.exchange(url, HttpMethod.POST, new HttpEntity<>(body, h), JsonNode.class);
    }

    private ResponseEntity<JsonNode> getJson(String url, String token, String idemKey) {
        var h = new HttpHeaders();
        if (token != null) h.setBearerAuth(token);
        if (idemKey != null) h.set("Idempotency-Key", idemKey);
        return http.exchange(url, HttpMethod.GET, new HttpEntity<>(h), JsonNode.class);
    }

    private void publishSimpleExam(Actor admin, UUID tenantId, ExamItem ex, UUID eqId, UUID stResId, UUID rmId, UUID consId, LocalDate day) {
        long v = identity.editExamItemDuration(admin, tenantId, ex.id(), 1800, ex.version()).version();
        v = identity.replaceExamResourceRequirements(admin, tenantId, ex.id(), v, 1,
            List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
        v = identity.replaceExamOccupationOffsets(admin, tenantId, ex.id(), v, List.of(
            new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0),
            new OccupationOffset(OccupationResourceKind.STAFF, 0, 0),
            new OccupationOffset(OccupationResourceKind.ROOM, 0, 0),
            new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0))).version();
        v = identity.replaceResourcePolicy(admin, tenantId, ex.id(), v,
            List.of(new ResourceCombination(UUID.randomUUID(), List.of(eqId), List.of(stResId), List.of(rmId))), List.of()).version();
        v = identity.replaceBookingPolicy(admin, tenantId, ex.id(), v, new BookingRules("UTC", day, day,
            0, 86400 * 3650, true, 0, true, 0, false, false, 600, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
        v = identity.replaceExamConsumables(admin, tenantId, ex.id(), v, List.of(new ConsumableNeed(consId, 1))).version();
        identity.publishExamRule(admin, tenantId, ex.id(), v, "Pub 01A");
    }
}
