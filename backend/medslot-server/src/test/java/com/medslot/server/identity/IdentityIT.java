package com.medslot.server.identity;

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

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("identity")
class IdentityIT {
 static final String SCHEMA="identity_"+UUID.randomUUID().toString().replace("-","");
 static final String PASSWORD="Synthetic-password-91";
 @DynamicPropertySource static void props(DynamicPropertyRegistry r){r.add("medslot.db.schema",()->SCHEMA);}
 @Autowired IdentityService service;
 @Autowired TestRestTemplate http;
 static JdbcTemplate jdbc(){var ds=DatabaseMigrations.environmentDataSource();ds.setCurrentSchema(SCHEMA+",public");return new JdbcTemplate(ds);}
 @AfterAll static void clean(){jdbc().execute("DROP SCHEMA "+SCHEMA+" CASCADE");}
 HttpHeaders token(String value){var h=new HttpHeaders();h.setBearerAuth(value);return h;}
 @Test void httpIsolationLogoutExpiryAndDatabaseFacts(){
  var a=service.bootstrap("tenant-a","Synthetic A","admin",PASSWORD);
  var b=service.bootstrap("tenant-b","Synthetic B","admin",PASSWORD);
  assertEquals(401,http.postForEntity("/api/auth/login",new IdentityController.Credentials("tenant-a","admin","Wrong-password-93"),String.class).getStatusCode().value());
  assertEquals(400,http.postForEntity("/api/auth/login",new IdentityController.Credentials("tenant-a","admin","short"),String.class).getStatusCode().value());
  assertEquals(401,http.getForEntity("/api/tenants/me",String.class).getStatusCode().value());
  var response=http.postForEntity("/api/auth/login",new IdentityController.Credentials("tenant-a","admin",PASSWORD),IdentityService.Login.class);
  assertEquals(200,response.getStatusCode().value()); var t=response.getBody().token();
  var headers=token(t); headers.add("X-Tenant-Id",b.id().toString());
  var own=http.exchange("/api/tenants/me",HttpMethod.GET,new HttpEntity<>(headers),IdentityService.Tenant.class);
  assertEquals(a.id(),own.getBody().id());
  assertEquals(403,http.exchange("/api/tenants/"+b.id(),HttpMethod.GET,new HttpEntity<>(headers),String.class).getStatusCode().value());
  assertEquals(401,http.exchange("/api/tenants/me",HttpMethod.GET,new HttpEntity<>(token("0".repeat(64))),String.class).getStatusCode().value());
  assertEquals(204,http.exchange("/api/auth/logout",HttpMethod.POST,new HttpEntity<>(headers),String.class).getStatusCode().value());
  assertEquals(401,http.exchange("/api/tenants/me",HttpMethod.GET,new HttpEntity<>(headers),String.class).getStatusCode().value());
  var expired=service.login("tenant-a","admin",PASSWORD).token();
  jdbc().update("UPDATE auth_session SET expires_at=clock_timestamp()-interval '1 second' WHERE token_hash=?",IdentityService.digest(expired));
  assertEquals(401,http.exchange("/api/tenants/me",HttpMethod.GET,new HttpEntity<>(token(expired)),String.class).getStatusCode().value());
  assertEquals(0,jdbc().queryForObject("SELECT count(*) FROM auth_session WHERE token_hash=?",Integer.class,t));
  assertNotEquals(PASSWORD,jdbc().queryForObject("SELECT password_hash FROM principal WHERE tenant_id=?",String.class,a.id()));
  var adminId=jdbc().queryForObject("SELECT id FROM principal WHERE tenant_id=?",UUID.class,a.id());
  assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc().update("INSERT INTO auth_session(token_hash,tenant_id,principal_id,expires_at) VALUES (?,?,?,clock_timestamp()+interval '1 hour')","f".repeat(64),b.id(),adminId));
 }
 @Test void concurrentBootstrapAndConflicts() throws Exception {
  var pool=Executors.newFixedThreadPool(2); var gate=new CountDownLatch(1);
  try {
   Callable<IdentityService.Tenant> action=()->{gate.await();return service.bootstrap("tenant-race","Race","admin",PASSWORD);};
   var first=pool.submit(action);var second=pool.submit(action);gate.countDown();
   assertEquals(first.get(15,TimeUnit.SECONDS).id(),second.get(15,TimeUnit.SECONDS).id());
   assertEquals(1,jdbc().queryForObject("SELECT count(*) FROM tenant WHERE tenant_key='tenant-race'",Integer.class));
   assertThrows(IdentityService.Conflict.class,()->service.bootstrap("tenant-race","Changed","admin",PASSWORD));
   assertThrows(IdentityService.Conflict.class,()->service.bootstrap("tenant-race","Race","admin","Different-password-92"));
   assertNotNull(service.login("tenant-race","admin",PASSWORD));
  } finally {pool.shutdownNow();}
 }
 @Test void invalidInputAndDatabaseFailureLeaveNoOrphans(){
  assertThrows(IllegalArgumentException.class,()->service.bootstrap("x","Bad","admin",PASSWORD));
  jdbc().execute("CREATE FUNCTION fail_admin() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic failure'; END $$");
  jdbc().execute("CREATE TRIGGER fail_admin BEFORE INSERT ON principal FOR EACH ROW EXECUTE FUNCTION fail_admin()");
  try {assertThrows(Exception.class,()->service.bootstrap("tenant-fail","Rollback","admin",PASSWORD));}
  finally {jdbc().execute("DROP TRIGGER fail_admin ON principal");}
  assertEquals(0,jdbc().queryForObject("SELECT count(*) FROM tenant WHERE tenant_key='tenant-fail'",Integer.class));
 }
 @Test void renameHttpValidationAndIsolation(){
  var a=service.bootstrap("rename-a","Original","admin",PASSWORD);
  var b=service.bootstrap("rename-b","Other","admin",PASSWORD);
  var h=token(service.login("rename-a","admin",PASSWORD).token());
  var url="/api/tenants/"+a.id();
  var result=http.exchange(url,HttpMethod.PATCH,new HttpEntity<>(new IdentityController.Rename("Updated",1L),h),IdentityService.Tenant.class);
  assertEquals(200,result.getStatusCode().value()); assertEquals(2,result.getBody().version());
  assertEquals("Updated",result.getBody().name());
  assertEquals(409,http.exchange(url,HttpMethod.PATCH,new HttpEntity<>(new IdentityController.Rename("Stale",1L),h),String.class).getStatusCode().value());
  for(var bad:List.of(new IdentityController.Rename(" ",2L),new IdentityController.Rename("x".repeat(121),2L),new IdentityController.Rename("Good",null),new IdentityController.Rename("Good",0L))) {
   assertEquals(400,http.exchange(url,HttpMethod.PATCH,new HttpEntity<>(bad,h),String.class).getStatusCode().value());
  }
  assertEquals(401,http.exchange(url,HttpMethod.PATCH,new HttpEntity<>(new IdentityController.Rename("Anonymous",2L)),String.class).getStatusCode().value());
  h.add("X-Tenant-Id",b.id().toString());
  assertEquals(403,http.exchange("/api/tenants/"+b.id(),HttpMethod.PATCH,new HttpEntity<>(new IdentityController.Rename("Intrusion",1L),h),String.class).getStatusCode().value());
  assertEquals("Updated",jdbc().queryForObject("SELECT name FROM tenant WHERE id=?",String.class,a.id()));
  assertEquals(2L,jdbc().queryForObject("SELECT version FROM tenant WHERE id=?",Long.class,a.id()));
  assertEquals("Other",jdbc().queryForObject("SELECT name FROM tenant WHERE id=?",String.class,b.id()));
 }
 @Test void concurrentRenameHasOneWinner() throws Exception {
  var tenant=service.bootstrap("rename-race","Before","admin",PASSWORD);
  var actor=service.authenticate(service.login("rename-race","admin",PASSWORD).token());
  var pool=Executors.newFixedThreadPool(2);var gate=new CountDownLatch(1);
  try {
   Callable<Boolean> action=()->{gate.await();try{service.rename(actor,tenant.id(),Thread.currentThread().getName(),1L);return true;}catch(IdentityService.Conflict conflict){return false;}};
   var a=pool.submit(action);var b=pool.submit(action);gate.countDown();
   assertNotEquals(a.get(10,TimeUnit.SECONDS),b.get(10,TimeUnit.SECONDS));
   assertEquals(2L,jdbc().queryForObject("SELECT version FROM tenant WHERE id=?",Long.class,tenant.id()));
   assertNotEquals("Before",jdbc().queryForObject("SELECT name FROM tenant WHERE id=?",String.class,tenant.id()));
  } finally {pool.shutdownNow();}
 }
 @Test void failedRenameAndRevokedAuthorityPreserveState(){
  var tenant=service.bootstrap("rename-fail","Before","admin",PASSWORD);
  var raw=service.login("rename-fail","admin",PASSWORD).token();var actor=service.authenticate(raw);
  jdbc().execute("CREATE FUNCTION fail_rename() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic rename failure'; END $$");
  jdbc().execute("CREATE TRIGGER fail_rename BEFORE UPDATE ON tenant FOR EACH ROW EXECUTE FUNCTION fail_rename()");
  try {assertThrows(Exception.class,()->service.rename(actor,tenant.id(),"After",1L));}
  finally {jdbc().execute("DROP TRIGGER fail_rename ON tenant");}
  assertEquals("Before",jdbc().queryForObject("SELECT name FROM tenant WHERE id=?",String.class,tenant.id()));
  assertEquals(1L,jdbc().queryForObject("SELECT version FROM tenant WHERE id=?",Long.class,tenant.id()));
  service.logout(raw);
  assertThrows(IdentityService.Denied.class,()->service.rename(actor,tenant.id(),"Revoked",1L));
  var expiring=service.login("rename-fail","admin",PASSWORD).token();
  var expiredActor=service.authenticate(expiring);
  jdbc().update("UPDATE auth_session SET expires_at=clock_timestamp()-interval '1 second' WHERE token_hash=?",IdentityService.digest(expiring));
  assertThrows(IdentityService.Denied.class,()->service.rename(expiredActor,tenant.id(),"Expired",1L));
  assertEquals(1L,jdbc().queryForObject("SELECT version FROM tenant WHERE id=?",Long.class,tenant.id()));
 }
 @Test void departmentsHttpIsolationAndValidation(){
  var a=service.bootstrap("department-a","Center A","admin",PASSWORD);
  var b=service.bootstrap("department-b","Center B","admin",PASSWORD);
  var h=token(service.login("department-a","admin",PASSWORD).token());
  var base="/api/tenants/"+a.id()+"/departments";
  var body=Map.of("code","imaging","name","Synthetic Imaging");
  var created=http.exchange(base,HttpMethod.POST,new HttpEntity<>(body,h),Map.class);
  assertEquals(201,created.getStatusCode().value());
  assertEquals("imaging",created.getBody().get("code"));
  String id=created.getBody().get("id").toString();
  assertEquals(200,http.exchange(base+"/"+id,HttpMethod.GET,new HttpEntity<>(h),String.class).getStatusCode().value());
  assertEquals(200,http.exchange(base+"/by-code/imaging",HttpMethod.GET,new HttpEntity<>(h),String.class).getStatusCode().value());
  var page=http.exchange(base+"?limit=1&offset=0",HttpMethod.GET,new HttpEntity<>(h),Map.class);
  assertEquals(200,page.getStatusCode().value());
  assertEquals(1,((List<?>)page.getBody().get("items")).size()); assertEquals(false,page.getBody().get("hasMore"));
  assertEquals(409,http.exchange(base,HttpMethod.POST,new HttpEntity<>(body,h),String.class).getStatusCode().value());
  assertEquals(400,http.exchange(base,HttpMethod.POST,new HttpEntity<>(Map.of("code","INVALID","name","x"),h),String.class).getStatusCode().value());
  assertEquals(400,http.exchange(base,HttpMethod.POST,new HttpEntity<>(Map.of("code","valid-code","name"," "),h),String.class).getStatusCode().value());
  assertEquals(400,http.exchange(base+"?limit=101",HttpMethod.GET,new HttpEntity<>(h),String.class).getStatusCode().value());
  var malformed=new HttpHeaders();malformed.putAll(h);malformed.setContentType(MediaType.APPLICATION_JSON);
  assertEquals(400,http.exchange(base,HttpMethod.POST,new HttpEntity<>("{",malformed),String.class).getStatusCode().value());
  assertEquals(401,http.postForEntity(base,body,String.class).getStatusCode().value());
  h.add("X-Tenant-Id",b.id().toString());
  assertEquals(403,http.exchange("/api/tenants/"+b.id()+"/departments",HttpMethod.POST,new HttpEntity<>(body,h),String.class).getStatusCode().value());
  var hb=token(service.login("department-b","admin",PASSWORD).token());
  assertEquals(404,http.exchange("/api/tenants/"+b.id()+"/departments/"+id,HttpMethod.GET,new HttpEntity<>(hb),String.class).getStatusCode().value());
  assertEquals(404,http.exchange("/api/tenants/"+b.id()+"/departments/by-code/imaging",HttpMethod.GET,new HttpEntity<>(hb),String.class).getStatusCode().value());
  assertEquals(201,http.exchange("/api/tenants/"+b.id()+"/departments",HttpMethod.POST,new HttpEntity<>(body,hb),String.class).getStatusCode().value());
  assertEquals(1,jdbc().queryForObject("SELECT count(*) FROM department WHERE tenant_id=?",Integer.class,a.id()));
  assertEquals(1,jdbc().queryForObject("SELECT count(*) FROM department WHERE tenant_id=?",Integer.class,b.id()));
 }
 @Test void departmentConcurrentCreationAndTenantScopedPagination() throws Exception {
  var tenant=service.bootstrap("department-race","Race Center","admin",PASSWORD);
  var actor=service.authenticate(service.login("department-race","admin",PASSWORD).token());
  var pool=Executors.newFixedThreadPool(2);var gate=new CountDownLatch(1);
  try {
   Callable<Boolean> create=()->{gate.await();try{service.createDepartment(actor,tenant.id(),"same-code","Concurrent");return true;}catch(IdentityService.Conflict conflict){return false;}};
   var first=pool.submit(create);var second=pool.submit(create);gate.countDown();
   assertNotEquals(first.get(10,TimeUnit.SECONDS),second.get(10,TimeUnit.SECONDS));
   assertEquals(1,jdbc().queryForObject("SELECT count(*) FROM department WHERE tenant_id=? AND code='same-code'",Integer.class,tenant.id()));
   service.createDepartment(actor,tenant.id(),"aa-code","First");
   var page=service.departments(actor,tenant.id(),1,0);assertTrue(page.hasMore());assertEquals("aa-code",page.items().getFirst().code());
   var last=service.departments(actor,tenant.id(),1,1);assertFalse(last.hasMore());assertEquals("same-code",last.items().getFirst().code());
   assertTrue(service.departments(actor,tenant.id(),10,2).items().isEmpty());
   assertThrows(IllegalArgumentException.class,()->service.departments(actor,tenant.id(),10,-1));
   assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc().update("INSERT INTO department(id,tenant_id,code,name) VALUES (?,?,?,?)",UUID.randomUUID(),tenant.id(),"same-code","Duplicate"));
   assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc().update("INSERT INTO department(id,tenant_id,code,name) VALUES (?,?,?,?)",UUID.randomUUID(),UUID.randomUUID(),"unknown-tenant","Orphan"));
  } finally {pool.shutdownNow();}
 }
 @Test void departmentRenameHttpValidationAndIsolation(){
  var a=service.bootstrap("department-edit-a","Edit Center A","admin",PASSWORD);
  var b=service.bootstrap("department-edit-b","Edit Center B","admin",PASSWORD);
  var h=token(service.login("department-edit-a","admin",PASSWORD).token());
  var base="/api/tenants/"+a.id()+"/departments";
  var created=http.exchange(base,HttpMethod.POST,new HttpEntity<>(Map.of("code","imaging","name","Synthetic Imaging"),h),Map.class);
  assertEquals(201,created.getStatusCode().value());
  String id=created.getBody().get("id").toString();
  assertEquals(1L,((Number)created.getBody().get("version")).longValue());
  var patched=http.exchange(base+"/"+id,HttpMethod.PATCH,new HttpEntity<>(Map.of("name","Synthetic Imaging Updated","expectedVersion",1L),h),Map.class);
  assertEquals(200,patched.getStatusCode().value());
  assertEquals("Synthetic Imaging Updated",patched.getBody().get("name"));
  assertEquals("imaging",patched.getBody().get("code"));
  assertEquals(2L,((Number)patched.getBody().get("version")).longValue());
  var fetched=http.exchange(base+"/"+id,HttpMethod.GET,new HttpEntity<>(h),Map.class);
  assertEquals(2L,((Number)fetched.getBody().get("version")).longValue());
  assertEquals(409,http.exchange(base+"/"+id,HttpMethod.PATCH,new HttpEntity<>(Map.of("name","Stale Name","expectedVersion",1L),h),String.class).getStatusCode().value());
  for(var bad:List.of(Map.of("name"," ","expectedVersion",2L),Map.of("name","x".repeat(121),"expectedVersion",2L),Map.of("name","Good"),Map.of("name","Good","expectedVersion",0L))) {
   assertEquals(400,http.exchange(base+"/"+id,HttpMethod.PATCH,new HttpEntity<>(bad,h),String.class).getStatusCode().value());
  }
  assertEquals(404,http.exchange(base+"/"+UUID.randomUUID(),HttpMethod.PATCH,new HttpEntity<>(Map.of("name","Missing","expectedVersion",1L),h),String.class).getStatusCode().value());
  assertEquals(401,http.exchange(base+"/"+id,HttpMethod.PATCH,new HttpEntity<>(Map.of("name","Anonymous","expectedVersion",2L)),String.class).getStatusCode().value());
  assertEquals(403,http.exchange("/api/tenants/"+b.id()+"/departments/"+id,HttpMethod.PATCH,new HttpEntity<>(Map.of("name","Intrusion","expectedVersion",2L),h),String.class).getStatusCode().value());
  var hb=token(service.login("department-edit-b","admin",PASSWORD).token());
  assertEquals(404,http.exchange("/api/tenants/"+b.id()+"/departments/"+id,HttpMethod.PATCH,new HttpEntity<>(Map.of("name","Missing","expectedVersion",1L),hb),String.class).getStatusCode().value());
  assertEquals("Synthetic Imaging Updated",jdbc().queryForObject("SELECT name FROM department WHERE id=?",String.class,UUID.fromString(id)));
  assertEquals(2L,jdbc().queryForObject("SELECT version FROM department WHERE id=?",Long.class,UUID.fromString(id)));
  assertEquals("imaging",jdbc().queryForObject("SELECT code FROM department WHERE id=?",String.class,UUID.fromString(id)));
  assertEquals(1L,jdbc().queryForObject("SELECT version FROM tenant WHERE id=?",Long.class,a.id()));
  assertEquals("Edit Center B",jdbc().queryForObject("SELECT name FROM tenant WHERE id=?",String.class,b.id()));
 }
 @Test void departmentRenameConcurrencyFailureAndRevocation() throws Exception {
  var tenant=service.bootstrap("department-edit-race","Edit Race Center","admin",PASSWORD);
  var raw=service.login("department-edit-race","admin",PASSWORD).token();
  var base="/api/tenants/"+tenant.id()+"/departments";
  var created=http.exchange(base,HttpMethod.POST,new HttpEntity<>(Map.of("code","race-dept","name","Original Name"),token(raw)),Map.class);
  assertEquals(201,created.getStatusCode().value());
  String id=created.getBody().get("id").toString();
  var pool=Executors.newFixedThreadPool(2);var gate=new CountDownLatch(1);var names=List.of("Concurrent A","Concurrent B");var next=new java.util.concurrent.atomic.AtomicInteger();
  try {
   Callable<Integer> action=()->{gate.await();return http.exchange(base+"/"+id,HttpMethod.PATCH,new HttpEntity<>(Map.of("name",names.get(next.getAndIncrement()),"expectedVersion",1L),token(raw)),String.class).getStatusCode().value();};
   var first=pool.submit(action);var second=pool.submit(action);gate.countDown();
   var statuses=Set.of(first.get(15,TimeUnit.SECONDS),second.get(15,TimeUnit.SECONDS));
   assertEquals(Set.of(200,409),statuses);
   assertEquals(2L,jdbc().queryForObject("SELECT version FROM department WHERE id=?",Long.class,UUID.fromString(id)));
   var winner=jdbc().queryForObject("SELECT name FROM department WHERE id=?",String.class,UUID.fromString(id));
   assertTrue(names.contains(winner));
   jdbc().execute("CREATE FUNCTION fail_department_update() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic department update failure'; END $$");
   jdbc().execute("CREATE TRIGGER fail_department_update BEFORE UPDATE ON department FOR EACH ROW EXECUTE FUNCTION fail_department_update()");
   try {assertEquals(500,http.exchange(base+"/"+id,HttpMethod.PATCH,new HttpEntity<>(Map.of("name","After Failure","expectedVersion",2L),token(raw)),String.class).getStatusCode().value());}
   finally {jdbc().execute("DROP TRIGGER fail_department_update ON department");}
   assertEquals(winner,jdbc().queryForObject("SELECT name FROM department WHERE id=?",String.class,UUID.fromString(id)));
   assertEquals(2L,jdbc().queryForObject("SELECT version FROM department WHERE id=?",Long.class,UUID.fromString(id)));
   service.logout(raw);
   assertEquals(401,http.exchange(base+"/"+id,HttpMethod.PATCH,new HttpEntity<>(Map.of("name","After Logout","expectedVersion",2L),token(raw)),String.class).getStatusCode().value());
   assertEquals(winner,jdbc().queryForObject("SELECT name FROM department WHERE id=?",String.class,UUID.fromString(id)));
   assertEquals(2L,jdbc().queryForObject("SELECT version FROM department WHERE id=?",Long.class,UUID.fromString(id)));
   assertEquals(1L,jdbc().queryForObject("SELECT version FROM tenant WHERE id=?",Long.class,tenant.id()));
  } finally {pool.shutdownNow();}
 }
 @Test void roomsHttpIsolationValidationAndPagination(){
  var a=service.bootstrap("room-a","Room Center A","admin",PASSWORD);
  var b=service.bootstrap("room-b","Room Center B","admin",PASSWORD);
  var h=token(service.login("room-a","admin",PASSWORD).token());
  var deptBase="/api/tenants/"+a.id()+"/departments";
  var dept=http.exchange(deptBase,HttpMethod.POST,new HttpEntity<>(Map.of("code","imaging","name","Imaging"),h),Map.class);
  assertEquals(201,dept.getStatusCode().value());
  String deptId=dept.getBody().get("id").toString();
  var base=deptBase+"/"+deptId+"/rooms";
  var created=http.exchange(base,HttpMethod.POST,new HttpEntity<>(Map.of("code","ct-room","name","CT Room"),h),Map.class);
  assertEquals(201,created.getStatusCode().value());
  String roomId=created.getBody().get("id").toString();
  assertEquals(deptId,created.getBody().get("departmentId").toString());
  assertEquals("ct-room",created.getBody().get("code"));
  assertEquals("CT Room",created.getBody().get("name"));
  assertEquals(409,http.exchange(base,HttpMethod.POST,new HttpEntity<>(Map.of("code","ct-room","name","Duplicate"),h),String.class).getStatusCode().value());
  for(var bad:List.of(Map.of("code","ROOM","name","Bad"),Map.of("code","ok-room","name"," "))) {
   assertEquals(400,http.exchange(base,HttpMethod.POST,new HttpEntity<>(bad,h),String.class).getStatusCode().value());
  }
  assertEquals(200,http.exchange(base+"/"+roomId,HttpMethod.GET,new HttpEntity<>(h),Map.class).getStatusCode().value());
  assertEquals(200,http.exchange(base+"/by-code/ct-room",HttpMethod.GET,new HttpEntity<>(h),Map.class).getStatusCode().value());
  var page=http.exchange(base+"?limit=1&offset=0",HttpMethod.GET,new HttpEntity<>(h),Map.class);
  assertEquals(200,page.getStatusCode().value());
  assertEquals(1,((List<?>)page.getBody().get("items")).size());
  assertEquals(false,page.getBody().get("hasMore"));
  assertEquals(400,http.exchange(base+"?limit=101",HttpMethod.GET,new HttpEntity<>(h),String.class).getStatusCode().value());
  assertEquals(401,http.exchange(base,HttpMethod.POST,new HttpEntity<>(Map.of("code","anon-room","name","Anonymous")),String.class).getStatusCode().value());
  var actorB=service.authenticate(service.login("room-b","admin",PASSWORD).token());
  var deptB=service.createDepartment(actorB,b.id(),"lab","Lab");
  assertEquals(403,http.exchange("/api/tenants/"+b.id()+"/departments/"+deptB.id()+"/rooms",HttpMethod.POST,new HttpEntity<>(Map.of("code","ct-room","name","Intrusion"),h),String.class).getStatusCode().value());
  var hb=token(service.login("room-b","admin",PASSWORD).token());
  var baseB="/api/tenants/"+b.id()+"/departments/"+deptB.id()+"/rooms";
  assertEquals(201,http.exchange(baseB,HttpMethod.POST,new HttpEntity<>(Map.of("code","ct-room","name","B CT Room"),hb),Map.class).getStatusCode().value());
  assertEquals(404,http.exchange(baseB+"/"+roomId,HttpMethod.GET,new HttpEntity<>(hb),String.class).getStatusCode().value());
  assertEquals(404,http.exchange(deptBase+"/"+UUID.randomUUID()+"/rooms",HttpMethod.POST,new HttpEntity<>(Map.of("code","missing-room","name","Missing"),h),String.class).getStatusCode().value());
  var malformed=new HttpHeaders();malformed.putAll(h);malformed.setContentType(MediaType.APPLICATION_JSON);
  assertEquals(400,http.exchange(base,HttpMethod.POST,new HttpEntity<>("{",malformed),String.class).getStatusCode().value());
  assertEquals(1,jdbc().queryForObject("SELECT count(*) FROM exam_room WHERE tenant_id=?",Integer.class,a.id()));
  assertEquals(1,jdbc().queryForObject("SELECT count(*) FROM exam_room WHERE tenant_id=?",Integer.class,b.id()));
 }
 @Test void roomConcurrentCreationFailureAndRevocation() throws Exception {
  var tenant=service.bootstrap("room-race","Room Race Center","admin",PASSWORD);
  var raw=service.login("room-race","admin",PASSWORD).token();
  var deptBase="/api/tenants/"+tenant.id()+"/departments";
  var dept=http.exchange(deptBase,HttpMethod.POST,new HttpEntity<>(Map.of("code","race","name","Race Department"),token(raw)),Map.class);
  assertEquals(201,dept.getStatusCode().value());
  String deptId=dept.getBody().get("id").toString();
  var base=deptBase+"/"+deptId+"/rooms";
  var pool=Executors.newFixedThreadPool(2);var gate=new CountDownLatch(1);
  try {
   Callable<Integer> action=()->{gate.await();return http.exchange(base,HttpMethod.POST,new HttpEntity<>(Map.of("code","race-room","name","Concurrent"),token(raw)),String.class).getStatusCode().value();};
   var first=pool.submit(action);var second=pool.submit(action);gate.countDown();
   assertEquals(Set.of(201,409),Set.of(first.get(15,TimeUnit.SECONDS),second.get(15,TimeUnit.SECONDS)));
   assertEquals(1,jdbc().queryForObject("SELECT count(*) FROM exam_room WHERE tenant_id=? AND code='race-room'",Integer.class,tenant.id()));
   jdbc().execute("CREATE FUNCTION fail_room_insert() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic room insert failure'; END $$");
   jdbc().execute("CREATE TRIGGER fail_room_insert AFTER INSERT ON exam_room FOR EACH ROW EXECUTE FUNCTION fail_room_insert()");
   try {assertEquals(500,http.exchange(base,HttpMethod.POST,new HttpEntity<>(Map.of("code","fail-room","name","Fails"),token(raw)),String.class).getStatusCode().value());}
   finally {jdbc().execute("DROP TRIGGER fail_room_insert ON exam_room");}
   assertEquals(1,jdbc().queryForObject("SELECT count(*) FROM exam_room WHERE tenant_id=?",Integer.class,tenant.id()));
   service.logout(raw);
   assertEquals(401,http.exchange(base,HttpMethod.POST,new HttpEntity<>(Map.of("code","after-logout","name","Denied"),token(raw)),String.class).getStatusCode().value());
   assertEquals(1,jdbc().queryForObject("SELECT count(*) FROM exam_room WHERE tenant_id=?",Integer.class,tenant.id()));
  } finally {pool.shutdownNow();}
 }
 @Test void departmentFailuresAndRevocationHaveNoSideEffects(){
  var tenant=service.bootstrap("department-fail","Failure Center","admin",PASSWORD);
  var raw=service.login("department-fail","admin",PASSWORD).token();var actor=service.authenticate(raw);
  jdbc().execute("CREATE FUNCTION fail_department() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic department failure'; END $$");
  jdbc().execute("CREATE TRIGGER fail_department AFTER INSERT ON department FOR EACH ROW EXECUTE FUNCTION fail_department()");
  try {assertThrows(Exception.class,()->service.createDepartment(actor,tenant.id(),"failure-code","Fails"));}
  finally {jdbc().execute("DROP TRIGGER fail_department ON department");}
  assertEquals(0,jdbc().queryForObject("SELECT count(*) FROM department WHERE tenant_id=?",Integer.class,tenant.id()));
  service.logout(raw);
  assertThrows(IdentityService.Denied.class,()->service.createDepartment(actor,tenant.id(),"revoked-code","Denied"));
  assertEquals(0,jdbc().queryForObject("SELECT count(*) FROM department WHERE tenant_id=?",Integer.class,tenant.id()));
 }
}
