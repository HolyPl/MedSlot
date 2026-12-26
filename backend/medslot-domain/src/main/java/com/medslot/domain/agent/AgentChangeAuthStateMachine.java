package com.medslot.domain.agent;

import com.medslot.domain.agent.ConstraintIr.CanonicalEncoder;
import java.time.Instant;
import java.util.*;

/**
 * D-M08-04 r1 §2 & §4: Pure in-memory deterministic intent classification, target-set validation,
 * appointment change/cancel authorization state machine, and canonical domain-separated digests
 * (CHANGE_SOURCE_V1 P, CHANGE_VIEW_V1 V, AG_CHANGE_V1 G, AG_CHANGE_WRITE_V1 W).
 *
 * <p>Hard invariants:
 * - STOP_RUN ONLY stops the Agent Run and NEVER cancels or modifies a formal appointment.
 * - Partial cancellation of a subset of cancellable tasks MUST enter NEEDS_CLARIFICATION (never silently expand!).
 * - Every applied change requires a unique matching explicit grant G; new-order H/C digests are never accepted.
 * - Terminal states (CHANGE_APPLIED, REJECTED, STOPPED, EXPIRED, STALE, CONFLICT, UNKNOWN) never reopen.
 */
public final class AgentChangeAuthStateMachine {

    private AgentChangeAuthStateMachine() {}

    public enum ChangeIntent {
        QUERY,
        RESCHEDULE,
        CANCEL_APPOINTMENT,
        STOP_RUN,
        CLARIFY
    }

    public enum ChangeAction {
        RESCHEDULE,
        CANCEL
    }

    public enum ChangeStage {
        INIT,
        NEEDS_CLARIFICATION,
        PREVIEW_READY,
        AWAITING_EXPLICIT_CONFIRMATION,
        AUTHORIZED_INTENT,
        RECONCILING,
        CHANGE_APPLIED,
        REJECTED,
        STOPPED,
        EXPIRED,
        STALE,
        CONFLICT,
        UNKNOWN;

        public boolean isTerminal() {
            return this == CHANGE_APPLIED || this == REJECTED || this == STOPPED
                || this == EXPIRED || this == STALE || this == CONFLICT || this == UNKNOWN;
        }
    }

    public enum ChangeCommand {
        REQUIRE_CLARIFICATION,
        PREVIEW_GENERATED,
        PRESENT_CHALLENGE,
        CONFIRM_GRANT,
        REJECT_GRANT,
        STOP_RUN,
        COMMIT_APPLIED,
        COMMIT_UNKNOWN,
        COMMIT_CONFLICT,
        RECONCILE_FOUND_APPLIED,
        RECONCILE_NOT_FOUND_RETRY,
        RECONCILE_UNKNOWN_OR_EXHAUSTED,
        EXPIRE,
        STALE_OR_PROPOSAL_CHANGED
    }

    public record TaskSnapshot(
        UUID taskId,
        long version,
        String status, // SCHEDULED, WAITING, IN_SERVICE, COMPLETED, CANCELLED, NO_SHOW
        boolean atRisk,
        boolean checkedIn
    ) {}

    public record TargetValidationResult(
        boolean valid,
        boolean needsClarification,
        String code,
        Set<UUID> targetSetM,
        Set<UUID> fixedSetF
    ) {}

