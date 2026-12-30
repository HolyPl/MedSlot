package com.medslot.server.identity;

import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import org.springframework.context.annotation.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.scheduling.annotation.EnableScheduling;
import java.util.List;

@Configuration
@Profile("identity")
@EnableScheduling
public class IdentityConfiguration {
 @Bean IdentityService identityService(@Value("${medslot.db.schema:medslot}") String schema,
   @Value("${medslot.auth.login.max-failures:5}") int maxFailures,
   @Value("${medslot.auth.login.window-seconds:900}") int windowSeconds,
   @Value("${medslot.auth.login.block-seconds:900}") int blockSeconds,
   @Value("${medslot.db.max-connections:32}") int maxConnections,
   @Value("${medslot.db.acquire-timeout-ms:5000}") long acquireTimeoutMs,
   @Value("${medslot.db.reserved-connections:4}") int reservedConnections,
   @Value("${medslot.overload.redis.uri:}") String redisUri,
   @Value("${medslot.overload.redis.prefix:ms:f19}") String quotaPrefix,
   @Value("${medslot.overload.user.capacity:6}") int userCapacity,
   @Value("${medslot.overload.user.rate:2}") int userRate,
   @Value("${medslot.overload.tenant.capacity:24}") int tenantCapacity,
   @Value("${medslot.overload.tenant.rate:8}") int tenantRate,
   BoundedDataSourceHolder holder) {
  if(!schema.matches("[a-z][a-z0-9_]{0,62}")) throw new IllegalArgumentException("Invalid schema");
  var ds=DatabaseMigrations.environmentDataSource();
  DatabaseMigrations.configure(ds,schema).migrate();
  ds.setCurrentSchema(schema+",public");
  var bounded=boundedDataSource(ds,Math.max(1,maxConnections),Math.max(50L,acquireTimeoutMs),reservedConnections,holder);
  var service=new IdentityService(bounded,new IdentityService.LoginPolicy(maxFailures,windowSeconds,blockSeconds));
  String resolved=redisUri.isBlank()?System.getenv("MEDSLOT_REDIS_URI"):redisUri;
  service.configureAdmission(new com.medslot.infrastructure.overload.HighCostAdmission(resolved,quotaPrefix,userCapacity,userRate,tenantCapacity,tenantRate,4096));
  if(resolved==null||resolved.isBlank())org.slf4j.LoggerFactory.getLogger(IdentityConfiguration.class).warn("F19 Redis unconfigured: bounded per-instance degraded admission enabled");
  return service;
 }

 @Bean(destroyMethod="close") com.medslot.infrastructure.overload.HighCostAdmission highCostAdmission(IdentityService service){return service.admission();}
 @Bean BoundedDataSourceHolder boundedDataSourceHolder() {
  return new BoundedDataSourceHolder();
 }

 public static final class DbPoolOverloadedException extends RuntimeException {
  public DbPoolOverloadedException(String message) { super(message); }
  public DbPoolOverloadedException(String message, Throwable cause) { super(message, cause); }
 }

 public static final class BoundedDataSourceHolder {
  private volatile java.util.concurrent.Semaphore permits;
  private volatile int maxConnections;
  private volatile java.util.concurrent.Semaphore ordinary;
  private final java.util.concurrent.atomic.AtomicLong waitNanos=new java.util.concurrent.atomic.AtomicLong(), allowed=new java.util.concurrent.atomic.AtomicLong(), criticalAllowed=new java.util.concurrent.atomic.AtomicLong();
  private final java.util.concurrent.atomic.AtomicLong rejections = new java.util.concurrent.atomic.AtomicLong();
  void attach(java.util.concurrent.Semaphore permits, int maxConnections) {
   this.permits = permits;
   this.maxConnections = maxConnections;
  }
  public int maxConnections() { return maxConnections; }
  public int availablePermits() { return permits == null ? 0 : permits.availablePermits(); }
  public int ordinaryAvailablePermits() { return ordinary==null ? availablePermits() : ordinary.availablePermits(); }
  public long waitNanos(){return waitNanos.get();}
  public long allowed(){return allowed.get();}
  public long criticalAllowed(){return criticalAllowed.get();}
  public long rejections() { return rejections.get(); }
  void recordRejection() { rejections.incrementAndGet(); }
 }

