package com.medslot.infrastructure.incident;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.medslot.infrastructure.booking.CanonicalHoldPlan;
import com.medslot.infrastructure.booking.HoldEventEnvelope;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.incident.IncidentService.IncidentException;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * D-M07-03B §21.2 & §21.3: Incident-scoped manual recovery cases, append-only case actions,
 * unattended expired review fallback sweep, and explicit per-incident resolution.
 */
public final class RecoveryCaseService {

    public record CaseActionCommand(
        String action,
        long expectedVersion,
        UUID targetPrincipalId,
        String resolutionType,
        UUID resolutionRefId,
        String note
    ) {}

    public record ResolveIncidentCommand(
        long expectedFactVersion,
        long expectedGeneration
    ) {}

    public record RecoveryCaseSummary(
        UUID caseId,
        UUID incidentId,
        long incidentFactVersion,
        UUID groupId,
        long generation,
        UUID taskId,
        UUID appointmentId,
        String triggerReason,
        String status,
        UUID assignedToPrincipalId,
        UUID acceptedByPrincipalId,
        Instant acceptedAt,
        String resolutionType,
        long version,
        Instant createdAt
    ) {}

    public record RecoveryCaseListPage(
        List<RecoveryCaseSummary> items,
        Instant nextCursorCreatedAt,
        UUID nextCursorId,
        boolean hasMore
    ) {}

    public record CaseActionHistoryView(
        String action,
        UUID principalId,
        UUID targetPrincipalId,
        String note,
        long versionBefore,
        long versionAfter,
        Instant createdAt
    ) {}

    public record RecoveryCaseDetail(
        RecoveryCaseSummary summary,
        UUID sourceJobId,
        UUID sourcePlanId,
        UUID sourceReviewId,
        UUID closedByPrincipalId,
        Instant closedAt,
        UUID resolutionRefId,
        String resolutionNote,
        List<CaseActionHistoryView> actions
    ) {}

    public record CaseActionResult(
        int httpStatus,
        UUID caseId,
        String status,
        long version,
        UUID assignedToPrincipalId,
        UUID acceptedByPrincipalId,
        String resolutionType,
        UUID replanJobId
    ) {}

    public record ResolveIncidentResult(
        int httpStatus,
        UUID incidentId,
        String status,
        long factVersion,
        int requiredTaskCount,
        int resolvedTaskCount,
        int acceptedHandoffCount,
        Instant resolvedAt
    ) {}

    private final DataSource dataSource;
    private final JdbcTemplate jdbc;
    private final IdentityService identity;
    private final TransactionalOutbox outbox;
    private final ObjectMapper mapper;

    public RecoveryCaseService(DataSource dataSource, IdentityService identity, TransactionalOutbox outbox) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.jdbc = new JdbcTemplate(dataSource);
        this.identity = Objects.requireNonNull(identity);
        this.outbox = Objects.requireNonNull(outbox);
        this.mapper = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    /**
     * Idempotently opens a manual recovery case for (incident, optional task) inside the caller's tx.
     * Respects ux_recovery_case_active partial unique index so duplicate triggers never spawn duplicate open cases.
     */
    public static void openManualCaseInTx(
        JdbcTemplate tx, UUID tenantId, UUID incidentId, long factVersion,
        UUID groupId, long generation, UUID departmentId,
        UUID taskId, UUID appointmentId, String triggerReason,
        UUID sourceJobId, UUID sourcePlanId, UUID sourceReviewId
    ) {
        UUID caseId = UUID.randomUUID();
        tx.update("""
            INSERT INTO recovery_case(
                tenant_id, id, incident_id, incident_fact_version, group_id, generation,
                department_id, task_id, appointment_id, trigger_reason,
                source_job_id, source_plan_id, source_review_id, status, version
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'OPEN', 1)
            ON CONFLICT DO NOTHING
            """,
            tenantId, caseId, incidentId, factVersion, groupId, generation,
            departmentId, taskId, appointmentId, triggerReason,
            sourceJobId, sourcePlanId, sourceReviewId);
    }

    /**
     * Opens manual recovery cases for all impacted tasks of an incident group when a review terminates
     * without commit (REJECTED, DECLINED, REVOKED, EXPIRED) or a solve job ends in MANUAL_REQUIRED / UNKNOWN.
     */
    public static void openManualCasesForGroupInTx(
        JdbcTemplate tx, UUID tenantId, UUID groupId, long generation,
        String triggerReason, UUID sourceJobId, UUID sourcePlanId, UUID sourceReviewId
    ) {
        UUID canonGroupId = resolveCanonicalGroupInTx(tx, tenantId, groupId);
        List<UUID> familyIds = loadGroupFamilyIdsInTx(tx, tenantId, canonGroupId);
        UUID[] familyArr = familyIds.toArray(UUID[]::new);
        List<Map<String, Object>> incRows = tx.queryForList("""
            SELECT id, fact_version, department_id, reported_at, kind, resource_id, source_task_id
            FROM incident
            WHERE tenant_id = ? AND group_id = ANY(?) AND status <> 'RESOLVED'
            ORDER BY id ASC
            """, tenantId, familyArr);
        for (var inc : incRows) {
            UUID incId = (UUID) inc.get("id");
            long factVer = ((Number) inc.get("fact_version")).longValue();
            UUID deptId = (UUID) inc.get("department_id");
            Instant incReportedAt = ts(inc.get("reported_at"));
            List<Map<String, Object>> impacts = tx.queryForList("""
                SELECT DISTINCT task_id, appointment_id, department_id
                FROM incident_impact
                WHERE tenant_id = ? AND group_id = ANY(?) AND generation <= ?
                  AND impact_class IN ('DIRECT', 'DEPENDENCY')
                ORDER BY task_id ASC
                """, tenantId, familyArr, generation);
            if (impacts.isEmpty()) {
                openManualCaseInTx(tx, tenantId, incId, factVer, canonGroupId, generation, deptId,
                    null, null, triggerReason, sourceJobId, sourcePlanId, sourceReviewId);
            } else {
                for (var imp : impacts) {
                    UUID impDeptId = (UUID) imp.get("department_id");
                    if (impDeptId != null && !deptId.equals(impDeptId)) {
                        continue; // Never open cross-department task case under another department's incident
                    }
                    UUID taskId = (UUID) imp.get("task_id");
                    if (isTaskResolvedInTx(tx, tenantId, incId, canonGroupId, familyArr, generation, incReportedAt, taskId)) {
                        continue; // Already COMPLETED, CANCELLED, or verified resolved for this incident
                    }
                    openManualCaseInTx(tx, tenantId, incId, factVer, canonGroupId, generation, deptId,
                        taskId, (UUID) imp.get("appointment_id"),
                        triggerReason, sourceJobId, sourcePlanId, sourceReviewId);
                }
            }
        }
    }

