package com.medslot.infrastructure.availability;

import com.medslot.domain.availability.SingleExamTimeVerifier;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.infrastructure.availability.AvailabilityFacts.*;
import com.medslot.infrastructure.availability.AvailabilitySnapshot.*;
import com.medslot.infrastructure.availability.ResourceSearchRequest.Substitution;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.CalendarResourceKind;
import com.medslot.infrastructure.identity.IdentityService.OccupationResourceKind;
import com.medslot.infrastructure.identity.ResourceConfiguration.QuotaResourceKind;
import java.time.*;
import java.util.*;

/**
 * Independent deterministic full-order schedule verifier (r3 §8.2).
 * Verifies a concrete multi-item schedule directly against frozen rules, current capabilities/qualifications/safety,
 * V38 order DAG + min_gap_seconds, per-unit and patient offset intervals, external facts, and aggregated
 * stock/general-quota balances. Never relies on search generator output and never leaks conflicting patient IDs.
 */
public final class FixedScheduleVerifier {
    private FixedScheduleVerifier() {}

    public enum Outcome { VALID, REJECTED, STALE, UNKNOWN }

    public record UnitChoice(CalendarResourceKind resourceKind, UUID resourceId, UUID unitId) {}

    public record ItemAssignment(
        UUID itemId,
        UUID ruleRef,
        String ruleDigest,
        UUID combinationId,
        List<Substitution> substitutions,
        List<UnitChoice> units,
        Instant serviceStart
    ) {}

