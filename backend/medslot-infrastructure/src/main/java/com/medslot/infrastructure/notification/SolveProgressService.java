package com.medslot.infrastructure.notification;

import com.medslot.domain.notification.SolveProgressModel;
import com.medslot.domain.notification.SolveProgressModel.*;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.availability.OrderCandidateFacade.PatientConstraintInput;
import com.medslot.infrastructure.booking.SchedulePlanService;
import com.medslot.infrastructure.booking.SchedulePlanService.GeneratePlansResult;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.incident.RecoveryPlanService;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import static com.medslot.infrastructure.notification.PatientNotificationService.NoticeException;

/** Optional synchronous-booking telemetry and authoritative recovery-job progress, never a second executor. */
public final class SolveProgressService {
    public record Event(String seq,String phase,String code,Instant occurredAt) {}
    public record Snapshot(Kind kind,UUID streamId,String headSeq,String state,boolean terminal,String code) {}
    public record Page(Snapshot snapshot,long earliest,List<Event> events) {}
    @FunctionalInterface public interface TestHook {void at(UUID stream,String stage);}
    private volatile TestHook hook=(id,stage)->{};
    public void setTestHook(TestHook value){hook=value==null?(id,stage)->{}:value;}
    private final IdentityService identity;
    private final RecoveryPlanService recovery;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx,read;
    public SolveProgressService(IdentityService identity,RecoveryPlanService recovery) {
        this.identity=identity;this.recovery=recovery;this.jdbc=new JdbcTemplate(identity.dataSource());
        var manager=new DataSourceTransactionManager(identity.dataSource());tx=new TransactionTemplate(manager);read=new TransactionTemplate(manager);
        read.setReadOnly(true);read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);read.setTimeout(3);
    }
    public GeneratePlansResult generate(Actor actor,UUID tenant,UUID order,UUID stream,long revision,
        Instant start,Instant end,PatientConstraintInput constraints,SchedulePlanService plans) {
        try {
            identity.withPatientHoldTransaction(actor,tenant,ctx->{
                if(ctx.jdbc().queryForList("SELECT id FROM exam_order WHERE tenant_id=? AND id=? AND patient_id=?",tenant,order,ctx.identity().patientId()).isEmpty())throw new NoticeException(404,"ORDER_NOT_FOUND");
                int inserted=ctx.jdbc().update("""
                    INSERT INTO solve_progress(tenant_id,kind,stream_id,subject_id,patient_id,state,head_seq,deadline_at)
                    VALUES(?,'BOOKING',?,?,?,'SOLVING',1,clock_timestamp()+interval '60 seconds') ON CONFLICT DO NOTHING
                    """,tenant,stream,order,ctx.identity().patientId());
                if(inserted!=1)throw new NoticeException(409,"PROGRESS_ID_REUSED");
                ctx.jdbc().update("INSERT INTO solve_progress_event(tenant_id,kind,stream_id,seq,phase,safe_code) VALUES(?,'BOOKING',?,1,'SOLVING','STATE_COMMITTED')",tenant,stream);
                return null;
            });
        } catch(IdentityService.Denied forbidden){throw new NoticeException(403,"FORBIDDEN");}
        try {
            hook.at(stream,"SOLVING"); // no transaction/connection held while solving or waiting at the test barrier
            var prepared=plans.solvePlansOutsideTx(actor,tenant,order,revision,start,end,constraints,RoutingMode.AUTO);
            if(prepared.nonFeasibleResult()==null)tx.executeWithoutResult(st->{lockActive(jdbc,tenant,stream);advance(jdbc,tenant,Kind.BOOKING,stream,"VERIFYING","STATE_COMMITTED");});
            hook.at(stream,"BEFORE_PERSIST");
            return identity.withPatientHoldTransaction(actor,tenant,ctx->{
                lockActive(ctx.jdbc(),tenant,stream);
                var result=plans.persistPreparedPlansInTx(ctx.jdbc(),ctx.identity(),actor,tenant,order,revision,prepared);
                hook.at(stream,"AFTER_PLAN_INSERT");
                String finalState=!result.plans().isEmpty()?"PLANS_READY":result.domainTruncated()||result.status().contains("UNKNOWN")||result.status().contains("LIMIT")?"UNKNOWN":"NO_MATCH";
                advance(ctx.jdbc(),tenant,Kind.BOOKING,stream,finalState,"STATE_COMMITTED");
                int live=ctx.jdbc().update("UPDATE solve_progress SET updated_at=updated_at WHERE tenant_id=? AND kind='BOOKING' AND stream_id=? AND state=? AND deadline_at>clock_timestamp()",tenant,stream,finalState);
                if(live!=1)throw new NoticeException(409,"PROGRESS_INTERRUPTED");
                return result;
            });
        } catch(RuntimeException failure) {
            // A lost COMMIT response cannot overwrite a committed PLANS_READY with FAILED.
            failIfActive(tenant,stream);
            throw failure;
        }
    }
    private void lockActive(JdbcTemplate j,UUID tenant,UUID stream) {
        var rows=j.queryForList("SELECT state,deadline_at>clock_timestamp() live FROM solve_progress WHERE tenant_id=? AND kind='BOOKING' AND stream_id=? FOR UPDATE",tenant,stream);
        if(rows.size()!=1 || !Boolean.TRUE.equals(rows.getFirst().get("live")) || SolveProgressModel.terminal(rows.getFirst().get("state").toString()))throw new NoticeException(409,"PROGRESS_INTERRUPTED");
    }
    private void failIfActive(UUID tenant,UUID stream) {
        tx.executeWithoutResult(st->{
            var rows=jdbc.queryForList("SELECT state,deadline_at>clock_timestamp() live FROM solve_progress WHERE tenant_id=? AND kind='BOOKING' AND stream_id=? FOR UPDATE",tenant,stream);
            if(rows.size()==1 && !SolveProgressModel.terminal(rows.getFirst().get("state").toString()))
                advance(jdbc,tenant,Kind.BOOKING,stream,Boolean.TRUE.equals(rows.getFirst().get("live"))?"FAILED":"INTERRUPTED","STATE_COMMITTED");
        });
    }
    public int sweepInterrupted() {
        return tx.execute(st->{
            var rows=jdbc.queryForList("SELECT tenant_id,stream_id FROM solve_progress WHERE kind='BOOKING' AND state IN ('SOLVING','VERIFYING') AND deadline_at<=clock_timestamp() ORDER BY deadline_at,stream_id LIMIT 16 FOR UPDATE SKIP LOCKED");
            for(var row:rows)advance(jdbc,(UUID)row.get("tenant_id"),Kind.BOOKING,(UUID)row.get("stream_id"),"INTERRUPTED","STATE_COMMITTED");
            return rows.size();
        });
    }
    public void admitStream(Actor actor,UUID tenant,Kind kind,UUID subject,UUID stream) {
        read.executeWithoutResult(st->{
            if(actor==null)throw new NoticeException(401,"UNAUTHENTICATED");
            if(!tenant.equals(actor.tenantId()))throw new NoticeException(403,"FORBIDDEN");
            var self=identity.currentIdentity(actor);
            if(kind==Kind.BOOKING){
                if(!self.roles().contains("PATIENT")||self.patientId()==null)throw new NoticeException(403,"FORBIDDEN");
                if(jdbc.queryForList("SELECT id FROM exam_order WHERE tenant_id=? AND id=? AND patient_id=?",tenant,subject,self.patientId()).isEmpty())throw new NoticeException(404,"PROGRESS_NOT_FOUND");
                if(jdbc.queryForList("SELECT stream_id FROM solve_progress WHERE tenant_id=? AND kind='BOOKING' AND stream_id=? AND subject_id=? AND patient_id=?",tenant,stream,subject,self.patientId()).isEmpty())throw new NoticeException(404,"PROGRESS_NOT_FOUND");
            }else recovery.authorizeProgressInTx(jdbc,self,tenant,subject,stream);
        });
        identity.admission().check(tenant,actor.id(),kind==Kind.BOOKING?com.medslot.infrastructure.overload.HighCostAdmission.Operation.BOOKING_SSE:com.medslot.infrastructure.overload.HighCostAdmission.Operation.RECOVERY_SSE,1);
    }
    public Page page(Actor actor,UUID tenant,Kind kind,UUID subject,UUID stream,Long after) {
        return read.execute(st->{
            if(actor==null)throw new NoticeException(401,"UNAUTHENTICATED");
            if(!tenant.equals(actor.tenantId()))throw new NoticeException(403,"FORBIDDEN");
            IdentityService.Self self;
            try {self=identity.currentIdentity(actor);}catch(IdentityService.Denied denied){throw new NoticeException(403,"FORBIDDEN");}
            String effective=null;boolean stale=false;UUID actualSubject=subject;
            if(kind==Kind.BOOKING) {
                if(!self.roles().contains("PATIENT")||self.patientId()==null)throw new NoticeException(403,"FORBIDDEN");
                if(jdbc.queryForList("SELECT id FROM exam_order WHERE tenant_id=? AND id=? AND patient_id=?",tenant,subject,self.patientId()).isEmpty())throw new NoticeException(404,"PROGRESS_NOT_FOUND");
            } else {
                var detail=recovery.readRecoveryPlansInTx(jdbc,self,tenant,subject,stream);
                actualSubject=detail.groupId();effective=detail.effectiveState();stale=detail.stale()||detail.hasCrossDepartmentImpacts();
            }
            var heads=jdbc.queryForList("SELECT state,head_seq,patient_id FROM solve_progress WHERE tenant_id=? AND kind=? AND stream_id=? AND subject_id=?",tenant,kind.name(),stream,actualSubject);
            if(heads.size()!=1 || kind==Kind.BOOKING&&!self.patientId().equals(heads.getFirst().get("patient_id")))throw new NoticeException(404,"PROGRESS_NOT_FOUND");
            var h=heads.getFirst();long head=((Number)h.get("head_seq")).longValue();
            String state=stale?"STALE":effective==null?h.get("state").toString():effective;
            long earliest=jdbc.queryForObject("SELECT coalesce(min(seq),?) FROM solve_progress_event WHERE tenant_id=? AND kind=? AND stream_id=?",Long.class,head,tenant,kind.name(),stream);
            List<Event> events=after==null?List.of():jdbc.query("SELECT seq,phase,safe_code,occurred_at FROM solve_progress_event WHERE tenant_id=? AND kind=? AND stream_id=? AND seq>? AND seq<=? ORDER BY seq LIMIT 64",
                (rs,n)->new Event(Long.toString(rs.getLong(1)),rs.getString(2),rs.getString(3),rs.getObject(4,OffsetDateTime.class).toInstant()),tenant,kind.name(),stream,after,head);
            // Stale authority must not replay historic success, even if its stored job was READY.
            if(stale)events=List.of();
            return new Page(new Snapshot(kind,stream,Long.toString(head),state,SolveProgressModel.terminal(state),stale?"REQUERY_REQUIRED":"STATE_COMMITTED"),earliest,events);
        });
    }
    private static void advance(JdbcTemplate j,UUID tenant,Kind kind,UUID stream,String state,String code) {
        j.queryForObject("SELECT advance_solve_progress(?,?,?,?,?)",Long.class,tenant,kind.name(),stream,state,code);
    }
}
