package com.medslot.infrastructure.identity;

import com.medslot.infrastructure.database.DatabaseMigrations;

/**
 * Local maintenance command for expired/revoked auth sessions and stale login-throttle rows.
 * This is not a public HTTP endpoint; it is intended for scheduled host maintenance.
 *
 * Required environment: MEDSLOT_DB_URL, MEDSLOT_DB_USER, MEDSLOT_DB_PASSWORD.
 * Optional: MEDSLOT_DB_SCHEMA (default medslot), MEDSLOT_SESSION_RETENTION_DAYS (default 7).
 */
public final class CleanupAuthSessions {
    private CleanupAuthSessions() {}

    public static void main(String[] args) {
        try {
            String schema = envOrDefault("MEDSLOT_DB_SCHEMA", "medslot");
            if (!schema.matches("[a-z][a-z0-9_]{0,62}")) throw new IllegalArgumentException("Invalid schema");
            int retentionDays = Integer.parseInt(envOrDefault("MEDSLOT_SESSION_RETENTION_DAYS", "7"));
            var ds = DatabaseMigrations.environmentDataSource();
            DatabaseMigrations.configure(ds, schema).migrate();
            ds.setCurrentSchema(schema + ",public");
            var result = new IdentityService(ds).cleanupAuthState(retentionDays);
            System.out.println("Auth cleanup complete: sessions=" + result.sessions() + " throttleRows=" + result.throttleRows());
        } catch (Exception failure) {
            System.err.println("Auth cleanup failed; check local configuration and database. No partial cleanup is intended.");
            System.exit(1);
        }
    }

    private static String envOrDefault(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
