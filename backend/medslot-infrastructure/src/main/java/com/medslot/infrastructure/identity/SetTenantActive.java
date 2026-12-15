package com.medslot.infrastructure.identity;

import com.medslot.infrastructure.database.DatabaseMigrations;

/**
 * Break-glass local tenant lifecycle command. It intentionally has no HTTP counterpart:
 * suspending an institution must not be reachable from a tenant administrator's browser session.
 *
 * Required environment:
 * MEDSLOT_DB_URL, MEDSLOT_DB_USER, MEDSLOT_DB_PASSWORD,
 * MEDSLOT_TENANT_KEY, MEDSLOT_TENANT_ACTIVE (true/false), MEDSLOT_TENANT_EXPECTED_VERSION.
 * Optional: MEDSLOT_DB_SCHEMA (default medslot).
 */
public final class SetTenantActive {
    private SetTenantActive() {}

    public static void main(String[] args) {
        try {
            String schema = envOrDefault("MEDSLOT_DB_SCHEMA", "medslot");
            if (!schema.matches("[a-z][a-z0-9_]{0,62}")) throw new IllegalArgumentException("Invalid schema");
            String key = required("MEDSLOT_TENANT_KEY");
            boolean active = parseActive(required("MEDSLOT_TENANT_ACTIVE"));
            long expectedVersion = Long.parseLong(required("MEDSLOT_TENANT_EXPECTED_VERSION"));
            var ds = DatabaseMigrations.environmentDataSource();
            DatabaseMigrations.configure(ds, schema).migrate();
            ds.setCurrentSchema(schema + ",public");
            var result = new IdentityService(ds).setTenantActive(key, active, expectedVersion);
            System.out.println("Tenant status updated: active=" + result.active() + " version=" + result.version());
        } catch (Exception failure) {
            // Never print database URLs, credentials or the local password file.
            System.err.println("Tenant status update failed; check local inputs, expected version and database. No partial change is intended.");
            System.exit(1);
        }
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("Missing " + name);
        return value;
    }

    private static String envOrDefault(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static boolean parseActive(String value) {
        if ("true".equalsIgnoreCase(value)) return true;
        if ("false".equalsIgnoreCase(value)) return false;
        throw new IllegalArgumentException("MEDSLOT_TENANT_ACTIVE must be true or false");
    }
}
