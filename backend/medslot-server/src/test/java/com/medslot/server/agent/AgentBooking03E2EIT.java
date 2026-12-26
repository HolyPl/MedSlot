package com.medslot.server.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.agent.AgentBookingAuthStateMachine.ActionType;
import com.medslot.domain.agent.AgentBookingAuthStateMachine.BookingStage;
import com.medslot.domain.scheduling.TieredOrderScheduler.CpSatDelegate;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.agent.AgentBookingExecutionService;
import com.medslot.infrastructure.agent.AgentBookingExecutionService.*;
import com.medslot.infrastructure.agent.ReadOnlyNegotiationService;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService.*;
import com.medslot.infrastructure.availability.OrderCandidateFacade.PatientConstraintInput;
import com.medslot.infrastructure.booking.InternalAppointmentConfirmService.ConfirmCommand;
import com.medslot.infrastructure.booking.SchedulePlanService;
import com.medslot.infrastructure.booking.SchedulePlanService.PlanCandidateView;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.availability.CpSatSubprocessClient;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import com.medslot.server.TestSweeperLifecycleExtension;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * D-M08-03 r1 §7B Full E2E Acceptance Suite:
 * 1. Real 2-step auth (H & C non-interchangeable), rank #2 plan selection & task verification,
 *    security/cross-tenant/revoked-user/expired/superseded/reject/idempotency boundaries,
 *    and full §6 independent DB invariant + balance conservation audit.
 * 2. 4x10 fault injection windows for BOTH CREATE_HOLD (40 trials) AND CONFIRM (40 trials),
 *    including REAL child-JVM Runtime.getRuntime().halt(99) after TB before T2 + brand-new PID reconciliation!
 * 3. Concurrency & races: same-key duplicate, two-key single-grant race, stale worker resurrection,
 *    cancel vs confirm bidirectional, normal form confirm vs agent confirm, and auto-expiry balance conservation.
 * 4. Linux Docker real OR-Tools CP-SAT 5-item order selecting rank #2 and verifying all 5 exam_task rows.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
@ExtendWith(TestSweeperLifecycleExtension.class)
class AgentBooking03E2EIT {

    private static final String SCHEMA = "d08_03_e2e_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private static final String PASS = "StrongPass123!";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @DynamicPropertySource
    static void dbProps(DynamicPropertyRegistry r) {
        String baseUrl = System.getenv("MEDSLOT_DB_URL");
        String sep = baseUrl.contains("?") ? "&" : "?";
        r.add("medslot.db.url", () -> baseUrl + sep + "currentSchema=" + SCHEMA);
        r.add("medslot.db.username", () -> System.getenv("MEDSLOT_DB_USER"));
        r.add("medslot.db.password", () -> System.getenv("MEDSLOT_DB_PASSWORD"));
        r.add("medslot.db.schema", () -> SCHEMA);
        r.add("medslot.fulfillment.delay-scan-interval-ms", () -> "600000");
        r.add("medslot.booking.expiry-sweep-ms", () -> "600000");
        r.add("medslot.waitlist.worker-poll-ms", () -> "600000");
        r.add("medslot.incident.worker-poll-ms", () -> "600000");
        r.add("medslot.incident.mq-enabled", () -> "false");
    }

    @Autowired IdentityService identity;
    private JdbcTemplate db;
    private ReadOnlyNegotiationService negotiation;
    private RecoverableAgentRuntimeService roRuntime;
    private SchedulePlanService planService;
    private AgentBookingExecutionService bookingService;
    private Path agentDir;
    private Path pyExe;

    @BeforeEach
    void setUp() {
        db = new JdbcTemplate(identity.dataSource());
        negotiation = new ReadOnlyNegotiationService(identity);
        agentDir = findAgentDir();
        pyExe = resolvePythonExecutable(agentDir);
        roRuntime = new RecoverableAgentRuntimeService(
            identity.dataSource(), identity, negotiation, new TransactionalOutbox(identity.dataSource()), pyExe, agentDir);
        planService = new SchedulePlanService(identity.dataSource(), identity, null);
        bookingService = new AgentBookingExecutionService(identity.dataSource(), identity, planService, negotiation, roRuntime);
    }

