package com.medslot.server.booking;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.server.booking.BookingConfiguration.HoldExpiryMqWorker;
import com.medslot.server.booking.BookingConfiguration.HoldExpirySweeper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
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
 * D-M04-02 §2: Real application-driven RabbitMQ HoldExpiryMqWorker E2E verification.
 * PG HoldExpirySweeper is delayed to 600s so ONLY the application's own background HoldExpiryMqWorker
 * (DurableTimer -> Outbox -> RabbitMQ -> TransactionalInbox -> releaseExpiredHoldInTx -> ACK) can release the hold.
 * ZERO manual HoldExpiryPipeline method calls!
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity"})
class AppDrivenMqExpiryIT {
    static final String SCHEMA = "d04_02_appmq_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    static final String PASS = "Str0ng!Pass1234";

    @Autowired IdentityService identity;
    @Autowired HoldExpiryMqWorker mqWorker;
    @Autowired HoldExpirySweeper pgSweeper;
    @Autowired TestRestTemplate http;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("medslot.db.schema", () -> SCHEMA);
        r.add("medslot.booking.expiry-sweep-initial-ms", () -> "600000"); // exclude PG sweeper from preempting MQ
        r.add("medslot.booking.expiry-sweep-ms", () -> "600000");
        r.add("medslot.mq.expiry-worker.enabled", () -> System.getProperty("medslot.mq.it", "false"));
        r.add("medslot.mq.host", () -> System.getenv().getOrDefault("MEDSLOT_MQ_HOST", "127.0.0.1"));
        r.add("medslot.mq.port", () -> System.getenv().getOrDefault("MEDSLOT_MQ_PORT", "55672"));
        r.add("medslot.mq.user", () -> System.getenv().getOrDefault("MEDSLOT_MQ_USER", "medslot"));
        r.add("medslot.mq.password", AppDrivenMqExpiryIT::readMqPass);
        r.add("medslot.mq.expiry-worker.queue-prefix", () -> "ms.appit." + SCHEMA);
        r.add("medslot.mq.expiry-worker.tick-ms", () -> "200");
    }

    private static String readMqPass() {
        String env = System.getenv("MEDSLOT_MQ_PASSWORD");
        if (env != null && !env.isBlank()) return env;
        for (String p : List.of("deploy/.secrets/mq_password", "../deploy/.secrets/mq_password", "../../deploy/.secrets/mq_password")) {
            try {
                if (Files.exists(Path.of(p))) return Files.readString(Path.of(p)).trim();
            } catch (Exception ignored) {}
        }
        return "medslot_dev_password";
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
    void appDrivenHttpHoldToDurableTimerToRabbitMqToInboxToDbRelease() throws Exception {
        assumeTrue("true".equalsIgnoreCase(System.getProperty("medslot.mq.it", "false")),
            "Requires -Dmedslot.mq.it=true");
        assertTrue(mqWorker.isRunning(), "HoldExpiryMqWorker must auto-start on ApplicationReadyEvent");

        var db = jdbc();
        String tk = "appmq-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tenantId = identity.bootstrap(tk, "App MQ Tenant", "admin1", PASS).id();
        Actor admin = identity.authenticate(identity.login(tk, "admin1", PASS).token());
        UUID deptId = identity.createDepartment(admin, tenantId, "rad", "Radiology").id();
        UUID patId = identity.createPatient(admin, tenantId, "pat-1", "Patient 1").id();
        identity.createPatientAccount(admin, tenantId, patId, "pat1", PASS);
        String patTok = identity.login(tk, "pat1", PASS).token();

        UUID stM = identity.createStaff(admin, tenantId, deptId, "st-1", "Tech 1").id();
        UUID stR = identity.createStaffResource(admin, tenantId, deptId, stM, StaffResourceKind.TECHNICIAN).id();
        LocalDate day = LocalDate.of(2030, 9, 20);
        Instant ds0 = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant de0 = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant winStart = ds0.plusSeconds(8 * 3600);
        Instant winEnd = ds0.plusSeconds(14 * 3600);

        var eq = identity.createEquipment(admin, tenantId, deptId, "ct-1", "CT 1", "ct");
        long eqVer = identity.replaceEquipmentCapabilities(admin, tenantId, deptId, eq.id(), eq.version(), List.of("ct")).version();
        identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.EQUIPMENT, eq.id(), day, eqVer, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of());
        var rm = identity.createRoom(admin, tenantId, deptId, "rm-1", "Room 1");
        long rmVer = identity.replaceRoomEquipment(admin, tenantId, deptId, rm.id(), rm.version(), List.of(eq.id())).version();
        rmVer = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.ROOM, rm.id(), day, rmVer, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();
        long stVer = identity.staffResource(admin, tenantId, deptId, stM).version();
        stVer = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.STAFF, stR, day, stVer, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();

        var ex = identity.createExamItem(admin, tenantId, "ex-1", "Exam 1", "imaging", "");
        identity.replaceRoomExamItems(admin, tenantId, deptId, rm.id(), rmVer, List.of(ex.id()));
        identity.replaceStaffQualifications(admin, tenantId, deptId, stM, stVer, List.of(ex.id()), List.of(eq.id()));
        var cons = identity.createConsumable(admin, tenantId, UUID.randomUUID(), deptId, "dye-1", "Dye 1", "ml", 5);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.EQUIPMENT, eq.id(), day, "UTC", 20, 0, 0);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.ROOM, rm.id(), day, "UTC", 20, 0, 0);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.STAFF, stR, day, "UTC", 20, 0, 0);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.CONSUMABLE, cons.id(), day, "UTC", 20, 0, 0);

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
            0, 86400 * 3650, true, 0, true, 0, false, false, 600, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
        v = identity.replaceExamConsumables(admin, tenantId, ex.id(), v, List.of(new ConsumableNeed(cons.id(), 1))).version();
        identity.publishExamRule(admin, tenantId, ex.id(), v, "Pub AppMQ");

        UUID ordId = UUID.randomUUID();
        identity.createExamOrder(admin, tenantId, ordId, patId, List.of(new OrderItemInput(UUID.randomUUID(), ex.id(), List.of())));

        var h = new HttpHeaders();
        h.setBearerAuth(patTok);
        h.setContentType(MediaType.APPLICATION_JSON);
        var planResp = http.exchange("/api/tenants/" + tenantId + "/exam-orders/" + ordId + "/plans",
            HttpMethod.POST, new HttpEntity<>(Map.of("expectedRevision", 1, "windowStart", winStart.toString(),
                "windowEnd", winEnd.toString(), "topK", 1), h), JsonNode.class);
        assertEquals(200, planResp.getStatusCode().value());
        JsonNode p0 = planResp.getBody().path("plans").get(0);

        var hh = new HttpHeaders();
        hh.setBearerAuth(patTok);
        hh.setContentType(MediaType.APPLICATION_JSON);
        hh.set("Idempotency-Key", UUID.randomUUID().toString());
        var holdResp = http.exchange("/api/tenants/" + tenantId + "/holds", HttpMethod.POST,
            new HttpEntity<>(Map.of("planId", p0.path("planId").asText(), "planDigest", p0.path("planDigest").asText()), hh), JsonNode.class);
        assertEquals(201, holdResp.getStatusCode().value());
        UUID holdId = UUID.fromString(holdResp.getBody().path("holdId").asText());
        assertEquals(1L, db.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, tenantId, cons.id()));

        // Make both durable_timer and booking_hold due -> DO NOT call pipeline manually; wait for HoldExpiryMqWorker!
        db.update("UPDATE booking_hold SET created_at = clock_timestamp() - interval '10 seconds', expires_at = clock_timestamp() - interval '1 second' WHERE tenant_id=? AND id=?",
            tenantId, holdId);
        db.update("UPDATE durable_timer SET due_at = clock_timestamp() - interval '1 second' WHERE tenant_id = ?", tenantId.toString());

        long deadline = System.currentTimeMillis() + 10_000;
        String state = "HELD";
        while (System.currentTimeMillis() < deadline) {
            state = db.queryForObject("SELECT state FROM booking_hold WHERE tenant_id=? AND id=?", String.class, tenantId, holdId);
            if ("EXPIRED".equals(state)) break;
            Thread.sleep(150);
        }
        assertEquals("EXPIRED", state, "Application HoldExpiryMqWorker must release hold automatically via RabbitMQ");
        assertEquals(0L, pgSweeper.releasedTotal(), "PG sweeper MUST NOT have preempted MQ worker");
        assertTrue(mqWorker.timersFired() >= 1 && mqWorker.published() >= 1 && mqWorker.consumedApplied() >= 1,
            "Expected app worker metrics >= 1");
        assertEquals(1, db.queryForObject("SELECT count(*) FROM inbox_event WHERE tenant_id = ?", Integer.class, tenantId.toString()));
        assertEquals(0L, db.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, tenantId, cons.id()));

        System.out.printf("D04_02_APP_MQ_WORKER_EVIDENCE: timersFired=%d published=%d consumedApplied=%d pgSweeperReleased=%d brokerErrors=%d%n",
            mqWorker.timersFired(), mqWorker.published(), mqWorker.consumedApplied(), pgSweeper.releasedTotal(), mqWorker.brokerErrors());
    }
}