 /**
  * Bounded fair Semaphore DataSource proxy (D-M04-02 §2):
  * - Bounded wait via tryAcquire(acquireTimeoutMs, MILLISECONDS); rejects with DbPoolOverloadedException (HTTP 503).
  * - Restores interrupt flag cleanly on InterruptedException.
  * - Releases each acquired permit at most once (AtomicBoolean) on Connection.close() or open failure.
  */
 public static javax.sql.DataSource boundedDataSource(javax.sql.DataSource delegate,int maxConnections,
   long acquireTimeoutMs,BoundedDataSourceHolder holder) {
  return boundedDataSource(delegate,maxConnections,acquireTimeoutMs,0,holder);
 }
 public static javax.sql.DataSource boundedDataSource(javax.sql.DataSource delegate,int maxConnections,
   long acquireTimeoutMs,int reserved,BoundedDataSourceHolder holder) {
  if(maxConnections<1||acquireTimeoutMs<1||reserved<0)throw new IllegalArgumentException("invalid DB admission configuration");
  int reserve=Math.min(reserved,maxConnections-1);
  var total=new java.util.concurrent.Semaphore(maxConnections,true);
  var ordinary=new java.util.concurrent.Semaphore(maxConnections-reserve,true);
  if(holder!=null){holder.attach(total,maxConnections);holder.ordinary=ordinary;}
  return (javax.sql.DataSource)java.lang.reflect.Proxy.newProxyInstance(javax.sql.DataSource.class.getClassLoader(),new Class<?>[]{javax.sql.DataSource.class},(proxy,method,args)->{
   if(!"getConnection".equals(method.getName())){try{return method.invoke(delegate,args);}catch(java.lang.reflect.InvocationTargetException e){throw e.getTargetException();}}
   boolean normal=!com.medslot.infrastructure.overload.CriticalConnectionScope.active(),gotOrdinary=false,gotTotal=false;
   long began=System.nanoTime();
   long deadline=began+java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(acquireTimeoutMs);
   try {
    if(normal){gotOrdinary=ordinary.tryAcquire(Math.max(0,deadline-System.nanoTime()),java.util.concurrent.TimeUnit.NANOSECONDS);if(!gotOrdinary)throw new DbPoolOverloadedException("ordinary DB capacity exhausted");}
    gotTotal=total.tryAcquire(Math.max(0,deadline-System.nanoTime()),java.util.concurrent.TimeUnit.NANOSECONDS);
    if(!gotTotal)throw new DbPoolOverloadedException("DB capacity exhausted");
    if(holder!=null)holder.waitNanos.addAndGet(System.nanoTime()-began);
    java.sql.Connection raw;
    try{raw=(java.sql.Connection)method.invoke(delegate,args);}catch(java.lang.reflect.InvocationTargetException e){throw e.getTargetException();}
    if(holder!=null){holder.allowed.incrementAndGet();if(!normal)holder.criticalAllowed.incrementAndGet();}
    var closed=new java.util.concurrent.atomic.AtomicBoolean(false);
    return java.lang.reflect.Proxy.newProxyInstance(java.sql.Connection.class.getClassLoader(),new Class<?>[]{java.sql.Connection.class},(cp,cm,ca)->{
     if("close".equals(cm.getName())){
      if(!closed.compareAndSet(false,true))return null;
      try{return cm.invoke(raw,ca);}catch(java.lang.reflect.InvocationTargetException e){throw e.getTargetException();}
      finally{total.release();if(normal)ordinary.release();}
     }
     try{return cm.invoke(raw,ca);}catch(java.lang.reflect.InvocationTargetException e){throw e.getTargetException();}
    });
   } catch(Throwable e){
    if(holder!=null&&!gotTotal)holder.waitNanos.addAndGet(System.nanoTime()-began);
    if(gotTotal)total.release();if(gotOrdinary)ordinary.release();
    if(e instanceof InterruptedException){Thread.currentThread().interrupt();if(holder!=null)holder.recordRejection();throw new DbPoolOverloadedException("interrupted waiting for DB capacity",e);}
    if(e instanceof DbPoolOverloadedException&&holder!=null)holder.recordRejection();throw e;
   }
  });
 }
 private static final org.springframework.security.web.util.matcher.RequestMatcher CRITICAL=
  new org.springframework.security.web.util.matcher.OrRequestMatcher(
   new org.springframework.security.web.util.matcher.AntPathRequestMatcher("/api/tenants/*/holds/*/confirm","POST"),
   new org.springframework.security.web.util.matcher.AntPathRequestMatcher("/api/tenants/*/appointments/*/cancel","POST"),
   new org.springframework.security.web.util.matcher.AntPathRequestMatcher("/api/tenants/*/resources/EQUIPMENT/*/operating-status","PUT"),
   new org.springframework.security.web.util.matcher.AntPathRequestMatcher("/api/tenants/*/resources/STAFF/*/operating-status","PUT"),
   new org.springframework.security.web.util.matcher.AntPathRequestMatcher("/api/tenants/*/departments/*/staff/*/status","PATCH"));
 @Bean SecurityFilterChain identitySecurity(HttpSecurity http,IdentityService service) throws Exception {
  return http.csrf(c->c.disable()).sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
   .requestCache(c->c.disable()).httpBasic(c->c.disable()).formLogin(c->c.disable())
   .authorizeHttpRequests(a->a.dispatcherTypeMatchers(DispatcherType.ERROR,DispatcherType.ASYNC).permitAll().requestMatchers("/actuator/health/**").permitAll()
    .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/auth/login").permitAll()
    .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/auth/logout").authenticated()
    .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/auth/me").authenticated()
    // EXAM_STAFF needs its own staff/department context; the service enforces object identity and department scope.
    .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/tenants/*/departments/*").authenticated()
    .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/tenants/*/departments/*/staff/*").authenticated()
    .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/tenants/*/exam-orders/*/plan-progress/*/events").hasRole("PATIENT")
    .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/tenants/*/incidents/*/recovery-plans/*/events").hasRole("OPERATOR")
    .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/tenants/*/operations/summary","/api/tenants/*/operations/events").hasRole("ADMIN")
    .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/tenants/*/notification-jobs").hasRole("ADMIN")
    .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/tenants/*/notification-jobs/*/retry").hasRole("ADMIN")
    // PATIENT can read only its own patient row; the service checks patientId.
    .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/tenants/*/patients/*").authenticated()
    .requestMatchers(org.springframework.http.HttpMethod.PUT,"/api/tenants/*/patients/me/password").authenticated()
    // D-M04-01A/B + D-M04-02: PATIENT-self booking plan, hold, confirm, detail, history, cancel, reschedule, and receipt recovery.
    .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/tenants/*/exam-orders/*/plans").hasRole("PATIENT")
    .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/tenants/*/holds").hasRole("PATIENT")
    .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/tenants/*/holds/*").hasRole("PATIENT")
    .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/tenants/*/holds/*/confirm").hasRole("PATIENT")
    .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/tenants/*/appointments").hasRole("PATIENT")
    .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/tenants/*/appointments/*").hasRole("PATIENT")
    .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/tenants/*/appointments/*/change-plans").hasRole("PATIENT")
    .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/tenants/*/appointments/*/cancel").hasRole("PATIENT")
    .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/tenants/*/appointments/*/reschedule").hasRole("PATIENT")
    .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/tenants/*/booking-operations/*").hasRole("PATIENT")
    .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/tenants/*/waitlist/entries").hasRole("PATIENT")
    .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/tenants/*/waitlist/entries").hasRole("PATIENT")
    .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/tenants/*/waitlist/entries/*").hasRole("PATIENT")
    .requestMatchers(org.springframework.http.HttpMethod.DELETE,"/api/tenants/*/waitlist/entries/*").hasRole("PATIENT")
    .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/tenants/*/waitlist/offers/*/accept").hasRole("PATIENT")
    .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/tenants/*/waitlist/offers/*/decline").hasRole("PATIENT")
    // D-M06-01: Onsite fulfillment check-in (PATIENT self) & staff task queue/start/complete (EXAM_STAFF assigned).
    .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/tenants/*/exam-tasks/*/check-in").hasRole("PATIENT")
    .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/tenants/*/exam-tasks").hasRole("EXAM_STAFF")
    .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/tenants/*/exam-tasks/*/start").hasRole("EXAM_STAFF")
    .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/tenants/*/exam-tasks/*/complete").hasRole("EXAM_STAFF")
    // D-M07-01: Incident reporting (OPERATOR or scoped EXAM_STAFF) & operator list/detail/resource-recovery (OPERATOR only).
    .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/tenants/*/incidents").hasAnyRole("OPERATOR","EXAM_STAFF")
    .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/tenants/*/incidents").hasRole("OPERATOR")
    .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/tenants/*/incidents/*").hasRole("OPERATOR")
    .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/tenants/*/incidents/*/resource-recovery").hasRole("OPERATOR")
    // D-M07-02: Recovery suggestion generation & comparison (OPERATOR only; zero booking mutation).
    .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/tenants/*/incidents/*/recovery-plans").hasRole("OPERATOR")
    .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/tenants/*/incidents/*/recovery-plans/*").hasRole("OPERATOR")
    // D-M07-03A: Recovery review & dual-operator approval (OPERATOR) and independent patient consent (PATIENT).
    .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/tenants/*/recovery-reviews").hasRole("OPERATOR")
    .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/tenants/*/recovery-reviews").hasRole("OPERATOR")
    .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/tenants/*/recovery-reviews/*").hasRole("OPERATOR")
    .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/tenants/*/recovery-reviews/*/decisions").hasRole("OPERATOR")
    .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/tenants/*/me/recovery-consents").hasRole("PATIENT")
    .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/tenants/*/me/recovery-consents/*").hasRole("PATIENT")
    .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/tenants/*/me/recovery-consents/*/decisions").hasRole("PATIENT")
    // D-M07-03B: Multi-appointment atomic recovery publish, manual cases, and explicit incident resolution (OPERATOR only).
    .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/tenants/*/recovery-reviews/*/commit").hasRole("OPERATOR")
    .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/tenants/*/recovery-cases").hasRole("OPERATOR")
    .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/tenants/*/recovery-cases/*").hasRole("OPERATOR")
    .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/tenants/*/recovery-cases/*/actions").hasRole("OPERATOR")
    .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/tenants/*/incidents/*/resolve").hasRole("OPERATOR")
    // D-M08-05/06: Patient read-only negotiation & formal execution (PATIENT only; routes exist only when flags are enabled).
    .requestMatchers("/api/tenants/*/agent-runs","/api/tenants/*/agent-runs/**").hasRole("PATIENT")
    .requestMatchers("/api/tenants/*/preferences/time-of-day").hasRole("PATIENT")
    .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/tenants/*/notifications").hasRole("PATIENT")
    .requestMatchers(org.springframework.http.HttpMethod.PUT,"/api/tenants/*/notifications/*/read").hasRole("PATIENT")
    .requestMatchers("/api/tenants/*/agent-executions","/api/tenants/*/agent-executions/**").hasRole("PATIENT")
    .anyRequest().hasRole("ADMIN"))
   .exceptionHandling(e->e.authenticationEntryPoint((q,r,x)->r.sendError(401)).accessDeniedHandler((q,r,x)->r.sendError(403)))
   .addFilterBefore(new OncePerRequestFilter() {
    protected void doFilterInternal(HttpServletRequest q,HttpServletResponse r,FilterChain chain) throws ServletException,IOException {
     java.util.UUID requestTrace=java.util.UUID.randomUUID();r.setHeader("X-Trace-Id",requestTrace.toString());
     boolean critical=CRITICAL.matches(q);
     String header=q.getHeader("Authorization");
     if(header!=null) {
      try (var scope=critical ? com.medslot.infrastructure.overload.CriticalConnectionScope.open() : null) {
       if(!header.startsWith("Bearer ")) throw new IdentityService.Denied();
       var actor=service.authenticate(header.substring(7));
       var self=service.currentIdentity(actor);
       var authorities=self.roles().stream().map(role->new SimpleGrantedAuthority("ROLE_"+role)).toList();
       SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(actor,null,authorities));
      } catch(IdentityService.Denied e) {r.sendError(401);return;}
      catch(DbPoolOverloadedException e){r.setStatus(503);r.setHeader("Retry-After","1");r.setHeader("Cache-Control","no-store");r.setContentType("application/json");r.getWriter().write("{\"code\":\"DB_POOL_OVERLOADED\",\"reason\":\"DB_POOL_OVERLOADED\"}");return;}
     }
     var auth=SecurityContextHolder.getContext().getAuthentication();
     var actor=auth!=null&&auth.getPrincipal() instanceof IdentityService.Actor a?a:null;
     long began=System.nanoTime();boolean finished=false;
     try(var observation=actor==null?null:service.observation().resume(actor.tenantId(),requestTrace,java.util.UUID.randomUUID(),null);
         var scope=critical && actor!=null ? com.medslot.infrastructure.overload.CriticalConnectionScope.open() : null){
       try{chain.doFilter(q,r);finished=true;}
       finally {if(actor!=null)com.medslot.infrastructure.observation.Observation.emit(com.medslot.infrastructure.observation.Observation.Operation.HTTP,com.medslot.infrastructure.observation.Observation.Stage.FINISH,
          !finished?com.medslot.infrastructure.observation.Observation.Outcome.UNKNOWN:r.getStatus()>=500?com.medslot.infrastructure.observation.Observation.Outcome.FAILED:r.getStatus()>=400?com.medslot.infrastructure.observation.Observation.Outcome.REJECTED:com.medslot.infrastructure.observation.Observation.Outcome.OK,
          r.getStatus()>=400?com.medslot.infrastructure.observation.Observation.Reason.BUSINESS:com.medslot.infrastructure.observation.Observation.Reason.NONE,began,null);}
     }
     catch(DbPoolOverloadedException e){r.setStatus(503);r.setHeader("Retry-After","1");r.setHeader("Cache-Control","no-store");r.setContentType("application/json");r.getWriter().write("{\"code\":\"DB_POOL_OVERLOADED\",\"reason\":\"DB_POOL_OVERLOADED\"}");}
    }
   },AnonymousAuthenticationFilter.class).build();
 }
}

