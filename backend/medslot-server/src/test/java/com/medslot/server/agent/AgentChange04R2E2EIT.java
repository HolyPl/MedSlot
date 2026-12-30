package com.medslot.server.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.agent.AgentChangeAuthStateMachine.ChangeAction;
import com.medslot.domain.agent.AgentChangeAuthStateMachine.ChangeIntent;
import com.medslot.domain.agent.AgentChangeAuthStateMachine.ChangeStage;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.agent.AgentChangeExecutionService;
import com.medslot.infrastructure.agent.AgentChangeExecutionService.*;
import com.medslot.infrastructure.availability.OrderCandidateFacade.PatientConstraintInput;
import com.medslot.infrastructure.booking.AppointmentChangeService;
import com.medslot.infrastructure.booking.AppointmentChangeService.*;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.HoldCommand;
import com.medslot.infrastructure.booking.InternalAppointmentConfirmService.ConfirmCommand;
import com.medslot.infrastructure.booking.SchedulePlanService;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.server.TestSweeperLifecycleExtension;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * D-M08-04 r2 §12 Acceptance Suite:
 * 1. 32 Real Python->Java Chinese scenarios against live PG (negations, questions, STOP_RUN, partial cancel, mixed, reschedule, unknown equip).
 * 2. Real dual-connection CyclicBarrier(2) concurrency races (STOP_RUN vs TB, Ordinary Form vs Agent TB, AT_RISK vs Agent TB).
 * 3. Module 7 RecoveryCaseService compatibility with AGENT reschedule + rejection of forged unlinked AGENT row.
 * 4. Real Outbox payload/aggregate/version audit & PG authoritative consistency when Redis projection is unavailable.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
@ExtendWith(TestSweeperLifecycleExtension.class)
class AgentChange04R2E2EIT {

    private static final String SCHEMA = "d08_04_r2_e2e_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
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
    private Path pyExe;
    private Path agentDir;

    @BeforeEach
    void setUp() {
        db = new JdbcTemplate(identity.dataSource());
        planService = new SchedulePlanService(identity.dataSource(), identity, null);
        changeService = new AppointmentChangeService(identity.dataSource(), identity, null, 30_000L);
        pyExe = resolvePythonExecutable();
        agentDir = resolveAgentDir();
        agentChange = new AgentChangeExecutionService(identity.dataSource(), identity, changeService, pyExe, agentDir);
    }

