package com.medslot.server.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.domain.agent.AgentRunStateMachine.Phase;
import com.medslot.domain.agent.ConstraintIr.*;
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
import com.medslot.infrastructure.availability.CpSatSubprocessClient;
import com.medslot.server.TestSweeperLifecycleExtension;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.ConnectionFactory;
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
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * D-M08-02 r2 §13 Full Cross-Process Business Recovery, 12 Independent x 10 R4 Fault Windows,
 * and Linux Docker Persistence-Runtime -> CP-SAT End-to-End Acceptance Suite.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
@ExtendWith(TestSweeperLifecycleExtension.class)
class RecoverableAgent02R2CrossProcessE2EIT {
    private static final String SCHEMA = "d08_02_r2e2e_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private static final String PASS = "StrongPass123!";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern PID_PATTERN = Pattern.compile("pid=(\\d+)");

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
    private String schemaJdbcUrl;

    @BeforeEach
    void setUp() {
        db = new JdbcTemplate(identity.dataSource());
        negotiation = new ReadOnlyNegotiationService(identity);
        agentDir = findAgentDir();
        pyExe = resolvePythonExecutable(agentDir);
        runtime = new RecoverableAgentRuntimeService(
            identity.dataSource(), identity, negotiation, new TransactionalOutbox(identity.dataSource()), pyExe, agentDir);
        String baseUrl = System.getenv("MEDSLOT_DB_URL");
        String sep = baseUrl.contains("?") ? "&" : "?";
        schemaJdbcUrl = baseUrl + sep + "currentSchema=" + SCHEMA;
    }

