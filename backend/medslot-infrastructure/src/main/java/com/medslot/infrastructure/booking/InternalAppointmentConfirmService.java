package com.medslot.infrastructure.booking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.infrastructure.availability.AvailabilityFacts.*;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.*;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Isolated PostgreSQL internal Appointment Confirm service (r4 §9.4, ADR-002 r4 limited decision).
 * - Single decision point: WITH tick AS MATERIALIZED (SELECT clock_timestamp() AS t) UPDATE booking_hold ...
 * - Own-hold exclusion and exact reservation conservation (r4 §9.6.1 B): never double-debits stock/quota.
 * - Rejects legacy v1 holds; requires v2 canonical plan with full version vectors.
 * NOT registered as a Spring production bean or HTTP endpoint.
 */
public final class InternalAppointmentConfirmService {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String OP_CONFIRM = "CONFIRM";

    public record ConfirmCommand(UUID holdId, long expectedHoldVersion, String planDigest, UUID idempotencyKey) {
        public ConfirmCommand {
            if (holdId == null || expectedHoldVersion < 1 || planDigest == null
                || !planDigest.matches("[0-9a-f]{64}") || idempotencyKey == null) {
                throw new HoldException(ErrorCode.INVALID_INPUT, "invalid confirm command");
            }
        }
    }

    public record TaskSummary(UUID taskId, UUID itemId, UUID departmentId, String status, long version) {}

    public record AppointmentTaskDetail(
        UUID taskId,
        UUID itemId,
        UUID departmentId,
        String status,
        long version,
        Instant serviceStart,
        Instant serviceEnd
    ) {}

    public record AppointmentDetail(
        UUID appointmentId,
        UUID holdId,
        UUID orderId,
        long orderRevision,
        String status,
        long version,
        Instant confirmedAt,
        Instant completedAt,
        List<AppointmentTaskDetail> tasks
    ) {}

    public record AppointmentSummary(
        UUID appointmentId,
        UUID holdId,
        UUID orderId,
        long orderRevision,
        String status,
        long version,
        Instant confirmedAt,
        Instant completedAt,
        int taskCount
    ) {}

    public record AppointmentPage(
        List<AppointmentSummary> items,
        String nextCursor,
        boolean hasMore
    ) {}

    public record ConfirmResult(
        UUID appointmentId,
        UUID holdId,
        long holdVersion,
        long appointmentVersion,
        String appointmentStatus,
        Instant confirmedAt,
        List<TaskSummary> tasks,
        boolean replayed
    ) {}

    public enum ConfirmFaultPoint { NONE, AFTER_HOLD_UPDATE, AFTER_LAST_TASK, AFTER_RECEIPT, AFTER_OUTBOX }

    @FunctionalInterface
    public interface ConfirmHook {
        void onStage(ConfirmFaultPoint point);
    }

    private final IdentityService identity;
    private final TransactionalOutbox outbox;
    private final JdbcTemplate readJdbc;

    public InternalAppointmentConfirmService(DataSource dataSource, IdentityService identity) {
        this.identity = Objects.requireNonNull(identity);
        this.outbox = new TransactionalOutbox(Objects.requireNonNull(dataSource));
        this.readJdbc = new JdbcTemplate(dataSource);
    }

    public ConfirmResult confirm(Actor actor, UUID tenantId, ConfirmCommand command) {
        return confirm(actor, tenantId, command, p -> {});
    }

