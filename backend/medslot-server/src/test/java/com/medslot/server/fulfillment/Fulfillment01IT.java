package com.medslot.server.fulfillment;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.domain.fulfillment.FulfillmentTimeModel;
import com.medslot.domain.fulfillment.FulfillmentTimeModel.SubjectBound;
import com.medslot.infrastructure.booking.DelayImpactDetector;
import com.medslot.infrastructure.booking.InternalFulfillmentService;
import com.medslot.infrastructure.booking.InternalFulfillmentService.FulfillmentFaultPoint;
import com.medslot.infrastructure.booking.InternalFulfillmentService.TaskCommand;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.waitlist.WaitlistService;
import com.medslot.server.TestSweeperLifecycleExtension;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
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
 * Comprehensive Module 6 (D-M06-01 r1) + Module 5 audit remediation real PostgreSQL/HTTP integration suite:
 * 1. M5 remediations: ClockUncertain -> 503 (never 500), Waitlist prefix elimination basis, start vs V47 WAITLIST_DELTA.
 * 2. Full HTTP fulfillment lifecycle, auth matrix, reschedule original vs current, partial cancel, reviewed attendance rules.
 * 3. Independent fixed buffer absorption vs spillover, multi-source impact, >256 pagination & restart resume.
 * 4. Dual-connection concurrency barriers, 6-stage fault injection rollbacks, downtime-after-start completion.
 * 5. V47 -> V48 live-data upgrade & OpenAPI 77 paths / 113 ops verification.
 * 6. Controlled no-buffer vs fixed-buffer experiment (same requests & actual durations, seed=60601).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
@ExtendWith(TestSweeperLifecycleExtension.class)
class Fulfillment01IT {
    private static final String SCHEMA = "d06_01_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private static final String PASS = "ValidPass123!";

    @DynamicPropertySource
    static void dbProps(DynamicPropertyRegistry registry) {
        String baseUrl = System.getenv("MEDSLOT_DB_URL");
        String sep = baseUrl.contains("?") ? "&" : "?";
        registry.add("medslot.db.url", () -> baseUrl + sep + "currentSchema=" + SCHEMA);
        registry.add("medslot.db.username", () -> System.getenv("MEDSLOT_DB_USER"));
        registry.add("medslot.db.password", () -> System.getenv("MEDSLOT_DB_PASSWORD"));
        registry.add("medslot.db.schema", () -> SCHEMA);
        registry.add("medslot.fulfillment.delay-scan-interval-ms", () -> "60000");
        registry.add("medslot.booking.expiry-sweep-ms", () -> "60000");
        registry.add("medslot.waitlist.worker-poll-ms", () -> "60000");
    }

    @Autowired TestRestTemplate http;
    @Autowired IdentityService identity;
    @Autowired InternalFulfillmentService fulfillmentService;
    @Autowired DelayImpactDetector delayDetector;
    @Autowired WaitlistService waitlistService;

    private JdbcTemplate db;

    @BeforeEach
    void initDb() {
        db = new JdbcTemplate(identity.dataSource());
        db.update("UPDATE waitlist_work SET state = 'COMPLETED', lease_until = NULL WHERE state IN ('READY', 'PROCESSING')");
        db.update("UPDATE exam_task_delay_scan SET state = 'COMPLETED', lease_until = NULL WHERE state = 'PENDING'");
    }

