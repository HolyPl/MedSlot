package com.medslot.infrastructure.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.medslot.domain.agent.AgentEventStreamModel;
import com.medslot.domain.agent.AgentEventStreamModel.*;
import com.medslot.domain.agent.TimeOfDayPreferenceRanker;
import com.medslot.domain.agent.TimeOfDayPreferenceRanker.CandidateInput;
import com.medslot.domain.agent.TimeOfDayPreferenceRanker.RankingResult;
import com.medslot.domain.agent.TimeOfDayPreferenceRanker.TimeOfDayPreference;
import com.medslot.domain.agent.AgentRunStateMachine;
import com.medslot.domain.agent.AgentRunStateMachine.*;
import com.medslot.domain.agent.ConflictDiagnosticsAndWhatIf.CounterfactualSuggestion;
import com.medslot.domain.agent.ConflictDiagnosticsAndWhatIf.EvalStatus;
import com.medslot.domain.agent.ConflictDiagnosticsAndWhatIf.NegotiationBudget;
import com.medslot.domain.agent.ConstraintIr;
import com.medslot.domain.agent.ConstraintIr.*;
import com.medslot.domain.agent.ConstraintIrCodec;
import com.medslot.domain.agent.ConstraintPatchEngine;
import com.medslot.domain.agent.ConstraintPatchEngine.*;
import com.medslot.domain.scheduling.TieredOrderScheduler.CpSatDelegate;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.agent.IsolatedPythonAgentHost.ExtractedProposal;
import com.medslot.infrastructure.agent.ReadOnlyNegotiationService.*;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * D-M08-02 r2 §10-§12: Controlled Java persistence & execution adapter for recoverable read-only
 * Agent sessions, full CKPT_V2 structured state recovery, DECIDE_V2 exact executable confirmation
 * patches, RO_V2 tool execution ledger with full authoritative facts digest, unified job->run->tool
 * lock order, fenced lease ownership, and zero business-table side effects.
 */
public final class RecoverableAgentRuntimeService {

    public static final Duration DEFAULT_LEASE = Duration.ofSeconds(15);
    public static final Duration DEFAULT_WAITING_TTL = Duration.ofMinutes(15);
    public static final int MAX_TRANSIENT_ATTEMPTS = 3;

    private static final ObjectMapper CANONICAL_MAPPER = new ObjectMapper()
        .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate txTemplate;
    private final TransactionTemplate rrReadOnlyTx;
    private final IdentityService identity;
    private final ReadOnlyNegotiationService negotiation;
    private final TransactionalOutbox outbox;
    private final Path defaultPyExe;
    private final Path defaultAgentDir;
    private final PatientTimePreferenceService preferenceService;

    public RecoverableAgentRuntimeService(
        DataSource dataSource,
        IdentityService identity,
        ReadOnlyNegotiationService negotiation,
        TransactionalOutbox outbox
    ) {
        this(dataSource, identity, negotiation, outbox, null, null, null);
    }

    public RecoverableAgentRuntimeService(
        DataSource dataSource,
        IdentityService identity,
        ReadOnlyNegotiationService negotiation,
        TransactionalOutbox outbox,
        Path pyExe,
        Path agentDir
    ) {
        this(dataSource, identity, negotiation, outbox, pyExe, agentDir, null);
    }

    public RecoverableAgentRuntimeService(
        DataSource dataSource,
        IdentityService identity,
        ReadOnlyNegotiationService negotiation,
        TransactionalOutbox outbox,
        Path pyExe,
        Path agentDir,
        PatientTimePreferenceService preferenceService
    ) {
        Objects.requireNonNull(dataSource, "dataSource");
        this.jdbc = new JdbcTemplate(dataSource);
        DataSourceTransactionManager txMgr = new DataSourceTransactionManager(dataSource);
        this.txTemplate = new TransactionTemplate(txMgr);
        this.rrReadOnlyTx = new TransactionTemplate(txMgr);
        this.rrReadOnlyTx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.rrReadOnlyTx.setReadOnly(true);
        this.identity = Objects.requireNonNull(identity, "identity");
        this.negotiation = Objects.requireNonNull(negotiation, "negotiation");
        this.outbox = Objects.requireNonNull(outbox, "outbox");
        Path resolvedAgent = agentDir != null ? agentDir : autoDetectAgentDir();
        this.defaultAgentDir = resolvedAgent;
        this.defaultPyExe = pyExe != null ? pyExe : (resolvedAgent != null ? autoDetectPython(resolvedAgent) : null);
        this.preferenceService = preferenceService;
    }

    public static final class RuntimeExceptionEx extends RuntimeException {
        private final int status;
        private final String code;

        public RuntimeExceptionEx(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        public int status() { return status; }
        public String code() { return code; }
    }

    public record RunView(
        UUID runId,
        UUID sessionId,
        UUID orderId,
        long orderRevision,
        Phase phase,
        Phase resumeFrom,
        long runVersion,
        long headSeq,
        long checkpointSeq,
        String jobState,
        long fence,
        int attempt,
        RunBudget budget,
        String pendingActionId,
        String pendingPatchDigest,
        boolean staleRelativeToOrder,
        String outcomeCode,
        String trialOnlyNotice
    ) {}

    public record ClaimedJob(
        UUID tenantId,
        UUID runId,
        String owner,
        long fence,
        int attempt,
        Instant leaseUntil
    ) {}

    public enum StepFaultPoint {
        AFTER_T1_BEFORE_SOLVE,
        AFTER_SOLVE_BEFORE_T2,
        INSIDE_T2_AFTER_AUTH_LOCK,
        AFTER_T2_BEFORE_RETURN
    }

    @FunctionalInterface
    public interface StepFaultHook {
        StepFaultHook NOOP = pt -> {};
        void onStage(StepFaultPoint point);
    }

    public record StepOutcome(
        boolean committed,
        String code,
        Phase resultingPhase,
        long resultingSeq,
        long fence,
        boolean reusedLedger
    ) {}

    public record StartHttpRunResult(
        SafeRunSnapshot snapshot,
        boolean replayed
    ) {}

    public record StreamPageSnapshot(
        SafeRunSnapshot snapshot,
        List<SafeEvent> events
    ) {}

    private record MinimizedInput(
        String utteranceDigest,
        int codePointLength,
        List<PatchOp> sanitizedOps,
        List<String> clarifications,
        List<String> unsupported,
        String templateCode,
        int framesUsed
    ) {}

    private record VerifiedCheckpointV2(
        long seq,
        String stateDigest,
        Phase phase,
        Phase resumeFrom,
        ConstraintSet constraintSet,
        Map<String, Object> boundObjects,
        String factsDigest,
        String lastAttemptSig,
        RunBudget budget,
        int turnNumber,
        int logicalStep,
        List<PatchOp> pendingOps,
        List<String> pendingClarifications,
        List<String> pendingUnsupported,
        Map<String, Object> pendingDecision,
        List<String> rejectedDecisionDigests,
        List<Map<String, Object>> witnesses,
        String lastToolRef,
        String primaryOperationKey,
        String primaryResultDigest,
        Instant queryWindowStart,
        Instant queryWindowEnd,
        String selectedBranchId
    ) {}

    // =========================================================================
    // 1. Authorized External Commands (START, TURN, DECIDE, PAUSE, RESUME, CANCEL, GET)
    // =========================================================================

    public RunView startRun(
        Actor actor, UUID tenantId, UUID sessionId, UUID orderId, String commandId, String initialUtterance
    ) {
        return startRun(actor, tenantId, sessionId, orderId, commandId, initialUtterance, defaultPyExe, defaultAgentDir);
    }

    public RunView startRun(
        Actor actor, UUID tenantId, UUID sessionId, UUID orderId, String commandId, String initialUtterance,
        Path pyExe, Path agentDir
    ) {
        return startRunInternal(actor, tenantId, sessionId, orderId, commandId, initialUtterance, pyExe, agentDir, false).view();
    }

    private record StartRunInternalResult(RunView view, boolean replayed) {}

    private StartRunInternalResult startRunInternal(
        Actor actor, UUID tenantId, UUID sessionId, UUID orderId, String commandId, String initialUtterance,
        Path pyExe, Path agentDir, boolean strictOriginOnReplay
    ) {
        requireCommandId(commandId);
        validateUtteranceLimits(initialUtterance);
        String uttDigest = sha256("UTT_V2", Objects.toString(initialUtterance, ""));
        String reqDigest = sha256("START_V2", sessionId.toString(), orderId.toString(), uttDigest);

        // §9.4: Check identity, session ownership, and START idempotency receipt BEFORE invoking Python or
        // requiring the order to still be searchable — replay NEVER re-invokes Python!
        StartRunInternalResult fastReplay = txTemplate.execute(status -> {
            PatientSessionAuth auth = verifyActivePatientSelfAndSessionRefInTx(actor, tenantId);
            UUID patientId = auth.patientId();
            var sRows = jdbc.queryForList("""
                SELECT principal_id, patient_id FROM agent_session WHERE tenant_id = ? AND id = ?
                """, tenantId, sessionId);
            if (!sRows.isEmpty()
                && (!actor.id().equals(sRows.getFirst().get("principal_id"))
                    || !patientId.equals(sRows.getFirst().get("patient_id")))) {
                throw new RuntimeExceptionEx(404, "SESSION_NOT_FOUND", "Session not found for authenticated patient");
            }
            var existing = jdbc.queryForList("""
                SELECT r.run_id, r.request_digest, ar.principal_id, ar.patient_id, ar.run_kind, ar.origin_auth_session_ref
                FROM agent_session_start_receipt r
                JOIN agent_run ar ON ar.tenant_id = r.tenant_id AND ar.id = r.run_id
                WHERE r.tenant_id = ? AND r.session_id = ? AND r.command_id = ?
                """, tenantId, sessionId, commandId);
            if (existing.isEmpty()) return null;
            var er = existing.getFirst();
            if (!actor.id().equals(er.get("principal_id"))
                || !patientId.equals(er.get("patient_id"))
                || !"READ_ONLY".equals(er.get("run_kind"))) {
                throw new RuntimeExceptionEx(404, "RUN_NOT_FOUND", "Run not found for authenticated patient");
            }
            if (strictOriginOnReplay) {
                UUID existingOrigin = (UUID) er.get("origin_auth_session_ref");
                if (existingOrigin == null || !auth.sessionRef().equals(existingOrigin)) {
                    throw new RuntimeExceptionEx(403, "ORIGIN_SESSION_MISMATCH",
                        "Run was created by a different login session");
                }
            }
            String oldDigest = (String) er.get("request_digest");
            if (!reqDigest.equals(oldDigest)) {
                throw new RuntimeExceptionEx(409, "COMMAND_PAYLOAD_CONFLICT", "Same START commandId with different payload");
            }
            return new StartRunInternalResult(loadRunViewInTx(tenantId, (UUID) er.get("run_id")), true);
        });
        if (fastReplay != null) {
            com.medslot.infrastructure.observation.Observation.correlation(tenantId,fastReplay.view().runId());
            return fastReplay;
        }

        // Extract & minimize proposal OUTSIDE DB transaction (§10.1) — only on first (non-replayed) START!
        SessionAliasContext aliasCtx = loadContextForOrderOrThrow(actor, tenantId, orderId);
        identity.admission().check(tenantId,actor.id(),com.medslot.infrastructure.overload.HighCostAdmission.Operation.AGENT_START,2);
        String orderAlias = findAliasByOrderId(aliasCtx, orderId);
        OrderPublicView ov = aliasCtx.orders().stream()
            .filter(o -> o.orderAlias().equals(orderAlias)).findFirst()
            .orElseThrow(() -> new RuntimeExceptionEx(404, "ORDER_NOT_FOUND", "Order not eligible"));
        Set<String> itemRefs = new TreeSet<>();
        for (ItemPublicView iv : ov.items()) itemRefs.add(iv.itemAlias());
        String setId = "set-" + UUID.randomUUID().toString().substring(0, 12);
        ConstraintSet initialIr = ConstraintSet.initial(setId, orderAlias, ov.orderRevision(),
            itemRefs, ov.policyDigest(), ZoneId.of(ov.zoneId()), ov.anchorAsOf());
        Map<String, Object> boundObjects = buildBoundObjects(aliasCtx, orderAlias, ov);

        MinimizedInput minIn = extractMinimizedOutsideTx(actor, tenantId, orderAlias, initialIr, "turn-1",
            initialUtterance, pyExe, agentDir);

        return txTemplate.execute(status -> {
            PatientSessionAuth auth = verifyActivePatientSelfAndSessionRefInTx(actor, tenantId);
            UUID patientId = auth.patientId();
            UUID originSessionRef = auth.sessionRef();

            // Concurrency-safe session creation + FOR UPDATE lock serializes 100-way same-key POST /agent-runs cleanly!
            jdbc.update("""
                INSERT INTO agent_session(tenant_id, id, principal_id, patient_id)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (tenant_id, id) DO NOTHING
                """, tenantId, sessionId, actor.id(), patientId);

            // D-M08-05 §1: Check session ownership BEFORE receipt lookup so cross-patient probe NEVER leaks 409!
            var sRows = jdbc.queryForList("""
                SELECT principal_id, patient_id FROM agent_session
                WHERE tenant_id = ? AND id = ?
                FOR UPDATE
                """, tenantId, sessionId);
            if (sRows.isEmpty()
                || !actor.id().equals(sRows.getFirst().get("principal_id"))
                || !patientId.equals(sRows.getFirst().get("patient_id"))) {
                throw new RuntimeExceptionEx(404, "SESSION_NOT_FOUND", "Session not found for authenticated patient");
            }

            // Idempotency check on (tenant_id, session_id, command_id)
            var existing = jdbc.queryForList("""
                SELECT r.run_id, r.request_digest, ar.principal_id, ar.patient_id, ar.run_kind, ar.origin_auth_session_ref
                FROM agent_session_start_receipt r
                JOIN agent_run ar ON ar.tenant_id = r.tenant_id AND ar.id = r.run_id
                WHERE r.tenant_id = ? AND r.session_id = ? AND r.command_id = ?
                """, tenantId, sessionId, commandId);
            if (!existing.isEmpty()) {
                var er = existing.getFirst();
                if (!actor.id().equals(er.get("principal_id"))
                    || !patientId.equals(er.get("patient_id"))
                    || !"READ_ONLY".equals(er.get("run_kind"))) {
                    throw new RuntimeExceptionEx(404, "RUN_NOT_FOUND", "Run not found for authenticated patient");
                }
                if (strictOriginOnReplay) {
                    UUID existingOrigin = (UUID) er.get("origin_auth_session_ref");
                    if (existingOrigin == null || !originSessionRef.equals(existingOrigin)) {
                        throw new RuntimeExceptionEx(403, "ORIGIN_SESSION_MISMATCH",
                            "Run was created by a different login session");
                    }
                }
                String oldDigest = (String) er.get("request_digest");
                if (!reqDigest.equals(oldDigest)) {
                    throw new RuntimeExceptionEx(409, "COMMAND_PAYLOAD_CONFLICT", "Same START commandId with different payload");
                }
                UUID existingRunId = (UUID) er.get("run_id");
                return new StartRunInternalResult(loadRunViewInTx(tenantId, existingRunId), true);
            }

            long orderRev = verifyOrderBelongsToPatientInTx(tenantId, orderId, patientId);
            UUID runId = UUID.randomUUID();
            com.medslot.infrastructure.observation.Observation.correlation(tenantId,runId);
            RunBudget budget = RunBudget.defaults().withFramesAdded(minIn.framesUsed());
            Instant now = dbNow();
            OffsetDateTime nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

            Map<String, Object> evtPayload = new TreeMap<>();
            evtPayload.put("utteranceDigest", minIn.utteranceDigest());
            evtPayload.put("codePointLength", minIn.codePointLength());
            evtPayload.put("templateCode", minIn.templateCode());
            evtPayload.put("proposedOpCount", minIn.sanitizedOps().size());
            evtPayload.put("clarifications", minIn.clarifications());
            evtPayload.put("unsupported", minIn.unsupported());
            String evtJson = toCanonicalJson(evtPayload);
            String evtDigest = computeEventDigest("START", commandId, reqDigest, evtJson);

            Map<String, Object> ckptState = buildCheckpointStateV2(
                Phase.RUNNING, null, initialIr, boundObjects, "", "", budget,
                1, 1, minIn.sanitizedOps(), minIn.clarifications(), minIn.unsupported(),
                null, List.of(), List.of(), null);
            String stateJson = toCanonicalJson(ckptState);
            checkCheckpointSize(stateJson);

            TrustedContextKey key = new TrustedContextKey(tenantId, actor.id(), patientId, sessionId, runId);
            String stateDigest = AgentRunStateMachine.computeCheckpointDigestV2(
                key, 1L, AgentRunStateMachine.GENESIS_DIGEST, evtDigest, stateJson);

            jdbc.update("""
                INSERT INTO agent_run(
                    tenant_id, id, session_id, principal_id, patient_id, order_id, order_revision,
                    phase, run_version, head_seq, checkpoint_seq, budget, origin_auth_session_ref, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, 'RUNNING', 1, 1, 1, ?::jsonb, ?, ?)
                """, tenantId, runId, sessionId, actor.id(), patientId, orderId, orderRev,
                toCanonicalJson(budget), originSessionRef, nowOdt);

            jdbc.update("""
                INSERT INTO agent_session_start_receipt(tenant_id, session_id, command_id, request_digest, run_id)
                VALUES (?, ?, ?, ?, ?)
                """, tenantId, sessionId, commandId, reqDigest, runId);

            jdbc.update("""
                INSERT INTO agent_run_event(tenant_id, run_id, seq, kind, command_id, request_digest, redacted_payload, outcome_ref)
                VALUES (?, ?, 1, 'START', ?, ?, ?::jsonb, 'RUNNING')
                """, tenantId, runId, commandId, reqDigest, evtJson);

            jdbc.update("""
                INSERT INTO agent_checkpoint(tenant_id, run_id, seq, schema_version, previous_digest, state_digest, state)
                VALUES (?, ?, 1, ?, ?, ?, ?::jsonb)
                """, tenantId, runId, AgentRunStateMachine.CHECKPOINT_SCHEMA_VERSION_V2,
                AgentRunStateMachine.GENESIS_DIGEST, stateDigest, stateJson);

            jdbc.update("""
                INSERT INTO agent_run_job(tenant_id, run_id, state, priority, due_at, fence, attempt, updated_at)
                VALUES (?, ?, 'READY', 0, ?, 1, 0, ?)
                """, tenantId, runId, nowOdt, nowOdt);

            outbox.append(
                tenantId.toString(),
                agentRunReadyEventId(tenantId, runId, 1L),
                agentRunReadyEnvelope(tenantId, runId, 1L, now));

            return new StartRunInternalResult(loadRunViewInTx(tenantId, runId), false);
        });
    }

    public RunView submitTurn(
        Actor actor, UUID tenantId, UUID runId, String commandId, long expectedRunVersion, String utterance
    ) {
        return submitTurn(actor, tenantId, runId, commandId, expectedRunVersion, utterance, defaultPyExe, defaultAgentDir);
    }

    public RunView submitTurn(
        Actor actor, UUID tenantId, UUID runId, String commandId, long expectedRunVersion, String utterance,
        Path pyExe, Path agentDir
    ) {
        requireCommandId(commandId);
        validateUtteranceLimits(utterance);
        String uttDigest = sha256("UTT_V2", Objects.toString(utterance, ""));
        String reqDigest = sha256("TURN_V2", Long.toString(expectedRunVersion), uttDigest);

        // §9.4: Check command idempotency BEFORE invoking Python; also reject active pending_decision or expired wait!
        record PreTurnOrReplay(RunView replayedView, PreTurnSnapshot pre) {}
        PreTurnOrReplay preOrReplay = txTemplate.execute(status -> {
            UUID patientId = verifyActivePatientSelfInTx(actor, tenantId);
            var rRows = jdbc.queryForList("SELECT * FROM agent_run WHERE tenant_id = ? AND id = ? AND run_kind = 'READ_ONLY'", tenantId, runId);
            if (rRows.isEmpty() || !actor.id().equals(rRows.getFirst().get("principal_id"))
                || !patientId.equals(rRows.getFirst().get("patient_id"))) {
                throw new RuntimeExceptionEx(404, "RUN_NOT_FOUND", "Run not found for authenticated patient");
            }
            var dup = findCommandEventInTx(tenantId, runId, commandId);
            if (dup != null) {
                if (!reqDigest.equals(dup.get("request_digest"))) {
                    throw new RuntimeExceptionEx(409, "COMMAND_PAYLOAD_CONFLICT", "Same TURN commandId with different payload");
                }
                return new PreTurnOrReplay(loadRunViewInTx(tenantId, runId), null);
            }
            var r = rRows.getFirst();
            Phase curPhase = Phase.valueOf((String) r.get("phase"));
            if (curPhase != Phase.WAITING_USER) {
                throw new RuntimeExceptionEx(409, "INVALID_PHASE_FOR_TURN", "TURN requires WAITING_USER, got " + curPhase);
            }
            if (r.get("pending_decision") != null) {
                throw new RuntimeExceptionEx(409, "PENDING_DECISION_ACTIVE",
                    "Pending structured decision must be accepted or rejected via /decisions");
            }
            Instant waitExp = ts(r.get("waiting_expires_at"));
            if (waitExp != null && !dbNow().isBefore(waitExp)) {
                throw new RuntimeExceptionEx(409, "WAITING_DECISION_EXPIRED", "Waiting window has expired");
            }
            long headSeq = ((Number) r.get("head_seq")).longValue();
            VerifiedCheckpointV2 ckpt = loadAndVerifyCheckpointChainInTx(tenantId, runId, headSeq, r);
            return new PreTurnOrReplay(null, new PreTurnSnapshot((UUID) r.get("order_id"), ckpt.constraintSet(), ckpt.turnNumber() + 1));
        });
        if (preOrReplay.replayedView() != null) {
            return preOrReplay.replayedView();
        }
        PreTurnSnapshot pre = preOrReplay.pre();
        identity.admission().check(tenantId,actor.id(),com.medslot.infrastructure.overload.HighCostAdmission.Operation.AGENT_TURN,2);

        SessionAliasContext aliasCtx = loadContextForOrderOrThrow(actor, tenantId, pre.orderId());
        String orderAlias = findAliasByOrderId(aliasCtx, pre.orderId());
        MinimizedInput minIn = extractMinimizedOutsideTx(actor, tenantId, orderAlias, pre.ir(),
            "turn-" + pre.nextTurn(), utterance, pyExe, agentDir);

        return txTemplate.execute(status -> {
            UUID patientId = verifyActivePatientSelfInTx(actor, tenantId);
            var job = lockJobAndRunOwnedInTx(tenantId, runId, actor.id(), patientId);

            // Command idempotency check
            var dup = findCommandEventInTx(tenantId, runId, commandId);
            if (dup != null) {
                if (!reqDigest.equals(dup.get("request_digest"))) {
                    throw new RuntimeExceptionEx(409, "COMMAND_PAYLOAD_CONFLICT", "Same TURN commandId with different payload");
                }
                return loadRunViewInTx(tenantId, runId);
            }

            long curVer = ((Number) job.run().get("run_version")).longValue();
            if (curVer != expectedRunVersion) {
                throw new RuntimeExceptionEx(409, "RUN_VERSION_CONFLICT",
                    "Expected runVersion=" + expectedRunVersion + " actual=" + curVer);
            }
            Phase curPhase = Phase.valueOf((String) job.run().get("phase"));
            if (curPhase != Phase.WAITING_USER) {
                throw new RuntimeExceptionEx(409, "INVALID_PHASE_FOR_TURN", "TURN requires WAITING_USER, got " + curPhase);
            }
            if (job.run().get("pending_decision") != null) {
                throw new RuntimeExceptionEx(409, "PENDING_DECISION_ACTIVE",
                    "Pending structured decision must be accepted or rejected via /decisions");
            }
            Instant waitExpLock = ts(job.run().get("waiting_expires_at"));
            if (waitExpLock != null && !dbNow().isBefore(waitExpLock)) {
                throw new RuntimeExceptionEx(409, "WAITING_DECISION_EXPIRED", "Waiting window has expired");
            }
            long curSeq = ((Number) job.run().get("head_seq")).longValue();
            VerifiedCheckpointV2 prevCkpt = loadAndVerifyCheckpointChainInTx(tenantId, runId, curSeq, job.run());

            RunBudget curBudget = parseBudget(job.run().get("budget"));
            RunBudget nextBudget = curBudget.withTurnIncrement().withFramesAdded(minIn.framesUsed());
            if (nextBudget.turnsUsed() > nextBudget.maxTurns()) {
                throw new RuntimeExceptionEx(409, "BUDGET_EXCEEDED", "Max turns exceeded");
            }

            long nextSeq = curSeq + 1;
            long nextVer = curVer + 1;
            long nextFence = ((Number) job.job().get("fence")).longValue() + 1;
            Instant now = dbNow();
            OffsetDateTime nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

            Map<String, Object> evtPayload = new TreeMap<>();
            evtPayload.put("turnNumber", prevCkpt.turnNumber() + 1);
            evtPayload.put("utteranceDigest", minIn.utteranceDigest());
            evtPayload.put("codePointLength", minIn.codePointLength());
            evtPayload.put("templateCode", minIn.templateCode());
            evtPayload.put("proposedOpCount", minIn.sanitizedOps().size());
            evtPayload.put("clarifications", minIn.clarifications());
            evtPayload.put("unsupported", minIn.unsupported());
            String evtJson = toCanonicalJson(evtPayload);
            String evtDigest = computeEventDigest("TURN", commandId, reqDigest, evtJson);

            Map<String, Object> ckptState = buildCheckpointStateV2(
                Phase.RUNNING, null, prevCkpt.constraintSet(), prevCkpt.boundObjects(),
                prevCkpt.factsDigest(), prevCkpt.lastAttemptSig(), nextBudget,
                prevCkpt.turnNumber() + 1, 1, minIn.sanitizedOps(), minIn.clarifications(), minIn.unsupported(),
                null, prevCkpt.rejectedDecisionDigests(), prevCkpt.witnesses(), prevCkpt.lastToolRef());
            String stateJson = toCanonicalJson(ckptState);
            checkCheckpointSize(stateJson);

            TrustedContextKey key = contextKeyFromRun(tenantId, job.run());
            String nextDigest = AgentRunStateMachine.computeCheckpointDigestV2(
                key, nextSeq, prevCkpt.stateDigest(), evtDigest, stateJson);

            jdbc.update("""
                UPDATE agent_run
                SET phase = 'RUNNING', run_version = ?, head_seq = ?, checkpoint_seq = ?,
                    budget = ?::jsonb, pending_decision = NULL, waiting_expires_at = NULL, updated_at = ?
                WHERE tenant_id = ? AND id = ? AND run_version = ?
                """, nextVer, nextSeq, nextSeq, toCanonicalJson(nextBudget), nowOdt, tenantId, runId, curVer);

            jdbc.update("""
                INSERT INTO agent_run_event(tenant_id, run_id, seq, kind, command_id, request_digest, redacted_payload, outcome_ref)
                VALUES (?, ?, ?, 'TURN', ?, ?, ?::jsonb, 'RUNNING')
                """, tenantId, runId, nextSeq, commandId, reqDigest, evtJson);

            jdbc.update("""
                INSERT INTO agent_checkpoint(tenant_id, run_id, seq, schema_version, previous_digest, state_digest, state)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)
                """, tenantId, runId, nextSeq, AgentRunStateMachine.CHECKPOINT_SCHEMA_VERSION_V2,
                prevCkpt.stateDigest(), nextDigest, stateJson);

            jdbc.update("""
                UPDATE agent_run_job
                SET state = 'READY', due_at = ?, owner = NULL, fence = ?, lease_until = NULL, attempt = 0, updated_at = ?
                WHERE tenant_id = ? AND run_id = ?
                """, nowOdt, nextFence, nowOdt, tenantId, runId);

            outbox.append(
                tenantId.toString(),
                agentRunReadyEventId(tenantId, runId, nextSeq),
                agentRunReadyEnvelope(tenantId, runId, nextSeq, now));

            return loadRunViewInTx(tenantId, runId);
        });
    }

