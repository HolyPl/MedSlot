package com.medslot.domain.agent;

import com.medslot.domain.agent.ConstraintIr.CanonicalEncoder;
import java.time.Instant;
import java.util.*;

/**
 * D-M08-02 §2 & §5: Pure in-memory AgentRun state machine, shared budget governance,
 * attempt-signature loop detection, checkpoint chain SHA-256 digest (CKPT_V1),
 * and deterministic read-only tool operationKey (RO_V1).
 *
 * <p>Follows strict 3-stage pure reduction: reduce -> validate -> apply.
 * Terminal states are irreversible; replaying an already-committed seq produces no new step.
 */
public final class AgentRunStateMachine {

    public static final int CHECKPOINT_SCHEMA_VERSION = 1;
    public static final int CHECKPOINT_SCHEMA_VERSION_V2 = 2;
    public static final int MAX_CHECKPOINT_BYTES = 256 * 1024;
    public static final String GENESIS_DIGEST = "0".repeat(64);

    private AgentRunStateMachine() {}

    public enum Phase {
        CREATED,
        RUNNING,
        WAITING_TOOL,
        VERIFYING,
        WAITING_USER,
        SUSPENDED,
        TRIAL_READY,
        PROVEN_INFEASIBLE,
        UNKNOWN,
        STOP_NO_PROGRESS,
        BUDGET_EXCEEDED,
        CANCELLED,
        FAILED;

        public boolean isTerminal() {
            return switch (this) {
                case TRIAL_READY, PROVEN_INFEASIBLE, UNKNOWN, STOP_NO_PROGRESS,
                     BUDGET_EXCEEDED, CANCELLED, FAILED -> true;
                default -> false;
            };
        }
    }

    public enum CommandKind { START, TURN, DECIDE, PAUSE, RESUME, CANCEL, GET }

    public record TrustedContextKey(
        UUID tenantId,
        UUID principalId,
        UUID patientId,
        UUID sessionId,
        UUID runId
    ) {
        public TrustedContextKey {
            Objects.requireNonNull(tenantId, "tenantId");
            Objects.requireNonNull(principalId, "principalId");
            Objects.requireNonNull(patientId, "patientId");
            Objects.requireNonNull(sessionId, "sessionId");
            Objects.requireNonNull(runId, "runId");
        }
    }

    public record RunBudget(
        int maxTurns, int turnsUsed,
        int maxSolves, int solvesUsed,
        int maxCpSat, int cpSatUsed,
        int maxWhatIf, int whatIfUsed,
        int maxFrames, int framesUsed,
        long maxWallMs, long wallMsUsed,
        int maxNoProgress, int consecutiveNoProgress
    ) {
        public static RunBudget defaults() {
            return new RunBudget(6, 0, 12, 0, 2, 0, 3, 0, 24, 0, 8_000L, 0L, 2, 0);
        }

        public boolean isExhausted() {
            return turnsUsed > maxTurns || solvesUsed >= maxSolves || framesUsed >= maxFrames || wallMsUsed >= maxWallMs;
        }

        public boolean canReserveSolve(boolean isCpSat, boolean isWhatIf) {
            if (solvesUsed + 1 > maxSolves) return false;
            if (isCpSat && cpSatUsed + 1 > maxCpSat) return false;
            if (isWhatIf && whatIfUsed + 1 > maxWhatIf) return false;
            return wallMsUsed < maxWallMs;
        }

        public RunBudget reserveSolve(boolean isCpSat, boolean isWhatIf) {
            return new RunBudget(maxTurns, turnsUsed,
                maxSolves, solvesUsed + 1,
                maxCpSat, cpSatUsed + (isCpSat ? 1 : 0),
                maxWhatIf, whatIfUsed + (isWhatIf ? 1 : 0),
                maxFrames, framesUsed,
                maxWallMs, wallMsUsed,
                maxNoProgress, consecutiveNoProgress);
        }

        public RunBudget withTurnIncrement() {
            return new RunBudget(maxTurns, turnsUsed + 1,
                maxSolves, solvesUsed, maxCpSat, cpSatUsed, maxWhatIf, whatIfUsed,
                maxFrames, framesUsed, maxWallMs, wallMsUsed, maxNoProgress, consecutiveNoProgress);
        }

        public RunBudget withNoProgress(int nextConsecutive) {
            return new RunBudget(maxTurns, turnsUsed,
                maxSolves, solvesUsed, maxCpSat, cpSatUsed, maxWhatIf, whatIfUsed,
                maxFrames, framesUsed, maxWallMs, wallMsUsed, maxNoProgress, nextConsecutive);
        }

        public RunBudget withWallMsAdded(long deltaMs) {
            long add = Math.max(0L, deltaMs);
            return new RunBudget(maxTurns, turnsUsed,
                maxSolves, solvesUsed, maxCpSat, cpSatUsed, maxWhatIf, whatIfUsed,
                maxFrames, framesUsed, maxWallMs, Math.min(maxWallMs, wallMsUsed + add),
                maxNoProgress, consecutiveNoProgress);
        }

        public RunBudget withFramesAdded(int deltaFrames) {
            int add = Math.max(0, deltaFrames);
            return new RunBudget(maxTurns, turnsUsed,
                maxSolves, solvesUsed, maxCpSat, cpSatUsed, maxWhatIf, whatIfUsed,
                maxFrames, framesUsed + add, maxWallMs, wallMsUsed,
                maxNoProgress, consecutiveNoProgress);
        }

        public long remainingWallMs() {
            return Math.max(0L, maxWallMs - wallMsUsed);
        }
    }

