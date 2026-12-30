package com.medslot.server.waitlist;

import com.medslot.domain.scheduling.TieredOrderScheduler.CpSatDelegate;
import com.medslot.infrastructure.availability.CpSatSubprocessClient;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.waitlist.WaitlistMqPipeline;
import com.medslot.infrastructure.waitlist.WaitlistRedisHintStore;
import com.medslot.infrastructure.waitlist.WaitlistService;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * D-M05-01 Spring configuration for WaitlistService, optional Redis ZSet hint store,
 * and lifecycle-managed application-driven WaitlistBackgroundWorker (MQ release consumer + fenced work runner).
 */
@Configuration
@Profile("identity")
public class WaitlistConfiguration {
    private static final Logger LOG = LoggerFactory.getLogger(WaitlistConfiguration.class);

    @Bean(destroyMethod = "close")
    WaitlistRedisHintStore waitlistRedisHintStore(
        @Value("${medslot.waitlist.redis.uri:}") String redisUri,
        @Value("${medslot.waitlist.redis.namespace:wl}") String namespace,
        @Value("${medslot.waitlist.redis.timeout-ms:200}") long timeoutMs
    ) {
        String resolved = (redisUri != null && !redisUri.isBlank()) ? redisUri : System.getenv("MEDSLOT_REDIS_URI");
        if (resolved == null || resolved.isBlank()) {
            return WaitlistRedisHintStore.disabled();
        }
        return new WaitlistRedisHintStore(resolved, namespace, timeoutMs);
    }

    @Bean
    WaitlistService waitlistService(
        IdentityService identity,
        WaitlistRedisHintStore redisHintStore,
        @Value("${medslot.solver.classpath:}") String solverClasspath,
        @Value("${medslot.solver.java-executable:java}") String javaExecutable,
        @Value("${medslot.solver.max-concurrency:2}") int maxConcurrency,
        @Value("${medslot.waitlist.solve-budget-ms:5000}") long solveBudgetMs
    ) {
        String cp = (solverClasspath != null && !solverClasspath.isBlank())
            ? solverClasspath : System.getenv("MEDSLOT_SOLVER_CLASSPATH");
        CpSatDelegate delegate = null;
        if (cp != null && !cp.isBlank() && System.getProperty("os.name", "").toLowerCase().contains("linux")) {
            delegate = new CpSatSubprocessClient(javaExecutable, cp, Math.max(1, maxConcurrency));
        }
        return new WaitlistService(identity.dataSource(), identity, delegate, redisHintStore, solveBudgetMs);
    }

    @Bean
    WaitlistBackgroundWorker waitlistBackgroundWorker(
        IdentityService identity,
        WaitlistService waitlistService,
        @Value("${medslot.waitlist.worker.enabled:false}") boolean enabled,
        @Value("${medslot.mq.host:127.0.0.1}") String mqHost,
        @Value("${medslot.mq.port:55672}") int mqPort,
        @Value("${medslot.mq.user:medslot}") String mqUser,
        @Value("${medslot.mq.password:}") String mqPassword,
        @Value("${medslot.waitlist.worker.queue-prefix:medslot.wl}") String queuePrefix,
        @Value("${medslot.waitlist.worker.tick-ms:250}") long tickMs
    ) {
        String resolvedPass = (mqPassword != null && !mqPassword.isBlank())
            ? mqPassword : System.getenv().getOrDefault("MEDSLOT_MQ_PASSWORD", "");
        return new WaitlistBackgroundWorker(identity, waitlistService, enabled, mqHost, mqPort, mqUser, resolvedPass, queuePrefix, tickMs);
    }

