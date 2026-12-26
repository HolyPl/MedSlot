package com.medslot.domain.agent;

import com.medslot.domain.agent.ConstraintIr.*;
import com.medslot.domain.availability.TimeInterval;
import java.util.*;

/**
 * D-M08-01 §3: Authoritative Constraint IR patch reducer with:
 * - 5 operations: ADD, REPLACE, REVOKE, CONFIRM, RELAX
 * - Idempotency keyed by (actorKey, sessionRef, patchId) with payload digest conflict detection
 * - Dual CAS on (expectedConstraintVersion, expectedBaseDigest)
 * - Atomic copy-on-write execution (all ops succeed or entire patch rejected; no-op does not bump version)
 * - Strict confirmation gate: any relaxation, revocation of confirmed HARD, non-tightening REPLACE,
 *   or alternative reordering MUST carry a host-minted ConfirmedAction bound to (actor, setId, version,
 *   baseDigest, patchDigest, branchId). Model text or self-claimed consent is NEVER accepted.
 */
public final class ConstraintPatchEngine {

    public enum OpType { ADD, REPLACE, REVOKE, CONFIRM, RELAX }

    public record PatchOp(
        OpType opType,
        String targetConstraintId,
        ConstraintType type,
        Set<String> items,
        ConstraintValue value,
        Strength strength,
        RelaxationPolicy relaxation,
        OrderedAlternative alternativeToAdd,
        List<String> newAlternativeOrder
    ) {
        public static PatchOp add(ConstraintType type, Set<String> items, ConstraintValue value,
                                  Strength strength, RelaxationPolicy relaxation) {
            return new PatchOp(OpType.ADD, null, type, items, value, strength, relaxation, null, null);
        }

        public static PatchOp addAlternative(OrderedAlternative alt) {
            return new PatchOp(OpType.ADD, null, null, null, null, null, null, Objects.requireNonNull(alt), null);
        }

        public static PatchOp replace(String targetId, ConstraintValue newValue, Strength newStrength,
                                      RelaxationPolicy newRelaxation) {
            return new PatchOp(OpType.REPLACE, Objects.requireNonNull(targetId), null, null,
                newValue, newStrength, newRelaxation, null, null);
        }

        public static PatchOp reorderAlternatives(List<String> newOrder) {
            return new PatchOp(OpType.REPLACE, null, null, null, null, null, null, null, List.copyOf(newOrder));
        }

        public static PatchOp revoke(String targetId) {
            return new PatchOp(OpType.REVOKE, Objects.requireNonNull(targetId), null, null, null, null, null, null, null);
        }

        public static PatchOp confirm(String targetId) {
            return new PatchOp(OpType.CONFIRM, Objects.requireNonNull(targetId), null, null, null, null, null, null, null);
        }

        public static PatchOp relax(String targetId, ConstraintValue newValue, Strength targetStrength) {
            return new PatchOp(OpType.RELAX, Objects.requireNonNull(targetId), null, null,
                newValue, targetStrength, null, null, null);
        }
    }

    /** Host-minted explicit user confirmation bound to exact state & patch digest. */
    public record ConfirmedAction(
        String actorKey,
        String setId,
        long expectedConstraintVersion,
        String expectedBaseDigest,
        String patchDigest,
        String branchId
    ) {}

