package com.medslot.infrastructure.incident;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.medslot.infrastructure.booking.CanonicalHoldPlan;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.incident.IncidentService.IncidentException;
import com.medslot.infrastructure.incident.RecoveryPlanService.PlanAssignmentView;
import com.medslot.infrastructure.incident.RecoveryPlanService.ResourceUnitMappingView;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.function.Function;
import javax.sql.DataSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * D-M07-03A r1: Recovery suggestion review, dual-OPERATOR approval, and independent per-patient consent.
 * Strictly stops at AUTHORIZED_PENDING_COMMIT. Performs ZERO mutations to appointments, holds,
 * exam tasks, resource allocations, stock balances, or quota balances.
 */
public final class RecoveryAuthorizationService {

    public static final String POLICY_MODE_ALL_CHANGES_REVIEWED = "ALL_CHANGES_REVIEWED";
    private static final String AUTH_DIGEST_PREFIX = "RECOVERY_AUTH_V1";
    private static final String PATIENT_VIEW_DIGEST_PREFIX = "PATIENT_VIEW_V1";
    private static volatile long testMaxReviewTtlSeconds = Long.MAX_VALUE;

    /**
     * Test-only hook to cap newly submitted review TTL without mutating persisted digests post-signing.
     */
    public static void setTestMaxReviewTtlSeconds(long seconds) {
        testMaxReviewTtlSeconds = seconds <= 0 ? Long.MAX_VALUE : seconds;
    }

    public static void resetTestMaxReviewTtlSeconds() {
        testMaxReviewTtlSeconds = Long.MAX_VALUE;
    }

    public record SubmitReviewCommand(
        UUID incidentId,
        UUID jobId,
        UUID planId,
        String planDigest,
        long expectedGeneration
    ) {}

    public record ReviewDecisionCommand(
        String action,
        String authDigest,
        long expectedVersion,
        String reasonCode,
        String reasonDetail
    ) {}

    public record ConsentDecisionCommand(
        String action,
        String viewDigest,
        long expectedVersion,
        String reasonCode,
        String reasonDetail
    ) {}

    public record ReviewSummaryView(
        UUID reviewId,
        UUID groupId,
        long generation,
        UUID jobId,
        UUID planId,
        String authDigest,
        String status,
        String effectiveState,
        long version,
        Instant expiresAt,
        int affectedPatientCount,
        int acceptedConsentCount,
        Instant createdAt
    ) {}

    public record ReviewListPage(
        List<ReviewSummaryView> items,
        Instant nextCursorCreatedAt,
        UUID nextCursorId,
        boolean hasMore
    ) {}

    public record ConsentProgressView(
        UUID requestId,
        String decision,
        long version,
        Instant decidedAt
    ) {}

    public record DecisionAuditView(
        String operationType,
        String action,
        UUID principalId,
        Long objectVersionBefore,
        Long objectVersionAfter,
        String reasonCode,
        Instant createdAt
    ) {}

    public record ReviewDetailView(
        UUID reviewId,
        UUID tenantId,
        UUID groupId,
        long generation,
        UUID jobId,
        UUID planId,
        String authDigest,
        String factsDigest,
        String domainDigest,
        String planDigest,
        long policyVersion,
        UUID initiatedByPrincipalId,
        UUID approvedByPrincipalId,
        UUID departmentId,
        String status,
        String effectiveState,
        String staleReason,
        long version,
        Instant expiresAt,
        String reasonCode,
        String reasonDetail,
        List<PlanAssignmentView> changedAssignments,
        List<ConsentProgressView> consentProgress,
        List<DecisionAuditView> decisions,
        Instant createdAt,
        Instant approvedAt,
        Instant authorizedAt,
        Instant closedAt,
        UUID commitId,
        Instant committedAt
    ) {}

    public record ReviewActionResult(
        int httpStatus,
        UUID reviewId,
        String status,
        String effectiveState,
        long version,
        String authDigest,
        Instant expiresAt,
        int affectedPatientCount,
        int acceptedConsentCount
    ) {}

    public record PatientChangeItemView(
        UUID appointmentId,
        UUID taskId,
        String examCode,
        String examName,
        boolean changed,
        Instant originalStart,
        Instant proposedStart,
        Instant proposedEnd,
        List<String> originalResources,
        List<String> proposedResources
    ) {}

    public record PatientConsentView(
        UUID requestId,
        String decision,
        long version,
        String viewDigest,
        Instant expiresAt,
        List<PatientChangeItemView> items,
        Instant decidedAt,
        Instant createdAt
    ) {}

    public record PatientConsentListPage(
        List<PatientConsentView> items,
        Instant nextCursorCreatedAt,
        UUID nextCursorId,
        boolean hasMore
    ) {}

    public record ConsentActionResult(
        int httpStatus,
        UUID requestId,
        String decision,
        long version,
        String viewDigest,
        Instant decidedAt
    ) {}

    private record TxOutcome<T>(int httpStatus, String errorCode, String errorMessage, T body) {}

    private final DataSource dataSource;
    private final JdbcTemplate jdbc;
    private final IdentityService identity;
    private final ObjectMapper mapper;

    public RecoveryAuthorizationService(DataSource dataSource, IdentityService identity) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.jdbc = new JdbcTemplate(dataSource);
        this.identity = Objects.requireNonNull(identity);
        this.mapper = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    /**
     * Test/fixture helper to explicitly enable or disable the institutional approval policy
     * without expanding public management APIs (§16).
     */
    public static void setApprovalPolicyForFixture(JdbcTemplate jdbc, UUID tenantId, boolean enabled, UUID updatedBy) {
        jdbc.update("""
            INSERT INTO recovery_approval_policy(tenant_id, enabled, policy_version, mode, updated_by, updated_at)
            VALUES (?, ?, 1, ?, ?, clock_timestamp())
            ON CONFLICT (tenant_id) DO UPDATE SET
                enabled = EXCLUDED.enabled,
                policy_version = recovery_approval_policy.policy_version + 1,
                mode = EXCLUDED.mode,
                updated_by = EXCLUDED.updated_by,
                updated_at = clock_timestamp()
            """, tenantId, enabled, POLICY_MODE_ALL_CHANGES_REVIEWED, updatedBy);
    }