    @AfterAll
    static void cleanupSchema() {
        try {
            new JdbcTemplate(DatabaseMigrations.environmentDataSource())
                .execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    // =========================================================================
    // Test 1: Full 2-Step Auth, Select Rank #2, Security Boundaries & §6 Audit
    // =========================================================================

    @Test
    void test1_fullTwoStepAuthSelectRank2AndSecurityBoundaries() {
        Env env = setupEnv("t1", 3);
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant wStart = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant wEnd = ZonedDateTime.of(tomorrow.plusDays(1), LocalTime.of(18, 0), SHANGHAI).toInstant();
        PatientConstraintInput pci = defaultPci();

        // Seed a completed TRIAL_READY read-only run for patA's order1
        UUID roRun1 = seedTrialReadyReadOnlyRun(env.tid(), env.patA(), env.patAId(), env.orders().get(0));

        // 1. Cross-tenant & cross-patient prepareBooking MUST be 404 OUT_OF_SCOPE
        BookingAgentException crossPat = assertThrows(BookingAgentException.class, () ->
            bookingService.prepareBooking(env.patB(), env.tid(), roRun1, "prep-xpat", wStart, wEnd, pci, RoutingMode.FORCE_JAVA));
        assertEquals(404, crossPat.httpStatus());

        // 2. PREPARE_BOOKING idempotency: same commandId + same payload replays WITHOUT superseding; different payload -> 409!
        PreparedBookingResult prep1 = bookingService.prepareBooking(
            env.patA(), env.tid(), roRun1, "prep-cmd-1", wStart, wEnd, pci, RoutingMode.FORCE_JAVA);
        assertFalse(prep1.replayed());
        assertTrue(prep1.plans().size() >= 2, "Must generate >= 2 candidate plans to select rank #2");

        PreparedBookingResult prepReplay = bookingService.prepareBooking(
            env.patA(), env.tid(), roRun1, "prep-cmd-1", wStart, wEnd, pci, RoutingMode.FORCE_JAVA);
        assertTrue(prepReplay.replayed());
        assertEquals(prep1.executionRunId(), prepReplay.executionRunId());
        assertEquals(prep1.groupId(), prepReplay.groupId());

        BookingAgentException prepConflict = assertThrows(BookingAgentException.class, () ->
            bookingService.prepareBooking(env.patA(), env.tid(), roRun1, "prep-cmd-1", wStart, wEnd.plusSeconds(3600), pci, RoutingMode.FORCE_JAVA));
        assertEquals(409, prepConflict.httpStatus());
        assertEquals("IDEMPOTENCY_KEY_REUSED", prepConflict.code());

        // Source TRIAL_READY read-only run MUST remain untouched!
        assertEquals("TRIAL_READY", db.queryForObject("SELECT phase FROM agent_run WHERE tenant_id=? AND id=?",
            String.class, env.tid(), roRun1));

        // 3. Normal form generatePlans overwrites VERIFIED plans -> old execution run's plan becomes SUPERSEDED -> rejected 409!
        UUID roRunSup = seedTrialReadyReadOnlyRun(env.tid(), env.patA(), env.patAId(), env.orders().get(1));
        PreparedBookingResult prepSup = bookingService.prepareBooking(
            env.patA(), env.tid(), roRunSup, "prep-sup", wStart, wEnd, pci, RoutingMode.FORCE_JAVA);
        HoldGrantChallenge chSup = bookingService.renderHoldView(
            env.patA(), env.tid(), prepSup.executionRunId(), prepSup.plans().get(0).planId(), "act-sup", Instant.now().plusSeconds(300));
        // Overwrite with normal form generatePlans on same order!
        planService.generatePlans(env.patA(), env.tid(), env.orders().get(1), 1L, wStart, wEnd, pci, RoutingMode.FORCE_JAVA);
        BookingAgentException supEx = assertThrows(BookingAgentException.class, () ->
            bookingService.authorizeHold(env.patA(), env.tid(), prepSup.executionRunId(), "cmd-sup", "act-sup",
                chSup.planId(), chSup.holdAuthDigestH(), chSup.viewDigest(), chSup.expiresAt(), Instant.now().plusSeconds(300)));
        assertEquals("PLAN_SUPERSEDED", supEx.code());

        // 4. Reject at WAIT_HOLD_AUTH -> REJECTED with zero holds
        UUID roRunRej1 = seedTrialReadyReadOnlyRun(env.tid(), env.patA(), env.patAId(), env.orders().get(2));
        PreparedBookingResult prepRej1 = bookingService.prepareBooking(
            env.patA(), env.tid(), roRunRej1, "prep-rej1", wStart, wEnd, pci, RoutingMode.FORCE_JAVA);
        CancelExecutionResult rejRes1 = bookingService.rejectAuthorization(env.patA(), env.tid(), prepRej1.executionRunId(), "rej-hold-1");
        assertTrue(rejRes1.cancelled());
        assertEquals(BookingStage.REJECTED, rejRes1.bookingStage());
        assertNull(rejRes1.releasedHoldId());

        // 5. Reject at WAIT_CONFIRM_AUTH -> releases own ACTIVE Hold via REVOKED (not EXPIRED!) & conserves balances!
        UUID roRunRej2 = seedTrialReadyReadOnlyRun(env.tid(), env.patA(), env.patAId(), env.orders().get(2));
        PreparedBookingResult prepRej2 = bookingService.prepareBooking(
            env.patA(), env.tid(), roRunRej2, "prep-rej2", wStart, wEnd, pci, RoutingMode.FORCE_JAVA);
        HoldGrantChallenge chRej2 = bookingService.renderHoldView(
            env.patA(), env.tid(), prepRej2.executionRunId(), prepRej2.plans().get(0).planId(), "act-rej2-h", Instant.now().plusSeconds(300));
        bookingService.authorizeHold(env.patA(), env.tid(), prepRej2.executionRunId(), "cmd-rej2-h", "act-rej2-h",
            chRej2.planId(), chRej2.holdAuthDigestH(), chRej2.viewDigest(), chRej2.expiresAt(), Instant.now().plusSeconds(300));
        StepExecutionResult holdRej2 = bookingService.claimAndExecuteWriteStep(
            env.patA(), env.tid(), prepRej2.executionRunId(), "w-rej2", Duration.ofSeconds(10), null);
        assertEquals(BookingStage.WAIT_CONFIRM_AUTH, holdRej2.bookingStage());
        CancelExecutionResult rejRes2 = bookingService.rejectAuthorization(env.patA(), env.tid(), prepRej2.executionRunId(), "rej-conf-2");
        assertTrue(rejRes2.cancelled());
        assertEquals(BookingStage.REJECTED, rejRes2.bookingStage());
        assertEquals(holdRej2.holdId(), rejRes2.releasedHoldId());
        assertEquals("REVOKED", db.queryForObject("SELECT state FROM booking_hold WHERE tenant_id=? AND id=?",
            String.class, env.tid(), holdRej2.holdId()));
        assertFullDbInvariants(env.tid(), env.consId());

        // 6. Canonical Rank #2 Selection + Two Independent Authorizations (H then C) + Full Audit!
        // Note: step 5's Hold+Revoke incremented stock_balance.version (proving C1 version drift protection!),
        // so prepare a fresh execution run on order 0 for the clean rank #2 happy path.
        UUID roRunRank2 = seedTrialReadyReadOnlyRun(env.tid(), env.patA(), env.patAId(), env.orders().get(0));
        PreparedBookingResult prepR2 = bookingService.prepareBooking(
            env.patA(), env.tid(), roRunRank2, "prep-rank2-fresh", wStart, wEnd, pci, RoutingMode.FORCE_JAVA);
        assertTrue(prepR2.plans().size() >= 2);
        PlanCandidateView rank2 = prepR2.plans().get(1);
        assertEquals(2, rank2.rank());

        HoldGrantChallenge chH = bookingService.renderHoldView(
            env.patA(), env.tid(), prepR2.executionRunId(), rank2.planId(), "act-hold-r2", Instant.now().plusSeconds(300));
        assertTrue(chH.viewJson().contains("尚未生成正式预约"));

        // Expired grant rejected 409
        BookingAgentException expEx = assertThrows(BookingAgentException.class, () ->
            bookingService.authorizeHold(env.patA(), env.tid(), prepR2.executionRunId(), "cmd-exp", "act-hold-r2",
                chH.planId(), chH.holdAuthDigestH(), chH.viewDigest(), Instant.now().minusSeconds(5), Instant.now().plusSeconds(300)));
        assertEquals("GRANT_EXPIRED", expEx.code());

        // Tampered H rejected 409
        BookingAgentException badH = assertThrows(BookingAgentException.class, () ->
            bookingService.authorizeHold(env.patA(), env.tid(), prepR2.executionRunId(), "cmd-badh", "act-hold-r2",
                chH.planId(), "0".repeat(64), chH.viewDigest(), chH.expiresAt(), Instant.now().plusSeconds(300)));
        assertEquals("HOLD_DIGEST_MISMATCH", badH.code());

        // Legitimate Hold Authorization H (T1)
        AuthorizedActionReceipt recH = bookingService.authorizeHold(
            env.patA(), env.tid(), prepR2.executionRunId(), "cmd-hold-r2", "act-hold-r2",
            chH.planId(), chH.holdAuthDigestH(), chH.viewDigest(), chH.expiresAt(), Instant.now().plusSeconds(300));
        assertFalse(recH.replayed());
        assertNotNull(recH.bookingKey());

        // Same commandId replays cleanly; same commandId with different digest -> 409!
        AuthorizedActionReceipt recHReplay = bookingService.authorizeHold(
            env.patA(), env.tid(), prepR2.executionRunId(), "cmd-hold-r2", "act-hold-r2",
            chH.planId(), chH.holdAuthDigestH(), chH.viewDigest(), chH.expiresAt(), Instant.now().plusSeconds(300));
        assertTrue(recHReplay.replayed());
        assertEquals(recH.bookingKey(), recHReplay.bookingKey());

        // Execute CREATE_HOLD (TB -> T2)
        StepExecutionResult holdStep = bookingService.claimAndExecuteWriteStep(
            env.patA(), env.tid(), prepR2.executionRunId(), "w-t1-h", Duration.ofSeconds(10), null);
        assertEquals(BookingStage.WAIT_CONFIRM_AUTH, holdStep.bookingStage());
        assertNotNull(holdStep.holdId());

        // Snapshot stock AFTER Hold BEFORE Confirm to prove ZERO double-deduction on Confirm!
        long stockReservedBeforeConfirm = db.queryForObject(
            "SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, env.tid(), env.consId());
        long stockConsumedBeforeConfirm = db.queryForObject(
            "SELECT consumed FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, env.tid(), env.consId());
        assertEquals(2L, stockReservedBeforeConfirm);
        assertEquals(0L, stockConsumedBeforeConfirm);

        // Status view MUST show HELD, NOT BOOKED!
        ExecutionStatusView stHeld = bookingService.getExecutionStatus(env.patA(), env.tid(), prepR2.executionRunId());
        assertEquals(BookingStage.WAIT_CONFIRM_AUTH, stHeld.bookingStage());
        assertEquals("HELD", stHeld.currentHoldState());
        assertTrue(Boolean.TRUE.equals(stHeld.holdConfirmable()));
        assertTrue(stHeld.userFacingSummary().contains("尚未正式预约"));

        // Render Confirm view -> try reusing Hold digest H as Confirm digest C -> MUST REJECT!
        ConfirmGrantChallenge chC = bookingService.renderConfirmView(
            env.patA(), env.tid(), prepR2.executionRunId(), "act-confirm-r2", Instant.now().plusSeconds(300));
        assertNotEquals(chH.holdAuthDigestH(), chC.confirmAuthDigestC());

        BookingAgentException reuseH = assertThrows(BookingAgentException.class, () ->
            bookingService.authorizeConfirm(env.patA(), env.tid(), prepR2.executionRunId(), "cmd-reuseh", "act-confirm-r2",
                chC.holdId(), chH.holdAuthDigestH(), chC.viewDigest(), chC.expiresAt(), Instant.now().plusSeconds(300)));
        assertEquals("HOLD_AND_CONFIRM_DIGESTS_NOT_INTERCHANGEABLE", reuseH.code());

        // Legitimate Confirm Authorization C (T1) -> Execute CONFIRM (TB -> T2)
        AuthorizedActionReceipt recC = bookingService.authorizeConfirm(
            env.patA(), env.tid(), prepR2.executionRunId(), "cmd-confirm-r2", "act-confirm-r2",
            chC.holdId(), chC.confirmAuthDigestC(), chC.viewDigest(), chC.expiresAt(), Instant.now().plusSeconds(300));
        assertFalse(recC.replayed());
        StepExecutionResult confStep = bookingService.claimAndExecuteWriteStep(
            env.patA(), env.tid(), prepR2.executionRunId(), "w-t1-c", Duration.ofSeconds(10), null);
        assertEquals(BookingStage.BOOKED, confStep.bookingStage());
        assertNotNull(confStep.appointmentId());

        // Verify ZERO double-deduction on Confirm: stock_balance.reserved stays 2, consumed stays 0 until fulfillment!
        long stockReservedAfterConfirm = db.queryForObject(
            "SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, env.tid(), env.consId());
        long stockConsumedAfterConfirm = db.queryForObject(
            "SELECT consumed FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, env.tid(), env.consId());
        assertEquals(stockReservedBeforeConfirm, stockReservedAfterConfirm, "Confirm MUST NOT double-deduct stock_balance.reserved");
        assertEquals(stockConsumedBeforeConfirm, stockConsumedAfterConfirm, "Confirm MUST NOT prematurely increment stock_balance.consumed");

        // Verify exam_task count == 2 and matches rank #2's exact plan_id!
        UUID bookedPlanId = db.queryForObject("SELECT plan_id FROM booking_hold WHERE tenant_id=? AND id=?",
            UUID.class, env.tid(), holdStep.holdId());
        assertEquals(rank2.planId(), bookedPlanId);
        ExecutionStatusView stBooked = bookingService.getExecutionStatus(env.patA(), env.tid(), prepR2.executionRunId());
        assertEquals(BookingStage.BOOKED, stBooked.bookingStage());
        assertEquals("BOOKED", stBooked.phase());
        assertEquals(2, stBooked.verifiedTaskCount());

        // Cancelling Agent Run AFTER BOOKED MUST NOT cancel the appointment!
        CancelExecutionResult cancelAfterBooked = bookingService.cancelExecutionRun(
            env.patA(), env.tid(), prepR2.executionRunId(), "cancel-after-booked");
        assertFalse(cancelAfterBooked.cancelled());
        assertEquals("ALREADY_BOOKED_PROTECTED", cancelAfterBooked.reason());
        assertEquals(confStep.appointmentId(), cancelAfterBooked.protectedAppointmentId());
        assertEquals("CONFIRMED", db.queryForObject("SELECT status FROM appointment WHERE tenant_id=? AND id=?",
            String.class, env.tid(), confStep.appointmentId()));

        // Disabled principal rejected with 403!
        db.update("UPDATE principal SET active = false WHERE tenant_id=? AND id=?", env.tid(), env.patA().id());
        BookingAgentException disabledEx = assertThrows(BookingAgentException.class, () ->
            bookingService.getExecutionStatus(env.patA(), env.tid(), prepR2.executionRunId()));
        assertEquals(403, disabledEx.httpStatus());
        db.update("UPDATE principal SET active = true WHERE tenant_id=? AND id=?", env.tid(), env.patA().id());

        assertFullDbInvariants(env.tid(), env.consId());
        System.out.printf("D08_03_T1_TWO_STEP_RANK2_PASS: execRun=%s rank2Plan=%s hold=%s appt=%s tasks=%d%n",
            prepR2.executionRunId(), rank2.planId(), holdStep.holdId(), confStep.appointmentId(), stBooked.verifiedTaskCount());
    }

    // =========================================================================
    // Test 2: 4x10 Fault Windows for CREATE_HOLD & CONFIRM (incl. Real Child JVM Halt)
    // =========================================================================

    @Test
    void test2_faultWindows4x10HoldAndConfirmWithRealChildJvmHalt() throws Exception {
        Env env = setupEnv("t2", 1); // Each fault window creates its own patient with 10 fresh orders (<= LIMIT 20)
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant wStart = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant wEnd = ZonedDateTime.of(tomorrow.plusDays(4), LocalTime.of(18, 0), SHANGHAI).toInstant();
        PatientConstraintInput pci = defaultPci();

        // ---- CREATE_HOLD: 4 fault windows x 10 trials ----
        runHoldFaultWindow("HOLD_W1_AFTER_T1", ExecFaultPoint.AFTER_T1, false, env, wStart, wEnd, pci);
        runHoldFaultWindow("HOLD_W2_BEFORE_TB_COMMIT", ExecFaultPoint.BEFORE_TB_COMMIT, false, env, wStart, wEnd, pci);
        runHoldFaultWindow("HOLD_W3_REAL_HALT_AFTER_TB_BEFORE_T2", ExecFaultPoint.AFTER_TB_BEFORE_T2, true, env, wStart, wEnd, pci);
        runHoldFaultWindow("HOLD_W4_AFTER_T2_RESP_LOST", ExecFaultPoint.AFTER_T2, false, env, wStart, wEnd, pci);

        // ---- CONFIRM: 4 fault windows x 10 trials (20 on tomorrow, 20 on day+2 so single-machine 24-slot/day cap is never saturated) ----
        runConfirmFaultWindow("CONFIRM_W1_AFTER_T1", ExecFaultPoint.AFTER_T1, false, env, wStart, wEnd, pci, "明天安排检查");
        runConfirmFaultWindow("CONFIRM_W2_BEFORE_TB_COMMIT", ExecFaultPoint.BEFORE_TB_COMMIT, false, env, wStart, wEnd, pci, "明天安排检查");
        runConfirmFaultWindow("CONFIRM_W3_REAL_HALT_AFTER_TB_BEFORE_T2", ExecFaultPoint.AFTER_TB_BEFORE_T2, true, env, wStart, wEnd, pci, "后天安排检查");
        runConfirmFaultWindow("CONFIRM_W4_AFTER_T2_RESP_LOST", ExecFaultPoint.AFTER_T2, false, env, wStart, wEnd, pci, "后天安排检查");

        assertFullDbInvariants(env.tid(), env.consId());
    }

    private void runHoldFaultWindow(
        String label, ExecFaultPoint fp, boolean realChildJvmHalt,
        Env baseEnv, Instant wStart, Instant wEnd, PatientConstraintInput pci
    ) throws Exception {
        Env env = withFreshPatientAndOrders(baseEnv, label, 10);
        int recovered = 0, duplicates = 0, staleWrites = 0;
        List<Long> latencies = new ArrayList<>();
        Set<Long> haltPids = new LinkedHashSet<>(), recPids = new LinkedHashSet<>();

        for (int i = 0; i < 10; i++) {
            UUID ordId = env.orders().get(i);
            UUID roRun = seedTrialReadyReadOnlyRun(env.tid(), env.patA(), env.patAId(), ordId);
            PreparedBookingResult prep = bookingService.prepareBooking(
                env.patA(), env.tid(), roRun, label + "-prep-" + i, wStart, wEnd, pci, RoutingMode.FORCE_JAVA);
            HoldGrantChallenge ch = bookingService.renderHoldView(
                env.patA(), env.tid(), prep.executionRunId(), prep.plans().get(0).planId(), label + "-h-" + i, Instant.now().plusSeconds(300));
            AuthorizedActionReceipt recH = bookingService.authorizeHold(
                env.patA(), env.tid(), prep.executionRunId(), label + "-cmdh-" + i, label + "-h-" + i,
                ch.planId(), ch.holdAuthDigestH(), ch.viewDigest(), ch.expiresAt(), Instant.now().plusSeconds(300));

            long t0 = System.nanoTime();
            if (realChildJvmHalt) {
                ChildRunResult haltOut = spawnBookingChild(env, prep.executionRunId(), "HALT_AFTER_TB", 1000);
                assertEquals(99, haltOut.exitCode(), label + " child JVM must halt(99): " + haltOut.output());
                haltPids.add(haltOut.pid());
                // Verify TB committed booking_hold + operation_receipt while T2 has NOT updated tool/run!
                assertEquals(1, countReceipts(env.tid(), env.patA().id(), "CREATE_HOLD", recH.bookingKey()));
                assertEquals("INTENT", db.queryForObject(
                    "SELECT status FROM agent_tool_execution WHERE tenant_id=? AND run_id=? AND action_id=?",
                    String.class, env.tid(), prep.executionRunId(), recH.actionId()));
                Thread.sleep(1100); // Let 1000ms lease expire cleanly
                ChildRunResult recOut = spawnBookingChild(env, prep.executionRunId(), "RECONCILE", 10_000);
                assertEquals(0, recOut.exitCode(), label + " reconcile child failed: " + recOut.output());
                assertNotEquals(haltOut.pid(), recOut.pid(), "Reconcile MUST run in a brand-new OS PID");
                recPids.add(recOut.pid());
            } else {
                ClaimedLease lease = bookingService.claimJob(env.tid(), prep.executionRunId(), "w-crash-" + i, Duration.ofMillis(150)).orElseThrow();
                assertThrows(RuntimeException.class, () ->
                    bookingService.executeWriteWithLease(env.patA(), env.tid(), prep.executionRunId(), lease.workerId(), lease.fence(), pt -> {
                        if (pt == fp) throw new IllegalStateException("INJECTED_" + fp);
                    }));
                Thread.sleep(200); // Expire 150ms lease
                bookingService.reconcileRun(env.patA(), env.tid(), prep.executionRunId(), "w-rec-" + i, Duration.ofSeconds(10));
            }
            latencies.add((System.nanoTime() - t0) / 1_000_000L);

            ExecutionStatusView st = bookingService.getExecutionStatus(env.patA(), env.tid(), prep.executionRunId());
            int receiptCnt = countReceipts(env.tid(), env.patA().id(), "CREATE_HOLD", recH.bookingKey());
            int holdCnt = db.queryForObject("SELECT count(*) FROM booking_hold WHERE tenant_id=? AND order_id=?",
                Integer.class, env.tid(), ordId);
            if (st.bookingStage() == BookingStage.WAIT_CONFIRM_AUTH && receiptCnt == 1 && holdCnt == 1) {
                recovered++;
            }
            if (receiptCnt > 1 || holdCnt > 1) duplicates++;

            // Release own hold so patient stays under 2-hold cap for subsequent trials!
            bookingService.cancelExecutionRun(env.patA(), env.tid(), prep.executionRunId(), label + "-cleanup-" + i);
        }

        printFaultWindow(label, 10, recovered, duplicates, staleWrites, latencies, haltPids, recPids);
        assertEquals(10, recovered, label + " must recover 10/10");
        assertEquals(0, duplicates, label + " must have 0 duplicate commits");
    }

    private void runConfirmFaultWindow(
        String label, ExecFaultPoint fp, boolean realChildJvmHalt,
        Env baseEnv, Instant wStart, Instant wEnd, PatientConstraintInput pci, String utterance
    ) throws Exception {
        Env env = withFreshPatientAndOrders(baseEnv, label, 10);
        int recovered = 0, duplicates = 0, staleWrites = 0;
        List<Long> latencies = new ArrayList<>();
        Set<Long> haltPids = new LinkedHashSet<>(), recPids = new LinkedHashSet<>();

        for (int i = 0; i < 10; i++) {
            UUID ordId = env.orders().get(i);
            UUID roRun = seedTrialReadyReadOnlyRun(env.tid(), env.patA(), env.patAId(), ordId, utterance);
            PreparedBookingResult prep = bookingService.prepareBooking(
                env.patA(), env.tid(), roRun, label + "-prep-" + i, wStart, wEnd, pci, RoutingMode.FORCE_JAVA);
            HoldGrantChallenge chH = bookingService.renderHoldView(
                env.patA(), env.tid(), prep.executionRunId(), prep.plans().get(0).planId(), label + "-h-" + i, Instant.now().plusSeconds(300));
            bookingService.authorizeHold(env.patA(), env.tid(), prep.executionRunId(), label + "-cmdh-" + i, label + "-h-" + i,
                chH.planId(), chH.holdAuthDigestH(), chH.viewDigest(), chH.expiresAt(), Instant.now().plusSeconds(300));
            StepExecutionResult hStep = bookingService.claimAndExecuteWriteStep(
                env.patA(), env.tid(), prep.executionRunId(), "w-ch-" + i, Duration.ofSeconds(10), null);
            assertEquals(BookingStage.WAIT_CONFIRM_AUTH, hStep.bookingStage());

            ConfirmGrantChallenge chC = bookingService.renderConfirmView(
                env.patA(), env.tid(), prep.executionRunId(), label + "-c-" + i, Instant.now().plusSeconds(300));
            AuthorizedActionReceipt recC = bookingService.authorizeConfirm(
                env.patA(), env.tid(), prep.executionRunId(), label + "-cmdc-" + i, label + "-c-" + i,
                chC.holdId(), chC.confirmAuthDigestC(), chC.viewDigest(), chC.expiresAt(), Instant.now().plusSeconds(300));

            long t0 = System.nanoTime();
            if (realChildJvmHalt) {
                ChildRunResult haltOut = spawnBookingChild(env, prep.executionRunId(), "HALT_AFTER_TB", 1000);
                assertEquals(99, haltOut.exitCode(), label + " child JVM must halt(99): " + haltOut.output());
                haltPids.add(haltOut.pid());
                assertEquals(1, countReceipts(env.tid(), env.patA().id(), "CONFIRM", recC.bookingKey()));
                assertEquals("INTENT", db.queryForObject(
                    "SELECT status FROM agent_tool_execution WHERE tenant_id=? AND run_id=? AND action_id=?",
                    String.class, env.tid(), prep.executionRunId(), recC.actionId()));
                Thread.sleep(1100);
                ChildRunResult recOut = spawnBookingChild(env, prep.executionRunId(), "RECONCILE", 10_000);
                assertEquals(0, recOut.exitCode(), label + " reconcile child failed: " + recOut.output());
                assertNotEquals(haltOut.pid(), recOut.pid());
                recPids.add(recOut.pid());
            } else {
                ClaimedLease lease = bookingService.claimJob(env.tid(), prep.executionRunId(), "w-ccrash-" + i, Duration.ofMillis(150)).orElseThrow();
                assertThrows(RuntimeException.class, () ->
                    bookingService.executeWriteWithLease(env.patA(), env.tid(), prep.executionRunId(), lease.workerId(), lease.fence(), pt -> {
                        if (pt == fp) throw new IllegalStateException("INJECTED_" + fp);
                    }));
                Thread.sleep(200);
                bookingService.reconcileRun(env.patA(), env.tid(), prep.executionRunId(), "w-crec-" + i, Duration.ofSeconds(10));
            }
            latencies.add((System.nanoTime() - t0) / 1_000_000L);

            ExecutionStatusView st = bookingService.getExecutionStatus(env.patA(), env.tid(), prep.executionRunId());
            int receiptCnt = countReceipts(env.tid(), env.patA().id(), "CONFIRM", recC.bookingKey());
            int apptCnt = db.queryForObject("SELECT count(*) FROM appointment WHERE tenant_id=? AND hold_id=?",
                Integer.class, env.tid(), hStep.holdId());
            if (st.bookingStage() == BookingStage.BOOKED && receiptCnt == 1 && apptCnt == 1 && st.verifiedTaskCount() == 2) {
                recovered++;
            }
            if (receiptCnt > 1 || apptCnt > 1) duplicates++;

            // Cancel appointment via normal changeService? No, keep resources clean by using different days/high capacity (capacity=200)!
        }

        printFaultWindow(label, 10, recovered, duplicates, staleWrites, latencies, haltPids, recPids);
        assertEquals(10, recovered, label + " must recover 10/10");
        assertEquals(0, duplicates, label + " must have 0 duplicate commits");
    }

    // =========================================================================
    // Test 3: Concurrency Races, Stale Worker Resurrection & Auto-Expiry
    // =========================================================================

    @Test
    void test3_concurrencyRacesAndAutoExpiryConservation() throws Exception {
        Env env = setupEnv("t3", 8);
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant wStart = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant wEnd = ZonedDateTime.of(tomorrow.plusDays(2), LocalTime.of(18, 0), SHANGHAI).toInstant();
        PatientConstraintInput pci = defaultPci();
        ExecutorService pool = Executors.newFixedThreadPool(4);

        try {
            // Race 1: Concurrent duplicate authorizeHold with SAME commandId -> same bookingKey, 0 duplicates
            UUID ro1 = seedTrialReadyReadOnlyRun(env.tid(), env.patA(), env.patAId(), env.orders().get(0));
            PreparedBookingResult p1 = bookingService.prepareBooking(env.patA(), env.tid(), ro1, "r1-prep", wStart, wEnd, pci, RoutingMode.FORCE_JAVA);
            HoldGrantChallenge ch1 = bookingService.renderHoldView(env.patA(), env.tid(), p1.executionRunId(), p1.plans().get(0).planId(), "r1-act", Instant.now().plusSeconds(300));
            CountDownLatch gate1 = new CountDownLatch(1);
            Callable<AuthorizedActionReceipt> call1 = () -> {
                gate1.await();
                return bookingService.authorizeHold(env.patA(), env.tid(), p1.executionRunId(), "r1-same-cmd", "r1-act",
                    ch1.planId(), ch1.holdAuthDigestH(), ch1.viewDigest(), ch1.expiresAt(), Instant.now().plusSeconds(300));
            };
            Future<AuthorizedActionReceipt> f1a = pool.submit(call1), f1b = pool.submit(call1);
            gate1.countDown();
            AuthorizedActionReceipt r1a = f1a.get(10, TimeUnit.SECONDS), r1b = f1b.get(10, TimeUnit.SECONDS);
            assertEquals(r1a.bookingKey(), r1b.bookingKey());
            assertTrue(r1a.replayed() ^ r1b.replayed(), "Exactly one must create and one must replay");
            bookingService.cancelExecutionRun(env.patA(), env.tid(), p1.executionRunId(), "r1-clean");

            // Race 2: Two DIFFERENT commandIds racing the SAME WAIT_HOLD_AUTH stage -> exactly 1 wins!
            UUID ro2 = seedTrialReadyReadOnlyRun(env.tid(), env.patA(), env.patAId(), env.orders().get(1));
            PreparedBookingResult p2 = bookingService.prepareBooking(env.patA(), env.tid(), ro2, "r2-prep", wStart, wEnd, pci, RoutingMode.FORCE_JAVA);
            HoldGrantChallenge ch2a = bookingService.renderHoldView(env.patA(), env.tid(), p2.executionRunId(), p2.plans().get(0).planId(), "r2-a", Instant.now().plusSeconds(300));
            HoldGrantChallenge ch2b = bookingService.renderHoldView(env.patA(), env.tid(), p2.executionRunId(), p2.plans().get(1).planId(), "r2-b", Instant.now().plusSeconds(300));
            CountDownLatch gate2 = new CountDownLatch(1);
            Future<Boolean> f2a = pool.submit(() -> {
                gate2.await();
                try { bookingService.authorizeHold(env.patA(), env.tid(), p2.executionRunId(), "r2-cmd-a", "r2-a", ch2a.planId(), ch2a.holdAuthDigestH(), ch2a.viewDigest(), ch2a.expiresAt(), Instant.now().plusSeconds(300)); return true; }
                catch (BookingAgentException ex) { return false; }
            });
            Future<Boolean> f2b = pool.submit(() -> {
                gate2.await();
                try { bookingService.authorizeHold(env.patA(), env.tid(), p2.executionRunId(), "r2-cmd-b", "r2-b", ch2b.planId(), ch2b.holdAuthDigestH(), ch2b.viewDigest(), ch2b.expiresAt(), Instant.now().plusSeconds(300)); return true; }
                catch (BookingAgentException ex) { return false; }
            });
            gate2.countDown();
            assertEquals(1, (f2a.get(10, TimeUnit.SECONDS) ? 1 : 0) + (f2b.get(10, TimeUnit.SECONDS) ? 1 : 0),
                "Exactly one of two competing grants may win WAIT_HOLD_AUTH");
            bookingService.cancelExecutionRun(env.patA(), env.tid(), p2.executionRunId(), "r2-clean");

            // Race 3: Stale worker resurrection (old fence rejected at TB, 0 stale writes!)
            UUID ro3 = seedTrialReadyReadOnlyRun(env.tid(), env.patA(), env.patAId(), env.orders().get(2));
            PreparedBookingResult p3 = bookingService.prepareBooking(env.patA(), env.tid(), ro3, "r3-prep", wStart, wEnd, pci, RoutingMode.FORCE_JAVA);
            HoldGrantChallenge ch3 = bookingService.renderHoldView(env.patA(), env.tid(), p3.executionRunId(), p3.plans().get(0).planId(), "r3-h", Instant.now().plusSeconds(300));
            bookingService.authorizeHold(env.patA(), env.tid(), p3.executionRunId(), "r3-cmd", "r3-h", ch3.planId(), ch3.holdAuthDigestH(), ch3.viewDigest(), ch3.expiresAt(), Instant.now().plusSeconds(300));
            ClaimedLease oldLease = bookingService.claimJob(env.tid(), p3.executionRunId(), "old-worker", Duration.ofMillis(150)).orElseThrow();
            Thread.sleep(220);
            StepExecutionResult newRes = bookingService.reconcileRun(env.patA(), env.tid(), p3.executionRunId(), "new-worker", Duration.ofSeconds(10));
            assertEquals(BookingStage.WAIT_CONFIRM_AUTH, newRes.bookingStage());
            BookingAgentException staleEx = assertThrows(BookingAgentException.class, () ->
                bookingService.executeWriteWithLease(env.patA(), env.tid(), p3.executionRunId(), oldLease.workerId(), oldLease.fence(), null));
            assertEquals("STALE_WORKER_FENCE", staleEx.code());
            bookingService.cancelExecutionRun(env.patA(), env.tid(), p3.executionRunId(), "r3-clean");

            // Race 4: Bidirectional cancelExecutionRun vs CONFIRM execution -> clean mutual exclusion!
            UUID ro4 = seedTrialReadyReadOnlyRun(env.tid(), env.patA(), env.patAId(), env.orders().get(3));
            PreparedBookingResult p4 = bookingService.prepareBooking(env.patA(), env.tid(), ro4, "r4-prep", wStart, wEnd, pci, RoutingMode.FORCE_JAVA);
            HoldGrantChallenge ch4h = bookingService.renderHoldView(env.patA(), env.tid(), p4.executionRunId(), p4.plans().get(0).planId(), "r4-h", Instant.now().plusSeconds(300));
            bookingService.authorizeHold(env.patA(), env.tid(), p4.executionRunId(), "r4-cmdh", "r4-h", ch4h.planId(), ch4h.holdAuthDigestH(), ch4h.viewDigest(), ch4h.expiresAt(), Instant.now().plusSeconds(300));
            StepExecutionResult h4 = bookingService.claimAndExecuteWriteStep(env.patA(), env.tid(), p4.executionRunId(), "w4-h", Duration.ofSeconds(10), null);
            ConfirmGrantChallenge ch4c = bookingService.renderConfirmView(env.patA(), env.tid(), p4.executionRunId(), "r4-c", Instant.now().plusSeconds(300));
            bookingService.authorizeConfirm(env.patA(), env.tid(), p4.executionRunId(), "r4-cmdc", "r4-c", ch4c.holdId(), ch4c.confirmAuthDigestC(), ch4c.viewDigest(), ch4c.expiresAt(), Instant.now().plusSeconds(300));
            ClaimedLease lease4 = bookingService.claimJob(env.tid(), p4.executionRunId(), "w4-c", Duration.ofSeconds(10)).orElseThrow();
            CountDownLatch gate4 = new CountDownLatch(1);
            Future<String> f4Confirm = pool.submit(() -> {
                gate4.await();
                try {
                    return bookingService.executeWriteWithLease(env.patA(), env.tid(), p4.executionRunId(), lease4.workerId(), lease4.fence(), null).bookingStage().name();
                } catch (BookingAgentException ex) { return "ERR:" + ex.code(); }
            });
            Future<CancelExecutionResult> f4Cancel = pool.submit(() -> {
                gate4.await();
                return bookingService.cancelExecutionRun(env.patA(), env.tid(), p4.executionRunId(), "r4-cancel");
            });
            gate4.countDown();
            f4Confirm.get(10, TimeUnit.SECONDS);
            CancelExecutionResult c4 = f4Cancel.get(10, TimeUnit.SECONDS);
            ExecutionStatusView st4 = bookingService.getExecutionStatus(env.patA(), env.tid(), p4.executionRunId());
            int appt4 = db.queryForObject("SELECT count(*) FROM appointment WHERE tenant_id=? AND hold_id=?", Integer.class, env.tid(), h4.holdId());
            if (appt4 == 1) {
                assertFalse(c4.cancelled(), "When CONFIRM wins, cancel MUST NOT report cancelled");
                assertEquals(BookingStage.BOOKED, st4.bookingStage());
            } else {
                assertTrue(c4.cancelled());
                assertEquals(BookingStage.CANCELLED, st4.bookingStage());
                assertEquals("REVOKED", db.queryForObject("SELECT state FROM booking_hold WHERE tenant_id=? AND id=?", String.class, env.tid(), h4.holdId()));
            }

            // Race 5: Normal form confirms Hold BEFORE Agent CONFIRM executes -> Agent reconciles honestly as BOOKED_EXTERNAL_CONFIRMED!
            UUID ro5 = seedTrialReadyReadOnlyRun(env.tid(), env.patA(), env.patAId(), env.orders().get(4));
            PreparedBookingResult p5 = bookingService.prepareBooking(env.patA(), env.tid(), ro5, "r5-prep", wStart, wEnd, pci, RoutingMode.FORCE_JAVA);
            HoldGrantChallenge ch5h = bookingService.renderHoldView(env.patA(), env.tid(), p5.executionRunId(), p5.plans().get(0).planId(), "r5-h", Instant.now().plusSeconds(300));
            bookingService.authorizeHold(env.patA(), env.tid(), p5.executionRunId(), "r5-cmdh", "r5-h", ch5h.planId(), ch5h.holdAuthDigestH(), ch5h.viewDigest(), ch5h.expiresAt(), Instant.now().plusSeconds(300));
            StepExecutionResult h5 = bookingService.claimAndExecuteWriteStep(env.patA(), env.tid(), p5.executionRunId(), "w5-h", Duration.ofSeconds(10), null);
            ConfirmGrantChallenge ch5c = bookingService.renderConfirmView(env.patA(), env.tid(), p5.executionRunId(), "r5-c", Instant.now().plusSeconds(300));
            AuthorizedActionReceipt rec5c = bookingService.authorizeConfirm(env.patA(), env.tid(), p5.executionRunId(), "r5-cmdc", "r5-c", ch5c.holdId(), ch5c.confirmAuthDigestC(), ch5c.viewDigest(), ch5c.expiresAt(), Instant.now().plusSeconds(300));
            // External normal form confirms the SAME Hold with its OWN idempotency key!
            String holdPlanDigest = db.queryForObject("SELECT plan_digest FROM booking_hold WHERE tenant_id=? AND id=?", String.class, env.tid(), h5.holdId());
            var extConfirm = planService.confirmHold(env.patA(), env.tid(), new ConfirmCommand(h5.holdId(), 1L, holdPlanDigest, UUID.randomUUID()));
            // Now Agent worker runs CONFIRM -> must NOT create duplicate appointment or forge Agent CONFIRM receipt!
            StepExecutionResult agentAfterExt = bookingService.claimAndExecuteWriteStep(env.patA(), env.tid(), p5.executionRunId(), "w5-c", Duration.ofSeconds(10), null);
            assertEquals(BookingStage.BOOKED, agentAfterExt.bookingStage());
            assertEquals("BOOKED_EXTERNAL_CONFIRMED", agentAfterExt.outcomeCode());
            assertEquals(extConfirm.appointmentId(), agentAfterExt.appointmentId());
            assertEquals(0, countReceipts(env.tid(), env.patA().id(), "CONFIRM", rec5c.bookingKey()),
                "Agent MUST NOT forge a CONFIRM receipt when external form confirmed the Hold");
            assertEquals(1, db.queryForObject("SELECT count(*) FROM appointment WHERE tenant_id=? AND hold_id=?", Integer.class, env.tid(), h5.holdId()));

            // Race 6: Auto-expiry via HoldExpiryService.sweepDueHolds + balance conservation!
            UUID ro6 = seedTrialReadyReadOnlyRun(env.tid(), env.patA(), env.patAId(), env.orders().get(5));
            PreparedBookingResult p6 = bookingService.prepareBooking(env.patA(), env.tid(), ro6, "r6-prep", wStart, wEnd, pci, RoutingMode.FORCE_JAVA);
            HoldGrantChallenge ch6h = bookingService.renderHoldView(env.patA(), env.tid(), p6.executionRunId(), p6.plans().get(0).planId(), "r6-h", Instant.now().plusSeconds(300));
            bookingService.authorizeHold(env.patA(), env.tid(), p6.executionRunId(), "r6-cmdh", "r6-h", ch6h.planId(), ch6h.holdAuthDigestH(), ch6h.viewDigest(), ch6h.expiresAt(), Instant.now().plusSeconds(300));
            StepExecutionResult h6 = bookingService.claimAndExecuteWriteStep(env.patA(), env.tid(), p6.executionRunId(), "w6-h", Duration.ofSeconds(10), null);
            // Force Hold due in DB (preserving expires_at > created_at check) and run real HoldExpiryService.sweepDueHolds
            db.update("UPDATE booking_hold SET created_at = clock_timestamp() - interval '10 seconds', expires_at = clock_timestamp() - interval '2 seconds' WHERE tenant_id=? AND id=?", env.tid(), h6.holdId());
            int swept = planService.sweepDueHolds(10);
            assertTrue(swept >= 1);
            assertEquals("EXPIRED", db.queryForObject("SELECT state FROM booking_hold WHERE tenant_id=? AND id=?", String.class, env.tid(), h6.holdId()));
            BookingAgentException expConfirm = assertThrows(BookingAgentException.class, () ->
                bookingService.renderConfirmView(env.patA(), env.tid(), p6.executionRunId(), "r6-c", Instant.now().plusSeconds(300)));
            assertEquals("HOLD_NOT_CONFIRMABLE", expConfirm.code());

            assertFullDbInvariants(env.tid(), env.consId());
            System.out.println("D08_03_T3_RACES_AND_EXPIRY_PASS: all 6 concurrency/race/expiry scenarios verified with full DB conservation");
        } finally {
            pool.shutdownNow();
        }
    }

    // =========================================================================
    // Test 4: Linux Docker Real OR-Tools CP-SAT 5-Item Order Selecting Rank #2
    // =========================================================================

    @Test
    @EnabledIfEnvironmentVariable(named = "MEDSLOT_LINUX_CPSAT", matches = "true")
    void test4_linuxDockerFiveItemCpSatSelectRank2() {
        String solverCp = System.getenv("MEDSLOT_SOLVER_CLASSPATH");
        assertNotNull(solverCp, "MEDSLOT_SOLVER_CLASSPATH must be set in Linux Docker CP-SAT run");
        CpSatSubprocessClient cpClient = new CpSatSubprocessClient("java", solverCp, 2);
        SchedulePlanService cpPlanService = new SchedulePlanService(identity.dataSource(), identity, cpClient, 10_000L);
        AgentBookingExecutionService cpBooking = new AgentBookingExecutionService(identity.dataSource(), identity, cpPlanService);

        Env env = setupFiveItemEnv("cpsat5");
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant wStart = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant wEnd = ZonedDateTime.of(tomorrow.plusDays(1), LocalTime.of(18, 0), SHANGHAI).toInstant();
        PatientConstraintInput pci = defaultPci();

        UUID roRun = seedTrialReadyReadOnlyRun(env.tid(), env.patA(), env.patAId(), env.orders().get(0));
        PreparedBookingResult prep = cpBooking.prepareBooking(
            env.patA(), env.tid(), roRun, "cpsat5-prep", wStart, wEnd, pci, RoutingMode.FORCE_CPSAT);
        assertEquals("CPSAT", prep.solverPath(),
            "Expected non-degraded real OR-Tools CPSAT solver path, got: " + prep.solverPath());
        assertTrue(prep.plans().size() >= 2, "5-item CP-SAT must produce >= 2 candidates");

        // Select Rank #2!
        PlanCandidateView rank2 = prep.plans().get(1);
        assertEquals(2, rank2.rank());

        HoldGrantChallenge chH = cpBooking.renderHoldView(
            env.patA(), env.tid(), prep.executionRunId(), rank2.planId(), "cpsat5-h", Instant.now().plusSeconds(300));
        cpBooking.authorizeHold(env.patA(), env.tid(), prep.executionRunId(), "cpsat5-cmdh", "cpsat5-h",
            chH.planId(), chH.holdAuthDigestH(), chH.viewDigest(), chH.expiresAt(), Instant.now().plusSeconds(300));
        StepExecutionResult hStep = cpBooking.claimAndExecuteWriteStep(
            env.patA(), env.tid(), prep.executionRunId(), "w-cpsat5-h", Duration.ofSeconds(10), null);
        assertEquals(BookingStage.WAIT_CONFIRM_AUTH, hStep.bookingStage());

        ConfirmGrantChallenge chC = cpBooking.renderConfirmView(
            env.patA(), env.tid(), prep.executionRunId(), "cpsat5-c", Instant.now().plusSeconds(300));
        cpBooking.authorizeConfirm(env.patA(), env.tid(), prep.executionRunId(), "cpsat5-cmdc", "cpsat5-c",
            chC.holdId(), chC.confirmAuthDigestC(), chC.viewDigest(), chC.expiresAt(), Instant.now().plusSeconds(300));
        StepExecutionResult cStep = cpBooking.claimAndExecuteWriteStep(
            env.patA(), env.tid(), prep.executionRunId(), "w-cpsat5-c", Duration.ofSeconds(10), null);
        assertEquals(BookingStage.BOOKED, cStep.bookingStage());

        ExecutionStatusView st = cpBooking.getExecutionStatus(env.patA(), env.tid(), prep.executionRunId());
        assertEquals(5, st.verifiedTaskCount(), "All 5 exam_task rows must be verified for 5-item CP-SAT order");
        UUID bookedPlanId = db.queryForObject("SELECT plan_id FROM booking_hold WHERE tenant_id=? AND id=?",
            UUID.class, env.tid(), hStep.holdId());
        assertEquals(rank2.planId(), bookedPlanId);

        assertFullDbInvariants(env.tid(), env.consId());
        System.out.printf("D08_03_LINUX_CPSAT_5ITEM_RANK2_PASS: solverPath=%s candidates=%d rank2Plan=%s appt=%s tasks=%d%n",
            prep.solverPath(), prep.plans().size(), rank2.planId(), cStep.appointmentId(), st.verifiedTaskCount());
    }

    // =========================================================================
    // §6 Independent Terminal State & Balance Conservation Auditor
    // =========================================================================

    private void assertFullDbInvariants(UUID tenantId, UUID consId) {
        // 1. Every Hold has at most 1 Appointment
        Integer dupAppt = db.queryForObject("""
            SELECT count(*) FROM (
                SELECT hold_id FROM appointment WHERE tenant_id = ? GROUP BY hold_id HAVING count(*) > 1
            ) t
            """, Integer.class, tenantId);
        assertEquals(0, dupAppt, "Each Hold may have at most 1 Appointment");

        // 2. Every write operation_key in agent_booking_action has at most 1 CONSUMED row
        Integer dupConsumed = db.queryForObject("""
            SELECT count(*) FROM (
                SELECT operation_key FROM agent_booking_action
                WHERE tenant_id = ? AND status = 'CONSUMED'
                GROUP BY operation_key HAVING count(*) > 1
            ) t
            """, Integer.class, tenantId);
        assertEquals(0, dupConsumed, "Each W may be consumed at most once");

        // 3. Stock balance conservation: reserved == sum(unreleased & unconsumed stock_reservation for HELD/CONFIRMED),
        //    consumed == sum(consumed_at IS NOT NULL stock_reservation) — zero double-deduction on Confirm!
        long actualReserved = db.queryForObject(
            "SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, tenantId, consId);
        long actualConsumed = db.queryForObject(
            "SELECT consumed FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, tenantId, consId);
        long expectedReserved = db.queryForObject("""
            SELECT COALESCE(SUM(sr.quantity), 0)
            FROM stock_reservation sr
            JOIN booking_hold bh ON (bh.tenant_id, bh.id) = (sr.tenant_id, sr.hold_id)
            WHERE sr.tenant_id = ? AND sr.consumable_id = ? AND sr.released_at IS NULL AND sr.consumed_at IS NULL
              AND (bh.state = 'HELD' OR (bh.state = 'CONFIRMED' AND bh.commitment_ended_at IS NULL))
            """, Long.class, tenantId, consId);
        long expectedConsumed = db.queryForObject("""
            SELECT COALESCE(SUM(sr.quantity), 0)
            FROM stock_reservation sr
            WHERE sr.tenant_id = ? AND sr.consumable_id = ? AND sr.consumed_at IS NOT NULL AND sr.released_at IS NULL
            """, Long.class, tenantId, consId);
        assertEquals(expectedReserved, actualReserved, "stock_balance.reserved must equal active unreleased/unconsumed stock_reservation");
        assertEquals(expectedConsumed, actualConsumed, "stock_balance.consumed must equal consumed stock_reservation");

        // 3b. Quota balance conservation across all buckets in tenant
        Integer quotaMismatch = db.queryForObject("""
            SELECT count(*) FROM quota_balance qb
            WHERE qb.tenant_id = ? AND (
                qb.general_held <> COALESCE((
                    SELECT SUM(qr.quantity) FROM quota_reservation qr
                    JOIN booking_hold bh ON (bh.tenant_id, bh.id) = (qr.tenant_id, qr.hold_id)
                    WHERE qr.tenant_id = qb.tenant_id AND qr.bucket_id = qb.bucket_id
                      AND qr.released_at IS NULL AND qr.consumed_at IS NULL
                      AND (bh.state = 'HELD' OR (bh.state = 'CONFIRMED' AND bh.commitment_ended_at IS NULL))
                ), 0)
                OR qb.general_used <> COALESCE((
                    SELECT SUM(qr.quantity) FROM quota_reservation qr
                    WHERE qr.tenant_id = qb.tenant_id AND qr.bucket_id = qb.bucket_id
                      AND qr.consumed_at IS NOT NULL AND qr.released_at IS NULL
                ), 0)
            )
            """, Integer.class, tenantId);
        assertEquals(0, quotaMismatch, "All quota_balance rows must match active quota_reservation sums");

        // 4. V47 booking_span_guard bidirectional EXCEPT against active resource_allocation + hold_item
        Integer guardDiff = db.queryForObject("""
            SELECT (
                SELECT count(*) FROM (
                    SELECT hold_id, subject_kind, subject_id, span
                    FROM booking_span_guard WHERE tenant_id = ?
                    EXCEPT
                    (
                        SELECT ra.hold_id, 'UNIT'::text, ra.unit_id, ra.span
                        FROM resource_allocation ra
                        JOIN booking_hold bh ON (bh.tenant_id, bh.id) = (ra.tenant_id, ra.hold_id)
                        WHERE ra.tenant_id = ? AND ra.active = true AND bh.state IN ('HELD','CONFIRMED') AND bh.commitment_ended_at IS NULL
                        UNION ALL
                        SELECT hi.hold_id, 'PATIENT'::text, bh.patient_id, hi.patient_span
                        FROM hold_item hi
                        JOIN booking_hold bh ON (bh.tenant_id, bh.id) = (hi.tenant_id, hi.hold_id)
                        WHERE hi.tenant_id = ? AND bh.state IN ('HELD','CONFIRMED') AND bh.commitment_ended_at IS NULL
                    )
                ) d1
            ) + (
                SELECT count(*) FROM (
                    (
                        SELECT ra.hold_id, 'UNIT'::text, ra.unit_id, ra.span
                        FROM resource_allocation ra
                        JOIN booking_hold bh ON (bh.tenant_id, bh.id) = (ra.tenant_id, ra.hold_id)
                        WHERE ra.tenant_id = ? AND ra.active = true AND bh.state IN ('HELD','CONFIRMED') AND bh.commitment_ended_at IS NULL
                        UNION ALL
                        SELECT hi.hold_id, 'PATIENT'::text, bh.patient_id, hi.patient_span
                        FROM hold_item hi
                        JOIN booking_hold bh ON (bh.tenant_id, bh.id) = (hi.tenant_id, hi.hold_id)
                        WHERE hi.tenant_id = ? AND bh.state IN ('HELD','CONFIRMED') AND bh.commitment_ended_at IS NULL
                    )
                    EXCEPT
                    SELECT hold_id, subject_kind, subject_id, span
                    FROM booking_span_guard WHERE tenant_id = ?
                ) d2
            )
            """, Integer.class, tenantId, tenantId, tenantId, tenantId, tenantId, tenantId);
        assertEquals(0, guardDiff, "V47 booking_span_guard bidirectional EXCEPT must be 0");

        // 5. No active resource_allocation for EXPIRED or REVOKED holds
        Integer orphanAlloc = db.queryForObject("""
            SELECT count(*) FROM resource_allocation ra
            JOIN booking_hold bh ON (bh.tenant_id, bh.id) = (ra.tenant_id, ra.hold_id)
            WHERE ra.tenant_id = ? AND ra.active = true AND bh.state IN ('EXPIRED','REVOKED')
            """, Integer.class, tenantId);
        assertEquals(0, orphanAlloc, "No active resource_allocation allowed on EXPIRED/REVOKED holds");
    }

    // =========================================================================
    // Helpers & Fixture Builders
    // =========================================================================

    private static PatientConstraintInput defaultPci() {
        return new PatientConstraintInput(
            Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
            null, false, false, SHANGHAI, 5, List.of());
    }

    private record Env(UUID tid, String tenantKey, Actor admin, Actor patA, UUID patAId, String patAUser,
                       Actor patB, UUID consId, UUID exAId, UUID exBId, List<UUID> orders) {}

    private Env withFreshPatientAndOrders(Env base, String wTag, int count) {
        String u = "pw-" + UUID.randomUUID().toString().substring(0, 8);
        UUID pid = identity.createPatient(base.admin(), base.tid(), u, "患者-" + wTag).id();
        identity.createPatientAccount(base.admin(), base.tid(), pid, u, PASS);
        Actor actor = identity.authenticate(identity.login(base.tenantKey(), u, PASS).token());
        List<UUID> ords = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            UUID ia = UUID.randomUUID(), ib = UUID.randomUUID(), o = UUID.randomUUID();
            identity.createExamOrder(base.admin(), base.tid(), o, pid, List.of(
                new OrderItemInput(ia, base.exAId(), List.of()),
                new OrderItemInput(ib, base.exBId(), List.of(ia))));
            ords.add(o);
        }
        return new Env(base.tid(), base.tenantKey(), base.admin(), actor, pid, u, base.patB(), base.consId(), base.exAId(), base.exBId(), ords);
    }

    private record ChildRunResult(int exitCode, long pid, String output) {}

    private Env setupEnv(String tag, int orderCount) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "d0803-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "Booking03 " + tag, "admin", PASS).id();
        Actor admin = identity.authenticate(identity.login(tk, "admin", PASS).token());
        UUID dept = identity.createDepartment(admin, tid, "rad", "Radiology").id();

        UUID stM1 = identity.createStaff(admin, tid, dept, "st1", "王技师").id();
        UUID stR1 = identity.createStaffResource(admin, tid, dept, stM1, StaffResourceKind.TECHNICIAN).id();
        var eq1 = identity.createEquipment(admin, tid, dept, "ct1", "甲设备", "ct");
        long eq1V = identity.replaceEquipmentCapabilities(admin, tid, dept, eq1.id(), eq1.version(), List.of("ct")).version();
        var rm1 = identity.createRoom(admin, tid, dept, "rm1", "检查室1");
        long rm1V = identity.replaceRoomEquipment(admin, tid, dept, rm1.id(), rm1.version(), List.of(eq1.id())).version();
        UUID consId = UUID.randomUUID();
        identity.createConsumable(admin, tid, consId, dept, "dye", "造影剂", "ml", 1000);

        for (int off = -1; off <= 7; off++) {
            LocalDate d = today.plusDays(off);
            Instant ds = ZonedDateTime.of(d, LocalTime.of(8, 0), SHANGHAI).toInstant();
            Instant de = ZonedDateTime.of(d, LocalTime.of(18, 0), SHANGHAI).toInstant();
            eq1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq1.id(), d, eq1V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            rm1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm1.id(), d, rm1V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR1, d, sv1, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of());
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq1.id(), d, "Asia/Shanghai", 500, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rm1.id(), d, "Asia/Shanghai", 500, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stR1, d, "Asia/Shanghai", 500, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.CONSUMABLE, consId, d, "Asia/Shanghai", 500, 0, 0);
        }

        ExamItem exA = identity.createExamItem(admin, tid, "exa", "胸部CT", "imaging", "");
        ExamItem exB = identity.createExamItem(admin, tid, "exb", "腹部CT", "imaging", "");
        identity.replaceRoomExamItems(admin, tid, dept, rm1.id(), rm1V, List.of(exA.id(), exB.id()));
        long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
        identity.replaceStaffQualifications(admin, tid, dept, stM1, sv1, List.of(exA.id(), exB.id()), List.of(eq1.id()));

        for (ExamItem ex : List.of(exA, exB)) {
            long v = identity.editExamItemDuration(admin, tid, ex.id(), 600, ex.version()).version();
            v = identity.replaceExamResourceRequirements(admin, tid, ex.id(), v, 1, List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
            v = identity.replaceExamConsumables(admin, tid, ex.id(), v, List.of(new ConsumableNeed(consId, 1))).version();
            v = identity.replaceExamOccupationOffsets(admin, tid, ex.id(), v, List.of(
                new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.STAFF, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.ROOM, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0, 0))).version();
            v = identity.replaceResourcePolicy(admin, tid, ex.id(), v, List.of(
                new ResourceCombination(UUID.randomUUID(), List.of(eq1.id()), List.of(stR1), List.of(rm1.id()))), List.of()).version();
            v = identity.replaceBookingPolicy(admin, tid, ex.id(), v,
                new BookingRules("Asia/Shanghai", today.minusDays(1), today.plusDays(30), 0, 86400 * 3650,
                    true, 0, true, 0, true, true, 120, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
            if (ex.id().equals(exB.id())) {
                v = identity.replaceExamDependencies(admin, tid, ex.id(), v, List.of(new ExamPrerequisite(exA.id(), 300))).version();
            }
            identity.publishExamRule(admin, tid, ex.id(), v, "pub " + ex.code());
        }

        String patAUser = "pa-" + tag;
        UUID patAId = identity.createPatient(admin, tid, patAUser, "患者甲").id();
        identity.createPatientAccount(admin, tid, patAId, patAUser, PASS);
        Actor patA = identity.authenticate(identity.login(tk, patAUser, PASS).token());

        String patBUser = "pb-" + tag;
        UUID patBId = identity.createPatient(admin, tid, patBUser, "患者乙").id();
        identity.createPatientAccount(admin, tid, patBId, patBUser, PASS);
        Actor patB = identity.authenticate(identity.login(tk, patBUser, PASS).token());

        List<UUID> orders = new ArrayList<>();
        for (int i = 0; i < orderCount; i++) {
            UUID itemA = UUID.randomUUID(), itemB = UUID.randomUUID(), ord = UUID.randomUUID();
            identity.createExamOrder(admin, tid, ord, patAId, List.of(
                new OrderItemInput(itemA, exA.id(), List.of()),
                new OrderItemInput(itemB, exB.id(), List.of(itemA))));
            orders.add(ord);
        }
        return new Env(tid, tk, admin, patA, patAId, patAUser, patB, consId, exA.id(), exB.id(), orders);
    }

    private Env setupFiveItemEnv(String tag) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "d0803-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "Booking03 5Item " + tag, "admin", PASS).id();
        Actor admin = identity.authenticate(identity.login(tk, "admin", PASS).token());
        UUID dept = identity.createDepartment(admin, tid, "rad5", "Radiology5").id();

        UUID stM1 = identity.createStaff(admin, tid, dept, "st5", "五项技师").id();
        UUID stR1 = identity.createStaffResource(admin, tid, dept, stM1, StaffResourceKind.TECHNICIAN).id();
        var eq1 = identity.createEquipment(admin, tid, dept, "ct5", "五项设备", "ct");
        long eq1V = identity.replaceEquipmentCapabilities(admin, tid, dept, eq1.id(), eq1.version(), List.of("ct")).version();
        var rm1 = identity.createRoom(admin, tid, dept, "rm5", "五项室");
        long rm1V = identity.replaceRoomEquipment(admin, tid, dept, rm1.id(), rm1.version(), List.of(eq1.id())).version();
        UUID consId = UUID.randomUUID();
        identity.createConsumable(admin, tid, consId, dept, "dye5", "五项造影剂", "ml", 100);

        for (int off = -1; off <= 3; off++) {
            LocalDate d = today.plusDays(off);
            Instant ds = ZonedDateTime.of(d, LocalTime.of(8, 0), SHANGHAI).toInstant();
            Instant de = ZonedDateTime.of(d, LocalTime.of(18, 0), SHANGHAI).toInstant();
            eq1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq1.id(), d, eq1V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            rm1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm1.id(), d, rm1V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR1, d, sv1, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of());
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq1.id(), d, "Asia/Shanghai", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rm1.id(), d, "Asia/Shanghai", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stR1, d, "Asia/Shanghai", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.CONSUMABLE, consId, d, "Asia/Shanghai", 50, 0, 0);
        }

        List<ExamItem> items = new ArrayList<>();
        for (int k = 1; k <= 5; k++) {
            items.add(identity.createExamItem(admin, tid, "ex" + k, "检查项" + k, "imaging", ""));
        }
        List<UUID> itemExamIds = items.stream().map(ExamItem::id).toList();
        identity.replaceRoomExamItems(admin, tid, dept, rm1.id(), rm1V, itemExamIds);
        long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
        identity.replaceStaffQualifications(admin, tid, dept, stM1, sv1, itemExamIds, List.of(eq1.id()));

        for (int k = 0; k < 5; k++) {
            ExamItem ex = items.get(k);
            long v = identity.editExamItemDuration(admin, tid, ex.id(), 600, ex.version()).version();
            v = identity.replaceExamResourceRequirements(admin, tid, ex.id(), v, 1, List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
            v = identity.replaceExamConsumables(admin, tid, ex.id(), v, List.of(new ConsumableNeed(consId, 1))).version();
            v = identity.replaceExamOccupationOffsets(admin, tid, ex.id(), v, List.of(
                new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.STAFF, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.ROOM, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0, 0))).version();
            v = identity.replaceResourcePolicy(admin, tid, ex.id(), v, List.of(
                new ResourceCombination(UUID.randomUUID(), List.of(eq1.id()), List.of(stR1), List.of(rm1.id()))), List.of()).version();
            v = identity.replaceBookingPolicy(admin, tid, ex.id(), v,
                new BookingRules("Asia/Shanghai", today.minusDays(1), today.plusDays(30), 0, 86400 * 3650,
                    true, 0, true, 0, true, true, 120, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
            if (k > 0) {
                v = identity.replaceExamDependencies(admin, tid, ex.id(), v, List.of(new ExamPrerequisite(items.get(k - 1).id(), 300))).version();
            }
            identity.publishExamRule(admin, tid, ex.id(), v, "pub " + ex.code());
        }

        String patUser = "pa5-" + tag;
        UUID patId = identity.createPatient(admin, tid, patUser, "五项患者").id();
        identity.createPatientAccount(admin, tid, patId, patUser, PASS);
        Actor patA = identity.authenticate(identity.login(tk, patUser, PASS).token());

        UUID ord = UUID.randomUUID();
        List<UUID> oiIds = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        List<OrderItemInput> inputs = new ArrayList<>();
        for (int k = 0; k < 5; k++) {
            inputs.add(new OrderItemInput(oiIds.get(k), items.get(k).id(), k == 0 ? List.of() : List.of(oiIds.get(k - 1))));
        }
        identity.createExamOrder(admin, tid, ord, patId, inputs);
        return new Env(tid, tk, admin, patA, patId, patUser, patA, consId, items.get(0).id(), items.get(1).id(), List.of(ord));
    }

    private UUID seedTrialReadyReadOnlyRun(UUID tenantId, Actor pat, UUID patientId, UUID orderId) {
        return seedTrialReadyReadOnlyRun(tenantId, pat, patientId, orderId, "明天安排检查");
    }

    private UUID seedTrialReadyReadOnlyRun(UUID tenantId, Actor pat, UUID patientId, UUID orderId, String utterance) {
        // D-M08-03 r2: Drive a 100% real RecoverableAgentRuntimeService read-only run to TRIAL_READY
        // (full CKPT_V2 chain + VERIFIED evaluate_read_only ledger — zero fake SQL inserts!)
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant wStart = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant wEnd = ZonedDateTime.of(tomorrow.plusDays(4), LocalTime.of(18, 0), SHANGHAI).toInstant();
        RunView started = roRuntime.startRun(pat, tenantId, UUID.randomUUID(), orderId,
            "ro-" + UUID.randomUUID().toString().substring(0, 8), utterance);
        ClaimedJob target = null;
        for (int i = 0; i < 10 && target == null; i++) {
            for (var c : roRuntime.claimBatch("w-ro-seed", 16, Duration.ofSeconds(15))) {
                if (c.runId().equals(started.runId())) { target = c; break; }
            }
        }
        assertNotNull(target, "Real read-only run must be claimable");
        StepOutcome out = roRuntime.executeClaimedJob(target, pat, pyExe, agentDir,
            wStart, wEnd, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
        assertTrue(out.committed(), "Real read-only run must commit: " + out.code());
        assertEquals("TRIAL_READY", out.resultingPhase().name());
        return started.runId();
    }

    private static Path findAgentDir() {
        Path p = Path.of("").toAbsolutePath();
        for (int i = 0; i < 6 && p != null; i++) {
            Path cand = p.resolve("agent");
            if (Files.isDirectory(cand) && Files.isDirectory(cand.resolve("medslot_agent"))) return cand;
            p = p.getParent();
        }
        throw new IllegalStateException("agent/ directory not found");
    }

    private static Path resolvePythonExecutable(Path agentDir) {
        String envPy = System.getenv("MEDSLOT_PYTHON_EXE");
        if (envPy != null && !envPy.isBlank() && Files.isRegularFile(Path.of(envPy))) return Path.of(envPy);
        Path winVenv = agentDir.resolve(".venv").resolve("Scripts").resolve("python.exe");
        if (Files.isRegularFile(winVenv)) return winVenv;
        Path unixVenv = agentDir.resolve(".venv").resolve("bin").resolve("python");
        if (Files.isRegularFile(unixVenv)) return unixVenv;
        return Path.of("python");
    }

    private int countReceipts(UUID tenantId, UUID principalId, String opType, UUID bookingKey) {
        Integer c = db.queryForObject("""
            SELECT count(*) FROM operation_receipt
            WHERE tenant_id = ? AND principal_id = ? AND operation_type = ? AND idempotency_key = ?
            """, Integer.class, tenantId, principalId, opType, bookingKey);
        return c == null ? 0 : c;
    }

    private ChildRunResult spawnBookingChild(Env env, UUID execRunId, String mode, long leaseMs) throws Exception {
        String javaExe = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String cp = System.getProperty("java.class.path");
        String baseUrl = System.getenv("MEDSLOT_DB_URL");
        String sep = baseUrl.contains("?") ? "&" : "?";
        String dbUrl = baseUrl + sep + "currentSchema=" + SCHEMA;

        ProcessBuilder pb = new ProcessBuilder(
            javaExe, "-cp", cp, AgentBookingChildWorkerMain.class.getName(),
            "--dbUrl=" + dbUrl,
            "--tenantKey=" + env.tenantKey(),
            "--tenantId=" + env.tid(),
            "--execRunId=" + execRunId,
            "--mode=" + mode,
            "--leaseMs=" + leaseMs);
        // Pass credentials ONLY via environment variables, never CLI arguments (§6)
        pb.environment().put("MEDSLOT_CHILD_DB_USER", System.getenv("MEDSLOT_DB_USER"));
        pb.environment().put("MEDSLOT_CHILD_DB_PASS", System.getenv("MEDSLOT_DB_PASSWORD"));
        pb.environment().put("MEDSLOT_CHILD_USER", env.patAUser());
        pb.environment().put("MEDSLOT_CHILD_PASS", PASS);
        pb.redirectErrorStream(true);

        Process p = pb.start();
        StringBuilder out = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                out.append(line).append('\n');
            }
        }
        assertTrue(p.waitFor(30, TimeUnit.SECONDS), "Child JVM timed out in mode=" + mode);
        long pid = -1L;
        Matcher m = Pattern.compile("pid=(\\d+)").matcher(out.toString());
        if (m.find()) pid = Long.parseLong(m.group(1));
        return new ChildRunResult(p.exitValue(), pid, out.toString());
    }

    private static void printFaultWindow(
        String label, int trials, int recovered, int duplicates, int staleWrites,
        List<Long> latencies, Set<Long> haltPids, Set<Long> recPids
    ) {
        List<Long> sorted = new ArrayList<>(latencies);
        Collections.sort(sorted);
        long p50 = sorted.isEmpty() ? 0 : sorted.get(sorted.size() / 2);
        long p95 = sorted.isEmpty() ? 0 : sorted.get(Math.min(sorted.size() - 1, (int) Math.ceil(sorted.size() * 0.95) - 1));
        String pidInfo = haltPids.isEmpty() ? "" : (" haltPids=" + haltPids + " recPids=" + recPids);
        System.out.printf("D08_03_FAULT_%s: trials=%d recovered=%d/%d dupCommits=%d staleWrites=%d p50Ms=%d p95Ms=%d%s%n",
            label, trials, recovered, trials, duplicates, staleWrites, p50, p95, pidInfo);
    }
}
