package com.medslot.server.identity;

import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={"medslot.auth.cleanup.initial-delay-ms=100","medslot.auth.cleanup.fixed-delay-ms=100"})
@ActiveProfiles("identity")
@org.springframework.test.annotation.DirtiesContext(classMode=org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
class IdentityAuditAtomicityIT {
 static final String SCHEMA="audit_atomic_"+UUID.randomUUID().toString().replace("-","");
 static final String PASSWORD="Synthetic-password-91";
 @DynamicPropertySource static void props(DynamicPropertyRegistry r){r.add("medslot.db.schema",()->SCHEMA);}
 @Autowired IdentityService service;
 @Autowired org.springframework.boot.test.web.client.TestRestTemplate http;
 static JdbcTemplate jdbc(){var ds=DatabaseMigrations.environmentDataSource();ds.setCurrentSchema(SCHEMA+",public");return new JdbcTemplate(ds);}
 @AfterAll static void clean(){jdbc().execute("DROP SCHEMA "+SCHEMA+" CASCADE");}
 Map<String,Object> state(UUID tenant){
  var result=new LinkedHashMap<String,Object>();
  for(var table:List.of("tenant","principal","principal_role","staff_member","auth_session","auth_event"))
   result.put(table,jdbc().queryForList("SELECT * FROM "+table+" WHERE "+(table.equals("tenant")?"id":"tenant_id")+"=? ORDER BY 1",tenant));
  return result;
 }
 @Test void auditFailureRollsBackAuthorityWritesAndStaffStatusIsAudited(){
  var t=service.bootstrap("atomic-audit","Synthetic","admin",PASSWORD);
  var raw=service.login(t.key(),"admin",PASSWORD).token();var a=service.authenticate(raw);
  var d=service.createDepartment(a,t.id(),"imaging","Synthetic");var f=service.createStaff(a,t.id(),d.id(),"worker","Synthetic");
  var p=service.createStaffAccount(a,t.id(),f.id(),"worker",PASSWORD);
  var worker=service.login(t.key(),"worker",PASSWORD).token();
  var before=state(t.id());
  jdbc().execute("CREATE FUNCTION reject_audit() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic audit unavailable'; END $$");
  jdbc().execute("CREATE TRIGGER reject_audit BEFORE INSERT ON auth_event FOR EACH ROW EXECUTE FUNCTION reject_audit()");
  try {
   var writes=List.<Runnable>of(
    ()->service.setAccountActive(a,t.id(),p.principalId(),false,1L),
    ()->service.replaceAccountRoles(a,t.id(),p.principalId(),List.of("ADMIN","EXAM_STAFF"),1L),
    ()->service.resetAccountPassword(a,t.id(),p.principalId(),"Synthetic-replacement-92",1L),
    ()->service.setStaffActive(a,t.id(),d.id(),f.id(),false,1L),
    ()->service.setTenantActive(t.key(),false,1L),
    ()->service.login(t.key(),"worker",PASSWORD));
   for(var write:writes){assertThrows(org.springframework.dao.DataAccessException.class,write::run);assertEquals(before,state(t.id()));}
  } finally {jdbc().execute("DROP TRIGGER reject_audit ON auth_event");jdbc().execute("DROP FUNCTION reject_audit()");}
  assertNotNull(service.authenticate(worker));
  service.setStaffActive(a,t.id(),d.id(),f.id(),false,1L);
  assertEquals(1,jdbc().queryForObject("SELECT count(*) FROM auth_event WHERE tenant_id=? AND event_type='STAFF_STATE_CHANGED' AND actor_id=? AND principal_id=?",Integer.class,t.id(),a.id(),p.principalId()));
  assertThrows(IdentityService.Denied.class,()->service.currentIdentity(serviceActor(p.principalId(),t.id(),worker)));
 }
 private IdentityService.Actor serviceActor(UUID id,UUID tenant,String token){return new IdentityService.Actor(id,tenant,IdentityService.digest(token));}
 @Test void revokedPatientCannotCommitPasswordAfterWaitingForAuthorityLock() throws Exception {
  var t=service.bootstrap("patient-lock","Synthetic","admin",PASSWORD);var admin=service.authenticate(service.login(t.key(),"admin",PASSWORD).token());
  var patient=service.createPatient(admin,t.id(),"patient","Synthetic");var account=service.createPatientAccount(admin,t.id(),patient.id(),"patient",PASSWORD);
  var raw=service.login(t.key(),"patient",PASSWORD).token();var actor=service.authenticate(raw);
  var ds=DatabaseMigrations.environmentDataSource();ds.setCurrentSchema(SCHEMA+",public");
  try(var gate=ds.getConnection();var pool=java.util.concurrent.Executors.newSingleThreadExecutor()) {
   gate.setAutoCommit(false);
   try(var lock=gate.prepareStatement("SELECT id FROM principal WHERE id=? FOR UPDATE")){lock.setObject(1,account.principalId());lock.executeQuery().close();}
   var work=pool.submit(()->service.changePatientPassword(actor,t.id(),PASSWORD,"Synthetic-replacement-92"));
   try {
    long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
    boolean waiting=false;
    while(System.nanoTime()<deadline) {
     waiting=jdbc().queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock' AND query LIKE '%principal%FOR UPDATE%'",Integer.class)>0;
     if(waiting)break;Thread.sleep(25);
    }
    assertTrue(waiting,"Password writer must reach the actual PostgreSQL row lock");
    try(var revoke=gate.prepareStatement("UPDATE auth_session SET revoked_at=clock_timestamp() WHERE token_hash=?")){revoke.setString(1,IdentityService.digest(raw));revoke.executeUpdate();}
    gate.commit();
    var failure=assertThrows(java.util.concurrent.ExecutionException.class,()->work.get(10,java.util.concurrent.TimeUnit.SECONDS));
    assertInstanceOf(IdentityService.Denied.class,failure.getCause());
    assertEquals(1L,jdbc().queryForObject("SELECT version FROM principal WHERE id=?",Long.class,account.principalId()));
    assertNotNull(service.login(t.key(),"patient",PASSWORD));
   } finally {gate.rollback();}
  }
 }
 @Test void patientAndCreationAndLogoutAuditFailuresLeaveNoPartialChange() {
  var t=service.bootstrap("patient-audit","Synthetic","admin",PASSWORD);var raw=service.login(t.key(),"admin",PASSWORD).token();var a=service.authenticate(raw);
  var patient=service.createPatient(a,t.id(),"patient","Synthetic");service.createPatientAccount(a,t.id(),patient.id(),"patient",PASSWORD);
  var patientRaw=service.login(t.key(),"patient",PASSWORD).token();var pa=service.authenticate(patientRaw);
  var d=service.createDepartment(a,t.id(),"imaging","Synthetic");var staff=service.createStaff(a,t.id(),d.id(),"worker","Synthetic");
  var other=service.createPatient(a,t.id(),"other","Synthetic");var before=state(t.id());
  jdbc().execute("CREATE FUNCTION reject_patient_audit() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic audit unavailable'; END $$");
  jdbc().execute("CREATE TRIGGER reject_patient_audit BEFORE INSERT ON auth_event FOR EACH ROW EXECUTE FUNCTION reject_patient_audit()");
  try {
   for(var write:List.<Runnable>of(()->service.changePatientPassword(pa,t.id(),PASSWORD,"Synthetic-replacement-92"),()->service.createPatientAccount(a,t.id(),other.id(),"other",PASSWORD),()->service.createStaffAccount(a,t.id(),staff.id(),"worker",PASSWORD),()->service.logout(patientRaw))) {
    assertThrows(org.springframework.dao.DataAccessException.class,write::run);assertEquals(before,state(t.id()));
   }
  } finally {jdbc().execute("DROP TRIGGER reject_patient_audit ON auth_event");jdbc().execute("DROP FUNCTION reject_patient_audit()");}
  service.logout(patientRaw);assertThrows(IdentityService.Denied.class,()->service.authenticate(patientRaw));
  assertEquals(1,jdbc().queryForObject("SELECT count(*) FROM auth_event WHERE tenant_id=? AND event_type='LOGOUT_SUCCEEDED'",Integer.class,t.id()));
 }
 @Test void adminAccountDirectoryIsPagedIsolatedAndSafe() {
  var t=service.bootstrap("account-directory","Synthetic","admin",PASSWORD);var raw=service.login(t.key(),"admin",PASSWORD).token();var a=service.authenticate(raw);
  var p=service.createPatient(a,t.id(),"patient","Synthetic");service.createPatientAccount(a,t.id(),p.id(),"patient",PASSWORD);
  var patient=service.login(t.key(),"patient",PASSWORD).token();var other=service.bootstrap("directory-other","Synthetic","admin",PASSWORD);
  var h=new org.springframework.http.HttpHeaders();h.setBearerAuth(raw);
  var path="/api/tenants/"+t.id()+"/accounts";
  var response=http.exchange(path+"?limit=1",org.springframework.http.HttpMethod.GET,new org.springframework.http.HttpEntity<>(h),com.fasterxml.jackson.databind.JsonNode.class);
  assertEquals(200,response.getStatusCode().value());assertTrue(response.getBody().path("hasMore").asBoolean());assertEquals(1,response.getBody().path("items").size());
  assertFalse(response.getBody().toString().contains("password"));assertFalse(response.getBody().toString().contains("token"));
  assertEquals(2,service.accounts(a,t.id(),100,0).items().size());assertEquals(0,service.accounts(a,t.id(),100,2).items().size());
  assertThrows(IllegalArgumentException.class,()->service.accounts(a,t.id(),101,0));assertThrows(IdentityService.Denied.class,()->service.accounts(a,other.id(),10,0));
  h.setBearerAuth(patient);assertEquals(403,http.exchange(path,org.springframework.http.HttpMethod.GET,new org.springframework.http.HttpEntity<>(h),String.class).getStatusCode().value());
 }
 @Test void realSchedulerRemovesOnlyExpiredOldSessions() throws Exception {
  var t=service.bootstrap("scheduler-audit","Synthetic","admin",PASSWORD);
  var live=service.login(t.key(),"admin",PASSWORD).token();var old=service.login(t.key(),"admin",PASSWORD).token();
  jdbc().update("UPDATE auth_session SET expires_at=clock_timestamp()-interval '9 days' WHERE token_hash=?",IdentityService.digest(old));
  long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
  while(jdbc().queryForObject("SELECT count(*) FROM auth_session WHERE token_hash=?",Integer.class,IdentityService.digest(old))!=0 && System.nanoTime()<deadline) Thread.sleep(50);
  assertEquals(0,jdbc().queryForObject("SELECT count(*) FROM auth_session WHERE token_hash=?",Integer.class,IdentityService.digest(old)));
  assertNotNull(service.authenticate(live));
 }
}
