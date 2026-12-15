package com.medslot.infrastructure.availability;

import com.medslot.domain.availability.ExactAvailability;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.infrastructure.availability.AvailabilityFacts.*;
import com.medslot.infrastructure.availability.AvailabilitySnapshot.ResourceKey;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * Exact unit-level and patient-level remaining free-window computation.
 * Provides both:
 * 1) PostgreSQL tstzmultirange parameterized SQL baseline (grouping busy intervals strictly by unit_id), and
 * 2) Independent Java sort/merge/two-pointer difference reference reusing ExactAvailability.
 */
public final class UnitAvailabilityBaseline {
    private UnitAvailabilityBaseline() {}

    public record UnitFreeResult(
        Map<UUID, List<TimeInterval>> unitFreeWindows,
        List<TimeInterval> patientFreeWindows,
        boolean budgetExceeded,
        long observedIntervalRows
    ) {}

    public record UnitParentMapping(UUID unitId, ResourceKey parentKey) {}

    /**
     * Parameterized PostgreSQL query computing exact remaining free windows per concrete unit_id:
     *   free[u] = intersect(parentOpenMinusBreakMaintenance, [readStart, readEnd)) - range_agg(active unit busy UNION clipped usage)
     * Uses typed array parameters (unnest) outside combination loops; never concatenates values.
     */
    public static final String UNIT_FREE_SQL = """
        WITH parent_cfg AS (
          SELECT c.resource_kind, c.resource_id,
                 COALESCE(range_agg(tstzrange(w.starts_at, w.ends_at, '[)')) FILTER (WHERE w.window_kind = 'OPEN'), '{}'::tstzmultirange) AS open_set,
                 COALESCE(range_agg(tstzrange(w.starts_at, w.ends_at, '[)')) FILTER (WHERE w.window_kind = 'BREAK'), '{}'::tstzmultirange) AS break_set
          FROM resource_calendar c
          JOIN resource_calendar_window w ON (w.tenant_id, w.calendar_id) = (c.tenant_id, c.id)
          WHERE c.tenant_id = ? AND w.starts_at < ? AND w.ends_at > ?
            AND ((c.resource_kind = 'EQUIPMENT' AND c.resource_id = ANY(?)) OR
                 (c.resource_kind = 'STAFF' AND c.resource_id = ANY(?)) OR
                 (c.resource_kind = 'ROOM' AND c.resource_id = ANY(?)))
          GROUP BY c.resource_kind, c.resource_id
        ), maint AS (
          SELECT m.resource_kind, m.resource_id,
                 COALESCE(range_agg(tstzrange(m.starts_at, m.ends_at, '[)')), '{}'::tstzmultirange) AS maint_set
          FROM resource_maintenance m
          WHERE m.tenant_id = ? AND m.starts_at < ? AND m.ends_at > ?
            AND ((m.resource_kind = 'EQUIPMENT' AND m.resource_id = ANY(?)) OR
                 (m.resource_kind = 'STAFF' AND m.resource_id = ANY(?)) OR
                 (m.resource_kind = 'ROOM' AND m.resource_id = ANY(?)))
          GROUP BY m.resource_kind, m.resource_id
        ), parent_free AS (
          SELECT u.unit_id,
                 (COALESCE(o.open_set, '{}'::tstzmultirange)
                  - (COALESCE(o.break_set, '{}'::tstzmultirange) + COALESCE(m.maint_set, '{}'::tstzmultirange)))
                 * tstzmultirange(tstzrange(?, ?, '[)')) AS cfg_set
          FROM unnest(?::uuid[], ?::text[], ?::uuid[]) AS u(unit_id, resource_kind, resource_id)
          LEFT JOIN parent_cfg o ON o.resource_kind = u.resource_kind AND o.resource_id = u.resource_id
          LEFT JOIN maint m ON m.resource_kind = u.resource_kind AND m.resource_id = u.resource_id
        ), busy_raw AS (
          SELECT b.unit_id, tstzrange(b.starts_at, b.ends_at, '[)') AS span
          FROM unnest(?::uuid[], ?::timestamptz[], ?::timestamptz[], ?::boolean[]) AS b(unit_id, starts_at, ends_at, active)
          WHERE b.active AND b.starts_at < ? AND b.ends_at > ?
          UNION ALL
          SELECT u.unit_id, tstzrange(u.actual_start, COALESCE(u.actual_end, ?::timestamptz), '[)') AS span
          FROM unnest(?::uuid[], ?::timestamptz[], ?::timestamptz[]) AS u(unit_id, actual_start, actual_end)
          WHERE u.actual_start < ? AND COALESCE(u.actual_end, ?::timestamptz) > ?
        ), busy_by_unit AS (
          SELECT unit_id, COALESCE(range_agg(span), '{}'::tstzmultirange) AS busy_set
          FROM busy_raw
          GROUP BY unit_id
        )
        SELECT pf.unit_id, lower(rng), upper(rng)
        FROM parent_free pf
        LEFT JOIN busy_by_unit bu ON bu.unit_id = pf.unit_id
        CROSS JOIN LATERAL unnest(pf.cfg_set - COALESCE(bu.busy_set, '{}'::tstzmultirange)) AS rng
        WHERE lower(rng) < upper(rng)
        ORDER BY pf.unit_id, lower(rng), upper(rng)
        LIMIT ?
        """;

