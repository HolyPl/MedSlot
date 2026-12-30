package com.medslot.server.overload;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.availability.OrderCandidateFacade.PatientConstraintInput;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.*;
import com.medslot.infrastructure.booking.InternalAppointmentConfirmService.ConfirmCommand;
import com.medslot.infrastructure.booking.SchedulePlanService;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.infrastructure.notification.*;
import com.medslot.infrastructure.booking.AppointmentChangeService;
import com.medslot.infrastructure.booking.AppointmentChangeService.*;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;


@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
 "medslot.overload.user.capacity=1000","medslot.overload.user.rate=1000","medslot.overload.tenant.capacity=2000","medslot.overload.tenant.rate=2000",
 "medslot.db.max-connections=4","medslot.db.acquire-timeout-ms=250","medslot.db.reserved-connections=1",
 "medslot.notice.worker.enabled=false","medslot.waitlist.worker.enabled=false","medslot.incident.mq-enabled=false",
 "medslot.incident.worker-poll-ms=600000","medslot.booking.expiry-sweep-ms=600000","medslot.booking.expiry-sweep-initial-ms=600000","medslot.fulfillment.delay-scan-interval-ms=600000"})
@ActiveProfiles({"identity","dev-openapi"})
@org.junit.jupiter.api.extension.ExtendWith(com.medslot.server.TestSweeperLifecycleExtension.class)
class OverloadGuard01E2EIT {
 private static final String SCHEMA="overload01_"+UUID.randomUUID().toString().replace("-","").substring(0,8);
 private static final String PASS="StrongPass1001!";
 private static final ZoneId SHANGHAI=ZoneId.of("Asia/Shanghai");
 @Autowired IdentityService identity;
 @Autowired TestRestTemplate http;
 @Autowired com.medslot.server.identity.IdentityConfiguration.BoundedDataSourceHolder holder;
 @Autowired org.springframework.context.ApplicationContext context;
 @LocalServerPort int port;
 private JdbcTemplate db;
 @DynamicPropertySource static void props(DynamicPropertyRegistry r){r.add("medslot.db.schema",()->SCHEMA);}
 @BeforeEach void before(){identity.observation().close();db=new JdbcTemplate(identity.dataSource());for(String name:List.of("bookingProgressMaintenance","incidentBackgroundWorker","holdExpirySweeper","delayImpactBackgroundScanner"))if(context.containsBean(name))context.getBean(name,org.springframework.context.SmartLifecycle.class).stop();}
 @AfterAll static void clean(){new JdbcTemplate(DatabaseMigrations.environmentDataSource()).execute("DROP SCHEMA IF EXISTS "+SCHEMA+" CASCADE");}
    private record Env(
        UUID tid, String tk, Actor admin, Actor patA, String patATok, UUID patAId,
        Actor patB, String patBTok, UUID patBId, UUID exA, UUID exB, UUID order1,
        UUID deptId, UUID rm1Id, UUID stM1, UUID stR1, UUID eq1Id, UUID consId
    ) {}

    private Env setupEnv(String tag, LocalTime shiftStart, LocalTime shiftEnd) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "p6b-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "P6B " + tag, "admin", PASS).id();
        Actor admin = identity.authenticate(identity.login(tk, "admin", PASS).token());
        UUID dept = identity.createDepartment(admin, tid, "rad", "放射科").id();
        UUID stM1 = identity.createStaff(admin, tid, dept, "st1", "王技师").id();
        UUID stR1 = identity.createStaffResource(admin, tid, dept, stM1, StaffResourceKind.TECHNICIAN).id();
        var eq1 = identity.createEquipment(admin, tid, dept, "ct1", "甲设备", "ct");
        long eq1V = identity.replaceEquipmentCapabilities(admin, tid, dept, eq1.id(), eq1.version(), List.of("ct")).version();
        var rm1 = identity.createRoom(admin, tid, dept, "rm1", "检查室1");
        long rm1V = identity.replaceRoomEquipment(admin, tid, dept, rm1.id(), rm1.version(), List.of(eq1.id())).version();
        UUID consId = UUID.randomUUID();
        identity.createConsumable(admin, tid, consId, dept, "dye", "造影剂", "ml", 500);

