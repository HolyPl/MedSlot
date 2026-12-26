package com.medslot.domain.agent;

import com.medslot.domain.agent.AgentRunStateMachine.TrustedContextKey;
import com.medslot.domain.agent.ConstraintIr.CanonicalEncoder;
import java.time.Instant;
import java.util.*;

/**
 * D-M08-03 r1 §2: Pure in-memory deterministic state machine & canonical commitment encodings
 * for patient-authorized new-order booking execution and receipt-based unknown recovery.
 *
 * <p>Hard security invariants:
 * - Two distinct, non-interchangeable one-time authorizations: H (AG_HOLD_V1) and C (AG_CONFIRM_V1).
 * - Choosing a plan, accepting a counterfactual, or natural language NEVER substitutes for H or C.
 * - BOOKED is irreversible; CANCEL NEVER cancels a BOOKED appointment.
 * - Unknown write outcome MUST enter RECONCILING and resolve strictly via authoritative PG receipt.
 */
public final class AgentBookingAuthStateMachine {

    private AgentBookingAuthStateMachine() {}

    public enum BookingStage {
        PREPARING,
        WAIT_HOLD_AUTH,
        HOLD_INTENT,
        WAIT_CONFIRM_AUTH,
        CONFIRM_INTENT,
        RECONCILING,
        BOOKED,
        REJECTED,
        STALE,
        EXPIRED,
        CANCELLED,
        FAILED;

        public boolean isTerminal() {
            return this == BOOKED || this == REJECTED || this == STALE
                || this == EXPIRED || this == CANCELLED || this == FAILED;
        }
    }

    public enum ActionType {
        PREPARE_BOOKING,
        CREATE_HOLD,
        CONFIRM,
        RELEASE_OWN_HOLD
    }

    public enum CommandKind {
        PREPARE_SUCCEEDED,
        PREPARE_FAILED,
        GRANT_HOLD,
        REJECT_HOLD,
        HOLD_COMMITTED,
        HOLD_UNKNOWN,
        HOLD_CONFLICT,
        GRANT_CONFIRM,
        REJECT_CONFIRM,
        CONFIRM_COMMITTED,
        CONFIRM_UNKNOWN,
        CONFIRM_CONFLICT,
        RECONCILE_FOUND_HOLD,
        RECONCILE_FOUND_BOOKED,
        RECONCILE_NOT_FOUND_RETRYABLE,
        RECONCILE_EXHAUSTED,
        EXPIRE,
        STALE_DETECTED,
        CANCEL,
        RELEASE_HOLD_DONE
    }

    public record SourceReadOnlyRef(
        UUID sourceRunId,
        long irVersion,
        String irDigest,
        String policyDigest,
        UUID orderId,
        long orderRevision
    ) {}

    public record BookingState(
        BookingStage stage,
        long stageVersion,
        boolean hasActiveHold,
        boolean holdGrantConsumed,
        boolean confirmGrantConsumed,
        String expectedHoldDigest,
        String expectedConfirmDigest,
        ActionType reconcilingAction,
        int reconcileAttempts
    ) {
        public static BookingState initial() {
            return new BookingState(BookingStage.PREPARING, 1L, false, false, false, null, null, null, 0);
        }
    }

    public record TransitionResult(boolean accepted, String code, BookingState nextState) {}