    public ReviewActionResult submitReview(Actor actor, UUID tenantId, UUID idempotencyKey, SubmitReviewCommand cmd) {
        if (idempotencyKey == null || cmd == null || cmd.incidentId() == null || cmd.jobId() == null
            || cmd.planId() == null || cmd.planDigest() == null || cmd.planDigest().isBlank()
            || cmd.expectedGeneration() < 1) {
            throw new IncidentException(400, "INVALID_REQUEST",
                "incidentId, jobId, planId, planDigest, expectedGeneration >= 1, and Idempotency-Key are required");
        }
        String reqDigest = sha256("SUBMIT_RECOVERY_REVIEW", actor.id().toString(), tenantId.toString(),
            cmd.incidentId().toString(), cmd.jobId().toString(), cmd.planId().toString(),
            cmd.planDigest(), Long.toString(cmd.expectedGeneration()));

        try {
            TxOutcome<ReviewActionResult> outcome = identity.withOperatorTransaction(actor, tenantId, ctx -> {
                JdbcTemplate tx = ctx.jdbc();

                // 1. Object-level authorization first: incident must belong to operator's department
                var incRows = tx.queryForList(
                    "SELECT id, department_id, group_id FROM incident WHERE tenant_id = ? AND id = ?",
                    tenantId, cmd.incidentId());
                if (incRows.isEmpty()) {
                    throw new IncidentException(404, "INCIDENT_NOT_FOUND", "Incident not found");
                }
                if (!ctx.departmentId().equals(incRows.getFirst().get("department_id"))) {
                    throw new IncidentException(403, "CROSS_DEPARTMENT_DENIED", "Incident belongs to another department");
                }

                // 2. Actor-bound idempotency receipt check AFTER authorization
                ReviewActionResult replay = findReceipt(tx, tenantId, actor.id(), "SUBMIT_RECOVERY_REVIEW",
                    idempotencyKey.toString(), reqDigest, ReviewActionResult.class);
                if (replay != null) {
                    return new TxOutcome<>(200, null, null, new ReviewActionResult(
                        200, replay.reviewId(), replay.status(), replay.effectiveState(),
                        replay.version(), replay.authDigest(), replay.expiresAt(),
                        replay.affectedPatientCount(), replay.acceptedConsentCount()));
                }

                // 3. Institutional approval policy check
                PolicyRow policy = lockPolicy(tx, tenantId);
                if (policy == null || !policy.enabled() || !POLICY_MODE_ALL_CHANGES_REVIEWED.equals(policy.mode())) {
                    throw new IncidentException(409, "APPROVAL_POLICY_DISABLED",
                        "Institutional recovery approval policy is not enabled");
                }

                // 4. Lock incident_group -> recovery_solve_job -> recovery_plan in fixed order
                UUID rawGroupId = (UUID) incRows.getFirst().get("group_id");
                UUID canonGroupId = resolveCanonicalGroupInTx(tx, tenantId, rawGroupId);
                if (!canonGroupId.equals(rawGroupId)) {
                    throw new IncidentException(409, "GROUP_MERGED_STALE",
                        "Incident group was merged into " + canonGroupId);
                }

                var gRow = tx.queryForMap("""
                    SELECT status, generation, input_digest, input_snapshot::text AS input_snap
                    FROM incident_group
                    WHERE tenant_id = ? AND id = ?
                    FOR UPDATE
                    """, tenantId, canonGroupId);
                long liveGen = ((Number) gRow.get("generation")).longValue();
                if (liveGen != cmd.expectedGeneration()) {
                    throw new IncidentException(409, "GENERATION_CONFLICT",
                        "Expected generation " + cmd.expectedGeneration + " but live generation is " + liveGen);
                }
                String gStatus = (String) gRow.get("status");
                if (!"INPUT_READY".equals(gStatus)) {
                    throw new IncidentException(409, "GROUP_NOT_ELIGIBLE",
                        "Incident group status must be INPUT_READY without truncation, found: " + gStatus);
                }

                var jobRows = tx.queryForList("""
                    SELECT id, group_id, generation, state, expires_at, facts_digest, input_digest, domain_digest,
                           truncation_reason, version_snapshot::text AS vsnap
                    FROM recovery_solve_job
                    WHERE tenant_id = ? AND id = ?
                    FOR UPDATE
                    """, tenantId, cmd.jobId());
                if (jobRows.isEmpty()) {
                    throw new IncidentException(404, "JOB_NOT_FOUND", "Recovery solve job not found");
                }
                var job = jobRows.getFirst();
                if (!canonGroupId.equals(job.get("group_id")) || ((Number) job.get("generation")).longValue() != liveGen) {
                    throw new IncidentException(409, "JOB_GROUP_MISMATCH", "Job does not belong to current group generation");
                }
                if (!"READY".equals(job.get("state"))) {
                    throw new IncidentException(409, "JOB_NOT_READY",
                        "Only READY full-recovery jobs can be submitted for approval, found: " + job.get("state"));
                }
                if (job.get("truncation_reason") != null) {
                    throw new IncidentException(409, "TRUNCATED_JOB_NOT_ALLOWED", "Truncated recovery job cannot be submitted");
                }

                // Check cross-department impacts from input_snapshot
                String inputSnapText = (String) gRow.get("input_snap");
                if (hasCrossDepartmentImpacts(tx, tenantId, inputSnapText, ctx.departmentId())) {
                    throw new IncidentException(403, "CROSS_DEPARTMENT_IMPACT_DENIED",
                        "Recovery scope contains cross-department impacts outside operator scope");
                }

                // 5. Verify plans integrity (recompute canonical V3 digest from persisted assignments/metrics)
                List<Map<String, Object>> planRows = tx.queryForList("""
                    SELECT id, rank, plan_digest, change_signature, recovered_appointments, damaged_appointments,
                           recovered_target_tasks, total_target_tasks, changed_patients, total_abs_shift_us,
                           changed_resource_slots, same_day_waiting_us, total_soft_penalty, expires_at,
                           assignments::text AS assignments_json, unresolved_items::text AS unresolved_json,
                           metrics::text AS metrics_json
                    FROM recovery_plan
                    WHERE tenant_id = ? AND job_id = ?
                    ORDER BY rank ASC
                    """, tenantId, cmd.jobId());
                String integrityError = RecoveryPlanService.verifyPersistedPlansIntegrity(
                    tx, tenantId, canonGroupId, liveGen, cmd.jobId(),
                    (String) job.get("input_digest"), (String) job.get("domain_digest"),
                    ts(job.get("expires_at")));
                if (integrityError != null) {
                    throw new IncidentException(409, "PLAN_PROOF_INVALID", integrityError);
                }

                Map<String, Object> targetPlan = planRows.stream()
                    .filter(p -> cmd.planId().equals(p.get("id")))
                    .findFirst()
                    .orElseThrow(() -> new IncidentException(404, "PLAN_NOT_FOUND", "Recovery plan not found"));

                String verifiedPlanDigest = (String) targetPlan.get("plan_digest");
                if (!verifiedPlanDigest.equals(cmd.planDigest())) {
                    throw new IncidentException(409, "PLAN_DIGEST_MISMATCH",
                        "Submitted planDigest does not match verified plan digest");
                }
                int recAppts = ((Number) targetPlan.get("recovered_appointments")).intValue();
                int dmgAppts = ((Number) targetPlan.get("damaged_appointments")).intValue();
                int recTasks = ((Number) targetPlan.get("recovered_target_tasks")).intValue();
                int totTasks = ((Number) targetPlan.get("total_target_tasks")).intValue();
                if (recAppts < dmgAppts || recTasks < totTasks) {
                    throw new IncidentException(409, "PARTIAL_RECOVERY_NOT_ALLOWED",
                        "Plan leaves damaged appointments or target tasks unresolved ("
                            + recAppts + "/" + dmgAppts + " appts, " + recTasks + "/" + totTasks + " tasks)");
                }
                List<JsonNode> unresolvedItems = deserialize(
                    (String) targetPlan.get("unresolved_json"), new TypeReference<List<JsonNode>>() {});
                if (unresolvedItems != null && !unresolvedItems.isEmpty()) {
                    throw new IncidentException(409, "PARTIAL_RECOVERY_NOT_ALLOWED",
                        "Plan has unresolved items");
                }

                // 6. Derive changed assignments & authoritative affected patients P
                List<PlanAssignmentView> allAssignments = deserialize(
                    (String) targetPlan.get("assignments_json"), new TypeReference<List<PlanAssignmentView>>() {});
                List<PlanAssignmentView> changed = new ArrayList<>();
                for (PlanAssignmentView a : allAssignments) {
                    if (isEffectivelyChanged(a)) {
                        changed.add(a);
                    }
                }
                if (changed.isEmpty()) {
                    throw new IncidentException(409, "NO_EFFECTIVE_CHANGES",
                        "Plan has zero effective schedule or resource changes");
                }

                // 7. Live staleness & clock check
                String vsnapText = (String) job.get("vsnap");
                if (IncidentService.isRecoveryJobSnapshotStaleInTx(tx, tenantId, vsnapText)) {
                    throw new IncidentException(409, "STALE_RECOVERY_FACTS",
                        "Underlying facts changed since recovery plan generation");
                }
                Instant now = dbNowMicros(tx);

                // 8. Authoritative patient/appointment/task/freeze validation
                ChangedScopeData scopeData = loadAuthoritativeChangedScope(
                    tx, tenantId, ctx.departmentId(), changed,
                    ts(targetPlan.get("expires_at")), ts(job.get("expires_at")));
                if (scopeData.affectedPatients().isEmpty()) {
                    throw new IncidentException(409, "NO_AFFECTED_PATIENTS", "No affected patients found");
                }
                Instant expiresAt = scopeData.effectiveExpiresAt();
                long ttlCap = testMaxReviewTtlSeconds;
                if (ttlCap < Long.MAX_VALUE) {
                    Instant capped = CanonicalHoldPlan.truncateToMicros(now.plusSeconds(ttlCap));
                    if (capped.isBefore(expiresAt)) {
                        expiresAt = capped;
                    }
                }
                if (!now.isBefore(expiresAt)) {
                    throw new IncidentException(409, "EXPIRED_OR_FROZEN",
                        "Recovery suggestion is already expired or within freeze window");
                }

                // 9. Lazy close any expired OR non-expired STALE active review on this group before checking uniqueness
                lazyCloseInactiveReviewsOnGroup(tx, tenantId, canonGroupId, policy, now);

                var activeReviews = tx.queryForList("""
                    SELECT id, plan_id FROM recovery_review
                    WHERE tenant_id = ? AND group_id = ?
                      AND status IN ('SUBMITTED', 'AWAITING_PATIENTS', 'AUTHORIZED_PENDING_COMMIT')
                    """, tenantId, canonGroupId);
                if (!activeReviews.isEmpty()) {
                    throw new IncidentException(409, "ACTIVE_REVIEW_EXISTS",
                        "Another active recovery review already exists for this incident group");
                }
                var existingPlanReview = tx.queryForList(
                    "SELECT id FROM recovery_review WHERE tenant_id = ? AND plan_id = ?",
                    tenantId, cmd.planId());
                if (!existingPlanReview.isEmpty()) {
                    throw new IncidentException(409, "PLAN_ALREADY_REVIEWED",
                        "This recovery plan already has a review record; generate a new suggestion if needed");
                }

                // 10. Compute D (RECOVERY_AUTH_V1)
                String factsDigest = Objects.toString(job.get("facts_digest"), "");
                String domainDigest = Objects.toString(job.get("domain_digest"), "");
                String scopeDigest = computeScopeDigest(tx, tenantId, canonGroupId, vsnapText, policy, ctx.departmentId(), changed);
                String authDigest = computeAuthDigest(
                    tenantId, canonGroupId, liveGen, cmd.jobId(), cmd.planId(),
                    verifiedPlanDigest, scopeDigest, scopeData.affectedPatients(),
                    policy.policyVersion(), expiresAt);

                UUID reviewId = UUID.randomUUID();
                String affectedPatientsJson = serialize(scopeData.affectedPatients().stream().map(UUID::toString).toList());
                String scopeDeptsJson = serialize(List.of(ctx.departmentId().toString()));
                tx.update("""
                    INSERT INTO recovery_review(
                        tenant_id, id, group_id, generation, job_id, plan_id,
                        auth_digest, facts_digest, domain_digest, plan_digest,
                        version_snapshot, policy_version, initiated_by_principal_id,
                        department_id, scope_department_ids, affected_patients,
                        status, version, expires_at, created_at, updated_at
                    ) VALUES (
                        ?, ?, ?, ?, ?, ?,
                        ?, ?, ?, ?,
                        ?::jsonb, ?, ?,
                        ?, ?::jsonb, ?::jsonb,
                        'SUBMITTED', 1, ?, ?, ?
                    )
                    """,
                    tenantId, reviewId, canonGroupId, liveGen, cmd.jobId(), cmd.planId(),
                    authDigest, factsDigest, domainDigest, verifiedPlanDigest,
                    vsnapText, policy.policyVersion(), actor.id(),
                    ctx.departmentId(), scopeDeptsJson, affectedPatientsJson,
                    OffsetDateTime.ofInstant(expiresAt, ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(now, ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(now, ZoneOffset.UTC));

                ReviewActionResult result = new ReviewActionResult(
                    201, reviewId, "SUBMITTED", "SUBMITTED", 1L,
                    authDigest, expiresAt, scopeData.affectedPatients().size(), 0);
                insertDecisionReceipt(tx, tenantId, actor.id(), "SUBMIT_RECOVERY_REVIEW",
                    idempotencyKey.toString(), reqDigest, reviewId, null, authDigest,
                    "SUBMIT", null, 1L, 1L, null, 201, result);

                return new TxOutcome<>(201, null, null, result);
            });
            return unwrapOutcome(outcome);
        } catch (IdentityService.ClockUncertain cu) {
            throw new IncidentException(503, "CLOCK_UNCERTAIN", cu.getMessage());
        } catch (DataIntegrityViolationException dive) {
            throw mapIntegrityConflict(dive, "Concurrent review submission conflict");
        }
    }

    public ReviewActionResult decideReview(Actor actor, UUID tenantId, UUID reviewId,
                                             UUID idempotencyKey, ReviewDecisionCommand cmd) {
        if (reviewId == null || idempotencyKey == null || cmd == null || cmd.action() == null
            || cmd.authDigest() == null || cmd.authDigest().isBlank() || cmd.expectedVersion() < 1) {
            throw new IncidentException(400, "INVALID_REQUEST",
                "reviewId, action, authDigest, expectedVersion >= 1, and Idempotency-Key are required");
        }
        String action = cmd.action().trim().toUpperCase(Locale.ROOT);
        String opType = switch (action) {
            case "APPROVE" -> "APPROVE_RECOVERY_REVIEW";
            case "REJECT" -> "REJECT_RECOVERY_REVIEW";
            case "WITHDRAW" -> "WITHDRAW_RECOVERY_REVIEW";
            case "REVOKE" -> "REVOKE_RECOVERY_REVIEW";
            default -> throw new IncidentException(400, "INVALID_ACTION", "Unsupported review action: " + action);
        };
        if (("REJECT".equals(action) || "REVOKE".equals(action))
            && (cmd.reasonCode() == null || cmd.reasonCode().isBlank())) {
            throw new IncidentException(400, "REASON_REQUIRED", action + " requires reasonCode");
        }
        String reqDigest = sha256(opType, actor.id().toString(), tenantId.toString(), reviewId.toString(),
            cmd.authDigest(), Long.toString(cmd.expectedVersion()),
            Objects.toString(cmd.reasonCode(), ""), Objects.toString(cmd.reasonDetail(), ""));

        try {
            TxOutcome<ReviewActionResult> outcome = identity.withOperatorTransaction(actor, tenantId, ctx -> {
                JdbcTemplate tx = ctx.jdbc();

                // Lock review first to verify department scope before receipt lookup
                var revRows = tx.queryForList(
                    "SELECT * FROM recovery_review WHERE tenant_id = ? AND id = ? FOR UPDATE",
                    tenantId, reviewId);
                if (revRows.isEmpty()) {
                    throw new IncidentException(404, "REVIEW_NOT_FOUND", "Recovery review not found");
                }
                var rev = revRows.getFirst();
                UUID deptId = (UUID) rev.get("department_id");
                if (!ctx.departmentId().equals(deptId)) {
                    throw new IncidentException(403, "CROSS_DEPARTMENT_DENIED", "Review belongs to another department");
                }

                // Actor-bound idempotency receipt check AFTER object-level auth
                ReviewActionResult replay = findReceipt(tx, tenantId, actor.id(), opType,
                    idempotencyKey.toString(), reqDigest, ReviewActionResult.class);
                if (replay != null) {
                    return new TxOutcome<>(200, null, null, replay);
                }

                UUID initiatedBy = (UUID) rev.get("initiated_by_principal_id");
                UUID approvedBy = (UUID) rev.get("approved_by_principal_id");
                if ("APPROVE".equals(action) || "REJECT".equals(action)) {
                    if (actor.id().equals(initiatedBy)) {
                        throw new IncidentException(403, "SELF_APPROVAL_FORBIDDEN",
                            "Approver/rejecter must be a different OPERATOR from initiator");
                    }
                } else if ("WITHDRAW".equals(action)) {
                    if (!actor.id().equals(initiatedBy)) {
                        throw new IncidentException(403, "WITHDRAW_INITIATOR_ONLY",
                            "Only the initiating OPERATOR may withdraw before approval");
                    }
                } else if ("REVOKE".equals(action)) {
                    if (approvedBy == null || !actor.id().equals(approvedBy)) {
                        throw new IncidentException(403, "REVOKE_APPROVER_ONLY",
                            "Only the approving OPERATOR may revoke an approved review");
                    }
                }

                String storedAuthDigest = (String) rev.get("auth_digest");
                if (!storedAuthDigest.equals(cmd.authDigest())) {
                    throw new IncidentException(409, "AUTH_DIGEST_MISMATCH", "authDigest does not match review");
                }
                long currentVersion = ((Number) rev.get("version")).longValue();
                if (currentVersion != cmd.expectedVersion()) {
                    throw new IncidentException(409, "VERSION_CONFLICT",
                        "Expected version " + cmd.expectedVersion() + " but was " + currentVersion);
                }

                String status = (String) rev.get("status");
                if (isTerminalReviewStatus(status)) {
                    throw new IncidentException(409, "INVALID_REVIEW_STATE",
                        "Review is already in terminal state: " + status);
                }

                // Lock group & job for authoritative state/expiry/staleness verification
                UUID groupId = (UUID) rev.get("group_id");
                UUID jobId = (UUID) rev.get("job_id");
                UUID planId = (UUID) rev.get("plan_id");
                long reviewGen = ((Number) rev.get("generation")).longValue();
                long reviewPolicyVer = ((Number) rev.get("policy_version")).longValue();

                var gRow = tx.queryForMap(
                    "SELECT status, generation FROM incident_group WHERE tenant_id = ? AND id = ? FOR UPDATE",
                    tenantId, groupId);
                var jobRow = tx.queryForMap(
                    "SELECT state, version_snapshot::text AS vsnap FROM recovery_solve_job WHERE tenant_id = ? AND id = ? FOR SHARE",
                    tenantId, jobId);

                Instant now = dbNowMicros(tx);
                Instant expiresAt = ts(rev.get("expires_at"));
                PolicyRow policy = lockPolicy(tx, tenantId);
                String vsnapText = (String) jobRow.get("vsnap");
                boolean policyInvalid = policy == null || !policy.enabled()
                    || policy.policyVersion() != reviewPolicyVer;
                boolean genDrifted = ((Number) gRow.get("generation")).longValue() != reviewGen
                    || !"INPUT_READY".equals(gRow.get("status"))
                    || !"READY".equals(jobRow.get("state"));
                boolean factsStale = genDrifted || IncidentService.isRecoveryJobSnapshotStaleInTx(tx, tenantId, vsnapText);

                if (!now.isBefore(expiresAt)) {
                    long newVer = closeReviewAsTerminal(tx, tenantId, reviewId, currentVersion, "EXPIRED",
                        "EXPIRED", "Review expired at " + expiresAt, now);
                    insertDecisionReceipt(tx, tenantId, actor.id(), opType, idempotencyKey.toString(),
                        reqDigest, reviewId, null, storedAuthDigest, action, currentVersion, newVer, newVer,
                        "EXPIRED", 409, Map.of("code", "REVIEW_EXPIRED", "reviewId", reviewId, "status", "EXPIRED"));
                    return new TxOutcome<>(409, "REVIEW_EXPIRED", "Recovery review expired at " + expiresAt, null);
                }
                if (policyInvalid || factsStale) {
                    String reason = policyInvalid ? "POLICY_CHANGED" : "STALE_RECOVERY_FACTS";
                    long newVer = closeReviewAsTerminal(tx, tenantId, reviewId, currentVersion, "STALE",
                        reason, "Underlying facts or policy changed", now);
                    insertDecisionReceipt(tx, tenantId, actor.id(), opType, idempotencyKey.toString(),
                        reqDigest, reviewId, null, storedAuthDigest, action, currentVersion, newVer, newVer,
                        reason, 409, Map.of("code", reason, "reviewId", reviewId, "status", "STALE"));
                    return new TxOutcome<>(409, reason, "Recovery review became stale: " + reason, null);
                }

                // State transition check
                if ("APPROVE".equals(action) || "REJECT".equals(action) || "WITHDRAW".equals(action)) {
                    if (!"SUBMITTED".equals(status)) {
                        throw new IncidentException(409, "INVALID_REVIEW_STATE",
                            action + " requires SUBMITTED state, found: " + status);
                    }
                } else if ("REVOKE".equals(action)) {
                    if (!"AWAITING_PATIENTS".equals(status) && !"AUTHORIZED_PENDING_COMMIT".equals(status)) {
                        throw new IncidentException(409, "INVALID_REVIEW_STATE",
                            "REVOKE requires AWAITING_PATIENTS or AUTHORIZED_PENDING_COMMIT, found: " + status);
                    }
                }

                long nextVersion = currentVersion + 1;
                OffsetDateTime nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
                int affectedCount = deserialize((String) rev.get("affected_patients").toString(),
                    new TypeReference<List<UUID>>() {}).size();

                if ("APPROVE".equals(action)) {
                    // Verify initiator is still an active OPERATOR in this department
                    if (!isPrincipalActiveOperatorInDept(tx, tenantId, initiatedBy, deptId)) {
                        long newVer = closeReviewAsTerminal(tx, tenantId, reviewId, currentVersion, "STALE",
                            "INITIATOR_REVOKED", "Initiating operator no longer active in department", now);
                        insertDecisionReceipt(tx, tenantId, actor.id(), opType, idempotencyKey.toString(),
                            reqDigest, reviewId, null, storedAuthDigest, action, currentVersion, newVer, newVer,
                            "INITIATOR_REVOKED", 409, Map.of("code", "INITIATOR_REVOKED", "status", "STALE"));
                        return new TxOutcome<>(409, "INITIATOR_REVOKED",
                            "Initiating operator no longer holds active department permission", null);
                    }

                    int updated = tx.update("""
                        UPDATE recovery_review
                        SET status = 'AWAITING_PATIENTS',
                            approved_by_principal_id = ?,
                            approved_at = ?,
                            version = ?,
                            updated_at = ?
                        WHERE tenant_id = ? AND id = ? AND version = ? AND status = 'SUBMITTED'
                        """, actor.id(), nowOdt, nextVersion, nowOdt, tenantId, reviewId, currentVersion);
                    if (updated != 1) {
                        throw new IncidentException(409, "VERSION_CONFLICT", "Concurrent review update detected");
                    }

                    // Atomically create per-patient consent requests in the same transaction
                    createPatientConsentRequestsInTx(tx, tenantId, reviewId, planId, storedAuthDigest, expiresAt, nowOdt);

                    ReviewActionResult res = new ReviewActionResult(
                        200, reviewId, "AWAITING_PATIENTS", "AWAITING_PATIENTS", nextVersion,
                        storedAuthDigest, expiresAt, affectedCount, 0);
                    insertDecisionReceipt(tx, tenantId, actor.id(), opType, idempotencyKey.toString(),
                        reqDigest, reviewId, null, storedAuthDigest, action, currentVersion, nextVersion, nextVersion,
                        null, 200, res);
                    return new TxOutcome<>(200, null, null, res);
                }

                String nextStatus = switch (action) {
                    case "REJECT" -> "REJECTED";
                    case "WITHDRAW" -> "WITHDRAWN";
                    case "REVOKE" -> "REVOKED";
                    default -> throw new IllegalStateException();
                };
                int updated = tx.update("""
                    UPDATE recovery_review
                    SET status = ?,
                        reason_code = ?,
                        reason_detail = ?,
                        closed_at = ?,
                        version = ?,
                        updated_at = ?
                    WHERE tenant_id = ? AND id = ? AND version = ?
                    """, nextStatus, cmd.reasonCode(), cmd.reasonDetail(), nowOdt, nextVersion, nowOdt,
                    tenantId, reviewId, currentVersion);
                if (updated != 1) {
                    throw new IncidentException(409, "VERSION_CONFLICT", "Concurrent review update detected");
                }
                if ("REVOKED".equals(nextStatus)) {
                    tx.update("""
                        UPDATE recovery_consent
                        SET decision = 'SUPERSEDED', updated_at = ?
                        WHERE tenant_id = ? AND review_id = ? AND decision = 'PENDING'
                        """, nowOdt, tenantId, reviewId);
                }
                if ("REJECTED".equals(nextStatus) || "REVOKED".equals(nextStatus)) {
                    RecoveryCaseService.openManualCasesForGroupInTx(
                        tx, tenantId, groupId, reviewGen, "REVIEW_" + nextStatus, jobId, planId, reviewId);
                }

                int acceptedCount = countAcceptedConsents(tx, tenantId, reviewId);
                ReviewActionResult res = new ReviewActionResult(
                    200, reviewId, nextStatus, nextStatus, nextVersion,
                    storedAuthDigest, expiresAt, affectedCount, acceptedCount);
                insertDecisionReceipt(tx, tenantId, actor.id(), opType, idempotencyKey.toString(),
                    reqDigest, reviewId, null, storedAuthDigest, action, currentVersion, nextVersion, nextVersion,
                    cmd.reasonCode(), 200, res);
                return new TxOutcome<>(200, null, null, res);
            });
            return unwrapOutcome(outcome);
        } catch (IdentityService.ClockUncertain cu) {
            throw new IncidentException(503, "CLOCK_UNCERTAIN", cu.getMessage());
        }
    }

    public ConsentActionResult decideConsent(Actor actor, UUID tenantId, UUID requestId,
                                             UUID idempotencyKey, ConsentDecisionCommand cmd) {
        if (requestId == null || idempotencyKey == null || cmd == null || cmd.action() == null
            || cmd.viewDigest() == null || cmd.viewDigest().isBlank() || cmd.expectedVersion() < 1) {
            throw new IncidentException(400, "INVALID_REQUEST",
                "requestId, action, viewDigest, expectedVersion >= 1, and Idempotency-Key are required");
        }
        String action = cmd.action().trim().toUpperCase(Locale.ROOT);
        String opType = switch (action) {
            case "ACCEPT" -> "ACCEPT_RECOVERY_CONSENT";
            case "DECLINE" -> "DECLINE_RECOVERY_CONSENT";
            case "REVOKE" -> "REVOKE_RECOVERY_CONSENT";
            default -> throw new IncidentException(400, "INVALID_ACTION", "Unsupported consent action: " + action);
        };
        String reqDigest = sha256(opType, actor.id().toString(), tenantId.toString(), requestId.toString(),
            cmd.viewDigest(), Long.toString(cmd.expectedVersion()),
            Objects.toString(cmd.reasonCode(), ""), Objects.toString(cmd.reasonDetail(), ""));

        try {
            TxOutcome<ConsentActionResult> outcome = identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
                JdbcTemplate tx = ctx.jdbc();
                UUID patientId = ctx.identity().patientId();

                // 1. Verify ownership BEFORE receipt check; return 404 if absent or belongs to another patient
                var cLookup = tx.queryForList("""
                    SELECT id, review_id, patient_id
                    FROM recovery_consent
                    WHERE tenant_id = ? AND request_id = ?
                    """, tenantId, requestId);
                if (cLookup.isEmpty() || !patientId.equals(cLookup.getFirst().get("patient_id"))) {
                    throw new IncidentException(404, "CONSENT_REQUEST_NOT_FOUND", "Consent request not found");
                }
                UUID consentId = (UUID) cLookup.getFirst().get("id");
                UUID reviewId = (UUID) cLookup.getFirst().get("review_id");

                // 2. Actor-bound receipt check AFTER ownership verification
                ConsentActionResult replay = findReceipt(tx, tenantId, actor.id(), opType,
                    idempotencyKey.toString(), reqDigest, ConsentActionResult.class);
                if (replay != null) {
                    return new TxOutcome<>(200, null, null, replay);
                }

                // 3. Fixed lock order: recovery_review -> recovery_consent -> incident_group
                var rev = tx.queryForMap(
                    "SELECT * FROM recovery_review WHERE tenant_id = ? AND id = ? FOR UPDATE",
                    tenantId, reviewId);
                var con = tx.queryForMap(
                    "SELECT * FROM recovery_consent WHERE tenant_id = ? AND id = ? FOR UPDATE",
                    tenantId, consentId);

                String storedViewDigest = (String) con.get("view_digest");
                if (!storedViewDigest.equals(cmd.viewDigest())) {
                    throw new IncidentException(409, "VIEW_DIGEST_MISMATCH", "viewDigest does not match consent request");
                }
                // §19.1: Recompute V[p] from persisted patient_view AND verify integrity against plan + authDigest
                List<PatientChangeItemView> storedItems = deserialize(
                    con.get("patient_view").toString(), new TypeReference<List<PatientChangeItemView>>() {});
                Instant revExpiresAt = ts(rev.get("expires_at"));
                String recomputedViewDigest = computePatientViewDigest(
                    (String) rev.get("auth_digest"), patientId, storedItems, revExpiresAt);
                if (!storedViewDigest.equals(recomputedViewDigest)) {
                    throw new IncidentException(409, "VIEW_PROOF_TAMPERED",
                        "Persisted patient_view digest does not match bound view_digest");
                }
                long conVer = ((Number) con.get("version")).longValue();
                if (conVer != cmd.expectedVersion()) {
                    throw new IncidentException(409, "VERSION_CONFLICT",
                        "Expected consent version " + cmd.expectedVersion() + " but was " + conVer);
                }

                String revStatus = (String) rev.get("status");
                String conDecision = (String) con.get("decision");
                if (isTerminalReviewStatus(revStatus)) {
                    throw new IncidentException(409, "REVIEW_NOT_ACTIVE",
                        "Recovery review is already closed: " + revStatus);
                }

                UUID groupId = (UUID) rev.get("group_id");
                UUID jobId = (UUID) rev.get("job_id");
                long revGen = ((Number) rev.get("generation")).longValue();
                long revPolicyVer = ((Number) rev.get("policy_version")).longValue();
                long revVer = ((Number) rev.get("version")).longValue();

                var gRow = tx.queryForMap(
                    "SELECT status, generation FROM incident_group WHERE tenant_id = ? AND id = ? FOR SHARE",
                    tenantId, groupId);
                var jobRow = tx.queryForMap(
                    "SELECT state, version_snapshot::text AS vsnap FROM recovery_solve_job WHERE tenant_id = ? AND id = ? FOR SHARE",
                    tenantId, jobId);

                Instant now = dbNowMicros(tx);
                Instant expiresAt = ts(rev.get("expires_at"));
                PolicyRow policy = lockPolicy(tx, tenantId);
                String vsnapText = (String) jobRow.get("vsnap");
                boolean policyInvalid = policy == null || !policy.enabled() || policy.policyVersion() != revPolicyVer;
                boolean genDrifted = ((Number) gRow.get("generation")).longValue() != revGen
                    || !"INPUT_READY".equals(gRow.get("status"))
                    || !"READY".equals(jobRow.get("state"));
                boolean factsStale = genDrifted || IncidentService.isRecoveryJobSnapshotStaleInTx(tx, tenantId, vsnapText);

                if (!now.isBefore(expiresAt)) {
                    long newRevVer = closeReviewAsTerminal(tx, tenantId, reviewId, revVer, "EXPIRED",
                        "EXPIRED", "Expired at " + expiresAt, now);
                    insertDecisionReceipt(tx, tenantId, actor.id(), opType, idempotencyKey.toString(),
                        reqDigest, reviewId, consentId, storedViewDigest, action, conVer, conVer, newRevVer,
                        "EXPIRED", 409, Map.of("code", "CONSENT_EXPIRED", "requestId", requestId));
                    return new TxOutcome<>(409, "CONSENT_EXPIRED", "Consent request expired at " + expiresAt, null);
                }
                if (policyInvalid || factsStale) {
                    String reason = policyInvalid ? "POLICY_CHANGED" : "STALE_RECOVERY_FACTS";
                    long newRevVer = closeReviewAsTerminal(tx, tenantId, reviewId, revVer, "STALE",
                        reason, "Facts or policy changed", now);
                    insertDecisionReceipt(tx, tenantId, actor.id(), opType, idempotencyKey.toString(),
                        reqDigest, reviewId, consentId, storedViewDigest, action, conVer, conVer, newRevVer,
                        reason, 409, Map.of("code", reason, "requestId", requestId));
                    return new TxOutcome<>(409, reason, "Recovery suggestion is stale: " + reason, null);
                }

                // Check approver & initiator are still active operators
                UUID deptId = (UUID) rev.get("department_id");
                UUID initiatedBy = (UUID) rev.get("initiated_by_principal_id");
                UUID approvedBy = (UUID) rev.get("approved_by_principal_id");
                if (!isPrincipalActiveOperatorInDept(tx, tenantId, initiatedBy, deptId)
                    || approvedBy == null
                    || !isPrincipalActiveOperatorInDept(tx, tenantId, approvedBy, deptId)) {
                    long newRevVer = closeReviewAsTerminal(tx, tenantId, reviewId, revVer, "STALE",
                        "OPERATOR_AUTHORITY_REVOKED", "Operator authorization is no longer active", now);
                    insertDecisionReceipt(tx, tenantId, actor.id(), opType, idempotencyKey.toString(),
                        reqDigest, reviewId, consentId, storedViewDigest, action, conVer, conVer, newRevVer,
                        "OPERATOR_AUTHORITY_REVOKED", 409, Map.of("code", "OPERATOR_AUTHORITY_REVOKED", "requestId", requestId));
                    return new TxOutcome<>(409, "OPERATOR_AUTHORITY_REVOKED",
                        "Operator authorization is no longer active", null);
                }

                // Validate action preconditions
                if ("ACCEPT".equals(action) || "DECLINE".equals(action)) {
                    if (!"PENDING".equals(conDecision) || !"AWAITING_PATIENTS".equals(revStatus)) {
                        throw new IncidentException(409, "INVALID_CONSENT_STATE",
                            action + " requires PENDING consent and AWAITING_PATIENTS review");
                    }
                } else if ("REVOKE".equals(action)) {
                    if (!"ACCEPTED".equals(conDecision)
                        || (!"AWAITING_PATIENTS".equals(revStatus) && !"AUTHORIZED_PENDING_COMMIT".equals(revStatus))) {
                        throw new IncidentException(409, "INVALID_CONSENT_STATE",
                            "REVOKE requires ACCEPTED consent while review is active");
                    }
                }

                long nextConVer = conVer + 1;
                String nextDecision = switch (action) {
                    case "ACCEPT" -> "ACCEPTED";
                    case "DECLINE" -> "DECLINED";
                    case "REVOKE" -> "REVOKED";
                    default -> throw new IllegalStateException();
                };
                OffsetDateTime nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
                int updatedCon = tx.update("""
                    UPDATE recovery_consent
                    SET decision = ?,
                        decided_by_principal_id = ?,
                        decided_at = ?,
                        reason_code = ?,
                        reason_detail = ?,
                        version = ?,
                        updated_at = ?
                    WHERE tenant_id = ? AND id = ? AND version = ?
                    """, nextDecision, actor.id(), nowOdt, cmd.reasonCode(), cmd.reasonDetail(),
                    nextConVer, nowOdt, tenantId, consentId, conVer);
                if (updatedCon != 1) {
                    throw new IncidentException(409, "VERSION_CONFLICT", "Concurrent consent update detected");
                }

                long nextRevVer = revVer;
                if ("ACCEPT".equals(action)) {
                    List<UUID> expectedPatients = deserialize(
                        rev.get("affected_patients").toString(), new TypeReference<List<UUID>>() {});
                    if (isReviewConsentCompleteInTx(tx, tenantId, reviewId, expectedPatients, approvedBy, now, expiresAt)) {
                        nextRevVer = revVer + 1;
                        int u = tx.update("""
                            UPDATE recovery_review
                            SET status = 'AUTHORIZED_PENDING_COMMIT',
                                authorized_at = ?,
                                version = ?,
                                updated_at = ?
                            WHERE tenant_id = ? AND id = ? AND version = ? AND status = 'AWAITING_PATIENTS'
                            """, nowOdt, nextRevVer, nowOdt, tenantId, reviewId, revVer);
                        if (u != 1) {
                            throw new IncidentException(409, "VERSION_CONFLICT", "Concurrent review update detected");
                        }
                    }
                } else {
                    String nextRevStatus = "DECLINE".equals(action) ? "DECLINED" : "REVOKED";
                    nextRevVer = revVer + 1;
                    int u = tx.update("""
                        UPDATE recovery_review
                        SET status = ?,
                            reason_code = ?,
                            reason_detail = ?,
                            closed_at = ?,
                            version = ?,
                            updated_at = ?
                        WHERE tenant_id = ? AND id = ? AND version = ?
                        """, nextRevStatus, cmd.reasonCode(), cmd.reasonDetail(), nowOdt, nextRevVer, nowOdt,
                        tenantId, reviewId, revVer);
                    if (u != 1) {
                        throw new IncidentException(409, "VERSION_CONFLICT", "Concurrent review update detected");
                    }
                    tx.update("""
                        UPDATE recovery_consent
                        SET decision = 'SUPERSEDED', updated_at = ?
                        WHERE tenant_id = ? AND review_id = ? AND decision = 'PENDING'
                        """, nowOdt, tenantId, reviewId);
                    RecoveryCaseService.openManualCasesForGroupInTx(
                        tx, tenantId, groupId, revGen, "CONSENT_" + nextRevStatus, jobId, (UUID) rev.get("plan_id"), reviewId);
                }

                ConsentActionResult res = new ConsentActionResult(
                    200, requestId, nextDecision, nextConVer, storedViewDigest, now);
                insertDecisionReceipt(tx, tenantId, actor.id(), opType, idempotencyKey.toString(),
                    reqDigest, reviewId, consentId, storedViewDigest, action, conVer, nextConVer, nextRevVer,
                    cmd.reasonCode(), 200, res);
                return new TxOutcome<>(200, null, null, res);
            });
            return unwrapOutcome(outcome);
        } catch (IdentityService.ClockUncertain cu) {
            throw new IncidentException(503, "CLOCK_UNCERTAIN", cu.getMessage());
        }
    }

