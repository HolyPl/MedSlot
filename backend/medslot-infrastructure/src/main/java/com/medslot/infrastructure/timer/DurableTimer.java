package com.medslot.infrastructure.timer;

import com.medslot.infrastructure.outbox.TransactionalOutbox;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Internal one-shot durable trigger. FIRED means Outbox persisted, never that the target executed. */
public final class DurableTimer {
    public enum State { WAITING, FIRED, CANCELLED }
    private record Due(String tenant,String key,String eventId,String envelope) {}
    private final DataSource ds;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate mandatory,shortTransaction;
    private final TransactionalOutbox outbox;
    public DurableTimer(DataSource ds) {
        this.ds=ds;this.jdbc=new JdbcTemplate(ds);var manager=new DataSourceTransactionManager(ds);
        this.mandatory=new TransactionTemplate(manager);
        mandatory.setPropagationBehavior(TransactionDefinition.PROPAGATION_MANDATORY);
        this.shortTransaction=new TransactionTemplate(manager);this.outbox=new TransactionalOutbox(ds);
    }
    private void requireTransaction() {
        if(!TransactionSynchronizationManager.isActualTransactionActive()||!TransactionSynchronizationManager.hasResource(ds))
            throw new IllegalStateException("Timer creation/cancellation requires caller transaction on the same DataSource");
    }
    private static void identity(String value) {
        if(value==null||value.isBlank()||value.length()>256)throw new IllegalArgumentException("Invalid timer identity");
    }
    public State create(String trustedTenant,String timerKey,Instant dueAt,String eventId,String envelopeJson) {
        requireTransaction();
        return mandatory.execute(status->{
            identity(trustedTenant);identity(timerKey);identity(eventId);
            if(dueAt==null||dueAt.getNano()%1000!=0)throw new IllegalArgumentException("Finite microsecond precision time required");
            var due=OffsetDateTime.ofInstant(dueAt,ZoneOffset.UTC);
            if(due.getYear()<1||due.getYear()>9999)throw new IllegalArgumentException("Unsupported timer year");
            if(envelopeJson==null||envelopeJson.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>65536)
                throw new IllegalArgumentException("Invalid timer envelope size");
            if(!Boolean.TRUE.equals(jdbc.queryForObject("SELECT ?::text IS JSON OBJECT WITH UNIQUE KEYS",Boolean.class,envelopeJson)))
                throw new IllegalArgumentException("Timer envelope must be a JSON object with unique keys");
            int inserted=jdbc.update("""
                INSERT INTO durable_timer(tenant_id,timer_key,due_at,event_id,envelope)
                VALUES (?,?,?,?,?::jsonb) ON CONFLICT DO NOTHING
                """,trustedTenant,timerKey,due,eventId,envelopeJson);
            // Catch either unique constraint: identical concurrent requests may hit event_id first.
            var rows=jdbc.queryForList("""
                SELECT state,(due_at=? AND event_id=? AND envelope=?::jsonb) AS same_request
                FROM durable_timer WHERE tenant_id=? AND timer_key=? FOR UPDATE
                """,due,eventId,envelopeJson,trustedTenant,timerKey);
            if(rows.isEmpty())throw new IllegalArgumentException("Event identity already belongs to another timer");
            var row=rows.getFirst();
            if(inserted==0&&!Boolean.TRUE.equals(row.get("same_request")))
                throw new IllegalArgumentException("Timer key already binds a different request");
            return State.valueOf((String)row.get("state"));
        });
    }
    public Optional<State> cancel(String trustedTenant,String timerKey) {
        requireTransaction();
        return mandatory.execute(status->{
            identity(trustedTenant);identity(timerKey);
            var states=jdbc.query("SELECT state FROM durable_timer WHERE tenant_id=? AND timer_key=? FOR UPDATE",
                (r,n)->State.valueOf(r.getString(1)),trustedTenant,timerKey);
            if(states.isEmpty())return Optional.empty();
            if(states.getFirst()!=State.WAITING)return Optional.of(states.getFirst());
            jdbc.update("""
                UPDATE durable_timer SET state='CANCELLED',cancelled_at=clock_timestamp()
                WHERE tenant_id=? AND timer_key=?
                """,trustedTenant,timerKey);
            return Optional.of(State.CANCELLED);
        });
    }
    public int scan(int limit) {
        if(TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Timer scan owns a short commit boundary");
        if(limit<1||limit>100)throw new IllegalArgumentException("Timer batch must be 1..100");
        return shortTransaction.execute(status->{
            var due=jdbc.query("""
                SELECT tenant_id,timer_key,event_id,envelope::text FROM durable_timer
                WHERE state='WAITING' AND due_at<=clock_timestamp()
                ORDER BY due_at,created_at,tenant_id,timer_key LIMIT ? FOR UPDATE SKIP LOCKED
                """,(r,n)->new Due(r.getString(1),r.getString(2),r.getString(3),r.getString(4)),limit);
            for(var item:due) {
                int changed=jdbc.update("""
                    UPDATE durable_timer SET state='FIRED',fired_at=clock_timestamp()
                    WHERE tenant_id=? AND timer_key=? AND state='WAITING'
                    """,item.tenant(),item.key());
                if(changed!=1)throw new IllegalStateException("Locked timer state changed unexpectedly");
                outbox.append(item.tenant(),item.eventId(),item.envelope());
            }
            return due.size();
        });
    }
}