    /**
     * PG fallback sweep for unattended expired reviews (§26.3):
     * Processes up to 32 expired active reviews (each in its own atomic root transaction: lock review FOR UPDATE,
     * expire review + pending consents + open manual cases atomically), and compensates up to 32 already-terminal
     * reviews that are missing manual cases.
     */
    public int sweepUnattendedExpiredReviews() {
        int processed = 0;
        List<Map<String, Object>> candidates = jdbc.queryForList("""
            SELECT tenant_id, id
            FROM recovery_review
            WHERE status IN ('SUBMITTED', 'AWAITING_PATIENTS', 'AUTHORIZED_PENDING_COMMIT')
              AND expires_at <= clock_timestamp()
            ORDER BY expires_at ASC, id ASC
            LIMIT 32
            """);
        for (var cand : candidates) {
            UUID tid = (UUID) cand.get("tenant_id");
            UUID rid = (UUID) cand.get("id");
            Boolean closed = identity.withSystemTenantTransaction(tid, tx -> {
                var locked = tx.queryForList("""
                    SELECT id, group_id, generation, job_id, plan_id, status, expires_at
                    FROM recovery_review
                    WHERE tenant_id = ? AND id = ?
                    FOR UPDATE
                    """, tid, rid);
                if (locked.isEmpty()) return false;
                var r = locked.getFirst();
                String st = (String) r.get("status");
                if (!("SUBMITTED".equals(st) || "AWAITING_PATIENTS".equals(st) || "AUTHORIZED_PENDING_COMMIT".equals(st))) {
                    return false;
                }
                Instant now = dbNowMicros(tx);
                Instant exp = ts(r.get("expires_at"));
                if (exp != null && now.isBefore(exp)) {
                    return false;
                }
                OffsetDateTime nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
                tx.update("""
                    UPDATE recovery_review
                    SET status = 'EXPIRED', reason_code = 'EXPIRED_SWEEP', closed_at = ?,
                        version = version + 1, updated_at = ?
                    WHERE tenant_id = ? AND id = ?
                    """, nowOdt, nowOdt, tid, rid);
                tx.update("""
                    UPDATE recovery_consent SET decision = 'EXPIRED', updated_at = ?
                    WHERE tenant_id = ? AND review_id = ? AND decision = 'PENDING'
                    """, nowOdt, tid, rid);
                openManualCasesForGroupInTx(tx, tid, (UUID) r.get("group_id"),
                    ((Number) r.get("generation")).longValue(), "REVIEW_EXPIRED",
                    (UUID) r.get("job_id"), (UUID) r.get("plan_id"), rid);
                return true;
            });
            if (Boolean.TRUE.equals(closed)) {
                processed++;
            }
        }

        // Compensation pass: terminal non-committed reviews missing recovery_case rows
        List<Map<String, Object>> missingCases = jdbc.queryForList("""
            SELECT r.tenant_id, r.id
            FROM recovery_review r
            WHERE r.status IN ('EXPIRED', 'REJECTED', 'DECLINED', 'REVOKED')
              AND NOT EXISTS (
                  SELECT 1 FROM recovery_case rc
                  WHERE rc.tenant_id = r.tenant_id AND rc.source_review_id = r.id
              )
              AND EXISTS (
                  SELECT 1 FROM incident i
                  WHERE i.tenant_id = r.tenant_id AND i.group_id = r.group_id AND i.status <> 'RESOLVED'
              )
            ORDER BY r.updated_at ASC, r.id ASC
            LIMIT 32
            """);
        for (var mc : missingCases) {
            UUID tid = (UUID) mc.get("tenant_id");
            UUID rid = (UUID) mc.get("id");
            identity.withSystemTenantTransaction(tid, tx -> {
                var locked = tx.queryForList("""
                    SELECT id, group_id, generation, job_id, plan_id, status
                    FROM recovery_review
                    WHERE tenant_id = ? AND id = ?
                    FOR SHARE
                    """, tid, rid);
                if (locked.isEmpty()) return null;
                var r = locked.getFirst();
                openManualCasesForGroupInTx(tx, tid, (UUID) r.get("group_id"),
                    ((Number) r.get("generation")).longValue(), "REVIEW_" + r.get("status"),
                    (UUID) r.get("job_id"), (UUID) r.get("plan_id"), rid);
                return null;
            });
        }
        return processed;
    }

    public RecoveryCaseListPage listCases(Actor actor, UUID tenantId, UUID incidentIdFilter, String statusFilter,
                                          Instant cursorCreatedAt, UUID cursorId, int limit) {
        if ((cursorCreatedAt == null) != (cursorId == null)) {
            throw new IncidentException(400, "INVALID_CURSOR", "cursorCreatedAt and cursorId must both be present or absent");
        }
        int bounded = Math.max(1, Math.min(limit <= 0 ? 20 : limit, 50));
        return identity.withOperatorTransaction(actor, tenantId, ctx -> {
            JdbcTemplate tx = ctx.jdbc();
            StringBuilder sql = new StringBuilder("""
                SELECT * FROM recovery_case
                WHERE tenant_id = ? AND department_id = ?
                """);
            List<Object> params = new ArrayList<>();
            params.add(tenantId);
            params.add(ctx.departmentId());
            if (incidentIdFilter != null) {
                sql.append(" AND incident_id = ?");
                params.add(incidentIdFilter);
            }
            if (statusFilter != null && !statusFilter.isBlank()) {
                sql.append(" AND status = ?");
                params.add(statusFilter.trim().toUpperCase(Locale.ROOT));
            }
            if (cursorCreatedAt != null) {
                sql.append(" AND (created_at, id) < (?, ?)");
                params.add(OffsetDateTime.ofInstant(cursorCreatedAt, ZoneOffset.UTC));
                params.add(cursorId);
            }
            sql.append(" ORDER BY created_at DESC, id DESC LIMIT ?");
            params.add(bounded + 1);

            List<Map<String, Object>> rows = tx.queryForList(sql.toString(), params.toArray());
            boolean hasMore = rows.size() > bounded;
            if (hasMore) rows = rows.subList(0, bounded);
            List<RecoveryCaseSummary> items = rows.stream().map(RecoveryCaseService::toSummary).toList();
            Instant nextTs = hasMore && !items.isEmpty() ? items.getLast().createdAt() : null;
            UUID nextId = hasMore && !items.isEmpty() ? items.getLast().caseId() : null;
            return new RecoveryCaseListPage(items, nextTs, nextId, hasMore);
        });
    }

    public RecoveryCaseDetail getCase(Actor actor, UUID tenantId, UUID caseId) {
        return identity.withOperatorTransaction(actor, tenantId, ctx -> {
            JdbcTemplate tx = ctx.jdbc();
            var rows = tx.queryForList(
                "SELECT * FROM recovery_case WHERE tenant_id = ? AND id = ?",
                tenantId, caseId);
            if (rows.isEmpty()) throw new IncidentException(404, "CASE_NOT_FOUND", "Recovery case not found");
            var c = rows.getFirst();
            if (!ctx.departmentId().equals(c.get("department_id"))) {
                throw new IncidentException(403, "CROSS_DEPARTMENT_DENIED", "Case belongs to another department");
            }
            List<CaseActionHistoryView> actions = tx.query("""
                SELECT action, principal_id, target_principal_id, note, version_before, version_after, created_at
                FROM recovery_case_action
                WHERE tenant_id = ? AND case_id = ?
                ORDER BY created_at ASC
                """, (rs, i) -> new CaseActionHistoryView(
                rs.getString("action"),
                rs.getObject("principal_id", UUID.class),
                rs.getObject("target_principal_id", UUID.class),
                rs.getString("note"),
                rs.getLong("version_before"),
                rs.getLong("version_after"),
                ts(rs.getTimestamp("created_at"))), tenantId, caseId);
            return new RecoveryCaseDetail(
                toSummary(c), (UUID) c.get("source_job_id"), (UUID) c.get("source_plan_id"),
                (UUID) c.get("source_review_id"), (UUID) c.get("closed_by_principal_id"),
                ts(c.get("closed_at")), (UUID) c.get("resolution_ref_id"),
                (String) c.get("resolution_note"), actions);
        });
    }

