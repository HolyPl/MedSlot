package com.medslot.infrastructure.booking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.infrastructure.availability.AvailabilityFacts.OccupancyDayKey;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Isolated PostgreSQL Hold expiry handler and fallback sweeper (r3 §8.5).
 * NOT registered as a Spring scheduled bean; invoked explicitly in tests.
 * DurableTimer FIRED never means resources are released; only this authoritative short transaction releases them.
 */
public final class HoldExpiryService {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public enum ReleaseOutcome { RELEASED, NOT_DUE, NOOP }
    public enum ExpiryFaultPoint { NONE, AFTER_BALANCE_RESTORE, AFTER_HOLD_UPDATE, AFTER_OUTBOX }

    @FunctionalInterface
    public interface ExpiryFaultHook {
        void onStage(ExpiryFaultPoint point);
    }

    public record DueHoldKey(UUID tenantId, UUID holdId) {}

    private final JdbcTemplate readJdbc;
    private final IdentityService identity;
    private final TransactionalOutbox outbox;

    public HoldExpiryService(DataSource dataSource, IdentityService identity) {
        this.readJdbc = new JdbcTemplate(Objects.requireNonNull(dataSource));
        this.identity = Objects.requireNonNull(identity);
        this.outbox = new TransactionalOutbox(dataSource);
    }

