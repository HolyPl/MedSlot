package com.medslot.server.agent;

import com.medslot.domain.scheduling.TieredOrderScheduler.CpSatDelegate;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.agent.AgentRunMqPipeline;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService.ClaimedJob;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService.StepOutcome;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * D-M08-05 r2 §11: Bounded SmartLifecycle background worker for patient read-only negotiation runs.
 *
 * <p>Key r2 guarantees:
 * <ul>
 *   <li>Atomic Semaphore permit reservation BEFORE claimBatchOnline (instance in-flight <= maxConcurrent)</li>
 *   <li>Strictly claims & sweeps ONLY online runs ({@code run_kind='READ_ONLY' AND origin_auth_session_ref IS NOT NULL})</li>
 *   <li>Separate real counters for MQ messages received, Inbox applied, MQ-triggered claims, PG fallback claims, and steps executed</li>
 *   <li>ZERO stored credentials or token_hash lookups; executes strictly via LeasedReadOnlyRef</li>
 *   <li>Institution-timezone-aligned deterministic search window</li>
 * </ul>
 */
public final class AgentReadOnlyWorker implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(AgentReadOnlyWorker.class);
    private static final ZoneId DEFAULT_CLINIC_ZONE = ZoneId.of("Asia/Shanghai");

    private final RecoverableAgentRuntimeService runtime;
    private final DataSource dataSource;
    private final String workerId;
    private final Duration leaseDuration;
    private final long renewIntervalMs;
    private final int maxConcurrent;
    private final long pgScanIntervalMs;
    private final long waitingTtlSeconds;
    private final int searchHorizonDays;
    private final RoutingMode routingMode;
    private final CpSatDelegate cpSatDelegate;
    private final boolean mqEnabled;
    private final String mqTopologyPrefix;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean pgScanEnabled;
    private final AtomicBoolean localTriggerEnabled;
    private final AtomicBoolean mqScanEnabled = new AtomicBoolean(true);
    private final Semaphore concurrencyPermits;

    private final AtomicLong mqMessagesReceived = new AtomicLong(0);
    private final AtomicLong mqInboxApplied = new AtomicLong(0);
    private final AtomicLong mqTriggeredClaims = new AtomicLong(0);
    private final AtomicLong pgFallbackClaims = new AtomicLong(0);
    private final AtomicLong localTriggeredClaims = new AtomicLong(0);
    private final AtomicLong stepsExecuted = new AtomicLong(0);

    private final ConcurrentHashMap<UUID, CopyOnWriteArrayList<Runnable>> localRunListeners = new ConcurrentHashMap<>();

    private ScheduledExecutorService scheduler;
    private ExecutorService workerPool;
    private volatile Connection mqConn;
    private volatile Channel mqChannel;
    private volatile AgentRunMqPipeline mqPipeline;

    public AgentReadOnlyWorker(
        RecoverableAgentRuntimeService runtime,
        DataSource dataSource,
        String workerId,
        Duration leaseDuration,
        long renewIntervalMs,
        int maxConcurrent,
        long pgScanIntervalMs,
        long waitingTtlSeconds,
        int searchHorizonDays,
        RoutingMode routingMode,
        CpSatDelegate cpSatDelegate,
        boolean mqEnabled,
        String mqTopologyPrefix,
        boolean pgScanEnabledDefault,
        boolean localTriggerEnabledDefault
    ) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.workerId = (workerId == null || workerId.isBlank())
            ? ("ro-worker-" + UUID.randomUUID().toString().substring(0, 8)) : workerId;
        this.leaseDuration = leaseDuration == null ? Duration.ofSeconds(15) : leaseDuration;
        this.renewIntervalMs = Math.max(500L, renewIntervalMs);
        this.maxConcurrent = Math.max(1, Math.min(maxConcurrent, 8));
        this.pgScanIntervalMs = Math.max(100L, pgScanIntervalMs);
        this.waitingTtlSeconds = Math.max(5L, waitingTtlSeconds);
        this.searchHorizonDays = Math.max(1, Math.min(searchHorizonDays, 7));
        this.routingMode = routingMode == null ? RoutingMode.AUTO : routingMode;
        this.cpSatDelegate = cpSatDelegate;
        this.mqEnabled = mqEnabled;
        this.mqTopologyPrefix = (mqTopologyPrefix == null || mqTopologyPrefix.isBlank())
            ? "medslot.ro.default" : mqTopologyPrefix;
        this.pgScanEnabled = new AtomicBoolean(pgScanEnabledDefault);
        this.localTriggerEnabled = new AtomicBoolean(localTriggerEnabledDefault);
        this.concurrencyPermits = new Semaphore(this.maxConcurrent);
    }

    public AutoCloseable subscribeLocalRunUpdate(UUID runId, Runnable listener) {
        localRunListeners.computeIfAbsent(runId, k -> new CopyOnWriteArrayList<>()).add(listener);
        return () -> {
            var list = localRunListeners.get(runId);
            if (list != null) {
                list.remove(listener);
                if (list.isEmpty()) localRunListeners.remove(runId, list);
            }
        };
    }

    public void notifyRunUpdated(UUID runId) {
        var list = localRunListeners.get(runId);
        if (list != null) {
            for (Runnable r : list) {
                try { r.run(); } catch (Exception ignored) {}
            }
        }
    }

    public void triggerLocalScanSoon() {
        if (!localTriggerEnabled.get()) return;
        ScheduledExecutorService s = this.scheduler;
        if (running.get() && s != null && !s.isShutdown()) {
            try { s.execute(() -> scanAndDispatchOnce("LOCAL")); } catch (RejectedExecutionException ignored) {}
        }
    }

    public void setPgScanEnabled(boolean enabled) { pgScanEnabled.set(enabled); }
    public void setLocalTriggerEnabled(boolean enabled) { localTriggerEnabled.set(enabled); }
    public void setMqScanEnabled(boolean enabled) { mqScanEnabled.set(enabled); }
    public void abortDedicatedMqConnectionForTest() { closeMqQuietly(); }

    public long mqMessagesReceived() { return mqMessagesReceived.get(); }
    public long mqWakeupsReceived() { return mqInboxApplied.get(); }
    public long mqTriggeredClaims() { return mqTriggeredClaims.get(); }
    public long pgFallbackClaims() { return pgFallbackClaims.get(); }
    public long localTriggeredClaims() { return localTriggeredClaims.get(); }
    public long stepsExecuted() { return stepsExecuted.get(); }
    public int activeInFlight() { return maxConcurrent - concurrencyPermits.availablePermits(); }
    public String workerId() { return workerId; }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) return;
        this.scheduler = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "agent-ro-sched-" + workerId);
            t.setDaemon(true);
            return t;
        });
        this.workerPool = Executors.newFixedThreadPool(maxConcurrent, r -> {
            Thread t = new Thread(r, "agent-ro-exec-" + workerId);
            t.setDaemon(true);
            return t;
        });

        if (mqEnabled) {
            tryConnectMq();
            scheduler.scheduleWithFixedDelay(this::mqTickSafe, 100L, 250L, TimeUnit.MILLISECONDS);
        }
        scheduler.scheduleWithFixedDelay(this::pgScanTickSafe, 150L, pgScanIntervalMs, TimeUnit.MILLISECONDS);
        scheduler.scheduleWithFixedDelay(this::sweepWaitingSafe, 2000L, 5000L, TimeUnit.MILLISECONDS);
        log.info("AgentReadOnlyWorker started: workerId={} maxConcurrent={} mqEnabled={}", workerId, maxConcurrent, mqEnabled);
    }

    @Override
    public void stop() {
        stop(() -> {});
    }

    @Override
    public void stop(Runnable callback) {
        if (running.compareAndSet(true, false)) {
            if (scheduler != null) {
                scheduler.shutdownNow();
            }
            if (workerPool != null) {
                workerPool.shutdown();
                try {
                    if (!workerPool.awaitTermination(5, TimeUnit.SECONDS)) {
                        workerPool.shutdownNow();
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    workerPool.shutdownNow();
                }
            }
            closeMqQuietly();
            localRunListeners.clear();
            log.info("AgentReadOnlyWorker stopped: workerId={} stepsExecuted={}", workerId, stepsExecuted.get());
        }
        callback.run();
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 100;
    }

    private void tryConnectMq() {
        try {
            String host = System.getenv().getOrDefault("MEDSLOT_MQ_HOST", "127.0.0.1");
            int port = Integer.parseInt(System.getenv().getOrDefault("MEDSLOT_MQ_PORT", "45672"));
            String user = System.getenv().getOrDefault("MEDSLOT_MQ_USER", "medslot");
            String pass = System.getenv("MEDSLOT_MQ_PASSWORD");
            if (pass == null || pass.isBlank()) return;
            ConnectionFactory cf = new ConnectionFactory();
            cf.setHost(host);
            cf.setPort(port);
            cf.setUsername(user);
            cf.setPassword(pass);
            cf.setConnectionTimeout(3000);
            cf.setAutomaticRecoveryEnabled(false);
            Connection c = cf.newConnection("agent-ro-worker-" + workerId);
            Channel ch = c.createChannel();
            AgentRunMqPipeline pipe = new AgentRunMqPipeline(dataSource, mqTopologyPrefix);
            pipe.declareTopology(ch);
            this.mqConn = c;
            this.mqChannel = ch;
            this.mqPipeline = pipe;
        } catch (Exception ex) {
            log.warn("AgentReadOnlyWorker MQ connect deferred (PG fallback active): {}", ex.getClass().getSimpleName());
            closeMqQuietly();
        }
    }

    private void mqTickSafe() {
        if (!running.get() || !mqScanEnabled.get()) return;
        try {
            if (mqChannel == null || !mqChannel.isOpen()) {
                tryConnectMq();
            }
            Channel ch = this.mqChannel;
            AgentRunMqPipeline pipe = this.mqPipeline;
            if (ch == null || !ch.isOpen() || pipe == null) return;
            pipe.publishPendingWakeups(ch, 8, Duration.ofSeconds(10));
            var stats = pipe.consumeAvailable(ch, 8, false, true);
            if (stats.delivered() > 0) mqMessagesReceived.addAndGet(stats.delivered());
            if (stats.applied() > 0) {
                mqInboxApplied.addAndGet(stats.applied());
                scanAndDispatchOnce("MQ");
            }
        } catch (Exception ex) {
            log.debug("AgentReadOnlyWorker MQ tick transient error (PG fallback continues): {}", ex.getClass().getSimpleName());
            closeMqQuietly();
        }
    }

    private void closeMqQuietly() {
        Channel ch = this.mqChannel;
        Connection c = this.mqConn;
        this.mqChannel = null;
        this.mqConn = null;
        if (ch != null) { try { ch.close(); } catch (Exception ignored) {} }
        if (c != null) { try { c.close(); } catch (Exception ignored) {} }
    }

    private void sweepWaitingSafe() {
        if (!running.get()) return;
        try {
            runtime.sweepExpiredWaitingRunsOnline();
        } catch (Exception ex) {
            log.debug("sweepExpiredWaitingRunsOnline transient error: {}", ex.getClass().getSimpleName());
        }
    }

    private void pgScanTickSafe() {
        if (!pgScanEnabled.get()) return;
        scanAndDispatchOnce("PG");
    }

    private final Map<UUID,Integer> tenantActive=new HashMap<>();
    public synchronized Map<UUID,Integer> activeByTenant(){return Map.copyOf(tenantActive);}
    private synchronized void releaseTenant(UUID tenant){tenantActive.compute(tenant,(k,v)->v==null||v<=1?null:v-1);}
    private synchronized void scanAndDispatchOnce(String source) {
        if (!running.get()) return;
        // §11: Atomically reserve permits BEFORE claiming so in-flight NEVER exceeds maxConcurrent!
        int reserved = 0;
        while (reserved < maxConcurrent && concurrencyPermits.tryAcquire()) {
            reserved++;
        }
        if (reserved == 0) return;

        List<ClaimedJob> claimed;
        try {
            claimed = runtime.claimBatchOnline(workerId, reserved, leaseDuration,tenantActive);
        } catch (Exception ex) {
            concurrencyPermits.release(reserved);
            log.debug("claimBatchOnline transient error: {}", ex.getClass().getSimpleName());
            return;
        }
        int unused = reserved - claimed.size();
        if (unused > 0) concurrencyPermits.release(unused);
        if (claimed.isEmpty()) return;

        if ("MQ".equals(source)) mqTriggeredClaims.addAndGet(claimed.size());
        else if ("PG".equals(source)) pgFallbackClaims.addAndGet(claimed.size());
        else localTriggeredClaims.addAndGet(claimed.size());

        for (ClaimedJob job : claimed) {
            tenantActive.merge(job.tenantId(),1,Integer::sum);
            try {
                workerPool.execute(() -> runSingleClaimedJob(job));
            } catch (RejectedExecutionException rex) {
                releaseTenant(job.tenantId());
                concurrencyPermits.release();
            }
        }
    }

    private void runSingleClaimedJob(ClaimedJob job) {
        ScheduledFuture<?> renewer = null;
        try {
            if (scheduler != null && !scheduler.isShutdown()) {
                renewer = scheduler.scheduleAtFixedRate(() -> {
                    if (!running.get()) return;
                    try {
                        runtime.renewLease(job.tenantId(), job.runId(), job.owner(), job.fence(), leaseDuration);
                    } catch (Exception ignored) {}
                }, renewIntervalMs, renewIntervalMs, TimeUnit.MILLISECONDS);
            }
            // Institution local start-of-day (microsecond-aligned & deterministic across retries!)
            Instant envStart = ZonedDateTime.now(DEFAULT_CLINIC_ZONE)
                .toLocalDate().atStartOfDay(DEFAULT_CLINIC_ZONE).toInstant();
            Instant envEnd = envStart.plus(Duration.ofDays(searchHorizonDays));
            StepOutcome outcome;
            // Instance + tenant Worker slots were reserved before claim; frontend saturation must
            // not turn an already leased durable job into a compute-busy failure attempt.
            try(var admitted=com.medslot.infrastructure.overload.ComputeAdmission.boundedWorkerScope()) {
                outcome = runtime.executeClaimedJobByOriginSession(
                    job, envStart, envEnd, routingMode, cpSatDelegate, Duration.ofSeconds(waitingTtlSeconds));
            }
            stepsExecuted.incrementAndGet();
            notifyRunUpdated(job.runId());
            if (!outcome.committed() && outcome.code() != null && outcome.code().startsWith("EXTRACTOR_TRANSIENT")) {
                runtime.recordTransientFailure(job, outcome.code());
                notifyRunUpdated(job.runId());
            }
        } catch (Exception ex) {
            log.warn("Worker step error for runId={}: {}", job.runId(), ex.getClass().getSimpleName());
            try {
                runtime.recordTransientFailure(job, "WORKER_EXEC_ERROR:" + ex.getClass().getSimpleName());
                notifyRunUpdated(job.runId());
            } catch (Exception ignored) {}
        } finally {
            if (renewer != null) renewer.cancel(false);
            releaseTenant(job.tenantId());
            concurrencyPermits.release();
        }
    }
}
