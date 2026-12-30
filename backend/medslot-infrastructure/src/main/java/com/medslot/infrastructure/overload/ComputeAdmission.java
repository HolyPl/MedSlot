package com.medslot.infrastructure.overload;
import java.util.*;
import java.util.concurrent.atomic.LongAdder;

/** One shared in-process gate around actual Java candidate evaluation, including nested calls. */
public final class ComputeAdmission {
 public static final ComputeAdmission SHARED=new ComputeAdmission(4,2);
 private final int totalLimit,tenantLimit;private int inUse;
 private final Map<UUID,Integer> tenants=new HashMap<>();
 private final ThreadLocal<UUID> owner=new ThreadLocal<>();
 private static final ThreadLocal<Integer> BOUNDED_WORKER=ThreadLocal.withInitial(()->0);
 public final LongAdder allowed=new LongAdder(),rejected=new LongAdder();
 public ComputeAdmission(int total,int tenant){if(total<1||tenant<1||tenant>total)throw new IllegalArgumentException();totalLimit=total;tenantLimit=tenant;}
 public interface Permit extends AutoCloseable { void close(); }
 /** Only the already admitted durable Worker uses this synchronous scope, never an HTTP caller. */
 public static Permit boundedWorkerScope(){
  int previous=BOUNDED_WORKER.get();BOUNDED_WORKER.set(previous+1);
  return ()->{if(previous==0)BOUNDED_WORKER.remove();else BOUNDED_WORKER.set(previous);};
 }
 public synchronized Permit acquire(UUID tenant){
  if(BOUNDED_WORKER.get()>0)return ()->{};
  if(tenant.equals(owner.get()))return ()->{};
  if(owner.get()!=null)throw new IllegalStateException("nested tenant mismatch");
  if(inUse>=totalLimit||tenants.getOrDefault(tenant,0)>=tenantLimit){rejected.increment();throw new Busy();}
  inUse++;tenants.merge(tenant,1,Integer::sum);owner.set(tenant);allowed.increment();
  return new Permit(){boolean closed;public void close(){synchronized(ComputeAdmission.this){if(!closed){closed=true;inUse--;tenants.compute(tenant,(k,v)->v==1?null:v-1);owner.remove();}}}};
 }
 public synchronized int inUse(){return inUse;}
 public static final class Busy extends RuntimeException {public Busy(){super("COMPUTE_BUSY");}}
}
