package com.medslot.infrastructure.availability;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.domain.availability.OffsetAvailability;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.infrastructure.availability.AvailabilitySnapshot.*;
import com.medslot.infrastructure.availability.ResourceSearchRequest.Item;
import com.medslot.infrastructure.availability.ResourceSearchRequest.Substitution;
import com.medslot.infrastructure.availability.ResourceSearchResponse.*;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.CalendarResourceKind;
import com.medslot.infrastructure.identity.IdentityService.OccupationResourceKind;
import com.medslot.infrastructure.identity.ResourceConfiguration.QuotaResourceKind;
import java.time.*;
import java.util.*;

/**
 * Phase I read-only configuration diagnostic. Reads one consistent configuration snapshot, then performs
 * bounded combination/substitution/unit/interval computation outside the database transaction.
 * Authority facts (allocations, patient blocks, actual usage, stock/quota balances) are not present and never faked.
 */
public final class ResourceSearchService {
    private static final Comparator<Substitution> SUB_ORDER = Comparator
        .comparing((Substitution s) -> s.resourceKind().name())
        .thenComparing(s -> s.sourceId().toString())
        .thenComparing(s -> s.targetId().toString())
        .thenComparing(s -> s.combinationId().toString());

    private final IdentityService identity;
    private final SearchBudgets budgets;
    private final ObjectMapper responseMapper;
    private final AvailabilitySnapshotReader reader;

    public ResourceSearchService(IdentityService identity, SearchBudgets budgets, ObjectMapper responseMapper) {
        this.identity = Objects.requireNonNull(identity);
        this.budgets = Objects.requireNonNull(budgets);
        this.responseMapper = Objects.requireNonNull(responseMapper);
        this.reader = new AvailabilitySnapshotReader(new ObjectMapper());
    }

    public ResourceSearchResult search(IdentityService.Actor actor, UUID tenantId, ResourceSearchRequest.Request request) {
        validateRequest(actor, tenantId, request);
        Snapshot snapshot;
        try {
            snapshot = identity.withReadOnlySnapshot(actor, tenantId,
                budgets.sqlStatementTimeout(), budgets.readTransactionTimeout(),
                ctx -> reader.read(ctx, request, budgets));
        } catch (IdentityService.SnapshotDeadlineExceeded deadline) {
            throw new ResourceSearchUnavailable(deadline);
        } catch (IdentityService.SnapshotUnavailable unavailable) {
            throw new ResourceSearchUnavailable(unavailable);
        }
        identity.admission().check(tenantId,actor.id(),com.medslot.infrastructure.overload.HighCostAdmission.Operation.SEARCH,1);
        com.medslot.infrastructure.observation.Observation.correlation(tenantId,request.orderId());long began=System.nanoTime();
        try(var permit=com.medslot.infrastructure.overload.ComputeAdmission.SHARED.acquire(tenantId)){
            var result=compute(snapshot,request);
            com.medslot.infrastructure.observation.Observation.emit(com.medslot.infrastructure.observation.Observation.Operation.SEARCH,com.medslot.infrastructure.observation.Observation.Stage.FILTER,com.medslot.infrastructure.observation.Observation.Outcome.UNKNOWN,com.medslot.infrastructure.observation.Observation.Reason.NONE,began,result.configurationCandidates().size());
            return result;
        }
    }

