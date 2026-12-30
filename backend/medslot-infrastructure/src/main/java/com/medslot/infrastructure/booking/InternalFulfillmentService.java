package com.medslot.infrastructure.booking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.infrastructure.availability.AvailabilityFacts.*;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.*;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Isolated PostgreSQL internal Fulfillment service (r4 §9.5, ADR-002 r4 limited decision):
 * - Patient checkIn (SCHEDULED -> WAITING)
 * - Authorized assigned EXAM_STAFF start (WAITING -> IN_SERVICE + irreversible reservation->consumed transition + open actual_usage)
 * - Authorized assigned EXAM_STAFF complete (IN_SERVICE -> COMPLETED + protected_until tail + plan logical release)
 * - Authorized appointment progress & assigned task read queries.
 * NOT registered as a Spring production bean or HTTP endpoint.
 */
public final class InternalFulfillmentService {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String OP_CHECK_IN = "CHECK_IN";
    private static final String OP_START = "START";
    private static final String OP_COMPLETE = "COMPLETE";

    public record TaskCommand(UUID taskId, long expectedTaskVersion, UUID idempotencyKey) {
        public TaskCommand {
            if (taskId == null || expectedTaskVersion < 1 || idempotencyKey == null) {
                throw new HoldException(ErrorCode.INVALID_INPUT, "invalid task command");
            }
        }
    }

    public record TaskStateResult(
        UUID taskId,
        UUID appointmentId,
        UUID itemId,
        String taskStatus,
        long taskVersion,
        String appointmentStatus,
        long appointmentVersion,
        Instant eventTimestamp,
        String recoveryStatus,
        String recoveryReason,
        boolean replayed
    ) {}

    public record AppointmentProgress(
        UUID appointmentId,
        UUID holdId,
        String status,
        long version,
        int completedCount,
        int totalCount,
        Instant confirmedAt,
        Instant completedAt,
        List<TaskProgress> tasks
    ) {}

    public record TaskProgress(
        UUID taskId,
        UUID itemId,
        UUID departmentId,
        String status,
        long version,
        Instant checkedInAt,
        Instant startedAt,
        Instant endedAt,
        Instant patientProtectedUntil,
        String recoveryStatus,
        String recoveryReason
    ) {}

    public enum FulfillmentFaultPoint {
        NONE,
        AFTER_START_USAGE, AFTER_START_BALANCE, AFTER_START_RECEIPT, AFTER_START_OUTBOX,
        AFTER_COMPLETE_USAGE, AFTER_COMPLETE_AGGREGATE, AFTER_COMPLETE_RECEIPT, AFTER_COMPLETE_OUTBOX
    }

    @FunctionalInterface
    public interface FulfillmentHook {
        void onStage(FulfillmentFaultPoint point);
    }

    private final IdentityService identity;
    private final TransactionalOutbox outbox;

    public InternalFulfillmentService(DataSource dataSource, IdentityService identity) {
        this.identity = Objects.requireNonNull(identity);
        this.outbox = new TransactionalOutbox(Objects.requireNonNull(dataSource));
    }