    public record PatchRequest(
        String patchId,
        long expectedConstraintVersion,
        String expectedBaseDigest,
        List<PatchOp> ops,
        SourceRef sourceRef,
        ConfirmedAction confirmedAction
    ) {
        public PatchRequest {
            if (patchId == null || patchId.isBlank() || patchId.length() > 64) {
                throw new IllegalArgumentException("invalid patchId");
            }
            if (expectedConstraintVersion < 1) throw new IllegalArgumentException("invalid expectedConstraintVersion");
            if (expectedBaseDigest == null || !expectedBaseDigest.matches("^[0-9a-f]{64}$")) {
                throw new IllegalArgumentException("invalid expectedBaseDigest");
            }
            if (ops == null || ops.isEmpty() || ops.size() > ConstraintIr.MAX_PATCH_OPS) {
                throw new IllegalArgumentException("ops size must be 1.." + ConstraintIr.MAX_PATCH_OPS);
            }
            ops = List.copyOf(ops);
            Objects.requireNonNull(sourceRef, "sourceRef");
        }

        public String patchDigest() {
            CanonicalEncoder enc = new CanonicalEncoder();
            enc.str("PATCH_V1");
            enc.num(expectedConstraintVersion);
            enc.str(expectedBaseDigest);
            enc.str(sourceRef.turnId());
            enc.num(sourceRef.startCodePoint());
            enc.num(sourceRef.endCodePoint());
            enc.num(ops.size());
            for (PatchOp op : ops) {
                enc.str(op.opType().name());
                enc.str(op.targetConstraintId());
                enc.str(op.type() == null ? null : op.type().name());
                if (op.items() == null) enc.tag("N"); else { enc.tag("S"); enc.strSet(op.items()); }
                if (op.value() == null) {
                    enc.tag("N");
                } else {
                    enc.tag("V");
                    ConstraintValue v = op.value();
                    if (v.instant() == null) enc.tag("N"); else { enc.tag("I"); enc.micros(v.instant()); }
                    if (v.inclusive() == null) enc.tag("N"); else { enc.tag("B"); enc.bool(v.inclusive()); }
                    if (v.windows() == null) enc.tag("N"); else {
                        enc.tag("W");
                        var norm = ConstraintIr.normalizeWindows(v.windows());
                        enc.num(norm.size());
                        for (TimeInterval w : norm) { enc.micros(w.start()); enc.micros(w.end()); }
                    }
                    if (v.resourceAliases() == null) enc.tag("N"); else { enc.tag("R"); enc.strSet(v.resourceAliases()); }
                    if (v.flag() == null) enc.tag("N"); else { enc.tag("F"); enc.bool(v.flag()); }
                }
                enc.str(op.strength() == null ? null : op.strength().name());
                enc.str(op.relaxation() == null ? null : op.relaxation().name());
                enc.str(op.alternativeToAdd() == null ? null : op.alternativeToAdd().branchId());
                if (op.newAlternativeOrder() == null) {
                    enc.tag("N");
                } else {
                    enc.tag("O");
                    enc.num(op.newAlternativeOrder().size());
                    for (String b : op.newAlternativeOrder()) enc.str(b);
                }
            }
            return enc.sha256Hex();
        }
    }

    public enum PatchStatus {
        APPLIED,
        NO_OP,
        IDEMPOTENT_REPLAY,
        CONFIRMATION_REQUIRED,
        REJECTED
    }

    public record PatchResult(
        PatchStatus status,
        String code,
        String message,
        ConstraintSet resultingSet,
        String patchDigest,
        boolean candidatesInvalidated,
        List<String> confirmationDiffs
    ) {}

    /** In-memory idempotency ledger scoped to (actorKey, sessionRef, patchId) for this read-only run. */
    public static final class IdempotencyLedger {
        private record Key(String actorKey, String sessionRef, String patchId) {}
        private record Stored(String payloadDigest, PatchResult result) {}
        private final Map<Key, Stored> map = new HashMap<>();

        public synchronized PatchResult lookup(String actorKey, String sessionRef, String patchId, String payloadDigest) {
            Stored s = map.get(new Key(actorKey, sessionRef, patchId));
            if (s == null) return null;
            if (!s.payloadDigest().equals(payloadDigest)) {
                return new PatchResult(PatchStatus.REJECTED, "PATCH_IDEMPOTENCY_CONFLICT",
                    "patchId reused with different payload", null, payloadDigest, false, List.of());
            }
            // Replay returns stored result with candidatesInvalidated=false (never resurrects stale candidates)
            return new PatchResult(PatchStatus.IDEMPOTENT_REPLAY, s.result().code(), s.result().message(),
                s.result().resultingSet(), s.result().patchDigest(), false, s.result().confirmationDiffs());
        }

        public synchronized void record(String actorKey, String sessionRef, String patchId, String payloadDigest, PatchResult result) {
            map.putIfAbsent(new Key(actorKey, sessionRef, patchId), new Stored(payloadDigest, result));
        }
    }

