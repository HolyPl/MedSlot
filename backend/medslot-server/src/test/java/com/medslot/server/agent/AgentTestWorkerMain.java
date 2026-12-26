package com.medslot.server.agent;

import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.agent.AgentRunMqPipeline;
import com.medslot.infrastructure.agent.ReadOnlyNegotiationService;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService.*;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.ConnectionFactory;
import org.postgresql.ds.PGSimpleDataSource;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * D-M08-02 r2 §12-§13: Standalone isolated test Worker JVM process.
 *
 * <p>Runs in its OWN OS process (distinct PID), authenticates via real IdentityService login,
 * shares only isolated PG/MQ test coordinates, runs an automatic MQ + PG scan claim loop with
 * automatic lease renewal, and supports deterministic test-only process crash points
 * ({@code Runtime.getRuntime().halt(99)}) to prove true cross-process JVM exit & recovery.
 * Python subprocesses still receive ZERO DB/MQ credentials.
 */
public final class AgentTestWorkerMain {

    public static void main(String[] args) throws Exception {
        long pid = ProcessHandle.current().pid();
        Map<String, String> cfg = parseArgs(args);

        String dbUrl = cfg.get("dbUrl");
        String dbUser = cfg.get("dbUser");
        String dbPass = cfg.get("dbPass");
        String workerId = cfg.getOrDefault("workerId", "jvm-worker-" + pid);
        String tenantKey = cfg.get("tenantKey");
        String username = cfg.get("username");
        String password = cfg.get("password");
        UUID targetRunId = cfg.containsKey("targetRunId") ? UUID.fromString(cfg.get("targetRunId")) : null;
        Instant envStart = Instant.parse(cfg.get("envStart"));
        Instant envEnd = Instant.parse(cfg.get("envEnd"));
        long leaseMs = Long.parseLong(cfg.getOrDefault("leaseMs", "15000"));
        long maxRunMs = Long.parseLong(cfg.getOrDefault("maxRunMs", "15000"));
        String faultPoint = cfg.getOrDefault("faultPoint", "NONE");
        String mqPrefix = cfg.get("mqPrefix");
        Path pyExe = Path.of(cfg.get("pyExe"));
        Path agentDir = Path.of(cfg.get("agentDir"));

        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setURL(dbUrl);
        ds.setUser(dbUser);
        ds.setPassword(dbPass);
        {
            IdentityService identity = new IdentityService(ds);
            ReadOnlyNegotiationService negotiation = new ReadOnlyNegotiationService(identity);
            RecoverableAgentRuntimeService runtime = new RecoverableAgentRuntimeService(
                ds, identity, negotiation, new TransactionalOutbox(ds), pyExe, agentDir);

            // Real authentication inside this independent JVM process (no persisted bearer!)
            String token = identity.login(tenantKey, username, password).token();
            Actor patientActor = identity.authenticate(token);

            System.out.printf("WORKER_STARTED pid=%d workerId=%s faultPoint=%s%n", pid, workerId, faultPoint);
            System.out.flush();

            AgentRunMqPipeline mq = mqPrefix != null ? new AgentRunMqPipeline(ds, mqPrefix) : null;
            ScheduledExecutorService renewPool = Executors.newSingleThreadScheduledExecutor();
            long deadline = System.currentTimeMillis() + maxRunMs;

            try {
                while (System.currentTimeMillis() < deadline) {
                    // Optional MQ consume tick if configured
                    if (mq != null) {
                        try {
                            ConnectionFactory cf = new ConnectionFactory();
                            cf.setHost(System.getenv().getOrDefault("MEDSLOT_MQ_HOST", "127.0.0.1"));
                            cf.setPort(Integer.parseInt(System.getenv().getOrDefault("MEDSLOT_MQ_PORT", "55672")));
                            cf.setUsername("medslot");
                            String mqPass = System.getenv("MEDSLOT_MQ_PASSWORD");
                            if (mqPass != null && !mqPass.isBlank()) cf.setPassword(mqPass);
                            try (var conn = cf.newConnection(); Channel ch = conn.createChannel()) {
                                mq.declareTopology(ch);
                                mq.publishPendingWakeups(ch, 16, Duration.ofSeconds(10));
                                mq.consumeAvailable(ch, 16, false);
                            }
                        } catch (Exception ignored) {
                            // Broker offline -> PG scan fallback takes over naturally
                        }
                    }

                    List<ClaimedJob> claimed = runtime.claimBatch(workerId, 16, Duration.ofMillis(leaseMs));
                    for (ClaimedJob job : claimed) {
                        if (targetRunId != null && !targetRunId.equals(job.runId())) {
                            continue;
                        }
                        // Background lease renewal while executing step (if lease >= 2000ms)
                        var renewTask = leaseMs >= 2000 ? renewPool.scheduleAtFixedRate(
                            () -> runtime.renewLease(job.tenantId(), job.runId(), job.owner(), job.fence(), Duration.ofMillis(leaseMs)),
                            leaseMs / 3, leaseMs / 3, TimeUnit.MILLISECONDS) : null;
                        try {
                            StepFaultHook hook = pt -> {
                                if (faultPoint.equals(pt.name())) {
                                    System.out.printf("WORKER_HALT pid=%d workerId=%s runId=%s fence=%d stage=%s%n",
                                        pid, workerId, job.runId(), job.fence(), pt.name());
                                    System.out.flush();
                                    Runtime.getRuntime().halt(99);
                                }
                            };
                            StepOutcome out = runtime.executeClaimedJob(job, patientActor, pyExe, agentDir,
                                envStart, envEnd, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), hook);
                            System.out.printf("WORKER_STEP pid=%d workerId=%s runId=%s fence=%d attempt=%d committed=%s code=%s phase=%s seq=%d reused=%s%n",
                                pid, workerId, job.runId(), job.fence(), job.attempt(),
                                out.committed(), out.code(), out.resultingPhase(), out.resultingSeq(), out.reusedLedger());
                            System.out.flush();
                            if (targetRunId != null) {
                                return; // Completed single-target work and exit JVM cleanly!
                            }
                        } finally {
                            if (renewTask != null) renewTask.cancel(false);
                        }
                    }
                    Thread.sleep(60);
                }
            } finally {
                renewPool.shutdownNow();
            }
        }
    }

    private static Map<String, String> parseArgs(String[] args) {
        Map<String, String> m = new HashMap<>();
        for (String a : args) {
            if (a.startsWith("--") && a.contains("=")) {
                int idx = a.indexOf('=');
                m.put(a.substring(2, idx), a.substring(idx + 1));
            }
        }
        return m;
    }
}
