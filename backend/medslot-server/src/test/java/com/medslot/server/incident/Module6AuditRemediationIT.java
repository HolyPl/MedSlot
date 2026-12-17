package com.medslot.server.incident;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.infrastructure.booking.DelayImpactDetector;
import com.medslot.infrastructure.booking.InternalFulfillmentService;
import com.medslot.infrastructure.booking.InternalFulfillmentService.TaskCommand;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.server.TestSweeperLifecycleExtension;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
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
 * D-M07-01 §1 Module 6 Audit Remediation Verification:
 * 1. Alternating multi-source A/B/A/B scans must NOT bump exam_task.version once both active sources are recorded.
 * 2. Corrupted frozen exam_rule_snapshot must raise explicit UNKNOWN/data-corruption error, NEVER silently default cleanup to 0.
 * 3. Stale-fence worker in runBoundedScanRound must NOT commit per-page impacts or AT_RISK when fence/lease is invalid.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
@ExtendWith(TestSweeperLifecycleExtension.class)
class Module6AuditRemediationIT {
    private static final String PASS = "StrongPass123!";
    private static final String SCHEMA = "d07_m6rem_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);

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
    @Autowired DelayImpactDetector delayImpactDetector;
    private JdbcTemplate db;

    @org.junit.jupiter.api.BeforeEach
    void initDb() {
        this.db = new JdbcTemplate(identity.dataSource());
    }

