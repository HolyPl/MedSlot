package com.medslot.infrastructure.booking;

import com.medslot.infrastructure.identity.IdentityService;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Bounded delay-impact detector (r4 §9.5 & §9.6.1 D):
 * - Detects open overrun (tau > plannedEnd) and closed cleanup-tail intrusion into downstream unstarted tasks.
 * - Deduplicates by task_id across patient + multiple units, paginates stably by (planned_end, task_id) <= 100.
 * - Marks AT_RISK idempotently without modifying or moving downstream appointments.
 * NOT registered as a Spring scheduled bean or HTTP endpoint.
 */
public final class DelayImpactDetector {
    /** Source-bound keyset cursor (r4 §9.6.1 D / D-M03-02 §2). */
    public record PageCursor(
        UUID sourceTaskId,
        long sourceTaskVersion,
        Instant detectionCutoff,
        Instant plannedEnd,
        UUID taskId
    ) {}

    public record DetectionPage(
        UUID sourceTaskId,
        long sourceTaskVersion,
        Instant detectionCutoff,
        boolean sourceOverrun,
        List<UUID> markedTaskIds,
        boolean hasMore,
        PageCursor nextCursor
    ) {}

    private final IdentityService identity;

    public DelayImpactDetector(DataSource dataSource, IdentityService identity) {
        Objects.requireNonNull(dataSource);
        this.identity = Objects.requireNonNull(identity);
    }