    /**
     * §2 Target-set validation:
     * - CANCEL: rejects if any task is AT_RISK or IN_SERVICE; requires M == ALL SCHEDULED/WAITING tasks (non-empty);
     *   if caller requested a proper subset of cancellable tasks -> NEEDS_CLARIFICATION (never silently expand!).
     * - RESCHEDULE: M must be non-empty, no duplicates, all belong to appointment, each SCHEDULED and !atRisk; F = T \ M.
     */
    public static TargetValidationResult validateTargetSet(
        ChangeAction action, List<TaskSnapshot> allTasks, List<UUID> requestedTargetIds
    ) {
        Objects.requireNonNull(action, "action");
        if (allTasks == null || allTasks.isEmpty()) {
            return new TargetValidationResult(false, false, "EMPTY_APPOINTMENT_TASKS", Set.of(), Set.of());
        }
        Map<UUID, TaskSnapshot> byId = new LinkedHashMap<>();
        for (TaskSnapshot t : allTasks) {
            byId.put(t.taskId(), t);
        }

        if (action == ChangeAction.CANCEL) {
            for (TaskSnapshot t : allTasks) {
                if (t.atRisk()) {
                    return new TargetValidationResult(false, false, "CANCEL_BLOCKED_AT_RISK", Set.of(), Set.of());
                }
                if ("IN_SERVICE".equals(t.status())) {
                    return new TargetValidationResult(false, false, "CANCEL_BLOCKED_IN_SERVICE", Set.of(), Set.of());
                }
            }
            Set<UUID> cancellable = new LinkedHashSet<>();
            Set<UUID> fixed = new LinkedHashSet<>();
            for (TaskSnapshot t : allTasks) {
                if ("SCHEDULED".equals(t.status()) || "WAITING".equals(t.status())) {
                    cancellable.add(t.taskId());
                } else {
                    fixed.add(t.taskId());
                }
            }
            if (cancellable.isEmpty()) {
                return new TargetValidationResult(false, false, "NO_CANCELLABLE_TASKS", Set.of(), Set.copyOf(fixed));
            }
            if (requestedTargetIds != null && !requestedTargetIds.isEmpty()) {
                Set<UUID> reqSet = new LinkedHashSet<>(requestedTargetIds);
                if (reqSet.size() != requestedTargetIds.size()) {
                    return new TargetValidationResult(false, false, "DUPLICATE_TARGET_TASK", Set.of(), Set.of());
                }
                for (UUID id : reqSet) {
                    if (!byId.containsKey(id)) {
                        return new TargetValidationResult(false, false, "TASK_NOT_IN_APPOINTMENT", Set.of(), Set.of());
                    }
                    if (!cancellable.contains(id)) {
                        return new TargetValidationResult(false, false, "TASK_NOT_CANCELLABLE", Set.of(), Set.of());
                    }
                }
                if (!reqSet.equals(cancellable)) {
                    // Partial cancel of subset MUST clarify and NEVER silently expand!
                    return new TargetValidationResult(false, true, "PARTIAL_CANCEL_REQUIRES_CLARIFICATION",
                        Set.copyOf(reqSet), Set.copyOf(fixed));
                }
            }
            return new TargetValidationResult(true, false, "OK", Set.copyOf(cancellable), Set.copyOf(fixed));
        }

        // RESCHEDULE
        if (requestedTargetIds == null || requestedTargetIds.isEmpty()) {
            return new TargetValidationResult(false, true, "RESCHEDULE_EMPTY_TARGET_NEEDS_CLARIFICATION", Set.of(), Set.of());
        }
        Set<UUID> m = new LinkedHashSet<>();
        for (UUID id : requestedTargetIds) {
            if (!m.add(id)) {
                return new TargetValidationResult(false, false, "DUPLICATE_TARGET_TASK", Set.of(), Set.of());
            }
            TaskSnapshot t = byId.get(id);
            if (t == null) {
                return new TargetValidationResult(false, false, "TASK_NOT_IN_APPOINTMENT", Set.of(), Set.of());
            }
            if (!"SCHEDULED".equals(t.status())) {
                return new TargetValidationResult(false, false, "TASK_NOT_SCHEDULED:" + t.status(), Set.of(), Set.of());
            }
            if (t.atRisk()) {
                return new TargetValidationResult(false, false, "RESCHEDULE_BLOCKED_AT_RISK", Set.of(), Set.of());
            }
        }
        Set<UUID> f = new LinkedHashSet<>(byId.keySet());
        f.removeAll(m);
        return new TargetValidationResult(true, false, "OK", Set.copyOf(m), Set.copyOf(f));
    }

    public record ChangeState(
        ChangeStage stage,
        long version,
        ChangeAction action,
        String expectedGrantG,
        boolean grantConsumed,
        boolean appointmentMutated,
        int businessAttempts
    ) {
        public static ChangeState initial(ChangeAction action) {
            return new ChangeState(ChangeStage.INIT, 1L, action, null, false, false, 0);
        }
    }

    public record ChangeTransition(boolean accepted, String code, ChangeState nextState) {}