    /**
     * Lifecycle-managed application-driven background worker for Waitlist:
     * 1) Publishes & consumes ResourcesReleased / HoldExpired via RabbitMQ -> TransactionalInbox -> waitlist_work.
     * 2) Claims READY / expired-lease waitlist_work with Lease + Fencing Token and executes release-witnessed matching.
     * Stops cleanly on SmartLifecycle.stop() / DisposableBean with zero leftover threads.
     */
    public static final class WaitlistBackgroundWorker
        implements ApplicationListener<ApplicationReadyEvent>, SmartLifecycle, DisposableBean {

        private final IdentityService identity;
        private final WaitlistService waitlistService;
        private final boolean enabled;
        private final String mqHost;
        private final int mqPort;
        private final String mqUser;
        private final String mqPassword;
        private final String queuePrefix;
        private final long tickMs;

        private final AtomicBoolean running = new AtomicBoolean(false);
        private final AtomicBoolean stopped = new AtomicBoolean(false);
        private final AtomicLong publishedCount = new AtomicLong(0);
        private final AtomicLong consumedApplied = new AtomicLong(0);
        private final AtomicLong worksCompleted = new AtomicLong(0);
        private final AtomicLong offersCreated = new AtomicLong(0);
        private final AtomicLong brokerErrors = new AtomicLong(0);

        private volatile ScheduledExecutorService executor;
        private volatile Connection mqConnection;
        private volatile Channel mqChannel;
        private volatile WaitlistMqPipeline pipeline;

        public WaitlistBackgroundWorker(
            IdentityService identity, WaitlistService waitlistService, boolean enabled,
            String mqHost, int mqPort, String mqUser, String mqPassword, String queuePrefix, long tickMs
        ) {
            this.identity = identity;
            this.waitlistService = waitlistService;
            this.enabled = enabled;
            this.mqHost = mqHost;
            this.mqPort = mqPort;
            this.mqUser = mqUser;
            this.mqPassword = mqPassword;
            this.queuePrefix = queuePrefix;
            this.tickMs = Math.max(50L, tickMs);
        }

        @Override
        public void onApplicationEvent(ApplicationReadyEvent event) {
            if (enabled) startWorker();
        }

        private synchronized void startWorker() {
            if (stopped.get() || running.get()) return;
            this.pipeline = new WaitlistMqPipeline(identity.dataSource(), waitlistService, queuePrefix);
            ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "medslot-waitlist-worker");
                t.setDaemon(true);
                return t;
            });
            this.executor = exec;
            this.running.set(true);
            exec.scheduleWithFixedDelay(this::tick, tickMs, tickMs, TimeUnit.MILLISECONDS);
        }

        private void tick() {
            if (!running.get() || stopped.get()) return;
            // 1. MQ publish + consume (best-effort if broker is reachable; never blocks work claiming on PG!)
            if (mqPassword != null && !mqPassword.isBlank()) {
                try {
                    Channel ch = ensureChannel();
                    if (ch != null) {
                        int pub = pipeline.publishPendingReleaseEvents(ch, 20, Duration.ofSeconds(15));
                        if (pub > 0) publishedCount.addAndGet(pub);
                        var stats = pipeline.consumeAvailable(ch, 20);
                        if (stats.applied() > 0) consumedApplied.addAndGet(stats.applied());
                    }
                } catch (Exception ex) {
                    brokerErrors.incrementAndGet();
                    closeChannelQuietly();
                    LOG.debug("WaitlistBackgroundWorker MQ tick skipped: {}", ex.getClass().getSimpleName());
                }
            }

            // 2. Sweep any due CHANGE waitlist offers (independent of ordinary booking_hold expiry!)
            try {
                waitlistService.sweepDueChangeOffers(20);
            } catch (Exception ex) {
                LOG.debug("WaitlistBackgroundWorker CHANGE expiry sweep skipped: {}", ex.getClass().getSimpleName());
            }

            // 3. Claim & process up to 2 due waitlist_work items per tick
            for (int i = 0; i < 2; i++) {
                if (!running.get() || stopped.get()) break;
                try {
                    var claimed = waitlistService.claimNextWork(Duration.ofSeconds(15));
                    if (claimed.isEmpty()) break;
                    var res = waitlistService.processClaimedWork(claimed.get());
                    worksCompleted.incrementAndGet();
                    if (res.createdOfferId() != null) offersCreated.incrementAndGet();
                } catch (Exception ex) {
                    LOG.warn("WaitlistBackgroundWorker work tick failed: {}", ex.getClass().getSimpleName());
                    break;
                }
            }
        }

        private synchronized Channel ensureChannel() throws Exception {
            if (stopped.get()) return null;
            if (mqChannel != null && mqChannel.isOpen() && mqConnection != null && mqConnection.isOpen()) {
                return mqChannel;
            }
            closeChannelQuietly();
            var cf = new ConnectionFactory();
            cf.setHost(mqHost);
            cf.setPort(mqPort);
            cf.setUsername(mqUser);
            cf.setPassword(mqPassword);
            cf.setConnectionTimeout(2000);
            mqConnection = cf.newConnection("medslot-waitlist-worker");
            mqChannel = mqConnection.createChannel();
            pipeline.declareTopology(mqChannel);
            return mqChannel;
        }

        private synchronized void closeChannelQuietly() {
            try { if (mqChannel != null) mqChannel.close(); } catch (Exception ignored) {}
            try { if (mqConnection != null) mqConnection.close(); } catch (Exception ignored) {}
            mqChannel = null;
            mqConnection = null;
        }

        public synchronized void stopAndAwait() {
            stopped.set(true);
            running.set(false);
            ScheduledExecutorService exec = this.executor;
            this.executor = null;
            if (exec != null) {
                exec.shutdown();
                try {
                    if (!exec.awaitTermination(5, TimeUnit.SECONDS)) {
                        exec.shutdownNow();
                        exec.awaitTermination(2, TimeUnit.SECONDS);
                    }
                } catch (InterruptedException ie) {
                    exec.shutdownNow();
                    Thread.currentThread().interrupt();
                }
            }
            closeChannelQuietly();
        }

        public long publishedCount() { return publishedCount.get(); }
        public long consumedApplied() { return consumedApplied.get(); }
        public long worksCompleted() { return worksCompleted.get(); }
        public long offersCreated() { return offersCreated.get(); }
        public long brokerErrors() { return brokerErrors.get(); }
        public boolean isThreadTerminated() { return executor == null || executor.isTerminated(); }

        @Override public void start() {}
        @Override public void stop() { stopAndAwait(); }
        @Override public boolean isRunning() { return running.get(); }
        @Override public boolean isAutoStartup() { return false; }
        @Override public void destroy() { stopAndAwait(); }
    }
}
