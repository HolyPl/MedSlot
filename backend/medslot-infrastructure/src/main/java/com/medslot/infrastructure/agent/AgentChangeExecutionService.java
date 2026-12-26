package com.medslot.infrastructure.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.medslot.domain.agent.AgentChangeAuthStateMachine;
import com.medslot.domain.agent.AgentChangeAuthStateMachine.*;
import com.medslot.domain.agent.AgentRunStateMachine;
import com.medslot.domain.agent.AgentRunStateMachine.TrustedContextKey;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.availability.OrderCandidateFacade.PatientConstraintInput;
import com.medslot.infrastructure.booking.AppointmentChangeService;
import com.medslot.infrastructure.booking.AppointmentChangeService.*;
import com.medslot.infrastructure.booking.CanonicalHoldPlan;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.HoldException;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.identity.IdentityService.Self;
import java.time.*;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * D-M08-04 r1 (§2–§5): Isolated patient-authorized appointment reschedule & cancel execution
 * with persistent pre-TB attempt tickets, purpose='AGENT' isolation, and receipt-based unknown recovery.
 *
 * <p>Strictly NOT a Spring production bean and exposes NO HTTP endpoints.
 * Reuses Module 4 AppointmentChangeService shared tx kernel (GiST exclusion, net stock/quota delta,
 * V47 booking_span_guard, waitlist revocation, operation_receipt, and TransactionalOutbox).
 */
public final class AgentChangeExecutionService {

    private static final ObjectMapper MAPPER = new ObjectMapper()
        .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    public enum ChangeExecFaultPoint {
        AFTER_T1,
        BEFORE_TB_COMMIT,
        AFTER_TB_BEFORE_T2,
        BEFORE_T2_FINAL_COMMIT,
        AFTER_T2
    }

    @FunctionalInterface
    public interface ChangeExecFaultHook {
        void onStage(ChangeExecFaultPoint point);
    }

    public static final class ChangeAgentException extends RuntimeException {
        private final int httpStatus;
        private final String code;

        public ChangeAgentException(int httpStatus, String code, String message) {
            super(message);
            this.httpStatus = httpStatus;
            this.code = code;
        }

        public ChangeAgentException(int httpStatus, String code, String message, Throwable cause) {
            super(message, cause);
            this.httpStatus = httpStatus;
            this.code = code;
        }

        public int httpStatus() { return httpStatus; }
        public String code() { return code; }
    }

    public record PreparedChangeResult(
        UUID executionRunId,
        UUID sessionId,
        UUID appointmentId,
        long expectedVersion,
        ChangeIntent intent,
        ChangeAction action,
        ChangeStage stage,
        UUID groupId,
        String solverPath,
        List<ChangePlanCandidateView> plans,
        String clarificationMessage,
        boolean replayed
    ) {}

    public record ChangeGrantChallenge(
        UUID executionRunId,
        long stageVersion,
        String actionId,
        ChangeAction action,
        UUID appointmentId,
        long expectedVersion,
        UUID changeId,
        String planDigest,
        String sourceDigestP,
        Instant expiresAt,
        String viewJson,
        String viewDigestV,
        String grantDigestG
    ) {}

    public record AuthorizedChangeReceipt(
        UUID executionRunId,
        String actionId,
        ChangeAction action,
        String operationKeyW,
        UUID bookingKey,
        String grantDigestG,
        long stageVersion,
        boolean replayed
    ) {}

    public record ClaimedChangeLease(
        UUID executionRunId,
        String workerId,
        long fence,
        Instant leaseUntil,
        ChangeStage stage
    ) {}

    public record ChangeStepResult(
        UUID executionRunId,
        ChangeStage stage,
        String phase,
        ChangeAction action,
        UUID bookingKey,
        UUID appointmentId,
        UUID changeId,
        long resultVersion,
        String appointmentStatus,
        String outcomeCode,
        boolean recoveredFromReceipt
    ) {}

    public record StopChangeRunResult(
        UUID executionRunId,
        boolean stopped,
        String reason,
        ChangeStage stage,
        UUID protectedAppointmentId
    ) {}

    public record ChangeStatusView(
        UUID executionRunId,
        UUID appointmentId,
        long expectedVersion,
        String phase,
        ChangeStage stage,
        long stageVersion,
        UUID changeId,
        String outcomeCode,
        String liveAppointmentStatus,
        long liveAppointmentVersion
    ) {}

    private final DataSource dataSource;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate shortTx;
    private final IdentityService identity;
    private final AppointmentChangeService changeService;