    /**
     * D-M08-02 r2 §10.4: Explicit host confirmation/rejection bound to DECIDE_V2 digest P.
     * - Reject: preserves original ConstraintSet untouched, records rejected digest, clears pending_decision.
     * - Accept: applies exact pending patchOps ONCE via ConstraintPatchEngine with host ConfirmedAction,
     *   commits updated ConstraintSet + CKPT_V2 + READY + Outbox.
     */
    @SuppressWarnings("unchecked")
    public RunView submitDecision(
        Actor actor, UUID tenantId, UUID runId, String commandId, long expectedRunVersion,
        String pendingActionId, String decisionDigest, boolean accept
    ) {
        requireCommandId(commandId);
        String reqDigest = sha256("DECIDE_V2", Long.toString(expectedRunVersion),
            Objects.toString(pendingActionId, ""), Objects.toString(decisionDigest, ""), Boolean.toString(accept));

        return txTemplate.execute(status -> {
            UUID patientId = verifyActivePatientSelfInTx(actor, tenantId);
            var job = lockJobAndRunOwnedInTx(tenantId, runId, actor.id(), patientId);

            var dup = findCommandEventInTx(tenantId, runId, commandId);
            if (dup != null) {
                if (!reqDigest.equals(dup.get("request_digest"))) {
                    throw new RuntimeExceptionEx(409, "COMMAND_PAYLOAD_CONFLICT", "Same DECIDE commandId with different payload");
                }
                return loadRunViewInTx(tenantId, runId);
            }

            long curVer = ((Number) job.run().get("run_version")).longValue();
            if (curVer != expectedRunVersion) {
                throw new RuntimeExceptionEx(409, "RUN_VERSION_CONFLICT", "Version mismatch");
            }
            Phase curPhase = Phase.valueOf((String) job.run().get("phase"));
            if (curPhase != Phase.WAITING_USER) {
                throw new RuntimeExceptionEx(409, "INVALID_PHASE_FOR_DECIDE", "DECIDE requires WAITING_USER, got " + curPhase);
            }
            Instant now = dbNow();
            Instant waitExp = ts(job.run().get("waiting_expires_at"));
            if (waitExp != null && !now.isBefore(waitExp)) {
                throw new RuntimeExceptionEx(409, "WAITING_DECISION_EXPIRED", "Pending decision has expired");
            }

            long curSeq = ((Number) job.run().get("head_seq")).longValue();
            VerifiedCheckpointV2 prevCkpt = loadAndVerifyCheckpointChainInTx(tenantId, runId, curSeq, job.run());

            Map<String, Object> pend = prevCkpt.pendingDecision();
            if (pend == null || pend.isEmpty()) {
                throw new RuntimeExceptionEx(409, "NO_PENDING_DECISION", "No pending decision awaiting confirmation");
            }
            String storedActId = Objects.toString(pend.get("pendingActionId"), "");
            String storedDigest = Objects.toString(pend.get("decisionDigest"), Objects.toString(pend.get("patchDigest"), ""));
            if (!storedActId.equals(pendingActionId) || !storedDigest.equals(decisionDigest)) {
                throw new RuntimeExceptionEx(409, "DECISION_DIGEST_MISMATCH", "Decision actionId/digest mismatch");
            }

            // Recompute & verify DECIDE_V2 digest P inside lock (§10.4)
            TrustedContextKey key = contextKeyFromRun(tenantId, job.run());
            String branchId = Objects.toString(pend.get("branchId"), "primary");
            List<PatchOp> patchOps = ConstraintIrCodec.decodePatchOps((List<Object>) pend.get("patchOps"));
            if (patchOps.isEmpty()) {
                throw new RuntimeExceptionEx(409, "DECISION_MISSING_OPS", "Pending decision has no executable ops");
            }
            String canonicalOpsJson = toCanonicalJson(ConstraintIrCodec.encodePatchOps(patchOps));
            Instant pendExp = pend.get("expiresAt") == null ? waitExp : Instant.parse(pend.get("expiresAt").toString());
            String recomputedP = AgentRunStateMachine.computeDecisionDigestV2(
                storedActId, key, prevCkpt.constraintSet().setId(),
                ((Number) pend.get("baseVersion")).longValue(),
                Objects.toString(pend.get("baseDigest"), ""),
                branchId, canonicalOpsJson,
                Objects.toString(pend.get("policyDigest"), ""),
                Objects.toString(pend.get("contextDigest"), ""),
                pendExp, Objects.toString(pend.get("displayDigest"), ""));
            if (!recomputedP.equals(storedDigest)) {
                throw new RuntimeExceptionEx(409, "DECISION_INTEGRITY_VIOLATION", "Pending decision digest P mismatch");
            }

            RunBudget curBudget = parseBudget(job.run().get("budget"));
            long nextSeq = curSeq + 1;
            long nextVer = curVer + 1;
            long nextFence = ((Number) job.job().get("fence")).longValue() + 1;
            OffsetDateTime nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

            ConstraintSet nextSet = prevCkpt.constraintSet();
            List<String> nextRejected = new ArrayList<>(prevCkpt.rejectedDecisionDigests());
            Phase nextPhase;
            String nextJobState;
            OffsetDateTime nextWaitExp;

            if (accept) {
                // Apply exact patchOps ONCE on a copy via ConstraintPatchEngine with host-minted ConfirmedAction!
                String actorKey = tenantId + ":" + actor.id();
                SourceRef decideRef = new SourceRef("decide-" + nextSeq, 0, 0, null);
                PatchRequest draftReq = new PatchRequest("dec-" + storedActId, nextSet.version(),
                    nextSet.canonicalDigest(), patchOps, decideRef, null);
                ConfirmedAction hostConf = new ConfirmedAction(actorKey, nextSet.setId(),
                    nextSet.version(), nextSet.canonicalDigest(), draftReq.patchDigest(), branchId);
                PatchRequest confirmedReq = new PatchRequest("dec-" + storedActId, nextSet.version(),
                    nextSet.canonicalDigest(), patchOps, decideRef, hostConf);
                PatchResult pr = ConstraintPatchEngine.apply(actorKey, "run-" + runId, nextSet,
                    confirmedReq, new IdempotencyLedger());
                if (pr.status() != PatchStatus.APPLIED) {
                    throw new RuntimeExceptionEx(409, "DECISION_PATCH_FAILED:" + pr.status(),
                        "Exact decision patch failed to apply: " + pr.code());
                }
                nextSet = pr.resultingSet();
                nextPhase = Phase.RUNNING;
                nextJobState = "READY";
                nextWaitExp = null;
            } else {
                // REJECT: preserve original ConstraintSet untouched, record rejection digest, remain WAITING_USER with valid TTL
                nextRejected.add(storedDigest);
                nextPhase = Phase.WAITING_USER;
                nextJobState = "PARKED";
                nextWaitExp = OffsetDateTime.ofInstant(now.plus(DEFAULT_WAITING_TTL), ZoneOffset.UTC);
            }

            Map<String, Object> evtPayload = new TreeMap<>();
            evtPayload.put("pendingActionId", pendingActionId);
            evtPayload.put("decisionDigest", storedDigest);
            evtPayload.put("accept", accept);
            evtPayload.put("resultingIrVersion", nextSet.version());
            evtPayload.put("resultingIrDigest", nextSet.canonicalDigest());
            String evtJson = toCanonicalJson(evtPayload);
            String evtDigest = computeEventDigest("DECIDE", commandId, reqDigest, evtJson);

            int nextTurn = accept ? prevCkpt.turnNumber() + 1 : prevCkpt.turnNumber();
            Map<String, Object> ckptState = buildCheckpointStateV2(
                nextPhase, null, nextSet, prevCkpt.boundObjects(),
                prevCkpt.factsDigest(), prevCkpt.lastAttemptSig(), curBudget,
                nextTurn, 1, List.of(), List.of(), List.of(),
                null, nextRejected, accept ? List.of() : prevCkpt.witnesses(), prevCkpt.lastToolRef());
            String stateJson = toCanonicalJson(ckptState);
            checkCheckpointSize(stateJson);

            String nextDigest = AgentRunStateMachine.computeCheckpointDigestV2(
                key, nextSeq, prevCkpt.stateDigest(), evtDigest, stateJson);

            jdbc.update("""
                UPDATE agent_run
                SET phase = ?, run_version = ?, head_seq = ?, checkpoint_seq = ?,
                    pending_decision = NULL, waiting_expires_at = ?,
                    outcome_code = ?, updated_at = ?
                WHERE tenant_id = ? AND id = ? AND run_version = ?
                """, nextPhase.name(), nextVer, nextSeq, nextSeq, nextWaitExp,
                accept ? "DECISION_ACCEPTED" : "DECISION_REJECTED", nowOdt, tenantId, runId, curVer);

            jdbc.update("""
                INSERT INTO agent_run_event(tenant_id, run_id, seq, kind, command_id, request_digest, redacted_payload, outcome_ref)
                VALUES (?, ?, ?, 'DECIDE', ?, ?, ?::jsonb, ?)
                """, tenantId, runId, nextSeq, commandId, reqDigest, evtJson, nextPhase.name());

            jdbc.update("""
                INSERT INTO agent_checkpoint(tenant_id, run_id, seq, schema_version, previous_digest, state_digest, state)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)
                """, tenantId, runId, nextSeq, AgentRunStateMachine.CHECKPOINT_SCHEMA_VERSION_V2,
                prevCkpt.stateDigest(), nextDigest, stateJson);

            jdbc.update("""
                UPDATE agent_run_job
                SET state = ?, due_at = ?, owner = NULL, fence = ?, lease_until = NULL, attempt = 0, updated_at = ?
                WHERE tenant_id = ? AND run_id = ?
                """, nextJobState, nowOdt, nextFence, nowOdt, tenantId, runId);

            if (accept) {
                outbox.append(
                    tenantId.toString(),
                    agentRunReadyEventId(tenantId, runId, nextSeq),
                    agentRunReadyEnvelope(tenantId, runId, nextSeq, now));
            }
            return loadRunViewInTx(tenantId, runId);
        });
    }

    public RunView pauseRun(Actor actor, UUID tenantId, UUID runId, String commandId, long expectedRunVersion) {
        requireCommandId(commandId);
        String reqDigest = sha256("PAUSE_V2", Long.toString(expectedRunVersion));
        return txTemplate.execute(status -> {
            UUID patientId = verifyActivePatientSelfInTx(actor, tenantId);
            var job = lockJobAndRunOwnedInTx(tenantId, runId, actor.id(), patientId);
            var dup = findCommandEventInTx(tenantId, runId, commandId);
            if (dup != null) {
                if (!reqDigest.equals(dup.get("request_digest"))) {
                    throw new RuntimeExceptionEx(409, "COMMAND_PAYLOAD_CONFLICT", "PAUSE payload conflict");
                }
                return loadRunViewInTx(tenantId, runId);
            }
            long curVer = ((Number) job.run().get("run_version")).longValue();
            if (curVer != expectedRunVersion) {
                throw new RuntimeExceptionEx(409, "RUN_VERSION_CONFLICT", "Version mismatch");
            }
            Phase curPhase = Phase.valueOf((String) job.run().get("phase"));
            if (curPhase.isTerminal() || curPhase == Phase.SUSPENDED) {
                throw new RuntimeExceptionEx(409, "CANNOT_PAUSE_PHASE", "Cannot pause from " + curPhase);
            }
            long curSeq = ((Number) job.run().get("head_seq")).longValue();
            long nextSeq = curSeq + 1;
            long nextVer = curVer + 1;
            long nextFence = ((Number) job.job().get("fence")).longValue() + 1;
            VerifiedCheckpointV2 prevCkpt = loadAndVerifyCheckpointChainInTx(tenantId, runId, curSeq, job.run());
            RunBudget curBudget = parseBudget(job.run().get("budget"));
            Instant now = dbNow();
            OffsetDateTime nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

            Map<String, Object> evtPayload = Map.of("resumeFrom", curPhase.name());
            String evtJson = toCanonicalJson(evtPayload);
            String evtDigest = computeEventDigest("PAUSE", commandId, reqDigest, evtJson);

            Map<String, Object> ckptState = buildCheckpointStateV2(
                Phase.SUSPENDED, curPhase, prevCkpt.constraintSet(), prevCkpt.boundObjects(),
                prevCkpt.factsDigest(), prevCkpt.lastAttemptSig(), curBudget,
                prevCkpt.turnNumber(), prevCkpt.logicalStep(), prevCkpt.pendingOps(),
                prevCkpt.pendingClarifications(), prevCkpt.pendingUnsupported(),
                prevCkpt.pendingDecision(), prevCkpt.rejectedDecisionDigests(),
                prevCkpt.witnesses(), prevCkpt.lastToolRef());
            String stateJson = toCanonicalJson(ckptState);

            TrustedContextKey key = contextKeyFromRun(tenantId, job.run());
            String nextDigest = AgentRunStateMachine.computeCheckpointDigestV2(
                key, nextSeq, prevCkpt.stateDigest(), evtDigest, stateJson);

            jdbc.update("""
                UPDATE agent_run
                SET phase = 'SUSPENDED', resume_from_phase = ?, run_version = ?, head_seq = ?, checkpoint_seq = ?, updated_at = ?
                WHERE tenant_id = ? AND id = ? AND run_version = ?
                """, curPhase.name(), nextVer, nextSeq, nextSeq, nowOdt, tenantId, runId, curVer);

            jdbc.update("""
                INSERT INTO agent_run_event(tenant_id, run_id, seq, kind, command_id, request_digest, redacted_payload, outcome_ref)
                VALUES (?, ?, ?, 'PAUSE', ?, ?, ?::jsonb, 'SUSPENDED')
                """, tenantId, runId, nextSeq, commandId, reqDigest, evtJson);

            jdbc.update("""
                INSERT INTO agent_checkpoint(tenant_id, run_id, seq, schema_version, previous_digest, state_digest, state)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)
                """, tenantId, runId, nextSeq, AgentRunStateMachine.CHECKPOINT_SCHEMA_VERSION_V2,
                prevCkpt.stateDigest(), nextDigest, stateJson);

            jdbc.update("""
                UPDATE agent_tool_execution SET status = 'STALE', updated_at = ?
                WHERE tenant_id = ? AND run_id = ? AND status = 'INTENT'
                """, nowOdt, tenantId, runId);

            // Preserve attempt count across pause/resume (§11: pause MUST NOT reset retry count or budget!)
            jdbc.update("""
                UPDATE agent_run_job
                SET state = 'PARKED', owner = NULL, fence = ?, lease_until = NULL, updated_at = ?
                WHERE tenant_id = ? AND run_id = ?
                """, nextFence, nowOdt, tenantId, runId);

            return loadRunViewInTx(tenantId, runId);
        });
    }

    public RunView resumeRun(Actor actor, UUID tenantId, UUID runId, String commandId, long expectedRunVersion) {
        requireCommandId(commandId);
        String reqDigest = sha256("RESUME_V2", Long.toString(expectedRunVersion));
        return txTemplate.execute(status -> {
            UUID patientId = verifyActivePatientSelfInTx(actor, tenantId);
            var job = lockJobAndRunOwnedInTx(tenantId, runId, actor.id(), patientId);
            var dup = findCommandEventInTx(tenantId, runId, commandId);
            if (dup != null) {
                if (!reqDigest.equals(dup.get("request_digest"))) {
                    throw new RuntimeExceptionEx(409, "COMMAND_PAYLOAD_CONFLICT", "RESUME payload conflict");
                }
                return loadRunViewInTx(tenantId, runId);
            }
            long curVer = ((Number) job.run().get("run_version")).longValue();
            if (curVer != expectedRunVersion) {
                throw new RuntimeExceptionEx(409, "RUN_VERSION_CONFLICT", "Version mismatch");
            }
            Phase curPhase = Phase.valueOf((String) job.run().get("phase"));
            if (curPhase != Phase.SUSPENDED) {
                throw new RuntimeExceptionEx(409, "CANNOT_RESUME_PHASE", "RESUME requires SUSPENDED, got " + curPhase);
            }
            String rfStr = (String) job.run().get("resume_from_phase");
            Phase targetPhase = rfStr == null ? Phase.RUNNING : Phase.valueOf(rfStr);
            if (targetPhase == Phase.WAITING_TOOL) targetPhase = Phase.RUNNING;
            Instant nowCheck = dbNow();
            Instant waitExpResume = ts(job.run().get("waiting_expires_at"));
            if (targetPhase == Phase.WAITING_USER && waitExpResume != null && !nowCheck.isBefore(waitExpResume)) {
                throw new RuntimeExceptionEx(409, "WAITING_DECISION_EXPIRED",
                    "Cannot resume an expired WAITING_USER decision");
            }

            long curSeq = ((Number) job.run().get("head_seq")).longValue();
            long nextSeq = curSeq + 1;
            long nextVer = curVer + 1;
            long nextFence = ((Number) job.job().get("fence")).longValue() + 1;
            VerifiedCheckpointV2 prevCkpt = loadAndVerifyCheckpointChainInTx(tenantId, runId, curSeq, job.run());
            RunBudget curBudget = parseBudget(job.run().get("budget"));
            Instant now = dbNow();
            OffsetDateTime nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

            Map<String, Object> evtPayload = Map.of("resumedTo", targetPhase.name());
            String evtJson = toCanonicalJson(evtPayload);
            String evtDigest = computeEventDigest("RESUME", commandId, reqDigest, evtJson);

            Map<String, Object> ckptState = buildCheckpointStateV2(
                targetPhase, null, prevCkpt.constraintSet(), prevCkpt.boundObjects(),
                prevCkpt.factsDigest(), prevCkpt.lastAttemptSig(), curBudget,
                prevCkpt.turnNumber(), prevCkpt.logicalStep(), prevCkpt.pendingOps(),
                prevCkpt.pendingClarifications(), prevCkpt.pendingUnsupported(),
                prevCkpt.pendingDecision(), prevCkpt.rejectedDecisionDigests(),
                prevCkpt.witnesses(), prevCkpt.lastToolRef());
            String stateJson = toCanonicalJson(ckptState);

            TrustedContextKey key = contextKeyFromRun(tenantId, job.run());
            String nextDigest = AgentRunStateMachine.computeCheckpointDigestV2(
                key, nextSeq, prevCkpt.stateDigest(), evtDigest, stateJson);

            jdbc.update("""
                UPDATE agent_run
                SET phase = ?, resume_from_phase = NULL, run_version = ?, head_seq = ?, checkpoint_seq = ?, updated_at = ?
                WHERE tenant_id = ? AND id = ? AND run_version = ?
                """, targetPhase.name(), nextVer, nextSeq, nextSeq, nowOdt, tenantId, runId, curVer);

            jdbc.update("""
                INSERT INTO agent_run_event(tenant_id, run_id, seq, kind, command_id, request_digest, redacted_payload, outcome_ref)
                VALUES (?, ?, ?, 'RESUME', ?, ?, ?::jsonb, ?)
                """, tenantId, runId, nextSeq, commandId, reqDigest, evtJson, targetPhase.name());

            jdbc.update("""
                INSERT INTO agent_checkpoint(tenant_id, run_id, seq, schema_version, previous_digest, state_digest, state)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)
                """, tenantId, runId, nextSeq, AgentRunStateMachine.CHECKPOINT_SCHEMA_VERSION_V2,
                prevCkpt.stateDigest(), nextDigest, stateJson);

            String nextJobState = targetPhase == Phase.WAITING_USER ? "PARKED" : "READY";
            jdbc.update("""
                UPDATE agent_run_job
                SET state = ?, due_at = ?, owner = NULL, fence = ?, lease_until = NULL, updated_at = ?
                WHERE tenant_id = ? AND run_id = ?
                """, nextJobState, nowOdt, nextFence, nowOdt, tenantId, runId);

            if ("READY".equals(nextJobState)) {
                outbox.append(
                    tenantId.toString(),
                    agentRunReadyEventId(tenantId, runId, nextSeq),
                    agentRunReadyEnvelope(tenantId, runId, nextSeq, now));
            }
            return loadRunViewInTx(tenantId, runId);
        });
    }

