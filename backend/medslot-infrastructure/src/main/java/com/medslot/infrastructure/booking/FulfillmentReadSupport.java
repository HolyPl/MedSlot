package com.medslot.infrastructure.booking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.domain.fulfillment.FulfillmentTimeModel;
import com.medslot.domain.fulfillment.FulfillmentTimeModel.*;
import com.medslot.infrastructure.identity.IdentityService;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Authoritative read & derivation helpers for Module 6 onsite fulfillment (D-M06-01 §2, §4, §5):
 * - Enriched patient appointment fulfillment progress (with original/current/expected/actual times,
 *   buffer-aware latestAllowedEnd, reviewed attendance policy, combined progress, and next task).
 * - Assigned EXAM_STAFF waiting/in-service task queue with strict (currentPlannedStart, taskId) keyset pagination.
 */
public final class FulfillmentReadSupport {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private FulfillmentReadSupport() {}

    public record EnrichedTaskView(
        UUID taskId,
        UUID appointmentId,
        UUID itemId,
        UUID departmentId,
        UUID patientId,
        String status,
        long taskVersion,
        Instant originalPlannedStart,
        Instant originalPlannedEnd,
        Instant currentPlannedStart,
        Instant currentPlannedEnd,
        Instant expectedStart,
        Instant expectedEnd,
        Instant latestAllowedEnd,
        Instant checkedInAt,
        Instant actualStart,
        Instant actualEnd,
        Long actualDurationMicros,
        Long elapsedMicros,
        long predictedOverrunMicros,
        long absorbableBufferMicros,
        boolean exceedsBuffer,
        String attendanceStatus,
        String recoveryStatus,
        String recoveryReason,
        boolean prereqBlocked,
        String prereqBlockReason,
        boolean canStartNow,
        String startBlockReason
    ) {}

    public record EnrichedAppointmentFulfillment(
        Instant asOf,
        boolean policyReviewed,
        int lateGraceSeconds,
        int noShowReviewSeconds,
        CombinedProgress combinedProgress,
        UUID currentTaskId,
        UUID nextTaskId,
        String nextTaskBlockReason,
        List<EnrichedTaskView> tasks
    ) {}

    public record StaffTaskPage(
        Instant asOf,
        boolean policyReviewed,
        List<EnrichedTaskView> items,
        boolean hasMore,
        Instant nextCursorStart,
        UUID nextCursorTaskId
    ) {}

    /** Enqueues or refreshes a PENDING delay scan row in the same root transaction as start/complete (§5). */
    public static void enqueueDelayScanInTx(
        JdbcTemplate jdbc, UUID tenantId, UUID sourceTaskId, long sourceTaskVersion,
        Instant cutoff, Instant predictedEnd
    ) {
        var cutOdt = OffsetDateTime.ofInstant(CanonicalHoldPlan.truncateToMicros(cutoff), ZoneOffset.UTC);
        var predOdt = OffsetDateTime.ofInstant(CanonicalHoldPlan.truncateToMicros(predictedEnd), ZoneOffset.UTC);
        jdbc.update("""
            INSERT INTO exam_task_delay_scan(
                tenant_id, source_task_id, source_task_version, detection_cutoff, predicted_end,
                cursor_service_end, cursor_task_id, state, lease_until, fence, pages_scanned, updated_at
            ) VALUES (?,?,?,?,?,NULL,NULL,'PENDING',NULL,0,0,clock_timestamp())
            ON CONFLICT (tenant_id, source_task_id) DO UPDATE
            SET source_task_version = EXCLUDED.source_task_version,
                detection_cutoff = EXCLUDED.detection_cutoff,
                predicted_end = EXCLUDED.predicted_end,
                cursor_service_end = NULL,
                cursor_task_id = NULL,
                state = 'PENDING',
                lease_until = NULL,
                pages_scanned = 0,
                updated_at = clock_timestamp()
            """, tenantId, sourceTaskId, sourceTaskVersion, cutOdt, predOdt);
    }

