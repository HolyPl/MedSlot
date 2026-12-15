package com.medslot.infrastructure.waitlist;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.scheduling.AppointmentChangeDiff.BucketKey;
import com.medslot.domain.scheduling.TieredOrderScheduler.CpSatDelegate;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.domain.waitlist.WaitlistMatching;
import com.medslot.domain.waitlist.WaitlistMatching.ItemExpiryBound;
import com.medslot.domain.waitlist.WaitlistMatching.OrderPolicy;
import com.medslot.domain.waitlist.WaitlistMatching.QueueEntry;
import com.medslot.domain.waitlist.WaitlistMatching.ReleaseOpportunity;
import com.medslot.infrastructure.availability.OrderCandidateFacade;
import com.medslot.infrastructure.availability.OrderCandidateFacade.PatientConstraintInput;
import com.medslot.infrastructure.booking.CanonicalHoldPlan;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.ErrorCode;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.HoldException;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.HoldPolicy;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.HoldResult;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.TrustedCandidatePlan;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.V3Binding;
import com.medslot.infrastructure.booking.HoldEventEnvelope;
import com.medslot.infrastructure.booking.HoldExpiryService;
import com.medslot.infrastructure.booking.InternalAppointmentConfirmService;
import com.medslot.infrastructure.booking.InternalAppointmentConfirmService.ConfirmCommand;
import com.medslot.infrastructure.booking.InternalAppointmentConfirmService.ConfirmResult;
import com.medslot.infrastructure.booking.InternalBookingHoldService;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.identity.ResourceConfiguration.BookingAction;
import com.medslot.infrastructure.identity.ResourceConfiguration.BookingRules;
import com.medslot.infrastructure.identity.ResourceConfiguration.WaitlistOrder;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * D-M05-01 r1 Authoritative New-Order Waitlist & Exclusive Timed Offer Service.
 *
 * <p>Implements:
 * <ul>
 *   <li>PATIENT-self waitlist entry registration (NEW mode only; CHANGE explicitly rejected with 409 in 01),
 *       keyset-paginated entry list, entry & active offer detail (with DB-clock effectiveExpired, never mutating in GET),
 *       explicit offer accept (same-tx confirm without double deduction), offer decline (re-queue at fresh tail seq),
 *       and entry withdrawal (revoking any pending offer & hold).</li>
 *   <li>Idempotent release ingestion from ResourcesReleased and non-waitlist HoldExpired events with logical release_key dedup.</li>
 *   <li>Lease + Fencing Token durable work claiming, Redis ZSet hint lookup with PG authoritative prefix verification,
 *       release-witnessed Java / Linux Docker CP-SAT solving, exclusive timed offer reservation, and bounded same-chain continuation.</li>
 * </ul>
 */
public final class WaitlistService {
    public static final String OP_CREATE_ENTRY = "CREATE_ENTRY";
    public static final String OP_WITHDRAW_ENTRY = "WITHDRAW_ENTRY";
    public static final String OP_ACCEPT_OFFER = "ACCEPT_OFFER";
    public static final String OP_DECLINE_OFFER = "DECLINE_OFFER";

    public static final int PAGE_SIZE = 32;
    public static final int MAX_ENTRIES_PER_CLAIM = 64;
    public static final int MAX_ENTRIES_PER_CHAIN = 256;
    public static final int MAX_OFFERS_PER_CHAIN = 16;
    public static final int MAX_WORK_ATTEMPTS = 3;
    public static final Duration PLAN_TTL = Duration.ofSeconds(300);
    public static final Duration HOLD_TTL = Duration.ofSeconds(120);
    public static final int MAX_ACTIVE_HOLDS_PER_PATIENT = 2;

    private static final ObjectMapper MAPPER = new ObjectMapper()
        .findAndRegisterModules()
        .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    public enum IngestOutcome { CREATED, DUPLICATE_RELEASE_KEY, SKIPPED_WAITLIST_OWNED, SKIPPED_EMPTY_OR_UNRELATED }

    public enum WaitlistFaultPoint {
        NONE,
        MATCH_AFTER_PLAN_INSERT,
        MATCH_AFTER_HOLD_CREATE,
        MATCH_AFTER_OFFER_INSERT,
        MATCH_AFTER_WORK_COMPLETE,
        ACCEPT_AFTER_CONFIRM,
        ACCEPT_AFTER_OFFER_UPDATE,
        DECLINE_AFTER_HOLD_REVOKE,
        WITHDRAW_AFTER_HOLD_REVOKE
    }

    @FunctionalInterface
    public interface WaitlistFaultHook {
        void onStage(WaitlistFaultPoint point);
    }

    public record ItemCondition(
        UUID itemId,
        LocalDate earliestDate,
        LocalDate latestDate,
        List<TimeInterval> allowedWindows,
        Set<UUID> requiredEquipmentIds,
        Set<UUID> requiredStaffIds
    ) {}

    public record CreateEntryCommand(
        UUID orderId,
        long orderRevision,
        String mode,
        List<ItemCondition> itemConditions,
        int noticeSeconds,
        boolean allowSubstitution,
        UUID idempotencyKey
    ) {}

    public record EntrySummary(
        UUID entryId,
        UUID orderId,
        long orderRevision,
        String mode,
        String state,
        long version,
        long queueSeq,
        int noticeSeconds,
        boolean allowSubstitution,
        Instant registeredAt,
        String lastMatchReason,
        Instant lastCheckedAt,
        boolean replayed
    ) {}

    public record EntryPage(List<EntrySummary> items, String nextCursor, boolean hasMore) {}

    public record OfferTaskSlot(
        UUID itemId,
        Instant serviceStart,
        Instant serviceEnd,
        String zoneId,
        List<UUID> unitIds
    ) {}

    public record OfferDetail(
        UUID offerId,
        UUID entryId,
        long entryVersion,
        UUID chainId,
        UUID planId,
        String planDigest,
        UUID holdId,
        String state,
        long version,
        Instant createdAt,
        Instant expiresAt,
        Instant serverTime,
        boolean effectiveExpired,
        Instant terminalAt,
        String terminalReason,
        UUID resultAppointmentId,
        Long resultAppointmentVersion,
        List<OfferTaskSlot> tasks
    ) {}

    public record EntryDetail(
        EntrySummary entry,
        OfferDetail activeOffer,
        List<OfferDetail> offerHistory,
        Instant serverTime
    ) {}

    public record AcceptOfferCommand(long expectedVersion, String planDigest, UUID idempotencyKey) {}

    public record AcceptOfferResult(
        UUID offerId,
        UUID entryId,
        String offerState,
        long offerVersion,
        String entryState,
        UUID appointmentId,
        long appointmentVersion,
        String appointmentStatus,
        Instant confirmedAt,
        boolean replayed
    ) {}

    public record DeclineOfferCommand(long expectedVersion, UUID idempotencyKey) {}

    public record DeclineOfferResult(
        UUID offerId,
        UUID entryId,
        String offerState,
        long offerVersion,
        String entryState,
        long entryVersion,
        long newQueueSeq,
        String policyNote,
        boolean replayed
    ) {}

    public record WithdrawEntryResult(
        UUID entryId,
        String entryState,
        long entryVersion,
        UUID revokedOfferId,
        String policyNote,
        boolean replayed
    ) {}

    public record ClaimedWork(
        UUID tenantId,
        UUID workId,
        String releaseKey,
        String sourceKind,
        UUID sourceId,
        long sourceVersion,
        String releasePayloadJson,
        String releaseDigest,
        UUID chainId,
        int depth,
        int oppSeq,
        long registrationWatermark,
        Integer cursorPriority,
        Long cursorSeq,
        UUID cursorEntryId,
        int attempt,
        long fence,
        Instant leaseUntil
    ) {}

    public record WorkRunResult(
        UUID workId,
        String finalState,
        UUID createdOfferId,
        int entriesScanned,
        String stopReason,
        String solverEngine
    ) {}

    private final JdbcTemplate readJdbc;
    private final IdentityService identity;
    private final InternalBookingHoldService holdService;
    private final InternalAppointmentConfirmService confirmService;
    private final HoldExpiryService expiryService;
    private final TransactionalOutbox outbox;
    private final CpSatDelegate cpSatDelegate;
    private final WaitlistRedisHintStore redisHintStore;
    private final long solveBudgetMs;
    private final AtomicLong redisHintHits = new AtomicLong(0);
    private final AtomicLong pgBackfills = new AtomicLong(0);

    public WaitlistService(
        DataSource dataSource,
        IdentityService identity,
        CpSatDelegate cpSatDelegate,
        WaitlistRedisHintStore redisHintStore,
        long solveBudgetMs
    ) {
        Objects.requireNonNull(dataSource);
        this.readJdbc = new JdbcTemplate(dataSource);
        this.identity = Objects.requireNonNull(identity);
        this.holdService = new InternalBookingHoldService(dataSource, identity,
            (t, id) -> Optional.empty(), new HoldPolicy(HOLD_TTL, MAX_ACTIVE_HOLDS_PER_PATIENT));
        this.confirmService = new InternalAppointmentConfirmService(dataSource, identity);
        this.expiryService = new HoldExpiryService(dataSource, identity);
        this.outbox = new TransactionalOutbox(dataSource);
        this.cpSatDelegate = cpSatDelegate;
        this.redisHintStore = redisHintStore != null ? redisHintStore : WaitlistRedisHintStore.disabled();
        this.solveBudgetMs = Math.max(500L, solveBudgetMs);
    }

    public WaitlistRedisHintStore redisHintStore() { return redisHintStore; }
    public long redisHintHits() { return redisHintHits.get(); }
    public long pgBackfills() { return pgBackfills.get(); }

    // =========================================================================
    // 1. POST /waitlist/entries (NEW mode registration)
    // =========================================================================

