package com.medslot.infrastructure.incident;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.medslot.infrastructure.booking.CanonicalHoldPlan;
import com.medslot.infrastructure.booking.HoldEventEnvelope;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Authoritative Module 7 incident service (D-M07-01 §2 & §3):
 * - Immediate authoritative blocking of EQUIPMENT / STAFF (all capacity units via parent operating_status='UNAVAILABLE')
 *   in the same root transaction as incident record, group generation, READY recovery_work, receipt, audit, and Outbox.
 * - Strictly offline-resilient: succeeds even if Redis, RabbitMQ, or Solver are unavailable.
 * - Protects existing confirmed appointments (never auto-deletes/cancels) and started/completed medical facts.
 * - Enforces OPERATOR dept-scoped authorization, EXAM_STAFF own-task/self scoping, V36 staged resource recovery,
 *   multi-block preservation, idempotent receipts, and live staleness re-check on detail reads.
 */
public final class IncidentService {
    private static final ObjectMapper MAPPER = new ObjectMapper()
        .registerModule(new JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    public enum FaultPoint {
        AFTER_RESOURCE_BLOCK,
        AFTER_INCIDENT_WRITE,
        AFTER_WORK_ENQUEUE,
        AFTER_OUTBOX,
        AFTER_RECOVERY_UPDATE
    }

    @FunctionalInterface
    public interface FaultHook {
        void check(FaultPoint point);
    }

    public static final class IncidentException extends RuntimeException {
        private final int httpStatus;
        private final String code;

        public IncidentException(int httpStatus, String code, String message) {
            super(message);
            this.httpStatus = httpStatus;
            this.code = code;
        }
        public int httpStatus() { return httpStatus; }
        public String code() { return code; }
    }

    public record ReportCommand(
        UUID idempotencyKey,
        String kind,
        String resourceKind,
        UUID resourceId,
        UUID sourceTaskId,
        Instant effectiveFrom,
        Instant effectiveTo,
        String reason
    ) {}

    public record ReportResult(
        int httpStatus,
        UUID incidentId,
        UUID groupId,
        String kind,
        String status,
        long factVersion,
        long groupGeneration,
        String resourceKind,
        UUID resourceId,
        String resourceOperatingStatus,
        Long resourceVersion,
        UUID sourceTaskId,
        boolean mergedIntoExisting,
        Instant reportedAt
    ) {}

    public record RecoverCommand(
        UUID idempotencyKey,
        String targetStatus,
        long expectedIncidentVersion,
        long expectedResourceVersion,
        String reason
    ) {}

    public record RecoverResult(
        int httpStatus,
        UUID incidentId,
        UUID groupId,
        String incidentStatus,
        long factVersion,
        long groupGeneration,
        String resourceKind,
        UUID resourceId,
        String resourceOperatingStatus,
        long resourceVersion,
        boolean resourceRemainsBlocked
    ) {}

    public record IncidentSummary(
        UUID incidentId,
        UUID groupId,
        UUID departmentId,
        String kind,
        String status,
        long factVersion,
        long groupGeneration,
        String groupStatus,
        String resourceKind,
        UUID resourceId,
        UUID sourceTaskId,
        String reportedSource,
        String reason,
        Instant effectiveFrom,
        Instant effectiveTo,
        Instant reportedAt
    ) {}

    public record IncidentListPage(
        List<IncidentSummary> items,
        boolean hasMore,
        Instant nextCursorReportedAt,
        UUID nextCursorId
    ) {}

    public record ImpactItemView(
        UUID taskId,
        UUID appointmentId,
        UUID departmentId,
        String impactClass,
        int hopDepth,
        Instant earliestStart,
        Instant latestStart,
        List<String> reasons
    ) {}

    public record IncidentDetail(
        UUID incidentId,
        UUID groupId,
        UUID canonicalGroupId,
        UUID departmentId,
        String kind,
        String status,
        long factVersion,
        long groupGeneration,
        String groupStatus,
        String groupStatusReason,
        String inputDigest,
        boolean inputStale,
        String workState,
        int workAttempts,
        String resourceKind,
        UUID resourceId,
        String resourceOperatingStatus,
        Long resourceVersion,
        UUID sourceTaskId,
        String reportedSource,
        String reason,
        Instant effectiveFrom,
        Instant effectiveTo,
        Instant reportedAt,
        List<UUID> groupMemberIncidentIds,
        boolean hasCrossDepartmentImpacts,
        int directCount,
        int dependencyCount,
        int potentialBlockerCount,
        List<ImpactItemView> impacts,
        boolean impactsHasMore,
        UUID nextImpactCursorTaskId,
        UUID latestRecoveryJobId
    ) {}

    private final IdentityService identity;
    private final TransactionalOutbox outbox;

    public IncidentService(DataSource dataSource, IdentityService identity) {
        this(dataSource, identity, new TransactionalOutbox(dataSource));
    }

    public IncidentService(DataSource dataSource, IdentityService identity, TransactionalOutbox outbox) {
        Objects.requireNonNull(dataSource);
        this.identity = Objects.requireNonNull(identity);
        this.outbox = Objects.requireNonNull(outbox);
    }

    public ReportResult reportIncident(Actor actor, UUID tenantId, ReportCommand cmd) {
        return reportIncident(actor, tenantId, cmd, null);
    }

    public ReportResult reportIncident(Actor actor, UUID tenantId, ReportCommand cmd, FaultHook faultHook) {
        if (cmd == null || cmd.idempotencyKey() == null || cmd.kind() == null || cmd.reason() == null
            || cmd.reason().isBlank() || cmd.reason().length() > 500) {
            throw new IncidentException(400, "INVALID_REQUEST", "idempotencyKey, kind, and reason (1..500 chars) are required");
        }
        String kind = cmd.kind().trim().toUpperCase(Locale.ROOT);
        if (!Set.of("EQUIPMENT_FAILURE", "STAFF_UNAVAILABLE", "EXAM_OVERRUN").contains(kind)) {
            throw new IncidentException(400, "INVALID_KIND", "Unsupported incident kind: " + kind);
        }
        if (cmd.effectiveFrom() != null && cmd.effectiveTo() != null && !cmd.effectiveTo().isAfter(cmd.effectiveFrom())) {
            throw new IncidentException(400, "INVALID_TIME_RANGE", "effectiveTo must be strictly after effectiveFrom");
        }

        String payloadHash = hashStrings("REPORT", actor.id().toString(), kind, String.valueOf(cmd.resourceKind()), String.valueOf(cmd.resourceId()),
            String.valueOf(cmd.sourceTaskId()), String.valueOf(cmd.effectiveFrom()), String.valueOf(cmd.effectiveTo()), cmd.reason());

        return identity.withIncidentReportTransaction(actor, tenantId, ctx -> {
            JdbcTemplate jdbc = ctx.jdbc();
            Instant now = CanonicalHoldPlan.truncateToMicros(
                jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
            Instant effFrom = cmd.effectiveFrom() != null ? CanonicalHoldPlan.truncateToMicros(cmd.effectiveFrom()) : now;
            Instant effTo = cmd.effectiveTo() != null ? CanonicalHoldPlan.truncateToMicros(cmd.effectiveTo()) : null;

            String resKind = null;
            UUID resId = null;
            UUID srcTaskId = null;
            String newResStatus = null;
            Long newResVer = null;

            // 1. Validate & authorize target object (department / assignment) BEFORE touching any receipt!
            if ("EQUIPMENT_FAILURE".equals(kind)) {
                if (cmd.resourceId() == null) {
                    throw new IncidentException(400, "MISSING_RESOURCE", "resourceId is required for EQUIPMENT_FAILURE");
                }
                resKind = "EQUIPMENT";
                resId = cmd.resourceId();
                var eqRows = jdbc.queryForList("""
                    SELECT department_id, operating_status, version FROM equipment
                    WHERE tenant_id = ? AND id = ? FOR UPDATE
                    """, tenantId, resId);
                if (eqRows.isEmpty()) throw new IncidentException(404, "RESOURCE_NOT_FOUND", "Equipment not found");
                UUID eqDept = (UUID) eqRows.getFirst().get("department_id");
                if (!ctx.departmentId().equals(eqDept)) {
                    throw new IncidentException(403, "CROSS_DEPARTMENT_DENIED", "Resource belongs to another department");
                }
                if (!ctx.isOperator()) {
                    if (ctx.staffResourceId() == null || !isStaffAssignedToResourceInTx(jdbc, tenantId, ctx.staffResourceId(), "EQUIPMENT", resId)) {
                        throw new IncidentException(403, "FORBIDDEN", "EXAM_STAFF may only report equipment in their own active assigned task");
                    }
                }
                // Check actor-bound receipt AFTER target auth (no state mutation on replay!)
                ReportResult replay = checkActorBoundReceipt(jdbc, tenantId, "REPORT_INCIDENT", cmd.idempotencyKey(), actor.id(), payloadHash, ReportResult.class);
                if (replay != null) return replay;

                long curVer = ((Number) eqRows.getFirst().get("version")).longValue();
                jdbc.update("UPDATE equipment SET operating_status = 'UNAVAILABLE', version = version + 1 WHERE tenant_id = ? AND id = ?",
                    tenantId, resId);
                newResStatus = "UNAVAILABLE";
                newResVer = curVer + 1;
                if (faultHook != null) faultHook.check(FaultPoint.AFTER_RESOURCE_BLOCK);

            } else if ("STAFF_UNAVAILABLE".equals(kind)) {
                if (cmd.resourceId() == null) {
                    throw new IncidentException(400, "MISSING_RESOURCE", "resourceId is required for STAFF_UNAVAILABLE");
                }
                resKind = "STAFF";
                resId = cmd.resourceId();
                var srRows = jdbc.queryForList("""
                    SELECT sm.department_id, sr.operating_status, sr.version
                    FROM staff_resource sr
                    JOIN staff_member sm ON (sm.tenant_id, sm.id) = (sr.tenant_id, sr.staff_id)
                    WHERE sr.tenant_id = ? AND sr.id = ? FOR UPDATE OF sr
                    """, tenantId, resId);
                if (srRows.isEmpty()) throw new IncidentException(404, "RESOURCE_NOT_FOUND", "Staff resource not found");
                UUID srDept = (UUID) srRows.getFirst().get("department_id");
                if (!ctx.departmentId().equals(srDept)) {
                    throw new IncidentException(403, "CROSS_DEPARTMENT_DENIED", "Staff resource belongs to another department");
                }
                if (!ctx.isOperator() && !resId.equals(ctx.staffResourceId())) {
                    throw new IncidentException(403, "FORBIDDEN", "EXAM_STAFF may only report self unavailability");
                }
                ReportResult replay = checkActorBoundReceipt(jdbc, tenantId, "REPORT_INCIDENT", cmd.idempotencyKey(), actor.id(), payloadHash, ReportResult.class);
                if (replay != null) return replay;

                long curVer = ((Number) srRows.getFirst().get("version")).longValue();
                jdbc.update("UPDATE staff_resource SET operating_status = 'UNAVAILABLE', version = version + 1 WHERE tenant_id = ? AND id = ?",
                    tenantId, resId);
                newResStatus = "UNAVAILABLE";
                newResVer = curVer + 1;
                if (faultHook != null) faultHook.check(FaultPoint.AFTER_RESOURCE_BLOCK);

            } else {
                if (cmd.sourceTaskId() == null) {
                    throw new IncidentException(400, "MISSING_SOURCE_TASK", "sourceTaskId is required for EXAM_OVERRUN");
                }
                srcTaskId = cmd.sourceTaskId();
                var tRows = jdbc.queryForList("""
                    SELECT department_id, hold_id, item_id, status FROM exam_task
                    WHERE tenant_id = ? AND id = ? FOR UPDATE
                    """, tenantId, srcTaskId);
                if (tRows.isEmpty()) throw new IncidentException(404, "TASK_NOT_FOUND", "Source exam task not found");
                UUID tDept = (UUID) tRows.getFirst().get("department_id");
                if (!ctx.departmentId().equals(tDept)) {
                    throw new IncidentException(403, "CROSS_DEPARTMENT_DENIED", "Task belongs to another department");
                }
                if (!ctx.isOperator()) {
                    UUID holdId = (UUID) tRows.getFirst().get("hold_id");
                    UUID itemId = (UUID) tRows.getFirst().get("item_id");
                    Integer assigned = ctx.staffResourceId() == null ? 0 : jdbc.queryForObject("""
                        SELECT count(*) FROM resource_allocation
                        WHERE tenant_id = ? AND hold_id = ? AND item_id = ? AND resource_kind = 'STAFF' AND parent_id = ?
                        """, Integer.class, tenantId, holdId, itemId, ctx.staffResourceId());
                    if (assigned == null || assigned == 0) {
                        throw new IncidentException(403, "FORBIDDEN", "EXAM_STAFF may only report overrun on their own assigned task");
                    }
                }
                ReportResult replay = checkActorBoundReceipt(jdbc, tenantId, "REPORT_INCIDENT", cmd.idempotencyKey(), actor.id(), payloadHash, ReportResult.class);
                if (replay != null) return replay;

                String tStatus = (String) tRows.getFirst().get("status");
                if (!"IN_SERVICE".equals(tStatus) && !"COMPLETED".equals(tStatus)) {
                    throw new IncidentException(409, "INVALID_TASK_STATE", "EXAM_OVERRUN requires IN_SERVICE or COMPLETED task");
                }
            }

            ReportResult result = upsertActiveIncidentInTx(
                jdbc, tenantId, ctx.departmentId(), kind, resKind, resId, srcTaskId,
                effFrom, effTo, cmd.reason(), actor.id(), "MANUAL",
                newResStatus, newResVer, now, faultHook);

            jdbc.update("""
                INSERT INTO incident_receipt(tenant_id, operation_type, idempotency_key, actor_principal_id, payload_hash, http_status, response_body)
                VALUES (?, 'REPORT_INCIDENT', ?, ?, ?, ?, ?::jsonb)
                """, tenantId, cmd.idempotencyKey(), actor.id(), payloadHash, result.httpStatus(), serialize(result));
            return result;
        });
    }

    /**
     * Automatic overrun bridge invoked inside DelayImpactDetector's root transaction when overrun exceeds buffer
     * and affects downstream tasks. Never modifies resource operating_status.
     */
    public void reportAutomaticOverrunInTx(
        JdbcTemplate jdbc, UUID tenantId, UUID sourceTaskId, long sourceTaskVersion, Instant cutoff, int impactedCount
    ) {
        var tRows = jdbc.queryForList(
            "SELECT department_id FROM exam_task WHERE tenant_id = ? AND id = ?", tenantId, sourceTaskId);
        if (tRows.isEmpty()) return;
        UUID deptId = (UUID) tRows.getFirst().get("department_id");
        String reason = "AUTO_DELAY_OVERRUN:sourceTaskVersion=" + sourceTaskVersion + ",impacted=" + impactedCount;
        upsertActiveIncidentInTx(jdbc, tenantId, deptId, "EXAM_OVERRUN", null, null, sourceTaskId,
            cutoff, null, reason, null, "AUTO_DELAY", null, null, cutoff, null);
    }

    private ReportResult upsertActiveIncidentInTx(
        JdbcTemplate jdbc, UUID tenantId, UUID deptId, String kind, String resKind, UUID resId, UUID srcTaskId,
        Instant effFrom, Instant effTo, String reason, UUID actorPrincipalId, String reportedSource,
        String resOpStatus, Long resVer, Instant now, FaultHook faultHook
    ) {
        // Check active occurrence for dedup/merge
        List<Map<String, Object>> activeRows;
        if (resId != null) {
            activeRows = jdbc.queryForList("""
                SELECT id, group_id, status, fact_version, reported_at
                FROM incident
                WHERE tenant_id = ? AND kind = ? AND resource_kind = ? AND resource_id = ?
                  AND status IN ('OPEN', 'RECOVERY_PENDING')
                FOR UPDATE
                """, tenantId, kind, resKind, resId);
        } else {
            activeRows = jdbc.queryForList("""
                SELECT id, group_id, status, fact_version, reported_at
                FROM incident
                WHERE tenant_id = ? AND kind = 'EXAM_OVERRUN' AND source_task_id = ?
                  AND status IN ('OPEN', 'RECOVERY_PENDING')
                FOR UPDATE
                """, tenantId, srcTaskId);
        }

        var nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        var fromOdt = OffsetDateTime.ofInstant(effFrom, ZoneOffset.UTC);
        var toOdt = effTo == null ? null : OffsetDateTime.ofInstant(effTo, ZoneOffset.UTC);

        UUID incidentId;
        UUID groupId;
        long factVer;
        long groupGen;
        String incStatus;
        boolean merged;
        Instant reportedAt;

        if (!activeRows.isEmpty()) {
            var cur = activeRows.getFirst();
            incidentId = (UUID) cur.get("id");
            groupId = resolveCanonicalGroupLocked(jdbc, tenantId, (UUID) cur.get("group_id"));
            factVer = ((Number) cur.get("fact_version")).longValue() + 1;
            reportedAt = ((Timestamp) cur.get("reported_at")).toInstant();
            // Re-reporting an active incident re-opens RECOVERY_PENDING -> OPEN
            incStatus = "OPEN";
            merged = true;
            jdbc.update("""
                UPDATE incident
                SET status = 'OPEN', fact_version = ?, group_id = ?, reason = ?,
                    effective_to = COALESCE(?, effective_to), updated_at = ?
                WHERE tenant_id = ? AND id = ?
                """, factVer, groupId, reason, toOdt, nowOdt, tenantId, incidentId);
            if (faultHook != null) faultHook.check(FaultPoint.AFTER_INCIDENT_WRITE);

            groupGen = jdbc.queryForObject("""
                UPDATE incident_group
                SET status = 'OPEN', generation = generation + 1, input_digest = NULL, status_reason = NULL, updated_at = ?
                WHERE tenant_id = ? AND id = ?
                RETURNING generation
                """, Long.class, nowOdt, tenantId, groupId);

            jdbc.update("""
                INSERT INTO incident_event_log(tenant_id, id, incident_id, event_kind, actor_principal_id, reason, metadata, created_at)
                VALUES (?, ?, ?, 'MERGED_REPORT', ?, ?, ?::jsonb, ?)
                """, tenantId, UUID.randomUUID(), incidentId, actorPrincipalId, reason,
                serialize(Map.of("factVersion", factVer, "groupGeneration", groupGen, "source", reportedSource)), nowOdt);

            jdbc.update("""
                UPDATE recovery_work
                SET target_generation = ?, state = 'READY', lease_until = NULL, attempt_count = 0,
                    next_attempt_at = ?, cursor_task_id = NULL, pages_written = 0, last_error = NULL, updated_at = ?
                WHERE tenant_id = ? AND group_id = ?
                """, groupGen, nowOdt, nowOdt, tenantId, groupId);
            if (faultHook != null) faultHook.check(FaultPoint.AFTER_WORK_ENQUEUE);
        } else {
            incidentId = UUID.randomUUID();
            groupId = incidentId;
            factVer = 1L;
            groupGen = 1L;
            incStatus = "OPEN";
            merged = false;
            reportedAt = now;

            jdbc.update("""
                INSERT INTO incident_group(tenant_id, id, status, generation, created_at, updated_at)
                VALUES (?, ?, 'OPEN', 1, ?, ?)
                """, tenantId, groupId, nowOdt, nowOdt);

            jdbc.update("""
                INSERT INTO incident(
                    tenant_id, id, department_id, kind, status, resource_kind, resource_id, source_task_id,
                    fact_version, group_id, effective_from, effective_to, reason,
                    reported_by_principal_id, reported_source, reported_at, updated_at
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, tenantId, incidentId, deptId, kind, incStatus, resKind, resId, srcTaskId,
                factVer, groupId, fromOdt, toOdt, reason, actorPrincipalId, reportedSource, nowOdt, nowOdt);
            if (faultHook != null) faultHook.check(FaultPoint.AFTER_INCIDENT_WRITE);

            jdbc.update("""
                INSERT INTO incident_event_log(tenant_id, id, incident_id, event_kind, actor_principal_id, reason, metadata, created_at)
                VALUES (?, ?, ?, 'REPORTED', ?, ?, ?::jsonb, ?)
                """, tenantId, UUID.randomUUID(), incidentId, actorPrincipalId, reason,
                serialize(Map.of("factVersion", factVer, "groupGeneration", groupGen, "source", reportedSource)), nowOdt);

            jdbc.update("""
                INSERT INTO recovery_work(
                    tenant_id, group_id, target_generation, state, lease_until, fence, attempt_count,
                    next_attempt_at, pages_written, updated_at
                ) VALUES (?, ?, 1, 'READY', NULL, 0, 0, ?, 0, ?)
                """, tenantId, groupId, nowOdt, nowOdt);
            if (faultHook != null) faultHook.check(FaultPoint.AFTER_WORK_ENQUEUE);
        }

        String changeKind = merged ? "INCIDENT_MERGED_REPORT" : "INCIDENT_REPORTED";
        outbox.append(tenantId.toString(),
            HoldEventEnvelope.incidentChangedEventId(tenantId, groupId, groupGen, changeKind),
            HoldEventEnvelope.incidentChanged(tenantId, incidentId, groupId, factVer, groupGen, changeKind, now));
        if (faultHook != null) faultHook.check(FaultPoint.AFTER_OUTBOX);

        return new ReportResult(merged ? 200 : 201, incidentId, groupId, kind, incStatus,
            factVer, groupGen, resKind, resId, resOpStatus, resVer, srcTaskId, merged, reportedAt);
    }

    public RecoverResult recoverIncidentResource(Actor actor, UUID tenantId, UUID incidentId, RecoverCommand cmd) {
        return recoverIncidentResource(actor, tenantId, incidentId, cmd, null);
    }

    public RecoverResult recoverIncidentResource(Actor actor, UUID tenantId, UUID incidentId, RecoverCommand cmd, FaultHook faultHook) {
        if (incidentId == null || cmd == null || cmd.idempotencyKey() == null || cmd.targetStatus() == null
            || cmd.expectedIncidentVersion() < 1 || cmd.expectedResourceVersion() < 1
            || cmd.reason() == null || cmd.reason().isBlank() || cmd.reason().length() > 500) {
            throw new IncidentException(400, "INVALID_REQUEST", "Valid targetStatus, expected versions, idempotencyKey, and reason required");
        }
        String target = cmd.targetStatus().trim().toUpperCase(Locale.ROOT);
        if (!Set.of("RECOVERY_PENDING", "AVAILABLE").contains(target)) {
            throw new IncidentException(400, "INVALID_TARGET_STATUS", "targetStatus must be RECOVERY_PENDING or AVAILABLE");
        }
        String payloadHash = hashStrings("RECOVER", actor.id().toString(), incidentId.toString(), target,
            Long.toString(cmd.expectedIncidentVersion()), Long.toString(cmd.expectedResourceVersion()), cmd.reason());

        return identity.withOperatorTransaction(actor, tenantId, ctx -> {
            JdbcTemplate jdbc = ctx.jdbc();
            var incRows = jdbc.queryForList("""
                SELECT id, department_id, kind, status, resource_kind, resource_id, fact_version, group_id
                FROM incident WHERE tenant_id = ? AND id = ? FOR UPDATE
                """, tenantId, incidentId);
            if (incRows.isEmpty()) throw new IncidentException(404, "INCIDENT_NOT_FOUND", "Incident not found");
            var inc = incRows.getFirst();
            if (!ctx.departmentId().equals(inc.get("department_id"))) {
                throw new IncidentException(403, "CROSS_DEPARTMENT_DENIED", "Incident belongs to another department");
            }
            // Actor-bound receipt check AFTER object-level department authorization!
            RecoverResult replay = checkActorBoundReceipt(jdbc, tenantId, "RECOVER_RESOURCE", cmd.idempotencyKey(), actor.id(), payloadHash, RecoverResult.class);
            if (replay != null) return replay;
            String kind = (String) inc.get("kind");
            if ("EXAM_OVERRUN".equals(kind)) {
                throw new IncidentException(409, "NOT_RESOURCE_INCIDENT", "EXAM_OVERRUN has no blocked resource to recover");
            }
            long curFactVer = ((Number) inc.get("fact_version")).longValue();
            if (curFactVer != cmd.expectedIncidentVersion()) {
                throw new IncidentException(409, "INCIDENT_VERSION_CONFLICT",
                    "Expected incident version " + cmd.expectedIncidentVersion() + " but found " + curFactVer);
            }
            String curStatus = (String) inc.get("status");
            String nextIncStatus;
            String logKind;
            if ("RECOVERY_PENDING".equals(target)) {
                if (!"OPEN".equals(curStatus)) {
                    throw new IncidentException(409, "INVALID_TRANSITION", "Must be OPEN to enter RECOVERY_PENDING, was " + curStatus);
                }
                nextIncStatus = "RECOVERY_PENDING";
                logKind = "RECOVERY_PENDING";
            } else {
                if (!"RECOVERY_PENDING".equals(curStatus)) {
                    throw new IncidentException(409, "INVALID_TRANSITION", "Must be RECOVERY_PENDING before AVAILABLE, was " + curStatus);
                }
                nextIncStatus = "RESOURCE_RECOVERED";
                logKind = "RESOURCE_RECOVERED";
            }

            String resKind = (String) inc.get("resource_kind");
            UUID resId = (UUID) inc.get("resource_id");
            String resTable = "EQUIPMENT".equals(resKind) ? "equipment" : "staff_resource";
            var resRows = jdbc.queryForList(
                "SELECT operating_status, version FROM " + resTable + " WHERE tenant_id = ? AND id = ? FOR UPDATE",
                tenantId, resId);
            if (resRows.isEmpty()) throw new IncidentException(404, "RESOURCE_NOT_FOUND", "Resource not found");
            long curResVer = ((Number) resRows.getFirst().get("version")).longValue();
            if (curResVer != cmd.expectedResourceVersion()) {
                throw new IncidentException(409, "RESOURCE_VERSION_CONFLICT",
                    "Expected resource version " + cmd.expectedResourceVersion() + " but found " + curResVer);
            }

            // Check other active blocking incidents on the same resource (multi-block preservation!)
            var otherStatuses = jdbc.queryForList("""
                SELECT status FROM incident
                WHERE tenant_id = ? AND resource_kind = ? AND resource_id = ? AND id <> ?
                  AND status IN ('OPEN', 'RECOVERY_PENDING')
                """, String.class, tenantId, resKind, resId, incidentId);
            boolean hasOtherOpen = otherStatuses.contains("OPEN");
            boolean hasOtherActive = !otherStatuses.isEmpty();

            String finalResStatus;
            boolean remainsBlocked;
            if ("AVAILABLE".equals(target)) {
                if (hasOtherActive) {
                    finalResStatus = hasOtherOpen ? "UNAVAILABLE" : "RECOVERY_PENDING";
                    remainsBlocked = true;
                } else {
                    finalResStatus = "AVAILABLE";
                    remainsBlocked = false;
                }
            } else {
                finalResStatus = hasOtherOpen ? "UNAVAILABLE" : "RECOVERY_PENDING";
                remainsBlocked = true;
            }

            Instant now = CanonicalHoldPlan.truncateToMicros(
                jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
            var nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

            long nextFactVer = curFactVer + 1;
            long nextResVer = curResVer + 1;
            jdbc.update("UPDATE " + resTable + " SET operating_status = ?, version = ? WHERE tenant_id = ? AND id = ?",
                finalResStatus, nextResVer, tenantId, resId);
            jdbc.update("UPDATE incident SET status = ?, fact_version = ?, updated_at = ? WHERE tenant_id = ? AND id = ?",
                nextIncStatus, nextFactVer, nowOdt, tenantId, incidentId);
            if (faultHook != null) faultHook.check(FaultPoint.AFTER_RECOVERY_UPDATE);

            UUID groupId = resolveCanonicalGroupLocked(jdbc, tenantId, (UUID) inc.get("group_id"));
            long groupGen = jdbc.queryForObject("""
                UPDATE incident_group
                SET status = 'OPEN', generation = generation + 1, input_digest = NULL, status_reason = NULL, updated_at = ?
                WHERE tenant_id = ? AND id = ?
                RETURNING generation
                """, Long.class, nowOdt, tenantId, groupId);

            jdbc.update("""
                UPDATE recovery_work
                SET target_generation = ?, state = 'READY', lease_until = NULL, attempt_count = 0,
                    next_attempt_at = ?, cursor_task_id = NULL, pages_written = 0, last_error = NULL, updated_at = ?
                WHERE tenant_id = ? AND group_id = ?
                """, groupGen, nowOdt, nowOdt, tenantId, groupId);

            jdbc.update("""
                INSERT INTO incident_event_log(tenant_id, id, incident_id, event_kind, actor_principal_id, reason, metadata, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?)
                """, tenantId, UUID.randomUUID(), incidentId, logKind, actor.id(), cmd.reason(),
                serialize(Map.of("targetStatus", target, "finalResourceStatus", finalResStatus, "remainsBlocked", remainsBlocked)), nowOdt);

            outbox.append(tenantId.toString(),
                HoldEventEnvelope.incidentChangedEventId(tenantId, groupId, groupGen, logKind),
                HoldEventEnvelope.incidentChanged(tenantId, incidentId, groupId, nextFactVer, groupGen, logKind, now));

            var res = new RecoverResult(200, incidentId, groupId, nextIncStatus, nextFactVer, groupGen,
                resKind, resId, finalResStatus, nextResVer, remainsBlocked);
            jdbc.update("""
                INSERT INTO incident_receipt(tenant_id, operation_type, idempotency_key, actor_principal_id, payload_hash, http_status, response_body)
                VALUES (?, 'RECOVER_RESOURCE', ?, ?, ?, 200, ?::jsonb)
                """, tenantId, cmd.idempotencyKey(), actor.id(), payloadHash, serialize(res));
            return res;
        });
    }

    public IncidentListPage listIncidents(Actor actor, UUID tenantId, String statusFilter,
                                          Instant cursorReportedAt, UUID cursorId, int limit) {
        int lim = Math.max(1, Math.min(50, limit));
        if ((cursorReportedAt == null) != (cursorId == null)) {
            throw new IncidentException(400, "INVALID_CURSOR", "cursorReportedAt and cursorId must be provided together");
        }
        return identity.withOperatorTransaction(actor, tenantId, ctx -> {
            JdbcTemplate jdbc = ctx.jdbc();
            var sql = new StringBuilder("""
                SELECT i.id, i.group_id, i.department_id, i.kind, i.status, i.fact_version,
                       g.generation, g.status AS group_status,
                       i.resource_kind, i.resource_id, i.source_task_id, i.reported_source,
                       i.reason, i.effective_from, i.effective_to, i.reported_at
                FROM incident i
                JOIN incident_group g ON (g.tenant_id, g.id) = (i.tenant_id, i.group_id)
                WHERE i.tenant_id = ? AND i.department_id = ?
                """);
            var args = new ArrayList<Object>();
            args.add(tenantId);
            args.add(ctx.departmentId());
            if (statusFilter != null && !statusFilter.isBlank()) {
                sql.append(" AND i.status = ?");
                args.add(statusFilter.trim().toUpperCase(Locale.ROOT));
            }
            if (cursorReportedAt != null && cursorId != null) {
                var cOdt = OffsetDateTime.ofInstant(CanonicalHoldPlan.truncateToMicros(cursorReportedAt), ZoneOffset.UTC);
                sql.append(" AND (i.reported_at < ? OR (i.reported_at = ? AND i.id::text < ?))");
                args.add(cOdt);
                args.add(cOdt);
                args.add(cursorId.toString());
            }
            sql.append(" ORDER BY i.reported_at DESC, i.id::text DESC LIMIT ?");
            args.add(lim + 1);

            var rows = jdbc.queryForList(sql.toString(), args.toArray());
            boolean hasMore = rows.size() > lim;
            var page = hasMore ? rows.subList(0, lim) : rows;
            var items = page.stream().map(r -> new IncidentSummary(
                (UUID) r.get("id"), (UUID) r.get("group_id"), (UUID) r.get("department_id"),
                (String) r.get("kind"), (String) r.get("status"), ((Number) r.get("fact_version")).longValue(),
                ((Number) r.get("generation")).longValue(), (String) r.get("group_status"),
                (String) r.get("resource_kind"), (UUID) r.get("resource_id"), (UUID) r.get("source_task_id"),
                (String) r.get("reported_source"), (String) r.get("reason"),
                ts(r.get("effective_from")), ts(r.get("effective_to")), ts(r.get("reported_at"))
            )).toList();
            Instant nextRep = hasMore ? items.getLast().reportedAt() : null;
            UUID nextId = hasMore ? items.getLast().incidentId() : null;
            return new IncidentListPage(items, hasMore, nextRep, nextId);
        });
    }

    public IncidentDetail getIncidentDetail(Actor actor, UUID tenantId, UUID incidentId,
                                            String impactClassFilter, UUID cursorTaskId, int impactLimit) {
        int lim = Math.max(1, Math.min(50, impactLimit));
        return identity.withOperatorTransaction(actor, tenantId, ctx -> {
            JdbcTemplate jdbc = ctx.jdbc();
            var incRows = jdbc.queryForList("""
                SELECT id, group_id, department_id, kind, status, fact_version,
                       resource_kind, resource_id, source_task_id, reported_source,
                       reason, effective_from, effective_to, reported_at
                FROM incident WHERE tenant_id = ? AND id = ?
                """, tenantId, incidentId);
            if (incRows.isEmpty()) throw new IncidentException(404, "INCIDENT_NOT_FOUND", "Incident not found");
            var inc = incRows.getFirst();
            if (!ctx.departmentId().equals(inc.get("department_id"))) {
                throw new IncidentException(403, "CROSS_DEPARTMENT_DENIED", "Incident belongs to another department");
            }

            UUID origGroupId = (UUID) inc.get("group_id");
            UUID canonGroupId = resolveCanonicalGroupRead(jdbc, tenantId, origGroupId);
            var gRow = jdbc.queryForMap("""
                SELECT status, generation, input_digest, input_snapshot::text AS snap, status_reason
                FROM incident_group WHERE tenant_id = ? AND id = ?
                """, tenantId, canonGroupId);
            String gStatus = (String) gRow.get("status");
            long gGen = ((Number) gRow.get("generation")).longValue();
            String digest = (String) gRow.get("input_digest");
            String snapText = (String) gRow.get("snap");
            String gReason = (String) gRow.get("status_reason");

            var wRows = jdbc.queryForList(
                "SELECT state, attempt_count FROM recovery_work WHERE tenant_id = ? AND group_id = ?",
                tenantId, canonGroupId);
            String workState = wRows.isEmpty() ? "NONE" : (String) wRows.getFirst().get("state");
            int workAttempts = wRows.isEmpty() ? 0 : ((Number) wRows.getFirst().get("attempt_count")).intValue();

            // Live resource status/version
            String resKind = (String) inc.get("resource_kind");
            UUID resId = (UUID) inc.get("resource_id");
            String resStatus = null;
            Long resVer = null;
            if (resKind != null && resId != null) {
                String resTable = "EQUIPMENT".equals(resKind) ? "equipment" : "staff_resource";
                var rRows = jdbc.queryForList(
                    "SELECT operating_status, version FROM " + resTable + " WHERE tenant_id = ? AND id = ?",
                    tenantId, resId);
                if (!rRows.isEmpty()) {
                    resStatus = (String) rRows.getFirst().get("operating_status");
                    resVer = ((Number) rRows.getFirst().get("version")).longValue();
                }
            }

            // Member incidents of canonical group (scoped to operator's department for non-leakage)
            var members = jdbc.queryForList(
                "SELECT id FROM incident WHERE tenant_id = ? AND group_id = ? ORDER BY id::text ASC",
                UUID.class, tenantId, canonGroupId);

            // Cross-dept flag (without leaking out-of-scope patient/task records!)
            Integer crossDeptCnt = jdbc.queryForObject("""
                SELECT count(*) FROM incident_impact
                WHERE tenant_id = ? AND group_id = ? AND generation = ? AND department_id <> ?
                """, Integer.class, tenantId, canonGroupId, gGen, ctx.departmentId());
            boolean hasCrossDept = crossDeptCnt != null && crossDeptCnt > 0;

            // Counts within operator's department
            var cntRows = jdbc.queryForList("""
                SELECT impact_class, count(*) AS cnt FROM incident_impact
                WHERE tenant_id = ? AND group_id = ? AND generation = ? AND department_id = ?
                GROUP BY impact_class
                """, tenantId, canonGroupId, gGen, ctx.departmentId());
            int dCnt = 0, hCnt = 0, pCnt = 0;
            for (var c : cntRows) {
                int v = ((Number) c.get("cnt")).intValue();
                switch ((String) c.get("impact_class")) {
                    case "DIRECT" -> dCnt = v;
                    case "DEPENDENCY" -> hCnt = v;
                    case "POTENTIAL_BLOCKER" -> pCnt = v;
                    default -> {}
                }
            }

            // Never leak half-written ANALYZING pages: expose impacts only for finalized INPUT_READY / TRUNCATED generations!
            boolean exposeImpacts = "INPUT_READY".equals(gStatus) || "TRUNCATED".equals(gStatus);
            List<ImpactItemView> impacts = List.of();
            boolean impHasMore = false;
            UUID nextCursor = null;
            if (exposeImpacts) {
                var impSql = new StringBuilder("""
                    SELECT task_id, appointment_id, department_id, impact_class, hop_depth,
                           earliest_start, latest_start, reasons::text AS reasons
                    FROM incident_impact
                    WHERE tenant_id = ? AND group_id = ? AND generation = ? AND department_id = ?
                    """);
                var impArgs = new ArrayList<Object>();
                impArgs.add(tenantId);
                impArgs.add(canonGroupId);
                impArgs.add(gGen);
                impArgs.add(ctx.departmentId());
                if (impactClassFilter != null && !impactClassFilter.isBlank()) {
                    impSql.append(" AND impact_class = ?");
                    impArgs.add(impactClassFilter.trim().toUpperCase(Locale.ROOT));
                }
                if (cursorTaskId != null) {
                    impSql.append(" AND task_id::text > ?");
                    impArgs.add(cursorTaskId.toString());
                }
                impSql.append(" ORDER BY task_id::text ASC LIMIT ?");
                impArgs.add(lim + 1);

                var impRows = jdbc.queryForList(impSql.toString(), impArgs.toArray());
                impHasMore = impRows.size() > lim;
                var impPage = impHasMore ? impRows.subList(0, lim) : impRows;
                impacts = impPage.stream().map(r -> new ImpactItemView(
                    (UUID) r.get("task_id"), (UUID) r.get("appointment_id"), (UUID) r.get("department_id"),
                    (String) r.get("impact_class"), ((Number) r.get("hop_depth")).intValue(),
                    ts(r.get("earliest_start")), ts(r.get("latest_start")),
                    parseStringList((String) r.get("reasons"))
                )).toList();
                nextCursor = impHasMore ? impacts.getLast().taskId() : null;
            }

            boolean stale = isInputSnapshotStaleInTx(jdbc, tenantId, gStatus, snapText);
            UUID latestJobId = jdbc.query("""
                SELECT id FROM recovery_solve_job
                WHERE tenant_id = ? AND group_id = ? AND generation = ?
                ORDER BY created_at DESC LIMIT 1
                """, rs -> rs.next() ? rs.getObject(1, UUID.class) : null, tenantId, canonGroupId, gGen);

            return new IncidentDetail(
                incidentId, origGroupId, canonGroupId, (UUID) inc.get("department_id"),
                (String) inc.get("kind"), (String) inc.get("status"),
                ((Number) inc.get("fact_version")).longValue(), gGen, gStatus, gReason,
                digest, stale, workState, workAttempts,
                resKind, resId, resStatus, resVer, (UUID) inc.get("source_task_id"),
                (String) inc.get("reported_source"), (String) inc.get("reason"),
                ts(inc.get("effective_from")), ts(inc.get("effective_to")), ts(inc.get("reported_at")),
                members, hasCrossDept, dCnt, hCnt, pCnt, impacts, impHasMore, nextCursor, latestJobId);
        });
    }

    /** Strict proofFormat=2 gate for recovery_solve_job snapshots (§11.2 & §12.2). */
    public static boolean isRecoveryJobSnapshotStaleInTx(JdbcTemplate jdbc, UUID tenantId, String snapText) {
        if (snapText == null || snapText.isBlank()) return true;
        try {
            JsonNode root = MAPPER.readTree(snapText);
            if (root.path("proofFormat").asInt(0) < 2) return true;
            if (!root.has("incidentVersions") || !root.has("resourceVersions")
                || !root.has("appointmentVersions") || !root.has("taskVersions")
                || !root.has("occupancyDayVersions") || !root.has("usageSubjectVersions")
                || !root.has("stockBalanceVersions") || !root.has("quotaBalanceVersions")) {
                return true;
            }
            return isVersionSnapshotStaleInTx(jdbc, tenantId, snapText);
        } catch (Exception ex) {
            return true;
        }
    }

    /** Public helper shared with RecoveryPlanService for unified §7 & §12.2 full-version staleness verification. */
    public static boolean isVersionSnapshotStaleInTx(JdbcTemplate jdbc, UUID tenantId, String snapText) {
        if (snapText == null || snapText.isBlank()) return true;
        try {
            JsonNode root = MAPPER.readTree(snapText);
            // 1. Incident fact versions
            var incIt = root.path("incidentVersions").fields();
            while (incIt.hasNext()) {
                var e = incIt.next();
                Long live = jdbc.query("SELECT fact_version FROM incident WHERE tenant_id = ? AND id = ?",
                    rs -> rs.next() ? rs.getLong(1) : null, tenantId, UUID.fromString(e.getKey()));
                if (!Objects.equals(live, e.getValue().asLong())) return true;
            }
            // 2. Resource versions (EQUIPMENT / STAFF / ROOM)
            var resIt = root.path("resourceVersions").fields();
            while (resIt.hasNext()) {
                var e = resIt.next();
                String[] p = e.getKey().split(":");
                String tbl = switch (p[0]) {
                    case "EQUIPMENT" -> "equipment";
                    case "STAFF" -> "staff_resource";
                    case "ROOM" -> "exam_room";
                    default -> null;
                };
                if (tbl == null) continue;
                Long live = jdbc.query("SELECT version FROM " + tbl + " WHERE tenant_id = ? AND id = ?",
                    rs -> rs.next() ? rs.getLong(1) : 0L, tenantId, UUID.fromString(p[1]));
                if (!Objects.equals(live, e.getValue().asLong())) return true;
            }
            // 3. Appointment versions
            var apptIt = root.path("appointmentVersions").fields();
            while (apptIt.hasNext()) {
                var e = apptIt.next();
                Long live = jdbc.query("SELECT version FROM appointment WHERE tenant_id = ? AND id = ?",
                    rs -> rs.next() ? rs.getLong(1) : null, tenantId, UUID.fromString(e.getKey()));
                if (!Objects.equals(live, e.getValue().asLong())) return true;
            }
            // 4. Task versions
            var taskIt = root.path("taskVersions").fields();
            while (taskIt.hasNext()) {
                var e = taskIt.next();
                Long live = jdbc.query("SELECT version FROM exam_task WHERE tenant_id = ? AND id = ?",
                    rs -> rs.next() ? rs.getLong(1) : null, tenantId, UUID.fromString(e.getKey()));
                if (!Objects.equals(live, e.getValue().asLong())) return true;
            }
            // 5. Occupancy day versions (UNIT and PATIENT, including absent row 0 -> >0!)
            var occIt = root.path("occupancyDayVersions").fields();
            while (occIt.hasNext()) {
                var e = occIt.next();
                String[] p = e.getKey().split("\\|");
                String subjKind;
                UUID subjId;
                java.time.LocalDate day;
                if (p.length == 3) {
                    subjKind = p[0];
                    subjId = UUID.fromString(p[1]);
                    day = java.time.LocalDate.parse(p[2]);
                } else {
                    subjKind = "UNIT";
                    subjId = UUID.fromString(p[0]);
                    day = java.time.LocalDate.parse(p[1]);
                }
                Long live = jdbc.query("""
                    SELECT version FROM occupancy_day_version
                    WHERE tenant_id = ? AND subject_kind = ? AND subject_id = ? AND utc_day = ?
                    """, rs -> rs.next() ? rs.getLong(1) : 0L, tenantId, subjKind, subjId, day);
                if (!Objects.equals(live, e.getValue().asLong())) return true;
            }
            // 6. Usage subject versions (UNIT and PATIENT, including absent row 0 -> >0!)
            var usgIt = root.path("usageSubjectVersions").fields();
            while (usgIt.hasNext()) {
                var e = usgIt.next();
                String[] p = e.getKey().split(":");
                Long live = jdbc.query("""
                    SELECT version FROM usage_subject_version
                    WHERE tenant_id = ? AND subject_kind = ? AND subject_id = ?
                    """, rs -> rs.next() ? rs.getLong(1) : 0L, tenantId, p[0], UUID.fromString(p[1]));
                if (!Objects.equals(live, e.getValue().asLong())) return true;
            }
            // 7. Stock balance versions (V40 key: tenant_id, consumable_id)
            var stkIt = root.path("stockBalanceVersions").fields();
            while (stkIt.hasNext()) {
                var e = stkIt.next();
                Long live = jdbc.query("SELECT version FROM stock_balance WHERE tenant_id = ? AND consumable_id = ?",
                    rs -> rs.next() ? rs.getLong(1) : null, tenantId, UUID.fromString(e.getKey()));
                if (!Objects.equals(live, e.getValue().asLong())) return true;
            }
            // 8. Quota balance versions (V40 key: tenant_id, bucket_id!)
            var qIt = root.path("quotaBalanceVersions").fields();
            while (qIt.hasNext()) {
                var e = qIt.next();
                Long live = jdbc.query("SELECT version FROM quota_balance WHERE tenant_id = ? AND bucket_id = ?",
                    rs -> rs.next() ? rs.getLong(1) : null, tenantId, UUID.fromString(e.getKey()));
                if (!Objects.equals(live, e.getValue().asLong())) return true;
            }
            // 9. Optional consumable & quota definition versions
            var cDefIt = root.path("consumableVersions").fields();
            while (cDefIt.hasNext()) {
                var e = cDefIt.next();
                Long live = jdbc.query("SELECT version FROM consumable_resource WHERE tenant_id = ? AND id = ?",
                    rs -> rs.next() ? rs.getLong(1) : null, tenantId, UUID.fromString(e.getKey()));
                if (!Objects.equals(live, e.getValue().asLong())) return true;
            }
            var qDefIt = root.path("quotaDefinitionVersions").fields();
            while (qDefIt.hasNext()) {
                var e = qDefIt.next();
                Long live = jdbc.query("SELECT version FROM resource_quota_bucket WHERE tenant_id = ? AND id = ?",
                    rs -> rs.next() ? rs.getLong(1) : null, tenantId, UUID.fromString(e.getKey()));
                if (!Objects.equals(live, e.getValue().asLong())) return true;
            }
            // 10. Active WAITLIST_DELTA / unconfirmed Hold guard count+digest check when recorded in v2 proof
            if (root.has("guardProjection") && root.path("guardProjection").isObject()) {
                JsonNode gp = root.path("guardProjection");
                Instant winStart = Instant.parse(gp.path("windowStart").asText());
                Instant winEnd = Instant.parse(gp.path("windowEnd").asText());
                String expectedDigest = gp.path("digest").asText();
                var subjIds = new ArrayList<UUID>();
                for (JsonNode s : gp.path("subjectIds")) subjIds.add(UUID.fromString(s.asText()));
                if (!subjIds.isEmpty()) {
                    String liveDigest = computeGuardProjectionDigest(jdbc, tenantId, subjIds, winStart, winEnd);
                    if (!Objects.equals(expectedDigest, liveDigest)) return true;
                }
            }
            return false;
        } catch (Exception ex) {
            return true;
        }
    }

    public static String computeGuardProjectionDigest(JdbcTemplate jdbc, UUID tenantId, List<UUID> subjectIds,
                                                      Instant winStart, Instant winEnd) {
        if (subjectIds == null || subjectIds.isEmpty()) return CanonicalHoldPlan.sha256Hex("GUARD_EMPTY");
        UUID[] arr = subjectIds.stream().distinct().sorted(Comparator.comparing(UUID::toString)).toArray(UUID[]::new);
        var sOdt = OffsetDateTime.ofInstant(winStart, ZoneOffset.UTC);
        var eOdt = OffsetDateTime.ofInstant(winEnd, ZoneOffset.UTC);
        var rows = jdbc.query(con -> {
            var ps = con.prepareStatement("""
                SELECT source_kind, subject_kind, subject_id, hold_id, item_id, offer_id, lower(span), upper(span)
                FROM booking_span_guard
                WHERE tenant_id = ? AND subject_id = ANY(?)
                  AND span && tstzrange(?, ?, '[)')
                ORDER BY source_kind, subject_kind, subject_id::text, lower(span), upper(span),
                         COALESCE(hold_id, offer_id)::text, COALESCE(item_id, '00000000-0000-0000-0000-000000000000'::uuid)::text
                """);
            ps.setObject(1, tenantId);
            ps.setArray(2, con.createArrayOf("uuid", arr));
            ps.setObject(3, sOdt);
            ps.setObject(4, eOdt);
            return ps;
        }, (rs, n) -> rs.getString(1) + "|" + rs.getString(2) + "|" + rs.getString(3) + "|"
            + rs.getString(4) + "|" + rs.getString(5) + "|" + rs.getString(6) + "|"
            + rs.getObject(7, OffsetDateTime.class).toInstant() + "|"
            + rs.getObject(8, OffsetDateTime.class).toInstant());
        var sb = new StringBuilder("GUARD_V2:");
        for (String r : rows) sb.append(r).append(';');
        return CanonicalHoldPlan.sha256Hex(sb.toString());
    }

    private boolean isInputSnapshotStaleInTx(JdbcTemplate jdbc, UUID tenantId, String groupStatus, String snapText) {
        if (!"INPUT_READY".equals(groupStatus) && !"TRUNCATED".equals(groupStatus)) return false;
        return isVersionSnapshotStaleInTx(jdbc, tenantId, snapText);
    }

    private <T> T checkActorBoundReceipt(JdbcTemplate jdbc, UUID tenantId, String opType, UUID idemKey,
                                         UUID actorPrincipalId, String payloadHash, Class<T> cls) {
        var rows = jdbc.queryForList("""
            SELECT actor_principal_id, payload_hash, response_body::text AS body
            FROM incident_receipt
            WHERE tenant_id = ? AND operation_type = ? AND idempotency_key = ?
            """, tenantId, opType, idemKey);
        if (rows.isEmpty()) return null;
        var rec = rows.getFirst();
        UUID ownerId = (UUID) rec.get("actor_principal_id");
        if (ownerId == null) {
            throw new IncidentException(409, "LEGACY_RECEIPT_ACTOR_UNVERIFIED",
                "Legacy receipt has no recorded actor; query current incident state instead of replaying");
        }
        if (!actorPrincipalId.equals(ownerId)) {
            throw new IncidentException(409, "IDEMPOTENCY_KEY_OWNED_BY_OTHER",
                "Idempotency-Key is already bound to another principal");
        }
        if (!payloadHash.equals(rec.get("payload_hash"))) {
            throw new IncidentException(409, "IDEMPOTENCY_CONFLICT",
                "Idempotency-Key reused with different payload");
        }
        return deserialize((String) rec.get("body"), cls);
    }

    private boolean isStaffAssignedToResourceInTx(JdbcTemplate jdbc, UUID tenantId, UUID staffResId, String resKind, UUID resId) {
        Integer cnt = jdbc.queryForObject("""
            SELECT count(*)
            FROM exam_task t
            JOIN resource_allocation rs ON (rs.tenant_id, rs.hold_id, rs.item_id) = (t.tenant_id, t.hold_id, t.item_id)
            JOIN resource_allocation re ON (re.tenant_id, re.hold_id, re.item_id) = (t.tenant_id, t.hold_id, t.item_id)
            WHERE t.tenant_id = ? AND t.status IN ('WAITING', 'IN_SERVICE')
              AND rs.resource_kind = 'STAFF' AND rs.parent_id = ?
              AND re.resource_kind = ? AND re.parent_id = ?
            """, Integer.class, tenantId, staffResId, resKind, resId);
        return cnt != null && cnt > 0;
    }

    private UUID resolveCanonicalGroupLocked(JdbcTemplate jdbc, UUID tenantId, UUID startGroupId) {
        UUID cur = startGroupId;
        for (int hops = 0; hops < 16; hops++) {
            var row = jdbc.queryForMap(
                "SELECT superseded_by_group_id FROM incident_group WHERE tenant_id = ? AND id = ? FOR UPDATE",
                tenantId, cur);
            UUID next = (UUID) row.get("superseded_by_group_id");
            if (next == null) return cur;
            cur = next;
        }
        return cur;
    }

    private UUID resolveCanonicalGroupRead(JdbcTemplate jdbc, UUID tenantId, UUID startGroupId) {
        UUID cur = startGroupId;
        for (int hops = 0; hops < 16; hops++) {
            var row = jdbc.queryForMap(
                "SELECT superseded_by_group_id FROM incident_group WHERE tenant_id = ? AND id = ?",
                tenantId, cur);
            UUID next = (UUID) row.get("superseded_by_group_id");
            if (next == null) return cur;
            cur = next;
        }
        return cur;
    }

    private static Instant ts(Object val) {
        return val == null ? null : ((Timestamp) val).toInstant();
    }

    private static List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            JsonNode n = MAPPER.readTree(json);
            if (!n.isArray()) return List.of();
            var out = new ArrayList<String>(n.size());
            for (JsonNode x : n) out.add(x.asText());
            return List.copyOf(out);
        } catch (Exception e) {
            return List.of();
        }
    }

    private static String serialize(Object obj) {
        try { return MAPPER.writeValueAsString(obj); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static <T> T deserialize(String json, Class<T> cls) {
        try { return MAPPER.readValue(json, cls); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static String hashStrings(String... parts) {
        var sb = new StringBuilder();
        for (String p : parts) {
            String v = p == null ? "<null>" : p;
            sb.append(v.length()).append(':').append(v).append('|');
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            var hex = new StringBuilder(64);
            for (byte b : d) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
