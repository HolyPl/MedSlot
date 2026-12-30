package com.medslot.infrastructure.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.medslot.domain.agent.AgentBookingAuthStateMachine.BookingStage;
import com.medslot.domain.agent.AgentChangeAuthStateMachine.ChangeStage;
import com.medslot.domain.agent.AgentEventStreamModel.SafeRunSnapshot;
import com.medslot.domain.agent.AgentPatientExecutionStateMachine;
import com.medslot.domain.scheduling.TieredOrderScheduler.CpSatDelegate;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.agent.AgentBookingExecutionService.*;
import com.medslot.infrastructure.agent.AgentChangeExecutionService.*;
import com.medslot.infrastructure.booking.SchedulePlanService.PlanCandidateView;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import java.time.*;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * D-M08-06 r2 (§8-§11): Authoritative Java orchestrator for patient self-service formal execution
 * (new booking H->C, reschedule G, full remaining cancel G, read-only status, STOP, RECOVER).
 *
 * <p>Strictly enforces:
 * - Synthetic PATIENT self-service with five-way binding (tenant + principal + patient + origin_auth_session_ref + object).
 * - Request-scoped synchronous single-step execution using the current request's {@link Actor} (NEVER stored across requests).
 * - Zero background worker, MQ, SSE, GET, or timer write triggers.
 * - Immutable {@code agent_execution_challenge} (EXEC_BIND_V1) and {@code agent_execution_command} (EXEC_CMD_V1).
 * - Reuses 100% of {@link AgentBookingExecutionService} and {@link AgentChangeExecutionService} kernels.
 */
public final class AgentPatientExecutionService {

    public static final String NOTICE_PREPARED_NOT_HELD = "已生成正式可选方案，尚未占用号源，也未创建预约";
    public static final String NOTICE_HOLD_NOT_BOOKED = "已临时预占号源，尚未正式预约成功；请在到期前完成正式确认";
    public static final String NOTICE_CHALLENGE_HOLD = "确认后将短暂预占所选号源，不会直接生成正式预约";
    public static final String NOTICE_CHALLENGE_CONFIRM = "确认后将把当前临时预占转为正式预约";
    public static final String NOTICE_CHALLENGE_RESCHEDULE = "确认后将原子改约所选未执行检查项，失败时保留原预约";
    public static final String NOTICE_CHALLENGE_CANCEL = "确认后将取消全部合法剩余检查项，已完成或执行中项目受保护";
    public static final long CHALLENGE_TTL_SECONDS = 120L;

    private static final ObjectMapper JSON = new ObjectMapper().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    public static final class ExecutionException extends RuntimeException {
        private final int status;
        private final String code;

        public ExecutionException(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        public ExecutionException(int status, String code, String message, Throwable cause) {
            super(message, cause);
            this.status = status;
            this.code = code;
        }

        public int status() { return status; }
        public String code() { return code; }
    }

    // ---- Public Whitelisted Response Models (ZERO raw utterance / tokens / internal keys) ----

    public record OptionView(
        UUID optionId,
        String optionKind,          // PLAN | HOLD | CHANGE
        int rank,
        String digest,
        long objectVersion,
        Instant expiresAt,
        String summary,
        Map<String, Object> details
    ) {}

    public record ChallengeView(
        UUID challengeId,
        UUID executionId,
        String stageVersion,
        String action,              // CREATE_HOLD | CONFIRM | RESCHEDULE | CANCEL
        String optionKind,
        UUID optionId,
        String viewDigest,
        Instant expiresAt,
        String state,
        String consequenceNotice,
        Map<String, Object> displayView
    ) {}

    public record ExecutionSnapshot(
        UUID executionId,
        String executionKind,       // BOOKING_EXECUTION | CHANGE_EXECUTION
        String stage,
        String stageVersion,
        UUID sourceRunId,
        UUID orderId,
        UUID appointmentId,
        UUID activeHoldId,
        Instant activeHoldExpiresAt,
        UUID bookedAppointmentId,
        String outcomeCode,
        boolean terminal,
        boolean reconcileRequired,
        String notice,
        List<String> nextLegalActions,
        List<OptionView> options,
        ChallengeView openChallenge,
        String clarificationMessage,
        Instant updatedAt
    ) {}

    public record CommandOutcome(
        int httpStatus,
        boolean replayed,
        ExecutionSnapshot execution,
        ChallengeView challenge
    ) {}

    private record AuthCtx(UUID principalId, UUID patientId, UUID sessionRef, Instant sessionExpiresAt) {}

    private final DataSource dataSource;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate txTemplate;
    private final TransactionTemplate rrReadOnlyTx;
    private final IdentityService identity;
    private final RecoverableAgentRuntimeService runtime;
    private final AgentBookingExecutionService bookingExec;
    private final AgentChangeExecutionService changeExec;
    private final RoutingMode defaultRoutingMode;
    private final CpSatDelegate cpSatDelegate;

    public AgentPatientExecutionService(
        DataSource dataSource,
        IdentityService identity,
        RecoverableAgentRuntimeService runtime,
        AgentBookingExecutionService bookingExec,
        AgentChangeExecutionService changeExec,
        RoutingMode defaultRoutingMode,
        CpSatDelegate cpSatDelegate
    ) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.jdbc = new JdbcTemplate(dataSource);
        var tm = new DataSourceTransactionManager(dataSource);
        this.txTemplate = new TransactionTemplate(tm);
        this.rrReadOnlyTx = new TransactionTemplate(tm);
        this.rrReadOnlyTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.rrReadOnlyTx.setReadOnly(true);
        this.identity = Objects.requireNonNull(identity, "identity");
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.bookingExec = Objects.requireNonNull(bookingExec, "bookingExec");
        this.changeExec = Objects.requireNonNull(changeExec, "changeExec");
        this.defaultRoutingMode = defaultRoutingMode == null ? RoutingMode.AUTO : defaultRoutingMode;
        this.cpSatDelegate = cpSatDelegate;
    }

    // =========================================================================
    // 1. POST /agent-executions/bookings — Prepare Formal Booking Options
    // =========================================================================

    public CommandOutcome prepareBooking(
        Actor actor, UUID tenantId, UUID idempotencyKey, UUID sourceRunId, long expectedRunVersion
    ) {
        return prepareBooking(actor, tenantId, idempotencyKey, sourceRunId, expectedRunVersion, defaultRoutingMode);
    }

    public CommandOutcome prepareBooking(
        Actor actor, UUID tenantId, UUID idempotencyKey, UUID sourceRunId, long expectedRunVersion, RoutingMode routingMode
    ) {
        return replaySafe(actor, tenantId, () -> prepareBookingInternal(actor, tenantId, idempotencyKey, sourceRunId, expectedRunVersion, routingMode));
    }

    private CommandOutcome prepareBookingInternal(
        Actor actor, UUID tenantId, UUID idempotencyKey, UUID sourceRunId, long expectedRunVersion, RoutingMode routingMode
    ) {
        if (sourceRunId == null || expectedRunVersion <= 0 || idempotencyKey == null) {
            throw new ExecutionException(400, "INVALID_INPUT", "sourceRunId, expectedRunVersion, and Idempotency-Key are required");
        }
        String cmdDigest = AgentPatientExecutionStateMachine.computeExecCommandDigest(
            tenantId.toString(), "POST", "/agent-executions/bookings", Long.toString(expectedRunVersion),
            "sourceRunId=" + sourceRunId);

        AuthCtx auth = verifyPatientSelfAndSession(actor, tenantId);
        Optional<CommandOutcome> replay = checkCommandReplay(actor, tenantId, auth, idempotencyKey, "PREPARE_BOOKING", cmdDigest);
        if (replay.isPresent()) return replay.get();

        // Verify source read-only run is VALID TRIAL_READY belonging to SAME patient + SAME origin login + expectedRunVersion!
        SafeRunSnapshot srcSnap;
        try {
            srcSnap = runtime.readSafeSnapshot(actor, tenantId, sourceRunId);
        } catch (RecoverableAgentRuntimeService.RuntimeExceptionEx rx) {
            throw new ExecutionException(rx.status(), rx.code(), rx.getMessage(), rx);
        }
        if (!"TRIAL_READY".equals(srcSnap.phase()) || !"VALID".equals(srcSnap.validityState())) {
            throw new ExecutionException(409, "SOURCE_RUN_NOT_VALID_TRIAL_READY",
                "Source run must be VALID TRIAL_READY, got phase=" + srcSnap.phase() + " validity=" + srcSnap.validityState());
        }
        if (Long.parseLong(srcSnap.runVersion()) != expectedRunVersion) {
            throw new ExecutionException(409, "SOURCE_RUN_VERSION_MISMATCH",
                "Expected source runVersion=" + expectedRunVersion + " but was " + srcSnap.runVersion());
        }
        Instant[] win = readSourceCheckpointWindow(tenantId, sourceRunId, Long.parseLong(srcSnap.checkpointSeq()));
        if (win == null) {
            throw new ExecutionException(409, "SOURCE_WINDOW_UNAVAILABLE", "Source checkpoint lacks authoritative query window");
        }

        PreparedBookingResult prep;
        try {
            prep = bookingExec.prepareOnlineAgentBooking(
                actor, tenantId, sourceRunId, idempotencyKey.toString(),
                win[0], win[1], routingMode == null ? defaultRoutingMode : routingMode,
                () -> guardCommandInTx(actor,tenantId,auth,idempotencyKey,"PREPARE_BOOKING",cmdDigest),
                result -> insertCommandInTx(tenantId,auth,idempotencyKey,cmdDigest,"PREPARE_BOOKING",result.executionRunId(),null,"group:"+result.groupId(),201,"WAIT_HOLD_AUTH"));
        } catch (BookingAgentException bae) {
            throw new ExecutionException(bae.httpStatus(), bae.code(), bae.getMessage(), bae);
        }


        ExecutionSnapshot snap = getExecution(actor, tenantId, prep.executionRunId());
        return new CommandOutcome(201, prep.replayed(), snap, null);
    }

