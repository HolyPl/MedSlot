package com.medslot.infrastructure.incident;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.medslot.domain.availability.ExactAvailability;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.incident.RecoveryModel;
import com.medslot.domain.incident.RecoveryModel.*;
import com.medslot.infrastructure.availability.AvailabilitySnapshot.*;
import com.medslot.infrastructure.availability.AvailabilitySnapshotReader;
import com.medslot.infrastructure.availability.ConfigurationIntervalBaseline;
import com.medslot.infrastructure.booking.CanonicalHoldPlan;
import com.medslot.infrastructure.booking.PatientConstraintCodec;
import com.medslot.infrastructure.booking.PatientConstraintCodec.DecodedConstraints;
import com.medslot.infrastructure.identity.IdentityService.CalendarResourceKind;
import com.medslot.infrastructure.identity.IdentityService.OccupationResourceKind;
import com.medslot.infrastructure.identity.ResourceConfiguration.QuotaResourceKind;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * Authoritative multi-appointment recovery snapshot reader, exact continuous-interval domain compiler,
 * and L0/L1/L2 bounded blocker expander (D-M07-02 r2 §12 & §13).
 *
 * <p>Reuses Module 3's {@link AvailabilitySnapshotReader#parseRule} and {@link ConfigurationIntervalBaseline#read}
 * with ZERO per-candidate SQL inside the RR snapshot transaction.
 */
public final class RecoveryDomainBuilder {
    public static final int MAX_EXPANSION_LAYERS = 2;
    public static final int MAX_NEW_APPTS_PER_LAYER = 16;
    public static final int MAX_TOTAL_SCOPE_TASKS = 128;
    public static final int MAX_INTERVAL_ROWS = 50_000;
    public static final int BLOCKER_PROBE_LIMIT = 64;

    private static final ObjectMapper MAPPER = new ObjectMapper()
        .registerModule(new JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private static final AvailabilitySnapshotReader RULE_PARSER = new AvailabilitySnapshotReader(MAPPER);

    private final DataSource dataSource;

    public RecoveryDomainBuilder(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource);
    }

    public record UnitSlotBinding(String resourceKind, UUID parentId, UUID unitId, SpanUs span) {}

    public record OptionMeta(
        String choiceId,
        UUID combinationId,
        List<UnitSlotBinding> unitBindings,
        Map<String, Long> quantityDemands,
        boolean originalSentinel
    ) {}

    public record RawTaskFact(
        UUID taskId,
        UUID appointmentId,
        UUID patientId,
        UUID departmentId,
        UUID holdId,
        UUID itemId,
        UUID examItemId,
        UUID orderId,
        long orderRevision,
        String status,
        long version,
        boolean inOriginalR,
        boolean directlyDamaged,
        boolean frozen,
        String freezeReason,
        Instant originalStart,
        Instant originalEnd,
        Instant originalPatientStart,
        Instant originalPatientEnd,
        Instant actualEndedAt,
        List<UnitSlotBinding> originalUnits,
        Map<String, Long> originalUnconsumedQuantities,
        FrozenRule frozenRule,
        boolean hasActiveDelayConflict
    ) {}

    public record RawAppointmentFact(
        UUID appointmentId,
        UUID patientId,
        UUID departmentId,
        UUID holdId,
        UUID orderId,
        long orderRevision,
        long version,
        boolean damaged,
        boolean hasActiveChangeOffer,
        boolean forceUnresolved,
        String unresolvedReason,
        int targetTaskCountInR,
        DecodedConstraints decodedConstraints,
        List<RawTaskFact> tasks,
        List<RecoveryDagEdge> dagEdges
    ) {}

    public record RawFacts(
        UUID tenantId,
        UUID groupId,
        long generation,
        Instant t0Utc,
        Instant freezeBoundary,
        Instant readStart,
        Instant readEnd,
        ZoneId institutionZone,
        int scopeLayers,
        boolean malformedRuleDetected,
        String malformedRuleReason,
        boolean truncated,
        String truncationReason,
        Set<UUID> scopeDepartmentIds,
        Map<UUID, RawAppointmentFact> appointments,
        Map<UUID, EquipmentFact> equipmentFacts,
        Map<UUID, StaffFact> staffFacts,
        Map<UUID, RoomFact> roomFacts,
        Map<ResourceKey, List<CapacityUnit>> capacityUnits,
        Map<ResourceKey, List<TimeInterval>> configWindows,
        Map<UUID, List<TimeInterval>> externalUnitBusy,
        Map<UUID, List<TimeInterval>> externalPatientBusy,
        Map<UUID, Long> stockAvailableB,
        Map<UUID, Long> quotaAvailableB,
        Map<QuotaKey, QuotaBucketFact> quotaBucketsByKey,
        Map<UUID, QuotaBucketFact> quotaBucketsById,
        Map<String, Long> returnedMovableO,
        Map<String, Long> totalBucketCaps,
        String versionSnapshotJson,
        String factsDigest,
        int sqlQueryCount,
        long rrDurationMs
    ) {}

    public record CompiledDomain(
        RawFacts rawFacts,
        RecoveryProblem problem,
        Map<String, OptionMeta> optionMetaByTaskAndChoice,
        String domainDigest,
        Instant expiresAt,
        boolean truncated,
        String truncationReason,
        boolean softObjectiveComplete,
        String missingQuotaReason
    ) {}

    public record BlockerDiscoveryResult(
        List<UUID> rankedNewAppointments,
        boolean truncated,
        String truncationReason
    ) {}

