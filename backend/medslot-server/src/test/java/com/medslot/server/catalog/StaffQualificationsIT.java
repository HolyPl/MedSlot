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
class StaffQualificationsIT {
    static final String SCHEMA = "qual_" + UUID.randomUUID().toString().replace("-", "");
    static final String PASSWORD = "Synthetic-password-91";
    @Autowired IdentityService service;
    @Autowired TestRestTemplate http;
    HttpHeaders headers = new HttpHeaders();
    String path;
    String token;
    IdentityService.Actor actor;
    IdentityService.StaffMember staff;

    @DynamicPropertySource static void props(DynamicPropertyRegistry r) {
        r.add("medslot.db.schema", () -> SCHEMA);
    }
    static JdbcTemplate jdbc() {
        var ds = DatabaseMigrations.environmentDataSource();
        ds.setCurrentSchema(SCHEMA + ",public");
        return new JdbcTemplate(ds);
    }
    @AfterAll static void clean() { jdbc().execute("DROP SCHEMA " + SCHEMA + " CASCADE"); }

    UUID examId,equipmentId,resourceId;
    @BeforeEach void setup() {
        var tenant=service.bootstrap("qual-"+UUID.randomUUID(),"Demo","admin",PASSWORD);
        token=service.login(tenant.key(),"admin",PASSWORD).token();actor=service.authenticate(token);headers.setBearerAuth(token);
        var dept=service.createDepartment(actor,tenant.id(),"imaging","Demo");
        staff=service.createStaff(actor,tenant.id(),dept.id(),"staff-01","Demo");
        resourceId=service.createStaffResource(actor,tenant.id(),dept.id(),staff.id(),IdentityService.StaffResourceKind.TECHNICIAN).id();
        examId=service.createExamItem(actor,tenant.id(),"ct-01","CT","imaging","").id();
        equipmentId=service.createEquipment(actor,tenant.id(),dept.id(),"eq-01","Device","ct").id();
        path="/api/tenants/"+tenant.id()+"/departments/"+dept.id()+"/staff/"+staff.id()+"/resource/qualifications";
    }
    int put(long v,List<UUID> exams,List<UUID> equipment){
        return http.exchange(path,HttpMethod.PUT,new HttpEntity<>(Map.of("expectedVersion",v,"examItemIds",exams,"equipmentIds",equipment),headers),String.class).getStatusCode().value();
    }
    Map<?,?> read(){
        var r=http.exchange(path,HttpMethod.GET,new HttpEntity<>(headers),Map.class);
        assertEquals(200,r.getStatusCode().value());return r.getBody();
    }
    @Test void atomicSetsAndSharedVersion(){
        assertEquals(true,read().get("assignable"));
        assertEquals(List.of(),read().get("examItemIds"));
        assertEquals(400,put(0,List.of(),List.of()));
        for(var body:List.of(Map.of("expectedVersion",1.5,"examItemIds",List.of(),"equipmentIds",List.of()),
            Map.of("expectedVersion",1,"examItemIds",List.of()),Map.of("expectedVersion",1,"examItemIds",List.of(),"equipmentIds",List.of(),"extra",true))){
            assertEquals(400,http.exchange(path,HttpMethod.PUT,new HttpEntity<>(body,headers),String.class).getStatusCode().value());
        }
        assertEquals(400,put(1,List.of(examId,examId),List.of()));
        assertEquals(404,put(1,List.of(examId),List.of(UUID.randomUUID())));
        assertEquals(1,read().get("version"));assertEquals(List.of(),read().get("examItemIds"));
        assertEquals(200,put(1,List.of(examId),List.of(equipmentId)));
        assertEquals(List.of(examId.toString()),read().get("examItemIds"));
        assertEquals(List.of(equipmentId.toString()),read().get("equipmentIds"));
        assertEquals(409,put(1,List.of(),List.of()));
        service.editStaffResource(actor,actor.tenantId(),staff.departmentId(),staff.id(),IdentityService.StaffResourceKind.DOCTOR,2);
        assertEquals(409,put(2,List.of(),List.of()));
        assertEquals(200,put(3,List.of(),List.of()));
        assertEquals(List.of(),read().get("equipmentIds"));
    }
    @Test void permissionsAndForeignTargets(){
        var foreign=service.bootstrap("foreign-qual","Foreign","admin",PASSWORD);
        var other=service.authenticate(service.login(foreign.key(),"admin",PASSWORD).token());
        var item=service.createExamItem(other,foreign.id(),"ct-01","CT","imaging","");
        assertEquals(404,put(1,List.of(item.id()),List.of()));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc().update(
            "INSERT INTO staff_exam_qualification VALUES (?,?,?)",actor.tenantId(),resourceId,item.id()));
        var original=path;path=path.replace(actor.tenantId().toString(),foreign.id().toString());
        assertEquals(403,put(1,List.of(),List.of()));path=original;
        var account=service.createStaffAccount(actor,actor.tenantId(),staff.id(),"tech",PASSWORD);
        var tech=service.login(service.tenant(actor,actor.tenantId()).key(),"tech",PASSWORD).token();
        headers.setBearerAuth(tech);assertEquals(403,put(1,List.of(),List.of()));
        headers.setBearerAuth(token);
        service.logout(token);assertEquals(401,put(1,List.of(),List.of()));
        assertThrows(IdentityService.Denied.class,()->service.replaceStaffQualifications(actor,actor.tenantId(),staff.departmentId(),staff.id(),1,List.of(),List.of()));
    }
    @Test void concurrencyAndSecondSetFailure() throws Exception {
        var start=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)){
            var a=pool.submit(()->{start.await();return put(1,List.of(examId),List.of(equipmentId));});
            var b=pool.submit(()->{start.await();return put(1,List.of(),List.of());});
            start.countDown();int first=a.get(15,TimeUnit.SECONDS);
            assertEquals(Set.of(200,409),Set.of(first,b.get(15,TimeUnit.SECONDS)));
            assertEquals(first==200?List.of(examId.toString()):List.of(),read().get("examItemIds"));
            assertEquals(first==200?List.of(equipmentId.toString()):List.of(),read().get("equipmentIds"));
        }
        assertEquals(200,put(2,List.of(examId),List.of(equipmentId)));var before=read();
        jdbc().execute("CREATE FUNCTION fail_qualification() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic'; END $$");
        jdbc().execute("CREATE TRIGGER fail_qualification AFTER DELETE ON staff_equipment_qualification FOR EACH ROW EXECUTE FUNCTION fail_qualification()");
        try{assertEquals(500,put(3,List.of(),List.of()));}finally{
            jdbc().execute("DROP TRIGGER fail_qualification ON staff_equipment_qualification");jdbc().execute("DROP FUNCTION fail_qualification()");
        }
        assertEquals(before,read());
    }
}