    public static final String PATIENT_FREE_SQL = """
        WITH pbusy AS (
          SELECT COALESCE(range_agg(tstzrange(p.starts_at, p.ends_at, '[)')), '{}'::tstzmultirange) AS busy_set
          FROM unnest(?::timestamptz[], ?::timestamptz[], ?::boolean[]) AS p(starts_at, ends_at, active)
          WHERE p.active AND p.starts_at < ? AND p.ends_at > ?
        )
        SELECT lower(rng), upper(rng)
        FROM pbusy
        CROSS JOIN LATERAL unnest(tstzmultirange(tstzrange(?, ?, '[)')) - pbusy.busy_set) AS rng
        WHERE lower(rng) < upper(rng)
        ORDER BY lower(rng), upper(rng)
        LIMIT ?
        """;

    /**
     * Computes exact unit-level and patient-level free windows in PostgreSQL using parameterized relations.
     * Caller MUST have verified source coverage and tenant isolation before calling.
     */
    public static UnitFreeResult computeSql(
            JdbcTemplate jdbc,
            UUID tenantId,
            Instant readStart,
            Instant readEnd,
            Instant windowStart,
            Instant windowEnd,
            List<UnitParentMapping> unitMappings,
            List<UnitBusy> unitBusy,
            List<ActualUsage> actualUsage,
            List<PatientBusy> patientBusy,
            int maxIntervalRows) {
        Objects.requireNonNull(jdbc);
        var equipmentIds = new LinkedHashSet<UUID>();
        var staffIds = new LinkedHashSet<UUID>();
        var roomIds = new LinkedHashSet<UUID>();
        for (var m : unitMappings) {
            switch (m.parentKey().kind()) {
                case EQUIPMENT -> equipmentIds.add(m.parentKey().resourceId());
                case STAFF -> staffIds.add(m.parentKey().resourceId());
                case ROOM -> roomIds.add(m.parentKey().resourceId());
            }
        }
        int probeLimit = maxIntervalRows + 1;
        long rawRows = 0;
        if (!equipmentIds.isEmpty() || !staffIds.isEmpty() || !roomIds.isEmpty()) {
            var countRows = query(jdbc, ConfigurationIntervalBaseline.RAW_ROW_PROBE_SQL, (rs, n) -> rs.getInt(1),
                tenantId, readEnd, readStart, equipmentIds, staffIds, roomIds,
                tenantId, readEnd, readStart, equipmentIds, staffIds, roomIds, probeLimit);
            rawRows = countRows.isEmpty() ? 0 : countRows.getFirst();
        }
        rawRows += unitBusy.size() + actualUsage.size() + patientBusy.size();
        if (rawRows > maxIntervalRows) {
            return new UnitFreeResult(Map.of(), List.of(), true, rawRows);
        }
        int remaining = maxIntervalRows - (int) rawRows;

        var unitIds = new UUID[unitMappings.size()];
        var unitKinds = new String[unitMappings.size()];
        var parentIds = new UUID[unitMappings.size()];
        for (int i = 0; i < unitMappings.size(); i++) {
            unitIds[i] = unitMappings.get(i).unitId();
            unitKinds[i] = unitMappings.get(i).parentKey().kind().name();
            parentIds[i] = unitMappings.get(i).parentKey().resourceId();
        }

        var busyUnitIds = new UUID[unitBusy.size()];
        var busyStarts = new OffsetDateTime[unitBusy.size()];
        var busyEnds = new OffsetDateTime[unitBusy.size()];
        var busyActives = new Boolean[unitBusy.size()];
        for (int i = 0; i < unitBusy.size(); i++) {
            var b = unitBusy.get(i);
            busyUnitIds[i] = b.unitId();
            busyStarts[i] = OffsetDateTime.ofInstant(b.start(), ZoneOffset.UTC);
            busyEnds[i] = OffsetDateTime.ofInstant(b.end(), ZoneOffset.UTC);
            busyActives[i] = b.active();
        }

        var usageUnitIds = new UUID[actualUsage.size()];
        var usageStarts = new OffsetDateTime[actualUsage.size()];
        var usageEnds = new OffsetDateTime[actualUsage.size()];
        for (int i = 0; i < actualUsage.size(); i++) {
            var u = actualUsage.get(i);
            usageUnitIds[i] = u.unitId();
            usageStarts[i] = OffsetDateTime.ofInstant(u.actualStart(), ZoneOffset.UTC);
            usageEnds[i] = u.actualEnd() == null ? null : OffsetDateTime.ofInstant(u.actualEnd(), ZoneOffset.UTC);
        }

        int unitOutputProbe = remaining + 1;
        var unitRows = unitMappings.isEmpty() ? List.<UnitWindowRow>of() : query(jdbc, UNIT_FREE_SQL,
            (rs, n) -> new UnitWindowRow(
                rs.getObject(1, UUID.class),
                rs.getObject(2, OffsetDateTime.class).toInstant(),
                rs.getObject(3, OffsetDateTime.class).toInstant()),
            tenantId, readEnd, readStart, equipmentIds, staffIds, roomIds,
            tenantId, readEnd, readStart, equipmentIds, staffIds, roomIds,
            readStart, readEnd,
            new TypedArray("uuid", unitIds), new TypedArray("text", unitKinds), new TypedArray("uuid", parentIds),
            new TypedArray("uuid", busyUnitIds), new TypedArray("timestamptz", busyStarts),
            new TypedArray("timestamptz", busyEnds), new TypedArray("boolean", busyActives),
            readEnd, readStart,
            readEnd,
            new TypedArray("uuid", usageUnitIds), new TypedArray("timestamptz", usageStarts), new TypedArray("timestamptz", usageEnds),
            readEnd, readEnd, readStart,
            unitOutputProbe);
        if (unitRows.size() > remaining) {
            return new UnitFreeResult(Map.of(), List.of(), true, rawRows + unitRows.size());
        }
        remaining -= unitRows.size();

        var pStarts = new OffsetDateTime[patientBusy.size()];
        var pEnds = new OffsetDateTime[patientBusy.size()];
        var pActives = new Boolean[patientBusy.size()];
        for (int i = 0; i < patientBusy.size(); i++) {
            var p = patientBusy.get(i);
            pStarts[i] = OffsetDateTime.ofInstant(p.start(), ZoneOffset.UTC);
            pEnds[i] = OffsetDateTime.ofInstant(p.end(), ZoneOffset.UTC);
            pActives[i] = p.active();
        }
        int patientProbe = remaining + 1;
        var patientRows = query(jdbc, PATIENT_FREE_SQL,
            (rs, n) -> new TimeInterval(
                rs.getObject(1, OffsetDateTime.class).toInstant(),
                rs.getObject(2, OffsetDateTime.class).toInstant()),
            new TypedArray("timestamptz", pStarts), new TypedArray("timestamptz", pEnds), new TypedArray("boolean", pActives),
            windowEnd, windowStart,
            windowStart, windowEnd,
            patientProbe);
        if (patientRows.size() > remaining) {
            return new UnitFreeResult(Map.of(), List.of(), true, rawRows + unitRows.size() + patientRows.size());
        }

        var byUnit = new LinkedHashMap<UUID, List<TimeInterval>>();
        for (var m : unitMappings) byUnit.put(m.unitId(), new ArrayList<>());
        for (var row : unitRows) {
            if (row.start().isBefore(row.end())) {
                byUnit.computeIfAbsent(row.unitId(), k -> new ArrayList<>()).add(new TimeInterval(row.start(), row.end()));
            }
        }
        var normalized = new LinkedHashMap<UUID, List<TimeInterval>>();
        for (var unitId : byUnit.keySet().stream().sorted(Comparator.comparing(UUID::toString)).toList()) {
            var list = byUnit.get(unitId);
            list.sort(Comparator.comparing(TimeInterval::start).thenComparing(TimeInterval::end));
            normalized.put(unitId, List.copyOf(list));
        }
        var patientSorted = new ArrayList<>(patientRows);
        patientSorted.sort(Comparator.comparing(TimeInterval::start).thenComparing(TimeInterval::end));
        return new UnitFreeResult(Map.copyOf(normalized), List.copyOf(patientSorted), false,
            rawRows + unitRows.size() + patientRows.size());
    }

