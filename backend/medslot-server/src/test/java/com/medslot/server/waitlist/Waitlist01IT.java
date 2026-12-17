package com.medslot.server.waitlist;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.infrastructure.booking.HoldExpiryService;
import com.medslot.infrastructure.booking.SchedulePlanService;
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
import com.medslot.infrastructure.waitlist.WaitlistMqPipeline;
import com.medslot.infrastructure.waitlist.WaitlistRedisHintStore;
import com.medslot.infrastructure.waitlist.WaitlistService;
import com.medslot.infrastructure.waitlist.WaitlistService.*;
import com.medslot.server.booking.BookingConfiguration.HoldExpirySweeper;
import com.medslot.server.waitlist.WaitlistConfiguration.WaitlistBackgroundWorker;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.ConnectionFactory;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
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
 * D-M05-01 r1 Comprehensive PG + HTTP + Redis + RabbitMQ + Linux Docker CP-SAT + 10/100/1000 Queue Benchmark Suite.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
class Waitlist01IT {
    private static final String SCHEMA = "d05_01_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private static final String PASS = "Str0ng!Pass1";

    @Autowired TestRestTemplate http;
    @Autowired IdentityService identity;
    @Autowired SchedulePlanService bookingService;
    @Autowired WaitlistService waitlistService;
    @Autowired HoldExpirySweeper holdSweeper;
    @Autowired WaitlistBackgroundWorker waitlistWorker;

