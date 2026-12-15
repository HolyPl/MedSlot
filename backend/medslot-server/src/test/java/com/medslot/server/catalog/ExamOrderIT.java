package com.medslot.server.catalog;

import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.*;
import java.util.*;
import java.time.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("identity")
class ExamOrderIT {
    static final String SCHEMA="orders_"+UUID.randomUUID().toString().replace("-","");
    static final String PASSWORD="Synthetic-password-91";
    @Autowired IdentityService service;
    @Autowired TestRestTemplate http;
    @DynamicPropertySource static void props(DynamicPropertyRegistry r){r.add("medslot.db.schema",()->SCHEMA);}
    static JdbcTemplate jdbc(){var ds=DatabaseMigrations.environmentDataSource();ds.setCurrentSchema(SCHEMA+",public");return new JdbcTemplate(ds);}
    @AfterAll static void clean(){jdbc().execute("DROP SCHEMA "+SCHEMA+" CASCADE");}
    Actor actor;HttpHeaders headers;UUID exam,room,combo,patient,item,departmentId;String base,tenantKey;
    @BeforeEach void setup(){
        var t=service.bootstrap("orders-"+UUID.randomUUID(),"Demo","admin",PASSWORD);
        tenantKey=t.key();
        String token=service.login(t.key(),"admin",PASSWORD).token();actor=service.authenticate(token);
        headers=new HttpHeaders();headers.setBearerAuth(token);base="/api/tenants/"+t.id();
        var department=service.createDepartment(actor,t.id(),"imaging","Demo").id();
        departmentId=department;
        patient=service.createPatient(actor,t.id(),"patient-01","Synthetic").id();
        exam=configuredExam("exam-01",department);item=UUID.randomUUID();
    }
    UUID configuredExam(String code,UUID department){
        UUID exam=service.createExamItem(actor,actor.tenantId(),code,"Demo","imaging","").id();
        room=service.createRoom(actor,actor.tenantId(),department,"room-"+code,"Room").id();
        service.replaceRoomExamItems(actor,actor.tenantId(),department,room,1,List.of(exam));
        service.replaceExamResourceRequirements(actor,actor.tenantId(),exam,1,1,List.of(),List.of());
        service.editExamItemDuration(actor,actor.tenantId(),exam,1800,2);
        var offsets=Arrays.stream(OccupationResourceKind.values()).map(k->new OccupationOffset(k,0,0)).toList();
        service.replaceExamOccupationOffsets(actor,actor.tenantId(),exam,3,offsets);
        combo=UUID.randomUUID();
        service.replaceResourcePolicy(actor,actor.tenantId(),exam,4,List.of(new ResourceCombination(combo,List.of(),List.of(),List.of(room))),List.of());
        service.replaceResourceCalendar(actor,actor.tenantId(),CalendarResourceKind.ROOM,room,LocalDate.parse("2026-12-13"),
            service.resourceSafety(actor,actor.tenantId(),CalendarResourceKind.ROOM,room).version(),"UTC",
            List.of(new CalendarWindow(Instant.parse("2026-12-13T08:00:00Z"),Instant.parse("2026-12-13T18:00:00Z"))),List.of());
        return exam;
    }
    RuleSnapshot publish(UUID exam){return service.publishExamRule(actor,actor.tenantId(),exam,service.examItem(actor,actor.tenantId(),exam).version(),"Synthetic approved change");}
    List<OrderItemInput> inputs(){return List.of(new OrderItemInput(item,exam,List.of()));}
    ExamOrder create(){return service.createExamOrder(actor,actor.tenantId(),UUID.randomUUID(),patient,inputs());}
    List<OrderRuleExpectation> expectations(ExamOrder order){return order.items().stream().map(i->new OrderRuleExpectation(i.id(),i.rule().id(),i.rule().digest())).toList();}
    ResponseEntity<String> post(String path,Object body){return http.exchange(base+path,HttpMethod.POST,new HttpEntity<>(body,headers),String.class);}
    @Test void publishedHttpAndImmutableHistory(){
        assertEquals(409,post("/exam-orders",Map.of("id",UUID.randomUUID(),"patientId",patient,"items",inputs())).getStatusCode().value());
        var published=post("/exam-items/"+exam+"/rules",Map.of("expectedVersion",5,"changeReason","first"));
        assertEquals(201,published.getStatusCode().value());
        assertTrue(published.getBody().contains("formatVersion"));
        assertEquals(201,post("/exam-orders",Map.of("id",UUID.randomUUID(),"patientId",patient,"items",inputs())).getStatusCode().value());
        var snapshot=service.examRuleHistory(actor,actor.tenantId(),exam,20,0).getFirst();
        assertEquals(IdentityService.digest(snapshot.payload()),snapshot.digest());
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc().update("UPDATE exam_rule_snapshot SET change_reason='overwritten' WHERE tenant_id=? AND id=?",actor.tenantId(),snapshot.id()));
        var order=create();
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc().update("DELETE FROM exam_order_item WHERE tenant_id=? AND order_id=?",actor.tenantId(),order.id()));
        assertEquals(400,post("/exam-items/"+exam+"/rules",Map.of("expectedVersion",5,"changeReason","x","active",true)).getStatusCode().value());
    }
    @Test void draftsDoNotLeakAndNewPublicationRequiresExplicitRefresh(){
        var first=publish(exam);var order=create();
        service.editExamItemDuration(actor,actor.tenantId(),exam,2400,5);
        var start=Instant.parse("2026-12-13T09:00:00Z");
        var versions=List.of(new ResourceVersion(CalendarResourceKind.ROOM,room,service.resourceSafety(actor,actor.tenantId(),CalendarResourceKind.ROOM,room).version()));
        assertEquals(start.plusSeconds(1800),service.withOrderResourceCombination(actor,actor.tenantId(),order.id(),1,expectations(order),item,combo,List.of(),start,versions,(sql,s)->s.serviceEnd()));
        var second=publish(exam);
        assertFalse(service.examOrder(actor,actor.tenantId(),order.id(),null).currentRules());
        assertThrows(Conflict.class,()->service.withExamOrderRules(actor,actor.tenantId(),order.id(),1,expectations(order),(sql,o)->true));
        assertEquals(first.payload(),service.examRule(actor,actor.tenantId(),first.id()).payload());
        var refreshed=service.refreshExamOrderRules(actor,actor.tenantId(),order.id(),1,inputs());
        assertEquals(2,refreshed.revision());assertEquals(item,refreshed.items().getFirst().id());assertEquals(second.id(),refreshed.items().getFirst().rule().id());
        assertEquals(first.id(),service.examOrder(actor,actor.tenantId(),order.id(),1L).items().getFirst().rule().id());
        assertThrows(Conflict.class,()->service.refreshExamOrderRules(actor,actor.tenantId(),order.id(),2,List.of(new OrderItemInput(UUID.randomUUID(),exam,List.of()))));
        assertEquals(start.plusSeconds(2400),service.withOrderResourceCombination(actor,actor.tenantId(),order.id(),2,expectations(refreshed),item,combo,List.of(),start,versions,(sql,s)->s.serviceEnd()));
        long v=service.resourceSafety(actor,actor.tenantId(),CalendarResourceKind.ROOM,room).version();
        service.setResourceOperatingStatus(actor,actor.tenantId(),CalendarResourceKind.ROOM,room,v,ResourceOperatingStatus.UNAVAILABLE);
        assertThrows(Conflict.class,()->service.withOrderResourceCombination(actor,actor.tenantId(),order.id(),2,expectations(refreshed),item,combo,List.of(),start,
            List.of(new ResourceVersion(CalendarResourceKind.ROOM,room,v+1)),(sql,s)->true));
    }
    @Test void dependenciesIdentifySpecificRepeatedItemsAndRollbackWholeOrder(){
        publish(exam);
        var dept=service.createDepartment(actor,actor.tenantId(),"other","Other").id();
        var next=configuredExam("exam-02",dept);
        service.replaceExamDependencies(actor,actor.tenantId(),next,5,List.of(new ExamPrerequisite(exam,600)));publish(next);
        UUID repeat=UUID.randomUUID(),dependent=UUID.randomUUID();
        var valid=List.of(new OrderItemInput(item,exam,List.of()),new OrderItemInput(repeat,exam,List.of()),new OrderItemInput(dependent,next,List.of(repeat)));
        var o=service.createExamOrder(actor,actor.tenantId(),UUID.randomUUID(),patient,valid);
        assertEquals(repeat,o.items().stream().filter(i->i.id().equals(dependent)).findFirst().orElseThrow().prerequisites().getFirst().prerequisiteItemId());
        int count=jdbc().queryForObject("SELECT count(*) FROM exam_order WHERE tenant_id=?",Integer.class,actor.tenantId());
        assertThrows(Conflict.class,()->service.createExamOrder(actor,actor.tenantId(),UUID.randomUUID(),patient,List.of(new OrderItemInput(dependent,next,List.of()))));
        assertThrows(Conflict.class,()->service.createExamOrder(actor,actor.tenantId(),UUID.randomUUID(),patient,List.of(new OrderItemInput(item,exam,List.of()),new OrderItemInput(repeat,exam,List.of()),new OrderItemInput(dependent,next,List.of(item,repeat)))));
        assertEquals(count,jdbc().queryForObject("SELECT count(*) FROM exam_order WHERE tenant_id=?",Integer.class,actor.tenantId()));
        assertThrows(IllegalArgumentException.class,()->service.withExamOrderRules(actor,actor.tenantId(),o.id(),1,List.of(expectations(o).getFirst()),(sql,x)->true));
        assertThrows(Conflict.class,()->service.withExamOrderRules(actor,actor.tenantId(),o.id(),1,o.items().stream().map(i->new OrderRuleExpectation(i.id(),i.rule().id(),"0".repeat(64))).toList(),(sql,x)->true));
    }
    @Test void mixedPublishedRulesCannotFormCycle(){
        var dept=service.createDepartment(actor,actor.tenantId(),"other","Other").id();
        UUID next=configuredExam("exam-02",dept),otherItem=UUID.randomUUID();
        service.replaceExamDependencies(actor,actor.tenantId(),exam,5,List.of(new ExamPrerequisite(next,0)));publish(exam);
        // Current drafts stay acyclic, but the old published A->B plus new published B->A is cyclic.
        service.replaceExamDependencies(actor,actor.tenantId(),exam,6,List.of());
        service.replaceExamDependencies(actor,actor.tenantId(),next,5,List.of(new ExamPrerequisite(exam,0)));publish(next);
        assertThrows(Conflict.class,()->service.createExamOrder(actor,actor.tenantId(),UUID.randomUUID(),patient,
            List.of(new OrderItemInput(item,exam,List.of(otherItem)),new OrderItemInput(otherItem,next,List.of(item)))));
        assertEquals(0,jdbc().queryForObject("SELECT count(*) FROM exam_order WHERE tenant_id=?",Integer.class,actor.tenantId()));
    }
    @Test void callbackFailureAndPartialRefreshLeaveNoWrites(){
        publish(exam);var order=create();
        jdbc().execute("CREATE TABLE IF NOT EXISTS order_probe(id uuid PRIMARY KEY)");
        assertThrows(IllegalStateException.class,()->service.withExamOrderRules(actor,actor.tenantId(),order.id(),1,expectations(order),(sql,o)->{
            sql.update("INSERT INTO order_probe VALUES (?)",order.id());throw new IllegalStateException("synthetic rollback");}));
        assertEquals(0,jdbc().queryForObject("SELECT count(*) FROM order_probe WHERE id=?",Integer.class,order.id()));
        service.replaceExamDependencies(actor,actor.tenantId(),exam,5,List.of());publish(exam);
        jdbc().execute("CREATE OR REPLACE FUNCTION fail_order_binding() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic binding failure'; END $$");
        jdbc().execute("CREATE TRIGGER fail_order_binding BEFORE INSERT ON exam_order_rule_binding FOR EACH ROW EXECUTE FUNCTION fail_order_binding()");
        try{assertThrows(org.springframework.dao.DataAccessException.class,()->service.refreshExamOrderRules(actor,actor.tenantId(),order.id(),1,inputs()));}
        finally{jdbc().execute("DROP TRIGGER fail_order_binding ON exam_order_rule_binding");}
        assertEquals(1,service.examOrder(actor,actor.tenantId(),order.id(),null).revision());
    }
    @Test void fixedOrderIdSupportsUnknownResultLookupAndStrictHttpRefresh(){
        publish(exam);UUID order=UUID.randomUUID();
        var body=Map.of("id",order,"patientId",patient,"items",inputs());
        assertEquals(201,post("/exam-orders",body).getStatusCode().value());
        assertEquals(409,post("/exam-orders",body).getStatusCode().value());
        var found=http.exchange(base+"/exam-orders/"+order,HttpMethod.GET,new HttpEntity<>(headers),com.fasterxml.jackson.databind.JsonNode.class);
        assertEquals(200,found.getStatusCode().value());assertEquals(order.toString(),found.getBody().path("id").asText());
        assertTrue(found.getBody().path("items").get(0).path("rule").path("payload").isObject());
        assertEquals(200,post("/exam-orders/"+order+"/rule-refresh",Map.of("expectedRevision",1,"items",inputs())).getStatusCode().value());
        assertEquals(409,post("/exam-orders/"+order+"/rule-refresh",Map.of("expectedRevision",1,"items",inputs())).getStatusCode().value());
        assertEquals(400,post("/exam-orders/"+order+"/rule-refresh",Map.of("expectedRevision",2,"items",inputs(),"active",true)).getStatusCode().value());
        assertEquals(200,http.exchange(base+"/exam-orders/"+order+"?revision=1",HttpMethod.GET,new HttpEntity<>(headers),String.class).getStatusCode().value());
        assertEquals(200,http.exchange(base+"/exam-items/"+exam+"/rules?limit=1",HttpMethod.GET,new HttpEntity<>(headers),String.class).getStatusCode().value());
        assertEquals(400,http.exchange(base+"/exam-items/"+exam+"/rules?limit=101",HttpMethod.GET,new HttpEntity<>(headers),String.class).getStatusCode().value());
    }
    @Test void frozenRequirementsOffsetsAndPolicyDoNotReadDrafts(){
        var rule=publish(exam);var order=create();
        service.replaceExamResourceRequirements(actor,actor.tenantId(),exam,5,2,List.of(),List.of());
        var changed=Arrays.stream(OccupationResourceKind.values()).map(k->new OccupationOffset(k,60,120)).toList();
        service.replaceExamOccupationOffsets(actor,actor.tenantId(),exam,6,changed);
        service.replaceResourcePolicy(actor,actor.tenantId(),exam,7,List.of(),List.of());
        assertThrows(Conflict.class,()->publish(exam));
        var start=Instant.parse("2026-12-13T09:00:00Z");
        var versions=List.of(new ResourceVersion(CalendarResourceKind.ROOM,room,service.resourceSafety(actor,actor.tenantId(),CalendarResourceKind.ROOM,room).version()));
        service.withOrderResourceCombination(actor,actor.tenantId(),order.id(),1,expectations(order),item,combo,List.of(),start,versions,(sql,s)->{
            assertEquals(1,s.resources().size());assertEquals(start,s.resources().getFirst().start());
            assertEquals(start.plusSeconds(1800),s.patientOccupation().end());return true;});
        assertEquals(rule.digest(),service.examOrder(actor,actor.tenantId(),order.id(),null).items().getFirst().rule().digest());
        // Current room support is still a hard capability check; publishing is not an exemption.
        long current=service.resourceSafety(actor,actor.tenantId(),CalendarResourceKind.ROOM,room).version();
        service.replaceRoomExamItems(actor,actor.tenantId(),departmentId,room,current,List.of());
        assertThrows(Conflict.class,()->service.withOrderResourceCombination(actor,actor.tenantId(),order.id(),1,expectations(order),item,combo,List.of(),start,
            List.of(new ResourceVersion(CalendarResourceKind.ROOM,room,current+1)),(sql,s)->true));
    }
    @Test void concurrentPublicationAndRefreshHaveOneWinner() throws Exception{
        var pool=Executors.newFixedThreadPool(2);
        try{
            var gate=new CountDownLatch(1);Callable<Boolean> pub=()->{gate.await();try{publish(exam);return true;}catch(Conflict e){return false;}};
            var a=pool.submit(pub);var b=pool.submit(pub);gate.countDown();assertNotEquals(a.get(20,TimeUnit.SECONDS),b.get(20,TimeUnit.SECONDS));
            var order=create();var refreshGate=new CountDownLatch(1);Callable<Boolean> refresh=()->{refreshGate.await();try{service.refreshExamOrderRules(actor,actor.tenantId(),order.id(),1,inputs());return true;}catch(Conflict e){return false;}};
            var c=pool.submit(refresh);var d=pool.submit(refresh);refreshGate.countDown();assertNotEquals(c.get(20,TimeUnit.SECONDS),d.get(20,TimeUnit.SECONDS));
        }finally{pool.shutdownNow();}
    }
    @Test void tenantRoleAndRevokedSessionAreRejected(){
        publish(exam);var order=create();
        assertThrows(Denied.class,()->service.examOrder(actor,UUID.randomUUID(),order.id(),null));
        assertThrows(NotFound.class,()->service.createExamOrder(actor,actor.tenantId(),UUID.randomUUID(),UUID.randomUUID(),inputs()));
        var other=service.bootstrap("other-"+UUID.randomUUID(),"Other","admin",PASSWORD);
        var outsider=service.authenticate(service.login(other.key(),"admin",PASSWORD).token());
        assertThrows(NotFound.class,()->service.examOrder(outsider,other.id(),order.id(),null));
        var account=service.createPatientAccount(actor,actor.tenantId(),patient,"patient-user",PASSWORD);
        var patientToken=service.login(tenantKey,"patient-user",PASSWORD).token();
        var patientActor=service.authenticate(patientToken);var patientHeaders=new HttpHeaders();patientHeaders.setBearerAuth(patientToken);
        assertThrows(Denied.class,()->service.createExamOrder(patientActor,actor.tenantId(),UUID.randomUUID(),patient,inputs()));
        assertEquals(Boolean.TRUE,service.withExamOrderRules(patientActor,actor.tenantId(),order.id(),1,expectations(order),(sql,o)->o.patientId().equals(patient)));
        assertEquals(Instant.parse("2026-12-13T09:30:00Z"),service.withOrderResourceCombination(patientActor,actor.tenantId(),order.id(),1,expectations(order),item,combo,List.of(),Instant.parse("2026-12-13T09:00:00Z"),
            List.of(new ResourceVersion(CalendarResourceKind.ROOM,room,service.resourceSafety(actor,actor.tenantId(),CalendarResourceKind.ROOM,room).version())),(sql,s)->s.serviceEnd()));
        var another=service.createPatient(actor,actor.tenantId(),"patient-02","Synthetic").id();
        var otherOrder=service.createExamOrder(actor,actor.tenantId(),UUID.randomUUID(),another,inputs());
        assertThrows(Denied.class,()->service.withExamOrderRules(patientActor,actor.tenantId(),otherOrder.id(),1,expectations(otherOrder),(sql,o)->true));
        assertEquals(403,http.exchange(base+"/exam-orders/"+order.id(),HttpMethod.GET,new HttpEntity<>(patientHeaders),String.class).getStatusCode().value());
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc().update("INSERT INTO exam_order(tenant_id,id,patient_id,created_by) VALUES (?,?,?,?)",other.id(),UUID.randomUUID(),patient,outsider.id()));
        jdbc().update("UPDATE auth_session SET revoked_at=clock_timestamp() WHERE token_hash=?",actor.sessionHash());
        assertThrows(Denied.class,()->service.withExamOrderRules(actor,actor.tenantId(),order.id(),1,expectations(order),(sql,o)->true));
    }
    @Test void consumerJoinsCallingTransaction(){
        publish(exam);var order=create();
        jdbc().execute("CREATE TABLE IF NOT EXISTS order_probe(id uuid PRIMARY KEY)");
        // The outer callback exposes the actual service DataSource, not a second connection pool with the same URL.
        var dataSource=service.withExamOrderRules(actor,actor.tenantId(),order.id(),1,expectations(order),(sql,o)->sql.getDataSource());
        var outer=new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource));
        assertThrows(IllegalStateException.class,()->outer.execute(status->{
            service.withExamOrderRules(actor,actor.tenantId(),order.id(),1,expectations(order),(same,checked)->{
                same.update("INSERT INTO order_probe VALUES (?)",order.id());return true;});
            throw new IllegalStateException("synthetic outer failure");}));
        assertEquals(0,jdbc().queryForObject("SELECT count(*) FROM order_probe WHERE id=?",Integer.class,order.id()));
    }
}
