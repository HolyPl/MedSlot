package com.medslot.server.notification;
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
 "medslot.waitlist.worker.enabled=false","medslot.incident.mq-enabled=false",
 "medslot.incident.worker-poll-ms=600000","medslot.booking.expiry-sweep-ms=600000",
 "medslot.fulfillment.delay-scan-interval-ms=600000"})
@ActiveProfiles({"identity","dev-openapi"})
@org.junit.jupiter.api.extension.ExtendWith(com.medslot.server.TestSweeperLifecycleExtension.class)
class PatientNotice01E2EIT {
 private static final String SCHEMA="notice01_"+UUID.randomUUID().toString().replace("-","").substring(0,8);
 private static final String QUEUE="ms.notice.it."+UUID.randomUUID();
 private static final String PASS="StrongPass0806!";
 private static final ZoneId SHANGHAI=ZoneId.of("Asia/Shanghai");
 @Autowired IdentityService identity;
 @Autowired PatientNotificationService service;
 @Autowired PatientNoticeWorker worker;
 @Autowired TestRestTemplate http;
 @Autowired com.medslot.infrastructure.notification.SolveProgressService progress;
 @Autowired com.medslot.infrastructure.incident.RecoveryPlanService recoveryPlans;
 @Autowired SolveProgressSseStreamer progressStreams;
 @LocalServerPort int port;
 private JdbcTemplate db;
 @DynamicPropertySource static void props(DynamicPropertyRegistry r){r.add("medslot.db.schema",()->SCHEMA);r.add("medslot.notice.worker.enabled",()->"true");r.add("medslot.notice.queue",()->QUEUE);}
 @BeforeEach void before(){db=new JdbcTemplate(identity.dataSource());worker.setPgEnabled(false);worker.setMqEnabled(false);worker.disconnectMq();}
 @AfterAll static void clean(){try{new JdbcTemplate(DatabaseMigrations.environmentDataSource()).execute("DROP SCHEMA IF EXISTS "+SCHEMA+" CASCADE");}catch(Exception ignored){}}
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


    private UUID book(Env e,Actor patient,UUID order,int day) {
        var svc=new SchedulePlanService(identity.dataSource(),identity,null);
        Instant start=LocalDate.now(SHANGHAI).plusDays(day).atTime(8,0).atZone(SHANGHAI).toInstant();
        var plans=svc.generatePlans(patient,e.tid(),order,1,start,start.plusSeconds(36000),
            new PatientConstraintInput(Map.of(),Map.of(),Map.of(),Map.of(),Map.of(),Map.of(),null,false,true,SHANGHAI,5,List.of()),RoutingMode.FORCE_JAVA);
        assertFalse(plans.plans().isEmpty());var p=plans.plans().getFirst();
        var hold=svc.holdService().createHold(patient,e.tid(),new HoldCommand(p.planId(),p.planDigest(),UUID.randomUUID()));
        return svc.confirmService().confirm(patient,e.tid(),new ConfirmCommand(hold.holdId(),1,p.planDigest(),UUID.randomUUID())).appointmentId();
    }
    private void change(Env e,UUID appt,String action) {
        var svc=new AppointmentChangeService(identity.dataSource(),identity,null,3000);
        long version=db.queryForObject("SELECT version FROM appointment WHERE tenant_id=? AND id=?",Long.class,e.tid(),appt);
        Instant start=LocalDate.now(SHANGHAI).plusDays(1).atTime(13,0).atZone(SHANGHAI).toInstant();
        List<UUID> targets="RESCHEDULE".equals(action)?db.queryForList("SELECT id FROM exam_task WHERE tenant_id=? AND appointment_id=? AND status='SCHEDULED' ORDER BY id",UUID.class,e.tid(),appt):List.of();
        var request=new ChangePlanRequest(action,version,"NOTICE_TEST",targets,start,start.plusSeconds(14400),null);
        var plans=svc.generateChangePlans(e.patA(),e.tid(),appt,request,RoutingMode.FORCE_JAVA);
        assertFalse(plans.plans().isEmpty(),plans.status());var p=plans.plans().getFirst();
        var cmd=new ChangeCommitCommand(p.planId(),p.planDigest(),version,UUID.randomUUID());
        if("CANCEL".equals(action))svc.cancel(e.patA(),e.tid(),appt,cmd);else svc.reschedule(e.patA(),e.tid(),appt,cmd);
    }
    private ResponseEntity<com.fasterxml.jackson.databind.JsonNode> api(String path,String token,HttpMethod method) {
        var h=new HttpHeaders();if(token!=null)h.setBearerAuth(token);
        return http.exchange(path,method,new HttpEntity<>(h),com.fasterxml.jackson.databind.JsonNode.class);
    }
    private int count(Env e){return db.queryForObject("SELECT count(*) FROM patient_notification WHERE tenant_id=?",Integer.class,e.tid());}
    private void drain(){while(service.drain("manual-it")>0){}}