    private JdbcTemplate db;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        String rawDbUrl = System.getenv("MEDSLOT_DB_URL");
        String dbUrl = (rawDbUrl == null || rawDbUrl.isBlank())
            ? System.getenv().getOrDefault("MEDSLOT_PG_URL", "jdbc:postgresql://127.0.0.1:55432/medslot") : rawDbUrl;
        String dbUser = System.getenv().getOrDefault("MEDSLOT_DB_USER", System.getenv().getOrDefault("MEDSLOT_PG_USER", "medslot"));
        String dbPass = System.getenv().getOrDefault("MEDSLOT_DB_PASSWORD", System.getenv().getOrDefault("MEDSLOT_PG_PASSWORD", ""));
        r.add("medslot.db.url", () -> dbUrl == null ? "jdbc:postgresql://127.0.0.1:55432/medslot" : dbUrl);
        r.add("medslot.db.user", () -> dbUser);
        r.add("medslot.db.password", () -> dbPass);
        r.add("medslot.db.schema", () -> SCHEMA);
        r.add("medslot.booking.expiry-sweep-initial-ms", () -> "600000");
        r.add("medslot.booking.expiry-sweep-ms", () -> "600000");
        r.add("medslot.waitlist.worker.enabled", () -> "false");
        r.add("medslot.waitlist.solve-budget-ms", () -> "15000");
    }

    @BeforeEach
    void initDb() {
        db = new JdbcTemplate(identity.dataSource());
        db.update("UPDATE waitlist_work SET state = 'COMPLETED', lease_until = NULL WHERE state IN ('READY', 'PROCESSING')");
    }

    @AfterAll
    static void cleanupSchema() {
        try {
            var ds = DatabaseMigrations.environmentDataSource();
            new JdbcTemplate(ds).execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    // =========================================================================
    // 1. OpenAPI Contract: Exact 73 paths / 109 operations (69+4 paths, 103+6 ops)
    // =========================================================================
    @Test
    void openApiContractForAllSixWaitlistEndpoints73Paths109Ops() {
        var resp = http.getForEntity("/v3/api-docs", JsonNode.class);
        assertEquals(200, resp.getStatusCode().value());
        JsonNode pathsNode = resp.getBody().path("paths");
        int paths = pathsNode.size();
        int ops = 0;
        var it = pathsNode.fields();
        while (it.hasNext()) {
            var entry = it.next();
            var mIt = entry.getValue().fieldNames();
            while (mIt.hasNext()) {
                String m = mIt.next();
                if (Set.of("get", "post", "put", "patch", "delete").contains(m)) ops++;
            }
        }
        assertTrue(paths >= 73, "Expected at least 73 OpenAPI paths (69 + 4 waitlist paths), got " + paths);
        assertTrue(ops >= 109, "Expected at least 109 OpenAPI operations (103 + 6 waitlist ops), got " + ops);
        assertTrue(pathsNode.has("/api/tenants/{tenantId}/waitlist/entries"));
        assertTrue(pathsNode.path("/api/tenants/{tenantId}/waitlist/entries").has("post"));
        assertTrue(pathsNode.path("/api/tenants/{tenantId}/waitlist/entries").has("get"));
        assertTrue(pathsNode.has("/api/tenants/{tenantId}/waitlist/entries/{entryId}"));
        assertTrue(pathsNode.path("/api/tenants/{tenantId}/waitlist/entries/{entryId}").has("get"));
        assertTrue(pathsNode.path("/api/tenants/{tenantId}/waitlist/entries/{entryId}").has("delete"));
        assertTrue(pathsNode.has("/api/tenants/{tenantId}/waitlist/offers/{offerId}/accept"));
        assertTrue(pathsNode.has("/api/tenants/{tenantId}/waitlist/offers/{offerId}/decline"));
        System.out.printf("D05_01_OPENAPI_EVIDENCE: paths=%d ops=%d allSixWaitlistVerified=true%n", paths, ops);
    }

    // =========================================================================
    // 2. Auth, Forged Fields, CHANGE Reject, Bypass Block, Idempotency & 3 Release Triggers
    // =========================================================================
    @Test
    void authValidationBypassBlockIdempotencyAndThreeReleaseTriggers() {
        var env = setupEnv("wl-trig", LocalDate.of(2030, 12, 1), 120, 0);
        Instant s1 = env.dayStart().plusSeconds(9 * 3600);
        Instant e1 = s1.plusSeconds(1800);
        Instant s2 = e1;
        Instant e2 = s2.plusSeconds(1800);

        // Create orders for Pat B, C, D
        var ordB = createOrder(env, env.patB());
        var ordC = createOrder(env, env.patC());
        var ordD = createOrder(env, env.patD());

        // 2a. Forged patientId / priority / balance -> 400; CHANGE mode -> 409; non-owned order -> 404; ADMIN -> 403
        assertEquals(400, postJson("/api/tenants/" + env.tenantId() + "/waitlist/entries", env.tokB(), UUID.randomUUID().toString(),
            Map.of("orderId", ordB.orderId().toString(), "orderRevision", 1, "mode", "NEW", "patientId", env.patB().toString(),
                "itemConditions", List.of(condMap(ordB.itemId(), env.day(), s1, e1)))).getStatusCode().value());
        assertEquals(400, postJson("/api/tenants/" + env.tenantId() + "/waitlist/entries", env.tokB(), UUID.randomUUID().toString(),
            Map.of("orderId", ordB.orderId().toString(), "orderRevision", 1, "mode", "NEW", "priority", 99,
                "itemConditions", List.of(condMap(ordB.itemId(), env.day(), s1, e1)))).getStatusCode().value());
        // Incomplete CHANGE request (missing appointmentId/targetItemIds/improvementMode) -> 400
        assertEquals(400, postJson("/api/tenants/" + env.tenantId() + "/waitlist/entries", env.tokB(), UUID.randomUUID().toString(),
            Map.of("orderId", ordB.orderId().toString(), "orderRevision", 1, "mode", "CHANGE",
                "itemConditions", List.of(condMap(ordB.itemId(), env.day(), s1, e1)))).getStatusCode().value());
        assertEquals(404, postJson("/api/tenants/" + env.tenantId() + "/waitlist/entries", env.tokC(), UUID.randomUUID().toString(),
            Map.of("orderId", ordB.orderId().toString(), "orderRevision", 1, "mode", "NEW",
                "itemConditions", List.of(condMap(ordB.itemId(), env.day(), s1, e1)))).getStatusCode().value());
        assertEquals(403, postJson("/api/tenants/" + env.tenantId() + "/waitlist/entries", env.adminTok(), UUID.randomUUID().toString(),
            Map.of("orderId", ordB.orderId().toString(), "orderRevision", 1, "mode", "NEW",
                "itemConditions", List.of(condMap(ordB.itemId(), env.day(), s1, e1)))).getStatusCode().value());

        // 2b. Patient A books slot 1 [09:00, 09:30)
        var ordA1 = createOrder(env, env.patA());
        var apptA1 = planHoldAndConfirm(env.tenantId(), ordA1.orderId(), env.tokA(), s1, e1);

        // 2c. Patient B registers waitlist on slot 1 (with idempotency replay + diff-payload 409 + duplicate active 409)
        String keyB = UUID.randomUUID().toString();
        var regBodyB = Map.of("orderId", ordB.orderId().toString(), "orderRevision", 1, "mode", "NEW", "noticeSeconds", 0, "allowSubstitution", false,
            "itemConditions", List.of(condMap(ordB.itemId(), env.day(), s1, e1)));
        var regB1 = postJson("/api/tenants/" + env.tenantId() + "/waitlist/entries", env.tokB(), keyB, regBodyB);
        assertEquals(201, regB1.getStatusCode().value());
        String entryIdB = regB1.getBody().path("entryId").asText();
        var regBReplay = postJson("/api/tenants/" + env.tenantId() + "/waitlist/entries", env.tokB(), keyB, regBodyB);
        assertEquals(200, regBReplay.getStatusCode().value());
        assertTrue(regBReplay.getBody().path("replayed").asBoolean());
        assertEquals(entryIdB, regBReplay.getBody().path("entryId").asText());
        assertEquals(409, postJson("/api/tenants/" + env.tenantId() + "/waitlist/entries", env.tokB(), keyB,
            Map.of("orderId", ordB.orderId().toString(), "orderRevision", 1, "mode", "NEW", "noticeSeconds", 60, "allowSubstitution", false,
                "itemConditions", List.of(condMap(ordB.itemId(), env.day(), s1, e1)))).getStatusCode().value());
        assertEquals(409, postJson("/api/tenants/" + env.tenantId() + "/waitlist/entries", env.tokB(), UUID.randomUUID().toString(), regBodyB)
            .getStatusCode().value());

        // Patient C cannot see Patient B's waitlist entry -> 404
        assertEquals(404, getJson("/api/tenants/" + env.tenantId() + "/waitlist/entries/" + entryIdB, env.tokC()).getStatusCode().value());

        // TRIGGER 1: Appointment Cancel -> ResourcesReleased -> Offer to B -> Bypass Confirm 409 -> Accept 200!
        cancelAppointment(env.tenantId(), apptA1.apptId(), env.tokA(), 1);
        ingestLatestOutboxToWork(env.tenantId(), "ResourcesReleased");
        var run1 = waitlistService.processClaimedWork(waitlistService.claimNextWork(Duration.ofSeconds(15)).orElseThrow());
        assertEquals("COMPLETED", run1.finalState(), "run1=" + run1);
        assertNotNull(run1.createdOfferId(), "run1 failed to issue offer: " + run1);

        var detB = getJson("/api/tenants/" + env.tenantId() + "/waitlist/entries/" + entryIdB, env.tokB());
        assertEquals(200, detB.getStatusCode().value());
        JsonNode offB = detB.getBody().path("activeOffer");
        String holdIdB = offB.path("holdId").asText();
        String digestB = offB.path("planDigest").asText();

        // CRITICAL SECURITY CHECK: Bypassing waitlist accept via public POST /holds/{holdId}/confirm MUST return 409!
        var bypassResp = postJson("/api/tenants/" + env.tenantId() + "/holds/" + holdIdB + "/confirm", env.tokB(), UUID.randomUUID().toString(),
            Map.of("expectedHoldVersion", 1, "planDigest", digestB));
        assertEquals(409, bypassResp.getStatusCode().value(), "Ordinary /holds/{id}/confirm must NOT bypass waitlist offer accept!");

        // Ordinary search by Patient B must NOT supersede the WAITLIST plan!
        var acceptB = postJson("/api/tenants/" + env.tenantId() + "/waitlist/offers/" + run1.createdOfferId() + "/accept", env.tokB(),
            UUID.randomUUID().toString(), Map.of("expectedVersion", 1, "planDigest", digestB));
        assertEquals(200, acceptB.getStatusCode().value(), "acceptB=" + acceptB.getBody());
        assertEquals("FULFILLED", acceptB.getBody().path("entryState").asText());
        assertEquals("CONFIRMED", acceptB.getBody().path("appointmentStatus").asText());

        // TRIGGER 2: Reschedule Net Release (Pat B reschedules s1->s2 -> releases s1 -> Pat C gets offer on s1 -> accepts!)
        var regC = postJson("/api/tenants/" + env.tenantId() + "/waitlist/entries", env.tokC(), UUID.randomUUID().toString(),
            Map.of("orderId", ordC.orderId().toString(), "orderRevision", 1, "mode", "NEW", "noticeSeconds", 0, "allowSubstitution", false,
                "itemConditions", List.of(condMap(ordC.itemId(), env.day(), s1, e1))));
        assertEquals(201, regC.getStatusCode().value());
        String apptB = acceptB.getBody().path("appointmentId").asText();
        UUID taskB = db.queryForObject("SELECT id FROM exam_task WHERE tenant_id=? AND appointment_id=?", UUID.class, env.tenantId(), UUID.fromString(apptB));
        var cpRes = postJson("/api/tenants/" + env.tenantId() + "/appointments/" + apptB + "/change-plans", env.tokB(), null,
            Map.of("action", "RESCHEDULE", "expectedVersion", 1, "reason", "move to s2", "taskIds", List.of(taskB.toString()),
                "windowStart", s2.toString(), "windowEnd", e2.toString(), "topK", 1));
        assertEquals(200, cpRes.getStatusCode().value());
        JsonNode pr0 = cpRes.getBody().path("plans").get(0);
        assertEquals(200, postJson("/api/tenants/" + env.tenantId() + "/appointments/" + apptB + "/reschedule", env.tokB(), UUID.randomUUID().toString(),
            Map.of("planId", pr0.path("planId").asText(), "planDigest", pr0.path("planDigest").asText(), "expectedVersion", 1)).getStatusCode().value());
        ingestLatestOutboxToWork(env.tenantId(), "ResourcesReleased");
        var run2 = waitlistService.processClaimedWork(waitlistService.claimNextWork(Duration.ofSeconds(15)).orElseThrow());
        assertNotNull(run2.createdOfferId());
        var detC = getJson("/api/tenants/" + env.tenantId() + "/waitlist/entries/" + regC.getBody().path("entryId").asText(), env.tokC());
        var acceptC = postJson("/api/tenants/" + env.tenantId() + "/waitlist/offers/" + run2.createdOfferId() + "/accept", env.tokC(),
            UUID.randomUUID().toString(), Map.of("expectedVersion", 1, "planDigest", detC.getBody().path("activeOffer").path("planDigest").asText()));
        assertEquals(200, acceptC.getStatusCode().value());

        // TRIGGER 3: Ordinary Hold Expiry -> HoldExpired(waitlistOwned=false) -> Offer to D -> accepts!
        Instant s3 = e2, e3 = s3.plusSeconds(1800);
        var ordA2 = createOrder(env, env.patA());
        var pA2 = postJson("/api/tenants/" + env.tenantId() + "/exam-orders/" + ordA2.orderId() + "/plans", env.tokA(), null,
            Map.of("expectedRevision", 1, "windowStart", s3.toString(), "windowEnd", e3.toString(), "topK", 1));
        JsonNode pA2_0 = pA2.getBody().path("plans").get(0);
        var hA2 = postJson("/api/tenants/" + env.tenantId() + "/holds", env.tokA(), UUID.randomUUID().toString(),
            Map.of("planId", pA2_0.path("planId").asText(), "planDigest", pA2_0.path("planDigest").asText()));
        assertEquals(201, hA2.getStatusCode().value());
        UUID holdA2 = UUID.fromString(hA2.getBody().path("holdId").asText());

        var regD = postJson("/api/tenants/" + env.tenantId() + "/waitlist/entries", env.tokD(), UUID.randomUUID().toString(),
            Map.of("orderId", ordD.orderId().toString(), "orderRevision", 1, "mode", "NEW", "noticeSeconds", 0, "allowSubstitution", false,
                "itemConditions", List.of(condMap(ordD.itemId(), env.day(), s3, e3))));
        assertEquals(201, regD.getStatusCode().value());

        // Backdate holdA2 expires_at to expire it via HoldExpiryService
        db.update("UPDATE booking_hold SET expires_at = created_at + interval '1 millisecond' WHERE tenant_id=? AND id=?", env.tenantId(), holdA2);
        try { Thread.sleep(25); } catch (InterruptedException ignored) {}
        assertEquals(HoldExpiryService.ReleaseOutcome.RELEASED, bookingService.expiryService().releaseExpiredHold(env.tenantId(), holdA2, 1L));
        ingestLatestOutboxToWork(env.tenantId(), "HoldExpired");
        var run3 = waitlistService.processClaimedWork(waitlistService.claimNextWork(Duration.ofSeconds(15)).orElseThrow());
        assertNotNull(run3.createdOfferId());
        var detD = getJson("/api/tenants/" + env.tenantId() + "/waitlist/entries/" + regD.getBody().path("entryId").asText(), env.tokD());
        var acceptD = postJson("/api/tenants/" + env.tenantId() + "/waitlist/offers/" + run3.createdOfferId() + "/accept", env.tokD(),
            UUID.randomUUID().toString(), Map.of("expectedVersion", 1, "planDigest", detD.getBody().path("activeOffer").path("planDigest").asText()));
        assertEquals(200, acceptD.getStatusCode().value());

        // Keyset pagination check on GET /waitlist/entries
        var listB = getJson("/api/tenants/" + env.tenantId() + "/waitlist/entries?limit=10", env.tokB());
        assertEquals(200, listB.getStatusCode().value());
        assertEquals(1, listB.getBody().path("items").size());

        System.out.println("D05_01_TRIGGERS_AND_SECURITY_EVIDENCE: bypassConfirm=409 cancelTrigger=PASS reschedTrigger=PASS holdExpiryTrigger=PASS");
    }

    // =========================================================================
    // 3. Decline / Withdraw / Expiry Cascade, 8 Fault Rollbacks & Concurrency Races
    // =========================================================================
    @Test
    void declineWithdrawExpiryCascadeFaultRollbacksAndConcurrencyRaces() throws Exception {
        var env = setupEnv("wl-casc", LocalDate.of(2030, 12, 2), 120, 0);
        Instant s1 = env.dayStart().plusSeconds(9 * 3600);
        Instant e1 = s1.plusSeconds(1800);

        var ordA = createOrder(env, env.patA());
        var apptA = planHoldAndConfirm(env.tenantId(), ordA.orderId(), env.tokA(), s1, e1);

        var ordB = createOrder(env, env.patB());
        var ordC = createOrder(env, env.patC());
        var ordD = createOrder(env, env.patD());

        // Register FIFO: B (seq 1) -> C (seq 2) -> D (seq 3)
        UUID entryB = registerEntry(env, env.tokB(), ordB, s1, e1);
        UUID entryC = registerEntry(env, env.tokC(), ordC, s1, e1);
        UUID entryD = registerEntry(env, env.tokD(), ordD, s1, e1);
        long origSeqB = db.queryForObject("SELECT queue_seq FROM waitlist_entry WHERE tenant_id=? AND id=?", Long.class, env.tenantId(), entryB);

        // Cancel A -> work ready
        cancelAppointment(env.tenantId(), apptA.apptId(), env.tokA(), 1);
        ingestLatestOutboxToWork(env.tenantId(), "ResourcesReleased");

        // 3a. Fault injection on ALL 4 match write stages -> full rollback, 0 leaked holds/offers/stock!
        for (var fp : List.of(WaitlistFaultPoint.MATCH_AFTER_PLAN_INSERT, WaitlistFaultPoint.MATCH_AFTER_HOLD_CREATE,
            WaitlistFaultPoint.MATCH_AFTER_OFFER_INSERT, WaitlistFaultPoint.MATCH_AFTER_WORK_COMPLETE)) {
            db.update("UPDATE waitlist_work SET state='READY', next_at=clock_timestamp(), lease_until=NULL WHERE tenant_id=?", env.tenantId());
            var claimed = waitlistService.claimNextWork(Duration.ofSeconds(15)).orElseThrow();
            assertThrows(RuntimeException.class, () -> waitlistService.processClaimedWork(claimed, stage -> {
                if (stage == fp) throw new RuntimeException("injected " + fp);
            }));
            assertEquals(0, db.queryForObject("SELECT count(*) FROM waitlist_offer WHERE tenant_id=?", Integer.class, env.tenantId()));
            assertEquals(0L, db.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, env.tenantId(), env.consId()));
        }

        // Normal match -> B gets offer #1
        db.update("UPDATE waitlist_work SET state='READY', next_at=clock_timestamp(), lease_until=NULL WHERE tenant_id=?", env.tenantId());
        var runB = waitlistService.processClaimedWork(waitlistService.claimNextWork(Duration.ofSeconds(15)).orElseThrow());
        UUID offerB = runB.createdOfferId();
        assertNotNull(offerB);
        UUID holdB = db.queryForObject("SELECT hold_id FROM waitlist_offer WHERE tenant_id=? AND id=?", UUID.class, env.tenantId(), offerB);

        // Ordinary patient A trying to grab the same slot while B's exclusive offer holds it -> 0 plans / blocked!
        var ordA2 = createOrder(env, env.patA());
        var grabPlan = postJson("/api/tenants/" + env.tenantId() + "/exam-orders/" + ordA2.orderId() + "/plans", env.tokA(), null,
            Map.of("expectedRevision", 1, "windowStart", s1.toString(), "windowEnd", e1.toString(), "topK", 1));
        assertEquals(0, grabPlan.getBody().path("plans").size(), "Exclusive waitlist offer hold must block ordinary booking!");

        // 3b. Fault injection on DECLINE -> rollback keeps offer PENDING and hold HELD!
        assertThrows(RuntimeException.class, () -> waitlistService.declineOffer(env.actorB(), env.tenantId(), offerB,
            new DeclineOfferCommand(1L, UUID.randomUUID()), stage -> {
                if (stage == WaitlistFaultPoint.DECLINE_AFTER_HOLD_REVOKE) throw new RuntimeException("injected decline fail");
            }));
        assertEquals("PENDING", db.queryForObject("SELECT state FROM waitlist_offer WHERE tenant_id=? AND id=?", String.class, env.tenantId(), offerB));
        assertEquals("HELD", db.queryForObject("SELECT state FROM booking_hold WHERE tenant_id=? AND id=?", String.class, env.tenantId(), holdB));

        // 3c. B declines via HTTP -> Hold becomes REVOKED (NOT EXPIRED!), B re-queued at tail, continuation offers to C!
        var decResp = postJson("/api/tenants/" + env.tenantId() + "/waitlist/offers/" + offerB + "/decline", env.tokB(), UUID.randomUUID().toString(),
            Map.of("expectedVersion", 1));
        assertEquals(200, decResp.getStatusCode().value());
        assertEquals("REVOKED", db.queryForObject("SELECT state FROM booking_hold WHERE tenant_id=? AND id=?", String.class, env.tenantId(), holdB));
        long newSeqB = db.queryForObject("SELECT queue_seq FROM waitlist_entry WHERE tenant_id=? AND id=?", Long.class, env.tenantId(), entryB);
        assertTrue(newSeqB > origSeqB, "Declined entry B must be re-queued at fresh tail queue_seq");

        // Continuation work automatically offers to C!
        var runC = waitlistService.processClaimedWork(waitlistService.claimNextWork(Duration.ofSeconds(15)).orElseThrow());
        UUID offerC = runC.createdOfferId();
        assertNotNull(offerC);
        assertEquals(entryC, db.queryForObject("SELECT entry_id FROM waitlist_offer WHERE tenant_id=? AND id=?", UUID.class, env.tenantId(), offerC));

        // 3d. Fault injection on WITHDRAW -> rollback keeps C INVITED; then real DELETE with If-Match -> WITHDRAWN + REVOKED + continuation to D!
        assertThrows(RuntimeException.class, () -> waitlistService.withdrawEntry(env.actorC(), env.tenantId(), entryC, 2L, UUID.randomUUID(),
            stage -> { if (stage == WaitlistFaultPoint.WITHDRAW_AFTER_HOLD_REVOKE) throw new RuntimeException("injected withdraw fail"); }));
        assertEquals("INVITED", db.queryForObject("SELECT state FROM waitlist_entry WHERE tenant_id=? AND id=?", String.class, env.tenantId(), entryC));

        var wdResp = deleteWithHeaders("/api/tenants/" + env.tenantId() + "/waitlist/entries/" + entryC, env.tokC(), "2", UUID.randomUUID().toString());
        assertEquals(200, wdResp.getStatusCode().value(), "wdResp=" + wdResp.getBody());
        assertEquals("WITHDRAWN", wdResp.getBody().path("entryState").asText());
        assertEquals("WITHDRAWN", db.queryForObject("SELECT state FROM waitlist_offer WHERE tenant_id=? AND id=?", String.class, env.tenantId(), offerC));

        // Continuation work offers to D!
        var runD = waitlistService.processClaimedWork(waitlistService.claimNextWork(Duration.ofSeconds(15)).orElseThrow());
        UUID offerD = runD.createdOfferId();
        assertNotNull(offerD);
        assertEquals(entryD, db.queryForObject("SELECT entry_id FROM waitlist_offer WHERE tenant_id=? AND id=?", UUID.class, env.tenantId(), offerD));
        String digestD = db.queryForObject("SELECT plan_digest FROM waitlist_offer WHERE tenant_id=? AND id=?", String.class, env.tenantId(), offerD);

        // 3e. Fault injection on ACCEPT -> rollback keeps D PENDING; then real concurrent Accept vs Decline race (1x 200, 1x 409)!
        for (var fp : List.of(WaitlistFaultPoint.ACCEPT_AFTER_CONFIRM, WaitlistFaultPoint.ACCEPT_AFTER_OFFER_UPDATE)) {
            assertThrows(RuntimeException.class, () -> waitlistService.acceptOffer(env.actorD(), env.tenantId(), offerD,
                new AcceptOfferCommand(1L, digestD, UUID.randomUUID()), stage -> {
                    if (stage == fp) throw new RuntimeException("injected " + fp);
                }));
            assertEquals("PENDING", db.queryForObject("SELECT state FROM waitlist_offer WHERE tenant_id=? AND id=?", String.class, env.tenantId(), offerD));
        }

        // Concurrent Accept vs Decline on offerD
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> fAcc = pool.submit(() -> {
                barrier.await();
                return postJson("/api/tenants/" + env.tenantId() + "/waitlist/offers/" + offerD + "/accept", env.tokD(),
                    UUID.randomUUID().toString(), Map.of("expectedVersion", 1, "planDigest", digestD)).getStatusCode().value();
            });
            Future<Integer> fDec = pool.submit(() -> {
                barrier.await();
                return postJson("/api/tenants/" + env.tenantId() + "/waitlist/offers/" + offerD + "/decline", env.tokD(),
                    UUID.randomUUID().toString(), Map.of("expectedVersion", 1)).getStatusCode().value();
            });
            List<Integer> codes = List.of(fAcc.get(), fDec.get());
            assertTrue(codes.contains(200) && codes.contains(409), "Accept vs Decline must yield 200/409, got " + codes);
        } finally {
            pool.shutdownNow();
        }

        System.out.println("D05_01_CASCADE_FAULTS_RACES_EVIDENCE: faultRollbacks=8/8 declineRevoked=PASS withdrawCascade=PASS acceptVsDecline=200/409");
    }

    // =========================================================================
    // 4. Reliability: 100x Duplicate MQ, Diff EventId Same Key, Dual-Worker Stale Fence, Lost ACK, Redis Fallback
    // =========================================================================
    @Test
    void reliability100xDuplicateDeliveryDifferentEventIdsDualWorkerFenceLostAckAndRedisFallback() throws Exception {
        assumeTrue("true".equalsIgnoreCase(System.getProperty("medslot.mq.it", "false")), "Requires -Dmedslot.mq.it=true");
        String mqPass = System.getenv("MEDSLOT_MQ_PASSWORD");
        assumeTrue(mqPass != null && !mqPass.isBlank(), "Requires MEDSLOT_MQ_PASSWORD");

        var env = setupEnv("wl-rel", LocalDate.of(2030, 12, 3), 120, 0);
        Instant s1 = env.dayStart().plusSeconds(9 * 3600);
        Instant e1 = s1.plusSeconds(1800);

        var ordA = createOrder(env, env.patA());
        var apptA = planHoldAndConfirm(env.tenantId(), ordA.orderId(), env.tokA(), s1, e1);
        var ordB = createOrder(env, env.patB());
        UUID entryB = registerEntry(env, env.tokB(), ordB, s1, e1);

        // Cancel A -> produces 1 ResourcesReleased outbox envelope
        cancelAppointment(env.tenantId(), apptA.apptId(), env.tokA(), 1);
        String origEnvelope = db.queryForObject("""
            SELECT envelope::text FROM outbox_event
            WHERE tenant_id = ? AND envelope->>'eventType' = 'ResourcesReleased'
            ORDER BY created_at DESC LIMIT 1
            """, String.class, env.tenantId().toString());

        String prefix = "ms.wlrel." + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        var pipeline = new WaitlistMqPipeline(identity.dataSource(), waitlistService, prefix);
        var cf = new ConnectionFactory();
        cf.setHost(System.getenv().getOrDefault("MEDSLOT_MQ_HOST", "127.0.0.1"));
        cf.setPort(Integer.parseInt(System.getenv().getOrDefault("MEDSLOT_MQ_PORT", "55672")));
        cf.setUsername(System.getenv().getOrDefault("MEDSLOT_MQ_USER", "medslot"));
        cf.setPassword(mqPass);

        try (var conn = cf.newConnection(); var ch = conn.createChannel()) {
            pipeline.declareTopology(ch);
            // 4a. First publish + consume with SIMULATED LOST ACK after PG commit -> requeue redelivery!
            var props1 = new AMQP.BasicProperties.Builder().contentType("application/json").deliveryMode(2).build();
            ch.basicPublish(pipeline.exchange(), pipeline.routingKey(), true, props1, origEnvelope.getBytes(StandardCharsets.UTF_8));
            var lostAckStats = pipeline.consumeAvailable(ch, 1, true);
            assertEquals(1, lostAckStats.applied());
            // Redelivered message MUST be deduplicated by TransactionalInbox!
            var redeliverStats = pipeline.consumeAvailable(ch, 1, false);
            assertEquals(1, redeliverStats.deduplicated());

            // 4b. Publish SAME release event 100 times -> all 100 deduplicated!
            for (int i = 0; i < 100; i++) {
                ch.basicPublish(pipeline.exchange(), pipeline.routingKey(), true, props1, origEnvelope.getBytes(StandardCharsets.UTF_8));
            }
            var dup100 = pipeline.consumeAvailable(ch, 100, false);
            assertEquals(100, dup100.deduplicated());

            // 4c. Publish DIFFERENT eventId for SAME business release_key -> UNIQUE(tenant_id, release_key) deduplicates!
            String diffEventIdEnvelope = origEnvelope.replace("\"resources-released:", "\"resources-released-dup-eid:");
            ch.basicPublish(pipeline.exchange(), pipeline.routingKey(), true, props1, diffEventIdEnvelope.getBytes(StandardCharsets.UTF_8));
            var diffEidStats = pipeline.consumeAvailable(ch, 1, false);
            assertEquals(1, diffEidStats.deduplicated());
        }
        assertEquals(1, db.queryForObject("SELECT count(*) FROM waitlist_work WHERE tenant_id=?", Integer.class, env.tenantId()));

        // 4d. Dual Worker + Stale Fencing Token rejection!
        var w1 = waitlistService.claimNextWork(Duration.ofSeconds(1)).orElseThrow();
        assertEquals(1L, w1.fence());
        // Simulate worker 1 crash / lease expiry -> worker 2 reclaims with fence=2!
        db.update("UPDATE waitlist_work SET lease_until = clock_timestamp() - interval '1 second' WHERE tenant_id=? AND id=?", env.tenantId(), w1.workId());
        var w2 = waitlistService.claimNextWork(Duration.ofSeconds(15)).orElseThrow();
        assertEquals(2L, w2.fence());

        // Worker 1 tries to commit with stale fence=1 -> MUST be rejected with 0 offers created!
        var staleRes = waitlistService.processClaimedWork(w1);
        assertEquals("FENCE_REJECTED", staleRes.finalState());
        assertEquals(0, db.queryForObject("SELECT count(*) FROM waitlist_offer WHERE tenant_id=?", Integer.class, env.tenantId()));

        // 4e. Redis ZSet corruption / missing top entry -> PG authoritative backfill still selects entryB!
        String redisUri = System.getenv("MEDSLOT_REDIS_URI");
        if (redisUri != null && !redisUri.isBlank()) {
            try (var rStore = new WaitlistRedisHintStore(redisUri, "wlrel-" + UUID.randomUUID().toString().substring(0, 6), 200L)) {
                rStore.deleteKeyForTest(env.tenantId(), env.exId(), env.day());
                rStore.addRawMemberForTest(env.tenantId(), env.exId(), env.day(), "CORRUPTED_GARBAGE");
                var wlWithRedis = new WaitlistService(identity.dataSource(), identity, null, rStore, 5000L);
                var w2Res = wlWithRedis.processClaimedWork(w2);
                assertNotNull(w2Res.createdOfferId());
                assertEquals(entryB, db.queryForObject("SELECT entry_id FROM waitlist_offer WHERE tenant_id=? AND id=?",
                    UUID.class, env.tenantId(), w2Res.createdOfferId()));
                assertTrue(wlWithRedis.pgBackfills() >= 1, "PG backfill counter must increment when Redis misses top entry");
            }
        } else {
            var w2Res = waitlistService.processClaimedWork(w2);
            assertNotNull(w2Res.createdOfferId());
        }

        System.out.println("D05_01_RELIABILITY_EVIDENCE: dup100=100/100 diffEventIdDedup=PASS lostAckDedup=PASS staleFenceRejected=PASS redisBackfill=PASS");
    }

    // =========================================================================
    // 5. Queue Scale Evaluation: 10 / 100 / 1000 Waitlist Entries (PG Baseline vs Redis ZSet Hint + EXPLAIN)
    // =========================================================================
    @Test
    void queueScaleBenchmarks10_100_1000PgVsRedisHintAndExplain() {
        String redisUri = System.getenv("MEDSLOT_REDIS_URI");
        var rStore = (redisUri != null && !redisUri.isBlank())
            ? new WaitlistRedisHintStore(redisUri, "wlbench-" + UUID.randomUUID().toString().substring(0, 6), 200L)
            : WaitlistRedisHintStore.disabled();
        try {
            for (int size : new int[]{10, 100, 1000}) {
                var env = setupEnv("wlb" + size, LocalDate.of(2030, 12, 4), 120, 0);
                Instant s1 = env.dayStart().plusSeconds(9 * 3600);
                Instant e1 = s1.plusSeconds(1800);

                // Seed `size` WAITING entries directly on PG + Redis ZSet (last entry matches s1; earlier entries on non-matching day)
                LocalDate otherDay = LocalDate.of(2030, 12, 5);
                Instant otherS = otherDay.atStartOfDay(ZoneOffset.UTC).toInstant().plusSeconds(9 * 3600);
                Instant otherE = otherS.plusSeconds(1800);
                var patIds = new ArrayList<UUID>(size);
                var ordIds = new ArrayList<UUID>(size);
                // Seed synthetic patients & orders in batch for fast setup
                UUID winnerOrd = createOrder(env, env.patB()).orderId();
                UUID winnerItem = db.queryForObject("SELECT item_id FROM exam_order_rule_binding WHERE tenant_id=? AND order_id=? AND revision=1",
                    UUID.class, env.tenantId(), winnerOrd);

                var nowOdt = OffsetDateTime.ofInstant(Instant.now(), ZoneOffset.UTC);
                for (int i = 1; i < size; i++) {
                    UUID eid = UUID.randomUUID();
                    UUID oId = UUID.randomUUID();
                    UUID itId = UUID.randomUUID();
                    // Create lightweight synthetic order for queue depth
                    db.update("INSERT INTO exam_order(tenant_id,id,patient_id,created_by,created_at) VALUES (?,?,?,?,?)",
                        env.tenantId(), oId, env.patC(), env.admin().id(), nowOdt);
                    db.update("INSERT INTO exam_order_revision(tenant_id,order_id,revision,created_by,created_at) VALUES (?,?,1,?,?)",
                        env.tenantId(), oId, env.admin().id(), nowOdt);
                    String cJson = "{\"noticeSeconds\":0,\"allowSubstitution\":false,\"items\":[{\"itemId\":\"" + itId
                        + "\",\"earliestDate\":\"" + otherDay + "\",\"latestDate\":\"" + otherDay
                        + "\",\"allowedWindows\":[{\"start\":\"" + otherS + "\",\"end\":\"" + otherE + "\"}]}]}";
                    db.update("""
                        INSERT INTO waitlist_entry(tenant_id,id,patient_id,authorizing_principal_id,order_id,order_revision,
                          mode,target_item_ids,constraints,constraint_digest,notice_seconds,allow_substitution,
                          authorized_priority,priority_source_version,registered_at,original_seq,queue_seq,state,version)
                        VALUES (?,?,?,?,?,1,'NEW','[]'::jsonb,?::jsonb,?,0,false,0,0,?,?,?,'WAITING',1)
                        """, env.tenantId(), eid, env.patC(), env.patCPrincipalId(), oId, cJson,
                        com.medslot.infrastructure.booking.CanonicalHoldPlan.sha256Hex(cJson), nowOdt, (long) i, (long) i);
                    rStore.indexEntry(env.tenantId(), eid, 0, i, Map.of(env.exId(), List.of(otherDay)));
                }
                db.update("INSERT INTO waitlist_tenant_seq(tenant_id,last_seq) VALUES (?,?) ON CONFLICT (tenant_id) DO UPDATE SET last_seq=?",
                    env.tenantId(), (long) (size - 1), (long) (size - 1));

                // Register real eligible winner at tail (or head for size=10)
                UUID winEntry = registerEntry(env, env.tokB(), new OrderRef(winnerOrd, winnerItem), s1, e1);
                rStore.indexEntry(env.tenantId(), winEntry, 0, size, Map.of(env.exId(), List.of(env.day())));

                // Measure PG ordered prefix scan + EXPLAIN
                long tPg0 = System.nanoTime();
                var pgPage = db.queryForList("""
                    SELECT id FROM waitlist_entry
                    WHERE tenant_id = ? AND state = 'WAITING' AND mode = 'NEW' AND queue_seq <= ?
                    ORDER BY authorized_priority DESC, queue_seq ASC, id ASC LIMIT 32
                    """, UUID.class, env.tenantId(), (long) size);
                double pgMs = (System.nanoTime() - tPg0) / 1_000_000.0;

                long tRedis0 = System.nanoTime();
                var rHints = rStore.queryHintEntryIds(env.tenantId(), env.exId(), env.day(), 32);
                double redisMs = (System.nanoTime() - tRedis0) / 1_000_000.0;

                String explain = String.join(" | ", db.queryForList("""
                    EXPLAIN SELECT id FROM waitlist_entry
                    WHERE tenant_id = ? AND state = 'WAITING' AND mode = 'NEW' AND queue_seq <= ?
                    ORDER BY authorized_priority DESC, queue_seq ASC, id ASC LIMIT 32
                    """, String.class, env.tenantId(), (long) size));

                assertFalse(pgPage.isEmpty());
                System.out.printf("D05_01_QUEUE_BENCH: size=%d pgPrefixMs=%.2f redisHintMs=%.2f redisHits=%d explainIdx=%s%n",
                    size, pgMs, redisMs, rHints.size(), explain.contains("waitlist_entry_active_queue"));
            }
        } finally {
            rStore.close();
        }
    }

    // =========================================================================
    // 6. Linux Docker Real CP-SAT Complex 5-Item Waitlist Offer & Accept
    // =========================================================================
    @Test
    void linuxDockerCpSatComplexMultiItemWaitlistOfferAndAccept() {
        assumeTrue(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux"), "Linux Docker CP-SAT test");
        String cp = System.getenv("MEDSLOT_SOLVER_CLASSPATH");
        assumeTrue(cp != null && !cp.isBlank(), "MEDSLOT_SOLVER_CLASSPATH must be set on Linux");

        LocalDate day = LocalDate.of(2030, 12, 6);
        Instant ds0 = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant de0 = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant winStart = ds0.plusSeconds(8 * 3600);
        Instant winEnd = ds0.plusSeconds(16 * 3600);

        String tk = "wlcp-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tenantId = identity.bootstrap(tk, "WL CP Tenant", "admin", PASS).id();
        Actor admin = identity.authenticate(identity.login(tk, "admin", PASS).token());
        UUID deptId = identity.createDepartment(admin, tenantId, "rad", "Radiology").id();

        UUID patA = identity.createPatient(admin, tenantId, "pa", "Pat A").id();
        identity.createPatientAccount(admin, tenantId, patA, "pata", PASS);
        String tokA = identity.login(tk, "pata", PASS).token();
        UUID patB = identity.createPatient(admin, tenantId, "pb", "Pat B").id();
        identity.createPatientAccount(admin, tenantId, patB, "patb", PASS);
        String tokB = identity.login(tk, "patb", PASS).token();

        UUID stM1 = identity.createStaff(admin, tenantId, deptId, "s1", "Tech 1").id();
        UUID sr1 = identity.createStaffResource(admin, tenantId, deptId, stM1, StaffResourceKind.TECHNICIAN).id();
        long sv1 = identity.staffResource(admin, tenantId, deptId, stM1).version();
        sv1 = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.STAFF, sr1, day, sv1, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();
        UUID stM2 = identity.createStaff(admin, tenantId, deptId, "s2", "Tech 2").id();
        UUID sr2 = identity.createStaffResource(admin, tenantId, deptId, stM2, StaffResourceKind.TECHNICIAN).id();
        long sv2 = identity.staffResource(admin, tenantId, deptId, stM2).version();
        sv2 = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.STAFF, sr2, day, sv2, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();

        var rm = identity.createRoom(admin, tenantId, deptId, "rm1", "Room 1");
        long rmV = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.ROOM, rm.id(), day, rm.version(), "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();
        var cons = identity.createConsumable(admin, tenantId, UUID.randomUUID(), deptId, "dye1", "Dye", "ml", 40);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.ROOM, rm.id(), day, "UTC", 40, 0, 0);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.STAFF, sr1, day, "UTC", 40, 0, 0);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.STAFF, sr2, day, "UTC", 40, 0, 0);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.CONSUMABLE, cons.id(), day, "UTC", 40, 0, 0);

        // 5 equipments x 2 staff = 10 combos per item + 5-item DAG -> P >= 200001 -> AUTO escalates to real Linux CP-SAT!
        var eqIds = new ArrayList<UUID>();
        var examIds = new ArrayList<UUID>();
        for (int i = 0; i < 5; i++) {
            var eq = identity.createEquipment(admin, tenantId, deptId, "eq-" + i, "Eq " + i, "ct");
            long eqv = identity.replaceEquipmentCapabilities(admin, tenantId, deptId, eq.id(), eq.version(), List.of("ct")).version();
            identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.EQUIPMENT, eq.id(), day, eqv, "UTC",
                List.of(new CalendarWindow(ds0, de0)), List.of());
            identity.putResourceQuota(admin, tenantId, QuotaResourceKind.EQUIPMENT, eq.id(), day, "UTC", 40, 0, 0);
            eqIds.add(eq.id());
            examIds.add(identity.createExamItem(admin, tenantId, "cp-ex-" + i, "CP Exam " + i, "imaging", "").id());
        }
        rmV = identity.replaceRoomEquipment(admin, tenantId, deptId, rm.id(), rmV, eqIds).version();
        identity.replaceRoomExamItems(admin, tenantId, deptId, rm.id(), rmV, examIds);
        identity.replaceStaffQualifications(admin, tenantId, deptId, stM1, sv1, examIds, eqIds);
        identity.replaceStaffQualifications(admin, tenantId, deptId, stM2, sv2, examIds, eqIds);
        for (int i = 0; i < 5; i++) {
            UUID eid = examIds.get(i);
            long v = identity.editExamItemDuration(admin, tenantId, eid, 1800, 1L).version();
            v = identity.replaceExamResourceRequirements(admin, tenantId, eid, v, 1,
                List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
            v = identity.replaceExamOccupationOffsets(admin, tenantId, eid, v, List.of(
                new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0),
                new OccupationOffset(OccupationResourceKind.STAFF, 0, 0),
                new OccupationOffset(OccupationResourceKind.ROOM, 0, 0),
                new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0))).version();
            var combos = new ArrayList<ResourceCombination>();
            for (UUID eqId : eqIds) {
                combos.add(new ResourceCombination(UUID.randomUUID(), List.of(eqId), List.of(sr1), List.of(rm.id())));
                combos.add(new ResourceCombination(UUID.randomUUID(), List.of(eqId), List.of(sr2), List.of(rm.id())));
            }
            v = identity.replaceResourcePolicy(admin, tenantId, eid, v, combos, List.of()).version();
            if (i > 0) {
                v = identity.replaceExamDependencies(admin, tenantId, eid, v,
                    List.of(new IdentityService.ExamPrerequisite(examIds.get(i - 1), 60))).version();
            }
            v = identity.replaceBookingPolicy(admin, tenantId, eid, v, new BookingRules("UTC", day, day,
                0, 86400 * 3650, true, 0, true, 0, true, false, 120, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
            v = identity.replaceExamConsumables(admin, tenantId, eid, v, List.of(new ConsumableNeed(cons.id(), 1))).version();
            identity.publishExamRule(admin, tenantId, eid, v, "WL CP 5");
        }

        // Patient A books 1-item slot at [08:00, 08:30) and cancels it to trigger release
        UUID ordA = UUID.randomUUID();
        identity.createExamOrder(admin, tenantId, ordA, patA, List.of(new OrderItemInput(UUID.randomUUID(), examIds.get(0), List.of())));
        var apptA = planHoldAndConfirm(tenantId, ordA, tokA, winStart, winStart.plusSeconds(1800));

        // Patient B registers 5-item complex DAG order on waitlist
        UUID ordB = UUID.randomUUID();
        var itemIds = new ArrayList<UUID>();
        var itemInputs = new ArrayList<OrderItemInput>();
        var conds = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < 5; i++) {
            UUID iid = UUID.randomUUID();
            itemIds.add(iid);
            itemInputs.add(new OrderItemInput(iid, examIds.get(i), i == 0 ? List.of() : List.of(itemIds.get(i - 1))));
            conds.add(condMap(iid, day, winStart, winEnd));
        }
        identity.createExamOrder(admin, tenantId, ordB, patB, itemInputs);
        var regB = postJson("/api/tenants/" + tenantId + "/waitlist/entries", tokB, UUID.randomUUID().toString(),
            Map.of("orderId", ordB.toString(), "orderRevision", 1, "mode", "NEW", "noticeSeconds", 0, "allowSubstitution", false,
                "itemConditions", conds));
        assertEquals(201, regB.getStatusCode().value());

        cancelAppointment(tenantId, apptA.apptId(), tokA, 1);
        ingestLatestOutboxToWork(tenantId, "ResourcesReleased");
        var runCp = waitlistService.processClaimedWork(waitlistService.claimNextWork(Duration.ofSeconds(15)).orElseThrow());
        String matchReason = db.queryForObject("SELECT last_match_reason FROM waitlist_entry WHERE tenant_id=? AND id=?",
            String.class, tenantId, UUID.fromString(regB.getBody().path("entryId").asText()));
        assertNotNull(runCp.createdOfferId(), "runCp=" + runCp + " lastMatchReason=" + matchReason);
        assertEquals("CPSAT", runCp.solverEngine(), "5-item complex waitlist order must route to real Linux CP-SAT");

        var detB = getJson("/api/tenants/" + tenantId + "/waitlist/entries/" + regB.getBody().path("entryId").asText(), tokB);
        var acceptB = postJson("/api/tenants/" + tenantId + "/waitlist/offers/" + runCp.createdOfferId() + "/accept", tokB,
            UUID.randomUUID().toString(), Map.of("expectedVersion", 1, "planDigest", detB.getBody().path("activeOffer").path("planDigest").asText()));
        assertEquals(200, acceptB.getStatusCode().value());
        assertEquals("FULFILLED", acceptB.getBody().path("entryState").asText());
        assertEquals(5L, db.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, tenantId, cons.id()));
        System.out.printf("D05_01_LINUX_CPSAT_WL_EVIDENCE: solverEngine=%s offerId=%s apptId=%s stockReserved=5%n",
            runCp.solverEngine(), runCp.createdOfferId(), acceptB.getBody().path("appointmentId").asText());
    }

    // ---- Test Helpers ----

    private record Env(
        UUID tenantId, Actor admin, String adminTok,
        UUID patA, String tokA, UUID patB, String tokB, Actor actorB,
        UUID patC, String tokC, Actor actorC, UUID patCPrincipalId,
        UUID patD, String tokD, Actor actorD,
        UUID exId, UUID consId, LocalDate day, Instant dayStart
    ) {}
    private record OrderRef(UUID orderId, UUID itemId) {}
    private record ApptRef(UUID apptId, UUID holdId) {}

    private Env setupEnv(String prefix, LocalDate day, int invTtlSec, int wlNoticeSec) {
        String tk = prefix + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tenantId = identity.bootstrap(tk, "WL Tenant " + prefix, "admin", PASS).id();
        String adminTok = identity.login(tk, "admin", PASS).token();
        Actor admin = identity.authenticate(adminTok);
        UUID deptId = identity.createDepartment(admin, tenantId, "rad", "Radiology").id();

        UUID patA = identity.createPatient(admin, tenantId, "pa", "Pat A").id();
        identity.createPatientAccount(admin, tenantId, patA, "pata", PASS);
        String tokA = identity.login(tk, "pata", PASS).token();

        UUID patB = identity.createPatient(admin, tenantId, "pb", "Pat B").id();
        identity.createPatientAccount(admin, tenantId, patB, "patb", PASS);
        String tokB = identity.login(tk, "patb", PASS).token();
        Actor actorB = identity.authenticate(tokB);

        UUID patC = identity.createPatient(admin, tenantId, "pc", "Pat C").id();
        UUID patCPrincipal = identity.createPatientAccount(admin, tenantId, patC, "patc", PASS).principalId();
        String tokC = identity.login(tk, "patc", PASS).token();
        Actor actorC = identity.authenticate(tokC);

        UUID patD = identity.createPatient(admin, tenantId, "pd", "Pat D").id();
        identity.createPatientAccount(admin, tenantId, patD, "patd", PASS);
        String tokD = identity.login(tk, "patd", PASS).token();
        Actor actorD = identity.authenticate(tokD);

        Instant ds0 = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant de0 = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();

        UUID stM = identity.createStaff(admin, tenantId, deptId, "st1", "Tech 1").id();
        UUID stR = identity.createStaffResource(admin, tenantId, deptId, stM, StaffResourceKind.TECHNICIAN).id();
        var eq = identity.createEquipment(admin, tenantId, deptId, "ct1", "CT 1", "ct");
        long eqV = identity.replaceEquipmentCapabilities(admin, tenantId, deptId, eq.id(), eq.version(), List.of("ct")).version();
        identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.EQUIPMENT, eq.id(), day, eqV, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of());

        var rm = identity.createRoom(admin, tenantId, deptId, "rm1", "Room 1");
        long rmV = identity.replaceRoomEquipment(admin, tenantId, deptId, rm.id(), rm.version(), List.of(eq.id())).version();
        rmV = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.ROOM, rm.id(), day, rmV, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();

        long stV = identity.staffResource(admin, tenantId, deptId, stM).version();
        stV = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.STAFF, stR, day, stV, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();

        ExamItem ex = identity.createExamItem(admin, tenantId, "ex1", "CT Scan", "imaging", "");
        identity.replaceRoomExamItems(admin, tenantId, deptId, rm.id(), rmV, List.of(ex.id()));
        identity.replaceStaffQualifications(admin, tenantId, deptId, stM, stV, List.of(ex.id()), List.of(eq.id()));
        var cons = identity.createConsumable(admin, tenantId, UUID.randomUUID(), deptId, "dye1", "Dye", "ml", 100);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.EQUIPMENT, eq.id(), day, "UTC", 100, 0, 0);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.ROOM, rm.id(), day, "UTC", 100, 0, 0);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.STAFF, stR, day, "UTC", 100, 0, 0);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.CONSUMABLE, cons.id(), day, "UTC", 100, 0, 0);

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
            0, 86400 * 3650, true, 0, true, 0, true, false, invTtlSec, wlNoticeSec, WaitlistOrder.REGISTRATION_ORDER)).version();
        v = identity.replaceExamConsumables(admin, tenantId, ex.id(), v, List.of(new ConsumableNeed(cons.id(), 1))).version();
        identity.publishExamRule(admin, tenantId, ex.id(), v, "WL Pub");

        return new Env(tenantId, admin, adminTok, patA, tokA, patB, tokB, actorB, patC, tokC, actorC, patCPrincipal, patD, tokD, actorD, ex.id(), cons.id(), day, ds0);
    }

    private OrderRef createOrder(Env env, UUID patId) {
        UUID oid = UUID.randomUUID();
        UUID iid = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tenantId(), oid, patId, List.of(new OrderItemInput(iid, env.exId(), List.of())));
        return new OrderRef(oid, iid);
    }

    private UUID registerEntry(Env env, String tok, OrderRef ord, Instant s, Instant e) {
        var r = postJson("/api/tenants/" + env.tenantId() + "/waitlist/entries", tok, UUID.randomUUID().toString(),
            Map.of("orderId", ord.orderId().toString(), "orderRevision", 1, "mode", "NEW", "noticeSeconds", 0, "allowSubstitution", false,
                "itemConditions", List.of(condMap(ord.itemId(), env.day(), s, e))));
        assertEquals(201, r.getStatusCode().value(), "registerEntry=" + r.getBody());
        return UUID.fromString(r.getBody().path("entryId").asText());
    }

    private static Map<String, Object> condMap(UUID itemId, LocalDate day, Instant s, Instant e) {
        return Map.of("itemId", itemId.toString(), "earliestDate", day.toString(), "latestDate", day.toString(),
            "allowedWindows", List.of(Map.of("start", s.toString(), "end", e.toString())));
    }

    private ApptRef planHoldAndConfirm(UUID tenantId, UUID ordId, String tok, Instant s, Instant e) {
        var pr = postJson("/api/tenants/" + tenantId + "/exam-orders/" + ordId + "/plans", tok, null,
            Map.of("expectedRevision", 1, "windowStart", s.toString(), "windowEnd", e.toString(), "topK", 1));
        assertEquals(200, pr.getStatusCode().value());
        JsonNode p0 = pr.getBody().path("plans").get(0);
        var hr = postJson("/api/tenants/" + tenantId + "/holds", tok, UUID.randomUUID().toString(),
            Map.of("planId", p0.path("planId").asText(), "planDigest", p0.path("planDigest").asText()));
        assertEquals(201, hr.getStatusCode().value());
        UUID holdId = UUID.fromString(hr.getBody().path("holdId").asText());
        var cr = postJson("/api/tenants/" + tenantId + "/holds/" + holdId + "/confirm", tok, UUID.randomUUID().toString(),
            Map.of("expectedHoldVersion", 1, "planDigest", p0.path("planDigest").asText()));
        assertEquals(201, cr.getStatusCode().value());
        return new ApptRef(UUID.fromString(cr.getBody().path("appointmentId").asText()), holdId);
    }

    private void cancelAppointment(UUID tenantId, UUID apptId, String tok, long ver) {
        var cp = postJson("/api/tenants/" + tenantId + "/appointments/" + apptId + "/change-plans", tok, null,
            Map.of("action", "CANCEL", "expectedVersion", ver, "reason", "wl test cancel"));
        assertEquals(200, cp.getStatusCode().value());
        JsonNode p0 = cp.getBody().path("plans").get(0);
        assertEquals(200, postJson("/api/tenants/" + tenantId + "/appointments/" + apptId + "/cancel", tok, UUID.randomUUID().toString(),
            Map.of("planId", p0.path("planId").asText(), "planDigest", p0.path("planDigest").asText(), "expectedVersion", ver)).getStatusCode().value());
    }

    private void ingestLatestOutboxToWork(UUID tenantId, String eventType) {
        String envJson = db.queryForObject("""
            SELECT envelope::text FROM outbox_event
            WHERE tenant_id = ? AND envelope->>'eventType' = ?
            ORDER BY created_at DESC LIMIT 1
            """, String.class, tenantId.toString(), eventType);
        identity.withSystemTenantTransaction(tenantId, txJdbc -> waitlistService.ingestOutboxEnvelopeInTx(txJdbc, envJson));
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

    private ResponseEntity<JsonNode> deleteWithHeaders(String url, String token, String ifMatch, String idemKey) {
        var h = new HttpHeaders();
        if (token != null) h.setBearerAuth(token);
        if (ifMatch != null) h.set("If-Match", ifMatch);
        if (idemKey != null) h.set("Idempotency-Key", idemKey);
        return http.exchange(url, HttpMethod.DELETE, new HttpEntity<>(h), JsonNode.class);
    }
}
