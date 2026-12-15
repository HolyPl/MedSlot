package com.medslot.infrastructure.booking;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.medslot.infrastructure.availability.OrderCandidateFacade;
import com.medslot.infrastructure.availability.UnitDayProjectionPipeline;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.*;
import com.medslot.infrastructure.booking.HoldExpiryService.ExpiryFaultPoint;
import com.medslot.infrastructure.booking.InternalAppointmentConfirmService.ConfirmCommand;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.inbox.TransactionalInbox;
import com.rabbitmq.client.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * D-M04-01B §4 & §7.3 Group E: Real RabbitMQ reliable hold expiry pipeline verification.
 * Proves DurableTimer -> Outbox -> RabbitMQ -> TransactionalInbox + releaseExpiredHoldInTx (same PG tx) -> ACK,
 * without any PG sweeper running (so MQ consumer is proven to be the sole releaser).
 * Also verifies early arrival, ACK loss, handler fault rollback, duplicate/late delivery on CONFIRMED hold,
 * eventType claim isolation, and broker-down fallback to PG sweep.
 */
class HoldExpiryPipelineIT {
    private static final String SCHEMA = "d04_01b_mq_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private static final String PASS = "Str0ng!Pass1234";
    private static PGSimpleDataSource ds;
    private static JdbcTemplate jdbc;
    private static IdentityService identity;

    @BeforeAll
    static void setup() {
        assumeTrue("true".equalsIgnoreCase(System.getProperty("medslot.mq.it", "false")),
            "RabbitMQ IT requires -Dmedslot.mq.it=true");
        ds = DatabaseMigrations.environmentDataSource();
        DatabaseMigrations.configure(ds, SCHEMA).migrate();
        ds.setCurrentSchema(SCHEMA + ",public");
        jdbc = new JdbcTemplate(ds);
        identity = new IdentityService(ds, new LoginPolicy(5, 900, 900));
    }

    @AfterAll
    static void teardown() {
        if (jdbc != null) {
            jdbc.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        }
    }

    private ConnectionFactory rabbitFactory() {
        var cf = new ConnectionFactory();
        cf.setHost(System.getenv().getOrDefault("MEDSLOT_MQ_HOST", "127.0.0.1"));
        cf.setPort(Integer.parseInt(System.getenv().getOrDefault("MEDSLOT_MQ_PORT", "55672")));
        cf.setUsername(System.getenv().getOrDefault("MEDSLOT_MQ_USER", "medslot"));
        cf.setPassword(System.getenv().getOrDefault("MEDSLOT_MQ_PASSWORD", readSecret("deploy/.secrets/mq_password")));
        return cf;
    }

    private static String readSecret(String path) {
        try {
            var p = java.nio.file.Path.of(path);
            if (!java.nio.file.Files.exists(p)) p = java.nio.file.Path.of("..").resolve(path);
            if (!java.nio.file.Files.exists(p)) p = java.nio.file.Path.of("../..").resolve(path);
            return java.nio.file.Files.readString(p).trim();
        } catch (Exception e) {
            return "medslot_dev_password";
        }
    }

    @Test
    void fullReliableExpiryPipelineFaultsAckLossConfirmedGuardAndBrokerFallback() throws Exception {
        String tk = "mq01b-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tenantId = identity.bootstrap(tk, "MQ Tenant", "admin1", PASS).id();
        Actor admin = identity.authenticate(identity.login(tk, "admin1", PASS).token());
        UUID deptId = identity.createDepartment(admin, tenantId, "rad", "Radiology").id();
        UUID patId = identity.createPatient(admin, tenantId, "pat-1", "Patient 1").id();
        identity.createPatientAccount(admin, tenantId, patId, "pat1", PASS);
        Actor pat = identity.authenticate(identity.login(tk, "pat1", PASS).token());

        UUID stM = identity.createStaff(admin, tenantId, deptId, "st-1", "Tech 1").id();
        UUID stR = identity.createStaffResource(admin, tenantId, deptId, stM, StaffResourceKind.TECHNICIAN).id();
        LocalDate day = LocalDate.of(2030, 9, 10);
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
        var cons = identity.createConsumable(admin, tenantId, UUID.randomUUID(), deptId, "dye-1", "Dye 1", "ml", 10);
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
        identity.publishExamRule(admin, tenantId, ex.id(), v, "Pub MQ");

        var bookingSvc = new SchedulePlanService(ds, identity, null);
        var pipeline = new HoldExpiryPipeline(ds, identity);

        var constraints = new OrderCandidateFacade.PatientConstraintInput(
            Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
            null, false, true, null, 2, List.of());

        // 1. Create Hold #1 (will be expired strictly via RabbitMQ consumer, NO PG sweeper called!)
        UUID ord1 = UUID.randomUUID();
        identity.createExamOrder(admin, tenantId, ord1, patId, List.of(new OrderItemInput(UUID.randomUUID(), ex.id(), List.of())));
        var p1 = bookingSvc.generatePlans(pat, tenantId, ord1, 1L, winStart, winEnd, constraints).plans().getFirst();
        var h1 = bookingSvc.createHold(pat, tenantId, new HoldCommand(p1.planId(), p1.planDigest(), UUID.randomUUID()));
        assertEquals(1L, jdbc.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, tenantId, cons.id()));

