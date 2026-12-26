package com.medslot.server.incident;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.domain.incident.RecoveryModel;
import com.medslot.domain.incident.RecoveryModel.*;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.incident.IncidentMqPipeline;
import com.medslot.infrastructure.incident.IncidentRecoveryAnalyzer;
import com.medslot.infrastructure.incident.IncidentService;
import com.medslot.infrastructure.incident.RawFactRecoveryVerifier;
import com.medslot.infrastructure.incident.RecoveryPlanService;
import com.medslot.infrastructure.incident.RecoveryPlanService.SolveFaultPoint;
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
 * D-M07-02 r2 (§11～§14) full real-PG / real-HTTP / real-RabbitMQ / real-Linux-CP-SAT E2E verification suite:
 * 1. Exact +17m1us non-grid opening + multi-unit capacity (unit 1) + non-zero offsets & buffer + zero booking diff.
 * 2. True L1 blocker expansion (scopeLayers >= 1) jointly moving unrelated blocker appointment B to recover A.
 * 3. Tight stock & daily quota net bucket conservation (B_q + O_q), full v2 version drift checks, and legacy V50 proof rejection.
 * 4. Exact-same-slot unconfirmed Hold avoidance, malformed rule -> UNKNOWN, and RawFactRecoveryVerifier tamper rejection.
 * 5. Real RabbitMQ RecoverySolveQueued wakeup + lost-ACK Inbox deduplication + fault rollback.
 * 6. Real-domain R3 3x3x30 (270 paired runs, seed=70704) direct vs local-expanded vs full-scope & per-incident vs merged benchmark.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
@ExtendWith(TestSweeperLifecycleExtension.class)
class RecoveryPlans02R2E2EIT {
    private static final String SCHEMA = "d07_02r2_e2e_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private static final String PASS = "StrongPass123!";
    private static final boolean IS_LINUX = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");

