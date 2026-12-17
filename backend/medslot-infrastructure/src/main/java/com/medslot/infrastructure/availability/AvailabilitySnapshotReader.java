package com.medslot.infrastructure.availability;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.infrastructure.availability.AvailabilitySnapshot.*;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.CalendarResourceKind;
import com.medslot.infrastructure.identity.IdentityService.OccupationResourceKind;
import com.medslot.infrastructure.identity.ResourceConfiguration.QuotaResourceKind;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.*;
import java.time.format.DateTimeParseException;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/** Batch-reads all Phase I configuration/current-resource facts from one short read-only snapshot. */
public final class AvailabilitySnapshotReader {
    private final ObjectMapper mapper;

    public AvailabilitySnapshotReader(ObjectMapper mapper) {
        this.mapper = Objects.requireNonNull(mapper);
    }

    public Snapshot read(IdentityService.ReadOnlySnapshotContext ctx, ResourceSearchRequest.Request request, SearchBudgets budgets) {
        var jdbc = ctx.jdbc();
        var tenantId = ctx.actor().tenantId();
        checkDeadline(ctx);

        // 1. Order and exact expected revision.
        List<OrderHead> heads = query(jdbc, """
            SELECT o.id,o.patient_id,r.revision
            FROM exam_order o
            LEFT JOIN exam_order_revision r ON r.tenant_id=o.tenant_id AND r.order_id=o.id
            WHERE o.tenant_id=? AND o.id=?
            ORDER BY r.revision DESC NULLS LAST
            LIMIT 1
            """, (rs, n) -> {
                long revision = rs.getLong(3);
                boolean missing = rs.wasNull();
                return new OrderHead(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), missing ? null : revision);
            }, tenantId, request.orderId());
        if (heads.isEmpty()) throw new IdentityService.NotFound();
        var head = heads.getFirst();
        if (head.revision() == null || head.revision() != request.expectedRevision()) throw new IdentityService.Conflict();
        checkDeadline(ctx);

        // 2. Immutable bindings for the requested revision with exact published snapshots.
        List<RuleBinding> bindingList = query(jdbc, """
            SELECT b.item_id,b.exam_item_id,b.rule_ref,s.exam_item_id AS snapshot_exam,
                   s.source_version,s.format_version,s.payload,s.digest,s.effective_at
            FROM exam_order_rule_binding b
            JOIN exam_rule_snapshot s ON s.tenant_id=b.tenant_id AND s.id=b.rule_ref
            WHERE b.tenant_id=? AND b.order_id=? AND b.revision=?
            ORDER BY b.item_id
            """, (rs, n) -> new RuleBinding(
                rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                rs.getString("digest"), rs.getLong("source_version"), rs.getInt("format_version"),
                rs.getObject("effective_at", OffsetDateTime.class).toInstant(), rs.getString("payload")),
            tenantId, request.orderId(), request.expectedRevision());
        var bindings = new ArrayList<>(bindingList);
        bindings.sort(Comparator.comparing(b -> b.itemId().toString()));
        var bindingByItem = new HashMap<UUID, RuleBinding>();
        for (var b : bindings) bindingByItem.put(b.itemId(), b);
        var expectedByItem = new HashMap<UUID, ResourceSearchRequest.Item>();
        for (var item : request.items()) {
            if (expectedByItem.put(item.itemId(), item) != null) throw new IllegalArgumentException("duplicate itemId");
        }
        for (var item : request.items()) {
            var bound = bindingByItem.get(item.itemId());
            if (bound == null) throw new IdentityService.NotFound();
            if (!bound.ruleRef().equals(item.ruleRef()) || !bound.ruleDigest().equals(item.ruleDigest())) {
                throw new IdentityService.Conflict();
            }
        }
        if (expectedByItem.size() != bindings.size()) throw new IllegalArgumentException("incomplete item set");
        for (var b : bindings) {
            if (!expectedByItem.containsKey(b.itemId())) throw new IllegalArgumentException("incomplete item set");
        }
        if (!bindings.isEmpty()) {
            var examIds = bindings.stream().map(RuleBinding::examItemId).distinct().toList();
            List<LatestRule> latest = query(jdbc, """
                WITH tick AS MATERIALIZED (SELECT clock_timestamp() AS sampled_at)
                SELECT DISTINCT ON (s.exam_item_id) s.exam_item_id, s.id, s.source_version, s.effective_at, tick.sampled_at
                FROM exam_rule_snapshot s CROSS JOIN tick
                WHERE s.tenant_id=? AND s.exam_item_id=ANY(?)
                ORDER BY s.exam_item_id, s.source_version DESC
                """, (rs, n) -> new LatestRule(
                    rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getLong(3),
                    rs.getObject(4, OffsetDateTime.class).toInstant(),
                    rs.getObject(5, OffsetDateTime.class).toInstant()),
                tenantId, examIds);
            var latestByExam = new HashMap<UUID, UUID>();
            Instant resampled = null;
            for (var l : latest) {
                if (l.effectiveAt().isAfter(l.sampledAt())) {
                    if (resampled == null) {
                        resampled = jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
                    }
                    if (l.effectiveAt().isAfter(resampled)) {
                        throw new IdentityService.ClockUncertain(l.sourceVersion(), l.effectiveAt(), resampled,
                            "AvailabilitySnapshotReader.read");
                    }
                }
                latestByExam.put(l.examItemId(), l.id());
            }
            for (var b : bindings) {
                if (!b.ruleRef().equals(latestByExam.get(b.examItemId()))) throw new IdentityService.Conflict();
            }
        }
        List<OrderDependencyEdge> orderDependencies = query(jdbc, """
            SELECT item_id,prerequisite_item_id,min_gap_seconds
            FROM exam_order_dependency
            WHERE tenant_id=? AND order_id=? AND revision=?
            ORDER BY item_id,prerequisite_item_id
            """, (rs, n) -> new OrderDependencyEdge(
                rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getInt(3)),
            tenantId, request.orderId(), request.expectedRevision());
        checkDeadline(ctx);