    public RunView cancelRun(Actor actor, UUID tenantId, UUID runId, String commandId, long expectedRunVersion) {
        requireCommandId(commandId);
        String reqDigest = sha256("CANCEL_V2", Long.toString(expectedRunVersion));
        return txTemplate.execute(status -> {
            UUID patientId = verifyActivePatientSelfInTx(actor, tenantId);
            var job = lockJobAndRunOwnedInTx(tenantId, runId, actor.id(), patientId);
            var dup = findCommandEventInTx(tenantId, runId, commandId);
            if (dup != null) {
                if (!reqDigest.equals(dup.get("request_digest"))) {
                    throw new RuntimeExceptionEx(409, "COMMAND_PAYLOAD_CONFLICT", "CANCEL payload conflict");
                }
                return loadRunViewInTx(tenantId, runId);
            }
            long curVer = ((Number) job.run().get("run_version")).longValue();
            if (curVer != expectedRunVersion) {
                throw new RuntimeExceptionEx(409, "RUN_VERSION_CONFLICT", "Version mismatch");
            }
            Phase curPhase = Phase.valueOf((String) job.run().get("phase"));
            if (curPhase.isTerminal()) {
                throw new RuntimeExceptionEx(409, "RUN_ALREADY_TERMINAL", "Cannot cancel terminal phase: " + curPhase);
            }
            long curSeq = ((Number) job.run().get("head_seq")).longValue();
            long nextSeq = curSeq + 1;
            long nextVer = curVer + 1;
            long nextFence = ((Number) job.job().get("fence")).longValue() + 1;
            RunBudget curBudget = parseBudget(job.run().get("budget"));
            Instant now = dbNow();
            OffsetDateTime nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

            // Allow cancelling even legacy V1 checkpoints safely (§10.3)
            String prevDigest = jdbc.queryForObject("""
                SELECT state_digest FROM agent_checkpoint WHERE tenant_id = ? AND run_id = ? AND seq = ?
                """, String.class, tenantId, runId, curSeq);
            Map<String, Object> evtPayload = Map.of("cancelledFrom", curPhase.name());
            String evtJson = toCanonicalJson(evtPayload);
            String evtDigest = computeEventDigest("CANCEL", commandId, reqDigest, evtJson);

            Map<String, Object> ckptState = new TreeMap<>();
            ckptState.put("phase", Phase.CANCELLED.name());
            ckptState.put("cancelledFrom", curPhase.name());
            ckptState.put("budget", encodeBudgetMap(curBudget));
            String stateJson = toCanonicalJson(ckptState);

            TrustedContextKey key = contextKeyFromRun(tenantId, job.run());
            String nextDigest = AgentRunStateMachine.computeCheckpointDigestV2(
                key, nextSeq, prevDigest, evtDigest, stateJson);

            jdbc.update("""
                UPDATE agent_run
                SET phase = 'CANCELLED', resume_from_phase = NULL, run_version = ?, head_seq = ?, checkpoint_seq = ?,
                    pending_decision = NULL, waiting_expires_at = NULL, outcome_code = 'USER_CANCELLED', updated_at = ?
                WHERE tenant_id = ? AND id = ? AND run_version = ?
                """, nextVer, nextSeq, nextSeq, nowOdt, tenantId, runId, curVer);

            jdbc.update("""
                INSERT INTO agent_run_event(tenant_id, run_id, seq, kind, command_id, request_digest, redacted_payload, outcome_ref)
                VALUES (?, ?, ?, 'CANCEL', ?, ?, ?::jsonb, 'CANCELLED')
                """, tenantId, runId, nextSeq, commandId, reqDigest, evtJson);

            jdbc.update("""
                INSERT INTO agent_checkpoint(tenant_id, run_id, seq, schema_version, previous_digest, state_digest, state)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)
                """, tenantId, runId, nextSeq, AgentRunStateMachine.CHECKPOINT_SCHEMA_VERSION_V2,
                prevDigest, nextDigest, stateJson);

            jdbc.update("""
                UPDATE agent_tool_execution SET status = 'CANCELLED', updated_at = ?
                WHERE tenant_id = ? AND run_id = ? AND status = 'INTENT'
                """, nowOdt, tenantId, runId);

            jdbc.update("""
                UPDATE agent_run_job
                SET state = 'DONE', owner = NULL, fence = ?, lease_until = NULL, updated_at = ?
                WHERE tenant_id = ? AND run_id = ?
                """, nextFence, nowOdt, tenantId, runId);

            return loadRunViewInTx(tenantId, runId);
        });
    }

    public RunView getRun(Actor actor, UUID tenantId, UUID runId) {
        return txTemplate.execute(status -> {
            UUID patientId = verifyActivePatientSelfInTx(actor, tenantId);
            var rows = jdbc.queryForList("""
                SELECT principal_id, patient_id FROM agent_run
                WHERE tenant_id = ? AND id = ? AND run_kind = 'READ_ONLY'
                """, tenantId, runId);
            if (rows.isEmpty() || !actor.id().equals(rows.getFirst().get("principal_id"))
                || !patientId.equals(rows.getFirst().get("patient_id"))) {
                throw new RuntimeExceptionEx(404, "RUN_NOT_FOUND", "Run not found for authenticated patient");
            }
            return loadRunViewInTx(tenantId, runId);
        });
    }

    /** Returns the full verified CKPT_V2 ConstraintSet for the authenticated patient (read-only inspection). */
    public ConstraintSet getVerifiedConstraintSet(Actor actor, UUID tenantId, UUID runId) {
        return txTemplate.execute(status -> {
            UUID patientId = verifyActivePatientSelfInTx(actor, tenantId);
            var rows = jdbc.queryForList("SELECT * FROM agent_run WHERE tenant_id = ? AND id = ? AND run_kind = 'READ_ONLY'", tenantId, runId);
            if (rows.isEmpty() || !actor.id().equals(rows.getFirst().get("principal_id"))
                || !patientId.equals(rows.getFirst().get("patient_id"))) {
                throw new RuntimeExceptionEx(404, "RUN_NOT_FOUND", "Run not found");
            }
            var r = rows.getFirst();
            long headSeq = ((Number) r.get("head_seq")).longValue();
            return loadAndVerifyCheckpointChainInTx(tenantId, runId, headSeq, r).constraintSet();
        });
    }

    // =========================================================================
    // 2. Worker Claim (SKIP LOCKED), Lease Renewal, Unified-Lock Sweep, Transient Retry
    // =========================================================================

    public List<ClaimedJob> claimBatch(String workerId, int maxBatch, Duration leaseDuration) {
        return claimBatchInternal(workerId, maxBatch, leaseDuration, false, null);
    }

    /**
     * D-M08-05 r2 §9.2: Online worker claim strictly requires {@code run_kind = 'READ_ONLY'}
     * AND {@code origin_auth_session_ref IS NOT NULL} so legacy/isolated null-binding runs are never claimed.
     */
    public List<ClaimedJob> claimBatchOnline(String workerId, int maxBatch, Duration leaseDuration) {
        return claimBatchInternal(workerId, maxBatch, leaseDuration, true, null);
    }

    public List<ClaimedJob> claimBatchOnline(String workerId,int maxBatch,Duration leaseDuration,Map<UUID,Integer> active) {
        return claimBatchInternal(workerId,maxBatch,leaseDuration,true,Map.copyOf(active));
    }
    private List<ClaimedJob> claimBatchInternal(String workerId, int maxBatch, Duration leaseDuration, boolean requireOriginSession,Map<UUID,Integer> active) {
        int bounded = Math.max(1, Math.min(maxBatch, 16));
        Duration effLease = leaseDuration == null ? DEFAULT_LEASE : leaseDuration;
        String originCond = requireOriginSession ? " AND r.origin_auth_session_ref IS NOT NULL " : "";
        String originExistsCond = requireOriginSession ? " AND ar.origin_auth_session_ref IS NOT NULL " : "";
        String tenantSlots="";
        if(active!=null){
            String count="CASE j.tenant_id";
            for(var e:active.entrySet())count+=" WHEN '"+e.getKey()+"'::uuid THEN "+Math.min(2,Math.max(0,e.getValue()));
            count=active.isEmpty()?"0":count+" ELSE 0 END";
            tenantSlots=" AND j.run_id IN (SELECT z.run_id FROM (SELECT j.run_id,j.tenant_id,row_number() OVER (PARTITION BY j.tenant_id ORDER BY j.priority,j.due_at,j.run_id) rn,"+count+" used FROM agent_run_job j JOIN agent_run ar ON ar.tenant_id=j.tenant_id AND ar.id=j.run_id WHERE ar.run_kind='READ_ONLY' AND ar.origin_auth_session_ref IS NOT NULL AND ((j.state='READY' AND j.due_at<=clock_timestamp()) OR (j.state='LEASED' AND j.lease_until<=clock_timestamp()))) z WHERE z.tenant_id=j.tenant_id AND z.rn<=2-z.used) ";
        }
        final String slotsCondition=tenantSlots;
        return txTemplate.execute(status -> {
            // D-M08-03 r2 §11 + D-M08-05 r2 §9.2: Strictly isolate READ_ONLY worker claims via JOIN agent_run + FOR UPDATE OF j SKIP LOCKED!
            List<Map<String, Object>> locked = jdbc.queryForList("""
                SELECT j.tenant_id, j.run_id,j.state AS previous_state
                FROM agent_run_job j
                JOIN agent_run r ON (r.tenant_id, r.id) = (j.tenant_id, j.run_id)
                WHERE r.run_kind = 'READ_ONLY'
                """ + originCond + slotsCondition + """
                  AND (
                      (j.state = 'READY' AND j.due_at <= clock_timestamp())
                      OR (j.state = 'LEASED' AND j.lease_until <= clock_timestamp())
                  )
                ORDER BY j.priority ASC, j.due_at ASC, j.tenant_id ASC, j.run_id ASC
                LIMIT ?
                FOR UPDATE OF j SKIP LOCKED
                """, bounded);
            if (locked.isEmpty()) return List.of();

            Instant now = dbNow();
            OffsetDateTime nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
            OffsetDateTime leaseUntilOdt = OffsetDateTime.ofInstant(now.plus(effLease), ZoneOffset.UTC);
            List<ClaimedJob> out = new ArrayList<>(locked.size());
            for (var r : locked) {
                UUID tid = (UUID) r.get("tenant_id");
                UUID rid = (UUID) r.get("run_id");
                var updated = jdbc.queryForList("""
                    UPDATE agent_run_job
                    SET state = 'LEASED', owner = ?, fence = fence + 1, attempt = attempt + 1,
                        lease_until = ?, updated_at = ?
                    WHERE tenant_id = ? AND run_id = ?
                      AND ((state = 'READY' AND due_at <= ?) OR (state = 'LEASED' AND lease_until <= ?))
                      AND EXISTS (
                          SELECT 1 FROM agent_run ar
                          WHERE ar.tenant_id = agent_run_job.tenant_id AND ar.id = agent_run_job.run_id
                            AND ar.run_kind = 'READ_ONLY'
                    """ + originExistsCond + """
                      )
                    RETURNING fence, attempt
                    """, workerId, leaseUntilOdt, nowOdt, tid, rid, nowOdt, nowOdt);
                if (!updated.isEmpty()) {
                    if("LEASED".equals(r.get("previous_state")))identity.observation().leaseTakeovers.increment();
                    out.add(new ClaimedJob(tid, rid, workerId,
                        ((Number) updated.getFirst().get("fence")).longValue(),
                        ((Number) updated.getFirst().get("attempt")).intValue(),
                        now.plus(effLease)));
                }
            }
            return List.copyOf(out);
        });
    }

    public boolean renewLease(UUID tenantId, UUID runId, String owner, long fence, Duration leaseDuration) {
        Duration effLease = leaseDuration == null ? DEFAULT_LEASE : leaseDuration;
        Boolean ok = txTemplate.execute(status -> {
            Instant now = dbNow();
            OffsetDateTime nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
            OffsetDateTime newLease = OffsetDateTime.ofInstant(now.plus(effLease), ZoneOffset.UTC);
            int updated = jdbc.update("""
                UPDATE agent_run_job
                SET lease_until = ?, updated_at = ?
                WHERE tenant_id = ? AND run_id = ? AND state = 'LEASED'
                  AND owner = ? AND fence = ? AND lease_until > clock_timestamp()
                """, newLease, nowOdt, tenantId, runId, owner, fence);
            return updated == 1;
        });
        return Boolean.TRUE.equals(ok);
    }

    /**
     * D-M08-02 r2 §12: Lock-free discovery -> per-candidate short tx with UNIFIED lock order (job -> run)!
     * Eliminates any deadlock risk against concurrent DECIDE / CANCEL / PAUSE.
     */
    public int sweepExpiredWaitingRuns() {
        return sweepExpiredWaitingRunsInternal(false);
    }

    /** D-M08-05 r2 §9.2: Online sweep strictly targets READ_ONLY runs with non-null origin_auth_session_ref. */
    public int sweepExpiredWaitingRunsOnline() {
        return sweepExpiredWaitingRunsInternal(true);
    }

    private int sweepExpiredWaitingRunsInternal(boolean onlineOnly) {
        String filter = onlineOnly ? " AND run_kind = 'READ_ONLY' AND origin_auth_session_ref IS NOT NULL " : " AND run_kind = 'READ_ONLY' ";
        List<Map<String, Object>> candidates = jdbc.queryForList("""
            SELECT tenant_id, id
            FROM agent_run
            WHERE phase = 'WAITING_USER' AND waiting_expires_at IS NOT NULL AND waiting_expires_at <= clock_timestamp()
            """ + filter + """
            LIMIT 16
            """);
        int cnt = 0;
        for (var cand : candidates) {
            UUID tid = (UUID) cand.get("tenant_id");
            UUID rid = (UUID) cand.get("id");
            Boolean swept = txTemplate.execute(status -> {
                // UNIFIED LOCK ORDER: lock job FIRST with SKIP LOCKED, then lock run!
                var jRows = jdbc.queryForList("""
                    SELECT state, fence FROM agent_run_job
                    WHERE tenant_id = ? AND run_id = ? FOR UPDATE SKIP LOCKED
                    """, tid, rid);
                if (jRows.isEmpty()) return false;

                var rRows = jdbc.queryForList("""
                    SELECT * FROM agent_run WHERE tenant_id = ? AND id = ? FOR UPDATE
                    """, tid, rid);
                if (rRows.isEmpty()) return false;
                var r = rRows.getFirst();
                Instant now = dbNow();
                Instant waitExp = ts(r.get("waiting_expires_at"));
                if (!"WAITING_USER".equals(r.get("phase")) || waitExp == null || now.isBefore(waitExp)) {
                    return false;
                }

                long curSeq = ((Number) r.get("head_seq")).longValue();
                long nextSeq = curSeq + 1;
                long curVer = ((Number) r.get("run_version")).longValue();
                VerifiedCheckpointV2 prevCkpt = loadAndVerifyCheckpointChainInTx(tid, rid, curSeq, r);
                RunBudget curBudget = parseBudget(r.get("budget"));
                OffsetDateTime nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

                Map<String, Object> evtPayload = Map.of("reason", "WAITING_USER_EXPIRED");
                String evtJson = toCanonicalJson(evtPayload);
                String evtDigest = computeEventDigest("WAITING_EXPIRED", null, null, evtJson);

                Map<String, Object> ckptState = buildCheckpointStateV2(
                    Phase.UNKNOWN, null, prevCkpt.constraintSet(), prevCkpt.boundObjects(),
                    prevCkpt.factsDigest(), prevCkpt.lastAttemptSig(), curBudget,
                    prevCkpt.turnNumber(), prevCkpt.logicalStep(), List.of(), List.of(), List.of(),
                    null, prevCkpt.rejectedDecisionDigests(), prevCkpt.witnesses(), prevCkpt.lastToolRef());
                String stateJson = toCanonicalJson(ckptState);
                TrustedContextKey key = contextKeyFromRun(tid, r);
                String nextDigest = AgentRunStateMachine.computeCheckpointDigestV2(
                    key, nextSeq, prevCkpt.stateDigest(), evtDigest, stateJson);

                jdbc.update("""
                    UPDATE agent_run
                    SET phase = 'UNKNOWN', run_version = ?, head_seq = ?, checkpoint_seq = ?,
                        pending_decision = NULL, waiting_expires_at = NULL, outcome_code = 'WAITING_USER_EXPIRED', updated_at = ?
                    WHERE tenant_id = ? AND id = ? AND run_version = ?
                    """, curVer + 1, nextSeq, nextSeq, nowOdt, tid, rid, curVer);

                jdbc.update("""
                    INSERT INTO agent_run_event(tenant_id, run_id, seq, kind, redacted_payload, outcome_ref)
                    VALUES (?, ?, ?, 'WAITING_EXPIRED', ?::jsonb, 'UNKNOWN')
                    """, tid, rid, nextSeq, evtJson);

                jdbc.update("""
                    INSERT INTO agent_checkpoint(tenant_id, run_id, seq, schema_version, previous_digest, state_digest, state)
                    VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)
                    """, tid, rid, nextSeq, AgentRunStateMachine.CHECKPOINT_SCHEMA_VERSION_V2,
                    prevCkpt.stateDigest(), nextDigest, stateJson);

                jdbc.update("""
                    UPDATE agent_run_job SET state = 'DONE', owner = NULL, fence = fence + 1, lease_until = NULL, updated_at = ?
                    WHERE tenant_id = ? AND run_id = ?
                    """, nowOdt, tid, rid);
                return true;
            });
            if (Boolean.TRUE.equals(swept)) cnt++;
        }
        return cnt;
    }

    public boolean recordTransientFailure(ClaimedJob job, String errorCode) {
        Boolean committed = txTemplate.execute(status -> {
            var jRows = jdbc.queryForList("""
                SELECT attempt FROM agent_run_job
                WHERE tenant_id = ? AND run_id = ? AND state = 'LEASED'
                  AND owner = ? AND fence = ? AND lease_until > clock_timestamp()
                FOR UPDATE
                """, job.tenantId(), job.runId(), job.owner(), job.fence());
            if (jRows.isEmpty()) return false;
            int att = ((Number) jRows.getFirst().get("attempt")).intValue();
            Instant now = dbNow();
            OffsetDateTime nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

            if (att >= MAX_TRANSIENT_ATTEMPTS) {
                var r = jdbc.queryForMap(
                    "SELECT * FROM agent_run WHERE tenant_id = ? AND id = ? FOR UPDATE",
                    job.tenantId(), job.runId());
                long curSeq = ((Number) r.get("head_seq")).longValue();
                long nextSeq = curSeq + 1;
                long curVer = ((Number) r.get("run_version")).longValue();
                VerifiedCheckpointV2 prevCkpt = loadAndVerifyCheckpointChainInTx(job.tenantId(), job.runId(), curSeq, r);
                RunBudget curBudget = parseBudget(r.get("budget"));

                Map<String, Object> evtPayload = new TreeMap<>();
                evtPayload.put("attempts", att);
                evtPayload.put("error", errorCode);
                String evtJson = toCanonicalJson(evtPayload);
                String evtDigest = computeEventDigest("RETRY_EXHAUSTED", null, null, evtJson);

                Map<String, Object> ckptState = buildCheckpointStateV2(
                    Phase.FAILED, null, prevCkpt.constraintSet(), prevCkpt.boundObjects(),
                    prevCkpt.factsDigest(), prevCkpt.lastAttemptSig(), curBudget,
                    prevCkpt.turnNumber(), prevCkpt.logicalStep(), List.of(), List.of(), List.of(),
                    null, prevCkpt.rejectedDecisionDigests(), prevCkpt.witnesses(), prevCkpt.lastToolRef());
                String stateJson = toCanonicalJson(ckptState);
                TrustedContextKey key = contextKeyFromRun(job.tenantId(), r);
                String nextDigest = AgentRunStateMachine.computeCheckpointDigestV2(
                    key, nextSeq, prevCkpt.stateDigest(), evtDigest, stateJson);

                jdbc.update("""
                    UPDATE agent_run
                    SET phase = 'FAILED', run_version = ?, head_seq = ?, checkpoint_seq = ?,
                        outcome_code = ?, updated_at = ?
                    WHERE tenant_id = ? AND id = ? AND run_version = ?
                    """, curVer + 1, nextSeq, nextSeq, "RETRY_EXHAUSTED:" + errorCode, nowOdt,
                    job.tenantId(), job.runId(), curVer);
                jdbc.update("""
                    INSERT INTO agent_run_event(tenant_id, run_id, seq, kind, redacted_payload, outcome_ref)
                    VALUES (?, ?, ?, 'RETRY_EXHAUSTED', ?::jsonb, 'FAILED')
                    """, job.tenantId(), job.runId(), nextSeq, evtJson);
                jdbc.update("""
                    INSERT INTO agent_checkpoint(tenant_id, run_id, seq, schema_version, previous_digest, state_digest, state)
                    VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)
                    """, job.tenantId(), job.runId(), nextSeq, AgentRunStateMachine.CHECKPOINT_SCHEMA_VERSION_V2,
                    prevCkpt.stateDigest(), nextDigest, stateJson);

                int upd = jdbc.update("""
                    UPDATE agent_run_job
                    SET state = 'DEAD', owner = NULL, lease_until = NULL, last_error = ?, updated_at = ?
                    WHERE tenant_id = ? AND run_id = ? AND state = 'LEASED'
                      AND owner = ? AND fence = ? AND lease_until > clock_timestamp()
                    """, errorCode, nowOdt, job.tenantId(), job.runId(), job.owner(), job.fence());
                if (upd != 1) {
                    status.setRollbackOnly();
                    return false;
                }
                return true;
            } else {
                long backoffSec = att == 1 ? 1L : 2L;
                OffsetDateTime nextDue = OffsetDateTime.ofInstant(now.plusSeconds(backoffSec), ZoneOffset.UTC);
                int upd = jdbc.update("""
                    UPDATE agent_run_job
                    SET state = 'READY', due_at = ?, owner = NULL, lease_until = NULL, last_error = ?, updated_at = ?
                    WHERE tenant_id = ? AND run_id = ? AND state = 'LEASED'
                      AND owner = ? AND fence = ? AND lease_until > clock_timestamp()
                    """, nextDue, errorCode, nowOdt, job.tenantId(), job.runId(), job.owner(), job.fence());
                return upd == 1;
            }
        });
        return Boolean.TRUE.equals(committed);
    }

    // =========================================================================
    // 3. Fenced Two-Stage Execution Step (T1 Intent -> Outside Solve -> T2 Commit)
    // =========================================================================

    public StepOutcome executeClaimedJob(
        ClaimedJob job, Actor patientActor, Path pyExe, Path agentDir,
        Instant envStart, Instant envEnd, RoutingMode routingMode, CpSatDelegate cpSat,
        Duration waitingTtl, StepFaultHook faultHook
    ) {
        return executeClaimedJobInternal(job, patientActor, null, pyExe, agentDir,
            envStart, envEnd, routingMode, cpSat, waitingTtl, faultHook);
    }

