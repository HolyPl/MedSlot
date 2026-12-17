package com.medslot.infrastructure.availability;

import com.medslot.domain.availability.OffsetAvailability;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.infrastructure.availability.AvailabilityFacts.*;
import com.medslot.infrastructure.availability.AvailabilitySnapshot.*;
import com.medslot.infrastructure.availability.ResourceSearchRequest.Item;
import com.medslot.infrastructure.availability.ResourceSearchRequest.Substitution;
import com.medslot.infrastructure.availability.ResourceSearchResponse.*;
import com.medslot.infrastructure.availability.UnitAvailabilityBaseline.UnitFreeResult;
import com.medslot.infrastructure.availability.UnitAvailabilityBaseline.UnitParentMapping;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.CalendarResourceKind;
import com.medslot.infrastructure.identity.IdentityService.OccupationResourceKind;
import com.medslot.infrastructure.identity.ResourceConfiguration.QuotaResourceKind;
import java.time.*;
import java.util.*;

/**
 * Phase II internal evaluator: computes per-unit remaining start domains and applies stock and general-quota
 * availability filtering on top of a consistent configuration snapshot and explicit authority facts.
 * Never exposed as a production HTTP booking endpoint.
 */
public final class InternalAvailabilityEvaluator {
    private static final Comparator<Substitution> SUB_ORDER = Comparator
        .comparing((Substitution s) -> s.resourceKind().name())
        .thenComparing(s -> s.sourceId().toString())
        .thenComparing(s -> s.targetId().toString())
        .thenComparing(s -> s.combinationId().toString());

    public record InternalCandidate(
        UUID itemId,
        UUID examItemId,
        UUID combinationId,
        List<ResourceSearchAppliedSubstitution> substitutions,
        List<ResourceSearchUnit> units,
        List<ResourceSearchStartDomain> timeStartDomains,
        List<ResourceSearchStartDomain> remainingStartDomains,
        List<LocalDate> quantityExcludedDates,
        List<LocalDate> quantityGapDates
    ) {}

    public record EvaluationResult(
        String status,
        boolean completeWithinRequest,
        List<String> reasons,
        List<ResourceSearchLimitation> limitations,
        Map<UUID, List<TimeInterval>> unitFreeWindows,
        List<TimeInterval> patientFreeWindows,
        List<InternalCandidate> candidates
    ) {}

    private record DateSlice(LocalDate date, Instant start, Instant end) {}
    private record UnitResource(ResourceKey key, List<CapacityUnit> units) {}
    private record RequiredQuota(QuotaResourceKind kind, UUID resourceId, long demand) {}

    @FunctionalInterface
    public interface StartDomainStrategy {
        List<OffsetAvailability.StartRange> computeStarts(
            String key,
            List<OffsetAvailability.Requirement> requirements,
            OffsetAvailability.StartRange window);
    }

    private static final StartDomainStrategy EXACT_STRATEGY =
        (key, requirements, window) -> new OffsetAvailability().findStarts(key, requirements, window).starts();

    private InternalAvailabilityEvaluator() {}

    public static EvaluationResult evaluate(Snapshot snapshot, ResourceSearchRequest.Request request,
                                            AuthorityFacts facts, SearchBudgets budgets) {
        return evaluate(snapshot, request, facts, budgets, null, EXACT_STRATEGY);
    }

    public static EvaluationResult evaluate(Snapshot snapshot, ResourceSearchRequest.Request request,
                                            AuthorityFacts facts, SearchBudgets budgets,
                                            UnitFreeResult precomputedFree) {
        return evaluate(snapshot, request, facts, budgets, precomputedFree, EXACT_STRATEGY);
    }