    private void validateRequest(IdentityService.Actor actor, UUID tenantId, ResourceSearchRequest.Request request) {
        if (actor == null || tenantId == null || request == null) throw new IllegalArgumentException();
        if (!actor.tenantId().equals(tenantId)) throw new IdentityService.Denied();
        if (request.expectedRevision() < 1) throw new IllegalArgumentException();
        if (request.items().isEmpty() || request.items().size() > budgets.maxItems()) throw new IllegalArgumentException();
        if (request.windowStart() == null || request.windowEnd() == null
            || !request.windowStart().isBefore(request.windowEnd())
            || request.windowStart().getNano() % 1000 != 0 || request.windowEnd().getNano() % 1000 != 0) {
            throw new IllegalArgumentException();
        }
        try {
            if (Duration.between(request.windowStart(), request.windowEnd()).compareTo(budgets.maxWindow()) > 0) {
                throw new IllegalArgumentException();
            }
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException();
        }
        var itemIds = new HashSet<UUID>();
        for (var item : request.items()) {
            if (item == null || item.itemId() == null || item.ruleRef() == null || item.ruleDigest() == null
                || !item.ruleDigest().matches("[0-9a-f]{64}") || !itemIds.add(item.itemId())) {
                throw new IllegalArgumentException();
            }
            validateOptionalIds(item.equipmentIds());
            validateOptionalIds(item.staffResourceIds());
        }
        if (request.allowedSubstitutions().size() > 100) throw new IllegalArgumentException();
        var unique = new HashSet<Substitution>();
        for (var s : request.allowedSubstitutions()) {
            if (s == null || s.combinationId() == null || s.resourceKind() == null || s.sourceId() == null || s.targetId() == null
                || (s.resourceKind() != CalendarResourceKind.EQUIPMENT && s.resourceKind() != CalendarResourceKind.STAFF)
                || s.sourceId().equals(s.targetId()) || !unique.add(s)) {
                throw new IllegalArgumentException();
            }
        }
    }
    private static void validateOptionalIds(List<UUID> ids) {
        if (ids == null) return;
        if (ids.size() > 100 || ids.stream().anyMatch(Objects::isNull) || new HashSet<>(ids).size() != ids.size()) {
            throw new IllegalArgumentException();
        }
    }

    private ResourceSearchResult compute(Snapshot snapshot, ResourceSearchRequest.Request request) {
        var state = new Computation(snapshot, request);
        state.run();
        return state.finish();
    }

    private record DateSlice(LocalDate date, Instant start, Instant end) {}
    private record UnitResource(ResourceKey key, List<CapacityUnit> units) {}
    private record RequiredQuota(QuotaResourceKind kind, UUID resourceId) {}

    private final class Computation {
        final Snapshot snapshot;
        final ResourceSearchRequest.Request request;
        final UUID snapshotId = UUID.randomUUID();
        final List<ResourceSearchCandidate> candidates = new ArrayList<>();
        final LinkedHashSet<String> reasons = new LinkedHashSet<>();
        final LinkedHashSet<ResourceSearchLimitation> limitations = new LinkedHashSet<>();
        final long deadlineNanos;
        long enumerationCount;
        long selectedUnitsCount;
        long outputStartDomains;
        boolean incomplete;
        boolean budgetExceeded;

        Computation(Snapshot snapshot, ResourceSearchRequest.Request request) {
            this.snapshot = snapshot;
            this.request = request;
            long start = System.nanoTime();
            long deadline;
            try { deadline = Math.addExact(start, budgets.computationTimeout().toNanos()); }
            catch (ArithmeticException overflow) { deadline = Long.MAX_VALUE; }
            this.deadlineNanos = deadline;
            reasons.add("AUTHORITY_SOURCE_NOT_READY");
            limitations.add(new ResourceSearchLimitation("VERSION_GAP", "GLOBAL_DATE_VERSION",
                "No global transaction/date version exists in Phase I; snapshotId/asOf are read-only correlation identifiers, not cache or booking consistency tokens.",
                null, null));
        }

        void addLimitation(String code, String dimension, String detail, Long limit, Long observed) {
            limitations.add(new ResourceSearchLimitation(code, dimension, detail, limit, observed));
            incomplete = true;
        }
        void recordBudget(SearchBudgetExceeded exceeded) {
            reasons.add("BUDGET_EXHAUSTED");
            addLimitation("BUDGET_EXHAUSTED", exceeded.dimension(),
                "Enumeration stopped at configured budget; returned candidates are an explicit prefix and not complete.",
                exceeded.limit(), exceeded.observed());
            budgetExceeded = true;
        }
        void checkDeadline() {
            long now = System.nanoTime();
            if (now > deadlineNanos) {
                long elapsedMillis = Math.max(1, (now - (deadlineNanos - budgets.computationTimeout().toNanos())) / 1_000_000);
                throw new SearchBudgetExceeded("COMPUTATION_TIME", budgets.computationTimeout().toMillis(), elapsedMillis);
            }
        }
        void countEnumeration(long unitsSelected) {
            enumerationCount++;
            if (enumerationCount > budgets.maxEnumerationConfigurations()) {
                throw new SearchBudgetExceeded("CONFIGURATION_ENUMERATION",
                    budgets.maxEnumerationConfigurations(), enumerationCount);
            }
            selectedUnitsCount += unitsSelected;
            if (selectedUnitsCount > budgets.maxSelectedUnits()) {
                throw new SearchBudgetExceeded("SELECTED_UNITS", budgets.maxSelectedUnits(), selectedUnitsCount);
            }
        }