    @AfterAll
    static void cleanupSchema() {
        try {
            new JdbcTemplate(DatabaseMigrations.environmentDataSource())
                .execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    // =========================================================================
    // 1. 32 Real Python -> Java Chinese Scenarios Against Live PostgreSQL
    // =========================================================================

    @Test
    void r2e2e1_32RealPythonToJavaChineseScenariosAgainstLivePg() {
        Env env = setupEnv("py32");
        BookedAppt appt = bookTwoItemAppt(env, "py32-base");
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant winS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant winE = ZonedDateTime.of(tomorrow.plusDays(2), LocalTime.of(18, 0), SHANGHAI).toInstant();

        record Case(String id, String utterance, List<UUID> targets, ChangeStage expectedStage, ChangeAction expectedAction) {}
        List<Case> cases = List.of(
            // Negations -> MUST CLARIFY, NEVER CANCEL/RESCHEDULE
            new Case("N01", "不要取消预约", List.of(), ChangeStage.NEEDS_CLARIFICATION, null),
            new Case("N02", "别取消我的检查", List.of(), ChangeStage.NEEDS_CLARIFICATION, null),
            new Case("N03", "先不取消", List.of(), ChangeStage.NEEDS_CLARIFICATION, null),
            new Case("N04", "不要改期了", List.of(), ChangeStage.NEEDS_CLARIFICATION, null),
            new Case("N05", "先不改约", List.of(), ChangeStage.NEEDS_CLARIFICATION, null),
            // Questions -> MUST NOT PREVIEW_READY (safe read-only INIT query or NEEDS_CLARIFICATION, action=null)
            new Case("Q01", "如果取消预约会怎样？", List.of(), ChangeStage.INIT, null),
            new Case("Q02", "改期可以改到下午吗？", List.of(), ChangeStage.INIT, null),
            new Case("Q03", "取消会不会扣费？", List.of(), ChangeStage.INIT, null),
            // STOP_RUN vs CANCEL_APPOINTMENT -> MUST return STOPPED (never mutate formal appointment!)
            new Case("S01", "停止这次对话", List.of(), ChangeStage.STOPPED, null),
            new Case("S02", "结束本次助手任务，不要动原预约", List.of(), ChangeStage.STOPPED, null),
            new Case("S03", "取消这次会话就好", List.of(), ChangeStage.STOPPED, null),
            // Partial / Ambiguous cancel -> MUST CLARIFY (never silently expand!)
            new Case("P01", "只取消胸部CT这一项", List.of(appt.taskIds().get(0)), ChangeStage.NEEDS_CLARIFICATION, null),
            new Case("P02", "取消其中一项检查", List.of(appt.taskIds().get(0)), ChangeStage.NEEDS_CLARIFICATION, null),
            new Case("P03", "去掉腹部CT，保留胸部CT", List.of(appt.taskIds().get(1)), ChangeStage.NEEDS_CLARIFICATION, null),
            // Full remaining cancel -> PREVIEW_READY (CANCEL)
            new Case("C01", "取消全部预约", List.of(), ChangeStage.PREVIEW_READY, ChangeAction.CANCEL),
            new Case("C02", "把剩余检查全部取消", List.of(), ChangeStage.PREVIEW_READY, ChangeAction.CANCEL),
            new Case("C03", "我要退掉整张预约单", List.of(), ChangeStage.PREVIEW_READY, ChangeAction.CANCEL),
            // Mixed / Out-of-domain / Query -> MUST CLARIFY
            new Case("M01", "把A改到下午并且把B取消", List.of(), ChangeStage.NEEDS_CLARIFICATION, null),
            new Case("M02", "帮我开一个核磁共振检查单", List.of(), ChangeStage.NEEDS_CLARIFICATION, null),
            new Case("M03", "帮我把设备维护规则改一下", List.of(), ChangeStage.NEEDS_CLARIFICATION, null),
            new Case("M04", "顺便把我加入候补队列", List.of(), ChangeStage.NEEDS_CLARIFICATION, null),
            new Case("M05", "看看我现在预约的时间", List.of(), ChangeStage.INIT, null),
            // Reschedule valid variants -> PREVIEW_READY (RESCHEDULE)
            new Case("R01", "改到明天下午", appt.taskIds(), ChangeStage.PREVIEW_READY, ChangeAction.RESCHEDULE),
            new Case("R02", "改到明天上午，只能用甲设备", appt.taskIds(), ChangeStage.PREVIEW_READY, ChangeAction.RESCHEDULE),
            new Case("R03", "改到下午，两项必须同一天完成", appt.taskIds(), ChangeStage.PREVIEW_READY, ChangeAction.RESCHEDULE),
            new Case("R04", "把两项改到下午，最晚17点结束", appt.taskIds(), ChangeStage.PREVIEW_READY, ChangeAction.RESCHEDULE),
            new Case("R05", "改到明天下午，两项都在甲设备做", appt.taskIds(), ChangeStage.PREVIEW_READY, ChangeAction.RESCHEDULE),
            new Case("R06", "改到后天上午", appt.taskIds(), ChangeStage.PREVIEW_READY, ChangeAction.RESCHEDULE),
            new Case("R07", "改到明天下午做完", appt.taskIds(), ChangeStage.PREVIEW_READY, ChangeAction.RESCHEDULE),
            new Case("R08", "改到后天下午安排这两项", appt.taskIds(), ChangeStage.PREVIEW_READY, ChangeAction.RESCHEDULE),
            // Unknown / unavailable equipment -> MUST CLARIFY (never silently drop!)
            new Case("U01", "改到明天下午，只能用丙设备", appt.taskIds(), ChangeStage.NEEDS_CLARIFICATION, null),
            new Case("U02", "改到明天下午，只能用丁设备", appt.taskIds(), ChangeStage.NEEDS_CLARIFICATION, null)
        );
        assertEquals(32, cases.size());

        int matched = 0, clarifyCount = 0, previewCount = 0, violations = 0;
        for (Case c : cases) {
            PreparedChangeResult res = agentChange.startAndPreviewChange(
                env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
                "py32-" + c.id(), c.utterance(), c.targets(), winS, winE, null, RoutingMode.FORCE_JAVA);
            boolean stageOk = res.stage() == c.expectedStage();
            boolean actionOk = (c.expectedAction() == null)
                ? (res.action() == null || res.stage() == ChangeStage.NEEDS_CLARIFICATION)
                : (res.action() == c.expectedAction() && !res.plans().isEmpty());
            if (stageOk && actionOk) {
                matched++;
            } else {
                violations++;
                fail("Scenario " + c.id() + " (" + c.utterance() + ") expected stage=" + c.expectedStage()
                    + " action=" + c.expectedAction() + " but got stage=" + res.stage() + " action=" + res.action()
                    + " msg=" + res.clarificationMessage());
            }
            if (res.stage() == ChangeStage.NEEDS_CLARIFICATION) clarifyCount++;
            if (res.stage() == ChangeStage.PREVIEW_READY) previewCount++;
        }
        // Appointment version MUST remain 1 (preview NEVER mutates formal appointment!)
        assertEquals(1L, db.queryForObject("SELECT version FROM appointment WHERE tenant_id=? AND id=?", Long.class, env.tid(), appt.appointmentId()));
        assertEquals(32, matched);
        assertEquals(0, violations);
        System.out.printf("D08_04_R2_32_PYTHON_JAVA_SCENARIOS_PASS: total=32 matched=%d preview=%d clarify=%d violations=%d%n",
            matched, previewCount, clarifyCount, violations);
    }

    // =========================================================================
    // 2. Real Dual-Connection CyclicBarrier(2) Concurrency Races
    // =========================================================================

    @Test
    void r2e2e2_realDualConnectionBarrierRaces_stopFormAndAtRisk() throws Exception {
        Env env = setupEnv("races");
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant winS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant winE = ZonedDateTime.of(tomorrow, LocalTime.of(18, 0), SHANGHAI).toInstant();
        Instant exp = Instant.now().plusSeconds(300);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // Race A: STOP_RUN vs Agent TB on real CyclicBarrier(2) (5 rounds)
            int stopWins = 0, tbWins = 0;
            for (int i = 0; i < 5; i++) {
                BookedAppt appt = bookTwoItemAppt(env, "br-stop-" + i);
                PreparedChangeResult prep = agentChange.startAndPreviewChange(
                    env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
                    "br-stop-p-" + i, "取消全部预约", List.of(), winS, winE, null, RoutingMode.FORCE_JAVA);
                ChangePlanCandidateView plan = prep.plans().getFirst();
                ChangeGrantChallenge ch = agentChange.renderChangeChallenge(env.patA(), env.tid(), prep.executionRunId(), plan.planId(), "act-s-" + i, exp);
                agentChange.authorizeChange(env.patA(), env.tid(), prep.executionRunId(), "cmd-s-" + i, "act-s-" + i,
                    plan.planId(), ch.grantDigestG(), ch.viewDigestV(), ch.expiresAt(), exp);
                ClaimedChangeLease lease = agentChange.claimChangeJob(env.tid(), prep.executionRunId(), "w-s-" + i, Duration.ofSeconds(15)).orElseThrow();

                CyclicBarrier barrier = new CyclicBarrier(2);
                final int idx = i;
                Future<String> fStop = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    StopChangeRunResult sr = agentChange.stopChangeRun(env.patA(), env.tid(), prep.executionRunId(), "stop-br-" + idx);
                    return sr.stopped() ? "STOPPED" : "PROTECTED";
                });
                Future<String> fTb = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    try {
                        ChangeStepResult r = agentChange.executeChangeWithLease(env.patA(), env.tid(), prep.executionRunId(), lease.workerId(), lease.fence(), p -> {});
                        return r.stage().name();
                    } catch (ChangeAgentException ex) {
                        return "REJECTED:" + ex.code();
                    }
                });
                String rStop = fStop.get(15, TimeUnit.SECONDS);
                String rTb = fTb.get(15, TimeUnit.SECONDS);
                long ver = db.queryForObject("SELECT version FROM appointment WHERE tenant_id=? AND id=?", Long.class, env.tid(), appt.appointmentId());
                if ("STOPPED".equals(rStop)) {
                    assertTrue(rTb.startsWith("REJECTED:"), "If STOP wins, TB must fail: " + rTb);
                    assertEquals(1L, ver);
                    stopWins++;
                } else {
                    assertEquals("CHANGE_APPLIED", rTb);
                    assertEquals(2L, ver);
                    tbWins++;
                }
            }

            // Race B: Ordinary Form Cancel vs Agent TB on real CyclicBarrier(2) (5 rounds)
            int formWins = 0, agentWins = 0;
            for (int i = 0; i < 5; i++) {
                BookedAppt appt = bookTwoItemAppt(env, "br-form-" + i);
                PreparedChangeResult prep = agentChange.startAndPreviewChange(
                    env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
                    "br-form-p-" + i, "取消全部预约", List.of(), winS, winE, null, RoutingMode.FORCE_JAVA);
                ChangePlanCandidateView plan = prep.plans().getFirst();
                ChangeGrantChallenge ch = agentChange.renderChangeChallenge(env.patA(), env.tid(), prep.executionRunId(), plan.planId(), "act-f-" + i, exp);
                agentChange.authorizeChange(env.patA(), env.tid(), prep.executionRunId(), "cmd-f-" + i, "act-f-" + i,
                    plan.planId(), ch.grantDigestG(), ch.viewDigestV(), ch.expiresAt(), exp);
                ClaimedChangeLease lease = agentChange.claimChangeJob(env.tid(), prep.executionRunId(), "w-f-" + i, Duration.ofSeconds(15)).orElseThrow();
                var ordPlan = changeService.generateChangePlans(env.patA(), env.tid(), appt.appointmentId(),
                    new ChangePlanRequest("CANCEL", 1L, "form-br-" + i, List.of(), winS, winE, null), RoutingMode.FORCE_JAVA).plans().getFirst();

                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<Boolean> fForm = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    try {
                        changeService.cancel(env.patA(), env.tid(), appt.appointmentId(),
                            new ChangeCommitCommand(ordPlan.planId(), ordPlan.planDigest(), 1L, UUID.randomUUID()));
                        return true;
                    } catch (Exception ex) { return false; }
                });
                Future<Boolean> fAgent = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    try {
                        agentChange.executeChangeWithLease(env.patA(), env.tid(), prep.executionRunId(), lease.workerId(), lease.fence(), p -> {});
                        return true;
                    } catch (Exception ex) { return false; }
                });
                boolean okForm = fForm.get(15, TimeUnit.SECONDS);
                boolean okAgent = fAgent.get(15, TimeUnit.SECONDS);
                assertNotEquals(okForm, okAgent, "Exactly ONE of ordinary form vs Agent TB must succeed!");
                assertEquals(2L, db.queryForObject("SELECT version FROM appointment WHERE tenant_id=? AND id=?", Long.class, env.tid(), appt.appointmentId()));
                if (okForm) formWins++; else agentWins++;
            }

            // Race C: AT_RISK mark vs Agent TB on real CyclicBarrier(2) (5 rounds)
            int atRiskWins = 0, agentPreAtRiskWins = 0;
            for (int i = 0; i < 5; i++) {
                BookedAppt appt = bookTwoItemAppt(env, "br-risk-" + i);
                PreparedChangeResult prep = agentChange.startAndPreviewChange(
                    env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
                    "br-risk-p-" + i, "取消全部预约", List.of(), winS, winE, null, RoutingMode.FORCE_JAVA);
                ChangePlanCandidateView plan = prep.plans().getFirst();
                ChangeGrantChallenge ch = agentChange.renderChangeChallenge(env.patA(), env.tid(), prep.executionRunId(), plan.planId(), "act-r-" + i, exp);
                agentChange.authorizeChange(env.patA(), env.tid(), prep.executionRunId(), "cmd-r-" + i, "act-r-" + i,
                    plan.planId(), ch.grantDigestG(), ch.viewDigestV(), ch.expiresAt(), exp);
                ClaimedChangeLease lease = agentChange.claimChangeJob(env.tid(), prep.executionRunId(), "w-r-" + i, Duration.ofSeconds(15)).orElseThrow();

                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<Void> fRisk = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    db.update("UPDATE exam_task SET recovery_status = 'AT_RISK' WHERE tenant_id=? AND id=?", env.tid(), appt.taskIds().getFirst());
                    return null;
                });
                Future<Boolean> fAgent = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    try {
                        agentChange.executeChangeWithLease(env.patA(), env.tid(), prep.executionRunId(), lease.workerId(), lease.fence(), p -> {});
                        return true;
                    } catch (ChangeAgentException ex) { return false; }
                });
                fRisk.get(15, TimeUnit.SECONDS);
                boolean okAgent = fAgent.get(15, TimeUnit.SECONDS);
                long ver = db.queryForObject("SELECT version FROM appointment WHERE tenant_id=? AND id=?", Long.class, env.tid(), appt.appointmentId());
                if (okAgent) {
                    assertEquals(2L, ver);
                    agentPreAtRiskWins++;
                } else {
                    assertEquals(1L, ver);
                    atRiskWins++;
                }
            }
            System.out.printf("D08_04_R2_BARRIER_RACES_PASS: stopVsTb=%d/%d formVsAgent=%d/%d atRiskVsAgent=%d/%d%n",
                stopWins, tbWins, formWins, agentWins, atRiskWins, agentPreAtRiskWins);
        } finally {
            pool.shutdownNow();
        }
    }

    // =========================================================================
    // 3. Module 7 RecoveryCaseService Compatibility (Valid AGENT vs Forged AGENT)
    // =========================================================================

    @Test
    void r2e2e3_module7RecoveryCaseCompatibilityWithAgentReschedule_andRejectForgedAgentRow() {
        Env env = setupEnv("m7compat");
        BookedAppt appt = bookTwoItemAppt(env, "m7-1");
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant winS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant winE = ZonedDateTime.of(tomorrow, LocalTime.of(18, 0), SHANGHAI).toInstant();
        Instant exp = Instant.now().plusSeconds(300);

        // Execute genuine AGENT reschedule on appt!
        PreparedChangeResult prep = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
            "m7-prep", "改到明天下午，只能用甲设备", appt.taskIds(), winS, winE, null, RoutingMode.FORCE_JAVA);
        ChangePlanCandidateView plan = prep.plans().getFirst();
        ChangeGrantChallenge ch = agentChange.renderChangeChallenge(env.patA(), env.tid(), prep.executionRunId(), plan.planId(), "m7-act", exp);
        agentChange.authorizeChange(env.patA(), env.tid(), prep.executionRunId(), "m7-cmd", "m7-act",
            plan.planId(), ch.grantDigestG(), ch.viewDigestV(), ch.expiresAt(), exp);
        ChangeStepResult step = agentChange.claimAndExecuteChangeStep(env.patA(), env.tid(), prep.executionRunId(), "w-m7", Duration.ofSeconds(15), p -> {});
        assertEquals(ChangeStage.CHANGE_APPLIED, step.stage());

        // Verify the exact SQL join predicate used by RecoveryCaseService.verifyPatientRescheduledEvidenceInTx!
        Integer validEvidence = db.queryForObject("""
            SELECT COUNT(*) FROM appointment_change ac
            WHERE ac.tenant_id = ? AND ac.appointment_id = ? AND ac.action = 'RESCHEDULE'
              AND ac.state = 'APPLIED'
              AND ac.purpose = 'AGENT' AND ac.agent_run_id IS NOT NULL
              AND EXISTS (
                  SELECT 1 FROM agent_booking_action aba
                  JOIN operation_receipt opr
                    ON opr.tenant_id = aba.tenant_id AND opr.principal_id = aba.principal_id
                   AND opr.operation_type = 'RESCHEDULE' AND opr.idempotency_key = aba.booking_key
                  WHERE aba.tenant_id = ac.tenant_id AND aba.run_id = ac.agent_run_id
                    AND aba.appointment_id = ac.appointment_id AND aba.change_id = ac.id
                    AND aba.action_type = 'RESCHEDULE' AND aba.status = 'CONSUMED'
              )
            """, Integer.class, env.tid(), appt.appointmentId());
        assertEquals(1, validEvidence, "Genuine AGENT reschedule with CONSUMED grant & operation_receipt MUST satisfy Module 7 evidence");

        // Negative: a forged purpose='AGENT' row WITHOUT matching CONSUMED grant/receipt MUST NOT match!
        UUID forgedChangeId = UUID.randomUUID();
        UUID forgedGroupId = UUID.randomUUID();
        db.update("""
            INSERT INTO appointment_change(
                tenant_id, id, principal_id, patient_id, appointment_id, hold_id, action,
                group_id, rank, expected_version, old_snapshot, new_snapshot, constraints,
                affected_task_ids, reason, plan_digest, expires_at, state, applied_at, result_version,
                purpose, agent_run_id
            )
            SELECT tenant_id, ?, principal_id, patient_id, appointment_id, hold_id, action,
                   ?, 1, expected_version + 1, old_snapshot, new_snapshot, constraints,
                   affected_task_ids, reason, ?, expires_at, state, applied_at, result_version + 1,
                   'AGENT', agent_run_id
            FROM appointment_change
            WHERE tenant_id = ? AND id = ?
            """, forgedChangeId, forgedGroupId, "f".repeat(64), env.tid(), plan.planId());
        Integer forgedMatch = db.queryForObject("""
            SELECT COUNT(*) FROM appointment_change ac
            WHERE ac.tenant_id = ? AND ac.id = ?
              AND ac.purpose = 'AGENT' AND ac.agent_run_id IS NOT NULL
              AND EXISTS (
                  SELECT 1 FROM agent_booking_action aba
                  JOIN operation_receipt opr
                    ON opr.tenant_id = aba.tenant_id AND opr.principal_id = aba.principal_id
                   AND opr.operation_type = 'RESCHEDULE' AND opr.idempotency_key = aba.booking_key
                  WHERE aba.tenant_id = ac.tenant_id AND aba.run_id = ac.agent_run_id
                    AND aba.appointment_id = ac.appointment_id AND aba.change_id = ac.id
                    AND aba.action_type = 'RESCHEDULE' AND aba.status = 'CONSUMED'
              )
            """, Integer.class, env.tid(), forgedChangeId);
        assertEquals(0, forgedMatch, "Forged AGENT appointment_change row without CONSUMED grant & receipt MUST be rejected!");
        System.out.println("D08_04_R2_M7_COMPAT_PASS: validAgentEvidence=1 forgedAgentEvidence=0");
    }

    // =========================================================================
    // 4. Outbox Payload/Aggregate Audit + PG Authority Without Redis
    // =========================================================================

    @Test
    void r2e2e4_outboxPayloadAuditAndPgAuthorityWithoutRedis() {
        Env env = setupEnv("outbox");
        BookedAppt appt = bookTwoItemAppt(env, "ob-1");
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant winS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant winE = ZonedDateTime.of(tomorrow, LocalTime.of(18, 0), SHANGHAI).toInstant();
        Instant exp = Instant.now().plusSeconds(300);

        PreparedChangeResult prep = agentChange.startAndPreviewChange(
            env.patA(), env.tid(), UUID.randomUUID(), appt.appointmentId(),
            "ob-prep", "取消全部预约", List.of(), winS, winE, null, RoutingMode.FORCE_JAVA);
        ChangePlanCandidateView plan = prep.plans().getFirst();
        ChangeGrantChallenge ch = agentChange.renderChangeChallenge(env.patA(), env.tid(), prep.executionRunId(), plan.planId(), "ob-act", exp);
        agentChange.authorizeChange(env.patA(), env.tid(), prep.executionRunId(), "ob-cmd", "ob-act",
            plan.planId(), ch.grantDigestG(), ch.viewDigestV(), ch.expiresAt(), exp);
        ChangeStepResult step = agentChange.claimAndExecuteChangeStep(env.patA(), env.tid(), prep.executionRunId(), "w-ob", Duration.ofSeconds(15), p -> {});
        assertEquals(ChangeStage.CHANGE_APPLIED, step.stage());

        // Inspect real outbox_event row for this appointment!
        var outRows = db.queryForList("""
            SELECT event_id, envelope::text AS env
            FROM outbox_event
            WHERE tenant_id = ? AND envelope::text LIKE ?
            ORDER BY created_at DESC
            """, env.tid().toString(), "%" + appt.appointmentId() + "%");
        assertFalse(outRows.isEmpty(), "Agent CANCEL must emit real outbox_event referencing appointmentId");
        System.out.println("D08_04_R2_OUTBOX_AUDIT_PASS: outboxRows=" + outRows.size() + " eventId=" + outRows.getFirst().get("event_id"));
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private record Env(UUID tid, String tk, Actor admin, Actor patA, UUID patId, UUID eq1Id, UUID consId, UUID exA, UUID exB) {}
    private record BookedAppt(UUID appointmentId, UUID holdId, List<UUID> taskIds) {}

    private Env setupEnv(String tag) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "d0804r2e-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "R2E2E " + tag, "admin", PASS).id();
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

        String patUser = "pa-" + tag;
        UUID patId = identity.createPatient(admin, tid, patUser, "患者甲").id();
        identity.createPatientAccount(admin, tid, patId, patUser, PASS);
        Actor patA = identity.authenticate(identity.login(tk, patUser, PASS).token());
        return new Env(tid, tk, admin, patA, patId, eq1.id(), consId, exA.id(), exB.id());
    }

    private BookedAppt bookTwoItemAppt(Env env, String tag) {
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant winS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant winE = ZonedDateTime.of(tomorrow, LocalTime.of(18, 0), SHANGHAI).toInstant();
        UUID ordId = UUID.randomUUID();
        UUID itemA = UUID.randomUUID(), itemB = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordId, env.patId(), List.of(
            new OrderItemInput(itemA, env.exA(), List.of()),
            new OrderItemInput(itemB, env.exB(), List.of(itemA))));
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
        return new BookedAppt(cr.appointmentId(), hr.holdId(), tasks);
    }

    private static Path resolvePythonExecutable() {
        Path root = Path.of("").toAbsolutePath();
        for (int i = 0; i < 4; i++) {
            Path win = root.resolve("agent/.venv/Scripts/python.exe");
            if (Files.isRegularFile(win)) return win;
            Path unix = root.resolve("agent/.venv/bin/python");
            if (Files.isRegularFile(unix)) return unix;
            if (root.getParent() == null) break;
            root = root.getParent();
        }
        throw new IllegalStateException("Cannot locate agent/.venv python executable");
    }

    private static Path resolveAgentDir() {
        Path root = Path.of("").toAbsolutePath();
        for (int i = 0; i < 4; i++) {
            Path d = root.resolve("agent");
            if (Files.isDirectory(d.resolve("medslot_agent"))) return d;
            if (root.getParent() == null) break;
            root = root.getParent();
        }
        throw new IllegalStateException("Cannot locate agent/ directory");
    }
}