    // =========================================================================
    // 2. POST /agent-executions/changes — Prepare Formal Change / Cancel Preview
    // =========================================================================

    public CommandOutcome prepareChange(
        Actor actor, UUID tenantId, UUID idempotencyKey,
        UUID appointmentId, long expectedAppointmentVersion,
        String utterance, List<UUID> targetTaskIds
    ) {
        return prepareChange(actor, tenantId, idempotencyKey, appointmentId, expectedAppointmentVersion,
            utterance, targetTaskIds, defaultRoutingMode);
    }

    public CommandOutcome prepareChange(
        Actor actor, UUID tenantId, UUID idempotencyKey,
        UUID appointmentId, long expectedAppointmentVersion,
        String utterance, List<UUID> targetTaskIds, RoutingMode routingMode
    ) {
        return replaySafe(actor, tenantId, () -> prepareChangeInternal(actor, tenantId, idempotencyKey, appointmentId, expectedAppointmentVersion, utterance, targetTaskIds, routingMode));
    }

    private CommandOutcome prepareChangeInternal(
        Actor actor, UUID tenantId, UUID idempotencyKey,
        UUID appointmentId, long expectedAppointmentVersion,
        String utterance, List<UUID> targetTaskIds, RoutingMode routingMode
    ) {
        if (appointmentId == null || expectedAppointmentVersion <= 0 || idempotencyKey == null
            || utterance == null || utterance.isBlank()) {
            throw new ExecutionException(400, "INVALID_INPUT", "appointmentId, expectedAppointmentVersion, utterance, and Idempotency-Key are required");
        }
        // Reject duplicate targetTaskIds before sorting (§4)
        List<UUID> sortedTargets = List.of();
        if (targetTaskIds != null && !targetTaskIds.isEmpty()) {
            Set<UUID> uniq = new HashSet<>(targetTaskIds);
            if (uniq.size() != targetTaskIds.size()) {
                throw new ExecutionException(400, "DUPLICATE_TARGET_TASK_IDS", "targetTaskIds must not contain duplicates");
            }
            sortedTargets = targetTaskIds.stream().sorted(Comparator.comparing(UUID::toString)).toList();
        }
        String bodyCanon = "appointmentId=" + appointmentId + "|targets=" + sortedTargets + "|u=" + IdentityService.digest(utterance);
        String cmdDigest = AgentPatientExecutionStateMachine.computeExecCommandDigest(
            tenantId.toString(), "POST", "/agent-executions/changes", Long.toString(expectedAppointmentVersion), bodyCanon);

        AuthCtx auth = verifyPatientSelfAndSession(actor, tenantId);
        Optional<CommandOutcome> replay = checkCommandReplay(actor, tenantId, auth, idempotencyKey, "PREPARE_CHANGE", cmdDigest);
        if (replay.isPresent()) return replay.get();

        // Verify patient owns appointment and expectedAppointmentVersion matches before solving
        verifyAppointmentOwnershipAndVersion(tenantId, auth.patientId(), appointmentId, expectedAppointmentVersion);

        // Determine institution timezone window from appointment's exam rules (7-day horizon from institution today)
        ZoneId instZone = resolveAppointmentZone(tenantId, appointmentId);
        Instant winStart = ZonedDateTime.now(instZone).toLocalDate().atStartOfDay(instZone).toInstant();
        Instant winEnd = winStart.plus(Duration.ofDays(7));
        UUID dedicatedSessionId = UUID.nameUUIDFromBytes(("exec-chg-sess:" + tenantId + ":" + auth.principalId() + ":" + idempotencyKey)
            .getBytes(java.nio.charset.StandardCharsets.UTF_8));

        PreparedChangeResult prep;
        try {
            prep = changeExec.startAndPreviewChange(
                actor, tenantId, dedicatedSessionId, appointmentId,
                idempotencyKey.toString(), utterance, sortedTargets,
                winStart, winEnd, null, routingMode == null ? defaultRoutingMode : routingMode, null,
                () -> guardCommandInTx(actor,tenantId,auth,idempotencyKey,"PREPARE_CHANGE",cmdDigest),
                run -> insertCommandInTx(tenantId,auth,idempotencyKey,cmdDigest,"PREPARE_CHANGE",run,null,"run:"+run,202,"PREPARING"));
        } catch (ChangeAgentException cae) {
            throw new ExecutionException(cae.httpStatus(), cae.code(), cae.getMessage(), cae);
        }

        boolean isClarify = prep.stage() == ChangeStage.NEEDS_CLARIFICATION || prep.stage() == ChangeStage.STOPPED;
        int httpStatus = isClarify ? 200 : 201;

        ExecutionSnapshot snap = getExecution(actor, tenantId, prep.executionRunId());
        return new CommandOutcome(httpStatus, prep.replayed(), snap, null);
    }

    // =========================================================================
    // 3. GET /agent-executions/{executionId} — Strictly Read-Only Status & Options
    // =========================================================================

    public ExecutionSnapshot getExecution(Actor actor, UUID tenantId, UUID executionId) {
        if (executionId == null) throw new ExecutionException(400, "INVALID_INPUT", "executionId is required");
        return rrReadOnlyTx.execute(status -> {
            AuthCtx auth = verifyPatientSelfAndSessionInTx(actor, tenantId);
            Map<String, Object> r = loadExecutionRunReadOnlyInTx(tenantId, executionId, auth);
            return buildExecutionSnapshotReadOnlyInTx(tenantId, r);
        });
    }

    // =========================================================================
    // 4. POST /agent-executions/{executionId}/challenges — Issue Explicit Challenge
    // =========================================================================

    public CommandOutcome issueChallenge(
        Actor actor, UUID tenantId, UUID idempotencyKey, UUID executionId,
        long expectedStageVersion, String action, UUID optionId
    ) {
        return replaySafe(actor, tenantId, () -> issueChallengeInternal(actor, tenantId, idempotencyKey, executionId, expectedStageVersion, action, optionId));
    }

    private CommandOutcome issueChallengeInternal(
        Actor actor, UUID tenantId, UUID idempotencyKey, UUID executionId,
        long expectedStageVersion, String action, UUID optionId
    ) {
        if (executionId == null || expectedStageVersion <= 0 || idempotencyKey == null
            || action == null || action.isBlank() || optionId == null) {
            throw new ExecutionException(400, "INVALID_INPUT", "executionId, expectedStageVersion, action, optionId, and Idempotency-Key are required");
        }
        String normAction = action.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("CREATE_HOLD", "CONFIRM", "RESCHEDULE", "CANCEL").contains(normAction)) {
            throw new ExecutionException(400, "INVALID_ACTION", "Unsupported challenge action: " + normAction);
        }
        String cmdDigest = AgentPatientExecutionStateMachine.computeExecCommandDigest(
            tenantId.toString(), "POST", "/agent-executions/" + executionId + "/challenges",
            Long.toString(expectedStageVersion), "action=" + normAction + "|optionId=" + optionId);