        void run() {
            if (snapshot.intervalBudgetExceeded()) {
                reasons.add("BUDGET_EXHAUSTED");
                addLimitation("BUDGET_EXHAUSTED", "INTERVAL_ROWS",
                    "Interval row budget exceeded during configuration snapshot read.",
                    (long) budgets.maxIntervalRows(), snapshot.intervalRowsObserved());
                budgetExceeded = true;
                return;
            }
            // Every requested substitution must belong to some order item's frozen policy (exact directed quadruple).
            var policySubstitutions = new HashSet<Substitution>();
            for (var rule : snapshot.rulesByItem().values()) {
                for (var s : rule.substitutions()) {
                    policySubstitutions.add(new Substitution(s.combinationId(), s.resourceKind(), s.sourceId(), s.targetId()));
                }
            }
            for (var requested : request.allowedSubstitutions()) {
                if (!policySubstitutions.contains(requested)) throw new IdentityService.Conflict();
            }

            var items = new ArrayList<>(request.items());
            items.sort(Comparator.comparing(i -> i.itemId().toString()));
            try {
            for (var item : items) {
                checkDeadline();
                var rule = snapshot.rulesByItem().get(item.itemId());
                if (rule == null) throw new IdentityService.NotFound();
                if (!rule.problems().isEmpty()) {
                    for (var problem : rule.problems()) {
                        reasons.add(problem.reason());
                        addLimitation(problem.reason(), problem.dimension(), problem.detail(), null, null);
                    }
                    continue;
                }
                if (rule.policy() == null) {
                    reasons.add("MISSING_POLICY");
                    addLimitation("MISSING_POLICY", "POLICY", "itemId=" + item.itemId() + "; frozen bookingPolicy missing", null, null);
                    continue;
                }
                long duration = rule.durationSeconds();
                long maxSpan = Duration.ofDays(31).getSeconds();
                boolean spanExceeded = false;
                for (var entry : rule.offsets().entrySet()) {
                    long span = duration + entry.getValue().beforeSeconds() + entry.getValue().plannedAfterSeconds();
                    if (span > maxSpan) {
                        reasons.add("UNSUPPORTED_INTERVAL_SPAN");
                        addLimitation("UNSUPPORTED_INTERVAL_SPAN", "INTERVAL_SPAN",
                            "itemId=" + item.itemId() + "; resourceKind=" + entry.getKey().name() + "; spanSeconds=" + span,
                            maxSpan, span);
                        spanExceeded = true;
                    }
                }
                if (spanExceeded) continue;

                var policy = rule.policy();
                ZoneId zone = ZoneId.of(policy.zoneId());
                Instant leadLow = snapshot.asOf().plusSeconds(policy.minLeadSeconds());
                Instant leadHigh = snapshot.asOf().plusSeconds(policy.maxLeadSeconds());
                List<DateSlice> slices = dateSlices(item, request, policy, zone, leadLow, leadHigh);
                boolean hasSelectionFilter = item.equipmentIds() != null || item.staffResourceIds() != null;
                boolean selectionMatched = !hasSelectionFilter;

                var combinations = new ArrayList<>(rule.combinations());
                combinations.sort(Comparator.comparing(c -> c.id().toString()));
                boolean[] budgetHit = {false};
                try {
                    for (var base : combinations) {
                        var applicable = new ArrayList<Substitution>();
                        for (var s : rule.substitutions()) {
                            if (!s.combinationId().equals(base.id())) continue;
                            var candidateSub = new Substitution(s.combinationId(), s.resourceKind(), s.sourceId(), s.targetId());
                            if (request.allowedSubstitutions().contains(candidateSub)) applicable.add(candidateSub);
                        }
                        applicable.sort(SUB_ORDER);
                        var chosen = new ArrayList<Substitution>();
                        final boolean[] matched = {selectionMatched};
                        enumerateSubsets(applicable, 0, chosen, subset -> {
                            checkDeadline();
                            IdentityService.ResourceCombination applied;
                            try {
                                applied = CombinationLegality.applySubstitutions(
                                    new IdentityService.ResourceCombination(base.id(), base.equipmentIds(), base.staffResourceIds(), base.roomIds()),
                                    subset.stream().map(s -> new IdentityService.ResourceSubstitution(
                                        s.combinationId(), s.resourceKind(), s.sourceId(), s.targetId())).toList());
                            } catch (CombinationLegality.DuplicatePhysicalUnit duplicate) {
                                countEnumeration(0);
                                return;
                            } catch (IllegalArgumentException invalidSubset) {
                                countEnumeration(0);
                                return;
                            }
                            boolean matchesSelection = (!hasSelectionFilter)
                                || ((item.equipmentIds() == null || sameSet(item.equipmentIds(), applied.equipmentIds()))
                                    && (item.staffResourceIds() == null || sameSet(item.staffResourceIds(), applied.staffResourceIds())));
                            if (hasSelectionFilter && matchesSelection) matched[0] = true;
                            if (!matchesSelection) {
                                countEnumeration(0);
                                return;
                            }
                            if (!currentLegality(rule, applied)) {
                                countEnumeration(0);
                                return;
                            }
                            var unitResources = unitResources(applied, snapshot);
                            if (unitResources == null) {
                                countEnumeration(0);
                                return;
                            }
                            var chosenUnits = new ArrayList<CapacityUnit>();
                            expandUnits(0, unitResources, chosenUnits, unitList -> {
                                checkDeadline();
                                countEnumeration(unitList.size());
                                emitCandidate(item, rule, base, applied, subset, unitList, slices, policy, zone);
                            });
                        });
                        selectionMatched = matched[0];
                    }
                } catch (SearchBudgetExceeded exceeded) {
                    recordBudget(exceeded);
                    budgetHit[0] = true;
                }
                if (!budgetHit[0] && hasSelectionFilter && !selectionMatched) throw new IdentityService.Conflict();
                if (budgetHit[0]) break;
            }
            } catch (SearchBudgetExceeded exceeded) {
                recordBudget(exceeded);
            }
        }