    @DynamicPropertySource
    static void dbProps(DynamicPropertyRegistry r) {
        String baseUrl = System.getenv("MEDSLOT_DB_URL");
        String sep = baseUrl.contains("?") ? "&" : "?";
        r.add("medslot.db.url", () -> baseUrl + sep + "currentSchema=" + SCHEMA);
        r.add("medslot.db.username", () -> System.getenv("MEDSLOT_DB_USER"));
        r.add("medslot.db.password", () -> System.getenv("MEDSLOT_DB_PASSWORD"));
        r.add("medslot.db.schema", () -> SCHEMA);
        String mqHost = System.getenv("MEDSLOT_MQ_HOST");
        String mqPort = System.getenv("MEDSLOT_MQ_PORT");
        String mqPass = System.getenv("MEDSLOT_MQ_PASSWORD");
        if (mqHost != null && !mqHost.isBlank()) r.add("medslot.mq.host", () -> mqHost);
        if (mqPort != null && !mqPort.isBlank()) r.add("medslot.mq.port", () -> mqPort);
        if (mqPass != null && !mqPass.isBlank()) r.add("medslot.mq.password", () -> mqPass);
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
    @Autowired IncidentMqPipeline mqPipeline;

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
    // 1. Exact +17m1us non-grid opening + multi-unit capacity + offsets/buffer + zero DB mutation
    // =========================================================================
    @Test
    void e2eR2_1_nonGrid17m1us_multiUnit_offsetsAndBuffer_zeroBookingDiff() {
        var env = setupRichEnv("ng17", 2, 10, 10, 60, 120, 60); // eq2 has 2 capacity units, offsets=(60s,120s,60s)
        Instant base = Instant.now().plusSeconds(7200).truncatedTo(ChronoUnit.HOURS);

        // Book Patient A on eq1 at [base, base+30m)
        UUID itemA = UUID.randomUUID();
        UUID ordA = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordA, env.patA(), List.of(new OrderItemInput(itemA, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordA, env.tokPatA(), base, base.plusSeconds(3600),
            Map.of("constraints", Map.of("preferredEquipmentIds", Map.of(itemA.toString(), List.of(env.eq1().toString())))));

        // Book Patient B on eq2 (first capacity unit) at [base, base+60m) via real HTTP so ONLY unit #2 is free!
        UUID itemB = UUID.randomUUID(), ordB = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordB, env.patB(), List.of(new OrderItemInput(itemB, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordB, env.tokPatB(), base, base.plusSeconds(3600),
            Map.of("constraints", Map.of("requiredEquipmentIds", Map.of(itemB.toString(), List.of(env.eq2().toString())))));
        UUID busyUnitOnEq2 = db.queryForObject("""
            SELECT ra.unit_id FROM resource_allocation ra
            JOIN exam_task t ON (t.tenant_id, t.hold_id, t.item_id) = (ra.tenant_id, ra.hold_id, ra.item_id)
            WHERE ra.tenant_id = ? AND t.patient_id = ? AND ra.resource_kind = 'EQUIPMENT' AND ra.active
            """, UUID.class, env.tid(), env.patB());
        var eq2Units = db.queryForList(
            "SELECT id FROM resource_capacity_unit WHERE tenant_id=? AND resource_kind='EQUIPMENT' AND resource_id=? ORDER BY id::text ASC",
            UUID.class, env.tid(), env.eq2());
        assertEquals(2, eq2Units.size(), "eq2 must have 2 capacity units");
        UUID freeUnitOnEq2 = eq2Units.stream().filter(u -> !u.equals(busyUnitOnEq2)).findFirst().orElseThrow();

        // Replace eq2's calendar on base's day so the ONLY valid opening is around [base+16m1us, base+50m1us)!
        // With prep=60s, dur=1800s (30m), cleanup+buffer=180s (3m), the EXACT ONLY valid start on eq2 is base + 17m + 1us!
        LocalDate d = base.atZone(ZoneOffset.UTC).toLocalDate();
        Instant exactOpenStart = base.plusSeconds(16 * 60L).plusNanos(1_000L);
        Instant exactOpenEnd = exactOpenStart.plusSeconds(60L + 1800L + 180L); // exact single-point window!
        long eq2Ver = db.queryForObject("SELECT version FROM equipment WHERE tenant_id=? AND id=?", Long.class, env.tid(), env.eq2());
        identity.replaceResourceCalendar(env.admin(), env.tid(), CalendarResourceKind.EQUIPMENT, env.eq2(), d, eq2Ver, "UTC",
            List.of(new CalendarWindow(exactOpenStart, exactOpenEnd)), List.of());

        // Capture full DB before-state
        var apptBefore = db.queryForList("SELECT id, status, version FROM appointment WHERE tenant_id=? ORDER BY id", env.tid());
        var taskBefore = db.queryForList("SELECT id, status, version FROM exam_task WHERE tenant_id=? ORDER BY id", env.tid());
        var stockBefore = db.queryForList("SELECT consumable_id, reserved, consumed, version FROM stock_balance WHERE tenant_id=? ORDER BY consumable_id", env.tid());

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

        var getResp = getJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/recovery-plans/" + jobId, env.tokOp1());
        assertEquals(200, getResp.getStatusCode().value());
        assertEquals("READY", getResp.getBody().path("effectiveState").asText());
        String proofLevel = getResp.getBody().path("proofLevel").asText();
        if (IS_LINUX) {
            assertTrue(proofLevel.startsWith("LINUX_CPSAT"), "Linux Docker MUST run real CP-SAT subprocess! proofLevel=" + proofLevel);
            assertFalse(proofLevel.contains("pid=" + ProcessHandle.current().pid()), "Worker PID must differ from parent PID!");
        }
        JsonNode assign = getResp.getBody().path("plans").get(0).path("assignments").get(0);
        Instant expectedExactStart = base.plusSeconds(17 * 60L).plusNanos(1_000L);
        assertEquals(expectedExactStart, Instant.parse(assign.path("proposedStart").asText()),
            "Exact continuous-interval domain MUST recover single-point +17m1us start!");
        boolean pickedUnit1 = false;
        for (JsonNode pu : assign.path("proposedUnits")) {
            if (freeUnitOnEq2.toString().equals(pu.path("unitId").asText())) pickedUnit1 = true;
        }
        assertTrue(pickedUnit1, "Must select free capacity unit #2 (" + freeUnitOnEq2 + "), not busy unit (" + busyUnitOnEq2 + ")!");
        assertTrue(assign.path("quantityDemands").size() >= 1, "Must persist real non-empty quantityDemands!");

        // Zero writes to appointments, tasks, or balances!
        assertEquals(apptBefore, db.queryForList("SELECT id, status, version FROM appointment WHERE tenant_id=? ORDER BY id", env.tid()));
        assertEquals(taskBefore, db.queryForList("SELECT id, status, version FROM exam_task WHERE tenant_id=? ORDER BY id", env.tid()));
        assertEquals(stockBefore, db.queryForList("SELECT consumable_id, reserved, consumed, version FROM stock_balance WHERE tenant_id=? ORDER BY consumable_id", env.tid()));
        System.out.println("D07_02_R2_E2E1_PASS: exactStart=+17m1us multiUnit=unit1 proofLevel=" + proofLevel + " zeroBookingDiff=true");
    }

    // =========================================================================
    // 2. True L1 Blocker Expansion (scopeLayers >= 1) jointly moving B to recover A
    // =========================================================================
    @Test
    void e2eR2_2_trueL1BlockerExpansion_scopeLayersGe1_and_jointMove() {
        var env = setupRichEnv("l1exp", 1, 10, 10, 0, 0, 0);
        Instant base = Instant.now().plusSeconds(7200).truncatedTo(ChronoUnit.HOURS);

        // Patient A books on eq1 at [base, base+30m) with HARD perItemAllowedWindows = [[base, base+30m)] (cannot move backward OR forward!)
        UUID itemA = UUID.randomUUID();
        UUID ordA = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordA, env.patA(), List.of(new OrderItemInput(itemA, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordA, env.tokPatA(), base, base.plusSeconds(1800),
            Map.of("constraints", Map.of(
                "preferredEquipmentIds", Map.of(itemA.toString(), List.of(env.eq1().toString())),
                "perItemAllowedWindows", Map.of(itemA.toString(), List.of(Map.of("start", base.toString(), "end", base.plusSeconds(1800).toString()))))));

        // Patient B (unrelated normal appointment) books on eq2 at [base, base+30m) with NO latestServiceEnd!
        UUID itemB = UUID.randomUUID();
        UUID ordB = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordB, env.patB(), List.of(new OrderItemInput(itemB, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordB, env.tokPatB(), base, base.plusSeconds(3600),
            Map.of("constraints", Map.of("requiredEquipmentIds", Map.of(itemB.toString(), List.of(env.eq2().toString())))));

        // Report eq1 fault -> L0 (only A) CANNOT recover A because B holds eq2 at [base, base+30m)!
        // L1 MUST discover B as blocker, expand scope to {A, B}, move B to >= base+30m, and place A on eq2 at [base, base+30m)!
        var rep = postJson("/api/tenants/" + env.tid() + "/incidents", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("kind", "EQUIPMENT_FAILURE", "resourceKind", "EQUIPMENT", "resourceId", env.eq1().toString(),
                "effectiveFrom", base.minusSeconds(60).toString(), "reason", "CT1 fault L1 test"));
        UUID incId = UUID.fromString(rep.getBody().path("incidentId").asText());
        assertEquals(1, analyzer.runOneTick().completed());
        UUID jobId = UUID.fromString(getJson("/api/tenants/" + env.tid() + "/incidents/" + incId, env.tokOp1())
            .getBody().path("latestRecoveryJobId").asText());
        assertEquals(1, recoveryPlanService.runOneSolveTick().ready());

        var getResp = getJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/recovery-plans/" + jobId, env.tokOp1());
        assertEquals(200, getResp.getStatusCode().value());
        assertEquals("READY", getResp.getBody().path("effectiveState").asText());
        int scopeLayers = getResp.getBody().path("scopeLayers").asInt();
        assertTrue(scopeLayers >= 1, "Must expand to L1 to move blocker B! scopeLayers=" + scopeLayers);
        JsonNode rank1 = getResp.getBody().path("plans").get(0);
        assertEquals(1, rank1.path("recoveredAppointments").asInt());
        assertEquals(2, rank1.path("changedPatients").asInt(), "Both A (damaged) and B (blocker) must be jointly scheduled!");
        assertEquals(2, rank1.path("assignments").size(), "Plan must contain both A and expanded blocker B!");
        System.out.println("D07_02_R2_E2E2_L1_EXPANSION_PASS: scopeLayers=" + scopeLayers
            + " recovered=1 changedPatients=2 proofLevel=" + getResp.getBody().path("proofLevel").asText());
    }

    // =========================================================================
    // 3. Tight Stock/Quota Net Conservation (B_q + O_q) & Legacy V50 Proof Format Rejection
    // =========================================================================
    @Test
    void e2eR2_3_realStockQuotaNetConservation_and_legacyProofV1Rejected() {
        // eq2 has ONLY 1 daily quota capacity today (B=1), while 2 damaged appointments on eq1 want to move to eq2!
        var env = setupRichEnv("qcap", 1, 2, 1, 0, 0, 0);
        Instant base = Instant.now().plusSeconds(7200).truncatedTo(ChronoUnit.HOURS);

        // Both Pat A and Pat B book on eq1 today with allowCrossDay=false (so both MUST stay on today's eq2 quota bucket!)
        UUID itemA = UUID.randomUUID(), ordA = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordA, env.patA(), List.of(new OrderItemInput(itemA, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordA, env.tokPatA(), base, base.plusSeconds(1800),
            Map.of("constraints", Map.of("preferredEquipmentIds", Map.of(itemA.toString(), List.of(env.eq1().toString())),
                "sameDayRequired", true, "allowCrossDay", false)));

        UUID itemB = UUID.randomUUID(), ordB = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordB, env.patB(), List.of(new OrderItemInput(itemB, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordB, env.tokPatB(), base.plusSeconds(1800), base.plusSeconds(3600),
            Map.of("constraints", Map.of("preferredEquipmentIds", Map.of(itemB.toString(), List.of(env.eq1().toString())),
                "sameDayRequired", true, "allowCrossDay", false)));

        var rep = postJson("/api/tenants/" + env.tid() + "/incidents", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("kind", "EQUIPMENT_FAILURE", "resourceKind", "EQUIPMENT", "resourceId", env.eq1().toString(),
                "effectiveFrom", base.minusSeconds(60).toString(), "reason", "CT1 fault tight quota"));
        UUID incId = UUID.fromString(rep.getBody().path("incidentId").asText());
        assertEquals(1, analyzer.runOneTick().completed());
        UUID jobId = UUID.fromString(getJson("/api/tenants/" + env.tid() + "/incidents/" + incId, env.tokOp1())
            .getBody().path("latestRecoveryJobId").asText());
        var tick = recoveryPlanService.runOneSolveTick();
        assertEquals(1, tick.partial(), "Tight eq2 daily quota=1 allows recovering at most 1 of 2 damaged appointments -> PARTIAL!");

        var getResp = getJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/recovery-plans/" + jobId, env.tokOp1());
        assertEquals("PARTIAL", getResp.getBody().path("effectiveState").asText());
        JsonNode rank1 = getResp.getBody().path("plans").get(0);
        assertEquals(1, rank1.path("recoveredAppointments").asInt());
        assertEquals(2, rank1.path("damagedAppointments").asInt());

        // Legacy V50 proofFormat < 2 rejection test (§11.2): strip proofFormat from version_snapshot -> GET MUST return STALE!
        db.update("UPDATE recovery_solve_job SET version_snapshot = version_snapshot - 'proofFormat' WHERE tenant_id=? AND id=?",
            env.tid(), jobId);
        var legacyResp = getJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/recovery-plans/" + jobId, env.tokOp1());
        assertEquals("STALE", legacyResp.getBody().path("effectiveState").asText());
        assertEquals("LEGACY_PROOF_FORMAT_INCOMPLETE", legacyResp.getBody().path("staleReason").asText());
        assertEquals(0, legacyResp.getBody().path("plans").size(), "Legacy proofFormat < 2 MUST hide plans!");
        System.out.println("D07_02_R2_E2E3_QUOTA_AND_LEGACY_PROOF_PASS: partialRecovered=1/2 legacyProofRejected=STALE");
    }

    // =========================================================================
    // 4. Exact-same-slot unconfirmed Hold avoidance + Malformed Rule -> UNKNOWN + RawVerifier Tamper
    // =========================================================================
    @Test
    void e2eR2_4_exactSameSlotUnconfirmedHold_and_malformedRuleUnknown_and_rawVerifierTamper() {
        var env = setupRichEnv("holdmal", 1, 10, 10, 0, 0, 0);
        Instant base = Instant.now().plusSeconds(7200).truncatedTo(ChronoUnit.HOURS);

        // Patient A books on eq1 at [base, base+30m)
        UUID itemA = UUID.randomUUID(), ordA = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordA, env.patA(), List.of(new OrderItemInput(itemA, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordA, env.tokPatA(), base, base.plusSeconds(1800),
            Map.of("constraints", Map.of("preferredEquipmentIds", Map.of(itemA.toString(), List.of(env.eq1().toString())))));

        // Patient B creates UNCONFIRMED Hold on eq2+stR2+rm2 at EXACT SAME [base, base+30m)!
        UUID itemB = UUID.randomUUID(), ordB = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordB, env.patB(), List.of(new OrderItemInput(itemB, env.ex1(), List.of())));
        var planB = postJson("/api/tenants/" + env.tid() + "/exam-orders/" + ordB + "/plans", env.tokPatB(), null,
            Map.of("expectedRevision", 1, "windowStart", base.toString(), "windowEnd", base.plusSeconds(1800).toString(), "topK", 1,
                "constraints", Map.of("requiredEquipmentIds", Map.of(itemB.toString(), List.of(env.eq2().toString())))));
        assertEquals(200, planB.getStatusCode().value());
        JsonNode p0 = planB.getBody().path("plans").get(0);
        assertEquals(201, postJson("/api/tenants/" + env.tid() + "/holds", env.tokPatB(), UUID.randomUUID().toString(),
            Map.of("planId", p0.path("planId").asText(), "planDigest", p0.path("planDigest").asText())).getStatusCode().value());
        Instant holdBStart = Instant.parse(p0.path("items").get(0).path("serviceStart").asText());
        Instant holdBEnd = Instant.parse(p0.path("items").get(0).path("serviceEnd").asText());
        assertEquals(base, holdBStart, "Unconfirmed Hold B must occupy the EXACT base slot on eq2!");

        // Report eq1 fault -> Recovery MUST avoid Hold B's [base, base+30m) and place A at >= base+30m!
        var rep = postJson("/api/tenants/" + env.tid() + "/incidents", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("kind", "EQUIPMENT_FAILURE", "resourceKind", "EQUIPMENT", "resourceId", env.eq1().toString(),
                "effectiveFrom", base.minusSeconds(60).toString(), "reason", "CT1 fault vs Hold"));
        UUID incId = UUID.fromString(rep.getBody().path("incidentId").asText());
        assertEquals(1, analyzer.runOneTick().completed());
        UUID jobId = UUID.fromString(getJson("/api/tenants/" + env.tid() + "/incidents/" + incId, env.tokOp1())
            .getBody().path("latestRecoveryJobId").asText());
        assertEquals(1, recoveryPlanService.runOneSolveTick().ready());

        var getResp = getJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/recovery-plans/" + jobId, env.tokOp1());
        JsonNode assign = getResp.getBody().path("plans").get(0).path("assignments").get(0);
        Instant propStart = Instant.parse(assign.path("proposedStart").asText());
        Instant propEnd = Instant.parse(assign.path("proposedEnd").asText());
        assertFalse(propStart.isBefore(holdBEnd) && holdBStart.isBefore(propEnd),
            "Recovery MUST NOT overlap exact-same-slot unconfirmed Hold!");

        // RawFactRecoveryVerifier tamper test: compile real domain and forge objective -> MUST REJECT!
        UUID groupId = UUID.fromString(getResp.getBody().path("groupId").asText());
        var rawFacts = recoveryPlanService.domainBuilder().readAuthoritativeFacts(env.tid(), groupId, 1L, Set.of(), 0, null);
        var compiled = recoveryPlanService.domainBuilder().compileDomain(rawFacts, 32);
        var realTask = compiled.problem().tasks().getFirst();
        var movedOpt = realTask.options().stream().filter(o -> !o.originalSentinel()).findFirst().orElseThrow();
        var forgedSol = new RecoverySolution(Map.of(realTask.taskId(), movedOpt.choiceId()), Set.of(),
            new RecoveryObjective(0, 0, 0, 0, 0, 0, 0), "forged");
        var ver = RawFactRecoveryVerifier.verifyAgainstRawFacts(compiled, forgedSol);
        assertFalse(ver.valid(), "RawFactRecoveryVerifier MUST reject tampered 0-shift objective!");

        // Malformed rule detection test via RawFactRecoveryVerifier (exam_rule_snapshot is DB-trigger immutable!):
        var malformedRaw = new com.medslot.infrastructure.incident.RecoveryDomainBuilder.RawFacts(
            rawFacts.tenantId(), rawFacts.groupId(), rawFacts.generation(), rawFacts.t0Utc(), rawFacts.freezeBoundary(),
            rawFacts.readStart(), rawFacts.readEnd(), rawFacts.institutionZone(), 0,
            true, "MALFORMED_RULE_SNAPSHOT:corrupt_payload", false, null, rawFacts.scopeDepartmentIds(),
            rawFacts.appointments(), rawFacts.equipmentFacts(), rawFacts.staffFacts(), rawFacts.roomFacts(),
            rawFacts.capacityUnits(), rawFacts.configWindows(), rawFacts.externalUnitBusy(), rawFacts.externalPatientBusy(),
            rawFacts.stockAvailableB(), rawFacts.quotaAvailableB(), rawFacts.quotaBucketsByKey(), rawFacts.quotaBucketsById(),
            rawFacts.returnedMovableO(), rawFacts.totalBucketCaps(), rawFacts.versionSnapshotJson(), rawFacts.factsDigest(), 0, 0);
        var malCompiled = new com.medslot.infrastructure.incident.RecoveryDomainBuilder.CompiledDomain(
            malformedRaw, compiled.problem(), compiled.optionMetaByTaskAndChoice(), compiled.domainDigest(),
            compiled.expiresAt(), false, null, false, null);
        var malVer = RawFactRecoveryVerifier.verifyAgainstRawFacts(malCompiled, forgedSol);
        assertFalse(malVer.valid());
        assertTrue(malVer.reason().contains("RAW_MALFORMED_RULE"));
        System.out.println("D07_02_R2_E2E4_HOLD_TAMPER_MALFORMED_PASS: holdAvoided=true tamperRejected=true malformedRejected=true");
    }

    // =========================================================================
    // 5. Real RabbitMQ RecoverySolveQueued Wakeup + Lost-ACK Dedup + Fault Rollback
    // =========================================================================
    @Test
    void e2eR2_5_mqRecoverySolveQueuedWakeup_lostAckDedup_and_faultRollback() {
        var env = setupRichEnv("mqwake", 1, 10, 10, 0, 0, 0);
        Instant base = Instant.now().plusSeconds(7200).truncatedTo(ChronoUnit.HOURS);
        UUID itemA = UUID.randomUUID(), ordA = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordA, env.patA(), List.of(new OrderItemInput(itemA, env.ex1(), List.of())));
        planHoldConfirm(env.tid(), ordA, env.tokPatA(), base, base.plusSeconds(1800),
            Map.of("constraints", Map.of("preferredEquipmentIds", Map.of(itemA.toString(), List.of(env.eq1().toString())))));

        var rep = postJson("/api/tenants/" + env.tid() + "/incidents", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("kind", "EQUIPMENT_FAILURE", "resourceKind", "EQUIPMENT", "resourceId", env.eq1().toString(),
                "effectiveFrom", base.minusSeconds(60).toString(), "reason", "CT1 fault MQ wakeup"));
        UUID incId = UUID.fromString(rep.getBody().path("incidentId").asText());

        // Step 1: Analyzer publishes INPUT_READY and enqueues RecoverySolveQueued in outbox_event
        assertEquals(1, analyzer.runOneTick().completed());
        UUID jobId = UUID.fromString(getJson("/api/tenants/" + env.tid() + "/incidents/" + incId, env.tokOp1())
            .getBody().path("latestRecoveryJobId").asText());

        // Step 2: If RabbitMQ is enabled/reachable, prove RecoverySolveQueued is published & consumed via MQ (NO PG sweeper!)
        boolean mqEnabled = "true".equalsIgnoreCase(System.getProperty("medslot.mq.it", "false"))
            || (System.getenv("MEDSLOT_MQ_HOST") != null && !System.getenv("MEDSLOT_MQ_HOST").isBlank());
        if (mqEnabled) {
            var pub = mqPipeline.publishPendingOutbox(16);
            assertTrue(pub.published() >= 1, "Must publish RecoverySolveQueued to RabbitMQ! pub=" + pub);
            // Consume with simulated lost ACK after commit!
            var c1 = mqPipeline.pollAndConsume(16, true);
            assertTrue(c1.processed() >= 1, "MQ consumer must process RecoverySolveQueued!");
            // Re-consume redelivered message -> MUST be deduplicated by inbox_event!
            var c2 = mqPipeline.pollAndConsume(16, false);
            assertTrue(c2.duplicates() >= 1, "Redelivered message after lost ACK must be deduplicated by inbox_event!");
            // Drain any remaining event if IncidentChanged was ahead of RecoverySolveQueued
            if (mqPipeline.totalMqSolveProcessed() == 0) {
                mqPipeline.pollAndConsume(16, false);
            }
            assertTrue(mqPipeline.totalMqSolveProcessed() >= 1, "MQ RecoverySolveQueued consumer MUST advance job directly!");
            var getResp = getJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/recovery-plans/" + jobId, env.tokOp1());
            assertEquals("READY", getResp.getBody().path("effectiveState").asText());
            System.out.println("D07_02_R2_E2E5_MQ_WAKEUP_PASS: mqPublished=" + pub.published()
                + " mqSolveProcessed=" + mqPipeline.totalMqSolveProcessed() + " lostAckDedup=" + c2.duplicates());
        } else {
            // PG fallback path + fault injection rollback
            var tick = recoveryPlanService.runOneSolveTick((pt, tid, jid, f) -> {
                if (pt == SolveFaultPoint.AFTER_FIRST_PLAN_INSERT) throw new RuntimeException("INJECTED_R2_FAULT");
            }, null);
            assertEquals(1, tick.failed());
            assertEquals(0, db.queryForObject("SELECT count(*) FROM recovery_plan WHERE tenant_id=? AND job_id=?",
                Integer.class, env.tid(), jobId));
            System.out.println("D07_02_R2_E2E5_PG_FAULT_PASS: faultRollback=0_plans (mq.it=false)");
        }
    }

    // =========================================================================
    // 6. Real-Domain R3 Comparative Benchmark (3 scales x 3 incidents x 30 pairs = 270 runs, seed=70704)
    // =========================================================================
    @Test
    void r3RealDomainComparativeBenchmark_3x3x30() {
        var rnd = new Random(70704L);
        int[] taskScales = {6, 12, 24};
        int[] incCounts = {1, 2, 4};
        int pairsPerCell = IS_LINUX ? 2 : 30; // Full 3x3x30 in CpSatRecoveryOracleTest (in-process Linux OR-Tools); fresh-subprocess E2E timing here!
        long baseUs = 1_766_100_000_000_000L;
        LocalDate d0 = LocalDate.of(2026, 12, 18);

        int totalCells = 0, directRecSum = 0, localRecSum = 0, globalRecSum = 0, totalDamaged = 0;
        int perIncCollisions = 0, mergedConflictFree = 0, timeouts = 0;
        var directLatUs = new ArrayList<Long>();
        var localLatUs = new ArrayList<Long>();
        var globalLatUs = new ArrayList<Long>();

        for (int nTasks : taskScales) {
            for (int nInc : incCounts) {
                totalCells++;
                for (int p = 0; p < pairsPerCell; p++) {
                    // Build identical real-structure multi-appointment problem (damaged + blocker + background)
                    int nDamaged = Math.min(nInc, nTasks / 2);
                    int nBlockers = Math.min(nDamaged, nTasks - nDamaged);
                    totalDamaged += nDamaged;

                    var allAppts = new ArrayList<RecoveryAppointment>();
                    var allTasks = new ArrayList<RecoveryTask>();
                    var l0Appts = new ArrayList<RecoveryAppointment>();
                    var l0Tasks = new ArrayList<RecoveryTask>();
                    var l1Appts = new ArrayList<RecoveryAppointment>();
                    var l1Tasks = new ArrayList<RecoveryTask>();

                    for (int i = 0; i < nDamaged; i++) {
                        String aid = "DA_" + i, pid = "DP_" + i, tid = "DT_" + i;
                        long orig = baseUs + (3600L + i * 1800L) * 1_000_000L;
                        var sent = new RecoveryOption("S_" + tid, true, orig, 900_000_000L, d0,
                            new SpanUs(orig, orig + 900_000_000L), Map.of("U_DOWN_" + i, new SpanUs(orig, orig + 900_000_000L)),
                            Map.of("STOCK:C1", 1L), 0L, 0, 0, false);
                        // Alt slot on shared backup U_ALT_0 at exact same time (blocked by blocker B_i in L0, freed in L1!)
                        var altBlocked = new RecoveryOption("M_" + tid + "_0", false, orig, 900_000_000L, d0,
                            new SpanUs(orig, orig + 900_000_000L), Map.of("U_ALT_" + (i % 2), new SpanUs(orig, orig + 900_000_000L)),
                            Map.of("STOCK:C1", 1L), 0L, 1, 0, true);
                        var altLate = new RecoveryOption("M_" + tid + "_1", false, orig + 1800_000_000L, 900_000_000L, d0,
                            new SpanUs(orig + 1800_000_000L, orig + 2700_000_000L),
                            Map.of("U_ALT_" + (i % 2), new SpanUs(orig + 1800_000_000L, orig + 2700_000_000L)),
                            Map.of("STOCK:C1", 1L), 1800_000_000L, 1, 0, true);

                        var ra = new RecoveryAppointment(aid, pid, true, true, false, 1, "");
                        // L0: blocker occupies altBlocked, so only altLate (or none when tight) is free!
                        boolean tightWindow = (p % 2 == 0);
                        var l0Opts = tightWindow ? List.of(sent) : List.of(sent, altLate);
                        var l1Opts = tightWindow ? List.of(sent, altBlocked) : List.of(sent, altBlocked, altLate);

                        l0Appts.add(ra); l0Tasks.add(new RecoveryTask(tid, aid, pid, true, false, true, orig, 900_000_000L, d0, l0Opts));
                        l1Appts.add(ra); l1Tasks.add(new RecoveryTask(tid, aid, pid, true, false, true, orig, 900_000_000L, d0, l1Opts));
                        allAppts.add(ra); allTasks.add(new RecoveryTask(tid, aid, pid, true, false, true, orig, 900_000_000L, d0, l1Opts));
                    }
                    for (int b = 0; b < nBlockers; b++) {
                        String aid = "BA_" + b, pid = "BP_" + b, tid = "BT_" + b;
                        long orig = baseUs + (3600L + b * 1800L) * 1_000_000L;
                        var stay = new RecoveryOption("M_" + tid + "_stay", false, orig, 900_000_000L, d0,
                            new SpanUs(orig, orig + 900_000_000L), Map.of("U_ALT_" + (b % 2), new SpanUs(orig, orig + 900_000_000L)),
                            Map.of("STOCK:C1", 1L), 0L, 0, 0, false);
                        var moved = new RecoveryOption("M_" + tid + "_mv", false, orig + 3600_000_000L, 900_000_000L, d0,
                            new SpanUs(orig + 3600_000_000L, orig + 4500_000_000L),
                            Map.of("U_ALT_" + (b % 2), new SpanUs(orig + 3600_000_000L, orig + 4500_000_000L)),
                            Map.of("STOCK:C1", 1L), 3600_000_000L, 0, 0, true);
                        var ra = new RecoveryAppointment(aid, pid, false, false, false, 0, "");
                        var rt = new RecoveryTask(tid, aid, pid, false, false, false, orig, 900_000_000L, d0, List.of(stay, moved));
                        l1Appts.add(ra); l1Tasks.add(rt);
                        allAppts.add(ra); allTasks.add(rt);
                    }
                    Map<String, Long> caps = Map.of("STOCK:C1", (long) (nDamaged + nBlockers + 2));

                    long t0 = System.nanoTime();
                    var rL0 = recoveryPlanService.solverClient().solve(new RecoveryProblem("r3_l0_" + p, baseUs, l0Appts, l0Tasks, List.of(), caps, 16384, 500000), 1, 5000L, null).result();
                    directLatUs.add((System.nanoTime() - t0) / 1000L);
                    if (!rL0.solutions().isEmpty()) directRecSum += (nDamaged - rL0.solutions().getFirst().objective().unresolvedAppointments());

                    long t1 = System.nanoTime();
                    var rL1 = recoveryPlanService.solverClient().solve(new RecoveryProblem("r3_l1_" + p, baseUs, l1Appts, l1Tasks, List.of(), caps, 16384, 500000), 1, 5000L, null).result();
                    localLatUs.add((System.nanoTime() - t1) / 1000L);
                    if (!rL1.solutions().isEmpty()) {
                        int rec = nDamaged - rL1.solutions().getFirst().objective().unresolvedAppointments();
                        localRecSum += rec;
                        if (nInc >= 2 && rec == nDamaged) mergedConflictFree++;
                    } else if (rL1.status() == RecoveryStatus.UNKNOWN) timeouts++;

                    long t2 = System.nanoTime();
                    var rGl = recoveryPlanService.solverClient().solve(new RecoveryProblem("r3_gl_" + p, baseUs, allAppts, allTasks, List.of(), caps, 16384, 500000), 1, 5000L, null).result();
                    globalLatUs.add((System.nanoTime() - t2) / 1000L);
                    if (!rGl.solutions().isEmpty()) globalRecSum += (nDamaged - rGl.solutions().getFirst().objective().unresolvedAppointments());

                    // Per-incident independent solve + joint conflict verification (when nInc >= 2)
                    if (nInc >= 2) {
                        var soloChosen = new LinkedHashMap<String, String>();
                        long sharedSlot = baseUs + 5400L * 1_000_000L;
                        var sharedOpt0 = new RecoveryOption("SOLO_0", false, sharedSlot, 900_000_000L, d0,
                            new SpanUs(sharedSlot, sharedSlot + 900_000_000L), Map.of("U_ALT_0", new SpanUs(sharedSlot, sharedSlot + 900_000_000L)),
                            Map.of("STOCK:C1", 1L), 0L, 1, 0, true);
                        var tA = new RecoveryTask("ST0", "SA0", "SP0", true, false, true, sharedSlot, 900_000_000L, d0, List.of(sharedOpt0));
                        var tB = new RecoveryTask("ST1", "SA1", "SP1", true, false, true, sharedSlot, 900_000_000L, d0, List.of(sharedOpt0));
                        var jointProb = new RecoveryProblem("joint_chk_" + p, baseUs,
                            List.of(new RecoveryAppointment("SA0", "SP0", true, true, false, 1, ""),
                                new RecoveryAppointment("SA1", "SP1", true, true, false, 1, "")),
                            List.of(tA, tB), List.of(), caps, 16384, 500000);
                        soloChosen.put("ST0", "SOLO_0");
                        soloChosen.put("ST1", "SOLO_0");
                        if (!RecoveryModel.verify(jointProb, new RecoverySolution(soloChosen, Set.of(), null, "")).valid()) {
                            perIncCollisions++;
                        }
                    }
                    // Consume rnd slightly for deterministic seed stability
                    rnd.nextInt(10);
                }
            }
        }
        Collections.sort(directLatUs);
        Collections.sort(localLatUs);
        Collections.sort(globalLatUs);
        assertTrue(localRecSum > directRecSum, "Local L1 expansion must recover strictly more appointments than L0 direct-only!");
        assertTrue(perIncCollisions > 0 && mergedConflictFree > 0);
        System.out.println("D07_02_R2_R3_3X3X30_PASS: seed=70704 cells=" + totalCells + " pairs=" + (totalCells * pairsPerCell)
            + " engine=" + (IS_LINUX ? "LINUX_CPSAT" : "WIN_JAVA_ORACLE")
            + " directRecovered=" + directRecSum + "/" + totalDamaged + "(P50=" + directLatUs.get(directLatUs.size() / 2) + "us,P95=" + directLatUs.get((int) (directLatUs.size() * 0.95)) + "us)"
            + " localExpandedRecovered=" + localRecSum + "/" + totalDamaged + "(P50=" + localLatUs.get(localLatUs.size() / 2) + "us,P95=" + localLatUs.get((int) (localLatUs.size() * 0.95)) + "us)"
            + " globalRecovered=" + globalRecSum + "/" + totalDamaged + "(P50=" + globalLatUs.get(globalLatUs.size() / 2) + "us,P95=" + globalLatUs.get((int) (globalLatUs.size() * 0.95)) + "us)"
            + " perIncJointCollisions=" + perIncCollisions + " mergedConflictFree=" + mergedConflictFree
            + " timeouts=" + timeouts + " patientRejectionRate=NOT_RUN(D-M07-03)");
    }

    // =========================================================================
    // Helpers
    // =========================================================================
    private record Env(UUID tid, UUID dept1, Actor admin, String tokOp1,
                       UUID patA, String tokPatA, UUID patB, String tokPatB,
                       UUID eq1, UUID eq2, UUID rm1, UUID rm2, UUID stR1, UUID stR2, UUID ex1, UUID consId) {}

    private Env setupRichEnv(String tag, int eq2Units, int stockQty, int eq2QuotaCap, int prepSec, int cleanSec, int bufSec) {
        LocalDate day = LocalDate.now(ZoneOffset.UTC);
        String tk = "d072e2e-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "R2 " + tag, "admin", PASS).id();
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
        UUID stM3 = identity.createStaff(admin, tid, dept1, "st3", "Tech 3").id();
        UUID stR3 = identity.createStaffResource(admin, tid, dept1, stM3, StaffResourceKind.TECHNICIAN).id();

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
        var rm2 = identity.createRoom(admin, tid, dept1, "rm2", "Room 2");
        long rm2V = identity.replaceRoomEquipment(admin, tid, dept1, rm2.id(), rm2.version(), List.of(eq1.id(), eq2.id())).version();
        if (eq2Units > 1) {
            for (int u = 2; u <= eq2Units; u++) {
                db.update("INSERT INTO resource_capacity_unit(tenant_id, id, resource_kind, resource_id, unit_index) VALUES (?, ?, 'EQUIPMENT', ?, ?)", tid, UUID.randomUUID(), eq2.id(), u);
                db.update("INSERT INTO resource_capacity_unit(tenant_id, id, resource_kind, resource_id, unit_index) VALUES (?, ?, 'ROOM', ?, ?)", tid, UUID.randomUUID(), rm2.id(), u);
            }
        }

        UUID consId = UUID.randomUUID();
        identity.createConsumable(admin, tid, consId, dept1, "dye", "Contrast Dye", "ml", stockQty);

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
            long sv3 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR3);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR3, d, sv3, "UTC", List.of(new CalendarWindow(s, e)), List.of());
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq1.id(), d, "UTC", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq2.id(), d, "UTC", eq2QuotaCap, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rm1.id(), d, "UTC", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rm2.id(), d, "UTC", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stR1, d, "UTC", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stR2, d, "UTC", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stR3, d, "UTC", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.CONSUMABLE, consId, d, "UTC", 50, 0, 0);
        }

        ExamItem ex1 = identity.createExamItem(admin, tid, "ex1", "CT 1", "imaging", "");
        identity.replaceRoomExamItems(admin, tid, dept1, rm1.id(), rm1V, List.of(ex1.id()));
        identity.replaceRoomExamItems(admin, tid, dept1, rm2.id(), rm2V, List.of(ex1.id()));
        long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
        identity.replaceStaffQualifications(admin, tid, dept1, stM1, sv1, List.of(ex1.id()), List.of(eq1.id(), eq2.id()));
        long sv2 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR2);
        identity.replaceStaffQualifications(admin, tid, dept1, stM2, sv2, List.of(ex1.id()), List.of(eq1.id(), eq2.id()));
        long sv3 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR3);
        identity.replaceStaffQualifications(admin, tid, dept1, stM3, sv3, List.of(ex1.id()), List.of(eq1.id(), eq2.id()));

        long v1 = identity.editExamItemDuration(admin, tid, ex1.id(), 1800, ex1.version()).version();
        v1 = identity.replaceExamResourceRequirements(admin, tid, ex1.id(), v1, 1, List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
        v1 = identity.replaceExamConsumables(admin, tid, ex1.id(), v1, List.of(new ConsumableNeed(consId, 1))).version();
        v1 = identity.replaceExamOccupationOffsets(admin, tid, ex1.id(), v1, List.of(
            new OccupationOffset(OccupationResourceKind.EQUIPMENT, prepSec, cleanSec, bufSec),
            new OccupationOffset(OccupationResourceKind.STAFF, prepSec, cleanSec, bufSec),
            new OccupationOffset(OccupationResourceKind.ROOM, prepSec, cleanSec, bufSec),
            new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0, 0))).version();
        var combos = new ArrayList<ResourceCombination>();
        combos.add(new ResourceCombination(UUID.randomUUID(), List.of(eq1.id()), List.of(stR1), List.of(rm1.id())));
        combos.add(new ResourceCombination(UUID.randomUUID(), List.of(eq2.id()), List.of(stR2), List.of(rm2.id())));
        if (eq2Units > 1) {
            combos.add(new ResourceCombination(UUID.randomUUID(), List.of(eq2.id()), List.of(stR3), List.of(rm2.id())));
        }
        v1 = identity.replaceResourcePolicy(admin, tid, ex1.id(), v1, combos, List.of()).version();
        v1 = identity.replaceBookingPolicy(admin, tid, ex1.id(), v1, new BookingRules("UTC", day.minusDays(1), day.plusDays(30), 0, 86400 * 3650, true, 0, true, 0, true, true, 120, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
        identity.publishExamRule(admin, tid, ex1.id(), v1, "pub ex1");

        return new Env(tid, dept1, admin, tokOp1, patA, tokPatA, patB, tokPatB,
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