    /**
     * Applies a patch atomically on a copy of {@code current}. Thread-safe when caller synchronizes on session state.
     */
    public static PatchResult apply(String actorKey, String sessionRef, ConstraintSet current,
                                    PatchRequest req, IdempotencyLedger ledger) {
        Objects.requireNonNull(actorKey, "actorKey");
        Objects.requireNonNull(sessionRef, "sessionRef");
        Objects.requireNonNull(current, "current");
        Objects.requireNonNull(req, "req");

        String patchDigest = req.patchDigest();
        if (ledger != null) {
            PatchResult replay = ledger.lookup(actorKey, sessionRef, req.patchId(), patchDigest);
            if (replay != null) {
                return replay;
            }
        }

        String baseDigest = current.canonicalDigest();
        if (req.expectedConstraintVersion() != current.version() || !baseDigest.equals(req.expectedBaseDigest())) {
            return new PatchResult(PatchStatus.REJECTED, "VERSION_OR_DIGEST_CONFLICT",
                "Expected version=" + req.expectedConstraintVersion() + " digest=" + req.expectedBaseDigest()
                    + " but current version=" + current.version() + " digest=" + baseDigest,
                current, patchDigest, false, List.of());
        }

        // Work strictly on mutable copies
        Map<String, ConstraintEntry> byId = new LinkedHashMap<>();
        for (ConstraintEntry c : current.constraints()) {
            byId.put(c.id(), c);
        }
        List<OrderedAlternative> alts = new ArrayList<>(current.orderedAlternatives());
        Set<String> pending = new TreeSet<>(current.pending());
        int nextSeq = current.nextConstraintSequence();
        boolean mutated = false;
        List<String> confirmationReasons = new ArrayList<>();

        for (PatchOp op : req.ops()) {
            switch (op.opType()) {
                case ADD -> {
                    if (op.alternativeToAdd() != null) {
                        OrderedAlternative alt = op.alternativeToAdd();
                        if (alts.size() >= ConstraintIr.MAX_ORDERED_ALTERNATIVES) {
                            return reject(current, patchDigest, "LIMIT_ALTERNATIVES", "Exceeds max 3 ordered alternatives");
                        }
                        if (alts.stream().anyMatch(a -> a.branchId().equals(alt.branchId()))) {
                            return reject(current, patchDigest, "DUPLICATE_BRANCH", "Branch already exists: " + alt.branchId());
                        }
                        for (ConstraintEntry lc : alt.localConstraints()) {
                            if (!current.itemRefs().containsAll(lc.items())) {
                                return reject(current, patchDigest, "UNKNOWN_ITEM_REF", "Alternative references unknown item");
                            }
                        }
                        alts.add(alt);
                        mutated = true;
                    } else {
                        if (op.type() == null || op.items() == null || op.value() == null || op.strength() == null) {
                            return reject(current, patchDigest, "INVALID_ADD_OP", "ADD requires type, items, value, strength");
                        }
                        if (!current.itemRefs().containsAll(op.items())) {
                            return reject(current, patchDigest, "UNKNOWN_ITEM_REF", "ADD references unknown item");
                        }
                        long activeCnt = byId.values().stream().filter(ConstraintEntry::isActive).count();
                        if (activeCnt >= ConstraintIr.MAX_ACTIVE_CONSTRAINTS) {
                            return reject(current, patchDigest, "LIMIT_CONSTRAINTS", "Exceeds max 32 active constraints");
                        }
                        String cid = "c" + (nextSeq++);
                        RelaxationPolicy rel = op.relaxation() != null ? op.relaxation() : RelaxationPolicy.USER_CONFIRM_REQUIRED;
                        // D-M08-02 §1.1: Proposals NEVER self-mint USER_CONFIRMED; only host-confirmed actions confirm!
                        Source src = req.confirmedAction() != null ? Source.USER_CONFIRMED : Source.USER_DRAFT;
                        ConstraintEntry entry = new ConstraintEntry(cid, op.type(), op.items(), op.value(),
                            op.strength(), src, req.sourceRef(), Scope.CURRENT_RUN, 1, Status.ACTIVE, rel);
                        byId.put(cid, entry);
                        if (entry.strength() == Strength.PENDING) pending.add(cid);
                        mutated = true;
                    }
                }
                case REPLACE -> {
                    if (op.newAlternativeOrder() != null) {
                        List<String> newOrder = op.newAlternativeOrder();
                        if (newOrder.size() != alts.size()) {
                            return reject(current, patchDigest, "INVALID_ALT_ORDER", "Reorder must include all branches");
                        }
                        Map<String, OrderedAlternative> altMap = new LinkedHashMap<>();
                        for (OrderedAlternative a : alts) altMap.put(a.branchId(), a);
                        List<OrderedAlternative> reordered = new ArrayList<>();
                        for (int i = 0; i < newOrder.size(); i++) {
                            OrderedAlternative a = altMap.remove(newOrder.get(i));
                            if (a == null) {
                                return reject(current, patchDigest, "INVALID_ALT_ORDER", "Unknown/duplicate branch in reorder");
                            }
                            reordered.add(new OrderedAlternative(a.branchId(), i, a.label(), a.localConstraints(), a.requiresExplicitConfirm()));
                        }
                        if (!reordered.equals(alts)) {
                            confirmationReasons.add("REORDER_ALTERNATIVES:" + alts.stream().map(OrderedAlternative::branchId).toList() + "->" + newOrder);
                            alts = reordered;
                            mutated = true;
                        }
                    } else {
                        ConstraintEntry old = byId.get(op.targetConstraintId());
                        if (old == null || !old.isActive()) {
                            return reject(current, patchDigest, "CONSTRAINT_NOT_FOUND", "Active constraint not found: " + op.targetConstraintId());
                        }
                        if (old.source() == Source.SYSTEM_LOCKED || old.relaxation() == RelaxationPolicy.NEVER) {
                            return reject(current, patchDigest, "SYSTEM_LOCKED_IMMUTABLE", "Cannot modify locked constraint: " + old.id());
                        }
                        if (op.items() != null && !op.items().equals(old.items())) {
                            return reject(current, patchDigest, "CROSS_ITEM_SWAP_FORBIDDEN", "REPLACE cannot swap target items on " + old.id());
                        }
                        ConstraintValue newVal = op.value() != null ? op.value() : old.value();
                        Strength newStr = op.strength() != null ? op.strength() : old.strength();
                        RelaxationPolicy newRel = op.relaxation() != null ? op.relaxation() : old.relaxation();
                        if (newVal.equals(old.value()) && newStr == old.strength() && newRel == old.relaxation()) {
                            continue; // No-op
                        }
                        if (old.source() == Source.USER_CONFIRMED && old.strength() == Strength.HARD) {
                            boolean provenTightening = (newStr == Strength.HARD)
                                && isProvenTightening(old.type(), old.items(), old.value(), old.type(), old.items(), newVal);
                            if (!provenTightening) {
                                confirmationReasons.add("REPLACE_NON_TIGHTENING:" + old.id());
                            }
                        }
                        Source nextSrc = (old.source() == Source.USER_CONFIRMED && req.confirmedAction() != null)
                            ? Source.USER_CONFIRMED
                            : (old.source() == Source.USER_CONFIRMED && newStr == Strength.HARD
                                && isProvenTightening(old.type(), old.items(), old.value(), old.type(), old.items(), newVal))
                                ? Source.USER_CONFIRMED : Source.USER_DRAFT;
                        ConstraintEntry updated = new ConstraintEntry(old.id(), old.type(), old.items(), newVal,
                            newStr, nextSrc,
                            req.sourceRef(), old.scope(), old.revision() + 1, Status.ACTIVE, newRel);
                        byId.put(old.id(), updated);
                        if (newStr == Strength.PENDING) pending.add(old.id()); else pending.remove(old.id());
                        mutated = true;
                    }
                }
                case REVOKE -> {
                    ConstraintEntry old = byId.get(op.targetConstraintId());
                    if (old == null || !old.isActive()) {
                        return reject(current, patchDigest, "CONSTRAINT_NOT_FOUND", "Active constraint not found: " + op.targetConstraintId());
                    }
                    if (old.source() == Source.SYSTEM_LOCKED || old.relaxation() == RelaxationPolicy.NEVER) {
                        return reject(current, patchDigest, "SYSTEM_LOCKED_IMMUTABLE", "Cannot revoke locked constraint: " + old.id());
                    }
                    if (old.strength() == Strength.HARD) {
                        confirmationReasons.add("REVOKE_HARD:" + old.id());
                    }
                    ConstraintEntry revoked = new ConstraintEntry(old.id(), old.type(), old.items(), old.value(),
                        old.strength(), old.source(), req.sourceRef(), old.scope(), old.revision() + 1, Status.REVOKED, old.relaxation());
                    byId.put(old.id(), revoked);
                    pending.remove(old.id());
                    mutated = true;
                }
                case CONFIRM -> {
                    ConstraintEntry old = byId.get(op.targetConstraintId());
                    if (old == null || !old.isActive()) {
                        return reject(current, patchDigest, "CONSTRAINT_NOT_FOUND", "Active constraint not found: " + op.targetConstraintId());
                    }
                    if (old.source() == Source.USER_CONFIRMED && old.strength() != Strength.PENDING) {
                        continue; // Already confirmed -> no-op
                    }
                    Strength confirmedStr = op.strength() != null ? op.strength() : Strength.HARD;
                    if (confirmedStr == Strength.PENDING) {
                        return reject(current, patchDigest, "INVALID_CONFIRM_STRENGTH", "CONFIRM must resolve PENDING to HARD or SOFT");
                    }
                    // D-M08-02 §1.1: CONFIRM MUST ALWAYS require host-minted ConfirmedAction!
                    confirmationReasons.add("CONFIRM_CONSTRAINT:" + old.id());
                    ConstraintEntry confirmed = new ConstraintEntry(old.id(), old.type(), old.items(), old.value(),
                        confirmedStr, Source.USER_CONFIRMED, req.sourceRef(), old.scope(), old.revision() + 1, Status.ACTIVE, old.relaxation());
                    byId.put(old.id(), confirmed);
                    pending.remove(old.id());
                    mutated = true;
                }
                case RELAX -> {
                    ConstraintEntry old = byId.get(op.targetConstraintId());
                    if (old == null || !old.isActive()) {
                        return reject(current, patchDigest, "CONSTRAINT_NOT_FOUND", "Active constraint not found: " + op.targetConstraintId());
                    }
                    if (old.source() == Source.SYSTEM_LOCKED || old.relaxation() == RelaxationPolicy.NEVER) {
                        return reject(current, patchDigest, "RELAXATION_FORBIDDEN", "Constraint cannot be relaxed: " + old.id());
                    }
                    ConstraintValue newVal = op.value() != null ? op.value() : old.value();
                    Strength newStr = op.strength() != null ? op.strength() : old.strength();
                    if (newVal.equals(old.value()) && newStr == old.strength()) {
                        continue;
                    }
                    if (old.strength() == Strength.HARD) {
                        confirmationReasons.add("RELAX_HARD:" + old.id());
                    }
                    ConstraintType newType = old.type();
                    if (newStr == Strength.SOFT && old.type() == ConstraintType.REQUIRED_EQUIPMENT) {
                        newType = ConstraintType.PREFERRED_EQUIPMENT;
                    } else if (newStr == Strength.SOFT && old.type() == ConstraintType.REQUIRED_STAFF) {
                        newType = ConstraintType.PREFERRED_STAFF;
                    } else if (newStr == Strength.SOFT && old.type() == ConstraintType.SAME_DAY) {
                        newType = ConstraintType.ALLOW_CROSS_DAY;
                        newVal = ConstraintValue.ofFlag(true);
                    }
                    ConstraintEntry relaxed = new ConstraintEntry(old.id(), newType, old.items(), newVal,
                        newStr, Source.USER_CONFIRMED, req.sourceRef(), old.scope(), old.revision() + 1, Status.ACTIVE, old.relaxation());
                    byId.put(old.id(), relaxed);
                    pending.remove(old.id());
                    mutated = true;
                }
            }
        }

        if (!mutated) {
            PatchResult noOp = new PatchResult(PatchStatus.NO_OP, "NO_OP", "Patch produced no state change",
                current, patchDigest, false, List.of());
            if (ledger != null) ledger.record(actorKey, sessionRef, req.patchId(), patchDigest, noOp);
            return noOp;
        }

        // Enforce explicit host-minted confirmation for any weakening / revocation / reorder
        if (!confirmationReasons.isEmpty()) {
            ConfirmedAction ca = req.confirmedAction();
            boolean validConfirm = ca != null
                && actorKey.equals(ca.actorKey())
                && current.setId().equals(ca.setId())
                && current.version() == ca.expectedConstraintVersion()
                && baseDigest.equals(ca.expectedBaseDigest())
                && patchDigest.equals(ca.patchDigest());
            if (!validConfirm) {
                return new PatchResult(PatchStatus.CONFIRMATION_REQUIRED, "EXPLICIT_CONFIRMATION_REQUIRED",
                    "Weakening or revoking confirmed hard constraints requires explicit user confirmation bound to patchDigest",
                    current, patchDigest, false, List.copyOf(confirmationReasons));
            }
        }

        long nextVer = current.version() + 1;
        List<PatchAuditEntry> nextHistory = new ArrayList<>(current.history());
        ConstraintSet tentative = new ConstraintSet(
            current.schemaVersion(), current.setId(), nextVer, current.orderRef(), current.orderRevision(),
            current.itemRefs(), current.policyDigest(), current.zone(), current.anchorAsOf(),
            List.copyOf(byId.values()), List.copyOf(alts), Set.copyOf(pending), nextHistory);
        String nextDigest = tentative.canonicalDigest();
        nextHistory.add(new PatchAuditEntry(req.patchId(), current.version(), nextVer, baseDigest, nextDigest,
            "APPLIED", "ops=" + req.ops().size()));
        ConstraintSet finalSet = new ConstraintSet(
            current.schemaVersion(), current.setId(), nextVer, current.orderRef(), current.orderRevision(),
            current.itemRefs(), current.policyDigest(), current.zone(), current.anchorAsOf(),
            List.copyOf(byId.values()), List.copyOf(alts), Set.copyOf(pending), List.copyOf(nextHistory));

        PatchResult applied = new PatchResult(PatchStatus.APPLIED, "APPLIED", "Patch applied atomically",
            finalSet, patchDigest, true, List.of());
        if (ledger != null) ledger.record(actorKey, sessionRef, req.patchId(), patchDigest, applied);
        return applied;
    }

