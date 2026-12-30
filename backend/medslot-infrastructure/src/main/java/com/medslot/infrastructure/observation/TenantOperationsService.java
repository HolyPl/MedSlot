package com.medslot.infrastructure.observation;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.TransactionDefinition;
import static com.medslot.infrastructure.observation.Observation.*;

public final class TenantOperationsService {
 private final IdentityService identity;private final JdbcTemplate j;private final TransactionTemplate read;
 private static final ObjectMapper JSON=new ObjectMapper();
 public TenantOperationsService(IdentityService identity){this.identity=identity;j=new JdbcTemplate(identity.dataSource());read=new TransactionTemplate(new DataSourceTransactionManager(identity.dataSource()));read.setReadOnly(true);read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);read.setTimeout(3);}
 public record TenantOperationQueue(String queue,String ready,String deferred,String leased,String overdue,String failed,String oldestReadyAgeMs) {}
 public record TenantOperationWindow(Instant from,Instant to,String count,String failures,double requestsPerSecond,String p95ElapsedUs,String scope) {}
 public record TenantOperationSummary(Instant sampledAt,Map<String,String> components,List<TenantOperationQueue> queues,TenantOperationWindow window,String modelTokenObservation) {}
 public record TenantOperationEvent(String id,Instant observedAt,UUID traceId,UUID correlationId,UUID spanId,UUID causeId,Operation operation,Stage stage,Outcome outcome,Reason reasonCode,String elapsedUs,Integer candidateCount) {}
 public record TenantOperationPage(List<TenantOperationEvent> items,String nextCursor,Instant from,Instant to,String scope) {}
 private record Cursor(String tenant,String query,String from,String to,String lastAt,String lastId) {}
 private void authorize(Actor actor,UUID tenant){identity.tenant(actor,tenant);}
 private static Instant now(JdbcTemplate j){return j.queryForObject("SELECT clock_timestamp()",OffsetDateTime.class).toInstant();}
 public TenantOperationSummary summary(Actor actor,UUID tenant){authorize(actor,tenant);return read.execute(st->{
  Instant t=now(j);var qs=new ArrayList<TenantOperationQueue>();
  qs.add(queue("OUTBOX","outbox_event","delivery_state","next_attempt_at","lease_until",List.of("PENDING"),"IN_FLIGHT",List.of("FAILED"),tenant.toString(),t));
  qs.add(queue("AGENT","agent_run_job","state","due_at","lease_until",List.of("READY"),"LEASED",List.of("DEAD"),tenant,t));
  qs.add(queue("RECOVERY","recovery_solve_job","state","next_attempt_at","lease_until",List.of("QUEUED"),"RUNNING",List.of("MANUAL_REQUIRED","UNKNOWN"),tenant,t));
  qs.add(queue("NOTICE","notification_job","state","due_at","lease_until",List.of("READY","RETRY"),"RUNNING",List.of("DEAD"),tenant,t));
  var row=j.queryForMap("""
   SELECT count(*) n,count(*) FILTER(WHERE outcome IN ('FAILED','REJECTED','UNKNOWN')) failures,
    percentile_disc(0.95) WITHIN GROUP(ORDER BY elapsed_us) p95
   FROM operation_observation WHERE tenant_id=? AND operation='HTTP' AND stage='FINISH' AND observed_at>=? AND observed_at<=?
   """,tenant,OffsetDateTime.ofInstant(t.minusSeconds(300),ZoneOffset.UTC),OffsetDateTime.ofInstant(t,ZoneOffset.UTC));
  long n=((Number)row.get("n")).longValue();
  return new TenantOperationSummary(t,Map.of("postgres","UP","redis",identity.admission().redisStatus(),"rabbitmq",identity.observation().mqStatus()),List.copyOf(qs),new TenantOperationWindow(t.minusSeconds(300),t,""+n,row.get("failures").toString(),n/300.0,row.get("p95")==null?null:row.get("p95").toString(),"PERSISTED_SAMPLES_ONLY_24H_RETENTION"),"NOT_RUN");
 });}
 private TenantOperationQueue queue(String name,String table,String state,String due,String lease,List<String> ready,String leased,List<String> failed,Object tenant,Instant t){
  String r=quoted(ready),f=quoted(failed);String live=state+" IN ("+r+")";
  var x=j.queryForMap("SELECT count(*) FILTER(WHERE "+live+" AND "+due+"<=?) ready,count(*) FILTER(WHERE "+live+" AND "+due+">?) deferred,count(*) FILTER(WHERE "+state+"='"+leased+"' AND "+lease+">?) leased,count(*) FILTER(WHERE "+state+"='"+leased+"' AND "+lease+"<=?) overdue,count(*) FILTER(WHERE "+state+" IN ("+f+")) failed,min("+due+") FILTER(WHERE "+live+" AND "+due+"<=?) oldest FROM "+table+" WHERE tenant_id=?",odt(t),odt(t),odt(t),odt(t),odt(t),tenant);
  Instant oldest=x.get("oldest")==null?null:((java.sql.Timestamp)x.get("oldest")).toInstant();
  return new TenantOperationQueue(name,num(x,"ready"),num(x,"deferred"),num(x,"leased"),num(x,"overdue"),num(x,"failed"),oldest==null?null:""+Math.max(0,Duration.between(oldest,t).toMillis()));
 }
 private static String quoted(List<String> values){return String.join(",",values.stream().map(s->"'"+s+"'").toList());}
 private static String num(Map<String,Object> row,String key){return row.get(key).toString();}
 private static OffsetDateTime odt(Instant i){return i.atOffset(ZoneOffset.UTC);}
 public TenantOperationPage events(Actor actor,UUID tenant,UUID trace,Operation operation,Outcome outcome,Instant from,Instant to,int limit,String rawCursor){
  authorize(actor,tenant);if(limit<1||limit>50||rawCursor!=null&&rawCursor.length()>2048)throw new IllegalArgumentException("invalid page");
  return read.execute(st->{Instant now=now(j);String query=Objects.toString(trace,"")+"|"+Objects.toString(operation,"")+"|"+Objects.toString(outcome,"")+"|"+Objects.toString(from,"")+"|"+Objects.toString(to,"");
   Instant lower=from==null?now.minusSeconds(3600):from,upper=to==null?now:to,lastAt=null;Long lastId=null;
   if(rawCursor!=null){try{Cursor c=JSON.readValue(Base64.getUrlDecoder().decode(rawCursor),Cursor.class);if(!tenant.toString().equals(c.tenant)||!query.equals(c.query))throw new IllegalArgumentException();lower=Instant.parse(c.from);upper=Instant.parse(c.to);lastAt=Instant.parse(c.lastAt);lastId=Long.parseLong(c.lastId);if(lastId<1)throw new IllegalArgumentException();}catch(Exception invalid){throw new IllegalArgumentException("invalid cursor");}}
   if(rawCursor==null&&lower.isBefore(now.minusSeconds(86400))||upper.isBefore(now.minusSeconds(86400))||upper.isAfter(now)||!lower.isBefore(upper)||Duration.between(lower,upper).compareTo(Duration.ofHours(24))>0)throw new IllegalArgumentException("invalid observation window");
   StringBuilder sql=new StringBuilder("SELECT * FROM operation_observation WHERE tenant_id=? AND observed_at>=? AND observed_at<=? AND observed_at>=?");var args=new ArrayList<Object>(List.of(tenant,odt(lower),odt(upper),odt(now.minusSeconds(86400))));
   if(trace!=null){sql.append(" AND trace_id=?");args.add(trace);}else if(outcome==null)sql.append(" AND outcome IN ('REJECTED','FAILED','UNKNOWN','DEGRADED')");
   if(operation!=null){sql.append(" AND operation=?");args.add(operation.name());}if(outcome!=null){sql.append(" AND outcome=?");args.add(outcome.name());}
   if(lastAt!=null){sql.append(" AND (observed_at,id)<(?,?)");args.add(odt(lastAt));args.add(lastId);}
   sql.append(" ORDER BY observed_at DESC,id DESC LIMIT ?");args.add(limit+1);
   var found=j.query(sql.toString(),(r,n)->new TenantOperationEvent(r.getString("id"),r.getObject("observed_at",OffsetDateTime.class).toInstant(),r.getObject("trace_id",UUID.class),r.getObject("correlation_id",UUID.class),r.getObject("span_id",UUID.class),r.getObject("cause_id",UUID.class),Operation.valueOf(r.getString("operation")),Stage.valueOf(r.getString("stage")),Outcome.valueOf(r.getString("outcome")),Reason.valueOf(r.getString("reason_code")),r.getString("elapsed_us"),(Integer)r.getObject("candidate_count")),args.toArray());
   String next=null;if(found.size()>limit){var last=found.get(limit-1);try{next=Base64.getUrlEncoder().withoutPadding().encodeToString(JSON.writeValueAsBytes(new Cursor(tenant.toString(),query,lower.toString(),upper.toString(),last.observedAt.toString(),last.id)));}catch(Exception impossible){throw new IllegalStateException("cursor encoding");}}
   return new TenantOperationPage(List.copyOf(found.subList(0,Math.min(limit,found.size()))),next,lower,upper,"PERSISTED_SAMPLES_ONLY");
  });
 }
}
