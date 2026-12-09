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
    @Test void wrongPasswordDoesNotConnect() {
        var ds = DatabaseMigrations.environmentDataSource();
        ds.setPassword(UUID.randomUUID().toString());
        assertThrows(java.sql.SQLException.class, ds::getConnection);
    }
}