        String queuePrefix = "q01b_" + UUID.randomUUID().toString().substring(0, 8);
        try (Connection conn = rabbitFactory().newConnection()) {
            Channel ch = conn.createChannel();
            String queue = HoldExpiryPipeline.declareTopology(ch, queuePrefix, tenantId);
            try {
                // 1a. Verify eventType isolation: UnitDayPlanChanged claim must NOT touch HoldExpiryDue
                // Force timer due ONLY (not booking_hold.expires_at yet!) to test EARLY delivery (NOT_DUE -> RETRY, not consumed!)
                jdbc.update("UPDATE durable_timer SET due_at = clock_timestamp() - interval '1 second' WHERE tenant_id = ?", tenantId.toString());
                assertEquals(1, pipeline.scanTimers(10));

                // UnitDayPlanChanged claim must not steal HoldExpiryDue
                var unitClaims = pipeline.deliveryStore().claimForTenantAndEventType(tenantId.toString(), UnitDayProjectionPipeline.EVENT_TYPE, 10, Duration.ofSeconds(10));
                assertTrue(unitClaims.stream().noneMatch(c -> c.envelope().contains("\"HoldExpiryDue\"")));

                assertEquals(1, pipeline.publishDueEvents(ch, tenantId, Duration.ofSeconds(10)));
                // Early arrival before booking_hold.expires_at -> rolls back inbox & NACK-requeues!
                assertEquals(TransactionalInbox.Result.RETRY, pipeline.consumeOne(ch, queue, tenantId, "c-expiry"));
                assertEquals("HELD", jdbc.queryForObject("SELECT state FROM booking_hold WHERE tenant_id=? AND id=?", String.class, tenantId, h1.holdId()));
                assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM inbox_event WHERE tenant_id=?", Integer.class, tenantId.toString()));

                // 1b. Now expire booking_hold in DB and inject handler fault AFTER_BALANCE_RESTORE -> rollback + RETRY!
                jdbc.update("UPDATE booking_hold SET created_at = clock_timestamp() - interval '10 seconds', expires_at = clock_timestamp() - interval '1 second' WHERE tenant_id=? AND id=?", tenantId, h1.holdId());
                assertEquals(TransactionalInbox.Result.RETRY, pipeline.consumeOne(ch, queue, tenantId, "c-expiry",
                    fp -> { if (fp == ExpiryFaultPoint.AFTER_BALANCE_RESTORE) throw new RuntimeException("injected fault"); }, () -> {}));
                assertEquals("HELD", jdbc.queryForObject("SELECT state FROM booking_hold WHERE tenant_id=? AND id=?", String.class, tenantId, h1.holdId()));
                assertEquals(1L, jdbc.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, tenantId, cons.id()));

                // 1c. Simulate ACK loss after commit (afterCommit throws BEFORE basicAck!)
                assertThrows(RuntimeException.class, () -> pipeline.consumeOne(ch, queue, tenantId, "c-expiry",
                    fp -> {}, () -> { throw new RuntimeException("simulated crash before ACK"); }));
                // DB commit IS durable: hold released strictly by MQ consumer!
                assertEquals("EXPIRED", jdbc.queryForObject("SELECT state FROM booking_hold WHERE tenant_id=? AND id=?", String.class, tenantId, h1.holdId()));
                assertEquals(0L, jdbc.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, tenantId, cons.id()));
                assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM inbox_event WHERE tenant_id=?", Integer.class, tenantId.toString()));

