package com.medslot.infrastructure.outbox;

import java.time.Duration;
import java.util.List;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Short, atomic SQL operations; never hold a DB transaction over broker IO. */
public final class OutboxDeliveryStore {
    public record Claim(String eventId, String tenantId, String envelope, long token) {}
    private final JdbcTemplate jdbc;
    private final int maxAttempts;
    public OutboxDeliveryStore(DataSource ds, int maxAttempts) {
        if (maxAttempts < 1) throw new IllegalArgumentException("maxAttempts must be positive");
        this.jdbc = new JdbcTemplate(ds); this.maxAttempts = maxAttempts;
    }
    private static void outsideTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Delivery must run outside business transactions");
    }
    public List<Claim> claim(int limit, Duration lease) {
        outsideTransaction();
        if (limit < 1 || limit > 100 || lease.isNegative() || lease.toMillis() <= 0 || lease.toMillis() > 300000)
            throw new IllegalArgumentException("Invalid delivery batch or lease");
        // Bounded exhaustion recovery; expired final attempts cannot stay stuck forever.
        jdbc.update("""
            UPDATE outbox_event SET delivery_state='FAILED', lease_until=NULL,
              last_error_code='LEASE_EXHAUSTED'
            WHERE event_id IN (SELECT event_id FROM outbox_event
              WHERE delivery_state='IN_FLIGHT' AND lease_until<=clock_timestamp()
                AND attempt_count>=? ORDER BY created_at,event_id LIMIT ? FOR UPDATE SKIP LOCKED)
            """, maxAttempts, limit);
        return jdbc.query("""
            WITH candidates AS (
              SELECT event_id FROM outbox_event WHERE attempt_count < ? AND
                ((delivery_state='PENDING' AND next_attempt_at<=clock_timestamp()) OR
                 (delivery_state='IN_FLIGHT' AND lease_until<=clock_timestamp()))
              ORDER BY created_at,event_id LIMIT ? FOR UPDATE SKIP LOCKED
            )
            UPDATE outbox_event e SET delivery_state='IN_FLIGHT',
              delivery_token=e.delivery_token+1, attempt_count=e.attempt_count+1,
              lease_until=clock_timestamp()+(? * interval '1 millisecond')
            FROM candidates c WHERE e.event_id=c.event_id
            RETURNING e.event_id,e.tenant_id,e.envelope::text,e.delivery_token
            """, (r,n) -> new Claim(r.getString(1),r.getString(2),r.getString(3),r.getLong(4)),
            maxAttempts, limit, lease.toMillis());
    }
    public boolean published(Claim claim) {
        outsideTransaction();
        return jdbc.update("""
            UPDATE outbox_event SET delivery_state='PUBLISHED',published_at=clock_timestamp(),
              lease_until=NULL,last_error_code=NULL
            WHERE event_id=? AND delivery_token=? AND delivery_state='IN_FLIGHT'
              AND lease_until>clock_timestamp()
            """, claim.eventId(),claim.token()) == 1;
    }
    public boolean failed(Claim claim, Duration backoff) {
        outsideTransaction();
        if (backoff.isNegative() || backoff.toMillis()>3600000) throw new IllegalArgumentException("Invalid backoff");
        return jdbc.update("""
            UPDATE outbox_event SET delivery_state=CASE WHEN attempt_count>=? THEN 'FAILED' ELSE 'PENDING' END,
              next_attempt_at=clock_timestamp()+(? * interval '1 millisecond'),
              lease_until=NULL,last_error_code='BROKER_UNCONFIRMED'
            WHERE event_id=? AND delivery_token=? AND delivery_state='IN_FLIGHT'
              AND lease_until>clock_timestamp()
            """,maxAttempts,backoff.toMillis(),claim.eventId(),claim.token()) == 1;
    }
}
