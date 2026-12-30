package com.medslot.server.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.agent.AgentChangeAuthStateMachine.ChangeAction;
import com.medslot.domain.agent.AgentChangeAuthStateMachine.ChangeIntent;
import com.medslot.domain.agent.AgentChangeAuthStateMachine.ChangeStage;
import com.medslot.domain.scheduling.TieredOrderScheduler.CpSatDelegate;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.agent.AgentBookingExecutionService;
import com.medslot.infrastructure.agent.AgentChangeExecutionService;
import com.medslot.infrastructure.agent.AgentChangeExecutionService.*;
import com.medslot.infrastructure.agent.ReadOnlyNegotiationService;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService;
import com.medslot.infrastructure.availability.OrderCandidateFacade.PatientConstraintInput;
import com.medslot.infrastructure.booking.AppointmentChangeService;
import com.medslot.infrastructure.booking.AppointmentChangeService.*;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.HoldCommand;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.HoldException;
import com.medslot.infrastructure.booking.InternalAppointmentConfirmService.ConfirmCommand;
import com.medslot.infrastructure.booking.SchedulePlanService;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import com.medslot.infrastructure.availability.CpSatSubprocessClient;
import com.medslot.server.TestSweeperLifecycleExtension;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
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
 * D-M08-04 r1 §6 Full E2E, Security, 8×10 Fault Windows (incl. 20 real child-JVM halt(99) + new PID reconcile),
 * Concurrency Races, DB Conservation Audit, and Linux Docker 5-Item CP-SAT Reschedule Rank #2.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
@ExtendWith(TestSweeperLifecycleExtension.class)
class AgentChange04E2EIT {

    private static final String SCHEMA = "d08_04_e2e_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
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
    private SchedulePlanService planService;
    private AppointmentChangeService changeService;
    private AgentChangeExecutionService agentChange;
    private AgentBookingExecutionService bookingService;
    private RecoverableAgentRuntimeService roRuntime;

    @BeforeEach
    void setUp() {
        db = new JdbcTemplate(identity.dataSource());
        planService = new SchedulePlanService(identity.dataSource(), identity, null);
        changeService = new AppointmentChangeService(identity.dataSource(), identity, null, 30_000L);
        agentChange = new AgentChangeExecutionService(identity.dataSource(), identity, changeService);
        bookingService = new AgentBookingExecutionService(identity.dataSource(), identity, planService);
        roRuntime = new RecoverableAgentRuntimeService(identity.dataSource(), identity,
            new ReadOnlyNegotiationService(identity), new TransactionalOutbox(identity.dataSource()), null, null);
    }

    @AfterAll
    static void cleanupSchema() {
        try {
            new JdbcTemplate(DatabaseMigrations.environmentDataSource())
                .execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    // =========================================================================
    // E2E-1: Ordinary non-Agent A(COMPLETED)->B->C reschedule Rank #2, partial cancel clarify, STOP_RUN, CANCEL + Conservation Audit
    // =========================================================================

    @Test
    void e2e1_ordinaryAppointmentRescheduleRank2_partialCancelClarify_stopRun_andCancelWithConservationAudit() {
        Env env = setupThreeItemEnv("e2e1");
        BookedAppt appt = bookOrdinaryThreeItemAppt(env, "ord1");

        // Mark Task A as COMPLETED with real checked_in_at (medical fact MUST NEVER be mutated!)
        UUID taskA = appt.taskIds().get(0);
        UUID taskB = appt.taskIds().get(1);
        UUID taskC = appt.taskIds().get(2);
        db.update("""
            UPDATE exam_task
            SET status = 'COMPLETED', checked_in_at = clock_timestamp() - interval '20 minutes',
                started_at = clock_timestamp() - interval '15 minutes',
                ended_at = clock_timestamp() - interval '5 minutes',
                patient_protected_until = clock_timestamp(),
                started_by = ?, completed_by = ?
            WHERE tenant_id = ? AND id = ?
            """, env.admin().id(), env.admin().id(), env.tid(), taskA);
        Instant origAStart = db.queryForObject("""
            SELECT hi.service_start FROM exam_task et
            JOIN hold_item hi ON hi.tenant_id = et.tenant_id AND hi.hold_id = et.hold_id AND hi.item_id = et.item_id
            WHERE et.tenant_id = ? AND et.id = ?
            """, OffsetDateTime.class, env.tid(), taskA).toInstant();
        long stockBefore = db.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, env.tid(), env.consId());

        // 1. Natural language Chinese RESCHEDULE for B & C to afternoon using 甲设备 (eq1), strictly selecting Rank #2!
        LocalDate targetDay = LocalDate.now(SHANGHAI).plusDays(1);
        Instant winS = ZonedDateTime.of(targetDay, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant winE = ZonedDateTime.of(targetDay, LocalTime.of(18, 0), SHANGHAI).toInstant();

        PreparedChangeResult prep = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
            "e2e1-resched-prep", "把后面两项改到下午，只能用甲设备",
            List.of(taskB, taskC), winS, winE, null, RoutingMode.FORCE_JAVA);
        assertEquals(ChangeIntent.RESCHEDULE, prep.intent());
        assertEquals(ChangeAction.RESCHEDULE, prep.action());
        assertEquals(ChangeStage.PREVIEW_READY, prep.stage());
        assertTrue(prep.plans().size() >= 2, "Must generate >= 2 afternoon reschedule candidates to select Rank #2, got " + prep.plans().size());
        ChangePlanCandidateView rank2 = prep.plans().get(1);
        assertEquals(2, rank2.rank(), "Strictly Rank #2 must be selected");

        Instant authExp = Instant.now().plusSeconds(300);
        ChangeGrantChallenge ch = agentChange.renderChangeChallenge(
            env.patA(), env.tid(), prep.executionRunId(), rank2.planId(), "e2e1-act-r2", authExp);
        assertTrue(ch.viewJson().contains("Asia/Shanghai") && ch.viewJson().contains(rank2.planId().toString()));
        AuthorizedChangeReceipt auth = agentChange.authorizeChange(
            env.patA(), env.tid(), prep.executionRunId(), "e2e1-cmd-r2", "e2e1-act-r2",
            rank2.planId(), ch.grantDigestG(), ch.viewDigestV(), ch.expiresAt(), authExp);
        assertFalse(auth.replayed());

        ChangeStepResult step = agentChange.claimAndExecuteChangeStep(
            env.patA(), env.tid(), prep.executionRunId(), "w-e2e1-r2", Duration.ofSeconds(15), p -> {});
        assertEquals(ChangeStage.CHANGE_APPLIED, step.stage());
        assertEquals(2L, step.resultVersion());
        assertEquals("RESCHEDULE_APPLIED", step.outcomeCode());

        // Verify A untouched, B & C moved to afternoon >= 13:00 on eq1, stock balance conserved!
        assertEquals("COMPLETED", db.queryForObject("SELECT status FROM exam_task WHERE tenant_id=? AND id=?", String.class, env.tid(), taskA));
        Instant curAStart = db.queryForObject("""
            SELECT hi.service_start FROM exam_task et
            JOIN hold_item hi ON hi.tenant_id = et.tenant_id AND hi.hold_id = et.hold_id AND hi.item_id = et.item_id
            WHERE et.tenant_id = ? AND et.id = ?
            """, OffsetDateTime.class, env.tid(), taskA).toInstant();
        assertEquals(origAStart, curAStart);
        Instant afternoonCut = ZonedDateTime.of(targetDay, LocalTime.of(13, 0), SHANGHAI).toInstant();
        for (UUID tidTask : List.of(taskB, taskC)) {
            Instant st = db.queryForObject("""
                SELECT hi.service_start FROM exam_task et
                JOIN hold_item hi ON hi.tenant_id = et.tenant_id AND hi.hold_id = et.hold_id AND hi.item_id = et.item_id
                WHERE et.tenant_id = ? AND et.id = ?
                """, OffsetDateTime.class, env.tid(), tidTask).toInstant();
            assertFalse(st.isBefore(afternoonCut), "Rescheduled task must be in afternoon >= 13:00, got " + st);
        }
        long stockAfterResched = db.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, env.tid(), env.consId());
        assertEquals(stockBefore, stockAfterResched, "Reschedule with same consumables must conserve stock_balance.reserved");
        assertEquals("AGENT", db.queryForObject("SELECT purpose FROM appointment_change WHERE tenant_id=? AND id=?", String.class, env.tid(), rank2.planId()));

        // 2. Partial cancel subset (only taskB while both B & C are cancellable) -> MUST enter NEEDS_CLARIFICATION (never silently expand!)
        int chgCntBefore = db.queryForObject("SELECT COUNT(*) FROM appointment_change WHERE tenant_id=? AND appointment_id=?", Integer.class, env.tid(), appt.appointmentId());
        PreparedChangeResult partialClar = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
            "e2e1-partial-cancel", "只取消这一项检查", List.of(taskB), winS, winE, null, RoutingMode.FORCE_JAVA);
        assertEquals(ChangeStage.NEEDS_CLARIFICATION, partialClar.stage());
        assertEquals("PARTIAL_CANCEL_REQUIRES_CLARIFICATION", partialClar.clarificationMessage());
        assertEquals(chgCntBefore, db.queryForObject("SELECT COUNT(*) FROM appointment_change WHERE tenant_id=? AND appointment_id=?", Integer.class, env.tid(), appt.appointmentId()));