    public DetectionPage detectAndMark(UUID tenantId, UUID sourceTaskId, Instant fixedCutoff,
                                       PageCursor cursor, int pageSize) {
        if (tenantId == null || sourceTaskId == null || pageSize < 1 || pageSize > 100) {
            throw new IllegalArgumentException("invalid delay detection parameters");
        }
        return identity.withSystemTenantTransaction(tenantId, jdbc -> {
            var srcRows = jdbc.queryForList("""
                SELECT t.id, t.hold_id, t.item_id, t.patient_id, t.status, t.version,
                       t.started_at, t.ended_at, t.patient_protected_until,
                       h.service_end
                FROM exam_task t
                JOIN hold_item h ON (h.tenant_id, h.hold_id, h.item_id) = (t.tenant_id, t.hold_id, t.item_id)
                WHERE t.tenant_id = ? AND t.id = ?
                """, tenantId, sourceTaskId);
            if (srcRows.isEmpty()) throw new IllegalArgumentException("source task not found");
            var src = srcRows.getFirst();
            Instant tau = fixedCutoff != null ? CanonicalHoldPlan.truncateToMicros(fixedCutoff)
                : CanonicalHoldPlan.truncateToMicros(jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
            var tauOdt = OffsetDateTime.ofInstant(tau, ZoneOffset.UTC);

            long srcVer = ((Number) src.get("version")).longValue();
            UUID patientId = (UUID) src.get("patient_id");
            if (cursor != null) {
                if (!sourceTaskId.equals(cursor.sourceTaskId())
                    || cursor.sourceTaskVersion() != srcVer
                    || !tau.equals(cursor.detectionCutoff())
                    || cursor.plannedEnd() == null
                    || cursor.taskId() == null) {
                    throw new IllegalArgumentException("stale or mismatched delay detection cursor");
                }
            }
            if (src.get("started_at") == null) {
                return new DetectionPage(sourceTaskId, srcVer, tau, false, List.of(), false, null);
            }
            Instant startedAt = ((java.sql.Timestamp) src.get("started_at")).toInstant();
            Instant endedAt = src.get("ended_at") == null ? null : ((java.sql.Timestamp) src.get("ended_at")).toInstant();
            Instant plannedEnd = ((java.sql.Timestamp) src.get("service_end")).toInstant();
            boolean sourceOverrun = endedAt == null && tau.isAfter(plannedEnd);
            Instant patientUpper = endedAt == null ? tau : ((java.sql.Timestamp) src.get("patient_protected_until")).toInstant();

            // Single PG two-way half-open overlap query with UNION deduplication and strict (service_end, id) keyset pagination.
            record Candidate(UUID taskId, Instant serviceEnd) {}
            List<Candidate> rows;
            if (cursor == null) {
                rows = jdbc.query("""
                    WITH impacted AS (
                        SELECT t.id AS task_id, h.service_end
                        FROM exam_task t
                        JOIN hold_item h ON (h.tenant_id, h.hold_id, h.item_id) = (t.tenant_id, t.hold_id, t.item_id)
                        WHERE t.tenant_id = ? AND t.id <> ? AND t.patient_id = ?
                          AND t.status IN ('SCHEDULED', 'WAITING') AND h.active
                          AND ? < ? AND h.patient_span && tstzrange(?, ?, '[)')
                        UNION
                        SELECT t.id AS task_id, h.service_end
                        FROM actual_usage au
                        JOIN resource_allocation ra
                          ON ra.tenant_id = au.tenant_id
                         AND ra.unit_id = au.unit_id
                         AND ra.active
                         AND au.started_at < COALESCE(au.protected_until, ?::timestamptz)
                         AND ra.span && tstzrange(au.started_at, COALESCE(au.protected_until, ?::timestamptz), '[)')
                        JOIN exam_task t
                          ON (t.tenant_id, t.hold_id, t.item_id) = (ra.tenant_id, ra.hold_id, ra.item_id)
                        JOIN hold_item h
                          ON (h.tenant_id, h.hold_id, h.item_id) = (t.tenant_id, t.hold_id, t.item_id)
                        WHERE au.tenant_id = ? AND au.task_id = ?
                          AND t.id <> ? AND t.status IN ('SCHEDULED', 'WAITING')
                    )
                    SELECT task_id, service_end
                    FROM impacted
                    ORDER BY service_end ASC, task_id::text ASC
                    LIMIT ?
                    """, (rs, n) -> new Candidate(
                        rs.getObject(1, UUID.class),
                        rs.getObject(2, OffsetDateTime.class).toInstant()),
                    tenantId, sourceTaskId, patientId,
                    OffsetDateTime.ofInstant(startedAt, ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(patientUpper, ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(startedAt, ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(patientUpper, ZoneOffset.UTC),
                    tauOdt, tauOdt,
                    tenantId, sourceTaskId, sourceTaskId,
                    pageSize + 1);
            } else {
                var curEndOdt = OffsetDateTime.ofInstant(cursor.plannedEnd(), ZoneOffset.UTC);
                String curIdText = cursor.taskId().toString();
                rows = jdbc.query("""
                    WITH impacted AS (
                        SELECT t.id AS task_id, h.service_end
                        FROM exam_task t
                        JOIN hold_item h ON (h.tenant_id, h.hold_id, h.item_id) = (t.tenant_id, t.hold_id, t.item_id)
                        WHERE t.tenant_id = ? AND t.id <> ? AND t.patient_id = ?
                          AND t.status IN ('SCHEDULED', 'WAITING') AND h.active
                          AND ? < ? AND h.patient_span && tstzrange(?, ?, '[)')
                        UNION
                        SELECT t.id AS task_id, h.service_end
                        FROM actual_usage au
                        JOIN resource_allocation ra
                          ON ra.tenant_id = au.tenant_id
                         AND ra.unit_id = au.unit_id
                         AND ra.active
                         AND au.started_at < COALESCE(au.protected_until, ?::timestamptz)
                         AND ra.span && tstzrange(au.started_at, COALESCE(au.protected_until, ?::timestamptz), '[)')
                        JOIN exam_task t
                          ON (t.tenant_id, t.hold_id, t.item_id) = (ra.tenant_id, ra.hold_id, ra.item_id)
                        JOIN hold_item h
                          ON (h.tenant_id, h.hold_id, h.item_id) = (t.tenant_id, t.hold_id, t.item_id)
                        WHERE au.tenant_id = ? AND au.task_id = ?
                          AND t.id <> ? AND t.status IN ('SCHEDULED', 'WAITING')
                    )
                    SELECT task_id, service_end
                    FROM impacted
                    WHERE (service_end > ?) OR (service_end = ? AND task_id::text > ?)
                    ORDER BY service_end ASC, task_id::text ASC
                    LIMIT ?
                    """, (rs, n) -> new Candidate(
                        rs.getObject(1, UUID.class),
                        rs.getObject(2, OffsetDateTime.class).toInstant()),
                    tenantId, sourceTaskId, patientId,
                    OffsetDateTime.ofInstant(startedAt, ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(patientUpper, ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(startedAt, ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(patientUpper, ZoneOffset.UTC),
                    tauOdt, tauOdt,
                    tenantId, sourceTaskId, sourceTaskId,
                    curEndOdt, curEndOdt, curIdText,
                    pageSize + 1);
            }

            boolean hasMore = rows.size() > pageSize;
            var pageItems = hasMore ? rows.subList(0, pageSize) : rows;
            String reason = sourceOverrun
                ? "UPSTREAM_OVERRUN:sourceTask=" + sourceTaskId
                : "UPSTREAM_CLEANUP_INTRUSION:sourceTask=" + sourceTaskId;

            var marked = new ArrayList<UUID>();
            for (var entry : pageItems) {
                UUID targetId = entry.taskId();
                // Idempotent mark: same source & reason does NOT bump task version again.
                jdbc.update("""
                    UPDATE exam_task
                    SET recovery_status = 'AT_RISK', recovery_reason = ?, recovery_source_task_id = ?,
                        recovery_detected_at = ?, version = version + 1
                    WHERE tenant_id = ? AND id = ? AND status IN ('SCHEDULED', 'WAITING')
                      AND NOT (recovery_status = 'AT_RISK' AND recovery_source_task_id = ? AND recovery_reason = ?)
                    """, reason, sourceTaskId, tauOdt, tenantId, targetId, sourceTaskId, reason);
                marked.add(targetId);
            }
            PageCursor next = pageItems.isEmpty() ? null
                : new PageCursor(sourceTaskId, srcVer, tau, pageItems.getLast().serviceEnd(), pageItems.getLast().taskId());
            return new DetectionPage(sourceTaskId, srcVer, tau, sourceOverrun, List.copyOf(marked), hasMore, next);
        });
    }
}