    public static EvaluationResult evaluate(Snapshot snapshot, ResourceSearchRequest.Request request,
                                            AuthorityFacts facts, SearchBudgets budgets,
                                            UnitFreeResult precomputedFree,
                                            StartDomainStrategy strategy) {
        Objects.requireNonNull(strategy);
        Objects.requireNonNull(snapshot);
        Objects.requireNonNull(request);
        Objects.requireNonNull(facts);
        Objects.requireNonNull(budgets);

        var unitToParent = new LinkedHashMap<UUID, ResourceKey>();
        var unitMappings = new ArrayList<UnitParentMapping>();
        for (var entry : snapshot.capacityUnits().entrySet()) {
            for (var unit : entry.getValue()) {
                if (unitToParent.put(unit.id(), entry.getKey()) != null) {
                    throw new IllegalArgumentException("duplicate unit across parents: " + unit.id());
                }
                unitMappings.add(new UnitParentMapping(unit.id(), entry.getKey()));
            }
        }
        var validated = facts.validate(snapshot.tenantId(), snapshot.patientId(), unitToParent);

        var reasons = new LinkedHashSet<String>();
        var limitations = new LinkedHashSet<ResourceSearchLimitation>();
        boolean[] incomplete = {false};

        if (!facts.allSourcesReady()) {
            reasons.add("AUTHORITY_SOURCE_NOT_READY");
            for (var missing : facts.nonReadySources()) {
                limitations.add(new ResourceSearchLimitation("AUTHORITY_SOURCE_NOT_READY", missing,
                    "Authority source not READY; result stays UNKNOWN.", null, null));
            }
            incomplete[0] = true;
        }
        if (snapshot.intervalBudgetExceeded()) {
            reasons.add("BUDGET_EXHAUSTED");
            limitations.add(new ResourceSearchLimitation("BUDGET_EXHAUSTED", "INTERVAL_ROWS",
                "Interval row budget exceeded during configuration snapshot read.",
                (long) budgets.maxIntervalRows(), snapshot.intervalRowsObserved()));
            return new EvaluationResult("UNKNOWN", false, List.copyOf(reasons), List.copyOf(limitations),
                Map.of(), List.of(), List.of());
        }

        // Compute or accept precomputed unit-level and patient-level free windows.
        boolean timeSourcesReady = facts.allocationsMeta().state() == SourceState.READY
            && facts.patientBlocksMeta().state() == SourceState.READY
            && facts.actualUsageMeta().state() == SourceState.READY;
        UnitFreeResult freeResult;
        if (precomputedFree != null) {
            freeResult = precomputedFree;
        } else {
            freeResult = UnitAvailabilityBaseline.computeJava(
                snapshot.configurationWindows(), snapshot.readStart(), snapshot.readEnd(),
                request.windowStart(), request.windowEnd(), unitMappings,
                facts.allocationsMeta().state() == SourceState.READY ? facts.unitBusy() : List.of(),
                facts.actualUsageMeta().state() == SourceState.READY ? facts.actualUsage() : List.of(),
                facts.patientBlocksMeta().state() == SourceState.READY ? facts.patientBusy() : List.of(),
                budgets.maxIntervalRows());
        }
        if (freeResult.budgetExceeded()) {
            reasons.add("BUDGET_EXHAUSTED");
            limitations.add(new ResourceSearchLimitation("BUDGET_EXHAUSTED", "INTERVAL_ROWS",
                "Interval row budget exceeded during unit/patient difference computation.",
                (long) budgets.maxIntervalRows(), freeResult.observedIntervalRows()));
            return new EvaluationResult("UNKNOWN", false, List.copyOf(reasons), List.copyOf(limitations),
                Map.of(), List.of(), List.of());
        }

        long startNanos = System.nanoTime();
        long computedDeadline;
        try { computedDeadline = Math.addExact(startNanos, budgets.computationTimeout().toNanos()); }
        catch (ArithmeticException overflow) { computedDeadline = Long.MAX_VALUE; }
        final long deadlineNanos = computedDeadline;

        var policySubstitutions = new HashSet<Substitution>();
        for (var rule : snapshot.rulesByItem().values()) {
            for (var s : rule.substitutions()) {
                policySubstitutions.add(new Substitution(s.combinationId(), s.resourceKind(), s.sourceId(), s.targetId()));
            }
        }
        for (var requested : request.allowedSubstitutions()) {
            if (!policySubstitutions.contains(requested)) throw new IdentityService.Conflict();
        }

        var candidates = new ArrayList<InternalCandidate>();
        long[] enumCount = {0}, unitCount = {0}, domainCount = {0};
        var items = new ArrayList<>(request.items());
        items.sort(Comparator.comparing(i -> i.itemId().toString()));
        try {
            for (var item : items) {
                checkDeadline(deadlineNanos, budgets);
                var rule = snapshot.rulesByItem().get(item.itemId());
                if (rule == null) throw new IdentityService.NotFound();
                if (!rule.problems().isEmpty()) {
                    for (var p : rule.problems()) {
                        reasons.add(p.reason());
                        limitations.add(new ResourceSearchLimitation(p.reason(), p.dimension(), p.detail(), null, null));
                        incomplete[0] = true;
                    }
                    continue;
                }
                if (rule.policy() == null) {
                    reasons.add("MISSING_POLICY");
                    limitations.add(new ResourceSearchLimitation("MISSING_POLICY", "POLICY",
                        "itemId=" + item.itemId() + "; frozen bookingPolicy missing", null, null));
                    incomplete[0] = true;
                    continue;
                }
                var policy = rule.policy();
                ZoneId zone = ZoneId.of(policy.zoneId());
                Instant leadLow = snapshot.asOf().plusSeconds(policy.minLeadSeconds());
                Instant leadHigh = snapshot.asOf().plusSeconds(policy.maxLeadSeconds());
                List<DateSlice> slices = dateSlices(request, policy, zone, leadLow, leadHigh);

                boolean hasSelectionFilter = item.equipmentIds() != null || item.staffResourceIds() != null;
                boolean selectionMatched = !hasSelectionFilter;
                var combinations = new ArrayList<>(rule.combinations());
                combinations.sort(Comparator.comparing(c -> c.id().toString()));
                for (var base : combinations) {
                    var applicable = new ArrayList<Substitution>();
                    for (var s : rule.substitutions()) {
                        if (!s.combinationId().equals(base.id())) continue;
                        var candidateSub = new Substitution(s.combinationId(), s.resourceKind(), s.sourceId(), s.targetId());
                        if (request.allowedSubstitutions().contains(candidateSub)) applicable.add(candidateSub);
                    }
                    applicable.sort(SUB_ORDER);
                    var chosen = new ArrayList<Substitution>();
                    boolean[] matched = {selectionMatched};
                    enumerateSubsets(applicable, 0, chosen, subset -> {
                        checkDeadline(deadlineNanos, budgets);
                        IdentityService.ResourceCombination applied;
                        try {
                            applied = CombinationLegality.applySubstitutions(
                                new IdentityService.ResourceCombination(base.id(), base.equipmentIds(), base.staffResourceIds(), base.roomIds()),
                                subset.stream().map(s -> new IdentityService.ResourceSubstitution(
                                    s.combinationId(), s.resourceKind(), s.sourceId(), s.targetId())).toList());
                        } catch (CombinationLegality.DuplicatePhysicalUnit | IllegalArgumentException invalid) {
                            countEnum(enumCount, unitCount, 0, budgets);
                            return;
                        }
                        boolean matchesSelection = (!hasSelectionFilter)
                            || ((item.equipmentIds() == null || sameSet(item.equipmentIds(), applied.equipmentIds()))
                                && (item.staffResourceIds() == null || sameSet(item.staffResourceIds(), applied.staffResourceIds())));
                        if (hasSelectionFilter && matchesSelection) matched[0] = true;
                        if (!matchesSelection || !currentLegality(snapshot, rule, applied)) {
                            countEnum(enumCount, unitCount, 0, budgets);
                            return;
                        }
                        var unitResources = unitResources(applied, snapshot);
                        if (unitResources == null) {
                            countEnum(enumCount, unitCount, 0, budgets);
                            return;
                        }
                        var chosenUnits = new ArrayList<CapacityUnit>();
                        expandUnits(0, unitResources, chosenUnits, unitList -> {
                            checkDeadline(deadlineNanos, budgets);
                            countEnum(enumCount, unitCount, unitList.size(), budgets);
                            emitCandidate(item, rule, base, subset, unitList, slices, policy,
                                snapshot, validated, freeResult, reasons, limitations, incomplete,
                                domainCount, budgets, candidates, strategy);
                        });
                    });
                    selectionMatched = matched[0];
                }
                if (hasSelectionFilter && !selectionMatched) throw new IdentityService.Conflict();
            }
        } catch (SearchBudgetExceeded exceeded) {
            reasons.add("BUDGET_EXHAUSTED");
            limitations.add(new ResourceSearchLimitation("BUDGET_EXHAUSTED", exceeded.dimension(),
                "Internal evaluation stopped at configured budget; returned prefix is incomplete.",
                exceeded.limit(), exceeded.observed()));
            incomplete[0] = true;
        }

        String status = (!facts.allSourcesReady() || incomplete[0] || !timeSourcesReady) ? "UNKNOWN" : "EVALUATED";
        return new EvaluationResult(status, !incomplete[0], List.copyOf(reasons), List.copyOf(limitations),
            freeResult.unitFreeWindows(), freeResult.patientFreeWindows(), List.copyOf(candidates));
    }

