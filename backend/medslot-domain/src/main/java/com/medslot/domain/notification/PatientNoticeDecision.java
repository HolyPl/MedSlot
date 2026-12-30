package com.medslot.domain.notification;

import java.time.Instant;
import java.util.Objects;

/** Pure delivery decision. Callers must resolve a locked authoritative topic, never the MQ payload. */
public final class PatientNoticeDecision {
    private PatientNoticeDecision() {}

    public enum Action { DELIVER, CORRECT, SUPPRESS, RETRY, DEAD }
    public enum Reason { CURRENT, REPLACED, DUPLICATE, EXPIRED, SUPERSEDED, AUTHORITY_UNAVAILABLE, INVALID_SOURCE }
    /** factKey identifies a semantic business transition, so A -> B -> A has three distinct keys. */
    public record Fact(String factKey, Instant invitationExpiresAt) {
        public Fact {
            if (factKey == null || factKey.isBlank()) throw new IllegalArgumentException("factKey required");
        }
    }
    public record Decision(Action action, Reason reason) {}

    public static Decision decide(boolean validSource, boolean authorityAvailable,
                                  Fact current, String lastDeliveredFactKey, Instant lockedNow) {
        Objects.requireNonNull(lockedNow, "lockedNow");
        if (!validSource) return new Decision(Action.DEAD, Reason.INVALID_SOURCE);
        if (!authorityAvailable) return new Decision(Action.RETRY, Reason.AUTHORITY_UNAVAILABLE);
        if (current == null) return new Decision(Action.SUPPRESS, Reason.SUPERSEDED);
        if (current.invitationExpiresAt() != null && !lockedNow.isBefore(current.invitationExpiresAt()))
            return new Decision(Action.SUPPRESS, Reason.EXPIRED);
        if (current.factKey().equals(lastDeliveredFactKey)) return new Decision(Action.SUPPRESS, Reason.DUPLICATE);
        return lastDeliveredFactKey == null
            ? new Decision(Action.DELIVER, Reason.CURRENT)
            : new Decision(Action.CORRECT, Reason.REPLACED);
    }
}
