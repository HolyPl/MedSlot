package com.medslot.infrastructure.booking;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.infrastructure.availability.AvailabilityFacts.*;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.*;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import com.medslot.infrastructure.timer.DurableTimer;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Isolated PostgreSQL internal multi-item Hold transaction baseline (r3 §8.4, r4 §9.1 & §9.4.5).
 * - Receipt-first idempotency replay: works even if the original candidate plan was deleted or expired.
 * - Full v2 version vector enforcement: exact key-set equality for stock, quotaUsage, occupancyDay, usageSubject.
 * - Reads real persisted actual_usage, patient actual usage, and usage_subject_version (no injectable empty usage).
 * NOT registered as a Spring production bean or HTTP write endpoint.
 */
public final class InternalBookingHoldService {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String OP_CREATE_HOLD = "CREATE_HOLD";

    @FunctionalInterface
    public interface TrustedPlanProvider {
        Optional<TrustedCandidatePlan> find(UUID tenantId, UUID planId);
    }

    public enum FaultPoint { NONE, AFTER_RECEIPT, AFTER_OUTBOX, AFTER_TIMER, AFTER_PLAN_CONSUME }

    public record HoldItemDetail(UUID itemId, Instant serviceStart, Instant serviceEnd, Instant patientStart, Instant patientEnd) {}

    public record HoldDetail(
        UUID holdId,
        UUID tenantId,
        UUID orderId,
        long orderRevision,
        UUID planId,
        String planDigest,
        String state,
        long version,
        Instant createdAt,
        Instant expiresAt,
        Instant releasedAt,
        boolean confirmable,
        boolean expiredPendingRelease,
        List<HoldItemDetail> items
    ) {}

    @FunctionalInterface
    public interface FaultHook {
        void onStage(FaultPoint point);
    }

    private final DataSource dataSource;
    private final IdentityService identity;
    private final TransactionalOutbox outbox;
    private final DurableTimer timer;
    private final TrustedPlanProvider planProvider;
    private final HoldPolicy policy;