    private static void emitCandidate(
            Item item, FrozenRule rule, FrozenCombination base,
            List<Substitution> subset, List<ResourceSearchUnit> units,
            List<DateSlice> slices, FrozenPolicy policy,
            Snapshot snapshot, ValidatedFacts validated, UnitFreeResult freeResult,
            Set<String> reasons, Set<ResourceSearchLimitation> limitations, boolean[] incomplete,
            long[] domainCount, SearchBudgets budgets, List<InternalCandidate> out,
            StartDomainStrategy strategy) {
        var offsets = rule.offsets();
        var patientOffset = offsets.get(OccupationResourceKind.PATIENT);
        var requirements = new ArrayList<OffsetAvailability.Requirement>();
        requirements.add(new OffsetAvailability.Requirement("PATIENT",
            Duration.ofSeconds(-(long) patientOffset.beforeSeconds()),
            Duration.ofSeconds((long) rule.durationSeconds() + patientOffset.plannedAfterSeconds()),
            freeResult.patientFreeWindows()));

        var selectedKeys = new ArrayList<ResourceKey>();
        for (var unit : units) {
            var kind = CalendarResourceKind.valueOf(unit.resourceKind());
            selectedKeys.add(new ResourceKey(kind, unit.resourceId()));
            OccupationResourceKind offsetKind = switch (kind) {
                case EQUIPMENT -> OccupationResourceKind.EQUIPMENT;
                case STAFF -> OccupationResourceKind.STAFF;
                case ROOM -> OccupationResourceKind.ROOM;
            };
            var offset = offsets.get(offsetKind);
            // Strictly use the concrete unit's free windows, never parent-level subtracted windows.
            var unitFree = freeResult.unitFreeWindows().getOrDefault(unit.unitId(), List.of());
            requirements.add(new OffsetAvailability.Requirement(
                "UNIT:" + unit.unitId(),
                Duration.ofSeconds(-(long) offset.beforeSeconds()),
                Duration.ofSeconds((long) rule.durationSeconds() + offset.plannedAfterSeconds()),
                unitFree));
        }

        List<OffsetAvailability.StartRange> starts;
        try {
            var earliestSlice = slices.stream().map(DateSlice::start).min(Comparator.naturalOrder()).orElse(null);
            var latestSlice = slices.stream().map(DateSlice::end).max(Comparator.naturalOrder()).orElse(null);
            if (earliestSlice == null || latestSlice == null) return;
            starts = strategy.computeStarts(base.id().toString(), requirements,
                new OffsetAvailability.StartRange(earliestSlice, latestSlice));
        } catch (DateTimeException | ArithmeticException unsupported) {
            reasons.add("UNSUPPORTED_INTERVAL_SPAN");
            limitations.add(new ResourceSearchLimitation("UNSUPPORTED_INTERVAL_SPAN", "INTERVAL_SPAN",
                "itemId=" + item.itemId() + "; combinationId=" + base.id(), null, null));
            incomplete[0] = true;
            return;
        }

        var timeDomains = new ArrayList<ResourceSearchStartDomain>();
        for (var slice : slices) {
            var within = OffsetAvailability.intersect(starts, List.of(new OffsetAvailability.StartRange(slice.start(), slice.end())));
            for (var range : within) {
                timeDomains.add(new ResourceSearchStartDomain(range.earliest(), range.latest(), slice.date(), policy.zoneId()));
            }
        }
        if (timeDomains.isEmpty()) return;
        if (domainCount[0] + timeDomains.size() > budgets.maxOutputStartDomains()) {
            throw new SearchBudgetExceeded("OUTPUT_START_DOMAINS", budgets.maxOutputStartDomains(),
                domainCount[0] + timeDomains.size());
        }
        domainCount[0] += timeDomains.size();

        // Check stock and general quota balances per business date.
        var quotaChecks = new ArrayList<RequiredQuota>();
        for (var key : selectedKeys) {
            quotaChecks.add(new RequiredQuota(QuotaResourceKind.valueOf(key.kind().name()), key.resourceId(), 1L));
        }
        for (var need : rule.consumableNeeds()) {
            quotaChecks.add(new RequiredQuota(QuotaResourceKind.CONSUMABLE, need.consumableId(), need.quantity()));
        }
        quotaChecks.sort(Comparator.comparing((RequiredQuota q) -> q.kind().name())
            .thenComparing(q -> q.resourceId().toString()));

        boolean stockSourceReady = validated.raw().stockMeta().state() == SourceState.READY;
        boolean quotaSourceReady = validated.raw().quotaMeta().state() == SourceState.READY;

        boolean stockKnownInsufficient = false;
        boolean stockGap = false;
        if (stockSourceReady) {
            for (var need : rule.consumableNeeds()) {
                var bal = validated.stockByConsumable().get(need.consumableId());
                if (bal == null) {
                    stockGap = true;
                    reasons.add("MISSING_STOCK_BALANCE");
                    limitations.add(new ResourceSearchLimitation("MISSING_STOCK_BALANCE", "STOCK_BALANCE",
                        "itemId=" + item.itemId() + "; consumableId=" + need.consumableId(), null, null));
                    incomplete[0] = true;
                } else if (bal.available() < need.quantity()) {
                    stockKnownInsufficient = true;
                }
            }
        } else if (!rule.consumableNeeds().isEmpty()) {
            stockGap = true;
        }

        var excludedDates = new LinkedHashSet<LocalDate>();
        var gapDates = new LinkedHashSet<LocalDate>();
        var remainingDomains = new ArrayList<ResourceSearchStartDomain>();
        var checkedDates = new HashSet<LocalDate>();
        var dateExcluded = new HashMap<LocalDate, Boolean>();
        var dateGap = new HashMap<LocalDate, Boolean>();

        for (var d : timeDomains) {
            LocalDate date = d.localDate();
            if (checkedDates.add(date)) {
                boolean excl = stockKnownInsufficient;
                boolean gap = stockGap;
                for (var check : quotaChecks) {
                    var key = new QuotaKey(check.kind(), check.resourceId(), date);
                    var def = snapshot.quotaBuckets().get(key);
                    String detail = "itemId=" + item.itemId() + "; resourceKind=" + check.kind().name()
                        + "; resourceId=" + check.resourceId() + "; businessDate=" + date + "; zoneId=" + policy.zoneId();
                    if (def == null) {
                        gap = true;
                        reasons.add("MISSING_QUOTA_DEFINITION");
                        limitations.add(new ResourceSearchLimitation("MISSING_QUOTA_DEFINITION", "QUOTA_DEFINITION", detail, null, null));
                        incomplete[0] = true;
                    } else if (!def.zoneId().equals(policy.zoneId())) {
                        gap = true;
                        reasons.add("QUOTA_ZONE_MISMATCH");
                        limitations.add(new ResourceSearchLimitation("QUOTA_ZONE_MISMATCH", "QUOTA_DEFINITION",
                            detail + "; bucketZoneId=" + def.zoneId(), null, null));
                        incomplete[0] = true;
                    } else if (quotaSourceReady) {
                        var bal = validated.quotaByKey().get(key);
                        if (bal == null) {
                            gap = true;
                            reasons.add("MISSING_QUOTA_BALANCE");
                            limitations.add(new ResourceSearchLimitation("MISSING_QUOTA_BALANCE", "QUOTA_BALANCE", detail, null, null));
                            incomplete[0] = true;
                        } else if (!bal.zoneId().equals(policy.zoneId())) {
                            gap = true;
                            reasons.add("QUOTA_ZONE_MISMATCH");
                            limitations.add(new ResourceSearchLimitation("QUOTA_ZONE_MISMATCH", "QUOTA_BALANCE",
                                detail + "; balanceZoneId=" + bal.zoneId(), null, null));
                            incomplete[0] = true;
                        } else if (bal.generalAvailable() < check.demand()) {
                            excl = true;
                        }
                    } else {
                        gap = true;
                    }
                }
                dateExcluded.put(date, excl);
                dateGap.put(date, gap);
                if (excl) excludedDates.add(date);
                if (gap) gapDates.add(date);
            }
            // Only keep slices where both stock and all required general quota buckets cover demand and no gap exists.
            if (!dateExcluded.get(date) && !dateGap.get(date)) {
                remainingDomains.add(d);
            }
        }

        var appliedSubs = subset.stream()
            .sorted(SUB_ORDER)
            .map(s -> new ResourceSearchAppliedSubstitution(s.combinationId(), s.resourceKind().name(), s.sourceId(), s.targetId()))
            .toList();
        out.add(new InternalCandidate(item.itemId(), rule.examItemId(), base.id(), appliedSubs, List.copyOf(units),
            List.copyOf(timeDomains), List.copyOf(remainingDomains),
            excludedDates.stream().sorted().toList(), gapDates.stream().sorted().toList()));
    }

