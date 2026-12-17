package com.medslot.server.fulfillment;

import com.medslot.infrastructure.booking.DelayImpactDetector;
import com.medslot.infrastructure.booking.InternalFulfillmentService;
import com.medslot.infrastructure.identity.IdentityService;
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
 * Spring wiring for Module 6 onsite fulfillment & bounded background delay-impact scanner (D-M06-01 r1).
 */
@Configuration
@Profile("identity")
public class FulfillmentConfiguration {
    private static final Logger LOG = LoggerFactory.getLogger(FulfillmentConfiguration.class);

    @Bean
    public InternalFulfillmentService internalFulfillmentService(IdentityService identity) {
        return new InternalFulfillmentService(identity.dataSource(), identity);
    }

    @Bean
    public DelayImpactDetector delayImpactDetector(IdentityService identity) {
        return new DelayImpactDetector(identity.dataSource(), identity);
    }

    @Bean
    public DelayImpactBackgroundScanner delayImpactBackgroundScanner(
        DelayImpactDetector detector,
        @Value("${medslot.fulfillment.delay-scan-interval-ms:5000}") long scanIntervalMs
    ) {
        return new DelayImpactBackgroundScanner(detector, scanIntervalMs);
    }

    public static final class DelayImpactBackgroundScanner implements SmartLifecycle {
        private final DelayImpactDetector detector;
        private final long scanIntervalMs;
        private final AtomicBoolean running = new AtomicBoolean(false);
        private final AtomicLong roundsExecuted = new AtomicLong();
        private final AtomicLong impactsMarked = new AtomicLong();
        private final AtomicLong failures = new AtomicLong();
        private volatile ScheduledExecutorService executor;

        public DelayImpactBackgroundScanner(DelayImpactDetector detector, long scanIntervalMs) {
            this.detector = detector;
            this.scanIntervalMs = Math.max(500L, scanIntervalMs);
        }

        @EventListener(ApplicationReadyEvent.class)
        public void onReady() {
            if (running.compareAndSet(false, true)) {
                executor = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "medslot-delay-scanner");
                    t.setDaemon(true);
                    return t;
                });
                executor.scheduleWithFixedDelay(this::tickSafely, scanIntervalMs, scanIntervalMs, TimeUnit.MILLISECONDS);
            }
        }

        private void tickSafely() {
            if (!running.get()) return;
            try {
                var sum = detector.runBoundedScanRound(null);
                roundsExecuted.incrementAndGet();
                if (sum.impactsMarked() > 0) {
                    impactsMarked.addAndGet(sum.impactsMarked());
                }
            } catch (Exception ex) {
                if (running.get()) {
                    failures.incrementAndGet();
                    LOG.warn("DelayImpactBackgroundScanner tick failed: {}", ex.getClass().getSimpleName());
                }
            }
        }

        public long roundsExecuted() { return roundsExecuted.get(); }
        public long impactsMarked() { return impactsMarked.get(); }
        public long failures() { return failures.get(); }

        public void stopAndAwait() {
            running.set(false);
            ScheduledExecutorService ex = executor;
            executor = null;
            if (ex != null) {
                ex.shutdownNow();
                try {
                    ex.awaitTermination(5, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        @Override public void start() {}
        @Override public void stop() { stopAndAwait(); }
        @Override public boolean isRunning() { return running.get(); }
        @Override public int getPhase() { return Integer.MAX_VALUE - 5; }
    }
}