    public CaseActionResult actOnCase(Actor actor, UUID tenantId, UUID caseId,
                                      UUID idempotencyKey, CaseActionCommand cmd) {
        if (caseId == null || idempotencyKey == null || cmd == null || cmd.action() == null || cmd.expectedVersion() < 1) {
            throw new IncidentException(400, "INVALID_REQUEST",
                "caseId, action, expectedVersion >= 1, and Idempotency-Key are required");
        }
        String action = cmd.action().trim().toUpperCase(Locale.ROOT);
        if (!Set.of("ASSIGN", "ACCEPT", "NOTE", "REQUEST_REPLAN", "CLOSE").contains(action)) {
            throw new IncidentException(400, "INVALID_ACTION", "Unsupported case action: " + action);
        }
        String reqDigest = sha256("CASE_ACTION", actor.id().toString(), tenantId.toString(), caseId.toString(),
            action, Long.toString(cmd.expectedVersion()), Objects.toString(cmd.targetPrincipalId(), ""),
            Objects.toString(cmd.resolutionType(), ""), Objects.toString(cmd.resolutionRefId(), ""),
            Objects.toString(cmd.note(), ""));

        return identity.withOperatorTransaction(actor, tenantId, ctx -> {
            JdbcTemplate tx = ctx.jdbc();
            var rows = tx.queryForList(
                "SELECT * FROM recovery_case WHERE tenant_id = ? AND id = ? FOR UPDATE",
                tenantId, caseId);
            if (rows.isEmpty()) throw new IncidentException(404, "CASE_NOT_FOUND", "Recovery case not found");
            var c = rows.getFirst();
            UUID deptId = (UUID) c.get("department_id");
            if (!ctx.departmentId().equals(deptId)) {
                throw new IncidentException(403, "CROSS_DEPARTMENT_DENIED", "Case belongs to another department");
            }

            // Actor-bound idempotency check AFTER dept auth
            var recRows = tx.queryForList("""
                SELECT request_digest, response_body::text AS body
                FROM recovery_case_action
                WHERE tenant_id = ? AND principal_id = ? AND case_id = ? AND idempotency_key = ?
                """, tenantId, actor.id(), caseId, idempotencyKey.toString());
            if (!recRows.isEmpty()) {
                if (!reqDigest.equals(recRows.getFirst().get("request_digest"))) {
                    throw new IncidentException(409, "IDEMPOTENCY_CONFLICT", "Idempotency-Key reused with different payload");
                }
                return deserialize((String) recRows.getFirst().get("body"), CaseActionResult.class);
            }

            long curVer = ((Number) c.get("version")).longValue();
            if (curVer != cmd.expectedVersion()) {
                throw new IncidentException(409, "VERSION_CONFLICT",
                    "Expected version " + cmd.expectedVersion() + " but was " + curVer);
            }
            String status = (String) c.get("status");
            if ("CLOSED".equals(status)) {
                throw new IncidentException(409, "CASE_ALREADY_CLOSED", "Recovery case is already CLOSED");
            }

            Instant now = dbNowMicros(tx);
            OffsetDateTime nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
            long nextVer = curVer + 1;
            String nextStatus = status;
            UUID assignedTo = (UUID) c.get("assigned_to_principal_id");
            UUID acceptedBy = (UUID) c.get("accepted_by_principal_id");
            String resType = (String) c.get("resolution_type");
            UUID replanJobId = null;

            switch (action) {
                case "ASSIGN" -> {
                    if (cmd.targetPrincipalId() == null) {
                        throw new IncidentException(400, "TARGET_REQUIRED", "ASSIGN requires targetPrincipalId");
                    }
                    if (!isActiveOperatorInDept(tx, tenantId, cmd.targetPrincipalId(), deptId)) {
                        throw new IncidentException(409, "INVALID_ASSIGNEE",
                            "Assignee must be an active OPERATOR in the same department");
                    }
                    assignedTo = cmd.targetPrincipalId();
                    acceptedBy = null;
                    nextStatus = "ASSIGNED";
                    tx.update("""
                        UPDATE recovery_case
                        SET status = 'ASSIGNED', assigned_to_principal_id = ?, accepted_by_principal_id = NULL,
                            accepted_at = NULL, version = ?, updated_at = ?
                        WHERE tenant_id = ? AND id = ? AND version = ?
                        """, assignedTo, nextVer, nowOdt, tenantId, caseId, curVer);
                }
                case "ACCEPT" -> {
                    if (!"ASSIGNED".equals(status) || assignedTo == null || !actor.id().equals(assignedTo)) {
                        throw new IncidentException(403, "ACCEPT_ASSIGNEE_ONLY",
                            "Only the assigned active OPERATOR may accept this case");
                    }
                    acceptedBy = actor.id();
                    nextStatus = "ACCEPTED";
                    tx.update("""
                        UPDATE recovery_case
                        SET status = 'ACCEPTED', accepted_by_principal_id = ?, accepted_at = ?,
                            version = ?, updated_at = ?
                        WHERE tenant_id = ? AND id = ? AND version = ?
                        """, acceptedBy, nowOdt, nextVer, nowOdt, tenantId, caseId, curVer);
                }
                case "NOTE" -> {
                    tx.update("UPDATE recovery_case SET version = ?, updated_at = ? WHERE tenant_id = ? AND id = ? AND version = ?",
                        nextVer, nowOdt, tenantId, caseId, curVer);
                }
                case "REQUEST_REPLAN" -> {
                    if (!"ACCEPTED".equals(status) || acceptedBy == null || !actor.id().equals(acceptedBy)) {
                        throw new IncidentException(403, "REPLAN_REQUIRES_ACCEPTED_OWNER",
                            "Case must be ACCEPTED by the requesting OPERATOR before requesting replan");
                    }
                    UUID incId = (UUID) c.get("incident_id");
                    var incRow = tx.queryForMap(
                        "SELECT group_id, status FROM incident WHERE tenant_id = ? AND id = ?",
                        tenantId, incId);
                    if ("RESOLVED".equals(incRow.get("status"))) {
                        throw new IncidentException(409, "INCIDENT_ALREADY_RESOLVED", "Cannot replan a resolved incident");
                    }
                    UUID canonGroupId = resolveCanonicalGroupInTx(tx, tenantId, (UUID) incRow.get("group_id"));
                    var gRow = tx.queryForMap("""
                        SELECT status, generation, input_digest FROM incident_group
                        WHERE tenant_id = ? AND id = ? FOR UPDATE
                        """, tenantId, canonGroupId);
                    long liveGen = ((Number) gRow.get("generation")).longValue();
                    String gStatus = (String) gRow.get("status");

                    if ("INPUT_READY".equals(gStatus) || "TRUNCATED".equals(gStatus)) {
                        var activeJobs = tx.queryForList("""
                            SELECT id FROM recovery_solve_job
                            WHERE tenant_id = ? AND group_id = ? AND generation = ?
                              AND state IN ('QUEUED', 'RUNNING')
                            ORDER BY created_at DESC LIMIT 1
                            """, tenantId, canonGroupId, liveGen);
                        if (!activeJobs.isEmpty()) {
                            replanJobId = (UUID) activeJobs.getFirst().get("id");
                        } else {
                            replanJobId = UUID.randomUUID();
                            tx.update("""
                                INSERT INTO recovery_solve_job(
                                    tenant_id, id, group_id, generation, state, input_digest,
                                    policy_version, requested_by_principal_id, trigger_source
                                ) VALUES (?, ?, ?, ?, 'QUEUED', ?, 'D-M07-02-r2', ?, 'MANUAL_OPERATOR')
                                """, tenantId, replanJobId, canonGroupId, liveGen, gRow.get("input_digest"), actor.id());
                            outbox.append(tenantId.toString(),
                                HoldEventEnvelope.recoverySolveQueuedEventId(tenantId, replanJobId),
                                HoldEventEnvelope.recoverySolveQueued(tenantId, replanJobId, canonGroupId, liveGen, now));
                        }
                    } else {
                        // Group input not ready yet — re-arm recovery_work so analyzer rebuilds input
                        tx.update("""
                            UPDATE recovery_work
                            SET state = 'READY', next_attempt_at = ?, updated_at = ?
                            WHERE tenant_id = ? AND group_id = ? AND state IN ('FAILED', 'UNKNOWN', 'DONE')
                            """, nowOdt, nowOdt, tenantId, canonGroupId);
                    }
                    tx.update("UPDATE recovery_case SET version = ?, updated_at = ? WHERE tenant_id = ? AND id = ? AND version = ?",
                        nextVer, nowOdt, tenantId, caseId, curVer);
                }
                case "CLOSE" -> {
                    if (!"ACCEPTED".equals(status) || acceptedBy == null || !actor.id().equals(acceptedBy)) {
                        throw new IncidentException(403, "CLOSE_REQUIRES_ACCEPTED_OWNER",
                            "Case must be ACCEPTED by the closing OPERATOR before closing");
                    }
                    if (cmd.resolutionType() == null || cmd.resolutionType().isBlank()) {
                        throw new IncidentException(400, "RESOLUTION_TYPE_REQUIRED", "CLOSE requires resolutionType");
                    }
                    resType = cmd.resolutionType().trim().toUpperCase(Locale.ROOT);
                    UUID taskId = (UUID) c.get("task_id");
                    UUID incId = (UUID) c.get("incident_id");
                    var incRow = tx.queryForMap(
                        "SELECT group_id, reported_at, kind, resource_id, source_task_id FROM incident WHERE tenant_id = ? AND id = ?",
                        tenantId, incId);
                    UUID canonGroupId = resolveCanonicalGroupInTx(tx, tenantId, (UUID) incRow.get("group_id"));
                    List<UUID> familyIds = loadGroupFamilyIdsInTx(tx, tenantId, canonGroupId);
                    UUID[] familyArr = familyIds.toArray(UUID[]::new);
                    long liveGen = ((Number) tx.queryForObject(
                        "SELECT generation FROM incident_group WHERE tenant_id = ? AND id = ?",
                        Long.class, tenantId, canonGroupId)).longValue();
                    Instant incReportedAt = ts(incRow.get("reported_at"));
                    if (!verifyCloseEvidenceInTx(tx, tenantId, incId, canonGroupId, familyArr, liveGen,
                        incRow, taskId, resType, cmd.resolutionRefId(), incReportedAt)) {
                        throw new IncidentException(409, "UNVERIFIED_RESOLUTION_EVIDENCE",
                            "Cannot close case without verifiable database evidence for " + resType);
                    }
                    nextStatus = "CLOSED";
                    tx.update("""
                        UPDATE recovery_case
                        SET status = 'CLOSED', closed_by_principal_id = ?, closed_at = ?,
                            resolution_type = ?, resolution_ref_id = ?, resolution_note = ?,
                            version = ?, updated_at = ?
                        WHERE tenant_id = ? AND id = ? AND version = ?
                        """, actor.id(), nowOdt, resType, cmd.resolutionRefId(), cmd.note(),
                        nextVer, nowOdt, tenantId, caseId, curVer);
                }
            }

            CaseActionResult res = new CaseActionResult(
                200, caseId, nextStatus, nextVer, assignedTo, acceptedBy, resType, replanJobId);
            tx.update("""
                INSERT INTO recovery_case_action(
                    tenant_id, principal_id, case_id, idempotency_key, action, request_digest,
                    target_principal_id, note, version_before, version_after, http_status, response_body
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 200, ?::jsonb)
                """, tenantId, actor.id(), caseId, idempotencyKey.toString(), action, reqDigest,
                cmd.targetPrincipalId(), cmd.note(), curVer, nextVer, serialize(res));
            return res;
        });
    }

