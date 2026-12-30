package com.medslot.infrastructure.overload;

import com.medslot.domain.overload.AdmissionAlgorithms;
import com.medslot.domain.overload.AdmissionAlgorithms.Bucket;
import io.lettuce.core.*;
import io.lettuce.core.api.StatefulRedisConnection;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.LongAdder;

/** Two atomic buckets. Redis is advisory capacity control; PostgreSQL remains business authority. */
public final class HighCostAdmission implements AutoCloseable {
 public enum Operation { SEARCH, BOOKING_PLAN, CHANGE_PLAN, RECOVERY_PLAN, AGENT_START, AGENT_TURN, BOOKING_SSE, RECOVERY_SSE, AGENT_SSE }
 public static final class Rejected extends RuntimeException {
  private final int status;private final String code;private final long retryMs;
  public Rejected(int status,String code,long retryMs){super(code);this.status=status;this.code=code;this.retryMs=retryMs;}
  public int status(){return status;}public String code(){return code;}public long retrySeconds(){return Math.max(1,(retryMs+999)/1000);}
 }
 public static final class OperationCounters {public final LongAdder allowed=new LongAdder(),rateLimited=new LongAdder(),capacityRejected=new LongAdder(),degraded=new LongAdder();}
 private final Map<Operation,OperationCounters> operations=new EnumMap<>(Operation.class);
 public Map<Operation,OperationCounters> operations(){return Collections.unmodifiableMap(operations);}
 public final LongAdder allowed=new LongAdder(),rejected=new LongAdder(),degraded=new LongAdder();
 private final int uc,ur,tc,tr,maxLocal;private final String prefix;private final RedisClient client;
 private record ConnectionState(StatefulRedisConnection<String,String> connection,long generation,boolean connecting,Long nextTry) {}
 private final java.util.concurrent.atomic.AtomicReference<ConnectionState> connectionState=new java.util.concurrent.atomic.AtomicReference<>(new ConnectionState(null,0,false,null));
 private final java.util.concurrent.atomic.AtomicBoolean closed=new java.util.concurrent.atomic.AtomicBoolean();
 public final LongAdder connectAttempts=new LongAdder();
 private final Map<String,Local> local=new HashMap<>();
 private record Local(Bucket bucket,long expiry) {}
 private static final String LUA="""
 local tm=redis.call('TIME'); local now=tonumber(tm[1])*1000+math.floor(tonumber(tm[2])/1000)
 local cost=tonumber(ARGV[5])*1000
 local function read(k,c,r)
   local b=redis.call('HMGET',k,'u','last'); local u=tonumber(b[1]);local last=tonumber(b[2])
   if not b[1] and not b[2] then u=c*1000;last=now
   elseif not u or not last or u<0 or u>c*1000 or last<0 or last>9007199254740991 or u~=math.floor(u) or last~=math.floor(last) then return nil end
   local elapsed=math.min(math.max(0,now-last),math.ceil(c*1000/r))
   return {math.min(c*1000,u+elapsed*r),math.max(last,now),math.max(1,2*math.ceil(c*1000/r))}
 end
 local a=read(KEYS[1],tonumber(ARGV[1]),tonumber(ARGV[2]));local b=read(KEYS[2],tonumber(ARGV[3]),tonumber(ARGV[4]))
 if not a or not b then return {-1} end
 local wait=math.max(math.ceil(math.max(0,cost-a[1])/tonumber(ARGV[2])),math.ceil(math.max(0,cost-b[1])/tonumber(ARGV[4])))
 if wait>0 then return {wait} end
 for i,v in ipairs({a,b}) do redis.call('HSET',KEYS[i],'u',v[1]-cost,'last',v[2]);redis.call('PEXPIRE',KEYS[i],v[3]) end
 return {0}
 """;
 public HighCostAdmission(String uri,String prefix,int uc,int ur,int tc,int tr,int maxLocal){
  AdmissionAlgorithms.validate(uc,ur,2);AdmissionAlgorithms.validate(tc,tr,2);
  if(uc<4||tc<4||ur<2||tr<2||maxLocal<2||maxLocal>4096||prefix==null||!prefix.matches("[a-zA-Z0-9:_-]{1,80}"))throw new IllegalArgumentException("invalid admission bounds");
  for(var op:Operation.values())operations.put(op,new OperationCounters());
  this.uc=uc;this.ur=ur;this.tc=tc;this.tr=tr;this.maxLocal=maxLocal;this.prefix=prefix;
  if(uri==null||uri.isBlank())client=null;
  else {client=RedisClient.create(uri);client.setDefaultTimeout(Duration.ofMillis(50));client.setOptions(ClientOptions.builder().socketOptions(SocketOptions.builder().connectTimeout(Duration.ofMillis(50)).build()).autoReconnect(false).build());}
 }
 public HighCostAdmission(){this(null,"ms:f19",6,2,24,8,4096);}
 public void check(UUID tenant,UUID principal,Operation operation,int cost){
  Objects.requireNonNull(tenant);Objects.requireNonNull(principal);Objects.requireNonNull(operation);
  AdmissionAlgorithms.validate(uc,ur,cost);AdmissionAlgorithms.validate(tc,tr,cost);
  String base=prefix+":{"+tenant+"}",user=base+":user:"+principal+":"+operation,org=base+":compute";
  var counters=operations.get(operation);
  Long wait=null;
  ConnectionState acquired=connected();
  if(acquired!=null){
   try{
    List<Long> r=acquired.connection().sync().eval(LUA,ScriptOutputType.MULTI,new String[]{user,org},""+uc,""+ur,""+tc,""+tr,""+cost);
    if(r==null||r.size()!=1||r.getFirst()<0)throw new IllegalStateException("invalid quota state");wait=r.getFirst();
   }catch(RuntimeException failure){invalidate(acquired);}
  }
  if(wait==null){degraded.increment();counters.degraded.increment();try{wait=localDebit(user,org,cost);}catch(Rejected full){counters.capacityRejected.increment();throw full;}}
  if(wait>0){rejected.increment();counters.rateLimited.increment();throw new Rejected(429,"RATE_LIMITED",wait);}allowed.increment();counters.allowed.increment();
 }
 private ConnectionState connected(){
  if(client==null||closed.get())return null;
  ConnectionState old=connectionState.get();
  if(old.connection()!=null)return old;
  long now=System.nanoTime();
  if(old.connecting() || old.nextTry()!=null && now-old.nextTry()<0)return null;
  ConnectionState creating=new ConnectionState(null,old.generation()+1,true,null);
  if(!connectionState.compareAndSet(old,creating))return null;
  StatefulRedisConnection<String,String> fresh=null;
  try{
   connectAttempts.increment();fresh=client.connect();
   ConnectionState live=new ConnectionState(fresh,creating.generation(),false,null);
   if(!closed.get()&&connectionState.compareAndSet(creating,live))return live;
   fresh.close();return null;
  }catch(RuntimeException failure){
   connectionState.compareAndSet(creating,new ConnectionState(null,creating.generation(),false,System.nanoTime()+1_000_000_000L));
   if(fresh!=null)try{fresh.close();}catch(RuntimeException ignored){}
   return null;
  }
 }
 private void invalidate(ConnectionState failed){
  ConnectionState backedOff=new ConnectionState(null,failed.generation(),false,System.nanoTime()+1_000_000_000L);
  if(connectionState.compareAndSet(failed,backedOff))try{failed.connection().close();}catch(RuntimeException ignored){}
 }
 private synchronized long localDebit(String u,String t,int cost){
  long now=java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
  local.entrySet().removeIf(e->e.getValue().expiry<=now);
  int missing=(local.containsKey(u)?0:1)+(local.containsKey(t)?0:1);
  if(local.size()+missing>maxLocal){rejected.increment();throw new Rejected(503,"ADMISSION_CAPACITY",1000);}
  var a=local.get(u);var b=local.get(t);
  var d=AdmissionAlgorithms.debit(a==null?null:a.bucket,uc/2,ur/2,b==null?null:b.bucket,tc/2,tr/2,cost,now);
  if(d.allowed()){
   local.put(u,new Local(d.user(),now+2*(1000L*(uc/2)+(ur/2)-1)/(ur/2)));
   local.put(t,new Local(d.tenant(),now+2*(1000L*(tc/2)+(tr/2)-1)/(tr/2)));
  }
  return d.waitMs();
 }
 /** Closes only this admission client's socket; used for lifecycle and isolated failure verification. */
 public void disconnect(){
  ConnectionState old,next;
  do{old=connectionState.get();next=new ConnectionState(null,old.generation()+1,false,null);}while(!connectionState.compareAndSet(old,next));
  if(old.connection()!=null)try{old.connection().close();}catch(RuntimeException ignored){}
 }
 public String redisStatus(){
  if(client==null)return "NOT_CONFIGURED";
  if(closed.get())return "DEGRADED";
  var c=connectionState.get().connection();
  if(c==null){var s=connected();c=s==null?null:s.connection();}
  return c!=null&&c.isOpen()?"UP":"DEGRADED";
 }
 public int localEntries(){synchronized(this){return local.size();}}
 public void close(){if(closed.compareAndSet(false,true)){disconnect();if(client!=null)client.shutdown();}}
}