    @Test void appointmentCorrectionHistoryPrivacyAndReadIdempotence() {
        Env e=setupEnv("notice",LocalTime.of(8,0),LocalTime.of(18,0));
        db.execute("CREATE FUNCTION notice_test_same_time() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN NEW.delivered_at='2026-12-28T00:00:00Z'; RETURN NEW; END $$");
        db.execute("CREATE TRIGGER notice_test_same_time BEFORE INSERT ON patient_notification FOR EACH ROW EXECUTE FUNCTION notice_test_same_time()");
        UUID appt=book(e,e.patA(),e.order1(),1);assertEquals(0,count(e));drain();assertEquals(1,count(e));
        var first=db.queryForMap("SELECT * FROM patient_notification WHERE tenant_id=?",e.tid());
        String base="/api/tenants/"+e.tid()+"/notifications";
        var balances=db.queryForMap("SELECT sum(reserved) reserved,sum(consumed) consumed,sum(version) versions FROM stock_balance WHERE tenant_id=?",e.tid());
        assertEquals(403,api(base,identity.login(e.tk(),"admin",PASS).token(),HttpMethod.GET).getStatusCode().value());
        assertEquals(400,api(base+"?limit=51",e.patATok(),HttpMethod.GET).getStatusCode().value());
        var malformed=api(base+"?limit=abc",e.patATok(),HttpMethod.GET);
        assertEquals(400,malformed.getStatusCode().value());assertEquals("INVALID_PARAMETER",malformed.getBody().path("code").asText());
        assertTrue(malformed.getHeaders().getCacheControl().contains("no-store"));
        var page=api(base,e.patATok(),HttpMethod.GET);assertEquals(200,page.getStatusCode().value());
        assertEquals(1,page.getBody().path("unreadCount").asInt());assertTrue(page.getHeaders().getCacheControl().contains("no-store"));
        assertNull(db.queryForObject("SELECT read_at FROM patient_notification WHERE tenant_id=? AND id=?",OffsetDateTime.class,e.tid(),first.get("id")));
        var read1=api(base+"/"+first.get("id")+"/read",e.patATok(),HttpMethod.PUT);
        var read2=api(base+"/"+first.get("id")+"/read",e.patATok(),HttpMethod.PUT);
        assertEquals(200,read1.getStatusCode().value());assertEquals(read1.getBody(),read2.getBody());
        assertEquals(balances,db.queryForMap("SELECT sum(reserved) reserved,sum(consumed) consumed,sum(version) versions FROM stock_balance WHERE tenant_id=?",e.tid()));
        assertEquals(404,api(base+"/"+UUID.randomUUID()+"/read",e.patATok(),HttpMethod.PUT).getStatusCode().value());
        assertEquals(404,api(base+"/"+first.get("id")+"/read",e.patBTok(),HttpMethod.PUT).getStatusCode().value());
        assertEquals(0,api(base,e.patBTok(),HttpMethod.GET).getBody().path("items").size());
        change(e,appt,"RESCHEDULE");drain();assertEquals(2,count(e));
        var corrected=db.queryForMap("SELECT * FROM patient_notification WHERE tenant_id=? ORDER BY topic_seq DESC LIMIT 1",e.tid());
        assertEquals(first.get("id"),corrected.get("correction_of"));
        assertEquals("APPOINTMENT_RESCHEDULED",corrected.get("kind"));
        assertNotNull(db.queryForObject("SELECT read_at FROM patient_notification WHERE tenant_id=? AND id=?",OffsetDateTime.class,e.tid(),first.get("id")));
        change(e,appt,"CANCEL");drain();assertEquals(3,count(e));
        var latest=db.queryForMap("SELECT * FROM patient_notification WHERE tenant_id=? ORDER BY topic_seq DESC LIMIT 1",e.tid());
        assertEquals(corrected.get("id"),latest.get("correction_of"));
        assertEquals("APPOINTMENT_CANCELLED",latest.get("kind"));
        var p1=api(base+"?limit=1",e.patATok(),HttpMethod.GET);assertEquals(1,p1.getBody().path("items").size());
        assertEquals(2,p1.getBody().path("unreadCount").asInt());
        String cursor=p1.getBody().path("nextCursor").asText();
        var p2=api(base+"?limit=1&cursor="+cursor,e.patATok(),HttpMethod.GET);
        assertNotEquals(p1.getBody().path("items").get(0).path("id"),p2.getBody().path("items").get(0).path("id"));
        assertEquals(400,api(base+"?unreadOnly=true&cursor="+cursor,e.patATok(),HttpMethod.GET).getStatusCode().value());
        assertEquals(400,api(base+"?cursor="+cursor,e.patBTok(),HttpMethod.GET).getStatusCode().value());
        assertEquals(401,api(base,null,HttpMethod.GET).getStatusCode().value());
        var other=setupEnv("other",LocalTime.of(8,0),LocalTime.of(18,0));
        assertEquals(403,api("/api/tenants/"+other.tid()+"/notifications",e.patATok(),HttpMethod.GET).getStatusCode().value());
        assertEquals(1,db.queryForObject("SELECT count(DISTINCT delivered_at) FROM patient_notification WHERE tenant_id=?",Integer.class,e.tid()));
        db.execute("DROP TRIGGER notice_test_same_time ON patient_notification");db.execute("DROP FUNCTION notice_test_same_time()");
        identity.logout(e.patATok());assertEquals(401,api(base,e.patATok(),HttpMethod.GET).getStatusCode().value());
        assertEquals(1,db.queryForObject("SELECT count(*) FROM appointment WHERE tenant_id=?",Integer.class,e.tid()));
        System.out.println("NOTICE_CORRECTION_HTTP_PASS messages="+count(e));
    }