    public AgentChangeExecutionService(
        DataSource dataSource,
        IdentityService identity,
        AppointmentChangeService changeService
    ) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.jdbc = new JdbcTemplate(dataSource);
        this.shortTx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.identity = Objects.requireNonNull(identity, "identity");
        this.changeService = Objects.requireNonNull(changeService, "changeService");
    }

    // =========================================================================
    // 0. Deterministic Chinese Change Intent Classification (§2.1)
    // =========================================================================

    public static ChangeIntent classifyChineseIntent(String utterance) {
        if (utterance == null || utterance.isBlank()) return ChangeIntent.CLARIFY;
        String u = utterance.trim();
        // Explicit STOP_RUN phrases MUST NEVER be confused with formal appointment cancellation!
        if (u.contains("停止对话") || u.contains("停止会话") || u.contains("停止这次")
            || u.contains("取消本次操作") || u.contains("不用改了") || u.contains("不改了")
            || u.contains("停止本次") || u.contains("算了")) {
            return ChangeIntent.STOP_RUN;
        }
        boolean hasCancel = u.contains("取消预约") || u.contains("退约") || u.contains("取消检查")
            || u.contains("取消剩余") || u.contains("全部取消") || u.contains("取消");
        boolean hasResched = u.contains("改约") || u.contains("改到") || u.contains("调整时间")
            || u.contains("换个时间") || u.contains("推迟") || u.contains("提前") || u.contains("重排");
        if (hasCancel && hasResched) return ChangeIntent.CLARIFY;
        if (hasResched) return ChangeIntent.RESCHEDULE;
        if (hasCancel) return ChangeIntent.CANCEL_APPOINTMENT;
        if (u.contains("查询") || u.contains("看看") || u.contains("状态")) return ChangeIntent.QUERY;
        return ChangeIntent.CLARIFY;
    }

    // =========================================================================
    // 1. START & PREVIEW CHANGE (supports ordinary non-Agent appointments too!)
    // =========================================================================

    public PreparedChangeResult startAndPreviewChange(
        Actor actor, UUID tenantId, UUID sessionId, UUID appointmentId,
        String commandId, String utterance,
        List<UUID> requestedTaskIds,
        Instant windowStart, Instant windowEnd,
        PatientConstraintInput explicitConstraints,
        RoutingMode routingMode
    ) {
        requireNonNull(actor, "actor");
        requireNonNull(tenantId, "tenantId");
        requireNonNull(sessionId, "sessionId");
        requireNonNull(appointmentId, "appointmentId");
        requireNonBlank(commandId, "commandId");
        if (!actor.tenantId().equals(tenantId)) {
            throw new ChangeAgentException(404, "OUT_OF_SCOPE", "cross-tenant startAndPreviewChange rejected");
        }
        RoutingMode mode = routingMode == null ? RoutingMode.AUTO : routingMode;
        ChangeIntent intent = classifyChineseIntent(utterance);

        Self self = requirePatientSelf(actor, tenantId);
        ApptSnapshot snap = loadAppointmentSnapshot(jdbc, tenantId, self.patientId(), appointmentId);

        if (intent == ChangeIntent.STOP_RUN) {
            return new PreparedChangeResult(null, sessionId, appointmentId, snap.version(),
                ChangeIntent.STOP_RUN, null, ChangeStage.STOPPED, null, null, List.of(),
                "已停止本次会话操作，您的正式预约未做任何变更。", false);
        }
        if (intent == ChangeIntent.QUERY) {
            return new PreparedChangeResult(null, sessionId, appointmentId, snap.version(),
                ChangeIntent.QUERY, null, ChangeStage.INIT, null, null, List.of(),
                "当前预约状态=" + snap.status() + "，版本=" + snap.version(), false);
        }
        if (intent == ChangeIntent.CLARIFY) {
            UUID clarRunId = persistClarificationRun(actor, tenantId, sessionId, snap, commandId,
                "请明确您要改约、取消全部剩余检查，还是停止本次会话。");
            return new PreparedChangeResult(clarRunId, sessionId, appointmentId, snap.version(),
                ChangeIntent.CLARIFY, null, ChangeStage.NEEDS_CLARIFICATION, null, null, List.of(),
                "请明确您要改约、取消全部剩余检查，还是停止本次会话。", false);
        }

        ChangeAction action = intent == ChangeIntent.CANCEL_APPOINTMENT ? ChangeAction.CANCEL : ChangeAction.RESCHEDULE;
        TargetValidationResult tv = AgentChangeAuthStateMachine.validateTargetSet(action, snap.tasks(), requestedTaskIds);
        if (!tv.valid()) {
            if (tv.needsClarification()) {
                UUID clarRunId = persistClarificationRun(actor, tenantId, sessionId, snap, commandId, tv.code());
                return new PreparedChangeResult(clarRunId, sessionId, appointmentId, snap.version(),
                    intent, action, ChangeStage.NEEDS_CLARIFICATION, null, null, List.of(), tv.code(), false);
            }
            throw new ChangeAgentException(409, tv.code(), "Invalid target set: " + tv.code());
        }

        // Create CHANGE_EXECUTION run first (INIT) so appointment_change.agent_run_id FK references it!
        UUID execRunId = createInitialChangeRun(actor, tenantId, sessionId, snap);

        // Build constraints from Chinese utterance if caller didn't pass explicitConstraints
        PatientConstraintInput effectiveConstraints = explicitConstraints;
        if (action == ChangeAction.RESCHEDULE && effectiveConstraints == null) {
            effectiveConstraints = buildConstraintsFromChineseUtterance(
                jdbc, tenantId, snap, tv.targetSetM(), utterance, windowStart, windowEnd);
        }

        String opAction = action == ChangeAction.CANCEL ? AppointmentChangeService.OP_CANCEL : AppointmentChangeService.OP_RESCHEDULE;
        String reason = "AGENT_" + opAction + ":" + (utterance == null ? "" : utterance.substring(0, Math.min(80, utterance.length())));
        ChangePlanRequest req = new ChangePlanRequest(
            opAction, snap.version(), reason,
            action == ChangeAction.CANCEL ? List.of() : new ArrayList<>(tv.targetSetM()),
            windowStart, windowEnd, effectiveConstraints);

        GenerateChangePlansResult gen;
        try {
            gen = changeService.generateChangePlansForPurpose(
                actor, tenantId, appointmentId, req, mode, "AGENT", execRunId);
        } catch (HoldException hex) {
            markRunConflict(actor, tenantId, execRunId, hex.code().name());
            throw translateHoldException(hex);
        } catch (IdentityService.NotFound nf) {
            throw new ChangeAgentException(404, "NOT_FOUND", "Appointment not found", nf);
        }

        if (!"FEASIBLE".equals(gen.status()) || gen.plans().isEmpty()) {
            markRunConflict(actor, tenantId, execRunId, gen.status());
            throw new ChangeAgentException(409, "CHANGE_PREVIEW_INFEASIBLE",
                "Change preview yielded no feasible candidates: " + gen.status());
        }

        // Record PREPARE_CHANGE tool execution + PREVIEW_READY checkpoint in a single short tx
        ChangeContextKey ctxKey = new ChangeContextKey(
            tenantId, self.principalId(), self.patientId(), sessionId, execRunId,
            appointmentId, snap.holdId(), snap.orderId(), snap.orderRevision());
        String sourceDigestP = AgentChangeAuthStateMachine.computeChangeSourceDigestP(
            ctxKey, action, snap.version(), snap.tasks(), tv.targetSetM(), tv.fixedSetF(),
            snap.policyDigest(), IdentityService.digest("CHG_CONSTR:" + Objects.toString(utterance, "")),
            "primary", windowStart, windowEnd, 1L);
        String plansDigest = computePreparedChangePlansDigest(gen.groupId(), gen.plans());

        final GenerateChangePlansResult finalGen = gen;
        try {
            identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
                JdbcTemplate txJdbc = ctx.jdbc();
                Self txSelf = ctx.identity();
                AuthSessionInfo authSess = loadActiveAuthSessionInTx(txJdbc, tenantId, actor);
                Instant dbNow = dbNow(txJdbc);
                Instant minExp = finalGen.plans().stream().map(ChangePlanCandidateView::expiresAt)
                    .min(Instant::compareTo).orElse(dbNow.plusSeconds(300));

                String actionId = "prepchg:" + commandId;
                String opKey = AgentChangeAuthStateMachine.computeChangeWriteKeyW(
                    ctxKey, action, actionId, sourceDigestP);
                String reqDigest = IdentityService.digest("PREP_CHG_REQ:" + execRunId + ":" + sourceDigestP + ":" + plansDigest);
                String resPayload = toJson(Map.of(
                    "groupId", finalGen.groupId().toString(),
                    "plansDigest", plansDigest,
                    "sourceDigestP", sourceDigestP,
                    "solverPath", Objects.toString(finalGen.solverPath(), "JAVA"),
                    "planIds", finalGen.plans().stream().map(p -> p.planId().toString()).toList()));
                String resDigest = IdentityService.digest("PREP_CHG_RES:" + resPayload);

                txJdbc.update("""
                    INSERT INTO agent_tool_execution(
                        tenant_id, run_id, action_id, operation_key, tool_name, input_digest,
                        ir_version, context_digest, status, attempt, fence, result_ref, result_digest, result_payload)
                    VALUES (?,?,?,?,'PREPARE_CHANGE',?,1,?,'VERIFIED',1,1,?,?,?::jsonb)
                    """, tenantId, execRunId, actionId, opKey, reqDigest, sourceDigestP,
                    "chg_group:" + finalGen.groupId(), resDigest, resPayload);

                txJdbc.update("""
                    INSERT INTO agent_booking_action(
                        tenant_id, run_id, action_id, stage_version, source_run_id, principal_id, patient_id,
                        order_id, order_revision, action_type, command_id, request_digest,
                        plan_id, hold_id, binding_digest, view_digest, expires_at,
                        status, consumed_at, operation_key, booking_key, result_ref,
                        auth_session_ref, auth_session_expires_at, expected_hold_version,
                        appointment_id, change_id, source_digest)
                    VALUES (?,?,?,1,NULL,?,?,?,?, 'PREPARE_CHANGE',?,?,NULL,NULL,?,?,?,'CONSUMED',clock_timestamp(),?,NULL,?,?,?,?,?,?,?)
                    """, tenantId, execRunId, actionId, txSelf.principalId(), txSelf.patientId(),
                    snap.orderId(), snap.orderRevision(), commandId, reqDigest,
                    plansDigest, resDigest, OffsetDateTime.ofInstant(minExp, ZoneOffset.UTC),
                    opKey, "chg_group:" + finalGen.groupId(),
                    authSess.sessionRef(), OffsetDateTime.ofInstant(authSess.expiresAt(), ZoneOffset.UTC),
                    snap.version(), appointmentId, finalGen.plans().getFirst().planId(), sourceDigestP);

                txJdbc.update("""
                    UPDATE agent_run
                    SET phase = 'PREVIEW_READY', booking_stage = 'PREVIEW_READY',
                        stage_version = 2, run_version = run_version + 1,
                        head_seq = 2, checkpoint_seq = 2,
                        prepared_group_id = ?, prepared_plans_digest = ?, updated_at = clock_timestamp()
                    WHERE tenant_id = ? AND id = ?
                    """, finalGen.groupId(), plansDigest, tenantId, execRunId);

                String prevDig = loadCheckpointDigest(txJdbc, tenantId, execRunId, 1L);
                Map<String, Object> ckpt = new LinkedHashMap<>();
                ckpt.put("stage", ChangeStage.PREVIEW_READY.name());
                ckpt.put("stageVersion", 2L);
                ckpt.put("appointmentId", appointmentId.toString());
                ckpt.put("expectedVersion", snap.version());
                ckpt.put("action", action.name());
                ckpt.put("sourceDigestP", sourceDigestP);
                ckpt.put("zoneId", snap.zoneId());
                ckpt.put("preparedGroupId", finalGen.groupId().toString());
                ckpt.put("preparedPlansDigest", plansDigest);
                appendEventAndCheckpointInTx(txJdbc, tenantId, execRunId, 2L, "PREPARE_CHANGE",
                    commandId, reqDigest, "chg_group:" + finalGen.groupId(), ckpt, prevDig);
                return null;
            });
        } catch (IdentityService.Denied d) {
            throw new ChangeAgentException(403, "UNAUTHORIZED", d.getMessage(), d);
        } catch (IdentityService.ClockUncertain cu) {
            throw new ChangeAgentException(503, "CLOCK_UNCERTAIN", cu.getMessage(), cu);
        }

        return new PreparedChangeResult(execRunId, sessionId, appointmentId, snap.version(),
            intent, action, ChangeStage.PREVIEW_READY, finalGen.groupId(), finalGen.solverPath(),
            finalGen.plans(), null, false);
    }

    // =========================================================================
    // 2. RENDER TRUSTED CHANGE CHALLENGE (P / V / G) (§3.4 & §4)
    // =========================================================================

    public ChangeGrantChallenge renderChangeChallenge(
        Actor actor, UUID tenantId, UUID execRunId, UUID changeId, String actionId, Instant authExpiresAt
    ) {
        requireNonNull(actor, "actor");
        requireNonNull(tenantId, "tenantId");
        requireNonNull(execRunId, "execRunId");
        requireNonNull(changeId, "changeId");
        requireNonBlank(actionId, "actionId");
        requireNonNull(authExpiresAt, "authExpiresAt");
        if (!actor.tenantId().equals(tenantId)) {
            throw new ChangeAgentException(404, "OUT_OF_SCOPE", "cross-tenant renderChangeChallenge rejected");
        }

        Self self = requirePatientSelf(actor, tenantId);
        return shortTx.execute(status -> {
            JdbcTemplate txJdbc = jdbc;
            Instant dbNow = dbNow(txJdbc);
            AuthSessionInfo authSess = loadActiveAuthSessionInTx(txJdbc, tenantId, actor);
            ChangeRunRow run = loadChangeRunForPatient(txJdbc, tenantId, self, execRunId, false);
            if (run.stage() != ChangeStage.PREVIEW_READY && run.stage() != ChangeStage.AWAITING_EXPLICIT_CONFIRMATION) {
                throw new ChangeAgentException(409, "INVALID_STAGE",
                    "Cannot render change challenge in stage " + run.stage());
            }
            PreviewCkptMeta meta = loadPreviewMeta(txJdbc, tenantId, execRunId);
            ChangePlanDbRow chRow = loadVerifiedAgentChangePlan(txJdbc, tenantId, self, execRunId, run.appointmentId(), changeId, false);
            if (!dbNow.isBefore(chRow.expiresAt())) {
                throw new ChangeAgentException(409, "CHANGE_PLAN_EXPIRED", "appointment_change plan expired");
            }
            Instant boundExp = CanonicalHoldPlan.truncateToMicros(minInstant(chRow.expiresAt(), authSess.expiresAt(), authExpiresAt));
            if (!dbNow.isBefore(boundExp)) {
                throw new ChangeAgentException(409, "AUTH_EXPIRED", "authorization deadline already passed");
            }

            ChangeAction action = AppointmentChangeService.OP_CANCEL.equals(chRow.action())
                ? ChangeAction.CANCEL : ChangeAction.RESCHEDULE;
            String viewJson = buildTrustedChangeViewJson(chRow, boundExp, meta.zoneId());
            String viewDigestV = AgentChangeAuthStateMachine.computeChangeViewDigestV(meta.sourceDigestP(), viewJson);
            String grantDigestG = AgentChangeAuthStateMachine.computeChangeGrantDigestG(
                meta.sourceDigestP(), viewDigestV, action,
                chRow.changeId(), chRow.planDigest(), actionId, run.stageVersion(),
                authSess.sessionRef(), boundExp);

            return new ChangeGrantChallenge(execRunId, run.stageVersion(), actionId, action,
                chRow.appointmentId(), chRow.expectedVersion(), chRow.changeId(), chRow.planDigest(),
                meta.sourceDigestP(), boundExp, viewJson, viewDigestV, grantDigestG);
        });
    }

    // =========================================================================
    // 3. AUTHORIZE CHANGE (T1: One-Time Explicit Authorization) (§4)
    // =========================================================================

    public AuthorizedChangeReceipt authorizeChange(
        Actor actor, UUID tenantId, UUID execRunId, String commandId, String actionId,
        UUID changeId, String providedGrantG, String providedViewV, Instant expiresAt, Instant authExpiresAt
    ) {
        requireNonNull(actor, "actor");
        requireNonNull(tenantId, "tenantId");
        requireNonNull(execRunId, "execRunId");
        requireNonBlank(commandId, "commandId");
        requireNonBlank(actionId, "actionId");
        requireNonNull(changeId, "changeId");
        requireNonBlank(providedGrantG, "providedGrantG");
        requireNonBlank(providedViewV, "providedViewV");
        requireNonNull(expiresAt, "expiresAt");
        requireNonNull(authExpiresAt, "authExpiresAt");
        if (!actor.tenantId().equals(tenantId)) {
            throw new ChangeAgentException(404, "OUT_OF_SCOPE", "cross-tenant authorizeChange rejected");
        }

        Instant truncExp = CanonicalHoldPlan.truncateToMicros(expiresAt);
        String reqDigest = IdentityService.digest("AUTH_CHG:" + tenantId + ":" + actor.id() + ":" + execRunId
            + ":" + actionId + ":" + changeId + ":" + providedGrantG + ":" + providedViewV + ":" + truncExp);

        try {
            return identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
                JdbcTemplate txJdbc = ctx.jdbc();
                Self self = ctx.identity();
                Instant dbNow = dbNow(txJdbc);
                AuthSessionInfo authSess = loadActiveAuthSessionInTx(txJdbc, tenantId, actor);

                JobRow job = lockJob(txJdbc, tenantId, execRunId);
                ChangeRunRow run = loadChangeRunForPatient(txJdbc, tenantId, self, execRunId, true);

                Optional<AuthorizedChangeReceipt> replay = findAuthorizedChangeByCommandId(
                    txJdbc, tenantId, execRunId, commandId, reqDigest);
                if (replay.isPresent()) return replay.get();

                if (run.stage() != ChangeStage.PREVIEW_READY && run.stage() != ChangeStage.AWAITING_EXPLICIT_CONFIRMATION) {
                    throw new ChangeAgentException(409, "INVALID_STAGE",
                        "Cannot authorize change in stage " + run.stage());
                }

                PreviewCkptMeta meta = loadPreviewMeta(txJdbc, tenantId, execRunId);
                ChangePlanDbRow chRow = loadVerifiedAgentChangePlan(txJdbc, tenantId, self, execRunId, run.appointmentId(), changeId, true);

                Instant maxAllowedExp = minInstant(chRow.expiresAt(), authSess.expiresAt(), authExpiresAt);
                if (truncExp.isAfter(maxAllowedExp)) {
                    throw new ChangeAgentException(409, "GRANT_EXPIRY_EXCEEDS_BOUND",
                        "expiresAt exceeds change_plan/auth_session/auth upper bound");
                }
                if (!dbNow.isBefore(truncExp)) {
                    throw new ChangeAgentException(409, "GRANT_EXPIRED", "Change authorization already expired");
                }

                // Re-verify live appointment version & status under lock
                var aRow = txJdbc.queryForMap(
                    "SELECT status, version FROM appointment WHERE tenant_id=? AND id=? AND patient_id=? FOR SHARE",
                    tenantId, run.appointmentId(), self.patientId());
                long liveVer = ((Number) aRow.get("version")).longValue();
                if (liveVer != chRow.expectedVersion()) {
                    throw new ChangeAgentException(409, "APPOINTMENT_VERSION_DRIFTED",
                        "Appointment version drifted from " + chRow.expectedVersion() + " to " + liveVer);
                }

                ChangeAction action = AppointmentChangeService.OP_CANCEL.equals(chRow.action())
                    ? ChangeAction.CANCEL : ChangeAction.RESCHEDULE;
                String expectedViewJson = buildTrustedChangeViewJson(chRow, truncExp, meta.zoneId());
                String expectedV = AgentChangeAuthStateMachine.computeChangeViewDigestV(meta.sourceDigestP(), expectedViewJson);
                if (!expectedV.equals(providedViewV)) {
                    throw new ChangeAgentException(409, "CHANGE_VIEW_DIGEST_MISMATCH",
                        "Provided viewDigestV does not match live authoritative PG appointment_change view");
                }
                String expectedG = AgentChangeAuthStateMachine.computeChangeGrantDigestG(
                    meta.sourceDigestP(), expectedV, action,
                    chRow.changeId(), chRow.planDigest(), actionId, run.stageVersion(),
                    authSess.sessionRef(), truncExp);
                if (!expectedG.equals(providedGrantG)) {
                    throw new ChangeAgentException(409, "CHANGE_GRANT_DIGEST_MISMATCH",
                        "Provided grantDigestG does not match authoritative PG change binding");
                }

                String toolName = action == ChangeAction.CANCEL ? "CANCEL_APPOINTMENT" : "RESCHEDULE";
                UUID holdId = txJdbc.queryForObject(
                    "SELECT hold_id FROM appointment WHERE tenant_id=? AND id=?", UUID.class, tenantId, run.appointmentId());
                ChangeContextKey ctxKey = new ChangeContextKey(
                    tenantId, self.principalId(), self.patientId(), run.sessionId(), execRunId,
                    run.appointmentId(), holdId, run.orderId(), run.orderRevision());
                String opKeyW = AgentChangeAuthStateMachine.computeChangeWriteKeyW(
                    ctxKey, action, actionId, expectedG);
                UUID bookingKey = UUID.randomUUID();
                String inputDigest = IdentityService.digest("CHG_IN:" + expectedG + ":" + bookingKey);

                txJdbc.update("""
                    INSERT INTO agent_tool_execution(
                        tenant_id, run_id, action_id, operation_key, tool_name, input_digest,
                        ir_version, context_digest, status, attempt, fence, booking_key)
                    VALUES (?,?,?,?,?,?,1,?,'INTENT',1,?,?)
                    """, tenantId, execRunId, actionId, opKeyW, toolName, inputDigest,
                    meta.sourceDigestP(), job.fence(), bookingKey);

                txJdbc.update("""
                    INSERT INTO agent_booking_action(
                        tenant_id, run_id, action_id, stage_version, source_run_id, principal_id, patient_id,
                        order_id, order_revision, action_type, command_id, request_digest,
                        plan_id, hold_id, binding_digest, view_digest, expires_at,
                        status, consumed_at, operation_key, booking_key, result_ref,
                        auth_session_ref, auth_session_expires_at, expected_hold_version,
                        appointment_id, change_id, source_digest)
                    VALUES (?,?,?,?,NULL,?,?,?,?,?,?,?,NULL,NULL,?,?,?,'AUTHORIZED',NULL,?,?,NULL,?,?,?,?,?,?)
                    """, tenantId, execRunId, actionId, run.stageVersion(), self.principalId(), self.patientId(),
                    run.orderId(), run.orderRevision(), toolName, commandId, reqDigest,
                    expectedG, expectedV, OffsetDateTime.ofInstant(truncExp, ZoneOffset.UTC),
                    opKeyW, bookingKey,
                    authSess.sessionRef(), OffsetDateTime.ofInstant(authSess.expiresAt(), ZoneOffset.UTC),
                    chRow.expectedVersion(), chRow.appointmentId(), chRow.changeId(), meta.sourceDigestP());

                long nextStageVer = run.stageVersion() + 1;
                long nextSeq = run.headSeq() + 1;
                String prevDig = loadCheckpointDigest(txJdbc, tenantId, execRunId, run.checkpointSeq());

                txJdbc.update("""
                    UPDATE agent_run
                    SET phase = 'AUTHORIZED_INTENT', booking_stage = 'AUTHORIZED_INTENT',
                        change_id = ?, stage_version = ?, run_version = run_version + 1,
                        head_seq = ?, checkpoint_seq = ?, updated_at = clock_timestamp()
                    WHERE tenant_id = ? AND id = ?
                    """, chRow.changeId(), nextStageVer, nextSeq, nextSeq, tenantId, execRunId);

                Map<String, Object> ckpt = new LinkedHashMap<>();
                ckpt.put("stage", ChangeStage.AUTHORIZED_INTENT.name());
                ckpt.put("stageVersion", nextStageVer);
                ckpt.put("appointmentId", chRow.appointmentId().toString());
                ckpt.put("expectedVersion", chRow.expectedVersion());
                ckpt.put("changeId", chRow.changeId().toString());
                ckpt.put("actionId", actionId);
                ckpt.put("action", action.name());
                ckpt.put("grantDigestG", expectedG);
                ckpt.put("bookingKey", bookingKey.toString());
                appendEventAndCheckpointInTx(txJdbc, tenantId, execRunId, nextSeq, "GRANT_CHANGE",
                    commandId, reqDigest, "action:" + actionId, ckpt, prevDig);

                txJdbc.update("""
                    UPDATE agent_run_job
                    SET state = 'READY', due_at = clock_timestamp(), owner = NULL, lease_until = NULL,
                        updated_at = clock_timestamp()
                    WHERE tenant_id = ? AND run_id = ?
                    """, tenantId, execRunId);

                return new AuthorizedChangeReceipt(execRunId, actionId, action, opKeyW, bookingKey, expectedG, nextStageVer, false);
            });
        } catch (IdentityService.Denied d) {
            throw new ChangeAgentException(403, "UNAUTHORIZED", d.getMessage(), d);
        } catch (IdentityService.ClockUncertain cu) {
            throw new ChangeAgentException(503, "CLOCK_UNCERTAIN", cu.getMessage(), cu);
        }
    }

    // =========================================================================
    // 4. CLAIM & EXECUTE (Claim -> Probe -> Reserve Ticket -> TB -> T2) (§5)
    // =========================================================================

    public Optional<ClaimedChangeLease> claimChangeJob(UUID tenantId, UUID execRunId, String workerId, Duration leaseDuration) {
        requireNonNull(tenantId, "tenantId");
        requireNonNull(execRunId, "execRunId");
        requireNonBlank(workerId, "workerId");
        long leaseMs = Math.max(50, (leaseDuration == null ? Duration.ofSeconds(15) : leaseDuration).toMillis());

        return Optional.ofNullable(shortTx.execute(status -> {
            var stageRows = jdbc.queryForList("""
                SELECT booking_stage FROM agent_run
                WHERE tenant_id = ? AND id = ? AND run_kind = 'CHANGE_EXECUTION'
                """, tenantId, execRunId);
            if (stageRows.isEmpty()) return null;
            String stageStr = (String) stageRows.getFirst().get("booking_stage");

            var rows = jdbc.query("""
                UPDATE agent_run_job j
                SET state = 'LEASED',
                    owner = ?,
                    fence = j.fence + 1,
                    attempt = j.attempt + 1,
                    lease_until = clock_timestamp() + (? * interval '1 millisecond'),
                    updated_at = clock_timestamp()
                WHERE j.tenant_id = ? AND j.run_id = ?
                  AND (
                      (j.state = 'READY' AND j.due_at <= clock_timestamp())
                      OR (j.state = 'LEASED' AND j.lease_until <= clock_timestamp())
                  )
                  AND EXISTS (
                      SELECT 1 FROM agent_run ar
                      WHERE ar.tenant_id = j.tenant_id AND ar.id = j.run_id
                        AND ar.run_kind = 'CHANGE_EXECUTION'
                  )
                RETURNING j.fence, j.lease_until
                """, (rs, n) -> new Object[]{
                    rs.getLong("fence"),
                    rs.getObject("lease_until", OffsetDateTime.class).toInstant()
                }, workerId, leaseMs, tenantId, execRunId);
            if (rows.isEmpty()) return null;
            return new ClaimedChangeLease(execRunId, workerId, (Long) rows.getFirst()[0],
                (Instant) rows.getFirst()[1], ChangeStage.valueOf(stageStr));
        }));
    }

    public ChangeStepResult claimAndExecuteChangeStep(
        Actor actor, UUID tenantId, UUID execRunId, String workerId, Duration leaseDuration, ChangeExecFaultHook hook
    ) {
        ClaimedChangeLease lease = claimChangeJob(tenantId, execRunId, workerId, leaseDuration)
            .orElseThrow(() -> new ChangeAgentException(409, "JOB_NOT_CLAIMABLE",
                "No READY or expired LEASED CHANGE_EXECUTION job for run " + execRunId));
        return executeChangeWithLease(actor, tenantId, execRunId, lease.workerId(), lease.fence(), hook);
    }

    public ChangeStepResult executeChangeWithLease(
        Actor actor, UUID tenantId, UUID execRunId, String workerId, long expectedFence, ChangeExecFaultHook hook
    ) {
        requireNonNull(actor, "actor");
        requireNonNull(tenantId, "tenantId");
        requireNonNull(execRunId, "execRunId");
        requireNonBlank(workerId, "workerId");
        if (!actor.tenantId().equals(tenantId)) {
            throw new ChangeAgentException(404, "OUT_OF_SCOPE", "cross-tenant executeChangeWithLease rejected");
        }
        ChangeExecFaultHook cb = hook == null ? p -> {} : hook;
        cb.onStage(ChangeExecFaultPoint.AFTER_T1);

        // Step 1 (§5): Independent short tx Probe + Persistent Attempt Ticket Reserve!
        try {
            identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
                probeAndReserveAttemptTicketInTx(ctx.jdbc(), ctx.identity(), tenantId, execRunId, workerId, expectedFence);
                return null;
            });
        } catch (ChangeAgentException cae) {
            throw cae;
        } catch (IdentityService.Denied d) {
            throw new ChangeAgentException(403, "UNAUTHORIZED", d.getMessage(), d);
        } catch (IdentityService.ClockUncertain cu) {
            throw new ChangeAgentException(503, "CLOCK_UNCERTAIN", cu.getMessage(), cu);
        }

        // Step 2 (§5): TB — shared Module 4 AppointmentChangeService.executeCommitInTx(..., "AGENT", execRunId)
        TbChangeOutcome tb;
        try {
            tb = identity.withPatientHoldTransaction(actor, tenantId, ctx ->
                executeTbInTx(ctx.jdbc(), ctx.identity(), actor, tenantId, execRunId, workerId, expectedFence, cb));
        } catch (ChangeAgentException cae) {
            throw cae;
        } catch (HoldException hex) {
            throw translateHoldException(hex);
        } catch (IdentityService.NotFound nf) {
            throw new ChangeAgentException(404, "NOT_FOUND", "Appointment not found", nf);
        } catch (IdentityService.Denied d) {
            throw new ChangeAgentException(403, "UNAUTHORIZED", d.getMessage(), d);
        } catch (IdentityService.ClockUncertain cu) {
            throw new ChangeAgentException(503, "CLOCK_UNCERTAIN", cu.getMessage(), cu);
        } catch (IdentityService.Conflict c) {
            throw new ChangeAgentException(409, "CONFLICT", c.getMessage(), c);
        }

        cb.onStage(ChangeExecFaultPoint.AFTER_TB_BEFORE_T2);

        // Step 3 (§5): T2 — verify receipt + finalize tool ledger, run state, checkpoint, and terminal fence!
        ChangeStepResult result;
        try {
            result = identity.withPatientHoldTransaction(actor, tenantId, ctx ->
                executeT2InTx(ctx.jdbc(), ctx.identity(), tenantId, execRunId, workerId, expectedFence, tb, cb));
        } catch (ChangeAgentException cae) {
            throw cae;
        } catch (IdentityService.Denied d) {
            throw new ChangeAgentException(403, "UNAUTHORIZED", d.getMessage(), d);
        } catch (IdentityService.ClockUncertain cu) {
            throw new ChangeAgentException(503, "CLOCK_UNCERTAIN", cu.getMessage(), cu);
        }

        cb.onStage(ChangeExecFaultPoint.AFTER_T2);
        return result;
    }

    private void probeAndReserveAttemptTicketInTx(
        JdbcTemplate txJdbc, Self self, UUID tenantId, UUID execRunId, String workerId, long expectedFence
    ) {
        Instant dbNow = dbNow(txJdbc);
        JobRow job = lockJob(txJdbc, tenantId, execRunId);
        ChangeRunRow run = loadChangeRunForPatient(txJdbc, tenantId, self, execRunId, true);
        if (!"LEASED".equals(job.state()) || !workerId.equals(job.owner())
            || job.fence() != expectedFence || job.leaseUntil() == null || !dbNow.isBefore(job.leaseUntil())) {
            throw new ChangeAgentException(409, "STALE_WORKER_FENCE",
                "Worker lease/fence invalid before ticket reserve: state=" + job.state() + " fence=" + job.fence());
        }
        if (run.stage() != ChangeStage.AUTHORIZED_INTENT && run.stage() != ChangeStage.RECONCILING) {
            throw new ChangeAgentException(409, "NO_PENDING_CHANGE_INTENT",
                "Run is not in AUTHORIZED_INTENT/RECONCILING: " + run.stage());
        }

        ChangeActionRow action = lockLatestAuthorizedOrConsumedChangeAction(txJdbc, tenantId, execRunId);
        ChangePlanDbRow chRow = loadAgentChangePlanAnyState(txJdbc, tenantId, self, execRunId, action.changeId());
        String opType = chRow.action();
        String reqDigest = CanonicalHoldPlan.operationRequestDigest(
            tenantId, self.principalId(), opType, action.appointmentId(),
            action.expectedVersion(), action.changeId() + ":" + chRow.planDigest());

        // Probe authoritative receipt FIRST: if already committed, NEVER consume retry budget!
        if (queryChangeReceiptInTx(txJdbc, tenantId, self.principalId(), opType, action.bookingKey(), reqDigest).isPresent()) {
            return;
        }
        if (!"AUTHORIZED".equals(action.status())) {
            return; // Let TB handle exact error code (e.g. CONSUMED_WITHOUT_RECEIPT_UNKNOWN / REVOKED)
        }
        if (action.businessAttempts() >= 3) {
            throw new ChangeAgentException(409, "RETRY_BUDGET_EXHAUSTED",
                "Exceeded maximum 3 persistent attempt tickets for change action " + action.actionId());
        }

        // Check if this fence already reserved a ticket (idempotent retry within same lease)
        Integer existingForFence = txJdbc.queryForObject("""
            SELECT COUNT(*) FROM agent_attempt_ticket
            WHERE tenant_id = ? AND run_id = ? AND action_id = ? AND fence = ?
            """, Integer.class, tenantId, execRunId, action.actionId(), expectedFence);
        if (existingForFence != null && existingForFence > 0) {
            return;
        }

        int nextAttempt = action.businessAttempts() + 1;
        int upd = txJdbc.update("""
            UPDATE agent_booking_action a
            SET business_attempts = ?, updated_at = clock_timestamp()
            FROM agent_run_job j
            WHERE a.tenant_id = ? AND a.run_id = ? AND a.action_id = ?
              AND a.status = 'AUTHORIZED' AND a.business_attempts = ?
              AND j.tenant_id = a.tenant_id AND j.run_id = a.run_id
              AND j.state = 'LEASED' AND j.owner = ? AND j.fence = ? AND j.lease_until > clock_timestamp()
            """, nextAttempt, tenantId, execRunId, action.actionId(), action.businessAttempts(), workerId, expectedFence);
        if (upd != 1) {
            throw new ChangeAgentException(409, "RETRY_BUDGET_OR_FENCE_LOST",
                "Failed to reserve persistent change attempt ticket");
        }
        txJdbc.update("""
            INSERT INTO agent_attempt_ticket(tenant_id, run_id, action_id, attempt_no, fence)
            VALUES (?,?,?,?,?)
            """, tenantId, execRunId, action.actionId(), nextAttempt, expectedFence);
    }

    private TbChangeOutcome executeTbInTx(
        JdbcTemplate txJdbc, Self self, Actor actor, UUID tenantId, UUID execRunId,
        String workerId, long expectedFence, ChangeExecFaultHook cb
    ) {
        Instant dbNow = dbNow(txJdbc);
        JobRow job = lockJob(txJdbc, tenantId, execRunId);
        ChangeRunRow run = loadChangeRunForPatient(txJdbc, tenantId, self, execRunId, true);

        if (!"LEASED".equals(job.state()) || !workerId.equals(job.owner())
            || job.fence() != expectedFence || job.leaseUntil() == null || !dbNow.isBefore(job.leaseUntil())) {
            throw new ChangeAgentException(409, "STALE_WORKER_FENCE",
                "Worker lease/fence invalid in TB: state=" + job.state() + " fence=" + job.fence());
        }
        if (run.stage() != ChangeStage.AUTHORIZED_INTENT && run.stage() != ChangeStage.RECONCILING) {
            throw new ChangeAgentException(409, "NO_PENDING_CHANGE_INTENT",
                "Run is not in AUTHORIZED_INTENT/RECONCILING: " + run.stage());
        }

        ChangeActionRow action = lockLatestAuthorizedOrConsumedChangeAction(txJdbc, tenantId, execRunId);
        ChangePlanDbRow chRow = loadAgentChangePlanAnyState(txJdbc, tenantId, self, execRunId, action.changeId());
        String opType = chRow.action();
        ChangeAction changeAction = AppointmentChangeService.OP_CANCEL.equals(opType)
            ? ChangeAction.CANCEL : ChangeAction.RESCHEDULE;
        String reqDigest = CanonicalHoldPlan.operationRequestDigest(
            tenantId, self.principalId(), opType, action.appointmentId(),
            action.expectedVersion(), action.changeId() + ":" + chRow.planDigest());

        // Step A: Authoritative receipt check BEFORE any new write!
        Optional<ChangeReceiptRow> recOpt = queryChangeReceiptInTx(
            txJdbc, tenantId, self.principalId(), opType, action.bookingKey(), reqDigest);
        if (recOpt.isPresent()) {
            ChangeReceiptRow rec = recOpt.get();
            auditChangeReceiptInTx(txJdbc, tenantId, action, chRow, rec);
            return new TbChangeOutcome(action.actionId(), changeAction, action.bookingKey(),
                action.appointmentId(), action.changeId(), rec.resultVersion(), rec.appointmentStatus(), true);
        }

        // Step B: Not yet committed!
        if ("CONSUMED".equals(action.status())) {
            throw new ChangeAgentException(409, "CONSUMED_WITHOUT_RECEIPT_UNKNOWN",
                "Change action is CONSUMED but authoritative operation_receipt is missing");
        }
        if (!"AUTHORIZED".equals(action.status())) {
            throw new ChangeAgentException(409, "GRANT_NOT_AUTHORIZED",
                "Change authorization is no longer AUTHORIZED: " + action.status());
        }
        if (action.businessAttempts() > 3) {
            throw new ChangeAgentException(409, "RETRY_BUDGET_EXHAUSTED",
                "Exceeded maximum 3 business attempts");
        }
        if (!dbNow.isBefore(action.expiresAt())) {
            throw new ChangeAgentException(409, "GRANT_EXPIRED", "Change authorization expired before TB execution");
        }
        if (action.authSessionRef() == null || !isOriginalAuthSessionActiveInTx(txJdbc, tenantId, self.principalId(), action.authSessionRef())) {
            throw new ChangeAgentException(403, "AUTH_SESSION_REVOKED_OR_EXPIRED",
                "Original issuing login session is revoked or expired; new login must re-authorize");
        }

        // Step C: Execute Module 4 authoritative AppointmentChangeService kernel INSIDE THIS SAME ROOT TX!
        ChangeCommitCommand cmd = new ChangeCommitCommand(
            action.changeId(), chRow.planDigest(), action.expectedVersion(), action.bookingKey());
        ChangeCommitResult cr = changeService.executeCommitInTx(
            txJdbc, self, actor, tenantId, action.appointmentId(), opType, cmd, "AGENT", execRunId, p -> {});

        // Step D: Terminal one-time grant consumption + original auth_session + ticket + fence/lease check!
        int consumed = txJdbc.update("""
            UPDATE agent_booking_action a
            SET status = 'CONSUMED',
                consumed_at = clock_timestamp(),
                result_ref = ?,
                updated_at = clock_timestamp()
            FROM agent_run_job j, agent_run r, auth_session s, agent_attempt_ticket t
            WHERE a.tenant_id = ? AND a.run_id = ? AND a.action_id = ?
              AND a.status = 'AUTHORIZED'
              AND a.business_attempts <= 3
              AND a.expires_at > clock_timestamp()
              AND s.tenant_id = a.tenant_id AND s.principal_id = a.principal_id
              AND s.session_ref = a.auth_session_ref
              AND s.revoked_at IS NULL AND s.expires_at > clock_timestamp()
              AND t.tenant_id = a.tenant_id AND t.run_id = a.run_id AND t.action_id = a.action_id
              AND t.fence = ?
              AND j.tenant_id = a.tenant_id AND j.run_id = a.run_id
              AND j.state = 'LEASED' AND j.owner = ? AND j.fence = ? AND j.lease_until > clock_timestamp()
              AND r.tenant_id = a.tenant_id AND r.id = a.run_id
              AND r.run_kind = 'CHANGE_EXECUTION' AND r.booking_stage IN ('AUTHORIZED_INTENT', 'RECONCILING')
            """, "change:" + action.changeId(),
            tenantId, execRunId, action.actionId(), expectedFence, workerId, expectedFence);
        if (consumed != 1) {
            throw new ChangeAgentException(409, "FENCE_OR_GRANT_LOST",
                "Terminal TB fence/ticket/auth_session/grant check failed (affected=" + consumed + "); rolling back TB");
        }

        cb.onStage(ChangeExecFaultPoint.BEFORE_TB_COMMIT);

        return new TbChangeOutcome(action.actionId(), changeAction, action.bookingKey(),
            action.appointmentId(), action.changeId(), cr.appointmentVersion(), cr.appointmentStatus(), false);
    }

    private ChangeStepResult executeT2InTx(
        JdbcTemplate txJdbc, Self self, UUID tenantId, UUID execRunId,
        String workerId, long expectedFence, TbChangeOutcome tb, ChangeExecFaultHook cb
    ) {
        Instant dbNow = dbNow(txJdbc);
        JobRow job = lockJob(txJdbc, tenantId, execRunId);
        ChangeRunRow run = loadChangeRunForPatient(txJdbc, tenantId, self, execRunId, true);

        if (!"LEASED".equals(job.state()) || !workerId.equals(job.owner())
            || job.fence() != expectedFence || job.leaseUntil() == null || !dbNow.isBefore(job.leaseUntil())) {
            throw new ChangeAgentException(409, "STALE_WORKER_FENCE_T2", "Worker lost lease/fence before T2 commit");
        }

        ChangeActionRow action = lockChangeActionById(txJdbc, tenantId, execRunId, tb.actionId());
        if (!"CONSUMED".equals(action.status())) {
            throw new ChangeAgentException(409, "T2_ACTION_NOT_CONSUMED",
                "Cannot commit T2 without CONSUMED action: " + action.status());
        }

        ChangePlanDbRow chRow = loadAgentChangePlanAnyState(txJdbc, tenantId, self, execRunId, action.changeId());
        String reqDigest = CanonicalHoldPlan.operationRequestDigest(
            tenantId, self.principalId(), chRow.action(), action.appointmentId(),
            action.expectedVersion(), action.changeId() + ":" + chRow.planDigest());
        ChangeReceiptRow rec = queryChangeReceiptInTx(txJdbc, tenantId, self.principalId(), chRow.action(), action.bookingKey(), reqDigest)
            .orElseThrow(() -> new ChangeAgentException(409, "T2_RECEIPT_MISSING", "operation_receipt missing in T2"));
        auditChangeReceiptInTx(txJdbc, tenantId, action, chRow, rec);

        String outcomeCode = tb.action() == ChangeAction.CANCEL ? "CANCEL_APPLIED" : "RESCHEDULE_APPLIED";
        String payload = toJson(Map.of(
            "action", tb.action().name(),
            "appointmentId", tb.appointmentId().toString(),
            "changeId", tb.changeId().toString(),
            "resultVersion", rec.resultVersion(),
            "appointmentStatus", rec.appointmentStatus(),
            "bookingKey", tb.bookingKey().toString()));
        String resDigest = IdentityService.digest("T2_CHG:" + payload);

        txJdbc.update("""
            UPDATE agent_tool_execution
            SET status = 'VERIFIED', fence = ?, result_ref = ?, result_digest = ?, result_payload = ?::jsonb,
                updated_at = clock_timestamp()
            WHERE tenant_id = ? AND run_id = ? AND action_id = ?
            """, expectedFence, "change:" + tb.changeId(), resDigest, payload,
            tenantId, execRunId, tb.actionId());

        long nextStageVer = run.stageVersion() + 1;
        long nextSeq = run.headSeq() + 1;
        String prevDig = loadCheckpointDigest(txJdbc, tenantId, execRunId, run.checkpointSeq());

        txJdbc.update("""
            UPDATE agent_run
            SET phase = 'CHANGE_APPLIED', booking_stage = 'CHANGE_APPLIED',
                change_id = ?, outcome_code = ?, stage_version = ?,
                run_version = run_version + 1, head_seq = ?, checkpoint_seq = ?,
                updated_at = clock_timestamp()
            WHERE tenant_id = ? AND id = ?
            """, tb.changeId(), outcomeCode, nextStageVer, nextSeq, nextSeq, tenantId, execRunId);

        Map<String, Object> ckpt = new LinkedHashMap<>();
        ckpt.put("stage", ChangeStage.CHANGE_APPLIED.name());
        ckpt.put("stageVersion", nextStageVer);
        ckpt.put("appointmentId", tb.appointmentId().toString());
        ckpt.put("changeId", tb.changeId().toString());
        ckpt.put("resultVersion", rec.resultVersion());
        ckpt.put("appointmentStatus", rec.appointmentStatus());
        ckpt.put("outcomeCode", outcomeCode);
        appendEventAndCheckpointInTx(txJdbc, tenantId, execRunId, nextSeq, "CHANGE_VERIFIED",
            null, null, "change:" + tb.changeId(), ckpt, prevDig);

        cb.onStage(ChangeExecFaultPoint.BEFORE_T2_FINAL_COMMIT);
        finalizeJobWithTerminalFenceInTx(txJdbc, tenantId, execRunId, workerId, expectedFence, "DONE");

        return new ChangeStepResult(execRunId, ChangeStage.CHANGE_APPLIED, "CHANGE_APPLIED",
            tb.action(), tb.bookingKey(), tb.appointmentId(), tb.changeId(),
            rec.resultVersion(), rec.appointmentStatus(), outcomeCode, tb.recoveredFromReceipt());
    }

    // =========================================================================
    // 5. RECONCILE & STOP_RUN (§5 — STOP_RUN NEVER MUTATES FORMAL APPOINTMENT!)
    // =========================================================================

    public ChangeStepResult reconcileChangeRun(
        Actor actor, UUID tenantId, UUID execRunId, String workerId, Duration leaseDuration
    ) {
        requireNonNull(actor, "actor");
        requireNonNull(tenantId, "tenantId");
        requireNonNull(execRunId, "execRunId");
        requireNonBlank(workerId, "workerId");
        if (!actor.tenantId().equals(tenantId)) {
            throw new ChangeAgentException(404, "OUT_OF_SCOPE", "cross-tenant reconcileChangeRun rejected");
        }

        ChangeStatusView st = getChangeStatus(actor, tenantId, execRunId);
        if (st.stage().isTerminal()) {
            return new ChangeStepResult(execRunId, st.stage(), st.phase(), null, null,
                st.appointmentId(), st.changeId(), st.liveAppointmentVersion(),
                st.liveAppointmentStatus(), st.outcomeCode(), true);
        }

        ClaimedChangeLease lease = claimChangeJob(tenantId, execRunId, workerId, leaseDuration)
            .orElseThrow(() -> new ChangeAgentException(409, "RECONCILE_LEASE_BUSY",
                "Another active worker still holds an unexpired lease on change run " + execRunId));
        try {
            return executeChangeWithLease(actor, tenantId, execRunId, lease.workerId(), lease.fence(), p -> {});
        } catch (ChangeAgentException cae) {
            if ("GRANT_EXPIRED".equals(cae.code()) || "PLAN_EXPIRED".equals(cae.code())) {
                return markUncommittedExpiredInTx(actor, tenantId, execRunId, lease.workerId(), lease.fence(), cae.code());
            }
            throw cae;
        }
    }

    public StopChangeRunResult stopChangeRun(Actor actor, UUID tenantId, UUID execRunId, String commandId) {
        requireNonNull(actor, "actor");
        requireNonNull(tenantId, "tenantId");
        requireNonNull(execRunId, "execRunId");
        requireNonBlank(commandId, "commandId");
        if (!actor.tenantId().equals(tenantId)) {
            throw new ChangeAgentException(404, "OUT_OF_SCOPE", "cross-tenant stopChangeRun rejected");
        }

        try {
            return identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
                JdbcTemplate txJdbc = ctx.jdbc();
                Self self = ctx.identity();
                lockJob(txJdbc, tenantId, execRunId);
                ChangeRunRow run = loadChangeRunForPatient(txJdbc, tenantId, self, execRunId, true);

                if (run.stage() == ChangeStage.CHANGE_APPLIED) {
                    return new StopChangeRunResult(execRunId, false, "ALREADY_APPLIED_PROTECTED",
                        ChangeStage.CHANGE_APPLIED, run.appointmentId());
                }
                if (run.stage() == ChangeStage.STOPPED) {
                    return new StopChangeRunResult(execRunId, true, "ALREADY_STOPPED",
                        ChangeStage.STOPPED, run.appointmentId());
                }

                // Check if an authorized change action ALREADY committed a real receipt!
                var actRows = txJdbc.queryForList("""
                    SELECT action_id, action_type, booking_key, change_id, expected_hold_version
                    FROM agent_booking_action
                    WHERE tenant_id = ? AND run_id = ? AND action_type IN ('RESCHEDULE', 'CANCEL_APPOINTMENT')
                    ORDER BY created_at DESC LIMIT 1
                    """, tenantId, execRunId);
                if (!actRows.isEmpty()) {
                    var ar = actRows.getFirst();
                    UUID bKey = (UUID) ar.get("booking_key");
                    String opType = "CANCEL_APPOINTMENT".equals(ar.get("action_type"))
                        ? AppointmentChangeService.OP_CANCEL : AppointmentChangeService.OP_RESCHEDULE;
                    Integer recCnt = txJdbc.queryForObject("""
                        SELECT COUNT(*) FROM operation_receipt
                        WHERE tenant_id = ? AND principal_id = ? AND operation_type = ? AND idempotency_key = ?
                        """, Integer.class, tenantId, self.principalId(), opType, bKey);
                    if (recCnt != null && recCnt > 0) {
                        return new StopChangeRunResult(execRunId, false, "ALREADY_APPLIED_PROTECTED",
                            run.stage(), run.appointmentId());
                    }
                    // Revoke unconsumed AUTHORIZED grant & mark tool STALE (NEVER touch formal appointment!)
                    txJdbc.update("""
                        UPDATE agent_booking_action SET status = 'REVOKED', updated_at = clock_timestamp()
                        WHERE tenant_id = ? AND run_id = ? AND action_id = ? AND status = 'AUTHORIZED'
                        """, tenantId, execRunId, ar.get("action_id"));
                    txJdbc.update("""
                        UPDATE agent_tool_execution SET status = 'STALE', updated_at = clock_timestamp()
                        WHERE tenant_id = ? AND run_id = ? AND action_id = ? AND status = 'INTENT'
                        """, tenantId, execRunId, ar.get("action_id"));
                }

                long nextStageVer = run.stageVersion() + 1;
                long nextSeq = run.headSeq() + 1;
                String prevDig = loadCheckpointDigest(txJdbc, tenantId, execRunId, run.checkpointSeq());

                txJdbc.update("""
                    UPDATE agent_run
                    SET phase = 'STOPPED', booking_stage = 'STOPPED', outcome_code = 'STOPPED_BY_USER',
                        stage_version = ?, run_version = run_version + 1,
                        head_seq = ?, checkpoint_seq = ?, updated_at = clock_timestamp()
                    WHERE tenant_id = ? AND id = ?
                    """, nextStageVer, nextSeq, nextSeq, tenantId, execRunId);

                Map<String, Object> ckpt = new LinkedHashMap<>();
                ckpt.put("stage", ChangeStage.STOPPED.name());
                ckpt.put("stageVersion", nextStageVer);
                ckpt.put("appointmentId", run.appointmentId().toString());
                ckpt.put("reason", "STOPPED_BY_USER");
                appendEventAndCheckpointInTx(txJdbc, tenantId, execRunId, nextSeq, "STOP_CHANGE_RUN",
                    commandId, IdentityService.digest("STOP:" + execRunId + ":" + commandId), "STOPPED", ckpt, prevDig);

                txJdbc.update("""
                    UPDATE agent_run_job
                    SET state = 'DONE', owner = NULL, lease_until = NULL, updated_at = clock_timestamp()
                    WHERE tenant_id = ? AND run_id = ?
                    """, tenantId, execRunId);

                return new StopChangeRunResult(execRunId, true, "STOPPED_WITHOUT_MUTATING_APPOINTMENT",
                    ChangeStage.STOPPED, run.appointmentId());
            });
        } catch (IdentityService.Denied d) {
            throw new ChangeAgentException(403, "UNAUTHORIZED", d.getMessage(), d);
        } catch (IdentityService.ClockUncertain cu) {
            throw new ChangeAgentException(503, "CLOCK_UNCERTAIN", cu.getMessage(), cu);
        }
    }

    public ChangeStatusView getChangeStatus(Actor actor, UUID tenantId, UUID execRunId) {
        requireNonNull(actor, "actor");
        requireNonNull(tenantId, "tenantId");
        requireNonNull(execRunId, "execRunId");
        if (!actor.tenantId().equals(tenantId)) {
            throw new ChangeAgentException(404, "OUT_OF_SCOPE", "cross-tenant getChangeStatus rejected");
        }
        Self self = requirePatientSelf(actor, tenantId);
        return shortTx.execute(status -> {
            ChangeRunRow run = loadChangeRunForPatient(jdbc, tenantId, self, execRunId, false);
            var aRow = jdbc.queryForMap(
                "SELECT status, version FROM appointment WHERE tenant_id=? AND id=? AND patient_id=?",
                tenantId, run.appointmentId(), self.patientId());
            return new ChangeStatusView(execRunId, run.appointmentId(), run.orderRevision(),
                run.phase(), run.stage(), run.stageVersion(), run.changeId(), run.outcomeCode(),
                (String) aRow.get("status"), ((Number) aRow.get("version")).longValue());
        });
    }

    // =========================================================================
    // Internal Helpers
    // =========================================================================

    private record ApptSnapshot(UUID appointmentId, UUID holdId, UUID orderId, long orderRevision,
                                String status, long version, String zoneId, String policyDigest,
                                List<TaskSnapshot> tasks, Map<UUID, UUID> itemIdByTaskId) {}
    private record AuthSessionInfo(UUID sessionRef, Instant expiresAt) {}
    private record JobRow(String state, String owner, long fence, Instant leaseUntil) {}
    private record ChangeRunRow(UUID id, UUID sessionId, UUID orderId, long orderRevision, UUID appointmentId,
                                UUID changeId, String phase, ChangeStage stage, long stageVersion,
                                long headSeq, long checkpointSeq, String outcomeCode) {}
    private record PreviewCkptMeta(String sourceDigestP, String zoneId) {}
    private record ChangePlanDbRow(UUID changeId, UUID appointmentId, String action, long expectedVersion,
                                   String oldSnapshotJson, String newSnapshotJson, String affectedTaskIdsJson,
                                   String planDigest, Instant expiresAt, String state, String purpose, UUID agentRunId) {}
    private record ChangeActionRow(String actionId, String actionType, UUID appointmentId, UUID changeId,
                                   long expectedVersion, UUID bookingKey, String status, Instant expiresAt,
                                   UUID authSessionRef, int businessAttempts) {}
    private record ChangeReceiptRow(String requestDigest, String responseJson, long resultVersion, String appointmentStatus) {}
    private record TbChangeOutcome(String actionId, ChangeAction action, UUID bookingKey, UUID appointmentId,
                                   UUID changeId, long resultVersion, String appointmentStatus, boolean recoveredFromReceipt) {}

    private ApptSnapshot loadAppointmentSnapshot(JdbcTemplate txJdbc, UUID tenantId, UUID patientId, UUID appointmentId) {
        var rows = txJdbc.queryForList("""
            SELECT hold_id, order_id, order_revision, status, version
            FROM appointment
            WHERE tenant_id = ? AND id = ? AND patient_id = ?
            """, tenantId, appointmentId, patientId);
        if (rows.isEmpty()) {
            throw new ChangeAgentException(404, "APPOINTMENT_NOT_FOUND", "Appointment not found for patient");
        }
        var r = rows.getFirst();
        UUID orderId = (UUID) r.get("order_id");
        long orderRev = ((Number) r.get("order_revision")).longValue();
        List<String> zones = txJdbc.queryForList("""
            SELECT COALESCE(bp.zone_id, 'Asia/Shanghai')
            FROM exam_order_rule_binding b
            LEFT JOIN exam_booking_policy bp ON bp.tenant_id = b.tenant_id AND bp.exam_item_id = b.exam_item_id
            WHERE b.tenant_id = ? AND b.order_id = ? AND b.revision = ?
            LIMIT 1
            """, String.class, tenantId, orderId, orderRev);
        String zoneId = zones.isEmpty() ? "Asia/Shanghai" : zones.getFirst();
        List<String> ruleDigests = txJdbc.queryForList("""
            SELECT s.digest FROM exam_order_rule_binding b
            JOIN exam_rule_snapshot s ON s.tenant_id = b.tenant_id AND s.id = b.rule_ref
            WHERE b.tenant_id = ? AND b.order_id = ? AND b.revision = ?
            ORDER BY b.item_id::text ASC
            """, String.class, tenantId, orderId, orderRev);
        String policyDigest = IdentityService.digest("POL:" + String.join("|", ruleDigests));

        Map<UUID, UUID> itemIdByTaskId = new LinkedHashMap<>();
        List<TaskSnapshot> tRows = txJdbc.query("""
            SELECT id, item_id, version, status, recovery_status, checked_in_at IS NOT NULL AS checked_in
            FROM exam_task
            WHERE tenant_id = ? AND appointment_id = ?
            ORDER BY id::text ASC
            """, (rs, n) -> {
                UUID taskId = rs.getObject(1, UUID.class);
                UUID itemId = rs.getObject(2, UUID.class);
                itemIdByTaskId.put(taskId, itemId);
                return new TaskSnapshot(
                    taskId, rs.getLong(3), rs.getString(4),
                    "AT_RISK".equals(rs.getString(5)), rs.getBoolean(6));
            }, tenantId, appointmentId);

        return new ApptSnapshot(appointmentId, (UUID) r.get("hold_id"), orderId, orderRev,
            (String) r.get("status"), ((Number) r.get("version")).longValue(), zoneId, policyDigest, tRows, itemIdByTaskId);
    }

    private PatientConstraintInput buildConstraintsFromChineseUtterance(
        JdbcTemplate txJdbc, UUID tenantId, ApptSnapshot snap, Set<UUID> targetTaskIds,
        String utterance, Instant windowStart, Instant windowEnd
    ) {
        ZoneId zone = ZoneId.of(snap.zoneId());
        String u = Objects.toString(utterance, "");

        // Resolve requested equipment by display name in this tenant (strictly tenant-scoped!)
        Map<UUID, Set<UUID>> reqEquip = new LinkedHashMap<>();
        var eqRows = txJdbc.queryForList(
            "SELECT id, name FROM equipment WHERE tenant_id = ? AND operating_status = 'AVAILABLE' ORDER BY id ASC",
            tenantId);
        Set<UUID> matchedEq = new LinkedHashSet<>();
        for (var er : eqRows) {
            String name = Objects.toString(er.get("name"), "");
            if (!name.isBlank() && u.contains(name)) {
                matchedEq.add((UUID) er.get("id"));
            }
        }
        Map<UUID, List<TimeInterval>> perItemWin = new LinkedHashMap<>();
        LocalDate baseDay = windowStart != null ? windowStart.atZone(zone).toLocalDate() : LocalDate.now(zone).plusDays(1);
        TimeInterval subWin = null;
        if (u.contains("下午")) {
            Instant s = ZonedDateTime.of(baseDay, LocalTime.of(13, 0), zone).toInstant();
            Instant e = ZonedDateTime.of(baseDay, LocalTime.of(18, 0), zone).toInstant();
            if (windowStart != null && s.isBefore(windowStart)) s = windowStart;
            if (windowEnd != null && e.isAfter(windowEnd)) e = windowEnd;
            if (s.isBefore(e)) subWin = new TimeInterval(s, e);
        } else if (u.contains("上午")) {
            Instant s = ZonedDateTime.of(baseDay, LocalTime.of(8, 0), zone).toInstant();
            Instant e = ZonedDateTime.of(baseDay, LocalTime.of(12, 0), zone).toInstant();
            if (windowStart != null && s.isBefore(windowStart)) s = windowStart;
            if (windowEnd != null && e.isAfter(windowEnd)) e = windowEnd;
            if (s.isBefore(e)) subWin = new TimeInterval(s, e);
        }

        for (TaskSnapshot ts : snap.tasks()) {
            if (!targetTaskIds.contains(ts.taskId())) continue;
            UUID itemId = snap.itemIdByTaskId().get(ts.taskId());
            if (itemId == null) continue;
            if (!matchedEq.isEmpty()) reqEquip.put(itemId, matchedEq);
            if (subWin != null) perItemWin.put(itemId, List.of(subWin));
        }

        boolean sameDay = u.contains("同一天") || u.contains("当天");
        return new PatientConstraintInput(
            perItemWin, Map.of(), reqEquip, Map.of(), Map.of(), Map.of(),
            null, sameDay, !sameDay, zone, 5, List.of());
    }

    private UUID createInitialChangeRun(Actor actor, UUID tenantId, UUID sessionId, ApptSnapshot snap) {
        return identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
            JdbcTemplate txJdbc = ctx.jdbc();
            Self self = ctx.identity();
            UUID execRunId = UUID.randomUUID();
            txJdbc.update("""
                INSERT INTO agent_session(tenant_id, id, principal_id, patient_id)
                VALUES (?,?,?,?) ON CONFLICT (tenant_id, id) DO NOTHING
                """, tenantId, sessionId, self.principalId(), self.patientId());
            txJdbc.update("""
                INSERT INTO agent_run(
                    tenant_id, id, session_id, principal_id, patient_id, order_id, order_revision,
                    phase, resume_from_phase, run_version, head_seq, checkpoint_seq, budget,
                    run_kind, source_run_id, booking_stage, stage_version,
                    appointment_id, change_id, outcome_code)
                VALUES (?,?,?,?,?,?,?,'CREATED',NULL,1,1,1,'{"kind":"CHANGE_EXECUTION"}'::jsonb,
                    'CHANGE_EXECUTION',NULL,'INIT',1,?,NULL,NULL)
                """, tenantId, execRunId, sessionId, self.principalId(), self.patientId(),
                snap.orderId(), snap.orderRevision(), snap.appointmentId());

            txJdbc.update("""
                INSERT INTO agent_run_job(tenant_id, run_id, state, priority, due_at, fence, attempt)
                VALUES (?,?,'PARKED',100,clock_timestamp(),1,0)
                """, tenantId, execRunId);

            Map<String, Object> ckpt = new LinkedHashMap<>();
            ckpt.put("stage", ChangeStage.INIT.name());
            ckpt.put("stageVersion", 1L);
            ckpt.put("appointmentId", snap.appointmentId().toString());
            ckpt.put("expectedVersion", snap.version());
            ckpt.put("zoneId", snap.zoneId());
            appendEventAndCheckpointInTx(txJdbc, tenantId, execRunId, 1L, "CHANGE_RUN_INIT",
                null, null, "appt:" + snap.appointmentId(), ckpt, AgentRunStateMachine.GENESIS_DIGEST);
            return execRunId;
        });
    }

    private UUID persistClarificationRun(
        Actor actor, UUID tenantId, UUID sessionId, ApptSnapshot snap, String commandId, String message
    ) {
        return identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
            JdbcTemplate txJdbc = ctx.jdbc();
            Self self = ctx.identity();
            UUID execRunId = UUID.randomUUID();
            txJdbc.update("""
                INSERT INTO agent_session(tenant_id, id, principal_id, patient_id)
                VALUES (?,?,?,?) ON CONFLICT (tenant_id, id) DO NOTHING
                """, tenantId, sessionId, self.principalId(), self.patientId());
            txJdbc.update("""
                INSERT INTO agent_run(
                    tenant_id, id, session_id, principal_id, patient_id, order_id, order_revision,
                    phase, resume_from_phase, run_version, head_seq, checkpoint_seq, budget,
                    run_kind, source_run_id, booking_stage, stage_version,
                    appointment_id, change_id, outcome_code)
                VALUES (?,?,?,?,?,?,?,'NEEDS_CLARIFICATION',NULL,1,1,1,'{"kind":"CHANGE_EXECUTION"}'::jsonb,
                    'CHANGE_EXECUTION',NULL,'NEEDS_CLARIFICATION',1,?,NULL,'NEEDS_CLARIFICATION')
                """, tenantId, execRunId, sessionId, self.principalId(), self.patientId(),
                snap.orderId(), snap.orderRevision(), snap.appointmentId());

            txJdbc.update("""
                INSERT INTO agent_run_job(tenant_id, run_id, state, priority, due_at, fence, attempt)
                VALUES (?,?,'PARKED',100,clock_timestamp(),1,0)
                """, tenantId, execRunId);

            Map<String, Object> ckpt = new LinkedHashMap<>();
            ckpt.put("stage", ChangeStage.NEEDS_CLARIFICATION.name());
            ckpt.put("stageVersion", 1L);
            ckpt.put("appointmentId", snap.appointmentId().toString());
            ckpt.put("clarification", message);
            appendEventAndCheckpointInTx(txJdbc, tenantId, execRunId, 1L, "CHANGE_CLARIFY",
                commandId, IdentityService.digest("CLARIFY:" + commandId), "NEEDS_CLARIFICATION", ckpt, AgentRunStateMachine.GENESIS_DIGEST);
            return execRunId;
        });
    }

    private void markRunConflict(Actor actor, UUID tenantId, UUID execRunId, String reason) {
        try {
            identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
                ctx.jdbc().update("""
                    UPDATE agent_run
                    SET phase = 'CONFLICT', booking_stage = 'CONFLICT', outcome_code = ?,
                        run_version = run_version + 1, updated_at = clock_timestamp()
                    WHERE tenant_id = ? AND id = ?
                    """, reason, tenantId, execRunId);
                ctx.jdbc().update("""
                    UPDATE agent_run_job SET state = 'DONE', owner = NULL, lease_until = NULL, updated_at = clock_timestamp()
                    WHERE tenant_id = ? AND run_id = ?
                    """, tenantId, execRunId);
                return null;
            });
        } catch (Exception ignored) {}
    }

    private ChangeStepResult markUncommittedExpiredInTx(
        Actor actor, UUID tenantId, UUID execRunId, String workerId, long fence, String reason
    ) {
        return identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
            JdbcTemplate txJdbc = ctx.jdbc();
            Self self = ctx.identity();
            JobRow job = lockJob(txJdbc, tenantId, execRunId);
            ChangeRunRow run = loadChangeRunForPatient(txJdbc, tenantId, self, execRunId, true);
            if (!"LEASED".equals(job.state()) || !workerId.equals(job.owner()) || job.fence() != fence) {
                throw new ChangeAgentException(409, "STALE_WORKER_FENCE", "Lost fence while marking EXPIRED");
            }
            ChangeActionRow action = lockLatestAuthorizedOrConsumedChangeAction(txJdbc, tenantId, execRunId);
            txJdbc.update("""
                UPDATE agent_booking_action SET status = 'EXPIRED', updated_at = clock_timestamp()
                WHERE tenant_id = ? AND run_id = ? AND action_id = ? AND status = 'AUTHORIZED'
                """, tenantId, execRunId, action.actionId());
            txJdbc.update("""
                UPDATE agent_tool_execution SET status = 'STALE', fence = ?, updated_at = clock_timestamp()
                WHERE tenant_id = ? AND run_id = ? AND action_id = ? AND status = 'INTENT'
                """, fence, tenantId, execRunId, action.actionId());

            long nextStageVer = run.stageVersion() + 1;
            long nextSeq = run.headSeq() + 1;
            String prevDig = loadCheckpointDigest(txJdbc, tenantId, execRunId, run.checkpointSeq());

            txJdbc.update("""
                UPDATE agent_run
                SET phase = 'EXPIRED', booking_stage = 'EXPIRED', outcome_code = ?,
                    stage_version = ?, run_version = run_version + 1,
                    head_seq = ?, checkpoint_seq = ?, updated_at = clock_timestamp()
                WHERE tenant_id = ? AND id = ?
                """, reason, nextStageVer, nextSeq, nextSeq, tenantId, execRunId);

            Map<String, Object> ckpt = new LinkedHashMap<>();
            ckpt.put("stage", ChangeStage.EXPIRED.name());
            ckpt.put("stageVersion", nextStageVer);
            ckpt.put("reason", reason);
            appendEventAndCheckpointInTx(txJdbc, tenantId, execRunId, nextSeq, "CHANGE_EXPIRED",
                null, null, reason, ckpt, prevDig);

            finalizeJobWithTerminalFenceInTx(txJdbc, tenantId, execRunId, workerId, fence, "DONE");
            ChangeAction act = "CANCEL_APPOINTMENT".equals(action.actionType()) ? ChangeAction.CANCEL : ChangeAction.RESCHEDULE;
            return new ChangeStepResult(execRunId, ChangeStage.EXPIRED, "EXPIRED", act,
                action.bookingKey(), action.appointmentId(), action.changeId(), action.expectedVersion(), "UNCHANGED", reason, false);
        });
    }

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
            throw new ChangeAgentException(409, "LEASE_EXPIRED_AT_COMMIT",
                "Terminal lease/fence check failed on agent_run_job (affected=" + updated + ")");
        }
    }

    private Optional<ChangeReceiptRow> queryChangeReceiptInTx(
        JdbcTemplate txJdbc, UUID tenantId, UUID principalId, String opType, UUID bookingKey, String expectedReqDigest
    ) {
        var rows = txJdbc.queryForList("""
            SELECT request_digest, result_payload::text AS resp_json
            FROM operation_receipt
            WHERE tenant_id = ? AND principal_id = ? AND operation_type = ? AND idempotency_key = ?
            """, tenantId, principalId, opType, bookingKey);
        if (rows.isEmpty()) return Optional.empty();
        var r = rows.getFirst();
        String gotDig = (String) r.get("request_digest");
        if (!expectedReqDigest.equals(gotDig)) {
            throw new ChangeAgentException(409, "RECEIPT_DIGEST_MISMATCH",
                "operation_receipt request_digest mismatch for bookingKey=" + bookingKey);
        }
        String respJson = (String) r.get("resp_json");
        try {
            var node = MAPPER.readTree(respJson);
            long resVer = node.path("appointmentVersion").asLong(node.path("resultVersion").asLong(0));
            String st = node.path("appointmentStatus").asText("");
            return Optional.of(new ChangeReceiptRow(gotDig, respJson, resVer, st));
        } catch (Exception e) {
            throw new ChangeAgentException(500, "RECEIPT_PARSE_ERROR", e.getMessage(), e);
        }
    }

    private void auditChangeReceiptInTx(
        JdbcTemplate txJdbc, UUID tenantId, ChangeActionRow action, ChangePlanDbRow chRow, ChangeReceiptRow rec
    ) {
        if (!"APPLIED".equals(chRow.state())) {
            throw new ChangeAgentException(409, "CHANGE_STATE_MISMATCH",
                "Receipt exists but appointment_change.state=" + chRow.state());
        }
        if (rec.resultVersion() < action.expectedVersion() + 1) {
            throw new ChangeAgentException(409, "CHANGE_VERSION_AUDIT_FAILED",
                "Receipt resultVersion=" + rec.resultVersion() + " < expected+1");
        }
    }

    private Optional<AuthorizedChangeReceipt> findAuthorizedChangeByCommandId(
        JdbcTemplate txJdbc, UUID tenantId, UUID execRunId, String commandId, String reqDigest
    ) {
        var rows = txJdbc.queryForList("""
            SELECT action_id, action_type, request_digest, operation_key, booking_key, binding_digest, stage_version
            FROM agent_booking_action
            WHERE tenant_id = ? AND run_id = ? AND command_id = ?
            """, tenantId, execRunId, commandId);
        if (rows.isEmpty()) return Optional.empty();
        var r = rows.getFirst();
        if (!reqDigest.equals(r.get("request_digest"))) {
            throw new ChangeAgentException(409, "IDEMPOTENCY_CONFLICT",
                "commandId reused with different change authorization payload");
        }
        ChangeAction act = "CANCEL_APPOINTMENT".equals(r.get("action_type")) ? ChangeAction.CANCEL : ChangeAction.RESCHEDULE;
        return Optional.of(new AuthorizedChangeReceipt(execRunId, (String) r.get("action_id"), act,
            (String) r.get("operation_key"), (UUID) r.get("booking_key"), (String) r.get("binding_digest"),
            ((Number) r.get("stage_version")).longValue(), true));
    }

    private ChangePlanDbRow loadVerifiedAgentChangePlan(
        JdbcTemplate txJdbc, UUID tenantId, Self self, UUID execRunId, UUID appointmentId, UUID changeId, boolean forUpdate
    ) {
        ChangePlanDbRow row = loadAgentChangePlanAnyState(txJdbc, tenantId, self, execRunId, changeId, forUpdate);
        if (!row.appointmentId().equals(appointmentId)) {
            throw new ChangeAgentException(409, "CHANGE_APPOINTMENT_MISMATCH", "change_id does not belong to run appointment");
        }
        if (!"VERIFIED".equals(row.state())) {
            throw new ChangeAgentException(409, "CHANGE_PLAN_NOT_VERIFIED", "change plan state is " + row.state());
        }
        return row;
    }

    private ChangePlanDbRow loadAgentChangePlanAnyState(
        JdbcTemplate txJdbc, UUID tenantId, Self self, UUID execRunId, UUID changeId
    ) {
        return loadAgentChangePlanAnyState(txJdbc, tenantId, self, execRunId, changeId, false);
    }

    private ChangePlanDbRow loadAgentChangePlanAnyState(
        JdbcTemplate txJdbc, UUID tenantId, Self self, UUID execRunId, UUID changeId, boolean forUpdate
    ) {
        var rows = txJdbc.query("""
            SELECT id, appointment_id, action, expected_version, old_snapshot::text, new_snapshot::text,
                   affected_task_ids::text, plan_digest, expires_at, state, purpose, agent_run_id
            FROM appointment_change
            WHERE tenant_id = ? AND id = ? AND principal_id = ? AND patient_id = ?
            """ + (forUpdate ? " FOR UPDATE" : ""),
            (rs, n) -> new ChangePlanDbRow(
                rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                rs.getLong(4), rs.getString(5), rs.getString(6), rs.getString(7),
                rs.getString(8), rs.getObject(9, OffsetDateTime.class).toInstant(),
                rs.getString(10), rs.getString(11), rs.getObject(12, UUID.class)
            ), tenantId, changeId, self.principalId(), self.patientId());
        if (rows.isEmpty()) {
            throw new ChangeAgentException(404, "CHANGE_PLAN_NOT_FOUND", "appointment_change not found");
        }
        ChangePlanDbRow r = rows.getFirst();
        if (!"AGENT".equals(r.purpose()) || !execRunId.equals(r.agentRunId())) {
            throw new ChangeAgentException(409, "CHANGE_PURPOSE_ISOLATION_VIOLATION",
                "appointment_change must have purpose=AGENT bound to this run; got purpose=" + r.purpose());
        }
        return r;
    }

    private String buildTrustedChangeViewJson(ChangePlanDbRow chRow, Instant expiresAt, String zoneId) {
        Map<String, Object> m = new TreeMap<>();
        m.put("schema", "CHANGE_VIEW_V1");
        m.put("action", chRow.action());
        m.put("appointmentId", chRow.appointmentId().toString());
        m.put("changeId", chRow.changeId().toString());
        m.put("expectedVersion", chRow.expectedVersion());
        m.put("zoneId", zoneId);
        m.put("expiresAt", expiresAt.toString());
        m.put("affectedTaskIds", chRow.affectedTaskIdsJson());
        m.put("oldSnapshot", chRow.oldSnapshotJson());
        m.put("newSnapshot", chRow.newSnapshotJson());
        return toJson(m);
    }

    private PreviewCkptMeta loadPreviewMeta(JdbcTemplate txJdbc, UUID tenantId, UUID execRunId) {
        var rows = txJdbc.queryForList("""
            SELECT state::text AS s FROM agent_checkpoint
            WHERE tenant_id = ? AND run_id = ? AND seq = 2
            """, tenantId, execRunId);
        if (rows.isEmpty()) {
            throw new ChangeAgentException(409, "PREVIEW_CKPT_MISSING", "Missing PREVIEW_READY checkpoint seq=2");
        }
        try {
            var node = MAPPER.readTree((String) rows.getFirst().get("s"));
            return new PreviewCkptMeta(node.path("sourceDigestP").asText(), node.path("zoneId").asText("Asia/Shanghai"));
        } catch (Exception e) {
            throw new ChangeAgentException(500, "CKPT_PARSE_ERROR", e.getMessage(), e);
        }
    }

    private ChangeRunRow loadChangeRunForPatient(
        JdbcTemplate txJdbc, UUID tenantId, Self self, UUID execRunId, boolean forUpdate
    ) {
        var rows = txJdbc.query("""
            SELECT id, session_id, order_id, order_revision, appointment_id, change_id,
                   phase, booking_stage, stage_version, head_seq, checkpoint_seq, outcome_code
            FROM agent_run
            WHERE tenant_id = ? AND id = ? AND run_kind = 'CHANGE_EXECUTION'
              AND principal_id = ? AND patient_id = ?
            """ + (forUpdate ? " FOR UPDATE" : ""),
            (rs, n) -> new ChangeRunRow(
                rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class), rs.getLong(4),
                rs.getObject(5, UUID.class), rs.getObject(6, UUID.class),
                rs.getString(7), ChangeStage.valueOf(rs.getString(8)),
                rs.getLong(9), rs.getLong(10), rs.getLong(11), rs.getString(12)
            ), tenantId, execRunId, self.principalId(), self.patientId());
        if (rows.isEmpty()) {
            throw new ChangeAgentException(404, "CHANGE_RUN_NOT_FOUND", "CHANGE_EXECUTION run not found for patient");
        }
        return rows.getFirst();
    }

    private ChangeActionRow lockLatestAuthorizedOrConsumedChangeAction(JdbcTemplate txJdbc, UUID tenantId, UUID execRunId) {
        var rows = txJdbc.query("""
            SELECT action_id, action_type, appointment_id, change_id, expected_hold_version,
                   booking_key, status, expires_at, auth_session_ref, business_attempts
            FROM agent_booking_action
            WHERE tenant_id = ? AND run_id = ? AND action_type IN ('RESCHEDULE', 'CANCEL_APPOINTMENT')
            ORDER BY created_at DESC LIMIT 1
            FOR UPDATE
            """, (rs, n) -> new ChangeActionRow(
                rs.getString(1), rs.getString(2), rs.getObject(3, UUID.class), rs.getObject(4, UUID.class),
                rs.getLong(5), rs.getObject(6, UUID.class), rs.getString(7),
                rs.getObject(8, OffsetDateTime.class).toInstant(), rs.getObject(9, UUID.class), rs.getInt(10)
            ), tenantId, execRunId);
        if (rows.isEmpty()) {
            throw new ChangeAgentException(409, "CHANGE_ACTION_NOT_FOUND", "No authorized change action found");
        }
        return rows.getFirst();
    }

    private ChangeActionRow lockChangeActionById(JdbcTemplate txJdbc, UUID tenantId, UUID execRunId, String actionId) {
        var rows = txJdbc.query("""
            SELECT action_id, action_type, appointment_id, change_id, expected_hold_version,
                   booking_key, status, expires_at, auth_session_ref, business_attempts
            FROM agent_booking_action
            WHERE tenant_id = ? AND run_id = ? AND action_id = ?
            FOR UPDATE
            """, (rs, n) -> new ChangeActionRow(
                rs.getString(1), rs.getString(2), rs.getObject(3, UUID.class), rs.getObject(4, UUID.class),
                rs.getLong(5), rs.getObject(6, UUID.class), rs.getString(7),
                rs.getObject(8, OffsetDateTime.class).toInstant(), rs.getObject(9, UUID.class), rs.getInt(10)
            ), tenantId, execRunId, actionId);
        if (rows.isEmpty()) {
            throw new ChangeAgentException(409, "CHANGE_ACTION_NOT_FOUND", "Change action not found: " + actionId);
        }
        return rows.getFirst();
    }

    private JobRow lockJob(JdbcTemplate txJdbc, UUID tenantId, UUID execRunId) {
        var rows = txJdbc.query("""
            SELECT state, owner, fence, lease_until
            FROM agent_run_job
            WHERE tenant_id = ? AND run_id = ?
            FOR UPDATE
            """, (rs, n) -> new JobRow(
                rs.getString(1), rs.getString(2), rs.getLong(3),
                rs.getObject(4, OffsetDateTime.class) == null ? null : rs.getObject(4, OffsetDateTime.class).toInstant()
            ), tenantId, execRunId);
        if (rows.isEmpty()) {
            throw new ChangeAgentException(404, "CHANGE_JOB_NOT_FOUND", "agent_run_job not found");
        }
        return rows.getFirst();
    }

    private AuthSessionInfo loadActiveAuthSessionInTx(JdbcTemplate txJdbc, UUID tenantId, Actor actor) {
        var rows = txJdbc.query("""
            SELECT session_ref, expires_at
            FROM auth_session
            WHERE tenant_id = ? AND principal_id = ? AND token_hash = ?
              AND revoked_at IS NULL AND expires_at > clock_timestamp()
            """, (rs, n) -> new AuthSessionInfo(
                rs.getObject(1, UUID.class), rs.getObject(2, OffsetDateTime.class).toInstant()
            ), tenantId, actor.id(), actor.sessionHash());
        if (rows.isEmpty()) {
            throw new ChangeAgentException(403, "AUTH_SESSION_INVALID", "Active auth_session not found");
        }
        return rows.getFirst();
    }

    private boolean isOriginalAuthSessionActiveInTx(JdbcTemplate txJdbc, UUID tenantId, UUID principalId, UUID sessionRef) {
        Integer cnt = txJdbc.queryForObject("""
            SELECT COUNT(*) FROM auth_session
            WHERE tenant_id = ? AND principal_id = ? AND session_ref = ?
              AND revoked_at IS NULL AND expires_at > clock_timestamp()
            """, Integer.class, tenantId, principalId, sessionRef);
        return cnt != null && cnt > 0;
    }

    private Self requirePatientSelf(Actor actor, UUID tenantId) {
        if (!actor.tenantId().equals(tenantId)) {
            throw new ChangeAgentException(404, "OUT_OF_SCOPE", "cross-tenant patient access");
        }
        Self self;
        try {
            self = identity.currentIdentity(actor);
        } catch (IdentityService.Denied d) {
            throw new ChangeAgentException(403, "UNAUTHORIZED", d.getMessage(), d);
        }
        if (!self.tenantId().equals(tenantId) || self.patientId() == null || !self.roles().contains("PATIENT")) {
            throw new ChangeAgentException(403, "UNAUTHORIZED", "PATIENT self identity required");
        }
        return self;
    }

    private static Instant dbNow(JdbcTemplate txJdbc) {
        return txJdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
    }

    private static String loadCheckpointDigest(JdbcTemplate txJdbc, UUID tenantId, UUID execRunId, long seq) {
        return txJdbc.queryForObject("""
            SELECT state_digest FROM agent_checkpoint WHERE tenant_id = ? AND run_id = ? AND seq = ?
            """, String.class, tenantId, execRunId, seq);
    }

    private void appendEventAndCheckpointInTx(
        JdbcTemplate txJdbc, UUID tenantId, UUID execRunId, long seq, String kind,
        String commandId, String reqDigest, String outcomeRef, Map<String, Object> ckpt, String prevDigest
    ) {
        String stateJson = toJson(ckpt);
        String stateDigest = IdentityService.digest("CHG_CKPT_V2:" + execRunId + ":" + seq + ":" + prevDigest + ":" + stateJson);
        txJdbc.update("""
            INSERT INTO agent_run_event(tenant_id, run_id, seq, kind, command_id, request_digest, redacted_payload, outcome_ref)
            VALUES (?,?,?,?,?,?,?::jsonb,?)
            """, tenantId, execRunId, seq, kind, commandId, reqDigest, stateJson, outcomeRef);
        txJdbc.update("""
            INSERT INTO agent_checkpoint(tenant_id, run_id, seq, schema_version, previous_digest, state_digest, state)
            VALUES (?,?,?,2,?,?,?::jsonb)
            """, tenantId, execRunId, seq, prevDigest, stateDigest, stateJson);
    }

    private static String computePreparedChangePlansDigest(UUID groupId, List<ChangePlanCandidateView> plans) {
        StringBuilder sb = new StringBuilder("CHG_PLANS:").append(groupId);
        for (var p : plans) {
            sb.append('|').append(p.rank()).append(':').append(p.planId()).append(':').append(p.planDigest());
        }
        return IdentityService.digest(sb.toString());
    }

    private static Instant minInstant(Instant... insts) {
        Instant min = insts[0];
        for (int i = 1; i < insts.length; i++) {
            if (insts[i].isBefore(min)) min = insts[i];
        }
        return min;
    }

    private static ChangeAgentException translateHoldException(HoldException hex) {
        int st = switch (hex.code()) {
            case UNAUTHORIZED -> 403;
            case INVALID_INPUT -> 400;
            case CLOCK_UNCERTAIN -> 503;
            default -> 409;
        };
        return new ChangeAgentException(st, hex.code().name(), hex.getMessage(), hex);
    }

    private static String toJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException("JSON serialization failed", e);
        }
    }

    private static void requireNonNull(Object o, String name) {
        if (o == null) throw new ChangeAgentException(400, "INVALID_INPUT", name + " is required");
    }

    private static void requireNonBlank(String s, String name) {
        if (s == null || s.isBlank()) throw new ChangeAgentException(400, "INVALID_INPUT", name + " is required");
    }
}
