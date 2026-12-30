package com.medslot.domain.agent;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * D-M08-06 §4-§6 & §7B.2: Pure deterministic state machine and canonical binding encoder
 * for patient self-service formal execution (BOOKING: H -> C; CHANGE: G_RESCHEDULE | G_CANCEL).
 *
 * <p>Zero Spring/JDBC dependencies. Used for both authoritative server validation and exhaustive
 * BFS model checking (depth >= 8).
 */
public final class AgentPatientExecutionStateMachine {
    private AgentPatientExecutionStateMachine() {}

    public static final int MAX_ATTEMPT_TICKETS = 3;

    public enum ExecKind { BOOKING, CHANGE_RESCHEDULE, CHANGE_CANCEL }

    public enum ExecStage {
        PREPARED,
        CHALLENGE_OPEN,
        AUTHORIZED_PENDING,
        HELD,
        BOOKED,
        BOOKED_EXTERNAL_CONFIRMED,
        CHANGED,
        CANCELLED,
        STOPPED,
        FAILED;

        public boolean isTerminal() {
            return this == BOOKED || this == BOOKED_EXTERNAL_CONFIRMED
                || this == CHANGED || this == CANCELLED
                || this == STOPPED || this == FAILED;
        }
    }

    public enum ExecAction { CREATE_HOLD, CONFIRM, RESCHEDULE, CANCEL }

    public enum EventKind {
        ISSUE_CHALLENGE_H,
        ISSUE_CHALLENGE_C,
        ISSUE_CHALLENGE_G_RESCHEDULE,
        ISSUE_CHALLENGE_G_CANCEL,
        REPLACE_CHALLENGE,
        EXPIRE_CHALLENGE,
        REJECT_CHALLENGE,
        ACCEPT_CHALLENGE,
        COMMIT_TB_AND_T2_OK,
        CRASH_BEFORE_TB,
        CRASH_AFTER_TB_BEFORE_T2,
        RECOVER_RECONCILE,
        REPLAY_IDEMPOTENT,
        EXTERNAL_CONFIRM,
        STOP,
        LOGOUT,
        STALE_FENCE_WRITE
    }

    public record State(
        ExecKind kind,
        ExecStage stage,
        long stageVersion,
        ExecAction activeChallengeAction, // null if no OPEN/ACCEPTED challenge for current step
        boolean challengeExpired,
        boolean authConsumed,
        int ticketsUsed,                  // 0..3
        boolean receiptExists,            // authoritative operation_receipt committed in PG
        boolean leaseHeld,
        boolean originLoginActive,
        int holdCommits,
        int confirmCommits,
        int changeCommits,
        int staleFenceWrites
    ) {
        public static State initial(ExecKind kind) {
            return new State(kind, ExecStage.PREPARED, 1L, null, false, false, 0, false, false, true, 0, 0, 0, 0);
        }

        /** Normalized key for BFS deduplication (stageVersion capped at 4 to keep state space finite while covering transitions). */
        public String bfsKey() {
            return kind + "|" + stage + "|" + Math.min(stageVersion, 4L) + "|" + activeChallengeAction
                + "|" + challengeExpired + "|" + authConsumed + "|" + ticketsUsed
                + "|" + receiptExists + "|" + leaseHeld + "|" + originLoginActive
                + "|" + holdCommits + "|" + confirmCommits + "|" + changeCommits;
        }
    }

    public record TransitionResult(boolean allowed, String code, State next) {}

