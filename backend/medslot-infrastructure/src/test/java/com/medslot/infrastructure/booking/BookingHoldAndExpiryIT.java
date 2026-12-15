package com.medslot.infrastructure.booking;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.infrastructure.availability.*;
import com.medslot.infrastructure.availability.AvailabilityFacts.*;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.*;
import com.medslot.infrastructure.booking.HoldExpiryService.ExpiryFaultPoint;
import com.medslot.infrastructure.booking.HoldExpiryService.ReleaseOutcome;
import com.medslot.infrastructure.booking.InternalBookingHoldService.FaultPoint;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.timer.DurableTimer;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase II write-side & joint read-write verification (r3 §8.3–§8.7, ADR-002 limited decision).
 * Runs against real PostgreSQL 17 with real independent connections, barriers, Outbox, and DurableTimer.
 */
class BookingHoldAndExpiryIT {
    private static final String PASSWORD = "SyntheticPassword!2026";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private PGSimpleDataSource ds;
    private JdbcTemplate jdbc;
    private String schema;
    private IdentityService identity;
    private Actor admin;
    private UUID tenantId;
    private String tenantKey;
    private UUID deptId;

    private UUID patientA;
    private Actor actorA;
    private UUID patientB;
    private Actor actorB;

    private LocalDate futureDay;
    private Instant t0900, t0930, t1030;

    @BeforeEach
    void setup() {
        ds = DatabaseMigrations.environmentDataSource();
        schema = "r3_hold_" + UUID.randomUUID().toString().replace("-", "");
        DatabaseMigrations.configure(ds, schema).migrate();
        ds.setCurrentSchema(schema + ",public");
        jdbc = new JdbcTemplate(ds);
        identity = new IdentityService(ds);

        tenantKey = "r3h-" + UUID.randomUUID().toString().substring(0, 8);
        var tenant = identity.bootstrap(tenantKey, "R3 Hold Center", "admin", PASSWORD);
        tenantId = tenant.id();
        admin = identity.authenticate(identity.login(tenantKey, "admin", PASSWORD).token());
        deptId = identity.createDepartment(admin, tenantId, "imaging", "Imaging").id();

        patientA = identity.createPatient(admin, tenantId, "pat-a", "Patient A").id();
        identity.createPatientAccount(admin, tenantId, patientA, "pat-a-user", PASSWORD);
        actorA = identity.authenticate(identity.login(tenantKey, "pat-a-user", PASSWORD).token());

        patientB = identity.createPatient(admin, tenantId, "pat-b", "Patient B").id();
        identity.createPatientAccount(admin, tenantId, patientB, "pat-b-user", PASSWORD);
        actorB = identity.authenticate(identity.login(tenantKey, "pat-b-user", PASSWORD).token());

        // Relative to database clock so BOOK lead-time windows always stay valid.
        Instant dbNow = jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
        futureDay = dbNow.atOffset(ZoneOffset.UTC).toLocalDate().plusDays(5);
        t0900 = futureDay.atTime(9, 0).toInstant(ZoneOffset.UTC);
        t0930 = futureDay.atTime(9, 30).toInstant(ZoneOffset.UTC);
        t1030 = futureDay.atTime(10, 30).toInstant(ZoneOffset.UTC);
    }