    /** Lock-free ordered scan of at most 100 due HELD holds using booking_hold_due partial index. */
    public List<DueHoldKey> scanDueHoldKeys(int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("limit must be 1..100");
        return readJdbc.query("""
            SELECT tenant_id, id
            FROM booking_hold
            WHERE state = 'HELD' AND expires_at <= clock_timestamp()
            ORDER BY expires_at, tenant_id, id
            LIMIT ?
            """, (rs, n) -> new DueHoldKey(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)), limit);
    }

    /** Fallback sweep: scans due keys without holding locks across transactions, then releases each in its own short tx. */
    public int sweepDueHolds(int limit) {
        int released = 0;
        for (var key : scanDueHoldKeys(limit)) {
            if (releaseExpiredHold(key.tenantId(), key.holdId(), null) == ReleaseOutcome.RELEASED) {
                released++;
            }
        }
        return released;
    }

    /** Handles a real HoldExpiryDue envelope emitted by DurableTimer.scan into outbox_event. */
    public ReleaseOutcome handleExpiryDueEnvelope(String envelopeJson) {
        return handleExpiryDueEnvelope(envelopeJson, p -> {});
    }

    public ReleaseOutcome handleExpiryDueEnvelope(String envelopeJson, ExpiryFaultHook faultHook) {
        try {
            JsonNode root = MAPPER.readTree(envelopeJson);
            if (!"HoldExpiryDue".equals(root.path("eventType").asText())) {
                throw new IllegalArgumentException("unexpected eventType: " + root.path("eventType").asText());
            }
            UUID tenantId = UUID.fromString(root.path("tenantId").asText());
            JsonNode payload = root.path("payload");
            UUID holdId = UUID.fromString(payload.path("holdId").asText());
            long expectedVersion = payload.path("version").asLong(-1);
            if (expectedVersion < 1) throw new IllegalArgumentException("invalid expectedVersion");
            return releaseExpiredHold(tenantId, holdId, expectedVersion, faultHook);
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalArgumentException("malformed HoldExpiryDue envelope", ex);
        }
    }

    public ReleaseOutcome releaseExpiredHold(UUID tenantId, UUID holdId, Long expectedVersion) {
        return releaseExpiredHold(tenantId, holdId, expectedVersion, p -> {});
    }

    public ReleaseOutcome releaseExpiredHold(UUID tenantId, UUID holdId, Long expectedVersion, ExpiryFaultHook faultHook) {
        Objects.requireNonNull(tenantId);
        Objects.requireNonNull(holdId);
        // System expiry locks tenant FOR UPDATE even if tenant is inactive, then locks booking_hold.
        return identity.withSystemTenantTransaction(tenantId, jdbc ->
            releaseExpiredHoldInTx(jdbc, tenantId, holdId, expectedVersion, faultHook));
    }

    /**
     * Same-transaction authoritative hold release kernel (D-M04-01B §4).
     * Allows TransactionalInbox to share one atomic PG commit boundary with hold release before RabbitMQ ACK.
     * Acquires tenant root lock FOR UPDATE first to maintain exact lock ordering across all booking paths.
     */
    public ReleaseOutcome releaseExpiredHoldInTx(JdbcTemplate jdbc, UUID tenantId, UUID holdId,
                                                 Long expectedVersion, ExpiryFaultHook faultHook) {
        return releaseHoldInTx(jdbc, tenantId, holdId, expectedVersion, true, "EXPIRED", null, faultHook);
    }

    /**
     * Unified same-transaction authoritative hold release kernel (D-M04-01B §4 + D-M05-01 §5.1):
     * - targetState='EXPIRED' requires clock_timestamp() >= expires_at; if hold is owned by a PENDING waitlist_offer,
     *   atomically transitions offer PENDING -> EXPIRED, re-queues entry WAITING at fresh tail queue_seq, and enqueues
     *   same-chain OFFER_CONTINUATION work without opening a duplicate root chain.
     * - targetState='REVOKED' (used by waitlist decline/withdraw/invalidation) records revocation_reason without
     *   impersonating time-expiry EXPIRED.
     */
    public ReleaseOutcome releaseHoldInTx(JdbcTemplate jdbc, UUID tenantId, UUID holdId,
                                          Long expectedVersion, boolean requireDue,
                                          String targetState, String revocationReason,
                                          ExpiryFaultHook faultHook) {
        Objects.requireNonNull(jdbc);
        Objects.requireNonNull(tenantId);
        Objects.requireNonNull(holdId);
        if (!"EXPIRED".equals(targetState) && !"REVOKED".equals(targetState)) {
            throw new IllegalArgumentException("unsupported release targetState: " + targetState);
        }
        ExpiryFaultHook hook = faultHook == null ? p -> {} : faultHook;

        // Ensure tenant root row lock is held first in the exact same lock order as Hold/Confirm.
        var tenants = jdbc.queryForList("SELECT id FROM tenant WHERE id = ? FOR UPDATE", UUID.class, tenantId);
        if (tenants.isEmpty()) return ReleaseOutcome.NOOP;

        var holds = jdbc.query("""
                SELECT patient_id, expires_at, state, version
                FROM booking_hold
                WHERE tenant_id = ? AND id = ?
                FOR UPDATE
                """, (rs, n) -> new HoldRow(
                    rs.getObject("patient_id", UUID.class),
                    rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                    rs.getString("state"),
                    rs.getLong("version")),
                tenantId, holdId);
            if (holds.isEmpty()) return ReleaseOutcome.NOOP;
            var hold = holds.getFirst();
            if (!"HELD".equals(hold.state())) return ReleaseOutcome.NOOP;
            if (expectedVersion != null && hold.version() != expectedVersion) return ReleaseOutcome.NOOP;

            // Recheck database clock AFTER locks are held.
            Instant now = CanonicalHoldPlan.truncateToMicros(
                jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
            if (requireDue && now.isBefore(hold.expiresAt())) {
                return ReleaseOutcome.NOT_DUE;
            }
            var nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

            // Aggregate unreleased & unconsumed stock and quota reservation details (r4 §9.2 dual-null condition).
            var stockSums = new TreeMap<UUID, Long>(Comparator.comparing(UUID::toString));
            jdbc.query("""
                SELECT consumable_id, sum(quantity)
                FROM stock_reservation
                WHERE tenant_id = ? AND hold_id = ? AND released_at IS NULL AND consumed_at IS NULL
                GROUP BY consumable_id
                ORDER BY consumable_id
                """, (rs, n) -> { stockSums.put(rs.getObject(1, UUID.class), rs.getLong(2)); return null; },
                tenantId, holdId);

            var quotaSums = new TreeMap<UUID, Long>(Comparator.comparing(UUID::toString));
            jdbc.query("""
                SELECT bucket_id, sum(quantity)
                FROM quota_reservation
                WHERE tenant_id = ? AND hold_id = ? AND released_at IS NULL AND consumed_at IS NULL
                GROUP BY bucket_id
                ORDER BY bucket_id
                """, (rs, n) -> { quotaSums.put(rs.getObject(1, UUID.class), rs.getLong(2)); return null; },
                tenantId, holdId);

            // Derive exact UTC occupancy day keys & collect exact released unit spans for HoldExpired event.
            var dayKeys = new TreeSet<>(OccupancyDayKey.ORDER);
            var releasedUnits = new ArrayList<Map<String, Object>>();
            jdbc.query("""
                SELECT patient_id, lower(patient_span), upper(patient_span)
                FROM hold_item
                WHERE tenant_id = ? AND hold_id = ? AND active
                """, (rs, n) -> {
                    UUID pid = rs.getObject(1, UUID.class);
                    Instant lo = rs.getObject(2, OffsetDateTime.class).toInstant();
                    Instant hi = rs.getObject(3, OffsetDateTime.class).toInstant();
                    for (var d : CanonicalHoldPlan.utcDaysCovered(lo, hi)) {
                        dayKeys.add(new OccupancyDayKey("PATIENT", pid, d));
                    }
                    return null;
                }, tenantId, holdId);
            jdbc.query("""
                SELECT unit_id, lower(span), upper(span)
                FROM resource_allocation
                WHERE tenant_id = ? AND hold_id = ? AND active
                ORDER BY unit_id, lower(span)
                """, (rs, n) -> {
                    UUID uid = rs.getObject(1, UUID.class);
                    Instant lo = rs.getObject(2, OffsetDateTime.class).toInstant();
                    Instant hi = rs.getObject(3, OffsetDateTime.class).toInstant();
                    releasedUnits.add(Map.of("unitId", uid.toString(), "start", lo.toString(), "end", hi.toString()));
                    for (var d : CanonicalHoldPlan.utcDaysCovered(lo, hi)) {
                        dayKeys.add(new OccupancyDayKey("UNIT", uid, d));
                    }
                    return null;
                }, tenantId, holdId);

            // Lock balances & day versions in the same deterministic order as Hold creation.
            for (var cid : stockSums.keySet()) {
                jdbc.queryForList("SELECT version FROM stock_balance WHERE tenant_id=? AND consumable_id=? FOR UPDATE", tenantId, cid);
            }
            for (var bid : quotaSums.keySet()) {
                jdbc.queryForList("SELECT version FROM quota_balance WHERE tenant_id=? AND bucket_id=? FOR UPDATE", tenantId, bid);
            }
            for (var key : dayKeys) {
                jdbc.queryForList("SELECT version FROM occupancy_day_version WHERE tenant_id=? AND subject_kind=? AND subject_id=? AND utc_day=? FOR UPDATE",
                    tenantId, key.subjectKind(), key.subjectId(), key.utcDay());
            }

            // Conditional restore of stock_balance and quota_balance.
            for (var e : stockSums.entrySet()) {
                int updated = jdbc.update("""
                    UPDATE stock_balance
                    SET reserved = reserved - ?, version = version + 1
                    WHERE tenant_id = ? AND consumable_id = ? AND reserved >= ?
                    """, e.getValue(), tenantId, e.getKey(), e.getValue());
                if (updated != 1) throw new IllegalStateException("failed to restore stock_balance for " + e.getKey());
            }
            for (var e : quotaSums.entrySet()) {
                int updated = jdbc.update("""
                    UPDATE quota_balance
                    SET general_held = general_held - ?, version = version + 1
                    WHERE tenant_id = ? AND bucket_id = ? AND general_held >= ?
                    """, e.getValue(), tenantId, e.getKey(), e.getValue());
                if (updated != 1) throw new IllegalStateException("failed to restore quota_balance for " + e.getKey());
            }
            hook.onStage(ExpiryFaultPoint.AFTER_BALANCE_RESTORE);

            // Mark reservations released (only dual-null rows), allocations & hold_items inactive, hold terminal (version+1).
            jdbc.update("UPDATE stock_reservation SET released_at=? WHERE tenant_id=? AND hold_id=? AND released_at IS NULL AND consumed_at IS NULL",
                nowOdt, tenantId, holdId);
            jdbc.update("UPDATE quota_reservation SET released_at=? WHERE tenant_id=? AND hold_id=? AND released_at IS NULL AND consumed_at IS NULL",
                nowOdt, tenantId, holdId);
            jdbc.update("UPDATE resource_allocation SET active=false WHERE tenant_id=? AND hold_id=? AND active",
                tenantId, holdId);
            jdbc.update("UPDATE hold_item SET active=false WHERE tenant_id=? AND hold_id=? AND active",
                tenantId, holdId);

            long newVersion = hold.version() + 1;
            int holdUpdated = jdbc.update("""
                UPDATE booking_hold
                SET state = ?, version = ?, released_at = ?, revocation_reason = ?
                WHERE tenant_id = ? AND id = ? AND state = 'HELD' AND version = ?
                """, targetState, newVersion, nowOdt, "REVOKED".equals(targetState) ? revocationReason : null,
                tenantId, holdId, hold.version());
            if (holdUpdated != 1) throw new IllegalStateException("failed to transition hold to " + targetState);
            hook.onStage(ExpiryFaultPoint.AFTER_HOLD_UPDATE);

            // Advance each distinct UTC occupancy day version once.
            var unitDayChanges = new ArrayList<com.medslot.infrastructure.availability.UnitDayProjectionPipeline.DayVersionChange>();
            for (var key : dayKeys) {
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
                outbox, tenantId, "HOLD", holdId, newVersion, unitDayChanges, now);

            var releasedQtys = new ArrayList<Map<String, Object>>();
            for (var e : stockSums.entrySet()) {
                releasedQtys.add(Map.of("kind", "STOCK", "bucketId", e.getKey().toString(), "quantity", e.getValue()));
            }
            for (var e : quotaSums.entrySet()) {
                releasedQtys.add(Map.of("kind", "QUOTA", "bucketId", e.getKey().toString(), "quantity", e.getValue()));
            }

            // D-M05-01 §5.1 #5: Check if this hold belongs to a waitlist_offer; if so, expire offer & enqueue continuation in same tx!
            var offers = jdbc.query("""
                SELECT id, entry_id, work_id, chain_id, state, version
                FROM waitlist_offer
                WHERE tenant_id = ? AND hold_id = ?
                FOR UPDATE
                """, (rs, n) -> new Object[]{
                    rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                    rs.getObject(3, UUID.class), rs.getObject(4, UUID.class),
                    rs.getString(5), rs.getLong(6)
                }, tenantId, holdId);
            boolean waitlistOwned = !offers.isEmpty();

            if (waitlistOwned && "EXPIRED".equals(targetState)) {
                var of = offers.getFirst();
                UUID offerId = (UUID) of[0];
                UUID entryId = (UUID) of[1];
                UUID workId = (UUID) of[2];
                UUID chainId = (UUID) of[3];
                String offerState = (String) of[4];
                long offerVer = (Long) of[5];
                if ("PENDING".equals(offerState)) {
                    long nextOfferVer = offerVer + 1;
                    jdbc.update("""
                        UPDATE waitlist_offer
                        SET state = 'EXPIRED', version = ?, terminal_at = ?, terminal_reason = 'OFFER_EXPIRED'
                        WHERE tenant_id = ? AND id = ? AND state = 'PENDING' AND version = ?
                        """, nextOfferVer, nowOdt, tenantId, offerId, offerVer);

                    // Allocate fresh tail queue_seq inside tenant root lock, preserving registered_at & original_seq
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

                    outbox.append(tenantId.toString(),
                        HoldEventEnvelope.waitlistOfferTerminalEventId(tenantId, offerId, nextOfferVer),
                        HoldEventEnvelope.waitlistOfferTerminal(tenantId, offerId, entryId, chainId,
                            nextOfferVer, "EXPIRED", "OFFER_EXPIRED", now));

                    // Enqueue same-chain continuation work (R U A) respecting chain offer cap (16)
                    enqueueOfferContinuationInTx(jdbc, tenantId, chainId, workId, offerId, nextOfferVer,
                        releasedUnits, releasedQtys, nowOdt);
                }
            }

            if ("EXPIRED".equals(targetState)) {
                var wms = jdbc.queryForList("SELECT last_seq FROM waitlist_tenant_seq WHERE tenant_id = ?", Long.class, tenantId);
                long watermark = wms.isEmpty() ? 0L : wms.getFirst();
                outbox.append(tenantId.toString(), HoldEventEnvelope.expiredEventId(holdId),
                    HoldEventEnvelope.holdExpiredWithRelease(tenantId, holdId, newVersion, hold.expiresAt(),
                        releasedUnits, releasedQtys, waitlistOwned, watermark));
                hook.onStage(ExpiryFaultPoint.AFTER_OUTBOX);
            }

            return ReleaseOutcome.RELEASED;
    }

    /** Enqueues same-chain continuation waitlist_work after offer EXPIRED/DECLINED/WITHDRAWN (respecting chain offer cap 16). */
    public static void enqueueOfferContinuationInTx(
        JdbcTemplate jdbc, UUID tenantId, UUID chainId, UUID prevWorkId, UUID offerId, long offerTerminalVer,
        List<Map<String, Object>> returnedUnits, List<Map<String, Object>> returnedQtys, OffsetDateTime nowOdt
    ) {
        var chains = jdbc.query("""
            SELECT next_opp_seq, total_offers_created, total_entries_checked
            FROM waitlist_chain WHERE tenant_id = ? AND chain_id = ? FOR UPDATE
            """, (rs, n) -> new int[]{rs.getInt(1), rs.getInt(2), rs.getInt(3)}, tenantId, chainId);
        if (chains.isEmpty()) return;
        int nextOppSeq = chains.getFirst()[0];
        int totalOffers = chains.getFirst()[1];
        int totalChecked = chains.getFirst()[2];
        if (totalOffers >= 16 || totalChecked >= 256) {
            jdbc.update("UPDATE waitlist_chain SET stop_reason = COALESCE(stop_reason, 'CHAIN_BUDGET_REACHED') WHERE tenant_id=? AND chain_id=?",
                tenantId, chainId);
            return;
        }
        var prevWorks = jdbc.query("""
            SELECT release_payload::text, depth FROM waitlist_work WHERE tenant_id = ? AND id = ?
            """, (rs, n) -> new Object[]{rs.getString(1), rs.getInt(2)}, tenantId, prevWorkId);
        if (prevWorks.isEmpty()) return;
        String prevPayloadJson = (String) prevWorks.getFirst()[0];
        int depth = (Integer) prevWorks.getFirst()[1];

        var prevR = parseOpportunityFromPayload(prevPayloadJson);
        var retUnitMap = new LinkedHashMap<UUID, List<com.medslot.domain.availability.TimeInterval>>();
        for (var m : returnedUnits) {
            UUID uid = UUID.fromString(String.valueOf(m.get("unitId")));
            retUnitMap.computeIfAbsent(uid, k -> new ArrayList<>())
                .add(new com.medslot.domain.availability.TimeInterval(
                    Instant.parse(String.valueOf(m.get("start"))), Instant.parse(String.valueOf(m.get("end")))));
        }
        var retQtyMap = new LinkedHashMap<com.medslot.domain.scheduling.AppointmentChangeDiff.BucketKey, Long>();
        for (var m : returnedQtys) {
            var bk = new com.medslot.domain.scheduling.AppointmentChangeDiff.BucketKey(
                String.valueOf(m.get("kind")), UUID.fromString(String.valueOf(m.get("bucketId"))));
            retQtyMap.merge(bk, ((Number) m.get("quantity")).longValue(), Math::addExact);
        }
        var nextR = com.medslot.domain.waitlist.WaitlistMatching.remainderAfterRejectOrExpire(prevR, retUnitMap, retQtyMap);
        if (nextR.isEmpty()) return;

        var wms = jdbc.queryForList("SELECT last_seq FROM waitlist_tenant_seq WHERE tenant_id = ?", Long.class, tenantId);
        long watermark = wms.isEmpty() ? 0L : wms.getFirst();
        String nextJson = serializeOpportunityPayload(nextR);
        String nextDigest = CanonicalHoldPlan.sha256Hex(nextJson);
        String releaseKey = tenantId + ":CONT:" + chainId + ":" + offerId + ":v" + offerTerminalVer;

        jdbc.update("UPDATE waitlist_chain SET next_opp_seq = next_opp_seq + 1 WHERE tenant_id=? AND chain_id=?", tenantId, chainId);
        jdbc.update("""
            INSERT INTO waitlist_work(
                tenant_id, id, release_key, source_kind, source_id, source_version,
                release_payload, release_digest, chain_id, depth, opp_seq, registration_watermark,
                state, attempt, next_at, fence, created_at, updated_at
            ) VALUES (?,?,?,'OFFER_CONTINUATION',?,?,?::jsonb,?,?,?,?,?,'READY',0,?,0,?,?)
            ON CONFLICT (tenant_id, release_key) DO NOTHING
            """, tenantId, UUID.randomUUID(), releaseKey, offerId, offerTerminalVer,
            nextJson, nextDigest, chainId, depth, nextOppSeq, watermark, nowOdt, nowOdt, nowOdt);
    }

    public static com.medslot.domain.waitlist.WaitlistMatching.ReleaseOpportunity parseOpportunityFromPayload(String json) {
        try {
            JsonNode root = MAPPER.readTree(json);
            var units = new LinkedHashMap<UUID, List<com.medslot.domain.availability.TimeInterval>>();
            JsonNode uArr = root.path("releasedUnitIntervals");
            if (uArr.isArray()) {
                for (JsonNode u : uArr) {
                    UUID uid = UUID.fromString(u.path("unitId").asText());
                    units.computeIfAbsent(uid, k -> new ArrayList<>())
                        .add(new com.medslot.domain.availability.TimeInterval(
                            Instant.parse(u.path("start").asText()), Instant.parse(u.path("end").asText())));
                }
            }
            var qtys = new LinkedHashMap<com.medslot.domain.scheduling.AppointmentChangeDiff.BucketKey, Long>();
            JsonNode qArr = root.path("releasedQuantities");
            if (qArr.isArray()) {
                for (JsonNode q : qArr) {
                    var bk = new com.medslot.domain.scheduling.AppointmentChangeDiff.BucketKey(
                        q.path("kind").asText(), UUID.fromString(q.path("bucketId").asText()));
                    qtys.merge(bk, q.path("quantity").asLong(), Math::addExact);
                }
            }
            return new com.medslot.domain.waitlist.WaitlistMatching.ReleaseOpportunity(units, qtys);
        } catch (Exception e) {
            throw new IllegalStateException("failed to parse release opportunity payload", e);
        }
    }

    public static String serializeOpportunityPayload(com.medslot.domain.waitlist.WaitlistMatching.ReleaseOpportunity opp) {
        var uList = new ArrayList<Map<String, Object>>();
        for (var e : opp.unitSpans().entrySet()) {
            for (var iv : e.getValue()) {
                uList.add(Map.of("unitId", e.getKey().toString(), "start", iv.start().toString(), "end", iv.end().toString()));
            }
        }
        var qList = new ArrayList<Map<String, Object>>();
        for (var e : opp.quantities().entrySet()) {
            qList.add(Map.of("kind", e.getKey().kind(), "bucketId", e.getKey().bucketId().toString(), "quantity", e.getValue()));
        }
        var obj = new LinkedHashMap<String, Object>();
        obj.put("releasedUnitIntervals", uList);
        obj.put("releasedQuantities", qList);
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private record HoldRow(UUID patientId, Instant expiresAt, String state, long version) {}
}
