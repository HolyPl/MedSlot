package com.medslot.infrastructure.booking;

import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.scheduling.AppointmentChangeDiff.BucketKey;
import com.medslot.domain.waitlist.WaitlistMatching.ReleaseOpportunity;
import com.medslot.infrastructure.availability.AvailabilityFacts.OccupancyDayKey;
import com.medslot.infrastructure.availability.UnitDayProjectionPipeline;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Shared same-transaction authoritative helper for D-M05-02 CHANGE waitlist delta guards & quantity reservations.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Runs strictly inside the caller's root transaction so outer rollback reverts all delta revocations.</li>
 *   <li>Maintains B = sum(ordinary active) + sum(pending delta) without touching consumed/general_used.</li>
 *   <li>Advances occupancy_day_version (RETURNING version) and emits UnitDayPlanChanged for every released UNIT span.</li>
 *   <li>Never modifies ordinary hold_item, resource_allocation, exam_task, or actual_usage facts.</li>
 * </ul>
 */
public final class WaitlistDeltaSupport {
    private WaitlistDeltaSupport() {}

    public record DeltaReleaseSummary(
        ReleaseOpportunity releasedOpportunity,
        int guardRowsDeleted,
        int stockRowsReleased,
        int quotaRowsReleased
    ) {}

    /** Counts active PENDING CHANGE waitlist offers for a patient (counts toward the 2-active-hold cap, without double-counting NEW). */
    public static int countActiveChangeOffersForPatient(JdbcTemplate jdbc, UUID tenantId, UUID patientId) {
        Integer cnt = jdbc.queryForObject("""
            SELECT count(*)
            FROM waitlist_offer o
            JOIN waitlist_entry e ON (e.tenant_id, e.id) = (o.tenant_id, o.entry_id)
            WHERE o.tenant_id = ? AND e.patient_id = ?
              AND o.state = 'PENDING' AND o.offer_mode = 'CHANGE'
            """, Integer.class, tenantId, patientId);
        return cnt == null ? 0 : cnt;
    }

    /** Finds an active PENDING CHANGE offer ID for an appointment (used for ordinary reschedule preview exclusion). */
    public static Optional<UUID> findPendingChangeOfferIdForAppointment(JdbcTemplate jdbc, UUID tenantId, UUID appointmentId) {
        var ids = jdbc.queryForList("""
            SELECT o.id
            FROM waitlist_offer o
            JOIN waitlist_entry e ON (e.tenant_id, e.id) = (o.tenant_id, o.entry_id)
            WHERE o.tenant_id = ? AND e.source_appointment_id = ?
              AND o.state = 'PENDING' AND o.offer_mode = 'CHANGE'
            LIMIT 1
            """, UUID.class, tenantId, appointmentId);
        return ids.isEmpty() ? Optional.empty() : Optional.of(ids.getFirst());
    }

