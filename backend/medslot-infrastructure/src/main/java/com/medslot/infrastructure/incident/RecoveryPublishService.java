package com.medslot.infrastructure.incident;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.medslot.domain.incident.MultiAppointmentNetDelta;
import com.medslot.domain.incident.MultiAppointmentNetDelta.*;
import com.medslot.infrastructure.booking.CanonicalHoldPlan;
import com.medslot.infrastructure.booking.HoldEventEnvelope;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.incident.IncidentService.IncidentException;
import com.medslot.infrastructure.incident.RecoveryAuthorizationService.PatientChangeItemView;
import com.medslot.infrastructure.incident.RecoveryPlanService.PlanAssignmentView;
import com.medslot.infrastructure.incident.RecoveryPlanService.ResourceUnitMappingView;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * D-M07-03B §20.3 & §21.1: Multi-appointment atomic recovery publish service.
 * Consumes AUTHORIZED_PENDING_COMMIT -> COMMITTED once in a single root READ COMMITTED transaction,
 * swaps all target hold_item & resource_allocation rows with PG GiST/V47 triggers intact,
 * applies net stock & quota deltas, writes RECOVERY appointment_change history,
 * bumps occupancy_day_version, and emits versioned Outbox events (at most ONE ResourcesReleased
 * strictly for genuine public net releases).
 */
public final class RecoveryPublishService {

    public enum CommitFaultPoint {
        AFTER_CONSUME_REVIEW,
        AFTER_EXIT_OLD_ACTIVE,
        AFTER_FIRST_NEW_INSTALL,
        AFTER_BALANCE_DELTA,
        AFTER_SECOND_APPOINTMENT,
        AFTER_CHANGE_HISTORY,
        AFTER_OUTBOX,
        BEFORE_COMMIT
    }

    @FunctionalInterface
    public interface CommitFaultHook {
        void onStage(CommitFaultPoint stage);
        CommitFaultHook NOOP = stage -> {};
    }

    public record CommitReviewCommand(String authDigest, long expectedVersion) {}

    public record CommittedAppointmentVersion(
        UUID appointmentId,
        long previousVersion,
        long newVersion,
        List<UUID> changedTaskIds
    ) {}

    public record CommitReviewResult(
        int httpStatus,
        UUID commitId,
        UUID reviewId,
        String status,
        long reviewVersion,
        Instant committedAt,
        List<CommittedAppointmentVersion> appointments,
        boolean emittedResourcesReleased
    ) {}

    private record TxOutcome(int httpStatus, String errorCode, String errorMessage, CommitReviewResult body) {}

    private final DataSource dataSource;
    private final IdentityService identity;
    private final TransactionalOutbox outbox;
    private final ObjectMapper mapper;

    public RecoveryPublishService(DataSource dataSource, IdentityService identity, TransactionalOutbox outbox) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.identity = Objects.requireNonNull(identity);
        this.outbox = Objects.requireNonNull(outbox);
        this.mapper = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    public CommitReviewResult commitReview(Actor actor, UUID tenantId, UUID reviewId,
                                           UUID idempotencyKey, CommitReviewCommand cmd) {
        return commitReview(actor, tenantId, reviewId, idempotencyKey, cmd, CommitFaultHook.NOOP);
    }

    public record CommitTiming(long lockWaitMs, long lockHoldMs) {}

    private static volatile java.util.function.Consumer<CommitTiming> timingProbe;

    public static void setTestTimingProbe(java.util.function.Consumer<CommitTiming> probe) {
        timingProbe = probe;
    }

