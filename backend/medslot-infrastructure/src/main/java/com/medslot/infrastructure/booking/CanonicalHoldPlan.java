package com.medslot.infrastructure.booking;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.infrastructure.availability.AvailabilityFacts.OccupancyDayKey;
import com.medslot.infrastructure.availability.AvailabilityFacts.UsageSubjectKey;
import com.medslot.infrastructure.availability.AvailabilitySnapshot.ResourceKey;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import java.time.*;
import java.util.*;

/**
 * Deterministic canonical encoding v1, SHA-256 plan/request digests, and domain types for the
 * isolated Phase II internal hold transaction baseline (r3 §8.4).
 */
public final class CanonicalHoldPlan {
    private static final ObjectMapper CANONICAL_MAPPER = new ObjectMapper();

    private CanonicalHoldPlan() {}

    public enum ErrorCode {
        CONFLICT,
        STALE,
        INVALID_STATE,
        RESOURCE_CONFLICT,
        USAGE_BUSY,
        DEPENDENCY_NOT_READY,
        CLOCK_UNCERTAIN,
        SOURCE_NOT_READY,
        INSUFFICIENT_STOCK,
        INSUFFICIENT_QUOTA,
        IDEMPOTENCY_KEY_REUSED,
        LIMIT_EXCEEDED,
        HOLD_COOLDOWN,
        PLAN_EXPIRED,
        UNAUTHORIZED,
        MISSING_ACTUAL_USAGE,
        RETRYABLE_LOCK_FAILURE,
        INVALID_INPUT
    }

    public static final class HoldException extends RuntimeException {
        private final ErrorCode code;
        private Instant retryAt;
        public HoldException(ErrorCode code, String message) {
            super(message);
            this.code = Objects.requireNonNull(code);
        }
        public HoldException(ErrorCode code, String message, Throwable cause) {
            super(message, cause);
            this.code = Objects.requireNonNull(code);
        }
        public ErrorCode code() { return code; }
        public Instant retryAt() { return retryAt; }
        public HoldException(Instant retryAt) { this(ErrorCode.HOLD_COOLDOWN,"Repeated unconfirmed holds; retry at " + retryAt + "; OFFLINE_SERVICE_DESK"); this.retryAt=Objects.requireNonNull(retryAt); }
    }

    public record PlanItem(
        UUID itemId,
        UUID ruleRef,
        String ruleDigest,
        UUID combinationId,
        List<ResourceSubstitution> substitutions,
        List<ResourceUnitChoice> units,
        List<ResourceVersion> resourceVersions,
        List<QuotaExpectation> quotaExpectations,
        Instant serviceStart
    ) {}

    public record ExpectedFactVersions(
        Map<UUID, Long> stockBalanceVersions,
        Map<UUID, Long> quotaUsageVersions,
        Map<OccupancyDayKey, Long> occupancyDayVersions,
        Map<UsageSubjectKey, Long> usageSubjectVersions
    ) {
        public ExpectedFactVersions(
            Map<UUID, Long> stockBalanceVersions,
            Map<UUID, Long> quotaUsageVersions,
            Map<OccupancyDayKey, Long> occupancyDayVersions
        ) {
            this(stockBalanceVersions, quotaUsageVersions, occupancyDayVersions, Map.of());
        }
        public static ExpectedFactVersions empty() {
            return new ExpectedFactVersions(Map.of(), Map.of(), Map.of(), Map.of());
        }
    }

    /** v3 cryptographic domain bindings attached to persisted schedule_plan rows (D-M04-01A §3). */
    public record V3Binding(String constraintDigest, String snapshotDigest, String domainId) {
        public V3Binding {
            if (constraintDigest == null || !constraintDigest.matches("[0-9a-f]{64}")
                || snapshotDigest == null || !snapshotDigest.matches("[0-9a-f]{64}")
                || domainId == null || !domainId.matches("[0-9a-f]{64}")) {
                throw new HoldException(ErrorCode.INVALID_INPUT, "invalid v3 digest binding");
            }
        }
    }

