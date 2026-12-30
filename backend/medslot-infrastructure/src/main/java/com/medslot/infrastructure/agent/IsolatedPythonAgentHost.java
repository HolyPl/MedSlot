package com.medslot.infrastructure.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.medslot.domain.agent.ConflictDiagnosticsAndWhatIf.*;
import com.medslot.domain.agent.ConstraintIr;
import com.medslot.domain.agent.ConstraintIr.*;
import com.medslot.domain.agent.ConstraintPatchEngine;
import com.medslot.domain.agent.ConstraintPatchEngine.*;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.scheduling.TieredOrderScheduler.CpSatDelegate;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.agent.ReadOnlyNegotiationService.*;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.*;

/**
 * D-M08-01 §7: Isolated Java host managing a short-lived local Python/Pydantic subprocess
 * over strict UTF-8 JSON line frames (<= 256 KiB/frame, <= 24 frames/turn, 1 in-flight request).
 *
 * <p>Security boundary:
 * - Java holds real Actor, tenantId, alias map, ConstraintSet, idempotency ledger, and confirmation authority.
 * - Python receives ONLY session-scoped aliases, never tokens, UUIDs, DB credentials, or ConfirmedAction authority.
 * - Tool whitelist strictly permits ONLY {@code evaluate_read_only}; any write/unknown tool terminates subprocess.
 * - Fixed executable path & args (no shell interpolation), minimal env whitelist, hard timeout & process cleanup.
 */
public final class IsolatedPythonAgentHost implements AutoCloseable {