    public TaskStateResult checkIn(Actor patientActor, UUID tenantId, TaskCommand command) {
        if (patientActor == null || tenantId == null || command == null) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "missing checkIn parameter");
        }
        String reqDigest = CanonicalHoldPlan.operationRequestDigest(
            tenantId, patientActor.id(), OP_CHECK_IN, command.taskId(), command.expectedTaskVersion(), null);
        try {
            return identity.withPatientHoldTransaction(patientActor, tenantId, ctx -> {
                var jdbc = ctx.jdbc();
                var self = ctx.identity();

                var task = lockTask(jdbc, tenantId, command.taskId());
                if (!task.patientId().equals(self.patientId())) {
                    throw new HoldException(ErrorCode.UNAUTHORIZED, "task does not belong to patient");
                }
                var replayed = checkTaskReceipt(jdbc, tenantId, self.principalId(), OP_CHECK_IN, command.idempotencyKey(), reqDigest);
                if (replayed.isPresent()) return replayed.get();
                if (!"SCHEDULED".equals(task.status())) {
                    throw new HoldException(ErrorCode.INVALID_STATE, "task is not SCHEDULED: " + task.status());
                }
                if (task.version() != command.expectedTaskVersion()) {
                    throw new HoldException(ErrorCode.STALE, "task version mismatch");
                }
                lockAppointment(jdbc, tenantId, task.appointmentId());

                Instant now = CanonicalHoldPlan.truncateToMicros(
                    jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
                var nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

                var noticeBefore=com.medslot.infrastructure.notification.DelayEstimateNotificationSupport.capture(jdbc,tenantId,task.appointmentId(),task.id());
                long newTaskVer = task.version() + 1;
                jdbc.update("""
                    UPDATE exam_task SET status = 'WAITING', checked_in_at = ?, version = ?
                    WHERE tenant_id = ? AND id = ? AND status = 'SCHEDULED' AND version = ?
                    """, nowOdt, newTaskVer, tenantId, task.id(), task.version());

                var apptState = deriveAndUpdateAppointment(jdbc, tenantId, task.appointmentId(), nowOdt);
                WaitlistDeltaSupport.revokePendingChangeWaitlistForAppointmentInTx(
                    jdbc, outbox, tenantId, task.appointmentId(), "APPOINTMENT_CHECKED_IN", now, true);
                writeTaskReceipt(jdbc, tenantId, self.principalId(), OP_CHECK_IN, command.idempotencyKey(),
                    reqDigest, task.holdId(), task.id(), newTaskVer, now, nowOdt);
                outbox.append(tenantId.toString(),
                    HoldEventEnvelope.taskCheckedInEventId(tenantId, task.id(), newTaskVer),
                    HoldEventEnvelope.taskCheckedIn(tenantId, task.id(), task.appointmentId(), newTaskVer, now));

                com.medslot.infrastructure.notification.DelayEstimateNotificationSupport.changedInTx(jdbc,outbox,tenantId,task.appointmentId(),task.id(),noticeBefore);
                return new TaskStateResult(task.id(), task.appointmentId(), task.itemId(), "WAITING", newTaskVer,
                    apptState.status(), apptState.version(), now, task.recoveryStatus(), task.recoveryReason(), false);
            });
        } catch (HoldException hex) {
            throw hex;
        } catch (IdentityService.Denied denied) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "patient authorization failed", denied);
        }
    }

    public TaskStateResult start(Actor staffActor, UUID tenantId, TaskCommand command) {
        return start(staffActor, tenantId, command, p -> {});
    }

    public TaskStateResult start(Actor staffActor, UUID tenantId, TaskCommand command, FulfillmentHook hook) {
        if (staffActor == null || tenantId == null || command == null) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "missing start parameter");
        }
        FulfillmentHook cb = hook == null ? p -> {} : hook;
        String reqDigest = CanonicalHoldPlan.operationRequestDigest(
            tenantId, staffActor.id(), OP_START, command.taskId(), command.expectedTaskVersion(), null);
        try {
            return identity.withExamStaffTransaction(staffActor, tenantId, ctx -> {
                var jdbc = ctx.jdbc();
                var self = ctx.identity();

                var task = lockTask(jdbc, tenantId, command.taskId());
                verifyAssignedStaff(jdbc, tenantId, task, self.departmentId(), ctx.staffResourceId());
                var replayed = checkTaskReceipt(jdbc, tenantId, self.principalId(), OP_START, command.idempotencyKey(), reqDigest);
                if (replayed.isPresent()) return replayed.get();
                if (!"WAITING".equals(task.status())) {
                    throw new HoldException(ErrorCode.INVALID_STATE, "task is not WAITING: " + task.status());
                }
                if (task.version() != command.expectedTaskVersion()) {
                    throw new HoldException(ErrorCode.STALE, "task version mismatch");
                }
                lockAppointment(jdbc, tenantId, task.appointmentId());

                // Load hold_item, allocations, and frozen rule payload.
                var holdItem = jdbc.queryForMap("""
                    SELECT order_id, order_revision, service_start, service_end,
                           lower(patient_span) AS p_start, upper(patient_span) AS p_end
                    FROM hold_item WHERE tenant_id = ? AND hold_id = ? AND item_id = ?
                    """, tenantId, task.holdId(), task.itemId());
                UUID orderId = (UUID) holdItem.get("order_id");
                long orderRev = ((Number) holdItem.get("order_revision")).longValue();
                Instant plannedStart = ((java.sql.Timestamp) holdItem.get("service_start")).toInstant();
                Instant plannedEnd = ((java.sql.Timestamp) holdItem.get("service_end")).toInstant();

                var allocs = jdbc.query("""
                    SELECT resource_kind, parent_id, unit_id, lower(span), upper(span)
                    FROM resource_allocation
                    WHERE tenant_id = ? AND hold_id = ? AND item_id = ? AND active
                    ORDER BY unit_id
                    """, (rs, n) -> new AllocRow(
                        rs.getString(1), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                        rs.getObject(4, OffsetDateTime.class).toInstant(),
                        rs.getObject(5, OffsetDateTime.class).toInstant()),
                    tenantId, task.holdId(), task.itemId());
                if (allocs.isEmpty()) throw new HoldException(ErrorCode.INVALID_STATE, "no active resource allocations");

                var frozen = readFrozenTiming(jdbc, tenantId, orderId, orderRev, task.itemId());

                // Check V38 prerequisites: every prerequisite task must be COMPLETED and compute lower bound L.
                Instant lowerBound = plannedStart.isAfter(task.checkedInAt()) ? plannedStart : task.checkedInAt();
                var deps = jdbc.query("""
                    SELECT d.prerequisite_item_id, d.min_gap_seconds, t.status, t.ended_at
                    FROM exam_order_dependency d
                    JOIN exam_task t ON (t.tenant_id, t.hold_id, t.item_id) = (d.tenant_id, ?, d.prerequisite_item_id)
                    WHERE d.tenant_id = ? AND d.order_id = ? AND d.revision = ? AND d.item_id = ?
                    """, (rs, n) -> new Object[]{
                        rs.getObject(1, UUID.class), rs.getInt(2), rs.getString(3),
                        rs.getObject(4, OffsetDateTime.class)
                    }, task.holdId(), tenantId, orderId, orderRev, task.itemId());
                for (var dep : deps) {
                    String depStatus = (String) dep[2];
                    OffsetDateTime depEndOdt = (OffsetDateTime) dep[3];
                    if (!"COMPLETED".equals(depStatus) || depEndOdt == null) {
                        throw new HoldException(ErrorCode.DEPENDENCY_NOT_READY, "prerequisite task not COMPLETED");
                    }
                    Instant minFromDep = depEndOdt.toInstant().plusSeconds((Integer) dep[1]);
                    if (minFromDep.isAfter(lowerBound)) lowerBound = minFromDep;
                }

                // Sample database clock AFTER locks: L <= t < plannedEnd.
                Instant now = CanonicalHoldPlan.truncateToMicros(
                    jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
                if (now.isBefore(lowerBound)) {
                    throw new HoldException(ErrorCode.DEPENDENCY_NOT_READY,
                        "current time " + now + " is before earliest allowed start " + lowerBound);
                }
                if (!now.isBefore(plannedEnd)) {
                    throw new HoldException(ErrorCode.INVALID_STATE,
                        "current time " + now + " is at or past planned service end " + plannedEnd);
                }
                var nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

                // Revoke THIS appointment's own pending CHANGE waitlist offer BEFORE checking booking_span_guard
                // so our own revocable delta does not self-block, while any third-party WAITLIST_DELTA still blocks (§3).
                WaitlistDeltaSupport.revokePendingChangeWaitlistForAppointmentInTx(
                    jdbc, outbox, tenantId, task.appointmentId(), "APPOINTMENT_STARTED", now, true);

                // Predicted full intervals [t - before, t + duration + after) for patient and every unit (cleanup c only, NEVER buffer b).
                Instant predPatientStart = now.minusSeconds(frozen.patientBefore());
                Instant predPatientEnd = now.plusSeconds(frozen.durationSeconds() + frozen.patientAfter());

                // Check patient actual usage and ALL active plan + third-party WAITLIST_DELTA overlaps via booking_span_guard.
                Integer pActual = jdbc.queryForObject("""
                    SELECT count(*) FROM exam_task
                    WHERE tenant_id = ? AND patient_id = ? AND id <> ? AND patient_actual_span IS NOT NULL
                      AND patient_actual_span && tstzrange(?, ?, '[)')
                    """, Integer.class, tenantId, task.patientId(), task.id(),
                    OffsetDateTime.ofInstant(predPatientStart, ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(predPatientEnd, ZoneOffset.UTC));
                if (pActual != null && pActual > 0) {
                    throw new HoldException(ErrorCode.USAGE_BUSY, "patient has conflicting actual usage");
                }
                Integer pGuardOverlap = jdbc.queryForObject("""
                    SELECT count(*) FROM booking_span_guard
                    WHERE tenant_id = ? AND subject_kind = 'PATIENT' AND subject_id = ?
                      AND NOT (source_kind = 'HOLD_ITEM' AND hold_id = ? AND item_id = ?)
                      AND span && tstzrange(?, ?, '[)')
                    """, Integer.class, tenantId, task.patientId(), task.holdId(), task.itemId(),
                    OffsetDateTime.ofInstant(predPatientStart, ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(predPatientEnd, ZoneOffset.UTC));
                if (pGuardOverlap != null && pGuardOverlap > 0) {
                    throw new HoldException(ErrorCode.RESOURCE_CONFLICT, "predicted patient span overlaps another scheduled item or waitlist delta");
                }

                // Check current resource safety (AVAILABLE, staff active) and conflicts for every allocated unit.
                var usageSubjects = new TreeSet<>(UsageSubjectKey.ORDER);
                usageSubjects.add(new UsageSubjectKey("PATIENT", task.patientId()));
                for (var a : allocs) {
                    usageSubjects.add(new UsageSubjectKey("UNIT", a.unitId()));
                    checkCurrentResourceSafety(jdbc, tenantId, a.resourceKind(), a.parentId());
                    int before = frozen.beforeFor(a.resourceKind());
                    int after = frozen.afterFor(a.resourceKind());
                    Instant predStart = now.minusSeconds(before);
                    Instant predEnd = now.plusSeconds(frozen.durationSeconds() + after);

                    Integer uActual = jdbc.queryForObject("""
                        SELECT count(*) FROM actual_usage
                        WHERE tenant_id = ? AND unit_id = ?
                          AND usage_span && tstzrange(?, ?, '[)')
                        """, Integer.class, tenantId, a.unitId(),
                        OffsetDateTime.ofInstant(predStart, ZoneOffset.UTC),
                        OffsetDateTime.ofInstant(predEnd, ZoneOffset.UTC));
                    if (uActual != null && uActual > 0) {
                        throw new HoldException(ErrorCode.USAGE_BUSY, "unit " + a.unitId() + " has conflicting actual_usage");
                    }
                    Integer uGuardOverlap = jdbc.queryForObject("""
                        SELECT count(*) FROM booking_span_guard
                        WHERE tenant_id = ? AND subject_kind = 'UNIT' AND subject_id = ?
                          AND NOT (source_kind = 'RESOURCE_ALLOCATION' AND hold_id = ? AND item_id = ?)
                          AND span && tstzrange(?, ?, '[)')
                        """, Integer.class, tenantId, a.unitId(), task.holdId(), task.itemId(),
                        OffsetDateTime.ofInstant(predStart, ZoneOffset.UTC),
                        OffsetDateTime.ofInstant(predEnd, ZoneOffset.UTC));
                    if (uGuardOverlap != null && uGuardOverlap > 0) {
                        throw new HoldException(ErrorCode.RESOURCE_CONFLICT, "predicted unit span overlaps another scheduled allocation or waitlist delta");
                    }
                    // Check maintenance conflict on predicted span.
                    Integer maint = jdbc.queryForObject("""
                        SELECT count(*) FROM resource_maintenance
                        WHERE tenant_id = ? AND resource_kind = ? AND resource_id = ?
                          AND starts_at < ? AND ends_at > ?
                        """, Integer.class, tenantId, a.resourceKind(), a.parentId(),
                        OffsetDateTime.ofInstant(predEnd, ZoneOffset.UTC),
                        OffsetDateTime.ofInstant(predStart, ZoneOffset.UTC));
                    if (maint != null && maint > 0) {
                        throw new HoldException(ErrorCode.RESOURCE_CONFLICT, "resource under maintenance during predicted span");
                    }
                    // Check full predicted span is contained in current OPEN - BREAK calendar windows.
                    Boolean covered = jdbc.queryForObject("""
                        WITH open_mr AS (
                            SELECT COALESCE(range_agg(tstzrange(w.starts_at, w.ends_at, '[)')), '{}'::tstzmultirange) AS mr
                            FROM resource_calendar_window w
                            JOIN resource_calendar c ON (c.tenant_id, c.id) = (w.tenant_id, w.calendar_id)
                            WHERE c.tenant_id = ? AND c.resource_kind = ? AND c.resource_id = ? AND w.window_kind = 'OPEN'
                              AND w.starts_at < ? AND w.ends_at > ?
                        ),
                        break_mr AS (
                            SELECT COALESCE(range_agg(tstzrange(w.starts_at, w.ends_at, '[)')), '{}'::tstzmultirange) AS mr
                            FROM resource_calendar_window w
                            JOIN resource_calendar c ON (c.tenant_id, c.id) = (w.tenant_id, w.calendar_id)
                            WHERE c.tenant_id = ? AND c.resource_kind = ? AND c.resource_id = ? AND w.window_kind = 'BREAK'
                              AND w.starts_at < ? AND w.ends_at > ?
                        )
                        SELECT tstzrange(?, ?, '[)') <@ ((SELECT mr FROM open_mr) - (SELECT mr FROM break_mr))
                        """, Boolean.class,
                        tenantId, a.resourceKind(), a.parentId(),
                        OffsetDateTime.ofInstant(predEnd, ZoneOffset.UTC), OffsetDateTime.ofInstant(predStart, ZoneOffset.UTC),
                        tenantId, a.resourceKind(), a.parentId(),
                        OffsetDateTime.ofInstant(predEnd, ZoneOffset.UTC), OffsetDateTime.ofInstant(predStart, ZoneOffset.UTC),
                        OffsetDateTime.ofInstant(predStart, ZoneOffset.UTC), OffsetDateTime.ofInstant(predEnd, ZoneOffset.UTC));
                    if (!Boolean.TRUE.equals(covered)) {
                        throw new HoldException(ErrorCode.RESOURCE_CONFLICT, "predicted span outside OPEN-BREAK calendar for " + a.resourceKind() + " " + a.parentId());
                    }
                }
                verifyCurrentSafetyRelationsAndQuotaDay(jdbc, tenantId, task, orderId, orderRev, allocs, now);

                // Transition exam_task -> IN_SERVICE (full safety gate passed; clear AT_RISK only here, never on check-in)
                long newTaskVer = task.version() + 1;
                int taskUpd = jdbc.update("""
                    UPDATE exam_task
                    SET status = 'IN_SERVICE', started_at = ?, started_by = ?,
                        recovery_status = 'NONE', recovery_reason = NULL, recovery_source_task_id = NULL,
                        version = ?
                    WHERE tenant_id = ? AND id = ? AND status = 'WAITING' AND version = ?
                    """, nowOdt, self.principalId(), newTaskVer, tenantId, task.id(), task.version());
                if (taskUpd != 1) throw new HoldException(ErrorCode.STALE, "task state changed concurrently");

                for (var a : allocs) {
                    jdbc.update("""
                        INSERT INTO actual_usage(tenant_id,task_id,hold_id,item_id,unit_id,started_at,ended_at,protected_until)
                        VALUES (?,?,?,?,?,?,NULL,NULL)
                        """, tenantId, task.id(), task.holdId(), task.itemId(), a.unitId(), nowOdt);
                }
                cb.onStage(FulfillmentFaultPoint.AFTER_START_USAGE);

                // Irreversible reservation -> consumed transition for THIS item only (r4 §9.6.1 B: F unchanged!).
                var stockRes = jdbc.query("""
                    SELECT consumable_id, quantity FROM stock_reservation
                    WHERE tenant_id = ? AND hold_id = ? AND item_id = ? AND released_at IS NULL AND consumed_at IS NULL
                    ORDER BY consumable_id
                    """, (rs, n) -> new Object[]{rs.getObject(1, UUID.class), rs.getLong(2)},
                    tenantId, task.holdId(), task.itemId());
                for (var sr : stockRes) {
                    UUID cid = (UUID) sr[0];
                    long q = (Long) sr[1];
                    int u = jdbc.update("""
                        UPDATE stock_balance
                        SET reserved = reserved - ?, consumed = consumed + ?, version = version + 1
                        WHERE tenant_id = ? AND consumable_id = ? AND reserved >= ?
                        """, q, q, tenantId, cid, q);
                    if (u != 1) throw new HoldException(ErrorCode.CONFLICT, "failed stock reserved->consumed for " + cid);
                }
                jdbc.update("""
                    UPDATE stock_reservation SET consumed_at = ?
                    WHERE tenant_id = ? AND hold_id = ? AND item_id = ? AND released_at IS NULL AND consumed_at IS NULL
                    """, nowOdt, tenantId, task.holdId(), task.itemId());

                var quotaRes = jdbc.query("""
                    SELECT bucket_id, quantity FROM quota_reservation
                    WHERE tenant_id = ? AND hold_id = ? AND item_id = ? AND released_at IS NULL AND consumed_at IS NULL
                    ORDER BY bucket_id
                    """, (rs, n) -> new Object[]{rs.getObject(1, UUID.class), rs.getLong(2)},
                    tenantId, task.holdId(), task.itemId());
                for (var qr : quotaRes) {
                    UUID bid = (UUID) qr[0];
                    long q = (Long) qr[1];
                    int u = jdbc.update("""
                        UPDATE quota_balance
                        SET general_held = general_held - ?, general_used = general_used + ?, version = version + 1
                        WHERE tenant_id = ? AND bucket_id = ? AND general_held >= ?
                        """, q, q, tenantId, bid, q);
                    if (u != 1) throw new HoldException(ErrorCode.CONFLICT, "failed quota held->used for " + bid);
                }
                jdbc.update("""
                    UPDATE quota_reservation SET consumed_at = ?
                    WHERE tenant_id = ? AND hold_id = ? AND item_id = ? AND released_at IS NULL AND consumed_at IS NULL
                    """, nowOdt, tenantId, task.holdId(), task.itemId());
                cb.onStage(FulfillmentFaultPoint.AFTER_START_BALANCE);

                // Increment usage_subject_version for patient and all units.
                for (var subj : usageSubjects) {
                    bumpUsageSubjectVersion(jdbc, tenantId, subj);
                }

                var apptState = deriveAndUpdateAppointment(jdbc, tenantId, task.appointmentId(), nowOdt);
                writeTaskReceipt(jdbc, tenantId, self.principalId(), OP_START, command.idempotencyKey(),
                    reqDigest, task.holdId(), task.id(), newTaskVer, now, nowOdt);
                cb.onStage(FulfillmentFaultPoint.AFTER_START_RECEIPT);

                outbox.append(tenantId.toString(),
                    HoldEventEnvelope.taskStartedEventId(tenantId, task.id(), newTaskVer),
                    HoldEventEnvelope.taskStarted(tenantId, task.id(), task.appointmentId(), newTaskVer, now));
                FulfillmentReadSupport.enqueueDelayScanInTx(
                    jdbc, tenantId, task.id(), newTaskVer, now, now.plusSeconds(frozen.durationSeconds()));
                cb.onStage(FulfillmentFaultPoint.AFTER_START_OUTBOX);

                return new TaskStateResult(task.id(), task.appointmentId(), task.itemId(), "IN_SERVICE", newTaskVer,
                    apptState.status(), apptState.version(), now, "NONE", null, false);
            });
        } catch (HoldException hex) {
            throw hex;
        } catch (IdentityService.Denied denied) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "exam staff authorization failed", denied);
        } catch (DataAccessException dae) {
            String state = sqlState(dae);
            if ("23P01".equals(state) || "23505".equals(state)) {
                throw new HoldException(ErrorCode.USAGE_BUSY, "actual usage exclusion conflict (" + state + ")", dae);
            }
            throw dae;
        }
    }

    public TaskStateResult complete(Actor staffActor, UUID tenantId, TaskCommand command) {
        return complete(staffActor, tenantId, command, p -> {});
    }

    public TaskStateResult complete(Actor staffActor, UUID tenantId, TaskCommand command, FulfillmentHook hook) {
        if (staffActor == null || tenantId == null || command == null) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "missing complete parameter");
        }
        FulfillmentHook cb = hook == null ? p -> {} : hook;
        String reqDigest = CanonicalHoldPlan.operationRequestDigest(
            tenantId, staffActor.id(), OP_COMPLETE, command.taskId(), command.expectedTaskVersion(), null);
        try {
            return identity.withExamStaffTransaction(staffActor, tenantId, ctx -> {
                var jdbc = ctx.jdbc();
                var self = ctx.identity();

                var task = lockTask(jdbc, tenantId, command.taskId());
                // Note: device downtime or new rule publication MUST NOT block authorized staff from recording completion!
                verifyAssignedStaff(jdbc, tenantId, task, self.departmentId(), ctx.staffResourceId());
                var replayed = checkTaskReceipt(jdbc, tenantId, self.principalId(), OP_COMPLETE, command.idempotencyKey(), reqDigest);
                if (replayed.isPresent()) return replayed.get();
                if (!"IN_SERVICE".equals(task.status())) {
                    throw new HoldException(ErrorCode.INVALID_STATE, "task is not IN_SERVICE: " + task.status());
                }
                if (task.version() != command.expectedTaskVersion()) {
                    throw new HoldException(ErrorCode.STALE, "task version mismatch");
                }
                lockAppointment(jdbc, tenantId, task.appointmentId());

                Instant now = CanonicalHoldPlan.truncateToMicros(
                    jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
                if (!now.isAfter(task.startedAt())) {
                    throw new HoldException(ErrorCode.CLOCK_UNCERTAIN,
                        "completion clock " + now + " is not strictly after startedAt " + task.startedAt());
                }
                var nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

                var holdItem = jdbc.queryForMap("""
                    SELECT order_id, order_revision, lower(patient_span) AS p_start, upper(patient_span) AS p_end
                    FROM hold_item WHERE tenant_id = ? AND hold_id = ? AND item_id = ?
                    """, tenantId, task.holdId(), task.itemId());
                UUID orderId = (UUID) holdItem.get("order_id");
                long orderRev = ((Number) holdItem.get("order_revision")).longValue();
                Instant planPatientStart = ((java.sql.Timestamp) holdItem.get("p_start")).toInstant();
                Instant planPatientEnd = ((java.sql.Timestamp) holdItem.get("p_end")).toInstant();

                var frozen = readFrozenTiming(jdbc, tenantId, orderId, orderRev, task.itemId());
                Instant patientProt = maxInstant(planPatientEnd, now.plusSeconds(frozen.patientAfter()));

                var allocs = jdbc.query("""
                    SELECT resource_kind, parent_id, unit_id, lower(span), upper(span)
                    FROM resource_allocation
                    WHERE tenant_id = ? AND hold_id = ? AND item_id = ?
                    ORDER BY unit_id
                    """, (rs, n) -> new AllocRow(
                        rs.getString(1), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                        rs.getObject(4, OffsetDateTime.class).toInstant(),
                        rs.getObject(5, OffsetDateTime.class).toInstant()),
                    tenantId, task.holdId(), task.itemId());

                var occupancyDays = new TreeSet<>(OccupancyDayKey.ORDER);
                for (var d : CanonicalHoldPlan.utcDaysCovered(planPatientStart, planPatientEnd)) {
                    occupancyDays.add(new OccupancyDayKey("PATIENT", task.patientId(), d));
                }
                var usageSubjects = new TreeSet<>(UsageSubjectKey.ORDER);
                usageSubjects.add(new UsageSubjectKey("PATIENT", task.patientId()));

                int closedUsage = 0;
                for (var a : allocs) {
                    usageSubjects.add(new UsageSubjectKey("UNIT", a.unitId()));
                    for (var d : CanonicalHoldPlan.utcDaysCovered(a.start(), a.end())) {
                        occupancyDays.add(new OccupancyDayKey("UNIT", a.unitId(), d));
                    }
                    Instant unitProt = maxInstant(a.end(), now.plusSeconds(frozen.afterFor(a.resourceKind())));
                    int u = jdbc.update("""
                        UPDATE actual_usage
                        SET ended_at = ?, protected_until = ?
                        WHERE tenant_id = ? AND task_id = ? AND unit_id = ? AND ended_at IS NULL
                        """, nowOdt, OffsetDateTime.ofInstant(unitProt, ZoneOffset.UTC), tenantId, task.id(), a.unitId());
                    closedUsage += u;
                }
                if (closedUsage != allocs.size()) {
                    throw new HoldException(ErrorCode.INVALID_STATE, "expected " + allocs.size() + " open actual_usage rows, closed " + closedUsage);
                }
                cb.onStage(FulfillmentFaultPoint.AFTER_COMPLETE_USAGE);

                // Close patient actual usage + logically release plan allocations in the SAME transaction (no release hole!).
                var noticeBefore=com.medslot.infrastructure.notification.DelayEstimateNotificationSupport.capture(jdbc,tenantId,task.appointmentId(),task.id());
                long newTaskVer = task.version() + 1;
                jdbc.update("""
                    UPDATE exam_task
                    SET status = 'COMPLETED', ended_at = ?, patient_protected_until = ?, completed_by = ?, version = ?
                    WHERE tenant_id = ? AND id = ? AND status = 'IN_SERVICE' AND version = ?
                    """, nowOdt, OffsetDateTime.ofInstant(patientProt, ZoneOffset.UTC), self.principalId(), newTaskVer,
                    tenantId, task.id(), task.version());
                jdbc.update("UPDATE resource_allocation SET active = false WHERE tenant_id = ? AND hold_id = ? AND item_id = ? AND active",
                    tenantId, task.holdId(), task.itemId());
                jdbc.update("UPDATE hold_item SET active = false WHERE tenant_id = ? AND hold_id = ? AND item_id = ? AND active",
                    tenantId, task.holdId(), task.itemId());

                var unitDayChanges = new ArrayList<com.medslot.infrastructure.availability.UnitDayProjectionPipeline.DayVersionChange>();
                for (var day : occupancyDays) {
                    Long newVer = jdbc.queryForObject("""
                        INSERT INTO occupancy_day_version(tenant_id,subject_kind,subject_id,utc_day,version)
                        VALUES (?,?,?,?,1)
                        ON CONFLICT (tenant_id,subject_kind,subject_id,utc_day)
                        DO UPDATE SET version = occupancy_day_version.version + 1
                        RETURNING version
                        """, Long.class, tenantId, day.subjectKind(), day.subjectId(), day.utcDay());
                    if ("UNIT".equals(day.subjectKind()) && newVer != null) {
                        unitDayChanges.add(new com.medslot.infrastructure.availability.UnitDayProjectionPipeline.DayVersionChange(
                            day.subjectId(), day.utcDay(), newVer));
                    }
                }
                com.medslot.infrastructure.availability.UnitDayProjectionPipeline.appendUnitDayChangedEvents(
                    outbox, tenantId, "TASK", task.id(), newTaskVer, unitDayChanges, now);
                for (var subj : usageSubjects) {
                    bumpUsageSubjectVersion(jdbc, tenantId, subj);
                }

                var apptState = deriveAndUpdateAppointment(jdbc, tenantId, task.appointmentId(), nowOdt);
                WaitlistDeltaSupport.revokePendingChangeWaitlistForAppointmentInTx(
                    jdbc, outbox, tenantId, task.appointmentId(), "APPOINTMENT_COMPLETED", now, true);
                cb.onStage(FulfillmentFaultPoint.AFTER_COMPLETE_AGGREGATE);

                writeTaskReceipt(jdbc, tenantId, self.principalId(), OP_COMPLETE, command.idempotencyKey(),
                    reqDigest, task.holdId(), task.id(), newTaskVer, now, nowOdt);
                cb.onStage(FulfillmentFaultPoint.AFTER_COMPLETE_RECEIPT);

                outbox.append(tenantId.toString(),
                    HoldEventEnvelope.taskCompletedEventId(tenantId, task.id(), newTaskVer),
                    HoldEventEnvelope.taskCompleted(tenantId, task.id(), task.appointmentId(), newTaskVer, now));
                FulfillmentReadSupport.enqueueDelayScanInTx(jdbc, tenantId, task.id(), newTaskVer, now, now);
                if ("COMPLETED".equals(apptState.status())) {
                    outbox.append(tenantId.toString(),
                        HoldEventEnvelope.appointmentCompletedEventId(tenantId, task.appointmentId(), apptState.version()),
                        HoldEventEnvelope.appointmentCompleted(tenantId, task.appointmentId(), apptState.version(), now));
                }
                com.medslot.infrastructure.notification.DelayEstimateNotificationSupport.changedInTx(jdbc,outbox,tenantId,task.appointmentId(),task.id(),noticeBefore);
                cb.onStage(FulfillmentFaultPoint.AFTER_COMPLETE_OUTBOX);

                return new TaskStateResult(task.id(), task.appointmentId(), task.itemId(), "COMPLETED", newTaskVer,
                    apptState.status(), apptState.version(), now, task.recoveryStatus(), task.recoveryReason(), false);
            });
        } catch (HoldException hex) {
            throw hex;
        } catch (IdentityService.Denied denied) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "exam staff authorization failed", denied);
        }
    }

    /** Patient-only read of own appointment progress. */
    public AppointmentProgress getAppointmentProgress(Actor patientActor, UUID tenantId, UUID appointmentId) {
        try {
            return identity.withPatientHoldTransaction(patientActor, tenantId, ctx -> {
                var jdbc = ctx.jdbc();
                var rows = jdbc.query("""
                    SELECT id, hold_id, patient_id, status, version, confirmed_at, completed_at
                    FROM appointment WHERE tenant_id = ? AND id = ?
                    """, (rs, n) -> new Object[]{
                        rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                        rs.getString(4), rs.getLong(5),
                        rs.getObject(6, OffsetDateTime.class).toInstant(),
                        rs.getObject(7, OffsetDateTime.class)
                    }, tenantId, appointmentId);
                if (rows.isEmpty()) throw new HoldException(ErrorCode.CONFLICT, "appointment not found");
                var a = rows.getFirst();
                if (!ctx.identity().patientId().equals(a[2])) {
                    throw new HoldException(ErrorCode.UNAUTHORIZED, "appointment does not belong to patient");
                }
                var tasks = jdbc.query("""
                    SELECT id, item_id, department_id, status, version, checked_in_at, started_at, ended_at,
                           patient_protected_until, recovery_status, recovery_reason
                    FROM exam_task WHERE tenant_id = ? AND appointment_id = ? ORDER BY item_id
                    """, (rs, n) -> new TaskProgress(
                        rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                        rs.getString(4), rs.getLong(5),
                        toInstantOrNull(rs.getObject(6, OffsetDateTime.class)),
                        toInstantOrNull(rs.getObject(7, OffsetDateTime.class)),
                        toInstantOrNull(rs.getObject(8, OffsetDateTime.class)),
                        toInstantOrNull(rs.getObject(9, OffsetDateTime.class)),
                        rs.getString(10), rs.getString(11)),
                    tenantId, appointmentId);
                int completed = (int) tasks.stream().filter(t -> "COMPLETED".equals(t.status())).count();
                return new AppointmentProgress((UUID) a[0], (UUID) a[1], (String) a[3], (Long) a[4],
                    completed, tasks.size(), (Instant) a[5], toInstantOrNull((OffsetDateTime) a[6]), tasks);
            });
        } catch (IdentityService.Denied denied) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "patient authorization failed", denied);
        }
    }

    /** Authorized assigned EXAM_STAFF read of task status & recovery reason. */
    public TaskProgress getAssignedTask(Actor staffActor, UUID tenantId, UUID taskId) {
        try {
            return identity.withExamStaffTransaction(staffActor, tenantId, ctx -> {
                var jdbc = ctx.jdbc();
                var task = lockTask(jdbc, tenantId, taskId);
                verifyAssignedStaff(jdbc, tenantId, task, ctx.identity().departmentId(), ctx.staffResourceId());
                return jdbc.queryForObject("""
                    SELECT id, item_id, department_id, status, version, checked_in_at, started_at, ended_at,
                           patient_protected_until, recovery_status, recovery_reason
                    FROM exam_task WHERE tenant_id = ? AND id = ?
                    """, (rs, n) -> new TaskProgress(
                        rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                        rs.getString(4), rs.getLong(5),
                        toInstantOrNull(rs.getObject(6, OffsetDateTime.class)),
                        toInstantOrNull(rs.getObject(7, OffsetDateTime.class)),
                        toInstantOrNull(rs.getObject(8, OffsetDateTime.class)),
                        toInstantOrNull(rs.getObject(9, OffsetDateTime.class)),
                        rs.getString(10), rs.getString(11)),
                    tenantId, taskId);
            });
        } catch (IdentityService.Denied denied) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "exam staff authorization failed", denied);
        }
    }

    /** Authorized EXAM_STAFF list of assigned waiting/in-service tasks with strict (currentStart, taskId) keyset paging. */
    public FulfillmentReadSupport.StaffTaskPage listAssignedTasks(
        Actor staffActor, UUID tenantId, LocalDate businessDay, String statusFilter,
        Instant cursorStart, UUID cursorTaskId, int limit
    ) {
        try {
            return identity.withExamStaffTransaction(staffActor, tenantId, ctx ->
                FulfillmentReadSupport.listAssignedTasksInTx(
                    ctx.jdbc(), tenantId, ctx.identity().departmentId(), ctx.staffResourceId(),
                    businessDay, statusFilter, cursorStart, cursorTaskId, limit));
        } catch (IdentityService.Denied denied) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "exam staff authorization failed", denied);
        }
    }

    private record TaskRow(UUID id, UUID appointmentId, UUID holdId, UUID itemId, UUID patientId, UUID departmentId,
                           String status, long version, Instant checkedInAt, Instant startedAt,
                           String recoveryStatus, String recoveryReason) {}
    private record AllocRow(String resourceKind, UUID parentId, UUID unitId, Instant start, Instant end) {}
    private record ApptState(String status, long version) {}
    private record FrozenTiming(int durationSeconds, int eqBefore, int eqAfter, int stBefore, int stAfter,
                                int rmBefore, int rmAfter, int patientBefore, int patientAfter) {
        int beforeFor(String kind) {
            return switch (kind) { case "EQUIPMENT" -> eqBefore; case "STAFF" -> stBefore; default -> rmBefore; };
        }
        int afterFor(String kind) {
            return switch (kind) { case "EQUIPMENT" -> eqAfter; case "STAFF" -> stAfter; default -> rmAfter; };
        }
    }

    private static TaskRow lockTask(JdbcTemplate jdbc, UUID tenantId, UUID taskId) {
        var rows = jdbc.query("""
            SELECT id, appointment_id, hold_id, item_id, patient_id, department_id, status, version,
                   checked_in_at, started_at, recovery_status, recovery_reason
            FROM exam_task WHERE tenant_id = ? AND id = ? FOR UPDATE
            """, (rs, n) -> new TaskRow(
                rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                rs.getObject(4, UUID.class), rs.getObject(5, UUID.class), rs.getObject(6, UUID.class),
                rs.getString(7), rs.getLong(8),
                toInstantOrNull(rs.getObject(9, OffsetDateTime.class)),
                toInstantOrNull(rs.getObject(10, OffsetDateTime.class)),
                rs.getString(11), rs.getString(12)),
            tenantId, taskId);
        if (rows.isEmpty()) throw new HoldException(ErrorCode.CONFLICT, "task not found");
        return rows.getFirst();
    }

    private static void lockAppointment(JdbcTemplate jdbc, UUID tenantId, UUID appointmentId) {
        jdbc.queryForList("SELECT id FROM appointment WHERE tenant_id = ? AND id = ? FOR UPDATE", tenantId, appointmentId);
    }

    private static void verifyAssignedStaff(JdbcTemplate jdbc, UUID tenantId, TaskRow task,
                                            UUID staffDeptId, UUID staffResourceId) {
        if (!task.departmentId().equals(staffDeptId)) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "staff department does not match task department");
        }
        Integer assigned = jdbc.queryForObject("""
            SELECT count(*) FROM resource_allocation
            WHERE tenant_id = ? AND hold_id = ? AND item_id = ?
              AND resource_kind = 'STAFF' AND parent_id = ?
            """, Integer.class, tenantId, task.holdId(), task.itemId(), staffResourceId);
        if (assigned == null || assigned == 0) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "staff is not assigned to this task");
        }
    }

    private static void checkCurrentResourceSafety(JdbcTemplate jdbc, UUID tenantId, String kind, UUID parentId) {
        switch (kind) {
            case "EQUIPMENT" -> {
                String st = jdbc.queryForObject("SELECT operating_status FROM equipment WHERE tenant_id=? AND id=?", String.class, tenantId, parentId);
                if (!"AVAILABLE".equals(st)) throw new HoldException(ErrorCode.RESOURCE_CONFLICT, "equipment not AVAILABLE");
            }
            case "ROOM" -> {
                String st = jdbc.queryForObject("SELECT operating_status FROM exam_room WHERE tenant_id=? AND id=?", String.class, tenantId, parentId);
                if (!"AVAILABLE".equals(st)) throw new HoldException(ErrorCode.RESOURCE_CONFLICT, "room not AVAILABLE");
            }
            case "STAFF" -> {
                var row = jdbc.queryForMap("""
                    SELECT r.operating_status, m.active
                    FROM staff_resource r JOIN staff_member m ON (m.tenant_id, m.id) = (r.tenant_id, r.staff_id)
                    WHERE r.tenant_id = ? AND r.id = ?
                    """, tenantId, parentId);
                if (!"AVAILABLE".equals(row.get("operating_status")) || !Boolean.TRUE.equals(row.get("active"))) {
                    throw new HoldException(ErrorCode.RESOURCE_CONFLICT, "staff not AVAILABLE or inactive");
                }
            }
        }
    }

    /**
     * D-M03-02 §2: Complete current safety relation & quota-day verification at Start:
     * - Frozen equipment capability needs still satisfied by current equipment_capability
     * - Room still supports exam_item and is compatible with every selected equipment
     * - Staff still holds exam and equipment qualifications
     * - Actual start does not cross the authorized quota business day
     */
    private static void verifyCurrentSafetyRelationsAndQuotaDay(
        JdbcTemplate jdbc, UUID tenantId, TaskRow task, UUID orderId, long orderRev, List<AllocRow> allocs, Instant now
    ) {
        UUID examItemId = jdbc.queryForObject(
            "SELECT exam_item_id FROM exam_order_rule_binding WHERE tenant_id = ? AND order_id = ? AND revision = ? AND item_id = ?",
            UUID.class, tenantId, orderId, orderRev, task.itemId());
        var eqIds = allocs.stream().filter(a -> "EQUIPMENT".equals(a.resourceKind())).map(AllocRow::parentId).distinct().toList();
        var rmIds = allocs.stream().filter(a -> "ROOM".equals(a.resourceKind())).map(AllocRow::parentId).distinct().toList();
        var stIds = allocs.stream().filter(a -> "STAFF".equals(a.resourceKind())).map(AllocRow::parentId).distinct().toList();

        // 1. Frozen equipment capability requirements vs current equipment_capability (D-M03-02 r2.1: batch read + bipartite augmenting-path matching, each equipment used at most once)
        var frozenEqNeeds = jdbc.query("""
            SELECT n->>'capability_code' AS code, (n->>'quantity')::int AS qty
            FROM exam_order_rule_binding b
            JOIN exam_rule_snapshot s ON (s.tenant_id, s.id) = (b.tenant_id, b.rule_ref)
            CROSS JOIN LATERAL jsonb_array_elements(COALESCE(s.payload->'equipment', '[]'::jsonb)) n
            WHERE b.tenant_id = ? AND b.order_id = ? AND b.revision = ? AND b.item_id = ?
            """, (rs, n) -> new Object[]{rs.getString(1), rs.getInt(2)}, tenantId, orderId, orderRev, task.itemId());
        var requiredSlots = new ArrayList<String>();
        for (var need : frozenEqNeeds) {
            String capCode = (String) need[0];
            int reqQty = (Integer) need[1];
            for (int i = 0; i < reqQty; i++) requiredSlots.add(capCode);
        }
        if (!requiredSlots.isEmpty()) {
            var capsByEq = new HashMap<UUID, Set<String>>();
            for (UUID eqId : eqIds) capsByEq.put(eqId, new HashSet<>());
            if (!eqIds.isEmpty()) {
                String[] eqArr = eqIds.stream().map(UUID::toString).toArray(String[]::new);
                jdbc.query("""
                    SELECT equipment_id, code FROM equipment_capability
                    WHERE tenant_id = ? AND equipment_id = ANY(?::uuid[])
                    """, (rs, n) -> {
                        capsByEq.computeIfAbsent(rs.getObject(1, UUID.class), k -> new HashSet<>()).add(rs.getString(2));
                        return null;
                    }, tenantId, eqArr);
            }
            // Maximum bipartite matching: each slot matched to a distinct equipment having that capability.
            var matchEqToSlot = new HashMap<UUID, Integer>();
            int matched = 0;
            for (int s = 0; s < requiredSlots.size(); s++) {
                if (augmentEquipmentMatch(s, requiredSlots, eqIds, capsByEq, matchEqToSlot, new HashSet<>())) {
                    matched++;
                }
            }
            if (matched < requiredSlots.size()) {
                throw new HoldException(ErrorCode.RESOURCE_CONFLICT,
                    "selected equipment cannot satisfy bipartite capability requirements (" + matched + "/" + requiredSlots.size() + ")");
            }
        }

        // 2. Room exam support & room-equipment compatibility
        for (UUID rmId : rmIds) {
            Integer sup = jdbc.queryForObject("""
                SELECT count(*) FROM room_exam_item
                WHERE tenant_id = ? AND room_id = ? AND exam_item_id = ?
                """, Integer.class, tenantId, rmId, examItemId);
            if (sup == null || sup == 0) {
                throw new HoldException(ErrorCode.RESOURCE_CONFLICT, "room no longer supports exam item");
            }
            for (UUID eqId : eqIds) {
                Integer compat = jdbc.queryForObject("""
                    SELECT count(*) FROM room_equipment
                    WHERE tenant_id = ? AND room_id = ? AND equipment_id = ?
                    """, Integer.class, tenantId, rmId, eqId);
                if (compat == null || compat == 0) {
                    throw new HoldException(ErrorCode.RESOURCE_CONFLICT, "room no longer compatible with equipment");
                }
            }
        }

        // 3. Staff exam & equipment qualifications
        for (UUID stId : stIds) {
            Integer examQual = jdbc.queryForObject("""
                SELECT count(*) FROM staff_exam_qualification
                WHERE tenant_id = ? AND resource_id = ? AND exam_item_id = ?
                """, Integer.class, tenantId, stId, examItemId);
            if (examQual == null || examQual == 0) {
                throw new HoldException(ErrorCode.RESOURCE_CONFLICT, "staff no longer qualified for exam item");
            }
            for (UUID eqId : eqIds) {
                Integer eqQual = jdbc.queryForObject("""
                    SELECT count(*) FROM staff_equipment_qualification
                    WHERE tenant_id = ? AND resource_id = ? AND equipment_id = ?
                    """, Integer.class, tenantId, stId, eqId);
                if (eqQual == null || eqQual == 0) {
                    throw new HoldException(ErrorCode.RESOURCE_CONFLICT, "staff no longer qualified for equipment");
                }
            }
        }

        // 4. Quota business day check: actual start must not cross the authorized quota bucket day.
        var quotaDays = jdbc.query("""
            SELECT qd.business_date, qd.zone_id
            FROM quota_reservation qr
            JOIN resource_quota_bucket qd ON (qd.tenant_id, qd.id) = (qr.tenant_id, qr.bucket_id)
            WHERE qr.tenant_id = ? AND qr.hold_id = ? AND qr.item_id = ?
              AND qr.released_at IS NULL AND qr.consumed_at IS NULL
            """, (rs, n) -> new Object[]{rs.getObject(1, java.time.LocalDate.class), rs.getString(2)},
            tenantId, task.holdId(), task.itemId());
        for (var qd : quotaDays) {
            var bucketDate = (java.time.LocalDate) qd[0];
            var zone = java.time.ZoneId.of((String) qd[1]);
            var actualDate = now.atZone(zone).toLocalDate();
            if (!bucketDate.equals(actualDate)) {
                throw new HoldException(ErrorCode.RESOURCE_CONFLICT,
                    "actual start date " + actualDate + " crosses authorized quota day " + bucketDate);
            }
        }
    }

    private static boolean augmentEquipmentMatch(int slotIdx, List<String> slots, List<UUID> eqIds,
                                                 Map<UUID, Set<String>> capsByEq,
                                                 Map<UUID, Integer> matchEqToSlot, Set<UUID> visited) {
        String needCap = slots.get(slotIdx);
        for (UUID eqId : eqIds) {
            if (visited.contains(eqId)) continue;
            if (!capsByEq.getOrDefault(eqId, Set.of()).contains(needCap)) continue;
            visited.add(eqId);
            Integer prevSlot = matchEqToSlot.get(eqId);
            if (prevSlot == null || augmentEquipmentMatch(prevSlot, slots, eqIds, capsByEq, matchEqToSlot, visited)) {
                matchEqToSlot.put(eqId, slotIdx);
                return true;
            }
        }
        return false;
    }

    private static FrozenTiming readFrozenTiming(JdbcTemplate jdbc, UUID tenantId, UUID orderId, long rev, UUID itemId) {
        String payload = jdbc.queryForObject("""
            SELECT s.payload::text
            FROM exam_order_rule_binding b
            JOIN exam_rule_snapshot s ON (s.tenant_id, s.id) = (b.tenant_id, b.rule_ref)
            WHERE b.tenant_id = ? AND b.order_id = ? AND b.revision = ? AND b.item_id = ?
            """, String.class, tenantId, orderId, rev, itemId);
        try {
            JsonNode root = MAPPER.readTree(payload);
            int dur = root.path("exam").path("service_duration_seconds").asInt();
            int eqB = 0, eqA = 0, stB = 0, stA = 0, rmB = 0, rmA = 0, pB = 0, pA = 0;
            for (var n : root.path("offsets")) {
                String k = n.path("resource_kind").asText();
                int b = n.path("before_seconds").asInt();
                int a = n.path("after_seconds").asInt();
                switch (k) {
                    case "EQUIPMENT" -> { eqB = b; eqA = a; }
                    case "STAFF" -> { stB = b; stA = a; }
                    case "ROOM" -> { rmB = b; rmA = a; }
                    case "PATIENT" -> { pB = b; pA = a; }
                }
            }
            return new FrozenTiming(dur, eqB, eqA, stB, stA, rmB, rmA, pB, pA);
        } catch (Exception e) {
            throw new IllegalStateException("cannot parse frozen rule timing", e);
        }
    }

    private static ApptState deriveAndUpdateAppointment(JdbcTemplate jdbc, UUID tenantId, UUID appointmentId, OffsetDateTime nowOdt) {
        var statuses = jdbc.query("SELECT status FROM exam_task WHERE tenant_id=? AND appointment_id=?",
            (rs, n) -> rs.getString(1), tenantId, appointmentId);
        var activeStatuses = statuses.stream().filter(s -> !"CANCELLED".equals(s)).toList();
        boolean allCancelled = !statuses.isEmpty() && activeStatuses.isEmpty();
        boolean allCompleted = !activeStatuses.isEmpty() && activeStatuses.stream().allMatch("COMPLETED"::equals);
        boolean anyProgress = activeStatuses.stream().anyMatch(s -> "IN_SERVICE".equals(s) || "COMPLETED".equals(s));
        boolean anyWaiting = activeStatuses.stream().anyMatch("WAITING"::equals);
        String derived = allCancelled ? "CANCELLED"
            : (allCompleted ? "COMPLETED" : (anyProgress ? "IN_PROGRESS" : (anyWaiting ? "CHECKED_IN" : "CONFIRMED")));

        var cur = jdbc.queryForMap("SELECT status, version FROM appointment WHERE tenant_id=? AND id=?", tenantId, appointmentId);
        String curStatus = (String) cur.get("status");
        long curVer = ((Number) cur.get("version")).longValue();
        if (curStatus.equals(derived)) return new ApptState(curStatus, curVer);

        long nextVer = curVer + 1;
        jdbc.update("""
            UPDATE appointment
            SET status = ?, version = ?, completed_at = CASE WHEN ? = 'COMPLETED' THEN ? ELSE completed_at END
            WHERE tenant_id = ? AND id = ?
            """, derived, nextVer, derived, nowOdt, tenantId, appointmentId);
        return new ApptState(derived, nextVer);
    }

    private static void bumpUsageSubjectVersion(JdbcTemplate jdbc, UUID tenantId, UsageSubjectKey subj) {
        jdbc.update("""
            INSERT INTO usage_subject_version(tenant_id,subject_kind,subject_id,version)
            VALUES (?,?,?,1)
            ON CONFLICT (tenant_id,subject_kind,subject_id)
            DO UPDATE SET version = usage_subject_version.version + 1
            """, tenantId, subj.subjectKind(), subj.subjectId());
    }

    private static Optional<TaskStateResult> checkTaskReceipt(JdbcTemplate jdbc, UUID tenantId, UUID principalId,
                                                              String opType, UUID key, String reqDigest) {
        var rows = jdbc.query("""
            SELECT request_digest, result_payload::text
            FROM operation_receipt
            WHERE tenant_id = ? AND principal_id = ? AND operation_type = ? AND idempotency_key = ?
            """, (rs, n) -> new String[]{rs.getString(1), rs.getString(2)}, tenantId, principalId, opType, key);
        if (rows.isEmpty()) return Optional.empty();
        if (!reqDigest.equals(rows.getFirst()[0])) {
            throw new HoldException(ErrorCode.IDEMPOTENCY_KEY_REUSED, opType + " idempotency key bound to different request");
        }
        try {
            JsonNode payload = MAPPER.readTree(rows.getFirst()[1]);
            UUID taskId = UUID.fromString(payload.path("taskId").asText());
            Instant ts = Instant.parse(payload.path("timestamp").asText());
            var cur = jdbc.queryForMap("""
                SELECT t.appointment_id, t.item_id, t.status AS t_status, t.version AS t_ver,
                       t.recovery_status, t.recovery_reason, a.status AS a_status, a.version AS a_ver
                FROM exam_task t JOIN appointment a ON (a.tenant_id, a.id) = (t.tenant_id, t.appointment_id)
                WHERE t.tenant_id = ? AND t.id = ?
                """, tenantId, taskId);
            return Optional.of(new TaskStateResult(taskId, (UUID) cur.get("appointment_id"), (UUID) cur.get("item_id"),
                (String) cur.get("t_status"), ((Number) cur.get("t_ver")).longValue(),
                (String) cur.get("a_status"), ((Number) cur.get("a_ver")).longValue(),
                ts, (String) cur.get("recovery_status"), (String) cur.get("recovery_reason"), true));
        } catch (Exception e) {
            throw new IllegalStateException("cannot replay task receipt", e);
        }
    }

    private static void writeTaskReceipt(JdbcTemplate jdbc, UUID tenantId, UUID principalId, String opType,
                                         UUID key, String reqDigest, UUID holdId, UUID taskId, long newTaskVer,
                                         Instant ts, OffsetDateTime nowOdt) {
        var map = new LinkedHashMap<String, Object>();
        map.put("taskId", taskId.toString());
        map.put("taskVersion", newTaskVer);
        map.put("timestamp", ts.toString());
        String json;
        try { json = MAPPER.writeValueAsString(map); }
        catch (Exception e) { throw new IllegalStateException(e); }
        jdbc.update("""
            INSERT INTO operation_receipt(tenant_id,principal_id,operation_type,idempotency_key,
              request_digest,hold_id,created_at,result_payload)
            VALUES (?,?,?,?,?,?,?,?::jsonb)
            """, tenantId, principalId, opType, key, reqDigest, holdId, nowOdt, json);
    }

    private static Instant maxInstant(Instant a, Instant b) { return a.isAfter(b) ? a : b; }
    private static Instant toInstantOrNull(OffsetDateTime odt) { return odt == null ? null : odt.toInstant(); }
    private static String sqlState(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx && sqlEx.getSQLState() != null) return sqlEx.getSQLState();
            cur = cur.getCause();
        }
        return null;
    }
}
