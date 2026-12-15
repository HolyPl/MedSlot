package com.medslot.infrastructure.availability;

import com.medslot.infrastructure.identity.IdentityService.CalendarResourceKind;
import java.time.Instant;
import java.util.*;

/** Detached, validated read-only search request (identity/tenant authority is the trusted Actor, never request fields). */
public final class ResourceSearchRequest {
    private ResourceSearchRequest() {}

    public record Item(UUID itemId, UUID ruleRef, String ruleDigest,
                       List<UUID> equipmentIds, List<UUID> staffResourceIds) {
        public Item {
            Objects.requireNonNull(itemId); Objects.requireNonNull(ruleRef); Objects.requireNonNull(ruleDigest);
            equipmentIds = equipmentIds == null ? null : List.copyOf(equipmentIds);
            staffResourceIds = staffResourceIds == null ? null : List.copyOf(staffResourceIds);
        }
    }
    public record Substitution(UUID combinationId, CalendarResourceKind resourceKind, UUID sourceId, UUID targetId) {
        public Substitution {
            Objects.requireNonNull(combinationId); Objects.requireNonNull(resourceKind);
            Objects.requireNonNull(sourceId); Objects.requireNonNull(targetId);
        }
    }
    public record Request(UUID orderId, long expectedRevision, List<Item> items,
                          Instant windowStart, Instant windowEnd, List<Substitution> allowedSubstitutions) {
        public Request {
            Objects.requireNonNull(orderId); Objects.requireNonNull(items);
            Objects.requireNonNull(windowStart); Objects.requireNonNull(windowEnd);
            items = List.copyOf(items);
            allowedSubstitutions = allowedSubstitutions == null ? List.of() : List.copyOf(allowedSubstitutions);
        }
    }
}
