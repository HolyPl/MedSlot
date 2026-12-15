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
class ResourceCalendarIT {
    static final String SCHEMA = "calendar_" + UUID.randomUUID().toString().replace("-", "");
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
    @Test void fullDayAndRestValidation(){
        assertEquals(false,read().get("configured"));assertEquals(200,put(body(1)));var r=read();
        assertEquals(2,((List<?>)r.get("workingWindows")).size());assertEquals(2,r.get("version"));
        assertEquals(409,put(body(1)));
        var outside=new HashMap<>(body(2));outside.put("breaks",List.of(window("2026-12-12T00:00:00Z","2026-12-12T02:00:00Z")));
        assertEquals(400,put(outside));
        var overlap=new HashMap<>(body(2));overlap.put("openWindows",List.of(window("2026-12-12T01:00:00Z","2026-12-12T03:00:00Z"),window("2026-12-12T02:00:00Z","2026-12-12T04:00:00Z")));
        assertEquals(400,put(overlap));
        var closed=Map.of("expectedVersion",2,"zoneId","Asia/Shanghai","openWindows",List.of(),"breaks",List.of());
        assertEquals(200,put(closed));assertEquals(true,read().get("configured"));assertEquals(List.of(),read().get("workingWindows"));
        var precise=Map.of("expectedVersion",3,"zoneId","Asia/Shanghai","openWindows",
            List.of(window("2026-12-12T01:00:00.123456Z","2026-12-12T02:00:00Z")),"breaks",List.of());
        assertEquals(200,put(precise));
        assertTrue(read().get("openWindows").toString().contains("123456"));
        var moved=new HashMap<>(precise);moved.put("expectedVersion",4);moved.put("zoneId","UTC");
        assertEquals(409,put(moved));
    }
    @Test void dstAndMicroseconds(){
        path=path.replace("2026-12-12","2026-03-08");
        var dst=Map.of("expectedVersion",1,"zoneId","America/New_York",
            "openWindows",List.of(window("2026-03-08T05:00:00Z","2026-03-09T04:00:00Z")),"breaks",List.of());
        assertEquals(200,put(dst));assertEquals(1,((List<?>)read().get("workingWindows")).size());
        var invalid=new HashMap<>(dst);invalid.put("expectedVersion",2);
        invalid.put("openWindows",List.of(window("2026-03-08T05:00:00.000000001Z","2026-03-09T04:00:00Z")));
        assertEquals(400,put(invalid));
        invalid.put("openWindows",List.of(window("2026-03-08T05:00:00Z","2026-03-09T05:00:00Z")));
        assertEquals(400,put(invalid));
        var fall=Map.of("expectedVersion",2,"zoneId","America/New_York",
            "openWindows",List.of(window("2026-11-01T04:00:00Z","2026-11-02T05:00:00Z")),"breaks",List.of());
        path=path.replace("2026-03-08","2026-11-01");
        assertEquals(200,put(fall));
    }
    @Test void roomStaffAndPermissions(){
        var room=service.createRoom(actor,actor.tenantId(),departmentId,"room-01","Room");
        path=path.replace("/EQUIPMENT/"+resourceId,"/ROOM/"+room.id());assertEquals(200,put(body(1)));
        var staff=service.createStaff(actor,actor.tenantId(),departmentId,"staff-01","Staff");
        var resource=service.createStaffResource(actor,actor.tenantId(),departmentId,staff.id(),IdentityService.StaffResourceKind.TECHNICIAN);
        path=path.replace("/ROOM/"+room.id(),"/STAFF/"+resource.id());assertEquals(200,put(body(1)));
        jdbc().update("UPDATE staff_member SET active=false WHERE id=?",staff.id());
        assertEquals(409,put(body(3)));assertEquals(true,read().get("configured"));
        var original=path;path=path.replace(actor.tenantId().toString(),UUID.randomUUID().toString());
        assertEquals(403,put(body(3)));path=original;
        var another=service.bootstrap("calendar-other","Other","admin",PASSWORD);
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc().update(
            "INSERT INTO resource_calendar(id,tenant_id,resource_kind,resource_id,local_date,zone_id) VALUES (?,?,'EQUIPMENT',?,?,'Asia/Shanghai')",
            UUID.randomUUID(),another.id(),resourceId,java.time.LocalDate.parse("2026-12-12")));
        jdbc().update("UPDATE staff_member SET active=true WHERE id=?",staff.id());
        var account=service.createStaffAccount(actor,actor.tenantId(),staff.id(),"calendar-staff",PASSWORD);
        var staffToken=service.login(service.tenant(actor,actor.tenantId()).key(),"calendar-staff",PASSWORD).token();
        headers.setBearerAuth(staffToken);
        assertEquals(403,put(body(3)));
        headers.setBearerAuth(token);
        service.logout(token);assertEquals(401,put(body(3)));
        assertThrows(IdentityService.Denied.class,()->service.resourceCalendar(actor,actor.tenantId(),IdentityService.CalendarResourceKind.STAFF,resource.id(),java.time.LocalDate.parse("2026-12-12")));
    }
    @Test void concurrentAndRollback() throws Exception{
        var start=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)){
            var a=pool.submit(()->{start.await();return put(body(1));});
            var b=pool.submit(()->{start.await();return put(body(1));});
            start.countDown();assertEquals(Set.of(200,409),Set.of(a.get(20,TimeUnit.SECONDS),b.get(20,TimeUnit.SECONDS)));
        }
        var before=read();
        jdbc().execute("CREATE FUNCTION fail_calendar() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.window_kind='BREAK' THEN RAISE EXCEPTION 'synthetic'; END IF; RETURN NEW; END $$");
        jdbc().execute("CREATE TRIGGER fail_calendar AFTER INSERT ON resource_calendar_window FOR EACH ROW EXECUTE FUNCTION fail_calendar()");
        try{assertEquals(500,put(body(2)));}finally{jdbc().execute("DROP TRIGGER fail_calendar ON resource_calendar_window");jdbc().execute("DROP FUNCTION fail_calendar()");}
        assertEquals(before,read());
    }
}
