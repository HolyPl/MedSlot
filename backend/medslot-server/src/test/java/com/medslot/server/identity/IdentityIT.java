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
 @Test void passwordResetIsVersionedAtomicAndRevokesEverySession() throws Exception {
  var t=service.bootstrap("password-reset","Synthetic Reset","admin",PASSWORD);var raw=service.login(t.key(),"admin",PASSWORD).token();var actor=service.authenticate(raw);var h=token(raw);
  var d=service.createDepartment(actor,t.id(),"imaging","Synthetic");var f=service.createStaff(actor,t.id(),d.id(),"worker","Synthetic");var account=service.createStaffAccount(actor,t.id(),f.id(),"worker",PASSWORD);
  var old1=service.login(t.key(),"worker",PASSWORD).token();var old2=service.login(t.key(),"worker",PASSWORD).token();
  var path="/api/tenants/"+t.id()+"/accounts/"+account.principalId()+"/password";var replacement="Synthetic-replacement-92";
  assertEquals(401,http.exchange(path,HttpMethod.PUT,new HttpEntity<>(Map.of("password",replacement,"expectedVersion",1)),String.class).getStatusCode().value());
  assertEquals(403,http.exchange(path,HttpMethod.PUT,new HttpEntity<>(Map.of("password",replacement,"expectedVersion",1),token(old1)),String.class).getStatusCode().value());
  assertEquals(400,http.exchange(path,HttpMethod.PUT,new HttpEntity<>(Map.of("password","short","expectedVersion",1),h),String.class).getStatusCode().value());
  assertEquals(400,http.exchange(path,HttpMethod.PUT,new HttpEntity<>(Map.of("password","密".repeat(25),"expectedVersion",1),h),String.class).getStatusCode().value());
  assertEquals(400,http.exchange(path,HttpMethod.PUT,new HttpEntity<>(Map.of("password",replacement),h),String.class).getStatusCode().value());
  var gate=new CountDownLatch(1);try(var pool=Executors.newFixedThreadPool(2)) {
   var jobs=new ArrayList<Future<Integer>>();for(int i=0;i<2;i++)jobs.add(pool.submit(()->{gate.await();return http.exchange(path,HttpMethod.PUT,new HttpEntity<>(Map.of("password",replacement,"expectedVersion",1),h),String.class).getStatusCode().value();}));
   gate.countDown();var results=new HashSet<Integer>();for(var job:jobs)results.add(job.get(20,TimeUnit.SECONDS));assertEquals(Set.of(200,409),results);
  }
  for(var old:List.of(old1,old2))assertEquals(401,http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(token(old)),String.class).getStatusCode().value());
  assertEquals(401,http.postForEntity("/api/auth/login",new IdentityController.Credentials(t.key(),"worker",PASSWORD),String.class).getStatusCode().value());
  var fresh=service.login(t.key(),"worker",replacement).token();var before=jdbc().queryForMap("SELECT * FROM principal WHERE id=?",account.principalId());
  assertEquals(2L,((Number)before.get("version")).longValue());assertNotEquals(replacement,before.get("password_hash"));
  jdbc().execute("CREATE FUNCTION fail_password_revoke() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic revoke failure'; END $$");jdbc().execute("CREATE TRIGGER fail_password_revoke BEFORE UPDATE ON auth_session FOR EACH ROW EXECUTE FUNCTION fail_password_revoke()");
  try {assertEquals(500,http.exchange(path,HttpMethod.PUT,new HttpEntity<>(Map.of("password","Synthetic-failed-reset-93","expectedVersion",2),h),String.class).getStatusCode().value());}
  finally {jdbc().execute("DROP TRIGGER fail_password_revoke ON auth_session");jdbc().execute("DROP FUNCTION fail_password_revoke()");}
  assertEquals(before,jdbc().queryForMap("SELECT * FROM principal WHERE id=?",account.principalId()));assertEquals(200,http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(token(fresh)),Map.class).getStatusCode().value());
  var other=service.bootstrap("reset-other","Other","admin",PASSWORD);
  assertEquals(403,http.exchange(path.replace(t.id().toString(),other.id().toString()),HttpMethod.PUT,new HttpEntity<>(Map.of("password",replacement,"expectedVersion",2),h),String.class).getStatusCode().value());
  assertEquals(404,http.exchange(path.replace(account.principalId().toString(),UUID.randomUUID().toString()),HttpMethod.PUT,new HttpEntity<>(Map.of("password",replacement,"expectedVersion",2),h),String.class).getStatusCode().value());
  service.setAccountActive(actor,t.id(),account.principalId(),false,2L);
  assertEquals(200,http.exchange(path,HttpMethod.PUT,new HttpEntity<>(Map.of("password",replacement,"expectedVersion",3),h),Map.class).getStatusCode().value());
  assertFalse(jdbc().queryForObject("SELECT active FROM principal WHERE id=?",Boolean.class,account.principalId()));
  assertEquals(401,http.postForEntity("/api/auth/login",new IdentityController.Credentials(t.key(),"worker",replacement),String.class).getStatusCode().value());
  var self="/api/tenants/"+t.id()+"/accounts/"+actor.id()+"/password";
  var selfResult=http.exchange(self,HttpMethod.PUT,new HttpEntity<>(Map.of("password",replacement,"expectedVersion",1),h),Map.class);
  assertEquals(200,selfResult.getStatusCode().value());assertFalse(selfResult.getBody().containsKey("passwordHash"));assertFalse(selfResult.getBody().containsKey("password"));
  assertEquals(401,http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(h),String.class).getStatusCode().value());
  assertThrows(IdentityService.Denied.class,()->service.setAccountActive(actor,t.id(),account.principalId(),false,2L));
 }
 @Test void twoAdminDisableRaceKeepsOneEffectiveAdmin() throws Exception {
  var t=service.bootstrap("admin-disable-race","Synthetic","admin",PASSWORD);var a=service.authenticate(service.login(t.key(),"admin",PASSWORD).token());
  var d=service.createDepartment(a,t.id(),"imaging","Synthetic");var f=service.createStaff(a,t.id(),d.id(),"second","Synthetic");
  var second=service.createStaffAccount(a,t.id(),f.id(),"second",PASSWORD);
  var granted=service.replaceAccountRoles(a,t.id(),second.principalId(),List.of("ADMIN"),1L);
  assertEquals(List.of("ADMIN"),granted.roles());
  var versions=Map.of(a.id(),1L,second.principalId(),granted.version());
  var gate=new CountDownLatch(1);try(var pool=Executors.newFixedThreadPool(2)) {
   var jobs=new ArrayList<Future<Boolean>>();for(var id:List.of(a.id(),second.principalId()))jobs.add(pool.submit(()->{gate.await();try {service.setAccountActive(a,t.id(),id,false,versions.get(id));return true;}catch(IdentityService.Denied|IdentityService.Conflict e){return false;}}));
   gate.countDown();int successes=0;for(var job:jobs)if(job.get(20,TimeUnit.SECONDS))successes++;assertEquals(1,successes);
  }
  assertEquals(1,jdbc().queryForObject("SELECT count(*) FROM principal p JOIN principal_role r ON r.principal_id=p.id AND r.tenant_id=p.tenant_id WHERE p.tenant_id=? AND p.active AND r.role='ADMIN'",Integer.class,t.id()));
 }
 @Test void accountStateRevokesSessionsAndProtectsLastAdmin() throws Exception {
  var tenant=service.bootstrap("account-state","Synthetic State","admin",PASSWORD);var raw=service.login(tenant.key(),"admin",PASSWORD).token();var admin=service.authenticate(raw);var h=token(raw);
  var dept=service.createDepartment(admin,tenant.id(),"imaging","Synthetic");var staff=service.createStaff(admin,tenant.id(),dept.id(),"tech-01","Synthetic");
  var created=http.exchange("/api/tenants/"+tenant.id()+"/staff/"+staff.id()+"/account",HttpMethod.POST,new HttpEntity<>(Map.of("username","worker","password",PASSWORD),h),Map.class).getBody();
  var id=created.get("principalId").toString();var path="/api/tenants/"+tenant.id()+"/accounts/"+id;
  var workerRaw=service.login(tenant.key(),"worker",PASSWORD).token();
  assertEquals(403,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(Map.of("active",false,"expectedVersion",1),token(workerRaw)),String.class).getStatusCode().value());
  assertEquals(200,http.exchange(path,HttpMethod.GET,new HttpEntity<>(h),Map.class).getStatusCode().value());
  assertEquals(400,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(Map.of("expectedVersion",1),h),String.class).getStatusCode().value());
  var gate=new CountDownLatch(1);try(var pool=Executors.newFixedThreadPool(2)) {
   var jobs=new ArrayList<Future<Integer>>();for(int i=0;i<2;i++)jobs.add(pool.submit(()->{gate.await();return http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(Map.of("active",false,"expectedVersion",1),h),String.class).getStatusCode().value();}));
   gate.countDown();var states=new HashSet<Integer>();for(var job:jobs)states.add(job.get(20,TimeUnit.SECONDS));assertEquals(Set.of(200,409),states);
  }
  assertEquals(401,http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(token(workerRaw)),String.class).getStatusCode().value());
  assertEquals(0,jdbc().queryForObject("SELECT count(*) FROM auth_session WHERE principal_id=? AND revoked_at IS NULL",Integer.class,UUID.fromString(id)));
  assertEquals(200,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(Map.of("active",true,"expectedVersion",2),h),Map.class).getStatusCode().value());
  assertEquals(401,http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(token(workerRaw)),String.class).getStatusCode().value());
  var fresh=service.login(tenant.key(),"worker",PASSWORD).token();
  jdbc().execute("CREATE FUNCTION fail_revoke() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic revoke failure'; END $$");jdbc().execute("CREATE TRIGGER fail_revoke BEFORE UPDATE ON auth_session FOR EACH ROW EXECUTE FUNCTION fail_revoke()");
  try {assertEquals(500,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(Map.of("active",false,"expectedVersion",3),h),String.class).getStatusCode().value());}
  finally {jdbc().execute("DROP TRIGGER fail_revoke ON auth_session");jdbc().execute("DROP FUNCTION fail_revoke()");}
  assertEquals(3L,jdbc().queryForObject("SELECT version FROM principal WHERE id=?",Long.class,UUID.fromString(id)));assertTrue(jdbc().queryForObject("SELECT active FROM principal WHERE id=?",Boolean.class,UUID.fromString(id)));
  assertEquals(200,http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(token(fresh)),Map.class).getStatusCode().value());
  var selfPath="/api/tenants/"+tenant.id()+"/accounts/"+admin.id();
  assertEquals(409,http.exchange(selfPath,HttpMethod.PATCH,new HttpEntity<>(Map.of("active",false,"expectedVersion",1),h),String.class).getStatusCode().value());
  var other=service.bootstrap("state-other","Other","admin",PASSWORD);
  assertEquals(403,http.exchange(path.replace(tenant.id().toString(),other.id().toString()),HttpMethod.PATCH,new HttpEntity<>(Map.of("active",false,"expectedVersion",3),h),String.class).getStatusCode().value());
  assertEquals(404,http.exchange("/api/tenants/"+tenant.id()+"/accounts/"+UUID.randomUUID(),HttpMethod.PATCH,new HttpEntity<>(Map.of("active",false,"expectedVersion",1),h),String.class).getStatusCode().value());
 }
 @Test void roleSetManagementIsVersionedAtomicAndRevokesSessions() throws Exception {
  var t=service.bootstrap("role-set","Synthetic Roles","admin",PASSWORD);
  var raw=service.login(t.key(),"admin",PASSWORD).token();var admin=service.authenticate(raw);var h=token(raw);
  var dept=service.createDepartment(admin,t.id(),"imaging","Imaging");
  var staffA=service.createStaff(admin,t.id(),dept.id(),"role-a","Role A");
  var staffB=service.createStaff(admin,t.id(),dept.id(),"role-b","Role B");
  var accountA=service.createStaffAccount(admin,t.id(),staffA.id(),"role-a",PASSWORD);
  var accountB=service.createStaffAccount(admin,t.id(),staffB.id(),"role-b",PASSWORD);
  var aRaw=service.login(t.key(),"role-a",PASSWORD).token();
  var bRaw=service.login(t.key(),"role-b",PASSWORD).token();
  var pathA="/api/tenants/"+t.id()+"/accounts/"+accountA.principalId()+"/roles";
  var pathB="/api/tenants/"+t.id()+"/accounts/"+accountB.principalId()+"/roles";
  var grant=Map.of("roles",List.of("ADMIN","EXAM_STAFF"),"expectedVersion",1);

  assertEquals(401,http.exchange(pathA,HttpMethod.PUT,new HttpEntity<>(grant),String.class).getStatusCode().value());
  assertEquals(403,http.exchange(pathA,HttpMethod.PUT,new HttpEntity<>(grant,token(aRaw)),String.class).getStatusCode().value());
  for(var bad:List.of(
    Map.of("roles",List.of(),"expectedVersion",1),
    Map.of("roles",List.of("ADMIN","ADMIN"),"expectedVersion",1),
    Map.of("roles",List.of("OWNER"),"expectedVersion",1),
    Map.of("roles",List.of("ADMIN")),
    Map.of("roles",List.of("ADMIN"),"expectedVersion",0))) {
   assertEquals(400,http.exchange(pathA,HttpMethod.PUT,new HttpEntity<>(bad,h),String.class).getStatusCode().value());
  }
  // EXAM_STAFF requires a staff binding; the initial unbound ADMIN cannot receive it.
  assertEquals(400,http.exchange("/api/tenants/"+t.id()+"/accounts/"+admin.id()+"/roles",HttpMethod.PUT,
    new HttpEntity<>(Map.of("roles",List.of("EXAM_STAFF"),"expectedVersion",1),h),String.class).getStatusCode().value());
  var other=service.bootstrap("role-other","Other Roles","admin",PASSWORD);
  assertEquals(403,http.exchange(pathA.replace(t.id().toString(),other.id().toString()),HttpMethod.PUT,new HttpEntity<>(grant,h),String.class).getStatusCode().value());
  assertEquals(404,http.exchange("/api/tenants/"+t.id()+"/accounts/"+UUID.randomUUID()+"/roles",HttpMethod.PUT,new HttpEntity<>(grant,h),String.class).getStatusCode().value());

  var granted=http.exchange(pathA,HttpMethod.PUT,new HttpEntity<>(grant,h),Map.class);
  assertEquals(200,granted.getStatusCode().value());
  assertEquals(List.of("ADMIN","EXAM_STAFF"),granted.getBody().get("roles"));
  assertEquals(2L,((Number)granted.getBody().get("version")).longValue());
  assertEquals(401,http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(token(aRaw)),String.class).getStatusCode().value());
  var aNew=service.login(t.key(),"role-a",PASSWORD).token();
  var me=http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(token(aNew)),Map.class);
  assertEquals(200,me.getStatusCode().value());
  assertEquals(List.of("ADMIN","EXAM_STAFF"),me.getBody().get("roles"));
  assertEquals(403,http.exchange(pathA,HttpMethod.PUT,new HttpEntity<>(Map.of("roles",List.of("EXAM_STAFF"),"expectedVersion",2),token(bRaw)),String.class).getStatusCode().value());
  assertEquals(409,http.exchange(pathA,HttpMethod.PUT,new HttpEntity<>(Map.of("roles",List.of("ADMIN"),"expectedVersion",1),h),String.class).getStatusCode().value());

  var gate=new CountDownLatch(1);try(var pool=Executors.newFixedThreadPool(2)) {
   var jobs=new ArrayList<Future<Integer>>();for(int i=0;i<2;i++)jobs.add(pool.submit(()->{gate.await();return http.exchange(pathB,HttpMethod.PUT,new HttpEntity<>(grant,h),String.class).getStatusCode().value();}));
   gate.countDown();var results=new HashSet<Integer>();for(var job:jobs)results.add(job.get(20,TimeUnit.SECONDS));assertEquals(Set.of(200,409),results);
  }
  assertEquals(2L,jdbc().queryForObject("SELECT version FROM principal WHERE id=?",Long.class,accountB.principalId()));
  assertEquals(2,jdbc().queryForObject("SELECT count(*) FROM principal_role WHERE tenant_id=? AND principal_id=?",Integer.class,t.id(),accountB.principalId()));

  jdbc().execute("CREATE FUNCTION fail_role_insert() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic role insert failure'; END $$");
  jdbc().execute("CREATE TRIGGER fail_role_insert BEFORE INSERT ON principal_role FOR EACH ROW EXECUTE FUNCTION fail_role_insert()");
  try {assertEquals(500,http.exchange(pathA,HttpMethod.PUT,new HttpEntity<>(Map.of("roles",List.of("ADMIN"),"expectedVersion",2),h),String.class).getStatusCode().value());}
  finally {jdbc().execute("DROP TRIGGER fail_role_insert ON principal_role");jdbc().execute("DROP FUNCTION fail_role_insert()");}
  assertEquals(2L,jdbc().queryForObject("SELECT version FROM principal WHERE id=?",Long.class,accountA.principalId()));
  assertEquals(Set.of("ADMIN","EXAM_STAFF"),new HashSet<>(jdbc().queryForList(
    "SELECT role FROM principal_role WHERE tenant_id=? AND principal_id=?",String.class,t.id(),accountA.principalId())));

  var demoted=http.exchange(pathA,HttpMethod.PUT,new HttpEntity<>(Map.of("roles",List.of("ADMIN"),"expectedVersion",2),h),Map.class);
  assertEquals(200,demoted.getStatusCode().value());
  assertEquals(List.of("ADMIN"),demoted.getBody().get("roles"));
  assertEquals(3L,((Number)demoted.getBody().get("version")).longValue());
  assertEquals(401,http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(token(aNew)),String.class).getStatusCode().value());
 }

 @Test void lastAdminRoleRemovalAndDemotionRaceAreProtected() throws Exception {
  var t=service.bootstrap("last-admin-role","Synthetic Last","admin",PASSWORD);
  var adminRaw=service.login(t.key(),"admin",PASSWORD).token();var admin=service.authenticate(adminRaw);var h=token(adminRaw);
  var dept=service.createDepartment(admin,t.id(),"imaging","Imaging");
  var staff=service.createStaff(admin,t.id(),dept.id(),"second-admin","Second Admin");
  var account=service.createStaffAccount(admin,t.id(),staff.id(),"second-admin",PASSWORD);
  service.replaceAccountRoles(admin,t.id(),account.principalId(),List.of("ADMIN"),1L);
  var secondRaw=service.login(t.key(),"second-admin",PASSWORD).token();var secondH=token(secondRaw);
  assertEquals(200,http.exchange("/api/tenants/"+t.id()+"/accounts/"+admin.id(),HttpMethod.PATCH,
    new HttpEntity<>(Map.of("active",false,"expectedVersion",1),h),Map.class).getStatusCode().value());
  var selfPath="/api/tenants/"+t.id()+"/accounts/"+account.principalId()+"/roles";
  // The initial administrator is now inactive, so this account is the last effective ADMIN.
  assertEquals(409,http.exchange(selfPath,HttpMethod.PUT,new HttpEntity<>(Map.of("roles",List.of("EXAM_STAFF"),"expectedVersion",2),secondH),String.class).getStatusCode().value());
  assertEquals(List.of("ADMIN"),jdbc().queryForList("SELECT role FROM principal_role WHERE tenant_id=? AND principal_id=?",String.class,t.id(),account.principalId()));

  var race=service.bootstrap("role-demote-race","Synthetic Race","admin",PASSWORD);
  var raceAdminRaw=service.login(race.key(),"admin",PASSWORD).token();var raceAdmin=service.authenticate(raceAdminRaw);var raceH=token(raceAdminRaw);
  var raceDept=service.createDepartment(raceAdmin,race.id(),"imaging","Imaging");
  var raceStaffA=service.createStaff(raceAdmin,race.id(),raceDept.id(),"admin-a","Admin A");
  var raceStaffB=service.createStaff(raceAdmin,race.id(),raceDept.id(),"admin-b","Admin B");
  var raceA=service.createStaffAccount(raceAdmin,race.id(),raceStaffA.id(),"admin-a",PASSWORD);
  var raceB=service.createStaffAccount(raceAdmin,race.id(),raceStaffB.id(),"admin-b",PASSWORD);
  service.replaceAccountRoles(raceAdmin,race.id(),raceA.principalId(),List.of("ADMIN"),1L);
  service.replaceAccountRoles(raceAdmin,race.id(),raceB.principalId(),List.of("ADMIN"),1L);
  assertEquals(200,http.exchange("/api/tenants/"+race.id()+"/accounts/"+raceAdmin.id(),HttpMethod.PATCH,
    new HttpEntity<>(Map.of("active",false,"expectedVersion",1),raceH),Map.class).getStatusCode().value());
  var aRaw=service.login(race.key(),"admin-a",PASSWORD).token();var bRaw=service.login(race.key(),"admin-b",PASSWORD).token();
  var aPath="/api/tenants/"+race.id()+"/accounts/"+raceA.principalId()+"/roles";var bPath="/api/tenants/"+race.id()+"/accounts/"+raceB.principalId()+"/roles";
  var gate=new CountDownLatch(1);try(var pool=Executors.newFixedThreadPool(2)) {
   var jobs=new ArrayList<Future<Integer>>();
   jobs.add(pool.submit(()->{gate.await();return http.exchange(aPath,HttpMethod.PUT,new HttpEntity<>(Map.of("roles",List.of("EXAM_STAFF"),"expectedVersion",2),token(aRaw)),String.class).getStatusCode().value();}));
   jobs.add(pool.submit(()->{gate.await();return http.exchange(bPath,HttpMethod.PUT,new HttpEntity<>(Map.of("roles",List.of("EXAM_STAFF"),"expectedVersion",2),token(bRaw)),String.class).getStatusCode().value();}));
   gate.countDown();var results=new HashSet<Integer>();for(var job:jobs)results.add(job.get(20,TimeUnit.SECONDS));assertEquals(Set.of(200,409),results);
  }
  assertEquals(1,jdbc().queryForObject("SELECT count(*) FROM principal p JOIN principal_role r ON r.principal_id=p.id AND r.tenant_id=p.tenant_id WHERE p.tenant_id=? AND p.active AND r.role='ADMIN'",Integer.class,race.id()));
  var aMe=http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(token(aRaw)),String.class).getStatusCode().value();
  var bMe=http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(token(bRaw)),String.class).getStatusCode().value();
  assertEquals(Set.of(200,401),new HashSet<>(List.of(aMe,bMe)));
 }

 @Test void examStaffCanReadOnlyOwnDepartmentAndStaffProfile() throws Exception {
  var t=service.bootstrap("scope-center","Synthetic Scope","admin",PASSWORD);
  var adminRaw=service.login(t.key(),"admin",PASSWORD).token();var admin=service.authenticate(adminRaw);var h=token(adminRaw);
  var deptA=service.createDepartment(admin,t.id(),"imaging","Imaging");
  var deptB=service.createDepartment(admin,t.id(),"lab","Laboratory");
  var staffA=service.createStaff(admin,t.id(),deptA.id(),"scope-a","Scope A");
  var staffB=service.createStaff(admin,t.id(),deptB.id(),"scope-b","Scope B");
  var colleague=service.createStaff(admin,t.id(),deptA.id(),"scope-c","Scope C");
  service.createStaffAccount(admin,t.id(),staffA.id(),"scope-a",PASSWORD);
  var staffRaw=service.login(t.key(),"scope-a",PASSWORD).token();var staffHeaders=token(staffRaw);var staffActor=service.authenticate(staffRaw);
  var deptPathA="/api/tenants/"+t.id()+"/departments/"+deptA.id();
  var deptPathB="/api/tenants/"+t.id()+"/departments/"+deptB.id();
  var staffPathA="/api/tenants/"+t.id()+"/departments/"+deptA.id()+"/staff/"+staffA.id();
  var staffPathB="/api/tenants/"+t.id()+"/departments/"+deptB.id()+"/staff/"+staffB.id();
  var colleaguePath="/api/tenants/"+t.id()+"/departments/"+deptA.id()+"/staff/"+colleague.id();

  assertEquals(401,http.exchange(deptPathA,HttpMethod.GET,new HttpEntity<>(new HttpHeaders()),String.class).getStatusCode().value());
  assertEquals(200,http.exchange(deptPathA,HttpMethod.GET,new HttpEntity<>(staffHeaders),Map.class).getStatusCode().value());
  assertEquals(403,http.exchange(deptPathB,HttpMethod.GET,new HttpEntity<>(staffHeaders),String.class).getStatusCode().value());
  assertEquals(200,http.exchange(staffPathA,HttpMethod.GET,new HttpEntity<>(staffHeaders),Map.class).getStatusCode().value());
  assertEquals(403,http.exchange(colleaguePath,HttpMethod.GET,new HttpEntity<>(staffHeaders),String.class).getStatusCode().value());
  assertEquals(403,http.exchange(staffPathB,HttpMethod.GET,new HttpEntity<>(staffHeaders),String.class).getStatusCode().value());
  assertEquals(403,http.exchange(staffPathA.replace(deptA.id().toString(),deptB.id().toString()),HttpMethod.GET,new HttpEntity<>(staffHeaders),String.class).getStatusCode().value());
  assertEquals(403,http.exchange("/api/tenants/"+t.id()+"/departments/"+deptA.id()+"/staff",HttpMethod.GET,new HttpEntity<>(staffHeaders),String.class).getStatusCode().value());
  assertEquals(403,http.exchange("/api/tenants/"+t.id()+"/departments/"+deptA.id()+"/staff/by-code/scope-a",HttpMethod.GET,new HttpEntity<>(staffHeaders),String.class).getStatusCode().value());
  assertEquals(403,http.exchange("/api/tenants/"+t.id()+"/patients",HttpMethod.GET,new HttpEntity<>(staffHeaders),String.class).getStatusCode().value());
  assertEquals(200,http.exchange(deptPathB,HttpMethod.GET,new HttpEntity<>(h),Map.class).getStatusCode().value());
  assertEquals(200,http.exchange(staffPathB,HttpMethod.GET,new HttpEntity<>(h),Map.class).getStatusCode().value());

  var other=service.bootstrap("scope-other","Other Scope","admin",PASSWORD);
  assertEquals(403,http.exchange("/api/tenants/"+other.id()+"/departments/"+deptA.id(),HttpMethod.GET,new HttpEntity<>(staffHeaders),String.class).getStatusCode().value());
  assertEquals(deptA.id(),service.departmentForActor(staffActor,t.id(),deptA.id()).id());
  assertThrows(IdentityService.Denied.class,()->service.departmentForActor(staffActor,t.id(),deptB.id()));
  assertThrows(IdentityService.Denied.class,()->service.staff(staffActor,t.id(),deptA.id(),colleague.id()));
  assertThrows(IdentityService.Denied.class,()->service.staffByCode(staffActor,t.id(),deptA.id(),"scope-a"));
  assertThrows(IdentityService.Denied.class,()->service.staffList(staffActor,t.id(),deptA.id(),50,0));
  assertEquals(staffA.id(),service.staff(staffActor,t.id(),deptA.id(),staffA.id()).id());

  service.logout(staffRaw);
  assertEquals(401,http.exchange(staffPathA,HttpMethod.GET,new HttpEntity<>(staffHeaders),String.class).getStatusCode().value());
  assertThrows(IdentityService.Denied.class,()->service.staff(staffActor,t.id(),deptA.id(),staffA.id()));
 }

 @Test void staffStatusRevokesSessionsAndRollsBack() throws Exception {
  var t=service.bootstrap("staff-status","Synthetic Staff Status","admin",PASSWORD);
  var raw=service.login(t.key(),"admin",PASSWORD).token();var admin=service.authenticate(raw);var h=token(raw);
  var dept=service.createDepartment(admin,t.id(),"imaging","Imaging");
  var staff=service.createStaff(admin,t.id(),dept.id(),"status-a","Status A");
  service.createStaffAccount(admin,t.id(),staff.id(),"status-a",PASSWORD);
  var staffRaw=service.login(t.key(),"status-a",PASSWORD).token();
  var statusPath="/api/tenants/"+t.id()+"/departments/"+dept.id()+"/staff/"+staff.id()+"/status";
  var staffPath="/api/tenants/"+t.id()+"/departments/"+dept.id()+"/staff/"+staff.id();

  assertEquals(401,http.exchange(statusPath,HttpMethod.GET,new HttpEntity<>(new HttpHeaders()),String.class).getStatusCode().value());
  assertEquals(403,http.exchange(statusPath,HttpMethod.GET,new HttpEntity<>(token(staffRaw)),String.class).getStatusCode().value());
  assertEquals(403,http.exchange(statusPath,HttpMethod.PATCH,new HttpEntity<>(Map.of("active",false,"expectedVersion",1),token(staffRaw)),String.class).getStatusCode().value());
  assertEquals(401,http.exchange(statusPath,HttpMethod.PATCH,new HttpEntity<>(Map.of("active",false,"expectedVersion",1)),String.class).getStatusCode().value());
  for(var bad:List.of(
    Map.of("active",false),
    Map.of("expectedVersion",1),
    Map.of("active",false,"expectedVersion",0),
    Map.of("active",List.of(1),"expectedVersion",1))) {
   assertEquals(400,http.exchange(statusPath,HttpMethod.PATCH,new HttpEntity<>(bad,h),String.class).getStatusCode().value());
  }
  assertEquals(409,http.exchange(statusPath,HttpMethod.PATCH,new HttpEntity<>(Map.of("active",false,"expectedVersion",99),h),String.class).getStatusCode().value());
  var disabled=http.exchange(statusPath,HttpMethod.PATCH,new HttpEntity<>(Map.of("active",false,"expectedVersion",1),h),Map.class);
  assertEquals(200,disabled.getStatusCode().value());
  assertEquals(false,disabled.getBody().get("active"));
  assertEquals(2L,((Number)disabled.getBody().get("version")).longValue());
  assertEquals(401,http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(token(staffRaw)),String.class).getStatusCode().value());
  assertEquals(401,http.postForEntity("/api/auth/login",new IdentityController.Credentials(t.key(),"status-a",PASSWORD),String.class).getStatusCode().value());
  assertEquals(200,http.exchange(staffPath,HttpMethod.GET,new HttpEntity<>(h),Map.class).getStatusCode().value());
  var read=http.exchange(statusPath,HttpMethod.GET,new HttpEntity<>(h),Map.class);
  assertEquals(200,read.getStatusCode().value());assertEquals(false,read.getBody().get("active"));

  var enabled=http.exchange(statusPath,HttpMethod.PATCH,new HttpEntity<>(Map.of("active",true,"expectedVersion",2),h),Map.class);
  assertEquals(200,enabled.getStatusCode().value());assertEquals(true,enabled.getBody().get("active"));
  assertEquals(3L,((Number)enabled.getBody().get("version")).longValue());
  assertEquals(401,http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(token(staffRaw)),String.class).getStatusCode().value());
  var staffRaw2=service.login(t.key(),"status-a",PASSWORD).token();
  assertEquals(200,http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(token(staffRaw2)),Map.class).getStatusCode().value());
  // Same-value enable also advances version and revokes the current session.
  assertEquals(200,http.exchange(statusPath,HttpMethod.PATCH,new HttpEntity<>(Map.of("active",true,"expectedVersion",3),h),Map.class).getStatusCode().value());
  assertEquals(401,http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(token(staffRaw2)),String.class).getStatusCode().value());

  var gate=new CountDownLatch(1);try(var pool=Executors.newFixedThreadPool(2)) {
   var jobs=new ArrayList<Future<Integer>>();for(int i=0;i<2;i++)jobs.add(pool.submit(()->{gate.await();return http.exchange(statusPath,HttpMethod.PATCH,new HttpEntity<>(Map.of("active",false,"expectedVersion",4),h),String.class).getStatusCode().value();}));
   gate.countDown();var results=new HashSet<Integer>();for(var job:jobs)results.add(job.get(20,TimeUnit.SECONDS));assertEquals(Set.of(200,409),results);
  }
  assertEquals(false,jdbc().queryForObject("SELECT active FROM staff_member WHERE id=?",Boolean.class,staff.id()));
  assertEquals(5L,jdbc().queryForObject("SELECT version FROM staff_member WHERE id=?",Long.class,staff.id()));

  assertEquals(200,http.exchange(statusPath,HttpMethod.PATCH,new HttpEntity<>(Map.of("active",true,"expectedVersion",5),h),Map.class).getStatusCode().value());
  var staffRaw3=service.login(t.key(),"status-a",PASSWORD).token();
  jdbc().execute("CREATE FUNCTION fail_staff_status_revoke() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic staff revoke failure'; END $$");
  jdbc().execute("CREATE TRIGGER fail_staff_status_revoke BEFORE UPDATE ON auth_session FOR EACH ROW EXECUTE FUNCTION fail_staff_status_revoke()");
  try {assertEquals(500,http.exchange(statusPath,HttpMethod.PATCH,new HttpEntity<>(Map.of("active",false,"expectedVersion",6),h),String.class).getStatusCode().value());}
  finally {jdbc().execute("DROP TRIGGER fail_staff_status_revoke ON auth_session");jdbc().execute("DROP FUNCTION fail_staff_status_revoke()");}
  assertEquals(6L,jdbc().queryForObject("SELECT version FROM staff_member WHERE id=?",Long.class,staff.id()));
  assertEquals(true,jdbc().queryForObject("SELECT active FROM staff_member WHERE id=?",Boolean.class,staff.id()));
  assertEquals(200,http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(token(staffRaw3)),Map.class).getStatusCode().value());

  var other=service.bootstrap("staff-status-other","Other Status","admin",PASSWORD);
  assertEquals(403,http.exchange(statusPath.replace(t.id().toString(),other.id().toString()),HttpMethod.PATCH,new HttpEntity<>(Map.of("active",false,"expectedVersion",6),h),String.class).getStatusCode().value());
  assertEquals(404,http.exchange("/api/tenants/"+t.id()+"/departments/"+dept.id()+"/staff/"+UUID.randomUUID()+"/status",HttpMethod.GET,new HttpEntity<>(h),String.class).getStatusCode().value());
 }

 @Test void staffStatusProtectsLastEffectiveAdmin() throws Exception {
  var t=service.bootstrap("staff-last-admin","Synthetic Staff Admin","admin",PASSWORD);
  var raw=service.login(t.key(),"admin",PASSWORD).token();var admin=service.authenticate(raw);var h=token(raw);
  var dept=service.createDepartment(admin,t.id(),"imaging","Imaging");
  var staff=service.createStaff(admin,t.id(),dept.id(),"staff-admin","Staff Admin");
  var account=service.createStaffAccount(admin,t.id(),staff.id(),"staff-admin",PASSWORD);
  service.replaceAccountRoles(admin,t.id(),account.principalId(),List.of("ADMIN"),1L);
  var staffPath="/api/tenants/"+t.id()+"/departments/"+dept.id()+"/staff/"+staff.id()+"/status";
  var accountPath="/api/tenants/"+t.id()+"/accounts/"+admin.id();
  assertEquals(200,http.exchange(accountPath,HttpMethod.PATCH,new HttpEntity<>(Map.of("active",false,"expectedVersion",1),h),Map.class).getStatusCode().value());
  var staffAdminRaw=service.login(t.key(),"staff-admin",PASSWORD).token();var staffAdminH=token(staffAdminRaw);
  assertEquals(409,http.exchange(staffPath,HttpMethod.PATCH,new HttpEntity<>(Map.of("active",false,"expectedVersion",1),staffAdminH),String.class).getStatusCode().value());
  assertEquals(true,jdbc().queryForObject("SELECT active FROM staff_member WHERE id=?",Boolean.class,staff.id()));
  assertEquals(200,http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(staffAdminH),Map.class).getStatusCode().value());

  // The initial admin is currently inactive; re-enable it through the remaining staff ADMIN.
  assertEquals(200,http.exchange(accountPath,HttpMethod.PATCH,new HttpEntity<>(Map.of("active",true,"expectedVersion",2),staffAdminH),Map.class).getStatusCode().value());
  var adminRaw2=service.login(t.key(),"admin",PASSWORD).token();
  assertEquals(200,http.exchange(staffPath,HttpMethod.PATCH,new HttpEntity<>(Map.of("active",false,"expectedVersion",1),token(adminRaw2)),Map.class).getStatusCode().value());
  assertEquals(401,http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(staffAdminH),String.class).getStatusCode().value());
  assertEquals(401,http.postForEntity("/api/auth/login",new IdentityController.Credentials(t.key(),"staff-admin",PASSWORD),String.class).getStatusCode().value());
  assertFalse(jdbc().queryForObject("SELECT active FROM staff_member WHERE id=?",Boolean.class,staff.id()));
  assertEquals(2L,jdbc().queryForObject("SELECT version FROM staff_member WHERE id=?",Long.class,staff.id()));
  assertTrue(jdbc().queryForObject("SELECT active FROM principal WHERE id=?",Boolean.class,account.principalId()));
  assertEquals(List.of("ADMIN"),jdbc().queryForList("SELECT role FROM principal_role WHERE tenant_id=? AND principal_id=?",String.class,t.id(),account.principalId()));
 }

 @Test void tenantSuspendBlocksAuthWritesAndRevokesSessions() throws Exception {
  var t=service.bootstrap("tenant-suspend","Synthetic Suspend","admin",PASSWORD);
  var raw=service.login(t.key(),"admin",PASSWORD).token();var actor=service.authenticate(raw);
  var dept=service.createDepartment(actor,t.id(),"imaging","Imaging");
  var suspended=service.setTenantActive(t.key(),false,1L);
  assertFalse(suspended.active());assertEquals(2L,suspended.version());
  assertFalse(jdbc().queryForObject("SELECT active FROM tenant WHERE id=?",Boolean.class,t.id()));
  assertEquals(2L,jdbc().queryForObject("SELECT version FROM tenant WHERE id=?",Long.class,t.id()));
  assertEquals(0,jdbc().queryForObject("SELECT count(*) FROM auth_session WHERE tenant_id=? AND revoked_at IS NULL",Integer.class,t.id()));
  assertThrows(IdentityService.Denied.class,()->service.authenticate(raw));
  assertThrows(IdentityService.Denied.class,()->service.login(t.key(),"admin",PASSWORD));
  assertThrows(IdentityService.Denied.class,()->service.tenant(actor,t.id()));
  assertThrows(IdentityService.Denied.class,()->service.createDepartment(actor,t.id(),"denied","Denied"));
  assertEquals(1,jdbc().queryForObject("SELECT count(*) FROM department WHERE tenant_id=?",Integer.class,t.id()));
  assertEquals(1,jdbc().queryForObject("SELECT count(*) FROM principal WHERE tenant_id=?",Integer.class,t.id()));

  var resumed=service.setTenantActive(t.key(),true,2L);
  assertTrue(resumed.active());assertEquals(3L,resumed.version());
  assertThrows(IdentityService.Denied.class,()->service.authenticate(raw));
  var freshRaw=service.login(t.key(),"admin",PASSWORD).token();var freshActor=service.authenticate(freshRaw);
  assertEquals(200,http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(token(freshRaw)),Map.class).getStatusCode().value());
  assertEquals("resumed",service.createDepartment(freshActor,t.id(),"resumed","Resumed").code());
  // Same-value resume still revokes existing sessions and advances version.
  assertEquals(4L,service.setTenantActive(t.key(),true,3L).version());
  assertThrows(IdentityService.Denied.class,()->service.authenticate(freshRaw));

  assertThrows(IdentityService.Conflict.class,()->service.setTenantActive(t.key(),false,1L));
  assertThrows(IdentityService.NotFound.class,()->service.setTenantActive("missing-tenant",false,4L));
  assertThrows(IllegalArgumentException.class,()->service.setTenantActive("BAD",false,4L));
  assertThrows(IllegalArgumentException.class,()->service.setTenantActive(t.key(),false,0L));
 }

 @Test void loginThrottleBlocksAfterFiveFailuresAndResetsOnSuccess() throws Exception {
  var t=service.bootstrap("login-throttle","Synthetic Login Throttle","admin",PASSWORD);
  var wrong=Map.of("tenantKey",t.key(),"username","admin","password","Wrong-password-93");
  for(int i=0;i<5;i++) assertEquals(401,http.postForEntity("/api/auth/login",wrong,String.class).getStatusCode().value());
  var blocked=http.postForEntity("/api/auth/login",wrong,String.class);
  assertEquals(429,blocked.getStatusCode().value());
  assertNotNull(blocked.getHeaders().getFirst("Retry-After"));
  assertEquals(5,jdbc().queryForObject("SELECT failure_count FROM login_throttle WHERE tenant_key=? AND username=?",Integer.class,t.key(),"admin"));
  assertNotNull(jdbc().queryForObject("SELECT blocked_until FROM login_throttle WHERE tenant_key=? AND username=?",java.sql.Timestamp.class,t.key(),"admin"));
  assertEquals(429,http.postForEntity("/api/auth/login",new IdentityController.Credentials(t.key(),"admin",PASSWORD),String.class).getStatusCode().value());
  jdbc().update("UPDATE login_throttle SET blocked_until=clock_timestamp()-interval '1 second' WHERE tenant_key=? AND username=?",t.key(),"admin");
  assertEquals(200,http.postForEntity("/api/auth/login",new IdentityController.Credentials(t.key(),"admin",PASSWORD),String.class).getStatusCode().value());
  assertEquals(0,jdbc().queryForObject("SELECT count(*) FROM login_throttle WHERE tenant_key=? AND username=?",Integer.class,t.key(),"admin"));
  for(int i=0;i<2;i++) assertEquals(401,http.postForEntity("/api/auth/login",wrong,String.class).getStatusCode().value());
  assertEquals(200,http.postForEntity("/api/auth/login",new IdentityController.Credentials(t.key(),"admin",PASSWORD),String.class).getStatusCode().value());
  assertEquals(0,jdbc().queryForObject("SELECT count(*) FROM login_throttle WHERE tenant_key=? AND username=?",Integer.class,t.key(),"admin"));
  for(int i=0;i<4;i++) assertEquals(401,http.postForEntity("/api/auth/login",wrong,String.class).getStatusCode().value());
  assertEquals(401,http.postForEntity("/api/auth/login",wrong,String.class).getStatusCode().value());
  assertEquals(429,http.postForEntity("/api/auth/login",wrong,String.class).getStatusCode().value());
 }

 @Test void authCleanupRemovesExpiredAndOldRevokedOnly() {
  var t=service.bootstrap("auth-cleanup","Synthetic Auth Cleanup","admin",PASSWORD);
  var raw=service.login(t.key(),"admin",PASSWORD).token();var admin=service.authenticate(raw);
  var expired="e".repeat(64);var oldRevoked="o".repeat(64);var recentRevoked="r".repeat(64);
  jdbc().update("INSERT INTO auth_session(token_hash,tenant_id,principal_id,expires_at) VALUES (?,?,?,clock_timestamp()-interval '1 hour')",expired,t.id(),admin.id());
  jdbc().update("INSERT INTO auth_session(token_hash,tenant_id,principal_id,expires_at,revoked_at) VALUES (?,?,?,clock_timestamp()+interval '1 hour',clock_timestamp()-interval '8 days')",oldRevoked,t.id(),admin.id());
  jdbc().update("INSERT INTO auth_session(token_hash,tenant_id,principal_id,expires_at,revoked_at) VALUES (?,?,?,clock_timestamp()+interval '1 hour',clock_timestamp()-interval '1 day')",recentRevoked,t.id(),admin.id());
  jdbc().update("INSERT INTO login_throttle(tenant_key,username,failure_count,window_started_at,updated_at) VALUES (?,?,1,clock_timestamp()-interval '2 days',clock_timestamp()-interval '2 days')",t.key(),"old-user");
  jdbc().update("INSERT INTO login_throttle(tenant_key,username,failure_count,window_started_at,blocked_until,updated_at) VALUES (?,?,1,clock_timestamp()-interval '2 days',clock_timestamp()+interval '1 hour',clock_timestamp()-interval '2 days')",t.key(),"blocked-user");
  service.cleanupAuthState(7);
  assertEquals(0,jdbc().queryForObject("SELECT count(*) FROM auth_session WHERE token_hash=?",Integer.class,expired));
  assertEquals(0,jdbc().queryForObject("SELECT count(*) FROM auth_session WHERE token_hash=?",Integer.class,oldRevoked));
  assertEquals(1,jdbc().queryForObject("SELECT count(*) FROM auth_session WHERE token_hash=?",Integer.class,recentRevoked));
  assertNotNull(service.authenticate(raw));
  assertEquals(0,jdbc().queryForObject("SELECT count(*) FROM login_throttle WHERE tenant_key=? AND username=?",Integer.class,t.key(),"old-user"));
  assertEquals(1,jdbc().queryForObject("SELECT count(*) FROM login_throttle WHERE tenant_key=? AND username=?",Integer.class,t.key(),"blocked-user"));
  assertThrows(IllegalArgumentException.class,()->service.cleanupAuthState(0));
 }

 @Test void patientAccountSelfAccessAndBoundaries() throws Exception {
  var t=service.bootstrap("patient-account","Synthetic Patient Account","admin",PASSWORD);
  var raw=service.login(t.key(),"admin",PASSWORD).token();var admin=service.authenticate(raw);var h=token(raw);
  var first=service.createPatient(admin,t.id(),"patient-one","Patient One");
  var second=service.createPatient(admin,t.id(),"patient-two","Patient Two");
  var accountPath="/api/tenants/"+t.id()+"/patients/"+first.id()+"/account";
  var created=http.exchange(accountPath,HttpMethod.POST,new HttpEntity<>(Map.of("username","patient-one","password",PASSWORD),h),Map.class);
  assertEquals(201,created.getStatusCode().value());
  assertEquals(List.of("PATIENT"),created.getBody().get("roles"));
  var principalId=UUID.fromString(created.getBody().get("principalId").toString());
  assertEquals(409,http.exchange(accountPath,HttpMethod.POST,new HttpEntity<>(Map.of("username","patient-other","password",PASSWORD),h),String.class).getStatusCode().value());
  assertEquals(409,http.exchange("/api/tenants/"+t.id()+"/patients/"+second.id()+"/account",HttpMethod.POST,new HttpEntity<>(Map.of("username","patient-one","password",PASSWORD),h),String.class).getStatusCode().value());
  assertEquals(404,http.exchange("/api/tenants/"+t.id()+"/patients/"+UUID.randomUUID()+"/account",HttpMethod.POST,new HttpEntity<>(Map.of("username","patient-missing","password",PASSWORD),h),String.class).getStatusCode().value());
  assertEquals(400,http.exchange(accountPath,HttpMethod.POST,new HttpEntity<>(Map.of("username","patient-short","password","short"),h),String.class).getStatusCode().value());
  var other=service.bootstrap("patient-account-other","Other Patient","admin",PASSWORD);
  assertEquals(403,http.exchange(accountPath.replace(t.id().toString(),other.id().toString()),HttpMethod.POST,new HttpEntity<>(Map.of("username","patient-cross","password",PASSWORD),h),String.class).getStatusCode().value());
  assertEquals(200,http.exchange(accountPath,HttpMethod.GET,new HttpEntity<>(h),Map.class).getStatusCode().value());

  var patientRaw=service.login(t.key(),"patient-one",PASSWORD).token();var patientHeaders=token(patientRaw);var patientActor=service.authenticate(patientRaw);
  var me=http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(patientHeaders),Map.class);
  assertEquals(200,me.getStatusCode().value());
  assertEquals(first.id().toString(),me.getBody().get("patientId"));
  assertEquals(List.of("PATIENT"),me.getBody().get("roles"));
  assertEquals(200,http.exchange("/api/tenants/"+t.id()+"/patients/me",HttpMethod.GET,new HttpEntity<>(patientHeaders),Map.class).getStatusCode().value());
  assertEquals(200,http.exchange("/api/tenants/"+t.id()+"/patients/"+first.id(),HttpMethod.GET,new HttpEntity<>(patientHeaders),Map.class).getStatusCode().value());
  assertEquals(403,http.exchange("/api/tenants/"+t.id()+"/patients/"+second.id(),HttpMethod.GET,new HttpEntity<>(patientHeaders),String.class).getStatusCode().value());
  assertEquals(403,http.exchange("/api/tenants/"+t.id()+"/patients",HttpMethod.GET,new HttpEntity<>(patientHeaders),String.class).getStatusCode().value());
  assertEquals(403,http.exchange("/api/tenants/"+t.id()+"/patients/by-code/patient-two",HttpMethod.GET,new HttpEntity<>(patientHeaders),String.class).getStatusCode().value());
  assertEquals(403,http.exchange("/api/tenants/"+t.id()+"/patients/"+first.id(),HttpMethod.PATCH,new HttpEntity<>(Map.of("name","No","expectedVersion",1),patientHeaders),String.class).getStatusCode().value());
  assertEquals(403,http.exchange(accountPath,HttpMethod.GET,new HttpEntity<>(patientHeaders),String.class).getStatusCode().value());
  assertEquals(403,http.exchange("/api/tenants/"+t.id()+"/accounts/"+principalId,HttpMethod.GET,new HttpEntity<>(patientHeaders),String.class).getStatusCode().value());
  assertEquals(403,http.exchange("/api/tenants/"+other.id()+"/patients/me",HttpMethod.GET,new HttpEntity<>(patientHeaders),String.class).getStatusCode().value());
  assertEquals(403,http.exchange("/api/tenants/"+t.id()+"/patients/me",HttpMethod.GET,new HttpEntity<>(h),String.class).getStatusCode().value());
  assertThrows(IdentityService.Denied.class,()->service.patientMe(admin,t.id()));
  assertThrows(IdentityService.Denied.class,()->service.patient(patientActor,t.id(),second.id()));
  assertThrows(IdentityService.Denied.class,()->service.patientByCode(patientActor,t.id(),"patient-two"));
  assertEquals(first.id(),service.patientMe(patientActor,t.id()).id());
  assertEquals(200,http.exchange("/api/tenants/"+t.id()+"/patients/"+second.id(),HttpMethod.GET,new HttpEntity<>(h),Map.class).getStatusCode().value());
  assertEquals(200,http.exchange("/api/tenants/"+t.id()+"/patients/"+first.id()+"/account",HttpMethod.GET,new HttpEntity<>(h),Map.class).getStatusCode().value());

  // A PATIENT principal cannot be promoted through the staff role endpoint.
  assertEquals(400,http.exchange("/api/tenants/"+t.id()+"/accounts/"+principalId+"/roles",HttpMethod.PUT,
    new HttpEntity<>(Map.of("roles",List.of("ADMIN"),"expectedVersion",1),h),String.class).getStatusCode().value());
  assertEquals(List.of("PATIENT"),jdbc().queryForList("SELECT role FROM principal_role WHERE tenant_id=? AND principal_id=?",String.class,t.id(),principalId));

  var dept=service.createDepartment(admin,t.id(),"imaging","Imaging");var staff=service.createStaff(admin,t.id(),dept.id(),"staff-only","Staff Only");
  service.createStaffAccount(admin,t.id(),staff.id(),"staff-only",PASSWORD);
  var staffRaw=service.login(t.key(),"staff-only",PASSWORD).token();
  assertEquals(403,http.exchange("/api/tenants/"+t.id()+"/patients/me",HttpMethod.GET,new HttpEntity<>(token(staffRaw)),String.class).getStatusCode().value());
  assertEquals(403,http.exchange("/api/tenants/"+t.id()+"/patients/"+first.id(),HttpMethod.GET,new HttpEntity<>(token(staffRaw)),String.class).getStatusCode().value());

  assertEquals(200,http.exchange("/api/tenants/"+t.id()+"/accounts/"+principalId,HttpMethod.PATCH,new HttpEntity<>(Map.of("active",false,"expectedVersion",1),h),Map.class).getStatusCode().value());
  assertEquals(401,http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(patientHeaders),String.class).getStatusCode().value());
  assertEquals(401,http.postForEntity("/api/auth/login",new IdentityController.Credentials(t.key(),"patient-one",PASSWORD),String.class).getStatusCode().value());
  assertEquals(200,http.exchange("/api/tenants/"+t.id()+"/accounts/"+principalId,HttpMethod.PATCH,new HttpEntity<>(Map.of("active",true,"expectedVersion",2),h),Map.class).getStatusCode().value());
  assertEquals(401,http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(patientHeaders),String.class).getStatusCode().value());
  assertEquals(200,http.postForEntity("/api/auth/login",new IdentityController.Credentials(t.key(),"patient-one",PASSWORD),String.class).getStatusCode().value());
 }

 @Test void patientSelfPasswordChangeRevokesSessions() throws Exception {
  var t=service.bootstrap("patient-password","Synthetic Patient Password","admin",PASSWORD);
  var raw=service.login(t.key(),"admin",PASSWORD).token();var admin=service.authenticate(raw);var h=token(raw);
  var patient=service.createPatient(admin,t.id(),"patient-password","Patient Password");
  service.createPatientAccount(admin,t.id(),patient.id(),"patient-password",PASSWORD);
  var first=service.login(t.key(),"patient-password",PASSWORD).token();
  var second=service.login(t.key(),"patient-password",PASSWORD).token();
  var path="/api/tenants/"+t.id()+"/patients/me/password";
  var replacement="Synthetic-replacement-92";
  assertEquals(401,http.exchange(path,HttpMethod.PUT,new HttpEntity<>(Map.of("currentPassword","Wrong-password-93","newPassword",replacement)),String.class).getStatusCode().value());
  assertEquals(401,http.exchange(path,HttpMethod.PUT,new HttpEntity<>(Map.of("currentPassword","Wrong-password-93","newPassword",replacement),token(first)),String.class).getStatusCode().value());
  assertEquals(403,http.exchange(path,HttpMethod.PUT,new HttpEntity<>(Map.of("currentPassword",PASSWORD,"newPassword",replacement),h),String.class).getStatusCode().value());
  var other=service.bootstrap("patient-password-other","Other Patient Password","admin",PASSWORD);
  assertEquals(403,http.exchange(path.replace(t.id().toString(),other.id().toString()),HttpMethod.PUT,new HttpEntity<>(Map.of("currentPassword",PASSWORD,"newPassword",replacement),token(first)),String.class).getStatusCode().value());
  for(var bad:List.of(
    Map.of("currentPassword",PASSWORD),
    Map.of("newPassword",replacement),
    Map.of("currentPassword",PASSWORD,"newPassword","short"),
    Map.of("currentPassword",PASSWORD,"newPassword",PASSWORD))) {
   assertEquals(400,http.exchange(path,HttpMethod.PUT,new HttpEntity<>(bad,token(first)),String.class).getStatusCode().value());
  }
  var oldHash=jdbc().queryForObject("SELECT password_hash FROM principal WHERE tenant_id=? AND patient_id=?",String.class,t.id(),patient.id());
  assertEquals(204,http.exchange(path,HttpMethod.PUT,new HttpEntity<>(Map.of("currentPassword",PASSWORD,"newPassword",replacement),token(first)),String.class).getStatusCode().value());
  assertEquals(401,http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(token(second)),String.class).getStatusCode().value());
  assertEquals(401,http.postForEntity("/api/auth/login",new IdentityController.Credentials(t.key(),"patient-password",PASSWORD),String.class).getStatusCode().value());
  assertEquals(200,http.postForEntity("/api/auth/login",new IdentityController.Credentials(t.key(),"patient-password",replacement),String.class).getStatusCode().value());
  var updatedHash=jdbc().queryForObject("SELECT password_hash FROM principal WHERE tenant_id=? AND patient_id=?",String.class,t.id(),patient.id());
  assertNotEquals(oldHash,updatedHash);
  assertEquals(2L,jdbc().queryForObject("SELECT version FROM principal WHERE tenant_id=? AND patient_id=?",Long.class,t.id(),patient.id()));
  var fresh=service.login(t.key(),"patient-password",replacement).token();
  assertEquals(204,http.exchange(path,HttpMethod.PUT,new HttpEntity<>(Map.of("currentPassword",replacement,"newPassword","Synthetic-replacement-93"),token(fresh)),String.class).getStatusCode().value());
  assertEquals(401,http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(token(fresh)),String.class).getStatusCode().value());
  assertEquals(200,http.postForEntity("/api/auth/login",new IdentityController.Credentials(t.key(),"patient-password","Synthetic-replacement-93"),String.class).getStatusCode().value());
  assertEquals(3L,jdbc().queryForObject("SELECT version FROM principal WHERE tenant_id=? AND patient_id=?",Long.class,t.id(),patient.id()));
 }

 @Test void loginPolicyCanBeConfiguredPerService() {
  var ds=DatabaseMigrations.environmentDataSource();ds.setCurrentSchema(SCHEMA+",public");
  var custom=new IdentityService(ds,new IdentityService.LoginPolicy(2,60,60));
  var t=custom.bootstrap("custom-policy","Configured Policy","admin",PASSWORD);
  assertThrows(IdentityService.Denied.class,()->custom.login(t.key(),"admin","Wrong-password-93"));
  assertThrows(IdentityService.Denied.class,()->custom.login(t.key(),"admin","Wrong-password-93"));
  assertThrows(IdentityService.RateLimited.class,()->custom.login(t.key(),"admin",PASSWORD));
 }

 @Test void patientPasswordChangeThrottleBlocksAndAdminResetClears() throws Exception {
  var t=service.bootstrap("patient-password-throttle","Synthetic Patient Password Throttle","admin",PASSWORD);
  var adminRaw=service.login(t.key(),"admin",PASSWORD).token();var admin=service.authenticate(adminRaw);var h=token(adminRaw);
  var patient=service.createPatient(admin,t.id(),"patient-throttle","Patient Throttle");
  var account=service.createPatientAccount(admin,t.id(),patient.id(),"patient-throttle",PASSWORD);
  var patientRaw=service.login(t.key(),"patient-throttle",PASSWORD).token();var patientHeaders=token(patientRaw);
  var path="/api/tenants/"+t.id()+"/patients/me/password";
  var replacement="Synthetic-replacement-92";
  for(int i=0;i<5;i++) assertEquals(401,http.exchange(path,HttpMethod.PUT,
    new HttpEntity<>(Map.of("currentPassword","Wrong-password-93","newPassword",replacement),patientHeaders),String.class).getStatusCode().value());
  var blocked=http.exchange(path,HttpMethod.PUT,
    new HttpEntity<>(Map.of("currentPassword",PASSWORD,"newPassword",replacement),patientHeaders),String.class);
  assertEquals(429,blocked.getStatusCode().value());
  assertNotNull(blocked.getHeaders().getFirst("Retry-After"));
  assertEquals(5,jdbc().queryForObject("SELECT failure_count FROM login_throttle WHERE tenant_key=? AND username=? AND action='PATIENT_PASSWORD'",Integer.class,t.key(),"patient-throttle"));
  var accountPath="/api/tenants/"+t.id()+"/accounts/"+account.principalId();
  assertEquals(200,http.exchange(accountPath,HttpMethod.PATCH,new HttpEntity<>(Map.of("active",false,"expectedVersion",1),h),Map.class).getStatusCode().value());
  assertEquals(200,http.exchange(accountPath,HttpMethod.PATCH,new HttpEntity<>(Map.of("active",true,"expectedVersion",2),h),Map.class).getStatusCode().value());
  assertEquals(200,http.exchange(accountPath+"/password",HttpMethod.PUT,
    new HttpEntity<>(Map.of("password",replacement,"expectedVersion",3),h),String.class).getStatusCode().value());
  assertEquals(0,jdbc().queryForObject("SELECT count(*) FROM login_throttle WHERE tenant_key=? AND username=? AND action='PATIENT_PASSWORD'",Integer.class,t.key(),"patient-throttle"));
  var fresh=service.login(t.key(),"patient-throttle",replacement).token();
  assertEquals(204,http.exchange(path,HttpMethod.PUT,
    new HttpEntity<>(Map.of("currentPassword",replacement,"newPassword","Synthetic-replacement-93"),token(fresh)),String.class).getStatusCode().value());
  assertEquals(0,jdbc().queryForObject("SELECT count(*) FROM login_throttle WHERE tenant_key=? AND username=? AND action='PATIENT_PASSWORD'",Integer.class,t.key(),"patient-throttle"));
 }

 @Test void authEventsRecordSecurityActionsAndAreTenantScoped() throws Exception {
  var t=service.bootstrap("auth-events","Synthetic Auth Events","admin",PASSWORD);
  var raw=service.login(t.key(),"admin",PASSWORD).token();var admin=service.authenticate(raw);var h=token(raw);
  assertEquals(401,http.postForEntity("/api/auth/login",new IdentityController.Credentials(t.key(),"admin","Wrong-password-93"),String.class).getStatusCode().value());
  assertEquals(1,jdbc().queryForObject("SELECT count(*) FROM auth_event WHERE tenant_id=? AND event_type='LOGIN_FAILED'",Integer.class,t.id()));
  var patient=service.createPatient(admin,t.id(),"audit-patient","Audit Patient");
  var account=service.createPatientAccount(admin,t.id(),patient.id(),"audit-patient",PASSWORD);
  assertEquals(200,http.exchange("/api/tenants/"+t.id()+"/accounts/"+account.principalId(),HttpMethod.PATCH,
    new HttpEntity<>(Map.of("active",false,"expectedVersion",1),h),Map.class).getStatusCode().value());
  assertEquals(200,http.exchange("/api/tenants/"+t.id()+"/accounts/"+account.principalId(),HttpMethod.PATCH,
    new HttpEntity<>(Map.of("active",true,"expectedVersion",2),h),Map.class).getStatusCode().value());
  var staff=service.createStaff(admin,t.id(),service.createDepartment(admin,t.id(),"audit","Audit Dept").id(),"audit-staff","Audit Staff");
  var staffAccount=service.createStaffAccount(admin,t.id(),staff.id(),"audit-staff",PASSWORD);
  service.replaceAccountRoles(admin,t.id(),staffAccount.principalId(),List.of("ADMIN","EXAM_STAFF"),1L);
  service.resetAccountPassword(admin,t.id(),staffAccount.principalId(),PASSWORD,2L);

  var page=http.exchange("/api/tenants/"+t.id()+"/auth-events?limit=2",HttpMethod.GET,new HttpEntity<>(h),Map.class);
  assertEquals(200,page.getStatusCode().value());
  assertEquals(2,((List<?>)page.getBody().get("items")).size());
  assertEquals(true,page.getBody().get("hasMore"));
  var all=http.exchange("/api/tenants/"+t.id()+"/auth-events?limit=100",HttpMethod.GET,new HttpEntity<>(h),Map.class);
  assertEquals(200,all.getStatusCode().value());
  var items=(List<Map<String,Object>>)all.getBody().get("items");
  var types=new HashSet<String>();for(var item:items)types.add((String)item.get("eventType"));
  assertTrue(types.contains("LOGIN_SUCCEEDED"));
  assertTrue(types.contains("LOGIN_FAILED"));
  assertTrue(types.contains("PATIENT_ACCOUNT_CREATED"));
  assertTrue(types.contains("ACCOUNT_STATE_CHANGED"));
  assertTrue(types.contains("STAFF_ACCOUNT_CREATED"));
  assertTrue(types.contains("ROLES_CHANGED"));
  assertTrue(types.contains("PASSWORD_RESET"));
  var serialized=all.getBody().toString().toLowerCase();
  assertFalse(serialized.contains("\"password\""));
  assertFalse(serialized.contains("passwordhash"));
  assertFalse(serialized.contains("currentpassword"));
  assertFalse(serialized.contains("newpassword"));
  assertFalse(serialized.contains("\"token\""));

  var patientRaw=service.login(t.key(),"audit-patient",PASSWORD).token();
  assertEquals(403,http.exchange("/api/tenants/"+t.id()+"/auth-events",HttpMethod.GET,new HttpEntity<>(token(patientRaw)),String.class).getStatusCode().value());
  var other=service.bootstrap("auth-events-other","Other Auth Events","admin",PASSWORD);
  assertEquals(403,http.exchange("/api/tenants/"+other.id()+"/auth-events",HttpMethod.GET,new HttpEntity<>(h),String.class).getStatusCode().value());
  assertEquals(400,http.exchange("/api/tenants/"+t.id()+"/auth-events?limit=0",HttpMethod.GET,new HttpEntity<>(h),String.class).getStatusCode().value());
  assertEquals(400,http.exchange("/api/tenants/"+t.id()+"/auth-events?offset=-1",HttpMethod.GET,new HttpEntity<>(h),String.class).getStatusCode().value());
 }

 @Test void examStaffAccountSecurityAndAtomicity() throws Exception {
  var t=service.bootstrap("account-center","Synthetic Accounts","admin",PASSWORD);
  var adminRaw=service.login(t.key(),"admin",PASSWORD).token();var admin=service.authenticate(adminRaw);var h=token(adminRaw);
  var dept=service.createDepartment(admin,t.id(),"imaging","Imaging");
  var staff=service.createStaff(admin,t.id(),dept.id(),"tech-01","Synthetic Technician");
  var path="/api/tenants/"+t.id()+"/staff/"+staff.id()+"/account";
  var input=Map.of("username","tech-login","password",PASSWORD);
  var created=http.exchange(path,HttpMethod.POST,new HttpEntity<>(input,h),Map.class);
  assertEquals(201,created.getStatusCode().value());assertFalse(created.getBody().containsKey("passwordHash"));
  assertEquals(staff.id().toString(),created.getBody().get("staffId"));assertEquals(List.of("EXAM_STAFF"),created.getBody().get("roles"));
  var hashBefore=jdbc().queryForObject("SELECT password_hash FROM principal WHERE staff_id=?",String.class,staff.id());
  assertNotEquals(PASSWORD,hashBefore);
  assertEquals(409,http.exchange(path,HttpMethod.POST,new HttpEntity<>(input,h),String.class).getStatusCode().value());
  assertEquals(hashBefore,jdbc().queryForObject("SELECT password_hash FROM principal WHERE staff_id=?",String.class,staff.id()));
  assertEquals(200,http.exchange(path,HttpMethod.GET,new HttpEntity<>(h),Map.class).getStatusCode().value());
  var userLogin=http.postForEntity("/api/auth/login",new IdentityController.Credentials(t.key(),"tech-login",PASSWORD),IdentityService.Login.class);
  assertEquals(200,userLogin.getStatusCode().value());var userRaw=userLogin.getBody().token();var uh=token(userRaw);var user=service.authenticate(userRaw);
  var me=http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(uh),Map.class);
  assertEquals(200,me.getStatusCode().value());assertEquals(staff.id().toString(),me.getBody().get("staffId"));assertEquals(List.of("EXAM_STAFF"),me.getBody().get("roles"));
  for(var route:List.of("/api/tenants/me","/api/tenants/"+t.id()+"/patients",path))assertEquals(403,http.exchange(route,HttpMethod.GET,new HttpEntity<>(uh),String.class).getStatusCode().value());
  assertEquals(403,http.exchange("/api/tenants/"+t.id()+"/patients",HttpMethod.POST,new HttpEntity<>(Map.of("code","intrusion","name","Denied"),uh),String.class).getStatusCode().value());
  assertThrows(IdentityService.Denied.class,()->service.createPatient(user,t.id(),"denied","Denied"));
  assertThrows(IdentityService.Denied.class,()->service.patients(user,t.id(),50,0));
  assertEquals(0,jdbc().queryForObject("SELECT count(*) FROM patient WHERE tenant_id=?",Integer.class,t.id()));
  var other=service.bootstrap("account-other","Synthetic Other","admin",PASSWORD);
  var otherActor=service.authenticate(service.login(other.key(),"admin",PASSWORD).token());var otherDept=service.createDepartment(otherActor,other.id(),"lab","Lab");var otherStaff=service.createStaff(otherActor,other.id(),otherDept.id(),"tech-01","Other");
  assertEquals(404,http.exchange("/api/tenants/"+t.id()+"/staff/"+otherStaff.id()+"/account",HttpMethod.POST,new HttpEntity<>(input,h),String.class).getStatusCode().value());
  assertEquals(403,http.exchange("/api/tenants/"+other.id()+"/staff/"+otherStaff.id()+"/account",HttpMethod.POST,new HttpEntity<>(input,h),String.class).getStatusCode().value());
  assertEquals(400,http.exchange(path,HttpMethod.POST,new HttpEntity<>(Map.of("username","new","password","short"),h),String.class).getStatusCode().value());
  var race=service.createStaff(admin,t.id(),dept.id(),"tech-race","Race");var racePath="/api/tenants/"+t.id()+"/staff/"+race.id()+"/account";
  var gate=new CountDownLatch(1);try(var pool=Executors.newFixedThreadPool(2)) {
   var jobs=new ArrayList<Future<Integer>>();for(int i=0;i<2;i++)jobs.add(pool.submit(()->{gate.await();return http.exchange(racePath,HttpMethod.POST,new HttpEntity<>(Map.of("username","race-login","password",PASSWORD),h),String.class).getStatusCode().value();}));
   gate.countDown();var results=new HashSet<Integer>();for(var job:jobs)results.add(job.get(20,TimeUnit.SECONDS));assertEquals(Set.of(201,409),results);
  }
  var fail=service.createStaff(admin,t.id(),dept.id(),"tech-fail","Fail");
  assertEquals(409,http.exchange("/api/tenants/"+t.id()+"/staff/"+fail.id()+"/account",HttpMethod.POST,new HttpEntity<>(input,h),String.class).getStatusCode().value());
  assertEquals(0,jdbc().queryForObject("SELECT count(*) FROM principal WHERE staff_id=?",Integer.class,fail.id()));
  jdbc().execute("CREATE FUNCTION fail_account_role() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.role='EXAM_STAFF' THEN RAISE EXCEPTION 'synthetic role failure'; END IF; RETURN NEW; END $$");
  jdbc().execute("CREATE TRIGGER fail_account_role BEFORE INSERT ON principal_role FOR EACH ROW EXECUTE FUNCTION fail_account_role()");
  try {assertEquals(500,http.exchange("/api/tenants/"+t.id()+"/staff/"+fail.id()+"/account",HttpMethod.POST,new HttpEntity<>(Map.of("username","fail-login","password",PASSWORD),h),String.class).getStatusCode().value());}
  finally {jdbc().execute("DROP TRIGGER fail_account_role ON principal_role");jdbc().execute("DROP FUNCTION fail_account_role()");}
  assertEquals(0,jdbc().queryForObject("SELECT count(*) FROM principal WHERE staff_id=?",Integer.class,fail.id()));
  assertThrows(org.springframework.dao.DataAccessException.class,()->jdbc().update("UPDATE principal SET staff_id=? WHERE id=?",otherStaff.id(),UUID.fromString(created.getBody().get("principalId").toString())));
  jdbc().update("UPDATE staff_member SET active=false WHERE id=?",staff.id());
  assertEquals(401,http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(uh),String.class).getStatusCode().value());
  assertEquals(401,http.postForEntity("/api/auth/login",new IdentityController.Credentials(t.key(),"tech-login",PASSWORD),String.class).getStatusCode().value());
  jdbc().update("UPDATE staff_member SET active=true WHERE id=?",staff.id());
  assertEquals(204,http.exchange("/api/auth/logout",HttpMethod.POST,new HttpEntity<>(uh),String.class).getStatusCode().value());
  assertEquals(401,http.exchange("/api/auth/me",HttpMethod.GET,new HttpEntity<>(uh),String.class).getStatusCode().value());
 }
 @Test void patientFoundationIsolationConcurrencyAndRollback() throws Exception {
  var a=service.bootstrap("patient-a","Synthetic Center A","admin",PASSWORD);
  var b=service.bootstrap("patient-b","Synthetic Center B","admin",PASSWORD);
  var raw=service.login(a.key(),"admin",PASSWORD).token();var h=token(raw);
  var base="/api/tenants/"+a.id()+"/patients";
  var body=Map.of("code","patient-01","name","Synthetic Patient");
  var created=http.exchange(base,HttpMethod.POST,new HttpEntity<>(body,h),Map.class);
  assertEquals(201,created.getStatusCode().value());var id=created.getBody().get("id");
  assertEquals(a.id().toString(),created.getBody().get("tenantId"));
  assertEquals(409,http.exchange(base,HttpMethod.POST,new HttpEntity<>(body,h),String.class).getStatusCode().value());
  assertEquals(200,http.exchange(base+"/"+id,HttpMethod.GET,new HttpEntity<>(h),Map.class).getStatusCode().value());
  assertEquals("patient-01",http.exchange(base+"/by-code/patient-01",HttpMethod.GET,new HttpEntity<>(h),Map.class).getBody().get("code"));
  var page=http.exchange(base+"?limit=1",HttpMethod.GET,new HttpEntity<>(h),Map.class).getBody();assertEquals(1,((List<?>)page.get("items")).size());assertEquals(false,page.get("hasMore"));
  assertEquals(400,http.exchange(base+"?limit=101",HttpMethod.GET,new HttpEntity<>(h),String.class).getStatusCode().value());
  for(var bad:List.of(Map.of("code","BAD","name","Name"),Map.of("code","ok","name"," "),Map.of("code","ok")))assertEquals(400,http.exchange(base,HttpMethod.POST,new HttpEntity<>(bad,h),String.class).getStatusCode().value());
  assertEquals(401,http.postForEntity(base,body,String.class).getStatusCode().value());
  var hb=token(service.login(b.key(),"admin",PASSWORD).token());var other="/api/tenants/"+b.id()+"/patients";
  assertEquals(403,http.exchange(other,HttpMethod.POST,new HttpEntity<>(body,h),String.class).getStatusCode().value());
  assertEquals(404,http.exchange(other+"/"+id,HttpMethod.GET,new HttpEntity<>(hb),String.class).getStatusCode().value());
  assertEquals(201,http.exchange(other,HttpMethod.POST,new HttpEntity<>(body,hb),Map.class).getStatusCode().value());
  var gate=new CountDownLatch(1);
  try(var pool=Executors.newFixedThreadPool(2)) {
   var jobs=new ArrayList<Future<Integer>>();for(int i=0;i<2;i++)jobs.add(pool.submit(()->{gate.await();return http.exchange(base,HttpMethod.POST,new HttpEntity<>(Map.of("code","race","name","Synthetic Race"),h),String.class).getStatusCode().value();}));
   gate.countDown();var outcomes=new HashSet<Integer>();for(var job:jobs)outcomes.add(job.get(15,TimeUnit.SECONDS));assertEquals(Set.of(201,409),outcomes);
  }
  assertEquals(2,jdbc().queryForObject("SELECT count(*) FROM patient WHERE tenant_id=?",Integer.class,a.id()));
  assertThrows(org.springframework.dao.DataAccessException.class,()->jdbc().update("INSERT INTO patient(id,tenant_id,code,name) VALUES (?,?,?,?)",UUID.randomUUID(),UUID.randomUUID(),"orphan","Synthetic"));
  jdbc().execute("CREATE FUNCTION patient_failure() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic patient failure'; END $$");
  jdbc().execute("CREATE TRIGGER patient_failure AFTER INSERT ON patient FOR EACH ROW EXECUTE FUNCTION patient_failure()");
  try {assertEquals(500,http.exchange(base,HttpMethod.POST,new HttpEntity<>(Map.of("code","fail","name","Synthetic"),h),String.class).getStatusCode().value());}
  finally {jdbc().execute("DROP TRIGGER patient_failure ON patient");jdbc().execute("DROP FUNCTION patient_failure()");}
  assertEquals(2,jdbc().queryForObject("SELECT count(*) FROM patient WHERE tenant_id=?",Integer.class,a.id()));
  var oldActor=service.authenticate(raw);
  service.logout(raw);assertEquals(401,http.exchange(base,HttpMethod.POST,new HttpEntity<>(body,h),String.class).getStatusCode().value());
  assertThrows(IdentityService.Denied.class,()->service.createPatient(oldActor,a.id(),"revoked","Synthetic"));
  var expiredRaw=service.login(a.key(),"admin",PASSWORD).token();var expiredActor=service.authenticate(expiredRaw);
  jdbc().update("UPDATE auth_session SET expires_at=clock_timestamp()-interval '1 second' WHERE token_hash=?",IdentityService.digest(expiredRaw));
  assertThrows(IdentityService.Denied.class,()->service.createPatient(expiredActor,a.id(),"expired","Synthetic"));
  assertEquals(2,jdbc().queryForObject("SELECT count(*) FROM patient WHERE tenant_id=?",Integer.class,a.id()));
 }
 @Test void patientEditVersionIsolationAndRollback() throws Exception {
  var a=service.bootstrap("patient-edit","Edit Center","admin",PASSWORD);
  var raw=service.login(a.key(),"admin",PASSWORD).token(); var h=token(raw); var actor=service.authenticate(raw);
  var dept=service.createDepartment(actor,a.id(),"imaging","Imaging");
  var base="/api/tenants/"+a.id()+"/patients";
  var created=http.exchange(base,HttpMethod.POST,new HttpEntity<>(Map.of("code","edit-ct","name","Original"),h),Map.class).getBody();
  assertEquals(1,((Number)created.get("version")).intValue());
  var path=base+"/"+created.get("id");
  var change=Map.of("name","Updated","expectedVersion",1);
  assertEquals(200,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(change,h),Map.class).getStatusCode().value());
  assertEquals(409,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(change,h),String.class).getStatusCode().value());
  assertEquals(400,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(Map.of("name"," ","expectedVersion",2),h),String.class).getStatusCode().value());
  assertEquals(400,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(Map.of("name","X","expectedVersion",0),h),String.class).getStatusCode().value());
  assertEquals(400,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(Map.of("name","X"),h),String.class).getStatusCode().value());
  assertEquals(401,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(change),String.class).getStatusCode().value());
  var b=service.bootstrap("patient-edit-b","Other Center","admin",PASSWORD);
  var otherRaw=service.login(b.key(),"admin",PASSWORD).token();
  var otherDept=service.createDepartment(service.authenticate(otherRaw),b.id(),"imaging","Other Imaging");
  var otherPath="/api/tenants/"+b.id()+"/patients/"+created.get("id");
  assertEquals(403,http.exchange(otherPath,HttpMethod.PATCH,new HttpEntity<>(change,h),String.class).getStatusCode().value());
  assertEquals(404,http.exchange(otherPath,HttpMethod.PATCH,new HttpEntity<>(change,token(otherRaw)),String.class).getStatusCode().value());
  var gate=new CountDownLatch(1);
  try(var pool=Executors.newFixedThreadPool(2)) {
   var jobs=new ArrayList<Future<Integer>>();
   for(int i=0;i<2;i++) {final int index=i; jobs.add(pool.submit(()->{gate.await();return http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(Map.of("name","Winner"+index,"expectedVersion",2),h),String.class).getStatusCode().value();}));}
   gate.countDown();var outcomes=new HashSet<Integer>();for(var job:jobs)outcomes.add(job.get(15,TimeUnit.SECONDS));assertEquals(Set.of(200,409),outcomes);
  }
  var id=UUID.fromString(created.get("id").toString());
  var before=jdbc().queryForMap("SELECT * FROM patient WHERE id=?",id);
  assertEquals(3L,((Number)before.get("version")).longValue());assertEquals("edit-ct",before.get("code"));assertEquals(a.id(),before.get("tenant_id"));
  jdbc().execute("CREATE FUNCTION fail_equipment_edit() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic edit failure'; END $$");
  jdbc().execute("CREATE TRIGGER fail_equipment_edit BEFORE UPDATE ON patient FOR EACH ROW EXECUTE FUNCTION fail_equipment_edit()");
  var current=Map.of("name","Failed","expectedVersion",3);
  try {assertEquals(500,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(current,h),String.class).getStatusCode().value());}
  finally {jdbc().execute("DROP TRIGGER fail_equipment_edit ON patient");jdbc().execute("DROP FUNCTION fail_equipment_edit()");}
  assertEquals(before,jdbc().queryForMap("SELECT * FROM patient WHERE id=?",id));
  service.logout(raw);
  assertEquals(401,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(current,h),String.class).getStatusCode().value());
  assertEquals(before,jdbc().queryForMap("SELECT * FROM patient WHERE id=?",id));
  assertThrows(IdentityService.Denied.class,()->service.editPatient(actor,a.id(),id,"Revoked",3L));
  var expiredRaw=service.login(a.key(),"admin",PASSWORD).token();var expiredActor=service.authenticate(expiredRaw);
  jdbc().update("UPDATE auth_session SET expires_at=clock_timestamp()-interval '1 second' WHERE token_hash=?",IdentityService.digest(expiredRaw));
  assertThrows(IdentityService.Denied.class,()->service.editPatient(expiredActor,a.id(),id,"Expired",3L));
  assertEquals(before,jdbc().queryForMap("SELECT * FROM patient WHERE id=?",id));
 }
 @Test void staffEditVersionIsolationAndRollback() throws Exception {
  var a=service.bootstrap("staff-edit","Edit Center","admin",PASSWORD);
  var raw=service.login(a.key(),"admin",PASSWORD).token(); var h=token(raw); var actor=service.authenticate(raw);
  var dept=service.createDepartment(actor,a.id(),"imaging","Imaging");
  var base="/api/tenants/"+a.id()+"/departments/"+dept.id()+"/staff";
  var created=http.exchange(base,HttpMethod.POST,new HttpEntity<>(Map.of("code","edit-ct","name","Original"),h),Map.class).getBody();
  assertEquals(1,((Number)created.get("version")).intValue());
  var path=base+"/"+created.get("id");
  var change=Map.of("name","Updated","expectedVersion",1);
  assertEquals(200,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(change,h),Map.class).getStatusCode().value());
  assertEquals(409,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(change,h),String.class).getStatusCode().value());
  assertEquals(400,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(Map.of("name"," ","expectedVersion",2),h),String.class).getStatusCode().value());
  assertEquals(400,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(Map.of("name","X","expectedVersion",0),h),String.class).getStatusCode().value());
  assertEquals(400,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(Map.of("name","X"),h),String.class).getStatusCode().value());
  assertEquals(401,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(change),String.class).getStatusCode().value());
  var b=service.bootstrap("staff-edit-b","Other Center","admin",PASSWORD);
  var otherRaw=service.login(b.key(),"admin",PASSWORD).token();
  var otherDept=service.createDepartment(service.authenticate(otherRaw),b.id(),"imaging","Other Imaging");
  var otherPath="/api/tenants/"+b.id()+"/departments/"+otherDept.id()+"/staff/"+created.get("id");
  assertEquals(403,http.exchange(otherPath,HttpMethod.PATCH,new HttpEntity<>(change,h),String.class).getStatusCode().value());
  assertEquals(404,http.exchange(otherPath,HttpMethod.PATCH,new HttpEntity<>(change,token(otherRaw)),String.class).getStatusCode().value());
  var gate=new CountDownLatch(1);
  try(var pool=Executors.newFixedThreadPool(2)) {
   var jobs=new ArrayList<Future<Integer>>();
   for(int i=0;i<2;i++) {final int index=i; jobs.add(pool.submit(()->{gate.await();return http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(Map.of("name","Winner"+index,"expectedVersion",2),h),String.class).getStatusCode().value();}));}
   gate.countDown();var outcomes=new HashSet<Integer>();for(var job:jobs)outcomes.add(job.get(15,TimeUnit.SECONDS));assertEquals(Set.of(200,409),outcomes);
  }
  var id=UUID.fromString(created.get("id").toString());
  var before=jdbc().queryForMap("SELECT * FROM staff_member WHERE id=?",id);
  assertEquals(3L,((Number)before.get("version")).longValue());assertEquals("edit-ct",before.get("code"));assertEquals(dept.id(),before.get("department_id"));
  jdbc().execute("CREATE FUNCTION fail_equipment_edit() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic edit failure'; END $$");
  jdbc().execute("CREATE TRIGGER fail_equipment_edit BEFORE UPDATE ON staff_member FOR EACH ROW EXECUTE FUNCTION fail_equipment_edit()");
  var current=Map.of("name","Failed","expectedVersion",3);
  try {assertEquals(500,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(current,h),String.class).getStatusCode().value());}
  finally {jdbc().execute("DROP TRIGGER fail_equipment_edit ON staff_member");jdbc().execute("DROP FUNCTION fail_equipment_edit()");}
  assertEquals(before,jdbc().queryForMap("SELECT * FROM staff_member WHERE id=?",id));
  service.logout(raw);
  assertEquals(401,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(current,h),String.class).getStatusCode().value());
  assertEquals(before,jdbc().queryForMap("SELECT * FROM staff_member WHERE id=?",id));
  assertThrows(IdentityService.Denied.class,()->service.editStaff(actor,a.id(),dept.id(),id,"Revoked",3L));
  var expiredRaw=service.login(a.key(),"admin",PASSWORD).token();var expiredActor=service.authenticate(expiredRaw);
  jdbc().update("UPDATE auth_session SET expires_at=clock_timestamp()-interval '1 second' WHERE token_hash=?",IdentityService.digest(expiredRaw));
  assertThrows(IdentityService.Denied.class,()->service.editStaff(expiredActor,a.id(),dept.id(),id,"Expired",3L));
  assertEquals(before,jdbc().queryForMap("SELECT * FROM staff_member WHERE id=?",id));
 }
 @Test void roomEditVersionIsolationAndRollback() throws Exception {
  var a=service.bootstrap("room-edit","Edit Center","admin",PASSWORD);
  var raw=service.login(a.key(),"admin",PASSWORD).token(); var h=token(raw); var actor=service.authenticate(raw);
  var dept=service.createDepartment(actor,a.id(),"imaging","Imaging");
  var base="/api/tenants/"+a.id()+"/departments/"+dept.id()+"/rooms";
  var created=http.exchange(base,HttpMethod.POST,new HttpEntity<>(Map.of("code","edit-ct","name","Original"),h),Map.class).getBody();
  assertEquals(1,((Number)created.get("version")).intValue());
  var path=base+"/"+created.get("id");
  var change=Map.of("name","Updated","expectedVersion",1);
  assertEquals(200,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(change,h),Map.class).getStatusCode().value());
  assertEquals(409,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(change,h),String.class).getStatusCode().value());
  assertEquals(400,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(Map.of("name"," ","expectedVersion",2),h),String.class).getStatusCode().value());
  assertEquals(400,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(Map.of("name","X","expectedVersion",0),h),String.class).getStatusCode().value());
  assertEquals(400,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(Map.of("name","X"),h),String.class).getStatusCode().value());
  assertEquals(401,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(change),String.class).getStatusCode().value());
  var b=service.bootstrap("room-edit-b","Other Center","admin",PASSWORD);
  var otherRaw=service.login(b.key(),"admin",PASSWORD).token();
  var otherDept=service.createDepartment(service.authenticate(otherRaw),b.id(),"imaging","Other Imaging");
  var otherPath="/api/tenants/"+b.id()+"/departments/"+otherDept.id()+"/rooms/"+created.get("id");
  assertEquals(403,http.exchange(otherPath,HttpMethod.PATCH,new HttpEntity<>(change,h),String.class).getStatusCode().value());
  assertEquals(404,http.exchange(otherPath,HttpMethod.PATCH,new HttpEntity<>(change,token(otherRaw)),String.class).getStatusCode().value());
  var gate=new CountDownLatch(1);
  try(var pool=Executors.newFixedThreadPool(2)) {
   var jobs=new ArrayList<Future<Integer>>();
   for(int i=0;i<2;i++) {final int index=i; jobs.add(pool.submit(()->{gate.await();return http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(Map.of("name","Winner"+index,"expectedVersion",2),h),String.class).getStatusCode().value();}));}
   gate.countDown();var outcomes=new HashSet<Integer>();for(var job:jobs)outcomes.add(job.get(15,TimeUnit.SECONDS));assertEquals(Set.of(200,409),outcomes);
  }
  var id=UUID.fromString(created.get("id").toString());
  var before=jdbc().queryForMap("SELECT * FROM exam_room WHERE id=?",id);
  assertEquals(3L,((Number)before.get("version")).longValue());assertEquals("edit-ct",before.get("code"));assertEquals(dept.id(),before.get("department_id"));
  jdbc().execute("CREATE FUNCTION fail_equipment_edit() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic edit failure'; END $$");
  jdbc().execute("CREATE TRIGGER fail_equipment_edit BEFORE UPDATE ON exam_room FOR EACH ROW EXECUTE FUNCTION fail_equipment_edit()");
  var current=Map.of("name","Failed","expectedVersion",3);
  try {assertEquals(500,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(current,h),String.class).getStatusCode().value());}
  finally {jdbc().execute("DROP TRIGGER fail_equipment_edit ON exam_room");jdbc().execute("DROP FUNCTION fail_equipment_edit()");}
  assertEquals(before,jdbc().queryForMap("SELECT * FROM exam_room WHERE id=?",id));
  service.logout(raw);
  assertEquals(401,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(current,h),String.class).getStatusCode().value());
  assertEquals(before,jdbc().queryForMap("SELECT * FROM exam_room WHERE id=?",id));
  assertThrows(IdentityService.Denied.class,()->service.editRoom(actor,a.id(),dept.id(),id,"Revoked",3L));
  var expiredRaw=service.login(a.key(),"admin",PASSWORD).token();var expiredActor=service.authenticate(expiredRaw);
  jdbc().update("UPDATE auth_session SET expires_at=clock_timestamp()-interval '1 second' WHERE token_hash=?",IdentityService.digest(expiredRaw));
  assertThrows(IdentityService.Denied.class,()->service.editRoom(expiredActor,a.id(),dept.id(),id,"Expired",3L));
  assertEquals(before,jdbc().queryForMap("SELECT * FROM exam_room WHERE id=?",id));
 }
 @Test void equipmentEditVersionIsolationAndRollback() throws Exception {
  var a=service.bootstrap("equipment-edit","Edit Center","admin",PASSWORD);
  var raw=service.login(a.key(),"admin",PASSWORD).token(); var h=token(raw); var actor=service.authenticate(raw);
  var dept=service.createDepartment(actor,a.id(),"imaging","Imaging");
  var base="/api/tenants/"+a.id()+"/departments/"+dept.id()+"/equipment";
  var created=http.exchange(base,HttpMethod.POST,new HttpEntity<>(Map.of("code","edit-ct","name","Original","typeCode","ct"),h),Map.class).getBody();
  assertEquals(1,((Number)created.get("version")).intValue());
  var path=base+"/"+created.get("id");
  var change=Map.of("name","Updated","typeCode","mr","expectedVersion",1);
  assertEquals(200,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(change,h),Map.class).getStatusCode().value());
  assertEquals(409,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(change,h),String.class).getStatusCode().value());
  assertEquals(400,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(Map.of("name"," ","typeCode","ct","expectedVersion",2),h),String.class).getStatusCode().value());
  assertEquals(400,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(Map.of("name","X","typeCode","CT","expectedVersion",2),h),String.class).getStatusCode().value());
  assertEquals(400,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(Map.of("name","X","typeCode","ct"),h),String.class).getStatusCode().value());
  assertEquals(401,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(change),String.class).getStatusCode().value());
  var b=service.bootstrap("equipment-edit-b","Other Center","admin",PASSWORD);
  var otherRaw=service.login(b.key(),"admin",PASSWORD).token();
  var otherDept=service.createDepartment(service.authenticate(otherRaw),b.id(),"imaging","Other Imaging");
  var otherPath="/api/tenants/"+b.id()+"/departments/"+otherDept.id()+"/equipment/"+created.get("id");
  assertEquals(403,http.exchange(otherPath,HttpMethod.PATCH,new HttpEntity<>(change,h),String.class).getStatusCode().value());
  assertEquals(404,http.exchange(otherPath,HttpMethod.PATCH,new HttpEntity<>(change,token(otherRaw)),String.class).getStatusCode().value());
  var gate=new CountDownLatch(1);
  try(var pool=Executors.newFixedThreadPool(2)) {
   var jobs=new ArrayList<Future<Integer>>();
   for(int i=0;i<2;i++) {final int index=i; jobs.add(pool.submit(()->{gate.await();return http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(Map.of("name","Winner"+index,"typeCode",index==0?"ct":"mr","expectedVersion",2),h),String.class).getStatusCode().value();}));}
   gate.countDown();var outcomes=new HashSet<Integer>();for(var job:jobs)outcomes.add(job.get(15,TimeUnit.SECONDS));assertEquals(Set.of(200,409),outcomes);
  }
  var id=UUID.fromString(created.get("id").toString());
  var before=jdbc().queryForMap("SELECT * FROM equipment WHERE id=?",id);
  assertEquals(3L,((Number)before.get("version")).longValue());assertEquals("edit-ct",before.get("code"));assertEquals(dept.id(),before.get("department_id"));
  jdbc().execute("CREATE FUNCTION fail_equipment_edit() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic edit failure'; END $$");
  jdbc().execute("CREATE TRIGGER fail_equipment_edit BEFORE UPDATE ON equipment FOR EACH ROW EXECUTE FUNCTION fail_equipment_edit()");
  var current=Map.of("name","Failed","typeCode","ct","expectedVersion",3);
  try {assertEquals(500,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(current,h),String.class).getStatusCode().value());}
  finally {jdbc().execute("DROP TRIGGER fail_equipment_edit ON equipment");jdbc().execute("DROP FUNCTION fail_equipment_edit()");}
  assertEquals(before,jdbc().queryForMap("SELECT * FROM equipment WHERE id=?",id));
  service.logout(raw);
  assertEquals(401,http.exchange(path,HttpMethod.PATCH,new HttpEntity<>(current,h),String.class).getStatusCode().value());
  assertEquals(before,jdbc().queryForMap("SELECT * FROM equipment WHERE id=?",id));
  assertThrows(IdentityService.Denied.class,()->service.editEquipment(actor,a.id(),dept.id(),id,"Revoked","ct",3L));
  var expiredRaw=service.login(a.key(),"admin",PASSWORD).token();var expiredActor=service.authenticate(expiredRaw);
  jdbc().update("UPDATE auth_session SET expires_at=clock_timestamp()-interval '1 second' WHERE token_hash=?",IdentityService.digest(expiredRaw));
  assertThrows(IdentityService.Denied.class,()->service.editEquipment(expiredActor,a.id(),dept.id(),id,"Expired","ct",3L));
  assertEquals(before,jdbc().queryForMap("SELECT * FROM equipment WHERE id=?",id));
 }
 @Test void staffFoundationHttpAndDatabase() throws Exception {
  var a=service.bootstrap("staff-a","Synthetic equipment A","admin",PASSWORD);
  var b=service.bootstrap("staff-b","Synthetic equipment B","admin",PASSWORD);
  var t=service.login(a.key(),"admin",PASSWORD).token(); var h=token(t);
  var actor=service.authenticate(t); var d=service.createDepartment(actor,a.id(),"imaging","Imaging");
  var base="/api/tenants/"+a.id()+"/departments/"+d.id()+"/staff";
  var body=Map.of("code","ct-01","name","Synthetic CT");
  assertEquals(201,http.exchange(base,HttpMethod.POST,new HttpEntity<>(body,h),Map.class).getStatusCode().value());
  assertEquals(409,http.exchange(base,HttpMethod.POST,new HttpEntity<>(body,h),String.class).getStatusCode().value());
  var detail=http.exchange(base+"/by-code/ct-01",HttpMethod.GET,new HttpEntity<>(h),Map.class).getBody();
  assertEquals("Synthetic CT",detail.get("name"));
  assertEquals(200,http.exchange(base+"/"+detail.get("id"),HttpMethod.GET,new HttpEntity<>(h),Map.class).getStatusCode().value());
  assertEquals(200,http.exchange(base+"?limit=1",HttpMethod.GET,new HttpEntity<>(h),Map.class).getStatusCode().value());
  assertEquals(400,http.exchange(base+"?limit=101",HttpMethod.GET,new HttpEntity<>(h),String.class).getStatusCode().value());
  assertEquals(400,http.exchange(base,HttpMethod.POST,new HttpEntity<>(Map.of("code","BAD","name","Name"),h),String.class).getStatusCode().value());
  assertEquals(400,http.exchange(base,HttpMethod.POST,new HttpEntity<>(Map.of("code","bad","name"," "),h),String.class).getStatusCode().value());
  assertEquals(401,http.postForEntity(base,body,String.class).getStatusCode().value());
  var tb=service.login(b.key(),"admin",PASSWORD).token(); var ab=service.authenticate(tb);
  var db=service.createDepartment(ab,b.id(),"imaging","Imaging B");
  var baseB="/api/tenants/"+b.id()+"/departments/"+db.id()+"/staff";
  assertEquals(403,http.exchange(baseB,HttpMethod.POST,new HttpEntity<>(body,h),String.class).getStatusCode().value());
  assertEquals(404,http.exchange(baseB+"/"+detail.get("id"),HttpMethod.GET,new HttpEntity<>(token(tb)),String.class).getStatusCode().value());
  assertEquals(201,http.exchange(baseB,HttpMethod.POST,new HttpEntity<>(body,token(tb)),Map.class).getStatusCode().value());
  assertEquals(404,http.exchange("/api/tenants/"+a.id()+"/departments/"+db.id()+"/staff",HttpMethod.POST,new HttpEntity<>(body,h),String.class).getStatusCode().value());
  assertThrows(org.springframework.dao.DataAccessException.class,()->jdbc().update("INSERT INTO staff_member(id,tenant_id,department_id,code,name) VALUES (?,?,?,?,?)",UUID.randomUUID(),a.id(),db.id(),"cross","Cross"));
  var latch=new CountDownLatch(1);
  try(var pool=Executors.newFixedThreadPool(2)) {
   var jobs=new ArrayList<Future<Integer>>();
   for(int i=0;i<2;i++) jobs.add(pool.submit(()->{latch.await();return http.exchange(base,HttpMethod.POST,new HttpEntity<>(Map.of("code","race","name","Race"),h),String.class).getStatusCode().value();}));
   latch.countDown(); var results=new HashSet<Integer>(); for(var job:jobs)results.add(job.get(15,TimeUnit.SECONDS));
   assertEquals(Set.of(201,409),results);
  }
  assertEquals(2,jdbc().queryForObject("SELECT count(*) FROM staff_member WHERE tenant_id=?",Integer.class,a.id()));
  jdbc().execute("CREATE FUNCTION equipment_failure() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic equipment failure'; END $$");
  jdbc().execute("CREATE TRIGGER equipment_failure AFTER INSERT ON staff_member FOR EACH ROW EXECUTE FUNCTION equipment_failure()");
  try { assertEquals(500,http.exchange(base,HttpMethod.POST,new HttpEntity<>(Map.of("code","fail","name","Fail"),h),String.class).getStatusCode().value()); }
  finally { jdbc().execute("DROP TRIGGER equipment_failure ON staff_member"); jdbc().execute("DROP FUNCTION equipment_failure()"); }
  assertEquals(2,jdbc().queryForObject("SELECT count(*) FROM staff_member WHERE tenant_id=?",Integer.class,a.id()));
  service.logout(t);
  assertEquals(401,http.exchange(base,HttpMethod.POST,new HttpEntity<>(body,h),String.class).getStatusCode().value());
  assertThrows(IdentityService.Denied.class,()->service.createStaff(actor,a.id(),d.id(),"revoked","Denied"));
  assertEquals(2,jdbc().queryForObject("SELECT count(*) FROM staff_member WHERE tenant_id=?",Integer.class,a.id()));
 }
 @Test void equipmentFoundationHttpAndDatabase() throws Exception {
  var a=service.bootstrap("equipment-a","Synthetic equipment A","admin",PASSWORD);
  var b=service.bootstrap("equipment-b","Synthetic equipment B","admin",PASSWORD);
  var t=service.login(a.key(),"admin",PASSWORD).token(); var h=token(t);
  var actor=service.authenticate(t); var d=service.createDepartment(actor,a.id(),"imaging","Imaging");
  var base="/api/tenants/"+a.id()+"/departments/"+d.id()+"/equipment";
  var body=Map.of("code","ct-01","name","Synthetic CT","typeCode","ct");
  assertEquals(201,http.exchange(base,HttpMethod.POST,new HttpEntity<>(body,h),Map.class).getStatusCode().value());
  assertEquals(409,http.exchange(base,HttpMethod.POST,new HttpEntity<>(body,h),String.class).getStatusCode().value());
  var detail=http.exchange(base+"/by-code/ct-01",HttpMethod.GET,new HttpEntity<>(h),Map.class).getBody();
  assertEquals("ct",detail.get("typeCode"));
  assertEquals(200,http.exchange(base+"/"+detail.get("id"),HttpMethod.GET,new HttpEntity<>(h),Map.class).getStatusCode().value());
  assertEquals(200,http.exchange(base+"?limit=1",HttpMethod.GET,new HttpEntity<>(h),Map.class).getStatusCode().value());
  assertEquals(400,http.exchange(base+"?limit=101",HttpMethod.GET,new HttpEntity<>(h),String.class).getStatusCode().value());
  assertEquals(400,http.exchange(base,HttpMethod.POST,new HttpEntity<>(Map.of("code","bad","name","Name","typeCode","CT"),h),String.class).getStatusCode().value());
  assertEquals(400,http.exchange(base,HttpMethod.POST,new HttpEntity<>(Map.of("code","bad","name","Name"),h),String.class).getStatusCode().value());
  assertEquals(401,http.postForEntity(base,body,String.class).getStatusCode().value());
  var tb=service.login(b.key(),"admin",PASSWORD).token(); var ab=service.authenticate(tb);
  var db=service.createDepartment(ab,b.id(),"imaging","Imaging B");
  var baseB="/api/tenants/"+b.id()+"/departments/"+db.id()+"/equipment";
  assertEquals(403,http.exchange(baseB,HttpMethod.POST,new HttpEntity<>(body,h),String.class).getStatusCode().value());
  assertEquals(404,http.exchange(baseB+"/"+detail.get("id"),HttpMethod.GET,new HttpEntity<>(token(tb)),String.class).getStatusCode().value());
  assertEquals(201,http.exchange(baseB,HttpMethod.POST,new HttpEntity<>(body,token(tb)),Map.class).getStatusCode().value());
  assertEquals(404,http.exchange("/api/tenants/"+a.id()+"/departments/"+db.id()+"/equipment",HttpMethod.POST,new HttpEntity<>(body,h),String.class).getStatusCode().value());
  assertThrows(org.springframework.dao.DataAccessException.class,()->jdbc().update("INSERT INTO equipment(id,tenant_id,department_id,code,name,type_code) VALUES (?,?,?,?,?,?)",UUID.randomUUID(),a.id(),db.id(),"cross","Cross","ct"));
  var latch=new CountDownLatch(1);
  try(var pool=Executors.newFixedThreadPool(2)) {
   var jobs=new ArrayList<Future<Integer>>();
   for(int i=0;i<2;i++) jobs.add(pool.submit(()->{latch.await();return http.exchange(base,HttpMethod.POST,new HttpEntity<>(Map.of("code","race","name","Race","typeCode","ct"),h),String.class).getStatusCode().value();}));
   latch.countDown(); var results=new HashSet<Integer>(); for(var job:jobs)results.add(job.get(15,TimeUnit.SECONDS));
   assertEquals(Set.of(201,409),results);
  }
  assertEquals(2,jdbc().queryForObject("SELECT count(*) FROM equipment WHERE tenant_id=?",Integer.class,a.id()));
  jdbc().execute("CREATE FUNCTION equipment_failure() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic equipment failure'; END $$");
  jdbc().execute("CREATE TRIGGER equipment_failure AFTER INSERT ON equipment FOR EACH ROW EXECUTE FUNCTION equipment_failure()");
  try { assertEquals(500,http.exchange(base,HttpMethod.POST,new HttpEntity<>(Map.of("code","fail","name","Fail","typeCode","ct"),h),String.class).getStatusCode().value()); }
  finally { jdbc().execute("DROP TRIGGER equipment_failure ON equipment"); jdbc().execute("DROP FUNCTION equipment_failure()"); }
  assertEquals(2,jdbc().queryForObject("SELECT count(*) FROM equipment WHERE tenant_id=?",Integer.class,a.id()));
  service.logout(t);
  assertEquals(401,http.exchange(base,HttpMethod.POST,new HttpEntity<>(body,h),String.class).getStatusCode().value());
  assertThrows(IdentityService.Denied.class,()->service.createEquipment(actor,a.id(),d.id(),"revoked","Denied","ct"));
  assertEquals(2,jdbc().queryForObject("SELECT count(*) FROM equipment WHERE tenant_id=?",Integer.class,a.id()));
 }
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
