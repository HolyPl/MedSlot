package com.medslot.server.observation;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.observation.*;
import com.medslot.infrastructure.overload.ComputeAdmission;
import org.springframework.context.annotation.*;
import io.micrometer.core.instrument.*;
@Configuration @Profile("identity")
public class ObservationConfiguration {
 @Bean(destroyMethod="close") Observation observation(IdentityService identity,MeterRegistry meters,com.medslot.server.identity.IdentityConfiguration.BoundedDataSourceHolder pool,@org.springframework.beans.factory.annotation.Value("${medslot.observation.writer.enabled:true}") boolean writerEnabled,@org.springframework.beans.factory.annotation.Value("${medslot.observation.enabled:true}") boolean collectionEnabled){
  var o=identity.observation();o.enabled(collectionEnabled);if(writerEnabled&&collectionEnabled)o.start();
  meters.gauge("medslot.observation.queued",o,Observation::queued);meters.gauge("medslot.observation.dropped",o,x->x.dropped.sum());meters.gauge("medslot.observation.written",o,x->x.written.sum());meters.gauge("medslot.observation.write.failures",o,x->x.writeFailures.sum());
  meters.gauge("medslot.db.permits.available",pool,x->x.availablePermits());meters.gauge("medslot.db.ordinary.available",pool,x->x.ordinaryAvailablePermits());meters.gauge("medslot.db.wait.nanoseconds",pool,x->x.waitNanos());meters.gauge("medslot.db.rejected",pool,x->x.rejections());
  meters.gauge("medslot.compute.inuse",ComputeAdmission.SHARED,x->x.inUse());meters.gauge("medslot.compute.rejected",ComputeAdmission.SHARED,x->x.rejected.sum());
  meters.gauge("medslot.observation.cleanup.lag.ms",o,x->x.cleanupLagMs());
  meters.gauge("medslot.cache.hits",o,x->x.cacheHits.sum());meters.gauge("medslot.cache.pg.rebuilds",o,x->x.pgRebuilds.sum());meters.gauge("medslot.cache.singleflight.merged",o,x->x.singleFlightMerges.sum());meters.gauge("medslot.cache.full.reloads",o,x->x.fullReloads.sum());meters.gauge("medslot.cache.pg.unit.reads",o,x->x.pgUnitReads.sum());meters.gauge("medslot.agent.lease.takeovers",o,x->x.leaseTakeovers.sum());
  identity.admission().operations().forEach((operation,c)->{var tags=java.util.List.of(Tag.of("operation",operation.name()));meters.gauge("medslot.admission.allowed",tags,c,x->x.allowed.sum());meters.gauge("medslot.admission.rejected",tags,c,x->x.rateLimited.sum()+x.capacityRejected.sum());meters.gauge("medslot.admission.degraded",tags,c,x->x.degraded.sum());});return o;
 }
 @Bean org.springframework.context.ApplicationListener<org.springframework.context.event.ContextRefreshedEvent> observationWorkerMeters(MeterRegistry meters){return event->{
  event.getApplicationContext().getBeansOfType(com.medslot.server.agent.AgentReadOnlyWorker.class).values().forEach(w->{meters.gauge("medslot.agent.inflight",w,x->x.activeInFlight());meters.gauge("medslot.agent.steps",w,x->x.stepsExecuted());meters.gauge("medslot.agent.mq.claims",w,x->x.mqTriggeredClaims());meters.gauge("medslot.agent.pg.claims",w,x->x.pgFallbackClaims());});
  event.getApplicationContext().getBeansOfType(com.medslot.server.notification.PatientNoticeWorker.class).values().forEach(w->{meters.gauge("medslot.notice.mq.claims",w,x->x.mqClaims());meters.gauge("medslot.notice.pg.claims",w,x->x.pgClaims());});
 };}
 @Bean TenantOperationsService tenantOperationsService(IdentityService identity){return new TenantOperationsService(identity);}
 @Bean org.springframework.boot.actuate.health.HealthIndicator operationDependencies(IdentityService identity,TenantOperationsService operations){
  record Probe(org.springframework.boot.actuate.health.Health health,long sampled){}
  var cached=new java.util.concurrent.atomic.AtomicReference<Probe>();var refreshing=new java.util.concurrent.atomic.AtomicBoolean();
  return ()->{
   var previous=cached.get();long now=System.nanoTime();if(previous!=null&&now-previous.sampled()<1_000_000_000L)return previous.health();
   if(!refreshing.compareAndSet(false,true))return previous==null?org.springframework.boot.actuate.health.Health.unknown().build():previous.health();
   try {
   org.springframework.boot.actuate.health.Health result;
   try(var c=identity.dataSource().getConnection();var st=c.createStatement()){st.setQueryTimeout(1);try(var rs=st.executeQuery("SELECT 1")){rs.next();}
    result="UP".equals(identity.admission().redisStatus())&&"UP".equals(identity.observation().mqStatus())?org.springframework.boot.actuate.health.Health.up().build():org.springframework.boot.actuate.health.Health.status("DEGRADED").build();
   }catch(Exception unavailable){result=org.springframework.boot.actuate.health.Health.down().build();}
   cached.set(new Probe(result,System.nanoTime()));return result;
   }finally{refreshing.set(false);}
  };
 }
}