        // 3. Parse frozen payloads and collect the bounded resource set for batched reads.
        var rulesByItem = new LinkedHashMap<UUID, FrozenRule>();
        var equipmentIds = new LinkedHashSet<UUID>();
        var staffIds = new LinkedHashSet<UUID>();
        var roomIds = new LinkedHashSet<UUID>();
        var consumableIds = new LinkedHashSet<UUID>();
        int maxBefore = 0, maxAfter = 0;
        for (var binding : bindings) {
            var rule = parseRule(binding, mapper);
            rulesByItem.put(binding.itemId(), rule);
            for (var combination : rule.combinations()) {
                equipmentIds.addAll(combination.equipmentIds());
                staffIds.addAll(combination.staffResourceIds());
                roomIds.addAll(combination.roomIds());
            }
            for (var substitution : rule.substitutions()) {
                if (substitution.resourceKind() == CalendarResourceKind.EQUIPMENT) {
                    equipmentIds.add(substitution.sourceId());
                    equipmentIds.add(substitution.targetId());
                } else {
                    staffIds.add(substitution.sourceId());
                    staffIds.add(substitution.targetId());
                }
            }
            for (var need : rule.consumableNeeds()) consumableIds.add(need.consumableId());
            if (rule.problems().isEmpty() && rule.durationSeconds() != null) {
                long maxSpan = Duration.ofDays(31).getSeconds();
                boolean spanSupported = rule.offsets().values().stream().allMatch(o ->
                    (long) rule.durationSeconds() + o.beforeSeconds() + o.plannedAfterSeconds() <= maxSpan);
                if (spanSupported) {
                    for (var offset : rule.offsets().values()) {
                        maxBefore = Math.max(maxBefore, offset.beforeSeconds());
                        maxAfter = Math.max(maxAfter, offset.plannedAfterSeconds());
                    }
                }
            }
        }
        Instant readStart, readEnd;
        try {
            readStart = request.windowStart().minusSeconds(maxBefore);
            readEnd = request.windowEnd().plusSeconds(maxAfter);
        } catch (DateTimeException | ArithmeticException overflow) {
            throw new IllegalArgumentException("window with configured offsets is outside supported time range");
        }

