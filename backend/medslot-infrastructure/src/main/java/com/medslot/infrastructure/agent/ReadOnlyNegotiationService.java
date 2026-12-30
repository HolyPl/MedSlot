package com.medslot.infrastructure.agent;

import com.medslot.domain.agent.ConflictDiagnosticsAndWhatIf;
import com.medslot.domain.agent.ConflictDiagnosticsAndWhatIf.*;
import com.medslot.domain.agent.ConstraintCompiler;
import com.medslot.domain.agent.ConstraintCompiler.*;
import com.medslot.domain.agent.ConstraintIr;
import com.medslot.domain.agent.ConstraintIr.*;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.scheduling.FiniteOrderModel.SolveStatus;
import com.medslot.domain.scheduling.TieredOrderScheduler.CpSatDelegate;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.availability.OrderCandidateFacade;
import com.medslot.infrastructure.availability.OrderCandidateFacade.*;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import java.sql.Connection;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * D-M08-01 §2: Authoritative Java read-only negotiation facade for synthetic PATIENT self-service.
 *
 * <p>Strictly enforces:
 * - PATIENT-only self authorization (never borrows ADMIN or reads other patients' orders).
 * - Session-scoped alias isolation (o1, i1, eq1, st1) — raw UUIDs, tenantId, patientId, tokens,
 *   balances, and internal table names NEVER leave Java to the model.
 * - Single short RR READ ONLY snapshot per evaluation round, followed by pure in-memory solving
 *   (Java + optional Linux Docker CP-SAT) and independent IR replay verification.
 * - ZERO persistence side effects (never writes schedule_plan, booking_hold, outbox_event, receipts).
 */
public final class ReadOnlyNegotiationService {

    public static final String TRIAL_ONLY_NOTICE = "试算结果，未预占、未预约";

    public static final class NegotiationException extends RuntimeException {
        private final int status;
        private final String code;

        public NegotiationException(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        public int status() { return status; }
        public String code() { return code; }
    }

    // ---- Model-Safe Public Views (Aliases ONLY, Zero UUIDs/PII/Secrets) ----

    public record ItemPublicView(
        String itemAlias,
        String displayName,
        long serviceDurationSeconds,
        List<String> allowedEquipmentAliases,
        List<String> allowedStaffAliases
    ) {}

    public record OrderPublicView(
        String orderAlias,
        long orderRevision,
        String policyDigest,
        String zoneId,
        Instant anchorAsOf,
        List<ItemPublicView> items,
        List<DagEdge> dependencies,
        Map<String, String> equipmentDisplayByAlias,
        Map<String, String> staffDisplayByAlias
    ) {}

    /**
     * Java-side authoritative alias table bound to (actor, tenant, sessionRef, turnId).
     * Never serialized to the Python model process; invalidated on every new turn or actor change.
     */
    public record SessionAliasContext(
        String contextRef,
        UUID tenantId,
        UUID patientPrincipalId,
        UUID patientId,
        Instant anchorAsOf,
        List<OrderPublicView> orders,
        Map<String, UUID> orderUuidByAlias,
        Map<String, Long> orderRevisionByAlias,
        Map<String, Map<String, UUID>> itemUuidByOrderAndAlias,
        Map<String, Map<UUID, String>> itemAliasByOrderAndUuid,
        Map<String, UUID> equipmentUuidByAlias,
        Map<UUID, String> equipmentAliasByUuid,
        Map<String, UUID> staffUuidByAlias,
        Map<UUID, String> staffAliasByUuid
    ) {}

    public record CandidatePublicView(
        String candidateAlias,
        String domainId,
        String snapshotDigest,
        Map<String, CandidateSlot> slotsByItemAlias,
        long objectiveScore,
        Map<String, Boolean> softPreferenceHits,
        Map<String, List<String>> roomNamesByItemAlias,
        Map<String, String> substitutionNotesByItemAlias
    ) {
        public CandidatePublicView(
            String candidateAlias, String domainId, String snapshotDigest,
            Map<String, CandidateSlot> slotsByItemAlias, long objectiveScore,
            Map<String, Boolean> softPreferenceHits
        ) {
            this(candidateAlias, domainId, snapshotDigest, slotsByItemAlias, objectiveScore,
                softPreferenceHits, Map.of(), Map.of());
        }
    }

    /**
     * D-M08-06 §2.1: Computes live FACTS_V3 digest inside an ALREADY-OPEN RR READ ONLY connection.
     */
    public String readCurrentFactsDigestInTx(
        Connection conn, UUID tenantId, UUID patientId, UUID orderId, long orderRevision,
        Instant windowStart, Instant windowEnd
    ) {
        try {
            return new OrderCandidateFacade(identity).readFactsDigestWithinCurrentTx(
                conn, tenantId, patientId, orderId, orderRevision, windowStart, windowEnd);
        } catch (IdentityService.NotFound nf) {
            throw new NegotiationException(404, "ORDER_NOT_FOUND", "Order not found");
        } catch (IdentityService.Conflict cf) {
            throw new NegotiationException(409, "STALE_ORDER_REVISION", "Order revision changed");
        } catch (IdentityService.ClockUncertain cu) {
            throw new NegotiationException(503, "CLOCK_UNCERTAIN", cu.getMessage());
        }
    }

    public record EvalRecord(
        String branchId,
        String domainId,
        String snapshotDigest,
        String engine,
        EvalStatus status,
        ProofScope proofScope,
        boolean domainTruncated,
        String reasonCode
    ) {}

    public record ReadOnlyEvalResponse(
        String requestId,
        String contextRef,
        String orderAlias,
        long orderRevision,
        long constraintVersion,
        String irDigest,
        String factsDigest,
        String domainId,
        String engine,
        EvalStatus status,
        ProofScope proofScope,
        boolean domainTruncated,
        String trialOnlyNotice,
        List<CandidatePublicView> candidates,
        DiagnosisResult diagnosis,
        EvalRecord primaryEval,
        List<EvalRecord> simulationEvals
    ) {}

    private final IdentityService identity;

    public ReadOnlyNegotiationService(IdentityService identity) {
        this.identity = Objects.requireNonNull(identity, "identity");
    }

    /**
     * Loads the authenticated PATIENT's eligible unbooked exam orders and active booking rules
     * in a single short READ ONLY transaction, minting fresh session-scoped aliases.
     */
    public SessionAliasContext loadPatientReadOnlyContext(Actor patientActor, UUID tenantId) {
        return loadPatientReadOnlyContextInternal(patientActor, tenantId, null);
    }

    /**
     * D-M08-04 §1.2: Authorized single-order read-only context lookup (supports 21st+ unbooked order
     * without widening general LIMIT 20 listing or leaking raw UUIDs).
     */
    public SessionAliasContext loadPatientReadOnlyContextForOrder(Actor patientActor, UUID tenantId, UUID targetOrderId) {
        if (targetOrderId == null) {
            throw new NegotiationException(400, "ORDER_ID_REQUIRED", "targetOrderId is required");
        }
        return loadPatientReadOnlyContextInternal(patientActor, tenantId, targetOrderId);
    }

    private SessionAliasContext loadPatientReadOnlyContextInternal(Actor patientActor, UUID tenantId, UUID targetOrderId) {
        if (patientActor == null || tenantId == null) {
            throw new NegotiationException(401, "UNAUTHENTICATED", "Patient actor and tenantId are required");
        }
        if (!patientActor.tenantId().equals(tenantId)) {
            throw new NegotiationException(403, "CROSS_TENANT_DENIED", "Cross-tenant access denied");
        }
        String ctxRef = "ctx-" + UUID.randomUUID().toString().substring(0, 12);

        try (Connection conn = identity.dataSource().getConnection()) {
            conn.setAutoCommit(false);
            conn.setReadOnly(true);
            conn.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            try {
                JdbcTemplate tx = new JdbcTemplate(new SingleConnectionDataSource(conn, true));

                // Re-verify active PATIENT principal + active session inside read-only snapshot
                List<Map<String, Object>> authRows = tx.queryForList("""
                    SELECT p.patient_id
                    FROM principal p
                    JOIN tenant t ON t.id = p.tenant_id
                    JOIN principal_role pr ON pr.tenant_id = p.tenant_id AND pr.principal_id = p.id AND pr.role = 'PATIENT'
                    JOIN auth_session s ON s.tenant_id = p.tenant_id AND s.principal_id = p.id
                         AND s.token_hash = ? AND s.revoked_at IS NULL AND s.expires_at > clock_timestamp()
                    WHERE p.tenant_id = ? AND p.id = ? AND p.patient_id IS NOT NULL
                      AND p.active AND t.active
                    LIMIT 1
                    """, patientActor.sessionHash(), tenantId, patientActor.id());
                if (authRows.isEmpty()) {
                    throw new NegotiationException(403, "PATIENT_ROLE_OR_SESSION_INVALID",
                        "Only an active authenticated PATIENT session may load read-only negotiation context");
                }
                UUID patientId = (UUID) authRows.getFirst().get("patient_id");
                Instant asOf = tx.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
                SessionAliasContext result = buildSessionAliasContextInTx(tx, tenantId, patientActor.id(), patientId, targetOrderId, asOf);
                conn.commit();
                return result;
            } finally {
                conn.rollback();
            }
        } catch (NegotiationException ne) {
            throw ne;
        } catch (IdentityService.ClockUncertain cu) {
            throw new NegotiationException(503, "CLOCK_UNCERTAIN", cu.getMessage());
        } catch (Exception e) {
            throw new NegotiationException(500, "READ_CONTEXT_FAILED", "Failed to load patient read-only context: " + e.getMessage());
        }
    }

    private SessionAliasContext buildSessionAliasContextInTx(
        JdbcTemplate tx, UUID tenantId, UUID principalId, UUID patientId, UUID targetOrderId, Instant asOf
    ) {
        String ctxRef = "ctx-" + UUID.randomUUID().toString().substring(0, 12);
        // Load ONLY this patient's orders that do NOT have an active appointment or HELD booking_hold
        List<Map<String, Object>> orderRows;
                if (targetOrderId != null) {
                    orderRows = tx.queryForList("""
                        SELECT o.id AS order_id,
                               (SELECT MAX(r.revision) FROM exam_order_revision r
                                WHERE r.tenant_id = o.tenant_id AND r.order_id = o.id) AS latest_rev
                        FROM exam_order o
                        WHERE o.tenant_id = ? AND o.patient_id = ? AND o.id = ?
                          AND NOT EXISTS (
                              SELECT 1 FROM appointment a
                              WHERE a.tenant_id = o.tenant_id AND a.order_id = o.id AND a.status <> 'CANCELLED'
                          )
                          AND NOT EXISTS (
                              SELECT 1 FROM booking_hold h
                              WHERE h.tenant_id = o.tenant_id AND h.order_id = o.id AND h.state = 'HELD'
                          )
                        LIMIT 1
                        """, tenantId, patientId, targetOrderId);
                } else {
                    orderRows = tx.queryForList("""
                        SELECT o.id AS order_id,
                               (SELECT MAX(r.revision) FROM exam_order_revision r
                                WHERE r.tenant_id = o.tenant_id AND r.order_id = o.id) AS latest_rev
                        FROM exam_order o
                        WHERE o.tenant_id = ? AND o.patient_id = ?
                          AND NOT EXISTS (
                              SELECT 1 FROM appointment a
                              WHERE a.tenant_id = o.tenant_id AND a.order_id = o.id AND a.status <> 'CANCELLED'
                          )
                          AND NOT EXISTS (
                              SELECT 1 FROM booking_hold h
                              WHERE h.tenant_id = o.tenant_id AND h.order_id = o.id AND h.state = 'HELD'
                          )
                        ORDER BY o.created_at ASC, o.id::text ASC
                        LIMIT 20
                        """, tenantId, patientId);
                }

                Map<String, UUID> orderUuidByAlias = new LinkedHashMap<>();
                Map<String, Long> orderRevByAlias = new LinkedHashMap<>();
                Map<String, Map<String, UUID>> itemUuidByOrder = new LinkedHashMap<>();
                Map<String, Map<UUID, String>> itemAliasByOrder = new LinkedHashMap<>();
                Map<String, UUID> eqUuidByAlias = new LinkedHashMap<>();
                Map<UUID, String> eqAliasByUuid = new LinkedHashMap<>();
                Map<String, UUID> stUuidByAlias = new LinkedHashMap<>();
                Map<UUID, String> stAliasByUuid = new LinkedHashMap<>();
                List<OrderPublicView> orderViews = new ArrayList<>();

                int oSeq = 1, eqSeq = 1, stSeq = 1;
                for (var or : orderRows) {
                    UUID orderId = (UUID) or.get("order_id");
                    Number revNum = (Number) or.get("latest_rev");
                    if (revNum == null) continue;
                    long rev = revNum.longValue();
                    String oAlias = "o" + (oSeq++);
                    orderUuidByAlias.put(oAlias, orderId);
                    orderRevByAlias.put(oAlias, rev);

                    List<Map<String, Object>> itemRows = tx.queryForList("""
                        SELECT b.item_id, b.exam_item_id, ei.name, ei.service_duration_seconds AS duration_seconds,
                               s.digest AS rule_digest,
                               COALESCE(bp.zone_id, 'Asia/Shanghai') AS zone_id
                        FROM exam_order_rule_binding b
                        JOIN exam_item ei ON ei.tenant_id = b.tenant_id AND ei.id = b.exam_item_id
                        JOIN exam_rule_snapshot s ON s.tenant_id = b.tenant_id AND s.id = b.rule_ref
                        LEFT JOIN exam_booking_policy bp ON bp.tenant_id = b.tenant_id AND bp.exam_item_id = b.exam_item_id
                        WHERE b.tenant_id = ? AND b.order_id = ? AND b.revision = ?
                        ORDER BY b.item_id::text ASC
                        """, tenantId, orderId, rev);
                    if (itemRows.isEmpty()) continue;

                    Map<String, UUID> iUuidMap = new LinkedHashMap<>();
                    Map<UUID, String> iAliasMap = new LinkedHashMap<>();
                    Map<String, String> eqDisp = new LinkedHashMap<>();
                    Map<String, String> stDisp = new LinkedHashMap<>();
                    List<ItemPublicView> itemViews = new ArrayList<>();
                    String zoneId = (String) itemRows.getFirst().get("zone_id");
                    StringBuilder policyAcc = new StringBuilder();

                    int iSeq = 1;
                    for (var ir : itemRows) {
                        UUID itemId = (UUID) ir.get("item_id");
                        UUID examItemId = (UUID) ir.get("exam_item_id");
                        String iAlias = "i" + (iSeq++);
                        iUuidMap.put(iAlias, itemId);
                        iAliasMap.put(itemId, iAlias);
                        policyAcc.append(ir.get("rule_digest")).append('|');

                        // Load eligible equipment & staff display names for this exam item (no raw IDs leaked)
                        List<String> itemEqAliases = new ArrayList<>();
                        List<Map<String, Object>> eqRows = tx.queryForList("""
                            SELECT e.id, e.name
                            FROM equipment e
                            WHERE e.tenant_id = ? AND e.operating_status = 'AVAILABLE'
                            ORDER BY e.id ASC
                            """, tenantId);
                        for (var er : eqRows) {
                            UUID eid = (UUID) er.get("id");
                            String ea = eqAliasByUuid.get(eid);
                            if (ea == null) {
                                ea = "eq" + (eqSeq++);
                                eqAliasByUuid.put(eid, ea);
                                eqUuidByAlias.put(ea, eid);
                            }
                            itemEqAliases.add(ea);
                            eqDisp.put(ea, (String) er.get("name"));
                        }

                        List<String> itemStAliases = new ArrayList<>();
                        List<Map<String, Object>> stRows = tx.queryForList("""
                            SELECT sr.id, sm.name
                            FROM staff_resource sr
                            JOIN staff_member sm ON sm.tenant_id = sr.tenant_id AND sm.id = sr.staff_id
                            WHERE sr.tenant_id = ? AND sr.operating_status = 'AVAILABLE' AND sm.active
                            ORDER BY sr.id ASC
                            """, tenantId);
                        for (var sr : stRows) {
                            UUID sid = (UUID) sr.get("id");
                            String sa = stAliasByUuid.get(sid);
                            if (sa == null) {
                                sa = "st" + (stSeq++);
                                stAliasByUuid.put(sid, sa);
                                stUuidByAlias.put(sa, sid);
                            }
                            itemStAliases.add(sa);
                            stDisp.put(sa, (String) sr.get("name"));
                        }

                        itemViews.add(new ItemPublicView(iAlias, (String) ir.get("name"),
                            ((Number) ir.get("duration_seconds")).longValue(),
                            List.copyOf(itemEqAliases), List.copyOf(itemStAliases)));
                    }

                    List<Map<String, Object>> depRows = tx.queryForList("""
                        SELECT prerequisite_item_id, item_id, min_gap_seconds
                        FROM exam_order_dependency
                        WHERE tenant_id = ? AND order_id = ? AND revision = ?
                        """, tenantId, orderId, rev);
                    List<DagEdge> deps = new ArrayList<>();
                    for (var dr : depRows) {
                        String fromA = iAliasMap.get((UUID) dr.get("prerequisite_item_id"));
                        String toA = iAliasMap.get((UUID) dr.get("item_id"));
                        if (fromA != null && toA != null) {
                            deps.add(new DagEdge(fromA, toA, ((Number) dr.get("min_gap_seconds")).longValue() * 1_000_000L));
                        }
                    }

                    ConstraintIr.CanonicalEncoder pe = new ConstraintIr.CanonicalEncoder();
                    pe.str("POLICY_V1");
                    pe.str(policyAcc.toString());
                    itemUuidByOrder.put(oAlias, Collections.unmodifiableMap(iUuidMap));
                    itemAliasByOrder.put(oAlias, Collections.unmodifiableMap(iAliasMap));
                    orderViews.add(new OrderPublicView(oAlias, rev, pe.sha256Hex(), zoneId, asOf,
                        List.copyOf(itemViews), List.copyOf(deps),
                        Collections.unmodifiableMap(eqDisp), Collections.unmodifiableMap(stDisp)));
                }

                return new SessionAliasContext(ctxRef, tenantId, principalId, patientId, asOf,
                    List.copyOf(orderViews),
                    Collections.unmodifiableMap(orderUuidByAlias),
                    Collections.unmodifiableMap(orderRevByAlias),
                    Collections.unmodifiableMap(itemUuidByOrder),
                    Collections.unmodifiableMap(itemAliasByOrder),
                    Collections.unmodifiableMap(eqUuidByAlias),
                    Collections.unmodifiableMap(eqAliasByUuid),
                    Collections.unmodifiableMap(stUuidByAlias),
                    Collections.unmodifiableMap(stAliasByUuid));
    }

    /**
     * Reads the current authoritative facts digest (covering rules, calendars, V47 occupancy versions,
     * actual usage, stock & quota balances, timezone, and envelope) in a single short RR READ ONLY snapshot (§11).
     */
    public String readCurrentFactsDigest(
        Actor patientActor, UUID tenantId, UUID orderId, long expectedRev,
        Instant envelopeStart, Instant envelopeEnd
    ) {
        requirePatientSelf(patientActor, tenantId);
        try {
            PatientAuthoritativeSnapshot snap = OrderCandidateFacade.readPatientAuthoritativeSnapshot(
                identity, patientActor, tenantId, orderId, expectedRev,
                envelopeStart, envelopeEnd, List.of());
            return snap.factsDigest();
        } catch (IdentityService.Denied d) {
            throw new NegotiationException(403, "FORBIDDEN", "Access denied");
        } catch (IdentityService.NotFound nf) {
            throw new NegotiationException(404, "ORDER_NOT_FOUND", "Order not found");
        } catch (IdentityService.Conflict cf) {
            throw new NegotiationException(409, "STALE_ORDER_REVISION", "Order revision changed");
        } catch (IdentityService.ClockUncertain cu) {
            throw new NegotiationException(503, "CLOCK_UNCERTAIN", cu.getMessage());
        }
    }

    /**
     * Evaluates a ConstraintSet (plus conflict diagnosis & counterfactuals on the EXACT same immutable
     * authoritative snapshot) using real OrderCandidateFacade + IndependentScheduleVerifier +
     * FixedScheduleVerifier + independent IR replay. ZERO DB writes.
     */
    @FunctionalInterface
    public interface PreSolveBudgetGate {
        PreSolveBudgetGate ALLOW_ALL = (isCpSat, isWhatIf) -> true;
        boolean tryReserveBeforeSolve(boolean isCpSat, boolean isWhatIf);
    }

    public ReadOnlyEvalResponse evaluateAndDiagnose(
        Actor patientActor, UUID tenantId, SessionAliasContext ctx,
        String orderAlias, ConstraintSet irSet,
        Instant envelopeStart, Instant envelopeEnd,
        RoutingMode routingMode, CpSatDelegate cpSat,
        NegotiationBudget budget
    ) {
        return evaluateAndDiagnose(patientActor, tenantId, ctx, orderAlias, irSet,
            envelopeStart, envelopeEnd, routingMode, cpSat, budget, PreSolveBudgetGate.ALLOW_ALL);
    }

    public ReadOnlyEvalResponse evaluateAndDiagnose(
        Actor patientActor, UUID tenantId, SessionAliasContext ctx,
        String orderAlias, ConstraintSet irSet,
        Instant envelopeStart, Instant envelopeEnd,
        RoutingMode routingMode, CpSatDelegate cpSat,
        NegotiationBudget budget, PreSolveBudgetGate preSolveGate
    ) {
        requirePatientSelf(patientActor, tenantId);
        if (ctx == null || !ctx.tenantId().equals(tenantId) || !ctx.patientPrincipalId().equals(patientActor.id())) {
            throw new NegotiationException(403, "CONTEXT_OWNER_MISMATCH", "Context does not belong to authenticated patient");
        }
        UUID orderId = ctx.orderUuidByAlias().get(orderAlias);
        Long expectedRev = ctx.orderRevisionByAlias().get(orderAlias);
        if (orderId == null || expectedRev == null) {
            throw new NegotiationException(404, "ORDER_ALIAS_NOT_FOUND", "Unknown order alias in current session: " + orderAlias);
        }
        if (!orderAlias.equals(irSet.orderRef()) || expectedRev != irSet.orderRevision()) {
            throw new NegotiationException(409, "STALE_ORDER_REVISION", "IR orderRef/revision does not match session context");
        }
        PatientAuthoritativeSnapshot snap;
        try {
            snap = OrderCandidateFacade.readPatientAuthoritativeSnapshot(
                identity, patientActor, tenantId, orderId, expectedRev,
                envelopeStart, envelopeEnd, List.of());
        } catch (IdentityService.Denied d) {
            throw new NegotiationException(403, "FORBIDDEN", "Access denied");
        } catch (IdentityService.NotFound nf) {
            throw new NegotiationException(404, "ORDER_NOT_FOUND", "Order not found");
        } catch (IdentityService.Conflict cf) {
            throw new NegotiationException(409, "STALE_ORDER_REVISION", "Order revision changed");
        } catch (IdentityService.ClockUncertain cu) {
            throw new NegotiationException(503, "CLOCK_UNCERTAIN", cu.getMessage());
        }
        return evaluateAndDiagnoseOnSnapshot(tenantId, ctx, orderAlias, expectedRev, irSet,
            snap, envelopeStart, envelopeEnd, routingMode, cpSat, budget, preSolveGate);
    }

    /**
     * D-M08-05 r2 §9.1: Strictly leased read-only context loader for background workers.
     * NEVER queries auth_session.token_hash and NEVER constructs an Actor.
     */
    public SessionAliasContext loadLeasedReadOnlyContext(IdentityService.LeasedReadOnlyRef lease) {
        try {
            return identity.withLeasedReadOnlySnapshot(lease, ctx ->
                buildSessionAliasContextInTx(ctx.jdbc(), ctx.tenantId(), ctx.principalId(),
                    ctx.patientId(), ctx.orderId(), ctx.asOf()));
        } catch (IdentityService.Denied d) {
            throw new NegotiationException(403, "ORIGIN_SESSION_OR_LEASE_INVALID", "Leased read-only authority revoked");
        } catch (IdentityService.NotFound nf) {
            throw new NegotiationException(404, "ORDER_NOT_FOUND", "Order not found");
        } catch (IdentityService.ClockUncertain cu) {
            throw new NegotiationException(503, "CLOCK_UNCERTAIN", cu.getMessage());
        }
    }

    /**
     * D-M08-05 r2 §9.1: Reads current authoritative facts digest under active LeasedReadOnlyRef.
     */
    public String readCurrentFactsDigest(
        IdentityService.LeasedReadOnlyRef lease, long expectedRev,
        Instant envelopeStart, Instant envelopeEnd
    ) {
        try {
            PatientAuthoritativeSnapshot snap = OrderCandidateFacade.readLeasedPatientAuthoritativeSnapshot(
                identity, lease, expectedRev, envelopeStart, envelopeEnd, List.of());
            return snap.factsDigest();
        } catch (IdentityService.Denied d) {
            throw new NegotiationException(403, "ORIGIN_SESSION_OR_LEASE_INVALID", "Leased read-only authority revoked");
        } catch (IdentityService.NotFound nf) {
            throw new NegotiationException(404, "ORDER_NOT_FOUND", "Order not found");
        } catch (IdentityService.Conflict cf) {
            throw new NegotiationException(409, "STALE_ORDER_REVISION", "Order revision changed");
        } catch (IdentityService.ClockUncertain cu) {
            throw new NegotiationException(503, "CLOCK_UNCERTAIN", cu.getMessage());
        }
    }

    /**
     * D-M08-05 r2 §9.1: Evaluates & diagnoses under active LeasedReadOnlyRef (ZERO Actor / ZERO token_hash!).
     */
    public ReadOnlyEvalResponse evaluateAndDiagnose(
        IdentityService.LeasedReadOnlyRef lease, SessionAliasContext ctx,
        String orderAlias, ConstraintSet irSet,
        Instant envelopeStart, Instant envelopeEnd,
        RoutingMode routingMode, CpSatDelegate cpSat,
        NegotiationBudget budget, PreSolveBudgetGate preSolveGate
    ) {
        if (ctx == null || !ctx.tenantId().equals(lease.tenantId())) {
            throw new NegotiationException(403, "CONTEXT_OWNER_MISMATCH", "Context tenant mismatch");
        }
        UUID orderId = ctx.orderUuidByAlias().get(orderAlias);
        Long expectedRev = ctx.orderRevisionByAlias().get(orderAlias);
        if (orderId == null || expectedRev == null) {
            throw new NegotiationException(404, "ORDER_ALIAS_NOT_FOUND", "Unknown order alias: " + orderAlias);
        }
        if (!orderAlias.equals(irSet.orderRef()) || expectedRev != irSet.orderRevision()) {
            throw new NegotiationException(409, "STALE_ORDER_REVISION", "IR orderRef/revision mismatch");
        }
        PatientAuthoritativeSnapshot snap;
        try {
            snap = OrderCandidateFacade.readLeasedPatientAuthoritativeSnapshot(
                identity, lease, expectedRev, envelopeStart, envelopeEnd, List.of());
        } catch (IdentityService.Denied d) {
            throw new NegotiationException(403, "ORIGIN_SESSION_OR_LEASE_INVALID", "Leased read-only authority revoked");
        } catch (IdentityService.NotFound nf) {
            throw new NegotiationException(404, "ORDER_NOT_FOUND", "Order not found");
        } catch (IdentityService.Conflict cf) {
            throw new NegotiationException(409, "STALE_ORDER_REVISION", "Order revision changed");
        } catch (IdentityService.ClockUncertain cu) {
            throw new NegotiationException(503, "CLOCK_UNCERTAIN", cu.getMessage());
        }
        return evaluateAndDiagnoseOnSnapshot(lease.tenantId(), ctx, orderAlias, expectedRev, irSet,
            snap, envelopeStart, envelopeEnd, routingMode, cpSat, budget, preSolveGate);
    }

    private ReadOnlyEvalResponse evaluateAndDiagnoseOnSnapshot(
        UUID tenantId, SessionAliasContext ctx, String orderAlias, long expectedRev,
        ConstraintSet irSet, PatientAuthoritativeSnapshot snap,
        Instant envelopeStart, Instant envelopeEnd,
        RoutingMode routingMode, CpSatDelegate cpSat,
        NegotiationBudget budget, PreSolveBudgetGate preSolveGate
    ) {
        OrderPublicView orderView = ctx.orders().stream()
            .filter(o -> o.orderAlias().equals(orderAlias)).findFirst()
            .orElseThrow(() -> new NegotiationException(404, "ORDER_NOT_FOUND", orderAlias));

        Map<String, Long> durUsByItem = new LinkedHashMap<>();
        for (ItemPublicView iv : orderView.items()) {
            durUsByItem.put(iv.itemAlias(), iv.serviceDurationSeconds() * 1_000_000L);
        }
        CompileContext compileCtx = new CompileContext(durUsByItem, orderView.dependencies(),
            new TimeInterval(envelopeStart, envelopeEnd), ZoneId.of(orderView.zoneId()));

        NegotiationBudget effBudget = budget == null ? NegotiationBudget.defaults() : budget;
        PreSolveBudgetGate effGate = preSolveGate == null ? PreSolveBudgetGate.ALLOW_ALL : preSolveGate;
        long roundDeadlineNanos = System.nanoTime() + Math.max(0L, effBudget.maxWallClockMs()) * 1_000_000L;
        final EvalRecord[] primaryEval = {null};
        final List<EvalRecord> simulationEvals = new ArrayList<>();
        final int[] evalCallCount = {0};
        final Map<String, Map<String, List<String>>> primaryRoomNames = new HashMap<>();
        final Map<String, Map<String, String>> primarySubNotes = new HashMap<>();

        BranchEvaluator realEvaluator = (candidateSet, activeBranchId) -> {
            boolean isPrimary = (evalCallCount[0]++ == 0);
            long remMs = (roundDeadlineNanos - System.nanoTime()) / 1_000_000L;
            if (remMs <= 0) {
                EvalRecord rec = new EvalRecord(activeBranchId, "", snap.factsDigest(), "NONE",
                    EvalStatus.UNKNOWN, ProofScope.NONE, false, "ROUND_BUDGET_TIMEOUT");
                if (isPrimary) primaryEval[0] = rec; else simulationEvals.add(rec);
                return new BranchEvalOutcome(EvalStatus.UNKNOWN, ProofScope.NONE, false, "ROUND_BUDGET_TIMEOUT", List.of(), null);
            }
            // D-M08-03 §1.2: Atomically reserve budget BEFORE every extra branch solve (primary already reserved in T1)!
            if (!isPrimary && !effGate.tryReserveBeforeSolve(routingMode == RoutingMode.FORCE_CPSAT, false)) {
                EvalRecord rec = new EvalRecord(activeBranchId, "", snap.factsDigest(), "NONE",
                    EvalStatus.UNKNOWN, ProofScope.NONE, false, "PRE_SOLVE_BUDGET_EXHAUSTED");
                simulationEvals.add(rec);
                return new BranchEvalOutcome(EvalStatus.UNKNOWN, ProofScope.NONE, false, "PRE_SOLVE_BUDGET_EXHAUSTED", List.of(), null);
            }
            CompiledBranch compiled = ConstraintCompiler.compile(candidateSet, compileCtx, activeBranchId);
            if (!compiled.feasible()) {
                EvalRecord rec = new EvalRecord(activeBranchId, "", snap.factsDigest(), "COMPILER",
                    EvalStatus.PROVEN_INFEASIBLE, ProofScope.CONSTRAINT_LOGIC, false, compiled.conflictCode());
                if (isPrimary) primaryEval[0] = rec; else simulationEvals.add(rec);
                return new BranchEvalOutcome(EvalStatus.PROVEN_INFEASIBLE, ProofScope.CONSTRAINT_LOGIC,
                    false, compiled.conflictCode(), List.of(), null);
            }

            // Map alias-based CompiledBranch -> real UUID PatientConstraintInput (inside Java only!)
            Map<String, UUID> itemUuidMap = ctx.itemUuidByOrderAndAlias().get(orderAlias);
            Map<UUID, String> itemAliasMap = ctx.itemAliasByOrderAndUuid().get(orderAlias);

            Map<UUID, List<TimeInterval>> perItemWin = new LinkedHashMap<>();
            for (var e : compiled.serviceWindowsByItem().entrySet()) {
                perItemWin.put(itemUuidMap.get(e.getKey()), e.getValue());
            }
            Map<UUID, Set<UUID>> reqEq = mapResourceAliases(compiled.requiredEquipmentByItem(), itemUuidMap, ctx.equipmentUuidByAlias());
            Map<UUID, Set<UUID>> reqSt = mapResourceAliases(compiled.requiredStaffByItem(), itemUuidMap, ctx.staffUuidByAlias());
            Map<UUID, Set<UUID>> prefEq = mapResourceAliases(compiled.preferredEquipmentByItem(), itemUuidMap, ctx.equipmentUuidByAlias());
            Map<UUID, Set<UUID>> prefSt = mapResourceAliases(compiled.preferredStaffByItem(), itemUuidMap, ctx.staffUuidByAlias());
            Map<UUID, List<TimeInterval>> prefWin = new LinkedHashMap<>();
            for (var e : compiled.preferredWindowsByItem().entrySet()) {
                prefWin.put(itemUuidMap.get(e.getKey()), e.getValue());
            }

            PatientConstraintInput pci = new PatientConstraintInput(
                perItemWin, reqSt, reqEq, prefSt, prefEq, prefWin,
                compiled.latestServiceEnd(), compiled.sameDayRequired(), compiled.allowCrossDay(),
                compileCtx.institutionZone(), 3, List.of());

            long singleBudgetMs = Math.min(3_000L, Math.max(50L, remMs));
            SolveFacadeResult solveRes = OrderCandidateFacade.solveOnSnapshot(
                tenantId, snap, pci, singleBudgetMs, routingMode == null ? RoutingMode.AUTO : routingMode, cpSat);

            String domId = solveRes.domainId() == null ? "" : solveRes.domainId();
            String eng = (solveRes.tiered() != null && solveRes.tiered().selectedPath() != null)
                ? solveRes.tiered().selectedPath() : "NONE";

            if (solveRes.completenessError() != null) {
                EvalRecord rec = new EvalRecord(activeBranchId, domId, snap.factsDigest(), eng,
                    EvalStatus.UNKNOWN, ProofScope.NONE, true, solveRes.completenessError());
                if (isPrimary) primaryEval[0] = rec; else simulationEvals.add(rec);
                return new BranchEvalOutcome(EvalStatus.UNKNOWN, ProofScope.NONE, true,
                    solveRes.completenessError(), List.of(), null);
            }

            // Batch-load room display names for this tenant once per evaluation (D-M08-06 §2.1, O(1) SQL)
            Map<UUID, String> roomDisplayById = new HashMap<>();
            if (!snap.cfg().rooms().isEmpty()) {
                var rJdbc = new JdbcTemplate(identity.dataSource());
                rJdbc.query("SELECT id, name FROM exam_room WHERE tenant_id = ?", (rs, n) -> {
                    roomDisplayById.put(rs.getObject(1, UUID.class), rs.getString(2));
                    return null;
                }, tenantId);
            }

            List<VerifiedWitnessView> verifiedViews = new ArrayList<>();
            Map<String, Map<String, List<String>>> candRoomNames = new HashMap<>();
            Map<String, Map<String, String>> candSubNotes = new HashMap<>();
            int cSeq = 1;
            int rawCandCount = solveRes.verifiedCandidates().size();
            for (VerifiedCandidate vc : solveRes.verifiedCandidates()) {
                Map<String, CandidateSlot> slotsByAlias = new LinkedHashMap<>();
                Map<String, List<String>> roomNamesByAlias = new LinkedHashMap<>();
                Map<String, String> subNotesByAlias = new LinkedHashMap<>();
                for (var be : vc.bindingsByItem().entrySet()) {
                    UUID itemId = be.getKey();
                    String iAlias = itemAliasMap.get(itemId);
                    ChoiceBinding cb = be.getValue();
                    Set<String> eqAliases = new TreeSet<>();
                    Set<String> stAliases = new TreeSet<>();
                    Set<String> rmNames = new TreeSet<>();
                    Set<UUID> chosenEqIds = new HashSet<>();
                    for (var u : cb.units()) {
                        if ("EQUIPMENT".equals(u.resourceKind())) {
                            chosenEqIds.add(u.resourceId());
                            String ea = ctx.equipmentAliasByUuid().get(u.resourceId());
                            if (ea != null) eqAliases.add(ea);
                        } else if ("STAFF".equals(u.resourceKind())) {
                            String sa = ctx.staffAliasByUuid().get(u.resourceId());
                            if (sa != null) stAliases.add(sa);
                        } else if ("ROOM".equals(u.resourceKind())) {
                            String rn = roomDisplayById.get(u.resourceId());
                            if (rn != null && !rn.isBlank()) rmNames.add(rn);
                        }
                    }
                    String subNote = "";
                    var rule = snap.cfg().rulesByItem().get(itemId);
                    if (rule != null && rule.substitutions() != null && !rule.substitutions().isEmpty()) {
                        List<String> notes = new ArrayList<>();
                        for (var sub : rule.substitutions()) {
                            if (chosenEqIds.contains(sub.targetId()) && !chosenEqIds.contains(sub.sourceId())) {
                                String srcA = ctx.equipmentAliasByUuid().get(sub.sourceId());
                                String dstA = ctx.equipmentAliasByUuid().get(sub.targetId());
                                String srcN = srcA == null ? "原设备" : orderView.equipmentDisplayByAlias().getOrDefault(srcA, srcA);
                                String dstN = dstA == null ? "替代设备" : orderView.equipmentDisplayByAlias().getOrDefault(dstA, dstA);
                                notes.add(srcN + "→" + dstN);
                            }
                        }
                        if (!notes.isEmpty()) subNote = "替代:" + String.join(",", notes);
                    }
                    slotsByAlias.put(iAlias, new CandidateSlot(iAlias, cb.serviceStart(), cb.serviceEnd(), eqAliases, stAliases));
                    roomNamesByAlias.put(iAlias, List.copyOf(rmNames));
                    subNotesByAlias.put(iAlias, subNote);
                }
                IrReplayResult replay = ConstraintCompiler.verifyCandidateAgainstIr(candidateSet, activeBranchId, compileCtx, slotsByAlias);
                if (replay.valid()) {
                    String cAlias = "cand-" + (cSeq++);
                    verifiedViews.add(new VerifiedWitnessView(
                        cAlias, vc.domainId(), vc.snapshotDigest(),
                        slotsByAlias, vc.objective().makespanUs(), replay.softPreferenceHits()));
                    candRoomNames.put(cAlias, roomNamesByAlias);
                    candSubNotes.put(cAlias, subNotesByAlias);
                }
            }
            if (isPrimary) {
                primaryRoomNames.clear();
                primaryRoomNames.putAll(candRoomNames);
                primarySubNotes.clear();
                primarySubNotes.putAll(candSubNotes);
            }

            // D-M08-02 §1.4: Independent IR verification failure MUST return UNKNOWN/VERIFICATION_FAILED, never PROVEN_INFEASIBLE!
            if (rawCandCount > 0 && verifiedViews.isEmpty()) {
                EvalRecord rec = new EvalRecord(activeBranchId, domId, snap.factsDigest(), eng,
                    EvalStatus.UNKNOWN, ProofScope.NONE, solveRes.domainTruncated(), "VERIFICATION_FAILED");
                if (isPrimary) primaryEval[0] = rec; else simulationEvals.add(rec);
                return new BranchEvalOutcome(EvalStatus.UNKNOWN, ProofScope.NONE, solveRes.domainTruncated(),
                    "VERIFICATION_FAILED", List.of(), null);
            }

            if (!verifiedViews.isEmpty()) {
                ProofScope scope = ProofScope.FINITE_DOMAIN; // Finite candidate sampling never overclaims continuous optimality (§1.4)
                EvalRecord rec = new EvalRecord(activeBranchId, domId, snap.factsDigest(), eng,
                    EvalStatus.FEASIBLE, scope, solveRes.domainTruncated(), "OK");
                if (isPrimary) primaryEval[0] = rec; else simulationEvals.add(rec);
                return new BranchEvalOutcome(EvalStatus.FEASIBLE, scope, solveRes.domainTruncated(), "OK", verifiedViews, null);
            }
            if (solveRes.tiered() != null && solveRes.tiered().report() != null
                && solveRes.tiered().report().status() == SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN) {
                ProofScope scope = ProofScope.FINITE_DOMAIN;
                EvalRecord rec = new EvalRecord(activeBranchId, domId, snap.factsDigest(), eng,
                    EvalStatus.PROVEN_INFEASIBLE, scope, solveRes.domainTruncated(), "SOLVER_PROVEN_INFEASIBLE");
                if (isPrimary) primaryEval[0] = rec; else simulationEvals.add(rec);
                return new BranchEvalOutcome(EvalStatus.PROVEN_INFEASIBLE, scope, solveRes.domainTruncated(),
                    "SOLVER_PROVEN_INFEASIBLE", List.of(), null);
            }
            String unkReason = solveRes.tiered() == null || solveRes.tiered().report() == null
                ? "NO_RESULT" : solveRes.tiered().report().status().name();
            EvalRecord rec = new EvalRecord(activeBranchId, domId, snap.factsDigest(), eng,
                EvalStatus.UNKNOWN, ProofScope.NONE, solveRes.domainTruncated(), unkReason);
            if (isPrimary) primaryEval[0] = rec; else simulationEvals.add(rec);
            return new BranchEvalOutcome(EvalStatus.UNKNOWN, ProofScope.NONE, solveRes.domainTruncated(), unkReason, List.of(), null);
        };

        DiagnosisResult diag = ConflictDiagnosticsAndWhatIf.diagnoseAndSuggest(
            irSet, snap.factsDigest(), compileCtx.institutionZone(), realEvaluator, effBudget);

        List<CandidatePublicView> pubCands = diag.baseCandidates().stream()
            .map(w -> new CandidatePublicView(w.candidateAlias(), w.domainId(), w.snapshotDigest(),
                w.slotsByItem(), w.objectiveScore(), w.softPreferenceHits(),
                primaryRoomNames.getOrDefault(w.candidateAlias(), Map.of()),
                primarySubNotes.getOrDefault(w.candidateAlias(), Map.of())))
            .toList();

        EvalRecord prim = primaryEval[0] != null ? primaryEval[0]
            : new EvalRecord("primary", "", snap.factsDigest(), "NONE", diag.baseStatus(), diag.baseProofScope(), false, diag.stopReason());
        return new ReadOnlyEvalResponse(
            "req-" + UUID.randomUUID().toString().substring(0, 12),
            ctx.contextRef(), orderAlias, expectedRev,
            irSet.version(), irSet.canonicalDigest(), snap.factsDigest(),
            prim.domainId(), prim.engine(), diag.baseStatus(), diag.baseProofScope(),
            prim.domainTruncated(), TRIAL_ONLY_NOTICE, pubCands, diag,
            prim, List.copyOf(simulationEvals));
    }

    /**
     * D-M08-03 r2 §9.2: Lossless projection of a verified confirmed ConstraintSet into PatientConstraintInput
     * using authoritative session aliases and ConstraintCompiler (zero dropped fields).
     */
    public record ProjectedBookingConstraint(
        PatientConstraintInput input,
        CompileContext compileContext,
        String orderAlias,
        OrderPublicView orderView,
        String activeBranchId,
        String projectionDigest
    ) {}

    public ProjectedBookingConstraint projectConfirmedIr(
        SessionAliasContext ctx, UUID orderId, ConstraintSet irSet,
        Instant envelopeStart, Instant envelopeEnd, int topK
    ) {
        return projectConfirmedIr(ctx, orderId, irSet, envelopeStart, envelopeEnd, topK, "primary");
    }

    public ProjectedBookingConstraint projectConfirmedIr(
        SessionAliasContext ctx, UUID orderId, ConstraintSet irSet,
        Instant envelopeStart, Instant envelopeEnd, int topK, String selectedBranchId
    ) {
        String activeBranchId = (selectedBranchId == null || selectedBranchId.isBlank()) ? "primary" : selectedBranchId;
        if (!"primary".equals(activeBranchId)) {
            throw new NegotiationException(409, "UNSUPPORTED_BRANCH_PROJECTION",
                "Formal booking projection currently supports only primary branch, got: " + activeBranchId);
        }
        if (ctx == null || orderId == null || irSet == null || envelopeStart == null || envelopeEnd == null) {
            throw new NegotiationException(400, "INVALID_PROJECTION_INPUT", "Missing required projection parameter");
        }
        String orderAlias = null;
        for (var e : ctx.orderUuidByAlias().entrySet()) {
            if (orderId.equals(e.getValue())) {
                orderAlias = e.getKey();
                break;
            }
        }
        if (orderAlias == null) {
            throw new NegotiationException(404, "ORDER_NOT_IN_CONTEXT", "Order not found in authenticated patient context");
        }
        Long liveRev = ctx.orderRevisionByAlias().get(orderAlias);
        if (liveRev == null || liveRev != irSet.orderRevision() || !orderAlias.equals(irSet.orderRef())) {
            throw new NegotiationException(409, "STALE_ORDER_REVISION", "IR orderRef/revision does not match live order");
        }
        String targetAlias = orderAlias;
        OrderPublicView orderView = ctx.orders().stream()
            .filter(o -> o.orderAlias().equals(targetAlias)).findFirst()
            .orElseThrow(() -> new NegotiationException(404, "ORDER_NOT_FOUND", targetAlias));

        Map<String, Long> durUsByItem = new LinkedHashMap<>();
        for (ItemPublicView iv : orderView.items()) {
            durUsByItem.put(iv.itemAlias(), iv.serviceDurationSeconds() * 1_000_000L);
        }
        CompileContext compileCtx = new CompileContext(durUsByItem, orderView.dependencies(),
            new TimeInterval(envelopeStart, envelopeEnd), ZoneId.of(orderView.zoneId()));

        CompiledBranch compiled = ConstraintCompiler.compile(irSet, compileCtx, activeBranchId);
        if (!compiled.feasible()) {
            throw new NegotiationException(409, "IR_PROJECTION_INFEASIBLE",
                "Confirmed IR cannot be projected feasibly: " + compiled.conflictCode());
        }

        Map<String, UUID> itemUuidMap = ctx.itemUuidByOrderAndAlias().get(orderAlias);
        Map<UUID, List<TimeInterval>> perItemWin = new LinkedHashMap<>();
        for (var e : compiled.serviceWindowsByItem().entrySet()) {
            UUID itemId = itemUuidMap.get(e.getKey());
            if (itemId == null) {
                throw new NegotiationException(409, "ITEM_ALIAS_UNMAPPED", "Unmapped item alias: " + e.getKey());
            }
            perItemWin.put(itemId, e.getValue());
        }
        Map<UUID, Set<UUID>> reqEq = mapResourceAliasesStrict(compiled.requiredEquipmentByItem(), itemUuidMap, ctx.equipmentUuidByAlias());
        Map<UUID, Set<UUID>> reqSt = mapResourceAliasesStrict(compiled.requiredStaffByItem(), itemUuidMap, ctx.staffUuidByAlias());
        Map<UUID, Set<UUID>> prefEq = mapResourceAliasesStrict(compiled.preferredEquipmentByItem(), itemUuidMap, ctx.equipmentUuidByAlias());
        Map<UUID, Set<UUID>> prefSt = mapResourceAliasesStrict(compiled.preferredStaffByItem(), itemUuidMap, ctx.staffUuidByAlias());
        Map<UUID, List<TimeInterval>> prefWin = new LinkedHashMap<>();
        for (var e : compiled.preferredWindowsByItem().entrySet()) {
            UUID itemId = itemUuidMap.get(e.getKey());
            if (itemId != null) prefWin.put(itemId, e.getValue());
        }

        PatientConstraintInput pci = new PatientConstraintInput(
            perItemWin, reqSt, reqEq, prefSt, prefEq, prefWin,
            compiled.latestServiceEnd(), compiled.sameDayRequired(), compiled.allowCrossDay(),
            compileCtx.institutionZone(), Math.max(1, Math.min(topK, 5)), List.of());

        CanonicalEncoder enc = new CanonicalEncoder();
        enc.str("PROJ_V1");
        enc.str(irSet.canonicalDigest());
        enc.str(orderView.policyDigest());
        enc.str(activeBranchId);
        enc.micros(envelopeStart);
        enc.micros(envelopeEnd);
        enc.str(String.valueOf(compiled.sameDayRequired()));
        enc.str(String.valueOf(compiled.allowCrossDay()));
        if (compiled.latestServiceEnd() != null) enc.micros(compiled.latestServiceEnd());
        return new ProjectedBookingConstraint(pci, compileCtx, orderAlias, orderView, activeBranchId, enc.sha256Hex());
    }

    /**
     * D-M08-03 r2 §9.3: Independently replays a solved VerifiedCandidate against the ORIGINAL confirmed ConstraintSet
     * (checking every item's actual service time, required equipment/staff, and same-day rules).
     */
    public IrReplayResult verifyCandidateAgainstOriginalIr(
        SessionAliasContext ctx, ProjectedBookingConstraint proj, ConstraintSet irSet, VerifiedCandidate vc
    ) {
        Map<UUID, String> itemAliasMap = ctx.itemAliasByOrderAndUuid().get(proj.orderAlias());
        Map<String, CandidateSlot> slotsByAlias = new LinkedHashMap<>();
        for (var be : vc.bindingsByItem().entrySet()) {
            String iAlias = itemAliasMap.get(be.getKey());
            if (iAlias == null) {
                return new IrReplayResult(false, List.of("UNMAPPED_ITEM:" + be.getKey()), Map.of());
            }
            ChoiceBinding cb = be.getValue();
            Set<String> eqAliases = new TreeSet<>();
            Set<String> stAliases = new TreeSet<>();
            for (var u : cb.units()) {
                if ("EQUIPMENT".equals(u.resourceKind())) {
                    String ea = ctx.equipmentAliasByUuid().get(u.resourceId());
                    if (ea != null) eqAliases.add(ea);
                } else if ("STAFF".equals(u.resourceKind())) {
                    String sa = ctx.staffAliasByUuid().get(u.resourceId());
                    if (sa != null) stAliases.add(sa);
                }
            }
            slotsByAlias.put(iAlias, new CandidateSlot(iAlias, cb.serviceStart(), cb.serviceEnd(), eqAliases, stAliases));
        }
        return ConstraintCompiler.verifyCandidateAgainstIr(irSet, proj.activeBranchId(), proj.compileContext(), slotsByAlias);
    }

    private static Map<UUID, Set<UUID>> mapResourceAliasesStrict(Map<String, Set<String>> byItemAlias,
                                                                 Map<String, UUID> itemUuidMap,
                                                                 Map<String, UUID> resUuidMap) {
        Map<UUID, Set<UUID>> out = new LinkedHashMap<>();
        for (var e : byItemAlias.entrySet()) {
            UUID itemId = itemUuidMap.get(e.getKey());
            if (itemId == null) {
                throw new NegotiationException(409, "ITEM_ALIAS_UNMAPPED", "Unmapped item alias: " + e.getKey());
            }
            Set<UUID> mapped = new LinkedHashSet<>();
            for (String ra : e.getValue()) {
                UUID rid = resUuidMap.get(ra);
                if (rid == null) {
                    throw new NegotiationException(409, "RESOURCE_ALIAS_UNMAPPED", "Unmapped resource alias: " + ra);
                }
                mapped.add(rid);
            }
            out.put(itemId, mapped);
        }
        return out;
    }

    private static Map<UUID, Set<UUID>> mapResourceAliases(Map<String, Set<String>> byItemAlias,
                                                           Map<String, UUID> itemUuidMap,
                                                           Map<String, UUID> resUuidMap) {
        Map<UUID, Set<UUID>> out = new LinkedHashMap<>();
        for (var e : byItemAlias.entrySet()) {
            UUID itemId = itemUuidMap.get(e.getKey());
            if (itemId == null) continue;
            Set<UUID> mapped = new LinkedHashSet<>();
            for (String ra : e.getValue()) {
                UUID rid = resUuidMap.get(ra);
                if (rid != null) mapped.add(rid);
            }
            out.put(itemId, mapped);
        }
        return out;
    }

    private static void requirePatientSelf(Actor actor, UUID tenantId) {
        if (actor == null || tenantId == null) {
            throw new NegotiationException(401, "UNAUTHENTICATED", "Patient actor and tenantId are required");
        }
        if (!actor.tenantId().equals(tenantId)) {
            throw new NegotiationException(403, "CROSS_TENANT_DENIED", "Cross-tenant access denied");
        }
    }
}