    private static void checkDeadline(long deadlineNanos, SearchBudgets budgets) {
        long now = System.nanoTime();
        if (now > deadlineNanos) {
            long elapsedMillis = Math.max(1, (now - (deadlineNanos - budgets.computationTimeout().toNanos())) / 1_000_000);
            throw new SearchBudgetExceeded("COMPUTATION_TIME", budgets.computationTimeout().toMillis(), elapsedMillis);
        }
    }

    private static void countEnum(long[] enumCount, long[] unitCount, long unitsSelected, SearchBudgets budgets) {
        enumCount[0]++;
        if (enumCount[0] > budgets.maxEnumerationConfigurations()) {
            throw new SearchBudgetExceeded("CONFIGURATION_ENUMERATION", budgets.maxEnumerationConfigurations(), enumCount[0]);
        }
        unitCount[0] += unitsSelected;
        if (unitCount[0] > budgets.maxSelectedUnits()) {
            throw new SearchBudgetExceeded("SELECTED_UNITS", budgets.maxSelectedUnits(), unitCount[0]);
        }
    }

    static boolean currentLegality(Snapshot snapshot, FrozenRule rule, IdentityService.ResourceCombination applied) {
        for (var id : applied.equipmentIds()) {
            var fact = snapshot.equipment().get(id);
            if (fact == null || !"AVAILABLE".equals(fact.operatingStatus())) return false;
        }
        for (var id : applied.staffResourceIds()) {
            var fact = snapshot.staff().get(id);
            if (fact == null || !fact.memberActive() || !"AVAILABLE".equals(fact.operatingStatus())) return false;
        }
        for (var id : applied.roomIds()) {
            var fact = snapshot.rooms().get(id);
            if (fact == null || !"AVAILABLE".equals(fact.operatingStatus())) return false;
        }
        var needs = new CombinationLegality.Requirements(
            rule.roomQuantity() == null ? -1 : rule.roomQuantity(),
            rule.equipmentNeeds().stream().map(n -> new CombinationLegality.EquipmentNeed(n.capabilityCode(), n.quantity())).toList(),
            rule.staffNeeds().stream().map(n -> new CombinationLegality.StaffNeed(n.kind(), n.quantity())).toList());
        var selected = new CombinationLegality.SelectedResources(applied.equipmentIds(), applied.staffResourceIds(), applied.roomIds());
        var equipmentFacts = new HashMap<UUID, CombinationLegality.EquipmentFact>();
        for (var id : applied.equipmentIds()) {
            equipmentFacts.put(id, new CombinationLegality.EquipmentFact(snapshot.equipment().get(id).capabilities()));
        }
        var staffFacts = new HashMap<UUID, CombinationLegality.StaffFact>();
        for (var id : applied.staffResourceIds()) {
            var fact = snapshot.staff().get(id);
            staffFacts.put(id, new CombinationLegality.StaffFact(fact.kind(),
                fact.qualifiedExams().contains(rule.examItemId()), fact.qualifiedEquipment()));
        }
        var roomFacts = new HashMap<UUID, CombinationLegality.RoomFact>();
        for (var id : applied.roomIds()) {
            var fact = snapshot.rooms().get(id);
            roomFacts.put(id, new CombinationLegality.RoomFact(fact.supportedExams().contains(rule.examItemId()),
                fact.compatibleEquipment()));
        }
        return CombinationLegality.legal(needs, selected,
            new CombinationLegality.Facts(equipmentFacts, staffFacts, roomFacts));
    }