    public CommitReviewResult commitReview(Actor actor, UUID tenantId, UUID reviewId,
                                           UUID idempotencyKey, CommitReviewCommand cmd,
                                           CommitFaultHook hook) {
        if (reviewId == null || idempotencyKey == null || cmd == null
            || cmd.authDigest() == null || cmd.authDigest().isBlank() || cmd.expectedVersion() < 1) {
            throw new IncidentException(400, "INVALID_REQUEST",
                "reviewId, authDigest, expectedVersion >= 1, and Idempotency-Key are required");
        }
        CommitFaultHook effectiveHook = hook == null ? CommitFaultHook.NOOP : hook;
        String reqDigest = sha256("COMMIT_RECOVERY_REVIEW", actor.id().toString(), tenantId.toString(),
            reviewId.toString(), cmd.authDigest(), Long.toString(cmd.expectedVersion()));

        final long tEnter = System.nanoTime();
        final long[] tLockAcquired = new long[]{0L};
        try {
            TxOutcome outcome = identity.withOperatorTransaction(actor, tenantId, ctx -> {
                tLockAcquired[0] = System.nanoTime();
                JdbcTemplate tx = ctx.jdbc();

                // 1. Lock review first & verify object-level department authorization
                var revRows = tx.queryForList(
                    "SELECT * FROM recovery_review WHERE tenant_id = ? AND id = ? FOR UPDATE",
                    tenantId, reviewId);
                if (revRows.isEmpty()) {
                    throw new IncidentException(404, "REVIEW_NOT_FOUND", "Recovery review not found");
                }
                var rev = revRows.getFirst();
                UUID deptId = (UUID) rev.get("department_id");
                if (!ctx.departmentId().equals(deptId)) {
                    throw new IncidentException(403, "CROSS_DEPARTMENT_DENIED", "Review belongs to another department");
                }

                // 2. Actor-bound idempotency receipt check AFTER object-level auth
                CommitReviewResult replay = findCommitReceipt(tx, tenantId, actor.id(), idempotencyKey.toString(), reqDigest);
                if (replay != null) {
                    return new TxOutcome(200, null, null, replay);
                }

                // 3. Only initiator or approver may commit, and BOTH must still be active OPERATOR in dept
                UUID initiatedBy = (UUID) rev.get("initiated_by_principal_id");
                UUID approvedBy = (UUID) rev.get("approved_by_principal_id");
                if (!actor.id().equals(initiatedBy) && !actor.id().equals(approvedBy)) {
                    throw new IncidentException(403, "COMMIT_OPERATOR_NOT_BOUND",
                        "Only the initiating or approving OPERATOR may commit this recovery review");
                }

                String storedStatus = (String) rev.get("status");
                if ("COMMITTED".equals(storedStatus)) {
                    throw new IncidentException(409, "REVIEW_ALREADY_CONSUMED", "Recovery review was already committed");
                }
                if (!"AUTHORIZED_PENDING_COMMIT".equals(storedStatus)) {
                    throw new IncidentException(409, "REVIEW_NOT_AUTHORIZED",
                        "Review must be AUTHORIZED_PENDING_COMMIT to commit, found: " + storedStatus);
                }

                String storedAuthDigest = (String) rev.get("auth_digest");
                if (!storedAuthDigest.equals(cmd.authDigest())) {
                    throw new IncidentException(409, "AUTH_DIGEST_MISMATCH", "authDigest does not match review");
                }
                long currentVer = ((Number) rev.get("version")).longValue();
                if (currentVer != cmd.expectedVersion()) {
                    throw new IncidentException(409, "VERSION_CONFLICT",
                        "Expected version " + cmd.expectedVersion() + " but was " + currentVer);
                }

                // 4. Lock consents, group, job, plan, policy in fixed order
                List<Map<String, Object>> consentRows = tx.queryForList("""
                    SELECT c.*, p.patient_id AS principal_patient_id
                    FROM recovery_consent c
                    LEFT JOIN principal p ON p.tenant_id = c.tenant_id AND p.id = c.decided_by_principal_id
                    WHERE c.tenant_id = ? AND c.review_id = ?
                    ORDER BY c.patient_id ASC
                    FOR UPDATE OF c
                    """, tenantId, reviewId);

                UUID groupId = (UUID) rev.get("group_id");
                UUID jobId = (UUID) rev.get("job_id");
                UUID planId = (UUID) rev.get("plan_id");
                long revGen = ((Number) rev.get("generation")).longValue();
                long revPolicyVer = ((Number) rev.get("policy_version")).longValue();

                var gRow = tx.queryForMap(
                    "SELECT status, generation FROM incident_group WHERE tenant_id = ? AND id = ? FOR UPDATE",
                    tenantId, groupId);
                var jobRow = tx.queryForMap("""
                    SELECT state, expires_at, input_digest, domain_digest, version_snapshot::text AS vsnap
                    FROM recovery_solve_job WHERE tenant_id = ? AND id = ? FOR SHARE
                    """, tenantId, jobId);
                var planRow = tx.queryForMap("""
                    SELECT id, rank, plan_digest, expires_at AS plan_expires_at, assignments::text AS assignments_json
                    FROM recovery_plan WHERE tenant_id = ? AND id = ? FOR SHARE
                    """, tenantId, planId);
                var polRows = tx.queryForList(
                    "SELECT enabled, policy_version, mode FROM recovery_approval_policy WHERE tenant_id = ? FOR SHARE",
                    tenantId);

                // 5. Parse changed assignments M first and acquire ALL authoritative locks BEFORE final clock sampling (§25.1)
                String vsnapText = (String) jobRow.get("vsnap");
                String verifiedPlanDigest = (String) planRow.get("plan_digest");
                int planRank = ((Number) planRow.get("rank")).intValue();
                Instant reviewExpiresAt = ts(rev.get("expires_at"));
                Instant jobExpiresAt = ts(jobRow.get("expires_at"));
                Instant planExpiresAt = ts(planRow.get("plan_expires_at"));

                boolean policyOk = !polRows.isEmpty()
                    && Boolean.TRUE.equals(polRows.getFirst().get("enabled"))
                    && ((Number) polRows.getFirst().get("policy_version")).longValue() == revPolicyVer
                    && RecoveryAuthorizationService.POLICY_MODE_ALL_CHANGES_REVIEWED.equals(polRows.getFirst().get("mode"));
                boolean opsOk = isActiveOperatorInDept(tx, tenantId, initiatedBy, deptId)
                    && approvedBy != null && isActiveOperatorInDept(tx, tenantId, approvedBy, deptId);
                boolean genOk = ((Number) gRow.get("generation")).longValue() == revGen
                    && "INPUT_READY".equals(gRow.get("status"))
                    && "READY".equals(jobRow.get("state"));
                String integrityErr = RecoveryPlanService.verifyPersistedPlansIntegrity(
                    tx, tenantId, groupId, revGen, jobId,
                    (String) jobRow.get("input_digest"), (String) jobRow.get("domain_digest"),
                    jobExpiresAt);
                boolean factsStale = !genOk || integrityErr != null
                    || IncidentService.isRecoveryJobSnapshotStaleInTx(tx, tenantId, vsnapText);

                if (!policyOk || !opsOk || factsStale) {
                    Instant failNow = dbNowMicros(tx);
                    String reason = !policyOk ? "POLICY_CHANGED" : (!opsOk ? "OPERATOR_AUTHORITY_REVOKED" : "STALE_RECOVERY_FACTS");
                    long newVer = closeReviewTerminal(tx, tenantId, reviewId, currentVer, "STALE", reason, failNow);
                    RecoveryCaseService.openManualCasesForGroupInTx(tx, tenantId, groupId, revGen, reason, jobId, planId, reviewId);
                    insertCommitReceipt(tx, tenantId, actor.id(), idempotencyKey.toString(), reqDigest,
                        reviewId, storedAuthDigest, currentVer, newVer, reason, 409,
                        Map.of("code", reason, "reviewId", reviewId));
                    return new TxOutcome(409, reason, "Recovery review became stale before commit: " + reason, null);
                }

                // 6. Parse changed assignments M and lock ALL target appointments, tasks, hold_items, balances
                List<PlanAssignmentView> allAssignments = deserialize(
                    (String) planRow.get("assignments_json"), new TypeReference<List<PlanAssignmentView>>() {});
                List<PlanAssignmentView> changed = allAssignments.stream()
                    .filter(RecoveryPublishService::isEffectivelyChanged)
                    .sorted(Comparator.comparing(PlanAssignmentView::appointmentId).thenComparing(PlanAssignmentView::taskId))
                    .toList();
                if (changed.isEmpty()) {
                    throw new IncidentException(409, "NO_EFFECTIVE_CHANGES", "No changed tasks to commit");
                }

                List<UUID> apptIds = changed.stream().map(PlanAssignmentView::appointmentId).distinct().sorted().toList();
                List<UUID> taskIds = changed.stream().map(PlanAssignmentView::taskId).distinct().sorted().toList();

                // Lock appointments & exam_tasks in deterministic UUID order
                Map<UUID, Map<String, Object>> lockedAppts = new LinkedHashMap<>();
                for (UUID aid : apptIds) {
                    var rows = tx.queryForList("""
                        SELECT a.id, a.hold_id, a.patient_id, a.status, a.version, h.plan_id
                        FROM appointment a
                        JOIN booking_hold h ON h.tenant_id = a.tenant_id AND h.id = a.hold_id
                        WHERE a.tenant_id = ? AND a.id = ?
                        FOR UPDATE OF a
                        """, tenantId, aid);
                    if (rows.isEmpty() || !"CONFIRMED".equals(rows.getFirst().get("status"))) {
                        throw new IncidentException(409, "APPOINTMENT_STATE_CHANGED", "Appointment not CONFIRMED: " + aid);
                    }
                    // Reject if an active WAITLIST CHANGE offer is pending on this appointment (§25.2)
                    Integer pendingOffer = tx.queryForObject("""
                        SELECT COUNT(*) FROM waitlist_offer o
                        JOIN waitlist_entry e ON e.tenant_id = o.tenant_id AND e.id = o.entry_id
                        WHERE o.tenant_id = ? AND e.source_appointment_id = ? AND o.state = 'PENDING'
                        """, Integer.class, tenantId, aid);
                    if (pendingOffer != null && pendingOffer > 0) {
                        throw new IncidentException(409, "ACTIVE_WAITLIST_OFFER_CONFLICT",
                            "Appointment has an active pending waitlist offer: " + aid);
                    }
                    lockedAppts.put(aid, rows.getFirst());
                }

                Map<UUID, Map<String, Object>> lockedTasks = new LinkedHashMap<>();
                Set<UUID> livePatients = new TreeSet<>();
                for (UUID tid : taskIds) {
                    var rows = tx.queryForList("""
                        SELECT t.id, t.appointment_id, t.hold_id, t.item_id, t.patient_id, t.department_id,
                               t.status, t.version, hi.service_start, hi.service_end,
                               lower(hi.patient_span) AS pat_start, upper(hi.patient_span) AS pat_end
                        FROM exam_task t
                        JOIN hold_item hi ON (hi.tenant_id, hi.hold_id, hi.item_id) = (t.tenant_id, t.hold_id, t.item_id)
                        WHERE t.tenant_id = ? AND t.id = ?
                        FOR UPDATE OF t, hi
                        """, tenantId, tid);
                    if (rows.isEmpty()) {
                        throw new IncidentException(409, "TASK_NOT_FOUND", "Task missing: " + tid);
                    }
                    var tRow = rows.getFirst();
                    if (!deptId.equals(tRow.get("department_id"))) {
                        throw new IncidentException(403, "CROSS_DEPARTMENT_DENIED", "Task belongs to another department: " + tid);
                    }
                    if (!"SCHEDULED".equals(tRow.get("status"))) {
                        throw new IncidentException(409, "TASK_ALREADY_FULFILLING_OR_CLOSED",
                            "Task is no longer SCHEDULED: " + tid + " (" + tRow.get("status") + ")");
                    }
                    UUID tPat = (UUID) tRow.get("patient_id");
                    UUID aPat = (UUID) lockedAppts.get(tRow.get("appointment_id")).get("patient_id");
                    if (!Objects.equals(tPat, aPat)) {
                        throw new IncidentException(409, "PATIENT_MAPPING_MISMATCH", "Task patient mismatch: " + tid);
                    }
                    livePatients.add(tPat);
                    lockedTasks.put(tid, tRow);
                }

                // 6.5 Recompute P, D, and V[p] from live authoritative DB + verified plan facts (§25.2)
                List<UUID> sortedLivePatients = List.copyOf(livePatients);
                List<UUID> storedPatients = deserialize(rev.get("affected_patients").toString(), new TypeReference<List<UUID>>() {});
                List<UUID> sortedStoredPatients = storedPatients.stream().distinct().sorted().toList();
                if (sortedLivePatients.isEmpty() || !sortedLivePatients.equals(sortedStoredPatients)) {
                    throw new IncidentException(409, "AFFECTED_PATIENTS_DRIFT",
                        "Live affected patient set no longer matches authorized patient set");
                }
                String recomputedScopeDigest = RecoveryAuthorizationService.computeScopeDigestStatic(
                    deptId, revPolicyVer, vsnapText, changed);
                String recomputedAuthDigest = RecoveryAuthorizationService.computeAuthDigest(
                    tenantId, groupId, revGen, jobId, planId,
                    verifiedPlanDigest, recomputedScopeDigest, sortedLivePatients,
                    revPolicyVer, reviewExpiresAt);
                if (!recomputedAuthDigest.equals(storedAuthDigest)) {
                    throw new IncidentException(409, "AUTH_DIGEST_RECOMPUTE_MISMATCH",
                        "Recomputed authorization digest does not match stored review auth_digest");
                }

                Map<UUID, List<PatientChangeItemView>> authoritativeViews =
                    RecoveryAuthorizationService.buildAuthoritativePatientViewsInTx(tx, tenantId, changed);
                Set<UUID> acceptedSet = new TreeSet<>();
                for (var c : consentRows) {
                    UUID pid = (UUID) c.get("patient_id");
                    String dec = (String) c.get("decision");
                    UUID pPat = (UUID) c.get("principal_patient_id");
                    if (!"ACCEPTED".equals(dec) || pPat == null || !pid.equals(pPat)) {
                        throw new IncidentException(409, "CONSENT_INCOMPLETE_OR_INVALID",
                            "Patient consent is not valid ACCEPTED for " + pid);
                    }
                    List<PatientChangeItemView> authItems = authoritativeViews.get(pid);
                    if (authItems == null || authItems.isEmpty()) {
                        throw new IncidentException(409, "CONSENT_SET_MISMATCH", "No authoritative change view for " + pid);
                    }
                    String recomputedVp = RecoveryAuthorizationService.computePatientViewDigest(
                        storedAuthDigest, pid, authItems, reviewExpiresAt);
                    if (!recomputedVp.equals(c.get("view_digest"))) {
                        throw new IncidentException(409, "VIEW_PROOF_TAMPERED", "Consent view digest mismatch for " + pid);
                    }
                    acceptedSet.add(pid);
                }
                if (!acceptedSet.equals(livePatients)) {
                    throw new IncidentException(409, "CONSENT_SET_MISMATCH", "Accepted consents do not match live affected patients");
                }

                // 7. Build MultiAppointmentNetDelta inputs + pre-capture full old_snapshot & new_snapshot slots
                List<TaskTransition> transitions = new ArrayList<>();
                Map<UUID, Map<UUID, Long>> newStockByTask = new HashMap<>();
                Map<UUID, Map<UUID, Long>> newQuotaByTask = new HashMap<>();
                Map<UUID, Map<String, Object>> oldSlotByTask = new LinkedHashMap<>();
                Map<UUID, Map<String, Object>> newSlotByTask = new LinkedHashMap<>();
                Set<UUID> allStockIds = new TreeSet<>();
                Set<UUID> allQuotaIds = new TreeSet<>();
                Set<SubjectDayKey> touchedDays = new TreeSet<>();

                // Compute effective expiry E* = min(reviewExp, jobExp, planExp, min(origStart-900s, propStart-900s))
                Instant effectiveExpiry = reviewExpiresAt;
                if (jobExpiresAt != null && jobExpiresAt.isBefore(effectiveExpiry)) effectiveExpiry = jobExpiresAt;
                if (planExpiresAt != null && planExpiresAt.isBefore(effectiveExpiry)) effectiveExpiry = planExpiresAt;

                for (PlanAssignmentView a : changed) {
                    var tRow = lockedTasks.get(a.taskId());
                    UUID holdId = (UUID) tRow.get("hold_id");
                    UUID itemId = (UUID) tRow.get("item_id");
                    UUID patientId = (UUID) tRow.get("patient_id");
                    Instant origStart = ts(tRow.get("service_start"));
                    Instant origEnd = ts(tRow.get("service_end"));
                    if (a.proposedStart() == null || a.proposedEnd() == null) {
                        throw new IncidentException(409, "INVALID_PROPOSED_SLOT", "Proposed start/end missing for " + a.taskId());
                    }
                    Instant origFreeze = origStart.minusSeconds(RecoveryPlanService.FREEZE_WINDOW_SECONDS);
                    Instant propFreeze = a.proposedStart().minusSeconds(RecoveryPlanService.FREEZE_WINDOW_SECONDS);
                    if (origFreeze.isBefore(effectiveExpiry)) effectiveExpiry = origFreeze;
                    if (propFreeze.isBefore(effectiveExpiry)) effectiveExpiry = propFreeze;

                    // Current active spans for this task
                    List<SpanBinding> oldSpans = new ArrayList<>();
                    Instant oldPatS = ts(tRow.get("pat_start"));
                    Instant oldPatE = ts(tRow.get("pat_end"));
                    oldSpans.add(new SpanBinding(new SubjectKey("PATIENT", patientId),
                        new HalfOpenSpan(toMicros(oldPatS), toMicros(oldPatE))));
                    addUtcDays(touchedDays, "PATIENT", patientId, oldPatS, oldPatE);

                    var oldAllocRows = tx.queryForList("""
                        SELECT resource_kind, parent_id, unit_id, lower(span) AS s, upper(span) AS e
                        FROM resource_allocation
                        WHERE tenant_id = ? AND hold_id = ? AND item_id = ? AND active
                        ORDER BY resource_kind, parent_id, unit_id
                        """, tenantId, holdId, itemId);
                    List<Map<String, Object>> oldUnitSnaps = new ArrayList<>();
                    for (var oa : oldAllocRows) {
                        UUID uid = (UUID) oa.get("unit_id");
                        Instant os = ts(oa.get("s"));
                        Instant oe = ts(oa.get("e"));
                        oldSpans.add(new SpanBinding(new SubjectKey("UNIT", uid), new HalfOpenSpan(toMicros(os), toMicros(oe))));
                        addUtcDays(touchedDays, "UNIT", uid, os, oe);
                        oldUnitSnaps.add(Map.of(
                            "resourceKind", oa.get("resource_kind"),
                            "parentId", oa.get("parent_id").toString(),
                            "unitId", uid.toString(),
                            "startUs", toMicros(os),
                            "endUs", toMicros(oe)));
                    }

                    // Proposed spans for this task (preserve patient offset deltas relative to service_start/end)
                    long patPreUs = toMicros(origStart) - toMicros(oldPatS);
                    long patPostUs = toMicros(oldPatE) - toMicros(origEnd);
                    Instant newPatS = a.proposedStart().minusNanos(patPreUs * 1000L);
                    Instant newPatE = a.proposedEnd().plusNanos(patPostUs * 1000L);
                    List<SpanBinding> newSpans = new ArrayList<>();
                    newSpans.add(new SpanBinding(new SubjectKey("PATIENT", patientId),
                        new HalfOpenSpan(toMicros(newPatS), toMicros(newPatE))));
                    addUtcDays(touchedDays, "PATIENT", patientId, newPatS, newPatE);

                    List<Map<String, Object>> newUnitSnaps = new ArrayList<>();
                    if (a.proposedUnits() != null) {
                        for (ResourceUnitMappingView u : a.proposedUnits()) {
                            newSpans.add(new SpanBinding(new SubjectKey("UNIT", u.unitId()),
                                new HalfOpenSpan(toMicros(u.start()), toMicros(u.end()))));
                            addUtcDays(touchedDays, "UNIT", u.unitId(), u.start(), u.end());
                            newUnitSnaps.add(Map.of(
                                "resourceKind", u.resourceKind(),
                                "parentId", u.parentId().toString(),
                                "unitId", u.unitId().toString(),
                                "startUs", toMicros(u.start()),
                                "endUs", toMicros(u.end())));
                        }
                    }

                    // Old active stock & quota reservations
                    Map<String, Long> oldQty = new TreeMap<>();
                    var oldStocks = tx.queryForList("""
                        SELECT consumable_id, quantity FROM stock_reservation
                        WHERE tenant_id = ? AND hold_id = ? AND item_id = ? AND released_at IS NULL AND consumed_at IS NULL
                        """, tenantId, holdId, itemId);
                    for (var os : oldStocks) {
                        UUID cid = (UUID) os.get("consumable_id");
                        allStockIds.add(cid);
                        oldQty.merge("STOCK:" + cid, ((Number) os.get("quantity")).longValue(), Long::sum);
                    }
                    var oldQuotas = tx.queryForList("""
                        SELECT bucket_id, quantity FROM quota_reservation
                        WHERE tenant_id = ? AND hold_id = ? AND item_id = ? AND released_at IS NULL AND consumed_at IS NULL
                        """, tenantId, holdId, itemId);
                    for (var oq : oldQuotas) {
                        UUID bid = (UUID) oq.get("bucket_id");
                        allQuotaIds.add(bid);
                        oldQty.merge("QUOTA:" + bid, ((Number) oq.get("quantity")).longValue(), Long::sum);
                    }

                    // New quantity demands from verified plan
                    Map<String, Long> newQty = new TreeMap<>();
                    Map<UUID, Long> taskNewStock = new LinkedHashMap<>();
                    Map<UUID, Long> taskNewQuota = new LinkedHashMap<>();
                    if (a.quantityDemands() != null) {
                        for (var e : a.quantityDemands().entrySet()) {
                            newQty.put(e.getKey(), e.getValue());
                            if (e.getKey().startsWith("STOCK:")) {
                                UUID cid = UUID.fromString(e.getKey().substring(6));
                                allStockIds.add(cid);
                                taskNewStock.put(cid, e.getValue());
                            } else if (e.getKey().startsWith("QUOTA:")) {
                                UUID bid = UUID.fromString(e.getKey().substring(6));
                                allQuotaIds.add(bid);
                                taskNewQuota.put(bid, e.getValue());
                            }
                        }
                    }
                    newStockByTask.put(a.taskId(), taskNewStock);
                    newQuotaByTask.put(a.taskId(), taskNewQuota);

                    long tVer = ((Number) tRow.get("version")).longValue();
                    oldSlotByTask.put(a.taskId(), Map.of(
                        "taskId", a.taskId().toString(),
                        "itemId", itemId.toString(),
                        "taskVersion", tVer,
                        "serviceStartUs", toMicros(origStart),
                        "serviceEndUs", toMicros(origEnd),
                        "patientStartUs", toMicros(oldPatS),
                        "patientEndUs", toMicros(oldPatE),
                        "units", oldUnitSnaps,
                        "quantities", oldQty));
                    newSlotByTask.put(a.taskId(), Map.of(
                        "taskId", a.taskId().toString(),
                        "itemId", itemId.toString(),
                        "taskVersion", tVer + 1,
                        "serviceStartUs", toMicros(a.proposedStart()),
                        "serviceEndUs", toMicros(a.proposedEnd()),
                        "patientStartUs", toMicros(newPatS),
                        "patientEndUs", toMicros(newPatE),
                        "units", newUnitSnaps,
                        "quantities", newQty));

                    transitions.add(new TaskTransition(a.appointmentId(), a.taskId(), oldSpans, newSpans, oldQty, newQty));
                }

                // Lock stock_balance & quota_balance in deterministic UUID order and compute B_q
                Map<String, Long> availableByBucket = new TreeMap<>();
                for (UUID cid : allStockIds) {
                    var rows = tx.queryForList("""
                        SELECT sb.reserved, sb.consumed, cr.initial_quantity
                        FROM stock_balance sb
                        JOIN consumable_resource cr ON cr.tenant_id = sb.tenant_id AND cr.id = sb.consumable_id
                        WHERE sb.tenant_id = ? AND sb.consumable_id = ?
                        FOR UPDATE OF sb
                        """, tenantId, cid);
                    if (rows.isEmpty()) {
                        throw new IncidentException(409, "MISSING_STOCK_BALANCE", "Stock balance missing: " + cid);
                    }
                    var r = rows.getFirst();
                    long avail = ((Number) r.get("initial_quantity")).longValue()
                        - ((Number) r.get("reserved")).longValue() - ((Number) r.get("consumed")).longValue();
                    availableByBucket.put("STOCK:" + cid, Math.max(0L, avail));
                }
                for (UUID bid : allQuotaIds) {
                    var rows = tx.queryForList("""
                        SELECT qb.general_held, qb.general_used, rqb.general_capacity
                        FROM quota_balance qb
                        JOIN resource_quota_bucket rqb ON rqb.tenant_id = qb.tenant_id AND rqb.id = qb.bucket_id
                        WHERE qb.tenant_id = ? AND qb.bucket_id = ?
                        FOR UPDATE OF qb
                        """, tenantId, bid);
                    if (rows.isEmpty()) {
                        throw new IncidentException(409, "MISSING_QUOTA_BALANCE", "Quota balance missing: " + bid);
                    }
                    var r = rows.getFirst();
                    long avail = ((Number) r.get("general_capacity")).longValue()
                        - ((Number) r.get("general_held")).longValue() - ((Number) r.get("general_used")).longValue();
                    availableByBucket.put("QUOTA:" + bid, Math.max(0L, avail));
                }

                // Run pure domain net-delta verification (external spans also verified natively by PG GiST + V47 trigger!)
                NetDeltaResult netDelta = MultiAppointmentNetDelta.computeAndVerify(transitions, Map.of(), availableByBucket);
                if (!netDelta.valid()) {
                    throw new IncidentException(409, "NET_DELTA_REJECTED",
                        netDelta.rejectionCode() + ": " + netDelta.rejectionDetail());
                }

                // 7.5 UNIQUE authoritative authorization clock sample AFTER ALL locks & fact checks (§25.1)!
                Instant now = dbNowMicros(tx);
                if (!now.isBefore(effectiveExpiry)) {
                    String expCode = !now.isBefore(reviewExpiresAt) ? "REVIEW_EXPIRED" : "FROZEN_OR_EXPIRED_AFTER_LOCK";
                    long newVer = closeReviewTerminal(tx, tenantId, reviewId, currentVer, "EXPIRED", expCode, now);
                    RecoveryCaseService.openManualCasesForGroupInTx(tx, tenantId, groupId, revGen, expCode, jobId, planId, reviewId);
                    insertCommitReceipt(tx, tenantId, actor.id(), idempotencyKey.toString(), reqDigest,
                        reviewId, storedAuthDigest, currentVer, newVer, expCode, 409,
                        Map.of("code", expCode, "reviewId", reviewId, "effectiveExpiry", effectiveExpiry.toString()));
                    return new TxOutcome(409, expCode, "Recovery review expired or entered freeze window after lock acquisition: " + effectiveExpiry, null);
                }

                // 8. Conditional single-consumption of recovery_review (AUTHORIZED_PENDING_COMMIT -> COMMITTED) with expires_at > now
                UUID commitId = UUID.randomUUID();
                long newRevVer = currentVer + 1;
                OffsetDateTime nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
                int consumed = tx.update("""
                    UPDATE recovery_review
                    SET status = 'COMMITTED',
                        commit_id = ?,
                        committed_at = ?,
                        committed_by_principal_id = ?,
                        version = ?,
                        updated_at = ?
                    WHERE tenant_id = ? AND id = ? AND version = ?
                      AND status = 'AUTHORIZED_PENDING_COMMIT' AND auth_digest = ?
                      AND expires_at > ?
                    """, commitId, nowOdt, actor.id(), newRevVer, nowOdt,
                    tenantId, reviewId, currentVer, storedAuthDigest, nowOdt);
                if (consumed != 1) {
                    throw new IncidentException(409, "REVIEW_CONSUME_CONFLICT", "Concurrent state change or expiry during review consume");
                }
                effectiveHook.onStage(CommitFaultPoint.AFTER_CONSUME_REVIEW);

                // 9. GiST-safe multi-appointment swap: FIRST deactivate ALL old active rows for ALL tasks in M
                for (PlanAssignmentView a : changed) {
                    var tRow = lockedTasks.get(a.taskId());
                    UUID holdId = (UUID) tRow.get("hold_id");
                    UUID itemId = (UUID) tRow.get("item_id");
                    tx.update("UPDATE resource_allocation SET active = false WHERE tenant_id = ? AND hold_id = ? AND item_id = ? AND active",
                        tenantId, holdId, itemId);
                    tx.update("UPDATE hold_item SET active = false WHERE tenant_id = ? AND hold_id = ? AND item_id = ? AND active",
                        tenantId, holdId, itemId);
                }
                effectiveHook.onStage(CommitFaultPoint.AFTER_EXIT_OLD_ACTIVE);

                // 10. Install ALL new hold_item & resource_allocation rows (PG GiST + V47 triggers remain 100% active!)
                int installedCount = 0;
                for (PlanAssignmentView a : changed) {
                    var tRow = lockedTasks.get(a.taskId());
                    UUID holdId = (UUID) tRow.get("hold_id");
                    UUID itemId = (UUID) tRow.get("item_id");
                    long patPreUs = toMicros(ts(tRow.get("service_start"))) - toMicros(ts(tRow.get("pat_start")));
                    long patPostUs = toMicros(ts(tRow.get("pat_end"))) - toMicros(ts(tRow.get("service_end")));
                    Instant newPatS = a.proposedStart().minusNanos(patPreUs * 1000L);
                    Instant newPatE = a.proposedEnd().plusNanos(patPostUs * 1000L);

                    tx.update("""
                        UPDATE hold_item
                        SET service_start = ?, service_end = ?, patient_span = tstzrange(?, ?, '[)'), active = true
                        WHERE tenant_id = ? AND hold_id = ? AND item_id = ?
                        """,
                        OffsetDateTime.ofInstant(a.proposedStart(), ZoneOffset.UTC),
                        OffsetDateTime.ofInstant(a.proposedEnd(), ZoneOffset.UTC),
                        OffsetDateTime.ofInstant(newPatS, ZoneOffset.UTC),
                        OffsetDateTime.ofInstant(newPatE, ZoneOffset.UTC),
                        tenantId, holdId, itemId);

                    tx.update("DELETE FROM resource_allocation WHERE tenant_id = ? AND hold_id = ? AND item_id = ?",
                        tenantId, holdId, itemId);
                    if (a.proposedUnits() != null) {
                        for (ResourceUnitMappingView u : a.proposedUnits()) {
                            tx.update("""
                                INSERT INTO resource_allocation(tenant_id, hold_id, item_id, resource_kind, parent_id, unit_id, span, active)
                                VALUES (?, ?, ?, ?, ?, ?, tstzrange(?, ?, '[)'), true)
                                """,
                                tenantId, holdId, itemId, u.resourceKind(), u.parentId(), u.unitId(),
                                OffsetDateTime.ofInstant(u.start(), ZoneOffset.UTC),
                                OffsetDateTime.ofInstant(u.end(), ZoneOffset.UTC));
                        }
                    }

                    syncItemReservations(tx, "stock_reservation", "consumable_id", tenantId, holdId, itemId,
                        newStockByTask.getOrDefault(a.taskId(), Map.of()), nowOdt);
                    syncItemReservations(tx, "quota_reservation", "bucket_id", tenantId, holdId, itemId,
                        newQuotaByTask.getOrDefault(a.taskId(), Map.of()), nowOdt);

                    installedCount++;
                    if (installedCount == 1) {
                        effectiveHook.onStage(CommitFaultPoint.AFTER_FIRST_NEW_INSTALL);
                    }
                }

                // 11. Conditional single net-delta update per stock/quota bucket
                for (BucketDelta bd : netDelta.bucketDeltas().values()) {
                    long delta = bd.netDelta();
                    if (delta == 0L) continue;
                    if (bd.bucketKey().startsWith("STOCK:")) {
                        UUID cid = UUID.fromString(bd.bucketKey().substring(6));
                        int u = tx.update("""
                            UPDATE stock_balance
                            SET reserved = reserved + ?, version = version + 1
                            WHERE tenant_id = ? AND consumable_id = ?
                              AND reserved + ? >= 0
                              AND reserved + consumed + ? <= (SELECT initial_quantity FROM consumable_resource WHERE tenant_id = ? AND id = ?)
                            """, delta, tenantId, cid, delta, delta, tenantId, cid);
                        if (u != 1) {
                            throw new IncidentException(409, "INSUFFICIENT_STOCK", "Conditional stock delta failed: " + cid);
                        }
                    } else if (bd.bucketKey().startsWith("QUOTA:")) {
                        UUID bid = UUID.fromString(bd.bucketKey().substring(6));
                        int u = tx.update("""
                            UPDATE quota_balance
                            SET general_held = general_held + ?, version = version + 1
                            WHERE tenant_id = ? AND bucket_id = ?
                              AND general_held + ? >= 0
                              AND general_held + general_used + ? <= (SELECT general_capacity FROM resource_quota_bucket WHERE tenant_id = ? AND id = ?)
                            """, delta, tenantId, bid, delta, delta, tenantId, bid);
                        if (u != 1) {
                            throw new IncidentException(409, "INSUFFICIENT_QUOTA", "Conditional quota delta failed: " + bid);
                        }
                    }
                }
                effectiveHook.onStage(CommitFaultPoint.AFTER_BALANCE_DELTA);

                // 12. Bump exam_task & appointment versions and write RECOVERY appointment_change history
                Map<UUID, List<PlanAssignmentView>> byAppt = new LinkedHashMap<>();
                for (PlanAssignmentView a : changed) {
                    byAppt.computeIfAbsent(a.appointmentId(), k -> new ArrayList<>()).add(a);
                }
                List<CommittedAppointmentVersion> committedAppts = new ArrayList<>();
                Map<UUID, UUID> changeIdByAppt = new LinkedHashMap<>();
                int apptIdx = 0;

                for (var entry : byAppt.entrySet()) {
                    UUID aid = entry.getKey();
                    List<PlanAssignmentView> apptTasks = entry.getValue();
                    var aRow = lockedAppts.get(aid);
                    long prevVer = ((Number) aRow.get("version")).longValue();
                    long newVer = prevVer + 1;
                    UUID holdId = (UUID) aRow.get("hold_id");
                    UUID patId = (UUID) aRow.get("patient_id");

                    List<UUID> changedTids = new ArrayList<>();
                    for (PlanAssignmentView a : apptTasks) {
                        var tRow = lockedTasks.get(a.taskId());
                        long tVer = ((Number) tRow.get("version")).longValue();
                        int tu = tx.update(
                            "UPDATE exam_task SET version = version + 1 WHERE tenant_id = ? AND id = ? AND version = ?",
                            tenantId, a.taskId(), tVer);
                        if (tu != 1) throw new IncidentException(409, "TASK_VERSION_CONFLICT", "Task version conflict: " + a.taskId());
                        changedTids.add(a.taskId());
                    }

                    int au = tx.update(
                        "UPDATE appointment SET version = ? WHERE tenant_id = ? AND id = ? AND version = ?",
                        newVer, tenantId, aid, prevVer);
                    if (au != 1) throw new IncidentException(409, "APPOINTMENT_VERSION_CONFLICT", "Appointment version conflict: " + aid);

                    UUID changeId = UUID.randomUUID();
                    changeIdByAppt.put(aid, changeId);
                    UUID sourcePlanId = (UUID) aRow.get("plan_id");
                    String preservedConstraints = resolvePreservedConstraintsInTx(tx, tenantId, aid, sourcePlanId);
                    List<Map<String, Object>> oldApptSlots = apptTasks.stream()
                        .map(a -> oldSlotByTask.get(a.taskId())).filter(Objects::nonNull).toList();
                    List<Map<String, Object>> newApptSlots = apptTasks.stream()
                        .map(a -> newSlotByTask.get(a.taskId())).filter(Objects::nonNull).toList();

                    tx.update("""
                        INSERT INTO appointment_change(
                            tenant_id, id, principal_id, patient_id, appointment_id, hold_id,
                            action, group_id, rank, expected_version, format_version,
                            old_snapshot, new_snapshot, constraints, affected_task_ids,
                            reason, plan_digest, created_at, expires_at, state, applied_at, result_version,
                            purpose, recovery_review_id, recovery_commit_id
                        ) VALUES (
                            ?, ?, ?, ?, ?, ?,
                            'RESCHEDULE', ?, ?, ?, 1,
                            ?::jsonb, ?::jsonb, ?::jsonb, ?::jsonb,
                            ?, ?, ?, ?, 'APPLIED', ?, ?,
                            'RECOVERY', ?, ?
                        )
                        """,
                        tenantId, changeId, actor.id(), patId, aid, holdId,
                        changeId, planRank, prevVer,
                        serialize(Map.of("reviewId", reviewId.toString(), "commitId", commitId.toString(), "slots", oldApptSlots)),
                        serialize(Map.of("reviewId", reviewId.toString(), "commitId", commitId.toString(), "slots", newApptSlots)),
                        preservedConstraints,
                        serialize(changedTids.stream().map(UUID::toString).toList()),
                        "RECOVERY_COMMIT:" + reviewId, verifiedPlanDigest,
                        nowOdt, OffsetDateTime.ofInstant(reviewExpiresAt, ZoneOffset.UTC),
                        nowOdt, newVer, reviewId, commitId);

                    committedAppts.add(new CommittedAppointmentVersion(aid, prevVer, newVer, changedTids));
                    apptIdx++;
                    if (apptIdx == 2) {
                        effectiveHook.onStage(CommitFaultPoint.AFTER_SECOND_APPOINTMENT);
                    }
                }
                effectiveHook.onStage(CommitFaultPoint.AFTER_CHANGE_HISTORY);

                // 13. Bump occupancy_day_version & emit Outbox events (UnitDayPlanChanged, AppointmentRescheduled,
                //     RecoveryBatchCommitted, and AT MOST ONE ResourcesReleased for genuine public net releases)
                for (SubjectDayKey dk : touchedDays) {
                    Long newDayVer = tx.queryForObject("""
                        INSERT INTO occupancy_day_version(tenant_id, subject_kind, subject_id, utc_day, version)
                        VALUES (?, ?, ?, ?, 1)
                        ON CONFLICT (tenant_id, subject_kind, subject_id, utc_day)
                        DO UPDATE SET version = occupancy_day_version.version + 1
                        RETURNING version
                        """, Long.class, tenantId, dk.subjectKind(), dk.subjectId(), dk.utcDay());
                    if ("UNIT".equals(dk.subjectKind()) && newDayVer != null) {
                        String evId = HoldEventEnvelope.unitDayPlanChangedEventId(tenantId, dk.subjectId(), dk.utcDay(), newDayVer);
                        outbox.append(tenantId.toString(), evId,
                            HoldEventEnvelope.unitDayPlanChanged(tenantId, dk.subjectId(), dk.utcDay(), newDayVer, now));
                    }
                }

                for (CommittedAppointmentVersion ca : committedAppts) {
                    UUID chId = changeIdByAppt.get(ca.appointmentId());
                    String evId = HoldEventEnvelope.appointmentRescheduledEventId(tenantId, ca.appointmentId(), ca.newVersion());
                    outbox.append(tenantId.toString(), evId,
                        HoldEventEnvelope.appointmentRescheduled(tenantId, ca.appointmentId(), chId,
                            ca.newVersion(), ca.changedTaskIds(), now));
                }

                outbox.append(tenantId.toString(), HoldEventEnvelope.recoveryBatchCommittedEventId(tenantId, commitId),
                    HoldEventEnvelope.recoveryBatchCommitted(tenantId, commitId, reviewId, revGen, newRevVer, committedAppts.size(), now));

                boolean emittedResourcesReleased = false;
                if (!netDelta.publicUnitReleases().isEmpty() || !netDelta.publicQuantityReleases().isEmpty()) {
                    List<Map<String, Object>> releasedUnits = new ArrayList<>();
                    for (var e : netDelta.publicUnitReleases().entrySet()) {
                        for (HalfOpenSpan sp : e.getValue()) {
                            releasedUnits.add(Map.of(
                                "unitId", e.getKey().id().toString(),
                                "start", Instant.ofEpochSecond(0, sp.startUs() * 1000L).toString(),
                                "end", Instant.ofEpochSecond(0, sp.endUs() * 1000L).toString()));
                        }
                    }
                    List<Map<String, Object>> releasedQtys = new ArrayList<>();
                    for (var e : netDelta.publicQuantityReleases().entrySet()) {
                        String key = e.getKey();
                        int sep = key.indexOf(':');
                        String kind = sep > 0 ? key.substring(0, sep) : "STOCK";
                        String bucketId = sep > 0 ? key.substring(sep + 1) : key;
                        releasedQtys.add(Map.of("kind", kind, "bucketId", bucketId, "quantity", e.getValue()));
                    }
                    var wms = tx.queryForList("SELECT last_seq FROM waitlist_tenant_seq WHERE tenant_id = ?", Long.class, tenantId);
                    long watermark = wms.isEmpty() ? 0L : wms.getFirst();
                    UUID primaryApptId = committedAppts.getFirst().appointmentId();
                    long primaryVer = committedAppts.getFirst().newVersion();
                    outbox.append(tenantId.toString(),
                        HoldEventEnvelope.resourcesReleasedEventId(tenantId, primaryApptId, commitId),
                        HoldEventEnvelope.resourcesReleased(tenantId, primaryApptId, commitId, primaryVer,
                            releasedUnits, releasedQtys, watermark, null, null, now));
                    emittedResourcesReleased = true;
                }
                effectiveHook.onStage(CommitFaultPoint.AFTER_OUTBOX);

                // 14. Persist commit receipt
                CommitReviewResult res = new CommitReviewResult(
                    200, commitId, reviewId, "COMMITTED", newRevVer, now, committedAppts, emittedResourcesReleased);
                insertCommitReceipt(tx, tenantId, actor.id(), idempotencyKey.toString(), reqDigest,
                    reviewId, storedAuthDigest, currentVer, newRevVer, null, 200, res);

                effectiveHook.onStage(CommitFaultPoint.BEFORE_COMMIT);
                return new TxOutcome(200, null, null, res);
            });

            var probe = timingProbe;
            if (probe != null && tLockAcquired[0] > 0L) {
                long tDone = System.nanoTime();
                probe.accept(new CommitTiming(
                    (tLockAcquired[0] - tEnter) / 1_000_000L,
                    (tDone - tLockAcquired[0]) / 1_000_000L));
            }
            if (outcome.errorCode() != null) {
                throw new IncidentException(outcome.httpStatus(), outcome.errorCode(), outcome.errorMessage());
            }
            return outcome.body();
        } catch (IdentityService.ClockUncertain cu) {
            throw new IncidentException(503, "CLOCK_UNCERTAIN", cu.getMessage());
        } catch (DataIntegrityViolationException dive) {
            String msg = dive.getMessage() != null ? dive.getMessage() : "";
            if (msg.contains("23P01") || msg.contains("exclusion") || msg.contains("booking_span_guard")) {
                throw new IncidentException(409, "RESOURCE_OR_PATIENT_CONFLICT",
                    "Concurrent booking/waitlist/actual-usage conflict prevented atomic commit");
            }
            throw new IncidentException(409, "CONCURRENT_CONFLICT", "Concurrent commit conflict");
        }
    }

