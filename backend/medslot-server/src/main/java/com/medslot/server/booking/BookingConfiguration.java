package com.medslot.server.booking;

import com.medslot.domain.scheduling.TieredOrderScheduler.CpSatDelegate;
import com.medslot.infrastructure.availability.CpSatSubprocessClient;
import com.medslot.infrastructure.booking.HoldExpiryPipeline;
import com.medslot.infrastructure.booking.SchedulePlanService;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.inbox.TransactionalInbox;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import java.time.Duration;
import java.util.*;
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
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Wires PATIENT-self booking plan/hold/confirm/change services, Linux Docker CP-SAT subprocess client,
 * lifecycle-managed PG hold expiry sweeper, and optional application-driven RabbitMQ HoldExpiryMqWorker (D-M04-02 §2).
 */
@Configuration
@Profile("identity")
public class BookingConfiguration {
    private static final Logger LOG = LoggerFactory.getLogger(BookingConfiguration.class);

    @Bean
    SchedulePlanService schedulePlanService(
        IdentityService identity,
        @Value("${medslot.solver.classpath:}") String solverClasspath,
        @Value("${medslot.solver.java-executable:java}") String javaExecutable,
        @Value("${medslot.solver.max-concurrency:2}") int maxConcurrency,
        @Value("${medslot.booking.solve-budget-ms:5000}") long solveBudgetMs
    ) {
        String cp = (solverClasspath != null && !solverClasspath.isBlank())
            ? solverClasspath
            : System.getenv("MEDSLOT_SOLVER_CLASSPATH");
        CpSatDelegate delegate = null;
        if (cp != null && !cp.isBlank() && System.getProperty("os.name", "").toLowerCase().contains("linux")) {
            delegate = new CpSatSubprocessClient(javaExecutable, cp, Math.max(1, maxConcurrency));
        }
        return new SchedulePlanService(identity.dataSource(), identity, delegate, solveBudgetMs);
    }

    @Bean
    HoldExpirySweeper holdExpirySweeper(
        SchedulePlanService bookingService,
        @Value("${medslot.booking.expiry-sweep-ms:5000}") long delayMs,
        @Value("${medslot.booking.expiry-sweep-initial-ms:5000}") long initialDelayMs
    ) {
        return new HoldExpirySweeper(bookingService, initialDelayMs, delayMs);
    }

    @Bean
    HoldExpiryMqWorker holdExpiryMqWorker(
        IdentityService identity,
        @Value("${medslot.mq.expiry-worker.enabled:false}") boolean enabled,
        @Value("${medslot.mq.host:127.0.0.1}") String mqHost,
        @Value("${medslot.mq.port:55672}") int mqPort,
        @Value("${medslot.mq.user:medslot}") String mqUser,
        @Value("${medslot.mq.password:}") String mqPassword,
        @Value("${medslot.mq.expiry-worker.queue-prefix:ms.app}") String queuePrefix,
        @Value("${medslot.mq.expiry-worker.tick-ms:500}") long tickMs
    ) {
        String resolvedPass = (mqPassword != null && !mqPassword.isBlank())
            ? mqPassword
            : System.getenv().getOrDefault("MEDSLOT_MQ_PASSWORD", "");
        return new HoldExpiryMqWorker(identity, enabled, mqHost, mqPort, mqUser, resolvedPass, queuePrefix, tickMs);
    }