    /**
     * Pure deterministic reducer for appointment change/cancel authorization (§2).
     */
    public static ChangeTransition reduce(
        ChangeState cur, ChangeCommand cmd, String providedGrantG, boolean expiredNow
    ) {
        Objects.requireNonNull(cur, "cur");
        Objects.requireNonNull(cmd, "cmd");

        if (cur.stage().isTerminal()) {
            return new ChangeTransition(false, "ALREADY_TERMINAL:" + cur.stage(), cur);
        }

        if (cmd == ChangeCommand.STOP_RUN) {
            // STOP_RUN NEVER cancels or mutates the formal appointment!
            if (cur.stage() == ChangeStage.AUTHORIZED_INTENT) {
                return new ChangeTransition(true, "STOP_REQUIRES_RECONCILE",
                    new ChangeState(ChangeStage.RECONCILING, cur.version() + 1, cur.action(),
                        cur.expectedGrantG(), cur.grantConsumed(), cur.appointmentMutated(), cur.businessAttempts()));
            }
            return new ChangeTransition(true, "STOPPED_NO_APPT_MUTATION",
                new ChangeState(ChangeStage.STOPPED, cur.version() + 1, cur.action(),
                    null, cur.grantConsumed(), false, cur.businessAttempts()));
        }

        if (cmd == ChangeCommand.EXPIRE) {
            if (cur.stage() == ChangeStage.PREVIEW_READY || cur.stage() == ChangeStage.AWAITING_EXPLICIT_CONFIRMATION) {
                return new ChangeTransition(true, "EXPIRED",
                    new ChangeState(ChangeStage.EXPIRED, cur.version() + 1, cur.action(),
                        null, false, false, cur.businessAttempts()));
            }
            return new ChangeTransition(false, "EXPIRE_NOT_APPLICABLE:" + cur.stage(), cur);
        }

        if (cmd == ChangeCommand.STALE_OR_PROPOSAL_CHANGED) {
            if (cur.stage() == ChangeStage.PREVIEW_READY || cur.stage() == ChangeStage.AWAITING_EXPLICIT_CONFIRMATION) {
                return new ChangeTransition(true, "STALE_INVALIDATED_CHALLENGE",
                    new ChangeState(ChangeStage.STALE, cur.version() + 1, cur.action(),
                        null, false, false, cur.businessAttempts()));
            }
            return new ChangeTransition(false, "STALE_NOT_APPLICABLE:" + cur.stage(), cur);
        }

        return switch (cur.stage()) {
            case INIT -> switch (cmd) {
                case REQUIRE_CLARIFICATION -> new ChangeTransition(true, "NEEDS_CLARIFICATION",
                    new ChangeState(ChangeStage.NEEDS_CLARIFICATION, cur.version() + 1, cur.action(), null, false, false, 0));
                case PREVIEW_GENERATED -> new ChangeTransition(true, "PREVIEW_READY",
                    new ChangeState(ChangeStage.PREVIEW_READY, cur.version() + 1, cur.action(), null, false, false, 0));
                default -> new ChangeTransition(false, "ILLEGAL:INIT->" + cmd, cur);
            };
            case NEEDS_CLARIFICATION -> switch (cmd) {
                case PREVIEW_GENERATED -> new ChangeTransition(true, "PREVIEW_READY",
                    new ChangeState(ChangeStage.PREVIEW_READY, cur.version() + 1, cur.action(), null, false, false, 0));
                default -> new ChangeTransition(false, "ILLEGAL:NEEDS_CLARIFICATION->" + cmd, cur);
            };
            case PREVIEW_READY -> switch (cmd) {
                case PRESENT_CHALLENGE -> {
                    if (providedGrantG == null || providedGrantG.length() != 64) {
                        yield new ChangeTransition(false, "INVALID_GRANT_DIGEST", cur);
                    }
                    yield new ChangeTransition(true, "AWAITING_CONFIRM",
                        new ChangeState(ChangeStage.AWAITING_EXPLICIT_CONFIRMATION, cur.version() + 1,
                            cur.action(), providedGrantG, false, false, 0));
                }
                default -> new ChangeTransition(false, "ILLEGAL:PREVIEW_READY->" + cmd, cur);
            };
            case AWAITING_EXPLICIT_CONFIRMATION -> switch (cmd) {
                case CONFIRM_GRANT -> {
                    if (expiredNow) yield new ChangeTransition(false, "GRANT_EXPIRED", cur);
                    if (cur.grantConsumed()) yield new ChangeTransition(false, "GRANT_ALREADY_CONSUMED", cur);
                    if (cur.expectedGrantG() == null || !cur.expectedGrantG().equals(providedGrantG)) {
                        yield new ChangeTransition(false, "GRANT_DIGEST_MISMATCH", cur);
                    }
                    yield new ChangeTransition(true, "AUTHORIZED",
                        new ChangeState(ChangeStage.AUTHORIZED_INTENT, cur.version() + 1,
                            cur.action(), cur.expectedGrantG(), false, false, 0));
                }
                case REJECT_GRANT -> new ChangeTransition(true, "REJECTED",
                    new ChangeState(ChangeStage.REJECTED, cur.version() + 1, cur.action(), null, false, false, 0));
                default -> new ChangeTransition(false, "ILLEGAL:AWAITING_CONFIRM->" + cmd, cur);
            };
            case AUTHORIZED_INTENT -> switch (cmd) {
                case COMMIT_APPLIED -> new ChangeTransition(true, "CHANGE_APPLIED",
                    new ChangeState(ChangeStage.CHANGE_APPLIED, cur.version() + 1, cur.action(),
                        cur.expectedGrantG(), true, true, Math.min(3, cur.businessAttempts() + 1)));
                case COMMIT_UNKNOWN -> new ChangeTransition(true, "RECONCILING",
                    new ChangeState(ChangeStage.RECONCILING, cur.version() + 1, cur.action(),
                        cur.expectedGrantG(), cur.grantConsumed(), false, Math.min(3, cur.businessAttempts() + 1)));
                case COMMIT_CONFLICT -> new ChangeTransition(true, "CONFLICT",
                    new ChangeState(ChangeStage.CONFLICT, cur.version() + 1, cur.action(),
                        cur.expectedGrantG(), false, false, Math.min(3, cur.businessAttempts() + 1)));
                default -> new ChangeTransition(false, "ILLEGAL:AUTHORIZED_INTENT->" + cmd, cur);
            };
            case RECONCILING -> switch (cmd) {
                case RECONCILE_FOUND_APPLIED -> new ChangeTransition(true, "CHANGE_APPLIED",
                    new ChangeState(ChangeStage.CHANGE_APPLIED, cur.version() + 1, cur.action(),
                        cur.expectedGrantG(), true, true, cur.businessAttempts()));
                case RECONCILE_NOT_FOUND_RETRY -> {
                    if (expiredNow || cur.businessAttempts() >= 3) {
                        yield new ChangeTransition(true, "UNKNOWN",
                            new ChangeState(ChangeStage.UNKNOWN, cur.version() + 1, cur.action(),
                                cur.expectedGrantG(), cur.grantConsumed(), false, cur.businessAttempts()));
                    }
                    yield new ChangeTransition(true, "RETRY_SAME_KEY",
                        new ChangeState(ChangeStage.AUTHORIZED_INTENT, cur.version() + 1, cur.action(),
                            cur.expectedGrantG(), false, false, cur.businessAttempts()));
                }
                case RECONCILE_UNKNOWN_OR_EXHAUSTED -> new ChangeTransition(true, "UNKNOWN",
                    new ChangeState(ChangeStage.UNKNOWN, cur.version() + 1, cur.action(),
                        cur.expectedGrantG(), cur.grantConsumed(), false, cur.businessAttempts()));
                default -> new ChangeTransition(false, "ILLEGAL:RECONCILING->" + cmd, cur);
            };
            default -> new ChangeTransition(false, "TERMINAL", cur);
        };
    }