    // ---- Internal Helpers ----

    private record SubjectDayKey(String subjectKind, UUID subjectId, LocalDate utcDay) implements Comparable<SubjectDayKey> {
        @Override
        public int compareTo(SubjectDayKey o) {
            int c = subjectKind.compareTo(o.subjectKind);
            if (c != 0) return c;
            c = subjectId.compareTo(o.subjectId);
            return c != 0 ? c : utcDay.compareTo(o.utcDay);
        }
    }

    private static void addUtcDays(Set<SubjectDayKey> days, String kind, UUID id, Instant start, Instant end) {
        LocalDate d = start.atZone(ZoneOffset.UTC).toLocalDate();
        LocalDate endDay = end.minusNanos(1).atZone(ZoneOffset.UTC).toLocalDate();
        while (!d.isAfter(endDay)) {
            days.add(new SubjectDayKey(kind, id, d));
            d = d.plusDays(1);
        }
    }

    public static String resolvePreservedConstraintsInTx(JdbcTemplate tx, UUID tenantId, UUID appointmentId, UUID sourcePlanId) {
        // D-M08-01 §1 P1: Order strictly by authoritative appointment result_version DESC (never applied_at or random UUID).
        // If any APPLIED RESCHEDULE exists, NEVER silently downgrade to a looser initial schedule_plan constraint when missing/empty!
        var latestChanges = tx.queryForList("""
            SELECT constraints::text AS c
            FROM appointment_change
            WHERE tenant_id = ? AND appointment_id = ? AND state = 'APPLIED' AND action = 'RESCHEDULE'
            ORDER BY result_version DESC, id::text DESC
            LIMIT 1
            """, tenantId, appointmentId);
        if (!latestChanges.isEmpty()) {
            String c = (String) latestChanges.getFirst().get("c");
            return (c == null || c.isBlank()) ? "{}" : c;
        }
        if (sourcePlanId != null) {
            var planRows = tx.queryForList(
                "SELECT constraints::text AS c FROM schedule_plan WHERE tenant_id = ? AND id = ?",
                tenantId, sourcePlanId);
            if (!planRows.isEmpty()) {
                String c = (String) planRows.getFirst().get("c");
                if (c != null && !c.isBlank()) {
                    return c;
                }
            }
        }
        return "{}";
    }