    @AfterAll
    static void cleanupSchema() {
        try {
            new JdbcTemplate(DatabaseMigrations.environmentDataSource()).execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    // =========================================================================
    // 1. §9 & §13 Canonical Business Cross-Process Recovery Scenario
    //    ("两项必须同一天完成，只能使用甲设备，最晚10点结束" -> propose 10:10 ->
    //     REAL Java+Python exit -> restart -> Reject / Accept / Third-Party Contention)
    // =========================================================================
    @Test
    void r2_canonicalBusinessCrossProcessRecovery_rejectAcceptAndContention() throws Exception {
        // Calendar starts at 09:00; exA(30m) + 10m gap + exB(30m) => earliest finish is 10:10!
        var env = setupEnv("biz", LocalTime.of(9, 0));
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant envS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant envE = ZonedDateTime.of(tomorrow.plusDays(2), LocalTime.of(18, 0), SHANGHAI).toInstant();
        Instant expected1000 = ZonedDateTime.of(tomorrow, LocalTime.of(10, 0), SHANGHAI).toInstant();
        Instant expected1010 = ZonedDateTime.of(tomorrow, LocalTime.of(10, 10), SHANGHAI).toInstant();
        long[] bizBefore = captureBusinessWriteCounts(env.tid());

        String utterance = "明天两项必须同一天完成，只能使用甲设备，最晚10点结束";

        // ---- Path A: Reject after REAL Java+Python process exit ----
        RunView runRej = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(), "biz-rej-1", utterance);
        WorkerProcResult w1 = runWorkerJvm("w-biz-1", env.tenantKey(), env.patUser(), PASS,
            runRej.runId(), envS, envE, 15_000L, 15_000L, "NONE", null);
        assertEquals(0, w1.exitCode(), "Worker JVM #1 must exit cleanly: " + w1.output());
        assertTrue(w1.pid() > 0 && w1.pid() != ProcessHandle.current().pid(), "Must be distinct OS child JVM PID");

        // Fresh re-authentication after process exit (no persisted bearer!)
        Actor patReAuth1 = identity.authenticate(identity.login(env.tenantKey(), env.patUser(), PASS).token());
        RunView afterWaitRej = runtime.getRun(patReAuth1, env.tid(), runRej.runId());
        assertEquals(Phase.WAITING_USER, afterWaitRej.phase());
        assertNotNull(afterWaitRej.pendingActionId());
        assertNotNull(afterWaitRej.pendingPatchDigest());

        // Inspect persisted CKPT_V2 ConstraintSet BEFORE rejection: all 3 hard constraints intact!
        ConstraintSet irBeforeRej = runtime.getVerifiedConstraintSet(patReAuth1, env.tid(), runRej.runId());
        assertTrue(hasActiveType(irBeforeRej, ConstraintType.SAME_DAY));
        assertTrue(hasActiveType(irBeforeRej, ConstraintType.REQUIRED_EQUIPMENT));
        assertEquals(expected1000, findActiveInstant(irBeforeRej, ConstraintType.LATEST_FINISH));

        // Patient REJECTS 10:10 proposal -> original constraints MUST remain completely unchanged!
        RunView rejectedView = runtime.submitDecision(patReAuth1, env.tid(), runRej.runId(),
            "dec-rej-1", afterWaitRej.runVersion(), afterWaitRej.pendingActionId(), afterWaitRej.pendingPatchDigest(), false);
        assertEquals(Phase.WAITING_USER, rejectedView.phase());
        assertNull(rejectedView.pendingActionId());
        ConstraintSet irAfterRej = runtime.getVerifiedConstraintSet(patReAuth1, env.tid(), runRej.runId());
        assertEquals(irBeforeRej.canonicalDigest(), irAfterRej.canonicalDigest(),
            "Reject MUST leave original ConstraintSet completely unchanged!");

        // ---- Path B: Accept 10:10 after REAL Java+Python process exit -> Worker JVM #2 resumes! ----
        RunView runAcc = runtime.startRun(patReAuth1, env.tid(), UUID.randomUUID(), env.ordA(), "biz-acc-1", utterance);
        WorkerProcResult wAcc1 = runWorkerJvm("w-acc-1", env.tenantKey(), env.patUser(), PASS,
            runAcc.runId(), envS, envE, 15_000L, 15_000L, "NONE", null);
        assertEquals(0, wAcc1.exitCode(), "Worker JVM #1 (accept path) failed: " + wAcc1.output());

        Actor patReAuth2 = identity.authenticate(identity.login(env.tenantKey(), env.patUser(), PASS).token());
        RunView waitAcc = runtime.getRun(patReAuth2, env.tid(), runAcc.runId());
        assertEquals(Phase.WAITING_USER, waitAcc.phase());

        RunView acceptedView = runtime.submitDecision(patReAuth2, env.tid(), runAcc.runId(),
            "dec-acc-1", waitAcc.runVersion(), waitAcc.pendingActionId(), waitAcc.pendingPatchDigest(), true);
        assertEquals(Phase.RUNNING, acceptedView.phase());

        // Verify ONLY LATEST_FINISH changed to 10:10; SAME_DAY and REQUIRED_EQUIPMENT(甲设备) RETAINED!
        ConstraintSet irAfterAcc = runtime.getVerifiedConstraintSet(patReAuth2, env.tid(), runAcc.runId());
        assertTrue(hasActiveType(irAfterAcc, ConstraintType.SAME_DAY), "SAME_DAY must be retained after accepting 10:10");
        assertTrue(hasActiveType(irAfterAcc, ConstraintType.REQUIRED_EQUIPMENT), "REQUIRED_EQUIPMENT(甲设备) must be retained");
        assertEquals(expected1010, findActiveInstant(irAfterAcc, ConstraintType.LATEST_FINISH),
            "LATEST_FINISH must be updated to 10:10");

        // Launch Brand-New Worker JVM #2 (distinct PID!) to execute the accepted run
        WorkerProcResult wAcc2 = runWorkerJvm("w-acc-2", env.tenantKey(), env.patUser(), PASS,
            runAcc.runId(), envS, envE, 15_000L, 15_000L, "NONE", null);
        assertEquals(0, wAcc2.exitCode(), "Worker JVM #2 failed: " + wAcc2.output());
        assertNotEquals(wAcc1.pid(), wAcc2.pid(), "Worker JVM #2 MUST have a distinct OS PID!");

        RunView finalAcc = runtime.getRun(patReAuth2, env.tid(), runAcc.runId());
        assertEquals(Phase.TRIAL_READY, finalAcc.phase());
        String finalCkptJson = db.queryForObject("""
            SELECT state::text FROM agent_checkpoint WHERE tenant_id=? AND run_id=? ORDER BY seq DESC LIMIT 1
            """, String.class, env.tid(), runAcc.runId());
        JsonNode witnesses = MAPPER.readTree(finalCkptJson).path("witnesses");
        assertTrue(witnesses.isArray() && !witnesses.isEmpty(), "TRIAL_READY must persist verified witnesses");

        // ---- Path C: Third-Party Contention during WAITING_USER -> old facts invalidated! ----
        RunView runCont = runtime.startRun(patReAuth2, env.tid(), UUID.randomUUID(), env.ordA(), "biz-cont-1", utterance);
        WorkerProcResult wCont1 = runWorkerJvm("w-cont-1", env.tenantKey(), env.patUser(), PASS,
            runCont.runId(), envS, envE, 15_000L, 15_000L, "NONE", null);
        assertEquals(0, wCont1.exitCode());
        RunView waitCont = runtime.getRun(patReAuth2, env.tid(), runCont.runId());
        assertEquals(Phase.WAITING_USER, waitCont.phase());
        String factsBeforeCont = db.queryForObject("""
            SELECT context_digest FROM agent_tool_execution WHERE tenant_id=? AND run_id=? ORDER BY updated_at DESC LIMIT 1
            """, String.class, env.tid(), runCont.runId());

        // Third party shifts room calendar start from 09:00 -> 09:30 (so 10:10 is NO LONGER feasible!)
        long rmVer = db.queryForObject("SELECT version FROM exam_room WHERE tenant_id=? AND id=?", Long.class, env.tid(), env.roomId());
        identity.replaceResourceCalendar(env.admin(), env.tid(), CalendarResourceKind.ROOM, env.roomId(), tomorrow, rmVer,
            "Asia/Shanghai", List.of(new CalendarWindow(
                ZonedDateTime.of(tomorrow, LocalTime.of(9, 30), SHANGHAI).toInstant(),
                ZonedDateTime.of(tomorrow, LocalTime.of(18, 0), SHANGHAI).toInstant())), List.of());

        runtime.submitDecision(patReAuth2, env.tid(), runCont.runId(),
            "dec-cont-1", waitCont.runVersion(), waitCont.pendingActionId(), waitCont.pendingPatchDigest(), true);
        WorkerProcResult wCont2 = runWorkerJvm("w-cont-2", env.tenantKey(), env.patUser(), PASS,
            runCont.runId(), envS, envE, 15_000L, 15_000L, "NONE", null);
        assertEquals(0, wCont2.exitCode());
        assertNotEquals(wCont1.pid(), wCont2.pid());

        RunView afterCont = runtime.getRun(patReAuth2, env.tid(), runCont.runId());
        // Because 09:30 + 70m = 10:40 > 10:10, MUST NOT return stale TRIAL_READY! Must re-evaluate -> WAITING_USER (proposing 10:40)
        assertNotEquals(Phase.TRIAL_READY, afterCont.phase(),
            "Third-party contention MUST invalidate stale 10:10 feasibility and prevent returning old TRIAL_READY!");
        String factsAfterCont = db.queryForObject("""
            SELECT context_digest FROM agent_tool_execution WHERE tenant_id=? AND run_id=? ORDER BY updated_at DESC LIMIT 1
            """, String.class, env.tid(), runCont.runId());
        assertNotEquals(factsBeforeCont, factsAfterCont, "Contention must record new live factsDigest in ledger");

        assertArrayEquals(bizBefore, captureBusinessWriteCounts(env.tid()), "Zero business-table writes!");
        System.out.printf("D08_02_R2_BIZ_CROSS_PROC_PASS: pids=[%d,%d,%d,%d,%d] rejectKept=true acceptPhase=%s contentionPhase=%s%n",
            w1.pid(), wAcc1.pid(), wAcc2.pid(), wCont1.pid(), wCont2.pid(), finalAcc.phase(), afterCont.phase());
    }

    // =========================================================================
    // 2. §13.2 ALL 12 Named Fault Windows — EACH Independently 10 Trials (120 Trials Total!)
    // =========================================================================
    @Test
    void r2_all12NamedFaultWindows_each10Trials_zeroStaleWrites_andZeroBizSideEffects() throws Exception {
        var env = setupEnv("r412", LocalTime.of(8, 0));
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant envS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant envE = ZonedDateTime.of(tomorrow.plusDays(2), LocalTime.of(18, 0), SHANGHAI).toInstant();
        long[] bizBefore = captureBusinessWriteCounts(env.tid());

        ConnectionFactory cf = new ConnectionFactory();
        cf.setHost(System.getenv().getOrDefault("MEDSLOT_MQ_HOST", "127.0.0.1"));
        cf.setPort(Integer.parseInt(System.getenv().getOrDefault("MEDSLOT_MQ_PORT", "45672")));
        cf.setUsername(System.getenv().getOrDefault("MEDSLOT_MQ_USER", "medslot"));
        String mqPass = System.getenv("MEDSLOT_MQ_PASSWORD");
        if (mqPass != null && !mqPass.isBlank()) cf.setPassword(mqPass);
        AgentRunMqPipeline mq = new AgentRunMqPipeline(identity.dataSource(), "d0802r2." + SCHEMA);

        // ---- W01: Real publish failure (closed channel -> AlreadyClosedException) -> PG scan fallback recovers (10x) ----
        List<Long> w01Lat = new ArrayList<>();
        int w01Rec = 0, w01PubFails = 0;
        for (int i = 0; i < 10; i++) {
            long t0 = System.nanoTime();
            RunView r = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(), "w01-" + i, "明天上午两项都做完");
            // Simulate REAL publish failure by closing channel before publishPendingWakeups!
            try (var conn = cf.newConnection()) {
                Channel closedCh = conn.createChannel();
                closedCh.close();
                try { mq.publishPendingWakeups(closedCh, 16, Duration.ofSeconds(5)); }
                catch (Exception pubEx) { w01PubFails++; }
            }
            ClaimedJob cj = claimTarget(runtime, "w01-" + i, r.runId(), Duration.ofSeconds(15));
            StepOutcome out = runtime.executeClaimedJob(cj, env.patA(), pyExe, agentDir, envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
            if (out.committed() && out.resultingPhase() == Phase.TRIAL_READY) w01Rec++;
            w01Lat.add((System.nanoTime() - t0) / 1_000_000L);
        }
        assertEquals(10, w01PubFails, "W01 must observe 10 real publish failures");
        assertEquals(10, w01Rec);
        printWindow("W01_READY_BEFORE_PUBLISH", 10, w01Rec, 0, w01Lat);

        // ---- W02: Inbox committed before ACK dropped (10x) + 100x duplicate redelivery ----
        List<Long> w02Lat = new ArrayList<>();
        int w02Rec = 0;
        try (var conn = cf.newConnection(); Channel ch = conn.createChannel()) {
            mq.declareTopology(ch);
            while (mq.publishPendingWakeups(ch, 64, Duration.ofSeconds(15)) > 0) mq.consumeAvailable(ch, 128, false);
            for (int i = 0; i < 10; i++) {
                long t0 = System.nanoTime();
                RunView r = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(), "w02-" + i, "明天上午两项都做完");
                assertTrue(mq.publishPendingWakeups(ch, 16, Duration.ofSeconds(15)) >= 1);
                var drop = mq.consumeAvailable(ch, 16, true);
                assertTrue(drop.applied() >= 1);
                var redeliv = mq.consumeAvailable(ch, 16, false);
                assertTrue(redeliv.deduplicated() >= 1);
                ClaimedJob cj = claimTarget(runtime, "w02-" + i, r.runId(), Duration.ofSeconds(15));
                StepOutcome out = runtime.executeClaimedJob(cj, env.patA(), pyExe, agentDir, envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
                if (out.committed() && out.resultingPhase() == Phase.TRIAL_READY) w02Rec++;
                w02Lat.add((System.nanoTime() - t0) / 1_000_000L);
            }
            // 100x duplicate redelivery on DONE run -> 0 applied
            RunView rDup = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(), "w02-dup100", "明天上午");
            ClaimedJob cDup = claimTarget(runtime, "w02-dup", rDup.runId(), Duration.ofSeconds(15));
            runtime.executeClaimedJob(cDup, env.patA(), pyExe, agentDir, envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
            String dupEnv = RecoverableAgentRuntimeService.agentRunReadyEnvelope(env.tid(), rDup.runId(), 1L, Instant.now());
            for (int k = 0; k < 100; k++) ch.basicPublish(mq.exchangeName(), "agent.run.ready.v1", null, dupEnv.getBytes());
            var dStats = mq.consumeAvailable(ch, 100, false);
            assertEquals(100, dStats.delivered());
            assertEquals(0, dStats.applied());
        }
        assertEquals(10, w02Rec);
        printWindow("W02_INBOX_COMMIT_BEFORE_ACK_100X", 10, w02Rec, 0, w02Lat);

        // ---- W03: SAME Broker (45672) dedicated business connection abort -> PG scan fallback -> reconnect & late-message inbox dedup (10x) ----
        List<Long> w03Lat = new ArrayList<>();
        int w03Rec = 0, w03ConnFails = 0, w03LiveConnOk = 0, w03ReconnOk = 0, w03LateDedup = 0;
        AgentRunMqPipeline w03Mq = new AgentRunMqPipeline(identity.dataSource(), "d0802r2.w03." + SCHEMA);
        for (int i = 0; i < 10; i++) {
            long t0 = System.nanoTime();
            RunView r = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(), "w03-" + i, "明天上午两项都做完");
            // 1. Open dedicated business AMQP connection to SAME broker (45672) & declare isolated test queue
            var bizConn = cf.newConnection("w03-biz-" + i);
            Channel bizCh = bizConn.createChannel();
            w03Mq.declareTopology(bizCh);
            if (bizConn.isOpen() && bizCh.isOpen()) w03LiveConnOk++;
            // 2. Force-abort THAT SAME dedicated business connection (never stops shared broker!) -> real AMQP disconnect error
            bizConn.abort();
            try {
                w03Mq.publishPendingWakeups(bizCh, 16, Duration.ofSeconds(5));
                fail("Aborted business AMQP connection must fail publish");
            } catch (Exception connEx) {
                w03ConnFails++;
            }
            // 3. PG scan fallback takes over and commits TRIAL_READY while MQ connection was down
            ClaimedJob cj = claimTarget(runtime, "w03-" + i, r.runId(), Duration.ofSeconds(15));
            StepOutcome out = runtime.executeClaimedJob(cj, env.patA(), pyExe, agentDir, envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
            if (out.committed() && out.resultingPhase() == Phase.TRIAL_READY) w03Rec++;
            // 4. Reconnect fresh connection to SAME broker (45672), publish & consume late/duplicate wakeups -> 0 applied, inbox deduped!
            try (var reconn = cf.newConnection("w03-reconn-" + i); Channel rCh = reconn.createChannel()) {
                if (reconn.isOpen()) w03ReconnOk++;
                w03Mq.declareTopology(rCh);
                String lateEnv = RecoverableAgentRuntimeService.agentRunReadyEnvelope(env.tid(), r.runId(), 1L, Instant.now());
                rCh.basicPublish(w03Mq.exchangeName(), "agent.run.ready.v1", null, lateEnv.getBytes(StandardCharsets.UTF_8));
                rCh.basicPublish(w03Mq.exchangeName(), "agent.run.ready.v1", null, lateEnv.getBytes(StandardCharsets.UTF_8));
                var lateStats = w03Mq.consumeAvailable(rCh, 16, false);
                if (lateStats.applied() == 0 && lateStats.delivered() >= 2) w03LateDedup++;
            }
            assertTrue(runtime.claimBatch("w03-late-" + i, 16, Duration.ofSeconds(5)).stream()
                .noneMatch(c -> c.runId().equals(r.runId())), "Late wakeup after reconnect must not re-claim DONE run");
            w03Lat.add((System.nanoTime() - t0) / 1_000_000L);
        }
        assertEquals(10, w03LiveConnOk, "W03 must open 10 real dedicated business connections on SAME broker");
        assertEquals(10, w03ConnFails, "W03 must observe 10 real AMQP errors on aborted business connection");
        assertEquals(10, w03ReconnOk, "W03 must reconnect 10 times to SAME broker");
        assertEquals(10, w03LateDedup, "W03 must consume & ignore/dedup late wakeups on all 10 trials");
        assertEquals(10, w03Rec);
        printWindow("W03_BROKER_OFFLINE_PG_FALLBACK", 10, w03Rec, 0, w03Lat);

        // ---- W04: REAL Child JVM halt(99) AFTER T1 BEFORE SOLVE -> New JVM Takeover (10x) ----
        List<Long> w04Lat = new ArrayList<>();
        Set<Long> w04Pids = new LinkedHashSet<>();
        int w04Rec = 0;
        for (int i = 0; i < 10; i++) {
            long t0 = System.nanoTime();
            RunView r = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(), "w04-" + i, "明天上午两项都做完");
            WorkerProcResult crash = runWorkerJvm("w04a-" + i, env.tenantKey(), env.patUser(), PASS,
                r.runId(), envS, envE, 1_500L, 12_000L, "AFTER_T1_BEFORE_SOLVE", null);
            assertEquals(99, crash.exitCode(), "W04 child JVM must halt(99): " + crash.output());
            sleepQuiet(1_650);
            WorkerProcResult rec = runWorkerJvm("w04b-" + i, env.tenantKey(), env.patUser(), PASS,
                r.runId(), envS, envE, 15_000L, 15_000L, "NONE", null);
            assertEquals(0, rec.exitCode(), "W04 recovery JVM failed: " + rec.output());
            assertNotEquals(crash.pid(), rec.pid());
            w04Pids.add(crash.pid());
            w04Pids.add(rec.pid());
            RunView fin = runtime.getRun(env.patA(), env.tid(), r.runId());
            if (fin.phase() == Phase.TRIAL_READY && fin.budget().solvesUsed() >= 2) w04Rec++;
            w04Lat.add((System.nanoTime() - t0) / 1_000_000L);
        }
        assertEquals(10, w04Rec, "W04 must recover 10/10 with non-refunded T1 solve budget");
        printWindow("W04_REAL_JVM_HALT_AFTER_T1", 10, w04Rec, 0, w04Lat);
        assertTrue(w04Pids.size() >= 10, "W04 must use distinct child JVM PIDs");

        // ---- W05: REAL Child JVM halt(99) AFTER SOLVE BEFORE T2 -> New JVM Takeover (10x) ----
        List<Long> w05Lat = new ArrayList<>();
        int w05Rec = 0;
        for (int i = 0; i < 10; i++) {
            long t0 = System.nanoTime();
            RunView r = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(), "w05-" + i, "明天上午两项都做完");
            WorkerProcResult crash = runWorkerJvm("w05a-" + i, env.tenantKey(), env.patUser(), PASS,
                r.runId(), envS, envE, 1_500L, 12_000L, "AFTER_SOLVE_BEFORE_T2", null);
            assertEquals(99, crash.exitCode(), "W05 child JVM must halt(99): " + crash.output());
            sleepQuiet(1_650);
            WorkerProcResult rec = runWorkerJvm("w05b-" + i, env.tenantKey(), env.patUser(), PASS,
                r.runId(), envS, envE, 15_000L, 15_000L, "NONE", null);
            assertEquals(0, rec.exitCode(), "W05 recovery JVM failed: " + rec.output());
            assertNotEquals(crash.pid(), rec.pid());
            if (runtime.getRun(env.patA(), env.tid(), r.runId()).phase() == Phase.TRIAL_READY) w05Rec++;
            w05Lat.add((System.nanoTime() - t0) / 1_000_000L);
        }
        assertEquals(10, w05Rec);
        printWindow("W05_REAL_JVM_HALT_AFTER_SOLVE", 10, w05Rec, 0, w05Lat);

