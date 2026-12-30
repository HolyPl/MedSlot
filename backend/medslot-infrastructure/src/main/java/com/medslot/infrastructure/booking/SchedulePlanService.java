package com.medslot.infrastructure.booking;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.domain.scheduling.FiniteOrderModel.LexObjective;
import com.medslot.domain.scheduling.FiniteOrderModel.SolveStatus;
import com.medslot.domain.scheduling.TieredOrderScheduler.CpSatDelegate;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.availability.OrderCandidateFacade;
import com.medslot.infrastructure.availability.OrderCandidateFacade.*;
import com.medslot.infrastructure.booking.AppointmentChangeService.*;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.*;
import com.medslot.infrastructure.booking.InternalAppointmentConfirmService.*;
import com.medslot.infrastructure.booking.InternalBookingHoldService.*;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.identity.IdentityService.OrderRuleExpectation;
import java.time.*;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Production PATIENT-self booking plan generation, immutable schedule_plan persistence (v3),
 * atomic multi-resource hold creation, receipt recovery, and PG expiry sweeping (D-M04-01A §§3-5).
 */
public final class SchedulePlanService {
    public static final Duration PLAN_TTL = Duration.ofSeconds(300);
    public static final Duration HOLD_TTL = Duration.ofSeconds(120);
    public static final int MAX_ACTIVE_HOLDS_PER_PATIENT = 2;
    public static final int MAX_TOP_K = 5;
    public static final long DEFAULT_SOLVE_BUDGET_MS = 5_000L;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public record PlanResourceView(String resourceKind, UUID resourceId, UUID unitId) {}
    public record PlanSubstitutionView(UUID combinationId, String resourceKind, UUID sourceId, UUID targetId) {}
    public record PlanItemView(
        UUID itemId,
        UUID combinationId,
        Instant serviceStart,
        Instant serviceEnd,
        List<PlanResourceView> resources,
        List<PlanSubstitutionView> substitutions
    ) {}
    public record PlanMetricsView(int distinctDays, int softPenalty, long sameDayIdleMicros, long makespanMicros) {}
    public record PlanCandidateView(
        UUID planId,
        int rank,
        String planDigest,
        Instant expiresAt,
        PlanMetricsView metrics,
        List<PlanItemView> items
    ) {}
    public record GeneratePlansResult(
        UUID groupId,
        UUID orderId,
        long orderRevision,
        String coverage,
        String status,
        String solverPath,
        boolean degraded,
        boolean domainTruncated,
        List<String> limitations,
        List<PlanCandidateView> plans
    ) {}

    public record BookingOperationResult(
        String operationType,
        String status,
        UUID holdId,
        UUID orderId,
        Long orderRevision,
        UUID planId,
        String planDigest,
        Instant createdAt,
        Instant expiresAt,
        String currentHoldState,
        Long currentHoldVersion,
        Boolean confirmable,
        Boolean expiredPendingRelease,
        UUID appointmentId,
        String appointmentStatus,
        Long appointmentVersion,
        Instant confirmedAt
    ) {}

    public record AppointmentDetailWithChanges(
        UUID appointmentId,
        UUID holdId,
        UUID orderId,
        long orderRevision,
        String status,
        long version,
        Instant confirmedAt,
        Instant completedAt,
        int completedCount,
        int cancelledCount,
        List<AppointmentTaskDetail> tasks,
        List<AppliedChangeSummary> changes,
        FulfillmentReadSupport.EnrichedAppointmentFulfillment fulfillment
    ) {}

    private final DataSource dataSource;
    private final JdbcTemplate jdbc;
    private final IdentityService identity;
    private final CpSatDelegate cpSatDelegate;
    private final InternalBookingHoldService holdService;
    private final InternalAppointmentConfirmService confirmService;
    private final AppointmentChangeService changeService;
    private final HoldExpiryService expiryService;
    private final long solveBudgetMs;