    private static List<UnitResource> unitResources(IdentityService.ResourceCombination applied, Snapshot snapshot) {
        var keys = new ArrayList<ResourceKey>();
        for (var id : applied.equipmentIds()) keys.add(new ResourceKey(CalendarResourceKind.EQUIPMENT, id));
        for (var id : applied.staffResourceIds()) keys.add(new ResourceKey(CalendarResourceKind.STAFF, id));
        for (var id : applied.roomIds()) keys.add(new ResourceKey(CalendarResourceKind.ROOM, id));
        keys.sort(ResourceKey.ORDER);
        var result = new ArrayList<UnitResource>();
        for (var key : keys) {
            var units = snapshot.capacityUnits().get(key);
            if (units == null || units.isEmpty()) return null;
            result.add(new UnitResource(key, units));
        }
        return result;
    }

    private static void expandUnits(int index, List<UnitResource> resources, List<CapacityUnit> chosenUnits,
                                    java.util.function.Consumer<List<ResourceSearchUnit>> leaf) {
        if (index == resources.size()) {
            var units = new ArrayList<ResourceSearchUnit>();
            for (int i = 0; i < resources.size(); i++) {
                var resource = resources.get(i);
                units.add(new ResourceSearchUnit(resource.key().kind().name(), resource.key().resourceId(), chosenUnits.get(i).id()));
            }
            leaf.accept(units);
            return;
        }
        var resource = resources.get(index);
        for (var unit : resource.units()) {
            chosenUnits.add(unit);
            expandUnits(index + 1, resources, chosenUnits, leaf);
            chosenUnits.removeLast();
        }
    }

