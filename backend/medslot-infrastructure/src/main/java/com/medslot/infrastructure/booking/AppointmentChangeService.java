package com.medslot.infrastructure.booking;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.scheduling.AppointmentChangeDiff;
import com.medslot.domain.scheduling.AppointmentChangeDiff.*;
import com.medslot.domain.scheduling.FiniteOrderModel.SolveStatus;
import com.medslot.domain.scheduling.TieredOrderScheduler.CpSatDelegate;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.availability.AvailabilityFacts.OccupancyDayKey;
import com.medslot.infrastructure.availability.OrderCandidateFacade;
import com.medslot.infrastructure.availability.OrderCandidateFacade.*;
import com.medslot.infrastructure.availability.UnitDayProjectionPipeline;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.*;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Authoritative PATIENT-self appointment cancellation and atomic reschedule service (D-M04-02 §§3-6).
 *
 * <p>Key invariants:
 * - Preview (change-plans) NEVER reserves new resources or mutates the existing appointment.
 * - Cancel releases all remaining SCHEDULED/WAITING tasks while protecting COMPLETED medical facts;
 *   IN_SERVICE or AT_RISK tasks reject the entire cancel request.
 * - Atomic reschedule runs in ONE root PG transaction: exits old target rows from GiST active exclusion set,
 *   installs new target rows, applies exact net stock/quota deltas (freeForSolve_b = C - H - U + o),
 *   bumps versions, records immutable appointment_change + operation_receipt + Outbox events.
 *   Any failure rolls back completely, preserving the prior legal appointment intact.
 */
public final class AppointmentChangeService {
    public static final Duration CHANGE_PLAN_TTL = Duration.ofSeconds(300);
    public static final int MAX_CHANGE_TOP_K = 5;
    public static final String OP_CANCEL = "CANCEL";
    public static final String OP_RESCHEDULE = "RESCHEDULE";

    private static final ObjectMapper MAPPER = new ObjectMapper().registerModule(new JavaTimeModule());

    public enum ChangeFaultPoint {
        NONE,
        AFTER_EXIT_OLD_ACTIVE,
        AFTER_NEW_ALLOCATIONS,
        AFTER_BALANCE_DELTA,
        AFTER_APPOINTMENT_UPDATE,
        AFTER_CHANGE_APPLIED,
        AFTER_RECEIPT,
        AFTER_OUTBOX
    }

    @FunctionalInterface
    public interface ChangeFaultHook {
        void onStage(ChangeFaultPoint point);
    }

    public record ChangePlanRequest(
        String action,
        long expectedVersion,
        String reason,
        List<UUID> taskIds,
        Instant windowStart,
        Instant windowEnd,
        PatientConstraintInput constraints
    ) {}

    public record TaskSlotView(
        UUID taskId,
        UUID itemId,
        String status,
        long version,
        Instant serviceStart,
        Instant serviceEnd,
        UUID combinationId,
        List<ResourceUnitView> units
    ) {}

    public record ResourceUnitView(String resourceKind, UUID resourceId, UUID unitId, Instant start, Instant end) {}

    public record ReleaseSummaryView(
        int releasedUnitIntervalCount,
        Map<String, Long> netQuantityDeltas,
        Map<String, Long> releasedQuantities
    ) {}

    public record ChangePlanCandidateView(
        UUID planId,
        int rank,
        String action,
        String planDigest,
        Instant expiresAt,
        long expectedVersion,
        List<UUID> affectedTaskIds,
        List<UUID> fixedTaskIds,
        List<TaskSlotView> oldSlots,
        List<TaskSlotView> newSlots,
        ReleaseSummaryView releaseSummary,
        boolean noReservationHeld
    ) {}

    public record GenerateChangePlansResult(
        UUID groupId,
        UUID appointmentId,
        long expectedVersion,
        String action,
        String status,
        String solverPath,
        boolean degraded,
        List<String> limitations,
        List<ChangePlanCandidateView> plans
    ) {}

    public record ChangeCommitCommand(
        UUID planId,
        String planDigest,
        long expectedVersion,
        UUID idempotencyKey
    ) {
        public ChangeCommitCommand {
            if (planId == null || planDigest == null || !planDigest.matches("[0-9a-f]{64}")
                || expectedVersion < 1 || idempotencyKey == null) {
                throw new HoldException(ErrorCode.INVALID_INPUT, "invalid change commit command");
            }
        }
    }

    public record ChangeCommitResult(
        UUID changeId,
        UUID appointmentId,
        String action,
        long appointmentVersion,
        String appointmentStatus,
        int completedCount,
        int cancelledCount,
        List<UUID> changedTaskIds,
        Instant appliedAt,
        ReleaseSummaryView releaseSummary,
        boolean replayed
    ) {}

    public record AppliedChangeSummary(
        UUID changeId,
        String action,
        long expectedVersion,
        long resultVersion,
        String reason,
        List<UUID> affectedTaskIds,
        Instant appliedAt
    ) {}

    // Internal persisted snapshot DTOs for CHANGE_V1 JSONB
    public record PersistedUnit(String resourceKind, UUID resourceId, UUID unitId, long startMicros, long endMicros) {}
    public record PersistedSub(UUID combinationId, String resourceKind, UUID sourceId, UUID targetId) {}
    public record PersistedTaskSlot(
        UUID taskId, UUID itemId, UUID ruleRef, String ruleDigest, UUID combinationId,
        long oldTaskVersion, long serviceStartMicros, long serviceEndMicros,
        long patientStartMicros, long patientEndMicros,
        List<PersistedUnit> units, List<PersistedSub> substitutions,
        List<ResourceVersion> resourceVersions, List<QuotaExpectation> quotaExpectations
    ) {}
    public record PersistedSnapshot(List<PersistedTaskSlot> tasks) {}

    private final DataSource dataSource;
    private final JdbcTemplate readJdbc;
    private final IdentityService identity;
    private final TransactionalOutbox outbox;
    private final CpSatDelegate cpSatDelegate;
    private final long solveBudgetMs;