    /**
     * Reads ALL authoritative facts for the requested scope in ONE short REPEATABLE READ READ ONLY snapshot,
     * then closes the connection before returning.
     */
    public RawFacts readAuthoritativeFacts(
        UUID tenantId, UUID groupId, long expectedGen,
        Set<UUID> extraExpandedAppts, int dayWidenDays, Instant fixedT0
    ) {
        long wallStart = System.nanoTime();
        int[] qCount = {0};
        try (Connection conn = dataSource.getConnection()) {
            boolean origAuto = conn.getAutoCommit();
            int origIso = conn.getTransactionIsolation();
            boolean origRo = conn.isReadOnly();
            try {
                conn.setAutoCommit(false);
                conn.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                conn.setReadOnly(true);
                var rr = new JdbcTemplate(new SingleConnectionDataSource(conn, true));

                qCount[0]++;
                var gRows = rr.queryForList(
                    "SELECT status, generation FROM incident_group WHERE tenant_id = ? AND id = ?",
                    tenantId, groupId);
                if (gRows.isEmpty()) return null;
                long liveGen = ((Number) gRows.getFirst().get("generation")).longValue();
                if (liveGen != expectedGen || "SUPERSEDED".equals(gRows.getFirst().get("status"))) return null;

                qCount[0]++;
                Instant dbNow = CanonicalHoldPlan.truncateToMicros(
                    rr.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
                Instant t0 = fixedT0 != null ? fixedT0 : dbNow;
                Instant freezeBoundary = t0.plusSeconds(RecoveryPlanService.FREEZE_WINDOW_SECONDS);

                // 1. Read incidents in group & their versions
                qCount[0]++;
                var incRows = rr.queryForList("""
                    SELECT id, fact_version, kind, status, resource_kind, resource_id, source_task_id
                    FROM incident WHERE tenant_id = ? AND group_id = ? ORDER BY id::text
                    """, tenantId, groupId);
                var incidentVersions = new TreeMap<String, Long>();
                var resourceVersions = new TreeMap<String, Long>();
                var eqIdsNeeded = new LinkedHashSet<UUID>();
                var stIdsNeeded = new LinkedHashSet<UUID>();
                var rmIdsNeeded = new LinkedHashSet<UUID>();
                for (var ir : incRows) {
                    incidentVersions.put(ir.get("id").toString(), ((Number) ir.get("fact_version")).longValue());
                    String rk = (String) ir.get("resource_kind");
                    UUID rid = (UUID) ir.get("resource_id");
                    if ("EQUIPMENT".equals(rk) && rid != null) eqIdsNeeded.add(rid);
                    else if ("STAFF".equals(rk) && rid != null) stIdsNeeded.add(rid);
                }

                // 2. Read DIRECT & DEPENDENCY impacts for this group generation
                qCount[0]++;
                var impactRows = rr.queryForList("""
                    SELECT task_id, appointment_id, impact_class, department_id
                    FROM incident_impact
                    WHERE tenant_id = ? AND group_id = ? AND generation = ?
                    ORDER BY task_id::text ASC
                    """, tenantId, groupId, expectedGen);
                var directTaskIds = new HashSet<UUID>();
                var depTaskIds = new HashSet<UUID>();
                var damagedApptIds = new LinkedHashSet<UUID>();
                var scopeApptIds = new LinkedHashSet<UUID>();
                var scopeDepts = new LinkedHashSet<UUID>();
                for (var r : impactRows) {
                    String cls = (String) r.get("impact_class");
                    UUID tid = (UUID) r.get("task_id");
                    UUID aid = (UUID) r.get("appointment_id");
                    UUID did = (UUID) r.get("department_id");
                    if ("DIRECT".equals(cls)) {
                        directTaskIds.add(tid);
                        damagedApptIds.add(aid);
                        scopeApptIds.add(aid);
                        if (did != null) scopeDepts.add(did);
                    } else if ("DEPENDENCY".equals(cls)) {
                        depTaskIds.add(tid);
                        damagedApptIds.add(aid);
                        scopeApptIds.add(aid);
                        if (did != null) scopeDepts.add(did);
                    }
                }
                if (extraExpandedAppts != null) scopeApptIds.addAll(extraExpandedAppts);

                if (scopeApptIds.isEmpty()) {
                    String verJson = buildVersionSnapshotJson(
                        incidentVersions, resourceVersions, Map.of(), Map.of(), Map.of(), Map.of(),
                        Map.of(), Map.of(), Map.of(), Map.of(), null, null, null, null);
                    String fDigest = CanonicalHoldPlan.sha256Hex("FACTS_V2:" + tenantId + ":" + groupId + ":" + expectedGen + ":" + verJson);
                    conn.commit();
                    return new RawFacts(tenantId, groupId, expectedGen, t0, freezeBoundary, t0, t0.plusSeconds(3600),
                        ZoneOffset.UTC, 0, false, null, false, null, Set.copyOf(scopeDepts), Map.of(),
                        Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                        Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                        verJson, fDigest, qCount[0], (System.nanoTime() - wallStart) / 1_000_000L);
                }

                // 3. Batch-load appointments, tasks, hold_items, active CHANGE offers, delay impacts, and constraints!
                UUID[] apptArr = scopeApptIds.toArray(UUID[]::new);
                qCount[0]++;
                var apptRows = query(rr, """
                    SELECT a.id, a.patient_id, a.hold_id, a.order_id, a.order_revision, a.version, a.status,
                           h.plan_id
                    FROM appointment a
                    JOIN booking_hold h ON (h.tenant_id, h.id) = (a.tenant_id, a.hold_id)
                    WHERE a.tenant_id = ? AND a.id = ANY(?)
                    ORDER BY a.id::text ASC
                    """, (rs, n) -> new Object[]{
                        rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                        rs.getObject(4, UUID.class), rs.getLong(5), rs.getLong(6), rs.getString(7),
                        rs.getObject(8, UUID.class)
                    }, tenantId, apptArr);

                var appointmentVersions = new TreeMap<String, Long>();
                var planIds = new LinkedHashSet<UUID>();
                var holdIds = new LinkedHashSet<UUID>();
                var patientIds = new LinkedHashSet<UUID>();
                var apptMetaById = new LinkedHashMap<UUID, Object[]>();
                for (var ar : apptRows) {
                    UUID aid = (UUID) ar[0];
                    apptMetaById.put(aid, ar);
                    appointmentVersions.put(aid.toString(), (Long) ar[5]);
                    patientIds.add((UUID) ar[1]);
                    holdIds.add((UUID) ar[2]);
                    if (ar[7] != null) planIds.add((UUID) ar[7]);
                }

                // Active CHANGE waitlist offers on scope appointments
                qCount[0]++;
                var activeChangeAppts = new HashSet<UUID>(query(rr, """
                    SELECT DISTINCT e.source_appointment_id
                    FROM waitlist_offer o
                    JOIN waitlist_entry e ON (e.tenant_id, e.id) = (o.tenant_id, o.entry_id)
                    WHERE o.tenant_id = ? AND e.source_appointment_id = ANY(?) AND o.state = 'PENDING'
                    """, (rs, n) -> rs.getObject(1, UUID.class), tenantId, apptArr));

                // Initial schedule_plan constraints + applied appointment_change constraints
                var planConstraintsByPlanId = new HashMap<UUID, String>();
                if (!planIds.isEmpty()) {
                    qCount[0]++;
                    query(rr, "SELECT id, constraints::text FROM schedule_plan WHERE tenant_id = ? AND id = ANY(?)",
                        (rs, n) -> planConstraintsByPlanId.put(rs.getObject(1, UUID.class), rs.getString(2)),
                        tenantId, planIds.toArray(UUID[]::new));
                }
                var latestAppliedChangeConstraints = new HashMap<UUID, String>();
                qCount[0]++;
                query(rr, """
                    SELECT appointment_id, constraints::text
                    FROM appointment_change
                    WHERE tenant_id = ? AND appointment_id = ANY(?) AND state = 'APPLIED' AND action = 'RESCHEDULE'
                    ORDER BY result_version ASC, id::text ASC
                    """, (rs, n) -> latestAppliedChangeConstraints.put(rs.getObject(1, UUID.class), rs.getString(2)),
                    tenantId, apptArr);

                // Batch-load all exam_task + hold_item rows for scope appointments
                qCount[0]++;
                var taskRows = query(rr, """
                    SELECT t.id, t.appointment_id, t.patient_id, t.department_id, t.hold_id, t.item_id,
                           t.status, t.version, t.ended_at,
                           h.order_id, h.order_revision, h.service_start, h.service_end,
                           lower(h.patient_span), upper(h.patient_span)
                    FROM exam_task t
                    JOIN hold_item h ON (h.tenant_id, h.hold_id, h.item_id) = (t.tenant_id, t.hold_id, t.item_id)
                    WHERE t.tenant_id = ? AND t.appointment_id = ANY(?)
                    ORDER BY t.appointment_id::text ASC, h.service_start ASC, t.id::text ASC
                    """, (rs, n) -> new Object[]{
                        rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                        rs.getObject(4, UUID.class), rs.getObject(5, UUID.class), rs.getObject(6, UUID.class),
                        rs.getString(7), rs.getLong(8),
                        rs.getObject(9, OffsetDateTime.class) == null ? null : rs.getObject(9, OffsetDateTime.class).toInstant(),
                        rs.getObject(10, UUID.class), rs.getLong(11),
                        rs.getObject(12, OffsetDateTime.class).toInstant(), rs.getObject(13, OffsetDateTime.class).toInstant(),
                        rs.getObject(14, OffsetDateTime.class).toInstant(), rs.getObject(15, OffsetDateTime.class).toInstant()
                    }, tenantId, apptArr);

                var taskVersions = new TreeMap<String, Long>();
                var allTaskIds = new ArrayList<UUID>(taskRows.size());
                var orderIds = new LinkedHashSet<UUID>();
                Instant minTaskStart = null, maxTaskEnd = null;
                for (var tr : taskRows) {
                    UUID tid = (UUID) tr[0];
                    UUID did = (UUID) tr[3];
                    taskVersions.put(tid.toString(), (Long) tr[7]);
                    allTaskIds.add(tid);
                    if (did != null) scopeDepts.add(did);
                    orderIds.add((UUID) tr[9]);
                    Instant ss = (Instant) tr[11], se = (Instant) tr[12];
                    if (minTaskStart == null || ss.isBefore(minTaskStart)) minTaskStart = ss;
                    if (maxTaskEnd == null || se.isAfter(maxTaskEnd)) maxTaskEnd = se;
                }

                // Active V48 delay impacts on scope tasks
                var delayImpactedTasks = new HashSet<UUID>();
                if (!allTaskIds.isEmpty()) {
                    qCount[0]++;
                    delayImpactedTasks.addAll(query(rr, """
                        SELECT DISTINCT target_task_id FROM exam_task_delay_impact
                        WHERE tenant_id = ? AND target_task_id = ANY(?) AND active
                        """, (rs, n) -> rs.getObject(1, UUID.class), tenantId, allTaskIds.toArray(UUID[]::new)));
                }

                // Batch-load active resource_allocation for scope holds
                var origAllocsByHoldItem = new HashMap<String, List<UnitSlotBinding>>();
                if (!holdIds.isEmpty()) {
                    qCount[0]++;
                    query(rr, """
                        SELECT hold_id, item_id, resource_kind, parent_id, unit_id, lower(span), upper(span)
                        FROM resource_allocation
                        WHERE tenant_id = ? AND hold_id = ANY(?) AND active
                        ORDER BY hold_id::text, item_id::text, unit_id::text
                        """, (rs, n) -> {
                            String key = rs.getObject(1, UUID.class) + "|" + rs.getObject(2, UUID.class);
                            String rk = rs.getString(3);
                            UUID pid = rs.getObject(4, UUID.class);
                            UUID uid = rs.getObject(5, UUID.class);
                            long lo = instantToMicros(rs.getObject(6, OffsetDateTime.class).toInstant());
                            long hi = instantToMicros(rs.getObject(7, OffsetDateTime.class).toInstant());
                            origAllocsByHoldItem.computeIfAbsent(key, k -> new ArrayList<>())
                                .add(new UnitSlotBinding(rk, pid, uid, new SpanUs(lo, hi)));
                            if ("EQUIPMENT".equals(rk)) eqIdsNeeded.add(pid);
                            else if ("STAFF".equals(rk)) stIdsNeeded.add(pid);
                            else if ("ROOM".equals(rk)) rmIdsNeeded.add(pid);
                            return null;
                        }, tenantId, holdIds.toArray(UUID[]::new));
                }

                // Batch-load frozen exam_rule_snapshot bindings for all orders in scope
                var ruleByOrderRevItem = new HashMap<String, FrozenRule>();
                var examItemIds = new LinkedHashSet<UUID>();
                var consumableIds = new LinkedHashSet<UUID>();
                boolean malformedRule = false;
                String malformedReason = null;
                ZoneId instZone = ZoneOffset.UTC;
                if (!orderIds.isEmpty()) {
                    qCount[0]++;
                    var bindings = query(rr, """
                        SELECT b.order_id, b.revision, b.item_id, b.exam_item_id, b.rule_ref,
                               s.digest, s.source_version, s.format_version, s.effective_at, s.payload::text
                        FROM exam_order_rule_binding b
                        JOIN exam_rule_snapshot s ON (s.tenant_id, s.id) = (b.tenant_id, b.rule_ref)
                        WHERE b.tenant_id = ? AND b.order_id = ANY(?)
                        """, (rs, n) -> new Object[]{
                            rs.getObject(1, UUID.class), rs.getLong(2),
                            new RuleBinding(
                                rs.getObject(3, UUID.class), rs.getObject(4, UUID.class), rs.getObject(5, UUID.class),
                                rs.getString(6), rs.getLong(7), rs.getInt(8),
                                rs.getObject(9, OffsetDateTime.class).toInstant(), rs.getString(10))
                        }, tenantId, orderIds.toArray(UUID[]::new));
                    for (var bArr : bindings) {
                        UUID oid = (UUID) bArr[0];
                        long rev = (Long) bArr[1];
                        RuleBinding rb = (RuleBinding) bArr[2];
                        FrozenRule parsed = RULE_PARSER.parseRule(rb, MAPPER);
                        ruleByOrderRevItem.put(oid + "|" + rev + "|" + rb.itemId(), parsed);
                        examItemIds.add(rb.examItemId());
                        if (!parsed.problems().isEmpty() || parsed.durationSeconds() == null) {
                            malformedRule = true;
                            malformedReason = "MALFORMED_RULE_SNAPSHOT:" + rb.itemId() + ":"
                                + (parsed.problems().isEmpty() ? "missing_duration" : parsed.problems().getFirst().detail());
                        }
                        if (parsed.policy() != null && parsed.policy().zoneId() != null) {
                            try { instZone = ZoneId.of(parsed.policy().zoneId()); } catch (Exception ignored) {}
                        }
                        for (var c : parsed.combinations()) {
                            eqIdsNeeded.addAll(c.equipmentIds());
                            stIdsNeeded.addAll(c.staffResourceIds());
                            rmIdsNeeded.addAll(c.roomIds());
                        }
                        for (var sub : parsed.substitutions()) {
                            if (sub.resourceKind() == CalendarResourceKind.EQUIPMENT) {
                                eqIdsNeeded.add(sub.sourceId());
                                eqIdsNeeded.add(sub.targetId());
                            } else if (sub.resourceKind() == CalendarResourceKind.STAFF) {
                                stIdsNeeded.add(sub.sourceId());
                                stIdsNeeded.add(sub.targetId());
                            }
                        }
                        for (var cn : parsed.consumableNeeds()) consumableIds.add(cn.consumableId());
                    }
                }

                // Batch-load DAG dependencies for all orders in scope
                var depsByOrderRev = new HashMap<String, List<Object[]>>();
                if (!orderIds.isEmpty()) {
                    qCount[0]++;
                    query(rr, """
                        SELECT order_id, revision, prerequisite_item_id, item_id, min_gap_seconds
                        FROM exam_order_dependency
                        WHERE tenant_id = ? AND order_id = ANY(?)
                        """, (rs, n) -> {
                            depsByOrderRev.computeIfAbsent(rs.getObject(1, UUID.class) + "|" + rs.getLong(2), k -> new ArrayList<>())
                                .add(new Object[]{rs.getObject(3, UUID.class), rs.getObject(4, UUID.class), rs.getLong(5)});
                            return null;
                        }, tenantId, orderIds.toArray(UUID[]::new));
                }

                // Compute institution business-day search window [readStart, readEnd)
                LocalDate minBizDay = (minTaskStart != null ? minTaskStart : t0).atZone(instZone).toLocalDate().minusDays(dayWidenDays);
                LocalDate maxBizDay = (maxTaskEnd != null ? maxTaskEnd : t0).atZone(instZone).toLocalDate().plusDays(dayWidenDays);
                Instant readStart = minBizDay.atStartOfDay(instZone).toInstant();
                Instant readEnd = maxBizDay.plusDays(1).atStartOfDay(instZone).toInstant();
                if (readStart.isAfter(t0)) readStart = t0.atZone(instZone).toLocalDate().atStartOfDay(instZone).toInstant();

                // 4. Batch-load Equipment, Staff, Room facts, qualifications, compatibility, capacity units, and calendars!
                var equipmentFacts = new LinkedHashMap<UUID, EquipmentFact>();
                if (!eqIdsNeeded.isEmpty()) {
                    UUID[] eqArr = eqIdsNeeded.toArray(UUID[]::new);
                    var eqCaps = new HashMap<UUID, Set<String>>();
                    qCount[0]++;
                    query(rr, "SELECT equipment_id, code FROM equipment_capability WHERE tenant_id = ? AND equipment_id = ANY(?)",
                        (rs, n) -> eqCaps.computeIfAbsent(rs.getObject(1, UUID.class), k -> new LinkedHashSet<>()).add(rs.getString(2)),
                        tenantId, eqArr);
                    qCount[0]++;
                    query(rr, "SELECT id, operating_status, version FROM equipment WHERE tenant_id = ? AND id = ANY(?) ORDER BY id::text",
                        (rs, n) -> {
                            UUID id = rs.getObject(1, UUID.class);
                            long ver = rs.getLong(3);
                            resourceVersions.put("EQUIPMENT:" + id, ver);
                            equipmentFacts.put(id, new EquipmentFact(id, ver, rs.getString(2), eqCaps.getOrDefault(id, Set.of())));
                            return null;
                        }, tenantId, eqArr);
                }

                var staffFacts = new LinkedHashMap<UUID, StaffFact>();
                if (!stIdsNeeded.isEmpty()) {
                    UUID[] stArr = stIdsNeeded.toArray(UUID[]::new);
                    var stExQ = new HashMap<UUID, Set<UUID>>();
                    var stEqQ = new HashMap<UUID, Set<UUID>>();
                    if (!examItemIds.isEmpty()) {
                        qCount[0]++;
                        query(rr, "SELECT resource_id, exam_item_id FROM staff_exam_qualification WHERE tenant_id = ? AND resource_id = ANY(?) AND exam_item_id = ANY(?)",
                            (rs, n) -> stExQ.computeIfAbsent(rs.getObject(1, UUID.class), k -> new LinkedHashSet<>()).add(rs.getObject(2, UUID.class)),
                            tenantId, stArr, examItemIds.toArray(UUID[]::new));
                    }
                    if (!eqIdsNeeded.isEmpty()) {
                        qCount[0]++;
                        query(rr, "SELECT resource_id, equipment_id FROM staff_equipment_qualification WHERE tenant_id = ? AND resource_id = ANY(?) AND equipment_id = ANY(?)",
                            (rs, n) -> stEqQ.computeIfAbsent(rs.getObject(1, UUID.class), k -> new LinkedHashSet<>()).add(rs.getObject(2, UUID.class)),
                            tenantId, stArr, eqIdsNeeded.toArray(UUID[]::new));
                    }
                    qCount[0]++;
                    query(rr, """
                        SELECT r.id, r.staff_id, r.kind, r.version, r.operating_status, m.version, m.active
                        FROM staff_resource r
                        JOIN staff_member m ON (m.tenant_id, m.id) = (r.tenant_id, r.staff_id)
                        WHERE r.tenant_id = ? AND r.id = ANY(?) ORDER BY r.id::text
                        """, (rs, n) -> {
                            UUID id = rs.getObject(1, UUID.class);
                            long ver = rs.getLong(4);
                            resourceVersions.put("STAFF:" + id, ver);
                            staffFacts.put(id, new StaffFact(id, rs.getObject(2, UUID.class), rs.getString(3),
                                ver, rs.getLong(6), rs.getBoolean(7), rs.getString(5),
                                stExQ.getOrDefault(id, Set.of()), stEqQ.getOrDefault(id, Set.of())));
                            return null;
                        }, tenantId, stArr);
                }

                var roomFacts = new LinkedHashMap<UUID, RoomFact>();
                if (!rmIdsNeeded.isEmpty()) {
                    UUID[] rmArr = rmIdsNeeded.toArray(UUID[]::new);
                    var rmEx = new HashMap<UUID, Set<UUID>>();
                    var rmEq = new HashMap<UUID, Set<UUID>>();
                    if (!examItemIds.isEmpty()) {
                        qCount[0]++;
                        query(rr, "SELECT room_id, exam_item_id FROM room_exam_item WHERE tenant_id = ? AND room_id = ANY(?) AND exam_item_id = ANY(?)",
                            (rs, n) -> rmEx.computeIfAbsent(rs.getObject(1, UUID.class), k -> new LinkedHashSet<>()).add(rs.getObject(2, UUID.class)),
                            tenantId, rmArr, examItemIds.toArray(UUID[]::new));
                    }
                    if (!eqIdsNeeded.isEmpty()) {
                        qCount[0]++;
                        query(rr, "SELECT room_id, equipment_id FROM room_equipment WHERE tenant_id = ? AND room_id = ANY(?) AND equipment_id = ANY(?)",
                            (rs, n) -> rmEq.computeIfAbsent(rs.getObject(1, UUID.class), k -> new LinkedHashSet<>()).add(rs.getObject(2, UUID.class)),
                            tenantId, rmArr, eqIdsNeeded.toArray(UUID[]::new));
                    }
                    qCount[0]++;
                    query(rr, "SELECT id, operating_status, version FROM exam_room WHERE tenant_id = ? AND id = ANY(?) ORDER BY id::text",
                        (rs, n) -> {
                            UUID id = rs.getObject(1, UUID.class);
                            long ver = rs.getLong(3);
                            resourceVersions.put("ROOM:" + id, ver);
                            roomFacts.put(id, new RoomFact(id, ver, rs.getString(2), rmEx.getOrDefault(id, Set.of()), rmEq.getOrDefault(id, Set.of())));
                            return null;
                        }, tenantId, rmArr);
                }

                // ALL capacity units for all candidate resources (multi-unit!)
                var capacityUnits = new LinkedHashMap<ResourceKey, List<CapacityUnit>>();
                var allCandidateUnitIds = new LinkedHashSet<UUID>();
                if (!eqIdsNeeded.isEmpty() || !stIdsNeeded.isEmpty() || !rmIdsNeeded.isEmpty()) {
                    qCount[0]++;
                    query(rr, """
                        SELECT resource_kind, resource_id, id, unit_index
                        FROM resource_capacity_unit
                        WHERE tenant_id = ? AND (
                          (resource_kind = 'EQUIPMENT' AND resource_id = ANY(?)) OR
                          (resource_kind = 'STAFF' AND resource_id = ANY(?)) OR
                          (resource_kind = 'ROOM' AND resource_id = ANY(?)))
                        ORDER BY resource_kind, resource_id::text, id::text
                        """, (rs, n) -> {
                            var key = new ResourceKey(CalendarResourceKind.valueOf(rs.getString(1)), rs.getObject(2, UUID.class));
                            UUID uid = rs.getObject(3, UUID.class);
                            allCandidateUnitIds.add(uid);
                            capacityUnits.computeIfAbsent(key, k -> new ArrayList<>()).add(new CapacityUnit(uid, rs.getInt(4)));
                            return null;
                        }, tenantId, eqIdsNeeded.toArray(UUID[]::new), stIdsNeeded.toArray(UUID[]::new), rmIdsNeeded.toArray(UUID[]::new));
                }

                // Exact SQL baseline: OPEN - (BREAK U maintenance) via Module 3 ConfigurationIntervalBaseline!
                qCount[0]++;
                var calRes = ConfigurationIntervalBaseline.read(rr, tenantId, readStart, readEnd,
                    eqIdsNeeded, stIdsNeeded, rmIdsNeeded, MAX_INTERVAL_ROWS);
                boolean truncated = calRes.budgetExceeded();
                String truncReason = calRes.budgetExceeded() ? "CALENDAR_INTERVAL_BUDGET_EXCEEDED" : null;

                // 5. Build RawAppointmentFact & identify movable (hold_id, item_id) pairs for exact anti-join!
                var tasksByAppt = new LinkedHashMap<UUID, List<Object[]>>();
                for (var tr : taskRows) {
                    tasksByAppt.computeIfAbsent((UUID) tr[1], k -> new ArrayList<>()).add(tr);
                }

                // Batch-load active unconsumed stock_reservation & quota_reservation for scope holds!
                var origStockByHoldItem = new HashMap<String, Map<UUID, Long>>();
                var origQuotaByHoldItem = new HashMap<String, Map<UUID, Long>>();
                var referencedQuotaBucketIds = new LinkedHashSet<UUID>();
                if (!holdIds.isEmpty()) {
                    UUID[] hArr = holdIds.toArray(UUID[]::new);
                    qCount[0]++;
                    query(rr, """
                        SELECT hold_id, item_id, consumable_id, quantity
                        FROM stock_reservation
                        WHERE tenant_id = ? AND hold_id = ANY(?) AND released_at IS NULL AND consumed_at IS NULL
                        """, (rs, n) -> {
                            String k = rs.getObject(1, UUID.class) + "|" + rs.getObject(2, UUID.class);
                            UUID cid = rs.getObject(3, UUID.class);
                            consumableIds.add(cid);
                            origStockByHoldItem.computeIfAbsent(k, x -> new LinkedHashMap<>()).merge(cid, rs.getLong(4), Long::sum);
                            return null;
                        }, tenantId, hArr);
                    qCount[0]++;
                    query(rr, """
                        SELECT hold_id, item_id, bucket_id, quantity
                        FROM quota_reservation
                        WHERE tenant_id = ? AND hold_id = ANY(?) AND released_at IS NULL AND consumed_at IS NULL
                        """, (rs, n) -> {
                            String k = rs.getObject(1, UUID.class) + "|" + rs.getObject(2, UUID.class);
                            UUID bid = rs.getObject(3, UUID.class);
                            referencedQuotaBucketIds.add(bid);
                            origQuotaByHoldItem.computeIfAbsent(k, x -> new LinkedHashMap<>()).merge(bid, rs.getLong(4), Long::sum);
                            return null;
                        }, tenantId, hArr);
                }

                var rawAppts = new LinkedHashMap<UUID, RawAppointmentFact>();
                var movableHoldItems = new HashSet<String>();
                var returnedMovableO = new LinkedHashMap<String, Long>();

                for (var entry : apptMetaById.entrySet()) {
                    UUID aid = entry.getKey();
                    Object[] ar = entry.getValue();
                    UUID patId = (UUID) ar[1];
                    UUID holdId = (UUID) ar[2];
                    UUID orderId = (UUID) ar[3];
                    long orderRev = (Long) ar[4];
                    long aVer = (Long) ar[5];
                    UUID planId = (UUID) ar[7];
                    boolean damaged = damagedApptIds.contains(aid);
                    boolean activeChange = activeChangeAppts.contains(aid);

                    String constraintJson = latestAppliedChangeConstraints.containsKey(aid)
                        ? latestAppliedChangeConstraints.get(aid)
                        : (planId != null ? planConstraintsByPlanId.get(planId) : null);
                    DecodedConstraints decoded = PatientConstraintCodec.decode(constraintJson);

                    var aTaskRows = tasksByAppt.getOrDefault(aid, List.of());
                    var rawTasks = new ArrayList<RawTaskFact>(aTaskRows.size());
                    var itemToTask = new HashMap<UUID, UUID>();
                    int targetInR = 0;
                    boolean forceUnres = activeChange || !decoded.recoverableHardConstraints();
                    String unresReason = activeChange ? "ACTIVE_CHANGE_OFFER"
                        : (!decoded.recoverableHardConstraints() ? decoded.unrecoverableReason() : "");
                    UUID apptDept = null;

                    for (var tr : aTaskRows) {
                        UUID tid = (UUID) tr[0];
                        UUID deptId = (UUID) tr[3];
                        if (apptDept == null) apptDept = deptId;
                        UUID tHoldId = (UUID) tr[4];
                        UUID itemId = (UUID) tr[5];
                        String tStatus = (String) tr[6];
                        long tVer = (Long) tr[7];
                        Instant endedAt = (Instant) tr[8];
                        Instant sStart = (Instant) tr[11], sEnd = (Instant) tr[12];
                        Instant pStart = (Instant) tr[13], pEnd = (Instant) tr[14];
                        itemToTask.put(itemId, tid);

                        boolean inR = directTaskIds.contains(tid) || depTaskIds.contains(tid);
                        if (inR) targetInR++;
                        boolean direct = directTaskIds.contains(tid);
                        boolean frozen = !"SCHEDULED".equals(tStatus)
                            || !sStart.isAfter(freezeBoundary)
                            || activeChange
                            || !decoded.recoverableHardConstraints();
                        String fReason = !"SCHEDULED".equals(tStatus) ? "STATUS_" + tStatus
                            : (!sStart.isAfter(freezeBoundary) ? "FREEZE_WINDOW_15MIN"
                            : (activeChange ? "ACTIVE_CHANGE_OFFER"
                            : (!decoded.recoverableHardConstraints() ? decoded.unrecoverableReason() : null)));
                        if (frozen && direct) {
                            forceUnres = true;
                            if (unresReason.isEmpty()) unresReason = fReason;
                        }

                        String hiKey = tHoldId + "|" + itemId;
                        var origUnits = origAllocsByHoldItem.getOrDefault(hiKey, List.of());
                        var origQty = new LinkedHashMap<String, Long>();
                        for (var se : origStockByHoldItem.getOrDefault(hiKey, Map.of()).entrySet()) {
                            origQty.put("STOCK:" + se.getKey(), se.getValue());
                        }
                        for (var qe : origQuotaByHoldItem.getOrDefault(hiKey, Map.of()).entrySet()) {
                            origQty.put("QUOTA:" + qe.getKey(), qe.getValue());
                        }

                        if (!frozen) {
                            movableHoldItems.add(hiKey);
                            for (var q : origQty.entrySet()) {
                                returnedMovableO.merge(q.getKey(), q.getValue(), Long::sum);
                            }
                        }

                        FrozenRule fRule = ruleByOrderRevItem.get(orderId + "|" + orderRev + "|" + itemId);
                        UUID exItemId = fRule != null ? fRule.examItemId() : null;
                        rawTasks.add(new RawTaskFact(tid, aid, patId, deptId, tHoldId, itemId, exItemId,
                            orderId, orderRev, tStatus, tVer, inR, direct, frozen, fReason,
                            sStart, sEnd, pStart, pEnd, endedAt, List.copyOf(origUnits), Map.copyOf(origQty),
                            fRule, delayImpactedTasks.contains(tid)));
                    }

                    var edges = new ArrayList<RecoveryDagEdge>();
                    for (var d : depsByOrderRev.getOrDefault(orderId + "|" + orderRev, List.of())) {
                        UUID u = itemToTask.get((UUID) d[0]);
                        UUID v = itemToTask.get((UUID) d[1]);
                        if (u != null && v != null) {
                            edges.add(new RecoveryDagEdge(u.toString(), v.toString(), ((Long) d[2]) * 1_000_000L));
                        }
                    }

                    rawAppts.put(aid, new RawAppointmentFact(aid, patId, apptDept, holdId, orderId, orderRev, aVer,
                        damaged, activeChange, forceUnres, unresReason, targetInR, decoded, List.copyOf(rawTasks), List.copyOf(edges)));
                }

                // 6. Batch-load Stock & Quota Balances + Definitions!
                var stockAvailableB = new LinkedHashMap<UUID, Long>();
                var stockBalanceVersions = new TreeMap<String, Long>();
                var consumableVersions = new TreeMap<String, Long>();
                if (!consumableIds.isEmpty()) {
                    qCount[0]++;
                    query(rr, """
                        SELECT c.id, c.initial_quantity, c.version, sb.reserved, sb.consumed, sb.version
                        FROM consumable_resource c
                        JOIN stock_balance sb ON (sb.tenant_id, sb.consumable_id) = (c.tenant_id, c.id)
                        WHERE c.tenant_id = ? AND c.id = ANY(?)
                        ORDER BY c.id::text
                        """, (rs, n) -> {
                            UUID cid = rs.getObject(1, UUID.class);
                            long avail = Math.max(0L, rs.getLong(2) - rs.getLong(4) - rs.getLong(5));
                            stockAvailableB.put(cid, avail);
                            consumableVersions.put(cid.toString(), rs.getLong(3));
                            stockBalanceVersions.put(cid.toString(), rs.getLong(6));
                            return null;
                        }, tenantId, consumableIds.toArray(UUID[]::new));
                }

                var quotaBucketsByKey = new LinkedHashMap<QuotaKey, QuotaBucketFact>();
                var quotaBucketsById = new LinkedHashMap<UUID, QuotaBucketFact>();
                var quotaAvailableB = new LinkedHashMap<UUID, Long>();
                var quotaBalanceVersions = new TreeMap<String, Long>();
                var quotaDefVersions = new TreeMap<String, Long>();
                if (!eqIdsNeeded.isEmpty() || !stIdsNeeded.isEmpty() || !rmIdsNeeded.isEmpty()
                    || !consumableIds.isEmpty() || !referencedQuotaBucketIds.isEmpty()) {
                    qCount[0]++;
                    query(rr, """
                        SELECT q.id, q.resource_kind, q.resource_id, q.business_date, q.zone_id,
                               q.general_capacity, q.reserved_capacity, q.version,
                               qb.general_held, qb.general_used, qb.version
                        FROM resource_quota_bucket q
                        JOIN quota_balance qb ON (qb.tenant_id, qb.bucket_id) = (q.tenant_id, q.id)
                        WHERE q.tenant_id = ? AND (
                            q.id = ANY(?) OR (
                              q.business_date BETWEEN ? AND ? AND (
                                (q.resource_kind = 'EQUIPMENT' AND q.resource_id = ANY(?)) OR
                                (q.resource_kind = 'STAFF' AND q.resource_id = ANY(?)) OR
                                (q.resource_kind = 'ROOM' AND q.resource_id = ANY(?)) OR
                                (q.resource_kind = 'CONSUMABLE' AND q.resource_id = ANY(?))
                              )
                            )
                        )
                        ORDER BY q.id::text
                        """, (rs, n) -> {
                            UUID bid = rs.getObject(1, UUID.class);
                            var kind = QuotaResourceKind.valueOf(rs.getString(2));
                            UUID rid = rs.getObject(3, UUID.class);
                            LocalDate bDate = rs.getObject(4, LocalDate.class);
                            var fact = new QuotaBucketFact(bid, kind, rid, bDate, rs.getString(5),
                                rs.getInt(6), rs.getInt(7), rs.getLong(8));
                            quotaBucketsByKey.put(new QuotaKey(kind, rid, bDate), fact);
                            quotaBucketsById.put(bid, fact);
                            long avail = Math.max(0L, (long) rs.getInt(6) - rs.getLong(9) - rs.getLong(10));
                            quotaAvailableB.put(bid, avail);
                            quotaDefVersions.put(bid.toString(), rs.getLong(8));
                            quotaBalanceVersions.put(bid.toString(), rs.getLong(11));
                            return null;
                        }, tenantId, referencedQuotaBucketIds.toArray(UUID[]::new),
                        minBizDay.minusDays(1), maxBizDay.plusDays(1),
                        eqIdsNeeded.toArray(UUID[]::new), stIdsNeeded.toArray(UUID[]::new),
                        rmIdsNeeded.toArray(UUID[]::new), consumableIds.toArray(UUID[]::new));
                }

                // Compute total net bucket caps: B_q + O_q (for ALL tracked stock & quota buckets!)
                var totalBucketCaps = new LinkedHashMap<String, Long>();
                for (var e : stockAvailableB.entrySet()) {
                    String k = "STOCK:" + e.getKey();
                    totalBucketCaps.put(k, e.getValue() + returnedMovableO.getOrDefault(k, 0L));
                }
                for (var e : quotaAvailableB.entrySet()) {
                    String k = "QUOTA:" + e.getKey();
                    totalBucketCaps.put(k, e.getValue() + returnedMovableO.getOrDefault(k, 0L));
                }

                // 7. Batch-load ALL external busy spans from booking_span_guard (ORDINARY + WAITLIST_DELTA),
                //    actual_usage, and exam_task patient actual usage!
                Instant haloStart = readStart.minusSeconds(86400);
                Instant haloEnd = readEnd.plusSeconds(86400);
                var externalUnitBusy = new LinkedHashMap<UUID, List<TimeInterval>>();
                var externalPatientBusy = new LinkedHashMap<UUID, List<TimeInterval>>();

                if (!allCandidateUnitIds.isEmpty()) {
                    UUID[] uArr = allCandidateUnitIds.toArray(UUID[]::new);
                    qCount[0]++;
                    query(rr, """
                        SELECT subject_id, source_kind, hold_id, item_id, lower(span), upper(span)
                        FROM booking_span_guard
                        WHERE tenant_id = ? AND subject_kind = 'UNIT' AND subject_id = ANY(?)
                          AND lower(span) < ? AND upper(span) > ?
                        ORDER BY subject_id::text, lower(span), upper(span)
                        """, (rs, n) -> {
                            String src = rs.getString(2);
                            UUID hid = rs.getObject(3, UUID.class);
                            UUID iid = rs.getObject(4, UUID.class);
                            // Exact PK anti-join: ONLY exclude movable ordinary rows in scope!
                            // NEVER exclude unconfirmed Holds, WAITLIST_DELTA, or fixed tasks!
                            if (("RESOURCE_ALLOCATION".equals(src) || "HOLD_ITEM".equals(src))
                                && hid != null && iid != null && movableHoldItems.contains(hid + "|" + iid)) {
                                return null;
                            }
                            externalUnitBusy.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>())
                                .add(new TimeInterval(rs.getObject(5, OffsetDateTime.class).toInstant(),
                                    rs.getObject(6, OffsetDateTime.class).toInstant()));
                            return null;
                        }, tenantId, uArr, haloEnd, haloStart);

                    qCount[0]++;
                    query(rr, """
                        SELECT unit_id, started_at, protected_until
                        FROM actual_usage
                        WHERE tenant_id = ? AND unit_id = ANY(?)
                          AND started_at < ? AND (protected_until IS NULL OR protected_until > ?)
                        """, (rs, n) -> {
                            Instant s = rs.getObject(2, OffsetDateTime.class).toInstant();
                            OffsetDateTime pu = rs.getObject(3, OffsetDateTime.class);
                            Instant e = pu == null ? haloEnd.plusSeconds(86400) : pu.toInstant();
                            if (e.isAfter(s)) {
                                externalUnitBusy.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>())
                                    .add(new TimeInterval(s, e));
                            }
                            return null;
                        }, tenantId, uArr, haloEnd, haloStart);
                }

                if (!patientIds.isEmpty()) {
                    UUID[] pArr = patientIds.toArray(UUID[]::new);
                    qCount[0]++;
                    query(rr, """
                        SELECT subject_id, source_kind, hold_id, item_id, lower(span), upper(span)
                        FROM booking_span_guard
                        WHERE tenant_id = ? AND subject_kind = 'PATIENT' AND subject_id = ANY(?)
                          AND lower(span) < ? AND upper(span) > ?
                        ORDER BY subject_id::text, lower(span), upper(span)
                        """, (rs, n) -> {
                            String src = rs.getString(2);
                            UUID hid = rs.getObject(3, UUID.class);
                            UUID iid = rs.getObject(4, UUID.class);
                            if (("RESOURCE_ALLOCATION".equals(src) || "HOLD_ITEM".equals(src))
                                && hid != null && iid != null && movableHoldItems.contains(hid + "|" + iid)) {
                                return null;
                            }
                            externalPatientBusy.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>())
                                .add(new TimeInterval(rs.getObject(5, OffsetDateTime.class).toInstant(),
                                    rs.getObject(6, OffsetDateTime.class).toInstant()));
                            return null;
                        }, tenantId, pArr, haloEnd, haloStart);

                    qCount[0]++;
                    query(rr, """
                        SELECT patient_id, started_at, patient_protected_until
                        FROM exam_task
                        WHERE tenant_id = ? AND patient_id = ANY(?) AND started_at IS NOT NULL
                          AND started_at < ? AND (patient_protected_until IS NULL OR patient_protected_until > ?)
                        """, (rs, n) -> {
                            Instant s = rs.getObject(2, OffsetDateTime.class).toInstant();
                            OffsetDateTime pu = rs.getObject(3, OffsetDateTime.class);
                            Instant e = pu == null ? haloEnd.plusSeconds(86400) : pu.toInstant();
                            if (e.isAfter(s)) {
                                externalPatientBusy.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>())
                                    .add(new TimeInterval(s, e));
                            }
                            return null;
                        }, tenantId, pArr, haloEnd, haloStart);
                }

