package com.medslot.infrastructure.waitlist;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.scheduling.AppointmentChangeDiff;
import com.medslot.domain.scheduling.AppointmentChangeDiff.BucketDelta;
import com.medslot.domain.scheduling.AppointmentChangeDiff.BucketKey;
import com.medslot.domain.scheduling.AppointmentChangeDiff.BucketState;
import com.medslot.domain.scheduling.AppointmentChangeDiff.ChangeDiffResult;
import com.medslot.domain.scheduling.AppointmentChangeDiff.SubjectKey;
import com.medslot.domain.scheduling.FiniteOrderModel.ImprovementMode;
import com.medslot.domain.waitlist.WaitlistMatching;
import com.medslot.domain.waitlist.WaitlistMatching.ReleaseOpportunity;
import com.medslot.domain.waitlist.WaitlistMatching.WatermarkedBatch;
import com.medslot.infrastructure.availability.AvailabilityFacts.OccupancyDayKey;
import com.medslot.infrastructure.availability.OrderCandidateFacade.ChoiceBinding;
import com.medslot.infrastructure.availability.OrderCandidateFacade.PatientConstraintInput;
import com.medslot.infrastructure.availability.OrderCandidateFacade.SolveFacadeResult;
import com.medslot.infrastructure.availability.OrderCandidateFacade.VerifiedCandidate;
import com.medslot.infrastructure.availability.OrderCandidateFacade.WaitlistImprovementInput;
import com.medslot.infrastructure.availability.OrderCandidateFacade.WaitlistSolveContext;
import com.medslot.infrastructure.availability.ResourceSearchRequest;
import com.medslot.infrastructure.availability.UnitDayProjectionPipeline;
import com.medslot.infrastructure.booking.AppointmentChangeService;
import com.medslot.infrastructure.booking.AppointmentChangeService.PersistedSnapshot;
import com.medslot.infrastructure.booking.AppointmentChangeService.PersistedSub;
import com.medslot.infrastructure.booking.AppointmentChangeService.PersistedTaskSlot;
import com.medslot.infrastructure.booking.AppointmentChangeService.PersistedUnit;
import com.medslot.infrastructure.booking.CanonicalHoldPlan;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.CanonicalEncoder;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.ErrorCode;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.HoldException;
import com.medslot.infrastructure.booking.HoldEventEnvelope;
import com.medslot.infrastructure.booking.HoldExpiryService;
import com.medslot.infrastructure.booking.WaitlistDeltaSupport;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.CalendarResourceKind;
import com.medslot.infrastructure.identity.ResourceConfiguration.QuotaResourceKind;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import com.medslot.infrastructure.timer.DurableTimer;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Package-private helper encapsulating D-M05-02 r2 CHANGE waitlist baseline freezing, authorized substitution
 * resolution, delta guard + delta quantity offer issuance, independent CHANGE offer expiry, and multi-watermark
 * batch continuation (§6, §8.2-8.5).
 */
final class WaitlistChangeSupport {
    private static final ObjectMapper MAPPER = new ObjectMapper()
        .findAndRegisterModules()
        .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private WaitlistChangeSupport() {}

    /** Frozen baseline for a CHANGE waitlist entry, used for EARLIER/BETTER solver input and registration audit. */
    record FrozenChangeBaseline(
        UUID appointmentId,
        UUID holdId,
        long appointmentVersion,
        UUID orderId,
        long orderRevision,
        Map<UUID, Long> targetTaskVersions,
        Map<UUID, UUID> taskIdByItemId,
        Map<UUID, Instant> oldStartByItem,
        Map<UUID, List<TimeInterval>> oldMovableUnitSpans,
        Map<BucketKey, Long> oldMovableQuantities,
        List<PersistedTaskSlot> oldTargetSlots,
        Instant fixedMaxServiceEnd,
        List<TimeInterval> fixedPatientSpans,
        List<Map<String, Object>> fixedTaskSnapshots,
        int oldSoftPenaltyP0,
        Instant oldMaxServiceEndH0,
        long oldPatientGapUsW0
    ) {}

    /** Loads institution-published explicit directed resource substitutions for an order's exam items (§8.2). */
    static List<ResourceSearchRequest.Substitution> loadAuthorizedSubstitutions(
        JdbcTemplate jdbc, UUID tenantId, UUID orderId, long orderRevision
    ) {
        var out = new ArrayList<ResourceSearchRequest.Substitution>();
        var rows = jdbc.query("""
            SELECT s.payload->'resourcePolicy'->'substitutions'
            FROM exam_order_rule_binding b
            JOIN exam_rule_snapshot s ON (s.tenant_id, s.id) = (b.tenant_id, b.rule_ref)
            WHERE b.tenant_id = ? AND b.order_id = ? AND b.revision = ?
            ORDER BY b.item_id
            """, (rs, n) -> rs.getString(1), tenantId, orderId, orderRevision);
        for (String subJson : rows) {
            if (subJson == null || "null".equals(subJson) || subJson.isBlank()) continue;
            try {
                JsonNode arr = MAPPER.readTree(subJson);
                if (!arr.isArray()) continue;
                for (JsonNode n : arr) {
                    String comboStr = n.has("combinationId") ? n.path("combinationId").asText()
                        : n.path("combination_id").asText("");
                    String kind = n.has("resourceKind") ? n.path("resourceKind").asText()
                        : n.path("resource_kind").asText("");
                    String src = n.has("sourceId") ? n.path("sourceId").asText()
                        : (n.has("sourceResourceId") ? n.path("sourceResourceId").asText()
                        : n.path("source_resource_id").asText(""));
                    String tgt = n.has("targetId") ? n.path("targetId").asText()
                        : (n.has("targetResourceId") ? n.path("targetResourceId").asText()
                        : n.path("target_resource_id").asText(""));
                    if (!comboStr.isBlank() && !kind.isBlank() && !src.isBlank() && !tgt.isBlank()) {
                        out.add(new ResourceSearchRequest.Substitution(
                            UUID.fromString(comboStr), CalendarResourceKind.valueOf(kind), UUID.fromString(src), UUID.fromString(tgt)));
                    }
                }
            } catch (Exception ignored) {}
        }
        return List.copyOf(out);
    }