    public ReviewListPage listReviews(Actor actor, UUID tenantId, String statusFilter,
                                      Instant cursorCreatedAt, UUID cursorId, int limit) {
        if ((cursorCreatedAt == null) != (cursorId == null)) {
            throw new IncidentException(400, "INVALID_CURSOR", "cursorCreatedAt and cursorId must both be present or absent");
        }
        int boundedLimit = Math.max(1, Math.min(limit <= 0 ? 20 : limit, 50));
        return identity.withOperatorTransaction(actor, tenantId, ctx -> {
            JdbcTemplate tx = ctx.jdbc();
            Instant now = dbNowMicros(tx);
            StringBuilder sql = new StringBuilder("""
                SELECT r.id, r.group_id, r.generation, r.job_id, r.plan_id, r.auth_digest,
                       r.status, r.version, r.expires_at, r.affected_patients::text AS ap_json,
                       r.created_at, r.policy_version, r.department_id,
                       r.initiated_by_principal_id, r.approved_by_principal_id,
                       g.status AS g_status, g.generation AS g_gen,
                       j.state AS j_state, j.version_snapshot::text AS vsnap,
                       (SELECT COUNT(*) FROM recovery_consent c
                        WHERE c.tenant_id = r.tenant_id AND c.review_id = r.id AND c.decision = 'ACCEPTED') AS accepted_cnt
                FROM recovery_review r
                JOIN incident_group g ON g.tenant_id = r.tenant_id AND g.id = r.group_id
                JOIN recovery_solve_job j ON j.tenant_id = r.tenant_id AND j.id = r.job_id
                WHERE r.tenant_id = ? AND r.department_id = ?
                """);
            List<Object> params = new ArrayList<>();
            params.add(tenantId);
            params.add(ctx.departmentId());
            if (statusFilter != null && !statusFilter.isBlank()) {
                sql.append(" AND r.status = ?");
                params.add(statusFilter.trim().toUpperCase(Locale.ROOT));
            }
            if (cursorCreatedAt != null) {
                sql.append(" AND (r.created_at, r.id) < (?, ?)");
                params.add(OffsetDateTime.ofInstant(cursorCreatedAt, ZoneOffset.UTC));
                params.add(cursorId);
            }
            sql.append(" ORDER BY r.created_at DESC, r.id DESC LIMIT ?");
            params.add(boundedLimit + 1);

            PolicyRow policy = readPolicy(tx, tenantId);
            List<Map<String, Object>> rows = tx.queryForList(sql.toString(), params.toArray());
            boolean hasMore = rows.size() > boundedLimit;
            if (hasMore) rows = rows.subList(0, boundedLimit);

            List<ReviewSummaryView> items = new ArrayList<>(rows.size());
            for (var r : rows) {
                String storedStatus = (String) r.get("status");
                Instant exp = ts(r.get("expires_at"));
                String eff = computeEffectiveReviewState(tx, tenantId, r, policy, storedStatus, exp, now);
                int affectedCnt = deserialize((String) r.get("ap_json"), new TypeReference<List<UUID>>() {}).size();
                int acceptedCnt = ((Number) r.get("accepted_cnt")).intValue();
                items.add(new ReviewSummaryView(
                    (UUID) r.get("id"), (UUID) r.get("group_id"), ((Number) r.get("generation")).longValue(),
                    (UUID) r.get("job_id"), (UUID) r.get("plan_id"), (String) r.get("auth_digest"),
                    storedStatus, eff, ((Number) r.get("version")).longValue(), exp,
                    affectedCnt, acceptedCnt, ts(r.get("created_at"))));
            }
            Instant nextCreatedAt = hasMore && !items.isEmpty() ? items.getLast().createdAt() : null;
            UUID nextId = hasMore && !items.isEmpty() ? items.getLast().reviewId() : null;
            return new ReviewListPage(items, nextCreatedAt, nextId, hasMore);
        });
    }