    public ConfirmResult confirm(Actor actor, UUID tenantId, ConfirmCommand command, ConfirmHook hook) {
        if (actor == null || tenantId == null || command == null) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "missing actor, tenantId, or command");
        }
        if (!actor.tenantId().equals(tenantId)) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "cross-tenant confirm attempt");
        }
        ConfirmHook cb = hook == null ? p -> {} : hook;
        String reqDigest = CanonicalHoldPlan.operationRequestDigest(
            tenantId, actor.id(), OP_CONFIRM, command.holdId(), command.expectedHoldVersion(), command.planDigest());

        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return executeConfirm(actor, tenantId, command, reqDigest, cb);
            } catch (HoldException hex) {
                throw hex;
            } catch (IdentityService.ClockUncertain clock) {
                throw new HoldException(ErrorCode.CLOCK_UNCERTAIN, clock.getMessage(), clock);
            } catch (IdentityService.Denied denied) {
                throw new HoldException(ErrorCode.UNAUTHORIZED, "patient authorization failed", denied);
            } catch (IdentityService.NotFound notFound) {
                throw new HoldException(ErrorCode.CONFLICT, "required entity not found", notFound);
            } catch (IdentityService.Conflict conflict) {
                throw new HoldException(ErrorCode.STALE, "rule, policy, resource safety, or version conflict", conflict);
            } catch (DataAccessException dae) {
                String state = sqlState(dae);
                if (("40P01".equals(state) || "40001".equals(state)) && attempt == 0) continue;
                if ("23505".equals(state)) {
                    // Concurrent same-key Confirm race: after rollback, re-verify authorized committed receipt (§7.2).
                    var recOpt = findCommittedConfirmReceipt(actor, tenantId, command.idempotencyKey(), reqDigest);
                    if (recOpt.isPresent()) return recOpt.get();
                    throw new HoldException(ErrorCode.CONFLICT, "database constraint conflict (23505)", dae);
                }
                if ("23P01".equals(state)) {
                    throw new HoldException(ErrorCode.CONFLICT, "database constraint conflict (" + state + ")", dae);
                }
                if ("55P03".equals(state) || "40P01".equals(state) || "40001".equals(state)) {
                    throw new HoldException(ErrorCode.RETRYABLE_LOCK_FAILURE, "retryable lock failure (" + state + ")", dae);
                }
                throw dae;
            }
        }
        throw new HoldException(ErrorCode.RETRYABLE_LOCK_FAILURE, "exhausted retry budget");
    }

    private Self requirePatientSelf(Actor actor, UUID tenantId) {
        if (!actor.tenantId().equals(tenantId)) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "cross-tenant patient access");
        }
        Self self;
        try {
            self = identity.currentIdentity(actor);
        } catch (IdentityService.Denied d) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "patient authorization failed", d);
        }
        if (!self.tenantId().equals(tenantId) || self.patientId() == null || !self.roles().contains("PATIENT")) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "PATIENT identity required");
        }
        return self;
    }

    /** Authorized read-only CONFIRM receipt lookup (never re-submits or creates side effects). */
    public Optional<ConfirmResult> getConfirmReceipt(Actor actor, UUID tenantId, UUID idempotencyKey) {
        if (actor == null || tenantId == null || idempotencyKey == null) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "missing receipt lookup parameter");
        }
        Self self = requirePatientSelf(actor, tenantId);
        var receipts = readJdbc.query("""
            SELECT r.hold_id, h.version AS hold_version,
                   a.id AS appt_id, a.version AS appt_version, a.status AS appt_status, a.confirmed_at
            FROM operation_receipt r
            JOIN booking_hold h ON (h.tenant_id, h.id) = (r.tenant_id, r.hold_id)
            JOIN appointment a ON (a.tenant_id, a.hold_id) = (h.tenant_id, h.id)
            WHERE r.tenant_id = ? AND r.principal_id = ? AND r.operation_type = ? AND r.idempotency_key = ?
              AND h.patient_id = ?
            """, (rs, n) -> new Object[]{
                rs.getObject("appt_id", UUID.class),
                rs.getObject("hold_id", UUID.class),
                rs.getLong("hold_version"),
                rs.getLong("appt_version"),
                rs.getString("appt_status"),
                rs.getObject("confirmed_at", OffsetDateTime.class).toInstant()
            }, tenantId, self.principalId(), OP_CONFIRM, idempotencyKey, self.patientId());
        if (receipts.isEmpty()) return Optional.empty();
        var r = receipts.getFirst();
        UUID apptId = (UUID) r[0];
        return Optional.of(new ConfirmResult(apptId, (UUID) r[1], (Long) r[2], (Long) r[3],
            (String) r[4], (Instant) r[5], loadTasks(readJdbc, tenantId, apptId), true));
    }

    private Optional<ConfirmResult> findCommittedConfirmReceipt(Actor actor, UUID tenantId, UUID idempotencyKey, String reqDigest) {
        Self self = requirePatientSelf(actor, tenantId);
        var receipts = readJdbc.query("""
            SELECT r.request_digest, r.hold_id, h.version AS hold_version,
                   a.id AS appt_id, a.version AS appt_version, a.status AS appt_status, a.confirmed_at
            FROM operation_receipt r
            JOIN booking_hold h ON (h.tenant_id, h.id) = (r.tenant_id, r.hold_id)
            JOIN appointment a ON (a.tenant_id, a.hold_id) = (h.tenant_id, h.id)
            WHERE r.tenant_id = ? AND r.principal_id = ? AND r.operation_type = ? AND r.idempotency_key = ?
              AND h.patient_id = ?
            """, (rs, n) -> new Object[]{
                rs.getString("request_digest"),
                rs.getObject("appt_id", UUID.class),
                rs.getObject("hold_id", UUID.class),
                rs.getLong("hold_version"),
                rs.getLong("appt_version"),
                rs.getString("appt_status"),
                rs.getObject("confirmed_at", OffsetDateTime.class).toInstant()
            }, tenantId, self.principalId(), OP_CONFIRM, idempotencyKey, self.patientId());
        if (receipts.isEmpty()) return Optional.empty();
        var r = receipts.getFirst();
        if (!reqDigest.equals(r[0])) {
            throw new HoldException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "confirm idempotency key bound to different request");
        }
        UUID apptId = (UUID) r[1];
        return Optional.of(new ConfirmResult(apptId, (UUID) r[2], (Long) r[3], (Long) r[4],
            (String) r[5], (Instant) r[6], loadTasks(readJdbc, tenantId, apptId), true));
    }

    /** Patient-self appointment detail lookup (returns empty for missing or other patient -> 404). */
    public Optional<AppointmentDetail> getAppointmentDetail(Actor actor, UUID tenantId, UUID appointmentId) {
        if (actor == null || tenantId == null || appointmentId == null) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "missing appointment lookup parameter");
        }
        Self self = requirePatientSelf(actor, tenantId);
        var rows = readJdbc.query("""
            SELECT id, hold_id, order_id, order_revision, status, version, confirmed_at, completed_at
            FROM appointment
            WHERE tenant_id = ? AND id = ? AND patient_id = ?
            """, (rs, n) -> new Object[]{
                rs.getObject("id", UUID.class),
                rs.getObject("hold_id", UUID.class),
                rs.getObject("order_id", UUID.class),
                rs.getLong("order_revision"),
                rs.getString("status"),
                rs.getLong("version"),
                rs.getObject("confirmed_at", OffsetDateTime.class).toInstant(),
                rs.getObject("completed_at", OffsetDateTime.class) == null ? null
                    : rs.getObject("completed_at", OffsetDateTime.class).toInstant()
            }, tenantId, appointmentId, self.patientId());
        if (rows.isEmpty()) return Optional.empty();
        var a = rows.getFirst();
        var tasks = readJdbc.query("""
            SELECT t.id, t.item_id, t.department_id, t.status, t.version, hi.service_start, hi.service_end
            FROM exam_task t
            JOIN hold_item hi ON (hi.tenant_id, hi.hold_id, hi.item_id) = (t.tenant_id, t.hold_id, t.item_id)
            WHERE t.tenant_id = ? AND t.appointment_id = ?
            ORDER BY hi.service_start, t.item_id
            """, (rs, n) -> new AppointmentTaskDetail(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class),
                rs.getString(4),
                rs.getLong(5),
                rs.getObject(6, OffsetDateTime.class).toInstant(),
                rs.getObject(7, OffsetDateTime.class).toInstant()),
            tenantId, appointmentId);
        return Optional.of(new AppointmentDetail(
            (UUID) a[0], (UUID) a[1], (UUID) a[2], (Long) a[3], (String) a[4], (Long) a[5],
            (Instant) a[6], (Instant) a[7], List.copyOf(tasks)));
    }

    /**
     * Patient-self appointment history ordered by (confirmed_at DESC, id DESC) with stable keyset cursor.
     * Cursor format: "<epochMicros>:<uuid>".
     */
    public AppointmentPage listAppointments(Actor actor, UUID tenantId, int limit, String cursor) {
        if (actor == null || tenantId == null) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "missing appointment list parameter");
        }
        if (!actor.tenantId().equals(tenantId)) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "cross-tenant appointment list");
        }
        if (limit < 1 || limit > 50) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "limit must be between 1 and 50");
        }
        Self self = requirePatientSelf(actor, tenantId);
        Instant cursorTs = null;
        UUID cursorId = null;
        if (cursor != null && !cursor.isBlank()) {
            String[] parts = cursor.split(":", -1);
            if (parts.length != 2) {
                throw new HoldException(ErrorCode.INVALID_INPUT, "invalid appointment history cursor");
            }
            try {
                cursorTs = CanonicalHoldPlan.fromEpochMicros(Long.parseLong(parts[0]));
                cursorId = UUID.fromString(parts[1]);
            } catch (Exception ex) {
                throw new HoldException(ErrorCode.INVALID_INPUT, "invalid appointment history cursor", ex);
            }
        }
        List<AppointmentSummary> rows;
        if (cursorTs == null) {
            rows = readJdbc.query("""
                SELECT a.id, a.hold_id, a.order_id, a.order_revision, a.status, a.version, a.confirmed_at, a.completed_at,
                       (SELECT count(*) FROM exam_task t WHERE t.tenant_id = a.tenant_id AND t.appointment_id = a.id) AS task_count
                FROM appointment a
                WHERE a.tenant_id = ? AND a.patient_id = ?
                ORDER BY a.confirmed_at DESC, a.id DESC
                LIMIT ?
                """, (rs, n) -> mapSummary(rs), tenantId, self.patientId(), limit + 1);
        } else {
            var curOdt = OffsetDateTime.ofInstant(cursorTs, ZoneOffset.UTC);
            rows = readJdbc.query("""
                SELECT a.id, a.hold_id, a.order_id, a.order_revision, a.status, a.version, a.confirmed_at, a.completed_at,
                       (SELECT count(*) FROM exam_task t WHERE t.tenant_id = a.tenant_id AND t.appointment_id = a.id) AS task_count
                FROM appointment a
                WHERE a.tenant_id = ? AND a.patient_id = ?
                  AND (a.confirmed_at < ? OR (a.confirmed_at = ? AND a.id < ?))
                ORDER BY a.confirmed_at DESC, a.id DESC
                LIMIT ?
                """, (rs, n) -> mapSummary(rs), tenantId, self.patientId(), curOdt, curOdt, cursorId, limit + 1);
        }
        boolean hasMore = rows.size() > limit;
        List<AppointmentSummary> page = hasMore ? List.copyOf(rows.subList(0, limit)) : List.copyOf(rows);
        String nextCursor = null;
        if (hasMore && !page.isEmpty()) {
            var last = page.getLast();
            nextCursor = CanonicalHoldPlan.toEpochMicros(last.confirmedAt()) + ":" + last.appointmentId();
        }
        return new AppointmentPage(page, nextCursor, hasMore);
    }

    private static AppointmentSummary mapSummary(java.sql.ResultSet rs) throws SQLException {
        var comp = rs.getObject("completed_at", OffsetDateTime.class);
        return new AppointmentSummary(
            rs.getObject("id", UUID.class),
            rs.getObject("hold_id", UUID.class),
            rs.getObject("order_id", UUID.class),
            rs.getLong("order_revision"),
            rs.getString("status"),
            rs.getLong("version"),
            rs.getObject("confirmed_at", OffsetDateTime.class).toInstant(),
            comp == null ? null : comp.toInstant(),
            rs.getInt("task_count"));
    }

    private ConfirmResult executeConfirm(Actor actor, UUID tenantId, ConfirmCommand command,
                                         String reqDigest, ConfirmHook hook) {
        return identity.withPatientHoldTransaction(actor, tenantId, ctx ->
            confirmInTx(ctx.jdbc(), ctx.identity(), actor, tenantId, command, reqDigest, hook, false));
    }

    /**
     * Same-transaction authoritative confirm kernel (D-M05-01 §5.1):
     * - Public POST /holds/{id}/confirm calls with allowWaitlistPurpose=false (strictly blocks bypassing waitlist offer accept).
     * - WaitlistService.acceptOffer calls with allowWaitlistPurpose=true inside its single root transaction.
     */
    public ConfirmResult confirmInTx(JdbcTemplate jdbc, IdentityService.Self self, Actor actor,
                                     UUID tenantId, ConfirmCommand command, String reqDigest,
                                     ConfirmHook hook, boolean allowWaitlistPurpose) {

            // 1. Lock booking_hold and verify ownership BEFORE receipt replay (D-M03-02 §2: replay cannot bypass authorization).
            var holds = jdbc.query("""
                SELECT principal_id, patient_id, order_id, order_revision, plan_id, plan_digest,
                       canonical_plan::text, created_at, expires_at, state, version
                FROM booking_hold
                WHERE tenant_id = ? AND id = ?
                FOR UPDATE
                """, (rs, n) -> new HoldRow(
                    rs.getObject("principal_id", UUID.class),
                    rs.getObject("patient_id", UUID.class),
                    rs.getObject("order_id", UUID.class),
                    rs.getLong("order_revision"),
                    rs.getObject("plan_id", UUID.class),
                    rs.getString("plan_digest"),
                    rs.getString("canonical_plan"),
                    rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                    rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                    rs.getString("state"),
                    rs.getLong("version")),
                tenantId, command.holdId());
            if (holds.isEmpty()) throw new HoldException(ErrorCode.CONFLICT, "hold not found");
            var hold = holds.getFirst();
            if (!hold.principalId().equals(self.principalId()) || !hold.patientId().equals(self.patientId())) {
                throw new HoldException(ErrorCode.UNAUTHORIZED, "hold does not belong to authenticated patient");
            }

            // 2. Authorized receipt-first idempotency check.
            var receipts = jdbc.query("""
                SELECT r.request_digest, r.result_payload::text, h.version AS hold_version,
                       a.id AS appt_id, a.version AS appt_version, a.status AS appt_status, a.confirmed_at
                FROM operation_receipt r
                JOIN booking_hold h ON (h.tenant_id, h.id) = (r.tenant_id, r.hold_id)
                JOIN appointment a ON (a.tenant_id, a.hold_id) = (h.tenant_id, h.id)
                WHERE r.tenant_id = ? AND r.principal_id = ? AND r.operation_type = ? AND r.idempotency_key = ?
                """, (rs, n) -> new Object[]{
                    rs.getString("request_digest"), rs.getObject("appt_id", UUID.class),
                    rs.getLong("hold_version"), rs.getLong("appt_version"),
                    rs.getString("appt_status"), rs.getObject("confirmed_at", OffsetDateTime.class).toInstant()
                }, tenantId, self.principalId(), OP_CONFIRM, command.idempotencyKey());
            if (!receipts.isEmpty()) {
                var r = receipts.getFirst();
                if (!reqDigest.equals(r[0])) {
                    throw new HoldException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "confirm idempotency key bound to different request");
                }
                UUID apptId = (UUID) r[1];
                return new ConfirmResult(apptId, command.holdId(), (Long) r[2], (Long) r[3],
                    (String) r[4], (Instant) r[5], loadTasks(jdbc, tenantId, apptId), true);
            }
            if (!"HELD".equals(hold.state())) {
                throw new HoldException(ErrorCode.INVALID_STATE, "hold is not HELD: " + hold.state());
            }
            if (hold.version() != command.expectedHoldVersion()) {
                throw new HoldException(ErrorCode.STALE, "hold version mismatch");
            }
            if (!hold.planDigest().equals(command.planDigest())) {
                throw new HoldException(ErrorCode.CONFLICT, "plan digest mismatch");
            }

            // 3. Reconstruct v2 or v3 canonical plan from persisted jsonb and recompute digest (reject legacy v1 / unknown).
            TrustedCandidatePlan plan = parseConfirmablePlan(hold.canonicalPlanJson());
            String recomputed = CanonicalHoldPlan.planDigest(plan);
            if (!recomputed.equals(hold.planDigest())) {
                throw new HoldException(ErrorCode.CONFLICT, "canonical plan digest verification failed");
            }
            if (!plan.tenantId().equals(tenantId) || !plan.principalId().equals(self.principalId())
                || !plan.patientId().equals(self.patientId()) || !plan.orderId().equals(hold.orderId())
                || plan.expectedRevision() != hold.orderRevision() || !plan.planId().equals(hold.planId())) {
                throw new HoldException(ErrorCode.CONFLICT, "canonical plan identity does not match hold");
            }

            // 3b. D-M04-01B §1#1 & D-M05-01 §5.1: For v3 plans, lock schedule_plan row and verify SELECTED binding & purpose.
            if (plan.v3Binding() != null) {
                var v3 = plan.v3Binding();
                var planRows = jdbc.query("""
                    SELECT owner_principal_id, patient_id, order_id, order_revision,
                           plan_digest, format_version, snapshot_digest, domain_id, state, selected_hold_id, purpose
                    FROM schedule_plan
                    WHERE tenant_id = ? AND id = ?
                    FOR UPDATE
                    """, (rs, n) -> new Object[]{
                        rs.getObject("owner_principal_id", UUID.class),
                        rs.getObject("patient_id", UUID.class),
                        rs.getObject("order_id", UUID.class),
                        rs.getLong("order_revision"),
                        rs.getString("plan_digest"),
                        rs.getInt("format_version"),
                        rs.getString("snapshot_digest"),
                        rs.getString("domain_id"),
                        rs.getString("state"),
                        rs.getObject("selected_hold_id", UUID.class),
                        rs.getString("purpose")
                    }, tenantId, hold.planId());
                if (planRows.isEmpty()) {
                    throw new HoldException(ErrorCode.CONFLICT, "v3 schedule_plan row missing for hold");
                }
                var pr = planRows.getFirst();
                String planPurpose = (String) pr[10];
                if ("WAITLIST".equals(planPurpose) && !allowWaitlistPurpose) {
                    throw new HoldException(ErrorCode.CONFLICT, "waitlist offer hold must be accepted via waitlist offer accept endpoint");
                }
                if (!"WAITLIST".equals(planPurpose) && allowWaitlistPurpose) {
                    throw new HoldException(ErrorCode.CONFLICT, "non-waitlist hold cannot be accepted via waitlist offer endpoint");
                }
                if (!self.principalId().equals(pr[0]) || !self.patientId().equals(pr[1])
                    || !hold.orderId().equals(pr[2]) || hold.orderRevision() != (Long) pr[3]
                    || !hold.planDigest().equals(pr[4]) || ((Integer) pr[5]) != 3
                    || !v3.snapshotDigest().equals(pr[6]) || !v3.domainId().equals(pr[7])
                    || !"SELECTED".equals(pr[8]) || !command.holdId().equals(pr[9])) {
                    throw new HoldException(ErrorCode.CONFLICT, "v3 schedule_plan binding mismatch with hold");
                }
            }

            // 4. Revalidate order, latest published rules, and per-item current safety/qualifications/policy.
            var expectations = plan.items().stream()
                .map(i -> new OrderRuleExpectation(i.itemId(), i.ruleRef(), i.ruleDigest()))
                .toList();
            com.medslot.infrastructure.observation.Observation.correlation(tenantId,hold.orderId());
            var order = identity.checkOrderRulesInTx(actor, hold.orderId(), hold.orderRevision(), expectations);
            var orderItemById = new HashMap<UUID, OrderItem>();
            for (var oi : order.items()) orderItemById.put(oi.id(), oi);

            var sortedItems = new ArrayList<>(plan.items());
            sortedItems.sort(Comparator.comparing(i -> i.itemId().toString().toLowerCase(Locale.ROOT)));

            var resolvedByItem = new LinkedHashMap<UUID, ResolvedItemHoldConfig>();
            var departmentByItem = new HashMap<UUID, UUID>();
            var stockNeededByKey = new TreeMap<UUID, Long>(Comparator.comparing(UUID::toString));
            var quotaNeededByKey = new TreeMap<UUID, Long>(Comparator.comparing(UUID::toString));
            var quotaCapByKey = new HashMap<UUID, Long>();

            for (var pi : sortedItems) {
                var oi = orderItemById.get(pi.itemId());
                if (oi == null) throw new HoldException(ErrorCode.CONFLICT, "missing order item");
                var resolved = identity.resolveOrderItemInTx(actor, oi, pi.combinationId(), pi.substitutions(),
                    pi.serviceStart(), pi.resourceVersions(), pi.units(), pi.quotaExpectations());
                resolvedByItem.put(pi.itemId(), resolved);

                // Derive execution department strictly from frozen selected exam_room(s).
                var roomIds = resolved.selection().resources().stream()
                    .filter(r -> r.resourceKind() == CalendarResourceKind.ROOM)
                    .map(AllocationResource::resourceId)
                    .distinct().toList();
                if (roomIds.isEmpty()) {
                    throw new HoldException(ErrorCode.CONFLICT, "item " + pi.itemId() + " has no exam_room to derive execution department");
                }
                var depts = new LinkedHashSet<UUID>();
                for (var roomId : roomIds) {
                    var deptId = jdbc.queryForObject("SELECT department_id FROM exam_room WHERE tenant_id=? AND id=?",
                        UUID.class, tenantId, roomId);
                    depts.add(deptId);
                }
                if (depts.size() != 1) {
                    throw new HoldException(ErrorCode.CONFLICT, "item " + pi.itemId() + " spans multiple departments");
                }
                UUID execDeptId = depts.iterator().next();
                departmentByItem.put(pi.itemId(), execDeptId);

                // Verify at least one selected STAFF belongs to the derived execution department.
                var staffIds = resolved.selection().resources().stream()
                    .filter(r -> r.resourceKind() == CalendarResourceKind.STAFF)
                    .map(AllocationResource::resourceId)
                    .distinct().toList();
                boolean hasSameDeptStaff = false;
                for (UUID staffResId : staffIds) {
                    var sDepts = jdbc.queryForList("""
                        SELECT m.department_id FROM staff_resource r
                        JOIN staff_member m ON (m.tenant_id, m.id) = (r.tenant_id, r.staff_id)
                        WHERE r.tenant_id = ? AND r.id = ? AND m.active
                        """, UUID.class, tenantId, staffResId);
                    if (!sDepts.isEmpty() && execDeptId.equals(sDepts.getFirst())) {
                        hasSameDeptStaff = true;
                        break;
                    }
                }
                if (!hasSameDeptStaff) {
                    throw new HoldException(ErrorCode.CONFLICT, "item " + pi.itemId() + " has no assignable active staff in execution department");
                }

                // Verify per-item stock_reservation and quota_reservation match frozen needs exactly (r4 §9.6.1 B).
                var actualStockRes = new HashMap<UUID, Long>();
                jdbc.query("""
                    SELECT consumable_id, quantity FROM stock_reservation
                    WHERE tenant_id = ? AND hold_id = ? AND item_id = ? AND released_at IS NULL AND consumed_at IS NULL
                    """, (rs, n) -> { actualStockRes.put(rs.getObject(1, UUID.class), rs.getLong(2)); return null; },
                    tenantId, command.holdId(), pi.itemId());
                var expectedStockRes = new HashMap<UUID, Long>();
                for (var need : resolved.configuration().consumables()) {
                    expectedStockRes.put(need.consumableId(), (long) need.quantity());
                    stockNeededByKey.merge(need.consumableId(), (long) need.quantity(), Math::addExact);
                }
                if (!expectedStockRes.equals(actualStockRes)) {
                    throw new HoldException(ErrorCode.CONFLICT, "stock_reservation mismatch for item " + pi.itemId());
                }

                var actualQuotaRes = new HashMap<UUID, Long>();
                jdbc.query("""
                    SELECT bucket_id, quantity FROM quota_reservation
                    WHERE tenant_id = ? AND hold_id = ? AND item_id = ? AND released_at IS NULL AND consumed_at IS NULL
                    """, (rs, n) -> { actualQuotaRes.put(rs.getObject(1, UUID.class), rs.getLong(2)); return null; },
                    tenantId, command.holdId(), pi.itemId());
                var expectedQuotaRes = new HashMap<UUID, Long>();
                for (var qDef : resolved.configuration().quotaDefinitions()) {
                    long qty = qDef.resourceKind() == QuotaResourceKind.CONSUMABLE
                        ? expectedStockRes.getOrDefault(qDef.resourceId(), 0L) : 1L;
                    expectedQuotaRes.put(qDef.id(), qty);
                    quotaNeededByKey.merge(qDef.id(), qty, Math::addExact);
                    quotaCapByKey.put(qDef.id(), (long) qDef.generalCapacity());
                }
                if (!expectedQuotaRes.equals(actualQuotaRes)) {
                    throw new HoldException(ErrorCode.CONFLICT, "quota_reservation mismatch for item " + pi.itemId());
                }

                // Own-hold exclusion check against OTHER active allocations, OTHER patient holds, and ALL actual_usage.
                var sel = resolved.selection();
                Integer otherPatient = jdbc.queryForObject("""
                    SELECT count(*) FROM hold_item
                    WHERE tenant_id = ? AND patient_id = ? AND active AND hold_id <> ?
                      AND patient_span && tstzrange(?, ?, '[)')
                    """, Integer.class, tenantId, self.patientId(), command.holdId(),
                    OffsetDateTime.ofInstant(sel.patientOccupation().start(), ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(sel.patientOccupation().end(), ZoneOffset.UTC));
                if (otherPatient != null && otherPatient > 0) {
                    throw new HoldException(ErrorCode.RESOURCE_CONFLICT, "patient conflict with another hold");
                }
                Integer actualPatient = jdbc.queryForObject("""
                    SELECT count(*) FROM exam_task
                    WHERE tenant_id = ? AND patient_id = ? AND patient_actual_span IS NOT NULL
                      AND patient_actual_span && tstzrange(?, ?, '[)')
                    """, Integer.class, tenantId, self.patientId(),
                    OffsetDateTime.ofInstant(sel.patientOccupation().start(), ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(sel.patientOccupation().end(), ZoneOffset.UTC));
                if (actualPatient != null && actualPatient > 0) {
                    throw new HoldException(ErrorCode.USAGE_BUSY, "patient blocked by actual usage");
                }
                var unitByParent = new HashMap<String, UUID>();
                for (var u : pi.units()) unitByParent.put(u.resourceKind().name() + ":" + u.resourceId(), u.unitId());
                for (var res : sel.resources()) {
                    UUID unitId = unitByParent.get(res.resourceKind().name() + ":" + res.resourceId());
                    Integer otherAlloc = jdbc.queryForObject("""
                        SELECT count(*) FROM resource_allocation
                        WHERE tenant_id = ? AND unit_id = ? AND active AND hold_id <> ?
                          AND span && tstzrange(?, ?, '[)')
                        """, Integer.class, tenantId, unitId, command.holdId(),
                        OffsetDateTime.ofInstant(res.start(), ZoneOffset.UTC),
                        OffsetDateTime.ofInstant(res.end(), ZoneOffset.UTC));
                    if (otherAlloc != null && otherAlloc > 0) {
                        throw new HoldException(ErrorCode.RESOURCE_CONFLICT, "unit conflict with another hold");
                    }
                    Integer actualUnit = jdbc.queryForObject("""
                        SELECT count(*) FROM actual_usage
                        WHERE tenant_id = ? AND unit_id = ?
                          AND usage_span && tstzrange(?, ?, '[)')
                        """, Integer.class, tenantId, unitId,
                        OffsetDateTime.ofInstant(res.start(), ZoneOffset.UTC),
                        OffsetDateTime.ofInstant(res.end(), ZoneOffset.UTC));
                    if (actualUnit != null && actualUnit > 0) {
                        throw new HoldException(ErrorCode.USAGE_BUSY, "unit blocked by actual_usage");
                    }
                }
            }

            // 4b. D-M03-02 §2: Bidirectional exact set equality between server-rebuilt plan rows and locked hold_item / resource_allocation rows, plus DAG prerequisite verification.
            record ExpectedHoldItem(UUID itemId, UUID patientId, Instant sStart, Instant sEnd, Instant pStart, Instant pEnd) {}
            record ExpectedAlloc(UUID itemId, String kind, UUID parentId, UUID unitId, Instant start, Instant end) {}
            var expectedHoldItems = new HashSet<ExpectedHoldItem>();
            var expectedAllocs = new HashSet<ExpectedAlloc>();
            var serviceWindowByItem = new HashMap<UUID, Instant[]>();
            for (var pi : sortedItems) {
                var sel = resolvedByItem.get(pi.itemId()).selection();
                expectedHoldItems.add(new ExpectedHoldItem(
                    pi.itemId(), self.patientId(),
                    sel.serviceStart(), sel.serviceEnd(),
                    sel.patientOccupation().start(), sel.patientOccupation().end()));
                serviceWindowByItem.put(pi.itemId(), new Instant[]{sel.serviceStart(), sel.serviceEnd()});
                var unitByParent = new HashMap<String, UUID>();
                for (var u : pi.units()) unitByParent.put(u.resourceKind().name() + ":" + u.resourceId(), u.unitId());
                for (var res : sel.resources()) {
                    UUID unitId = unitByParent.get(res.resourceKind().name() + ":" + res.resourceId());
                    expectedAllocs.add(new ExpectedAlloc(
                        pi.itemId(), res.resourceKind().name(), res.resourceId(), unitId, res.start(), res.end()));
                }
            }
            var dbHoldItems = new HashSet<ExpectedHoldItem>();
            jdbc.query("""
                SELECT item_id, patient_id, service_start, service_end, lower(patient_span), upper(patient_span), active
                FROM hold_item WHERE tenant_id = ? AND hold_id = ? FOR UPDATE
                """, (rs, n) -> {
                    if (!rs.getBoolean(7)) throw new HoldException(ErrorCode.CONFLICT, "hold_item row is not active");
                    dbHoldItems.add(new ExpectedHoldItem(
                        rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getObject(3, OffsetDateTime.class).toInstant(), rs.getObject(4, OffsetDateTime.class).toInstant(),
                        rs.getObject(5, OffsetDateTime.class).toInstant(), rs.getObject(6, OffsetDateTime.class).toInstant()));
                    return null;
                }, tenantId, command.holdId());
            if (!expectedHoldItems.equals(dbHoldItems)) {
                throw new HoldException(ErrorCode.CONFLICT, "locked hold_item set does not match canonical plan");
            }
            var dbAllocs = new HashSet<ExpectedAlloc>();
            jdbc.query("""
                SELECT item_id, resource_kind, parent_id, unit_id, lower(span), upper(span), active
                FROM resource_allocation WHERE tenant_id = ? AND hold_id = ? FOR UPDATE
                """, (rs, n) -> {
                    if (!rs.getBoolean(7)) throw new HoldException(ErrorCode.CONFLICT, "resource_allocation row is not active");
                    dbAllocs.add(new ExpectedAlloc(
                        rs.getObject(1, UUID.class), rs.getString(2),
                        rs.getObject(3, UUID.class), rs.getObject(4, UUID.class),
                        rs.getObject(5, OffsetDateTime.class).toInstant(), rs.getObject(6, OffsetDateTime.class).toInstant()));
                    return null;
                }, tenantId, command.holdId());
            if (!expectedAllocs.equals(dbAllocs)) {
                throw new HoldException(ErrorCode.CONFLICT, "locked resource_allocation set does not match canonical plan");
            }
            // Verify V38 order DAG prerequisites across all items in the plan.
            for (var oi : order.items()) {
                var curWin = serviceWindowByItem.get(oi.id());
                if (curWin == null) throw new HoldException(ErrorCode.CONFLICT, "order item missing from plan: " + oi.id());
                for (var dep : oi.prerequisites()) {
                    var preWin = serviceWindowByItem.get(dep.prerequisiteItemId());
                    if (preWin == null || preWin[1].plusSeconds(dep.minGapSeconds()).isAfter(curWin[0])) {
                        throw new HoldException(ErrorCode.CONFLICT, "order DAG prerequisite violated for item " + oi.id());
                    }
                }
            }

            // 5. Lock balances and verify conservation formula (r4 §9.6.1 B): 0<=O<=H, O=N, H=bal.reserved, F>=0, N<=F+O.
            for (var e : stockNeededByKey.entrySet()) {
                UUID cid = e.getKey();
                long ownN = e.getValue();
                var row = jdbc.queryForMap("""
                    SELECT c.initial_quantity, b.reserved, b.consumed
                    FROM consumable_resource c JOIN stock_balance b ON (b.tenant_id, b.consumable_id) = (c.tenant_id, c.id)
                    WHERE c.tenant_id = ? AND c.id = ? FOR UPDATE OF b
                    """, tenantId, cid);
                long qTotal = ((Number) row.get("initial_quantity")).longValue();
                long hBal = ((Number) row.get("reserved")).longValue();
                long cBal = ((Number) row.get("consumed")).longValue();
                Long sumAllActive = jdbc.queryForObject("""
                    SELECT COALESCE(sum(quantity), 0) FROM stock_reservation
                    WHERE tenant_id = ? AND consumable_id = ? AND released_at IS NULL AND consumed_at IS NULL
                    """, Long.class, tenantId, cid);
                long fAvail = qTotal - hBal - cBal;
                if (sumAllActive == null || sumAllActive != hBal || ownN > hBal || fAvail < 0 || ownN > fAvail + ownN) {
                    throw new HoldException(ErrorCode.CONFLICT, "stock conservation check failed for " + cid);
                }
            }
            for (var e : quotaNeededByKey.entrySet()) {
                UUID bid = e.getKey();
                long ownN = e.getValue();
                long qCap = quotaCapByKey.get(bid);
                var row = jdbc.queryForMap("""
                    SELECT general_held, general_used FROM quota_balance
                    WHERE tenant_id = ? AND bucket_id = ? FOR UPDATE
                    """, tenantId, bid);
                long hBal = ((Number) row.get("general_held")).longValue();
                long cBal = ((Number) row.get("general_used")).longValue();
                Long sumAllActive = jdbc.queryForObject("""
                    SELECT COALESCE(sum(quantity), 0) FROM quota_reservation
                    WHERE tenant_id = ? AND bucket_id = ? AND released_at IS NULL AND consumed_at IS NULL
                    """, Long.class, tenantId, bid);
                long fAvail = qCap - hBal - cBal;
                if (sumAllActive == null || sumAllActive != hBal || ownN > hBal || fAvail < 0 || ownN > fAvail + ownN) {
                    throw new HoldException(ErrorCode.CONFLICT, "quota conservation check failed for " + bid);
                }
            }

            // 6. Single decision point (r4 §9.4.4): one materialized clock_timestamp() strictly < expires_at.
            var updated = jdbc.query("""
                WITH tick AS MATERIALIZED (SELECT clock_timestamp() AS t)
                UPDATE booking_hold h
                SET state = 'CONFIRMED', confirmed_at = tick.t, version = h.version + 1
                FROM tick
                WHERE h.tenant_id = ? AND h.id = ? AND h.state = 'HELD'
                  AND h.version = ? AND h.created_at <= tick.t AND tick.t < h.expires_at
                RETURNING h.version, tick.t
                """, (rs, n) -> new Object[]{rs.getLong(1), rs.getObject(2, OffsetDateTime.class).toInstant()},
                tenantId, command.holdId(), command.expectedHoldVersion());
            if (updated.size() != 1) {
                throw new HoldException(ErrorCode.INVALID_STATE, "hold expired or state changed at confirm decision point");
            }
            long newHoldVersion = (Long) updated.getFirst()[0];
            Instant confirmedAt = CanonicalHoldPlan.truncateToMicros((Instant) updated.getFirst()[1]);
            var confOdt = OffsetDateTime.ofInstant(confirmedAt, ZoneOffset.UTC);
            hook.onStage(ConfirmFaultPoint.AFTER_HOLD_UPDATE);

            // Re-check session, plan expiry, and BOOK policy against the exact same sampled tick t.
            Integer validSession = jdbc.queryForObject("""
                SELECT count(*) FROM auth_session
                WHERE tenant_id = ? AND principal_id = ? AND token_hash = ?
                  AND revoked_at IS NULL AND expires_at > ?
                """, Integer.class, tenantId, self.principalId(), actor.sessionHash(), confOdt);
            if (validSession == null || validSession != 1) {
                throw new HoldException(ErrorCode.UNAUTHORIZED, "session expired or revoked at confirm tick");
            }
            if (!plan.planExpiresAt().isAfter(confirmedAt)) {
                throw new HoldException(ErrorCode.PLAN_EXPIRED, "plan expired at confirm tick");
            }
            for (var pi : sortedItems) {
                IdentityService.validateBookingActionInTx(resolvedByItem.get(pi.itemId()).configuration().rules(),
                    BookingAction.BOOK, pi.serviceStart(), confirmedAt);
            }

            // 7. Create unique appointment and all SCHEDULED exam_task rows (no double-debit!).
            UUID appointmentId = UUID.randomUUID();
            jdbc.update("""
                INSERT INTO appointment(tenant_id,id,hold_id,patient_id,order_id,order_revision,status,version,confirmed_at,completed_at)
                VALUES (?,?,?,?,?,?,'CONFIRMED',1,?,NULL)
                """, tenantId, appointmentId, command.holdId(), self.patientId(), hold.orderId(), hold.orderRevision(), confOdt);

            var taskSummaries = new ArrayList<TaskSummary>();
            for (var pi : sortedItems) {
                UUID taskId = UUID.randomUUID();
                UUID deptId = departmentByItem.get(pi.itemId());
                jdbc.update("""
                    INSERT INTO exam_task(tenant_id,id,appointment_id,hold_id,item_id,patient_id,department_id,
                      status,version,recovery_status,original_planned_start,original_planned_end)
                    SELECT ?,?,?,?,?,?,?,'SCHEDULED',1,'NONE',h.service_start,h.service_end
                    FROM hold_item h
                    WHERE h.tenant_id = ? AND h.hold_id = ? AND h.item_id = ?
                    """, tenantId, taskId, appointmentId, command.holdId(), pi.itemId(), self.patientId(), deptId,
                    tenantId, command.holdId(), pi.itemId());
                taskSummaries.add(new TaskSummary(taskId, pi.itemId(), deptId, "SCHEDULED", 1L));
            }
            hook.onStage(ConfirmFaultPoint.AFTER_LAST_TASK);

            // 8. Receipt + Outbox AppointmentConfirmed in the same transaction.
            var payloadMap = new LinkedHashMap<String, Object>();
            payloadMap.put("appointmentId", appointmentId.toString());
            payloadMap.put("holdId", command.holdId().toString());
            payloadMap.put("holdVersion", newHoldVersion);
            payloadMap.put("confirmedAt", confirmedAt.toString());
            String receiptJson;
            try { receiptJson = MAPPER.writeValueAsString(payloadMap); }
            catch (Exception e) { throw new IllegalStateException(e); }

            jdbc.update("""
                INSERT INTO operation_receipt(tenant_id,principal_id,operation_type,idempotency_key,
                  request_digest,hold_id,created_at,result_payload)
                VALUES (?,?,?,?,?,?,?,?::jsonb)
                """, tenantId, self.principalId(), OP_CONFIRM, command.idempotencyKey(), reqDigest, command.holdId(), confOdt, receiptJson);
            hook.onStage(ConfirmFaultPoint.AFTER_RECEIPT);

            // D-M05-01 §2: Ordinary booking confirmation invalidates any active waitlist entry for this order.
            if (!allowWaitlistPurpose) {
                jdbc.update("""
                    UPDATE waitlist_entry
                    SET state = 'INVALID', version = version + 1,
                        invalid_reason = 'ORDER_CONFIRMED_DIRECTLY', terminal_at = ?
                    WHERE tenant_id = ? AND order_id = ? AND state IN ('WAITING', 'INVITED')
                    """, confOdt, tenantId, hold.orderId());
            }

            outbox.append(tenantId.toString(),
                HoldEventEnvelope.appointmentConfirmedEventId(tenantId, appointmentId, 1L),
                HoldEventEnvelope.appointmentConfirmed(tenantId, appointmentId, command.holdId(), 1L, confirmedAt));
            hook.onStage(ConfirmFaultPoint.AFTER_OUTBOX);
            com.medslot.infrastructure.observation.Observation.committed(com.medslot.infrastructure.observation.Observation.Operation.BOOKING,com.medslot.infrastructure.observation.Observation.Outcome.COMMITTED);

            return new ConfirmResult(appointmentId, command.holdId(), newHoldVersion, 1L, "CONFIRMED",
                confirmedAt, List.copyOf(taskSummaries), false);
    }

    private static List<TaskSummary> loadTasks(JdbcTemplate jdbc, UUID tenantId, UUID appointmentId) {
        return jdbc.query("""
            SELECT id, item_id, department_id, status, version
            FROM exam_task WHERE tenant_id = ? AND appointment_id = ? ORDER BY item_id
            """, (rs, n) -> new TaskSummary(
                rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                rs.getString(4), rs.getLong(5)), tenantId, appointmentId);
    }

    /** Parses v2 or v3 canonical plan JSONB; strictly rejects v1, unknown versions, and v3-to-v2 downgrade. */
    private static TrustedCandidatePlan parseConfirmablePlan(String json) {
        try {
            JsonNode root = MAPPER.readTree(json);
            if (root == null || !root.isObject()) {
                throw new HoldException(ErrorCode.CONFLICT, "unparseable canonical_plan json");
            }
            String ver = root.path("version").asText("");
            if (!"v2".equals(ver) && !"v3".equals(ver)) {
                throw new HoldException(ErrorCode.INVALID_STATE, "only v2 or v3 canonical hold plans may be confirmed");
            }
            TrustedCandidatePlan plan = CanonicalHoldPlan.fromCanonicalJson(json);
            if ("v3".equals(ver) && plan.v3Binding() == null) {
                throw new HoldException(ErrorCode.CONFLICT, "v3 canonical plan missing v3 binding");
            }
            if ("v2".equals(ver) && plan.v3Binding() != null) {
                throw new HoldException(ErrorCode.CONFLICT, "v2 canonical plan must not carry v3 binding");
            }
            return plan;
        } catch (HoldException hex) {
            throw hex;
        } catch (Exception e) {
            throw new HoldException(ErrorCode.CONFLICT, "unparseable canonical_plan json", e);
        }
    }

    private record HoldRow(UUID principalId, UUID patientId, UUID orderId, long orderRevision,
                           UUID planId, String planDigest, String canonicalPlanJson,
                           Instant createdAt, Instant expiresAt, String state, long version) {}

    private static String sqlState(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx && sqlEx.getSQLState() != null) return sqlEx.getSQLState();
            cur = cur.getCause();
        }
        return null;
    }
}
