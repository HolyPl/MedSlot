package com.medslot.infrastructure.outbox;

import java.time.Duration;
import java.util.List;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Short, atomic SQL operations; never hold a DB transaction over broker IO. */
public final class OutboxDeliveryStore {
    public record Claim(String eventId,String tenantId,String envelope,long token,java.util.UUID traceId,java.util.UUID correlationId,java.util.UUID parentId,java.util.UUID publicationSpan,com.medslot.infrastructure.observation.Observation observation) {
        public Claim(String eventId,String tenantId,String envelope,long token){this(eventId,tenantId,envelope,token,null,null,null,java.util.UUID.randomUUID(),null);}
        public java.util.Map<String,Object> traceHeaders(){return com.medslot.infrastructure.observation.Observation.headers(traceId,correlationId,publicationSpan);}
    }
    private final DataSource dataSource;
    private final String traceProjection;
    private Claim mapped(java.sql.ResultSet r)throws java.sql.SQLException{return new Claim(r.getString(1),r.getString(2),r.getString(3),r.getLong(4),r.getObject(5,java.util.UUID.class),r.getObject(6,java.util.UUID.class),r.getObject(7,java.util.UUID.class),java.util.UUID.randomUUID(),com.medslot.infrastructure.observation.Observation.forDataSource(dataSource));}
    private final JdbcTemplate jdbc;
    private final int maxAttempts;
    public OutboxDeliveryStore(DataSource ds, int maxAttempts) {
        if (maxAttempts < 1) throw new IllegalArgumentException("maxAttempts must be positive");
        this.dataSource=ds;this.jdbc = new JdbcTemplate(ds); this.maxAttempts = maxAttempts;
        boolean traced=Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=current_schema() AND table_name='outbox_event' AND column_name='trace_id')",Boolean.class));
        this.traceProjection=traced?"e.trace_id,e.correlation_id,e.trace_parent_id":"NULL::uuid,NULL::uuid,NULL::uuid";
    }
    private static void outsideTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Delivery must run outside business transactions");
    }
    public List<Claim> claim(int limit, Duration lease) {
        return claimInternal(null, null, limit, lease);
    }

    /** Scoped lease claim restricted to one tenant and one eventType (D-M03-06 §5 Group E). */
    public List<Claim> claimForTenantAndEventType(String tenantId, String eventType, int limit, Duration lease) {
        if (tenantId == null || tenantId.isBlank() || eventType == null || eventType.isBlank()) {
            throw new IllegalArgumentException("tenantId and eventType are required");
        }
        return claimInternal(tenantId, eventType, limit, lease);
    }

    /** Scoped lease claim across all tenants restricted to one eventType (D-M05-01 §5.2). */
    public List<Claim> claimForEventType(String eventType, int limit, Duration lease) {
        outsideTransaction();
        if (eventType == null || eventType.isBlank()) throw new IllegalArgumentException("eventType is required");
        if (limit < 1 || limit > 100 || lease.isNegative() || lease.toMillis() <= 0 || lease.toMillis() > 300000)
            throw new IllegalArgumentException("Invalid delivery batch or lease");
        jdbc.update("""
            UPDATE outbox_event SET delivery_state='FAILED', lease_until=NULL,
              last_error_code='LEASE_EXHAUSTED'
            WHERE event_id IN (SELECT event_id FROM outbox_event
              WHERE envelope->>'eventType'=?
                AND delivery_state='IN_FLIGHT' AND lease_until<=clock_timestamp()
                AND attempt_count>=? ORDER BY created_at,event_id LIMIT ? FOR UPDATE SKIP LOCKED)
            """, eventType, maxAttempts, limit);
        return jdbc.query("""
            WITH candidates AS (
              SELECT event_id FROM outbox_event
              WHERE envelope->>'eventType'=? AND attempt_count < ? AND
                ((delivery_state='PENDING' AND next_attempt_at<=clock_timestamp()) OR
                 (delivery_state='IN_FLIGHT' AND lease_until<=clock_timestamp()))
              ORDER BY created_at,event_id LIMIT ? FOR UPDATE SKIP LOCKED
            )
            UPDATE outbox_event e SET delivery_state='IN_FLIGHT',
              delivery_token=e.delivery_token+1, attempt_count=e.attempt_count+1,
              lease_until=clock_timestamp()+(? * interval '1 millisecond')
            FROM candidates c WHERE e.event_id=c.event_id
            RETURNING e.event_id, e.tenant_id, e.envelope::text, e.delivery_token,
            """+traceProjection, (rs, n) -> mapped(rs),
            eventType, maxAttempts, limit, lease.toMillis());
    }

    private List<Claim> claimInternal(String tenantId, String eventType, int limit, Duration lease) {
        outsideTransaction();
        if (limit < 1 || limit > 100 || lease.isNegative() || lease.toMillis() <= 0 || lease.toMillis() > 300000)
            throw new IllegalArgumentException("Invalid delivery batch or lease");
        boolean scoped = (tenantId != null && eventType != null);
        // Bounded exhaustion recovery; expired final attempts cannot stay stuck forever.
        if (scoped) {
            jdbc.update("""
                UPDATE outbox_event SET delivery_state='FAILED', lease_until=NULL,
                  last_error_code='LEASE_EXHAUSTED'
                WHERE event_id IN (SELECT event_id FROM outbox_event
                  WHERE tenant_id=? AND envelope->>'eventType'=?
                    AND delivery_state='IN_FLIGHT' AND lease_until<=clock_timestamp()
                    AND attempt_count>=? ORDER BY created_at,event_id LIMIT ? FOR UPDATE SKIP LOCKED)
                """, tenantId, eventType, maxAttempts, limit);
            return jdbc.query("""
                WITH candidates AS (
                  SELECT event_id FROM outbox_event
                  WHERE tenant_id=? AND envelope->>'eventType'=? AND attempt_count < ? AND
                    ((delivery_state='PENDING' AND next_attempt_at<=clock_timestamp()) OR
                     (delivery_state='IN_FLIGHT' AND lease_until<=clock_timestamp()))
                  ORDER BY created_at,event_id LIMIT ? FOR UPDATE SKIP LOCKED
                )
                UPDATE outbox_event e SET delivery_state='IN_FLIGHT',
                  delivery_token=e.delivery_token+1, attempt_count=e.attempt_count+1,
                  lease_until=clock_timestamp()+(? * interval '1 millisecond')
                FROM candidates c WHERE e.event_id=c.event_id
                RETURNING e.event_id,e.tenant_id,e.envelope::text,e.delivery_token,
                """+traceProjection, (r,n) -> mapped(r),
                tenantId, eventType, maxAttempts, limit, lease.toMillis());
        }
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
            RETURNING e.event_id,e.tenant_id,e.envelope::text,e.delivery_token,
            """+traceProjection, (r,n) -> mapped(r),
            maxAttempts, limit, lease.toMillis());
    }
    public boolean published(Claim claim) {
        outsideTransaction();
        boolean accepted=jdbc.update("""
            UPDATE outbox_event SET delivery_state='PUBLISHED',published_at=clock_timestamp(),
              lease_until=NULL,last_error_code=NULL
            WHERE event_id=? AND delivery_token=? AND delivery_state='IN_FLIGHT'
              AND lease_until>clock_timestamp()
            """, claim.eventId(),claim.token()) == 1;
        if(claim.observation()!=null)claim.observation().mqConnected(true);
        if(claim.observation()!=null && claim.traceId()!=null){try(var trace=claim.observation().publication(java.util.UUID.fromString(claim.tenantId()),claim.traceId(),claim.correlationId(),claim.publicationSpan(),claim.parentId())){com.medslot.infrastructure.observation.Observation.emit(com.medslot.infrastructure.observation.Observation.Operation.MQ,com.medslot.infrastructure.observation.Observation.Stage.PUBLISH,accepted?com.medslot.infrastructure.observation.Observation.Outcome.OK:com.medslot.infrastructure.observation.Observation.Outcome.UNKNOWN,com.medslot.infrastructure.observation.Observation.Reason.NONE,System.nanoTime(),null);claim.observation().mqConnected(true);}}
        return accepted;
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