    private StepOutcome executeClaimedJobInternal(
        ClaimedJob job, Actor patientActor, IdentityService.LeasedReadOnlyRef leasedRef,
        Path pyExe, Path agentDir,
        Instant envStart, Instant envEnd, RoutingMode routingMode, CpSatDelegate cpSat,
        Duration waitingTtl, StepFaultHook faultHook
    ) {
        StepFaultHook hook = faultHook == null ? StepFaultHook.NOOP : faultHook;
        Duration effWaitTtl = waitingTtl == null ? DEFAULT_WAITING_TTL : waitingTtl;
        long stepStartNanos = System.nanoTime();

        // Read orderId & orderRevision first so authorized single-order lookup supports 21st+ order (§1.2)
        var metaRows = jdbc.queryForList("""
            SELECT order_id, order_revision, principal_id FROM agent_run WHERE tenant_id = ? AND id = ?
            """, job.tenantId(), job.runId());
        if (metaRows.isEmpty()) {
            return new StepOutcome(false, "RUN_NOT_FOUND", Phase.UNKNOWN, 0L, job.fence(), false);
        }
        UUID orderIdMeta = (UUID) metaRows.getFirst().get("order_id");
        long orderRevMeta = ((Number) metaRows.getFirst().get("order_revision")).longValue();
        UUID runPrincipalId = (UUID) metaRows.getFirst().get("principal_id");

        // Pre-verify live authority & load immutable context outside write lock (ZERO token_hash when leasedRef != null!)
        SessionAliasContext aliasCtx;
        try {
            aliasCtx = leasedRef != null
                ? negotiation.loadLeasedReadOnlyContext(leasedRef)
                : negotiation.loadPatientReadOnlyContextForOrder(patientActor, job.tenantId(), orderIdMeta);
        } catch (NegotiationException ne) {
            finalizePermanentFailureInTx(job, Phase.FAILED, "AUTHORITY_REVOKED:" + ne.code());
            return new StepOutcome(false, "AUTHORITY_REVOKED:" + ne.code(), Phase.FAILED, 0L, job.fence(), false);
        }
        String liveFactsDigest;
        try {
            liveFactsDigest = leasedRef != null
                ? negotiation.readCurrentFactsDigest(leasedRef, orderRevMeta, envStart, envEnd)
                : negotiation.readCurrentFactsDigest(patientActor, job.tenantId(), orderIdMeta, orderRevMeta, envStart, envEnd);
        } catch (NegotiationException ne) {
            finalizePermanentFailureInTx(job, Phase.UNKNOWN, "FACTS_READ_FAILED:" + ne.code());
            return new StepOutcome(false, "FACTS_READ_FAILED:" + ne.code(), Phase.UNKNOWN, 0L, job.fence(), false);
        }

        // ---- T1: Verify CKPT_V2 chain, fence, apply pending sanitized ops, check RO_V2 ledger, stage INTENT ----
        record T1State(
            boolean ok, String errorCode, UUID orderId, long orderRev, String orderAlias,
            long runVersion, long headSeq, VerifiedCheckpointV2 ckpt, ConstraintSet effectiveSet,
            String actionId, String operationKey, String inputDigest, String contextDigest,
            boolean alreadyVerified, String cachedResultJson, boolean clarifyOnly, boolean stopNoProgress
        ) {}

        T1State t1 = txTemplate.execute(status -> {
            UUID patientId;
            UUID principalIdForCheck;
            try {
                if (leasedRef != null) {
                    patientId = verifyLeasedOriginSessionActiveInTx(job.tenantId(), job.runId());
                    principalIdForCheck = runPrincipalId;
                } else {
                    patientId = verifyActivePatientSelfInTx(patientActor, job.tenantId());
                    principalIdForCheck = patientActor.id();
                }
            } catch (RuntimeExceptionEx re) {
                return new T1State(false, re.code(), null, 0, null, 0, 0, null, null, null, null, null, null, false, null, false, false);
            }
            var jRows = jdbc.queryForList("""
                SELECT state, owner, fence, lease_until FROM agent_run_job
                WHERE tenant_id = ? AND run_id = ? FOR UPDATE
                """, job.tenantId(), job.runId());
            if (jRows.isEmpty()) {
                return new T1State(false, "JOB_NOT_FOUND", null, 0, null, 0, 0, null, null, null, null, null, null, false, null, false, false);
            }
            var jr = jRows.getFirst();
            Instant now = dbNow();
            Instant leaseUntil = ts(jr.get("lease_until"));
            if (!"LEASED".equals(jr.get("state")) || !job.owner().equals(jr.get("owner"))
                || ((Number) jr.get("fence")).longValue() != job.fence()
                || leaseUntil == null || !now.isBefore(leaseUntil)) {
                return new T1State(false, "STALE_FENCE_OR_EXPIRED_LEASE", null, 0, null, 0, 0, null, null, null, null, null, null, false, null, false, false);
            }

            var rRow = jdbc.queryForMap(
                "SELECT * FROM agent_run WHERE tenant_id = ? AND id = ? FOR UPDATE",
                job.tenantId(), job.runId());
            if (!principalIdForCheck.equals(rRow.get("principal_id")) || !patientId.equals(rRow.get("patient_id"))) {
                return new T1State(false, "OWNER_MISMATCH", null, 0, null, 0, 0, null, null, null, null, null, null, false, null, false, false);
            }
            Phase curPhase = Phase.valueOf((String) rRow.get("phase"));
            if (curPhase.isTerminal() || curPhase == Phase.SUSPENDED) {
                return new T1State(false, "RUN_NOT_EXECUTABLE:" + curPhase, null, 0, null, 0, 0, null, null, null, null, null, null, false, null, false, false);
            }

            UUID orderId = (UUID) rRow.get("order_id");
            long orderRev = ((Number) rRow.get("order_revision")).longValue();
            String matchedAlias = aliasCtx.orderUuidByAlias().entrySet().stream()
                .filter(e -> e.getValue().equals(orderId))
                .map(Map.Entry::getKey).findFirst().orElse(null);
            if (matchedAlias == null) {
                return new T1State(false, "ORDER_NO_LONGER_ELIGIBLE", null, 0, null, 0, 0, null, null, null, null, null, null, false, null, false, false);
            }

            long curSeq = ((Number) rRow.get("head_seq")).longValue();
            long curVer = ((Number) rRow.get("run_version")).longValue();
            VerifiedCheckpointV2 ckpt;
            try {
                ckpt = loadAndVerifyCheckpointChainInTx(job.tenantId(), job.runId(), curSeq, rRow);
            } catch (RuntimeExceptionEx corrupt) {
                return new T1State(false, corrupt.code(), null, 0, null, 0, 0, null, null, null, null, null, null, false, null, false, false);
            }

            // Cross-check stable object bindings against current aliasCtx (§10.2)
            if (!verifyBoundObjectsCompatible(ckpt.boundObjects(), aliasCtx, matchedAlias)) {
                return new T1State(false, "STALE_OBJECT_BINDING", orderId, orderRev, matchedAlias, curVer, curSeq, ckpt,
                    ckpt.constraintSet(), null, null, null, liveFactsDigest, false, null, false, false);
            }

            // Apply pending sanitized ops (if any) to restored ConstraintSet (NEVER resetting to empty!)
            ConstraintSet effectiveSet = ckpt.constraintSet();
            boolean clarifyOnly = !ckpt.pendingClarifications().isEmpty() || !ckpt.pendingUnsupported().isEmpty();
            if (!clarifyOnly && !ckpt.pendingOps().isEmpty()) {
                String actorKey = job.tenantId() + ":" + principalIdForCheck;
                SourceRef minRef = new SourceRef("turn-" + ckpt.turnNumber(), 0, 0, null);
                PatchRequest prq = new PatchRequest("p-t" + ckpt.turnNumber() + "-s" + ckpt.logicalStep(),
                    effectiveSet.version(), effectiveSet.canonicalDigest(), ckpt.pendingOps(), minRef, null);
                PatchResult pres = ConstraintPatchEngine.apply(actorKey, "run-" + job.runId(), effectiveSet,
                    prq, new IdempotencyLedger());
                if (pres.status() == PatchStatus.APPLIED) {
                    effectiveSet = pres.resultingSet();
                } else if (pres.status() == PatchStatus.CONFIRMATION_REQUIRED) {
                    clarifyOnly = false;
                }
            }

            // Check AttemptSignature for STOP_NO_PROGRESS (§11)
            String curAttemptSig = new AttemptSignature(liveFactsDigest, effectiveSet.canonicalDigest(),
                "primary", clarifyOnly ? "CLARIFY" : "EVAL").canonical();
            RunBudget budget = parseBudget(rRow.get("budget"));
            int nextNoProg = curAttemptSig.equals(ckpt.lastAttemptSig()) && ckpt.pendingOps().isEmpty()
                ? budget.consecutiveNoProgress() + 1 : 0;
            if (nextNoProg >= budget.maxNoProgress()) {
                return new T1State(true, "STOP_NO_PROGRESS", orderId, orderRev, matchedAlias, curVer, curSeq, ckpt,
                    effectiveSet, null, null, null, liveFactsDigest, false, null, false, true);
            }

            if (clarifyOnly) {
                return new T1State(true, "CLARIFY_ONLY", orderId, orderRev, matchedAlias, curVer, curSeq, ckpt,
                    effectiveSet, null, null, null, liveFactsDigest, false, null, true, false);
            }

            int logicalStep = ckpt.logicalStep();
            String actionId = AgentRunStateMachine.canonicalActionId(job.runId(), ckpt.turnNumber(), logicalStep, "primary");
            String opKey = AgentRunStateMachine.computeOperationKeyV2(job.tenantId(), job.runId(), ckpt.turnNumber(), logicalStep, "primary");
            String inputDigest = sha256("IN_V2", effectiveSet.canonicalDigest(),
                toCanonicalJson(ckpt.boundObjects()), envStart.toString(), envEnd.toString(),
                routingMode == null ? "AUTO" : routingMode.name());
            String contextDigest = liveFactsDigest;

            // D-M08-03 §1.1: Select result_digest & verify integrity BEFORE any reuse; NEVER overwrite VERIFIED on drift!
            var ledgerRows = jdbc.queryForList("""
                SELECT status, input_digest, context_digest, result_digest, result_payload::text AS rp
                FROM agent_tool_execution
                WHERE tenant_id = ? AND operation_key = ?
                FOR UPDATE
                """, job.tenantId(), opKey);

            OffsetDateTime nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
            boolean insertNewRow = ledgerRows.isEmpty();
            if (!ledgerRows.isEmpty()) {
                var lr = ledgerRows.getFirst();
                String lst = (String) lr.get("status");
                if (!inputDigest.equals(lr.get("input_digest"))) {
                    return new T1State(false, "TOOL_OPERATION_KEY_INPUT_CONFLICT", orderId, orderRev, matchedAlias,
                        curVer, curSeq, ckpt, effectiveSet, actionId, opKey, inputDigest, contextDigest, false, null, false, false);
                }
                if ("VERIFIED".equals(lst)) {
                    // Verify result_digest integrity FIRST before checking context_digest (never mask corruption by recompute! §1.1)
                    String storedResDig = (String) lr.get("result_digest");
                    String rawRp = (String) lr.get("rp");
                    if (storedResDig == null || rawRp == null) {
                        return new T1State(false, "TOOL_LEDGER_CORRUPTED", orderId, orderRev, matchedAlias,
                            curVer, curSeq, ckpt, effectiveSet, actionId, opKey, inputDigest, contextDigest, false, null, false, false);
                    }
                    String recomputedResDig = sha256("TOOL_RES_V2", toCanonicalJson(parseMap(rawRp)));
                    if (!recomputedResDig.equals(storedResDig)) {
                        return new T1State(false, "TOOL_LEDGER_CORRUPTED", orderId, orderRev, matchedAlias,
                            curVer, curSeq, ckpt, effectiveSet, actionId, opKey, inputDigest, contextDigest, false, null, false, false);
                    }
                    if (contextDigest.equals(lr.get("context_digest"))) {
                        // Valid VERIFIED hit on identical facts & IR: reuse WITHOUT debiting a second solve!
                        return new T1State(true, "REUSED", orderId, orderRev, matchedAlias, curVer, curSeq, ckpt,
                            effectiveSet, actionId, opKey, inputDigest, contextDigest, true, rawRp, false, false);
                    } else {
                        // Facts drifted: preserve old VERIFIED row as STALE and allocate a NEW logicalStep + NEW operationKey!
                        jdbc.update("""
                            UPDATE agent_tool_execution SET status = 'STALE', updated_at = ?
                            WHERE tenant_id = ? AND operation_key = ?
                            """, nowOdt, job.tenantId(), opKey);
                        logicalStep = logicalStep + 1;
                        actionId = AgentRunStateMachine.canonicalActionId(job.runId(), ckpt.turnNumber(), logicalStep, "primary");
                        opKey = AgentRunStateMachine.computeOperationKeyV2(job.tenantId(), job.runId(), ckpt.turnNumber(), logicalStep, "primary");
                        insertNewRow = true;
                    }
                } else {
                    // Previous INTENT crashed -> bump attempt under new fence
                    jdbc.update("""
                        UPDATE agent_tool_execution
                        SET status = 'INTENT', attempt = attempt + 1, fence = ?, context_digest = ?, updated_at = ?
                        WHERE tenant_id = ? AND operation_key = ?
                        """, job.fence(), contextDigest, nowOdt, job.tenantId(), opKey);
                }
            }
            if (!budget.canReserveSolve(routingMode == RoutingMode.FORCE_CPSAT, false)) {
                return new T1State(false, "BUDGET_EXCEEDED", orderId, orderRev, matchedAlias, curVer, curSeq, ckpt,
                    effectiveSet, null, null, null, liveFactsDigest, false, null, false, false);
            }
            if (insertNewRow) {
                jdbc.update("""
                    INSERT INTO agent_tool_execution(
                        tenant_id, run_id, action_id, operation_key, tool_name,
                        input_digest, ir_version, context_digest, status, attempt, fence, updated_at
                    ) VALUES (?, ?, ?, ?, 'evaluate_read_only', ?, ?, ?, 'INTENT', 1, ?, ?)
                    """, job.tenantId(), job.runId(), actionId, opKey, inputDigest, effectiveSet.version(),
                    contextDigest, job.fence(), nowOdt);
            }

            // Pre-deduct primary solve cost in T1 (fenced, never refunded on crash!)
            RunBudget reservedBudget = budget.reserveSolve(routingMode == RoutingMode.FORCE_CPSAT, false)
                .withNoProgress(nextNoProg);
            long nextSeq = curSeq + 1;

            Map<String, Object> evtPayload = new TreeMap<>();
            evtPayload.put("actionId", actionId);
            evtPayload.put("fence", job.fence());
            evtPayload.put("operationKey", opKey);
            evtPayload.put("factsDigest", contextDigest);
            String evtJson = toCanonicalJson(evtPayload);
            String evtDigest = computeEventDigest("TOOL_INTENT", null, null, evtJson);

            Map<String, Object> ckptState = buildCheckpointStateV2(
                Phase.WAITING_TOOL, null, effectiveSet, ckpt.boundObjects(),
                contextDigest, curAttemptSig, reservedBudget,
                ckpt.turnNumber(), logicalStep, List.of(), List.of(), List.of(),
                null, ckpt.rejectedDecisionDigests(), ckpt.witnesses(), actionId);
            String stateJson = toCanonicalJson(ckptState);
            checkCheckpointSize(stateJson);

            TrustedContextKey key = contextKeyFromRun(job.tenantId(), rRow);
            String nextDigest = AgentRunStateMachine.computeCheckpointDigestV2(
                key, nextSeq, ckpt.stateDigest(), evtDigest, stateJson);

            jdbc.update("""
                UPDATE agent_run
                SET phase = 'WAITING_TOOL', run_version = ?, head_seq = ?, checkpoint_seq = ?,
                    budget = ?::jsonb, updated_at = ?
                WHERE tenant_id = ? AND id = ? AND run_version = ?
                """, curVer + 1, nextSeq, nextSeq, toCanonicalJson(reservedBudget), nowOdt, job.tenantId(), job.runId(), curVer);

            jdbc.update("""
                INSERT INTO agent_run_event(tenant_id, run_id, seq, kind, redacted_payload, outcome_ref)
                VALUES (?, ?, ?, 'TOOL_INTENT', ?::jsonb, 'WAITING_TOOL')
                """, job.tenantId(), job.runId(), nextSeq, evtJson);

            jdbc.update("""
                INSERT INTO agent_checkpoint(tenant_id, run_id, seq, schema_version, previous_digest, state_digest, state)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)
                """, job.tenantId(), job.runId(), nextSeq, AgentRunStateMachine.CHECKPOINT_SCHEMA_VERSION_V2,
                ckpt.stateDigest(), nextDigest, stateJson);

            int fenceOk = jdbc.update("""
                UPDATE agent_run_job SET updated_at = ?
                WHERE tenant_id = ? AND run_id = ? AND state = 'LEASED'
                  AND owner = ? AND fence = ? AND lease_until > clock_timestamp()
                """, nowOdt, job.tenantId(), job.runId(), job.owner(), job.fence());
            if (fenceOk != 1) {
                status.setRollbackOnly();
                return new T1State(false, "FENCE_LOST_AT_T1", null, 0, null, 0, 0, null, null, null, null, null, null, false, null, false, false);
            }

            VerifiedCheckpointV2 nextCkpt = new VerifiedCheckpointV2(nextSeq, nextDigest, Phase.WAITING_TOOL, null,
                effectiveSet, ckpt.boundObjects(), contextDigest, curAttemptSig, reservedBudget,
                ckpt.turnNumber(), logicalStep, List.of(), List.of(), List.of(),
                null, ckpt.rejectedDecisionDigests(), ckpt.witnesses(), actionId,
                null, null, null, null, null);
            return new T1State(true, "INTENT_STAGED", orderId, orderRev, matchedAlias, curVer + 1, nextSeq,
                nextCkpt, effectiveSet, actionId, opKey, inputDigest, contextDigest, false, null, false, false);
        });

        if (!t1.ok()) {
            if ("CHECKPOINT_CORRUPTED".equals(t1.errorCode()) || "LEGACY_CHECKPOINT_V1_UNSUPPORTED".equals(t1.errorCode())
                || "BUDGET_EXCEEDED".equals(t1.errorCode()) || "TOOL_OPERATION_KEY_INPUT_CONFLICT".equals(t1.errorCode())
                || "TOOL_LEDGER_CORRUPTED".equals(t1.errorCode())
                || "ORIGIN_SESSION_INACTIVE".equals(t1.errorCode()) || "PATIENT_AUTH_INVALID".equals(t1.errorCode())) {
                finalizePermanentFailureInTx(job,
                    "BUDGET_EXCEEDED".equals(t1.errorCode()) ? Phase.BUDGET_EXCEEDED : Phase.FAILED, t1.errorCode());
            }
            return new StepOutcome(false, t1.errorCode(), Phase.UNKNOWN, 0L, job.fence(), false);
        }

        // Fast-path terminal/park transitions (STOP_NO_PROGRESS or CLARIFY_ONLY)
        if (t1.stopNoProgress()) {
            return commitTerminalOrParkInTx(job, t1.runVersion(), t1.headSeq(), t1.ckpt(),
                Phase.STOP_NO_PROGRESS, "DONE", "STOP_NO_PROGRESS", null, null);
        }
        if (t1.clarifyOnly()) {
            return commitTerminalOrParkInTx(job, t1.runVersion(), t1.headSeq(), t1.ckpt(),
                Phase.WAITING_USER, "PARKED", "CLARIFY_REQUIRED", effWaitTtl, null);
        }

        hook.onStage(StepFaultPoint.AFTER_T1_BEFORE_SOLVE);

        // ---- Outside DB transaction: Execute authoritative ReadOnlyNegotiationService with shared budget ----
        String resultEvalStatus;
        String resultFactsDigest;
        String resultEngine;
        String resultProofScope = "NONE";
        int extraSolves = 0;
        int extraWhatIf = 0;
        boolean usedCpSat = false;
        List<Map<String, Object>> witnessViews = new ArrayList<>();
        Map<String, Object> pendingDecision = null;
        Instant nowOutside = Instant.now();

        if (t1.alreadyVerified()) {
            JsonNode cached = parseJson(t1.cachedResultJson());
            resultEvalStatus = cached.path("evalStatus").asText("UNKNOWN");
            resultFactsDigest = cached.path("factsDigest").asText(t1.contextDigest());
            resultEngine = cached.path("engine").asText("CACHED");
            resultProofScope = cached.path("proofScope").asText("NONE");
            if (cached.path("witnesses").isArray()) {
                for (JsonNode w : cached.path("witnesses")) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> wm = CANONICAL_MAPPER.convertValue(w, Map.class);
                    witnessViews.add(wm);
                }
            }
        } else {
            RunBudget remB = t1.ckpt().budget();
            long remWallMs = remB.remainingWallMs();
            if (remWallMs <= 0L) {
                finalizePermanentFailureInTx(job, Phase.BUDGET_EXCEEDED, "BUDGET_EXCEEDED");
                return new StepOutcome(false, "BUDGET_EXCEEDED", Phase.BUDGET_EXCEEDED, t1.headSeq(), job.fence(), false);
            }
            int remSolves = Math.max(1, remB.maxSolves() - remB.solvesUsed() + 1);
            int remWhatIf = Math.max(0, remB.maxWhatIf() - remB.whatIfUsed());
            NegotiationBudget negBudget = new NegotiationBudget(remSolves, remWhatIf, remWallMs, remB.maxNoProgress());

            // D-M08-03 §1.2: Fenced short-tx pre-solve reservation BEFORE every extra branch solve!
            PreSolveBudgetGate preGate = (isCpSat, isWhatIf) -> Boolean.TRUE.equals(txTemplate.execute(st -> {
                var jr = jdbc.queryForList("""
                    SELECT 1 FROM agent_run_job
                    WHERE tenant_id = ? AND run_id = ? AND state = 'LEASED'
                      AND owner = ? AND fence = ? AND lease_until > clock_timestamp()
                    FOR UPDATE
                    """, job.tenantId(), job.runId(), job.owner(), job.fence());
                if (jr.isEmpty()) return false;
                var rr = jdbc.queryForMap("SELECT budget FROM agent_run WHERE tenant_id = ? AND id = ? FOR UPDATE",
                    job.tenantId(), job.runId());
                RunBudget cur = parseBudget(rr.get("budget"));
                if (!cur.canReserveSolve(isCpSat, isWhatIf)) return false;
                RunBudget nxt = cur.reserveSolve(isCpSat, isWhatIf);
                jdbc.update("UPDATE agent_run SET budget = ?::jsonb, updated_at = clock_timestamp() WHERE tenant_id = ? AND id = ?",
                    toCanonicalJson(nxt), job.tenantId(), job.runId());
                return true;
            }));

            ReadOnlyEvalResponse evalResp = leasedRef != null
                ? negotiation.evaluateAndDiagnose(
                    leasedRef, aliasCtx, t1.orderAlias(), t1.effectiveSet(),
                    envStart, envEnd, routingMode, cpSat, negBudget, preGate)
                : negotiation.evaluateAndDiagnose(
                    patientActor, job.tenantId(), aliasCtx, t1.orderAlias(), t1.effectiveSet(),
                    envStart, envEnd, routingMode, cpSat, negBudget, preGate);

            resultEvalStatus = evalResp.status().name();
            resultFactsDigest = evalResp.factsDigest();
            resultEngine = evalResp.engine();
            resultProofScope = evalResp.proofScope() == null ? "NONE" : evalResp.proofScope().name();
            usedCpSat = "CPSAT".equalsIgnoreCase(resultEngine);
            if (evalResp.diagnosis() != null) {
                extraSolves = Math.max(0, evalResp.diagnosis().solvesUsed() - 1);
                extraWhatIf = Math.max(0, evalResp.diagnosis().whatIfUsed());
            }
            OrderPublicView ordViewForDisp = aliasCtx.orders().stream()
                .filter(o -> o.orderAlias().equals(t1.orderAlias())).findFirst().orElse(null);
            String ordZoneId = ordViewForDisp != null ? ordViewForDisp.zoneId() : "Asia/Shanghai";
            ZoneId ordZone = ZoneId.of(ordZoneId);
            Map<String, String> itemNameByAlias = new LinkedHashMap<>();
            if (ordViewForDisp != null) {
                for (ItemPublicView iv : ordViewForDisp.items()) itemNameByAlias.put(iv.itemAlias(), iv.displayName());
            }
            Map<String, String> eqDispMap = ordViewForDisp != null ? ordViewForDisp.equipmentDisplayByAlias() : Map.of();
            Map<String, String> stDispMap = ordViewForDisp != null ? ordViewForDisp.staffDisplayByAlias() : Map.of();
            String branchUsed = evalResp.primaryEval() != null ? evalResp.primaryEval().branchId() : "primary";
            int rankCounter = 1;
            for (CandidatePublicView cv : evalResp.candidates()) {
                Map<String, Object> wm = new TreeMap<>();
                wm.put("rank", rankCounter++);
                wm.put("candidateAlias", cv.candidateAlias());
                wm.put("domainId", cv.domainId());
                wm.put("snapshotDigest", cv.snapshotDigest());
                wm.put("objectiveScore", cv.objectiveScore());
                wm.put("engine", resultEngine);
                wm.put("branchId", branchUsed);
                wm.put("zoneId", ordZoneId);
                wm.put("evaluatedAt", nowOutside.toString());
                wm.put("factsDigest", resultFactsDigest);
                wm.put("softPreferenceHits", cv.softPreferenceHits() == null ? Map.of() : new TreeMap<>(cv.softPreferenceHits()));
                Map<String, Object> slotsMap = new TreeMap<>();
                List<Map<String, Object>> itemViews = new ArrayList<>();
                for (var se : cv.slotsByItemAlias().entrySet()) {
                    Map<String, Object> sm = new TreeMap<>();
                    sm.put("start", se.getValue().serviceStart().toString());
                    sm.put("end", se.getValue().serviceEnd().toString());
                    sm.put("equipment", new ArrayList<>(se.getValue().equipmentAliases()));
                    sm.put("staff", new ArrayList<>(se.getValue().staffAliases()));
                    slotsMap.put(se.getKey(), sm);

                    Map<String, Object> ivm = new TreeMap<>();
                    ivm.put("itemAlias", se.getKey());
                    ivm.put("itemName", itemNameByAlias.getOrDefault(se.getKey(), se.getKey()));
                    ivm.put("serviceStart", se.getValue().serviceStart().atZone(ordZone).toOffsetDateTime().toString());
                    ivm.put("serviceEnd", se.getValue().serviceEnd().atZone(ordZone).toOffsetDateTime().toString());
                    List<String> eqNames = new ArrayList<>();
                    for (String ea : se.getValue().equipmentAliases()) eqNames.add(eqDispMap.getOrDefault(ea, ea));
                    List<String> stNames = new ArrayList<>();
                    for (String sa : se.getValue().staffAliases()) stNames.add(stDispMap.getOrDefault(sa, sa));
                    ivm.put("equipmentNames", eqNames);
                    ivm.put("roomNames", new ArrayList<>(cv.roomNamesByItemAlias().getOrDefault(se.getKey(), List.of())));
                    ivm.put("staffNames", stNames);
                    ivm.put("substitutionNote", cv.substitutionNotesByItemAlias().getOrDefault(se.getKey(), ""));
                    itemViews.add(ivm);
                }
                wm.put("slots", slotsMap);
                wm.put("items", itemViews);
                wm.put("summary", "试算方案 #" + (rankCounter - 1) + "（" + resultEngine + "，" + itemViews.size() + "项，仅试算未占用号源）");
                witnessViews.add(wm);
            }

            // Build DECIDE_V2 exact executable pending decision if counterfactual has executableOps (§10.4)
            if (evalResp.diagnosis() != null && !evalResp.diagnosis().counterfactuals().isEmpty()) {
                CounterfactualSuggestion cf = evalResp.diagnosis().counterfactuals().getFirst();
                if (!cf.executableOps().isEmpty()) {
                    String actId = "act-" + UUID.randomUUID().toString().substring(0, 8);
                    Instant pendExp = nowOutside.plus(effWaitTtl);
                    String opsJson = toCanonicalJson(ConstraintIrCodec.encodePatchOps(cf.executableOps()));
                    String dispSummary = cf.beforeSummary() + " -> " + cf.afterSummary();
                    String dispDigest = sha256("DISP_V2", dispSummary, opsJson);
                    var rMeta = jdbc.queryForMap(
                        "SELECT session_id, principal_id, patient_id FROM agent_run WHERE tenant_id = ? AND id = ?",
                        job.tenantId(), job.runId());
                    TrustedContextKey decKey = new TrustedContextKey(job.tenantId(),
                        (UUID) rMeta.get("principal_id"), (UUID) rMeta.get("patient_id"),
                        (UUID) rMeta.get("session_id"), job.runId());
                    String decP = AgentRunStateMachine.computeDecisionDigestV2(
                        actId, decKey, t1.effectiveSet().setId(), t1.effectiveSet().version(),
                        t1.effectiveSet().canonicalDigest(), cf.branchId(), opsJson,
                        t1.effectiveSet().policyDigest(), resultFactsDigest, pendExp, dispDigest);

                    Map<String, Object> pd = new TreeMap<>();
                    pd.put("pendingActionId", actId);
                    pd.put("decisionDigest", decP);
                    pd.put("patchDigest", decP);
                    pd.put("branchId", cf.branchId());
                    pd.put("baseVersion", t1.effectiveSet().version());
                    pd.put("baseDigest", t1.effectiveSet().canonicalDigest());
                    pd.put("policyDigest", t1.effectiveSet().policyDigest());
                    pd.put("contextDigest", resultFactsDigest);
                    pd.put("expiresAt", pendExp.toString());
                    pd.put("displaySummary", dispSummary);
                    pd.put("displayDigest", dispDigest);
                    pd.put("patchOps", ConstraintIrCodec.encodePatchOps(cf.executableOps()));
                    pendingDecision = pd;
                }
            }
        }

