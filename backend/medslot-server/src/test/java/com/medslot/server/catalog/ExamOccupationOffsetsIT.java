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
class ExamOccupationOffsetsIT {
    static final String SCHEMA = "occupation_" + UUID.randomUUID().toString().replace("-", "");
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
    @BeforeEach void setup() {
        var t=service.bootstrap("dur-"+UUID.randomUUID(),"Demo","admin",PASSWORD);
        token=service.login(t.key(),"admin",PASSWORD).token(); headers.setBearerAuth(token); actor=service.authenticate(token);
        var response=http.exchange("/api/tenants/"+t.id()+"/exam-items",HttpMethod.POST,
            new HttpEntity<>(Map.of("code","ct-01","name","Demo","categoryCode","imaging","description",""),headers),Map.class);
        assertEquals(201,response.getStatusCode().value());
        itemId=UUID.fromString((String)response.getBody().get("id"));
        path="/api/tenants/"+t.id()+"/exam-items/"+itemId+"/occupation-offsets";
    }
    Map<String,Object> body(long version,int before){
        return Map.of("expectedVersion",version,"offsets",List.of(
            Map.of("resourceKind","EQUIPMENT","beforeSeconds",before,"afterSeconds",61),
            Map.of("resourceKind","STAFF","beforeSeconds",0,"afterSeconds",0),
            Map.of("resourceKind","ROOM","beforeSeconds",before,"afterSeconds",61),
            Map.of("resourceKind","PATIENT","beforeSeconds",0,"afterSeconds",0)));
    }
    int put(Object body){return http.exchange(path,HttpMethod.PUT,new HttpEntity<>(body,headers),String.class).getStatusCode().value();}
    Map<?,?> read(){
        var r=http.exchange(path,HttpMethod.GET,new HttpEntity<>(headers),Map.class);
        assertEquals(200,r.getStatusCode().value());return r.getBody();
    }
    @Test void preciseCompleteConfiguration(){
        assertEquals(false,read().get("configured"));
        assertEquals(200,put(body(1,31)));assertEquals(true,read().get("configured"));
        var offsets=(List<Map<String,Object>>)read().get("offsets");
        assertTrue(offsets.contains(Map.of("resourceKind","EQUIPMENT","beforeSeconds",31,"afterSeconds",61)));
        assertTrue(offsets.contains(Map.of("resourceKind","PATIENT","beforeSeconds",0,"afterSeconds",0)));
        assertEquals(409,put(body(1,10)));
        service.editExamItem(actor,actor.tenantId(),itemId,"Edited","imaging","",2);
        assertEquals(409,put(body(2,10)));assertEquals(200,put(body(3,0)));
        assertEquals(400,put(body(4,-1)));
        assertEquals(400,put(Map.of("expectedVersion",4,"offsets",List.of())));
        assertEquals(400,put(Map.of("expectedVersion",1.5,"offsets",body(4,0).get("offsets"))));
        var duplicate=new ArrayList<Object>((List<?>)body(4,0).get("offsets"));duplicate.set(0,duplicate.get(1));
        assertEquals(400,put(Map.of("expectedVersion",4,"offsets",duplicate)));
    }
    @Test void isolationAndRevocation(){
        assertEquals(401,http.getForEntity(path,String.class).getStatusCode().value());
        var t=service.bootstrap("foreign-offset","Other","admin",PASSWORD);
        var original=path;path=path.replace(actor.tenantId().toString(),t.id().toString());
        assertEquals(403,put(body(1,1)));path=original.replace(itemId.toString(),UUID.randomUUID().toString());
        assertEquals(404,put(body(1,1)));path=original;
        service.logout(token);assertEquals(401,put(body(1,1)));
        assertThrows(IdentityService.Denied.class,()->service.replaceExamOccupationOffsets(actor,actor.tenantId(),itemId,1,List.of(
            new IdentityService.OccupationOffset(IdentityService.OccupationResourceKind.EQUIPMENT,0,0),
            new IdentityService.OccupationOffset(IdentityService.OccupationResourceKind.STAFF,0,0),
            new IdentityService.OccupationOffset(IdentityService.OccupationResourceKind.ROOM,0,0),
            new IdentityService.OccupationOffset(IdentityService.OccupationResourceKind.PATIENT,0,0))));
    }
    @Test void concurrentAndRollback() throws Exception {
        var start=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)){
            var a=pool.submit(()->{start.await();return put(body(1,10));});
            var b=pool.submit(()->{start.await();return put(body(1,20));});
            start.countDown();int first=a.get(15,TimeUnit.SECONDS);
            assertEquals(Set.of(200,409),Set.of(first,b.get(15,TimeUnit.SECONDS)));
            var offsets=(List<Map<String,Object>>)read().get("offsets");
            assertTrue(offsets.contains(Map.of("resourceKind","EQUIPMENT","beforeSeconds",first==200?10:20,"afterSeconds",61)));
        }
        var before=read();
        jdbc().execute("CREATE FUNCTION fail_offset() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.resource_kind='STAFF' THEN RAISE EXCEPTION 'synthetic'; END IF; RETURN NEW; END $$");
        jdbc().execute("CREATE TRIGGER fail_offset AFTER INSERT ON exam_occupation_offset FOR EACH ROW EXECUTE FUNCTION fail_offset()");
        try{assertEquals(500,put(body(2,30)));}finally{
            jdbc().execute("DROP TRIGGER fail_offset ON exam_occupation_offset");jdbc().execute("DROP FUNCTION fail_offset()");
        }
        assertEquals(before,read());
    }
}
