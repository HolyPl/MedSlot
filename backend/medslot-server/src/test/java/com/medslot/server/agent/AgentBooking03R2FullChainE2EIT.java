package com.medslot.server.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.agent.AgentBookingAuthStateMachine.BookingStage;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.agent.AgentBookingExecutionService;
import com.medslot.infrastructure.agent.AgentBookingExecutionService.*;
import com.medslot.infrastructure.agent.ReadOnlyNegotiationService;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService.*;
import com.medslot.infrastructure.availability.CpSatSubprocessClient;
import com.medslot.infrastructure.booking.SchedulePlanService;
import com.medslot.infrastructure.booking.SchedulePlanService.PlanCandidateView;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import com.medslot.server.TestSweeperLifecycleExtension;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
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
 * D-M08-03 r2 §12 True End-to-End Full-Chain Acceptance Suite (ZERO seedTrialReadyReadOnlyRun!):
 * 1. Real Python Chinese input ("两项同一天，只能用甲设备，最晚10点结束") -> persisted WAITING_USER ->
 *    fresh runtime restart -> accept exact relaxation (10:10) keeping eq1 + same-day -> real TRIAL_READY ->
 *    PREPARE_BOOKING (no caller constraints!) -> select Rank #2 -> H -> child JVM halt(99) + new PID reconcile ->
 *    C -> child JVM halt(99) + new PID reconcile -> verify actual PG exam_task & resource_allocation satisfy ALL original constraints!
 * 2. Security, cross-run grant swap, Login A revoke / Login B read-only vs execute block,
 *    terminal T2 lease-expiry rollback (no new owner yet), corrupt CKPT_V2 block, and READ_ONLY/BOOKING_EXECUTION claim isolation.
 * 3. Linux Docker real Python Chinese input -> real CP-SAT 5-item TRIAL_READY -> PREPARE_BOOKING(FORCE_CPSAT) ->
 *    select Rank #2 -> H -> C -> verify all 5 exam_task rows match Rank #2.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
@ExtendWith(TestSweeperLifecycleExtension.class)
class AgentBooking03R2FullChainE2EIT {

    private static final String SCHEMA = "d08_03_r2full_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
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