    @AfterEach
    void cleanup() {
        if (jdbc != null && schema != null) {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    private record TwoItemFixture(
        UUID eqId, long eqVer, UUID unit1, UUID unit2,
        UUID consId,
        UUID eqQuotaId, long eqQuotaVer,
        UUID consQuotaId, long consQuotaVer,
        UUID exam1Id, UUID combo1, RuleSnapshot rule1,
        UUID exam2Id, UUID combo2, RuleSnapshot rule2,
        UUID orderA, UUID itemA1, UUID itemA2,
        UUID orderB, UUID itemB1, UUID itemB2
    ) {}

    private TwoItemFixture setupTwoItemFixture(int eqGeneral, int eqReserved, int consInit, int consGeneral) {
        var eq = identity.createEquipment(admin, tenantId, deptId, "ct-1", "CT 1", "ct");
        var cap = identity.increaseResourceCapacity(admin, tenantId, CalendarResourceKind.EQUIPMENT, eq.id(), eq.version(), 2);
        UUID unit1 = cap.units().get(0).id();
        UUID unit2 = cap.units().get(1).id();
        long eqVer = identity.replaceEquipmentCapabilities(admin, tenantId, deptId, eq.id(), cap.version(), List.of("ct")).version();
        eqVer = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.EQUIPMENT, eq.id(), futureDay, eqVer, "UTC",
            List.of(new CalendarWindow(t0900, t1030)), List.of()).version();

        var cons = identity.createConsumable(admin, tenantId, UUID.randomUUID(), deptId, "dye-1", "Dye 1", "ml", consInit);
        var eqQ = identity.putResourceQuota(admin, tenantId, QuotaResourceKind.EQUIPMENT, eq.id(), futureDay, "UTC", eqGeneral, eqReserved, 0);
        var consQ = identity.putResourceQuota(admin, tenantId, QuotaResourceKind.CONSUMABLE, cons.id(), futureDay, "UTC", consGeneral, 0, 0);

        var ex1 = identity.createExamItem(admin, tenantId, "ex-1", "Exam 1", "imaging", "");
        long v1 = identity.editExamItemDuration(admin, tenantId, ex1.id(), 1200, ex1.version()).version();
        v1 = identity.replaceExamResourceRequirements(admin, tenantId, ex1.id(), v1, 0, List.of(new EquipmentNeed("ct", 1)), List.of()).version();
        v1 = identity.replaceExamOccupationOffsets(admin, tenantId, ex1.id(), v1, List.of(
            new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0),
            new OccupationOffset(OccupationResourceKind.STAFF, 0, 0),
            new OccupationOffset(OccupationResourceKind.ROOM, 0, 0),
            new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0))).version();
        UUID combo1 = UUID.randomUUID();
        v1 = identity.replaceResourcePolicy(admin, tenantId, ex1.id(), v1,
            List.of(new ResourceCombination(combo1, List.of(eq.id()), List.of(), List.of())), List.of()).version();
        v1 = identity.replaceBookingPolicy(admin, tenantId, ex1.id(), v1, new BookingRules("UTC", futureDay, futureDay.plusDays(1),
            0, 30 * 86400, true, 0, true, 0, false, false, 600, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
        v1 = identity.replaceExamConsumables(admin, tenantId, ex1.id(), v1, List.of(new ConsumableNeed(cons.id(), 2))).version();
        var rule1 = identity.publishExamRule(admin, tenantId, ex1.id(), v1, "Pub 1");

        var ex2 = identity.createExamItem(admin, tenantId, "ex-2", "Exam 2", "imaging", "");
        long v2 = identity.editExamItemDuration(admin, tenantId, ex2.id(), 1200, ex2.version()).version();
        v2 = identity.replaceExamResourceRequirements(admin, tenantId, ex2.id(), v2, 0, List.of(new EquipmentNeed("ct", 1)), List.of()).version();
        v2 = identity.replaceExamOccupationOffsets(admin, tenantId, ex2.id(), v2, List.of(
            new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0),
            new OccupationOffset(OccupationResourceKind.STAFF, 0, 0),
            new OccupationOffset(OccupationResourceKind.ROOM, 0, 0),
            new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0))).version();
        UUID combo2 = UUID.randomUUID();
        v2 = identity.replaceResourcePolicy(admin, tenantId, ex2.id(), v2,
            List.of(new ResourceCombination(combo2, List.of(eq.id()), List.of(), List.of())), List.of()).version();
        v2 = identity.replaceExamDependencies(admin, tenantId, ex2.id(), v2, List.of(new ExamPrerequisite(ex1.id(), 600))).version();
        v2 = identity.replaceBookingPolicy(admin, tenantId, ex2.id(), v2, new BookingRules("UTC", futureDay, futureDay.plusDays(1),
            0, 30 * 86400, true, 0, true, 0, false, false, 600, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
        v2 = identity.replaceExamConsumables(admin, tenantId, ex2.id(), v2, List.of(new ConsumableNeed(cons.id(), 1))).version();
        var rule2 = identity.publishExamRule(admin, tenantId, ex2.id(), v2, "Pub 2");

        UUID orderA = UUID.randomUUID(), itemA1 = UUID.randomUUID(), itemA2 = UUID.randomUUID();
        identity.createExamOrder(admin, tenantId, orderA, patientA, List.of(
            new OrderItemInput(itemA1, ex1.id(), List.of()),
            new OrderItemInput(itemA2, ex2.id(), List.of(itemA1))));

        UUID orderB = UUID.randomUUID(), itemB1 = UUID.randomUUID(), itemB2 = UUID.randomUUID();
        identity.createExamOrder(admin, tenantId, orderB, patientB, List.of(
            new OrderItemInput(itemB1, ex1.id(), List.of()),
            new OrderItemInput(itemB2, ex2.id(), List.of(itemB1))));

        return new TwoItemFixture(eq.id(), eqVer, unit1, unit2, cons.id(), eqQ.id(), eqQ.version(),
            consQ.id(), consQ.version(), ex1.id(), combo1, rule1, ex2.id(), combo2, rule2,
            orderA, itemA1, itemA2, orderB, itemB1, itemB2);
    }

    private TrustedCandidatePlan buildPlan(TwoItemFixture f, Actor actor, UUID patientId, UUID orderId,
                                           UUID item1, UUID item2, UUID unitId, Instant planExpiry,
                                           ExpectedFactVersions factVersions) {
        var rVers = List.of(new ResourceVersion(CalendarResourceKind.EQUIPMENT, f.eqId(), f.eqVer()));
        var qExps = List.of(
            new QuotaExpectation(f.eqQuotaId(), f.eqQuotaVer()),
            new QuotaExpectation(f.consQuotaId(), f.consQuotaVer()));
        var uChoice = List.of(new ResourceUnitChoice(CalendarResourceKind.EQUIPMENT, f.eqId(), unitId));
        return new TrustedCandidatePlan(tenantId, actor.id(), patientId, orderId, 1, UUID.randomUUID(),
            CanonicalHoldPlan.truncateToMicros(planExpiry), t0900, t1030, List.of(),
            List.of(
                new PlanItem(item1, f.rule1().id(), f.rule1().digest(), f.combo1(), List.of(), uChoice, rVers, qExps, t0900),
                new PlanItem(item2, f.rule2().id(), f.rule2().digest(), f.combo2(), List.of(), uChoice, rVers, qExps, t0930)),
            factVersions);
    }

    private record SnapshotObservation(
        AvailabilitySnapshot.Snapshot config,
        AuthorityFacts facts,
        InternalAvailabilityEvaluator.EvaluationResult eval
    ) {}

    private ExpectedFactVersions fullFactVersions(TwoItemFixture f, UUID patientId, UUID unitId,
                                                  long stockVer, long eqQVer, long consQVer,
                                                  long patDayVer, long unitDayVer, long patUsageVer, long unitUsageVer) {
        return new ExpectedFactVersions(
            Map.of(f.consId(), stockVer),
            Map.of(f.eqQuotaId(), eqQVer, f.consQuotaId(), consQVer),
            Map.of(new OccupancyDayKey("PATIENT", patientId, futureDay), patDayVer,
                   new OccupancyDayKey("UNIT", unitId, futureDay), unitDayVer),
            Map.of(new UsageSubjectKey("PATIENT", patientId), patUsageVer,
                   new UsageSubjectKey("UNIT", unitId), unitUsageVer));
    }

    private SnapshotObservation observeSameSnapshot(TwoItemFixture f, UUID orderId, UUID item1, UUID item2) {
        var req = new ResourceSearchRequest.Request(orderId, 1, List.of(
            new ResourceSearchRequest.Item(item1, f.rule1().id(), f.rule1().digest(), null, null),
            new ResourceSearchRequest.Item(item2, f.rule2().id(), f.rule2().digest(), null, null)),
            t0900, t1030, List.of());
        var reader = new AvailabilitySnapshotReader(MAPPER);
        return identity.withReadOnlySnapshot(admin, tenantId, ctx -> {
            var cfg = reader.read(ctx, req, SearchBudgets.defaults());
            var facts = AuthorityFactsReader.readInSameSnapshot(ctx, cfg, t0900, t1030);
            var eval = InternalAvailabilityEvaluator.evaluate(cfg, req, facts, SearchBudgets.defaults());
            return new SnapshotObservation(cfg, facts, eval);
        });
    }

    @Test
    void jointReadWriteFourStateLifecycleAndSecondPatientRebooking() throws Exception {
        // Spec §8.7: eq general=2, reserved=1; cons init=3, general=3; two items consume 2 & 1 on unit1.
        var f = setupTwoItemFixture(2, 1, 3, 3);
        var planStore = new ConcurrentHashMap<UUID, TrustedCandidatePlan>();
        var shortPolicy = new HoldPolicy(Duration.ofSeconds(1), 2); // 1s TTL for real clock expiry test
        var holdService = new InternalBookingHoldService(ds, identity,
            (t, id) -> Optional.ofNullable(planStore.get(id)), shortPolicy);
        var expiryService = new HoldExpiryService(ds, identity);
        var durableTimer = new DurableTimer(ds);
        var unit1DayKey = new OccupancyDayKey("UNIT", f.unit1(), futureDay);

        // === STATE 1: Before Hold ===
        var s1 = observeSameSnapshot(f, f.orderA(), f.itemA1(), f.itemA2());
        assertEquals(0, s1.facts().patientBusy().size());
        assertEquals(0, s1.facts().unitBusy().stream().filter(u -> u.unitId().equals(f.unit1())).count());
        assertEquals(3L, s1.facts().stockBalances().getFirst().available());
        assertEquals(2L, quotaById(s1.facts(), f.eqQuotaId()).generalAvailable());
        assertEquals(1L, quotaById(s1.facts(), f.eqQuotaId()).reservedCapacity());
        assertEquals(3L, quotaById(s1.facts(), f.consQuotaId()).generalAvailable());
        long baseUnit1DayVer = s1.facts().occupancyDayVersions().getOrDefault(unit1DayKey, 0L);
        assertEquals(0L, baseUnit1DayVer);
        assertEquals("EVALUATED", s1.eval().status());

        // Patient A creates atomic whole-order Hold.
        Instant dbNow = jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
        var planA = buildPlan(f, actorA, patientA, f.orderA(), f.itemA1(), f.itemA2(), f.unit1(),
            dbNow.plusSeconds(300),
            fullFactVersions(f, patientA, f.unit1(), 1L, 1L, 1L, 0L, 0L, 0L, 0L));
        planStore.put(planA.planId(), planA);
        String digestA = CanonicalHoldPlan.planDigest(planA);
        UUID keyA = UUID.randomUUID();
        var holdA = holdService.createHold(actorA, tenantId, new HoldCommand(planA.planId(), digestA, keyA));
        assertEquals("HELD", holdA.currentState());
        assertEquals(1L, holdA.currentVersion());
        assertFalse(holdA.replayed());

        // Verify Outbox HoldCreated (no patient PII) & DurableTimer WAITING.
        String createdEnv = jdbc.queryForObject("SELECT envelope::text FROM outbox_event WHERE event_id=?",
            String.class, HoldEventEnvelope.createdEventId(holdA.holdId()));
        assertTrue(createdEnv.contains("HoldCreated"));
        assertFalse(createdEnv.contains("Patient A"));
        assertFalse(createdEnv.contains(patientA.toString()));
        assertEquals("WAITING", jdbc.queryForObject("SELECT state FROM durable_timer WHERE tenant_id=? AND timer_key=?",
            String.class, tenantId.toString(), HoldEventEnvelope.expiryTimerKey(holdA.holdId())));

        // === STATE 2: After Hold Commit ===
        var s2 = observeSameSnapshot(f, f.orderA(), f.itemA1(), f.itemA2());
        assertEquals(2, s2.facts().patientBusy().size());
        assertEquals(2, s2.facts().unitBusy().stream().filter(u -> u.unitId().equals(f.unit1())).count());
        assertEquals(0, s2.facts().unitBusy().stream().filter(u -> u.unitId().equals(f.unit2())).count());
        assertEquals(0L, s2.facts().stockBalances().getFirst().available());
        assertEquals(0L, quotaById(s2.facts(), f.eqQuotaId()).generalAvailable());
        assertEquals(1L, quotaById(s2.facts(), f.eqQuotaId()).reservedCapacity()); // reserved untouched!
        assertEquals(0L, quotaById(s2.facts(), f.consQuotaId()).generalAvailable());
        assertEquals(baseUnit1DayVer + 1, s2.facts().occupancyDayVersions().get(unit1DayKey));

        // Separately observe Patient B on unit2: unit2 has NO time block, but quantity filter excludes due to 0 stock/quota!
        var s2B = observeSameSnapshot(f, f.orderB(), f.itemB1(), f.itemB2());
        var bUnit2 = s2B.eval().candidates().stream()
            .filter(c -> c.itemId().equals(f.itemB1()) && c.units().getFirst().unitId().equals(f.unit2()))
            .findFirst().orElseThrow();
        assertFalse(bUnit2.timeStartDomains().isEmpty(), "unit2 must have free time domains");
        assertTrue(bUnit2.remainingStartDomains().isEmpty(), "unit2 must be excluded by 0 stock/quota");

        // === STATE 3: Expired & DurableTimer FIRED, but expiry release NOT yet committed ===
        waitUntilDbClockPasses(holdA.expiresAt());
        assertEquals(1, durableTimer.scan(10));
        assertEquals("FIRED", jdbc.queryForObject("SELECT state FROM durable_timer WHERE tenant_id=? AND timer_key=?",
            String.class, tenantId.toString(), HoldEventEnvelope.expiryTimerKey(holdA.holdId())));
        String dueEnv = jdbc.queryForObject("SELECT envelope::text FROM outbox_event WHERE event_id=?",
            String.class, HoldEventEnvelope.expiryDueEventId(holdA.holdId()));
        assertTrue(dueEnv.contains("HoldExpiryDue"));

        var s3 = observeSameSnapshot(f, f.orderA(), f.itemA1(), f.itemA2());
        assertEquals(2, s3.facts().patientBusy().size(), "FIRED timer does not release patient blocks");
        assertEquals(2, s3.facts().unitBusy().stream().filter(u -> u.unitId().equals(f.unit1())).count(), "FIRED timer does not release unit blocks");
        assertEquals(0L, s3.facts().stockBalances().getFirst().available());
        assertEquals(0L, quotaById(s3.facts(), f.eqQuotaId()).generalAvailable());
        assertEquals(0L, quotaById(s3.facts(), f.consQuotaId()).generalAvailable());
        assertEquals(baseUnit1DayVer + 1, s3.facts().occupancyDayVersions().get(unit1DayKey));

        // === STATE 4: Release committed + duplicate reminder + fallback sweep ===
        assertEquals(ReleaseOutcome.RELEASED, expiryService.handleExpiryDueEnvelope(dueEnv));
        assertEquals(ReleaseOutcome.NOOP, expiryService.handleExpiryDueEnvelope(dueEnv)); // duplicate reminder
        assertEquals(0, expiryService.sweepDueHolds(100)); // duplicate fallback sweep

        var s4 = observeSameSnapshot(f, f.orderA(), f.itemA1(), f.itemA2());
        assertEquals(0, s4.facts().patientBusy().size());
        assertEquals(0, s4.facts().unitBusy().stream().filter(u -> u.unitId().equals(f.unit1())).count());
        assertEquals(0, s4.facts().unitBusy().stream().filter(u -> u.unitId().equals(f.unit2())).count());
        assertEquals(3L, s4.facts().stockBalances().getFirst().available());
        assertEquals(2L, quotaById(s4.facts(), f.eqQuotaId()).generalAvailable());
        assertEquals(1L, quotaById(s4.facts(), f.eqQuotaId()).reservedCapacity());
        assertEquals(3L, quotaById(s4.facts(), f.consQuotaId()).generalAvailable());
        assertEquals(baseUnit1DayVer + 2, s4.facts().occupancyDayVersions().get(unit1DayKey), "version must not increment a 3rd time");

        // Verify reservation reconciliation and Outbox event counts.
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM stock_reservation WHERE tenant_id=? AND released_at IS NULL", Integer.class, tenantId));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM quota_reservation WHERE tenant_id=? AND released_at IS NULL", Integer.class, tenantId));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM outbox_event WHERE event_id=?", Integer.class, HoldEventEnvelope.expiredEventId(holdA.holdId())));