    public SchedulePlanService(DataSource dataSource, IdentityService identity, CpSatDelegate cpSatDelegate) {
        this(dataSource, identity, cpSatDelegate, DEFAULT_SOLVE_BUDGET_MS);
    }

    public SchedulePlanService(DataSource dataSource, IdentityService identity,
                               CpSatDelegate cpSatDelegate, long solveBudgetMs) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.jdbc = new JdbcTemplate(dataSource);
        this.identity = Objects.requireNonNull(identity);
        this.cpSatDelegate = cpSatDelegate;
        this.solveBudgetMs = solveBudgetMs;
        this.holdService = new InternalBookingHoldService(
            dataSource, identity, this::loadPersistedPlan,
            new HoldPolicy(HOLD_TTL, MAX_ACTIVE_HOLDS_PER_PATIENT));
        this.confirmService = new InternalAppointmentConfirmService(dataSource, identity);
        this.changeService = new AppointmentChangeService(dataSource, identity, cpSatDelegate, solveBudgetMs);
        this.expiryService = new HoldExpiryService(dataSource, identity);
    }

    public InternalBookingHoldService holdService() { return holdService; }
    public InternalAppointmentConfirmService confirmService() { return confirmService; }
    public AppointmentChangeService changeService() { return changeService; }
    public HoldExpiryService expiryService() { return expiryService; }

    /** Loads a persisted BOOKING schedule_plan across application restarts strictly by (tenant_id, id) and purpose='BOOKING'. */
    public Optional<TrustedCandidatePlan> loadPersistedPlan(UUID tenantId, UUID planId) {
        var rows = jdbc.query(
            "SELECT canonical_plan::text FROM schedule_plan WHERE tenant_id = ? AND id = ? AND purpose = 'BOOKING'",
            (rs, n) -> rs.getString(1), tenantId, planId);
        if (rows.isEmpty()) return Optional.empty();
        return Optional.of(CanonicalHoldPlan.fromCanonicalJson(rows.getFirst()));
    }

    public GeneratePlansResult generatePlans(
        Actor patientActor, UUID tenantId, UUID orderId, long expectedRevision,
        Instant windowStart, Instant windowEnd, PatientConstraintInput constraints
    ) {
        return generatePlans(patientActor, tenantId, orderId, expectedRevision, windowStart, windowEnd,
            constraints, RoutingMode.AUTO);
    }

    public record PreparedPlansBatch(
        SolveFacadeResult solved,
        List<PlanToPersist> plansToPersist,
        String constraintsJson,
        List<String> limitations,
        GeneratePlansResult nonFeasibleResult
    ) {}

    /**
     * D-M08-03 §3: Runs authoritative read-only solving and builds v3 TrustedCandidatePlans OUTSIDE any write lock.
     * Callers may then atomically persist the plans inside their own root withPatientHoldTransaction via persistPreparedPlansInTx.
     */
    public PreparedPlansBatch solvePlansOutsideTx(
        Actor patientActor, UUID tenantId, UUID orderId, long expectedRevision,
        Instant windowStart, Instant windowEnd, PatientConstraintInput constraints, RoutingMode routingMode
    ) {
        if (patientActor == null || tenantId == null || orderId == null || constraints == null) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "missing plan generation parameter");
        }
        if (!patientActor.tenantId().equals(tenantId)) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "cross-tenant plan generation");
        }
        if (constraints.topK() < 1 || constraints.topK() > MAX_TOP_K) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "topK must be between 1 and " + MAX_TOP_K);
        }

        // Lazy cleanup of expired-but-unreleased holds belonging to this patient's order (independent tx, §4)
        lazyReleaseExpiredHoldsForOrder(tenantId, orderId);

        SolveFacadeResult solved;
        try {
            solved = OrderCandidateFacade.solveOrderAsPatient(
                identity, patientActor, tenantId, orderId, expectedRevision,
                windowStart, windowEnd, constraints, solveBudgetMs, routingMode, cpSatDelegate);
        } catch (IdentityService.Denied d) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "patient authorization failed", d);
        } catch (IdentityService.NotFound nf) {
            throw nf;
        } catch (IdentityService.Conflict c) {
            throw new HoldException(ErrorCode.STALE, "order revision or rule conflict", c);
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
            String statusStr = solved.completenessError() != null
                ? "UNKNOWN"
                : (solved.domainTruncated() && solved.tiered().report().status() == SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN
                    ? "LIMITED"
                    : solved.tiered().report().status().name());
            return new PreparedPlansBatch(solved, List.of(), null, List.copyOf(limitations),
                new GeneratePlansResult(
                    null, orderId, solved.orderRevision(), "AUTHORITATIVE_SNAPSHOT", statusStr,
                    solved.tiered().selectedPath(), solved.tiered().degraded(), solved.domainTruncated(),
                    List.copyOf(limitations), List.of()));
        }

        var plansToPersist = new ArrayList<PlanToPersist>(solved.verifiedCandidates().size());
        for (VerifiedCandidate vc : solved.verifiedCandidates()) {
            TrustedCandidatePlan tcp = solved.selectPlan(vc, patientActor.id(), PLAN_TTL);
            String canonicalJson = CanonicalHoldPlan.canonicalJson(tcp);
            String planDigest = IdentityService.digest(canonicalJson);
            plansToPersist.add(new PlanToPersist(vc, tcp, canonicalJson, planDigest));
        }
        String constraintsJson = serializeConstraintsSafe(constraints);
        return new PreparedPlansBatch(solved, List.copyOf(plansToPersist), constraintsJson, List.copyOf(limitations), null);
    }

    /**
     * D-M08-03 §3: Same-transaction persistence of v3 BOOKING schedule_plans (superseding old VERIFIED/BOOKING rows).
     * Must be called inside caller's root identity.withPatientHoldTransaction.
     */
    public GeneratePlansResult persistPreparedPlansInTx(
        JdbcTemplate txJdbc, IdentityService.Self self, Actor patientActor,
        UUID tenantId, UUID orderId, long expectedRevision, PreparedPlansBatch batch
    ) {
        return persistPreparedPlansInTx(txJdbc, self, patientActor, tenantId, orderId, expectedRevision, batch, null);
    }

    /**
     * D-M08-06 §4: Persists formal plans either for ordinary BOOKING ({@code agentRunId == null})
     * or strictly isolated AGENT execution ({@code agentRunId != null}, {@code purpose = 'AGENT'}).
     */
    public GeneratePlansResult persistPreparedPlansInTx(
        JdbcTemplate txJdbc, IdentityService.Self self, Actor patientActor,
        UUID tenantId, UUID orderId, long expectedRevision, PreparedPlansBatch batch, UUID agentRunId
    ) {
        if (batch.nonFeasibleResult() != null) return batch.nonFeasibleResult();
        SolveFacadeResult solved = batch.solved();
        UUID groupId = UUID.randomUUID();
        var expectations = solved.snapshot().bindings().stream()
            .map(rb -> new OrderRuleExpectation(rb.itemId(), rb.ruleRef(), rb.ruleDigest()))
            .toList();

        var order = identity.checkOrderRulesInTx(patientActor, orderId, expectedRevision, expectations);
        if (!order.patientId().equals(self.patientId())) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "order does not belong to patient");
        }

        Integer activeHolds = txJdbc.queryForObject(
            "SELECT count(*) FROM booking_hold WHERE tenant_id = ? AND order_id = ? AND (state = 'HELD' OR (state = 'CONFIRMED' AND commitment_ended_at IS NULL))",
            Integer.class, tenantId, orderId);
        if (activeHolds != null && activeHolds > 0) {
            throw new HoldException(ErrorCode.CONFLICT, "order already has an active or confirmed hold");
        }

        Instant dbNow = CanonicalHoldPlan.truncateToMicros(
            txJdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
        Instant planExpiresAt = CanonicalHoldPlan.truncateToMicros(solved.asOf().plus(PLAN_TTL));
        if (!planExpiresAt.isAfter(dbNow)) {
            throw new HoldException(ErrorCode.PLAN_EXPIRED, "snapshot already exceeded 300s plan TTL before registration");
        }

        String purpose = agentRunId != null ? "AGENT" : "BOOKING";
        if (agentRunId != null) {
            txJdbc.update("""
                UPDATE schedule_plan
                SET state = 'SUPERSEDED'
                WHERE tenant_id = ? AND order_id = ? AND state = 'VERIFIED' AND purpose = 'AGENT' AND agent_run_id = ?
                """, tenantId, orderId, agentRunId);
        } else {
            txJdbc.update("""
                UPDATE schedule_plan
                SET state = 'SUPERSEDED'
                WHERE tenant_id = ? AND order_id = ? AND state = 'VERIFIED' AND purpose = 'BOOKING'
                """, tenantId, orderId);
        }

        var nowOdt = OffsetDateTime.ofInstant(dbNow, ZoneOffset.UTC);
        var expOdt = OffsetDateTime.ofInstant(planExpiresAt, ZoneOffset.UTC);
        var views = new ArrayList<PlanCandidateView>(batch.plansToPersist().size());

        for (PlanToPersist p : batch.plansToPersist()) {
            txJdbc.update("""
                INSERT INTO schedule_plan(
                    tenant_id, id, owner_principal_id, patient_id, order_id, order_revision,
                    group_id, rank, plan_digest, format_version, canonical_plan, constraints,
                    snapshot_digest, domain_id, created_at, expires_at, state, selected_hold_id,
                    purpose, agent_run_id)
                VALUES (?,?,?,?,?,?,?,?,?,3,?::jsonb,?::jsonb,?,?,?,?,'VERIFIED',NULL,?,?)
                """,
                tenantId, p.tcp().planId(), self.principalId(), self.patientId(), orderId, expectedRevision,
                groupId, p.vc().rank(), p.planDigest(), p.canonicalJson(), batch.constraintsJson(),
                solved.snapshotDigest(), solved.domainId(), nowOdt, expOdt, purpose, agentRunId);

            views.add(toCandidateView(p.vc(), p.tcp(), p.planDigest(), planExpiresAt));
        }

        return new GeneratePlansResult(
            groupId, orderId, expectedRevision, "AUTHORITATIVE_SNAPSHOT", "FEASIBLE",
            solved.tiered().selectedPath(), solved.tiered().degraded(), solved.domainTruncated(),
            batch.limitations(), List.copyOf(views));
    }

    public GeneratePlansResult generatePlans(
        Actor patientActor, UUID tenantId, UUID orderId, long expectedRevision,
        Instant windowStart, Instant windowEnd, PatientConstraintInput constraints, RoutingMode routingMode
    ) {
        PreparedPlansBatch batch = solvePlansOutsideTx(
            patientActor, tenantId, orderId, expectedRevision, windowStart, windowEnd, constraints, routingMode);
        if (batch.nonFeasibleResult() != null) {
            return batch.nonFeasibleResult();
        }
        try {
            return identity.withPatientHoldTransaction(patientActor, tenantId, ctx ->
                persistPreparedPlansInTx(ctx.jdbc(), ctx.identity(), patientActor, tenantId, orderId, expectedRevision, batch));
        } catch (IdentityService.Denied d) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "patient authorization failed during plan registration", d);
        } catch (IdentityService.NotFound nf) {
            throw nf;
        } catch (IdentityService.Conflict c) {
            throw new HoldException(ErrorCode.STALE, "order or rule changed during plan registration", c);
        }
    }

    public HoldResult createHold(Actor patientActor, UUID tenantId, HoldCommand command) {
        return createHold(patientActor, tenantId, command, p -> {});
    }

    public HoldResult createHold(Actor patientActor, UUID tenantId, HoldCommand command, FaultHook faultHook) {
        if (patientActor == null || tenantId == null || command == null) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "missing hold command");
        }
        if (!patientActor.tenantId().equals(tenantId)) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "cross-tenant hold attempt");
        }
        // Lazy cleanup of expired-but-unreleased holds belonging to this patient before creating a new hold (§4)
        lazyReleaseExpiredHoldsForPrincipal(tenantId, patientActor.id());
        var result=holdService.createHold(patientActor,tenantId,command,faultHook);
        if(result.replayed())com.medslot.infrastructure.observation.Observation.emit(com.medslot.infrastructure.observation.Observation.Operation.BOOKING,com.medslot.infrastructure.observation.Observation.Stage.RESULT,com.medslot.infrastructure.observation.Observation.Outcome.REPLAY,com.medslot.infrastructure.observation.Observation.Reason.NONE,System.nanoTime(),null);
        return result;
    }

    public Optional<HoldDetail> getHold(Actor patientActor, UUID tenantId, UUID holdId) {
        return holdService.getHoldDetail(patientActor, tenantId, holdId);
    }

    public ConfirmResult confirmHold(Actor patientActor, UUID tenantId, ConfirmCommand command) {
        var result=confirmService.confirm(patientActor,tenantId,command);
        if(result.replayed())com.medslot.infrastructure.observation.Observation.emit(com.medslot.infrastructure.observation.Observation.Operation.BOOKING,com.medslot.infrastructure.observation.Observation.Stage.RESULT,com.medslot.infrastructure.observation.Observation.Outcome.REPLAY,com.medslot.infrastructure.observation.Observation.Reason.NONE,System.nanoTime(),null);
        return result;
    }

    public ConfirmResult confirmHold(Actor patientActor, UUID tenantId, ConfirmCommand command, ConfirmHook hook) {
        return confirmService.confirm(patientActor, tenantId, command, hook);
    }

    public Optional<AppointmentDetailWithChanges> getAppointment(Actor patientActor, UUID tenantId, UUID appointmentId) {
        var baseOpt = confirmService.getAppointmentDetail(patientActor, tenantId, appointmentId);
        if (baseOpt.isEmpty()) return Optional.empty();
        AppointmentDetail d = baseOpt.get();
        int completedCount = (int) d.tasks().stream().filter(t -> "COMPLETED".equals(t.status())).count();
        int cancelledCount = (int) d.tasks().stream().filter(t -> "CANCELLED".equals(t.status())).count();
        List<AppliedChangeSummary> changes = changeService.listAppliedChanges(tenantId, appointmentId, 50);
        FulfillmentReadSupport.EnrichedAppointmentFulfillment fulfillment =
            FulfillmentReadSupport.readAppointmentFulfillmentInTx(jdbc, tenantId, appointmentId);
        return Optional.of(new AppointmentDetailWithChanges(
            d.appointmentId(), d.holdId(), d.orderId(), d.orderRevision(), d.status(), d.version(),
            d.confirmedAt(), d.completedAt(), completedCount, cancelledCount, d.tasks(), changes, fulfillment));
    }

    public AppointmentPage listAppointments(Actor patientActor, UUID tenantId, int limit, String cursor) {
        return confirmService.listAppointments(patientActor, tenantId, limit, cursor);
    }

    public GenerateChangePlansResult generateChangePlans(Actor patientActor, UUID tenantId, UUID appointmentId, ChangePlanRequest req) {
        return changeService.generateChangePlans(patientActor, tenantId, appointmentId, req);
    }

    public ChangeCommitResult cancelAppointment(Actor patientActor, UUID tenantId, UUID appointmentId, ChangeCommitCommand cmd) {
        return changeService.cancel(patientActor, tenantId, appointmentId, cmd);
    }

    public ChangeCommitResult rescheduleAppointment(Actor patientActor, UUID tenantId, UUID appointmentId, ChangeCommitCommand cmd) {
        return changeService.reschedule(patientActor, tenantId, appointmentId, cmd);
    }

    /**
     * Authoritative operation recovery lookup for CREATE_HOLD, CONFIRM, CANCEL, and RESCHEDULE (D-M04-01/02 §5-6).
     * Returns COMMITTED with both original result AND current object state, or UNKNOWN if not observed.
     */
    public BookingOperationResult getOperation(Actor patientActor, UUID tenantId, String operationType, UUID idempotencyKey) {
        if ("CREATE_HOLD".equals(operationType)) {
            return getCreateHoldOperation(patientActor, tenantId, idempotencyKey);
        }
        if ("CONFIRM".equals(operationType)) {
            return getConfirmOperation(patientActor, tenantId, idempotencyKey);
        }
        if ("CANCEL".equals(operationType) || "RESCHEDULE".equals(operationType)) {
            return getChangeOperation(patientActor, tenantId, operationType, idempotencyKey);
        }
        throw new HoldException(ErrorCode.INVALID_INPUT, "unsupported operationType: " + operationType);
    }

    public BookingOperationResult getChangeOperation(Actor patientActor, UUID tenantId, String opType, UUID idempotencyKey) {
        var recOpt = changeService.getChangeReceipt(patientActor, tenantId, opType, idempotencyKey);
        if (recOpt.isEmpty()) {
            return new BookingOperationResult(opType, "UNKNOWN",
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        }
        ChangeCommitResult r = recOpt.get();
        var apptOpt = confirmService.getAppointmentDetail(patientActor, tenantId, r.appointmentId());
        return new BookingOperationResult(
            opType, "COMMITTED",
            apptOpt.map(AppointmentDetail::holdId).orElse(null),
            apptOpt.map(AppointmentDetail::orderId).orElse(null),
            apptOpt.map(AppointmentDetail::orderRevision).orElse(null),
            r.changeId(), null,
            r.appliedAt(), null,
            null, null, false, false,
            r.appointmentId(),
            apptOpt.map(AppointmentDetail::status).orElse(r.appointmentStatus()),
            apptOpt.map(AppointmentDetail::version).orElse(r.appointmentVersion()),
            apptOpt.map(AppointmentDetail::confirmedAt).orElse(null));
    }

    public BookingOperationResult getCreateHoldOperation(Actor patientActor, UUID tenantId, UUID idempotencyKey) {
        if (patientActor == null || tenantId == null || idempotencyKey == null) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "missing operation lookup parameter");
        }
        var recOpt = holdService.getReceipt(patientActor, tenantId, idempotencyKey);
        if (recOpt.isEmpty()) {
            return new BookingOperationResult("CREATE_HOLD", "UNKNOWN",
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        }
        HoldResult r = recOpt.get();
        var detailOpt = holdService.getHoldDetail(patientActor, tenantId, r.holdId());
        String curState = detailOpt.map(HoldDetail::state).orElse(r.currentState());
        Long curVer = detailOpt.map(HoldDetail::version).orElse(r.currentVersion());
        Boolean confirmable = detailOpt.map(HoldDetail::confirmable).orElse(false);
        Boolean expPending = detailOpt.map(HoldDetail::expiredPendingRelease).orElse(false);
        return new BookingOperationResult(
            "CREATE_HOLD", "COMMITTED",
            r.holdId(), r.orderId(), r.orderRevision(), r.planId(), r.planDigest(),
            r.createdAt(), r.expiresAt(), curState, curVer, confirmable, expPending,
            null, null, null, null);
    }

    public BookingOperationResult getConfirmOperation(Actor patientActor, UUID tenantId, UUID idempotencyKey) {
        if (patientActor == null || tenantId == null || idempotencyKey == null) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "missing operation lookup parameter");
        }
        var recOpt = confirmService.getConfirmReceipt(patientActor, tenantId, idempotencyKey);
        if (recOpt.isEmpty()) {
            return new BookingOperationResult("CONFIRM", "UNKNOWN",
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        }
        ConfirmResult r = recOpt.get();
        var detailOpt = holdService.getHoldDetail(patientActor, tenantId, r.holdId());
        var apptOpt = confirmService.getAppointmentDetail(patientActor, tenantId, r.appointmentId());
        return new BookingOperationResult(
            "CONFIRM", "COMMITTED",
            r.holdId(),
            detailOpt.map(HoldDetail::orderId).orElse(apptOpt.map(AppointmentDetail::orderId).orElse(null)),
            detailOpt.map(HoldDetail::orderRevision).orElse(apptOpt.map(AppointmentDetail::orderRevision).orElse(null)),
            detailOpt.map(HoldDetail::planId).orElse(null),
            detailOpt.map(HoldDetail::planDigest).orElse(null),
            detailOpt.map(HoldDetail::createdAt).orElse(null),
            detailOpt.map(HoldDetail::expiresAt).orElse(null),
            detailOpt.map(HoldDetail::state).orElse("CONFIRMED"),
            detailOpt.map(HoldDetail::version).orElse(r.holdVersion()),
            false, false,
            r.appointmentId(),
            apptOpt.map(AppointmentDetail::status).orElse(r.appointmentStatus()),
            apptOpt.map(AppointmentDetail::version).orElse(r.appointmentVersion()),
            r.confirmedAt());
    }

    /** Bounded PG expiry sweep (up to 50 due holds per tick, each released in its own root tx). */
    public int sweepDueHolds(int maxBatch) {
        return expiryService.sweepDueHolds(Math.min(Math.max(1, maxBatch), 50));
    }

    private void lazyReleaseExpiredHoldsForOrder(UUID tenantId, UUID orderId) {
        var expired = jdbc.query("""
            SELECT id, version FROM booking_hold
            WHERE tenant_id = ? AND order_id = ? AND state = 'HELD' AND expires_at <= clock_timestamp()
            ORDER BY expires_at, id
            LIMIT 5
            """, (rs, n) -> new ExpiredRef(rs.getObject(1, UUID.class), rs.getLong(2)), tenantId, orderId);
        for (var e : expired) {
            expiryService.releaseExpiredHold(tenantId, e.holdId(), e.version());
        }
    }

    private void lazyReleaseExpiredHoldsForPrincipal(UUID tenantId, UUID principalId) {
        var expired = jdbc.query("""
            SELECT id, version FROM booking_hold
            WHERE tenant_id = ? AND principal_id = ? AND state = 'HELD' AND expires_at <= clock_timestamp()
            ORDER BY expires_at, id
            LIMIT 5
            """, (rs, n) -> new ExpiredRef(rs.getObject(1, UUID.class), rs.getLong(2)), tenantId, principalId);
        for (var e : expired) {
            expiryService.releaseExpiredHold(tenantId, e.holdId(), e.version());
        }
    }

    private record ExpiredRef(UUID holdId, long version) {}
    public record PlanToPersist(VerifiedCandidate vc, TrustedCandidatePlan tcp, String canonicalJson, String planDigest) {}

    private static PlanCandidateView toCandidateView(VerifiedCandidate vc, TrustedCandidatePlan tcp,
                                                     String planDigest, Instant expiresAt) {
        LexObjective obj = vc.objective();
        var itemViews = new ArrayList<PlanItemView>(vc.bindingsByItem().size());
        for (var b : vc.bindingsByItem().values()) {
            var resViews = b.units().stream()
                .map(u -> new PlanResourceView(u.resourceKind(), u.resourceId(), u.unitId()))
                .toList();
            var subViews = b.substitutions().stream()
                .map(s -> new PlanSubstitutionView(s.combinationId(), s.resourceKind(), s.sourceId(), s.targetId()))
                .toList();
            itemViews.add(new PlanItemView(b.itemId(), b.combinationId(), b.serviceStart(), b.serviceEnd(), resViews, subViews));
        }
        itemViews.sort(Comparator.comparing(v -> v.itemId().toString()));
        return new PlanCandidateView(
            tcp.planId(), vc.rank(), planDigest, expiresAt,
            new PlanMetricsView(obj.distinctDays(), obj.softPenalty(), obj.sameDayIdleUs(), obj.makespanUs()),
            itemViews);
    }

    private static String serializeConstraintsSafe(PatientConstraintInput c) {
        return PatientConstraintCodec.serializeV2(c);
    }
}
