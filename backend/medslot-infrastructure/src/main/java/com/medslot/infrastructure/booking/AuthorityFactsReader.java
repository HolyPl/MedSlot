package com.medslot.infrastructure.booking;

import com.medslot.infrastructure.availability.AvailabilityFacts.*;
import com.medslot.infrastructure.availability.AvailabilitySnapshot.*;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.ResourceConfiguration.QuotaResourceKind;
import java.sql.PreparedStatement;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * Reads ALL 5 authoritative persisted fact sources inside the SAME REPEATABLE READ + READ ONLY snapshot
 * connection as AvailabilitySnapshotReader (r4 §9.1 & §9.6):
 * - ALLOCATIONS (resource_allocation active=true)
 * - PATIENT_BLOCKS (hold_item active=true UNION exam_task patient_actual_span)
 * - ACTUAL_USAGE (actual_usage started_at < readEnd AND (protected_until IS NULL OR protected_until > readStart))
 * - STOCK_BALANCE (stock_balance JOIN consumable_resource, checked for complete key coverage)
 * - QUOTA_BALANCE (quota_balance JOIN resource_quota_bucket, checked for complete key coverage)
 * Plus occupancy_day_version and usage_subject_version.
 * Never opens a second connection, never accepts injectable fake/empty test usage, and never marks incomplete
 * coverage as READY.
 */
public final class AuthorityFactsReader {
    private AuthorityFactsReader() {}

    public static AuthorityFacts readInSameSnapshot(IdentityService.ReadOnlySnapshotContext ctx,
                                                    Snapshot configSnapshot,
                                                    Instant windowStart,
                                                    Instant windowEnd) {
        return readInSameSnapshot(ctx, configSnapshot, windowStart, windowEnd, false);
    }

    public static AuthorityFacts readInSameSnapshot(IdentityService.ReadOnlySnapshotContext ctx,
                                                    Snapshot configSnapshot,
                                                    Instant windowStart,
                                                    Instant windowEnd,
                                                    boolean skipUnitAllocationsQuery) {
        return readInSameSnapshot(ctx, configSnapshot, windowStart, windowEnd, skipUnitAllocationsQuery, null, Set.of());
    }

    /**
     * Exact reschedule snapshot reader (D-M04-02 §4):
     * Excludes ONLY active plan allocations (resource_allocation & hold_item) matching (tenantId, excludeHoldId, item_id IN excludeItemIds)
     * BEFORE aggregation, and adds back ONLY dual-null (unreleased & unconsumed) target reservations to freeForSolve_b.
     * NEVER excludes actual_usage, exam_task.patient_actual_span, fixed tasks F, or any other hold/appointment.
     */
    public static AuthorityFacts readInSameSnapshotExcludingTargetTasks(
        IdentityService.ReadOnlySnapshotContext ctx,
        Snapshot configSnapshot,
        Instant windowStart,
        Instant windowEnd,
        UUID excludeHoldId,
        Set<UUID> excludeItemIds
    ) {
        return readInSameSnapshot(ctx, configSnapshot, windowStart, windowEnd, false, excludeHoldId,
            excludeItemIds == null ? Set.of() : excludeItemIds, null);
    }

    /**
     * Exact reschedule / CHANGE-waitlist snapshot reader (D-M05-02 §6.3):
     * Excludes ONLY target ordinary plan rows AND optionally the caller's own revocable CHANGE delta offer
     * (never excludes other offers, fixed tasks, or actual_usage).
     */
    public static AuthorityFacts readInSameSnapshotExcludingTargetTasksAndDelta(
        IdentityService.ReadOnlySnapshotContext ctx,
        Snapshot configSnapshot,
        Instant windowStart,
        Instant windowEnd,
        UUID excludeHoldId,
        Set<UUID> excludeItemIds,
        UUID excludeDeltaOfferId
    ) {
        return readInSameSnapshot(ctx, configSnapshot, windowStart, windowEnd, false, excludeHoldId,
            excludeItemIds == null ? Set.of() : excludeItemIds, excludeDeltaOfferId);
    }