        hook.onStage(StepFaultPoint.AFTER_SOLVE_BEFORE_T2);

        // ---- T2: Authoritative Fenced Commit of Ledger + Event + CKPT_V2 + Budget + Job Park/Done ----
        final Map<String, Object> finalPending = pendingDecision;
        final String fEvalStatus = resultEvalStatus;
        final String fFactsDigest = resultFactsDigest;
        final String fEngine = resultEngine;
        final String fProofScope = resultProofScope;
        final List<Map<String, Object>> fWitnesses = List.copyOf(witnessViews);
        final int fExtraSolves = extraSolves;
        final int fExtraWhatIf = extraWhatIf;
        final boolean fUsedCpSat = usedCpSat;
        final long elapsedMs = Math.max(1L, (System.nanoTime() - stepStartNanos) / 1_000_000L);

        StepOutcome t2 = txTemplate.execute(status -> {
            try {
                if (leasedRef != null) {
                    verifyLeasedOriginSessionActiveInTx(job.tenantId(), job.runId());
                } else {
                    verifyActivePatientSelfInTx(patientActor, job.tenantId());
                }
                hook.onStage(StepFaultPoint.INSIDE_T2_AFTER_AUTH_LOCK);
            } catch (RuntimeExceptionEx re) {
                status.setRollbackOnly();
                return new StepOutcome(false, "AUTHORITY_REVOKED_AT_T2:" + re.code(), Phase.FAILED, 0L, job.fence(), false);
            }

            var jRows = jdbc.queryForList("""
                SELECT state, owner, fence, lease_until FROM agent_run_job
                WHERE tenant_id = ? AND run_id = ? FOR UPDATE
                """, job.tenantId(), job.runId());
            if (jRows.isEmpty()) return new StepOutcome(false, "JOB_GONE", Phase.UNKNOWN, 0L, job.fence(), false);
            var rRow = jdbc.queryForMap(
                "SELECT * FROM agent_run WHERE tenant_id = ? AND id = ? FOR UPDATE",
                job.tenantId(), job.runId());

            Phase curPhase = Phase.valueOf((String) rRow.get("phase"));
            long curVer = ((Number) rRow.get("run_version")).longValue();
            long curSeq = ((Number) rRow.get("head_seq")).longValue();
            if (curPhase.isTerminal() || curPhase == Phase.SUSPENDED || curVer != t1.runVersion()) {
                status.setRollbackOnly();
                return new StepOutcome(false, "CONCURRENT_CONTROL_PREEMPTED", curPhase, curSeq, job.fence(), false);
            }

            Instant now = dbNow();
            OffsetDateTime nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
            Phase nextPhase;
            String nextJobState;
            OffsetDateTime waitExpOdt = null;
            if ("FEASIBLE".equals(fEvalStatus) && !fWitnesses.isEmpty() && finalPending == null) {
                nextPhase = Phase.TRIAL_READY;
                nextJobState = "DONE";
            } else if ("PROVEN_INFEASIBLE".equals(fEvalStatus) && finalPending == null) {
                nextPhase = Phase.PROVEN_INFEASIBLE;
                nextJobState = "DONE";
            } else if ("UNKNOWN".equals(fEvalStatus) && finalPending == null) {
                nextPhase = Phase.UNKNOWN;
                nextJobState = "DONE";
            } else {
                nextPhase = Phase.WAITING_USER;
                nextJobState = "PARKED";
                waitExpOdt = OffsetDateTime.ofInstant(
                    finalPending != null && finalPending.get("expiresAt") != null
                        ? Instant.parse(finalPending.get("expiresAt").toString())
                        : now.plus(effWaitTtl),
                    ZoneOffset.UTC);
            }

            // Extra solves/what-if were ALREADY reserved pre-solve via preGate; only add monotonic wallMs here (§1.2)
            RunBudget curB = parseBudget(rRow.get("budget"));
            RunBudget nextB = curB.withWallMsAdded(elapsedMs);
            if (fUsedCpSat && routingMode != RoutingMode.FORCE_CPSAT && nextB.cpSatUsed() == 0) {
                nextB = new RunBudget(nextB.maxTurns(), nextB.turnsUsed(),
                    nextB.maxSolves(), nextB.solvesUsed(),
                    nextB.maxCpSat(), nextB.cpSatUsed() + 1,
                    nextB.maxWhatIf(), nextB.whatIfUsed(),
                    nextB.maxFrames(), nextB.framesUsed(),
                    nextB.maxWallMs(), nextB.wallMsUsed(),
                    nextB.maxNoProgress(), nextB.consecutiveNoProgress());
            }

            Map<String, Object> toolResultPayload = new TreeMap<>();
            toolResultPayload.put("evalStatus", fEvalStatus);
            toolResultPayload.put("engine", fEngine);
            toolResultPayload.put("proofScope", fProofScope);
            toolResultPayload.put("factsVersion", "FACTS_V3");
            toolResultPayload.put("factsDigest", fFactsDigest);
            toolResultPayload.put("irDigest", t1.effectiveSet().canonicalDigest());
            toolResultPayload.put("irVersion", t1.effectiveSet().version());
            toolResultPayload.put("witnesses", fWitnesses);
            toolResultPayload.put("trialOnlyNotice", ReadOnlyNegotiationService.TRIAL_ONLY_NOTICE);
            String resJson = toCanonicalJson(toolResultPayload);
            String resDigest = sha256("TOOL_RES_V2", resJson);

            if (!t1.alreadyVerified()) {
                String ledgerStatus = "UNKNOWN".equals(fEvalStatus) ? "UNKNOWN" : "VERIFIED";
                jdbc.update("""
                    UPDATE agent_tool_execution
                    SET status = ?, fence = ?, result_ref = ?, result_digest = ?, result_payload = ?::jsonb, updated_at = ?
                    WHERE tenant_id = ? AND operation_key = ?
                    """, ledgerStatus, job.fence(), "res-" + t1.actionId(), resDigest, resJson, nowOdt,
                    job.tenantId(), t1.operationKey());
            }

            long nextSeq = curSeq + 1;
            Map<String, Object> evtPayload = new TreeMap<>();
            evtPayload.put("evalStatus", fEvalStatus);
            evtPayload.put("engine", fEngine);
            evtPayload.put("factsDigest", fFactsDigest);
            evtPayload.put("witnessCount", fWitnesses.size());
            evtPayload.put("reusedLedger", t1.alreadyVerified());
            evtPayload.put("resultDigest", resDigest);
            String evtJson = toCanonicalJson(evtPayload);
            String evtDigest = computeEventDigest("STEP_COMMIT", null, null, evtJson);

            Map<String, Object> ckptState = buildCheckpointStateV2(
                nextPhase, null, t1.effectiveSet(), t1.ckpt().boundObjects(),
                fFactsDigest, t1.ckpt().lastAttemptSig(), nextB,
                t1.ckpt().turnNumber(), t1.ckpt().logicalStep() + 1,
                List.of(), List.of(), List.of(),
                finalPending, t1.ckpt().rejectedDecisionDigests(), fWitnesses, "res-" + t1.actionId());
            if (nextPhase == Phase.TRIAL_READY || nextPhase == Phase.PROVEN_INFEASIBLE) {
                ckptState.put("primaryOperationKey", t1.operationKey());
                ckptState.put("primaryResultDigest", resDigest);
                ckptState.put("queryWindowStart", envStart.toString());
                ckptState.put("queryWindowEnd", envEnd.toString());
                ckptState.put("selectedBranchId", "primary");
            }
            String stateJson = toCanonicalJson(ckptState);
            checkCheckpointSize(stateJson);

            TrustedContextKey key = contextKeyFromRun(job.tenantId(), rRow);
            String nextDigest = AgentRunStateMachine.computeCheckpointDigestV2(
                key, nextSeq, t1.ckpt().stateDigest(), evtDigest, stateJson);

            jdbc.update("""
                UPDATE agent_run
                SET phase = ?, run_version = ?, head_seq = ?, checkpoint_seq = ?,
                    budget = ?::jsonb, pending_decision = ?::jsonb, waiting_expires_at = ?,
                    outcome_code = ?, updated_at = ?
                WHERE tenant_id = ? AND id = ? AND run_version = ?
                """, nextPhase.name(), curVer + 1, nextSeq, nextSeq,
                toCanonicalJson(nextB), finalPending == null ? null : toCanonicalJson(finalPending), waitExpOdt,
                nextPhase == Phase.TRIAL_READY ? "READ_ONLY_TRIAL" : fEvalStatus,
                nowOdt, job.tenantId(), job.runId(), curVer);

            jdbc.update("""
                INSERT INTO agent_run_event(tenant_id, run_id, seq, kind, redacted_payload, outcome_ref)
                VALUES (?, ?, ?, 'STEP_COMMIT', ?::jsonb, ?)
                """, job.tenantId(), job.runId(), nextSeq, evtJson, nextPhase.name());

            jdbc.update("""
                INSERT INTO agent_checkpoint(tenant_id, run_id, seq, schema_version, previous_digest, state_digest, state)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)
                """, job.tenantId(), job.runId(), nextSeq, AgentRunStateMachine.CHECKPOINT_SCHEMA_VERSION_V2,
                t1.ckpt().stateDigest(), nextDigest, stateJson);

            // Final authoritative fence check: commit adjudication point (§4 & §12)
            int fenceOk = jdbc.update("""
                UPDATE agent_run_job
                SET state = ?, owner = NULL, lease_until = NULL, updated_at = ?
                WHERE tenant_id = ? AND run_id = ? AND state = 'LEASED'
                  AND owner = ? AND fence = ? AND lease_until > clock_timestamp()
                """, nextJobState, nowOdt, job.tenantId(), job.runId(), job.owner(), job.fence());
            if (fenceOk != 1) {
                status.setRollbackOnly();
                return new StepOutcome(false, "FENCE_LOST_AT_T2", curPhase, curSeq, job.fence(), false);
            }
            com.medslot.infrastructure.observation.Observation.committed(com.medslot.infrastructure.observation.Observation.Operation.TOOL,"UNKNOWN".equals(fEvalStatus)?com.medslot.infrastructure.observation.Observation.Outcome.UNKNOWN:t1.alreadyVerified()?com.medslot.infrastructure.observation.Observation.Outcome.REPLAY:com.medslot.infrastructure.observation.Observation.Outcome.COMMITTED);
            com.medslot.infrastructure.observation.Observation.committed(com.medslot.infrastructure.observation.Observation.Operation.AGENT,com.medslot.infrastructure.observation.Observation.Outcome.COMMITTED);
            return new StepOutcome(true, "COMMITTED", nextPhase, nextSeq, job.fence(), t1.alreadyVerified());
        });

        if (!t2.committed() && t2.code() != null && t2.code().startsWith("AUTHORITY_REVOKED_AT_T2")) {
            finalizePermanentFailureInTx(job, Phase.FAILED, t2.code());
        }
        if (t2.committed()) {
            hook.onStage(StepFaultPoint.AFTER_T2_BEFORE_RETURN);
        }
        return t2;
    }

    // =========================================================================
    // 4. Internal Helpers: Full Chain Verification, Input Minimization, Lock Order
    // =========================================================================

    private record PreTurnSnapshot(UUID orderId, ConstraintSet ir, int nextTurn) {}
    private record LockedJobAndRun(Map<String, Object> job, Map<String, Object> run) {}

    private StepOutcome commitTerminalOrParkInTx(
        ClaimedJob job, long expectedVer, long curSeq, VerifiedCheckpointV2 prevCkpt,
        Phase targetPhase, String targetJobState, String outcomeCode, Duration waitTtl, Map<String, Object> pendingDec
    ) {
        return txTemplate.execute(status -> {
            var jRows = jdbc.queryForList("""
                SELECT state FROM agent_run_job
                WHERE tenant_id = ? AND run_id = ? AND state = 'LEASED'
                  AND owner = ? AND fence = ? AND lease_until > clock_timestamp()
                FOR UPDATE
                """, job.tenantId(), job.runId(), job.owner(), job.fence());
            if (jRows.isEmpty()) {
                return new StepOutcome(false, "FENCE_LOST", prevCkpt.phase(), curSeq, job.fence(), false);
            }
            var rRow = jdbc.queryForMap("SELECT * FROM agent_run WHERE tenant_id = ? AND id = ? FOR UPDATE",
                job.tenantId(), job.runId());
            long curVer = ((Number) rRow.get("run_version")).longValue();
            if (curVer != expectedVer) {
                status.setRollbackOnly();
                return new StepOutcome(false, "VERSION_CHANGED", prevCkpt.phase(), curSeq, job.fence(), false);
            }
            Instant now = dbNow();
            OffsetDateTime nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
            OffsetDateTime waitExpOdt = waitTtl == null ? null : OffsetDateTime.ofInstant(now.plus(waitTtl), ZoneOffset.UTC);
            long nextSeq = curSeq + 1;

            Map<String, Object> evtPayload = new TreeMap<>();
            evtPayload.put("outcomeCode", outcomeCode);
            evtPayload.put("clarifications", prevCkpt.pendingClarifications());
            evtPayload.put("unsupported", prevCkpt.pendingUnsupported());
            String evtJson = toCanonicalJson(evtPayload);
            String evtDigest = computeEventDigest(outcomeCode, null, null, evtJson);

            Map<String, Object> ckptState = buildCheckpointStateV2(
                targetPhase, null, prevCkpt.constraintSet(), prevCkpt.boundObjects(),
                prevCkpt.factsDigest(), prevCkpt.lastAttemptSig(), prevCkpt.budget(),
                prevCkpt.turnNumber(), prevCkpt.logicalStep(), List.of(), List.of(), List.of(),
                pendingDec, prevCkpt.rejectedDecisionDigests(), prevCkpt.witnesses(), prevCkpt.lastToolRef());
            String stateJson = toCanonicalJson(ckptState);
            TrustedContextKey key = contextKeyFromRun(job.tenantId(), rRow);
            String nextDigest = AgentRunStateMachine.computeCheckpointDigestV2(
                key, nextSeq, prevCkpt.stateDigest(), evtDigest, stateJson);

            jdbc.update("""
                UPDATE agent_run
                SET phase = ?, run_version = ?, head_seq = ?, checkpoint_seq = ?,
                    pending_decision = ?::jsonb, waiting_expires_at = ?, outcome_code = ?, updated_at = ?
                WHERE tenant_id = ? AND id = ? AND run_version = ?
                """, targetPhase.name(), curVer + 1, nextSeq, nextSeq,
                pendingDec == null ? null : toCanonicalJson(pendingDec), waitExpOdt, outcomeCode,
                nowOdt, job.tenantId(), job.runId(), curVer);
            jdbc.update("""
                INSERT INTO agent_run_event(tenant_id, run_id, seq, kind, redacted_payload, outcome_ref)
                VALUES (?, ?, ?, ?, ?::jsonb, ?)
                """, job.tenantId(), job.runId(), nextSeq, outcomeCode, evtJson, targetPhase.name());
            jdbc.update("""
                INSERT INTO agent_checkpoint(tenant_id, run_id, seq, schema_version, previous_digest, state_digest, state)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)
                """, job.tenantId(), job.runId(), nextSeq, AgentRunStateMachine.CHECKPOINT_SCHEMA_VERSION_V2,
                prevCkpt.stateDigest(), nextDigest, stateJson);
            int upd = jdbc.update("""
                UPDATE agent_run_job SET state = ?, owner = NULL, lease_until = NULL, updated_at = ?
                WHERE tenant_id = ? AND run_id = ? AND state = 'LEASED'
                  AND owner = ? AND fence = ? AND lease_until > clock_timestamp()
                """, targetJobState, nowOdt, job.tenantId(), job.runId(), job.owner(), job.fence());
            if (upd != 1) {
                status.setRollbackOnly();
                return new StepOutcome(false, "FENCE_LOST", prevCkpt.phase(), curSeq, job.fence(), false);
            }
            return new StepOutcome(true, outcomeCode, targetPhase, nextSeq, job.fence(), false);
        });
    }

