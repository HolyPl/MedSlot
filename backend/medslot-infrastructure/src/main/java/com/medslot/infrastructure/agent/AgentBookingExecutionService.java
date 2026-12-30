package com.medslot.infrastructure.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.medslot.domain.agent.AgentBookingAuthStateMachine;
import com.medslot.domain.agent.AgentBookingAuthStateMachine.ActionType;
import com.medslot.domain.agent.AgentBookingAuthStateMachine.BookingStage;
import com.medslot.domain.agent.AgentBookingAuthStateMachine.SourceReadOnlyRef;
import com.medslot.domain.agent.AgentRunStateMachine;
import com.medslot.domain.agent.AgentRunStateMachine.TrustedContextKey;
import com.medslot.domain.agent.ConstraintCompiler.IrReplayResult;
import com.medslot.domain.agent.ConstraintIr.CanonicalEncoder;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.agent.ReadOnlyNegotiationService.NegotiationException;
import com.medslot.infrastructure.agent.ReadOnlyNegotiationService.ProjectedBookingConstraint;
import com.medslot.infrastructure.agent.ReadOnlyNegotiationService.SessionAliasContext;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService.RuntimeExceptionEx;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService.VerifiedTrialReadySource;
import com.medslot.infrastructure.availability.OrderCandidateFacade.PatientConstraintInput;
import com.medslot.infrastructure.booking.CanonicalHoldPlan;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.HoldCommand;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.HoldException;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.HoldResult;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.TrustedCandidatePlan;
import com.medslot.infrastructure.booking.HoldExpiryService;
import com.medslot.infrastructure.booking.HoldExpiryService.ReleaseOutcome;
import com.medslot.infrastructure.booking.InternalAppointmentConfirmService;
import com.medslot.infrastructure.booking.InternalAppointmentConfirmService.ConfirmCommand;
import com.medslot.infrastructure.booking.InternalAppointmentConfirmService.ConfirmResult;
import com.medslot.infrastructure.booking.InternalBookingHoldService;
import com.medslot.infrastructure.booking.SchedulePlanService;
import com.medslot.infrastructure.booking.SchedulePlanService.GeneratePlansResult;
import com.medslot.infrastructure.booking.SchedulePlanService.PlanCandidateView;
import com.medslot.infrastructure.booking.SchedulePlanService.PreparedPlansBatch;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.identity.IdentityService.Self;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * D-M08-03 r2 (§3–§6 & §9–§11): Isolated patient-authorized new-order booking execution and receipt-based unknown recovery.
 *
 * <p>Strictly NOT a Spring production bean and exposes NO HTTP endpoints.
 * - §9.1–§9.4: Rebuilds confirmed ConstraintSet strictly via CKPT_V2 full-chain + VERIFIED ledger verification,
 *   projects losslessly via ReadOnlyNegotiationService.projectConfirmedIr (caller cannot bypass IR),
 *   and independently replays every solved candidate against the original IR before persistence.
 * - §9.5–§9.6: Java-rendered trusted views with actual items/dates/times/timezone/resources/substitutions,
 *   bound to the issuing login's immutable auth_session.session_ref (V55) so revoked/expired Login A grants
 *   cannot be executed by Login B.
 * - §10: Shared receipt & object-graph auditor verifying requestDigest, ownership, order/revision, and
 *   bidirectional EXCEPT ALL item multisets (schedule_plan <-> hold_item <-> exam_task).
 * - §11: Strict BOOKING_EXECUTION job claim isolation, bounded business_attempts <= 3, and terminal
 *   lease/fence/owner check on EVERY protected write path (TB, T2, EXPIRED) rolling back on 0 rows.
 */
public final class AgentBookingExecutionService {

    private static final ObjectMapper MAPPER = new ObjectMapper()
        .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    public enum ExecFaultPoint {
        BEFORE_AUTHORIZATION,
        AFTER_AUTHORIZATION,
        AFTER_T1,
        BEFORE_TB_COMMIT,
        AFTER_TB_BEFORE_T2,
        BEFORE_T2_FINAL_COMMIT,
        AFTER_T2
    }

    @FunctionalInterface
    public interface ExecFaultHook {
        void onStage(ExecFaultPoint point);
    }

    public static final class BookingAgentException extends RuntimeException {
        private final int httpStatus;
        private final String code;

        public BookingAgentException(int httpStatus, String code, String message) {
            super(message);
            this.httpStatus = httpStatus;
            this.code = code;
        }

        public BookingAgentException(int httpStatus, String code, String message, Throwable cause) {
            super(message, cause);
            this.httpStatus = httpStatus;
            this.code = code;
        }

        public int httpStatus() { return httpStatus; }
        public String code() { return code; }
    }

    public record PreparedBookingResult(
        UUID executionRunId,
        UUID sourceRunId,
        UUID sessionId,
        UUID orderId,
        long orderRevision,
        UUID groupId,
        String preparedPlansDigest,
        String solverPath,
        List<PlanCandidateView> plans,
        boolean replayed
    ) {}

    public record HoldGrantChallenge(
        UUID executionRunId,
        long stageVersion,
        String actionId,
        UUID planId,
        String v3PlanDigest,
        String domainId,
        String snapshotDigest,
        Instant expiresAt,
        String viewJson,
        String viewDigest,
        String holdAuthDigestH
    ) {}

    public record ConfirmGrantChallenge(
        UUID executionRunId,
        long stageVersion,
        String actionId,
        String holdAuthDigestH,
        UUID holdId,
        long holdVersion,
        Instant holdExpiresAt,
        Instant expiresAt,
        String viewJson,
        String viewDigest,
        String confirmAuthDigestC
    ) {}

    public record AuthorizedActionReceipt(
        UUID executionRunId,
        String actionId,
        ActionType actionType,
        String operationKey,
        UUID bookingKey,
        String bindingDigest,
        long stageVersion,
        boolean replayed
    ) {}

    public record ClaimedLease(
        UUID executionRunId,
        String workerId,
        long fence,
        Instant leaseUntil,
        BookingStage bookingStage
    ) {}

    public record StepExecutionResult(
        UUID executionRunId,
        BookingStage bookingStage,
        String phase,
        ActionType actionType,
        UUID bookingKey,
        UUID holdId,
        UUID appointmentId,
        String outcomeCode,
        boolean recoveredFromReceipt
    ) {}

    public record CancelExecutionResult(
        UUID executionRunId,
        boolean cancelled,
        String reason,
        BookingStage bookingStage,
        UUID releasedHoldId,
        UUID protectedAppointmentId
    ) {}

    public record ExecutionStatusView(
        UUID executionRunId,
        UUID sourceRunId,
        UUID orderId,
        long orderRevision,
        String phase,
        BookingStage bookingStage,
        long stageVersion,
        String outcomeCode,
        UUID preparedGroupId,
        UUID activeHoldId,
        String currentHoldState,
        Instant holdExpiresAt,
        Boolean holdConfirmable,
        Boolean holdExpiredPendingRelease,
        UUID bookedAppointmentId,
        String appointmentStatus,
        int verifiedTaskCount,
        String userFacingSummary
    ) {}

    private final DataSource dataSource;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate shortTx;
    private final IdentityService identity;
    private final SchedulePlanService schedulePlanService;
    private final InternalBookingHoldService holdService;
    private final InternalAppointmentConfirmService confirmService;
    private final HoldExpiryService holdExpiryService;
    private final ReadOnlyNegotiationService negotiation;
    private final RecoverableAgentRuntimeService roRuntime;

    public AgentBookingExecutionService(
        DataSource dataSource,
        IdentityService identity,
        SchedulePlanService schedulePlanService
    ) {
        this(dataSource, identity, schedulePlanService,
            new ReadOnlyNegotiationService(identity),
            new RecoverableAgentRuntimeService(dataSource, identity, new ReadOnlyNegotiationService(identity),
                new TransactionalOutbox(dataSource), null, null));
    }