    /**
     * Releases all booking_span_guard WAITLIST_DELTA rows and active waitlist_delta_stock/quota_reservation rows
     * owned by a single CHANGE offer inside the caller's root transaction.
     */
    public static DeltaReleaseSummary releaseSingleChangeOfferDeltaInTx(
        JdbcTemplate jdbc, TransactionalOutbox outbox, UUID tenantId, UUID offerId, Instant now
    ) {
        var nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        var releasedUnitSpans = new LinkedHashMap<UUID, List<TimeInterval>>();
        var affectedOccDays = new TreeSet<>(OccupancyDayKey.ORDER);

        // 1. Delete all WAITLIST_DELTA span guard rows for this offer and capture exact released intervals
        var deletedGuards = jdbc.query("""
            DELETE FROM booking_span_guard
            WHERE tenant_id = ? AND source_kind = 'WAITLIST_DELTA' AND offer_id = ?
            RETURNING subject_kind, subject_id, lower(span), upper(span)
            """, (rs, n) -> {
                String sk = rs.getString(1);
                UUID sid = rs.getObject(2, UUID.class);
                Instant s = rs.getObject(3, OffsetDateTime.class).toInstant();
                Instant e = rs.getObject(4, OffsetDateTime.class).toInstant();
                for (LocalDate d : CanonicalHoldPlan.utcDaysCovered(s, e)) {
                    affectedOccDays.add(new OccupancyDayKey(sk, sid, d));
                }
                if ("UNIT".equals(sk)) {
                    releasedUnitSpans.computeIfAbsent(sid, k -> new ArrayList<>()).add(new TimeInterval(s, e));
                }
                return sid;
            }, tenantId, offerId);

        // 2. Release active delta stock reservations: B <- B - a (stable order by consumable_id)
        var releasedQtys = new TreeMap<BucketKey, Long>();
        var relStocks = jdbc.query("""
            UPDATE waitlist_delta_stock_reservation
            SET released_at = ?
            WHERE tenant_id = ? AND offer_id = ? AND released_at IS NULL AND converted_at IS NULL
            RETURNING consumable_id, quantity
            """, (rs, n) -> new Object[]{rs.getObject(1, UUID.class), rs.getLong(2)},
            nowOdt, tenantId, offerId);
        relStocks.sort(Comparator.comparing(r -> r[0].toString()));
        for (Object[] r : relStocks) {
            UUID cid = (UUID) r[0];
            long qty = (Long) r[1];
            int upd = jdbc.update("""
                UPDATE stock_balance
                SET reserved = reserved - ?, version = version + 1
                WHERE tenant_id = ? AND consumable_id = ? AND reserved >= ?
                """, qty, tenantId, cid, qty);
            if (upd != 1) {
                throw new IllegalStateException("stock_balance underflow releasing waitlist delta for " + cid);
            }
            releasedQtys.merge(new BucketKey("STOCK", cid), qty, Math::addExact);
        }

        // 3. Release active delta quota reservations: B <- B - a (stable order by bucket_id)
        var relQuotas = jdbc.query("""
            UPDATE waitlist_delta_quota_reservation
            SET released_at = ?
            WHERE tenant_id = ? AND offer_id = ? AND released_at IS NULL AND converted_at IS NULL
            RETURNING bucket_id, quantity
            """, (rs, n) -> new Object[]{rs.getObject(1, UUID.class), rs.getLong(2)},
            nowOdt, tenantId, offerId);
        relQuotas.sort(Comparator.comparing(r -> r[0].toString()));
        for (Object[] r : relQuotas) {
            UUID bid = (UUID) r[0];
            long qty = (Long) r[1];
            int upd = jdbc.update("""
                UPDATE quota_balance
                SET general_held = general_held - ?, version = version + 1
                WHERE tenant_id = ? AND bucket_id = ? AND general_held >= ?
                """, qty, tenantId, bid, qty);
            if (upd != 1) {
                throw new IllegalStateException("quota_balance underflow releasing waitlist delta for " + bid);
            }
            releasedQtys.merge(new BucketKey("QUOTA", bid), qty, Math::addExact);
        }

        // 4. Advance occupancy_day_version (RETURNING version) and emit UnitDayPlanChanged for UNIT days
        var unitDayChanges = new ArrayList<UnitDayProjectionPipeline.DayVersionChange>();
        for (OccupancyDayKey key : affectedOccDays) {
            Long newVer = jdbc.queryForObject("""
                INSERT INTO occupancy_day_version(tenant_id, subject_kind, subject_id, utc_day, version)
                VALUES (?, ?, ?, ?, 1)
                ON CONFLICT (tenant_id, subject_kind, subject_id, utc_day)
                DO UPDATE SET version = occupancy_day_version.version + 1
                RETURNING version
                """, Long.class, tenantId, key.subjectKind(), key.subjectId(), key.utcDay());
            if ("UNIT".equals(key.subjectKind()) && newVer != null) {
                unitDayChanges.add(new UnitDayProjectionPipeline.DayVersionChange(key.subjectId(), key.utcDay(), newVer));
            }
        }
        if (outbox != null && !unitDayChanges.isEmpty()) {
            // aggregateVersion=2L distinguishes terminal delta release from version=1L emitted at offer issuance
            UnitDayProjectionPipeline.appendUnitDayChangedEvents(outbox, tenantId, "WAITLIST_OFFER", offerId, 2L, unitDayChanges, now);
        }

        return new DeltaReleaseSummary(
            new ReleaseOpportunity(releasedUnitSpans, releasedQtys),
            deletedGuards.size(), relStocks.size(), relQuotas.size());
    }