    @org.junit.jupiter.api.AfterAll
    static void cleanupSchema() {
        try {
            var ds = DatabaseMigrations.environmentDataSource();
            new JdbcTemplate(ds).execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    @Test
    void auditRemediation_alternatingMultiSource_and_corruptedSnapshot() {
        LocalDate day = LocalDate.now(ZoneOffset.UTC);
        Instant ds0 = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant de0 = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();

        String tk = "m6rem-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "M6 Rem", "admin", PASS).id();
        Actor admin = identity.authenticate(identity.login(tk, "admin", PASS).token());
        UUID deptId = identity.createDepartment(admin, tid, "rad", "Radiology").id();

        UUID patA = identity.createPatient(admin, tid, "pa", "Pat A").id();
        identity.createPatientAccount(admin, tid, patA, "pata", PASS);
        String tokA = identity.login(tk, "pata", PASS).token();
        Actor actA = identity.authenticate(tokA);

        UUID patB = identity.createPatient(admin, tid, "pb", "Pat B").id();
        identity.createPatientAccount(admin, tid, patB, "patb", PASS);
        String tokB = identity.login(tk, "patb", PASS).token();
        Actor actB = identity.authenticate(tokB);

        UUID patC = identity.createPatient(admin, tid, "pc", "Pat C").id();
        identity.createPatientAccount(admin, tid, patC, "patc", PASS);
        String tokC = identity.login(tk, "patc", PASS).token();

        UUID stM1 = identity.createStaff(admin, tid, deptId, "st1", "Tech 1").id();
        UUID stR1 = identity.createStaffResource(admin, tid, deptId, stM1, StaffResourceKind.TECHNICIAN).id();
        identity.createStaffAccount(admin, tid, stM1, "staff1", PASS);
        Actor actS1 = identity.authenticate(identity.login(tk, "staff1", PASS).token());

        UUID stM2 = identity.createStaff(admin, tid, deptId, "st2", "Tech 2").id();
        UUID stR2 = identity.createStaffResource(admin, tid, deptId, stM2, StaffResourceKind.TECHNICIAN).id();
        identity.createStaffAccount(admin, tid, stM2, "staff2", PASS);
        Actor actS2 = identity.authenticate(identity.login(tk, "staff2", PASS).token());

        var eq1 = identity.createEquipment(admin, tid, deptId, "ct1", "CT 1", "ct");
        long eq1V = identity.replaceEquipmentCapabilities(admin, tid, deptId, eq1.id(), eq1.version(), List.of("ct")).version();
        var eq2 = identity.createEquipment(admin, tid, deptId, "ct2", "CT 2", "ct");
        long eq2V = identity.replaceEquipmentCapabilities(admin, tid, deptId, eq2.id(), eq2.version(), List.of("ct")).version();

        var rm1 = identity.createRoom(admin, tid, deptId, "rm1", "Room 1");
        long rm1V = identity.replaceRoomEquipment(admin, tid, deptId, rm1.id(), rm1.version(), List.of(eq1.id())).version();
        var rm2 = identity.createRoom(admin, tid, deptId, "rm2", "Room 2");
        long rm2V = identity.replaceRoomEquipment(admin, tid, deptId, rm2.id(), rm2.version(), List.of(eq1.id(), eq2.id())).version();

        for (LocalDate d : List.of(day.minusDays(1), day, day.plusDays(1))) {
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
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq1.id(), d, "UTC", 100, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq2.id(), d, "UTC", 100, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rm1.id(), d, "UTC", 100, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rm2.id(), d, "UTC", 100, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stR1, d, "UTC", 100, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stR2, d, "UTC", 100, 0, 0);
        }

        // Create 3 exam items first, bind room/staff qualifications, then publish
        ExamItem exAObj = identity.createExamItem(admin, tid, "exa", "Exam exa", "imaging", "");
        ExamItem exBObj = identity.createExamItem(admin, tid, "exb", "Exam exb", "imaging", "");
        ExamItem exTObj = identity.createExamItem(admin, tid, "ext", "Exam ext", "imaging", "");
        UUID exA = exAObj.id(), exB = exBObj.id(), exT = exTObj.id();

        long r1v = db.queryForObject("SELECT version FROM exam_room WHERE tenant_id=? AND id=?", Long.class, tid, rm1.id());
        identity.replaceRoomExamItems(admin, tid, deptId, rm1.id(), r1v, List.of(exA));
        long r2v = db.queryForObject("SELECT version FROM exam_room WHERE tenant_id=? AND id=?", Long.class, tid, rm2.id());
        identity.replaceRoomExamItems(admin, tid, deptId, rm2.id(), r2v, List.of(exB, exT));
        long s1v = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
        identity.replaceStaffQualifications(admin, tid, deptId, stM1, s1v, List.of(exA), List.of(eq1.id()));
        long s2v = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR2);
        identity.replaceStaffQualifications(admin, tid, deptId, stM2, s2v, List.of(exB, exT), List.of(eq1.id(), eq2.id()));

        configureAndPublishExam(admin, tid, exAObj, eq1.id(), rm1.id(), stR1, day, 300);
        configureAndPublishExam(admin, tid, exBObj, eq2.id(), rm2.id(), stR2, day, 300);
        configureAndPublishExam(admin, tid, exTObj, eq1.id(), rm2.id(), stR2, day, 300);

        Instant base = Instant.now().plusSeconds(300).truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        UUID taskA = bookViaHttp(admin, tid, patA, tokA, exA, base, base.plusSeconds(3600));
        UUID taskB = bookViaHttp(admin, tid, patB, tokB, exB, base, base.plusSeconds(3600));
        UUID taskT = bookViaHttp(admin, tid, patC, tokC, exT, base.plusSeconds(2700), base.plusSeconds(6000));

        // Shift A, B, T back by 310s so now is right at A/B's start, leaving 600s gap before T!
        shiftTaskBack(tid, taskA, 310);
        shiftTaskBack(tid, taskB, 310);
        shiftTaskBack(tid, taskT, 310);
        Instant cutoff = base.minusSeconds(310).plusSeconds(3200); // overruns both A (eq1) and B (rm2, stR2) into T!

        fulfillmentService.checkIn(actA, tid, new TaskCommand(taskA, 1L, UUID.randomUUID()));
        fulfillmentService.start(actS1, tid, new TaskCommand(taskA, 2L, UUID.randomUUID()));
        fulfillmentService.checkIn(actB, tid, new TaskCommand(taskB, 1L, UUID.randomUUID()));
        fulfillmentService.start(actS2, tid, new TaskCommand(taskB, 2L, UUID.randomUUID()));

        // 1. Alternating A / B / A / B must NOT bump taskT.version after initial A & B
        var p1 = delayImpactDetector.detectAndMark(tid, taskA, cutoff, null, 20);
        assertTrue(p1.markedTaskIds().contains(taskT), "Task A must impact Task T via eq1");
        var p2 = delayImpactDetector.detectAndMark(tid, taskB, cutoff, null, 20);
        assertTrue(p2.markedTaskIds().contains(taskT), "Task B must impact Task T via rm2/stR2");
        long verAfterAB = db.queryForObject("SELECT version FROM exam_task WHERE tenant_id=? AND id=?", Long.class, tid, taskT);

        delayImpactDetector.detectAndMark(tid, taskA, cutoff, null, 20);
        delayImpactDetector.detectAndMark(tid, taskB, cutoff, null, 20);
        delayImpactDetector.detectAndMark(tid, taskA, cutoff, null, 20);
        delayImpactDetector.detectAndMark(tid, taskB, cutoff, null, 20);
        long verAfterAlternating = db.queryForObject("SELECT version FROM exam_task WHERE tenant_id=? AND id=?", Long.class, tid, taskT);
        assertEquals(verAfterAB, verAfterAlternating,
            "Alternating multi-source A/B/A/B scans must NOT bump exam_task.version");

        // 2. Corrupted frozen rule snapshot must throw explicit RuleSnapshotCorruptedException (NEVER silently default cleanup to 0),
        //    while valid legacy snapshots missing buffer_seconds remain accepted.
        assertThrows(DelayImpactDetector.RuleSnapshotCorruptedException.class,
            () -> DelayImpactDetector.parseFrozenRuleTiming("{\"corrupted\":true}", 1800));
        assertThrows(DelayImpactDetector.RuleSnapshotCorruptedException.class,
            () -> DelayImpactDetector.parseFrozenRuleTiming("{bad json", 1800));
        assertThrows(DelayImpactDetector.RuleSnapshotCorruptedException.class,
            () -> DelayImpactDetector.parseFrozenRuleTiming("{\"offsets\":[{\"resource_kind\":\"EQUIPMENT\",\"after_seconds\":-5}]}", 1800));
        var legacyOk = DelayImpactDetector.parseFrozenRuleTiming(
            "{\"exam\":{\"service_duration_seconds\":1800},\"offsets\":[{\"resource_kind\":\"EQUIPMENT\",\"after_seconds\":300}]}", 1800);
        assertEquals(300, legacyOk.equipmentAfter());
        assertEquals(1800, legacyOk.serviceDurationSeconds());
        // 3. Stale-fence worker in runBoundedScanRound must roll back ENTIRE page (impacts + AT_RISK + outbox + cursor)
        db.update("DELETE FROM exam_task_delay_impact WHERE tenant_id=?", tid);
        db.update("DELETE FROM exam_task_delay_scan WHERE tenant_id=?", tid);
        db.update("DELETE FROM outbox_event WHERE tenant_id=? AND envelope->>'eventType'='DelayImpactDetected'", tid.toString());
        db.update("UPDATE exam_task SET recovery_status='NONE', recovery_reason=NULL, recovery_source_task_id=NULL, recovery_detected_at=NULL WHERE tenant_id=? AND id=?", tid, taskT);
        long verBeforeStale = db.queryForObject("SELECT version FROM exam_task WHERE tenant_id=? AND id=?", Long.class, tid, taskT);
        var summaryStale = delayImpactDetector.runBoundedScanRound(cutoff, 32, 64, 4, (tId, srcId, fence, pgIdx) -> {
            // Simulate another worker stealing the fence on a separate auto-committed connection before conditional advance!
            db.update("UPDATE exam_task_delay_scan SET fence = fence + 1 WHERE tenant_id=? AND source_task_id=?", tId, srcId);
        });
        assertEquals(0, summaryStale.pagesScanned(), "Stale-fence worker must roll back and report 0 pages scanned");
        assertEquals(0, db.queryForObject("SELECT count(*) FROM exam_task_delay_impact WHERE tenant_id=?", Integer.class, tid),
            "Stale-fence rollback must leave zero exam_task_delay_impact rows");
        assertEquals(0, db.queryForObject("SELECT count(*) FROM outbox_event WHERE tenant_id=? AND envelope->>'eventType'='DelayImpactDetected'", Integer.class, tid.toString()),
            "Stale-fence rollback must leave zero DelayImpactDetected outbox rows");
        assertEquals("NONE", db.queryForObject("SELECT recovery_status FROM exam_task WHERE tenant_id=? AND id=?", String.class, tid, taskT),
            "Stale-fence rollback must NOT mark exam_task AT_RISK");
        assertEquals(verBeforeStale, db.queryForObject("SELECT version FROM exam_task WHERE tenant_id=? AND id=?", Long.class, tid, taskT),
            "Stale-fence rollback must NOT bump exam_task.version");

        System.out.println("M6_AUDIT_REMEDIATION_PASS: alternatingVersion=" + verAfterAlternating
            + " corruptedSnapshotRejected=true staleFenceFullRollback=true");
    }