        for (int off = 0; off <= 4; off++) {
            LocalDate d = today.plusDays(off);
            Instant ds = ZonedDateTime.of(d, shiftStart, SHANGHAI).toInstant();
            Instant de = ZonedDateTime.of(d, shiftEnd, SHANGHAI).toInstant();
            eq1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq1.id(), d, eq1V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            rm1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm1.id(), d, rm1V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR1, d, sv1, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of());
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq1.id(), d, "Asia/Shanghai", 200, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rm1.id(), d, "Asia/Shanghai", 200, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stR1, d, "Asia/Shanghai", 200, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.CONSUMABLE, consId, d, "Asia/Shanghai", 200, 0, 0);
        }

        ExamItem exA = identity.createExamItem(admin, tid, "exa", "胸部CT", "imaging", "");
        ExamItem exB = identity.createExamItem(admin, tid, "exb", "腹部CT", "imaging", "");
        identity.replaceRoomExamItems(admin, tid, dept, rm1.id(), rm1V, List.of(exA.id(), exB.id()));
        long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
        identity.replaceStaffQualifications(admin, tid, dept, stM1, sv1, List.of(exA.id(), exB.id()), List.of(eq1.id()));

        for (ExamItem ex : List.of(exA, exB)) {
            long v = identity.editExamItemDuration(admin, tid, ex.id(), 600, ex.version()).version();
            v = identity.replaceExamResourceRequirements(admin, tid, ex.id(), v, 1, List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
            v = identity.replaceExamConsumables(admin, tid, ex.id(), v, List.of(new ConsumableNeed(consId, 1))).version();
            v = identity.replaceExamOccupationOffsets(admin, tid, ex.id(), v, List.of(
                new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.STAFF, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.ROOM, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0, 0))).version();
            v = identity.replaceResourcePolicy(admin, tid, ex.id(), v, List.of(
                new ResourceCombination(UUID.randomUUID(), List.of(eq1.id()), List.of(stR1), List.of(rm1.id()))), List.of()).version();
            v = identity.replaceBookingPolicy(admin, tid, ex.id(), v,
                new BookingRules("Asia/Shanghai", today.minusDays(1), today.plusDays(30), 0, 86400 * 3650,
                    true, 0, true, 0, true, true, 120, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
            if (ex.id().equals(exB.id())) {
                v = identity.replaceExamDependencies(admin, tid, ex.id(), v, List.of(new ExamPrerequisite(exA.id(), 300))).version();
            }
            identity.publishExamRule(admin, tid, ex.id(), v, "pub " + ex.code());
        }

        UUID patAId = identity.createPatient(admin, tid, "pa", "患者甲").id();
        identity.createPatientAccount(admin, tid, patAId, "pa", PASS);
        String patATok = identity.login(tk, "pa", PASS).token();
        Actor patA = identity.authenticate(patATok);

        UUID patBId = identity.createPatient(admin, tid, "pb", "患者乙").id();
        identity.createPatientAccount(admin, tid, patBId, "pb", PASS);
        String patBTok = identity.login(tk, "pb", PASS).token();
        Actor patB = identity.authenticate(patBTok);

        UUID ord1 = createTwoItemOrder(admin, tid, patAId, exA.id(), exB.id());
        return new Env(tid, tk, admin, patA, patATok, patAId, patB, patBTok, patBId, exA.id(), exB.id(), ord1,
            dept, rm1.id(), stM1, stR1, eq1.id(), consId);
    }

    private UUID createTwoItemOrder(Actor admin, UUID tid, UUID patId, UUID exA, UUID exB) {
        UUID ord = UUID.randomUUID(), i1 = UUID.randomUUID(), i2 = UUID.randomUUID();
        identity.createExamOrder(admin, tid, ord, patId, List.of(
            new OrderItemInput(i1, exA, List.of()),
            new OrderItemInput(i2, exB, List.of(i1))));
        return ord;
    }



 private record Held(UUID hold,String digest) {}
 private Held hold(Env e,Actor patient,UUID order,int day) {
  var svc=new SchedulePlanService(identity.dataSource(),identity,null);
  Instant start=LocalDate.now(SHANGHAI).plusDays(day).atTime(8,0).atZone(SHANGHAI).toInstant();
  var plan=svc.generatePlans(patient,e.tid(),order,1,start,start.plusSeconds(36000),new PatientConstraintInput(Map.of(),Map.of(),Map.of(),Map.of(),Map.of(),Map.of(),null,false,true,SHANGHAI,5,List.of()),RoutingMode.FORCE_JAVA).plans().getFirst();
  var h=svc.holdService().createHold(patient,e.tid(),new HoldCommand(plan.planId(),plan.planDigest(),UUID.randomUUID()));return new Held(h.holdId(),plan.planDigest());
 }
 private ResponseEntity<JsonNode> post(String path,String token,UUID key,Object body) {
  var h=new HttpHeaders();h.setBearerAuth(token);h.setContentType(MediaType.APPLICATION_JSON);if(key!=null)h.set("Idempotency-Key",key.toString());
  return http.exchange(path,HttpMethod.POST,new HttpEntity<>(body,h),JsonNode.class);
 }
 private SchedulePlanService plans(){return new SchedulePlanService(identity.dataSource(),identity,null);}
 private SchedulePlanService.GeneratePlansResult candidates(Env e,UUID order){
  Instant start=LocalDate.now(SHANGHAI).plusDays(1).atTime(8,0).atZone(SHANGHAI).toInstant();
  return plans().generatePlans(e.patA(),e.tid(),order,1,start,start.plusSeconds(36000),new PatientConstraintInput(Map.of(),Map.of(),Map.of(),Map.of(),Map.of(),Map.of(),null,false,true,SHANGHAI,5,List.of()),RoutingMode.FORCE_JAVA);
 }
 @Test void cooldownUsesNaturalExpiryAndReplayHasNoNewEffects()throws Exception{
  var e=setupEnv("cool",LocalTime.of(8,0),LocalTime.of(18,0));var svc=plans();HoldCommand original=null;UUID originalHold=null;
  for(int n=0;n<3;n++){
   var p=candidates(e,e.order1()).plans().getFirst();var cmd=new HoldCommand(p.planId(),p.planDigest(),UUID.randomUUID());
   var h=svc.holdService().createHold(e.patA(),e.tid(),cmd);if(n==0){original=cmd;originalHold=h.holdId();}
   // Isolated historical time fixture, not a mocked authority result: retain all real resources, then run real expiry release.
   db.update("UPDATE booking_hold SET created_at=clock_timestamp()-interval '180 seconds',expires_at=clock_timestamp()-interval '60 seconds' WHERE tenant_id=? AND id=?",e.tid(),h.holdId());
   if(n<2)assertTrue(svc.sweepDueHolds(16)>=1);
  }
  assertEquals(2,db.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?",Long.class,e.tid(),e.consId()));
  assertTrue(db.queryForObject("SELECT count(*) FROM resource_allocation WHERE tenant_id=? AND active",Integer.class,e.tid())>0);
  UUID targetOrder=createTwoItemOrder(e.admin(),e.tid(),e.patAId(),e.exA(),e.exB());
  var p=candidates(e,targetOrder).plans().getFirst();int events=db.queryForObject("SELECT count(*) FROM outbox_event WHERE tenant_id=?::text AND envelope->>'eventType'='HoldCreated'",Integer.class,e.tid());
  var unswept=assertThrows(HoldException.class,()->svc.holdService().createHold(e.patA(),e.tid(),new HoldCommand(p.planId(),p.planDigest(),UUID.randomUUID())));assertEquals(ErrorCode.HOLD_COOLDOWN,unswept.code());
  assertEquals(1,db.queryForObject("SELECT count(*) FROM booking_hold WHERE tenant_id=? AND state='HELD'",Integer.class,e.tid()));assertEquals(2L,db.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?",Long.class,e.tid(),e.consId()));
  var deny=post("/api/tenants/"+e.tid()+"/holds",e.patATok(),UUID.randomUUID(),Map.of("planId",p.planId(),"planDigest",p.planDigest()));
  assertEquals(429,deny.getStatusCode().value(),String.valueOf(deny.getBody()));assertEquals("HOLD_COOLDOWN",deny.getBody().path("code").asText());assertTrue(deny.getBody().hasNonNull("retryAt"));assertNotNull(deny.getHeaders().getFirst("Retry-After"));
  var racers=Executors.newFixedThreadPool(2);try{var one=racers.submit(()->post("/api/tenants/"+e.tid()+"/holds",e.patATok(),UUID.randomUUID(),Map.of("planId",p.planId(),"planDigest",p.planDigest())));var two=racers.submit(()->post("/api/tenants/"+e.tid()+"/holds",e.patATok(),UUID.randomUUID(),Map.of("planId",p.planId(),"planDigest",p.planDigest())));assertEquals(429,one.get(10,TimeUnit.SECONDS).getStatusCode().value());assertEquals(429,two.get(10,TimeUnit.SECONDS).getStatusCode().value());}finally{racers.shutdownNow();}
  assertEquals(3,db.queryForObject("SELECT count(*) FROM booking_hold WHERE tenant_id=?",Integer.class,e.tid()));assertEquals(events,db.queryForObject("SELECT count(*) FROM outbox_event WHERE tenant_id=?::text AND envelope->>'eventType'='HoldCreated'",Integer.class,e.tid()));
  assertEquals("VERIFIED",db.queryForObject("SELECT state FROM schedule_plan WHERE tenant_id=? AND id=?",String.class,e.tid(),p.planId()));
  assertEquals(originalHold,svc.holdService().createHold(e.patA(),e.tid(),original).holdId());
  assertEquals(3,db.queryForObject("SELECT count(*) FROM operation_receipt WHERE tenant_id=? AND operation_type='CREATE_HOLD'",Integer.class,e.tid()));
  System.out.println("D1001_COOLDOWN_QUERY_PLAN="+db.queryForList("EXPLAIN (ANALYZE,BUFFERS) SELECT h.expires_at FROM booking_hold h JOIN schedule_plan p ON p.tenant_id=h.tenant_id AND p.id=h.plan_id AND p.patient_id=h.patient_id WHERE h.tenant_id=? AND h.patient_id=? AND p.purpose IN ('BOOKING','AGENT') AND h.state IN ('EXPIRED','HELD') AND h.expires_at>clock_timestamp()-interval '900 seconds' AND h.expires_at<=clock_timestamp() ORDER BY h.expires_at DESC,h.id DESC LIMIT 3",e.tid(),e.patAId()));
  assertEquals(0,svc.sweepDueHolds(16)); // HTTP preflight already performed the legitimate old expiry release
  db.update("UPDATE booking_hold SET created_at=clock_timestamp()-interval '1200 seconds',expires_at=clock_timestamp()-interval '901 seconds' WHERE tenant_id=?",e.tid());
  var retryPlan=candidates(e,targetOrder).plans().getFirst();
  var fresh=svc.holdService().createHold(e.patA(),e.tid(),new HoldCommand(retryPlan.planId(),retryPlan.planDigest(),UUID.randomUUID()));assertNotNull(fresh.holdId());
  assertEquals(2,db.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?",Long.class,e.tid(),e.consId()));
  System.out.println("D1001_COOLDOWN holds=3 unswept=1 concurrentDenied=2 replay=unique deniedEffects=0 recovery=HELD");
 }
 @Test void computeBusyIs503AndProgressFailsThenRecovers()throws Exception{
  var e=setupEnv("compute",LocalTime.of(8,0),LocalTime.of(18,0));var release=new CountDownLatch(1);var ready=new CountDownLatch(2);var pool=Executors.newFixedThreadPool(2);var futures=new ArrayList<Future<?>>();
  try{
   for(int i=0;i<2;i++)futures.add(pool.submit(()->{try(var p=com.medslot.infrastructure.overload.ComputeAdmission.SHARED.acquire(e.tid())){ready.countDown();assertTrue(release.await(20,TimeUnit.SECONDS));}catch(InterruptedException x){Thread.currentThread().interrupt();throw new RuntimeException(x);}}));
   assertTrue(ready.await(10,TimeUnit.SECONDS));UUID stream=UUID.randomUUID();Instant start=LocalDate.now(SHANGHAI).plusDays(1).atTime(8,0).atZone(SHANGHAI).toInstant();var headers=new HttpHeaders();headers.setBearerAuth(e.patATok());headers.set("X-Progress-Id",stream.toString());
   var res=http.exchange("/api/tenants/"+e.tid()+"/exam-orders/"+e.order1()+"/plans",HttpMethod.POST,new HttpEntity<>(Map.of("expectedRevision",1,"windowStart",start.toString(),"windowEnd",start.plusSeconds(36000).toString(),"topK",1),headers),JsonNode.class);
   assertEquals(503,res.getStatusCode().value(),String.valueOf(res.getBody()));assertEquals("COMPUTE_BUSY",res.getBody().path("code").asText());assertEquals("FAILED",db.queryForObject("SELECT state FROM solve_progress WHERE tenant_id=? AND stream_id=?",String.class,e.tid(),stream));
  }finally{release.countDown();for(var f:futures)f.get(10,TimeUnit.SECONDS);pool.shutdownNow();}
  assertEquals(0,com.medslot.infrastructure.overload.ComputeAdmission.SHARED.inUse());assertFalse(candidates(e,e.order1()).plans().isEmpty());
 }
 @Test void realHttpAdmissionRespectsOwnershipAndNeverBlocksExistingConfirmation() throws Exception {
  var e=setupEnv("quota",LocalTime.of(8,0),LocalTime.of(18,0));var original=identity.admission();
  try(var quota=new com.medslot.infrastructure.overload.HighCostAdmission(null,"test:f19:http",4,2,8,2,4096)){
   identity.configureAdmission(quota);Instant ws=LocalDate.now(SHANGHAI).plusDays(1).atTime(8,0).atZone(SHANGHAI).toInstant();String path="/api/tenants/"+e.tid()+"/exam-orders/"+e.order1()+"/plans";
   var body=Map.of("expectedRevision",1,"windowStart",ws.toString(),"windowEnd",ws.plusSeconds(36000).toString(),"topK",1);
   var first=post(path,e.patATok(),null,body);assertEquals(200,first.getStatusCode().value(),String.valueOf(first.getBody()));var p=first.getBody().path("plans").get(0);
   int count=db.queryForObject("SELECT count(*) FROM schedule_plan WHERE tenant_id=?",Integer.class,e.tid());
   var second=post(path,e.patATok(),null,body);assertEquals(429,second.getStatusCode().value(),String.valueOf(second.getBody()));assertEquals("RATE_LIMITED",second.getBody().path("code").asText());assertNotNull(second.getHeaders().getFirst("Retry-After"));assertEquals(count,db.queryForObject("SELECT count(*) FROM schedule_plan WHERE tenant_id=?",Integer.class,e.tid()));
   long allowed=quota.allowed.sum(),rejected=quota.rejected.sum();var foreign=post(path,e.patBTok(),null,body);assertTrue(Set.of(403,404).contains(foreign.getStatusCode().value()));assertEquals(allowed,quota.allowed.sum());assertEquals(rejected,quota.rejected.sum());
   var held=post("/api/tenants/"+e.tid()+"/holds",e.patATok(),UUID.randomUUID(),Map.of("planId",p.path("planId").asText(),"planDigest",p.path("planDigest").asText()));assertEquals(201,held.getStatusCode().value(),String.valueOf(held.getBody()));
   var confirmed=post("/api/tenants/"+e.tid()+"/holds/"+held.getBody().path("holdId").asText()+"/confirm",e.patATok(),UUID.randomUUID(),Map.of("expectedHoldVersion",1,"planDigest",p.path("planDigest").asText()));assertEquals(201,confirmed.getStatusCode().value(),String.valueOf(confirmed.getBody()));
   assertEquals(1,db.queryForObject("SELECT count(*) FROM appointment WHERE tenant_id=?",Integer.class,e.tid()));assertEquals(allowed,quota.allowed.sum());
   System.out.println("D1001_HTTP quota=429 unauthorized=notCharged confirm=COMMITTED");
  }finally{identity.configureAdmission(original);}
 }
 @Test void isolatedPostgresConnectionFailureCannotCreateHoldOrReceipt() {
  var e=setupEnv("pgfail",LocalTime.of(8,0),LocalTime.of(18,0));var p=candidates(e,e.order1()).plans().getFirst();
  var unavailable=new org.postgresql.ds.PGSimpleDataSource();unavailable.setServerNames(new String[]{"127.0.0.1"});unavailable.setPortNumbers(new int[]{1});unavailable.setConnectTimeout(1);
  var testHolder=new com.medslot.server.identity.IdentityConfiguration.BoundedDataSourceHolder();var ds=com.medslot.server.identity.IdentityConfiguration.boundedDataSource(unavailable,4,100,1,testHolder);
  var failedIdentity=new IdentityService(ds);var failed=new com.medslot.infrastructure.booking.InternalBookingHoldService(ds,failedIdentity,(tenant,id)->plans().loadPersistedPlan(tenant,id),HoldPolicy.testBaselineDefault());
  assertThrows(org.springframework.transaction.CannotCreateTransactionException.class,()->failed.createHold(e.patA(),e.tid(),new HoldCommand(p.planId(),p.planDigest(),UUID.randomUUID())));
  assertEquals(4,testHolder.availablePermits());assertEquals(3,testHolder.ordinaryAvailablePermits());assertEquals(0,db.queryForObject("SELECT count(*) FROM booking_hold WHERE tenant_id=?",Integer.class,e.tid()));assertEquals(0,db.queryForObject("SELECT count(*) FROM operation_receipt WHERE tenant_id=?",Integer.class,e.tid()));assertEquals(0L,db.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?",Long.class,e.tid(),e.consId()));
 }
 @Test void controlledOrdinaryConnectionSaturationAndRealHoldConfirmation()throws Exception {
  var e=setupEnv("pool",LocalTime.of(8,0),LocalTime.of(18,0));var normal=hold(e,e.patA(),e.order1(),1);
  long start=System.nanoTime();var ok=post("/api/tenants/"+e.tid()+"/holds/"+normal.hold()+"/confirm",e.patATok(),UUID.randomUUID(),Map.of("expectedHoldVersion",1,"planDigest",normal.digest()));
  long normalMs=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);assertEquals(201,ok.getStatusCode().value(),String.valueOf(ok.getBody()));
  UUID order=createTwoItemOrder(e.admin(),e.tid(),e.patBId(),e.exA(),e.exB());var pending=hold(e,e.patB(),order,2);UUID key=UUID.randomUUID();
  UUID normalAppointment=UUID.fromString(ok.getBody().path("appointmentId").asText());
  var cancelPlan=post("/api/tenants/"+e.tid()+"/appointments/"+normalAppointment+"/change-plans",e.patATok(),null,Map.of("action","CANCEL","expectedVersion",1,"reason","pool protection test"));assertEquals(200,cancelPlan.getStatusCode().value());
  var cp=cancelPlan.getBody().path("plans").get(0);
  long safetyVersion=db.queryForObject("SELECT version FROM equipment WHERE tenant_id=? AND id=?",Long.class,e.tid(),e.eq1Id());
  long staffVersion=db.queryForObject("SELECT version FROM staff_member WHERE tenant_id=? AND id=?",Long.class,e.tid(),e.stM1());
  String adminToken=identity.login(e.tk(),"admin",PASS).token();
  int ordinary=holder.maxConnections();
  try {ordinary=(int)holder.getClass().getMethod("ordinaryAvailablePermits").invoke(holder);}catch(NoSuchMethodException legacy){}
  boolean protectedMode=ordinary<holder.maxConnections();var borrowed=new ArrayList<java.sql.Connection>();int status;long busyMs;
  try {
   for(int n=0;n<ordinary;n++){var c=identity.dataSource().getConnection();try(var st=c.createStatement()){st.executeQuery("SELECT 1").close();}borrowed.add(c);}
   start=System.nanoTime();var busy=post("/api/tenants/"+e.tid()+"/holds/"+pending.hold()+"/confirm",e.patBTok(),key,Map.of("expectedHoldVersion",1,"planDigest",pending.digest()));
   busyMs=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);status=busy.getStatusCode().value();
   if(protectedMode)assertEquals(201,status);else assertTrue(status>=500&&status<600);
   if(protectedMode){
    var cancelled=post("/api/tenants/"+e.tid()+"/appointments/"+normalAppointment+"/cancel",e.patATok(),UUID.randomUUID(),Map.of("planId",cp.path("planId").asText(),"planDigest",cp.path("planDigest").asText(),"expectedVersion",1));assertEquals(200,cancelled.getStatusCode().value(),String.valueOf(cancelled.getBody()));
    var h=new HttpHeaders();h.setBearerAuth(adminToken);
    var disabled=http.exchange("/api/tenants/"+e.tid()+"/resources/EQUIPMENT/"+e.eq1Id()+"/operating-status",HttpMethod.PUT,new HttpEntity<>(Map.of("status","UNAVAILABLE","expectedVersion",safetyVersion),h),JsonNode.class);assertEquals(200,disabled.getStatusCode().value(),String.valueOf(disabled.getBody()));
    var staffDisabled=http.exchange("/api/tenants/"+e.tid()+"/departments/"+e.deptId()+"/staff/"+e.stM1()+"/status",HttpMethod.PATCH,new HttpEntity<>(Map.of("active",false,"expectedVersion",staffVersion),h),JsonNode.class);assertEquals(200,staffDisabled.getStatusCode().value(),String.valueOf(staffDisabled.getBody()));
    var bad=post("/api/tenants/"+e.tid()+"/holds/"+pending.hold()+"/confirm","invalid-token",UUID.randomUUID(),Map.of());assertEquals(401,bad.getStatusCode().value());
    var exhausted=http.getForEntity("/api/tenants/"+e.tid()+"/appointments",String.class);assertEquals(401,exhausted.getStatusCode().value());
    h.setBearerAuth(e.patBTok());var ordinaryBusy=http.exchange("/api/tenants/"+e.tid()+"/appointments",HttpMethod.GET,new HttpEntity<>(h),JsonNode.class);assertEquals(503,ordinaryBusy.getStatusCode().value());assertEquals("DB_POOL_OVERLOADED",ordinaryBusy.getBody().path("code").asText());
   }

  } finally {for(var c:borrowed){c.close();c.close();}}
  assertEquals(holder.maxConnections(),holder.availablePermits());
  var finalResponse=post("/api/tenants/"+e.tid()+"/holds/"+pending.hold()+"/confirm",e.patBTok(),key,Map.of("expectedHoldVersion",1,"planDigest",pending.digest()));assertEquals(protectedMode?200:201,finalResponse.getStatusCode().value(),String.valueOf(finalResponse.getBody()));
  if(protectedMode){assertEquals("CANCELLED",db.queryForObject("SELECT status FROM appointment WHERE tenant_id=? AND id=?",String.class,e.tid(),normalAppointment));assertEquals("UNAVAILABLE",db.queryForObject("SELECT operating_status FROM equipment WHERE tenant_id=? AND id=?",String.class,e.tid(),e.eq1Id()));}
  assertEquals(1,db.queryForObject("SELECT count(*) FROM appointment WHERE tenant_id=? AND hold_id=?",Integer.class,e.tid(),pending.hold()));
  assertEquals(1,db.queryForObject("SELECT count(*) FROM operation_receipt WHERE tenant_id=? AND operation_type='CONFIRM' AND idempotency_key=?",Integer.class,e.tid(),key));
  System.out.printf("D1001_POOL_SAMPLE mode=%s N=%d ordinaryHeld=%d normalMs=%d saturatedMs=%d status=%d final=CONFIRMED receipts=1 permits=%d%n",protectedMode?"PROTECTED":"BASELINE",holder.maxConnections(),ordinary,normalMs,busyMs,status,holder.availablePermits());
 }
}

