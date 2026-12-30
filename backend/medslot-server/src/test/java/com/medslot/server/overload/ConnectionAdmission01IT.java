package com.medslot.server.overload;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.overload.CriticalConnectionScope;
import com.medslot.server.identity.IdentityConfiguration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class ConnectionAdmission01IT {
 @Test void computationTotalTenantNestingAndExceptionRelease()throws Exception {
  var gate=new com.medslot.infrastructure.overload.ComputeAdmission(4,2);
  var ready=new CountDownLatch(4);var release=new CountDownLatch(1);var workers=Executors.newFixedThreadPool(4);var all=new java.util.ArrayList<Future<?>>();
  var a=java.util.UUID.randomUUID();var b=java.util.UUID.randomUUID();
  try{
   for(var tenant:java.util.List.of(a,a,b,b))all.add(workers.submit(()->{try(var permit=gate.acquire(tenant);var nested=gate.acquire(tenant)){ready.countDown();assertTrue(release.await(10,TimeUnit.SECONDS));}catch(InterruptedException e){throw new RuntimeException(e);}}));
   assertTrue(ready.await(5,TimeUnit.SECONDS));assertEquals(4,gate.inUse());
   assertThrows(com.medslot.infrastructure.overload.ComputeAdmission.Busy.class,()->gate.acquire(java.util.UUID.randomUUID()));
   try(var admitted=com.medslot.infrastructure.overload.ComputeAdmission.boundedWorkerScope();var job=gate.acquire(a)){
    assertEquals(4,gate.inUse()); // Worker uses its preclaimed slots, never burns an attempt on frontend saturation.
   }
   assertThrows(com.medslot.infrastructure.overload.ComputeAdmission.Busy.class,()->gate.acquire(a)); // scope cleared
  }finally{release.countDown();for(var f:all)f.get(5,TimeUnit.SECONDS);workers.shutdownNow();}
  assertEquals(0,gate.inUse());
  assertThrows(IllegalStateException.class,()->{try(var permit=gate.acquire(a)){throw new IllegalStateException("work failure");}});assertEquals(0,gate.inUse());
 }
 @Test void actualOpenFailureInterruptDoubleCloseAndCriticalScope()throws Exception {
  var holder=new IdentityConfiguration.BoundedDataSourceHolder();
  var ds=IdentityConfiguration.boundedDataSource(DatabaseMigrations.environmentDataSource(),4,200,1,holder);
  try(var a=ds.getConnection();var b=ds.getConnection();var c=ds.getConnection()){
   var entered=new CountDownLatch(1);var interrupted=new AtomicBoolean();
   Thread blocked=new Thread(()->{entered.countDown();try(var unexpected=ds.getConnection()){fail("ordinary over capacity");}catch(IdentityConfiguration.DbPoolOverloadedException expected){interrupted.set(Thread.currentThread().isInterrupted());}catch(Exception failure){throw new RuntimeException(failure);}});
   blocked.start();assertTrue(entered.await(2,TimeUnit.SECONDS));blocked.interrupt();blocked.join(2000);assertFalse(blocked.isAlive());assertTrue(interrupted.get());assertEquals(1,holder.availablePermits());
   try(var scope=CriticalConnectionScope.open();var critical=ds.getConnection()){assertEquals(0,holder.availablePermits());try(var st=critical.createStatement();var rs=st.executeQuery("SELECT 1")){assertTrue(rs.next());assertEquals(1,rs.getInt(1));}critical.close();critical.close();}
   assertFalse(CriticalConnectionScope.active());assertEquals(1,holder.availablePermits());assertEquals(0,holder.ordinaryAvailablePermits());
  }
  assertEquals(4,holder.availablePermits());assertEquals(3,holder.ordinaryAvailablePermits());
  var criticals=new java.util.ArrayList<java.sql.Connection>();
  try {
   try(var scope=CriticalConnectionScope.open()){for(int i=0;i<4;i++)criticals.add(ds.getConnection());}
   long begin=System.nanoTime();assertThrows(IdentityConfiguration.DbPoolOverloadedException.class,ds::getConnection);
   assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-begin)<1000);assertEquals(0,holder.availablePermits());assertEquals(3,holder.ordinaryAvailablePermits());
  } finally {for(var c:criticals)c.close();}
  assertEquals(4,holder.availablePermits());assertEquals(3,holder.ordinaryAvailablePermits());
  // Only a dedicated test connector is broken; no database/container configuration is touched.
  var unavailable=new org.postgresql.ds.PGSimpleDataSource();unavailable.setServerNames(new String[]{"127.0.0.1"});unavailable.setPortNumbers(new int[]{1});unavailable.setConnectTimeout(1);
  var failed=IdentityConfiguration.boundedDataSource(unavailable,4,200,1,holder);
  assertThrows(java.sql.SQLException.class,failed::getConnection);assertEquals(4,holder.availablePermits());assertEquals(3,holder.ordinaryAvailablePermits());
  var one=IdentityConfiguration.boundedDataSource(DatabaseMigrations.environmentDataSource(),1,100,4,holder);try(var c=one.getConnection()){assertEquals(0,holder.availablePermits());}assertEquals(1,holder.ordinaryAvailablePermits());
 }
}