        // 4. Fixed table-group batch reads using typed uuid[] arrays (no per-combination N+1).
        var equipmentRows = new HashMap<UUID, EquipmentRow>();
        if (!equipmentIds.isEmpty()) {
            for (var row : query(jdbc, "SELECT id,operating_status,version FROM equipment WHERE tenant_id=? AND id=ANY(?)",
                (rs, n) -> new EquipmentRow(rs.getObject(1, UUID.class), rs.getString(2), rs.getLong(3)),
                tenantId, equipmentIds)) equipmentRows.put(row.id(), row);
        }
        var equipmentCapabilities = new HashMap<UUID, Set<String>>();
        if (!equipmentIds.isEmpty()) {
            query(jdbc, "SELECT equipment_id,code FROM equipment_capability WHERE tenant_id=? AND equipment_id=ANY(?)",
                (rs, n) -> equipmentCapabilities
                    .computeIfAbsent(rs.getObject(1, UUID.class), k -> new LinkedHashSet<>())
                    .add(rs.getString(2)),
                tenantId, equipmentIds);
        }
        var equipmentFacts = new LinkedHashMap<UUID, EquipmentFact>();
        equipmentRows.values().stream().sorted(Comparator.comparing(r -> r.id().toString())).forEach(row ->
            equipmentFacts.put(row.id(), new EquipmentFact(row.id(), row.version(), row.operatingStatus(),
                equipmentCapabilities.getOrDefault(row.id(), Set.of()))));
        checkDeadline(ctx);

        var staffRows = new HashMap<UUID, StaffRow>();
        if (!staffIds.isEmpty()) {
            for (var row : query(jdbc, """
                SELECT r.id,r.staff_id,r.kind,r.version,r.operating_status,
                       m.version AS member_version,m.active AS member_active
                FROM staff_resource r
                JOIN staff_member m ON (m.tenant_id,m.id)=(r.tenant_id,r.staff_id)
                WHERE r.tenant_id=? AND r.id=ANY(?)
                """, (rs, n) -> new StaffRow(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                    rs.getString(3), rs.getLong(4), rs.getString(5), rs.getLong(6), rs.getBoolean(7)),
                tenantId, staffIds)) staffRows.put(row.resourceId(), row);
        }
        var staffExamQuals = new HashMap<UUID, Set<UUID>>();
        var examIdsForQualification = bindings.stream().map(RuleBinding::examItemId).distinct().toList();
        if (!staffIds.isEmpty() && !examIdsForQualification.isEmpty()) {
            query(jdbc, "SELECT resource_id,exam_item_id FROM staff_exam_qualification WHERE tenant_id=? AND resource_id=ANY(?) AND exam_item_id=ANY(?)",
                (rs, n) -> staffExamQuals
                    .computeIfAbsent(rs.getObject(1, UUID.class), k -> new LinkedHashSet<>())
                    .add(rs.getObject(2, UUID.class)),
                tenantId, staffIds, examIdsForQualification);
        }
        var staffEquipmentQuals = new HashMap<UUID, Set<UUID>>();
        if (!staffIds.isEmpty() && !equipmentIds.isEmpty()) {
            query(jdbc, "SELECT resource_id,equipment_id FROM staff_equipment_qualification WHERE tenant_id=? AND resource_id=ANY(?) AND equipment_id=ANY(?)",
                (rs, n) -> staffEquipmentQuals
                    .computeIfAbsent(rs.getObject(1, UUID.class), k -> new LinkedHashSet<>())
                    .add(rs.getObject(2, UUID.class)),
                tenantId, staffIds, equipmentIds);
        }
        var staffFacts = new LinkedHashMap<UUID, StaffFact>();
        staffRows.values().stream().sorted(Comparator.comparing(r -> r.resourceId().toString())).forEach(row ->
            staffFacts.put(row.resourceId(), new StaffFact(row.resourceId(), row.staffId(), row.kind(),
                row.resourceVersion(), row.memberVersion(), row.memberActive(), row.operatingStatus(),
                staffExamQuals.getOrDefault(row.resourceId(), Set.of()),
                staffEquipmentQuals.getOrDefault(row.resourceId(), Set.of()))));
        checkDeadline(ctx);

