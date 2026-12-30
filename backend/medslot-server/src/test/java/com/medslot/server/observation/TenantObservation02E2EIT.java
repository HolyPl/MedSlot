package com.medslot.server.observation;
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
 "medslot.db.max-connections=4","medslot.db.reserved-connections=1","medslot.db.acquire-timeout-ms=200",
 "medslot.observation.writer.enabled=false","medslot.notice.worker.enabled=false","medslot.waitlist.worker.enabled=false","medslot.incident.mq-enabled=false",
 "medslot.incident.worker-poll-ms=600000","medslot.booking.expiry-sweep-ms=600000","medslot.booking.expiry-sweep-initial-ms=600000","medslot.fulfillment.delay-scan-interval-ms=600000",
 "medslot.overload.user.capacity=1000","medslot.overload.user.rate=1000","medslot.overload.tenant.capacity=2000","medslot.overload.tenant.rate=2000"})
@ActiveProfiles({"identity","dev-openapi"})
@org.junit.jupiter.api.extension.ExtendWith(com.medslot.server.TestSweeperLifecycleExtension.class)
class TenantObservation02E2EIT {
 private static final String SCHEMA="observe02_"+UUID.randomUUID().toString().replace("-","").substring(0,8);
 private static final String PASS="StrongPass1002!";
 private static final ZoneId SHANGHAI=ZoneId.of("Asia/Shanghai");
 @Autowired IdentityService identity;@Autowired TestRestTemplate http;
 @Autowired com.medslot.infrastructure.observation.TenantOperationsService operations;
 @LocalServerPort int port;private JdbcTemplate db;
 @DynamicPropertySource static void props(DynamicPropertyRegistry r){r.add("medslot.db.schema",()->SCHEMA);}
 @BeforeEach void before(){db=new JdbcTemplate(identity.dataSource());}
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