    /**
     * Pure deterministic reducer for booking execution stage transitions (§2).
     */
    public static TransitionResult reduce(
        BookingState cur, CommandKind cmd, String providedDigest, boolean expiredNow
    ) {
        Objects.requireNonNull(cur, "cur");
        Objects.requireNonNull(cmd, "cmd");

        if (cur.stage().isTerminal()) {
            return new TransitionResult(false, "ALREADY_TERMINAL:" + cur.stage(), cur);
        }

        // CANCEL is allowed from any non-terminal stage; NEVER cancels BOOKED; if holding ACTIVE Hold -> RECONCILING/RELEASE!
        if (cmd == CommandKind.CANCEL) {
            if (cur.stage() == BookingStage.HOLD_INTENT || cur.stage() == BookingStage.CONFIRM_INTENT) {
                return new TransitionResult(true, "CANCEL_REQUIRES_RECONCILE",
                    new BookingState(BookingStage.RECONCILING, cur.stageVersion() + 1, cur.hasActiveHold(),
                        cur.holdGrantConsumed(), cur.confirmGrantConsumed(), null, null,
                        cur.stage() == BookingStage.CONFIRM_INTENT ? ActionType.CONFIRM : ActionType.CREATE_HOLD, 0));
            }
            if (cur.hasActiveHold()) {
                return new TransitionResult(true, "CANCEL_NEEDS_OWN_HOLD_RELEASE",
                    new BookingState(BookingStage.RECONCILING, cur.stageVersion() + 1, true,
                        cur.holdGrantConsumed(), cur.confirmGrantConsumed(), null, null,
                        ActionType.RELEASE_OWN_HOLD, 0));
            }
            return new TransitionResult(true, "CANCELLED",
                new BookingState(BookingStage.CANCELLED, cur.stageVersion() + 1, false,
                    cur.holdGrantConsumed(), cur.confirmGrantConsumed(), null, null, null, 0));
        }

        if (cmd == CommandKind.EXPIRE) {
            if (cur.stage() == BookingStage.WAIT_HOLD_AUTH || cur.stage() == BookingStage.WAIT_CONFIRM_AUTH) {
                return new TransitionResult(true, "EXPIRED",
                    new BookingState(BookingStage.EXPIRED, cur.stageVersion() + 1, false,
                        cur.holdGrantConsumed(), cur.confirmGrantConsumed(), null, null, null, 0));
            }
            return new TransitionResult(false, "EXPIRE_NOT_APPLICABLE:" + cur.stage(), cur);
        }

        if (cmd == CommandKind.STALE_DETECTED) {
            if (cur.stage() == BookingStage.PREPARING || cur.stage() == BookingStage.WAIT_HOLD_AUTH) {
                return new TransitionResult(true, "STALE",
                    new BookingState(BookingStage.STALE, cur.stageVersion() + 1, false,
                        cur.holdGrantConsumed(), cur.confirmGrantConsumed(), null, null, null, 0));
            }
            return new TransitionResult(false, "STALE_NOT_APPLICABLE:" + cur.stage(), cur);
        }

        return switch (cur.stage()) {
            case PREPARING -> switch (cmd) {
                case PREPARE_SUCCEEDED -> new TransitionResult(true, "OK",
                    new BookingState(BookingStage.WAIT_HOLD_AUTH, cur.stageVersion() + 1, false,
                        false, false, providedDigest, null, null, 0));
                case PREPARE_FAILED -> new TransitionResult(true, "FAILED",
                    new BookingState(BookingStage.FAILED, cur.stageVersion() + 1, false,
                        false, false, null, null, null, 0));
                default -> new TransitionResult(false, "ILLEGAL_EDGE:PREPARING->" + cmd, cur);
            };
            case WAIT_HOLD_AUTH -> switch (cmd) {
                case GRANT_HOLD -> {
                    if (expiredNow) {
                        yield new TransitionResult(false, "HOLD_GRANT_EXPIRED", cur);
                    }
                    if (cur.holdGrantConsumed()) {
                        yield new TransitionResult(false, "HOLD_GRANT_ALREADY_CONSUMED", cur);
                    }
                    if (cur.expectedHoldDigest() == null || !cur.expectedHoldDigest().equals(providedDigest)) {
                        yield new TransitionResult(false, "HOLD_DIGEST_MISMATCH", cur);
                    }
                    yield new TransitionResult(true, "OK",
                        new BookingState(BookingStage.HOLD_INTENT, cur.stageVersion() + 1, false,
                            true, false, cur.expectedHoldDigest(), null, ActionType.CREATE_HOLD, 0));
                }
                case REJECT_HOLD -> new TransitionResult(true, "REJECTED",
                    new BookingState(BookingStage.REJECTED, cur.stageVersion() + 1, false,
                        false, false, null, null, null, 0));
                default -> new TransitionResult(false, "ILLEGAL_EDGE:WAIT_HOLD_AUTH->" + cmd, cur);
            };
            case HOLD_INTENT -> switch (cmd) {
                case HOLD_COMMITTED -> new TransitionResult(true, "OK",
                    new BookingState(BookingStage.WAIT_CONFIRM_AUTH, cur.stageVersion() + 1, true,
                        true, false, cur.expectedHoldDigest(), providedDigest, null, 0));
                case HOLD_UNKNOWN -> new TransitionResult(true, "RECONCILING",
                    new BookingState(BookingStage.RECONCILING, cur.stageVersion() + 1, false,
                        true, false, cur.expectedHoldDigest(), null, ActionType.CREATE_HOLD, 0));
                case HOLD_CONFLICT -> new TransitionResult(true, "STALE",
                    new BookingState(BookingStage.STALE, cur.stageVersion() + 1, false,
                        true, false, null, null, null, 0));
                default -> new TransitionResult(false, "ILLEGAL_EDGE:HOLD_INTENT->" + cmd, cur);
            };
            case WAIT_CONFIRM_AUTH -> switch (cmd) {
                case GRANT_CONFIRM -> {
                    if (expiredNow) {
                        yield new TransitionResult(false, "CONFIRM_GRANT_EXPIRED", cur);
                    }
                    if (cur.confirmGrantConsumed()) {
                        yield new TransitionResult(false, "CONFIRM_GRANT_ALREADY_CONSUMED", cur);
                    }
                    if (cur.expectedConfirmDigest() == null || !cur.expectedConfirmDigest().equals(providedDigest)) {
                        yield new TransitionResult(false, "CONFIRM_DIGEST_MISMATCH", cur);
                    }
                    // Reject reusing Hold digest H as Confirm digest C!
                    if (providedDigest.equals(cur.expectedHoldDigest())) {
                        yield new TransitionResult(false, "HOLD_AND_CONFIRM_DIGESTS_NOT_INTERCHANGEABLE", cur);
                    }
                    yield new TransitionResult(true, "OK",
                        new BookingState(BookingStage.CONFIRM_INTENT, cur.stageVersion() + 1, true,
                            true, true, cur.expectedHoldDigest(), cur.expectedConfirmDigest(), ActionType.CONFIRM, 0));
                }
                case REJECT_CONFIRM -> new TransitionResult(true, "REJECT_NEEDS_HOLD_RELEASE",
                    new BookingState(BookingStage.RECONCILING, cur.stageVersion() + 1, true,
                        true, false, cur.expectedHoldDigest(), null, ActionType.RELEASE_OWN_HOLD, 0));
                default -> new TransitionResult(false, "ILLEGAL_EDGE:WAIT_CONFIRM_AUTH->" + cmd, cur);
            };
            case CONFIRM_INTENT -> switch (cmd) {
                case CONFIRM_COMMITTED -> new TransitionResult(true, "BOOKED",
                    new BookingState(BookingStage.BOOKED, cur.stageVersion() + 1, false,
                        true, true, cur.expectedHoldDigest(), cur.expectedConfirmDigest(), null, 0));
                case CONFIRM_UNKNOWN -> new TransitionResult(true, "RECONCILING",
                    new BookingState(BookingStage.RECONCILING, cur.stageVersion() + 1, true,
                        true, true, cur.expectedHoldDigest(), cur.expectedConfirmDigest(), ActionType.CONFIRM, 0));
                case CONFIRM_CONFLICT -> new TransitionResult(true, "EXPIRED",
                    new BookingState(BookingStage.EXPIRED, cur.stageVersion() + 1, false,
                        true, true, cur.expectedHoldDigest(), cur.expectedConfirmDigest(), null, 0));
                default -> new TransitionResult(false, "ILLEGAL_EDGE:CONFIRM_INTENT->" + cmd, cur);
            };
            case RECONCILING -> switch (cmd) {
                case RECONCILE_FOUND_HOLD -> new TransitionResult(true, "RECOVERED_HOLD",
                    new BookingState(BookingStage.WAIT_CONFIRM_AUTH, cur.stageVersion() + 1, true,
                        true, false, cur.expectedHoldDigest(), providedDigest, null, 0));
                case RECONCILE_FOUND_BOOKED -> new TransitionResult(true, "RECOVERED_BOOKED",
                    new BookingState(BookingStage.BOOKED, cur.stageVersion() + 1, false,
                        true, true, cur.expectedHoldDigest(), cur.expectedConfirmDigest(), null, 0));
                case RELEASE_HOLD_DONE -> new TransitionResult(true, "CANCELLED",
                    new BookingState(BookingStage.CANCELLED, cur.stageVersion() + 1, false,
                        cur.holdGrantConsumed(), cur.confirmGrantConsumed(), null, null, null, 0));
                case RECONCILE_NOT_FOUND_RETRYABLE -> {
                    if (cur.reconcileAttempts() >= 3) {
                        yield new TransitionResult(true, "FAILED",
                            new BookingState(BookingStage.FAILED, cur.stageVersion() + 1, cur.hasActiveHold(),
                                cur.holdGrantConsumed(), cur.confirmGrantConsumed(), null, null, null, cur.reconcileAttempts()));
                    }
                    BookingStage retryTarget = cur.reconcilingAction() == ActionType.CONFIRM
                        ? BookingStage.CONFIRM_INTENT : BookingStage.HOLD_INTENT;
                    yield new TransitionResult(true, "RETRY_SAME_KEY",
                        new BookingState(retryTarget, cur.stageVersion() + 1, cur.hasActiveHold(),
                            cur.holdGrantConsumed(), cur.confirmGrantConsumed(),
                            cur.expectedHoldDigest(), cur.expectedConfirmDigest(),
                            cur.reconcilingAction(), cur.reconcileAttempts() + 1));
                }
                case RECONCILE_EXHAUSTED -> new TransitionResult(true, "FAILED",
                    new BookingState(BookingStage.FAILED, cur.stageVersion() + 1, cur.hasActiveHold(),
                        cur.holdGrantConsumed(), cur.confirmGrantConsumed(), null, null, null, cur.reconcileAttempts()));
                default -> new TransitionResult(false, "ILLEGAL_EDGE:RECONCILING->" + cmd, cur);
            };
            default -> new TransitionResult(false, "TERMINAL", cur);
        };
    }