        var roomRows = new HashMap<UUID, RoomRow>();
        if (!roomIds.isEmpty()) {
            for (var row : query(jdbc, "SELECT id,operating_status,version FROM exam_room WHERE tenant_id=? AND id=ANY(?)",
                (rs, n) -> new RoomRow(rs.getObject(1, UUID.class), rs.getString(2), rs.getLong(3)),
                tenantId, roomIds)) roomRows.put(row.id(), row);
        }
        var roomExamSupport = new HashMap<UUID, Set<UUID>>();
        if (!roomIds.isEmpty() && !examIdsForQualification.isEmpty()) {
            query(jdbc, "SELECT room_id,exam_item_id FROM room_exam_item WHERE tenant_id=? AND room_id=ANY(?) AND exam_item_id=ANY(?)",
                (rs, n) -> roomExamSupport
                    .computeIfAbsent(rs.getObject(1, UUID.class), k -> new LinkedHashSet<>())
                    .add(rs.getObject(2, UUID.class)),
                tenantId, roomIds, examIdsForQualification);
        }
        var roomCompatibility = new HashMap<UUID, Set<UUID>>();
        if (!roomIds.isEmpty() && !equipmentIds.isEmpty()) {
            query(jdbc, "SELECT room_id,equipment_id FROM room_equipment WHERE tenant_id=? AND room_id=ANY(?) AND equipment_id=ANY(?)",
                (rs, n) -> roomCompatibility
                    .computeIfAbsent(rs.getObject(1, UUID.class), k -> new LinkedHashSet<>())
                    .add(rs.getObject(2, UUID.class)),
                tenantId, roomIds, equipmentIds);
        }
        var roomFacts = new LinkedHashMap<UUID, RoomFact>();
        roomRows.values().stream().sorted(Comparator.comparing(r -> r.id().toString())).forEach(row ->
            roomFacts.put(row.id(), new RoomFact(row.id(), row.version(), row.operatingStatus(),
                roomExamSupport.getOrDefault(row.id(), Set.of()),
                roomCompatibility.getOrDefault(row.id(), Set.of()))));
        checkDeadline(ctx);

        var capacityUnits = new LinkedHashMap<ResourceKey, List<CapacityUnit>>();
        if (!equipmentIds.isEmpty() || !staffIds.isEmpty() || !roomIds.isEmpty()) {
            var fullUnitRows = query(jdbc, """
                SELECT resource_kind,resource_id,id,unit_index
                FROM resource_capacity_unit
                WHERE tenant_id=? AND (
                  (resource_kind='EQUIPMENT' AND resource_id=ANY(?)) OR
                  (resource_kind='STAFF' AND resource_id=ANY(?)) OR
                  (resource_kind='ROOM' AND resource_id=ANY(?)))
                """, (rs, n) -> new CapacityUnitRow(
                    new ResourceKey(CalendarResourceKind.valueOf(rs.getString(1)), rs.getObject(2, UUID.class)),
                    rs.getObject(3, UUID.class), rs.getInt(4)),
                tenantId, equipmentIds, staffIds, roomIds);
            for (var row : fullUnitRows) {
                capacityUnits.computeIfAbsent(row.key(), k -> new ArrayList<>()).add(new CapacityUnit(row.unitId(), row.unitIndex()));
            }
            var normalizedUnits = new LinkedHashMap<ResourceKey, List<CapacityUnit>>();
            for (var key : capacityUnits.keySet().stream().sorted(ResourceKey.ORDER).toList()) {
                var sorted = new ArrayList<>(capacityUnits.get(key));
                sorted.sort(Comparator.comparing(u -> u.id().toString()));
                normalizedUnits.put(key, List.copyOf(sorted));
            }
            capacityUnits = normalizedUnits;
        }
        checkDeadline(ctx);

        // 5. SQL baseline: OPEN minus (BREAK union maintenance), bounded by interval row budgets with limit+1 probes.
        var baseline = ConfigurationIntervalBaseline.read(jdbc, tenantId, readStart, readEnd,
            equipmentIds, staffIds, roomIds, budgets.maxIntervalRows());
        var configurationWindows = baseline.windows();
        long intervalRowsObserved = baseline.observedRows();
        boolean intervalBudgetExceeded = baseline.budgetExceeded();
        checkDeadline(ctx);
        if (intervalBudgetExceeded) {
            return new Snapshot(tenantId, head.orderId(), head.revision(), head.patientId(), ctx.asOf(),
                List.copyOf(bindings), List.copyOf(orderDependencies), Map.copyOf(rulesByItem), Map.copyOf(equipmentFacts), Map.copyOf(staffFacts),
                Map.copyOf(roomFacts), Map.copyOf(capacityUnits), Map.of(), Map.of(), Map.of(),
                readStart, readEnd, true, intervalRowsObserved);
        }

