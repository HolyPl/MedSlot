package com.medslot.server.incident;

import com.medslot.infrastructure.booking.DelayImpactDetector;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.incident.IncidentMqPipeline;
import com.medslot.infrastructure.incident.IncidentRecoveryAnalyzer;
import com.medslot.infrastructure.incident.IncidentService;
import com.medslot.infrastructure.incident.RecoveryAuthorizationService;
import com.medslot.infrastructure.incident.RecoveryCaseService;
import com.medslot.infrastructure.incident.RecoveryPlanService;
import com.medslot.infrastructure.incident.RecoveryPublishService;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import com.rabbitmq.client.ConnectionFactory;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;

/**
 * Spring wiring for Module 7 incident management, recovery input analyzer, and MQ/PG background worker (D-M07-01 r1).
 */
@Configuration
@Profile("identity")
public class IncidentConfiguration {
    private static final Logger LOG = LoggerFactory.getLogger(IncidentConfiguration.class);

    @Bean
    public IncidentService incidentService(IdentityService identity, DelayImpactDetector delayImpactDetector) {
        var outbox = new TransactionalOutbox(identity.dataSource());
        var svc = new IncidentService(identity.dataSource(), identity, outbox);
        // Wire automatic overrun reporting from Module 6 DelayImpactDetector into Module 7 IncidentService
        delayImpactDetector.setOverrunIncidentHook(svc::reportAutomaticOverrunInTx);
        return svc;
    }

    @Bean
    public IncidentRecoveryAnalyzer incidentRecoveryAnalyzer(IdentityService identity) {
        return new IncidentRecoveryAnalyzer(identity.dataSource(), identity, new TransactionalOutbox(identity.dataSource()));
    }

    @Bean
    public RecoveryPlanService recoveryPlanService(IdentityService identity) {
        return new RecoveryPlanService(identity.dataSource(), identity, new TransactionalOutbox(identity.dataSource()));
    }

    @Bean
    public RecoveryAuthorizationService recoveryAuthorizationService(IdentityService identity) {
        return new RecoveryAuthorizationService(identity.dataSource(), identity);
    }

    @Bean
    public RecoveryPublishService recoveryPublishService(IdentityService identity) {
        return new RecoveryPublishService(identity.dataSource(), identity, new TransactionalOutbox(identity.dataSource()));
    }

    @Bean
    public RecoveryCaseService recoveryCaseService(IdentityService identity) {
        return new RecoveryCaseService(identity.dataSource(), identity, new TransactionalOutbox(identity.dataSource()));
    }

    @Bean(destroyMethod = "close")
    public IncidentMqPipeline incidentMqPipeline(
        IdentityService identity,
        IncidentRecoveryAnalyzer analyzer,
        RecoveryPlanService recoveryPlanService,
        @Value("${medslot.mq.host:127.0.0.1}") String mqHost,
        @Value("${medslot.mq.port:55672}") int mqPort,
        @Value("${medslot.mq.user:medslot}") String mqUser,
        @Value("${medslot.mq.password:}") String mqPassword,
        @Value("${medslot.db.schema:public}") String schema,
        @Value("${medslot.incident.mq-namespace:}") String mqNamespace
    ) {
        var cf = new ConnectionFactory();
        cf.setHost(mqHost);
        cf.setPort(mqPort);
        cf.setUsername(mqUser);
        if (mqPassword != null && !mqPassword.isBlank()) cf.setPassword(mqPassword);
        cf.setConnectionTimeout(2_000);
        String ns = (mqNamespace != null && !mqNamespace.isBlank()) ? mqNamespace.trim() : ("medslot-" + schema);
        return new IncidentMqPipeline(identity.dataSource(), identity, analyzer, recoveryPlanService, cf, ns);
    }