    /**
     * Same-transaction baseline-mutation cleanup (§8.4):
     * Whenever an appointment is cancelled, ordinarily rescheduled, checked in, started, or completed,
     * any PENDING CHANGE waitlist offer bound to that appointment is atomically invalidated & its delta A/a released,
     * and any WAITING CHANGE waitlist entry bound to that appointment is marked INVALID.
     * Never blocks legitimate cancel/reschedule/fulfillment; rolls back atomically if caller fails!
     */
    public static int revokePendingChangeWaitlistForAppointmentInTx(
        JdbcTemplate jdbc, TransactionalOutbox outbox, UUID tenantId, UUID appointmentId,
        String reason, Instant now, boolean invalidateWaitingEntries
    ) {
        var nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        var pendingOffers = jdbc.query("""
            SELECT o.id, o.entry_id, o.chain_id, o.change_id, o.version
            FROM waitlist_offer o
            JOIN waitlist_entry e ON (e.tenant_id, e.id) = (o.tenant_id, o.entry_id)
            WHERE o.tenant_id = ? AND e.source_appointment_id = ?
              AND o.state = 'PENDING' AND o.offer_mode = 'CHANGE'
            ORDER BY o.id
            FOR UPDATE OF o, e
            """, (rs, n) -> new Object[]{
                rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class), rs.getObject(4, UUID.class), rs.getLong(5)
            }, tenantId, appointmentId);

        int revokedCount = 0;
        for (Object[] row : pendingOffers) {
            UUID offerId = (UUID) row[0];
            UUID entryId = (UUID) row[1];
            UUID chainId = (UUID) row[2];
            UUID changeId = (UUID) row[3];
            long offerVer = (Long) row[4];

            releaseSingleChangeOfferDeltaInTx(jdbc, outbox, tenantId, offerId, now);

            if (changeId != null) {
                jdbc.update("""
                    UPDATE appointment_change
                    SET state = 'REVOKED', revoked_at = ?
                    WHERE tenant_id = ? AND id = ? AND state = 'VERIFIED'
                    """, nowOdt, tenantId, changeId);
            }
            long nextOfferVer = offerVer + 1;
            jdbc.update("""
                UPDATE waitlist_offer
                SET state = 'INVALIDATED', version = ?, terminal_at = ?, terminal_reason = ?
                WHERE tenant_id = ? AND id = ? AND state = 'PENDING'
                """, nextOfferVer, nowOdt, reason, tenantId, offerId);

            jdbc.update("""
                UPDATE waitlist_entry
                SET state = 'INVALID', version = version + 1, invalid_reason = ?, terminal_at = ?,
                    last_match_reason = ?, last_checked_at = ?
                WHERE tenant_id = ? AND id = ? AND state IN ('WAITING', 'INVITED')
                """, reason, nowOdt, reason, nowOdt, tenantId, entryId);

            if (outbox != null) {
                outbox.append(tenantId.toString(),
                    HoldEventEnvelope.waitlistOfferTerminalEventId(tenantId, offerId, nextOfferVer),
                    HoldEventEnvelope.waitlistOfferTerminal(tenantId, offerId, entryId, chainId,
                        nextOfferVer, "INVALIDATED", reason, now));
            }
            revokedCount++;
        }

        if (invalidateWaitingEntries) {
            jdbc.update("""
                UPDATE waitlist_entry
                SET state = 'INVALID', version = version + 1, invalid_reason = ?, terminal_at = ?,
                    last_match_reason = ?, last_checked_at = ?
                WHERE tenant_id = ? AND source_appointment_id = ? AND mode = 'CHANGE' AND state = 'WAITING'
                """, reason, nowOdt, reason, nowOdt, tenantId, appointmentId);
        }
        return revokedCount;
    }
}