                // 8. Batch-load occupancy_day_version (BOTH UNIT and PATIENT!) and usage_subject_version!
                LocalDate utcDayStart = readStart.atZone(ZoneOffset.UTC).toLocalDate();
                LocalDate utcDayEnd = readEnd.minusNanos(1000).atZone(ZoneOffset.UTC).toLocalDate();
                var occDayVersions = new TreeMap<String, Long>();
                var usageSubjectVersions = new TreeMap<String, Long>();

                for (UUID uid : allCandidateUnitIds) {
                    for (LocalDate d = utcDayStart; !d.isAfter(utcDayEnd); d = d.plusDays(1)) {
                        occDayVersions.put("UNIT|" + uid + "|" + d, 0L);
                    }
                    usageSubjectVersions.put("UNIT:" + uid, 0L);
                }
                for (UUID pid : patientIds) {
                    for (LocalDate d = utcDayStart; !d.isAfter(utcDayEnd); d = d.plusDays(1)) {
                        occDayVersions.put("PATIENT|" + pid + "|" + d, 0L);
                    }
                    usageSubjectVersions.put("PATIENT:" + pid, 0L);
                }

                var allSubjIds = new ArrayList<UUID>(allCandidateUnitIds.size() + patientIds.size());
                allSubjIds.addAll(allCandidateUnitIds);
                allSubjIds.addAll(patientIds);
                if (!allSubjIds.isEmpty()) {
                    UUID[] subjArr = allSubjIds.toArray(UUID[]::new);
                    qCount[0]++;
                    query(rr, """
                        SELECT subject_kind, subject_id, utc_day, version
                        FROM occupancy_day_version
                        WHERE tenant_id = ? AND subject_id = ANY(?) AND utc_day BETWEEN ? AND ?
                        """, (rs, n) -> {
                            String k = rs.getString(1) + "|" + rs.getObject(2, UUID.class) + "|" + rs.getObject(3, LocalDate.class);
                            if (occDayVersions.containsKey(k)) occDayVersions.put(k, rs.getLong(4));
                            return null;
                        }, tenantId, subjArr, utcDayStart, utcDayEnd);

                    qCount[0]++;
                    query(rr, """
                        SELECT subject_kind, subject_id, version
                        FROM usage_subject_version
                        WHERE tenant_id = ? AND subject_id = ANY(?)
                        """, (rs, n) -> {
                            String k = rs.getString(1) + ":" + rs.getObject(2, UUID.class);
                            if (usageSubjectVersions.containsKey(k)) usageSubjectVersions.put(k, rs.getLong(3));
                            return null;
                        }, tenantId, subjArr);
                }

