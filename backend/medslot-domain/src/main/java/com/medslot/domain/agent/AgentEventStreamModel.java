package com.medslot.domain.agent;

import com.medslot.domain.agent.AgentRunStateMachine.Phase;
import java.time.Instant;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * D-M08-05 r1 §2: Pure-Java whitelist projection, strict Last-Event-ID cursor parser,
 * bounded contiguous replay/reset planner, and privacy-safe SSE frame model.
 *
 * <p>Zero Spring / JDBC / HTTP dependencies. All sequence and version numbers are represented
 * as decimal strings in JSON projections to prevent IEEE-754 53-bit precision loss.
 */
public final class AgentEventStreamModel {

    public static final int MAX_REPLAY_GAP = 512;
    public static final int PAGE_LIMIT = 64;
    public static final int MAX_FRAME_BYTES = 65_536;
    public static final int MAX_PENDING_BYTES = 262_144;
    public static final String TRIAL_ONLY_NOTICE = "仅试算建议，未占用号源且未创建预约";

    private static final Pattern CURSOR_PATTERN = Pattern.compile(
        "^([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})/([1-9][0-9]{0,18})$");

    private static final Set<String> FORBIDDEN_KEYS = Set.of(
        "utterance", "rawutterance", "rawtext", "sessionhash", "token", "tokenhash",
        "sessionref", "originauthsessionref", "owner", "fence", "workerid",
        "inventory", "quota", "stacktrace", "sql", "prompt", "patchops", "password"
    );

    private AgentEventStreamModel() {}

    public static final class StreamProtocolException extends RuntimeException {
        private final int httpStatus;
        private final String code;

        public StreamProtocolException(int httpStatus, String code, String message) {
            super(message);
            this.httpStatus = httpStatus;
            this.code = code;
        }

        public int httpStatus() { return httpStatus; }
        public String code() { return code; }
    }

    public enum SafeEventKind {
        SNAPSHOT,
        RESET,
        REFRESH,
        PROGRESS,
        USER_INPUT,
        DECISION,
        PAUSED,
        RESUMED,
        WAITING_USER,
        TRIAL_READY,
        CANCELLED,
        FAILED,
        EXPIRED
    }

    public record Cursor(UUID runId, long seq) {
        public String format() {
            return runId + "/" + seq;
        }

        public static Cursor parse(String rawHeader, UUID expectedRunId) {
            Objects.requireNonNull(expectedRunId, "expectedRunId");
            if (rawHeader == null || rawHeader.isEmpty()) {
                throw new StreamProtocolException(400, "INVALID_LAST_EVENT_ID", "Empty Last-Event-ID");
            }
            if (rawHeader.length() > 64) {
                throw new StreamProtocolException(400, "INVALID_LAST_EVENT_ID", "Last-Event-ID exceeds maximum length");
            }
            Matcher m = CURSOR_PATTERN.matcher(rawHeader);
            if (!m.matches()) {
                throw new StreamProtocolException(400, "INVALID_LAST_EVENT_ID", "Malformed Last-Event-ID format");
            }
            UUID parsedRunId;
            try {
                parsedRunId = UUID.fromString(m.group(1));
            } catch (IllegalArgumentException ex) {
                throw new StreamProtocolException(400, "INVALID_LAST_EVENT_ID", "Invalid UUID in Last-Event-ID");
            }
            if (!parsedRunId.equals(expectedRunId)) {
                throw new StreamProtocolException(400, "CURSOR_RUN_MISMATCH", "Last-Event-ID belongs to a different run");
            }
            long seq;
            try {
                seq = Long.parseLong(m.group(2));
            } catch (NumberFormatException ex) {
                throw new StreamProtocolException(400, "INVALID_LAST_EVENT_ID", "Last-Event-ID sequence overflows int64");
            }
            if (seq <= 0L) {
                throw new StreamProtocolException(400, "INVALID_LAST_EVENT_ID", "Last-Event-ID sequence must be >= 1");
            }
            return new Cursor(parsedRunId, seq);
        }
    }

    public record SafeBudgetView(
        int turnsUsed,
        int maxTurns,
        int solvesUsed,
        int maxSolves,
        int whatIfUsed,
        int maxWhatIf
    ) {}