    private void finalizePermanentFailureInTx(ClaimedJob job, Phase terminalPhase, String errorCode) {
        txTemplate.execute(status -> {
            var jRows = jdbc.queryForList("""
                SELECT state FROM agent_run_job
                WHERE tenant_id = ? AND run_id = ? AND state = 'LEASED'
                  AND owner = ? AND fence = ? AND lease_until > clock_timestamp()
                FOR UPDATE
                """, job.tenantId(), job.runId(), job.owner(), job.fence());
            if (jRows.isEmpty()) return null;
            var rRows = jdbc.queryForList("""
                SELECT * FROM agent_run WHERE tenant_id = ? AND id = ? FOR UPDATE
                """, job.tenantId(), job.runId());
            if (rRows.isEmpty()) return null;
            var r = rRows.getFirst();
            Phase curPhase = Phase.valueOf((String) r.get("phase"));
            if (curPhase.isTerminal()) return null;

            long curSeq = ((Number) r.get("head_seq")).longValue();
            long curVer = ((Number) r.get("run_version")).longValue();
            long nextSeq = curSeq + 1L;
            long nextVer = curVer + 1L;
            Instant now = dbNow();
            OffsetDateTime nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

            // If previous checkpoint exists and is intact, chain CKPT_V2 so SSE clients holding old H observe the terminal failure!
            var prevCkRows = jdbc.queryForList("""
                SELECT state_digest, state::text AS state_json FROM agent_checkpoint WHERE tenant_id = ? AND run_id = ? AND seq = ?
                """, job.tenantId(), job.runId(), curSeq);
            String prevDigest = prevCkRows.isEmpty() ? null : (String) prevCkRows.getFirst().get("state_digest");
            String prevStateJson = prevCkRows.isEmpty() ? null : (String) prevCkRows.getFirst().get("state_json");

            Map<String, Object> evtPayload = new TreeMap<>();
            evtPayload.put("terminalPhase", terminalPhase.name());
            evtPayload.put("errorCode", Objects.toString(errorCode, "FAILED"));
            String evtJson = toCanonicalJson(evtPayload);
            String evtDigest = computeEventDigest("STEP_COMMIT", null, null, evtJson);

            if (prevDigest != null) {
                Map<String, Object> ckptState = new TreeMap<>();
                if (prevStateJson != null && !prevStateJson.isBlank()) {
                    try {
                        Map<String, Object> prevMap = parseMap(prevStateJson);
                        for (String carryKey : List.of("schemaVersion", "constraintSet", "boundObjects",
                            "factsDigest", "lastAttemptSig", "turnNumber", "logicalStep",
                            "pendingOps", "pendingClarifications", "pendingUnsupported",
                            "rejectedDecisionDigests", "witnesses", "lastToolRef")) {
                            if (prevMap.containsKey(carryKey)) {
                                ckptState.put(carryKey, prevMap.get(carryKey));
                            }
                        }
                    } catch (Exception ignored) { /* keep minimal terminal state if prior state malformed */ }
                }
                ckptState.put("phase", terminalPhase.name());
                ckptState.put("outcomeCode", Objects.toString(errorCode, "FAILED"));
                ckptState.put("budget", encodeBudgetMap(parseBudget(r.get("budget"))));
                String stateJson = toCanonicalJson(ckptState);
                TrustedContextKey key = contextKeyFromRun(job.tenantId(), r);
                String nextDigest = AgentRunStateMachine.computeCheckpointDigestV2(
                    key, nextSeq, prevDigest, evtDigest, stateJson);

                jdbc.update("""
                    UPDATE agent_run
                    SET phase = ?, run_version = ?, head_seq = ?, checkpoint_seq = ?,
                        pending_decision = NULL, waiting_expires_at = NULL, outcome_code = ?, updated_at = ?
                    WHERE tenant_id = ? AND id = ? AND run_version = ?
                    """, terminalPhase.name(), nextVer, nextSeq, nextSeq, errorCode, nowOdt,
                    job.tenantId(), job.runId(), curVer);
                jdbc.update("""
                    INSERT INTO agent_run_event(tenant_id, run_id, seq, kind, redacted_payload, outcome_ref)
                    VALUES (?, ?, ?, 'STEP_COMMIT', ?::jsonb, ?)
                    """, job.tenantId(), job.runId(), nextSeq, evtJson, terminalPhase.name());
                jdbc.update("""
                    INSERT INTO agent_checkpoint(tenant_id, run_id, seq, schema_version, previous_digest, state_digest, state)
                    VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)
                    """, job.tenantId(), job.runId(), nextSeq, AgentRunStateMachine.CHECKPOINT_SCHEMA_VERSION_V2,
                    prevDigest, nextDigest, stateJson);
            } else {
                // Corrupt/missing previous checkpoint: isolate job to DEAD without fabricating a fake chain (§9.3)
                jdbc.update("""
                    UPDATE agent_run SET phase = ?, outcome_code = ?, updated_at = ?
                    WHERE tenant_id = ? AND id = ?
                    """, terminalPhase.name(), errorCode, nowOdt, job.tenantId(), job.runId());
            }
            jdbc.update("""
                UPDATE agent_run_job SET state = 'DEAD', owner = NULL, lease_until = NULL, last_error = ?, updated_at = ?
                WHERE tenant_id = ? AND run_id = ? AND state = 'LEASED' AND owner = ? AND fence = ?
                """, errorCode, nowOdt, job.tenantId(), job.runId(), job.owner(), job.fence());
            return null;
        });
    }

    /**
     * D-M08-05 r2 §9.1/§9.2: Verifies active origin login session directly via {@code origin_auth_session_ref}
     * without ever reading {@code auth_session.token_hash} or constructing an {@link Actor}.
     */
    private UUID verifyLeasedOriginSessionActiveInTx(UUID tenantId, UUID runId) {
        var rows = jdbc.queryForList("""
            SELECT r.patient_id
            FROM agent_run r
            JOIN auth_session s ON s.tenant_id = r.tenant_id
                 AND s.principal_id = r.principal_id
                 AND s.session_ref = r.origin_auth_session_ref
                 AND s.revoked_at IS NULL
                 AND s.expires_at > clock_timestamp()
            JOIN principal p ON p.tenant_id = r.tenant_id AND p.id = r.principal_id
                 AND p.patient_id = r.patient_id AND p.active = true
            JOIN tenant t ON t.id = r.tenant_id AND t.active = true
            JOIN principal_role pr ON pr.tenant_id = p.tenant_id AND pr.principal_id = p.id AND pr.role = 'PATIENT'
            JOIN exam_order o ON o.tenant_id = r.tenant_id AND o.id = r.order_id AND o.patient_id = r.patient_id
            WHERE r.tenant_id = ? AND r.id = ?
              AND r.run_kind = 'READ_ONLY'
              AND r.origin_auth_session_ref IS NOT NULL
            LIMIT 1
            FOR SHARE OF s, p, t
            """, tenantId, runId);
        if (rows.isEmpty()) {
            throw new RuntimeExceptionEx(403, "ORIGIN_SESSION_INACTIVE", "Original login session is no longer active");
        }
        return (UUID) rows.getFirst().get("patient_id");
    }

    /**
     * D-M08-03 r2 §9.1: Authoritative full-chain CKPT_V2 + VERIFIED primary tool ledger verification
     * for a completed TRIAL_READY read-only run before formal booking preparation.
     * Rejects missing/corrupt/V1 checkpoints, pending hard decisions, infeasible/simulation results,
     * and never falls back to NO_CKPT or placeholder POLICY_V1.
     */
    public record VerifiedTrialReadySource(
        UUID sourceRunId,
        UUID sessionId,
        UUID principalId,
        UUID patientId,
        UUID orderId,
        long orderRevision,
        long headSeq,
        String headDigest,
        ConstraintSet constraintSet,
        Map<String, Object> boundObjects,
        String factsDigest,
        String policyDigest,
        String zoneId,
        String primaryOperationKey,
        String primaryResultDigest,
        Instant queryWindowStart,
        Instant queryWindowEnd,
        String selectedBranchId
    ) {}

    public VerifiedTrialReadySource verifyTrialReadySourceInTx(
        JdbcTemplate txJdbc, UUID tenantId, UUID principalId, UUID patientId, UUID sourceRunId
    ) {
        var rRows = txJdbc.queryForList("""
            SELECT id, session_id, principal_id, patient_id, order_id, order_revision,
                   phase, run_kind, head_seq, checkpoint_seq, pending_decision::text AS pending_decision
            FROM agent_run
            WHERE tenant_id = ? AND id = ?
            """, tenantId, sourceRunId);
        if (rRows.isEmpty()) {
            throw new RuntimeExceptionEx(404, "SOURCE_RUN_NOT_FOUND", "Source read-only run not found");
        }
        var r = rRows.getFirst();
        if (!principalId.equals(r.get("principal_id")) || !patientId.equals(r.get("patient_id"))) {
            throw new RuntimeExceptionEx(404, "OUT_OF_SCOPE", "Source read-only run does not belong to patient");
        }
        if (!"READ_ONLY".equals(r.get("run_kind"))) {
            throw new RuntimeExceptionEx(409, "INVALID_SOURCE_RUN_KIND", "Source run must be READ_ONLY");
        }
        if (!"TRIAL_READY".equals(r.get("phase"))) {
            throw new RuntimeExceptionEx(409, "SOURCE_RUN_NOT_TRIAL_READY",
                "Source run must be TRIAL_READY, got: " + r.get("phase"));
        }
        if (r.get("pending_decision") != null) {
            throw new RuntimeExceptionEx(409, "UNCONFIRMED_HARD_CONSTRAINT", "Source run has pendingDecision");
        }

        long headSeq = ((Number) r.get("head_seq")).longValue();
        long ckptSeq = ((Number) r.get("checkpoint_seq")).longValue();
        if (headSeq != ckptSeq || headSeq < 1) {
            throw new RuntimeExceptionEx(409, "CHECKPOINT_HEAD_MISMATCH",
                "Source run head_seq=" + headSeq + " != checkpoint_seq=" + ckptSeq);
        }

        // Full 64-row streaming CKPT_V2 chain verification (rejects V1, missing seq, broken chain, tampered digest!)
        VerifiedCheckpointV2 ckpt = loadAndVerifyCheckpointChainInTx(txJdbc, tenantId, sourceRunId, headSeq, r);
        if (ckpt.phase() != Phase.TRIAL_READY) {
            throw new RuntimeExceptionEx(409, "CHECKPOINT_NOT_TRIAL_READY", "Head checkpoint phase is " + ckpt.phase());
        }
        if (!ckpt.pendingOps().isEmpty() || !ckpt.pendingClarifications().isEmpty()
            || !ckpt.pendingUnsupported().isEmpty() || ckpt.pendingDecision() != null) {
            throw new RuntimeExceptionEx(409, "UNRESOLVED_NEGOTIATION_STATE",
                "Source run still has unresolved ops/clarifications/unsupported/pendingDecision");
        }
        if (ckpt.boundObjects() == null || ckpt.boundObjects().isEmpty()) {
            throw new RuntimeExceptionEx(409, "BOUND_OBJECTS_MISSING", "CKPT_V2 missing boundObjects");
        }
        String policyDigest = Objects.toString(ckpt.boundObjects().get("policyDigest"), "");
        String zoneId = Objects.toString(ckpt.boundObjects().get("zoneId"), "");
        if (policyDigest.length() != 64 || zoneId.isBlank()) {
            throw new RuntimeExceptionEx(409, "BOUND_POLICY_MISSING", "CKPT_V2 missing authoritative policyDigest/zoneId");
        }

        // D-M08-04 §1.1: Exact primary tool ledger binding via CKPT_V2 primaryOperationKey (NEVER ORDER BY created_at DESC LIMIT 1!)
        String primOpKey = ckpt.primaryOperationKey();
        String primResDig = ckpt.primaryResultDigest();
        if (primOpKey == null || primOpKey.isBlank() || primResDig == null || primResDig.isBlank()) {
            throw new RuntimeExceptionEx(409, "SOURCE_LEDGER_BINDING_MISSING",
                "TRIAL_READY CKPT_V2 missing exact primaryOperationKey/primaryResultDigest");
        }
        var ledgerRows = txJdbc.queryForList("""
            SELECT status, result_digest, result_payload::text AS payload_json, context_digest
            FROM agent_tool_execution
            WHERE tenant_id = ? AND run_id = ? AND operation_key = ? AND tool_name = 'evaluate_read_only' AND status = 'VERIFIED'
            """, tenantId, sourceRunId, primOpKey);
        if (ledgerRows.isEmpty()) {
            throw new RuntimeExceptionEx(409, "SOURCE_LEDGER_MISSING",
                "Exact VERIFIED evaluate_read_only ledger not found for primaryOperationKey=" + primOpKey);
        }
        var lr = ledgerRows.getFirst();
        String storedResDig = (String) lr.get("result_digest");
        String rawPayload = (String) lr.get("payload_json");
        if (storedResDig == null || rawPayload == null || !primResDig.equals(storedResDig)) {
            throw new RuntimeExceptionEx(409, "SOURCE_LEDGER_CORRUPTED", "Exact VERIFIED ledger result_digest mismatch");
        }
        Map<String, Object> rp = parseMap(rawPayload);
        String recomputedResDig = sha256("TOOL_RES_V2", toCanonicalJson(rp));
        if (!storedResDig.equals(recomputedResDig)) {
            throw new RuntimeExceptionEx(409, "SOURCE_LEDGER_CORRUPTED", "VERIFIED ledger recomputed result_digest mismatch");
        }
        if (!"FEASIBLE".equals(rp.get("evalStatus"))) {
            throw new RuntimeExceptionEx(409, "SOURCE_LEDGER_NOT_FEASIBLE",
                "VERIFIED ledger evalStatus is not FEASIBLE: " + rp.get("evalStatus"));
        }
        if (!ckpt.constraintSet().canonicalDigest().equals(rp.get("irDigest"))
            || !ckpt.factsDigest().equals(rp.get("factsDigest"))) {
            throw new RuntimeExceptionEx(409, "SOURCE_LEDGER_SNAPSHOT_MISMATCH",
                "Exact VERIFIED ledger irDigest/factsDigest does not match TRIAL_READY checkpoint");
        }
        if (!(rp.get("witnesses") instanceof List<?> wList) || wList.isEmpty()) {
            throw new RuntimeExceptionEx(409, "SOURCE_LEDGER_NO_WITNESSES", "VERIFIED ledger has no verified witnesses");
        }

        return new VerifiedTrialReadySource(
            sourceRunId, (UUID) r.get("session_id"), principalId, patientId,
            (UUID) r.get("order_id"), ((Number) r.get("order_revision")).longValue(),
            ckpt.seq(), ckpt.stateDigest(), ckpt.constraintSet(), ckpt.boundObjects(),
            ckpt.factsDigest(), policyDigest, zoneId,
            primOpKey, primResDig, ckpt.queryWindowStart(), ckpt.queryWindowEnd(), ckpt.selectedBranchId());
    }

    /**
     * D-M08-02 r2 §10.3: Full streaming (64-row paged) CKPT_V2 chain verification from seq=1..expectedHeadSeq!
     * Verifies: seq continuity, 1-to-1 event digest match, previous_digest link back to GENESIS_DIGEST,
     * full canonical state digest coverage, size <= 256KiB, and run head projection consistency.
     */
    private VerifiedCheckpointV2 loadAndVerifyCheckpointChainInTx(
        UUID tenantId, UUID runId, long expectedHeadSeq, Map<String, Object> runRow
    ) {
        return loadAndVerifyCheckpointChainInTx(jdbc, tenantId, runId, expectedHeadSeq, runRow);
    }

    @SuppressWarnings("unchecked")
    private VerifiedCheckpointV2 loadAndVerifyCheckpointChainInTx(
        JdbcTemplate qJdbc, UUID tenantId, UUID runId, long expectedHeadSeq, Map<String, Object> runRow
    ) {
        TrustedContextKey key = contextKeyFromRun(tenantId, runRow);
        String expectedPrev = AgentRunStateMachine.GENESIS_DIGEST;
        long verifiedSeq = 0L;
        Map<String, Object> headStateMap = null;
        String headDigest = null;

        long cursor = 0L;
        while (cursor < expectedHeadSeq) {
            List<Map<String, Object>> page = qJdbc.queryForList("""
                SELECT c.seq, c.schema_version, c.previous_digest, c.state_digest, c.state::text AS state_json,
                       e.kind AS evt_kind, e.command_id AS evt_cmd, e.request_digest AS evt_req_digest,
                       e.redacted_payload::text AS evt_payload
                FROM agent_checkpoint c
                LEFT JOIN agent_run_event e ON e.tenant_id = c.tenant_id AND e.run_id = c.run_id AND e.seq = c.seq
                WHERE c.tenant_id = ? AND c.run_id = ? AND c.seq > ?
                ORDER BY c.seq ASC
                LIMIT 64
                """, tenantId, runId, cursor);
            if (page.isEmpty()) {
                throw new RuntimeExceptionEx(409, "CHECKPOINT_MISSING",
                    "Missing checkpoint after seq=" + cursor + " expectedHead=" + expectedHeadSeq);
            }
            for (var row : page) {
                long seq = ((Number) row.get("seq")).longValue();
                if (seq != verifiedSeq + 1) {
                    throw new RuntimeExceptionEx(409, "CHECKPOINT_SEQ_GAP",
                        "Expected seq=" + (verifiedSeq + 1) + " got=" + seq);
                }
                int schemaVer = ((Number) row.get("schema_version")).intValue();
                if (schemaVer == AgentRunStateMachine.CHECKPOINT_SCHEMA_VERSION) {
                    throw new RuntimeExceptionEx(409, "LEGACY_CHECKPOINT_V1_UNSUPPORTED",
                        "Legacy V1 checkpoint lacks full IR; cancel or start a new run");
                }
                if (schemaVer != AgentRunStateMachine.CHECKPOINT_SCHEMA_VERSION_V2) {
                    throw new RuntimeExceptionEx(409, "UNKNOWN_CHECKPOINT_SCHEMA",
                        "Unsupported checkpoint schemaVersion=" + schemaVer);
                }
                if (row.get("evt_kind") == null) {
                    throw new RuntimeExceptionEx(409, "CHECKPOINT_EVENT_MISSING",
                        "Missing 1-to-1 agent_run_event for seq=" + seq);
                }
                String prevDig = (String) row.get("previous_digest");
                if (!expectedPrev.equals(prevDig)) {
                    throw new RuntimeExceptionEx(409, "CHECKPOINT_CHAIN_BROKEN",
                        "previous_digest mismatch at seq=" + seq);
                }
                String storedDigest = (String) row.get("state_digest");
                String rawStateJson = (String) row.get("state_json");
                checkCheckpointSize(rawStateJson);

                Map<String, Object> stateMap = parseMap(rawStateJson);
                String canonicalState = toCanonicalJson(stateMap);
                String canonicalEvt = toCanonicalJson(parseMap((String) row.get("evt_payload")));
                String evtDigest = computeEventDigest((String) row.get("evt_kind"),
                    (String) row.get("evt_cmd"), (String) row.get("evt_req_digest"), canonicalEvt);

                String recomputed = AgentRunStateMachine.computeCheckpointDigestV2(
                    key, seq, prevDig, evtDigest, canonicalState);
                if (!recomputed.equals(storedDigest)) {
                    throw new RuntimeExceptionEx(409, "CHECKPOINT_CORRUPTED",
                        "CKPT_V2 digest mismatch at seq=" + seq + " (tampered or corrupted)");
                }
                expectedPrev = storedDigest;
                verifiedSeq = seq;
                cursor = seq;
                headStateMap = stateMap;
                headDigest = storedDigest;
            }
        }
        if (verifiedSeq != expectedHeadSeq || headStateMap == null) {
            throw new RuntimeExceptionEx(409, "CHECKPOINT_HEAD_MISMATCH",
                "Verified seq=" + verifiedSeq + " != head_seq=" + expectedHeadSeq);
        }

        // Verify agent_run projection matches head checkpoint
        Phase headPhase = Phase.valueOf((String) headStateMap.get("phase"));
        Phase runPhase = Phase.valueOf((String) runRow.get("phase"));
        if (headPhase != runPhase) {
            throw new RuntimeExceptionEx(409, "CHECKPOINT_PROJECTION_MISMATCH",
                "Run phase " + runPhase + " != head checkpoint phase " + headPhase);
        }

        Phase rf = headStateMap.get("resumeFrom") == null ? null : Phase.valueOf((String) headStateMap.get("resumeFrom"));
        ConstraintSet cs = ConstraintIrCodec.decodeConstraintSet((Map<String, Object>) headStateMap.get("constraintSet"));
        Map<String, Object> bound = (Map<String, Object>) headStateMap.getOrDefault("boundObjects", Map.of());
        RunBudget b = parseBudget(toCanonicalJson(headStateMap.get("budget")));
        List<PatchOp> pOps = ConstraintIrCodec.decodePatchOps((List<Object>) headStateMap.get("pendingOps"));
        List<String> pClars = toStringList((List<Object>) headStateMap.get("pendingClarifications"));
        List<String> pUnsup = toStringList((List<Object>) headStateMap.get("pendingUnsupported"));
        Map<String, Object> pendDec = (Map<String, Object>) headStateMap.get("pendingDecision");
        List<String> rejDigs = toStringList((List<Object>) headStateMap.get("rejectedDecisionDigests"));
        List<Map<String, Object>> wits = (List<Map<String, Object>>) headStateMap.getOrDefault("witnesses", List.of());

        return new VerifiedCheckpointV2(verifiedSeq, headDigest, headPhase, rf, cs, bound,
            Objects.toString(headStateMap.get("factsDigest"), ""),
            Objects.toString(headStateMap.get("lastAttemptSig"), ""),
            b,
            ((Number) headStateMap.getOrDefault("turnNumber", 1)).intValue(),
            ((Number) headStateMap.getOrDefault("logicalStep", 1)).intValue(),
            pOps, pClars, pUnsup, pendDec, rejDigs, wits,
            (String) headStateMap.get("lastToolRef"),
            (String) headStateMap.get("primaryOperationKey"),
            (String) headStateMap.get("primaryResultDigest"),
            headStateMap.get("queryWindowStart") == null ? null : Instant.parse(headStateMap.get("queryWindowStart").toString()),
            headStateMap.get("queryWindowEnd") == null ? null : Instant.parse(headStateMap.get("queryWindowEnd").toString()),
            (String) headStateMap.get("selectedBranchId"));
    }

    private MinimizedInput extractMinimizedOutsideTx(
        Actor actor, UUID tenantId, String orderAlias, ConstraintSet currentIr,
        String turnId, String utterance, Path pyExe, Path agentDir
    ) {
        String uttDigest = sha256("UTT_V2", Objects.toString(utterance, ""));
        int cpLen = utterance == null ? 0 : utterance.codePointCount(0, utterance.length());
        Path effPy = pyExe != null ? pyExe : defaultPyExe;
        Path effDir = agentDir != null ? agentDir : defaultAgentDir;
        if (effPy == null || effDir == null) {
            throw new RuntimeExceptionEx(500, "PYTHON_RUNTIME_NOT_CONFIGURED", "Python agent runtime path not configured");
        }
        Instant now = Instant.now();
        try (IsolatedPythonAgentHost host = new IsolatedPythonAgentHost(
            effPy, effDir, negotiation, actor, tenantId, orderAlias,
            now, now.plus(Duration.ofDays(7)), RoutingMode.FORCE_JAVA, null)) {
            host.restoreConstraintSet(currentIr);
            ExtractedProposal prop = host.extractMinimizedProposal(turnId, utterance, 5_000L);
            if (!prop.protocolOk()) {
                throw new RuntimeExceptionEx(503, "EXTRACTOR_TRANSIENT:" + prop.errorCode(),
                    "Structured extractor failed: " + prop.errorCode());
            }
            return new MinimizedInput(uttDigest, cpLen, prop.sanitizedOps(), prop.clarifications(),
                prop.unsupported(), prop.templateCode(), prop.framesUsed());
        }
    }

    private static Map<String, Object> buildBoundObjects(SessionAliasContext ctx, String orderAlias, OrderPublicView ov) {
        Map<String, Object> m = new TreeMap<>();
        m.put("orderId", ctx.orderUuidByAlias().get(orderAlias).toString());
        m.put("orderRevision", ov.orderRevision());
        m.put("policyDigest", ov.policyDigest());
        m.put("zoneId", ov.zoneId());
        Map<String, String> items = new TreeMap<>();
        var iMap = ctx.itemUuidByOrderAndAlias().getOrDefault(orderAlias, Map.of());
        for (var e : iMap.entrySet()) items.put(e.getKey(), e.getValue().toString());
        m.put("items", items);
        Map<String, String> eqs = new TreeMap<>();
        for (var e : ctx.equipmentUuidByAlias().entrySet()) eqs.put(e.getKey(), e.getValue().toString());
        m.put("equipment", eqs);
        Map<String, String> sts = new TreeMap<>();
        for (var e : ctx.staffUuidByAlias().entrySet()) sts.put(e.getKey(), e.getValue().toString());
        m.put("staff", sts);
        return m;
    }

    @SuppressWarnings("unchecked")
    public static boolean verifyBoundObjectsCompatible(Map<String, Object> bound, SessionAliasContext ctx, String orderAlias) {
        if (bound == null || bound.isEmpty()) return false;
        UUID expectedOrd = UUID.fromString(bound.get("orderId").toString());
        if (!expectedOrd.equals(ctx.orderUuidByAlias().get(orderAlias))) return false;
        Map<String, String> boundItems = (Map<String, String>) bound.getOrDefault("items", Map.of());
        var liveItems = ctx.itemUuidByOrderAndAlias().getOrDefault(orderAlias, Map.of());
        for (var e : boundItems.entrySet()) {
            UUID liveId = liveItems.get(e.getKey());
            if (liveId == null || !liveId.toString().equals(e.getValue())) return false;
        }
        return true;
    }

