package com.medslot.server.waitlist;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService.OrderItemInput;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.identity.IdentityService.CalendarResourceKind;
import com.medslot.infrastructure.identity.IdentityService.CalendarWindow;
import com.medslot.infrastructure.identity.IdentityService.EquipmentNeed;
import com.medslot.infrastructure.identity.IdentityService.ExamItem;
import com.medslot.infrastructure.identity.IdentityService.OccupationOffset;
import com.medslot.infrastructure.identity.IdentityService.OccupationResourceKind;
import com.medslot.infrastructure.identity.IdentityService.ResourceCombination;
import com.medslot.infrastructure.identity.IdentityService.StaffNeed;
import com.medslot.infrastructure.identity.IdentityService.StaffResourceKind;
import com.medslot.infrastructure.identity.ResourceConfiguration.BookingRules;
import com.medslot.infrastructure.identity.ResourceConfiguration.ConsumableNeed;
import com.medslot.infrastructure.identity.ResourceConfiguration.QuotaResourceKind;
import com.medslot.infrastructure.identity.ResourceConfiguration.WaitlistOrder;
import com.medslot.server.booking.BookingConfiguration.HoldExpirySweeper;
import com.medslot.server.waitlist.WaitlistConfiguration.WaitlistBackgroundWorker;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * D-M05-01 §7 Application-Driven WaitlistBackgroundWorker IT:
 * Proves that on real Spring Boot startup with RabbitMQ enabled, cancelling an appointment via HTTP
 * automatically publishes ResourcesReleased -> RabbitMQ -> Inbox -> waitlist_work -> fenced worker matching
 * -> exclusive timed offer -> patient GET & ACCEPT -> CONFIRMED appointment, with ZERO manual poll calls,
 * and clean thread termination on stopAndAwait().
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties="medslot.notice.worker.enabled=false")
@ActiveProfiles("identity")
class AppDrivenWaitlistWorkerIT {
    private static final String SCHEMA = "d05_01_appwl_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private static final String PREFIX = "ms.wlapp." + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private static final String PASS = "Str0ng!Pass1";