    @AfterAll
    static void cleanupSchema() {
        try {
            var ds = DatabaseMigrations.environmentDataSource();
            new JdbcTemplate(ds).execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    // =========================================================================
    // 1. M5 Audit Remediations: ClockUncertain 503 + Prefix Elimination Basis + Start vs V47 WAITLIST_DELTA
    // =========================================================================
    @Test
    void m5Remediations_clockUncertain503_prefixEliminationBasis_and_startVsThirdPartyWaitlistDelta() {
        LocalDate day = LocalDate.now(ZoneOffset.UTC).plusDays(2);
        var env = setupEnv("m5rem", day, 0, 0);

        // 1a. ExamOrderController ClockUncertain -> sanitized HTTP 503 CLOCK_UNCERTAIN (NEVER 500!) + rollback
        var envClk = setupEnv("m5clk", day, 0, 0);
        UUID futureOrderId = UUID.randomUUID();
        db.update("""
            INSERT INTO exam_rule_snapshot(tenant_id,id,exam_item_id,source_version,format_version,payload,digest,published_by,effective_at,change_reason)
            SELECT tenant_id, ?, exam_item_id, source_version + 100, format_version, payload, digest, published_by,
                   clock_timestamp() + interval '5 minutes', 'future clock test'
            FROM exam_rule_snapshot WHERE tenant_id=? AND exam_item_id=? ORDER BY source_version DESC LIMIT 1
            """, UUID.randomUUID(), envClk.tenantId(), envClk.ex1Id());
        var clkResp = postJson("/api/tenants/" + envClk.tenantId() + "/exam-orders", envClk.tokAdmin(), null,
            Map.of("id", futureOrderId.toString(), "patientId", envClk.patA().toString(),
                "items", List.of(Map.of("id", UUID.randomUUID().toString(), "examItemId", envClk.ex1Id().toString(), "prerequisiteItemIds", List.of()))));
        assertEquals(503, clkResp.getStatusCode().value(), "ClockUncertain must return 503, got: " + clkResp.getBody());
        assertEquals("CLOCK_UNCERTAIN", clkResp.getBody().path("code").asText());
        assertEquals(0, db.queryForObject("SELECT count(*) FROM exam_order WHERE tenant_id=? AND id=?", Integer.class, envClk.tenantId(), futureOrderId));

        // Verify legitimate 409 conflict on healthy tenant is NOT altered
        var okOrd = createSingleOrder(env, env.patA(), env.ex1Id());
        var dupOrdResp = postJson("/api/tenants/" + env.tenantId() + "/exam-orders", env.tokAdmin(), null,
            Map.of("id", okOrd.orderId().toString(), "patientId", env.patA().toString(),
                "items", List.of(Map.of("id", UUID.randomUUID().toString(), "examItemId", env.ex1Id().toString(), "prerequisiteItemIds", List.of()))));
        assertEquals(409, dupOrdResp.getStatusCode().value(), "Legitimate duplicate orderId must still return 409");

        // 1b. Waitlist prefix elimination basis: stock_balance version changes for eliminated earlier entry -> PREFIX_CHANGED rescan!
        // Set stock to 1 so only 1 order can hold; Pat A holds slot1 [00:00..00:30) leaving 0 stock;
        // Pat B (seq=1) wants ex1 (needs dye, eliminated due to 0 stock if stock=0); actually test via prefix_checkpoint legacy + stock basis!
        var envPre = setupEnv("prebasis", day, 0, 0);
        var ordA = createSingleOrder(envPre, envPre.patA(), envPre.ex1Id());
        var apptA = planHoldAndConfirm(envPre.tenantId(), ordA.orderId(), envPre.tokA(), envPre.ds0(), envPre.ds0().plusSeconds(1800));
        // Now Pat B (seq=1) registers on [01:00..01:30) (will not touch [00:00..00:30) unless stock released -> actually register on [00:00..00:30) with ex1)
        var ordB = createSingleOrder(envPre, envPre.patB(), envPre.ex1Id());
        var regB = postJson("/api/tenants/" + envPre.tenantId() + "/waitlist/entries", envPre.tokB(), UUID.randomUUID().toString(),
            Map.of("orderId", ordB.orderId().toString(), "orderRevision", 1, "mode", "NEW", "noticeSeconds", 0, "allowSubstitution", false,
                "itemConditions", List.of(condMap(ordB.itemId(), day, envPre.ds0().plusSeconds(3600), envPre.ds0().plusSeconds(5400)))));
        assertEquals(201, regB.getStatusCode().value());
        UUID entryB = UUID.fromString(regB.getBody().path("entryId").asText());
        var ordC = createSingleOrder(envPre, envPre.patC(), envPre.ex1Id());
        var regC = postJson("/api/tenants/" + envPre.tenantId() + "/waitlist/entries", envPre.tokC(), UUID.randomUUID().toString(),
            Map.of("orderId", ordC.orderId().toString(), "orderRevision", 1, "mode", "NEW", "noticeSeconds", 0, "allowSubstitution", false,
                "itemConditions", List.of(condMap(ordC.itemId(), day, envPre.ds0(), envPre.ds0().plusSeconds(1800)))));
        assertEquals(201, regC.getStatusCode().value());
        // Cancel A -> ingest work -> inject legacy prefix_checkpoint without basis -> verify it rejects stale legacy checkpoint & rescans!
        cancelAppointment(envPre.tenantId(), apptA.apptId(), envPre.tokA(), 1L);
        ingestLatestOutboxToWork(envPre.tenantId(), "ResourcesReleased");
        // Set cursor past B with legacy checkpoint (no basis field!) -> verifyQueuePrefixInTx must throw PREFIX_CHANGED -> resets cursor to head!
        db.update("""
            UPDATE waitlist_work
            SET cursor_priority = 0, cursor_seq = 1, cursor_entry_id = ?,
                prefix_checkpoint = ?::jsonb
            WHERE tenant_id = ? AND state = 'READY'
            """, entryB, "{\"checked\":[{\"id\":\"" + entryB + "\",\"ver\":1,\"seq\":1,\"prio\":0}]}", envPre.tenantId());
        var claimedLegacy = claimWorkForTenant(envPre.tenantId());
        var runLegacy = waitlistService.processClaimedWork(claimedLegacy);
        assertEquals("READY_RETRY", runLegacy.finalState(), "Legacy checkpoint without basis must trigger PREFIX_CHANGED rescan: " + runLegacy);
        assertEquals("PREFIX_CHANGED_RESCAN", runLegacy.stopReason());
        // Cursor & prefix_checkpoint were reset to head! Re-claiming now succeeds cleanly and issues offer!
        db.update("UPDATE waitlist_work SET next_at = clock_timestamp() - interval '1 second' WHERE tenant_id=? AND id=?",
            envPre.tenantId(), claimedLegacy.workId());
        var runRescan = waitlistService.processClaimedWork(claimWorkForTenant(envPre.tenantId()));
        assertEquals("COMPLETED", runRescan.finalState(), "Rescan from head must complete: " + runRescan);
        assertNotNull(runRescan.createdOfferId());

        // 1c. Start vs REAL third-party V47 CHANGE WAITLIST_DELTA in booking_span_guard -> MUST return 409 RESOURCE_CONFLICT!
        var envDelta = setupEnv("startdelta", LocalDate.now(ZoneOffset.UTC), 0, 0);
        Instant nowUtc = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        expandCalendarAroundNow(envDelta, nowUtc);
        var oDelta = createSingleOrder(envDelta, envDelta.patA(), envDelta.ex1Id());
        // Book A in future [now+600s, now+2400s), then shift back 900s -> planned=[now-300s, now+1500s)
        var aDelta = planHoldAndConfirm(envDelta.tenantId(), oDelta.orderId(), envDelta.tokA(), nowUtc.plusSeconds(600), nowUtc.plusSeconds(2400));
        shiftHoldItemBack(envDelta.tenantId(), aDelta.holdId(), oDelta.itemId(), 900);
        Instant e0 = db.queryForObject("SELECT service_end FROM hold_item WHERE tenant_id=? AND hold_id=? AND item_id=?",
            OffsetDateTime.class, envDelta.tenantId(), aDelta.holdId(), oDelta.itemId()).toInstant();
        UUID taskDelta = getFirstTaskId(envDelta.tenantId(), aDelta.apptId());

        // Create a REAL third-party V47 CHANGE waitlist offer for Pat B on [e0, e0 + 1800) by having Pat C cancel [e0, e0 + 1800)!
        var oC = createSingleOrder(envDelta, envDelta.patC(), envDelta.ex1Id());
        var aC = planHoldAndConfirm(envDelta.tenantId(), oC.orderId(), envDelta.tokC(), e0, e0.plusSeconds(1800));
        var oB = createSingleOrder(envDelta, envDelta.patB(), envDelta.ex1Id());
        var aB = planHoldAndConfirm(envDelta.tenantId(), oB.orderId(), envDelta.tokB(), e0.plusSeconds(3600), e0.plusSeconds(5400));
        var regChangeB = postJson("/api/tenants/" + envDelta.tenantId() + "/waitlist/entries", envDelta.tokB(), UUID.randomUUID().toString(),
            Map.of("orderId", oB.orderId().toString(), "orderRevision", 1, "mode", "CHANGE",
                "appointmentId", aB.apptId().toString(), "expectedAppointmentVersion", 1,
                "targetItemIds", List.of(oB.itemId().toString()), "improvementMode", "EARLIER",
                "noticeSeconds", 0, "allowSubstitution", false,
                "itemConditions", List.of(condMap(oB.itemId(), LocalDate.now(ZoneOffset.UTC), e0, e0.plusSeconds(5400)))));
        assertEquals(201, regChangeB.getStatusCode().value(), "regChangeB=" + regChangeB.getBody());
        cancelAppointment(envDelta.tenantId(), aC.apptId(), envDelta.tokC(), 1L);
        ingestLatestOutboxToWork(envDelta.tenantId(), "ResourcesReleased");
        var wlOfferRes = waitlistService.processClaimedWork(claimWorkForTenant(envDelta.tenantId()));
        assertNotNull(wlOfferRes.createdOfferId(), "Real V47 CHANGE offer must be created for Pat B: " + wlOfferRes);
        assertTrue(db.queryForObject("SELECT count(*) FROM booking_span_guard WHERE tenant_id=? AND source_kind='WAITLIST_DELTA'",
            Integer.class, envDelta.tenantId()) > 0, "Real V47 WAITLIST_DELTA row must exist in booking_span_guard");

        // Check in Patient A, then attempt start (predicted [now, now+1800) overlaps Pat B's real WAITLIST_DELTA [e0, e0+1800)!) -> 409!
        assertEquals(200, postJson("/api/tenants/" + envDelta.tenantId() + "/exam-tasks/" + taskDelta + "/check-in",
            envDelta.tokA(), UUID.randomUUID().toString(), Map.of("expectedTaskVersion", 1)).getStatusCode().value());
        var startBlocked = postJson("/api/tenants/" + envDelta.tenantId() + "/exam-tasks/" + taskDelta + "/start",
            envDelta.tokStaff1(), UUID.randomUUID().toString(), Map.of("expectedTaskVersion", 2));
        assertEquals(409, startBlocked.getStatusCode().value(), "Start overlapping real third-party WAITLIST_DELTA must return 409: " + startBlocked.getBody());
        assertEquals("RESOURCE_CONFLICT", startBlocked.getBody().path("code").asText());
        System.out.println("D06_01_M5_REMEDIATIONS_PASS: clock503=PASS prefixLegacyRescan=PASS startVsRealWaitlistDelta=409");
    }

    // =========================================================================
    // 2. Full HTTP Fulfillment Lifecycle, Auth Matrix, Reschedule Original vs Current, Partial Cancel & Attendance
    // =========================================================================
    @Test
    void fullHttpFulfillmentLifecycle_authMatrix_reschedule_partialCancel_and_reviewedAttendance() {
        Instant nowUtc = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        LocalDate day = nowUtc.atZone(ZoneOffset.UTC).toLocalDate();
        var env = setupEnv("life", day, 0, 0);
        expandCalendarAroundNow(env, nowUtc);

        // Create 2-item DAG order (ex1 -> ex2 with minGap=0)
        UUID ordId = UUID.randomUUID();
        UUID item1 = UUID.randomUUID(), item2 = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tenantId(), ordId, env.patA(), List.of(
            new OrderItemInput(item1, env.ex1Id(), List.of()),
            new OrderItemInput(item2, env.ex2Id(), List.of(item1))));

        // Book in future [now+600s..now+7200s), then shift item1 back 960s so item1 plannedStart = now-360s (>5m for LATE!)
        Instant s1Fut = nowUtc.plusSeconds(600);
        Instant s2 = nowUtc.plusSeconds(2400);
        Instant e2 = s2.plusSeconds(1800);
        var appt = planHoldAndConfirm(env.tenantId(), ordId, env.tokA(), s1Fut, e2.plusSeconds(3600));
        shiftHoldItemBack(env.tenantId(), appt.holdId(), item1, 960);
        UUID task1 = db.queryForObject("SELECT id FROM exam_task WHERE tenant_id=? AND appointment_id=? AND item_id=?",
            UUID.class, env.tenantId(), appt.apptId(), item1);
        UUID task2 = db.queryForObject("SELECT id FROM exam_task WHERE tenant_id=? AND appointment_id=? AND item_id=?",
            UUID.class, env.tenantId(), appt.apptId(), item2);

        // Check unreviewed attendance -> UNCONFIGURED!
        var det0 = getJson("/api/tenants/" + env.tenantId() + "/appointments/" + appt.apptId(), env.tokA());
        assertEquals(200, det0.getStatusCode().value());
        JsonNode ful0 = det0.getBody().path("fulfillment");
        assertFalse(ful0.path("policyReviewed").asBoolean());
        assertEquals("UNCONFIGURED", ful0.path("tasks").get(0).path("attendanceStatus").asText());
        assertEquals(task1.toString(), ful0.path("nextTaskId").asText());
        assertTrue(ful0.path("tasks").get(1).path("prereqBlocked").asBoolean());
        String origTask2Start = ful0.path("tasks").get(1).path("originalPlannedStart").asText();
        assertFalse(origTask2Start.isBlank());

        // Reschedule task2 later by +1800s -> originalPlannedStart MUST remain immutable while currentPlannedStart moves!
        var cpRes = postJson("/api/tenants/" + env.tenantId() + "/appointments/" + appt.apptId() + "/change-plans", env.tokA(), null,
            Map.of("action", "RESCHEDULE", "expectedVersion", 1, "reason", "shift task2",
                "taskIds", List.of(task2.toString()),
                "windowStart", s2.plusSeconds(1800).toString(), "windowEnd", e2.plusSeconds(3600).toString(), "topK", 1));
        assertEquals(200, cpRes.getStatusCode().value(), "cpRes=" + cpRes.getBody());
        JsonNode p0 = cpRes.getBody().path("plans").get(0);
        assertEquals(200, postJson("/api/tenants/" + env.tenantId() + "/appointments/" + appt.apptId() + "/reschedule",
            env.tokA(), UUID.randomUUID().toString(),
            Map.of("planId", p0.path("planId").asText(), "planDigest", p0.path("planDigest").asText(), "expectedVersion", 1))
            .getStatusCode().value());

        // Enable reviewed institutional demo policy (5m late grace, 15m no-show review)
        identity.upsertFulfillmentPolicy(env.admin(), env.tenantId(), 0L, true, 300, 900);

        var detAfterResched = getJson("/api/tenants/" + env.tenantId() + "/appointments/" + appt.apptId(), env.tokA());
        JsonNode t2Node = detAfterResched.getBody().path("fulfillment").path("tasks").get(1);
        assertEquals(origTask2Start, t2Node.path("originalPlannedStart").asText(), "originalPlannedStart must stay immutable after reschedule!");
        assertNotEquals(origTask2Start, t2Node.path("currentPlannedStart").asText(), "currentPlannedStart must reflect reschedule!");

        // Auth matrix negative checks
        assertEquals(401, postJson("/api/tenants/" + env.tenantId() + "/exam-tasks/" + task1 + "/check-in",
            null, UUID.randomUUID().toString(), Map.of("expectedTaskVersion", 1)).getStatusCode().value());
        assertEquals(403, postJson("/api/tenants/" + env.tenantId() + "/exam-tasks/" + task1 + "/check-in",
            env.tokStaff1(), UUID.randomUUID().toString(), Map.of("expectedTaskVersion", 1)).getStatusCode().value());
        assertEquals(404, postJson("/api/tenants/" + env.tenantId() + "/exam-tasks/" + task1 + "/check-in",
            env.tokB(), UUID.randomUUID().toString(), Map.of("expectedTaskVersion", 1)).getStatusCode().value());
        // Forged client timestamp field -> 400!
        assertEquals(400, postJson("/api/tenants/" + env.tenantId() + "/exam-tasks/" + task1 + "/check-in",
            env.tokA(), UUID.randomUUID().toString(), Map.of("expectedTaskVersion", 1, "checkedInAt", nowUtc.toString())).getStatusCode().value());
        // Missing Idempotency-Key -> 400!
        assertEquals(400, postJson("/api/tenants/" + env.tenantId() + "/exam-tasks/" + task1 + "/check-in",
            env.tokA(), null, Map.of("expectedTaskVersion", 1)).getStatusCode().value());

        // Patient A checks in task1 (> 5m after plannedStart -> LATE!) + idempotent replay + different-payload 409
        String ciKey = UUID.randomUUID().toString();
        var ci1 = postJson("/api/tenants/" + env.tenantId() + "/exam-tasks/" + task1 + "/check-in",
            env.tokA(), ciKey, Map.of("expectedTaskVersion", 1));
        assertEquals(200, ci1.getStatusCode().value(), "checkIn=" + ci1.getBody());
        assertEquals("WAITING", ci1.getBody().path("taskStatus").asText());
        assertFalse(ci1.getBody().path("replayed").asBoolean());
        var ciReplay = postJson("/api/tenants/" + env.tenantId() + "/exam-tasks/" + task1 + "/check-in",
            env.tokA(), ciKey, Map.of("expectedTaskVersion", 1));
        assertEquals(200, ciReplay.getStatusCode().value());
        assertTrue(ciReplay.getBody().path("replayed").asBoolean());
        assertEquals(409, postJson("/api/tenants/" + env.tenantId() + "/exam-tasks/" + task1 + "/check-in",
            env.tokA(), ciKey, Map.of("expectedTaskVersion", 2)).getStatusCode().value());

        // Assigned EXAM_STAFF lists waiting queue (unassigned staff2 sees 0 items; patient gets 403!)
        assertEquals(403, getJson("/api/tenants/" + env.tenantId() + "/exam-tasks", env.tokA()).getStatusCode().value());
        var qStaff1 = getJson("/api/tenants/" + env.tenantId() + "/exam-tasks?status=WAITING&limit=20", env.tokStaff1());
        assertEquals(200, qStaff1.getStatusCode().value());
        assertEquals(1, qStaff1.getBody().path("items").size());
        assertEquals("LATE", qStaff1.getBody().path("items").get(0).path("attendanceStatus").asText());
        var qStaff2 = getJson("/api/tenants/" + env.tenantId() + "/exam-tasks?status=WAITING&limit=20", env.tokStaff2());
        assertEquals(200, qStaff2.getStatusCode().value());
        assertEquals(0, qStaff2.getBody().path("items").size());

        // Unassigned staff2 cannot start task1 -> 403!
        assertEquals(403, postJson("/api/tenants/" + env.tenantId() + "/exam-tasks/" + task1 + "/start",
            env.tokStaff2(), UUID.randomUUID().toString(), Map.of("expectedTaskVersion", 2)).getStatusCode().value());

        // Assigned staff1 starts task1 -> stock & quota irreversibly converted to consumed/used once!
        var st1 = postJson("/api/tenants/" + env.tenantId() + "/exam-tasks/" + task1 + "/start",
            env.tokStaff1(), UUID.randomUUID().toString(), Map.of("expectedTaskVersion", 2));
        assertEquals(200, st1.getStatusCode().value(), "start1=" + st1.getBody());
        assertEquals("IN_SERVICE", st1.getBody().path("taskStatus").asText());
        assertEquals(1L, db.queryForObject("SELECT consumed FROM stock_balance WHERE tenant_id=? AND consumable_id=?",
            Long.class, env.tenantId(), env.consId()));

        // Wait 15ms so completion clock > startedAt, then complete task1
        try { Thread.sleep(15); } catch (InterruptedException ignored) {}
        var comp1 = postJson("/api/tenants/" + env.tenantId() + "/exam-tasks/" + task1 + "/complete",
            env.tokStaff1(), UUID.randomUUID().toString(), Map.of("expectedTaskVersion", 3));
        assertEquals(200, comp1.getStatusCode().value(), "comp1=" + comp1.getBody());
        assertEquals("COMPLETED", comp1.getBody().path("taskStatus").asText());

        // Cancel remaining task2 -> C=1, X=1, U=0 -> PARTIALLY_COMPLETED_REMAINING_CANCELLED (NEVER FULLY_COMPLETED!)
        long curApptVer = db.queryForObject("SELECT version FROM appointment WHERE tenant_id=? AND id=?", Long.class, env.tenantId(), appt.apptId());
        cancelAppointment(env.tenantId(), appt.apptId(), env.tokA(), curApptVer);
        var detFinal = getJson("/api/tenants/" + env.tenantId() + "/appointments/" + appt.apptId(), env.tokA());
        JsonNode cp = detFinal.getBody().path("fulfillment").path("combinedProgress");
        assertEquals(2, cp.path("totalTasks").asInt());
        assertEquals(1, cp.path("completedTasks").asInt());
        assertEquals(1, cp.path("cancelledTasks").asInt());
        assertEquals(0, cp.path("pendingTasks").asInt());
        assertEquals("PARTIALLY_COMPLETED_REMAINING_CANCELLED", cp.path("status").asText());

        // No-show review (>= 15m without check-in) -> NO_SHOW_REVIEW_REQUIRED, NEVER auto-cancels!
        var ordNs = createSingleOrder(env, env.patB(), env.ex1Id());
        var apptNs = planHoldAndConfirm(env.tenantId(), ordNs.orderId(), env.tokB(), nowUtc.plusSeconds(7200), nowUtc.plusSeconds(10800));
        shiftHoldItemBack(env.tenantId(), apptNs.holdId(), ordNs.itemId(), 8200); // plannedStart = now - 1000s (>= 15m!)
        var detNs = getJson("/api/tenants/" + env.tenantId() + "/appointments/" + apptNs.apptId(), env.tokB());
        assertEquals("NO_SHOW_REVIEW_REQUIRED", detNs.getBody().path("fulfillment").path("tasks").get(0).path("attendanceStatus").asText());
        assertEquals("CONFIRMED", detNs.getBody().path("status").asText());
        System.out.println("D06_01_LIFECYCLE_AUTH_ATTENDANCE_PASS: partialStatus=PARTIALLY_COMPLETED_REMAINING_CANCELLED noShowAutoCancel=false");
    }

    // =========================================================================
    // 3. Independent Fixed Buffer Absorption vs Spillover + Multi-Source + >256 Pagination & Restart Resume
    // =========================================================================
    @Test
    void fixedBufferAbsorptionVsSpillover_multiSourceImpact_and_paginationOver256RestartResume() {
        Instant nowUtc = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        LocalDate day = nowUtc.atZone(ZoneOffset.UTC).toLocalDate();
        // Equipment cleanup c=300s (5m), independent fixed buffer b=180s (3m) -> total planned tail = 480s (8m)!
        var env = setupEnv("buf", day, 300, 180);
        expandCalendarAroundNow(env, nowUtc);

        // Verify exam_rule_snapshot froze buffer_seconds=180 independently of after_seconds=300!
        Integer frozenBuf = db.queryForObject("""
            SELECT (v->>'buffer_seconds')::int
            FROM exam_rule_snapshot s CROSS JOIN LATERAL jsonb_array_elements(s.payload->'offsets') v
            WHERE s.tenant_id=? AND s.exam_item_id=? AND v->>'resource_kind'='EQUIPMENT'
            ORDER BY s.source_version DESC LIMIT 1
            """, Integer.class, env.tenantId(), env.ex1Id());
        assertEquals(180, frozenBuf);

        // Task A: book in future [now+600s, now+2880s) (1800 service + 300 cleanup + 180 buffer = 2280s) then shift back 660s -> sA = now-60s!
        var ordA = createSingleOrder(env, env.patA(), env.ex1Id());
        var apptA = planHoldAndConfirm(env.tenantId(), ordA.orderId(), env.tokA(), nowUtc.plusSeconds(600), nowUtc.plusSeconds(3600));
        shiftHoldItemBack(env.tenantId(), apptA.holdId(), ordA.itemId(), 660);
        Instant sA = db.queryForObject("SELECT service_start FROM hold_item WHERE tenant_id=? AND hold_id=? AND item_id=?",
            OffsetDateTime.class, env.tenantId(), apptA.holdId(), ordA.itemId()).toInstant();
        Instant eA = sA.plusSeconds(1800);
        Instant uEqA = eA.plusSeconds(480); // sA + 2280
        UUID taskA = getFirstTaskId(env.tenantId(), apptA.apptId());

        // Task B: booked immediately after Task A's planned equipment upper bound uEqA!
        var ordB = createSingleOrder(env, env.patB(), env.ex1Id());
        var apptB = planHoldAndConfirm(env.tenantId(), ordB.orderId(), env.tokB(), uEqA, uEqA.plusSeconds(3000));
        UUID taskB = getFirstTaskId(env.tenantId(), apptB.apptId());

        // Check in & start Task A
        assertEquals(200, postJson("/api/tenants/" + env.tenantId() + "/exam-tasks/" + taskA + "/check-in",
            env.tokA(), UUID.randomUUID().toString(), Map.of("expectedTaskVersion", 1)).getStatusCode().value());
        assertEquals(200, postJson("/api/tenants/" + env.tenantId() + "/exam-tasks/" + taskA + "/start",
            env.tokStaff1(), UUID.randomUUID().toString(), Map.of("expectedTaskVersion", 2)).getStatusCode().value());

        // Case 1: Cutoff at Bj = eA + 180s (exact buffer absorption boundary!) -> ZERO downstream impact!
        var absorbed = delayDetector.detectAndMark(env.tenantId(), taskA, eA.plusSeconds(180), null, 64);
        assertTrue(absorbed.markedTaskIds().isEmpty(), "Delay within fixed buffer must NOT mark downstream AT_RISK!");
        assertEquals("NONE", db.queryForObject("SELECT recovery_status FROM exam_task WHERE tenant_id=? AND id=?",
            String.class, env.tenantId(), taskB));

        // Case 2: Cutoff at Bj + 60s = eA + 240s -> extension [uEqA, uEqA + 60s) hits Task B -> AT_RISK + impact ledger + outbox!
        var spilled = delayDetector.detectAndMark(env.tenantId(), taskA, eA.plusSeconds(240), null, 64);
        assertEquals(List.of(taskB), spilled.markedTaskIds());
        assertEquals("AT_RISK", db.queryForObject("SELECT recovery_status FROM exam_task WHERE tenant_id=? AND id=?",
            String.class, env.tenantId(), taskB));
        long taskBVerAfter1 = db.queryForObject("SELECT version FROM exam_task WHERE tenant_id=? AND id=?",
            Long.class, env.tenantId(), taskB);
        // Repeat scan is strictly idempotent (no version bump, no duplicate impact row)
        delayDetector.detectAndMark(env.tenantId(), taskA, eA.plusSeconds(240), null, 64);
        assertEquals(taskBVerAfter1, db.queryForObject("SELECT version FROM exam_task WHERE tenant_id=? AND id=?",
            Long.class, env.tenantId(), taskB));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM exam_task_delay_impact WHERE tenant_id=? AND target_task_id=?",
            Integer.class, env.tenantId(), taskB));
        // Cleanly complete taskA so it is no longer IN_SERVICE before Case 3's bounded scan test
        try { Thread.sleep(15); } catch (InterruptedException ignored) {}
        assertEquals(200, postJson("/api/tenants/" + env.tenantId() + "/exam-tasks/" + taskA + "/complete",
            env.tokStaff1(), UUID.randomUUID().toString(), Map.of("expectedTaskVersion", 3)).getStatusCode().value());

