package com.medslot.infrastructure.availability;

import com.medslot.domain.availability.ExactAvailability;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.availability.UnitDayPlanCodec;
import com.medslot.domain.availability.UnitDayPlanCodec.DecodedSlice;
import com.medslot.domain.scheduling.*;
import com.medslot.domain.scheduling.AppointmentChangeDiff.BucketKey;
import com.medslot.domain.scheduling.FiniteOrderModel.*;
import com.medslot.domain.scheduling.TieredOrderScheduler.*;
import com.medslot.domain.waitlist.WaitlistMatching;
import com.medslot.domain.waitlist.WaitlistMatching.ReleaseOpportunity;
import com.medslot.infrastructure.availability.AvailabilityFacts.*;
import com.medslot.infrastructure.availability.AvailabilitySnapshot.*;
import com.medslot.infrastructure.availability.InternalAvailabilityEvaluator.*;
import com.medslot.infrastructure.availability.ResourceSearchResponse.*;
import com.medslot.infrastructure.availability.UnitDayProjectionRetriever.RetrievalOutcome;
import com.medslot.infrastructure.availability.UnitDayRedisProjectionStore.SliceKey;
import com.medslot.infrastructure.availability.UnitDayRedisProjectionStore.SliceLookup;
import com.medslot.infrastructure.booking.AuthorityFactsReader;
import com.medslot.infrastructure.booking.CanonicalHoldPlan;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.*;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;

/**
 * Internal read-only facade bridging real PG authoritative snapshots (and optional F-path Redis UNIT-day
 * projections) to {@link TieredOrderScheduler}, with full hard/soft patient constraints, continuation-point
 * domain expansion, two-layer independent verification ({@link IndependentScheduleVerifier} +
 * {@link FixedScheduleVerifier}), and cryptographically bound immutable candidate selection (D-M03-06 §3).
 *
 * <p>Never exposed as a production HTTP endpoint or Spring bean.
 */
public final class OrderCandidateFacade {
    private static final int ROUND1_PER_ITEM_CAP = 32;
    private static final int ROUND2_PER_ITEM_CAP = 128;
    private static final int TOTAL_OPTIONS_CAP = 1024;
    private static final long DEFAULT_REDIS_DELTA_MICROS = 300_000_000L; // 5m
    private static final int DEFAULT_REDIS_HEAD_TTL_SEC = 1800;

    private final IdentityService identity;

    public OrderCandidateFacade(IdentityService identity) {
        this.identity = Objects.requireNonNull(identity);
    }

    /** Convenience instance overload without extra patient constraints and using C-path PG read. */
    public SolveFacadeResult solveOrder(
        Actor readerActor, UUID tenantId, ResourceSearchRequest.Request searchReq,
        int topK, long totalBudgetMs, RoutingMode routingMode, CpSatDelegate cpSat
    ) {
        return solveOrder(identity, readerActor, tenantId, searchReq,
            PatientConstraintInput.unconstrained(null, topK), totalBudgetMs, routingMode, cpSat, null);
    }

    /** Full instance overload with patient constraints and optional F-path Redis projection retriever. */
    public SolveFacadeResult solveOrder(
        Actor readerActor, UUID tenantId, ResourceSearchRequest.Request searchReq,
        PatientConstraintInput constraints, long totalBudgetMs,
        RoutingMode routingMode, CpSatDelegate cpSat, UnitDayProjectionRetriever fPathRetriever
    ) {
        return solveOrder(identity, readerActor, tenantId, searchReq, constraints, totalBudgetMs, routingMode, cpSat, fPathRetriever);
    }

    /**
     * Immutable internal patient constraint specification (D-M03-06 §3).
     * Map absence = unspecified; present empty list/set for an item = explicitly empty constraint.
     */
    public record PatientConstraintInput(
        Map<UUID, List<TimeInterval>> perItemAllowedWindows,
        Map<UUID, Set<UUID>> requiredStaffIds,
        Map<UUID, Set<UUID>> requiredEquipmentIds,
        Map<UUID, Set<UUID>> preferredStaffIds,
        Map<UUID, Set<UUID>> preferredEquipmentIds,
        Map<UUID, List<TimeInterval>> preferredWindows,
        Instant latestServiceEnd,
        boolean sameDayRequired,
        boolean allowCrossDay,
        ZoneId institutionZone,
        int topK,
        List<ResourceSearchRequest.Substitution> allowedSubstitutions
    ) {
        public PatientConstraintInput {
            if (topK < 1) throw new IllegalArgumentException("topK must be >= 1");
            perItemAllowedWindows = copyIntervalMap(perItemAllowedWindows);
            requiredStaffIds = copyUuidSetMap(requiredStaffIds);
            requiredEquipmentIds = copyUuidSetMap(requiredEquipmentIds);
            preferredStaffIds = copyUuidSetMap(preferredStaffIds);
            preferredEquipmentIds = copyUuidSetMap(preferredEquipmentIds);
            preferredWindows = copyIntervalMap(preferredWindows);
            allowedSubstitutions = allowedSubstitutions == null ? List.of() : List.copyOf(allowedSubstitutions);
        }

        public boolean strictSameDay() {
            return sameDayRequired || !allowCrossDay;
        }

        public static PatientConstraintInput unconstrained(ZoneId institutionZone, int topK) {
            return new PatientConstraintInput(
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                null, false, true, institutionZone, topK, List.of());
        }

        private static Map<UUID, List<TimeInterval>> copyIntervalMap(Map<UUID, List<TimeInterval>> src) {
            if (src == null || src.isEmpty()) return Map.of();
            var m = new LinkedHashMap<UUID, List<TimeInterval>>();
            for (var e : src.entrySet()) {
                m.put(e.getKey(), e.getValue() == null ? List.of() : List.copyOf(e.getValue()));
            }
            return Collections.unmodifiableMap(m);
        }

        private static Map<UUID, Set<UUID>> copyUuidSetMap(Map<UUID, Set<UUID>> src) {
            if (src == null || src.isEmpty()) return Map.of();
            var m = new LinkedHashMap<UUID, Set<UUID>>();
            for (var e : src.entrySet()) {
                m.put(e.getKey(), e.getValue() == null ? Set.of() : Set.copyOf(e.getValue()));
            }
            return Collections.unmodifiableMap(m);
        }
    }

    public record ProjectionStats(
        boolean fPathUsed,
        int requestedKeys,
        int redisHits,
        int singleFlightMerged,
        int pgRebuilds,
        int pgUnitSqlCalls,
        int fullReloadCount
    ) {
        public static final ProjectionStats C_PATH = new ProjectionStats(false, 0, 0, 0, 0, 1, 0);
    }

    public record ChoiceBinding(
        String choiceId,
        UUID itemId,
        UUID ruleRef,
        String ruleDigest,
        UUID combinationId,
        List<ResourceSearchAppliedSubstitution> substitutions,
        List<ResourceSearchUnit> units,
        Instant serviceStart,
        Instant serviceEnd,
        Instant patientStart,
        Instant patientEnd,
        Map<UUID, Instant[]> unitIntervals,
        List<ResourceVersion> resourceVersions,
        List<QuotaExpectation> quotaExpectations,
        Set<UUID> consumableIds,
        Set<UUID> quotaBucketIds
    ) {
        public ChoiceBinding {
            substitutions = List.copyOf(substitutions);
            units = List.copyOf(units);
            var copyIv = new LinkedHashMap<UUID, Instant[]>();
            for (var e : unitIntervals.entrySet()) {
                copyIv.put(e.getKey(), new Instant[]{e.getValue()[0], e.getValue()[1]});
            }
            unitIntervals = Collections.unmodifiableMap(copyIv);
            resourceVersions = List.copyOf(resourceVersions);
            quotaExpectations = List.copyOf(quotaExpectations);
            consumableIds = Set.copyOf(consumableIds);
            quotaBucketIds = Set.copyOf(quotaBucketIds);
        }
    }

    /** Immutable verified candidate bound to a specific (domainId, snapshotDigest); cannot be rebound across domains. */
    public record VerifiedCandidate(
        int rank,
        String domainId,
        String snapshotDigest,
        String canonicalKey,
        LexObjective objective,
        ScheduleWitness witness,
        Map<UUID, ChoiceBinding> bindingsByItem
    ) {
        public VerifiedCandidate {
            Objects.requireNonNull(domainId);
            Objects.requireNonNull(snapshotDigest);
            Objects.requireNonNull(canonicalKey);
            Objects.requireNonNull(objective);
            Objects.requireNonNull(witness);
            bindingsByItem = Collections.unmodifiableMap(new LinkedHashMap<>(bindingsByItem));
        }
    }