    public EntrySummary createEntry(Actor actor, UUID tenantId, CreateEntryCommand cmd) {
        Objects.requireNonNull(actor);
        Objects.requireNonNull(tenantId);
        Objects.requireNonNull(cmd);
        if (cmd.idempotencyKey() == null) throw new IllegalArgumentException("Idempotency-Key required");
        if (cmd.orderId() == null || cmd.orderRevision() < 1) throw new IllegalArgumentException("invalid orderId/orderRevision");
        if (cmd.noticeSeconds() < 0 || cmd.noticeSeconds() > 86400 * 30) throw new IllegalArgumentException("invalid noticeSeconds");
        if ("CHANGE".equalsIgnoreCase(cmd.mode())) {
            throw new HoldException(ErrorCode.CONFLICT, "existing-appointment CHANGE waitlist is not enabled in D-M05-01");
        }
        if (cmd.mode() != null && !"NEW".equalsIgnoreCase(cmd.mode())) {
            throw new IllegalArgumentException("invalid waitlist mode: " + cmd.mode());
        }
        if (cmd.itemConditions() == null || cmd.itemConditions().isEmpty()) {
            throw new IllegalArgumentException("itemConditions must be non-empty");
        }

        String constraintsJson = serializeItemConditions(cmd.itemConditions(), cmd.noticeSeconds(), cmd.allowSubstitution());
        String constraintDigest = CanonicalHoldPlan.sha256Hex(constraintsJson);
        String reqDigest = CanonicalHoldPlan.sha256Hex(
            "WL_CREATE|" + tenantId + "|" + cmd.orderId() + "|" + cmd.orderRevision() + "|NEW|" + constraintDigest);

        record CreatedWithIndex(EntrySummary summary, Map<UUID, List<LocalDate>> datesByExamItem) {}

        CreatedWithIndex created = executeWithRetry(() -> identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
            var jdbc = ctx.jdbc();
            var self = ctx.identity();

            // 1. Idempotency receipt check
            var rec = findReceiptInTx(jdbc, tenantId, self.principalId(), OP_CREATE_ENTRY, cmd.idempotencyKey(), reqDigest);
            if (rec.isPresent()) {
                return new CreatedWithIndex(parseEntrySummaryReplay(rec.get()), Map.of());
            }

            // 2. Verify order belongs to patient & revision matches latest
            var ordRows = jdbc.query("""
                SELECT patient_id, (SELECT max(revision) FROM exam_order_revision r WHERE r.tenant_id=o.tenant_id AND r.order_id=o.id) AS max_rev
                FROM exam_order o WHERE o.tenant_id=? AND o.id=?
                """, (rs, n) -> new Object[]{rs.getObject(1, UUID.class), rs.getLong(2)}, tenantId, cmd.orderId());
            if (ordRows.isEmpty() || !self.patientId().equals(ordRows.getFirst()[0])) {
                throw new IdentityService.NotFound();
            }
            long maxRev = (Long) ordRows.getFirst()[1];
            if (maxRev != cmd.orderRevision()) {
                throw new HoldException(ErrorCode.STALE, "order revision mismatch: expected " + cmd.orderRevision() + ", actual " + maxRev);
            }

            // 3. Ensure no active hold or non-cancelled appointment already exists for this order
            Integer activeCommitments = jdbc.queryForObject("""
                SELECT (SELECT count(*) FROM booking_hold WHERE tenant_id=? AND order_id=? AND (state='HELD' OR (state='CONFIRMED' AND commitment_ended_at IS NULL)))
                     + (SELECT count(*) FROM appointment WHERE tenant_id=? AND order_id=? AND status <> 'CANCELLED')
                """, Integer.class, tenantId, cmd.orderId(), tenantId, cmd.orderId());
            if (activeCommitments != null && activeCommitments > 0) {
                throw new HoldException(ErrorCode.CONFLICT, "order already has an active hold or appointment");
            }

            // 4. Ensure no active waitlist_entry already exists for this order
            Integer activeWl = jdbc.queryForObject("""
                SELECT count(*) FROM waitlist_entry WHERE tenant_id=? AND order_id=? AND state IN ('WAITING','INVITED')
                """, Integer.class, tenantId, cmd.orderId());
            if (activeWl != null && activeWl > 0) {
                throw new HoldException(ErrorCode.CONFLICT, "active waitlist entry already exists for this order");
            }

            // 5. Load all order items & validate full-order coverage + WAITLIST_NEW booking policy + compliant date
            var bindings = jdbc.query("""
                SELECT b.item_id, s.exam_item_id, s.payload->'bookingPolicy'
                FROM exam_order_rule_binding b
                JOIN exam_rule_snapshot s ON (s.tenant_id, s.id) = (b.tenant_id, b.rule_ref)
                WHERE b.tenant_id=? AND b.order_id=? AND b.revision=?
                ORDER BY b.item_id
                """, (rs, n) -> new Object[]{rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3)},
                tenantId, cmd.orderId(), cmd.orderRevision());
            if (bindings.isEmpty()) throw new HoldException(ErrorCode.CONFLICT, "order has no rule bindings");

            var condByItem = new LinkedHashMap<UUID, ItemCondition>();
            for (var ic : cmd.itemConditions()) {
                if (ic.itemId() == null || ic.earliestDate() == null || ic.latestDate() == null
                    || ic.latestDate().isBefore(ic.earliestDate())
                    || ic.allowedWindows() == null || ic.allowedWindows().isEmpty()) {
                    throw new IllegalArgumentException("invalid item condition for " + ic.itemId());
                }
                if (condByItem.put(ic.itemId(), ic) != null) {
                    throw new IllegalArgumentException("duplicate itemId in itemConditions: " + ic.itemId());
                }
            }
            if (condByItem.size() != bindings.size()) {
                throw new IllegalArgumentException("NEW waitlist must specify conditions for every item in the order");
            }

            Instant now = dbClock(jdbc);
            var nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
            var datesByExamItem = new LinkedHashMap<UUID, List<LocalDate>>();
            var examItemByItemId = new LinkedHashMap<UUID, UUID>();

            for (var b : bindings) {
                UUID itemId = (UUID) b[0];
                UUID examItemId = (UUID) b[1];
                String policyJson = (String) b[2];
                ItemCondition ic = condByItem.get(itemId);
                if (ic == null) throw new IllegalArgumentException("missing condition for order item " + itemId);
                BookingRules rules = parseBookingRules(policyJson);
                if (rules == null || !rules.waitlistAllowed()) {
                    throw new HoldException(ErrorCode.CONFLICT, "WAITLIST_NEW not allowed by booking policy for item " + itemId);
                }
                // Validate at least one compliant date in [earliestDate, latestDate] ∩ [firstDate, lastDate]
                LocalDate loDate = ic.earliestDate().isAfter(rules.firstDate()) ? ic.earliestDate() : rules.firstDate();
                LocalDate hiDate = ic.latestDate().isBefore(rules.lastDate()) ? ic.latestDate() : rules.lastDate();
                if (hiDate.isBefore(loDate)) {
                    throw new HoldException(ErrorCode.CONFLICT, "no compliant waitlist date within booking policy window for item " + itemId);
                }
                // Verify any specified requiredEquipmentIds / requiredStaffIds exist in tenant
                if (ic.requiredEquipmentIds() != null) {
                    for (UUID eqId : ic.requiredEquipmentIds()) {
                        Integer c = jdbc.queryForObject("SELECT count(*) FROM equipment WHERE tenant_id=? AND id=?", Integer.class, tenantId, eqId);
                        if (c == null || c != 1) throw new IllegalArgumentException("unknown equipmentId: " + eqId);
                    }
                }
                if (ic.requiredStaffIds() != null) {
                    for (UUID stId : ic.requiredStaffIds()) {
                        Integer c = jdbc.queryForObject("SELECT count(*) FROM staff_resource WHERE tenant_id=? AND id=?", Integer.class, tenantId, stId);
                        if (c == null || c != 1) throw new IllegalArgumentException("unknown staffResourceId: " + stId);
                    }
                }
                // Validate WAITLIST_NEW action on at least one window end
                boolean hasValidWindow = false;
                for (var w : ic.allowedWindows()) {
                    if (w.end().isAfter(now)) {
                        try {
                            IdentityService.validateBookingActionInTx(rules, BookingAction.WAITLIST_NEW, w.start(), now);
                            hasValidWindow = true;
                            break;
                        } catch (IdentityService.Conflict ignored) {
                            // Try window end minus 1 second as upper bound feasibility check
                            try {
                                IdentityService.validateBookingActionInTx(rules, BookingAction.WAITLIST_NEW, w.end().minusSeconds(1), now);
                                hasValidWindow = true;
                                break;
                            } catch (IdentityService.Conflict ignored2) {}
                        }
                    }
                }
                if (!hasValidWindow) {
                    throw new HoldException(ErrorCode.CONFLICT, "waitlist windows outside WAITLIST_NEW policy bounds for item " + itemId);
                }
                examItemByItemId.put(itemId, examItemId);
                var days = datesByExamItem.computeIfAbsent(examItemId, k -> new ArrayList<>());
                for (LocalDate d = loDate; !d.isAfter(hiDate) && days.size() < 60; d = d.plusDays(1)) {
                    if (!days.contains(d)) days.add(d);
                }
            }

            // 6. Allocate per-tenant monotonic queue_seq inside tenant root lock
            Long seq = jdbc.queryForObject("""
                INSERT INTO waitlist_tenant_seq(tenant_id, last_seq) VALUES (?, 1)
                ON CONFLICT (tenant_id) DO UPDATE SET last_seq = waitlist_tenant_seq.last_seq + 1
                RETURNING last_seq
                """, Long.class, tenantId);

            UUID entryId = UUID.randomUUID();
            String targetItemsJson = toJson(condByItem.keySet().stream().map(UUID::toString).toList());
            jdbc.update("""
                INSERT INTO waitlist_entry(
                    tenant_id, id, patient_id, authorizing_principal_id, order_id, order_revision,
                    mode, target_item_ids, constraints, constraint_digest, notice_seconds, allow_substitution,
                    authorized_priority, priority_source_version, registered_at, original_seq, queue_seq,
                    state, version
                ) VALUES (?,?,?,?,?,?,'NEW',?::jsonb,?::jsonb,?,?,?,0,0,?,?,?,'WAITING',1)
                """, tenantId, entryId, self.patientId(), self.principalId(), cmd.orderId(), cmd.orderRevision(),
                targetItemsJson, constraintsJson, constraintDigest, cmd.noticeSeconds(), cmd.allowSubstitution(),
                nowOdt, seq, seq);

            for (var ic : cmd.itemConditions()) {
                String winJson = toJson(ic.allowedWindows().stream()
                    .map(w -> Map.of("start", w.start().toString(), "end", w.end().toString())).toList());
                String eqJson = toJson(ic.requiredEquipmentIds() == null ? List.of() : ic.requiredEquipmentIds().stream().map(UUID::toString).sorted().toList());
                String stJson = toJson(ic.requiredStaffIds() == null ? List.of() : ic.requiredStaffIds().stream().map(UUID::toString).sorted().toList());
                jdbc.update("""
                    INSERT INTO waitlist_entry_item(
                        tenant_id, entry_id, item_id, exam_item_id, earliest_date, latest_date,
                        allowed_windows, required_equipment_ids, required_staff_ids
                    ) VALUES (?,?,?,?,?,?,?::jsonb,?::jsonb,?::jsonb)
                    """, tenantId, entryId, ic.itemId(), examItemByItemId.get(ic.itemId()),
                    ic.earliestDate(), ic.latestDate(), winJson, eqJson, stJson);
            }

            var summary = new EntrySummary(entryId, cmd.orderId(), cmd.orderRevision(), "NEW", "WAITING",
                1L, seq, cmd.noticeSeconds(), cmd.allowSubstitution(), now, null, null, false);
            saveReceiptInTx(jdbc, tenantId, self.principalId(), OP_CREATE_ENTRY, cmd.idempotencyKey(),
                reqDigest, entryId, 1L, toJson(summary), nowOdt);

            return new CreatedWithIndex(summary, datesByExamItem);
        }));

        // Update advisory Redis ZSet hints AFTER PG commit (never inside tx!)
        if (!created.summary().replayed() && !created.datesByExamItem().isEmpty()) {
            redisHintStore.indexEntry(tenantId, created.summary().entryId(), 0, created.summary().queueSeq(), created.datesByExamItem());
        }
        return created.summary();
    }

    // =========================================================================
    // 2. GET /waitlist/entries & GET /waitlist/entries/{id}
    // =========================================================================

    public EntryPage listEntries(Actor actor, UUID tenantId, Instant cursorRegisteredAt, UUID cursorId, int limit) {
        if (!actor.tenantId().equals(tenantId)) throw new IdentityService.Denied();
        var self = identity.currentIdentity(actor);
        if (!self.roles().contains("PATIENT") || self.patientId() == null) throw new IdentityService.Denied();
        int effLimit = Math.max(1, Math.min(50, limit));

        List<EntrySummary> rows;
        if (cursorRegisteredAt == null || cursorId == null) {
            rows = readJdbc.query("""
                SELECT id, order_id, order_revision, mode, state, version, queue_seq, notice_seconds,
                       allow_substitution, registered_at, last_match_reason, last_checked_at
                FROM waitlist_entry
                WHERE tenant_id = ? AND patient_id = ?
                ORDER BY registered_at DESC, id DESC
                LIMIT ?
                """, (rs, n) -> mapEntrySummary(rs), tenantId, self.patientId(), effLimit + 1);
        } else {
            var curOdt = OffsetDateTime.ofInstant(cursorRegisteredAt, ZoneOffset.UTC);
            rows = readJdbc.query("""
                SELECT id, order_id, order_revision, mode, state, version, queue_seq, notice_seconds,
                       allow_substitution, registered_at, last_match_reason, last_checked_at
                FROM waitlist_entry
                WHERE tenant_id = ? AND patient_id = ?
                  AND (registered_at < ? OR (registered_at = ? AND id < ?))
                ORDER BY registered_at DESC, id DESC
                LIMIT ?
                """, (rs, n) -> mapEntrySummary(rs), tenantId, self.patientId(), curOdt, curOdt, cursorId, effLimit + 1);
        }
        boolean hasMore = rows.size() > effLimit;
        List<EntrySummary> page = hasMore ? List.copyOf(rows.subList(0, effLimit)) : List.copyOf(rows);
        String nextCursor = null;
        if (hasMore && !page.isEmpty()) {
            var last = page.getLast();
            nextCursor = CanonicalHoldPlan.toEpochMicros(last.registeredAt()) + ":" + last.entryId();
        }
        return new EntryPage(page, nextCursor, hasMore);
    }

    /** Read-only detail: computes effectiveExpired at DB clock; NEVER mutates state in GET! */
    public Optional<EntryDetail> getEntry(Actor actor, UUID tenantId, UUID entryId, int offerLimit) {
        if (!actor.tenantId().equals(tenantId)) throw new IdentityService.Denied();
        var self = identity.currentIdentity(actor);
        if (!self.roles().contains("PATIENT") || self.patientId() == null) throw new IdentityService.Denied();
        int effOfferLimit = Math.max(1, Math.min(50, offerLimit));

        Instant serverTime = dbClock(readJdbc);
        var entries = readJdbc.query("""
            SELECT id, order_id, order_revision, mode, state, version, queue_seq, notice_seconds,
                   allow_substitution, registered_at, last_match_reason, last_checked_at
            FROM waitlist_entry
            WHERE tenant_id = ? AND id = ? AND patient_id = ?
            """, (rs, n) -> mapEntrySummary(rs), tenantId, entryId, self.patientId());
        if (entries.isEmpty()) return Optional.empty();
        EntrySummary entry = entries.getFirst();

        var offers = readJdbc.query("""
            SELECT o.id, o.entry_id, o.entry_version, o.chain_id, o.plan_id, o.plan_digest, o.hold_id,
                   o.state, o.version, o.created_at, o.expires_at, o.terminal_at, o.terminal_reason,
                   o.result_appointment_id, o.result_appointment_version, p.canonical_plan::text
            FROM waitlist_offer o
            JOIN schedule_plan p ON (p.tenant_id, p.id) = (o.tenant_id, o.plan_id)
            WHERE o.tenant_id = ? AND o.entry_id = ?
            ORDER BY o.created_at DESC, o.id DESC
            LIMIT ?
            """, (rs, n) -> mapOfferDetail(rs, serverTime), tenantId, entryId, effOfferLimit);

        OfferDetail active = offers.stream().filter(o -> "PENDING".equals(o.state())).findFirst().orElse(null);
        return Optional.of(new EntryDetail(entry, active, offers, serverTime));
    }

    // =========================================================================
    // 3. POST /waitlist/offers/{offerId}/accept
    // =========================================================================

    public AcceptOfferResult acceptOffer(Actor actor, UUID tenantId, UUID offerId, AcceptOfferCommand cmd) {
        return acceptOffer(actor, tenantId, offerId, cmd, p -> {});
    }

    public AcceptOfferResult acceptOffer(Actor actor, UUID tenantId, UUID offerId, AcceptOfferCommand cmd, WaitlistFaultHook faultHook) {
        Objects.requireNonNull(actor);
        Objects.requireNonNull(tenantId);
        Objects.requireNonNull(offerId);
        Objects.requireNonNull(cmd);
        if (cmd.idempotencyKey() == null || cmd.expectedVersion() < 1 || cmd.planDigest() == null || cmd.planDigest().isBlank()) {
            throw new IllegalArgumentException("invalid acceptOffer command");
        }
        WaitlistFaultHook hook = faultHook == null ? p -> {} : faultHook;
        String reqDigest = CanonicalHoldPlan.sha256Hex(
            "WL_ACCEPT|" + tenantId + "|" + offerId + "|" + cmd.expectedVersion() + "|" + cmd.planDigest());

        // Track if offer is found expired inside lock -> expire in separate clean tx so expiry is NOT rolled back (§5.1 #4!)
        var expiredHoldToClean = new UUID[1];

        try {
            return executeWithRetry(() -> identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
                var jdbc = ctx.jdbc();
                var self = ctx.identity();

                // 1. Verify offer ownership BEFORE receipt replay
                var offers = jdbc.query("""
                    SELECT o.entry_id, o.entry_version, o.work_id, o.chain_id, o.plan_id, o.plan_digest,
                           o.hold_id, o.state, o.version, o.expires_at, e.patient_id, e.version AS cur_entry_ver, e.state AS entry_state
                    FROM waitlist_offer o
                    JOIN waitlist_entry e ON (e.tenant_id, e.id) = (o.tenant_id, o.entry_id)
                    WHERE o.tenant_id = ? AND o.id = ?
                    FOR UPDATE OF o, e
                    """, (rs, n) -> new Object[]{
                        rs.getObject(1, UUID.class), rs.getLong(2), rs.getObject(3, UUID.class),
                        rs.getObject(4, UUID.class), rs.getObject(5, UUID.class), rs.getString(6),
                        rs.getObject(7, UUID.class), rs.getString(8), rs.getLong(9),
                        rs.getObject(10, OffsetDateTime.class).toInstant(),
                        rs.getObject(11, UUID.class), rs.getLong(12), rs.getString(13)
                    }, tenantId, offerId);
                if (offers.isEmpty()) throw new IdentityService.NotFound();
                var of = offers.getFirst();
                if (!self.patientId().equals(of[10])) throw new IdentityService.NotFound();

                // 2. Idempotency receipt check
                var rec = findReceiptInTx(jdbc, tenantId, self.principalId(), OP_ACCEPT_OFFER, cmd.idempotencyKey(), reqDigest);
                if (rec.isPresent()) {
                    return parseAcceptResultReplay(rec.get());
                }

                UUID entryId = (UUID) of[0];
                UUID workId = (UUID) of[2];
                UUID chainId = (UUID) of[3];
                String planDigest = (String) of[5];
                UUID holdId = (UUID) of[6];
                String offerState = (String) of[7];
                long offerVer = (Long) of[8];
                Instant expiresAt = (Instant) of[9];
                String entryState = (String) of[12];

                if (!"PENDING".equals(offerState)) {
                    throw new HoldException(ErrorCode.INVALID_STATE, "waitlist offer is not PENDING: " + offerState);
                }
                if (offerVer != cmd.expectedVersion()) {
                    throw new HoldException(ErrorCode.STALE, "waitlist offer version mismatch");
                }
                if (!planDigest.equals(cmd.planDigest())) {
                    throw new HoldException(ErrorCode.CONFLICT, "waitlist offer planDigest mismatch");
                }
                if (!"INVITED".equals(entryState)) {
                    throw new HoldException(ErrorCode.INVALID_STATE, "waitlist entry is not INVITED: " + entryState);
                }

                // 3. Single DB clock decision point AFTER locks held: strictly now < expiresAt!
                Instant now = dbClock(jdbc);
                if (!now.isBefore(expiresAt)) {
                    expiredHoldToClean[0] = holdId;
                    throw new HoldException(ErrorCode.INVALID_STATE, "waitlist offer expired at DB clock");
                }

                // 4. Confirm the underlying Hold in the EXACT same root transaction (no double deduction!)
                UUID confirmIdemKey = UUID.nameUUIDFromBytes(("wl-accept:" + tenantId + ":" + offerId).getBytes(StandardCharsets.UTF_8));
                var confirmCmd = new ConfirmCommand(holdId, 1L, planDigest, confirmIdemKey);
                String confirmReqDigest = CanonicalHoldPlan.requestDigest(tenantId, self.principalId(), holdId, planDigest);
                ConfirmResult conf = confirmService.confirmInTx(jdbc, self, actor, tenantId, confirmCmd, confirmReqDigest, p -> {}, true);
                hook.onStage(WaitlistFaultPoint.ACCEPT_AFTER_CONFIRM);

                // 5. Transition offer PENDING -> ACCEPTED and entry INVITED -> FULFILLED
                var confOdt = OffsetDateTime.ofInstant(conf.confirmedAt(), ZoneOffset.UTC);
                long nextOfferVer = offerVer + 1;
                int updOffer = jdbc.update("""
                    UPDATE waitlist_offer
                    SET state = 'ACCEPTED', version = ?, terminal_at = ?, terminal_reason = 'ACCEPTED_BY_PATIENT',
                        result_appointment_id = ?, result_appointment_version = ?
                    WHERE tenant_id = ? AND id = ? AND state = 'PENDING' AND version = ?
                    """, nextOfferVer, confOdt, conf.appointmentId(), conf.appointmentVersion(), tenantId, offerId, offerVer);
                if (updOffer != 1) throw new HoldException(ErrorCode.CONFLICT, "failed to mark waitlist offer ACCEPTED");

                jdbc.update("""
                    UPDATE waitlist_entry
                    SET state = 'FULFILLED', version = version + 1, terminal_at = ?,
                        last_match_reason = 'FULFILLED', last_checked_at = ?
                    WHERE tenant_id = ? AND id = ? AND state = 'INVITED'
                    """, confOdt, confOdt, tenantId, entryId);
                hook.onStage(WaitlistFaultPoint.ACCEPT_AFTER_OFFER_UPDATE);

                outbox.append(tenantId.toString(),
                    HoldEventEnvelope.waitlistOfferTerminalEventId(tenantId, offerId, nextOfferVer),
                    HoldEventEnvelope.waitlistOfferTerminal(tenantId, offerId, entryId, chainId,
                        nextOfferVer, "ACCEPTED", "ACCEPTED_BY_PATIENT", conf.confirmedAt()));

                // 6. Enqueue continuation for residual (R \ A) if non-empty
                enqueueAcceptRemainderInTx(jdbc, tenantId, chainId, workId, offerId, nextOfferVer, holdId, confOdt);

                var res = new AcceptOfferResult(offerId, entryId, "ACCEPTED", nextOfferVer, "FULFILLED",
                    conf.appointmentId(), conf.appointmentVersion(), conf.appointmentStatus(), conf.confirmedAt(), false);
                saveReceiptInTx(jdbc, tenantId, self.principalId(), OP_ACCEPT_OFFER, cmd.idempotencyKey(),
                    reqDigest, offerId, nextOfferVer, toJson(res), confOdt);
                return res;
            }));
        } catch (HoldException hex) {
            if (expiredHoldToClean[0] != null) {
                // Commit authoritative expiry in its own clean transaction so expiry is NOT rolled back (§5.1 #4!)
                expiryService.releaseExpiredHold(tenantId, expiredHoldToClean[0], 1L);
            }
            throw hex;
        }
    }

    // =========================================================================
    // 4. POST /waitlist/offers/{offerId}/decline
    // =========================================================================

    public DeclineOfferResult declineOffer(Actor actor, UUID tenantId, UUID offerId, DeclineOfferCommand cmd) {
        return declineOffer(actor, tenantId, offerId, cmd, p -> {});
    }

    public DeclineOfferResult declineOffer(Actor actor, UUID tenantId, UUID offerId, DeclineOfferCommand cmd, WaitlistFaultHook faultHook) {
        Objects.requireNonNull(actor);
        Objects.requireNonNull(tenantId);
        Objects.requireNonNull(offerId);
        Objects.requireNonNull(cmd);
        if (cmd.idempotencyKey() == null || cmd.expectedVersion() < 1) {
            throw new IllegalArgumentException("invalid declineOffer command");
        }
        WaitlistFaultHook hook = faultHook == null ? p -> {} : faultHook;
        String reqDigest = CanonicalHoldPlan.sha256Hex("WL_DECLINE|" + tenantId + "|" + offerId + "|" + cmd.expectedVersion());

        return executeWithRetry(() -> identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
            var jdbc = ctx.jdbc();
            var self = ctx.identity();

            var offers = jdbc.query("""
                SELECT o.entry_id, o.work_id, o.chain_id, o.hold_id, o.state, o.version, e.patient_id, e.version AS cur_entry_ver
                FROM waitlist_offer o
                JOIN waitlist_entry e ON (e.tenant_id, e.id) = (o.tenant_id, o.entry_id)
                WHERE o.tenant_id = ? AND o.id = ?
                FOR UPDATE OF o, e
                """, (rs, n) -> new Object[]{
                    rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                    rs.getObject(4, UUID.class), rs.getString(5), rs.getLong(6),
                    rs.getObject(7, UUID.class), rs.getLong(8)
                }, tenantId, offerId);
            if (offers.isEmpty()) throw new IdentityService.NotFound();
            var of = offers.getFirst();
            if (!self.patientId().equals(of[6])) throw new IdentityService.NotFound();

            var rec = findReceiptInTx(jdbc, tenantId, self.principalId(), OP_DECLINE_OFFER, cmd.idempotencyKey(), reqDigest);
            if (rec.isPresent()) return parseDeclineResultReplay(rec.get());

            UUID entryId = (UUID) of[0];
            UUID workId = (UUID) of[1];
            UUID chainId = (UUID) of[2];
            UUID holdId = (UUID) of[3];
            String offerState = (String) of[4];
            long offerVer = (Long) of[5];
            long entryVer = (Long) of[7];

            if (!"PENDING".equals(offerState)) {
                throw new HoldException(ErrorCode.INVALID_STATE, "waitlist offer is not PENDING: " + offerState);
            }
            if (offerVer != cmd.expectedVersion()) {
                throw new HoldException(ErrorCode.STALE, "waitlist offer version mismatch");
            }

            Instant now = dbClock(jdbc);
            var nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

            // Capture returned unit spans & quantities BEFORE revoking the hold
            var returnedUnits = collectActiveHoldUnits(jdbc, tenantId, holdId);
            var returnedQtys = collectActiveHoldQtys(jdbc, tenantId, holdId);

            // Revoke underlying hold (REVOKED, NOT EXPIRED!) in same root transaction
            expiryService.releaseHoldInTx(jdbc, tenantId, holdId, 1L, false, "REVOKED", "WAITLIST_OFFER_DECLINED", p -> {});
            hook.onStage(WaitlistFaultPoint.DECLINE_AFTER_HOLD_REVOKE);

            long nextOfferVer = offerVer + 1;
            jdbc.update("""
                UPDATE waitlist_offer
                SET state = 'DECLINED', version = ?, terminal_at = ?, terminal_reason = 'DECLINED_BY_PATIENT'
                WHERE tenant_id = ? AND id = ? AND state = 'PENDING' AND version = ?
                """, nextOfferVer, nowOdt, tenantId, offerId, offerVer);

            // Re-queue entry at fresh tail queue_seq (preserving registered_at & original_seq; never re-invited in same chain!)
            Long newSeq = jdbc.queryForObject("""
                INSERT INTO waitlist_tenant_seq(tenant_id, last_seq) VALUES (?, 1)
                ON CONFLICT (tenant_id) DO UPDATE SET last_seq = waitlist_tenant_seq.last_seq + 1
                RETURNING last_seq
                """, Long.class, tenantId);
            long nextEntryVer = entryVer + 1;
            jdbc.update("""
                UPDATE waitlist_entry
                SET state = 'WAITING', queue_seq = ?, version = ?, last_match_reason = 'OFFER_DECLINED_REQUEUED', last_checked_at = ?
                WHERE tenant_id = ? AND id = ? AND state = 'INVITED'
                """, newSeq, nextEntryVer, nowOdt, tenantId, entryId);

            outbox.append(tenantId.toString(),
                HoldEventEnvelope.waitlistOfferTerminalEventId(tenantId, offerId, nextOfferVer),
                HoldEventEnvelope.waitlistOfferTerminal(tenantId, offerId, entryId, chainId,
                    nextOfferVer, "DECLINED", "DECLINED_BY_PATIENT", now));

            HoldExpiryService.enqueueOfferContinuationInTx(jdbc, tenantId, chainId, workId, offerId, nextOfferVer,
                returnedUnits, returnedQtys, nowOdt);

            var res = new DeclineOfferResult(offerId, entryId, "DECLINED", nextOfferVer, "WAITING", nextEntryVer, newSeq,
                "已拒绝本次邀请并安全释放预占资源；您的候补登记已保留并重新排至当前队尾，本次释放链路内不再重复向您发出邀请。", false);
            saveReceiptInTx(jdbc, tenantId, self.principalId(), OP_DECLINE_OFFER, cmd.idempotencyKey(),
                reqDigest, offerId, nextOfferVer, toJson(res), nowOdt);
            return res;
        }));
    }

    // =========================================================================
    // 5. DELETE /waitlist/entries/{entryId} (If-Match expectedVersion)
    // =========================================================================

    public WithdrawEntryResult withdrawEntry(Actor actor, UUID tenantId, UUID entryId, long expectedVersion, UUID idempotencyKey) {
        return withdrawEntry(actor, tenantId, entryId, expectedVersion, idempotencyKey, p -> {});
    }

    public WithdrawEntryResult withdrawEntry(Actor actor, UUID tenantId, UUID entryId, long expectedVersion,
                                             UUID idempotencyKey, WaitlistFaultHook faultHook) {
        Objects.requireNonNull(actor);
        Objects.requireNonNull(tenantId);
        Objects.requireNonNull(entryId);
        if (idempotencyKey == null || expectedVersion < 1) throw new IllegalArgumentException("invalid withdrawEntry args");
        WaitlistFaultHook hook = faultHook == null ? p -> {} : faultHook;
        String reqDigest = CanonicalHoldPlan.sha256Hex("WL_WITHDRAW|" + tenantId + "|" + entryId + "|" + expectedVersion);

        return executeWithRetry(() -> identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
            var jdbc = ctx.jdbc();
            var self = ctx.identity();

            var entries = jdbc.query("""
                SELECT patient_id, state, version FROM waitlist_entry WHERE tenant_id=? AND id=? FOR UPDATE
                """, (rs, n) -> new Object[]{rs.getObject(1, UUID.class), rs.getString(2), rs.getLong(3)}, tenantId, entryId);
            if (entries.isEmpty() || !self.patientId().equals(entries.getFirst()[0])) throw new IdentityService.NotFound();

            var rec = findReceiptInTx(jdbc, tenantId, self.principalId(), OP_WITHDRAW_ENTRY, idempotencyKey, reqDigest);
            if (rec.isPresent()) return parseWithdrawResultReplay(rec.get());

            String state = (String) entries.getFirst()[1];
            long version = (Long) entries.getFirst()[2];
            if (!"WAITING".equals(state) && !"INVITED".equals(state)) {
                throw new HoldException(ErrorCode.INVALID_STATE, "waitlist entry is already terminal: " + state);
            }
            if (version != expectedVersion) {
                throw new HoldException(ErrorCode.STALE, "waitlist entry version mismatch");
            }

            Instant now = dbClock(jdbc);
            var nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
            UUID revokedOfferId = null;

            // If INVITED, revoke any PENDING offer & its Hold in the same root tx and continue the chain!
            var pendingOffers = jdbc.query("""
                SELECT id, work_id, chain_id, hold_id, version
                FROM waitlist_offer WHERE tenant_id=? AND entry_id=? AND state='PENDING' FOR UPDATE
                """, (rs, n) -> new Object[]{
                    rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                    rs.getObject(4, UUID.class), rs.getLong(5)
                }, tenantId, entryId);
            if (!pendingOffers.isEmpty()) {
                var of = pendingOffers.getFirst();
                UUID offerId = (UUID) of[0];
                UUID workId = (UUID) of[1];
                UUID chainId = (UUID) of[2];
                UUID holdId = (UUID) of[3];
                long offerVer = (Long) of[4];
                revokedOfferId = offerId;

                var returnedUnits = collectActiveHoldUnits(jdbc, tenantId, holdId);
                var returnedQtys = collectActiveHoldQtys(jdbc, tenantId, holdId);

                expiryService.releaseHoldInTx(jdbc, tenantId, holdId, 1L, false, "REVOKED", "WAITLIST_ENTRY_WITHDRAWN", p -> {});
                hook.onStage(WaitlistFaultPoint.WITHDRAW_AFTER_HOLD_REVOKE);

                long nextOfferVer = offerVer + 1;
                jdbc.update("""
                    UPDATE waitlist_offer
                    SET state = 'WITHDRAWN', version = ?, terminal_at = ?, terminal_reason = 'ENTRY_WITHDRAWN_BY_PATIENT'
                    WHERE tenant_id = ? AND id = ? AND state = 'PENDING' AND version = ?
                    """, nextOfferVer, nowOdt, tenantId, offerId, offerVer);

                outbox.append(tenantId.toString(),
                    HoldEventEnvelope.waitlistOfferTerminalEventId(tenantId, offerId, nextOfferVer),
                    HoldEventEnvelope.waitlistOfferTerminal(tenantId, offerId, entryId, chainId,
                        nextOfferVer, "WITHDRAWN", "ENTRY_WITHDRAWN_BY_PATIENT", now));

                HoldExpiryService.enqueueOfferContinuationInTx(jdbc, tenantId, chainId, workId, offerId, nextOfferVer,
                    returnedUnits, returnedQtys, nowOdt);
            }

            long nextVer = version + 1;
            jdbc.update("""
                UPDATE waitlist_entry
                SET state = 'WITHDRAWN', version = ?, terminal_at = ?, last_match_reason = 'WITHDRAWN_BY_PATIENT', last_checked_at = ?
                WHERE tenant_id = ? AND id = ? AND version = ?
                """, nextVer, nowOdt, nowOdt, tenantId, entryId, version);

            var res = new WithdrawEntryResult(entryId, "WITHDRAWN", nextVer, revokedOfferId,
                "已主动退出候补队列，关联待接受邀请及临时占用（如有）已一并安全撤销，后续将不再向您发出邀请。", false);
            saveReceiptInTx(jdbc, tenantId, self.principalId(), OP_WITHDRAW_ENTRY, idempotencyKey,
                reqDigest, entryId, nextVer, toJson(res), nowOdt);
            return res;
        }));
    }

    // =========================================================================
    // 6. Release Event Ingestion (ResourcesReleased + non-waitlist HoldExpired)
    // =========================================================================

    public IngestOutcome ingestOutboxEnvelopeInTx(JdbcTemplate jdbc, String envelopeJson) {
        try {
            JsonNode root = MAPPER.readTree(envelopeJson);
            String eventType = root.path("eventType").asText("");
            UUID tenantId = UUID.fromString(root.path("tenantId").asText());
            JsonNode payload = root.path("payload");

            if ("ResourcesReleased".equals(eventType)) {
                UUID changeId = UUID.fromString(payload.path("changeId").asText());
                long ver = payload.path("version").asLong(1L);
                long watermark = payload.path("registrationWatermark").asLong(0L);
                ReleaseOpportunity opp = HoldExpiryService.parseOpportunityFromPayload(payload.toString());
                if (opp.isEmpty()) return IngestOutcome.SKIPPED_EMPTY_OR_UNRELATED;
                String releaseKey = tenantId + ":CHANGE:" + changeId;
                return ingestReleaseEventInTx(jdbc, tenantId, "CHANGE_RELEASE", changeId, ver, releaseKey, opp, watermark);
            } else if ("HoldExpired".equals(eventType)) {
                if (payload.path("waitlistOwned").asBoolean(false)) {
                    return IngestOutcome.SKIPPED_WAITLIST_OWNED;
                }
                UUID holdId = UUID.fromString(payload.path("holdId").asText());
                long ver = payload.path("version").asLong(2L);
                long watermark = payload.path("registrationWatermark").asLong(0L);
                ReleaseOpportunity opp = HoldExpiryService.parseOpportunityFromPayload(payload.toString());
                if (opp.isEmpty()) return IngestOutcome.SKIPPED_EMPTY_OR_UNRELATED;
                String releaseKey = tenantId + ":EXPIRED:" + holdId + ":v" + ver;
                return ingestReleaseEventInTx(jdbc, tenantId, "HOLD_EXPIRED", holdId, ver, releaseKey, opp, watermark);
            }
            return IngestOutcome.SKIPPED_EMPTY_OR_UNRELATED;
        } catch (HoldException hex) {
            throw hex;
        } catch (Exception e) {
            throw new IllegalArgumentException("malformed release envelope", e);
        }
    }

    public IngestOutcome ingestReleaseEventInTx(
        JdbcTemplate jdbc, UUID tenantId, String sourceKind, UUID sourceId, long sourceVersion,
        String releaseKey, ReleaseOpportunity opp, long watermark
    ) {
        if (opp == null || opp.isEmpty()) return IngestOutcome.SKIPPED_EMPTY_OR_UNRELATED;
        String payloadJson = HoldExpiryService.serializeOpportunityPayload(opp);
        String releaseDigest = CanonicalHoldPlan.sha256Hex(payloadJson);

        // Logical release_key dedup: check if already ingested (even under a different Outbox eventId!)
        var existing = jdbc.query(
            "SELECT release_digest FROM waitlist_work WHERE tenant_id = ? AND release_key = ?",
            (rs, n) -> rs.getString(1), tenantId, releaseKey);
        if (!existing.isEmpty()) {
            if (!existing.getFirst().equals(releaseDigest)) {
                throw new HoldException(ErrorCode.CONFLICT, "release_key payload digest mismatch for " + releaseKey);
            }
            return IngestOutcome.DUPLICATE_RELEASE_KEY;
        }

        // If watermark was 0 (e.g. legacy event), read current tenant seq inside tx rather than rejecting
        long effWatermark = watermark;
        if (effWatermark <= 0L) {
            var wms = jdbc.queryForList("SELECT last_seq FROM waitlist_tenant_seq WHERE tenant_id = ?", Long.class, tenantId);
            effWatermark = wms.isEmpty() ? 0L : wms.getFirst();
        }
        Instant now = dbClock(jdbc);
        var nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

        UUID chainId = UUID.randomUUID();
        int chainIns = jdbc.update("""
            INSERT INTO waitlist_chain(tenant_id, chain_id, root_release_key, next_opp_seq, created_at)
            VALUES (?,?,?,2,?)
            ON CONFLICT (tenant_id, root_release_key) DO NOTHING
            """, tenantId, chainId, releaseKey, nowOdt);
        if (chainIns == 0) {
            return IngestOutcome.DUPLICATE_RELEASE_KEY;
        }

        int workIns = jdbc.update("""
            INSERT INTO waitlist_work(
                tenant_id, id, release_key, source_kind, source_id, source_version,
                release_payload, release_digest, chain_id, depth, opp_seq, registration_watermark,
                state, attempt, next_at, fence, created_at, updated_at
            ) VALUES (?,?,?,?,?,?,?::jsonb,?,?,0,1,?,'READY',0,?,0,?,?)
            ON CONFLICT (tenant_id, release_key) DO NOTHING
            """, tenantId, UUID.randomUUID(), releaseKey, sourceKind, sourceId, sourceVersion,
            payloadJson, releaseDigest, chainId, effWatermark, nowOdt, nowOdt, nowOdt);
        return workIns == 1 ? IngestOutcome.CREATED : IngestOutcome.DUPLICATE_RELEASE_KEY;
    }

    // =========================================================================
    // 7. Durable Work Claim (Lease + Fencing Token) & Matching Execution
    // =========================================================================

    /** Claims at most 1 due READY or lease-expired RUNNING work item using §5.2 FOR UPDATE SKIP LOCKED SQL. */
    public Optional<ClaimedWork> claimNextWork(Duration leaseDuration) {
        long leaseMs = Math.max(1000L, Math.min(120_000L, leaseDuration.toMillis()));
        var rows = readJdbc.query("""
            WITH pick AS (
              SELECT tenant_id, id FROM waitlist_work
              WHERE (state = 'READY' AND next_at <= clock_timestamp())
                 OR (state = 'RUNNING' AND lease_until <= clock_timestamp())
              ORDER BY next_at, id
              FOR UPDATE SKIP LOCKED
              LIMIT 1
            )
            UPDATE waitlist_work w
            SET state = 'RUNNING',
                fence = w.fence + 1,
                attempt = w.attempt + 1,
                lease_until = clock_timestamp() + (? * interval '1 millisecond'),
                updated_at = clock_timestamp()
            FROM pick p
            WHERE (w.tenant_id, w.id) = (p.tenant_id, p.id)
            RETURNING w.tenant_id, w.id, w.release_key, w.source_kind, w.source_id, w.source_version,
                      w.release_payload::text, w.release_digest, w.chain_id, w.depth, w.opp_seq,
                      w.registration_watermark, w.cursor_priority, w.cursor_seq, w.cursor_entry_id,
                      w.attempt, w.fence, w.lease_until
            """, (rs, n) -> new ClaimedWork(
                rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                rs.getString(4), rs.getObject(5, UUID.class), rs.getLong(6),
                rs.getString(7), rs.getString(8), rs.getObject(9, UUID.class),
                rs.getInt(10), rs.getInt(11), rs.getLong(12),
                (Integer) rs.getObject(13), (Long) rs.getObject(14), rs.getObject(15, UUID.class),
                rs.getInt(16), rs.getLong(17), rs.getObject(18, OffsetDateTime.class).toInstant()),
            leaseMs);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
    }

    public WorkRunResult processClaimedWork(ClaimedWork work) {
        return processClaimedWork(work, p -> {});
    }

    public WorkRunResult processClaimedWork(ClaimedWork work, WaitlistFaultHook faultHook) {
        Objects.requireNonNull(work);
        WaitlistFaultHook hook = faultHook == null ? p -> {} : faultHook;
        ReleaseOpportunity opp = HoldExpiryService.parseOpportunityFromPayload(work.releasePayloadJson());
        if (opp.isEmpty()) {
            finishWorkWithFence(work, "COMPLETED", null, "EMPTY_RELEASE", 0);
            return new WorkRunResult(work.workId(), "COMPLETED", null, 0, "EMPTY_RELEASE", "NONE");
        }

        // Check chain budgets first
        var chainStats = readJdbc.query("""
            SELECT total_offers_created, total_entries_checked FROM waitlist_chain WHERE tenant_id=? AND chain_id=?
            """, (rs, n) -> new int[]{rs.getInt(1), rs.getInt(2)}, work.tenantId(), work.chainId());
        if (chainStats.isEmpty()) {
            finishWorkWithFence(work, "FAILED", null, "CHAIN_MISSING", 0);
            return new WorkRunResult(work.workId(), "FAILED", null, 0, "CHAIN_MISSING", "NONE");
        }
        int chainOffers = chainStats.getFirst()[0];
        int chainChecked = chainStats.getFirst()[1];
        if (chainOffers >= MAX_OFFERS_PER_CHAIN || chainChecked >= MAX_ENTRIES_PER_CHAIN) {
            finishWorkWithFence(work, "INCOMPLETE", null, "CHAIN_BUDGET_EXHAUSTED", 0);
            return new WorkRunResult(work.workId(), "INCOMPLETE", null, 0, "CHAIN_BUDGET_EXHAUSTED", "NONE");
        }

        // Load already-invited entry IDs in this chain (never re-invite in same chain!)
        Set<UUID> invitedInChain = new HashSet<>(readJdbc.queryForList(
            "SELECT entry_id FROM waitlist_offer WHERE tenant_id = ? AND chain_id = ?",
            UUID.class, work.tenantId(), work.chainId()));

        // Determine candidate exam items conservatively from released units + buckets, and query Redis ZSet hint
        Set<UUID> hintIds = queryRedisHintsForRelease(work.tenantId(), opp);
        if (!hintIds.isEmpty()) redisHintHits.incrementAndGet();

        // Always read authoritative PG queue up to registration_watermark in exact (-priority, queue_seq, id) order!
        int remainingClaimBudget = Math.min(MAX_ENTRIES_PER_CLAIM, MAX_ENTRIES_PER_CHAIN - chainChecked);
        var pgCandidates = readJdbc.query("""
            SELECT id, patient_id, authorizing_principal_id, order_id, order_revision,
                   constraints::text, notice_seconds, allow_substitution, authorized_priority,
                   queue_seq, version
            FROM waitlist_entry
            WHERE tenant_id = ? AND state = 'WAITING' AND mode = 'NEW'
              AND queue_seq <= ?
            ORDER BY authorized_priority DESC, queue_seq ASC, id ASC
            LIMIT ?
            """, (rs, n) -> new CandidateEntryRow(
                rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                rs.getObject(4, UUID.class), rs.getLong(5), rs.getString(6), rs.getInt(7),
                rs.getBoolean(8), rs.getInt(9), rs.getLong(10), rs.getLong(11)),
            work.tenantId(), work.registrationWatermark(), remainingClaimBudget);

        if (redisHintStore.isEnabled() && !pgCandidates.isEmpty() && !hintIds.contains(pgCandidates.getFirst().entryId())) {
            pgBackfills.incrementAndGet();
        }

        int scanned = 0;
        String lastSolverEngine = "JAVA_DFS";

        for (var cand : pgCandidates) {
            scanned++;
            if (invitedInChain.contains(cand.entryId())) {
                continue;
            }
            // Solve with release witness outside any write lock!
            try {
                var parsedConds = parseItemConditionsFromJson(cand.constraintsJson());
                if (parsedConds.isEmpty()) continue;

                Instant winStart = parsedConds.stream().flatMap(c -> c.allowedWindows().stream())
                    .map(TimeInterval::start).min(Instant::compareTo).orElse(null);
                Instant winEnd = parsedConds.stream().flatMap(c -> c.allowedWindows().stream())
                    .map(TimeInterval::end).max(Instant::compareTo).orElse(null);
                if (winStart == null || winEnd == null || !winStart.isBefore(winEnd)) continue;

                var perItemWin = new LinkedHashMap<UUID, List<TimeInterval>>();
                var reqEq = new LinkedHashMap<UUID, Set<UUID>>();
                var reqSt = new LinkedHashMap<UUID, Set<UUID>>();
                for (var c : parsedConds) {
                    perItemWin.put(c.itemId(), c.allowedWindows());
                    if (c.requiredEquipmentIds() != null && !c.requiredEquipmentIds().isEmpty()) {
                        reqEq.put(c.itemId(), c.requiredEquipmentIds());
                    }
                    if (c.requiredStaffIds() != null && !c.requiredStaffIds().isEmpty()) {
                        reqSt.put(c.itemId(), c.requiredStaffIds());
                    }
                }
                var constraints = new PatientConstraintInput(
                    perItemWin, reqSt, reqEq, Map.of(), Map.of(), Map.of(),
                    null, false, true, null, 3, List.of());

                var solveRes = OrderCandidateFacade.solveOrderForWaitlistPrincipal(
                    identity, work.tenantId(), cand.authorizingPrincipalId(), cand.patientId(),
                    cand.orderId(), cand.orderRevision(), winStart, winEnd, constraints, opp,
                    solveBudgetMs, RoutingMode.AUTO, cpSatDelegate);
                if (solveRes.tiered() != null && solveRes.tiered().selectedPath() != null) {
                    lastSolverEngine = solveRes.tiered().selectedPath();
                }

                if (solveRes.verifiedCandidates().isEmpty()) {
                    recordEntryNoMatch(work.tenantId(), cand.entryId(), "NO_WITNESSED_PLAN");
                    continue;
                }

                var bestPlan = solveRes.verifiedCandidates().getFirst();
                // Compute offer expiry E using §5.1 #2 formula
                Instant nowCheck = dbClock(readJdbc);
                Instant planExp = CanonicalHoldPlan.truncateToMicros(solveRes.asOf().plus(PLAN_TTL));
                var bounds = new ArrayList<ItemExpiryBound>();
                for (var entryChoice : bestPlan.bindingsByItem().entrySet()) {
                    UUID itemId = entryChoice.getKey();
                    var bindingChoice = entryChoice.getValue();
                    var cfgBinding = solveRes.snapshot().bindings().stream()
                        .filter(b -> b.itemId().equals(itemId)).findFirst().orElseThrow();
                    BookingRules rules = parseBookingRulesFromRulePayload(cfgBinding.payload());
                    bounds.add(new ItemExpiryBound(
                        bindingChoice.serviceStart(),
                        bindingChoice.patientStart(),
                        rules.minLeadSeconds(),
                        rules.invitationTtlSeconds(),
                        rules.waitlistNoticeSeconds()));
                }
                var optExpiry = WaitlistMatching.computeOfferExpiry(nowCheck, planExp, cand.noticeSeconds(), bounds);
                if (optExpiry.isEmpty()) {
                    recordEntryNoMatch(work.tenantId(), cand.entryId(), "NOTICE_OR_TTL_TOO_SHORT");
                    continue;
                }

                // Build v3 TrustedCandidatePlan & attempt short-tx fenced offer reservation!
                UUID offerId = UUID.randomUUID();
                UUID groupId = UUID.randomUUID();
                var trusted = solveRes.selectPlan(bestPlan, cand.authorizingPrincipalId(), PLAN_TTL);

                UUID committedOfferId = commitOfferInShortTx(work, cand, trusted, offerId, groupId,
                    optExpiry.get(), scanned, constraintsJsonOf(constraints), hook);
                if (committedOfferId != null) {
                    return new WorkRunResult(work.workId(), "COMPLETED", committedOfferId, scanned, "OFFER_CREATED", lastSolverEngine);
                }
            } catch (IdentityService.Denied | IdentityService.NotFound authEx) {
                invalidateEntryOnPermanentAuthFailure(work.tenantId(), cand.entryId(), "PRINCIPAL_OR_ORDER_INVALID");
            } catch (HoldException hex) {
                if (hex.code() == ErrorCode.UNAUTHORIZED) {
                    invalidateEntryOnPermanentAuthFailure(work.tenantId(), cand.entryId(), "AUTHORIZATION_REVOKED");
                } else if (hex.code() == ErrorCode.STALE && hex.getMessage() != null && hex.getMessage().contains("fence")) {
                    // Stale fence! Abort immediately without touching work row!
                    return new WorkRunResult(work.workId(), "FENCE_REJECTED", null, scanned, hex.getMessage(), lastSolverEngine);
                } else {
                    recordEntryNoMatch(work.tenantId(), cand.entryId(), "RESERVE_CONFLICT:" + hex.code());
                }
            } catch (IdentityService.Conflict confEx) {
                invalidateEntryOnPermanentAuthFailure(work.tenantId(), cand.entryId(), "ORDER_REVISION_CHANGED");
            }
        }

        String stopReason = (pgCandidates.size() >= remainingClaimBudget) ? "BUDGET_REACHED" : "NO_MATCHING_ENTRY";
        String finalState = "BUDGET_REACHED".equals(stopReason) ? "INCOMPLETE" : "COMPLETED";
        finishWorkWithFence(work, finalState, null, stopReason, scanned);
        return new WorkRunResult(work.workId(), finalState, null, scanned, stopReason, lastSolverEngine);
    }

    private UUID commitOfferInShortTx(
        ClaimedWork work, CandidateEntryRow cand, TrustedCandidatePlan trusted,
        UUID offerId, UUID groupId, Instant offerExpiresAt, int scannedSoFar,
        String constraintsJson, WaitlistFaultHook hook
    ) {
        return identity.withAuthorizedWaitlistPrincipalTransaction(
            work.tenantId(), cand.authorizingPrincipalId(), cand.patientId(), ctx -> {
                var jdbc = ctx.jdbc();
                var self = ctx.identity();

                // 1. Verify work fence & active lease BEFORE writing anything!
                var workRows = jdbc.query("""
                    SELECT state, fence, lease_until FROM waitlist_work WHERE tenant_id=? AND id=? FOR UPDATE
                    """, (rs, n) -> new Object[]{rs.getString(1), rs.getLong(2), rs.getObject(3, OffsetDateTime.class).toInstant()},
                    work.tenantId(), work.workId());
                if (workRows.isEmpty()) throw new HoldException(ErrorCode.STALE, "work missing (fence check)");
                Instant now = dbClock(jdbc);
                var nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
                if (!"RUNNING".equals(workRows.getFirst()[0])
                    || ((Long) workRows.getFirst()[1]) != work.fence()
                    || !((Instant) workRows.getFirst()[2]).isAfter(now)) {
                    throw new HoldException(ErrorCode.STALE, "stale fence or expired lease on waitlist_work");
                }

                // 2. Lock chain & verify budget
                var chRows = jdbc.query("SELECT total_offers_created FROM waitlist_chain WHERE tenant_id=? AND chain_id=? FOR UPDATE",
                    (rs, n) -> rs.getInt(1), work.tenantId(), work.chainId());
                if (chRows.isEmpty() || chRows.getFirst() >= MAX_OFFERS_PER_CHAIN) {
                    throw new HoldException(ErrorCode.CONFLICT, "chain offer cap reached");
                }

                // 3. Lock entry & verify still WAITING with expected version
                var eRows = jdbc.query("SELECT state, version FROM waitlist_entry WHERE tenant_id=? AND id=? FOR UPDATE",
                    (rs, n) -> new Object[]{rs.getString(1), rs.getLong(2)}, work.tenantId(), cand.entryId());
                if (eRows.isEmpty() || !"WAITING".equals(eRows.getFirst()[0]) || ((Long) eRows.getFirst()[1]) != cand.version()) {
                    throw new HoldException(ErrorCode.STALE, "waitlist entry state/version changed");
                }

                // 4. Persist immutable WAITLIST schedule_plan (never supersedes BOOKING plans!)
                String canonicalJson = CanonicalHoldPlan.canonicalJson(trusted);
                String planDigest = CanonicalHoldPlan.planDigest(trusted);
                var v3 = trusted.v3Binding();
                jdbc.update("""
                    INSERT INTO schedule_plan(
                        tenant_id, id, owner_principal_id, patient_id, order_id, order_revision,
                        group_id, rank, plan_digest, format_version, canonical_plan, constraints,
                        snapshot_digest, domain_id, created_at, expires_at, state, selected_hold_id,
                        purpose, waitlist_entry_id, waitlist_offer_id
                    ) VALUES (?,?,?,?,?,?,?,1,?,3,?::jsonb,?::jsonb,?,?,?,?, 'VERIFIED', NULL, 'WAITLIST', ?, ?)
                    """, work.tenantId(), trusted.planId(), self.principalId(), self.patientId(),
                    cand.orderId(), cand.orderRevision(), groupId, planDigest, canonicalJson, constraintsJson,
                    v3.snapshotDigest(), v3.domainId(), nowOdt,
                    OffsetDateTime.ofInstant(trusted.planExpiresAt(), ZoneOffset.UTC),
                    cand.entryId(), offerId);
                hook.onStage(WaitlistFaultPoint.MATCH_AFTER_PLAN_INSERT);

                // 5. Create real authoritative Hold in the same tx (2-hold cap, stock/quota, GiST, DurableTimer at E!)
                Actor workerActor = new Actor(self.principalId(), work.tenantId(), null);
                HoldResult hold = holdService.createWaitlistHoldInTx(
                    jdbc, self, workerActor, work.tenantId(), trusted, offerId, offerExpiresAt, p -> {});
                hook.onStage(WaitlistFaultPoint.MATCH_AFTER_HOLD_CREATE);

                // 6. Create exclusive waitlist_offer & mark entry INVITED
                jdbc.update("""
                    INSERT INTO waitlist_offer(
                        tenant_id, id, entry_id, entry_version, work_id, chain_id,
                        plan_id, plan_digest, hold_id, created_at, expires_at, state, version
                    ) VALUES (?,?,?,?,?,?,?,?,?,?,?,'PENDING',1)
                    """, work.tenantId(), offerId, cand.entryId(), cand.version(), work.workId(), work.chainId(),
                    trusted.planId(), planDigest, hold.holdId(),
                    OffsetDateTime.ofInstant(hold.createdAt(), ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(hold.expiresAt(), ZoneOffset.UTC));
                hook.onStage(WaitlistFaultPoint.MATCH_AFTER_OFFER_INSERT);

                jdbc.update("""
                    UPDATE waitlist_entry
                    SET state = 'INVITED', version = version + 1, last_match_reason = 'OFFER_ISSUED', last_checked_at = ?
                    WHERE tenant_id = ? AND id = ? AND state = 'WAITING' AND version = ?
                    """, nowOdt, work.tenantId(), cand.entryId(), cand.version());

                jdbc.update("""
                    UPDATE waitlist_chain
                    SET total_offers_created = total_offers_created + 1,
                        total_entries_checked = total_entries_checked + ?
                    WHERE tenant_id = ? AND chain_id = ?
                    """, scannedSoFar, work.tenantId(), work.chainId());

                // 7. Conditionally complete work ONLY if fence & lease still valid (updated != 1 -> full rollback!)
                int workUpd = jdbc.update("""
                    UPDATE waitlist_work
                    SET state = 'COMPLETED', result_offer_id = ?, stop_reason = 'OFFER_CREATED', updated_at = ?
                    WHERE tenant_id = ? AND id = ? AND state = 'RUNNING' AND fence = ? AND lease_until > ?
                    """, offerId, nowOdt, work.tenantId(), work.workId(), work.fence(), nowOdt);
                if (workUpd != 1) {
                    throw new HoldException(ErrorCode.STALE, "fence lost before completing waitlist_work");
                }
                hook.onStage(WaitlistFaultPoint.MATCH_AFTER_WORK_COMPLETE);

                outbox.append(work.tenantId().toString(),
                    HoldEventEnvelope.waitlistOfferCreatedEventId(work.tenantId(), offerId),
                    HoldEventEnvelope.waitlistOfferCreated(work.tenantId(), offerId, cand.entryId(),
                        work.chainId(), hold.holdId(), hold.expiresAt()));

                return offerId;
            });
    }

    private void finishWorkWithFence(ClaimedWork work, String finalState, UUID offerId, String stopReason, int scanned) {
        identity.withSystemTenantTransaction(work.tenantId(), jdbc -> {
            Instant now = dbClock(jdbc);
            var nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
            int upd = jdbc.update("""
                UPDATE waitlist_work
                SET state = ?, result_offer_id = ?, stop_reason = ?, updated_at = ?
                WHERE tenant_id = ? AND id = ? AND state = 'RUNNING' AND fence = ? AND lease_until > ?
                """, finalState, offerId, stopReason, nowOdt, work.tenantId(), work.workId(), work.fence(), nowOdt);
            if (upd == 1 && scanned > 0) {
                jdbc.update("UPDATE waitlist_chain SET total_entries_checked = total_entries_checked + ? WHERE tenant_id=? AND chain_id=?",
                    scanned, work.tenantId(), work.chainId());
            }
            return upd;
        });
    }

    private void enqueueAcceptRemainderInTx(
        JdbcTemplate jdbc, UUID tenantId, UUID chainId, UUID prevWorkId, UUID offerId,
        long offerTerminalVer, UUID holdId, OffsetDateTime nowOdt
    ) {
        var prevWorks = jdbc.query("SELECT release_payload::text, depth FROM waitlist_work WHERE tenant_id=? AND id=?",
            (rs, n) -> new Object[]{rs.getString(1), rs.getInt(2)}, tenantId, prevWorkId);
        if (prevWorks.isEmpty()) return;
        ReleaseOpportunity origR = HoldExpiryService.parseOpportunityFromPayload((String) prevWorks.getFirst()[0]);
        int depth = (Integer) prevWorks.getFirst()[1];

        var usedUnits = new LinkedHashMap<UUID, List<TimeInterval>>();
        jdbc.query("SELECT unit_id, lower(span), upper(span) FROM resource_allocation WHERE tenant_id=? AND hold_id=? AND active",
            rs -> {
                usedUnits.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>())
                    .add(new TimeInterval(rs.getObject(2, OffsetDateTime.class).toInstant(), rs.getObject(3, OffsetDateTime.class).toInstant()));
            }, tenantId, holdId);
        var usedQtys = new LinkedHashMap<BucketKey, Long>();
        jdbc.query("SELECT consumable_id, sum(quantity) FROM stock_reservation WHERE tenant_id=? AND hold_id=? AND released_at IS NULL GROUP BY consumable_id",
            (java.sql.ResultSet rs) -> { usedQtys.put(new BucketKey("STOCK", rs.getObject(1, UUID.class)), rs.getLong(2)); }, tenantId, holdId);
        jdbc.query("SELECT bucket_id, sum(quantity) FROM quota_reservation WHERE tenant_id=? AND hold_id=? AND released_at IS NULL GROUP BY bucket_id",
            (java.sql.ResultSet rs) -> { usedQtys.put(new BucketKey("QUOTA", rs.getObject(1, UUID.class)), rs.getLong(2)); }, tenantId, holdId);

        ReleaseOpportunity rem = WaitlistMatching.remainderAfterAccept(origR, usedUnits, Map.of(), usedQtys, Map.of());
        if (rem.isEmpty()) return;

        var chains = jdbc.query("SELECT next_opp_seq, total_offers_created, total_entries_checked FROM waitlist_chain WHERE tenant_id=? AND chain_id=? FOR UPDATE",
            (rs, n) -> new int[]{rs.getInt(1), rs.getInt(2), rs.getInt(3)}, tenantId, chainId);
        if (chains.isEmpty() || chains.getFirst()[1] >= MAX_OFFERS_PER_CHAIN || chains.getFirst()[2] >= MAX_ENTRIES_PER_CHAIN) return;

        int nextOppSeq = chains.getFirst()[0];
        var wms = jdbc.queryForList("SELECT last_seq FROM waitlist_tenant_seq WHERE tenant_id = ?", Long.class, tenantId);
        long watermark = wms.isEmpty() ? 0L : wms.getFirst();
        String nextJson = HoldExpiryService.serializeOpportunityPayload(rem);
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

    // =========================================================================
    // Helpers
    // =========================================================================

    private Set<UUID> queryRedisHintsForRelease(UUID tenantId, ReleaseOpportunity opp) {
        if (!redisHintStore.isEnabled() || opp.unitSpans().isEmpty()) return Set.of();
        var out = new LinkedHashSet<UUID>();
        // Query distinct exam_item_ids in tenant + dates covered by released spans
        var days = new TreeSet<LocalDate>();
        for (var list : opp.unitSpans().values()) {
            for (var iv : list) {
                LocalDate lo = iv.start().atOffset(ZoneOffset.UTC).toLocalDate();
                LocalDate hi = iv.end().atOffset(ZoneOffset.UTC).toLocalDate();
                for (LocalDate d = lo; !d.isAfter(hi); d = d.plusDays(1)) days.add(d);
            }
        }
        var examItems = readJdbc.queryForList("SELECT DISTINCT exam_item_id FROM waitlist_entry_item WHERE tenant_id = ? LIMIT 32",
            UUID.class, tenantId);
        for (UUID eid : examItems) {
            for (LocalDate d : days) {
                out.addAll(redisHintStore.queryHintEntryIds(tenantId, eid, d, PAGE_SIZE));
            }
        }
        return out;
    }

    private void recordEntryNoMatch(UUID tenantId, UUID entryId, String reason) {
        try {
            readJdbc.update("UPDATE waitlist_entry SET last_match_reason=?, last_checked_at=clock_timestamp() WHERE tenant_id=? AND id=? AND state='WAITING'",
                reason, tenantId, entryId);
        } catch (Exception ignored) {}
    }

    private void invalidateEntryOnPermanentAuthFailure(UUID tenantId, UUID entryId, String reason) {
        try {
            identity.withSystemTenantTransaction(tenantId, jdbc -> {
                jdbc.update("""
                    UPDATE waitlist_entry
                    SET state = 'INVALID', version = version + 1, invalid_reason = ?,
                        last_match_reason = ?, last_checked_at = clock_timestamp(), terminal_at = clock_timestamp()
                    WHERE tenant_id = ? AND id = ? AND state = 'WAITING'
                    """, reason, reason, tenantId, entryId);
                return null;
            });
        } catch (Exception ignored) {}
    }

    private static List<Map<String, Object>> collectActiveHoldUnits(JdbcTemplate jdbc, UUID tenantId, UUID holdId) {
        var out = new ArrayList<Map<String, Object>>();
        jdbc.query("SELECT unit_id, lower(span), upper(span) FROM resource_allocation WHERE tenant_id=? AND hold_id=? AND active ORDER BY unit_id, lower(span)",
            (java.sql.ResultSet rs) -> {
                out.add(Map.of(
                    "unitId", rs.getObject(1, UUID.class).toString(),
                    "start", rs.getObject(2, OffsetDateTime.class).toInstant().toString(),
                    "end", rs.getObject(3, OffsetDateTime.class).toInstant().toString()));
            },
            tenantId, holdId);
        return out;
    }

    private static List<Map<String, Object>> collectActiveHoldQtys(JdbcTemplate jdbc, UUID tenantId, UUID holdId) {
        var out = new ArrayList<Map<String, Object>>();
        jdbc.query("SELECT consumable_id, sum(quantity) FROM stock_reservation WHERE tenant_id=? AND hold_id=? AND released_at IS NULL AND consumed_at IS NULL GROUP BY consumable_id",
            (java.sql.ResultSet rs) -> {
                out.add(Map.of("kind", "STOCK", "bucketId", rs.getObject(1, UUID.class).toString(), "quantity", rs.getLong(2)));
            },
            tenantId, holdId);
        jdbc.query("SELECT bucket_id, sum(quantity) FROM quota_reservation WHERE tenant_id=? AND hold_id=? AND released_at IS NULL AND consumed_at IS NULL GROUP BY bucket_id",
            (java.sql.ResultSet rs) -> {
                out.add(Map.of("kind", "QUOTA", "bucketId", rs.getObject(1, UUID.class).toString(), "quantity", rs.getLong(2)));
            },
            tenantId, holdId);
        return out;
    }

    private static Optional<String> findReceiptInTx(JdbcTemplate jdbc, UUID tenantId, UUID principalId,
                                                    String opType, UUID idemKey, String reqDigest) {
        var rows = jdbc.query("""
            SELECT request_digest, response_payload::text
            FROM waitlist_receipt
            WHERE tenant_id = ? AND principal_id = ? AND operation_type = ? AND idempotency_key = ?
            """, (rs, n) -> new String[]{rs.getString(1), rs.getString(2)}, tenantId, principalId, opType, idemKey);
        if (rows.isEmpty()) return Optional.empty();
        if (!reqDigest.equals(rows.getFirst()[0])) {
            throw new HoldException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "idempotency key bound to a different request payload");
        }
        return Optional.of(rows.getFirst()[1]);
    }

    private static void saveReceiptInTx(JdbcTemplate jdbc, UUID tenantId, UUID principalId, String opType,
                                        UUID idemKey, String reqDigest, UUID resourceId, long resourceVer,
                                        String payloadJson, OffsetDateTime nowOdt) {
        jdbc.update("""
            INSERT INTO waitlist_receipt(
                tenant_id, principal_id, operation_type, idempotency_key,
                request_digest, resource_id, resource_version, response_payload, created_at
            ) VALUES (?,?,?,?,?,?,?,?::jsonb,?)
            """, tenantId, principalId, opType, idemKey, reqDigest, resourceId, resourceVer, payloadJson, nowOdt);
    }

    private static EntrySummary mapEntrySummary(java.sql.ResultSet rs) throws SQLException {
        var checked = rs.getObject("last_checked_at", OffsetDateTime.class);
        return new EntrySummary(
            rs.getObject("id", UUID.class),
            rs.getObject("order_id", UUID.class),
            rs.getLong("order_revision"),
            rs.getString("mode"),
            rs.getString("state"),
            rs.getLong("version"),
            rs.getLong("queue_seq"),
            rs.getInt("notice_seconds"),
            rs.getBoolean("allow_substitution"),
            rs.getObject("registered_at", OffsetDateTime.class).toInstant(),
            rs.getString("last_match_reason"),
            checked == null ? null : checked.toInstant(),
            false);
    }

    private static OfferDetail mapOfferDetail(java.sql.ResultSet rs, Instant serverTime) throws SQLException {
        Instant exp = rs.getObject("expires_at", OffsetDateTime.class).toInstant();
        String state = rs.getString("state");
        var termOdt = rs.getObject("terminal_at", OffsetDateTime.class);
        boolean effExp = "EXPIRED".equals(state) || ("PENDING".equals(state) && !serverTime.isBefore(exp));
        Long resApptVer = rs.getObject("result_appointment_version") == null ? null : rs.getLong("result_appointment_version");
        List<OfferTaskSlot> tasks = parseOfferTaskSlots(rs.getString(16));
        return new OfferDetail(
            rs.getObject("id", UUID.class),
            rs.getObject("entry_id", UUID.class),
            rs.getLong("entry_version"),
            rs.getObject("chain_id", UUID.class),
            rs.getObject("plan_id", UUID.class),
            rs.getString("plan_digest"),
            rs.getObject("hold_id", UUID.class),
            state,
            rs.getLong("version"),
            rs.getObject("created_at", OffsetDateTime.class).toInstant(),
            exp,
            serverTime,
            effExp,
            termOdt == null ? null : termOdt.toInstant(),
            rs.getString("terminal_reason"),
            rs.getObject("result_appointment_id", UUID.class),
            resApptVer,
            tasks);
    }

    private static List<OfferTaskSlot> parseOfferTaskSlots(String canonicalPlanJson) {
        try {
            TrustedCandidatePlan plan = CanonicalHoldPlan.fromCanonicalJson(canonicalPlanJson);
            var out = new ArrayList<OfferTaskSlot>();
            for (var it : plan.items()) {
                var units = it.units().stream().map(u -> u.unitId()).toList();
                out.add(new OfferTaskSlot(it.itemId(), it.serviceStart(), it.serviceStart().plusSeconds(1800), "UTC", units));
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static BookingRules parseBookingRulesFromRulePayload(String rulePayloadJson) {
        try {
            JsonNode root = MAPPER.readTree(rulePayloadJson);
            JsonNode bp = root.has("bookingPolicy") ? root.path("bookingPolicy") : root.path("booking_policy");
            return parseBookingRules(bp.toString());
        } catch (Exception e) {
            return null;
        }
    }

    private static BookingRules parseBookingRules(String json) {
        if (json == null || "null".equals(json) || json.isBlank()) return null;
        try {
            JsonNode n = MAPPER.readTree(json);
            if (!n.isObject() || !n.has("zone_id")) return null;
            LocalDate first = LocalDate.parse(n.has("first_date") ? n.path("first_date").asText() : n.path("booking_start_date").asText());
            LocalDate last = LocalDate.parse(n.has("last_date") ? n.path("last_date").asText() : n.path("booking_end_date").asText());
            return new BookingRules(
                n.path("zone_id").asText("UTC"),
                first,
                last,
                n.has("min_lead_seconds") ? n.path("min_lead_seconds").asInt(0) : n.path("min_advance_seconds").asInt(0),
                n.has("max_lead_seconds") ? n.path("max_lead_seconds").asInt(86400 * 3650) : n.path("max_advance_seconds").asInt(86400 * 3650),
                n.path("cancellation_allowed").asBoolean(true),
                n.path("cancellation_notice_seconds").asInt(0),
                n.path("reschedule_allowed").asBoolean(true),
                n.path("reschedule_notice_seconds").asInt(0),
                n.path("waitlist_allowed").asBoolean(false),
                n.path("existing_booking_waitlist_allowed").asBoolean(false),
                n.path("invitation_ttl_seconds").asInt(600),
                n.path("waitlist_notice_seconds").asInt(0),
                WaitlistOrder.valueOf(n.path("waitlist_order").asText("REGISTRATION_ORDER")));
        } catch (Exception e) {
            return null;
        }
    }

    private static String serializeItemConditions(List<ItemCondition> conds, int noticeSeconds, boolean allowSub) {
        var sorted = new ArrayList<>(conds);
        sorted.sort(Comparator.comparing(c -> c.itemId().toString()));
        var list = new ArrayList<Map<String, Object>>();
        for (var c : sorted) {
            var m = new LinkedHashMap<String, Object>();
            m.put("itemId", c.itemId().toString());
            m.put("earliestDate", c.earliestDate().toString());
            m.put("latestDate", c.latestDate().toString());
            m.put("allowedWindows", c.allowedWindows().stream()
                .map(w -> Map.of("start", w.start().toString(), "end", w.end().toString())).toList());
            m.put("requiredEquipmentIds", c.requiredEquipmentIds() == null ? List.of()
                : c.requiredEquipmentIds().stream().map(UUID::toString).sorted().toList());
            m.put("requiredStaffIds", c.requiredStaffIds() == null ? List.of()
                : c.requiredStaffIds().stream().map(UUID::toString).sorted().toList());
            list.add(m);
        }
        var root = new LinkedHashMap<String, Object>();
        root.put("noticeSeconds", noticeSeconds);
        root.put("allowSubstitution", allowSub);
        root.put("items", list);
        return toJson(root);
    }

    private static List<ItemCondition> parseItemConditionsFromJson(String json) {
        try {
            JsonNode root = MAPPER.readTree(json);
            var out = new ArrayList<ItemCondition>();
            for (JsonNode n : root.path("items")) {
                UUID itemId = UUID.fromString(n.path("itemId").asText());
                LocalDate e = LocalDate.parse(n.path("earliestDate").asText());
                LocalDate l = LocalDate.parse(n.path("latestDate").asText());
                var wins = new ArrayList<TimeInterval>();
                for (JsonNode w : n.path("allowedWindows")) {
                    wins.add(new TimeInterval(Instant.parse(w.path("start").asText()), Instant.parse(w.path("end").asText())));
                }
                var eqs = new LinkedHashSet<UUID>();
                for (JsonNode eq : n.path("requiredEquipmentIds")) eqs.add(UUID.fromString(eq.asText()));
                var sts = new LinkedHashSet<UUID>();
                for (JsonNode st : n.path("requiredStaffIds")) sts.add(UUID.fromString(st.asText()));
                out.add(new ItemCondition(itemId, e, l, wins, eqs, sts));
            }
            return out;
        } catch (Exception ex) {
            return List.of();
        }
    }

    private static String constraintsJsonOf(PatientConstraintInput c) {
        return toJson(Map.of("topK", c.topK(), "sameDayRequired", c.sameDayRequired(), "allowCrossDay", c.allowCrossDay()));
    }

    private static EntrySummary parseEntrySummaryReplay(String json) {
        try {
            JsonNode n = MAPPER.readTree(json);
            return new EntrySummary(
                UUID.fromString(n.path("entryId").asText()),
                UUID.fromString(n.path("orderId").asText()),
                n.path("orderRevision").asLong(),
                n.path("mode").asText("NEW"),
                n.path("state").asText("WAITING"),
                n.path("version").asLong(1L),
                n.path("queueSeq").asLong(),
                n.path("noticeSeconds").asInt(0),
                n.path("allowSubstitution").asBoolean(false),
                Instant.parse(n.path("registeredAt").asText()),
                n.path("lastMatchReason").isNull() ? null : n.path("lastMatchReason").asText(null),
                n.path("lastCheckedAt").isNull() ? null : Instant.parse(n.path("lastCheckedAt").asText()),
                true);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static AcceptOfferResult parseAcceptResultReplay(String json) {
        try {
            JsonNode n = MAPPER.readTree(json);
            return new AcceptOfferResult(
                UUID.fromString(n.path("offerId").asText()),
                UUID.fromString(n.path("entryId").asText()),
                n.path("offerState").asText(),
                n.path("offerVersion").asLong(),
                n.path("entryState").asText(),
                UUID.fromString(n.path("appointmentId").asText()),
                n.path("appointmentVersion").asLong(),
                n.path("appointmentStatus").asText(),
                Instant.parse(n.path("confirmedAt").asText()),
                true);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static DeclineOfferResult parseDeclineResultReplay(String json) {
        try {
            JsonNode n = MAPPER.readTree(json);
            return new DeclineOfferResult(
                UUID.fromString(n.path("offerId").asText()),
                UUID.fromString(n.path("entryId").asText()),
                n.path("offerState").asText(),
                n.path("offerVersion").asLong(),
                n.path("entryState").asText(),
                n.path("entryVersion").asLong(),
                n.path("newQueueSeq").asLong(),
                n.path("policyNote").asText(),
                true);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static WithdrawEntryResult parseWithdrawResultReplay(String json) {
        try {
            JsonNode n = MAPPER.readTree(json);
            UUID revOff = (n.has("revokedOfferId") && !n.get("revokedOfferId").isNull())
                ? UUID.fromString(n.get("revokedOfferId").asText()) : null;
            return new WithdrawEntryResult(
                UUID.fromString(n.path("entryId").asText()),
                n.path("entryState").asText(),
                n.path("entryVersion").asLong(),
                revOff,
                n.path("policyNote").asText(),
                true);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static Instant dbClock(JdbcTemplate jdbc) {
        return CanonicalHoldPlan.truncateToMicros(
            jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
    }

    private static String toJson(Object obj) {
        try {
            return MAPPER.findAndRegisterModules().writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static <T> T executeWithRetry(java.util.function.Supplier<T> supplier) {
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return supplier.get();
            } catch (DataAccessException dae) {
                String state = sqlState(dae);
                if (("40P01".equals(state) || "40001".equals(state)) && attempt == 0) continue;
                if ("23505".equals(state)) throw new HoldException(ErrorCode.CONFLICT, "unique constraint conflict (23505)", dae);
                if ("23P01".equals(state)) throw new HoldException(ErrorCode.RESOURCE_CONFLICT, "exclusion conflict (23P01)", dae);
                if ("55P03".equals(state) || "40P01".equals(state) || "40001".equals(state)) {
                    throw new HoldException(ErrorCode.RETRYABLE_LOCK_FAILURE, "retryable lock failure (" + state + ")", dae);
                }
                throw dae;
            }
        }
        throw new HoldException(ErrorCode.RETRYABLE_LOCK_FAILURE, "exhausted retry budget");
    }

    private static String sqlState(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx && sqlEx.getSQLState() != null) return sqlEx.getSQLState();
            cur = cur.getCause();
        }
        return null;
    }

    private record CandidateEntryRow(
        UUID entryId, UUID patientId, UUID authorizingPrincipalId, UUID orderId, long orderRevision,
        String constraintsJson, int noticeSeconds, boolean allowSubstitution, int authorizedPriority,
        long queueSeq, long version
    ) {}
}
