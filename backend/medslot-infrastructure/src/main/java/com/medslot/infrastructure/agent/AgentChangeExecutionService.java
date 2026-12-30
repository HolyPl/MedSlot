package com.medslot.infrastructure.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.medslot.domain.agent.AgentChangeAuthStateMachine;
import com.medslot.domain.agent.AgentChangeAuthStateMachine.*;
import com.medslot.domain.agent.AgentRunStateMachine;
import com.medslot.domain.agent.AgentRunStateMachine.TrustedContextKey;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.agent.IsolatedPythonAgentHost.ChangeProposalResult;
import com.medslot.infrastructure.availability.OrderCandidateFacade.PatientConstraintInput;
import com.medslot.infrastructure.booking.AppointmentChangeService;
import com.medslot.infrastructure.booking.AppointmentChangeService.*;
import com.medslot.infrastructure.booking.CanonicalHoldPlan;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.HoldException;
import com.medslot.infrastructure.booking.PatientConstraintCodec;
import com.medslot.infrastructure.booking.PatientConstraintCodec.DecodedConstraints;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.identity.IdentityService.Self;
import java.nio.file.Files;
import java.nio.file.Path;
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

    public enum PreviewFaultPoint {
        AFTER_STAGE_A,
        BEFORE_STAGE_B_COMMIT,
        AFTER_STAGE_B_COMMIT
    }

    @FunctionalInterface
    public interface PreviewFaultHook {
        void onPreviewStage(PreviewFaultPoint point);
    }

    public enum ChangeExecFaultPoint {
        BEFORE_AUTHORIZATION,
        AFTER_AUTHORIZATION,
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
    private final Path pythonExe;
    private final Path agentDir;

    public AgentChangeExecutionService(
        DataSource dataSource,
        IdentityService identity,
        AppointmentChangeService changeService
    ) {
        this(dataSource, identity, changeService, autoResolvePythonExe(), autoResolveAgentDir());
    }

    public AgentChangeExecutionService(
        DataSource dataSource,
        IdentityService identity,
        AppointmentChangeService changeService,
        Path pythonExe,
        Path agentDir
    ) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.jdbc = new JdbcTemplate(dataSource);
        this.shortTx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.identity = Objects.requireNonNull(identity, "identity");
        this.changeService = Objects.requireNonNull(changeService, "changeService");
        this.pythonExe = pythonExe;
        this.agentDir = agentDir;
    }

    private static Path autoResolveAgentDir() {
        Path p = Path.of("").toAbsolutePath();
        for (int i = 0; i < 6 && p != null; i++) {
            Path cand = p.resolve("agent");
            if (Files.isDirectory(cand) && Files.isDirectory(cand.resolve("medslot_agent"))) return cand;
            p = p.getParent();
        }
        return null;
    }

    private static Path autoResolvePythonExe() {
        String envPy = System.getenv("MEDSLOT_PYTHON_EXE");
        if (envPy != null && !envPy.isBlank() && Files.isRegularFile(Path.of(envPy))) return Path.of(envPy);
        Path dir = autoResolveAgentDir();
        if (dir != null) {
            boolean isWindows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
            if (isWindows) {
                Path win = dir.resolve(".venv").resolve("Scripts").resolve("python.exe");
                if (Files.isRegularFile(win)) return win;
            } else {
                Path unix = dir.resolve(".venv").resolve("bin").resolve("python");
                if (Files.isRegularFile(unix)) return unix;
            }
        }
        return null;
    }

    // =========================================================================
    // 0. Conservative Java Intent Guard + Python CHANGE_PROPOSAL_V1 Integration (§9)
    // =========================================================================

    public static ChangeIntent classifyChineseIntent(String utterance) {
        if (utterance == null || utterance.isBlank()) return ChangeIntent.CLARIFY;
        String u = utterance.trim();
        // Explicit STOP_RUN phrases MUST NEVER be confused with formal appointment cancellation!
        if (u.contains("停止这次对话") || u.contains("停止对话") || u.contains("停止会话")
            || u.contains("取消本次操作") || u.contains("不用改了") || u.contains("停止本次")
            || u.contains("算了") || u.contains("先不办了")) {
            return ChangeIntent.STOP_RUN;
        }
        // Question polarity -> QUERY (NEVER executable cancel/reschedule preview!)
        if (u.endsWith("?") || u.endsWith("？")
            || u.contains("会怎样") || u.contains("什么后果") || u.contains("可以吗")
            || u.contains("能吗") || u.contains("会不会") || u.contains("释放号源吗")) {
            return ChangeIntent.QUERY;
        }
        // Action-level negation -> CLARIFY (NEVER executable cancel/reschedule preview!)
        if (u.matches(".*(不要|别|先不|不想|暂不|不打算|不用)\\s*(去)?\\s*(取消|退约|改约|改期|调整).*")) {
            return ChangeIntent.CLARIFY;
        }
        boolean hasCancel = u.contains("取消") || u.contains("退约") || u.contains("退掉");
        boolean hasResched = u.contains("改约") || u.contains("改到") || u.contains("改期")
            || u.contains("调整时间") || u.contains("换个时间") || u.contains("推迟") || u.contains("提前") || u.contains("重排");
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
        return startAndPreviewChange(actor, tenantId, sessionId, appointmentId, commandId, utterance,
            requestedTaskIds, windowStart, windowEnd, explicitConstraints, routingMode, p -> {});
    }

    public PreparedChangeResult startAndPreviewChange(
        Actor actor, UUID tenantId, UUID sessionId, UUID appointmentId,
        String commandId, String utterance,
        List<UUID> requestedTaskIds,
        Instant windowStart, Instant windowEnd,
        PatientConstraintInput explicitConstraints,
        RoutingMode routingMode,
        PreviewFaultHook previewHook
    ) {
        return startAndPreviewChange(actor, tenantId, sessionId, appointmentId, commandId, utterance, requestedTaskIds, windowStart, windowEnd, explicitConstraints, routingMode, previewHook, () -> {}, id -> {});
    }

    PreparedChangeResult startAndPreviewChange(
        Actor actor, UUID tenantId, UUID sessionId, UUID appointmentId,
        String commandId, String utterance,
        List<UUID> requestedTaskIds,
        Instant windowStart, Instant windowEnd,
        PatientConstraintInput explicitConstraints,
        RoutingMode routingMode,
        PreviewFaultHook previewHook, Runnable commandGuard, java.util.function.Consumer<UUID> commandResult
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
        PreviewFaultHook pHook = previewHook == null ? p -> {} : previewHook;

        Self self = requirePatientSelf(actor, tenantId);
        // §10/§15.1: Verify session ownership BEFORE command lookup or any write (cross-patient sessionId -> 404 OUT_OF_SCOPE!)
        verifySessionOwnershipIfExists(jdbc, tenantId, sessionId, self.principalId(), self.patientId());

        ApptSnapshot snap = loadAppointmentSnapshot(jdbc, tenantId, self.patientId(), appointmentId);

        // §15.1: Stable preview command idempotency fingerprint WITHOUT volatile snap.version()!
        List<String> sortedReqTaskIds = requestedTaskIds == null ? List.of()
            : requestedTaskIds.stream().map(UUID::toString).sorted().toList();
        String previewFingerprint = IdentityService.digest("CHG_PREVIEW_V3:" + tenantId + ":" + self.principalId()
            + ":" + self.patientId() + ":" + appointmentId
            + ":" + sortedReqTaskIds + ":" + IdentityService.digest(Objects.toString(utterance, ""))
            + ":" + Objects.toString(windowStart, "NULL") + ":" + Objects.toString(windowEnd, "NULL")
            + ":" + mode.name());

        Optional<PreparedChangeResult> replayed = findPreviewReceiptReplay(
            jdbc, tenantId, sessionId, commandId, previewFingerprint, self, snap);
        if (replayed.isPresent()) {
            return identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
                commandGuard.run();
                commandResult.accept(replayed.get().executionRunId());
                return replayed.get();
            });
        }

        // §14.1: Reject duplicate or unknown/unauthorized structured task IDs immediately!
        Set<UUID> allApptTaskIds = new LinkedHashSet<>();
        Set<UUID> cancellableTaskIds = new LinkedHashSet<>();
        for (TaskSnapshot ts : snap.tasks()) {
            allApptTaskIds.add(ts.taskId());
            if ("SCHEDULED".equals(ts.status()) || "WAITING".equals(ts.status())) {
                cancellableTaskIds.add(ts.taskId());
            }
        }
        Set<UUID> structuredTargets = new LinkedHashSet<>();
        if (requestedTaskIds != null) {
            for (UUID tidTask : requestedTaskIds) {
                if (tidTask == null || !allApptTaskIds.contains(tidTask)) {
                    UUID clarRunId = persistClarificationRun(actor, tenantId, sessionId, snap, commandId, previewFingerprint, commandGuard, commandResult,
                        "UNKNOWN_OR_UNAUTHORIZED_TASK_ID");
                    return new PreparedChangeResult(clarRunId, sessionId, appointmentId, snap.version(),
                        ChangeIntent.CLARIFY, null, ChangeStage.NEEDS_CLARIFICATION, null, null, List.of(),
                        "UNKNOWN_OR_UNAUTHORIZED_TASK_ID", false);
                }
                if (!structuredTargets.add(tidTask)) {
                    UUID clarRunId = persistClarificationRun(actor, tenantId, sessionId, snap, commandId, previewFingerprint, commandGuard, commandResult,
                        "DUPLICATE_TASK_ID");
                    return new PreparedChangeResult(clarRunId, sessionId, appointmentId, snap.version(),
                        ChangeIntent.CLARIFY, null, ChangeStage.NEEDS_CLARIFICATION, null, null, List.of(),
                        "DUPLICATE_TASK_ID", false);
                }
            }
        }

        // §9.1/§14.1: Invoke real isolated Python/Pydantic CHANGE_PROPOSAL_V1 extractor + conservative Java guard!
        ChangeProposalResult pyProp = invokePythonChangeExtractorIfConfigured(
            jdbc, tenantId, sessionId, snap, utterance);

        // If Python is configured but failed protocol/EOF, NEVER generate executable write candidates!
        if (pythonExe != null && agentDir != null && (pyProp == null || !pyProp.protocolOk())) {
            UUID clarRunId = persistClarificationRun(actor, tenantId, sessionId, snap, commandId, previewFingerprint, commandGuard, commandResult,
                "EXTRACTOR_UNAVAILABLE_CLARIFY");
            return new PreparedChangeResult(clarRunId, sessionId, appointmentId, snap.version(),
                ChangeIntent.CLARIFY, null, ChangeStage.NEEDS_CLARIFICATION, null, null, List.of(),
                "EXTRACTOR_UNAVAILABLE_CLARIFY", false);
        }

        ChangeIntent intent = classifyChineseIntent(utterance);
        String scope = "UNSPECIFIED";
        Set<UUID> textTargets = new LinkedHashSet<>();
        boolean textHadUnknownAlias = false;

        if (pyProp != null && pyProp.protocolOk()) {
            if ("NEGATIVE".equals(pyProp.polarity())) {
                intent = ChangeIntent.CLARIFY;
            } else if ("QUESTION".equals(pyProp.polarity())) {
                intent = ChangeIntent.QUERY;
            } else {
                intent = switch (pyProp.intent()) {
                    case "STOP_RUN" -> ChangeIntent.STOP_RUN;
                    case "QUERY" -> ChangeIntent.QUERY;
                    case "CANCEL_APPOINTMENT" -> ChangeIntent.CANCEL_APPOINTMENT;
                    case "RESCHEDULE" -> ChangeIntent.RESCHEDULE;
                    default -> ChangeIntent.CLARIFY;
                };
            }
            scope = pyProp.scope();
            if (!pyProp.unknownEquipmentMentions().isEmpty()) {
                UUID clarRunId = persistClarificationRun(actor, tenantId, sessionId, snap, commandId, previewFingerprint, commandGuard, commandResult,
                    "UNKNOWN_EQUIPMENT_CLARIFICATION");
                return new PreparedChangeResult(clarRunId, sessionId, appointmentId, snap.version(),
                    ChangeIntent.CLARIFY, null, ChangeStage.NEEDS_CLARIFICATION, null, null, List.of(),
                    "UNKNOWN_EQUIPMENT_CLARIFICATION", false);
            }
            // §14.1: ALWAYS resolve text task aliases R even when structured U is provided!
            for (String ta : pyProp.targetTaskAliases()) {
                UUID tidTask = snap.taskIdByAlias().get(ta);
                if (tidTask == null) {
                    textHadUnknownAlias = true;
                } else {
                    textTargets.add(tidTask);
                }
            }
        } else {
            // Conservative Java fallback scope check when Python host is not configured
            String u = Objects.toString(utterance, "");
            if (u.contains("只取消") || u.contains("只退") || u.contains("第一项") || u.contains("第二项") || u.contains("第三项") || u.contains("最后一项")) {
                scope = "SUBSET";
            } else if (u.contains("全部") || u.contains("整单") || u.contains("整张") || u.contains("所有") || u.contains("取消预约")) {
                scope = "ALL_REMAINING";
            }
        }

        if (textHadUnknownAlias) {
            UUID clarRunId = persistClarificationRun(actor, tenantId, sessionId, snap, commandId, previewFingerprint, commandGuard, commandResult,
                "UNKNOWN_TASK_ALIAS_CLARIFICATION");
            return new PreparedChangeResult(clarRunId, sessionId, appointmentId, snap.version(),
                ChangeIntent.CLARIFY, null, ChangeStage.NEEDS_CLARIFICATION, null, null, List.of(),
                "UNKNOWN_TASK_ALIAS_CLARIFICATION", false);
        }

        // §14.1 + D-M08-05 §1: STOP_RUN queries LIMIT 2 active runs; 0->no-op, 1->stop, >=2->CLARIFY!
        if (intent == ChangeIntent.STOP_RUN) {
            List<UUID> activeRunIds = findActiveChangeRunsInSession(jdbc, tenantId, sessionId, self.patientId(), appointmentId, 2);
            if (activeRunIds.size() >= 2) {
                UUID clarRunId = persistClarificationRun(actor, tenantId, sessionId, snap, commandId, previewFingerprint, commandGuard, commandResult,
                    "AMBIGUOUS_ACTIVE_CHANGE_RUNS: 请指定需要停止的具体变更会话ID");
                return new PreparedChangeResult(clarRunId, sessionId, appointmentId, snap.version(),
                    ChangeIntent.CLARIFY, null, ChangeStage.NEEDS_CLARIFICATION, null, null, List.of(),
                    "AMBIGUOUS_ACTIVE_CHANGE_RUNS: 请指定需要停止的具体变更会话ID", false);
            }
            if (activeRunIds.size() == 1) {
                UUID activeRunId = activeRunIds.getFirst();
                StopChangeRunResult stopped = stopChangeRun(actor, tenantId, activeRunId, commandId);
                return new PreparedChangeResult(activeRunId, sessionId, appointmentId, snap.version(),
                    ChangeIntent.STOP_RUN, null, stopped.stage(), null, null, List.of(),
                    stopped.reason(), false);
            }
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
            UUID clarRunId = persistClarificationRun(actor, tenantId, sessionId, snap, commandId, previewFingerprint, commandGuard, commandResult,
                "请明确您要改约、取消全部剩余检查，还是停止本次会话。");
            return new PreparedChangeResult(clarRunId, sessionId, appointmentId, snap.version(),
                ChangeIntent.CLARIFY, null, ChangeStage.NEEDS_CLARIFICATION, null, null, List.of(),
                "请明确您要改约、取消全部剩余检查，还是停止本次会话。", false);
        }

        ChangeAction action = intent == ChangeIntent.CANCEL_APPOINTMENT ? ChangeAction.CANCEL : ChangeAction.RESCHEDULE;

        // §14.1: Set equality check when BOTH R (textTargets) and U (structuredTargets) are non-empty!
        if (!textTargets.isEmpty() && !structuredTargets.isEmpty() && !textTargets.equals(structuredTargets)) {
            UUID clarRunId = persistClarificationRun(actor, tenantId, sessionId, snap, commandId, previewFingerprint, commandGuard, commandResult,
                "SCOPE_CONFLICT_TEXT_VS_STRUCTURED");
            return new PreparedChangeResult(clarRunId, sessionId, appointmentId, snap.version(),
                ChangeIntent.CLARIFY, action, ChangeStage.NEEDS_CLARIFICATION, null, null, List.of(),
                "SCOPE_CONFLICT_TEXT_VS_STRUCTURED", false);
        }

        // §14.1: Strict cancel scope adjudication: SUBSET or UNSPECIFIED ALWAYS clarifies; NEVER compare count alone!
        if (action == ChangeAction.CANCEL) {
            boolean textOk = textTargets.isEmpty() || textTargets.equals(cancellableTaskIds);
            boolean structOk = structuredTargets.isEmpty() || structuredTargets.equals(cancellableTaskIds);
            if (!"ALL_REMAINING".equals(scope) || cancellableTaskIds.isEmpty() || !textOk || !structOk) {
                String code = "SUBSET".equals(scope) ? "PARTIAL_CANCEL_REQUIRES_CLARIFICATION" : "CANCEL_SCOPE_UNSPECIFIED";
                UUID clarRunId = persistClarificationRun(actor, tenantId, sessionId, snap, commandId, previewFingerprint, commandGuard, commandResult, code);
                return new PreparedChangeResult(clarRunId, sessionId, appointmentId, snap.version(),
                    intent, action, ChangeStage.NEEDS_CLARIFICATION, null, null, List.of(), code, false);
            }
        }

        List<UUID> effectiveRequestedTasks = !structuredTargets.isEmpty()
            ? new ArrayList<>(structuredTargets) : new ArrayList<>(textTargets);

        TargetValidationResult tv = AgentChangeAuthStateMachine.validateTargetSet(action, snap.tasks(), effectiveRequestedTasks);
        if (!tv.valid()) {
            if (tv.needsClarification()) {
                UUID clarRunId = persistClarificationRun(actor, tenantId, sessionId, snap, commandId, previewFingerprint, commandGuard, commandResult, tv.code());
                return new PreparedChangeResult(clarRunId, sessionId, appointmentId, snap.version(),
                    intent, action, ChangeStage.NEEDS_CLARIFICATION, null, null, List.of(), tv.code(), false);
            }
            throw new ChangeAgentException(409, tv.code(), "Invalid target set: " + tv.code());
        }

        // §14.2: Merge historical hard constraints + current utterance/proposal constraints; NEVER drop empty window intersection!
        PatientConstraintInput effectiveConstraints = null;
        if (action == ChangeAction.RESCHEDULE) {
            ConstraintBuildOutcome cbo = buildConstraintsFromUtteranceAndProposal(
                jdbc, tenantId, snap, tv.targetSetM(), utterance, pyProp, windowStart, windowEnd);
            if (cbo.needsClarification()) {
                UUID clarRunId = persistClarificationRun(actor, tenantId, sessionId, snap, commandId, previewFingerprint, commandGuard, commandResult, cbo.clarificationCode());
                return new PreparedChangeResult(clarRunId, sessionId, appointmentId, snap.version(),
                    ChangeIntent.CLARIFY, action, ChangeStage.NEEDS_CLARIFICATION, null, null, List.of(), cbo.clarificationCode(), false);
            }
            effectiveConstraints = cbo.input();
        }

        // Stage A (§15.1): Atomically persist command receipt + INIT run (with concurrent unique-conflict recovery!)
        UUID execRunId = createInitialChangeRun(actor, tenantId, sessionId, snap, commandId, previewFingerprint, commandGuard, commandResult);
        pHook.onPreviewStage(PreviewFaultPoint.AFTER_STAGE_A);

        // §14.1.3: Fixed whitelist reason ONLY (NEVER append raw user utterance!)
        String opAction = action == ChangeAction.CANCEL ? AppointmentChangeService.OP_CANCEL : AppointmentChangeService.OP_RESCHEDULE;
        String reason = "AGENT_" + opAction;
        ChangePlanRequest req = new ChangePlanRequest(
            opAction, snap.version(), reason,
            action == ChangeAction.CANCEL ? List.of() : new ArrayList<>(tv.targetSetM()),
            windowStart, windowEnd, effectiveConstraints);

        // §15.1: Compute candidates strictly OUTSIDE any DB write lock/transaction!
        PreparedChangeBatch batch;
        try {
            batch = changeService.prepareChangePlansOutsideTx(actor, tenantId, appointmentId, req, mode);
        } catch (HoldException hex) {
            markRunConflict(actor, tenantId, execRunId, hex.code().name());
            throw translateHoldException(hex);
        } catch (IdentityService.NotFound nf) {
            throw new ChangeAgentException(404, "NOT_FOUND", "Appointment not found", nf);
        }

        GenerateChangePlansResult gen = batch.result();
        if (!"FEASIBLE".equals(gen.status()) || gen.plans().isEmpty()) {
            markRunConflict(actor, tenantId, execRunId, gen.status());
            throw new ChangeAgentException(409, "CHANGE_PREVIEW_INFEASIBLE",
                "Change preview yielded no feasible candidates: " + gen.status());
        }

        // §15.1: Bind effective serialized constraints digest (NOT raw utterance!) into sourceDigestP
        String effectiveConstraintsDigest = effectiveConstraints == null
            ? IdentityService.digest("CANCEL_NO_CONSTR")
            : IdentityService.digest(PatientConstraintCodec.serializeV2(effectiveConstraints));
        ChangeContextKey ctxKey = new ChangeContextKey(
            tenantId, self.principalId(), self.patientId(), sessionId, execRunId,
            appointmentId, snap.holdId(), snap.orderId(), snap.orderRevision());
        String sourceDigestP = AgentChangeAuthStateMachine.computeChangeSourceDigestP(
            ctxKey, action, snap.version(), snap.tasks(), tv.targetSetM(), tv.fixedSetF(),
            snap.policyDigest(), effectiveConstraintsDigest,
            "primary", windowStart, windowEnd, 1L);
        String plansDigest = computePreparedChangePlansDigest(gen.groupId(), gen.plans());

        // Stage B (§15.1): Persist appointment_change rows + tool ledger + booking_action + checkpoint + PREVIEW_READY atomically in ONE root tx!
        final PreparedChangeBatch finalBatch = batch;
        final GenerateChangePlansResult finalGen = gen;
        try {
            identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
                JdbcTemplate txJdbc = ctx.jdbc();
                Self txSelf = ctx.identity();
                AuthSessionInfo authSess = loadActiveAuthSessionInTx(txJdbc, tenantId, actor);
                Instant dbNow = dbNow(txJdbc);

                // Atomic save of all appointment_change rows inside THIS same root tx!
                changeService.persistPreparedChangeBatchInTx(txJdbc, txSelf, tenantId, finalBatch, "AGENT", execRunId);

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

                int cas = txJdbc.update("""
                    UPDATE agent_run
                    SET phase = 'PREVIEW_READY', booking_stage = 'PREVIEW_READY',
                        stage_version = 2, run_version = run_version + 1,
                        head_seq = 2, checkpoint_seq = 2,
                        prepared_group_id = ?, prepared_plans_digest = ?, updated_at = clock_timestamp()
                    WHERE tenant_id = ? AND id = ? AND booking_stage = 'INIT'
                    """, finalGen.groupId(), plansDigest, tenantId, execRunId);
                if (cas != 1) {
                    throw new ChangeAgentException(409, "STAGE_B_CAS_FAILED", "Run stage changed concurrently before PREVIEW_READY");
                }

                String prevDig = loadCheckpointDigest(txJdbc, tenantId, execRunId, 1L);
                Map<String, Object> ckpt = new LinkedHashMap<>();
                ckpt.put("stage", ChangeStage.PREVIEW_READY.name());
                ckpt.put("stageVersion", 2L);
                ckpt.put("appointmentId", appointmentId.toString());
                ckpt.put("expectedVersion", snap.version());
                ckpt.put("action", action.name());
                ckpt.put("sourceDigestP", sourceDigestP);
                ckpt.put("constraintsDigest", effectiveConstraintsDigest);
                ckpt.put("zoneId", snap.zoneId());
                ckpt.put("preparedGroupId", finalGen.groupId().toString());
                ckpt.put("preparedPlansDigest", plansDigest);
                appendEventAndCheckpointInTx(txJdbc, tenantId, execRunId, 2L, "PREPARE_CHANGE",
                    commandId, reqDigest, "chg_group:" + finalGen.groupId(), ckpt, prevDig);

                pHook.onPreviewStage(PreviewFaultPoint.BEFORE_STAGE_B_COMMIT);
                return null;
            });
        } catch (ChangeAgentException cae) {
            throw cae;
        } catch (HoldException hex) {
            throw translateHoldException(hex);
        } catch (IdentityService.Denied d) {
            throw new ChangeAgentException(403, "UNAUTHORIZED", d.getMessage(), d);
        } catch (IdentityService.ClockUncertain cu) {
            throw new ChangeAgentException(503, "CLOCK_UNCERTAIN", cu.getMessage(), cu);
        }

        pHook.onPreviewStage(PreviewFaultPoint.AFTER_STAGE_B_COMMIT);
        return new PreparedChangeResult(execRunId, sessionId, appointmentId, snap.version(),
            intent, action, ChangeStage.PREVIEW_READY, finalGen.groupId(), finalGen.solverPath(),
            finalGen.plans(), null, false);
    }

    private List<UUID> findActiveChangeRunsInSession(
        JdbcTemplate txJdbc, UUID tenantId, UUID sessionId, UUID patientId, UUID appointmentId, int limit
    ) {
        var rows = txJdbc.queryForList("""
            SELECT id FROM agent_run
            WHERE tenant_id = ? AND session_id = ? AND patient_id = ? AND appointment_id = ?
              AND run_kind = 'CHANGE_EXECUTION'
              AND booking_stage NOT IN ('CHANGE_APPLIED', 'STOPPED', 'CONFLICT', 'EXPIRED', 'UNKNOWN', 'NEEDS_CLARIFICATION')
            ORDER BY created_at DESC LIMIT ?
            """, tenantId, sessionId, patientId, appointmentId, limit);
        List<UUID> out = new ArrayList<>(rows.size());
        for (var r : rows) out.add((UUID) r.get("id"));
        return out;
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
            return identity.withPatientHoldTransaction(actor, tenantId, ctx -> authorizeChangeInTx(actor, tenantId, execRunId, commandId, actionId, changeId, providedGrantG, providedViewV, expiresAt, authExpiresAt, ctx, reqDigest, truncExp));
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
        boolean critical=Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM agent_booking_action WHERE tenant_id=? AND run_id=? AND principal_id=? AND action_type='CANCEL_APPOINTMENT' AND status='AUTHORIZED')",Boolean.class,tenantId,execRunId,actor.id()));
        try(var scope=critical ? com.medslot.infrastructure.overload.CriticalConnectionScope.open() : null) {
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

        // §11.1: Same-fence ticket MUST NEVER grant re-entry into TB!
        // If this fence already reserved a ticket, caller must reconcile or wait for a new lease/fence.
        Integer existingForFence = txJdbc.queryForObject("""
            SELECT COUNT(*) FROM agent_attempt_ticket
            WHERE tenant_id = ? AND run_id = ? AND action_id = ? AND fence = ?
            """, Integer.class, tenantId, execRunId, action.actionId(), expectedFence);
        if (existingForFence != null && existingForFence > 0) {
            throw new ChangeAgentException(409, "FENCE_TICKET_ALREADY_USED",
                "Attempt ticket already consumed for fence=" + expectedFence + "; re-entering TB on same fence is forbidden");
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
            return identity.withPatientHoldTransaction(actor, tenantId, ctx -> stopChangeRunInTx(actor, tenantId, execRunId, commandId, ctx));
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
                                String status, long version, String zoneId, String policyDigest, Instant snapshotAsOf,
                                List<TaskSnapshot> tasks, Map<UUID, UUID> itemIdByTaskId,
                                Map<String, UUID> taskIdByAlias, Map<UUID, String> displayNameByTaskId) {}
    private record ConstraintBuildOutcome(boolean needsClarification, String clarificationCode, PatientConstraintInput input) {}
    private record AuthSessionInfo(UUID sessionRef, Instant expiresAt) {}
    private record JobRow(String state, String owner, long fence, Instant leaseUntil) {}
    private record ChangeRunRow(UUID id, UUID sessionId, UUID orderId, long orderRevision, UUID appointmentId,
                                UUID changeId, String phase, ChangeStage stage, long stageVersion,
                                long headSeq, long checkpointSeq, String outcomeCode) {}
    private record PreviewCkptMeta(String sourceDigestP, String zoneId) {}
    private record ChangePlanDbRow(UUID changeId, UUID appointmentId, String action, long expectedVersion,
                                   String oldSnapshotJson, String newSnapshotJson, String affectedTaskIdsJson,
                                   String planDigest, Instant expiresAt, String state, String purpose,
                                   UUID agentRunId, Long resultVersion) {}
    private record ChangeActionRow(String actionId, String actionType, UUID appointmentId, UUID changeId,
                                   long expectedVersion, UUID bookingKey, String status, Instant expiresAt,
                                   UUID authSessionRef, int businessAttempts, String resultRef) {}
    private record ChangeReceiptRow(String requestDigest, String responseJson, UUID appointmentId,
                                    UUID changeId, String action, long resultVersion, String appointmentStatus) {}
    private record TbChangeOutcome(String actionId, ChangeAction action, UUID bookingKey, UUID appointmentId,
                                   UUID changeId, long resultVersion, String appointmentStatus, boolean recoveredFromReceipt) {}

    private void verifySessionOwnershipIfExists(
        JdbcTemplate txJdbc, UUID tenantId, UUID sessionId, UUID principalId, UUID patientId
    ) {
        var rows = txJdbc.queryForList(
            "SELECT principal_id, patient_id FROM agent_session WHERE tenant_id = ? AND id = ?",
            tenantId, sessionId);
        if (!rows.isEmpty()) {
            var r = rows.getFirst();
            if (!principalId.equals(r.get("principal_id")) || !patientId.equals(r.get("patient_id"))) {
                throw new ChangeAgentException(404, "OUT_OF_SCOPE",
                    "Session does not belong to authenticated patient");
            }
        }
    }

    private Optional<PreparedChangeResult> findPreviewReceiptReplay(
        JdbcTemplate txJdbc, UUID tenantId, UUID sessionId, String commandId,
        String fingerprint, Self self, ApptSnapshot snap
    ) {
        var rows = txJdbc.queryForList("""
            SELECT request_digest, run_id
            FROM agent_session_start_receipt
            WHERE tenant_id = ? AND session_id = ? AND command_id = ?
            """, tenantId, sessionId, commandId);
        if (rows.isEmpty()) return Optional.empty();
        var r = rows.getFirst();
        if (!fingerprint.equals(r.get("request_digest"))) {
            throw new ChangeAgentException(409, "IDEMPOTENCY_CONFLICT",
                "Preview commandId reused with different request parameters");
        }
        UUID existingRunId = (UUID) r.get("run_id");
        ChangeRunRow run = loadChangeRunForPatient(txJdbc, tenantId, self, existingRunId, false);
        UUID groupId = txJdbc.queryForObject(
            "SELECT prepared_group_id FROM agent_run WHERE tenant_id = ? AND id = ?",
            UUID.class, tenantId, existingRunId);

        List<ChangePlanCandidateView> plans = new ArrayList<>();
        ChangeAction act = null;
        if (groupId != null) {
            var pRows = txJdbc.queryForList("""
                SELECT id, rank, action, plan_digest, expires_at, expected_version, affected_task_ids::text AS aff
                FROM appointment_change
                WHERE tenant_id = ? AND agent_run_id = ? AND group_id = ? AND purpose = 'AGENT'
                ORDER BY rank ASC
                """, tenantId, existingRunId, groupId);
            for (var pr : pRows) {
                String aStr = (String) pr.get("action");
                act = AppointmentChangeService.OP_CANCEL.equals(aStr) ? ChangeAction.CANCEL : ChangeAction.RESCHEDULE;
                List<UUID> aff = parseJsonList((String) pr.get("aff")).stream().map(UUID::fromString).toList();
                plans.add(new ChangePlanCandidateView(
                    (UUID) pr.get("id"), ((Number) pr.get("rank")).intValue(), aStr,
                    (String) pr.get("plan_digest"),
                    toInstant(pr.get("expires_at")),
                    ((Number) pr.get("expected_version")).longValue(),
                    aff, List.of(), List.of(), List.of(),
                    new ReleaseSummaryView(0, Map.of(), Map.of()), true));
            }
        }
        ChangeIntent intent = act == ChangeAction.CANCEL ? ChangeIntent.CANCEL_APPOINTMENT
            : (act == ChangeAction.RESCHEDULE ? ChangeIntent.RESCHEDULE : ChangeIntent.CLARIFY);
        return Optional.of(new PreparedChangeResult(existingRunId, sessionId, run.appointmentId(),
            snap.version(), intent, act, run.stage(), groupId, "REPLAYED", plans,
            run.stage() == ChangeStage.NEEDS_CLARIFICATION ? run.outcomeCode() : null, true));
    }

    private static Instant toInstant(Object o) {
        if (o == null) return null;
        if (o instanceof Instant inst) return inst;
        if (o instanceof OffsetDateTime odt) return odt.toInstant();
        if (o instanceof java.sql.Timestamp ts) return ts.toInstant();
        return Instant.parse(o.toString());
    }

    private ChangeProposalResult invokePythonChangeExtractorIfConfigured(
        JdbcTemplate txJdbc, UUID tenantId, UUID sessionId, ApptSnapshot snap, String utterance
    ) {
        if (pythonExe == null || agentDir == null) return null;
        List<Map<String, Object>> taskViews = new ArrayList<>();
        int idx = 1;
        for (TaskSnapshot ts : snap.tasks()) {
            taskViews.add(Map.of(
                "alias", "t" + (idx++),
                "displayName", snap.displayNameByTaskId().getOrDefault(ts.taskId(), "检查项"),
                "status", ts.status()));
        }
        List<Map<String, Object>> eqViews = new ArrayList<>();
        var eqRows = txJdbc.queryForList(
            "SELECT id, name FROM equipment WHERE tenant_id = ? ORDER BY id ASC", tenantId);
        int eqIdx = 1;
        for (var er : eqRows) {
            eqViews.add(Map.of("alias", "eq" + (eqIdx++), "displayName", Objects.toString(er.get("name"), "")));
        }
        Map<String, Object> ctxMap = new LinkedHashMap<>();
        ctxMap.put("zoneId", snap.zoneId());
        ctxMap.put("tasks", taskViews);
        ctxMap.put("equipment", eqViews);
        return IsolatedPythonAgentHost.extractChangeProposalStandalone(
            pythonExe, agentDir, "chg-sess-" + sessionId.toString().substring(0, 8), "t1", utterance, ctxMap, 5_000L);
    }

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
        Instant asOf = dbNow(txJdbc);

        // §9.3: Read DISTINCT zone_id across ALL items of the order (never LIMIT 1 or default Asia/Shanghai!)
        List<String> zones = txJdbc.queryForList("""
            SELECT DISTINCT bp.zone_id
            FROM exam_order_rule_binding b
            JOIN exam_booking_policy bp ON bp.tenant_id = b.tenant_id AND bp.exam_item_id = b.exam_item_id
            WHERE b.tenant_id = ? AND b.order_id = ? AND b.revision = ?
              AND bp.zone_id IS NOT NULL
            """, String.class, tenantId, orderId, orderRev);
        if (zones.isEmpty()) {
            throw new ChangeAgentException(409, "TIMEZONE_MISSING", "Order items lack authoritative exam_booking_policy.zone_id");
        }
        if (zones.size() > 1) {
            throw new ChangeAgentException(409, "MIXED_TIMEZONES", "Order items have conflicting timezones: " + zones);
        }
        String zoneId = zones.getFirst();

        List<String> ruleDigests = txJdbc.queryForList("""
            SELECT s.digest FROM exam_order_rule_binding b
            JOIN exam_rule_snapshot s ON s.tenant_id = b.tenant_id AND s.id = b.rule_ref
            WHERE b.tenant_id = ? AND b.order_id = ? AND b.revision = ?
            ORDER BY b.item_id::text ASC
            """, String.class, tenantId, orderId, orderRev);
        String policyDigest = IdentityService.digest("POL:" + String.join("|", ruleDigests));

        Map<UUID, UUID> itemIdByTaskId = new LinkedHashMap<>();
        Map<String, UUID> taskIdByAlias = new LinkedHashMap<>();
        Map<UUID, String> displayNameByTaskId = new LinkedHashMap<>();
        int[] seq = {1};
        List<TaskSnapshot> tRows = txJdbc.query("""
            SELECT et.id, et.item_id, et.version, et.status, et.recovery_status,
                   et.checked_in_at IS NOT NULL AS checked_in, ei.name
            FROM exam_task et
            JOIN hold_item hi ON hi.tenant_id = et.tenant_id AND hi.hold_id = et.hold_id AND hi.item_id = et.item_id
            JOIN exam_order_rule_binding b ON b.tenant_id = et.tenant_id AND b.order_id = ? AND b.revision = ? AND b.item_id = et.item_id
            JOIN exam_item ei ON ei.tenant_id = b.tenant_id AND ei.id = b.exam_item_id
            WHERE et.tenant_id = ? AND et.appointment_id = ?
            ORDER BY hi.service_start ASC, et.id::text ASC
            """, (rs, n) -> {
                UUID taskId = rs.getObject(1, UUID.class);
                UUID itemId = rs.getObject(2, UUID.class);
                itemIdByTaskId.put(taskId, itemId);
                taskIdByAlias.put("t" + (seq[0]++), taskId);
                displayNameByTaskId.put(taskId, rs.getString(7));
                return new TaskSnapshot(
                    taskId, rs.getLong(3), rs.getString(4),
                    "AT_RISK".equals(rs.getString(5)), rs.getBoolean(6));
            }, orderId, orderRev, tenantId, appointmentId);

        return new ApptSnapshot(appointmentId, (UUID) r.get("hold_id"), orderId, orderRev,
            (String) r.get("status"), ((Number) r.get("version")).longValue(), zoneId, policyDigest, asOf,
            tRows, itemIdByTaskId, taskIdByAlias, displayNameByTaskId);
    }

    private ConstraintBuildOutcome buildConstraintsFromUtteranceAndProposal(
        JdbcTemplate txJdbc, UUID tenantId, ApptSnapshot snap, Set<UUID> targetTaskIds,
        String utterance, ChangeProposalResult pyProp, Instant windowStart, Instant windowEnd
    ) {
        ZoneId zone = ZoneId.of(snap.zoneId());
        String u = Objects.toString(utterance, "");

        // Load ALL equipment in tenant (both AVAILABLE and UNAVAILABLE) so unavailable requested equipment
        // is NEVER silently dropped from hard constraints (§9.3)!
        var allEqRows = txJdbc.queryForList(
            "SELECT id, name, operating_status FROM equipment WHERE tenant_id = ? ORDER BY id ASC", tenantId);
        Map<String, UUID> availEqByAlias = new LinkedHashMap<>();
        Map<String, String> statusByAlias = new LinkedHashMap<>();
        Set<UUID> allAvailEqIds = new LinkedHashSet<>();
        int eqIdx = 1;
        for (var er : allEqRows) {
            String alias = "eq" + (eqIdx++);
            UUID eid = (UUID) er.get("id");
            String st = Objects.toString(er.get("operating_status"), "");
            statusByAlias.put(alias, st);
            if ("AVAILABLE".equals(st)) {
                availEqByAlias.put(alias, eid);
                allAvailEqIds.add(eid);
            }
        }

        Set<UUID> matchedEq = new LinkedHashSet<>();
        if (pyProp != null && pyProp.protocolOk()) {
            for (String reqAlias : pyProp.requestedEquipmentAliases()) {
                if (!"AVAILABLE".equals(statusByAlias.get(reqAlias))) {
                    return new ConstraintBuildOutcome(true, "REQUESTED_EQUIPMENT_UNAVAILABLE:" + reqAlias, null);
                }
                matchedEq.add(availEqByAlias.get(reqAlias));
            }
            if (!pyProp.excludedEquipmentAliases().isEmpty()) {
                Set<UUID> allowed = matchedEq.isEmpty() ? new LinkedHashSet<>(allAvailEqIds) : new LinkedHashSet<>(matchedEq);
                for (String exAlias : pyProp.excludedEquipmentAliases()) {
                    UUID exId = availEqByAlias.get(exAlias);
                    if (exId != null) allowed.remove(exId);
                }
                if (allowed.isEmpty()) {
                    return new ConstraintBuildOutcome(true, "EQUIPMENT_DOMAIN_EMPTY_AFTER_EXCLUSION", null);
                }
                matchedEq = allowed;
            }
        } else {
            for (var er : allEqRows) {
                String name = Objects.toString(er.get("name"), "");
                if (!name.isBlank() && u.contains(name)) {
                    if (!"AVAILABLE".equals(er.get("operating_status"))) {
                        return new ConstraintBuildOutcome(true, "REQUESTED_EQUIPMENT_UNAVAILABLE:" + name, null);
                    }
                    matchedEq.add((UUID) er.get("id"));
                }
            }
        }

        // §14.2 + D-M08-05 §1: Recover full multi-step historical hard constraints; block if any layer is unrecoverable!
        HistoricalConstraintOutcome histOutcome = loadHistoricalHardConstraints(txJdbc, tenantId, snap);
        if (histOutcome.unrecoverable()) {
            return new ConstraintBuildOutcome(true, histOutcome.errorCode(), null);
        }
        PatientConstraintInput historicalBase = histOutcome.constraints();

        // Anchor relative date strictly to PG snapshot asOf (NEVER LocalDate.now()!)
        LocalDate anchorDate = snap.snapshotAsOf().atZone(zone).toLocalDate();
        boolean explicitDateSpecified = false;
        LocalDate targetDate = windowStart != null ? windowStart.atZone(zone).toLocalDate() : anchorDate.plusDays(1);
        if (pyProp != null && pyProp.protocolOk()) {
            if (pyProp.dayOffset() != null) {
                targetDate = anchorDate.plusDays(pyProp.dayOffset());
                explicitDateSpecified = true;
            } else if (pyProp.weekday() != null) {
                int diff = (pyProp.weekday() - anchorDate.getDayOfWeek().getValue() + 7) % 7;
                if (diff == 0) diff = 7;
                targetDate = anchorDate.plusDays(diff);
                explicitDateSpecified = true;
            }
        }

        TimeInterval subWin = null;
        String period = (pyProp != null && pyProp.protocolOk()) ? pyProp.period()
            : (u.contains("下午") ? "AFTERNOON" : (u.contains("上午") ? "MORNING" : null));
        if ("AFTERNOON".equals(period)) {
            Instant s = ZonedDateTime.of(targetDate, LocalTime.of(13, 0), zone).toInstant();
            Instant e = ZonedDateTime.of(targetDate, LocalTime.of(18, 0), zone).toInstant();
            if (windowStart != null && s.isBefore(windowStart)) s = windowStart;
            if (windowEnd != null && e.isAfter(windowEnd)) e = windowEnd;
            if (!s.isBefore(e)) {
                return new ConstraintBuildOutcome(true, "WINDOW_INTERSECTION_EMPTY", null);
            }
            subWin = new TimeInterval(s, e);
        } else if ("MORNING".equals(period)) {
            Instant s = ZonedDateTime.of(targetDate, LocalTime.of(8, 0), zone).toInstant();
            Instant e = ZonedDateTime.of(targetDate, LocalTime.of(12, 0), zone).toInstant();
            if (windowStart != null && s.isBefore(windowStart)) s = windowStart;
            if (windowEnd != null && e.isAfter(windowEnd)) e = windowEnd;
            if (!s.isBefore(e)) {
                return new ConstraintBuildOutcome(true, "WINDOW_INTERSECTION_EMPTY", null);
            }
            subWin = new TimeInterval(s, e);
        } else if (explicitDateSpecified) {
            // Standalone explicit date MUST constrain to that local day in authoritative ZoneId!
            Instant s = ZonedDateTime.of(targetDate, LocalTime.MIDNIGHT, zone).toInstant();
            Instant e = ZonedDateTime.of(targetDate.plusDays(1), LocalTime.MIDNIGHT, zone).toInstant();
            if (windowStart != null && s.isBefore(windowStart)) s = windowStart;
            if (windowEnd != null && e.isAfter(windowEnd)) e = windowEnd;
            if (!s.isBefore(e)) {
                return new ConstraintBuildOutcome(true, "WINDOW_INTERSECTION_EMPTY", null);
            }
            subWin = new TimeInterval(s, e);
        }

        Instant latestEnd = null;
        if (pyProp != null && pyProp.protocolOk() && pyProp.latestFinishHm() != null) {
            LocalTime lt = LocalTime.parse(pyProp.latestFinishHm());
            latestEnd = ZonedDateTime.of(targetDate, lt, zone).toInstant();
        }

        boolean explicitEquipReplace = u.contains("改用") || u.contains("换成") || u.contains("更换为")
            || (u.contains("不用") && !matchedEq.isEmpty());

        Map<UUID, Set<UUID>> reqEquip = new LinkedHashMap<>();
        Map<UUID, Set<UUID>> reqStaff = new LinkedHashMap<>();
        Map<UUID, List<TimeInterval>> perItemWin = new LinkedHashMap<>();
        for (TaskSnapshot ts : snap.tasks()) {
            if (!targetTaskIds.contains(ts.taskId())) continue;
            UUID itemId = snap.itemIdByTaskId().get(ts.taskId());
            if (itemId == null) continue;

            // §9.5: Explicit replacement clears ONLY the replaced old patient equipment constraint for target items;
            // otherwise intersect historical & new equipment constraints!
            Set<UUID> histEq = historicalBase != null
                ? historicalBase.requiredEquipmentIds().getOrDefault(itemId, Set.of()) : Set.of();
            Set<UUID> mergedEq;
            if (explicitEquipReplace && !matchedEq.isEmpty()) {
                mergedEq = new LinkedHashSet<>(matchedEq);
            } else if (!histEq.isEmpty() && !matchedEq.isEmpty()) {
                mergedEq = new LinkedHashSet<>(histEq);
                mergedEq.retainAll(matchedEq);
                if (mergedEq.isEmpty()) {
                    return new ConstraintBuildOutcome(true, "EQUIPMENT_CONFLICT_WITH_HISTORY", null);
                }
            } else if (!matchedEq.isEmpty()) {
                mergedEq = new LinkedHashSet<>(matchedEq);
            } else {
                mergedEq = new LinkedHashSet<>(histEq);
            }
            if (!mergedEq.isEmpty()) reqEquip.put(itemId, mergedEq);

            if (historicalBase != null) {
                Set<UUID> histStaff = historicalBase.requiredStaffIds().getOrDefault(itemId, Set.of());
                if (!histStaff.isEmpty()) reqStaff.put(itemId, new LinkedHashSet<>(histStaff));
            }

            // §9.5: Intersect still-valid historical per-item allowed windows with new subWin (when same date)
            List<TimeInterval> histWins = historicalBase != null
                ? historicalBase.perItemAllowedWindows().getOrDefault(itemId, List.of()) : List.of();
            if (subWin != null && !histWins.isEmpty() && !explicitDateSpecified) {
                List<TimeInterval> intersected = new ArrayList<>();
                for (TimeInterval hw : histWins) {
                    Instant is = hw.start().isAfter(subWin.start()) ? hw.start() : subWin.start();
                    Instant ie = hw.end().isBefore(subWin.end()) ? hw.end() : subWin.end();
                    if (is.isBefore(ie)) intersected.add(new TimeInterval(is, ie));
                }
                if (intersected.isEmpty()) {
                    return new ConstraintBuildOutcome(true, "WINDOW_INTERSECTION_EMPTY", null);
                }
                perItemWin.put(itemId, intersected);
            } else if (subWin != null) {
                perItemWin.put(itemId, List.of(subWin));
            } else if (!histWins.isEmpty() && !explicitDateSpecified) {
                perItemWin.put(itemId, histWins);
            }
        }

        // §9.5: Preserve historical latestServiceEnd (min of valid deadlines) & allowCrossDay (AND with !sameDay)!
        Instant effectiveLatestEnd = latestEnd;
        if (historicalBase != null && historicalBase.latestServiceEnd() != null) {
            Instant histEnd = historicalBase.latestServiceEnd();
            LocalDate histEndDate = histEnd.atZone(zone).toLocalDate();
            if (!explicitDateSpecified || histEndDate.equals(targetDate)) {
                if (effectiveLatestEnd == null || histEnd.isBefore(effectiveLatestEnd)) {
                    effectiveLatestEnd = histEnd;
                }
            }
        }
        boolean sameDay = (pyProp != null && pyProp.protocolOk() && pyProp.sameDayRequired())
            || u.contains("同一天") || u.contains("当天")
            || (historicalBase != null && historicalBase.sameDayRequired());
        boolean allowCrossDay = (historicalBase == null || historicalBase.allowCrossDay()) && !sameDay;
        return new ConstraintBuildOutcome(false, null, new PatientConstraintInput(
            perItemWin, reqStaff, reqEquip, Map.of(), Map.of(), Map.of(),
            effectiveLatestEnd, sameDay, allowCrossDay, zone, 5, List.of()));
    }

    private record HistoricalConstraintOutcome(boolean unrecoverable, String errorCode, PatientConstraintInput constraints) {}

    private HistoricalConstraintOutcome loadHistoricalHardConstraints(JdbcTemplate txJdbc, UUID tenantId, ApptSnapshot snap) {
        List<PatientConstraintInput> layers = new ArrayList<>();
        // 1. Initial schedule_plan.constraints via booking_hold.plan_id (oldest layer)
        var planRows = txJdbc.queryForList("""
            SELECT sp.constraints::text AS cjson
            FROM booking_hold bh
            JOIN schedule_plan sp ON sp.tenant_id = bh.tenant_id AND sp.id = bh.plan_id
            WHERE bh.tenant_id = ? AND bh.id = ?
            """, tenantId, snap.holdId());
        if (!planRows.isEmpty() && planRows.getFirst().get("cjson") != null) {
            String raw = planRows.getFirst().get("cjson").toString();
            DecodedConstraints dec = PatientConstraintCodec.decode(raw);
            if (!dec.recoverableHardConstraints()) {
                if (!"LEGACY_EMPTY_CHANGE_CONSTRAINTS".equals(dec.unrecoverableReason())) {
                    return new HistoricalConstraintOutcome(true,
                        "HISTORICAL_CONSTRAINTS_UNRECOVERABLE:" + dec.unrecoverableReason(), null);
                }
            } else if (dec.constraints() != null) {
                layers.add(dec.constraints());
            }
        }
        // 2. Scan ALL APPLIED RESCHEDULE appointment_change rows ordered by result_version ASC!
        var chgRows = txJdbc.queryForList("""
            SELECT result_version, constraints::text AS cjson
            FROM appointment_change
            WHERE tenant_id = ? AND appointment_id = ? AND action = 'RESCHEDULE' AND state = 'APPLIED'
            ORDER BY result_version ASC
            """, tenantId, snap.appointmentId());
        for (var cr : chgRows) {
            Object rawObj = cr.get("cjson");
            if (rawObj == null) continue;
            DecodedConstraints dec = PatientConstraintCodec.decode(rawObj.toString());
            if (!dec.recoverableHardConstraints()) {
                return new HistoricalConstraintOutcome(true,
                    "HISTORICAL_CONSTRAINTS_UNRECOVERABLE:v" + cr.get("result_version") + ":" + dec.unrecoverableReason(),
                    null);
            }
            if (dec.constraints() != null) {
                layers.add(dec.constraints());
            }
        }
        if (layers.isEmpty()) {
            return new HistoricalConstraintOutcome(false, null, null);
        }
        // Merge layers from oldest -> newest: preserve per-item equipment/staff/windows when untouched, intersect when refined!
        Map<UUID, Set<UUID>> mergedEq = new LinkedHashMap<>();
        Map<UUID, Set<UUID>> mergedStaff = new LinkedHashMap<>();
        Map<UUID, List<TimeInterval>> mergedWin = new LinkedHashMap<>();
        boolean sameDay = false;
        boolean allowCrossDay = true;
        Instant minLatestEnd = null;
        ZoneId zone = ZoneId.of(snap.zoneId());
        for (PatientConstraintInput layer : layers) {
            for (var e : layer.perItemAllowedWindows().entrySet()) {
                if (e.getValue() != null && !e.getValue().isEmpty()) {
                    mergedWin.put(e.getKey(), List.copyOf(e.getValue()));
                }
            }
            for (var e : layer.requiredEquipmentIds().entrySet()) {
                if (e.getValue() == null || e.getValue().isEmpty()) continue;
                Set<UUID> existing = mergedEq.get(e.getKey());
                if (existing == null) {
                    mergedEq.put(e.getKey(), new LinkedHashSet<>(e.getValue()));
                } else {
                    Set<UUID> inter = new LinkedHashSet<>(existing);
                    inter.retainAll(e.getValue());
                    if (inter.isEmpty()) {
                        return new HistoricalConstraintOutcome(true,
                            "HISTORICAL_CONSTRAINTS_UNRECOVERABLE:EQUIPMENT_INTERSECTION_EMPTY", null);
                    }
                    mergedEq.put(e.getKey(), inter);
                }
            }
            for (var e : layer.requiredStaffIds().entrySet()) {
                if (e.getValue() == null || e.getValue().isEmpty()) continue;
                Set<UUID> existing = mergedStaff.get(e.getKey());
                if (existing == null) {
                    mergedStaff.put(e.getKey(), new LinkedHashSet<>(e.getValue()));
                } else {
                    Set<UUID> inter = new LinkedHashSet<>(existing);
                    inter.retainAll(e.getValue());
                    if (inter.isEmpty()) {
                        return new HistoricalConstraintOutcome(true,
                            "HISTORICAL_CONSTRAINTS_UNRECOVERABLE:STAFF_INTERSECTION_EMPTY", null);
                    }
                    mergedStaff.put(e.getKey(), inter);
                }
            }
            if (layer.sameDayRequired()) sameDay = true;
            if (!layer.allowCrossDay()) allowCrossDay = false;
            if (layer.latestServiceEnd() != null) {
                if (minLatestEnd == null || layer.latestServiceEnd().isBefore(minLatestEnd)) {
                    minLatestEnd = layer.latestServiceEnd();
                }
            }
        }
        PatientConstraintInput merged = new PatientConstraintInput(
            mergedWin, mergedStaff, mergedEq, Map.of(), Map.of(), Map.of(),
            minLatestEnd, sameDay, allowCrossDay, zone, 5, List.of());
        return new HistoricalConstraintOutcome(false, null, merged);
    }

    private UUID createInitialChangeRun(
        Actor actor, UUID tenantId, UUID sessionId, ApptSnapshot snap, String commandId, String previewFingerprint, Runnable commandGuard, java.util.function.Consumer<UUID> commandResult
    ) {
        return identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
            JdbcTemplate txJdbc = ctx.jdbc();
            Self self = ctx.identity();
            commandGuard.run();
            verifySessionOwnershipIfExists(txJdbc, tenantId, sessionId, self.principalId(), self.patientId());
            UUID execRunId = UUID.randomUUID();
            txJdbc.update("""
                INSERT INTO agent_session(tenant_id, id, principal_id, patient_id)
                VALUES (?,?,?,?) ON CONFLICT (tenant_id, id) DO NOTHING
                """, tenantId, sessionId, self.principalId(), self.patientId());
            UUID originSessRef = txJdbc.query("""
                SELECT session_ref FROM auth_session
                WHERE tenant_id = ? AND principal_id = ? AND token_hash = ?
                  AND revoked_at IS NULL AND expires_at > clock_timestamp()
                LIMIT 1
                """, (rs, n) -> rs.getObject(1, UUID.class), tenantId, self.principalId(), actor.sessionHash())
                .stream().findFirst().orElse(null);
            txJdbc.update("""
                INSERT INTO agent_run(
                    tenant_id, id, session_id, principal_id, patient_id, order_id, order_revision,
                    phase, resume_from_phase, run_version, head_seq, checkpoint_seq, budget,
                    run_kind, source_run_id, booking_stage, stage_version,
                    appointment_id, change_id, outcome_code, origin_auth_session_ref)
                VALUES (?,?,?,?,?,?,?,'CREATED',NULL,1,1,1,'{"kind":"CHANGE_EXECUTION"}'::jsonb,
                    'CHANGE_EXECUTION',NULL,'INIT',1,?,NULL,NULL,?)
                """, tenantId, execRunId, sessionId, self.principalId(), self.patientId(),
                snap.orderId(), snap.orderRevision(), snap.appointmentId(), originSessRef);

            txJdbc.update("""
                INSERT INTO agent_session_start_receipt(tenant_id, session_id, command_id, request_digest, run_id)
                VALUES (?,?,?,?,?)
                """, tenantId, sessionId, commandId, previewFingerprint, execRunId);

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
            commandResult.accept(execRunId);
            return execRunId;
        });
    }

    private UUID persistClarificationRun(
        Actor actor, UUID tenantId, UUID sessionId, ApptSnapshot snap, String commandId, String previewFingerprint, Runnable commandGuard, java.util.function.Consumer<UUID> commandResult, String message
    ) {
        return identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
            JdbcTemplate txJdbc = ctx.jdbc();
            Self self = ctx.identity();
            commandGuard.run();
            verifySessionOwnershipIfExists(txJdbc, tenantId, sessionId, self.principalId(), self.patientId());
            UUID execRunId = UUID.randomUUID();
            txJdbc.update("""
                INSERT INTO agent_session(tenant_id, id, principal_id, patient_id)
                VALUES (?,?,?,?) ON CONFLICT (tenant_id, id) DO NOTHING
                """, tenantId, sessionId, self.principalId(), self.patientId());
            UUID originSessRef = txJdbc.query("""
                SELECT session_ref FROM auth_session
                WHERE tenant_id = ? AND principal_id = ? AND token_hash = ?
                  AND revoked_at IS NULL AND expires_at > clock_timestamp()
                LIMIT 1
                """, (rs, n) -> rs.getObject(1, UUID.class), tenantId, self.principalId(), actor.sessionHash())
                .stream().findFirst().orElse(null);
            txJdbc.update("""
                INSERT INTO agent_run(
                    tenant_id, id, session_id, principal_id, patient_id, order_id, order_revision,
                    phase, resume_from_phase, run_version, head_seq, checkpoint_seq, budget,
                    run_kind, source_run_id, booking_stage, stage_version,
                    appointment_id, change_id, outcome_code, origin_auth_session_ref)
                VALUES (?,?,?,?,?,?,?,'NEEDS_CLARIFICATION',NULL,1,1,1,'{"kind":"CHANGE_EXECUTION"}'::jsonb,
                    'CHANGE_EXECUTION',NULL,'NEEDS_CLARIFICATION',1,?,NULL,'NEEDS_CLARIFICATION',?)
                """, tenantId, execRunId, sessionId, self.principalId(), self.patientId(),
                snap.orderId(), snap.orderRevision(), snap.appointmentId(), originSessRef);

            txJdbc.update("""
                INSERT INTO agent_session_start_receipt(tenant_id, session_id, command_id, request_digest, run_id)
                VALUES (?,?,?,?,?)
                """, tenantId, sessionId, commandId, previewFingerprint, execRunId);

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
            commandResult.accept(execRunId);
            return execRunId;
        });
    }

    private void markRunConflict(Actor actor, UUID tenantId, UUID execRunId, String reason) {
        try {
            identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
                ctx.jdbc().update("""
                    UPDATE agent_run SET phase='CONFLICT', booking_stage='CONFLICT', outcome_code=?,
                        run_version=run_version+1, updated_at=clock_timestamp()
                    WHERE tenant_id=? AND id=?
                    """, reason, tenantId, execRunId);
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
            String apptIdStr = node.path("appointmentId").asText("");
            String chgIdStr = node.path("changeId").asText("");
            String actStr = node.path("action").asText("");
            long resVer = node.path("appointmentVersion").asLong(0);
            String st = node.path("appointmentStatus").asText("");
            if (apptIdStr.isBlank() || chgIdStr.isBlank() || actStr.isBlank() || resVer <= 0) {
                throw new ChangeAgentException(409, "RECEIPT_PAYLOAD_INCOMPLETE",
                    "operation_receipt payload missing required ChangeCommitResult fields");
            }
            return Optional.of(new ChangeReceiptRow(gotDig, respJson,
                UUID.fromString(apptIdStr), UUID.fromString(chgIdStr), actStr, resVer, st));
        } catch (ChangeAgentException cae) {
            throw cae;
        } catch (Exception e) {
            throw new ChangeAgentException(500, "RECEIPT_PARSE_ERROR", e.getMessage(), e);
        }
    }

    /**
     * D-M08-04 r2 §11.2: Strict shared receipt & DB state auditor used by TB replay, T2, and reconcile.
     * Verifies payload.(appointmentId, changeId, action, appointmentVersion) == immutable grant binding,
     * appointment_change.state == APPLIED & purpose == AGENT & result_version == expectedVersion + 1,
     * and agent_booking_action.status == CONSUMED & result_ref == "change:" + changeId.
     */
    private void auditChangeReceiptInTx(
        JdbcTemplate txJdbc, UUID tenantId, ChangeActionRow action, ChangePlanDbRow chRow, ChangeReceiptRow rec
    ) {
        if (!action.appointmentId().equals(rec.appointmentId())
            || !action.changeId().equals(rec.changeId())
            || !chRow.action().equals(rec.action())) {
            throw new ChangeAgentException(409, "RECEIPT_BINDING_MISMATCH",
                "operation_receipt payload (appointmentId/changeId/action) does not match immutable grant binding");
        }
        if (!"APPLIED".equals(chRow.state()) || !"AGENT".equals(chRow.purpose())) {
            throw new ChangeAgentException(409, "CHANGE_STATE_MISMATCH",
                "Receipt exists but appointment_change.state=" + chRow.state() + " purpose=" + chRow.purpose());
        }
        long expectedResVer = action.expectedVersion() + 1;
        if (rec.resultVersion() != expectedResVer || chRow.resultVersion() == null || chRow.resultVersion() != expectedResVer) {
            throw new ChangeAgentException(409, "CHANGE_VERSION_AUDIT_FAILED",
                "Expected exact result_version=" + expectedResVer + " got receipt=" + rec.resultVersion()
                    + " change=" + chRow.resultVersion());
        }
        if (!"CONSUMED".equals(action.status()) || !("change:" + action.changeId()).equals(action.resultRef())) {
            throw new ChangeAgentException(409, "GRANT_CONSUMPTION_AUDIT_FAILED",
                "Receipt exists but agent_booking_action status=" + action.status() + " resultRef=" + action.resultRef());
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
                   affected_task_ids::text, plan_digest, expires_at, state, purpose, agent_run_id, result_version
            FROM appointment_change
            WHERE tenant_id = ? AND id = ? AND principal_id = ? AND patient_id = ?
            """ + (forUpdate ? " FOR UPDATE" : ""),
            (rs, n) -> new ChangePlanDbRow(
                rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                rs.getLong(4), rs.getString(5), rs.getString(6), rs.getString(7),
                rs.getString(8), rs.getObject(9, OffsetDateTime.class).toInstant(),
                rs.getString(10), rs.getString(11), rs.getObject(12, UUID.class),
                rs.getObject(13) == null ? null : rs.getLong(13)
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

    /**
     * D-M08-04 r2 §10: Whitelist human-readable trusted change view DTO (CHANGE_VIEW_V2).
     * Never embeds raw oldSnapshot/newSnapshot JSON blobs; formats local times with zone offset,
     * task list, equipment IDs, and irreversible release consequences.
     */
    private String buildTrustedChangeViewJson(ChangePlanDbRow chRow, Instant expiresAt, String zoneId) {
        ZoneId zone = ZoneId.of(zoneId);
        Map<String, Object> m = new TreeMap<>();
        m.put("schema", "CHANGE_VIEW_V2");
        m.put("action", chRow.action());
        m.put("appointmentId", chRow.appointmentId().toString());
        m.put("changeId", chRow.changeId().toString());
        m.put("expectedVersion", chRow.expectedVersion());
        m.put("zoneId", zoneId);
        m.put("expiresAt", expiresAt.atZone(zone).toOffsetDateTime().toString());
        m.put("affectedTaskIds", parseJsonList(chRow.affectedTaskIdsJson()));
        var oldSchedule = summarizeSnapshotSlots(chRow.oldSnapshotJson(), zone);
        var newSchedule = summarizeSnapshotSlots(chRow.newSnapshotJson(), zone);
        var affected = new HashSet<>(parseJsonList(chRow.affectedTaskIdsJson()));
        var oldIds = oldSchedule.stream().map(row -> row.get("taskId").toString()).collect(java.util.stream.Collectors.toSet());
        var newIds = newSchedule.stream().map(row -> row.get("taskId").toString()).collect(java.util.stream.Collectors.toSet());
        boolean cancel = AppointmentChangeService.OP_CANCEL.equals(chRow.action());
        if (affected.isEmpty() || oldSchedule.size()!=affected.size() || !oldIds.equals(affected)
            || (cancel ? !newSchedule.isEmpty() : newSchedule.size()!=affected.size() || !newIds.equals(affected)))
            throw new ChangeAgentException(409,"CHANGE_VIEW_INCOMPLETE","Change view must match the exact affected task set");
        m.put("oldSchedule", oldSchedule);
        m.put("newSchedule", newSchedule);
        m.put("releaseConsequence", AppointmentChangeService.OP_CANCEL.equals(chRow.action())
            ? "IRREVERSIBLE_RELEASE_OF_REMAINING_SLOTS" : "ATOMIC_SWAP_RELEASING_OLD_SLOTS");
        return toJson(m);
    }

    private static List<String> parseJsonList(String json) {
        try {
            var n = MAPPER.readTree(json);
            List<String> out = new ArrayList<>();
            if (n.isArray()) for (var e : n) out.add(e.asText());
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static List<Map<String, Object>> summarizeSnapshotSlots(String snapJson, ZoneId zone) {
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            var root = MAPPER.readTree(snapJson);
            var slots = root.path("tasks");
            if (!slots.isArray()) throw new IllegalArgumentException("snapshot tasks missing");
            if (slots.isArray()) {
                for (var s : slots) {
                    Map<String, Object> row = new TreeMap<>();
                    row.put("taskId", s.path("taskId").asText());
                    long stUs = s.path("serviceStartMicros").asLong(0);
                    long enUs = s.path("serviceEndMicros").asLong(0);
                    row.put("localStart", Instant.ofEpochSecond(stUs / 1_000_000L, (stUs % 1_000_000L) * 1000L).atZone(zone).toOffsetDateTime().toString());
                    row.put("localEnd", Instant.ofEpochSecond(enUs / 1_000_000L, (enUs % 1_000_000L) * 1000L).atZone(zone).toOffsetDateTime().toString());
                    List<String> equips = new ArrayList<>();
                    for (var u : s.path("units")) {
                        if ("EQUIPMENT".equals(u.path("resourceKind").asText())) {
                            equips.add(u.path("resourceId").asText());
                        }
                    }
                    row.put("equipmentIds", equips);
                    out.add(row);
                }
            }
        } catch (Exception e) {
            throw new ChangeAgentException(409,"CHANGE_VIEW_INCOMPLETE","Cannot render authoritative change snapshot",e);
        }
        return out;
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
                   booking_key, status, expires_at, auth_session_ref, business_attempts, result_ref
            FROM agent_booking_action
            WHERE tenant_id = ? AND run_id = ? AND action_type IN ('RESCHEDULE', 'CANCEL_APPOINTMENT')
            ORDER BY created_at DESC LIMIT 1
            FOR UPDATE
            """, (rs, n) -> new ChangeActionRow(
                rs.getString(1), rs.getString(2), rs.getObject(3, UUID.class), rs.getObject(4, UUID.class),
                rs.getLong(5), rs.getObject(6, UUID.class), rs.getString(7),
                rs.getObject(8, OffsetDateTime.class).toInstant(), rs.getObject(9, UUID.class), rs.getInt(10),
                rs.getString(11)
            ), tenantId, execRunId);
        if (rows.isEmpty()) {
            throw new ChangeAgentException(409, "CHANGE_ACTION_NOT_FOUND", "No authorized change action found");
        }
        return rows.getFirst();
    }

    private ChangeActionRow lockChangeActionById(JdbcTemplate txJdbc, UUID tenantId, UUID execRunId, String actionId) {
        var rows = txJdbc.query("""
            SELECT action_id, action_type, appointment_id, change_id, expected_hold_version,
                   booking_key, status, expires_at, auth_session_ref, business_attempts, result_ref
            FROM agent_booking_action
            WHERE tenant_id = ? AND run_id = ? AND action_id = ?
            FOR UPDATE
            """, (rs, n) -> new ChangeActionRow(
                rs.getString(1), rs.getString(2), rs.getObject(3, UUID.class), rs.getObject(4, UUID.class),
                rs.getLong(5), rs.getObject(6, UUID.class), rs.getString(7),
                rs.getObject(8, OffsetDateTime.class).toInstant(), rs.getObject(9, UUID.class), rs.getInt(10),
                rs.getString(11)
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
    AuthorizedChangeReceipt authorizeChangeInTx(Actor actor, UUID tenantId, UUID execRunId, String commandId, String actionId,
        UUID changeId, String providedGrantG, String providedViewV, Instant expiresAt, Instant authExpiresAt, IdentityService.PatientHoldContext ctx, String reqDigest, Instant truncExp) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("requires patient root transaction");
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
    }

    AuthorizedChangeReceipt authorizeChangeInTx(Actor actor, UUID tenantId, UUID execRunId, String commandId, String actionId,
        UUID changeId, String providedGrantG, String providedViewV, Instant expiresAt, Instant authExpiresAt, IdentityService.PatientHoldContext ctx) {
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


        return authorizeChangeInTx(actor, tenantId, execRunId, commandId, actionId, changeId, providedGrantG, providedViewV, expiresAt, authExpiresAt, ctx, reqDigest, truncExp);
    }


    StopChangeRunResult stopChangeRunInTx(Actor actor, UUID tenantId, UUID execRunId, String commandId, IdentityService.PatientHoldContext ctx) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("requires patient root transaction");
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
    }

}
