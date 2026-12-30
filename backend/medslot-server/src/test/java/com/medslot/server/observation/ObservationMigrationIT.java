package com.medslot.server.observation;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.outbox.OutboxDeliveryStore;
import java.util.*;
import java.time.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;
class ObservationMigrationIT {
 @Test void v61UpgradePreservesOldOutboxAndNewMinimalConstraints() {
  String schema="observe_upgrade_"+UUID.randomUUID().toString().replace("-","");var ds=DatabaseMigrations.environmentDataSource();
  try{
   DatabaseMigrations.configure(ds,schema).getConfiguration();
   org.flywaydb.core.Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema).locations("classpath:db/migration","classpath:db/outbox").target("61").load().migrate();ds.setCurrentSchema(schema+",public");var j=new JdbcTemplate(ds);
   var identity=new IdentityService(ds);var tenant=identity.bootstrap("migration-observe","Synthetic","admin","StrongPass1002!");String id="old-"+UUID.randomUUID();String body="{\"eventId\":\""+id+"\",\"tenantId\":\""+tenant.id()+"\",\"eventType\":\"Legacy\"}";
   j.update("INSERT INTO outbox_event(event_id,tenant_id,envelope) VALUES(?,?,?::jsonb)",id,tenant.id().toString(),body);
   assertEquals(1,new OutboxDeliveryStore(ds,3).claim(1,Duration.ofSeconds(1)).size());
   DatabaseMigrations.configure(ds,schema).migrate();assertEquals("62",DatabaseMigrations.configure(ds,schema).info().current().getVersion().toString());
   assertNull(j.queryForMap("SELECT trace_id FROM outbox_event WHERE event_id=?",id).get("trace_id"));assertEquals("Legacy",j.queryForObject("SELECT envelope->>'eventType' FROM outbox_event WHERE event_id=?",String.class,id));
   assertEquals(0,j.queryForObject("SELECT count(*) FROM operation_observation",Integer.class));
   assertThrows(org.springframework.dao.DataAccessException.class,()->j.update("INSERT INTO operation_observation(tenant_id,trace_id,correlation_id,span_id,operation,stage,outcome,reason_code,elapsed_us) VALUES(?,?,?,?,'RAW_SQL','FINISH','OK','NONE',0)",tenant.id(),UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID()));
   assertThrows(org.springframework.dao.DataAccessException.class,()->j.update("UPDATE outbox_event SET trace_id=? WHERE event_id=?",UUID.randomUUID(),id));
   var columns=j.queryForList("SELECT column_name FROM information_schema.columns WHERE table_schema=? AND table_name='operation_observation'",String.class,schema);assertFalse(columns.contains("detail"));assertFalse(columns.contains("payload"));assertFalse(columns.contains("patient_id"));
   System.out.println("D1002_MIGRATION V61_V62 oldOutbox=preserved legacyStore=compatible constraints=PASS");
  }finally{new JdbcTemplate(DatabaseMigrations.environmentDataSource()).execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE");}
 }
}