                qCount[0]++;
                String guardDigest = IncidentService.computeGuardProjectionDigest(rr, tenantId, allSubjIds, haloStart, haloEnd);
                String verJson = buildVersionSnapshotJson(
                    incidentVersions, resourceVersions, appointmentVersions, taskVersions,
                    occDayVersions, usageSubjectVersions, stockBalanceVersions, quotaBalanceVersions,
                    consumableVersions, quotaDefVersions, allSubjIds, haloStart, haloEnd, guardDigest);
                String factsDigest = CanonicalHoldPlan.sha256Hex("FACTS_V2:" + tenantId + ":" + groupId + ":" + expectedGen + ":" + verJson);

                conn.commit();
                return new RawFacts(
                    tenantId, groupId, expectedGen, t0, freezeBoundary, readStart, readEnd, instZone,
                    dayWidenDays, malformedRule, malformedReason, truncated, truncReason, Set.copyOf(scopeDepts),
                    Collections.unmodifiableMap(rawAppts),
                    Collections.unmodifiableMap(equipmentFacts),
                    Collections.unmodifiableMap(staffFacts),
                    Collections.unmodifiableMap(roomFacts),
                    Collections.unmodifiableMap(capacityUnits),
                    Collections.unmodifiableMap(calRes.windows()),
                    Collections.unmodifiableMap(externalUnitBusy),
                    Collections.unmodifiableMap(externalPatientBusy),
                    Collections.unmodifiableMap(stockAvailableB),
                    Collections.unmodifiableMap(quotaAvailableB),
                    Collections.unmodifiableMap(quotaBucketsByKey),
                    Collections.unmodifiableMap(quotaBucketsById),
                    Collections.unmodifiableMap(returnedMovableO),
                    Collections.unmodifiableMap(totalBucketCaps),
                    verJson, factsDigest, qCount[0], (System.nanoTime() - wallStart) / 1_000_000L);
            } catch (Exception ex) {
                try { conn.rollback(); } catch (Exception ignored) {}
                throw ex;
            } finally {
                try { conn.setReadOnly(origRo); } catch (Exception ignored) {}
                try { conn.setTransactionIsolation(origIso); } catch (Exception ignored) {}
                try { conn.setAutoCommit(origAuto); } catch (Exception ignored) {}
            }
        } catch (Exception ex) {
            String detail = ex.getCause() != null ? ex.getCause().getMessage() : ex.getMessage();
            throw new IllegalStateException("Failed to read authoritative RR recovery facts: " + detail, ex);
        }
    }

    /**
     * Compiles exact continuous-interval candidate domains outside the database transaction (§12.1 & §12.2).
     * Never enumerates hardcoded minute grids; derives exact microsecond start points from free interval geometry.
     */
    public CompiledDomain compileDomain(RawFacts facts, int perTaskCap) {
        var recAppts = new ArrayList<RecoveryAppointment>();
        var recTasks = new ArrayList<RecoveryTask>();
        var recEdges = new ArrayList<RecoveryDagEdge>();
        var optMeta = new LinkedHashMap<String, OptionMeta>();
        boolean truncated = facts.truncated();
        String truncReason = facts.truncationReason();
        boolean softComplete = true;
        Instant earliestMovableStart = null;
        StringBuilder missingQuotaDiag = new StringBuilder();

        for (var appt : facts.appointments().values()) {
            if (!appt.decodedConstraints().softPreferencesComplete()) softComplete = false;
            var constraints = appt.decodedConstraints().constraints();
            boolean allowCrossDay = constraints == null || (!constraints.sameDayRequired() && constraints.allowCrossDay());
            LocalDate apptOrigDay = appt.tasks().isEmpty() ? null
                : appt.tasks().getFirst().originalStart().atZone(facts.institutionZone()).toLocalDate();

            // Pre-compute fixed task DAG bounds for continuation points
            var fixedEndByTask = new HashMap<UUID, Instant>();
            for (var t : appt.tasks()) {
                if (t.frozen()) {
                    Instant fEnd = t.actualEndedAt() != null ? t.actualEndedAt() : t.originalEnd();
                    fixedEndByTask.put(t.taskId(), fEnd);
                }
            }

            for (var t : appt.tasks()) {
                long origStartUs = instantToMicros(t.originalStart());
                long durUs = instantToMicros(t.originalEnd()) - origStartUs;
                LocalDate origLocalDay = t.originalStart().atZone(facts.institutionZone()).toLocalDate();

                var origUnitSpans = new LinkedHashMap<String, SpanUs>();
                for (var u : t.originalUnits()) origUnitSpans.put(u.unitId().toString(), u.span());

                var options = new ArrayList<RecoveryOption>();
                String sentId = "SENT_" + t.taskId();
                var sentinel = new RecoveryOption(sentId, true, origStartUs, durUs, origLocalDay,
                    new SpanUs(instantToMicros(t.originalPatientStart()), instantToMicros(t.originalPatientEnd())),
                    origUnitSpans, t.originalUnconsumedQuantities(), 0L, 0, 0, false);
                options.add(sentinel);
                optMeta.put(t.taskId() + "|" + sentId, new OptionMeta(sentId, null, t.originalUnits(), t.originalUnconsumedQuantities(), true));

                if (!t.frozen() && t.frozenRule() != null && t.frozenRule().problems().isEmpty()) {
                    if (earliestMovableStart == null || t.originalStart().isBefore(earliestMovableStart)) {
                        earliestMovableStart = t.originalStart();
                    }
                    // Collect DAG continuation points from fixed predecessors
                    var continuationPoints = new ArrayList<Instant>();
                    for (var e : appt.dagEdges()) {
                        if (e.toTaskId().equals(t.taskId().toString())) {
                            Instant pe = fixedEndByTask.get(UUID.fromString(e.fromTaskId()));
                            if (pe != null) continuationPoints.add(pe.plusNanos(e.minGapUs() * 1000L));
                        }
                    }
                    var built = buildMovableOptions(facts, appt, t, constraints, allowCrossDay, apptOrigDay, continuationPoints, perTaskCap, missingQuotaDiag);
                    if (built.truncated()) {
                        truncated = true;
                        if (truncReason == null) truncReason = "TASK_CANDIDATES_CAPPED_" + perTaskCap;
                    }
                    for (var bo : built.options()) {
                        options.add(bo.option());
                        optMeta.put(t.taskId() + "|" + bo.option().choiceId(), bo.meta());
                    }
                }

                recTasks.add(new RecoveryTask(t.taskId().toString(), appt.appointmentId().toString(),
                    appt.patientId().toString(), t.inOriginalR(), t.frozen(), t.directlyDamaged(),
                    origStartUs, durUs, origLocalDay, options));
            }

            recEdges.addAll(appt.dagEdges());
            recAppts.add(new RecoveryAppointment(appt.appointmentId().toString(), appt.patientId().toString(),
                appt.damaged(), appt.damaged(), appt.forceUnresolved(), appt.targetTaskCountInR(), appt.unresolvedReason()));
        }

        // Compute validity expiry: min(t0 + 300s, earliest movable start entering 15-min freeze, rule lastDate)
        Instant expiresAt = facts.t0Utc().plusSeconds(RecoveryPlanService.MAX_PLAN_VALIDITY_SECONDS);
        if (earliestMovableStart != null) {
            Instant freezeEntry = earliestMovableStart.minusSeconds(RecoveryPlanService.FREEZE_WINDOW_SECONDS);
            if (freezeEntry.isBefore(expiresAt)) {
                expiresAt = freezeEntry.isAfter(facts.t0Utc()) ? freezeEntry : facts.t0Utc().plusSeconds(1);
            }
        }

        long t0Us = instantToMicros(facts.t0Utc());
        // First build problem with placeholder domainId, then compute exact DOMAIN_V2 digest and bind it!
        var proto = new RecoveryProblem("TMP", t0Us, recAppts, recTasks, recEdges,
            facts.totalBucketCaps(), RecoveryModel.DEFAULT_MAX_TOTAL_CANDIDATES, RecoveryModel.DEFAULT_MAX_CLIQUE_MEMBERS);
        String domainDigest = RecoveryModel.computeDomainDigest(facts.factsDigest(), proto);
        var problem = new RecoveryProblem(domainDigest, t0Us, recAppts, recTasks, recEdges,
            facts.totalBucketCaps(), RecoveryModel.DEFAULT_MAX_TOTAL_CANDIDATES, RecoveryModel.DEFAULT_MAX_CLIQUE_MEMBERS);

        String mQuota = missingQuotaDiag.isEmpty() ? null : missingQuotaDiag.toString();
        return new CompiledDomain(facts, problem, Collections.unmodifiableMap(optMeta),
            domainDigest, expiresAt, truncated, truncReason, softComplete, mQuota);
    }

    /**
     * Discovers up to {@link #MAX_NEW_APPTS_PER_LAYER} ordinary movable appointments outside {@code existingScopeAppts}
     * that block legal alternative units or hold scarce quantity buckets needed by unresolved damaged tasks (§12.3).
     */
    public BlockerDiscoveryResult discoverBlockers(
        RawFacts facts, Set<UUID> unresolvedDamagedAppts, Set<UUID> existingScopeAppts
    ) {
        if (unresolvedDamagedAppts.isEmpty()) return new BlockerDiscoveryResult(List.of(), false, null);

        // 1. Collect legal alternative units, patient IDs, and scarce stock/quota buckets across seedAppts
        var probeEnvelopeByUnit = new LinkedHashMap<UUID, TimeInterval>();
        var probeUnitsByTask = new LinkedHashMap<UUID, Set<UUID>>();
        var probePatientIds = new LinkedHashSet<UUID>();
        var taskOrigStart = new HashMap<UUID, Instant>();
        var scarceStockIds = new LinkedHashSet<UUID>();
        var scarceQuotaBucketIds = new LinkedHashSet<UUID>();
        var jointQuotaDemand = new HashMap<UUID, Long>();
        var jointStockDemand = new HashMap<UUID, Long>();

        for (UUID aid : unresolvedDamagedAppts) {
            var appt = facts.appointments().get(aid);
            if (appt == null || appt.forceUnresolved()) continue;
            probePatientIds.add(appt.patientId());
            var constraints = appt.decodedConstraints().constraints();
            for (var t : appt.tasks()) {
                if (t.frozen() || t.frozenRule() == null || !t.frozenRule().problems().isEmpty()) continue;
                taskOrigStart.put(t.taskId(), t.originalStart());
                var unitSet = new LinkedHashSet<UUID>();
                var combos = expandLegalUnitTuples(facts, t, constraints);
                var taskQuotaBuckets = new LinkedHashSet<UUID>();
                ZoneId pZone = facts.institutionZone();
                if (t.frozenRule().policy() != null && t.frozenRule().policy().zoneId() != null) {
                    try { pZone = ZoneId.of(t.frozenRule().policy().zoneId()); } catch (Exception ignored) {}
                }
                LocalDate origDay = t.originalStart().atZone(pZone).toLocalDate();
                // Compute task's actual allowed probe envelope [probeLo, probeHi) intersected with patient constraints & cross-day!
                Instant probeLo = facts.readStart();
                Instant probeHi = facts.readEnd();
                if (constraints != null) {
                    if (constraints.latestServiceEnd() != null && constraints.latestServiceEnd().isBefore(probeHi)) {
                        probeHi = constraints.latestServiceEnd();
                    }
                    if (constraints.perItemAllowedWindows().containsKey(t.itemId())) {
                        Instant wLo = null, wHi = null;
                        for (var iv : constraints.perItemAllowedWindows().get(t.itemId())) {
                            if (wLo == null || iv.start().isBefore(wLo)) wLo = iv.start();
                            if (wHi == null || iv.end().isAfter(wHi)) wHi = iv.end();
                        }
                        if (wLo != null && wLo.isAfter(probeLo)) probeLo = wLo;
                        if (wHi != null && wHi.isBefore(probeHi)) probeHi = wHi;
                    }
                    if (constraints.sameDayRequired() || !constraints.allowCrossDay()) {
                        Instant dLo = origDay.atStartOfDay(pZone).toInstant();
                        Instant dHi = origDay.plusDays(1).atStartOfDay(pZone).toInstant();
                        if (dLo.isAfter(probeLo)) probeLo = dLo;
                        if (dHi.isBefore(probeHi)) probeHi = dHi;
                    }
                }
                if (!probeLo.isBefore(probeHi)) continue;
                var ruleOffs = t.frozenRule().offsets();
                for (var tuple : combos) {
                    for (var u : tuple.units()) {
                        unitSet.add(u.unitId());
                        var uOff = ruleOffs.get(OccupationResourceKind.valueOf(u.kind()));
                        Instant uLo = probeLo.minusSeconds(uOff == null ? 0 : uOff.beforeSeconds());
                        Instant uHi = probeHi.plusSeconds(uOff == null ? 0 : uOff.afterSeconds() + uOff.bufferSeconds());
                        probeEnvelopeByUnit.merge(u.unitId(), new TimeInterval(uLo, uHi),
                            (a, b) -> new TimeInterval(a.start().isBefore(b.start()) ? a.start() : b.start(),
                                a.end().isAfter(b.end()) ? a.end() : b.end()));
                        var qb = facts.quotaBucketsByKey().get(new QuotaKey(QuotaResourceKind.valueOf(u.kind()), u.parentId(), origDay));
                        if (qb != null) taskQuotaBuckets.add(qb.id());
                    }
                }
                for (UUID qbid : taskQuotaBuckets) {
                    long d = jointQuotaDemand.merge(qbid, 1L, Long::sum);
                    long cap = facts.totalBucketCaps().getOrDefault("QUOTA:" + qbid, 0L);
                    if (cap < d) scarceQuotaBucketIds.add(qbid);
                }
                probeUnitsByTask.put(t.taskId(), unitSet);

                // Check scarce stock & consumable quota buckets (where B + O < joint demand)
                for (var cn : t.frozenRule().consumableNeeds()) {
                    long jd = jointStockDemand.merge(cn.consumableId(), (long) cn.quantity(), Long::sum);
                    long cap = facts.totalBucketCaps().getOrDefault("STOCK:" + cn.consumableId(), 0L);
                    if (cap < jd) scarceStockIds.add(cn.consumableId());
                    var cqb = facts.quotaBucketsByKey().get(new QuotaKey(QuotaResourceKind.CONSUMABLE, cn.consumableId(), origDay));
                    if (cqb != null) {
                        long qCap = facts.totalBucketCaps().getOrDefault("QUOTA:" + cqb.id(), 0L);
                        if (qCap < jd) scarceQuotaBucketIds.add(cqb.id());
                    }
                }
            }
        }
        if (probeEnvelopeByUnit.isEmpty() && probePatientIds.isEmpty() && scarceStockIds.isEmpty() && scarceQuotaBucketIds.isEmpty()) {
            return new BlockerDiscoveryResult(List.of(), false, null);
        }

        // 2. Query PG for ordinary movable SCHEDULED appointments blocking units, patients, or scarce stock/quota buckets (LIMIT 65!)
        var scores = new LinkedHashMap<UUID, long[]>(); // [unlockableTasks, overlapOrReclaimUs, minDistUs]
        boolean truncated = false;
        try (Connection conn = dataSource.getConnection()) {
            var jdbc = new JdbcTemplate(new SingleConnectionDataSource(conn, true));
            if (!probeEnvelopeByUnit.isEmpty()) {
                UUID[] uArr = probeEnvelopeByUnit.keySet().toArray(UUID[]::new);
                var rows = query(jdbc, """
                    SELECT DISTINCT t.appointment_id, ra.unit_id, lower(ra.span), upper(ra.span), h.service_start
                    FROM resource_allocation ra
                    JOIN exam_task t ON (t.tenant_id, t.hold_id, t.item_id) = (ra.tenant_id, ra.hold_id, ra.item_id)
                    JOIN hold_item h ON (h.tenant_id, h.hold_id, h.item_id) = (t.tenant_id, t.hold_id, t.item_id)
                    WHERE ra.tenant_id = ? AND ra.unit_id = ANY(?) AND ra.active
                      AND ra.span && tstzrange(?, ?, '[)')
                      AND t.status = 'SCHEDULED'
                      AND h.service_start > ?
                    ORDER BY t.appointment_id ASC
                    LIMIT ?
                    """, (rs, n) -> new Object[]{
                        rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getObject(3, OffsetDateTime.class).toInstant(),
                        rs.getObject(4, OffsetDateTime.class).toInstant(),
                        rs.getObject(5, OffsetDateTime.class).toInstant()
                    }, facts.tenantId(), uArr, facts.readStart(), facts.readEnd(), facts.freezeBoundary(), BLOCKER_PROBE_LIMIT + 1);
                if (rows.size() > BLOCKER_PROBE_LIMIT) truncated = true;
                for (int i = 0; i < Math.min(rows.size(), BLOCKER_PROBE_LIMIT); i++) {
                    var r = rows.get(i);
                    UUID candAppt = (UUID) r[0];
                    if (existingScopeAppts.contains(candAppt)) continue;
                    UUID uid = (UUID) r[1];
                    TimeInterval env = probeEnvelopeByUnit.get(uid);
                    Instant rLo = (Instant) r[2], rHi = (Instant) r[3];
                    if (env != null && !(rLo.isBefore(env.end()) && env.start().isBefore(rHi))) {
                        continue; // Outside this task's actual allowed probe envelope!
                    }
                    long ovUs = Math.max(1L, instantToMicros(rHi) - instantToMicros(rLo));
                    Instant bStart = (Instant) r[4];
                    int unlocks = 0;
                    long minDist = Long.MAX_VALUE;
                    for (var pe : probeUnitsByTask.entrySet()) {
                        if (pe.getValue().contains(uid)) {
                            unlocks++;
                            long d = Math.abs(instantToMicros(bStart) - instantToMicros(taskOrigStart.get(pe.getKey())));
                            if (d < minDist) minDist = d;
                        }
                    }
                    long[] acc = scores.computeIfAbsent(candAppt, k -> new long[]{0L, 0L, Long.MAX_VALUE});
                    acc[0] += unlocks;
                    acc[1] += ovUs;
                    acc[2] = Math.min(acc[2], minDist);
                }
            }
            if (!probePatientIds.isEmpty()) {
                var rows = query(jdbc, """
                    SELECT DISTINCT t.appointment_id, lower(g.span), upper(g.span)
                    FROM booking_span_guard g
                    JOIN exam_task t ON (t.tenant_id, t.hold_id, t.item_id) = (g.tenant_id, g.hold_id, g.item_id)
                    JOIN hold_item h ON (h.tenant_id, h.hold_id, h.item_id) = (t.tenant_id, t.hold_id, t.item_id)
                    WHERE g.tenant_id = ? AND g.subject_kind = 'PATIENT' AND g.source_kind = 'RESOURCE_ALLOCATION'
                      AND g.subject_id = ANY(?) AND g.span && tstzrange(?, ?, '[)')
                      AND t.status = 'SCHEDULED' AND h.service_start > ?
                    ORDER BY t.appointment_id ASC
                    LIMIT ?
                    """, (rs, n) -> new Object[]{
                        rs.getObject(1, UUID.class),
                        rs.getObject(2, OffsetDateTime.class).toInstant(),
                        rs.getObject(3, OffsetDateTime.class).toInstant()
                    }, facts.tenantId(), probePatientIds.toArray(UUID[]::new), facts.readStart(), facts.readEnd(),
                    facts.freezeBoundary(), BLOCKER_PROBE_LIMIT + 1);
                if (rows.size() > BLOCKER_PROBE_LIMIT) truncated = true;
                for (int i = 0; i < Math.min(rows.size(), BLOCKER_PROBE_LIMIT); i++) {
                    UUID candAppt = (UUID) rows.get(i)[0];
                    if (existingScopeAppts.contains(candAppt)) continue;
                    long ovUs = Math.max(1L, instantToMicros((Instant) rows.get(i)[2]) - instantToMicros((Instant) rows.get(i)[1]));
                    long[] acc = scores.computeIfAbsent(candAppt, k -> new long[]{0L, 0L, Long.MAX_VALUE});
                    acc[0] += 1;
                    acc[1] += ovUs;
                }
            }
            if (!scarceQuotaBucketIds.isEmpty()) {
                var rows = query(jdbc, """
                    SELECT DISTINCT t.appointment_id, qr.quantity
                    FROM quota_reservation qr
                    JOIN exam_task t ON (t.tenant_id, t.hold_id, t.item_id) = (qr.tenant_id, qr.hold_id, qr.item_id)
                    JOIN hold_item h ON (h.tenant_id, h.hold_id, h.item_id) = (t.tenant_id, t.hold_id, t.item_id)
                    WHERE qr.tenant_id = ? AND qr.bucket_id = ANY(?)
                      AND qr.released_at IS NULL AND qr.consumed_at IS NULL
                      AND t.status = 'SCHEDULED' AND h.service_start > ?
                    ORDER BY t.appointment_id ASC
                    LIMIT ?
                    """, (rs, n) -> new Object[]{rs.getObject(1, UUID.class), rs.getLong(2)},
                    facts.tenantId(), scarceQuotaBucketIds.toArray(UUID[]::new), facts.freezeBoundary(), BLOCKER_PROBE_LIMIT + 1);
                if (rows.size() > BLOCKER_PROBE_LIMIT) truncated = true;
                for (int i = 0; i < Math.min(rows.size(), BLOCKER_PROBE_LIMIT); i++) {
                    UUID candAppt = (UUID) rows.get(i)[0];
                    if (existingScopeAppts.contains(candAppt)) continue;
                    long[] acc = scores.computeIfAbsent(candAppt, k -> new long[]{0L, 0L, Long.MAX_VALUE});
                    acc[0] += 1;
                    acc[1] += (Long) rows.get(i)[1];
                }
            }
            if (!scarceStockIds.isEmpty()) {
                var rows = query(jdbc, """
                    SELECT DISTINCT t.appointment_id, sr.quantity
                    FROM stock_reservation sr
                    JOIN exam_task t ON (t.tenant_id, t.hold_id, t.item_id) = (sr.tenant_id, sr.hold_id, sr.item_id)
                    JOIN hold_item h ON (h.tenant_id, h.hold_id, h.item_id) = (t.tenant_id, t.hold_id, t.item_id)
                    WHERE sr.tenant_id = ? AND sr.consumable_id = ANY(?)
                      AND sr.released_at IS NULL AND sr.consumed_at IS NULL
                      AND t.status = 'SCHEDULED' AND h.service_start > ?
                    ORDER BY t.appointment_id ASC
                    LIMIT ?
                    """, (rs, n) -> new Object[]{rs.getObject(1, UUID.class), rs.getLong(2)},
                    facts.tenantId(), scarceStockIds.toArray(UUID[]::new), facts.freezeBoundary(), BLOCKER_PROBE_LIMIT + 1);
                if (rows.size() > BLOCKER_PROBE_LIMIT) truncated = true;
                for (int i = 0; i < Math.min(rows.size(), BLOCKER_PROBE_LIMIT); i++) {
                    UUID candAppt = (UUID) rows.get(i)[0];
                    if (existingScopeAppts.contains(candAppt)) continue;
                    long[] acc = scores.computeIfAbsent(candAppt, k -> new long[]{0L, 0L, Long.MAX_VALUE});
                    acc[0] += 1;
                    acc[1] += (Long) rows.get(i)[1];
                }
            }
        } catch (Exception ex) {
            return new BlockerDiscoveryResult(List.of(), true, "BLOCKER_DISCOVERY_ERROR:" + ex.getClass().getSimpleName());
        }

        // Rank per §7.2: unlockable damaged tasks DESC, overlap DESC, distance ASC, UUID ASC
        var ranked = new ArrayList<>(scores.entrySet());
        ranked.sort((a, b) -> {
            int c = Long.compare(b.getValue()[0], a.getValue()[0]);
            if (c != 0) return c;
            c = Long.compare(b.getValue()[1], a.getValue()[1]);
            if (c != 0) return c;
            c = Long.compare(a.getValue()[2], b.getValue()[2]);
            if (c != 0) return c;
            return a.getKey().toString().compareTo(b.getKey().toString());
        });
        var selected = new ArrayList<UUID>();
        for (var e : ranked) {
            if (selected.size() >= MAX_NEW_APPTS_PER_LAYER) {
                truncated = true;
                break;
            }
            selected.add(e.getKey());
        }
        return new BlockerDiscoveryResult(List.copyOf(selected), truncated, truncated ? "BLOCKER_FRONTIER_TRUNCATED" : null);
    }

    // =========================================================================
    // Exact Continuous-Interval Option Builder (multi-device, multi-staff, multi-unit, exact offsets)
    // =========================================================================

    private record BuiltOption(RecoveryOption option, OptionMeta meta) {}
    private record BuiltOptionsResult(List<BuiltOption> options, boolean truncated) {}
    private record UnitSpec(String kind, UUID parentId, UUID unitId, int beforeSec, int afterSec, int bufferSec) {}
    private record LegalUnitTuple(UUID combinationId, List<UnitSpec> units) {}

    private BuiltOptionsResult buildMovableOptions(
        RawFacts facts, RawAppointmentFact appt, RawTaskFact t,
        com.medslot.infrastructure.availability.OrderCandidateFacade.PatientConstraintInput constraints,
        boolean allowCrossDay, LocalDate apptOrigDay, List<Instant> continuationPoints, int perTaskCap,
        StringBuilder missingQuotaDiag
    ) {
        var rule = t.frozenRule();
        long durSec = rule.durationSeconds();
        long durUs = durSec * 1_000_000L;
        var patOff = rule.offsets().get(OccupationResourceKind.PATIENT);
        int patBefore = patOff == null ? 0 : patOff.beforeSeconds();
        int patAfter = patOff == null ? 0 : patOff.afterSeconds();
        int patBuf = patOff == null ? 0 : patOff.bufferSeconds();

        // Patient free intervals inside [readStart, readEnd)
        var patBusy = facts.externalPatientBusy().getOrDefault(appt.patientId(), List.of());
        var patFree = subtractIntervals(List.of(new TimeInterval(facts.readStart(), facts.readEnd())), patBusy);
        var patStartDomains = shiftToValidStartDomain(patFree, patBefore, durSec, patAfter + patBuf);

        // Intersect with freeze boundary (> t0 + 15min), perItemAllowedWindows, latestServiceEnd, and same-day!
        Instant minAllowedStart = facts.freezeBoundary().plusNanos(1000L); // strictly > t0 + 15min (1us resolution!)
        Instant maxAllowedStart = facts.readEnd().minusSeconds(durSec);
        if (constraints != null && constraints.latestServiceEnd() != null) {
            Instant lim = constraints.latestServiceEnd().minusSeconds(durSec);
            if (lim.isBefore(maxAllowedStart)) maxAllowedStart = lim;
        }
        if (minAllowedStart.isAfter(maxAllowedStart)) return new BuiltOptionsResult(List.of(), false);

        List<TimeInterval> allowedStartWindow = List.of(new TimeInterval(minAllowedStart, maxAllowedStart.plusNanos(1000L)));
        if (constraints != null && constraints.perItemAllowedWindows().containsKey(t.itemId())) {
            var itemWins = constraints.perItemAllowedWindows().get(t.itemId());
            var shiftedItemWins = new ArrayList<TimeInterval>();
            for (var iv : itemWins) {
                Instant sLo = iv.start();
                Instant sHi = iv.end().minusSeconds(durSec);
                if (!sLo.isAfter(sHi)) shiftedItemWins.add(new TimeInterval(sLo, sHi.plusNanos(1000L)));
            }
            allowedStartWindow = intersectIntervals(allowedStartWindow, normalizeIntervals(shiftedItemWins));
        }
        if (!allowCrossDay && apptOrigDay != null) {
            Instant dayLo = apptOrigDay.atStartOfDay(facts.institutionZone()).toInstant();
            Instant dayHi = apptOrigDay.plusDays(1).atStartOfDay(facts.institutionZone()).toInstant().minusSeconds(durSec);
            if (!dayLo.isAfter(dayHi)) {
                allowedStartWindow = intersectIntervals(allowedStartWindow,
                    List.of(new TimeInterval(dayLo, dayHi.plusNanos(1000L))));
            } else {
                allowedStartWindow = List.of();
            }
        }
        if (allowedStartWindow.isEmpty()) return new BuiltOptionsResult(List.of(), false);
        patStartDomains = intersectIntervals(patStartDomains, allowedStartWindow);
        if (patStartDomains.isEmpty()) return new BuiltOptionsResult(List.of(), false);

        // Expand ALL legal combinations + substitutions into ALL concrete unit tuples!
        var legalTuples = expandLegalUnitTuples(facts, t, constraints);
        if (legalTuples.isEmpty()) return new BuiltOptionsResult(List.of(), false);

        // Precompute original unit set for exact changedResourceSlots
        var origUnitIds = new HashSet<UUID>();
        for (var u : t.originalUnits()) origUnitIds.add(u.unitId());

        // Generate exact candidate points per legal tuple, preserving at least 1 per legal tuple!
        var perTupleCandidates = new ArrayList<List<BuiltOption>>();
        var dedupKeys = new HashSet<String>();
        int idxCounter = 0;

        for (var tuple : legalTuples) {
            List<TimeInterval> validStarts = patStartDomains;
            for (var u : tuple.units()) {
                var rKey = new ResourceKey(CalendarResourceKind.valueOf(u.kind()), u.parentId());
                var cfgWins = facts.configWindows().getOrDefault(rKey, List.of());
                if (cfgWins.isEmpty()) { validStarts = List.of(); break; }
                var extBusy = facts.externalUnitBusy().getOrDefault(u.unitId(), List.of());
                var uFree = subtractIntervals(cfgWins, extBusy);
                var uStartDom = shiftToValidStartDomain(uFree, u.beforeSec(), durSec, u.afterSec() + u.bufferSec());
                validStarts = intersectIntervals(validStarts, uStartDom);
                if (validStarts.isEmpty()) break;
            }
            if (validStarts.isEmpty()) continue;

            // Extract exact candidate start instants from interval geometry (NO hardcoded 30m grid!)
            var candStarts = new LinkedHashSet<Instant>();
            // 1. Original start (only if not directly damaged by overrun/delay on same unit, or still inside validStarts!)
            boolean sameUnitsAsOrig = tuple.units().size() == origUnitIds.size()
                && tuple.units().stream().allMatch(u -> origUnitIds.contains(u.unitId()));
            if (!(t.hasActiveDelayConflict() && sameUnitsAsOrig)) {
                addIfInside(validStarts, t.originalStart(), candStarts);
            }
            // 2. Closest point to originalStart across ALL valid intervals (covers backward AND forward!)
            Instant closest = findClosestPoint(validStarts, t.originalStart());
            if (closest != null) candStarts.add(closest);
            // 3. Exact interval left & right endpoints (captures exact +17m1us single-point openings!)
            for (var iv : validStarts) {
                Instant lo = iv.start();
                Instant hi = iv.end().minusNanos(1000L);
                candStarts.add(lo);
                if (!hi.isBefore(lo)) candStarts.add(hi);
                // Also include midpoint / +15m / +30m interior points if interval is wide (for multi-patient packing!)
                Instant p = lo.plusSeconds(durSec);
                int steps = 0;
                while (!p.isAfter(hi) && steps < 6) {
                    candStarts.add(p);
                    p = p.plusSeconds(durSec);
                    steps++;
                }
            }
            // 4. DAG continuation points from fixed predecessors
            for (Instant cp : continuationPoints) addIfInside(validStarts, cp, candStarts);

            var tupleOpts = new ArrayList<BuiltOption>();
            var sortedStarts = new ArrayList<>(candStarts);
            sortedStarts.sort(Comparator.comparingLong((Instant s) -> Math.abs(instantToMicros(s) - instantToMicros(t.originalStart())))
                .thenComparing(Comparator.naturalOrder()));

            for (Instant cs : sortedStarts) {
                if (t.hasActiveDelayConflict() && sameUnitsAsOrig && cs.equals(t.originalStart())) continue;
                Instant ce = cs.plusSeconds(durSec);
                long csUs = instantToMicros(cs);
                long ceUs = instantToMicros(ce);
                ZoneId policyZone = facts.institutionZone();
                if (rule.policy() != null && rule.policy().zoneId() != null) {
                    try { policyZone = ZoneId.of(rule.policy().zoneId()); } catch (Exception ignored) {}
                }
                LocalDate localDay = cs.atZone(policyZone).toLocalDate();

                // Compute exact stock & quota demands for this candidate (STRICT: missing quota bucket or zone mismatch rejects!)
                var qtyDemands = computeQuantityDemands(facts, rule, tuple.units(), localDay, missingQuotaDiag);
                if (qtyDemands == null) continue;

                // Build exact unit spans and canonical dedup key
                var unitSpansMap = new LinkedHashMap<String, SpanUs>();
                var unitBindings = new ArrayList<UnitSlotBinding>(tuple.units().size());
                int changedSlots = 0;
                var dk = new StringBuilder().append(csUs);
                for (var u : tuple.units()) {
                    long uLo = csUs - u.beforeSec() * 1_000_000L;
                    long uHi = ceUs + (u.afterSec() + u.bufferSec()) * 1_000_000L;
                    var sp = new SpanUs(uLo, uHi);
                    unitSpansMap.put(u.unitId().toString(), sp);
                    unitBindings.add(new UnitSlotBinding(u.kind(), u.parentId(), u.unitId(), sp));
                    if (!origUnitIds.contains(u.unitId())) changedSlots++;
                    dk.append('|').append(u.unitId());
                }
                if (!dedupKeys.add(dk.toString())) continue;

                long pLo = csUs - patBefore * 1_000_000L;
                long pHi = ceUs + (patAfter + patBuf) * 1_000_000L;
                long shiftUs = Math.abs(csUs - instantToMicros(t.originalStart()));
                int softPen = computeSoftPenalty(constraints, t.itemId(), tuple.units(), cs, ce);
                boolean changed = shiftUs > 0 || changedSlots > 0;
                String cid = "C_" + t.taskId() + "_" + (idxCounter++);
                var opt = new RecoveryOption(cid, false, csUs, durUs, localDay, new SpanUs(pLo, pHi),
                    unitSpansMap, qtyDemands, shiftUs, changedSlots, softPen, changed);
                tupleOpts.add(new BuiltOption(opt, new OptionMeta(cid, tuple.combinationId(), List.copyOf(unitBindings), qtyDemands, false)));
            }
            if (!tupleOpts.isEmpty()) perTupleCandidates.add(tupleOpts);
        }

        // Round-robin across legal tuples so EVERY legal alternative keeps representatives within perTaskCap!
        var out = new ArrayList<BuiltOption>();
        boolean truncated = false;
        int round = 0;
        while (out.size() < perTaskCap) {
            boolean any = false;
            for (var list : perTupleCandidates) {
                if (round < list.size()) {
                    any = true;
                    if (out.size() < perTaskCap) {
                        out.add(list.get(round));
                    } else {
                        truncated = true;
                        break;
                    }
                }
            }
            if (!any) break;
            round++;
        }
        int totalAvail = perTupleCandidates.stream().mapToInt(List::size).sum();
        if (totalAvail > out.size()) truncated = true;
        return new BuiltOptionsResult(out, truncated);
    }

    private List<LegalUnitTuple> expandLegalUnitTuples(
        RawFacts facts, RawTaskFact t,
        com.medslot.infrastructure.availability.OrderCandidateFacade.PatientConstraintInput constraints
    ) {
        var rule = t.frozenRule();
        if (rule == null) return List.of();
        var eqOff = rule.offsets().get(OccupationResourceKind.EQUIPMENT);
        var stOff = rule.offsets().get(OccupationResourceKind.STAFF);
        var rmOff = rule.offsets().get(OccupationResourceKind.ROOM);

        // Required equipment/staff from patient hard constraints
        Set<UUID> reqEq = constraints != null ? constraints.requiredEquipmentIds().getOrDefault(t.itemId(), Set.of()) : Set.of();
        Set<UUID> reqSt = constraints != null ? constraints.requiredStaffIds().getOrDefault(t.itemId(), Set.of()) : Set.of();

        // Collect all valid parent combinations (base + authorized directed substitutions)
        record ParentCombo(UUID comboId, List<UUID> eqs, List<UUID> sts, List<UUID> rms) {}
        var parentCombos = new ArrayList<ParentCombo>();
        for (var c : rule.combinations()) {
            parentCombos.add(new ParentCombo(c.id(), c.equipmentIds(), c.staffResourceIds(), c.roomIds()));
            // Apply authorized directed substitutions for this combination
            if (constraints != null && !constraints.allowedSubstitutions().isEmpty()) {
                for (var sub : constraints.allowedSubstitutions()) {
                    if (!sub.combinationId().equals(c.id())) continue;
                    boolean ruleAllows = rule.substitutions().stream().anyMatch(rs ->
                        rs.combinationId().equals(c.id()) && rs.resourceKind().name().equals(sub.resourceKind().name())
                            && rs.sourceId().equals(sub.sourceId()) && rs.targetId().equals(sub.targetId()));
                    if (!ruleAllows) continue;
                    if ("EQUIPMENT".equals(sub.resourceKind().name()) && c.equipmentIds().contains(sub.sourceId())) {
                        var ne = new ArrayList<>(c.equipmentIds());
                        ne.set(ne.indexOf(sub.sourceId()), sub.targetId());
                        parentCombos.add(new ParentCombo(c.id(), List.copyOf(ne), c.staffResourceIds(), c.roomIds()));
                    } else if ("STAFF".equals(sub.resourceKind().name()) && c.staffResourceIds().contains(sub.sourceId())) {
                        var ns = new ArrayList<>(c.staffResourceIds());
                        ns.set(ns.indexOf(sub.sourceId()), sub.targetId());
                        parentCombos.add(new ParentCombo(c.id(), c.equipmentIds(), List.copyOf(ns), c.roomIds()));
                    }
                }
            }
        }

        var result = new ArrayList<LegalUnitTuple>();
        for (var pc : parentCombos) {
            if (!reqEq.isEmpty() && !new HashSet<>(pc.eqs()).containsAll(reqEq)) continue;
            if (!reqSt.isEmpty() && !new HashSet<>(pc.sts()).containsAll(reqSt)) continue;

            // Validate static safety, operating_status, qualifications, and room compatibility!
            boolean ok = true;
            for (UUID eid : pc.eqs()) {
                var ef = facts.equipmentFacts().get(eid);
                if (ef == null || !"AVAILABLE".equals(ef.operatingStatus())) { ok = false; break; }
            }
            if (!ok) continue;
            for (UUID sid : pc.sts()) {
                var sf = facts.staffFacts().get(sid);
                if (sf == null || !"AVAILABLE".equals(sf.operatingStatus()) || !sf.memberActive()) { ok = false; break; }
                if (t.examItemId() != null && !sf.qualifiedExams().contains(t.examItemId())) { ok = false; break; }
                for (UUID eid : pc.eqs()) {
                    if (!sf.qualifiedEquipment().contains(eid)) { ok = false; break; }
                }
                if (!ok) break;
            }
            if (!ok) continue;
            for (UUID rid : pc.rms()) {
                var rf = facts.roomFacts().get(rid);
                if (rf == null || !"AVAILABLE".equals(rf.operatingStatus())) { ok = false; break; }
                if (t.examItemId() != null && !rf.supportedExams().contains(t.examItemId())) { ok = false; break; }
                for (UUID eid : pc.eqs()) {
                    if (!rf.compatibleEquipment().contains(eid)) { ok = false; break; }
                }
                if (!ok) break;
            }
            if (!ok) continue;

            // Expand ALL concrete unit tuples (Cartesian product across slots, bounded to 32 tuples per combo)
            var slotChoices = new ArrayList<List<UnitSpec>>();
            for (UUID eid : pc.eqs()) {
                var units = facts.capacityUnits().getOrDefault(new ResourceKey(CalendarResourceKind.EQUIPMENT, eid), List.of());
                if (units.isEmpty()) { ok = false; break; }
                slotChoices.add(units.stream().map(u -> new UnitSpec("EQUIPMENT", eid, u.id(),
                    eqOff.beforeSeconds(), eqOff.afterSeconds(), eqOff.bufferSeconds())).toList());
            }
            if (!ok) continue;
            for (UUID sid : pc.sts()) {
                var units = facts.capacityUnits().getOrDefault(new ResourceKey(CalendarResourceKind.STAFF, sid), List.of());
                if (units.isEmpty()) { ok = false; break; }
                slotChoices.add(units.stream().map(u -> new UnitSpec("STAFF", sid, u.id(),
                    stOff.beforeSeconds(), stOff.afterSeconds(), stOff.bufferSeconds())).toList());
            }
            if (!ok) continue;
            for (UUID rid : pc.rms()) {
                var units = facts.capacityUnits().getOrDefault(new ResourceKey(CalendarResourceKind.ROOM, rid), List.of());
                if (units.isEmpty()) { ok = false; break; }
                slotChoices.add(units.stream().map(u -> new UnitSpec("ROOM", rid, u.id(),
                    rmOff.beforeSeconds(), rmOff.afterSeconds(), rmOff.bufferSeconds())).toList());
            }
            if (!ok || slotChoices.isEmpty()) continue;

            var acc = new ArrayList<List<UnitSpec>>();
            expandUnitSlots(slotChoices, 0, new ArrayList<>(), new HashSet<>(), acc, 32);
            for (var units : acc) {
                result.add(new LegalUnitTuple(pc.comboId(), units));
            }
        }
        return result;
    }

    private static void expandUnitSlots(List<List<UnitSpec>> slots, int idx, List<UnitSpec> cur,
                                        Set<UUID> usedUnitIds, List<List<UnitSpec>> out, int maxTuples) {
        if (out.size() >= maxTuples) return;
        if (idx == slots.size()) {
            out.add(List.copyOf(cur));
            return;
        }
        for (var u : slots.get(idx)) {
            if (!usedUnitIds.add(u.unitId())) continue; // same concrete unit cannot fill two slots simultaneously
            cur.add(u);
            expandUnitSlots(slots, idx + 1, cur, usedUnitIds, out, maxTuples);
            cur.removeLast();
            usedUnitIds.remove(u.unitId());
            if (out.size() >= maxTuples) return;
        }
    }

    /** Computes exact STOCK + QUOTA bucket demands for a candidate; returns null if ANY required bucket or zone is missing/mismatched! */
    private static Map<String, Long> computeQuantityDemands(
        RawFacts facts, FrozenRule rule, List<UnitSpec> units, LocalDate localDay, StringBuilder diag
    ) {
        if (rule.policy() == null || rule.policy().zoneId() == null) {
            if (diag != null && diag.isEmpty()) diag.append("MISSING_RULE_POLICY_ZONE");
            return null;
        }
        String expectedZone = rule.policy().zoneId();
        var out = new LinkedHashMap<String, Long>();
        for (var cn : rule.consumableNeeds()) {
            if (cn.quantity() <= 0) continue;
            if (!facts.stockAvailableB().containsKey(cn.consumableId())) {
                if (diag != null && diag.isEmpty()) diag.append("MISSING_STOCK_BALANCE:").append(cn.consumableId());
                return null;
            }
            out.merge("STOCK:" + cn.consumableId(), (long) cn.quantity(), Long::sum);
            var cqb = facts.quotaBucketsByKey().get(new QuotaKey(QuotaResourceKind.CONSUMABLE, cn.consumableId(), localDay));
            if (cqb == null) {
                if (diag != null && diag.isEmpty()) diag.append("MISSING_QUOTA_BUCKET:CONSUMABLE:").append(cn.consumableId()).append(':').append(localDay);
                return null;
            }
            if (!expectedZone.equals(cqb.zoneId())) {
                if (diag != null && diag.isEmpty()) diag.append("QUOTA_ZONE_MISMATCH:CONSUMABLE:").append(cqb.id());
                return null;
            }
            out.merge("QUOTA:" + cqb.id(), (long) cn.quantity(), Long::sum);
        }
        var seenParents = new HashSet<String>();
        for (var u : units) {
            if (!seenParents.add(u.kind() + ":" + u.parentId())) continue;
            var qk = new QuotaKey(QuotaResourceKind.valueOf(u.kind()), u.parentId(), localDay);
            var qb = facts.quotaBucketsByKey().get(qk);
            if (qb == null) {
                if (diag != null && diag.isEmpty()) diag.append("MISSING_QUOTA_BUCKET:").append(u.kind()).append(':').append(u.parentId()).append(':').append(localDay);
                return null;
            }
            if (!expectedZone.equals(qb.zoneId())) {
                if (diag != null && diag.isEmpty()) diag.append("QUOTA_ZONE_MISMATCH:").append(u.kind()).append(':').append(qb.id());
                return null;
            }
            out.merge("QUOTA:" + qb.id(), 1L, Long::sum);
        }
        return Collections.unmodifiableMap(out);
    }

    private static int computeSoftPenalty(
        com.medslot.infrastructure.availability.OrderCandidateFacade.PatientConstraintInput c,
        UUID itemId, List<UnitSpec> units, Instant cs, Instant ce
    ) {
        if (c == null) return 0;
        int pen = 0;
        var prefEq = c.preferredEquipmentIds().get(itemId);
        if (prefEq != null && !prefEq.isEmpty()) {
            boolean hit = units.stream().anyMatch(u -> "EQUIPMENT".equals(u.kind()) && prefEq.contains(u.parentId()));
            if (!hit) pen++;
        }
        var prefSt = c.preferredStaffIds().get(itemId);
        if (prefSt != null && !prefSt.isEmpty()) {
            boolean hit = units.stream().anyMatch(u -> "STAFF".equals(u.kind()) && prefSt.contains(u.parentId()));
            if (!hit) pen++;
        }
        var prefWin = c.preferredWindows().get(itemId);
        if (prefWin != null && !prefWin.isEmpty()) {
            boolean hit = prefWin.stream().anyMatch(w -> !cs.isBefore(w.start()) && !ce.isAfter(w.end()));
            if (!hit) pen++;
        }
        return pen;
    }

    /**
     * Converts half-open free intervals [l, r) into half-open valid start intervals [l + p, r - d - c_b + 1us)
     * so closed single-point starts (l + p == r - d - c_b) are preserved with exact 1us precision!
     */
    private static List<TimeInterval> shiftToValidStartDomain(List<TimeInterval> freeIntervals, int beforeSec, long durSec, int tailSec) {
        var out = new ArrayList<TimeInterval>();
        for (var iv : freeIntervals) {
            Instant lo = iv.start().plusSeconds(beforeSec);
            Instant hi = iv.end().minusSeconds(durSec + tailSec);
            if (!lo.isAfter(hi)) {
                out.add(new TimeInterval(lo, hi.plusNanos(1000L)));
            }
        }
        return normalizeIntervals(out);
    }

    private static final ExactAvailability EXACT_AVAIL = new ExactAvailability();

    private static List<TimeInterval> subtractIntervals(List<TimeInterval> open, List<TimeInterval> busy) {
        if (open == null || open.isEmpty()) return List.of();
        return EXACT_AVAIL.findWindows(open, busy == null ? List.of() : busy, Duration.ofNanos(1000L));
    }

    private static List<TimeInterval> normalizeIntervals(List<TimeInterval> src) {
        if (src == null || src.isEmpty()) return List.of();
        var sorted = new ArrayList<>(src);
        sorted.sort(Comparator.comparing(TimeInterval::start).thenComparing(TimeInterval::end));
        var merged = new ArrayList<TimeInterval>();
        for (var next : sorted) {
            if (merged.isEmpty() || merged.getLast().end().isBefore(next.start())) {
                merged.add(next);
            } else if (next.end().isAfter(merged.getLast().end())) {
                merged.set(merged.size() - 1, new TimeInterval(merged.getLast().start(), next.end()));
            }
        }
        return List.copyOf(merged);
    }

    private static List<TimeInterval> intersectIntervals(List<TimeInterval> a, List<TimeInterval> b) {
        if (a == null || a.isEmpty() || b == null || b.isEmpty()) return List.of();
        var out = new ArrayList<TimeInterval>();
        int i = 0, j = 0;
        while (i < a.size() && j < b.size()) {
            var x = a.get(i);
            var y = b.get(j);
            Instant lo = x.start().isAfter(y.start()) ? x.start() : y.start();
            Instant hi = x.end().isBefore(y.end()) ? x.end() : y.end();
            if (lo.isBefore(hi)) out.add(new TimeInterval(lo, hi));
            if (x.end().isBefore(y.end())) i++; else j++;
        }
        return List.copyOf(out);
    }

    private static void addIfInside(List<TimeInterval> validStarts, Instant pt, Set<Instant> out) {
        if (pt == null) return;
        for (var iv : validStarts) {
            if (!pt.isBefore(iv.start()) && pt.isBefore(iv.end())) {
                out.add(pt);
                return;
            }
        }
    }

    private static Instant findClosestPoint(List<TimeInterval> validStarts, Instant target) {
        Instant best = null;
        long bestDist = Long.MAX_VALUE;
        for (var iv : validStarts) {
            Instant lo = iv.start();
            Instant hi = iv.end().minusNanos(1000L);
            Instant cand;
            if (!target.isBefore(lo) && !target.isAfter(hi)) cand = target;
            else if (target.isBefore(lo)) cand = lo;
            else cand = hi;
            long d = Math.abs(instantToMicros(cand) - instantToMicros(target));
            if (d < bestDist || (d == bestDist && best != null && cand.isBefore(best))) {
                bestDist = d;
                best = cand;
            }
        }
        return best;
    }

    private static String buildVersionSnapshotJson(
        Map<String, Long> incidentVersions, Map<String, Long> resourceVersions,
        Map<String, Long> appointmentVersions, Map<String, Long> taskVersions,
        Map<String, Long> occDayVersions, Map<String, Long> usageSubjectVersions,
        Map<String, Long> stockBalanceVersions, Map<String, Long> quotaBalanceVersions,
        Map<String, Long> consumableVersions, Map<String, Long> quotaDefVersions,
        List<UUID> guardSubjects, Instant guardWinStart, Instant guardWinEnd, String guardDigest
    ) {
        try {
            var m = new LinkedHashMap<String, Object>();
            m.put("proofFormat", 2);
            m.put("incidentVersions", incidentVersions);
            m.put("resourceVersions", resourceVersions);
            m.put("appointmentVersions", appointmentVersions);
            m.put("taskVersions", taskVersions);
            m.put("occupancyDayVersions", occDayVersions);
            m.put("usageSubjectVersions", usageSubjectVersions);
            m.put("stockBalanceVersions", stockBalanceVersions);
            m.put("quotaBalanceVersions", quotaBalanceVersions);
            m.put("consumableVersions", consumableVersions);
            m.put("quotaDefinitionVersions", quotaDefVersions);
            if (guardSubjects != null && guardWinStart != null && guardWinEnd != null && guardDigest != null) {
                var gp = new LinkedHashMap<String, Object>();
                gp.put("windowStart", guardWinStart.toString());
                gp.put("windowEnd", guardWinEnd.toString());
                gp.put("subjectIds", guardSubjects.stream().map(UUID::toString).distinct().sorted().toList());
                gp.put("digest", guardDigest);
                m.put("guardProjection", gp);
            }
            return MAPPER.writeValueAsString(m);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize v2 version snapshot", ex);
        }
    }

    private static <T> List<T> query(JdbcTemplate jdbc, String sql, RowMapper<T> mapper, Object... args) {
        return jdbc.query(con -> {
            PreparedStatement ps = con.prepareStatement(sql);
            for (int i = 0; i < args.length; i++) {
                Object v = args[i];
                if (v instanceof UUID[] arr) ps.setArray(i + 1, con.createArrayOf("uuid", arr));
                else if (v instanceof Instant inst) ps.setObject(i + 1, OffsetDateTime.ofInstant(inst, ZoneOffset.UTC));
                else if (v instanceof LocalDate d) ps.setObject(i + 1, d);
                else ps.setObject(i + 1, v);
            }
            return ps;
        }, mapper);
    }

    static long instantToMicros(Instant i) {
        return i.getEpochSecond() * 1_000_000L + (i.getNano() / 1_000L);
    }

    static Instant microsToInstant(long us) {
        long sec = Math.floorDiv(us, 1_000_000L);
        long rem = Math.floorMod(us, 1_000_000L);
        return Instant.ofEpochSecond(sec, rem * 1_000L);
    }
}
