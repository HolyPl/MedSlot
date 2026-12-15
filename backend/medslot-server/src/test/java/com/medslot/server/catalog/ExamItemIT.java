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
class ExamItemIT {
    static final String SCHEMA = "item_" + UUID.randomUUID().toString().replace("-", "");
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
    @AfterAll static void clean() { jdbc().execute("DROP SCHEMA " + SCHEMA + " CASCADE"); }

    UUID tenantId;
    @BeforeEach void setup() {
        var t=service.bootstrap("item-"+UUID.randomUUID(),"Demo","admin",PASSWORD);
        token=service.login(t.key(),"admin",PASSWORD).token(); headers.setBearerAuth(token); actor=service.authenticate(token);
        tenantId=t.id(); path="/api/tenants/"+t.id()+"/exam-items";
    }
    Map<String,Object> createBody(String code) {return Map.of("code",code,"name","Synthetic CT","categoryCode","imaging","description","Synthetic service");}
    int request(String url,HttpMethod method,Object body) {return http.exchange(url,method,new HttpEntity<>(body,headers),String.class).getStatusCode().value();}
    Map<?,?> read(String url) {
        var response=http.exchange(url,HttpMethod.GET,new HttpEntity<>(headers),Map.class);
        assertEquals(200,response.getStatusCode().value());return response.getBody();
    }
    String create(String code) {
        var response=http.exchange(path,HttpMethod.POST,new HttpEntity<>(createBody(code),headers),Map.class);
        assertEquals(201,response.getStatusCode().value());
        String url=path+"/"+response.getBody().get("id");
        assertEquals(url,response.getHeaders().getLocation().getPath()); return url;
    }
    Map<String,Object> edit(long version,String name) {
        return Map.of("name",name,"categoryCode","radiology","description","","expectedVersion",version);
    }
    @Test void directoryAndVersionedEdit() {
        String url=create("ct-01"); var before=read(url);
        assertEquals(before,read(path+"/by-code/ct-01"));
        assertEquals("Synthetic CT",before.get("name"));assertEquals(1,before.get("version"));
        assertEquals(409,request(path,HttpMethod.POST,createBody("ct-01")));
        create("ct-02");
        var page=read(path+"?limit=1");
        assertEquals(true,page.get("hasMore"));
        assertEquals(1,((List<?>)page.get("items")).size());
        assertEquals(1,((List<?>)read(path+"?limit=1&offset=1").get("items")).size());
        assertEquals(400,request(path+"?limit=101",HttpMethod.GET,null));
        assertEquals(400,request(path+"?offset=-1",HttpMethod.GET,null));
        assertEquals(200,request(url,HttpMethod.PUT,edit(1,"Updated")));
        var after=read(url);assertEquals(2,after.get("version"));assertEquals("Updated",after.get("name"));
        assertEquals("",after.get("description"));assertEquals(before.get("code"),after.get("code"));
        assertEquals(409,request(url,HttpMethod.PUT,edit(1,"Stale")));
        assertEquals(after,read(url));
    }
    @Test void invalidAndUnauthorized() {
        for(var field:List.of("name","categoryCode","description","code")) {
            var body=new HashMap<>(createBody("bad-01"));body.remove(field);
            assertEquals(400,request(path,HttpMethod.POST,body));
        }
        for(var entry:Map.of("code","BAD","name"," ","categoryCode","BAD","description","x".repeat(2001)).entrySet()) {
            var body=new HashMap<>(createBody("bad-01"));body.put(entry.getKey(),entry.getValue());
            assertEquals(400,request(path,HttpMethod.POST,body));
        }
        assertEquals(401,http.postForEntity(path,createBody("ct-01"),String.class).getStatusCode().value());
        String url=create("ct-01");
        var extra=new HashMap<>(edit(1,"No"));extra.put("code","new");
        assertEquals(400,request(url,HttpMethod.PUT,extra));
        var fractional=new HashMap<>(edit(1,"No"));fractional.put("expectedVersion",1.5);
        assertEquals(400,request(url,HttpMethod.PUT,fractional));
        assertEquals(400,request(url,HttpMethod.PUT,edit(0,"No")));
        var other=service.bootstrap("foreign-item","Other","admin",PASSWORD);
        var foreignToken=service.login(other.key(),"admin",PASSWORD).token();
        var original=headers;headers=new HttpHeaders();headers.setBearerAuth(foreignToken);
        assertEquals(403,request(url,HttpMethod.GET,null));
        assertEquals(403,request(url,HttpMethod.PUT,edit(1,"No")));
        assertEquals(404,request(url.replace(tenantId.toString(),other.id().toString()),HttpMethod.GET,null));
        assertEquals(404,request(url.replace(tenantId.toString(),other.id().toString()),HttpMethod.PUT,edit(1,"No")));
        assertEquals(201,request(path.replace(tenantId.toString(),other.id().toString()),HttpMethod.POST,createBody("ct-01")));
        var loginTenantKey=jdbc().queryForObject("SELECT tenant_key FROM tenant WHERE id=?",String.class,tenantId);
        headers=original;service.logout(token);
        assertEquals(401,request(url,HttpMethod.GET,null));
        UUID id=UUID.fromString(url.substring(url.lastIndexOf('/')+1));
        assertThrows(IdentityService.Denied.class,()->service.editExamItem(actor,tenantId,id,"Denied","imaging","",1));
        assertThrows(IdentityService.Denied.class,()->service.createExamItem(actor,tenantId,"revoked","Denied","imaging",""));
        assertEquals(1L,jdbc().queryForObject("SELECT version FROM exam_item WHERE id=?",Long.class,id));
        var fresh=service.login(loginTenantKey,"admin",PASSWORD).token();
        var expired=service.authenticate(fresh);
        jdbc().update("UPDATE auth_session SET expires_at=clock_timestamp() WHERE token_hash=?",expired.sessionHash());
        headers.setBearerAuth(fresh);
        assertEquals(401,request(url,HttpMethod.PUT,edit(1,"Expired")));
        assertThrows(IdentityService.Denied.class,()->service.editExamItem(expired,tenantId,id,"Denied","imaging","",1));
    }
    List<Integer> race(String url,HttpMethod method,Object first,Object second) throws Exception {
        var latch=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var a=pool.submit(()->{latch.await();return request(url,method,first);});
            var b=pool.submit(()->{latch.await();return request(url,method,second);});
            latch.countDown();return List.of(a.get(15,TimeUnit.SECONDS),b.get(15,TimeUnit.SECONDS));
        }
    }
    @Test void concurrentCreateAndEdit() throws Exception {
        assertEquals(List.of(201,409),race(path,HttpMethod.POST,createBody("race"),createBody("race")).stream().sorted().toList());
        String url=path+"/"+read(path+"/by-code/race").get("id");
        var result=race(url,HttpMethod.PUT,edit(1,"One"),edit(1,"Two"));
        assertEquals(List.of(200,409),result.stream().sorted().toList());
        assertEquals(result.getFirst()==200?"One":"Two",read(url).get("name"));
        assertEquals(2,read(url).get("version"));
    }
    @Test void databaseFailureRollsBack() {
        jdbc().execute("CREATE FUNCTION fail_item() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic'; END $$");
        jdbc().execute("CREATE TRIGGER fail_item AFTER INSERT ON exam_item FOR EACH ROW EXECUTE FUNCTION fail_item()");
        try {assertEquals(500,request(path,HttpMethod.POST,createBody("fail")));} finally {jdbc().execute("DROP TRIGGER fail_item ON exam_item");}
        assertEquals(404,request(path+"/by-code/fail",HttpMethod.GET,null));
        String url=create("ct-01");var before=read(url);
        jdbc().execute("CREATE TRIGGER fail_item AFTER UPDATE ON exam_item FOR EACH ROW EXECUTE FUNCTION fail_item()");
        try {assertEquals(500,request(url,HttpMethod.PUT,edit(1,"Fail")));} finally {
            jdbc().execute("DROP TRIGGER fail_item ON exam_item");jdbc().execute("DROP FUNCTION fail_item()");
        }
        assertEquals(before,read(url));
    }
}