    public static TransitionResult apply(State s, EventKind ev) {
        Objects.requireNonNull(s, "state");
        Objects.requireNonNull(ev, "event");

        // Stale fence write MUST ALWAYS be rejected with zero side effects!
        if (ev == EventKind.STALE_FENCE_WRITE) {
            return new TransitionResult(false, "FENCE_STALE_REJECTED", s);
        }

        // Logout can happen anytime while login is active; revokes originLoginActive without rolling back committed receipts
        if (ev == EventKind.LOGOUT) {
            if (!s.originLoginActive()) return new TransitionResult(false, "ALREADY_LOGGED_OUT", s);
            return new TransitionResult(true, "LOGGED_OUT", new State(
                s.kind(), s.stage(), s.stageVersion(), s.activeChallengeAction(), s.challengeExpired(),
                s.authConsumed(), s.ticketsUsed(), s.receiptExists(), false, false,
                s.holdCommits(), s.confirmCommits(), s.changeCommits(), s.staleFenceWrites()));
        }

        // Idempotent replay of an already-committed command NEVER creates a second commit
        if (ev == EventKind.REPLAY_IDEMPOTENT) {
            if (!s.originLoginActive()) return new TransitionResult(false, "ORIGIN_SESSION_INACTIVE", s);
            return new TransitionResult(true, "REPLAYED", s);
        }

        // External confirmation via module 4 normal form while HELD
        if (ev == EventKind.EXTERNAL_CONFIRM) {
            if (s.kind() != ExecKind.BOOKING || s.stage() != ExecStage.HELD) {
                return new TransitionResult(false, "EXTERNAL_CONFIRM_NOT_APPLICABLE", s);
            }
            return new TransitionResult(true, "BOOKED_EXTERNAL_CONFIRMED", new State(
                s.kind(), ExecStage.BOOKED_EXTERNAL_CONFIRMED, s.stageVersion() + 1, null, false,
                false, s.ticketsUsed(), true, false, s.originLoginActive(),
                s.holdCommits(), s.confirmCommits(), s.changeCommits(), s.staleFenceWrites()));
        }

        // All interactive commands require active origin login
        if (!s.originLoginActive()) {
            return new TransitionResult(false, "ORIGIN_SESSION_INACTIVE", s);
        }

        return switch (ev) {
            case ISSUE_CHALLENGE_H -> {
                if (s.kind() != ExecKind.BOOKING || s.stage() != ExecStage.PREPARED) {
                    yield new TransitionResult(false, "H_ONLY_FROM_BOOKING_PREPARED", s);
                }
                yield new TransitionResult(true, "CHALLENGE_H_OPEN", new State(
                    s.kind(), ExecStage.CHALLENGE_OPEN, s.stageVersion() + 1, ExecAction.CREATE_HOLD,
                    false, false, s.ticketsUsed(), false, false, true,
                    s.holdCommits(), s.confirmCommits(), s.changeCommits(), 0));
            }
            case ISSUE_CHALLENGE_C -> {
                // Invariant: C MUST strictly follow H (stage == HELD && holdCommits == 1)!
                if (s.kind() != ExecKind.BOOKING || s.stage() != ExecStage.HELD || s.holdCommits() != 1) {
                    yield new TransitionResult(false, "C_REQUIRES_HELD_AFTER_H", s);
                }
                yield new TransitionResult(true, "CHALLENGE_C_OPEN", new State(
                    s.kind(), ExecStage.CHALLENGE_OPEN, s.stageVersion() + 1, ExecAction.CONFIRM,
                    false, false, 0, false, false, true,
                    s.holdCommits(), s.confirmCommits(), s.changeCommits(), 0));
            }
            case ISSUE_CHALLENGE_G_RESCHEDULE -> {
                if (s.kind() != ExecKind.CHANGE_RESCHEDULE || s.stage() != ExecStage.PREPARED) {
                    yield new TransitionResult(false, "G_RESCHEDULE_SCOPE_MISMATCH", s);
                }
                yield new TransitionResult(true, "CHALLENGE_G_RESCHEDULE_OPEN", new State(
                    s.kind(), ExecStage.CHALLENGE_OPEN, s.stageVersion() + 1, ExecAction.RESCHEDULE,
                    false, false, s.ticketsUsed(), false, false, true,
                    s.holdCommits(), s.confirmCommits(), s.changeCommits(), 0));
            }
            case ISSUE_CHALLENGE_G_CANCEL -> {
                if (s.kind() != ExecKind.CHANGE_CANCEL || s.stage() != ExecStage.PREPARED) {
                    yield new TransitionResult(false, "G_CANCEL_SCOPE_MISMATCH", s);
                }
                yield new TransitionResult(true, "CHALLENGE_G_CANCEL_OPEN", new State(
                    s.kind(), ExecStage.CHALLENGE_OPEN, s.stageVersion() + 1, ExecAction.CANCEL,
                    false, false, s.ticketsUsed(), false, false, true,
                    s.holdCommits(), s.confirmCommits(), s.changeCommits(), 0));
            }
            case REPLACE_CHALLENGE -> {
                if (s.stage() != ExecStage.CHALLENGE_OPEN) {
                    yield new TransitionResult(false, "NO_OPEN_CHALLENGE_TO_REPLACE", s);
                }
                yield new TransitionResult(true, "CHALLENGE_REPLACED", new State(
                    s.kind(), ExecStage.CHALLENGE_OPEN, s.stageVersion() + 1, s.activeChallengeAction(),
                    false, false, s.ticketsUsed(), false, false, true,
                    s.holdCommits(), s.confirmCommits(), s.changeCommits(), 0));
            }
            case EXPIRE_CHALLENGE -> {
                if (s.stage() != ExecStage.CHALLENGE_OPEN || s.challengeExpired()) {
                    yield new TransitionResult(false, "CHALLENGE_NOT_OPEN_ACTIVE", s);
                }
                yield new TransitionResult(true, "CHALLENGE_EXPIRED", new State(
                    s.kind(), ExecStage.CHALLENGE_OPEN, s.stageVersion(), s.activeChallengeAction(),
                    true, false, s.ticketsUsed(), false, false, true,
                    s.holdCommits(), s.confirmCommits(), s.changeCommits(), 0));
            }
            case REJECT_CHALLENGE -> {
                if (s.stage() != ExecStage.CHALLENGE_OPEN) {
                    yield new TransitionResult(false, "CHALLENGE_NOT_OPEN", s);
                }
                ExecStage backStage = s.activeChallengeAction() == ExecAction.CONFIRM ? ExecStage.HELD : ExecStage.PREPARED;
                yield new TransitionResult(true, "CHALLENGE_REJECTED", new State(
                    s.kind(), backStage, s.stageVersion() + 1, null,
                    false, false, s.ticketsUsed(), false, false, true,
                    s.holdCommits(), s.confirmCommits(), s.changeCommits(), 0));
            }
            case ACCEPT_CHALLENGE -> {
                if (s.stage() != ExecStage.CHALLENGE_OPEN || s.challengeExpired() || s.authConsumed()) {
                    yield new TransitionResult(false, "CHALLENGE_NOT_ACCEPTABLE", s);
                }
                yield new TransitionResult(true, "AUTHORIZED_PENDING", new State(
                    s.kind(), ExecStage.AUTHORIZED_PENDING, s.stageVersion() + 1, s.activeChallengeAction(),
                    false, false, s.ticketsUsed(), false, true, true,
                    s.holdCommits(), s.confirmCommits(), s.changeCommits(), 0));
            }
            case COMMIT_TB_AND_T2_OK -> {
                if (s.stage() != ExecStage.AUTHORIZED_PENDING || !s.leaseHeld() || s.authConsumed() || s.ticketsUsed() >= MAX_ATTEMPT_TICKETS) {
                    yield new TransitionResult(false, "CANNOT_COMMIT_TB", s);
                }
                yield commitSuccess(s, s.ticketsUsed() + 1);
            }
            case CRASH_BEFORE_TB -> {
                if (s.stage() != ExecStage.AUTHORIZED_PENDING || !s.leaseHeld() || s.ticketsUsed() >= MAX_ATTEMPT_TICKETS) {
                    yield new TransitionResult(false, "CANNOT_CRASH_BEFORE_TB", s);
                }
                int nextTickets = s.ticketsUsed() + 1;
                ExecStage nextStage = nextTickets >= MAX_ATTEMPT_TICKETS ? ExecStage.FAILED : ExecStage.AUTHORIZED_PENDING;
                yield new TransitionResult(true, "CRASHED_BEFORE_TB_TICKET_BURNED", new State(
                    s.kind(), nextStage, s.stageVersion(), s.activeChallengeAction(),
                    s.challengeExpired(), false, nextTickets, false, false, true,
                    s.holdCommits(), s.confirmCommits(), s.changeCommits(), 0));
            }
            case CRASH_AFTER_TB_BEFORE_T2 -> {
                if (s.stage() != ExecStage.AUTHORIZED_PENDING || !s.leaseHeld() || s.authConsumed() || s.ticketsUsed() >= MAX_ATTEMPT_TICKETS) {
                    yield new TransitionResult(false, "CANNOT_CRASH_AFTER_TB", s);
                }
                // TB committed receipt + consumed auth, then process halted before T2!
                int h = s.holdCommits() + (s.activeChallengeAction() == ExecAction.CREATE_HOLD ? 1 : 0);
                int c = s.confirmCommits() + (s.activeChallengeAction() == ExecAction.CONFIRM ? 1 : 0);
                int g = s.changeCommits() + ((s.activeChallengeAction() == ExecAction.RESCHEDULE || s.activeChallengeAction() == ExecAction.CANCEL) ? 1 : 0);
                yield new TransitionResult(true, "TB_COMMITTED_AWAITING_T2_RECONCILE", new State(
                    s.kind(), ExecStage.AUTHORIZED_PENDING, s.stageVersion(), s.activeChallengeAction(),
                    s.challengeExpired(), true, s.ticketsUsed() + 1, true, false, true,
                    h, c, g, 0));
            }
            case RECOVER_RECONCILE -> {
                if (s.stage() != ExecStage.AUTHORIZED_PENDING || s.leaseHeld()) {
                    yield new TransitionResult(false, "NOT_RECOVERABLE", s);
                }
                if (s.receiptExists()) {
                    // Reconcile existing receipt WITHOUT burning another ticket or duplicating commit!
                    ExecStage reconciled = switch (s.activeChallengeAction()) {
                        case CREATE_HOLD -> ExecStage.HELD;
                        case CONFIRM -> ExecStage.BOOKED;
                        case RESCHEDULE -> ExecStage.CHANGED;
                        case CANCEL -> ExecStage.CANCELLED;
                    };
                    yield new TransitionResult(true, "RECONCILED_FROM_RECEIPT", new State(
                        s.kind(), reconciled, s.stageVersion() + 1, null,
                        false, true, s.ticketsUsed(), false, false, true,
                        s.holdCommits(), s.confirmCommits(), s.changeCommits(), 0));
                }
                if (s.challengeExpired() || s.ticketsUsed() >= MAX_ATTEMPT_TICKETS) {
                    yield new TransitionResult(true, "RECOVER_EXHAUSTED_OR_EXPIRED", new State(
                        s.kind(), ExecStage.FAILED, s.stageVersion() + 1, null,
                        s.challengeExpired(), false, s.ticketsUsed(), false, false, true,
                        s.holdCommits(), s.confirmCommits(), s.changeCommits(), 0));
                }
                // Re-acquire lease for the SAME authorized action (never implies next step!)
                yield new TransitionResult(true, "RECOVER_REACQUIRED_SAME_ACTION", new State(
                    s.kind(), ExecStage.AUTHORIZED_PENDING, s.stageVersion(), s.activeChallengeAction(),
                    false, false, s.ticketsUsed(), false, true, true,
                    s.holdCommits(), s.confirmCommits(), s.changeCommits(), 0));
            }
            case STOP -> {
                // STOP MUST NEVER reverse BOOKED / BOOKED_EXTERNAL_CONFIRMED / CHANGED / CANCELLED!
                if (s.stage().isTerminal()) {
                    yield new TransitionResult(false, "TERMINAL_PROTECTED_FROM_STOP", s);
                }
                // If receipt already committed (e.g. TB committed before T2), STOP must reconcile first, never cancel!
                if (s.receiptExists()) {
                    yield new TransitionResult(false, "STOP_MUST_RECONCILE_COMMITTED_RECEIPT_FIRST", s);
                }
                yield new TransitionResult(true, "STOPPED", new State(
                    s.kind(), ExecStage.STOPPED, s.stageVersion() + 1, null,
                    false, s.authConsumed(), s.ticketsUsed(), false, false, true,
                    s.holdCommits(), s.confirmCommits(), s.changeCommits(), 0));
            }
            default -> new TransitionResult(false, "UNSUPPORTED_EVENT", s);
        };
    }

