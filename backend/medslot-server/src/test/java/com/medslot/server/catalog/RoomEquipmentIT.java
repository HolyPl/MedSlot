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
class RoomEquipmentIT {
    static final String SCHEMA = "room_eq_" + UUID.randomUUID().toString().replace("-", "");
    static final String PASSWORD = "Synthetic-password-91";
    @Autowired IdentityService service;
    @Autowired TestRestTemplate http;
    HttpHeaders headers = new HttpHeaders();
    String path;
    String token;
    IdentityService.Actor actor;
    IdentityService.ExamRoom device;

    @DynamicPropertySource static void props(DynamicPropertyRegistry r) {
        r.add("medslot.db.schema", () -> SCHEMA);
    }
    static JdbcTemplate jdbc() {
        var ds = DatabaseMigrations.environmentDataSource();
        ds.setCurrentSchema(SCHEMA + ",public");
        return new JdbcTemplate(ds);
    }
    @AfterAll static void clean() { jdbc().execute("DROP SCHEMA " + SCHEMA + " CASCADE"); }

    UUID equipmentId;
    @BeforeEach void setup() {
        var t=service.bootstrap("room-"+UUID.randomUUID(),"Demo","admin",PASSWORD);
        token=service.login(t.key(),"admin",PASSWORD).token(); headers.setBearerAuth(token); actor=service.authenticate(token);
        var d=service.createDepartment(actor,t.id(),"imaging","Demo");
        device=service.createRoom(actor,t.id(),d.id(),"room-01","Room");
        equipmentId=service.createEquipment(actor,t.id(),d.id(),"eq-01","Device","ct").id();
        path="/api/tenants/"+t.id()+"/departments/"+d.id()+"/rooms/"+device.id()+"/compatible-equipment";
    }
    int put(long v, List<?> ids) {
        return http.exchange(path,HttpMethod.PUT,new HttpEntity<>(Map.of("expectedVersion",v,"equipmentIds",ids),headers),String.class).getStatusCode().value();
    }
    Map<?,?> read() {
        var r=http.exchange(path,HttpMethod.GET,new HttpEntity<>(headers),Map.class);
        assertEquals(200,r.getStatusCode().value()); return r.getBody();
    }
    @Test void configureClearAndVersion() {
        assertEquals(List.of(),read().get("equipmentIds"));
        assertEquals(400,put(0,List.of()));
        assertEquals(400,put(1,List.of("bad")));
        assertEquals(400,put(1,List.of(equipmentId,equipmentId)));
        assertEquals(404,put(1,List.of(UUID.randomUUID())));
        assertEquals(200,put(1,List.of(equipmentId)));
        assertEquals(List.of(equipmentId.toString()),read().get("equipmentIds"));
        assertEquals(409,put(1,List.of()));
        service.editRoom(actor,actor.tenantId(),device.departmentId(),device.id(),"Renamed",2L);
        assertEquals(409,put(2,List.of()));
        assertEquals(200,put(3,List.of()));
        assertEquals(List.of(),read().get("equipmentIds"));
        assertEquals(4,read().get("version"));
    }
    @Test void tenantAndSessionIsolation() {
        var t=service.bootstrap("foreign-room","Foreign","admin",PASSWORD);
        var a=service.authenticate(service.login(t.key(),"admin",PASSWORD).token());
        var d=service.createDepartment(a,t.id(),"imaging","Demo");
        var e=service.createEquipment(a,t.id(),d.id(),"eq-01","Foreign","ct");
        assertEquals(401,http.getForEntity(path,String.class).getStatusCode().value());
        assertEquals(404,put(1,List.of(e.id())));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc().update(
            "INSERT INTO room_equipment(tenant_id,room_id,equipment_id) VALUES (?,?,?)",actor.tenantId(),device.id(),e.id()));
        var original=path; path=path.replace(actor.tenantId().toString(),t.id().toString());
        assertEquals(403,put(1,List.of()));
        path=original.replace(device.departmentId().toString(),d.id().toString());
        assertEquals(404,put(1,List.of())); path=original;
        service.logout(token); assertEquals(401,put(1,List.of()));
        assertThrows(IdentityService.Denied.class,()->service.replaceRoomEquipment(actor,actor.tenantId(),device.departmentId(),device.id(),1,List.of()));
    }
    @Test void concurrentReplaceAndRollback() throws Exception {
        var start=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var a=pool.submit(()->{start.await();return put(1,List.of(equipmentId));});
            var b=pool.submit(()->{start.await();return put(1,List.of());});
            start.countDown(); int first=a.get(15,TimeUnit.SECONDS);
            assertEquals(Set.of(200,409),Set.of(first,b.get(15,TimeUnit.SECONDS)));
            assertEquals(first==200?List.of(equipmentId.toString()):List.of(),read().get("equipmentIds"));
        }
        assertEquals(200,put(2,List.of(equipmentId))); var before=read();
        jdbc().execute("CREATE FUNCTION fail_room_equipment() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic'; END $$");
        jdbc().execute("CREATE TRIGGER fail_room_equipment AFTER DELETE ON room_equipment FOR EACH ROW EXECUTE FUNCTION fail_room_equipment()");
        try {assertEquals(500,put(3,List.of()));} finally {
            jdbc().execute("DROP TRIGGER fail_room_equipment ON room_equipment");
            jdbc().execute("DROP FUNCTION fail_room_equipment()");
        }
        assertEquals(before,read());
    }
}
