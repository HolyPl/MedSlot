package com.medslot.infrastructure.outbox;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.flywaydb.core.Flyway;
import com.medslot.infrastructure.database.DatabaseMigrations;
import static org.junit.jupiter.api.Assertions.*;

class TransactionalOutboxIT {
    @Test void atomicCommitRollbackIdentityAndTenantBoundary() {
        var ds = DatabaseMigrations.environmentDataSource();
        var schema = "it_" + UUID.randomUUID().toString().replace("-", "");
        var admin = new JdbcTemplate(ds);
        try {
            var migration = Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration", "classpath:db/outbox").cleanDisabled(true).load();
            int pendingMigrations = migration.info().pending().length;
            assertEquals(pendingMigrations, migration.migrate().migrationsExecuted);
            assertEquals(0, migration.migrate().migrationsExecuted);
            ds.setCurrentSchema(schema);
            var jdbc = new JdbcTemplate(ds);
            jdbc.execute("CREATE TABLE business_fixture(id text PRIMARY KEY)");
            var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
            var outbox = new TransactionalOutbox(ds);
            assertThrows(IllegalStateException.class, () -> outbox.append("t1", "outside", json("t1", "outside")));
            tx.executeWithoutResult(s -> {
                jdbc.update("INSERT INTO business_fixture VALUES ('committed')");
                outbox.append("t1", "e1", json("t1", "e1"));
                // Separate connection cannot see either uncommitted row.
                assertEquals(0, count(ds, "business_fixture"));
                assertEquals(0, count(ds, "outbox_event"));
            });
            assertEquals(1, count(ds, "business_fixture"));
            assertEquals(1, count(ds, "outbox_event"));
            assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(s -> {
                jdbc.update("INSERT INTO business_fixture VALUES ('rolledback')");
                outbox.append("t1", "e2", json("t1", "e2"));
                throw new IllegalStateException("synthetic failure before commit");
            }));
            for (String invalid : new String[]{json("t2", "e3"), "{}", "not-json", json("t1", "wrong-id")}) {
                assertThrows(RuntimeException.class, () -> tx.executeWithoutResult(s -> {
                    jdbc.update("INSERT INTO business_fixture VALUES ('invalid')");
                    outbox.append("t1", "e3", invalid);
                }));
            }
            // A caught append failure still marks the joined transaction rollback-only.
            assertThrows(RuntimeException.class, () -> tx.executeWithoutResult(s -> {
                jdbc.update("INSERT INTO business_fixture VALUES ('duplicate')");
                try { outbox.append("t1", "e1", json("t1", "e1")); }
                catch (RuntimeException expected) { /* simulate a careless caller */ }
            }));
            var other = DatabaseMigrations.environmentDataSource();
            assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(s ->
                new TransactionalOutbox(other).append("t1", "e4", json("t1", "e4"))));
            assertEquals(1, count(ds, "business_fixture"));
            assertEquals(1, count(ds, "outbox_event"));
            assertEquals("PENDING", jdbc.queryForObject("SELECT delivery_state FROM outbox_event", String.class));
        } finally {
            admin.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }
    private static int count(javax.sql.DataSource ds, String table) {
        // Independent physical JDBC connection; deliberately bypass Spring's bound connection.
        try (var c = ds.getConnection(); var s = c.createStatement(); var r = s.executeQuery("SELECT count(*) FROM " + table)) {
            r.next(); return r.getInt(1);
        } catch (java.sql.SQLException e) { throw new IllegalStateException("Fixture query failed", e); }
    }
    private static String json(String tenant, String event) {
        return "{\"eventId\":\"" + event + "\",\"tenantId\":\"" + tenant + "\"}";
    }
}
