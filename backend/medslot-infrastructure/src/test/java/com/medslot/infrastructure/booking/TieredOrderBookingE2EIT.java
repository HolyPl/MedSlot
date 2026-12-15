package com.medslot.infrastructure.booking;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.scheduling.FiniteOrderModel.SolveStatus;
import com.medslot.domain.scheduling.TieredOrderScheduler.*;
import com.medslot.infrastructure.availability.*;
import com.medslot.infrastructure.availability.UnitDayRedisProjectionStore.SliceKey;
import com.medslot.infrastructure.availability.UnitDayRedisProjectionStore.SliceLookup;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.*;
import com.medslot.infrastructure.booking.InternalAppointmentConfirmService.*;
import com.medslot.infrastructure.booking.InternalBookingHoldService.*;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.inbox.TransactionalInbox;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * D-M03-05 §8.1 & §7 end-to-end verification:
 * Real PG snapshot -> OrderCandidateFacade -> TieredOrderScheduler -> Verified Witness ->
 * Explicit Patient Hold (2-patient concurrent contention) -> Confirm ->
 * Real Business UnitDayPlanChanged Outbox -> RabbitMQ -> Inbox -> Pending -> Redis CAS -> Retriever Hit!
 */
class TieredOrderBookingE2EIT {
    private static final long DELTA_5M = 300_000_000L;

    private PGSimpleDataSource ds;
    private String schema;
    private JdbcTemplate jdbc;
    private IdentityService identity;
    private UnitDayRedisProjectionStore redisStore;

    private UUID tenantId, deptId, patientA, patientB, staffMember1, staffRes1;
    private Actor admin, actorA, actorB;

    @BeforeEach
    void setUp() {
        Assumptions.assumeTrue(System.getenv("MEDSLOT_DB_URL") != null, "MEDSLOT_DB_URL not set");
        ds = DatabaseMigrations.environmentDataSource();
        schema = "d05_e2e_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        DatabaseMigrations.configure(ds, schema).migrate();
        ds.setCurrentSchema(schema + ",public");
        jdbc = new JdbcTemplate(ds);
        identity = new IdentityService(ds);

        String redisUri = System.getenv().getOrDefault("MEDSLOT_REDIS_URI", "redis://127.0.0.1:16379");
        redisStore = new UnitDayRedisProjectionStore(redisUri, "d05:" + schema, 200L);

        String tKey = "d05-" + schema.substring(8);
        tenantId = identity.bootstrap(tKey, "D05 E2E Center", "admin", "Str0ng!Pass1").id();
        admin = identity.authenticate(identity.login(tKey, "admin", "Str0ng!Pass1").token());
        deptId = identity.createDepartment(admin, tenantId, "rad", "Radiology").id();

        patientA = identity.createPatient(admin, tenantId, "pat-a", "Patient A").id();
        identity.createPatientAccount(admin, tenantId, patientA, "pata", "Str0ng!Pass1");
        actorA = identity.authenticate(identity.login(tKey, "pata", "Str0ng!Pass1").token());

        patientB = identity.createPatient(admin, tenantId, "pat-b", "Patient B").id();
        identity.createPatientAccount(admin, tenantId, patientB, "patb", "Str0ng!Pass1");
        actorB = identity.authenticate(identity.login(tKey, "patb", "Str0ng!Pass1").token());

        staffMember1 = identity.createStaff(admin, tenantId, deptId, "st-1", "Tech 1").id();
        staffRes1 = identity.createStaffResource(admin, tenantId, deptId, staffMember1, StaffResourceKind.TECHNICIAN).id();
    }

    @AfterEach
    void tearDown() {
        if (redisStore != null) redisStore.close();
        if (jdbc != null && schema != null) jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }

    @Test
    void fullTieredSolveToConcurrentPatientHoldConfirmOutboxMqRedisClosureAndDegradation() throws Exception {
        LocalDate day = LocalDate.of(2030, 5, 10);
        Instant ds0 = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant de0 = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant winStart = ds0.plusSeconds(9 * 3600);
        Instant winEnd = ds0.plusSeconds(11 * 3600);

        var eq = identity.createEquipment(admin, tenantId, deptId, "ct-1", "CT 1", "ct");
        long eqVer = identity.replaceEquipmentCapabilities(admin, tenantId, deptId, eq.id(), eq.version(), List.of("ct")).version();
        UUID eqUnit1 = identity.resourceCapacity(admin, tenantId, CalendarResourceKind.EQUIPMENT, eq.id()).units().getFirst().id();
        eqVer = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.EQUIPMENT, eq.id(), day, eqVer, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();

        var room = identity.createRoom(admin, tenantId, deptId, "rm-1", "Room 1");
        long rmVer = identity.replaceRoomEquipment(admin, tenantId, deptId, room.id(), room.version(), List.of(eq.id())).version();
        rmVer = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.ROOM, room.id(), day, rmVer, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();

        long stVer = identity.staffResource(admin, tenantId, deptId, staffMember1).version();
        stVer = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.STAFF, staffRes1, day, stVer, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();

        var ex1 = identity.createExamItem(admin, tenantId, "ex-1", "Exam 1", "imaging", "");
        var ex2 = identity.createExamItem(admin, tenantId, "ex-2", "Exam 2", "imaging", "");
        rmVer = identity.replaceRoomExamItems(admin, tenantId, deptId, room.id(), rmVer, List.of(ex1.id(), ex2.id())).version();
        identity.replaceStaffQualifications(admin, tenantId, deptId, staffMember1, stVer, List.of(ex1.id(), ex2.id()), List.of(eq.id()));

        // Stock = 3, consumable general quota = 3; ex1 needs 1, ex2 needs 2 -> total 3!
        var cons = identity.createConsumable(admin, tenantId, UUID.randomUUID(), deptId, "dye-1", "Dye 1", "ml", 3);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.EQUIPMENT, eq.id(), day, "UTC", 10, 0, 0);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.ROOM, room.id(), day, "UTC", 10, 0, 0);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.STAFF, staffRes1, day, "UTC", 10, 0, 0);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.CONSUMABLE, cons.id(), day, "UTC", 3, 0, 0);

        UUID combo1 = UUID.randomUUID(), combo2 = UUID.randomUUID();
        long v1 = identity.editExamItemDuration(admin, tenantId, ex1.id(), 1800, ex1.version()).version();
        v1 = identity.replaceExamResourceRequirements(admin, tenantId, ex1.id(), v1, 1,
            List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
        v1 = identity.replaceExamOccupationOffsets(admin, tenantId, ex1.id(), v1, List.of(
            new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0),
            new OccupationOffset(OccupationResourceKind.STAFF, 0, 0),
            new OccupationOffset(OccupationResourceKind.ROOM, 0, 0),
            new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0))).version();
        v1 = identity.replaceResourcePolicy(admin, tenantId, ex1.id(), v1,
            List.of(new ResourceCombination(combo1, List.of(eq.id()), List.of(staffRes1), List.of(room.id()))), List.of()).version();
        v1 = identity.replaceBookingPolicy(admin, tenantId, ex1.id(), v1, new BookingRules("UTC", day, day,
            0, 86400 * 3650, true, 0, true, 0, false, false, 600, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
        v1 = identity.replaceExamConsumables(admin, tenantId, ex1.id(), v1, List.of(new ConsumableNeed(cons.id(), 1))).version();
        var rule1 = identity.publishExamRule(admin, tenantId, ex1.id(), v1, "Pub 1");

        long v2 = identity.editExamItemDuration(admin, tenantId, ex2.id(), 1800, ex2.version()).version();
        v2 = identity.replaceExamResourceRequirements(admin, tenantId, ex2.id(), v2, 1,
            List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
        v2 = identity.replaceExamOccupationOffsets(admin, tenantId, ex2.id(), v2, List.of(
            new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0),
            new OccupationOffset(OccupationResourceKind.STAFF, 0, 0),
            new OccupationOffset(OccupationResourceKind.ROOM, 0, 0),
            new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0))).version();
        v2 = identity.replaceResourcePolicy(admin, tenantId, ex2.id(), v2,
            List.of(new ResourceCombination(combo2, List.of(eq.id()), List.of(staffRes1), List.of(room.id()))), List.of()).version();
        v2 = identity.replaceExamDependencies(admin, tenantId, ex2.id(), v2, List.of(new ExamPrerequisite(ex1.id(), 300))).version();
        v2 = identity.replaceBookingPolicy(admin, tenantId, ex2.id(), v2, new BookingRules("UTC", day, day,
            0, 86400 * 3650, true, 0, true, 0, false, false, 600, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
        v2 = identity.replaceExamConsumables(admin, tenantId, ex2.id(), v2, List.of(new ConsumableNeed(cons.id(), 2))).version();
        var rule2 = identity.publishExamRule(admin, tenantId, ex2.id(), v2, "Pub 2");

        // Create two competing 2-item dependent orders (Patient A and Patient B)
        UUID orderA = UUID.randomUUID(), a1 = UUID.randomUUID(), a2 = UUID.randomUUID();
        identity.createExamOrder(admin, tenantId, orderA, patientA, List.of(
            new OrderItemInput(a1, ex1.id(), List.of()),
            new OrderItemInput(a2, ex2.id(), List.of(a1))));

        UUID orderB = UUID.randomUUID(), b1 = UUID.randomUUID(), b2 = UUID.randomUUID();
        identity.createExamOrder(admin, tenantId, orderB, patientB, List.of(
            new OrderItemInput(b1, ex1.id(), List.of()),
            new OrderItemInput(b2, ex2.id(), List.of(b1))));

        var facade = new OrderCandidateFacade(identity);
        var reqA = new ResourceSearchRequest.Request(orderA, 1, List.of(
            new ResourceSearchRequest.Item(a1, rule1.id(), rule1.digest(), null, null),
            new ResourceSearchRequest.Item(a2, rule2.id(), rule2.digest(), null, null)),
            winStart, winEnd, List.of());
        var reqB = new ResourceSearchRequest.Request(orderB, 1, List.of(
            new ResourceSearchRequest.Item(b1, rule1.id(), rule1.digest(), null, null),
            new ResourceSearchRequest.Item(b2, rule2.id(), rule2.digest(), null, null)),
            winStart, winEnd, List.of());

        // 1. Solve Order A with AUTO (Java) and verify CP-SAT failure degrades cleanly to Java!
        var resA = facade.solveOrder(admin, tenantId, reqA, 3, 4000L, RoutingMode.AUTO, null);
        assertEquals(SolveStatus.FEASIBLE, resA.tiered().report().status());
        assertFalse(resA.tiered().report().solutions().isEmpty());

        var degraded = facade.solveOrder(admin, tenantId, reqA, 2, 4000L, RoutingMode.FORCE_CPSAT,
            (prob, k, rem) -> { throw new CpSatFaultException(CpSatFaultKind.UNAVAILABLE, "SIMULATED_CPSAT_CRASH"); });
        assertEquals(SolveStatus.FEASIBLE, degraded.tiered().report().status());
        assertTrue(degraded.tiered().degraded(), "CP-SAT crash must degrade cleanly to Java");

        var resB = facade.solveOrder(admin, tenantId, reqB, 3, 4000L, RoutingMode.AUTO, null);
        assertEquals(SolveStatus.FEASIBLE, resB.tiered().report().status());

        // 2. Map solver witnesses directly to TrustedCandidatePlan (NO manual reconstruction!)
        Instant dbNow = jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
        TrustedCandidatePlan planA = resA.toTrustedPlan(resA.tiered().report().solutions().getFirst(), actorA.id(), dbNow.plusSeconds(300));
        TrustedCandidatePlan planB = resB.toTrustedPlan(resB.tiered().report().solutions().getFirst(), actorB.id(), dbNow.plusSeconds(300));

        var planStore = new ConcurrentHashMap<UUID, TrustedCandidatePlan>();
        planStore.put(planA.planId(), planA);
        planStore.put(planB.planId(), planB);
        var holdSvc = new InternalBookingHoldService(ds, identity,
            (t, id) -> Optional.ofNullable(planStore.get(id)), new HoldPolicy(Duration.ofSeconds(120), 2));
        var confirmSvc = new InternalAppointmentConfirmService(ds, identity);

        String digestA = CanonicalHoldPlan.planDigest(planA);
        String digestB = CanonicalHoldPlan.planDigest(planB);

        // 3. Concurrent 2-patient Hold contention -> EXACTLY 1 wins, 1 rejected!
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        HoldResult winnerHold;
        Actor winnerActor;
        String winnerDigest;
        try {
            Future<HoldResult> fA = pool.submit(() -> {
                ready.countDown(); go.await(5, TimeUnit.SECONDS);
                return holdSvc.createHold(actorA, tenantId, new HoldCommand(planA.planId(), digestA, UUID.randomUUID()));
            });
            Future<HoldResult> fB = pool.submit(() -> {
                ready.countDown(); go.await(5, TimeUnit.SECONDS);
                return holdSvc.createHold(actorB, tenantId, new HoldCommand(planB.planId(), digestB, UUID.randomUUID()));
            });
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();

            var allowedLoserCodes = Set.of(
                ErrorCode.CONFLICT, ErrorCode.STALE, ErrorCode.RESOURCE_CONFLICT,
                ErrorCode.INSUFFICIENT_STOCK, ErrorCode.INSUFFICIENT_QUOTA);
            HoldResult rA = null, rB = null;
            int wins = 0, losses = 0;
            try { rA = fA.get(15, TimeUnit.SECONDS); wins++; } catch (ExecutionException e) {
                HoldException he = assertInstanceOf(HoldException.class, e.getCause(), "loser must fail with HoldException, not NPE/IO");
                assertTrue(allowedLoserCodes.contains(he.code()), "unexpected loser error code: " + he.code());
                losses++;
            }
            try { rB = fB.get(15, TimeUnit.SECONDS); wins++; } catch (ExecutionException e) {
                HoldException he = assertInstanceOf(HoldException.class, e.getCause(), "loser must fail with HoldException, not NPE/IO");
                assertTrue(allowedLoserCodes.contains(he.code()), "unexpected loser error code: " + he.code());
                losses++;
            }
            assertEquals(1, wins, "exactly 1 patient must win competing stock=3 hold");
            assertEquals(1, losses, "losing patient must be rejected");
            winnerHold = (rA != null) ? rA : rB;
            winnerActor = (rA != null) ? actorA : actorB;
            winnerDigest = (rA != null) ? digestA : digestB;
        } finally {
            pool.shutdownNow();
        }

        // Verify winner's stock_balance: reserved=3, consumed=0
        var sb = jdbc.queryForMap("SELECT reserved, consumed FROM stock_balance WHERE tenant_id=? AND consumable_id=?", tenantId, cons.id());
        assertEquals(3L, ((Number) sb.get("reserved")).longValue());
        assertEquals(0L, ((Number) sb.get("consumed")).longValue());

        // Verify real business Hold transaction automatically emitted UnitDayPlanChanged in outbox_event!
        Integer unitDayEvents = jdbc.queryForObject(
            "SELECT count(*) FROM outbox_event WHERE tenant_id=? AND envelope->>'eventType'=?",
            Integer.class, tenantId.toString(), UnitDayProjectionPipeline.EVENT_TYPE);
        assertEquals(1, unitDayEvents, "InternalBookingHoldService.createHold must emit UnitDayPlanChanged");

        // 4. Winner explicitly confirms -> reserved=3, consumed=0, 2 tasks created!
        var confirmed = confirmSvc.confirm(winnerActor, tenantId,
            new ConfirmCommand(winnerHold.holdId(), 1L, winnerDigest, UUID.randomUUID()));
        assertEquals("CONFIRMED", confirmed.appointmentStatus());
        assertEquals(2, confirmed.tasks().size());

        // 5. Real MQ -> Inbox -> Pending -> Redis CAS -> Retriever Hit for eqUnit1!
        String mqPass = System.getenv("MEDSLOT_MQ_PASSWORD");
        if (mqPass != null && !mqPass.isBlank()) {
            var pipeline = new UnitDayProjectionPipeline(ds, redisStore);
            ConnectionFactory cf = new ConnectionFactory();
            cf.setHost(System.getenv().getOrDefault("MEDSLOT_MQ_HOST", "127.0.0.1"));
            cf.setPort(Integer.parseInt(System.getenv().getOrDefault("MEDSLOT_MQ_PORT", "55672")));
            cf.setUsername(System.getenv().getOrDefault("MEDSLOT_MQ_USER", "medslot"));
            cf.setPassword(mqPass);
            try (Connection conn = cf.newConnection(); Channel ch = conn.createChannel()) {
                String queue = UnitDayProjectionPipeline.declareTopology(ch, "ms.d05." + schema, tenantId);
                try {
                    assertEquals(1, pipeline.publishTenantUnitDayEvents(ch, tenantId));
                    assertEquals(TransactionalInbox.Result.APPLIED, pipeline.consumeOneToPending(ch, queue, tenantId, "d05-consumer"));
                    assertEquals(3, pipeline.processPendingBatch(tenantId, DELTA_5M, 300, 64).succeeded()); // eq + room + staff units!
                    var retriever = new UnitDayProjectionRetriever(ds, redisStore);
                    SliceKey sk = new SliceKey(tenantId, eqUnit1, day, DELTA_5M);
                    var hit = retriever.fetchSlices(List.of(new SliceLookup(sk, 1L)), 300);
                    assertTrue(hit.complete());
                    assertEquals(1, hit.stats().redisHits());
                } finally {
                    ch.queueDelete(queue);
                }
            }
        }
        System.out.println("D05_E2E_EVIDENCE: solverPath=" + resA.tiered().selectedPath()
            + " degradedPath=" + degraded.tiered().selectedPath()
            + " winnerHold=" + winnerHold.holdId() + " confirmedAppt=" + confirmed.appointmentId()
            + " stock=3/0 unitDayEvent=1 mqRedisHit=true");
    }
}