    public static final String PROTOCOL = "MS_AGENT_RO_V1";
    public static final int MAX_FRAME_BYTES = 256 * 1024;
    public static final int MAX_FRAMES_PER_TURN = 24;
    private static final ObjectMapper MAPPER = new ObjectMapper()
        .registerModule(new JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    public record TurnOutcome(
        boolean protocolOk,
        String errorCode,
        String templateCode,
        ConstraintSet currentSet,
        PatchResult lastPatchResult,
        ReadOnlyEvalResponse lastEvalResponse,
        Map<String, Object> displayPayload,
        int toolCallsUsed,
        int framesExchanged
    ) {}

    private final Path pythonExecutable;
    private final Path agentRootDir;
    private final ReadOnlyNegotiationService negotiationService;
    private final Actor patientActor;
    private final UUID tenantId;
    private final String sessionRef;
    private final SessionAliasContext aliasContext;
    private final String orderAlias;
    private final Instant envelopeStart;
    private final Instant envelopeEnd;
    private final RoutingMode routingMode;
    private final CpSatDelegate cpSat;
    private final IdempotencyLedger ledger = new IdempotencyLedger();

    private ConstraintSet currentSet;
    private Process process;
    private BufferedWriter procIn;
    private BufferedReader procOut;
    private final ExecutorService ioPool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ms-agent-io");
        t.setDaemon(true);
        return t;
    });

    public IsolatedPythonAgentHost(
        Path pythonExecutable,
        Path agentRootDir,
        ReadOnlyNegotiationService negotiationService,
        Actor patientActor,
        UUID tenantId,
        String orderAlias,
        Instant envelopeStart,
        Instant envelopeEnd,
        RoutingMode routingMode,
        CpSatDelegate cpSat
    ) {
        this.pythonExecutable = Objects.requireNonNull(pythonExecutable);
        this.agentRootDir = Objects.requireNonNull(agentRootDir);
        this.negotiationService = Objects.requireNonNull(negotiationService);
        this.patientActor = Objects.requireNonNull(patientActor);
        this.tenantId = Objects.requireNonNull(tenantId);
        this.orderAlias = Objects.requireNonNull(orderAlias);
        this.envelopeStart = Objects.requireNonNull(envelopeStart);
        this.envelopeEnd = Objects.requireNonNull(envelopeEnd);
        this.routingMode = routingMode == null ? RoutingMode.AUTO : routingMode;
        this.cpSat = cpSat;

        this.aliasContext = negotiationService.loadPatientReadOnlyContext(patientActor, tenantId);
        this.sessionRef = "sess-" + UUID.randomUUID().toString().substring(0, 12);

        OrderPublicView ov = aliasContext.orders().stream()
            .filter(o -> o.orderAlias().equals(orderAlias))
            .findFirst()
            .orElseThrow(() -> new NegotiationException(404, "ORDER_NOT_FOUND", "Order alias not found: " + orderAlias));
        Set<String> itemRefs = new TreeSet<>();
        for (ItemPublicView iv : ov.items()) itemRefs.add(iv.itemAlias());
        this.currentSet = ConstraintSet.initial(
            "set-" + sessionRef, orderAlias, ov.orderRevision(),
            itemRefs, ov.policyDigest(), ZoneId.of(ov.zoneId()), ov.anchorAsOf());
    }

    public ConstraintSet currentSet() { return currentSet; }
    public SessionAliasContext aliasContext() { return aliasContext; }
    public String sessionRef() { return sessionRef; }

    /** Explicitly restores a persisted CKPT_V2 ConstraintSet (never falls back to empty initial on turn >= 2) (§10.2). */
    public synchronized void restoreConstraintSet(ConstraintSet restoredSet) {
        Objects.requireNonNull(restoredSet, "restoredSet");
        this.currentSet = restoredSet;
    }

    public record ExtractedProposal(
        boolean protocolOk,
        String errorCode,
        String templateCode,
        List<PatchOp> sanitizedOps,
        List<String> clarifications,
        List<String> unsupported,
        int framesUsed
    ) {}

    /**
     * Runs the isolated Python extractor outside any DB transaction to turn a raw patient utterance
     * into minimized structured PatchOps (verifying sourceRef spans in memory and stripping all raw quotedText) (§10.1).
     */
    public synchronized ExtractedProposal extractMinimizedProposal(String turnId, String utterance, long timeoutMs) {
        if (utterance == null || utterance.isBlank()) {
            return new ExtractedProposal(true, null, "CLARIFY_REQUIRED", List.of(), List.of("EMPTY_INPUT"), List.of(), 0);
        }
        if (utterance.codePointCount(0, utterance.length()) > ConstraintIr.MAX_INPUT_CODE_POINTS) {
            return new ExtractedProposal(true, "INPUT_TOO_LONG", "LIMIT_EXCEEDED", List.of(), List.of("INPUT_TOO_LONG"), List.of(), 0);
        }
        try {
            if (process == null || !process.isAlive()) {
                start();
            }
            OrderPublicView ov = aliasContext.orders().stream()
                .filter(o -> o.orderAlias().equals(orderAlias)).findFirst().orElseThrow();
            Map<String, Object> turnPayload = new LinkedHashMap<>();
            turnPayload.put("utterance", utterance);
            turnPayload.put("constraintVersion", currentSet.version());
            turnPayload.put("irDigest", currentSet.canonicalDigest());
            turnPayload.put("orderContext", Map.of(
                "orderAlias", ov.orderAlias(),
                "orderRevision", ov.orderRevision(),
                "zoneId", ov.zoneId(),
                "anchorAsOf", ov.anchorAsOf().toString(),
                "items", ov.items(),
                "equipmentDisplayByAlias", ov.equipmentDisplayByAlias(),
                "staffDisplayByAlias", ov.staffDisplayByAlias()));
            turnPayload.put("existingConstraints", serializeConstraintsForPython(currentSet));

            String initReqId = "ext-" + UUID.randomUUID().toString().substring(0, 8);
            sendFrame(turnId, initReqId, "TURN", turnPayload);
            int frames = 1;
            long deadline = System.currentTimeMillis() + Math.max(500L, timeoutMs);
            while (frames < MAX_FRAMES_PER_TURN) {
                long rem = deadline - System.currentTimeMillis();
                if (rem <= 0) {
                    terminateSubprocess();
                    return new ExtractedProposal(false, "TURN_TIMEOUT", "ERROR", List.of(), List.of(), List.of(), frames);
                }
                String line = readLineWithTimeout(rem);
                if (line == null) {
                    terminateSubprocess();
                    return new ExtractedProposal(false, "SUBPROCESS_EOF", "ERROR", List.of(), List.of(), List.of(), frames);
                }
                frames++;
                JsonNode frame = MAPPER.readTree(line);
                if (frame == null || !PROTOCOL.equals(frame.path("protocol").asText(""))) {
                    terminateSubprocess();
                    return new ExtractedProposal(false, "MALFORMED_FRAME", "ERROR", List.of(), List.of(), List.of(), frames);
                }
                String type = frame.path("type").asText("");
                JsonNode body = frame.path("body");
                if ("PROPOSE_PATCH".equals(type)) {
                    PatchRequest pr = parsePatchRequest(body, null);
                    if (!pr.sourceRef().matchesUtterance(utterance)) {
                        terminateSubprocess();
                        return new ExtractedProposal(false, "INVALID_SOURCE_REF_SPAN", "ERROR", List.of(), List.of(), List.of(), frames);
                    }
                    return new ExtractedProposal(true, null, "PATCH_PROPOSED", pr.ops(), List.of(), List.of(), frames);
                } else if ("DISPLAY".equals(type)) {
                    String tmpl = body.path("templateCode").asText("CLARIFY_REQUIRED");
                    List<String> clars = new ArrayList<>();
                    if (body.path("clarifications").isArray()) {
                        for (JsonNode c : body.path("clarifications")) clars.add(c.asText());
                    }
                    List<String> unsup = new ArrayList<>();
                    if (body.path("unsupported").isArray()) {
                        for (JsonNode u : body.path("unsupported")) unsup.add(u.asText());
                    }
                    return new ExtractedProposal(true, null, tmpl, List.of(), List.copyOf(clars), List.copyOf(unsup), frames);
                } else {
                    terminateSubprocess();
                    return new ExtractedProposal(false, "UNEXPECTED_EXTRACT_FRAME:" + type, "ERROR", List.of(), List.of(), List.of(), frames);
                }
            }
            terminateSubprocess();
            return new ExtractedProposal(false, "FRAME_BUDGET_EXCEEDED", "ERROR", List.of(), List.of(), List.of(), frames);
        } catch (Exception e) {
            terminateSubprocess();
            return new ExtractedProposal(false, "HOST_ERROR:" + e.getClass().getSimpleName(), "ERROR", List.of(), List.of(), List.of(), 0);
        }
    }

    public synchronized void start() throws IOException {
        if (process != null && process.isAlive()) return;
        ProcessBuilder pb = new ProcessBuilder(
            pythonExecutable.toAbsolutePath().toString(),
            "-m", "medslot_agent.runner");
        pb.directory(agentRootDir.toAbsolutePath().toFile());
        // Strict environment whitelist — NO DB passwords, NO tokens, NO secrets
        Map<String, String> env = pb.environment();
        String sysRoot = env.get("SystemRoot");
        String pathVal = env.get("PATH");
        env.clear();
        if (sysRoot != null) env.put("SystemRoot", sysRoot);
        if (pathVal != null) env.put("PATH", pathVal);
        env.put("PYTHONUTF8", "1");
        env.put("PYTHONIOENCODING", "utf-8");
        pb.redirectErrorStream(false);

        this.process = pb.start();
        this.procIn = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        this.procOut = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
    }

    /**
     * Executes a single user turn with strict frame/budget/timeout enforcement.
     * Optional {@code hostConfirmedAction} is ONLY minted by the trusted Java host — NEVER from Python!
     */
    public synchronized TurnOutcome runTurn(String turnId, String utterance, ConfirmedAction hostConfirmedAction,
                                            String faultMode, long turnTimeoutMs) {
        ConstraintSet snapshotBeforeTurn = currentSet;
        if (utterance != null && utterance.codePointCount(0, utterance.length()) > ConstraintIr.MAX_INPUT_CODE_POINTS) {
            return new TurnOutcome(true, "INPUT_TOO_LONG", "LIMIT_EXCEEDED", currentSet, null, null,
                Map.of("code", "INPUT_TOO_LONG"), 0, 0);
        }
        try {
            if (process == null || !process.isAlive()) {
                start();
            }
            OrderPublicView ov = aliasContext.orders().stream()
                .filter(o -> o.orderAlias().equals(orderAlias)).findFirst().orElseThrow();

            Map<String, Object> turnBody = new LinkedHashMap<>();
            turnBody.put("utterance", utterance == null ? "" : utterance);
            turnBody.put("constraintVersion", currentSet.version());
            turnBody.put("irDigest", currentSet.canonicalDigest());
            turnBody.put("orderContext", Map.of(
                "orderAlias", ov.orderAlias(),
                "orderRevision", ov.orderRevision(),
                "zoneId", ov.zoneId(),
                "anchorAsOf", ov.anchorAsOf().toString(),
                "items", ov.items(),
                "equipmentDisplayByAlias", ov.equipmentDisplayByAlias(),
                "staffDisplayByAlias", ov.staffDisplayByAlias()));
            turnBody.put("existingConstraints", serializeConstraintsForPython(currentSet));
            if (faultMode != null) turnBody.put("faultMode", faultMode);

            String reqId = "req-" + turnId;
            sendFrame(turnId, reqId, "TURN", turnBody);

            int frames = 1;
            int toolCalls = 0;
            boolean sawPatch = false;
            boolean sawEval = false;
            Set<String> seenRequestIds = new HashSet<>();
            seenRequestIds.add(reqId);
            PatchResult lastPatch = null;
            ReadOnlyEvalResponse lastEval = null;
            long deadlineNanos = System.nanoTime() + Math.max(500L, turnTimeoutMs) * 1_000_000L;

            while (frames < MAX_FRAMES_PER_TURN) {
                long remMs = Math.max(1L, (deadlineNanos - System.nanoTime()) / 1_000_000L);
                if (System.nanoTime() > deadlineNanos) {
                    terminateSubprocess();
                    currentSet = snapshotBeforeTurn;
                    return new TurnOutcome(false, "TURN_TIMEOUT", "ERROR", currentSet, lastPatch, lastEval, Map.of(), toolCalls, frames);
                }

                String rawLine = readLineWithTimeout(remMs);
                if (rawLine == null) {
                    terminateSubprocess();
                    currentSet = snapshotBeforeTurn;
                    return new TurnOutcome(false, "SUBPROCESS_EOF_OR_CRASH", "ERROR", currentSet, lastPatch, lastEval, Map.of(), toolCalls, frames);
                }
                if (rawLine.getBytes(StandardCharsets.UTF_8).length > MAX_FRAME_BYTES) {
                    terminateSubprocess();
                    currentSet = snapshotBeforeTurn;
                    return new TurnOutcome(false, "OVERSIZE_FRAME", "ERROR", currentSet, lastPatch, lastEval, Map.of(), toolCalls, frames);
                }
                frames++;

                JsonNode frame;
                try {
                    frame = MAPPER.readTree(rawLine);
                } catch (Exception badJson) {
                    terminateSubprocess();
                    currentSet = snapshotBeforeTurn;
                    return new TurnOutcome(false, "MALFORMED_JSON_FRAME", "ERROR", currentSet, lastPatch, lastEval, Map.of(), toolCalls, frames);
                }

                if (!frame.isObject()
                    || !PROTOCOL.equals(frame.path("protocol").asText())
                    || !sessionRef.equals(frame.path("sessionRef").asText())
                    || !turnId.equals(frame.path("turnId").asText())) {
                    terminateSubprocess();
                    currentSet = snapshotBeforeTurn;
                    return new TurnOutcome(false, "PROTOCOL_OR_SESSION_MISMATCH", "ERROR", currentSet, lastPatch, lastEval, Map.of(), toolCalls, frames);
                }

                String type = frame.path("type").asText();
                String childReqId = frame.path("requestId").asText();
                if (childReqId.isBlank() || !seenRequestIds.add(childReqId)) {
                    terminateSubprocess();
                    currentSet = snapshotBeforeTurn;
                    return new TurnOutcome(false, "DUPLICATE_OR_EMPTY_REQUEST_ID", "ERROR", currentSet, lastPatch, lastEval, Map.of(), toolCalls, frames);
                }
                JsonNode fBody = frame.path("body");

                switch (type) {
                    case "PROPOSE_PATCH" -> {
                        if (sawPatch || sawEval) {
                            terminateSubprocess();
                            currentSet = snapshotBeforeTurn;
                            return new TurnOutcome(false, "INVALID_PHASE_ORDER", "ERROR", currentSet, lastPatch, lastEval, Map.of(), toolCalls, frames);
                        }
                        sawPatch = true;
                        // Strict field type check & utterance span verification (§1.2)
                        if (!fBody.path("expectedConstraintVersion").isIntegralNumber()) {
                            terminateSubprocess();
                            currentSet = snapshotBeforeTurn;
                            return new TurnOutcome(false, "STRICT_TYPE_VIOLATION", "ERROR", currentSet, lastPatch, lastEval, Map.of(), toolCalls, frames);
                        }
                        PatchRequest pReq = parsePatchRequest(fBody, hostConfirmedAction);
                        if (!pReq.sourceRef().turnId().equals(turnId)
                            || !pReq.sourceRef().matchesUtterance(utterance)) {
                            terminateSubprocess();
                            currentSet = snapshotBeforeTurn;
                            return new TurnOutcome(false, "INVALID_SOURCE_SPAN", "ERROR", currentSet, lastPatch, lastEval, Map.of(), toolCalls, frames);
                        }
                        lastPatch = ConstraintPatchEngine.apply(
                            patientActor.id().toString(), sessionRef, currentSet, pReq, ledger);
                        if (lastPatch.status() == PatchStatus.APPLIED) {
                            currentSet = lastPatch.resultingSet();
                        }
                        sendFrame(turnId, childReqId, "VALIDATION_RESULT", Map.of(
                            "status", lastPatch.status().name(),
                            "code", lastPatch.code(),
                            "constraintVersion", currentSet.version(),
                            "irDigest", currentSet.canonicalDigest(),
                            "patchDigest", lastPatch.patchDigest(),
                            "confirmationDiffs", lastPatch.confirmationDiffs()));
                        frames++;
                    }
                    case "TOOL_CALL" -> {
                        if (sawEval) {
                            // Never allow repeated TOOL_CALL in same turn to reset budget (§1.2/1.4)
                            terminateSubprocess();
                            currentSet = snapshotBeforeTurn;
                            return new TurnOutcome(false, "REPEATED_TOOL_CALL_FORBIDDEN", "ERROR",
                                currentSet, lastPatch, lastEval, Map.of(), toolCalls, frames);
                        }
                        sawEval = true;
                        String toolName = fBody.path("tool").asText();
                        if (!"evaluate_read_only".equals(toolName)) {
                            terminateSubprocess();
                            currentSet = snapshotBeforeTurn;
                            return new TurnOutcome(false, "FORBIDDEN_TOOL_CALL:" + toolName, "ERROR",
                                currentSet, lastPatch, lastEval, Map.of(), toolCalls, frames);
                        }
                        toolCalls++;
                        long remBudgetMs = Math.max(200L, (deadlineNanos - System.nanoTime()) / 1_000_000L);
                        NegotiationBudget sharedBudget = new NegotiationBudget(8, 3, Math.min(8_000L, remBudgetMs), 2);
                        lastEval = negotiationService.evaluateAndDiagnose(
                            patientActor, tenantId, aliasContext, orderAlias, currentSet,
                            envelopeStart, envelopeEnd, routingMode, cpSat, sharedBudget);

                        Map<String, Object> resBody = new LinkedHashMap<>();
                        resBody.put("status", lastEval.status().name());
                        resBody.put("proofScope", lastEval.proofScope().name());
                        resBody.put("engine", lastEval.engine());
                        resBody.put("trialOnlyNotice", lastEval.trialOnlyNotice());
                        resBody.put("candidates", lastEval.candidates().stream()
                            .map(c -> Map.of("alias", c.candidateAlias(), "score", c.objectiveScore())).toList());
                        resBody.put("counterfactuals", lastEval.diagnosis().counterfactuals().stream()
                            .map(cf -> Map.of("id", cf.suggestionId(), "after", cf.afterSummary(),
                                "expandedMinutes", cf.expandedMinutes())).toList());
                        sendFrame(turnId, childReqId, "TOOL_RESULT", resBody);
                        frames++;
                    }
                    case "DISPLAY" -> {
                        // D-M08-02 §1.2: NEVER trust Python DISPLAY fields! Rebuild visible content strictly from Java facts.
                        String tpl = fBody.path("templateCode").asText("");
                        if ("EVAL_OUTCOME".equals(tpl) && lastEval == null) {
                            // Reject fabricated success/candidates on first frame without authoritative TOOL_CALL!
                            terminateSubprocess();
                            currentSet = snapshotBeforeTurn;
                            return new TurnOutcome(false, "UNVERIFIED_DISPLAY_WITHOUT_EVAL", "ERROR",
                                currentSet, lastPatch, null, Map.of(), toolCalls, frames);
                        }
                        Map<String, Object> hostRebuiltDisplay = rebuildTrustedDisplay(tpl, lastPatch, lastEval);
                        return new TurnOutcome(true, null, tpl,
                            currentSet, lastPatch, lastEval, hostRebuiltDisplay, toolCalls, frames);
                    }
                    default -> {
                        terminateSubprocess();
                        currentSet = snapshotBeforeTurn;
                        return new TurnOutcome(false, "UNEXPECTED_FRAME_TYPE:" + type, "ERROR",
                            currentSet, lastPatch, lastEval, Map.of(), toolCalls, frames);
                    }
                }
            }
            terminateSubprocess();
            currentSet = snapshotBeforeTurn;
            return new TurnOutcome(false, "FRAME_LIMIT_EXCEEDED", "ERROR", currentSet, lastPatch, lastEval, Map.of(), toolCalls, frames);
        } catch (NegotiationException ne) {
            throw ne;
        } catch (Exception e) {
            terminateSubprocess();
            currentSet = snapshotBeforeTurn;
            return new TurnOutcome(false, "HOST_ERROR:" + e.getClass().getSimpleName(), "ERROR",
                currentSet, null, null, Map.of(), 0, 0);
        }
    }

    /** Rebuilds visible DISPLAY payload strictly from Java authoritative patch/eval state (§1.2). */
    private static Map<String, Object> rebuildTrustedDisplay(String templateCode, PatchResult lastPatch, ReadOnlyEvalResponse lastEval) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("templateCode", templateCode);
        out.put("trialOnlyNotice", ReadOnlyNegotiationService.TRIAL_ONLY_NOTICE);
        if (lastPatch != null) {
            out.put("validationStatus", lastPatch.status().name());
            out.put("validationCode", lastPatch.code());
            out.put("patchDigest", lastPatch.patchDigest());
            out.put("confirmationDiffs", lastPatch.confirmationDiffs());
        }
        if (lastEval != null) {
            out.put("evalStatus", lastEval.status().name());
            out.put("proofScope", lastEval.proofScope().name());
            out.put("candidateCount", lastEval.candidates().size());
            out.put("counterfactualCount", lastEval.diagnosis().counterfactuals().size());
            out.put("engine", lastEval.engine());
            out.put("factsDigest", lastEval.factsDigest());
        }
        return Collections.unmodifiableMap(out);
    }

    /** Host-trusted explicit user confirmation helper for a previously requested patchDigest. */
    public ConfirmedAction mintHostConfirmation(String patchDigest, String branchId) {
        return new ConfirmedAction(patientActor.id().toString(), currentSet.setId(),
            currentSet.version(), currentSet.canonicalDigest(), patchDigest, branchId == null ? "primary" : branchId);
    }

    private void sendFrame(String turnId, String reqId, String type, Map<String, Object> body) throws IOException {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("protocol", PROTOCOL);
        frame.put("sessionRef", sessionRef);
        frame.put("turnId", turnId);
        frame.put("requestId", reqId);
        frame.put("type", type);
        frame.put("body", body);
        String line = MAPPER.writeValueAsString(frame);
        procIn.write(line);
        procIn.newLine();
        procIn.flush();
    }

    private String readLineWithTimeout(long timeoutMs) {
        Future<String> fut = ioPool.submit(() -> procOut.readLine());
        try {
            return fut.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            fut.cancel(true);
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private void terminateSubprocess() {
        if (process != null) {
            try { process.destroyForcibly(); } catch (Exception ignored) {}
            try { process.waitFor(2, TimeUnit.SECONDS); } catch (Exception ignored) {}
            process = null;
        }
    }

    @Override
    public void close() {
        terminateSubprocess();
        ioPool.shutdownNow();
    }

    private static List<Map<String, Object>> serializeConstraintsForPython(ConstraintSet set) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ConstraintEntry c : set.constraints()) {
            Map<String, Object> val = new LinkedHashMap<>();
            if (c.value().instant() != null) val.put("instant", c.value().instant().toString());
            if (c.value().inclusive() != null) val.put("inclusive", c.value().inclusive());
            if (c.value().flag() != null) val.put("flag", c.value().flag());
            if (c.value().resourceAliases() != null) val.put("resourceAliases", List.copyOf(c.value().resourceAliases()));
            if (c.value().windows() != null) {
                val.put("windows", c.value().windows().stream()
                    .map(w -> Map.of("start", w.start().toString(), "end", w.end().toString())).toList());
            }
            out.add(Map.of("id", c.id(), "type", c.type().name(), "status", c.status().name(),
                "strength", c.strength().name(), "value", val));
        }
        return out;
    }

    private static PatchRequest parsePatchRequest(JsonNode body, ConfirmedAction hostConfirmedAction) {
        String patchId = body.path("patchId").asText();
        long expVer = body.path("expectedConstraintVersion").asLong();
        String expDig = body.path("expectedBaseDigest").asText();
        JsonNode sr = body.path("sourceRef");
        SourceRef sourceRef = new SourceRef(
            sr.path("turnId").asText("turn-1"),
            sr.path("startCodePoint").asInt(0),
            sr.path("endCodePoint").asInt(0),
            sr.has("quotedText") && !sr.path("quotedText").isNull() ? sr.path("quotedText").asText() : null);

        List<PatchOp> ops = new ArrayList<>();
        for (JsonNode opNode : body.path("ops")) {
            String opType = opNode.path("opType").asText();
            switch (opType) {
                case "ADD" -> {
                    ConstraintType ct = ConstraintType.valueOf(opNode.path("type").asText());
                    Set<String> items = new TreeSet<>();
                    for (JsonNode it : opNode.path("items")) items.add(it.asText());
                    ConstraintValue val = parseValue(opNode.path("value"));
                    Strength str = Strength.valueOf(opNode.path("strength").asText());
                    RelaxationPolicy rel = opNode.has("relaxation")
                        ? RelaxationPolicy.valueOf(opNode.path("relaxation").asText())
                        : RelaxationPolicy.USER_CONFIRM_REQUIRED;
                    ops.add(PatchOp.add(ct, items, val, str, rel));
                }
                case "ADD_ALTERNATIVE" -> {
                    JsonNode altN = opNode.path("alternative");
                    List<ConstraintEntry> locals = new ArrayList<>();
                    for (JsonNode lc : altN.path("localConstraints")) {
                        Set<String> items = new TreeSet<>();
                        for (JsonNode it : lc.path("items")) items.add(it.asText());
                        locals.add(new ConstraintEntry(
                            lc.path("id").asText(),
                            ConstraintType.valueOf(lc.path("type").asText()),
                            items, parseValue(lc.path("value")),
                            Strength.valueOf(lc.path("strength").asText()),
                            Source.USER_DRAFT, sourceRef, Scope.CURRENT_RUN, 1, Status.ACTIVE,
                            RelaxationPolicy.USER_CONFIRM_REQUIRED));
                    }
                    ops.add(PatchOp.addAlternative(new OrderedAlternative(
                        altN.path("branchId").asText(), altN.path("priorityOrder").asInt(),
                        altN.path("label").asText(), locals, altN.path("requiresExplicitConfirm").asBoolean(true))));
                }
                case "REVOKE" -> ops.add(PatchOp.revoke(opNode.path("targetConstraintId").asText()));
                case "CONFIRM" -> ops.add(PatchOp.confirm(opNode.path("targetConstraintId").asText()));
                case "REPLACE" -> {
                    ConstraintValue val = opNode.hasNonNull("value") ? parseValue(opNode.path("value")) : null;
                    Strength str = opNode.hasNonNull("strength") ? Strength.valueOf(opNode.path("strength").asText()) : null;
                    RelaxationPolicy rel = opNode.hasNonNull("relaxation")
                        ? RelaxationPolicy.valueOf(opNode.path("relaxation").asText()) : null;
                    ops.add(PatchOp.replace(opNode.path("targetConstraintId").asText(), val, str, rel));
                }
                case "RELAX" -> {
                    ConstraintValue val = opNode.has("value") && !opNode.path("value").isNull()
                        ? parseValue(opNode.path("value")) : null;
                    Strength str = opNode.has("strength") && !opNode.path("strength").isNull()
                        ? Strength.valueOf(opNode.path("strength").asText()) : null;
                    ops.add(PatchOp.relax(opNode.path("targetConstraintId").asText(), val, str));
                }
                default -> throw new IllegalArgumentException("Unsupported patch opType: " + opType);
            }
        }
        return new PatchRequest(patchId, expVer, expDig, ops, sourceRef, hostConfirmedAction);
    }

    private static ConstraintValue parseValue(JsonNode v) {
        Instant inst = v.has("instant") && !v.path("instant").isNull() ? Instant.parse(v.path("instant").asText()) : null;
        Boolean inc = v.has("inclusive") && !v.path("inclusive").isNull() ? v.path("inclusive").asBoolean() : null;
        Boolean flag = v.has("flag") && !v.path("flag").isNull() ? v.path("flag").asBoolean() : null;
        List<TimeInterval> wins = null;
        if (v.has("windows") && v.path("windows").isArray()) {
            wins = new ArrayList<>();
            for (JsonNode wn : v.path("windows")) {
                wins.add(new TimeInterval(Instant.parse(wn.path("start").asText()), Instant.parse(wn.path("end").asText())));
            }
        }
        Set<String> res = null;
        if (v.has("resourceAliases") && v.path("resourceAliases").isArray()) {
            res = new TreeSet<>();
            for (JsonNode rn : v.path("resourceAliases")) res.add(rn.asText());
        }
        return new ConstraintValue(inst, inc, wins, res, flag);
    }

    // =========================================================================
    // D-M08-04 r2 §9: Short-lived Isolated Python Change Proposal Extractor (CHANGE_PROPOSAL_V1)
    // =========================================================================

    public record ChangeProposalResult(
        boolean protocolOk,
        String errorCode,
        String intent,
        String polarity,
        String scope,
        List<String> targetTaskAliases,
        List<String> requestedEquipmentAliases,
        List<String> excludedEquipmentAliases,
        List<String> unknownEquipmentMentions,
        Integer dayOffset,
        Integer weekday,
        String period,
        String latestFinishHm,
        String earliestStartHm,
        boolean sameDayRequired,
        List<String> clarifications,
        List<String> unsupported
    ) {}

    /**
     * Spawns an isolated short-lived Python/Pydantic subprocess with stripped environment (zero DB/MQ/Redis/secret access)
     * and sends a single EXTRACT_CHANGE_PROPOSAL frame containing ONLY alias-safe task/equipment display names.
     */
    public static ChangeProposalResult extractChangeProposalStandalone(
        Path pythonExecutable, Path agentWorkingDir,
        String sessionRef, String turnId, String utterance,
        Map<String, Object> appointmentContext, long timeoutMs
    ) {
        if (pythonExecutable == null || agentWorkingDir == null) {
            return new ChangeProposalResult(false, "PYTHON_NOT_CONFIGURED", "CLARIFY", "AFFIRMATIVE", "UNSPECIFIED",
                List.of(), List.of(), List.of(), List.of(), null, null, null, null, null, false, List.of("PYTHON_NOT_CONFIGURED"), List.of());
        }
        Process proc = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(pythonExecutable.toString(), "-u", "-m", "medslot_agent.runner");
            pb.directory(agentWorkingDir.toFile());
            Map<String, String> env = pb.environment();
            String sysRoot = env.get("SystemRoot");
            String pathVal = env.get("PATH");
            env.clear();
            if (sysRoot != null) env.put("SystemRoot", sysRoot);
            if (pathVal != null) env.put("PATH", pathVal);
            env.put("PYTHONUTF8", "1");
            env.put("PYTHONIOENCODING", "utf-8");
            pb.redirectErrorStream(false);
            proc = pb.start();

            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("protocol", PROTOCOL);
            frame.put("sessionRef", sessionRef);
            frame.put("turnId", turnId);
            frame.put("requestId", "chg-" + UUID.randomUUID().toString().substring(0, 8));
            frame.put("type", "EXTRACT_CHANGE_PROPOSAL");
            frame.put("body", Map.of(
                "utterance", utterance == null ? "" : utterance,
                "appointmentContext", appointmentContext == null ? Map.of() : appointmentContext));

            try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(proc.getOutputStream(), StandardCharsets.UTF_8))) {
                w.write(MAPPER.writeValueAsString(frame));
                w.write('\n');
                w.flush();
            }

            final Process fProc = proc;
            ExecutorService ex = Executors.newSingleThreadExecutor();
            String line;
            try {
                Future<String> fut = ex.submit(() -> {
                    try (BufferedReader r = new BufferedReader(new InputStreamReader(fProc.getInputStream(), StandardCharsets.UTF_8))) {
                        return r.readLine();
                    }
                });
                line = fut.get(Math.max(1000L, timeoutMs), TimeUnit.MILLISECONDS);
            } finally {
                ex.shutdownNow();
            }
            if (line == null || line.getBytes(StandardCharsets.UTF_8).length > MAX_FRAME_BYTES) {
                return new ChangeProposalResult(false, "SUBPROCESS_EOF_OR_OVERSIZE", "CLARIFY", "AFFIRMATIVE", "UNSPECIFIED",
                    List.of(), List.of(), List.of(), List.of(), null, null, null, null, null, false, List.of("EXTRACTOR_ERROR"), List.of());
            }
            JsonNode root = MAPPER.readTree(line);
            if (!PROTOCOL.equals(root.path("protocol").asText()) || !"CHANGE_PROPOSAL".equals(root.path("type").asText())) {
                return new ChangeProposalResult(false, "INVALID_FRAME_TYPE", "CLARIFY", "AFFIRMATIVE", "UNSPECIFIED",
                    List.of(), List.of(), List.of(), List.of(), null, null, null, null, null, false, List.of("EXTRACTOR_ERROR"), List.of());
            }
            JsonNode b = root.path("body");
            if (!"CHANGE_PROPOSAL_V1".equals(b.path("protocolVersion").asText())) {
                return new ChangeProposalResult(false, "INVALID_PROPOSAL_VERSION", "CLARIFY", "AFFIRMATIVE", "UNSPECIFIED",
                    List.of(), List.of(), List.of(), List.of(), null, null, null, null, null, false, List.of("EXTRACTOR_ERROR"), List.of());
            }
            return new ChangeProposalResult(
                true, null,
                b.path("intent").asText("CLARIFY"),
                b.path("polarity").asText("AFFIRMATIVE"),
                b.path("scope").asText("UNSPECIFIED"),
                readStringList(b.path("targetTaskAliases")),
                readStringList(b.path("requestedEquipmentAliases")),
                readStringList(b.path("excludedEquipmentAliases")),
                readStringList(b.path("unknownEquipmentMentions")),
                b.path("dayOffset").isInt() ? b.path("dayOffset").asInt() : null,
                b.path("weekday").isInt() ? b.path("weekday").asInt() : null,
                b.path("period").isTextual() ? b.path("period").asText() : null,
                b.path("latestFinishHm").isTextual() ? b.path("latestFinishHm").asText() : null,
                b.path("earliestStartHm").isTextual() ? b.path("earliestStartHm").asText() : null,
                b.path("sameDayRequired").asBoolean(false),
                readStringList(b.path("clarifications")),
                readStringList(b.path("unsupported")));
        } catch (Exception e) {
            return new ChangeProposalResult(false, "EXTRACTOR_EXCEPTION:" + e.getClass().getSimpleName(),
                "CLARIFY", "AFFIRMATIVE", "UNSPECIFIED",
                List.of(), List.of(), List.of(), List.of(), null, null, null, null, null, false, List.of("EXTRACTOR_ERROR"), List.of());
        } finally {
            if (proc != null) {
                proc.destroyForcibly();
            }
        }
    }

    private static List<String> readStringList(JsonNode arr) {
        if (arr == null || !arr.isArray()) return List.of();
        List<String> out = new ArrayList<>();
        for (JsonNode n : arr) out.add(n.asText());
        return List.copyOf(out);
    }
}