    /**
     * POST /api/tenants/{tenantId}/incidents/{incidentId}/resolve (§21.3):
     * Explicit per-incident resolution. Verifies resource is formally recovered (or overrun task completed),
     * no active solve/review is in flight, and missing = required - (resolved U accepted) is empty.
     * NEVER auto-unblocks equipment or staff!
     */
    public ResolveIncidentResult resolveIncident(Actor actor, UUID tenantId, UUID incidentId,
                                                 UUID idempotencyKey, ResolveIncidentCommand cmd) {
        if (incidentId == null || idempotencyKey == null || cmd == null
            || cmd.expectedFactVersion() < 1 || cmd.expectedGeneration() < 1) {
            throw new IncidentException(400, "INVALID_REQUEST",
                "incidentId, expectedFactVersion >= 1, expectedGeneration >= 1, and Idempotency-Key are required");
        }
        String payloadHash = sha256("RESOLVE_INCIDENT", actor.id().toString(), tenantId.toString(),
            incidentId.toString(), Long.toString(cmd.expectedFactVersion()), Long.toString(cmd.expectedGeneration()));

        return identity.withOperatorTransaction(actor, tenantId, ctx -> {
            JdbcTemplate tx = ctx.jdbc();

            var incRows = tx.queryForList(
                "SELECT * FROM incident WHERE tenant_id = ? AND id = ? FOR UPDATE",
                tenantId, incidentId);
            if (incRows.isEmpty()) throw new IncidentException(404, "INCIDENT_NOT_FOUND", "Incident not found");
            var inc = incRows.getFirst();
            UUID deptId = (UUID) inc.get("department_id");
            if (!ctx.departmentId().equals(deptId)) {
                throw new IncidentException(403, "CROSS_DEPARTMENT_DENIED", "Incident belongs to another department");
            }

            // Actor-bound receipt check AFTER auth
            var recRows = tx.queryForList("""
                SELECT actor_principal_id, payload_hash, response_body::text AS body
                FROM incident_receipt
                WHERE tenant_id = ? AND operation_type = 'RESOLVE_INCIDENT' AND idempotency_key = ?
                """, tenantId, idempotencyKey);
            if (!recRows.isEmpty()) {
                var rec = recRows.getFirst();
                if (!actor.id().equals(rec.get("actor_principal_id"))) {
                    throw new IncidentException(409, "IDEMPOTENCY_KEY_OWNED_BY_OTHER", "Idempotency-Key owned by another principal");
                }
                if (!payloadHash.equals(rec.get("payload_hash"))) {
                    throw new IncidentException(409, "IDEMPOTENCY_CONFLICT", "Idempotency-Key reused with different payload");
                }
                return deserialize((String) rec.get("body"), ResolveIncidentResult.class);
            }

            String incStatus = (String) inc.get("status");
            if ("RESOLVED".equals(incStatus)) {
                throw new IncidentException(409, "INCIDENT_ALREADY_RESOLVED", "Incident is already RESOLVED");
            }
            long liveFactVer = ((Number) inc.get("fact_version")).longValue();
            if (liveFactVer != cmd.expectedFactVersion()) {
                throw new IncidentException(409, "FACT_VERSION_CONFLICT",
                    "Expected factVersion " + cmd.expectedFactVersion() + " but was " + liveFactVer);
            }

            UUID canonGroupId = resolveCanonicalGroupInTx(tx, tenantId, (UUID) inc.get("group_id"));
            var gRow = tx.queryForMap(
                "SELECT status, generation FROM incident_group WHERE tenant_id = ? AND id = ? FOR UPDATE",
                tenantId, canonGroupId);
            long liveGen = ((Number) gRow.get("generation")).longValue();
            if (liveGen != cmd.expectedGeneration()) {
                throw new IncidentException(409, "GENERATION_CONFLICT",
                    "Expected generation " + cmd.expectedGeneration() + " but was " + liveGen);
            }

            // 1. No active solve job or active recovery review may be in flight
            Integer activeJobs = tx.queryForObject("""
                SELECT COUNT(*) FROM recovery_solve_job
                WHERE tenant_id = ? AND group_id = ? AND state IN ('QUEUED', 'RUNNING')
                """, Integer.class, tenantId, canonGroupId);
            if (activeJobs != null && activeJobs > 0) {
                throw new IncidentException(409, "ACTIVE_SOLVE_IN_FLIGHT", "Cannot resolve incident while solve job is active");
            }
            Integer activeReviews = tx.queryForObject("""
                SELECT COUNT(*) FROM recovery_review
                WHERE tenant_id = ? AND group_id = ?
                  AND status IN ('SUBMITTED', 'AWAITING_PATIENTS', 'AUTHORIZED_PENDING_COMMIT')
                """, Integer.class, tenantId, canonGroupId);
            if (activeReviews != null && activeReviews > 0) {
                throw new IncidentException(409, "ACTIVE_REVIEW_IN_FLIGHT", "Cannot resolve incident while recovery review is active");
            }

            // 2. Physical resource must already be formally recovered (AVAILABLE) or overrun source task COMPLETED
            String kind = (String) inc.get("kind");
            if ("EQUIPMENT_FAILURE".equals(kind)) {
                String eqStatus = tx.queryForObject(
                    "SELECT operating_status FROM equipment WHERE tenant_id = ? AND id = ?",
                    String.class, tenantId, inc.get("resource_id"));
                if (!"AVAILABLE".equals(eqStatus)) {
                    throw new IncidentException(409, "RESOURCE_NOT_RECOVERED",
                        "Equipment must be formally recovered to AVAILABLE before incident resolution, found: " + eqStatus);
                }
            } else if ("STAFF_UNAVAILABLE".equals(kind)) {
                String stStatus = tx.queryForObject(
                    "SELECT operating_status FROM staff_resource WHERE tenant_id = ? AND id = ?",
                    String.class, tenantId, inc.get("resource_id"));
                if (!"AVAILABLE".equals(stStatus)) {
                    throw new IncidentException(409, "RESOURCE_NOT_RECOVERED",
                        "Staff resource must be formally recovered to AVAILABLE before incident resolution, found: " + stStatus);
                }
            } else if ("EXAM_OVERRUN".equals(kind)) {
                String tStatus = tx.queryForObject(
                    "SELECT status FROM exam_task WHERE tenant_id = ? AND id = ?",
                    String.class, tenantId, inc.get("source_task_id"));
                if (!"COMPLETED".equals(tStatus)) {
                    throw new IncidentException(409, "OVERRUN_SOURCE_NOT_COMPLETED",
                        "Overrun source task must be COMPLETED before incident resolution, found: " + tStatus);
                }
            }

            // 3. Check required = union of historical & current direct/dependency impacts across group family (generation <= liveGen) U case tasks
            List<UUID> familyIds = loadGroupFamilyIdsInTx(tx, tenantId, canonGroupId);
            UUID[] familyArr = familyIds.toArray(UUID[]::new);
            Set<UUID> requiredTasks = new TreeSet<>(tx.queryForList("""
                SELECT DISTINCT task_id FROM incident_impact
                WHERE tenant_id = ? AND group_id = ANY(?) AND generation <= ?
                  AND impact_class IN ('DIRECT', 'DEPENDENCY')
                """, UUID.class, tenantId, familyArr, liveGen));
            requiredTasks.addAll(tx.queryForList("""
                SELECT DISTINCT task_id FROM recovery_case
                WHERE tenant_id = ? AND incident_id = ? AND task_id IS NOT NULL
                """, UUID.class, tenantId, incidentId));

            // Incident-level open cases (task_id IS NULL) must be ACCEPTED (with active operator) or CLOSED (re-verified)
            Instant incReportedAt = ts(inc.get("reported_at"));
            List<Map<String, Object>> incLevelCases = tx.queryForList("""
                SELECT status, accepted_by_principal_id, resolution_type, resolution_ref_id FROM recovery_case
                WHERE tenant_id = ? AND incident_id = ? AND task_id IS NULL
                """, tenantId, incidentId);
            for (var ic : incLevelCases) {
                String cs = (String) ic.get("status");
                UUID accBy = (UUID) ic.get("accepted_by_principal_id");
                boolean ok;
                if ("CLOSED".equals(cs)) {
                    String rt = (String) ic.get("resolution_type");
                    UUID refId = (UUID) ic.get("resolution_ref_id");
                    ok = rt != null && verifyCloseEvidenceInTx(tx, tenantId, incidentId, canonGroupId, familyArr, liveGen,
                        inc, null, rt, refId, incReportedAt);
                } else {
                    ok = "ACCEPTED".equals(cs) && accBy != null && isActiveOperatorInDept(tx, tenantId, accBy, deptId);
                }
                if (!ok) {
                    throw new IncidentException(409, "INCIDENT_CASE_UNACCEPTED",
                        "Incident-level manual recovery case is not accepted or lacks verified closure evidence");
                }
            }

            int resolvedCnt = 0;
            int acceptedCnt = 0;
            List<UUID> missing = new ArrayList<>();

            for (UUID tid : requiredTasks) {
                if (isTaskResolvedInTx(tx, tenantId, incidentId, canonGroupId, familyArr, liveGen, incReportedAt, tid)) {
                    resolvedCnt++;
                } else if (isTaskAcceptedHandoffInTx(tx, tenantId, incidentId, canonGroupId, familyArr, liveGen, inc, tid, deptId, incReportedAt)) {
                    acceptedCnt++;
                } else {
                    missing.add(tid);
                }
            }
            if (!missing.isEmpty()) {
                throw new IncidentException(409, "INCIDENT_UNRESOLVED_IMPACTS",
                    "Cannot resolve incident: " + missing.size() + " impacted task(s) lack verified resolution or accepted handoff: " + missing);
            }

            Instant now = dbNowMicros(tx);
            OffsetDateTime nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
            long nextFactVer = liveFactVer + 1;
            int updated = tx.update("""
                UPDATE incident
                SET status = 'RESOLVED', fact_version = ?, updated_at = ?
                WHERE tenant_id = ? AND id = ? AND fact_version = ? AND status <> 'RESOLVED'
                """, nextFactVer, nowOdt, tenantId, incidentId, liveFactVer);
            if (updated != 1) {
                throw new IncidentException(409, "FACT_VERSION_CONFLICT", "Concurrent incident update detected");
            }

            // Recompute multi-source AT_RISK on requiredTasks: only clear tasks with ZERO other open incidents AND ZERO active V48 delay impacts
            for (UUID tid : requiredTasks) {
                Integer otherOpen = tx.queryForObject("""
                    SELECT COUNT(*) FROM incident_impact ii
                    JOIN incident_group g ON g.tenant_id = ii.tenant_id AND g.id = ii.group_id
                    JOIN incident i ON i.tenant_id = ii.tenant_id
                        AND (i.group_id = ii.group_id OR i.group_id = g.superseded_by_group_id)
                    WHERE ii.tenant_id = ? AND ii.task_id = ? AND i.id <> ? AND i.status <> 'RESOLVED'
                    """, Integer.class, tenantId, tid, incidentId);
                Integer activeDelays = tx.queryForObject("""
                    SELECT COUNT(*) FROM exam_task_delay_impact
                    WHERE tenant_id = ? AND target_task_id = ? AND active
                    """, Integer.class, tenantId, tid);
                if ((otherOpen == null || otherOpen == 0) && (activeDelays == null || activeDelays == 0)) {
                    tx.update("""
                        UPDATE exam_task
                        SET recovery_status = 'NONE', recovery_reason = NULL
                        WHERE tenant_id = ? AND id = ? AND recovery_status = 'AT_RISK'
                        """, tenantId, tid);
                }
            }

            ResolveIncidentResult res = new ResolveIncidentResult(
                200, incidentId, "RESOLVED", nextFactVer, requiredTasks.size(), resolvedCnt, acceptedCnt, now);
            tx.update("""
                INSERT INTO incident_receipt(tenant_id, operation_type, idempotency_key, actor_principal_id, payload_hash, http_status, response_body)
                VALUES (?, 'RESOLVE_INCIDENT', ?, ?, ?, 200, ?::jsonb)
                """, tenantId, idempotencyKey, actor.id(), payloadHash, serialize(res));
            outbox.append(tenantId.toString(),
                HoldEventEnvelope.incidentResolvedEventId(tenantId, incidentId, nextFactVer),
                HoldEventEnvelope.incidentResolved(tenantId, incidentId, nextFactVer, now));
            return res;
        });
    }

