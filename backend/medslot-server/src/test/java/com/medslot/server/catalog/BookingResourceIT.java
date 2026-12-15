package com.medslot.server.catalog;

import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import java.util.*;
import java.time.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT) @ActiveProfiles("identity")
class BookingResourceIT {
    static final String SCHEMA="config_"+UUID.randomUUID().toString().replace("-","");
    static final String PASSWORD="Synthetic-password-91";
    @Autowired IdentityService service;@Autowired TestRestTemplate http;
    @DynamicPropertySource static void props(DynamicPropertyRegistry r){r.add("medslot.db.schema",()->SCHEMA);}
    static JdbcTemplate jdbc(){var ds=DatabaseMigrations.environmentDataSource();ds.setCurrentSchema(SCHEMA+",public");return new JdbcTemplate(ds);}
    @AfterAll static void clean(){jdbc().execute("DROP SCHEMA "+SCHEMA+" CASCADE");}
    Actor actor;HttpHeaders headers;UUID exam,room,combo,patient,item,department;String base,tenantKey;
    @BeforeEach void setup(){
        var t=service.bootstrap("config-"+UUID.randomUUID(),"Demo","admin",PASSWORD);tenantKey=t.key();
        String token=service.login(t.key(),"admin",PASSWORD).token();actor=service.authenticate(token);
        headers=new HttpHeaders();headers.setBearerAuth(token);base="/api/tenants/"+t.id();
        department=service.createDepartment(actor,t.id(),"imaging","Demo").id();patient=service.createPatient(actor,t.id(),"patient-01","Synthetic").id();
        exam=service.createExamItem(actor,t.id(),"exam-01","Demo","imaging","").id();
        room=service.createRoom(actor,t.id(),department,"room-01","Room").id();
        service.replaceRoomExamItems(actor,t.id(),department,room,1,List.of(exam));
        service.replaceExamResourceRequirements(actor,t.id(),exam,1,1,List.of(),List.of());service.editExamItemDuration(actor,t.id(),exam,1800,2);
        service.replaceExamOccupationOffsets(actor,t.id(),exam,3,Arrays.stream(OccupationResourceKind.values()).map(k->new OccupationOffset(k,0,0)).toList());
        combo=UUID.randomUUID();service.replaceResourcePolicy(actor,t.id(),exam,4,List.of(new ResourceCombination(combo,List.of(),List.of(),List.of(room))),List.of());
        service.replaceResourceCalendar(actor,t.id(),CalendarResourceKind.ROOM,room,LocalDate.parse("2030-02-14"),2,"UTC",
            List.of(new CalendarWindow(Instant.parse("2030-02-14T00:00:00Z"),Instant.parse("2030-02-15T00:00:00Z"))),List.of());item=UUID.randomUUID();
    }
    BookingRules rules(boolean cancel){return new BookingRules("UTC",LocalDate.parse("2030-02-14"),LocalDate.parse("2030-02-14"),0,Integer.MAX_VALUE,cancel,600,true,900,true,true,600,1200,WaitlistOrder.REGISTRATION_ORDER);}
    int put(String path,Object body){return http.exchange(base+path,HttpMethod.PUT,new HttpEntity<>(body,headers),String.class).getStatusCode().value();}
    @Test void capacityHttpBaselineAndStableUnits(){
        String path="/resources/ROOM/"+room+"/capacity";
        assertEquals(200,http.exchange(base+path,HttpMethod.GET,new HttpEntity<>(headers),String.class).getStatusCode().value());
        var old=service.resourceCapacity(actor,actor.tenantId(),CalendarResourceKind.ROOM,room);assertEquals(room,old.units().getFirst().id());
        assertEquals(200,put(path,Map.of("expectedVersion",old.version(),"unitCount",3)));
        var next=service.resourceCapacity(actor,actor.tenantId(),CalendarResourceKind.ROOM,room);
        assertEquals(3,next.unitCount());assertEquals(room,next.units().getFirst().id());
        assertEquals(409,put(path,Map.of("expectedVersion",next.version(),"unitCount",2)));
        assertEquals(409,put(path,Map.of("expectedVersion",old.version(),"unitCount",4)));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc().update("DELETE FROM resource_capacity_unit WHERE tenant_id=? AND id=?",actor.tenantId(),next.units().getLast().id()));
    }
    @Test void policyStrictHttpAndSharedVersion(){
        var old=service.bookingPolicy(actor,actor.tenantId(),exam);assertFalse(old.configured());assertNull(old.rules());
        String path="/exam-items/"+exam+"/booking-policy";
        assertEquals(200,put(path,Map.of("expectedVersion",5,"rules",rules(true))));
        assertEquals(6,service.bookingPolicy(actor,actor.tenantId(),exam).version());
        assertEquals(409,put(path,Map.of("expectedVersion",5,"rules",rules(true))));
        assertEquals(400,put(path,Map.of("expectedVersion",6,"rules",rules(true),"active",true)));
        assertEquals(400,put(path,Map.of("expectedVersion",6,"rules",Map.of("zoneId","UTC"))));
        var r=rules(true);var invalid=new BookingRules("+08:00",r.firstDate(),r.lastDate(),0,10,true,0,true,0,true,true,600,0,r.waitlistOrder());
        assertThrows(IllegalArgumentException.class,()->service.replaceBookingPolicy(actor,actor.tenantId(),exam,6,invalid));
    }
    @Test void quotaChannelsAreDefinitionsAndCannotResetOrTransfer(){
        String path="/resources/ROOM/"+room+"/daily-quotas/2030-02-14";
        assertEquals(404,http.exchange(base+path,HttpMethod.GET,new HttpEntity<>(headers),String.class).getStatusCode().value());
        assertEquals(200,put(path,Map.of("expectedVersion",0,"zoneId","UTC","generalCapacity",5,"reservedCapacity",2)));
        var q=service.resourceQuota(actor,actor.tenantId(),QuotaResourceKind.ROOM,room,LocalDate.parse("2030-02-14"));assertEquals(7,q.totalCapacity());
        assertEquals(409,put(path,Map.of("expectedVersion",q.version(),"zoneId","UTC","generalCapacity",6,"reservedCapacity",1)));
        assertEquals(200,put(path,Map.of("expectedVersion",q.version(),"zoneId","UTC","generalCapacity",6,"reservedCapacity",3)));
        var next=service.resourceQuota(actor,actor.tenantId(),QuotaResourceKind.ROOM,room,q.businessDate());assertEquals(q.id(),next.id());
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc().update("UPDATE resource_quota_bucket SET general_capacity=0,version=version+1 WHERE tenant_id=? AND id=?",actor.tenantId(),q.id()));
    }
    Consumable consumable(){return service.createConsumable(actor,actor.tenantId(),UUID.randomUUID(),department,"supply-01","Synthetic supply","piece",10);}
    ExamOrder order(){service.publishExamRule(actor,actor.tenantId(),exam,service.examItem(actor,actor.tenantId(),exam).version(),"Synthetic rule");return service.createExamOrder(actor,actor.tenantId(),UUID.randomUUID(),patient,List.of(new OrderItemInput(item,exam,List.of())));}
    List<OrderRuleExpectation> refs(ExamOrder order){return order.items().stream().map(i->new OrderRuleExpectation(i.id(),i.rule().id(),i.rule().digest())).toList();}
    Instant start(){return Instant.parse("2030-02-14T09:00:00Z");}
    List<ResourceVersion> versions(){return List.of(new ResourceVersion(CalendarResourceKind.ROOM,room,service.resourceCapacity(actor,actor.tenantId(),CalendarResourceKind.ROOM,room).version()));}
    List<ResourceUnitChoice> units(){return List.of(new ResourceUnitChoice(CalendarResourceKind.ROOM,room,room));}
    List<QuotaExpectation> quotas(Consumable supply){
        var r=service.putResourceQuota(actor,actor.tenantId(),QuotaResourceKind.ROOM,room,LocalDate.parse("2030-02-14"),"UTC",10,2,0);
        var c=service.putResourceQuota(actor,actor.tenantId(),QuotaResourceKind.CONSUMABLE,supply.id(),LocalDate.parse("2030-02-14"),"UTC",10,0,0);
        return List.of(new QuotaExpectation(r.id(),r.version()),new QuotaExpectation(c.id(),c.version()));
    }
    @Test void frozenRulesConsumablesAndConfigurationGateRollback(){
        UUID supplyId=UUID.randomUUID();var createBody=Map.of("id",supplyId,"departmentId",department,"code","supply-01","name","Synthetic supply","quantityUnit","piece","initialQuantity",10);
        assertEquals(201,http.exchange(base+"/consumables",HttpMethod.POST,new HttpEntity<>(createBody,headers),String.class).getStatusCode().value());
        assertEquals(409,http.exchange(base+"/consumables",HttpMethod.POST,new HttpEntity<>(createBody,headers),String.class).getStatusCode().value());
        assertEquals(200,http.exchange(base+"/consumables/"+supplyId,HttpMethod.GET,new HttpEntity<>(headers),String.class).getStatusCode().value());
        var supply=service.consumable(actor,actor.tenantId(),supplyId);service.replaceBookingPolicy(actor,actor.tenantId(),exam,5,rules(true));
        assertEquals(200,put("/exam-items/"+exam+"/consumables",Map.of("expectedVersion",6,"needs",List.of(new ConsumableNeed(supply.id(),2)))));
        var order=order();var quotas=quotas(supply);
        // Drafts cannot change the published definition consumed by A.
        service.replaceBookingPolicy(actor,actor.tenantId(),exam,7,rules(false));
        service.replaceExamConsumables(actor,actor.tenantId(),exam,8,List.of());
        jdbc().execute("CREATE TABLE IF NOT EXISTS config_probe(id uuid PRIMARY KEY)");
        assertThrows(IllegalStateException.class,()->service.withOrderBookingConfiguration(actor,actor.tenantId(),order.id(),1,refs(order),item,combo,List.of(),start(),versions(),units(),quotas,(sql,c)->{
            assertTrue(c.rules().cancellationAllowed());assertEquals(2,c.consumables().getFirst().quantity());assertEquals(2,c.quotaDefinitions().size());
            sql.update("INSERT INTO config_probe VALUES (?)",order.id());throw new IllegalStateException("synthetic rollback");}));
        assertEquals(0,jdbc().queryForObject("SELECT count(*) FROM config_probe WHERE id=?",Integer.class,order.id()));
        assertThrows(Conflict.class,()->service.withOrderBookingConfiguration(actor,actor.tenantId(),order.id(),1,refs(order),item,combo,List.of(),start(),versions(),units(),List.of(),(sql,c)->true));
        assertThrows(Conflict.class,()->service.withOrderBookingConfiguration(actor,actor.tenantId(),order.id(),1,refs(order),item,combo,List.of(),start(),versions(),List.of(new ResourceUnitChoice(CalendarResourceKind.ROOM,room,UUID.randomUUID())),quotas,(sql,c)->true));
    }
    @Test void policyDatesNoticesAndHistoricalCancellation(){
        service.replaceBookingPolicy(actor,actor.tenantId(),exam,5,rules(true));var o=order();var r=o.items().getFirst().rule();
        assertEquals(Boolean.TRUE,service.withOrderPolicyAction(actor,actor.tenantId(),o.id(),1,item,r.id(),r.digest(),BookingAction.BOOK,start(),(sql,p)->true));
        assertThrows(Conflict.class,()->service.withOrderPolicyAction(actor,actor.tenantId(),o.id(),1,item,r.id(),r.digest(),BookingAction.BOOK,Instant.parse("2030-02-15T09:00:00Z"),(sql,p)->true));
        assertThrows(Conflict.class,()->service.withOrderPolicyAction(actor,actor.tenantId(),o.id(),1,item,r.id(),r.digest(),BookingAction.CANCEL,Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS).plusSeconds(100),(sql,p)->true));
        assertThrows(Conflict.class,()->service.withOrderPolicyAction(actor,actor.tenantId(),o.id(),1,item,r.id(),r.digest(),BookingAction.RESCHEDULE_FROM,Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS).plusSeconds(100),(sql,p)->true));
        service.replaceBookingPolicy(actor,actor.tenantId(),exam,6,rules(false));service.publishExamRule(actor,actor.tenantId(),exam,7,"Disable for new orders");
        assertEquals(Boolean.TRUE,service.withOrderPolicyAction(actor,actor.tenantId(),o.id(),1,item,r.id(),r.digest(),BookingAction.CANCEL,start(),(sql,p)->true));
        assertThrows(Conflict.class,()->service.withOrderPolicyAction(actor,actor.tenantId(),o.id(),1,item,r.id(),r.digest(),BookingAction.BOOK,start(),(sql,p)->true));
    }
    @Test void missingConfigurationIsNotUnlimitedAndSupplyCannotBeReset(){
        var supply=consumable();
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc().update("UPDATE consumable_resource SET initial_quantity=100 WHERE tenant_id=? AND id=?",actor.tenantId(),supply.id()));
        var o=order();var r=o.items().getFirst().rule();
        assertThrows(Conflict.class,()->service.withOrderPolicyAction(actor,actor.tenantId(),o.id(),1,item,r.id(),r.digest(),BookingAction.BOOK,start(),(sql,p)->true));
        assertThrows(NotFound.class,()->service.replaceExamConsumables(actor,actor.tenantId(),exam,5,List.of(new ConsumableNeed(UUID.randomUUID(),2))));
    }
    @Test void configurationConcurrencyAndSqlFailureRollback() throws Exception{
        var old=service.resourceCapacity(actor,actor.tenantId(),CalendarResourceKind.ROOM,room);var pool=Executors.newFixedThreadPool(2);
        try{var gate=new CountDownLatch(1);Callable<Boolean> update=()->{gate.await();try{service.increaseResourceCapacity(actor,actor.tenantId(),CalendarResourceKind.ROOM,room,old.version(),3);return true;}catch(Conflict e){return false;}};
            var a=pool.submit(update);var b=pool.submit(update);gate.countDown();assertNotEquals(a.get(20,TimeUnit.SECONDS),b.get(20,TimeUnit.SECONDS));
        }finally{pool.shutdownNow();}
        jdbc().execute("CREATE OR REPLACE FUNCTION fail_config() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic config failure'; END $$");
        jdbc().execute("CREATE TRIGGER fail_config BEFORE INSERT ON exam_booking_policy FOR EACH ROW EXECUTE FUNCTION fail_config()");
        try{assertThrows(org.springframework.dao.DataAccessException.class,()->service.replaceBookingPolicy(actor,actor.tenantId(),exam,5,rules(true)));}
        finally{jdbc().execute("DROP TRIGGER fail_config ON exam_booking_policy");}
        assertEquals(5,service.examItem(actor,actor.tenantId(),exam).version());assertFalse(service.bookingPolicy(actor,actor.tenantId(),exam).configured());
    }
    @Test void tenantAndPatientCannotConfigure(){
        var p=service.createPatientAccount(actor,actor.tenantId(),patient,"patient-user",PASSWORD);
        var token=service.login(tenantKey,"patient-user",PASSWORD).token();var pa=service.authenticate(token);
        assertThrows(Denied.class,()->service.replaceBookingPolicy(pa,actor.tenantId(),exam,5,rules(true)));
        assertThrows(Denied.class,()->service.bookingPolicy(actor,UUID.randomUUID(),exam));
        var ph=new HttpHeaders();ph.setBearerAuth(token);
        assertEquals(403,http.exchange(base+"/resources/ROOM/"+room+"/capacity",HttpMethod.GET,new HttpEntity<>(ph),String.class).getStatusCode().value());
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc().update("INSERT INTO exam_consumable_need VALUES (?,?,?,?)",actor.tenantId(),exam,UUID.randomUUID(),1));
    }
}