    public AgentBookingExecutionService(
        DataSource dataSource,
        IdentityService identity,
        SchedulePlanService schedulePlanService,
        ReadOnlyNegotiationService negotiation,
        RecoverableAgentRuntimeService roRuntime
    ) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.jdbc = new JdbcTemplate(dataSource);
        this.shortTx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.identity = Objects.requireNonNull(identity, "identity");
        this.schedulePlanService = Objects.requireNonNull(schedulePlanService, "schedulePlanService");
        this.holdService = schedulePlanService.holdService();
        this.confirmService = schedulePlanService.confirmService();
        this.holdExpiryService = schedulePlanService.expiryService();
        this.negotiation = Objects.requireNonNull(negotiation, "negotiation");
        this.roRuntime = Objects.requireNonNull(roRuntime, "roRuntime");
    }

    // =========================================================================
    // 1. PREPARE_BOOKING (§2, §3 & r2 §9.1–§9.4)
    // =========================================================================

    /**
     * Primary r2 entry: prepares formal BOOKING schedule_plans strictly from the verified CKPT_V2
     * ConstraintSet of a completed TRIAL_READY read-only run. Caller NEVER supplies PatientConstraintInput.
     */
    public PreparedBookingResult prepareBooking(
        Actor actor, UUID tenantId, UUID sourceReadOnlyRunId, String commandId,
        Instant windowStart, Instant windowEnd, RoutingMode routingMode
    ) {
        return prepareBookingInternal(actor, tenantId, sourceReadOnlyRunId, commandId, windowStart, windowEnd, routingMode, false, () -> {}, r -> {});
    }

    /**
     * D-M08-06 §4: Online patient-execution formal booking preparation.
     * Binds {@code origin_auth_session_ref} on the execution Run and persists formal plans with
     * {@code purpose='AGENT'} and {@code agent_run_id = execRunId} (strictly isolated from ordinary Hold).
     */
    public PreparedBookingResult prepareOnlineAgentBooking(
        Actor actor, UUID tenantId, UUID sourceReadOnlyRunId, String commandId,
        Instant windowStart, Instant windowEnd, RoutingMode routingMode
    ) {
        return prepareBookingInternal(actor, tenantId, sourceReadOnlyRunId, commandId, windowStart, windowEnd, routingMode, true, () -> {}, r -> {});
    }

    PreparedBookingResult prepareOnlineAgentBooking(
        Actor actor, UUID tenantId, UUID sourceReadOnlyRunId, String commandId,
        Instant windowStart, Instant windowEnd, RoutingMode routingMode,
        Runnable commandGuard, java.util.function.Consumer<PreparedBookingResult> commandResult
    ) {
        return prepareBookingInternal(actor, tenantId, sourceReadOnlyRunId, commandId, windowStart, windowEnd,
            routingMode, true, commandGuard, commandResult);
    }

    private PreparedBookingResult prepareBookingInternal(
        Actor actor, UUID tenantId, UUID sourceReadOnlyRunId, String commandId,
        Instant windowStart, Instant windowEnd, RoutingMode routingMode, boolean onlineAgentMode,
        Runnable commandGuard, java.util.function.Consumer<PreparedBookingResult> commandResult
    ) {
        requireNonNull(actor, "actor");
        requireNonNull(tenantId, "tenantId");
        requireNonNull(sourceReadOnlyRunId, "sourceReadOnlyRunId");
        requireNonBlank(commandId, "commandId");
        requireNonNull(windowStart, "windowStart");
        requireNonNull(windowEnd, "windowEnd");
        if (!actor.tenantId().equals(tenantId)) {
            throw new BookingAgentException(404, "OUT_OF_SCOPE", "cross-tenant prepareBooking rejected");
        }
        RoutingMode mode = routingMode == null ? RoutingMode.AUTO : routingMode;

        // 1. Verify authenticated patient & full CKPT_V2 chain + VERIFIED primary tool ledger
        Self selfPre = requirePatientSelf(actor, tenantId);
        VerifiedTrialReadySource src = verifySourceReadOnlyRun(jdbc, tenantId, selfPre, sourceReadOnlyRunId);

        // §1.2: Verify requested window matches confirmed TRIAL_READY negotiation window!
        if (src.queryWindowStart() != null && src.queryWindowEnd() != null) {
            if (!windowStart.equals(src.queryWindowStart()) || !windowEnd.equals(src.queryWindowEnd())) {
                throw new BookingAgentException(409, "WINDOW_MISMATCH",
                    "Requested prepareBooking window [" + windowStart + "," + windowEnd
                        + "] does not match confirmed TRIAL_READY negotiation window ["
                        + src.queryWindowStart() + "," + src.queryWindowEnd() + "]");
            }
        }

        // 2. Load live authoritative patient alias context (supports 21st+ order!) & verify boundObjects + policyDigest match!
        SessionAliasContext aliasCtx;
        ProjectedBookingConstraint proj;
        try {
            aliasCtx = negotiation.loadPatientReadOnlyContextForOrder(actor, tenantId, src.orderId());
            proj = negotiation.projectConfirmedIr(aliasCtx, src.orderId(), src.constraintSet(),
                windowStart, windowEnd, 5, src.selectedBranchId());
        } catch (NegotiationException ne) {
            throw new BookingAgentException(ne.status(), ne.code(), ne.getMessage(), ne);
        }
        if (!RecoverableAgentRuntimeService.verifyBoundObjectsCompatible(src.boundObjects(), aliasCtx, proj.orderAlias())) {
            throw new BookingAgentException(409, "BOUND_OBJECTS_DRIFTED",
                "Source read-only run boundObjects no longer match live authoritative order/resources");
        }
        if (!src.policyDigest().equals(proj.orderView().policyDigest())) {
            throw new BookingAgentException(409, "POLICY_DRIFTED",
                "Order booking policy digest drifted since TRIAL_READY negotiation");
        }

        String reqDigest = computePrepareRequestDigest(tenantId, selfPre.principalId(), sourceReadOnlyRunId,
            src.orderId(), src.orderRevision(), src.headDigest(), proj.projectionDigest(), windowStart, windowEnd, mode);

        // 3. Fast idempotency check BEFORE solving: replay returns existing persisted plans without superseding!
        Optional<PreparedBookingResult> preReplay = findExistingPrepareReceiptInTx(
            jdbc, tenantId, selfPre.principalId(), sourceReadOnlyRunId, commandId, reqDigest);
        if (preReplay.isPresent()) {
            return identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
                commandGuard.run();
                commandResult.accept(preReplay.get());
                return preReplay.get();
            });
        }

        // 4. Solve OUTSIDE any write lock using the losslessly projected PatientConstraintInput!
        PreparedPlansBatch batch;
        try {
            batch = schedulePlanService.solvePlansOutsideTx(
                actor, tenantId, src.orderId(), src.orderRevision(), windowStart, windowEnd, proj.input(), mode);
        } catch (HoldException hex) {
            throw translateHoldException(hex);
        } catch (IdentityService.NotFound nf) {
            throw new BookingAgentException(404, "NOT_FOUND", nf.getMessage(), nf);
        }

        if (batch.nonFeasibleResult() != null || batch.plansToPersist().isEmpty()) {
            String st = batch.nonFeasibleResult() == null ? "NO_CANDIDATES" : batch.nonFeasibleResult().status();
            throw new BookingAgentException(409, "PREPARE_NOT_FEASIBLE",
                "Formal booking plan preparation yielded no verified candidates: " + st);
        }

        // 5. §9.3 Independent Original-IR Replay on EVERY candidate before persisting!
        for (var p : batch.plansToPersist()) {
            IrReplayResult replay = negotiation.verifyCandidateAgainstOriginalIr(aliasCtx, proj, src.constraintSet(), p.vc());
            if (!replay.valid()) {
                throw new BookingAgentException(409, "IR_VERIFICATION_FAILED",
                    "Solved candidate rank=" + p.vc().rank() + " violated original confirmed IR: " + replay.hardViolations());
            }
        }

        // 6. Single atomic root transaction: re-verify source CKPT_V2 + idempotency -> supersede old & persist v3 plans -> create execRun
        try {
            return identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
                JdbcTemplate txJdbc = ctx.jdbc();
                Self self = ctx.identity();
                commandGuard.run();

                VerifiedTrialReadySource lockedSrc = verifySourceReadOnlyRun(txJdbc, tenantId, self, sourceReadOnlyRunId);
                if (!lockedSrc.headDigest().equals(src.headDigest()) || lockedSrc.orderRevision() != src.orderRevision()) {
                    throw new BookingAgentException(409, "SOURCE_RUN_DRIFTED",
                        "Source read-only run changed during formal preparation");
                }

                Optional<PreparedBookingResult> inTxReplay = findExistingPrepareReceiptInTx(
                    txJdbc, tenantId, self.principalId(), sourceReadOnlyRunId, commandId, reqDigest);
                if (inTxReplay.isPresent()) {
                    commandResult.accept(inTxReplay.get());
                    return inTxReplay.get();
                }

                UUID execRunId = UUID.randomUUID();
                TrustedContextKey k = new TrustedContextKey(tenantId, self.principalId(), self.patientId(), lockedSrc.sessionId(), execRunId);
                String actionId = "prepare:" + commandId;
                String opKey = AgentBookingAuthStateMachine.computeWriteOperationKeyV1(k, ActionType.PREPARE_BOOKING, actionId);
                Instant dbNow = dbNow(txJdbc);
                AuthSessionInfo authSess = loadActiveAuthSessionInTx(txJdbc, tenantId, actor);

                if (onlineAgentMode) {
                    // Insert execution run FIRST with immutable origin_auth_session_ref so schedule_plan(agent_run_id) FK succeeds!
                    txJdbc.update("""
                        INSERT INTO agent_run(
                            tenant_id, id, session_id, principal_id, patient_id, order_id, order_revision,
                            phase, resume_from_phase, run_version, head_seq, checkpoint_seq, budget,
                            run_kind, source_run_id, booking_stage, stage_version,
                            prepared_group_id, prepared_plans_digest, outcome_code, origin_auth_session_ref)
                        VALUES (?,?,?,?,?,?,?,'WAITING_USER',NULL,1,1,1,'{"kind":"BOOKING_EXECUTION"}'::jsonb,
                            'BOOKING_EXECUTION',?,'WAIT_HOLD_AUTH',1,NULL,NULL,NULL,?)
                        """,
                        tenantId, execRunId, lockedSrc.sessionId(), self.principalId(), self.patientId(),
                        lockedSrc.orderId(), lockedSrc.orderRevision(),
                        sourceReadOnlyRunId, authSess.sessionRef());
                }

                GeneratePlansResult gen = schedulePlanService.persistPreparedPlansInTx(
                    txJdbc, self, actor, tenantId, lockedSrc.orderId(), lockedSrc.orderRevision(),
                    batch, onlineAgentMode ? execRunId : null);

                String plansDigest = computePreparedPlansDigest(gen.groupId(), gen.plans());
                Instant prepExp = gen.plans().stream().map(PlanCandidateView::expiresAt).min(Instant::compareTo).orElse(dbNow.plusSeconds(300));

                if (onlineAgentMode) {
                    txJdbc.update("""
                        UPDATE agent_run
                        SET prepared_group_id = ?, prepared_plans_digest = ?
                        WHERE tenant_id = ? AND id = ?
                        """, gen.groupId(), plansDigest, tenantId, execRunId);
                } else {
                    txJdbc.update("""
                        INSERT INTO agent_run(
                            tenant_id, id, session_id, principal_id, patient_id, order_id, order_revision,
                            phase, resume_from_phase, run_version, head_seq, checkpoint_seq, budget,
                            run_kind, source_run_id, booking_stage, stage_version,
                            prepared_group_id, prepared_plans_digest, outcome_code)
                        VALUES (?,?,?,?,?,?,?,'WAITING_USER',NULL,1,1,1,'{"kind":"BOOKING_EXECUTION"}'::jsonb,
                            'BOOKING_EXECUTION',?,'WAIT_HOLD_AUTH',1,?,?,NULL)
                        """,
                        tenantId, execRunId, lockedSrc.sessionId(), self.principalId(), self.patientId(),
                        lockedSrc.orderId(), lockedSrc.orderRevision(),
                        sourceReadOnlyRunId, gen.groupId(), plansDigest);
                }

                txJdbc.update("""
                    INSERT INTO agent_run_job(tenant_id, run_id, state, priority, due_at, fence, attempt)
                    VALUES (?,?,'PARKED',100,clock_timestamp(),1,0)
                    """, tenantId, execRunId);

                String inputDigest = IdentityService.digest("PREP_IN:" + reqDigest);
                String resPayload = toJson(Map.of(
                    "groupId", gen.groupId().toString(),
                    "plansDigest", plansDigest,
                    "projectionDigest", proj.projectionDigest(),
                    "planIds", gen.plans().stream().map(p -> p.planId().toString()).toList(),
                    "solverPath", gen.solverPath()));
                String resDigest = IdentityService.digest("PREP_RES:" + resPayload);
                txJdbc.update("""
                    INSERT INTO agent_tool_execution(
                        tenant_id, run_id, action_id, operation_key, tool_name, input_digest,
                        ir_version, context_digest, status, attempt, fence, result_ref, result_digest, result_payload)
                    VALUES (?,?,?,?,'PREPARE_BOOKING',?,?,?,'VERIFIED',1,1,?,?,?::jsonb)
                    """,
                    tenantId, execRunId, actionId, opKey, inputDigest,
                    lockedSrc.constraintSet().version(), lockedSrc.constraintSet().canonicalDigest(),
                    "group:" + gen.groupId(), resDigest, resPayload);

                txJdbc.update("""
                    INSERT INTO agent_booking_action(
                        tenant_id, run_id, action_id, stage_version, source_run_id, principal_id, patient_id,
                        order_id, order_revision, action_type, command_id, request_digest,
                        plan_id, hold_id, binding_digest, view_digest, expires_at,
                        status, consumed_at, operation_key, booking_key, result_ref,
                        auth_session_ref, auth_session_expires_at)
                    VALUES (?,?,?,1,?,?,?,?,?,'PREPARE_BOOKING',?,?,NULL,NULL,?,?,?,'CONSUMED',clock_timestamp(),?,NULL,?,?,?)
                    """,
                    tenantId, execRunId, actionId, sourceReadOnlyRunId, self.principalId(), self.patientId(),
                    lockedSrc.orderId(), lockedSrc.orderRevision(), commandId, reqDigest,
                    plansDigest, resDigest, OffsetDateTime.ofInstant(prepExp, ZoneOffset.UTC),
                    opKey, "group:" + gen.groupId(),
                    authSess.sessionRef(), OffsetDateTime.ofInstant(authSess.expiresAt(), ZoneOffset.UTC));

                Map<String, Object> ckpt = new LinkedHashMap<>();
                ckpt.put("stage", BookingStage.WAIT_HOLD_AUTH.name());
                ckpt.put("stageVersion", 1L);
                ckpt.put("sourceRunId", sourceReadOnlyRunId.toString());
                ckpt.put("sourceHeadDigest", lockedSrc.headDigest());
                ckpt.put("irVersion", lockedSrc.constraintSet().version());
                ckpt.put("irDigest", lockedSrc.constraintSet().canonicalDigest());
                ckpt.put("policyDigest", lockedSrc.policyDigest());
                ckpt.put("projectionDigest", proj.projectionDigest());
                ckpt.put("zoneId", lockedSrc.zoneId());
                ckpt.put("preparedGroupId", gen.groupId().toString());
                ckpt.put("preparedPlansDigest", plansDigest);
                appendEventAndCheckpointInTx(txJdbc, tenantId, execRunId, 1L, "PREPARE_BOOKING",
                    commandId, reqDigest, "group:" + gen.groupId(), ckpt, AgentRunStateMachine.GENESIS_DIGEST);

                PreparedBookingResult prepared = new PreparedBookingResult(
                    execRunId, sourceReadOnlyRunId, lockedSrc.sessionId(),
                    lockedSrc.orderId(), lockedSrc.orderRevision(),
                    gen.groupId(), plansDigest, gen.solverPath(), gen.plans(), false);
                commandResult.accept(prepared);
                return prepared;
            });
        } catch (HoldException hex) {
            throw translateHoldException(hex);
        } catch (IdentityService.Denied d) {
            throw new BookingAgentException(403, "UNAUTHORIZED", d.getMessage(), d);
        } catch (IdentityService.ClockUncertain cu) {
            throw new BookingAgentException(503, "CLOCK_UNCERTAIN", cu.getMessage(), cu);
        } catch (IdentityService.Conflict c) {
            throw new BookingAgentException(409, "CONFLICT", c.getMessage(), c);
        }
    }

    /**
     * Compatibility overload: strictly ignores caller-supplied PatientConstraintInput and ALWAYS projects
     * from the verified CKPT_V2 ConstraintSet so caller cannot bypass negotiated constraints (§9.2).
     */
    public PreparedBookingResult prepareBooking(
        Actor actor, UUID tenantId, UUID sourceReadOnlyRunId, String commandId,
        Instant windowStart, Instant windowEnd, PatientConstraintInput ignoredCallerConstraints, RoutingMode routingMode
    ) {
        return prepareBooking(actor, tenantId, sourceReadOnlyRunId, commandId, windowStart, windowEnd, routingMode);
    }

    // =========================================================================
    // 2. RENDER & AUTHORIZE HOLD (H = AG_HOLD_V1, T1) (§3, §4, r2 §9.5–§9.6)
    // =========================================================================

    public HoldGrantChallenge renderHoldView(
        Actor actor, UUID tenantId, UUID execRunId, UUID planId, String actionId, Instant authExpiresAt
    ) {
        requireNonNull(actor, "actor");
        requireNonNull(tenantId, "tenantId");
        requireNonNull(execRunId, "execRunId");
        requireNonNull(planId, "planId");
        requireNonBlank(actionId, "actionId");
        requireNonNull(authExpiresAt, "authExpiresAt");
        if (!actor.tenantId().equals(tenantId)) {
            throw new BookingAgentException(404, "OUT_OF_SCOPE", "cross-tenant renderHoldView rejected");
        }

        Self self = requirePatientSelf(actor, tenantId);
        return shortTx.execute(status -> {
            JdbcTemplate txJdbc = jdbc;
            Instant dbNow = dbNow(txJdbc);
            AuthSessionInfo authSess = loadActiveAuthSessionInTx(txJdbc, tenantId, actor);

            ExecRunRow run = loadExecRunForPatient(txJdbc, tenantId, self, execRunId, false);
            if (run.bookingStage() != BookingStage.WAIT_HOLD_AUTH) {
                throw new BookingAgentException(409, "INVALID_STAGE",
                    "Run is not in WAIT_HOLD_AUTH: " + run.bookingStage());
            }
            InitialCkptRef initRef = loadSourceRefFromCheckpoint(txJdbc, tenantId, execRunId);
            PlanRow plan = loadVerifiedPlanForRun(txJdbc, tenantId, self, run, planId, false);
            if (!plan.expiresAt().isAfter(dbNow)) {
                throw new BookingAgentException(409, "PLAN_EXPIRED", "schedule_plan has expired");
            }

            Instant boundExp = CanonicalHoldPlan.truncateToMicros(minInstant(plan.expiresAt(), authSess.expiresAt(), authExpiresAt));
            if (!boundExp.isAfter(dbNow)) {
                throw new BookingAgentException(409, "AUTH_EXPIRED", "authorization deadline already passed");
            }

            String viewJson = buildTrustedHoldViewJson(txJdbc, tenantId, plan, boundExp, initRef.zoneId());
            String viewDigest = IdentityService.digest("HOLD_VIEW_V2:" + viewJson);
            TrustedContextKey k = new TrustedContextKey(tenantId, self.principalId(), self.patientId(), run.sessionId(), execRunId);
            String digestH = AgentBookingAuthStateMachine.computeHoldAuthDigestV1(
                k, initRef.sourceRef(), run.stageVersion(), actionId, plan.planId(), plan.planDigest(),
                plan.domainId(), plan.snapshotDigest(), viewDigest, boundExp);

            return new HoldGrantChallenge(
                execRunId, run.stageVersion(), actionId, plan.planId(), plan.planDigest(),
                plan.domainId(), plan.snapshotDigest(), boundExp, viewJson, viewDigest, digestH);
        });
    }

    public AuthorizedActionReceipt authorizeHold(
        Actor actor, UUID tenantId, UUID execRunId, String commandId, String actionId,
        UUID planId, String providedHoldDigestH, String viewDigest, Instant expiresAt, Instant authExpiresAt
    ) {
        requireNonNull(actor, "actor");
        requireNonNull(tenantId, "tenantId");
        requireNonNull(execRunId, "execRunId");
        requireNonBlank(commandId, "commandId");
        requireNonBlank(actionId, "actionId");
        requireNonNull(planId, "planId");
        requireNonBlank(providedHoldDigestH, "providedHoldDigestH");
        requireNonBlank(viewDigest, "viewDigest");
        requireNonNull(expiresAt, "expiresAt");
        requireNonNull(authExpiresAt, "authExpiresAt");
        if (!actor.tenantId().equals(tenantId)) {
            throw new BookingAgentException(404, "OUT_OF_SCOPE", "cross-tenant authorizeHold rejected");
        }

        Instant truncExp = CanonicalHoldPlan.truncateToMicros(expiresAt);
        String reqDigest = computeAuthHoldRequestDigest(tenantId, actor.id(), execRunId, actionId,
            planId, providedHoldDigestH, viewDigest, truncExp);

        try {
            return identity.withPatientHoldTransaction(actor, tenantId, ctx -> authorizeHoldInTx(actor, tenantId, execRunId, commandId, actionId, planId, providedHoldDigestH, viewDigest, expiresAt, authExpiresAt, ctx, reqDigest, truncExp));
        } catch (IdentityService.Denied d) {
            throw new BookingAgentException(403, "UNAUTHORIZED", d.getMessage(), d);
        } catch (IdentityService.ClockUncertain cu) {
            throw new BookingAgentException(503, "CLOCK_UNCERTAIN", cu.getMessage(), cu);
        }
    }

    // =========================================================================
    // 3. RENDER & AUTHORIZE CONFIRM (C = AG_CONFIRM_V1, T1) (§3, §4, r2 §9.5–§9.6)
    // =========================================================================

    public ConfirmGrantChallenge renderConfirmView(
        Actor actor, UUID tenantId, UUID execRunId, String actionId, Instant authExpiresAt
    ) {
        requireNonNull(actor, "actor");
        requireNonNull(tenantId, "tenantId");
        requireNonNull(execRunId, "execRunId");
        requireNonBlank(actionId, "actionId");
        requireNonNull(authExpiresAt, "authExpiresAt");
        if (!actor.tenantId().equals(tenantId)) {
            throw new BookingAgentException(404, "OUT_OF_SCOPE", "cross-tenant renderConfirmView rejected");
        }

        Self self = requirePatientSelf(actor, tenantId);
        return shortTx.execute(status -> {
            JdbcTemplate txJdbc = jdbc;
            Instant dbNow = dbNow(txJdbc);
            AuthSessionInfo authSess = loadActiveAuthSessionInTx(txJdbc, tenantId, actor);

            ExecRunRow run = loadExecRunForPatient(txJdbc, tenantId, self, execRunId, false);
            if (run.bookingStage() != BookingStage.WAIT_CONFIRM_AUTH || run.activeHoldId() == null) {
                throw new BookingAgentException(409, "INVALID_STAGE",
                    "Run is not in WAIT_CONFIRM_AUTH with an active Hold: " + run.bookingStage());
            }

            InitialCkptRef initRef = loadSourceRefFromCheckpoint(txJdbc, tenantId, execRunId);
            String holdDigestH = loadConsumedHoldDigestH(txJdbc, tenantId, execRunId);
            HoldDbRow hold = loadHoldForPatient(txJdbc, tenantId, self, run.activeHoldId(), false);
            if (!"HELD".equals(hold.state()) || !dbNow.isBefore(hold.expiresAt())) {
                throw new BookingAgentException(409, "HOLD_NOT_CONFIRMABLE",
                    "Hold is not active/confirmable: state=" + hold.state());
            }

            Instant boundExp = CanonicalHoldPlan.truncateToMicros(minInstant(hold.expiresAt(), authSess.expiresAt(), authExpiresAt));
            if (!dbNow.isBefore(boundExp)) {
                throw new BookingAgentException(409, "AUTH_EXPIRED", "Confirm authorization deadline already passed");
            }

            String viewJson = buildTrustedConfirmViewJson(txJdbc, tenantId, hold, boundExp, initRef.zoneId());
            String viewDigest = IdentityService.digest("CONFIRM_VIEW_V2:" + viewJson);
            TrustedContextKey k = new TrustedContextKey(tenantId, self.principalId(), self.patientId(), run.sessionId(), execRunId);
            String digestC = AgentBookingAuthStateMachine.computeConfirmAuthDigestV1(
                k, initRef.sourceRef(), run.stageVersion(), actionId, holdDigestH,
                hold.holdId(), hold.version(), hold.expiresAt(), viewDigest, boundExp);

            return new ConfirmGrantChallenge(
                execRunId, run.stageVersion(), actionId, holdDigestH,
                hold.holdId(), hold.version(), hold.expiresAt(), boundExp, viewJson, viewDigest, digestC);
        });
    }

    public AuthorizedActionReceipt authorizeConfirm(
        Actor actor, UUID tenantId, UUID execRunId, String commandId, String actionId,
        UUID holdId, String providedConfirmDigestC, String viewDigest, Instant expiresAt, Instant authExpiresAt
    ) {
        requireNonNull(actor, "actor");
        requireNonNull(tenantId, "tenantId");
        requireNonNull(execRunId, "execRunId");
        requireNonBlank(commandId, "commandId");
        requireNonBlank(actionId, "actionId");
        requireNonNull(holdId, "holdId");
        requireNonBlank(providedConfirmDigestC, "providedConfirmDigestC");
        requireNonBlank(viewDigest, "viewDigest");
        requireNonNull(expiresAt, "expiresAt");
        requireNonNull(authExpiresAt, "authExpiresAt");
        if (!actor.tenantId().equals(tenantId)) {
            throw new BookingAgentException(404, "OUT_OF_SCOPE", "cross-tenant authorizeConfirm rejected");
        }

        Instant truncExp = CanonicalHoldPlan.truncateToMicros(expiresAt);
        String reqDigest = computeAuthConfirmRequestDigest(tenantId, actor.id(), execRunId, actionId,
            holdId, providedConfirmDigestC, viewDigest, truncExp);

        try {
            return identity.withPatientHoldTransaction(actor, tenantId, ctx -> authorizeConfirmInTx(actor, tenantId, execRunId, commandId, actionId, holdId, providedConfirmDigestC, viewDigest, expiresAt, authExpiresAt, ctx, reqDigest, truncExp));
        } catch (IdentityService.Denied d) {
            throw new BookingAgentException(403, "UNAUTHORIZED", d.getMessage(), d);
        } catch (IdentityService.ClockUncertain cu) {
            throw new BookingAgentException(503, "CLOCK_UNCERTAIN", cu.getMessage(), cu);
        }
    }

    // =========================================================================
    // 4. CLAIM LEASE (ISOLATED BOOKING_EXECUTION) + TB + T2 (§4, r2 §10–§11)
    // =========================================================================

    /**
     * §11: Pure short-tx BOOKING_EXECUTION job claim. Strictly JOINs agent_run with run_kind='BOOKING_EXECUTION'
     * and FOR UPDATE OF j SKIP LOCKED so READ_ONLY jobs are NEVER claimed or touched.
     */
    public Optional<ClaimedLease> claimJob(UUID tenantId, UUID execRunId, String workerId, Duration leaseDuration) {
        requireNonNull(tenantId, "tenantId");
        requireNonNull(execRunId, "execRunId");
        requireNonBlank(workerId, "workerId");
        long leaseMs = Math.max(100L, leaseDuration == null ? 5_000L : leaseDuration.toMillis());

        return Optional.ofNullable(shortTx.execute(status -> {
            var locked = jdbc.queryForList("""
                SELECT j.tenant_id, j.run_id, r.booking_stage
                FROM agent_run_job j
                JOIN agent_run r ON (r.tenant_id, r.id) = (j.tenant_id, j.run_id)
                WHERE j.tenant_id = ? AND j.run_id = ?
                  AND r.run_kind = 'BOOKING_EXECUTION'
                  AND r.booking_stage IN ('HOLD_INTENT', 'CONFIRM_INTENT', 'RECONCILING')
                  AND (
                      (j.state = 'READY' AND j.due_at <= clock_timestamp())
                      OR (j.state = 'LEASED' AND j.lease_until <= clock_timestamp())
                  )
                FOR UPDATE OF j SKIP LOCKED
                """, tenantId, execRunId);
            if (locked.isEmpty()) return null;
            String stageStr = (String) locked.getFirst().get("booking_stage");

            var rows = jdbc.query("""
                UPDATE agent_run_job
                SET state = 'LEASED',
                    owner = ?,
                    fence = fence + 1,
                    lease_until = clock_timestamp() + (? * interval '1 millisecond'),
                    attempt = attempt + 1,
                    updated_at = clock_timestamp()
                WHERE tenant_id = ? AND run_id = ?
                  AND (
                      (state = 'READY' AND due_at <= clock_timestamp())
                      OR (state = 'LEASED' AND lease_until <= clock_timestamp())
                  )
                  AND EXISTS (
                      SELECT 1 FROM agent_run ar
                      WHERE ar.tenant_id = agent_run_job.tenant_id AND ar.id = agent_run_job.run_id
                        AND ar.run_kind = 'BOOKING_EXECUTION'
                  )
                RETURNING fence, lease_until
                """, (rs, n) -> new Object[]{
                    rs.getLong("fence"),
                    rs.getObject("lease_until", OffsetDateTime.class).toInstant()
                }, workerId, leaseMs, tenantId, execRunId);
            if (rows.isEmpty()) return null;
            return new ClaimedLease(execRunId, workerId, (Long) rows.getFirst()[0],
                (Instant) rows.getFirst()[1], BookingStage.valueOf(stageStr));
        }));
    }

    public StepExecutionResult claimAndExecuteWriteStep(
        Actor actor, UUID tenantId, UUID execRunId, String workerId, Duration leaseDuration, ExecFaultHook hook
    ) {
        ClaimedLease lease = claimJob(tenantId, execRunId, workerId, leaseDuration)
            .orElseThrow(() -> new BookingAgentException(409, "JOB_NOT_CLAIMABLE", "No READY or expired LEASED BOOKING_EXECUTION job for run " + execRunId));
        return executeWriteWithLease(actor, tenantId, execRunId, lease.workerId(), lease.fence(), hook);
    }

    public StepExecutionResult executeWriteWithLease(
        Actor actor, UUID tenantId, UUID execRunId, String workerId, long expectedFence, ExecFaultHook hook
    ) {
        requireNonNull(actor, "actor");
        requireNonNull(tenantId, "tenantId");
        requireNonNull(execRunId, "execRunId");
        requireNonBlank(workerId, "workerId");
        if (!actor.tenantId().equals(tenantId)) {
            throw new BookingAgentException(404, "OUT_OF_SCOPE", "cross-tenant executeWriteWithLease rejected");
        }
        ExecFaultHook cb = hook == null ? p -> {} : hook;

        cb.onStage(ExecFaultPoint.AFTER_T1);

        // §1.3: Persistent pre-TB attempt reservation in an independent short transaction so TB rollbacks
        // NEVER undo business_attempts (while still allowing receipt recovery if TB already committed!).
        try {
            identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
                reserveBusinessAttemptIfNoReceiptInTx(ctx.jdbc(), ctx.identity(), tenantId, execRunId, workerId, expectedFence);
                return null;
            });
        } catch (BookingAgentException bae) {
            throw bae;
        } catch (IdentityService.Denied d) {
            throw new BookingAgentException(403, "UNAUTHORIZED", d.getMessage(), d);
        } catch (IdentityService.ClockUncertain cu) {
            throw new BookingAgentException(503, "CLOCK_UNCERTAIN", cu.getMessage(), cu);
        }

        TbOutcome tb;
        boolean critical=Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM agent_run WHERE tenant_id=? AND id=? AND principal_id=? AND run_kind='BOOKING_EXECUTION' AND booking_stage='CONFIRM_INTENT')",Boolean.class,tenantId,execRunId,actor.id()));
        try (var scope=critical ? com.medslot.infrastructure.overload.CriticalConnectionScope.open() : null) {
            tb = identity.withPatientHoldTransaction(actor, tenantId, ctx ->
                executeTbInTx(ctx.jdbc(), ctx.identity(), actor, tenantId, execRunId, workerId, expectedFence, cb));
        } catch (BookingAgentException bae) {
            throw bae;
        } catch (HoldException hex) {
            if(hex.code()==CanonicalHoldPlan.ErrorCode.HOLD_COOLDOWN)
                return markCooldownRejected(actor,tenantId,execRunId,workerId,expectedFence,hex.retryAt());
            throw translateHoldException(hex);
        } catch (IdentityService.Denied d) {
            throw new BookingAgentException(403, "UNAUTHORIZED", d.getMessage(), d);
        } catch (IdentityService.ClockUncertain cu) {
            throw new BookingAgentException(503, "CLOCK_UNCERTAIN", cu.getMessage(), cu);
        } catch (IdentityService.Conflict c) {
            throw new BookingAgentException(409, "CONFLICT", c.getMessage(), c);
        }

        cb.onStage(ExecFaultPoint.AFTER_TB_BEFORE_T2);

        StepExecutionResult result;
        try {
            result = identity.withPatientHoldTransaction(actor, tenantId, ctx ->
                executeT2InTx(ctx.jdbc(), ctx.identity(), tenantId, execRunId, workerId, expectedFence, tb, cb));
        } catch (BookingAgentException bae) {
            throw bae;
        } catch (IdentityService.Denied d) {
            throw new BookingAgentException(403, "UNAUTHORIZED", d.getMessage(), d);
        } catch (IdentityService.ClockUncertain cu) {
            throw new BookingAgentException(503, "CLOCK_UNCERTAIN", cu.getMessage(), cu);
        }

        cb.onStage(ExecFaultPoint.AFTER_T2);
        return result;
    }

    /**
     * D-M08-04 §1.3: Pre-TB persistent attempt reservation in an independent short transaction.
     * If authoritative operation_receipt ALREADY exists (or external confirm exists), skips incrementing
     * so crash-after-TB on attempt 3 can still reconcile cleanly. Otherwise atomically increments
     * business_attempts under active lease/fence so subsequent TB rollbacks NEVER undo attempt counting.
     */
    private void reserveBusinessAttemptIfNoReceiptInTx(
        JdbcTemplate txJdbc, Self self, UUID tenantId, UUID execRunId, String workerId, long expectedFence
    ) {
        Instant dbNow = dbNow(txJdbc);
        JobRow job = lockJob(txJdbc, tenantId, execRunId);
        ExecRunRow run = loadExecRunForPatient(txJdbc, tenantId, self, execRunId, true);
        if (!"LEASED".equals(job.state()) || !workerId.equals(job.owner())
            || job.fence() != expectedFence || job.leaseUntil() == null || !dbNow.isBefore(job.leaseUntil())) {
            throw new BookingAgentException(409, "STALE_WORKER_FENCE",
                "Worker lease or fence invalid before attempt reserve: state=" + job.state() + " fence=" + job.fence());
        }
        ActionType targetType = switch (run.bookingStage()) {
            case HOLD_INTENT -> ActionType.CREATE_HOLD;
            case CONFIRM_INTENT -> ActionType.CONFIRM;
            default -> throw new BookingAgentException(409, "NO_PENDING_INTENT",
                "Run is not in HOLD_INTENT or CONFIRM_INTENT: " + run.bookingStage());
        };
        ToolRow tool = lockLatestToolForType(txJdbc, tenantId, execRunId, targetType);
        ActionRow action = lockAction(txJdbc, tenantId, execRunId, tool.actionId());

        // If already committed (receipt or external confirm exists), do NOT consume retry budget!
        if (targetType == ActionType.CREATE_HOLD) {
            if (queryHoldReceiptInTx(txJdbc, tenantId, self.principalId(), action.bookingKey()).isPresent()) return;
        } else {
            if (queryConfirmReceiptInTx(txJdbc, tenantId, self.principalId(), action.bookingKey()).isPresent()) return;
            if (queryExternalConfirmedAppointmentInTx(txJdbc, tenantId, self.patientId(), run.orderId(), action.holdId()).isPresent()) return;
        }
        if ("CONSUMED".equals(action.status()) || !"AUTHORIZED".equals(action.status())) {
            return; // Let TB handle exact error code
        }
        if (action.businessAttempts() >= 3) {
            throw new BookingAgentException(409, "RETRY_BUDGET_EXHAUSTED",
                "Exceeded maximum 3 persistent business attempts for booking action " + action.actionId());
        }
        int upd = txJdbc.update("""
            UPDATE agent_booking_action a
            SET business_attempts = a.business_attempts + 1, updated_at = clock_timestamp()
            FROM agent_run_job j
            WHERE a.tenant_id = ? AND a.run_id = ? AND a.action_id = ?
              AND a.status = 'AUTHORIZED' AND a.business_attempts < 3
              AND j.tenant_id = a.tenant_id AND j.run_id = a.run_id
              AND j.state = 'LEASED' AND j.owner = ? AND j.fence = ? AND j.lease_until > clock_timestamp()
            """, tenantId, execRunId, action.actionId(), workerId, expectedFence);
        if (upd != 1) {
            throw new BookingAgentException(409, "RETRY_BUDGET_OR_FENCE_LOST",
                "Failed to reserve persistent business attempt (affected=" + upd + ")");
        }
    }

    private TbOutcome executeTbInTx(
        JdbcTemplate txJdbc, Self self, Actor actor, UUID tenantId, UUID execRunId,
        String workerId, long expectedFence, ExecFaultHook cb
    ) {
        Instant dbNow = dbNow(txJdbc);

        // Lock order: tenant -> job -> run -> tool -> action
        JobRow job = lockJob(txJdbc, tenantId, execRunId);
        ExecRunRow run = loadExecRunForPatient(txJdbc, tenantId, self, execRunId, true);

        if (!"LEASED".equals(job.state()) || !workerId.equals(job.owner())
            || job.fence() != expectedFence || job.leaseUntil() == null || !dbNow.isBefore(job.leaseUntil())) {
            throw new BookingAgentException(409, "STALE_WORKER_FENCE",
                "Worker lease or fence invalid: state=" + job.state() + " owner=" + job.owner() + " fence=" + job.fence());
        }

        ActionType targetType = switch (run.bookingStage()) {
            case HOLD_INTENT -> ActionType.CREATE_HOLD;
            case CONFIRM_INTENT -> ActionType.CONFIRM;
            default -> throw new BookingAgentException(409, "NO_PENDING_INTENT",
                "Run is not in HOLD_INTENT or CONFIRM_INTENT: " + run.bookingStage());
        };

        ToolRow tool = lockLatestToolForType(txJdbc, tenantId, execRunId, targetType);
        ActionRow action = lockAction(txJdbc, tenantId, execRunId, tool.actionId());

        // Step A (§10): Shared authoritative receipt + object-graph auditor BEFORE any new execution!
        if (targetType == ActionType.CREATE_HOLD) {
            Optional<HoldReceiptRow> existingHold = queryHoldReceiptInTx(txJdbc, tenantId, self.principalId(), action.bookingKey());
            if (existingHold.isPresent()) {
                HoldReceiptRow hr = existingHold.get();
                auditHoldReceiptInTx(txJdbc, tenantId, self, run, action, hr);
                return new TbOutcome(action.actionId(), ActionType.CREATE_HOLD, action.bookingKey(),
                    hr.holdId(), null, "HOLD_RECOVERED", true, false);
            }
        } else {
            Optional<ConfirmReceiptRow> existingConfirm = queryConfirmReceiptInTx(txJdbc, tenantId, self.principalId(), action.bookingKey());
            if (existingConfirm.isPresent()) {
                ConfirmReceiptRow cr = existingConfirm.get();
                auditConfirmReceiptInTx(txJdbc, tenantId, self, run, action, cr);
                return new TbOutcome(action.actionId(), ActionType.CONFIRM, action.bookingKey(),
                    cr.holdId(), cr.appointmentId(), "BOOKED", true, false);
            }
            // Check if external normal form confirmed this Hold (must match same patient/order/hold AND NOT consumed by Agent!)
            Optional<ExternalConfirmRow> externalAppt = queryExternalConfirmedAppointmentInTx(
                txJdbc, tenantId, self.patientId(), run.orderId(), action.holdId());
            if (externalAppt.isPresent()) {
                if ("CONSUMED".equals(action.status())) {
                    throw new BookingAgentException(409, "CONSUMED_WITHOUT_RECEIPT_UNKNOWN",
                        "CONFIRM action was CONSUMED but Agent receipt is missing");
                }
                int extUpd = txJdbc.update("""
                    UPDATE agent_booking_action a
                    SET status = 'STALE', result_ref = ?, updated_at = clock_timestamp()
                    FROM agent_run_job j
                    WHERE a.tenant_id = ? AND a.run_id = ? AND a.action_id = ? AND a.status = 'AUTHORIZED'
                      AND j.tenant_id = a.tenant_id AND j.run_id = a.run_id
                      AND j.state = 'LEASED' AND j.owner = ? AND j.fence = ? AND j.lease_until > clock_timestamp()
                    """, "external_appointment:" + externalAppt.get().appointmentId(),
                    tenantId, execRunId, action.actionId(), workerId, expectedFence);
                if (extUpd != 1) {
                    throw new BookingAgentException(409, "LEASE_EXPIRED_AT_COMMIT", "Lost lease/fence marking external confirm STALE");
                }
                return new TbOutcome(action.actionId(), ActionType.CONFIRM, action.bookingKey(),
                    action.holdId(), externalAppt.get().appointmentId(), "BOOKED_EXTERNAL_CONFIRMED", true, true);
            }
        }

        // Step B: Not yet committed! If action was already CONSUMED without a receipt -> UNKNOWN anomaly (§10)!
        if ("CONSUMED".equals(action.status())) {
            throw new BookingAgentException(409, "CONSUMED_WITHOUT_RECEIPT_UNKNOWN",
                "Action is CONSUMED but authoritative operation_receipt is missing");
        }
        if (!"AUTHORIZED".equals(action.status())) {
            throw new BookingAgentException(409, "GRANT_NOT_AUTHORIZED",
                "Booking action is no longer AUTHORIZED: " + action.status());
        }
        if (action.businessAttempts() > 3) {
            throw new BookingAgentException(409, "RETRY_BUDGET_EXHAUSTED",
                "Exceeded maximum 3 business attempts for booking action " + action.actionId());
        }
        if (!dbNow.isBefore(action.expiresAt())) {
            throw new BookingAgentException(409, "GRANT_EXPIRED",
                "Booking authorization expired before TB execution");
        }

        // Step B2 (§9.6): Verify the ORIGINAL issuing auth_session (Login A) is STILL active and unrevoked!
        if (action.authSessionRef() == null) {
            throw new BookingAgentException(403, "AUTH_SESSION_PROOF_MISSING",
                "Grant lacks original auth_session_ref proof (read-only lookup only)");
        }
        if (!isOriginalAuthSessionActiveInTx(txJdbc, tenantId, self.principalId(), action.authSessionRef())) {
            throw new BookingAgentException(403, "AUTH_SESSION_REVOKED_OR_EXPIRED",
                "Original issuing login session is revoked or expired; new login must re-authorize");
        }

        // Step C: Execute Module 4 authoritative booking kernel INSIDE THIS SAME TB TRANSACTION
        UUID resultHoldId;
        UUID resultApptId = null;
        String resultRef;

        if (targetType == ActionType.CREATE_HOLD) {
            PlanRow plan = loadVerifiedPlanForRun(txJdbc, tenantId, self, run, action.planId(), true);
            TrustedCandidatePlan tcp = CanonicalHoldPlan.fromCanonicalJson(plan.canonicalPlanJson());
            HoldCommand cmd = new HoldCommand(plan.planId(), plan.planDigest(), action.bookingKey());
            HoldResult hr = "AGENT".equals(plan.purpose())
                ? holdService.createPatientAgentHoldInTx(txJdbc, self, actor, tenantId, cmd, tcp, execRunId, p -> {})
                : holdService.createPatientHoldInTx(txJdbc, self, actor, tenantId, cmd, tcp, p -> {});
            resultHoldId = hr.holdId();
            resultRef = "hold:" + resultHoldId;
        } else {
            HoldDbRow hold = loadHoldForPatient(txJdbc, tenantId, self, action.holdId(), true);
            if (!"HELD".equals(hold.state()) || !dbNow.isBefore(hold.expiresAt())) {
                throw new BookingAgentException(409, "HOLD_NOT_CONFIRMABLE",
                    "Hold is no longer active/confirmable inside TB: state=" + hold.state());
            }
            long expVer = action.expectedHoldVersion() != null ? action.expectedHoldVersion() : hold.version();
            if (hold.version() != expVer) {
                throw new BookingAgentException(409, "HOLD_VERSION_DRIFTED",
                    "Hold version drifted from authorized expected_hold_version=" + expVer + " to " + hold.version());
            }
            ConfirmCommand cmd = new ConfirmCommand(hold.holdId(), expVer, hold.planDigest(), action.bookingKey());
            String confirmReqDigest = CanonicalHoldPlan.operationRequestDigest(
                tenantId, self.principalId(), "CONFIRM",
                cmd.holdId(), cmd.expectedHoldVersion(), cmd.planDigest());
            ConfirmResult cr = confirmService.confirmInTx(txJdbc, self, actor, tenantId, cmd, confirmReqDigest, p -> {}, false);
            resultHoldId = cr.holdId();
            resultApptId = cr.appointmentId();
            resultRef = "appointment:" + resultApptId;
        }

        // Step D (§9.6 & §11): Conditional one-time grant consumption + original auth_session + terminal fence/lease check!
        // Affected rows != 1 throws and ROLLS BACK THE ENTIRE TB TRANSACTION!
        // Note: business_attempts was ALREADY persistently reserved pre-TB (§1.3), so verify <= 3 here without double-incrementing.
        int consumed = txJdbc.update("""
            UPDATE agent_booking_action a
            SET status = 'CONSUMED',
                consumed_at = clock_timestamp(),
                result_ref = ?,
                updated_at = clock_timestamp()
            FROM agent_run_job j, agent_run r, auth_session s
            WHERE a.tenant_id = ? AND a.run_id = ? AND a.action_id = ?
              AND a.status = 'AUTHORIZED'
              AND a.business_attempts <= 3
              AND a.expires_at > clock_timestamp()
              AND s.tenant_id = a.tenant_id AND s.principal_id = a.principal_id
              AND s.session_ref = a.auth_session_ref
              AND s.revoked_at IS NULL AND s.expires_at > clock_timestamp()
              AND j.tenant_id = a.tenant_id AND j.run_id = a.run_id
              AND j.state = 'LEASED' AND j.owner = ? AND j.fence = ? AND j.lease_until > clock_timestamp()
              AND r.tenant_id = a.tenant_id AND r.id = a.run_id
              AND r.run_kind = 'BOOKING_EXECUTION' AND r.booking_stage = ?
            """,
            resultRef, tenantId, execRunId, action.actionId(),
            workerId, expectedFence, run.bookingStage().name());

        if (consumed != 1) {
            throw new BookingAgentException(409, "FENCE_OR_GRANT_LOST",
                "Terminal TB fence/auth_session/grant consumption check failed (affected=" + consumed + "); rolling back TB");
        }

        cb.onStage(ExecFaultPoint.BEFORE_TB_COMMIT);

        return new TbOutcome(action.actionId(), targetType, action.bookingKey(),
            resultHoldId, resultApptId, targetType == ActionType.CONFIRM ? "BOOKED" : "HOLD_ACTIVE", false, false);
    }

    private StepExecutionResult executeT2InTx(
        JdbcTemplate txJdbc, Self self, UUID tenantId, UUID execRunId,
        String workerId, long expectedFence, TbOutcome tb, ExecFaultHook cb
    ) {
        Instant dbNow = dbNow(txJdbc);

        JobRow job = lockJob(txJdbc, tenantId, execRunId);
        ExecRunRow run = loadExecRunForPatient(txJdbc, tenantId, self, execRunId, true);

        if (!"LEASED".equals(job.state()) || !workerId.equals(job.owner())
            || job.fence() != expectedFence || job.leaseUntil() == null || !dbNow.isBefore(job.leaseUntil())) {
            throw new BookingAgentException(409, "STALE_WORKER_FENCE_T2",
                "Worker lost lease/fence before T2 commit");
        }

        lockToolByActionId(txJdbc, tenantId, execRunId, tb.actionId());
        ActionRow action = lockAction(txJdbc, tenantId, execRunId, tb.actionId());

        if (tb.externalConfirmed()) {
            long nextStageVer = run.stageVersion() + 1;
            long nextSeq = run.headSeq() + 1;
            String prevDigest = loadCheckpointDigest(txJdbc, tenantId, execRunId, run.checkpointSeq());

            String payload = toJson(Map.of(
                "externalConfirmed", true,
                "holdId", tb.holdId().toString(),
                "appointmentId", tb.appointmentId().toString()));
            String resDigest = IdentityService.digest("T2_EXT:" + payload);
            txJdbc.update("""
                UPDATE agent_tool_execution
                SET status = 'STALE', fence = ?, result_ref = ?, result_digest = ?, result_payload = ?::jsonb,
                    updated_at = clock_timestamp()
                WHERE tenant_id = ? AND run_id = ? AND action_id = ?
                """, expectedFence, "external_appointment:" + tb.appointmentId(), resDigest, payload,
                tenantId, execRunId, tb.actionId());

            txJdbc.update("""
                UPDATE agent_run
                SET phase = 'BOOKED', booking_stage = 'BOOKED',
                    booked_appointment_id = ?, outcome_code = 'BOOKED_EXTERNAL_CONFIRMED',
                    stage_version = ?, run_version = run_version + 1,
                    head_seq = ?, checkpoint_seq = ?, updated_at = clock_timestamp()
                WHERE tenant_id = ? AND id = ?
                """, tb.appointmentId(), nextStageVer, nextSeq, nextSeq, tenantId, execRunId);

            InitialCkptRef initRef = loadSourceRefFromCheckpoint(txJdbc, tenantId, execRunId);
            Map<String, Object> ckpt = new LinkedHashMap<>();
            ckpt.put("stage", BookingStage.BOOKED.name());
            ckpt.put("stageVersion", nextStageVer);
            ckpt.put("sourceRunId", run.sourceRunId().toString());
            ckpt.put("irVersion", initRef.sourceRef().irVersion());
            ckpt.put("irDigest", initRef.sourceRef().irDigest());
            ckpt.put("policyDigest", initRef.sourceRef().policyDigest());
            ckpt.put("bookedAppointmentId", tb.appointmentId().toString());
            ckpt.put("outcomeCode", "BOOKED_EXTERNAL_CONFIRMED");
            appendEventAndCheckpointInTx(txJdbc, tenantId, execRunId, nextSeq, "EXTERNAL_CONFIRM_RECONCILED",
                null, null, "external_appointment:" + tb.appointmentId(), ckpt, prevDigest);

            cb.onStage(ExecFaultPoint.BEFORE_T2_FINAL_COMMIT);
            finalizeJobWithTerminalFenceInTx(txJdbc, tenantId, execRunId, workerId, expectedFence, "DONE");

            return new StepExecutionResult(execRunId, BookingStage.BOOKED, "BOOKED",
                tb.actionType(), tb.bookingKey(), tb.holdId(), tb.appointmentId(),
                "BOOKED_EXTERNAL_CONFIRMED", true);
        }

        if (!"CONSUMED".equals(action.status())) {
            throw new BookingAgentException(409, "T2_ACTION_NOT_CONSUMED",
                "Cannot commit T2 without CONSUMED agent_booking_action: " + action.status());
        }

        long nextStageVer = run.stageVersion() + 1;
        long nextSeq = run.headSeq() + 1;
        String prevDigest = loadCheckpointDigest(txJdbc, tenantId, execRunId, run.checkpointSeq());
        InitialCkptRef initRef = loadSourceRefFromCheckpoint(txJdbc, tenantId, execRunId);

        if (tb.actionType() == ActionType.CREATE_HOLD) {
            HoldReceiptRow hr = queryHoldReceiptInTx(txJdbc, tenantId, self.principalId(), action.bookingKey())
                .orElseThrow(() -> new BookingAgentException(409, "T2_RECEIPT_MISSING", "CREATE_HOLD operation_receipt missing in T2"));
            auditHoldReceiptInTx(txJdbc, tenantId, self, run, action, hr);
            HoldDbRow hold = loadHoldForPatient(txJdbc, tenantId, self, hr.holdId(), false);

            BookingStage nextStage;
            String nextPhase;
            String outcomeCode;
            String nextJobState;
            UUID bookedApptId = null;

            if ("HELD".equals(hold.state()) && dbNow.isBefore(hold.expiresAt())) {
                nextStage = BookingStage.WAIT_CONFIRM_AUTH;
                nextPhase = "WAITING_USER";
                outcomeCode = "HOLD_ACTIVE";
                nextJobState = "PARKED";
            } else if ("CONFIRMED".equals(hold.state())) {
                Optional<ExternalConfirmRow> ext = queryExternalConfirmedAppointmentInTx(txJdbc, tenantId, self.patientId(), run.orderId(), hold.holdId());
                bookedApptId = ext.map(ExternalConfirmRow::appointmentId).orElse(null);
                nextStage = BookingStage.BOOKED;
                nextPhase = "BOOKED";
                outcomeCode = "BOOKED_EXTERNAL_CONFIRMED";
                nextJobState = "DONE";
            } else {
                nextStage = BookingStage.EXPIRED;
                nextPhase = "EXPIRED";
                outcomeCode = "HOLD_" + hold.state();
                nextJobState = "DONE";
            }

            String payload = toJson(Map.of(
                "holdId", hold.holdId().toString(),
                "holdState", hold.state(),
                "holdVersion", hold.version(),
                "holdExpiresAt", hold.expiresAt().toString(),
                "bookingKey", action.bookingKey().toString()));
            String resDigest = IdentityService.digest("T2_HOLD:" + payload);

            txJdbc.update("""
                UPDATE agent_tool_execution
                SET status = 'VERIFIED', fence = ?, result_ref = ?, result_digest = ?, result_payload = ?::jsonb,
                    updated_at = clock_timestamp()
                WHERE tenant_id = ? AND run_id = ? AND action_id = ?
                """, expectedFence, "hold:" + hold.holdId(), resDigest, payload,
                tenantId, execRunId, action.actionId());

            txJdbc.update("""
                UPDATE agent_run
                SET phase = ?, booking_stage = ?, active_hold_id = ?, booked_appointment_id = COALESCE(?, booked_appointment_id),
                    outcome_code = ?, stage_version = ?, run_version = run_version + 1,
                    head_seq = ?, checkpoint_seq = ?, updated_at = clock_timestamp()
                WHERE tenant_id = ? AND id = ?
                """, nextPhase, nextStage.name(), hold.holdId(), bookedApptId,
                outcomeCode, nextStageVer, nextSeq, nextSeq, tenantId, execRunId);

            Map<String, Object> ckpt = new LinkedHashMap<>();
            ckpt.put("stage", nextStage.name());
            ckpt.put("stageVersion", nextStageVer);
            ckpt.put("sourceRunId", run.sourceRunId().toString());
            ckpt.put("irVersion", initRef.sourceRef().irVersion());
            ckpt.put("irDigest", initRef.sourceRef().irDigest());
            ckpt.put("policyDigest", initRef.sourceRef().policyDigest());
            ckpt.put("activeHoldId", hold.holdId().toString());
            ckpt.put("holdState", hold.state());
            appendEventAndCheckpointInTx(txJdbc, tenantId, execRunId, nextSeq, "HOLD_VERIFIED",
                null, null, "hold:" + hold.holdId(), ckpt, prevDigest);

            cb.onStage(ExecFaultPoint.BEFORE_T2_FINAL_COMMIT);
            finalizeJobWithTerminalFenceInTx(txJdbc, tenantId, execRunId, workerId, expectedFence, nextJobState);

            return new StepExecutionResult(execRunId, nextStage, nextPhase,
                ActionType.CREATE_HOLD, action.bookingKey(), hold.holdId(), bookedApptId,
                outcomeCode, tb.recoveredFromReceipt());
        } else {
            ConfirmReceiptRow cr = queryConfirmReceiptInTx(txJdbc, tenantId, self.principalId(), action.bookingKey())
                .orElseThrow(() -> new BookingAgentException(409, "T2_RECEIPT_MISSING", "CONFIRM operation_receipt missing in T2"));
            int taskCount = auditConfirmReceiptInTx(txJdbc, tenantId, self, run, action, cr);

            String payload = toJson(Map.of(
                "appointmentId", cr.appointmentId().toString(),
                "holdId", cr.holdId().toString(),
                "appointmentStatus", cr.appointmentStatus(),
                "taskCount", taskCount,
                "bookingKey", action.bookingKey().toString()));
            String resDigest = IdentityService.digest("T2_CONFIRM:" + payload);

            txJdbc.update("""
                UPDATE agent_tool_execution
                SET status = 'VERIFIED', fence = ?, result_ref = ?, result_digest = ?, result_payload = ?::jsonb,
                    updated_at = clock_timestamp()
                WHERE tenant_id = ? AND run_id = ? AND action_id = ?
                """, expectedFence, "appointment:" + cr.appointmentId(), resDigest, payload,
                tenantId, execRunId, action.actionId());

            txJdbc.update("""
                UPDATE agent_run
                SET phase = 'BOOKED', booking_stage = 'BOOKED',
                    booked_appointment_id = ?, outcome_code = 'BOOKED',
                    stage_version = ?, run_version = run_version + 1,
                    head_seq = ?, checkpoint_seq = ?, updated_at = clock_timestamp()
                WHERE tenant_id = ? AND id = ?
                """, cr.appointmentId(), nextStageVer, nextSeq, nextSeq, tenantId, execRunId);

            Map<String, Object> ckpt = new LinkedHashMap<>();
            ckpt.put("stage", BookingStage.BOOKED.name());
            ckpt.put("stageVersion", nextStageVer);
            ckpt.put("sourceRunId", run.sourceRunId().toString());
            ckpt.put("irVersion", initRef.sourceRef().irVersion());
            ckpt.put("irDigest", initRef.sourceRef().irDigest());
            ckpt.put("policyDigest", initRef.sourceRef().policyDigest());
            ckpt.put("bookedAppointmentId", cr.appointmentId().toString());
            ckpt.put("taskCount", taskCount);
            appendEventAndCheckpointInTx(txJdbc, tenantId, execRunId, nextSeq, "CONFIRM_VERIFIED",
                null, null, "appointment:" + cr.appointmentId(), ckpt, prevDigest);

            cb.onStage(ExecFaultPoint.BEFORE_T2_FINAL_COMMIT);
            finalizeJobWithTerminalFenceInTx(txJdbc, tenantId, execRunId, workerId, expectedFence, "DONE");

            return new StepExecutionResult(execRunId, BookingStage.BOOKED, "BOOKED",
                ActionType.CONFIRM, action.bookingKey(), cr.holdId(), cr.appointmentId(),
                "BOOKED", tb.recoveredFromReceipt());
        }
    }

    /**
     * §11: Terminal lease/fence/owner check at the very last DML of every protected write transaction.
     * Even when no new worker has taken over yet, natural lease expiry rolls back the entire tx!
     */
    private static void finalizeJobWithTerminalFenceInTx(
        JdbcTemplate txJdbc, UUID tenantId, UUID execRunId, String workerId, long expectedFence, String targetState
    ) {
        int updated = txJdbc.update("""
            UPDATE agent_run_job
            SET state = ?, owner = NULL, lease_until = NULL, updated_at = clock_timestamp()
            WHERE tenant_id = ? AND run_id = ?
              AND state = 'LEASED' AND owner = ? AND fence = ?
              AND lease_until > clock_timestamp()
            """, targetState, tenantId, execRunId, workerId, expectedFence);
        if (updated != 1) {
            throw new BookingAgentException(409, "LEASE_EXPIRED_AT_COMMIT",
                "Terminal lease/fence check failed on agent_run_job update (affected=" + updated + "); rolling back");
        }
    }

    // =========================================================================
    // 5. UNKNOWN RESULT RECONCILIATION (§5, r2 §10–§11)
    // =========================================================================

    public StepExecutionResult reconcileRun(
        Actor actor, UUID tenantId, UUID execRunId, String workerId, Duration leaseDuration
    ) {
        requireNonNull(actor, "actor");
        requireNonNull(tenantId, "tenantId");
        requireNonNull(execRunId, "execRunId");
        requireNonBlank(workerId, "workerId");
        if (!actor.tenantId().equals(tenantId)) {
            throw new BookingAgentException(404, "OUT_OF_SCOPE", "cross-tenant reconcileRun rejected");
        }

        ExecutionStatusView current = getExecutionStatus(actor, tenantId, execRunId);
        if (current.bookingStage() == BookingStage.BOOKED
            || current.bookingStage() == BookingStage.WAIT_CONFIRM_AUTH
            || current.bookingStage() == BookingStage.CANCELLED
            || current.bookingStage() == BookingStage.REJECTED
            || current.bookingStage() == BookingStage.EXPIRED) {
            return new StepExecutionResult(execRunId, current.bookingStage(), current.phase(),
                null, null, current.activeHoldId(), current.bookedAppointmentId(),
                current.outcomeCode(), true);
        }

        Optional<ClaimedLease> leaseOpt = claimJob(tenantId, execRunId, workerId, leaseDuration);
        if (leaseOpt.isEmpty()) {
            throw new BookingAgentException(409, "RECONCILE_LEASE_BUSY",
                "Another active worker still holds an unexpired lease on run " + execRunId);
        }
        ClaimedLease lease = leaseOpt.get();

        try {
            return executeWriteWithLease(actor, tenantId, execRunId, lease.workerId(), lease.fence(), p -> {});
        } catch (BookingAgentException bae) {
            if ("GRANT_EXPIRED".equals(bae.code()) || "HOLD_NOT_CONFIRMABLE".equals(bae.code())) {
                return markUncommittedExpiredInTx(actor, tenantId, execRunId, lease.workerId(), lease.fence(), bae.code());
            }
            throw bae;
        }
    }

    private StepExecutionResult markUncommittedExpiredInTx(
        Actor actor, UUID tenantId, UUID execRunId, String workerId, long fence, String reason
    ) {
        return identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
            JdbcTemplate txJdbc = ctx.jdbc();
            Self self = ctx.identity();
            JobRow job = lockJob(txJdbc, tenantId, execRunId);
            ExecRunRow run = loadExecRunForPatient(txJdbc, tenantId, self, execRunId, true);
            if (!"LEASED".equals(job.state()) || !workerId.equals(job.owner()) || job.fence() != fence) {
                throw new BookingAgentException(409, "STALE_WORKER_FENCE", "Lost fence while marking EXPIRED");
            }
            ActionType type = run.bookingStage() == BookingStage.CONFIRM_INTENT ? ActionType.CONFIRM : ActionType.CREATE_HOLD;
            ToolRow tool = lockLatestToolForType(txJdbc, tenantId, execRunId, type);
            txJdbc.update("""
                UPDATE agent_booking_action SET status = 'EXPIRED', updated_at = clock_timestamp()
                WHERE tenant_id = ? AND run_id = ? AND action_id = ? AND status = 'AUTHORIZED'
                """, tenantId, execRunId, tool.actionId());
            txJdbc.update("""
                UPDATE agent_tool_execution SET status = 'STALE', fence = ?, updated_at = clock_timestamp()
                WHERE tenant_id = ? AND run_id = ? AND action_id = ? AND status = 'INTENT'
                """, fence, tenantId, execRunId, tool.actionId());

            long nextStageVer = run.stageVersion() + 1;
            long nextSeq = run.headSeq() + 1;
            String prevDigest = loadCheckpointDigest(txJdbc, tenantId, execRunId, run.checkpointSeq());
            InitialCkptRef initRef = loadSourceRefFromCheckpoint(txJdbc, tenantId, execRunId);

            txJdbc.update("""
                UPDATE agent_run
                SET phase = 'EXPIRED', booking_stage = 'EXPIRED', outcome_code = ?,
                    stage_version = ?, run_version = run_version + 1,
                    head_seq = ?, checkpoint_seq = ?, updated_at = clock_timestamp()
                WHERE tenant_id = ? AND id = ?
                """, reason, nextStageVer, nextSeq, nextSeq, tenantId, execRunId);

            Map<String, Object> ckpt = new LinkedHashMap<>();
            ckpt.put("stage", BookingStage.EXPIRED.name());
            ckpt.put("stageVersion", nextStageVer);
            ckpt.put("sourceRunId", run.sourceRunId().toString());
            ckpt.put("irVersion", initRef.sourceRef().irVersion());
            ckpt.put("irDigest", initRef.sourceRef().irDigest());
            ckpt.put("policyDigest", initRef.sourceRef().policyDigest());
            ckpt.put("reason", reason);
            appendEventAndCheckpointInTx(txJdbc, tenantId, execRunId, nextSeq, "GRANT_EXPIRED",
                null, null, reason, ckpt, prevDigest);

            finalizeJobWithTerminalFenceInTx(txJdbc, tenantId, execRunId, workerId, fence, "DONE");

            return new StepExecutionResult(execRunId, BookingStage.EXPIRED, "EXPIRED",
                type, tool.bookingKey(), run.activeHoldId(), null, reason, false);
        });
    }

    private StepExecutionResult markCooldownRejected(
        Actor actor, UUID tenantId, UUID execRunId, String workerId, long fence, Instant retryAt
    ) {
        String reason="HOLD_COOLDOWN";
        return identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
            JdbcTemplate txJdbc = ctx.jdbc();
            Self self = ctx.identity();
            JobRow job = lockJob(txJdbc, tenantId, execRunId);
            ExecRunRow run = loadExecRunForPatient(txJdbc, tenantId, self, execRunId, true);
            if (!"LEASED".equals(job.state()) || !workerId.equals(job.owner()) || job.fence() != fence) {
                throw new BookingAgentException(409, "STALE_WORKER_FENCE", "Lost fence while marking EXPIRED");
            }
            ActionType type = run.bookingStage() == BookingStage.CONFIRM_INTENT ? ActionType.CONFIRM : ActionType.CREATE_HOLD;
            ToolRow tool = lockLatestToolForType(txJdbc, tenantId, execRunId, type);
            ActionRow action=lockAction(txJdbc,tenantId,execRunId,tool.actionId());
            if(queryHoldReceiptInTx(txJdbc,tenantId,self.principalId(),action.bookingKey()).isPresent())
                throw new BookingAgentException(409,"RESULT_REQUIRES_RECONCILE","Authoritative result appeared; recover original receipt");
            String payload=toJson(Map.of("code",reason,"retryAt",retryAt.toString(),"assistance","OFFLINE_SERVICE_DESK"));
            txJdbc.update("UPDATE agent_tool_execution SET result_payload=?::jsonb,result_digest=?,result_ref=? WHERE tenant_id=? AND run_id=? AND action_id=?",payload,IdentityService.digest(payload),reason,tenantId,execRunId,tool.actionId());
            txJdbc.update("""
                UPDATE agent_booking_action SET status = 'REJECTED', updated_at = clock_timestamp()
                WHERE tenant_id = ? AND run_id = ? AND action_id = ? AND status = 'AUTHORIZED'
                """, tenantId, execRunId, tool.actionId());
            txJdbc.update("""
                UPDATE agent_tool_execution SET status = 'STALE', fence = ?, updated_at = clock_timestamp()
                WHERE tenant_id = ? AND run_id = ? AND action_id = ? AND status = 'INTENT'
                """, fence, tenantId, execRunId, tool.actionId());

            long nextStageVer = run.stageVersion() + 1;
            long nextSeq = run.headSeq() + 1;
            String prevDigest = loadCheckpointDigest(txJdbc, tenantId, execRunId, run.checkpointSeq());
            InitialCkptRef initRef = loadSourceRefFromCheckpoint(txJdbc, tenantId, execRunId);

            txJdbc.update("""
                UPDATE agent_run
                SET phase = 'REJECTED', booking_stage = 'REJECTED', outcome_code = ?,
                    stage_version = ?, run_version = run_version + 1,
                    head_seq = ?, checkpoint_seq = ?, updated_at = clock_timestamp()
                WHERE tenant_id = ? AND id = ?
                """, reason, nextStageVer, nextSeq, nextSeq, tenantId, execRunId);

            Map<String, Object> ckpt = new LinkedHashMap<>();
            ckpt.put("stage", BookingStage.REJECTED.name());
            ckpt.put("stageVersion", nextStageVer);
            ckpt.put("sourceRunId", run.sourceRunId().toString());
            ckpt.put("irVersion", initRef.sourceRef().irVersion());
            ckpt.put("irDigest", initRef.sourceRef().irDigest());
            ckpt.put("policyDigest", initRef.sourceRef().policyDigest());
            ckpt.put("reason", reason);
            ckpt.put("retryAt",retryAt.toString());
            ckpt.put("assistance","OFFLINE_SERVICE_DESK");
            appendEventAndCheckpointInTx(txJdbc, tenantId, execRunId, nextSeq, "HOLD_COOLDOWN",
                null, null, reason, ckpt, prevDigest);

            finalizeJobWithTerminalFenceInTx(txJdbc, tenantId, execRunId, workerId, fence, "DONE");

            return new StepExecutionResult(execRunId, BookingStage.REJECTED, "REJECTED",
                type, tool.bookingKey(), run.activeHoldId(), null, reason, false);
        });
    }

    // =========================================================================
    // 6. REJECT & CANCEL (NEVER CANCELS BOOKED; RELEASES OWN ACTIVE HOLD VIA REVOKED) (§5)
    // =========================================================================

    public CancelExecutionResult rejectAuthorization(Actor actor, UUID tenantId, UUID execRunId, String commandId) {
        return cancelOrRejectInternal(actor, tenantId, execRunId, commandId, true);
    }

    public CancelExecutionResult cancelExecutionRun(Actor actor, UUID tenantId, UUID execRunId, String commandId) {
        return cancelOrRejectInternal(actor, tenantId, execRunId, commandId, false);
    }

    private CancelExecutionResult cancelOrRejectInternal(
        Actor actor, UUID tenantId, UUID execRunId, String commandId, boolean isReject
    ) {
        requireNonNull(actor, "actor");
        requireNonNull(tenantId, "tenantId");
        requireNonNull(execRunId, "execRunId");
        requireNonBlank(commandId, "commandId");
        if (!actor.tenantId().equals(tenantId)) {
            throw new BookingAgentException(404, "OUT_OF_SCOPE", "cross-tenant cancel/reject rejected");
        }

        try {
            return identity.withPatientHoldTransaction(actor, tenantId, ctx -> cancelExecutionRunInTx(actor, tenantId, execRunId, commandId, isReject, ctx));
        } catch (IdentityService.Denied d) {
            throw new BookingAgentException(403, "UNAUTHORIZED", d.getMessage(), d);
        } catch (IdentityService.ClockUncertain cu) {
            throw new BookingAgentException(503, "CLOCK_UNCERTAIN", cu.getMessage(), cu);
        }
    }

    // =========================================================================
    // 7. PURE READ-ONLY STATUS VIEW (GET HAS ZERO SIDE EFFECTS) (§2 & r2 §10)
    // =========================================================================

    public ExecutionStatusView getExecutionStatus(Actor actor, UUID tenantId, UUID execRunId) {
        requireNonNull(actor, "actor");
        requireNonNull(tenantId, "tenantId");
        requireNonNull(execRunId, "execRunId");
        if (!actor.tenantId().equals(tenantId)) {
            throw new BookingAgentException(404, "OUT_OF_SCOPE", "cross-tenant getExecutionStatus rejected");
        }

        Self self = requirePatientSelf(actor, tenantId);
        return shortTx.execute(status -> {
            JdbcTemplate txJdbc = jdbc;
            Instant dbNow = dbNow(txJdbc);

            ExecRunRow run = loadExecRunForPatient(txJdbc, tenantId, self, execRunId, false);
            String holdState = null;
            Instant holdExp = null;
            Boolean confirmable = null;
            Boolean expPending = null;
            if (run.activeHoldId() != null) {
                HoldDbRow h = loadHoldForPatient(txJdbc, tenantId, self, run.activeHoldId(), false);
                holdState = h.state();
                holdExp = h.expiresAt();
                confirmable = "HELD".equals(h.state()) && dbNow.isBefore(h.expiresAt());
                expPending = "HELD".equals(h.state()) && !dbNow.isBefore(h.expiresAt());
            }

            String apptStatus = null;
            int taskCount = 0;
            if (run.bookedAppointmentId() != null && run.activeHoldId() != null) {
                var apptRows = txJdbc.query("""
                    SELECT status FROM appointment
                    WHERE tenant_id = ? AND id = ? AND patient_id = ? AND order_id = ?
                    """, (rs, n) -> rs.getString(1), tenantId, run.bookedAppointmentId(), self.patientId(), run.orderId());
                if (!apptRows.isEmpty()) {
                    apptStatus = apptRows.getFirst();
                    taskCount = verifyAppointmentTaskMultisetInTx(txJdbc, tenantId, self.patientId(), run.activeHoldId(), run.bookedAppointmentId());
                }
            }

            String summary = switch (run.bookingStage()) {
                case PREPARING -> "正在准备正式可选方案";
                case WAIT_HOLD_AUTH -> "正式可选方案已就绪，尚未预占或预约，请明确选择并授权预占";
                case HOLD_INTENT -> "预占请求核实中，尚未确认结果";
                case WAIT_CONFIRM_AUTH -> Boolean.TRUE.equals(confirmable)
                    ? "已创建临时预占，尚未正式预约，有效期至 " + holdExp
                    : "临时预占已过期或不可确认，未生成正式预约";
                case CONFIRM_INTENT, RECONCILING -> "正式预约确认结果核实中，请等待回执对账";
                case BOOKED -> (apptStatus != null && taskCount > 0)
                    ? ("BOOKED_EXTERNAL_CONFIRMED".equals(run.outcomeCode())
                        ? "已通过外部入口确认正式预约（状态=" + apptStatus + "，任务数=" + taskCount + "）"
                        : "已确认正式预约（状态=" + apptStatus + "，任务数=" + taskCount + "）")
                    : "预约状态待核实";
                case EXPIRED -> "授权或临时预占已过期";
                case REJECTED -> "患者已拒绝授权";
                case STALE -> "方案或约束已过期，请重新准备";
                case CANCELLED -> "预约执行已取消";
                case FAILED -> "预约执行失败";
            };

            return new ExecutionStatusView(
                execRunId, run.sourceRunId(), run.orderId(), run.orderRevision(),
                run.phase(), run.bookingStage(), run.stageVersion(), run.outcomeCode(),
                run.preparedGroupId(), run.activeHoldId(), holdState, holdExp,
                confirmable, expPending, run.bookedAppointmentId(), apptStatus, taskCount, summary);
        });
    }

    // =========================================================================
    // §10 Shared Authoritative Receipt & Bidirectional Multiset Auditors
    // =========================================================================

    private void auditHoldReceiptInTx(
        JdbcTemplate txJdbc, UUID tenantId, Self self, ExecRunRow run, ActionRow action, HoldReceiptRow hr
    ) {
        if (!"CONSUMED".equals(action.status())) {
            throw new BookingAgentException(409, "RECEIPT_WITHOUT_CONSUMPTION_UNKNOWN",
                "Found CREATE_HOLD receipt while booking action is not CONSUMED (status=" + action.status() + ")");
        }
        if (!run.orderId().equals(hr.orderId()) || run.orderRevision() != hr.orderRevision()
            || !Objects.equals(action.planId(), hr.planId())) {
            throw new BookingAgentException(409, "RECEIPT_OBJECT_MISMATCH_UNKNOWN",
                "CREATE_HOLD receipt points to wrong order/revision/plan");
        }
        String expectedV2 = CanonicalHoldPlan.requestDigest(tenantId, self.principalId(), action.planId(), hr.planDigest());
        String expectedV1 = CanonicalHoldPlan.requestDigestV1(tenantId, self.principalId(), action.planId(), hr.planDigest());
        if (!expectedV2.equals(hr.requestDigest()) && !expectedV1.equals(hr.requestDigest())) {
            throw new BookingAgentException(409, "RECEIPT_DIGEST_MISMATCH_UNKNOWN",
                "CREATE_HOLD operation_receipt.request_digest mismatch");
        }
        // Verify hold_item multiset matches frozen schedule_plan items (bidirectional!)
        Set<UUID> planItems = extractPlanItemIds(txJdbc, tenantId, action.planId());
        List<UUID> holdItems = txJdbc.query("""
            SELECT item_id FROM hold_item
            WHERE tenant_id = ? AND hold_id = ? AND order_id = ?
            """, (rs, n) -> rs.getObject(1, UUID.class), tenantId, hr.holdId(), run.orderId());
        if (planItems.isEmpty() || holdItems.size() != planItems.size() || !new HashSet<>(holdItems).equals(planItems)) {
            throw new BookingAgentException(409, "HOLD_ITEM_MULTISET_MISMATCH_UNKNOWN",
                "hold_item multiset does not match frozen schedule_plan items");
        }
    }

    private int auditConfirmReceiptInTx(
        JdbcTemplate txJdbc, UUID tenantId, Self self, ExecRunRow run, ActionRow action, ConfirmReceiptRow cr
    ) {
        if (!"CONSUMED".equals(action.status())) {
            throw new BookingAgentException(409, "RECEIPT_WITHOUT_CONSUMPTION_UNKNOWN",
                "Found CONFIRM receipt while booking action is not CONSUMED (status=" + action.status() + ")");
        }
        if (!Objects.equals(action.holdId(), cr.holdId())
            || !run.orderId().equals(cr.orderId()) || run.orderRevision() != cr.orderRevision()) {
            throw new BookingAgentException(409, "RECEIPT_OBJECT_MISMATCH_UNKNOWN",
                "CONFIRM receipt points to wrong hold/order/revision");
        }
        long expHoldVer = action.expectedHoldVersion() != null ? action.expectedHoldVersion() : 1L;
        String expectedDigest = CanonicalHoldPlan.operationRequestDigest(
            tenantId, self.principalId(), "CONFIRM", action.holdId(), expHoldVer, cr.planDigest());
        if (!expectedDigest.equals(cr.requestDigest())) {
            throw new BookingAgentException(409, "RECEIPT_DIGEST_MISMATCH_UNKNOWN",
                "CONFIRM operation_receipt.request_digest mismatch against frozen expected_hold_version=" + expHoldVer);
        }
        int taskCount = verifyAppointmentTaskMultisetInTx(txJdbc, tenantId, self.patientId(), cr.holdId(), cr.appointmentId());
        if (taskCount <= 0) {
            throw new BookingAgentException(409, "TASK_MULTISET_MISMATCH_UNKNOWN",
                "exam_task item multiset does not match hold_item multiset");
        }
        return taskCount;
    }

    /** Bidirectional EXCEPT ALL check between hold_item(item_id) and exam_task(item_id). */
    private int verifyAppointmentTaskMultisetInTx(
        JdbcTemplate txJdbc, UUID tenantId, UUID patientId, UUID holdId, UUID appointmentId
    ) {
        Integer diff = txJdbc.queryForObject("""
            SELECT (
                SELECT count(*) FROM (
                    SELECT item_id FROM hold_item WHERE tenant_id = ? AND hold_id = ?
                    EXCEPT ALL
                    SELECT t.item_id FROM exam_task t
                    JOIN appointment a ON (a.tenant_id, a.id) = (t.tenant_id, t.appointment_id)
                    WHERE t.tenant_id = ? AND t.appointment_id = ? AND a.patient_id = ? AND t.hold_id = ?
                ) d1
            ) + (
                SELECT count(*) FROM (
                    SELECT t.item_id FROM exam_task t
                    JOIN appointment a ON (a.tenant_id, a.id) = (t.tenant_id, t.appointment_id)
                    WHERE t.tenant_id = ? AND t.appointment_id = ? AND a.patient_id = ? AND t.hold_id = ?
                    EXCEPT ALL
                    SELECT item_id FROM hold_item WHERE tenant_id = ? AND hold_id = ?
                ) d2
            )
            """, Integer.class,
            tenantId, holdId, tenantId, appointmentId, patientId, holdId,
            tenantId, appointmentId, patientId, holdId, tenantId, holdId);
        if (diff == null || diff != 0) return -1;
        Integer count = txJdbc.queryForObject(
            "SELECT count(*) FROM exam_task WHERE tenant_id = ? AND appointment_id = ? AND hold_id = ?",
            Integer.class, tenantId, appointmentId, holdId);
        return count == null ? 0 : count;
    }

    private Set<UUID> extractPlanItemIds(JdbcTemplate txJdbc, UUID tenantId, UUID planId) {
        String cpJson = txJdbc.queryForObject(
            "SELECT canonical_plan::text FROM schedule_plan WHERE tenant_id = ? AND id = ?",
            String.class, tenantId, planId);
        Set<UUID> ids = new LinkedHashSet<>();
        try {
            JsonNode items = MAPPER.readTree(cpJson).path("items");
            if (items.isArray()) {
                for (JsonNode it : items) {
                    String idStr = it.path("itemId").asText("");
                    if (!idStr.isBlank()) ids.add(UUID.fromString(idStr));
                }
            }
        } catch (Exception ignored) {}
        return ids;
    }

    // =========================================================================
    // Internal Helpers & Records
    // =========================================================================

    private record AuthSessionInfo(UUID sessionRef, Instant expiresAt) {}
    private record InitialCkptRef(SourceReadOnlyRef sourceRef, String zoneId) {}

    private record ExecRunRow(
        UUID runId, UUID sessionId, UUID sourceRunId, UUID orderId, long orderRevision,
        String phase, BookingStage bookingStage, long stageVersion, long headSeq, long checkpointSeq,
        UUID preparedGroupId, String preparedPlansDigest, UUID activeHoldId, UUID bookedAppointmentId, String outcomeCode
    ) {}

    private record JobRow(String state, String owner, long fence, Instant leaseUntil, int attempt) {}
    private record ToolRow(String actionId, String operationKey, String toolName, String status, long fence, UUID bookingKey) {}

    private record ActionRow(
        String actionId, long stageVersion, ActionType actionType, String commandId, String requestDigest,
        UUID planId, UUID holdId, String bindingDigest, String viewDigest, Instant expiresAt,
        String status, String operationKey, UUID bookingKey, String resultRef,
        UUID authSessionRef, Instant authSessionExpiresAt, Long expectedHoldVersion, int businessAttempts
    ) {}

    private record PlanRow(
        UUID planId, UUID groupId, int rank, String planDigest, String canonicalPlanJson,
        String snapshotDigest, String domainId, Instant expiresAt, String state, String purpose
    ) {}

    private record HoldDbRow(
        UUID holdId, UUID planId, String planDigest, String canonicalPlanJson,
        String state, long version, Instant createdAt, Instant expiresAt
    ) {}

    private record HoldReceiptRow(UUID holdId, UUID orderId, long orderRevision, UUID planId, String planDigest,
                                  String requestDigest, String state, long version) {}
    private record ConfirmReceiptRow(UUID appointmentId, UUID holdId, UUID orderId, long orderRevision,
                                     String planDigest, String requestDigest, String appointmentStatus) {}
    private record ExternalConfirmRow(UUID appointmentId, String status) {}

    private record TbOutcome(
        String actionId, ActionType actionType, UUID bookingKey,
        UUID holdId, UUID appointmentId, String outcomeCode,
        boolean recoveredFromReceipt, boolean externalConfirmed
    ) {}

    private VerifiedTrialReadySource verifySourceReadOnlyRun(JdbcTemplate qJdbc, UUID tenantId, Self self, UUID sourceRunId) {
        try {
            return roRuntime.verifyTrialReadySourceInTx(qJdbc, tenantId, self.principalId(), self.patientId(), sourceRunId);
        } catch (RuntimeExceptionEx rex) {
            throw new BookingAgentException(rex.status(), rex.code(), rex.getMessage(), rex);
        }
    }

    private AuthSessionInfo loadActiveAuthSessionInTx(JdbcTemplate txJdbc, UUID tenantId, Actor actor) {
        var rows = txJdbc.query("""
            SELECT session_ref, expires_at
            FROM auth_session
            WHERE tenant_id = ? AND principal_id = ? AND token_hash = ?
              AND revoked_at IS NULL AND expires_at > clock_timestamp()
            """, (rs, n) -> new AuthSessionInfo(
                rs.getObject("session_ref", UUID.class),
                CanonicalHoldPlan.truncateToMicros(rs.getObject("expires_at", OffsetDateTime.class).toInstant())),
            tenantId, actor.id(), actor.sessionHash());
        if (rows.isEmpty()) {
            throw new BookingAgentException(403, "AUTH_SESSION_INVALID", "Current login session is revoked or expired");
        }
        return rows.getFirst();
    }

    private boolean isOriginalAuthSessionActiveInTx(JdbcTemplate txJdbc, UUID tenantId, UUID principalId, UUID sessionRef) {
        Integer cnt = txJdbc.queryForObject("""
            SELECT count(*) FROM auth_session
            WHERE tenant_id = ? AND principal_id = ? AND session_ref = ?
              AND revoked_at IS NULL AND expires_at > clock_timestamp()
            """, Integer.class, tenantId, principalId, sessionRef);
        return cnt != null && cnt == 1;
    }

    private Self requirePatientSelf(Actor actor, UUID tenantId) {
        if (!actor.tenantId().equals(tenantId)) {
            throw new BookingAgentException(404, "OUT_OF_SCOPE", "cross-tenant patient access");
        }
        Self self;
        try {
            self = identity.currentIdentity(actor);
        } catch (IdentityService.Denied d) {
            throw new BookingAgentException(403, "UNAUTHORIZED", d.getMessage(), d);
        }
        if (!self.tenantId().equals(tenantId) || self.patientId() == null || !self.roles().contains("PATIENT")) {
            throw new BookingAgentException(403, "UNAUTHORIZED", "PATIENT identity required");
        }
        return self;
    }

    private Optional<PreparedBookingResult> findExistingPrepareReceiptInTx(
        JdbcTemplate txJdbc, UUID tenantId, UUID principalId, UUID sourceRunId, String commandId, String reqDigest
    ) {
        var rows = txJdbc.query("""
            SELECT a.run_id, a.request_digest, r.session_id, r.order_id, r.order_revision,
                   r.prepared_group_id, r.prepared_plans_digest
            FROM agent_booking_action a
            JOIN agent_run r ON (r.tenant_id, r.id) = (a.tenant_id, a.run_id)
            WHERE a.tenant_id = ? AND a.principal_id = ? AND a.source_run_id = ?
              AND a.action_type = 'PREPARE_BOOKING' AND a.command_id = ?
            """, (rs, n) -> new Object[]{
                rs.getObject("run_id", UUID.class),
                rs.getString("request_digest"),
                rs.getObject("session_id", UUID.class),
                rs.getObject("order_id", UUID.class),
                rs.getLong("order_revision"),
                rs.getObject("prepared_group_id", UUID.class),
                rs.getString("prepared_plans_digest")
            }, tenantId, principalId, sourceRunId, commandId);
        if (rows.isEmpty()) return Optional.empty();
        var r = rows.getFirst();
        if (!reqDigest.equals(r[1])) {
            throw new BookingAgentException(409, "IDEMPOTENCY_KEY_REUSED",
                "PREPARE_BOOKING commandId reused with different request digest");
        }
        UUID execRunId = (UUID) r[0];
        UUID groupId = (UUID) r[5];
        List<PlanCandidateView> views = loadPlanViewsByGroupInTx(txJdbc, tenantId, groupId);
        return Optional.of(new PreparedBookingResult(
            execRunId, sourceRunId, (UUID) r[2], (UUID) r[3], (Long) r[4],
            groupId, (String) r[6], "REPLAYED", views, true));
    }

    private List<PlanCandidateView> loadPlanViewsByGroupInTx(JdbcTemplate txJdbc, UUID tenantId, UUID groupId) {
        return txJdbc.query("""
            SELECT id, rank, plan_digest, expires_at FROM schedule_plan
            WHERE tenant_id = ? AND group_id = ?
            ORDER BY rank ASC
            """, (rs, n) -> new PlanCandidateView(
                rs.getObject("id", UUID.class),
                rs.getInt("rank"),
                rs.getString("plan_digest"),
                rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                new SchedulePlanService.PlanMetricsView(0, 0, 0L, 0L),
                List.of()),
            tenantId, groupId);
    }

    private JobRow lockJob(JdbcTemplate txJdbc, UUID tenantId, UUID execRunId) {
        var rows = txJdbc.query("""
            SELECT state, owner, fence, lease_until, attempt
            FROM agent_run_job
            WHERE tenant_id = ? AND run_id = ?
            FOR UPDATE
            """, (rs, n) -> {
                var lu = rs.getObject("lease_until", OffsetDateTime.class);
                return new JobRow(rs.getString("state"), rs.getString("owner"),
                    rs.getLong("fence"), lu == null ? null : lu.toInstant(), rs.getInt("attempt"));
            }, tenantId, execRunId);
        if (rows.isEmpty()) {
            throw new BookingAgentException(404, "RUN_NOT_FOUND", "Execution run job not found");
        }
        return rows.getFirst();
    }

    private ExecRunRow loadExecRunForPatient(JdbcTemplate txJdbc, UUID tenantId, Self self, UUID execRunId, boolean forUpdate) {
        String sql = """
            SELECT id, session_id, principal_id, patient_id, source_run_id, order_id, order_revision,
                   phase, run_kind, booking_stage, stage_version, head_seq, checkpoint_seq,
                   prepared_group_id, prepared_plans_digest, active_hold_id, booked_appointment_id, outcome_code
            FROM agent_run
            WHERE tenant_id = ? AND id = ?
            """ + (forUpdate ? " FOR UPDATE" : "");
        var rows = txJdbc.query(sql, (rs, n) -> {
            UUID pid = rs.getObject("principal_id", UUID.class);
            UUID patId = rs.getObject("patient_id", UUID.class);
            if (!self.principalId().equals(pid) || !self.patientId().equals(patId)) {
                throw new BookingAgentException(404, "OUT_OF_SCOPE", "Execution run does not belong to authenticated patient");
            }
            if (!"BOOKING_EXECUTION".equals(rs.getString("run_kind"))) {
                throw new BookingAgentException(409, "NOT_BOOKING_EXECUTION_RUN", "Run is not BOOKING_EXECUTION");
            }
            return new ExecRunRow(
                rs.getObject("id", UUID.class),
                rs.getObject("session_id", UUID.class),
                rs.getObject("source_run_id", UUID.class),
                rs.getObject("order_id", UUID.class),
                rs.getLong("order_revision"),
                rs.getString("phase"),
                BookingStage.valueOf(rs.getString("booking_stage")),
                rs.getLong("stage_version"),
                rs.getLong("head_seq"),
                rs.getLong("checkpoint_seq"),
                rs.getObject("prepared_group_id", UUID.class),
                rs.getString("prepared_plans_digest"),
                rs.getObject("active_hold_id", UUID.class),
                rs.getObject("booked_appointment_id", UUID.class),
                rs.getString("outcome_code"));
        }, tenantId, execRunId);
        if (rows.isEmpty()) {
            throw new BookingAgentException(404, "RUN_NOT_FOUND", "Execution run not found");
        }
        return rows.getFirst();
    }

    private PlanRow loadVerifiedPlanForRun(
        JdbcTemplate txJdbc, UUID tenantId, Self self, ExecRunRow run, UUID planId, boolean forUpdate
    ) {
        String sql = """
            SELECT id, owner_principal_id, patient_id, order_id, order_revision, group_id, rank,
                   plan_digest, canonical_plan::text, snapshot_digest, domain_id, expires_at, state, purpose, agent_run_id
            FROM schedule_plan
            WHERE tenant_id = ? AND id = ?
            """ + (forUpdate ? " FOR UPDATE" : "");
        var rows = txJdbc.query(sql, (rs, n) -> {
            if (!self.principalId().equals(rs.getObject("owner_principal_id", UUID.class))
                || !self.patientId().equals(rs.getObject("patient_id", UUID.class))) {
                throw new BookingAgentException(404, "OUT_OF_SCOPE", "schedule_plan does not belong to patient");
            }
            String purp = rs.getString("purpose");
            UUID planAgentRun = rs.getObject("agent_run_id", UUID.class);
            if ("AGENT".equals(purp)) {
                if (!run.runId().equals(planAgentRun)) {
                    throw new BookingAgentException(409, "PLAN_AGENT_RUN_MISMATCH", "AGENT schedule_plan belongs to another run");
                }
            } else if (!"BOOKING".equals(purp)) {
                throw new BookingAgentException(409, "PLAN_PURPOSE_MISMATCH", "schedule_plan purpose is not BOOKING/AGENT");
            }
            UUID grp = rs.getObject("group_id", UUID.class);
            if (!Objects.equals(run.preparedGroupId(), grp)) {
                throw new BookingAgentException(409, "PLAN_NOT_IN_RUN_GROUP", "schedule_plan does not belong to this run's prepared group");
            }
            if (!run.orderId().equals(rs.getObject("order_id", UUID.class))
                || run.orderRevision() != rs.getLong("order_revision")) {
                throw new BookingAgentException(409, "PLAN_ORDER_MISMATCH", "schedule_plan order/revision mismatch");
            }
            String st = rs.getString("state");
            if ("SUPERSEDED".equals(st)) {
                throw new BookingAgentException(409, "PLAN_SUPERSEDED", "schedule_plan has been superseded");
            }
            if (!"VERIFIED".equals(st)) {
                throw new BookingAgentException(409, "PLAN_NOT_VERIFIED", "schedule_plan state is " + st);
            }
            return new PlanRow(
                rs.getObject("id", UUID.class), grp, rs.getInt("rank"),
                rs.getString("plan_digest"), rs.getString("canonical_plan"),
                rs.getString("snapshot_digest"), rs.getString("domain_id"),
                rs.getObject("expires_at", OffsetDateTime.class).toInstant(), st, purp);
        }, tenantId, planId);
        if (rows.isEmpty()) {
            throw new BookingAgentException(404, "PLAN_NOT_FOUND", "schedule_plan not found");
        }
        return rows.getFirst();
    }

    private HoldDbRow loadHoldForPatient(JdbcTemplate txJdbc, UUID tenantId, Self self, UUID holdId, boolean forUpdate) {
        String sql = """
            SELECT id, principal_id, patient_id, plan_id, plan_digest, canonical_plan::text,
                   state, version, created_at, expires_at
            FROM booking_hold
            WHERE tenant_id = ? AND id = ?
            """ + (forUpdate ? " FOR UPDATE" : "");
        var rows = txJdbc.query(sql, (rs, n) -> {
            if (!self.principalId().equals(rs.getObject("principal_id", UUID.class))
                || !self.patientId().equals(rs.getObject("patient_id", UUID.class))) {
                throw new BookingAgentException(404, "OUT_OF_SCOPE", "Hold does not belong to patient");
            }
            return new HoldDbRow(
                rs.getObject("id", UUID.class),
                rs.getObject("plan_id", UUID.class),
                rs.getString("plan_digest"),
                rs.getString("canonical_plan"),
                rs.getString("state"),
                rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("expires_at", OffsetDateTime.class).toInstant());
        }, tenantId, holdId);
        if (rows.isEmpty()) {
            throw new BookingAgentException(404, "HOLD_NOT_FOUND", "booking_hold not found");
        }
        return rows.getFirst();
    }

    private Optional<AuthorizedActionReceipt> findActionByCommandId(
        JdbcTemplate txJdbc, UUID tenantId, UUID execRunId, String commandId, String expectedReqDigest
    ) {
        var rows = txJdbc.query("""
            SELECT action_id, action_type, request_digest, operation_key, booking_key, binding_digest, stage_version
            FROM agent_booking_action
            WHERE tenant_id = ? AND run_id = ? AND command_id = ?
            """, (rs, n) -> new Object[]{
                rs.getString("action_id"),
                ActionType.valueOf(rs.getString("action_type")),
                rs.getString("request_digest"),
                rs.getString("operation_key"),
                rs.getObject("booking_key", UUID.class),
                rs.getString("binding_digest"),
                rs.getLong("stage_version")
            }, tenantId, execRunId, commandId);
        if (rows.isEmpty()) return Optional.empty();
        var r = rows.getFirst();
        if (!expectedReqDigest.equals(r[2])) {
            throw new BookingAgentException(409, "IDEMPOTENCY_KEY_REUSED",
                "commandId reused with different request digest");
        }
        return Optional.of(new AuthorizedActionReceipt(
            execRunId, (String) r[0], (ActionType) r[1], (String) r[3],
            (UUID) r[4], (String) r[5], (Long) r[6], true));
    }

    private ToolRow lockLatestToolForType(JdbcTemplate txJdbc, UUID tenantId, UUID execRunId, ActionType type) {
        var rows = txJdbc.query("""
            SELECT action_id, operation_key, tool_name, status, fence, booking_key
            FROM agent_tool_execution
            WHERE tenant_id = ? AND run_id = ? AND tool_name = ?
            ORDER BY created_at DESC
            LIMIT 1
            FOR UPDATE
            """, (rs, n) -> new ToolRow(
                rs.getString("action_id"), rs.getString("operation_key"), rs.getString("tool_name"),
                rs.getString("status"), rs.getLong("fence"), rs.getObject("booking_key", UUID.class)),
            tenantId, execRunId, type.name());
        if (rows.isEmpty()) {
            throw new BookingAgentException(409, "TOOL_LEDGER_MISSING", "No tool ledger entry for " + type);
        }
        return rows.getFirst();
    }

    private ToolRow lockToolByActionId(JdbcTemplate txJdbc, UUID tenantId, UUID execRunId, String actionId) {
        var rows = txJdbc.query("""
            SELECT action_id, operation_key, tool_name, status, fence, booking_key
            FROM agent_tool_execution
            WHERE tenant_id = ? AND run_id = ? AND action_id = ?
            FOR UPDATE
            """, (rs, n) -> new ToolRow(
                rs.getString("action_id"), rs.getString("operation_key"), rs.getString("tool_name"),
                rs.getString("status"), rs.getLong("fence"), rs.getObject("booking_key", UUID.class)),
            tenantId, execRunId, actionId);
        if (rows.isEmpty()) {
            throw new BookingAgentException(409, "TOOL_LEDGER_MISSING", "Tool ledger missing for " + actionId);
        }
        return rows.getFirst();
    }

    private ActionRow lockAction(JdbcTemplate txJdbc, UUID tenantId, UUID execRunId, String actionId) {
        var rows = txJdbc.query("""
            SELECT action_id, stage_version, action_type, command_id, request_digest,
                   plan_id, hold_id, binding_digest, view_digest, expires_at,
                   status, operation_key, booking_key, result_ref,
                   auth_session_ref, auth_session_expires_at, expected_hold_version, business_attempts
            FROM agent_booking_action
            WHERE tenant_id = ? AND run_id = ? AND action_id = ?
            FOR UPDATE
            """, (rs, n) -> {
                var aExp = rs.getObject("auth_session_expires_at", OffsetDateTime.class);
                Long expVer = rs.getObject("expected_hold_version") == null ? null : rs.getLong("expected_hold_version");
                return new ActionRow(
                    rs.getString("action_id"), rs.getLong("stage_version"),
                    ActionType.valueOf(rs.getString("action_type")),
                    rs.getString("command_id"), rs.getString("request_digest"),
                    rs.getObject("plan_id", UUID.class), rs.getObject("hold_id", UUID.class),
                    rs.getString("binding_digest"), rs.getString("view_digest"),
                    rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                    rs.getString("status"), rs.getString("operation_key"),
                    rs.getObject("booking_key", UUID.class), rs.getString("result_ref"),
                    rs.getObject("auth_session_ref", UUID.class),
                    aExp == null ? null : aExp.toInstant(),
                    expVer, rs.getInt("business_attempts"));
            }, tenantId, execRunId, actionId);
        if (rows.isEmpty()) {
            throw new BookingAgentException(409, "ACTION_MISSING", "Booking action missing for " + actionId);
        }
        return rows.getFirst();
    }

    private Optional<HoldReceiptRow> queryHoldReceiptInTx(JdbcTemplate txJdbc, UUID tenantId, UUID principalId, UUID bookingKey) {
        var rows = txJdbc.query("""
            SELECT r.hold_id, h.order_id, h.order_revision, h.plan_id, h.plan_digest,
                   r.request_digest, h.state, h.version
            FROM operation_receipt r
            JOIN booking_hold h ON (h.tenant_id, h.id) = (r.tenant_id, r.hold_id)
            WHERE r.tenant_id = ? AND r.principal_id = ? AND r.operation_type = 'CREATE_HOLD' AND r.idempotency_key = ?
            """, (rs, n) -> new HoldReceiptRow(
                rs.getObject("hold_id", UUID.class), rs.getObject("order_id", UUID.class),
                rs.getLong("order_revision"), rs.getObject("plan_id", UUID.class),
                rs.getString("plan_digest"), rs.getString("request_digest"),
                rs.getString("state"), rs.getLong("version")),
            tenantId, principalId, bookingKey);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
    }

    private Optional<ConfirmReceiptRow> queryConfirmReceiptInTx(JdbcTemplate txJdbc, UUID tenantId, UUID principalId, UUID bookingKey) {
        var rows = txJdbc.query("""
            SELECT a.id AS appt_id, r.hold_id, h.order_id, h.order_revision, h.plan_digest,
                   r.request_digest, a.status AS appt_status
            FROM operation_receipt r
            JOIN booking_hold h ON (h.tenant_id, h.id) = (r.tenant_id, r.hold_id)
            JOIN appointment a ON (a.tenant_id, a.hold_id) = (r.tenant_id, r.hold_id)
            WHERE r.tenant_id = ? AND r.principal_id = ? AND r.operation_type = 'CONFIRM' AND r.idempotency_key = ?
            """, (rs, n) -> new ConfirmReceiptRow(
                rs.getObject("appt_id", UUID.class), rs.getObject("hold_id", UUID.class),
                rs.getObject("order_id", UUID.class), rs.getLong("order_revision"),
                rs.getString("plan_digest"), rs.getString("request_digest"),
                rs.getString("appt_status")),
            tenantId, principalId, bookingKey);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
    }

    private Optional<ExternalConfirmRow> queryExternalConfirmedAppointmentInTx(
        JdbcTemplate txJdbc, UUID tenantId, UUID patientId, UUID orderId, UUID holdId
    ) {
        var rows = txJdbc.query("""
            SELECT id, status FROM appointment
            WHERE tenant_id = ? AND hold_id = ? AND patient_id = ? AND order_id = ?
            """, (rs, n) -> new ExternalConfirmRow(rs.getObject(1, UUID.class), rs.getString(2)),
            tenantId, holdId, patientId, orderId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
    }

    private Optional<UUID> findCommittedConfirmAppointmentForRun(
        JdbcTemplate txJdbc, UUID tenantId, UUID principalId, UUID execRunId
    ) {
        var rows = txJdbc.query("""
            SELECT a.id
            FROM agent_booking_action ba
            JOIN operation_receipt r ON r.tenant_id = ba.tenant_id AND r.principal_id = ?
                AND r.operation_type = 'CONFIRM' AND r.idempotency_key = ba.booking_key
            JOIN appointment a ON (a.tenant_id, a.hold_id) = (r.tenant_id, r.hold_id)
            WHERE ba.tenant_id = ? AND ba.run_id = ? AND ba.action_type = 'CONFIRM' AND ba.booking_key IS NOT NULL
            LIMIT 1
            """, (rs, n) -> rs.getObject(1, UUID.class), principalId, tenantId, execRunId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
    }

    private Optional<UUID> findCommittedHoldForRun(
        JdbcTemplate txJdbc, UUID tenantId, UUID principalId, UUID execRunId
    ) {
        var rows = txJdbc.query("""
            SELECT r.hold_id
            FROM agent_booking_action ba
            JOIN operation_receipt r ON r.tenant_id = ba.tenant_id AND r.principal_id = ?
                AND r.operation_type = 'CREATE_HOLD' AND r.idempotency_key = ba.booking_key
            WHERE ba.tenant_id = ? AND ba.run_id = ? AND ba.action_type = 'CREATE_HOLD' AND ba.booking_key IS NOT NULL
            LIMIT 1
            """, (rs, n) -> rs.getObject(1, UUID.class), principalId, tenantId, execRunId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
    }

    private String loadConsumedHoldDigestH(JdbcTemplate txJdbc, UUID tenantId, UUID execRunId) {
        var rows = txJdbc.query("""
            SELECT binding_digest FROM agent_booking_action
            WHERE tenant_id = ? AND run_id = ? AND action_type = 'CREATE_HOLD' AND status = 'CONSUMED'
            ORDER BY created_at DESC LIMIT 1
            """, (rs, n) -> rs.getString(1), tenantId, execRunId);
        if (rows.isEmpty()) {
            throw new BookingAgentException(409, "HOLD_GRANT_NOT_CONSUMED", "No consumed CREATE_HOLD grant found");
        }
        return rows.getFirst();
    }

    private InitialCkptRef loadSourceRefFromCheckpoint(JdbcTemplate txJdbc, UUID tenantId, UUID execRunId) {
        var rows = txJdbc.query("""
            SELECT c.state::text, r.order_id, r.order_revision, r.source_run_id
            FROM agent_checkpoint c
            JOIN agent_run r ON (r.tenant_id, r.id) = (c.tenant_id, c.run_id)
            WHERE c.tenant_id = ? AND c.run_id = ? AND c.seq = 1
            """, (rs, n) -> new Object[]{
                rs.getString(1), rs.getObject(2, UUID.class), rs.getLong(3), rs.getObject(4, UUID.class)
            }, tenantId, execRunId);
        if (rows.isEmpty()) {
            throw new BookingAgentException(409, "CHECKPOINT_MISSING", "Initial booking checkpoint missing");
        }
        try {
            JsonNode n = MAPPER.readTree((String) rows.getFirst()[0]);
            String zoneId = n.path("zoneId").asText("Asia/Shanghai");
            return new InitialCkptRef(new SourceReadOnlyRef(
                (UUID) rows.getFirst()[3],
                n.path("irVersion").asLong(1L),
                n.path("irDigest").asText(),
                n.path("policyDigest").asText(),
                (UUID) rows.getFirst()[1],
                (Long) rows.getFirst()[2]), zoneId);
        } catch (Exception ex) {
            throw new BookingAgentException(409, "CHECKPOINT_CORRUPTED", "Cannot parse initial booking checkpoint", ex);
        }
    }

    private String loadCheckpointDigest(JdbcTemplate txJdbc, UUID tenantId, UUID execRunId, long seq) {
        var rows = txJdbc.query("""
            SELECT state_digest FROM agent_checkpoint
            WHERE tenant_id = ? AND run_id = ? AND seq = ?
            """, (rs, n) -> rs.getString(1), tenantId, execRunId, seq);
        return rows.isEmpty() ? AgentRunStateMachine.GENESIS_DIGEST : rows.getFirst();
    }

    private void appendEventAndCheckpointInTx(
        JdbcTemplate txJdbc, UUID tenantId, UUID execRunId, long seq, String kind,
        String commandId, String reqDigest, String outcomeRef, Map<String, Object> ckptState, String prevDigest
    ) {
        String stateJson = toJson(ckptState);
        String stateDigest = IdentityService.digest("BOOK_CKPT_V1:" + prevDigest + ":" + stateJson);
        txJdbc.update("""
            INSERT INTO agent_run_event(tenant_id, run_id, seq, kind, command_id, request_digest, redacted_payload, outcome_ref)
            VALUES (?,?,?,?,?,?,?::jsonb,?)
            """, tenantId, execRunId, seq, kind, commandId, reqDigest, stateJson, outcomeRef);
        txJdbc.update("""
            INSERT INTO agent_checkpoint(tenant_id, run_id, seq, schema_version, previous_digest, state_digest, state)
            VALUES (?,?,?,2,?,?,?::jsonb)
            """, tenantId, execRunId, seq, prevDigest, stateDigest, stateJson);
    }

    // ---- §9.5 Full Java-Rendered Trusted Human-Readable Views ----

    private String buildTrustedHoldViewJson(
        JdbcTemplate txJdbc, UUID tenantId, PlanRow plan, Instant boundExpiresAt, String zoneId
    ) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("action", "CREATE_HOLD");
        v.put("consequence", "将创建临时预占，尚未生成正式预约；需在到期前再次独立确认");
        v.put("planId", plan.planId().toString());
        v.put("rank", plan.rank());
        v.put("v3PlanDigest", plan.planDigest());
        v.put("zoneId", zoneId);
        v.put("expiresAt", boundExpiresAt.toString());
        v.put("items", extractTrustedScheduleItems(txJdbc, tenantId, plan.canonicalPlanJson(), zoneId));
        return toJson(v);
    }

    private String buildTrustedConfirmViewJson(
        JdbcTemplate txJdbc, UUID tenantId, HoldDbRow hold, Instant boundExpiresAt, String zoneId
    ) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("action", "CONFIRM");
        v.put("status", "已预占，尚未正式预约");
        v.put("consequence", "确认后将生成不可由取消Agent自动取消的正式预约");
        v.put("holdId", hold.holdId().toString());
        v.put("holdVersion", hold.version());
        v.put("holdExpiresAt", hold.expiresAt().toString());
        v.put("planDigest", hold.planDigest());
        v.put("zoneId", zoneId);
        v.put("grantExpiresAt", boundExpiresAt.toString());
        v.put("items", extractTrustedScheduleItems(txJdbc, tenantId, hold.canonicalPlanJson(), zoneId));
        return toJson(v);
    }

    private List<Map<String, Object>> extractTrustedScheduleItems(
        JdbcTemplate txJdbc, UUID tenantId, String canonicalPlanJson, String zoneIdStr
    ) {
        ZoneId zone = ZoneId.of(zoneIdStr == null || zoneIdStr.isBlank() ? "Asia/Shanghai" : zoneIdStr);
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            JsonNode root = MAPPER.readTree(canonicalPlanJson);
            JsonNode items = root.path("items");
            if (!items.isArray()) return out;

            List<JsonNode> sorted = new ArrayList<>();
            items.forEach(sorted::add);
            sorted.sort(Comparator.comparing(n -> n.path("itemId").asText("")));

            for (JsonNode it : sorted) {
                Map<String, Object> m = new LinkedHashMap<>();
                String itemIdStr = it.path("itemId").asText("");
                m.put("itemId", itemIdStr);
                long startUs = it.path("serviceStartMicros").asLong(0L);
                Instant sInst = CanonicalHoldPlan.fromEpochMicros(startUs);
                ZonedDateTime zdt = sInst.atZone(zone);
                m.put("date", zdt.toLocalDate().toString());
                m.put("zoneId", zone.getId());
                m.put("zoneOffset", zdt.getOffset().getId());
                m.put("serviceStart", zdt.toOffsetDateTime().toString());
                m.put("combinationId", it.path("combinationId").asText(""));

                // Lookup exam item display name from PG
                if (!itemIdStr.isBlank()) {
                    var names = txJdbc.query("""
                        SELECT ei.name FROM exam_order_item oi
                        JOIN exam_item ei ON (ei.tenant_id, ei.id) = (oi.tenant_id, oi.exam_item_id)
                        WHERE oi.tenant_id = ? AND oi.id = ?
                        """, (rs, n) -> rs.getString(1), tenantId, UUID.fromString(itemIdStr));
                    if (!names.isEmpty()) m.put("itemName", names.getFirst());
                }

                // Actual selected resources (equipment / room / staff) & substitutions
                List<Map<String, String>> resList = new ArrayList<>();
                JsonNode units = it.path("units");
                if (units.isArray()) {
                    for (JsonNode u : units) {
                        Map<String, String> rm = new LinkedHashMap<>();
                        rm.put("resourceKind", u.path("resourceKind").asText(""));
                        rm.put("resourceId", u.path("resourceId").asText(""));
                        rm.put("unitId", u.path("unitId").asText(""));
                        resList.add(rm);
                    }
                    resList.sort(Comparator.comparing((Map<String, String> a) -> a.get("resourceKind"))
                        .thenComparing(a -> a.get("resourceId")));
                }
                m.put("resources", resList);

                List<Map<String, String>> subList = new ArrayList<>();
                JsonNode subs = it.path("substitutions");
                if (subs.isArray()) {
                    for (JsonNode s : subs) {
                        Map<String, String> sm = new LinkedHashMap<>();
                        sm.put("resourceKind", s.path("resourceKind").asText(""));
                        sm.put("sourceId", s.path("sourceId").asText(""));
                        sm.put("targetId", s.path("targetId").asText(""));
                        subList.add(sm);
                    }
                }
                m.put("substitutions", subList);
                out.add(m);
            }
        } catch (Exception ex) {
            throw new BookingAgentException(500, "VIEW_BUILD_FAILED", "Failed to build trusted view from canonical_plan", ex);
        }
        return out;
    }

    private static Instant minInstant(Instant a, Instant b, Instant c) {
        Instant m = a.isBefore(b) ? a : b;
        return CanonicalHoldPlan.truncateToMicros(m.isBefore(c) ? m : c);
    }

    private static String computePreparedPlansDigest(UUID groupId, List<PlanCandidateView> plans) {
        CanonicalEncoder enc = new CanonicalEncoder();
        enc.str("PREP_PLANS_V1");
        enc.str(groupId.toString());
        enc.num(plans.size());
        for (PlanCandidateView p : plans) {
            enc.num(p.rank());
            enc.str(p.planId().toString());
            enc.str(p.planDigest());
            enc.micros(p.expiresAt());
        }
        return enc.sha256Hex();
    }

    private static String computePrepareRequestDigest(
        UUID tenantId, UUID principalId, UUID sourceRunId, UUID orderId, long orderRevision,
        String sourceHeadDigest, String projectionDigest, Instant windowStart, Instant windowEnd, RoutingMode mode
    ) {
        CanonicalEncoder enc = new CanonicalEncoder();
        enc.str("PREP_REQ_V2");
        enc.str(tenantId.toString());
        enc.str(principalId.toString());
        enc.str(sourceRunId.toString());
        enc.str(orderId.toString());
        enc.num(orderRevision);
        enc.str(sourceHeadDigest);
        enc.str(projectionDigest);
        enc.micros(windowStart);
        enc.micros(windowEnd);
        enc.str(mode.name());
        return enc.sha256Hex();
    }

    private static String computeAuthHoldRequestDigest(
        UUID tenantId, UUID principalId, UUID execRunId, String actionId,
        UUID planId, String digestH, String viewDigest, Instant expiresAt
    ) {
        CanonicalEncoder enc = new CanonicalEncoder();
        enc.str("AUTH_HOLD_REQ_V1");
        enc.str(tenantId.toString());
        enc.str(principalId.toString());
        enc.str(execRunId.toString());
        enc.str(actionId);
        enc.str(planId.toString());
        enc.str(digestH);
        enc.str(viewDigest);
        enc.micros(expiresAt);
        return enc.sha256Hex();
    }

    private static String computeAuthConfirmRequestDigest(
        UUID tenantId, UUID principalId, UUID execRunId, String actionId,
        UUID holdId, String digestC, String viewDigest, Instant expiresAt
    ) {
        CanonicalEncoder enc = new CanonicalEncoder();
        enc.str("AUTH_CONFIRM_REQ_V1");
        enc.str(tenantId.toString());
        enc.str(principalId.toString());
        enc.str(execRunId.toString());
        enc.str(actionId);
        enc.str(holdId.toString());
        enc.str(digestC);
        enc.str(viewDigest);
        enc.micros(expiresAt);
        return enc.sha256Hex();
    }

    private static Instant dbNow(JdbcTemplate txJdbc) {
        return CanonicalHoldPlan.truncateToMicros(
            txJdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
    }

    private static BookingAgentException translateHoldException(HoldException hex) {
        int status = switch (hex.code()) {
            case HOLD_COOLDOWN -> 429;
            case UNAUTHORIZED -> 403;
            case INVALID_INPUT -> 400;
            case CLOCK_UNCERTAIN, RETRYABLE_LOCK_FAILURE -> 503;
            default -> 409;
        };
        return new BookingAgentException(status, hex.code().name(), hex.getMessage(), hex);
    }

    private static String toJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (Exception ex) {
            throw new IllegalStateException("JSON serialization failed", ex);
        }
    }

    private static void requireNonNull(Object o, String name) {
        if (o == null) throw new BookingAgentException(400, "INVALID_INPUT", "missing " + name);
    }

    private static void requireNonBlank(String s, String name) {
        if (s == null || s.isBlank()) throw new BookingAgentException(400, "INVALID_INPUT", "blank " + name);
    }
    AuthorizedActionReceipt authorizeHoldInTx(Actor actor, UUID tenantId, UUID execRunId, String commandId, String actionId,
        UUID planId, String providedHoldDigestH, String viewDigest, Instant expiresAt, Instant authExpiresAt, IdentityService.PatientHoldContext ctx, String reqDigest, Instant truncExp) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("requires patient root transaction");
                JdbcTemplate txJdbc = ctx.jdbc();
                Self self = ctx.identity();
                Instant dbNow = dbNow(txJdbc);
                AuthSessionInfo authSess = loadActiveAuthSessionInTx(txJdbc, tenantId, actor);

                JobRow job = lockJob(txJdbc, tenantId, execRunId);
                ExecRunRow run = loadExecRunForPatient(txJdbc, tenantId, self, execRunId, true);

                Optional<AuthorizedActionReceipt> replay = findActionByCommandId(
                    txJdbc, tenantId, execRunId, commandId, reqDigest);
                if (replay.isPresent()) {
                    return replay.get();
                }

                if (run.bookingStage() != BookingStage.WAIT_HOLD_AUTH) {
                    throw new BookingAgentException(409, "INVALID_STAGE",
                        "Cannot authorize HOLD in stage " + run.bookingStage());
                }

                InitialCkptRef initRef = loadSourceRefFromCheckpoint(txJdbc, tenantId, execRunId);
                PlanRow plan = loadVerifiedPlanForRun(txJdbc, tenantId, self, run, planId, true);

                Instant maxAllowedExp = minInstant(plan.expiresAt(), authSess.expiresAt(), authExpiresAt);
                if (truncExp.isAfter(maxAllowedExp)) {
                    throw new BookingAgentException(409, "GRANT_EXPIRY_EXCEEDS_BOUND",
                        "expiresAt exceeds plan/authSession/auth upper bound");
                }
                if (!dbNow.isBefore(truncExp)) {
                    throw new BookingAgentException(409, "GRANT_EXPIRED", "Hold authorization already expired");
                }

                // §9.5: Recompute BOTH trusted viewDigest from PG AND H inside the lock!
                String expectedViewJson = buildTrustedHoldViewJson(txJdbc, tenantId, plan, truncExp, initRef.zoneId());
                String expectedViewDigest = IdentityService.digest("HOLD_VIEW_V2:" + expectedViewJson);
                if (!expectedViewDigest.equals(viewDigest)) {
                    throw new BookingAgentException(409, "HOLD_VIEW_DIGEST_MISMATCH",
                        "Provided viewDigest does not match live authoritative PG schedule_plan view");
                }

                TrustedContextKey k = new TrustedContextKey(tenantId, self.principalId(), self.patientId(), run.sessionId(), execRunId);
                String expectedH = AgentBookingAuthStateMachine.computeHoldAuthDigestV1(
                    k, initRef.sourceRef(), run.stageVersion(), actionId, plan.planId(), plan.planDigest(),
                    plan.domainId(), plan.snapshotDigest(), expectedViewDigest, truncExp);
                if (!expectedH.equals(providedHoldDigestH)) {
                    throw new BookingAgentException(409, "HOLD_DIGEST_MISMATCH",
                        "Provided Hold authorization digest H does not match authoritative PG plan binding");
                }

                String opKey = AgentBookingAuthStateMachine.computeWriteOperationKeyV1(k, ActionType.CREATE_HOLD, actionId);
                UUID bookingKey = UUID.randomUUID();
                String inputDigest = IdentityService.digest("HOLD_IN:" + expectedH + ":" + bookingKey);

                txJdbc.update("""
                    INSERT INTO agent_tool_execution(
                        tenant_id, run_id, action_id, operation_key, tool_name, input_digest,
                        ir_version, context_digest, status, attempt, fence, booking_key)
                    VALUES (?,?,?,?,'CREATE_HOLD',?,?,?,'INTENT',1,?,?)
                    """,
                    tenantId, execRunId, actionId, opKey, inputDigest,
                    initRef.sourceRef().irVersion(), plan.snapshotDigest(), job.fence(), bookingKey);

                txJdbc.update("""
                    INSERT INTO agent_booking_action(
                        tenant_id, run_id, action_id, stage_version, source_run_id, principal_id, patient_id,
                        order_id, order_revision, action_type, command_id, request_digest,
                        plan_id, hold_id, binding_digest, view_digest, expires_at,
                        status, consumed_at, operation_key, booking_key, result_ref,
                        auth_session_ref, auth_session_expires_at, expected_hold_version)
                    VALUES (?,?,?,?,?,?,?,?,?,'CREATE_HOLD',?,?,?,NULL,?,?,?,'AUTHORIZED',NULL,?,?,NULL,?,?,NULL)
                    """,
                    tenantId, execRunId, actionId, run.stageVersion(), run.sourceRunId(), self.principalId(), self.patientId(),
                    run.orderId(), run.orderRevision(), commandId, reqDigest,
                    plan.planId(), expectedH, expectedViewDigest, OffsetDateTime.ofInstant(truncExp, ZoneOffset.UTC),
                    opKey, bookingKey,
                    authSess.sessionRef(), OffsetDateTime.ofInstant(authSess.expiresAt(), ZoneOffset.UTC));

                long nextStageVer = run.stageVersion() + 1;
                long nextSeq = run.headSeq() + 1;
                String prevDigest = loadCheckpointDigest(txJdbc, tenantId, execRunId, run.checkpointSeq());

                txJdbc.update("""
                    UPDATE agent_run
                    SET phase = 'WAITING_TOOL', booking_stage = 'HOLD_INTENT',
                        stage_version = ?, run_version = run_version + 1,
                        head_seq = ?, checkpoint_seq = ?, updated_at = clock_timestamp()
                    WHERE tenant_id = ? AND id = ?
                    """, nextStageVer, nextSeq, nextSeq, tenantId, execRunId);

                Map<String, Object> ckpt = new LinkedHashMap<>();
                ckpt.put("stage", BookingStage.HOLD_INTENT.name());
                ckpt.put("stageVersion", nextStageVer);
                ckpt.put("sourceRunId", run.sourceRunId().toString());
                ckpt.put("irVersion", initRef.sourceRef().irVersion());
                ckpt.put("irDigest", initRef.sourceRef().irDigest());
                ckpt.put("policyDigest", initRef.sourceRef().policyDigest());
                ckpt.put("holdActionId", actionId);
                ckpt.put("holdAuthDigestH", expectedH);
                ckpt.put("planId", plan.planId().toString());
                ckpt.put("bookingKey", bookingKey.toString());
                appendEventAndCheckpointInTx(txJdbc, tenantId, execRunId, nextSeq, "GRANT_HOLD",
                    commandId, reqDigest, "action:" + actionId, ckpt, prevDigest);

                txJdbc.update("""
                    UPDATE agent_run_job
                    SET state = 'READY', due_at = clock_timestamp(), owner = NULL, lease_until = NULL,
                        updated_at = clock_timestamp()
                    WHERE tenant_id = ? AND run_id = ?
                    """, tenantId, execRunId);

                return new AuthorizedActionReceipt(
                    execRunId, actionId, ActionType.CREATE_HOLD, opKey, bookingKey, expectedH, nextStageVer, false);
    }

    AuthorizedActionReceipt authorizeHoldInTx(Actor actor, UUID tenantId, UUID execRunId, String commandId, String actionId,
        UUID planId, String providedHoldDigestH, String viewDigest, Instant expiresAt, Instant authExpiresAt, IdentityService.PatientHoldContext ctx) {
        requireNonNull(actor, "actor");
        requireNonNull(tenantId, "tenantId");
        requireNonNull(execRunId, "execRunId");
        requireNonBlank(commandId, "commandId");
        requireNonBlank(actionId, "actionId");
        requireNonNull(planId, "planId");
        requireNonBlank(providedHoldDigestH, "providedHoldDigestH");
        requireNonBlank(viewDigest, "viewDigest");
        requireNonNull(expiresAt, "expiresAt");
        requireNonNull(authExpiresAt, "authExpiresAt");
        if (!actor.tenantId().equals(tenantId)) {
            throw new BookingAgentException(404, "OUT_OF_SCOPE", "cross-tenant authorizeHold rejected");
        }

        Instant truncExp = CanonicalHoldPlan.truncateToMicros(expiresAt);
        String reqDigest = computeAuthHoldRequestDigest(tenantId, actor.id(), execRunId, actionId,
            planId, providedHoldDigestH, viewDigest, truncExp);


        return authorizeHoldInTx(actor, tenantId, execRunId, commandId, actionId, planId, providedHoldDigestH, viewDigest, expiresAt, authExpiresAt, ctx, reqDigest, truncExp);
    }

    AuthorizedActionReceipt authorizeConfirmInTx(Actor actor, UUID tenantId, UUID execRunId, String commandId, String actionId,
        UUID holdId, String providedConfirmDigestC, String viewDigest, Instant expiresAt, Instant authExpiresAt, IdentityService.PatientHoldContext ctx, String reqDigest, Instant truncExp) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("requires patient root transaction");
                JdbcTemplate txJdbc = ctx.jdbc();
                Self self = ctx.identity();
                Instant dbNow = dbNow(txJdbc);
                AuthSessionInfo authSess = loadActiveAuthSessionInTx(txJdbc, tenantId, actor);

                JobRow job = lockJob(txJdbc, tenantId, execRunId);
                ExecRunRow run = loadExecRunForPatient(txJdbc, tenantId, self, execRunId, true);

                Optional<AuthorizedActionReceipt> replay = findActionByCommandId(
                    txJdbc, tenantId, execRunId, commandId, reqDigest);
                if (replay.isPresent()) {
                    return replay.get();
                }

                if (run.bookingStage() != BookingStage.WAIT_CONFIRM_AUTH || run.activeHoldId() == null) {
                    throw new BookingAgentException(409, "INVALID_STAGE",
                        "Cannot authorize CONFIRM in stage " + run.bookingStage());
                }
                if (!run.activeHoldId().equals(holdId)) {
                    throw new BookingAgentException(409, "HOLD_MISMATCH",
                        "Provided holdId does not match run's active Hold");
                }

                InitialCkptRef initRef = loadSourceRefFromCheckpoint(txJdbc, tenantId, execRunId);
                String holdDigestH = loadConsumedHoldDigestH(txJdbc, tenantId, execRunId);
                if (providedConfirmDigestC.equals(holdDigestH)) {
                    throw new BookingAgentException(409, "HOLD_AND_CONFIRM_DIGESTS_NOT_INTERCHANGEABLE",
                        "Hold authorization digest H cannot be reused to authorize CONFIRM");
                }

                HoldDbRow hold = loadHoldForPatient(txJdbc, tenantId, self, holdId, true);
                if (!"HELD".equals(hold.state()) || !dbNow.isBefore(hold.expiresAt())) {
                    throw new BookingAgentException(409, "HOLD_NOT_CONFIRMABLE",
                        "Hold is not active/confirmable: state=" + hold.state());
                }

                Instant maxAllowedExp = minInstant(hold.expiresAt(), authSess.expiresAt(), authExpiresAt);
                if (truncExp.isAfter(maxAllowedExp)) {
                    throw new BookingAgentException(409, "GRANT_EXPIRY_EXCEEDS_BOUND",
                        "Confirm expiresAt exceeds hold/authSession/auth upper bound");
                }
                if (!dbNow.isBefore(truncExp)) {
                    throw new BookingAgentException(409, "GRANT_EXPIRED", "Confirm authorization already expired");
                }

                // §9.5: Recompute BOTH trusted confirm viewDigest from PG AND C inside the lock!
                String expectedViewJson = buildTrustedConfirmViewJson(txJdbc, tenantId, hold, truncExp, initRef.zoneId());
                String expectedViewDigest = IdentityService.digest("CONFIRM_VIEW_V2:" + expectedViewJson);
                if (!expectedViewDigest.equals(viewDigest)) {
                    throw new BookingAgentException(409, "CONFIRM_VIEW_DIGEST_MISMATCH",
                        "Provided viewDigest does not match live authoritative PG hold view");
                }

                TrustedContextKey k = new TrustedContextKey(tenantId, self.principalId(), self.patientId(), run.sessionId(), execRunId);
                String expectedC = AgentBookingAuthStateMachine.computeConfirmAuthDigestV1(
                    k, initRef.sourceRef(), run.stageVersion(), actionId, holdDigestH,
                    hold.holdId(), hold.version(), hold.expiresAt(), expectedViewDigest, truncExp);
                if (!expectedC.equals(providedConfirmDigestC)) {
                    throw new BookingAgentException(409, "CONFIRM_DIGEST_MISMATCH",
                        "Provided Confirm authorization digest C does not match authoritative PG hold binding");
                }

                String opKey = AgentBookingAuthStateMachine.computeWriteOperationKeyV1(k, ActionType.CONFIRM, actionId);
                UUID bookingKey = UUID.randomUUID();
                String inputDigest = IdentityService.digest("CONFIRM_IN:" + expectedC + ":" + bookingKey);

                txJdbc.update("""
                    INSERT INTO agent_tool_execution(
                        tenant_id, run_id, action_id, operation_key, tool_name, input_digest,
                        ir_version, context_digest, status, attempt, fence, booking_key)
                    VALUES (?,?,?,?,'CONFIRM',?,?,?,'INTENT',1,?,?)
                    """,
                    tenantId, execRunId, actionId, opKey, inputDigest,
                    initRef.sourceRef().irVersion(), hold.planDigest(), job.fence(), bookingKey);

                txJdbc.update("""
                    INSERT INTO agent_booking_action(
                        tenant_id, run_id, action_id, stage_version, source_run_id, principal_id, patient_id,
                        order_id, order_revision, action_type, command_id, request_digest,
                        plan_id, hold_id, binding_digest, view_digest, expires_at,
                        status, consumed_at, operation_key, booking_key, result_ref,
                        auth_session_ref, auth_session_expires_at, expected_hold_version)
                    VALUES (?,?,?,?,?,?,?,?,?,'CONFIRM',?,?,?,?,?,?,?,'AUTHORIZED',NULL,?,?,NULL,?,?,?)
                    """,
                    tenantId, execRunId, actionId, run.stageVersion(), run.sourceRunId(), self.principalId(), self.patientId(),
                    run.orderId(), run.orderRevision(), commandId, reqDigest,
                    hold.planId(), hold.holdId(), expectedC, expectedViewDigest, OffsetDateTime.ofInstant(truncExp, ZoneOffset.UTC),
                    opKey, bookingKey,
                    authSess.sessionRef(), OffsetDateTime.ofInstant(authSess.expiresAt(), ZoneOffset.UTC), hold.version());

                long nextStageVer = run.stageVersion() + 1;
                long nextSeq = run.headSeq() + 1;
                String prevDigest = loadCheckpointDigest(txJdbc, tenantId, execRunId, run.checkpointSeq());

                txJdbc.update("""
                    UPDATE agent_run
                    SET phase = 'WAITING_TOOL', booking_stage = 'CONFIRM_INTENT',
                        stage_version = ?, run_version = run_version + 1,
                        head_seq = ?, checkpoint_seq = ?, updated_at = clock_timestamp()
                    WHERE tenant_id = ? AND id = ?
                    """, nextStageVer, nextSeq, nextSeq, tenantId, execRunId);

                Map<String, Object> ckpt = new LinkedHashMap<>();
                ckpt.put("stage", BookingStage.CONFIRM_INTENT.name());
                ckpt.put("stageVersion", nextStageVer);
                ckpt.put("sourceRunId", run.sourceRunId().toString());
                ckpt.put("irVersion", initRef.sourceRef().irVersion());
                ckpt.put("irDigest", initRef.sourceRef().irDigest());
                ckpt.put("policyDigest", initRef.sourceRef().policyDigest());
                ckpt.put("confirmActionId", actionId);
                ckpt.put("confirmAuthDigestC", expectedC);
                ckpt.put("holdId", hold.holdId().toString());
                ckpt.put("expectedHoldVersion", hold.version());
                ckpt.put("bookingKey", bookingKey.toString());
                appendEventAndCheckpointInTx(txJdbc, tenantId, execRunId, nextSeq, "GRANT_CONFIRM",
                    commandId, reqDigest, "action:" + actionId, ckpt, prevDigest);

                txJdbc.update("""
                    UPDATE agent_run_job
                    SET state = 'READY', due_at = clock_timestamp(), owner = NULL, lease_until = NULL,
                        updated_at = clock_timestamp()
                    WHERE tenant_id = ? AND run_id = ?
                    """, tenantId, execRunId);

                return new AuthorizedActionReceipt(
                    execRunId, actionId, ActionType.CONFIRM, opKey, bookingKey, expectedC, nextStageVer, false);
    }

    AuthorizedActionReceipt authorizeConfirmInTx(Actor actor, UUID tenantId, UUID execRunId, String commandId, String actionId,
        UUID holdId, String providedConfirmDigestC, String viewDigest, Instant expiresAt, Instant authExpiresAt, IdentityService.PatientHoldContext ctx) {
        requireNonNull(actor, "actor");
        requireNonNull(tenantId, "tenantId");
        requireNonNull(execRunId, "execRunId");
        requireNonBlank(commandId, "commandId");
        requireNonBlank(actionId, "actionId");
        requireNonNull(holdId, "holdId");
        requireNonBlank(providedConfirmDigestC, "providedConfirmDigestC");
        requireNonBlank(viewDigest, "viewDigest");
        requireNonNull(expiresAt, "expiresAt");
        requireNonNull(authExpiresAt, "authExpiresAt");
        if (!actor.tenantId().equals(tenantId)) {
            throw new BookingAgentException(404, "OUT_OF_SCOPE", "cross-tenant authorizeConfirm rejected");
        }

        Instant truncExp = CanonicalHoldPlan.truncateToMicros(expiresAt);
        String reqDigest = computeAuthConfirmRequestDigest(tenantId, actor.id(), execRunId, actionId,
            holdId, providedConfirmDigestC, viewDigest, truncExp);


        return authorizeConfirmInTx(actor, tenantId, execRunId, commandId, actionId, holdId, providedConfirmDigestC, viewDigest, expiresAt, authExpiresAt, ctx, reqDigest, truncExp);
    }

    CancelExecutionResult cancelExecutionRunInTx(Actor actor, UUID tenantId, UUID execRunId, String commandId, boolean isReject, IdentityService.PatientHoldContext ctx) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("requires patient root transaction");
                JdbcTemplate txJdbc = ctx.jdbc();
                Self self = ctx.identity();

                JobRow job = lockJob(txJdbc, tenantId, execRunId);
                ExecRunRow run = loadExecRunForPatient(txJdbc, tenantId, self, execRunId, true);

                if (run.bookingStage() == BookingStage.BOOKED && run.bookedAppointmentId() != null) {
                    return new CancelExecutionResult(execRunId, false, "ALREADY_BOOKED_PROTECTED",
                        BookingStage.BOOKED, null, run.bookedAppointmentId());
                }
                Optional<UUID> committedAppt = findCommittedConfirmAppointmentForRun(txJdbc, tenantId, self.principalId(), execRunId);
                if (committedAppt.isPresent()) {
                    return new CancelExecutionResult(execRunId, false, "ALREADY_BOOKED_PROTECTED",
                        BookingStage.BOOKED, null, committedAppt.get());
                }
                if (run.bookingStage() == BookingStage.CANCELLED || run.bookingStage() == BookingStage.REJECTED) {
                    return new CancelExecutionResult(execRunId, true, "ALREADY_" + run.bookingStage().name(),
                        run.bookingStage(), null, null);
                }

                long nextFence = job.fence() + 1;
                txJdbc.update("""
                    UPDATE agent_run_job
                    SET state = 'DONE', owner = NULL, lease_until = NULL, fence = ?, updated_at = clock_timestamp()
                    WHERE tenant_id = ? AND run_id = ?
                    """, nextFence, tenantId, execRunId);

                txJdbc.update("""
                    UPDATE agent_booking_action
                    SET status = ?, updated_at = clock_timestamp()
                    WHERE tenant_id = ? AND run_id = ? AND status = 'AUTHORIZED'
                    """, isReject ? "REJECTED" : "REVOKED", tenantId, execRunId);
                txJdbc.update("""
                    UPDATE agent_tool_execution
                    SET status = 'CANCELLED', fence = ?, updated_at = clock_timestamp()
                    WHERE tenant_id = ? AND run_id = ? AND status = 'INTENT'
                    """, nextFence, tenantId, execRunId);

                UUID releasedHoldId = null;
                Optional<UUID> ownHoldIdOpt = findCommittedHoldForRun(txJdbc, tenantId, self.principalId(), execRunId);
                if (ownHoldIdOpt.isPresent()) {
                    UUID ownHoldId = ownHoldIdOpt.get();
                    HoldDbRow hold = loadHoldForPatient(txJdbc, tenantId, self, ownHoldId, true);
                    if ("CONFIRMED".equals(hold.state())) {
                        Optional<ExternalConfirmRow> ext = queryExternalConfirmedAppointmentInTx(txJdbc, tenantId, self.patientId(), run.orderId(), ownHoldId);
                        return new CancelExecutionResult(execRunId, false, "ALREADY_BOOKED_PROTECTED",
                            BookingStage.BOOKED, null, ext.map(ExternalConfirmRow::appointmentId).orElse(null));
                    }
                    if ("HELD".equals(hold.state())) {
                        String reason = isReject ? "AGENT_CONFIRM_REJECTED" : "AGENT_RUN_CANCELLED";
                        ReleaseOutcome out = holdExpiryService.releaseHoldInTx(
                            txJdbc, tenantId, hold.holdId(), hold.version(), false, "REVOKED", reason, null);
                        if (out == ReleaseOutcome.RELEASED) {
                            releasedHoldId = hold.holdId();
                            TrustedContextKey k = new TrustedContextKey(tenantId, self.principalId(), self.patientId(), run.sessionId(), execRunId);
                            String relActionId = "release:" + commandId;
                            String relOpKey = AgentBookingAuthStateMachine.computeWriteOperationKeyV1(k, ActionType.RELEASE_OWN_HOLD, relActionId);
                            UUID relBookingKey = UUID.randomUUID();
                            InitialCkptRef initRef = loadSourceRefFromCheckpoint(txJdbc, tenantId, execRunId);
                            String relDigest = IdentityService.digest("REL:" + hold.holdId() + ":" + reason);
                            String relPayload = toJson(Map.of("holdId", hold.holdId().toString(), "targetState", "REVOKED", "reason", reason));

                            txJdbc.update("""
                                INSERT INTO agent_tool_execution(
                                    tenant_id, run_id, action_id, operation_key, tool_name, input_digest,
                                    ir_version, context_digest, status, attempt, fence, booking_key,
                                    result_ref, result_digest, result_payload)
                                VALUES (?,?,?,?,'RELEASE_OWN_HOLD',?,?,?,'VERIFIED',1,?,?,?, ?, ?::jsonb)
                                """,
                                tenantId, execRunId, relActionId, relOpKey, relDigest,
                                initRef.sourceRef().irVersion(), hold.planDigest(), nextFence, relBookingKey,
                                "hold_revoked:" + hold.holdId(), relDigest, relPayload);

                            txJdbc.update("""
                                INSERT INTO agent_booking_action(
                                    tenant_id, run_id, action_id, stage_version, source_run_id, principal_id, patient_id,
                                    order_id, order_revision, action_type, command_id, request_digest,
                                    plan_id, hold_id, binding_digest, view_digest, expires_at,
                                    status, consumed_at, operation_key, booking_key, result_ref)
                                VALUES (?,?,?,?,?,?,?,?,?,'RELEASE_OWN_HOLD',?,?,?,?,?,?,clock_timestamp(),'CONSUMED',clock_timestamp(),?,?,?)
                                """,
                                tenantId, execRunId, relActionId, run.stageVersion(), run.sourceRunId(),
                                self.principalId(), self.patientId(), run.orderId(), run.orderRevision(),
                                "rel:" + commandId, relDigest, hold.planId(), hold.holdId(), relDigest, relDigest,
                                relOpKey, relBookingKey, "hold_revoked:" + hold.holdId());
                        }
                    }
                }

                BookingStage terminalStage = isReject ? BookingStage.REJECTED : BookingStage.CANCELLED;
                String terminalPhase = terminalStage.name();
                long nextStageVer = run.stageVersion() + 1;
                long nextSeq = run.headSeq() + 1;
                String prevDigest = loadCheckpointDigest(txJdbc, tenantId, execRunId, run.checkpointSeq());
                InitialCkptRef initRef = loadSourceRefFromCheckpoint(txJdbc, tenantId, execRunId);

                txJdbc.update("""
                    UPDATE agent_run
                    SET phase = ?, booking_stage = ?, outcome_code = ?,
                        stage_version = ?, run_version = run_version + 1,
                        head_seq = ?, checkpoint_seq = ?, updated_at = clock_timestamp()
                    WHERE tenant_id = ? AND id = ?
                    """, terminalPhase, terminalStage.name(),
                    releasedHoldId != null ? terminalPhase + "_HOLD_REVOKED" : terminalPhase,
                    nextStageVer, nextSeq, nextSeq, tenantId, execRunId);

                Map<String, Object> ckpt = new LinkedHashMap<>();
                ckpt.put("stage", terminalStage.name());
                ckpt.put("stageVersion", nextStageVer);
                ckpt.put("sourceRunId", run.sourceRunId().toString());
                ckpt.put("irVersion", initRef.sourceRef().irVersion());
                ckpt.put("irDigest", initRef.sourceRef().irDigest());
                ckpt.put("policyDigest", initRef.sourceRef().policyDigest());
                if (releasedHoldId != null) ckpt.put("releasedHoldId", releasedHoldId.toString());
                appendEventAndCheckpointInTx(txJdbc, tenantId, execRunId, nextSeq, terminalPhase,
                    commandId, IdentityService.digest(terminalPhase + ":" + commandId),
                    releasedHoldId != null ? "hold_revoked:" + releasedHoldId : terminalPhase, ckpt, prevDigest);

                return new CancelExecutionResult(execRunId, true,
                    releasedHoldId != null ? "RELEASED_OWN_HOLD" : terminalPhase,
                    terminalStage, releasedHoldId, null);
    }

}