    public ReviewDetailView getReview(Actor actor, UUID tenantId, UUID reviewId) {
        return identity.withOperatorTransaction(actor, tenantId, ctx -> {
            JdbcTemplate tx = ctx.jdbc();
            Instant now = dbNowMicros(tx);
            var rows = tx.queryForList("""
                SELECT r.*, g.status AS g_status, g.generation AS g_gen,
                       j.state AS j_state, j.version_snapshot::text AS vsnap,
                       p.assignments::text AS assignments_json
                FROM recovery_review r
                JOIN incident_group g ON g.tenant_id = r.tenant_id AND g.id = r.group_id
                JOIN recovery_solve_job j ON j.tenant_id = r.tenant_id AND j.id = r.job_id
                JOIN recovery_plan p ON p.tenant_id = r.tenant_id AND p.id = r.plan_id
                WHERE r.tenant_id = ? AND r.id = ?
                """, tenantId, reviewId);
            if (rows.isEmpty()) {
                throw new IncidentException(404, "REVIEW_NOT_FOUND", "Recovery review not found");
            }
            var r = rows.getFirst();
            if (!ctx.departmentId().equals(r.get("department_id"))) {
                throw new IncidentException(403, "CROSS_DEPARTMENT_DENIED", "Review belongs to another department");
            }

            PolicyRow policy = readPolicy(tx, tenantId);
            String storedStatus = (String) r.get("status");
            Instant exp = ts(r.get("expires_at"));
            String eff = computeEffectiveReviewState(tx, tenantId, r, policy, storedStatus, exp, now);
            String staleReason = eff.equals(storedStatus) ? (String) r.get("reason_code") : eff;

            List<PlanAssignmentView> allAssignments = deserialize(
                (String) r.get("assignments_json"), new TypeReference<List<PlanAssignmentView>>() {});
            List<PlanAssignmentView> changed = allAssignments.stream().filter(RecoveryAuthorizationService::isEffectivelyChanged).toList();

            List<ConsentProgressView> progress = tx.query("""
                SELECT request_id, decision, version, decided_at
                FROM recovery_consent
                WHERE tenant_id = ? AND review_id = ?
                ORDER BY created_at ASC, id ASC
                """, (rs, i) -> new ConsentProgressView(
                rs.getObject("request_id", UUID.class),
                rs.getString("decision"),
                rs.getLong("version"),
                ts(rs.getTimestamp("decided_at"))), tenantId, reviewId);

            List<DecisionAuditView> decisions = tx.query("""
                SELECT operation_type, action, principal_id, object_version_before, object_version_after, reason_code, created_at
                FROM recovery_decision
                WHERE tenant_id = ? AND review_id = ?
                ORDER BY created_at ASC
                """, (rs, i) -> new DecisionAuditView(
                rs.getString("operation_type"),
                rs.getString("action"),
                rs.getObject("principal_id", UUID.class),
                rs.getObject("object_version_before") == null ? null : rs.getLong("object_version_before"),
                rs.getObject("object_version_after") == null ? null : rs.getLong("object_version_after"),
                rs.getString("reason_code"),
                ts(rs.getTimestamp("created_at"))), tenantId, reviewId);

            return new ReviewDetailView(
                reviewId, tenantId, (UUID) r.get("group_id"), ((Number) r.get("generation")).longValue(),
                (UUID) r.get("job_id"), (UUID) r.get("plan_id"), (String) r.get("auth_digest"),
                (String) r.get("facts_digest"), (String) r.get("domain_digest"), (String) r.get("plan_digest"),
                ((Number) r.get("policy_version")).longValue(),
                (UUID) r.get("initiated_by_principal_id"), (UUID) r.get("approved_by_principal_id"),
                (UUID) r.get("department_id"), storedStatus, eff, staleReason,
                ((Number) r.get("version")).longValue(), exp,
                (String) r.get("reason_code"), (String) r.get("reason_detail"),
                changed, progress, decisions,
                ts(r.get("created_at")), ts(r.get("approved_at")), ts(r.get("authorized_at")), ts(r.get("closed_at")),
                (UUID) r.get("commit_id"), ts(r.get("committed_at")));
        });
    }