    @Test void undeliveredReorderedSourcesDeliverOnlyLatestFact() {
        Env e=setupEnv("order",LocalTime.of(8,0),LocalTime.of(18,0));
        UUID appt=book(e,e.patA(),e.order1(),1);change(e,appt,"RESCHEDULE");change(e,appt,"CANCEL");
        var claims=new ArrayList<>(service.jobs().claim("reordered",16));Collections.reverse(claims);
        for(var c:claims)service.execute(c);
        assertEquals(1,count(e));assertEquals("APPOINTMENT_CANCELLED",db.queryForObject("SELECT kind FROM patient_notification WHERE tenant_id=?",String.class,e.tid()));
        for(var c:claims)service.execute(c);assertEquals(1,count(e));
        assertEquals(1,db.queryForObject("SELECT count(*) FROM notification_job WHERE tenant_id=? AND state='DONE'",Integer.class,e.tid()));
        assertEquals(2,db.queryForObject("SELECT count(*) FROM notification_job WHERE tenant_id=? AND state='SUPPRESSED'",Integer.class,e.tid()));
        assertEquals(0,db.queryForObject("SELECT count(*) FROM notification_job j WHERE tenant_id=? AND state='DONE' AND NOT EXISTS(SELECT 1 FROM patient_notification n WHERE n.tenant_id=j.tenant_id AND n.event_id=j.event_id)",Integer.class,e.tid()));
        System.out.println("NOTICE_REORDER_PASS sourceJobs="+claims.size()+" messages="+count(e));
    }
    private static com.rabbitmq.client.ConnectionFactory mqFactory() {
        var f=new com.rabbitmq.client.ConnectionFactory();f.setHost("127.0.0.1");f.setPort(45672);f.setUsername("medslot");
        f.setPassword(System.getenv("MEDSLOT_MQ_PASSWORD"));f.setAutomaticRecoveryEnabled(false);return f;
    }
    private void await(java.util.function.BooleanSupplier condition) throws Exception {
        long end=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
        while(!condition.getAsBoolean() && System.nanoTime()<end)Thread.sleep(100);
        assertTrue(condition.getAsBoolean(),"bounded real worker condition");
    }
    @Test void realMqWakeRedeliveryAndPgCompensation() throws Exception {
        assertNotNull(System.getenv("MEDSLOT_MQ_PASSWORD"),"real broker credentials required");
        Env e=setupEnv("mq",LocalTime.of(8,0),LocalTime.of(18,0));
        long mqBefore=worker.mqClaims();book(e,e.patA(),e.order1(),1);
        worker.setMqEnabled(true);await(()->count(e)==1);worker.setMqEnabled(false);worker.disconnectMq();assertEquals("DEGRADED",identity.observation().mqStatus());
        assertTrue(worker.mqClaims()>mqBefore);assertEquals(0,worker.pgClaims());
        String event=db.queryForObject("SELECT event_id FROM patient_notification WHERE tenant_id=?",String.class,e.tid());
        String envelope=db.queryForObject("SELECT envelope::text FROM outbox_event WHERE event_id=?",String.class,event);
        var pipeline=new NotificationMqPipeline(identity.dataSource(),mqFactory(),QUEUE);
        try(var connection=mqFactory().newConnection("notice-test-only");var channel=connection.createChannel()) {
            pipeline.declare(channel);
            while(pipeline.consume(channel,(t,id)->service.wake("drain-mq",t,id),false)>0){}
            channel.basicPublish(QUEUE+".exchange","notice",new com.rabbitmq.client.AMQP.BasicProperties.Builder().deliveryMode(2).build(),envelope.getBytes(StandardCharsets.UTF_8));
            await(()->{try{return channel.messageCount(QUEUE)>0;}catch(Exception x){throw new RuntimeException(x);}});
            assertEquals(1,pipeline.consume(channel,(t,id)->service.wake("lost-ack",t,id),true));
            await(()->{try{return channel.messageCount(QUEUE)>0;}catch(Exception x){throw new RuntimeException(x);}});
            assertEquals(1,pipeline.consume(channel,(t,id)->service.wake("redelivery",t,id),false));
            var forged=new ObjectMapper().readTree(envelope);((com.fasterxml.jackson.databind.node.ObjectNode)forged).put("tenantId",UUID.randomUUID().toString());
            channel.basicPublish(QUEUE+".exchange","notice",null,forged.toString().getBytes(StandardCharsets.UTF_8));
            await(()->{try{return channel.messageCount(QUEUE)>0;}catch(Exception x){throw new RuntimeException(x);}});
            assertEquals(0,pipeline.consume(channel,(t,id)->fail("forged wake"),false));
            assertEquals(1,db.queryForObject("SELECT count(*) FROM inbox_event WHERE event_id=? AND consumer_id='patient-notice-v1'",Integer.class,event));
            assertEquals(1,count(e));
            channel.queueDelete(QUEUE);channel.exchangeDelete(QUEUE+".exchange");
        }
        Env fallback=setupEnv("pg",LocalTime.of(8,0),LocalTime.of(18,0));
        long pgBefore=worker.pgClaims();book(fallback,fallback.patA(),fallback.order1(),1);
        worker.setPgEnabled(true);await(()->count(fallback)==1);worker.setPgEnabled(false);
        assertTrue(worker.pgClaims()>pgBefore);assertEquals(1,count(fallback));
        System.out.println("NOTICE_REAL_MQ_WAKE_ACK_REDELIVERY_FORGERY_PG_FALLBACK_PASS");
    }
    @Test void commitResponseLostProbesBeforeRetry() {
        Env e=setupEnv("unknown",LocalTime.of(8,0),LocalTime.of(18,0));book(e,e.patA(),e.order1(),1);
        var armed=new java.util.concurrent.atomic.AtomicBoolean(false);
        javax.sql.DataSource faulty=new org.springframework.jdbc.datasource.AbstractDataSource(){
            public java.sql.Connection getConnection() throws java.sql.SQLException {
                var delegate=identity.dataSource().getConnection();
                return (java.sql.Connection)java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{java.sql.Connection.class},(proxy,m,args)->{
                    try {
                        Object result=m.invoke(delegate,args);
                        if(m.getName().equals("commit") && armed.compareAndSet(true,false))throw new java.sql.SQLException("test response lost after actual commit","08006");
                        return result;
                    } catch(java.lang.reflect.InvocationTargetException ex){throw ex.getCause();}
                });
            }
            public java.sql.Connection getConnection(String u,String p)throws java.sql.SQLException{return getConnection();}
        };
        var recovering=new PatientNotificationService(faulty,identity);
        var claim=recovering.jobs().claim("unknown-commit",16).stream().filter(c->c.tenantId().equals(e.tid())).findFirst().orElseThrow();
        armed.set(true);recovering.execute(claim);assertFalse(armed.get());assertEquals(1,count(e));
        service.execute(claim);assertEquals(1,count(e));
        assertEquals("DONE",db.queryForObject("SELECT state FROM notification_job WHERE tenant_id=? AND event_id=?",String.class,e.tid(),claim.eventId()));
        assertEquals(1,db.queryForObject("SELECT attempts FROM notification_job WHERE tenant_id=? AND event_id=?",Integer.class,e.tid(),claim.eventId()));
        System.out.println("NOTICE_REAL_COMMIT_RESPONSE_LOST_PROBE_PASS messages=1 attempts=1");
    }
    @Test void actualDelayDetectorMaterialChangeAndRestorationCorrectTargetPatient() {
        Env e=setupEnv("delay",LocalTime.of(8,0),LocalTime.of(18,0));
        UUID apptA=book(e,e.patA(),e.order1(),1);
        UUID orderB=createTwoItemOrder(e.admin(),e.tid(),e.patBId(),e.exA(),e.exB());
        UUID apptB=book(e,e.patB(),orderB,1);
        UUID source=db.queryForObject("SELECT t.id FROM exam_task t JOIN hold_item h ON (h.tenant_id,h.hold_id,h.item_id)=(t.tenant_id,t.hold_id,t.item_id) WHERE t.tenant_id=? AND t.appointment_id=? ORDER BY h.service_start LIMIT 1",UUID.class,e.tid(),apptA);
        OffsetDateTime start=db.queryForObject("SELECT h.service_start FROM exam_task t JOIN hold_item h ON (h.tenant_id,h.hold_id,h.item_id)=(t.tenant_id,t.hold_id,t.item_id) WHERE t.tenant_id=? AND t.id=?",OffsetDateTime.class,e.tid(),source);
        db.update("UPDATE exam_task SET status='IN_SERVICE',checked_in_at=?,started_at=?,started_by=?,version=version+1 WHERE tenant_id=? AND id=?",OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(30),OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(29),e.admin().id(),e.tid(),source);
        var detector=new com.medslot.infrastructure.booking.DelayImpactDetector(identity.dataSource(),identity);
        var detected=detector.detectAndMark(e.tid(),source,start.toInstant().plusSeconds(7200),null,100);
        assertTrue(detected.sourceOverrun());assertFalse(detected.markedTaskIds().isEmpty());drain();
        var targets=db.queryForList("SELECT target_task_id FROM exam_task_delay_impact WHERE tenant_id=? AND active AND target_task_id IN (SELECT id FROM exam_task WHERE tenant_id=? AND appointment_id=?)",UUID.class,e.tid(),e.tid(),apptB);
        assertFalse(targets.isEmpty());UUID target=targets.getFirst();
        String changedBody=db.queryForObject("SELECT envelope::text FROM outbox_event WHERE tenant_id=? AND envelope->>'aggregateId'=? AND envelope->'payload'->>'notificationRevision' IS NOT NULL LIMIT 1",String.class,e.tid().toString(),target.toString());
        try {
            var payload=new ObjectMapper().readTree(changedBody).path("payload");
            for(String field:List.of("sourceTaskId","sourceTaskVersion","targetTaskId","impactKind","extensionStart","extensionEnd","detectionCutoff","subjects","active","notificationRevision"))assertTrue(payload.has(field),field);
        } catch(java.io.IOException impossible){throw new AssertionError(impossible);}
        var initial=db.queryForMap("SELECT * FROM patient_notification WHERE tenant_id=? AND topic_type='DELAY' AND topic_id=?",e.tid(),target);
        assertEquals(e.patBId(),initial.get("patient_id"));assertFalse(initial.get("display").toString().contains(source.toString()));
        detector.detectAndMark(e.tid(),source,start.toInstant().plusSeconds(9000),null,100);drain();
        int afterChange=count(e);detector.detectAndMark(e.tid(),source,start.toInstant().plusSeconds(9000),null,100);drain();
        assertEquals(afterChange,count(e),"identical persistent impact emits no duplicate");
        assertEquals(2,db.queryForObject("SELECT count(*) FROM patient_notification WHERE tenant_id=? AND topic_type='DELAY' AND topic_id=?",Integer.class,e.tid(),target));
        db.update("UPDATE exam_task SET recovery_status='NONE',recovery_reason=NULL,recovery_source_task_id=NULL,recovery_detected_at=NULL,version=version+1 WHERE tenant_id=? AND id=?",e.tid(),target);drain();
        var cleared=db.queryForMap("SELECT * FROM patient_notification WHERE tenant_id=? AND topic_type='DELAY' AND topic_id=? ORDER BY topic_seq DESC LIMIT 1",e.tid(),target);
        assertEquals("DELAY_CLEARED",cleared.get("kind"));assertNotNull(cleared.get("correction_of"));
        assertEquals(0,db.queryForObject("SELECT count(*) FROM exam_task_delay_impact WHERE tenant_id=? AND target_task_id=? AND active",Integer.class,e.tid(),target));
        System.out.println("NOTICE_REAL_DELAY_TARGET_MATERIAL_CHANGE_CLEAR_PASS");
    }

    @Test void actualConfirmationTransactionRollsBackNotificationRegistration() {
        Env e=setupEnv("rollback",LocalTime.of(8,0),LocalTime.of(18,0));
        var svc=new SchedulePlanService(identity.dataSource(),identity,null);
        Instant start=LocalDate.now(SHANGHAI).plusDays(1).atTime(8,0).atZone(SHANGHAI).toInstant();
        var plan=svc.generatePlans(e.patA(),e.tid(),e.order1(),1,start,start.plusSeconds(36000),
            new PatientConstraintInput(Map.of(),Map.of(),Map.of(),Map.of(),Map.of(),Map.of(),null,false,true,SHANGHAI,5,List.of()),RoutingMode.FORCE_JAVA).plans().getFirst();
        var hold=svc.holdService().createHold(e.patA(),e.tid(),new HoldCommand(plan.planId(),plan.planDigest(),UUID.randomUUID()));
        assertThrows(RuntimeException.class,()->svc.confirmService().confirm(e.patA(),e.tid(),new ConfirmCommand(hold.holdId(),1,plan.planDigest(),UUID.randomUUID()),point->{
            if(point==com.medslot.infrastructure.booking.InternalAppointmentConfirmService.ConfirmFaultPoint.AFTER_OUTBOX) {
                assertEquals(1,db.queryForObject("SELECT count(*) FROM notification_job WHERE tenant_id=?",Integer.class,e.tid()));
                throw new IllegalStateException("test after business and notice registration");
            }
        }));
        assertEquals(0,db.queryForObject("SELECT count(*) FROM notification_job WHERE tenant_id=?",Integer.class,e.tid()));
        assertEquals(0,db.queryForObject("SELECT count(*) FROM appointment WHERE tenant_id=?",Integer.class,e.tid()));
        assertEquals("HELD",db.queryForObject("SELECT state FROM booking_hold WHERE tenant_id=? AND id=?",String.class,e.tid(),hold.holdId()));
        assertEquals(0,count(e));System.out.println("NOTICE_REAL_CONFIRM_AFTER_OUTBOX_ROLLBACK_PASS");
    }

    @Test void lateCheckInChangesDurableEstimateAndCreatesCorrection() {
        Env e=setupEnv("estimate",LocalTime.of(8,0),LocalTime.of(18,0));
        UUID apptA=book(e,e.patA(),e.order1(),1);
        UUID orderB=createTwoItemOrder(e.admin(),e.tid(),e.patBId(),e.exA(),e.exB());
        UUID apptB=book(e,e.patB(),orderB,1);drain();
        for(var row:db.queryForList("SELECT id,patient_id FROM patient_notification WHERE tenant_id=?",e.tid()))
            service.markRead(e.patAId().equals(row.get("patient_id"))?e.patA():e.patB(),e.tid(),(UUID)row.get("id"));
        // Synthetic past schedule, with real fulfillment writes and detector thereafter.
        db.update("UPDATE hold_item SET service_start=service_start-interval '2 days',service_end=service_end-interval '2 days',patient_span=tstzrange(lower(patient_span)-interval '2 days',upper(patient_span)-interval '2 days','[)') WHERE tenant_id=?",e.tid());
        db.update("UPDATE resource_allocation SET span=tstzrange(lower(span)-interval '2 days',upper(span)-interval '2 days','[)') WHERE tenant_id=?",e.tid());
        UUID source=db.queryForObject("SELECT t.id FROM exam_task t JOIN hold_item h ON (h.tenant_id,h.hold_id,h.item_id)=(t.tenant_id,t.hold_id,t.item_id) WHERE t.tenant_id=? AND t.appointment_id=? ORDER BY h.service_start LIMIT 1",UUID.class,e.tid(),apptA);
        UUID target=db.queryForObject("SELECT t.id FROM exam_task t JOIN hold_item h ON (h.tenant_id,h.hold_id,h.item_id)=(t.tenant_id,t.hold_id,t.item_id) WHERE t.tenant_id=? AND t.appointment_id=? ORDER BY h.service_start LIMIT 1",UUID.class,e.tid(),apptB);
        var actual=db.queryForObject("SELECT h.service_start FROM exam_task t JOIN hold_item h ON (h.tenant_id,h.hold_id,h.item_id)=(t.tenant_id,t.hold_id,t.item_id) WHERE t.tenant_id=? AND t.id=?",OffsetDateTime.class,e.tid(),source);
        identity.createStaffAccount(e.admin(),e.tid(),e.stM1(),"estimate-tech",PASS);
        Actor staff=identity.authenticate(identity.login(e.tk(),"estimate-tech",PASS).token());
        db.update("UPDATE exam_task SET status='IN_SERVICE',checked_in_at=?,started_at=?,started_by=?,version=version+1 WHERE tenant_id=? AND id=?",actual,actual,staff.id(),e.tid(),source);
        db.update("INSERT INTO actual_usage(tenant_id,task_id,hold_id,item_id,unit_id,started_at) SELECT t.tenant_id,t.id,t.hold_id,t.item_id,a.unit_id,t.started_at FROM exam_task t JOIN resource_allocation a ON (a.tenant_id,a.hold_id,a.item_id)=(t.tenant_id,t.hold_id,t.item_id) WHERE t.tenant_id=? AND t.id=?",e.tid(),source);
        new com.medslot.infrastructure.booking.DelayImpactDetector(identity.dataSource(),identity).detectAndMark(e.tid(),source,Instant.now().plusSeconds(7200),null,100);drain();
        var original=db.queryForMap("SELECT id,display::text FROM patient_notification WHERE tenant_id=? AND topic_type='DELAY' AND topic_id=? ORDER BY topic_seq DESC LIMIT 1",e.tid(),target);
        long version=db.queryForObject("SELECT version FROM exam_task WHERE tenant_id=? AND id=?",Long.class,e.tid(),target);
        var fulfillment=new com.medslot.infrastructure.booking.InternalFulfillmentService(identity.dataSource(),identity);
        fulfillment.checkIn(e.patB(),e.tid(),new com.medslot.infrastructure.booking.InternalFulfillmentService.TaskCommand(target,version,UUID.randomUUID()));
        drain();
        assertEquals(2,db.queryForObject("SELECT count(*) FROM patient_notification WHERE tenant_id=? AND topic_type='DELAY' AND topic_id=?",Integer.class,e.tid(),target));
        var corrected=db.queryForMap("SELECT correction_of,display::text FROM patient_notification WHERE tenant_id=? AND topic_type='DELAY' AND topic_id=? ORDER BY topic_seq DESC LIMIT 1",e.tid(),target);
        assertEquals(original.get("id"),corrected.get("correction_of"));assertTrue(corrected.get("display").toString().contains("expectedStart"));
        var page=service.list(e.patB(),e.tid(),true,50,null);
        assertTrue(page.items().stream().anyMatch(i->target.equals(i.objectId())&&i.current()&&i.display().containsKey("expectedStart")));
        UUID successor=db.queryForObject("SELECT t.id FROM exam_task t WHERE t.tenant_id=? AND t.appointment_id=? AND t.id<>?",UUID.class,e.tid(),apptA,source);
        var oldSuccessor=db.queryForMap("SELECT id,display::text FROM patient_notification WHERE tenant_id=? AND topic_type='DELAY' AND topic_id=? ORDER BY topic_seq DESC LIMIT 1",e.tid(),successor);
        assertFalse(oldSuccessor.get("display").toString().contains("expectedStart"));
        long beforeComplete=db.queryForObject("SELECT version FROM exam_task WHERE tenant_id=? AND id=?",Long.class,e.tid(),source);
        int jobsBefore=db.queryForObject("SELECT count(*) FROM notification_job WHERE tenant_id=?",Integer.class,e.tid());
        assertThrows(RuntimeException.class,()->fulfillment.complete(staff,e.tid(),new com.medslot.infrastructure.booking.InternalFulfillmentService.TaskCommand(source,beforeComplete,UUID.randomUUID()),stage->{
            if(stage==com.medslot.infrastructure.booking.InternalFulfillmentService.FulfillmentFaultPoint.AFTER_COMPLETE_OUTBOX)throw new IllegalStateException("test estimate/outbox rollback");
        }));
        assertEquals(jobsBefore,db.queryForObject("SELECT count(*) FROM notification_job WHERE tenant_id=?",Integer.class,e.tid()));
        assertEquals("IN_SERVICE",db.queryForObject("SELECT status FROM exam_task WHERE tenant_id=? AND id=?",String.class,e.tid(),source));
        fulfillment.complete(staff,e.tid(),new com.medslot.infrastructure.booking.InternalFulfillmentService.TaskCommand(source,beforeComplete,UUID.randomUUID()));drain();
        var successorCorrection=db.queryForMap("SELECT correction_of,display::text FROM patient_notification WHERE tenant_id=? AND topic_type='DELAY' AND topic_id=? ORDER BY topic_seq DESC LIMIT 1",e.tid(),successor);
        assertEquals(oldSuccessor.get("id"),successorCorrection.get("correction_of"));assertTrue(successorCorrection.get("display").toString().contains("expectedStart"));
        System.out.println("D0902_LATE_CHECKIN_PREDECESSOR_COMPLETE_ESTIMATE_AND_ROLLBACK_PASS");
    }

    private Map<String,Object> planRequest() {
        Instant start=LocalDate.now(SHANGHAI).plusDays(1).atTime(8,0).atZone(SHANGHAI).toInstant();
        return Map.of("expectedRevision",1,"windowStart",start.toString(),"windowEnd",start.plusSeconds(36000).toString(),"topK",1);
    }
    private ResponseEntity<JsonNode> postPlan(Env e,UUID order,String token,UUID stream) {
        var h=new HttpHeaders();h.setBearerAuth(token);h.setContentType(MediaType.APPLICATION_JSON);if(stream!=null)h.set("X-Progress-Id",stream.toString());
        return http.exchange("/api/tenants/"+e.tid()+"/exam-orders/"+order+"/plans",HttpMethod.POST,new HttpEntity<>(planRequest(),h),JsonNode.class);
    }
    private java.net.http.HttpRequest sseRequest(String path,String token,String cursor) {
        var b=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(10)).header("Authorization","Bearer "+token).GET();
        if(cursor!=null)b.header("Last-Event-ID",cursor);return b.build();
    }
    private static String frame(java.io.InputStream body)throws Exception {
        var result=new StringBuilder();int previous=-1;
        while(result.length()<65536) {int ch=body.read();if(ch<0)break;result.append((char)ch);if(ch=='\n'&&previous=='\n')break;previous=ch;}
        return result.toString();
    }
    private static void barrier(java.util.concurrent.CountDownLatch entered,java.util.concurrent.CountDownLatch release) {
        entered.countDown();try{if(!release.await(20,TimeUnit.SECONDS))throw new IllegalStateException("test barrier timed out");}catch(InterruptedException ex){throw new IllegalStateException(ex);}
    }
    @Test void bookingProgressRealHttpBarrierReplayRollbackTimeoutAndLogout() throws Exception {
        Env e=setupEnv("progress",LocalTime.of(8,0),LocalTime.of(18,0));
        UUID stream=UUID.randomUUID();String path="/api/tenants/"+e.tid()+"/exam-orders/"+e.order1()+"/plan-progress/"+stream+"/events";
        try(var client=HttpClient.newHttpClient();var pool=Executors.newFixedThreadPool(2)) {
            assertEquals(404,client.send(sseRequest(path,e.patATok(),null),HttpResponse.BodyHandlers.ofString()).statusCode());
            var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
            progress.setTestHook((id,stage)->{if(stream.equals(id)&&"SOLVING".equals(stage)){assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());barrier(entered,release);}});
            var post=pool.submit(()->postPlan(e,e.order1(),e.patATok(),stream));assertTrue(entered.await(15,TimeUnit.SECONDS));
            assertEquals(409,postPlan(e,e.order1(),e.patATok(),stream).getStatusCode().value());
            try(var body=client.send(sseRequest(path,e.patATok(),null),HttpResponse.BodyHandlers.ofInputStream()).body();
                var body2=client.send(sseRequest(path,e.patATok(),null),HttpResponse.BodyHandlers.ofInputStream()).body()) {
                String first=pool.submit(()->frame(body)).get(5,TimeUnit.SECONDS);assertTrue(first.contains("BOOKING/"+stream+"/1"));assertTrue(first.contains("SOLVING"));
                assertEquals(429,client.send(sseRequest(path,e.patATok(),null),HttpResponse.BodyHandlers.ofString()).statusCode());
                release.countDown();assertEquals(200,post.get(20,TimeUnit.SECONDS).getStatusCode().value());
            } finally {release.countDown();progress.setTestHook(null);}
            assertEquals("PLANS_READY",db.queryForObject("SELECT state FROM solve_progress WHERE tenant_id=? AND stream_id=?",String.class,e.tid(),stream));
            assertEquals(3,db.queryForObject("SELECT head_seq FROM solve_progress WHERE tenant_id=? AND stream_id=?",Integer.class,e.tid(),stream));
            String replay=client.send(sseRequest(path,e.patATok(),"BOOKING/"+stream+"/1"),HttpResponse.BodyHandlers.ofString()).body();
            assertTrue(replay.contains("BOOKING/"+stream+"/2"));assertTrue(replay.contains("BOOKING/"+stream+"/3"));assertFalse(replay.contains("planDigest"));assertFalse(replay.contains("patientId"));
            assertEquals(204,client.send(sseRequest(path,e.patATok(),"BOOKING/"+stream+"/3"),HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(409,client.send(sseRequest(path,e.patATok(),"BOOKING/"+stream+"/4"),HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(400,client.send(sseRequest(path,e.patATok(),"RECOVERY/"+stream+"/1"),HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(404,client.send(sseRequest(path,e.patBTok(),null),HttpResponse.BodyHandlers.ofString()).statusCode());
            var restarted=new com.medslot.infrastructure.notification.SolveProgressService(identity,recoveryPlans);
            assertEquals("3",restarted.page(e.patA(),e.tid(),com.medslot.domain.notification.SolveProgressModel.Kind.BOOKING,e.order1(),stream,null).snapshot().headSeq());
            db.update("DELETE FROM solve_progress_event WHERE tenant_id=? AND stream_id=? AND seq=2",e.tid(),stream);
            assertTrue(client.send(sseRequest(path,e.patATok(),"BOOKING/"+stream+"/1"),HttpResponse.BodyHandlers.ofString()).body().contains("event:reset"));
            // Actual final-event insert failure rolls back formal Plan and success head together.
            UUID failedOrder=createTwoItemOrder(e.admin(),e.tid(),e.patAId(),e.exA(),e.exB()),failedStream=UUID.randomUUID();
            db.execute("CREATE FUNCTION progress_test_reject_success() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.stream_id='"+failedStream+"'::uuid AND NEW.phase='PLANS_READY' THEN RAISE EXCEPTION 'test final event insert failure'; END IF; RETURN NEW; END $$");
            db.execute("CREATE TRIGGER progress_test_reject_success BEFORE INSERT ON solve_progress_event FOR EACH ROW EXECUTE FUNCTION progress_test_reject_success()");
            assertTrue(postPlan(e,failedOrder,e.patATok(),failedStream).getStatusCode().is5xxServerError());
            assertEquals(0,db.queryForObject("SELECT count(*) FROM schedule_plan WHERE tenant_id=? AND order_id=?",Integer.class,e.tid(),failedOrder));
            assertEquals("FAILED",db.queryForObject("SELECT state FROM solve_progress WHERE tenant_id=? AND stream_id=?",String.class,e.tid(),failedStream));
            assertEquals(0,db.queryForObject("SELECT count(*) FROM solve_progress_event WHERE tenant_id=? AND stream_id=? AND phase='PLANS_READY'",Integer.class,e.tid(),failedStream));
            db.execute("DROP TRIGGER progress_test_reject_success ON solve_progress_event");db.execute("DROP FUNCTION progress_test_reject_success()");
            UUID timedOrder=createTwoItemOrder(e.admin(),e.tid(),e.patAId(),e.exA(),e.exB()),timedStream=UUID.randomUUID();
            var entered2=new CountDownLatch(1);var release2=new CountDownLatch(1);
            progress.setTestHook((id,stage)->{if(timedStream.equals(id)&&"SOLVING".equals(stage))barrier(entered2,release2);});
            var timed=pool.submit(()->postPlan(e,timedOrder,e.patATok(),timedStream));assertTrue(entered2.await(15,TimeUnit.SECONDS));
            db.update("UPDATE solve_progress SET deadline_at=clock_timestamp()-interval '1 second' WHERE tenant_id=? AND stream_id=?",e.tid(),timedStream);
            restarted.sweepInterrupted();release2.countDown();assertEquals(409,timed.get(20,TimeUnit.SECONDS).getStatusCode().value());progress.setTestHook(null);
            assertEquals("INTERRUPTED",db.queryForObject("SELECT state FROM solve_progress WHERE tenant_id=? AND stream_id=?",String.class,e.tid(),timedStream));
            assertEquals(0,db.queryForObject("SELECT count(*) FROM schedule_plan WHERE tenant_id=? AND order_id=?",Integer.class,e.tid(),timedOrder));
            UUID logoutOrder=createTwoItemOrder(e.admin(),e.tid(),e.patBId(),e.exA(),e.exB()),logoutStream=UUID.randomUUID();
            var entered3=new CountDownLatch(1);var release3=new CountDownLatch(1);
            progress.setTestHook((id,stage)->{if(logoutStream.equals(id)&&"SOLVING".equals(stage))barrier(entered3,release3);});
            var loggingOut=pool.submit(()->postPlan(e,logoutOrder,e.patBTok(),logoutStream));assertTrue(entered3.await(15,TimeUnit.SECONDS));
            String logoutPath="/api/tenants/"+e.tid()+"/exam-orders/"+logoutOrder+"/plan-progress/"+logoutStream+"/events";
            try(var body=client.send(sseRequest(logoutPath,e.patBTok(),null),HttpResponse.BodyHandlers.ofInputStream()).body()) {
                assertTrue(pool.submit(()->frame(body)).get(5,TimeUnit.SECONDS).contains("SOLVING"));
                identity.logout(e.patBTok());assertEquals("",pool.submit(()->frame(body)).get(5,TimeUnit.SECONDS));
            } finally {release3.countDown();progress.setTestHook(null);}
            assertEquals(403,loggingOut.get(20,TimeUnit.SECONDS).getStatusCode().value());
            assertEquals(401,client.send(sseRequest(logoutPath,e.patBTok(),null),HttpResponse.BodyHandlers.ofString()).statusCode());
            // Existing no-header synchronous contract never depends on solve_progress.
            UUID ordinary=createTwoItemOrder(e.admin(),e.tid(),e.patAId(),e.exA(),e.exB());
            assertEquals(200,postPlan(e,ordinary,e.patATok(),null).getStatusCode().value());
            assertEquals(0,db.queryForObject("SELECT count(*) FROM solve_progress WHERE tenant_id=? AND subject_id=?",Integer.class,e.tid(),ordinary));
        } finally {progress.setTestHook(null);}
        System.out.println("D0902_BOOKING_SSE_BARRIER_REPLAY_RESET_ROLLBACK_TIMEOUT_LOGOUT_NOHEADER_PASS");
    }
    private com.medslot.infrastructure.notification.NotificationJobStore.Claim failNoticeToDead(Env e,String event) {
        com.medslot.infrastructure.notification.NotificationJobStore.Claim last=null;
        for(int i=0;i<3;i++) {
            var claim=service.jobs().claim("failure-it",1,e.tid(),event).getFirst();last=claim;
            service.execute(claim,()->{throw new org.springframework.dao.TransientDataAccessResourceException("test transient authority read failure");});
            if(i<2)db.update("UPDATE notification_job SET due_at=clock_timestamp() WHERE tenant_id=? AND event_id=?",e.tid(),event);
        }
        assertEquals("DEAD",db.queryForObject("SELECT state FROM notification_job WHERE tenant_id=? AND event_id=?",String.class,e.tid(),event));return last;
    }
    private ResponseEntity<JsonNode> retryNotice(Env e,UUID job,UUID key,String fence,String token) {
        var h=new HttpHeaders();h.setBearerAuth(token);h.setContentType(MediaType.APPLICATION_JSON);h.set("Idempotency-Key",key.toString());
        return http.exchange("/api/tenants/"+e.tid()+"/notification-jobs/"+job+"/retry",HttpMethod.POST,new HttpEntity<>(Map.of("expectedFence",fence),h),JsonNode.class);
    }
    @Test void adminNotificationRetryRealFailuresConcurrencyReceiptsAndSecondAttemptRejected() throws Exception {
        Env e=setupEnv("retry",LocalTime.of(8,0),LocalTime.of(18,0));book(e,e.patA(),e.order1(),1);
        String event=db.queryForObject("SELECT event_id FROM notification_job WHERE tenant_id=? AND kind='AppointmentConfirmed'",String.class,e.tid());
        var old=failNoticeToDead(e,event);
        var job=db.queryForMap("SELECT job_ref,fence FROM notification_job WHERE tenant_id=? AND event_id=?",e.tid(),event);UUID ref=(UUID)job.get("job_ref");String fence=job.get("fence").toString();
        String adminToken=identity.login(e.tk(),"admin",PASS).token();String list="/api/tenants/"+e.tid()+"/notification-jobs";
        var before=db.queryForList("SELECT id,version,status FROM appointment WHERE tenant_id=?",e.tid());
        var summary=api(list,adminToken,HttpMethod.GET);assertEquals(200,summary.getStatusCode().value());assertEquals(1,summary.getBody().path("items").size());
        for(String denied:List.of("eventId","patientId","display","payload","appointmentId"))assertFalse(summary.getBody().toString().contains(denied));
        assertEquals(403,api(list,e.patATok(),HttpMethod.GET).getStatusCode().value());
        UUID key1=UUID.randomUUID(),key2=UUID.randomUUID();
        var start=new CyclicBarrier(2);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var a=pool.submit(()->{start.await();return retryNotice(e,ref,key1,fence,adminToken);});
            var b=pool.submit(()->{start.await();return retryNotice(e,ref,key2,fence,adminToken);});
            var ra=a.get(10,TimeUnit.SECONDS);var rb=b.get(10,TimeUnit.SECONDS);
            assertEquals(Set.of(202,409),Set.of(ra.getStatusCode().value(),rb.getStatusCode().value()));UUID winner=ra.getStatusCode().value()==202?key1:key2;
            var replay=retryNotice(e,ref,winner,fence,adminToken);assertEquals(200,replay.getStatusCode().value());assertTrue(replay.getBody().path("replayed").asBoolean());
            assertEquals(409,retryNotice(e,ref,winner,"0",adminToken).getStatusCode().value());
        }
        assertEquals(1,db.queryForObject("SELECT count(*) FROM notification_retry_receipt WHERE tenant_id=? AND job_ref=?",Integer.class,e.tid(),ref));
        service.execute(old);assertEquals(0,count(e));drain();assertEquals(1,count(e));
        assertEquals(before,db.queryForList("SELECT id,version,status FROM appointment WHERE tenant_id=?",e.tid()));
        // Another real transient failure round after its single manual requeue cannot be requeued twice.
        UUID order2=createTwoItemOrder(e.admin(),e.tid(),e.patAId(),e.exA(),e.exB());book(e,e.patA(),order2,2);
        String event2=db.queryForObject("SELECT event_id FROM notification_job j JOIN outbox_event o USING(event_id) WHERE j.tenant_id=? AND j.kind='AppointmentConfirmed' AND o.envelope->>'aggregateId'<>?",String.class,e.tid(),db.queryForObject("SELECT topic_id::text FROM patient_notification WHERE tenant_id=? LIMIT 1",String.class,e.tid()));
        failNoticeToDead(e,event2);var second=db.queryForMap("SELECT job_ref,fence FROM notification_job WHERE tenant_id=? AND event_id=?",e.tid(),event2);UUID ref2=(UUID)second.get("job_ref");
        UUID lostKey=UUID.randomUUID();String body="{\"expectedFence\":\""+second.get("fence")+"\"}";
        // Send the entire authorized request, then drop the TCP response. The DB receipt is the oracle.
        try(var socket=new java.net.Socket("127.0.0.1",port)) {
            String request="POST /api/tenants/"+e.tid()+"/notification-jobs/"+ref2+"/retry HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer "+adminToken+"\r\nIdempotency-Key: "+lostKey+"\r\nContent-Type: application/json\r\nContent-Length: "+body.getBytes(StandardCharsets.UTF_8).length+"\r\nConnection: close\r\n\r\n"+body;
            socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));socket.getOutputStream().flush();socket.shutdownOutput();
        }
        await(()->db.queryForObject("SELECT count(*) FROM notification_retry_receipt WHERE tenant_id=? AND command_id=?",Integer.class,e.tid(),lostKey)==1);
        assertEquals(200,retryNotice(e,ref2,lostKey,second.get("fence").toString(),adminToken).getStatusCode().value());
        failNoticeToDead(e,event2);
        String newFence=db.queryForObject("SELECT fence::text FROM notification_job WHERE tenant_id=? AND job_ref=?",String.class,e.tid(),ref2);
        assertEquals(409,retryNotice(e,ref2,UUID.randomUUID(),newFence,adminToken).getStatusCode().value());
        assertEquals(1,db.queryForObject("SELECT count(*) FROM notification_retry_receipt WHERE tenant_id=? AND job_ref=?",Integer.class,e.tid(),ref2));
        assertEquals(403,retryNotice(e,ref2,UUID.randomUUID(),newFence,e.patATok()).getStatusCode().value());
        UUID order3=createTwoItemOrder(e.admin(),e.tid(),e.patAId(),e.exA(),e.exB());UUID appt3=book(e,e.patA(),order3,3);
        String staleEvent=db.queryForObject("SELECT j.event_id FROM notification_job j JOIN outbox_event o USING(event_id) WHERE j.tenant_id=? AND j.kind='AppointmentConfirmed' AND o.envelope->>'aggregateId'=?",String.class,e.tid(),appt3.toString());
        failNoticeToDead(e,staleEvent);change(e,appt3,"RESCHEDULE");
        var staleJob=db.queryForMap("SELECT job_ref,fence FROM notification_job WHERE tenant_id=? AND event_id=?",e.tid(),staleEvent);
        assertEquals(409,retryNotice(e,(UUID)staleJob.get("job_ref"),UUID.randomUUID(),staleJob.get("fence").toString(),adminToken).getStatusCode().value());
        assertEquals(0,db.queryForObject("SELECT count(*) FROM notification_retry_receipt WHERE tenant_id=? AND job_ref=?",Integer.class,e.tid(),staleJob.get("job_ref")));
        var firstPage=api(list+"?limit=1",adminToken,HttpMethod.GET);String adminCursor=firstPage.getBody().path("nextCursor").asText();
        assertFalse(adminCursor.isBlank());var nextPage=api(list+"?limit=1&cursor="+adminCursor,adminToken,HttpMethod.GET);
        assertNotEquals(firstPage.getBody().path("items").get(0).path("jobRef"),nextPage.getBody().path("items").get(0).path("jobRef"));
        String otherKey="retry-other-"+UUID.randomUUID();identity.bootstrap(otherKey,"Synthetic","admin",PASS);
        String otherToken=identity.login(otherKey,"admin",PASS).token();assertEquals(403,api(list,otherToken,HttpMethod.GET).getStatusCode().value());
        assertEquals(403,retryNotice(e,ref2,UUID.randomUUID(),newFence,otherToken).getStatusCode().value());
        identity.logout(adminToken);assertEquals(401,api(list,adminToken,HttpMethod.GET).getStatusCode().value());
        System.out.println("D0902_ADMIN_RETRY_REAL_DEAD_RACE_RECEIPT_LOST_RESPONSE_OLD_FENCE_SINGLE_REQUEUE_PASS");
    }

}