    public record SolveFacadeResult(
        UUID tenantId,
        UUID orderId,
        long orderRevision,
        UUID patientId,
        Instant asOf,
        Instant windowStart,
        Instant windowEnd,
        String constraintDigest,
        String snapshotDigest,
        String domainId,
        int samplingRound,
        boolean domainTruncated,
        ProjectionStats projectionStats,
        TieredResult tiered,
        List<VerifiedCandidate> verifiedCandidates,
        Map<String, ChoiceBinding> bindings,
        Snapshot snapshot,
        AuthorityFacts facts,
        String completenessError
    ) {
        /**
         * Binds an explicitly selected {@link VerifiedCandidate} from THIS domain/snapshot to a v3
         * {@link TrustedCandidatePlan} with exact minimal version key sets and DB-clock derived TTL.
         * Rejects any candidate from another domain/snapshot or with any tampered item/unit/substitution.
         */
        public TrustedCandidatePlan selectPlan(VerifiedCandidate candidate, UUID authenticatedPatientPrincipalId, Duration holdTtl) {
            Objects.requireNonNull(candidate, "candidate");
            Objects.requireNonNull(authenticatedPatientPrincipalId, "authenticatedPatientPrincipalId");
            Objects.requireNonNull(holdTtl, "holdTtl");
            if (holdTtl.isNegative() || holdTtl.isZero()) {
                throw new IllegalArgumentException("holdTtl must be positive");
            }
            if (!domainId.equals(candidate.domainId()) || !snapshotDigest.equals(candidate.snapshotDigest())) {
                throw new IllegalArgumentException("DOMAIN_MISMATCH: candidate does not belong to this facade result");
            }
            if (candidate.bindingsByItem().size() != snapshot.bindings().size()
                || candidate.witness().chosenByTask().size() != snapshot.bindings().size()) {
                throw new IllegalArgumentException("INCOMPLETE_TASK_SET: candidate does not cover all order items");
            }
            // Verify EVERY field of every item binding matches this facade's exact bindings table
            for (var e : candidate.witness().chosenByTask().entrySet()) {
                ChoiceBinding expected = bindings.get(e.getValue().choiceId());
                ChoiceBinding actual = candidate.bindingsByItem().get(UUID.fromString(e.getKey()));
                if (expected == null || actual == null
                    || !expected.choiceId().equals(actual.choiceId())
                    || !expected.itemId().equals(actual.itemId())
                    || !expected.ruleRef().equals(actual.ruleRef())
                    || !expected.ruleDigest().equals(actual.ruleDigest())
                    || !expected.combinationId().equals(actual.combinationId())
                    || !expected.serviceStart().equals(actual.serviceStart())
                    || !expected.serviceEnd().equals(actual.serviceEnd())
                    || !expected.units().equals(actual.units())
                    || !expected.substitutions().equals(actual.substitutions())) {
                    throw new IllegalArgumentException("BINDING_TAMPERED: candidate binding mismatch for " + e.getKey());
                }
            }
            Instant derivedExpiry = asOf.plus(holdTtl);
            V3Binding v3 = (constraintDigest != null && constraintDigest.matches("[0-9a-f]{64}")
                && snapshotDigest != null && snapshotDigest.matches("[0-9a-f]{64}")
                && domainId != null && domainId.matches("[0-9a-f]{64}"))
                ? new V3Binding(constraintDigest, snapshotDigest, domainId) : null;
            return buildTrustedPlan(candidate.witness(), authenticatedPatientPrincipalId, derivedExpiry, v3);
        }

        /**
         * Legacy test adapter strictly routed through verifiedCandidates membership check
         * (rejects forged, incomplete, or unverified witnesses; preserves v2 digest for legacy tests).
         */
        public TrustedCandidatePlan toTrustedPlan(ScheduleWitness witness, UUID patientPrincipalId, Instant planExpiresAt) {
            Objects.requireNonNull(witness, "witness");
            Objects.requireNonNull(patientPrincipalId, "patientPrincipalId");
            Objects.requireNonNull(planExpiresAt, "planExpiresAt");
            String key = witness.canonicalKey();
            VerifiedCandidate matched = verifiedCandidates.stream()
                .filter(vc -> vc.canonicalKey().equals(key) && vc.objective().equals(witness.objective()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("UNVERIFIED_WITNESS: witness is not in verifiedCandidates of this domain"));
            return buildTrustedPlan(matched.witness(), patientPrincipalId, planExpiresAt, null);
        }

        private TrustedCandidatePlan buildTrustedPlan(ScheduleWitness witness, UUID patientPrincipalId,
                                                      Instant planExpiresAt, V3Binding v3Binding) {
            var planItems = new ArrayList<PlanItem>(witness.chosenByTask().size());
            var stockVers = new TreeMap<UUID, Long>(Comparator.comparing(UUID::toString));
            var quotaVers = new TreeMap<UUID, Long>(Comparator.comparing(UUID::toString));
            var occDays = new TreeMap<OccupancyDayKey, Long>(OccupancyDayKey.ORDER);
            var usageSubjs = new TreeMap<UsageSubjectKey, Long>(UsageSubjectKey.ORDER);

            var stockMap = new HashMap<UUID, Long>();
            for (var sb : facts.stockBalances()) stockMap.put(sb.consumableId(), sb.version());
            var quotaMap = new HashMap<UUID, Long>();
            for (var qb : facts.quotaBalances()) quotaMap.put(qb.bucketId(), qb.usageVersion());

            usageSubjs.put(new UsageSubjectKey("PATIENT", patientId),
                facts.usageSubjectVersions().getOrDefault(new UsageSubjectKey("PATIENT", patientId), 0L));

            var allowedSubs = new LinkedHashSet<ResourceSubstitution>();
            for (var e : witness.chosenByTask().entrySet()) {
                ChoiceBinding b = bindings.get(e.getValue().choiceId());
                if (b == null) throw new IllegalStateException("missing ChoiceBinding for " + e.getValue().choiceId());

                var unitChoices = b.units().stream()
                    .map(u -> new ResourceUnitChoice(CalendarResourceKind.valueOf(u.resourceKind()), u.resourceId(), u.unitId()))
                    .toList();
                var subs = b.substitutions().stream()
                    .map(s -> new ResourceSubstitution(
                        b.combinationId(), CalendarResourceKind.valueOf(s.resourceKind()), s.sourceId(), s.targetId()))
                    .toList();
                allowedSubs.addAll(subs);
                planItems.add(new PlanItem(b.itemId(), b.ruleRef(), b.ruleDigest(), b.combinationId(),
                    subs, unitChoices, b.resourceVersions(), b.quotaExpectations(), b.serviceStart()));

                for (UUID cid : b.consumableIds()) {
                    Long sv = stockMap.get(cid);
                    if (sv == null) throw new IllegalStateException("missing stock balance version for " + cid);
                    stockVers.put(cid, sv);
                }
                for (UUID qid : b.quotaBucketIds()) {
                    Long qv = quotaMap.get(qid);
                    if (qv == null) throw new IllegalStateException("missing quota usage version for " + qid);
                    quotaVers.put(qid, qv);
                }
                for (LocalDate d : CanonicalHoldPlan.utcDaysCovered(b.patientStart(), b.patientEnd())) {
                    var key = new OccupancyDayKey("PATIENT", patientId, d);
                    occDays.put(key, facts.occupancyDayVersions().getOrDefault(key, 0L));
                }
                for (var ue : b.unitIntervals().entrySet()) {
                    UUID uid = ue.getKey();
                    usageSubjs.put(new UsageSubjectKey("UNIT", uid),
                        facts.usageSubjectVersions().getOrDefault(new UsageSubjectKey("UNIT", uid), 0L));
                    for (LocalDate d : CanonicalHoldPlan.utcDaysCovered(ue.getValue()[0], ue.getValue()[1])) {
                        var key = new OccupancyDayKey("UNIT", uid, d);
                        occDays.put(key, facts.occupancyDayVersions().getOrDefault(key, 0L));
                    }
                }
            }

            return new TrustedCandidatePlan(
                tenantId, patientPrincipalId, patientId, orderId, orderRevision,
                UUID.randomUUID(), planExpiresAt, windowStart, windowEnd,
                List.copyOf(allowedSubs), planItems,
                new ExpectedFactVersions(stockVers, quotaVers, occDays, usageSubjs),
                v3Binding
            );
        }
    }

    /**
     * Full D-M03-06 §3 facade entry:
     * 1. Monotonic deadline established up front.
     * 2. RR read-only transaction reads snapshot & facts ONLY (closes PG tx BEFORE evaluate!).
     * 3. Optional F-path retrieves UNIT-day slices from Redis at exact RR versions (bounded 1x fallback).
     * 4. Completeness gate checks coverage/budget/zone before handing anything to solver.
     * 5. Hard domain intersection + soft penalty + DAG propagation + continuation points + 32->128 expansion.
     * 6. Tiered solve + two-layer verification (IndependentScheduleVerifier + FixedScheduleVerifier).
     */
    /**
     * Immutable authoritative snapshot read inside a single short RR READ ONLY transaction (D-M08-01 §2.2).
     * Allows multiple read-only branch/counterfactual solves on the EXACT same facts snapshot without
     * holding any DB connection or persisting schedule_plan rows.
     */
    public record PatientAuthoritativeSnapshot(
        ResourceSearchRequest.Request searchReq,
        Snapshot cfg,
        AuthorityFacts facts,
        String factsDigest
    ) {}

    /**
     * Stage 1 of PATIENT-self read-only evaluation: reads authoritative order rule bindings,
     * configuration snapshot, and authority facts in a single short RR READ ONLY transaction,
     * then immediately releases the DB connection.
     */
    public static PatientAuthoritativeSnapshot readPatientAuthoritativeSnapshot(
        IdentityService identity, Actor patientActor, UUID tenantId, UUID orderId, long expectedRevision,
        Instant windowStart, Instant windowEnd, List<ResourceSearchRequest.Substitution> allowedSubstitutions
    ) {
        if (expectedRevision < 1 || windowStart == null || windowEnd == null || !windowStart.isBefore(windowEnd)) {
            throw new IllegalArgumentException("invalid order revision or window");
        }
        var budgets = SearchBudgets.defaults();
        var reader = new AvailabilitySnapshotReader(new com.fasterxml.jackson.databind.ObjectMapper());
        List<ResourceSearchRequest.Substitution> subs = allowedSubstitutions == null ? List.of() : List.copyOf(allowedSubstitutions);

        return identity.withPatientReadOnlySnapshot(patientActor, tenantId, orderId, ctx -> {
            Long currentRev = ctx.jdbc().queryForObject(
                "SELECT max(revision) FROM exam_order_revision WHERE tenant_id = ? AND order_id = ?",
                Long.class, tenantId, orderId);
            if (currentRev == null) throw new IdentityService.NotFound();
            if (currentRev != expectedRevision) throw new IdentityService.Conflict();

            List<ResourceSearchRequest.Item> items = ctx.jdbc().query("""
                SELECT b.item_id, b.rule_ref, s.digest
                FROM exam_order_rule_binding b
                JOIN exam_rule_snapshot s ON s.tenant_id = b.tenant_id AND s.id = b.rule_ref
                WHERE b.tenant_id = ? AND b.order_id = ? AND b.revision = ?
                ORDER BY b.item_id
                """, (rs, n) -> new ResourceSearchRequest.Item(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getString(3),
                null, null), tenantId, orderId, expectedRevision);
            if (items.isEmpty()) throw new IdentityService.Conflict();

            var req = new ResourceSearchRequest.Request(orderId, expectedRevision, items,
                windowStart, windowEnd, subs);
            Snapshot cfg = reader.read(ctx, req, budgets);
            AuthorityFacts af = AuthorityFactsReader.readInSameSnapshot(ctx, cfg, windowStart, windowEnd, false);
            String fDigest = computeFactsOnlyDigest(tenantId, orderId, expectedRevision, cfg, af);
            return new PatientAuthoritativeSnapshot(req, cfg, af, fDigest);
        });
    }

    /**
     * D-M08-05 r2 §9.1: Strictly leased read-only authoritative snapshot for background workers.
     * Uses {@link IdentityService#withLeasedReadOnlySnapshot} — ZERO token_hash read, ZERO Actor minted.
     */
    public static PatientAuthoritativeSnapshot readLeasedPatientAuthoritativeSnapshot(
        IdentityService identity, IdentityService.LeasedReadOnlyRef lease, long expectedRevision,
        Instant windowStart, Instant windowEnd, List<ResourceSearchRequest.Substitution> allowedSubstitutions
    ) {
        if (expectedRevision < 1 || windowStart == null || windowEnd == null || !windowStart.isBefore(windowEnd)) {
            throw new IllegalArgumentException("invalid order revision or window");
        }
        var budgets = SearchBudgets.defaults();
        var reader = new AvailabilitySnapshotReader(new com.fasterxml.jackson.databind.ObjectMapper());
        List<ResourceSearchRequest.Substitution> subs = allowedSubstitutions == null ? List.of() : List.copyOf(allowedSubstitutions);

        return identity.withLeasedReadOnlySnapshot(lease, leasedCtx -> {
            IdentityService.PatientSnapshotContext adapted = new IdentityService.PatientSnapshotContext() {
                public org.springframework.jdbc.core.JdbcTemplate jdbc() { return leasedCtx.jdbc(); }
                public java.sql.Connection connection() { return leasedCtx.connection(); }
                public Instant asOf() { return leasedCtx.asOf(); }
                public Actor actor() { return null; }
                public UUID tenantId() { return leasedCtx.tenantId(); }
                public long deadlineNanos() { return leasedCtx.deadlineNanos(); }
                public UUID patientId() { return leasedCtx.patientId(); }
                public UUID orderId() { return leasedCtx.orderId(); }
            };
            return readSnapshotWithinOpenContext(adapted, leasedCtx.tenantId(), leasedCtx.orderId(),
                expectedRevision, windowStart, windowEnd, subs, reader, budgets);
        });
    }

    /**
     * D-M08-05 r2 §10: Reads authoritative snapshot inside an already-open RR READ ONLY context
     * (single connection, no nested transaction) to verify live facts against a cached tool ledger.
     */
    public static PatientAuthoritativeSnapshot readSnapshotWithinOpenContext(
        IdentityService.PatientSnapshotContext ctx, UUID tenantId, UUID orderId, long expectedRevision,
        Instant windowStart, Instant windowEnd, List<ResourceSearchRequest.Substitution> subs,
        AvailabilitySnapshotReader reader, SearchBudgets budgets
    ) {
        Long currentRev = ctx.jdbc().queryForObject(
            "SELECT max(revision) FROM exam_order_revision WHERE tenant_id = ? AND order_id = ?",
            Long.class, tenantId, orderId);
        if (currentRev == null) throw new IdentityService.NotFound();
        if (currentRev != expectedRevision) throw new IdentityService.Conflict();

        List<ResourceSearchRequest.Item> items = ctx.jdbc().query("""
            SELECT b.item_id, b.rule_ref, s.digest
            FROM exam_order_rule_binding b
            JOIN exam_rule_snapshot s ON s.tenant_id = b.tenant_id AND s.id = b.rule_ref
            WHERE b.tenant_id = ? AND b.order_id = ? AND b.revision = ?
            ORDER BY b.item_id
            """, (rs, n) -> new ResourceSearchRequest.Item(
            rs.getObject(1, UUID.class),
            rs.getObject(2, UUID.class),
            rs.getString(3),
            null, null), tenantId, orderId, expectedRevision);
        if (items.isEmpty()) throw new IdentityService.Conflict();

        var req = new ResourceSearchRequest.Request(orderId, expectedRevision, items,
            windowStart, windowEnd, subs == null ? List.of() : subs);
        Snapshot cfg = reader.read(ctx, req, budgets);
        AuthorityFacts af = AuthorityFactsReader.readInSameSnapshot(ctx, cfg, windowStart, windowEnd, false);
        String fDigest = computeFactsOnlyDigest(tenantId, orderId, expectedRevision, cfg, af);
        return new PatientAuthoritativeSnapshot(req, cfg, af, fDigest);
    }

    /**
     * D-M08-06 §2.1: Computes live FACTS_V3 digest inside an ALREADY-OPEN REPEATABLE READ, READ ONLY
     * transaction connection so GET, SSE snapshot/reset, and formal preparation share ONE exact PG snapshot.
     */
    public String readFactsDigestWithinCurrentTx(
        java.sql.Connection conn, UUID tenantId, UUID patientId, UUID orderId, long expectedRevision,
        Instant windowStart, Instant windowEnd
    ) {
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(
            new org.springframework.jdbc.datasource.SingleConnectionDataSource(conn, true));
        Instant asOf = jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
        long deadlineNanos = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        IdentityService.PatientSnapshotContext ctx = new IdentityService.PatientSnapshotContext() {
            public org.springframework.jdbc.core.JdbcTemplate jdbc() { return jdbc; }
            public java.sql.Connection connection() { return conn; }
            public Instant asOf() { return asOf; }
            public Actor actor() { return null; }
            public UUID tenantId() { return tenantId; }
            public long deadlineNanos() { return deadlineNanos; }
            public UUID patientId() { return patientId; }
            public UUID orderId() { return orderId; }
        };
        return readSnapshotWithinOpenContext(ctx, tenantId, orderId, expectedRevision,
            windowStart, windowEnd, List.of(),
            new AvailabilitySnapshotReader(new com.fasterxml.jackson.databind.ObjectMapper()),
            SearchBudgets.defaults()).factsDigest();
    }

    /**
     * Stage 2 of PATIENT-self read-only evaluation: pure in-memory evaluate + solve + two-layer verification
     * against a previously captured immutable {@link PatientAuthoritativeSnapshot}. Zero DB writes/locks.
     */
    public static SolveFacadeResult solveOnSnapshot(
        UUID tenantId, PatientAuthoritativeSnapshot snap, PatientConstraintInput constraints,
        long totalBudgetMs, RoutingMode routingMode, CpSatDelegate cpSat
    ) {
        Objects.requireNonNull(snap, "snap");
        Objects.requireNonNull(constraints, "constraints");
        long t0 = System.nanoTime();
        long deadlineNanos = t0 + Math.multiplyExact(Math.max(0L, totalBudgetMs), 1_000_000L);
        var budgets = SearchBudgets.defaults();
        return evaluateAndSolve(tenantId, snap.searchReq(), snap.cfg(), snap.facts(),
            ProjectionStats.C_PATH, constraints, budgets, t0, deadlineNanos, routingMode, cpSat, null);
    }

    /**
     * D-M08-06 §2.1: Versioned canonical FACTS_V3 digest covering the complete authoritative fact vector E:
     * tenant, order, revision, zone, window, coverage, bindings, resourceSafety, capabilityAndCompatibility,
     * calendarAndMaintenance, stock, quotaAndBusinessDay, patientAndUnitDayVersions, and usageSubjectVersions.
     * Wall-clock asOf is excluded so unchanged facts produce an identical digest; missing != version 0.
     */
    private static String computeFactsOnlyDigest(UUID tenantId, UUID orderId, long revision, Snapshot cfg, AuthorityFacts af) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            StringBuilder sb = new StringBuilder();
            appendLenPrefixed(sb, "FACTS_V3");
            appendLenPrefixed(sb, tenantId.toString());
            appendLenPrefixed(sb, orderId.toString());
            appendLenPrefixed(sb, Long.toString(revision));
            var zones = cfg.rulesByItem().values().stream()
                .map(r -> r.policy() == null ? "" : Objects.toString(r.policy().zoneId(), ""))
                .distinct().sorted().toList();
            appendLenPrefixed(sb, "Z:" + String.join(",", zones));
            appendLenPrefixed(sb, "WIN:" + cfg.readStart() + ".." + cfg.readEnd());
            appendLenPrefixed(sb, "COV:" + (!cfg.intervalBudgetExceeded()) + ":" + af.allSourcesReady());

            appendLenPrefixed(sb, "BND:" + cfg.bindings().size());
            cfg.bindings().stream()
                .sorted(Comparator.comparing(b -> b.itemId().toString()))
                .forEach(b -> appendLenPrefixed(sb, b.itemId() + "|" + b.ruleDigest() + "|" + b.sourceVersion() + "|" + b.formatVersion()));

            appendLenPrefixed(sb, "EQ:" + cfg.equipment().size());
            cfg.equipment().entrySet().stream()
                .sorted(Comparator.comparing(e -> e.getKey().toString()))
                .forEach(e -> {
                    var v = e.getValue();
                    var caps = v.capabilities().stream().sorted().toList();
                    appendLenPrefixed(sb, e.getKey() + "|" + v.version() + "|" + v.operatingStatus() + "|" + String.join(",", caps));
                });

            appendLenPrefixed(sb, "RM:" + cfg.rooms().size());
            cfg.rooms().entrySet().stream()
                .sorted(Comparator.comparing(e -> e.getKey().toString()))
                .forEach(e -> {
                    var v = e.getValue();
                    var supp = v.supportedExams().stream().map(UUID::toString).sorted().toList();
                    var comp = v.compatibleEquipment().stream().map(UUID::toString).sorted().toList();
                    appendLenPrefixed(sb, e.getKey() + "|" + v.version() + "|" + v.operatingStatus()
                        + "|EX:" + String.join(",", supp) + "|EQ:" + String.join(",", comp));
                });

            appendLenPrefixed(sb, "ST:" + cfg.staff().size());
            cfg.staff().entrySet().stream()
                .sorted(Comparator.comparing(e -> e.getKey().toString()))
                .forEach(e -> {
                    var v = e.getValue();
                    var qEx = v.qualifiedExams().stream().map(UUID::toString).sorted().toList();
                    var qEq = v.qualifiedEquipment().stream().map(UUID::toString).sorted().toList();
                    appendLenPrefixed(sb, e.getKey() + "|" + v.resourceVersion() + "|" + v.memberVersion()
                        + "|" + v.memberActive() + "|" + v.operatingStatus()
                        + "|EX:" + String.join(",", qEx) + "|EQ:" + String.join(",", qEq));
                });

            appendLenPrefixed(sb, "CW:" + cfg.configurationWindows().size());
            cfg.configurationWindows().entrySet().stream()
                .sorted(Map.Entry.comparingByKey(ResourceKey.ORDER))
                .forEach(e -> {
                    StringBuilder wb = new StringBuilder();
                    wb.append(e.getKey().kind()).append(':').append(e.getKey().resourceId()).append('=');
                    for (var iv : e.getValue()) {
                        wb.append(iv.start()).append('-').append(iv.end()).append(',');
                    }
                    appendLenPrefixed(sb, wb.toString());
                });

            appendLenPrefixed(sb, "SB:" + af.stockBalances().size());
            af.stockBalances().stream()
                .sorted(Comparator.comparing(b -> b.consumableId().toString()))
                .forEach(b -> appendLenPrefixed(sb, b.consumableId() + "|" + b.version()
                    + "|" + b.total() + "|" + b.reserved() + "|" + b.consumed()));

            appendLenPrefixed(sb, "QB:" + cfg.quotaBuckets().size());
            cfg.quotaBuckets().entrySet().stream()
                .sorted(Comparator.comparing(e -> e.getKey().kind().name() + ":" + e.getKey().resourceId() + ":" + e.getKey().businessDate()))
                .forEach(e -> appendLenPrefixed(sb, e.getValue().id() + "|" + e.getValue().version()
                    + "|" + e.getValue().generalCapacity() + "|" + e.getValue().reservedCapacity()));

            appendLenPrefixed(sb, "QU:" + af.quotaBalances().size());
            af.quotaBalances().stream()
                .sorted(Comparator.comparing(b -> b.bucketId().toString()))
                .forEach(b -> appendLenPrefixed(sb, b.bucketId() + "|" + b.definitionVersion()
                    + "|" + b.usageVersion() + "|" + b.generalHeld() + "|" + b.generalUsed()));

            appendLenPrefixed(sb, "ODV:" + af.occupancyDayVersions().size());
            af.occupancyDayVersions().entrySet().stream()
                .sorted(Map.Entry.comparingByKey(OccupancyDayKey.ORDER))
                .forEach(e -> appendLenPrefixed(sb, e.getKey().subjectKind() + ":" + e.getKey().subjectId()
                    + ":" + e.getKey().utcDay() + "=" + e.getValue()));

            appendLenPrefixed(sb, "USV:" + af.usageSubjectVersions().size());
            af.usageSubjectVersions().entrySet().stream()
                .sorted(Comparator.comparing((Map.Entry<UsageSubjectKey, Long> e) -> e.getKey().subjectKind())
                    .thenComparing(e -> e.getKey().subjectId().toString()))
                .forEach(e -> appendLenPrefixed(sb, e.getKey().subjectKind() + ":" + e.getKey().subjectId()
                    + "=" + e.getValue()));

            byte[] h = md.digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte b : h) {
                hex.append(Character.forDigit((b >>> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException("FACTS_V3 digest computation failed", e);
        }
    }

    private static void appendLenPrefixed(StringBuilder sb, String s) {
        String v = s == null ? "" : s;
        sb.append(v.length()).append(':').append(v).append('|');
    }

    /**
     * PATIENT-self facade entry (D-M04-01A §3): uses {@link IdentityService#withPatientReadOnlySnapshot},
     * never relaxes ADMIN withReadOnlySnapshot, reads authoritative order rule bindings for expectedRevision
     * inside the same RR snapshot, closes the PG tx, and runs the full evaluate + solve + two-layer verification.
     */
    public static SolveFacadeResult solveOrderAsPatient(
        IdentityService identity, Actor patientActor, UUID tenantId, UUID orderId, long expectedRevision,
        Instant windowStart, Instant windowEnd, PatientConstraintInput constraints,
        long totalBudgetMs, RoutingMode routingMode, CpSatDelegate cpSat
    ) {
        Objects.requireNonNull(constraints, "constraints");
        PatientAuthoritativeSnapshot snap = readPatientAuthoritativeSnapshot(
            identity, patientActor, tenantId, orderId, expectedRevision,
            windowStart, windowEnd, constraints.allowedSubstitutions());
        identity.admission().check(tenantId,patientActor.id(),com.medslot.infrastructure.overload.HighCostAdmission.Operation.BOOKING_PLAN,2);
        return solveOnSnapshot(tenantId, snap, constraints, totalBudgetMs, routingMode, cpSat);
    }

    /**
     * Native waitlist solver context (§8.2, §8.4) passing exact release opportunity R, movable old allocations O/o,
     * and optional absolute-time improvement baseline directly into finite-domain construction and Java/CP-SAT models.
     */
    public record WaitlistImprovementInput(
        ImprovementMode mode,
        Map<UUID, Instant> oldStartByItem,
        int oldSoftPenaltyP0,
        Instant oldMaxServiceEndH0,
        long oldPatientGapUsW0,
        Instant fixedMaxServiceEnd,
        List<TimeInterval> fixedPatientSpans
    ) {}

    public record WaitlistSolveContext(
        ReleaseOpportunity release,
        Map<UUID, List<TimeInterval>> oldMovableUnitSpans,
        Map<BucketKey, Long> oldMovableQuantities,
        WaitlistImprovementInput improvement
    ) {}

    /**
     * D-M05-02 §8.2: Solves a NEW waitlist order on behalf of a registered PATIENT principal (no HTTP session required),
     * injecting exact microsecond witness seeds and native WaitlistSolveSpec directly into Java DFS & Linux CP-SAT.
     */
    public static SolveFacadeResult solveOrderForWaitlistPrincipal(
        IdentityService identity, UUID tenantId, UUID principalId, UUID patientId,
        UUID orderId, long expectedRevision, Instant windowStart, Instant windowEnd,
        PatientConstraintInput constraints,
        ReleaseOpportunity release,
        long totalBudgetMs, RoutingMode routingMode, CpSatDelegate cpSat
    ) {
        long t0 = System.nanoTime();
        long deadlineNanos = t0 + Math.multiplyExact(Math.max(0L, totalBudgetMs), 1_000_000L);
        Objects.requireNonNull(constraints, "constraints");
        Objects.requireNonNull(release, "release");
        var budgets = SearchBudgets.defaults();
        var reader = new AvailabilitySnapshotReader(new com.fasterxml.jackson.databind.ObjectMapper());

        record WaitlistSnapshotPair(ResourceSearchRequest.Request searchReq, Snapshot cfg, AuthorityFacts facts) {}
        WaitlistSnapshotPair initial = identity.withAuthorizedWaitlistPrincipalSnapshot(tenantId, principalId, patientId, orderId, ctx -> {
            Long currentRev = ctx.jdbc().queryForObject(
                "SELECT max(revision) FROM exam_order_revision WHERE tenant_id = ? AND order_id = ?",
                Long.class, tenantId, orderId);
            if (currentRev == null) throw new IdentityService.NotFound();
            if (currentRev != expectedRevision) throw new IdentityService.Conflict();

            List<ResourceSearchRequest.Item> items = ctx.jdbc().query("""
                SELECT b.item_id, b.rule_ref, s.digest
                FROM exam_order_rule_binding b
                JOIN exam_rule_snapshot s ON s.tenant_id = b.tenant_id AND s.id = b.rule_ref
                WHERE b.tenant_id = ? AND b.order_id = ? AND b.revision = ?
                ORDER BY b.item_id
                """, (rs, n) -> new ResourceSearchRequest.Item(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getString(3),
                null, null), tenantId, orderId, expectedRevision);
            if (items.isEmpty()) throw new IdentityService.Conflict();

            var req = new ResourceSearchRequest.Request(orderId, expectedRevision, items,
                windowStart, windowEnd, constraints.allowedSubstitutions());
            Snapshot cfg = reader.read(ctx, req, budgets);
            AuthorityFacts af = AuthorityFactsReader.readInSameSnapshot(ctx, cfg, windowStart, windowEnd, false);
            return new WaitlistSnapshotPair(req, cfg, af);
        });

        var wlCtx = new WaitlistSolveContext(release, Map.of(), Map.of(), null);
        return evaluateAndSolve(tenantId, initial.searchReq(), initial.cfg(), initial.facts(),
            ProjectionStats.C_PATH, constraints, budgets, t0, deadlineNanos, routingMode, cpSat, null, wlCtx);
    }

    /**
     * D-M05-02 §6.1 & §8.2-8.4: Solves an existing-appointment CHANGE waitlist entry on behalf of its registered
     * PATIENT principal, excluding ONLY target movable old plan allocations (never actual_usage or fixed tasks),
     * and enforcing native net-release touch witness + EARLIER / BETTER strict improvement in Java & CP-SAT.
     */
    public static SolveFacadeResult solveChangeOrderForWaitlistPrincipal(
        IdentityService identity, UUID tenantId, UUID principalId, UUID patientId,
        UUID orderId, long expectedRevision, UUID sourceHoldId, Set<UUID> movableItemIds,
        Instant windowStart, Instant windowEnd, PatientConstraintInput constraints,
        WaitlistSolveContext waitlistCtx,
        long totalBudgetMs, RoutingMode routingMode, CpSatDelegate cpSat
    ) {
        long t0 = System.nanoTime();
        long deadlineNanos = t0 + Math.multiplyExact(Math.max(0L, totalBudgetMs), 1_000_000L);
        Objects.requireNonNull(constraints, "constraints");
        Objects.requireNonNull(waitlistCtx, "waitlistCtx");
        if (sourceHoldId == null || movableItemIds == null || movableItemIds.isEmpty()) {
            throw new IllegalArgumentException("invalid CHANGE waitlist solve parameters");
        }
        var budgets = SearchBudgets.defaults();
        var reader = new AvailabilitySnapshotReader(new com.fasterxml.jackson.databind.ObjectMapper());

        record WaitlistSnapshotPair(ResourceSearchRequest.Request searchReq, Snapshot cfg, AuthorityFacts facts) {}
        WaitlistSnapshotPair initial = identity.withAuthorizedWaitlistPrincipalSnapshot(tenantId, principalId, patientId, orderId, ctx -> {
            Long currentRev = ctx.jdbc().queryForObject(
                "SELECT max(revision) FROM exam_order_revision WHERE tenant_id = ? AND order_id = ?",
                Long.class, tenantId, orderId);
            if (currentRev == null) throw new IdentityService.NotFound();
            if (currentRev != expectedRevision) throw new IdentityService.Conflict();

            List<ResourceSearchRequest.Item> items = ctx.jdbc().query("""
                SELECT b.item_id, b.rule_ref, s.digest
                FROM exam_order_rule_binding b
                JOIN exam_rule_snapshot s ON s.tenant_id = b.tenant_id AND s.id = b.rule_ref
                WHERE b.tenant_id = ? AND b.order_id = ? AND b.revision = ?
                ORDER BY b.item_id
                """, (rs, n) -> new ResourceSearchRequest.Item(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getString(3),
                null, null), tenantId, orderId, expectedRevision);
            if (items.isEmpty()) throw new IdentityService.Conflict();

            var req = new ResourceSearchRequest.Request(orderId, expectedRevision, items,
                windowStart, windowEnd, constraints.allowedSubstitutions());
            Snapshot cfg = reader.read(ctx, req, budgets);
            AuthorityFacts af = AuthorityFactsReader.readInSameSnapshotExcludingTargetTasks(
                ctx, cfg, windowStart, windowEnd, sourceHoldId, movableItemIds);
            return new WaitlistSnapshotPair(req, cfg, af);
        });

        return evaluateAndSolve(tenantId, initial.searchReq(), initial.cfg(), initial.facts(),
            ProjectionStats.C_PATH, constraints, budgets, t0, deadlineNanos, routingMode, cpSat, movableItemIds, waitlistCtx);
    }

    /**
     * Reschedule candidate solver for PATIENT-self (D-M04-02 §4):
     * - Single RR snapshot excluding ONLY active plan allocations of (holdId, movableItemIds) before aggregation.
     * - Adds back ONLY dual-null target reservations o_b to freeForSolve_b; NEVER excludes actual_usage or fixed tasks F.
     * - Solves movable subproblem M via Java / Linux CP-SAT with fixed-task DAG bounds intersected in constraints.
     */
    public static SolveFacadeResult solveRescheduleAsPatient(
        IdentityService identity, Actor patientActor, UUID tenantId, UUID orderId, long expectedRevision,
        UUID holdId, Set<UUID> movableItemIds, Instant windowStart, Instant windowEnd,
        PatientConstraintInput constraints, long totalBudgetMs, RoutingMode routingMode, CpSatDelegate cpSat
    ) {
        return solveRescheduleAsPatientExcludingOwnOffer(identity, patientActor, tenantId, orderId, expectedRevision,
            holdId, movableItemIds, null, windowStart, windowEnd, constraints, totalBudgetMs, routingMode, cpSat);
    }

    public static SolveFacadeResult solveRescheduleAsPatientExcludingOwnOffer(
        IdentityService identity, Actor patientActor, UUID tenantId, UUID orderId, long expectedRevision,
        UUID holdId, Set<UUID> movableItemIds, UUID revocableOwnDeltaOfferId,
        Instant windowStart, Instant windowEnd, PatientConstraintInput constraints,
        long totalBudgetMs, RoutingMode routingMode, CpSatDelegate cpSat
    ) {
        long t0 = System.nanoTime();
        long deadlineNanos = t0 + Math.multiplyExact(Math.max(0L, totalBudgetMs), 1_000_000L);
        Objects.requireNonNull(constraints, "constraints");
        if (holdId == null || movableItemIds == null || movableItemIds.isEmpty()
            || expectedRevision < 1 || windowStart == null || windowEnd == null || !windowStart.isBefore(windowEnd)) {
            throw new IllegalArgumentException("invalid reschedule solve parameters");
        }
        var budgets = SearchBudgets.defaults();
        var reader = new AvailabilitySnapshotReader(new com.fasterxml.jackson.databind.ObjectMapper());

        record PatientSnapshotPair(ResourceSearchRequest.Request searchReq, Snapshot cfg, AuthorityFacts facts) {}
        PatientSnapshotPair initial = identity.withPatientReadOnlySnapshot(patientActor, tenantId, orderId, ctx -> {
            List<ResourceSearchRequest.Item> items = ctx.jdbc().query("""
                SELECT b.item_id, b.rule_ref, s.digest
                FROM exam_order_rule_binding b
                JOIN exam_rule_snapshot s ON s.tenant_id = b.tenant_id AND s.id = b.rule_ref
                WHERE b.tenant_id = ? AND b.order_id = ? AND b.revision = ?
                ORDER BY b.item_id
                """, (rs, n) -> new ResourceSearchRequest.Item(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getString(3),
                null, null), tenantId, orderId, expectedRevision);
            if (items.isEmpty()) throw new IdentityService.Conflict();

            var req = new ResourceSearchRequest.Request(orderId, expectedRevision, items,
                windowStart, windowEnd, constraints.allowedSubstitutions());
            Snapshot cfg = reader.read(ctx, req, budgets);
            AuthorityFacts af = AuthorityFactsReader.readInSameSnapshotExcludingTargetTasksAndDelta(
                ctx, cfg, windowStart, windowEnd, holdId, movableItemIds, revocableOwnDeltaOfferId);
            return new PatientSnapshotPair(req, cfg, af);
        });

        identity.admission().check(tenantId,patientActor.id(),com.medslot.infrastructure.overload.HighCostAdmission.Operation.CHANGE_PLAN,2);
        return evaluateAndSolve(tenantId, initial.searchReq(), initial.cfg(), initial.facts(),
            ProjectionStats.C_PATH, constraints, budgets, t0, deadlineNanos, routingMode, cpSat, movableItemIds, null);
    }

    public static SolveFacadeResult solveOrder(
        IdentityService identity, Actor readerActor, UUID tenantId, ResourceSearchRequest.Request searchReq,
        PatientConstraintInput constraints, long totalBudgetMs, RoutingMode routingMode,
        CpSatDelegate cpSat, UnitDayProjectionRetriever fPathRetriever
    ) {
        long t0 = System.nanoTime();
        long deadlineNanos = t0 + Math.multiplyExact(Math.max(0L, totalBudgetMs), 1_000_000L);
        Objects.requireNonNull(searchReq, "searchReq");
        Objects.requireNonNull(constraints, "constraints");
        Instant windowStart = searchReq.windowStart();
        Instant windowEnd = searchReq.windowEnd();

        var budgets = SearchBudgets.defaults();
        var reader = new AvailabilitySnapshotReader(new com.fasterxml.jackson.databind.ObjectMapper());

        // Step 1: Single RR read-only PG snapshot (NO evaluate inside PG transaction!)
        record SnapshotPair(Snapshot cfg, AuthorityFacts facts) {}
        boolean tryFPath = (fPathRetriever != null);
        SnapshotPair initial = identity.withReadOnlySnapshot(readerActor, tenantId, ctx -> {
            Snapshot cfg = reader.read(ctx, searchReq, budgets);
            AuthorityFacts af = AuthorityFactsReader.readInSameSnapshot(ctx, cfg, windowStart, windowEnd, tryFPath);
            return new SnapshotPair(cfg, af);
        });

        Snapshot cfg = initial.cfg();
        AuthorityFacts facts = initial.facts();
        ProjectionStats projStats = ProjectionStats.C_PATH;

        // Step 1b: F-path Redis UNIT-day projection retrieval (outside PG tx, exact version bound to RR snapshot)
        if (tryFPath) {
            FPathResolution res = resolveFPathSlices(identity, readerActor, tenantId, searchReq, budgets,
                cfg, facts, windowStart, windowEnd, fPathRetriever);
            cfg = res.cfg();
            facts = res.facts();
            projStats = res.stats();
        }

        return evaluateAndSolve(tenantId, searchReq, cfg, facts, projStats, constraints, budgets, t0, deadlineNanos, routingMode, cpSat, null);
    }

    private static SolveFacadeResult evaluateAndSolve(
        UUID tenantId, ResourceSearchRequest.Request searchReq, Snapshot cfg, AuthorityFacts facts,
        ProjectionStats projStats, PatientConstraintInput constraints, SearchBudgets budgets,
        long t0, long deadlineNanos, RoutingMode routingMode, CpSatDelegate cpSat, Set<UUID> movableItemIds
    ) {
        return evaluateAndSolve(tenantId, searchReq, cfg, facts, projStats, constraints, budgets,
            t0, deadlineNanos, routingMode, cpSat, movableItemIds, null);
    }

    private static SolveFacadeResult evaluateAndSolve(
        UUID tenantId, ResourceSearchRequest.Request searchReq, Snapshot cfg, AuthorityFacts facts,
        ProjectionStats projStats, PatientConstraintInput constraints, SearchBudgets budgets,
        long t0, long deadlineNanos, RoutingMode routingMode, CpSatDelegate cpSat,
        Set<UUID> movableItemIds, WaitlistSolveContext waitlistCtx
    ) {
        try(var permit=waitlistCtx==null ? com.medslot.infrastructure.overload.ComputeAdmission.SHARED.acquire(tenantId) : null){
        UUID orderId = searchReq.orderId();
        Instant windowStart = searchReq.windowStart();
        Instant windowEnd = searchReq.windowEnd();

        // Step 2: Evaluate completely OUTSIDE the PG transaction!
        com.medslot.infrastructure.observation.Observation.projection(projStats.redisHits(),projStats.pgRebuilds(),projStats.singleFlightMerged(),projStats.fullReloadCount(),projStats.pgUnitSqlCalls());
        long observationFilterStart=System.nanoTime();
        EvaluationResult eval = InternalAvailabilityEvaluator.evaluate(cfg, searchReq, facts, budgets);
        com.medslot.infrastructure.observation.Observation.correlation(tenantId,searchReq.orderId());
        com.medslot.infrastructure.observation.Observation.emit(com.medslot.infrastructure.observation.Observation.Operation.SEARCH,com.medslot.infrastructure.observation.Observation.Stage.FILTER,com.medslot.infrastructure.observation.Observation.Outcome.OK,com.medslot.infrastructure.observation.Observation.Reason.NONE,observationFilterStart,null);

        // Resolve institution zone strictly from rule policy or explicit synthetic config (NEVER silent UTC fallback!)
        ZoneId institutionZone = resolveInstitutionZone(cfg, constraints.institutionZone());
        String constraintDigest = computeConstraintDigest(constraints, institutionZone);
        String snapDigest = computeSnapshotDigest(cfg, facts, windowStart, windowEnd, institutionZone);

        // Step 3: Completeness gate (D-M03-06 §3.1, D-M04-01A §2)
        String completenessErr = checkCompleteness(cfg, facts, eval, institutionZone);
        if (completenessErr != null) {
            var rep = new SolveReport(SolveStatus.UNKNOWN, List.of(), false, 0, System.nanoTime() - t0, completenessErr);
            var tiered = new TieredResult(rep, new ComplexityProfile(cfg.bindings().size(), 0, 0, 0.0, false, false, false),
                "COMPLETENESS_GATE_REJECTED", false, completenessErr, 0, 0);
            String incompleteDom = new CanonicalEncoder("dom-incomplete-v3")
                .field("snap", snapDigest).field("cons", constraintDigest).field("err", completenessErr).sha256Hex();
            return new SolveFacadeResult(tenantId, orderId, cfg.revision(), cfg.patientId(), cfg.asOf(),
                windowStart, windowEnd, constraintDigest, snapDigest, incompleteDom,
                0, false, projStats, tiered, List.of(), Map.of(), cfg, facts, completenessErr);
        }

        // Step 4: Dynamic domain generation (Round 1: 32/item -> Round 2: 128/item if needed & budget permits)
        int[] caps = {ROUND1_PER_ITEM_CAP, ROUND2_PER_ITEM_CAP};
        TieredResult lastTiered = null;
        BuiltDomain lastBuilt = null;
        List<VerifiedCandidate> verified = List.of();
        int usedRound = 1;

        for (int rIdx = 0; rIdx < caps.length; rIdx++) {
            usedRound = rIdx + 1;
            BuiltDomain built = buildFiniteDomain(cfg, facts, eval, windowStart, windowEnd, constraints,
                institutionZone, constraintDigest, snapDigest, usedRound, caps[rIdx], movableItemIds, waitlistCtx);
            lastBuilt = built;

            if (System.nanoTime() >= deadlineNanos) {
                var rep = new SolveReport(SolveStatus.UNKNOWN, List.of(), false, 0, System.nanoTime() - t0, "BUDGET_EXHAUSTED_BEFORE_SOLVE");
                lastTiered = new TieredResult(rep, new ComplexityProfile(cfg.bindings().size(), built.totalOptions(), 0, 0.0, false, false, false),
                    "BUDGET_EXHAUSTED", false, "BUDGET_EXHAUSTED", 0, 0);
                break;
            }

            long observationSolveStart=System.nanoTime();
            TieredResult tiered = TieredOrderScheduler.solveWithDeadline(
                built.problem(), constraints.topK(), deadlineNanos, routingMode, cpSat);
            lastTiered = tiered;
            com.medslot.infrastructure.observation.Observation.emit(com.medslot.infrastructure.observation.Observation.Operation.SOLVE,com.medslot.infrastructure.observation.Observation.Stage.SOLVE,
                tiered.report().status()==SolveStatus.FEASIBLE?com.medslot.infrastructure.observation.Observation.Outcome.OK:tiered.report().status()==SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN?com.medslot.infrastructure.observation.Observation.Outcome.REJECTED:com.medslot.infrastructure.observation.Observation.Outcome.UNKNOWN,com.medslot.infrastructure.observation.Observation.Reason.NONE,observationSolveStart,tiered.report().solutions().size());

            if (tiered.report().status() == SolveStatus.FEASIBLE && !tiered.report().solutions().isEmpty()) {
                // Two-layer verification: IndependentScheduleVerifier + FixedScheduleVerifier (full order) + patient hard rules!
                if (System.nanoTime() >= deadlineNanos) {
                    var rep = new SolveReport(SolveStatus.UNKNOWN, List.of(), false, tiered.report().nodesExplored(),
                        System.nanoTime() - t0, "BUDGET_EXHAUSTED_BEFORE_VERIFY");
                    lastTiered = new TieredResult(rep, tiered.profile(), "BUDGET_EXHAUSTED", tiered.degraded(),
                        "BUDGET_EXHAUSTED_BEFORE_VERIFY", tiered.escalations(), tiered.degradations());
                    break;
                }
                long observationVerifyStart=System.nanoTime();
                verified = verifyAllAgainstRawSnapshot(cfg, facts, windowStart, windowEnd, budgets,
                    constraints, institutionZone, snapDigest, built.domainId(), tiered.report().solutions(),
                    built.bindings(), movableItemIds == null);
                com.medslot.infrastructure.observation.Observation.emit(com.medslot.infrastructure.observation.Observation.Operation.VERIFY,com.medslot.infrastructure.observation.Observation.Stage.VERIFY,verified.isEmpty()?com.medslot.infrastructure.observation.Observation.Outcome.REJECTED:com.medslot.infrastructure.observation.Observation.Outcome.OK,com.medslot.infrastructure.observation.Observation.Reason.NONE,observationVerifyStart,verified.size());
                if (verified.size() >= constraints.topK() || !built.truncated()) {
                    break;
                }
            }
            if (!built.truncated()) {
                break;
            }
        }

        return new SolveFacadeResult(
            tenantId, orderId, cfg.revision(), cfg.patientId(), cfg.asOf(),
            windowStart, windowEnd, constraintDigest, snapDigest, lastBuilt.domainId(),
            usedRound, lastBuilt.truncated(), projStats, lastTiered, verified,
            lastBuilt.bindings(), cfg, facts, null);

        }
    }

    private record FPathResolution(Snapshot cfg, AuthorityFacts facts, ProjectionStats stats) {}

    private static FPathResolution resolveFPathSlices(
        IdentityService identity, Actor readerActor, UUID tenantId, ResourceSearchRequest.Request searchReq,
        SearchBudgets budgets, Snapshot cfg, AuthorityFacts facts,
        Instant windowStart, Instant windowEnd, UnitDayProjectionRetriever retriever
    ) {
        var unitIds = new LinkedHashSet<UUID>();
        for (var list : cfg.capacityUnits().values()) {
            for (var u : list) unitIds.add(u.id());
        }
        var utcDays = CanonicalHoldPlan.utcDaysCovered(cfg.readStart(), cfg.readEnd());
        var lookups = new ArrayList<SliceLookup>();
        for (UUID uid : unitIds) {
            for (LocalDate day : utcDays) {
                long targetVer = facts.occupancyDayVersions()
                    .getOrDefault(new OccupancyDayKey("UNIT", uid, day), 0L);
                // Sparse version 0 means zero historical allocations for this (unit, utcDay) -> known empty without Redis/PG scan!
                if (targetVer > 0L) {
                    lookups.add(new SliceLookup(
                        new SliceKey(tenantId, uid, day, DEFAULT_REDIS_DELTA_MICROS), targetVer));
                }
            }
        }
        RetrievalOutcome outcome = retriever.fetchSlices(lookups, DEFAULT_REDIS_HEAD_TTL_SEC);
        if (outcome.complete()) {
            // Reconstruct UNIT busy intervals strictly from the verified Redis slices (zero PG resource_allocation scan!)
            var exact = new ExactAvailability();
            var projectedBusy = new ArrayList<UnitBusy>();
            for (var e : outcome.slices().entrySet()) {
                SliceKey sk = e.getKey();
                DecodedSlice ds = e.getValue();
                Instant dayStart = sk.utcDay().atStartOfDay(ZoneOffset.UTC).toInstant();
                Instant dayEnd = sk.utcDay().plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
                List<TimeInterval> busy = exact.findWindows(
                    List.of(new TimeInterval(dayStart, dayEnd)), ds.freeSegments(), Duration.ofNanos(1000L));
                for (TimeInterval iv : busy) {
                    if (iv.start().isBefore(cfg.readEnd()) && iv.end().isAfter(cfg.readStart())) {
                        UUID synthAllocId = UUID.nameUUIDFromBytes((sk.unitId() + ":" + iv.start() + ":" + iv.end()).getBytes(StandardCharsets.UTF_8));
                        projectedBusy.add(new UnitBusy(tenantId, sk.unitId(), synthAllocId, iv.start(), iv.end(), true));
                    }
                }
            }
            AuthorityFacts enriched = new AuthorityFacts(
                facts.allocationsMeta(), projectedBusy,
                facts.patientBlocksMeta(), facts.patientBusy(),
                facts.actualUsageMeta(), facts.actualUsage(),
                facts.stockMeta(), facts.stockBalances(),
                facts.quotaMeta(), facts.quotaBalances(),
                facts.occupancyDayVersions(), facts.usageSubjectVersions());
            var st = new ProjectionStats(true, lookups.size(), outcome.stats().redisHits(),
                outcome.stats().singleFlightMerged(), outcome.stats().pgRebuilds(),
                outcome.stats().pgRebuilds() > 0 ? 1 : 0, 0);
            return new FPathResolution(cfg, enriched, st);
        }

        // Bounded single full-snapshot fallback on Redis down / corrupt / stale / incomplete (never mixes two snapshots!)
        record Pair(Snapshot c, AuthorityFacts f) {}
        var reloadReader = new AvailabilitySnapshotReader(new com.fasterxml.jackson.databind.ObjectMapper());
        Pair reloaded = identity.withReadOnlySnapshot(readerActor, tenantId, ctx -> {
            Snapshot c2 = reloadReader.read(ctx, searchReq, budgets);
            AuthorityFacts f2 = AuthorityFactsReader.readInSameSnapshot(ctx, c2, windowStart, windowEnd, false);
            return new Pair(c2, f2);
        });
        var st = new ProjectionStats(true, lookups.size(), outcome.stats().redisHits(),
            outcome.stats().singleFlightMerged(), outcome.stats().pgRebuilds(), 1, 1);
        return new FPathResolution(reloaded.c(), reloaded.f(), st);
    }

    private static ZoneId resolveInstitutionZone(Snapshot cfg, ZoneId explicitZone) {
        if (explicitZone != null) return explicitZone;
        ZoneId derived = null;
        for (FrozenRule rule : cfg.rulesByItem().values()) {
            if (rule.policy() != null && rule.policy().zoneId() != null && !rule.policy().zoneId().isBlank()) {
                ZoneId z = ZoneId.of(rule.policy().zoneId());
                if (derived == null) derived = z;
                else if (!derived.equals(z)) return null; // conflicting zones across items
            }
        }
        return derived; // null if no policy zone -> completeness gate returns UNKNOWN (never silent UTC!)
    }

    private static String checkCompleteness(Snapshot cfg, AuthorityFacts facts, EvaluationResult eval, ZoneId zone) {
        if (zone == null) return "MISSING_INSTITUTION_ZONE";
        if (cfg.intervalBudgetExceeded()) return "SNAPSHOT_INTERVAL_BUDGET_EXCEEDED";
        if (!eval.completeWithinRequest()) return "EVAL_INCOMPLETE_WITHIN_REQUEST";
        if ("UNKNOWN".equals(eval.status())) return "EVAL_STATUS_UNKNOWN:" + String.join(",", eval.reasons());
        if (!facts.allSourcesReady()) {
            return "AUTHORITY_SOURCE_NOT_READY:" + String.join(",", facts.nonReadySources());
        }
        return null;
    }

    private record BuiltDomain(
        OrderProblem problem,
        String domainId,
        Map<String, ChoiceBinding> bindings,
        boolean truncated,
        int totalOptions
    ) {}

    private static BuiltDomain buildFiniteDomain(
        Snapshot cfg, AuthorityFacts facts, EvaluationResult eval,
        Instant windowStart, Instant windowEnd, PatientConstraintInput constraints,
        ZoneId institutionZone, String constraintDigest, String snapDigest, int samplingRound, int perItemCap,
        Set<UUID> movableItemIds, WaitlistSolveContext waitlistCtx
    ) {
        Instant origin = windowStart;
        var balances = new LinkedHashMap<String, Long>();
        for (var sb : facts.stockBalances()) {
            balances.put("S/" + sb.consumableId(), sb.available());
        }
        var quotaBucketLookup = new HashMap<String, QuotaBalance>();
        for (var qb : facts.quotaBalances()) {
            balances.put("Q/" + qb.bucketId(), qb.generalAvailable());
            quotaBucketLookup.put(qb.kind().name() + "|" + qb.parentId() + "|" + qb.day(), qb);
        }

        // Collect patient busy boundaries for continuation-point generation (D-M03-06 §3.3)
        var patientBusyIntervals = new ArrayList<TimeInterval>();
        for (PatientBusy pb : facts.patientBusy()) {
            if (pb.active()) patientBusyIntervals.add(new TimeInterval(pb.start(), pb.end()));
        }

        // Group filtered hard start domains per (item, candidate)
        record CandidateWork(InternalCandidate cand, FrozenRule rule, List<TimeInterval> hardDomains,
                             Set<UUID> finalStaffIds, Set<UUID> finalEquipIds) {}
        var workByItem = new LinkedHashMap<UUID, List<CandidateWork>>();
        for (var rb : cfg.bindings()) {
            if (movableItemIds == null || movableItemIds.contains(rb.itemId())) {
                workByItem.put(rb.itemId(), new ArrayList<>());
            }
        }

        for (InternalCandidate cand : eval.candidates()) {
            if (movableItemIds != null && !movableItemIds.contains(cand.itemId())) continue;
            FrozenRule rule = cfg.rulesByItem().get(cand.itemId());
            if (rule == null || rule.durationSeconds() == null) continue;
            long durSec = rule.durationSeconds();

            // Extract post-substitution final resource IDs for hard/soft resource filtering
            var finalStaffIds = new LinkedHashSet<UUID>();
            var finalEquipIds = new LinkedHashSet<UUID>();
            for (ResourceSearchUnit u : cand.units()) {
                if ("STAFF".equals(u.resourceKind())) finalStaffIds.add(u.resourceId());
                else if ("EQUIPMENT".equals(u.resourceKind())) finalEquipIds.add(u.resourceId());
            }

            // Hard filter: requiredStaffIds / requiredEquipmentIds (empty set = impossible!)
            Set<UUID> reqStaff = constraints.requiredStaffIds().get(cand.itemId());
            if (reqStaff != null && (reqStaff.isEmpty() || Collections.disjoint(finalStaffIds, reqStaff))) continue;
            Set<UUID> reqEquip = constraints.requiredEquipmentIds().get(cand.itemId());
            if (reqEquip != null && (reqEquip.isEmpty() || Collections.disjoint(finalEquipIds, reqEquip))) continue;

            // Hard start domain S = remainingStartDomains ∩ allowedWindows(shrunk) ∩ (-∞, latestServiceEnd - dur]
            List<TimeInterval> hardStarts = cand.remainingStartDomains().stream()
                .map(d -> new TimeInterval(d.earliest(), d.latest().plusNanos(1000L))) // closed [e,l] -> half-open [e, l+1us)
                .toList();

            List<TimeInterval> allowedWin = constraints.perItemAllowedWindows().get(cand.itemId());
            if (allowedWin != null) {
                var shrunk = new ArrayList<TimeInterval>();
                for (TimeInterval w : allowedWin) {
                    Instant maxS = w.end().minusSeconds(durSec);
                    if (!maxS.isBefore(w.start())) {
                        shrunk.add(new TimeInterval(w.start(), maxS.plusNanos(1000L)));
                    }
                }
                hardStarts = shrunk.isEmpty() ? List.of() : intersectIntervals(hardStarts, shrunk);
            }
            if (constraints.latestServiceEnd() != null && !hardStarts.isEmpty()) {
                Instant maxS = constraints.latestServiceEnd().minusSeconds(durSec);
                if (maxS.isBefore(windowStart)) {
                    hardStarts = List.of();
                } else {
                    hardStarts = intersectIntervals(hardStarts, List.of(new TimeInterval(windowStart, maxS.plusNanos(1000L))));
                }
            }
            if (hardStarts.isEmpty()) continue;

            workByItem.get(cand.itemId()).add(new CandidateWork(cand, rule, hardStarts, finalStaffIds, finalEquipIds));
        }

        // Compute closed-segment DAG propagation bounds (earliestPossibleStart & latestPossibleStart per item)
        var earliestByItem = new HashMap<UUID, Instant>();
        var latestByItem = new HashMap<UUID, Instant>();
        for (var e : workByItem.entrySet()) {
            Instant minE = null, maxL = null;
            for (CandidateWork cw : e.getValue()) {
                for (TimeInterval iv : cw.hardDomains()) {
                    Instant s = iv.start();
                    Instant l = iv.end().minusNanos(1000L);
                    if (minE == null || s.isBefore(minE)) minE = s;
                    if (maxL == null || l.isAfter(maxL)) maxL = l;
                }
            }
            if (minE != null) earliestByItem.put(e.getKey(), minE);
            if (maxL != null) latestByItem.put(e.getKey(), maxL);
        }
        // Forward/backward fixed-point on closed bounds
        boolean changed = true;
        int iter = 0;
        while (changed && iter++ < cfg.bindings().size() + 2) {
            changed = false;
            for (OrderDependencyEdge dep : cfg.orderDependencies()) {
                FrozenRule preRule = cfg.rulesByItem().get(dep.prerequisiteItemId());
                Instant preMin = earliestByItem.get(dep.prerequisiteItemId());
                Instant sucMin = earliestByItem.get(dep.itemId());
                if (preRule != null && preMin != null && sucMin != null) {
                    Instant reqSucMin = preMin.plusSeconds(preRule.durationSeconds() + dep.minGapSeconds());
                    if (reqSucMin.isAfter(sucMin)) {
                        earliestByItem.put(dep.itemId(), reqSucMin);
                        changed = true;
                    }
                }
                Instant preMax = latestByItem.get(dep.prerequisiteItemId());
                Instant sucMax = latestByItem.get(dep.itemId());
                if (preRule != null && preMax != null && sucMax != null) {
                    Instant reqPreMax = sucMax.minusSeconds(preRule.durationSeconds() + dep.minGapSeconds());
                    if (reqPreMax.isBefore(preMax)) {
                        latestByItem.put(dep.prerequisiteItemId(), reqPreMax);
                        changed = true;
                    }
                }
            }
        }

        // Build concrete finite options with continuation points + round-robin expansion
        var optionsByItem = new LinkedHashMap<UUID, List<CandidateOption>>();
        for (UUID itemId : workByItem.keySet()) optionsByItem.put(itemId, new ArrayList<>());
        var bindings = new LinkedHashMap<String, ChoiceBinding>();
        int choiceSeq = 0;
        boolean truncated = false;
        int totalOptions = 0;
        int maxPerItem = Math.min(perItemCap, Math.max(1, TOTAL_OPTIONS_CAP / Math.max(1, cfg.bindings().size())));

        for (var entry : workByItem.entrySet()) {
            UUID itemId = entry.getKey();
            List<CandidateWork> works = entry.getValue();
            if (works.isEmpty()) continue;

            // Collect priority timestamps for this item (preferred window boundaries, patient busy continuations, DAG continuations)
            FrozenRule sampleRule = works.getFirst().rule();
            long durSec = sampleRule.durationSeconds();
            var pOff = sampleRule.offsets().get(OccupationResourceKind.PATIENT);
            var priorityPoints = new LinkedHashSet<Instant>();
            List<TimeInterval> prefWins = constraints.preferredWindows().get(itemId);
            if (prefWins != null) {
                for (TimeInterval pw : prefWins) {
                    priorityPoints.add(pw.start());
                    priorityPoints.add(pw.end().minusSeconds(durSec));
                }
            }
            for (TimeInterval pb : patientBusyIntervals) {
                // Exact continuation points right after or right before an existing patient block!
                priorityPoints.add(pb.end().plusSeconds(pOff.beforeSeconds()));
                priorityPoints.add(pb.start().minusSeconds(durSec + pOff.plannedAfterSeconds()));
            }
            for (OrderDependencyEdge dep : cfg.orderDependencies()) {
                if (dep.itemId().equals(itemId)) {
                    Instant preMin = earliestByItem.get(dep.prerequisiteItemId());
                    FrozenRule preRule = cfg.rulesByItem().get(dep.prerequisiteItemId());
                    if (preMin != null && preRule != null) {
                        priorityPoints.add(preMin.plusSeconds(preRule.durationSeconds() + dep.minGapSeconds()));
                    }
                }
            }

            // Round-robin across combinations so no single combination hogs the cap
            var sampleQueues = new ArrayList<Deque<Instant>>(works.size());
            Instant itemMinBound = earliestByItem.get(itemId);
            Instant itemMaxBound = latestByItem.get(itemId);
            for (CandidateWork cw : works) {
                var pts = new LinkedHashSet<Instant>();
                // §8.2: Inject exact microsecond witness start seeds (l - beta + 1us, r - alpha - 1us) FIRST for waitlist!
                if (waitlistCtx != null && !waitlistCtx.release().unitSpans().isEmpty()) {
                    var witnessPts = new LinkedHashSet<Instant>();
                    for (ResourceSearchUnit u : cw.cand().units()) {
                        List<TimeInterval> relSpans = waitlistCtx.release().unitSpans().get(u.unitId());
                        if (relSpans == null || relSpans.isEmpty()) continue;
                        List<TimeInterval> oldSpans = waitlistCtx.oldMovableUnitSpans() == null ? List.of()
                            : AppointmentChangeDiff.sortAndMerge(waitlistCtx.oldMovableUnitSpans().getOrDefault(u.unitId(), List.of()));
                        List<TimeInterval> relMinusOld = AppointmentChangeDiff.subtract(relSpans, oldSpans);
                        var ok = OccupationResourceKind.valueOf(u.resourceKind());
                        var off = cw.rule().offsets().get(ok);
                        long alphaUs = -off.beforeSeconds() * 1_000_000L;
                        long betaUs = (durSec + off.plannedAfterSeconds()) * 1_000_000L;
                        for (TimeInterval seg : relMinusOld) {
                            var ww = WaitlistMatching.witnessStartWindow(seg, alphaUs, betaUs);
                            if (ww.isEmpty()) continue;
                            for (TimeInterval iv : cw.hardDomains()) {
                                Instant ce = iv.start();
                                Instant cl = iv.end().minusNanos(1000L);
                                if (itemMinBound != null && cl.isBefore(itemMinBound)) continue;
                                if (itemMaxBound != null && ce.isAfter(itemMaxBound)) continue;
                                if (itemMinBound != null && itemMinBound.isAfter(ce)) ce = itemMinBound;
                                if (itemMaxBound != null && itemMaxBound.isBefore(cl)) cl = itemMaxBound;
                                if (ce.isAfter(cl)) continue;
                                Instant wLo = ww.get().start().isAfter(ce) ? ww.get().start() : ce;
                                Instant wHi = ww.get().end().minusNanos(1000L).isBefore(cl) ? ww.get().end().minusNanos(1000L) : cl;
                                if (!wLo.isAfter(wHi)) {
                                    witnessPts.add(wLo);
                                    witnessPts.add(wHi);
                                }
                            }
                        }
                    }
                    pts.addAll(witnessPts);
                }
                for (TimeInterval iv : cw.hardDomains()) {
                    Instant e = iv.start();
                    Instant l = iv.end().minusNanos(1000L);
                    if (itemMinBound != null && l.isBefore(itemMinBound)) continue;
                    if (itemMaxBound != null && e.isAfter(itemMaxBound)) continue;
                    Instant ce = (itemMinBound != null && itemMinBound.isAfter(e)) ? itemMinBound : e;
                    Instant cl = (itemMaxBound != null && itemMaxBound.isBefore(l)) ? itemMaxBound : l;
                    if (ce.isAfter(cl)) continue;

                    pts.add(ce);
                    pts.add(cl);
                    for (Instant pp : priorityPoints) {
                        if (!pp.isBefore(ce) && !pp.isAfter(cl)) pts.add(pp);
                    }
                    // Bisection fill for larger intervals
                    long spanUs = Duration.between(ce, cl).toNanos() / 1000L;
                    if (spanUs >= 2_000_000L) {
                        pts.add(ce.plusNanos((spanUs / 2) * 1000L));
                        if (perItemCap > ROUND1_PER_ITEM_CAP && spanUs >= 4_000_000L) {
                            pts.add(ce.plusNanos((spanUs / 4) * 1000L));
                            pts.add(ce.plusNanos((3 * spanUs / 4) * 1000L));
                        }
                    }
                }
                sampleQueues.add(new ArrayDeque<>(pts));
            }

            var rb = cfg.bindings().stream().filter(x -> x.itemId().equals(itemId)).findFirst().orElseThrow();
            boolean anyLeft = true;
            while (anyLeft && optionsByItem.get(itemId).size() < maxPerItem && totalOptions < TOTAL_OPTIONS_CAP) {
                anyLeft = false;
                for (int wi = 0; wi < works.size(); wi++) {
                    if (optionsByItem.get(itemId).size() >= maxPerItem || totalOptions >= TOTAL_OPTIONS_CAP) {
                        truncated = true;
                        break;
                    }
                    Deque<Instant> q = sampleQueues.get(wi);
                    if (q.isEmpty()) continue;
                    anyLeft = true;
                    Instant sStart = q.pollFirst();
                    CandidateWork cw = works.get(wi);
                    FrozenRule rule = cw.rule();
                    Instant sEnd = sStart.plusSeconds(durSec);
                    LocalDate instStartDay = sStart.atZone(institutionZone).toLocalDate();
                    LocalDate instEndDay = sEnd.minusNanos(1000L).atZone(institutionZone).toLocalDate();
                    if (constraints.sameDayRequired() && !instStartDay.equals(instEndDay)) continue;

                    Instant pStart = sStart.minusSeconds(pOff.beforeSeconds());
                    Instant pEnd = sEnd.plusSeconds(pOff.plannedAfterSeconds());
                    ZoneId policyZone = (rule.policy() != null && rule.policy().zoneId() != null)
                        ? ZoneId.of(rule.policy().zoneId()) : institutionZone;
                    LocalDate policyDay = sStart.atZone(policyZone).toLocalDate();

                    var unitSpans = new LinkedHashMap<String, IntervalMicros>();
                    var unitIntervals = new LinkedHashMap<UUID, Instant[]>();
                    var resVersions = new ArrayList<ResourceVersion>();
                    var quotaExps = new ArrayList<QuotaExpectation>();
                    var quotaBucketIds = new LinkedHashSet<UUID>();
                    var consumableIds = new LinkedHashSet<UUID>();
                    var demands = new LinkedHashMap<String, Long>();

                    boolean missingBucket = false;
                    for (ResourceSearchUnit u : cw.cand().units()) {
                        CalendarResourceKind ck = CalendarResourceKind.valueOf(u.resourceKind());
                        OccupationResourceKind ok = OccupationResourceKind.valueOf(u.resourceKind());
                        var off = rule.offsets().get(ok);
                        Instant uStart = sStart.minusSeconds(off.beforeSeconds());
                        Instant uEnd = sEnd.plusSeconds(off.plannedAfterSeconds());
                        unitSpans.put(u.unitId().toString(), new IntervalMicros(relUs(origin, uStart), relUs(origin, uEnd)));
                        unitIntervals.put(u.unitId(), new Instant[]{uStart, uEnd});

                        long rVer = switch (ck) {
                            case EQUIPMENT -> cfg.equipment().get(u.resourceId()).version();
                            case ROOM -> cfg.rooms().get(u.resourceId()).version();
                            case STAFF -> cfg.staff().get(u.resourceId()).resourceVersion();
                        };
                        resVersions.add(new ResourceVersion(ck, u.resourceId(), rVer));

                        var qb = quotaBucketLookup.get(u.resourceKind() + "|" + u.resourceId() + "|" + policyDay);
                        if (qb == null) { missingBucket = true; break; }
                        quotaExps.add(new QuotaExpectation(qb.bucketId(), qb.definitionVersion()));
                        quotaBucketIds.add(qb.bucketId());
                        demands.merge("Q/" + qb.bucketId(), 1L, Long::sum);
                    }
                    if (missingBucket) continue;

                    for (var cn : rule.consumableNeeds()) {
                        consumableIds.add(cn.consumableId());
                        demands.merge("S/" + cn.consumableId(), (long) cn.quantity(), Long::sum);
                        var qb = quotaBucketLookup.get("CONSUMABLE|" + cn.consumableId() + "|" + policyDay);
                        if (qb != null) {
                            quotaExps.add(new QuotaExpectation(qb.bucketId(), qb.definitionVersion()));
                            quotaBucketIds.add(qb.bucketId());
                            demands.merge("Q/" + qb.bucketId(), (long) cn.quantity(), Long::sum);
                        }
                    }

                    // Soft penalty p(c) = sum of unmatched preference predicates (each 0 or 1)
                    int softPenalty = computeSoftPenalty(itemId, cw.finalStaffIds(), cw.finalEquipIds(), sStart, sEnd, constraints);

                    String cid = "c" + (++choiceSeq);
                    var opt = new CandidateOption(
                        cid, itemId.toString(), relUs(origin, sStart), durSec * 1_000_000L,
                        instStartDay, instEndDay,
                        new IntervalMicros(relUs(origin, pStart), relUs(origin, pEnd)),
                        unitSpans, demands, softPenalty);
                    optionsByItem.get(itemId).add(opt);
                    totalOptions++;

                    bindings.put(cid, new ChoiceBinding(cid, itemId, rb.ruleRef(), rb.ruleDigest(),
                        cw.cand().combinationId(), cw.cand().substitutions(), cw.cand().units(),
                        sStart, sEnd, pStart, pEnd, unitIntervals, resVersions, quotaExps,
                        consumableIds, quotaBucketIds));
                }
            }
            for (Deque<Instant> q : sampleQueues) {
                if (!q.isEmpty()) truncated = true;
            }
        }

        var tasks = new ArrayList<TaskSpec>();
        for (var e : optionsByItem.entrySet()) tasks.add(new TaskSpec(e.getKey().toString(), e.getValue()));
        var edges = cfg.orderDependencies().stream()
            .filter(d -> movableItemIds == null
                || (movableItemIds.contains(d.prerequisiteItemId()) && movableItemIds.contains(d.itemId())))
            .map(d -> new DagEdge(d.prerequisiteItemId().toString(), d.itemId().toString(), d.minGapSeconds() * 1_000_000L))
            .toList();

        String domainId = computeDomainId(snapDigest, constraintDigest, samplingRound, tasks, bindings);
        WaitlistSolveSpec wlSpec = null;
        if (waitlistCtx != null) {
            var witnessChoiceIds = new LinkedHashSet<String>();
            for (var be : bindings.entrySet()) {
                String cid = be.getKey();
                ChoiceBinding b = be.getValue();
                boolean hitsUnit = false;
                for (var ue : b.unitIntervals().entrySet()) {
                    List<TimeInterval> relSpans = waitlistCtx.release().unitSpans().get(ue.getKey());
                    if (relSpans == null || relSpans.isEmpty()) continue;
                    List<TimeInterval> oldSpans = waitlistCtx.oldMovableUnitSpans() == null ? List.of()
                        : AppointmentChangeDiff.sortAndMerge(waitlistCtx.oldMovableUnitSpans().getOrDefault(ue.getKey(), List.of()));
                    List<TimeInterval> added = AppointmentChangeDiff.subtract(
                        List.of(new TimeInterval(ue.getValue()[0], ue.getValue()[1])), oldSpans);
                    if (!AppointmentChangeDiff.intersect(added, relSpans).isEmpty()) {
                        hitsUnit = true;
                        break;
                    }
                }
                if (hitsUnit) witnessChoiceIds.add(cid);
            }
            var relThresholds = new LinkedHashMap<String, Long>();
            for (var qe : waitlistCtx.release().quantities().entrySet()) {
                if (qe.getValue() <= 0L) continue;
                String prefix = "STOCK".equals(qe.getKey().kind()) ? "S/" : "Q/";
                long oldQty = waitlistCtx.oldMovableQuantities() == null ? 0L
                    : waitlistCtx.oldMovableQuantities().getOrDefault(qe.getKey(), 0L);
                relThresholds.put(prefix + qe.getKey().bucketId(), Math.addExact(oldQty, 1L));
            }
            ImprovementSpec impSpec = null;
            WaitlistImprovementInput wi = waitlistCtx.improvement();
            if (wi != null && wi.mode() == ImprovementMode.EARLIER) {
                var oldStartsRel = new LinkedHashMap<String, Long>();
                for (var oe : wi.oldStartByItem().entrySet()) {
                    oldStartsRel.put(oe.getKey().toString(), relUs(origin, oe.getValue()));
                }
                impSpec = ImprovementSpec.earlier(oldStartsRel);
            } else if (wi != null && wi.mode() == ImprovementMode.BETTER) {
                long fixedEndRel = wi.fixedMaxServiceEnd() == null ? Long.MIN_VALUE : relUs(origin, wi.fixedMaxServiceEnd());
                var fixedSpansRel = wi.fixedPatientSpans().stream()
                    .map(iv -> new IntervalMicros(relUs(origin, iv.start()), relUs(origin, iv.end())))
                    .toList();
                impSpec = ImprovementSpec.better(
                    wi.oldSoftPenaltyP0(),
                    relUs(origin, wi.oldMaxServiceEndH0()),
                    wi.oldPatientGapUsW0(),
                    fixedEndRel,
                    fixedSpansRel);
            }
            wlSpec = new WaitlistSolveSpec(witnessChoiceIds, relThresholds, impSpec);
            // Bind waitlist witness & improvement spec into domainId (§8.2)
            var enc = new CanonicalEncoder("wl-domain-v2").field("base", domainId);
            enc.field("wCount", String.valueOf(witnessChoiceIds.size()));
            for (String w : witnessChoiceIds) enc.field("w", w);
            for (var rt : relThresholds.entrySet()) enc.field("rb", rt.getKey() + "=" + rt.getValue());
            if (impSpec != null) enc.field("imp", impSpec.mode().name());
            domainId = enc.sha256Hex();
        }
        var problem = new OrderProblem(domainId, tasks, edges, balances, constraints.strictSameDay(),
            0L, relUs(origin, windowEnd), wlSpec);
        return new BuiltDomain(problem, domainId, Collections.unmodifiableMap(bindings), truncated, totalOptions);
    }

    private static int computeSoftPenalty(UUID itemId, Set<UUID> finalStaffIds, Set<UUID> finalEquipIds,
                                          Instant sStart, Instant sEnd, PatientConstraintInput c) {
        int p = 0;
        Set<UUID> prefStaff = c.preferredStaffIds().get(itemId);
        if (prefStaff != null && !prefStaff.isEmpty() && Collections.disjoint(finalStaffIds, prefStaff)) p++;
        Set<UUID> prefEquip = c.preferredEquipmentIds().get(itemId);
        if (prefEquip != null && !prefEquip.isEmpty() && Collections.disjoint(finalEquipIds, prefEquip)) p++;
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

    private static List<VerifiedCandidate> verifyAllAgainstRawSnapshot(
        Snapshot cfg, AuthorityFacts facts, Instant windowStart, Instant windowEnd,
        SearchBudgets budgets, PatientConstraintInput constraints, ZoneId institutionZone,
        String snapDigest, String domainId, List<ScheduleWitness> witnesses, Map<String, ChoiceBinding> bindings,
        boolean runFullFixedVerifier
    ) {
        var verified = new ArrayList<VerifiedCandidate>(witnesses.size());
        int rank = 0;
        for (ScheduleWitness w : witnesses) {
            rank++;
            var itemAssignments = new ArrayList<FixedScheduleVerifier.ItemAssignment>(w.chosenByTask().size());
            var byItem = new LinkedHashMap<UUID, ChoiceBinding>();
            var allowedSubs = new LinkedHashSet<ResourceSearchRequest.Substitution>();
            LocalDate firstInstDay = null;

            for (var e : w.chosenByTask().entrySet()) {
                ChoiceBinding b = bindings.get(e.getValue().choiceId());
                if (b == null) {
                    throw new IllegalStateException("VERIFICATION_FAILED: missing binding for " + e.getValue().choiceId());
                }
                byItem.put(b.itemId(), b);
                // Re-verify patient hard constraints directly against binding
                if (constraints.latestServiceEnd() != null && b.serviceEnd().isAfter(constraints.latestServiceEnd())) {
                    throw new IllegalStateException("VERIFICATION_FAILED: exceeds latestServiceEnd");
                }
                LocalDate d = b.serviceStart().atZone(institutionZone).toLocalDate();
                if (firstInstDay == null) firstInstDay = d;
                else if (constraints.strictSameDay() && !firstInstDay.equals(d)) {
                    throw new IllegalStateException("VERIFICATION_FAILED: strictSameDay violated");
                }

                var subs = b.substitutions().stream()
                    .map(s -> new ResourceSearchRequest.Substitution(
                        b.combinationId(), CalendarResourceKind.valueOf(s.resourceKind()), s.sourceId(), s.targetId()))
                    .toList();
                allowedSubs.addAll(subs);
                var unitChoices = b.units().stream()
                    .map(u -> new FixedScheduleVerifier.UnitChoice(
                        CalendarResourceKind.valueOf(u.resourceKind()), u.resourceId(), u.unitId()))
                    .toList();
                itemAssignments.add(new FixedScheduleVerifier.ItemAssignment(
                    b.itemId(), b.ruleRef(), b.ruleDigest(), b.combinationId(), subs, unitChoices, b.serviceStart()));
            }

            if (runFullFixedVerifier) {
                var schedInput = new FixedScheduleVerifier.ScheduleInput(
                    cfg.tenantId(), cfg.orderId(), cfg.revision(), cfg.patientId(),
                    windowStart, windowEnd, List.copyOf(allowedSubs), itemAssignments,
                    FixedScheduleVerifier.ExpectedVersions.empty());
                var fRes = FixedScheduleVerifier.verify(cfg, facts, schedInput, budgets);
                if (fRes.outcome() != FixedScheduleVerifier.Outcome.VALID) {
                    throw new IllegalStateException("FIXED_SCHEDULE_VERIFIER_REJECTED: outcome=" + fRes.outcome()
                        + " violations=" + fRes.violations() + " missing=" + fRes.missingSources());
                }
            }
            verified.add(new VerifiedCandidate(rank, domainId, snapDigest, w.canonicalKey(), w.objective(), w, byItem));
        }
        return List.copyOf(verified);
    }

    /** Deterministic length-prefixed SHA-256 constraintDigest (D-M04-01A §3, zero toString()). */
    public static String computeConstraintDigest(PatientConstraintInput c, ZoneId institutionZone) {
        var enc = new CanonicalEncoder("constraint-v3");
        enc.field("zone", institutionZone == null ? null : institutionZone.getId());
        enc.fieldLong("topK", (long) c.topK());
        enc.fieldBool("sameDayRequired", c.sameDayRequired());
        enc.fieldBool("allowCrossDay", c.allowCrossDay());
        enc.fieldInstantMicros("latestServiceEnd", c.latestServiceEnd());
        encodeIntervalMap(enc, "allowedWin", c.perItemAllowedWindows());
        encodeUuidSetMap(enc, "reqStaff", c.requiredStaffIds());
        encodeUuidSetMap(enc, "reqEquip", c.requiredEquipmentIds());
        encodeUuidSetMap(enc, "prefStaff", c.preferredStaffIds());
        encodeUuidSetMap(enc, "prefEquip", c.preferredEquipmentIds());
        encodeIntervalMap(enc, "prefWin", c.preferredWindows());
        var subs = new ArrayList<>(c.allowedSubstitutions());
        subs.sort(Comparator.comparing((ResourceSearchRequest.Substitution s) -> s.combinationId().toString().toLowerCase(Locale.ROOT))
            .thenComparing(s -> s.resourceKind().name())
            .thenComparing(s -> s.sourceId().toString().toLowerCase(Locale.ROOT))
            .thenComparing(s -> s.targetId().toString().toLowerCase(Locale.ROOT)));
        enc.fieldLong("subCount", (long) subs.size());
        for (var s : subs) {
            enc.fieldUuid("sc", s.combinationId()).field("sk", s.resourceKind().name())
                .fieldUuid("ss", s.sourceId()).fieldUuid("st", s.targetId());
        }
        return enc.sha256Hex();
    }

    private static void encodeIntervalMap(CanonicalEncoder enc, String tag, Map<UUID, List<TimeInterval>> map) {
        var keys = new ArrayList<>(map.keySet());
        keys.sort(Comparator.comparing(u -> u.toString().toLowerCase(Locale.ROOT)));
        enc.fieldLong(tag + ".n", (long) keys.size());
        for (UUID k : keys) {
            enc.fieldUuid(tag + ".k", k);
            var ivs = new ArrayList<>(map.get(k));
            ivs.sort(Comparator.comparing(TimeInterval::start).thenComparing(TimeInterval::end));
            enc.fieldLong(tag + ".vn", (long) ivs.size());
            for (TimeInterval iv : ivs) {
                enc.fieldInstantMicros(tag + ".s", iv.start()).fieldInstantMicros(tag + ".e", iv.end());
            }
        }
    }

    private static void encodeUuidSetMap(CanonicalEncoder enc, String tag, Map<UUID, Set<UUID>> map) {
        var keys = new ArrayList<>(map.keySet());
        keys.sort(Comparator.comparing(u -> u.toString().toLowerCase(Locale.ROOT)));
        enc.fieldLong(tag + ".n", (long) keys.size());
        for (UUID k : keys) {
            enc.fieldUuid(tag + ".k", k);
            var vals = new ArrayList<>(map.get(k));
            vals.sort(Comparator.comparing(u -> u.toString().toLowerCase(Locale.ROOT)));
            enc.fieldLong(tag + ".vn", (long) vals.size());
            for (UUID v : vals) enc.fieldUuid(tag + ".v", v);
        }
    }

    /** Deterministic length-prefixed SHA-256 snapshotDigest including window, halo, rules, resources, and all 5 facts. */
    private static String computeSnapshotDigest(Snapshot cfg, AuthorityFacts facts,
                                                Instant windowStart, Instant windowEnd, ZoneId zone) {
        var enc = new CanonicalEncoder("snapshot-v3");
        enc.fieldUuid("tenant", cfg.tenantId())
            .fieldUuid("patient", cfg.patientId())
            .fieldUuid("order", cfg.orderId())
            .fieldLong("rev", cfg.revision())
            .fieldInstantMicros("ws", windowStart)
            .fieldInstantMicros("we", windowEnd)
            .fieldInstantMicros("rs", cfg.readStart())
            .fieldInstantMicros("re", cfg.readEnd())
            .field("zone", zone == null ? null : zone.getId());

        var rbs = new ArrayList<>(cfg.bindings());
        rbs.sort(Comparator.comparing(rb -> rb.itemId().toString().toLowerCase(Locale.ROOT)));
        enc.fieldLong("rb.n", (long) rbs.size());
        for (var rb : rbs) {
            enc.fieldUuid("rb.i", rb.itemId()).fieldUuid("rb.r", rb.ruleRef())
                .field("rb.d", rb.ruleDigest()).fieldLong("rb.v", rb.sourceVersion());
        }
        var eqs = new ArrayList<>(cfg.equipment().values());
        eqs.sort(Comparator.comparing(e -> e.id().toString().toLowerCase(Locale.ROOT)));
        for (var eq : eqs) enc.fieldUuid("eq.i", eq.id()).fieldLong("eq.v", eq.version()).field("eq.s", eq.operatingStatus());
        var rms = new ArrayList<>(cfg.rooms().values());
        rms.sort(Comparator.comparing(r -> r.id().toString().toLowerCase(Locale.ROOT)));
        for (var rm : rms) enc.fieldUuid("rm.i", rm.id()).fieldLong("rm.v", rm.version()).field("rm.s", rm.operatingStatus());
        var sts = new ArrayList<>(cfg.staff().values());
        sts.sort(Comparator.comparing(s -> s.resourceId().toString().toLowerCase(Locale.ROOT)));
        for (var st : sts) {
            enc.fieldUuid("st.i", st.resourceId()).fieldLong("st.rv", st.resourceVersion())
                .fieldLong("st.mv", st.memberVersion()).fieldBool("st.a", st.memberActive()).field("st.s", st.operatingStatus());
        }
        var sbs = new ArrayList<>(facts.stockBalances());
        sbs.sort(Comparator.comparing(s -> s.consumableId().toString().toLowerCase(Locale.ROOT)));
        for (var sb : sbs) enc.fieldUuid("sb.i", sb.consumableId()).fieldLong("sb.v", sb.version());
        var qbs = new ArrayList<>(facts.quotaBalances());
        qbs.sort(Comparator.comparing(q -> q.bucketId().toString().toLowerCase(Locale.ROOT)));
        for (var qb : qbs) {
            enc.fieldUuid("qb.i", qb.bucketId()).fieldLong("qb.dv", qb.definitionVersion()).fieldLong("qb.uv", qb.usageVersion());
        }
        var sortedOcc = new TreeMap<OccupancyDayKey, Long>(OccupancyDayKey.ORDER);
        sortedOcc.putAll(facts.occupancyDayVersions());
        for (var e : sortedOcc.entrySet()) {
            enc.field("od.k", e.getKey().subjectKind()).fieldUuid("od.i", e.getKey().subjectId())
                .field("od.d", e.getKey().utcDay().toString()).fieldLong("od.v", e.getValue());
        }
        var sortedUsg = new TreeMap<UsageSubjectKey, Long>(UsageSubjectKey.ORDER);
        sortedUsg.putAll(facts.usageSubjectVersions());
        for (var e : sortedUsg.entrySet()) {
            enc.field("us.k", e.getKey().subjectKind()).fieldUuid("us.i", e.getKey().subjectId())
                .fieldLong("us.v", e.getValue());
        }
        return enc.sha256Hex();
    }

    /** Deterministic length-prefixed SHA-256 domainId binding snapshot, constraints, round, and absolute option mappings. */
    private static String computeDomainId(String snapDigest, String constraintDigest, int round,
                                          List<TaskSpec> tasks, Map<String, ChoiceBinding> bindings) {
        var enc = new CanonicalEncoder("domain-v3");
        enc.field("snap", snapDigest).field("cons", constraintDigest).fieldLong("round", (long) round);
        var sortedTasks = new ArrayList<>(tasks);
        sortedTasks.sort(Comparator.comparing(TaskSpec::taskId));
        enc.fieldLong("t.n", (long) sortedTasks.size());
        for (TaskSpec t : sortedTasks) {
            enc.field("t.i", t.taskId());
            var opts = new ArrayList<>(t.options());
            opts.sort(Comparator.comparing(CandidateOption::choiceId));
            enc.fieldLong("o.n", (long) opts.size());
            for (CandidateOption o : opts) {
                ChoiceBinding b = bindings.get(o.choiceId());
                enc.field("o.c", o.choiceId()).fieldLong("o.p", (long) o.softPenalty());
                if (b != null) {
                    enc.fieldUuid("b.comb", b.combinationId())
                        .fieldInstantMicros("b.s", b.serviceStart())
                        .fieldInstantMicros("b.e", b.serviceEnd());
                    var us = new ArrayList<>(b.units());
                    us.sort(Comparator.comparing(ResourceSearchUnit::resourceKind)
                        .thenComparing(u -> u.resourceId().toString().toLowerCase(Locale.ROOT))
                        .thenComparing(u -> u.unitId().toString().toLowerCase(Locale.ROOT)));
                    for (var u : us) {
                        enc.field("u.k", u.resourceKind()).fieldUuid("u.r", u.resourceId()).fieldUuid("u.u", u.unitId());
                    }
                }
            }
        }
        return enc.sha256Hex();
    }

    private static List<TimeInterval> intersectIntervals(List<TimeInterval> a, List<TimeInterval> b) {
        var out = new ArrayList<TimeInterval>();
        for (TimeInterval ia : a) {
            for (TimeInterval ib : b) {
                Instant s = ia.start().isAfter(ib.start()) ? ia.start() : ib.start();
                Instant e = ia.end().isBefore(ib.end()) ? ia.end() : ib.end();
                if (s.isBefore(e)) out.add(new TimeInterval(s, e));
            }
        }
        out.sort(Comparator.comparing(TimeInterval::start).thenComparing(TimeInterval::end));
        return out;
    }

    private static long relUs(Instant origin, Instant t) {
        Duration d = Duration.between(origin, t);
        return Math.addExact(Math.multiplyExact(d.getSeconds(), 1_000_000L), d.getNano() / 1000L);
    }
}