    /** Computes full enriched fulfillment view for a patient's appointment inside an existing transaction. */
    public static EnrichedAppointmentFulfillment readAppointmentFulfillmentInTx(
        JdbcTemplate jdbc, UUID tenantId, UUID appointmentId
    ) {
        Instant asOf = CanonicalHoldPlan.truncateToMicros(
            jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
        var policy = IdentityService.readFulfillmentPolicyInTx(jdbc, tenantId);

        var rawTasks = jdbc.queryForList("""
            SELECT t.id, t.appointment_id, t.hold_id, t.item_id, t.department_id, t.patient_id,
                   t.status, t.version, t.checked_in_at, t.started_at, t.ended_at,
                   t.recovery_status, t.recovery_reason,
                   t.original_planned_start, t.original_planned_end,
                   h.order_id, h.order_revision, h.service_start, h.service_end,
                   upper(h.patient_span) AS patient_upper
            FROM exam_task t
            JOIN hold_item h ON (h.tenant_id, h.hold_id, h.item_id) = (t.tenant_id, t.hold_id, t.item_id)
            WHERE t.tenant_id = ? AND t.appointment_id = ?
            ORDER BY h.service_start ASC, t.id::text ASC
            """, tenantId, appointmentId);

        var taskByItem = new LinkedHashMap<UUID, Map<String, Object>>();
        for (var r : rawTasks) taskByItem.put((UUID) r.get("item_id"), r);

        var enriched = new ArrayList<EnrichedTaskView>(rawTasks.size());
        int completed = 0, cancelled = 0, inService = 0, waiting = 0;
        UUID currentTaskId = null;

        for (var r : rawTasks) {
            EnrichedTaskView v = buildEnrichedTask(jdbc, tenantId, r, taskByItem, policy, asOf);
            enriched.add(v);
            switch (v.status()) {
                case "COMPLETED" -> completed++;
                case "CANCELLED" -> cancelled++;
                case "IN_SERVICE" -> { inService++; if (currentTaskId == null) currentTaskId = v.taskId(); }
                case "WAITING" -> waiting++;
                default -> {}
            }
        }
        var combined = FulfillmentTimeModel.deriveCombinedProgress(
            rawTasks.size(), completed, cancelled, inService, waiting);

        UUID nextTaskId = null;
        String nextBlockReason = null;
        for (var v : enriched) {
            if ("SCHEDULED".equals(v.status()) || "WAITING".equals(v.status())) {
                if (!v.prereqBlocked()) {
                    nextTaskId = v.taskId();
                    nextBlockReason = null;
                    break;
                } else if (nextBlockReason == null) {
                    nextBlockReason = v.prereqBlockReason();
                }
            }
        }
        return new EnrichedAppointmentFulfillment(
            asOf, policy.reviewed(), policy.lateGraceSeconds(), policy.noShowReviewSeconds(),
            combined, currentTaskId, nextTaskId, nextBlockReason, List.copyOf(enriched));
    }

    /** Lists assigned waiting/in-service tasks for an EXAM_STAFF actor with strict (currentStart, taskId) keyset paging. */
    public static StaffTaskPage listAssignedTasksInTx(
        JdbcTemplate jdbc, UUID tenantId, UUID departmentId, UUID staffResourceId,
        LocalDate businessDay, String statusFilter, Instant cursorStart, UUID cursorTaskId, int limit
    ) {
        int lim = Math.max(1, Math.min(50, limit));
        Instant asOf = CanonicalHoldPlan.truncateToMicros(
            jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
        var policy = IdentityService.readFulfillmentPolicyInTx(jdbc, tenantId);

        String stFilter = statusFilter == null || statusFilter.isBlank() ? "ALL_ACTIVE" : statusFilter.toUpperCase(Locale.ROOT);
        if (!Set.of("ALL_ACTIVE", "WAITING", "IN_SERVICE").contains(stFilter)) {
            throw new IllegalArgumentException("status must be WAITING, IN_SERVICE, or ALL_ACTIVE");
        }

        var sql = new StringBuilder("""
            SELECT t.id, t.appointment_id, t.hold_id, t.item_id, t.department_id, t.patient_id,
                   t.status, t.version, t.checked_in_at, t.started_at, t.ended_at,
                   t.recovery_status, t.recovery_reason,
                   t.original_planned_start, t.original_planned_end,
                   h.order_id, h.order_revision, h.service_start, h.service_end,
                   upper(h.patient_span) AS patient_upper
            FROM exam_task t
            JOIN hold_item h ON (h.tenant_id, h.hold_id, h.item_id) = (t.tenant_id, t.hold_id, t.item_id)
            WHERE t.tenant_id = ? AND t.department_id = ?
              AND EXISTS (
                  SELECT 1 FROM resource_allocation ra
                  WHERE (ra.tenant_id, ra.hold_id, ra.item_id) = (t.tenant_id, t.hold_id, t.item_id)
                    AND ra.resource_kind = 'STAFF' AND ra.parent_id = ?
              )
            """);
        var args = new ArrayList<Object>();
        args.add(tenantId);
        args.add(departmentId);
        args.add(staffResourceId);

        if ("ALL_ACTIVE".equals(stFilter)) {
            sql.append(" AND t.status IN ('WAITING', 'IN_SERVICE')");
        } else {
            sql.append(" AND t.status = ?");
            args.add(stFilter);
        }
        if (businessDay != null) {
            Instant dStart = businessDay.atStartOfDay(ZoneOffset.UTC).toInstant();
            Instant dEnd = businessDay.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
            sql.append(" AND h.service_start >= ? AND h.service_start < ?");
            args.add(OffsetDateTime.ofInstant(dStart, ZoneOffset.UTC));
            args.add(OffsetDateTime.ofInstant(dEnd, ZoneOffset.UTC));
        }
        if (cursorStart != null && cursorTaskId != null) {
            var curOdt = OffsetDateTime.ofInstant(CanonicalHoldPlan.truncateToMicros(cursorStart), ZoneOffset.UTC);
            sql.append(" AND (h.service_start > ? OR (h.service_start = ? AND t.id::text > ?))");
            args.add(curOdt);
            args.add(curOdt);
            args.add(cursorTaskId.toString());
        } else if (cursorStart != null || cursorTaskId != null) {
            throw new IllegalArgumentException("cursorStart and cursorTaskId must be provided together");
        }
        sql.append(" ORDER BY h.service_start ASC, t.id::text ASC LIMIT ?");
        args.add(lim + 1);

        var rows = jdbc.queryForList(sql.toString(), args.toArray());
        boolean hasMore = rows.size() > lim;
        var pageRows = hasMore ? rows.subList(0, lim) : rows;

        var items = new ArrayList<EnrichedTaskView>(pageRows.size());
        for (var r : pageRows) {
            // Load sibling tasks of the same appointment for accurate DAG prerequisite status
            UUID apptId = (UUID) r.get("appointment_id");
            var siblings = jdbc.queryForList("""
                SELECT t.item_id, t.status, t.ended_at FROM exam_task t
                WHERE t.tenant_id = ? AND t.appointment_id = ?
                """, tenantId, apptId);
            var sibMap = new HashMap<UUID, Map<String, Object>>();
            for (var s : siblings) sibMap.put((UUID) s.get("item_id"), s);
            items.add(buildEnrichedTask(jdbc, tenantId, r, sibMap, policy, asOf));
        }
        Instant nextStart = hasMore ? items.getLast().currentPlannedStart() : null;
        UUID nextId = hasMore ? items.getLast().taskId() : null;
        return new StaffTaskPage(asOf, policy.reviewed(), List.copyOf(items), hasMore, nextStart, nextId);
    }

    private static EnrichedTaskView buildEnrichedTask(
        JdbcTemplate jdbc, UUID tenantId, Map<String, Object> r,
        Map<UUID, Map<String, Object>> siblingsByItem,
        IdentityService.FulfillmentPolicy policy, Instant asOf
    ) {
        UUID taskId = (UUID) r.get("id");
        UUID apptId = (UUID) r.get("appointment_id");
        UUID holdId = (UUID) r.get("hold_id");
        UUID itemId = (UUID) r.get("item_id");
        UUID deptId = (UUID) r.get("department_id");
        UUID patientId = (UUID) r.get("patient_id");
        String status = (String) r.get("status");
        long ver = ((Number) r.get("version")).longValue();
        UUID orderId = (UUID) r.get("order_id");
        long orderRev = ((Number) r.get("order_revision")).longValue();

        Instant origStart = ts(r.get("original_planned_start"));
        Instant origEnd = ts(r.get("original_planned_end"));
        Instant curStart = ts(r.get("service_start"));
        Instant curEnd = ts(r.get("service_end"));
        Instant checkedInAt = ts(r.get("checked_in_at"));
        Instant startedAt = ts(r.get("started_at"));
        Instant endedAt = ts(r.get("ended_at"));
        Instant patientUpper = ts(r.get("patient_upper"));
        String recStatus = (String) r.get("recovery_status");
        String recReason = (String) r.get("recovery_reason");

        // Strictly load frozen rule timing (cleanup c only; never silently default to 0 on corrupted snapshot)
        int fallbackDur = (int) Math.max(1L, Duration.between(curStart, curEnd).getSeconds());
        var snapRows = jdbc.queryForList("""
            SELECT s.payload::text AS payload
            FROM exam_order_rule_binding b
            JOIN exam_rule_snapshot s ON (s.tenant_id, s.id) = (b.tenant_id, b.rule_ref)
            WHERE b.tenant_id = ? AND b.order_id = ? AND b.revision = ? AND b.item_id = ?
            """, tenantId, orderId, orderRev, itemId);
        if (snapRows.isEmpty()) {
            throw new DelayImpactDetector.RuleSnapshotCorruptedException(
                "missing exam_rule_snapshot binding for order=" + orderId + " item=" + itemId);
        }
        var timing = DelayImpactDetector.parseFrozenRuleTiming((String) snapRows.getFirst().get("payload"), fallbackDur);
        int durSec = timing.serviceDurationSeconds();
        int patAfter = timing.patientAfter();
        int eqAfter = timing.equipmentAfter();
        int stAfter = timing.staffAfter();
        int rmAfter = timing.roomAfter();

        // Load subject bounds: patient + all allocated units
        var bounds = new ArrayList<SubjectBound>();
        bounds.add(new SubjectBound("PATIENT", patientId, patientUpper != null ? patientUpper : curEnd.plusSeconds(patAfter), patAfter));
        final int fEq = eqAfter, fSt = stAfter, fRm = rmAfter;
        var allocs = jdbc.query("""
            SELECT resource_kind, unit_id, upper(span) FROM resource_allocation
            WHERE tenant_id = ? AND hold_id = ? AND item_id = ?
            ORDER BY unit_id
            """, (rs, n) -> {
                String k = rs.getString(1);
                int c = switch (k) { case "EQUIPMENT" -> fEq; case "STAFF" -> fSt; case "ROOM" -> fRm; default -> 0; };
                return new SubjectBound("UNIT", rs.getObject(2, UUID.class), rs.getObject(3, OffsetDateTime.class).toInstant(), c);
            }, tenantId, holdId, itemId);
        bounds.addAll(allocs);

        // Check DAG prerequisite completion facts
        var deps = jdbc.query("""
            SELECT prerequisite_item_id, min_gap_seconds FROM exam_order_dependency
            WHERE tenant_id = ? AND order_id = ? AND revision = ? AND item_id = ?
            """, (rs, n) -> new Object[]{rs.getObject(1, UUID.class), rs.getInt(2)},
            tenantId, orderId, orderRev, itemId);
        boolean prereqBlocked = false;
        String prereqBlockReason = null;
        Instant prereqReadyAt = null;
        for (var dep : deps) {
            UUID preItem = (UUID) dep[0];
            int minGap = (Integer) dep[1];
            var preRow = siblingsByItem.get(preItem);
            if (preRow == null || !"COMPLETED".equals(preRow.get("status")) || preRow.get("ended_at") == null) {
                prereqBlocked = true;
                prereqBlockReason = "PREREQUISITE_NOT_COMPLETED:" + preItem;
            } else {
                Instant ready = ts(preRow.get("ended_at")).plusSeconds(minGap);
                if (prereqReadyAt == null || ready.isAfter(prereqReadyAt)) prereqReadyAt = ready;
            }
        }

        // Guard against clock anomaly on live elapsed read: if asOf < startedAt for open task, do NOT clamp to 0
        Instant deriveAsOf = asOf;
        TimeDerivation td = FulfillmentTimeModel.derive(
            curStart, durSec, checkedInAt, startedAt, endedAt, prereqReadyAt, prereqBlocked, deriveAsOf, bounds);

        AttendanceStatus att = FulfillmentTimeModel.evaluateAttendance(
            curStart, checkedInAt, asOf, policy.reviewed(), policy.lateGraceSeconds(), policy.noShowReviewSeconds());

        boolean canStartNow = false;
        String startBlockReason = null;
        if ("WAITING".equals(status)) {
            if (prereqBlocked) {
                startBlockReason = prereqBlockReason;
            } else if (!asOf.isBefore(curEnd)) {
                startBlockReason = "PAST_PLANNED_END_MANUAL_COORDINATION_REQUIRED";
            } else if (td.expectedStart() != null && asOf.isBefore(td.expectedStart())) {
                startBlockReason = "BEFORE_EARLIEST_ALLOWED_START";
            } else if ("AT_RISK".equals(recStatus)) {
                startBlockReason = "AT_RISK_REVERIFY_REQUIRED";
            } else {
                canStartNow = true;
            }
        } else if ("SCHEDULED".equals(status)) {
            startBlockReason = "NOT_CHECKED_IN";
        }

        return new EnrichedTaskView(
            taskId, apptId, itemId, deptId, patientId, status, ver,
            origStart, origEnd, curStart, curEnd,
            td.expectedStart(), td.expectedEnd(), td.latestAllowedEnd(),
            checkedInAt, startedAt, endedAt,
            td.actualDurationMicros(), td.elapsedMicros(),
            td.predictedOverrunMicros(), td.absorbableBufferMicros(), td.exceedsBuffer(),
            att.name(), recStatus, recReason,
            prereqBlocked, prereqBlockReason, canStartNow, startBlockReason);
    }

    private static Instant ts(Object o) {
        if (o == null) return null;
        if (o instanceof Timestamp t) return CanonicalHoldPlan.truncateToMicros(t.toInstant());
        if (o instanceof OffsetDateTime odt) return CanonicalHoldPlan.truncateToMicros(odt.toInstant());
        if (o instanceof Instant i) return CanonicalHoldPlan.truncateToMicros(i);
        return null;
    }
}
