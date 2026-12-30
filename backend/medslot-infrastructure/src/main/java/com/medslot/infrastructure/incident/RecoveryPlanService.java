package com.medslot.infrastructure.incident;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.medslot.domain.incident.RecoveryModel;
import com.medslot.domain.incident.RecoveryModel.*;
import com.medslot.infrastructure.booking.CanonicalHoldPlan;
import com.medslot.infrastructure.booking.HoldEventEnvelope;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.incident.IncidentService.IncidentException;
import com.medslot.infrastructure.incident.RecoveryDomainBuilder.*;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Authoritative Module 7 recovery suggestion service & durable worker (D-M07-02 r2 §7～§13, ADR-004 #recovery-solve):
 * - Uses {@link RecoveryDomainBuilder} for single-RR batched authoritative facts, exact continuous-interval domains,
 *   multi-device/staff/unit/offset/calendar/stock/quota/Hold/V47-delta enforcement, and true L0/L1/L2 bounded expansion.
 * - Independently verifies every returned suggestion via {@link RawFactRecoveryVerifier} directly against raw PG facts.
 * - Enforces {@code proofFormat=2} on GET/reuse, zero booking/balance mutations, and fenced atomic persistence.
 */
public final class RecoveryPlanService {
    public static final long FREEZE_WINDOW_SECONDS = 900L;     // 15 minutes (ADR-004 #recovery-solve)
    public static final long MAX_PLAN_VALIDITY_SECONDS = 300L; // 300 seconds (ADR-004 #recovery-solve)
    public static final int LEASE_SECONDS = 30;
    public static final int MAX_ATTEMPTS = 3;
    public static final long DEFAULT_TOTAL_BUDGET_MS = 10_000L;
    public static final long VERIFY_RESERVE_MS = 500L;
    private static final int[] BACKOFF_SECONDS = {2, 10, 30};

    private static final ObjectMapper MAPPER = new ObjectMapper()
        .registerModule(new JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    public enum SolveFaultPoint {
        AFTER_CLAIM,
        AFTER_FIRST_PLAN_INSERT,
        BEFORE_JOB_COMPLETE
    }

    @FunctionalInterface
    public interface SolveFaultHook {
        void check(SolveFaultPoint point, UUID tenantId, UUID jobId, long fence);
    }

    private static final class StaleSolveRollbackException extends RuntimeException {
        StaleSolveRollbackException(String msg) { super(msg); }
    }

    public record GenerateJobResponse(
        int httpStatus,
        UUID jobId,
        UUID groupId,
        long generation,
        String state,
        boolean reusedExisting
    ) {}

    public record ResourceUnitMappingView(
        String resourceKind,
        UUID parentId,
        UUID unitId,
        Instant start,
        Instant end
    ) {}

    public record PlanAssignmentView(
        UUID taskId,
        UUID appointmentId,
        boolean changed,
        boolean unresolved,
        Instant originalStart,
        Instant proposedStart,
        Instant proposedEnd,
        String choiceId,
        long absTimeShiftUs,
        int changedResourceSlots,
        List<ResourceUnitMappingView> originalUnits,
        List<ResourceUnitMappingView> proposedUnits,
        Map<String, Long> quantityDemands
    ) {}

    public record RecoveryPlanView(
        UUID planId,
        int rank,
        String planDigest,
        String changeSignature,
        int recoveredAppointments,
        int damagedAppointments,
        int recoveredTargetTasks,
        int totalTargetTasks,
        int changedPatients,
        long totalAbsShiftUs,
        int changedResourceSlots,
        long sameDayWaitingUs,
        long totalSoftPenalty,
        Instant expiresAt,
        List<PlanAssignmentView> assignments,
        List<String> unresolvedAppointments
    ) {}

    public record RecoveryJobDetail(
        UUID jobId,
        UUID incidentId,
        UUID groupId,
        long generation,
        String state,
        String effectiveState,
        boolean stale,
        String staleReason,
        Instant t0Utc,
        Instant expiresAt,
        String factsDigest,
        String inputDigest,
        String domainDigest,
        String proofLevel,
        int scopeLayers,
        String truncationReason,
        String statusReason,
        boolean hasCrossDepartmentImpacts,
        List<RecoveryPlanView> plans
    ) {}

    public record ClaimedSolveJob(UUID tenantId, UUID jobId, UUID groupId, long generation, long fence, int attemptCount) {}
    public record SolveTickSummary(int claimed, int ready, int partial, int manualRequired, int stale, int failed) {}

    private final DataSource dataSource;
    private final JdbcTemplate jdbc;
    private final IdentityService identity;
    private final TransactionalOutbox outbox;
    private final RecoverySubprocessClient solverClient;
    private final RecoveryDomainBuilder domainBuilder;

    public RecoveryPlanService(DataSource dataSource, IdentityService identity, TransactionalOutbox outbox) {
        this(dataSource, identity, outbox, new RecoverySubprocessClient());
    }

    public RecoveryPlanService(DataSource dataSource, IdentityService identity, TransactionalOutbox outbox,
                               RecoverySubprocessClient solverClient) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.jdbc = new JdbcTemplate(dataSource);
        this.identity = Objects.requireNonNull(identity);
        this.outbox = Objects.requireNonNull(outbox);
        this.solverClient = Objects.requireNonNull(solverClient);
        this.domainBuilder = new RecoveryDomainBuilder(dataSource);
    }

    public RecoveryDomainBuilder domainBuilder() { return domainBuilder; }
    public RecoverySubprocessClient solverClient() { return solverClient; }

    /**
     * POST /api/tenants/{tenantId}/incidents/{incidentId}/recovery-plans (§9.3 & §11.2):
     * Enqueues or reuses a proofFormat=2 recovery solve job for the operator's authorized incident group generation.
     */
    public GenerateJobResponse requestRecoveryPlans(Actor actor, UUID tenantId, UUID incidentId,
                                                    UUID idempotencyKey, long expectedGeneration) {
        if (incidentId == null || idempotencyKey == null || expectedGeneration < 1) {
            throw new IncidentException(400, "INVALID_REQUEST", "incidentId, Idempotency-Key, and expectedGeneration >= 1 are required");
        }
        String payloadHash = hashStrings("GEN_RECOVERY_PLANS", actor.id().toString(), incidentId.toString(), Long.toString(expectedGeneration));

        GenerateJobResponse replay=identity.withOperatorTransaction(actor,tenantId,ctx->{
            JdbcTemplate txJdbc = ctx.jdbc();
            var incRows = txJdbc.queryForList(
                "SELECT id, department_id, group_id FROM incident WHERE tenant_id = ? AND id = ?",
                tenantId, incidentId);
            if (incRows.isEmpty()) throw new IncidentException(404, "INCIDENT_NOT_FOUND", "Incident not found");
            if (!ctx.departmentId().equals(incRows.getFirst().get("department_id"))) {
                throw new IncidentException(403, "CROSS_DEPARTMENT_DENIED", "Incident belongs to another department");
            }

            // Actor-bound receipt check AFTER object-level authorization!
            var recRows = txJdbc.queryForList("""
                SELECT actor_principal_id, payload_hash, response_body::text AS body
                FROM incident_receipt
                WHERE tenant_id = ? AND operation_type = 'GENERATE_RECOVERY_PLANS' AND idempotency_key = ?
                """, tenantId, idempotencyKey);
            if (!recRows.isEmpty()) {
                var rec = recRows.getFirst();
                UUID owner = (UUID) rec.get("actor_principal_id");
                if (owner == null) {
                    throw new IncidentException(409, "LEGACY_RECEIPT_ACTOR_UNVERIFIED", "Legacy receipt has no actor");
                }
                if (!actor.id().equals(owner)) {
                    throw new IncidentException(409, "IDEMPOTENCY_KEY_OWNED_BY_OTHER", "Idempotency-Key bound to another principal");
                }
                if (!payloadHash.equals(rec.get("payload_hash"))) {
                    throw new IncidentException(409, "IDEMPOTENCY_CONFLICT", "Idempotency-Key reused with different payload");
                }
                return deserialize((String) rec.get("body"), GenerateJobResponse.class);
            }

            return null;
        });
        if(replay!=null)return replay;
        identity.admission().check(tenantId,actor.id(),com.medslot.infrastructure.overload.HighCostAdmission.Operation.RECOVERY_PLAN,2);
        return identity.withOperatorTransaction(actor, tenantId, ctx -> {
            JdbcTemplate txJdbc = ctx.jdbc();
            var incRows = txJdbc.queryForList(
                "SELECT id, department_id, group_id FROM incident WHERE tenant_id = ? AND id = ?",
                tenantId, incidentId);
            if (incRows.isEmpty()) throw new IncidentException(404, "INCIDENT_NOT_FOUND", "Incident not found");
            if (!ctx.departmentId().equals(incRows.getFirst().get("department_id"))) {
                throw new IncidentException(403, "CROSS_DEPARTMENT_DENIED", "Incident belongs to another department");
            }

            // Actor-bound receipt check AFTER object-level authorization!
            var recRows = txJdbc.queryForList("""
                SELECT actor_principal_id, payload_hash, response_body::text AS body
                FROM incident_receipt
                WHERE tenant_id = ? AND operation_type = 'GENERATE_RECOVERY_PLANS' AND idempotency_key = ?
                """, tenantId, idempotencyKey);
            if (!recRows.isEmpty()) {
                var rec = recRows.getFirst();
                UUID owner = (UUID) rec.get("actor_principal_id");
                if (owner == null) {
                    throw new IncidentException(409, "LEGACY_RECEIPT_ACTOR_UNVERIFIED", "Legacy receipt has no actor");
                }
                if (!actor.id().equals(owner)) {
                    throw new IncidentException(409, "IDEMPOTENCY_KEY_OWNED_BY_OTHER", "Idempotency-Key bound to another principal");
                }
                if (!payloadHash.equals(rec.get("payload_hash"))) {
                    throw new IncidentException(409, "IDEMPOTENCY_CONFLICT", "Idempotency-Key reused with different payload");
                }
                return deserialize((String) rec.get("body"), GenerateJobResponse.class);
            }

            UUID canonGroupId = resolveCanonicalGroupRead(txJdbc, tenantId, (UUID) incRows.getFirst().get("group_id"));
            var gRow = txJdbc.queryForMap("""
                SELECT status, generation, input_digest FROM incident_group
                WHERE tenant_id = ? AND id = ? FOR UPDATE
                """, tenantId, canonGroupId);
            long liveGen = ((Number) gRow.get("generation")).longValue();
            String gStatus = (String) gRow.get("status");
            if (liveGen != expectedGeneration) {
                throw new IncidentException(409, "GENERATION_CONFLICT",
                    "Expected generation " + expectedGeneration + " but live generation is " + liveGen);
            }
            if (!"INPUT_READY".equals(gStatus) && !"TRUNCATED".equals(gStatus)) {
                throw new IncidentException(409, "INPUT_NOT_READY", "Incident group status is " + gStatus);
            }

            // Reuse active QUEUED/RUNNING job or valid non-expired non-stale proofFormat=2 READY/PARTIAL job
            var existingJobs = txJdbc.queryForList("""
                SELECT id, state, expires_at, input_digest, domain_digest, version_snapshot::text AS vsnap
                FROM recovery_solve_job
                WHERE tenant_id = ? AND group_id = ? AND generation = ?
                ORDER BY created_at DESC LIMIT 1
                """, tenantId, canonGroupId, liveGen);
            if (!existingJobs.isEmpty()) {
                var ej = existingJobs.getFirst();
                String ejState = (String) ej.get("state");
                UUID ejId = (UUID) ej.get("id");
                boolean reusable = "QUEUED".equals(ejState) || "RUNNING".equals(ejState);
                if (!reusable && ("READY".equals(ejState) || "PARTIAL".equals(ejState))) {
                    Instant exp = ts(ej.get("expires_at"));
                    Instant now = CanonicalHoldPlan.truncateToMicros(
                        txJdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
                    boolean notExpired = exp != null && now.isBefore(exp);
                    boolean notStale = !IncidentService.isRecoveryJobSnapshotStaleInTx(txJdbc, tenantId, (String) ej.get("vsnap"))
                        && verifyPersistedPlansIntegrity(txJdbc, tenantId, canonGroupId, liveGen, ejId,
                            (String) ej.get("input_digest"), (String) ej.get("domain_digest"), exp) == null;
                    reusable = notExpired && notStale;
                }
                if (reusable) {
                    var resp = new GenerateJobResponse(202, ejId, canonGroupId, liveGen, ejState, true);
                    txJdbc.update("""
                        INSERT INTO incident_receipt(tenant_id, operation_type, idempotency_key, actor_principal_id, payload_hash, http_status, response_body)
                        VALUES (?, 'GENERATE_RECOVERY_PLANS', ?, ?, ?, 202, ?::jsonb)
                        """, tenantId, idempotencyKey, actor.id(), payloadHash, serialize(resp));
                    return resp;
                }
            }

            UUID newJobId = UUID.randomUUID();
            Instant now = CanonicalHoldPlan.truncateToMicros(
                txJdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
            txJdbc.update("""
                INSERT INTO recovery_solve_job(
                    tenant_id, id, group_id, generation, state, input_digest, policy_version, requested_by_principal_id, trigger_source
                ) VALUES (?, ?, ?, ?, 'QUEUED', ?, 'D-M07-02-r2', ?, 'MANUAL_OPERATOR')
                """, tenantId, newJobId, canonGroupId, liveGen, gRow.get("input_digest"), actor.id());

            outbox.append(tenantId.toString(),
                HoldEventEnvelope.recoverySolveQueuedEventId(tenantId, newJobId),
                HoldEventEnvelope.recoverySolveQueued(tenantId, newJobId, canonGroupId, liveGen, now));

            var resp = new GenerateJobResponse(202, newJobId, canonGroupId, liveGen, "QUEUED", false);
            txJdbc.update("""
                INSERT INTO incident_receipt(tenant_id, operation_type, idempotency_key, actor_principal_id, payload_hash, http_status, response_body)
                VALUES (?, 'GENERATE_RECOVERY_PLANS', ?, ?, ?, 202, ?::jsonb)
                """, tenantId, idempotencyKey, actor.id(), payloadHash, serialize(resp));
            return resp;
        });
    }

    /**
     * GET /api/tenants/{tenantId}/incidents/{incidentId}/recovery-plans/{jobId} (§9.3, §11.2, §13):
     * Read-only consistent verification: rejects legacy proofFormat < 2, hides stale/cross-dept plans without mutating DB.
     */
    public RecoveryJobDetail getRecoveryPlans(Actor actor, UUID tenantId, UUID incidentId, UUID jobId) {
        return identity.withOperatorTransaction(actor,tenantId,ctx->readRecoveryPlansInTx(ctx.jdbc(),ctx.identity(),tenantId,incidentId,jobId));
    }

    /** Lightweight object authorization before SSE admission; full authority/proof is still rechecked by page. */
    public void authorizeProgressInTx(JdbcTemplate j,IdentityService.Self self,UUID tenant,UUID incident,UUID job){
        if(!tenant.equals(self.tenantId())||!self.roles().contains("OPERATOR")||self.staffId()==null||self.departmentId()==null)throw new IdentityService.Denied();
        var rows=j.queryForList("SELECT department_id,group_id FROM incident WHERE tenant_id=? AND id=?",tenant,incident);
        if(rows.isEmpty())throw new IncidentException(404,"INCIDENT_NOT_FOUND","Incident not found");
        if(!self.departmentId().equals(rows.getFirst().get("department_id")))throw new IncidentException(403,"CROSS_DEPARTMENT_DENIED","Incident belongs to another department");
        UUID group=resolveCanonicalGroupRead(j,tenant,(UUID)rows.getFirst().get("group_id"));
        if(j.queryForList("SELECT id FROM recovery_solve_job WHERE tenant_id=? AND id=? AND group_id=?",tenant,job,group).isEmpty())throw new IncidentException(404,"RECOVERY_JOB_NOT_FOUND","Job not in incident group");
    }

    /** Same scoped authority/proof checks, reusable by short RR progress reads. */
    public RecoveryJobDetail readRecoveryPlansInTx(JdbcTemplate txJdbc,IdentityService.Self self,UUID tenantId,UUID incidentId,UUID jobId) {
        if(!tenantId.equals(self.tenantId()) || !self.roles().contains("OPERATOR") || self.staffId()==null || self.departmentId()==null)throw new IdentityService.Denied();
            var incRows = txJdbc.queryForList(
                "SELECT id, department_id, group_id FROM incident WHERE tenant_id = ? AND id = ?",
                tenantId, incidentId);
            if (incRows.isEmpty()) throw new IncidentException(404, "INCIDENT_NOT_FOUND", "Incident not found");
            if (!self.departmentId().equals(incRows.getFirst().get("department_id"))) {
                throw new IncidentException(403, "CROSS_DEPARTMENT_DENIED", "Incident belongs to another department");
            }
            UUID canonGroupId = resolveCanonicalGroupRead(txJdbc, tenantId, (UUID) incRows.getFirst().get("group_id"));

            var jRows = txJdbc.queryForList("""
                SELECT id, group_id, generation, state, t0_utc, expires_at,
                       facts_digest, input_digest, domain_digest, proof_level,
                       scope_layers, truncation_reason, status_reason, version_snapshot::text AS vsnap
                FROM recovery_solve_job
                WHERE tenant_id = ? AND id = ? AND group_id = ?
                """, tenantId, jobId, canonGroupId);
            if (jRows.isEmpty()) throw new IncidentException(404, "RECOVERY_JOB_NOT_FOUND", "Recovery solve job not found for this incident group");
            var j = jRows.getFirst();

            long jobGen = ((Number) j.get("generation")).longValue();
            String storedState = (String) j.get("state");
            Instant expiresAt = ts(j.get("expires_at"));
            Instant now = CanonicalHoldPlan.truncateToMicros(
                txJdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());

            var gRow = txJdbc.queryForMap(
                "SELECT status, generation FROM incident_group WHERE tenant_id = ? AND id = ?",
                tenantId, canonGroupId);
            long liveGen = ((Number) gRow.get("generation")).longValue();

            // Check cross-department impacts across BOTH incident_impact AND expanded scopeDepartmentIds (§13)!
            Integer crossDeptCnt = txJdbc.queryForObject("""
                SELECT count(*) FROM incident_impact
                WHERE tenant_id = ? AND group_id = ? AND generation = ? AND department_id <> ?
                """, Integer.class, tenantId, canonGroupId, jobGen, self.departmentId());
            boolean hasCrossDept = (crossDeptCnt != null && crossDeptCnt > 0)
                || hasCrossDeptInSnapshot((String) j.get("vsnap"), self.departmentId());

            boolean isStale = false;
            String staleReason = null;
            if (liveGen != jobGen || "SUPERSEDED".equals(gRow.get("status"))) {
                isStale = true;
                staleReason = "GROUP_GENERATION_SUPERSEDED";
            } else if ("READY".equals(storedState) || "PARTIAL".equals(storedState)) {
                String vsnap = (String) j.get("vsnap");
                if (!hasProofFormatV2(vsnap)) {
                    isStale = true;
                    staleReason = "LEGACY_PROOF_FORMAT_INCOMPLETE";
                } else if (expiresAt == null || !now.isBefore(expiresAt)) {
                    isStale = true;
                    staleReason = "PLAN_EXPIRED";
                } else if (IncidentService.isRecoveryJobSnapshotStaleInTx(txJdbc, tenantId, vsnap)) {
                    isStale = true;
                    staleReason = "AUTHORITATIVE_FACTS_DRIFTED";
                }
            }

            String effectiveState = isStale ? "STALE" : storedState;
            List<RecoveryPlanView> plans = List.of();
            if (!isStale && !hasCrossDept && ("READY".equals(storedState) || "PARTIAL".equals(storedState))) {
                var pRows = txJdbc.queryForList("""
                    SELECT id, rank, plan_digest, change_signature,
                           recovered_appointments, damaged_appointments,
                           recovered_target_tasks, total_target_tasks,
                           changed_patients, total_abs_shift_us, changed_resource_slots,
                           same_day_waiting_us, total_soft_penalty, expires_at,
                           assignments::text AS assignments_json, unresolved_items::text AS unres_json
                    FROM recovery_plan
                    WHERE tenant_id = ? AND job_id = ?
                    ORDER BY rank ASC
                    """, tenantId, jobId);
                String integrityErr = verifyLoadedPlanRows(
                    tenantId, canonGroupId, jobGen, jobId,
                    (String) j.get("input_digest"), (String) j.get("domain_digest"),
                    expiresAt, pRows);
                if (integrityErr != null) {
                    isStale = true;
                    staleReason = integrityErr;
                    effectiveState = "STALE";
                } else {
                    plans = mapPlanViews(pRows);
                }
            }

            return new RecoveryJobDetail(
                jobId, incidentId, canonGroupId, jobGen, storedState, effectiveState, isStale, staleReason,
                ts(j.get("t0_utc")), expiresAt, (String) j.get("facts_digest"), (String) j.get("input_digest"),
                (String) j.get("domain_digest"), (String) j.get("proof_level"),
                ((Number) j.get("scope_layers")).intValue(),
                (String) j.get("truncation_reason"), (String) j.get("status_reason"), hasCrossDept, plans);
    }

    /** Claims and executes 1 specific job triggered by RabbitMQ {@code RecoverySolveQueued} wakeup (§13). */
    public String processSpecificJobIfQueued(UUID tenantId, UUID jobId) {
        var claimed = jdbc.query("""
            WITH pick AS (
                SELECT tenant_id, id
                FROM recovery_solve_job
                WHERE tenant_id = ? AND id = ?
                  AND ((state = 'QUEUED' AND next_attempt_at <= clock_timestamp())
                    OR (state = 'RUNNING' AND lease_until <= clock_timestamp()))
                FOR UPDATE SKIP LOCKED
                LIMIT 1
            )
            UPDATE recovery_solve_job j
            SET state = 'RUNNING',
                lease_until = clock_timestamp() + (? * interval '1 second'),
                fence = j.fence + 1,
                attempt_count = j.attempt_count + 1,
                updated_at = clock_timestamp()
            FROM pick p
            WHERE (j.tenant_id, j.id) = (p.tenant_id, p.id)
            RETURNING j.tenant_id, j.id, j.group_id, j.generation, j.fence, j.attempt_count
            """, (rs, n) -> new ClaimedSolveJob(
                rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                rs.getLong(4), rs.getLong(5), rs.getInt(6)),
            tenantId, jobId, LEASE_SECONDS);
        if (claimed.isEmpty()) return "SKIPPED";
        var job = claimed.getFirst();
        try {
            return processClaimedJob(job, null, null);
        } catch (Exception ex) {
            scheduleRetryOrUnknown(job, ex.getMessage());
            return "FAILED";
        }
    }

    /** Claims and executes 1 due recovery_solve_job (called by PG fallback sweeper or tests). */
    public SolveTickSummary runOneSolveTick() {
        return runOneSolveTick(null, null);
    }

    public SolveTickSummary runOneSolveTick(SolveFaultHook faultHook, String solverTestFaultEnv) {
        var claimed = jdbc.query("""
            WITH pick AS (
                SELECT tenant_id, id
                FROM recovery_solve_job
                WHERE (state = 'QUEUED' AND next_attempt_at <= clock_timestamp())
                   OR (state = 'RUNNING' AND lease_until <= clock_timestamp())
                ORDER BY updated_at ASC, tenant_id ASC, id ASC
                FOR UPDATE SKIP LOCKED
                LIMIT 1
            )
            UPDATE recovery_solve_job j
            SET state = 'RUNNING',
                lease_until = clock_timestamp() + (? * interval '1 second'),
                fence = j.fence + 1,
                attempt_count = j.attempt_count + 1,
                updated_at = clock_timestamp()
            FROM pick p
            WHERE (j.tenant_id, j.id) = (p.tenant_id, p.id)
            RETURNING j.tenant_id, j.id, j.group_id, j.generation, j.fence, j.attempt_count
            """, (rs, n) -> new ClaimedSolveJob(
                rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                rs.getLong(4), rs.getLong(5), rs.getInt(6)),
            LEASE_SECONDS);

        int ready = 0, partial = 0, manual = 0, stale = 0, failed = 0;
        for (var job : claimed) {
            try {
                if(faultHook!=null)faultHook.check(SolveFaultPoint.AFTER_CLAIM,job.tenantId(),job.jobId(),job.fence());
                String out = processClaimedJob(job, faultHook, solverTestFaultEnv);
                switch (out) {
                    case "READY" -> ready++;
                    case "PARTIAL" -> partial++;
                    case "MANUAL_REQUIRED" -> manual++;
                    case "STALE" -> stale++;
                    default -> failed++;
                }
            } catch (Exception ex) {
                failed++;
                scheduleRetryOrUnknown(job, ex.getMessage());
            }
        }
        return new SolveTickSummary(claimed.size(), ready, partial, manual, stale, failed);
    }

    /**
     * Executes full L0 -> L1 -> L2 bounded local recovery outside DB transaction with shared deadline
     * and mandatory {@link RawFactRecoveryVerifier} verification (§12.3 & §13).
     */
    public String processClaimedJob(ClaimedSolveJob job, SolveFaultHook faultHook, String solverTestFaultEnv) {
        long deadlineNs = System.nanoTime() + DEFAULT_TOTAL_BUDGET_MS * 1_000_000L;
        var extraExpandedAppts = new LinkedHashSet<UUID>();
        Instant fixedT0 = null;

        CompiledDomain bestCompiled = null;
        List<RecoverySolution> bestSolutions = List.of();
        String bestProofLevel = "NONE";
        String bestStatusReason = "NO_SOLUTION";
        int bestScopeLayers = 0;
        String bestTruncReason = null;
        boolean solverFaulted = false;

        for (int depth = 0; depth <= RecoveryDomainBuilder.MAX_EXPANSION_LAYERS; depth++) {
            RawFacts rawFacts = domainBuilder.readAuthoritativeFacts(
                job.tenantId(), job.groupId(), job.generation(), extraExpandedAppts, depth, fixedT0);
            if (rawFacts == null) {
                return markJobStaleFenced(job, "GROUP_SUPERSEDED_DURING_READ");
            }
            if (fixedT0 == null) fixedT0 = rawFacts.t0Utc();

            if (rawFacts.malformedRuleDetected()) {
                var emptyCompiled = domainBuilder.compileDomain(rawFacts, 32);
                return commitResult(job, emptyCompiled, depth, "UNKNOWN", rawFacts.malformedRuleReason(),
                    "RULE_VALIDATION_FAILED", List.of(), rawFacts.truncationReason(), faultHook);
            }

            if (rawFacts.appointments().isEmpty()) {
                var emptyCompiled = domainBuilder.compileDomain(rawFacts, 32);
                return commitResult(job, emptyCompiled, 0, "READY", "NO_AFFECTED_TASKS",
                    "TRIVIAL_EMPTY_V2", List.of(), null, faultHook);
            }

            // If ALL damaged appointments are forced unresolved (e.g., all frozen or unrecoverable legacy constraints)
            boolean anyDamaged = rawFacts.appointments().values().stream().anyMatch(RawAppointmentFact::damaged);
            boolean allForcedUnres = rawFacts.appointments().values().stream()
                .filter(RawAppointmentFact::damaged).allMatch(RawAppointmentFact::forceUnresolved);
            if (anyDamaged && allForcedUnres) {
                var frozenCompiled = domainBuilder.compileDomain(rawFacts, 32);
                return commitResult(job, frozenCompiled, depth, "MANUAL_REQUIRED", "ALL_DAMAGED_FROZEN_OR_UNRECOVERABLE",
                    "FROZEN_CHECK_V2", List.of(), frozenCompiled.truncationReason(), faultHook);
            }

            boolean fullRecoveredThisLayer = false;
            CompiledDomain layerCompiled = null;
            List<RecoverySolution> layerVerifiedSolutions = List.of();
            String layerProof = "NONE";
            String layerReason = "DOMAIN_INFEASIBLE";

            for (int cap : new int[]{32, 128}) {
                long remMs = Math.max(0L, (deadlineNs - System.nanoTime()) / 1_000_000L - VERIFY_RESERVE_MS);
                if (remMs < 200L) {
                    layerReason = "SHARED_BUDGET_EXHAUSTED";
                    break;
                }
                CompiledDomain compiled = domainBuilder.compileDomain(rawFacts, cap);
                layerCompiled = compiled;

                var clientOut = solverClient.solve(compiled.problem(), 3, remMs, solverTestFaultEnv);
                var solveRes = clientOut.result();
                String workerTag = clientOut.workerPid() > 0
                    ? clientOut.engineTag() + ":pid=" + clientOut.workerPid() + ":" + solveRes.status().name()
                    : clientOut.engineTag() + ":" + solveRes.status().name();
                layerProof = workerTag.length() > 32 ? workerTag.substring(0, 32) : workerTag;
                layerReason = solveRes.reason();

                if (solveRes.status() == RecoveryStatus.SOLVER_FAULT || solveRes.status() == RecoveryStatus.UNKNOWN) {
                    solverFaulted = true;
                    break;
                }

                // Mandatory independent RawFactRecoveryVerifier check on EVERY solution (§13)!
                var verifiedBatch = new ArrayList<RecoverySolution>();
                var seenBizSigs = new HashSet<String>();
                boolean anyRawVerifyFail = false;
                String rawVerifyFailReason = null;
                for (var sol : solveRes.solutions()) {
                    var modelVer = RecoveryModel.verify(compiled.problem(), sol);
                    if (!modelVer.valid()) {
                        anyRawVerifyFail = true;
                        rawVerifyFailReason = "MODEL_VERIFY_FAIL:" + modelVer.reason();
                        break;
                    }
                    var rawVer = RawFactRecoveryVerifier.verifyAgainstRawFacts(compiled, sol);
                    if (!rawVer.valid()) {
                        anyRawVerifyFail = true;
                        rawVerifyFailReason = "RAW_VERIFY_FAIL:" + rawVer.reason();
                        break;
                    }
                    String bizSig = RecoveryModel.computeCanonicalBusinessChangeSignature(
                        compiled.problem(), sol.chosenChoiceIdByTask(), sol.unresolvedAppointmentIds());
                    if (seenBizSigs.add(bizSig)) {
                        verifiedBatch.add(new RecoverySolution(
                            sol.chosenChoiceIdByTask(), sol.unresolvedAppointmentIds(), rawVer.recomputedObjective(), bizSig));
                    }
                }

                if (anyRawVerifyFail) {
                    return commitResult(job, compiled, depth, "UNKNOWN", rawVerifyFailReason,
                        "RAW_VERIFIER_REJECTED", List.of(), compiled.truncationReason(), faultHook);
                }

                if (!verifiedBatch.isEmpty()) {
                    layerVerifiedSolutions = verifiedBatch;
                    var top1 = verifiedBatch.getFirst();
                    // Keep strictly better layer result (or first valid result)
                    if (bestSolutions.isEmpty() || top1.objective().compareTo(bestSolutions.getFirst().objective()) < 0) {
                        bestCompiled = compiled;
                        bestSolutions = verifiedBatch;
                        bestProofLevel = layerProof;
                        bestStatusReason = layerReason;
                        bestScopeLayers = depth;
                        bestTruncReason = compiled.truncationReason();
                    }
                    if (top1.objective().unresolvedAppointments() == 0) {
                        fullRecoveredThisLayer = true;
                        break;
                    }
                }
                // If domain was NOT truncated at cap=32, cap=128 will be identical -> no need to re-solve!
                if (!compiled.truncated()) break;
            }

            if (bestCompiled == null && layerCompiled != null) {
                bestCompiled = layerCompiled;
                bestProofLevel = layerProof;
                bestStatusReason = layerReason;
                bestScopeLayers = depth;
                bestTruncReason = layerCompiled.truncationReason();
            }

            if (fullRecoveredThisLayer || solverFaulted || depth == RecoveryDomainBuilder.MAX_EXPANSION_LAYERS) {
                break;
            }

            // Remaining budget check before L(depth+1) blocker discovery
            long remMs = (deadlineNs - System.nanoTime()) / 1_000_000L - VERIFY_RESERVE_MS;
            if (remMs < 500L) {
                bestTruncReason = appendTrunc(bestTruncReason, "EXPANSION_BUDGET_EXHAUSTED");
                break;
            }

            // Determine seed appointments for blocker discovery:
            // Include unresolved damaged appointments AND already-expanded movable blockers (so L2 discovers C!)
            var seedForDiscovery = new LinkedHashSet<UUID>();
            if (!layerVerifiedSolutions.isEmpty()) {
                for (String u : layerVerifiedSolutions.getFirst().unresolvedAppointmentIds()) {
                    seedForDiscovery.add(UUID.fromString(u));
                }
            } else {
                for (var a : rawFacts.appointments().values()) {
                    if (a.damaged() && !a.forceUnresolved()) seedForDiscovery.add(a.appointmentId());
                }
            }
            seedForDiscovery.addAll(extraExpandedAppts);

            int currentTasks = rawFacts.appointments().values().stream().mapToInt(a -> a.tasks().size()).sum();
            if (currentTasks < RecoveryDomainBuilder.MAX_TOTAL_SCOPE_TASKS) {
                var disc = domainBuilder.discoverBlockers(rawFacts, seedForDiscovery, rawFacts.appointments().keySet());
                if (disc.truncated()) bestTruncReason = appendTrunc(bestTruncReason, disc.truncationReason());
                extraExpandedAppts.addAll(disc.rankedNewAppointments());
            } else {
                bestTruncReason = appendTrunc(bestTruncReason, "MAX_SCOPE_TASKS_128");
            }
        }

        if (bestCompiled == null) {
            return markJobStaleFenced(job, "NO_COMPILED_DOMAIN");
        }
        if (solverFaulted && bestSolutions.isEmpty()) {
            return commitResult(job, bestCompiled, bestScopeLayers, "UNKNOWN", bestStatusReason,
                bestProofLevel, List.of(), bestTruncReason, faultHook);
        }
        if (bestSolutions.isEmpty()) {
            if (bestCompiled.missingQuotaReason() != null) {
                return commitResult(job, bestCompiled, bestScopeLayers, "UNKNOWN", bestCompiled.missingQuotaReason(),
                    bestProofLevel, List.of(), bestTruncReason, faultHook);
            }
            return commitResult(job, bestCompiled, bestScopeLayers, "MANUAL_REQUIRED", bestStatusReason,
                bestProofLevel, List.of(), bestTruncReason, faultHook);
        }

        var top1 = bestSolutions.getFirst();
        int damagedCount = (int) bestCompiled.problem().appointments().stream().filter(RecoveryAppointment::damaged).count();
        int recoveredCount = damagedCount - top1.objective().unresolvedAppointments();
        if (recoveredCount == 0 && damagedCount > 0 && bestCompiled.missingQuotaReason() != null) {
            return commitResult(job, bestCompiled, bestScopeLayers, "UNKNOWN", bestCompiled.missingQuotaReason(),
                bestProofLevel, List.of(), bestTruncReason, faultHook);
        }
        String finalState;
        if (recoveredCount == 0 && damagedCount > 0) {
            finalState = "MANUAL_REQUIRED";
        } else if (top1.objective().unresolvedAppointments() == 0) {
            finalState = "READY";
        } else {
            finalState = "PARTIAL";
        }

        return commitResult(job, bestCompiled, bestScopeLayers, finalState, bestStatusReason, bestProofLevel,
            "MANUAL_REQUIRED".equals(finalState) ? List.of() : bestSolutions, bestTruncReason, faultHook);
    }

    private String markJobStaleFenced(ClaimedSolveJob job, String reason) {
        try {
            return identity.withSystemTenantTransaction(job.tenantId(), txJdbc -> {
                txJdbc.update("""
                    UPDATE recovery_solve_job
                    SET state = 'STALE', lease_until = NULL, status_reason = ?, updated_at = clock_timestamp()
                    WHERE tenant_id = ? AND id = ? AND fence = ? AND state = 'RUNNING' AND lease_until > clock_timestamp()
                    """, reason, job.tenantId(), job.jobId(), job.fence());
                return "STALE";
            });
        } catch (Exception ex) {
            return "STALE";
        }
    }

    private String commitResult(
        ClaimedSolveJob job, CompiledDomain compiled, int scopeLayers, String finalState, String statusReason,
        String proofLevel, List<RecoverySolution> solutions, String truncReason, SolveFaultHook faultHook
    ) {
        RawFacts facts = compiled.rawFacts();
        String enrichedSnapJson = injectScopeDepartments(facts.versionSnapshotJson(), facts.scopeDepartmentIds());
        String inputDigest = hashStrings("INPUT_V2", job.tenantId().toString(), job.groupId().toString(),
            Long.toString(job.generation()), facts.t0Utc().toString(), Integer.toString(scopeLayers), facts.factsDigest());
        try {
            return identity.withSystemTenantTransaction(job.tenantId(), txJdbc -> {
                var jRows = txJdbc.queryForList("""
                    SELECT j.state, j.fence, j.generation, g.generation AS live_gen, g.status AS g_status
                    FROM recovery_solve_job j
                    JOIN incident_group g ON (g.tenant_id, g.id) = (j.tenant_id, j.group_id)
                    WHERE j.tenant_id = ? AND j.id = ?
                      AND j.fence = ? AND j.state = 'RUNNING' AND j.lease_until > clock_timestamp()
                    FOR UPDATE
                    """, job.tenantId(), job.jobId(), job.fence());
                if (jRows.isEmpty()) throw new StaleSolveRollbackException("job fence/lease lost");
                var jr = jRows.getFirst();
                long liveGen = ((Number) jr.get("live_gen")).longValue();
                if (liveGen != job.generation() || "SUPERSEDED".equals(jr.get("g_status"))) {
                    throw new StaleSolveRollbackException("group generation superseded");
                }
                Instant dbNow = CanonicalHoldPlan.truncateToMicros(
                    txJdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
                if (!dbNow.isBefore(compiled.expiresAt())
                    || IncidentService.isRecoveryJobSnapshotStaleInTx(txJdbc, job.tenantId(), enrichedSnapJson)) {
                    txJdbc.update("""
                        UPDATE recovery_solve_job
                        SET state = 'STALE', lease_until = NULL, status_reason = 'DRIFTED_OR_EXPIRED_BEFORE_COMMIT', updated_at = clock_timestamp()
                        WHERE tenant_id = ? AND id = ? AND fence = ?
                        """, job.tenantId(), job.jobId(), job.fence());
                    return "STALE";
                }

                txJdbc.update("DELETE FROM recovery_plan WHERE tenant_id = ? AND job_id = ?", job.tenantId(), job.jobId());

                int damagedAppts = (int) compiled.problem().appointments().stream().filter(RecoveryAppointment::damaged).count();
                int totalTargetTasks = compiled.problem().appointments().stream()
                    .filter(RecoveryAppointment::damaged).mapToInt(RecoveryAppointment::targetTaskCountInR).sum();
                var optLookup = new HashMap<String, RecoveryOption>();
                var taskById = new HashMap<String, RecoveryTask>();
                for (var t : compiled.problem().tasks()) {
                    taskById.put(t.taskId(), t);
                    for (var o : t.options()) optLookup.put(t.taskId() + "|" + o.choiceId(), o);
                }
                var rawTaskById = new HashMap<String, RawTaskFact>();
                for (var a : facts.appointments().values()) {
                    for (var t : a.tasks()) rawTaskById.put(t.taskId().toString(), t);
                }

                for (int i = 0; i < solutions.size(); i++) {
                    var sol = solutions.get(i);
                    int rank = i + 1;
                    UUID planId = UUID.randomUUID();
                    var assignViews = new ArrayList<PlanAssignmentView>(sol.chosenChoiceIdByTask().size());
                    for (var e : new TreeMap<>(sol.chosenChoiceIdByTask()).entrySet()) {
                        var t = taskById.get(e.getKey());
                        var o = optLookup.get(e.getKey() + "|" + e.getValue());
                        var meta = compiled.optionMetaByTaskAndChoice().get(e.getKey() + "|" + e.getValue());
                        var rt = rawTaskById.get(e.getKey());
                        var origUnits = rt == null ? List.<ResourceUnitMappingView>of()
                            : rt.originalUnits().stream().map(u -> new ResourceUnitMappingView(
                                u.resourceKind(), u.parentId(), u.unitId(),
                                RecoveryDomainBuilder.microsToInstant(u.span().startUs()),
                                RecoveryDomainBuilder.microsToInstant(u.span().endUs()))).toList();
                        var propUnits = meta == null ? List.<ResourceUnitMappingView>of()
                            : meta.unitBindings().stream().map(u -> new ResourceUnitMappingView(
                                u.resourceKind(), u.parentId(), u.unitId(),
                                RecoveryDomainBuilder.microsToInstant(u.span().startUs()),
                                RecoveryDomainBuilder.microsToInstant(u.span().endUs()))).toList();
                        assignViews.add(new PlanAssignmentView(
                            UUID.fromString(t.taskId()), UUID.fromString(t.appointmentId()),
                            !o.originalSentinel() && o.changedFromOriginal(),
                            sol.unresolvedAppointmentIds().contains(t.appointmentId()),
                            RecoveryDomainBuilder.microsToInstant(t.originalStartUs()),
                            RecoveryDomainBuilder.microsToInstant(o.startUs()),
                            RecoveryDomainBuilder.microsToInstant(o.endUs()),
                            o.choiceId(), o.absTimeShiftUs(), o.changedResourceSlots(),
                            origUnits, propUnits, o.quantityDemands()));
                    }
                    var sortedUnres = new ArrayList<>(new TreeSet<>(sol.unresolvedAppointmentIds()));
                    assignViews.sort(Comparator.comparing(a -> a.taskId().toString()));
                    String assignJson = serialize(assignViews);
                    String unresJson = serialize(sortedUnres);
                    var obj = sol.objective();
                    int recAppts = damagedAppts - obj.unresolvedAppointments();
                    int recTargetTasks = totalTargetTasks - obj.unresolvedTargetTasks();
                    String planDigest = computeCanonicalPlanDigestV3(
                        job.tenantId(), job.groupId(), job.generation(), job.jobId(), rank,
                        inputDigest, compiled.domainDigest(), sol.changeSignature(),
                        assignViews, sortedUnres,
                        recAppts, damagedAppts, recTargetTasks, totalTargetTasks,
                        obj.changedPatients(), obj.totalAbsTimeShiftUs(), obj.changedResourceSlots(),
                        obj.sameDayWaitingUs(), obj.totalSoftPenalty(), compiled.expiresAt());
                    txJdbc.update("""
                        INSERT INTO recovery_plan(
                            tenant_id, id, job_id, group_id, generation, rank, plan_digest, change_signature,
                            recovered_appointments, damaged_appointments, recovered_target_tasks, total_target_tasks,
                            changed_patients, total_abs_shift_us, changed_resource_slots, same_day_waiting_us,
                            total_soft_penalty, expires_at, assignments, unresolved_items
                        ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?::jsonb)
                        """, job.tenantId(), planId, job.jobId(), job.groupId(), job.generation(), rank,
                        planDigest, sol.changeSignature(),
                        damagedAppts - obj.unresolvedAppointments(), damagedAppts,
                        totalTargetTasks - obj.unresolvedTargetTasks(), totalTargetTasks,
                        obj.changedPatients(), obj.totalAbsTimeShiftUs(), obj.changedResourceSlots(),
                        obj.sameDayWaitingUs(), obj.totalSoftPenalty(),
                        OffsetDateTime.ofInstant(compiled.expiresAt(), ZoneOffset.UTC),
                        assignJson, unresJson);

                    if (i == 0 && faultHook != null) {
                        faultHook.check(SolveFaultPoint.AFTER_FIRST_PLAN_INSERT, job.tenantId(), job.jobId(), job.fence());
                    }
                }

                if (faultHook != null) {
                    faultHook.check(SolveFaultPoint.BEFORE_JOB_COMPLETE, job.tenantId(), job.jobId(), job.fence());
                }

                int upd = txJdbc.update("""
                    UPDATE recovery_solve_job
                    SET state = ?, lease_until = NULL, t0_utc = ?, expires_at = ?,
                        facts_digest = ?, input_digest = ?, domain_digest = ?, proof_level = ?,
                        scope_layers = ?, truncation_reason = ?, status_reason = ?,
                        policy_version = 'D-M07-02-r2', version_snapshot = ?::jsonb,
                        updated_at = clock_timestamp()
                    WHERE tenant_id = ? AND id = ? AND fence = ? AND lease_until > clock_timestamp()
                    """, finalState,
                    OffsetDateTime.ofInstant(facts.t0Utc(), ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(compiled.expiresAt(), ZoneOffset.UTC),
                    facts.factsDigest(), inputDigest, compiled.domainDigest(), proofLevel,
                    scopeLayers, truncReason, statusReason, enrichedSnapJson,
                    job.tenantId(), job.jobId(), job.fence());
                if (upd != 1) throw new StaleSolveRollbackException("conditional job update != 1");
                if ("MANUAL_REQUIRED".equals(finalState) || "PARTIAL".equals(finalState)) {
                    RecoveryCaseService.openManualCasesForGroupInTx(
                        txJdbc, job.tenantId(), job.groupId(), job.generation(),
                        "SOLVE_" + finalState, job.jobId(), null, null);
                }
                return finalState;
            });
        } catch (StaleSolveRollbackException ex) {
            return "STALE";
        }
    }

    private void scheduleRetryOrUnknown(ClaimedSolveJob job, String err) {
        String msg = err == null ? "unknown" : err.substring(0, Math.min(480, err.length()));
        boolean terminal = job.attemptCount() >= MAX_ATTEMPTS;
        int delay = BACKOFF_SECONDS[Math.min(Math.max(0, job.attemptCount() - 1), BACKOFF_SECONDS.length - 1)];
        identity.withSystemTenantTransaction(job.tenantId(), txJdbc -> {
            if (terminal) {
                int upd = txJdbc.update("""
                    UPDATE recovery_solve_job
                    SET state = 'UNKNOWN', lease_until = NULL, status_reason = ?, updated_at = clock_timestamp()
                    WHERE tenant_id = ? AND id = ? AND fence = ? AND state = 'RUNNING' AND lease_until > clock_timestamp()
                    """, "RETRY_EXHAUSTED:" + msg, job.tenantId(), job.jobId(), job.fence());
                if (upd == 1) {
                    RecoveryCaseService.openManualCasesForGroupInTx(
                        txJdbc, job.tenantId(), job.groupId(), job.generation(),
                        "SOLVE_UNKNOWN_EXHAUSTED", job.jobId(), null, null);
                }
            } else {
                txJdbc.update("""
                    UPDATE recovery_solve_job
                    SET state = 'QUEUED', lease_until = NULL,
                        next_attempt_at = clock_timestamp() + (? * interval '1 second'),
                        status_reason = ?, updated_at = clock_timestamp()
                    WHERE tenant_id = ? AND id = ? AND fence = ? AND state = 'RUNNING' AND lease_until > clock_timestamp()
                    """, delay, "RETRY_BACKOFF:" + msg, job.tenantId(), job.jobId(), job.fence());
            }
            return null;
        });
    }

    private static boolean hasProofFormatV2(String snapJson) {
        if (snapJson == null || snapJson.isBlank()) return false;
        try { return MAPPER.readTree(snapJson).path("proofFormat").asInt(0) >= 2; }
        catch (Exception ex) { return false; }
    }

    private static boolean hasCrossDeptInSnapshot(String snapJson, UUID operatorDeptId) {
        if (snapJson == null || snapJson.isBlank()) return false;
        try {
            JsonNode depts = MAPPER.readTree(snapJson).path("scopeDepartmentIds");
            if (!depts.isArray()) return false;
            for (JsonNode d : depts) {
                if (!operatorDeptId.toString().equals(d.asText())) return true;
            }
            return false;
        } catch (Exception ex) {
            return true;
        }
    }

    @SuppressWarnings("unchecked")
    private static String injectScopeDepartments(String snapJson, Set<UUID> scopeDepts) {
        try {
            Map<String, Object> m = MAPPER.readValue(snapJson, LinkedHashMap.class);
            m.put("scopeDepartmentIds", scopeDepts.stream().map(UUID::toString).sorted().toList());
            return MAPPER.writeValueAsString(m);
        } catch (Exception ex) {
            return snapJson;
        }
    }

    private static String appendTrunc(String a, String b) {
        if (b == null || b.isBlank()) return a;
        if (a == null || a.isBlank()) return b;
        return a.contains(b) ? a : (a + ";" + b);
    }

    private static UUID resolveCanonicalGroupRead(JdbcTemplate jdbc, UUID tenantId, UUID groupId) {
        UUID cur = groupId;
        for (int i = 0; i < 16; i++) {
            UUID next = jdbc.query("SELECT superseded_by_group_id FROM incident_group WHERE tenant_id = ? AND id = ?",
                rs -> rs.next() ? rs.getObject(1, UUID.class) : null, tenantId, cur);
            if (next == null || next.equals(cur)) return cur;
            cur = next;
        }
        return cur;
    }

    static String verifyPersistedPlansIntegrity(
        JdbcTemplate jdbc, UUID tenantId, UUID groupId, long generation, UUID jobId,
        String inputDigest, String domainDigest, Instant jobExpiresAt
    ) {
        var pRows = jdbc.queryForList("""
            SELECT id, rank, plan_digest, change_signature,
                   recovered_appointments, damaged_appointments,
                   recovered_target_tasks, total_target_tasks,
                   changed_patients, total_abs_shift_us, changed_resource_slots,
                   same_day_waiting_us, total_soft_penalty, expires_at,
                   assignments::text AS assignments_json, unresolved_items::text AS unres_json
            FROM recovery_plan
            WHERE tenant_id = ? AND job_id = ?
            ORDER BY rank ASC
            """, tenantId, jobId);
        return verifyLoadedPlanRows(tenantId, groupId, generation, jobId, inputDigest, domainDigest, jobExpiresAt, pRows);
    }

    static String verifyLoadedPlanRows(
        UUID tenantId, UUID groupId, long generation, UUID jobId,
        String inputDigest, String domainDigest, Instant jobExpiresAt,
        List<Map<String, Object>> pRows
    ) {
        if (pRows.isEmpty()) return "PROOF_NO_PERSISTED_PLANS";
        if (inputDigest == null || domainDigest == null || jobExpiresAt == null) return "PROOF_MISSING_JOB_METADATA";
        for (int idx = 0; idx < pRows.size(); idx++) {
            var r = pRows.get(idx);
            int rank = ((Number) r.get("rank")).intValue();
            if (rank != idx + 1 || rank < 1 || rank > 3) return "PROOF_RANK_SEQUENCE_INVALID";
            String storedDigest = (String) r.get("plan_digest");
            String changeSig = (String) r.get("change_signature");
            int recAppts = ((Number) r.get("recovered_appointments")).intValue();
            int dmgAppts = ((Number) r.get("damaged_appointments")).intValue();
            int recTasks = ((Number) r.get("recovered_target_tasks")).intValue();
            int totTasks = ((Number) r.get("total_target_tasks")).intValue();
            int chPats = ((Number) r.get("changed_patients")).intValue();
            long absShift = ((Number) r.get("total_abs_shift_us")).longValue();
            int chSlots = ((Number) r.get("changed_resource_slots")).intValue();
            long waitUs = ((Number) r.get("same_day_waiting_us")).longValue();
            long softPen = ((Number) r.get("total_soft_penalty")).longValue();
            Instant planExp = ts(r.get("expires_at"));
            if (planExp == null || !planExp.equals(jobExpiresAt)) return "PROOF_EXPIRY_MISMATCH";

            List<PlanAssignmentView> assigns = parseAssignmentsStrict((String) r.get("assignments_json"));
            List<String> unres = parseStringListStrict((String) r.get("unres_json"));
            if (assigns == null || unres == null) return "PROOF_PAYLOAD_CORRUPT";
            if (recAppts + unres.size() != dmgAppts) return "PROOF_APPOINTMENT_COUNT_MISMATCH";

            String recomputed = computeCanonicalPlanDigestV3(
                tenantId, groupId, generation, jobId, rank,
                inputDigest, domainDigest, changeSig,
                assigns, unres,
                recAppts, dmgAppts, recTasks, totTasks,
                chPats, absShift, chSlots, waitUs, softPen, planExp);
            if (!recomputed.equals(storedDigest)) {
                return "PROOF_DIGEST_MISMATCH";
            }
        }
        return null;
    }

    static List<RecoveryPlanView> mapPlanViews(List<Map<String, Object>> pRows) {
        return pRows.stream().map(r -> new RecoveryPlanView(
            (UUID) r.get("id"), ((Number) r.get("rank")).intValue(),
            (String) r.get("plan_digest"), (String) r.get("change_signature"),
            ((Number) r.get("recovered_appointments")).intValue(),
            ((Number) r.get("damaged_appointments")).intValue(),
            ((Number) r.get("recovered_target_tasks")).intValue(),
            ((Number) r.get("total_target_tasks")).intValue(),
            ((Number) r.get("changed_patients")).intValue(),
            ((Number) r.get("total_abs_shift_us")).longValue(),
            ((Number) r.get("changed_resource_slots")).intValue(),
            ((Number) r.get("same_day_waiting_us")).longValue(),
            ((Number) r.get("total_soft_penalty")).longValue(),
            ts(r.get("expires_at")),
            parseAssignments((String) r.get("assignments_json")),
            parseStringList((String) r.get("unres_json"))
        )).toList();
    }

    /**
     * Canonical, order-independent SHA-256 plan digest (V3, §15.1.3):
     * Uses length-prefixed strings, UTC epoch microseconds, and sorted unsigned UUIDs — never hashes raw jsonb::text.
     */
    public static String computeCanonicalPlanDigestV3(
        UUID tenantId, UUID groupId, long generation, UUID jobId, int rank,
        String inputDigest, String domainDigest, String changeSignature,
        List<PlanAssignmentView> assignments, List<String> unresolvedAppointments,
        int recoveredAppts, int damagedAppts, int recoveredTargetTasks, int totalTargetTasks,
        int changedPatients, long totalAbsShiftUs, int changedResourceSlots,
        long sameDayWaitingUs, long totalSoftPenalty, Instant expiresAt
    ) {
        var parts = new ArrayList<String>();
        parts.add("RECOVERY_PLAN_V3");
        parts.add(tenantId.toString());
        parts.add(groupId.toString());
        parts.add(Long.toString(generation));
        parts.add(jobId.toString());
        parts.add(Integer.toString(rank));
        parts.add(inputDigest == null ? "" : inputDigest);
        parts.add(domainDigest == null ? "" : domainDigest);
        parts.add(changeSignature == null ? "" : changeSignature);
        parts.add(Integer.toString(recoveredAppts));
        parts.add(Integer.toString(damagedAppts));
        parts.add(Integer.toString(recoveredTargetTasks));
        parts.add(Integer.toString(totalTargetTasks));
        parts.add(Integer.toString(changedPatients));
        parts.add(Long.toString(totalAbsShiftUs));
        parts.add(Integer.toString(changedResourceSlots));
        parts.add(Long.toString(sameDayWaitingUs));
        parts.add(Long.toString(totalSoftPenalty));
        parts.add(Long.toString(RecoveryDomainBuilder.instantToMicros(expiresAt)));

        var sortedUnres = new TreeSet<>(unresolvedAppointments == null ? List.of() : unresolvedAppointments);
        parts.add("U:" + sortedUnres.size());
        parts.addAll(sortedUnres);

        var sortedAssigns = new ArrayList<>(assignments == null ? List.of() : assignments);
        sortedAssigns.sort(Comparator.comparing(a -> a.taskId().toString()));
        parts.add("A:" + sortedAssigns.size());
        for (var a : sortedAssigns) {
            parts.add(a.taskId().toString());
            parts.add(a.appointmentId().toString());
            parts.add(Boolean.toString(a.changed()));
            parts.add(Boolean.toString(a.unresolved()));
            parts.add(Long.toString(RecoveryDomainBuilder.instantToMicros(a.originalStart())));
            parts.add(Long.toString(RecoveryDomainBuilder.instantToMicros(a.proposedStart())));
            parts.add(Long.toString(RecoveryDomainBuilder.instantToMicros(a.proposedEnd())));
            parts.add(a.choiceId() == null ? "" : a.choiceId());
            parts.add(Long.toString(a.absTimeShiftUs()));
            parts.add(Integer.toString(a.changedResourceSlots()));
            encodeUnitList(parts, "OU", a.originalUnits());
            encodeUnitList(parts, "PU", a.proposedUnits());
            var qMap = new TreeMap<>(a.quantityDemands() == null ? Map.of() : a.quantityDemands());
            parts.add("QD:" + qMap.size());
            for (var q : qMap.entrySet()) {
                parts.add(q.getKey());
                parts.add(Long.toString(q.getValue()));
            }
        }
        return hashStrings(parts.toArray(String[]::new));
    }

    private static void encodeUnitList(List<String> parts, String tag, List<ResourceUnitMappingView> units) {
        var sorted = new ArrayList<>(units == null ? List.of() : units);
        sorted.sort(Comparator.comparing((ResourceUnitMappingView u) -> u.resourceKind())
            .thenComparing(u -> u.unitId().toString()));
        parts.add(tag + ":" + sorted.size());
        for (var u : sorted) {
            parts.add(u.resourceKind());
            parts.add(u.parentId().toString());
            parts.add(u.unitId().toString());
            parts.add(Long.toString(RecoveryDomainBuilder.instantToMicros(u.start())));
            parts.add(Long.toString(RecoveryDomainBuilder.instantToMicros(u.end())));
        }
    }

    private static List<PlanAssignmentView> parseAssignmentsStrict(String json) {
        if (json == null) return null;
        try {
            return MAPPER.readValue(json, MAPPER.getTypeFactory().constructCollectionType(List.class, PlanAssignmentView.class));
        } catch (Exception ex) {
            return null;
        }
    }

    private static List<String> parseStringListStrict(String json) {
        if (json == null) return null;
        try {
            return MAPPER.readValue(json, MAPPER.getTypeFactory().constructCollectionType(List.class, String.class));
        } catch (Exception ex) {
            return null;
        }
    }

    private static List<PlanAssignmentView> parseAssignments(String json) {
        try {
            return MAPPER.readValue(json, MAPPER.getTypeFactory().constructCollectionType(List.class, PlanAssignmentView.class));
        } catch (Exception ex) {
            return List.of();
        }
    }

    private static List<String> parseStringList(String json) {
        try {
            return MAPPER.readValue(json, MAPPER.getTypeFactory().constructCollectionType(List.class, String.class));
        } catch (Exception ex) {
            return List.of();
        }
    }

    private static Instant ts(Object o) {
        if (o == null) return null;
        if (o instanceof Timestamp t) return t.toInstant();
        if (o instanceof OffsetDateTime odt) return odt.toInstant();
        return Instant.parse(o.toString());
    }

    private static String hashStrings(String... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (String p : parts) {
                String v = p == null ? "" : p;
                md.update((v.length() + ":" + v + "|").getBytes(StandardCharsets.UTF_8));
            }
            byte[] d = md.digest();
            var sb = new StringBuilder(64);
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String serialize(Object obj) {
        try { return MAPPER.writeValueAsString(obj); }
        catch (Exception ex) { throw new IllegalStateException(ex); }
    }

    private static <T> T deserialize(String json, Class<T> cls) {
        try { return MAPPER.readValue(json, cls); }
        catch (Exception ex) { throw new IllegalStateException(ex); }
    }
}