    /**
     * Loads and computes the frozen baseline for an existing appointment's movable tasks M and fixed tasks F.
     * Computes exact old P0, H0, W0 using the identical scoring function as the solver (§8.4).
     */
    static FrozenChangeBaseline loadChangeBaseline(
        JdbcTemplate jdbc, UUID tenantId, UUID appointmentId, Set<UUID> targetItemIds,
        PatientConstraintInput preferenceConstraints
    ) {
        var apptRows = jdbc.query("""
            SELECT hold_id, patient_id, order_id, order_revision, status, version
            FROM appointment
            WHERE tenant_id = ? AND id = ?
            """, (rs, n) -> new Object[]{
                rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class), rs.getLong(4),
                rs.getString(5), rs.getLong(6)
            }, tenantId, appointmentId);
        if (apptRows.isEmpty()) throw new IdentityService.NotFound();
        var aRow = apptRows.getFirst();
        UUID holdId = (UUID) aRow[0];
        UUID orderId = (UUID) aRow[2];
        long orderRev = (Long) aRow[3];
        long apptVer = (Long) aRow[5];

        record RawTask(UUID taskId, UUID itemId, String status, long version, String recoveryStatus,
                       Instant serviceStart, Instant serviceEnd, Instant patStart, Instant patEnd) {}
        var allTasks = jdbc.query("""
            SELECT t.id, t.item_id, t.status, t.version, t.recovery_status,
                   hi.service_start, hi.service_end, lower(hi.patient_span), upper(hi.patient_span)
            FROM exam_task t
            JOIN hold_item hi ON (hi.tenant_id, hi.hold_id, hi.item_id) = (t.tenant_id, t.hold_id, t.item_id)
            WHERE t.tenant_id = ? AND t.appointment_id = ?
            ORDER BY t.item_id
            """, (rs, n) -> new RawTask(
                rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getString(3), rs.getLong(4), rs.getString(5),
                rs.getObject(6, OffsetDateTime.class).toInstant(),
                rs.getObject(7, OffsetDateTime.class).toInstant(),
                rs.getObject(8, OffsetDateTime.class).toInstant(),
                rs.getObject(9, OffsetDateTime.class).toInstant()
            ), tenantId, appointmentId);

        var targetTaskVersions = new LinkedHashMap<UUID, Long>();
        var taskIdByItemId = new LinkedHashMap<UUID, UUID>();
        var oldStartByItem = new LinkedHashMap<UUID, Instant>();
        var oldMovableUnitSpans = new LinkedHashMap<UUID, List<TimeInterval>>();
        var oldTargetSlots = new ArrayList<PersistedTaskSlot>();
        var fixedPatientSpans = new ArrayList<TimeInterval>();
        var fixedTaskSnapshots = new ArrayList<Map<String, Object>>();
        Instant fixedMaxEnd = null;
        Instant allMaxEnd = null;
        var allComparablePatientSpans = new ArrayList<TimeInterval>();
        int oldP0 = 0;

        // Load rule refs for order items
        var ruleRefByItem = new HashMap<UUID, Object[]>();
        jdbc.query("""
            SELECT b.item_id, b.rule_ref, s.digest
            FROM exam_order_rule_binding b
            JOIN exam_rule_snapshot s ON (s.tenant_id, s.id) = (b.tenant_id, b.rule_ref)
            WHERE b.tenant_id = ? AND b.order_id = ? AND b.revision = ?
            """, (java.sql.ResultSet rs) -> {
                ruleRefByItem.put(rs.getObject(1, UUID.class), new Object[]{rs.getObject(2, UUID.class), rs.getString(3)});
            }, tenantId, orderId, orderRev);

        for (RawTask t : allTasks) {
            if ("CANCELLED".equals(t.status())) continue;
            if (allMaxEnd == null || t.serviceEnd().isAfter(allMaxEnd)) allMaxEnd = t.serviceEnd();
            allComparablePatientSpans.add(new TimeInterval(t.patStart(), t.patEnd()));

            if (targetItemIds.contains(t.itemId())) {
                if (!"SCHEDULED".equals(t.status()) || !"NONE".equals(t.recoveryStatus())) {
                    throw new HoldException(ErrorCode.INVALID_STATE, "target task is not movable: " + t.taskId());
                }
                targetTaskVersions.put(t.taskId(), t.version());
                taskIdByItemId.put(t.itemId(), t.taskId());
                oldStartByItem.put(t.itemId(), t.serviceStart());

                var units = new ArrayList<PersistedUnit>();
                var staffIds = new LinkedHashSet<UUID>();
                var equipIds = new LinkedHashSet<UUID>();
                jdbc.query("""
                    SELECT resource_kind, parent_id, unit_id, lower(span), upper(span)
                    FROM resource_allocation
                    WHERE tenant_id = ? AND hold_id = ? AND item_id = ? AND active
                    ORDER BY resource_kind, parent_id, unit_id
                    """, (java.sql.ResultSet rs) -> {
                        String rk = rs.getString(1);
                        UUID pid = rs.getObject(2, UUID.class);
                        UUID uid = rs.getObject(3, UUID.class);
                        Instant s = rs.getObject(4, OffsetDateTime.class).toInstant();
                        Instant e = rs.getObject(5, OffsetDateTime.class).toInstant();
                        units.add(new PersistedUnit(rk, pid, uid,
                            CanonicalHoldPlan.toEpochMicros(s), CanonicalHoldPlan.toEpochMicros(e)));
                        oldMovableUnitSpans.computeIfAbsent(uid, k -> new ArrayList<>()).add(new TimeInterval(s, e));
                        if ("STAFF".equals(rk)) staffIds.add(pid);
                        else if ("EQUIPMENT".equals(rk)) equipIds.add(pid);
                    }, tenantId, holdId, t.itemId());

                Object[] rr = ruleRefByItem.get(t.itemId());
                oldTargetSlots.add(new PersistedTaskSlot(
                    t.taskId(), t.itemId(),
                    rr == null ? null : (UUID) rr[0],
                    rr == null ? "" : (String) rr[1],
                    null, t.version(),
                    CanonicalHoldPlan.toEpochMicros(t.serviceStart()), CanonicalHoldPlan.toEpochMicros(t.serviceEnd()),
                    CanonicalHoldPlan.toEpochMicros(t.patStart()), CanonicalHoldPlan.toEpochMicros(t.patEnd()),
                    units, List.of(), List.of(), List.of()));

                if (preferenceConstraints != null) {
                    oldP0 += computeSoftPenaltyForSlot(t.itemId(), staffIds, equipIds, t.serviceStart(), t.serviceEnd(), preferenceConstraints);
                }
            } else {
                if (fixedMaxEnd == null || t.serviceEnd().isAfter(fixedMaxEnd)) fixedMaxEnd = t.serviceEnd();
                fixedPatientSpans.add(new TimeInterval(t.patStart(), t.patEnd()));
                var fm = new LinkedHashMap<String, Object>();
                fm.put("taskId", t.taskId().toString());
                fm.put("itemId", t.itemId().toString());
                fm.put("status", t.status());
                fm.put("version", t.version());
                fm.put("serviceStart", t.serviceStart().toString());
                fm.put("serviceEnd", t.serviceEnd().toString());
                fm.put("patientStart", t.patStart().toString());
                fm.put("patientEnd", t.patEnd().toString());
                fixedTaskSnapshots.add(fm);
            }
        }
        if (targetTaskVersions.size() != targetItemIds.size()) {
            throw new IllegalArgumentException("targetItemIds must match movable SCHEDULED tasks of the appointment");
        }

