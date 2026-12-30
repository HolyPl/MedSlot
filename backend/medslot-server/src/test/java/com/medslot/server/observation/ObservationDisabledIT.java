package com.medslot.server.observation;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.test.context.*;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={"medslot.observation.enabled=false","medslot.notice.worker.enabled=false","medslot.waitlist.worker.enabled=false","medslot.incident.mq-enabled=false"})
@ActiveProfiles("identity")
@org.junit.jupiter.api.extension.ExtendWith(com.medslot.server.TestSweeperLifecycleExtension.class)
class ObservationDisabledIT {
 static final String SCHEMA="observe_off_"+UUID.randomUUID().toString().replace("-","");
 @DynamicPropertySource static void props(DynamicPropertyRegistry r){r.add("medslot.db.schema",()->SCHEMA);}
 @Autowired IdentityService identity;@Autowired TestRestTemplate http;
 @AfterAll static void clean(){new JdbcTemplate(DatabaseMigrations.environmentDataSource()).execute("DROP SCHEMA IF EXISTS "+SCHEMA+" CASCADE");}
 @Test void disabledHasNoRoutesNoSamplesAndNoOutboxMetadata() {
  String password="SyntheticPassword1002!";var tenant=identity.bootstrap("off-observe","Synthetic","admin",password);var token=identity.login(tenant.key(),"admin",password).token();var h=new HttpHeaders();h.setBearerAuth(token);
  for(String suffix:List.of("summary","events"))assertEquals(404,http.exchange("/api/tenants/"+tenant.id()+"/operations/"+suffix,HttpMethod.GET,new HttpEntity<>(h),String.class).getStatusCode().value());
  try(var scope=identity.observation().root(tenant.id(),UUID.randomUUID())){assertNull(com.medslot.infrastructure.observation.Observation.current());assertNull(com.medslot.infrastructure.observation.Observation.outboxContext(tenant.id().toString()));}
  var health=http.getForEntity("/actuator/health",String.class);assertEquals(200,health.getStatusCode().value());assertFalse(health.getBody().contains("components"));assertFalse(health.getBody().contains("127.0.0.1"));
  for(String endpoint:List.of("env","beans","metrics"))assertEquals(404,http.exchange("/actuator/"+endpoint,HttpMethod.GET,new HttpEntity<>(h),String.class).getStatusCode().value());
  assertEquals(0,identity.observation().queued());assertNull(org.slf4j.MDC.get("traceId"));
 }
}