    private static Map<String, Object> buildCheckpointStateV2(
        Phase phase, Phase resumeFrom, ConstraintSet ir, Map<String, Object> boundObjects,
        String factsDigest, String lastAttemptSig, RunBudget budget,
        int turnNumber, int logicalStep, List<PatchOp> pendingOps,
        List<String> pendingClarifications, List<String> pendingUnsupported,
        Map<String, Object> pendingDecision, List<String> rejectedDecisionDigests,
        List<Map<String, Object>> witnesses, String lastToolRef
    ) {
        Map<String, Object> m = new TreeMap<>();
        m.put("phase", phase.name());
        m.put("resumeFrom", resumeFrom == null ? null : resumeFrom.name());
        m.put("constraintSet", ConstraintIrCodec.encodeConstraintSet(ir));
        m.put("boundObjects", boundObjects == null ? Map.of() : boundObjects);
        m.put("factsDigest", Objects.toString(factsDigest, ""));
        m.put("lastAttemptSig", Objects.toString(lastAttemptSig, ""));
        m.put("budget", encodeBudgetMap(budget));
        m.put("turnNumber", turnNumber);
        m.put("logicalStep", logicalStep);
        m.put("pendingOps", ConstraintIrCodec.encodePatchOps(pendingOps));
        m.put("pendingClarifications", pendingClarifications == null ? List.of() : pendingClarifications);
        m.put("pendingUnsupported", pendingUnsupported == null ? List.of() : pendingUnsupported);
        m.put("pendingDecision", pendingDecision);
        m.put("rejectedDecisionDigests", rejectedDecisionDigests == null ? List.of() : rejectedDecisionDigests);
        m.put("witnesses", witnesses == null ? List.of() : witnesses);
        m.put("lastToolRef", lastToolRef);
        return m;
    }

    private SessionAliasContext loadContextOrThrow(Actor actor, UUID tenantId) {
        try {
            return negotiation.loadPatientReadOnlyContext(actor, tenantId);
        } catch (NegotiationException ne) {
            throw new RuntimeExceptionEx(ne.status(), ne.code(), ne.getMessage());
        }
    }

    private SessionAliasContext loadContextForOrderOrThrow(Actor actor, UUID tenantId, UUID orderId) {
        try {
            return negotiation.loadPatientReadOnlyContextForOrder(actor, tenantId, orderId);
        } catch (NegotiationException ne) {
            throw new RuntimeExceptionEx(ne.status(), ne.code(), ne.getMessage());
        }
    }

    private static String findAliasByOrderId(SessionAliasContext ctx, UUID orderId) {
        return ctx.orderUuidByAlias().entrySet().stream()
            .filter(e -> e.getValue().equals(orderId))
            .map(Map.Entry::getKey).findFirst()
            .orElseThrow(() -> new RuntimeExceptionEx(404, "ORDER_NOT_FOUND", "Order not found or not eligible"));
    }

    private LockedJobAndRun lockJobAndRunOwnedInTx(UUID tenantId, UUID runId, UUID principalId, UUID patientId) {
        var jRows = jdbc.queryForList("""
            SELECT * FROM agent_run_job WHERE tenant_id = ? AND run_id = ? FOR UPDATE
            """, tenantId, runId);
        if (jRows.isEmpty()) {
            throw new RuntimeExceptionEx(404, "RUN_NOT_FOUND", "Run not found");
        }
        var rRows = jdbc.queryForList("""
            SELECT * FROM agent_run WHERE tenant_id = ? AND id = ? AND run_kind = 'READ_ONLY' FOR UPDATE
            """, tenantId, runId);
        if (rRows.isEmpty() || !principalId.equals(rRows.getFirst().get("principal_id"))
            || !patientId.equals(rRows.getFirst().get("patient_id"))) {
            throw new RuntimeExceptionEx(404, "RUN_NOT_FOUND", "Run not found for authenticated patient");
        }
        return new LockedJobAndRun(jRows.getFirst(), rRows.getFirst());
    }