    public record SafePendingDecision(
        String pendingActionId,
        String decisionDigest,
        String displayDigest,
        String summary,
        List<String> diffLines,
        Instant expiresAt
    ) {
        public SafePendingDecision {
            diffLines = diffLines == null ? List.of() : List.copyOf(diffLines);
        }
    }

    public record SafeCandidateItemView(
        String itemAlias,
        String itemName,
        String serviceStart,
        String serviceEnd,
        List<String> equipmentNames,
        List<String> roomNames,
        List<String> staffNames,
        String substitutionNote
    ) {
        public SafeCandidateItemView {
            equipmentNames = equipmentNames == null ? List.of() : List.copyOf(equipmentNames);
            roomNames = roomNames == null ? List.of() : List.copyOf(roomNames);
            staffNames = staffNames == null ? List.of() : List.copyOf(staffNames);
        }
    }

    public record SafeCandidateSummary(
        int rank,
        String candidateAlias,
        String summary,
        boolean verified,
        String solverPath,
        String branchId,
        String zoneId,
        Instant evaluatedAt,
        String factsDigest,
        List<SafeCandidateItemView> items,
        Map<String, Boolean> softPreferenceHits
    ) {
        public SafeCandidateSummary {
            items = items == null ? List.of() : List.copyOf(items);
            softPreferenceHits = softPreferenceHits == null ? Map.of() : Map.copyOf(softPreferenceHits);
        }
    }

    public record SafeAssistanceGuidance(
        String channel,
        String instructions,
        UUID orderId,
        String orderRevision,
        String reasonCode,
        String proofScope
    ) {}

    public record SafePreferenceHint(
        String version,
        List<String> orderedCandidateAliases
    ) {
        public SafePreferenceHint {
            orderedCandidateAliases = orderedCandidateAliases == null
                ? List.of()
                : List.copyOf(orderedCandidateAliases);
        }
    }

    public record SafeRunSnapshot(
        UUID runId,
        UUID sessionId,
        UUID orderId,
        String orderRevision,
        String phase,
        String resumeFrom,
        String validityState,
        String solverEngine,
        String proofScope,
        String runVersion,
        String headSeq,
        String checkpointSeq,
        boolean terminal,
        boolean staleRelativeToOrder,
        String outcomeCode,
        SafeBudgetView budget,
        SafePendingDecision pendingDecision,
        List<SafeCandidateSummary> trialCandidates,
        List<String> clarifications,
        List<String> conflictReasons,
        String trialOnlyNotice,
        Instant updatedAt,
        SafeAssistanceGuidance assistance,
        SafePreferenceHint preferenceHint
    ) {
        public SafeRunSnapshot {
            trialCandidates = trialCandidates == null ? List.of() : List.copyOf(trialCandidates);
            clarifications = clarifications == null ? List.of() : List.copyOf(clarifications);
            conflictReasons = conflictReasons == null ? List.of() : List.copyOf(conflictReasons);
            trialOnlyNotice = TRIAL_ONLY_NOTICE;
        }

        /** Backward-compatible constructor omitting nullable assistance and preferenceHint. */
        public SafeRunSnapshot(
            UUID runId,
            UUID sessionId,
            UUID orderId,
            String orderRevision,
            String phase,
            String resumeFrom,
            String validityState,
            String solverEngine,
            String proofScope,
            String runVersion,
            String headSeq,
            String checkpointSeq,
            boolean terminal,
            boolean staleRelativeToOrder,
            String outcomeCode,
            SafeBudgetView budget,
            SafePendingDecision pendingDecision,
            List<SafeCandidateSummary> trialCandidates,
            List<String> clarifications,
            List<String> conflictReasons,
            String trialOnlyNotice,
            Instant updatedAt
        ) {
            this(runId, sessionId, orderId, orderRevision, phase, resumeFrom, validityState, solverEngine,
                proofScope, runVersion, headSeq, checkpointSeq, terminal, staleRelativeToOrder, outcomeCode,
                budget, pendingDecision, trialCandidates, clarifications, conflictReasons, trialOnlyNotice,
                updatedAt, null, null);
        }
    }

    public record SafeEvent(
        UUID runId,
        long seq,
        SafeEventKind kind,
        String phase,
        String outcomeCode,
        String summary,
        Instant createdAt
    ) {
        public String eventId() {
            return runId + "/" + seq;
        }

        public String seqString() {
            return Long.toString(seq);
        }
    }

