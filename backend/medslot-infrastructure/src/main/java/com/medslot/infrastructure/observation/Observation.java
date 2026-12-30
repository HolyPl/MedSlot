package com.medslot.infrastructure.observation;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.*;

/** Lossy operational hints. Contains no free text and never proves a business result. */
public final class Observation implements AutoCloseable {
 public enum Operation { HTTP,SEARCH,SOLVE,VERIFY,BOOKING,OUTBOX,MQ,INBOX,NOTICE,AGENT,TOOL }
 public enum Stage { START,FINISH,FILTER,SOLVE,VERIFY,COMMIT,PUBLISH,RECEIVE,RESULT }
 public enum Outcome { OK,COMMITTED,REPLAY,REJECTED,FAILED,UNKNOWN,DEDUPLICATED,DEGRADED }
 public enum Reason { NONE,CONFLICT,BUSY,UNAVAILABLE,LEGACY,DENIED,INVALID,BUSINESS,UNKNOWN }
 public record Context(UUID tenant,UUID trace,UUID correlation,UUID span,UUID cause) {}
 public record Sample(Context context,Operation operation,Stage stage,Outcome outcome,Reason reason,long elapsedUs,Integer candidates) {}
 private static final Map<DataSource,java.lang.ref.WeakReference<Observation>> REGISTRY=Collections.synchronizedMap(new WeakHashMap<>());
 private static final ThreadLocal<Binding> CURRENT=new ThreadLocal<>();
 private record Binding(Observation recorder,Context context,boolean pinned) {}
 private final ArrayBlockingQueue<Sample> queue=new ArrayBlockingQueue<>(1024);
 private final JdbcTemplate jdbc;private final TransactionTemplate write;
 private volatile boolean enabled=true;private ScheduledExecutorService writer;
 public final LongAdder cacheHits=new LongAdder(),pgRebuilds=new LongAdder(),singleFlightMerges=new LongAdder(),fullReloads=new LongAdder(),pgUnitReads=new LongAdder(),leaseTakeovers=new LongAdder();
 public final LongAdder dropped=new LongAdder(),written=new LongAdder(),cleaned=new LongAdder(),writeFailures=new LongAdder();
 public Observation(DataSource ds){jdbc=new JdbcTemplate(ds);write=new TransactionTemplate(new DataSourceTransactionManager(ds));write.setTimeout(2);REGISTRY.put(ds,new java.lang.ref.WeakReference<>(this));}
 public static Observation forDataSource(DataSource ds){var ref=REGISTRY.get(ds);return ref==null?null:ref.get();}
 public static Context current(){var b=CURRENT.get();return b==null?null:b.context;}
 public final class Scope implements AutoCloseable {
  private final Binding old;private final String oldTrace;private boolean closed;
  private Scope(Context context){old=CURRENT.get();oldTrace=org.slf4j.MDC.get("traceId");if(enabled){CURRENT.set(new Binding(Observation.this,context,false));org.slf4j.MDC.put("traceId",context.trace.toString());}else{CURRENT.remove();org.slf4j.MDC.remove("traceId");}}
  public void close(){if(!closed){closed=true;if(old==null)CURRENT.remove();else CURRENT.set(old);if(oldTrace==null)org.slf4j.MDC.remove("traceId");else org.slf4j.MDC.put("traceId",oldTrace);}}
 }
 public Scope root(UUID tenant,UUID correlation){return new Scope(new Context(tenant,UUID.randomUUID(),correlation==null?UUID.randomUUID():correlation,UUID.randomUUID(),null));}
 public Scope publication(UUID tenant,UUID trace,UUID correlation,UUID span,UUID parent){return new Scope(new Context(tenant,trace,correlation,span,parent));}
 public Scope resume(UUID tenant,UUID trace,UUID correlation,UUID parent){return new Scope(new Context(tenant,trace,correlation,UUID.randomUUID(),parent));}
 public static void correlation(UUID tenant,UUID correlation){var b=CURRENT.get();if(b!=null&&b.context.tenant.equals(tenant)&&!b.pinned&&correlation!=null)CURRENT.set(new Binding(b.recorder,new Context(tenant,b.context.trace,correlation,b.context.span,b.context.cause),b.pinned));}
 public static void projection(int hits,int rebuilds,int merges,int reloads,int unitReads){var b=CURRENT.get();if(b!=null){b.recorder.cacheHits.add(hits);b.recorder.pgRebuilds.add(rebuilds);b.recorder.singleFlightMerges.add(merges);b.recorder.fullReloads.add(reloads);b.recorder.pgUnitReads.add(unitReads);}}
 public static void emit(Operation op,Stage stage,Outcome outcome,Reason reason,long began,Integer candidates){
  var b=CURRENT.get();if(b==null)return;
  var c=b.context;Context child=Set.of(Operation.HTTP,Operation.MQ,Operation.INBOX,Operation.NOTICE,Operation.AGENT).contains(op)?c:new Context(c.tenant,c.trace,c.correlation,UUID.randomUUID(),c.span);
  b.recorder.offer(new Sample(child,op,stage,outcome,reason,Math.max(0,(System.nanoTime()-began)/1000),candidates));
 }
 public static void committed(Operation op,Outcome outcome){
  Binding b=CURRENT.get();if(b==null)return;long began=System.nanoTime();
  Runnable record=()->{try(var scope=b.recorder.new Scope(b.context)){emit(op,Stage.COMMIT,outcome,Reason.NONE,began,null);}};
  if(TransactionSynchronizationManager.isSynchronizationActive())TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){public void afterCommit(){record.run();}});
  else record.run();
 }
 public void offer(Sample sample){if(!enabled||!queue.offer(sample))dropped.increment();}
 public int queued(){return queue.size();}
 public void enabled(boolean value){enabled=value;}
 public synchronized void start(){if(writer!=null)return;writer=Executors.newSingleThreadScheduledExecutor(r->{var t=new Thread(r,"operation-observation");t.setDaemon(true);return t;});writer.scheduleWithFixedDelay(()->{flush();try{cleanup();}catch(RuntimeException failed){writeFailures.increment();}},200,1000,TimeUnit.MILLISECONDS);}
 public int flush(){
  var batch=new ArrayList<Sample>(64);queue.drainTo(batch,64);if(batch.isEmpty())return 0;
  try{
   write.executeWithoutResult(st->{jdbc.execute("SET LOCAL statement_timeout='1000ms'");jdbc.execute("SET LOCAL lock_timeout='100ms'");
    for(var s:batch){var c=s.context;jdbc.update("INSERT INTO operation_observation(tenant_id,trace_id,correlation_id,span_id,cause_id,operation,stage,outcome,reason_code,elapsed_us,candidate_count) VALUES(?,?,?,?,?,?,?,?,?,?,?)",c.tenant,c.trace,c.correlation,c.span,c.cause,s.operation.name(),s.stage.name(),s.outcome.name(),s.reason.name(),s.elapsedUs,s.candidates);}});
   written.add(batch.size());return batch.size();
  }catch(RuntimeException failed){writeFailures.increment();dropped.add(batch.size());return 0;}
 }
 private volatile long cleanupLagMs;
 public long cleanupLagMs(){return cleanupLagMs;}
 public int cleanup(){int n=jdbc.update("DELETE FROM operation_observation WHERE id IN (SELECT id FROM operation_observation WHERE observed_at<clock_timestamp()-interval '24 hours' ORDER BY observed_at,id LIMIT 500)");cleaned.add(n);var lag=jdbc.queryForObject("SELECT COALESCE(GREATEST(0,extract(epoch FROM (clock_timestamp()-min(observed_at)-interval '24 hours'))*1000),0)::bigint FROM operation_observation WHERE observed_at<clock_timestamp()-interval '24 hours'",Long.class);cleanupLagMs=lag==null?0:lag;return n;}
 public Scope event(UUID tenant,String eventId,Map<String,Object> headers){
  // The canonical, tenant-bound outbox, never an MQ header, determines attribution.
  if(!enabled)return root(tenant,null);
  var current=current();if(current!=null&&current.tenant.equals(tenant))return resume(tenant,current.trace,current.correlation,current.span);
  try{var rows=jdbc.queryForList("SELECT trace_id,correlation_id,trace_parent_id FROM outbox_event WHERE tenant_id=? AND event_id=?",tenant.toString(),eventId);
   if(!rows.isEmpty()&&rows.getFirst().get("trace_id")!=null){var r=rows.getFirst();UUID parent=(UUID)r.get("trace_parent_id");
    if(headers!=null&&r.get("trace_id").toString().equals(Objects.toString(headers.get("traceId"),"")))try{parent=UUID.fromString(headers.get("causeId").toString());}catch(RuntimeException ignored){}
    return resume(tenant,(UUID)r.get("trace_id"),(UUID)r.get("correlation_id"),parent);}
  }catch(RuntimeException unavailable){dropped.increment();}
  var scope=root(tenant,null);emit(Operation.INBOX,Stage.RECEIVE,Outcome.DEGRADED,Reason.LEGACY,System.nanoTime(),null);return scope;
 }
 public Scope run(UUID tenant,UUID run){
  if(!enabled)return root(tenant,run);
  try{var rows=jdbc.queryForList("SELECT event_id FROM outbox_event WHERE tenant_id=? AND envelope->'payload'->>'runId'=? ORDER BY created_at DESC,event_id DESC LIMIT 1",tenant.toString(),run.toString());if(!rows.isEmpty()){var scope=event(tenant,rows.getFirst().get("event_id").toString(),null);correlation(tenant,run);pinCorrelation();return scope;}}catch(RuntimeException unavailable){dropped.increment();}
  var scope=root(tenant,run);pinCorrelation();return scope;
 }
 private static void pinCorrelation(){var b=CURRENT.get();if(b!=null)CURRENT.set(new Binding(b.recorder,b.context,true));}
 public static Context outboxContext(String tenant){var b=CURRENT.get();if(b==null||!b.context.tenant.toString().equals(tenant))return null;var c=b.context;return new Context(c.tenant,c.trace,c.correlation,UUID.randomUUID(),c.span);}
 public static void outboxStored(Context c){var b=CURRENT.get();if(c==null||b==null)return;Runnable r=()->b.recorder.offer(new Sample(c,Operation.OUTBOX,Stage.COMMIT,Outcome.COMMITTED,Reason.NONE,0,null));if(TransactionSynchronizationManager.isSynchronizationActive())TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){public void afterCommit(){r.run();}});}
 private volatile String mqStatus="NO_SAMPLE";
 public void mqConnected(boolean available){mqStatus=available?"UP":"DEGRADED";}
 public String mqStatus(){return mqStatus;}
 public static Map<String,Object> headers(UUID trace,UUID correlation,UUID parent){var m=new HashMap<String,Object>();if(trace!=null){m.put("traceId",trace.toString());m.put("correlationId",correlation.toString());m.put("causeId",parent.toString());}return m;}
 public synchronized void close(){enabled=false;if(writer!=null){writer.shutdown();try{writer.awaitTermination(1,TimeUnit.SECONDS);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}writer.shutdownNow();}}
}