    private static AuthorityFacts readInSameSnapshot(IdentityService.ReadOnlySnapshotContext ctx,
                                                     Snapshot configSnapshot,
                                                     Instant windowStart,
                                                     Instant windowEnd,
                                                     boolean skipUnitAllocationsQuery,
                                                     UUID excludeHoldId,
                                                     Set<UUID> excludeItemIds) {
        return readInSameSnapshot(ctx, configSnapshot, windowStart, windowEnd, skipUnitAllocationsQuery,
            excludeHoldId, excludeItemIds, null);
    }

    private static AuthorityFacts readInSameSnapshot(IdentityService.ReadOnlySnapshotContext ctx,
                                                     Snapshot configSnapshot,
                                                     Instant windowStart,
                                                     Instant windowEnd,
                                                     boolean skipUnitAllocationsQuery,
                                                     UUID excludeHoldId,
                                                     Set<UUID> excludeItemIds,
                                                     UUID excludeDeltaOfferId) {
        Objects.requireNonNull(ctx);
        Objects.requireNonNull(configSnapshot);
        var jdbc = ctx.jdbc();
        UUID tenantId = configSnapshot.tenantId();
        UUID patientId = configSnapshot.patientId();
        Instant readStart = configSnapshot.readStart();
        Instant readEnd = configSnapshot.readEnd();
        boolean hasExcl = excludeHoldId != null && excludeItemIds != null && !excludeItemIds.isEmpty();

        var unitIds = new LinkedHashSet<UUID>();
        for (var list : configSnapshot.capacityUnits().values()) {
            for (var u : list) unitIds.add(u.id());
        }
        var consumableIds = new LinkedHashSet<>(configSnapshot.consumables().keySet());
        var bucketIds = new LinkedHashSet<UUID>();
        for (var qb : configSnapshot.quotaBuckets().values()) bucketIds.add(qb.id());

        // 1. Active unit plan allocations + active waitlist CHANGE delta guards (never double-counting ordinary rows!).
        List<UnitBusy> unitBusy;
        if (skipUnitAllocationsQuery || unitIds.isEmpty()) {
            unitBusy = List.of();
        } else {
            var ub = new ArrayList<UnitBusy>(query(jdbc, """
                SELECT tenant_id, unit_id, hold_id, item_id, lower(span), upper(span), active
                FROM resource_allocation
                WHERE tenant_id = ? AND unit_id = ANY(?) AND active
                  AND lower(span) < ? AND upper(span) > ?
                ORDER BY unit_id, lower(span), upper(span)
                """, (rs, n) -> {
                    UUID hId = rs.getObject(3, UUID.class);
                    UUID iId = rs.getObject(4, UUID.class);
                    if (hasExcl && excludeHoldId.equals(hId) && excludeItemIds.contains(iId)) return null;
                    return new UnitBusy(
                        rs.getObject(1, UUID.class),
                        rs.getObject(2, UUID.class),
                        hId,
                        rs.getObject(5, OffsetDateTime.class).toInstant(),
                        rs.getObject(6, OffsetDateTime.class).toInstant(),
                        rs.getBoolean(7));
                },
                tenantId, unitIds, readEnd, readStart).stream().filter(Objects::nonNull).toList());
            ub.addAll(query(jdbc, """
                SELECT tenant_id, subject_id, offer_id, lower(span), upper(span)
                FROM booking_span_guard
                WHERE tenant_id = ? AND source_kind = 'WAITLIST_DELTA' AND subject_kind = 'UNIT'
                  AND subject_id = ANY(?) AND lower(span) < ? AND upper(span) > ?
                ORDER BY subject_id, lower(span), upper(span)
                """, (rs, n) -> {
                    UUID oid = rs.getObject(3, UUID.class);
                    if (excludeDeltaOfferId != null && excludeDeltaOfferId.equals(oid)) return null;
                    return new UnitBusy(
                        rs.getObject(1, UUID.class),
                        rs.getObject(2, UUID.class),
                        oid,
                        rs.getObject(4, OffsetDateTime.class).toInstant(),
                        rs.getObject(5, OffsetDateTime.class).toInstant(),
                        true);
                },
                tenantId, unitIds, readEnd, readStart).stream().filter(Objects::nonNull).toList());
            unitBusy = List.copyOf(ub);
        }

        // 2. Active patient plan blocks (hold_item + waitlist CHANGE delta guards) + ALL patient actual usage blocks.
        List<PatientBusy> planPatientBusy = new ArrayList<>(query(jdbc, """
            SELECT tenant_id, patient_id, hold_id, item_id, lower(patient_span), upper(patient_span), active
            FROM hold_item
            WHERE tenant_id = ? AND patient_id = ? AND active
              AND lower(patient_span) < ? AND upper(patient_span) > ?
            ORDER BY lower(patient_span), upper(patient_span)
            """, (rs, n) -> {
                UUID hId = rs.getObject(3, UUID.class);
                UUID iId = rs.getObject(4, UUID.class);
                if (hasExcl && excludeHoldId.equals(hId) && excludeItemIds.contains(iId)) return null;
                return new PatientBusy(
                    rs.getObject(1, UUID.class),
                    rs.getObject(2, UUID.class),
                    iId,
                    rs.getObject(5, OffsetDateTime.class).toInstant(),
                    rs.getObject(6, OffsetDateTime.class).toInstant(),
                    rs.getBoolean(7));
            },
            tenantId, patientId, windowEnd, windowStart).stream().filter(Objects::nonNull).toList());
        planPatientBusy.addAll(query(jdbc, """
            SELECT tenant_id, subject_id, offer_id, lower(span), upper(span)
            FROM booking_span_guard
            WHERE tenant_id = ? AND source_kind = 'WAITLIST_DELTA' AND subject_kind = 'PATIENT'
              AND subject_id = ? AND lower(span) < ? AND upper(span) > ?
            ORDER BY lower(span), upper(span)
            """, (rs, n) -> {
                UUID oid = rs.getObject(3, UUID.class);
                if (excludeDeltaOfferId != null && excludeDeltaOfferId.equals(oid)) return null;
                return new PatientBusy(
                    rs.getObject(1, UUID.class),
                    rs.getObject(2, UUID.class),
                    oid,
                    rs.getObject(4, OffsetDateTime.class).toInstant(),
                    rs.getObject(5, OffsetDateTime.class).toInstant(),
                    true);
            },
            tenantId, patientId, windowEnd, windowStart).stream().filter(Objects::nonNull).toList());

        List<PatientBusy> actualPatientBusy = query(jdbc, """
            SELECT tenant_id, patient_id, item_id, started_at, COALESCE(patient_protected_until, ?::timestamptz)
            FROM exam_task
            WHERE tenant_id = ? AND patient_id = ? AND started_at IS NOT NULL
              AND started_at < ? AND (patient_protected_until IS NULL OR patient_protected_until > ?)
            ORDER BY started_at
            """, (rs, n) -> {
                Instant s = rs.getObject(4, OffsetDateTime.class).toInstant();
                Instant e = rs.getObject(5, OffsetDateTime.class).toInstant();
                return new PatientBusy(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                    rs.getObject(3, UUID.class), s, e.isAfter(s) ? e : s.plusNanos(1000), true);
            }, windowEnd, tenantId, patientId, windowEnd, windowStart);

        var patientBusy = new ArrayList<PatientBusy>(planPatientBusy.size() + actualPatientBusy.size());
        patientBusy.addAll(planPatientBusy);
        patientBusy.addAll(actualPatientBusy);

        // 3. Real persisted actual_usage (open or closed with cleanup protection overlapping [readStart, readEnd)).
        List<ActualUsage> actualUsage = unitIds.isEmpty() ? List.of() : query(jdbc, """
            SELECT tenant_id, unit_id, started_at, protected_until
            FROM actual_usage
            WHERE tenant_id = ? AND unit_id = ANY(?)
              AND started_at < ? AND (protected_until IS NULL OR protected_until > ?)
            ORDER BY unit_id, started_at
            """, (rs, n) -> {
                var prot = rs.getObject(4, OffsetDateTime.class);
                return new ActualUsage(
                    rs.getObject(1, UUID.class),
                    rs.getObject(2, UUID.class),
                    rs.getObject(3, OffsetDateTime.class).toInstant(),
                    prot == null ? null : prot.toInstant());
            }, tenantId, unitIds, readEnd, readStart);

        // If rescheduling target items M, load ONLY dual-null (unreleased & unconsumed) reservations o_b for M
        // so freeForSolve_b = C_b - H_b - U_b + o_b (D-M04-02 §4; never touches reserved_capacity or consumed).
        var ownTargetStock = new HashMap<UUID, Long>();
        var ownTargetQuota = new HashMap<UUID, Long>();
        if (hasExcl) {
            jdbc.query("""
                SELECT item_id, consumable_id, quantity FROM stock_reservation
                WHERE tenant_id = ? AND hold_id = ? AND released_at IS NULL AND consumed_at IS NULL
                """, (rs, n) -> {
                    if (excludeItemIds.contains(rs.getObject(1, UUID.class))) {
                        ownTargetStock.merge(rs.getObject(2, UUID.class), rs.getLong(3), Math::addExact);
                    }
                    return null;
                }, tenantId, excludeHoldId);
            jdbc.query("""
                SELECT item_id, bucket_id, quantity FROM quota_reservation
                WHERE tenant_id = ? AND hold_id = ? AND released_at IS NULL AND consumed_at IS NULL
                """, (rs, n) -> {
                    if (excludeItemIds.contains(rs.getObject(1, UUID.class))) {
                        ownTargetQuota.merge(rs.getObject(2, UUID.class), rs.getLong(3), Math::addExact);
                    }
                    return null;
                }, tenantId, excludeHoldId);
        }
        if (excludeDeltaOfferId != null) {
            jdbc.query("""
                SELECT consumable_id, quantity FROM waitlist_delta_stock_reservation
                WHERE tenant_id = ? AND offer_id = ? AND released_at IS NULL AND converted_at IS NULL
                """, (rs, n) -> {
                    ownTargetStock.merge(rs.getObject(1, UUID.class), rs.getLong(2), Math::addExact);
                    return null;
                }, tenantId, excludeDeltaOfferId);
            jdbc.query("""
                SELECT bucket_id, quantity FROM waitlist_delta_quota_reservation
                WHERE tenant_id = ? AND offer_id = ? AND released_at IS NULL AND converted_at IS NULL
                """, (rs, n) -> {
                    ownTargetQuota.merge(rs.getObject(1, UUID.class), rs.getLong(2), Math::addExact);
                    return null;
                }, tenantId, excludeDeltaOfferId);
        }

        // 4. Stock balances joined with V39 consumable_resource; verify complete coverage against consumableIds.
        List<StockBalance> stockBalances = consumableIds.isEmpty() ? List.of() : query(jdbc, """
            SELECT b.tenant_id, b.consumable_id, c.quantity_unit, c.initial_quantity,
                   b.reserved, b.consumed, b.version
            FROM stock_balance b
            JOIN consumable_resource c ON (c.tenant_id, c.id) = (b.tenant_id, b.consumable_id)
            WHERE b.tenant_id = ? AND b.consumable_id = ANY(?)
            ORDER BY b.consumable_id
            """, (rs, n) -> {
                UUID cid = rs.getObject(2, UUID.class);
                long adjHeld = Math.max(0L, rs.getLong(5) - ownTargetStock.getOrDefault(cid, 0L));
                return new StockBalance(
                    rs.getObject(1, UUID.class),
                    cid,
                    rs.getString(3),
                    rs.getLong(4),
                    adjHeld,
                    rs.getLong(6),
                    rs.getLong(7));
            },
            tenantId, consumableIds);
        boolean stockComplete = stockBalances.size() == consumableIds.size();

        // 5. Quota balances joined with V39 resource_quota_bucket; verify complete coverage against bucketIds.
        List<QuotaBalance> quotaBalances = bucketIds.isEmpty() ? List.of() : query(jdbc, """
            SELECT b.tenant_id, b.bucket_id, d.resource_kind, d.resource_id, d.business_date, d.zone_id,
                   d.general_capacity, b.general_held, b.general_used, d.reserved_capacity,
                   d.version AS def_version, b.version AS usage_version
            FROM quota_balance b
            JOIN resource_quota_bucket d ON (d.tenant_id, d.id) = (b.tenant_id, b.bucket_id)
            WHERE b.tenant_id = ? AND b.bucket_id = ANY(?)
            ORDER BY d.resource_kind, d.resource_id, d.business_date, b.bucket_id
            """, (rs, n) -> {
                UUID bid = rs.getObject(2, UUID.class);
                long adjHeld = Math.max(0L, rs.getLong(8) - ownTargetQuota.getOrDefault(bid, 0L));
                return new QuotaBalance(
                    rs.getObject(1, UUID.class),
                    bid,
                    QuotaResourceKind.valueOf(rs.getString(3)),
                    rs.getObject(4, UUID.class),
                    rs.getObject(5, LocalDate.class),
                    rs.getString(6),
                    rs.getLong(7),
                    adjHeld,
                    rs.getLong(9),
                    rs.getLong(10),
                    rs.getLong(11),
                    rs.getLong(12));
            },
            tenantId, bucketIds);
        boolean quotaComplete = quotaBalances.size() == bucketIds.size();

        // 6. UTC occupancy day versions and usage subject versions.
        LocalDate minUtcDay = readStart.atOffset(ZoneOffset.UTC).toLocalDate();
        LocalDate maxUtcDay = readEnd.minusNanos(1000).atOffset(ZoneOffset.UTC).toLocalDate();
        var occupancyVersions = new LinkedHashMap<OccupancyDayKey, Long>();
        query(jdbc, """
            SELECT subject_kind, subject_id, utc_day, version
            FROM occupancy_day_version
            WHERE tenant_id = ? AND utc_day BETWEEN ? AND ?
              AND ((subject_kind = 'PATIENT' AND subject_id = ?)
                OR (subject_kind = 'UNIT' AND subject_id = ANY(?)))
            ORDER BY subject_kind, subject_id, utc_day
            """, (rs, n) -> {
                occupancyVersions.put(
                    new OccupancyDayKey(rs.getString(1), rs.getObject(2, UUID.class), rs.getObject(3, LocalDate.class)),
                    rs.getLong(4));
                return null;
            }, tenantId, minUtcDay, maxUtcDay, patientId, unitIds);

        var usageSubjectVersions = new LinkedHashMap<UsageSubjectKey, Long>();
        query(jdbc, """
            SELECT subject_kind, subject_id, version
            FROM usage_subject_version
            WHERE tenant_id = ?
              AND ((subject_kind = 'PATIENT' AND subject_id = ?)
                OR (subject_kind = 'UNIT' AND subject_id = ANY(?)))
            ORDER BY subject_kind, subject_id
            """, (rs, n) -> {
                usageSubjectVersions.put(
                    new UsageSubjectKey(rs.getString(1), rs.getObject(2, UUID.class)),
                    rs.getLong(3));
                return null;
            }, tenantId, patientId, unitIds);

        String scope = "tenantId=" + tenantId + "; asOf=" + ctx.asOf() + "; span=[" + readStart + "," + readEnd + ")";
        var allocMeta = new SourceMeta(SourceState.READY, scope + "; table=resource_allocation", null);
        var patMeta = new SourceMeta(SourceState.READY, scope + "; table=hold_item+exam_task", null);
        var usageMeta = new SourceMeta(SourceState.READY, scope + "; table=actual_usage", null);
        var stockMeta = stockComplete
            ? new SourceMeta(SourceState.READY, scope + "; table=stock_balance", null)
            : new SourceMeta(SourceState.MISSING, scope + "; reason=MISSING_STOCK_BALANCE_ROW", null);
        var quotaMeta = quotaComplete
            ? new SourceMeta(SourceState.READY, scope + "; table=quota_balance", null)
            : new SourceMeta(SourceState.MISSING, scope + "; reason=MISSING_QUOTA_BALANCE_ROW", null);

        return new AuthorityFacts(allocMeta, unitBusy, patMeta, patientBusy, usageMeta, actualUsage,
            stockMeta, stockBalances, quotaMeta, quotaBalances, occupancyVersions, usageSubjectVersions);
    }

    private static <T> List<T> query(JdbcTemplate jdbc, String sql, RowMapper<T> mapper, Object... args) {
        return jdbc.query(connection -> {
            PreparedStatement ps = connection.prepareStatement(sql);
            for (int i = 0; i < args.length; i++) {
                Object value = args[i];
                if (value instanceof Collection<?> values) ps.setArray(i + 1, connection.createArrayOf("uuid", values.toArray(new UUID[0])));
                else if (value instanceof Instant instant) ps.setObject(i + 1, OffsetDateTime.ofInstant(instant, ZoneOffset.UTC));
                else if (value instanceof LocalDate date) ps.setObject(i + 1, date);
                else ps.setObject(i + 1, value);
            }
            return ps;
        }, mapper);
    }
}