    private static TransitionResult commitSuccess(State s, int nextTickets) {
        return switch (s.activeChallengeAction()) {
            case CREATE_HOLD -> new TransitionResult(true, "HELD", new State(
                s.kind(), ExecStage.HELD, s.stageVersion() + 1, null,
                false, true, nextTickets, false, false, true,
                s.holdCommits() + 1, s.confirmCommits(), s.changeCommits(), 0));
            case CONFIRM -> new TransitionResult(true, "BOOKED", new State(
                s.kind(), ExecStage.BOOKED, s.stageVersion() + 1, null,
                false, true, nextTickets, false, false, true,
                s.holdCommits(), s.confirmCommits() + 1, s.changeCommits(), 0));
            case RESCHEDULE -> new TransitionResult(true, "CHANGED", new State(
                s.kind(), ExecStage.CHANGED, s.stageVersion() + 1, null,
                false, true, nextTickets, false, false, true,
                s.holdCommits(), s.confirmCommits(), s.changeCommits() + 1, 0));
            case CANCEL -> new TransitionResult(true, "CANCELLED", new State(
                s.kind(), ExecStage.CANCELLED, s.stageVersion() + 1, null,
                false, true, nextTickets, false, false, true,
                s.holdCommits(), s.confirmCommits(), s.changeCommits() + 1, 0));
        };
    }