    private void configureAndPublishExam(Actor admin, UUID tid, ExamItem ex, UUID eqId, UUID rmId, UUID stR, LocalDate day, int eqAfter) {
        long v = identity.editExamItemDuration(admin, tid, ex.id(), 1800, ex.version()).version();
        v = identity.replaceExamResourceRequirements(admin, tid, ex.id(), v, 1,
            List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
        v = identity.replaceExamOccupationOffsets(admin, tid, ex.id(), v, List.of(
            new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, eqAfter, 0),
            new OccupationOffset(OccupationResourceKind.STAFF, 0, 0, 0),
            new OccupationOffset(OccupationResourceKind.ROOM, 0, 0, 0),
            new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0, 0))).version();
        v = identity.replaceResourcePolicy(admin, tid, ex.id(), v,
            List.of(new ResourceCombination(UUID.randomUUID(), List.of(eqId), List.of(stR), List.of(rmId))), List.of()).version();
        v = identity.replaceBookingPolicy(admin, tid, ex.id(), v, new BookingRules("UTC", day.minusDays(1), day.plusDays(30),
            0, 86400 * 3650, true, 0, true, 0, true, true, 120, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
        identity.publishExamRule(admin, tid, ex.id(), v, "pub " + ex.code());
    }

    private UUID bookViaHttp(Actor admin, UUID tid, UUID patId, String tok, UUID exId, Instant s, Instant e) {
        UUID oid = UUID.randomUUID(), iid = UUID.randomUUID();
        identity.createExamOrder(admin, tid, oid, patId, List.of(new OrderItemInput(iid, exId, List.of())));
        var pr = postJson("/api/tenants/" + tid + "/exam-orders/" + oid + "/plans", tok, null,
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
        UUID apptId = UUID.fromString(cr.getBody().path("appointmentId").asText());
        return db.queryForObject("SELECT id FROM exam_task WHERE tenant_id=? AND appointment_id=? LIMIT 1", UUID.class, tid, apptId);
    }

    private void shiftTaskBack(UUID tenantId, UUID taskId, long secondsBack) {
        var row = db.queryForMap("SELECT hold_id, item_id FROM exam_task WHERE tenant_id=? AND id=?", tenantId, taskId);
        UUID holdId = (UUID) row.get("hold_id"), itemId = (UUID) row.get("item_id");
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

    private ResponseEntity<JsonNode> postJson(String path, String token, String idemKey, Object body) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) headers.setBearerAuth(token);
        if (idemKey != null) headers.set("Idempotency-Key", idemKey);
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
    }
}
