package com.medslot.infrastructure.availability;

import com.medslot.domain.availability.TimeInterval;
import com.medslot.infrastructure.identity.IdentityService.CalendarResourceKind;
import com.medslot.infrastructure.identity.IdentityService.OccupationResourceKind;
import com.medslot.infrastructure.identity.ResourceConfiguration.QuotaResourceKind;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

/** Detached and immutable data read from one REPEATABLE READ + READ ONLY database snapshot. */
public final class AvailabilitySnapshot {
    private AvailabilitySnapshot() {}

    public record RuleBinding(UUID itemId, UUID examItemId, UUID ruleRef, String ruleDigest,
                       long sourceVersion, int formatVersion, Instant effectiveAt, String payload) {}

    public record OrderDependencyEdge(UUID itemId, UUID prerequisiteItemId, int minGapSeconds) {}

    public record ConfigProblem(String reason, String dimension, String detail) {}

    public record FrozenOffset(int beforeSeconds, int afterSeconds, int bufferSeconds) {
        public FrozenOffset(int beforeSeconds, int afterSeconds) {
            this(beforeSeconds, afterSeconds, 0);
        }
        /** Total planned tail {@code c + b} used for planned slot occupation {@code [s - p, s + d + c + b)}. */
        public int plannedAfterSeconds() { return Math.addExact(afterSeconds, bufferSeconds); }
        /** Mandatory physical/safety cleanup tail {@code c} ONLY (never includes consumable buffer {@code b}). */
        public int cleanupAfterSeconds() { return afterSeconds; }
    }
    public record EquipmentNeedDef(String capabilityCode, int quantity) {}
    public record StaffNeedDef(String kind, int quantity) {}
    public record FrozenCombination(UUID id, List<UUID> equipmentIds, List<UUID> staffResourceIds, List<UUID> roomIds) {}
    public record FrozenSubstitution(UUID combinationId, CalendarResourceKind resourceKind, UUID sourceId, UUID targetId) {}
    public record FrozenConsumableNeed(UUID consumableId, int quantity) {}
    public record FrozenDependency(UUID prerequisiteExamItemId, int minGapSeconds) {}
    public record FrozenPolicy(String zoneId, LocalDate firstDate, LocalDate lastDate, int minLeadSeconds, int maxLeadSeconds) {}

    public record FrozenRule(
        UUID itemId, UUID examItemId, UUID ruleRef, String ruleDigest,
        long sourceVersion, int formatVersion, Instant effectiveAt,
        Integer durationSeconds, Integer roomQuantity,
        List<EquipmentNeedDef> equipmentNeeds, List<StaffNeedDef> staffNeeds,
        Map<OccupationResourceKind, FrozenOffset> offsets,
        List<FrozenCombination> combinations, List<FrozenSubstitution> substitutions,
        FrozenPolicy policy,
        List<FrozenConsumableNeed> consumableNeeds,
        List<FrozenDependency> dependencies,
        List<ConfigProblem> problems
    ) {}

    public record EquipmentFact(UUID id, long version, String operatingStatus, Set<String> capabilities) {}
    public record StaffFact(UUID resourceId, UUID staffId, String kind, long resourceVersion, long memberVersion,
                     boolean memberActive, String operatingStatus,
                     Set<UUID> qualifiedExams, Set<UUID> qualifiedEquipment) {}
    public record RoomFact(UUID id, long version, String operatingStatus,
                    Set<UUID> supportedExams, Set<UUID> compatibleEquipment) {}
    public record CapacityUnit(UUID id, int index) {}
    public record ConsumableFact(UUID id, long version) {}
    public record QuotaBucketFact(UUID id, QuotaResourceKind kind, UUID resourceId, LocalDate businessDate, String zoneId,
                           int generalCapacity, int reservedCapacity, long version) {}

    public record ResourceKey(CalendarResourceKind kind, UUID resourceId) {
        public static final Comparator<ResourceKey> ORDER = Comparator
            .comparing((ResourceKey k) -> k.kind().name())
            .thenComparing(k -> k.resourceId().toString());
    }
    public record QuotaKey(QuotaResourceKind kind, UUID resourceId, LocalDate businessDate) {}

    public record Snapshot(
        UUID tenantId, UUID orderId, long revision, UUID patientId, Instant asOf,
        List<RuleBinding> bindings,
        List<OrderDependencyEdge> orderDependencies,
        Map<UUID, FrozenRule> rulesByItem,
        Map<UUID, EquipmentFact> equipment,
        Map<UUID, StaffFact> staff,
        Map<UUID, RoomFact> rooms,
        Map<ResourceKey, List<CapacityUnit>> capacityUnits,
        Map<ResourceKey, List<TimeInterval>> configurationWindows,
        Map<UUID, ConsumableFact> consumables,
        Map<QuotaKey, QuotaBucketFact> quotaBuckets,
        Instant readStart,
        Instant readEnd,
        boolean intervalBudgetExceeded,
        long intervalRowsObserved
    ) {}
}
