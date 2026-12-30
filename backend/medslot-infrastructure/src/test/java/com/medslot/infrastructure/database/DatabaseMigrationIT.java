package com.medslot.infrastructure.database;

import java.nio.file.Files;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

class DatabaseMigrationIT {
    @Test void v55WithDataUpgradesCleanlyToV56AndEnforcesChangeConstraints() {
        var ds = DatabaseMigrations.environmentDataSource();
        var jdbc = new JdbcTemplate(ds);
        var schema = "v55_to_v56_" + UUID.randomUUID().toString().replace("-", "");
        try {
            Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration", "classpath:db/outbox").target("55").cleanDisabled(true).load().migrate();
            UUID tenant = UUID.randomUUID(), principal = UUID.randomUUID(), patient = UUID.randomUUID(),
                order = UUID.randomUUID(), runId = UUID.randomUUID(), sessionId = UUID.randomUUID();
            jdbc.update("INSERT INTO " + schema + ".tenant(id,tenant_key,name) VALUES (?,'v55-upg','V55 Upgrade')", tenant);
            jdbc.update("INSERT INTO " + schema + ".principal(id,tenant_id,username,password_hash) VALUES (?,?,'p55','unused')", principal, tenant);
            jdbc.update("INSERT INTO " + schema + ".patient(id,tenant_id,code,name) VALUES (?,?,'pat55','Pat 55')", patient, tenant);
            jdbc.update("INSERT INTO " + schema + ".exam_order(tenant_id,id,patient_id,created_by) VALUES (?,?,?,?)", tenant, order, patient, principal);
            jdbc.update("INSERT INTO " + schema + ".agent_session(tenant_id,id,principal_id,patient_id) VALUES (?,?,?,?)",
                tenant, sessionId, principal, patient);
            jdbc.update("INSERT INTO " + schema + ".agent_run(tenant_id,id,session_id,principal_id,patient_id,order_id,order_revision,phase,budget,run_kind) VALUES (?,?,?,?,?,?,1,'TRIAL_READY','{}'::jsonb,'READ_ONLY')",
                tenant, runId, sessionId, principal, patient, order);

            DatabaseMigrations.configure(ds, schema).migrate();

            assertEquals("READ_ONLY", jdbc.queryForObject("SELECT run_kind FROM " + schema + ".agent_run WHERE tenant_id=? AND id=?", String.class, tenant, runId));
            // V56 table agent_attempt_ticket exists and enforces attempt_no BETWEEN 1 AND 3
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("INSERT INTO " + schema + ".agent_attempt_ticket(tenant_id,run_id,action_id,attempt_no,fence) VALUES (?,?,'a1',4,1)", tenant, runId));
        } finally {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test void fulfillmentUpgradePreservesV40HoldReceiptsAndEnforcesActualUsageConstraints() {
        var ds = DatabaseMigrations.environmentDataSource();
        var jdbc = new JdbcTemplate(ds);
        var schema = "fulfill_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        try {
            Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration", "classpath:db/outbox").target("40").cleanDisabled(true).load().migrate();
            UUID tenant = UUID.randomUUID(), principal = UUID.randomUUID(), patient = UUID.randomUUID(),
                dept = UUID.randomUUID(), room = UUID.randomUUID(), exam = UUID.randomUUID(),
                rule = UUID.randomUUID(), order = UUID.randomUUID(), item = UUID.randomUUID(),
                hold = UUID.randomUUID(), plan = UUID.randomUUID(), receiptKey = UUID.randomUUID();
            jdbc.update("INSERT INTO " + schema + ".tenant(id,tenant_key,name) VALUES (?,'v41-upg','V41 Upgrade')", tenant);
            jdbc.update("INSERT INTO " + schema + ".principal(id,tenant_id,username,password_hash) VALUES (?,?,'p1','unused')", principal, tenant);
            jdbc.update("INSERT INTO " + schema + ".patient(id,tenant_id,code,name) VALUES (?,?,'pat1','Pat 1')", patient, tenant);
            jdbc.update("INSERT INTO " + schema + ".department(id,tenant_id,code,name) VALUES (?,?,'img','Img')", dept, tenant);
            jdbc.update("INSERT INTO " + schema + ".exam_room(id,tenant_id,department_id,code,name) VALUES (?,?,?,'r1','R1')", room, tenant, dept);
            jdbc.update("INSERT INTO " + schema + ".exam_item(id,tenant_id,code,name,category_code,description) VALUES (?,?,'ex1','Ex1','img','')", exam, tenant);
            jdbc.update("INSERT INTO " + schema + ".exam_rule_snapshot(tenant_id,id,exam_item_id,source_version,format_version,payload,digest,published_by,change_reason) VALUES (?,?,?,1,2,'{\"formatVersion\":2}',?,?, 'v1')",
                tenant, rule, exam, "a".repeat(64), principal);
            jdbc.update("INSERT INTO " + schema + ".exam_order(tenant_id,id,patient_id,created_by) VALUES (?,?,?,?)", tenant, order, patient, principal);
            jdbc.update("INSERT INTO " + schema + ".exam_order_item(tenant_id,order_id,id,exam_item_id) VALUES (?,?,?,?)", tenant, order, item, exam);
            jdbc.update("INSERT INTO " + schema + ".exam_order_revision(tenant_id,order_id,revision,created_by) VALUES (?,?,1,?)", tenant, order, principal);
            jdbc.update("INSERT INTO " + schema + ".exam_order_rule_binding(tenant_id,order_id,revision,item_id,exam_item_id,rule_ref) VALUES (?,?,1,?,?,?)", tenant, order, item, exam, rule);
            jdbc.update("INSERT INTO " + schema + ".booking_hold(tenant_id,id,principal_id,patient_id,order_id,order_revision,plan_id,plan_digest,canonical_plan,created_at,expires_at,state,version) VALUES (?,?,?,?,?,1,?,?,'{\"version\":\"v1\"}',clock_timestamp(),clock_timestamp()+interval '1 hour','HELD',1)",
                tenant, hold, principal, patient, order, plan, "b".repeat(64));
            jdbc.update("INSERT INTO " + schema + ".operation_receipt(tenant_id,principal_id,operation_type,idempotency_key,request_digest,hold_id,result_payload) VALUES (?,?,'CREATE_HOLD',?,?,?,'{\"holdId\":\"x\"}')",
                tenant, principal, receiptKey, "c".repeat(64), hold);

            DatabaseMigrations.configure(ds, schema).migrate();

            // Existing V40 HELD row & receipt preserved intact.
            assertEquals("HELD", jdbc.queryForObject("SELECT state FROM " + schema + ".booking_hold WHERE tenant_id=? AND id=?", String.class, tenant, hold));
            assertNull(jdbc.queryForObject("SELECT confirmed_at FROM " + schema + ".booking_hold WHERE tenant_id=? AND id=?", java.sql.Timestamp.class, tenant, hold));
            assertEquals("CREATE_HOLD", jdbc.queryForObject("SELECT operation_type FROM " + schema + ".operation_receipt WHERE tenant_id=? AND idempotency_key=?", String.class, tenant, receiptKey));

            // CONFIRMED without confirmed_at rejected by DB constraint.
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("UPDATE " + schema + ".booking_hold SET state='CONFIRMED' WHERE tenant_id=? AND id=?", tenant, hold));
        } finally {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test void bookingHoldUpgradeBackfillsBalancesPreservesUsageOnQuotaIncreaseAndEnforcesConstraints() {
        var ds = DatabaseMigrations.environmentDataSource();
        var jdbc = new JdbcTemplate(ds);
        var schema = "hold_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        try {
            Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration", "classpath:db/outbox").target("39").cleanDisabled(true).load().migrate();
            UUID tenant = UUID.randomUUID(), dept = UUID.randomUUID(), room = UUID.randomUUID(),
                cons = UUID.randomUUID(), bucket = UUID.randomUUID();
            jdbc.update("INSERT INTO " + schema + ".tenant(id,tenant_key,name) VALUES (?,'hold-upg','Hold Upgrade')", tenant);
            jdbc.update("INSERT INTO " + schema + ".department(id,tenant_id,code,name) VALUES (?,?,'imaging','Imaging')", dept, tenant);
            jdbc.update("INSERT INTO " + schema + ".exam_room(id,tenant_id,department_id,code,name) VALUES (?,?,?,'r1','Room 1')", room, tenant, dept);
            jdbc.update("INSERT INTO " + schema + ".consumable_resource(tenant_id,id,department_id,code,name,quantity_unit,initial_quantity) VALUES (?,?,?,'dye','Dye','ml',10)",
                tenant, cons, dept);
            jdbc.update("INSERT INTO " + schema + ".resource_quota_bucket(tenant_id,id,resource_kind,resource_id,business_date,zone_id,general_capacity,reserved_capacity) VALUES (?,?,'ROOM',?,DATE '2030-03-10','UTC',5,2)",
                tenant, bucket, room);

            DatabaseMigrations.configure(ds, schema).migrate();

            // 1. Existing V39 definitions backfilled to 0/0 version=1.
            var sb = jdbc.queryForMap("SELECT reserved,consumed,version FROM " + schema + ".stock_balance WHERE tenant_id=? AND consumable_id=?", tenant, cons);
            assertEquals(0L, ((Number) sb.get("reserved")).longValue());
            assertEquals(0L, ((Number) sb.get("consumed")).longValue());
            assertEquals(1L, ((Number) sb.get("version")).longValue());
            var qb = jdbc.queryForMap("SELECT general_held,general_used,version FROM " + schema + ".quota_balance WHERE tenant_id=? AND bucket_id=?", tenant, bucket);
            assertEquals(0L, ((Number) qb.get("general_held")).longValue());
            assertEquals(0L, ((Number) qb.get("general_used")).longValue());
            assertEquals(1L, ((Number) qb.get("version")).longValue());

            // 2. New consumable and quota definitions automatically initialize balance rows in same transaction.
            UUID cons2 = UUID.randomUUID(), bucket2 = UUID.randomUUID();
            jdbc.update("INSERT INTO " + schema + ".consumable_resource(tenant_id,id,department_id,code,name,quantity_unit,initial_quantity) VALUES (?,?,?,'dye-2','Dye 2','ml',7)",
                tenant, cons2, dept);
            jdbc.update("INSERT INTO " + schema + ".resource_quota_bucket(tenant_id,id,resource_kind,resource_id,business_date,zone_id,general_capacity,reserved_capacity) VALUES (?,?,'CONSUMABLE',?,DATE '2030-03-10','UTC',7,0)",
                tenant, bucket2, cons2);
            assertEquals(1L, jdbc.queryForObject("SELECT version FROM " + schema + ".stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, tenant, cons2));
            assertEquals(1L, jdbc.queryForObject("SELECT version FROM " + schema + ".quota_balance WHERE tenant_id=? AND bucket_id=?", Long.class, tenant, bucket2));

            // 3. Quota capacity increase updates definition version while preserving balance usage and version.
            jdbc.update("UPDATE " + schema + ".quota_balance SET general_held=2,version=2 WHERE tenant_id=? AND bucket_id=?", tenant, bucket);
            jdbc.update("UPDATE " + schema + ".resource_quota_bucket SET general_capacity=8,version=version+1 WHERE tenant_id=? AND id=?", tenant, bucket);
            assertEquals(2L, jdbc.queryForObject("SELECT version FROM " + schema + ".resource_quota_bucket WHERE tenant_id=? AND id=?", Long.class, tenant, bucket));
            var qbAfter = jdbc.queryForMap("SELECT general_held,general_used,version FROM " + schema + ".quota_balance WHERE tenant_id=? AND bucket_id=?", tenant, bucket);
            assertEquals(2L, ((Number) qbAfter.get("general_held")).longValue());
            assertEquals(2L, ((Number) qbAfter.get("version")).longValue());

            // 4. Negative balances and cross-tenant FK rejected by DB constraints.
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("UPDATE " + schema + ".stock_balance SET reserved=-1 WHERE tenant_id=? AND consumable_id=?", tenant, cons));
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("UPDATE " + schema + ".quota_balance SET general_held=-1 WHERE tenant_id=? AND bucket_id=?", tenant, bucket));
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("INSERT INTO " + schema + ".stock_balance(tenant_id,consumable_id) VALUES (?,?)", UUID.randomUUID(), cons));
        } finally {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test void resourceConfigurationUpgradePreservesHistoricalRuleAndPhysicalIdentity(){
        var ds=DatabaseMigrations.environmentDataSource();var jdbc=new JdbcTemplate(ds);
        var schema="configuration_upgrade_"+UUID.randomUUID().toString().replace("-","");
        try{
            Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema).locations("classpath:db/migration","classpath:db/outbox").target("38").cleanDisabled(true).load().migrate();
            UUID tenant=UUID.randomUUID(),principal=UUID.randomUUID(),department=UUID.randomUUID(),room=UUID.randomUUID(),exam=UUID.randomUUID(),rule=UUID.randomUUID();
            jdbc.update("INSERT INTO "+schema+".tenant(id,tenant_key,name) VALUES (?,'configuration-upgrade','Synthetic')",tenant);
            jdbc.update("INSERT INTO "+schema+".principal(id,tenant_id,username,password_hash) VALUES (?,?,'admin','synthetic-unused')",principal,tenant);
            jdbc.update("INSERT INTO "+schema+".department(id,tenant_id,code,name) VALUES (?,?,'imaging','Synthetic')",department,tenant);
            jdbc.update("INSERT INTO "+schema+".exam_room(id,tenant_id,department_id,code,name) VALUES (?,?,?,'room-01','Synthetic')",room,tenant,department);
            jdbc.update("INSERT INTO "+schema+".exam_item(id,tenant_id,code,name,category_code,description) VALUES (?,?,'exam-01','Synthetic','imaging','')",exam,tenant);
            jdbc.update("INSERT INTO "+schema+".exam_rule_snapshot(tenant_id,id,exam_item_id,source_version,format_version,payload,digest,published_by,change_reason) VALUES (?,?,?,1,1,'{\"formatVersion\":1}',?,?, 'old immutable rule')",tenant,rule,exam,"a".repeat(64),principal);
            DatabaseMigrations.configure(ds,schema).migrate();
            assertEquals(room,jdbc.queryForObject("SELECT id FROM "+schema+".resource_capacity_unit WHERE tenant_id=? AND resource_id=? AND unit_index=1",UUID.class,tenant,room));
            assertEquals(1,jdbc.queryForObject("SELECT format_version FROM "+schema+".exam_rule_snapshot WHERE tenant_id=? AND id=?",Integer.class,tenant,rule));
            assertEquals("old immutable rule",jdbc.queryForObject("SELECT change_reason FROM "+schema+".exam_rule_snapshot WHERE tenant_id=? AND id=?",String.class,tenant,rule));
        }finally{jdbc.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE");}
    }
    @Test void staffAccountsUpgradePreservesAdminsAndRevokesOldSessions() {
        var ds=DatabaseMigrations.environmentDataSource();var jdbc=new JdbcTemplate(ds);
        var schema="account_upgrade_"+UUID.randomUUID().toString().replace("-", "");
        try {
            Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema).locations("classpath:db/migration","classpath:db/outbox").target("22").cleanDisabled(true).load().migrate();
            var tenant=UUID.randomUUID();var principal=UUID.randomUUID();
            jdbc.update("INSERT INTO "+schema+".tenant(id,tenant_key,name) VALUES (?,?,?)",tenant,"upgrade-account","Synthetic");
            jdbc.update("INSERT INTO "+schema+".principal(id,tenant_id,username,password_hash,role) VALUES (?,?,?,?,'ADMIN')",principal,tenant,"admin","unchanged-hash");
            jdbc.update("INSERT INTO "+schema+".auth_session(token_hash,tenant_id,principal_id,expires_at) VALUES (?,?,?,clock_timestamp()+interval '1 hour')","a".repeat(64),tenant,principal);
            DatabaseMigrations.configure(ds,schema).migrate();
            assertEquals("ADMIN",jdbc.queryForObject("SELECT role FROM "+schema+".principal_role WHERE principal_id=?",String.class,principal));
            assertEquals("unchanged-hash",jdbc.queryForObject("SELECT password_hash FROM "+schema+".principal WHERE id=?",String.class,principal));
            assertEquals(1L,jdbc.queryForObject("SELECT version FROM "+schema+".principal WHERE id=?",Long.class,principal));
            assertNotNull(jdbc.queryForObject("SELECT revoked_at FROM "+schema+".auth_session WHERE token_hash=?",java.sql.Timestamp.class,"a".repeat(64)));
        } finally {jdbc.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE");}
    }
    @Test void patientVersionUpgradePreservesExistingPatient() {
        var ds=DatabaseMigrations.environmentDataSource();var jdbc=new JdbcTemplate(ds);
        var schema="patient_version_upgrade_"+UUID.randomUUID().toString().replace("-", "");
        try {
            Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema).locations("classpath:db/migration","classpath:db/outbox").target("20").cleanDisabled(true).load().migrate();
            var tenantId=UUID.randomUUID();var deptId=UUID.randomUUID();var id=UUID.randomUUID();
            jdbc.update("INSERT INTO "+schema+".tenant(id,tenant_key,name) VALUES (?,?,?)",tenantId,"old-equipment","Old Center");
            jdbc.update("INSERT INTO "+schema+".department(id,tenant_id,code,name) VALUES (?,?,?,?)",deptId,tenantId,"imaging","Imaging");
            jdbc.update("INSERT INTO "+schema+".patient(id,tenant_id,code,name) VALUES (?,?,?,?)",id,tenantId,"ct-01","Original");
            DatabaseMigrations.configure(ds,schema).migrate();
            var asset=jdbc.queryForMap("SELECT * FROM "+schema+".patient WHERE id=?",id);
            assertEquals(1L,((Number)asset.get("version")).longValue());assertEquals("Original",asset.get("name"));assertEquals("ct-01",asset.get("code"));assertEquals(tenantId,asset.get("tenant_id"));
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc.update("UPDATE "+schema+".patient SET version=0 WHERE id=?",id));
        } finally {jdbc.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE");}
    }
    @Test void staffVersionUpgradePreservesExistingStaff() {
        var ds=DatabaseMigrations.environmentDataSource();var jdbc=new JdbcTemplate(ds);
        var schema="staff_version_upgrade_"+UUID.randomUUID().toString().replace("-", "");
        try {
            Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema).locations("classpath:db/migration","classpath:db/outbox").target("15").cleanDisabled(true).load().migrate();
            var tenantId=UUID.randomUUID();var deptId=UUID.randomUUID();var id=UUID.randomUUID();
            jdbc.update("INSERT INTO "+schema+".tenant(id,tenant_key,name) VALUES (?,?,?)",tenantId,"old-equipment","Old Center");
            jdbc.update("INSERT INTO "+schema+".department(id,tenant_id,code,name) VALUES (?,?,?,?)",deptId,tenantId,"imaging","Imaging");
            jdbc.update("INSERT INTO "+schema+".staff_member(id,tenant_id,department_id,code,name) VALUES (?,?,?,?,?)",id,tenantId,deptId,"ct-01","Original");
            DatabaseMigrations.configure(ds,schema).migrate();
            var asset=jdbc.queryForMap("SELECT * FROM "+schema+".staff_member WHERE id=?",id);
            assertEquals(1L,((Number)asset.get("version")).longValue());assertEquals("Original",asset.get("name"));assertEquals("ct-01",asset.get("code"));assertEquals(deptId,asset.get("department_id"));
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc.update("UPDATE "+schema+".staff_member SET version=0 WHERE id=?",id));
        } finally {jdbc.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE");}
    }
    @Test void roomVersionUpgradePreservesExistingRoom() {
        var ds=DatabaseMigrations.environmentDataSource();var jdbc=new JdbcTemplate(ds);
        var schema="room_version_upgrade_"+UUID.randomUUID().toString().replace("-", "");
        try {
            Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema).locations("classpath:db/migration","classpath:db/outbox").target("11").cleanDisabled(true).load().migrate();
            var tenantId=UUID.randomUUID();var deptId=UUID.randomUUID();var id=UUID.randomUUID();
            jdbc.update("INSERT INTO "+schema+".tenant(id,tenant_key,name) VALUES (?,?,?)",tenantId,"old-equipment","Old Center");
            jdbc.update("INSERT INTO "+schema+".department(id,tenant_id,code,name) VALUES (?,?,?,?)",deptId,tenantId,"imaging","Imaging");
            jdbc.update("INSERT INTO "+schema+".exam_room(id,tenant_id,department_id,code,name) VALUES (?,?,?,?,?)",id,tenantId,deptId,"ct-01","Original");
            DatabaseMigrations.configure(ds,schema).migrate();
            var asset=jdbc.queryForMap("SELECT * FROM "+schema+".exam_room WHERE id=?",id);
            assertEquals(1L,((Number)asset.get("version")).longValue());assertEquals("Original",asset.get("name"));assertEquals("ct-01",asset.get("code"));assertEquals(deptId,asset.get("department_id"));
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc.update("UPDATE "+schema+".exam_room SET version=0 WHERE id=?",id));
        } finally {jdbc.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE");}
    }
    @Test void equipmentVersionUpgradePreservesExistingAsset() {
        var ds=DatabaseMigrations.environmentDataSource();var jdbc=new JdbcTemplate(ds);
        var schema="equipment_upgrade_"+UUID.randomUUID().toString().replace("-", "");
        try {
            Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema).locations("classpath:db/migration","classpath:db/outbox").target("9").cleanDisabled(true).load().migrate();
            var tenantId=UUID.randomUUID();var deptId=UUID.randomUUID();var id=UUID.randomUUID();
            jdbc.update("INSERT INTO "+schema+".tenant(id,tenant_key,name) VALUES (?,?,?)",tenantId,"old-equipment","Old Center");
            jdbc.update("INSERT INTO "+schema+".department(id,tenant_id,code,name) VALUES (?,?,?,?)",deptId,tenantId,"imaging","Imaging");
            jdbc.update("INSERT INTO "+schema+".equipment(id,tenant_id,department_id,code,name,type_code) VALUES (?,?,?,?,?,?)",id,tenantId,deptId,"ct-01","Original","ct");
            DatabaseMigrations.configure(ds,schema).migrate();
            var asset=jdbc.queryForMap("SELECT * FROM "+schema+".equipment WHERE id=?",id);
            assertEquals(1L,((Number)asset.get("version")).longValue());assertEquals("Original",asset.get("name"));assertEquals("ct",asset.get("type_code"));assertEquals("ct-01",asset.get("code"));assertEquals(deptId,asset.get("department_id"));
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc.update("UPDATE "+schema+".equipment SET version=0 WHERE id=?",id));
        } finally {jdbc.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE");}
    }
    @Test void versionMigrationPreservesExistingTenant() {
        var ds=DatabaseMigrations.environmentDataSource();
        var jdbc=new JdbcTemplate(ds);
        var schema="upgrade_"+UUID.randomUUID().toString().replace("-", "");
        try {
            Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration","classpath:db/outbox").target("3").cleanDisabled(true).load().migrate();
            var id=UUID.randomUUID();
            jdbc.update("INSERT INTO "+schema+".tenant(id,tenant_key,name) VALUES (?,?,?)",id,"existing-tenant","Existing Name");
            var upgrade=DatabaseMigrations.configure(ds,schema);
            assertEquals(upgrade.info().pending().length,upgrade.migrate().migrationsExecuted);
            assertEquals("Existing Name",jdbc.queryForObject("SELECT name FROM "+schema+".tenant WHERE id=?",String.class,id));
            assertEquals(1L,jdbc.queryForObject("SELECT version FROM "+schema+".tenant WHERE id=?",Long.class,id));
        } finally {jdbc.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE");}
    }
    @Test void realMigrationsRepeatRollbackAndTransactions() throws Exception {
        var ds = DatabaseMigrations.environmentDataSource();
        var jdbc = new JdbcTemplate(ds);
        var schema = "it_" + UUID.randomUUID().toString().replace("-", "");
        var dir = Files.createTempDirectory("medslot-bad-migration");
        try {
            var flyway = DatabaseMigrations.configure(ds, schema);
            int pendingMigrations = flyway.info().pending().length;
            assertEquals(pendingMigrations, flyway.migrate().migrationsExecuted);
            assertEquals(0, flyway.migrate().migrationsExecuted);
            assertTrue(flyway.validateWithResult().validationSuccessful);
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM pg_extension WHERE extname='btree_gist'", Integer.class));
            Files.writeString(dir.resolve("V999999__intentional_failure.sql"),
                "CREATE TABLE rollback_probe(id integer); SELECT 1/0;");
            var broken = Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration", "classpath:db/outbox", "filesystem:" + dir).cleanDisabled(true).load();
            assertThrows(Exception.class, broken::migrate);
            assertNull(jdbc.queryForObject("SELECT to_regclass(?)::text", String.class, schema + ".rollback_probe"));
            jdbc.execute("CREATE TABLE " + schema + ".tx_probe(id integer)");
            var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
            assertThrows(IllegalStateException.class, () -> tx.execute(status -> {
                jdbc.update("INSERT INTO " + schema + ".tx_probe VALUES (1)");
                throw new IllegalStateException("synthetic rollback");
            }));
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM " + schema + ".tx_probe", Integer.class));
        } finally {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            Files.deleteIfExists(dir.resolve("V999999__intentional_failure.sql"));
            Files.deleteIfExists(dir);
        }
    }
    @Test void departmentVersionUpgradePreservesExistingRows() {
        var ds=DatabaseMigrations.environmentDataSource();
        var jdbc=new JdbcTemplate(ds);
        var schema="department_upgrade_"+UUID.randomUUID().toString().replace("-", "");
        try {
            Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration","classpath:db/outbox").target("5").cleanDisabled(true).load().migrate();
            var tenantId=UUID.randomUUID();
            var departmentId=UUID.randomUUID();
            jdbc.update("INSERT INTO "+schema+".tenant(id,tenant_key,name) VALUES (?,?,?)",tenantId,"existing-center","Existing Center");
            jdbc.update("INSERT INTO "+schema+".department(id,tenant_id,code,name) VALUES (?,?,?,?)",departmentId,tenantId,"existing-dept","Existing Department");
            var upgrade=DatabaseMigrations.configure(ds,schema);
            assertEquals(upgrade.info().pending().length,upgrade.migrate().migrationsExecuted);
            assertEquals("Existing Department",jdbc.queryForObject("SELECT name FROM "+schema+".department WHERE id=?",String.class,departmentId));
            assertEquals(1L,jdbc.queryForObject("SELECT version FROM "+schema+".department WHERE id=?",Long.class,departmentId));
            assertEquals("existing-dept",jdbc.queryForObject("SELECT code FROM "+schema+".department WHERE id=?",String.class,departmentId));
        } finally {jdbc.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE");}
    }
    @Test void roomMigrationEnforcesDepartmentOwnership() {
        var ds=DatabaseMigrations.environmentDataSource();
        var jdbc=new JdbcTemplate(ds);
        var schema="room_upgrade_"+UUID.randomUUID().toString().replace("-", "");
        try {
            Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration","classpath:db/outbox").target("7").cleanDisabled(true).load().migrate();
            var tenantId=UUID.randomUUID();
            var departmentId=UUID.randomUUID();
            jdbc.update("INSERT INTO "+schema+".tenant(id,tenant_key,name) VALUES (?,?,?)",tenantId,"room-center","Room Center");
            jdbc.update("INSERT INTO "+schema+".department(id,tenant_id,code,name) VALUES (?,?,?,?)",departmentId,tenantId,"imaging","Imaging");
            var upgrade=DatabaseMigrations.configure(ds,schema);
            assertEquals(upgrade.info().pending().length,upgrade.migrate().migrationsExecuted);
            var roomId=UUID.randomUUID();
            jdbc.update("INSERT INTO "+schema+".exam_room(id,tenant_id,department_id,code,name) VALUES (?,?,?,?,?)",roomId,tenantId,departmentId,"ct-room","CT Room");
            assertEquals("CT Room",jdbc.queryForObject("SELECT name FROM "+schema+".exam_room WHERE id=?",String.class,roomId));
            assertEquals(departmentId,jdbc.queryForObject("SELECT department_id FROM "+schema+".exam_room WHERE id=?",UUID.class,roomId));
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc.update("INSERT INTO "+schema+".exam_room(id,tenant_id,department_id,code,name) VALUES (?,?,?,?,?)",UUID.randomUUID(),UUID.randomUUID(),departmentId,"orphan-room","Orphan"));
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc.update("INSERT INTO "+schema+".exam_room(id,tenant_id,department_id,code,name) VALUES (?,?,?,?,?)",UUID.randomUUID(),tenantId,departmentId,"ct-room","Duplicate"));
        } finally {jdbc.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE");}
    }
    @Test void v53ToV54BookingExecutionUpgradePreservesReadOnlyRowsAndEnforcesImmutableBindings() {
        var ds = DatabaseMigrations.environmentDataSource();
        var jdbc = new JdbcTemplate(ds);
        var schema = "agent_v54_upg_" + UUID.randomUUID().toString().replace("-", "");
        try {
            Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration", "classpath:db/outbox").target("53").cleanDisabled(true).load().migrate();
            UUID tenant = UUID.randomUUID(), principal = UUID.randomUUID(), patient = UUID.randomUUID(),
                order = UUID.randomUUID(), sess = UUID.randomUUID(), roRun = UUID.randomUUID();
            jdbc.update("INSERT INTO " + schema + ".tenant(id,tenant_key,name) VALUES (?,'v54-upg','V54 Upgrade')", tenant);
            jdbc.update("INSERT INTO " + schema + ".principal(id,tenant_id,username,password_hash) VALUES (?,?,'p1','unused')", principal, tenant);
            jdbc.update("INSERT INTO " + schema + ".patient(id,tenant_id,code,name) VALUES (?,?,'pat1','Pat 1')", patient, tenant);
            jdbc.update("INSERT INTO " + schema + ".exam_order(tenant_id,id,patient_id,created_by) VALUES (?,?,?,?)", tenant, order, patient, principal);
            jdbc.update("INSERT INTO " + schema + ".exam_order_revision(tenant_id,order_id,revision,created_by) VALUES (?,?,1,?)", tenant, order, principal);
            jdbc.update("INSERT INTO " + schema + ".agent_session(tenant_id,id,principal_id,patient_id) VALUES (?,?,?,?)", tenant, sess, principal, patient);
            jdbc.update("INSERT INTO " + schema + ".agent_run(tenant_id,id,session_id,principal_id,patient_id,order_id,order_revision,phase,budget) VALUES (?,?,?,?,?,?,1,'TRIAL_READY','{}'::jsonb)",
                tenant, roRun, sess, principal, patient, order);
            jdbc.update("INSERT INTO " + schema + ".agent_tool_execution(tenant_id,run_id,action_id,operation_key,tool_name,input_digest,ir_version,context_digest,status,fence) VALUES (?,?,?,?,?,?,?,?,?,1)",
                tenant, roRun, "ro-act-1", "a".repeat(64), "evaluate_read_only", "b".repeat(64), 1L, "c".repeat(64), "VERIFIED");

            // Upgrade V53 -> V54
            var upgrade = DatabaseMigrations.configure(ds, schema);
            assertEquals(upgrade.info().pending().length, upgrade.migrate().migrationsExecuted);

            // Existing V53 READ_ONLY row preserved with run_kind='READ_ONLY' and NULL booking_key
            assertEquals("READ_ONLY", jdbc.queryForObject("SELECT run_kind FROM " + schema + ".agent_run WHERE tenant_id=? AND id=?", String.class, tenant, roRun));
            assertNull(jdbc.queryForObject("SELECT booking_key FROM " + schema + ".agent_tool_execution WHERE tenant_id=? AND run_id=? AND action_id='ro-act-1'", UUID.class, tenant, roRun));

            // New BOOKING_EXECUTION run referencing source roRun
            UUID execRun = UUID.randomUUID();
            jdbc.update("""
                INSERT INTO %s.agent_run(tenant_id,id,session_id,principal_id,patient_id,order_id,order_revision,
                    phase,budget,run_kind,source_run_id,booking_stage,stage_version)
                VALUES (?,?,?,?,?,?,1,'WAITING_USER','{}'::jsonb,'BOOKING_EXECUTION',?,'WAIT_HOLD_AUTH',1)
                """.formatted(schema), tenant, execRun, sess, principal, patient, order, roRun);

            // Reject evaluate_read_only with non-null booking_key, and reject CREATE_HOLD with null booking_key
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("INSERT INTO " + schema + ".agent_tool_execution(tenant_id,run_id,action_id,operation_key,tool_name,input_digest,ir_version,context_digest,status,fence,booking_key) VALUES (?,?,?,?,?,?,?,?,?,1,?)",
                    tenant, execRun, "bad-ro", "d".repeat(64), "evaluate_read_only", "b".repeat(64), 1L, "c".repeat(64), "INTENT", UUID.randomUUID()));
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("INSERT INTO " + schema + ".agent_tool_execution(tenant_id,run_id,action_id,operation_key,tool_name,input_digest,ir_version,context_digest,status,fence,booking_key) VALUES (?,?,?,?,?,?,?,?,?,1,NULL)",
                    tenant, execRun, "bad-wr", "e".repeat(64), "CREATE_HOLD", "b".repeat(64), 1L, "c".repeat(64), "INTENT"));

            // Insert valid PREPARE_BOOKING tool + action and verify binding immutability trigger
            String opKey = "f".repeat(64);
            jdbc.update("INSERT INTO " + schema + ".agent_tool_execution(tenant_id,run_id,action_id,operation_key,tool_name,input_digest,ir_version,context_digest,status,fence) VALUES (?,?,?,?,?,?,?,?,?,1)",
                tenant, execRun, "prep-1", opKey, "PREPARE_BOOKING", "b".repeat(64), 1L, "c".repeat(64), "INTENT");
            jdbc.update("""
                INSERT INTO %s.agent_booking_action(
                    tenant_id,run_id,action_id,stage_version,source_run_id,principal_id,patient_id,order_id,order_revision,
                    action_type,command_id,request_digest,binding_digest,view_digest,expires_at,status,operation_key)
                VALUES (?,?,?,1,?,?,?,?,1,'PREPARE_BOOKING','cmd-1',?,?,?,clock_timestamp()+interval '5 minutes','AUTHORIZED',?)
                """.formatted(schema), tenant, execRun, "prep-1", roRun, principal, patient, order,
                "1".repeat(64), "2".repeat(64), "3".repeat(64), opKey);

            // Immutable binding update MUST be rejected
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("UPDATE " + schema + ".agent_booking_action SET binding_digest=? WHERE tenant_id=? AND run_id=? AND action_id='prep-1'",
                    "9".repeat(64), tenant, execRun));
            // Delete MUST be rejected
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("DELETE FROM " + schema + ".agent_booking_action WHERE tenant_id=? AND run_id=? AND action_id='prep-1'",
                    tenant, execRun));
            // Allowed status transition CONSUMED + consumed_at succeeds
            assertEquals(1, jdbc.update("UPDATE " + schema + ".agent_booking_action SET status='CONSUMED',consumed_at=clock_timestamp(),result_ref='grp-1' WHERE tenant_id=? AND run_id=? AND action_id='prep-1'",
                tenant, execRun));

            // V55 verification: auth_session.session_ref auto-populated, business_attempts bounded 0..3 & monotonic
            UUID sRef = UUID.randomUUID();
            jdbc.update("INSERT INTO " + schema + ".auth_session(token_hash,tenant_id,principal_id,expires_at) VALUES (?,?,?,clock_timestamp()+interval '1 hour')",
                "a".repeat(64), tenant, principal);
            UUID genRef = jdbc.queryForObject("SELECT session_ref FROM " + schema + ".auth_session WHERE token_hash=?",
                UUID.class, "a".repeat(64));
            assertNotNull(genRef);
            assertEquals(1, jdbc.update("UPDATE " + schema + ".agent_booking_action SET business_attempts=1 WHERE tenant_id=? AND run_id=? AND action_id='prep-1'",
                tenant, execRun));
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("UPDATE " + schema + ".agent_booking_action SET business_attempts=0 WHERE tenant_id=? AND run_id=? AND action_id='prep-1'",
                    tenant, execRun));
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("UPDATE " + schema + ".agent_booking_action SET auth_session_ref=? WHERE tenant_id=? AND run_id=? AND action_id='prep-1'",
                    sRef, tenant, execRun));

            // V57 verification: origin_auth_session_ref nullable for legacy rows, immutable once bound, logout/cleanup NOT blocked!
            assertNull(jdbc.queryForObject("SELECT origin_auth_session_ref FROM " + schema + ".agent_run WHERE tenant_id=? AND id=?",
                UUID.class, tenant, roRun));
            UUID v57Run = UUID.randomUUID();
            jdbc.update("""
                INSERT INTO %s.agent_run(tenant_id,id,session_id,principal_id,patient_id,order_id,order_revision,
                    phase,budget,run_kind,origin_auth_session_ref)
                VALUES (?,?,?,?,?,?,1,'RUNNING','{}'::jsonb,'READ_ONLY',?)
                """.formatted(schema), tenant, v57Run, sess, principal, patient, order, genRef);
            assertEquals(genRef, jdbc.queryForObject("SELECT origin_auth_session_ref FROM " + schema + ".agent_run WHERE tenant_id=? AND id=?",
                UUID.class, tenant, v57Run));
            // Immutable once bound
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("UPDATE " + schema + ".agent_run SET origin_auth_session_ref=? WHERE tenant_id=? AND id=?",
                    UUID.randomUUID(), tenant, v57Run));
            // Logout / auth_session deletion MUST NOT be blocked by agent_run.origin_auth_session_ref!
            assertEquals(1, jdbc.update("DELETE FROM " + schema + ".auth_session WHERE token_hash=?", "a".repeat(64)));

            // V58 verification: agent_execution_challenge XOR, single-OPEN unique index, immutability & agent_execution_command!
            UUID planId = UUID.randomUUID();
            UUID grpId = UUID.randomUUID();
            jdbc.update("""
                INSERT INTO %s.schedule_plan(tenant_id,id,owner_principal_id,patient_id,order_id,order_revision,
                    group_id,rank,plan_digest,format_version,canonical_plan,constraints,snapshot_digest,domain_id,
                    expires_at,state,purpose,agent_run_id)
                VALUES (?,?,?,?,?,?,?,1,?,3,'{}'::jsonb,'{}'::jsonb,?,?,clock_timestamp()+interval '5 min','VERIFIED','AGENT',?)
                """.formatted(schema), tenant, planId, principal, patient, order, 1L, grpId, "1".repeat(64), "2".repeat(64), "3".repeat(64), execRun);
            // Purpose='AGENT' without agent_run_id MUST fail CHECK constraint
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("""
                    INSERT INTO %s.schedule_plan(tenant_id,id,owner_principal_id,patient_id,order_id,order_revision,
                        group_id,rank,plan_digest,format_version,canonical_plan,constraints,snapshot_digest,domain_id,
                        expires_at,state,purpose,agent_run_id)
                    VALUES (?,?,?,?,?,?,?,2,?,3,'{}'::jsonb,'{}'::jsonb,?,?,clock_timestamp()+interval '5 min','VERIFIED','AGENT',NULL)
                    """.formatted(schema), tenant, UUID.randomUUID(), principal, patient, order, 1L, grpId, "1".repeat(64), "2".repeat(64), "3".repeat(64)));

            UUID ch1 = UUID.randomUUID();
            jdbc.update("""
                INSERT INTO %s.agent_execution_challenge(tenant_id,id,run_id,stage_version,action,option_kind,
                    plan_id,hold_id,change_id,object_version,view_digest,action_digest,binding_digest,display_view,expires_at,state)
                VALUES (?,?,?,1,'CREATE_HOLD','PLAN',?,NULL,NULL,1,?,?,?,'{}'::jsonb,clock_timestamp()+interval '2 min','OPEN')
                """.formatted(schema), tenant, ch1, execRun, planId, "4".repeat(64), "5".repeat(64), "6".repeat(64));
            // Second OPEN challenge on same run MUST fail unique index
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("""
                    INSERT INTO %s.agent_execution_challenge(tenant_id,id,run_id,stage_version,action,option_kind,
                        plan_id,hold_id,change_id,object_version,view_digest,action_digest,binding_digest,display_view,expires_at,state)
                    VALUES (?,?,?,1,'CREATE_HOLD','PLAN',?,NULL,NULL,1,?,?,?,'{}'::jsonb,clock_timestamp()+interval '2 min','OPEN')
                    """.formatted(schema), tenant, UUID.randomUUID(), execRun, planId, "4".repeat(64), "5".repeat(64), "6".repeat(64)));
            // Binding column mutation MUST fail trigger
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("UPDATE " + schema + ".agent_execution_challenge SET view_digest=? WHERE tenant_id=? AND id=?",
                    "9".repeat(64), tenant, ch1));
            // Transition OPEN -> ACCEPTED succeeds, then ACCEPTED -> REJECTED MUST fail trigger
            assertEquals(1, jdbc.update("UPDATE " + schema + ".agent_execution_challenge SET state='ACCEPTED' WHERE tenant_id=? AND id=?",
                tenant, ch1));
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("UPDATE " + schema + ".agent_execution_challenge SET state='REJECTED' WHERE tenant_id=? AND id=?",
                    tenant, ch1));

            // agent_execution_command PK & replay check
            UUID cmdKey = UUID.randomUUID();
            jdbc.update("""
                INSERT INTO %s.agent_execution_command(tenant_id,principal_id,idempotency_key,request_digest,
                    origin_auth_session_ref,command_kind,run_id,challenge_id,outcome_ref,http_status,response_stage)
                VALUES (?,?,?,?,?,'PREPARE_BOOKING',?,?,'ok',201,'WAIT_HOLD_AUTH')
                """.formatted(schema), tenant, principal, cmdKey, "7".repeat(64), genRef, execRun, ch1);
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("""
                    INSERT INTO %s.agent_execution_command(tenant_id,principal_id,idempotency_key,request_digest,
                        origin_auth_session_ref,command_kind,run_id,challenge_id,outcome_ref,http_status,response_stage)
                    VALUES (?,?,?,?,?,'PREPARE_BOOKING',?,?,'ok',201,'WAIT_HOLD_AUTH')
                    """.formatted(schema), tenant, principal, cmdKey, "8".repeat(64), genRef, execRun, ch1));
        } finally {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test void v58ToV59UpgradeAddsPatientBookingPreferenceAndEnforcesConstraints() {
        var ds = DatabaseMigrations.environmentDataSource();
        var jdbc = new JdbcTemplate(ds);
        var schema = "v58_to_v59_" + UUID.randomUUID().toString().replace("-", "");
        try {
            Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration", "classpath:db/outbox").target("58").cleanDisabled(true).load().migrate();
            UUID tenant = UUID.randomUUID(), principal = UUID.randomUUID(), patient = UUID.randomUUID();
            jdbc.update("INSERT INTO " + schema + ".tenant(id,tenant_key,name) VALUES (?,'v59-upg','V59 Upgrade')", tenant);
            jdbc.update("INSERT INTO " + schema + ".principal(id,tenant_id,username,password_hash) VALUES (?,?,'p59','unused')", principal, tenant);
            jdbc.update("INSERT INTO " + schema + ".patient(id,tenant_id,code,name) VALUES (?,?,'pat59','Pat 59')", patient, tenant);

            var upgrade = DatabaseMigrations.configure(ds, schema);
            assertEquals(1, upgrade.info().pending().length);
            assertEquals(1, upgrade.migrate().migrationsExecuted);

            // No default rows created or backfilled.
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM " + schema + ".patient_booking_preference", Integer.class));

            // ACTIVE without value/consented_at/consent_principal_id rejected.
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("INSERT INTO " + schema + ".patient_booking_preference(tenant_id,patient_id,value,state,version,consented_at,consent_principal_id) VALUES (?,?,NULL,'ACTIVE',1,clock_timestamp(),?)",
                    tenant, patient, principal));
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("INSERT INTO " + schema + ".patient_booking_preference(tenant_id,patient_id,value,state,version,consented_at,consent_principal_id) VALUES (?,?,'MORNING','ACTIVE',1,NULL,?)",
                    tenant, patient, principal));
            // Unknown enum rejected.
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("INSERT INTO " + schema + ".patient_booking_preference(tenant_id,patient_id,value,state,version,consented_at,consent_principal_id) VALUES (?,?,'NIGHT','ACTIVE',1,clock_timestamp(),?)",
                    tenant, patient, principal));
            // version <= 0 rejected.
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("INSERT INTO " + schema + ".patient_booking_preference(tenant_id,patient_id,value,state,version,consented_at,consent_principal_id) VALUES (?,?,'MORNING','ACTIVE',0,clock_timestamp(),?)",
                    tenant, patient, principal));

            // Valid ACTIVE row succeeds; duplicate PK rejected.
            assertEquals(1, jdbc.update("INSERT INTO " + schema + ".patient_booking_preference(tenant_id,patient_id,value,state,version,consented_at,consent_principal_id) VALUES (?,?,'MORNING','ACTIVE',1,clock_timestamp(),?)",
                tenant, patient, principal));
            // REVOKED / DELETED with lingering value or consent metadata rejected.
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("UPDATE " + schema + ".patient_booking_preference SET state='REVOKED' WHERE tenant_id=? AND patient_id=?",
                    tenant, patient));
            assertEquals(1, jdbc.update("UPDATE " + schema + ".patient_booking_preference SET state='REVOKED', value=NULL, consented_at=NULL, consent_principal_id=NULL, version=2 WHERE tenant_id=? AND patient_id=?",
                tenant, patient));
            assertEquals(1, jdbc.update("UPDATE " + schema + ".patient_booking_preference SET state='DELETED', value=NULL, consented_at=NULL, consent_principal_id=NULL, version=3 WHERE tenant_id=? AND patient_id=?",
                tenant, patient));

            // Existing patient row preserved intact; unknown patient FK rejected.
            assertEquals("Pat 59", jdbc.queryForObject("SELECT name FROM " + schema + ".patient WHERE tenant_id=? AND id=?", String.class, tenant, patient));
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                jdbc.update("INSERT INTO " + schema + ".patient_booking_preference(tenant_id,patient_id,value,state,version,consented_at,consent_principal_id) VALUES (?,?,'MORNING','ACTIVE',1,clock_timestamp(),?)",
                    tenant, UUID.randomUUID(), principal));
        } finally {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test void wrongPasswordDoesNotConnect() {
        var ds = DatabaseMigrations.environmentDataSource();
        ds.setPassword(UUID.randomUUID().toString());
        assertThrows(java.sql.SQLException.class, ds::getConnection);
    }
}