    public record ExpectedVersions(
        Map<ResourceKey, Long> parentResourceVersions,
        Map<UUID, Long> staffMemberVersions,
        Map<UUID, Long> consumableVersions,
        Map<UUID, Long> quotaDefinitionVersions,
        Map<UUID, Long> stockBalanceVersions,
        Map<UUID, Long> quotaUsageVersions,
        Map<OccupancyDayKey, Long> occupancyDayVersions
    ) {
        public static ExpectedVersions empty() {
            return new ExpectedVersions(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
        }
    }

    public record ScheduleInput(
        UUID tenantId,
        UUID orderId,
        long expectedRevision,
        UUID patientId,
        Instant windowStart,
        Instant windowEnd,
        List<Substitution> allowedSubstitutions,
        List<ItemAssignment> items,
        ExpectedVersions expectedVersions
    ) {}

    public record Violation(UUID itemId, String category, String detail) {}

    public record VerificationResult(
        Outcome outcome,
        List<Violation> violations,
        List<String> missingSources,
        List<String> staleDetails
    ) {}

    private record SpanEntry(UUID itemId, Instant start, Instant end) {}

    public static VerificationResult verify(Snapshot snapshot, AuthorityFacts facts,
                                            ScheduleInput input, SearchBudgets budgets) {
        Objects.requireNonNull(snapshot);
        Objects.requireNonNull(facts);
        Objects.requireNonNull(input);
        Objects.requireNonNull(budgets);

        if (!snapshot.tenantId().equals(input.tenantId()) || !snapshot.orderId().equals(input.orderId())) {
            return new VerificationResult(Outcome.REJECTED,
                List.of(new Violation(null, "SCOPE_MISMATCH", "tenant or order mismatch")), List.of(), List.of());
        }
        if (input.patientId() == null || !snapshot.patientId().equals(input.patientId())) {
            return new VerificationResult(Outcome.REJECTED,
                List.of(new Violation(null, "PATIENT_MISMATCH", "patient mismatch")), List.of(), List.of());
        }
        if (input.items() == null || input.items().isEmpty() || input.items().size() > budgets.maxItems()) {
            return new VerificationResult(Outcome.REJECTED,
                List.of(new Violation(null, "INVALID_ITEM_COUNT", "item count out of bounds")), List.of(), List.of());
        }
        if (input.windowStart() == null || input.windowEnd() == null || !input.windowStart().isBefore(input.windowEnd())
            || input.windowStart().getNano() % 1000 != 0 || input.windowEnd().getNano() % 1000 != 0
            || Duration.between(input.windowStart(), input.windowEnd()).compareTo(budgets.maxWindow()) > 0) {
            return new VerificationResult(Outcome.REJECTED,
                List.of(new Violation(null, "INVALID_WINDOW", "invalid or oversized window")), List.of(), List.of());
        }

        // 1. Source completeness gate: incomplete sources can never yield VALID.
        if (!facts.allSourcesReady()) {
            return new VerificationResult(Outcome.UNKNOWN, List.of(), facts.nonReadySources(), List.of());
        }
        if (snapshot.intervalBudgetExceeded()) {
            return new VerificationResult(Outcome.UNKNOWN, List.of(), List.of("CONFIGURATION:BUDGET_EXHAUSTED"), List.of());
        }

        var unitToParent = new LinkedHashMap<UUID, ResourceKey>();
        for (var entry : snapshot.capacityUnits().entrySet()) {
            for (var unit : entry.getValue()) {
                if (unitToParent.put(unit.id(), entry.getKey()) != null) {
                    throw new IllegalArgumentException("duplicate unit across parents: " + unit.id());
                }
            }
        }
        var validated = facts.validate(snapshot.tenantId(), snapshot.patientId(), unitToParent);

        // 2. Order revision & exact item set equality.
        var stale = new ArrayList<String>();
        if (snapshot.revision() != input.expectedRevision()) {
            stale.add("orderRevision expected=" + input.expectedRevision() + " actual=" + snapshot.revision());
        }
        var assignmentByItem = new LinkedHashMap<UUID, ItemAssignment>();
        for (var a : input.items()) {
            if (a == null || a.itemId() == null || a.serviceStart() == null || a.serviceStart().getNano() % 1000 != 0
                || a.combinationId() == null || a.units() == null || a.substitutions() == null) {
                return new VerificationResult(Outcome.REJECTED,
                    List.of(new Violation(a == null ? null : a.itemId(), "INVALID_ASSIGNMENT", "malformed item assignment")),
                    List.of(), List.of());
            }
            if (assignmentByItem.put(a.itemId(), a) != null) {
                return new VerificationResult(Outcome.REJECTED,
                    List.of(new Violation(a.itemId(), "DUPLICATE_ITEM", "duplicate itemId in schedule")),
                    List.of(), List.of());
            }
        }
        if (!assignmentByItem.keySet().equals(snapshot.rulesByItem().keySet())) {
            return new VerificationResult(Outcome.REJECTED,
                List.of(new Violation(null, "INCOMPLETE_ITEM_SET", "schedule items must exactly equal order items")),
                List.of(), List.of());
        }
        for (var entry : assignmentByItem.entrySet()) {
            var rule = snapshot.rulesByItem().get(entry.getKey());
            var a = entry.getValue();
            if (!rule.ruleRef().equals(a.ruleRef()) || !rule.ruleDigest().equals(a.ruleDigest())) {
                stale.add("ruleBinding itemId=" + entry.getKey());
            }
        }

        // 3. Expected config and fact versions check.
        checkVersions(snapshot, validated, input.expectedVersions(), stale);
        if (!stale.isEmpty()) {
            return new VerificationResult(Outcome.STALE, List.of(), List.of(), List.copyOf(stale));
        }

        // 4. Index external unit busy, actual usage, and patient busy (no patient IDs leaked in messages).
        var externalUnitBlocked = new HashMap<UUID, List<TimeInterval>>();
        for (var b : facts.unitBusy()) {
            if (!b.active()) continue;
            externalUnitBlocked.computeIfAbsent(b.unitId(), k -> new ArrayList<>()).add(new TimeInterval(b.start(), b.end()));
        }
        for (var u : facts.actualUsage()) {
            Instant end = u.actualEnd() == null ? snapshot.readEnd() : u.actualEnd();
            if (u.actualStart().isBefore(end)) {
                externalUnitBlocked.computeIfAbsent(u.unitId(), k -> new ArrayList<>()).add(new TimeInterval(u.actualStart(), end));
            }
        }
        var externalPatientBlocked = new ArrayList<TimeInterval>();
        for (var p : facts.patientBusy()) {
            if (!p.active()) continue;
            externalPatientBlocked.add(new TimeInterval(p.start(), p.end()));
        }

        var violations = new ArrayList<Violation>();
        var missingSources = new ArrayList<String>();
        var allowedSubs = new HashSet<>(input.allowedSubstitutions() == null ? List.of() : input.allowedSubstitutions());
        var verifier = new SingleExamTimeVerifier();
        var windowInterval = new TimeInterval(input.windowStart(), input.windowEnd());

        var serviceEndByItem = new HashMap<UUID, Instant>();
        var patientSpans = new ArrayList<SpanEntry>();
        var unitSpans = new HashMap<UUID, List<SpanEntry>>();
        var stockDemand = new LinkedHashMap<UUID, Long>();
        var quotaDemand = new LinkedHashMap<QuotaKey, Long>();
        var quotaZones = new HashMap<QuotaKey, String>();

        // 5. Per-item independent verification.
        for (var itemId : assignmentByItem.keySet().stream().sorted(Comparator.comparing(UUID::toString)).toList()) {
            var a = assignmentByItem.get(itemId);
            var rule = snapshot.rulesByItem().get(itemId);
            if (!rule.problems().isEmpty() || rule.policy() == null || rule.durationSeconds() == null) {
                violations.add(new Violation(itemId, "MISSING_FROZEN_RULE", "frozen rule or bookingPolicy incomplete"));
                continue;
            }
            var policy = rule.policy();
            ZoneId zone = ZoneId.of(policy.zoneId());
            LocalDate businessDay = a.serviceStart().atZone(zone).toLocalDate();
            Instant serviceEnd = a.serviceStart().plusSeconds(rule.durationSeconds());
            serviceEndByItem.put(itemId, serviceEnd);

            // BOOK policy bounds (date range & lead time).
            Instant leadLow = snapshot.asOf().plusSeconds(policy.minLeadSeconds());
            Instant leadHigh = snapshot.asOf().plusSeconds(policy.maxLeadSeconds());
            if (businessDay.isBefore(policy.firstDate()) || businessDay.isAfter(policy.lastDate())
                || a.serviceStart().isBefore(leadLow) || a.serviceStart().isAfter(leadHigh)) {
                violations.add(new Violation(itemId, "POLICY_WINDOW", "serviceStart outside BOOK date or lead window"));
            }

            // Combination & directed substitution legality.
            var baseOpt = rule.combinations().stream().filter(c -> c.id().equals(a.combinationId())).findFirst();
            if (baseOpt.isEmpty()) {
                violations.add(new Violation(itemId, "UNKNOWN_COMBINATION", "combination not in frozen policy"));
                continue;
            }
            var base = baseOpt.get();
            var ruleSubSet = new HashSet<Substitution>();
            for (var s : rule.substitutions()) {
                ruleSubSet.add(new Substitution(s.combinationId(), s.resourceKind(), s.sourceId(), s.targetId()));
            }
            boolean subOk = true;
            for (var s : a.substitutions()) {
                if (!s.combinationId().equals(base.id()) || !ruleSubSet.contains(s) || !allowedSubs.contains(s)) {
                    violations.add(new Violation(itemId, "UNAUTHORIZED_SUBSTITUTION", "substitution not in frozen policy or not permitted"));
                    subOk = false;
                }
            }
            if (!subOk) continue;

            IdentityService.ResourceCombination applied;
            try {
                applied = CombinationLegality.applySubstitutions(
                    new IdentityService.ResourceCombination(base.id(), base.equipmentIds(), base.staffResourceIds(), base.roomIds()),
                    a.substitutions().stream().map(s -> new IdentityService.ResourceSubstitution(
                        s.combinationId(), s.resourceKind(), s.sourceId(), s.targetId())).toList());
            } catch (CombinationLegality.DuplicatePhysicalUnit | IllegalArgumentException ex) {
                violations.add(new Violation(itemId, "ILLEGAL_COMBINATION", "substitution produced invalid combination"));
                continue;
            }
            if (!InternalAvailabilityEvaluator.currentLegality(snapshot, rule, applied)) {
                violations.add(new Violation(itemId, "RESOURCE_ILLEGAL_OR_UNAVAILABLE", "current capability, qualification, compatibility, or safety failed"));
                continue;
            }

            // Exactly one concrete unit per selected physical parent (no using two units of one parent as two resources).
            var expectedParents = new LinkedHashSet<ResourceKey>();
            for (var id : applied.equipmentIds()) expectedParents.add(new ResourceKey(CalendarResourceKind.EQUIPMENT, id));
            for (var id : applied.staffResourceIds()) expectedParents.add(new ResourceKey(CalendarResourceKind.STAFF, id));
            for (var id : applied.roomIds()) expectedParents.add(new ResourceKey(CalendarResourceKind.ROOM, id));

            var chosenParents = new HashSet<ResourceKey>();
            var chosenUnitIds = new HashSet<UUID>();
            boolean unitsOk = a.units().size() == expectedParents.size();
            for (var u : a.units()) {
                if (u == null || u.resourceKind() == null || u.resourceId() == null || u.unitId() == null) {
                    unitsOk = false; break;
                }
                var parentKey = new ResourceKey(u.resourceKind(), u.resourceId());
                if (!expectedParents.contains(parentKey) || !chosenParents.add(parentKey) || !chosenUnitIds.add(u.unitId())) {
                    unitsOk = false; break;
                }
                var actualParent = unitToParent.get(u.unitId());
                if (!parentKey.equals(actualParent)) {
                    unitsOk = false; break;
                }
            }
            if (!unitsOk || !chosenParents.equals(expectedParents)) {
                violations.add(new Violation(itemId, "INVALID_UNIT_MAPPING", "units must map 1-to-1 to selected physical resources"));
                continue;
            }

            // Patient full offset interval & window containment.
            var patientOffset = rule.offsets().get(OccupationResourceKind.PATIENT);
            Instant patientStart = a.serviceStart().minusSeconds(patientOffset.beforeSeconds());
            Instant patientEnd = serviceEnd.plusSeconds(patientOffset.plannedAfterSeconds());
            if (a.serviceStart().isBefore(input.windowStart()) || serviceEnd.isAfter(input.windowEnd())
                || patientStart.isBefore(input.windowStart()) || patientEnd.isAfter(input.windowEnd())) {
                violations.add(new Violation(itemId, "OUTSIDE_PATIENT_WINDOW", "service or patient occupation outside window"));
            }
            patientSpans.add(new SpanEntry(itemId, patientStart, patientEnd));

            // Independent SingleExamTimeVerifier check against parent config windows + direct check against external unit/usage/patient busy.
            var reqMap = new LinkedHashMap<String, com.medslot.domain.availability.OffsetAvailability.Requirement>();
            var resIds = new ArrayList<String>();
            for (var u : a.units()) {
                var parentKey = new ResourceKey(u.resourceKind(), u.resourceId());
                OccupationResourceKind offKind = switch (u.resourceKind()) {
                    case EQUIPMENT -> OccupationResourceKind.EQUIPMENT;
                    case STAFF -> OccupationResourceKind.STAFF;
                    case ROOM -> OccupationResourceKind.ROOM;
                };
                var off = rule.offsets().get(offKind);
                Instant uStart = a.serviceStart().minusSeconds(off.beforeSeconds());
                Instant uEnd = serviceEnd.plusSeconds(off.plannedAfterSeconds());
                unitSpans.computeIfAbsent(u.unitId(), k -> new ArrayList<>()).add(new SpanEntry(itemId, uStart, uEnd));

                var parentCfg = snapshot.configurationWindows().getOrDefault(parentKey, List.of());
                var unitExtBlocked = externalUnitBlocked.getOrDefault(u.unitId(), List.of());
                // Direct pairwise overlap check against external unit busy and actual usage.
                for (var blk : unitExtBlocked) {
                    if (uStart.isBefore(blk.end()) && blk.start().isBefore(uEnd)) {
                        violations.add(new Violation(itemId, "EXTERNAL_UNIT_CONFLICT", "unit " + u.unitId() + " conflicts with active busy/usage"));
                    }
                }
                String keyId = "UNIT:" + u.unitId();
                resIds.add(keyId);
                reqMap.put(keyId, new com.medslot.domain.availability.OffsetAvailability.Requirement(
                    keyId,
                    Duration.ofSeconds(-(long) off.beforeSeconds()),
                    Duration.ofSeconds((long) rule.durationSeconds() + off.plannedAfterSeconds()),
                    parentCfg));
            }
            var combo = new com.medslot.domain.availability.CombinationAvailability.Combination(base.id().toString(), resIds);
            var patientObj = new com.medslot.domain.availability.PatientCombinationAvailability.Patient("PATIENT", externalPatientBlocked);
            var timeCheck = verifier.verify(combo, reqMap, patientObj, windowInterval,
                Duration.ofSeconds(rule.durationSeconds()), a.serviceStart(),
                Duration.ofSeconds(-(long) patientOffset.beforeSeconds()),
                Duration.ofSeconds((long) rule.durationSeconds() + patientOffset.plannedAfterSeconds()));
            if (!timeCheck.timeValid()) {
                for (var v : timeCheck.violations()) {
                    violations.add(new Violation(itemId, "TIME_OR_EXTERNAL_CONFLICT", v.code() + ":" + v.objectId()));
                }
            }

            // Accumulate whole-order stock & general quota demands.
            for (var parentKey : expectedParents) {
                var qKey = new QuotaKey(QuotaResourceKind.valueOf(parentKey.kind().name()), parentKey.resourceId(), businessDay);
                quotaDemand.merge(qKey, 1L, Math::addExact);
                quotaZones.putIfAbsent(qKey, policy.zoneId());
            }
            for (var need : rule.consumableNeeds()) {
                stockDemand.merge(need.consumableId(), (long) need.quantity(), Math::addExact);
                var qKey = new QuotaKey(QuotaResourceKind.CONSUMABLE, need.consumableId(), businessDay);
                quotaDemand.merge(qKey, (long) need.quantity(), Math::addExact);
                quotaZones.putIfAbsent(qKey, policy.zoneId());
            }
        }

        // 6. V38 order DAG + min_gap_seconds check.
        for (var edge : snapshot.orderDependencies()) {
            var prereqEnd = serviceEndByItem.get(edge.prerequisiteItemId());
            var dependent = assignmentByItem.get(edge.itemId());
            if (prereqEnd != null && dependent != null) {
                Instant minStart = prereqEnd.plusSeconds(edge.minGapSeconds());
                if (dependent.serviceStart().isBefore(minStart)) {
                    violations.add(new Violation(edge.itemId(), "DAG_GAP_VIOLATION",
                        "item starts before prerequisite serviceEnd + minGapSeconds=" + edge.minGapSeconds()));
                }
            }
        }

        // 7. Intra-order patient full-occupation non-overlap (touching endpoints allowed).
        patientSpans.sort(Comparator.comparing(SpanEntry::start).thenComparing(SpanEntry::end));
        for (int i = 1; i < patientSpans.size(); i++) {
            var prev = patientSpans.get(i - 1);
            var curr = patientSpans.get(i);
            if (prev.end().isAfter(curr.start())) {
                violations.add(new Violation(curr.itemId(), "INTRA_ORDER_PATIENT_OVERLAP",
                    "patient occupation overlaps with item " + prev.itemId()));
            }
        }

        // 8. Intra-order per-unit full-occupation non-overlap (touching endpoints allowed).
        for (var entry : unitSpans.entrySet()) {
            var spans = entry.getValue();
            spans.sort(Comparator.comparing(SpanEntry::start).thenComparing(SpanEntry::end));
            for (int i = 1; i < spans.size(); i++) {
                var prev = spans.get(i - 1);
                var curr = spans.get(i);
                if (prev.end().isAfter(curr.start())) {
                    violations.add(new Violation(curr.itemId(), "INTRA_ORDER_UNIT_OVERLAP",
                        "unit " + entry.getKey() + " occupation overlaps with item " + prev.itemId()));
                }
            }
        }

        // 9. Whole-order aggregated stock check.
        for (var entry : stockDemand.entrySet()) {
            var bal = validated.stockByConsumable().get(entry.getKey());
            if (bal == null) {
                missingSources.add("STOCK_BALANCE:missing:" + entry.getKey());
            } else if (bal.available() < entry.getValue()) {
                violations.add(new Violation(null, "INSUFFICIENT_STOCK",
                    "consumable=" + entry.getKey() + " needed=" + entry.getValue() + " available=" + bal.available()));
            }
        }

        // 10. Whole-order aggregated general quota check (never borrowing reservedCapacity).
        for (var entry : quotaDemand.entrySet()) {
            var key = entry.getKey();
            var bal = validated.quotaByKey().get(key);
            if (bal == null) {
                missingSources.add("QUOTA_BALANCE:missing:" + key);
            } else if (!bal.zoneId().equals(quotaZones.get(key))) {
                violations.add(new Violation(null, "QUOTA_ZONE_MISMATCH",
                    "bucket=" + bal.bucketId() + " expectedZone=" + quotaZones.get(key) + " actualZone=" + bal.zoneId()));
            } else if (bal.generalAvailable() < entry.getValue()) {
                violations.add(new Violation(null, "INSUFFICIENT_QUOTA",
                    "bucket=" + bal.bucketId() + " needed=" + entry.getValue() + " generalAvailable=" + bal.generalAvailable()));
            }
        }

        if (!violations.isEmpty()) {
            return new VerificationResult(Outcome.REJECTED, List.copyOf(violations), List.copyOf(missingSources), List.of());
        }
        if (!missingSources.isEmpty()) {
            return new VerificationResult(Outcome.UNKNOWN, List.of(), List.copyOf(missingSources), List.of());
        }
        return new VerificationResult(Outcome.VALID, List.of(), List.of(), List.of());
    }

    private static void checkVersions(Snapshot snapshot, ValidatedFacts validated,
                                      ExpectedVersions expected, List<String> stale) {
        if (expected == null) return;
        for (var e : expected.parentResourceVersions().entrySet()) {
            Long actual = switch (e.getKey().kind()) {
                case EQUIPMENT -> {
                    var f = snapshot.equipment().get(e.getKey().resourceId());
                    yield f == null ? null : f.version();
                }
                case STAFF -> {
                    var f = snapshot.staff().get(e.getKey().resourceId());
                    yield f == null ? null : f.resourceVersion();
                }
                case ROOM -> {
                    var f = snapshot.rooms().get(e.getKey().resourceId());
                    yield f == null ? null : f.version();
                }
            };
            if (actual == null || !actual.equals(e.getValue())) {
                stale.add("parentResource " + e.getKey() + " expected=" + e.getValue() + " actual=" + actual);
            }
        }
        for (var e : expected.staffMemberVersions().entrySet()) {
            var f = snapshot.staff().get(e.getKey());
            Long actual = f == null ? null : f.memberVersion();
            if (actual == null || !actual.equals(e.getValue())) {
                stale.add("staffMember " + e.getKey() + " expected=" + e.getValue() + " actual=" + actual);
            }
        }
        for (var e : expected.consumableVersions().entrySet()) {
            var f = snapshot.consumables().get(e.getKey());
            Long actual = f == null ? null : f.version();
            if (actual == null || !actual.equals(e.getValue())) {
                stale.add("consumable " + e.getKey() + " expected=" + e.getValue() + " actual=" + actual);
            }
        }
        for (var e : expected.quotaDefinitionVersions().entrySet()) {
            var q = snapshot.quotaBuckets().values().stream().filter(b -> b.id().equals(e.getKey())).findFirst().orElse(null);
            Long actual = q == null ? null : q.version();
            if (actual == null || !actual.equals(e.getValue())) {
                stale.add("quotaDefinition " + e.getKey() + " expected=" + e.getValue() + " actual=" + actual);
            }
        }
        for (var e : expected.stockBalanceVersions().entrySet()) {
            var s = validated.stockByConsumable().get(e.getKey());
            Long actual = s == null ? null : s.version();
            if (actual == null || !actual.equals(e.getValue())) {
                stale.add("stockBalance " + e.getKey() + " expected=" + e.getValue() + " actual=" + actual);
            }
        }
        for (var e : expected.quotaUsageVersions().entrySet()) {
            var q = validated.quotaById().get(e.getKey());
            Long actual = q == null ? null : q.usageVersion();
            if (actual == null || !actual.equals(e.getValue())) {
                stale.add("quotaUsage " + e.getKey() + " expected=" + e.getValue() + " actual=" + actual);
            }
        }
        for (var e : expected.occupancyDayVersions().entrySet()) {
            long actual = validated.raw().occupancyDayVersions().getOrDefault(e.getKey(), 0L);
            if (actual != e.getValue()) {
                stale.add("occupancyDay " + e.getKey() + " expected=" + e.getValue() + " actual=" + actual);
            }
        }
    }
}