    // ---- Unified Authoritative Resolution & Close Evidence Verification (D-M08-01 §1) ----

    private static boolean isTaskResolvedInTx(JdbcTemplate tx, UUID tenantId, UUID incidentId,
                                              UUID canonGroupId, UUID[] familyArr, long liveGen,
                                              Instant incReportedAt, UUID taskId) {
        var tRows = tx.queryForList(
            "SELECT appointment_id, hold_id, item_id, status FROM exam_task WHERE tenant_id = ? AND id = ?",
            tenantId, taskId);
        if (tRows.isEmpty()) return false;
        var tRow = tRows.getFirst();
        String status = (String) tRow.get("status");
        if ("COMPLETED".equals(status) || "CANCELLED".equals(status)) return true;

        // Converge automatic resolution check on the EXACT same authoritative predicates as CLOSE
        if (verifyRecoveryCommittedEvidenceInTx(tx, tenantId, familyArr, incReportedAt, taskId, tRow, null)) {
            return true;
        }
        return verifyPatientRescheduledEvidenceInTx(tx, tenantId, incReportedAt, taskId, tRow, null);
    }

    private static boolean isTaskAcceptedHandoffInTx(JdbcTemplate tx, UUID tenantId, UUID incidentId,
                                                     UUID canonGroupId, UUID[] familyArr, long liveGen,
                                                     Map<String, Object> incRow, UUID taskId,
                                                     UUID deptId, Instant incReportedAt) {
        var rows = tx.queryForList("""
            SELECT status, accepted_by_principal_id, resolution_type, resolution_ref_id
            FROM recovery_case
            WHERE tenant_id = ? AND incident_id = ? AND task_id = ?
            ORDER BY created_at DESC LIMIT 1
            """, tenantId, incidentId, taskId);
        if (rows.isEmpty()) return false;
        var r = rows.getFirst();
        String s = (String) r.get("status");
        if ("CLOSED".equals(s)) {
            String rt = (String) r.get("resolution_type");
            UUID refId = (UUID) r.get("resolution_ref_id");
            return rt != null && verifyCloseEvidenceInTx(tx, tenantId, incidentId, canonGroupId, familyArr, liveGen,
                incRow, taskId, rt, refId, incReportedAt);
        }
        if ("ACCEPTED".equals(s)) {
            UUID accBy = (UUID) r.get("accepted_by_principal_id");
            return accBy != null && isActiveOperatorInDept(tx, tenantId, accBy, deptId);
        }
        return false;
    }

