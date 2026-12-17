package com.medslot.infrastructure.availability;

import com.medslot.domain.availability.TimeInterval;
import com.medslot.infrastructure.availability.AvailabilitySnapshot.ResourceKey;
import com.medslot.infrastructure.identity.IdentityService.CalendarResourceKind;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * Exact SQL baseline: OPEN minus (BREAK union maintenance) per parent resource using tstzmultirange.
 * Interval rows are bounded with limit+1 probes; truncation is never silent.
 */
public final class ConfigurationIntervalBaseline {
    private ConfigurationIntervalBaseline() {}

    public record Result(Map<ResourceKey, List<TimeInterval>> windows, boolean budgetExceeded, long observedRows) {}

    static final String CONFIGURATION_WINDOWS_SQL = """
        WITH opens AS (
          SELECT c.resource_kind,c.resource_id,
                 COALESCE(range_agg(tstzrange(w.starts_at,w.ends_at,'[)')) FILTER (WHERE w.window_kind='OPEN'),'{}'::tstzmultirange) AS open_set,
                 COALESCE(range_agg(tstzrange(w.starts_at,w.ends_at,'[)')) FILTER (WHERE w.window_kind='BREAK'),'{}'::tstzmultirange) AS break_set
          FROM resource_calendar c
          JOIN resource_calendar_window w ON (w.tenant_id,w.calendar_id)=(c.tenant_id,c.id)
          WHERE c.tenant_id=? AND w.starts_at < ? AND w.ends_at > ?
            AND ((c.resource_kind='EQUIPMENT' AND c.resource_id=ANY(?)) OR
                 (c.resource_kind='STAFF' AND c.resource_id=ANY(?)) OR
                 (c.resource_kind='ROOM' AND c.resource_id=ANY(?)))
          GROUP BY c.resource_kind,c.resource_id
        ), maint AS (
          SELECT m.resource_kind,m.resource_id,
                 COALESCE(range_agg(tstzrange(m.starts_at,m.ends_at,'[)')),'{}'::tstzmultirange) AS maint_set
          FROM resource_maintenance m
          WHERE m.tenant_id=? AND m.starts_at < ? AND m.ends_at > ?
            AND ((m.resource_kind='EQUIPMENT' AND m.resource_id=ANY(?)) OR
                 (m.resource_kind='STAFF' AND m.resource_id=ANY(?)) OR
                 (m.resource_kind='ROOM' AND m.resource_id=ANY(?)))
          GROUP BY m.resource_kind,m.resource_id
        ), combined AS (
          SELECT COALESCE(o.resource_kind,m.resource_kind) AS resource_kind,
                 COALESCE(o.resource_id,m.resource_id) AS resource_id,
                 COALESCE(o.open_set,'{}'::tstzmultirange) AS open_set,
                 COALESCE(o.break_set,'{}'::tstzmultirange) + COALESCE(m.maint_set,'{}'::tstzmultirange) AS blocked_set
          FROM opens o FULL OUTER JOIN maint m ON m.resource_kind=o.resource_kind AND m.resource_id=o.resource_id
        )
        SELECT resource_kind,resource_id,lower(rng),upper(rng)
        FROM combined
        CROSS JOIN LATERAL unnest(open_set - blocked_set) AS rng
        WHERE lower(rng) < upper(rng)
        ORDER BY resource_kind,resource_id,lower(rng),upper(rng)
        LIMIT ?
        """;
    static final String RAW_ROW_PROBE_SQL = """
        SELECT count(*) FROM (
          SELECT 1 FROM resource_calendar c
            JOIN resource_calendar_window w ON (w.tenant_id,w.calendar_id)=(c.tenant_id,c.id)
           WHERE c.tenant_id=? AND w.starts_at < ? AND w.ends_at > ?
             AND ((c.resource_kind='EQUIPMENT' AND c.resource_id=ANY(?)) OR
                  (c.resource_kind='STAFF' AND c.resource_id=ANY(?)) OR
                  (c.resource_kind='ROOM' AND c.resource_id=ANY(?)))
          UNION ALL
          SELECT 1 FROM resource_maintenance m
           WHERE m.tenant_id=? AND m.starts_at < ? AND m.ends_at > ?
             AND ((m.resource_kind='EQUIPMENT' AND m.resource_id=ANY(?)) OR
                  (m.resource_kind='STAFF' AND m.resource_id=ANY(?)) OR
                  (m.resource_kind='ROOM' AND m.resource_id=ANY(?)))
          LIMIT ?
        ) counted
        """;