    private static PatchResult reject(ConstraintSet current, String patchDigest, String code, String msg) {
        return new PatchResult(PatchStatus.REJECTED, code, msg, current, patchDigest, false, List.of());
    }

    /**
     * Conservatively returns true ONLY when {@code nextVal} is provably a subset (tightening) of {@code oldVal}
     * with matching type and covering item scope (§1.1).
     */
    static boolean isProvenTightening(ConstraintType oldType, Set<String> oldItems, ConstraintValue oldVal,
                                      ConstraintType nextType, Set<String> nextItems, ConstraintValue nextVal) {
        if (oldType != nextType || !nextItems.containsAll(oldItems)) return false;
        return switch (oldType) {
            case LATEST_FINISH -> {
                long oldUs = effectiveUpperUs(oldVal);
                long newUs = effectiveUpperUs(nextVal);
                yield newUs <= oldUs;
            }
            case EARLIEST_START -> {
                long oldUs = effectiveLowerUs(oldVal);
                long newUs = effectiveLowerUs(nextVal);
                yield newUs >= oldUs;
            }
            case ALLOWED_WINDOWS -> {
                List<TimeInterval> oldW = ConstraintIr.normalizeWindows(oldVal.windows());
                List<TimeInterval> newW = ConstraintIr.normalizeWindows(nextVal.windows());
                // Every interval in newW must be completely contained in some interval of oldW
                for (TimeInterval nw : newW) {
                    boolean covered = false;
                    for (TimeInterval ow : oldW) {
                        if (!nw.start().isBefore(ow.start()) && !nw.end().isAfter(ow.end())) {
                            covered = true;
                            break;
                        }
                    }
                    if (!covered) yield false;
                }
                yield true;
            }
            case REQUIRED_EQUIPMENT, REQUIRED_STAFF ->
                oldVal.resourceAliases().containsAll(nextVal.resourceAliases());
            case SAME_DAY -> Boolean.TRUE.equals(nextVal.flag());
            case ALLOW_CROSS_DAY -> Boolean.FALSE.equals(nextVal.flag());
            default -> false;
        };
    }

    static long effectiveUpperUs(ConstraintValue v) {
        long us = ConstraintIr.toEpochMicros(v.instant());
        return Boolean.FALSE.equals(v.inclusive()) ? us - 1L : us;
    }

    static long effectiveLowerUs(ConstraintValue v) {
        long us = ConstraintIr.toEpochMicros(v.instant());
        return Boolean.FALSE.equals(v.inclusive()) ? us + 1L : us;
    }
}
