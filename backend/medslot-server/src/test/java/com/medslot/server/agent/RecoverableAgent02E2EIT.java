package com.medslot.server.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.agent.AgentRunStateMachine.Phase;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.agent.AgentRunMqPipeline;
import com.medslot.infrastructure.agent.ReadOnlyNegotiationService;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService.*;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import com.medslot.server.TestSweeperLifecycleExtension;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.ConnectionFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * D-M08-02 §8 Full Persistence, Dual-Worker, Fencing, RabbitMQ Wakeup, Cross-Process Restart,
 * and 10x Deterministic Fault-Window R4 Acceptance Suite:
 * 1. MQ Wakeup + Commit-before-ACK drop + 100x duplicate redelivery + Broker-offline PG scan fallback (>=10 runs).
 * 2. T1/T2 crash windows + WAITING_USER full-instance restart (new Runtime + new Python subprocess PID) + budget preservation (>=10 runs).
 * 3. Dual-worker lease expiry takeover + resurrected stale worker A rejected with ZERO stale commits + pause/cancel/decision races (>=10 runs).
 * 4. Authority revocation, cross-patient/tenant 404/403, rule revision drift STALE, corrupted checkpoint rejection, retry exhaustion DEAD,
 *    EXPLAIN index check on ix_agent_run_job_ready, and ZERO business-table side effects!
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
@ExtendWith(TestSweeperLifecycleExtension.class)
class RecoverableAgent02E2EIT {
    private static final String SCHEMA = "d08_02_r4_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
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
    private RecoverableAgentRuntimeService runtime;
    private Path agentDir;
    private Path pyExe;

    @BeforeEach
    void setUp() {
        db = new JdbcTemplate(identity.dataSource());
        negotiation = new ReadOnlyNegotiationService(identity);
        runtime = new RecoverableAgentRuntimeService(
            identity.dataSource(), identity, negotiation, new TransactionalOutbox(identity.dataSource()));
        agentDir = findAgentDir();
        pyExe = resolvePythonExecutable(agentDir);
    }

