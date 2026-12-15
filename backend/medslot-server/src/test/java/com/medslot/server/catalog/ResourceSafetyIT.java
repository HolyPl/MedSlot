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
class ResourceSafetyIT {
    static final String SCHEMA = "safety_" + UUID.randomUUID().toString().replace("-", "");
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
    UUID itemId;
    UUID resourceId,departmentId,staffId;
    @BeforeEach void setup(){
        var t=service.bootstrap("cal-"+UUID.randomUUID(),"Demo","admin",PASSWORD);
        token=service.login(t.key(),"admin",PASSWORD).token();headers.setBearerAuth(token);actor=service.authenticate(token);
        departmentId=service.createDepartment(actor,t.id(),"imaging","Demo").id();
        resourceId=service.createEquipment(actor,t.id(),departmentId,"eq-01","Device","ct").id();
        path="/api/tenants/"+t.id()+"/resources/EQUIPMENT/"+resourceId+"/calendar/2026-12-12";
    }
    Map<String,String> window(String a,String b){return Map.of("start",a,"end",b);}
    Map<String,Object> body(long v){return Map.of("expectedVersion",v,"zoneId","Asia/Shanghai",
        "openWindows",List.of(window("2026-12-12T01:00:00Z","2026-12-12T09:00:00Z")),
        "breaks",List.of(window("2026-12-12T04:00:00Z","2026-12-12T05:00:00Z")));}
    int put(Object body){return http.exchange(path,HttpMethod.PUT,new HttpEntity<>(body,headers),String.class).getStatusCode().value();}
    Map<?,?> read(){var r=http.exchange(path,HttpMethod.GET,new HttpEntity<>(headers),Map.class);assertEquals(200,r.getStatusCode().value());return r.getBody();}
    String base(){return "/api/tenants/"+actor.tenantId()+"/resources/EQUIPMENT/"+resourceId;}
    int status(long v,String next){return http.exchange(base()+"/operating-status",HttpMethod.PUT,new HttpEntity<>(Map.of("expectedVersion",v,"status",next),headers),String.class).getStatusCode().value();}
    Map<?,?> safety(){var r=http.exchange(base()+"/safety",HttpMethod.GET,new HttpEntity<>(headers),Map.class);assertEquals(200,r.getStatusCode().value());return r.getBody();}
    IdentityService.AllocationResource request(long v,String start,String end){
        return new IdentityService.AllocationResource(IdentityService.CalendarResourceKind.EQUIPMENT,resourceId,v,java.time.Instant.parse(start),java.time.Instant.parse(end));
    }
    int maintenance(long v,List<?> windows){
        return http.exchange(base()+"/maintenance",HttpMethod.PUT,new HttpEntity<>(Map.of("expectedVersion",v,"windows",windows),headers),String.class).getStatusCode().value();
    }
    Map<String,Object> maintenanceWindow(UUID id,String a,String b){return Map.of("id",id,"start",a,"end",b,"reason","Synthetic maintenance");}
    @Test void statusRecoveryAndCalendarGuard(){
        assertEquals("AVAILABLE",safety().get("status"));
        assertEquals(200,put(body(1)));
        var request=request(2,"2026-12-12T02:00:00Z","2026-12-12T03:00:00Z");
        assertEquals("ok",service.withAssignableResources(actor,actor.tenantId(),List.of(request),sql->"ok"));
        assertThrows(IdentityService.Conflict.class,()->service.withAssignableResources(actor,actor.tenantId(),
            List.of(request(2,"2026-12-12T04:30:00Z","2026-12-12T05:30:00Z")),sql->"bad"));
        assertEquals(200,status(2,"UNAVAILABLE"));
        assertThrows(IdentityService.Conflict.class,()->service.withAssignableResources(actor,actor.tenantId(),List.of(request),sql->"bad"));
        assertEquals(409,status(3,"AVAILABLE"));
        assertEquals(200,status(3,"RECOVERY_PENDING"));assertEquals(200,status(4,"AVAILABLE"));
        assertEquals(409,status(2,"UNAVAILABLE"));
        assertEquals(400,status(5,"UNKNOWN"));
    }
    @Test void maintenanceHalfOpenAndAtomicWrite(){
        assertEquals(200,put(body(1)));
        UUID window=UUID.randomUUID();
        assertEquals(200,maintenance(2,List.of(maintenanceWindow(window,"2026-12-12T02:00:00Z","2026-12-12T03:00:00Z"))));
        jdbc().execute("CREATE TABLE IF NOT EXISTS guard_probe(id uuid PRIMARY KEY, resource_id uuid NOT NULL)");
        assertThrows(IdentityService.Conflict.class,()->service.withAssignableResources(actor,actor.tenantId(),
            List.of(request(3,"2026-12-12T02:30:00Z","2026-12-12T03:30:00Z")),
            sql->{sql.update("INSERT INTO guard_probe VALUES (?,?)",UUID.randomUUID(),resourceId);return true;}));
        assertEquals(0,jdbc().queryForObject("SELECT count(*) FROM guard_probe WHERE resource_id=?",Integer.class,resourceId));
        assertEquals(true,service.withAssignableResources(actor,actor.tenantId(),
            List.of(request(3,"2026-12-12T03:00:00Z","2026-12-12T04:00:00Z")),
            sql->{sql.update("INSERT INTO guard_probe VALUES (?,?)",UUID.randomUUID(),resourceId);return true;}));
        assertThrows(IllegalStateException.class,()->service.withAssignableResources(actor,actor.tenantId(),
            List.of(request(3,"2026-12-12T03:00:00Z","2026-12-12T04:00:00Z")),
            sql->{sql.update("INSERT INTO guard_probe VALUES (?,?)",UUID.randomUUID(),resourceId);throw new IllegalStateException("synthetic");}));
        assertEquals(1,jdbc().queryForObject("SELECT count(*) FROM guard_probe WHERE resource_id=?",Integer.class,resourceId));
        var before=safety();
        jdbc().execute("CREATE FUNCTION fail_maintenance() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic'; END $$");
        jdbc().execute("CREATE TRIGGER fail_maintenance AFTER DELETE ON resource_maintenance FOR EACH ROW EXECUTE FUNCTION fail_maintenance()");
        try{assertEquals(500,maintenance(3,List.of()));}finally{jdbc().execute("DROP TRIGGER fail_maintenance ON resource_maintenance");jdbc().execute("DROP FUNCTION fail_maintenance()");}
        assertEquals(before,safety());
        assertEquals(200,maintenance(3,List.of()));
    }
    @Test void shutdownAndAllocationSerialize() throws Exception{
        assertEquals(200,put(body(1)));
        jdbc().execute("CREATE TABLE IF NOT EXISTS guard_probe(id uuid PRIMARY KEY, resource_id uuid NOT NULL)");
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)){
            var allocation=pool.submit(()->service.withAssignableResources(actor,actor.tenantId(),
                List.of(request(2,"2026-12-12T02:00:00Z","2026-12-12T03:00:00Z")),sql->{
                    entered.countDown();try{if(!release.await(10,TimeUnit.SECONDS))throw new IllegalStateException("timeout");}
                    catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException(e);}
                    sql.update("INSERT INTO guard_probe VALUES (?,?)",UUID.randomUUID(),resourceId);return true;}));
            assertTrue(entered.await(10,TimeUnit.SECONDS));
            var shutdown=pool.submit(()->status(2,"UNAVAILABLE"));
            assertThrows(TimeoutException.class,()->shutdown.get(200,TimeUnit.MILLISECONDS));
            release.countDown();assertTrue(allocation.get(10,TimeUnit.SECONDS));assertEquals(200,shutdown.get(10,TimeUnit.SECONDS));
        }finally{release.countDown();}
        assertEquals(1,jdbc().queryForObject("SELECT count(*) FROM guard_probe WHERE resource_id=?",Integer.class,resourceId));
        assertThrows(IdentityService.Conflict.class,()->service.withAssignableResources(actor,actor.tenantId(),
            List.of(request(3,"2026-12-12T02:00:00Z","2026-12-12T03:00:00Z")),sql->true));
    }
    @Test void invalidForeignAndRevoked(){
        UUID id=UUID.randomUUID();
        assertEquals(400,maintenance(1,List.of(maintenanceWindow(id,"2026-12-12T03:00:00Z","2026-12-12T02:00:00Z"))));
        var other=service.bootstrap("foreign-safety","Other","admin",PASSWORD);
        var original=actor;var foreign=service.authenticate(service.login(other.key(),"admin",PASSWORD).token());
        assertThrows(IdentityService.Denied.class,()->service.resourceSafety(foreign,original.tenantId(),IdentityService.CalendarResourceKind.EQUIPMENT,resourceId));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc().update(
            "INSERT INTO resource_maintenance(id,tenant_id,resource_kind,resource_id,starts_at,ends_at,reason) VALUES (?,?,'EQUIPMENT',?,now(),now()+interval '1 hour','synthetic')",
            id,other.id(),resourceId));
        service.logout(token);assertEquals(401,status(1,"UNAVAILABLE"));
        assertThrows(IdentityService.Denied.class,()->service.withAssignableResources(actor,actor.tenantId(),
            List.of(request(1,"2026-12-12T02:00:00Z","2026-12-12T03:00:00Z")),sql->true));
    }
    @Test void allResourcesPassBeforeAnySideEffect(){
        assertEquals(200,put(body(1)));
        var room=service.createRoom(actor,actor.tenantId(),departmentId,"safety-room","Room");
        var roomRequest=new IdentityService.AllocationResource(IdentityService.CalendarResourceKind.ROOM,room.id(),1,
            java.time.Instant.parse("2026-12-12T02:00:00Z"),java.time.Instant.parse("2026-12-12T03:00:00Z"));
        var called=new java.util.concurrent.atomic.AtomicBoolean();
        assertThrows(IdentityService.Conflict.class,()->service.withAssignableResources(actor,actor.tenantId(),
            List.of(request(2,"2026-12-12T02:00:00Z","2026-12-12T03:00:00Z"),roomRequest),
            sql->{called.set(true);return true;}));
        assertFalse(called.get());
        var staff=service.createStaff(actor,actor.tenantId(),departmentId,"safety-staff","Staff");
        var sr=service.createStaffResource(actor,actor.tenantId(),departmentId,staff.id(),IdentityService.StaffResourceKind.TECHNICIAN);
        jdbc().update("UPDATE staff_member SET active=false WHERE id=?",staff.id());
        var staffRequest=new IdentityService.AllocationResource(IdentityService.CalendarResourceKind.STAFF,sr.id(),2,
            roomRequest.start(),roomRequest.end());
        assertThrows(IdentityService.Conflict.class,()->service.withAssignableResources(actor,actor.tenantId(),
            List.of(staffRequest),sql->{called.set(true);return true;}));
        assertFalse(called.get());
    }
}