        // Patient A replays old idempotency key EVEN AFTER candidate plan is deleted from planStore!
        planStore.remove(planA.planId());
        var replayA = holdService.createHold(actorA, tenantId, new HoldCommand(planA.planId(), digestA, keyA));
        assertTrue(replayA.replayed());
        assertEquals(holdA.holdId(), replayA.holdId());
        assertEquals("EXPIRED", replayA.currentState());
        assertEquals(2L, replayA.currentVersion());
        assertEquals(0L, jdbc.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, tenantId, f.consId()));

        // Patient B books the exact same released future slots with new versions, new plan, and new key!
        var normalHoldService = new InternalBookingHoldService(ds, identity,
            (t, id) -> Optional.ofNullable(planStore.get(id)), HoldPolicy.testBaselineDefault());
        var planB = buildPlan(f, actorB, patientB, f.orderB(), f.itemB1(), f.itemB2(), f.unit1(),
            Instant.now().plusSeconds(600),
            fullFactVersions(f, patientB, f.unit1(),
                s4.facts().stockBalances().getFirst().version(),
                quotaById(s4.facts(), f.eqQuotaId()).usageVersion(),
                quotaById(s4.facts(), f.consQuotaId()).usageVersion(),
                0L, baseUnit1DayVer + 2, 0L, 0L));
        planStore.put(planB.planId(), planB);
        var holdB = normalHoldService.createHold(actorB, tenantId,
            new HoldCommand(planB.planId(), CanonicalHoldPlan.planDigest(planB), UUID.randomUUID()));
        assertEquals("HELD", holdB.currentState());
        assertEquals(1L, holdB.currentVersion());
        assertEquals(3L, jdbc.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, tenantId, f.consId()));

        // Verify real persisted ACTUAL_USAGE is now READY in AuthorityFactsReader.
        assertEquals(SourceState.READY, s4.facts().actualUsageMeta().state());

        System.out.printf("FOUR_STATE_EVIDENCE: s1=%d/%d stock=%d eqQ=%d cQ=%d ver=%d | s2=%d/%d stock=%d eqQ=%d cQ=%d ver=%d | s3=%d/%d ver=%d | s4=%d/%d stock=%d eqQ=%d cQ=%d ver=%d | holdB=%s%n",
            s1.facts().patientBusy().size(), s1.facts().unitBusy().size(), s1.facts().stockBalances().getFirst().available(),
            quotaById(s1.facts(), f.eqQuotaId()).generalAvailable(), quotaById(s1.facts(), f.consQuotaId()).generalAvailable(), baseUnit1DayVer,
            s2.facts().patientBusy().size(), s2.facts().unitBusy().size(), s2.facts().stockBalances().getFirst().available(),
            quotaById(s2.facts(), f.eqQuotaId()).generalAvailable(), quotaById(s2.facts(), f.consQuotaId()).generalAvailable(), s2.facts().occupancyDayVersions().get(unit1DayKey),
            s3.facts().patientBusy().size(), s3.facts().unitBusy().size(), s3.facts().occupancyDayVersions().get(unit1DayKey),
            s4.facts().patientBusy().size(), s4.facts().unitBusy().size(), s4.facts().stockBalances().getFirst().available(),
            quotaById(s4.facts(), f.eqQuotaId()).generalAvailable(), quotaById(s4.facts(), f.consQuotaId()).generalAvailable(), s4.facts().occupancyDayVersions().get(unit1DayKey),
            holdB.holdId());
    }

    @Test
    void concurrentBarriersAndIndependentDatabaseGuards() throws Exception {
        // 1. Two patients competing for the SAME unit1 (plenty of stock/quota) => exactly 1 succeeds, 0 partial rows for loser.
        var f = setupTwoItemFixture(10, 0, 10, 10);
        var planStore = new ConcurrentHashMap<UUID, TrustedCandidatePlan>();
        var holdService = new InternalBookingHoldService(ds, identity,
            (t, id) -> Optional.ofNullable(planStore.get(id)), HoldPolicy.testBaselineDefault());
        var planA = buildPlan(f, actorA, patientA, f.orderA(), f.itemA1(), f.itemA2(), f.unit1(),
            Instant.now().plusSeconds(600), fullFactVersions(f, patientA, f.unit1(), 1L, 1L, 1L, 0L, 0L, 0L, 0L));
        var planB = buildPlan(f, actorB, patientB, f.orderB(), f.itemB1(), f.itemB2(), f.unit1(),
            Instant.now().plusSeconds(600), fullFactVersions(f, patientB, f.unit1(), 1L, 1L, 1L, 0L, 0L, 0L, 0L));
        planStore.put(planA.planId(), planA);
        planStore.put(planB.planId(), planB);

        var race1 = runBarrierRace(
            () -> holdService.createHold(actorA, tenantId, new HoldCommand(planA.planId(), CanonicalHoldPlan.planDigest(planA), UUID.randomUUID())),
            () -> holdService.createHold(actorB, tenantId, new HoldCommand(planB.planId(), CanonicalHoldPlan.planDigest(planB), UUID.randomUUID())));
        assertEquals(1, race1.successes());
        assertEquals(1, race1.failures());
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM booking_hold WHERE tenant_id=? AND state='HELD'", Integer.class, tenantId));
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM resource_allocation WHERE tenant_id=? AND active", Integer.class, tenantId));
        assertEquals(3L, jdbc.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, tenantId, f.consId()));

        // 2. Non-conflicting unit2 (different patient, different unit, sufficient stock/quota) => succeeds alongside winner!
        UUID winnerPatient = jdbc.queryForObject("SELECT patient_id FROM booking_hold WHERE tenant_id=? AND state='HELD'", UUID.class, tenantId);
        boolean aWon = winnerPatient.equals(patientA);
        var loserActor = aWon ? actorB : actorA;
        var loserPatient = aWon ? patientB : patientA;
        var loserOrder = aWon ? f.orderB() : f.orderA();
        var loserI1 = aWon ? f.itemB1() : f.itemA1();
        var loserI2 = aWon ? f.itemB2() : f.itemA2();
        var planUnit2 = buildPlan(f, loserActor, loserPatient, loserOrder, loserI1, loserI2, f.unit2(),
            Instant.now().plusSeconds(600), fullFactVersions(f, loserPatient, f.unit2(), 2L, 2L, 2L, 0L, 0L, 0L, 0L));
        planStore.put(planUnit2.planId(), planUnit2);
        var holdUnit2 = holdService.createHold(loserActor, tenantId,
            new HoldCommand(planUnit2.planId(), CanonicalHoldPlan.planDigest(planUnit2), UUID.randomUUID()));
        assertEquals("HELD", holdUnit2.currentState());
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM booking_hold WHERE tenant_id=? AND state='HELD'", Integer.class, tenantId));

        // 3. Independent DB guard test bypassing application locks:
        //    a) GiST exclusion rejects overlapping active allocation (23P01), allows touching [t1, t2) & [t2, t3).
        UUID holdId1 = jdbc.queryForObject("SELECT id FROM booking_hold WHERE tenant_id=? AND order_id=?", UUID.class, tenantId, f.orderA());
        UUID otherOrder = UUID.randomUUID(), otherItem = UUID.randomUUID();
        identity.createExamOrder(admin, tenantId, otherOrder, patientB, List.of(new OrderItemInput(otherItem, f.exam1Id(), List.of())));
        UUID rawHold = UUID.randomUUID();
        jdbc.update("""
            INSERT INTO booking_hold(tenant_id,id,principal_id,patient_id,order_id,order_revision,plan_id,plan_digest,canonical_plan,created_at,expires_at,state,version)
            VALUES (?,?,?,?,?,1,?,?,'{}'::jsonb,clock_timestamp(),clock_timestamp()+interval '1 hour','HELD',1)
            """, tenantId, rawHold, actorB.id(), patientB, otherOrder, UUID.randomUUID(), "b".repeat(64));
        jdbc.update("""
            INSERT INTO hold_item(tenant_id,hold_id,item_id,patient_id,order_id,order_revision,service_start,service_end,patient_span,active)
            VALUES (?,?,?,?,?,1,?,?,tstzrange(?,?,'[)'),true)
            """, tenantId, rawHold, otherItem, patientB, otherOrder,
            OffsetDateTime.ofInstant(t1030, ZoneOffset.UTC), OffsetDateTime.ofInstant(t1030.plusSeconds(600), ZoneOffset.UTC),
            OffsetDateTime.ofInstant(t1030, ZoneOffset.UTC), OffsetDateTime.ofInstant(t1030.plusSeconds(600), ZoneOffset.UTC));
        // Direct overlapping insert on unit1 [09:00, 09:20) must fail with PG 23P01!
        var gistEx = assertThrows(DataAccessException.class, () -> jdbc.update("""
            INSERT INTO resource_allocation(tenant_id,hold_id,item_id,resource_kind,parent_id,unit_id,span,active)
            VALUES (?,?,?,'EQUIPMENT',?,?,tstzrange(?,?,'[)'),true)
            """, tenantId, rawHold, otherItem, f.eqId(), f.unit1(),
            OffsetDateTime.ofInstant(t0900.plusSeconds(60), ZoneOffset.UTC),
            OffsetDateTime.ofInstant(t0900.plusSeconds(600), ZoneOffset.UTC)));
        assertTrue(gistEx.getMessage().contains("23P01") || hasSqlState(gistEx, "23P01"));
        // Touching boundary [09:20, 09:30) between [09:00, 09:20) and [09:30, 09:50) must succeed!
        assertEquals(1, jdbc.update("""
            INSERT INTO resource_allocation(tenant_id,hold_id,item_id,resource_kind,parent_id,unit_id,span,active)
            VALUES (?,?,?,'EQUIPMENT',?,?,tstzrange(?,?,'[)'),true)
            """, tenantId, rawHold, otherItem, f.eqId(), f.unit1(),
            OffsetDateTime.ofInstant(t0900.plusSeconds(1200), ZoneOffset.UTC),
            OffsetDateTime.ofInstant(t0930, ZoneOffset.UTC)));
        // Infinite range rejected by CHECK.
        assertThrows(DataAccessException.class, () -> jdbc.update("""
            INSERT INTO resource_allocation(tenant_id,hold_id,item_id,resource_kind,parent_id,unit_id,span,active)
            VALUES (?,?,?,'EQUIPMENT',?,?,tstzrange(?,NULL,'[)'),true)
            """, tenantId, rawHold, otherItem, f.eqId(), f.unit2(), OffsetDateTime.ofInstant(t1030, ZoneOffset.UTC)));

        //    b) Independent SQL conditional stock update race for the last 4 units (current reserved=6, total=10):
        //       two separate JDBC connections race to reserve 3 units each -> exactly 1 succeeds!
        var sqlRace = runBarrierRace(
            () -> {
                int n = new JdbcTemplate(ds).update("""
                    UPDATE stock_balance SET reserved=reserved+3, version=version+1
                    WHERE tenant_id=? AND consumable_id=? AND 3 <= (SELECT initial_quantity FROM consumable_resource WHERE tenant_id=? AND id=?) - consumed - reserved
                    """, tenantId, f.consId(), tenantId, f.consId());
                if (n != 1) throw new IllegalStateException("insufficient");
                return n;
            },
            () -> {
                int n = new JdbcTemplate(ds).update("""
                    UPDATE stock_balance SET reserved=reserved+3, version=version+1
                    WHERE tenant_id=? AND consumable_id=? AND 3 <= (SELECT initial_quantity FROM consumable_resource WHERE tenant_id=? AND id=?) - consumed - reserved
                    """, tenantId, f.consId(), tenantId, f.consId());
                if (n != 1) throw new IllegalStateException("insufficient");
                return n;
            });
        assertEquals(1, sqlRace.successes());
        assertEquals(9L, jdbc.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, tenantId, f.consId()));
    }

    @Test
    void atomicityRollbackReplayAuthSafetyAndStaleRejection() {
        var f = setupTwoItemFixture(2, 1, 3, 3);
        var planStore = new ConcurrentHashMap<UUID, TrustedCandidatePlan>();
        var holdService = new InternalBookingHoldService(ds, identity,
            (t, id) -> Optional.ofNullable(planStore.get(id)), HoldPolicy.testBaselineDefault());

        var planA = buildPlan(f, actorA, patientA, f.orderA(), f.itemA1(), f.itemA2(), f.unit1(),
            Instant.now().plusSeconds(600), fullFactVersions(f, patientA, f.unit1(), 1L, 1L, 1L, 0L, 0L, 0L, 0L));
        planStore.put(planA.planId(), planA);
        String digestA = CanonicalHoldPlan.planDigest(planA);

        // 1. Fault injection AFTER_RECEIPT, AFTER_OUTBOX, AFTER_TIMER => 100% rollback across all tables.
        for (var fp : List.of(FaultPoint.AFTER_RECEIPT, FaultPoint.AFTER_OUTBOX, FaultPoint.AFTER_TIMER)) {
            assertThrows(IllegalStateException.class, () -> holdService.createHold(actorA, tenantId,
                new HoldCommand(planA.planId(), digestA, UUID.randomUUID()),
                stage -> { if (stage == fp) throw new IllegalStateException("injected " + fp); }));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM booking_hold WHERE tenant_id=?", Integer.class, tenantId));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM hold_item WHERE tenant_id=?", Integer.class, tenantId));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM resource_allocation WHERE tenant_id=?", Integer.class, tenantId));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM stock_reservation WHERE tenant_id=?", Integer.class, tenantId));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM quota_reservation WHERE tenant_id=?", Integer.class, tenantId));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM operation_receipt WHERE tenant_id=?", Integer.class, tenantId));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM occupancy_day_version WHERE tenant_id=?", Integer.class, tenantId));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM outbox_event WHERE tenant_id=?", Integer.class, tenantId.toString()));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM durable_timer WHERE tenant_id=?", Integer.class, tenantId.toString()));
            assertEquals(0L, jdbc.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, tenantId, f.consId()));
            assertEquals(1L, jdbc.queryForObject("SELECT version FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, tenantId, f.consId()));
        }

        // 2. ADMIN cannot confirm Hold on behalf of patient; Patient B cannot confirm Patient A's plan.
        var adminEx = assertThrows(HoldException.class, () -> holdService.createHold(admin, tenantId,
            new HoldCommand(planA.planId(), digestA, UUID.randomUUID())));
        assertEquals(ErrorCode.UNAUTHORIZED, adminEx.code());
        var otherPatEx = assertThrows(HoldException.class, () -> holdService.createHold(actorB, tenantId,
            new HoldCommand(planA.planId(), digestA, UUID.randomUUID())));
        assertEquals(ErrorCode.UNAUTHORIZED, otherPatEx.code());

        // 3. Empty/missing expectedFactVersions MUST be rejected (r4 §9.1).
        var emptyVerPlan = buildPlan(f, actorA, patientA, f.orderA(), f.itemA1(), f.itemA2(), f.unit1(),
            Instant.now().plusSeconds(600), ExpectedFactVersions.empty());
        planStore.put(emptyVerPlan.planId(), emptyVerPlan);
        var emptyVerEx = assertThrows(HoldException.class, () -> holdService.createHold(actorA, tenantId,
            new HoldCommand(emptyVerPlan.planId(), CanonicalHoldPlan.planDigest(emptyVerPlan), UUID.randomUUID())));
        assertEquals(ErrorCode.INVALID_INPUT, emptyVerEx.code());

        // 4. Expired plan rejected with PLAN_EXPIRED.
        var expiredPlan = buildPlan(f, actorA, patientA, f.orderA(), f.itemA1(), f.itemA2(), f.unit1(),
            Instant.now().minusSeconds(10), fullFactVersions(f, patientA, f.unit1(), 1L, 1L, 1L, 0L, 0L, 0L, 0L));
        planStore.put(expiredPlan.planId(), expiredPlan);
        var expEx = assertThrows(HoldException.class, () -> holdService.createHold(actorA, tenantId,
            new HoldCommand(expiredPlan.planId(), CanonicalHoldPlan.planDigest(expiredPlan), UUID.randomUUID())));
        assertEquals(ErrorCode.PLAN_EXPIRED, expEx.code());

        // 5. Successful commit, lost-response receipt lookup, same-key replay, different-digest rejection.
        UUID keyA = UUID.randomUUID();
        assertTrue(holdService.getReceipt(actorA, tenantId, keyA).isEmpty());
        var created = holdService.createHold(actorA, tenantId, new HoldCommand(planA.planId(), digestA, keyA));
        var lookedUp = holdService.getReceipt(actorA, tenantId, keyA).orElseThrow();
        assertEquals(created.holdId(), lookedUp.holdId());
        var replayed = holdService.createHold(actorA, tenantId, new HoldCommand(planA.planId(), digestA, keyA));
        assertTrue(replayed.replayed());
        assertEquals(created.holdId(), replayed.holdId());
        assertEquals(3L, jdbc.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, tenantId, f.consId()));

        var otherPlanA = buildPlan(f, actorA, patientA, f.orderA(), f.itemA1(), f.itemA2(), f.unit2(),
            Instant.now().plusSeconds(600), fullFactVersions(f, patientA, f.unit2(), 1L, 1L, 1L, 0L, 0L, 0L, 0L));
        planStore.put(otherPlanA.planId(), otherPlanA);
        var reuseEx = assertThrows(HoldException.class, () -> holdService.createHold(actorA, tenantId,
            new HoldCommand(otherPlanA.planId(), CanonicalHoldPlan.planDigest(otherPlanA), keyA)));
        assertEquals(ErrorCode.IDEMPOTENCY_KEY_REUSED, reuseEx.code());

        // 6. Equipment downtime blocks new hold; logout blocks actor.
        identity.setResourceOperatingStatus(admin, tenantId, CalendarResourceKind.EQUIPMENT, f.eqId(), f.eqVer(), ResourceOperatingStatus.UNAVAILABLE);
        var planB = buildPlan(f, actorB, patientB, f.orderB(), f.itemB1(), f.itemB2(), f.unit2(),
            Instant.now().plusSeconds(600), fullFactVersions(f, patientB, f.unit2(), 1L, 1L, 1L, 0L, 0L, 0L, 0L));
        planStore.put(planB.planId(), planB);
        var downEx = assertThrows(HoldException.class, () -> holdService.createHold(actorB, tenantId,
            new HoldCommand(planB.planId(), CanonicalHoldPlan.planDigest(planB), UUID.randomUUID())));
        assertEquals(ErrorCode.STALE, downEx.code());

        // 7. New rule publication makes old order binding STALE.
        long exVer = identity.examItem(admin, tenantId, f.exam1Id()).version();
        exVer = identity.editExamItemDuration(admin, tenantId, f.exam1Id(), 1500, exVer).version();
        identity.publishExamRule(admin, tenantId, f.exam1Id(), exVer, "New rule publication");
        var pubEx = assertThrows(HoldException.class, () -> holdService.createHold(actorB, tenantId,
            new HoldCommand(planB.planId(), CanonicalHoldPlan.planDigest(planB), UUID.randomUUID())));
        assertEquals(ErrorCode.STALE, pubEx.code());

        String freshTokenB = identity.login(tenantKey, "pat-b-user", PASSWORD).token();
        Actor revokedB = identity.authenticate(freshTokenB);
        identity.logout(freshTokenB);
        var revokedEx = assertThrows(HoldException.class, () -> holdService.createHold(revokedB, tenantId,
            new HoldCommand(planB.planId(), CanonicalHoldPlan.planDigest(planB), UUID.randomUUID())));
        assertEquals(ErrorCode.UNAUTHORIZED, revokedEx.code());

        // 8. Max active holds per patient (limit=1 policy) rejects 2nd active hold for same patient.
        var limitOneService = new InternalBookingHoldService(ds, identity,
            (t, id) -> Optional.ofNullable(planStore.get(id)), new HoldPolicy(Duration.ofSeconds(120), 1));
        UUID orderA2 = UUID.randomUUID(), itemA2Only = UUID.randomUUID();
        var latestR1 = identity.examRuleHistory(admin, tenantId, f.exam1Id(), 1, 0).getFirst();
        identity.createExamOrder(admin, tenantId, orderA2, patientA, List.of(new OrderItemInput(itemA2Only, f.exam1Id(), List.of())));
        var planA2 = new TrustedCandidatePlan(tenantId, actorA.id(), patientA, orderA2, 1, UUID.randomUUID(),
            CanonicalHoldPlan.truncateToMicros(Instant.now().plusSeconds(600)), t0900, t1030, List.of(),
            List.of(new PlanItem(itemA2Only, latestR1.id(), latestR1.digest(), f.combo1(), List.of(),
                List.of(new ResourceUnitChoice(CalendarResourceKind.EQUIPMENT, f.eqId(), f.unit2())),
                List.of(new ResourceVersion(CalendarResourceKind.EQUIPMENT, f.eqId(), f.eqVer() + 1)),
                List.of(new QuotaExpectation(f.eqQuotaId(), f.eqQuotaVer()), new QuotaExpectation(f.consQuotaId(), f.consQuotaVer())),
                t1030.minusSeconds(1800))),
            ExpectedFactVersions.empty());
        planStore.put(planA2.planId(), planA2);
        var limEx = assertThrows(HoldException.class, () -> limitOneService.createHold(actorA, tenantId,
            new HoldCommand(planA2.planId(), CanonicalHoldPlan.planDigest(planA2), UUID.randomUUID())));
        assertEquals(ErrorCode.LIMIT_EXCEEDED, limEx.code());
    }

    @Test
    void expiryFaultRecoveryConcurrentSweepMidnightBoundaryAndRrSnapshotIsolation() throws Exception {
        var f = setupTwoItemFixture(2, 1, 3, 3);
        var planStore = new ConcurrentHashMap<UUID, TrustedCandidatePlan>();
        var shortPolicy = new HoldPolicy(Duration.ofSeconds(1), 2);
        var holdService = new InternalBookingHoldService(ds, identity,
            (t, id) -> Optional.ofNullable(planStore.get(id)), shortPolicy);
        var expiryService = new HoldExpiryService(ds, identity);
        var unit1DayKey = new OccupancyDayKey("UNIT", f.unit1(), futureDay);

        // === RR Snapshot Isolation across Hold Commit ===
        var t1Ready = new CountDownLatch(1);
        var t2Done = new CountDownLatch(1);
        var reader = new AvailabilitySnapshotReader(MAPPER);
        var req = new ResourceSearchRequest.Request(f.orderA(), 1, List.of(
            new ResourceSearchRequest.Item(f.itemA1(), f.rule1().id(), f.rule1().digest(), null, null),
            new ResourceSearchRequest.Item(f.itemA2(), f.rule2().id(), f.rule2().digest(), null, null)),
            t0900, t1030, List.of());

        try (var pool = Executors.newFixedThreadPool(2)) {
            var t1Future = pool.submit(() -> identity.withReadOnlySnapshot(admin, tenantId, ctx -> {
                var cfg = reader.read(ctx, req, SearchBudgets.defaults());
                var before = AuthorityFactsReader.readInSameSnapshot(ctx, cfg, t0900, t1030);
                t1Ready.countDown();
                try { assertTrue(t2Done.await(15, TimeUnit.SECONDS)); } catch (InterruptedException e) { throw new RuntimeException(e); }
                var afterInSameSnapshot = AuthorityFactsReader.readInSameSnapshot(ctx, cfg, t0900, t1030);
                return List.of(before, afterInSameSnapshot);
            }));

            assertTrue(t1Ready.await(15, TimeUnit.SECONDS));
            Instant dbNow = jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
            var planA = buildPlan(f, actorA, patientA, f.orderA(), f.itemA1(), f.itemA2(), f.unit1(),
                dbNow.plusSeconds(300), fullFactVersions(f, patientA, f.unit1(), 1L, 1L, 1L, 0L, 0L, 0L, 0L));
            planStore.put(planA.planId(), planA);
            var holdA = holdService.createHold(actorA, tenantId,
                new HoldCommand(planA.planId(), CanonicalHoldPlan.planDigest(planA), UUID.randomUUID()));
            t2Done.countDown();

            var t1Facts = t1Future.get(15, TimeUnit.SECONDS);
            // T1 MUST see full OLD state both before and after T2 commits!
            assertEquals(0, t1Facts.get(0).unitBusy().size());
            assertEquals(0, t1Facts.get(1).unitBusy().size());
            assertEquals(3L, t1Facts.get(1).stockBalances().getFirst().available());
            assertEquals(0L, t1Facts.get(1).occupancyDayVersions().getOrDefault(unit1DayKey, 0L));

            // T3 new RR snapshot sees full NEW state!
            var t3Facts = observeSameSnapshot(f, f.orderA(), f.itemA1(), f.itemA2()).facts();
            assertEquals(2, t3Facts.unitBusy().size());
            assertEquals(0L, t3Facts.stockBalances().getFirst().available());
            assertEquals(1L, t3Facts.occupancyDayVersions().get(unit1DayKey));

            // Wait for holdA to expire.
            waitUntilDbClockPasses(holdA.expiresAt());

            // === Mid-release fault injection & clean rollback ===
            for (var fp : List.of(ExpiryFaultPoint.AFTER_BALANCE_RESTORE, ExpiryFaultPoint.AFTER_HOLD_UPDATE, ExpiryFaultPoint.AFTER_OUTBOX)) {
                assertThrows(IllegalStateException.class, () -> expiryService.releaseExpiredHold(tenantId, holdA.holdId(), 1L,
                    stage -> { if (stage == fp) throw new IllegalStateException("injected expiry " + fp); }));
                assertEquals("HELD", jdbc.queryForObject("SELECT state FROM booking_hold WHERE tenant_id=? AND id=?", String.class, tenantId, holdA.holdId()));
                assertEquals(3L, jdbc.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, tenantId, f.consId()));
                assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM outbox_event WHERE event_id=?", Integer.class, HoldEventEnvelope.expiredEventId(holdA.holdId())));
            }

            // === Concurrent fallback sweep without DurableTimer message => exactly 1 releases ===
            var sweepStart = new CountDownLatch(1);
            var sw1 = pool.submit(() -> { sweepStart.await(); return expiryService.sweepDueHolds(100); });
            var sw2 = pool.submit(() -> { sweepStart.await(); return expiryService.sweepDueHolds(100); });
            sweepStart.countDown();
            assertEquals(1, sw1.get(15, TimeUnit.SECONDS) + sw2.get(15, TimeUnit.SECONDS));
            assertEquals(2L, jdbc.queryForObject("SELECT version FROM occupancy_day_version WHERE tenant_id=? AND subject_kind='UNIT' AND subject_id=? AND utc_day=?",
                Long.class, tenantId, f.unit1(), futureDay));
        }

        // === Midnight boundary check: [23:00Z, 00:00Z) touches ONLY that day, NOT next UTC day ===
        var days = CanonicalHoldPlan.utcDaysCovered(
            futureDay.atTime(23, 0).toInstant(ZoneOffset.UTC),
            futureDay.plusDays(1).atTime(0, 0).toInstant(ZoneOffset.UTC));
        assertEquals(List.of(futureDay), days);
    }

    private static QuotaBalance quotaById(AuthorityFacts facts, UUID bucketId) {
        return facts.quotaBalances().stream().filter(q -> q.bucketId().equals(bucketId)).findFirst().orElseThrow();
    }

    private void waitUntilDbClockPasses(Instant target) throws InterruptedException {
        for (int i = 0; i < 60; i++) {
            Instant dbNow = jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
            if (!dbNow.isBefore(target)) return;
            Thread.sleep(100);
        }
        fail("DB clock did not pass " + target);
    }

    private record RaceResult(int successes, int failures) {}

    private <T> RaceResult runBarrierRace(Callable<T> c1, Callable<T> c2) throws Exception {
        var ready = new CountDownLatch(2);
        var go = new CountDownLatch(1);
        var ok = new AtomicInteger();
        var fail = new AtomicInteger();
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<Void> wrap1 = () -> {
                ready.countDown(); go.await();
                try { c1.call(); ok.incrementAndGet(); } catch (Throwable t) { fail.incrementAndGet(); }
                return null;
            };
            Callable<Void> wrap2 = () -> {
                ready.countDown(); go.await();
                try { c2.call(); ok.incrementAndGet(); } catch (Throwable t) { fail.incrementAndGet(); }
                return null;
            };
            var f1 = pool.submit(wrap1);
            var f2 = pool.submit(wrap2);
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            go.countDown();
            f1.get(15, TimeUnit.SECONDS);
            f2.get(15, TimeUnit.SECONDS);
        }
        return new RaceResult(ok.get(), fail.get());
    }

    private static boolean hasSqlState(Throwable t, String state) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof java.sql.SQLException ex && state.equals(ex.getSQLState())) return true;
            cur = cur.getCause();
        }
        return false;
    }
}