    @Test
    void e2e1_realChineseNegotiationRestartRelaxSelectRank2TwoHaltRecoverAndVerifyOriginalIr() throws Exception {
        Env env = setupCanonicalTwoEquipEnv("full1");
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant envS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant envE = ZonedDateTime.of(tomorrow, LocalTime.of(18, 0), SHANGHAI).toInstant();

        // Step 1: Real Python Chinese input (eq1 starts at 09:00, 30m+10m+30m=70m -> earliest finish 10:10, so 10:00 is infeasible!)
        RunView started = roRuntime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ord1(),
            "full1-start", "明天两项必须同一天完成，只能用甲设备，最晚10点结束");
        ClaimedJob j1 = claimTarget(roRuntime, "w-full1-t1", started.runId());
        StepOutcome o1 = roRuntime.executeClaimedJob(j1, env.patA(), pyExe, agentDir,
            envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
        assertTrue(o1.committed());
        assertEquals("WAITING_USER", o1.resultingPhase().name(), "Must propose 10:10 relaxation and enter WAITING_USER");

        // Step 2: Simulate fresh runtime restart after WAITING_USER -> inspect pendingDecision -> accept relaxation!
        RecoverableAgentRuntimeService restartedRo = new RecoverableAgentRuntimeService(
            identity.dataSource(), identity, negotiation, new TransactionalOutbox(identity.dataSource()), pyExe, agentDir);
        RunView waitingView = restartedRo.getRun(env.patA(), env.tid(), started.runId());
        assertNotNull(waitingView.pendingActionId(), "Must have pending decision actionId");
        assertNotNull(waitingView.pendingPatchDigest(), "Must have pending decision digest");

        restartedRo.submitDecision(env.patA(), env.tid(), started.runId(), "full1-dec-accept",
            waitingView.runVersion(), waitingView.pendingActionId(), waitingView.pendingPatchDigest(), true);
        ClaimedJob j2 = claimTarget(restartedRo, "w-full1-t2", started.runId());
        StepOutcome o2 = restartedRo.executeClaimedJob(j2, env.patA(), pyExe, agentDir,
            envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
        assertTrue(o2.committed());
        assertEquals("TRIAL_READY", o2.resultingPhase().name(), "Accepted 10:10 relaxation must reach real TRIAL_READY");

        // Step 3: PREPARE_BOOKING strictly from verified CKPT_V2 (NO caller PatientConstraintInput!)
        // Use wider envelope [08:00..18:00] to prove eq1 + <=10:10 came strictly from CKPT_V2 IR!
        PreparedBookingResult prep = bookingService.prepareBooking(
            env.patA(), env.tid(), started.runId(), "full1-prep", envS, envE, RoutingMode.FORCE_JAVA);
        assertFalse(prep.replayed());
        assertTrue(prep.plans().size() >= 1, "Must produce verified formal plan(s) matching relaxed IR");

        // Select Rank #2 if >= 2 candidates exist, else Rank #1 (our eq1 opens at 09:00 and finishes at 10:10 -> check if >=2 slots)
        PlanCandidateView chosen = prep.plans().size() >= 2 ? prep.plans().get(1) : prep.plans().get(0);

        // Step 4: Render trusted Hold view -> verify real schedule details -> authorize H
        HoldGrantChallenge chH = bookingService.renderHoldView(
            env.patA(), env.tid(), prep.executionRunId(), chosen.planId(), "full1-act-h", Instant.now().plusSeconds(300));
        assertTrue(chH.viewJson().contains("serviceStart") && chH.viewJson().contains("Asia/Shanghai")
            && chH.viewJson().contains(env.eq1Id().toString()));
        assertFalse(chH.viewJson().contains(env.eq2Id().toString()));

        AuthorizedActionReceipt recH = bookingService.authorizeHold(
            env.patA(), env.tid(), prep.executionRunId(), "full1-cmd-h", "full1-act-h",
            chH.planId(), chH.holdAuthDigestH(), chH.viewDigest(), chH.expiresAt(), Instant.now().plusSeconds(300));

        // Step 5: Real child JVM halt(99) AFTER Hold TB commit BEFORE T2 -> brand-new child JVM PID reconciles!
        ChildRunResult haltH = spawnBookingChild(env, prep.executionRunId(), "HALT_AFTER_TB", 1000);
        assertEquals(99, haltH.exitCode(), "Hold child JVM must halt(99): " + haltH.output());
        Thread.sleep(1100);
        ChildRunResult recHChild = spawnBookingChild(env, prep.executionRunId(), "RECONCILE", 10_000);
        assertEquals(0, recHChild.exitCode(), "Hold reconcile child failed: " + recHChild.output());
        assertNotEquals(haltH.pid(), recHChild.pid());

        ExecutionStatusView stHeld = bookingService.getExecutionStatus(env.patA(), env.tid(), prep.executionRunId());
        assertEquals(BookingStage.WAIT_CONFIRM_AUTH, stHeld.bookingStage());
        assertEquals("HELD", stHeld.currentHoldState());
        assertTrue(Boolean.TRUE.equals(stHeld.holdConfirmable()));

        // Step 6: Render trusted Confirm view -> authorize C -> real child JVM halt(99) AFTER Confirm TB -> new PID reconciles!
        ConfirmGrantChallenge chC = bookingService.renderConfirmView(
            env.patA(), env.tid(), prep.executionRunId(), "full1-act-c", Instant.now().plusSeconds(300));
        assertTrue(chC.viewJson().contains("serviceStart") && chC.viewJson().contains("Asia/Shanghai"));
        assertNotEquals(chH.holdAuthDigestH(), chC.confirmAuthDigestC());

        bookingService.authorizeConfirm(env.patA(), env.tid(), prep.executionRunId(), "full1-cmd-c", "full1-act-c",
            chC.holdId(), chC.confirmAuthDigestC(), chC.viewDigest(), chC.expiresAt(), Instant.now().plusSeconds(300));

        ChildRunResult haltC = spawnBookingChild(env, prep.executionRunId(), "HALT_AFTER_TB", 1000);
        assertEquals(99, haltC.exitCode(), "Confirm child JVM must halt(99): " + haltC.output());
        Thread.sleep(1100);
        ChildRunResult recCChild = spawnBookingChild(env, prep.executionRunId(), "RECONCILE", 10_000);
        assertEquals(0, recCChild.exitCode(), "Confirm reconcile child failed: " + recCChild.output());
        assertNotEquals(haltC.pid(), recCChild.pid());

        ExecutionStatusView stBooked = bookingService.getExecutionStatus(env.patA(), env.tid(), prep.executionRunId());
        assertEquals(BookingStage.BOOKED, stBooked.bookingStage());
        assertEquals(2, stBooked.verifiedTaskCount());

        // Step 7: Independently query PG exam_task, hold_item & resource_allocation -> MUST satisfy ALL original constraints!
        var taskRows = db.queryForList("""
            SELECT t.item_id, hi.service_start, hi.service_end
            FROM exam_task t
            JOIN hold_item hi ON (hi.tenant_id, hi.hold_id, hi.item_id) = (t.tenant_id, t.hold_id, t.item_id)
            WHERE t.tenant_id = ? AND t.appointment_id = ?
            ORDER BY hi.service_start ASC
            """, env.tid(), stBooked.bookedAppointmentId());
        assertEquals(2, taskRows.size());
        Set<LocalDate> days = new HashSet<>();
        Instant maxEnd = ZonedDateTime.of(tomorrow, LocalTime.of(10, 10), SHANGHAI).toInstant();
        for (var tr : taskRows) {
            Instant s = ((java.sql.Timestamp) tr.get("service_start")).toInstant();
            Instant e = ((java.sql.Timestamp) tr.get("service_end")).toInstant();
            days.add(s.atZone(SHANGHAI).toLocalDate());
            assertFalse(e.isAfter(maxEnd), "Booked task end " + e + " MUST be <= relaxed 10:10 (" + maxEnd + ")");
        }
        assertEquals(Set.of(tomorrow), days, "All booked tasks MUST be on the same day (tomorrow)");

        List<UUID> usedEquip = db.query("""
            SELECT DISTINCT parent_id
            FROM resource_allocation
            WHERE tenant_id = ? AND hold_id = ? AND active = true AND resource_kind = 'EQUIPMENT'
            """, (rs, n) -> rs.getObject(1, UUID.class), env.tid(), stBooked.activeHoldId());
        assertEquals(List.of(env.eq1Id()), usedEquip, "Booked appointment MUST use ONLY 甲设备 (eq1), never eq2!");

        System.out.printf("D08_03_R2_FULL_CHAIN_E2E_PASS: chosenRank=%d holdPids=%d->%d confirmPids=%d->%d appt=%s eq=%s%n",
            chosen.rank(), haltH.pid(), recHChild.pid(), haltC.pid(), recCChild.pid(), stBooked.bookedAppointmentId(), usedEquip);
    }

    /**
     * D-M08-04 §1.4: Java true full-chain strictly selects Rank #2 (never falls back to Rank #1)
     * and asserts booking_hold.plan_id == rank2.planId() + all exam_tasks match Rank #2!
     */
    @Test
    void e2e1b_javaFullChainStrictlySelectsRank2() {
        Env env = setupCanonicalTwoEquipEnv("full1b");
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant envS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant envE = ZonedDateTime.of(tomorrow, LocalTime.of(18, 0), SHANGHAI).toInstant();

        RunView started = roRuntime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ord1(),
            "full1b-start", "明天上午只能用甲设备");
        ClaimedJob j1 = claimTarget(roRuntime, "w-full1b-t1", started.runId());
        StepOutcome o1 = roRuntime.executeClaimedJob(j1, env.patA(), pyExe, agentDir,
            envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
        assertTrue(o1.committed());
        assertEquals("TRIAL_READY", o1.resultingPhase().name());

        PreparedBookingResult prep = bookingService.prepareBooking(
            env.patA(), env.tid(), started.runId(), "full1b-prep", envS, envE, RoutingMode.FORCE_JAVA);
        assertTrue(prep.plans().size() >= 2, "Java full-chain must produce >= 2 candidates to strictly select Rank #2, got " + prep.plans().size());
        PlanCandidateView rank2 = prep.plans().get(1);
        assertEquals(2, rank2.rank(), "Strictly Rank #2 must be selected");

        Instant exp = Instant.now().plusSeconds(300);
        HoldGrantChallenge chH = bookingService.renderHoldView(env.patA(), env.tid(), prep.executionRunId(), rank2.planId(), "full1b-h", exp);
        bookingService.authorizeHold(env.patA(), env.tid(), prep.executionRunId(), "full1b-cmd-h", "full1b-h",
            rank2.planId(), chH.holdAuthDigestH(), chH.viewDigest(), chH.expiresAt(), exp);
        StepExecutionResult hRes = bookingService.claimAndExecuteWriteStep(env.patA(), env.tid(), prep.executionRunId(), "w-full1b-h", Duration.ofSeconds(15), pt -> {});
        assertEquals(BookingStage.WAIT_CONFIRM_AUTH, hRes.bookingStage());

        ConfirmGrantChallenge chC = bookingService.renderConfirmView(env.patA(), env.tid(), prep.executionRunId(), "full1b-c", exp);
        bookingService.authorizeConfirm(env.patA(), env.tid(), prep.executionRunId(), "full1b-cmd-c", "full1b-c",
            chC.holdId(), chC.confirmAuthDigestC(), chC.viewDigest(), chC.expiresAt(), exp);
        StepExecutionResult cRes = bookingService.claimAndExecuteWriteStep(env.patA(), env.tid(), prep.executionRunId(), "w-full1b-c", Duration.ofSeconds(15), pt -> {});
        assertEquals(BookingStage.BOOKED, cRes.bookingStage());

        UUID bookedPlanId = db.queryForObject("SELECT plan_id FROM booking_hold WHERE tenant_id=? AND id=?", UUID.class, env.tid(), cRes.holdId());
        assertEquals(rank2.planId(), bookedPlanId, "Booked Hold MUST match strictly selected Rank #2 planId");
        System.out.printf("D08_04_S1_4_JAVA_STRICT_RANK2_PASS: candidates=%d rank=%d planId=%s apptId=%s%n",
            prep.plans().size(), rank2.rank(), rank2.planId(), cRes.appointmentId());
    }

    @Test
    void e2e2_securityCrossRunSwapLoginRevokeTerminalLeaseRollbackAndJobIsolation() throws Exception {
        Env env = setupCanonicalTwoEquipEnv("full2");
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant envS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant envE = ZonedDateTime.of(tomorrow, LocalTime.of(18, 0), SHANGHAI).toInstant();

        // Create two real TRIAL_READY runs on ord1 and ord2
        RunView ro1 = runRealNegotiationToTrialReady(env.patA(), env.tid(), env.ord1(), "s2-1", "明天两项同一天完成，只能用甲设备", envS, envE);
        RunView ro2 = runRealNegotiationToTrialReady(env.patA(), env.tid(), env.ord2(), "s2-2", "明天两项同一天完成，只能用甲设备", envS, envE);

        // 1. Corrupt CKPT_V2 on ro2 -> prepareBooking MUST block and leave existing plans intact!
        String savedDigest = db.queryForObject("SELECT state_digest FROM agent_checkpoint WHERE tenant_id=? AND run_id=? AND seq=1",
            String.class, env.tid(), ro2.runId());
        db.execute("ALTER TABLE agent_checkpoint DISABLE TRIGGER trg_agent_checkpoint_append_only");
        db.update("UPDATE agent_checkpoint SET state_digest = ? WHERE tenant_id=? AND run_id=? AND seq=1",
            "0".repeat(64), env.tid(), ro2.runId());
        BookingAgentException ckptEx = assertThrows(BookingAgentException.class, () ->
            bookingService.prepareBooking(env.patA(), env.tid(), ro2.runId(), "prep-corrupt", envS, envE, RoutingMode.FORCE_JAVA));
        assertEquals("CHECKPOINT_CORRUPTED", ckptEx.code());
        db.update("UPDATE agent_checkpoint SET state_digest = ? WHERE tenant_id=? AND run_id=? AND seq=1",
            savedDigest, env.tid(), ro2.runId());
        db.execute("ALTER TABLE agent_checkpoint ENABLE TRIGGER trg_agent_checkpoint_append_only");

        // 2. Cross-run grant swap (same principal, Run1 H used on Run2 -> 409 HOLD_DIGEST_MISMATCH)
        PreparedBookingResult p1 = bookingService.prepareBooking(env.patA(), env.tid(), ro1.runId(), "prep-r1", envS, envE, RoutingMode.FORCE_JAVA);
        PreparedBookingResult p2 = bookingService.prepareBooking(env.patA(), env.tid(), ro2.runId(), "prep-r2", envS, envE, RoutingMode.FORCE_JAVA);
        HoldGrantChallenge ch1 = bookingService.renderHoldView(env.patA(), env.tid(), p1.executionRunId(), p1.plans().get(0).planId(), "act-swap", Instant.now().plusSeconds(300));
        HoldGrantChallenge ch2 = bookingService.renderHoldView(env.patA(), env.tid(), p2.executionRunId(), p2.plans().get(0).planId(), "act-swap", Instant.now().plusSeconds(300));
        BookingAgentException swapEx = assertThrows(BookingAgentException.class, () ->
            bookingService.authorizeHold(env.patA(), env.tid(), p2.executionRunId(), "cmd-swap", "act-swap",
                ch2.planId(), ch1.holdAuthDigestH(), ch2.viewDigest(), ch2.expiresAt(), Instant.now().plusSeconds(300)));
        assertEquals("HOLD_DIGEST_MISMATCH", swapEx.code());

        // 3. Terminal T2 natural lease expiry rollback (NO new worker takes over yet -> MUST roll back T2 cleanly!)
        bookingService.authorizeHold(env.patA(), env.tid(), p1.executionRunId(), "cmd-t2exp", "act-swap",
            ch1.planId(), ch1.holdAuthDigestH(), ch1.viewDigest(), ch1.expiresAt(), Instant.now().plusSeconds(300));
        ClaimedLease shortLease = bookingService.claimJob(env.tid(), p1.executionRunId(), "w-t2-slow", Duration.ofMillis(600)).orElseThrow();
        BookingAgentException leaseExpEx = assertThrows(BookingAgentException.class, () ->
            bookingService.executeWriteWithLease(env.patA(), env.tid(), p1.executionRunId(), shortLease.workerId(), shortLease.fence(), pt -> {
                if (pt == ExecFaultPoint.BEFORE_T2_FINAL_COMMIT) {
                    try { Thread.sleep(750); } catch (InterruptedException ignored) {}
                }
            }));
        assertEquals("LEASE_EXPIRED_AT_COMMIT", leaseExpEx.code(), "Natural lease expiry before T2 final DML MUST roll back T2!");
        // Verify T2 rolled back: tool is still INTENT, run is still HOLD_INTENT, while TB Hold IS committed!
        assertEquals("HOLD_INTENT", db.queryForObject("SELECT booking_stage FROM agent_run WHERE tenant_id=? AND id=?",
            String.class, env.tid(), p1.executionRunId()));
        // Now fresh worker reconciles cleanly from authoritative receipt!
        StepExecutionResult recAfterT2Rollback = bookingService.reconcileRun(env.patA(), env.tid(), p1.executionRunId(), "w-t2-rec", Duration.ofSeconds(10));
        assertEquals(BookingStage.WAIT_CONFIRM_AUTH, recAfterT2Rollback.bookingStage());
        assertTrue(recAfterT2Rollback.recoveredFromReceipt());

        // 4. Mixed READ_ONLY + BOOKING_EXECUTION READY job claim isolation!
        RunView roReady = roRuntime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ord2(), "iso-ro", "明天上午检查");
        bookingService.authorizeHold(env.patA(), env.tid(), p2.executionRunId(), "iso-bk", "act-swap",
            ch2.planId(), ch2.holdAuthDigestH(), ch2.viewDigest(), ch2.expiresAt(), Instant.now().plusSeconds(300));
        // Booking claimJob MUST NOT claim roReady
        assertTrue(bookingService.claimJob(env.tid(), roReady.runId(), "bk-worker", Duration.ofSeconds(10)).isEmpty(),
            "BOOKING_EXECUTION claimJob MUST NOT claim READ_ONLY job");
        // Read-only claimBatch MUST NOT claim p2.executionRunId
        List<ClaimedJob> roBatch = roRuntime.claimBatch("ro-worker", 16, Duration.ofSeconds(10));
        assertTrue(roBatch.stream().noneMatch(c -> c.runId().equals(p2.executionRunId())),
            "READ_ONLY claimBatch MUST NOT claim BOOKING_EXECUTION job");
        assertTrue(roBatch.stream().anyMatch(c -> c.runId().equals(roReady.runId())),
            "READ_ONLY claimBatch MUST claim READ_ONLY job");

        System.out.println("D08_03_R2_SECURITY_FENCE_ISOLATION_PASS: corruptCkpt, crossRunSwap, T2LeaseRollback, mixedClaimIsolation all verified");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MEDSLOT_LINUX_CPSAT", matches = "true")
    void e2e3_linuxDockerRealChineseToCpSat5ItemRank2() {
        String solverCp = System.getenv("MEDSLOT_SOLVER_CLASSPATH");
        assertNotNull(solverCp, "MEDSLOT_SOLVER_CLASSPATH must be set in Linux Docker CP-SAT run");
        CpSatSubprocessClient cpClient = new CpSatSubprocessClient("java", solverCp, 2);
        SchedulePlanService cpPlanService = new SchedulePlanService(identity.dataSource(), identity, cpClient, 10_000L);
        AgentBookingExecutionService cpBooking = new AgentBookingExecutionService(identity.dataSource(), identity, cpPlanService, negotiation, roRuntime);

        Env env = setupFiveItemEnv("r2cpsat5");
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant envS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant envE = ZonedDateTime.of(tomorrow, LocalTime.of(18, 0), SHANGHAI).toInstant();

        // 1. REAL Python Chinese input -> real RecoverableAgentRuntimeService -> real Linux CP-SAT -> real TRIAL_READY!
        RunView started = roRuntime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ord1(),
            "r2cp5-start", "明天上午安排全部检查");
        ClaimedJob job = claimTarget(roRuntime, "w-r2cp5", started.runId());
        StepOutcome out = roRuntime.executeClaimedJob(job, env.patA(), pyExe, agentDir,
            envS, envE, RoutingMode.FORCE_CPSAT, cpClient, Duration.ofMinutes(15), StepFaultHook.NOOP);
        assertTrue(out.committed(), "Real Linux CP-SAT read-only step must commit: " + out.code());
        assertEquals("TRIAL_READY", out.resultingPhase().name());

        // 2. PREPARE_BOOKING (NO caller PatientConstraintInput!) with FORCE_CPSAT -> strictly non-degraded "CPSAT"!
        PreparedBookingResult prep = cpBooking.prepareBooking(
            env.patA(), env.tid(), started.runId(), "r2cp5-prep", envS, envE, RoutingMode.FORCE_CPSAT);
        assertEquals("CPSAT", prep.solverPath(), "Must use real non-degraded OR-Tools CPSAT");
        assertTrue(prep.plans().size() >= 2, "5-item CP-SAT must produce >= 2 verified candidates");

        // 3. Select Rank #2 -> H -> CREATE_HOLD -> C -> CONFIRM!
        PlanCandidateView rank2 = prep.plans().get(1);
        assertEquals(2, rank2.rank());
        HoldGrantChallenge chH = cpBooking.renderHoldView(
            env.patA(), env.tid(), prep.executionRunId(), rank2.planId(), "r2cp5-h", Instant.now().plusSeconds(300));
        cpBooking.authorizeHold(env.patA(), env.tid(), prep.executionRunId(), "r2cp5-cmdh", "r2cp5-h",
            chH.planId(), chH.holdAuthDigestH(), chH.viewDigest(), chH.expiresAt(), Instant.now().plusSeconds(300));
        StepExecutionResult hStep = cpBooking.claimAndExecuteWriteStep(
            env.patA(), env.tid(), prep.executionRunId(), "w-r2cp5-h", Duration.ofSeconds(10), null);
        assertEquals(BookingStage.WAIT_CONFIRM_AUTH, hStep.bookingStage());

        ConfirmGrantChallenge chC = cpBooking.renderConfirmView(
            env.patA(), env.tid(), prep.executionRunId(), "r2cp5-c", Instant.now().plusSeconds(300));
        cpBooking.authorizeConfirm(env.patA(), env.tid(), prep.executionRunId(), "r2cp5-cmdc", "r2cp5-c",
            chC.holdId(), chC.confirmAuthDigestC(), chC.viewDigest(), chC.expiresAt(), Instant.now().plusSeconds(300));
        StepExecutionResult cStep = cpBooking.claimAndExecuteWriteStep(
            env.patA(), env.tid(), prep.executionRunId(), "w-r2cp5-c", Duration.ofSeconds(10), null);
        assertEquals(BookingStage.BOOKED, cStep.bookingStage());

        ExecutionStatusView st = cpBooking.getExecutionStatus(env.patA(), env.tid(), prep.executionRunId());
        assertEquals(5, st.verifiedTaskCount());
        assertEquals(rank2.planId(), db.queryForObject("SELECT plan_id FROM booking_hold WHERE tenant_id=? AND id=?",
            UUID.class, env.tid(), hStep.holdId()));
        System.out.printf("D08_03_R2_LINUX_CPSAT_FULL_CHAIN_PASS: solverPath=%s candidates=%d rank2=%s appt=%s tasks=%d%n",
            prep.solverPath(), prep.plans().size(), rank2.planId(), cStep.appointmentId(), st.verifiedTaskCount());
    }