    private static boolean verifyCloseEvidenceInTx(JdbcTemplate tx, UUID tenantId, UUID incidentId,
                                                   UUID canonGroupId, UUID[] familyArr, long liveGen,
                                                   Map<String, Object> incRow, UUID taskId,
                                                   String resType, UUID refId, Instant incReportedAt) {
        // MANUAL_COORDINATED is process-only and MUST NEVER close a case without authoritative state change (§26.2)
        if ("MANUAL_COORDINATED".equals(resType)) {
            return false;
        }
        // Task-less incident-level case (task_id IS NULL): ONLY UNCHANGED_VERIFIED with complete clean proof (§1 P1)
        if (taskId == null) {
            if (!"UNCHANGED_VERIFIED".equals(resType)) return false;
            return verifyTasklessIncidentCleanInTx(tx, tenantId, incidentId, canonGroupId, familyArr, liveGen, incRow, incReportedAt);
        }

        var tRows = tx.queryForList(
            "SELECT appointment_id, hold_id, item_id, status FROM exam_task WHERE tenant_id = ? AND id = ?",
            tenantId, taskId);
        if (tRows.isEmpty()) return false;
        var tRow = tRows.getFirst();
        String status = (String) tRow.get("status");
        UUID holdId = (UUID) tRow.get("hold_id");
        UUID itemId = (UUID) tRow.get("item_id");
        return switch (resType) {
            case "TASK_COMPLETED" -> "COMPLETED".equals(status);
            case "PATIENT_CANCELLED" -> "CANCELLED".equals(status);
            case "UNCHANGED_VERIFIED" -> isTaskCurrentlyHealthyScheduledInTx(tx, tenantId, taskId, holdId, itemId, status);
            case "RECOVERY_COMMITTED" -> refId != null
                && verifyRecoveryCommittedEvidenceInTx(tx, tenantId, familyArr, incReportedAt, taskId, tRow, refId);
            case "PATIENT_RESCHEDULED" -> refId != null
                && verifyPatientRescheduledEvidenceInTx(tx, tenantId, incReportedAt, taskId, tRow, refId);
            default -> false;
        };
    }