    public record TrustedCandidatePlan(
        UUID tenantId,
        UUID principalId,
        UUID patientId,
        UUID orderId,
        long expectedRevision,
        UUID planId,
        Instant planExpiresAt,
        Instant windowStart,
        Instant windowEnd,
        List<ResourceSubstitution> allowedSubstitutions,
        List<PlanItem> items,
        ExpectedFactVersions expectedFactVersions,
        V3Binding v3Binding
    ) {
        /** Backward-compatible v2 constructor for legacy internal tests & v2 receipts. */
        public TrustedCandidatePlan(
            UUID tenantId, UUID principalId, UUID patientId, UUID orderId, long expectedRevision,
            UUID planId, Instant planExpiresAt, Instant windowStart, Instant windowEnd,
            List<ResourceSubstitution> allowedSubstitutions, List<PlanItem> items,
            ExpectedFactVersions expectedFactVersions
        ) {
            this(tenantId, principalId, patientId, orderId, expectedRevision, planId, planExpiresAt,
                windowStart, windowEnd, allowedSubstitutions, items, expectedFactVersions, null);
        }
    }

    /** Selection command only carries planId, planDigest, and idempotencyKey; never patient/quantities/auth flags. */
    public record HoldCommand(UUID planId, String planDigest, UUID idempotencyKey) {
        public HoldCommand {
            if (planId == null || planDigest == null || !planDigest.matches("[0-9a-f]{64}") || idempotencyKey == null) {
                throw new HoldException(ErrorCode.INVALID_INPUT, "invalid hold command");
            }
        }
    }

    public record HoldPolicy(Duration ttl, int maxActiveHoldsPerPatient) {
        public HoldPolicy {
            if (ttl == null || ttl.isZero() || ttl.isNegative() || maxActiveHoldsPerPatient < 1) {
                throw new IllegalArgumentException("invalid hold policy");
            }
        }
        public static HoldPolicy testBaselineDefault() {
            return new HoldPolicy(Duration.ofSeconds(120), 2);
        }
    }

    public record HoldResult(
        UUID holdId,
        UUID tenantId,
        UUID orderId,
        long orderRevision,
        UUID planId,
        String planDigest,
        Instant createdAt,
        Instant expiresAt,
        String currentState,
        long currentVersion,
        boolean replayed
    ) {}

