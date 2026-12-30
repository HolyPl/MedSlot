package com.medslot.infrastructure.notification;

import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import static com.medslot.infrastructure.notification.PatientNotificationService.NoticeException;

/** A single audited requeue for notification-only transient failures; no arbitrary event replay. */
public final class NotificationFailureService {
    public record Item(UUID jobRef,String kind,String state,int attempts,String fence,String reason,boolean canRetry,Instant dueAt,Instant createdAt) {}
    public record Page(List<Item> items,String nextCursor) {}
    public record Receipt(UUID jobRef,String oldFence,String newFence,String decision,Instant decidedAt,boolean replayed) {}
    private static final Set<String> STATES=Set.of("READY","RUNNING","RETRY","DONE","SUPPRESSED","DEAD");
    private static final Set<String> TRANSIENT=Set.of("TRANSIENT_FAILURE","ATTEMPTS_EXHAUSTED");
    private final IdentityService identity;private final PatientNotificationService notifications;private final JdbcTemplate jdbc;private final TransactionTemplate read;
    public NotificationFailureService(IdentityService identity,PatientNotificationService notifications) {
        this.identity=identity;this.notifications=notifications;this.jdbc=new JdbcTemplate(identity.dataSource());
        read=new TransactionTemplate(new DataSourceTransactionManager(identity.dataSource()));read.setReadOnly(true);read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);read.setTimeout(3);
    }
    public Page list(Actor actor,UUID tenant,String state,int limit,String cursor) {
        if(!STATES.contains(state)||limit<1||limit>50)throw new NoticeException(400,"INVALID_PARAMETER");
        return read.execute(st->{
            admin(actor,tenant);Instant after=Instant.parse("0001-01-01T00:00:00Z");UUID afterId=new UUID(0,0);
            if(cursor!=null)try {
                String[] p=new String(Base64.getUrlDecoder().decode(cursor),StandardCharsets.UTF_8).split("\\|",-1);
                if(p.length!=4||!p[0].equals(tenant.toString())||!p[1].equals(state))throw new IllegalArgumentException();
                after=Instant.parse(p[2]);afterId=UUID.fromString(p[3]);
            } catch(RuntimeException invalid){throw new NoticeException(400,"INVALID_CURSOR");}
            var rows=jdbc.queryForList("""
                SELECT j.job_ref,j.kind,j.state,j.attempts,j.fence,j.reason_code,j.due_at,j.created_at,
                  EXISTS(SELECT 1 FROM notification_retry_receipt r WHERE r.tenant_id=j.tenant_id AND r.job_ref=j.job_ref) retried
                FROM notification_job j WHERE j.tenant_id=? AND j.state=? AND (j.due_at,j.job_ref)>(?,?)
                ORDER BY j.due_at,j.job_ref LIMIT ?
                """,tenant,state,OffsetDateTime.ofInstant(after,ZoneOffset.UTC),afterId,limit+1);
            boolean more=rows.size()>limit;if(more)rows=rows.subList(0,limit);
            var items=new ArrayList<Item>();
            for(var r:rows) {
                String reason=TRANSIENT.contains(r.get("reason_code"))?r.get("reason_code").toString():r.get("reason_code")==null?"NONE":"NOT_RETRYABLE";
                items.add(new Item((UUID)r.get("job_ref"),r.get("kind").toString(),r.get("state").toString(),((Number)r.get("attempts")).intValue(),r.get("fence").toString(),reason,"DEAD".equals(state)&&TRANSIENT.contains(reason)&&!Boolean.TRUE.equals(r.get("retried")),time(r.get("due_at")),time(r.get("created_at"))));
            }
            String next=null;if(more&&!items.isEmpty()){var last=items.getLast();next=Base64.getUrlEncoder().withoutPadding().encodeToString((tenant+"|"+state+"|"+last.dueAt()+"|"+last.jobRef()).getBytes(StandardCharsets.UTF_8));}
            return new Page(List.copyOf(items),next);
        });
    }
    public Receipt retry(Actor actor,UUID tenant,UUID job,UUID command,String expectedFence) {
        long fence;
        try {if(expectedFence==null||!expectedFence.matches("0|[1-9][0-9]{0,18}"))throw new IllegalArgumentException();fence=Long.parseLong(expectedFence);}
        catch(RuntimeException invalid){throw new NoticeException(400,"INVALID_FENCE");}
        String digest=IdentityService.digest(tenant+"|"+job+"|"+expectedFence);
        try {
            return identity.withNotificationAdminTransaction(actor,tenant,ctx->{
                var j=ctx.jdbc();Receipt old=receipt(j,tenant,actor.id(),command,digest);if(old!=null)return old;
                var initial=j.queryForList("SELECT event_id FROM notification_job WHERE tenant_id=? AND job_ref=?",tenant,job);
                if(initial.isEmpty())throw new NoticeException(404,"JOB_NOT_FOUND");
                String event=initial.getFirst().get("event_id").toString();
                if(!notifications.retryableSourceInTx(j,tenant,event))throw new NoticeException(409,"SOURCE_NOT_RETRYABLE");
                var locked=j.queryForList("SELECT * FROM notification_job WHERE tenant_id=? AND job_ref=? FOR UPDATE",tenant,job);var row=locked.getFirst();
                if(!"DEAD".equals(row.get("state"))||!TRANSIENT.contains(row.get("reason_code"))||((Number)row.get("fence")).longValue()!=fence
                    ||j.queryForObject("SELECT count(*) FROM notification_retry_receipt WHERE tenant_id=? AND job_ref=?",Long.class,tenant,job)!=0)throw new NoticeException(409,"JOB_NOT_RETRYABLE");
                if(!notifications.retryableSourceInTx(j,tenant,event))throw new NoticeException(409,"SOURCE_NOT_RETRYABLE");
                var updated=j.queryForList("""
                    UPDATE notification_job SET state='READY',attempts=0,fence=fence+1,owner=NULL,lease_until=NULL,due_at=clock_timestamp(),reason_code=NULL
                    WHERE tenant_id=? AND job_ref=? AND state='DEAD' AND fence=? RETURNING fence
                    """,tenant,job,fence);
                if(updated.size()!=1)throw new NoticeException(409,"RETRY_COMPETITION_LOST");
                long next=((Number)updated.getFirst().get("fence")).longValue();
                j.update("""
                    INSERT INTO notification_retry_receipt(tenant_id,job_ref,actor_principal_id,command_id,request_digest,old_fence,new_fence,old_reason,old_attempts,decision)
                    VALUES(?,?,?,?,?,?,?,?,?,'REQUEUED')
                    """,tenant,job,actor.id(),command,digest,fence,next,row.get("reason_code"),row.get("attempts"));
                Receipt result=receipt(j,tenant,actor.id(),command,digest);
                return new Receipt(result.jobRef(),result.oldFence(),result.newFence(),result.decision(),result.decidedAt(),false);
            });
        } catch(IdentityService.Denied forbidden){throw new NoticeException(403,"FORBIDDEN");}
        catch(DataIntegrityViolationException|org.springframework.transaction.TransactionException unknownOrRace) {
            return identity.withNotificationAdminTransaction(actor,tenant,ctx->{
                Receipt won=receipt(ctx.jdbc(),tenant,actor.id(),command,digest);
                if(won!=null)return won;
                throw new NoticeException(409,"RETRY_COMPETITION_LOST");
            });
        }
    }
    private void admin(Actor actor,UUID tenant) {
        if(actor==null)throw new NoticeException(401,"UNAUTHENTICATED");
        if(!tenant.equals(actor.tenantId()))throw new NoticeException(403,"FORBIDDEN");
        try{if(!identity.currentIdentity(actor).roles().contains("ADMIN"))throw new IdentityService.Denied();}
        catch(IdentityService.Denied e){throw new NoticeException(403,"FORBIDDEN");}
    }
    private static Receipt receipt(JdbcTemplate j,UUID tenant,UUID actor,UUID command,String digest) {
        var rows=j.queryForList("SELECT * FROM notification_retry_receipt WHERE tenant_id=? AND actor_principal_id=? AND command_id=?",tenant,actor,command);
        if(rows.isEmpty())return null;var r=rows.getFirst();
        if(!digest.equals(r.get("request_digest")))throw new NoticeException(409,"COMMAND_BODY_CONFLICT");
        return new Receipt((UUID)r.get("job_ref"),r.get("old_fence").toString(),r.get("new_fence").toString(),r.get("decision").toString(),time(r.get("decided_at")),true);
    }
    private static Instant time(Object v){return v instanceof java.sql.Timestamp t?t.toInstant():((OffsetDateTime)v).toInstant();}
}