    private static boolean verifyTasklessIncidentCleanInTx(JdbcTemplate tx, UUID tenantId, UUID incidentId,
                                                           UUID canonGroupId, UUID[] familyArr, long liveGen,
                                                           Map<String, Object> incRow, Instant incReportedAt) {
        // 1. Group analysis MUST be INPUT_READY (never TRUNCATED, FAILED, UNKNOWN, PENDING)
        String gStatus = tx.queryForObject(
            "SELECT status FROM incident_group WHERE tenant_id = ? AND id = ?",
            String.class, tenantId, canonGroupId);
        if (!"INPUT_READY".equals(gStatus)) {
            return false;
        }
        // 2. Physical resource must be formally recovered (AVAILABLE) or overrun source COMPLETED
        String kind = (String) incRow.get("kind");
        if ("EQUIPMENT_FAILURE".equals(kind)) {
            String eqSt = tx.queryForObject("SELECT operating_status FROM equipment WHERE tenant_id = ? AND id = ?",
                String.class, tenantId, incRow.get("resource_id"));
            if (!"AVAILABLE".equals(eqSt)) return false;
        } else if ("STAFF_UNAVAILABLE".equals(kind)) {
            String stSt = tx.queryForObject("SELECT operating_status FROM staff_resource WHERE tenant_id = ? AND id = ?",
                String.class, tenantId, incRow.get("resource_id"));
            if (!"AVAILABLE".equals(stSt)) return false;
        } else if ("EXAM_OVERRUN".equals(kind)) {
            String tSt = tx.queryForObject("SELECT status FROM exam_task WHERE tenant_id = ? AND id = ?",
                String.class, tenantId, incRow.get("source_task_id"));
            if (!"COMPLETED".equals(tSt)) return false;
        }
        // 3. Union of historical & current DIRECT/DEPENDENCY impacts + non-null case tasks must be empty or all resolved
        Set<UUID> obligated = new TreeSet<>(tx.queryForList("""
            SELECT DISTINCT task_id FROM incident_impact
            WHERE tenant_id = ? AND group_id = ANY(?) AND generation <= ?
              AND impact_class IN ('DIRECT', 'DEPENDENCY')
            """, UUID.class, tenantId, familyArr, liveGen));
        obligated.addAll(tx.queryForList("""
            SELECT DISTINCT task_id FROM recovery_case
            WHERE tenant_id = ? AND incident_id = ? AND task_id IS NOT NULL
            """, UUID.class, tenantId, incidentId));
        for (UUID tid : obligated) {
            if (!isTaskResolvedInTx(tx, tenantId, incidentId, canonGroupId, familyArr, liveGen, incReportedAt, tid)) {
                return false;
            }
        }
        return true;
    }

    private static boolean verifyRecoveryCommittedEvidenceInTx(JdbcTemplate tx, UUID tenantId,
                                                               UUID[] familyArr, Instant incReportedAt,
                                                               UUID taskId, Map<String, Object> tRow, UUID requiredCommitId) {
        String status = (String) tRow.get("status");
        UUID apptId = (UUID) tRow.get("appointment_id");
        UUID holdId = (UUID) tRow.get("hold_id");
        UUID itemId = (UUID) tRow.get("item_id");
        if (!isTaskCurrentlyHealthyScheduledInTx(tx, tenantId, taskId, holdId, itemId, status)) {
            return false;
        }
        OffsetDateTime repOdt = incReportedAt == null
            ? OffsetDateTime.ofInstant(Instant.EPOCH, ZoneOffset.UTC)
            : OffsetDateTime.ofInstant(incReportedAt, ZoneOffset.UTC);

        String sql = """
            SELECT ac.id, ac.result_version, ac.new_snapshot::text AS new_snap
            FROM appointment_change ac
            JOIN recovery_review rr ON rr.tenant_id = ac.tenant_id AND rr.commit_id = ac.recovery_commit_id
            WHERE ac.tenant_id = ? AND ac.appointment_id = ?
              AND ac.purpose = 'RECOVERY' AND ac.state = 'APPLIED'
              AND rr.status = 'COMMITTED'
              AND rr.group_id = ANY(?)
              AND rr.committed_at >= ?
              AND ac.applied_at >= ?
              AND jsonb_exists(ac.affected_task_ids, ?)
            """ + (requiredCommitId != null ? " AND ac.recovery_commit_id = ?" : "")
            + " ORDER BY ac.result_version DESC LIMIT 1";
        List<Object> params = new ArrayList<>();
        params.add(tenantId);
        params.add(apptId);
        params.add(familyArr);
        params.add(repOdt);
        params.add(repOdt);
        params.add(taskId.toString());
        if (requiredCommitId != null) params.add(requiredCommitId);
        var rows = tx.queryForList(sql, params.toArray());
        if (rows.isEmpty()) return false;

        long resultVer = ((Number) rows.getFirst().get("result_version")).longValue();
        // Reject if superseded by a later APPLIED change affecting THIS SAME taskId (unrelated sibling task changes do not invalidate)
        Integer superseded = tx.queryForObject("""
            SELECT COUNT(*) FROM appointment_change
            WHERE tenant_id = ? AND appointment_id = ? AND state = 'APPLIED'
              AND result_version > ? AND jsonb_exists(affected_task_ids, ?)
            """, Integer.class, tenantId, apptId, resultVer, taskId.toString());
        return superseded == null || superseded == 0;
    }

    private static boolean verifyPatientRescheduledEvidenceInTx(JdbcTemplate tx, UUID tenantId,
                                                                Instant incReportedAt,
                                                                UUID taskId, Map<String, Object> tRow, UUID requiredChangeId) {
        String status = (String) tRow.get("status");
        UUID apptId = (UUID) tRow.get("appointment_id");
        UUID holdId = (UUID) tRow.get("hold_id");
        UUID itemId = (UUID) tRow.get("item_id");
        if (!isTaskCurrentlyHealthyScheduledInTx(tx, tenantId, taskId, holdId, itemId, status)) {
            return false;
        }
        OffsetDateTime repOdt = incReportedAt == null
            ? OffsetDateTime.ofInstant(Instant.EPOCH, ZoneOffset.UTC)
            : OffsetDateTime.ofInstant(incReportedAt, ZoneOffset.UTC);

        // Explicitly exclude purpose='RECOVERY' (§1 P0); allow verified AGENT patient reschedules (§11.3)
        String sql = """
            SELECT id, result_version, purpose, agent_run_id, patient_id
            FROM appointment_change
            WHERE tenant_id = ? AND appointment_id = ?
              AND action = 'RESCHEDULE' AND purpose IN ('BOOKING', 'WAITLIST', 'AGENT')
              AND state = 'APPLIED' AND applied_at >= ?
              AND jsonb_exists(affected_task_ids, ?)
            """ + (requiredChangeId != null ? " AND id = ?" : "")
            + " ORDER BY result_version DESC LIMIT 1";
        List<Object> params = new ArrayList<>();
        params.add(tenantId);
        params.add(apptId);
        params.add(repOdt);
        params.add(taskId.toString());
        if (requiredChangeId != null) params.add(requiredChangeId);
        var rows = tx.queryForList(sql, params.toArray());
        if (rows.isEmpty()) return false;

        var row = rows.getFirst();
        if ("AGENT".equals(row.get("purpose"))) {
            UUID agentRunId = (UUID) row.get("agent_run_id");
            UUID chgId = (UUID) row.get("id");
            UUID patId = (UUID) row.get("patient_id");
            if (agentRunId == null) return false;
            Integer verifiedAgent = tx.queryForObject("""
                SELECT COUNT(*)
                FROM agent_booking_action aba
                JOIN operation_receipt r
                  ON r.tenant_id = aba.tenant_id AND r.principal_id = aba.principal_id
                 AND r.operation_type = 'RESCHEDULE' AND r.idempotency_key = aba.booking_key
                WHERE aba.tenant_id = ? AND aba.run_id = ? AND aba.change_id = ?
                  AND aba.appointment_id = ? AND aba.patient_id = ?
                  AND aba.action_type = 'RESCHEDULE' AND aba.status = 'CONSUMED'
                """, Integer.class, tenantId, agentRunId, chgId, apptId, patId);
            if (verifiedAgent == null || verifiedAgent == 0) return false;
        }

        long resultVer = ((Number) row.get("result_version")).longValue();
        Integer superseded = tx.queryForObject("""
            SELECT COUNT(*) FROM appointment_change
            WHERE tenant_id = ? AND appointment_id = ? AND state = 'APPLIED'
              AND result_version > ? AND jsonb_exists(affected_task_ids, ?)
            """, Integer.class, tenantId, apptId, resultVer, taskId.toString());
        return superseded == null || superseded == 0;
    }