    public static List<String> explainUnitFreeSql(
            JdbcTemplate jdbc,
            UUID tenantId,
            Instant readStart,
            Instant readEnd,
            List<UnitParentMapping> unitMappings,
            List<UnitBusy> unitBusy,
            List<ActualUsage> actualUsage,
            int limit) {
        var equipmentIds = new LinkedHashSet<UUID>();
        var staffIds = new LinkedHashSet<UUID>();
        var roomIds = new LinkedHashSet<UUID>();
        for (var m : unitMappings) {
            switch (m.parentKey().kind()) {
                case EQUIPMENT -> equipmentIds.add(m.parentKey().resourceId());
                case STAFF -> staffIds.add(m.parentKey().resourceId());
                case ROOM -> roomIds.add(m.parentKey().resourceId());
            }
        }
        var unitIds = new UUID[unitMappings.size()];
        var unitKinds = new String[unitMappings.size()];
        var parentIds = new UUID[unitMappings.size()];
        for (int i = 0; i < unitMappings.size(); i++) {
            unitIds[i] = unitMappings.get(i).unitId();
            unitKinds[i] = unitMappings.get(i).parentKey().kind().name();
            parentIds[i] = unitMappings.get(i).parentKey().resourceId();
        }
        var busyUnitIds = new UUID[unitBusy.size()];
        var busyStarts = new OffsetDateTime[unitBusy.size()];
        var busyEnds = new OffsetDateTime[unitBusy.size()];
        var busyActives = new Boolean[unitBusy.size()];
        for (int i = 0; i < unitBusy.size(); i++) {
            var b = unitBusy.get(i);
            busyUnitIds[i] = b.unitId();
            busyStarts[i] = OffsetDateTime.ofInstant(b.start(), ZoneOffset.UTC);
            busyEnds[i] = OffsetDateTime.ofInstant(b.end(), ZoneOffset.UTC);
            busyActives[i] = b.active();
        }
        var usageUnitIds = new UUID[actualUsage.size()];
        var usageStarts = new OffsetDateTime[actualUsage.size()];
        var usageEnds = new OffsetDateTime[actualUsage.size()];
        for (int i = 0; i < actualUsage.size(); i++) {
            var u = actualUsage.get(i);
            usageUnitIds[i] = u.unitId();
            usageStarts[i] = OffsetDateTime.ofInstant(u.actualStart(), ZoneOffset.UTC);
            usageEnds[i] = u.actualEnd() == null ? null : OffsetDateTime.ofInstant(u.actualEnd(), ZoneOffset.UTC);
        }
        return query(jdbc, "EXPLAIN (ANALYZE, BUFFERS) " + UNIT_FREE_SQL, (rs, n) -> rs.getString(1),
            tenantId, readEnd, readStart, equipmentIds, staffIds, roomIds,
            tenantId, readEnd, readStart, equipmentIds, staffIds, roomIds,
            readStart, readEnd,
            new TypedArray("uuid", unitIds), new TypedArray("text", unitKinds), new TypedArray("uuid", parentIds),
            new TypedArray("uuid", busyUnitIds), new TypedArray("timestamptz", busyStarts),
            new TypedArray("timestamptz", busyEnds), new TypedArray("boolean", busyActives),
            readEnd, readStart,
            readEnd,
            new TypedArray("uuid", usageUnitIds), new TypedArray("timestamptz", usageStarts), new TypedArray("timestamptz", usageEnds),
            readEnd, readEnd, readStart,
            limit);
    }