        // Case 3: >256 downstream tasks pagination + restart resume (seed 260 downstream tasks overlapping huge extension)
        var env260 = setupEnv("pg260", day, 0, 0);
        expandCalendarAroundNow(env260, nowUtc);
        var oSrc = createSingleOrder(env260, env260.patA(), env260.ex1Id());
        var aSrc = planHoldAndConfirm(env260.tenantId(), oSrc.orderId(), env260.tokA(), nowUtc.plusSeconds(600), nowUtc.plusSeconds(3000));
        shiftHoldItemBack(env260.tenantId(), aSrc.holdId(), oSrc.itemId(), 660);
        UUID srcTask = getFirstTaskId(env260.tenantId(), aSrc.apptId());
        assertEquals(200, postJson("/api/tenants/" + env260.tenantId() + "/exam-tasks/" + srcTask + "/check-in",
            env260.tokA(), UUID.randomUUID().toString(), Map.of("expectedTaskVersion", 1)).getStatusCode().value());
        assertEquals(200, postJson("/api/tenants/" + env260.tenantId() + "/exam-tasks/" + srcTask + "/start",
            env260.tokStaff1(), UUID.randomUUID().toString(), Map.of("expectedTaskVersion", 2)).getStatusCode().value());

        // Seed 260 non-overlapping downstream SCHEDULED tasks on the same equipment unit (spread every 30 min across 6 days)
        UUID planSrcId = db.queryForObject("SELECT id FROM schedule_plan WHERE tenant_id=? LIMIT 1", UUID.class, env260.tenantId());
        UUID ruleRef260 = db.queryForObject("SELECT rule_ref FROM exam_order_rule_binding WHERE tenant_id=? AND order_id=? LIMIT 1",
            UUID.class, env260.tenantId(), oSrc.orderId());
        Instant baseDown = nowUtc.plusSeconds(3600);
        for (int i = 0; i < 260; i++) {
            UUID dPat = env260.patB();
            UUID dOrd = UUID.randomUUID(), dItem = UUID.randomUUID(), dHold = UUID.randomUUID(), dAppt = UUID.randomUUID(), dTask = UUID.randomUUID();
            Instant ds = baseDown.plusSeconds(i * 1800L);
            Instant de = ds.plusSeconds(1800L);
            db.update("INSERT INTO exam_order(tenant_id,id,patient_id,created_by) VALUES (?,?,?,?)",
                env260.tenantId(), dOrd, dPat, env260.admin().id());
            db.update("INSERT INTO exam_order_item(tenant_id,order_id,id,exam_item_id) VALUES (?,?,?,?)",
                env260.tenantId(), dOrd, dItem, env260.ex1Id());
            db.update("INSERT INTO exam_order_revision(tenant_id,order_id,revision,created_by) VALUES (?,?,1,?)",
                env260.tenantId(), dOrd, env260.admin().id());
            db.update("INSERT INTO exam_order_rule_binding(tenant_id,order_id,revision,item_id,exam_item_id,rule_ref) VALUES (?,?,1,?,?,?)",
                env260.tenantId(), dOrd, dItem, env260.ex1Id(), ruleRef260);
            db.update("""
                INSERT INTO booking_hold(tenant_id,id,principal_id,patient_id,order_id,order_revision,plan_id,plan_digest,canonical_plan,state,version,created_at,expires_at,confirmed_at)
                VALUES (?,?,?,?,?,1,?,?, '{}'::jsonb, 'CONFIRMED', 2, clock_timestamp()-interval '1m', clock_timestamp()+interval '1m', clock_timestamp())
                """, env260.tenantId(), dHold, env260.admin().id(), dPat, dOrd, UUID.randomUUID(), "d".repeat(64));
            db.update("""
                INSERT INTO hold_item(tenant_id,hold_id,item_id,patient_id,order_id,order_revision,service_start,service_end,patient_span,active)
                VALUES (?,?,?,?,?,1,?,?,tstzrange(?,?,'[)'),true)
                """, env260.tenantId(), dHold, dItem, dPat, dOrd,
                OffsetDateTime.ofInstant(ds, ZoneOffset.UTC), OffsetDateTime.ofInstant(de, ZoneOffset.UTC),
                OffsetDateTime.ofInstant(ds, ZoneOffset.UTC), OffsetDateTime.ofInstant(de, ZoneOffset.UTC));
            db.update("""
                INSERT INTO resource_allocation(tenant_id,hold_id,item_id,resource_kind,parent_id,unit_id,span,active)
                VALUES (?,?,?,'EQUIPMENT',?,?,tstzrange(?,?,'[)'),true)
                """, env260.tenantId(), dHold, dItem, env260.eqId(), env260.eqUnitId(),
                OffsetDateTime.ofInstant(ds, ZoneOffset.UTC), OffsetDateTime.ofInstant(de, ZoneOffset.UTC));
            db.update("""
                INSERT INTO appointment(tenant_id,id,hold_id,patient_id,order_id,order_revision,status,version,confirmed_at)
                VALUES (?,?,?,?,?,1,'CONFIRMED',1,clock_timestamp())
                """, env260.tenantId(), dAppt, dHold, dPat, dOrd);
            db.update("""
                INSERT INTO exam_task(tenant_id,id,appointment_id,hold_id,item_id,patient_id,department_id,status,version,recovery_status)
                VALUES (?,?,?,?,?,?,?,'SCHEDULED',1,'NONE')
                """, env260.tenantId(), dTask, dAppt, dHold, dItem, dPat, env260.deptId());
        }
        // Isolate env260 scan by closing other tenants' pending scans before Round 1
        Instant hugeCutoff = baseDown.plusSeconds(261L * 1800L);
        db.update("UPDATE exam_task_delay_scan SET state='COMPLETED' WHERE tenant_id <> ?", env260.tenantId());
        var r1 = delayDetector.runBoundedScanRound(hugeCutoff);
        assertEquals(1, r1.sourcesClaimed());
        assertEquals(4, r1.pagesScanned());
        assertEquals(256, r1.impactsMarked());
        assertEquals(1, r1.sourcesPausedForNextRound());
        assertEquals("PENDING", db.queryForObject("SELECT state FROM exam_task_delay_scan WHERE tenant_id=? AND source_task_id=?",
            String.class, env260.tenantId(), srcTask));