    private static boolean isTaskCurrentlyHealthyScheduledInTx(JdbcTemplate tx, UUID tenantId,
                                                               UUID taskId, UUID holdId, UUID itemId, String status) {
        if (!"SCHEDULED".equals(status)) return false;
        Integer activeDelays = tx.queryForObject(
            "SELECT COUNT(*) FROM exam_task_delay_impact WHERE tenant_id = ? AND target_task_id = ? AND active",
            Integer.class, tenantId, taskId);
        if (activeDelays != null && activeDelays > 0) return false;
        // Verify V47 booking_span_guard has live entries for this task's hold_item
        Integer guards = tx.queryForObject("""
            SELECT COUNT(*) FROM booking_span_guard
            WHERE tenant_id = ? AND source_kind = 'HOLD_ITEM' AND hold_id = ? AND item_id = ?
            """, Integer.class, tenantId, holdId, itemId);
        if (guards == null || guards == 0) return false;
        return areTaskAllocatedResourcesHealthyInTx(tx, tenantId, holdId, itemId);
    }

    private static boolean areTaskAllocatedResourcesHealthyInTx(JdbcTemplate tx, UUID tenantId, UUID holdId, UUID itemId) {
        List<Map<String, Object>> allocs = tx.queryForList("""
            SELECT resource_kind, parent_id
            FROM resource_allocation
            WHERE tenant_id = ? AND hold_id = ? AND item_id = ? AND active
            """, tenantId, holdId, itemId);
        if (allocs.isEmpty()) return false;
        for (var a : allocs) {
            String kind = (String) a.get("resource_kind");
            UUID parentId = (UUID) a.get("parent_id");
            if ("EQUIPMENT".equals(kind)) {
                var rows = tx.queryForList(
                    "SELECT operating_status FROM equipment WHERE tenant_id = ? AND id = ?",
                    tenantId, parentId);
                if (rows.isEmpty() || !"AVAILABLE".equals(rows.getFirst().get("operating_status"))) return false;
            } else if ("STAFF".equals(kind)) {
                var rows = tx.queryForList(
                    "SELECT operating_status FROM staff_resource WHERE tenant_id = ? AND id = ?",
                    tenantId, parentId);
                if (rows.isEmpty() || !"AVAILABLE".equals(rows.getFirst().get("operating_status"))) return false;
            } else if ("ROOM".equals(kind)) {
                var rows = tx.queryForList(
                    "SELECT operating_status FROM exam_room WHERE tenant_id = ? AND id = ?",
                    tenantId, parentId);
                if (rows.isEmpty() || !"AVAILABLE".equals(rows.getFirst().get("operating_status"))) return false;
            }
        }
        return true;
    }

    private static List<UUID> loadGroupFamilyIdsInTx(JdbcTemplate tx, UUID tenantId, UUID canonGroupId) {
        Set<UUID> family = new LinkedHashSet<>();
        family.add(canonGroupId);
        Deque<UUID> queue = new ArrayDeque<>();
        queue.add(canonGroupId);
        int guard = 0;
        while (!queue.isEmpty() && guard < 32) {
            UUID cur = queue.poll();
            guard++;
            List<UUID> children = tx.queryForList(
                "SELECT id FROM incident_group WHERE tenant_id = ? AND superseded_by_group_id = ?",
                UUID.class, tenantId, cur);
            for (UUID ch : children) {
                if (family.add(ch)) queue.add(ch);
            }
        }
        return List.copyOf(family);
    }

    private static boolean isActiveOperatorInDept(JdbcTemplate tx, UUID tenantId, UUID principalId, UUID deptId) {
        var rows = tx.queryForList("""
            SELECT p.active AS p_active, s.active AS s_active, s.department_id
            FROM principal p
            JOIN staff_member s ON s.tenant_id = p.tenant_id AND s.id = p.staff_id
            JOIN principal_role pr ON pr.tenant_id = p.tenant_id AND pr.principal_id = p.id AND pr.role = 'OPERATOR'
            WHERE p.tenant_id = ? AND p.id = ?
            """, tenantId, principalId);
        if (rows.isEmpty()) return false;
        var r = rows.getFirst();
        return Boolean.TRUE.equals(r.get("p_active"))
            && Boolean.TRUE.equals(r.get("s_active"))
            && deptId.equals(r.get("department_id"));
    }

    private static UUID resolveCanonicalGroupInTx(JdbcTemplate tx, UUID tenantId, UUID startGroupId) {
        UUID cur = startGroupId;
        for (int i = 0; i < 16; i++) {
            var rows = tx.queryForList(
                "SELECT superseded_by_group_id FROM incident_group WHERE tenant_id = ? AND id = ?",
                tenantId, cur);
            if (rows.isEmpty()) break;
            UUID next = (UUID) rows.getFirst().get("superseded_by_group_id");
            if (next == null) return cur;
            cur = next;
        }
        return cur;
    }

    private static RecoveryCaseSummary toSummary(Map<String, Object> c) {
        return new RecoveryCaseSummary(
            (UUID) c.get("id"), (UUID) c.get("incident_id"), ((Number) c.get("incident_fact_version")).longValue(),
            (UUID) c.get("group_id"), ((Number) c.get("generation")).longValue(),
            (UUID) c.get("task_id"), (UUID) c.get("appointment_id"),
            (String) c.get("trigger_reason"), (String) c.get("status"),
            (UUID) c.get("assigned_to_principal_id"), (UUID) c.get("accepted_by_principal_id"),
            ts(c.get("accepted_at")), (String) c.get("resolution_type"),
            ((Number) c.get("version")).longValue(), ts(c.get("created_at")));
    }

    private static Instant dbNowMicros(JdbcTemplate tx) {
        OffsetDateTime odt = tx.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class);
        if (odt == null) {
            throw new IdentityService.ClockUncertain(0L, Instant.EPOCH, Instant.EPOCH, "RecoveryCaseService.dbNow");
        }
        return CanonicalHoldPlan.truncateToMicros(odt.toInstant());
    }

    private static Instant ts(Object val) {
        if (val == null) return null;
        if (val instanceof Instant i) return i;
        if (val instanceof Timestamp t) return t.toInstant();
        if (val instanceof OffsetDateTime odt) return odt.toInstant();
        return Instant.parse(val.toString());
    }

    private String serialize(Object obj) {
        try { return mapper.writeValueAsString(obj); }
        catch (Exception e) { throw new IllegalStateException("JSON serialization failed", e); }
    }

    private <T> T deserialize(String json, Class<T> type) {
        try { return mapper.readValue(json, type); }
        catch (Exception e) { throw new IllegalStateException("JSON deserialization failed", e); }
    }

    private static String sha256(String... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (String p : parts) {
                byte[] b = (p == null ? "" : p).getBytes(StandardCharsets.UTF_8);
                md.update((byte) ((b.length >>> 24) & 0xff));
                md.update((byte) ((b.length >>> 16) & 0xff));
                md.update((byte) ((b.length >>> 8) & 0xff));
                md.update((byte) (b.length & 0xff));
                md.update(b);
            }
            byte[] d = md.digest();
            StringBuilder hex = new StringBuilder(d.length * 2);
            for (byte x : d) {
                hex.append(Character.forDigit((x >>> 4) & 0xf, 16));
                hex.append(Character.forDigit(x & 0xf, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
