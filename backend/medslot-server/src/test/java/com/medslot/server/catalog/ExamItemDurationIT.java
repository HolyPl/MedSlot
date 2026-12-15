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
class ExamItemDurationIT {
    static final String SCHEMA = "duration_" + UUID.randomUUID().toString().replace("-", "");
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
        path="/api/tenants/"+t.id()+"/exam-items/"+itemId+"/service-duration";
    }
    int put(Object seconds,Object version) {
        return http.exchange(path,HttpMethod.PUT,new HttpEntity<>(Map.of("serviceDurationSeconds",seconds,"expectedVersion",version),headers),String.class).getStatusCode().value();
    }
    Map<?,?> read() {
        var r=http.exchange(path,HttpMethod.GET,new HttpEntity<>(headers),Map.class);
        assertEquals(200,r.getStatusCode().value());return r.getBody();
    }
    @Test void configureDurationWithoutRoundingAndSharedVersion() {
        assertNull(read().get("serviceDurationSeconds"));assertEquals(1,read().get("version"));
        for(var invalid:List.of(0,-1,1.5,"60",2147483648L)) assertEquals(400,put(invalid,1));
        assertEquals(400,put(60,0));assertEquals(400,put(60,1.5));
        assertEquals(200,put(61,1));assertEquals(61,read().get("serviceDurationSeconds"));
        assertEquals(409,put(60,1));
        service.editExamItem(actor,actor.tenantId(),itemId,"Edited","imaging","",2);
        assertEquals(409,put(120,2));assertEquals(200,put(120,3));
        assertEquals(4,read().get("version"));
        assertEquals(200,put(Integer.MAX_VALUE,4));
        assertEquals(Integer.MAX_VALUE,read().get("serviceDurationSeconds"));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc().update(
            "UPDATE exam_item SET service_duration_seconds=0 WHERE id=?",itemId));
    }
    @Test void isolatedAndRevoked() {
        assertEquals(401,http.getForEntity(path,String.class).getStatusCode().value());
        var t=service.bootstrap("foreign-duration","Other","admin",PASSWORD);
        var original=path;path=path.replace(actor.tenantId().toString(),t.id().toString());
        assertEquals(403,put(60,1));path=original.replace(itemId.toString(),UUID.randomUUID().toString());
        assertEquals(404,put(60,1));path=original;
        var loginTenantKey=jdbc().queryForObject("SELECT tenant_key FROM tenant WHERE id=?",String.class,actor.tenantId());
        service.logout(token);assertEquals(401,put(60,1));
        assertThrows(IdentityService.Denied.class,()->service.editExamItemDuration(actor,actor.tenantId(),itemId,60,1));
        var fresh=service.login(loginTenantKey,"admin",PASSWORD).token();
        var expired=service.authenticate(fresh);
        jdbc().update("UPDATE auth_session SET expires_at=clock_timestamp() WHERE token_hash=?",expired.sessionHash());
        headers.setBearerAuth(fresh);assertEquals(401,put(60,1));
        assertThrows(IdentityService.Denied.class,()->service.editExamItemDuration(expired,actor.tenantId(),itemId,60,1));
    }
    @Test void upgradeRetainsOldItemWithoutInventingDuration() {
        var schema="duration_upgrade_"+UUID.randomUUID().toString().replace("-","");
        var ds=DatabaseMigrations.environmentDataSource();var sql=new JdbcTemplate(ds);
        try {
            org.flywaydb.core.Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration","classpath:db/outbox").target("21").cleanDisabled(true).load().migrate();
            var tenant=UUID.randomUUID();var item=UUID.randomUUID();
            sql.update("INSERT INTO "+schema+".tenant(id,tenant_key,name) VALUES (?,?,?)",tenant,"old-duration","Demo");
            sql.update("INSERT INTO "+schema+".exam_item(id,tenant_id,code,name,category_code,description,version) VALUES (?,?, 'ct-01','Original','imaging','Old description',7)",item,tenant);
            var before=sql.queryForMap("SELECT * FROM "+schema+".exam_item WHERE id=?",item);
            DatabaseMigrations.configure(ds,schema).migrate();
            var after=sql.queryForMap("SELECT * FROM "+schema+".exam_item WHERE id=?",item);
            assertTrue(after.containsKey("service_duration_seconds"));
            assertNull(after.remove("service_duration_seconds"));assertEquals(before,after);
        } finally {sql.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE");}
    }
    @Test void concurrentAndRollback() throws Exception {
        var start=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var a=pool.submit(()->{start.await();return put(60,1);});
            var b=pool.submit(()->{start.await();return put(120,1);});
            start.countDown();int first=a.get(15,TimeUnit.SECONDS);
            assertEquals(Set.of(200,409),Set.of(first,b.get(15,TimeUnit.SECONDS)));
            assertEquals(first==200?60:120,read().get("serviceDurationSeconds"));
        }
        var before=read();
        jdbc().execute("CREATE FUNCTION fail_duration() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic'; END $$");
        jdbc().execute("CREATE TRIGGER fail_duration AFTER UPDATE ON exam_item FOR EACH ROW EXECUTE FUNCTION fail_duration()");
        try {assertEquals(500,put(180,2));} finally {
            jdbc().execute("DROP TRIGGER fail_duration ON exam_item");jdbc().execute("DROP FUNCTION fail_duration()");
        }
        assertEquals(before,read());
    }
}