    public static long toEpochMicros(Instant instant) {
        if (instant == null || instant.getNano() % 1000 != 0) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "finite microsecond timestamp required");
        }
        return Math.addExact(Math.multiplyExact(instant.getEpochSecond(), 1_000_000L), instant.getNano() / 1000L);
    }

    public static Instant truncateToMicros(Instant instant) {
        return instant.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    }

    /** Computes all distinct UTC dates touched by half-open [start, end), so midnight end does not add the next day. */
    public static List<LocalDate> utcDaysCovered(Instant start, Instant end) {
        if (start == null || end == null || !start.isBefore(end)) {
            throw new IllegalArgumentException("invalid half-open interval");
        }
        LocalDate first = start.atOffset(ZoneOffset.UTC).toLocalDate();
        LocalDate last = end.minusNanos(1000).atOffset(ZoneOffset.UTC).toLocalDate();
        var days = new ArrayList<LocalDate>();
        for (LocalDate d = first; !d.isAfter(last); d = d.plusDays(1)) {
            days.add(d);
        }
        return days;
    }

    /**
     * Deterministic canonical JSON v2 (r4 §9.1): fixed field order, lowercase UUIDs, integer UTC micros,
     * sorted sets, and FULL version vectors (resourceVersions, quotaExpectations, stockBalanceVersions,
     * quotaUsageVersions, occupancyDayVersions, usageSubjectVersions). Rejects duplicates or missing vectors.
     */
    public static String sha256Hex(String input) {
        try {
            var md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest(input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var sb = new StringBuilder(64);
            for (byte b : dig) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static String canonicalJson(TrustedCandidatePlan plan) {
        if (plan == null || plan.tenantId() == null || plan.principalId() == null || plan.patientId() == null
            || plan.orderId() == null || plan.expectedRevision() < 1 || plan.planId() == null
            || plan.planExpiresAt() == null || plan.windowStart() == null || plan.windowEnd() == null
            || !plan.windowStart().isBefore(plan.windowEnd()) || plan.items() == null || plan.items().isEmpty()
            || plan.expectedFactVersions() == null) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "malformed candidate plan");
        }
        var root = new LinkedHashMap<String, Object>();
        root.put("version", plan.v3Binding() != null ? "v3" : "v2");
        if (plan.v3Binding() != null) {
            root.put("constraintDigest", plan.v3Binding().constraintDigest());
            root.put("snapshotDigest", plan.v3Binding().snapshotDigest());
            root.put("domainId", plan.v3Binding().domainId());
        }
        root.put("tenantId", plan.tenantId().toString().toLowerCase(Locale.ROOT));
        root.put("principalId", plan.principalId().toString().toLowerCase(Locale.ROOT));
        root.put("patientId", plan.patientId().toString().toLowerCase(Locale.ROOT));
        root.put("orderId", plan.orderId().toString().toLowerCase(Locale.ROOT));
        root.put("expectedRevision", plan.expectedRevision());
        root.put("planId", plan.planId().toString().toLowerCase(Locale.ROOT));
        root.put("planExpiresAtMicros", toEpochMicros(plan.planExpiresAt()));
        root.put("windowStartMicros", toEpochMicros(plan.windowStart()));
        root.put("windowEndMicros", toEpochMicros(plan.windowEnd()));

        var subs = sortUniqueSubstitutions(plan.allowedSubstitutions());
        root.put("allowedSubstitutions", subs.stream().map(CanonicalHoldPlan::subMap).toList());

        var sortedItems = new ArrayList<>(plan.items());
        sortedItems.sort(Comparator.comparing(i -> i.itemId().toString().toLowerCase(Locale.ROOT)));
        var seenItems = new HashSet<UUID>();
        var itemList = new ArrayList<Map<String, Object>>();
        for (var item : sortedItems) {
            if (item == null || item.itemId() == null || item.ruleRef() == null || item.ruleDigest() == null
                || !item.ruleDigest().matches("[0-9a-f]{64}") || item.combinationId() == null
                || item.units() == null || item.resourceVersions() == null || item.quotaExpectations() == null
                || !seenItems.add(item.itemId())) {
                throw new HoldException(ErrorCode.INVALID_INPUT, "duplicate or invalid plan item");
            }
            var m = new LinkedHashMap<String, Object>();
            m.put("itemId", item.itemId().toString().toLowerCase(Locale.ROOT));
            m.put("ruleRef", item.ruleRef().toString().toLowerCase(Locale.ROOT));
            m.put("ruleDigest", item.ruleDigest());
            m.put("combinationId", item.combinationId().toString().toLowerCase(Locale.ROOT));
            m.put("serviceStartMicros", toEpochMicros(item.serviceStart()));
            m.put("substitutions", sortUniqueSubstitutions(item.substitutions()).stream().map(CanonicalHoldPlan::subMap).toList());
            var units = new ArrayList<>(item.units());
            units.sort(Comparator.comparing((ResourceUnitChoice u) -> u.resourceKind().name())
                .thenComparing(u -> u.resourceId().toString().toLowerCase(Locale.ROOT))
                .thenComparing(u -> u.unitId().toString().toLowerCase(Locale.ROOT)));
            var seenUnitParents = new HashSet<String>();
            var unitMaps = new ArrayList<Map<String, Object>>();
            for (var u : units) {
                if (u == null || u.resourceKind() == null || u.resourceId() == null || u.unitId() == null
                    || !seenUnitParents.add(u.resourceKind().name() + ":" + u.resourceId())) {
                    throw new HoldException(ErrorCode.INVALID_INPUT, "duplicate or invalid unit choice");
                }
                var um = new LinkedHashMap<String, Object>();
                um.put("resourceKind", u.resourceKind().name());
                um.put("resourceId", u.resourceId().toString().toLowerCase(Locale.ROOT));
                um.put("unitId", u.unitId().toString().toLowerCase(Locale.ROOT));
                unitMaps.add(um);
            }
            m.put("units", unitMaps);

            // Include resourceVersions sorted by (resourceKind, resourceId), reject duplicates or non-positive versions.
            var rVers = new ArrayList<>(item.resourceVersions());
            rVers.sort(Comparator.comparing((ResourceVersion rv) -> rv.resourceKind().name())
                .thenComparing(rv -> rv.resourceId().toString().toLowerCase(Locale.ROOT)));
            var seenRv = new HashSet<String>();
            var rvMaps = new ArrayList<Map<String, Object>>();
            for (var rv : rVers) {
                if (rv == null || rv.resourceKind() == null || rv.resourceId() == null || rv.expectedVersion() < 1
                    || !seenRv.add(rv.resourceKind().name() + ":" + rv.resourceId())) {
                    throw new HoldException(ErrorCode.INVALID_INPUT, "duplicate or invalid resourceVersion");
                }
                var rvm = new LinkedHashMap<String, Object>();
                rvm.put("resourceKind", rv.resourceKind().name());
                rvm.put("resourceId", rv.resourceId().toString().toLowerCase(Locale.ROOT));
                rvm.put("version", rv.expectedVersion());
                rvMaps.add(rvm);
            }
            m.put("resourceVersions", rvMaps);

            // Include quotaExpectations sorted by bucketId, reject duplicates or non-positive versions.
            var qExps = new ArrayList<>(item.quotaExpectations());
            qExps.sort(Comparator.comparing(q -> q.id().toString().toLowerCase(Locale.ROOT)));
            var seenQ = new HashSet<UUID>();
            var qMaps = new ArrayList<Map<String, Object>>();
            for (var q : qExps) {
                if (q == null || q.id() == null || q.expectedVersion() < 1 || !seenQ.add(q.id())) {
                    throw new HoldException(ErrorCode.INVALID_INPUT, "duplicate or invalid quotaExpectation");
                }
                var qm = new LinkedHashMap<String, Object>();
                qm.put("bucketId", q.id().toString().toLowerCase(Locale.ROOT));
                qm.put("definitionVersion", q.expectedVersion());
                qMaps.add(qm);
            }
            m.put("quotaExpectations", qMaps);
            itemList.add(m);
        }
        root.put("items", itemList);

        // Include full whole-order expectedFactVersions sorted deterministically.
        var fv = plan.expectedFactVersions();
        var stockList = new ArrayList<Map<String, Object>>();
        if (fv.stockBalanceVersions() != null) {
            fv.stockBalanceVersions().entrySet().stream()
                .sorted(Comparator.comparing(e -> e.getKey().toString().toLowerCase(Locale.ROOT)))
                .forEach(e -> {
                    if (e.getKey() == null || e.getValue() == null || e.getValue() < 1) {
                        throw new HoldException(ErrorCode.INVALID_INPUT, "invalid stockBalanceVersion");
                    }
                    var sm = new LinkedHashMap<String, Object>();
                    sm.put("consumableId", e.getKey().toString().toLowerCase(Locale.ROOT));
                    sm.put("version", e.getValue());
                    stockList.add(sm);
                });
        }
        root.put("stockBalanceVersions", stockList);

        var quotaUsageList = new ArrayList<Map<String, Object>>();
        if (fv.quotaUsageVersions() != null) {
            fv.quotaUsageVersions().entrySet().stream()
                .sorted(Comparator.comparing(e -> e.getKey().toString().toLowerCase(Locale.ROOT)))
                .forEach(e -> {
                    if (e.getKey() == null || e.getValue() == null || e.getValue() < 1) {
                        throw new HoldException(ErrorCode.INVALID_INPUT, "invalid quotaUsageVersion");
                    }
                    var qm = new LinkedHashMap<String, Object>();
                    qm.put("bucketId", e.getKey().toString().toLowerCase(Locale.ROOT));
                    qm.put("version", e.getValue());
                    quotaUsageList.add(qm);
                });
        }
        root.put("quotaUsageVersions", quotaUsageList);

        var occList = new ArrayList<Map<String, Object>>();
        if (fv.occupancyDayVersions() != null) {
            fv.occupancyDayVersions().entrySet().stream()
                .sorted(Map.Entry.comparingByKey(OccupancyDayKey.ORDER))
                .forEach(e -> {
                    if (e.getKey() == null || e.getValue() == null || e.getValue() < 0) {
                        throw new HoldException(ErrorCode.INVALID_INPUT, "invalid occupancyDayVersion");
                    }
                    var om = new LinkedHashMap<String, Object>();
                    om.put("subjectKind", e.getKey().subjectKind());
                    om.put("subjectId", e.getKey().subjectId().toString().toLowerCase(Locale.ROOT));
                    om.put("utcDay", e.getKey().utcDay().toString());
                    om.put("version", e.getValue());
                    occList.add(om);
                });
        }
        root.put("occupancyDayVersions", occList);

        var usageSubjList = new ArrayList<Map<String, Object>>();
        if (fv.usageSubjectVersions() != null) {
            fv.usageSubjectVersions().entrySet().stream()
                .sorted(Map.Entry.comparingByKey(UsageSubjectKey.ORDER))
                .forEach(e -> {
                    if (e.getKey() == null || e.getValue() == null || e.getValue() < 0) {
                        throw new HoldException(ErrorCode.INVALID_INPUT, "invalid usageSubjectVersion");
                    }
                    var um = new LinkedHashMap<String, Object>();
                    um.put("subjectKind", e.getKey().subjectKind());
                    um.put("subjectId", e.getKey().subjectId().toString().toLowerCase(Locale.ROOT));
                    um.put("version", e.getValue());
                    usageSubjList.add(um);
                });
        }
        root.put("usageSubjectVersions", usageSubjList);

        try {
            return CANONICAL_MAPPER.writeValueAsString(root);
        } catch (Exception e) {
            throw new IllegalStateException("failed to encode canonical plan", e);
        }
    }

    public static String planDigest(TrustedCandidatePlan plan) {
        return IdentityService.digest(canonicalJson(plan));
    }

    /** Lossless reconstruction from persisted canonical_plan JSONB (v2 or v3) across JVM restarts. */
    public static TrustedCandidatePlan fromCanonicalJson(String json) {
        try {
            var root = CANONICAL_MAPPER.readTree(json);
            if (root == null || !root.isObject()) throw new HoldException(ErrorCode.INVALID_INPUT, "invalid canonical json");
            String ver = reqText(root, "version");
            V3Binding v3 = null;
            if ("v3".equals(ver)) {
                v3 = new V3Binding(
                    reqText(root, "constraintDigest"),
                    reqText(root, "snapshotDigest"),
                    reqText(root, "domainId"));
            } else if (!"v2".equals(ver)) {
                throw new HoldException(ErrorCode.INVALID_STATE, "unsupported canonical plan version: " + ver);
            }
            UUID tenantId = UUID.fromString(reqText(root, "tenantId"));
            UUID principalId = UUID.fromString(reqText(root, "principalId"));
            UUID patientId = UUID.fromString(reqText(root, "patientId"));
            UUID orderId = UUID.fromString(reqText(root, "orderId"));
            long expectedRev = reqLong(root, "expectedRevision");
            UUID planId = UUID.fromString(reqText(root, "planId"));
            Instant planExpiresAt = fromEpochMicros(reqLong(root, "planExpiresAtMicros"));
            Instant windowStart = fromEpochMicros(reqLong(root, "windowStartMicros"));
            Instant windowEnd = fromEpochMicros(reqLong(root, "windowEndMicros"));

            var allowedSubs = new ArrayList<ResourceSubstitution>();
            for (var s : reqArray(root, "allowedSubstitutions")) {
                allowedSubs.add(new ResourceSubstitution(
                    UUID.fromString(reqText(s, "combinationId")),
                    CalendarResourceKind.valueOf(reqText(s, "resourceKind")),
                    UUID.fromString(reqText(s, "sourceId")),
                    UUID.fromString(reqText(s, "targetId"))));
            }

            var items = new ArrayList<PlanItem>();
            for (var it : reqArray(root, "items")) {
                var itemSubs = new ArrayList<ResourceSubstitution>();
                for (var s : reqArray(it, "substitutions")) {
                    itemSubs.add(new ResourceSubstitution(
                        UUID.fromString(reqText(s, "combinationId")),
                        CalendarResourceKind.valueOf(reqText(s, "resourceKind")),
                        UUID.fromString(reqText(s, "sourceId")),
                        UUID.fromString(reqText(s, "targetId"))));
                }
                var units = new ArrayList<ResourceUnitChoice>();
                for (var u : reqArray(it, "units")) {
                    units.add(new ResourceUnitChoice(
                        CalendarResourceKind.valueOf(reqText(u, "resourceKind")),
                        UUID.fromString(reqText(u, "resourceId")),
                        UUID.fromString(reqText(u, "unitId"))));
                }
                var rVers = new ArrayList<ResourceVersion>();
                for (var rv : reqArray(it, "resourceVersions")) {
                    rVers.add(new ResourceVersion(
                        CalendarResourceKind.valueOf(reqText(rv, "resourceKind")),
                        UUID.fromString(reqText(rv, "resourceId")),
                        reqLong(rv, "version")));
                }
                var qExps = new ArrayList<QuotaExpectation>();
                for (var q : reqArray(it, "quotaExpectations")) {
                    qExps.add(new QuotaExpectation(
                        UUID.fromString(reqText(q, "bucketId")),
                        reqLong(q, "definitionVersion")));
                }
                items.add(new PlanItem(
                    UUID.fromString(reqText(it, "itemId")),
                    UUID.fromString(reqText(it, "ruleRef")),
                    reqText(it, "ruleDigest"),
                    UUID.fromString(reqText(it, "combinationId")),
                    itemSubs, units, rVers, qExps,
                    fromEpochMicros(reqLong(it, "serviceStartMicros"))));
            }

            var stockVers = new LinkedHashMap<UUID, Long>();
            for (var s : reqArray(root, "stockBalanceVersions")) {
                stockVers.put(UUID.fromString(reqText(s, "consumableId")), reqLong(s, "version"));
            }
            var quotaVers = new LinkedHashMap<UUID, Long>();
            for (var q : reqArray(root, "quotaUsageVersions")) {
                quotaVers.put(UUID.fromString(reqText(q, "bucketId")), reqLong(q, "version"));
            }
            var occDays = new LinkedHashMap<OccupancyDayKey, Long>();
            for (var o : reqArray(root, "occupancyDayVersions")) {
                occDays.put(new OccupancyDayKey(
                    reqText(o, "subjectKind"),
                    UUID.fromString(reqText(o, "subjectId")),
                    LocalDate.parse(reqText(o, "utcDay"))), reqLong(o, "version"));
            }
            var usageSubjs = new LinkedHashMap<UsageSubjectKey, Long>();
            for (var u : reqArray(root, "usageSubjectVersions")) {
                usageSubjs.put(new UsageSubjectKey(
                    reqText(u, "subjectKind"),
                    UUID.fromString(reqText(u, "subjectId"))), reqLong(u, "version"));
            }
            return new TrustedCandidatePlan(tenantId, principalId, patientId, orderId, expectedRev,
                planId, planExpiresAt, windowStart, windowEnd, allowedSubs, items,
                new ExpectedFactVersions(stockVers, quotaVers, occDays, usageSubjs), v3);
        } catch (HoldException e) {
            throw e;
        } catch (Exception e) {
            throw new HoldException(ErrorCode.CONFLICT, "failed to deserialize canonical plan", e);
        }
    }

    private static String reqText(com.fasterxml.jackson.databind.JsonNode node, String field) {
        var child = node.get(field);
        if (child == null || !child.isTextual()) {
            throw new HoldException(ErrorCode.CONFLICT, "missing or non-text field in canonical plan: " + field);
        }
        return child.asText();
    }

    private static long reqLong(com.fasterxml.jackson.databind.JsonNode node, String field) {
        var child = node.get(field);
        if (child == null || !child.isIntegralNumber()) {
            throw new HoldException(ErrorCode.CONFLICT, "missing or non-integral field in canonical plan: " + field);
        }
        return child.asLong();
    }

    private static com.fasterxml.jackson.databind.JsonNode reqArray(com.fasterxml.jackson.databind.JsonNode node, String field) {
        var child = node.get(field);
        if (child == null || !child.isArray()) {
            throw new HoldException(ErrorCode.CONFLICT, "missing or non-array field in canonical plan: " + field);
        }
        return child;
    }

    public static Instant fromEpochMicros(long micros) {
        long secs = Math.floorDiv(micros, 1_000_000L);
        long rem = Math.floorMod(micros, 1_000_000L);
        return Instant.ofEpochSecond(secs, rem * 1_000L);
    }

    /**
     * Length-prefixed canonical encoder (D-M04-01 §3): version, field tag, null flag, UTF-8 byte length + content.
     * Never uses Object.toString() or JSONB text formatting for cryptographic digests.
     */
    public static final class CanonicalEncoder {
        private final java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream(512);

        public CanonicalEncoder(String versionTag) {
            field("ver", versionTag);
        }

        public CanonicalEncoder field(String tag, String value) {
            writeTag(tag);
            if (value == null) {
                buf.write(0);
            } else {
                buf.write(1);
                writeBytes(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            return this;
        }

        public CanonicalEncoder fieldUuid(String tag, UUID value) {
            return field(tag, value == null ? null : value.toString().toLowerCase(Locale.ROOT));
        }

        public CanonicalEncoder fieldLong(String tag, Long value) {
            return field(tag, value == null ? null : Long.toString(value));
        }

        public CanonicalEncoder fieldBool(String tag, boolean value) {
            return field(tag, value ? "1" : "0");
        }

        public CanonicalEncoder fieldInstantMicros(String tag, Instant value) {
            return field(tag, value == null ? null : Long.toString(toEpochMicros(value)));
        }

        private void writeTag(String tag) {
            byte[] tb = tag.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            writeBytes(tb);
        }

        private void writeBytes(byte[] bytes) {
            byte[] len = Integer.toString(bytes.length).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            buf.writeBytes(len);
            buf.write(':');
            buf.writeBytes(bytes);
            buf.write('|');
        }

        public String sha256Hex() {
            return IdentityService.digest(buf.toString(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    public static String requestDigest(UUID tenantId, UUID principalId, UUID planId, String planDigest) {
        String raw = "v2|" + tenantId.toString().toLowerCase(Locale.ROOT)
            + "|" + principalId.toString().toLowerCase(Locale.ROOT)
            + "|HOLD|" + planId.toString().toLowerCase(Locale.ROOT)
            + "|" + planDigest;
        return IdentityService.digest(raw);
    }

    /** Legacy v1 request digest kept strictly for replaying historical V40 receipts. */
    public static String requestDigestV1(UUID tenantId, UUID principalId, UUID planId, String planDigest) {
        String raw = "v1|" + tenantId.toString().toLowerCase(Locale.ROOT)
            + "|" + principalId.toString().toLowerCase(Locale.ROOT)
            + "|HOLD|" + planId.toString().toLowerCase(Locale.ROOT)
            + "|" + planDigest;
        return IdentityService.digest(raw);
    }

    /** Deterministic request digest for Confirm / CheckIn / Start / Complete commands. */
    public static String operationRequestDigest(UUID tenantId, UUID principalId, String opType,
                                                UUID targetId, long expectedVersion, String optionalDigest) {
        String raw = "v2|" + tenantId.toString().toLowerCase(Locale.ROOT)
            + "|" + principalId.toString().toLowerCase(Locale.ROOT)
            + "|" + opType
            + "|" + targetId.toString().toLowerCase(Locale.ROOT)
            + "|" + expectedVersion
            + "|" + (optionalDigest == null ? "" : optionalDigest);
        return IdentityService.digest(raw);
    }

    private static List<ResourceSubstitution> sortUniqueSubstitutions(List<ResourceSubstitution> list) {
        if (list == null) return List.of();
        var sorted = new ArrayList<>(list);
        sorted.sort(Comparator.comparing((ResourceSubstitution s) -> s.combinationId().toString().toLowerCase(Locale.ROOT))
            .thenComparing(s -> s.resourceKind().name())
            .thenComparing(s -> s.sourceId().toString().toLowerCase(Locale.ROOT))
            .thenComparing(s -> s.targetId().toString().toLowerCase(Locale.ROOT)));
        var seen = new HashSet<ResourceSubstitution>();
        for (var s : sorted) {
            if (s == null || !seen.add(s)) throw new HoldException(ErrorCode.INVALID_INPUT, "duplicate substitution");
        }
        return sorted;
    }

    private static Map<String, Object> subMap(ResourceSubstitution s) {
        var m = new LinkedHashMap<String, Object>();
        m.put("combinationId", s.combinationId().toString().toLowerCase(Locale.ROOT));
        m.put("resourceKind", s.resourceKind().name());
        m.put("sourceId", s.sourceId().toString().toLowerCase(Locale.ROOT));
        m.put("targetId", s.targetId().toString().toLowerCase(Locale.ROOT));
        return m;
    }
}