    // =========================================================================
    // §4 Domain-Separated Canonical Encodings (P, V, G, W)
    // =========================================================================

    public record ChangeContextKey(
        UUID tenantId, UUID principalId, UUID patientId, UUID sessionId, UUID runId,
        UUID appointmentId, UUID holdId, UUID orderId, long orderRevision
    ) {}

    /** P = hash("CHANGE_SOURCE_V1", K, action, appointmentVersion, sorted(taskId,version,state), M, F, policyDigest, constraintDigest, branch, window, proposalVersion) */
    public static String computeChangeSourceDigestP(
        ChangeContextKey k, ChangeAction action, long appointmentVersion,
        List<TaskSnapshot> tasks, Set<UUID> targetM, Set<UUID> fixedF,
        String policyDigest, String constraintDigest, String branch,
        Instant windowStart, Instant windowEnd, long proposalVersion
    ) {
        CanonicalEncoder enc = new CanonicalEncoder();
        enc.str("CHANGE_SOURCE_V1");
        encodeContextKey(enc, k);
        enc.str(action.name());
        enc.num(appointmentVersion);
        List<TaskSnapshot> sortedTasks = new ArrayList<>(tasks);
        sortedTasks.sort(Comparator.comparing(t -> t.taskId().toString()));
        enc.num(sortedTasks.size());
        for (TaskSnapshot t : sortedTasks) {
            enc.str(t.taskId().toString());
            enc.num(t.version());
            enc.str(t.status());
            enc.str(Boolean.toString(t.atRisk()));
        }
        encodeSortedUuids(enc, targetM);
        encodeSortedUuids(enc, fixedF);
        enc.str(policyDigest);
        enc.str(constraintDigest);
        enc.str(branch);
        if (windowStart != null) enc.micros(windowStart); else enc.str("NULL");
        if (windowEnd != null) enc.micros(windowEnd); else enc.str("NULL");
        enc.num(proposalVersion);
        return enc.sha256Hex();
    }