    public enum ReplayAction {
        EMIT_SNAPSHOT,
        EMIT_RESET,
        EMIT_EVENTS,
        TERMINAL_NO_CONTENT,
        WAIT_LIVE
    }

    public record ReplayDecision(
        ReplayAction action,
        long nextCursorSeq,
        boolean closeAfter,
        List<SafeEvent> eventsToEmit
    ) {
        public ReplayDecision {
            eventsToEmit = eventsToEmit == null ? List.of() : List.copyOf(eventsToEmit);
        }
    }

    /**
     * Whitelist mapping from internal DB event kinds/outcomes to client-safe event kinds.
     * Any unknown internal kind degrades safely to PROGRESS.
     */
    public static SafeEventKind mapInternalEventKind(String rawKind, String outcomeRef) {
        if (rawKind == null || rawKind.isBlank()) return SafeEventKind.PROGRESS;
        return switch (rawKind.trim().toUpperCase(Locale.ROOT)) {
            case "START", "TURN" -> SafeEventKind.USER_INPUT;
            case "DECIDE" -> SafeEventKind.DECISION;
            case "PAUSE" -> SafeEventKind.PAUSED;
            case "RESUME" -> SafeEventKind.RESUMED;
            case "CANCEL" -> SafeEventKind.CANCELLED;
            case "EXPIRE", "WAITING_EXPIRED" -> SafeEventKind.EXPIRED;
            case "STEP_COMMIT", "WORKER_STEP", "SOLVE_COMMIT" -> {
                if ("TRIAL_READY".equalsIgnoreCase(outcomeRef)) yield SafeEventKind.TRIAL_READY;
                if ("WAITING_USER".equalsIgnoreCase(outcomeRef)) yield SafeEventKind.WAITING_USER;
                if ("FAILED".equalsIgnoreCase(outcomeRef)) yield SafeEventKind.FAILED;
                if ("CANCELLED".equalsIgnoreCase(outcomeRef)) yield SafeEventKind.CANCELLED;
                if ("EXPIRED".equalsIgnoreCase(outcomeRef)) yield SafeEventKind.EXPIRED;
                yield SafeEventKind.PROGRESS;
            }
            default -> SafeEventKind.PROGRESS;
        };
    }

    public static boolean isTerminalPhase(Phase phase) {
        return phase != null && phase.isTerminal();
    }

    /**
     * Deterministic replay / snapshot / reset / 204 planner (§2.2 & §5.1).
     *
     * @param runId        the authorized read-only run UUID
     * @param headSeq      authoritative committed head_seq from DB (>= 1)
     * @param terminal     whether the run is currently in a terminal phase
     * @param clientCursor parsed Last-Event-ID sequence, or null if initial connection
     * @param pageEvents   events fetched for (clientCursor, clientCursor + PAGE_LIMIT] when replaying
     */
    public static ReplayDecision planStep(
        UUID runId,
        long headSeq,
        boolean terminal,
        Long clientCursor,
        List<SafeEvent> pageEvents
    ) {
        Objects.requireNonNull(runId, "runId");
        if (headSeq < 1L) {
            throw new StreamProtocolException(500, "INVALID_HEAD_SEQ", "Run head_seq must be >= 1");
        }
        if (clientCursor == null) {
            return new ReplayDecision(ReplayAction.EMIT_SNAPSHOT, headSeq, terminal, List.of());
        }
        if (clientCursor > headSeq) {
            throw new StreamProtocolException(409, "CURSOR_AHEAD_OF_HEAD",
                "Last-Event-ID seq " + clientCursor + " exceeds authoritative head_seq " + headSeq);
        }
        if (clientCursor == headSeq) {
            if (terminal) {
                return new ReplayDecision(ReplayAction.TERMINAL_NO_CONTENT, headSeq, true, List.of());
            }
            return new ReplayDecision(ReplayAction.WAIT_LIVE, headSeq, false, List.of());
        }
        long gap = headSeq - clientCursor;
        if (gap > MAX_REPLAY_GAP) {
            return new ReplayDecision(ReplayAction.EMIT_RESET, headSeq, terminal, List.of());
        }
        // Contiguous bounded page verification (1 <= gap <= MAX_REPLAY_GAP)
        if (pageEvents == null || pageEvents.isEmpty()) {
            throw new StreamProtocolException(500, "SEQUENCE_GAP_DETECTED",
                "Expected committed events after seq " + clientCursor + " up to head_seq " + headSeq);
        }
        if (pageEvents.size() > PAGE_LIMIT) {
            throw new StreamProtocolException(500, "PAGE_LIMIT_EXCEEDED",
                "Page size " + pageEvents.size() + " exceeds PAGE_LIMIT " + PAGE_LIMIT);
        }
        long expectedSeq = clientCursor + 1L;
        for (SafeEvent ev : pageEvents) {
            if (!runId.equals(ev.runId())) {
                throw new StreamProtocolException(500, "EVENT_RUN_MISMATCH", "Event belongs to wrong runId");
            }
            if (ev.seq() != expectedSeq) {
                throw new StreamProtocolException(500, "SEQUENCE_GAP_DETECTED",
                    "Expected seq " + expectedSeq + " but got " + ev.seq());
            }
            expectedSeq++;
        }
        long lastEmitted = expectedSeq - 1L;
        if (lastEmitted > headSeq) {
            throw new StreamProtocolException(500, "SEQUENCE_OVERFLOW_HEAD",
                "Emitted seq " + lastEmitted + " exceeded head_seq " + headSeq);
        }
        boolean closeAfter = terminal && lastEmitted == headSeq;
        return new ReplayDecision(ReplayAction.EMIT_EVENTS, lastEmitted, closeAfter, pageEvents);
    }

