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
class ExamResourceRequirementsIT {
    static final String SCHEMA = "requirements_" + UUID.randomUUID().toString().replace("-", "");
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
        path="/api/tenants/"+t.id()+"/exam-items/"+itemId+"/resource-requirements";
    }
    Map<String,Object> body(long version,int quantity) {
        return Map.of("expectedVersion",version,"roomQuantity",quantity,
            "equipment",List.of(Map.of("capabilityCode","ct","quantity",1)),
            "staff",List.of(Map.of("kind","TECHNICIAN","quantity",1)));
    }
    int put(Object body) {return http.exchange(path,HttpMethod.PUT,new HttpEntity<>(body,headers),String.class).getStatusCode().value();}
    Map<?,?> read() {
        var r=http.exchange(path,HttpMethod.GET,new HttpEntity<>(headers),Map.class);
        assertEquals(200,r.getStatusCode().value());return r.getBody();
    }
    @Test void configureAndSharedVersion() {
        assertEquals(false,read().get("configured"));
        assertEquals(200,put(body(1,1)));var result=read();
        assertEquals(true,result.get("configured"));assertEquals(2,result.get("version"));
        assertEquals(1,result.get("roomQuantity"));
        assertEquals(409,put(body(1,2)));
        service.editExamItem(actor,actor.tenantId(),itemId,"Edited","imaging","",2);
        assertEquals(409,put(body(2,2)));assertEquals(200,put(body(3,2)));
        assertEquals(2,read().get("roomQuantity"));
        assertEquals(400,put(body(4,-1)));assertEquals(400,put(body(4,101)));
        var duplicate=new HashMap<>(body(4,1));duplicate.put("equipment",List.of(Map.of("capabilityCode","ct","quantity",1),Map.of("capabilityCode","ct","quantity",2)));
        assertEquals(400,put(duplicate));
        var invalid=new HashMap<>(body(4,1));invalid.put("expectedVersion",1.5);assertEquals(400,put(invalid));
        var empty=Map.of("expectedVersion",4,"roomQuantity",0,"equipment",List.of(),"staff",List.of());
        assertEquals(400,put(empty));
        for(var invalidBody:List.of(
            Map.of("expectedVersion",4,"roomQuantity",1,"equipment",List.of(Map.of("capabilityCode","ct","quantity",0)),"staff",List.of()),
            Map.of("expectedVersion",4,"roomQuantity",1,"equipment",List.of(),"staff",List.of(Map.of("kind","ADMIN","quantity",1))),
            Map.of("expectedVersion",4,"roomQuantity",1,"equipment",List.of(),"staff",List.of(),"extra",true))) {
            assertEquals(400,put(invalidBody));
        }
    }
    @Test void tenantAndSession() {
        assertEquals(401,http.getForEntity(path,String.class).getStatusCode().value());
        var t=service.bootstrap("foreign-requirement","Other","admin",PASSWORD);
        var original=path;path=path.replace(actor.tenantId().toString(),t.id().toString());
        assertEquals(403,put(body(1,1)));path=original.replace(itemId.toString(),UUID.randomUUID().toString());
        assertEquals(404,put(body(1,1)));path=original;
        service.logout(token);assertEquals(401,put(body(1,1)));
        assertThrows(IdentityService.Denied.class,()->service.replaceExamResourceRequirements(actor,actor.tenantId(),
            itemId,1,1,List.of(),List.of()));
    }
    @Test void concurrencyAndRollback() throws Exception {
        var start=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)){
            var a=pool.submit(()->{start.await();return put(body(1,1));});
            var b=pool.submit(()->{start.await();return put(body(1,2));});
            start.countDown();int first=a.get(15,TimeUnit.SECONDS);
            assertEquals(Set.of(200,409),Set.of(first,b.get(15,TimeUnit.SECONDS)));
            assertEquals(first==200?1:2,read().get("roomQuantity"));
        }
        var before=read();
        jdbc().execute("CREATE FUNCTION fail_requirement() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic'; END $$");
        jdbc().execute("CREATE TRIGGER fail_requirement AFTER UPDATE ON exam_resource_requirement FOR EACH ROW EXECUTE FUNCTION fail_requirement()");
        try{assertEquals(500,put(body(2,3)));}finally{
            jdbc().execute("DROP TRIGGER fail_requirement ON exam_resource_requirement");jdbc().execute("DROP FUNCTION fail_requirement()");
        }
        assertEquals(before,read());
        jdbc().execute("CREATE FUNCTION fail_child_requirement() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic child'; END $$");
        jdbc().execute("CREATE TRIGGER fail_child_requirement AFTER INSERT ON exam_staff_need FOR EACH ROW EXECUTE FUNCTION fail_child_requirement()");
        try{assertEquals(500,put(body(2,4)));}finally{
            jdbc().execute("DROP TRIGGER fail_child_requirement ON exam_staff_need");jdbc().execute("DROP FUNCTION fail_child_requirement()");
        }
        assertEquals(before,read());
    }
}