    public static Result read(JdbcTemplate jdbc, UUID tenantId, Instant readStart, Instant readEnd,
                       Collection<UUID> equipmentIds, Collection<UUID> staffIds, Collection<UUID> roomIds,
                       int maxIntervalRows) {
        int probeLimit = maxIntervalRows + 1;
        var rawCountRows = query(jdbc, RAW_ROW_PROBE_SQL, (rs, n) -> rs.getInt(1),
            tenantId, readEnd, readStart, equipmentIds, staffIds, roomIds,
            tenantId, readEnd, readStart, equipmentIds, staffIds, roomIds, probeLimit);
        long raw = rawCountRows.isEmpty() ? 0 : rawCountRows.getFirst();
        if (raw > maxIntervalRows) {
            return new Result(Map.of(), true, raw);
        }
        int remaining = maxIntervalRows - (int) raw;
        int outputProbe = remaining + 1;
        List<ConfigWindowRow> rows = query(jdbc, CONFIGURATION_WINDOWS_SQL,
            (rs, n) -> new ConfigWindowRow(
                new ResourceKey(CalendarResourceKind.valueOf(rs.getString(1)), rs.getObject(2, UUID.class)),
                rs.getObject(3, OffsetDateTime.class).toInstant(),
                rs.getObject(4, OffsetDateTime.class).toInstant()),
            tenantId, readEnd, readStart, equipmentIds, staffIds, roomIds,
            tenantId, readEnd, readStart, equipmentIds, staffIds, roomIds, outputProbe);
        if (rows.size() > remaining) {
            return new Result(Map.of(), true, raw + rows.size());
        }
        var rawWindows = new LinkedHashMap<ResourceKey, List<TimeInterval>>();
        for (var row : rows) {
            if (row.start().isBefore(row.end())) {
                rawWindows.computeIfAbsent(row.key(), k -> new ArrayList<>()).add(new TimeInterval(row.start(), row.end()));
            }
        }
        var normalized = new LinkedHashMap<ResourceKey, List<TimeInterval>>();
        for (var key : rawWindows.keySet().stream().sorted(ResourceKey.ORDER).toList()) {
            var sorted = new ArrayList<>(rawWindows.get(key));
            sorted.sort(Comparator.comparing(TimeInterval::start).thenComparing(TimeInterval::end));
            normalized.put(key, List.copyOf(sorted));
        }
        return new Result(Map.copyOf(normalized), false, raw + rows.size());
    }

    static List<String> explain(JdbcTemplate jdbc, UUID tenantId, Instant readStart, Instant readEnd,
                                Collection<UUID> equipmentIds, Collection<UUID> staffIds, Collection<UUID> roomIds, int limit) {
        return query(jdbc, "EXPLAIN (ANALYZE, BUFFERS) " + CONFIGURATION_WINDOWS_SQL, (rs, n) -> rs.getString(1),
            tenantId, readEnd, readStart, equipmentIds, staffIds, roomIds,
            tenantId, readEnd, readStart, equipmentIds, staffIds, roomIds, limit);
    }

    private record ConfigWindowRow(ResourceKey key, Instant start, Instant end) {}

    private static <T> List<T> query(JdbcTemplate jdbc, String sql, RowMapper<T> mapper, Object... args) {
        return jdbc.query(connection -> {
            PreparedStatement ps = connection.prepareStatement(sql);
            for (int i = 0; i < args.length; i++) {
                Object value = args[i];
                if (value instanceof Collection<?> values) ps.setArray(i + 1, connection.createArrayOf("uuid", values.toArray(new UUID[0])));
                else if (value instanceof Instant instant) ps.setObject(i + 1, OffsetDateTime.ofInstant(instant, ZoneOffset.UTC));
                else ps.setObject(i + 1, value);
            }
            return ps;
        }, mapper);
    }
}