    private static void syncItemReservations(JdbcTemplate tx, String table, String keyCol,
                                             UUID tenantId, UUID holdId, UUID itemId,
                                             Map<UUID, Long> newQty, OffsetDateTime nowOdt) {
        tx.update("UPDATE " + table + " SET released_at = ? WHERE tenant_id = ? AND hold_id = ? AND item_id = ? AND released_at IS NULL AND consumed_at IS NULL",
            nowOdt, tenantId, holdId, itemId);
        for (var e : newQty.entrySet()) {
            if (e.getValue() <= 0) continue;
            // NEVER reactivate rows where consumed_at IS NOT NULL (§25.1)
            int updated = tx.update(
                "UPDATE " + table + " SET quantity = ?, released_at = NULL " +
                    "WHERE tenant_id = ? AND hold_id = ? AND item_id = ? AND " + keyCol + " = ? AND consumed_at IS NULL",
                e.getValue(), tenantId, holdId, itemId, e.getKey());
            if (updated == 0) {
                tx.update(
                    "INSERT INTO " + table + "(tenant_id, hold_id, item_id, " + keyCol + ", quantity, released_at, consumed_at) " +
                        "VALUES (?, ?, ?, ?, ?, NULL, NULL)",
                    tenantId, holdId, itemId, e.getKey(), e.getValue());
            }
        }
    }