    /** V = hash("CHANGE_VIEW_V1", P, canonicalTrustedView) */
    public static String computeChangeViewDigestV(String sourceDigestP, String canonicalTrustedView) {
        CanonicalEncoder enc = new CanonicalEncoder();
        enc.str("CHANGE_VIEW_V1");
        enc.str(sourceDigestP);
        enc.str(canonicalTrustedView);
        return enc.sha256Hex();
    }

    /** G = hash("AG_CHANGE_V1", P, V, action, changeId, changeDigest, actionId, decisionVersion, sessionRef, E) */
    public static String computeChangeGrantDigestG(
        String sourceDigestP, String viewDigestV, ChangeAction action,
        UUID changeId, String changeDigest, String actionId, long decisionVersion,
        UUID sessionRef, Instant expiresAtE
    ) {
        CanonicalEncoder enc = new CanonicalEncoder();
        enc.str("AG_CHANGE_V1");
        enc.str(sourceDigestP);
        enc.str(viewDigestV);
        enc.str(action.name());
        enc.str(changeId.toString());
        enc.str(changeDigest);
        enc.str(actionId);
        enc.num(decisionVersion);
        enc.str(sessionRef.toString());
        enc.micros(expiresAtE);
        return enc.sha256Hex();
    }

    /** W = hash("AG_CHANGE_WRITE_V1", K, action, actionId, G) */
    public static String computeChangeWriteKeyW(
        ChangeContextKey k, ChangeAction action, String actionId, String grantDigestG
    ) {
        CanonicalEncoder enc = new CanonicalEncoder();
        enc.str("AG_CHANGE_WRITE_V1");
        encodeContextKey(enc, k);
        enc.str(action.name());
        enc.str(actionId);
        enc.str(grantDigestG);
        return enc.sha256Hex();
    }

    private static void encodeContextKey(CanonicalEncoder enc, ChangeContextKey k) {
        enc.str(k.tenantId().toString());
        enc.str(k.principalId().toString());
        enc.str(k.patientId().toString());
        enc.str(k.sessionId().toString());
        enc.str(k.runId().toString());
        enc.str(k.appointmentId().toString());
        enc.str(k.holdId().toString());
        enc.str(k.orderId().toString());
        enc.num(k.orderRevision());
    }

    private static void encodeSortedUuids(CanonicalEncoder enc, Set<UUID> ids) {
        List<String> sorted = ids.stream().map(UUID::toString).sorted().toList();
        enc.num(sorted.size());
        for (String s : sorted) enc.str(s);
    }
}