    /** H = SHA256(encode("AG_HOLD_V1", K, S, stageVersion, actionId, planId, v3PlanDigest, domainId, snapshotDigest, viewDigest, expiresAt)) (§3). */
    public static String computeHoldAuthDigestV1(
        TrustedContextKey k, SourceReadOnlyRef s, long stageVersion, String actionId,
        UUID planId, String v3PlanDigest, String domainId, String snapshotDigest,
        String viewDigest, Instant expiresAt
    ) {
        CanonicalEncoder enc = new CanonicalEncoder();
        enc.str("AG_HOLD_V1");
        encodeKeyAndSource(enc, k, s);
        enc.num(stageVersion);
        enc.str(actionId);
        enc.str(planId.toString());
        enc.str(v3PlanDigest);
        enc.str(domainId);
        enc.str(snapshotDigest);
        enc.str(viewDigest);
        enc.micros(expiresAt);
        return enc.sha256Hex();
    }

    /** C = SHA256(encode("AG_CONFIRM_V1", K, S, stageVersion, actionId, H, holdId, holdVersion, holdExpiresAt, confirmViewDigest, expiresAt)) (§3). */
    public static String computeConfirmAuthDigestV1(
        TrustedContextKey k, SourceReadOnlyRef s, long stageVersion, String actionId,
        String holdAuthDigestH, UUID holdId, long holdVersion, Instant holdExpiresAt,
        String confirmViewDigest, Instant expiresAt
    ) {
        CanonicalEncoder enc = new CanonicalEncoder();
        enc.str("AG_CONFIRM_V1");
        encodeKeyAndSource(enc, k, s);
        enc.num(stageVersion);
        enc.str(actionId);
        enc.str(holdAuthDigestH);
        enc.str(holdId.toString());
        enc.num(holdVersion);
        enc.micros(holdExpiresAt);
        enc.str(confirmViewDigest);
        enc.micros(expiresAt);
        return enc.sha256Hex();
    }

    /** W = SHA256(encode("WRITE_V1", K, actionType, actionId)) — excludes worker/fence/attempt (§4). */
    public static String computeWriteOperationKeyV1(TrustedContextKey k, ActionType actionType, String actionId) {
        CanonicalEncoder enc = new CanonicalEncoder();
        enc.str("WRITE_V1");
        enc.str(k.tenantId().toString());
        enc.str(k.principalId().toString());
        enc.str(k.patientId().toString());
        enc.str(k.sessionId().toString());
        enc.str(k.runId().toString());
        enc.str(actionType.name());
        enc.str(actionId);
        return enc.sha256Hex();
    }

    private static void encodeKeyAndSource(CanonicalEncoder enc, TrustedContextKey k, SourceReadOnlyRef s) {
        enc.str(k.tenantId().toString());
        enc.str(k.principalId().toString());
        enc.str(k.patientId().toString());
        enc.str(k.sessionId().toString());
        enc.str(k.runId().toString());
        enc.str(s.sourceRunId().toString());
        enc.num(s.irVersion());
        enc.str(s.irDigest());
        enc.str(s.policyDigest());
        enc.str(s.orderId().toString());
        enc.num(s.orderRevision());
    }
}