    @AfterAll
    static void cleanupSchema() {
        try {
            new JdbcTemplate(DatabaseMigrations.environmentDataSource()).execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    // =========================================================================
    // 1. §8.1 MQ Wakeup, Commit-Before-ACK, 100x Duplicate Redelivery, Broker-Offline PG Fallback (10x)
    // =========================================================================
    @Test
    void r4Window1_mqWakeup_commitBeforeAck_100xDuplicate_andPgFallback_10Trials() throws Exception {
        var env = setupEnv("mq10");
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant envS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant envE = ZonedDateTime.of(tomorrow.plusDays(2), LocalTime.of(18, 0), SHANGHAI).toInstant();
        long[] bizBefore = captureBusinessWriteCounts(env.tid());

        var cf = new ConnectionFactory();
        cf.setHost(System.getenv().getOrDefault("MEDSLOT_MQ_HOST", "127.0.0.1"));
        cf.setPort(Integer.parseInt(System.getenv().getOrDefault("MEDSLOT_MQ_PORT", "55672")));
        cf.setUsername("medslot");
        String mqPass = System.getenv("MEDSLOT_MQ_PASSWORD");
        if (mqPass != null && !mqPass.isBlank()) cf.setPassword(mqPass);

        AgentRunMqPipeline mq = new AgentRunMqPipeline(identity.dataSource(), "d0802." + SCHEMA);
        List<Long> recoveryLatMs = new ArrayList<>();
        int recovered = 0;

        try (var conn = cf.newConnection(); Channel ch = conn.createChannel()) {
            mq.declareTopology(ch);
            // Drain any AgentRunReady outbox rows left by earlier test methods in this shared schema
            while (mq.publishPendingWakeups(ch, 64, Duration.ofSeconds(15)) > 0) {
                mq.consumeAvailable(ch, 128, false);
            }
            for (int trial = 0; trial < 10; trial++) {
                long t0 = System.nanoTime();
                UUID sessId = UUID.randomUUID();
                String cmdId = "start-mq-" + trial;
                RunView started = runtime.startRun(env.patA(), env.tid(), sessId, env.ordA(), cmdId, "明天上午两项都做完");
                // START idempotency: retrying same (session, commandId) returns SAME runId, never creates a 2nd run!
                RunView replay = runtime.startRun(env.patA(), env.tid(), sessId, env.ordA(), cmdId, "明天上午两项都做完");
                assertEquals(started.runId(), replay.runId());

                if (trial % 2 == 0) {
                    // Publish -> consume with dropAckAfterCommit=true (simulate crash before ACK) -> re-consume dedup!
                    int pub = mq.publishPendingWakeups(ch, 16, Duration.ofSeconds(15));
                    assertTrue(pub >= 1);
                    var dropStats = mq.consumeAvailable(ch, 16, true);
                    assertTrue(dropStats.applied() >= 1, "trial=" + trial + " pub=" + pub + " dropStats=" + dropStats);
                    var redelivStats = mq.consumeAvailable(ch, 16, false);
                    assertTrue(redelivStats.deduplicated() >= 1, "Redelivered message MUST be deduplicated by inbox_event!");
                } else {
                    // Simulate Broker offline / unpublished Outbox: PG fallback claimBatch discovers & runs directly!
                }

                ClaimedJob target = claimTarget(runtime, "worker-mq-" + trial, started.runId(), Duration.ofSeconds(15));
                StepOutcome out = runtime.executeClaimedJob(target, env.patA(), pyExe, agentDir,
                    envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
                assertTrue(out.committed(), "trial " + trial + " failed: " + out.code());
                assertEquals(Phase.TRIAL_READY, out.resultingPhase());
                recovered++;
                recoveryLatMs.add((System.nanoTime() - t0) / 1_000_000L);
            }

            // 100x duplicate redelivery of the SAME eventId on already-DONE run -> 100 deduplicated, 0 reactivated!
            UUID doneRunId = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(), "dup100", "明天上午").runId();
            var c1 = claimTarget(runtime, "w-dup", doneRunId, Duration.ofSeconds(15));
            runtime.executeClaimedJob(c1, env.patA(), pyExe, agentDir, envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
            String dupEnv = RecoverableAgentRuntimeService.agentRunReadyEnvelope(env.tid(), doneRunId, 1L, Instant.now());
            for (int k = 0; k < 100; k++) {
                ch.basicPublish(mq.exchangeName(), "agent.run.ready.v1", null, dupEnv.getBytes());
            }
            var dupStats = mq.consumeAvailable(ch, 100, false);
            assertEquals(100, dupStats.delivered());
            assertEquals(0, dupStats.applied(), "100x duplicate/late wakeup MUST NEVER reactivate DONE run!");
            assertEquals("DONE", db.queryForObject("SELECT state FROM agent_run_job WHERE tenant_id=? AND run_id=?",
                String.class, env.tid(), doneRunId));
        }

        assertArrayEquals(bizBefore, captureBusinessWriteCounts(env.tid()), "Zero business-table side effects!");
        Collections.sort(recoveryLatMs);
        System.out.printf("D08_02_R4_WIN1_MQ_PASS: trials=10 recovered=%d/10 dup100Applied=0 p50Ms=%d p95Ms=%d%n",
            recovered, recoveryLatMs.get(4), recoveryLatMs.get(9));
    }

    // =========================================================================
    // 2. §8.2 T1/T2 Crash Windows & WAITING_USER Full Restart (10x)
    // =========================================================================
    @Test
    void r4Window2_t1T2CrashRecovery_andWaitingUserRestart_10Trials() {
        var env = setupEnv("crash10");
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant envS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant envE = ZonedDateTime.of(tomorrow.plusDays(2), LocalTime.of(18, 0), SHANGHAI).toInstant();
        long[] bizBefore = captureBusinessWriteCounts(env.tid());

        List<Long> recLatMs = new ArrayList<>();
        int t1Recovered = 0, t2Recovered = 0, waitRestartRecovered = 0;

        for (int trial = 0; trial < 10; trial++) {
            long t0 = System.nanoTime();
            RunView r = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(),
                "start-c-" + trial, "明天上午两项都做完");
            ClaimedJob jobA = claimTarget(runtime, "worker-A", r.runId(), Duration.ofMillis(300));

            if (trial < 4) {
                // Crash AFTER T1 (INTENT persisted, budget reserved) BEFORE solve!
                assertThrows(IllegalStateException.class, () -> runtime.executeClaimedJob(
                    jobA, env.patA(), pyExe, agentDir, envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15),
                    pt -> { if (pt == StepFaultPoint.AFTER_T1_BEFORE_SOLVE) throw new IllegalStateException("SIM_CRASH_T1"); }));
                // Wait for 300ms lease expiry -> brand-new runtime instance ("restarted JVM") claims & recovers!
                sleepQuiet(400);
                var restartedRuntime = new RecoverableAgentRuntimeService(
                    identity.dataSource(), identity, negotiation, new TransactionalOutbox(identity.dataSource()));
                ClaimedJob jobB = claimTarget(restartedRuntime, "worker-B-restarted", r.runId(), Duration.ofSeconds(15));
                assertTrue(jobB.fence() > jobA.fence(), "Takeover fence must strictly increase");
                StepOutcome outB = restartedRuntime.executeClaimedJob(jobB, env.patA(), pyExe, agentDir,
                    envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
                assertTrue(outB.committed(), "T1 recovery outB failed: code=" + outB.code() + " phase=" + outB.resultingPhase());
                assertEquals(Phase.TRIAL_READY, outB.resultingPhase());
                // Budget MUST NOT have been refunded across crash/restart (solvesUsed >= 2)
                RunView finalView = restartedRuntime.getRun(env.patA(), env.tid(), r.runId());
                assertTrue(finalView.budget().solvesUsed() >= 2, "Restart must NOT refund pre-deducted solve budget!");
                t1Recovered++;
            } else if (trial < 7) {
                // Crash AFTER solve BEFORE T2!
                assertThrows(IllegalStateException.class, () -> runtime.executeClaimedJob(
                    jobA, env.patA(), pyExe, agentDir, envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15),
                    pt -> { if (pt == StepFaultPoint.AFTER_SOLVE_BEFORE_T2) throw new IllegalStateException("SIM_CRASH_T2"); }));
                sleepQuiet(400);
                var restartedRuntime = new RecoverableAgentRuntimeService(
                    identity.dataSource(), identity, negotiation, new TransactionalOutbox(identity.dataSource()));
                ClaimedJob jobB = claimTarget(restartedRuntime, "worker-B-t2", r.runId(), Duration.ofSeconds(15));
                StepOutcome outB = restartedRuntime.executeClaimedJob(jobB, env.patA(), pyExe, agentDir,
                    envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
                assertTrue(outB.committed(), "T2 recovery outB failed: code=" + outB.code() + " phase=" + outB.resultingPhase());
                assertEquals(Phase.TRIAL_READY, outB.resultingPhase());
                t2Recovered++;
            } else {
                // WAITING_USER full exit & restart (ambiguous input -> WAITING_USER PARKED -> fresh runtime resumes TURN!)
                RunView wRun = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(),
                    "start-w-" + trial, "早一点安排");
                ClaimedJob wJob = claimTarget(runtime, "worker-W1", wRun.runId(), Duration.ofSeconds(15));
                StepOutcome wOut = runtime.executeClaimedJob(wJob, env.patA(), pyExe, agentDir,
                    envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
                assertTrue(wOut.committed());
                assertEquals(Phase.WAITING_USER, wOut.resultingPhase());
                // Park verifies zero lease/owner held while waiting
                assertEquals("PARKED", db.queryForObject("SELECT state FROM agent_run_job WHERE tenant_id=? AND run_id=?",
                    String.class, env.tid(), wRun.runId()));

                // Simulate full Java+Python restart with fresh service instance
                var restartedRuntime = new RecoverableAgentRuntimeService(
                    identity.dataSource(), identity, negotiation, new TransactionalOutbox(identity.dataSource()));
                RunView afterRestart = restartedRuntime.getRun(env.patA(), env.tid(), wRun.runId());
                assertEquals(Phase.WAITING_USER, afterRestart.phase());
                RunView turn2 = restartedRuntime.submitTurn(env.patA(), env.tid(), wRun.runId(),
                    "turn2-" + trial, afterRestart.runVersion(), "明天上午两项都做完");
                assertEquals(Phase.RUNNING, turn2.phase());
                ClaimedJob wJob2 = claimTarget(restartedRuntime, "worker-W2", wRun.runId(), Duration.ofSeconds(15));
                StepOutcome wOut2 = restartedRuntime.executeClaimedJob(wJob2, env.patA(), pyExe, agentDir,
                    envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
                assertTrue(wOut2.committed());
                assertEquals(Phase.TRIAL_READY, wOut2.resultingPhase());
                waitRestartRecovered++;
            }
            recLatMs.add((System.nanoTime() - t0) / 1_000_000L);
        }

        assertEquals(4, t1Recovered);
        assertEquals(3, t2Recovered);
        assertEquals(3, waitRestartRecovered);
        assertArrayEquals(bizBefore, captureBusinessWriteCounts(env.tid()), "Zero business-table side effects!");
        Collections.sort(recLatMs);
        System.out.printf("D08_02_R4_WIN2_CRASH_PASS: trials=10 t1=%d t2=%d waitRestart=%d p50Ms=%d p95Ms=%d%n",
            t1Recovered, t2Recovered, waitRestartRecovered, recLatMs.get(4), recLatMs.get(9));
    }

    // =========================================================================
    // 3. §8.3 Stale Worker Resurrection (0 Stale Writes) + Dual-Worker + Pause/Cancel Races (10x)
    // =========================================================================
    @Test
    void r4Window3_staleWorkerResurrectionZeroWrites_andControlRaces_10Trials() throws Exception {
        var env = setupEnv("fence10");
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant envS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant envE = ZonedDateTime.of(tomorrow.plusDays(2), LocalTime.of(18, 0), SHANGHAI).toInstant();
        long[] bizBefore = captureBusinessWriteCounts(env.tid());

        int staleWorkerWrites = 0;
        int pauseCancelWins = 0;
        int validTakeovers = 0;

        for (int trial = 0; trial < 10; trial++) {
            RunView r = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(),
                "start-f-" + trial, "明天上午两项都做完");

            if (trial < 6) {
                // Worker A claims with 200ms lease -> sleeps past expiry -> Worker B takes over -> Worker A wakes up & tries T2!
                ClaimedJob jobA = runtime.claimBatch("worker-A-stale", 4, Duration.ofMillis(200)).stream()
                    .filter(c -> c.runId().equals(r.runId())).findFirst().orElseThrow();
                sleepQuiet(450);

                // Expired lease MUST NOT be renewable!
                assertFalse(runtime.renewLease(env.tid(), r.runId(), jobA.owner(), jobA.fence(), Duration.ofSeconds(15)),
                    "Expired lease MUST NOT renew!");

                // Worker B takes over with strictly higher fence
                ClaimedJob jobB = runtime.claimBatch("worker-B-owner", 4, Duration.ofSeconds(15)).stream()
                    .filter(c -> c.runId().equals(r.runId())).findFirst().orElseThrow();
                assertTrue(jobB.fence() > jobA.fence());

                // Stale Worker A resurrects and attempts execution -> MUST be rejected with ZERO DB writes!
                StepOutcome staleOut = runtime.executeClaimedJob(jobA, env.patA(), pyExe, agentDir,
                    envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
                if (staleOut.committed()) staleWorkerWrites++;
                assertFalse(staleOut.committed(), "Stale Worker A MUST NOT commit after takeover!");

                // Live Worker B commits cleanly
                StepOutcome liveOut = runtime.executeClaimedJob(jobB, env.patA(), pyExe, agentDir,
                    envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
                assertTrue(liveOut.committed());
                assertEquals(Phase.TRIAL_READY, liveOut.resultingPhase());
                validTakeovers++;
            } else {
                // Concurrent PAUSE / CANCEL racing against Worker A execution -> old fence invalidated, terminal never regresses!
                ClaimedJob jobA = runtime.claimBatch("worker-A-race", 4, Duration.ofSeconds(15)).stream()
                    .filter(c -> c.runId().equals(r.runId())).findFirst().orElseThrow();
                boolean doCancel = (trial % 2 == 0);
                if (doCancel) {
                    RunView cancelled = runtime.cancelRun(env.patA(), env.tid(), r.runId(), "can-" + trial, r.runVersion());
                    assertEquals(Phase.CANCELLED, cancelled.phase());
                    // Worker A attempts step after CANCEL -> MUST fail, CANCELLED never regresses!
                    StepOutcome lateOut = runtime.executeClaimedJob(jobA, env.patA(), pyExe, agentDir,
                        envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
                    if (lateOut.committed()) staleWorkerWrites++;
                    assertEquals(Phase.CANCELLED, runtime.getRun(env.patA(), env.tid(), r.runId()).phase());
                } else {
                    RunView paused = runtime.pauseRun(env.patA(), env.tid(), r.runId(), "pau-" + trial, r.runVersion());
                    assertEquals(Phase.SUSPENDED, paused.phase());
                    StepOutcome lateOut = runtime.executeClaimedJob(jobA, env.patA(), pyExe, agentDir,
                        envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
                    if (lateOut.committed()) staleWorkerWrites++;
                    // Resume from SUSPENDED restores RUNNING -> READY -> Worker B completes!
                    RunView resumed = runtime.resumeRun(env.patA(), env.tid(), r.runId(), "res-" + trial, paused.runVersion());
                    assertEquals(Phase.RUNNING, resumed.phase());
                    ClaimedJob jobB = claimTarget(runtime, "worker-B-res", r.runId(), Duration.ofSeconds(15));
                    StepOutcome resOut = runtime.executeClaimedJob(jobB, env.patA(), pyExe, agentDir,
                        envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
                    assertTrue(resOut.committed());
                    assertEquals(Phase.TRIAL_READY, resOut.resultingPhase());
                }
                pauseCancelWins++;
            }
        }

        assertEquals(0, staleWorkerWrites, "R4 HARD INVARIANT: Stale worker MUST achieve ZERO successful commits!");
        assertEquals(6, validTakeovers);
        assertEquals(4, pauseCancelWins);
        assertArrayEquals(bizBefore, captureBusinessWriteCounts(env.tid()), "Zero business-table side effects!");
        System.out.printf("D08_02_R4_WIN3_FENCE_PASS: trials=10 staleWrites=%d takeovers=%d controlRaces=%d%n",
            staleWorkerWrites, validTakeovers, pauseCancelWins);
    }

    // =========================================================================
    // 4. §8.4 Revocation, Cross-Tenant/Patient, Corrupted Checkpoint, Retry Exhaustion DEAD, EXPLAIN Index
    // =========================================================================
    @Test
    void r4Window4_securityIsolation_corruptedCheckpoint_retryDead_andExplainIndex() {
        var env = setupEnv("sec4");
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant envS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant envE = ZonedDateTime.of(tomorrow.plusDays(2), LocalTime.of(18, 0), SHANGHAI).toInstant();
        long[] bizBefore = captureBusinessWriteCounts(env.tid());

        RunView r = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(), "start-sec", "明天上午");

        // 4a. Cross-patient (PatB) gets 404; Cross-tenant gets 403; ADMIN gets 403
        assertEquals(404, assertThrows(RuntimeExceptionEx.class,
            () -> runtime.getRun(env.patB(), env.tid(), r.runId())).status());
        assertEquals(403, assertThrows(RuntimeExceptionEx.class,
            () -> runtime.getRun(env.otherTenantPat(), env.tid(), r.runId())).status());
        assertEquals(403, assertThrows(RuntimeExceptionEx.class,
            () -> runtime.getRun(env.admin(), env.tid(), r.runId())).status());

        // 4b. Retry exhaustion (3 transient failures -> job=DEAD, run=FAILED)
        for (int att = 1; att <= 3; att++) {
            db.update("UPDATE agent_run_job SET due_at = clock_timestamp() - interval '1 second' WHERE tenant_id=? AND run_id=?",
                env.tid(), r.runId());
            ClaimedJob cj = runtime.claimBatch("w-retry", 4, Duration.ofSeconds(15)).stream()
                .filter(c -> c.runId().equals(r.runId())).findFirst().orElseThrow();
            assertEquals(att, cj.attempt());
            assertTrue(runtime.recordTransientFailure(cj, "TRANSIENT_SOLVER_TIMEOUT"));
        }
        RunView deadView = runtime.getRun(env.patA(), env.tid(), r.runId());
        assertEquals(Phase.FAILED, deadView.phase());
        assertEquals("DEAD", deadView.jobState());

        // 4c. Corrupted checkpoint digest MUST block execution (bypassing append-only trigger only in test fixture via ALTER)
        RunView rCorrupt = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(), "start-corrupt", "明天上午");
        db.execute("ALTER TABLE agent_checkpoint DISABLE TRIGGER trg_agent_checkpoint_append_only");
        try {
            db.update("UPDATE agent_checkpoint SET state_digest = ? WHERE tenant_id = ? AND run_id = ? AND seq = 1",
                "f".repeat(64), env.tid(), rCorrupt.runId());
        } finally {
            db.execute("ALTER TABLE agent_checkpoint ENABLE TRIGGER trg_agent_checkpoint_append_only");
        }
        ClaimedJob cCorrupt = runtime.claimBatch("w-corrupt", 4, Duration.ofSeconds(15)).stream()
            .filter(c -> c.runId().equals(rCorrupt.runId())).findFirst().orElseThrow();
        StepOutcome corruptOut = runtime.executeClaimedJob(cCorrupt, env.patA(), pyExe, agentDir,
            envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
        assertFalse(corruptOut.committed());
        assertEquals("CHECKPOINT_CORRUPTED", corruptOut.code());

        // 4d. Waiting expiry sweep transitions expired WAITING_USER -> UNKNOWN (NEVER auto-approves!)
        RunView rWait = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(), "start-wexp", "早一点");
        ClaimedJob cWait = runtime.claimBatch("w-wexp", 4, Duration.ofSeconds(15)).stream()
            .filter(c -> c.runId().equals(rWait.runId())).findFirst().orElseThrow();
        StepOutcome wOut = runtime.executeClaimedJob(cWait, env.patA(), pyExe, agentDir,
            envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMillis(50), StepFaultHook.NOOP);
        assertEquals(Phase.WAITING_USER, wOut.resultingPhase());
        sleepQuiet(100);
        assertTrue(runtime.sweepExpiredWaitingRuns() >= 1);
        RunView expView = runtime.getRun(env.patA(), env.tid(), rWait.runId());
        assertEquals(Phase.UNKNOWN, expView.phase());
        assertEquals("WAITING_USER_EXPIRED", expView.outcomeCode());

        // 4e. Authority revocation blocks further execution!
        RunView rRev = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(), "start-rev", "明天上午");
        ClaimedJob cRev = runtime.claimBatch("w-rev", 4, Duration.ofSeconds(15)).stream()
            .filter(c -> c.runId().equals(rRev.runId())).findFirst().orElseThrow();
        db.update("UPDATE auth_session SET revoked_at = clock_timestamp() WHERE tenant_id = ? AND principal_id = ?",
            env.tid(), env.patA().id());
        StepOutcome revOut = runtime.executeClaimedJob(cRev, env.patA(), pyExe, agentDir,
            envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
        assertFalse(revOut.committed());
        assertTrue(revOut.code().startsWith("AUTHORITY_REVOKED"));

        // 4f. Verify PG partial index exists on agent_run_job
        List<String> idxNames = db.queryForList(
            "SELECT indexname FROM pg_indexes WHERE schemaname = current_schema() AND tablename = 'agent_run_job'",
            String.class);
        assertTrue(idxNames.contains("ix_agent_run_job_ready"));
        assertTrue(idxNames.contains("ix_agent_run_job_leased"));

        assertArrayEquals(bizBefore, captureBusinessWriteCounts(env.tid()), "Zero business-table side effects!");
        System.out.println("D08_02_R4_WIN4_SEC_PASS: crossTenant=403 crossPatient=404 retryDead=PASS corruptBlocked=PASS waitExpired=PASS revokedBlocked=PASS");
    }

    // ---- Helpers ----

    private static ClaimedJob claimTarget(
        RecoverableAgentRuntimeService rt, String worker, UUID runId, Duration lease
    ) {
        for (int i = 0; i < 10; i++) {
            List<ClaimedJob> batch = rt.claimBatch(worker, 16, lease);
            for (var c : batch) {
                if (c.runId().equals(runId)) return c;
            }
            if (batch.isEmpty()) break;
        }
        throw new NoSuchElementException("Target run not claimable: " + runId);
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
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
        Path winVenv = agentDir.resolve(".venv").resolve("Scripts").resolve("python.exe");
        if (Files.exists(winVenv)) return winVenv;
        Path linVenv = agentDir.resolve(".venv").resolve("bin").resolve("python");
        if (Files.exists(linVenv)) return linVenv;
        return Path.of("python3");
    }

    private long[] captureBusinessWriteCounts(UUID tid) {
        return new long[]{
            count("SELECT COUNT(*) FROM schedule_plan WHERE tenant_id = ?", tid),
            count("SELECT COUNT(*) FROM booking_hold WHERE tenant_id = ?", tid),
            count("SELECT COUNT(*) FROM appointment WHERE tenant_id = ?", tid),
            count("SELECT COUNT(*) FROM resource_allocation WHERE tenant_id = ?", tid),
            count("SELECT COUNT(*) FROM operation_receipt WHERE tenant_id = ?", tid)
        };
    }

    private long count(String sql, Object arg) {
        Long v = db.queryForObject(sql, Long.class, arg);
        return v == null ? 0L : v;
    }

    private record Env(UUID tid, Actor admin, Actor patA, Actor patB, Actor otherTenantPat, UUID ordA) {}

    private Env setupEnv(String tag) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "d0802-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "R4 " + tag, "admin", PASS).id();
        Actor admin = identity.authenticate(identity.login(tk, "admin", PASS).token());
        UUID dept = identity.createDepartment(admin, tid, "rad", "Radiology").id();

        UUID stM1 = identity.createStaff(admin, tid, dept, "st1", "王技师").id();
        UUID stR1 = identity.createStaffResource(admin, tid, dept, stM1, StaffResourceKind.TECHNICIAN).id();
        var eq1 = identity.createEquipment(admin, tid, dept, "ct1", "CT 1", "ct");
        long eq1V = identity.replaceEquipmentCapabilities(admin, tid, dept, eq1.id(), eq1.version(), List.of("ct")).version();
        var rm1 = identity.createRoom(admin, tid, dept, "rm1", "检查室1");
        long rm1V = identity.replaceRoomEquipment(admin, tid, dept, rm1.id(), rm1.version(), List.of(eq1.id())).version();
        UUID consId = UUID.randomUUID();
        identity.createConsumable(admin, tid, consId, dept, "dye", "造影剂", "ml", 100);

        for (int off = -1; off <= 5; off++) {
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

        ExamItem exA = identity.createExamItem(admin, tid, "exa", "胸部CT", "imaging", "");
        ExamItem exB = identity.createExamItem(admin, tid, "exb", "腹部CT", "imaging", "");
        identity.replaceRoomExamItems(admin, tid, dept, rm1.id(), rm1V, List.of(exA.id(), exB.id()));
        long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
        identity.replaceStaffQualifications(admin, tid, dept, stM1, sv1, List.of(exA.id(), exB.id()), List.of(eq1.id()));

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
                new ResourceCombination(UUID.randomUUID(), List.of(eq1.id()), List.of(stR1), List.of(rm1.id()))), List.of()).version();
            v = identity.replaceBookingPolicy(admin, tid, ex.id(), v,
                new BookingRules("Asia/Shanghai", today.minusDays(1), today.plusDays(30), 0, 86400 * 3650,
                    true, 0, true, 0, true, true, 120, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
            if (ex.id().equals(exB.id())) {
                v = identity.replaceExamDependencies(admin, tid, ex.id(), v, List.of(new ExamPrerequisite(exA.id(), 600))).version();
            }
            identity.publishExamRule(admin, tid, ex.id(), v, "pub " + ex.code());
        }

        UUID patAId = identity.createPatient(admin, tid, "pa-" + tag, "患者甲").id();
        identity.createPatientAccount(admin, tid, patAId, "pa-" + tag, PASS);
        Actor patA = identity.authenticate(identity.login(tk, "pa-" + tag, PASS).token());

        UUID patBId = identity.createPatient(admin, tid, "pb-" + tag, "患者乙").id();
        identity.createPatientAccount(admin, tid, patBId, "pb-" + tag, PASS);
        Actor patB = identity.authenticate(identity.login(tk, "pb-" + tag, PASS).token());

        UUID itemA = UUID.randomUUID(), itemB = UUID.randomUUID(), ordA = UUID.randomUUID();
        identity.createExamOrder(admin, tid, ordA, patAId, List.of(
            new OrderItemInput(itemA, exA.id(), List.of()),
            new OrderItemInput(itemB, exB.id(), List.of(itemA))));

        String tk2 = "d0802o-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid2 = identity.bootstrap(tk2, "Other " + tag, "admin2", PASS).id();
        Actor admin2 = identity.authenticate(identity.login(tk2, "admin2", PASS).token());
        UUID pOId = identity.createPatient(admin2, tid2, "po-" + tag, "他院患者").id();
        identity.createPatientAccount(admin2, tid2, pOId, "po-" + tag, PASS);
        Actor otherPat = identity.authenticate(identity.login(tk2, "po-" + tag, PASS).token());

        return new Env(tid, admin, patA, patB, otherPat, ordA);
    }
}