    @Autowired TestRestTemplate http;
    @Autowired IdentityService identity;
    @Autowired WaitlistBackgroundWorker waitlistWorker;
    @Autowired HoldExpirySweeper holdSweeper;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        String rawDbUrl = System.getenv("MEDSLOT_DB_URL");
        String dbUrl = (rawDbUrl == null || rawDbUrl.isBlank())
            ? System.getenv().getOrDefault("MEDSLOT_PG_URL", "jdbc:postgresql://127.0.0.1:55432/medslot") : rawDbUrl;
        String dbUser = System.getenv().getOrDefault("MEDSLOT_DB_USER", System.getenv().getOrDefault("MEDSLOT_PG_USER", "medslot"));
        String dbPass = System.getenv().getOrDefault("MEDSLOT_DB_PASSWORD", System.getenv().getOrDefault("MEDSLOT_PG_PASSWORD", ""));
        String mqPass = System.getenv().getOrDefault("MEDSLOT_MQ_PASSWORD", "");
        r.add("medslot.db.url", () -> dbUrl == null ? "jdbc:postgresql://127.0.0.1:55432/medslot" : dbUrl);
        r.add("medslot.db.user", () -> dbUser);
        r.add("medslot.db.password", () -> dbPass);
        r.add("medslot.db.schema", () -> SCHEMA);
        r.add("medslot.booking.expiry-sweep-initial-ms", () -> "600000");
        r.add("medslot.booking.expiry-sweep-ms", () -> "600000");
        r.add("medslot.waitlist.worker.enabled", () -> "true");
        r.add("medslot.waitlist.worker.queue-prefix", () -> PREFIX);
        r.add("medslot.waitlist.worker.tick-ms", () -> "150");
        r.add("medslot.mq.host", () -> System.getenv().getOrDefault("MEDSLOT_MQ_HOST", "127.0.0.1"));
        r.add("medslot.mq.port", () -> System.getenv().getOrDefault("MEDSLOT_MQ_PORT", "55672"));
        r.add("medslot.mq.user", () -> System.getenv().getOrDefault("MEDSLOT_MQ_USER", "medslot"));
        r.add("medslot.mq.password", () -> mqPass);
    }

    @AfterAll
    static void cleanupSchema() {
        try {
            var ds = DatabaseMigrations.environmentDataSource();
            new JdbcTemplate(ds).execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    @AfterEach
    void stopWorkers() {
        waitlistWorker.stopAndAwait();
        holdSweeper.stopAndAwait();
    }

    @Test
    void appDrivenCancelTriggersRabbitMqWaitlistOfferAcceptAndCleanShutdown() throws Exception {
        assumeTrue("true".equalsIgnoreCase(System.getProperty("medslot.mq.it", "false")), "Requires -Dmedslot.mq.it=true");
        String mqPass = System.getenv("MEDSLOT_MQ_PASSWORD");
        assumeTrue(mqPass != null && !mqPass.isBlank(), "Requires MEDSLOT_MQ_PASSWORD");

        LocalDate day = LocalDate.of(2030, 12, 10);
        Instant ds0 = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant slotStart = ds0.plusSeconds(9 * 3600);
        Instant slotMid = slotStart.plusSeconds(1800);
        Instant slotEnd = slotMid.plusSeconds(1800);

        String tk = "appwl-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tenantId = identity.bootstrap(tk, "App WL Tenant", "admin", PASS).id();
        Actor admin = identity.authenticate(identity.login(tk, "admin", PASS).token());
        UUID deptId = identity.createDepartment(admin, tenantId, "rad", "Radiology").id();

        UUID patA = identity.createPatient(admin, tenantId, "pa", "Patient A").id();
        identity.createPatientAccount(admin, tenantId, patA, "pata", PASS);
        String tokA = identity.login(tk, "pata", PASS).token();

        UUID patB = identity.createPatient(admin, tenantId, "pb", "Patient B").id();
        identity.createPatientAccount(admin, tenantId, patB, "patb", PASS);
        String tokB = identity.login(tk, "patb", PASS).token();

        UUID patC = identity.createPatient(admin, tenantId, "pc", "Patient C").id();
        identity.createPatientAccount(admin, tenantId, patC, "patc", PASS);
        String tokC = identity.login(tk, "patc", PASS).token();

        UUID stM = identity.createStaff(admin, tenantId, deptId, "st1", "Tech 1").id();
        UUID stR = identity.createStaffResource(admin, tenantId, deptId, stM, StaffResourceKind.TECHNICIAN).id();
        var eq = identity.createEquipment(admin, tenantId, deptId, "ct1", "CT 1", "ct");
        long eqV = identity.replaceEquipmentCapabilities(admin, tenantId, deptId, eq.id(), eq.version(), List.of("ct")).version();
        identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.EQUIPMENT, eq.id(), day, eqV, "UTC",
            List.of(new CalendarWindow(slotStart, slotEnd)), List.of());

        var rm = identity.createRoom(admin, tenantId, deptId, "rm1", "Room 1");
        long rmV = identity.replaceRoomEquipment(admin, tenantId, deptId, rm.id(), rm.version(), List.of(eq.id())).version();
        rmV = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.ROOM, rm.id(), day, rmV, "UTC",
            List.of(new CalendarWindow(slotStart, slotEnd)), List.of()).version();

        long stV = identity.staffResource(admin, tenantId, deptId, stM).version();
        stV = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.STAFF, stR, day, stV, "UTC",
            List.of(new CalendarWindow(slotStart, slotEnd)), List.of()).version();

        ExamItem ex = identity.createExamItem(admin, tenantId, "ex1", "CT Scan", "imaging", "");
        identity.replaceRoomExamItems(admin, tenantId, deptId, rm.id(), rmV, List.of(ex.id()));
        identity.replaceStaffQualifications(admin, tenantId, deptId, stM, stV, List.of(ex.id()), List.of(eq.id()));
        var cons = identity.createConsumable(admin, tenantId, UUID.randomUUID(), deptId, "dye1", "Dye", "ml", 10);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.EQUIPMENT, eq.id(), day, "UTC", 10, 0, 0);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.ROOM, rm.id(), day, "UTC", 10, 0, 0);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.STAFF, stR, day, "UTC", 10, 0, 0);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.CONSUMABLE, cons.id(), day, "UTC", 10, 0, 0);

        long v = identity.editExamItemDuration(admin, tenantId, ex.id(), 1800, ex.version()).version();
        v = identity.replaceExamResourceRequirements(admin, tenantId, ex.id(), v, 1,
            List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
        v = identity.replaceExamOccupationOffsets(admin, tenantId, ex.id(), v, List.of(
            new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0),
            new OccupationOffset(OccupationResourceKind.STAFF, 0, 0),
            new OccupationOffset(OccupationResourceKind.ROOM, 0, 0),
            new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0))).version();
        v = identity.replaceResourcePolicy(admin, tenantId, ex.id(), v,
            List.of(new ResourceCombination(UUID.randomUUID(), List.of(eq.id()), List.of(stR), List.of(rm.id()))), List.of()).version();
        v = identity.replaceBookingPolicy(admin, tenantId, ex.id(), v, new BookingRules("UTC", day, day,
            0, 86400 * 3650, true, 0, true, 0, true, true, 120, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
        v = identity.replaceExamConsumables(admin, tenantId, ex.id(), v, List.of(new ConsumableNeed(cons.id(), 1))).version();
        identity.publishExamRule(admin, tenantId, ex.id(), v, "WL App Driven");

        // 1. Patient A books [09:00, 09:30), Patient B books [09:30, 10:00)
        UUID ordA = UUID.randomUUID();
        identity.createExamOrder(admin, tenantId, ordA, patA, List.of(new OrderItemInput(UUID.randomUUID(), ex.id(), List.of())));
        var pA = postJson("/api/tenants/" + tenantId + "/exam-orders/" + ordA + "/plans", tokA, null,
            Map.of("expectedRevision", 1, "windowStart", slotStart.toString(), "windowEnd", slotMid.toString(), "topK", 1));
        assertEquals(200, pA.getStatusCode().value());
        JsonNode p0 = pA.getBody().path("plans").get(0);
        var hA = postJson("/api/tenants/" + tenantId + "/holds", tokA, UUID.randomUUID().toString(),
            Map.of("planId", p0.path("planId").asText(), "planDigest", p0.path("planDigest").asText()));
        assertEquals(201, hA.getStatusCode().value());
        var cA = postJson("/api/tenants/" + tenantId + "/holds/" + hA.getBody().path("holdId").asText() + "/confirm", tokA, UUID.randomUUID().toString(),
            Map.of("expectedHoldVersion", 1, "planDigest", p0.path("planDigest").asText()));
        assertEquals(201, cA.getStatusCode().value());
        String apptA = cA.getBody().path("appointmentId").asText();

        UUID ordB = UUID.randomUUID();
        UUID itemB = UUID.randomUUID();
        identity.createExamOrder(admin, tenantId, ordB, patB, List.of(new OrderItemInput(itemB, ex.id(), List.of())));
        var pB = postJson("/api/tenants/" + tenantId + "/exam-orders/" + ordB + "/plans", tokB, null,
            Map.of("expectedRevision", 1, "windowStart", slotMid.toString(), "windowEnd", slotEnd.toString(), "topK", 1));
        assertEquals(200, pB.getStatusCode().value());
        JsonNode pB0 = pB.getBody().path("plans").get(0);
        var hB = postJson("/api/tenants/" + tenantId + "/holds", tokB, UUID.randomUUID().toString(),
            Map.of("planId", pB0.path("planId").asText(), "planDigest", pB0.path("planDigest").asText()));
        assertEquals(201, hB.getStatusCode().value());
        var cB = postJson("/api/tenants/" + tenantId + "/holds/" + hB.getBody().path("holdId").asText() + "/confirm", tokB, UUID.randomUUID().toString(),
            Map.of("expectedHoldVersion", 1, "planDigest", pB0.path("planDigest").asText()));
        assertEquals(201, cB.getStatusCode().value());
        String apptB = cB.getBody().path("appointmentId").asText();

        // 2. Patient B registers CHANGE(EARLIER) wanting [09:00, 10:00); Patient C registers NEW wanting [09:30, 10:00)
        var wlRegB = postJson("/api/tenants/" + tenantId + "/waitlist/entries", tokB, UUID.randomUUID().toString(),
            Map.of("orderId", ordB.toString(), "orderRevision", 1, "mode", "CHANGE",
                "appointmentId", apptB, "expectedAppointmentVersion", 1,
                "targetItemIds", List.of(itemB.toString()), "improvementMode", "EARLIER",
                "noticeSeconds", 0, "allowSubstitution", false,
                "itemConditions", List.of(Map.of("itemId", itemB.toString(), "earliestDate", day.toString(), "latestDate", day.toString(),
                    "allowedWindows", List.of(Map.of("start", slotStart.toString(), "end", slotEnd.toString()))))));
        assertEquals(201, wlRegB.getStatusCode().value(), "wlRegB=" + wlRegB.getBody());
        String entryIdB = wlRegB.getBody().path("entryId").asText();

        UUID ordC = UUID.randomUUID();
        UUID itemC = UUID.randomUUID();
        identity.createExamOrder(admin, tenantId, ordC, patC, List.of(new OrderItemInput(itemC, ex.id(), List.of())));
        var wlRegC = postJson("/api/tenants/" + tenantId + "/waitlist/entries", tokC, UUID.randomUUID().toString(),
            Map.of("orderId", ordC.toString(), "orderRevision", 1, "mode", "NEW", "noticeSeconds", 0, "allowSubstitution", false,
                "itemConditions", List.of(Map.of("itemId", itemC.toString(), "earliestDate", day.toString(), "latestDate", day.toString(),
                    "allowedWindows", List.of(Map.of("start", slotMid.toString(), "end", slotEnd.toString()))))));
        assertEquals(201, wlRegC.getStatusCode().value(), "wlRegC=" + wlRegC.getBody());
        String entryIdC = wlRegC.getBody().path("entryId").asText();

        // 3. Patient A cancels via HTTP -> WaitlistBackgroundWorker AUTOMATICALLY publishes/consumes/matches B (CHANGE)!
        var cpCancel = postJson("/api/tenants/" + tenantId + "/appointments/" + apptA + "/change-plans", tokA, null,
            Map.of("action", "CANCEL", "expectedVersion", 1, "reason", "app-driven waitlist trigger"));
        assertEquals(200, cpCancel.getStatusCode().value());
        JsonNode pc0 = cpCancel.getBody().path("plans").get(0);
        var cancelResp = postJson("/api/tenants/" + tenantId + "/appointments/" + apptA + "/cancel", tokA, UUID.randomUUID().toString(),
            Map.of("planId", pc0.path("planId").asText(), "planDigest", pc0.path("planDigest").asText(), "expectedVersion", 1));
        assertEquals(200, cancelResp.getStatusCode().value());

        // 4. Poll GET /waitlist/entries/{entryIdB} until application-driven worker automatically issues CHANGE offer
        JsonNode offerB = null;
        long deadline = System.currentTimeMillis() + 15_000L;
        while (System.currentTimeMillis() < deadline) {
            var detail = getJson("/api/tenants/" + tenantId + "/waitlist/entries/" + entryIdB, tokB);
            assertEquals(200, detail.getStatusCode().value());
            if (!detail.getBody().path("activeOffer").isMissingNode() && !detail.getBody().path("activeOffer").isNull()) {
                offerB = detail.getBody().path("activeOffer");
                break;
            }
            Thread.sleep(150);
        }
        assertNotNull(offerB, "Application-driven worker must automatically issue CHANGE offer to B");
        assertEquals("CHANGE", offerB.path("offerMode").asText());

        var notices=new com.medslot.infrastructure.notification.PatientNotificationService(identity.dataSource(),identity);
        var noticeDb=new JdbcTemplate(identity.dataSource());
        var priority=notices.jobs().claim("notice-priority",2);
        assertEquals(2,priority.size());
        assertEquals(1,priority.stream().filter(c->"WaitlistOfferCreated".equals(noticeDb.queryForObject("SELECT kind FROM notification_job WHERE tenant_id=? AND event_id=?",String.class,c.tenantId(),c.eventId()))).count(),"one ordinary slot plus the live invitation, ahead of older ordinary backlog");
        for(var claim:priority)notices.execute(claim);
        while(notices.drain("waitlist-notice")>0){}
        assertEquals(1,noticeDb.queryForObject("SELECT count(*) FROM patient_notification WHERE tenant_id=? AND patient_id=? AND topic_id=? AND kind='WAITLIST_INVITATION'",Integer.class,tenantId,patB,UUID.fromString(offerB.path("offerId").asText())));

        // 5. Patient B accepts CHANGE offer -> moves to [09:00, 09:30) and frees [09:30, 10:00) in SAME chain!
        var acceptB = postJson("/api/tenants/" + tenantId + "/waitlist/offers/" + offerB.path("offerId").asText() + "/accept",
            tokB, UUID.randomUUID().toString(), Map.of("expectedVersion", 1, "planDigest", offerB.path("planDigest").asText()));
        assertEquals(200, acceptB.getStatusCode().value(), "acceptB=" + acceptB.getBody());
        assertEquals(apptB, acceptB.getBody().path("appointmentId").asText());
        assertEquals(2L, acceptB.getBody().path("appointmentVersion").asLong());

        // 6. Poll GET /waitlist/entries/{entryIdC} until application-driven worker automatically chains NEW offer to C!
        JsonNode offerC = null;
        long deadlineC = System.currentTimeMillis() + 15_000L;
        while (System.currentTimeMillis() < deadlineC) {
            var detail = getJson("/api/tenants/" + tenantId + "/waitlist/entries/" + entryIdC, tokC);
            assertEquals(200, detail.getStatusCode().value());
            if (!detail.getBody().path("activeOffer").isMissingNode() && !detail.getBody().path("activeOffer").isNull()) {
                offerC = detail.getBody().path("activeOffer");
                break;
            }
            Thread.sleep(150);
        }
        assertNotNull(offerC, "Application-driven worker must automatically chain NEW offer to C after B accepts!");
        assertEquals("NEW", offerC.path("offerMode").asText());
        assertEquals(offerB.path("chainId").asText(), offerC.path("chainId").asText(), "B and C must share the exact same chain_id!");

        while(notices.drain("waitlist-notice")>0){}
        assertEquals(1,noticeDb.queryForObject("SELECT count(*) FROM patient_notification WHERE tenant_id=? AND patient_id=? AND topic_id=? AND kind='WAITLIST_INVITATION'",Integer.class,tenantId,patC,UUID.fromString(offerC.path("offerId").asText())));
        System.out.println("NOTICE_NEW_CHANGE_INVITATIONS_PASS");
        // 7. Patient C accepts NEW offer -> CONFIRMED appointment!
        var acceptC = postJson("/api/tenants/" + tenantId + "/waitlist/offers/" + offerC.path("offerId").asText() + "/accept",
            tokC, UUID.randomUUID().toString(), Map.of("expectedVersion", 1, "planDigest", offerC.path("planDigest").asText()));
        assertEquals(200, acceptC.getStatusCode().value(), "acceptC=" + acceptC.getBody());
        assertEquals("ACCEPTED", acceptC.getBody().path("offerState").asText());
        assertEquals("FULFILLED", acceptC.getBody().path("entryState").asText());
        assertEquals("CONFIRMED", acceptC.getBody().path("appointmentStatus").asText());

        // 8. Stop worker cleanly and verify zero leftover threads
        waitlistWorker.stopAndAwait();
        assertTrue(waitlistWorker.isThreadTerminated(), "WaitlistBackgroundWorker thread must terminate cleanly");
        assertTrue(waitlistWorker.publishedCount() >= 1);
        assertTrue(waitlistWorker.consumedApplied() >= 1);
        assertTrue(waitlistWorker.offersCreated() >= 2);
        assertEquals(0L, waitlistWorker.brokerErrors());
        System.out.printf("D05_02_APP_CHAIN_ABC_EVIDENCE: published=%d consumed=%d works=%d offers=%d brokerErrors=%d terminated=%s%n",
            waitlistWorker.publishedCount(), waitlistWorker.consumedApplied(),
            waitlistWorker.worksCompleted(), waitlistWorker.offersCreated(),
            waitlistWorker.brokerErrors(), waitlistWorker.isThreadTerminated());
    }

    private ResponseEntity<JsonNode> postJson(String url, String token, String idemKey, Object body) {
        var h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) h.setBearerAuth(token);
        if (idemKey != null) h.set("Idempotency-Key", idemKey);
        return http.exchange(url, HttpMethod.POST, new HttpEntity<>(body, h), JsonNode.class);
    }

    private ResponseEntity<JsonNode> getJson(String url, String token) {
        var h = new HttpHeaders();
        if (token != null) h.setBearerAuth(token);
        return http.exchange(url, HttpMethod.GET, new HttpEntity<>(h), JsonNode.class);
    }
}
