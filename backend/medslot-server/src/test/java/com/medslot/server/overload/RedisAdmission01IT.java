package com.medslot.server.overload;
import com.medslot.infrastructure.overload.HighCostAdmission;
import com.medslot.infrastructure.overload.HighCostAdmission.*;
import io.lettuce.core.RedisClient;
import java.net.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class RedisAdmission01IT {
 @Test void realAtomicDualBucketsAndPrivateSocketFailureRecovery()throws Exception {
  String uri=System.getenv().getOrDefault("MEDSLOT_TEST_REDIS_URI","redis://127.0.0.1:16379");
  String prefix="test:f19:"+UUID.randomUUID().toString().replace("-","");
  var control=RedisClient.create(uri);var conn=control.connect();var redis=conn.sync();assertEquals("PONG",redis.ping());
  UUID tenant=UUID.randomUUID(),principal=UUID.randomUUID();String base=prefix+":{"+tenant+"}",u=base+":user:"+principal+":SEARCH",t=base+":compute";
  try(var quota=new HighCostAdmission(uri,prefix,6,2,24,8,4096)){
   quota.check(tenant,principal,Operation.SEARCH,1);assertEquals("5000",redis.hget(u,"u"));
   redis.hset(t,Map.of("u","0","last",Long.toString(redisTime(redis))));String before=redis.hget(u,"u");
   var denied=assertThrows(Rejected.class,()->quota.check(tenant,principal,Operation.BOOKING_PLAN,2));assertEquals(429,denied.status());assertEquals(before,redis.hget(u,"u"));
   // force next request to inspect same user key; rejection cannot debit its initial bucket either
   assertThrows(Rejected.class,()->quota.check(tenant,principal,Operation.SEARCH,1));assertEquals(before,redis.hget(u,"u"));
   UUID concurrentTenant=UUID.randomUUID();String org=prefix+":{"+concurrentTenant+"}:compute";
   var pool=Executors.newFixedThreadPool(12);var start=new CountDownLatch(1);var successes=new AtomicInteger();var all=new ArrayList<Future<?>>();
   long begin=System.nanoTime();
   try{
    for(int i=0;i<48;i++)all.add(pool.submit(()->{try{start.await();quota.check(concurrentTenant,UUID.randomUUID(),Operation.BOOKING_PLAN,2);successes.incrementAndGet();}catch(Rejected expected){assertEquals(429,expected.status());}catch(InterruptedException e){Thread.currentThread().interrupt();throw new RuntimeException(e);}}));
    start.countDown();for(var f:all)f.get(10,TimeUnit.SECONDS);
   }finally{pool.shutdownNow();}
   long elapsedMs=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-begin);
   assertTrue(successes.get()>0);assertTrue(2000L*successes.get()<=24000L+8*elapsedMs+8,"bounded actual refill");
   assertTrue(Long.parseLong(redis.hget(org,"u"))>=0);assertEquals(0,quota.degraded.sum());
   quota.check(UUID.randomUUID(),principal,Operation.BOOKING_PLAN,2);
   System.out.printf("D1001_REDIS successes=%d cost=2 elapsedMs=%d degraded=0%n",successes.get(),elapsedMs);
   UUID badTenant=UUID.randomUUID();String badUser=prefix+":{"+badTenant+"}:user:"+principal+":SEARCH";
   quota.check(badTenant,principal,Operation.SEARCH,1);redis.hset(badUser,"u","-1");
   quota.check(badTenant,principal,Operation.SEARCH,1);assertEquals(1,quota.degraded.sum());assertEquals(1,quota.operations().get(Operation.SEARCH).degraded.sum());
   System.out.println("D1001_REDIS invalidState=boundedLocalFallback");

  }
  // A private TCP relay, never stopping or pausing the shared Redis server.
  URI parsed=URI.create(uri);try(var relay=new Relay(parsed.getHost(),parsed.getPort()<0?6379:parsed.getPort());var quota=new HighCostAdmission("redis://127.0.0.1:"+relay.port(),prefix+":relay",6,2,24,8,16)){
   UUID tid=UUID.randomUUID(),pid=UUID.randomUUID();quota.check(tid,pid,Operation.BOOKING_PLAN,2);assertEquals(0,quota.degraded.sum());
   relay.breakConnections();quota.check(tid,pid,Operation.BOOKING_PLAN,2);assertEquals(1,quota.degraded.sum());
   assertEquals(429,assertThrows(Rejected.class,()->quota.check(tid,pid,Operation.BOOKING_PLAN,2)).status());
   relay.available.set(true);long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);boolean recovered=false;
   while(System.nanoTime()<until){Thread.sleep(100);long d=quota.degraded.sum();try{quota.check(UUID.randomUUID(),pid,Operation.SEARCH,1);if(quota.degraded.sum()==d){recovered=true;break;}}catch(Rejected expected){}}
   assertTrue(recovered);System.out.println("D1001_REDIS privateSocketFailure=bounded recovery=Redis");
  }
  try(var local=new HighCostAdmission(null,prefix,6,2,24,8,2)){
   local.check(tenant,principal,Operation.BOOKING_PLAN,2);assertEquals(503,assertThrows(Rejected.class,()->local.check(UUID.randomUUID(),principal,Operation.SEARCH,1)).status());assertEquals(2,local.localEntries());
  }finally{
   // Delete only random test namespace, no FLUSHDB/shared key mutation.
   var keys=redis.keys(prefix+"*");if(!keys.isEmpty())redis.del(keys.toArray(String[]::new));conn.close();control.shutdown();
  }
 }
 private static long redisTime(io.lettuce.core.api.sync.RedisCommands<String,String> redis){var t=redis.time();return Long.parseLong(t.get(0))*1000+Long.parseLong(t.get(1))/1000;}
 private static final class Relay implements AutoCloseable {
  final AtomicBoolean available=new AtomicBoolean(true);final ServerSocket listener;final ExecutorService workers=Executors.newCachedThreadPool();final Set<Socket>sockets=ConcurrentHashMap.newKeySet();volatile boolean closed;
  Relay(String host,int port)throws IOException{listener=new ServerSocket(0,32,InetAddress.getLoopbackAddress());workers.submit(()->{while(!closed){try{Socket in=listener.accept();if(!available.get()){in.close();continue;}Socket out=new Socket(host,port);sockets.add(in);sockets.add(out);workers.submit(()->copy(in,out));workers.submit(()->copy(out,in));}catch(IOException e){if(!closed)throw new UncheckedIOException(e);}}});}
  int port(){return listener.getLocalPort();}
  void copy(Socket from,Socket to){try{from.getInputStream().transferTo(to.getOutputStream());}catch(IOException ignored){}finally{try{from.close();to.close();}catch(IOException ignored){}sockets.remove(from);sockets.remove(to);}}
  void breakConnections(){available.set(false);for(var s:sockets)try{s.close();}catch(IOException ignored){}}
  public void close()throws IOException{closed=true;listener.close();breakConnections();workers.shutdownNow();}
 }
}