    /**
     * Independent Java reference implementation using ExactAvailability (sort/merge/two-pointer difference).
     * Shares immutable clipped parent windows when a unit has no blocking facts.
     */
    public static UnitFreeResult computeJava(
            Map<ResourceKey, List<TimeInterval>> parentConfigWindows,
            Instant readStart,
            Instant readEnd,
            Instant windowStart,
            Instant windowEnd,
            List<UnitParentMapping> unitMappings,
            List<UnitBusy> unitBusy,
            List<ActualUsage> actualUsage,
            List<PatientBusy> patientBusy,
            int maxIntervalRows) {
        var exact = new ExactAvailability();
        var readSpan = new TimeInterval(readStart, readEnd);
        var windowSpan = new TimeInterval(windowStart, windowEnd);

        long totalIntervals = unitBusy.size() + actualUsage.size() + patientBusy.size();
        for (var list : parentConfigWindows.values()) totalIntervals += list.size();
        if (totalIntervals > maxIntervalRows) {
            return new UnitFreeResult(Map.of(), List.of(), true, totalIntervals);
        }

        // Clip parent configuration windows to [readStart, readEnd) once per parent resource.
        var oneMicro = java.time.Duration.ofNanos(1000);
        var clippedByParent = new HashMap<ResourceKey, List<TimeInterval>>();
        for (var entry : parentConfigWindows.entrySet()) {
            clippedByParent.put(entry.getKey(), clipAndSubtract(exact, entry.getValue(), List.of(), readStart, readEnd, oneMicro));
        }

        // Group active busy + clipped actual usage strictly by concrete unit_id.
        var busyByUnit = new HashMap<UUID, List<TimeInterval>>();
        for (var b : unitBusy) {
            if (!b.active()) continue;
            if (!b.start().isBefore(readEnd) || !b.end().isAfter(readStart)) continue;
            busyByUnit.computeIfAbsent(b.unitId(), k -> new ArrayList<>()).add(new TimeInterval(b.start(), b.end()));
        }
        for (var u : actualUsage) {
            Instant end = u.actualEnd() == null ? readEnd : u.actualEnd();
            if (!u.actualStart().isBefore(readEnd) || !end.isAfter(readStart)) continue;
            if (u.actualStart().isBefore(end)) {
                busyByUnit.computeIfAbsent(u.unitId(), k -> new ArrayList<>()).add(new TimeInterval(u.actualStart(), end));
            }
        }

        var unitFree = new LinkedHashMap<UUID, List<TimeInterval>>();
        var sortedMappings = new ArrayList<>(unitMappings);
        sortedMappings.sort(Comparator.comparing(m -> m.unitId().toString()));
        for (var m : sortedMappings) {
            List<TimeInterval> parentClipped = clippedByParent.getOrDefault(m.parentKey(), List.of());
            List<TimeInterval> unitBlocked = busyByUnit.get(m.unitId());
            List<TimeInterval> free;
            if (unitBlocked == null || unitBlocked.isEmpty()) {
                free = parentClipped; // Share immutable list when unblocked.
            } else {
                free = clipAndSubtract(exact, parentClipped, unitBlocked, readStart, readEnd, oneMicro);
            }
            totalIntervals += free.size();
            if (totalIntervals > maxIntervalRows) {
                return new UnitFreeResult(Map.of(), List.of(), true, totalIntervals);
            }
            unitFree.put(m.unitId(), free);
        }

        var patientBlocked = new ArrayList<TimeInterval>();
        for (var p : patientBusy) {
            if (!p.active()) continue;
            if (!p.start().isBefore(windowEnd) || !p.end().isAfter(windowStart)) continue;
            patientBlocked.add(new TimeInterval(p.start(), p.end()));
        }
        var patientFree = clipAndSubtract(exact, List.of(windowSpan), patientBlocked, windowStart, windowEnd, oneMicro);
        totalIntervals += patientFree.size();
        if (totalIntervals > maxIntervalRows) {
            return new UnitFreeResult(Map.of(), List.of(), true, totalIntervals);
        }
        return new UnitFreeResult(Map.copyOf(unitFree), List.copyOf(patientFree), false, totalIntervals);
    }