        // Collect dual-null old quantities o_b for movable items
        var oldQty = new LinkedHashMap<BucketKey, Long>();
        jdbc.query("""
            SELECT item_id, consumable_id, quantity FROM stock_reservation
            WHERE tenant_id = ? AND hold_id = ? AND released_at IS NULL AND consumed_at IS NULL
            """, (java.sql.ResultSet rs) -> {
                if (targetItemIds.contains(rs.getObject(1, UUID.class))) {
                    oldQty.merge(new BucketKey("STOCK", rs.getObject(2, UUID.class)), rs.getLong(3), Math::addExact);
                }
            }, tenantId, holdId);
        jdbc.query("""
            SELECT item_id, bucket_id, quantity FROM quota_reservation
            WHERE tenant_id = ? AND hold_id = ? AND released_at IS NULL AND consumed_at IS NULL
            """, (java.sql.ResultSet rs) -> {
                if (targetItemIds.contains(rs.getObject(1, UUID.class))) {
                    oldQty.merge(new BucketKey("QUOTA", rs.getObject(2, UUID.class)), rs.getLong(3), Math::addExact);
                }
            }, tenantId, holdId);

        // Compute exact old W0 across all comparable tasks (movable + fixed)
        allComparablePatientSpans.sort(Comparator.comparing(TimeInterval::start).thenComparing(TimeInterval::end));
        long oldW0 = 0L;
        for (int i = 0; i + 1 < allComparablePatientSpans.size(); i++) {
            long gapUs = CanonicalHoldPlan.toEpochMicros(allComparablePatientSpans.get(i + 1).start())
                - CanonicalHoldPlan.toEpochMicros(allComparablePatientSpans.get(i).end());
            if (gapUs > 0L) oldW0 = Math.addExact(oldW0, gapUs);
        }