 private ResponseEntity<JsonNode> request(HttpMethod method,String path,String token,UUID key,Object body){var h=new HttpHeaders();if(token!=null)h.setBearerAuth(token);h.setContentType(MediaType.APPLICATION_JSON);if(key!=null)h.set("Idempotency-Key",key.toString());h.set("X-Trace-Id","00000000-0000-0000-0000-000000000001");return http.exchange(path,method,new HttpEntity<>(body,h),JsonNode.class);}
 private String api(Env e){return "/api/tenants/"+e.tid();}
 private JsonNode candidate(Env e,Actor patient,String token,UUID order){Instant start=LocalDate.now(SHANGHAI).plusDays(1).atTime(8,0).atZone(SHANGHAI).toInstant();var r=request(HttpMethod.POST,api(e)+"/exam-orders/"+order+"/plans",token,null,Map.of("expectedRevision",1,"windowStart",start.toString(),"windowEnd",start.plusSeconds(36000).toString(),"topK",1));assertEquals(200,r.getStatusCode().value(),String.valueOf(r.getBody()));return r.getBody().path("plans").get(0);}
 private void flush(){for(int n=0;n<32&&identity.observation().queued()>0;n++)identity.observation().flush();}
 private static com.rabbitmq.client.ConnectionFactory mq(){var f=new com.rabbitmq.client.ConnectionFactory();f.setHost("127.0.0.1");f.setPort(45672);f.setUsername("medslot");try{f.setPassword(java.nio.file.Files.readString(java.nio.file.Path.of("../../deploy/.secrets/mq_password")).trim());}catch(Exception unavailable){throw new IllegalStateException("local MQ credential unavailable");}return f;}
 @Test void realBookingMqTraceReplayConflictAndAdminIsolation()throws Exception{
  var e=setupEnv("trace",LocalTime.of(8,0),LocalTime.of(18,0));String admin=identity.login(e.tk(),"admin",PASS).token();UUID otherOrder=createTwoItemOrder(e.admin(),e.tid(),e.patBId(),e.exA(),e.exB());
  var pa=candidate(e,e.patA(),e.patATok(),e.order1());var pb=candidate(e,e.patB(),e.patBTok(),otherOrder);
  var hold=request(HttpMethod.POST,api(e)+"/holds",e.patATok(),UUID.randomUUID(),Map.of("planId",pa.path("planId").asText(),"planDigest",pa.path("planDigest").asText()));assertEquals(201,hold.getStatusCode().value(),String.valueOf(hold.getBody()));
  UUID key=UUID.randomUUID();String confirm=api(e)+"/holds/"+hold.getBody().path("holdId").asText()+"/confirm";var body=Map.of("expectedHoldVersion",1,"planDigest",pa.path("planDigest").asText());
  var booked=request(HttpMethod.POST,confirm,e.patATok(),key,body);assertEquals(201,booked.getStatusCode().value(),String.valueOf(booked.getBody()));UUID trace=UUID.fromString(booked.getHeaders().getFirst("X-Trace-Id"));assertNotEquals("00000000-0000-0000-0000-000000000001",trace.toString());
  var replay=request(HttpMethod.POST,confirm,e.patATok(),key,body);assertEquals(200,replay.getStatusCode().value());UUID replayTrace=UUID.fromString(replay.getHeaders().getFirst("X-Trace-Id"));assertNotEquals(trace,replayTrace);
  var conflict=request(HttpMethod.POST,api(e)+"/holds",e.patBTok(),UUID.randomUUID(),Map.of("planId",pb.path("planId").asText(),"planDigest",pb.path("planDigest").asText()));assertEquals(409,conflict.getStatusCode().value(),String.valueOf(conflict.getBody()));UUID conflictTrace=UUID.fromString(conflict.getHeaders().getFirst("X-Trace-Id"));
  assertEquals(1,db.queryForObject("SELECT count(*) FROM appointment WHERE tenant_id=?",Integer.class,e.tid()));assertEquals(1,db.queryForObject("SELECT count(*) FROM operation_receipt WHERE tenant_id=? AND operation_type='CONFIRM'",Integer.class,e.tid()));assertEquals(2L,db.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?",Long.class,e.tid(),e.consId()));
  String queue="ms.observe."+UUID.randomUUID();var pipeline=new com.medslot.infrastructure.notification.NotificationMqPipeline(identity.dataSource(),mq(),queue);var notices=new com.medslot.infrastructure.notification.PatientNotificationService(identity.dataSource(),identity);
  try(var connection=mq().newConnection("observation-test-only");var channel=connection.createChannel()){
   pipeline.declare(channel);assertTrue(pipeline.publish(32)>0);assertEquals(1,pipeline.consume(channel,(tenant,event)->notices.wake("trace-notice",tenant,event),true));
   while(pipeline.consume(channel,(tenant,event)->notices.wake("trace-notice",tenant,event),false)>0){}
   String original=db.queryForObject("SELECT envelope::text FROM outbox_event WHERE tenant_id=? AND envelope->>'eventType'='AppointmentConfirmed' AND envelope->>'aggregateId'=?",String.class,e.tid().toString(),booked.getBody().path("appointmentId").asText());
   channel.basicPublish(queue+".exchange","notice",new com.rabbitmq.client.AMQP.BasicProperties.Builder().deliveryMode(2).build(),original.getBytes(java.nio.charset.StandardCharsets.UTF_8));
   while(pipeline.consume(channel,(tenant,event)->notices.wake("trace-duplicate",tenant,event),false)>0){}
   channel.queueDelete(queue);channel.exchangeDelete(queue+".exchange");
  }
  flush();assertEquals(1,db.queryForObject("SELECT count(*) FROM patient_notification WHERE tenant_id=?",Integer.class,e.tid()));
  var ops=new HashSet<>(db.queryForList("SELECT DISTINCT operation FROM operation_observation WHERE tenant_id=? AND trace_id=?",String.class,e.tid(),trace));assertTrue(ops.containsAll(Set.of("HTTP","BOOKING","OUTBOX","MQ","INBOX","NOTICE")),ops.toString());
  assertEquals(1,db.queryForObject("SELECT count(*) FROM operation_observation WHERE tenant_id=? AND trace_id=? AND operation='HTTP' AND stage='FINISH'",Integer.class,e.tid(),trace));
  assertTrue(db.queryForObject("SELECT count(*) FROM operation_observation WHERE tenant_id=? AND trace_id=? AND operation='INBOX' AND outcome='DEDUPLICATED'",Integer.class,e.tid(),trace)>0);
  assertEquals(0,db.queryForObject("SELECT count(*) FROM operation_observation c WHERE c.tenant_id=? AND c.trace_id=? AND c.cause_id IS NOT NULL AND NOT EXISTS(SELECT 1 FROM operation_observation p WHERE p.tenant_id=c.tenant_id AND p.trace_id=c.trace_id AND p.span_id=c.cause_id)",Integer.class,e.tid(),trace));
  assertEquals(1,db.queryForObject("SELECT count(*) FROM operation_observation WHERE tenant_id=? AND trace_id=? AND operation='BOOKING' AND outcome='REPLAY'",Integer.class,e.tid(),replayTrace));assertEquals(0,db.queryForObject("SELECT count(*) FROM operation_observation WHERE tenant_id=? AND trace_id=? AND outcome='COMMITTED'",Integer.class,e.tid(),replayTrace));
  assertEquals("REJECTED",db.queryForObject("SELECT outcome FROM operation_observation WHERE tenant_id=? AND trace_id=? AND operation='HTTP'",String.class,e.tid(),conflictTrace));
  String eventPath=api(e)+"/operations/events?traceId="+trace;assertEquals(401,request(HttpMethod.GET,eventPath,null,null,null).getStatusCode().value());assertEquals(403,request(HttpMethod.GET,eventPath,e.patATok(),null,null).getStatusCode().value());
  var page=request(HttpMethod.GET,eventPath,admin,null,null);assertEquals(200,page.getStatusCode().value(),String.valueOf(page.getBody()));String safe=page.getBody().toString();assertFalse(safe.contains(e.patAId().toString()));assertFalse(safe.contains(PASS));assertFalse(safe.contains("Bearer"));assertFalse(safe.contains("envelope"));assertEquals("no-store",page.getHeaders().getCacheControl());
  var foreign=setupEnv("foreign",LocalTime.of(8,0),LocalTime.of(18,0));String foreignAdmin=identity.login(foreign.tk(),"admin",PASS).token();assertEquals(403,request(HttpMethod.GET,eventPath,foreignAdmin,null,null).getStatusCode().value());var empty=request(HttpMethod.GET,api(foreign)+"/operations/events?traceId="+trace,foreignAdmin,null,null);assertEquals(200,empty.getStatusCode().value());assertTrue(empty.getBody().path("items").isEmpty());
  var summary=request(HttpMethod.GET,api(e)+"/operations/summary",admin,null,null);assertEquals(200,summary.getStatusCode().value(),String.valueOf(summary.getBody()));assertEquals("NOT_RUN",summary.getBody().path("modelTokenObservation").asText());assertEquals("UP",summary.getBody().path("components").path("rabbitmq").asText());
  assertNull(com.medslot.infrastructure.observation.Observation.current());
  System.out.println("D1002_BOOKING_MQ_TRACE replay=1 conflict=REJECTED receipt=1 notice=1 causality=complete privacy=PASS");
 }
 @Test void boundedLossDoesNotBlockCommitAndCleanupOnlyObservation()throws Exception{
  var e=setupEnv("loss",LocalTime.of(8,0),LocalTime.of(18,0));var p=candidate(e,e.patA(),e.patATok(),e.order1());var hold=request(HttpMethod.POST,api(e)+"/holds",e.patATok(),UUID.randomUUID(),Map.of("planId",p.path("planId").asText(),"planDigest",p.path("planDigest").asText()));assertEquals(201,hold.getStatusCode().value());flush();
  var recorder=identity.observation();long dropped=recorder.dropped.sum();
  try(var scope=recorder.root(e.tid(),e.order1())){for(int n=0;n<1100;n++)com.medslot.infrastructure.observation.Observation.emit(com.medslot.infrastructure.observation.Observation.Operation.SEARCH,com.medslot.infrastructure.observation.Observation.Stage.FILTER,com.medslot.infrastructure.observation.Observation.Outcome.OK,com.medslot.infrastructure.observation.Observation.Reason.NONE,System.nanoTime(),null);}
  assertEquals(1024,recorder.queued());assertTrue(recorder.dropped.sum()>dropped);
  var confirmed=request(HttpMethod.POST,api(e)+"/holds/"+hold.getBody().path("holdId").asText()+"/confirm",e.patATok(),UUID.randomUUID(),Map.of("expectedHoldVersion",1,"planDigest",p.path("planDigest").asText()));assertEquals(201,confirmed.getStatusCode().value(),String.valueOf(confirmed.getBody()));
  db.execute("CREATE FUNCTION observe_fail() RETURNS trigger AS $$ BEGIN RAISE EXCEPTION 'test observation unavailable'; END $$ LANGUAGE plpgsql");db.execute("CREATE TRIGGER observe_fail BEFORE INSERT ON operation_observation FOR EACH ROW EXECUTE FUNCTION observe_fail()");try{assertEquals(0,recorder.flush());assertTrue(recorder.writeFailures.sum()>0);}finally{db.execute("DROP TRIGGER observe_fail ON operation_observation");}
  flush();assertEquals(1,db.queryForObject("SELECT count(*) FROM appointment WHERE tenant_id=?",Integer.class,e.tid()));assertEquals(1,db.queryForObject("SELECT count(*) FROM operation_receipt WHERE tenant_id=? AND operation_type='CONFIRM'",Integer.class,e.tid()));
  while(recorder.cleanup()>0){}
  db.update("INSERT INTO operation_observation(tenant_id,observed_at,trace_id,correlation_id,span_id,operation,stage,outcome,reason_code,elapsed_us) SELECT ?,clock_timestamp()-interval '25 hours',gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),'HTTP','FINISH','FAILED','UNKNOWN',1 FROM generate_series(1,501)",e.tid());
  assertEquals(500,recorder.cleanup());assertEquals(1,db.queryForObject("SELECT count(*) FROM operation_observation WHERE tenant_id=? AND observed_at<clock_timestamp()-interval '24 hours'",Integer.class,e.tid()));assertEquals(1,recorder.cleanup());assertEquals(1,db.queryForObject("SELECT count(*) FROM operation_receipt WHERE tenant_id=? AND operation_type='CONFIRM'",Integer.class,e.tid()));
  String admin=identity.login(e.tk(),"admin",PASS).token();db.execute("ALTER TABLE operation_observation RENAME TO operation_observation_unavailable");try{var unavailable=request(HttpMethod.GET,api(e)+"/operations/summary",admin,null,null);assertEquals(503,unavailable.getStatusCode().value());assertEquals("SOURCE_UNAVAILABLE",unavailable.getBody().path("code").asText());}finally{db.execute("ALTER TABLE operation_observation_unavailable RENAME TO operation_observation");}
  System.out.println("D1002_OBSERVATION_LOSS queue=1024 writeFailure=dropped confirm=COMMITTED cleanup=500+1 businessReceipt=1");
 }

 @Test void queueStatesStatisticsPaginationAndRetentionAreBoundedAndTenantScoped()throws Exception {
  var e=setupEnv("query",LocalTime.of(8,0),LocalTime.of(18,0));String admin=identity.login(e.tk(),"admin",PASS).token();var empty=operations.summary(e.admin(),e.tid());assertEquals("0",empty.window().count());assertNull(empty.window().p95ElapsedUs());
  UUID trace=UUID.randomUUID();Instant at=db.queryForObject("SELECT clock_timestamp()-interval '1 minute'",OffsetDateTime.class).toInstant();
  for(int n=1;n<=20;n++)db.update("INSERT INTO operation_observation(tenant_id,observed_at,trace_id,correlation_id,span_id,operation,stage,outcome,reason_code,elapsed_us) VALUES(?,?,?,?,?,'HTTP','FINISH',?,'NONE',?)",e.tid(),at.atOffset(ZoneOffset.UTC),trace,e.order1(),UUID.randomUUID(),n==1?"FAILED":"OK",n);
  for(int n=0;n<10;n++)db.update("INSERT INTO operation_observation(tenant_id,observed_at,trace_id,correlation_id,span_id,operation,stage,outcome,reason_code,elapsed_us) VALUES(?,?,?,?,?,'SOLVE','SOLVE','OK','NONE',100000)",e.tid(),at.atOffset(ZoneOffset.UTC),trace,e.order1(),UUID.randomUUID());
  var summary=operations.summary(e.admin(),e.tid());assertEquals("20",summary.window().count());assertEquals("1",summary.window().failures());assertEquals("19",summary.window().p95ElapsedUs());assertEquals(20/300.0,summary.window().requestsPerSecond());
  var first=operations.events(e.admin(),e.tid(),trace,null,null,null,null,7,null);assertEquals(7,first.items().size());assertNotNull(first.nextCursor());var seen=new HashSet<String>();var page=first;
  do{for(var event:page.items())assertTrue(seen.add(event.id()));if(page.nextCursor()==null)break;var next=operations.events(e.admin(),e.tid(),trace,null,null,null,null,7,page.nextCursor());assertEquals(first.from(),next.from());assertEquals(first.to(),next.to());page=next;}while(true);assertEquals(30,seen.size());
  assertThrows(IllegalArgumentException.class,()->operations.events(e.admin(),e.tid(),trace,com.medslot.infrastructure.observation.Observation.Operation.SOLVE,null,null,null,7,first.nextCursor()));
  var other=setupEnv("cursor",LocalTime.of(8,0),LocalTime.of(18,0));assertThrows(IllegalArgumentException.class,()->operations.events(other.admin(),other.tid(),trace,null,null,null,null,7,first.nextCursor()));
  assertEquals(400,request(HttpMethod.GET,api(e)+"/operations/events?limit=51",admin,null,null).getStatusCode().value());assertEquals(400,request(HttpMethod.GET,api(e)+"/operations/events?operation=RAW_SQL",admin,null,null).getStatusCode().value());assertEquals(400,request(HttpMethod.GET,api(e)+"/operations/events?search=secret",admin,null,null).getStatusCode().value());
  // Exact same PG timestamp checks the left retention boundary without changing any clock.
  db.update("INSERT INTO operation_observation(tenant_id,observed_at,trace_id,correlation_id,span_id,operation,stage,outcome,reason_code,elapsed_us) VALUES(?,clock_timestamp()-interval '25 hours',?,?,?,'HTTP','FINISH','FAILED','UNKNOWN',1)",e.tid(),trace,e.order1(),UUID.randomUUID());assertEquals(30,operations.events(e.admin(),e.tid(),trace,null,null,Instant.now().minusSeconds(86000),null,50,null).items().size());
  var plan=candidate(e,e.patA(),e.patATok(),e.order1());var held=request(HttpMethod.POST,api(e)+"/holds",e.patATok(),UUID.randomUUID(),Map.of("planId",plan.path("planId").asText(),"planDigest",plan.path("planDigest").asText()));assertEquals(201,held.getStatusCode().value());
  var app=request(HttpMethod.POST,api(e)+"/holds/"+held.getBody().path("holdId").asText()+"/confirm",e.patATok(),UUID.randomUUID(),Map.of("expectedHoldVersion",1,"planDigest",plan.path("planDigest").asText()));assertEquals(201,app.getStatusCode().value());
  String event=db.queryForObject("SELECT event_id FROM notification_job WHERE tenant_id=?",String.class,e.tid());
  db.update("UPDATE notification_job SET state='RETRY',due_at=clock_timestamp()+interval '1 hour' WHERE tenant_id=? AND event_id=?",e.tid(),event);
  var q=operations.summary(e.admin(),e.tid()).queues().stream().filter(x->x.queue().equals("NOTICE")).findFirst().orElseThrow();assertEquals("1",q.deferred());assertEquals("0",q.ready());assertNull(q.oldestReadyAgeMs());
  db.update("UPDATE notification_job SET state='RUNNING',owner='test',lease_until=clock_timestamp()-interval '1 second' WHERE tenant_id=? AND event_id=?",e.tid(),event);
  q=operations.summary(e.admin(),e.tid()).queues().stream().filter(x->x.queue().equals("NOTICE")).findFirst().orElseThrow();assertEquals("1",q.overdue());assertEquals("0",q.leased());assertEquals("0",q.ready());
  var audit=request(HttpMethod.GET,api(e)+"/auth-events",admin,null,null);assertEquals(200,audit.getStatusCode().value());assertEquals(403,request(HttpMethod.GET,api(e)+"/auth-events",e.patATok(),null,null).getStatusCode().value());
  identity.logout(admin);assertEquals(401,request(HttpMethod.GET,api(e)+"/operations/summary",admin,null,null).getStatusCode().value());
  System.out.println("D1002_QUERY p95=19 httpRoots=20 subStages=excluded equalTimestampPages=30 tenantCursor=bound overdue=exclusive logout=401");
 }

 @Test void observationWriterCannotUseCriticalReserveUnderOrdinarySaturation()throws Exception {
  var e=setupEnv("reserve",LocalTime.of(8,0),LocalTime.of(18,0));var p=candidate(e,e.patA(),e.patATok(),e.order1());var h=request(HttpMethod.POST,api(e)+"/holds",e.patATok(),UUID.randomUUID(),Map.of("planId",p.path("planId").asText(),"planDigest",p.path("planDigest").asText()));assertEquals(201,h.getStatusCode().value());
  var borrowed=new ArrayList<java.sql.Connection>();var pool=Executors.newSingleThreadExecutor();long failures=identity.observation().writeFailures.sum();
  try {
   for(int n=0;n<3;n++)borrowed.add(identity.dataSource().getConnection());var flushing=pool.submit(()->identity.observation().flush());
   var confirmed=request(HttpMethod.POST,api(e)+"/holds/"+h.getBody().path("holdId").asText()+"/confirm",e.patATok(),UUID.randomUUID(),Map.of("expectedHoldVersion",1,"planDigest",p.path("planDigest").asText()));assertEquals(201,confirmed.getStatusCode().value(),String.valueOf(confirmed.getBody()));assertEquals(0,flushing.get(5,TimeUnit.SECONDS));assertTrue(identity.observation().writeFailures.sum()>failures);
  }finally{for(var c:borrowed)c.close();pool.shutdownNow();}
  assertEquals(1,db.queryForObject("SELECT count(*) FROM appointment WHERE tenant_id=?",Integer.class,e.tid()));System.out.println("D1002_OBSERVER_RESERVE ordinaryHeld=3 observerFlush=rejected confirm=COMMITTED");
 }
}