    private Map<String, Object> findCommandEventInTx(UUID tenantId, UUID runId, String commandId) {
        var rows = jdbc.queryForList("""
            SELECT seq, request_digest FROM agent_run_event
            WHERE tenant_id = ? AND run_id = ? AND command_id = ?
            """, tenantId, runId, commandId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private long verifyOrderBelongsToPatientInTx(UUID tenantId, UUID orderId, UUID patientId) {
        var rows = jdbc.queryForList("""
            SELECT (SELECT MAX(r.revision) FROM exam_order_revision r
                    WHERE r.tenant_id = o.tenant_id AND r.order_id = o.id) AS rev
            FROM exam_order o
            WHERE o.tenant_id = ? AND o.id = ? AND o.patient_id = ?
            """, tenantId, orderId, patientId);
        if (rows.isEmpty() || rows.getFirst().get("rev") == null) {
            throw new RuntimeExceptionEx(404, "ORDER_NOT_FOUND", "Order not found for authenticated patient");
        }
        return ((Number) rows.getFirst().get("rev")).longValue();
    }

    private record PatientSessionAuth(UUID patientId, UUID sessionRef) {}

    private PatientSessionAuth verifyActivePatientSelfAndSessionRefInTx(Actor actor, UUID tenantId) {
        if (actor == null || tenantId == null) {
            throw new RuntimeExceptionEx(401, "UNAUTHENTICATED", "Patient actor required");
        }
        if (!actor.tenantId().equals(tenantId)) {
            throw new RuntimeExceptionEx(403, "CROSS_TENANT_DENIED", "Cross-tenant access denied");
        }
        var rows = jdbc.queryForList("""
            SELECT p.patient_id, s.session_ref
            FROM principal p
            JOIN tenant t ON t.id = p.tenant_id
            JOIN principal_role pr ON pr.tenant_id = p.tenant_id AND pr.principal_id = p.id AND pr.role = 'PATIENT'
            JOIN auth_session s ON s.tenant_id = p.tenant_id AND s.principal_id = p.id
                 AND s.token_hash = ? AND s.revoked_at IS NULL AND s.expires_at > clock_timestamp()
            WHERE p.tenant_id = ? AND p.id = ? AND p.patient_id IS NOT NULL AND p.active AND t.active
            LIMIT 1
            """, actor.sessionHash(), tenantId, actor.id());
        if (rows.isEmpty()) {
            throw new RuntimeExceptionEx(403, "PATIENT_ROLE_OR_SESSION_INVALID", "Active PATIENT session required");
        }
        var r = rows.getFirst();
        return new PatientSessionAuth((UUID) r.get("patient_id"), (UUID) r.get("session_ref"));
    }

    private UUID verifyActivePatientSelfInTx(Actor actor, UUID tenantId) {
        return verifyActivePatientSelfAndSessionRefInTx(actor, tenantId).patientId();
    }

    // =========================================================================
    // 4. D-M08-05 r1: HTTP-Facing Origin-Session-Bound Commands, Safe Projections & Worker Entry
    // =========================================================================

    public static UUID deterministicStartSessionId(UUID tenantId, UUID principalId, UUID idempotencyKey) {
        String material = "RO_START_V1:" + tenantId + ":" + principalId + ":" + idempotencyKey;
        return UUID.nameUUIDFromBytes(material.getBytes(StandardCharsets.UTF_8));
    }

    public StartHttpRunResult startRunHttp(
        Actor actor, UUID tenantId, UUID orderId, UUID idempotencyKey, String initialUtterance
    ) {
        if (idempotencyKey == null) {
            throw new RuntimeExceptionEx(400, "MISSING_IDEMPOTENCY_KEY", "Idempotency-Key UUID is required");
        }
        if (actor == null || tenantId == null) {
            throw new RuntimeExceptionEx(401, "UNAUTHENTICATED", "Patient actor required");
        }
        if (!actor.tenantId().equals(tenantId)) {
            throw new RuntimeExceptionEx(403, "CROSS_TENANT_DENIED", "Cross-tenant access denied");
        }
        UUID sessionId = deterministicStartSessionId(tenantId, actor.id(), idempotencyKey);
        String commandId = "http-start-" + idempotencyKey;
        StartRunInternalResult res = startRunInternal(
            actor, tenantId, sessionId, orderId, commandId, initialUtterance, defaultPyExe, defaultAgentDir, true);
        SafeRunSnapshot snap = readSafeSnapshot(actor, tenantId, res.view().runId());
        return new StartHttpRunResult(snap, res.replayed());
    }

    public SafeRunSnapshot submitTurnStrict(
        Actor actor, UUID tenantId, UUID runId, String commandId, long expectedRunVersion, String utterance
    ) {
        verifyOriginSessionBindingOnly(actor, tenantId, runId);
        com.medslot.infrastructure.observation.Observation.correlation(tenantId,runId);
        submitTurn(actor, tenantId, runId, commandId, expectedRunVersion, utterance);
        return readSafeSnapshot(actor, tenantId, runId);
    }

    public SafeRunSnapshot submitDecisionStrict(
        Actor actor, UUID tenantId, UUID runId, String commandId, long expectedRunVersion,
        String pendingActionId, String decisionDigest, boolean accept
    ) {
        verifyOriginSessionBindingOnly(actor, tenantId, runId);
        com.medslot.infrastructure.observation.Observation.correlation(tenantId,runId);
        submitDecision(actor, tenantId, runId, commandId, expectedRunVersion, pendingActionId, decisionDigest, accept);
        return readSafeSnapshot(actor, tenantId, runId);
    }

    public SafeRunSnapshot controlRunStrict(
        Actor actor, UUID tenantId, UUID runId, String commandId, long expectedRunVersion, String action
    ) {
        verifyOriginSessionBindingOnly(actor, tenantId, runId);
        com.medslot.infrastructure.observation.Observation.correlation(tenantId,runId);
        String act = action == null ? "" : action.trim().toUpperCase(Locale.ROOT);
        switch (act) {
            case "PAUSE" -> pauseRun(actor, tenantId, runId, commandId, expectedRunVersion);
            case "RESUME" -> resumeRun(actor, tenantId, runId, commandId, expectedRunVersion);
            case "CANCEL" -> cancelRun(actor, tenantId, runId, commandId, expectedRunVersion);
            default -> throw new RuntimeExceptionEx(400, "INVALID_CONTROL_ACTION", "Control action must be PAUSE, RESUME, or CANCEL");
        }
        return readSafeSnapshot(actor, tenantId, runId);
    }

    private void verifyOriginSessionBindingOnly(Actor actor, UUID tenantId, UUID runId) {
        txTemplate.executeWithoutResult(status -> {
            PatientSessionAuth auth = verifyActivePatientSelfAndSessionRefInTx(actor, tenantId);
            var rows = jdbc.queryForList("""
                SELECT principal_id, patient_id, run_kind, origin_auth_session_ref
                FROM agent_run
                WHERE tenant_id = ? AND id = ?
                """, tenantId, runId);
            if (rows.isEmpty()) {
                throw new RuntimeExceptionEx(404, "RUN_NOT_FOUND", "Run not found");
            }
            var r = rows.getFirst();
            if (!actor.id().equals(r.get("principal_id"))
                || !auth.patientId().equals(r.get("patient_id"))
                || !"READ_ONLY".equals(r.get("run_kind"))) {
                throw new RuntimeExceptionEx(404, "RUN_NOT_FOUND", "Run not found for authenticated patient");
            }
            UUID originRef = (UUID) r.get("origin_auth_session_ref");
            if (originRef == null) {
                throw new RuntimeExceptionEx(403, "LEGACY_UNBOUND_RUN", "Run has no bound origin login session");
            }
            if (!auth.sessionRef().equals(originRef)) {
                throw new RuntimeExceptionEx(403, "ORIGIN_SESSION_MISMATCH", "Run belongs to a different login session");
            }
        });
    }

    public void admitStream(Actor actor, UUID tenantId,UUID runId){
        verifyOriginSessionBindingOnly(actor,tenantId,runId);
        identity.admission().check(tenantId,actor.id(),com.medslot.infrastructure.overload.HighCostAdmission.Operation.AGENT_SSE,1);
    }
    public SafeRunSnapshot readSafeSnapshot(Actor actor, UUID tenantId, UUID runId) {
        // D-M08-06 §2.1: Unified single REPEATABLE READ, READ ONLY snapshot for H, CKPT_V2, ledger, window & live FACTS_V3!
        return readSafeEventsPage(actor, tenantId, runId, -1L, 0).snapshot();
    }

    private Instant[] readCheckpointWindow(UUID tenantId, UUID runId, long ckptSeq) {
        var rows = jdbc.queryForList("""
            SELECT state->>'queryWindowStart' AS ws, state->>'queryWindowEnd' AS we
            FROM agent_checkpoint WHERE tenant_id = ? AND run_id = ? AND seq = ?
            """, tenantId, runId, ckptSeq);
        if (rows.isEmpty() || rows.getFirst().get("ws") == null || rows.getFirst().get("we") == null) return null;
        return new Instant[]{ Instant.parse(rows.getFirst().get("ws").toString()), Instant.parse(rows.getFirst().get("we").toString()) };
    }

    /**
     * Short read-only transaction fetching the whitelisted SafeRunSnapshot and (when limit > 0)
     * up to {@code limit} contiguous committed SafeEvents strictly after {@code afterSeq}.
     * NEVER holds a DB connection across SSE network I/O.
     */
    public StreamPageSnapshot readSafeEventsPage(
        Actor actor, UUID tenantId, UUID runId, long afterSeq, int limit
    ) {
        int effLimit = Math.max(0, Math.min(limit, AgentEventStreamModel.PAGE_LIMIT));
        return rrReadOnlyTx.execute(status -> {
            PatientSessionAuth auth = verifyActivePatientSelfAndSessionRefInTx(actor, tenantId);
            var rows = jdbc.queryForList("""
                SELECT r.*,
                       (SELECT MAX(rv.revision) FROM exam_order_revision rv
                        WHERE rv.tenant_id = r.tenant_id AND rv.order_id = r.order_id) AS live_order_rev
                FROM agent_run r
                WHERE r.tenant_id = ? AND r.id = ?
                """, tenantId, runId);
            if (rows.isEmpty()) {
                throw new RuntimeExceptionEx(404, "RUN_NOT_FOUND", "Run not found");
            }
            var r = rows.getFirst();
            if (!actor.id().equals(r.get("principal_id"))
                || !auth.patientId().equals(r.get("patient_id"))
                || !"READ_ONLY".equals(r.get("run_kind"))) {
                throw new RuntimeExceptionEx(404, "RUN_NOT_FOUND", "Run not found for authenticated patient");
            }
            UUID originRef = (UUID) r.get("origin_auth_session_ref");
            if (originRef == null) {
                throw new RuntimeExceptionEx(403, "LEGACY_UNBOUND_RUN", "Run has no bound origin login session");
            }
            if (!auth.sessionRef().equals(originRef)) {
                throw new RuntimeExceptionEx(403, "ORIGIN_SESSION_MISMATCH", "Run belongs to a different login session");
            }

            long headSeq = ((Number) r.get("head_seq")).longValue();
            boolean needFullProjection = (effLimit == 0);
            SafeRunSnapshot snap = buildSafeSnapshotInTx(actor, tenantId, runId, r, needFullProjection);
            List<SafeEvent> events = new ArrayList<>();
            if (effLimit > 0 && afterSeq >= 0L) {
                // D-M08-05 r2 §11: Explicit upper bound seq <= headSeq inside same RR READ ONLY snapshot!
                var evRows = jdbc.queryForList("""
                    SELECT seq, kind, outcome_ref, created_at
                    FROM agent_run_event
                    WHERE tenant_id = ? AND run_id = ? AND seq > ? AND seq <= ?
                    ORDER BY seq ASC
                    LIMIT ?
                    """, tenantId, runId, afterSeq, headSeq, effLimit);
                for (var er : evRows) {
                    long seq = ((Number) er.get("seq")).longValue();
                    String rawKind = Objects.toString(er.get("kind"), "");
                    String outRef = Objects.toString(er.get("outcome_ref"), snap.phase());
                    SafeEventKind safeKind = AgentEventStreamModel.mapInternalEventKind(rawKind, outRef);
                    Instant createdAt = ts(er.get("created_at"));
                    String safeSummary = buildSafeEventSummary(safeKind, outRef);
                    events.add(new SafeEvent(runId, seq, safeKind, outRef, outRef, safeSummary, createdAt));
                }
            }
            return new StreamPageSnapshot(snap, List.copyOf(events));
        });
    }

    private SafeRunSnapshot buildSafeSnapshotInTx(
        Actor actor, UUID tenantId, UUID runId, Map<String, Object> r, boolean verifyFullView
    ) {
        UUID sessionId = (UUID) r.get("session_id");
        UUID orderId = (UUID) r.get("order_id");
        long storedRev = ((Number) r.get("order_revision")).longValue();
        long liveRev = r.get("live_order_rev") == null ? storedRev : ((Number) r.get("live_order_rev")).longValue();
        Phase phase = Phase.valueOf((String) r.get("phase"));
        String resumeFrom = r.get("resume_from_phase") == null ? null : r.get("resume_from_phase").toString();
        long runVer = ((Number) r.get("run_version")).longValue();
        long headSeq = ((Number) r.get("head_seq")).longValue();
        long ckptSeq = ((Number) r.get("checkpoint_seq")).longValue();
        String outcomeCode = r.get("outcome_code") == null ? null : r.get("outcome_code").toString();
        Instant updatedAt = ts(r.get("updated_at"));

        RunBudget b = parseBudget(r.get("budget"));
        SafeBudgetView safeBudget = new SafeBudgetView(
            b.turnsUsed(), b.maxTurns(), b.solvesUsed(), b.maxSolves(), b.whatIfUsed(), b.maxWhatIf());

        SafePendingDecision safePend = null;
        String pendJson = jsonStr(r.get("pending_decision"));
        if (pendJson != null && !pendJson.isBlank()) {
            JsonNode pn = parseJson(pendJson);
            String actId = pn.path("pendingActionId").asText(null);
            String dig = pn.has("decisionDigest") ? pn.path("decisionDigest").asText(null) : pn.path("patchDigest").asText(null);
            String dispDigest = pn.path("displayDigest").asText("");
            String disp = pn.path("displaySummary").asText(pn.path("summary").asText("待患者确认的约束调整建议"));
            Instant exp = ts(r.get("waiting_expires_at"));
            List<String> diffLines = List.of(disp);
            if (actId != null && dig != null) {
                safePend = new SafePendingDecision(actId, dig, dispDigest, disp, diffLines, exp);
            }
        }

        String validityState = phase.isTerminal() ? "VALID" : "IN_PROGRESS";
        String solverEngine = "NONE";
        String proofScope = "NONE";
        List<SafeCandidateSummary> candidates = new ArrayList<>();
        List<String> clarifications = new ArrayList<>();
        List<String> conflictReasons = new ArrayList<>();

        SafeAssistanceGuidance assistance = null;
        SafePreferenceHint preferenceHint = null;

        if (verifyFullView) {
            // §10: Verify full CKPT_V2 chain first (never blindly trust checkpoint.state!)
            VerifiedCheckpointV2 verifiedCkpt = null;
            try {
                // D-M08-08 §1.1: ALL four assistance-eligible terminal phases MUST pass full CKPT_V2 chain & phase projection verification!
                if (phase == Phase.TRIAL_READY || phase == Phase.WAITING_USER || phase == Phase.RUNNING
                    || phase == Phase.SUSPENDED || phase == Phase.PROVEN_INFEASIBLE
                    || phase == Phase.UNKNOWN || phase == Phase.STOP_NO_PROGRESS || phase == Phase.BUDGET_EXCEEDED) {
                    verifiedCkpt = loadAndVerifyCheckpointChainInTx(tenantId, runId, ckptSeq, r);
                    clarifications.addAll(verifiedCkpt.pendingClarifications());
                    for (String u : verifiedCkpt.pendingUnsupported()) conflictReasons.add("UNSUPPORTED:" + u);
                }
            } catch (RuntimeExceptionEx corrupt) {
                return new SafeRunSnapshot(
                    runId, sessionId, orderId, Long.toString(storedRev),
                    phase.name(), resumeFrom, "INTEGRITY_ERROR", "NONE", "NONE",
                    Long.toString(runVer), Long.toString(headSeq), Long.toString(ckptSeq),
                    phase.isTerminal(), liveRev != storedRev,
                    "CHECKPOINT_INTEGRITY_ERROR", safeBudget, null,
                    List.of(), List.of(), List.of("CHECKPOINT_INTEGRITY_ERROR"),
                    AgentEventStreamModel.TRIAL_ONLY_NOTICE, updatedAt, null, null);
            }

            if (phase == Phase.PROVEN_INFEASIBLE && verifiedCkpt != null) {
                // D-M08-08 §1.2: Strict 3-way verified proofScope binding (NO lastToolRef / latest-row fallback!)
                String primOpKey = verifiedCkpt.primaryOperationKey();
                String primResDigest = verifiedCkpt.primaryResultDigest();
                if (primOpKey == null || primOpKey.isBlank() || primResDigest == null || primResDigest.isBlank()) {
                    validityState = "RESULT_UNAVAILABLE";
                    proofScope = "NONE";
                    conflictReasons.add("MISSING_PRIMARY_LEDGER_REF");
                } else {
                    var psRows = jdbc.queryForList("""
                        SELECT status, result_digest, result_payload::text AS rp
                        FROM agent_tool_execution
                        WHERE tenant_id = ? AND run_id = ? AND operation_key = ? AND tool_name = 'evaluate_read_only'
                        """, tenantId, runId, primOpKey);
                    if (psRows.isEmpty() || !"VERIFIED".equals(psRows.getFirst().get("status"))) {
                        validityState = "INTEGRITY_ERROR";
                        proofScope = "NONE";
                        conflictReasons.add("PRIMARY_LEDGER_MISSING_OR_UNVERIFIED");
                    } else {
                        var lr = psRows.getFirst();
                        String storedLedDigest = Objects.toString(lr.get("result_digest"), "");
                        String rawPayload = Objects.toString(lr.get("rp"), "");
                        String recomputed = "";
                        try {
                            Object parsedObj = CANONICAL_MAPPER.readValue(rawPayload, Object.class);
                            recomputed = sha256("TOOL_RES_V2", toCanonicalJson(parsedObj));
                        } catch (Exception ignored) {}
                        if (!primResDigest.equals(storedLedDigest) || !primResDigest.equals(recomputed)) {
                            validityState = "INTEGRITY_ERROR";
                            proofScope = "NONE";
                            conflictReasons.add("PRIMARY_LEDGER_DIGEST_MISMATCH");
                        } else {
                            JsonNode pn = parseJson(rawPayload);
                            String evalSt = pn.path("evalStatus").asText("");
                            long irVer = pn.path("irVersion").asLong(-1L);
                            String irDig = pn.path("irDigest").asText("");
                            String pScope = pn.path("proofScope").asText("NONE");
                            boolean irOk = verifiedCkpt.constraintSet() != null
                                && irVer == verifiedCkpt.constraintSet().version()
                                && irDig.equals(verifiedCkpt.constraintSet().canonicalDigest());
                            if (!"PROVEN_INFEASIBLE".equals(evalSt) || !irOk || pScope.isBlank() || "NONE".equals(pScope)) {
                                validityState = "INTEGRITY_ERROR";
                                proofScope = "NONE";
                                conflictReasons.add("PROVEN_INFEASIBLE_PAYLOAD_INVALID");
                            } else {
                                proofScope = pScope;
                            }
                        }
                    }
                }
            }

            if (phase == Phase.TRIAL_READY && verifiedCkpt != null) {
                String primOpKey = verifiedCkpt.primaryOperationKey();
                String primResDigest = verifiedCkpt.primaryResultDigest();
                if (primOpKey == null || primResDigest == null) {
                    validityState = "RESULT_UNAVAILABLE";
                    conflictReasons.add("MISSING_PRIMARY_LEDGER_REF");
                } else {
                    var ledRows = jdbc.queryForList("""
                        SELECT status, context_digest, result_digest, result_payload::text AS rp
                        FROM agent_tool_execution
                        WHERE tenant_id = ? AND run_id = ? AND operation_key = ?
                        """, tenantId, runId, primOpKey);
                    if (ledRows.isEmpty() || !"VERIFIED".equals(ledRows.getFirst().get("status"))) {
                        validityState = "INTEGRITY_ERROR";
                        conflictReasons.add("PRIMARY_LEDGER_MISSING_OR_UNVERIFIED");
                    } else {
                        var lr = ledRows.getFirst();
                        String storedLedDigest = Objects.toString(lr.get("result_digest"), "");
                        String rawPayload = Objects.toString(lr.get("rp"), "");
                        // Recompute canonical digest from persisted payload & compare with BOTH ledger and checkpoint!
                        String recomputed = "";
                        try {
                            Object parsedObj = CANONICAL_MAPPER.readValue(rawPayload, Object.class);
                            recomputed = sha256("TOOL_RES_V2", toCanonicalJson(parsedObj));
                        } catch (Exception ignored) {}
                        if (!primResDigest.equals(storedLedDigest) || !primResDigest.equals(recomputed)) {
                            validityState = "INTEGRITY_ERROR";
                            conflictReasons.add("PRIMARY_LEDGER_DIGEST_MISMATCH");
                        } else {
                            JsonNode payloadNode = parseJson(rawPayload);
                            solverEngine = payloadNode.path("engine").asText("NONE");
                            proofScope = payloadNode.path("proofScope").asText("NONE");
                            String storedFacts = Objects.toString(lr.get("context_digest"), "");
                            String factsVersion = payloadNode.path("factsVersion").asText("");
                            Instant[] win = readCheckpointWindow(tenantId, runId, ckptSeq);
                            // Check order revision & booking eligibility (no active hold/appointment)
                            boolean orderBooked = Boolean.TRUE.equals(jdbc.queryForObject("""
                                SELECT EXISTS(SELECT 1 FROM appointment WHERE tenant_id=? AND order_id=? AND status <> 'CANCELLED')
                                    OR EXISTS(SELECT 1 FROM booking_hold WHERE tenant_id=? AND order_id=? AND state = 'HELD')
                                """, Boolean.class, tenantId, orderId, tenantId, orderId));
                            if (storedFacts.isBlank() || !"FACTS_V3".equals(factsVersion) || win == null) {
                                // D-M08-06 §2.1: Legacy FACTS_V2 or missing window cannot be used for online VALID view!
                                validityState = "RESULT_UNAVAILABLE";
                                conflictReasons.add("MISSING_FACTS_V3_OR_WINDOW");
                            } else if (liveRev != storedRev || orderBooked) {
                                validityState = "STALE";
                                conflictReasons.add("FACTS_CHANGED_RE_EVALUATE");
                            } else {
                                // D-M08-06 §2.1: Compute live FACTS_V3 on the EXACT SAME RR READ ONLY connection!
                                boolean factsMatched = false;
                                try {
                                    java.sql.Connection curConn = org.springframework.jdbc.datasource.DataSourceUtils.getConnection(jdbc.getDataSource());
                                    String liveFacts = negotiation.readCurrentFactsDigestInTx(
                                        curConn, tenantId, (UUID) r.get("patient_id"), orderId, storedRev, win[0], win[1]);
                                    if (storedFacts.equals(liveFacts)) {
                                        factsMatched = true;
                                    } else {
                                        validityState = "STALE";
                                        conflictReasons.add("FACTS_CHANGED_RE_EVALUATE");
                                    }
                                } catch (NegotiationException staleOrRevoked) {
                                    validityState = "STALE";
                                    conflictReasons.add("FACTS_CHANGED:" + staleOrRevoked.code());
                                }
                                if (factsMatched) {
                                    // Build structured per-item SafeCandidateSummary from verified ledger witnesses!
                                    JsonNode wits = payloadNode.path("witnesses");
                                    int rank = 1;
                                    if (wits.isArray()) {
                                        for (JsonNode w : wits) {
                                            String eng = w.path("engine").asText(solverEngine);
                                            String br = w.path("branchId").asText(Objects.toString(verifiedCkpt.selectedBranchId(), "primary"));
                                            String zid = w.path("zoneId").asText("");
                                            Instant evalAt = w.has("evaluatedAt") ? Instant.parse(w.path("evaluatedAt").asText()) : updatedAt;
                                            String fd = w.path("factsDigest").asText(storedFacts);
                                            String cAlias = w.path("candidateAlias").asText("cand-" + rank);
                                            List<SafeCandidateItemView> itemList = new ArrayList<>();
                                            if (w.path("items").isArray()) {
                                                for (JsonNode iv : w.path("items")) {
                                                    itemList.add(new SafeCandidateItemView(
                                                        iv.path("itemAlias").asText(""),
                                                        iv.path("itemName").asText(""),
                                                        iv.path("serviceStart").asText(""),
                                                        iv.path("serviceEnd").asText(""),
                                                        jsonArrayToStrings(iv.path("equipmentNames")),
                                                        jsonArrayToStrings(iv.path("roomNames")),
                                                        jsonArrayToStrings(iv.path("staffNames")),
                                                        iv.path("substitutionNote").asText("")));
                                                }
                                            }
                                            Map<String, Boolean> prefHits = new LinkedHashMap<>();
                                            if (w.path("softPreferenceHits").isObject()) {
                                                w.path("softPreferenceHits").fields().forEachRemaining(e -> prefHits.put(e.getKey(), e.getValue().asBoolean()));
                                            }
                                            String summ = w.path("summary").asText("试算方案 #" + rank + "（" + eng + "，仅试算未占用号源）");
                                            candidates.add(new SafeCandidateSummary(
                                                rank++, cAlias, summ, true, eng, br, zid, evalAt, fd, itemList, prefHits));
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            // D-M08-07 r1 §2.2 / D-M08-08 §1.1-1.2: Offline service-desk guidance ONLY for verified terminal non-success outcomes.
            if (phase.isTerminal() && !"INTEGRITY_ERROR".equals(validityState) && !"RESULT_UNAVAILABLE".equals(validityState)) {
                String assistReason = (outcomeCode != null && !outcomeCode.isBlank()) ? outcomeCode : phase.name();
                if (phase == Phase.PROVEN_INFEASIBLE) {
                    String scopeLabel = (proofScope == null || proofScope.isBlank()) ? "NONE" : proofScope;
                    assistance = new SafeAssistanceGuidance(
                        "OFFLINE_SERVICE_DESK",
                        "当前证明范围（" + scopeLabel + "）内未找到满足全部条件的可用组合；请携本人检查任务单前往本机构预约服务台，请工作人员核对可用时段。",
                        orderId, Long.toString(storedRev), assistReason, scopeLabel);
                } else if (phase == Phase.UNKNOWN || phase == Phase.STOP_NO_PROGRESS || phase == Phase.BUDGET_EXCEEDED) {
                    assistance = new SafeAssistanceGuidance(
                        "OFFLINE_SERVICE_DESK",
                        "本次试算因超时、预算上限或无进展提前结束，不代表无可用号源；请携本人检查任务单前往本机构预约服务台，请工作人员核对可用时段。",
                        orderId, Long.toString(storedRev), assistReason,
                        (proofScope == null || proofScope.isBlank()) ? "NONE" : proofScope);
                }
            }

            // D-M08-07 r1 §3.2: Read-time-only display ordering hint on the SAME RR READ ONLY connection.
            // NEVER written to IR, checkpoint, ledger, budget, facts digest, event history, or formal plan.
            if (preferenceService != null) {
                java.sql.Connection curConn = org.springframework.jdbc.datasource.DataSourceUtils.getConnection(jdbc.getDataSource());
                var pref = preferenceService.readPreferenceInTx(curConn, tenantId, (UUID) r.get("patient_id"));
                List<String> orderedAliases = List.of();
                if (pref.state() == PatientTimePreferenceService.PreferenceState.ACTIVE
                    && pref.value() != null
                    && "VALID".equals(validityState)
                    && !candidates.isEmpty()
                    && safePend == null
                    && clarifications.isEmpty()
                    && conflictReasons.isEmpty()
                    && verifiedCkpt != null
                    && !isPreferenceOverriddenByConstraints(verifiedCkpt.constraintSet())) {
                    RankingResult rr = rankSafeCandidates(candidates, pref.value());
                    if (rr.reordered()) {
                        orderedAliases = rr.suggestedOrder();
                    }
                }
                preferenceHint = new SafePreferenceHint(Long.toString(pref.version()), orderedAliases);
            }
        }
        return new SafeRunSnapshot(
            runId, sessionId, orderId, Long.toString(storedRev),
            phase.name(), resumeFrom, validityState, solverEngine, proofScope,
            Long.toString(runVer), Long.toString(headSeq), Long.toString(ckptSeq),
            phase.isTerminal(), liveRev != storedRev || "STALE".equals(validityState),
            outcomeCode, safeBudget, safePend,
            candidates, clarifications, conflictReasons,
            AgentEventStreamModel.TRIAL_ONLY_NOTICE, updatedAt,
            assistance, preferenceHint);
    }

    private static boolean isPreferenceOverriddenByConstraints(ConstraintSet cs) {
        if (cs == null) return true;
        if (cs.orderedAlternatives() != null && cs.orderedAlternatives().size() > 1) return true;
        if (cs.pending() != null && !cs.pending().isEmpty()) return true;
        if (cs.constraints() == null) return true;
        for (ConstraintEntry entry : cs.constraints()) {
            if (entry == null || entry.status() != Status.ACTIVE) continue;
            if (entry.source() == Source.SYSTEM_LOCKED) continue;
            if (entry.strength() != Strength.HARD) return true;
            switch (entry.type()) {
                case ALLOWED_WINDOWS, LATEST_FINISH, EARLIEST_START, SAME_DAY, ALLOW_CROSS_DAY,
                     PREFERRED_WINDOWS, PREFERRED_EQUIPMENT, PREFERRED_STAFF -> {
                    return true;
                }
                default -> { /* hard device/staff constraints do not override time-of-day display hint */ }
            }
        }
        return false;
    }

    private static RankingResult rankSafeCandidates(List<SafeCandidateSummary> candidates, TimeOfDayPreference pref) {
        ZoneId commonZone = null;
        List<CandidateInput> inputs = new ArrayList<>(candidates.size());
        for (SafeCandidateSummary c : candidates) {
            if (c.zoneId() == null || c.zoneId().isBlank()) {
                return TimeOfDayPreferenceRanker.rank(List.of(), null, true, pref);
            }
            ZoneId z;
            try {
                z = ZoneId.of(c.zoneId());
            } catch (Exception ex) {
                return TimeOfDayPreferenceRanker.rank(List.of(), null, true, pref);
            }
            if (commonZone == null) commonZone = z;
            else if (!commonZone.equals(z)) {
                return TimeOfDayPreferenceRanker.rank(List.of(), null, true, pref);
            }
            List<Instant> starts = new ArrayList<>(c.items().size());
            for (SafeCandidateItemView iv : c.items()) {
                if (iv.serviceStart() == null || iv.serviceStart().isBlank()) {
                    return TimeOfDayPreferenceRanker.rank(List.of(), null, true, pref);
                }
                try {
                    starts.add(OffsetDateTime.parse(iv.serviceStart()).toInstant());
                } catch (Exception ex) {
                    try {
                        starts.add(Instant.parse(iv.serviceStart()));
                    } catch (Exception ex2) {
                        return TimeOfDayPreferenceRanker.rank(List.of(), null, true, pref);
                    }
                }
            }
            inputs.add(new CandidateInput(c.rank(), c.candidateAlias(), starts));
        }
        return TimeOfDayPreferenceRanker.rank(inputs, commonZone, false, pref);
    }

    private static List<String> jsonArrayToStrings(JsonNode arr) {
        if (arr == null || !arr.isArray()) return List.of();
        List<String> out = new ArrayList<>();
        for (JsonNode n : arr) out.add(n.asText());
        return out;
    }

    private static String buildSafeEventSummary(SafeEventKind kind, String outcomeRef) {
        return switch (kind) {
            case SNAPSHOT -> "已同步当前会话快照";
            case RESET -> "事件积压已通过最新快照同步";
            case REFRESH -> "快照较大，请通过详情接口刷新";
            case USER_INPUT -> "已接收患者协商输入";
            case DECISION -> "已记录患者条件确认结果";
            case PAUSED -> "会话已暂停";
            case RESUMED -> "会话已恢复";
            case WAITING_USER -> "等待患者进一步确认或补充条件";
            case TRIAL_READY -> "试算建议已就绪（仅试算，未占用号源）";
            case CANCELLED -> "会话已取消";
            case FAILED -> "会话执行终止";
            case EXPIRED -> "等待确认已超时";
            case PROGRESS -> "正在处理只读协商步骤";
        };
    }

    /**
     * D-M08-05 r2 §9.1: Background worker entry point using strictly scoped {@link IdentityService.LeasedReadOnlyRef}.
     * ZERO {@code auth_session.token_hash} lookup and ZERO {@link Actor} construction!
     */
    public StepOutcome executeClaimedJobByOriginSession(
        ClaimedJob job, Instant envStart, Instant envEnd, RoutingMode routingMode, CpSatDelegate cpSat,
        Duration waitingTtl
    ) {
        return executeClaimedJobByOriginSession(job, envStart, envEnd, routingMode, cpSat, waitingTtl, StepFaultHook.NOOP);
    }

    public StepOutcome executeClaimedJobByOriginSession(
        ClaimedJob job, Instant envStart, Instant envEnd, RoutingMode routingMode, CpSatDelegate cpSat,
        Duration waitingTtl, StepFaultHook hook
    ) {
        var lease = new IdentityService.LeasedReadOnlyRef(job.tenantId(), job.runId(), job.owner(), job.fence());
        try(var trace=identity.observation().run(job.tenantId(),job.runId())){
            com.medslot.infrastructure.observation.Observation.emit(com.medslot.infrastructure.observation.Observation.Operation.AGENT,com.medslot.infrastructure.observation.Observation.Stage.START,com.medslot.infrastructure.observation.Observation.Outcome.OK,com.medslot.infrastructure.observation.Observation.Reason.NONE,System.nanoTime(),null);
            long began=System.nanoTime();
            try{
                var result=executeClaimedJobInternal(job,null,lease,defaultPyExe,defaultAgentDir,envStart,envEnd,routingMode,cpSat,waitingTtl,hook==null?StepFaultHook.NOOP:hook);
                com.medslot.infrastructure.observation.Observation.emit(com.medslot.infrastructure.observation.Observation.Operation.AGENT,com.medslot.infrastructure.observation.Observation.Stage.FINISH,result.committed()?com.medslot.infrastructure.observation.Observation.Outcome.OK:com.medslot.infrastructure.observation.Observation.Outcome.UNKNOWN,com.medslot.infrastructure.observation.Observation.Reason.NONE,began,null);
                return result;
            }catch(RuntimeException unknown){com.medslot.infrastructure.observation.Observation.emit(com.medslot.infrastructure.observation.Observation.Operation.AGENT,com.medslot.infrastructure.observation.Observation.Stage.RESULT,com.medslot.infrastructure.observation.Observation.Outcome.UNKNOWN,com.medslot.infrastructure.observation.Observation.Reason.UNAVAILABLE,began,null);throw unknown;}
        }
    }

    private RunView loadRunViewInTx(UUID tenantId, UUID runId) {
        var r = jdbc.queryForMap("""
            SELECT r.*, j.state AS job_state, j.fence, j.attempt,
                   (SELECT MAX(rv.revision) FROM exam_order_revision rv
                    WHERE rv.tenant_id = r.tenant_id AND rv.order_id = r.order_id) AS live_order_rev
            FROM agent_run r
            JOIN agent_run_job j ON j.tenant_id = r.tenant_id AND j.run_id = r.id
            WHERE r.tenant_id = ? AND r.id = ?
            """, tenantId, runId);
        UUID orderId = (UUID) r.get("order_id");
        long storedRev = ((Number) r.get("order_revision")).longValue();
        long liveRev = r.get("live_order_rev") == null ? storedRev : ((Number) r.get("live_order_rev")).longValue();
        String pendJson = jsonStr(r.get("pending_decision"));
        String pendActId = null, pendDigest = null;
        if (pendJson != null && !pendJson.isBlank()) {
            JsonNode pn = parseJson(pendJson);
            pendActId = pn.path("pendingActionId").asText(null);
            pendDigest = pn.has("decisionDigest") ? pn.path("decisionDigest").asText(null) : pn.path("patchDigest").asText(null);
        }
        Phase rf = r.get("resume_from_phase") == null ? null : Phase.valueOf((String) r.get("resume_from_phase"));
        return new RunView(runId, (UUID) r.get("session_id"), orderId, storedRev,
            Phase.valueOf((String) r.get("phase")), rf,
            ((Number) r.get("run_version")).longValue(),
            ((Number) r.get("head_seq")).longValue(),
            ((Number) r.get("checkpoint_seq")).longValue(),
            (String) r.get("job_state"),
            ((Number) r.get("fence")).longValue(),
            ((Number) r.get("attempt")).intValue(),
            parseBudget(r.get("budget")),
            pendActId, pendDigest, liveRev != storedRev,
            (String) r.get("outcome_code"), ReadOnlyNegotiationService.TRIAL_ONLY_NOTICE);
    }

    private static TrustedContextKey contextKeyFromRun(UUID tenantId, Map<String, Object> r) {
        return new TrustedContextKey(tenantId, (UUID) r.get("principal_id"), (UUID) r.get("patient_id"),
            (UUID) r.get("session_id"), (UUID) r.get("id"));
    }

    private static Map<String, Object> encodeBudgetMap(RunBudget b) {
        Map<String, Object> m = new TreeMap<>();
        m.put("maxTurns", b.maxTurns());
        m.put("turnsUsed", b.turnsUsed());
        m.put("maxSolves", b.maxSolves());
        m.put("solvesUsed", b.solvesUsed());
        m.put("maxCpSat", b.maxCpSat());
        m.put("cpSatUsed", b.cpSatUsed());
        m.put("maxWhatIf", b.maxWhatIf());
        m.put("whatIfUsed", b.whatIfUsed());
        m.put("maxFrames", b.maxFrames());
        m.put("framesUsed", b.framesUsed());
        m.put("maxWallMs", b.maxWallMs());
        m.put("wallMsUsed", b.wallMsUsed());
        m.put("maxNoProgress", b.maxNoProgress());
        m.put("consecutiveNoProgress", b.consecutiveNoProgress());
        return m;
    }

    public static String agentRunReadyEventId(UUID tenantId, UUID runId, long seq) {
        return UUID.nameUUIDFromBytes(("AgentRunReady|" + tenantId + "|" + runId + "|" + seq).getBytes(StandardCharsets.UTF_8)).toString();
    }

    public static String agentRunReadyEnvelope(UUID tenantId, UUID runId, long seq, Instant occurredAt) {
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("eventId", agentRunReadyEventId(tenantId, runId, seq));
        env.put("eventType", "AgentRunReady");
        env.put("schemaVersion", 1);
        env.put("tenantId", tenantId.toString());
        env.put("aggregateType", "AgentRun");
        env.put("aggregateId", runId.toString());
        env.put("aggregateVersion", seq);
        env.put("occurredAt", occurredAt.toString());
        env.put("payload", Map.of("runId", runId.toString(), "scheduleSeq", seq));
        return toCanonicalJson(env);
    }

    private static String computeEventDigest(String kind, String cmdId, String reqDigest, String canonicalPayload) {
        return sha256("EVT_V2", Objects.toString(kind, ""), Objects.toString(cmdId, ""),
            Objects.toString(reqDigest, ""), Objects.toString(canonicalPayload, "{}"));
    }

    private static void validateUtteranceLimits(String s) {
        if (s != null && s.codePointCount(0, s.length()) > ConstraintIr.MAX_INPUT_CODE_POINTS) {
            throw new RuntimeExceptionEx(400, "INPUT_TOO_LONG", "Input exceeds max code points");
        }
    }

    private static void checkCheckpointSize(String json) {
        if (json.getBytes(StandardCharsets.UTF_8).length > AgentRunStateMachine.MAX_CHECKPOINT_BYTES) {
            throw new RuntimeExceptionEx(409, "CHECKPOINT_OVERSIZE", "Checkpoint exceeds 256 KiB limit");
        }
    }

    private Instant dbNow() {
        return jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
    }

    private static Instant ts(Object o) {
        if (o == null) return null;
        if (o instanceof OffsetDateTime odt) return odt.toInstant();
        if (o instanceof Timestamp t) return t.toInstant();
        return Instant.parse(o.toString());
    }

    private static void requireCommandId(String cmdId) {
        if (cmdId == null || cmdId.isBlank() || cmdId.length() > 128) {
            throw new RuntimeExceptionEx(400, "INVALID_COMMAND_ID", "commandId required (1..128 chars)");
        }
    }

    private static String jsonStr(Object o) { return o == null ? null : o.toString(); }

    private static RunBudget parseBudget(Object jsonObj) {
        String raw = jsonStr(jsonObj);
        if (raw == null || raw.isBlank()) return RunBudget.defaults();
        try {
            JsonNode n = CANONICAL_MAPPER.readTree(raw);
            return new RunBudget(
                n.path("maxTurns").asInt(6), n.path("turnsUsed").asInt(0),
                n.path("maxSolves").asInt(12), n.path("solvesUsed").asInt(0),
                n.path("maxCpSat").asInt(2), n.path("cpSatUsed").asInt(0),
                n.path("maxWhatIf").asInt(3), n.path("whatIfUsed").asInt(0),
                n.path("maxFrames").asInt(24), n.path("framesUsed").asInt(0),
                n.path("maxWallMs").asLong(8_000L), n.path("wallMsUsed").asLong(0L),
                n.path("maxNoProgress").asInt(2), n.path("consecutiveNoProgress").asInt(0));
        } catch (Exception e) {
            throw new RuntimeExceptionEx(409, "CHECKPOINT_CORRUPTED", "Malformed budget JSON");
        }
    }

    private static JsonNode parseJson(String json) {
        try { return CANONICAL_MAPPER.readTree(json); }
        catch (Exception e) { throw new RuntimeExceptionEx(409, "CHECKPOINT_CORRUPTED", "Malformed JSON"); }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseMap(String json) {
        try { return CANONICAL_MAPPER.readValue(json, Map.class); }
        catch (Exception e) { throw new RuntimeExceptionEx(409, "CHECKPOINT_CORRUPTED", "Malformed map JSON"); }
    }

    private static List<String> toStringList(List<Object> raw) {
        if (raw == null) return List.of();
        return raw.stream().map(Object::toString).toList();
    }

    private static String toCanonicalJson(Object obj) {
        try { return CANONICAL_MAPPER.writeValueAsString(obj); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static String sha256(String... parts) {
        ConstraintIr.CanonicalEncoder enc = new ConstraintIr.CanonicalEncoder();
        for (String p : parts) enc.str(p);
        return enc.sha256Hex();
    }

    private static Path autoDetectAgentDir() {
        Path p = Path.of("").toAbsolutePath();
        for (int i = 0; i < 6 && p != null; i++) {
            Path cand = p.resolve("agent");
            if (Files.isDirectory(cand) && Files.isDirectory(cand.resolve("medslot_agent"))) return cand;
            p = p.getParent();
        }
        return null;
    }

    private static Path autoDetectPython(Path agentDir) {
        String envPy = System.getenv("MEDSLOT_PYTHON_EXE");
        if (envPy != null && !envPy.isBlank()) return Path.of(envPy);
        boolean isWin = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        if (isWin) {
            Path winVenv = agentDir.resolve(".venv").resolve("Scripts").resolve("python.exe");
            if (Files.exists(winVenv)) return winVenv;
        }
        Path linVenv = agentDir.resolve(".venv").resolve("bin").resolve("python");
        if (Files.exists(linVenv)) return linVenv;
        return Path.of("python3");
    }
}
