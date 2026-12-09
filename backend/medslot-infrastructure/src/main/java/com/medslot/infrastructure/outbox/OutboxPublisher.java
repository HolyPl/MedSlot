package com.medslot.infrastructure.outbox;

import java.time.Duration;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Explicit bounded tick; scheduling/worker lifecycle is not introduced here. */
public final class OutboxPublisher {
    @FunctionalInterface public interface Transport {
        void publishConfirmed(OutboxDeliveryStore.Claim event) throws Exception;
    }
    private final OutboxDeliveryStore store;
    private final Transport transport;
    private final Duration lease, backoff;
    public OutboxPublisher(OutboxDeliveryStore store, Transport transport, Duration lease, Duration backoff) {
        this.store=store; this.transport=transport; this.lease=lease; this.backoff=backoff;
    }
    public int tick(int batchSize) { return tick(batchSize, () -> {}); }
    // Package-local deterministic crash barrier: tests throw Error after broker confirm, before mark.
    int tick(int batchSize, Runnable afterConfirm) {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Publisher cannot join a business transaction");
        int confirmed=0;
        for (var event : store.claim(batchSize,lease)) {
            try { transport.publishConfirmed(event); }
            catch (Exception failure) {
                store.failed(event,backoff);
                if (failure instanceof InterruptedException) {
                    Thread.currentThread().interrupt(); break;
                }
                continue;
            }
            afterConfirm.run();
            if (store.published(event)) confirmed++;
        }
        return confirmed;
    }
}