    /**
     * Lifecycle-managed bounded PG expiry sweeper (up to 50 due holds per tick):
     * - Starts ONLY after ApplicationReadyEvent (guaranteeing Flyway migrations & beans are ready).
     * - Stops & drains in-flight work cleanly on SmartLifecycle.stop() / test @AfterAll before schema drop.
     */
    public static final class HoldExpirySweeper
        implements ApplicationListener<ApplicationReadyEvent>, SmartLifecycle, DisposableBean {

        private final SchedulePlanService service;
        private final long initialDelayMs;
        private final long delayMs;
        private final AtomicBoolean running = new AtomicBoolean(false);
        private final AtomicBoolean stopped = new AtomicBoolean(false);
        private final AtomicLong ticks = new AtomicLong(0);
        private final AtomicLong releasedTotal = new AtomicLong(0);
        private final AtomicLong failures = new AtomicLong(0);
        private volatile ScheduledExecutorService executor;

        public HoldExpirySweeper(SchedulePlanService service, long initialDelayMs, long delayMs) {
            this.service = service;
            this.initialDelayMs = Math.max(50L, initialDelayMs);
            this.delayMs = Math.max(50L, delayMs);
        }

        @Override
        public void onApplicationEvent(ApplicationReadyEvent event) {
            startSweeper();
        }

        private synchronized void startSweeper() {
            if (stopped.get() || running.get()) return;
            ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "medslot-hold-sweeper");
                t.setDaemon(true);
                return t;
            });
            this.executor = exec;
            this.running.set(true);
            exec.scheduleWithFixedDelay(this::sweep, initialDelayMs, delayMs, TimeUnit.MILLISECONDS);
        }

        public void sweep() {
            if (!running.get() || stopped.get()) return;
            try {
                ticks.incrementAndGet();
                int released = service.sweepDueHolds(50);
                if (released > 0) {
                    releasedTotal.addAndGet(released);
                    LOG.info("HoldExpirySweeper released {} expired holds", released);
                }
            } catch (Exception ex) {
                failures.incrementAndGet();
                LOG.warn("HoldExpirySweeper tick failed: {}", ex.getClass().getSimpleName());
            }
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
        }

        public long ticks() { return ticks.get(); }
        public long releasedTotal() { return releasedTotal.get(); }
        public long failures() { return failures.get(); }

        @Override public void start() {}
        @Override public void stop() { stopAndAwait(); }
        @Override public void destroy() { stopAndAwait(); }
        @Override public boolean isRunning() { return running.get(); }
        @Override public boolean isAutoStartup() { return false; }
        @Override public int getPhase() { return Integer.MAX_VALUE; }
    }

    /**
     * Application-driven RabbitMQ reliable hold expiry worker (D-M04-02 §2):
     * Drives DurableTimer.scan -> Outbox(HoldExpiryDue) -> RabbitMQ -> TransactionalInbox + releaseExpiredHoldInTx -> ACK.
     * Network I/O strictly stays outside PG write transactions.
     */
    public static final class HoldExpiryMqWorker
        implements ApplicationListener<ApplicationReadyEvent>, SmartLifecycle, DisposableBean {

        private final IdentityService identity;
        private final HoldExpiryPipeline pipeline;
        private final JdbcTemplate jdbc;
        private final boolean enabled;
        private final String mqHost;
        private final int mqPort;
        private final String mqUser;
        private final String mqPassword;
        private final String queuePrefix;
        private final long tickMs;
        private final AtomicBoolean running = new AtomicBoolean(false);
        private final AtomicBoolean stopped = new AtomicBoolean(false);
        private final AtomicLong timersFired = new AtomicLong();
        private final AtomicLong published = new AtomicLong();
        private final AtomicLong consumedApplied = new AtomicLong();
        private final AtomicLong consumedDuplicate = new AtomicLong();
        private final AtomicLong brokerErrors = new AtomicLong();
        private volatile ScheduledExecutorService executor;
        private volatile long backoffUntilMs = 0L;
        private volatile int consecutiveErrors = 0;

        public HoldExpiryMqWorker(IdentityService identity, boolean enabled, String mqHost, int mqPort,
                                  String mqUser, String mqPassword, String queuePrefix, long tickMs) {
            this.identity = identity;
            this.pipeline = new HoldExpiryPipeline(identity.dataSource(), identity);
            this.jdbc = new JdbcTemplate(identity.dataSource());
            this.enabled = enabled;
            this.mqHost = mqHost;
            this.mqPort = mqPort;
            this.mqUser = mqUser;
            this.mqPassword = mqPassword;
            this.queuePrefix = queuePrefix;
            this.tickMs = Math.max(100L, tickMs);
        }

        @Override
        public void onApplicationEvent(ApplicationReadyEvent event) {
            if (!enabled) return;
            startWorker();
        }

        private synchronized void startWorker() {
            if (stopped.get() || running.get()) return;
            ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "medslot-hold-expiry-mq");
                t.setDaemon(true);
                return t;
            });
            this.executor = exec;
            this.running.set(true);
            exec.scheduleWithFixedDelay(this::tick, tickMs, tickMs, TimeUnit.MILLISECONDS);
        }

        void tick() {
            if (!running.get() || stopped.get()) return;
            if (System.currentTimeMillis() < backoffUntilMs) return;
            try {
                // 1. Fire due DurableTimer rows into outbox_event (short PG tx, no broker I/O)
                int fired = pipeline.scanTimers(50);
                if (fired > 0) timersFired.addAndGet(fired);

                // 2. Find tenants with unpublished HoldExpiryDue or recently active holds (bounded 20)
                List<String> tenantIds = jdbc.queryForList("""
                    SELECT DISTINCT tenant_id FROM outbox_event
                    WHERE envelope->>'eventType' = 'HoldExpiryDue'
                      AND (published_at IS NULL OR created_at > clock_timestamp() - interval '5 minutes')
                    LIMIT 20
                    """, String.class);
                if (tenantIds.isEmpty()) return;

                var cf = new ConnectionFactory();
                cf.setHost(mqHost);
                cf.setPort(mqPort);
                cf.setUsername(mqUser);
                cf.setPassword(mqPassword);
                cf.setConnectionTimeout(2000);
                try (Connection conn = cf.newConnection(); Channel ch = conn.createChannel()) {
                    consecutiveErrors = 0;
                    for (String tidStr : tenantIds) {
                        if (!running.get() || stopped.get()) break;
                        UUID tid = UUID.fromString(tidStr);
                        String queue = HoldExpiryPipeline.declareTopology(ch, queuePrefix, tid);
                        int pub = pipeline.publishDueEvents(ch, tid, Duration.ofSeconds(10));
                        if (pub > 0) published.addAndGet(pub);
                        for (int i = 0; i < 50 && running.get() && !stopped.get(); i++) {
                            var res = pipeline.consumeOne(ch, queue, tid, "app-expiry-worker");
                            if (res == TransactionalInbox.Result.EMPTY) break;
                            if (res == TransactionalInbox.Result.APPLIED) consumedApplied.incrementAndGet();
                            else if (res == TransactionalInbox.Result.DUPLICATE) consumedDuplicate.incrementAndGet();
                            else if (res == TransactionalInbox.Result.RETRY) break; // prevent hot-loop on early arrival
                        }
                    }
                }
            } catch (Exception ex) {
                brokerErrors.incrementAndGet();
                consecutiveErrors = Math.min(consecutiveErrors + 1, 5);
                long delay = Math.min(10_000L, 500L << consecutiveErrors);
                backoffUntilMs = System.currentTimeMillis() + delay;
                LOG.warn("HoldExpiryMqWorker tick error (backoff {}ms): {}", delay, ex.getClass().getSimpleName());
            }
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
        }

        public long timersFired() { return timersFired.get(); }
        public long published() { return published.get(); }
        public long consumedApplied() { return consumedApplied.get(); }
        public long consumedDuplicate() { return consumedDuplicate.get(); }
        public long brokerErrors() { return brokerErrors.get(); }

        @Override public void start() {}
        @Override public void stop() { stopAndAwait(); }
        @Override public void destroy() { stopAndAwait(); }
        @Override public boolean isRunning() { return running.get(); }
        @Override public boolean isAutoStartup() { return false; }
        @Override public int getPhase() { return Integer.MAX_VALUE; }
    }
}