    public PatientConsentListPage listMyConsents(Actor actor, UUID tenantId, String decisionFilter,
                                               Instant cursorCreatedAt, UUID cursorId, int limit) {
        if ((cursorCreatedAt == null) != (cursorId == null)) {
            throw new IncidentException(400, "INVALID_CURSOR", "cursorCreatedAt and cursorId must both be present or absent");
        }
        int boundedLimit = Math.max(1, Math.min(limit <= 0 ? 20 : limit, 50));
        return identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
            JdbcTemplate tx = ctx.jdbc();
            Instant now = dbNowMicros(tx);
            StringBuilder sql = new StringBuilder("""
                SELECT c.id AS consent_id, c.request_id, c.decision, c.version, c.view_digest, c.patient_view::text AS pv_json,
                       c.decided_at, c.created_at, r.expires_at, r.status AS r_status, r.policy_version,
                       r.department_id, r.initiated_by_principal_id, r.approved_by_principal_id,
                       g.status AS g_status, g.generation AS g_gen, r.generation,
                       j.state AS j_state, j.version_snapshot::text AS vsnap
                FROM recovery_consent c
                JOIN recovery_review r ON r.tenant_id = c.tenant_id AND r.id = c.review_id
                JOIN incident_group g ON g.tenant_id = r.tenant_id AND g.id = r.group_id
                JOIN recovery_solve_job j ON j.tenant_id = r.tenant_id AND j.id = r.job_id
                WHERE c.tenant_id = ? AND c.patient_id = ?
                """);
            List<Object> params = new ArrayList<>();
            params.add(tenantId);
            params.add(ctx.identity().patientId());
            if (decisionFilter != null && !decisionFilter.isBlank()) {
                sql.append(" AND c.decision = ?");
                params.add(decisionFilter.trim().toUpperCase(Locale.ROOT));
            }
            if (cursorCreatedAt != null) {
                sql.append(" AND (c.created_at, c.id) < (?, ?)");
                params.add(OffsetDateTime.ofInstant(cursorCreatedAt, ZoneOffset.UTC));
                params.add(cursorId);
            }
            sql.append(" ORDER BY c.created_at DESC, c.id DESC LIMIT ?");
            params.add(boundedLimit + 1);

            PolicyRow policy = readPolicy(tx, tenantId);
            List<Map<String, Object>> rows = tx.queryForList(sql.toString(), params.toArray());
            boolean hasMore = rows.size() > boundedLimit;
            if (hasMore) rows = rows.subList(0, boundedLimit);

            List<PatientConsentView> items = new ArrayList<>(rows.size());
            for (var r : rows) {
                items.add(toPatientConsentView(tx, tenantId, r, policy, now));
            }
            Instant nextCreatedAt = hasMore && !items.isEmpty() ? items.getLast().createdAt() : null;
            UUID nextId = hasMore && !rows.isEmpty() ? (UUID) rows.getLast().get("consent_id") : null;
            return new PatientConsentListPage(items, nextCreatedAt, nextId, hasMore);
        });
    }

    public PatientConsentView getMyConsent(Actor actor, UUID tenantId, UUID requestId) {
        return identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
            JdbcTemplate tx = ctx.jdbc();
            Instant now = dbNowMicros(tx);
            var rows = tx.queryForList("""
                SELECT c.id, c.request_id, c.patient_id, c.decision, c.version, c.view_digest,
                       c.patient_view::text AS pv_json, c.decided_at, c.created_at,
                       r.expires_at, r.status AS r_status, r.policy_version,
                       r.department_id, r.initiated_by_principal_id, r.approved_by_principal_id,
                       g.status AS g_status, g.generation AS g_gen, r.generation,
                       j.state AS j_state, j.version_snapshot::text AS vsnap
                FROM recovery_consent c
                JOIN recovery_review r ON r.tenant_id = c.tenant_id AND r.id = c.review_id
                JOIN incident_group g ON g.tenant_id = r.tenant_id AND g.id = r.group_id
                JOIN recovery_solve_job j ON j.tenant_id = r.tenant_id AND j.id = r.job_id
                WHERE c.tenant_id = ? AND c.request_id = ?
                """, tenantId, requestId);
            if (rows.isEmpty() || !ctx.identity().patientId().equals(rows.getFirst().get("patient_id"))) {
                throw new IncidentException(404, "CONSENT_REQUEST_NOT_FOUND", "Consent request not found");
            }
            PolicyRow policy = readPolicy(tx, tenantId);
            return toPatientConsentView(tx, tenantId, rows.getFirst(), policy, now);
        });
    }

    // ---- Internal Helpers ----

    private PatientConsentView toPatientConsentView(JdbcTemplate tx, UUID tenantId, Map<String, Object> r,
                                                    PolicyRow policy, Instant now) {
        String storedDecision = (String) r.get("decision");
        Instant exp = ts(r.get("expires_at"));
        String effReview = computeEffectiveReviewState(tx, tenantId, r, policy, (String) r.get("r_status"), exp, now);
        String effDecision = storedDecision;
        if ("PENDING".equals(storedDecision)) {
            if ("EXPIRED".equals(effReview)) effDecision = "EXPIRED";
            else if (!"AWAITING_PATIENTS".equals(effReview)) effDecision = "SUPERSEDED";
        }
        List<PatientChangeItemView> items = deserialize(
            (String) r.get("pv_json"), new TypeReference<List<PatientChangeItemView>>() {});
        return new PatientConsentView(
            (UUID) r.get("request_id"), effDecision, ((Number) r.get("version")).longValue(),
            (String) r.get("view_digest"), exp, items, ts(r.get("decided_at")), ts(r.get("created_at")));
    }

    private void createPatientConsentRequestsInTx(JdbcTemplate tx, UUID tenantId, UUID reviewId, UUID planId,
                                                  String authDigest, Instant expiresAt, OffsetDateTime nowOdt) {
        String assignmentsJson = tx.queryForObject(
            "SELECT assignments::text FROM recovery_plan WHERE tenant_id = ? AND id = ?",
            String.class, tenantId, planId);
        List<PlanAssignmentView> all = deserialize(assignmentsJson, new TypeReference<List<PlanAssignmentView>>() {});
        List<PlanAssignmentView> changed = all.stream().filter(RecoveryAuthorizationService::isEffectivelyChanged).toList();

        // Map taskId -> (patientId, examCode, examName) and unitId -> human-readable resource label
        Map<UUID, List<PatientChangeItemView>> byPatient = buildAuthoritativePatientViewsInTx(tx, tenantId, changed);

        for (var entry : byPatient.entrySet()) {
            UUID patientId = entry.getKey();
            List<PatientChangeItemView> pItems = entry.getValue();
            String viewJson = serialize(pItems);
            String viewDigest = computePatientViewDigest(authDigest, patientId, pItems, expiresAt);
            UUID consentId = UUID.randomUUID();
            UUID requestId = UUID.randomUUID();
            tx.update("""
                INSERT INTO recovery_consent(
                    tenant_id, id, review_id, patient_id, request_id, view_digest, patient_view,
                    decision, version, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, 'PENDING', 1, ?, ?)
                """, tenantId, consentId, reviewId, patientId, requestId, viewDigest, viewJson, nowOdt, nowOdt);
        }
    }

    static Map<UUID, List<PatientChangeItemView>> buildAuthoritativePatientViewsInTx(
        JdbcTemplate tx, UUID tenantId, List<PlanAssignmentView> changed
    ) {
        Map<UUID, TaskPatientInfo> taskInfoMap = loadTaskPatientInfoStatic(tx, tenantId, changed);
        Map<UUID, String> unitLabelMap = loadUnitLabelsStatic(tx, tenantId, changed);

        Map<UUID, List<PatientChangeItemView>> byPatient = new TreeMap<>();
        for (PlanAssignmentView a : changed) {
            TaskPatientInfo info = taskInfoMap.get(a.taskId());
            if (info == null) throw new IncidentException(409, "STALE_RECOVERY_FACTS", "Task missing: " + a.taskId());
            List<String> origLabels = a.originalUnits() == null ? List.of()
                : a.originalUnits().stream().map(u -> unitLabelMap.getOrDefault(u.unitId(), u.resourceKind())).toList();
            List<String> propLabels = a.proposedUnits() == null ? List.of()
                : a.proposedUnits().stream().map(u -> unitLabelMap.getOrDefault(u.unitId(), u.resourceKind())).toList();
            byPatient.computeIfAbsent(info.patientId(), k -> new ArrayList<>()).add(
                new PatientChangeItemView(a.appointmentId(), a.taskId(), info.examCode(), info.examName(),
                    true, a.originalStart(), a.proposedStart(), a.proposedEnd(), origLabels, propLabels));
        }
        Map<UUID, List<PatientChangeItemView>> sorted = new TreeMap<>();
        for (var e : byPatient.entrySet()) {
            sorted.put(e.getKey(), e.getValue().stream()
                .sorted(Comparator.comparing(PatientChangeItemView::appointmentId).thenComparing(PatientChangeItemView::taskId))
                .toList());
        }
        return sorted;
    }

    private static boolean isReviewConsentCompleteInTx(JdbcTemplate tx, UUID tenantId, UUID reviewId,
                                                        List<UUID> expectedPatients, UUID approvedBy,
                                                        Instant now, Instant expiresAt) {
        if (approvedBy == null || expectedPatients == null || expectedPatients.isEmpty() || !now.isBefore(expiresAt)) {
            return false;
        }
        List<Map<String, Object>> rows = tx.queryForList("""
            SELECT c.patient_id, c.decision, c.decided_by_principal_id, p.patient_id AS principal_patient_id
            FROM recovery_consent c
            LEFT JOIN principal p ON p.tenant_id = c.tenant_id AND p.id = c.decided_by_principal_id
            WHERE c.tenant_id = ? AND c.review_id = ?
            """, tenantId, reviewId);
        Set<UUID> expectedSet = new HashSet<>(expectedPatients);
        Set<UUID> seenPatients = new HashSet<>();
        Set<UUID> acceptedSet = new HashSet<>();
        for (var r : rows) {
            UUID pid = (UUID) r.get("patient_id");
            seenPatients.add(pid);
            String d = (String) r.get("decision");
            if ("DECLINED".equals(d) || "REVOKED".equals(d)) return false;
            if ("ACCEPTED".equals(d)) {
                UUID principalPat = (UUID) r.get("principal_patient_id");
                if (principalPat == null || !pid.equals(principalPat)) return false;
                acceptedSet.add(pid);
            }
        }
        if (!seenPatients.equals(expectedSet)) return false;
        return acceptedSet.size() == expectedSet.size()
            && acceptedSet.containsAll(expectedSet)
            && expectedSet.containsAll(acceptedSet);
    }

    private record PolicyRow(boolean enabled, long policyVersion, String mode) {}
    private record TaskPatientInfo(UUID patientId, UUID departmentId, String examCode, String examName, Instant scheduledStart) {}
    private record ChangedScopeData(List<UUID> affectedPatients, Instant effectiveExpiresAt) {}

    private ChangedScopeData loadAuthoritativeChangedScope(JdbcTemplate tx, UUID tenantId, UUID deptId,
                                                             List<PlanAssignmentView> changed,
                                                             Instant planExp, Instant jobExp) {
        Instant minExp = planExp.isBefore(jobExp) ? planExp : jobExp;
        Set<UUID> patients = new TreeSet<>();
        List<UUID> apptIds = changed.stream().map(PlanAssignmentView::appointmentId).distinct().toList();
        List<UUID> taskIds = changed.stream().map(PlanAssignmentView::taskId).distinct().toList();

        String apptPlaceholders = String.join(",", Collections.nCopies(apptIds.size(), "?"));
        List<Object> apptParams = new ArrayList<>();
        apptParams.add(tenantId);
        apptParams.addAll(apptIds);
        List<Map<String, Object>> apptRows = tx.queryForList(
            "SELECT id, patient_id, status FROM appointment WHERE tenant_id = ? AND id IN (" + apptPlaceholders + ")",
            apptParams.toArray());
        Map<UUID, UUID> apptPatient = new HashMap<>();
        for (var r : apptRows) {
            apptPatient.put((UUID) r.get("id"), (UUID) r.get("patient_id"));
        }

        String taskPlaceholders = String.join(",", Collections.nCopies(taskIds.size(), "?"));
        List<Object> taskParams = new ArrayList<>();
        taskParams.add(tenantId);
        taskParams.addAll(taskIds);
        List<Map<String, Object>> taskRows = tx.queryForList("""
            SELECT t.id, t.appointment_id, t.department_id, hi.service_start, t.status
            FROM exam_task t
            JOIN hold_item hi ON (hi.tenant_id, hi.hold_id, hi.item_id) = (t.tenant_id, t.hold_id, t.item_id)
            WHERE t.tenant_id = ? AND t.id IN (""" + taskPlaceholders + ")",
            taskParams.toArray());
        Map<UUID, Instant> taskStart = new HashMap<>();
        for (var r : taskRows) {
            if (!deptId.equals(r.get("department_id"))) {
                throw new IncidentException(403, "CROSS_DEPARTMENT_DENIED",
                    "Changed exam task belongs to another department");
            }
            taskStart.put((UUID) r.get("id"), ts(r.get("service_start")));
        }

        for (PlanAssignmentView a : changed) {
            UUID p = apptPatient.get(a.appointmentId());
            Instant start = taskStart.get(a.taskId());
            if (p == null || start == null) {
                throw new IncidentException(409, "STALE_RECOVERY_FACTS", "Changed appointment/task no longer exists");
            }
            patients.add(p);
            Instant freezeCutoff = start.minusSeconds(RecoveryPlanService.FREEZE_WINDOW_SECONDS);
            if (freezeCutoff.isBefore(minExp)) {
                minExp = freezeCutoff;
            }
            if (a.proposedStart() != null) {
                Instant propFreeze = a.proposedStart().minusSeconds(RecoveryPlanService.FREEZE_WINDOW_SECONDS);
                if (propFreeze.isBefore(minExp)) {
                    minExp = propFreeze;
                }
            }
        }
        return new ChangedScopeData(List.copyOf(patients), CanonicalHoldPlan.truncateToMicros(minExp));
    }

    private static Map<UUID, TaskPatientInfo> loadTaskPatientInfoStatic(JdbcTemplate tx, UUID tenantId, List<PlanAssignmentView> changed) {
        List<UUID> taskIds = changed.stream().map(PlanAssignmentView::taskId).distinct().toList();
        String placeholders = String.join(",", Collections.nCopies(taskIds.size(), "?"));
        List<Object> params = new ArrayList<>();
        params.add(tenantId);
        params.addAll(taskIds);
        List<Map<String, Object>> rows = tx.queryForList("""
            SELECT t.id AS task_id, a.patient_id, t.department_id, hi.service_start,
                   e.code AS exam_code, e.name AS exam_name
            FROM exam_task t
            JOIN appointment a ON a.tenant_id = t.tenant_id AND a.id = t.appointment_id
            JOIN hold_item hi ON (hi.tenant_id, hi.hold_id, hi.item_id) = (t.tenant_id, t.hold_id, t.item_id)
            JOIN exam_order_rule_binding rb ON (rb.tenant_id, rb.order_id, rb.revision, rb.item_id) = (hi.tenant_id, hi.order_id, hi.order_revision, hi.item_id)
            JOIN exam_item e ON e.tenant_id = rb.tenant_id AND e.id = rb.exam_item_id
            WHERE t.tenant_id = ? AND t.id IN (""" + placeholders + ")", params.toArray());
        Map<UUID, TaskPatientInfo> map = new HashMap<>();
        for (var r : rows) {
            map.put((UUID) r.get("task_id"), new TaskPatientInfo(
                (UUID) r.get("patient_id"),
                (UUID) r.get("department_id"),
                (String) r.get("exam_code"),
                (String) r.get("exam_name"),
                ts(r.get("service_start"))));
        }
        return map;
    }

    private static Map<UUID, String> loadUnitLabelsStatic(JdbcTemplate tx, UUID tenantId, List<PlanAssignmentView> changed) {
        Set<UUID> unitIds = new HashSet<>();
        for (PlanAssignmentView a : changed) {
            if (a.originalUnits() != null) a.originalUnits().forEach(u -> unitIds.add(u.unitId()));
            if (a.proposedUnits() != null) a.proposedUnits().forEach(u -> unitIds.add(u.unitId()));
        }
        if (unitIds.isEmpty()) return Map.of();
        String placeholders = String.join(",", Collections.nCopies(unitIds.size(), "?"));
        List<Object> params = new ArrayList<>();
        params.add(tenantId);
        params.addAll(unitIds);
        List<Map<String, Object>> rows = tx.queryForList("""
            SELECT id, resource_kind || '#unit-' || unit_index AS label
            FROM resource_capacity_unit
            WHERE tenant_id = ? AND id IN (""" + placeholders + ")",
            params.toArray());
        Map<UUID, String> labels = new HashMap<>();
        for (var r : rows) {
            labels.put((UUID) r.get("id"), (String) r.get("label"));
        }
        return labels;
    }

    private static boolean isEffectivelyChanged(PlanAssignmentView a) {
        if (a.unresolved()) return false;
        if (!Objects.equals(a.originalStart(), a.proposedStart())) return true;
        List<String> orig = a.originalUnits() == null ? List.of()
            : a.originalUnits().stream().map(u -> u.resourceKind() + ":" + u.unitId()).sorted().toList();
        List<String> prop = a.proposedUnits() == null ? List.of()
            : a.proposedUnits().stream().map(u -> u.resourceKind() + ":" + u.unitId()).sorted().toList();
        return !orig.equals(prop);
    }

    private String computeScopeDigest(JdbcTemplate tx, UUID tenantId, UUID groupId, String vsnapText,
                                      PolicyRow policy, UUID deptId, List<PlanAssignmentView> changed) {
        return computeScopeDigestStatic(deptId, policy.policyVersion(), vsnapText, changed);
    }

    static String computeScopeDigestStatic(UUID deptId, long policyVersion, String vsnapText,
                                           List<PlanAssignmentView> changed) {
        StringBuilder sb = new StringBuilder();
        sb.append(deptId).append('|').append(policyVersion).append('|').append(vsnapText);
        changed.stream()
            .sorted(Comparator.comparing(PlanAssignmentView::appointmentId).thenComparing(PlanAssignmentView::taskId))
            .forEach(a -> {
                sb.append('|').append(a.appointmentId()).append(':').append(a.taskId())
                    .append(':').append(a.originalStart()).append("->").append(a.proposedStart())
                    .append(':').append(a.proposedEnd());
                if (a.quantityDemands() != null) {
                    new TreeMap<>(a.quantityDemands()).forEach((k, v) -> sb.append(',').append(k).append('=').append(v));
                }
            });
        return sha256(sb.toString());
    }

    static String computeAuthDigest(UUID tenantId, UUID groupId, long generation, UUID jobId, UUID planId,
                                    String planDigest, String scopeDigest, List<UUID> sortedPatients,
                                    long policyVersion, Instant expiresAt) {
        StringBuilder sb = new StringBuilder();
        sb.append(AUTH_DIGEST_PREFIX).append('|')
            .append(tenantId).append('|').append(groupId).append('|').append(generation).append('|')
            .append(jobId).append('|').append(planId).append('|').append(planDigest).append('|')
            .append(scopeDigest).append('|').append(policyVersion).append('|')
            .append(CanonicalHoldPlan.truncateToMicros(expiresAt).toEpochMilli()).append('|')
            .append(CanonicalHoldPlan.truncateToMicros(expiresAt).getNano());
        for (UUID p : sortedPatients) {
            sb.append('|').append(p);
        }
        return sha256(sb.toString());
    }

    static String computePatientViewDigest(String authDigest, UUID patientId,
                                           List<PatientChangeItemView> items, Instant expiresAt) {
        StringBuilder sb = new StringBuilder();
        sb.append(PATIENT_VIEW_DIGEST_PREFIX).append('|').append(authDigest).append('|').append(patientId)
            .append('|').append(expiresAt.getEpochSecond()).append('.').append(expiresAt.getNano());
        for (PatientChangeItemView item : items) {
            sb.append('|').append(item.appointmentId()).append(':').append(item.taskId())
                .append(':').append(item.examCode()).append(':').append(item.examName())
                .append(':').append(item.changed()).append(':').append(item.originalStart())
                .append("->").append(item.proposedStart()).append("..").append(item.proposedEnd())
                .append(':').append(String.join(",", item.originalResources()))
                .append("->").append(String.join(",", item.proposedResources()));
        }
        return sha256(sb.toString());
    }

    private static String computeEffectiveReviewState(JdbcTemplate tx, UUID tenantId, Map<String, Object> r,
                                                      PolicyRow policy, String storedStatus, Instant exp, Instant now) {
        if (isTerminalReviewStatus(storedStatus)) return storedStatus;
        if (!now.isBefore(exp)) return "EXPIRED";
        long revPol = ((Number) r.get("policy_version")).longValue();
        if (policy == null || !policy.enabled() || policy.policyVersion() != revPol) return "STALE";
        long revGen = ((Number) r.get("generation")).longValue();
        long gGen = ((Number) r.get("g_gen")).longValue();
        if (revGen != gGen || !"INPUT_READY".equals(r.get("g_status")) || !"READY".equals(r.get("j_state"))) {
            return "STALE";
        }
        UUID deptId = (UUID) r.get("department_id");
        UUID initBy = (UUID) r.get("initiated_by_principal_id");
        UUID appBy = (UUID) r.get("approved_by_principal_id");
        if (deptId != null && initBy != null && !isPrincipalActiveOperatorInDept(tx, tenantId, initBy, deptId)) {
            return "STALE";
        }
        if (deptId != null && appBy != null && !isPrincipalActiveOperatorInDept(tx, tenantId, appBy, deptId)) {
            return "STALE";
        }
        String vsnap = (String) r.get("vsnap");
        if (IncidentService.isRecoveryJobSnapshotStaleInTx(tx, tenantId, vsnap)) {
            return "STALE";
        }
        return storedStatus;
    }

    private static boolean isTerminalReviewStatus(String s) {
        return "COMMITTED".equals(s) || "REJECTED".equals(s) || "WITHDRAWN".equals(s) || "REVOKED".equals(s)
            || "DECLINED".equals(s) || "EXPIRED".equals(s) || "STALE".equals(s);
    }

    private static long closeReviewAsTerminal(JdbcTemplate tx, UUID tenantId, UUID reviewId, long currentVersion,
                                              String terminalStatus, String reasonCode, String reasonDetail, Instant now) {
        long nextVer = currentVersion + 1;
        OffsetDateTime nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        tx.update("""
            UPDATE recovery_review
            SET status = ?, reason_code = ?, reason_detail = ?, closed_at = ?, version = ?, updated_at = ?
            WHERE tenant_id = ? AND id = ? AND version = ?
            """, terminalStatus, reasonCode, reasonDetail, nowOdt, nextVer, nowOdt, tenantId, reviewId, currentVersion);
        String consentTerminal = "EXPIRED".equals(terminalStatus) ? "EXPIRED" : "SUPERSEDED";
        tx.update("""
            UPDATE recovery_consent
            SET decision = ?, updated_at = ?
            WHERE tenant_id = ? AND review_id = ? AND decision = 'PENDING'
            """, consentTerminal, nowOdt, tenantId, reviewId);
        return nextVer;
    }

    private static void lazyCloseInactiveReviewsOnGroup(JdbcTemplate tx, UUID tenantId, UUID groupId,
                                                        PolicyRow livePolicy, Instant now) {
        List<Map<String, Object>> active = tx.queryForList("""
            SELECT r.id, r.version, r.status, r.expires_at, r.generation, r.policy_version,
                   r.department_id, r.initiated_by_principal_id, r.approved_by_principal_id,
                   g.status AS g_status, g.generation AS g_gen,
                   j.state AS j_state, j.version_snapshot::text AS vsnap
            FROM recovery_review r
            JOIN incident_group g ON g.tenant_id = r.tenant_id AND g.id = r.group_id
            JOIN recovery_solve_job j ON j.tenant_id = r.tenant_id AND j.id = r.job_id
            WHERE r.tenant_id = ? AND r.group_id = ?
              AND r.status IN ('SUBMITTED', 'AWAITING_PATIENTS', 'AUTHORIZED_PENDING_COMMIT')
            FOR UPDATE OF r
            """, tenantId, groupId);
        for (var r : active) {
            UUID rid = (UUID) r.get("id");
            long ver = ((Number) r.get("version")).longValue();
            String stored = (String) r.get("status");
            Instant exp = ts(r.get("expires_at"));
            String eff = computeEffectiveReviewState(tx, tenantId, r, livePolicy, stored, exp, now);
            if ("EXPIRED".equals(eff) || "STALE".equals(eff)) {
                closeReviewAsTerminal(tx, tenantId, rid, ver, eff, eff,
                    "Lazily closed inactive review before new submission", now);
            }
        }
    }

    private static PolicyRow lockPolicy(JdbcTemplate tx, UUID tenantId) {
        var rows = tx.queryForList(
            "SELECT enabled, policy_version, mode FROM recovery_approval_policy WHERE tenant_id = ? FOR SHARE",
            tenantId);
        if (rows.isEmpty()) return null;
        var r = rows.getFirst();
        return new PolicyRow((Boolean) r.get("enabled"), ((Number) r.get("policy_version")).longValue(), (String) r.get("mode"));
    }

    private static PolicyRow readPolicy(JdbcTemplate tx, UUID tenantId) {
        var rows = tx.queryForList(
            "SELECT enabled, policy_version, mode FROM recovery_approval_policy WHERE tenant_id = ?",
            tenantId);
        if (rows.isEmpty()) return null;
        var r = rows.getFirst();
        return new PolicyRow((Boolean) r.get("enabled"), ((Number) r.get("policy_version")).longValue(), (String) r.get("mode"));
    }

    private static boolean isPrincipalActiveOperatorInDept(JdbcTemplate tx, UUID tenantId, UUID principalId, UUID deptId) {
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

    private UUID resolveCanonicalGroupInTx(JdbcTemplate tx, UUID tenantId, UUID startGroupId) {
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

    private boolean hasCrossDepartmentImpacts(JdbcTemplate tx, UUID tenantId, String inputSnapText, UUID deptId) {
        if (inputSnapText == null || inputSnapText.isBlank()) return false;
        try {
            JsonNode root = mapper.readTree(inputSnapText);
            JsonNode impactedAppts = root.get("impactedAppointments");
            if (impactedAppts == null || !impactedAppts.isArray() || impactedAppts.isEmpty()) return false;
            List<UUID> ids = new ArrayList<>();
            for (JsonNode n : impactedAppts) {
                JsonNode idNode = n.isTextual() ? n : n.get("appointmentId");
                if (idNode != null && idNode.isTextual()) ids.add(UUID.fromString(idNode.asText()));
            }
            if (ids.isEmpty()) return false;
            String ph = String.join(",", Collections.nCopies(ids.size(), "?"));
            List<Object> params = new ArrayList<>();
            params.add(tenantId);
            params.addAll(ids);
            params.add(deptId);
            Integer foreign = tx.queryForObject(
                "SELECT COUNT(*) FROM exam_task WHERE tenant_id = ? AND appointment_id IN (" + ph + ") AND department_id <> ?",
                Integer.class, params.toArray());
            return foreign != null && foreign > 0;
        } catch (Exception e) {
            throw new IncidentException(500, "SNAPSHOT_PARSE_ERROR", "Failed to parse incident input snapshot");
        }
    }

    private <T> T findReceipt(JdbcTemplate tx, UUID tenantId, UUID principalId, String opType,
                              String key, String expectedReqDigest, Class<T> type) {
        var rows = tx.queryForList("""
            SELECT request_digest, http_status, response_body::text AS body
            FROM recovery_decision
            WHERE tenant_id = ? AND principal_id = ? AND operation_type = ? AND idempotency_key = ?
            """, tenantId, principalId, opType, key);
        if (rows.isEmpty()) return null;
        var r = rows.getFirst();
        if (!expectedReqDigest.equals(r.get("request_digest"))) {
            throw new IncidentException(409, "IDEMPOTENCY_CONFLICT",
                "Idempotency-Key already used with a different request payload");
        }
        int status = ((Number) r.get("http_status")).intValue();
        if (status >= 400) {
            Map<String, Object> err = deserialize((String) r.get("body"), new TypeReference<Map<String, Object>>() {});
            throw new IncidentException(status, Objects.toString(err.get("code"), "IDEMPOTENT_REPLAY_ERROR"),
                Objects.toString(err.get("message"), "Previous request failed"));
        }
        return deserialize((String) r.get("body"), type);
    }

    private void insertDecisionReceipt(JdbcTemplate tx, UUID tenantId, UUID principalId, String opType,
                                       String key, String reqDigest, UUID reviewId, UUID consentId,
                                       String authOrViewDigest, String action,
                                       Long verBefore, Long verAfter, Long decisionVer,
                                       String reasonCode, int httpStatus, Object body) {
        String bodyJson = serialize(body);
        tx.update("""
            INSERT INTO recovery_decision(
                tenant_id, principal_id, operation_type, idempotency_key, request_digest,
                review_id, consent_id, auth_or_view_digest, action,
                object_version_before, object_version_after, decision_version,
                reason_code, http_status, response_body, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, clock_timestamp())
            """,
            tenantId, principalId, opType, key, reqDigest,
            reviewId, consentId, authOrViewDigest, action,
            verBefore, verAfter, decisionVer,
            reasonCode, httpStatus, bodyJson);
    }

    private static <T> T unwrapOutcome(TxOutcome<T> outcome) {
        if (outcome.errorCode() != null) {
            throw new IncidentException(outcome.httpStatus(), outcome.errorCode(), outcome.errorMessage());
        }
        return outcome.body();
    }

    private static IncidentException mapIntegrityConflict(DataIntegrityViolationException ex, String msg) {
        String s = ex.getMessage() != null ? ex.getMessage() : "";
        if (s.contains("ux_recovery_review_active_group")) {
            return new IncidentException(409, "ACTIVE_REVIEW_EXISTS", "Active review already exists for group");
        }
        if (s.contains("recovery_review_tenant_id_plan_id_key")) {
            return new IncidentException(409, "PLAN_ALREADY_REVIEWED", "Plan already has a review record");
        }
        if (s.contains("recovery_decision_pkey")) {
            return new IncidentException(409, "IDEMPOTENCY_CONFLICT", "Concurrent idempotent request conflict");
        }
        return new IncidentException(409, "CONCURRENT_CONFLICT", msg);
    }

    private static Instant dbNowMicros(JdbcTemplate tx) {
        OffsetDateTime odt = tx.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class);
        if (odt == null) {
            throw new IdentityService.ClockUncertain(0L, Instant.EPOCH, Instant.EPOCH, "RecoveryAuthorizationService.dbNow");
        }
        return CanonicalHoldPlan.truncateToMicros(odt.toInstant());
    }

    private static int countAcceptedConsents(JdbcTemplate tx, UUID tenantId, UUID reviewId) {
        Integer c = tx.queryForObject(
            "SELECT COUNT(*) FROM recovery_consent WHERE tenant_id = ? AND review_id = ? AND decision = 'ACCEPTED'",
            Integer.class, tenantId, reviewId);
        return c == null ? 0 : c;
    }

    private static Instant ts(Object val) {
        if (val == null) return null;
        if (val instanceof Instant i) return i;
        if (val instanceof Timestamp t) return t.toInstant();
        if (val instanceof OffsetDateTime odt) return odt.toInstant();
        return Instant.parse(val.toString());
    }

    private String serialize(Object obj) {
        try {
            return mapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException("JSON serialization failed", e);
        }
    }

    private <T> T deserialize(String json, Class<T> type) {
        try {
            return mapper.readValue(json, type);
        } catch (Exception e) {
            throw new IllegalStateException("JSON deserialization failed", e);
        }
    }

    private <T> T deserialize(String json, TypeReference<T> type) {
        try {
            return mapper.readValue(json, type);
        } catch (Exception e) {
            throw new IllegalStateException("JSON deserialization failed", e);
        }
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
            byte[] digest = md.digest();
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte x : digest) {
                hex.append(Character.forDigit((x >>> 4) & 0xf, 16));
                hex.append(Character.forDigit(x & 0xf, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