    private static List<TimeInterval> clipAndSubtract(ExactAvailability exact, List<TimeInterval> openings,
                                                      List<TimeInterval> blocked, Instant spanStart, Instant spanEnd,
                                                      java.time.Duration minDur) {
        var clippedOpen = new ArrayList<TimeInterval>(openings.size());
        for (var o : openings) {
            Instant lo = o.start().isBefore(spanStart) ? spanStart : o.start();
            Instant hi = o.end().isAfter(spanEnd) ? spanEnd : o.end();
            if (lo.isBefore(hi)) clippedOpen.add(new TimeInterval(lo, hi));
        }
        if (clippedOpen.isEmpty()) return List.of();
        return exact.findWindows(clippedOpen, blocked, minDur);
    }

    private record UnitWindowRow(UUID unitId, Instant start, Instant end) {}
    private record TypedArray(String sqlType, Object[] values) {}

    private static <T> List<T> query(JdbcTemplate jdbc, String sql, RowMapper<T> mapper, Object... args) {
        return jdbc.query(connection -> {
            PreparedStatement ps = connection.prepareStatement(sql);
            for (int i = 0; i < args.length; i++) {
                Object value = args[i];
                if (value instanceof TypedArray ta) ps.setArray(i + 1, connection.createArrayOf(ta.sqlType(), ta.values()));
                else if (value instanceof Collection<?> values) ps.setArray(i + 1, connection.createArrayOf("uuid", values.toArray(new UUID[0])));
                else if (value instanceof Instant instant) ps.setObject(i + 1, OffsetDateTime.ofInstant(instant, ZoneOffset.UTC));
                else ps.setObject(i + 1, value);
            }
            return ps;
        }, mapper);
    }
}