        // 6. Consumable definitions and bounded relevant daily quota definition rows.
        var consumables = new LinkedHashMap<UUID, ConsumableFact>();
        if (!consumableIds.isEmpty()) {
            for (var row : query(jdbc, "SELECT id,version FROM consumable_resource WHERE tenant_id=? AND id=ANY(?)",
                (rs, n) -> new ConsumableFact(rs.getObject(1, UUID.class), rs.getLong(2)), tenantId, consumableIds)) {
                consumables.put(row.id(), row);
            }
        }
        LocalDate minQuotaDate = null, maxQuotaDate = null;
        for (var rule : rulesByItem.values()) {
            if (rule.policy() == null) continue;
            ZoneId zone;
            try { zone = ZoneId.of(rule.policy().zoneId()); } catch (DateTimeException invalid) { continue; }
            LocalDate start = request.windowStart().atZone(zone).toLocalDate();
            LocalDate end = request.windowEnd().minusNanos(1000).atZone(zone).toLocalDate();
            if (start.isBefore(rule.policy().firstDate())) start = rule.policy().firstDate();
            if (end.isAfter(rule.policy().lastDate())) end = rule.policy().lastDate();
            if (start.isAfter(end)) continue;
            if (minQuotaDate == null || start.isBefore(minQuotaDate)) minQuotaDate = start;
            if (maxQuotaDate == null || end.isAfter(maxQuotaDate)) maxQuotaDate = end;
        }
        var quotaBuckets = new LinkedHashMap<QuotaKey, QuotaBucketFact>();
        if (minQuotaDate != null && maxQuotaDate != null
            && (!equipmentIds.isEmpty() || !staffIds.isEmpty() || !roomIds.isEmpty() || !consumableIds.isEmpty())) {
            query(jdbc, """
                SELECT id,resource_kind,resource_id,business_date,zone_id,general_capacity,reserved_capacity,version
                FROM resource_quota_bucket
                WHERE tenant_id=? AND business_date BETWEEN ? AND ?
                  AND ((resource_kind='EQUIPMENT' AND resource_id=ANY(?)) OR
                       (resource_kind='STAFF' AND resource_id=ANY(?)) OR
                       (resource_kind='ROOM' AND resource_id=ANY(?)) OR
                       (resource_kind='CONSUMABLE' AND resource_id=ANY(?)))
                ORDER BY resource_kind,resource_id,business_date,id
                """, (rs, n) -> {
                    var kind = QuotaResourceKind.valueOf(rs.getString(2));
                    var resourceId = rs.getObject(3, UUID.class);
                    var date = rs.getObject(4, LocalDate.class);
                    return new QuotaRow(new QuotaKey(kind, resourceId, date),
                        new QuotaBucketFact(rs.getObject(1, UUID.class), kind, resourceId, date,
                            rs.getString(5), rs.getInt(6), rs.getInt(7), rs.getLong(8)));
                }, tenantId, minQuotaDate, maxQuotaDate, equipmentIds, staffIds, roomIds, consumableIds)
                .forEach(row -> quotaBuckets.put(row.key(), row.fact()));
        }
        checkDeadline(ctx);
        return new Snapshot(tenantId, head.orderId(), head.revision(), head.patientId(), ctx.asOf(),
            List.copyOf(bindings), List.copyOf(orderDependencies), Map.copyOf(rulesByItem), Map.copyOf(equipmentFacts), Map.copyOf(staffFacts),
            Map.copyOf(roomFacts), Map.copyOf(capacityUnits), Map.copyOf(configurationWindows),
            Map.copyOf(consumables), Map.copyOf(quotaBuckets), readStart, readEnd, false, intervalRowsObserved);
    }

    private record OrderHead(UUID orderId, UUID patientId, Long revision) {}
    private record LatestRule(UUID examItemId, UUID id, long sourceVersion, Instant effectiveAt, Instant sampledAt) {}
    private record EquipmentRow(UUID id, String operatingStatus, long version) {}
    private record StaffRow(UUID resourceId, UUID staffId, String kind, long resourceVersion, String operatingStatus,
                            long memberVersion, boolean memberActive) {}
    private record RoomRow(UUID id, String operatingStatus, long version) {}
    private record CapacityUnitRow(ResourceKey key, UUID unitId, int unitIndex) {}
    private record ConfigWindowRow(ResourceKey key, Instant start, Instant end) {}
    private record QuotaRow(QuotaKey key, QuotaBucketFact fact) {}

    private static <T> List<T> query(JdbcTemplate jdbc, String sql, RowMapper<T> mapper, Object... args) {
        return jdbc.query(connection -> {
            PreparedStatement ps = connection.prepareStatement(sql);
            for (int i = 0; i < args.length; i++) bind(ps, connection, i + 1, args[i]);
            return ps;
        }, mapper);
    }
    private static void bind(PreparedStatement ps, java.sql.Connection connection, int index, Object value) throws SQLException {
        if (value == null) ps.setObject(index, null);
        else if (value instanceof Collection<?> values) ps.setArray(index, connection.createArrayOf("uuid", values.toArray(new UUID[0])));
        else if (value instanceof Instant instant) ps.setObject(index, OffsetDateTime.ofInstant(instant, ZoneOffset.UTC));
        else if (value instanceof LocalDate date) ps.setObject(index, date);
        else ps.setObject(index, value);
    }
    private static void checkDeadline(IdentityService.ReadOnlySnapshotContext ctx) {
        if (System.nanoTime() > ctx.deadlineNanos()) throw new IdentityService.SnapshotDeadlineExceeded();
    }

    public FrozenRule parseRule(RuleBinding binding, ObjectMapper mapper) {
        var problems = new ArrayList<ConfigProblem>();
        Integer duration = null, roomQuantity = null;
        var equipmentNeeds = new ArrayList<EquipmentNeedDef>();
        var staffNeeds = new ArrayList<StaffNeedDef>();
        var offsets = new EnumMap<OccupationResourceKind, FrozenOffset>(OccupationResourceKind.class);
        var combinations = new ArrayList<FrozenCombination>();
        var substitutions = new ArrayList<FrozenSubstitution>();
        var consumableNeeds = new ArrayList<FrozenConsumableNeed>();
        var dependencies = new ArrayList<FrozenDependency>();
        FrozenPolicy policy = null;
        JsonNode root = null;
        try {
            root = mapper.readTree(binding.payload());
        } catch (Exception unreadable) {
            problems.add(new ConfigProblem("MISSING_FROZEN_FIELD", "FROZEN_RULE",
                "itemId=" + binding.itemId() + "; unreadable frozen payload"));
        }
        if (root == null || !root.isObject()) {
            if (problems.isEmpty()) problems.add(new ConfigProblem("MISSING_FROZEN_FIELD", "FROZEN_RULE",
                "itemId=" + binding.itemId() + "; frozen payload is not an object"));
            return new FrozenRule(binding.itemId(), binding.examItemId(), binding.ruleRef(), binding.ruleDigest(),
                binding.sourceVersion(), binding.formatVersion(), binding.effectiveAt(), null, null,
                List.of(), List.of(), Map.of(), List.of(), List.of(), null, List.of(), List.of(), List.copyOf(problems));
        }
        JsonNode dur = root.path("exam").path("service_duration_seconds");
        if (dur.isIntegralNumber() && dur.canConvertToInt() && dur.intValue() > 0) duration = dur.intValue();
        else problems.add(new ConfigProblem("MISSING_FROZEN_FIELD", "FROZEN_RULE", "itemId=" + binding.itemId() + "; service_duration_seconds"));
        JsonNode rq = root.path("roomQuantity");
        if (rq.isIntegralNumber() && rq.canConvertToInt() && rq.intValue() >= 0 && rq.intValue() <= 100) roomQuantity = rq.intValue();
        else problems.add(new ConfigProblem("MISSING_FROZEN_FIELD", "FROZEN_RULE", "itemId=" + binding.itemId() + "; roomQuantity"));

        JsonNode eqNode = root.path("equipment");
        if (!eqNode.isArray()) problems.add(new ConfigProblem("MISSING_FROZEN_FIELD", "FROZEN_RULE", "itemId=" + binding.itemId() + "; equipment"));
        else for (var n : eqNode) {
            String code = n.path("capability_code").isTextual() ? n.get("capability_code").textValue() : null;
            Integer qty = intOrNull(n.path("quantity"));
            if (code == null || code.isBlank() || qty == null || qty < 1) {
                problems.add(new ConfigProblem("MISSING_FROZEN_FIELD", "FROZEN_RULE", "itemId=" + binding.itemId() + "; malformed equipment need"));
            } else equipmentNeeds.add(new EquipmentNeedDef(code, qty));
        }
        JsonNode stNode = root.path("staff");
        if (!stNode.isArray()) problems.add(new ConfigProblem("MISSING_FROZEN_FIELD", "FROZEN_RULE", "itemId=" + binding.itemId() + "; staff"));
        else for (var n : stNode) {
            String kind = n.path("kind").isTextual() ? n.get("kind").textValue() : null;
            Integer qty = intOrNull(n.path("quantity"));
            if (kind == null || !(kind.equals("DOCTOR") || kind.equals("TECHNICIAN")) || qty == null || qty < 1) {
                problems.add(new ConfigProblem("MISSING_FROZEN_FIELD", "FROZEN_RULE", "itemId=" + binding.itemId() + "; malformed staff need"));
            } else staffNeeds.add(new StaffNeedDef(kind, qty));
        }
        JsonNode offNode = root.path("offsets");
        if (!offNode.isArray()) problems.add(new ConfigProblem("MISSING_FROZEN_FIELD", "FROZEN_RULE", "itemId=" + binding.itemId() + "; offsets"));
        else for (var n : offNode) {
            OccupationResourceKind kind;
            try { kind = OccupationResourceKind.valueOf(n.path("resource_kind").asText()); } catch (IllegalArgumentException e) { kind = null; }
            Integer before = intOrNull(n.path("before_seconds")), after = intOrNull(n.path("after_seconds"));
            Integer buf = n.has("buffer_seconds") && !n.path("buffer_seconds").isNull()
                ? intOrNull(n.path("buffer_seconds")) : 0;
            if (kind == null || before == null || after == null || buf == null || before < 0 || after < 0 || buf < 0
                || offsets.put(kind, new FrozenOffset(before, after, buf)) != null) {
                problems.add(new ConfigProblem("MISSING_FROZEN_FIELD", "FROZEN_RULE", "itemId=" + binding.itemId() + "; malformed offsets"));
            }
        }
        if (offsets.size() != OccupationResourceKind.values().length) {
            problems.add(new ConfigProblem("MISSING_FROZEN_FIELD", "FROZEN_RULE", "itemId=" + binding.itemId() + "; incomplete offsets"));
        }
        JsonNode combosNode = root.path("combinations");
        if (!combosNode.isArray()) problems.add(new ConfigProblem("MISSING_FROZEN_FIELD", "FROZEN_RULE", "itemId=" + binding.itemId() + "; combinations"));
        else {
            var comboIds = new HashSet<UUID>();
            for (var n : combosNode) {
                UUID id = uuidOrNull(n.path("id"));
                var e = uuidListOrNull(n.path("equipmentIds"));
                var s = uuidListOrNull(n.path("staffResourceIds"));
                var r = uuidListOrNull(n.path("roomIds"));
                if (id == null || e == null || s == null || r == null || !comboIds.add(id)) {
                    problems.add(new ConfigProblem("MISSING_FROZEN_FIELD", "FROZEN_RULE", "itemId=" + binding.itemId() + "; malformed combination"));
                } else combinations.add(new FrozenCombination(id, e, s, r));
            }
        }
        JsonNode subsNode = root.path("substitutions");
        if (!subsNode.isArray()) problems.add(new ConfigProblem("MISSING_FROZEN_FIELD", "FROZEN_RULE", "itemId=" + binding.itemId() + "; substitutions"));
        else for (var n : subsNode) {
            UUID combinationId = uuidOrNull(n.path("combination_id"));
            String kindText = n.path("resource_kind").isTextual() ? n.get("resource_kind").textValue() : null;
            UUID source = uuidOrNull(n.path("source_id"));
            UUID target = uuidOrNull(n.path("target_id"));
            CalendarResourceKind kind = null;
            if (kindText != null && (kindText.equals("EQUIPMENT") || kindText.equals("STAFF"))) kind = CalendarResourceKind.valueOf(kindText);
            if (combinationId == null || kind == null || source == null || target == null || source.equals(target)) {
                problems.add(new ConfigProblem("MISSING_FROZEN_FIELD", "FROZEN_RULE", "itemId=" + binding.itemId() + "; malformed substitution"));
            } else substitutions.add(new FrozenSubstitution(combinationId, kind, source, target));
        }
        JsonNode depNode = root.path("dependencies");
        if (!depNode.isArray()) problems.add(new ConfigProblem("MISSING_FROZEN_FIELD", "FROZEN_RULE", "itemId=" + binding.itemId() + "; dependencies"));
        else for (var n : depNode) {
            UUID prereq = uuidOrNull(n.path("prerequisite_exam_item_id"));
            Integer gap = intOrNull(n.path("min_gap_seconds"));
            if (prereq == null || gap == null || gap < 0) {
                problems.add(new ConfigProblem("MISSING_FROZEN_FIELD", "FROZEN_RULE", "itemId=" + binding.itemId() + "; malformed dependency"));
            } else dependencies.add(new FrozenDependency(prereq, gap));
        }
        JsonNode consNode = root.get("consumableNeeds");
        if (consNode != null && !consNode.isNull()) {
            if (!consNode.isArray()) problems.add(new ConfigProblem("MISSING_FROZEN_FIELD", "FROZEN_RULE", "itemId=" + binding.itemId() + "; consumableNeeds"));
            else for (var n : consNode) {
                UUID consumable = uuidOrNull(n.path("consumable_id"));
                Integer qty = intOrNull(n.path("quantity"));
                if (consumable == null || qty == null || qty < 1 || qty > 1_000_000_000) {
                    problems.add(new ConfigProblem("MISSING_FROZEN_FIELD", "FROZEN_RULE", "itemId=" + binding.itemId() + "; malformed consumable need"));
                } else consumableNeeds.add(new FrozenConsumableNeed(consumable, qty));
            }
        }
        JsonNode policyNode = root.get("bookingPolicy");
        if (policyNode == null || policyNode.isNull()) {
            problems.add(new ConfigProblem("MISSING_POLICY", "POLICY", "itemId=" + binding.itemId() + "; frozen bookingPolicy absent or null"));
        } else {
            String zone = policyNode.path("zone_id").isTextual() ? policyNode.get("zone_id").textValue() : null;
            LocalDate first = dateOrNull(policyNode.path("first_date"));
            LocalDate last = dateOrNull(policyNode.path("last_date"));
            Integer minLead = intOrNull(policyNode.path("min_lead_seconds"));
            Integer maxLead = intOrNull(policyNode.path("max_lead_seconds"));
            boolean ok = zone != null && ZoneId.getAvailableZoneIds().contains(zone) && first != null && last != null
                && !last.isBefore(first) && minLead != null && maxLead != null && minLead >= 0 && maxLead >= minLead;
            if (!ok) {
                problems.add(new ConfigProblem("MISSING_POLICY", "POLICY", "itemId=" + binding.itemId() + "; invalid frozen bookingPolicy"));
            } else {
                policy = new FrozenPolicy(zone, first, last, minLead, maxLead);
            }
        }
        return new FrozenRule(binding.itemId(), binding.examItemId(), binding.ruleRef(), binding.ruleDigest(),
            binding.sourceVersion(), binding.formatVersion(), binding.effectiveAt(), duration, roomQuantity,
            List.copyOf(equipmentNeeds), List.copyOf(staffNeeds), Map.copyOf(offsets), List.copyOf(combinations),
            List.copyOf(substitutions), policy, List.copyOf(consumableNeeds), List.copyOf(dependencies),
            List.copyOf(problems));
    }
    private static Integer intOrNull(JsonNode node) {
        return node != null && node.isIntegralNumber() && node.canConvertToInt() ? node.intValue() : null;
    }
    private static UUID uuidOrNull(JsonNode node) {
        if (node == null || !node.isTextual()) return null;
        try { return UUID.fromString(node.textValue()); } catch (IllegalArgumentException invalid) { return null; }
    }
    private static LocalDate dateOrNull(JsonNode node) {
        if (node == null || !node.isTextual()) return null;
        try { return LocalDate.parse(node.textValue()); } catch (DateTimeParseException invalid) { return null; }
    }
    private static List<UUID> uuidListOrNull(JsonNode node) {
        if (node == null || !node.isArray()) return null;
        var result = new ArrayList<UUID>();
        for (var n : node) {
            UUID id = uuidOrNull(n);
            if (id == null) return null;
            result.add(id);
        }
        return List.copyOf(result);
    }
}
