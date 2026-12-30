package com.medslot.server.overload;
import com.medslot.infrastructure.overload.HighCostAdmission;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class RedisReconnect02IT {
 @Test void lateFailureCannotRemoveReplacementRealConnection()throws Exception {
  try(var quota=new HighCostAdmission("redis://127.0.0.1:16379","test:late:"+UUID.randomUUID(),100,100,100,100,16)){
   UUID tenant=UUID.randomUUID(),principal=UUID.randomUUID();quota.check(tenant,principal,HighCostAdmission.Operation.SEARCH,1);
   var field=HighCostAdmission.class.getDeclaredField("connectionState");field.setAccessible(true);
   var state=(java.util.concurrent.atomic.AtomicReference<?>)field.get(quota);Object old=state.get();
   quota.disconnect();quota.check(tenant,principal,HighCostAdmission.Operation.SEARCH,1);Object replacement=state.get();assertNotSame(old,replacement);
   var invalidate=HighCostAdmission.class.getDeclaredMethod("invalidate",old.getClass());invalidate.setAccessible(true);invalidate.invoke(quota,old);
   assertSame(replacement,state.get());long attempts=quota.connectAttempts.sum(),degraded=quota.degraded.sum();
   quota.check(tenant,principal,HighCostAdmission.Operation.SEARCH,1);assertEquals(attempts,quota.connectAttempts.sum());assertEquals(degraded,quota.degraded.sum());assertEquals(0,degraded);
  }
 }
 @Test void concurrentUnavailableFirstConnectHasOneAttemptInBackoff()throws Exception {
  var accepts=new AtomicInteger();var stop=new AtomicBoolean();
  try(var server=new ServerSocket(0,64,InetAddress.getLoopbackAddress());var quota=new HighCostAdmission("redis://127.0.0.1:"+server.getLocalPort(),"test:reconnect",100,100,100,100,4096)){
   Thread listener=new Thread(()->{while(!stop.get()){try(var socket=server.accept()){accepts.incrementAndGet();}catch(Exception e){if(!stop.get())throw new RuntimeException(e);}}});listener.setDaemon(true);listener.start();
   var pool=Executors.newFixedThreadPool(16);var go=new CountDownLatch(1);var ready=new CountDownLatch(16);var futures=new ArrayList<Future<?>>();
   long began=System.nanoTime();
   try{for(int i=0;i<16;i++)futures.add(pool.submit(()->{ready.countDown();try{go.await();quota.check(UUID.randomUUID(),UUID.randomUUID(),HighCostAdmission.Operation.SEARCH,1);}catch(HighCostAdmission.Rejected expected){}catch(InterruptedException e){Thread.currentThread().interrupt();throw new RuntimeException(e);}}));assertTrue(ready.await(5,TimeUnit.SECONDS));go.countDown();for(var f:futures)f.get(10,TimeUnit.SECONDS);}finally{pool.shutdownNow();stop.set(true);server.close();listener.join(2000);}
   System.out.printf("D1002_RECONNECT sockets=%d elapsedMs=%d%n",accepts.get(),TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-began));assertEquals(1,accepts.get());
  }
 }
}