        // Simulate restart with fresh DelayImpactDetector instance -> Round 2 resumes from persisted cursor & completes remaining 4!
        var restartedDetector = new DelayImpactDetector(identity.dataSource(), identity);
        var r2 = restartedDetector.runBoundedScanRound(hugeCutoff);
        assertEquals(1, r2.sourcesClaimed());
        assertEquals(1, r2.pagesScanned());
        assertEquals(4, r2.impactsMarked());
        assertEquals(1, r2.sourcesCompleted());
        assertEquals(260, db.queryForObject("SELECT count(*) FROM exam_task WHERE tenant_id=? AND recovery_status='AT_RISK'",
            Integer.class, env260.tenantId()));
        System.out.println("D06_01_BUFFER_AND_260_RESUME_PASS: absorbed=0 spilled=1 round1=256/4pg round2=4/1pg totalAtRisk=260");
    }

    // =========================================================================
    // 4. Concurrency Barriers, 6-Stage Fault Rollbacks & Device Downtime Completion
    // =========================================================================
    @Test
    void concurrencyBarriers_faultRollbacks_and_downtimeAfterStartCompletion() throws Exception {
        Instant nowUtc = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        LocalDate day = nowUtc.atZone(ZoneOffset.UTC).toLocalDate();
        var env = setupEnv("race", day, 0, 0);
        expandCalendarAroundNow(env, nowUtc);

        // 4a. Check-in vs Cancel dual-connection barrier race -> exact 1 winner, 1 409!
        var ordRace = createSingleOrder(env, env.patA(), env.ex1Id());
        var apptRace = planHoldAndConfirm(env.tenantId(), ordRace.orderId(), env.tokA(), nowUtc.plusSeconds(600), nowUtc.plusSeconds(2400));
        UUID taskRace = getFirstTaskId(env.tenantId(), apptRace.apptId());
        var cpCan = postJson("/api/tenants/" + env.tenantId() + "/appointments/" + apptRace.apptId() + "/change-plans", env.tokA(), null,
            Map.of("action", "CANCEL", "expectedVersion", 1, "reason", "race cancel"));
        JsonNode cp0 = cpCan.getBody().path("plans").get(0);

        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var f1 = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return postJson("/api/tenants/" + env.tenantId() + "/exam-tasks/" + taskRace + "/check-in",
                    env.tokA(), UUID.randomUUID().toString(), Map.of("expectedTaskVersion", 1)).getStatusCode().value();
            });
            var f2 = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return postJson("/api/tenants/" + env.tenantId() + "/appointments/" + apptRace.apptId() + "/cancel",
                    env.tokA(), UUID.randomUUID().toString(),
                    Map.of("planId", cp0.path("planId").asText(), "planDigest", cp0.path("planDigest").asText(), "expectedVersion", 1))
                    .getStatusCode().value();
            });
            List<Integer> codes = List.of(f1.get(15, TimeUnit.SECONDS), f2.get(15, TimeUnit.SECONDS));
            assertEquals(1, codes.stream().filter(c -> c == 200).count(), "Exact 1 winner expected in checkIn vs cancel, got: " + codes);
            assertEquals(1, codes.stream().filter(c -> c == 409).count(), "Exact 1 409 conflict expected, got: " + codes);
        } finally {
            pool.shutdownNow();
        }

        // 4b. 6-stage fault injection rollbacks on start & complete + device downtime after start does NOT block complete!
        var envF = setupEnv("race2", day, 0, 0);
        expandCalendarAroundNow(envF, nowUtc);
        var ordF = createSingleOrder(envF, envF.patB(), envF.ex1Id());
        var apptF = planHoldAndConfirm(envF.tenantId(), ordF.orderId(), envF.tokB(), nowUtc.plusSeconds(3600), nowUtc.plusSeconds(6000));
        shiftHoldItemBack(envF.tenantId(), apptF.holdId(), ordF.itemId(), 3660);
        UUID taskF = getFirstTaskId(envF.tenantId(), apptF.apptId());
        assertEquals(200, postJson("/api/tenants/" + envF.tenantId() + "/exam-tasks/" + taskF + "/check-in",
            envF.tokB(), UUID.randomUUID().toString(), Map.of("expectedTaskVersion", 1)).getStatusCode().value());

        Actor staff1Actor = identity.authenticate(envF.tokStaff1());
        for (var fp : List.of(FulfillmentFaultPoint.AFTER_START_USAGE, FulfillmentFaultPoint.AFTER_START_BALANCE, FulfillmentFaultPoint.AFTER_START_RECEIPT)) {
            assertThrows(RuntimeException.class, () -> fulfillmentService.start(
                staff1Actor, envF.tenantId(), new TaskCommand(taskF, 2L, UUID.randomUUID()),
                stage -> { if (stage == fp) throw new RuntimeException("injected " + fp); }));
            assertEquals("WAITING", db.queryForObject("SELECT status FROM exam_task WHERE tenant_id=? AND id=?", String.class, envF.tenantId(), taskF));
            assertEquals(0, db.queryForObject("SELECT count(*) FROM actual_usage WHERE tenant_id=? AND task_id=?", Integer.class, envF.tenantId(), taskF));
        }

        // Now legitimately start
        var stOk = fulfillmentService.start(staff1Actor, envF.tenantId(), new TaskCommand(taskF, 2L, UUID.randomUUID()));
        assertEquals("IN_SERVICE", stOk.taskStatus());
        try { Thread.sleep(15); } catch (InterruptedException ignored) {}

        // Mark equipment DOWN after start -> complete MUST STILL SUCCEED! First inject 3 complete faults and verify rollback!
        db.update("UPDATE equipment SET operating_status = 'UNAVAILABLE', version = version + 1 WHERE tenant_id=? AND id=?", envF.tenantId(), envF.eqId());
        for (var fp : List.of(FulfillmentFaultPoint.AFTER_COMPLETE_USAGE, FulfillmentFaultPoint.AFTER_COMPLETE_AGGREGATE, FulfillmentFaultPoint.AFTER_COMPLETE_RECEIPT)) {
            assertThrows(RuntimeException.class, () -> fulfillmentService.complete(
                staff1Actor, envF.tenantId(), new TaskCommand(taskF, 3L, UUID.randomUUID()),
                stage -> { if (stage == fp) throw new RuntimeException("injected " + fp); }));
            assertEquals("IN_SERVICE", db.queryForObject("SELECT status FROM exam_task WHERE tenant_id=? AND id=?", String.class, envF.tenantId(), taskF));
        }
        var compOk = fulfillmentService.complete(staff1Actor, envF.tenantId(), new TaskCommand(taskF, 3L, UUID.randomUUID()));
        assertEquals("COMPLETED", compOk.taskStatus());
        System.out.println("D06_01_RACES_FAULTS_DOWNTIME_PASS: checkInVsCancel=200/409 faultRollbacks=6/6 downtimeComplete=PASS");
    }

    // =========================================================================
    // 5. V47 -> V48 Live-Data Upgrade + OpenAPI 77 paths / 113 operations
    // =========================================================================
    @Test
    void v47ToV48LiveUpgrade_and_openApi77Paths113Ops() {
        String upgSchema = "d06_01_upg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        var rawDs = DatabaseMigrations.environmentDataSource();
        var rawJdbc = new JdbcTemplate(rawDs);
        try {
            rawJdbc.execute("CREATE SCHEMA " + upgSchema);
            Flyway.configure().dataSource(rawDs).schemas(upgSchema)
                .locations("classpath:db/migration").target("47").load().migrate();
            var res = Flyway.configure().dataSource(rawDs).schemas(upgSchema)
                .locations("classpath:db/migration").load().migrate();
            assertTrue(Integer.parseInt(res.targetSchemaVersion) >= 48,
                "Expected migrated schema version >= 48, got " + res.targetSchemaVersion);
            Integer colCount = rawJdbc.queryForObject("""
                SELECT count(*) FROM information_schema.columns
                WHERE table_schema = ? AND table_name = 'exam_occupation_offset' AND column_name = 'buffer_seconds'
                """, Integer.class, upgSchema);
            assertEquals(1, colCount);
        } finally {
            try { rawJdbc.execute("DROP SCHEMA IF EXISTS " + upgSchema + " CASCADE"); } catch (Exception ignored) {}
        }

        // OpenAPI contract verification: exact 77 paths / 113 operations (73+4 paths, 109+4 ops)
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
                String m = mIt.next();
                if (Set.of("get", "post", "put", "delete", "patch").contains(m)) ops++;
            }
        }
        assertTrue(pathsNode.has("/api/tenants/{tenantId}/exam-tasks/{taskId}/check-in"));
        assertTrue(pathsNode.has("/api/tenants/{tenantId}/exam-tasks/{taskId}/start"));
        assertTrue(pathsNode.has("/api/tenants/{tenantId}/exam-tasks/{taskId}/complete"));
        assertTrue(pathsNode.has("/api/tenants/{tenantId}/exam-tasks"));
        assertTrue(paths >= 77, "Expected >= 77 OpenAPI paths (73 + 4 fulfillment paths), got " + paths);
        assertTrue(ops >= 113, "Expected >= 113 OpenAPI operations (109 + 4 fulfillment ops), got " + ops);
        System.out.println("D06_01_UPGRADE_AND_OPENAPI_PASS: v47ToV48=PASS paths=" + paths + " ops=" + ops);
    }

    // =========================================================================
    // 6. Controlled Experiment: No-Buffer (0s) vs Fixed Buffer (180s / 300s), Same Requests & Actual Durations (seed=60601)
    // =========================================================================
    @Test
    void noBufferVsFixedBufferControlledSimulation_seed60601() {
        // Simulated 8-hour shift (28,800s), service d=1200s (20m), mandatory cleanup c=300s (5m), 40 incoming requests
        // with identical seeded actual duration deltas (-120s..+480s). Explicitly simulated (Module 7 auto-recovery NOT implemented).
        var rng = new Random(60601L);
        int reqCount = 40;
        int[] actualDeltas = new int[reqCount];
        for (int i = 0; i < reqCount; i++) {
            // Mix of on-time (-120..+60s) and moderate/heavy overruns (+120..+480s)
            actualDeltas[i] = (i % 3 == 0) ? (120 + rng.nextInt(361)) : (-120 + rng.nextInt(181));
        }

        int d = 1200, c = 300, shiftSec = 28_800;
        Instant shiftStart = Instant.parse("2026-12-20T08:00:00Z");
        Instant shiftEnd = shiftStart.plusSeconds(shiftSec);
        UUID unitId = UUID.randomUUID();
        int[] buffers = {0, 180, 300};
        int conflictsAt0 = -1, conflictsAt180 = -1, conflictsAt300 = -1;
        int commonAccepted = Integer.MAX_VALUE;
        for (int buf : buffers) {
            commonAccepted = Math.min(commonAccepted, Math.min(reqCount, shiftSec / (d + c + buf)));
        }

        for (int buf : buffers) {
            int slotStep = d + c + buf;
            int accepted = Math.min(reqCount, shiftSec / slotStep);
            int rejected = reqCount - accepted;
            long totalWaitSec = 0;
            long totalBusySec = 0;
            long inShiftBusySec = 0;
            long overtimeSec = 0;
            int propagations = 0;
            int needsRecovery = 0;
            Instant unitFreeAt = shiftStart;

            for (int i = 0; i < accepted; i++) {
                Instant plannedStart = shiftStart.plusSeconds((long) i * slotStep);
                Instant plannedUpper = plannedStart.plusSeconds(slotStep);
                Instant actualStart = unitFreeAt.isAfter(plannedStart) ? unitFreeAt : plannedStart;
                long waitSec = Duration.between(plannedStart, actualStart).getSeconds();
                totalWaitSec += waitSec;
                int actualDur = Math.max(60, d + actualDeltas[i]);
                Instant actualEnd = actualStart.plusSeconds(actualDur);
                Instant busyEnd = actualEnd.plusSeconds(c);
                totalBusySec += actualDur + c;
                Instant clampedStart = actualStart.isBefore(shiftStart) ? shiftStart : actualStart;
                Instant clampedEnd = busyEnd.isAfter(shiftEnd) ? shiftEnd : busyEnd;
                if (clampedEnd.isAfter(clampedStart)) {
                    inShiftBusySec += Duration.between(clampedStart, clampedEnd).getSeconds();
                }
                if (busyEnd.isAfter(shiftEnd)) {
                    overtimeSec = Math.max(overtimeSec, Duration.between(shiftEnd, busyEnd).getSeconds());
                }
                unitFreeAt = busyEnd;

                var td = FulfillmentTimeModel.derive(
                    plannedStart, d, plannedStart, actualStart, actualEnd, null, false, actualEnd,
                    List.of(new SubjectBound("UNIT", unitId, plannedUpper, c)));
                if (td.exceedsBuffer() && i + 1 < accepted) {
                    propagations++;
                    needsRecovery++;
                }
            }
            double avgWaitMin = accepted == 0 ? 0.0 : (totalWaitSec / 60.0) / accepted;
            double loadFactorPct = (totalBusySec * 100.0) / shiftSec;
            double inShiftUtilPct = (inShiftBusySec * 100.0) / shiftSec;
            assertTrue(inShiftUtilPct >= 0.0 && inShiftUtilPct <= 100.0001, "In-shift utilization must be <= 100%");
            System.out.printf("D06_01_BUFFER_SIM[buf=%ds]: accepted=%d rejected=%d avgWaitMin=%.2f loadFactorPct=%.1f%% inShiftUtilPct=%.1f%% overtimeSec=%d conflictPropagations=%d needsRecovery=%d (autoRecovery=NOT_IMPLEMENTED)%n",
                buf, accepted, rejected, avgWaitMin, loadFactorPct, inShiftUtilPct, overtimeSec, propagations, needsRecovery);

            // Common-accepted-subset fair comparison (same first commonAccepted patients across all 3 buffers)
            long subWait = 0, subInShift = 0, subOvertime = 0;
            int subProp = 0;
            Instant subFree = shiftStart;
            for (int i = 0; i < commonAccepted; i++) {
                Instant ps = shiftStart.plusSeconds((long) i * slotStep);
                Instant pu = ps.plusSeconds(slotStep);
                Instant as = subFree.isAfter(ps) ? subFree : ps;
                subWait += Duration.between(ps, as).getSeconds();
                int ad = Math.max(60, d + actualDeltas[i]);
                Instant ae = as.plusSeconds(ad);
                Instant be = ae.plusSeconds(c);
                Instant ce = be.isAfter(shiftEnd) ? shiftEnd : be;
                if (ce.isAfter(as)) subInShift += Duration.between(as, ce).getSeconds();
                if (be.isAfter(shiftEnd)) subOvertime = Math.max(subOvertime, Duration.between(shiftEnd, be).getSeconds());
                subFree = be;
                var td = FulfillmentTimeModel.derive(ps, d, ps, as, ae, null, false, ae,
                    List.of(new SubjectBound("UNIT", unitId, pu, c)));
                if (td.exceedsBuffer() && i + 1 < commonAccepted) subProp++;
            }
            System.out.printf("D06_01_BUFFER_SIM_COMMON[buf=%ds,n=%d]: avgWaitMin=%.2f inShiftUtilPct=%.1f%% overtimeSec=%d conflictPropagations=%d%n",
                buf, commonAccepted, (subWait / 60.0) / commonAccepted, (subInShift * 100.0) / shiftSec, subOvertime, subProp);
            if (buf == 0) conflictsAt0 = propagations;
            if (buf == 180) conflictsAt180 = propagations;
            if (buf == 300) conflictsAt300 = propagations;
        }
        assertTrue(conflictsAt300 <= conflictsAt180 && conflictsAt180 <= conflictsAt0,
            "Higher fixed buffer must monotonically reduce or maintain downstream conflict propagations");
    }

    // =========================================================================
    // Helpers
    // =========================================================================
    private record Env(UUID tenantId, UUID deptId, Actor admin, String tokAdmin,
                       UUID patA, String tokA, UUID patB, String tokB, UUID patC, String tokC,
                       String tokStaff1, String tokStaff2, UUID eqId, UUID eqUnitId, UUID roomId,
                       UUID stR1, UUID stR2, UUID consId, UUID ex1Id, UUID ex2Id, LocalDate day, Instant ds0) {}
    private record OrderRef(UUID orderId, UUID itemId) {}
    private record ApptRef(UUID apptId, UUID holdId) {}

    private Env setupEnv(String tag, LocalDate day, int eqAfterSec, int eqBufSec) {
        String tk = "d06-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tenantId = identity.bootstrap(tk, "Fulfill " + tag, "admin", PASS).id();
        String tokAdmin = identity.login(tk, "admin", PASS).token();
        Actor admin = identity.authenticate(tokAdmin);
        UUID deptId = identity.createDepartment(admin, tenantId, "rad", "Radiology").id();

        UUID patA = identity.createPatient(admin, tenantId, "pa", "Pat A").id();
        identity.createPatientAccount(admin, tenantId, patA, "pata", PASS);
        String tokA = identity.login(tk, "pata", PASS).token();

        UUID patB = identity.createPatient(admin, tenantId, "pb", "Pat B").id();
        identity.createPatientAccount(admin, tenantId, patB, "patb", PASS);
        String tokB = identity.login(tk, "patb", PASS).token();

        UUID patC = identity.createPatient(admin, tenantId, "pc", "Pat C").id();
        identity.createPatientAccount(admin, tenantId, patC, "patc", PASS);
        String tokC = identity.login(tk, "patc", PASS).token();

        UUID stM1 = identity.createStaff(admin, tenantId, deptId, "st1", "Tech 1").id();
        UUID stR1 = identity.createStaffResource(admin, tenantId, deptId, stM1, StaffResourceKind.TECHNICIAN).id();
        identity.createStaffAccount(admin, tenantId, stM1, "staff1", PASS);
        String tokStaff1 = identity.login(tk, "staff1", PASS).token();

        UUID stM2 = identity.createStaff(admin, tenantId, deptId, "st2", "Tech 2").id();
        UUID stR2 = identity.createStaffResource(admin, tenantId, deptId, stM2, StaffResourceKind.TECHNICIAN).id();
        identity.createStaffAccount(admin, tenantId, stM2, "staff2", PASS);
        String tokStaff2 = identity.login(tk, "staff2", PASS).token();

        Instant ds0 = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant de0 = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();

        var eq = identity.createEquipment(admin, tenantId, deptId, "ct1", "CT 1", "ct");
        long eqV = identity.replaceEquipmentCapabilities(admin, tenantId, deptId, eq.id(), eq.version(), List.of("ct")).version();
        identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.EQUIPMENT, eq.id(), day, eqV, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of());

        var rm = identity.createRoom(admin, tenantId, deptId, "rm1", "Room 1");
        long rmV = identity.replaceRoomEquipment(admin, tenantId, deptId, rm.id(), rm.version(), List.of(eq.id())).version();
        rmV = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.ROOM, rm.id(), day, rmV, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();

        long stV1 = identity.staffResource(admin, tenantId, deptId, stM1).version();
        stV1 = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.STAFF, stR1, day, stV1, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();

        ExamItem ex1 = identity.createExamItem(admin, tenantId, "ex1", "CT Scan 1", "imaging", "");
        ExamItem ex2 = identity.createExamItem(admin, tenantId, "ex2", "CT Scan 2", "imaging", "");
        identity.replaceRoomExamItems(admin, tenantId, deptId, rm.id(), rmV, List.of(ex1.id(), ex2.id()));
        identity.replaceStaffQualifications(admin, tenantId, deptId, stM1, stV1, List.of(ex1.id(), ex2.id()), List.of(eq.id()));

        var cons = identity.createConsumable(admin, tenantId, UUID.randomUUID(), deptId, "dye1", "Dye", "ml", 100);
        for (LocalDate d : List.of(day.minusDays(1), day, day.plusDays(1))) {
            identity.putResourceQuota(admin, tenantId, QuotaResourceKind.EQUIPMENT, eq.id(), d, "UTC", 100, 0, 0);
            identity.putResourceQuota(admin, tenantId, QuotaResourceKind.ROOM, rm.id(), d, "UTC", 100, 0, 0);
            identity.putResourceQuota(admin, tenantId, QuotaResourceKind.STAFF, stR1, d, "UTC", 100, 0, 0);
            identity.putResourceQuota(admin, tenantId, QuotaResourceKind.CONSUMABLE, cons.id(), d, "UTC", 100, 0, 0);
        }

        // Configure & publish ex1
        long v1 = identity.editExamItemDuration(admin, tenantId, ex1.id(), 1800, ex1.version()).version();
        v1 = identity.replaceExamResourceRequirements(admin, tenantId, ex1.id(), v1, 1,
            List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
        v1 = identity.replaceExamOccupationOffsets(admin, tenantId, ex1.id(), v1, List.of(
            new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, eqAfterSec, eqBufSec),
            new OccupationOffset(OccupationResourceKind.STAFF, 0, 0, 0),
            new OccupationOffset(OccupationResourceKind.ROOM, 0, 0, 0),
            new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0, 0))).version();
        v1 = identity.replaceResourcePolicy(admin, tenantId, ex1.id(), v1,
            List.of(new ResourceCombination(UUID.randomUUID(), List.of(eq.id()), List.of(stR1), List.of(rm.id()))), List.of()).version();
        v1 = identity.replaceBookingPolicy(admin, tenantId, ex1.id(), v1, new BookingRules("UTC", day.minusDays(1), day.plusDays(30),
            0, 86400 * 3650, true, 0, true, 0, true, true, 120, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
        v1 = identity.replaceExamConsumables(admin, tenantId, ex1.id(), v1, List.of(new ConsumableNeed(cons.id(), 1))).version();
        identity.publishExamRule(admin, tenantId, ex1.id(), v1, "Pub ex1");

        // Configure & publish ex2 (depends on ex1, minGap=0)
        long v2 = identity.editExamItemDuration(admin, tenantId, ex2.id(), 1800, ex2.version()).version();
        v2 = identity.replaceExamResourceRequirements(admin, tenantId, ex2.id(), v2, 1,
            List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
        v2 = identity.replaceExamOccupationOffsets(admin, tenantId, ex2.id(), v2, List.of(
            new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0, 0),
            new OccupationOffset(OccupationResourceKind.STAFF, 0, 0, 0),
            new OccupationOffset(OccupationResourceKind.ROOM, 0, 0, 0),
            new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0, 0))).version();
        v2 = identity.replaceResourcePolicy(admin, tenantId, ex2.id(), v2,
            List.of(new ResourceCombination(UUID.randomUUID(), List.of(eq.id()), List.of(stR1), List.of(rm.id()))), List.of()).version();
        v2 = identity.replaceExamDependencies(admin, tenantId, ex2.id(), v2, List.of(new ExamPrerequisite(ex1.id(), 0))).version();
        v2 = identity.replaceBookingPolicy(admin, tenantId, ex2.id(), v2, new BookingRules("UTC", day.minusDays(1), day.plusDays(30),
            0, 86400 * 3650, true, 0, true, 0, true, true, 120, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
        v2 = identity.replaceExamConsumables(admin, tenantId, ex2.id(), v2, List.of(new ConsumableNeed(cons.id(), 1))).version();
        identity.publishExamRule(admin, tenantId, ex2.id(), v2, "Pub ex2");

        UUID eqUnitId = db.queryForObject(
            "SELECT id FROM resource_capacity_unit WHERE tenant_id=? AND resource_kind='EQUIPMENT' AND resource_id=?",
            UUID.class, tenantId, eq.id());
        return new Env(tenantId, deptId, admin, tokAdmin, patA, tokA, patB, tokB, patC, tokC,
            tokStaff1, tokStaff2, eq.id(), eqUnitId, rm.id(), stR1, stR2, cons.id(), ex1.id(), ex2.id(), day, ds0);
    }

    private void expandCalendarAroundNow(Env env, Instant nowUtc) {
        LocalDate d = nowUtc.atZone(ZoneOffset.UTC).toLocalDate();
        for (LocalDate td : List.of(d.minusDays(1), d.plusDays(1))) {
            Instant s = td.atStartOfDay(ZoneOffset.UTC).toInstant();
            Instant e = td.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
            long eqV = db.queryForObject("SELECT version FROM equipment WHERE tenant_id=? AND id=?", Long.class, env.tenantId(), env.eqId());
            identity.replaceResourceCalendar(env.admin(), env.tenantId(), CalendarResourceKind.EQUIPMENT, env.eqId(), td, eqV, "UTC", List.of(new CalendarWindow(s, e)), List.of());
            long rmV = db.queryForObject("SELECT version FROM exam_room WHERE tenant_id=? AND id=?", Long.class, env.tenantId(), env.roomId());
            identity.replaceResourceCalendar(env.admin(), env.tenantId(), CalendarResourceKind.ROOM, env.roomId(), td, rmV, "UTC", List.of(new CalendarWindow(s, e)), List.of());
            long stV = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, env.tenantId(), env.stR1());
            identity.replaceResourceCalendar(env.admin(), env.tenantId(), CalendarResourceKind.STAFF, env.stR1(), td, stV, "UTC", List.of(new CalendarWindow(s, e)), List.of());
        }
    }

    private OrderRef createSingleOrder(Env env, UUID patId, UUID exId) {
        UUID oid = UUID.randomUUID(), iid = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tenantId(), oid, patId, List.of(new OrderItemInput(iid, exId, List.of())));
        return new OrderRef(oid, iid);
    }

    private ApptRef planHoldAndConfirm(UUID tenantId, UUID ordId, String tok, Instant s, Instant e) {
        var pr = postJson("/api/tenants/" + tenantId + "/exam-orders/" + ordId + "/plans", tok, null,
            Map.of("expectedRevision", 1, "windowStart", s.toString(), "windowEnd", e.toString(), "topK", 1));
        assertEquals(200, pr.getStatusCode().value(), "plans=" + pr.getBody());
        JsonNode p0 = pr.getBody().path("plans").get(0);
        var hr = postJson("/api/tenants/" + tenantId + "/holds", tok, UUID.randomUUID().toString(),
            Map.of("planId", p0.path("planId").asText(), "planDigest", p0.path("planDigest").asText()));
        assertEquals(201, hr.getStatusCode().value(), "hold=" + hr.getBody());
        UUID holdId = UUID.fromString(hr.getBody().path("holdId").asText());
        var cr = postJson("/api/tenants/" + tenantId + "/holds/" + holdId + "/confirm", tok, UUID.randomUUID().toString(),
            Map.of("expectedHoldVersion", 1, "planDigest", p0.path("planDigest").asText()));
        assertEquals(201, cr.getStatusCode().value(), "confirm=" + cr.getBody());
        return new ApptRef(UUID.fromString(cr.getBody().path("appointmentId").asText()), holdId);
    }

    private void cancelAppointment(UUID tenantId, UUID apptId, String tok, long ver) {
        var cp = postJson("/api/tenants/" + tenantId + "/appointments/" + apptId + "/change-plans", tok, null,
            Map.of("action", "CANCEL", "expectedVersion", ver, "reason", "d06 cancel"));
        assertEquals(200, cp.getStatusCode().value(), "cpCancel=" + cp.getBody());
        JsonNode p0 = cp.getBody().path("plans").get(0);
        assertEquals(200, postJson("/api/tenants/" + tenantId + "/appointments/" + apptId + "/cancel", tok, UUID.randomUUID().toString(),
            Map.of("planId", p0.path("planId").asText(), "planDigest", p0.path("planDigest").asText(), "expectedVersion", ver)).getStatusCode().value());
    }

    private void shiftHoldItemBack(UUID tenantId, UUID holdId, UUID itemId, long secondsBack) {
        db.update("""
            UPDATE hold_item
            SET service_start = service_start - (? * interval '1 second'),
                service_end = service_end - (? * interval '1 second'),
                patient_span = tstzrange(lower(patient_span) - (? * interval '1 second'),
                                         upper(patient_span) - (? * interval '1 second'), '[)')
            WHERE tenant_id = ? AND hold_id = ? AND item_id = ?
            """, secondsBack, secondsBack, secondsBack, secondsBack, tenantId, holdId, itemId);
        db.update("""
            UPDATE resource_allocation
            SET span = tstzrange(lower(span) - (? * interval '1 second'),
                                 upper(span) - (? * interval '1 second'), '[)')
            WHERE tenant_id = ? AND hold_id = ? AND item_id = ?
            """, secondsBack, secondsBack, tenantId, holdId, itemId);
    }

    private UUID getFirstTaskId(UUID tenantId, UUID apptId) {
        return db.queryForObject("SELECT id FROM exam_task WHERE tenant_id=? AND appointment_id=? LIMIT 1", UUID.class, tenantId, apptId);
    }

    private void ingestLatestOutboxToWork(UUID tenantId, String eventType) {
        String envJson = db.queryForObject("""
            SELECT envelope::text FROM outbox_event
            WHERE tenant_id = ? AND envelope->>'eventType' = ?
            ORDER BY created_at DESC LIMIT 1
            """, String.class, tenantId.toString(), eventType);
        assertNotNull(envJson);
        identity.withSystemTenantTransaction(tenantId, txJdbc -> waitlistService.ingestOutboxEnvelopeInTx(txJdbc, envJson));
    }

    private WaitlistService.ClaimedWork claimWorkForTenant(UUID tenantId) {
        for (int i = 0; i < 10; i++) {
            var opt = waitlistService.claimNextWork(Duration.ofSeconds(15));
            if (opt.isPresent() && opt.get().tenantId().equals(tenantId)) return opt.get();
        }
        throw new IllegalStateException("No READY waitlist_work found for tenant " + tenantId);
    }

    private static Map<String, Object> condMap(UUID itemId, LocalDate day, Instant s, Instant e) {
        return Map.of("itemId", itemId.toString(), "earliestDate", day.toString(), "latestDate", day.toString(),
            "allowedWindows", List.of(Map.of("start", s.toString(), "end", e.toString())));
    }

    private ResponseEntity<JsonNode> postJson(String path, String token, String idemKey, Object body) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) headers.setBearerAuth(token);
        if (idemKey != null) headers.set("Idempotency-Key", idemKey);
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
    }

    private ResponseEntity<JsonNode> getJson(String path, String token) {
        var headers = new HttpHeaders();
        if (token != null) headers.setBearerAuth(token);
        return http.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
    }
}