    /** D-M08-06 §4: Canonical length-prefixed EXEC_BIND_V1 digest. */
    public static String computeExecBindingDigest(
        UUID tenantId, UUID principalId, UUID patientId, UUID sessionRef,
        UUID executionId, long stageVersion, UUID challengeId,
        String action, UUID optionId, String viewDigest, String actionDigest, String expiresAtIso
    ) {
        return sha256LengthPrefixed("EXEC_BIND_V1",
            tenantId.toString(), principalId.toString(), patientId.toString(), sessionRef.toString(),
            executionId.toString(), Long.toString(stageVersion), challengeId.toString(),
            action, optionId.toString(), viewDigest, actionDigest, expiresAtIso);
    }

    /** D-M08-06 §4: Canonical length-prefixed EXEC_CMD_V1 digest. */
    public static String computeExecCommandDigest(
        String scope, String method, String path, String originalVersion, String canonicalBody
    ) {
        return sha256LengthPrefixed("EXEC_CMD_V1", scope, method, path, originalVersion, canonicalBody);
    }

    public static String sha256LengthPrefixed(String domainTag, String... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            StringBuilder sb = new StringBuilder();
            appendLp(sb, domainTag);
            for (String p : parts) appendLp(sb, p);
            byte[] h = md.digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte b : h) {
                hex.append(Character.forDigit((b >>> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 failed", e);
        }
    }

    private static void appendLp(StringBuilder sb, String s) {
        String v = s == null ? "" : s;
        sb.append(v.length()).append(':').append(v).append('|');
    }
}