        return new FrozenChangeBaseline(
            appointmentId, holdId, apptVer, orderId, orderRev,
            targetTaskVersions, taskIdByItemId, oldStartByItem, oldMovableUnitSpans, oldQty, oldTargetSlots,
            fixedMaxEnd, fixedPatientSpans, fixedTaskSnapshots,
            oldP0, allMaxEnd == null ? Instant.EPOCH : allMaxEnd, oldW0);
    }

    static int computeSoftPenaltyForSlot(
        UUID itemId, Set<UUID> staffIds, Set<UUID> equipIds,
        Instant sStart, Instant sEnd, PatientConstraintInput c
    ) {
        int p = 0;
        Set<UUID> prefStaff = c.preferredStaffIds().get(itemId);
        if (prefStaff != null && !prefStaff.isEmpty() && Collections.disjoint(staffIds, prefStaff)) p++;
        Set<UUID> prefEquip = c.preferredEquipmentIds().get(itemId);
        if (prefEquip != null && !prefEquip.isEmpty() && Collections.disjoint(equipIds, prefEquip)) p++;
        List<TimeInterval> prefWin = c.preferredWindows().get(itemId);
        if (prefWin != null && !prefWin.isEmpty()) {
            boolean inside = false;
            for (TimeInterval w : prefWin) {
                if (!sStart.isBefore(w.start()) && !sEnd.isAfter(w.end())) { inside = true; break; }
            }
            if (!inside) p++;
        }
        return p;
    }

    static WaitlistSolveContext buildChangeSolveContext(
        ReleaseOpportunity opp, FrozenChangeBaseline baseline, ImprovementMode mode
    ) {
        WaitlistImprovementInput imp = mode == ImprovementMode.EARLIER
            ? new WaitlistImprovementInput(ImprovementMode.EARLIER, baseline.oldStartByItem(), 0, Instant.EPOCH, 0L, null, List.of())
            : new WaitlistImprovementInput(ImprovementMode.BETTER, Map.of(),
                baseline.oldSoftPenaltyP0(), baseline.oldMaxServiceEndH0(), baseline.oldPatientGapUsW0(),
                baseline.fixedMaxServiceEnd(), baseline.fixedPatientSpans());
        return new WaitlistSolveContext(opp, baseline.oldMovableUnitSpans(), baseline.oldMovableQuantities(), imp);
    }

    /**
     * Issues a CHANGE waitlist offer in a single short root transaction (§6.2, §8.3, §8.4):
     * - Writes ONLY positive delta intervals A_u (PATIENT + UNIT) into booking_span_guard (GiST 23P01 enforced!).
     * - Writes ONLY positive delta quantities a_b into waitlist_delta_stock/quota_reservation and updates B <- B + a_b.
     * - Persists immutable appointment_change(purpose='WAITLIST') + waitlist_offer(offer_mode='CHANGE') + DurableTimer.
     * - Advances occupancy_day_version (RETURNING version), computes outer offer_digest over inner plan_digest + real
     *   post-issue versions (no circular hashing!), and completes waitlist_work with live lease_until > clock_timestamp().
     */
    static UUID commitChangeOfferInShortTx(
        JdbcTemplate jdbc, TransactionalOutbox outbox, DurableTimer timer,
        UUID tenantId, UUID workId, long workFence, UUID chainId,
        UUID entryId, long entryVersion, UUID principalId, UUID patientId,
        FrozenChangeBaseline baseline, SolveFacadeResult solved, VerifiedCandidate bestPlan,
        UUID offerId, UUID changeId, Instant offerExpiresAt, Instant planExpiresAt,
        int scannedSoFar, String constraintsJson, WaitlistService.WaitlistFaultHook hook
    ) {
        Instant now = CanonicalHoldPlan.truncateToMicros(
            jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
        var nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

        // 1. Check 2-active-hold/offer cap for patient
        Integer activeHolds = jdbc.queryForObject(
            "SELECT count(*) FROM booking_hold WHERE tenant_id=? AND patient_id=? AND state='HELD'",
            Integer.class, tenantId, patientId);
        int activeChangeOffers = WaitlistDeltaSupport.countActiveChangeOffersForPatient(jdbc, tenantId, patientId);
        if ((activeHolds == null ? 0 : activeHolds) + activeChangeOffers >= WaitlistService.MAX_ACTIVE_HOLDS_PER_PATIENT) {
            throw new HoldException(ErrorCode.LIMIT_EXCEEDED, "patient active hold/offer limit reached");
        }

        // 2. Lock appointment & verify version/status and no cycle in waitlist_chain_appointment
        var apptRows = jdbc.query("""
            SELECT status, version FROM appointment WHERE tenant_id=? AND id=? FOR UPDATE
            """, (rs, n) -> new Object[]{rs.getString(1), rs.getLong(2)}, tenantId, baseline.appointmentId());
        if (apptRows.isEmpty() || !"CONFIRMED".equals(apptRows.getFirst()[0])
            && !"CHECKED_IN".equals(apptRows.getFirst()[0]) && !"IN_PROGRESS".equals(apptRows.getFirst()[0])) {
            throw new HoldException(ErrorCode.INVALID_STATE, "source appointment is terminal");
        }
        if (((Long) apptRows.getFirst()[1]) != baseline.appointmentVersion()) {
            throw new HoldException(ErrorCode.STALE, "source appointment version changed");
        }
        Integer alreadyInChain = jdbc.queryForObject(
            "SELECT count(*) FROM waitlist_chain_appointment WHERE tenant_id=? AND chain_id=? AND appointment_id=?",
            Integer.class, tenantId, chainId, baseline.appointmentId());
        if (alreadyInChain != null && alreadyInChain > 0) {
            throw new HoldException(ErrorCode.CONFLICT, "appointment already adjusted in this chain");
        }

        // 3. Build oldSpans, newSpans, newSlots, newQty
        var oldSpans = new LinkedHashMap<SubjectKey, List<TimeInterval>>();
        for (var os : baseline.oldTargetSlots()) {
            oldSpans.computeIfAbsent(new SubjectKey("PATIENT", patientId), k -> new ArrayList<>())
                .add(new TimeInterval(CanonicalHoldPlan.fromEpochMicros(os.patientStartMicros()),
                    CanonicalHoldPlan.fromEpochMicros(os.patientEndMicros())));
            for (var u : os.units()) {
                oldSpans.computeIfAbsent(new SubjectKey("UNIT", u.unitId()), k -> new ArrayList<>())
                    .add(new TimeInterval(CanonicalHoldPlan.fromEpochMicros(u.startMicros()),
                        CanonicalHoldPlan.fromEpochMicros(u.endMicros())));
            }
        }

        var newSpans = new LinkedHashMap<SubjectKey, List<TimeInterval>>();
        var newSlots = new ArrayList<PersistedTaskSlot>();
        var newQty = new LinkedHashMap<BucketKey, Long>();
        var affectedTaskIds = new ArrayList<UUID>();

        for (var os : baseline.oldTargetSlots()) {
            UUID itemId = os.itemId();
            ChoiceBinding b = bestPlan.bindingsByItem().get(itemId);
            if (b == null) throw new HoldException(ErrorCode.CONFLICT, "missing binding for movable item " + itemId);
            affectedTaskIds.add(os.taskId());

            var pUnits = new ArrayList<PersistedUnit>();
            for (var u : b.units()) {
                Instant[] iv = b.unitIntervals().get(u.unitId());
                pUnits.add(new PersistedUnit(u.resourceKind(), u.resourceId(), u.unitId(),
                    CanonicalHoldPlan.toEpochMicros(iv[0]), CanonicalHoldPlan.toEpochMicros(iv[1])));
                newSpans.computeIfAbsent(new SubjectKey("UNIT", u.unitId()), k -> new ArrayList<>())
                    .add(new TimeInterval(iv[0], iv[1]));
            }
            newSpans.computeIfAbsent(new SubjectKey("PATIENT", patientId), k -> new ArrayList<>())
                .add(new TimeInterval(b.patientStart(), b.patientEnd()));

            var pSubs = b.substitutions().stream()
                .map(s -> new PersistedSub(b.combinationId(), s.resourceKind(), s.sourceId(), s.targetId()))
                .toList();
            newSlots.add(new PersistedTaskSlot(
                os.taskId(), itemId, b.ruleRef(), b.ruleDigest(), b.combinationId(), os.oldTaskVersion(),
                CanonicalHoldPlan.toEpochMicros(b.serviceStart()), CanonicalHoldPlan.toEpochMicros(b.serviceEnd()),
                CanonicalHoldPlan.toEpochMicros(b.patientStart()), CanonicalHoldPlan.toEpochMicros(b.patientEnd()),
                pUnits, pSubs, b.resourceVersions(), b.quotaExpectations()));

            var rule = solved.snapshot().rulesByItem().get(itemId);
            if (rule != null) {
                var stockByCons = new HashMap<UUID, Long>();
                for (var cn : rule.consumableNeeds()) {
                    newQty.merge(new BucketKey("STOCK", cn.consumableId()), (long) cn.quantity(), Math::addExact);
                    stockByCons.put(cn.consumableId(), (long) cn.quantity());
                }
                for (var qe : b.quotaExpectations()) {
                    long qNeed = 1L;
                    var qbMeta = solved.facts().quotaBalances().stream()
                        .filter(qb -> qb.bucketId().equals(qe.id())).findFirst().orElse(null);
                    if (qbMeta != null && qbMeta.kind() == QuotaResourceKind.CONSUMABLE) {
                        qNeed = stockByCons.getOrDefault(qbMeta.parentId(), 1L);
                    }
                    newQty.merge(new BucketKey("QUOTA", qe.id()), qNeed, Math::addExact);
                }
            }
        }

        // 4. Compute exact AppointmentChangeDiff (A_u, L_u, K_u, a_b, l_b)
        var allBuckets = new TreeSet<BucketKey>();
        allBuckets.addAll(baseline.oldMovableQuantities().keySet());
        allBuckets.addAll(newQty.keySet());
        var bucketStates = loadBucketStatesInTx(jdbc, tenantId, allBuckets);
        ChangeDiffResult diff = AppointmentChangeDiff.compute(oldSpans, newSpans, bucketStates,
            baseline.oldMovableQuantities(), newQty);
        if (!diff.allBucketsFeasible()) {
            throw new HoldException(ErrorCode.CONFLICT, "insufficient stock/quota balance for CHANGE delta");
        }

        // 5. Persist immutable appointment_change(purpose='WAITLIST')
        String oldJson = toJson(new PersistedSnapshot(baseline.oldTargetSlots()));
        String newJson = toJson(new PersistedSnapshot(newSlots));
        String reason = "WAITLIST_CHANGE_OFFER";
        String innerPlanDigest = AppointmentChangeService.computeChangePlanDigest(
            tenantId, principalId, patientId, baseline.appointmentId(), baseline.holdId(),
            AppointmentChangeService.OP_RESCHEDULE, changeId, baseline.appointmentVersion(),
            affectedTaskIds, reason, planExpiresAt, oldJson, newJson);

        jdbc.update("""
            INSERT INTO appointment_change(
                tenant_id, id, principal_id, patient_id, appointment_id, hold_id,
                action, group_id, rank, expected_version, format_version,
                old_snapshot, new_snapshot, constraints, affected_task_ids,
                reason, plan_digest, created_at, expires_at, state,
                purpose, waitlist_entry_id, waitlist_offer_id
            ) VALUES (?,?,?,?,?,?,'RESCHEDULE',?,1,?,1,?::jsonb,?::jsonb,?::jsonb,?::jsonb,?,?,?,?, 'VERIFIED', 'WAITLIST', ?, ?)
            """, tenantId, changeId, principalId, patientId, baseline.appointmentId(), baseline.holdId(),
            UUID.randomUUID(), baseline.appointmentVersion(),
            oldJson, newJson, constraintsJson, toJson(affectedTaskIds.stream().map(UUID::toString).toList()),
            reason, innerPlanDigest, nowOdt, OffsetDateTime.ofInstant(planExpiresAt, ZoneOffset.UTC),
            entryId, offerId);
        hook.onStage(WaitlistService.WaitlistFaultPoint.MATCH_AFTER_PLAN_INSERT);

        // 6. Insert waitlist_offer(offer_mode='CHANGE') first (so FK from booking_span_guard & delta tables is valid!),
        //    then update offer_digest & delta_snapshot after real RETURNING versions are obtained!
        //    (Using placeholder sha256 then updating within the SAME transaction before commit -> externally atomic!)
        String tempDigest = CanonicalHoldPlan.sha256Hex("PENDING:" + offerId);
        jdbc.update("""
            INSERT INTO waitlist_offer(
                tenant_id, id, entry_id, entry_version, work_id, chain_id,
                plan_id, plan_digest, hold_id, created_at, expires_at, state, version,
                offer_mode, change_id, offer_digest, delta_snapshot
            ) VALUES (?,?,?,?,?,?,NULL,?,NULL,?,?,'PENDING',1,'CHANGE',?,?, '{}'::jsonb)
            """, tenantId, offerId, entryId, entryVersion, workId, chainId,
            innerPlanDigest, nowOdt, OffsetDateTime.ofInstant(offerExpiresAt, ZoneOffset.UTC),
            changeId, tempDigest);

        // 7. Insert ONLY positive delta spans A_u into booking_span_guard (GiST 23P01 cross-source protection!)
        var affectedOccDays = new TreeSet<>(OccupancyDayKey.ORDER);
        var deltaSpansPayload = new ArrayList<Map<String, Object>>();
        for (var se : diff.bySubject().entrySet()) {
            SubjectKey sk = se.getKey();
            List<TimeInterval> added = se.getValue().added();
            for (int frag = 0; frag < added.size(); frag++) {
                TimeInterval iv = added.get(frag);
                jdbc.update("""
                    INSERT INTO booking_span_guard(
                        tenant_id, source_kind, subject_kind, subject_id, span, offer_id, fragment_seq
                    ) VALUES (?, 'WAITLIST_DELTA', ?, ?, tstzrange(?, ?, '[)'), ?, ?)
                    """, tenantId, sk.kind(), sk.subjectId(),
                    OffsetDateTime.ofInstant(iv.start(), ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(iv.end(), ZoneOffset.UTC),
                    offerId, frag);
                for (LocalDate d : CanonicalHoldPlan.utcDaysCovered(iv.start(), iv.end())) {
                    affectedOccDays.add(new OccupancyDayKey(sk.kind(), sk.subjectId(), d));
                }
                deltaSpansPayload.add(Map.of(
                    "subjectKind", sk.kind(), "subjectId", sk.subjectId().toString(),
                    "start", iv.start().toString(), "end", iv.end().toString()));
            }
        }
        hook.onStage(WaitlistService.WaitlistFaultPoint.MATCH_AFTER_HOLD_CREATE);

        // 8. Reserve ONLY positive delta quantities a_b = max(0, n_b - o_b): B <- B + a_b (conditional update!)
        var stockPostVers = new TreeMap<String, Long>();
        var quotaPostVers = new TreeMap<String, Long>();
        var deltaQtysPayload = new ArrayList<Map<String, Object>>();
        for (var be : diff.byBucket().entrySet()) {
            BucketKey bk = be.getKey();
            long addQty = Math.max(0L, be.getValue().delta());
            if (addQty <= 0L) continue;
            if ("STOCK".equals(bk.kind())) {
                var vers = jdbc.query("""
                    UPDATE stock_balance
                    SET reserved = reserved + ?, version = version + 1
                    WHERE tenant_id = ? AND consumable_id = ?
                      AND reserved + consumed + ? <= (SELECT initial_quantity FROM consumable_resource WHERE tenant_id=? AND id=?)
                    RETURNING version
                    """, (rs, n) -> rs.getLong(1), addQty, tenantId, bk.bucketId(), addQty, tenantId, bk.bucketId());
                if (vers.size() != 1) throw new HoldException(ErrorCode.INSUFFICIENT_STOCK, "delta stock reserve failed for " + bk.bucketId());
                stockPostVers.put(bk.bucketId().toString(), vers.getFirst());
                jdbc.update("""
                    INSERT INTO waitlist_delta_stock_reservation(tenant_id, offer_id, consumable_id, quantity)
                    VALUES (?,?,?,?)
                    """, tenantId, offerId, bk.bucketId(), addQty);
            } else {
                var vers = jdbc.query("""
                    UPDATE quota_balance
                    SET general_held = general_held + ?, version = version + 1
                    WHERE tenant_id = ? AND bucket_id = ?
                      AND general_held + general_used + ? <= (SELECT general_capacity FROM resource_quota_bucket WHERE tenant_id=? AND id=?)
                    RETURNING version
                    """, (rs, n) -> rs.getLong(1), addQty, tenantId, bk.bucketId(), addQty, tenantId, bk.bucketId());
                if (vers.size() != 1) throw new HoldException(ErrorCode.INSUFFICIENT_QUOTA, "delta quota reserve failed for " + bk.bucketId());
                quotaPostVers.put(bk.bucketId().toString(), vers.getFirst());
                jdbc.update("""
                    INSERT INTO waitlist_delta_quota_reservation(tenant_id, offer_id, bucket_id, quantity)
                    VALUES (?,?,?,?)
                    """, tenantId, offerId, bk.bucketId(), addQty);
            }
            deltaQtysPayload.add(Map.of("kind", bk.kind(), "bucketId", bk.bucketId().toString(), "quantity", addQty));
        }

        // 9. Advance occupancy_day_version (RETURNING real version!) and emit UnitDayPlanChanged
        var occPostVers = new TreeMap<String, Long>();
        var unitDayChanges = new ArrayList<UnitDayProjectionPipeline.DayVersionChange>();
        for (OccupancyDayKey dk : affectedOccDays) {
            Long newVer = jdbc.queryForObject("""
                INSERT INTO occupancy_day_version(tenant_id, subject_kind, subject_id, utc_day, version)
                VALUES (?, ?, ?, ?, 1)
                ON CONFLICT (tenant_id, subject_kind, subject_id, utc_day)
                DO UPDATE SET version = occupancy_day_version.version + 1
                RETURNING version
                """, Long.class, tenantId, dk.subjectKind(), dk.subjectId(), dk.utcDay());
            occPostVers.put(dk.subjectKind() + ":" + dk.subjectId() + ":" + dk.utcDay(), newVer);
            if ("UNIT".equals(dk.subjectKind()) && newVer != null) {
                unitDayChanges.add(new UnitDayProjectionPipeline.DayVersionChange(dk.subjectId(), dk.utcDay(), newVer));
            }
        }
        UnitDayProjectionPipeline.appendUnitDayChangedEvents(outbox, tenantId, "WAITLIST_OFFER", offerId, 1L, unitDayChanges, now);

        // 10. Compute outer offer_digest binding inner plan_digest + real RETURNING post-issue versions (§8.4)
        var enc = new CanonicalEncoder("wl-change-offer-v1")
            .field("tenant", tenantId.toString()).field("patient", patientId.toString())
            .field("entry", entryId.toString()).field("entryVer", String.valueOf(entryVersion))
            .field("offer", offerId.toString()).field("change", changeId.toString())
            .field("innerDigest", innerPlanDigest)
            .field("expiresAt", offerExpiresAt.toString());
        for (var se : stockPostVers.entrySet()) enc.field("s:" + se.getKey(), String.valueOf(se.getValue()));
        for (var qe : quotaPostVers.entrySet()) enc.field("q:" + qe.getKey(), String.valueOf(qe.getValue()));
        for (var oe : occPostVers.entrySet()) enc.field("o:" + oe.getKey(), String.valueOf(oe.getValue()));
        String outerOfferDigest = enc.sha256Hex();

        var deltaSnapMap = new LinkedHashMap<String, Object>();
        deltaSnapMap.put("addedSpans", deltaSpansPayload);
        deltaSnapMap.put("addedQuantities", deltaQtysPayload);
        deltaSnapMap.put("postStockVersions", stockPostVers);
        deltaSnapMap.put("postQuotaVersions", quotaPostVers);
        deltaSnapMap.put("postOccupancyVersions", occPostVers);

        jdbc.update("""
            UPDATE waitlist_offer
            SET offer_digest = ?, delta_snapshot = ?::jsonb
            WHERE tenant_id = ? AND id = ?
            """, outerOfferDigest, toJson(deltaSnapMap), tenantId, offerId);
        hook.onStage(WaitlistService.WaitlistFaultPoint.MATCH_AFTER_OFFER_INSERT);

        // 11. Schedule independent DurableTimer for CHANGE offer expiry (NEVER touches original confirmed Hold!)
        timer.create(tenantId.toString(),
            "waitlist-change-offer-expiry:" + offerId + ":v1",
            offerExpiresAt,
            HoldEventEnvelope.waitlistChangeOfferExpiryDueEventId(tenantId, offerId, 1L),
            HoldEventEnvelope.waitlistChangeOfferExpiryDue(tenantId, offerId, 1L, offerExpiresAt));

        // 12. Transition entry WAITING -> INVITED, update chain, complete work with LIVE lease_until > clock_timestamp()
        jdbc.update("""
            UPDATE waitlist_entry
            SET state = 'INVITED', version = version + 1, last_match_reason = 'CHANGE_OFFER_ISSUED', last_checked_at = ?
            WHERE tenant_id = ? AND id = ? AND state = 'WAITING' AND version = ?
            """, nowOdt, tenantId, entryId, entryVersion);

        jdbc.update("""
            UPDATE waitlist_chain
            SET total_offers_created = total_offers_created + 1,
                total_entries_checked = total_entries_checked + ?
            WHERE tenant_id = ? AND chain_id = ?
            """, scannedSoFar, tenantId, chainId);

        int workUpd = jdbc.update("""
            UPDATE waitlist_work
            SET state = 'COMPLETED', result_offer_id = ?, stop_reason = 'CHANGE_OFFER_CREATED', updated_at = clock_timestamp()
            WHERE tenant_id = ? AND id = ? AND state = 'RUNNING' AND fence = ? AND lease_until > clock_timestamp()
            """, offerId, tenantId, workId, workFence);
        if (workUpd != 1) {
            throw new HoldException(ErrorCode.STALE, "fence lost or lease expired before completing waitlist_work");
        }
        hook.onStage(WaitlistService.WaitlistFaultPoint.MATCH_AFTER_WORK_COMPLETE);

        outbox.append(tenantId.toString(),
            HoldEventEnvelope.waitlistOfferCreatedEventId(tenantId, offerId),
            HoldEventEnvelope.waitlistOfferCreated(tenantId, offerId, entryId, chainId, null, offerExpiresAt));

        return offerId;
    }

    /**
     * Independent CHANGE offer expiry kernel inside tenant root lock (§6.3, §8.4).
     * Never touches the original confirmed booking_hold!
     */
    static HoldExpiryService.ReleaseOutcome expireChangeOfferInTx(
        JdbcTemplate jdbc, TransactionalOutbox outbox, UUID tenantId, UUID offerId, Long expectedVersion
    ) {
        var rows = jdbc.query("""
            SELECT o.entry_id, o.work_id, o.chain_id, o.change_id, o.state, o.version, o.expires_at,
                   e.state AS entry_state, e.version AS entry_version
            FROM waitlist_offer o
            JOIN waitlist_entry e ON (e.tenant_id, e.id) = (o.tenant_id, o.entry_id)
            WHERE o.tenant_id = ? AND o.id = ? AND o.offer_mode = 'CHANGE'
            FOR UPDATE OF o, e
            """, (rs, n) -> new Object[]{
                rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class), rs.getObject(4, UUID.class),
                rs.getString(5), rs.getLong(6),
                rs.getObject(7, OffsetDateTime.class).toInstant(),
                rs.getString(8), rs.getLong(9)
            }, tenantId, offerId);
        if (rows.isEmpty()) return HoldExpiryService.ReleaseOutcome.NOOP;
        var r = rows.getFirst();
        String state = (String) r[4];
        long ver = (Long) r[5];
        if (!"PENDING".equals(state)) return HoldExpiryService.ReleaseOutcome.NOOP;
        if (expectedVersion != null && ver != expectedVersion) return HoldExpiryService.ReleaseOutcome.NOOP;

        Instant now = CanonicalHoldPlan.truncateToMicros(
            jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
        Instant expiresAt = (Instant) r[6];
        if (now.isBefore(expiresAt)) return HoldExpiryService.ReleaseOutcome.NOT_DUE;

        var nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        UUID entryId = (UUID) r[0];
        UUID workId = (UUID) r[1];
        UUID chainId = (UUID) r[2];
        UUID changeId = (UUID) r[3];

        var relSummary = WaitlistDeltaSupport.releaseSingleChangeOfferDeltaInTx(jdbc, outbox, tenantId, offerId, now);
        if (changeId != null) {
            jdbc.update("UPDATE appointment_change SET state='REVOKED', revoked_at=? WHERE tenant_id=? AND id=? AND state='VERIFIED'",
                nowOdt, tenantId, changeId);
        }
        long nextOfferVer = ver + 1;
        jdbc.update("""
            UPDATE waitlist_offer
            SET state = 'EXPIRED', version = ?, terminal_at = ?, terminal_reason = 'OFFER_EXPIRED'
            WHERE tenant_id = ? AND id = ? AND state = 'PENDING' AND version = ?
            """, nextOfferVer, nowOdt, tenantId, offerId, ver);

        // Re-queue entry to tail WAITING if still INVITED
        if ("INVITED".equals(r[7])) {
            Long newSeq = jdbc.queryForObject("""
                INSERT INTO waitlist_tenant_seq(tenant_id, last_seq) VALUES (?, 1)
                ON CONFLICT (tenant_id) DO UPDATE SET last_seq = waitlist_tenant_seq.last_seq + 1
                RETURNING last_seq
                """, Long.class, tenantId);
            jdbc.update("""
                UPDATE waitlist_entry
                SET state = 'WAITING', queue_seq = ?, version = version + 1,
                    last_match_reason = 'OFFER_EXPIRED_REQUEUED', last_checked_at = ?
                WHERE tenant_id = ? AND id = ? AND state = 'INVITED'
                """, newSeq, nowOdt, tenantId, entryId);
        }

        outbox.append(tenantId.toString(),
            HoldEventEnvelope.waitlistOfferTerminalEventId(tenantId, offerId, nextOfferVer),
            HoldEventEnvelope.waitlistOfferTerminal(tenantId, offerId, entryId, chainId,
                nextOfferVer, "EXPIRED", "OFFER_EXPIRED", now));

        enqueueContinuationInTx(jdbc, tenantId, chainId, workId, offerId, nextOfferVer,
            false, 0L, relSummary.releasedOpportunity().unitSpans(), Map.of(),
            relSummary.releasedOpportunity().quantities(), Map.of(), nowOdt);

        return HoldExpiryService.ReleaseOutcome.RELEASED;
    }

    /**
     * Unified same-transaction continuation kernel (§5.2, §8.5):
     * - If accepted: computes watermarked remainder batches (R \ A) plus newly released L / l (with fresh watermark),
     *   increments depth ONLY for CHANGE accept (and enforces depth <= 5, total_offers < 16, total_entries_checked < 256).
     * - If rejected/expired/withdrawn: restores R ∪ A and max(R_b, a_b), preserving original watermarks without incrementing depth.
     */
    static void enqueueContinuationInTx(
        JdbcTemplate jdbc, UUID tenantId, UUID chainId, UUID prevWorkId, UUID offerId, long offerTerminalVer,
        boolean accepted, long acceptedQueueSeq,
        Map<UUID, List<TimeInterval>> usedOrReturnedA, Map<UUID, List<TimeInterval>> releasedL,
        Map<BucketKey, Long> usedOrReturnedQtyA, Map<BucketKey, Long> releasedQtyL,
        OffsetDateTime nowOdt
    ) {
        var prevWorks = jdbc.query("""
            SELECT release_payload::text, depth, registration_watermark, release_batches::text
            FROM waitlist_work WHERE tenant_id=? AND id=?
            """, (rs, n) -> new Object[]{rs.getString(1), rs.getInt(2), rs.getLong(3), rs.getString(4)},
            tenantId, prevWorkId);
        if (prevWorks.isEmpty()) return;
        ReleaseOpportunity origR = HoldExpiryService.parseOpportunityFromPayload((String) prevWorks.getFirst()[0]);
        int prevDepth = (Integer) prevWorks.getFirst()[1];
        long origWm = (Long) prevWorks.getFirst()[2];
        List<WatermarkedBatch> prevBatches = parseBatchesJson((String) prevWorks.getFirst()[3], origWm, origR);

        // Lock chain root & enforce all caps (5 reschedules, 16 offers, 256 checks)
        var chains = jdbc.query("""
            SELECT next_opp_seq, successful_reschedules, total_offers_created, total_entries_checked
            FROM waitlist_chain WHERE tenant_id=? AND chain_id=? FOR UPDATE
            """, (rs, n) -> new int[]{rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4)},
            tenantId, chainId);
        if (chains.isEmpty()) return;
        int nextOppSeq = chains.getFirst()[0];
        int succResched = chains.getFirst()[1];
        int totalOffers = chains.getFirst()[2];
        int totalChecked = chains.getFirst()[3];
        if (succResched >= 5 || totalOffers >= WaitlistService.MAX_OFFERS_PER_CHAIN
            || totalChecked >= WaitlistService.MAX_ENTRIES_PER_CHAIN) {
            String stopReason = succResched >= 5 ? "CHAIN_DEPTH_CAP_5"
                : (totalOffers >= WaitlistService.MAX_OFFERS_PER_CHAIN ? "CHAIN_OFFER_CAP_16" : "CHAIN_CHECK_CAP_256");
            jdbc.update("UPDATE waitlist_chain SET stop_reason = ? WHERE tenant_id=? AND chain_id=?",
                stopReason, tenantId, chainId);
            return;
        }

        var wms = jdbc.queryForList("SELECT last_seq FROM waitlist_tenant_seq WHERE tenant_id = ?", Long.class, tenantId);
        long curTenantSeq = wms.isEmpty() ? 0L : wms.getFirst();

        ReleaseOpportunity nextOpp;
        List<WatermarkedBatch> nextBatches;
        long nextMaxWatermark;
        int nextDepth = prevDepth;

        if (accepted) {
            boolean isChangeAccept = (releasedL != null && !releasedL.isEmpty())
                || (releasedQtyL != null && !releasedQtyL.isEmpty());
            if (isChangeAccept) nextDepth = Math.min(5, prevDepth + 1);
            nextBatches = WaitlistMatching.remainderBatchesAfterAccept(
                prevBatches, acceptedQueueSeq, usedOrReturnedA, releasedL, usedOrReturnedQtyA, releasedQtyL, curTenantSeq);
            nextMaxWatermark = nextBatches.stream().mapToLong(WatermarkedBatch::watermark).max().orElse(origWm);
            nextOpp = WaitlistMatching.remainderAfterAccept(origR, usedOrReturnedA, releasedL, usedOrReturnedQtyA, releasedQtyL);
        } else {
            nextOpp = WaitlistMatching.remainderAfterRejectOrExpire(origR, usedOrReturnedA, usedOrReturnedQtyA);
            nextBatches = List.of(new WatermarkedBatch(origWm, nextOpp));
            nextMaxWatermark = origWm;
        }
        if (nextOpp.isEmpty() || nextBatches.isEmpty()) return;

        String nextJson = HoldExpiryService.serializeOpportunityPayload(nextOpp);
        String nextDigest = CanonicalHoldPlan.sha256Hex(nextJson);
        String batchesJson = serializeBatchesJson(nextBatches);
        String releaseKey = tenantId + ":CONT:" + chainId + ":" + offerId + ":v" + offerTerminalVer;

        jdbc.update("UPDATE waitlist_chain SET next_opp_seq = next_opp_seq + 1 WHERE tenant_id=? AND chain_id=?", tenantId, chainId);
        jdbc.update("""
            INSERT INTO waitlist_work(
                tenant_id, id, release_key, source_kind, source_id, source_version,
                release_payload, release_digest, chain_id, depth, opp_seq, registration_watermark,
                release_batches, state, attempt, next_at, fence, created_at, updated_at
            ) VALUES (?,?,?,'OFFER_CONTINUATION',?,?,?::jsonb,?,?,?,?,?,?::jsonb,'READY',0,?,0,?,?)
            ON CONFLICT (tenant_id, release_key) DO NOTHING
            """, tenantId, UUID.randomUUID(), releaseKey, offerId, offerTerminalVer,
            nextJson, nextDigest, chainId, nextDepth, nextOppSeq, nextMaxWatermark,
            batchesJson, nowOdt, nowOdt, nowOdt);
    }

    static List<WatermarkedBatch> parseBatchesJson(String json, long fallbackWatermark, ReleaseOpportunity fallbackOpp) {
        if (json == null || json.isBlank() || "null".equals(json)) {
            return fallbackOpp.isEmpty() ? List.of() : List.of(new WatermarkedBatch(fallbackWatermark, fallbackOpp));
        }
        try {
            JsonNode arr = MAPPER.readTree(json);
            if (!arr.isArray() || arr.isEmpty()) {
                return fallbackOpp.isEmpty() ? List.of() : List.of(new WatermarkedBatch(fallbackWatermark, fallbackOpp));
            }
            var out = new ArrayList<WatermarkedBatch>();
            for (JsonNode n : arr) {
                long wm = n.path("watermark").asLong(fallbackWatermark);
                ReleaseOpportunity opp = HoldExpiryService.parseOpportunityFromPayload(n.path("opportunity").toString());
                if (!opp.isEmpty()) out.add(new WatermarkedBatch(wm, opp));
            }
            return out.isEmpty() && !fallbackOpp.isEmpty()
                ? List.of(new WatermarkedBatch(fallbackWatermark, fallbackOpp)) : List.copyOf(out);
        } catch (Exception e) {
            return fallbackOpp.isEmpty() ? List.of() : List.of(new WatermarkedBatch(fallbackWatermark, fallbackOpp));
        }
    }

    static String serializeBatchesJson(List<WatermarkedBatch> batches) {
        var list = new ArrayList<Map<String, Object>>();
        for (WatermarkedBatch b : batches) {
            try {
                JsonNode oppNode = MAPPER.readTree(HoldExpiryService.serializeOpportunityPayload(b.opportunity()));
                list.add(Map.of("watermark", b.watermark(), "opportunity", oppNode));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        return toJson(list);
    }

    private static Map<BucketKey, BucketState> loadBucketStatesInTx(
        JdbcTemplate jdbc, UUID tenantId, Set<BucketKey> keys
    ) {
        var out = new LinkedHashMap<BucketKey, BucketState>();
        for (BucketKey bk : keys) {
            if ("STOCK".equals(bk.kind())) {
                var rows = jdbc.query("""
                    SELECT c.initial_quantity, b.reserved, b.consumed
                    FROM stock_balance b
                    JOIN consumable_resource c ON (c.tenant_id, c.id) = (b.tenant_id, b.consumable_id)
                    WHERE b.tenant_id = ? AND b.consumable_id = ?
                    FOR UPDATE OF b
                    """, (rs, n) -> new BucketState(rs.getLong(1), rs.getLong(2), rs.getLong(3)),
                    tenantId, bk.bucketId());
                if (rows.isEmpty()) throw new HoldException(ErrorCode.CONFLICT, "missing stock_balance for " + bk.bucketId());
                out.put(bk, rows.getFirst());
            } else {
                var rows = jdbc.query("""
                    SELECT d.general_capacity, b.general_held, b.general_used
                    FROM quota_balance b
                    JOIN resource_quota_bucket d ON (d.tenant_id, d.id) = (b.tenant_id, b.bucket_id)
                    WHERE b.tenant_id = ? AND b.bucket_id = ?
                    FOR UPDATE OF b
                    """, (rs, n) -> new BucketState(rs.getLong(1), rs.getLong(2), rs.getLong(3)),
                    tenantId, bk.bucketId());
                if (rows.isEmpty()) throw new HoldException(ErrorCode.CONFLICT, "missing quota_balance for " + bk.bucketId());
                out.put(bk, rows.getFirst());
            }
        }
        return out;
    }

    private static String toJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