    /** Excludes random requestId; consecutive repeats with no new outcome trigger STOP_NO_PROGRESS (§2). */
    public record AttemptSignature(
        String factsDigest,
        String irDigest,
        String branchId,
        String operation
    ) {
        public String canonical() {
            return Objects.toString(factsDigest, "") + "|" + Objects.toString(irDigest, "")
                + "|" + Objects.toString(branchId, "primary") + "|" + Objects.toString(operation, "");
        }
    }

    public record RunSnapshot(
        TrustedContextKey key,
        long seq,
        Phase phase,
        Phase resumeFrom,
        long irVersion,
        String irDigest,
        String factsDigest,
        String lastAttemptSig,
        RunBudget budget,
        String previousDigest,
        String stateDigest
    ) {}

    public record ProposedTransition(
        Phase targetPhase,
        Phase nextResumeFrom,
        long nextIrVersion,
        String nextIrDigest,
        String nextFactsDigest,
        AttemptSignature attemptSig,
        boolean madeProgress,
        RunBudget nextBudget,
        String reasonCode
    ) {}

    public record ValidationOutcome(
        boolean valid,
        String errorCode,
        RunSnapshot nextSnapshot
    ) {}

    public static RunSnapshot initial(TrustedContextKey key, long irVersion, String irDigest, String factsDigest) {
        RunBudget b = RunBudget.defaults();
        String digest = computeCheckpointDigest(key, 1L, GENESIS_DIGEST, CHECKPOINT_SCHEMA_VERSION,
            Phase.CREATED, null, irVersion, irDigest, factsDigest, "", b);
        return new RunSnapshot(key, 1L, Phase.CREATED, null, irVersion, irDigest, factsDigest, "", b, GENESIS_DIGEST, digest);
    }