    private static boolean isEffectivelyChanged(PlanAssignmentView a) {
        if (a.unresolved()) return false;
        if (!Objects.equals(a.originalStart(), a.proposedStart())) return true;
        List<String> orig = a.originalUnits() == null ? List.of()
            : a.originalUnits().stream().map(u -> u.resourceKind() + ":" + u.unitId()).sorted().toList();
        List<String> prop = a.proposedUnits() == null ? List.of()
            : a.proposedUnits().stream().map(u -> u.resourceKind() + ":" + u.unitId()).sorted().toList();
        return !orig.equals(prop);
    }

    private static boolean isActiveOperatorInDept(JdbcTemplate tx, UUID tenantId, UUID principalId, UUID deptId) {
        var rows = tx.queryForList("""
            SELECT p.active AS p_active, s.active AS s_active, s.department_id
            FROM principal p
            JOIN staff_member s ON s.tenant_id = p.tenant_id AND s.id = p.staff_id
            JOIN principal_role pr ON pr.tenant_id = p.tenant_id AND pr.principal_id = p.id AND pr.role = 'OPERATOR'
            WHERE p.tenant_id = ? AND p.id = ?
            """, tenantId, principalId);
        if (rows.isEmpty()) return false;
        var r = rows.getFirst();
        return Boolean.TRUE.equals(r.get("p_active"))
            && Boolean.TRUE.equals(r.get("s_active"))
            && deptId.equals(r.get("department_id"));
    }