    public InternalBookingHoldService(DataSource dataSource, IdentityService identity,
                                      TrustedPlanProvider planProvider, HoldPolicy policy) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.identity = Objects.requireNonNull(identity);
        this.outbox = new TransactionalOutbox(dataSource);
        this.timer = new DurableTimer(dataSource);
        this.planProvider = Objects.requireNonNull(planProvider);
        this.policy = Objects.requireNonNull(policy);
    }

    public HoldResult createHold(Actor actor, UUID tenantId, HoldCommand command) {
        return createHold(actor, tenantId, command, p -> {});
    }

    public HoldResult createHold(Actor actor, UUID tenantId, HoldCommand command, FaultHook faultHook) {
        if (actor == null || tenantId == null || command == null) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "missing actor, tenantId, or command");
        }
        if (!actor.tenantId().equals(tenantId)) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "cross-tenant hold attempt");
        }
        FaultHook hook = faultHook == null ? p -> {} : faultHook;

        String reqDigestV2 = CanonicalHoldPlan.requestDigest(tenantId, actor.id(), command.planId(), command.planDigest());
        String reqDigestV1 = CanonicalHoldPlan.requestDigestV1(tenantId, actor.id(), command.planId(), command.planDigest());

        // 1. Receipt-first check under authenticated PATIENT transaction (works even if candidate plan was deleted/expired).
        var replayed = lookupReceiptForReplay(actor, tenantId, command.idempotencyKey(), reqDigestV2, reqDigestV1);
        if (replayed.isPresent()) return replayed.get();

        // 2. Fetch trusted candidate outside transaction and verify deterministic canonical v2 digest.
        var planOpt = planProvider.find(tenantId, command.planId());
        if (planOpt.isEmpty()) {
            // Re-check receipt once in case a concurrent identical call committed while candidate was removed.
            var concurrent = lookupReceiptForReplay(actor, tenantId, command.idempotencyKey(), reqDigestV2, reqDigestV1);
            if (concurrent.isPresent()) return concurrent.get();
            throw new HoldException(ErrorCode.INVALID_INPUT, "unknown planId");
        }
        var plan = planOpt.get();
        if (!plan.tenantId().equals(tenantId) || !plan.planId().equals(command.planId())) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "plan scope mismatch");
        }
        String canonicalJson = CanonicalHoldPlan.canonicalJson(plan);
        String computedDigest = IdentityService.digest(canonicalJson);
        if (!computedDigest.equals(command.planDigest())) {
            var concurrent = lookupReceiptForReplay(actor, tenantId, command.idempotencyKey(), reqDigestV2, reqDigestV1);
            if (concurrent.isPresent()) return concurrent.get();
            throw new HoldException(ErrorCode.CONFLICT, "plan digest mismatch");
        }

        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return executeHoldTransaction(actor, tenantId, command, plan, canonicalJson, computedDigest,
                    reqDigestV2, reqDigestV1, hook);
            } catch (HoldException hex) {
                throw hex;
            } catch (IdentityService.ClockUncertain clock) {
                throw new HoldException(ErrorCode.CLOCK_UNCERTAIN, clock.getMessage(), clock);
            } catch (IdentityService.Denied denied) {
                throw new HoldException(ErrorCode.UNAUTHORIZED, "patient authorization failed", denied);
            } catch (IdentityService.NotFound notFound) {
                throw new HoldException(ErrorCode.CONFLICT, "required resource or order not found", notFound);
            } catch (IdentityService.Conflict conflict) {
                throw new HoldException(ErrorCode.STALE, "rule, policy, resource safety, or version conflict", conflict);
            } catch (DataAccessException dae) {
                String state = sqlState(dae);
                if (("40P01".equals(state) || "40001".equals(state)) && attempt == 0) {
                    continue;
                }
                if ("23505".equals(state)) {
                    // §7.2: After failed tx, independently check if concurrent identical idempotency key committed!
                    var concurrent = lookupReceiptForReplay(actor, tenantId, command.idempotencyKey(), reqDigestV2, reqDigestV1);
                    if (concurrent.isPresent()) return concurrent.get();
                    throw new HoldException(ErrorCode.CONFLICT, "database uniqueness conflict (23505)", dae);
                }
                if ("23P01".equals(state)) {
                    throw new HoldException(ErrorCode.CONFLICT, "database exclusion conflict (23P01)", dae);
                }
                if ("55P03".equals(state) || "40P01".equals(state) || "40001".equals(state)) {
                    throw new HoldException(ErrorCode.RETRYABLE_LOCK_FAILURE, "retryable lock failure (" + state + ")", dae);
                }
                throw dae;
            }
        }
        throw new HoldException(ErrorCode.RETRYABLE_LOCK_FAILURE, "exhausted retry budget");
    }

    private Optional<HoldResult> lookupReceiptForReplay(Actor actor, UUID tenantId, UUID idempotencyKey,
                                                        String reqDigestV2, String reqDigestV1) {
        try {
            return identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
                var rows = queryReceipt(ctx.jdbc(), tenantId, ctx.identity().principalId(), idempotencyKey);
                if (rows.isEmpty()) return Optional.empty();
                var r = rows.getFirst();
                if (!r.requestDigest().equals(reqDigestV2) && !r.requestDigest().equals(reqDigestV1)) {
                    throw new HoldException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "idempotency key bound to a different request digest");
                }
                return Optional.of(new HoldResult(r.holdId(), tenantId, r.orderId(), r.orderRevision(),
                    r.planId(), r.planDigest(), r.createdAt(), r.expiresAt(), r.state(), r.version(), true));
            });
        } catch (IdentityService.Denied denied) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "patient authorization failed", denied);
        }
    }

    public Optional<HoldResult> getReceipt(Actor actor, UUID tenantId, UUID idempotencyKey) {
        if (actor == null || tenantId == null || idempotencyKey == null) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "missing receipt lookup parameter");
        }
        if (!actor.tenantId().equals(tenantId)) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "cross-tenant receipt lookup");
        }
        try {
            return identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
                var rows = queryReceipt(ctx.jdbc(), tenantId, ctx.identity().principalId(), idempotencyKey);
                if (rows.isEmpty()) return Optional.empty();
                var r = rows.getFirst();
                return Optional.of(new HoldResult(r.holdId(), tenantId, r.orderId(), r.orderRevision(),
                    r.planId(), r.planDigest(), r.createdAt(), r.expiresAt(), r.state(), r.version(), true));
            });
        } catch (IdentityService.Denied denied) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "patient authorization failed", denied);
        }
    }

    private static List<ReceiptRow> queryReceipt(JdbcTemplate jdbc, UUID tenantId, UUID principalId, UUID idempotencyKey) {
        return jdbc.query("""
            SELECT r.request_digest, r.hold_id, h.order_id, h.order_revision, h.plan_id, h.plan_digest,
                   h.created_at, h.expires_at, h.state, h.version
            FROM operation_receipt r
            JOIN booking_hold h ON (h.tenant_id, h.id) = (r.tenant_id, r.hold_id)
            WHERE r.tenant_id = ? AND r.principal_id = ? AND r.operation_type = ? AND r.idempotency_key = ?
            """, (rs, n) -> new ReceiptRow(
                rs.getString("request_digest"), rs.getObject("hold_id", UUID.class),
                rs.getObject("order_id", UUID.class), rs.getLong("order_revision"),
                rs.getObject("plan_id", UUID.class), rs.getString("plan_digest"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                rs.getString("state"), rs.getLong("version")),
            tenantId, principalId, OP_CREATE_HOLD, idempotencyKey);
    }

    /** Patient-self read of a single Hold with DB-clock derived confirmable / expiredPendingRelease flags (D-M04-01A §5). */
    public Optional<HoldDetail> getHoldDetail(Actor actor, UUID tenantId, UUID holdId) {
        if (actor == null || tenantId == null || holdId == null) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "missing hold lookup parameter");
        }
        if (!actor.tenantId().equals(tenantId)) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "cross-tenant hold lookup");
        }
        try {
            return identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
                var jdbc = ctx.jdbc();
                var self = ctx.identity();
                Instant dbNow = CanonicalHoldPlan.truncateToMicros(
                    jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
                var rows = jdbc.query("""
                    SELECT id, order_id, order_revision, plan_id, plan_digest, state, version,
                           created_at, expires_at, released_at
                    FROM booking_hold
                    WHERE tenant_id = ? AND id = ? AND patient_id = ?
                    """, (rs, n) -> {
                        String st = rs.getString("state");
                        Instant exp = rs.getObject("expires_at", OffsetDateTime.class).toInstant();
                        var relOdt = rs.getObject("released_at", OffsetDateTime.class);
                        boolean held = "HELD".equals(st);
                        boolean confirmable = held && dbNow.isBefore(exp);
                        boolean expiredPending = held && !dbNow.isBefore(exp);
                        return new HoldDetail(
                            rs.getObject("id", UUID.class), tenantId,
                            rs.getObject("order_id", UUID.class), rs.getLong("order_revision"),
                            rs.getObject("plan_id", UUID.class), rs.getString("plan_digest"),
                            st, rs.getLong("version"),
                            rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                            exp, relOdt == null ? null : relOdt.toInstant(),
                            confirmable, expiredPending, List.of());
                    }, tenantId, holdId, self.patientId());
                if (rows.isEmpty()) return Optional.empty();
                var h = rows.getFirst();
                var items = jdbc.query("""
                    SELECT item_id, service_start, service_end, lower(patient_span), upper(patient_span)
                    FROM hold_item
                    WHERE tenant_id = ? AND hold_id = ?
                    ORDER BY item_id
                    """, (rs, n) -> new HoldItemDetail(
                        rs.getObject(1, UUID.class),
                        rs.getObject(2, OffsetDateTime.class).toInstant(),
                        rs.getObject(3, OffsetDateTime.class).toInstant(),
                        rs.getObject(4, OffsetDateTime.class).toInstant(),
                        rs.getObject(5, OffsetDateTime.class).toInstant()),
                    tenantId, holdId);
                return Optional.of(new HoldDetail(
                    h.holdId(), h.tenantId(), h.orderId(), h.orderRevision(), h.planId(), h.planDigest(),
                    h.state(), h.version(), h.createdAt(), h.expiresAt(), h.releasedAt(),
                    h.confirmable(), h.expiredPendingRelease(), items));
            });
        } catch (IdentityService.Denied denied) {
            throw new HoldException(ErrorCode.UNAUTHORIZED, "patient authorization failed", denied);
        }
    }

    private record ReceiptRow(String requestDigest, UUID holdId, UUID orderId, long orderRevision,
                              UUID planId, String planDigest, Instant createdAt, Instant expiresAt,
                              String state, long version) {}
    private record LockedItem(PlanItem planItem, ResolvedResourceSelection selection, BookingConfiguration config) {}
    private record SpanEntry(UUID itemId, Instant start, Instant end) {}

    private HoldResult executeHoldTransaction(Actor actor, UUID tenantId, HoldCommand command,
                                              TrustedCandidatePlan plan, String canonicalJson, String planDigest,
                                              String reqDigestV2, String reqDigestV1, FaultHook hook) {
        return identity.withPatientHoldTransaction(actor, tenantId, ctx ->
            createHoldCoreInTx(ctx.jdbc(), ctx.identity(), actor, tenantId, command, plan, canonicalJson,
                planDigest, reqDigestV2, reqDigestV1, hook, false, null, null));
    }

    /**
     * D-M08-03 §4: Same-transaction authoritative Hold creation kernel for isolated Agent booking execution.
     * Shares 100% of normal patient BOOKING path (waitlistMode=false, explicitExpiresAt=null): C1 locking,
     * schedule_plan v3 FOR UPDATE + VERIFIED -> SELECTED, balance conditional updates, GiST exclusion,
     * 2-hold cap, operation_receipt, DurableTimer, and UnitDayPlanChanged.
     */
    public HoldResult createPatientHoldInTx(
        JdbcTemplate jdbc, IdentityService.Self self, Actor actor, UUID tenantId,
        HoldCommand command, TrustedCandidatePlan plan, FaultHook hook
    ) {
        if (plan == null || !plan.tenantId().equals(tenantId) || !plan.planId().equals(command.planId())) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "plan scope mismatch");
        }
        String canonicalJson = CanonicalHoldPlan.canonicalJson(plan);
        String computedDigest = IdentityService.digest(canonicalJson);
        if (!computedDigest.equals(command.planDigest())) {
            throw new HoldException(ErrorCode.CONFLICT, "plan digest mismatch");
        }
        String reqDigestV2 = CanonicalHoldPlan.requestDigest(tenantId, self.principalId(), command.planId(), command.planDigest());
        String reqDigestV1 = CanonicalHoldPlan.requestDigestV1(tenantId, self.principalId(), command.planId(), command.planDigest());
        return createHoldCoreInTx(jdbc, self, actor, tenantId, command, plan, canonicalJson,
            computedDigest, reqDigestV2, reqDigestV1, hook == null ? p -> {} : hook, false, null, null);
    }

    /** D-M08-06 §4: Agent-execution Hold creation requiring purpose='AGENT' AND matching agent_run_id. */
    public HoldResult createPatientAgentHoldInTx(
        JdbcTemplate jdbc, IdentityService.Self self, Actor actor, UUID tenantId,
        HoldCommand command, TrustedCandidatePlan plan, UUID expectedAgentRunId, FaultHook hook
    ) {
        Objects.requireNonNull(expectedAgentRunId, "expectedAgentRunId");
        if (plan == null || !plan.tenantId().equals(tenantId) || !plan.planId().equals(command.planId())) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "plan scope mismatch");
        }
        String canonicalJson = CanonicalHoldPlan.canonicalJson(plan);
        String computedDigest = IdentityService.digest(canonicalJson);
        if (!computedDigest.equals(command.planDigest())) {
            throw new HoldException(ErrorCode.CONFLICT, "plan digest mismatch");
        }
        String reqDigestV2 = CanonicalHoldPlan.requestDigest(tenantId, self.principalId(), command.planId(), command.planDigest());
        String reqDigestV1 = CanonicalHoldPlan.requestDigestV1(tenantId, self.principalId(), command.planId(), command.planDigest());
        return createHoldCoreInTx(jdbc, self, actor, tenantId, command, plan, canonicalJson,
            computedDigest, reqDigestV2, reqDigestV1, hook == null ? p -> {} : hook, false, null, expectedAgentRunId);
    }

    /**
     * D-M05-01 §5.1: Same-transaction authoritative Hold creation kernel for Waitlist offers.
     * Shares 100% of C1 locking, balance conditional updates, GiST exclusion, 2-hold cap, DurableTimer,
     * and UnitDayPlanChanged logic, while using the offer's bounded expiration E and purpose='WAITLIST'.
     */
    public HoldResult createWaitlistHoldInTx(
        JdbcTemplate jdbc, IdentityService.Self self, Actor workerActor, UUID tenantId,
        TrustedCandidatePlan plan, UUID offerId, Instant explicitExpiresAt, FaultHook hook
    ) {
        String canonicalJson = CanonicalHoldPlan.canonicalJson(plan);
        String planDigest = CanonicalHoldPlan.planDigest(plan);
        UUID synthIdemKey = UUID.nameUUIDFromBytes(("wl-hold:" + tenantId + ":" + offerId).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var cmd = new HoldCommand(plan.planId(), planDigest, synthIdemKey);
        String reqDigest = CanonicalHoldPlan.requestDigest(tenantId, self.principalId(), plan.planId(), planDigest);
        return createHoldCoreInTx(jdbc, self, workerActor, tenantId, cmd, plan, canonicalJson,
            planDigest, reqDigest, reqDigest, hook == null ? p -> {} : hook, true, explicitExpiresAt, null);
    }

    private HoldResult createHoldCoreInTx(JdbcTemplate jdbc, IdentityService.Self self, Actor actor,
                                          UUID tenantId, HoldCommand command, TrustedCandidatePlan plan,
                                          String canonicalJson, String planDigest,
                                          String reqDigestV2, String reqDigestV1, FaultHook hook,
                                          boolean waitlistMode, Instant explicitExpiresAt, UUID expectedAgentRunId) {

            // 1. Verify trusted candidate belongs to this exact authenticated PATIENT principal.
            if (!plan.principalId().equals(self.principalId()) || !plan.patientId().equals(self.patientId())) {
                throw new HoldException(ErrorCode.UNAUTHORIZED, "candidate does not belong to authenticated patient");
            }

            // 2. Second in-lock receipt check for concurrent identical requests.
            var existingReceipts = queryReceipt(jdbc, tenantId, self.principalId(), command.idempotencyKey());
            if (!existingReceipts.isEmpty()) {
                var r = existingReceipts.getFirst();
                if (!r.requestDigest().equals(reqDigestV2) && !r.requestDigest().equals(reqDigestV1)) {
                    throw new HoldException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "idempotency key bound to a different request digest");
                }
                return new HoldResult(r.holdId(), tenantId, r.orderId(), r.orderRevision(),
                    r.planId(), r.planDigest(), r.createdAt(), r.expiresAt(), r.state(), r.version(), true);
            }

            // 2b. For persisted v3 schedule_plan rows: lock the patient's own plan row BEFORE locking resources (D-M04-01A §4).
            if (plan.v3Binding() != null) {
                var planRows = jdbc.query("""
                    SELECT owner_principal_id, patient_id, order_id, order_revision, plan_digest, state, expires_at, purpose, agent_run_id
                    FROM schedule_plan
                    WHERE tenant_id = ? AND id = ?
                    FOR UPDATE
                    """, (rs, n) -> {
                        var m = new LinkedHashMap<String, Object>();
                        m.put("owner", rs.getObject("owner_principal_id", UUID.class));
                        m.put("patient", rs.getObject("patient_id", UUID.class));
                        m.put("order", rs.getObject("order_id", UUID.class));
                        m.put("rev", rs.getLong("order_revision"));
                        m.put("digest", rs.getString("plan_digest"));
                        m.put("state", rs.getString("state"));
                        m.put("expires", rs.getObject("expires_at", OffsetDateTime.class).toInstant());
                        m.put("purpose", rs.getString("purpose"));
                        m.put("agentRunId", rs.getObject("agent_run_id", UUID.class));
                        return m;
                    },
                    tenantId, plan.planId());
                if (planRows.isEmpty()) {
                    throw new HoldException(ErrorCode.CONFLICT, "persisted schedule_plan not found");
                }
                String expectedPurpose = waitlistMode ? "WAITLIST" : (expectedAgentRunId != null ? "AGENT" : "BOOKING");
                if (!expectedPurpose.equals(planRows.getFirst().get("purpose"))) {
                    throw new HoldException(ErrorCode.CONFLICT, "schedule_plan purpose mismatch: expected " + expectedPurpose);
                }
                if (expectedAgentRunId != null && !expectedAgentRunId.equals(planRows.getFirst().get("agentRunId"))) {
                    throw new HoldException(ErrorCode.CONFLICT, "schedule_plan agent_run_id mismatch");
                }
                var pr = planRows.getFirst();
                if (!self.principalId().equals(pr.get("owner")) || !self.patientId().equals(pr.get("patient"))) {
                    throw new HoldException(ErrorCode.UNAUTHORIZED, "schedule_plan does not belong to authenticated patient");
                }
                if (!plan.orderId().equals(pr.get("order")) || plan.expectedRevision() != ((Long) pr.get("rev"))) {
                    throw new HoldException(ErrorCode.STALE, "schedule_plan order/revision mismatch");
                }
                if (!planDigest.equals(pr.get("digest"))) {
                    throw new HoldException(ErrorCode.CONFLICT, "schedule_plan digest mismatch");
                }
                String st = (String) pr.get("state");
                if ("SELECTED".equals(st)) {
                    throw new HoldException(ErrorCode.CONFLICT, "schedule_plan already selected");
                }
                if ("SUPERSEDED".equals(st)) {
                    throw new HoldException(ErrorCode.STALE, "schedule_plan superseded by newer group");
                }
                if (!"VERIFIED".equals(st)) {
                    throw new HoldException(ErrorCode.INVALID_STATE, "schedule_plan not in VERIFIED state: " + st);
                }
            }

            // 3. Revalidate full order ownership, exact revision, and latest rule bindings.
            var expectations = plan.items().stream()
                .map(i -> new OrderRuleExpectation(i.itemId(), i.ruleRef(), i.ruleDigest()))
                .toList();
            var order = identity.checkOrderRulesInTx(actor, plan.orderId(), plan.expectedRevision(), expectations);
            if (!order.patientId().equals(self.patientId())) {
                throw new HoldException(ErrorCode.UNAUTHORIZED, "order does not belong to patient");
            }

            com.medslot.infrastructure.observation.Observation.correlation(tenantId,plan.orderId());
            // 4. Reject if planId already used, order already HELD/CONFIRMED, or patient hit max active holds.
            Integer existingPlan = jdbc.queryForObject(
                "SELECT count(*) FROM booking_hold WHERE tenant_id=? AND plan_id=?",
                Integer.class, tenantId, plan.planId());
            if (existingPlan != null && existingPlan > 0) {
                throw new HoldException(ErrorCode.CONFLICT, "planId already used");
            }
            Integer activeOrderHolds = jdbc.queryForObject(
                "SELECT count(*) FROM booking_hold WHERE tenant_id=? AND order_id=? AND (state = 'HELD' OR (state = 'CONFIRMED' AND commitment_ended_at IS NULL))",
                Integer.class, tenantId, plan.orderId());
            if (activeOrderHolds != null && activeOrderHolds > 0) {
                throw new HoldException(ErrorCode.CONFLICT, "order already has an active or confirmed hold");
            }
            Integer activePatientHolds = jdbc.queryForObject(
                "SELECT count(*) FROM booking_hold WHERE tenant_id=? AND patient_id=? AND state='HELD'",
                Integer.class, tenantId, self.patientId());
            int activeChangeOffers = WaitlistDeltaSupport.countActiveChangeOffersForPatient(jdbc, tenantId, self.patientId());
            int totalActiveRes = (activePatientHolds == null ? 0 : activePatientHolds) + activeChangeOffers;
            if (totalActiveRes >= policy.maxActiveHoldsPerPatient()) {
                throw new HoldException(ErrorCode.LIMIT_EXCEEDED,
                    "patient active hold/offer limit reached (" + totalActiveRes + "/" + policy.maxActiveHoldsPerPatient() + ")");
            }

            if (!waitlistMode) {
                Instant cooldownNow=jdbc.queryForObject("SELECT clock_timestamp()",OffsetDateTime.class).toInstant();
                var expiries=jdbc.query("""
                    SELECT h.expires_at FROM booking_hold h JOIN schedule_plan p
                      ON p.tenant_id=h.tenant_id AND p.id=h.plan_id AND p.patient_id=h.patient_id
                    WHERE h.tenant_id=? AND h.patient_id=? AND p.purpose IN ('BOOKING','AGENT')
                      AND h.state IN ('EXPIRED','HELD') AND h.expires_at>? AND h.expires_at<=?
                    ORDER BY h.expires_at DESC,h.id DESC LIMIT 3
                    """,(rs,n)->rs.getObject(1,OffsetDateTime.class).toInstant(),tenantId,self.patientId(),
                    OffsetDateTime.ofInstant(cooldownNow.minusSeconds(900),ZoneOffset.UTC),OffsetDateTime.ofInstant(cooldownNow,ZoneOffset.UTC));
                Instant retryAt=com.medslot.domain.overload.AdmissionAlgorithms.cooldownUntil(cooldownNow,expiries);
                if(retryAt!=null)throw new HoldException(retryAt);
            }

            // 5. Resolve and lock each item in deterministic itemId text order.
            var allowedSubs = new HashSet<>(plan.allowedSubstitutions() == null ? List.of() : plan.allowedSubstitutions());
            var orderItemById = new HashMap<UUID, OrderItem>();
            for (var oi : order.items()) orderItemById.put(oi.id(), oi);

            var sortedPlanItems = new ArrayList<>(plan.items());
            sortedPlanItems.sort(Comparator.comparing(i -> i.itemId().toString().toLowerCase(Locale.ROOT)));

            var lockedItems = new ArrayList<LockedItem>(sortedPlanItems.size());
            var stockDemands = new TreeMap<UUID, Long>(Comparator.comparing(UUID::toString));
            var quotaDemands = new TreeMap<UUID, Long>(Comparator.comparing(UUID::toString));
            var quotaDefsById = new HashMap<UUID, QuotaDefinition>();
            var occupancyDays = new TreeSet<>(OccupancyDayKey.ORDER);
            var usageSubjects = new TreeSet<>(UsageSubjectKey.ORDER);
            usageSubjects.add(new UsageSubjectKey("PATIENT", self.patientId()));
            var selectedUnitIds = new LinkedHashSet<UUID>();
            var patientSpans = new ArrayList<SpanEntry>();
            var unitSpans = new HashMap<UUID, List<SpanEntry>>();
            var serviceEndByItem = new HashMap<UUID, Instant>();
            var serviceStartByItem = new HashMap<UUID, Instant>();

            Instant earliestOccupationStart = null;
            Instant maxOccupationEnd = null;

            for (var pi : sortedPlanItems) {
                for (var sub : pi.substitutions()) {
                    if (!allowedSubs.contains(sub)) {
                        throw new HoldException(ErrorCode.UNAUTHORIZED, "unpermitted substitution in plan item");
                    }
                }
                var oi = orderItemById.get(pi.itemId());
                if (oi == null) throw new HoldException(ErrorCode.CONFLICT, "unknown order item");
                var resolved = identity.resolveOrderItemInTx(actor, oi, pi.combinationId(), pi.substitutions(),
                    pi.serviceStart(), pi.resourceVersions(), pi.units(), pi.quotaExpectations());
                var sel = resolved.selection();
                var cfg = resolved.configuration();

                Instant pStart = sel.patientOccupation().start();
                Instant pEnd = sel.patientOccupation().end();
                if (sel.serviceStart().isBefore(plan.windowStart()) || sel.serviceEnd().isAfter(plan.windowEnd())
                    || pStart.isBefore(plan.windowStart()) || pEnd.isAfter(plan.windowEnd())) {
                    throw new HoldException(ErrorCode.CONFLICT, "service or patient occupation outside window");
                }
                serviceStartByItem.put(pi.itemId(), sel.serviceStart());
                serviceEndByItem.put(pi.itemId(), sel.serviceEnd());
                patientSpans.add(new SpanEntry(pi.itemId(), pStart, pEnd));
                earliestOccupationStart = earliestOccupationStart == null || pStart.isBefore(earliestOccupationStart)
                    ? pStart : earliestOccupationStart;
                maxOccupationEnd = maxOccupationEnd == null || pEnd.isAfter(maxOccupationEnd) ? pEnd : maxOccupationEnd;
                for (var day : CanonicalHoldPlan.utcDaysCovered(pStart, pEnd)) {
                    occupancyDays.add(new OccupancyDayKey("PATIENT", self.patientId(), day));
                }

                var unitByParent = new HashMap<String, UUID>();
                for (var u : pi.units()) {
                    unitByParent.put(u.resourceKind().name() + ":" + u.resourceId(), u.unitId());
                }
                for (var res : sel.resources()) {
                    UUID unitId = unitByParent.get(res.resourceKind().name() + ":" + res.resourceId());
                    if (unitId == null) throw new HoldException(ErrorCode.CONFLICT, "missing unit choice for resource");
                    selectedUnitIds.add(unitId);
                    usageSubjects.add(new UsageSubjectKey("UNIT", unitId));
                    Instant rStart = res.start();
                    Instant rEnd = res.end();
                    unitSpans.computeIfAbsent(unitId, k -> new ArrayList<>()).add(new SpanEntry(pi.itemId(), rStart, rEnd));
                    earliestOccupationStart = rStart.isBefore(earliestOccupationStart) ? rStart : earliestOccupationStart;
                    maxOccupationEnd = rEnd.isAfter(maxOccupationEnd) ? rEnd : maxOccupationEnd;
                    for (var day : CanonicalHoldPlan.utcDaysCovered(rStart, rEnd)) {
                        occupancyDays.add(new OccupancyDayKey("UNIT", unitId, day));
                    }
                }

                for (var need : cfg.consumables()) {
                    stockDemands.merge(need.consumableId(), (long) need.quantity(), Math::addExact);
                }
                var needByConsumable = new HashMap<UUID, Long>();
                for (var need : cfg.consumables()) {
                    needByConsumable.put(need.consumableId(), (long) need.quantity());
                }
                for (var qDef : cfg.quotaDefinitions()) {
                    quotaDefsById.put(qDef.id(), qDef);
                    long qty = qDef.resourceKind() == QuotaResourceKind.CONSUMABLE
                        ? needByConsumable.getOrDefault(qDef.resourceId(), 0L) : 1L;
                    if (qty <= 0) throw new HoldException(ErrorCode.CONFLICT, "invalid quota demand");
                    quotaDemands.merge(qDef.id(), qty, Math::addExact);
                }
                lockedItems.add(new LockedItem(pi, sel, cfg));
            }

            // 6. Strict full version key-set equality (r4 §9.1 & §9.6.1 A): missing/extra keys are rejected.
            var expectedFacts = plan.expectedFactVersions();
            if (expectedFacts == null) {
                throw new HoldException(ErrorCode.INVALID_INPUT, "expectedFactVersions is required");
            }
            if (!stockDemands.keySet().equals(expectedFacts.stockBalanceVersions().keySet())) {
                throw new HoldException(ErrorCode.INVALID_INPUT, "stockBalanceVersions key set must exactly match required consumables");
            }
            if (!quotaDemands.keySet().equals(expectedFacts.quotaUsageVersions().keySet())) {
                throw new HoldException(ErrorCode.INVALID_INPUT, "quotaUsageVersions key set must exactly match required quota buckets");
            }
            if (!occupancyDays.equals(expectedFacts.occupancyDayVersions().keySet())) {
                throw new HoldException(ErrorCode.INVALID_INPUT, "occupancyDayVersions key set must exactly match derived UTC occupancy days");
            }
            if (!usageSubjects.equals(expectedFacts.usageSubjectVersions().keySet())) {
                throw new HoldException(ErrorCode.INVALID_INPUT, "usageSubjectVersions key set must exactly match derived unit/patient subjects");
            }

            // 7. Lock stock_balance, quota_balance, occupancy_day_version, and usage_subject_version in sorted order.
            var lockedStockTotal = new HashMap<UUID, Long>();
            var lockedStockVersion = new HashMap<UUID, Long>();
            for (var cid : stockDemands.keySet()) {
                var rows = jdbc.query("""
                    SELECT c.initial_quantity, b.reserved, b.consumed, b.version
                    FROM consumable_resource c
                    JOIN stock_balance b ON (b.tenant_id, b.consumable_id) = (c.tenant_id, c.id)
                    WHERE c.tenant_id = ? AND c.id = ?
                    FOR UPDATE OF b
                    """, (rs, n) -> new long[]{rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)},
                    tenantId, cid);
                if (rows.isEmpty()) throw new HoldException(ErrorCode.CONFLICT, "missing stock_balance row");
                long[] r = rows.getFirst();
                if (!Objects.equals(expectedFacts.stockBalanceVersions().get(cid), r[3])) {
                    throw new HoldException(ErrorCode.STALE, "stale stock_balance version for " + cid);
                }
                lockedStockTotal.put(cid, r[0]);
                lockedStockVersion.put(cid, r[3]);
            }

            var lockedQuotaVersion = new HashMap<UUID, Long>();
            for (var bid : quotaDemands.keySet()) {
                var rows = jdbc.query("""
                    SELECT general_held, general_used, version
                    FROM quota_balance
                    WHERE tenant_id = ? AND bucket_id = ?
                    FOR UPDATE
                    """, (rs, n) -> new long[]{rs.getLong(1), rs.getLong(2), rs.getLong(3)},
                    tenantId, bid);
                if (rows.isEmpty()) throw new HoldException(ErrorCode.CONFLICT, "missing quota_balance row");
                long[] r = rows.getFirst();
                if (!Objects.equals(expectedFacts.quotaUsageVersions().get(bid), r[2])) {
                    throw new HoldException(ErrorCode.STALE, "stale quota_balance version for " + bid);
                }
                lockedQuotaVersion.put(bid, r[2]);
            }

            for (var key : occupancyDays) {
                var rows = jdbc.query("""
                    SELECT version FROM occupancy_day_version
                    WHERE tenant_id = ? AND subject_kind = ? AND subject_id = ? AND utc_day = ?
                    FOR UPDATE
                    """, (rs, n) -> rs.getLong(1),
                    tenantId, key.subjectKind(), key.subjectId(), key.utcDay());
                long actual = rows.isEmpty() ? 0L : rows.getFirst();
                if (!Objects.equals(expectedFacts.occupancyDayVersions().get(key), actual)) {
                    throw new HoldException(ErrorCode.STALE, "stale occupancy_day_version for " + key);
                }
            }

            for (var subj : usageSubjects) {
                var rows = jdbc.query("""
                    SELECT version FROM usage_subject_version
                    WHERE tenant_id = ? AND subject_kind = ? AND subject_id = ?
                    FOR UPDATE
                    """, (rs, n) -> rs.getLong(1),
                    tenantId, subj.subjectKind(), subj.subjectId());
                long actual = rows.isEmpty() ? 0L : rows.getFirst();
                if (!Objects.equals(expectedFacts.usageSubjectVersions().get(subj), actual)) {
                    throw new HoldException(ErrorCode.STALE, "stale usage_subject_version for " + subj);
                }
            }

            // 8. Re-read database clock AFTER locks are acquired; recheck session (or principal active in waitlistMode), plan expiry, and BOOK policy.
            Instant now = CanonicalHoldPlan.truncateToMicros(
                jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
            if (!waitlistMode) {
                Integer validSession = jdbc.queryForObject("""
                    SELECT count(*) FROM auth_session
                    WHERE tenant_id = ? AND principal_id = ? AND token_hash = ?
                      AND revoked_at IS NULL AND expires_at > ?
                    """, Integer.class, tenantId, self.principalId(), actor.sessionHash(), OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
                if (validSession == null || validSession != 1) {
                    throw new HoldException(ErrorCode.UNAUTHORIZED, "session expired or revoked after lock");
                }
            }
            if (!plan.planExpiresAt().isAfter(now)) {
                throw new HoldException(ErrorCode.PLAN_EXPIRED, "candidate plan expired");
            }
            for (var li : lockedItems) {
                IdentityService.validateBookingActionInTx(li.config().rules(), BookingAction.BOOK, li.planItem().serviceStart(), now);
            }
            Instant ttlEnd = now.plus(policy.ttl());
            Instant expiresAt = ttlEnd.isBefore(plan.planExpiresAt()) ? ttlEnd : plan.planExpiresAt();
            if (explicitExpiresAt != null && explicitExpiresAt.isBefore(expiresAt)) {
                expiresAt = explicitExpiresAt;
            }
            if (earliestOccupationStart != null && earliestOccupationStart.isBefore(expiresAt)) {
                expiresAt = earliestOccupationStart;
            }
            expiresAt = CanonicalHoldPlan.truncateToMicros(expiresAt);
            if (!expiresAt.isAfter(now)) {
                throw new HoldException(ErrorCode.PLAN_EXPIRED, "computed hold expiresAt <= now");
            }

            // 9. Check real persisted actual_usage (units) and exam_task (patient actual usage) under lock.
            for (var entry : unitSpans.entrySet()) {
                for (var s : entry.getValue()) {
                    Integer busy = jdbc.queryForObject("""
                        SELECT count(*) FROM actual_usage
                        WHERE tenant_id = ? AND unit_id = ?
                          AND usage_span && tstzrange(?, ?, '[)')
                        """, Integer.class, tenantId, entry.getKey(),
                        OffsetDateTime.ofInstant(s.start(), ZoneOffset.UTC),
                        OffsetDateTime.ofInstant(s.end(), ZoneOffset.UTC));
                    if (busy != null && busy > 0) {
                        throw new HoldException(ErrorCode.USAGE_BUSY, "unit blocked by actual_usage");
                    }
                }
            }
            for (var ps : patientSpans) {
                Integer pBusy = jdbc.queryForObject("""
                    SELECT count(*) FROM exam_task
                    WHERE tenant_id = ? AND patient_id = ? AND patient_actual_span IS NOT NULL
                      AND patient_actual_span && tstzrange(?, ?, '[)')
                    """, Integer.class, tenantId, self.patientId(),
                    OffsetDateTime.ofInstant(ps.start(), ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(ps.end(), ZoneOffset.UTC));
                if (pBusy != null && pBusy > 0) {
                    throw new HoldException(ErrorCode.USAGE_BUSY, "patient blocked by actual usage");
                }
            }

            // 10. Verify V38 order DAG dependencies and intra-order non-overlap.
            for (var oi : order.items()) {
                Instant depStart = serviceStartByItem.get(oi.id());
                for (var edge : oi.prerequisites()) {
                    Instant prereqEnd = serviceEndByItem.get(edge.prerequisiteItemId());
                    if (prereqEnd == null || depStart == null || depStart.isBefore(prereqEnd.plusSeconds(edge.minGapSeconds()))) {
                        throw new HoldException(ErrorCode.CONFLICT, "order DAG min_gap_seconds violated");
                    }
                }
            }
            patientSpans.sort(Comparator.comparing(SpanEntry::start).thenComparing(SpanEntry::end));
            for (int i = 1; i < patientSpans.size(); i++) {
                if (patientSpans.get(i - 1).end().isAfter(patientSpans.get(i).start())) {
                    throw new HoldException(ErrorCode.CONFLICT, "intra-order patient occupation overlap");
                }
            }
            for (var spans : unitSpans.values()) {
                spans.sort(Comparator.comparing(SpanEntry::start).thenComparing(SpanEntry::end));
                for (int i = 1; i < spans.size(); i++) {
                    if (spans.get(i - 1).end().isAfter(spans.get(i).start())) {
                        throw new HoldException(ErrorCode.CONFLICT, "intra-order unit occupation overlap");
                    }
                }
            }

            // 11. Atomic writes in the same root transaction.
            UUID holdId = UUID.randomUUID();
            var nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
            var expOdt = OffsetDateTime.ofInstant(expiresAt, ZoneOffset.UTC);

            jdbc.update("""
                INSERT INTO booking_hold(tenant_id,id,principal_id,patient_id,order_id,order_revision,
                  plan_id,plan_digest,canonical_plan,created_at,expires_at,state,version,released_at,confirmed_at)
                VALUES (?,?,?,?,?,?,?,?,?::jsonb,?,?,'HELD',1,NULL,NULL)
                """, tenantId, holdId, self.principalId(), self.patientId(), order.id(), order.revision(),
                plan.planId(), planDigest, canonicalJson, nowOdt, expOdt);

            for (var li : lockedItems) {
                var sel = li.selection();
                jdbc.update("""
                    INSERT INTO hold_item(tenant_id,hold_id,item_id,patient_id,order_id,order_revision,
                      service_start,service_end,patient_span,active)
                    VALUES (?,?,?,?,?,?,?,?,tstzrange(?,?,'[)'),true)
                    """, tenantId, holdId, li.planItem().itemId(), self.patientId(), order.id(), order.revision(),
                    OffsetDateTime.ofInstant(sel.serviceStart(), ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(sel.serviceEnd(), ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(sel.patientOccupation().start(), ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(sel.patientOccupation().end(), ZoneOffset.UTC));

                var unitByParent = new HashMap<String, UUID>();
                for (var u : li.planItem().units()) {
                    unitByParent.put(u.resourceKind().name() + ":" + u.resourceId(), u.unitId());
                }
                for (var res : sel.resources()) {
                    UUID unitId = unitByParent.get(res.resourceKind().name() + ":" + res.resourceId());
                    jdbc.update("""
                        INSERT INTO resource_allocation(tenant_id,hold_id,item_id,resource_kind,parent_id,unit_id,span,active)
                        VALUES (?,?,?,?,?,?,tstzrange(?,?,'[)'),true)
                        """, tenantId, holdId, li.planItem().itemId(), res.resourceKind().name(),
                        res.resourceId(), unitId,
                        OffsetDateTime.ofInstant(res.start(), ZoneOffset.UTC),
                        OffsetDateTime.ofInstant(res.end(), ZoneOffset.UTC));
                }

                for (var need : li.config().consumables()) {
                    jdbc.update("""
                        INSERT INTO stock_reservation(tenant_id,hold_id,item_id,consumable_id,quantity,released_at,consumed_at)
                        VALUES (?,?,?,?,?,NULL,NULL)
                        """, tenantId, holdId, li.planItem().itemId(), need.consumableId(), (long) need.quantity());
                }
                var needByConsumable = new HashMap<UUID, Long>();
                for (var need : li.config().consumables()) needByConsumable.put(need.consumableId(), (long) need.quantity());
                for (var qDef : li.config().quotaDefinitions()) {
                    long qty = qDef.resourceKind() == QuotaResourceKind.CONSUMABLE
                        ? needByConsumable.get(qDef.resourceId()) : 1L;
                    jdbc.update("""
                        INSERT INTO quota_reservation(tenant_id,hold_id,item_id,bucket_id,quantity,released_at,consumed_at)
                        VALUES (?,?,?,?,?,NULL,NULL)
                        """, tenantId, holdId, li.planItem().itemId(), qDef.id(), qty);
                }
            }

            for (var entry : stockDemands.entrySet()) {
                UUID cid = entry.getKey();
                long qty = entry.getValue();
                long total = lockedStockTotal.get(cid);
                long expectedVer = lockedStockVersion.get(cid);
                var updated = jdbc.query("""
                    UPDATE stock_balance
                    SET reserved = reserved + ?, version = version + 1
                    WHERE tenant_id = ? AND consumable_id = ? AND version = ?
                      AND ? > 0 AND ? <= ? - consumed - reserved
                    RETURNING version
                    """, (rs, n) -> rs.getLong(1), qty, tenantId, cid, expectedVer, qty, qty, total);
                if (updated.size() != 1) {
                    throw new HoldException(ErrorCode.INSUFFICIENT_STOCK, "insufficient stock for consumable " + cid);
                }
            }

            for (var entry : quotaDemands.entrySet()) {
                UUID bid = entry.getKey();
                long qty = entry.getValue();
                long generalCap = quotaDefsById.get(bid).generalCapacity();
                long expectedVer = lockedQuotaVersion.get(bid);
                var updated = jdbc.query("""
                    UPDATE quota_balance
                    SET general_held = general_held + ?, version = version + 1
                    WHERE tenant_id = ? AND bucket_id = ? AND version = ?
                      AND ? > 0 AND ? <= ? - general_used - general_held
                    RETURNING version
                    """, (rs, n) -> rs.getLong(1), qty, tenantId, bid, expectedVer, qty, qty, generalCap);
                if (updated.size() != 1) {
                    throw new HoldException(ErrorCode.INSUFFICIENT_QUOTA, "insufficient general quota for bucket " + bid);
                }
            }

            var unitDayChanges = new ArrayList<com.medslot.infrastructure.availability.UnitDayProjectionPipeline.DayVersionChange>();
            for (var key : occupancyDays) {
                Long newVer = jdbc.queryForObject("""
                    INSERT INTO occupancy_day_version(tenant_id,subject_kind,subject_id,utc_day,version)
                    VALUES (?,?,?,?,1)
                    ON CONFLICT (tenant_id,subject_kind,subject_id,utc_day)
                    DO UPDATE SET version = occupancy_day_version.version + 1
                    RETURNING version
                    """, Long.class, tenantId, key.subjectKind(), key.subjectId(), key.utcDay());
                if ("UNIT".equals(key.subjectKind()) && newVer != null) {
                    unitDayChanges.add(new com.medslot.infrastructure.availability.UnitDayProjectionPipeline.DayVersionChange(
                        key.subjectId(), key.utcDay(), newVer));
                }
            }
            com.medslot.infrastructure.availability.UnitDayProjectionPipeline.appendUnitDayChangedEvents(
                outbox, tenantId, "HOLD", holdId, 1L, unitDayChanges, now);

            var resultPayload = new LinkedHashMap<String, Object>();
            resultPayload.put("holdId", holdId.toString());
            resultPayload.put("orderId", order.id().toString());
            resultPayload.put("orderRevision", order.revision());
            resultPayload.put("planId", plan.planId().toString());
            resultPayload.put("planDigest", planDigest);
            resultPayload.put("createdAt", now.toString());
            resultPayload.put("expiresAt", expiresAt.toString());
            String receiptJson;
            try { receiptJson = MAPPER.writeValueAsString(resultPayload); }
            catch (Exception e) { throw new IllegalStateException(e); }

            jdbc.update("""
                INSERT INTO operation_receipt(tenant_id,principal_id,operation_type,idempotency_key,
                  request_digest,hold_id,created_at,result_payload)
                VALUES (?,?,?,?,?,?,?,?::jsonb)
                """, tenantId, self.principalId(), OP_CREATE_HOLD, command.idempotencyKey(), reqDigestV2, holdId, nowOdt, receiptJson);
            hook.onStage(FaultPoint.AFTER_RECEIPT);

            outbox.append(tenantId.toString(), HoldEventEnvelope.createdEventId(holdId),
                HoldEventEnvelope.holdCreated(tenantId, holdId, expiresAt));
            hook.onStage(FaultPoint.AFTER_OUTBOX);

            timer.create(tenantId.toString(), HoldEventEnvelope.expiryTimerKey(holdId), expiresAt,
                HoldEventEnvelope.expiryDueEventId(holdId),
                HoldEventEnvelope.holdExpiryDue(tenantId, holdId, 1L, expiresAt));
            hook.onStage(FaultPoint.AFTER_TIMER);

            if (plan.v3Binding() != null) {
                int updatedPlan = jdbc.update("""
                    UPDATE schedule_plan
                    SET state = 'SELECTED', selected_hold_id = ?
                    WHERE tenant_id = ? AND id = ? AND owner_principal_id = ? AND plan_digest = ? AND state = 'VERIFIED'
                    """, holdId, tenantId, plan.planId(), self.principalId(), planDigest);
                if (updatedPlan != 1) {
                    throw new HoldException(ErrorCode.CONFLICT, "failed to consume VERIFIED schedule_plan row");
                }
                hook.onStage(FaultPoint.AFTER_PLAN_CONSUME);
            com.medslot.infrastructure.observation.Observation.committed(com.medslot.infrastructure.observation.Observation.Operation.BOOKING,com.medslot.infrastructure.observation.Observation.Outcome.COMMITTED);
            }

            return new HoldResult(holdId, tenantId, order.id(), order.revision(), plan.planId(), planDigest,
                now, expiresAt, "HELD", 1L, false);
    }

    private static String sqlState(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx && sqlEx.getSQLState() != null) return sqlEx.getSQLState();
            cur = cur.getCause();
        }
        return null;
    }
}