    @Bean
    public IncidentBackgroundWorker incidentBackgroundWorker(
        IncidentRecoveryAnalyzer analyzer,
        RecoveryPlanService recoveryPlanService,
        RecoveryCaseService recoveryCaseService,
        IncidentMqPipeline mqPipeline,
        @Value("${medslot.incident.worker-poll-ms:3000}") long pollMs,
        @Value("${medslot.incident.mq-enabled:false}") boolean mqEnabled
    ) {
        return new IncidentBackgroundWorker(analyzer, recoveryPlanService, recoveryCaseService, mqPipeline, pollMs, mqEnabled);
    }

    public static final class IncidentBackgroundWorker implements SmartLifecycle {
        private final IncidentRecoveryAnalyzer analyzer;
        private final RecoveryPlanService recoveryPlanService;
        private final RecoveryCaseService recoveryCaseService;
        private final IncidentMqPipeline mqPipeline;
        private final long pollMs;
        private final boolean mqEnabled;
        private final AtomicBoolean running = new AtomicBoolean(false);
        private final AtomicLong ticks = new AtomicLong();
        private final AtomicLong completed = new AtomicLong();
        private final AtomicLong mqPublished = new AtomicLong();
        private final AtomicLong mqConsumed = new AtomicLong();
        private final AtomicLong expiredReviewsSwept = new AtomicLong();
        private volatile ScheduledExecutorService executor;

        public IncidentBackgroundWorker(IncidentRecoveryAnalyzer analyzer, RecoveryPlanService recoveryPlanService,
                                        RecoveryCaseService recoveryCaseService,
                                        IncidentMqPipeline mqPipeline, long pollMs, boolean mqEnabled) {
            this.analyzer = analyzer;
            this.recoveryPlanService = recoveryPlanService;
            this.recoveryCaseService = recoveryCaseService;
            this.mqPipeline = mqPipeline;
            this.pollMs = Math.max(200L, pollMs);
            this.mqEnabled = mqEnabled;
        }

        @EventListener(ApplicationReadyEvent.class)
        public void onReady() {
            if (running.compareAndSet(false, true)) {
                executor = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "medslot-incident-worker");
                    t.setDaemon(true);
                    return t;
                });
                executor.scheduleWithFixedDelay(this::tickSafely, pollMs, pollMs, TimeUnit.MILLISECONDS);
            }
        }

        private void tickSafely() {
            if (!running.get()) return;
            try {
                if (mqEnabled && mqPipeline != null) {
                    var pub = mqPipeline.publishPendingOutbox(16);
                    mqPublished.addAndGet(pub.published());
                    var con = mqPipeline.pollAndConsume(16);
                    mqConsumed.addAndGet(con.processed());
                }
                var sum = analyzer.runOneTick();
                if (recoveryPlanService != null) {
                    recoveryPlanService.runOneSolveTick();
                }
                if (recoveryCaseService != null) {
                    int swept = recoveryCaseService.sweepUnattendedExpiredReviews();
                    if (swept > 0) expiredReviewsSwept.addAndGet(swept);
                }
                ticks.incrementAndGet();
                completed.addAndGet(sum.completed());
            } catch (Exception ex) {
                if (running.get()) {
                    LOG.warn("IncidentBackgroundWorker tick failed: {}", ex.getClass().getSimpleName());
                }
            }
        }

        public long ticks() { return ticks.get(); }
        public long completed() { return completed.get(); }
        public long mqPublished() { return mqPublished.get(); }
        public long mqConsumed() { return mqConsumed.get(); }
        public long expiredReviewsSwept() { return expiredReviewsSwept.get(); }

        public void stopAndAwait() {
            running.set(false);
            ScheduledExecutorService ex = executor;
            executor = null;
            if (ex != null) {
                ex.shutdownNow();
                try { ex.awaitTermination(5, TimeUnit.SECONDS); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            }
            if (mqPipeline != null) mqPipeline.close();
        }

        @Override public void start() {}
        @Override public void stop() { stopAndAwait(); }
        @Override public boolean isRunning() { return running.get(); }
        @Override public int getPhase() { return Integer.MAX_VALUE - 4; }
    }
}