    private static long closeReviewTerminal(JdbcTemplate tx, UUID tenantId, UUID reviewId, long curVer,
                                            String status, String reason, Instant now) {
        long nextVer = curVer + 1;
        OffsetDateTime odt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        tx.update("""
            UPDATE recovery_review
            SET status = ?, reason_code = ?, closed_at = ?, version = ?, updated_at = ?
            WHERE tenant_id = ? AND id = ? AND version = ?
            """, status, reason, odt, nextVer, odt, tenantId, reviewId, curVer);
        String cTerm = "EXPIRED".equals(status) ? "EXPIRED" : "SUPERSEDED";
        tx.update("UPDATE recovery_consent SET decision = ?, updated_at = ? WHERE tenant_id = ? AND review_id = ? AND decision = 'PENDING'",
            cTerm, odt, tenantId, reviewId);
        return nextVer;
    }

    private CommitReviewResult findCommitReceipt(JdbcTemplate tx, UUID tenantId, UUID principalId, String key, String reqDigest) {
        var rows = tx.queryForList("""
            SELECT request_digest, http_status, response_body::text AS body
            FROM recovery_decision
            WHERE tenant_id = ? AND principal_id = ? AND operation_type = 'COMMIT_RECOVERY_REVIEW' AND idempotency_key = ?
            """, tenantId, principalId, key);
        if (rows.isEmpty()) return null;
        var r = rows.getFirst();
        if (!reqDigest.equals(r.get("request_digest"))) {
            throw new IncidentException(409, "IDEMPOTENCY_CONFLICT", "Idempotency-Key reused with different payload");
        }
        int status = ((Number) r.get("http_status")).intValue();
        if (status >= 400) {
            Map<String, Object> err = deserialize((String) r.get("body"), new TypeReference<Map<String, Object>>() {});
            throw new IncidentException(status, Objects.toString(err.get("code"), "IDEMPOTENT_ERROR"),
                Objects.toString(err.get("message"), "Previous commit failed"));
        }
        return deserialize((String) r.get("body"), CommitReviewResult.class);
    }

