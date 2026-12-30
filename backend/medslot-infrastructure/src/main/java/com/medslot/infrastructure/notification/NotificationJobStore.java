package com.medslot.infrastructure.notification;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Notification-only short transactions. No network operation belongs in these callbacks. */
public final class NotificationJobStore {
    public record Claim(UUID tenantId, String eventId, String owner, long fence, int attempt) {}
    public enum Terminal { DONE, SUPPRESSED, DEAD }
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public NotificationJobStore(DataSource dataSource) {
        jdbc=new JdbcTemplate(Objects.requireNonNull(dataSource));
        tx=new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    public List<Claim> claim(String owner, int limit) {
        return claim(owner,limit,null,null);
    }
    public List<Claim> claim(String owner,int limit,UUID tenant,String eventId) {
        outsideTransaction();
        if (owner==null || owner.isBlank() || limit<1 || limit>16) throw new IllegalArgumentException();
        return tx.execute(st -> {
            jdbc.update("""
                UPDATE notification_job SET state='DEAD',owner=NULL,lease_until=NULL,reason_code='ATTEMPTS_EXHAUSTED'
                WHERE (tenant_id,event_id) IN (SELECT tenant_id,event_id FROM notification_job
                  WHERE attempts=3 AND ((state='RUNNING' AND lease_until<=clock_timestamp()) OR state IN ('READY','RETRY'))
                  ORDER BY due_at,event_id LIMIT 16 FOR UPDATE SKIP LOCKED)
                """);
            return jdbc.query("""
                WITH due AS (
                    SELECT j.tenant_id,j.event_id FROM notification_job j
                    LEFT JOIN outbox_event e ON e.event_id=j.event_id
                    LEFT JOIN waitlist_offer o ON o.tenant_id=j.tenant_id AND o.id::text=e.envelope->>'aggregateId'
                      AND j.kind='WaitlistOfferCreated'
                    WHERE j.attempts<3 AND (?::uuid IS NULL OR j.tenant_id=?) AND (?::text IS NULL OR j.event_id=?)
                      AND ((j.state IN ('READY','RETRY') AND j.due_at<=clock_timestamp())
                        OR (j.state='RUNNING' AND j.lease_until<=clock_timestamp()))
                    ORDER BY CASE WHEN j.event_id=(SELECT event_id FROM notification_job n
                        WHERE n.kind<>'WaitlistOfferCreated' AND n.attempts<3
                          AND ((n.state IN ('READY','RETRY') AND n.due_at<=clock_timestamp())
                            OR (n.state='RUNNING' AND n.lease_until<=clock_timestamp()))
                        ORDER BY n.due_at,n.event_id LIMIT 1) THEN 0 ELSE 1 END,
                        CASE WHEN o.id IS NOT NULL AND o.state='PENDING' THEN 0 ELSE 1 END,
                        coalesce(o.expires_at,j.due_at),j.event_id FOR UPDATE OF j SKIP LOCKED LIMIT ?
                ) UPDATE notification_job j SET state='RUNNING',owner=?,fence=j.fence+1,
                    attempts=j.attempts+1,lease_until=clock_timestamp()+interval '15 seconds'
                FROM due WHERE j.tenant_id=due.tenant_id AND j.event_id=due.event_id
                RETURNING j.tenant_id,j.event_id,j.fence,j.attempts
                """,(rs,n)->new Claim(rs.getObject(1,UUID.class),rs.getString(2),owner,rs.getLong(3),rs.getInt(4)),tenant,tenant,eventId,eventId,limit,owner);
        });
    }

    /** Source resolver must acquire the existing business source/target locks before the job lock. */
    public <T> void complete(Claim claim, Function<JdbcTemplate,T> resolveLocked,
                             BiConsumer<JdbcTemplate,T> persist, Terminal terminal) {
        complete(claim,resolveLocked,(j,f)->{persist.accept(j,f);return terminal;});
    }

    public <T> void complete(Claim claim, Function<JdbcTemplate,T> resolveLocked,
                             BiFunction<JdbcTemplate,T,Terminal> persist) {
        outsideTransaction();
        tx.executeWithoutResult(st -> {
            if (jdbc.queryForList("SELECT id FROM tenant WHERE id=? FOR UPDATE",claim.tenantId()).isEmpty())
                throw new IllegalStateException("notification tenant missing");
            T fact=resolveLocked.apply(jdbc);
            var jobs=jdbc.queryForList("""
                SELECT event_id FROM notification_job WHERE tenant_id=? AND event_id=?
                  AND state='RUNNING' AND owner=? AND fence=? AND lease_until>clock_timestamp() FOR UPDATE
                """,claim.tenantId(),claim.eventId(),claim.owner(),claim.fence());
            if (jobs.size()!=1) throw new StaleClaim();
            Terminal terminal=persist.apply(jdbc,fact);
            int changed=jdbc.update("""
                UPDATE notification_job SET state=?,owner=NULL,lease_until=NULL,
                    reason_code=CASE ? WHEN 'DONE' THEN 'DELIVERED' WHEN 'SUPPRESSED' THEN 'CURRENT_NOT_ACTIONABLE' ELSE 'INVALID_SOURCE' END
                WHERE tenant_id=? AND event_id=? AND state='RUNNING' AND owner=? AND fence=?
                  AND lease_until>clock_timestamp()
                """,terminal.name(),terminal.name(),claim.tenantId(),claim.eventId(),claim.owner(),claim.fence());
            if (changed!=1) throw new StaleClaim();
        });
    }

    public boolean retry(Claim claim) {
        outsideTransaction();
        Duration delay=claim.attempt()==1?Duration.ofSeconds(2):Duration.ofSeconds(10);
        return jdbc.update("""
            UPDATE notification_job SET state=CASE WHEN attempts>=3 THEN 'DEAD' ELSE 'RETRY' END,
                reason_code='TRANSIENT_FAILURE',owner=NULL,lease_until=NULL,
                due_at=clock_timestamp()+(? * interval '1 millisecond')
            WHERE tenant_id=? AND event_id=? AND state='RUNNING' AND owner=? AND fence=?
              AND lease_until>clock_timestamp()
            """,delay.toMillis(),claim.tenantId(),claim.eventId(),claim.owner(),claim.fence())==1;
    }

    public static final class StaleClaim extends RuntimeException {}
    private static void outsideTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("notification transaction must own its root");
    }
}
