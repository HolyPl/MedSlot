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
class ExamDependenciesIT {
    static final String SCHEMA = "dependency_" + UUID.randomUUID().toString().replace("-", "");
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
        path="/api/tenants/"+t.id()+"/exam-items/"+itemId+"/dependencies";
    }
    Map<String,Object> edge(UUID source,int gap){return Map.of("prerequisiteExamItemId",source,"minGapSeconds",gap);}
    int put(String url,long version,List<?> edges){return http.exchange(url,HttpMethod.PUT,new HttpEntity<>(Map.of("expectedVersion",version,"prerequisites",edges),headers),String.class).getStatusCode().value();}
    Map<?,?> read(String url){var r=http.exchange(url,HttpMethod.GET,new HttpEntity<>(headers),Map.class);assertEquals(200,r.getStatusCode().value());return r.getBody();}
    UUID create(String code){return service.createExamItem(actor,actor.tenantId(),code,code,"imaging","").id();}
    String url(UUID id){return path.replace(itemId.toString(),id.toString());}
    @Test void dagGapAndInvalidInput(){
        UUID a=create("item-a"),b=create("item-b");
        assertEquals(200,put(path,1,List.of(edge(a,61))));
        assertEquals(List.of(edge(a,61).entrySet().stream().collect(java.util.stream.Collectors.toMap(Map.Entry::getKey,e->e.getValue() instanceof UUID?e.getValue().toString():e.getValue()))),read(path).get("prerequisites"));
        assertEquals(200,put(url(a),1,List.of(edge(b,0))));
        assertEquals(409,put(url(b),1,List.of(edge(itemId,0))));
        assertEquals(1,read(url(b)).get("version"));
        assertEquals(400,put(path,2,List.of(edge(itemId,0))));
        assertEquals(400,put(path,2,List.of(edge(a,-1))));
        assertEquals(400,put(path,2,List.of(edge(a,0),edge(a,1))));
        assertEquals(404,put(path,2,List.of(edge(UUID.randomUUID(),0))));
        assertEquals(409,put(path,1,List.of()));
        assertEquals(200,put(path,2,List.of()));
        assertEquals(List.of(),read(path).get("prerequisites"));
    }
    @Test void opposingConcurrentEdgesCannotCreateCycle() throws Exception{
        UUID other=create("other");
        var start=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)){
            var a=pool.submit(()->{start.await();return put(path,1,List.of(edge(other,0)));});
            var b=pool.submit(()->{start.await();return put(url(other),1,List.of(edge(itemId,0)));});
            start.countDown();assertEquals(Set.of(200,409),Set.of(a.get(20,TimeUnit.SECONDS),b.get(20,TimeUnit.SECONDS)));
        }
        assertEquals(1,jdbc().queryForObject("SELECT count(*) FROM exam_item_dependency WHERE tenant_id=?",Integer.class,actor.tenantId()));
    }
    @Test void foreignAndRollback(){
        var foreign=service.bootstrap("foreign-dependency","Other","admin",PASSWORD);
        var other=service.authenticate(service.login(foreign.key(),"admin",PASSWORD).token());
        UUID id=service.createExamItem(other,foreign.id(),"other","Other","imaging","").id();
        assertEquals(404,put(path,1,List.of(edge(id,0))));
        assertEquals(403,put(path.replace(actor.tenantId().toString(),foreign.id().toString()),1,List.of()));
        UUID source=create("source");assertEquals(200,put(path,1,List.of(edge(source,10))));var before=read(path);
        jdbc().execute("CREATE FUNCTION fail_dependency() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic'; END $$");
        jdbc().execute("CREATE TRIGGER fail_dependency AFTER DELETE ON exam_item_dependency FOR EACH ROW EXECUTE FUNCTION fail_dependency()");
        try{assertEquals(500,put(path,2,List.of()));}finally{jdbc().execute("DROP TRIGGER fail_dependency ON exam_item_dependency");jdbc().execute("DROP FUNCTION fail_dependency()");}
        assertEquals(before,read(path));
        service.logout(token);
        assertEquals(401,put(path,2,List.of()));
        assertThrows(IdentityService.Denied.class,()->service.examItem(actor,actor.tenantId(),itemId));
        assertThrows(IdentityService.Denied.class,()->service.examItemDuration(actor,actor.tenantId(),itemId));
        assertThrows(IdentityService.Denied.class,()->service.examDependencies(actor,actor.tenantId(),itemId));
        assertThrows(IdentityService.Denied.class,()->service.examItems(actor,actor.tenantId(),10,0));
        assertThrows(IdentityService.Denied.class,()->service.examItemByCode(actor,actor.tenantId(),"ct-01"));
        assertThrows(IdentityService.Denied.class,()->service.equipmentCapabilities(actor,actor.tenantId(),UUID.randomUUID(),itemId));
        assertThrows(IdentityService.Denied.class,()->service.roomEquipment(actor,actor.tenantId(),UUID.randomUUID(),itemId));
    }
}