        // 3. STOP_RUN on a previewed cancel run -> NEVER mutates formal appointment!
        PreparedChangeResult cancelPrepStop = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
            "e2e1-cancel-stop-prep", "取消剩余全部检查", List.of(), winS, winE, null, RoutingMode.FORCE_JAVA);
        StopChangeRunResult stopRes = agentChange.stopChangeRun(env.patA(), env.tid(), cancelPrepStop.executionRunId(), "e2e1-stop-cmd");
        assertTrue(stopRes.stopped());
        assertEquals(ChangeStage.STOPPED, stopRes.stage());
        assertEquals(2L, db.queryForObject("SELECT version FROM appointment WHERE tenant_id=? AND id=?", Long.class, env.tid(), appt.appointmentId()));
        assertEquals("SCHEDULED", db.queryForObject("SELECT status FROM exam_task WHERE tenant_id=? AND id=?", String.class, env.tid(), taskB));

        // 4. Full remaining CANCEL -> cancels B & C, protects A (COMPLETED), releases stock & emits outbox!
        PreparedChangeResult cancelPrep = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
            "e2e1-cancel-prep", "取消剩余全部检查", List.of(), winS, winE, null, RoutingMode.FORCE_JAVA);
        ChangePlanCandidateView cancelPlan = cancelPrep.plans().getFirst();
        ChangeGrantChallenge cCh = agentChange.renderChangeChallenge(
            env.patA(), env.tid(), cancelPrep.executionRunId(), cancelPlan.planId(), "e2e1-act-c", authExp);
        agentChange.authorizeChange(env.patA(), env.tid(), cancelPrep.executionRunId(), "e2e1-cmd-c", "e2e1-act-c",
            cancelPlan.planId(), cCh.grantDigestG(), cCh.viewDigestV(), cCh.expiresAt(), authExp);
        ChangeStepResult cStep = agentChange.claimAndExecuteChangeStep(
            env.patA(), env.tid(), cancelPrep.executionRunId(), "w-e2e1-c", Duration.ofSeconds(15), p -> {});
        assertEquals(ChangeStage.CHANGE_APPLIED, cStep.stage());
        assertEquals(3L, cStep.resultVersion());
        assertEquals("COMPLETED", db.queryForObject("SELECT status FROM exam_task WHERE tenant_id=? AND id=?", String.class, env.tid(), taskA));
        assertEquals("CANCELLED", db.queryForObject("SELECT status FROM exam_task WHERE tenant_id=? AND id=?", String.class, env.tid(), taskB));
        assertEquals("CANCELLED", db.queryForObject("SELECT status FROM exam_task WHERE tenant_id=? AND id=?", String.class, env.tid(), taskC));
        long stockAfterCancel = db.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, env.tid(), env.consId());
        assertEquals(stockBefore - 2, stockAfterCancel, "Cancelling B & C must release exactly 2 units of stock_balance.reserved");
        assertEquals(0, db.queryForObject("""
            SELECT COUNT(*) FROM booking_span_guard g
            JOIN resource_allocation ra ON (ra.tenant_id, ra.hold_id, ra.item_id, ra.unit_id) = (g.tenant_id, g.hold_id, g.item_id, g.unit_id)
            WHERE g.tenant_id = ? AND g.hold_id = ? AND ra.active = false
            """, Integer.class, env.tid(), appt.holdId()));
        System.out.printf("D08_04_E2E1_PASS: rank2=%s ver=1->2->3 stock=%d->%d->%d%n",
            rank2.planId(), stockBefore, stockAfterResched, stockAfterCancel);
    }

    // =========================================================================
    // E2E-2: Security (Purpose Isolation, Login A Revoke, Cross-Tenant, Persistent 3-Ticket Exhaustion, Job Isolation)
    // =========================================================================

    @Test
    void e2e2_securityPurposeIsolationLoginRevokeAttemptTicketsAndJobIsolation() {
        Env env = setupThreeItemEnv("e2e2");
        BookedAppt appt = bookOrdinaryThreeItemAppt(env, "sec1");
        LocalDate targetDay = LocalDate.now(SHANGHAI).plusDays(1);
        Instant winS = ZonedDateTime.of(targetDay, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant winE = ZonedDateTime.of(targetDay, LocalTime.of(18, 0), SHANGHAI).toInstant();

        // 1. Purpose isolation: ordinary AppointmentChangeService.cancel MUST reject AGENT change plan!
        PreparedChangeResult prep = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
            "sec-prep-1", "取消预约", List.of(), winS, winE, null, RoutingMode.FORCE_JAVA);
        ChangePlanCandidateView agentPlan = prep.plans().getFirst();
        assertThrows(HoldException.class, () -> changeService.cancel(
            env.patA(), env.tid(), appt.appointmentId(),
            new ChangeCommitCommand(agentPlan.planId(), agentPlan.planDigest(), 1L, UUID.randomUUID())));

        // Ordinary BOOKING plan MUST be rejected by AgentChangeExecutionService!
        var bookGen = changeService.generateChangePlans(env.patA(), env.tid(), appt.appointmentId(),
            new ChangePlanRequest("CANCEL", 1L, "ordinary", List.of(), winS, winE, null), RoutingMode.FORCE_JAVA);
        UUID bookingPlanId = bookGen.plans().getFirst().planId();
        ChangeAgentException purpEx = assertThrows(ChangeAgentException.class, () ->
            agentChange.renderChangeChallenge(env.patA(), env.tid(), prep.executionRunId(), bookingPlanId, "act-bad", Instant.now().plusSeconds(300)));
        assertEquals("CHANGE_PURPOSE_ISOLATION_VIOLATION", purpEx.code());

        // 2. Job isolation: READ_ONLY and BOOKING_EXECUTION claimers MUST NOT steal READY CHANGE_EXECUTION job!
        Instant exp = Instant.now().plusSeconds(300);
        String tokA = identity.login(env.tk(), env.patUser(), PASS).token();
        Actor loginA = identity.authenticate(tokA);
        ChangeGrantChallenge ch = agentChange.renderChangeChallenge(loginA, env.tid(), prep.executionRunId(), agentPlan.planId(), "sec-act-1", exp);
        agentChange.authorizeChange(loginA, env.tid(), prep.executionRunId(), "sec-cmd-1", "sec-act-1",
            agentPlan.planId(), ch.grantDigestG(), ch.viewDigestV(), ch.expiresAt(), exp);

        assertTrue(roRuntime.claimBatch("ro-steal", 16, Duration.ofSeconds(10)).stream()
            .noneMatch(c -> c.runId().equals(prep.executionRunId())), "READ_ONLY must never claim CHANGE_EXECUTION");
        assertTrue(bookingService.claimJob(env.tid(), prep.executionRunId(), "bk-steal", Duration.ofSeconds(10)).isEmpty(),
            "BOOKING_EXECUTION must never claim CHANGE_EXECUTION");

        // 3. Login A logout -> Login B cannot execute Login A's grant!
        identity.logout(tokA);
        Actor loginB = identity.authenticate(identity.login(env.tk(), env.patUser(), PASS).token());
        ClaimedChangeLease leaseB = agentChange.claimChangeJob(env.tid(), prep.executionRunId(), "w-sec-b", Duration.ofSeconds(15)).orElseThrow();
        ChangeAgentException authEx = assertThrows(ChangeAgentException.class, () ->
            agentChange.executeChangeWithLease(loginB, env.tid(), prep.executionRunId(), leaseB.workerId(), leaseB.fence(), p -> {}));
        assertEquals(403, authEx.httpStatus());
        assertEquals("AUTH_SESSION_REVOKED_OR_EXPIRED", authEx.code());

        // 4. Persistent agent_attempt_ticket: 3 consecutive BEFORE_TB_COMMIT rollbacks -> 3 tickets -> 4th blocked!
        BookedAppt appt2 = bookOrdinaryThreeItemAppt(env, "sec2");
        PreparedChangeResult prep2 = agentChange.startAndPreviewChange(
            loginB, env.tid(), UUID.randomUUID(), appt2.appointmentId(),
            "sec-prep-2", "取消预约", List.of(), winS, winE, null, RoutingMode.FORCE_JAVA);
        ChangePlanCandidateView p2 = prep2.plans().getFirst();
        ChangeGrantChallenge ch2 = agentChange.renderChangeChallenge(loginB, env.tid(), prep2.executionRunId(), p2.planId(), "sec-act-2", exp);
        agentChange.authorizeChange(loginB, env.tid(), prep2.executionRunId(), "sec-cmd-2", "sec-act-2",
            p2.planId(), ch2.grantDigestG(), ch2.viewDigestV(), ch2.expiresAt(), exp);

        for (int i = 1; i <= 3; i++) {
            ClaimedChangeLease l = agentChange.claimChangeJob(env.tid(), prep2.executionRunId(), "w-tkt-" + i, Duration.ofSeconds(15)).orElseThrow();
            assertThrows(RuntimeException.class, () ->
                agentChange.executeChangeWithLease(loginB, env.tid(), prep2.executionRunId(), l.workerId(), l.fence(), pt -> {
                    if (pt == ChangeExecFaultPoint.BEFORE_TB_COMMIT) throw new RuntimeException("SIM_TB_RB_" + l.fence());
                }));
            db.update("UPDATE agent_run_job SET lease_until = clock_timestamp() - interval '1 second' WHERE tenant_id=? AND run_id=?",
                env.tid(), prep2.executionRunId());
        }
        int ticketCount = db.queryForObject(
            "SELECT COUNT(*) FROM agent_attempt_ticket WHERE tenant_id=? AND run_id=? AND action_id='sec-act-2'",
            Integer.class, env.tid(), prep2.executionRunId());
        assertEquals(3, ticketCount, "Must have 3 append-only persistent attempt tickets in PG");
        ClaimedChangeLease l4 = agentChange.claimChangeJob(env.tid(), prep2.executionRunId(), "w-tkt-4", Duration.ofSeconds(15)).orElseThrow();
        ChangeAgentException ex4 = assertThrows(ChangeAgentException.class, () ->
            agentChange.executeChangeWithLease(loginB, env.tid(), prep2.executionRunId(), l4.workerId(), l4.fence(), p -> {}));
        assertEquals(409, ex4.httpStatus());
        assertEquals("RETRY_BUDGET_EXHAUSTED", ex4.code());
        System.out.println("D08_04_E2E2_SECURITY_AND_TICKETS_PASS: purposeIsolation=OK loginRevoke=403 tickets=3 4th=RETRY_BUDGET_EXHAUSTED");
    }

    // =========================================================================
    // E2E-3: 10×10 Fault Windows (CANCEL 5×10 + RESCHEDULE 5×10, incl. 20 REAL Child JVM halt(99) + AFTER_T2 response lost!)
    // =========================================================================

    @Test
    void e2e3_eightFaultWindowsEach10TrialsIncl20RealChildJvmHalts() throws Exception {
        Env env = setupThreeItemEnv("e2e3");
        LocalDate targetDay = LocalDate.now(SHANGHAI).plusDays(1);
        Instant winS = ZonedDateTime.of(targetDay, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant winE = ZonedDateTime.of(targetDay, LocalTime.of(18, 0), SHANGHAI).toInstant();

        // CANCEL 5×10
        runFaultWindow(env, "FC1_CANCEL_AFTER_T1", true, ChangeExecFaultPoint.AFTER_T1, false, winS, winE);
        runFaultWindow(env, "FC2_CANCEL_BEFORE_TB_COMMIT", true, ChangeExecFaultPoint.BEFORE_TB_COMMIT, false, winS, winE);
        runFaultWindow(env, "FC3_CANCEL_CHILD_JVM_HALT_AFTER_TB", true, ChangeExecFaultPoint.AFTER_TB_BEFORE_T2, true, winS, winE);
        runFaultWindow(env, "FC4_CANCEL_BEFORE_T2_COMMIT", true, ChangeExecFaultPoint.BEFORE_T2_FINAL_COMMIT, false, winS, winE);
        runFaultWindow(env, "FC5_CANCEL_AFTER_T2_RESPONSE_LOST", true, ChangeExecFaultPoint.AFTER_T2, false, winS, winE);

        // RESCHEDULE 5×10
        runFaultWindow(env, "FR1_RESCHED_AFTER_T1", false, ChangeExecFaultPoint.AFTER_T1, false, winS, winE);
        runFaultWindow(env, "FR2_RESCHED_BEFORE_TB_COMMIT", false, ChangeExecFaultPoint.BEFORE_TB_COMMIT, false, winS, winE);
        runFaultWindow(env, "FR3_RESCHED_CHILD_JVM_HALT_AFTER_TB", false, ChangeExecFaultPoint.AFTER_TB_BEFORE_T2, true, winS, winE);
        runFaultWindow(env, "FR4_RESCHED_BEFORE_T2_COMMIT", false, ChangeExecFaultPoint.BEFORE_T2_FINAL_COMMIT, false, winS, winE);
        runFaultWindow(env, "FR5_RESCHED_AFTER_T2_RESPONSE_LOST", false, ChangeExecFaultPoint.AFTER_T2, false, winS, winE);
    }

    private void runFaultWindow(
        Env env, String windowName, boolean isCancel, ChangeExecFaultPoint faultPoint, boolean realChildJvmHalt,
        Instant winS, Instant winE
    ) throws Exception {
        int passed = 0, recoveredCount = 0, uniquePidPairs = 0;
        List<Long> lats = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            long t0 = System.nanoTime();
            BookedAppt appt = bookOrdinarySingleItemAppt(env, windowName + "-" + i);
            PreparedChangeResult prep = agentChange.startAndPreviewChange(
                env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
                windowName + "-prep-" + i, isCancel ? "取消预约" : "改到下午，只能用甲设备",
                isCancel ? List.of() : appt.taskIds(), winS, winE, null, RoutingMode.FORCE_JAVA);
            ChangePlanCandidateView plan = prep.plans().getFirst();
            Instant exp = Instant.now().plusSeconds(300);
            ChangeGrantChallenge ch = agentChange.renderChangeChallenge(env.patA(), env.tid(), prep.executionRunId(), plan.planId(), "act-" + i, exp);
            agentChange.authorizeChange(env.patA(), env.tid(), prep.executionRunId(), "cmd-" + i, "act-" + i,
                plan.planId(), ch.grantDigestG(), ch.viewDigestV(), ch.expiresAt(), exp);

            if (realChildJvmHalt) {
                ChildResult halt = spawnChangeChild(env, prep.executionRunId(), "HALT_AFTER_TB", 1000);
                assertEquals(99, halt.exitCode(), windowName + " trial " + i + " must halt(99): " + halt.output());
                Thread.sleep(1100);
                ChildResult rec = spawnChangeChild(env, prep.executionRunId(), "RECONCILE", 10_000);
                assertEquals(0, rec.exitCode(), windowName + " trial " + i + " reconcile failed: " + rec.output());
                assertNotEquals(halt.pid(), rec.pid(), "Reconcile must run on brand-new PID");
                uniquePidPairs++;
                if (rec.output().contains("recovered=true")) recoveredCount++;
                ChangeStatusView st = agentChange.getChangeStatus(env.patA(), env.tid(), prep.executionRunId());
                if (st.stage() == ChangeStage.CHANGE_APPLIED && st.liveAppointmentVersion() == 2L) passed++;
            } else {
                ClaimedChangeLease l1 = agentChange.claimChangeJob(env.tid(), prep.executionRunId(), "w1-" + i, Duration.ofSeconds(15)).orElseThrow();
                assertThrows(RuntimeException.class, () ->
                    agentChange.executeChangeWithLease(env.patA(), env.tid(), prep.executionRunId(), l1.workerId(), l1.fence(), pt -> {
                        if (pt == faultPoint) throw new RuntimeException("INJECT_" + faultPoint);
                    }));
                db.update("UPDATE agent_run_job SET lease_until = clock_timestamp() - interval '1 second' WHERE tenant_id=? AND run_id=?",
                    env.tid(), prep.executionRunId());
                ChangeStepResult rec = agentChange.reconcileChangeRun(env.patA(), env.tid(), prep.executionRunId(), "w2-" + i, Duration.ofSeconds(15));
                if (rec.recoveredFromReceipt()) recoveredCount++;
                if (rec.stage() == ChangeStage.CHANGE_APPLIED && rec.resultVersion() == 2L) passed++;
            }
            // Free appointment slots so next trial doesn't saturate eq1!
            if (!isCancel) {
                db.update("UPDATE resource_allocation SET active = false WHERE tenant_id=? AND hold_id=?",
                    env.tid(), appt.holdId());
                db.update("UPDATE hold_item SET active = false WHERE tenant_id=? AND hold_id=?",
                    env.tid(), appt.holdId());
            }
            lats.add((System.nanoTime() - t0) / 1_000_000L);
        }
        assertEquals(10, passed, windowName + " must pass all 10/10 trials");
        if (realChildJvmHalt) {
            assertEquals(10, uniquePidPairs, windowName + " must have 10/10 distinct halt->reconcile PIDs");
            assertEquals(10, recoveredCount, windowName + " must recover from receipt on 10/10 trials");
        }
        Collections.sort(lats);
        System.out.printf("D08_04_FAULT_WINDOW: name=%s trials=10 passed=%d recovered=%d pidPairs=%d p50=%dms p95=%dms%n",
            windowName, passed, recoveredCount, uniquePidPairs, lats.get(4), lats.get(9));
    }

    // =========================================================================
    // E2E-4: Concurrency Races (STOP vs TB, Ordinary Form vs Agent, Check-in/AT_RISK Freeze, Outbox Net Release)
    // =========================================================================

    @Test
    void e2e4_concurrencyRacesStopOrdinaryFormCheckInAtRiskFreezeAndOutboxRelease() {
        Env env = setupThreeItemEnv("e2e4");
        LocalDate targetDay = LocalDate.now(SHANGHAI).plusDays(1);
        Instant winS = ZonedDateTime.of(targetDay, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant winE = ZonedDateTime.of(targetDay, LocalTime.of(18, 0), SHANGHAI).toInstant();
        Instant exp = Instant.now().plusSeconds(300);

        // Race 1: STOP_RUN wins before TB -> worker TB rejected, appointment untouched!
        BookedAppt a1 = bookOrdinarySingleItemAppt(env, "race1");
        PreparedChangeResult p1 = agentChange.startAndPreviewChange(env.patA(), env.tid(), UUID.randomUUID(), a1.appointmentId(),
            "r1-prep", "取消预约", List.of(), winS, winE, null, RoutingMode.FORCE_JAVA);
        ChangeGrantChallenge c1 = agentChange.renderChangeChallenge(env.patA(), env.tid(), p1.executionRunId(), p1.plans().getFirst().planId(), "r1-act", exp);
        agentChange.authorizeChange(env.patA(), env.tid(), p1.executionRunId(), "r1-cmd", "r1-act",
            p1.plans().getFirst().planId(), c1.grantDigestG(), c1.viewDigestV(), c1.expiresAt(), exp);
        assertTrue(agentChange.stopChangeRun(env.patA(), env.tid(), p1.executionRunId(), "r1-stop").stopped());
        assertTrue(agentChange.claimChangeJob(env.tid(), p1.executionRunId(), "w-r1", Duration.ofSeconds(10)).isEmpty());
        assertEquals("CONFIRMED", db.queryForObject("SELECT status FROM appointment WHERE tenant_id=? AND id=?", String.class, env.tid(), a1.appointmentId()));

        // Race 2: Ordinary form cancel wins before Agent TB -> Agent TB rejected with STALE/INVALID_STATE!
        BookedAppt a2 = bookOrdinarySingleItemAppt(env, "race2");
        PreparedChangeResult p2 = agentChange.startAndPreviewChange(env.patA(), env.tid(), UUID.randomUUID(), a2.appointmentId(),
            "r2-prep", "取消预约", List.of(), winS, winE, null, RoutingMode.FORCE_JAVA);
        ChangeGrantChallenge c2 = agentChange.renderChangeChallenge(env.patA(), env.tid(), p2.executionRunId(), p2.plans().getFirst().planId(), "r2-act", exp);
        agentChange.authorizeChange(env.patA(), env.tid(), p2.executionRunId(), "r2-cmd", "r2-act",
            p2.plans().getFirst().planId(), c2.grantDigestG(), c2.viewDigestV(), c2.expiresAt(), exp);
        var ordPlan = changeService.generateChangePlans(env.patA(), env.tid(), a2.appointmentId(),
            new ChangePlanRequest("CANCEL", 1L, "form-wins", List.of(), winS, winE, null), RoutingMode.FORCE_JAVA).plans().getFirst();
        changeService.cancel(env.patA(), env.tid(), a2.appointmentId(),
            new ChangeCommitCommand(ordPlan.planId(), ordPlan.planDigest(), 1L, UUID.randomUUID()));
        ChangeAgentException r2Ex = assertThrows(ChangeAgentException.class, () ->
            agentChange.claimAndExecuteChangeStep(env.patA(), env.tid(), p2.executionRunId(), "w-r2", Duration.ofSeconds(15), p -> {}));
        assertEquals(409, r2Ex.httpStatus());

        // Race 3: Task marked IN_SERVICE or AT_RISK before Agent TB -> Agent TB rolls back cleanly!
        BookedAppt a3 = bookOrdinarySingleItemAppt(env, "race3");
        PreparedChangeResult p3 = agentChange.startAndPreviewChange(env.patA(), env.tid(), UUID.randomUUID(), a3.appointmentId(),
            "r3-prep", "取消预约", List.of(), winS, winE, null, RoutingMode.FORCE_JAVA);
        ChangeGrantChallenge c3 = agentChange.renderChangeChallenge(env.patA(), env.tid(), p3.executionRunId(), p3.plans().getFirst().planId(), "r3-act", exp);
        agentChange.authorizeChange(env.patA(), env.tid(), p3.executionRunId(), "r3-cmd", "r3-act",
            p3.plans().getFirst().planId(), c3.grantDigestG(), c3.viewDigestV(), c3.expiresAt(), exp);
        db.update("UPDATE exam_task SET recovery_status = 'AT_RISK' WHERE tenant_id=? AND id=?", env.tid(), a3.taskIds().getFirst());
        ChangeAgentException r3Ex = assertThrows(ChangeAgentException.class, () ->
            agentChange.claimAndExecuteChangeStep(env.patA(), env.tid(), p3.executionRunId(), "w-r3", Duration.ofSeconds(15), p -> {}));
        assertEquals(409, r3Ex.httpStatus());
        assertEquals(1L, db.queryForObject("SELECT version FROM appointment WHERE tenant_id=? AND id=?", Long.class, env.tid(), a3.appointmentId()));

        // Race 4: Agent CANCEL emits real Outbox event for Waitlist net-release!
        BookedAppt a4 = bookOrdinarySingleItemAppt(env, "race4");
        int outboxBefore = db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE tenant_id=?", Integer.class, env.tid().toString());
        PreparedChangeResult p4 = agentChange.startAndPreviewChange(env.patA(), env.tid(), UUID.randomUUID(), a4.appointmentId(),
            "r4-prep", "取消预约", List.of(), winS, winE, null, RoutingMode.FORCE_JAVA);
        ChangeGrantChallenge c4 = agentChange.renderChangeChallenge(env.patA(), env.tid(), p4.executionRunId(), p4.plans().getFirst().planId(), "r4-act", exp);
        agentChange.authorizeChange(env.patA(), env.tid(), p4.executionRunId(), "r4-cmd", "r4-act",
            p4.plans().getFirst().planId(), c4.grantDigestG(), c4.viewDigestV(), c4.expiresAt(), exp);
        agentChange.claimAndExecuteChangeStep(env.patA(), env.tid(), p4.executionRunId(), "w-r4", Duration.ofSeconds(15), p -> {});
        int outboxAfter = db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE tenant_id=?", Integer.class, env.tid().toString());
        assertTrue(outboxAfter > outboxBefore, "Agent CANCEL must emit real TransactionalOutbox event for waitlist/projection");
        System.out.println("D08_04_E2E4_RACES_AND_OUTBOX_PASS: stopRace=OK formRace=409 atRiskRace=409 outboxDelta=" + (outboxAfter - outboxBefore));
    }

    // =========================================================================
    // E2E-5: Linux Docker Real CP-SAT 5-Item Reschedule Strictly Selecting Rank #2
    // =========================================================================

    @Test
    @EnabledIfEnvironmentVariable(named = "MEDSLOT_SOLVER_CLASSPATH", matches = ".+")
    void e2e5_linuxDockerRealCpSat5ItemRescheduleStrictlyRank2() {
        CpSatDelegate cpSat = new CpSatSubprocessClient("java", System.getenv("MEDSLOT_SOLVER_CLASSPATH"), 2);
        AppointmentChangeService cpChangeSvc = new AppointmentChangeService(identity.dataSource(), identity, cpSat, 30_000L);
        AgentChangeExecutionService cpAgentChange = new AgentChangeExecutionService(identity.dataSource(), identity, cpChangeSvc);
        SchedulePlanService cpPlanSvc = new SchedulePlanService(identity.dataSource(), identity, cpSat);

        Env env = setupThreeItemEnv("cp5");
        LocalDate targetDay = LocalDate.now(SHANGHAI).plusDays(1);
        Instant winS = ZonedDateTime.of(targetDay, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant winE = ZonedDateTime.of(targetDay, LocalTime.of(18, 0), SHANGHAI).toInstant();

        // Create 2 additional distinct exam items exD, exE so 5-item order has 5 distinct examItemIds!
        UUID deptId = db.queryForObject("SELECT id FROM department WHERE tenant_id=? LIMIT 1", UUID.class, env.tid());
        UUID rm1Id = db.queryForObject("SELECT id FROM exam_room WHERE tenant_id=? LIMIT 1", UUID.class, env.tid());
        UUID stM1Id = db.queryForObject("SELECT id FROM staff_member WHERE tenant_id=? LIMIT 1", UUID.class, env.tid());
        UUID stR1Id = db.queryForObject("SELECT id FROM staff_resource WHERE tenant_id=? LIMIT 1", UUID.class, env.tid());
        ExamItem exD = identity.createExamItem(env.admin(), env.tid(), "exd", "颈部CT", "imaging", "");
        ExamItem exE = identity.createExamItem(env.admin(), env.tid(), "exe", "头颅CT", "imaging", "");
        long rmV = db.queryForObject("SELECT version FROM exam_room WHERE tenant_id=? AND id=?", Long.class, env.tid(), rm1Id);
        identity.replaceRoomExamItems(env.admin(), env.tid(), deptId, rm1Id, rmV, List.of(env.exA(), env.exB(), env.exC(), exD.id(), exE.id()));
        long smV = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, env.tid(), stR1Id);
        identity.replaceStaffQualifications(env.admin(), env.tid(), deptId, stM1Id, smV, List.of(env.exA(), env.exB(), env.exC(), exD.id(), exE.id()), List.of(env.eq1Id()));
        LocalDate today = LocalDate.now(SHANGHAI);
        for (ExamItem ex : List.of(exD, exE)) {
            long v = identity.editExamItemDuration(env.admin(), env.tid(), ex.id(), 600, ex.version()).version();
            v = identity.replaceExamResourceRequirements(env.admin(), env.tid(), ex.id(), v, 1, List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
            v = identity.replaceExamConsumables(env.admin(), env.tid(), ex.id(), v, List.of(new ConsumableNeed(env.consId(), 1))).version();
            v = identity.replaceExamOccupationOffsets(env.admin(), env.tid(), ex.id(), v, List.of(
                new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.STAFF, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.ROOM, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0, 0))).version();
            v = identity.replaceResourcePolicy(env.admin(), env.tid(), ex.id(), v, List.of(
                new ResourceCombination(UUID.randomUUID(), List.of(env.eq1Id()), List.of(stR1Id), List.of(rm1Id))), List.of()).version();
            v = identity.replaceBookingPolicy(env.admin(), env.tid(), ex.id(), v,
                new BookingRules("Asia/Shanghai", today.minusDays(1), today.plusDays(30), 0, 86400 * 3650,
                    true, 0, true, 0, true, true, 120, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
            if (ex.id().equals(exD.id())) {
                v = identity.replaceExamDependencies(env.admin(), env.tid(), ex.id(), v, List.of(new ExamPrerequisite(env.exC(), 300))).version();
            } else if (ex.id().equals(exE.id())) {
                v = identity.replaceExamDependencies(env.admin(), env.tid(), ex.id(), v, List.of(new ExamPrerequisite(exD.id(), 300))).version();
            }
            identity.publishExamRule(env.admin(), env.tid(), ex.id(), v, "pub " + ex.code());
        }

        // Book a 5-item order: A -> B -> C -> D -> E
        UUID ordId = UUID.randomUUID();
        List<UUID> itemIds = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        identity.createExamOrder(env.admin(), env.tid(), ordId, env.patId(), List.of(
            new OrderItemInput(itemIds.get(0), env.exA(), List.of()),
            new OrderItemInput(itemIds.get(1), env.exB(), List.of(itemIds.get(0))),
            new OrderItemInput(itemIds.get(2), env.exC(), List.of(itemIds.get(1))),
            new OrderItemInput(itemIds.get(3), exD.id(), List.of(itemIds.get(2))),
            new OrderItemInput(itemIds.get(4), exE.id(), List.of(itemIds.get(3)))));
        var emptyPci = new PatientConstraintInput(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), null, false, true, SHANGHAI, 5, List.of());
        var gen = cpPlanSvc.generatePlans(env.patA(), env.tid(), ordId, 1L, winS, winE, emptyPci, RoutingMode.FORCE_JAVA);
        var p1 = gen.plans().getFirst();
        var hr = cpPlanSvc.holdService().createHold(env.patA(), env.tid(), new HoldCommand(p1.planId(), p1.planDigest(), UUID.randomUUID()));
        var cr = cpPlanSvc.confirmService().confirm(env.patA(), env.tid(), new ConfirmCommand(hr.holdId(), 1L, p1.planDigest(), UUID.randomUUID()));
        List<UUID> taskIds = db.query("""
            SELECT et.id FROM exam_task et
            JOIN hold_item hi ON hi.tenant_id = et.tenant_id AND hi.hold_id = et.hold_id AND hi.item_id = et.item_id
            WHERE et.tenant_id = ? AND et.appointment_id = ?
            ORDER BY hi.service_start ASC
            """, (rs, n) -> rs.getObject(1, UUID.class), env.tid(), cr.appointmentId());
        assertEquals(5, taskIds.size());

        PreparedChangeResult prep = cpAgentChange.startAndPreviewChange(
            env.patA(), env.tid(), UUID.randomUUID(), cr.appointmentId(),
            "cp5-prep", "把全部五项改到下午，只能用甲设备", taskIds, winS, winE, null, RoutingMode.FORCE_CPSAT);
        assertEquals("CPSAT", prep.solverPath(), "Linux Docker 5-item reschedule MUST use non-degraded CPSAT");
        assertTrue(prep.plans().size() >= 2, "CP-SAT must produce >= 2 candidates for Rank #2");
        ChangePlanCandidateView rank2 = prep.plans().get(1);
        assertEquals(2, rank2.rank());

        Instant exp = Instant.now().plusSeconds(300);
        ChangeGrantChallenge ch = cpAgentChange.renderChangeChallenge(env.patA(), env.tid(), prep.executionRunId(), rank2.planId(), "cp5-act", exp);
        cpAgentChange.authorizeChange(env.patA(), env.tid(), prep.executionRunId(), "cp5-cmd", "cp5-act",
            rank2.planId(), ch.grantDigestG(), ch.viewDigestV(), ch.expiresAt(), exp);
        ChangeStepResult step = cpAgentChange.claimAndExecuteChangeStep(env.patA(), env.tid(), prep.executionRunId(), "w-cp5", Duration.ofSeconds(15), p -> {});
        assertEquals(ChangeStage.CHANGE_APPLIED, step.stage());
        assertEquals(2L, step.resultVersion());
        System.out.printf("D08_04_LINUX_CPSAT_5ITEM_RANK2_PASS: solverPath=%s candidates=%d rank=%d planId=%s apptId=%s%n",
            prep.solverPath(), prep.plans().size(), rank2.rank(), rank2.planId(), cr.appointmentId());
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private record Env(UUID tid, String tk, Actor admin, Actor patA, UUID patId, String patUser,
                       UUID eq1Id, UUID consId, UUID exA, UUID exB, UUID exC) {}
    private record BookedAppt(UUID appointmentId, UUID holdId, UUID orderId, List<UUID> taskIds) {}
    private record ChildResult(int exitCode, long pid, String output) {}

    private Env setupThreeItemEnv(String tag) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "d0804-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "ChgE2E " + tag, "admin", PASS).id();
        Actor admin = identity.authenticate(identity.login(tk, "admin", PASS).token());
        UUID dept = identity.createDepartment(admin, tid, "rad", "Radiology").id();

        UUID stM1 = identity.createStaff(admin, tid, dept, "st1", "王技师").id();
        UUID stR1 = identity.createStaffResource(admin, tid, dept, stM1, StaffResourceKind.TECHNICIAN).id();
        var eq1 = identity.createEquipment(admin, tid, dept, "ct1", "甲设备", "ct");
        long eq1V = identity.replaceEquipmentCapabilities(admin, tid, dept, eq1.id(), eq1.version(), List.of("ct")).version();
        var rm1 = identity.createRoom(admin, tid, dept, "rm1", "检查室1");
        long rm1V = identity.replaceRoomEquipment(admin, tid, dept, rm1.id(), rm1.version(), List.of(eq1.id())).version();
        UUID consId = UUID.randomUUID();
        identity.createConsumable(admin, tid, consId, dept, "dye", "造影剂", "ml", 500);

        for (int off = -1; off <= 4; off++) {
            LocalDate d = today.plusDays(off);
            Instant ds = ZonedDateTime.of(d, LocalTime.of(8, 0), SHANGHAI).toInstant();
            Instant de = ZonedDateTime.of(d, LocalTime.of(18, 0), SHANGHAI).toInstant();
            eq1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq1.id(), d, eq1V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            rm1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm1.id(), d, rm1V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR1, d, sv1, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of());
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq1.id(), d, "Asia/Shanghai", 200, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rm1.id(), d, "Asia/Shanghai", 200, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stR1, d, "Asia/Shanghai", 200, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.CONSUMABLE, consId, d, "Asia/Shanghai", 200, 0, 0);
        }

        ExamItem exA = identity.createExamItem(admin, tid, "exa", "胸部CT", "imaging", "");
        ExamItem exB = identity.createExamItem(admin, tid, "exb", "腹部CT", "imaging", "");
        ExamItem exC = identity.createExamItem(admin, tid, "exc", "盆腔CT", "imaging", "");
        identity.replaceRoomExamItems(admin, tid, dept, rm1.id(), rm1V, List.of(exA.id(), exB.id(), exC.id()));
        long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
        identity.replaceStaffQualifications(admin, tid, dept, stM1, sv1, List.of(exA.id(), exB.id(), exC.id()), List.of(eq1.id()));

        for (ExamItem ex : List.of(exA, exB, exC)) {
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
            } else if (ex.id().equals(exC.id())) {
                v = identity.replaceExamDependencies(admin, tid, ex.id(), v, List.of(new ExamPrerequisite(exB.id(), 300))).version();
            }
            identity.publishExamRule(admin, tid, ex.id(), v, "pub " + ex.code());
        }

        String patUser = "pa-" + tag;
        UUID patId = identity.createPatient(admin, tid, patUser, "患者甲").id();
        identity.createPatientAccount(admin, tid, patId, patUser, PASS);
        Actor patA = identity.authenticate(identity.login(tk, patUser, PASS).token());

        return new Env(tid, tk, admin, patA, patId, patUser, eq1.id(), consId, exA.id(), exB.id(), exC.id());
    }

    private BookedAppt bookOrdinaryThreeItemAppt(Env env, String tag) {
        LocalDate targetDay = LocalDate.now(SHANGHAI).plusDays(1);
        Instant winS = ZonedDateTime.of(targetDay, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant winE = ZonedDateTime.of(targetDay, LocalTime.of(12, 0), SHANGHAI).toInstant();
        UUID ordId = UUID.randomUUID(), ia = UUID.randomUUID(), ib = UUID.randomUUID(), ic = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordId, env.patId(), List.of(
            new OrderItemInput(ia, env.exA(), List.of()),
            new OrderItemInput(ib, env.exB(), List.of(ia)),
            new OrderItemInput(ic, env.exC(), List.of(ib))));
        var emptyPci = new PatientConstraintInput(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), null, false, true, SHANGHAI, 5, List.of());
        var gen = planService.generatePlans(env.patA(), env.tid(), ordId, 1L, winS, winE, emptyPci, RoutingMode.FORCE_JAVA);
        var p1 = gen.plans().getFirst();
        var hr = planService.holdService().createHold(env.patA(), env.tid(), new HoldCommand(p1.planId(), p1.planDigest(), UUID.randomUUID()));
        var cr = planService.confirmService().confirm(env.patA(), env.tid(), new ConfirmCommand(hr.holdId(), 1L, p1.planDigest(), UUID.randomUUID()));
        List<UUID> tasks = db.query("""
            SELECT et.id FROM exam_task et
            JOIN hold_item hi ON hi.tenant_id = et.tenant_id AND hi.hold_id = et.hold_id AND hi.item_id = et.item_id
            WHERE et.tenant_id = ? AND et.appointment_id = ?
            ORDER BY hi.service_start ASC
            """, (rs, n) -> rs.getObject(1, UUID.class), env.tid(), cr.appointmentId());
        return new BookedAppt(cr.appointmentId(), hr.holdId(), ordId, tasks);
    }

    private BookedAppt bookOrdinarySingleItemAppt(Env env, String tag) {
        LocalDate targetDay = LocalDate.now(SHANGHAI).plusDays(1);
        Instant winS = ZonedDateTime.of(targetDay, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant winE = ZonedDateTime.of(targetDay, LocalTime.of(12, 0), SHANGHAI).toInstant();
        UUID ordId = UUID.randomUUID(), ia = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordId, env.patId(), List.of(new OrderItemInput(ia, env.exA(), List.of())));
        var emptyPci = new PatientConstraintInput(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), null, false, true, SHANGHAI, 5, List.of());
        var gen = planService.generatePlans(env.patA(), env.tid(), ordId, 1L, winS, winE, emptyPci, RoutingMode.FORCE_JAVA);
        var p1 = gen.plans().getFirst();
        var hr = planService.holdService().createHold(env.patA(), env.tid(), new HoldCommand(p1.planId(), p1.planDigest(), UUID.randomUUID()));
        var cr = planService.confirmService().confirm(env.patA(), env.tid(), new ConfirmCommand(hr.holdId(), 1L, p1.planDigest(), UUID.randomUUID()));
        List<UUID> tasks = db.query("""
            SELECT et.id FROM exam_task et
            JOIN hold_item hi ON hi.tenant_id = et.tenant_id AND hi.hold_id = et.hold_id AND hi.item_id = et.item_id
            WHERE et.tenant_id = ? AND et.appointment_id = ?
            ORDER BY hi.service_start ASC
            """, (rs, n) -> rs.getObject(1, UUID.class), env.tid(), cr.appointmentId());
        return new BookedAppt(cr.appointmentId(), hr.holdId(), ordId, tasks);
    }

    private ChildResult spawnChangeChild(Env env, UUID execRunId, String mode, long leaseMs) throws Exception {
        String javaBin = ProcessHandle.current().info().command().orElse("java");
        String cp = System.getProperty("java.class.path");
        String baseUrl = System.getenv("MEDSLOT_DB_URL");
        String sep = baseUrl.contains("?") ? "&" : "?";
        String dbUrl = baseUrl + sep + "currentSchema=" + SCHEMA;

        ProcessBuilder pb = new ProcessBuilder(
            javaBin, "-cp", cp, AgentChangeChildWorkerMain.class.getName(),
            "--dbUrl=" + dbUrl,
            "--tenantKey=" + env.tk(),
            "--tenantId=" + env.tid(),
            "--execRunId=" + execRunId,
            "--mode=" + mode,
            "--leaseMs=" + leaseMs);
        pb.redirectErrorStream(true);
        Map<String, String> envMap = pb.environment();
        envMap.put("MEDSLOT_CHILD_DB_USER", System.getenv("MEDSLOT_DB_USER"));
        envMap.put("MEDSLOT_CHILD_DB_PASS", System.getenv("MEDSLOT_DB_PASSWORD"));
        envMap.put("MEDSLOT_CHILD_USER", env.patUser());
        envMap.put("MEDSLOT_CHILD_PASS", PASS);

        Process p = pb.start();
        StringBuilder out = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) out.append(line).append('\n');
        }
        assertTrue(p.waitFor(30, TimeUnit.SECONDS), "Child JVM timed out");
        String s = out.toString();
        Matcher m = Pattern.compile("pid=(\\d+)").matcher(s);
        long pid = m.find() ? Long.parseLong(m.group(1)) : -1L;
        return new ChildResult(p.exitValue(), pid, s);
    }
}