        AuthCtx auth = verifyPatientSelfAndSession(actor, tenantId);
        Optional<CommandOutcome> replay = checkCommandReplay(actor, tenantId, auth, idempotencyKey, "ISSUE_CHALLENGE", cmdDigest);
        if (replay.isPresent()) return replay.get();

        return identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
            guardCommandInTx(actor, tenantId, auth, idempotencyKey, "ISSUE_CHALLENGE", cmdDigest);
            lockExecutionJobInTx(tenantId, executionId);
            Map<String, Object> run = lockExecutionRunInTx(tenantId, executionId, auth);
            long version = ((Number) run.get("stage_version")).longValue();
            if (version != expectedStageVersion) throw new ExecutionException(409, "STAGE_VERSION_MISMATCH", "Stage changed");
            UUID cid = UUID.randomUUID();
            Instant deadline = com.medslot.infrastructure.booking.CanonicalHoldPlan.truncateToMicros(
                minInstant(dbNowInTx().plusSeconds(CHALLENGE_TTL_SECONDS), auth.sessionExpiresAt(), auth.sessionExpiresAt()));
            BoundChallenge bound = renderBoundChallenge(actor, tenantId, executionId, normAction, optionId, cid, deadline);
            jdbc.update("UPDATE agent_execution_challenge SET state='SUPERSEDED', updated_at=clock_timestamp() WHERE tenant_id=? AND run_id=? AND state='OPEN'", tenantId, executionId);
            String binding = AgentPatientExecutionStateMachine.computeExecBindingDigest(tenantId, auth.principalId(), auth.patientId(), auth.sessionRef(),
                executionId, version, cid, normAction, optionId, bound.viewDigest(), bound.actionDigest(), bound.expiresAt().toString());
            jdbc.update("""
                INSERT INTO agent_execution_challenge(tenant_id,id,run_id,stage_version,action,option_kind,
                    plan_id,hold_id,change_id,object_version,view_digest,action_digest,binding_digest,display_view,expires_at,state)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?,'OPEN')
                """, tenantId,cid,executionId,version,normAction,bound.optionKind(),
                "PLAN".equals(bound.optionKind())?optionId:null, "HOLD".equals(bound.optionKind())?optionId:null,
                "CHANGE".equals(bound.optionKind())?optionId:null,bound.objectVersion(),bound.viewDigest(),bound.actionDigest(),binding,
                bound.viewJson(),OffsetDateTime.ofInstant(bound.expiresAt(),ZoneOffset.UTC));
            insertCommandInTx(tenantId,auth,idempotencyKey,cmdDigest,"ISSUE_CHALLENGE",executionId,cid,"challenge:"+cid,201,"CHALLENGE_OPEN");
            ExecutionSnapshot snap = buildExecutionSnapshotReadOnlyInTx(tenantId, run);
            return new CommandOutcome(201,false,snap,readChallengeInTx(tenantId,cid));
        });
    }

    // =========================================================================
    // 5. POST /agent-executions/{executionId}/decisions — ACCEPT or REJECT
    // =========================================================================

    public CommandOutcome submitDecision(
        Actor actor, UUID tenantId, UUID idempotencyKey, UUID executionId,
        long expectedStageVersion, UUID challengeId, String viewDigest, String decision
    ) {
        return submitDecisionWithFaultHook(actor, tenantId, idempotencyKey, executionId,
            expectedStageVersion, challengeId, viewDigest, decision, null, null);
    }

    /** Internal testing overload allowing deterministic TB/T2 fault injection without altering production flow. */
    public CommandOutcome submitDecisionWithFaultHook(
        Actor actor, UUID tenantId, UUID idempotencyKey, UUID executionId,
        long expectedStageVersion, UUID challengeId, String viewDigest, String decision,
        ExecFaultHook bookingHook, ChangeExecFaultHook changeHook
    ) {
        return replaySafe(actor, tenantId, () -> submitDecisionWithFaultHookInternal(actor, tenantId, idempotencyKey, executionId, expectedStageVersion, challengeId, viewDigest, decision, bookingHook, changeHook));
    }

    private CommandOutcome submitDecisionWithFaultHookInternal(
        Actor actor, UUID tenantId, UUID idempotencyKey, UUID executionId,
        long expectedStageVersion, UUID challengeId, String viewDigest, String decision,
        ExecFaultHook bookingHook, ChangeExecFaultHook changeHook
    ) {
        if (executionId == null || expectedStageVersion <= 0 || idempotencyKey == null
            || challengeId == null || viewDigest == null || viewDigest.isBlank() || decision == null) {
            throw new ExecutionException(400, "INVALID_INPUT", "Missing required decision fields");
        }
        String normDec = decision.trim().toUpperCase(Locale.ROOT);
        if (!"ACCEPT".equals(normDec) && !"REJECT".equals(normDec)) {
            throw new ExecutionException(400, "INVALID_DECISION", "decision must be ACCEPT or REJECT");
        }
        String cmdDigest = AgentPatientExecutionStateMachine.computeExecCommandDigest(
            tenantId.toString(), "POST", "/agent-executions/" + executionId + "/decisions",
            Long.toString(expectedStageVersion),
            "challengeId=" + challengeId + "|viewDigest=" + viewDigest + "|decision=" + normDec);

        AuthCtx auth = verifyPatientSelfAndSession(actor, tenantId);
        Optional<CommandOutcome> replay = checkCommandReplay(actor, tenantId, auth, idempotencyKey, "DECIDE_CHALLENGE", cmdDigest);
        if (replay.isPresent()) return replay.get();

        record DecisionStart(String runKind, CommandOutcome immediate) {}
        DecisionStart start = identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
            guardCommandInTx(actor, tenantId, auth, idempotencyKey, "DECIDE_CHALLENGE", cmdDigest);
            lockExecutionJobInTx(tenantId, executionId);
            Map<String,Object> run = lockExecutionRunInTx(tenantId, executionId, auth);
            long version = ((Number) run.get("stage_version")).longValue();
            var rows = jdbc.queryForList("SELECT * FROM agent_execution_challenge WHERE tenant_id=? AND id=? AND run_id=? FOR UPDATE", tenantId, challengeId, executionId);
            if (rows.isEmpty()) throw new ExecutionException(404,"CHALLENGE_NOT_FOUND","Challenge not found");
            var c = rows.getFirst();
            if (expectedStageVersion != version || version != ((Number)c.get("stage_version")).longValue())
                throw new ExecutionException(409,"STAGE_VERSION_MISMATCH","Challenge stage changed");
            if (!"OPEN".equals(c.get("state"))) throw new ExecutionException(409,"CHALLENGE_NOT_OPEN","Challenge is no longer open");
            Instant expiry = ts(c.get("expires_at"));
            if (!dbNowInTx().isBefore(expiry)) {
                jdbc.update("UPDATE agent_execution_challenge SET state='EXPIRED',updated_at=clock_timestamp() WHERE tenant_id=? AND id=?",tenantId,challengeId);
                return new DecisionStart("EXPIRED", null);
            }
            String action = c.get("action").toString();
            UUID option = (UUID)c.get(switch(c.get("option_kind").toString()) {case "PLAN" -> "plan_id"; case "HOLD" -> "hold_id"; default -> "change_id";});
            BoundChallenge b = renderBoundChallenge(actor,tenantId,executionId,action,option,challengeId,expiry);
            String binding = AgentPatientExecutionStateMachine.computeExecBindingDigest(tenantId,auth.principalId(),auth.patientId(),auth.sessionRef(),
                executionId,version,challengeId,action,option,b.viewDigest(),b.actionDigest(),b.expiresAt().toString());
            if (!viewDigest.equals(c.get("view_digest")) || !b.viewDigest().equals(c.get("view_digest"))
                || !b.actionDigest().equals(c.get("action_digest")) || !expiry.equals(b.expiresAt())
                || !b.optionKind().equals(c.get("option_kind")) || b.objectVersion()!=((Number)c.get("object_version")).longValue()
                || !binding.equals(c.get("binding_digest")) || !parseJsonMap(b.viewJson()).equals(parseJsonMap(c.get("display_view").toString())))
                throw new ExecutionException(409,"CHALLENGE_BINDING_INTEGRITY_ERROR","Confirmed view or authorization changed; request a new challenge");
            if (jdbc.update("UPDATE agent_execution_challenge SET state=?,booking_action_id=?,updated_at=clock_timestamp() WHERE tenant_id=? AND id=? AND state='OPEN'",
                "ACCEPT".equals(normDec)?"ACCEPTED":"REJECTED", "ACCEPT".equals(normDec)?challengeId:null,tenantId,challengeId)!=1)
                throw new ExecutionException(409,"CHALLENGE_NOT_OPEN","Concurrent decision won");
            if ("ACCEPT".equals(normDec)) {
                if (bookingHook!=null) bookingHook.onStage(ExecFaultPoint.BEFORE_AUTHORIZATION);
                if (changeHook!=null) changeHook.onStage(ChangeExecFaultPoint.BEFORE_AUTHORIZATION);
                String aid=challengeId.toString();
                if ("CREATE_HOLD".equals(action)) bookingExec.authorizeHoldInTx(actor,tenantId,executionId,idempotencyKey.toString(),aid,option,b.actionDigest(),b.viewDigest(),expiry,expiry,ctx);
                else if ("CONFIRM".equals(action)) bookingExec.authorizeConfirmInTx(actor,tenantId,executionId,idempotencyKey.toString(),aid,option,b.actionDigest(),b.viewDigest(),expiry,expiry,ctx);
                else changeExec.authorizeChangeInTx(actor,tenantId,executionId,idempotencyKey.toString(),aid,option,b.actionDigest(),b.viewDigest(),expiry,expiry,ctx);
            }
            insertCommandInTx(tenantId,auth,idempotencyKey,cmdDigest,"DECIDE_CHALLENGE",executionId,challengeId,
                "ACCEPT".equals(normDec)?"action:"+challengeId:"REJECTED","ACCEPT".equals(normDec)?202:200,"ACCEPT".equals(normDec)?"INTENT":"REJECTED");
            return new DecisionStart(run.get("run_kind").toString(), "REJECT".equals(normDec)?new CommandOutcome(200,false,getExecution(actor,tenantId,executionId),null):null);
        });
        if ("EXPIRED".equals(start.runKind())) throw new ExecutionException(409,"CHALLENGE_EXPIRED","Challenge has expired");
        if (start.immediate()!=null) return start.immediate();
        if (bookingHook!=null) bookingHook.onStage(ExecFaultPoint.AFTER_AUTHORIZATION);
        if (changeHook!=null) changeHook.onStage(ChangeExecFaultPoint.AFTER_AUTHORIZATION);
        String workerId = "req-" + idempotencyKey.toString().substring(0, 8);
        int httpStatus = 200;
        String outcomeRef;

        if ("BOOKING_EXECUTION".equals(start.runKind())) {
            try {
                var lease = bookingExec.claimJob(tenantId, executionId, workerId, Duration.ofSeconds(15))
                    .orElse(null);
                if (lease==null) return new CommandOutcome(202,false,getExecution(actor,tenantId,executionId),null);
                StepExecutionResult res = bookingExec.executeWriteWithLease(
                    actor, tenantId, executionId, workerId, lease.fence(), bookingHook);
                outcomeRef = res.outcomeCode();
                if (res.bookingStage() != BookingStage.WAIT_CONFIRM_AUTH && res.bookingStage() != BookingStage.BOOKED && res.bookingStage() != BookingStage.REJECTED) {
                    httpStatus = 202;
                }
            } catch (BookingAgentException bae) {
                throw new ExecutionException(bae.httpStatus(), bae.code(), bae.getMessage(), bae);
            }
        } else {
            try {
                var lease = changeExec.claimChangeJob(tenantId, executionId, workerId, Duration.ofSeconds(15))
                    .orElse(null);
                if (lease==null) return new CommandOutcome(202,false,getExecution(actor,tenantId,executionId),null);
                ChangeStepResult res = changeExec.executeChangeWithLease(
                    actor, tenantId, executionId, workerId, lease.fence(), changeHook);
                outcomeRef = res.outcomeCode();
                if (res.stage() != ChangeStage.CHANGE_APPLIED) {
                    httpStatus = 202;
                }
            } catch (ChangeAgentException cae) {
                throw new ExecutionException(cae.httpStatus(), cae.code(), cae.getMessage(), cae);
            }
        }

        ExecutionSnapshot snap = getExecution(actor, tenantId, executionId);
        return new CommandOutcome(httpStatus, false, snap, null);
    }

    // =========================================================================
    // 6. POST /agent-executions/{executionId}/controls — STOP or RECOVER
    // =========================================================================

    public CommandOutcome controlExecution(
        Actor actor, UUID tenantId, UUID idempotencyKey, UUID executionId,
        long expectedStageVersion, String action
    ) {
        return replaySafe(actor, tenantId, "RECOVER".equalsIgnoreCase(action), () -> controlExecutionInternal(actor, tenantId, idempotencyKey, executionId, expectedStageVersion, action));
    }

    private CommandOutcome controlExecutionInternal(
        Actor actor, UUID tenantId, UUID idempotencyKey, UUID executionId,
        long expectedStageVersion, String action
    ) {
        if (executionId == null || expectedStageVersion <= 0 || idempotencyKey == null || action == null) {
            throw new ExecutionException(400, "INVALID_INPUT", "executionId, expectedStageVersion, action, and Idempotency-Key are required");
        }
        String normAct = action.trim().toUpperCase(Locale.ROOT);
        if (!"STOP".equals(normAct) && !"RECOVER".equals(normAct)) {
            throw new ExecutionException(400, "INVALID_CONTROL_ACTION", "action must be STOP or RECOVER");
        }
        String cmdKind = "STOP".equals(normAct) ? "CONTROL_STOP" : "CONTROL_RECOVER";
        String cmdDigest = AgentPatientExecutionStateMachine.computeExecCommandDigest(
            tenantId.toString(), "POST", "/agent-executions/" + executionId + "/controls",
            Long.toString(expectedStageVersion), "action=" + normAct);

        AuthCtx auth = verifyPatientSelfAndSession(actor, tenantId);
        Optional<CommandOutcome> replay = checkCommandReplay(actor, tenantId, auth, idempotencyKey, cmdKind, cmdDigest);
        if (replay.isPresent()) return replay.get();

        Map<String,Object> meta = identity.withPatientHoldTransaction(actor,tenantId,ctx -> {
            guardCommandInTx(actor,tenantId,auth,idempotencyKey,cmdKind,cmdDigest);
            lockExecutionJobInTx(tenantId,executionId);
            Map<String,Object> run=lockExecutionRunInTx(tenantId,executionId,auth);
            if (((Number)run.get("stage_version")).longValue()!=expectedStageVersion)
                throw new ExecutionException(409,"STAGE_VERSION_MISMATCH","Stage changed");
            if ("STOP".equals(normAct)) {
                if ("BOOKING_EXECUTION".equals(run.get("run_kind"))) bookingExec.cancelExecutionRunInTx(actor,tenantId,executionId,idempotencyKey.toString(),false,ctx);
                else changeExec.stopChangeRunInTx(actor,tenantId,executionId,idempotencyKey.toString(),ctx);
                jdbc.update("UPDATE agent_execution_challenge SET state='SUPERSEDED',updated_at=clock_timestamp() WHERE tenant_id=? AND run_id=? AND state='OPEN'",tenantId,executionId);
            }
            insertCommandInTx(tenantId,auth,idempotencyKey,cmdDigest,cmdKind,executionId,null,"run:"+executionId,"STOP".equals(normAct)?200:202,"STOP".equals(normAct)?"STOPPED":"RECOVERING");
            return run;
        });
        String runKind=meta.get("run_kind").toString();
        String workerId="ctrl-"+idempotencyKey;
        String outcomeRef;
        if ("STOP".equals(normAct)) {
            outcomeRef="STOPPED";
        } else {
            // RECOVER: reconcile authoritative receipts first; only same valid accepted step may proceed!
            if ("BOOKING_EXECUTION".equals(runKind)) {
                try {
                    var rr = bookingExec.reconcileRun(actor, tenantId, executionId, workerId, Duration.ofSeconds(15));
                    outcomeRef = rr.outcomeCode();
                } catch (BookingAgentException bae) {
                    throw new ExecutionException(bae.httpStatus(), bae.code(), bae.getMessage(), bae);
                }
            } else {
                try {
                    var rr = changeExec.reconcileChangeRun(actor, tenantId, executionId, workerId, Duration.ofSeconds(15));
                    outcomeRef = rr.outcomeCode();
                } catch (ChangeAgentException cae) {
                    throw new ExecutionException(cae.httpStatus(), cae.code(), cae.getMessage(), cae);
                }
            }
        }

        ExecutionSnapshot snap = getExecution(actor, tenantId, executionId);
        return new CommandOutcome(200, false, snap, snap.openChallenge());
    }

    // =========================================================================
    // Internal Helpers (Strict Five-Way Auth, Read-Only Projection, Idempotency)
    // =========================================================================

    private record BoundChallenge(String optionKind,long objectVersion,String viewDigest,String actionDigest,Instant expiresAt,String viewJson) {}

    private BoundChallenge renderBoundChallenge(Actor actor,UUID tenant,UUID run,String action,UUID option,UUID challenge,Instant deadline) {
        String aid=challenge.toString();
        String selectionSql = switch (action) {
            case "CREATE_HOLD" -> "SELECT EXISTS(SELECT 1 FROM schedule_plan WHERE tenant_id=? AND id=? AND agent_run_id=?)";
            case "CONFIRM" -> "SELECT EXISTS(SELECT 1 FROM agent_run WHERE tenant_id=? AND active_hold_id=? AND id=?)";
            default -> "SELECT EXISTS(SELECT 1 FROM appointment_change WHERE tenant_id=? AND id=? AND agent_run_id=? AND purpose='AGENT')";
        };
        if (!Boolean.TRUE.equals(jdbc.queryForObject(selectionSql,Boolean.class,tenant,option,run)))
            throw new ExecutionException(404,"OPTION_NOT_FOUND","Option not found for this execution");
        deadline = businessDeadlineInTx(tenant, action, option, deadline);
        try {
            if ("CREATE_HOLD".equals(action)) {
                var h=bookingExec.renderHoldView(actor,tenant,run,option,aid,deadline);
                return new BoundChallenge("PLAN",1,h.viewDigest(),h.holdAuthDigestH(),h.expiresAt(),h.viewJson());
            }
            if ("CONFIRM".equals(action)) {
                var c=bookingExec.renderConfirmView(actor,tenant,run,aid,deadline);
                if (!option.equals(c.holdId())) throw new ExecutionException(409,"HOLD_OPTION_MISMATCH","Active hold differs");
                return new BoundChallenge("HOLD",c.holdVersion(),c.viewDigest(),c.confirmAuthDigestC(),c.expiresAt(),c.viewJson());
            }
            var g=changeExec.renderChangeChallenge(actor,tenant,run,option,aid,deadline);
            if (!action.equals(g.action().name())) throw new ExecutionException(409,"CHANGE_ACTION_MISMATCH","Action differs");
            return new BoundChallenge("CHANGE",g.expectedVersion(),g.viewDigestV(),g.grantDigestG(),g.expiresAt(),g.viewJson());
        } catch (BookingAgentException e) { throw new ExecutionException(e.httpStatus(),e.code(),e.getMessage(),e); }
          catch (ChangeAgentException e) { throw new ExecutionException(e.httpStatus(),e.code(),e.getMessage(),e); }
    }

    /** Bound the displayed decision deadline to the frozen institution policy, without another connection. */
    private Instant businessDeadlineInTx(UUID tenant, String action, UUID option, Instant upperBound) {
        List<Map<String,Object>> rows;
        if (Set.of("CREATE_HOLD", "CONFIRM").contains(action)) {
            String source = "CREATE_HOLD".equals(action) ? "schedule_plan" : "booking_hold";
            rows = jdbc.queryForList("""
                SELECT i->>'serviceStartMicros' start_us, s.payload->'bookingPolicy'->>'min_lead_seconds' notice
                FROM %s p CROSS JOIN LATERAL jsonb_array_elements(p.canonical_plan->'items') i
                LEFT JOIN exam_rule_snapshot s ON s.tenant_id=p.tenant_id AND s.id=(i->>'ruleRef')::uuid
                WHERE p.tenant_id=? AND p.id=?
                """.formatted(source), tenant, option);
        } else {
            // Only the explicitly affected tasks contribute; completed/fixed tasks may be in the past.
            String notice = "CANCEL".equals(action) ? "cancellation_notice_seconds" : "reschedule_notice_seconds";
            rows = jdbc.queryForList("""
                SELECT slot->>'serviceStartMicros' start_us, s.payload->'bookingPolicy'->>? notice
                FROM appointment_change c CROSS JOIN LATERAL jsonb_array_elements(c.old_snapshot->'tasks') slot
                LEFT JOIN exam_task t ON t.tenant_id=c.tenant_id AND t.id=(slot->>'taskId')::uuid
                LEFT JOIN appointment a ON a.tenant_id=c.tenant_id AND a.id=c.appointment_id
                LEFT JOIN exam_order_rule_binding b ON b.tenant_id=a.tenant_id AND b.order_id=a.order_id
                    AND b.revision=a.order_revision AND b.item_id=t.item_id
                LEFT JOIN exam_rule_snapshot s ON s.tenant_id=b.tenant_id AND s.id=b.rule_ref
                WHERE c.tenant_id=? AND c.id=? AND c.affected_task_ids @> jsonb_build_array(slot->>'taskId')
                """, notice, tenant, option);
            if ("RESCHEDULE".equals(action)) {
                rows = new ArrayList<>(rows);
                rows.addAll(jdbc.queryForList("""
                    SELECT slot->>'serviceStartMicros' start_us, s.payload->'bookingPolicy'->>'min_lead_seconds' notice
                    FROM appointment_change c CROSS JOIN LATERAL jsonb_array_elements(c.new_snapshot->'tasks') slot
                    LEFT JOIN exam_task t ON t.tenant_id=c.tenant_id AND t.id=(slot->>'taskId')::uuid
                    LEFT JOIN appointment a ON a.tenant_id=c.tenant_id AND a.id=c.appointment_id
                    LEFT JOIN exam_order_rule_binding b ON b.tenant_id=a.tenant_id AND b.order_id=a.order_id
                        AND b.revision=a.order_revision AND b.item_id=t.item_id
                    LEFT JOIN exam_rule_snapshot s ON s.tenant_id=b.tenant_id AND s.id=b.rule_ref
                    WHERE c.tenant_id=? AND c.id=? AND c.affected_task_ids @> jsonb_build_array(slot->>'taskId')
                    """, tenant, option));
            }
        }
        if (rows.isEmpty()) throw new ExecutionException(409,"BUSINESS_DEADLINE_UNAVAILABLE","Frozen business deadline is unavailable");
        Instant deadline = upperBound;
        for (var row : rows) {
            if (row.get("start_us")==null || row.get("notice")==null)
                throw new ExecutionException(409,"BUSINESS_DEADLINE_UNAVAILABLE","Frozen business deadline is incomplete");
            Instant bound = com.medslot.infrastructure.booking.CanonicalHoldPlan.fromEpochMicros(Long.parseLong(row.get("start_us").toString()))
                .minusSeconds(Long.parseLong(row.get("notice").toString()));
            if (bound.isBefore(deadline)) deadline=bound;
        }
        return deadline;
    }

    private void lockExecutionJobInTx(UUID tenant,UUID run) {
        jdbc.queryForList("SELECT run_id FROM agent_run_job WHERE tenant_id=? AND run_id=? FOR UPDATE",tenant,run);
    }

    private ChallengeView readChallengeInTx(UUID tenant,UUID cid) {
        var c=jdbc.queryForMap("SELECT * FROM agent_execution_challenge WHERE tenant_id=? AND id=?",tenant,cid);
        String kind=c.get("option_kind").toString();
        UUID option=(UUID)c.get("PLAN".equals(kind)?"plan_id":"HOLD".equals(kind)?"hold_id":"change_id");
        String action=c.get("action").toString();
        String notice=switch(action) {case "CREATE_HOLD" -> NOTICE_CHALLENGE_HOLD;case "CONFIRM" -> NOTICE_CHALLENGE_CONFIRM;case "RESCHEDULE" -> NOTICE_CHALLENGE_RESCHEDULE;default -> NOTICE_CHALLENGE_CANCEL;};
        Instant exp=ts(c.get("expires_at"));
        String state=c.get("state").toString();
        if ("OPEN".equals(state) && !dbNowInTx().isBefore(exp)) state="EXPIRED";
        return new ChallengeView(cid,(UUID)c.get("run_id"),c.get("stage_version").toString(),action,kind,option,c.get("view_digest").toString(),exp,state,notice,parseJsonMap(c.get("display_view").toString()));
    }

    private static final class CommandReplay extends RuntimeException {
        final CommandOutcome outcome;
        CommandReplay(CommandOutcome outcome) { this.outcome=outcome; }
    }
    private static final class CommandRace extends RuntimeException {
        final AuthCtx auth;
        final UUID key;
        final String kind;
        final String digest;
        CommandRace(AuthCtx auth, UUID key, String kind, String digest) {
            this.auth=auth; this.key=key; this.kind=kind; this.digest=digest;
        }
    }
    private CommandOutcome replaySafe(Actor actor, UUID tenant, java.util.function.Supplier<CommandOutcome> work) {
        return replaySafe(actor,tenant,false,work);
    }
    private CommandOutcome replaySafe(Actor actor, UUID tenant, boolean explicitRecover, java.util.function.Supplier<CommandOutcome> work) {
        CommandOutcome out;
        try { out=work.get(); }
        catch (CommandReplay replay) { out=replay.outcome; }
        catch (CommandRace race) {
            // The losing root is already rolled back. Read and authenticate the actual committed winner.
            AuthCtx live=verifyPatientSelfAndSession(actor,tenant);
            out=checkCommandReplay(actor,tenant,live,race.key,race.kind,race.digest)
                .orElseThrow(() -> new ExecutionException(409,"COMMAND_WINNER_UNAVAILABLE","Retry original command"));
        }

        catch (BookingAgentException e) { throw new ExecutionException(e.httpStatus(),e.code(),e.getMessage(),e); }
        catch (ChangeAgentException e) { throw new ExecutionException(e.httpStatus(),e.code(),e.getMessage(),e); }
        catch (IdentityService.Denied e) { throw new ExecutionException(403,"UNAUTHORIZED","Original session no longer active",e); }
        if (out.replayed() && out.execution()!=null && out.execution().reconcileRequired()) {
            UUID run=out.execution().executionId();
            // Probe only. A command replay may reconcile a committed result, but never retry an uncommitted write.
            boolean committed=Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM agent_booking_action a
                    JOIN agent_tool_execution t ON t.tenant_id=a.tenant_id AND t.run_id=a.run_id AND t.action_id=a.action_id AND t.status='INTENT'
                    JOIN operation_receipt r
                    ON r.tenant_id=a.tenant_id AND r.principal_id=a.principal_id
                    AND r.idempotency_key=a.booking_key AND r.operation_type=CASE WHEN a.action_type='CANCEL_APPOINTMENT' THEN 'CANCEL' ELSE a.action_type END
                    WHERE a.tenant_id=? AND a.run_id=? AND a.action_type IN ('CREATE_HOLD','CONFIRM','RESCHEDULE','CANCEL_APPOINTMENT'))
                """,Boolean.class,tenant,run));
            if (committed || explicitRecover) {
                String worker="replay-"+UUID.randomUUID();
                try {
                    if ("BOOKING_EXECUTION".equals(out.execution().executionKind())) bookingExec.reconcileRun(actor,tenant,run,worker,Duration.ofSeconds(15));
                    else changeExec.reconcileChangeRun(actor,tenant,run,worker,Duration.ofSeconds(15));
                } catch (BookingAgentException e) {
                    if (!Set.of("JOB_NOT_CLAIMABLE","EXECUTION_LEASE_BUSY","RECONCILE_LEASE_BUSY").contains(e.code())) throw new ExecutionException(e.httpStatus(),e.code(),e.getMessage(),e);
                } catch (ChangeAgentException e) {
                    if (!Set.of("JOB_NOT_CLAIMABLE","EXECUTION_LEASE_BUSY","RECONCILE_LEASE_BUSY").contains(e.code())) throw new ExecutionException(e.httpStatus(),e.code(),e.getMessage(),e);
                }
                ExecutionSnapshot snap=getExecution(actor,tenant,run);
                out=new CommandOutcome(snap.reconcileRequired()?202:200,true,snap,out.challenge());
            }
        }
        return out;
    }
    private void guardCommandInTx(Actor actor,UUID tenant,AuthCtx auth,UUID key,String kind,String digest) {
        AuthCtx live=verifyPatientSelfAndSessionInTx(actor,tenant);
        if (!live.sessionRef().equals(auth.sessionRef())) throw new ExecutionException(403,"ORIGIN_SESSION_MISMATCH","Session changed");
        checkCommandReplay(actor,tenant,live,key,kind,digest).ifPresent(out -> { throw new CommandReplay(out); });
    }

    private AuthCtx verifyPatientSelfAndSession(Actor actor, UUID tenantId) {
        return rrReadOnlyTx.execute(st -> verifyPatientSelfAndSessionInTx(actor, tenantId));
    }

    private AuthCtx verifyPatientSelfAndSessionInTx(Actor actor, UUID tenantId) {
        if (actor == null || actor.id() == null || actor.sessionHash() == null) {
            throw new ExecutionException(401, "UNAUTHENTICATED", "Authentication required");
        }
        if (!tenantId.equals(actor.tenantId())) {
            throw new ExecutionException(403, "FORBIDDEN", "PATIENT role in target tenant required");
        }
        var rows = jdbc.queryForList("""
            SELECT p.patient_id, s.session_ref, s.expires_at
            FROM auth_session s
            JOIN principal p ON p.tenant_id = s.tenant_id AND p.id = s.principal_id AND p.active = true
            JOIN tenant t ON t.id = s.tenant_id AND t.active = true
            JOIN principal_role pr ON pr.tenant_id = p.tenant_id AND pr.principal_id = p.id AND pr.role = 'PATIENT'
            WHERE s.tenant_id = ? AND s.principal_id = ? AND s.token_hash = ?
              AND s.revoked_at IS NULL AND s.expires_at > clock_timestamp()
            LIMIT 1
            """, tenantId, actor.id(), actor.sessionHash());
        if (rows.isEmpty() || rows.getFirst().get("patient_id") == null || rows.getFirst().get("session_ref") == null) {
            throw new ExecutionException(401, "SESSION_INVALID", "Active PATIENT login session required");
        }
        var row = rows.getFirst();
        return new AuthCtx(actor.id(), (UUID) row.get("patient_id"), (UUID) row.get("session_ref"), ts(row.get("expires_at")));
    }

    private Map<String, Object> loadExecutionRunReadOnlyInTx(UUID tenantId, UUID executionId, AuthCtx auth) {
        var rows = jdbc.queryForList("""
            SELECT * FROM agent_run WHERE tenant_id = ? AND id = ?
            """, tenantId, executionId);
        if (rows.isEmpty()) throw new ExecutionException(404, "EXECUTION_NOT_FOUND", "Execution run not found");
        var r = rows.getFirst();
        String kind = Objects.toString(r.get("run_kind"), "");
        if (!"BOOKING_EXECUTION".equals(kind) && !"CHANGE_EXECUTION".equals(kind)) {
            throw new ExecutionException(404, "EXECUTION_NOT_FOUND", "Run is not an execution run");
        }
        if (!auth.principalId().equals(r.get("principal_id")) || !auth.patientId().equals(r.get("patient_id"))) {
            throw new ExecutionException(404, "EXECUTION_NOT_FOUND", "Execution run not found for patient");
        }
        UUID originRef = (UUID) r.get("origin_auth_session_ref");
        if (originRef == null) {
            throw new ExecutionException(403, "LEGACY_ISOLATED_EXECUTION", "Isolated execution run has no bound origin login session");
        }
        if (!auth.sessionRef().equals(originRef)) {
            throw new ExecutionException(403, "ORIGIN_SESSION_MISMATCH",
                "Execution belongs to a different login session; inspect committed appointments via standard booking endpoints");
        }
        return r;
    }

    private Map<String, Object> lockExecutionRunInTx(UUID tenantId, UUID executionId, AuthCtx auth) {
        var rows = jdbc.queryForList("""
            SELECT * FROM agent_run WHERE tenant_id = ? AND id = ? FOR UPDATE
            """, tenantId, executionId);
        if (rows.isEmpty()) throw new ExecutionException(404, "EXECUTION_NOT_FOUND", "Execution run not found");
        var r = rows.getFirst();
        String kind = Objects.toString(r.get("run_kind"), "");
        if (!"BOOKING_EXECUTION".equals(kind) && !"CHANGE_EXECUTION".equals(kind)) {
            throw new ExecutionException(404, "EXECUTION_NOT_FOUND", "Run is not an execution run");
        }
        if (!auth.principalId().equals(r.get("principal_id")) || !auth.patientId().equals(r.get("patient_id"))) {
            throw new ExecutionException(404, "EXECUTION_NOT_FOUND", "Execution run not found for patient");
        }
        UUID originRef = (UUID) r.get("origin_auth_session_ref");
        if (originRef == null || !auth.sessionRef().equals(originRef)) {
            throw new ExecutionException(403, "ORIGIN_SESSION_MISMATCH", "Execution belongs to a different login session");
        }
        return r;
    }

    private String lookupExecutionKindForOwner(UUID tenantId, UUID executionId, AuthCtx auth) {
        return rrReadOnlyTx.execute(st -> Objects.toString(loadExecutionRunReadOnlyInTx(tenantId, executionId, auth).get("run_kind"), ""));
    }

    private ExecutionSnapshot buildExecutionSnapshotReadOnlyInTx(UUID tenantId, Map<String, Object> r) {
        UUID execId = (UUID) r.get("id");
        String kind = Objects.toString(r.get("run_kind"), "");
        String rawStage = Objects.toString(r.get("booking_stage"), Objects.toString(r.get("phase"), "UNKNOWN"));
        String stage = rawStage;
        if ("WAIT_CONFIRM_AUTH".equals(rawStage)) {
            stage = "HELD";
        } else if ("CHANGE_APPLIED".equals(rawStage)) {
            UUID appliedChgId = (UUID) r.get("change_id");
            String cAct = appliedChgId == null ? null : jdbc.query(
                "SELECT action FROM appointment_change WHERE tenant_id = ? AND id = ?",
                (rs, n) -> rs.getString(1), tenantId, appliedChgId).stream().findFirst().orElse(null);
            stage = "CANCEL".equals(cAct) ? "CANCELLED" : "CHANGED";
        } else if ("BOOKED".equals(rawStage) && "BOOKED_EXTERNAL_CONFIRMED".equals(r.get("outcome_code"))) {
            stage = "BOOKED_EXTERNAL_CONFIRMED";
        }
        long stageVer = ((Number) r.get("stage_version")).longValue();
        UUID srcRunId = (UUID) r.get("source_run_id");
        UUID orderId = (UUID) r.get("order_id");
        UUID apptId = (UUID) r.get("appointment_id");
        UUID activeHoldId = (UUID) r.get("active_hold_id");
        UUID bookedApptId = (UUID) r.get("booked_appointment_id");
        String outcomeCode = r.get("outcome_code") == null ? null : r.get("outcome_code").toString();
        Instant updatedAt = ts(r.get("updated_at"));
        Instant dbNow = dbNowInTx();

        // Check active Hold expiry if present
        Instant activeHoldExp = null;
        if (activeHoldId != null) {
            var hRows = jdbc.queryForList("SELECT expires_at, state, version FROM booking_hold WHERE tenant_id=? AND id=?", tenantId, activeHoldId);
            if (!hRows.isEmpty()) activeHoldExp = ts(hRows.getFirst().get("expires_at"));
        }

        // Read-only receipt check for pending intents (ZERO writes!)
        boolean reconcileRequired = "HOLD_INTENT".equals(stage) || "CONFIRM_INTENT".equals(stage) || "AUTHORIZED_INTENT".equals(stage);

        // Load formal options (plans / hold / changes)
        List<OptionView> options = new ArrayList<>();
        if ("BOOKING_EXECUTION".equals(kind)) {
            if ("WAIT_HOLD_AUTH".equals(stage) && r.get("prepared_group_id") != null) {
                var pRows = jdbc.queryForList("""
                    SELECT id, rank, plan_digest, expires_at, state, canonical_plan::text AS cp
                    FROM schedule_plan
                    WHERE tenant_id = ? AND group_id = ? AND state = 'VERIFIED'
                    ORDER BY rank ASC
                    """, tenantId, r.get("prepared_group_id"));
                for (var pr : pRows) {
                    UUID pid = (UUID) pr.get("id");
                    int rank = ((Number) pr.get("rank")).intValue();
                    Instant exp = ts(pr.get("expires_at"));
                    options.add(new OptionView(pid, "PLAN", rank, Objects.toString(pr.get("plan_digest"), ""),
                        1L, exp, "正式预约方案 #" + rank + "（未占用号源）", Map.of("state", pr.get("state"))));
                }
            } else if ("HELD".equals(stage) && activeHoldId != null) {
                var hRows = jdbc.queryForList("SELECT plan_digest, version, expires_at, state FROM booking_hold WHERE tenant_id=? AND id=?",
                    tenantId, activeHoldId);
                if (!hRows.isEmpty()) {
                    var hr = hRows.getFirst();
                    options.add(new OptionView(activeHoldId, "HOLD", 1, Objects.toString(hr.get("plan_digest"), ""),
                        ((Number) hr.get("version")).longValue(), ts(hr.get("expires_at")),
                        "当前有效临时预占（尚未正式预约成功）", Map.of("state", hr.get("state"))));
                }
            }
        } else if ("CHANGE_EXECUTION".equals(kind)) {
            if ("PREVIEW_READY".equals(stage)) {
                var cRows = jdbc.queryForList("""
                    SELECT id, action, expected_version, plan_digest, expires_at, state, rank
                    FROM appointment_change
                    WHERE tenant_id = ? AND agent_run_id = ? AND purpose = 'AGENT' AND state = 'VERIFIED'
                    ORDER BY rank ASC NULLS LAST, created_at ASC
                    """, tenantId, execId);
                int idx = 1;
                for (var cr : cRows) {
                    UUID cid = (UUID) cr.get("id");
                    int rank = cr.get("rank") == null ? idx : ((Number) cr.get("rank")).intValue();
                    idx++;
                    String cAct = Objects.toString(cr.get("action"), "");
                    options.add(new OptionView(cid, "CHANGE", rank, Objects.toString(cr.get("plan_digest"), cid.toString()),
                        ((Number) cr.get("expected_version")).longValue(),
                        ts(cr.get("expires_at")),
                        "RESCHEDULE".equals(cAct) ? ("改约方案 #" + rank) : "全量合法剩余项取消方案",
                        Map.of("changeAction", cAct, "state", cr.get("state"))));
                }
            }
        }

        // Load OPEN challenge if any (NEVER mutates expires_at or state in GET!)
        ChallengeView openChallenge = null;
        var chRows = jdbc.queryForList("""
            SELECT * FROM agent_execution_challenge
            WHERE tenant_id = ? AND run_id = ? AND state = 'OPEN'
            LIMIT 1
            """, tenantId, execId);
        if (!chRows.isEmpty()) {
            var cr = chRows.getFirst();
            Instant cExp = ts(cr.get("expires_at"));
            String effState = cExp.isAfter(dbNow) ? "OPEN" : "EXPIRED";
            String cAct = Objects.toString(cr.get("action"), "");
            UUID optId = "PLAN".equals(cr.get("option_kind")) ? (UUID) cr.get("plan_id")
                : ("HOLD".equals(cr.get("option_kind")) ? (UUID) cr.get("hold_id") : (UUID) cr.get("change_id"));
            String notice = switch (cAct) {
                case "CREATE_HOLD" -> NOTICE_CHALLENGE_HOLD;
                case "CONFIRM" -> NOTICE_CHALLENGE_CONFIRM;
                case "RESCHEDULE" -> NOTICE_CHALLENGE_RESCHEDULE;
                default -> NOTICE_CHALLENGE_CANCEL;
            };
            openChallenge = new ChallengeView(
                (UUID) cr.get("id"), execId, Long.toString(((Number) cr.get("stage_version")).longValue()),
                cAct, Objects.toString(cr.get("option_kind"), ""), optId,
                Objects.toString(cr.get("view_digest"), ""), cExp, effState, notice,
                parseJsonMap(Objects.toString(cr.get("display_view"), "{}")));
        }

        // Clarification message if NEEDS_CLARIFICATION
        String clarifyMsg = null;
        if ("NEEDS_CLARIFICATION".equals(stage)) {
            var ckRows = jdbc.queryForList("""
                SELECT state->>'clarification' AS c FROM agent_checkpoint
                WHERE tenant_id = ? AND run_id = ? ORDER BY seq DESC LIMIT 1
                """, tenantId, execId);
            if (!ckRows.isEmpty() && ckRows.getFirst().get("c") != null) {
                clarifyMsg = ckRows.getFirst().get("c").toString();
            }
        }

        boolean terminal = Set.of("BOOKED", "BOOKED_EXTERNAL_CONFIRMED", "CHANGED", "CANCELLED", "STOPPED", "FAILED", "REJECTED", "EXPIRED", "NEEDS_CLARIFICATION").contains(stage);
        List<String> nextActions = computeNextLegalActions(kind, stage, openChallenge != null && "OPEN".equals(openChallenge.state()));
        String notice = switch (stage) {
            case "WAIT_HOLD_AUTH" -> NOTICE_PREPARED_NOT_HELD;
            case "HELD" -> NOTICE_HOLD_NOT_BOOKED;
            case "BOOKED" -> "正式预约已确认成功";
            case "BOOKED_EXTERNAL_CONFIRMED" -> "该预占已通过普通预约渠道确认成功";
            case "CHANGED" -> "原子改约已完成";
            case "CANCELLED" -> "合法剩余检查项已取消";
            case "STOPPED" -> "执行流程已停止（不影响已确认的正式预约）";
            default -> reconcileRequired ? "动作结果待权威对账，请通过恢复接口核清" : "请按当前阶段指引操作";
        };

        if("HOLD_COOLDOWN".equals(outcomeCode)) {
            var reasons=jdbc.queryForList("SELECT result_payload->>'retryAt' retry_at FROM agent_tool_execution WHERE tenant_id=? AND run_id=? AND tool_name='CREATE_HOLD' AND result_payload->>'code'='HOLD_COOLDOWN' ORDER BY updated_at DESC LIMIT 1",tenantId,execId);
            if(!reasons.isEmpty())notice="HOLD_COOLDOWN; retryAt="+reasons.getFirst().get("retry_at")+"; OFFLINE_SERVICE_DESK";
        }

        return new ExecutionSnapshot(
            execId, kind, stage, Long.toString(stageVer), srcRunId, orderId, apptId,
            activeHoldId, activeHoldExp, bookedApptId, outcomeCode, terminal, reconcileRequired,
            notice, nextActions, List.copyOf(options), openChallenge, clarifyMsg, updatedAt);
    }

    private static List<String> computeNextLegalActions(String kind, String stage, boolean hasOpenChallenge) {
        if (hasOpenChallenge) return List.of("DECIDE_ACCEPT", "DECIDE_REJECT", "ISSUE_CHALLENGE", "STOP");
        return switch (stage) {
            case "WAIT_HOLD_AUTH" -> List.of("ISSUE_CHALLENGE_CREATE_HOLD", "STOP");
            case "HELD" -> List.of("ISSUE_CHALLENGE_CONFIRM", "STOP");
            case "PREVIEW_READY" -> List.of("ISSUE_CHALLENGE_CHANGE", "STOP");
            case "HOLD_INTENT", "CONFIRM_INTENT", "CHANGE_INTENT" -> List.of("RECOVER", "STOP");
            default -> List.of();
        };
    }

    private Optional<CommandOutcome> checkCommandReplay(
        Actor actor, UUID tenantId, AuthCtx auth, UUID idempotencyKey, String expectedKind, String expectedDigest
    ) {
        var rows = jdbc.queryForList("""
            SELECT request_digest, origin_auth_session_ref, command_kind, run_id, challenge_id, http_status
            FROM agent_execution_command
            WHERE tenant_id = ? AND principal_id = ? AND idempotency_key = ?
            """, tenantId, auth.principalId(), idempotencyKey);
        if (rows.isEmpty()) return Optional.empty();
        var row = rows.getFirst();
        if (!auth.sessionRef().equals(row.get("origin_auth_session_ref"))) {
            throw new ExecutionException(403, "ORIGIN_SESSION_MISMATCH", "Command belongs to a different login session");
        }
        if (!expectedKind.equals(row.get("command_kind")) || !expectedDigest.equals(row.get("request_digest"))) {
            throw new ExecutionException(409, "IDEMPOTENCY_KEY_REUSED",
                "Idempotency-Key was already used with a different command or payload");
        }
        UUID runId = (UUID) row.get("run_id");
        int httpStatus = ((Number) row.get("http_status")).intValue();
        ExecutionSnapshot snap = runId != null ? getExecution(actor, tenantId, runId) : null;
        UUID cid=(UUID)row.get("challenge_id");
        ChallengeView original = cid==null?null:readChallengeInTx(tenantId,cid);
        if (snap!=null) httpStatus=snap.reconcileRequired() || "INIT".equals(snap.stage())?202:
            ("PREPARE_CHANGE".equals(expectedKind) && Set.of("NEEDS_CLARIFICATION","STOPPED").contains(snap.stage())?200:
            Set.of("PREPARE_BOOKING","PREPARE_CHANGE","ISSUE_CHALLENGE").contains(expectedKind)?201:200);
        return Optional.of(new CommandOutcome(httpStatus,true,snap,original));
    }

    private void insertCommandInTx(
        UUID tenantId, AuthCtx auth, UUID idempotencyKey, String cmdDigest, String cmdKind,
        UUID runId, UUID challengeId, String outcomeRef, int httpStatus, String responseStage
    ) {
        int inserted = jdbc.update("""
            INSERT INTO agent_execution_command(
                tenant_id, principal_id, idempotency_key, request_digest, origin_auth_session_ref,
                command_kind, run_id, challenge_id, outcome_ref, http_status, response_stage)
            VALUES (?,?,?,?,?,?,?,?,?,?,?)
            ON CONFLICT (tenant_id, principal_id, idempotency_key) DO NOTHING
            """,
            tenantId, auth.principalId(), idempotencyKey, cmdDigest, auth.sessionRef(),
            cmdKind, runId, challengeId, outcomeRef, httpStatus, responseStage);
        if (inserted!=1) throw new CommandRace(auth,idempotencyKey,cmdKind,cmdDigest);
    }

    private Instant[] readSourceCheckpointWindow(UUID tenantId, UUID sourceRunId, long ckptSeq) {
        var rows = jdbc.queryForList("""
            SELECT state->>'queryWindowStart' AS ws, state->>'queryWindowEnd' AS we
            FROM agent_checkpoint WHERE tenant_id = ? AND run_id = ? AND seq = ?
            """, tenantId, sourceRunId, ckptSeq);
        if (rows.isEmpty() || rows.getFirst().get("ws") == null || rows.getFirst().get("we") == null) return null;
        return new Instant[]{ Instant.parse(rows.getFirst().get("ws").toString()), Instant.parse(rows.getFirst().get("we").toString()) };
    }

    private void verifyAppointmentOwnershipAndVersion(UUID tenantId, UUID patientId, UUID appointmentId, long expectedVersion) {
        var rows = jdbc.queryForList("""
            SELECT patient_id, version, status FROM appointment WHERE tenant_id = ? AND id = ?
            """, tenantId, appointmentId);
        if (rows.isEmpty() || !patientId.equals(rows.getFirst().get("patient_id"))) {
            throw new ExecutionException(404, "APPOINTMENT_NOT_FOUND", "Appointment not found for patient");
        }
        long ver = ((Number) rows.getFirst().get("version")).longValue();
        if (ver != expectedVersion) {
            throw new ExecutionException(409, "APPOINTMENT_VERSION_MISMATCH",
                "Expected appointment version=" + expectedVersion + " but was " + ver);
        }
    }

    private ZoneId resolveAppointmentZone(UUID tenantId, UUID appointmentId) {
        var rows = jdbc.queryForList("""
            SELECT DISTINCT (s.payload->'bookingPolicy'->>'zone_id') AS z
            FROM appointment a
            JOIN exam_order_rule_binding b ON b.tenant_id = a.tenant_id AND b.order_id = a.order_id AND b.revision = a.order_revision
            JOIN exam_rule_snapshot s ON s.tenant_id = b.tenant_id AND s.id = b.rule_ref
            WHERE a.tenant_id = ? AND a.id = ?
            """, tenantId, appointmentId);
        if (rows.size() == 1 && rows.getFirst().get("z") != null && !rows.getFirst().get("z").toString().isBlank()) {
            return ZoneId.of(rows.getFirst().get("z").toString());
        }
        throw new ExecutionException(409,"INSTITUTION_ZONE_UNAVAILABLE","Appointment rules have missing or conflicting timezones");
    }

    private Instant dbNowInTx() {
        return jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
    }

    private static Instant minInstant(Instant a, Instant b, Instant c) {
        Instant m = a.isBefore(b) ? a : b;
        return m.isBefore(c) ? m : c;
    }

    private static Instant ts(Object o) {
        if (o == null) return null;
        if (o instanceof OffsetDateTime odt) return odt.toInstant();
        if (o instanceof java.sql.Timestamp t) return t.toInstant();
        return Instant.parse(o.toString());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseJsonMap(String json) {
        try {
            if (json == null || json.isBlank()) return Map.of();
            return JSON.readValue(json, Map.class);
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static String toJson(Object o) {
        try {
            return JSON.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalStateException("JSON serialization failed", e);
        }
    }
}