    private void insertCommitReceipt(JdbcTemplate tx, UUID tenantId, UUID principalId, String key, String reqDigest,
                                     UUID reviewId, String authDigest, long verBefore, long verAfter,
                                     String reasonCode, int httpStatus, Object body) {
        tx.update("""
            INSERT INTO recovery_decision(
                tenant_id, principal_id, operation_type, idempotency_key, request_digest,
                review_id, consent_id, auth_or_view_digest, action,
                object_version_before, object_version_after, decision_version,
                reason_code, http_status, response_body, created_at
            ) VALUES (?, ?, 'COMMIT_RECOVERY_REVIEW', ?, ?, ?, NULL, ?, 'COMMIT', ?, ?, ?, ?, ?, ?::jsonb, clock_timestamp())
            """, tenantId, principalId, key, reqDigest, reviewId, authDigest,
            verBefore, verAfter, verAfter, reasonCode, httpStatus, serialize(body));
    }

    private static String computePatientViewDigest(String authDigest, UUID patientId,
                                                   List<PatientChangeItemView> items, Instant expiresAt) {
        StringBuilder sb = new StringBuilder();
        sb.append("PATIENT_VIEW_V1|").append(authDigest).append('|').append(patientId)
            .append('|').append(expiresAt.getEpochSecond()).append('.').append(expiresAt.getNano());
        for (PatientChangeItemView item : items) {
            sb.append('|').append(item.appointmentId()).append(':').append(item.taskId())
                .append(':').append(item.examCode()).append(':').append(item.examName())
                .append(':').append(item.changed()).append(':').append(item.originalStart())
                .append("->").append(item.proposedStart()).append("..").append(item.proposedEnd())
                .append(':').append(String.join(",", item.originalResources()))
                .append("->").append(String.join(",", item.proposedResources()));
        }
        return sha256(sb.toString());
    }