    public AppointmentChangeService(DataSource dataSource, IdentityService identity,
                                    CpSatDelegate cpSatDelegate, long solveBudgetMs) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.readJdbc = new JdbcTemplate(dataSource);
        this.identity = Objects.requireNonNull(identity);
        this.outbox = new TransactionalOutbox(dataSource);
        this.cpSatDelegate = cpSatDelegate;
        this.solveBudgetMs = solveBudgetMs;
    }

    /**
     * Preview change plans for CANCEL (1 plan) or RESCHEDULE (up to K<=5 plans).
     * Never reserves new resources or mutates the existing appointment.
     */
    public GenerateChangePlansResult generateChangePlans(
        Actor patientActor, UUID tenantId, UUID appointmentId, ChangePlanRequest req
    ) {
        return generateChangePlans(patientActor, tenantId, appointmentId, req, RoutingMode.AUTO);
    }

    public GenerateChangePlansResult generateChangePlans(
        Actor patientActor, UUID tenantId, UUID appointmentId, ChangePlanRequest req, RoutingMode routingMode
    ) {
        return generateChangePlansForPurpose(patientActor, tenantId, appointmentId, req, routingMode, "BOOKING", null);
    }

    /**
     * D-M08-04 §3.5: Purpose-isolated preview generator.
     * Ordinary API callers always use purpose="BOOKING" (agentRunId=null).
     * AgentChangeExecutionService uses purpose="AGENT" bound to an explicit CHANGE_EXECUTION agent_run_id.
     */
    public GenerateChangePlansResult generateChangePlansForPurpose(
        Actor patientActor, UUID tenantId, UUID appointmentId, ChangePlanRequest req,
        RoutingMode routingMode, String purpose, UUID agentRunId
    ) {
        if (patientActor == null || tenantId == null || appointmentId == null || req == null) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "missing change-plan request parameter");
        }
        String effPurpose = (purpose == null || purpose.isBlank()) ? "BOOKING" : purpose;
        if (!"BOOKING".equals(effPurpose) && !"AGENT".equals(effPurpose)) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "unsupported change preview purpose: " + effPurpose);
        }
        if ("AGENT".equals(effPurpose) && agentRunId == null) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "AGENT change preview requires non-null agentRunId");
        }
        if ("BOOKING".equals(effPurpose) && agentRunId != null) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "BOOKING change preview must not set agentRunId");
        }
        PreparedChangeBatch batch = prepareChangePlansOutsideTx(patientActor, tenantId, appointmentId, req, routingMode);
        if (!"FEASIBLE".equals(batch.result().status()) || batch.rows().isEmpty()) {
            return batch.result();
        }
        identity.withPatientHoldTransaction(patientActor, tenantId, ctx -> {
            persistPreparedChangeBatchInTx(ctx.jdbc(), ctx.identity(), tenantId, batch, effPurpose, agentRunId);
            return null;
        });
        return batch.result();
    }

    /**
     * D-M08-04 r3 §15.1: Computes change plan candidates strictly OUTSIDE any DB write transaction/lock.
     * Caller (e.g. Agent Stage B) persists {@link PreparedChangeBatch#rows()} atomically with run/ledger/checkpoint.
     */
    public PreparedChangeBatch prepareChangePlansOutsideTx(
        Actor patientActor, UUID tenantId, UUID appointmentId, ChangePlanRequest req, RoutingMode routingMode
    ) {
        if (patientActor == null || tenantId == null || appointmentId == null || req == null) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "missing change plan parameter");
        }
        if (req.reason() == null || req.reason().isBlank() || req.reason().length() > 256) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "reason must be 1..256 non-blank characters");
        }
        if (req.expectedVersion() < 1) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "expectedVersion must be >= 1");
        }
        if (!OP_CANCEL.equals(req.action()) && !OP_RESCHEDULE.equals(req.action())) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "action must be CANCEL or RESCHEDULE");
        }
        Self self = requirePatientSelf(patientActor, tenantId);
        ApptContext appt = loadAppointmentContext(tenantId, appointmentId, self.patientId());
        if (appt == null) {
            throw new IdentityService.NotFound();
        }
        if (appt.version() != req.expectedVersion()) {
            throw new HoldException(ErrorCode.STALE, "appointment version mismatch");
        }
        if ("CANCELLED".equals(appt.status()) || "COMPLETED".equals(appt.status())) {
            throw new HoldException(ErrorCode.INVALID_STATE, "appointment is already terminal: " + appt.status());
        }
        if (OP_CANCEL.equals(req.action())) {
            return computeCancelPlanOutsideTx(patientActor, self, tenantId, appt, req);
        }
        return computeReschedulePlansOutsideTx(patientActor, self, tenantId, appt, req, routingMode);
    }

    public void persistPreparedChangeBatchInTx(
        JdbcTemplate txJdbc, Self self, UUID tenantId, PreparedChangeBatch batch, String purpose, UUID agentRunId
    ) {
        String effPurpose = (purpose == null || purpose.isBlank()) ? "BOOKING" : purpose;
        if (!"BOOKING".equals(effPurpose) && !"AGENT".equals(effPurpose)) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "unsupported change preview purpose: " + effPurpose);
        }
        if ("AGENT".equals(effPurpose) && agentRunId == null) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "AGENT change preview requires non-null agentRunId");
        }
        if ("BOOKING".equals(effPurpose) && agentRunId != null) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "BOOKING change preview must not set agentRunId");
        }
        var cur = txJdbc.queryForList("SELECT version, status FROM appointment WHERE tenant_id=? AND id=? AND patient_id=? FOR SHARE",
            tenantId, batch.appointmentId(), self.patientId());
        if (cur.isEmpty()) throw new IdentityService.NotFound();
        if (((Number) cur.getFirst().get("version")).longValue() != batch.expectedVersion()) {
            throw new HoldException(ErrorCode.STALE, "appointment version changed during preview");
        }
        for (var r : batch.rows()) {
            txJdbc.update("""
                INSERT INTO appointment_change(
                    tenant_id, id, principal_id, patient_id, appointment_id, hold_id,
                    action, group_id, rank, expected_version, format_version,
                    old_snapshot, new_snapshot, constraints, affected_task_ids, reason,
                    plan_digest, created_at, expires_at, state, applied_at, result_version,
                    purpose, agent_run_id)
                VALUES (?,?,?,?,?,?,?,?,?,?,1,?::jsonb,?::jsonb,?::jsonb,?::jsonb,?,?,?,?, 'VERIFIED', NULL, NULL, ?, ?)
                """,
                tenantId, r.planId(), self.principalId(), self.patientId(), batch.appointmentId(), batch.holdId(),
                batch.action(), batch.groupId(), r.rank(), batch.expectedVersion(),
                r.oldJson(), r.newJson(), r.constraintsJson(), toJson(r.affectedTaskIds()), batch.reason(),
                r.digest(), OffsetDateTime.ofInstant(r.createdAt(), ZoneOffset.UTC),
                OffsetDateTime.ofInstant(r.expiresAt(), ZoneOffset.UTC),
                effPurpose, agentRunId);
        }
    }

    private PreparedChangeBatch computeCancelPlanOutsideTx(
        Actor patientActor, Self self, UUID tenantId, ApptContext appt, ChangePlanRequest req
    ) {
        // Reject if ANY task is IN_SERVICE or AT_RISK (D-M04-02 §3: never silently shrink cancel set!)
        var targetTasks = new ArrayList<TaskStateRow>();
        var fixedTasks = new ArrayList<TaskStateRow>();
        for (var t : appt.tasks()) {
            if ("AT_RISK".equals(t.recoveryStatus())) {
                throw new HoldException(ErrorCode.INVALID_STATE, "cannot cancel appointment with AT_RISK task " + t.taskId());
            }
            if ("IN_SERVICE".equals(t.status())) {
                throw new HoldException(ErrorCode.INVALID_STATE, "cannot cancel appointment with IN_SERVICE task " + t.taskId());
            }
            if ("SCHEDULED".equals(t.status()) || "WAITING".equals(t.status())) {
                targetTasks.add(t);
            } else {
                fixedTasks.add(t);
            }
        }
        if (targetTasks.isEmpty()) {
            throw new HoldException(ErrorCode.INVALID_STATE, "no cancellable tasks remaining");
        }

        Instant dbNow = dbClock(readJdbc);
        var order = loadOrderForCancelPolicy(patientActor, appt.orderId(), appt.orderRevision());
        // Validate CANCEL policy for every target task (does NOT require old equipment to still be active!)
        for (var t : targetTasks) {
            if (!t.serviceStart().isAfter(dbNow)) {
                throw new HoldException(ErrorCode.CONFLICT, "task " + t.taskId() + " already reached service start");
            }
            BookingRules rules = loadItemBookingRules(tenantId, appt.orderId(), appt.orderRevision(), t.itemId());
            if (rules != null) {
                try {
                    IdentityService.validateBookingActionInTx(rules, BookingAction.CANCEL, t.serviceStart(), dbNow);
                } catch (IdentityService.Conflict c) {
                    throw new HoldException(ErrorCode.CONFLICT, "cancel policy rejected task " + t.taskId(), c);
                }
            }
        }

        // Compute exact interval & quantity diff with N = empty, n = 0
        Set<UUID> targetItemIds = targetTasks.stream().map(TaskStateRow::itemId).collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        var oldSpans = collectCurrentSpans(tenantId, appt.holdId(), targetItemIds, appt.patientId());
        var oldQty = collectCurrentTargetQuantities(tenantId, appt.holdId(), targetItemIds);
        var bucketStates = loadBucketStates(tenantId, oldQty.keySet());
        ChangeDiffResult diff = AppointmentChangeDiff.compute(oldSpans, Map.of(), bucketStates, oldQty, Map.of());

        List<PersistedTaskSlot> oldSlots = buildPersistedOldSlots(tenantId, appt, targetTasks);
        PersistedSnapshot oldSnap = new PersistedSnapshot(oldSlots);
        PersistedSnapshot newSnap = new PersistedSnapshot(List.of());
        List<UUID> affectedIds = targetTasks.stream().map(TaskStateRow::taskId).toList();
        List<UUID> fixedIds = fixedTasks.stream().map(TaskStateRow::taskId).toList();

        UUID planId = UUID.randomUUID();
        UUID groupId = UUID.randomUUID();
        Instant expiresAt = CanonicalHoldPlan.truncateToMicros(dbNow.plus(CHANGE_PLAN_TTL));
        String oldJson = toJson(oldSnap);
        String newJson = toJson(newSnap);
        String digest = computeChangePlanDigest(tenantId, self.principalId(), self.patientId(),
            appt.appointmentId(), appt.holdId(), OP_CANCEL, planId, appt.version(),
            affectedIds, req.reason(), expiresAt, oldJson, newJson);

        List<PendingChangeRow> rows = List.of(
            new PendingChangeRow(planId, 1, affectedIds, oldJson, newJson, "{}", digest, dbNow, expiresAt));

        var candView = new ChangePlanCandidateView(
            planId, 1, OP_CANCEL, digest, expiresAt, appt.version(),
            affectedIds, fixedIds,
            toTaskSlotViews(targetTasks, oldSlots), List.of(),
            toReleaseSummary(diff), true);

        var res = new GenerateChangePlansResult(
            groupId, appt.appointmentId(), appt.version(), OP_CANCEL, "FEASIBLE",
            "CANCEL_DIRECT", false, List.of(), List.of(candView));
        return new PreparedChangeBatch(res, appt.appointmentId(), appt.holdId(), appt.version(),
            groupId, OP_CANCEL, req.reason(), rows);
    }

    private PreparedChangeBatch computeReschedulePlansOutsideTx(
        Actor patientActor, Self self, UUID tenantId, ApptContext appt, ChangePlanRequest req, RoutingMode routingMode
    ) {
        if (req.taskIds() == null || req.taskIds().isEmpty()) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "reschedule requires non-empty taskIds");
        }
        if (req.windowStart() == null || req.windowEnd() == null || !req.windowStart().isBefore(req.windowEnd())) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "invalid reschedule window");
        }
        PatientConstraintInput rawConstraints = req.constraints() != null
            ? req.constraints()
            : new PatientConstraintInput(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                null, false, true, null, 3, List.of());
        if (rawConstraints.topK() < 1 || rawConstraints.topK() > MAX_CHANGE_TOP_K) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "topK must be 1.." + MAX_CHANGE_TOP_K);
        }

        var taskById = new LinkedHashMap<UUID, TaskStateRow>();
        var taskByItemId = new LinkedHashMap<UUID, TaskStateRow>();
        for (var t : appt.tasks()) {
            taskById.put(t.taskId(), t);
            taskByItemId.put(t.itemId(), t);
        }

        var targetTasks = new ArrayList<TaskStateRow>();
        var targetTaskIdSet = new LinkedHashSet<UUID>();
        for (UUID tid : req.taskIds()) {
            if (!targetTaskIdSet.add(tid)) {
                throw new HoldException(ErrorCode.INVALID_INPUT, "duplicate taskId in reschedule request: " + tid);
            }
            TaskStateRow t = taskById.get(tid);
            if (t == null) {
                throw new HoldException(ErrorCode.INVALID_INPUT, "task does not belong to appointment: " + tid);
            }
            if (!"SCHEDULED".equals(t.status())) {
                throw new HoldException(ErrorCode.INVALID_STATE, "only SCHEDULED tasks may be rescheduled; task " + tid + " is " + t.status());
            }
            if ("AT_RISK".equals(t.recoveryStatus())) {
                throw new HoldException(ErrorCode.INVALID_STATE, "AT_RISK task cannot be rescheduled: " + tid);
            }
            targetTasks.add(t);
        }
        var fixedTasks = appt.tasks().stream().filter(t -> !targetTaskIdSet.contains(t.taskId())).toList();
        var movableItemIds = targetTasks.stream().map(TaskStateRow::itemId).collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));

        Instant dbNow = dbClock(readJdbc);
        // Validate RESCHEDULE_FROM policy on every old start of M
        for (var t : targetTasks) {
            if (!t.serviceStart().isAfter(dbNow)) {
                throw new HoldException(ErrorCode.CONFLICT, "task " + t.taskId() + " already reached service start");
            }
            BookingRules rules = loadItemBookingRules(tenantId, appt.orderId(), appt.orderRevision(), t.itemId());
            if (rules != null) {
                try {
                    IdentityService.validateBookingActionInTx(rules, BookingAction.RESCHEDULE_FROM, t.serviceStart(), dbNow);
                } catch (IdentityService.Conflict c) {
                    throw new HoldException(ErrorCode.CONFLICT, "reschedule-from policy rejected task " + t.taskId(), c);
                }
            }
        }

        // Propagate DAG constraints from fixed tasks F onto movable tasks M (§4)
        var propagatedAllowedWindows = new LinkedHashMap<UUID, List<TimeInterval>>(rawConstraints.perItemAllowedWindows());
        var deps = loadOrderDependencies(tenantId, appt.orderId(), appt.orderRevision());
        for (var dep : deps) {
            boolean preMovable = movableItemIds.contains(dep.preItemId());
            boolean sucMovable = movableItemIds.contains(dep.itemId());
            if (!preMovable && sucMovable) {
                TaskStateRow f = taskByItemId.get(dep.preItemId());
                if (f != null && !"CANCELLED".equals(f.status())) {
                    if ("IN_SERVICE".equals(f.status()) || "AT_RISK".equals(f.recoveryStatus())) {
                        throw new HoldException(ErrorCode.INVALID_STATE, "fixed predecessor " + f.taskId() + " has unknown completion or is AT_RISK");
                    }
                    Instant fEnd = "COMPLETED".equals(f.status()) && f.endedAt() != null ? f.endedAt() : f.serviceEnd();
                    Instant minStart = fEnd.plusSeconds(dep.minGapSeconds());
                    if (!minStart.isBefore(req.windowEnd())) {
                        return emptyChangeBatch(appt, OP_RESCHEDULE, "INFEASIBLE_IN_CANDIDATE_DOMAIN", "DAG_FIXED_PREDECESSOR_BOUND");
                    }
                    intersectAllowedWindow(propagatedAllowedWindows, dep.itemId(), new TimeInterval(minStart, req.windowEnd()));
                }
            } else if (preMovable && !sucMovable) {
                TaskStateRow f = taskByItemId.get(dep.itemId());
                if (f != null && !"CANCELLED".equals(f.status())) {
                    if ("IN_SERVICE".equals(f.status()) || "COMPLETED".equals(f.status()) || "AT_RISK".equals(f.recoveryStatus())) {
                        throw new HoldException(ErrorCode.INVALID_STATE, "fixed successor " + f.taskId() + " cannot constrain movable predecessor");
                    }
                    Instant maxEnd = f.serviceStart().minusSeconds(dep.minGapSeconds());
                    if (!req.windowStart().isBefore(maxEnd)) {
                        return emptyChangeBatch(appt, OP_RESCHEDULE, "INFEASIBLE_IN_CANDIDATE_DOMAIN", "DAG_FIXED_SUCCESSOR_BOUND");
                    }
                    intersectAllowedWindow(propagatedAllowedWindows, dep.preItemId(), new TimeInterval(req.windowStart(), maxEnd));
                }
            }
        }

        // Request slightly more candidates (up to topK + 1) so filtering a no-op identical schedule still yields up to topK
        int solveTopK = Math.min(MAX_CHANGE_TOP_K + 1, rawConstraints.topK() + 1);
        var effectiveConstraints = new PatientConstraintInput(
            propagatedAllowedWindows,
            rawConstraints.requiredStaffIds(), rawConstraints.requiredEquipmentIds(),
            rawConstraints.preferredStaffIds(), rawConstraints.preferredEquipmentIds(),
            rawConstraints.preferredWindows(), rawConstraints.latestServiceEnd(),
            rawConstraints.sameDayRequired(), rawConstraints.allowCrossDay(),
            null, solveTopK, rawConstraints.allowedSubstitutions());

        SolveFacadeResult solved;
        try {
            UUID revocableOwnOfferId = WaitlistDeltaSupport.findPendingChangeOfferIdForAppointment(
                readJdbc, tenantId, appt.appointmentId()).orElse(null);
            solved = OrderCandidateFacade.solveRescheduleAsPatientExcludingOwnOffer(
                identity, patientActor, tenantId, appt.orderId(), appt.orderRevision(),
                appt.holdId(), movableItemIds, revocableOwnOfferId, req.windowStart(), req.windowEnd(),
                effectiveConstraints, solveBudgetMs, routingMode, cpSatDelegate);
        } catch (IdentityService.Denied d) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "patient authorization failed", d);
        } catch (IdentityService.Conflict c) {
            throw new HoldException(ErrorCode.STALE, "order or rule conflict during reschedule solve", c);
        } catch (IdentityService.ClockUncertain cu) {
            throw new HoldException(ErrorCode.CLOCK_UNCERTAIN, cu.getMessage(), cu);
        }

        var limitations = new ArrayList<String>();
        if (solved.completenessError() != null) limitations.add(solved.completenessError());
        if (solved.domainTruncated()) limitations.add("FINITE_DOMAIN_LIMITED");
        if (solved.tiered().degraded() && solved.tiered().degradeReason() != null) {
            limitations.add("DEGRADED:" + solved.tiered().degradeReason());
        }

        if (solved.completenessError() != null
            || solved.tiered().report().status() != SolveStatus.FEASIBLE
            || solved.verifiedCandidates().isEmpty()) {
            String st = solved.completenessError() != null ? "UNKNOWN"
                : (solved.domainTruncated() && solved.tiered().report().status() == SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN
                    ? "LIMITED" : solved.tiered().report().status().name());
            var res = new GenerateChangePlansResult(
                null, appt.appointmentId(), appt.version(), OP_RESCHEDULE, st,
                solved.tiered().selectedPath(), solved.tiered().degraded(), limitations, List.of());
            return new PreparedChangeBatch(res, appt.appointmentId(), appt.holdId(), appt.version(),
                null, OP_RESCHEDULE, req.reason(), List.of());
        }

        // Load old slots, spans, and target quantities for diffing & no-op filtering
        List<PersistedTaskSlot> oldSlots = buildPersistedOldSlots(tenantId, appt, targetTasks);
        var oldSpans = collectCurrentSpans(tenantId, appt.holdId(), movableItemIds, appt.patientId());
        var oldQty = collectCurrentTargetQuantities(tenantId, appt.holdId(), movableItemIds);
        Instant expiresAt = CanonicalHoldPlan.truncateToMicros(solved.asOf().plus(CHANGE_PLAN_TTL));
        UUID groupId = UUID.randomUUID();
        List<UUID> affectedIds = targetTasks.stream().map(TaskStateRow::taskId).toList();
        List<UUID> fixedIds = fixedTasks.stream().map(TaskStateRow::taskId).toList();

        var pendingRows = new ArrayList<PendingChangeRow>();
        var candidateViews = new ArrayList<ChangePlanCandidateView>();
        int rank = 0;

        for (VerifiedCandidate vc : solved.verifiedCandidates()) {
            if (rank >= rawConstraints.topK()) break;

            // Build new target slots and check RESCHEDULE policy + no-op filter + exact diff
            var newSlots = new ArrayList<PersistedTaskSlot>(targetTasks.size());
            var newSpans = new LinkedHashMap<SubjectKey, List<TimeInterval>>();
            var newQty = new LinkedHashMap<BucketKey, Long>();
            boolean policyOk = true;

            for (var t : targetTasks) {
                ChoiceBinding b = vc.bindingsByItem().get(t.itemId());
                if (b == null) { policyOk = false; break; }
                BookingRules rules = loadItemBookingRules(tenantId, appt.orderId(), appt.orderRevision(), t.itemId());
                if (rules != null) {
                    try {
                        IdentityService.validateBookingActionInTx(rules, BookingAction.RESCHEDULE, b.serviceStart(), solved.asOf());
                    } catch (IdentityService.Conflict c) {
                        policyOk = false;
                        break;
                    }
                }
                var pUnits = new ArrayList<PersistedUnit>();
                for (var u : b.units()) {
                    Instant[] iv = b.unitIntervals().get(u.unitId());
                    pUnits.add(new PersistedUnit(u.resourceKind(), u.resourceId(), u.unitId(),
                        CanonicalHoldPlan.toEpochMicros(iv[0]), CanonicalHoldPlan.toEpochMicros(iv[1])));
                    newSpans.computeIfAbsent(new SubjectKey("UNIT", u.unitId()), k -> new ArrayList<>())
                        .add(new TimeInterval(iv[0], iv[1]));
                }
                newSpans.computeIfAbsent(new SubjectKey("PATIENT", appt.patientId()), k -> new ArrayList<>())
                    .add(new TimeInterval(b.patientStart(), b.patientEnd()));

                var pSubs = b.substitutions().stream()
                    .map(s -> new PersistedSub(b.combinationId(), s.resourceKind(), s.sourceId(), s.targetId()))
                    .toList();
                newSlots.add(new PersistedTaskSlot(
                    t.taskId(), t.itemId(), b.ruleRef(), b.ruleDigest(), b.combinationId(), t.version(),
                    CanonicalHoldPlan.toEpochMicros(b.serviceStart()), CanonicalHoldPlan.toEpochMicros(b.serviceEnd()),
                    CanonicalHoldPlan.toEpochMicros(b.patientStart()), CanonicalHoldPlan.toEpochMicros(b.patientEnd()),
                    pUnits, pSubs, b.resourceVersions(), b.quotaExpectations()));

                // Compute new quantities from candidate demands
                var rule = solved.snapshot().rulesByItem().get(t.itemId());
                if (rule != null) {
                    var stockByCons = new HashMap<UUID, Long>();
                    for (var cn : rule.consumableNeeds()) {
                        newQty.merge(new BucketKey("STOCK", cn.consumableId()), (long) cn.quantity(), Math::addExact);
                        stockByCons.put(cn.consumableId(), (long) cn.quantity());
                    }
                    for (var qe : b.quotaExpectations()) {
                        long qNeed = 1L;
                        var qbMeta = solved.facts().quotaBalances().stream()
                            .filter(qb -> qb.bucketId().equals(qe.id())).findFirst().orElse(null);
                        if (qbMeta != null && qbMeta.kind() == QuotaResourceKind.CONSUMABLE) {
                            qNeed = stockByCons.getOrDefault(qbMeta.parentId(), 1L);
                        }
                        newQty.merge(new BucketKey("QUOTA", qe.id()), qNeed, Math::addExact);
                    }
                }
            }
            if (!policyOk) continue;

            // Filter out no-op schedule identical to old arrangement (§4)
            if (isScheduleIdentical(oldSlots, newSlots)) continue;

            // Compute exact diff & verify quantity feasibility
            var allBucketKeys = new LinkedHashSet<BucketKey>();
            allBucketKeys.addAll(oldQty.keySet());
            allBucketKeys.addAll(newQty.keySet());
            var bucketStates = loadBucketStates(tenantId, allBucketKeys);
            ChangeDiffResult diff;
            try {
                diff = AppointmentChangeDiff.compute(oldSpans, newSpans, bucketStates, oldQty, newQty);
            } catch (IllegalArgumentException overlap) {
                continue;
            }
            if (!diff.allBucketsFeasible()) continue;

            // Full-order DAG re-check across F ∪ M'
            if (!verifyFullOrderDag(deps, appt.tasks(), newSlots)) continue;

            rank++;
            UUID planId = UUID.randomUUID();
            String oldJson = toJson(new PersistedSnapshot(oldSlots));
            String newJson = toJson(new PersistedSnapshot(newSlots));
            String digest = computeChangePlanDigest(tenantId, self.principalId(), self.patientId(),
                appt.appointmentId(), appt.holdId(), OP_RESCHEDULE, planId, appt.version(),
                affectedIds, req.reason(), expiresAt, oldJson, newJson);

            pendingRows.add(new PendingChangeRow(planId, rank, affectedIds, oldJson, newJson,
                PatientConstraintCodec.serializeV2(rawConstraints), digest, solved.asOf(), expiresAt));
            candidateViews.add(new ChangePlanCandidateView(
                planId, rank, OP_RESCHEDULE, digest, expiresAt, appt.version(),
                affectedIds, fixedIds,
                toTaskSlotViews(targetTasks, oldSlots), toTaskSlotViews(targetTasks, newSlots),
                toReleaseSummary(diff), true));
        }

        if (pendingRows.isEmpty()) {
            var res = new GenerateChangePlansResult(
                null, appt.appointmentId(), appt.version(), OP_RESCHEDULE, "INFEASIBLE_IN_CANDIDATE_DOMAIN",
                solved.tiered().selectedPath(), solved.tiered().degraded(), limitations, List.of());
            return new PreparedChangeBatch(res, appt.appointmentId(), appt.holdId(), appt.version(),
                null, OP_RESCHEDULE, req.reason(), List.of());
        }

        var res = new GenerateChangePlansResult(
            groupId, appt.appointmentId(), appt.version(), OP_RESCHEDULE, "FEASIBLE",
            solved.tiered().selectedPath(), solved.tiered().degraded(), limitations, candidateViews);
        return new PreparedChangeBatch(res, appt.appointmentId(), appt.holdId(), appt.version(),
            groupId, OP_RESCHEDULE, req.reason(), pendingRows);
    }

    /**
     * Atomically commits a previewed CANCEL change plan.
     */
    public ChangeCommitResult cancel(Actor patientActor, UUID tenantId, UUID appointmentId,
                                     ChangeCommitCommand cmd) {
        return cancel(patientActor, tenantId, appointmentId, cmd, p -> {});
    }

    public ChangeCommitResult cancel(Actor patientActor, UUID tenantId, UUID appointmentId,
                                     ChangeCommitCommand cmd, ChangeFaultHook hook) {
        return executeCommit(patientActor, tenantId, appointmentId, OP_CANCEL, cmd, hook == null ? p -> {} : hook);
    }

    /**
     * Atomically commits a previewed RESCHEDULE change plan (single PG root tx, GiST self-overlap safe).
     */
    public ChangeCommitResult reschedule(Actor patientActor, UUID tenantId, UUID appointmentId,
                                         ChangeCommitCommand cmd) {
        return reschedule(patientActor, tenantId, appointmentId, cmd, p -> {});
    }

    public ChangeCommitResult reschedule(Actor patientActor, UUID tenantId, UUID appointmentId,
                                         ChangeCommitCommand cmd, ChangeFaultHook hook) {
        return executeCommit(patientActor, tenantId, appointmentId, OP_RESCHEDULE, cmd, hook == null ? p -> {} : hook);
    }

    private ChangeCommitResult executeCommit(
        Actor patientActor, UUID tenantId, UUID appointmentId, String expectedAction,
        ChangeCommitCommand cmd, ChangeFaultHook hook
    ) {
        if (patientActor == null || tenantId == null || appointmentId == null || cmd == null) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "missing commit parameter");
        }
        if (!patientActor.tenantId().equals(tenantId)) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "cross-tenant appointment change attempt");
        }
        String reqDigest = CanonicalHoldPlan.operationRequestDigest(
            tenantId, patientActor.id(), expectedAction, appointmentId, cmd.expectedVersion(), cmd.planId() + ":" + cmd.planDigest());

        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return identity.withPatientHoldTransaction(patientActor, tenantId, ctx ->
                    executeCommitInTx(ctx.jdbc(), ctx.identity(), patientActor, tenantId, appointmentId,
                        expectedAction, cmd, "BOOKING", null, hook));
            } catch (HoldException hex) {
                throw hex;
            } catch (IdentityService.NotFound nf) {
                throw nf;
            } catch (IdentityService.Denied d) {
                throw new HoldException(ErrorCode.UNAUTHORIZED, "patient authorization failed", d);
            } catch (IdentityService.Conflict c) {
                throw new HoldException(ErrorCode.STALE, "rule, policy, resource safety, or version conflict", c);
            } catch (IdentityService.ClockUncertain cu) {
                throw new HoldException(ErrorCode.CLOCK_UNCERTAIN, cu.getMessage(), cu);
            } catch (DataAccessException dae) {
                String state = sqlState(dae);
                if (("40P01".equals(state) || "40001".equals(state)) && attempt == 0) continue;
                if ("23505".equals(state)) {
                    var recOpt = findCommittedReceiptReadOnly(patientActor, tenantId, expectedAction, cmd.idempotencyKey(), reqDigest);
                    if (recOpt.isPresent()) return recOpt.get();
                    throw new HoldException(ErrorCode.CONFLICT, "database constraint conflict (23505)", dae);
                }
                if ("23P01".equals(state)) {
                    throw new HoldException(ErrorCode.RESOURCE_CONFLICT, "resource or patient exclusion conflict (23P01)", dae);
                }
                if ("55P03".equals(state) || "40P01".equals(state) || "40001".equals(state)) {
                    throw new HoldException(ErrorCode.RETRYABLE_LOCK_FAILURE, "retryable lock failure (" + state + ")", dae);
                }
                throw dae;
            }
        }
        throw new HoldException(ErrorCode.RETRYABLE_LOCK_FAILURE, "exhausted retry budget");
    }

    /**
     * D-M08-04 §3.5: Shared in-transaction commit kernel for both ordinary patient API (expectedPurpose="BOOKING")
     * and AgentChangeExecutionService (expectedPurpose="AGENT", expectedAgentRunId=execRunId).
     * Strictly isolates BOOKING / AGENT / WAITLIST / RECOVERY purposes and runs all Module 4 GiST, stock, quota,
     * waitlist revocation, operation_receipt, and TransactionalOutbox writes inside the caller's root PG tx.
     */
    public ChangeCommitResult executeCommitInTx(
        JdbcTemplate jdbc, Self self, Actor patientActor, UUID tenantId, UUID appointmentId,
        String expectedAction, ChangeCommitCommand cmd, String expectedPurpose, UUID expectedAgentRunId,
        ChangeFaultHook hook
    ) {
        ChangeFaultHook cb = hook == null ? p -> {} : hook;
        String reqDigest = CanonicalHoldPlan.operationRequestDigest(
            tenantId, self.principalId(), expectedAction, appointmentId, cmd.expectedVersion(), cmd.planId() + ":" + cmd.planDigest());

        // 1. Authorized receipt-first idempotency check (allows replay even after version advanced!)
        var existingRec = findReceiptInTx(jdbc, tenantId, self.principalId(), expectedAction, cmd.idempotencyKey(), reqDigest);
        if (existingRec.isPresent()) return existingRec.get();

        // 2. Lock appointment and verify ownership
        var appts = jdbc.query("""
            SELECT hold_id, patient_id, order_id, order_revision, status, version
            FROM appointment WHERE tenant_id = ? AND id = ? FOR UPDATE
            """, (rs, n) -> new Object[]{
                rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class), rs.getLong(4),
                rs.getString(5), rs.getLong(6)
            }, tenantId, appointmentId);
        if (appts.isEmpty()) throw new IdentityService.NotFound();
        var aRow = appts.getFirst();
        UUID holdId = (UUID) aRow[0];
        UUID apptPatientId = (UUID) aRow[1];
        UUID orderId = (UUID) aRow[2];
        long orderRev = (Long) aRow[3];
        String apptStatus = (String) aRow[4];
        long apptVer = (Long) aRow[5];

        if (!self.patientId().equals(apptPatientId)) {
            throw new IdentityService.NotFound();
        }

        // 3. Lock appointment_change row & verify action, purpose, agent_run_id, state, digest, ownership, version, TTL
        var changes = jdbc.query("""
            SELECT principal_id, patient_id, appointment_id, hold_id, action, expected_version,
                   old_snapshot::text, new_snapshot::text, affected_task_ids::text,
                   reason, plan_digest, expires_at, state, purpose, agent_run_id
            FROM appointment_change
            WHERE tenant_id = ? AND id = ?
            FOR UPDATE
            """, (rs, n) -> new Object[]{
                rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class), rs.getObject(4, UUID.class),
                rs.getString(5), rs.getLong(6),
                rs.getString(7), rs.getString(8), rs.getString(9),
                rs.getString(10), rs.getString(11),
                rs.getObject(12, OffsetDateTime.class).toInstant(), rs.getString(13),
                rs.getString(14), rs.getObject(15, UUID.class)
            }, tenantId, cmd.planId());
        if (changes.isEmpty()) {
            throw new HoldException(ErrorCode.CONFLICT, "change plan not found");
        }
        var ch = changes.getFirst();
        if (!expectedPurpose.equals(ch[13])) {
            throw new HoldException(ErrorCode.CONFLICT,
                "change plan purpose mismatch: expected " + expectedPurpose + ", actual " + ch[13]);
        }
        if ("AGENT".equals(expectedPurpose)) {
            if (expectedAgentRunId == null || !expectedAgentRunId.equals(ch[14])) {
                throw new HoldException(ErrorCode.UNAUTHORIZED,
                    "AGENT change plan does not belong to execution run " + expectedAgentRunId);
            }
        }
        if (!self.principalId().equals(ch[0]) || !self.patientId().equals(ch[1])
            || !appointmentId.equals(ch[2]) || !holdId.equals(ch[3])) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "change plan does not belong to this appointment/patient");
        }
        if (!expectedAction.equals(ch[4])) {
            throw new HoldException(ErrorCode.CONFLICT, "change plan action mismatch: expected " + expectedAction);
        }
        if (!"VERIFIED".equals(ch[12])) {
            throw new HoldException(ErrorCode.INVALID_STATE, "change plan already consumed");
        }
        if (!cmd.planDigest().equals(ch[10])) {
            throw new HoldException(ErrorCode.CONFLICT, "change plan digest mismatch");
        }
        if (apptVer != cmd.expectedVersion() || (Long) ch[5] != cmd.expectedVersion()) {
            throw new HoldException(ErrorCode.STALE, "appointment version mismatch");
        }

        // Recompute canonical CHANGE_V1 digest from parsed domain DTOs (never raw PG jsonb::text!)
        String oldJson = toJson(fromJson((String) ch[6], PersistedSnapshot.class));
        String newJson = toJson(fromJson((String) ch[7], PersistedSnapshot.class));
        List<UUID> affectedTaskIds = parseUuidList((String) ch[8]);
        String reason = (String) ch[9];
        Instant expiresAt = (Instant) ch[11];
        String recomputed = computeChangePlanDigest(tenantId, self.principalId(), self.patientId(),
            appointmentId, holdId, expectedAction, cmd.planId(), (Long) ch[5],
            affectedTaskIds, reason, expiresAt, oldJson, newJson);
        if (!recomputed.equals(ch[10])) {
            throw new HoldException(ErrorCode.CONFLICT, "change plan canonical digest verification failed");
        }

        // Single DB clock decision point AFTER locks held: strictly now < expiresAt
        Instant now = dbClock(jdbc);
        var nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        if (!now.isBefore(expiresAt)) {
            throw new HoldException(ErrorCode.PLAN_EXPIRED, "change plan expired at DB clock");
        }
        if ("CANCELLED".equals(apptStatus) || "COMPLETED".equals(apptStatus)) {
            throw new HoldException(ErrorCode.INVALID_STATE, "appointment is terminal: " + apptStatus);
        }

        // Lock booking_hold and all exam_task rows for this appointment
        jdbc.queryForObject("SELECT id FROM booking_hold WHERE tenant_id = ? AND id = ? FOR UPDATE", UUID.class, tenantId, holdId);
        var allTasks = loadLockedTasks(jdbc, tenantId, appointmentId);

        if (OP_CANCEL.equals(expectedAction)) {
            WaitlistDeltaSupport.revokePendingChangeWaitlistForAppointmentInTx(
                jdbc, outbox, tenantId, appointmentId, "APPOINTMENT_CANCELLED", now, true);
            return applyCancelInTx(jdbc, self, tenantId, appointmentId, holdId, orderId, orderRev,
                apptVer, cmd, reqDigest, allTasks, affectedTaskIds, oldJson, now, nowOdt, cb);
        } else {
            WaitlistDeltaSupport.revokePendingChangeWaitlistForAppointmentInTx(
                jdbc, outbox, tenantId, appointmentId, "APPOINTMENT_RESCHEDULED", now, true);
            return applyRescheduleInTx(jdbc, patientActor, self, tenantId, appointmentId, holdId, orderId, orderRev,
                apptVer, cmd, reqDigest, allTasks, affectedTaskIds, oldJson, newJson, now, nowOdt, cb,
                null, null, null, null);
        }
    }

    private ChangeCommitResult applyCancelInTx(
        JdbcTemplate jdbc, Self self, UUID tenantId, UUID appointmentId, UUID holdId, UUID orderId, long orderRev,
        long apptVer, ChangeCommitCommand cmd, String reqDigest,
        List<TaskStateRow> allTasks, List<UUID> affectedTaskIds, String oldJson,
        Instant now, OffsetDateTime nowOdt, ChangeFaultHook hook
    ) {
        PersistedSnapshot oldSnap = fromJson(oldJson, PersistedSnapshot.class);
        var expectedOldVerByTask = new HashMap<UUID, Long>();
        for (var s : oldSnap.tasks()) expectedOldVerByTask.put(s.taskId(), s.oldTaskVersion());

        var targetTasks = new ArrayList<TaskStateRow>();
        int completedCount = 0;
        int alreadyCancelled = 0;
        for (var t : allTasks) {
            if ("AT_RISK".equals(t.recoveryStatus()) || "IN_SERVICE".equals(t.status())) {
                throw new HoldException(ErrorCode.INVALID_STATE, "task " + t.taskId() + " is " + t.status() + "/" + t.recoveryStatus());
            }
            if ("SCHEDULED".equals(t.status()) || "WAITING".equals(t.status())) {
                targetTasks.add(t);
            } else if ("COMPLETED".equals(t.status())) {
                completedCount++;
            } else if ("CANCELLED".equals(t.status())) {
                alreadyCancelled++;
            }
        }
        Set<UUID> currentTargetIds = targetTasks.stream().map(TaskStateRow::taskId).collect(java.util.stream.Collectors.toSet());
        if (!currentTargetIds.equals(new HashSet<>(affectedTaskIds))) {
            throw new HoldException(ErrorCode.STALE, "cancellable task set changed since preview");
        }
        for (var t : targetTasks) {
            if (!Objects.equals(expectedOldVerByTask.get(t.taskId()), t.version())) {
                throw new HoldException(ErrorCode.STALE, "task version changed since preview: " + t.taskId());
            }
            if (!t.serviceStart().isAfter(now)) {
                throw new HoldException(ErrorCode.CONFLICT, "task already reached service start: " + t.taskId());
            }
            BookingRules rules = loadItemBookingRulesInTx(jdbc, tenantId, orderId, orderRev, t.itemId());
            if (rules != null) {
                IdentityService.validateBookingActionInTx(rules, BookingAction.CANCEL, t.serviceStart(), now);
            }
        }

        Set<UUID> targetItemIds = targetTasks.stream().map(TaskStateRow::itemId).collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        var oldSpans = collectCurrentSpansInTx(jdbc, tenantId, holdId, targetItemIds, self.patientId());
        var oldQty = collectCurrentTargetQuantitiesInTx(jdbc, tenantId, holdId, targetItemIds);

        // Lock balances & occupancy days in canonical order
        var stockToRestore = new TreeMap<UUID, Long>(Comparator.comparing(UUID::toString));
        var quotaToRestore = new TreeMap<UUID, Long>(Comparator.comparing(UUID::toString));
        for (var e : oldQty.entrySet()) {
            if ("STOCK".equals(e.getKey().kind())) stockToRestore.put(e.getKey().bucketId(), e.getValue());
            else quotaToRestore.put(e.getKey().bucketId(), e.getValue());
        }
        for (UUID cid : stockToRestore.keySet()) {
            jdbc.queryForList("SELECT version FROM stock_balance WHERE tenant_id=? AND consumable_id=? FOR UPDATE", tenantId, cid);
        }
        for (UUID bid : quotaToRestore.keySet()) {
            jdbc.queryForList("SELECT version FROM quota_balance WHERE tenant_id=? AND bucket_id=? FOR UPDATE", tenantId, bid);
        }
        var dayKeys = collectOccupancyDays(oldSpans, Map.of());
        for (var dk : dayKeys) {
            jdbc.queryForList("SELECT version FROM occupancy_day_version WHERE tenant_id=? AND subject_kind=? AND subject_id=? AND utc_day=? FOR UPDATE",
                tenantId, dk.subjectKind(), dk.subjectId(), dk.utcDay());
        }

        // Restore balances conditionally
        for (var e : stockToRestore.entrySet()) {
            int upd = jdbc.update("UPDATE stock_balance SET reserved = reserved - ?, version = version + 1 WHERE tenant_id=? AND consumable_id=? AND reserved >= ?",
                e.getValue(), tenantId, e.getKey(), e.getValue());
            if (upd != 1) throw new HoldException(ErrorCode.CONFLICT, "stock balance restore conservation failed");
        }
        for (var e : quotaToRestore.entrySet()) {
            int upd = jdbc.update("UPDATE quota_balance SET general_held = general_held - ?, version = version + 1 WHERE tenant_id=? AND bucket_id=? AND general_held >= ?",
                e.getValue(), tenantId, e.getKey(), e.getValue());
            if (upd != 1) throw new HoldException(ErrorCode.CONFLICT, "quota balance restore conservation failed");
        }
        hook.onStage(ChangeFaultPoint.AFTER_BALANCE_DELTA);

        // Release dual-null reservations, deactivate target allocations & hold_items, mark target tasks CANCELLED
        for (var t : targetTasks) {
            jdbc.update("UPDATE stock_reservation SET released_at=? WHERE tenant_id=? AND hold_id=? AND item_id=? AND released_at IS NULL AND consumed_at IS NULL",
                nowOdt, tenantId, holdId, t.itemId());
            jdbc.update("UPDATE quota_reservation SET released_at=? WHERE tenant_id=? AND hold_id=? AND item_id=? AND released_at IS NULL AND consumed_at IS NULL",
                nowOdt, tenantId, holdId, t.itemId());
            jdbc.update("UPDATE resource_allocation SET active=false WHERE tenant_id=? AND hold_id=? AND item_id=? AND active",
                tenantId, holdId, t.itemId());
            jdbc.update("UPDATE hold_item SET active=false WHERE tenant_id=? AND hold_id=? AND item_id=? AND active",
                tenantId, holdId, t.itemId());
            jdbc.update("UPDATE exam_task SET status='CANCELLED', cancelled_at=?, version=version+1 WHERE tenant_id=? AND id=? AND version=?",
                nowOdt, tenantId, t.taskId(), t.version());
        }
        hook.onStage(ChangeFaultPoint.AFTER_EXIT_OLD_ACTIVE);

        long newApptVer = apptVer + 1;
        String finalStatus = (completedCount == 0) ? "CANCELLED" : "COMPLETED";
        int totalCancelled = alreadyCancelled + targetTasks.size();

        if ("CANCELLED".equals(finalStatus)) {
            jdbc.update("UPDATE appointment SET status='CANCELLED', cancelled_at=?, version=? WHERE tenant_id=? AND id=? AND version=?",
                nowOdt, newApptVer, tenantId, appointmentId, apptVer);
            // Full cancel ends commitment on booking_hold & supersedes old VERIFIED plans so order can be freshly rebooked!
            jdbc.update("UPDATE booking_hold SET commitment_ended_at=? WHERE tenant_id=? AND id=? AND commitment_ended_at IS NULL",
                nowOdt, tenantId, holdId);
            jdbc.update("UPDATE schedule_plan SET state='SUPERSEDED' WHERE tenant_id=? AND order_id=? AND state='VERIFIED' AND purpose='BOOKING'",
                tenantId, orderId);
        } else {
            jdbc.update("UPDATE appointment SET status='COMPLETED', completed_at=COALESCE(completed_at, ?), version=? WHERE tenant_id=? AND id=? AND version=?",
                nowOdt, newApptVer, tenantId, appointmentId, apptVer);
        }
        hook.onStage(ChangeFaultPoint.AFTER_APPOINTMENT_UPDATE);

        int chUpd = jdbc.update("""
            UPDATE appointment_change SET state='APPLIED', applied_at=?, result_version=?
            WHERE tenant_id=? AND id=? AND state='VERIFIED'
            """, nowOdt, newApptVer, tenantId, cmd.planId());
        if (chUpd != 1) throw new HoldException(ErrorCode.INVALID_STATE, "change plan already consumed");
        hook.onStage(ChangeFaultPoint.AFTER_CHANGE_APPLIED);

        // Advance occupancy_day_version & emit UnitDayPlanChanged
        bumpOccupancyDaysAndEmitUnitEvents(jdbc, tenantId, appointmentId, newApptVer, dayKeys, now);

        ChangeDiffResult diff = AppointmentChangeDiff.compute(oldSpans, Map.of(), Map.of(), oldQty, Map.of());
        ReleaseSummaryView relView = toReleaseSummary(diff);

        // Write CANCEL operation_receipt & Outbox events
        var result = new ChangeCommitResult(
            cmd.planId(), appointmentId, OP_CANCEL, newApptVer, finalStatus,
            completedCount, totalCancelled, affectedTaskIds, now, relView, false);
        insertChangeReceipt(jdbc, tenantId, self.principalId(), OP_CANCEL, cmd.idempotencyKey(), reqDigest, holdId, nowOdt, result);
        hook.onStage(ChangeFaultPoint.AFTER_RECEIPT);

        outbox.append(tenantId.toString(),
            HoldEventEnvelope.appointmentCancelledEventId(tenantId, appointmentId, newApptVer),
            HoldEventEnvelope.appointmentCancelled(tenantId, appointmentId, cmd.planId(), newApptVer, finalStatus, affectedTaskIds, now));
        emitResourcesReleasedIfNonEmpty(jdbc, tenantId, appointmentId, cmd.planId(), newApptVer, diff, now);
        hook.onStage(ChangeFaultPoint.AFTER_OUTBOX);
        com.medslot.infrastructure.observation.Observation.committed(com.medslot.infrastructure.observation.Observation.Operation.BOOKING,com.medslot.infrastructure.observation.Observation.Outcome.COMMITTED);

        return result;
    }

    public record WaitlistChangeApplyResult(
        ChangeCommitResult commitResult,
        ChangeDiffResult diff
    ) {}

    /**
     * Same-transaction authoritative CHANGE waitlist acceptance kernel (D-M05-02 §6.2, §8.4).
     * Caller holds tenant root lock and has verified offer/entry/digest/DB-clock/owner; this method:
     * 1. Verifies appointment_change.purpose = 'WAITLIST' and bindings to (entryId, offerId).
     * 2. Removes ONLY this offer's WAITLIST_DELTA booking_span_guard rows (zero external window!).
     * 3. Converts this offer's delta stock/quota reservations (converted_at = now) and applies B <- B + (n - o) - a = B - l.
     * 4. Reuses the exact GiST self-overlap safe swap, preserving fixed tasks, old Hold identity, and actual_usage.
     * 5. Advances appointment/task/day versions, marks appointment_change APPLIED, and emits waitlistManaged ResourcesReleased.
     */
    public WaitlistChangeApplyResult applyWaitlistChangeOfferInTx(
        JdbcTemplate jdbc, Actor patientActor, Self self, UUID tenantId, UUID appointmentId,
        UUID changeId, String expectedPlanDigest, UUID waitlistEntryId, UUID waitlistOfferId, UUID waitlistChainId,
        Instant now, OffsetDateTime nowOdt, ChangeFaultHook faultHook
    ) {
        ChangeFaultHook hook = faultHook == null ? p -> {} : faultHook;
        var apptRows = jdbc.query("""
            SELECT hold_id, patient_id, order_id, order_revision, status, version
            FROM appointment
            WHERE tenant_id = ? AND id = ?
            FOR UPDATE
            """, (rs, n) -> new Object[]{
                rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class), rs.getLong(4),
                rs.getString(5), rs.getLong(6)
            }, tenantId, appointmentId);
        if (apptRows.isEmpty()) throw new IdentityService.NotFound();
        var aRow = apptRows.getFirst();
        UUID holdId = (UUID) aRow[0];
        UUID apptPatientId = (UUID) aRow[1];
        UUID orderId = (UUID) aRow[2];
        long orderRev = (Long) aRow[3];
        String apptStatus = (String) aRow[4];
        long apptVer = (Long) aRow[5];
        if (!self.patientId().equals(apptPatientId)) throw new IdentityService.NotFound();
        if ("CANCELLED".equals(apptStatus) || "COMPLETED".equals(apptStatus)) {
            throw new HoldException(ErrorCode.INVALID_STATE, "appointment is terminal: " + apptStatus);
        }

        var changes = jdbc.query("""
            SELECT principal_id, patient_id, appointment_id, hold_id, action, expected_version,
                   old_snapshot::text, new_snapshot::text, affected_task_ids::text,
                   reason, plan_digest, expires_at, state, purpose, waitlist_entry_id, waitlist_offer_id
            FROM appointment_change
            WHERE tenant_id = ? AND id = ?
            FOR UPDATE
            """, (rs, n) -> new Object[]{
                rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class), rs.getObject(4, UUID.class),
                rs.getString(5), rs.getLong(6),
                rs.getString(7), rs.getString(8), rs.getString(9),
                rs.getString(10), rs.getString(11),
                rs.getObject(12, OffsetDateTime.class).toInstant(), rs.getString(13),
                rs.getString(14), rs.getObject(15, UUID.class), rs.getObject(16, UUID.class)
            }, tenantId, changeId);
        if (changes.isEmpty()) throw new HoldException(ErrorCode.CONFLICT, "waitlist change plan not found");
        var ch = changes.getFirst();
        if (!"WAITLIST".equals(ch[13]) || !waitlistEntryId.equals(ch[14]) || !waitlistOfferId.equals(ch[15])) {
            throw new HoldException(ErrorCode.CONFLICT, "appointment_change waitlist binding mismatch");
        }
        if (!self.principalId().equals(ch[0]) || !self.patientId().equals(ch[1])
            || !appointmentId.equals(ch[2]) || !holdId.equals(ch[3]) || !OP_RESCHEDULE.equals(ch[4])) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "waitlist change plan ownership mismatch");
        }
        if (!"VERIFIED".equals(ch[12])) {
            throw new HoldException(ErrorCode.INVALID_STATE, "waitlist change plan already consumed/revoked");
        }
        if (!expectedPlanDigest.equals(ch[10])) {
            throw new HoldException(ErrorCode.CONFLICT, "waitlist change plan digest mismatch");
        }
        long expectedApptVer = (Long) ch[5];
        if (apptVer != expectedApptVer) {
            throw new HoldException(ErrorCode.STALE, "appointment version changed since CHANGE offer was issued");
        }
        String oldJson = toJson(fromJson((String) ch[6], PersistedSnapshot.class));
        String newJson = toJson(fromJson((String) ch[7], PersistedSnapshot.class));
        List<UUID> affectedTaskIds = parseUuidList((String) ch[8]);
        String reason = (String) ch[9];
        Instant changeExpiresAt = (Instant) ch[11];
        String recomputed = computeChangePlanDigest(tenantId, self.principalId(), self.patientId(),
            appointmentId, holdId, OP_RESCHEDULE, changeId, expectedApptVer,
            affectedTaskIds, reason, changeExpiresAt, oldJson, newJson);
        if (!recomputed.equals(ch[10])) {
            throw new HoldException(ErrorCode.CONFLICT, "waitlist change plan canonical digest verification failed");
        }

        // Lock booking_hold and all exam_task rows
        jdbc.queryForObject("SELECT id FROM booking_hold WHERE tenant_id = ? AND id = ? FOR UPDATE", UUID.class, tenantId, holdId);
        var allTasks = loadLockedTasks(jdbc, tenantId, appointmentId);

        // Remove ONLY this offer's WAITLIST_DELTA guard rows (still inside same root tx -> zero external window!)
        jdbc.update("""
            DELETE FROM booking_span_guard
            WHERE tenant_id = ? AND source_kind = 'WAITLIST_DELTA' AND offer_id = ?
            """, tenantId, waitlistOfferId);

        // Convert active delta stock/quota reservations (converted_at = now) & collect already-held positive deltas a_b
        var convertedDelta = new LinkedHashMap<BucketKey, Long>();
        jdbc.query("""
            UPDATE waitlist_delta_stock_reservation
            SET converted_at = ?
            WHERE tenant_id = ? AND offer_id = ? AND released_at IS NULL AND converted_at IS NULL
            RETURNING consumable_id, quantity
            """, (rs, n) -> {
                convertedDelta.merge(new BucketKey("STOCK", rs.getObject(1, UUID.class)), rs.getLong(2), Math::addExact);
                return null;
            }, nowOdt, tenantId, waitlistOfferId);
        jdbc.query("""
            UPDATE waitlist_delta_quota_reservation
            SET converted_at = ?
            WHERE tenant_id = ? AND offer_id = ? AND released_at IS NULL AND converted_at IS NULL
            RETURNING bucket_id, quantity
            """, (rs, n) -> {
                convertedDelta.merge(new BucketKey("QUOTA", rs.getObject(1, UUID.class)), rs.getLong(2), Math::addExact);
                return null;
            }, nowOdt, tenantId, waitlistOfferId);

        var cmd = new ChangeCommitCommand(changeId, expectedPlanDigest, expectedApptVer, UUID.randomUUID());
        var diffHolder = new ChangeDiffResult[1];
        ChangeCommitResult res = applyRescheduleInTx(jdbc, patientActor, self, tenantId, appointmentId, holdId,
            orderId, orderRev, apptVer, cmd, null, allTasks, affectedTaskIds, oldJson, newJson, now, nowOdt, hook,
            waitlistOfferId, waitlistChainId, convertedDelta, diffHolder);
        return new WaitlistChangeApplyResult(res, diffHolder[0]);
    }

    private ChangeCommitResult applyRescheduleInTx(
        JdbcTemplate jdbc, Actor patientActor, Self self, UUID tenantId, UUID appointmentId, UUID holdId,
        UUID orderId, long orderRev, long apptVer, ChangeCommitCommand cmd, String reqDigest,
        List<TaskStateRow> allTasks, List<UUID> affectedTaskIds, String oldJson, String newJson,
        Instant now, OffsetDateTime nowOdt, ChangeFaultHook hook,
        UUID waitlistOfferId, UUID waitlistChainId, Map<BucketKey, Long> convertedDeltaByBucket,
        ChangeDiffResult[] diffOut
    ) {
        PersistedSnapshot oldSnap = fromJson(oldJson, PersistedSnapshot.class);
        PersistedSnapshot newSnap = fromJson(newJson, PersistedSnapshot.class);

        var taskById = new LinkedHashMap<UUID, TaskStateRow>();
        for (var t : allTasks) taskById.put(t.taskId(), t);
        var oldSlotByTask = new LinkedHashMap<UUID, PersistedTaskSlot>();
        for (var s : oldSnap.tasks()) oldSlotByTask.put(s.taskId(), s);
        var newSlotByTask = new LinkedHashMap<UUID, PersistedTaskSlot>();
        for (var s : newSnap.tasks()) newSlotByTask.put(s.taskId(), s);

        // Verify target tasks still SCHEDULED, version unchanged, recovery NONE
        var targetTasks = new ArrayList<TaskStateRow>();
        var targetItemIds = new LinkedHashSet<UUID>();
        for (UUID tid : affectedTaskIds) {
            TaskStateRow t = taskById.get(tid);
            PersistedTaskSlot os = oldSlotByTask.get(tid);
            if (t == null || os == null || !newSlotByTask.containsKey(tid)) {
                throw new HoldException(ErrorCode.CONFLICT, "missing target task in reschedule snapshot: " + tid);
            }
            if (!"SCHEDULED".equals(t.status()) || !"NONE".equals(t.recoveryStatus())) {
                throw new HoldException(ErrorCode.INVALID_STATE, "target task is no longer reschedulable: " + tid);
            }
            if (t.version() != os.oldTaskVersion()) {
                throw new HoldException(ErrorCode.STALE, "target task version changed: " + tid);
            }
            targetTasks.add(t);
            targetItemIds.add(t.itemId());
        }

        // Re-validate order rules (all order items: target items from newSnap + fixed items from order rule binding),
        // RESCHEDULE_FROM on old starts, RESCHEDULE on new starts, and current resource safety!
        var ruleExpByItem = new LinkedHashMap<UUID, OrderRuleExpectation>();
        jdbc.query("""
            SELECT b.item_id, b.rule_ref, s.digest
            FROM exam_order_rule_binding b
            JOIN exam_rule_snapshot s ON (s.tenant_id, s.id) = (b.tenant_id, b.rule_ref)
            WHERE b.tenant_id = ? AND b.order_id = ? AND b.revision = ?
            """, rs -> {
            UUID iid = rs.getObject(1, UUID.class);
            ruleExpByItem.put(iid, new OrderRuleExpectation(iid, rs.getObject(2, UUID.class), rs.getString(3)));
        }, tenantId, orderId, orderRev);
        for (var s : newSnap.tasks()) {
            ruleExpByItem.put(s.itemId(), new OrderRuleExpectation(s.itemId(), s.ruleRef(), s.ruleDigest()));
        }
        var order = identity.checkOrderRulesInTx(patientActor, orderId, orderRev, new ArrayList<>(ruleExpByItem.values()));
        var orderItemById = new HashMap<UUID, OrderItem>();
        for (var oi : order.items()) orderItemById.put(oi.id(), oi);

        var resolvedByTask = new LinkedHashMap<UUID, ResolvedItemHoldConfig>();
        var newDeptByTask = new LinkedHashMap<UUID, UUID>();
        var newSpans = new LinkedHashMap<SubjectKey, List<TimeInterval>>();
        var newQty = new LinkedHashMap<BucketKey, Long>();
        var newStockByItem = new LinkedHashMap<UUID, Map<UUID, Long>>();
        var newQuotaByItem = new LinkedHashMap<UUID, Map<UUID, Long>>();

        for (var t : targetTasks) {
            PersistedTaskSlot ns = newSlotByTask.get(t.taskId());
            OrderItem oi = orderItemById.get(t.itemId());
            if (oi == null) throw new HoldException(ErrorCode.CONFLICT, "missing order item: " + t.itemId());

            Instant newStart = CanonicalHoldPlan.fromEpochMicros(ns.serviceStartMicros());
            var subs = ns.substitutions().stream()
                .map(s -> new ResourceSubstitution(s.combinationId(), CalendarResourceKind.valueOf(s.resourceKind()), s.sourceId(), s.targetId()))
                .toList();
            var units = ns.units().stream()
                .map(u -> new ResourceUnitChoice(CalendarResourceKind.valueOf(u.resourceKind()), u.resourceId(), u.unitId()))
                .toList();

            var resolved = identity.resolveOrderItemInTx(patientActor, oi, ns.combinationId(), subs,
                newStart, ns.resourceVersions(), units, ns.quotaExpectations());
            resolvedByTask.put(t.taskId(), resolved);

            // Re-validate RESCHEDULE_FROM on old start and RESCHEDULE on new start at locked DB clock `now`
            if (!t.serviceStart().isAfter(now)) {
                throw new HoldException(ErrorCode.CONFLICT, "old service start already passed");
            }
            IdentityService.validateBookingActionInTx(resolved.configuration().rules(), BookingAction.RESCHEDULE_FROM, t.serviceStart(), now);
            IdentityService.validateBookingActionInTx(resolved.configuration().rules(), BookingAction.RESCHEDULE, newStart, now);

            // Derive execution department from new selected exam_room
            var roomIds = resolved.selection().resources().stream()
                .filter(r -> r.resourceKind() == CalendarResourceKind.ROOM)
                .map(AllocationResource::resourceId).distinct().toList();
            if (roomIds.isEmpty()) throw new HoldException(ErrorCode.CONFLICT, "no room in rescheduled item");
            UUID execDeptId = jdbc.queryForObject("SELECT department_id FROM exam_room WHERE tenant_id=? AND id=?",
                UUID.class, tenantId, roomIds.getFirst());
            newDeptByTask.put(t.taskId(), execDeptId);

            // Collect new spans & quantities
            var sel = resolved.selection();
            newSpans.computeIfAbsent(new SubjectKey("PATIENT", self.patientId()), k -> new ArrayList<>())
                .add(new TimeInterval(sel.patientOccupation().start(), sel.patientOccupation().end()));
            var unitByParent = new HashMap<String, UUID>();
            for (var u : units) unitByParent.put(u.resourceKind().name() + ":" + u.resourceId(), u.unitId());
            for (var r : sel.resources()) {
                UUID uid = unitByParent.get(r.resourceKind().name() + ":" + r.resourceId());
                newSpans.computeIfAbsent(new SubjectKey("UNIT", uid), k -> new ArrayList<>())
                    .add(new TimeInterval(r.start(), r.end()));
            }

            var itemStock = new LinkedHashMap<UUID, Long>();
            for (var cn : resolved.configuration().consumables()) {
                itemStock.put(cn.consumableId(), (long) cn.quantity());
                newQty.merge(new BucketKey("STOCK", cn.consumableId()), (long) cn.quantity(), Math::addExact);
            }
            newStockByItem.put(t.itemId(), itemStock);

            var itemQuota = new LinkedHashMap<UUID, Long>();
            for (var qd : resolved.configuration().quotaDefinitions()) {
                long qNeed = qd.resourceKind() == QuotaResourceKind.CONSUMABLE
                    ? itemStock.getOrDefault(qd.resourceId(), 0L) : 1L;
                itemQuota.put(qd.id(), qNeed);
                newQty.merge(new BucketKey("QUOTA", qd.id()), qNeed, Math::addExact);
            }
            newQuotaByItem.put(t.itemId(), itemQuota);
        }

        // Collect current old spans & quantities, compute exact diff & verify bucket conservation
        var oldSpans = collectCurrentSpansInTx(jdbc, tenantId, holdId, targetItemIds, self.patientId());
        var oldQty = collectCurrentTargetQuantitiesInTx(jdbc, tenantId, holdId, targetItemIds);

        var allStockIds = new TreeSet<UUID>(Comparator.comparing(UUID::toString));
        var allQuotaIds = new TreeSet<UUID>(Comparator.comparing(UUID::toString));
        for (var bk : oldQty.keySet()) {
            if ("STOCK".equals(bk.kind())) allStockIds.add(bk.bucketId()); else allQuotaIds.add(bk.bucketId());
        }
        for (var bk : newQty.keySet()) {
            if ("STOCK".equals(bk.kind())) allStockIds.add(bk.bucketId()); else allQuotaIds.add(bk.bucketId());
        }

        // Lock union of stock_balance, quota_balance, occupancy_day_version in canonical order
        var bucketStates = new LinkedHashMap<BucketKey, BucketState>();
        for (UUID cid : allStockIds) {
            var row = jdbc.queryForMap("""
                SELECT c.initial_quantity, b.reserved, b.consumed
                FROM consumable_resource c JOIN stock_balance b ON (b.tenant_id, b.consumable_id) = (c.tenant_id, c.id)
                WHERE c.tenant_id = ? AND c.id = ? FOR UPDATE OF b
                """, tenantId, cid);
            bucketStates.put(new BucketKey("STOCK", cid), new BucketState(
                ((Number) row.get("initial_quantity")).longValue(),
                ((Number) row.get("reserved")).longValue(),
                ((Number) row.get("consumed")).longValue()));
        }
        for (UUID bid : allQuotaIds) {
            var row = jdbc.queryForMap("""
                SELECT d.general_capacity, b.general_held, b.general_used
                FROM resource_quota_bucket d JOIN quota_balance b ON (b.tenant_id, b.bucket_id) = (d.tenant_id, d.id)
                WHERE d.tenant_id = ? AND d.id = ? FOR UPDATE OF b
                """, tenantId, bid);
            bucketStates.put(new BucketKey("QUOTA", bid), new BucketState(
                ((Number) row.get("general_capacity")).longValue(),
                ((Number) row.get("general_held")).longValue(),
                ((Number) row.get("general_used")).longValue()));
        }

        ChangeDiffResult diff = AppointmentChangeDiff.compute(oldSpans, newSpans, bucketStates, oldQty, newQty);
        if (!diff.allBucketsFeasible()) {
            throw new HoldException(ErrorCode.INSUFFICIENT_STOCK, "stock or quota net delta infeasible");
        }

        // Verify full-order DAG across F ∪ M'
        var deps = loadOrderDependenciesInTx(jdbc, tenantId, orderId, orderRev);
        if (!verifyFullOrderDag(deps, allTasks, newSnap.tasks())) {
            throw new HoldException(ErrorCode.CONFLICT, "rescheduled order violates DAG prerequisite");
        }

        // Check actual_usage conflicts on new spans (unit & patient actual_usage are NEVER excluded!)
        for (var e : newSpans.entrySet()) {
            SubjectKey sk = e.getKey();
            for (TimeInterval iv : e.getValue()) {
                var sOdt = OffsetDateTime.ofInstant(iv.start(), ZoneOffset.UTC);
                var eOdt = OffsetDateTime.ofInstant(iv.end(), ZoneOffset.UTC);
                if ("PATIENT".equals(sk.kind())) {
                    Integer actP = jdbc.queryForObject("""
                        SELECT count(*) FROM exam_task
                        WHERE tenant_id = ? AND patient_id = ? AND patient_actual_span IS NOT NULL
                          AND patient_actual_span && tstzrange(?, ?, '[)')
                        """, Integer.class, tenantId, self.patientId(), sOdt, eOdt);
                    if (actP != null && actP > 0) throw new HoldException(ErrorCode.USAGE_BUSY, "patient blocked by actual usage");
                } else {
                    Integer actU = jdbc.queryForObject("""
                        SELECT count(*) FROM actual_usage
                        WHERE tenant_id = ? AND unit_id = ? AND usage_span && tstzrange(?, ?, '[)')
                        """, Integer.class, tenantId, sk.subjectId(), sOdt, eOdt);
                    if (actU != null && actU > 0) throw new HoldException(ErrorCode.USAGE_BUSY, "unit blocked by actual_usage");
                }
            }
        }

        var dayKeys = collectOccupancyDays(oldSpans, newSpans);
        for (var dk : dayKeys) {
            jdbc.queryForList("SELECT version FROM occupancy_day_version WHERE tenant_id=? AND subject_kind=? AND subject_id=? AND utc_day=? FOR UPDATE",
                tenantId, dk.subjectKind(), dk.subjectId(), dk.utcDay());
        }

        // 1) Apply net quantity deltas conditionally:
        //    Ordinary reschedule: delta = n - o
        //    Waitlist CHANGE accept (§6.2): B already holds +a_b, so net balance adjustment is (n - o) - a_b = -l_b!
        for (var e : diff.byBucket().entrySet()) {
            BucketKey bk = e.getKey();
            BucketDelta bd = e.getValue();
            long alreadyHeld = convertedDeltaByBucket == null ? 0L : convertedDeltaByBucket.getOrDefault(bk, 0L);
            long netAdj = Math.subtractExact(bd.delta(), alreadyHeld);
            if (netAdj == 0L) continue;
            if ("STOCK".equals(bk.kind())) {
                int upd = jdbc.update("""
                    UPDATE stock_balance SET reserved = reserved + ?, version = version + 1
                    WHERE tenant_id = ? AND consumable_id = ?
                      AND reserved + ? >= 0
                      AND reserved + consumed + ? <= (SELECT initial_quantity FROM consumable_resource WHERE tenant_id = ? AND id = ?)
                    """, netAdj, tenantId, bk.bucketId(), netAdj, netAdj, tenantId, bk.bucketId());
                if (upd != 1) throw new HoldException(ErrorCode.INSUFFICIENT_STOCK, "conditional stock delta failed for " + bk.bucketId());
            } else {
                int upd = jdbc.update("""
                    UPDATE quota_balance SET general_held = general_held + ?, version = version + 1
                    WHERE tenant_id = ? AND bucket_id = ?
                      AND general_held + ? >= 0
                      AND general_held + general_used + ? <= (SELECT general_capacity FROM resource_quota_bucket WHERE tenant_id = ? AND id = ?)
                    """, netAdj, tenantId, bk.bucketId(), netAdj, netAdj, tenantId, bk.bucketId());
                if (upd != 1) throw new HoldException(ErrorCode.INSUFFICIENT_QUOTA, "conditional quota delta failed for " + bk.bucketId());
            }
        }
        if (diffOut != null && diffOut.length > 0) diffOut[0] = diff;
        hook.onStage(ChangeFaultPoint.AFTER_BALANCE_DELTA);

        // 2) GiST self-overlap safe swap: FIRST exit ALL old target rows from active exclusion set
        for (var t : targetTasks) {
            jdbc.update("UPDATE resource_allocation SET active = false WHERE tenant_id=? AND hold_id=? AND item_id=? AND active",
                tenantId, holdId, t.itemId());
            jdbc.update("UPDATE hold_item SET active = false WHERE tenant_id=? AND hold_id=? AND item_id=? AND active",
                tenantId, holdId, t.itemId());
        }
        hook.onStage(ChangeFaultPoint.AFTER_EXIT_OLD_ACTIVE);

        // 3) Install ALL new target hold_item & resource_allocation rows in the SAME root tx
        var actuallyChangedTaskIds = new ArrayList<UUID>();
        for (var t : targetTasks) {
            PersistedTaskSlot os = oldSlotByTask.get(t.taskId());
            PersistedTaskSlot ns = newSlotByTask.get(t.taskId());
            var sel = resolvedByTask.get(t.taskId()).selection();

            jdbc.update("""
                UPDATE hold_item
                SET service_start = ?, service_end = ?, patient_span = tstzrange(?, ?, '[)'), active = true
                WHERE tenant_id = ? AND hold_id = ? AND item_id = ?
                """,
                OffsetDateTime.ofInstant(sel.serviceStart(), ZoneOffset.UTC),
                OffsetDateTime.ofInstant(sel.serviceEnd(), ZoneOffset.UTC),
                OffsetDateTime.ofInstant(sel.patientOccupation().start(), ZoneOffset.UTC),
                OffsetDateTime.ofInstant(sel.patientOccupation().end(), ZoneOffset.UTC),
                tenantId, holdId, t.itemId());

            // Delete old unreferenced target resource_allocation rows (target tasks are strictly SCHEDULED -> zero actual_usage)
            jdbc.update("DELETE FROM resource_allocation WHERE tenant_id=? AND hold_id=? AND item_id=?",
                tenantId, holdId, t.itemId());

            var unitByParent = new HashMap<String, UUID>();
            for (var u : ns.units()) unitByParent.put(u.resourceKind() + ":" + u.resourceId(), u.unitId());
            for (var r : sel.resources()) {
                UUID uid = unitByParent.get(r.resourceKind().name() + ":" + r.resourceId());
                jdbc.update("""
                    INSERT INTO resource_allocation(tenant_id, hold_id, item_id, resource_kind, parent_id, unit_id, span, active)
                    VALUES (?, ?, ?, ?, ?, ?, tstzrange(?, ?, '[)'), true)
                    """,
                    tenantId, holdId, t.itemId(), r.resourceKind().name(), r.resourceId(), uid,
                    OffsetDateTime.ofInstant(r.start(), ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(r.end(), ZoneOffset.UTC));
            }

            // Delta-update stock_reservation & quota_reservation for this item (never touch consumed_at!)
            syncItemReservations(jdbc, "stock_reservation", "consumable_id", tenantId, holdId, t.itemId(),
                newStockByItem.getOrDefault(t.itemId(), Map.of()), nowOdt);
            syncItemReservations(jdbc, "quota_reservation", "bucket_id", tenantId, holdId, t.itemId(),
                newQuotaByItem.getOrDefault(t.itemId(), Map.of()), nowOdt);

            if (!isSingleSlotIdentical(os, ns)) {
                actuallyChangedTaskIds.add(t.taskId());
                jdbc.update("UPDATE exam_task SET department_id = ?, version = version + 1 WHERE tenant_id=? AND id=? AND version=?",
                    newDeptByTask.get(t.taskId()), tenantId, t.taskId(), t.version());
            }
        }
        hook.onStage(ChangeFaultPoint.AFTER_NEW_ALLOCATIONS);

        // 4) Advance appointment version & consume appointment_change
        long newApptVer = apptVer + 1;
        jdbc.update("UPDATE appointment SET version = ? WHERE tenant_id=? AND id=? AND version=?",
            newApptVer, tenantId, appointmentId, apptVer);
        hook.onStage(ChangeFaultPoint.AFTER_APPOINTMENT_UPDATE);

        int chUpd = jdbc.update("""
            UPDATE appointment_change SET state='APPLIED', applied_at=?, result_version=?
            WHERE tenant_id=? AND id=? AND state='VERIFIED'
            """, nowOdt, newApptVer, tenantId, cmd.planId());
        if (chUpd != 1) throw new HoldException(ErrorCode.INVALID_STATE, "change plan already consumed");
        hook.onStage(ChangeFaultPoint.AFTER_CHANGE_APPLIED);

        bumpOccupancyDaysAndEmitUnitEvents(jdbc, tenantId, appointmentId, newApptVer, dayKeys, now);

        int completedCount = (int) allTasks.stream().filter(t -> "COMPLETED".equals(t.status())).count();
        int cancelledCount = (int) allTasks.stream().filter(t -> "CANCELLED".equals(t.status())).count();
        ReleaseSummaryView relView = toReleaseSummary(diff);

        var result = new ChangeCommitResult(
            cmd.planId(), appointmentId, OP_RESCHEDULE, newApptVer,
            jdbc.queryForObject("SELECT status FROM appointment WHERE tenant_id=? AND id=?", String.class, tenantId, appointmentId),
            completedCount, cancelledCount, List.copyOf(actuallyChangedTaskIds), now, relView, false);

        if (waitlistOfferId == null) {
            insertChangeReceipt(jdbc, tenantId, self.principalId(), OP_RESCHEDULE, cmd.idempotencyKey(), reqDigest, holdId, nowOdt, result);
        }
        hook.onStage(ChangeFaultPoint.AFTER_RECEIPT);

        outbox.append(tenantId.toString(),
            HoldEventEnvelope.appointmentRescheduledEventId(tenantId, appointmentId, newApptVer),
            HoldEventEnvelope.appointmentRescheduled(tenantId, appointmentId, cmd.planId(), newApptVer, actuallyChangedTaskIds, now));
        emitResourcesReleasedIfNonEmpty(jdbc, tenantId, appointmentId, cmd.planId(), newApptVer, diff, now, waitlistChainId, waitlistOfferId);
        hook.onStage(ChangeFaultPoint.AFTER_OUTBOX);
        com.medslot.infrastructure.observation.Observation.committed(com.medslot.infrastructure.observation.Observation.Operation.BOOKING,com.medslot.infrastructure.observation.Observation.Outcome.COMMITTED);

        return result;
    }

    /** Lists APPLIED change history for an appointment ordered by (result_version DESC, id DESC), max 50. */
    public List<AppliedChangeSummary> listAppliedChanges(UUID tenantId, UUID appointmentId, int limit) {
        int bounded = Math.min(Math.max(1, limit), 50);
        return readJdbc.query("""
            SELECT id, action, expected_version, result_version, reason, affected_task_ids::text, applied_at
            FROM appointment_change
            WHERE tenant_id = ? AND appointment_id = ? AND state = 'APPLIED'
            ORDER BY result_version DESC, id DESC
            LIMIT ?
            """, (rs, n) -> new AppliedChangeSummary(
                rs.getObject(1, UUID.class),
                rs.getString(2),
                rs.getLong(3),
                rs.getLong(4),
                rs.getString(5),
                parseUuidList(rs.getString(6)),
                rs.getObject(7, OffsetDateTime.class).toInstant()),
            tenantId, appointmentId, bounded);
    }

    /** Authorized read-only receipt lookup for CANCEL or RESCHEDULE. */
    public Optional<ChangeCommitResult> getChangeReceipt(Actor patientActor, UUID tenantId, String opType, UUID idempotencyKey) {
        if (patientActor == null || tenantId == null || idempotencyKey == null
            || (!OP_CANCEL.equals(opType) && !OP_RESCHEDULE.equals(opType))) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "invalid change receipt lookup parameter");
        }
        Self self = requirePatientSelf(patientActor, tenantId);
        var rows = readJdbc.query("""
            SELECT r.result_payload::text
            FROM operation_receipt r
            JOIN booking_hold h ON (h.tenant_id, h.id) = (r.tenant_id, r.hold_id)
            WHERE r.tenant_id = ? AND r.principal_id = ? AND r.operation_type = ? AND r.idempotency_key = ?
              AND h.patient_id = ?
            """, (rs, n) -> rs.getString(1), tenantId, self.principalId(), opType, idempotencyKey, self.patientId());
        if (rows.isEmpty()) return Optional.empty();
        ChangeCommitResult parsed = fromJson(rows.getFirst(), ChangeCommitResult.class);
        return Optional.of(new ChangeCommitResult(
            parsed.changeId(), parsed.appointmentId(), parsed.action(), parsed.appointmentVersion(),
            parsed.appointmentStatus(), parsed.completedCount(), parsed.cancelledCount(),
            parsed.changedTaskIds(), parsed.appliedAt(), parsed.releaseSummary(), true));
    }

    // --- Internal Helpers ---

    private record TaskStateRow(
        UUID taskId, UUID itemId, UUID departmentId, String status, long version,
        String recoveryStatus, Instant serviceStart, Instant serviceEnd,
        Instant patientStart, Instant patientEnd, Instant endedAt
    ) {}
    private record ApptContext(UUID appointmentId, UUID holdId, UUID patientId, UUID orderId, long orderRevision,
                               String status, long version, List<TaskStateRow> tasks) {}
    private record OrderDep(UUID itemId, UUID preItemId, long minGapSeconds) {}
    public record PendingChangeRow(UUID planId, int rank, List<UUID> affectedTaskIds, String oldJson, String newJson,
                                   String constraintsJson, String digest, Instant createdAt, Instant expiresAt) {}

    public record PreparedChangeBatch(
        GenerateChangePlansResult result, UUID appointmentId, UUID holdId, long expectedVersion,
        UUID groupId, String action, String reason, List<PendingChangeRow> rows
    ) {}

    private static PreparedChangeBatch emptyChangeBatch(ApptContext appt, String action, String status, String solverPath) {
        return new PreparedChangeBatch(emptyChangeResult(appt, action, status, solverPath),
            appt.appointmentId(), appt.holdId(), appt.version(), null, action, "", List.of());
    }

    private Self requirePatientSelf(Actor actor, UUID tenantId) {
        if (!actor.tenantId().equals(tenantId)) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "cross-tenant patient access");
        }
        Self self;
        try {
            self = identity.currentIdentity(actor);
        } catch (IdentityService.Denied d) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "patient authorization failed", d);
        }
        if (!self.tenantId().equals(tenantId) || self.patientId() == null || !self.roles().contains("PATIENT")) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "PATIENT identity required");
        }
        return self;
    }

    private ApptContext loadAppointmentContext(UUID tenantId, UUID appointmentId, UUID patientId) {
        var rows = readJdbc.query("""
            SELECT hold_id, order_id, order_revision, status, version
            FROM appointment WHERE tenant_id = ? AND id = ? AND patient_id = ?
            """, (rs, n) -> new Object[]{
                rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getLong(3), rs.getString(4), rs.getLong(5)
            }, tenantId, appointmentId, patientId);
        if (rows.isEmpty()) return null;
        var a = rows.getFirst();
        var tasks = readJdbc.query("""
            SELECT t.id, t.item_id, t.department_id, t.status, t.version, t.recovery_status,
                   hi.service_start, hi.service_end, lower(hi.patient_span), upper(hi.patient_span), t.ended_at
            FROM exam_task t
            JOIN hold_item hi ON (hi.tenant_id, hi.hold_id, hi.item_id) = (t.tenant_id, t.hold_id, t.item_id)
            WHERE t.tenant_id = ? AND t.appointment_id = ?
            ORDER BY t.item_id
            """, (rs, n) -> new TaskStateRow(
                rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                rs.getString(4), rs.getLong(5), rs.getString(6),
                rs.getObject(7, OffsetDateTime.class).toInstant(), rs.getObject(8, OffsetDateTime.class).toInstant(),
                rs.getObject(9, OffsetDateTime.class).toInstant(), rs.getObject(10, OffsetDateTime.class).toInstant(),
                rs.getObject(11, OffsetDateTime.class) == null ? null : rs.getObject(11, OffsetDateTime.class).toInstant()),
            tenantId, appointmentId);
        return new ApptContext(appointmentId, (UUID) a[0], patientId, (UUID) a[1], (Long) a[2], (String) a[3], (Long) a[4], tasks);
    }

    private static List<TaskStateRow> loadLockedTasks(JdbcTemplate jdbc, UUID tenantId, UUID appointmentId) {
        return jdbc.query("""
            SELECT t.id, t.item_id, t.department_id, t.status, t.version, t.recovery_status,
                   hi.service_start, hi.service_end, lower(hi.patient_span), upper(hi.patient_span), t.ended_at
            FROM exam_task t
            JOIN hold_item hi ON (hi.tenant_id, hi.hold_id, hi.item_id) = (t.tenant_id, t.hold_id, t.item_id)
            WHERE t.tenant_id = ? AND t.appointment_id = ?
            ORDER BY t.item_id
            FOR UPDATE OF t, hi
            """, (rs, n) -> new TaskStateRow(
                rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                rs.getString(4), rs.getLong(5), rs.getString(6),
                rs.getObject(7, OffsetDateTime.class).toInstant(), rs.getObject(8, OffsetDateTime.class).toInstant(),
                rs.getObject(9, OffsetDateTime.class).toInstant(), rs.getObject(10, OffsetDateTime.class).toInstant(),
                rs.getObject(11, OffsetDateTime.class) == null ? null : rs.getObject(11, OffsetDateTime.class).toInstant()),
            tenantId, appointmentId);
    }

    private Object loadOrderForCancelPolicy(Actor actor, UUID orderId, long orderRev) {
        return readJdbc.queryForObject(
            "SELECT count(*) FROM exam_order_revision WHERE tenant_id = ? AND order_id = ? AND revision = ?",
            Integer.class, actor.tenantId(), orderId, orderRev);
    }

    private BookingRules loadItemBookingRules(UUID tenantId, UUID orderId, long orderRev, UUID itemId) {
        return loadItemBookingRulesInTx(readJdbc, tenantId, orderId, orderRev, itemId);
    }

    private static BookingRules loadItemBookingRulesInTx(JdbcTemplate jdbc, UUID tenantId, UUID orderId, long orderRev, UUID itemId) {
        var rows = jdbc.query("""
            SELECT s.payload->'booking_policy'
            FROM exam_order_rule_binding b
            JOIN exam_rule_snapshot s ON (s.tenant_id, s.id) = (b.tenant_id, b.rule_ref)
            WHERE b.tenant_id = ? AND b.order_id = ? AND b.revision = ? AND b.item_id = ?
            """, (rs, n) -> rs.getString(1), tenantId, orderId, orderRev, itemId);
        if (rows.isEmpty() || rows.getFirst() == null || "null".equals(rows.getFirst())) return null;
        try {
            var n = MAPPER.readTree(rows.getFirst());
            if (!n.isObject() || !n.has("zone_id")) return null;
            return new BookingRules(
                n.path("zone_id").asText("UTC"),
                LocalDate.parse(n.path("booking_start_date").asText()),
                LocalDate.parse(n.path("booking_end_date").asText()),
                n.path("min_advance_seconds").asInt(0),
                n.path("max_advance_seconds").asInt(86400 * 3650),
                n.path("allow_cancel").asBoolean(true),
                n.path("cancel_notice_seconds").asInt(0),
                n.path("allow_reschedule").asBoolean(true),
                n.path("reschedule_notice_seconds").asInt(0),
                n.path("allow_checkin_before_start").asBoolean(false),
                n.path("allow_waitlist").asBoolean(false),
                n.path("hold_ttl_seconds").asInt(600),
                n.path("waitlist_offer_ttl_seconds").asInt(0),
                WaitlistOrder.valueOf(n.path("waitlist_order").asText("REGISTRATION_ORDER")));
        } catch (Exception e) {
            throw new IllegalStateException("failed to parse frozen booking_policy", e);
        }
    }

    private List<OrderDep> loadOrderDependencies(UUID tenantId, UUID orderId, long orderRev) {
        return loadOrderDependenciesInTx(readJdbc, tenantId, orderId, orderRev);
    }

    private static List<OrderDep> loadOrderDependenciesInTx(JdbcTemplate jdbc, UUID tenantId, UUID orderId, long orderRev) {
        return jdbc.query("""
            SELECT d.item_id, d.prerequisite_item_id, COALESCE(
                (SELECT (e->>'min_gap_seconds')::bigint
                 FROM exam_order_rule_binding b
                 JOIN exam_rule_snapshot s ON (s.tenant_id, s.id) = (b.tenant_id, b.rule_ref)
                 CROSS JOIN LATERAL jsonb_array_elements(COALESCE(s.payload->'dependencies', '[]'::jsonb)) e
                 JOIN exam_order_rule_binding pb ON pb.tenant_id = d.tenant_id AND pb.order_id = d.order_id
                   AND pb.revision = d.revision AND pb.item_id = d.prerequisite_item_id
                 WHERE b.tenant_id = d.tenant_id AND b.order_id = d.order_id AND b.revision = d.revision AND b.item_id = d.item_id
                   AND (e->>'prerequisite_exam_item_id')::uuid = pb.exam_item_id
                 LIMIT 1), 0) AS min_gap
            FROM exam_order_dependency d
            WHERE d.tenant_id = ? AND d.order_id = ? AND d.revision = ?
            """, (rs, n) -> new OrderDep(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getLong(3)),
            tenantId, orderId, orderRev);
    }

    private Map<SubjectKey, List<TimeInterval>> collectCurrentSpans(UUID tenantId, UUID holdId, Set<UUID> itemIds, UUID patientId) {
        return collectCurrentSpansInTx(readJdbc, tenantId, holdId, itemIds, patientId);
    }

    private static Map<SubjectKey, List<TimeInterval>> collectCurrentSpansInTx(
        JdbcTemplate jdbc, UUID tenantId, UUID holdId, Set<UUID> itemIds, UUID patientId
    ) {
        var out = new LinkedHashMap<SubjectKey, List<TimeInterval>>();
        jdbc.query("""
            SELECT item_id, lower(patient_span), upper(patient_span)
            FROM hold_item WHERE tenant_id = ? AND hold_id = ? AND active
            """, (rs, n) -> {
                if (itemIds.contains(rs.getObject(1, UUID.class))) {
                    out.computeIfAbsent(new SubjectKey("PATIENT", patientId), k -> new ArrayList<>())
                        .add(new TimeInterval(rs.getObject(2, OffsetDateTime.class).toInstant(),
                            rs.getObject(3, OffsetDateTime.class).toInstant()));
                }
                return null;
            }, tenantId, holdId);
        jdbc.query("""
            SELECT item_id, unit_id, lower(span), upper(span)
            FROM resource_allocation WHERE tenant_id = ? AND hold_id = ? AND active
            """, (rs, n) -> {
                if (itemIds.contains(rs.getObject(1, UUID.class))) {
                    out.computeIfAbsent(new SubjectKey("UNIT", rs.getObject(2, UUID.class)), k -> new ArrayList<>())
                        .add(new TimeInterval(rs.getObject(3, OffsetDateTime.class).toInstant(),
                            rs.getObject(4, OffsetDateTime.class).toInstant()));
                }
                return null;
            }, tenantId, holdId);
        return out;
    }

    private Map<BucketKey, Long> collectCurrentTargetQuantities(UUID tenantId, UUID holdId, Set<UUID> itemIds) {
        return collectCurrentTargetQuantitiesInTx(readJdbc, tenantId, holdId, itemIds);
    }

    private static Map<BucketKey, Long> collectCurrentTargetQuantitiesInTx(
        JdbcTemplate jdbc, UUID tenantId, UUID holdId, Set<UUID> itemIds
    ) {
        var out = new LinkedHashMap<BucketKey, Long>();
        jdbc.query("""
            SELECT item_id, consumable_id, quantity FROM stock_reservation
            WHERE tenant_id = ? AND hold_id = ? AND released_at IS NULL AND consumed_at IS NULL
            """, (rs, n) -> {
                if (itemIds.contains(rs.getObject(1, UUID.class))) {
                    out.merge(new BucketKey("STOCK", rs.getObject(2, UUID.class)), rs.getLong(3), Math::addExact);
                }
                return null;
            }, tenantId, holdId);
        jdbc.query("""
            SELECT item_id, bucket_id, quantity FROM quota_reservation
            WHERE tenant_id = ? AND hold_id = ? AND released_at IS NULL AND consumed_at IS NULL
            """, (rs, n) -> {
                if (itemIds.contains(rs.getObject(1, UUID.class))) {
                    out.merge(new BucketKey("QUOTA", rs.getObject(2, UUID.class)), rs.getLong(3), Math::addExact);
                }
                return null;
            }, tenantId, holdId);
        return out;
    }

    private Map<BucketKey, BucketState> loadBucketStates(UUID tenantId, Set<BucketKey> keys) {
        var out = new LinkedHashMap<BucketKey, BucketState>();
        for (var bk : keys) {
            if ("STOCK".equals(bk.kind())) {
                var rows = readJdbc.queryForList("""
                    SELECT c.initial_quantity, b.reserved, b.consumed
                    FROM consumable_resource c JOIN stock_balance b ON (b.tenant_id, b.consumable_id) = (c.tenant_id, c.id)
                    WHERE c.tenant_id = ? AND c.id = ?
                    """, tenantId, bk.bucketId());
                if (!rows.isEmpty()) {
                    var r = rows.getFirst();
                    out.put(bk, new BucketState(((Number) r.get("initial_quantity")).longValue(),
                        ((Number) r.get("reserved")).longValue(), ((Number) r.get("consumed")).longValue()));
                }
            } else {
                var rows = readJdbc.queryForList("""
                    SELECT d.general_capacity, b.general_held, b.general_used
                    FROM resource_quota_bucket d JOIN quota_balance b ON (b.tenant_id, b.bucket_id) = (d.tenant_id, d.id)
                    WHERE d.tenant_id = ? AND d.id = ?
                    """, tenantId, bk.bucketId());
                if (!rows.isEmpty()) {
                    var r = rows.getFirst();
                    out.put(bk, new BucketState(((Number) r.get("general_capacity")).longValue(),
                        ((Number) r.get("general_held")).longValue(), ((Number) r.get("general_used")).longValue()));
                }
            }
        }
        return out;
    }

    private List<PersistedTaskSlot> buildPersistedOldSlots(UUID tenantId, ApptContext appt, List<TaskStateRow> targetTasks) {
        var slots = new ArrayList<PersistedTaskSlot>(targetTasks.size());
        for (var t : targetTasks) {
            var units = readJdbc.query("""
                SELECT resource_kind, parent_id, unit_id, lower(span), upper(span)
                FROM resource_allocation WHERE tenant_id = ? AND hold_id = ? AND item_id = ? AND active
                ORDER BY resource_kind, parent_id, unit_id
                """, (rs, n) -> new PersistedUnit(
                    rs.getString(1), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                    CanonicalHoldPlan.toEpochMicros(rs.getObject(4, OffsetDateTime.class).toInstant()),
                    CanonicalHoldPlan.toEpochMicros(rs.getObject(5, OffsetDateTime.class).toInstant())),
                tenantId, appt.holdId(), t.itemId());
            slots.add(new PersistedTaskSlot(
                t.taskId(), t.itemId(), null, null, null, t.version(),
                CanonicalHoldPlan.toEpochMicros(t.serviceStart()), CanonicalHoldPlan.toEpochMicros(t.serviceEnd()),
                CanonicalHoldPlan.toEpochMicros(t.patientStart()), CanonicalHoldPlan.toEpochMicros(t.patientEnd()),
                units, List.of(), List.of(), List.of()));
        }
        return slots;
    }

    private void persistChangePlans(Actor patientActor, UUID tenantId, ApptContext appt, UUID groupId,
                                    String action, String reason, List<PendingChangeRow> rows,
                                    String purpose, UUID agentRunId) {
        identity.withPatientHoldTransaction(patientActor, tenantId, ctx -> {
            var txJdbc = ctx.jdbc();
            var self = ctx.identity();
            // Re-verify appointment version under root lock
            var cur = txJdbc.queryForList("SELECT version, status FROM appointment WHERE tenant_id=? AND id=? AND patient_id=? FOR SHARE",
                tenantId, appt.appointmentId(), self.patientId());
            if (cur.isEmpty()) throw new IdentityService.NotFound();
            if (((Number) cur.getFirst().get("version")).longValue() != appt.version()) {
                throw new HoldException(ErrorCode.STALE, "appointment version changed during preview");
            }
            for (var r : rows) {
                txJdbc.update("""
                    INSERT INTO appointment_change(
                        tenant_id, id, principal_id, patient_id, appointment_id, hold_id,
                        action, group_id, rank, expected_version, format_version,
                        old_snapshot, new_snapshot, constraints, affected_task_ids, reason,
                        plan_digest, created_at, expires_at, state, applied_at, result_version,
                        purpose, agent_run_id)
                    VALUES (?,?,?,?,?,?,?,?,?,?,1,?::jsonb,?::jsonb,?::jsonb,?::jsonb,?,?,?,?, 'VERIFIED', NULL, NULL, ?, ?)
                    """,
                    tenantId, r.planId(), self.principalId(), self.patientId(), appt.appointmentId(), appt.holdId(),
                    action, groupId, r.rank(), appt.version(),
                    r.oldJson(), r.newJson(), r.constraintsJson(), toJson(r.affectedTaskIds()), reason,
                    r.digest(), OffsetDateTime.ofInstant(r.createdAt(), ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(r.expiresAt(), ZoneOffset.UTC),
                    purpose, agentRunId);
            }
            return null;
        });
    }

    private static void syncItemReservations(
        JdbcTemplate jdbc, String table, String bucketCol, UUID tenantId, UUID holdId, UUID itemId,
        Map<UUID, Long> newQtyByBucket, OffsetDateTime nowOdt
    ) {
        var existing = new HashMap<UUID, Long>();
        jdbc.query("SELECT " + bucketCol + ", quantity FROM " + table
                + " WHERE tenant_id=? AND hold_id=? AND item_id=? AND released_at IS NULL AND consumed_at IS NULL",
            (rs, n) -> { existing.put(rs.getObject(1, UUID.class), rs.getLong(2)); return null; },
            tenantId, holdId, itemId);

        for (UUID oldBucket : existing.keySet()) {
            if (!newQtyByBucket.containsKey(oldBucket)) {
                jdbc.update("UPDATE " + table + " SET released_at=? WHERE tenant_id=? AND hold_id=? AND item_id=? AND " + bucketCol + "=? AND released_at IS NULL AND consumed_at IS NULL",
                    nowOdt, tenantId, holdId, itemId, oldBucket);
            }
        }
        for (var e : newQtyByBucket.entrySet()) {
            UUID bucket = e.getKey();
            long qty = e.getValue();
            if (qty <= 0) continue;
            // Re-activate released-only row or insert new row (NEVER touches consumed_at IS NOT NULL!)
            int updated = jdbc.update("UPDATE " + table + " SET quantity=?, released_at=NULL WHERE tenant_id=? AND hold_id=? AND item_id=? AND " + bucketCol + "=? AND consumed_at IS NULL",
                qty, tenantId, holdId, itemId, bucket);
            if (updated == 0) {
                jdbc.update("INSERT INTO " + table + "(tenant_id, hold_id, item_id, " + bucketCol + ", quantity, released_at, consumed_at) VALUES (?,?,?,?,?,NULL,NULL)",
                    tenantId, holdId, itemId, bucket, qty);
            }
        }
    }

    private static Set<OccupancyDayKey> collectOccupancyDays(
        Map<SubjectKey, List<TimeInterval>> oldSpans, Map<SubjectKey, List<TimeInterval>> newSpans
    ) {
        var keys = new TreeSet<>(OccupancyDayKey.ORDER);
        for (var map : List.of(oldSpans, newSpans)) {
            for (var e : map.entrySet()) {
                for (var iv : e.getValue()) {
                    for (var d : CanonicalHoldPlan.utcDaysCovered(iv.start(), iv.end())) {
                        keys.add(new OccupancyDayKey(e.getKey().kind(), e.getKey().subjectId(), d));
                    }
                }
            }
        }
        return keys;
    }

    private void bumpOccupancyDaysAndEmitUnitEvents(
        JdbcTemplate jdbc, UUID tenantId, UUID appointmentId, long newApptVer, Set<OccupancyDayKey> dayKeys, Instant now
    ) {
        var unitChanges = new ArrayList<UnitDayProjectionPipeline.DayVersionChange>();
        for (var dk : dayKeys) {
            Long newVer = jdbc.queryForObject("""
                INSERT INTO occupancy_day_version(tenant_id,subject_kind,subject_id,utc_day,version)
                VALUES (?,?,?,?,1)
                ON CONFLICT (tenant_id,subject_kind,subject_id,utc_day)
                DO UPDATE SET version = occupancy_day_version.version + 1
                RETURNING version
                """, Long.class, tenantId, dk.subjectKind(), dk.subjectId(), dk.utcDay());
            if ("UNIT".equals(dk.subjectKind()) && newVer != null) {
                unitChanges.add(new UnitDayProjectionPipeline.DayVersionChange(dk.subjectId(), dk.utcDay(), newVer));
            }
        }
        UnitDayProjectionPipeline.appendUnitDayChangedEvents(outbox, tenantId, "APPOINTMENT", appointmentId, newApptVer, unitChanges, now);
    }

    private void emitResourcesReleasedIfNonEmpty(
        JdbcTemplate jdbc, UUID tenantId, UUID appointmentId, UUID changeId, long newApptVer, ChangeDiffResult diff, Instant now
    ) {
        emitResourcesReleasedIfNonEmpty(jdbc, tenantId, appointmentId, changeId, newApptVer, diff, now, null, null);
    }

    private void emitResourcesReleasedIfNonEmpty(
        JdbcTemplate jdbc, UUID tenantId, UUID appointmentId, UUID changeId, long newApptVer, ChangeDiffResult diff,
        Instant now, UUID waitlistChainId, UUID waitlistOfferId
    ) {
        var releasedUnits = new ArrayList<Map<String, Object>>();
        for (var e : diff.bySubject().entrySet()) {
            if (!"UNIT".equals(e.getKey().kind())) continue;
            for (var iv : e.getValue().released()) {
                releasedUnits.add(Map.of(
                    "unitId", e.getKey().subjectId().toString(),
                    "start", iv.start().toString(),
                    "end", iv.end().toString()));
            }
        }
        var releasedQtys = new ArrayList<Map<String, Object>>();
        for (var e : diff.byBucket().entrySet()) {
            if (e.getValue().releasedQty() > 0) {
                releasedQtys.add(Map.of(
                    "kind", e.getKey().kind(),
                    "bucketId", e.getKey().bucketId().toString(),
                    "quantity", e.getValue().releasedQty()));
            }
        }
        if (!releasedUnits.isEmpty() || !releasedQtys.isEmpty()) {
            var wms = jdbc.queryForList("SELECT last_seq FROM waitlist_tenant_seq WHERE tenant_id = ?", Long.class, tenantId);
            long watermark = wms.isEmpty() ? 0L : wms.getFirst();
            outbox.append(tenantId.toString(),
                HoldEventEnvelope.resourcesReleasedEventId(tenantId, appointmentId, changeId),
                HoldEventEnvelope.resourcesReleased(tenantId, appointmentId, changeId, newApptVer,
                    releasedUnits, releasedQtys, watermark, waitlistChainId, waitlistOfferId, now));
        }
    }

    private Optional<ChangeCommitResult> findReceiptInTx(
        JdbcTemplate jdbc, UUID tenantId, UUID principalId, String opType, UUID idemKey, String reqDigest
    ) {
        var rows = jdbc.query("""
            SELECT request_digest, result_payload::text FROM operation_receipt
            WHERE tenant_id = ? AND principal_id = ? AND operation_type = ? AND idempotency_key = ?
            """, (rs, n) -> new String[]{rs.getString(1), rs.getString(2)}, tenantId, principalId, opType, idemKey);
        if (rows.isEmpty()) return Optional.empty();
        if (!reqDigest.equals(rows.getFirst()[0])) {
            throw new HoldException(ErrorCode.IDEMPOTENCY_KEY_REUSED, opType + " idempotency key bound to different request");
        }
        ChangeCommitResult parsed = fromJson(rows.getFirst()[1], ChangeCommitResult.class);
        return Optional.of(new ChangeCommitResult(
            parsed.changeId(), parsed.appointmentId(), parsed.action(), parsed.appointmentVersion(),
            parsed.appointmentStatus(), parsed.completedCount(), parsed.cancelledCount(),
            parsed.changedTaskIds(), parsed.appliedAt(), parsed.releaseSummary(), true));
    }

    private Optional<ChangeCommitResult> findCommittedReceiptReadOnly(
        Actor actor, UUID tenantId, String opType, UUID idemKey, String reqDigest
    ) {
        Self self = requirePatientSelf(actor, tenantId);
        return findReceiptInTx(readJdbc, tenantId, self.principalId(), opType, idemKey, reqDigest);
    }

    private static void insertChangeReceipt(
        JdbcTemplate jdbc, UUID tenantId, UUID principalId, String opType, UUID idemKey,
        String reqDigest, UUID holdId, OffsetDateTime nowOdt, ChangeCommitResult result
    ) {
        jdbc.update("""
            INSERT INTO operation_receipt(tenant_id, principal_id, operation_type, idempotency_key,
              request_digest, hold_id, created_at, result_payload)
            VALUES (?,?,?,?,?,?,?,?::jsonb)
            """, tenantId, principalId, opType, idemKey, reqDigest, holdId, nowOdt, toJson(result));
    }

    private static boolean verifyFullOrderDag(List<OrderDep> deps, List<TaskStateRow> allTasks, List<PersistedTaskSlot> newTargetSlots) {
        var startByItem = new HashMap<UUID, Instant>();
        var endByItem = new HashMap<UUID, Instant>();
        for (var t : allTasks) {
            if ("CANCELLED".equals(t.status())) continue;
            startByItem.put(t.itemId(), t.serviceStart());
            endByItem.put(t.itemId(), "COMPLETED".equals(t.status()) && t.endedAt() != null ? t.endedAt() : t.serviceEnd());
        }
        for (var ns : newTargetSlots) {
            startByItem.put(ns.itemId(), CanonicalHoldPlan.fromEpochMicros(ns.serviceStartMicros()));
            endByItem.put(ns.itemId(), CanonicalHoldPlan.fromEpochMicros(ns.serviceEndMicros()));
        }
        for (var d : deps) {
            Instant preEnd = endByItem.get(d.preItemId());
            Instant sucStart = startByItem.get(d.itemId());
            if (preEnd != null && sucStart != null && preEnd.plusSeconds(d.minGapSeconds()).isAfter(sucStart)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isScheduleIdentical(List<PersistedTaskSlot> oldSlots, List<PersistedTaskSlot> newSlots) {
        if (oldSlots.size() != newSlots.size()) return false;
        var byTask = new HashMap<UUID, PersistedTaskSlot>();
        for (var o : oldSlots) byTask.put(o.taskId(), o);
        for (var n : newSlots) {
            if (!isSingleSlotIdentical(byTask.get(n.taskId()), n)) return false;
        }
        return true;
    }

    private static boolean isSingleSlotIdentical(PersistedTaskSlot o, PersistedTaskSlot n) {
        if (o == null || n == null) return false;
        if (o.serviceStartMicros() != n.serviceStartMicros() || o.serviceEndMicros() != n.serviceEndMicros()) return false;
        Set<UUID> oldUnits = o.units().stream().map(PersistedUnit::unitId).collect(java.util.stream.Collectors.toSet());
        Set<UUID> newUnits = n.units().stream().map(PersistedUnit::unitId).collect(java.util.stream.Collectors.toSet());
        return oldUnits.equals(newUnits);
    }

    private static void intersectAllowedWindow(Map<UUID, List<TimeInterval>> map, UUID itemId, TimeInterval bound) {
        List<TimeInterval> cur = map.get(itemId);
        if (cur == null || cur.isEmpty()) {
            map.put(itemId, List.of(bound));
        } else {
            map.put(itemId, AppointmentChangeDiff.intersect(AppointmentChangeDiff.sortAndMerge(cur), List.of(bound)));
        }
    }

    private static GenerateChangePlansResult emptyChangeResult(ApptContext appt, String action, String status, String reason) {
        return new GenerateChangePlansResult(null, appt.appointmentId(), appt.version(), action, status,
            "NONE", false, List.of(reason), List.of());
    }

    private static List<TaskSlotView> toTaskSlotViews(List<TaskStateRow> tasks, List<PersistedTaskSlot> slots) {
        var tMap = new HashMap<UUID, TaskStateRow>();
        for (var t : tasks) tMap.put(t.taskId(), t);
        var out = new ArrayList<TaskSlotView>(slots.size());
        for (var s : slots) {
            var t = tMap.get(s.taskId());
            var uViews = s.units().stream().map(u -> new ResourceUnitView(
                u.resourceKind(), u.resourceId(), u.unitId(),
                CanonicalHoldPlan.fromEpochMicros(u.startMicros()),
                CanonicalHoldPlan.fromEpochMicros(u.endMicros()))).toList();
            out.add(new TaskSlotView(s.taskId(), s.itemId(), t == null ? "SCHEDULED" : t.status(),
                s.oldTaskVersion(), CanonicalHoldPlan.fromEpochMicros(s.serviceStartMicros()),
                CanonicalHoldPlan.fromEpochMicros(s.serviceEndMicros()), s.combinationId(), uViews));
        }
        return out;
    }

    private static ReleaseSummaryView toReleaseSummary(ChangeDiffResult diff) {
        int unitRelCount = 0;
        for (var e : diff.bySubject().entrySet()) {
            if ("UNIT".equals(e.getKey().kind())) unitRelCount += e.getValue().released().size();
        }
        var netDeltas = new LinkedHashMap<String, Long>();
        var relQtys = new LinkedHashMap<String, Long>();
        for (var e : diff.byBucket().entrySet()) {
            String key = e.getKey().kind() + ":" + e.getKey().bucketId();
            netDeltas.put(key, e.getValue().delta());
            if (e.getValue().releasedQty() > 0) relQtys.put(key, e.getValue().releasedQty());
        }
        return new ReleaseSummaryView(unitRelCount, netDeltas, relQtys);
    }

    public static String computeChangePlanDigest(
        UUID tenantId, UUID principalId, UUID patientId, UUID appointmentId, UUID holdId,
        String action, UUID planId, long expectedVersion, List<UUID> affectedTaskIds,
        String reason, Instant expiresAt, String oldJson, String newJson
    ) {
        var enc = new CanonicalHoldPlan.CanonicalEncoder("CHANGE_V1");
        enc.fieldUuid("tenantId", tenantId).fieldUuid("principalId", principalId).fieldUuid("patientId", patientId)
            .fieldUuid("appointmentId", appointmentId).fieldUuid("holdId", holdId)
            .field("action", action).fieldUuid("planId", planId)
            .fieldLong("expectedVersion", expectedVersion)
            .fieldLong("affectedCount", (long) affectedTaskIds.size());
        for (UUID tid : affectedTaskIds) enc.fieldUuid("taskId", tid);
        enc.field("reason", reason)
            .fieldInstantMicros("expiresAt", expiresAt)
            .field("oldJson", oldJson)
            .field("newJson", newJson);
        return enc.sha256Hex();
    }

    private static Instant dbClock(JdbcTemplate jdbc) {
        return CanonicalHoldPlan.truncateToMicros(
            jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
    }

    private static String toJson(Object obj) {
        try { return MAPPER.writeValueAsString(obj); }
        catch (Exception e) { throw new IllegalStateException("JSON serialization failed", e); }
    }

    private static <T> T fromJson(String json, Class<T> type) {
        try { return MAPPER.readValue(json, type); }
        catch (Exception e) { throw new HoldException(ErrorCode.CONFLICT, "invalid persisted JSON", e); }
    }

    private static List<UUID> parseUuidList(String json) {
        try { return MAPPER.readValue(json, new TypeReference<List<UUID>>() {}); }
        catch (Exception e) { throw new HoldException(ErrorCode.CONFLICT, "invalid UUID array JSON", e); }
    }

    private static String sqlState(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx && sqlEx.getSQLState() != null) return sqlEx.getSQLState();
            cur = cur.getCause();
        }
        return null;
    }
}
