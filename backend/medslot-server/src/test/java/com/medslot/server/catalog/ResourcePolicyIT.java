package com.medslot.server.catalog;

import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("identity")
class ResourcePolicyIT {
    static final String SCHEMA = "policy_" + UUID.randomUUID().toString().replace("-", "");
    static final String PASSWORD = "Synthetic-password-91";
    @Autowired IdentityService service;
    @Autowired TestRestTemplate http;
    HttpHeaders headers = new HttpHeaders();
    String path;
    String token;
    IdentityService.Actor actor;


    @DynamicPropertySource static void props(DynamicPropertyRegistry r) {
        r.add("medslot.db.schema", () -> SCHEMA);
    }
    static JdbcTemplate jdbc() {
        var ds = DatabaseMigrations.environmentDataSource();
        ds.setCurrentSchema(SCHEMA + ",public");
        return new JdbcTemplate(ds);
    }

    @AfterAll static void clean() {jdbc().execute("DROP SCHEMA "+SCHEMA+" CASCADE");}
    UUID examId,e1,e2,s1,s2,p1,p2,room,dept,combination;
    @BeforeEach void setup(){
        var t=service.bootstrap("policy-"+UUID.randomUUID(),"Demo","admin",PASSWORD);
        token=service.login(t.key(),"admin",PASSWORD).token();headers.setBearerAuth(token);actor=service.authenticate(token);
        dept=service.createDepartment(actor,t.id(),"imaging","Demo").id();
        examId=service.createExamItem(actor,t.id(),"ct-01","Demo","imaging","").id();
        e1=service.createEquipment(actor,t.id(),dept,"eq-01","Same name","ct").id();
        e2=service.createEquipment(actor,t.id(),dept,"eq-02","Same name","mri").id();
        service.replaceEquipmentCapabilities(actor,t.id(),dept,e1,1,List.of("ct"));
        service.replaceEquipmentCapabilities(actor,t.id(),dept,e2,1,List.of("ct"));
        p1=service.createStaff(actor,t.id(),dept,"staff-01","Staff").id();
        p2=service.createStaff(actor,t.id(),dept,"staff-02","Staff").id();
        s1=service.createStaffResource(actor,t.id(),dept,p1,IdentityService.StaffResourceKind.TECHNICIAN).id();
        s2=service.createStaffResource(actor,t.id(),dept,p2,IdentityService.StaffResourceKind.TECHNICIAN).id();
        service.replaceStaffQualifications(actor,t.id(),dept,p1,1,List.of(examId),List.of(e1,e2));
        service.replaceStaffQualifications(actor,t.id(),dept,p2,1,List.of(examId),List.of(e1,e2));
        room=service.createRoom(actor,t.id(),dept,"room-01","Room").id();
        service.replaceRoomExamItems(actor,t.id(),dept,room,1,List.of(examId));
        service.replaceRoomEquipment(actor,t.id(),dept,room,2,List.of(e1,e2));
        service.replaceExamResourceRequirements(actor,t.id(),examId,1,1,List.of(new IdentityService.EquipmentNeed("ct",1)),
            List.of(new IdentityService.StaffNeed(IdentityService.StaffResourceKind.TECHNICIAN,1)));
        service.editExamItemDuration(actor,t.id(),examId,1800,2);
        var offsets=new ArrayList<IdentityService.OccupationOffset>();
        for(var kind:IdentityService.OccupationResourceKind.values())offsets.add(new IdentityService.OccupationOffset(kind,
            kind==IdentityService.OccupationResourceKind.EQUIPMENT || kind==IdentityService.OccupationResourceKind.ROOM?300:0,
            kind==IdentityService.OccupationResourceKind.EQUIPMENT || kind==IdentityService.OccupationResourceKind.ROOM?600:0));
        service.replaceExamOccupationOffsets(actor,t.id(),examId,3,offsets);
        var opening=List.of(new IdentityService.CalendarWindow(java.time.Instant.parse("2026-12-12T08:00:00Z"),java.time.Instant.parse("2026-12-12T18:00:00Z")));
        for(var kind:IdentityService.CalendarResourceKind.values()){
            var ids=switch(kind){case EQUIPMENT->List.of(e1,e2);case STAFF->List.of(s1,s2);case ROOM->List.of(room);};
            for(var id:ids)service.replaceResourceCalendar(actor,t.id(),kind,id,java.time.LocalDate.parse("2026-12-12"),
                service.resourceSafety(actor,t.id(),kind,id).version(),"UTC",opening,List.of());
        }
        combination=UUID.randomUUID();
        path="/api/tenants/"+t.id()+"/exam-items/"+examId+"/resource-policy";
    }
    Map<String,Object> combo(UUID eq,UUID staff){return Map.of("id",combination,"equipmentIds",List.of(eq),"staffResourceIds",List.of(staff),"roomIds",List.of(room));}
    Map<String,Object> substitute(String kind,UUID from,UUID to){return Map.of("combinationId",combination,"resourceKind",kind,"sourceId",from,"targetId",to);}
    Map<String,Object> body(long v){return Map.of("expectedVersion",v,"combinations",List.of(combo(e1,s1)),
        "substitutions",List.of(substitute("EQUIPMENT",e1,e2),substitute("STAFF",s1,s2)));}
    int put(Object body){return http.exchange(path,HttpMethod.PUT,new HttpEntity<>(body,headers),String.class).getStatusCode().value();}
    Map<?,?> read(){var r=http.exchange(path,HttpMethod.GET,new HttpEntity<>(headers),Map.class);assertEquals(200,r.getStatusCode().value());return r.getBody();}
    @Test void policyRoundTrip(){
        assertEquals(false,read().get("configured"));assertEquals(200,put(body(4)));
        assertEquals(5,read().get("version"));assertEquals(2,((List<?>)read().get("substitutions")).size());
        assertEquals(409,put(body(4)));
        assertEquals(200,put(Map.of("expectedVersion",5,"combinations",List.of(),"substitutions",List.of())));
        assertEquals(List.of(),read().get("combinations"));
        assertThrows(IdentityService.NotFound.class,()->service.withLegalResourceCombination(actor,actor.tenantId(),examId,6,combination,
            List.of(),java.time.Instant.parse("2026-12-12T09:00:00Z"),versions(e1,s1),(sql,s)->true));
    }
    List<IdentityService.ResourceVersion> versions(UUID eq,UUID staff){
        return List.of(
            new IdentityService.ResourceVersion(IdentityService.CalendarResourceKind.EQUIPMENT,eq,service.resourceSafety(actor,actor.tenantId(),IdentityService.CalendarResourceKind.EQUIPMENT,eq).version()),
            new IdentityService.ResourceVersion(IdentityService.CalendarResourceKind.STAFF,staff,service.resourceSafety(actor,actor.tenantId(),IdentityService.CalendarResourceKind.STAFF,staff).version()),
            new IdentityService.ResourceVersion(IdentityService.CalendarResourceKind.ROOM,room,service.resourceSafety(actor,actor.tenantId(),IdentityService.CalendarResourceKind.ROOM,room).version()));
    }
    List<IdentityService.ResourceSubstitution> replacements(){
        return List.of(new IdentityService.ResourceSubstitution(combination,IdentityService.CalendarResourceKind.EQUIPMENT,e1,e2),
            new IdentityService.ResourceSubstitution(combination,IdentityService.CalendarResourceKind.STAFF,s1,s2));
    }
    @Test void substitutesUnderCurrentRulesAndCompilesExactOccupations(){
        assertEquals(200,put(body(4)));
        jdbc().execute("CREATE TABLE IF NOT EXISTS policy_probe(id uuid PRIMARY KEY,exam_id uuid NOT NULL)");
        var start=java.time.Instant.parse("2026-12-12T09:00:00Z");
        assertEquals(true,service.withLegalResourceCombination(actor,actor.tenantId(),examId,5,combination,replacements(),start,versions(e2,s2),(sql,selection)->{
            assertEquals(start,selection.patientOccupation().start());
            assertEquals(java.time.Instant.parse("2026-12-12T09:30:00Z"),selection.patientOccupation().end());
            assertTrue(selection.resources().stream().anyMatch(r->r.resourceId().equals(e2) &&
                r.start().equals(java.time.Instant.parse("2026-12-12T08:55:00Z")) && r.end().equals(java.time.Instant.parse("2026-12-12T09:40:00Z"))));
            assertFalse(selection.resources().stream().anyMatch(r->r.resourceId().equals(e1) || r.resourceId().equals(s1)));
            sql.update("INSERT INTO policy_probe VALUES (?,?)",UUID.randomUUID(),examId);return true;
        }));
        assertThrows(IllegalStateException.class,()->service.withLegalResourceCombination(actor,actor.tenantId(),examId,5,combination,
            replacements(),start,versions(e2,s2),(sql,selection)->{
                sql.update("INSERT INTO policy_probe VALUES (?,?)",UUID.randomUUID(),examId);throw new IllegalStateException("synthetic");}));
        assertEquals(1,jdbc().queryForObject("SELECT count(*) FROM policy_probe WHERE exam_id=?",Integer.class,examId));
        assertThrows(IdentityService.Conflict.class,()->service.withLegalResourceCombination(actor,actor.tenantId(),examId,5,combination,
            List.of(new IdentityService.ResourceSubstitution(combination,IdentityService.CalendarResourceKind.EQUIPMENT,e2,e1)),start,versions(e1,s1),(sql,s)->true));
        var stale=versions(e2,s2);
        long before=service.resourceSafety(actor,actor.tenantId(),IdentityService.CalendarResourceKind.EQUIPMENT,e2).version();
        service.setResourceOperatingStatus(actor,actor.tenantId(),IdentityService.CalendarResourceKind.EQUIPMENT,e2,before,IdentityService.ResourceOperatingStatus.UNAVAILABLE);
        assertThrows(IdentityService.Conflict.class,()->service.withLegalResourceCombination(actor,actor.tenantId(),examId,5,combination,replacements(),start,stale,(sql,s)->true));
        assertThrows(IdentityService.Conflict.class,()->service.withLegalResourceCombination(actor,actor.tenantId(),examId,5,combination,replacements(),start,versions(e2,s2),(sql,s)->true));
    }
    @Test void quantitiesUseDistinctUnitsAndAugmentCapabilityMatching(){
        service.replaceEquipmentCapabilities(actor,actor.tenantId(),dept,e1,3,List.of("ct","mri"));
        service.replaceExamResourceRequirements(actor,actor.tenantId(),examId,4,1,
            List.of(new IdentityService.EquipmentNeed("ct",1),new IdentityService.EquipmentNeed("mri",1)),
            List.of(new IdentityService.StaffNeed(IdentityService.StaffResourceKind.TECHNICIAN,1)));
        var both=Map.of("id",combination,"equipmentIds",List.of(e1,e2),"staffResourceIds",List.of(s1),"roomIds",List.of(room));
        assertEquals(200,put(Map.of("expectedVersion",5,"combinations",List.of(both),"substitutions",List.of())));
        assertEquals(409,put(Map.of("expectedVersion",6,"combinations",List.of(combo(e1,s1)),"substitutions",List.of())));
        service.replaceEquipmentCapabilities(actor,actor.tenantId(),dept,e1,4,List.of("ct"));
        assertEquals(409,put(Map.of("expectedVersion",6,"combinations",List.of(both),"substitutions",List.of())));
        assertEquals(6,read().get("version"));
    }
    @Test void changedQualificationAndRoomCompatibilityInvalidateSubstitution(){
        service.replaceRoomEquipment(actor,actor.tenantId(),dept,room,4,List.of(e1));
        assertEquals(409,put(body(4)));
        service.replaceRoomEquipment(actor,actor.tenantId(),dept,room,5,List.of(e1,e2));
        assertEquals(200,put(body(4)));
        service.replaceStaffQualifications(actor,actor.tenantId(),dept,p2,3,List.of(examId),List.of(e1));
        var called=new java.util.concurrent.atomic.AtomicBoolean();
        assertThrows(IdentityService.Conflict.class,()->service.withLegalResourceCombination(actor,actor.tenantId(),examId,5,combination,replacements(),
            java.time.Instant.parse("2026-12-12T09:00:00Z"),versions(e2,s2),(sql,s)->{called.set(true);return true;}));
        assertFalse(called.get());
    }
    @Test void concurrencyAndPolicyRollback() throws Exception{
        var start=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)){
            var a=pool.submit(()->{start.await();return put(body(4));});
            var b=pool.submit(()->{start.await();return put(body(4));});
            start.countDown();assertEquals(Set.of(200,409),Set.of(a.get(20,TimeUnit.SECONDS),b.get(20,TimeUnit.SECONDS)));
        }
        var before=read();
        jdbc().execute("CREATE FUNCTION fail_policy() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic'; END $$");
        jdbc().execute("CREATE TRIGGER fail_policy AFTER INSERT ON exam_policy_substitution FOR EACH ROW EXECUTE FUNCTION fail_policy()");
        try{assertEquals(500,put(body(5)));}finally{jdbc().execute("DROP TRIGGER fail_policy ON exam_policy_substitution");jdbc().execute("DROP FUNCTION fail_policy()");}
        assertEquals(before,read());
    }
    @Test void validationIsolationAndPermissions(){
        var duplicate=new HashMap<>(body(4));duplicate.put("combinations",List.of(combo(e1,s1),combo(e1,s1)));
        assertEquals(400,put(duplicate));
        var fractional=new HashMap<>(body(4));fractional.put("expectedVersion",4.5);assertEquals(400,put(fractional));
        var extra=new HashMap<>(body(4));extra.put("extra",true);assertEquals(400,put(extra));
        var self=new HashMap<>(body(4));self.put("substitutions",List.of(substitute("EQUIPMENT",e1,e1)));assertEquals(400,put(self));
        var wrongKind=new HashMap<>(body(4));wrongKind.put("substitutions",List.of(substitute("ROOM",room,UUID.randomUUID())));assertEquals(400,put(wrongKind));
        var foreign=service.bootstrap("foreign-policy","Other","admin",PASSWORD);
        var other=service.authenticate(service.login(foreign.key(),"admin",PASSWORD).token());
        var otherDept=service.createDepartment(other,foreign.id(),"imaging","Other");
        var otherEq=service.createEquipment(other,foreign.id(),otherDept.id(),"eq-01","Same name","ct");
        var unknown=new HashMap<>(body(4));unknown.put("combinations",List.of(combo(otherEq.id(),s1)));assertEquals(404,put(unknown));
        var original=path;path=path.replace(actor.tenantId().toString(),foreign.id().toString());assertEquals(403,put(body(4)));path=original;
        assertEquals(200,put(body(4)));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc().update(
            "INSERT INTO exam_combination_equipment VALUES (?,?,?,?)",actor.tenantId(),examId,combination,otherEq.id()));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc().update(
            "INSERT INTO exam_policy_substitution(tenant_id,exam_item_id,combination_id,resource_kind,source_id,target_id) VALUES (?,?,?,'EQUIPMENT',?,?)",
            actor.tenantId(),examId,combination,e1,otherEq.id()));
        service.createStaffAccount(actor,actor.tenantId(),p1,"policy-staff",PASSWORD);
        var staffToken=service.login(service.tenant(actor,actor.tenantId()).key(),"policy-staff",PASSWORD).token();
        headers.setBearerAuth(staffToken);assertEquals(403,put(body(5)));
        assertEquals(403,http.exchange(path,HttpMethod.GET,new HttpEntity<>(headers),String.class).getStatusCode().value());
        headers.setBearerAuth(token);service.logout(token);assertEquals(401,put(body(5)));
        assertThrows(IdentityService.Denied.class,()->service.resourcePolicy(actor,actor.tenantId(),examId));
    }
    @Test void unconfiguredTimingCannotAcquireResources(){
        assertEquals(200,put(body(4)));
        jdbc().update("UPDATE exam_item SET service_duration_seconds=null,version=version+1 WHERE id=?",examId);
        var called=new java.util.concurrent.atomic.AtomicBoolean();
        assertThrows(IdentityService.Conflict.class,()->service.withLegalResourceCombination(actor,actor.tenantId(),examId,6,combination,
            List.of(),java.time.Instant.parse("2026-12-12T09:00:00Z"),versions(e1,s1),(sql,s)->{called.set(true);return true;}));
        assertFalse(called.get());
    }
}