    private static void enumerateSubsets(List<Substitution> applicable, int next, List<Substitution> chosen,
                                         java.util.function.Consumer<List<Substitution>> consumer) {
        consumer.accept(List.copyOf(chosen));
        for (int i = next; i < applicable.size(); i++) {
            chosen.add(applicable.get(i));
            enumerateSubsets(applicable, i + 1, chosen, consumer);
            chosen.removeLast();
        }
    }

    private static List<DateSlice> dateSlices(ResourceSearchRequest.Request request, FrozenPolicy policy,
                                              ZoneId zone, Instant leadLow, Instant leadHigh) {
        LocalDate start = request.windowStart().atZone(zone).toLocalDate();
        LocalDate end = request.windowEnd().minusNanos(1000).atZone(zone).toLocalDate();
        if (start.isBefore(policy.firstDate())) start = policy.firstDate();
        if (end.isAfter(policy.lastDate())) end = policy.lastDate();
        var slices = new ArrayList<DateSlice>();
        if (start.isAfter(end)) return slices;
        for (LocalDate date = start; !date.isAfter(end); date = date.plusDays(1)) {
            Instant dayStart = date.atStartOfDay(zone).toInstant();
            Instant dayEnd = date.plusDays(1).atStartOfDay(zone).toInstant().minusNanos(1000);
            Instant lo = dayStart.isAfter(leadLow) ? dayStart : leadLow;
            Instant hi = dayEnd.isBefore(leadHigh) ? dayEnd : leadHigh;
            if (!lo.isAfter(hi)) slices.add(new DateSlice(date, lo, hi));
        }
        return slices;
    }

    private static boolean sameSet(List<UUID> left, List<UUID> right) {
        return new HashSet<>(left).equals(new HashSet<>(right));
    }
}