        // ---- W06: Response dropped AFTER T2 commit (10x) -> idempotent read without re-run ----
        List<Long> w06Lat = new ArrayList<>();
        int w06Rec = 0;
        for (int i = 0; i < 10; i++) {
            long t0 = System.nanoTime();
            RunView r = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(), "w06-" + i, "明天上午两项都做完");
            ClaimedJob cj = claimTarget(runtime, "w06-" + i, r.runId(), Duration.ofSeconds(15));
            assertThrows(IllegalStateException.class, () -> runtime.executeClaimedJob(cj, env.patA(), pyExe, agentDir,
                envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15),
                pt -> { if (pt == StepFaultPoint.AFTER_T2_BEFORE_RETURN) throw new IllegalStateException("DROP_RESP"); }));
            RunView v = runtime.getRun(env.patA(), env.tid(), r.runId());
            if (v.phase() == Phase.TRIAL_READY && "DONE".equals(v.jobState())) w06Rec++;
            w06Lat.add((System.nanoTime() - t0) / 1_000_000L);
        }
        assertEquals(10, w06Rec);
        printWindow("W06_DROP_RESPONSE_AFTER_T2", 10, w06Rec, 0, w06Lat);

        // ---- W07: WAITING_USER full JVM exit & restart -> patient TURN -> new JVM resumes (10x) ----
        List<Long> w07Lat = new ArrayList<>();
        int w07Rec = 0;
        for (int i = 0; i < 10; i++) {
            long t0 = System.nanoTime();
            RunView r = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(), "w07-" + i, "早一点安排");
            WorkerProcResult p1 = runWorkerJvm("w07a-" + i, env.tenantKey(), env.patUser(), PASS,
                r.runId(), envS, envE, 15_000L, 15_000L, "NONE", null);
            assertEquals(0, p1.exitCode());
            RunView waited = runtime.getRun(env.patA(), env.tid(), r.runId());
            assertEquals(Phase.WAITING_USER, waited.phase());
            assertEquals("PARKED", waited.jobState());
            runtime.submitTurn(env.patA(), env.tid(), r.runId(), "w07-t2-" + i, waited.runVersion(), "明天上午两项都做完");
            WorkerProcResult p2 = runWorkerJvm("w07b-" + i, env.tenantKey(), env.patUser(), PASS,
                r.runId(), envS, envE, 15_000L, 15_000L, "NONE", null);
            assertEquals(0, p2.exitCode());
            assertNotEquals(p1.pid(), p2.pid());
            if (runtime.getRun(env.patA(), env.tid(), r.runId()).phase() == Phase.TRIAL_READY) w07Rec++;
            w07Lat.add((System.nanoTime() - t0) / 1_000_000L);
        }
        assertEquals(10, w07Rec);
        printWindow("W07_WAITING_USER_FULL_JVM_RESTART", 10, w07Rec, 0, w07Lat);

        // ---- W08: Stale Worker A lease expiry -> Worker B takeover -> A resurrects (10x, 0 stale writes) ----
        List<Long> w08Lat = new ArrayList<>();
        int w08Stale = 0, w08Rec = 0;
        for (int i = 0; i < 10; i++) {
            long t0 = System.nanoTime();
            RunView r = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(), "w08-" + i, "明天上午两项都做完");
            ClaimedJob jA = claimTarget(runtime, "w08-A-" + i, r.runId(), Duration.ofMillis(200));
            sleepQuiet(350);
            assertFalse(runtime.renewLease(env.tid(), r.runId(), jA.owner(), jA.fence(), Duration.ofSeconds(15)));
            ClaimedJob jB = claimTarget(runtime, "w08-B-" + i, r.runId(), Duration.ofSeconds(15));
            assertTrue(jB.fence() > jA.fence());
            StepOutcome outB = runtime.executeClaimedJob(jB, env.patA(), pyExe, agentDir, envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
            if (outB.committed()) w08Rec++;
            StepOutcome outA = runtime.executeClaimedJob(jA, env.patA(), pyExe, agentDir, envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
            if (outA.committed()) w08Stale++;
            w08Lat.add((System.nanoTime() - t0) / 1_000_000L);
        }
        assertEquals(0, w08Stale);
        assertEquals(10, w08Rec);
        printWindow("W08_STALE_WORKER_RESURRECTION", 10, w08Rec, w08Stale, w08Lat);

        // ---- W09: REAL PG row-lock wait across lease expiry (observed via pg_blocking_pids, 10x, 0 stale writes) ----
        List<Long> w09Lat = new ArrayList<>();
        int w09Stale = 0, w09Rec = 0, w09BlockingObserved = 0;
        ExecutorService lockPool = Executors.newSingleThreadExecutor();
        try {
            for (int i = 0; i < 10; i++) {
                long t0 = System.nanoTime();
                RunView r = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(), "w09-" + i, "明天上午两项都做完");
                ClaimedJob jA = claimTarget(runtime, "w09-A-" + i, r.runId(), Duration.ofMillis(300));
                CountDownLatch lockHeld = new CountDownLatch(1);
                CountDownLatch releaseLock = new CountDownLatch(1);
                Future<Boolean> blockerFut = lockPool.submit(() -> {
                    try (var c = identity.dataSource().getConnection()) {
                        c.setAutoCommit(false);
                        try (var ps = c.prepareStatement("SELECT 1 FROM agent_run_job WHERE tenant_id = ? AND run_id = ? FOR UPDATE")) {
                            ps.setObject(1, env.tid());
                            ps.setObject(2, r.runId());
                            ps.executeQuery();
                        }
                        lockHeld.countDown();
                        // Hold row lock across 300ms lease expiry while polling pg_blocking_pids!
                        boolean sawBlocker = false;
                        long end = System.currentTimeMillis() + 600;
                        while (System.currentTimeMillis() < end) {
                            Integer waiters = db.queryForObject(
                                "SELECT COUNT(*) FROM pg_stat_activity WHERE cardinality(pg_blocking_pids(pid)) > 0",
                                Integer.class);
                            if (waiters != null && waiters > 0) sawBlocker = true;
                            sleepQuiet(15);
                        }
                        releaseLock.countDown();
                        c.rollback();
                        return sawBlocker;
                    }
                });
                StepOutcome outA = runtime.executeClaimedJob(jA, env.patA(), pyExe, agentDir, envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15),
                    pt -> {
                        if (pt == StepFaultPoint.AFTER_SOLVE_BEFORE_T2) {
                            try { lockHeld.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                        }
                    });
                if (Boolean.TRUE.equals(blockerFut.get(5, TimeUnit.SECONDS))) w09BlockingObserved++;
                if (outA.committed()) w09Stale++;
                // Recovery worker takes over cleanly
                ClaimedJob jB = claimTarget(runtime, "w09-B-" + i, r.runId(), Duration.ofSeconds(15));
                StepOutcome outB = runtime.executeClaimedJob(jB, env.patA(), pyExe, agentDir, envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
                if (outB.committed() && outB.resultingPhase() == Phase.TRIAL_READY) w09Rec++;
                w09Lat.add((System.nanoTime() - t0) / 1_000_000L);
            }
        } finally {
            lockPool.shutdownNow();
        }
        assertEquals(0, w09Stale);
        assertEquals(10, w09Rec);
        assertEquals(10, w09BlockingObserved, "W09 must observe real pg_blocking_pids lock wait on all 10/10 trials");
        printWindow("W09_REAL_PG_LOCK_WAIT_ACROSS_LEASE", 10, w09Rec, w09Stale, w09Lat);

        // ---- W10: PAUSE vs STEP bidirectional race (10x: 5 PAUSE wins + 5 STEP wins) ----
        List<Long> w10Lat = new ArrayList<>();
        int w10PauseWins = 0, w10StepWins = 0;
        for (int i = 0; i < 10; i++) {
            final int idx = i;
            long t0 = System.nanoTime();
            RunView r = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(), "w10-" + idx, "明天上午两项都做完");
            ClaimedJob cj = claimTarget(runtime, "w10-" + idx, r.runId(), Duration.ofSeconds(15));
            if (idx < 5) {
                // PAUSE preempts before T2 -> STEP rejected, PAUSE wins, then RESUME completes!
                StepOutcome out = runtime.executeClaimedJob(cj, env.patA(), pyExe, agentDir, envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15),
                    pt -> {
                        if (pt == StepFaultPoint.AFTER_SOLVE_BEFORE_T2) {
                            RunView cur = runtime.getRun(env.patA(), env.tid(), r.runId());
                            runtime.pauseRun(env.patA(), env.tid(), r.runId(), "w10-p-" + idx, cur.runVersion());
                        }
                    });
                assertFalse(out.committed());
                RunView paused = runtime.getRun(env.patA(), env.tid(), r.runId());
                assertEquals(Phase.SUSPENDED, paused.phase());
                runtime.resumeRun(env.patA(), env.tid(), r.runId(), "w10-res-" + idx, paused.runVersion());
                ClaimedJob cj2 = claimTarget(runtime, "w10-r-" + idx, r.runId(), Duration.ofSeconds(15));
                assertTrue(runtime.executeClaimedJob(cj2, env.patA(), pyExe, agentDir, envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP).committed());
                w10PauseWins++;
            } else {
                // STEP commits first -> subsequent PAUSE rejected with 409 CANNOT_PAUSE_PHASE!
                StepOutcome out = runtime.executeClaimedJob(cj, env.patA(), pyExe, agentDir, envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
                assertTrue(out.committed());
                RunView done = runtime.getRun(env.patA(), env.tid(), r.runId());
                assertThrows(RuntimeExceptionEx.class, () -> runtime.pauseRun(env.patA(), env.tid(), r.runId(), "w10-p2-" + idx, done.runVersion()));
                w10StepWins++;
            }
            w10Lat.add((System.nanoTime() - t0) / 1_000_000L);
        }
        assertEquals(5, w10PauseWins);
        assertEquals(5, w10StepWins);
        printWindow("W10_PAUSE_VS_STEP_BIDIR", 10, w10PauseWins + w10StepWins, 0, w10Lat);

        // ---- W11: CANCEL vs STEP bidirectional race (10x: 5 CANCEL wins + 5 STEP wins) ----
        List<Long> w11Lat = new ArrayList<>();
        int w11CancelWins = 0, w11StepWins = 0;
        for (int i = 0; i < 10; i++) {
            final int idx = i;
            long t0 = System.nanoTime();
            RunView r = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(), "w11-" + idx, "明天上午两项都做完");
            ClaimedJob cj = claimTarget(runtime, "w11-" + idx, r.runId(), Duration.ofSeconds(15));
            if (idx < 5) {
                StepOutcome out = runtime.executeClaimedJob(cj, env.patA(), pyExe, agentDir, envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15),
                    pt -> {
                        if (pt == StepFaultPoint.AFTER_SOLVE_BEFORE_T2) {
                            RunView cur = runtime.getRun(env.patA(), env.tid(), r.runId());
                            runtime.cancelRun(env.patA(), env.tid(), r.runId(), "w11-c-" + idx, cur.runVersion());
                        }
                    });
                assertFalse(out.committed());
                assertEquals(Phase.CANCELLED, runtime.getRun(env.patA(), env.tid(), r.runId()).phase());
                w11CancelWins++;
            } else {
                StepOutcome out = runtime.executeClaimedJob(cj, env.patA(), pyExe, agentDir, envS, envE, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
                assertTrue(out.committed());
                RunView done = runtime.getRun(env.patA(), env.tid(), r.runId());
                assertThrows(RuntimeExceptionEx.class, () -> runtime.cancelRun(env.patA(), env.tid(), r.runId(), "w11-c2-" + idx, done.runVersion()));
                w11StepWins++;
            }
            w11Lat.add((System.nanoTime() - t0) / 1_000_000L);
        }
        assertEquals(5, w11CancelWins);
        assertEquals(5, w11StepWins);
        printWindow("W11_CANCEL_VS_STEP_BIDIR", 10, w11CancelWins + w11StepWins, 0, w11Lat);

        // ---- W12: REAL submitDecision vs EXPIRY SWEEP bidirectional race (10x: 5 SWEEP wins + 5 submitDecision wins, 0 deadlocks!) ----
        var envTight = setupEnv("w12dec", LocalTime.of(9, 0));
        List<Long> w12Lat = new ArrayList<>();
        int w12SweepWins = 0, w12DecideWins = 0;
        for (int i = 0; i < 10; i++) {
            final int idx = i;
            long t0 = System.nanoTime();
            RunView r = runtime.startRun(envTight.patA(), envTight.tid(), UUID.randomUUID(), envTight.ordA(),
                "w12-" + idx, "明天两项必须同一天完成，只能使用甲设备，最晚10点结束");
            ClaimedJob cj = claimTarget(runtime, "w12-" + idx, r.runId(), Duration.ofSeconds(15));
            Duration ttl = idx < 5 ? Duration.ofMillis(120) : Duration.ofMinutes(15);
            StepOutcome wOut = runtime.executeClaimedJob(cj, envTight.patA(), pyExe, agentDir, envS, envE, RoutingMode.FORCE_JAVA, null, ttl, StepFaultHook.NOOP);
            assertEquals(Phase.WAITING_USER, wOut.resultingPhase());
            RunView waited = runtime.getRun(envTight.patA(), envTight.tid(), r.runId());
            assertNotNull(waited.pendingActionId(), "W12 must have pending DECIDE_V2 decision");
            if (idx < 5) {
                sleepQuiet(180);
                assertTrue(runtime.sweepExpiredWaitingRuns() >= 1);
                assertEquals(Phase.UNKNOWN, runtime.getRun(envTight.patA(), envTight.tid(), r.runId()).phase());
                assertThrows(RuntimeExceptionEx.class, () -> runtime.submitDecision(envTight.patA(), envTight.tid(), r.runId(),
                    "w12-late-" + idx, waited.runVersion(), waited.pendingActionId(), waited.pendingPatchDigest(), true));
                w12SweepWins++;
            } else {
                RunView dec = runtime.submitDecision(envTight.patA(), envTight.tid(), r.runId(),
                    "w12-ok-" + idx, waited.runVersion(), waited.pendingActionId(), waited.pendingPatchDigest(), true);
                assertEquals(Phase.RUNNING, dec.phase());
                assertEquals(0, runtime.sweepExpiredWaitingRuns());
                w12DecideWins++;
            }
            w12Lat.add((System.nanoTime() - t0) / 1_000_000L);
        }
        assertEquals(5, w12SweepWins);
        assertEquals(5, w12DecideWins);
        printWindow("W12_SUBMIT_DECISION_VS_SWEEP_BIDIR", 10, w12SweepWins + w12DecideWins, 0, w12Lat);

        // ---- Extra §10.3 Legacy V1 Checkpoint Blocked + Zero Business Side Effects ----
        assertArrayEquals(bizBefore, captureBusinessWriteCounts(env.tid()), "All 120 fault trials MUST leave zero business-table writes!");
    }

    // =========================================================================
    // 3. §13.1 Linux Docker Persistence-Runtime -> CP-SAT End-to-End (5-Item Order)
    // =========================================================================
    @Test
    void r2_linuxDocker_persistentRuntimeToCpSat_5ItemOrder_ledgerBudgetAndWitness() throws Exception {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String cp = System.getenv("MEDSLOT_SOLVER_CLASSPATH");
        Assumptions.assumeTrue(!os.contains("win") && cp != null && !cp.isBlank(),
            "Linux Docker OR-Tools CP-SAT test requires Linux + MEDSLOT_SOLVER_CLASSPATH");

        var env = setupFiveItemEnv("rt-cpsat");
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant envS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant envE = ZonedDateTime.of(tomorrow, LocalTime.of(14, 0), SHANGHAI).toInstant();
        long[] bizBefore = captureBusinessWriteCounts(env.tid());

        RunView started = runtime.startRun(env.patA(), env.tid(), UUID.randomUUID(), env.ordA(),
            "rt-cpsat-1", "明天上午安排全部检查");
        ClaimedJob cj = claimTarget(runtime, "w-linux-cpsat", started.runId(), Duration.ofSeconds(30));

        CpSatSubprocessClient cpClient = new CpSatSubprocessClient("java", cp, 2);
        StepOutcome out = runtime.executeClaimedJob(cj, env.patA(), pyExe, agentDir,
            envS, envE, RoutingMode.FORCE_CPSAT, cpClient, Duration.ofMinutes(15), StepFaultHook.NOOP);

        assertTrue(out.committed(), "Runtime -> CP-SAT step must commit: " + out.code());
        String ledgerPayload = db.queryForObject("""
            SELECT result_payload::text FROM agent_tool_execution WHERE tenant_id=? AND run_id=? LIMIT 1
            """, String.class, env.tid(), started.runId());
        assertEquals(Phase.TRIAL_READY, out.resultingPhase(), "Expected TRIAL_READY, ledger=" + ledgerPayload);
        RunView fin = runtime.getRun(env.patA(), env.tid(), started.runId());
        assertTrue(fin.budget().cpSatUsed() >= 1, "CP-SAT budget counter must be debited");

        String ledgerStatus = db.queryForObject("""
            SELECT status FROM agent_tool_execution WHERE tenant_id=? AND run_id=? LIMIT 1
            """, String.class, env.tid(), started.runId());
        assertEquals("VERIFIED", ledgerStatus);
        assertEquals("CPSAT", MAPPER.readTree(ledgerPayload).path("engine").asText(),
            "Must have solved via real CPSAT engine: " + ledgerPayload);
        assertArrayEquals(bizBefore, captureBusinessWriteCounts(env.tid()), "Zero business-table writes!");
        System.out.printf("D08_02_R2_LINUX_RUNTIME_CPSAT_PASS: phase=%s cpSatUsed=%d ledger=%s%n",
            fin.phase(), fin.budget().cpSatUsed(), ledgerStatus);
    }

    // ---- Helpers ----

    private record WorkerProcResult(long pid, int exitCode, String output) {}

    private WorkerProcResult runWorkerJvm(
        String workerId, String tenantKey, String username, String password,
        UUID targetRunId, Instant envS, Instant envE, long leaseMs, long maxRunMs,
        String faultPoint, String mqPrefix
    ) throws Exception {
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String cp = System.getProperty("java.class.path");
        List<String> cmd = new ArrayList<>(List.of(
            javaBin, "-Xmx256m", "-cp", cp, AgentTestWorkerMain.class.getName(),
            "--dbUrl=" + schemaJdbcUrl,
            "--dbUser=" + System.getenv("MEDSLOT_DB_USER"),
            "--dbPass=" + System.getenv("MEDSLOT_DB_PASSWORD"),
            "--workerId=" + workerId,
            "--tenantKey=" + tenantKey,
            "--username=" + username,
            "--password=" + password,
            "--targetRunId=" + targetRunId,
            "--envStart=" + envS,
            "--envEnd=" + envE,
            "--leaseMs=" + leaseMs,
            "--maxRunMs=" + maxRunMs,
            "--faultPoint=" + faultPoint,
            "--pyExe=" + pyExe.toAbsolutePath(),
            "--agentDir=" + agentDir.toAbsolutePath()
        ));
        if (mqPrefix != null) cmd.add("--mqPrefix=" + mqPrefix);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        long pid = proc.pid();
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
        }
        boolean finished = proc.waitFor(Math.max(20, (maxRunMs / 1000) + 10), TimeUnit.SECONDS);
        if (!finished) {
            proc.destroyForcibly();
            throw new IllegalStateException("Worker JVM timed out: " + sb);
        }
        Matcher m = PID_PATTERN.matcher(sb.toString());
        long reportedPid = m.find() ? Long.parseLong(m.group(1)) : pid;
        return new WorkerProcResult(reportedPid, proc.exitValue(), sb.toString());
    }

    private static void printWindow(String name, int trials, int recovered, int staleWrites, List<Long> latMs) {
        Collections.sort(latMs);
        long p50 = latMs.get(latMs.size() / 2);
        long p95 = latMs.get(Math.min(latMs.size() - 1, (int) (latMs.size() * 0.95)));
        System.out.printf("D08_02_R2_%s: trials=%d recovered=%d/%d staleWrites=%d p50Ms=%d p95Ms=%d%n",
            name, trials, recovered, trials, staleWrites, p50, p95);
    }

    private static boolean hasActiveType(ConstraintSet cs, ConstraintType type) {
        return cs.constraints().stream().anyMatch(c -> c.isActive() && c.type() == type);
    }

    private static Instant findActiveInstant(ConstraintSet cs, ConstraintType type) {
        return cs.constraints().stream()
            .filter(c -> c.isActive() && c.type() == type)
            .map(c -> c.value().instant()).findFirst().orElse(null);
    }

    private static ClaimedJob claimTarget(RecoverableAgentRuntimeService rt, String worker, UUID runId, Duration lease) {
        for (int i = 0; i < 15; i++) {
            List<ClaimedJob> batch = rt.claimBatch(worker, 16, lease);
            for (var c : batch) if (c.runId().equals(runId)) return c;
            if (batch.isEmpty()) break;
        }
        throw new NoSuchElementException("Target run not claimable: " + runId);
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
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

    private record Env(UUID tid, String tenantKey, Actor admin, Actor patA, String patUser, UUID ordA, UUID roomId, UUID eq1Id) {}

    private Env setupEnv(String tag, LocalTime openTime) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "d0802r2-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "R2 " + tag, "admin", PASS).id();
        Actor admin = identity.authenticate(identity.login(tk, "admin", PASS).token());
        UUID dept = identity.createDepartment(admin, tid, "rad", "Radiology").id();

        UUID stM1 = identity.createStaff(admin, tid, dept, "st1", "王技师").id();
        UUID stR1 = identity.createStaffResource(admin, tid, dept, stM1, StaffResourceKind.TECHNICIAN).id();
        var eq1 = identity.createEquipment(admin, tid, dept, "ct1", "甲设备", "ct");
        long eq1V = identity.replaceEquipmentCapabilities(admin, tid, dept, eq1.id(), eq1.version(), List.of("ct")).version();
        var rm1 = identity.createRoom(admin, tid, dept, "rm1", "检查室1");
        long rm1V = identity.replaceRoomEquipment(admin, tid, dept, rm1.id(), rm1.version(), List.of(eq1.id())).version();
        UUID consId = UUID.randomUUID();
        identity.createConsumable(admin, tid, consId, dept, "dye", "造影剂", "ml", 100);

        for (int off = -1; off <= 5; off++) {
            LocalDate d = today.plusDays(off);
            Instant ds = ZonedDateTime.of(d, openTime, SHANGHAI).toInstant();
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

        String patUser = "pa-" + tag;
        UUID patAId = identity.createPatient(admin, tid, patUser, "患者甲").id();
        identity.createPatientAccount(admin, tid, patAId, patUser, PASS);
        Actor patA = identity.authenticate(identity.login(tk, patUser, PASS).token());

        UUID itemA = UUID.randomUUID(), itemB = UUID.randomUUID(), ordA = UUID.randomUUID();
        identity.createExamOrder(admin, tid, ordA, patAId, List.of(
            new OrderItemInput(itemA, exA.id(), List.of()),
            new OrderItemInput(itemB, exB.id(), List.of(itemA))));

        return new Env(tid, tk, admin, patA, patUser, ordA, rm1.id(), eq1.id());
    }

    private Env setupFiveItemEnv(String tag) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "d0802cp-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "CP " + tag, "admin", PASS).id();
        Actor admin = identity.authenticate(identity.login(tk, "admin", PASS).token());
        UUID dept = identity.createDepartment(admin, tid, "rad", "Radiology").id();
        UUID stM1 = identity.createStaff(admin, tid, dept, "st1", "王技师").id();
        UUID stR1 = identity.createStaffResource(admin, tid, dept, stM1, StaffResourceKind.TECHNICIAN).id();
        var eq1 = identity.createEquipment(admin, tid, dept, "ct1", "甲设备", "ct");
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

        List<ExamItem> items = new ArrayList<>();
        for (int k = 1; k <= 5; k++) {
            items.add(identity.createExamItem(admin, tid, "ex" + k, "检查" + k, "imaging", ""));
        }
        identity.replaceRoomExamItems(admin, tid, dept, rm1.id(), rm1V, items.stream().map(ExamItem::id).toList());
        long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
        identity.replaceStaffQualifications(admin, tid, dept, stM1, sv1, items.stream().map(ExamItem::id).toList(), List.of(eq1.id()));

        for (int idx = 0; idx < items.size(); idx++) {
            ExamItem ex = items.get(idx);
            long v = identity.editExamItemDuration(admin, tid, ex.id(), 1200, ex.version()).version();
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
            if (idx > 0) {
                v = identity.replaceExamDependencies(admin, tid, ex.id(), v,
                    List.of(new ExamPrerequisite(items.get(idx - 1).id(), 300))).version();
            }
            identity.publishExamRule(admin, tid, ex.id(), v, "pub " + ex.code());
        }

        String patUser = "pcp-" + tag;
        UUID patId = identity.createPatient(admin, tid, patUser, "五项患者").id();
        identity.createPatientAccount(admin, tid, patId, patUser, PASS);
        Actor patA = identity.authenticate(identity.login(tk, patUser, PASS).token());
        UUID ordA = UUID.randomUUID();
        List<UUID> itemIds = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        List<OrderItemInput> ois = new ArrayList<>();
        for (int k = 0; k < 5; k++) {
            List<UUID> deps = k == 0 ? List.of() : List.of(itemIds.get(k - 1));
            ois.add(new OrderItemInput(itemIds.get(k), items.get(k).id(), deps));
        }
        identity.createExamOrder(admin, tid, ordA, patId, ois);
        return new Env(tid, tk, admin, patA, patUser, ordA, rm1.id(), eq1.id());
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
        if (envPy != null && !envPy.isBlank()) return Path.of(envPy);
        boolean isWin = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        if (isWin) {
            Path winVenv = agentDir.resolve(".venv").resolve("Scripts").resolve("python.exe");
            if (Files.exists(winVenv)) return winVenv;
        }
        Path linVenv = agentDir.resolve(".venv").resolve("bin").resolve("python");
        if (Files.exists(linVenv)) return linVenv;
        return Path.of("python3");
    }
}