                // Reopen channel so unacked message is redelivered by RabbitMQ -> deduplicated as DUPLICATE with zero double-restore!
                ch.close();
                try (Channel ch2 = conn.createChannel()) {
                    assertEquals(TransactionalInbox.Result.DUPLICATE, pipeline.consumeOne(ch2, queue, tenantId, "c-expiry"));
                    assertEquals(0L, jdbc.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, tenantId, cons.id()));

                    // 2. Confirmed Hold MUST NEVER be released by a late MQ HoldExpiryDue message!
                    UUID ord2 = UUID.randomUUID();
                    identity.createExamOrder(admin, tenantId, ord2, patId, List.of(new OrderItemInput(UUID.randomUUID(), ex.id(), List.of())));
                    var p2 = bookingSvc.generatePlans(pat, tenantId, ord2, 1L, winStart, winEnd, constraints).plans().getFirst();
                    var h2 = bookingSvc.createHold(pat, tenantId, new HoldCommand(p2.planId(), p2.planDigest(), UUID.randomUUID()));
                    var conf2 = bookingSvc.confirmHold(pat, tenantId,
                        new ConfirmCommand(h2.holdId(), h2.currentVersion(), p2.planDigest(), UUID.randomUUID()));
                    assertEquals("CONFIRMED", conf2.appointmentStatus());

                    // Force timer due and deliver late HoldExpiryDue to RabbitMQ
                    jdbc.update("UPDATE durable_timer SET due_at = clock_timestamp() - interval '1 second' WHERE tenant_id = ? AND state = 'WAITING'", tenantId.toString());
                    assertEquals(1, pipeline.scanTimers(10));
                    assertEquals(1, pipeline.publishDueEvents(ch2, tenantId, Duration.ofSeconds(10)));
                    assertEquals(TransactionalInbox.Result.APPLIED, pipeline.consumeOne(ch2, queue, tenantId, "c-expiry"));
                    // Hold stays CONFIRMED and stock remains reserved!
                    assertEquals("CONFIRMED", jdbc.queryForObject("SELECT state FROM booking_hold WHERE tenant_id=? AND id=?", String.class, tenantId, h2.holdId()));
                    assertEquals(1L, jdbc.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, tenantId, cons.id()));

                    // 3. Broker-down fallback: Hold #3 expires without publishing to MQ -> PG sweeper recovers it cleanly!
                    UUID ord3 = UUID.randomUUID();
                    identity.createExamOrder(admin, tenantId, ord3, patId, List.of(new OrderItemInput(UUID.randomUUID(), ex.id(), List.of())));
                    var p3 = bookingSvc.generatePlans(pat, tenantId, ord3, 1L, winStart, winEnd, constraints).plans().getFirst();
                    var h3 = bookingSvc.createHold(pat, tenantId, new HoldCommand(p3.planId(), p3.planDigest(), UUID.randomUUID()));
                    assertEquals(2L, jdbc.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, tenantId, cons.id()));
                    jdbc.update("UPDATE booking_hold SET created_at = clock_timestamp() - interval '10 seconds', expires_at = clock_timestamp() - interval '1 second' WHERE tenant_id=? AND id=?", tenantId, h3.holdId());
                    assertEquals(1, bookingSvc.sweepDueHolds(10));
                    assertEquals("EXPIRED", jdbc.queryForObject("SELECT state FROM booking_hold WHERE tenant_id=? AND id=?", String.class, tenantId, h3.holdId()));
                    assertEquals(1L, jdbc.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, tenantId, cons.id()));

                    System.out.println("D04_01B_MQ_EXPIRY_EVIDENCE: earlyRetry=PASS faultRollback=PASS ackLossDedup=PASS confirmedGuard=PASS pgFallback=PASS");
                    ch2.queueDelete(queue);
                }
            } finally {
                if (ch.isOpen()) {
                    try { ch.queueDelete(queue); } catch (Exception ignored) {}
                }
            }
        }
    }
}