    /** Validates and applies a proposed transition; rejects any illegal predecessor or terminal regression. */
    public static ValidationOutcome validateAndApply(RunSnapshot cur, ProposedTransition prop) {
        Objects.requireNonNull(cur, "cur");
        Objects.requireNonNull(prop, "prop");

        if (cur.phase().isTerminal()) {
            return new ValidationOutcome(false, "TERMINAL_PHASE_IMMUTABLE:" + cur.phase(), cur);
        }
        if (!isAllowedEdge(cur.phase(), prop.targetPhase())) {
            return new ValidationOutcome(false, "ILLEGAL_PHASE_TRANSITION:" + cur.phase() + "->" + prop.targetPhase(), cur);
        }

        RunBudget nextBudget = prop.nextBudget() != null ? prop.nextBudget() : cur.budget();
        Phase effTarget = prop.targetPhase();
        String sigStr = prop.attemptSig() == null ? cur.lastAttemptSig() : prop.attemptSig().canonical();

        // Check attempt-signature repetition (2 consecutive repeats with no progress -> STOP_NO_PROGRESS)
        if (prop.attemptSig() != null && !effTarget.isTerminal() && effTarget != Phase.SUSPENDED) {
            if (sigStr.equals(cur.lastAttemptSig()) && !prop.madeProgress()) {
                int nextCnt = nextBudget.consecutiveNoProgress() + 1;
                nextBudget = nextBudget.withNoProgress(nextCnt);
                if (nextCnt >= nextBudget.maxNoProgress()) {
                    effTarget = Phase.STOP_NO_PROGRESS;
                }
            } else {
                nextBudget = nextBudget.withNoProgress(0);
            }
        }

        if (!effTarget.isTerminal() && effTarget != Phase.SUSPENDED && effTarget != Phase.WAITING_USER
            && nextBudget.turnsUsed() > nextBudget.maxTurns()) {
            effTarget = Phase.BUDGET_EXCEEDED;
        }

        Phase nextResumeFrom = effTarget == Phase.SUSPENDED
            ? (prop.nextResumeFrom() != null ? prop.nextResumeFrom() : cur.phase())
            : null;
        long nextSeq = cur.seq() + 1;
        String nextDigest = computeCheckpointDigest(cur.key(), nextSeq, cur.stateDigest(), CHECKPOINT_SCHEMA_VERSION,
            effTarget, nextResumeFrom, prop.nextIrVersion(), prop.nextIrDigest(), prop.nextFactsDigest(), sigStr, nextBudget);

        RunSnapshot next = new RunSnapshot(cur.key(), nextSeq, effTarget, nextResumeFrom,
            prop.nextIrVersion(), prop.nextIrDigest(), prop.nextFactsDigest(), sigStr,
            nextBudget, cur.stateDigest(), nextDigest);
        return new ValidationOutcome(true, "OK", next);
    }

    public static boolean isAllowedEdge(Phase from, Phase to) {
        if (from.isTerminal()) return false;
        if (to == Phase.CANCELLED) return true; // Cancel allowed from any non-terminal phase (§2)
        if (to == Phase.SUSPENDED) {
            return from == Phase.CREATED || from == Phase.RUNNING || from == Phase.WAITING_USER || from == Phase.WAITING_TOOL;
        }
        return switch (from) {
            case CREATED -> to == Phase.RUNNING || to == Phase.FAILED;
            case RUNNING -> to == Phase.WAITING_TOOL || to == Phase.VERIFYING || to == Phase.WAITING_USER
                || to == Phase.TRIAL_READY || to == Phase.PROVEN_INFEASIBLE || to == Phase.UNKNOWN
                || to == Phase.STOP_NO_PROGRESS || to == Phase.BUDGET_EXCEEDED || to == Phase.FAILED;
            case WAITING_TOOL -> to == Phase.VERIFYING || to == Phase.RUNNING || to == Phase.UNKNOWN
                || to == Phase.BUDGET_EXCEEDED || to == Phase.FAILED;
            case VERIFYING -> to == Phase.WAITING_USER || to == Phase.RUNNING || to == Phase.TRIAL_READY
                || to == Phase.PROVEN_INFEASIBLE || to == Phase.UNKNOWN || to == Phase.STOP_NO_PROGRESS
                || to == Phase.BUDGET_EXCEEDED || to == Phase.FAILED;
            case WAITING_USER -> to == Phase.RUNNING || to == Phase.UNKNOWN || to == Phase.BUDGET_EXCEEDED
                || to == Phase.STOP_NO_PROGRESS || to == Phase.FAILED;
            case SUSPENDED -> to == Phase.CREATED || to == Phase.RUNNING || to == Phase.WAITING_USER
                || to == Phase.WAITING_TOOL;
            default -> false;
        };
    }

    /** Deterministic read-only tool operationKey independent of worker/fence/attempt (§5). */
    public static String computeOperationKey(UUID tenantId, UUID runId, String actionId) {
        CanonicalEncoder enc = new CanonicalEncoder();
        enc.str("RO_V1");
        enc.str(tenantId.toString());
        enc.str(runId.toString());
        enc.str(actionId);
        return enc.sha256Hex();
    }

