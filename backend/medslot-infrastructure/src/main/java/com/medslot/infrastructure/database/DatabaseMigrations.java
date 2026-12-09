package com.medslot.infrastructure.database;

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.postgresql.ds.PGSimpleDataSource;

public final class DatabaseMigrations {
    private DatabaseMigrations() {}
    public static PGSimpleDataSource environmentDataSource() {
        var ds = new PGSimpleDataSource();
        ds.setURL(required("MEDSLOT_DB_URL"));
        ds.setUser(required("MEDSLOT_DB_USER"));
        ds.setPassword(required("MEDSLOT_DB_PASSWORD"));
        ds.setConnectTimeout(5);
        return ds;
    }
    private static String required(String key) {
        var value = System.getenv(key);
        if (value == null || value.isBlank()) throw new IllegalStateException("Missing " + key);
        return value;
    }
    public static Flyway configure(DataSource ds, String schema) {
        return Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema)
            .locations("classpath:db/migration", "classpath:db/outbox").cleanDisabled(true).load();
    }
    public static void main(String[] args) {
        try {
            var result = configure(environmentDataSource(), "medslot").migrate();
            System.out.println("Migrations executed: " + result.migrationsExecuted);
        } catch (Exception failure) {
            // Avoid printing connection strings or driver errors containing sensitive input.
            System.err.println("Database migration failed; verify local configuration and migration history.");
            System.exit(1);
        }
    }
}

