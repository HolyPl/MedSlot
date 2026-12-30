package com.medslot.infrastructure.agent;

import com.medslot.domain.agent.TimeOfDayPreferenceRanker.TimeOfDayPreference;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * D-M08-07 r1 §3.1: Minimal persistence and explicit-consent CRUD for the single non-clinical
 * patient booking preference ({@code TIME_OF_DAY = MORNING | AFTERNOON}).
 *
 * <p>All writes reuse {@link IdentityService#withPatientHoldTransaction} so identity, role,
 * active tenant/principal, and active login session are re-verified inside the write transaction.
 * Conditional writes use {@code INSERT ... ON CONFLICT DO NOTHING RETURNING} for v0 creation and
 * {@code UPDATE ... WHERE version = ? RETURNING} for mutations — never blind UPSERT.
 * Preference values are NEVER logged.
 */
public final class PatientTimePreferenceService {

    public static final String USAGE_NOTICE =
        "按机构当地服务开始时刻：上午为[00:00,12:00)，下午为[12:00,18:00)，18:00及以后均不匹配。"
            + "本偏好仅作为已验真试算候选的展示排序建议，不限制可约时段、不会从对话自动学习、也不代表同意预占或预约。"
            + "撤销或删除将立即停用并清除当前值（保留最小版本墓碑以防旧请求复活），不承诺清除历史备份；重新启用须再次明确同意。";

    private final IdentityService identity;

    public PatientTimePreferenceService(IdentityService identity) {
        this.identity = Objects.requireNonNull(identity, "identity");
    }

    public static final class PreferenceException extends RuntimeException {
        private final int status;
        private final String code;

        public PreferenceException(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        public int status() { return status; }
        public String code() { return code; }
    }

    public enum PreferenceState {
        UNSET,
        ACTIVE,
        REVOKED,
        DELETED
    }

    public record PreferenceView(
        PreferenceState state,
        String value,
        String version,
        Instant updatedAt,
        String usageNotice
    ) {}

    public record PreferenceSnapshot(
        PreferenceState state,
        TimeOfDayPreference value,
        long version
    ) {}

    public PreferenceView getPreference(Actor actor, UUID tenantId) {
        requireActorAndTenant(actor, tenantId);
        try {
            return identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
                UUID patientId = ctx.identity().patientId();
                var rows = ctx.jdbc().queryForList("""
                    SELECT state, value, version, updated_at
                    FROM patient_booking_preference
                    WHERE tenant_id = ? AND patient_id = ?
                    """, tenantId, patientId);
                if (rows.isEmpty()) {
                    return new PreferenceView(PreferenceState.UNSET, null, "0", null, USAGE_NOTICE);
                }
                var r = rows.getFirst();
                PreferenceState state = PreferenceState.valueOf((String) r.get("state"));
                String val = r.get("value") == null ? null : r.get("value").toString();
                long ver = ((Number) r.get("version")).longValue();
                Instant updatedAt = toInstant(r.get("updated_at"));
                return new PreferenceView(state, val, Long.toString(ver), updatedAt, USAGE_NOTICE);
            });
        } catch (IdentityService.Denied ex) {
            throw new PreferenceException(403, "PATIENT_ROLE_OR_SESSION_INVALID", "Active PATIENT session required");
        }
    }

    public PreferenceView putPreference(
        Actor actor, UUID tenantId, String expectedVersionRaw, String valueRaw, Boolean consent
    ) {
        requireActorAndTenant(actor, tenantId);
        if (consent == null || !consent) {
            throw new PreferenceException(400, "EXPLICIT_CONSENT_REQUIRED", "Explicit consent=true is required");
        }
        long expectedVersion = parseExpectedVersion(expectedVersionRaw);
        TimeOfDayPreference prefValue = parsePreferenceValue(valueRaw);

        try {
            return identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
                UUID patientId = ctx.identity().patientId();
                UUID principalId = ctx.identity().principalId();
                List<java.util.Map<String, Object>> updated;
                if (expectedVersion == 0L) {
                    updated = ctx.jdbc().queryForList("""
                        INSERT INTO patient_booking_preference(
                            tenant_id, patient_id, value, state, version, updated_at, consented_at, consent_principal_id
                        )
                        VALUES (?, ?, ?, 'ACTIVE', 1, clock_timestamp(), clock_timestamp(), ?)
                        ON CONFLICT (tenant_id, patient_id) DO NOTHING
                        RETURNING version, updated_at
                        """, tenantId, patientId, prefValue.name(), principalId);
                } else {
                    updated = ctx.jdbc().queryForList("""
                        UPDATE patient_booking_preference
                        SET value = ?,
                            state = 'ACTIVE',
                            version = version + 1,
                            updated_at = clock_timestamp(),
                            consented_at = clock_timestamp(),
                            consent_principal_id = ?
                        WHERE tenant_id = ? AND patient_id = ? AND version = ?
                        RETURNING version, updated_at
                        """, prefValue.name(), principalId, tenantId, patientId, expectedVersion);
                }
                if (updated.isEmpty()) {
                    throw new PreferenceException(409, "VERSION_CONFLICT",
                        "Preference version conflict; refresh via GET before retrying");
                }
                var row = updated.getFirst();
                long newVer = ((Number) row.get("version")).longValue();
                Instant updatedAt = toInstant(row.get("updated_at"));
                return new PreferenceView(PreferenceState.ACTIVE, prefValue.name(),
                    Long.toString(newVer), updatedAt, USAGE_NOTICE);
            });
        } catch (IdentityService.Denied ex) {
            throw new PreferenceException(403, "PATIENT_ROLE_OR_SESSION_INVALID", "Active PATIENT session required");
        }
    }

    public PreferenceView deletePreference(Actor actor, UUID tenantId, String ifMatchHeader, String modeRaw) {
        requireActorAndTenant(actor, tenantId);
        if (ifMatchHeader == null || ifMatchHeader.isBlank()) {
            throw new PreferenceException(428, "PRECONDITION_REQUIRED", "Strong If-Match ETag header is required");
        }
        long expectedVersion = parseStrongIfMatch(ifMatchHeader);
        PreferenceState targetState = parseDeleteMode(modeRaw);

        try {
            return identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
                UUID patientId = ctx.identity().patientId();
                var updated = ctx.jdbc().queryForList("""
                    UPDATE patient_booking_preference
                    SET value = NULL,
                        state = ?,
                        version = version + 1,
                        updated_at = clock_timestamp(),
                        consented_at = NULL,
                        consent_principal_id = NULL
                    WHERE tenant_id = ? AND patient_id = ? AND version = ?
                    RETURNING version, updated_at
                    """, targetState.name(), tenantId, patientId, expectedVersion);
                if (updated.isEmpty()) {
                    throw new PreferenceException(412, "PRECONDITION_FAILED",
                        "If-Match version does not match current preference state");
                }
                var row = updated.getFirst();
                long newVer = ((Number) row.get("version")).longValue();
                Instant updatedAt = toInstant(row.get("updated_at"));
                return new PreferenceView(targetState, null, Long.toString(newVer), updatedAt, USAGE_NOTICE);
            });
        } catch (IdentityService.Denied ex) {
            throw new PreferenceException(403, "PATIENT_ROLE_OR_SESSION_INVALID", "Active PATIENT session required");
        }
    }

    /**
     * Reads the patient's current preference on the caller's existing REPEATABLE READ, READ ONLY
     * JDBC connection. Fails closed on any SQL error (never returns cached/stale values).
     */
    public PreferenceSnapshot readPreferenceInTx(Connection conn, UUID tenantId, UUID patientId) {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(tenantId, "tenantId");
        Objects.requireNonNull(patientId, "patientId");
        String sql = """
            SELECT state, value, version
            FROM patient_booking_preference
            WHERE tenant_id = ? AND patient_id = ?
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, tenantId);
            ps.setObject(2, patientId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return new PreferenceSnapshot(PreferenceState.UNSET, null, 0L);
                }
                PreferenceState state = PreferenceState.valueOf(rs.getString("state"));
                String valStr = rs.getString("value");
                long version = rs.getLong("version");
                TimeOfDayPreference val = (state == PreferenceState.ACTIVE && valStr != null)
                    ? TimeOfDayPreference.valueOf(valStr)
                    : null;
                return new PreferenceSnapshot(state, val, version);
            }
        } catch (SQLException ex) {
            throw new PreferenceException(500, "PREFERENCE_READ_FAILED", "Failed to read preference from authoritative DB");
        }
    }

    private static void requireActorAndTenant(Actor actor, UUID tenantId) {
        if (actor == null || tenantId == null) {
            throw new PreferenceException(401, "UNAUTHENTICATED", "Patient actor required");
        }
        if (!actor.tenantId().equals(tenantId)) {
            throw new PreferenceException(403, "CROSS_TENANT_DENIED", "Cross-tenant access denied");
        }
    }

    private static long parseExpectedVersion(String raw) {
        if (raw == null || !raw.matches("^(0|[1-9][0-9]{0,18})$")) {
            throw new PreferenceException(400, "INVALID_EXPECTED_VERSION",
                "expectedVersion must be a non-negative decimal integer string");
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ex) {
            throw new PreferenceException(400, "INVALID_EXPECTED_VERSION", "expectedVersion overflows int64");
        }
    }

    private static TimeOfDayPreference parsePreferenceValue(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new PreferenceException(400, "INVALID_PREFERENCE_VALUE", "value must be MORNING or AFTERNOON");
        }
        return switch (raw.trim()) {
            case "MORNING" -> TimeOfDayPreference.MORNING;
            case "AFTERNOON" -> TimeOfDayPreference.AFTERNOON;
            default -> throw new PreferenceException(400, "INVALID_PREFERENCE_VALUE",
                "value must be MORNING or AFTERNOON");
        };
    }

    private static long parseStrongIfMatch(String header) {
        String trimmed = header.trim();
        if (trimmed.startsWith("W/") || "*".equals(trimmed)) {
            throw new PreferenceException(400, "INVALID_IF_MATCH", "Weak ETag or wildcard If-Match is not allowed");
        }
        if (!trimmed.matches("^\"(0|[1-9][0-9]{0,18})\"$")) {
            throw new PreferenceException(400, "INVALID_IF_MATCH", "If-Match must be a quoted strong decimal ETag");
        }
        try {
            return Long.parseLong(trimmed.substring(1, trimmed.length() - 1));
        } catch (NumberFormatException ex) {
            throw new PreferenceException(400, "INVALID_IF_MATCH", "If-Match version overflows int64");
        }
    }

    private static PreferenceState parseDeleteMode(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new PreferenceException(400, "INVALID_MODE", "Query parameter mode=REVOKE or mode=DELETE is required");
        }
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "REVOKE" -> PreferenceState.REVOKED;
            case "DELETE" -> PreferenceState.DELETED;
            default -> throw new PreferenceException(400, "INVALID_MODE", "mode must be REVOKE or DELETE");
        };
    }

    private static Instant toInstant(Object o) {
        if (o == null) return null;
        if (o instanceof Timestamp ts) return ts.toInstant();
        if (o instanceof Instant i) return i;
        return Instant.parse(o.toString());
    }
}
