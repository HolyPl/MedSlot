package com.medslot.infrastructure.availability;

import com.medslot.infrastructure.identity.IdentityService.CalendarResourceKind;
import com.medslot.infrastructure.identity.IdentityService.ResourceCombination;
import com.medslot.infrastructure.identity.IdentityService.ResourceSubstitution;
import java.util.*;

/**
 * Pure D15 legality and directed-substitution application shared by management writes and read-only search.
 * It never checks authorization, time, quota or current operating status; callers provide those facts.
 */
public final class CombinationLegality {
    private CombinationLegality() {}

    public record EquipmentNeed(String capabilityCode, int quantity) {}
    public record StaffNeed(String kind, int quantity) {}
    public record Requirements(int roomQuantity, List<EquipmentNeed> equipment, List<StaffNeed> staff) {
        public Requirements {
            Objects.requireNonNull(equipment); Objects.requireNonNull(staff);
            equipment = List.copyOf(equipment); staff = List.copyOf(staff);
        }
    }
    public record SelectedResources(List<UUID> equipmentIds, List<UUID> staffResourceIds, List<UUID> roomIds) {
        public SelectedResources {
            Objects.requireNonNull(equipmentIds); Objects.requireNonNull(staffResourceIds); Objects.requireNonNull(roomIds);
            equipmentIds = List.copyOf(equipmentIds); staffResourceIds = List.copyOf(staffResourceIds); roomIds = List.copyOf(roomIds);
        }
    }
    public record EquipmentFact(Set<String> capabilities) {
        public EquipmentFact { capabilities = Set.copyOf(Objects.requireNonNull(capabilities)); }
    }
    public record StaffFact(String kind, boolean qualifiedForExam, Set<UUID> operatedEquipment) {
        public StaffFact {
            Objects.requireNonNull(kind); Objects.requireNonNull(operatedEquipment);
            operatedEquipment = Set.copyOf(operatedEquipment);
        }
    }
    public record RoomFact(boolean supportsExam, Set<UUID> compatibleEquipment) {
        public RoomFact { compatibleEquipment = Set.copyOf(Objects.requireNonNull(compatibleEquipment)); }
    }
    public record Facts(Map<UUID, EquipmentFact> equipment, Map<UUID, StaffFact> staff, Map<UUID, RoomFact> rooms) {
        public Facts {
            equipment = Map.copyOf(Objects.requireNonNull(equipment));
            staff = Map.copyOf(Objects.requireNonNull(staff));
            rooms = Map.copyOf(Objects.requireNonNull(rooms));
        }
    }
    /** Compatibility marker for management writes which must return Conflict rather than 400. */
    public static final class DuplicatePhysicalUnit extends RuntimeException {}

    /**
     * Full structural + quantity + capability bipartite + staff/exam/equipment qualification + room support/compatibility check.
     */
    public static boolean legal(Requirements needs, SelectedResources selected, Facts facts) {
        if (needs == null || selected == null || facts == null) return false;
        var equipment = selected.equipmentIds();
        var staff = selected.staffResourceIds();
        var rooms = selected.roomIds();
        if (equipment.size() + staff.size() + rooms.size() > 100) return false;
        if (new HashSet<>(equipment).size() != equipment.size()
            || new HashSet<>(staff).size() != staff.size()
            || new HashSet<>(rooms).size() != rooms.size()) return false;
        if (rooms.size() != needs.roomQuantity()) return false;
        long equipmentCount = needs.equipment().stream().mapToLong(EquipmentNeed::quantity).sum();
        if (equipmentCount != equipment.size()) return false;
        var slots = new ArrayList<String>();
        for (var need : needs.equipment()) {
            if (need == null || need.capabilityCode() == null || need.quantity() < 1) return false;
            for (int i = 0; i < need.quantity(); i++) slots.add(need.capabilityCode());
        }
        var capabilities = new ArrayList<Set<String>>();
        for (var id : equipment) {
            var fact = facts.equipment().get(id);
            if (fact == null) return false;
            capabilities.add(fact.capabilities());
        }
        int[] owner = new int[capabilities.size()];
        Arrays.fill(owner, -1);
        for (int slot = 0; slot < slots.size(); slot++) {
            if (!match(slot, slots, capabilities, owner, new boolean[capabilities.size()])) return false;
        }
        var required = new TreeMap<String, Integer>();
        for (var need : needs.staff()) {
            if (need == null || need.kind() == null || need.quantity() < 1) return false;
            required.merge(need.kind(), need.quantity(), Integer::sum);
        }
        var actual = new TreeMap<String, Integer>();
        for (var id : staff) {
            var fact = facts.staff().get(id);
            if (fact == null || !fact.qualifiedForExam()) return false;
            actual.merge(fact.kind(), 1, Integer::sum);
        }
        if (!required.equals(actual)) return false;
        for (var id : rooms) {
            var fact = facts.rooms().get(id);
            if (fact == null || !fact.supportsExam()) return false;
        }
        if (!rooms.isEmpty() && !equipment.isEmpty()) {
            var compatible = new HashSet<UUID>();
            for (var id : rooms) compatible.addAll(facts.rooms().get(id).compatibleEquipment());
            if (!compatible.containsAll(equipment)) return false;
        }
        if (!staff.isEmpty() && !equipment.isEmpty()) {
            var operated = new HashSet<UUID>();
            for (var id : staff) operated.addAll(facts.staff().get(id).operatedEquipment());
            if (!operated.containsAll(equipment)) return false;
        }
        return true;
    }

    /** Distinct physical units must fill distinct capability slots, including multi-capability equipment. */
    private static boolean match(int slot, List<String> slots, List<Set<String>> capabilities, int[] owner, boolean[] seen) {
        for (int unit = 0; unit < owner.length; unit++) {
            if (!seen[unit] && capabilities.get(unit).contains(slots.get(slot))) {
                seen[unit] = true;
                if (owner[unit] < 0 || match(owner[unit], slots, capabilities, owner, seen)) {
                    owner[unit] = slot;
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Applies explicit directed substitutions to one original combination. No reverse/transitive/name inference.
     * Structural misuse throws IllegalArgumentException; duplicate targets collapse units and throw DuplicatePhysicalUnit.
     */
    public static ResourceCombination applySubstitutions(ResourceCombination base, List<ResourceSubstitution> changes) {
        Objects.requireNonNull(base); Objects.requireNonNull(changes);
        var equipment = new ArrayList<>(base.equipmentIds());
        var staff = new ArrayList<>(base.staffResourceIds());
        var changed = new HashSet<String>();
        for (var change : changes) {
            if (change == null || change.resourceKind() == null || change.sourceId() == null || change.targetId() == null
                || !base.id().equals(change.combinationId()) || change.resourceKind() == CalendarResourceKind.ROOM
                || change.sourceId().equals(change.targetId())
                || !changed.add(change.resourceKind() + "/" + change.sourceId())) {
                throw new IllegalArgumentException();
            }
            var selected = change.resourceKind() == CalendarResourceKind.EQUIPMENT ? equipment : staff;
            var original = change.resourceKind() == CalendarResourceKind.EQUIPMENT ? base.equipmentIds() : base.staffResourceIds();
            int position = original.indexOf(change.sourceId());
            if (position < 0) throw new IllegalArgumentException();
            selected.set(position, change.targetId());
        }
        if (new HashSet<>(equipment).size() != equipment.size() || new HashSet<>(staff).size() != staff.size()) {
            throw new DuplicatePhysicalUnit();
        }
        return new ResourceCombination(base.id(), List.copyOf(equipment), List.copyOf(staff), base.roomIds());
    }
}