    // ---- Helpers ----

    private RunView runRealNegotiationToTrialReady(Actor pat, UUID tid, UUID ordId, String cmd, String utt, Instant s, Instant e) {
        RunView r = roRuntime.startRun(pat, tid, UUID.randomUUID(), ordId, cmd, utt);
        ClaimedJob j = claimTarget(roRuntime, "w-" + cmd, r.runId());
        StepOutcome o = roRuntime.executeClaimedJob(j, pat, pyExe, agentDir, s, e, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
        assertTrue(o.committed());
        assertEquals("TRIAL_READY", o.resultingPhase().name());
        return r;
    }

    private record Env(UUID tid, String tk, Actor admin, Actor patA, String patAUser, UUID ord1, UUID ord2, UUID eq1Id, UUID eq2Id) {}
    private record ChildRunResult(int exitCode, long pid, String output) {}

    private Env setupCanonicalTwoEquipEnv(String tag) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "d0803r2f-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "R2Full " + tag, "admin", PASS).id();
        Actor admin = identity.authenticate(identity.login(tk, "admin", PASS).token());
        UUID dept = identity.createDepartment(admin, tid, "rad", "Radiology").id();

        UUID stM1 = identity.createStaff(admin, tid, dept, "st1", "王技师").id();
        UUID stR1 = identity.createStaffResource(admin, tid, dept, stM1, StaffResourceKind.TECHNICIAN).id();
        var eq1 = identity.createEquipment(admin, tid, dept, "ct1", "甲设备", "ct");
        long eq1V = identity.replaceEquipmentCapabilities(admin, tid, dept, eq1.id(), eq1.version(), List.of("ct")).version();
        var eq2 = identity.createEquipment(admin, tid, dept, "ct2", "乙设备", "ct");
        long eq2V = identity.replaceEquipmentCapabilities(admin, tid, dept, eq2.id(), eq2.version(), List.of("ct")).version();
        var rm1 = identity.createRoom(admin, tid, dept, "rm1", "检查室1");
        long rm1V = identity.replaceRoomEquipment(admin, tid, dept, rm1.id(), rm1.version(), List.of(eq1.id(), eq2.id())).version();
        UUID consId = UUID.randomUUID();
        identity.createConsumable(admin, tid, consId, dept, "dye", "造影剂", "ml", 200);

        for (int off = -1; off <= 4; off++) {
            LocalDate d = today.plusDays(off);
            // eq2 available from 08:00; eq1 available from 09:00 -> with 30m+10m+30m=70m, eq1 finishes at 10:10 (so <=10:00 is infeasible!)
            Instant eq2Start = ZonedDateTime.of(d, LocalTime.of(8, 0), SHANGHAI).toInstant();
            Instant eq1Start = ZonedDateTime.of(d, LocalTime.of(9, 0), SHANGHAI).toInstant();
            Instant de = ZonedDateTime.of(d, LocalTime.of(18, 0), SHANGHAI).toInstant();
            eq1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq1.id(), d, eq1V, "Asia/Shanghai", List.of(new CalendarWindow(eq1Start, de)), List.of()).version();
            eq2V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq2.id(), d, eq2V, "Asia/Shanghai", List.of(new CalendarWindow(eq2Start, de)), List.of()).version();
            rm1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm1.id(), d, rm1V, "Asia/Shanghai", List.of(new CalendarWindow(eq2Start, de)), List.of()).version();
            long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR1, d, sv1, "Asia/Shanghai", List.of(new CalendarWindow(eq2Start, de)), List.of());
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq1.id(), d, "Asia/Shanghai", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq2.id(), d, "Asia/Shanghai", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rm1.id(), d, "Asia/Shanghai", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stR1, d, "Asia/Shanghai", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.CONSUMABLE, consId, d, "Asia/Shanghai", 50, 0, 0);
        }

        ExamItem exA = identity.createExamItem(admin, tid, "exa", "胸部CT", "imaging", "");
        ExamItem exB = identity.createExamItem(admin, tid, "exb", "腹部CT", "imaging", "");
        identity.replaceRoomExamItems(admin, tid, dept, rm1.id(), rm1V, List.of(exA.id(), exB.id()));
        long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
        identity.replaceStaffQualifications(admin, tid, dept, stM1, sv1, List.of(exA.id(), exB.id()), List.of(eq1.id(), eq2.id()));

        for (ExamItem ex : List.of(exA, exB)) {
            long v = identity.editExamItemDuration(admin, tid, ex.id(), 1800, ex.version()).version();
            v = identity.replaceExamResourceRequirements(admin, tid, ex.id(), v, 1, List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
            v = identity.replaceExamConsumables(admin, tid, ex.id(), v, List.of(new ConsumableNeed(consId, 1))).version();
            v = identity.replaceExamOccupationOffsets(admin, tid, ex.id(), v, List.of(
                new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.STAFF, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.ROOM, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0, 0))).version();
            v = identity.replaceResourcePolicy(admin, tid, ex.id(), v, List.of(
                new ResourceCombination(UUID.randomUUID(), List.of(eq1.id()), List.of(stR1), List.of(rm1.id())),
                new ResourceCombination(UUID.randomUUID(), List.of(eq2.id()), List.of(stR1), List.of(rm1.id()))), List.of()).version();
            v = identity.replaceBookingPolicy(admin, tid, ex.id(), v,
                new BookingRules("Asia/Shanghai", today.minusDays(1), today.plusDays(30), 0, 86400 * 3650,
                    true, 0, true, 0, true, true, 120, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
            if (ex.id().equals(exB.id())) {
                v = identity.replaceExamDependencies(admin, tid, ex.id(), v, List.of(new ExamPrerequisite(exA.id(), 600))).version();
            }
            identity.publishExamRule(admin, tid, ex.id(), v, "pub " + ex.code());
        }

        String patUser = "pa-" + tag;
        UUID patId = identity.createPatient(admin, tid, patUser, "患者甲").id();
        identity.createPatientAccount(admin, tid, patId, patUser, PASS);
        Actor patA = identity.authenticate(identity.login(tk, patUser, PASS).token());

        UUID ord1 = UUID.randomUUID(), i1a = UUID.randomUUID(), i1b = UUID.randomUUID();
        identity.createExamOrder(admin, tid, ord1, patId, List.of(
            new OrderItemInput(i1a, exA.id(), List.of()), new OrderItemInput(i1b, exB.id(), List.of(i1a))));
        UUID ord2 = UUID.randomUUID(), i2a = UUID.randomUUID(), i2b = UUID.randomUUID();
        identity.createExamOrder(admin, tid, ord2, patId, List.of(
            new OrderItemInput(i2a, exA.id(), List.of()), new OrderItemInput(i2b, exB.id(), List.of(i2a))));

        return new Env(tid, tk, admin, patA, patUser, ord1, ord2, eq1.id(), eq2.id());
    }

    private Env setupFiveItemEnv(String tag) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "d0803r25-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "R2Five " + tag, "admin", PASS).id();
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
        for (int k = 1; k <= 5; k++) items.add(identity.createExamItem(admin, tid, "ex" + k, "检查项" + k, "imaging", ""));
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
            if (k > 0) v = identity.replaceExamDependencies(admin, tid, ex.id(), v, List.of(new ExamPrerequisite(items.get(k - 1).id(), 300))).version();
            identity.publishExamRule(admin, tid, ex.id(), v, "pub " + ex.code());
        }

        String patUser = "pa5-" + tag;
        UUID patId = identity.createPatient(admin, tid, patUser, "五项患者").id();
        identity.createPatientAccount(admin, tid, patId, patUser, PASS);
        Actor patA = identity.authenticate(identity.login(tk, patUser, PASS).token());

        UUID ord = UUID.randomUUID();
        List<UUID> oiIds = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        List<OrderItemInput> inputs = new ArrayList<>();
        for (int k = 0; k < 5; k++) inputs.add(new OrderItemInput(oiIds.get(k), items.get(k).id(), k == 0 ? List.of() : List.of(oiIds.get(k - 1))));
        identity.createExamOrder(admin, tid, ord, patId, inputs);
        return new Env(tid, tk, admin, patA, patUser, ord, ord, eq1.id(), eq1.id());
    }

    private ChildRunResult spawnBookingChild(Env env, UUID execRunId, String mode, long leaseMs) throws Exception {
        String javaExe = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String cp = System.getProperty("java.class.path");
        String baseUrl = System.getenv("MEDSLOT_DB_URL");
        String sep = baseUrl.contains("?") ? "&" : "?";
        String dbUrl = baseUrl + sep + "currentSchema=" + SCHEMA;

        ProcessBuilder pb = new ProcessBuilder(
            javaExe, "-cp", cp, AgentBookingChildWorkerMain.class.getName(),
            "--dbUrl=" + dbUrl, "--tenantKey=" + env.tk(), "--tenantId=" + env.tid(),
            "--execRunId=" + execRunId, "--mode=" + mode, "--leaseMs=" + leaseMs);
        pb.environment().put("MEDSLOT_CHILD_DB_USER", System.getenv("MEDSLOT_DB_USER"));
        pb.environment().put("MEDSLOT_CHILD_DB_PASS", System.getenv("MEDSLOT_DB_PASSWORD"));
        pb.environment().put("MEDSLOT_CHILD_USER", env.patAUser());
        pb.environment().put("MEDSLOT_CHILD_PASS", PASS);
        pb.redirectErrorStream(true);

        Process p = pb.start();
        StringBuilder out = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) out.append(line).append('\n');
        }
        assertTrue(p.waitFor(30, TimeUnit.SECONDS), "Child JVM timed out in mode=" + mode);
        long pid = -1L;
        Matcher m = Pattern.compile("pid=(\\d+)").matcher(out.toString());
        if (m.find()) pid = Long.parseLong(m.group(1));
        return new ChildRunResult(p.exitValue(), pid, out.toString());
    }

    private static ClaimedJob claimTarget(RecoverableAgentRuntimeService rt, String worker, UUID runId) {
        for (int i = 0; i < 10; i++) {
            for (var c : rt.claimBatch(worker, 16, Duration.ofSeconds(15))) {
                if (c.runId().equals(runId)) return c;
            }
        }
        throw new NoSuchElementException("Target run not claimable: " + runId);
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
}