        private boolean currentLegality(FrozenRule rule, IdentityService.ResourceCombination applied) {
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

        private List<UnitResource> unitResources(IdentityService.ResourceCombination applied, Snapshot snapshot) {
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

        private void emitCandidate(Item item, FrozenRule rule, FrozenCombination base, IdentityService.ResourceCombination applied,
                                   List<Substitution> subset, List<ResourceSearchUnit> units,
                                   List<DateSlice> slices, FrozenPolicy policy, ZoneId zone) {
            var offsets = rule.offsets();
            var patientOffset = offsets.get(OccupationResourceKind.PATIENT);
            var requirements = new ArrayList<OffsetAvailability.Requirement>();
            requirements.add(new OffsetAvailability.Requirement("PATIENT",
                Duration.ofSeconds(-(long) patientOffset.beforeSeconds()),
                Duration.ofSeconds((long) rule.durationSeconds() + patientOffset.plannedAfterSeconds()),
                List.of(new TimeInterval(request.windowStart(), request.windowEnd()))));
            var selectedKeys = new ArrayList<ResourceKey>();
            for (var unit : units) {
                var kind = CalendarResourceKind.valueOf(unit.resourceKind());
                var key = new ResourceKey(kind, unit.resourceId());
                selectedKeys.add(key);
                OccupationResourceKind offsetKind = switch (kind) {
                    case EQUIPMENT -> OccupationResourceKind.EQUIPMENT;
                    case STAFF -> OccupationResourceKind.STAFF;
                    case ROOM -> OccupationResourceKind.ROOM;
                };
                var offset = offsets.get(offsetKind);
                var freeWindows = snapshot.configurationWindows().getOrDefault(key, List.of());
                requirements.add(new OffsetAvailability.Requirement(
                    kind.name() + ":" + unit.resourceId(),
                    Duration.ofSeconds(-(long) offset.beforeSeconds()),
                    Duration.ofSeconds((long) rule.durationSeconds() + offset.plannedAfterSeconds()),
                    freeWindows));
            }
            List<OffsetAvailability.StartRange> starts;
            try {
                starts = new OffsetAvailability().findStarts(base.id().toString(), requirements,
                    new OffsetAvailability.StartRange(request.windowStart(), request.windowEnd())).starts();
            } catch (DateTimeException | ArithmeticException unsupported) {
                reasons.add("UNSUPPORTED_INTERVAL_SPAN");
                addLimitation("UNSUPPORTED_INTERVAL_SPAN", "INTERVAL_SPAN",
                    "itemId=" + item.itemId() + "; combinationId=" + base.id() + "; offset arithmetic exceeded supported range",
                    null, null);
                return;
            }
            var domains = new ArrayList<ResourceSearchStartDomain>();
            for (var slice : slices) {
                var withinSlice = OffsetAvailability.intersect(starts,
                    List.of(new OffsetAvailability.StartRange(slice.start(), slice.end())));
                for (var range : withinSlice) {
                    domains.add(new ResourceSearchStartDomain(range.earliest(), range.latest(), slice.date(), policy.zoneId()));
                }
            }
            if (domains.isEmpty()) return;
            if (outputStartDomains + domains.size() > budgets.maxOutputStartDomains()) {
                throw new SearchBudgetExceeded("OUTPUT_START_DOMAINS", budgets.maxOutputStartDomains(),
                    outputStartDomains + domains.size());
            }
            outputStartDomains += domains.size();

            var quotaChecks = new ArrayList<RequiredQuota>();
            for (var key : selectedKeys) {
                quotaChecks.add(new RequiredQuota(QuotaResourceKind.valueOf(key.kind().name()), key.resourceId()));
            }
            for (var need : rule.consumableNeeds()) {
                quotaChecks.add(new RequiredQuota(QuotaResourceKind.CONSUMABLE, need.consumableId()));
            }
            quotaChecks.sort(Comparator.comparing((RequiredQuota q) -> q.kind().name())
                .thenComparing(q -> q.resourceId().toString()));
            var dates = new LinkedHashSet<LocalDate>();
            for (var domain : domains) dates.add(domain.localDate());
            var businessDates = new ArrayList<>(dates);
            businessDates.sort(Comparator.naturalOrder());
            for (var date : businessDates) {
                for (var check : quotaChecks) {
                    var bucket = snapshot.quotaBuckets().get(new QuotaKey(check.kind(), check.resourceId(), date));
                    String detail = "itemId=" + item.itemId() + "; resourceKind=" + check.kind().name()
                        + "; resourceId=" + check.resourceId() + "; businessDate=" + date + "; zoneId=" + policy.zoneId();
                    if (bucket == null) {
                        reasons.add("MISSING_QUOTA_DEFINITION");
                        addLimitation("MISSING_QUOTA_DEFINITION", "QUOTA_DEFINITION", detail, null, null);
                    } else if (!bucket.zoneId().equals(policy.zoneId())) {
                        reasons.add("QUOTA_ZONE_MISMATCH");
                        addLimitation("QUOTA_ZONE_MISMATCH", "QUOTA_DEFINITION",
                            detail + "; bucketZoneId=" + bucket.zoneId(), null, null);
                    }
                }
            }

            var appliedSubstitutions = subset.stream()
                .sorted(SUB_ORDER)
                .map(s -> new ResourceSearchAppliedSubstitution(s.combinationId(), s.resourceKind().name(), s.sourceId(), s.targetId()))
                .toList();
            candidates.add(new ResourceSearchCandidate(item.itemId(), rule.examItemId(), base.id(),
                appliedSubstitutions, List.copyOf(units), List.copyOf(domains), List.copyOf(businessDates)));
        }

        private void expandUnits(int index, List<UnitResource> resources, List<CapacityUnit> chosenUnits,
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

        private void enumerateSubsets(List<Substitution> applicable, int next, List<Substitution> chosen,
                                      java.util.function.Consumer<List<Substitution>> consumer) {
            // Prefix DFS over sorted tuples emits [] then subsets in stable lexicographic tuple order.
            consumer.accept(List.copyOf(chosen));
            for (int i = next; i < applicable.size(); i++) {
                chosen.add(applicable.get(i));
                enumerateSubsets(applicable, i + 1, chosen, consumer);
                chosen.removeLast();
            }
        }

        private List<DateSlice> dateSlices(Item item, ResourceSearchRequest.Request request, FrozenPolicy policy,
                                           ZoneId zone, Instant leadLow, Instant leadHigh) {
            LocalDate start = request.windowStart().atZone(zone).toLocalDate();
            LocalDate end = request.windowEnd().minusNanos(1000).atZone(zone).toLocalDate();
            if (start.isBefore(policy.firstDate())) start = policy.firstDate();
            if (end.isAfter(policy.lastDate())) end = policy.lastDate();
            var slices = new ArrayList<DateSlice>();
            if (start.isAfter(end)) return slices;
            // Request span is bounded to 168h, so at most a handful of local dates are considered.
            for (LocalDate date = start; !date.isAfter(end); date = date.plusDays(1)) {
                Instant dayStart = date.atStartOfDay(zone).toInstant();
                Instant dayEnd = date.plusDays(1).atStartOfDay(zone).toInstant().minusNanos(1000);
                Instant lo = dayStart.isAfter(leadLow) ? dayStart : leadLow;
                Instant hi = dayEnd.isBefore(leadHigh) ? dayEnd : leadHigh;
                if (!lo.isAfter(hi)) slices.add(new DateSlice(date, lo, hi));
            }
            return slices;
        }

        private boolean sameSet(List<UUID> left, List<UUID> right) {
            return new HashSet<>(left).equals(new HashSet<>(right));
        }

        ResourceSearchResult finish() {
            var scope = new ResourceSearchScope(snapshot.tenantId(), snapshot.patientId(),
                request.windowStart(), request.windowEnd());
            var order = new ResourceSearchOrderRef(snapshot.orderId(), snapshot.revision());
            String scopeText = "tenantId=" + snapshot.tenantId() + "; orderId=" + snapshot.orderId()
                + "; window=[" + request.windowStart() + "," + request.windowEnd() + ")";
            var sourceCoverage = new LinkedHashMap<String, ResourceSearchSourceStatus>();
            sourceCoverage.put("CONFIGURATION", new ResourceSearchSourceStatus("READY",
                scopeText + "; resourceScope=policy-referenced; snapshotId=" + snapshotId));
            sourceCoverage.put("ALLOCATIONS", new ResourceSearchSourceStatus("MISSING",
                scopeText + "; resourceUnits=candidate-unit-mappings; reason=AUTHORITY_SOURCE_NOT_READY"));
            sourceCoverage.put("PATIENT_BLOCKS", new ResourceSearchSourceStatus("MISSING",
                "tenantId=" + snapshot.tenantId() + "; patientId=" + snapshot.patientId()
                    + "; window=[" + request.windowStart() + "," + request.windowEnd() + "); reason=AUTHORITY_SOURCE_NOT_READY"));
            sourceCoverage.put("ACTUAL_USAGE", new ResourceSearchSourceStatus("MISSING",
                scopeText + "; resourceUnits=candidate-unit-mappings; reason=AUTHORITY_SOURCE_NOT_READY"));
            sourceCoverage.put("STOCK_BALANCE", new ResourceSearchSourceStatus("MISSING",
                scopeText + "; consumables=policy-referenced; reason=AUTHORITY_SOURCE_NOT_READY"));
            sourceCoverage.put("QUOTA_BALANCE", new ResourceSearchSourceStatus("MISSING",
                scopeText + "; buckets=policy-referenced; reason=AUTHORITY_SOURCE_NOT_READY"));

            var refs = new ArrayList<ResourceSearchRuleRef>();
            for (var b : snapshot.bindings()) {
                refs.add(new ResourceSearchRuleRef(b.itemId(), b.examItemId(), b.ruleRef(), b.ruleDigest(),
                    b.sourceVersion(), b.formatVersion(), b.effectiveAt()));
            }
            refs.sort(Comparator.comparing(r -> r.itemId().toString()));
            var emptyVersions = new ResourceSearchSourceVersions(List.of(), List.of(), List.of());

            try {
                checkDeadline();
                var resources = new ArrayList<ResourceSearchResourceVersion>();
                for (var fact : snapshot.equipment().values()) {
                    resources.add(new ResourceSearchResourceVersion(CalendarResourceKind.EQUIPMENT.name(), fact.id(), fact.version(), null, null));
                }
                for (var fact : snapshot.staff().values()) {
                    resources.add(new ResourceSearchResourceVersion(CalendarResourceKind.STAFF.name(), fact.resourceId(),
                        fact.resourceVersion(), fact.staffId(), fact.memberVersion()));
                }
                for (var fact : snapshot.rooms().values()) {
                    resources.add(new ResourceSearchResourceVersion(CalendarResourceKind.ROOM.name(), fact.id(), fact.version(), null, null));
                }
                resources.sort(Comparator.comparing((ResourceSearchResourceVersion r) -> r.resourceKind())
                    .thenComparing(r -> r.resourceId().toString()));
                checkDeadline();
                var consumables = new ArrayList<ResourceSearchConsumableVersion>();
                for (var fact : snapshot.consumables().values()) {
                    consumables.add(new ResourceSearchConsumableVersion(fact.id(), fact.version()));
                }
                consumables.sort(Comparator.comparing(c -> c.consumableId().toString()));
                var quotaDefinitions = new ArrayList<ResourceSearchQuotaDefinition>();
                for (var q : snapshot.quotaBuckets().values()) {
                    quotaDefinitions.add(new ResourceSearchQuotaDefinition(q.id(), q.kind().name(), q.resourceId(),
                        q.businessDate(), q.zoneId(), q.version()));
                }
                quotaDefinitions.sort(Comparator.comparing((ResourceSearchQuotaDefinition q) -> q.resourceKind())
                    .thenComparing(q -> q.resourceId().toString())
                    .thenComparing(q -> q.businessDate())
                    .thenComparing(q -> q.bucketId().toString()));
                checkDeadline();
                var sourceVersions = new ResourceSearchSourceVersions(List.copyOf(resources), List.copyOf(consumables), List.copyOf(quotaDefinitions));

                String outcome = incomplete ? "INCOMPLETE" : (candidates.isEmpty() ? "EMPTY" : "NONEMPTY");
                boolean complete = !incomplete;
                var result = new ResourceSearchResult(snapshotId, snapshot.asOf(), scope, order, List.copyOf(refs),
                    sourceVersions, "CONFIGURATION_ONLY", sourceCoverage, List.copyOf(candidates), outcome,
                    "UNKNOWN", List.copyOf(reasons), complete, List.copyOf(limitations));
                return enforceResponseBudget(result, scope, order, refs, sourceVersions, sourceCoverage);
            } catch (SearchBudgetExceeded exceeded) {
                recordBudget(exceeded);
                // Discard unverified candidates on tail timeout; return minimal restricted UNKNOWN if it fits byte budget, else 503.
                var minimal = buildResult(scope, order, refs, emptyVersions, sourceCoverage, List.of());
                if (jsonBytes(minimal) <= budgets.maxResponseBytes()) return minimal;
                throw new ResourceSearchUnavailable(new IllegalStateException(
                    "computation deadline exceeded and minimal restricted response exceeds maxResponseBytes=" + budgets.maxResponseBytes()));
            }
        }

        private record ByteMeasure(long bytes, boolean exact) {}

        private ResourceSearchResult enforceResponseBudget(ResourceSearchResult initial, ResourceSearchScope scope,
                                                           ResourceSearchOrderRef order, List<ResourceSearchRuleRef> refs,
                                                           ResourceSearchSourceVersions versions,
                                                           Map<String, ResourceSearchSourceStatus> coverage) {
            checkDeadline();
            int limit = budgets.maxResponseBytes();
            var initialMeasure = measureInitial(initial, limit);
            if (initialMeasure.bytes() <= limit) return initial;
            long observed = initialMeasure.bytes();
            reasons.add("BUDGET_EXHAUSTED");
            String detail = initialMeasure.exact()
                ? "Response exceeded budget; retained a prefix of candidates/source data and marked the result incomplete."
                : "Response exceeded budget (short-circuit lower bound observed>=" + observed
                    + "); retained a prefix of candidates/source data and marked the result incomplete.";
            addLimitation("BUDGET_EXHAUSTED", "RESPONSE_BYTES", detail, (long) limit, observed);
            // Binary search the largest candidate prefix that fits using short-circuit byte counting.
            int lo = 0, hi = candidates.size() - 1, best = 0;
            boolean anyFits = false;
            while (lo <= hi) {
                checkDeadline();
                int mid = (lo + hi) >>> 1;
                var candidateTrial = buildResult(scope, order, refs, versions, coverage, candidates.subList(0, mid + 1));
                if (fitsBudget(candidateTrial, limit)) {
                    best = mid + 1; anyFits = true; lo = mid + 1;
                } else {
                    hi = mid - 1;
                }
            }
            var kept = anyFits ? candidates.subList(0, best) : List.<ResourceSearchCandidate>of();
            var result = buildResult(scope, order, refs, versions, coverage, kept);
            if (!fitsBudget(result, limit)) {
                // Still too large: shrink source-version detail lists from their tails.
                var resources = versions.resources();
                var consumables = versions.consumables();
                var quotas = versions.quotaDefinitions();
                while (!fitsBudget(result, limit)
                    && (!resources.isEmpty() || !consumables.isEmpty() || !quotas.isEmpty())) {
                    checkDeadline();
                    if (!quotas.isEmpty()) quotas = quotas.subList(0, quotas.size() / 2);
                    else if (!consumables.isEmpty()) consumables = consumables.subList(0, consumables.size() / 2);
                    else resources = resources.subList(0, resources.size() / 2);
                    result = buildResult(scope, order, refs, new ResourceSearchSourceVersions(List.copyOf(resources),
                        List.copyOf(consumables), List.copyOf(quotas)), coverage, kept);
                }
            }
            checkDeadline();
            // Final verification of actual serialized UTF-8 byte length; never return an oversized 200 or truncated JSON.
            int finalBytes = jsonBytes(result);
            if (finalBytes > limit) {
                throw new ResourceSearchUnavailable(new IllegalStateException(
                    "minimal valid response (" + finalBytes + " bytes) exceeds maxResponseBytes=" + limit));
            }
            return result;
        }

        private ResourceSearchResult buildResult(ResourceSearchScope scope, ResourceSearchOrderRef order,
                                                 List<ResourceSearchRuleRef> refs, ResourceSearchSourceVersions versions,
                                                 Map<String, ResourceSearchSourceStatus> coverage,
                                                 List<ResourceSearchCandidate> candidateList) {
            return new ResourceSearchResult(snapshotId, snapshot.asOf(), scope, order, List.copyOf(refs),
                versions, "CONFIGURATION_ONLY", coverage, List.copyOf(candidateList), "INCOMPLETE", "UNKNOWN",
                List.copyOf(reasons), false, List.copyOf(limitations));
        }

        private static final int EXACT_OBSERVE_EXTRA_BYTES = 65536;
        private static final class ByteLimitExceeded extends RuntimeException {
            static final ByteLimitExceeded INSTANCE = new ByteLimitExceeded();
            private ByteLimitExceeded() { super(null, null, false, false); }
        }
        private static final class ShortCircuitCountingStream extends java.io.OutputStream {
            private final long maxBytes;
            private long count;
            ShortCircuitCountingStream(long maxBytes) { this.maxBytes = maxBytes; }
            long count() { return count; }
            @Override public void write(int b) {
                count++;
                if (count > maxBytes) throw ByteLimitExceeded.INSTANCE;
            }
            @Override public void write(byte[] b, int off, int len) {
                count += len;
                if (count > maxBytes) throw ByteLimitExceeded.INSTANCE;
            }
        }

        private ByteMeasure measureInitial(ResourceSearchResult result, int limit) {
            long hardCap = (long) limit + EXACT_OBSERVE_EXTRA_BYTES;
            var out = new ShortCircuitCountingStream(hardCap);
            try {
                responseMapper.writeValue(out, result);
                return new ByteMeasure(out.count(), true);
            } catch (ByteLimitExceeded exceeded) {
                return new ByteMeasure(hardCap + 1, false);
            } catch (java.io.IOException e) {
                if (e.getCause() instanceof ByteLimitExceeded) return new ByteMeasure(hardCap + 1, false);
                throw new IllegalStateException("cannot serialize resource search response", e);
            }
        }

        private boolean fitsBudget(ResourceSearchResult result, int limit) {
            var out = new ShortCircuitCountingStream(limit);
            try {
                responseMapper.writeValue(out, result);
                return out.count() <= limit;
            } catch (ByteLimitExceeded exceeded) {
                return false;
            } catch (java.io.IOException e) {
                if (e.getCause() instanceof ByteLimitExceeded) return false;
                throw new IllegalStateException("cannot serialize resource search response", e);
            }
        }

        private int jsonBytes(ResourceSearchResult result) {
            try { return responseMapper.writeValueAsBytes(result).length; }
            catch (JsonProcessingException e) { throw new IllegalStateException("cannot serialize resource search response", e); }
        }
    }
}