    /**
     * Strict recursive whitelist key check ensuring zero forbidden internal/PII keys leak into
     * any client-visible JSON map or SSE frame.
     */
    public static void assertNoForbiddenKeys(Object node) {
        if (node == null) return;
        if (node instanceof Map<?, ?> map) {
            for (var entry : map.entrySet()) {
                String k = String.valueOf(entry.getKey()).toLowerCase(Locale.ROOT).replace("_", "");
                if (FORBIDDEN_KEYS.contains(k)) {
                    throw new StreamProtocolException(500, "FORBIDDEN_FIELD_LEAK",
                        "Forbidden field detected in safe projection: " + entry.getKey());
                }
                assertNoForbiddenKeys(entry.getValue());
            }
        } else if (node instanceof Collection<?> col) {
            for (Object item : col) {
                assertNoForbiddenKeys(item);
            }
        }
    }

    /**
     * Independent client-side state folder for deduplicating and folding SSE frames
     * (used by Oracle verification and deterministic replay tests).
     */
    public static final class ClientStateFolder {
        private final UUID runId;
        private long lastSeq = 0L;
        private String currentPhase = null;
        private boolean closed = false;
        private int duplicatesIgnored = 0;
        private int resetsApplied = 0;
        private final List<Long> appliedSeqs = new ArrayList<>();

        public ClientStateFolder(UUID runId) {
            this.runId = Objects.requireNonNull(runId, "runId");
        }

        public void applySnapshotOrReset(UUID frameRunId, long snapshotSeq, String phase, boolean isReset, boolean terminal) {
            if (!runId.equals(frameRunId)) {
                throw new IllegalStateException("Frame runId mismatch");
            }
            if (snapshotSeq < lastSeq) {
                duplicatesIgnored++;
                return;
            }
            if (snapshotSeq == lastSeq && !isReset) {
                duplicatesIgnored++;
                return;
            }
            if (isReset) resetsApplied++;
            lastSeq = snapshotSeq;
            currentPhase = phase;
            appliedSeqs.add(snapshotSeq);
            if (terminal) closed = true;
        }

        public void applyEvent(SafeEvent ev, boolean terminal) {
            if (!runId.equals(ev.runId())) {
                throw new IllegalStateException("Event runId mismatch");
            }
            if (ev.seq() <= lastSeq) {
                duplicatesIgnored++;
                return;
            }
            if (lastSeq > 0L && ev.seq() != lastSeq + 1L) {
                throw new IllegalStateException("Client observed non-contiguous seq: last=" + lastSeq + " next=" + ev.seq());
            }
            lastSeq = ev.seq();
            currentPhase = ev.phase();
            appliedSeqs.add(ev.seq());
            if (terminal) closed = true;
        }

        public long lastSeq() { return lastSeq; }
        public String currentPhase() { return currentPhase; }
        public boolean closed() { return closed; }
        public int duplicatesIgnored() { return duplicatesIgnored; }
        public int resetsApplied() { return resetsApplied; }
        public List<Long> appliedSeqs() { return List.copyOf(appliedSeqs); }
    }
}