    public static String canonicalActionId(UUID runId, int turnNumber, int logicalStep, String branchId) {
        return runId + ":t" + turnNumber + ":s" + logicalStep + ":" + Objects.toString(branchId, "primary");
    }

    /** Deterministic read-only tool operationKey v2 independent of worker/fence/attempt (§11). */
    public static String computeOperationKeyV2(UUID tenantId, UUID runId, int turnNumber, int logicalStep, String branchId) {
        CanonicalEncoder enc = new CanonicalEncoder();
        enc.str("RO_V2");
        enc.str(tenantId.toString());
        enc.str(runId.toString());
        enc.num(turnNumber);
        enc.num(logicalStep);
        enc.str(Objects.toString(branchId, "primary"));
        return enc.sha256Hex();
    }

    /** Domain-separated SHA-256 checkpoint chain digest (CKPT_V2) covering FULL canonical state & event digest (§10.3). */
    public static String computeCheckpointDigestV2(
        TrustedContextKey k, long seq, String prevDigest, String eventDigest, String canonicalStateJson
    ) {
        CanonicalEncoder enc = new CanonicalEncoder();
        enc.str("CKPT_V2");
        enc.str(k.tenantId().toString());
        enc.str(k.principalId().toString());
        enc.str(k.patientId().toString());
        enc.str(k.sessionId().toString());
        enc.str(k.runId().toString());
        enc.num(seq);
        enc.str(prevDigest);
        enc.str(eventDigest);
        enc.str(canonicalStateJson);
        return enc.sha256Hex();
    }

    /** Exact decision commitment digest P = SHA256(encode("DECIDE_V2", ...)) (§10.4). */
    public static String computeDecisionDigestV2(
        String actionId, TrustedContextKey k, String setId, long baseVersion, String baseDigest,
        String branchId, String canonicalOpsJson, String policyDigest, String contextDigest,
        Instant expiresAt, String displayDigest
    ) {
        CanonicalEncoder enc = new CanonicalEncoder();
        enc.str("DECIDE_V2");
        enc.str(actionId);
        enc.str(k.tenantId().toString());
        enc.str(k.principalId().toString());
        enc.str(k.patientId().toString());
        enc.str(k.sessionId().toString());
        enc.str(k.runId().toString());
        enc.str(setId);
        enc.num(baseVersion);
        enc.str(baseDigest);
        enc.str(Objects.toString(branchId, "primary"));
        enc.str(canonicalOpsJson);
        enc.str(policyDigest);
        enc.str(contextDigest);
        enc.str(expiresAt == null ? "" : expiresAt.toString());
        enc.str(displayDigest);
        return enc.sha256Hex();
    }

    /** Domain-separated SHA-256 checkpoint chain digest (CKPT_V1) (§5). */
    public static String computeCheckpointDigest(
        TrustedContextKey k, long seq, String prevDigest, int schemaVersion,
        Phase phase, Phase resumeFrom, long irVersion, String irDigest, String factsDigest,
        String lastAttemptSig, RunBudget b
    ) {
        CanonicalEncoder enc = new CanonicalEncoder();
        enc.str("CKPT_V1");
        enc.str(k.tenantId().toString());
        enc.str(k.principalId().toString());
        enc.str(k.patientId().toString());
        enc.str(k.sessionId().toString());
        enc.str(k.runId().toString());
        enc.num(seq);
        enc.str(prevDigest);
        enc.num(schemaVersion);
        enc.str(phase.name());
        enc.str(resumeFrom == null ? null : resumeFrom.name());
        enc.num(irVersion);
        enc.str(irDigest);
        enc.str(factsDigest);
        enc.str(lastAttemptSig);
        enc.num(b.turnsUsed());
        enc.num(b.solvesUsed());
        enc.num(b.cpSatUsed());
        enc.num(b.whatIfUsed());
        enc.num(b.framesUsed());
        enc.num(b.wallMsUsed());
        enc.num(b.consecutiveNoProgress());
        return enc.sha256Hex();
    }
}