    private static Instant dbNowMicros(JdbcTemplate tx) {
        OffsetDateTime odt = tx.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class);
        if (odt == null) {
            throw new IdentityService.ClockUncertain(0L, Instant.EPOCH, Instant.EPOCH, "RecoveryPublishService.dbNow");
        }
        return CanonicalHoldPlan.truncateToMicros(odt.toInstant());
    }

    private static long toMicros(Instant i) {
        return Math.addExact(Math.multiplyExact(i.getEpochSecond(), 1_000_000L), i.getNano() / 1_000L);
    }

    private static Instant ts(Object val) {
        if (val == null) return null;
        if (val instanceof Instant i) return i;
        if (val instanceof Timestamp t) return t.toInstant();
        if (val instanceof OffsetDateTime odt) return odt.toInstant();
        return Instant.parse(val.toString());
    }

    private String serialize(Object obj) {
        try {
            return mapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException("JSON serialization failed", e);
        }
    }

    private <T> T deserialize(String json, Class<T> type) {
        try {
            return mapper.readValue(json, type);
        } catch (Exception e) {
            throw new IllegalStateException("JSON deserialization failed", e);
        }
    }

    private <T> T deserialize(String json, TypeReference<T> type) {
        try {
            return mapper.readValue(json, type);
        } catch (Exception e) {
            throw new IllegalStateException("JSON deserialization failed", e);
        }
    }

    private static String sha256(String... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (String p : parts) {
                byte[] b = (p == null ? "" : p).getBytes(StandardCharsets.UTF_8);
                md.update((byte) ((b.length >>> 24) & 0xff));
                md.update((byte) ((b.length >>> 16) & 0xff));
                md.update((byte) ((b.length >>> 8) & 0xff));
                md.update((byte) (b.length & 0xff));
                md.update(b);
            }
            byte[] d = md.digest();
            StringBuilder hex = new StringBuilder(d.length * 2);
            for (byte x : d) {
                hex.append(Character.forDigit((x >>> 4) & 0xf, 16));
                hex.append(Character.forDigit(x & 0xf, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
