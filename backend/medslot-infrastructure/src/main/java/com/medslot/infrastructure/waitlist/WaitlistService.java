package com.medslot.infrastructure.waitlist;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.scheduling.AppointmentChangeDiff.BucketKey;
import com.medslot.domain.scheduling.FiniteOrderModel.ImprovementMode;
import com.medslot.domain.scheduling.FiniteOrderModel.SolveStatus;
import com.medslot.domain.scheduling.TieredOrderScheduler.CpSatDelegate;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.domain.waitlist.WaitlistMatching;
import com.medslot.domain.waitlist.WaitlistMatching.ItemExpiryBound;
import com.medslot.domain.waitlist.WaitlistMatching.OrderPolicy;
import com.medslot.domain.waitlist.WaitlistMatching.QueueEntry;
import com.medslot.domain.waitlist.WaitlistMatching.ReleaseOpportunity;
import com.medslot.domain.waitlist.WaitlistMatching.WatermarkedBatch;
import com.medslot.infrastructure.availability.OrderCandidateFacade;
import com.medslot.infrastructure.availability.OrderCandidateFacade.PatientConstraintInput;
import com.medslot.infrastructure.availability.ResourceSearchRequest;
import com.medslot.infrastructure.booking.AppointmentChangeService;
import com.medslot.infrastructure.booking.AppointmentChangeService.PersistedSnapshot;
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
import com.medslot.infrastructure.booking.WaitlistDeltaSupport;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.identity.ResourceConfiguration.BookingAction;
import com.medslot.infrastructure.identity.ResourceConfiguration.BookingRules;
import com.medslot.infrastructure.identity.ResourceConfiguration.WaitlistOrder;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import com.medslot.infrastructure.timer.DurableTimer;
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
        UUID idempotencyKey,
        UUID appointmentId,
        Long expectedAppointmentVersion,
        List<UUID> targetItemIds,
        String improvementMode,
        Map<UUID, List<TimeInterval>> preferredWindows,
        Map<UUID, Set<UUID>> preferredEquipmentIds,
        Map<UUID, Set<UUID>> preferredStaffIds
    ) {
        public CreateEntryCommand(
            UUID orderId, long orderRevision, String mode, List<ItemCondition> itemConditions,
            int noticeSeconds, boolean allowSubstitution, UUID idempotencyKey
        ) {
            this(orderId, orderRevision, mode, itemConditions, noticeSeconds, allowSubstitution, idempotencyKey,
                null, null, null, null, Map.of(), Map.of(), Map.of());
        }
    }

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
        List<OfferTaskSlot> tasks,
        String offerMode,
        String offerDigest
    ) {
        public OfferDetail(
            UUID offerId, UUID entryId, long entryVersion, UUID chainId, UUID planId, String planDigest,
            UUID holdId, String state, long version, Instant createdAt, Instant expiresAt, Instant serverTime,
            boolean effectiveExpired, Instant terminalAt, String terminalReason,
            UUID resultAppointmentId, Long resultAppointmentVersion, List<OfferTaskSlot> tasks
        ) {
            this(offerId, entryId, entryVersion, chainId, planId, planDigest, holdId, state, version,
                createdAt, expiresAt, serverTime, effectiveExpired, terminalAt, terminalReason,
                resultAppointmentId, resultAppointmentVersion, tasks, "NEW", null);
        }
    }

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
        Instant leaseUntil,
        String releaseBatchesJson,
        String prefixCheckpointJson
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
    private final AppointmentChangeService changeService;
    private final DurableTimer timer;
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
        this.changeService = new AppointmentChangeService(dataSource, identity, cpSatDelegate, solveBudgetMs);
        this.timer = new DurableTimer(dataSource);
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
        if (cmd.noticeSeconds() < 0 || cmd.noticeSeconds() > 86400 * 30) throw new IllegalArgumentException("invalid noticeSeconds");
        String effMode = (cmd.mode() == null || cmd.mode().isBlank()) ? "NEW" : cmd.mode().toUpperCase(Locale.ROOT);
        if (!"NEW".equals(effMode) && !"CHANGE".equals(effMode)) {
            throw new IllegalArgumentException("invalid waitlist mode: " + cmd.mode());
        }
        boolean isChange = "CHANGE".equals(effMode);
        if (!isChange && (cmd.orderId() == null || cmd.orderRevision() < 1)) {
            throw new IllegalArgumentException("invalid orderId/orderRevision");
        }
        ImprovementMode impMode = ImprovementMode.NONE;
        if (isChange) {
            if (cmd.appointmentId() == null || cmd.expectedAppointmentVersion() == null || cmd.expectedAppointmentVersion() < 1) {
                throw new IllegalArgumentException("CHANGE waitlist requires appointmentId and positive expectedAppointmentVersion");
            }
            if (cmd.targetItemIds() == null || cmd.targetItemIds().isEmpty()) {
                throw new IllegalArgumentException("CHANGE waitlist requires non-empty targetItemIds");
            }
            if (new HashSet<>(cmd.targetItemIds()).size() != cmd.targetItemIds().size()) {
                throw new IllegalArgumentException("duplicate itemId in targetItemIds");
            }
            if (cmd.improvementMode() == null || cmd.improvementMode().isBlank()) {
                throw new IllegalArgumentException("CHANGE waitlist requires improvementMode (EARLIER or BETTER)");
            }
            try {
                impMode = ImprovementMode.valueOf(cmd.improvementMode().toUpperCase(Locale.ROOT));
            } catch (Exception ex) {
                throw new IllegalArgumentException("invalid improvementMode: " + cmd.improvementMode());
            }
            if (impMode == ImprovementMode.NONE) {
                throw new IllegalArgumentException("CHANGE waitlist requires EARLIER or BETTER");
            }
            if (impMode == ImprovementMode.BETTER) {
                boolean hasPref = (cmd.preferredWindows() != null && !cmd.preferredWindows().isEmpty())
                    || (cmd.preferredEquipmentIds() != null && !cmd.preferredEquipmentIds().isEmpty())
                    || (cmd.preferredStaffIds() != null && !cmd.preferredStaffIds().isEmpty());
                if (!hasPref) {
                    throw new IllegalArgumentException("BETTER improvement mode requires at least one comparable preference");
                }
            }
        }
        if (cmd.itemConditions() == null || cmd.itemConditions().isEmpty()) {
            throw new IllegalArgumentException("itemConditions must be non-empty");
        }

        final ImprovementMode finalImpMode = impMode;
        String constraintsJson = serializeItemConditions(cmd.itemConditions(), cmd.noticeSeconds(), cmd.allowSubstitution(),
            finalImpMode, cmd.preferredWindows(), cmd.preferredEquipmentIds(), cmd.preferredStaffIds());
        String constraintDigest = CanonicalHoldPlan.sha256Hex(constraintsJson);
        String reqDigest = CanonicalHoldPlan.sha256Hex(
            "WL_CREATE|" + tenantId + "|" + cmd.orderId() + "|" + cmd.orderRevision() + "|" + effMode
                + "|" + cmd.appointmentId() + "|" + cmd.expectedAppointmentVersion() + "|" + constraintDigest);

        record CreatedWithIndex(EntrySummary summary, Map<UUID, List<LocalDate>> datesByExamItem) {}

        CreatedWithIndex created = executeWithRetry(() -> identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
            var jdbc = ctx.jdbc();
            var self = ctx.identity();

            // 1. Idempotency receipt check
            var rec = findReceiptInTx(jdbc, tenantId, self.principalId(), OP_CREATE_ENTRY, cmd.idempotencyKey(), reqDigest);
            if (rec.isPresent()) {
                return new CreatedWithIndex(parseEntrySummaryReplay(rec.get()), Map.of());
            }

            UUID resolvedOrderId = cmd.orderId();
            long resolvedOrderRev = cmd.orderRevision();
            WaitlistChangeSupport.FrozenChangeBaseline changeBaseline = null;

            if (isChange) {
                // Verify appointment ownership, active status, expected version & movable target tasks
                var apptRows = jdbc.query("""
                    SELECT hold_id, patient_id, order_id, order_revision, status, version
                    FROM appointment WHERE tenant_id = ? AND id = ? FOR UPDATE
                    """, (rs, n) -> new Object[]{
                        rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getObject(3, UUID.class), rs.getLong(4),
                        rs.getString(5), rs.getLong(6)
                    }, tenantId, cmd.appointmentId());
                if (apptRows.isEmpty() || !self.patientId().equals(apptRows.getFirst()[1])) {
                    throw new IdentityService.NotFound();
                }
                String apptStatus = (String) apptRows.getFirst()[4];
                long apptVer = (Long) apptRows.getFirst()[5];
                if ("CANCELLED".equals(apptStatus) || "COMPLETED".equals(apptStatus)) {
                    throw new HoldException(ErrorCode.INVALID_STATE, "appointment is terminal: " + apptStatus);
                }
                if (apptVer != cmd.expectedAppointmentVersion()) {
                    throw new HoldException(ErrorCode.STALE, "appointment version mismatch");
                }
                resolvedOrderId = (UUID) apptRows.getFirst()[2];
                resolvedOrderRev = (Long) apptRows.getFirst()[3];
                if (cmd.orderId() != null && !cmd.orderId().equals(resolvedOrderId)) {
                    throw new IllegalArgumentException("orderId does not match appointment");
                }
                if (cmd.orderRevision() > 0 && cmd.orderRevision() != resolvedOrderRev) {
                    throw new HoldException(ErrorCode.STALE, "orderRevision does not match appointment");
                }
            } else {
                // 2. Verify order belongs to patient & revision matches latest
                var ordRows = jdbc.query("""
                    SELECT patient_id, (SELECT max(revision) FROM exam_order_revision r WHERE r.tenant_id=o.tenant_id AND r.order_id=o.id) AS max_rev
                    FROM exam_order o WHERE o.tenant_id=? AND o.id=?
                    """, (rs, n) -> new Object[]{rs.getObject(1, UUID.class), rs.getLong(2)}, tenantId, resolvedOrderId);
                if (ordRows.isEmpty() || !self.patientId().equals(ordRows.getFirst()[0])) {
                    throw new IdentityService.NotFound();
                }
                long maxRev = (Long) ordRows.getFirst()[1];
                if (maxRev != resolvedOrderRev) {
                    throw new HoldException(ErrorCode.STALE, "order revision mismatch: expected " + resolvedOrderRev + ", actual " + maxRev);
                }

                // 3. Ensure no active hold or non-cancelled appointment already exists for this order
                Integer activeCommitments = jdbc.queryForObject("""
                    SELECT (SELECT count(*) FROM booking_hold WHERE tenant_id=? AND order_id=? AND (state='HELD' OR (state='CONFIRMED' AND commitment_ended_at IS NULL)))
                         + (SELECT count(*) FROM appointment WHERE tenant_id=? AND order_id=? AND status <> 'CANCELLED')
                    """, Integer.class, tenantId, resolvedOrderId, tenantId, resolvedOrderId);
                if (activeCommitments != null && activeCommitments > 0) {
                    throw new HoldException(ErrorCode.CONFLICT, "order already has an active hold or appointment");
                }
            }

            // 4. Ensure no active waitlist_entry already exists for this order
            Integer activeWl = jdbc.queryForObject("""
                SELECT count(*) FROM waitlist_entry WHERE tenant_id=? AND order_id=? AND state IN ('WAITING','INVITED')
                """, Integer.class, tenantId, resolvedOrderId);
            if (activeWl != null && activeWl > 0) {
                throw new HoldException(ErrorCode.CONFLICT, "active waitlist entry already exists for this order");
            }

            // 5. Load order items & validate coverage + booking policy + compliant date
            var bindings = jdbc.query("""
                SELECT b.item_id, s.exam_item_id, s.payload->'bookingPolicy'
                FROM exam_order_rule_binding b
                JOIN exam_rule_snapshot s ON (s.tenant_id, s.id) = (b.tenant_id, b.rule_ref)
                WHERE b.tenant_id=? AND b.order_id=? AND b.revision=?
                ORDER BY b.item_id
                """, (rs, n) -> new Object[]{rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3)},
                tenantId, resolvedOrderId, resolvedOrderRev);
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

            Set<UUID> targetItemsSet;
            if (isChange) {
                targetItemsSet = new LinkedHashSet<>(cmd.targetItemIds());
                if (!condByItem.keySet().equals(targetItemsSet)) {
                    throw new IllegalArgumentException("CHANGE waitlist itemConditions must match targetItemIds exactly");
                }
                var prefConstraintInput = new PatientConstraintInput(
                    Map.of(), Map.of(), Map.of(),
                    cmd.preferredStaffIds() == null ? Map.of() : cmd.preferredStaffIds(),
                    cmd.preferredEquipmentIds() == null ? Map.of() : cmd.preferredEquipmentIds(),
                    cmd.preferredWindows() == null ? Map.of() : cmd.preferredWindows(),
                    null, false, true, null, 3, List.of());
                changeBaseline = WaitlistChangeSupport.loadChangeBaseline(
                    jdbc, tenantId, cmd.appointmentId(), targetItemsSet, prefConstraintInput);
            } else {
                if (condByItem.size() != bindings.size()) {
                    throw new IllegalArgumentException("NEW waitlist must specify conditions for every item in the order");
                }
                targetItemsSet = condByItem.keySet();
            }

            Instant now = dbClock(jdbc);
            var nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
            var datesByExamItem = new LinkedHashMap<UUID, List<LocalDate>>();
            var examItemByItemId = new LinkedHashMap<UUID, UUID>();

            for (var b : bindings) {
                UUID itemId = (UUID) b[0];
                if (!targetItemsSet.contains(itemId)) continue;
                UUID examItemId = (UUID) b[1];
                String policyJson = (String) b[2];
                ItemCondition ic = condByItem.get(itemId);
                if (ic == null) throw new IllegalArgumentException("missing condition for order item " + itemId);
                BookingRules rules = parseBookingRules(policyJson);
                if (rules == null) {
                    throw new HoldException(ErrorCode.CONFLICT, "booking policy missing for item " + itemId);
                }
                if (!isChange && !rules.waitlistAllowed()) {
                    throw new HoldException(ErrorCode.CONFLICT, "WAITLIST_NEW not allowed by booking policy for item " + itemId);
                }
                if (isChange && !rules.existingBookingWaitlistAllowed()) {
                    throw new HoldException(ErrorCode.CONFLICT, "WAITLIST_EXISTING not allowed by booking policy for item " + itemId);
                }
                if (isChange) {
                    Instant oldStart = changeBaseline.oldStartByItem().get(itemId);
                    IdentityService.validateBookingActionInTx(rules, BookingAction.RESCHEDULE_FROM, oldStart, now);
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
                BookingAction policyAction = isChange ? BookingAction.WAITLIST_EXISTING : BookingAction.WAITLIST_NEW;
                boolean hasValidWindow = false;
                for (var w : ic.allowedWindows()) {
                    if (w.end().isAfter(now)) {
                        try {
                            IdentityService.validateBookingActionInTx(rules, policyAction, w.start(), now);
                            hasValidWindow = true;
                            break;
                        } catch (IdentityService.Conflict ignored) {
                            try {
                                IdentityService.validateBookingActionInTx(rules, policyAction, w.end().minusSeconds(1), now);
                                hasValidWindow = true;
                                break;
                            } catch (IdentityService.Conflict ignored2) {}
                        }
                    }
                }
                if (!hasValidWindow) {
                    throw new HoldException(ErrorCode.CONFLICT, "waitlist windows outside " + policyAction + " policy bounds for item " + itemId);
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
            String targetItemsJson = toJson(targetItemsSet.stream().map(UUID::toString).toList());
            String targetTaskVerJson = "{}";
            String fixedSnapJson = "[]";
            String baselineMetricsJson = null;
            if (isChange && changeBaseline != null) {
                var tv = new LinkedHashMap<String, Long>();
                changeBaseline.targetTaskVersions().forEach((k, v) -> tv.put(k.toString(), v));
                targetTaskVerJson = toJson(tv);
                fixedSnapJson = toJson(changeBaseline.fixedTaskSnapshots());
                var bm = new LinkedHashMap<String, Object>();
                bm.put("oldSoftPenaltyP0", changeBaseline.oldSoftPenaltyP0());
                bm.put("oldMaxServiceEndH0", changeBaseline.oldMaxServiceEndH0().toString());
                bm.put("oldPatientGapUsW0", changeBaseline.oldPatientGapUsW0());
                var osMap = new LinkedHashMap<String, String>();
                changeBaseline.oldStartByItem().forEach((k, v) -> osMap.put(k.toString(), v.toString()));
                bm.put("oldStartByItem", osMap);
                baselineMetricsJson = toJson(bm);
            }

            jdbc.update("""
                INSERT INTO waitlist_entry(
                    tenant_id, id, patient_id, authorizing_principal_id, order_id, order_revision,
                    mode, source_appointment_id, source_appointment_version,
                    target_item_ids, constraints, constraint_digest, notice_seconds, allow_substitution,
                    authorized_priority, priority_source_version, registered_at, original_seq, queue_seq,
                    state, version, improvement_mode, target_task_versions, fixed_task_snapshot, baseline_metrics
                ) VALUES (?,?,?,?,?,?,?,?,?,?::jsonb,?::jsonb,?,?,?,0,0,?,?,?,'WAITING',1,?,?::jsonb,?::jsonb,?::jsonb)
                """, tenantId, entryId, self.patientId(), self.principalId(), resolvedOrderId, resolvedOrderRev,
                effMode, isChange ? cmd.appointmentId() : null, isChange ? cmd.expectedAppointmentVersion() : null,
                targetItemsJson, constraintsJson, constraintDigest, cmd.noticeSeconds(), cmd.allowSubstitution(),
                nowOdt, seq, seq, finalImpMode.name(), targetTaskVerJson, fixedSnapJson, baselineMetricsJson);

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

            var summary = new EntrySummary(entryId, resolvedOrderId, resolvedOrderRev, effMode, "WAITING",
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

        // LEFT JOIN both schedule_plan (NEW) and appointment_change (CHANGE) so CHANGE offers never vanish (§8.3 #3)
        var offers = readJdbc.query("""
            SELECT o.id, o.entry_id, o.entry_version, o.chain_id, o.plan_id, o.plan_digest, o.hold_id,
                   o.state, o.version, o.created_at, o.expires_at, o.terminal_at, o.terminal_reason,
                   o.result_appointment_id, o.result_appointment_version,
                   p.canonical_plan::text, o.offer_mode, o.change_id, o.offer_digest, c.new_snapshot::text
            FROM waitlist_offer o
            LEFT JOIN schedule_plan p ON (p.tenant_id, p.id) = (o.tenant_id, o.plan_id)
            LEFT JOIN appointment_change c ON (c.tenant_id, c.id) = (o.tenant_id, o.change_id)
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
        var expiredChangeOfferToClean = new UUID[1];

        try {
            return executeWithRetry(() -> identity.withPatientHoldTransaction(actor, tenantId, ctx -> {
                var jdbc = ctx.jdbc();
                var self = ctx.identity();

                // 1. Verify offer ownership BEFORE receipt replay
                var offers = jdbc.query("""
                    SELECT o.entry_id, o.entry_version, o.work_id, o.chain_id, o.plan_id, o.plan_digest,
                           o.hold_id, o.state, o.version, o.expires_at, e.patient_id, e.version AS cur_entry_ver,
                           e.state AS entry_state, o.offer_mode, o.change_id, o.offer_digest,
                           e.source_appointment_id, e.queue_seq
                    FROM waitlist_offer o
                    JOIN waitlist_entry e ON (e.tenant_id, e.id) = (o.tenant_id, o.entry_id)
                    WHERE o.tenant_id = ? AND o.id = ?
                    FOR UPDATE OF o, e
                    """, (rs, n) -> new Object[]{
                        rs.getObject(1, UUID.class), rs.getLong(2), rs.getObject(3, UUID.class),
                        rs.getObject(4, UUID.class), rs.getObject(5, UUID.class), rs.getString(6),
                        rs.getObject(7, UUID.class), rs.getString(8), rs.getLong(9),
                        rs.getObject(10, OffsetDateTime.class).toInstant(),
                        rs.getObject(11, UUID.class), rs.getLong(12), rs.getString(13),
                        rs.getString(14), rs.getObject(15, UUID.class), rs.getString(16),
                        rs.getObject(17, UUID.class), rs.getLong(18)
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
                String offerMode = (String) of[13];
                UUID changeId = (UUID) of[14];
                String offerDigest = (String) of[15];
                UUID sourceApptId = (UUID) of[16];
                long entryQueueSeq = (Long) of[17];

                if (!"PENDING".equals(offerState)) {
                    throw new HoldException(ErrorCode.INVALID_STATE, "waitlist offer is not PENDING: " + offerState);
                }
                if (offerVer != cmd.expectedVersion()) {
                    throw new HoldException(ErrorCode.STALE, "waitlist offer version mismatch");
                }
                boolean digestMatches = planDigest.equals(cmd.planDigest())
                    || ("CHANGE".equals(offerMode) && offerDigest != null && offerDigest.equals(cmd.planDigest()));
                if (!digestMatches) {
                    throw new HoldException(ErrorCode.CONFLICT, "waitlist offer planDigest mismatch");
                }
                if (!"INVITED".equals(entryState)) {
                    throw new HoldException(ErrorCode.INVALID_STATE, "waitlist entry is not INVITED: " + entryState);
                }

                // 3. Single DB clock decision point AFTER locks held: strictly now < expiresAt!
                Instant now = dbClock(jdbc);
                var nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
                if (!now.isBefore(expiresAt)) {
                    if ("CHANGE".equals(offerMode)) expiredChangeOfferToClean[0] = offerId;
                    else expiredHoldToClean[0] = holdId;
                    throw new HoldException(ErrorCode.INVALID_STATE, "waitlist offer expired at DB clock");
                }

                long nextOfferVer = offerVer + 1;
                UUID resultApptId;
                long resultApptVer;
                String resultApptStatus;
                Instant resultAt;

                if ("CHANGE".equals(offerMode)) {
                    // Lock chain root & enforce depth/cycle cap via waitlist_chain_appointment unique table
                    var chRows = jdbc.query("SELECT successful_reschedules FROM waitlist_chain WHERE tenant_id=? AND chain_id=? FOR UPDATE",
                        (rs, n) -> rs.getInt(1), tenantId, chainId);
                    if (chRows.isEmpty() || chRows.getFirst() >= 5) {
                        throw new HoldException(ErrorCode.CONFLICT, "chain reschedule depth cap (5) reached");
                    }
                    int insChainAppt = jdbc.update("""
                        INSERT INTO waitlist_chain_appointment(tenant_id, chain_id, appointment_id, offer_id, applied_at)
                        VALUES (?,?,?,?,?)
                        ON CONFLICT (tenant_id, chain_id, appointment_id) DO NOTHING
                        """, tenantId, chainId, sourceApptId, offerId, nowOdt);
                    if (insChainAppt != 1) {
                        throw new HoldException(ErrorCode.CONFLICT, "appointment already adjusted in this waitlist chain");
                    }

                    // Atomically convert delta guard & delta quantities + swap target allocations in ONE root tx!
                    var applyRes = changeService.applyWaitlistChangeOfferInTx(
                        jdbc, actor, self, tenantId, sourceApptId, changeId, planDigest,
                        entryId, offerId, chainId, now, nowOdt, p -> {});
                    hook.onStage(WaitlistFaultPoint.ACCEPT_AFTER_CONFIRM);

                    resultApptId = applyRes.commitResult().appointmentId();
                    resultApptVer = applyRes.commitResult().appointmentVersion();
                    resultApptStatus = applyRes.commitResult().appointmentStatus();
                    resultAt = applyRes.commitResult().appliedAt();
                    var resOdt = OffsetDateTime.ofInstant(resultAt, ZoneOffset.UTC);

                    int updOffer = jdbc.update("""
                        UPDATE waitlist_offer
                        SET state = 'ACCEPTED', version = ?, terminal_at = ?, terminal_reason = 'ACCEPTED_BY_PATIENT',
                            result_appointment_id = ?, result_appointment_version = ?
                        WHERE tenant_id = ? AND id = ? AND state = 'PENDING' AND version = ?
                        """, nextOfferVer, resOdt, resultApptId, resultApptVer, tenantId, offerId, offerVer);
                    if (updOffer != 1) throw new HoldException(ErrorCode.CONFLICT, "failed to mark CHANGE offer ACCEPTED");

                    jdbc.update("""
                        UPDATE waitlist_entry
                        SET state = 'FULFILLED', version = version + 1, terminal_at = ?,
                            last_match_reason = 'FULFILLED', last_checked_at = ?
                        WHERE tenant_id = ? AND id = ? AND state = 'INVITED'
                        """, resOdt, resOdt, tenantId, entryId);
                    jdbc.update("""
                        UPDATE waitlist_chain
                        SET successful_reschedules = successful_reschedules + 1
                        WHERE tenant_id = ? AND chain_id = ?
                        """, tenantId, chainId);
                    hook.onStage(WaitlistFaultPoint.ACCEPT_AFTER_OFFER_UPDATE);

                    outbox.append(tenantId.toString(),
                        HoldEventEnvelope.waitlistOfferTerminalEventId(tenantId, offerId, nextOfferVer),
                        HoldEventEnvelope.waitlistOfferTerminal(tenantId, offerId, entryId, chainId,
                            nextOfferVer, "ACCEPTED", "ACCEPTED_BY_PATIENT", resultAt));

                    // Extract A (added) and L (released) from exact diff & enqueue chained continuation (§8.5)!
                    var addedUnits = new LinkedHashMap<UUID, List<TimeInterval>>();
                    var releasedUnits = new LinkedHashMap<UUID, List<TimeInterval>>();
                    for (var se : applyRes.diff().bySubject().entrySet()) {
                        if (!"UNIT".equals(se.getKey().kind())) continue;
                        if (!se.getValue().added().isEmpty()) addedUnits.put(se.getKey().subjectId(), se.getValue().added());
                        if (!se.getValue().released().isEmpty()) releasedUnits.put(se.getKey().subjectId(), se.getValue().released());
                    }
                    var addedQtys = new LinkedHashMap<BucketKey, Long>();
                    var releasedQtys = new LinkedHashMap<BucketKey, Long>();
                    for (var be : applyRes.diff().byBucket().entrySet()) {
                        long addQ = Math.max(0L, be.getValue().delta());
                        if (addQ > 0L) addedQtys.put(be.getKey(), addQ);
                        if (be.getValue().releasedQty() > 0L) releasedQtys.put(be.getKey(), be.getValue().releasedQty());
                    }
                    WaitlistChangeSupport.enqueueContinuationInTx(jdbc, tenantId, chainId, workId, offerId, nextOfferVer,
                        true, entryQueueSeq, addedUnits, releasedUnits, addedQtys, releasedQtys, resOdt);

                    var res = new AcceptOfferResult(offerId, entryId, "ACCEPTED", nextOfferVer, "FULFILLED",
                        resultApptId, resultApptVer, resultApptStatus, resultAt, false);
                    saveReceiptInTx(jdbc, tenantId, self.principalId(), OP_ACCEPT_OFFER, cmd.idempotencyKey(),
                        reqDigest, offerId, nextOfferVer, toJson(res), resOdt);
                    return res;
                } else {
                    // NEW mode: Confirm the underlying Hold in the EXACT same root transaction (no double deduction!)
                    UUID confirmIdemKey = UUID.nameUUIDFromBytes(("wl-accept:" + tenantId + ":" + offerId).getBytes(StandardCharsets.UTF_8));
                    var confirmCmd = new ConfirmCommand(holdId, 1L, planDigest, confirmIdemKey);
                    String confirmReqDigest = CanonicalHoldPlan.requestDigest(tenantId, self.principalId(), holdId, planDigest);
                    ConfirmResult conf = confirmService.confirmInTx(jdbc, self, actor, tenantId, confirmCmd, confirmReqDigest, p -> {}, true);
                    hook.onStage(WaitlistFaultPoint.ACCEPT_AFTER_CONFIRM);

                    var confOdt = OffsetDateTime.ofInstant(conf.confirmedAt(), ZoneOffset.UTC);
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

                    // Enqueue continuation for residual (R \ A) if non-empty using unified continuation kernel
                    enqueueAcceptRemainderInTx(jdbc, tenantId, chainId, workId, offerId, nextOfferVer, holdId, entryQueueSeq, confOdt);

                    var res = new AcceptOfferResult(offerId, entryId, "ACCEPTED", nextOfferVer, "FULFILLED",
                        conf.appointmentId(), conf.appointmentVersion(), conf.appointmentStatus(), conf.confirmedAt(), false);
                    saveReceiptInTx(jdbc, tenantId, self.principalId(), OP_ACCEPT_OFFER, cmd.idempotencyKey(),
                        reqDigest, offerId, nextOfferVer, toJson(res), confOdt);
                    return res;
                }
            }));
        } catch (HoldException hex) {
            if (expiredHoldToClean[0] != null) {
                expiryService.releaseExpiredHold(tenantId, expiredHoldToClean[0], 1L);
            } else if (expiredChangeOfferToClean[0] != null) {
                expireChangeOffer(tenantId, expiredChangeOfferToClean[0], null);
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
                SELECT o.entry_id, o.work_id, o.chain_id, o.hold_id, o.state, o.version, e.patient_id,
                       e.version AS cur_entry_ver, o.offer_mode, o.change_id
                FROM waitlist_offer o
                JOIN waitlist_entry e ON (e.tenant_id, e.id) = (o.tenant_id, o.entry_id)
                WHERE o.tenant_id = ? AND o.id = ?
                FOR UPDATE OF o, e
                """, (rs, n) -> new Object[]{
                    rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                    rs.getObject(4, UUID.class), rs.getString(5), rs.getLong(6),
                    rs.getObject(7, UUID.class), rs.getLong(8), rs.getString(9), rs.getObject(10, UUID.class)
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
            String offerMode = (String) of[8];
            UUID changeId = (UUID) of[9];

            if (!"PENDING".equals(offerState)) {
                throw new HoldException(ErrorCode.INVALID_STATE, "waitlist offer is not PENDING: " + offerState);
            }
            if (offerVer != cmd.expectedVersion()) {
                throw new HoldException(ErrorCode.STALE, "waitlist offer version mismatch");
            }

            Instant now = dbClock(jdbc);
            var nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

            long nextOfferVer = offerVer + 1;
            if ("CHANGE".equals(offerMode)) {
                var relSummary = WaitlistDeltaSupport.releaseSingleChangeOfferDeltaInTx(jdbc, outbox, tenantId, offerId, now);
                if (changeId != null) {
                    jdbc.update("UPDATE appointment_change SET state='REVOKED', revoked_at=? WHERE tenant_id=? AND id=? AND state='VERIFIED'",
                        nowOdt, tenantId, changeId);
                }
                hook.onStage(WaitlistFaultPoint.DECLINE_AFTER_HOLD_REVOKE);
                jdbc.update("""
                    UPDATE waitlist_offer
                    SET state = 'DECLINED', version = ?, terminal_at = ?, terminal_reason = 'DECLINED_BY_PATIENT'
                    WHERE tenant_id = ? AND id = ? AND state = 'PENDING' AND version = ?
                    """, nextOfferVer, nowOdt, tenantId, offerId, offerVer);
                WaitlistChangeSupport.enqueueContinuationInTx(jdbc, tenantId, chainId, workId, offerId, nextOfferVer,
                    false, 0L, relSummary.releasedOpportunity().unitSpans(), Map.of(),
                    relSummary.releasedOpportunity().quantities(), Map.of(), nowOdt);
            } else {
                var returnedUnits = collectActiveHoldUnits(jdbc, tenantId, holdId);
                var returnedQtys = collectActiveHoldQtys(jdbc, tenantId, holdId);
                expiryService.releaseHoldInTx(jdbc, tenantId, holdId, 1L, false, "REVOKED", "WAITLIST_OFFER_DECLINED", p -> {});
                hook.onStage(WaitlistFaultPoint.DECLINE_AFTER_HOLD_REVOKE);
                jdbc.update("""
                    UPDATE waitlist_offer
                    SET state = 'DECLINED', version = ?, terminal_at = ?, terminal_reason = 'DECLINED_BY_PATIENT'
                    WHERE tenant_id = ? AND id = ? AND state = 'PENDING' AND version = ?
                    """, nextOfferVer, nowOdt, tenantId, offerId, offerVer);
                HoldExpiryService.enqueueOfferContinuationInTx(jdbc, tenantId, chainId, workId, offerId, nextOfferVer,
                    returnedUnits, returnedQtys, nowOdt);
            }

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

            // If INVITED, revoke any PENDING offer (NEW Hold or CHANGE delta) in the same root tx and continue the chain!
            var pendingOffers = jdbc.query("""
                SELECT id, work_id, chain_id, hold_id, version, offer_mode, change_id
                FROM waitlist_offer WHERE tenant_id=? AND entry_id=? AND state='PENDING' FOR UPDATE
                """, (rs, n) -> new Object[]{
                    rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                    rs.getObject(4, UUID.class), rs.getLong(5), rs.getString(6), rs.getObject(7, UUID.class)
                }, tenantId, entryId);
            if (!pendingOffers.isEmpty()) {
                var of = pendingOffers.getFirst();
                UUID offerId = (UUID) of[0];
                UUID workId = (UUID) of[1];
                UUID chainId = (UUID) of[2];
                UUID holdId = (UUID) of[3];
                long offerVer = (Long) of[4];
                String offerMode = (String) of[5];
                UUID changeId = (UUID) of[6];
                revokedOfferId = offerId;
                long nextOfferVer = offerVer + 1;

                if ("CHANGE".equals(offerMode)) {
                    var relSummary = WaitlistDeltaSupport.releaseSingleChangeOfferDeltaInTx(jdbc, outbox, tenantId, offerId, now);
                    if (changeId != null) {
                        jdbc.update("UPDATE appointment_change SET state='REVOKED', revoked_at=? WHERE tenant_id=? AND id=? AND state='VERIFIED'",
                            nowOdt, tenantId, changeId);
                    }
                    hook.onStage(WaitlistFaultPoint.WITHDRAW_AFTER_HOLD_REVOKE);
                    jdbc.update("""
                        UPDATE waitlist_offer
                        SET state = 'WITHDRAWN', version = ?, terminal_at = ?, terminal_reason = 'ENTRY_WITHDRAWN_BY_PATIENT'
                        WHERE tenant_id = ? AND id = ? AND state = 'PENDING' AND version = ?
                        """, nextOfferVer, nowOdt, tenantId, offerId, offerVer);
                    WaitlistChangeSupport.enqueueContinuationInTx(jdbc, tenantId, chainId, workId, offerId, nextOfferVer,
                        false, 0L, relSummary.releasedOpportunity().unitSpans(), Map.of(),
                        relSummary.releasedOpportunity().quantities(), Map.of(), nowOdt);
                } else {
                    var returnedUnits = collectActiveHoldUnits(jdbc, tenantId, holdId);
                    var returnedQtys = collectActiveHoldQtys(jdbc, tenantId, holdId);
                    expiryService.releaseHoldInTx(jdbc, tenantId, holdId, 1L, false, "REVOKED", "WAITLIST_ENTRY_WITHDRAWN", p -> {});
                    hook.onStage(WaitlistFaultPoint.WITHDRAW_AFTER_HOLD_REVOKE);
                    jdbc.update("""
                        UPDATE waitlist_offer
                        SET state = 'WITHDRAWN', version = ?, terminal_at = ?, terminal_reason = 'ENTRY_WITHDRAWN_BY_PATIENT'
                        WHERE tenant_id = ? AND id = ? AND state = 'PENDING' AND version = ?
                        """, nextOfferVer, nowOdt, tenantId, offerId, offerVer);
                    HoldExpiryService.enqueueOfferContinuationInTx(jdbc, tenantId, chainId, workId, offerId, nextOfferVer,
                        returnedUnits, returnedQtys, nowOdt);
                }

                outbox.append(tenantId.toString(),
                    HoldEventEnvelope.waitlistOfferTerminalEventId(tenantId, offerId, nextOfferVer),
                    HoldEventEnvelope.waitlistOfferTerminal(tenantId, offerId, entryId, chainId,
                        nextOfferVer, "WITHDRAWN", "ENTRY_WITHDRAWN_BY_PATIENT", now));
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
                // §8.5: Authoritatively verify waitlistManaged (never trust raw boolean alone!)
                if (payload.path("waitlistManaged").asBoolean(false)
                    && payload.hasNonNull("waitlistChainId") && payload.hasNonNull("waitlistOfferId")) {
                    UUID wlChainId = UUID.fromString(payload.path("waitlistChainId").asText());
                    UUID wlOfferId = UUID.fromString(payload.path("waitlistOfferId").asText());
                    Integer verified = jdbc.queryForObject("""
                        SELECT count(*) FROM waitlist_offer
                        WHERE tenant_id = ? AND id = ? AND chain_id = ? AND state = 'ACCEPTED'
                        """, Integer.class, tenantId, wlOfferId, wlChainId);
                    if (verified != null && verified == 1) {
                        return IngestOutcome.SKIPPED_WAITLIST_OWNED;
                    }
                }
                if (!payload.hasNonNull("registrationWatermark") || !payload.path("registrationWatermark").isIntegralNumber()) {
                    throw new HoldException(ErrorCode.INVALID_INPUT, "missing registrationWatermark on ResourcesReleased");
                }
                long watermark = payload.path("registrationWatermark").asLong(-1L);
                if (watermark < 0L) {
                    throw new HoldException(ErrorCode.INVALID_INPUT, "negative registrationWatermark: " + watermark);
                }
                UUID changeId = UUID.fromString(payload.path("changeId").asText());
                long ver = payload.path("version").asLong(1L);
                ReleaseOpportunity opp = HoldExpiryService.parseOpportunityFromPayload(payload.toString());
                if (opp.isEmpty()) return IngestOutcome.SKIPPED_EMPTY_OR_UNRELATED;
                String releaseKey = tenantId + ":CHANGE:" + changeId;
                return ingestReleaseEventInTx(jdbc, tenantId, "CHANGE_RELEASE", changeId, ver, releaseKey, opp, watermark);
            } else if ("HoldExpired".equals(eventType)) {
                if (payload.path("waitlistOwned").asBoolean(false)) {
                    return IngestOutcome.SKIPPED_WAITLIST_OWNED;
                }
                if (!payload.hasNonNull("registrationWatermark") || !payload.path("registrationWatermark").isIntegralNumber()) {
                    throw new HoldException(ErrorCode.INVALID_INPUT, "missing registrationWatermark on HoldExpired");
                }
                long watermark = payload.path("registrationWatermark").asLong(-1L);
                if (watermark < 0L) {
                    throw new HoldException(ErrorCode.INVALID_INPUT, "negative registrationWatermark: " + watermark);
                }
                UUID holdId = UUID.fromString(payload.path("holdId").asText());
                long ver = payload.path("version").asLong(2L);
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
        if (watermark < 0L) throw new HoldException(ErrorCode.INVALID_INPUT, "negative registrationWatermark: " + watermark);
        String payloadJson = HoldExpiryService.serializeOpportunityPayload(opp);
        String releaseDigest = CanonicalHoldPlan.sha256Hex(payloadJson);

        // Logical release_key dedup: verify digest, source, version, AND watermark (§8.1)
        var existing = jdbc.query(
            "SELECT release_digest, source_kind, source_id, source_version, registration_watermark FROM waitlist_work WHERE tenant_id = ? AND release_key = ?",
            (rs, n) -> new Object[]{rs.getString(1), rs.getString(2), rs.getObject(3, UUID.class), rs.getLong(4), rs.getLong(5)},
            tenantId, releaseKey);
        if (!existing.isEmpty()) {
            var ex = existing.getFirst();
            if (!ex[0].equals(releaseDigest) || !ex[1].equals(sourceKind) || !ex[2].equals(sourceId)
                || ((Long) ex[3]) != sourceVersion || ((Long) ex[4]) != watermark) {
                throw new HoldException(ErrorCode.CONFLICT, "release_key semantic mismatch for " + releaseKey);
            }
            return IngestOutcome.DUPLICATE_RELEASE_KEY;
        }

        // §8.1 FIX: Legitimate watermark=0 MUST be preserved verbatim (NEVER fall back to current last_seq!)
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

        String batchesJson = WaitlistChangeSupport.serializeBatchesJson(List.of(new WatermarkedBatch(watermark, opp)));
        int workIns = jdbc.update("""
            INSERT INTO waitlist_work(
                tenant_id, id, release_key, source_kind, source_id, source_version,
                release_payload, release_digest, chain_id, depth, opp_seq, registration_watermark,
                release_batches, state, attempt, next_at, fence, created_at, updated_at
            ) VALUES (?,?,?,?,?,?,?::jsonb,?,?,0,1,?,?::jsonb,'READY',0,?,0,?,?)
            ON CONFLICT (tenant_id, release_key) DO NOTHING
            """, tenantId, UUID.randomUUID(), releaseKey, sourceKind, sourceId, sourceVersion,
            payloadJson, releaseDigest, chainId, watermark, batchesJson, nowOdt, nowOdt, nowOdt);
        return workIns == 1 ? IngestOutcome.CREATED : IngestOutcome.DUPLICATE_RELEASE_KEY;
    }

    // =========================================================================
    // 6b. Independent CHANGE Offer Expiry (Timer / Sweeper / Lazy Cleanup)
    // =========================================================================

    public HoldExpiryService.ReleaseOutcome expireChangeOffer(UUID tenantId, UUID offerId, Long expectedVersion) {
        Objects.requireNonNull(tenantId);
        Objects.requireNonNull(offerId);
        return identity.withSystemTenantTransaction(tenantId, jdbc ->
            WaitlistChangeSupport.expireChangeOfferInTx(jdbc, outbox, tenantId, offerId, expectedVersion));
    }

    public HoldExpiryService.ReleaseOutcome handleChangeOfferExpiryEnvelope(String envelopeJson) {
        try {
            JsonNode root = MAPPER.readTree(envelopeJson);
            if (!"WaitlistChangeOfferExpiryDue".equals(root.path("eventType").asText())) {
                return HoldExpiryService.ReleaseOutcome.NOOP;
            }
            UUID tenantId = UUID.fromString(root.path("tenantId").asText());
            JsonNode p = root.path("payload");
            UUID offerId = UUID.fromString(p.path("offerId").asText());
            long ver = p.path("version").asLong(1L);
            return expireChangeOffer(tenantId, offerId, ver);
        } catch (Exception e) {
            throw new IllegalArgumentException("malformed WaitlistChangeOfferExpiryDue envelope", e);
        }
    }

    public int sweepDueChangeOffers(int limit) {
        int lim = Math.max(1, Math.min(100, limit));
        var due = readJdbc.query("""
            SELECT tenant_id, id FROM waitlist_offer
            WHERE state = 'PENDING' AND offer_mode = 'CHANGE' AND expires_at <= clock_timestamp()
            ORDER BY expires_at, tenant_id, id
            LIMIT ?
            """, (rs, n) -> new UUID[]{rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)}, lim);
        int released = 0;
        for (UUID[] pair : due) {
            if (expireChangeOffer(pair[0], pair[1], null) == HoldExpiryService.ReleaseOutcome.RELEASED) {
                released++;
            }
        }
        return released;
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
                attempt = CASE WHEN w.state = 'RUNNING' THEN w.attempt + 1 ELSE w.attempt END,
                lease_until = clock_timestamp() + (? * interval '1 millisecond'),
                updated_at = clock_timestamp()
            FROM pick p
            WHERE (w.tenant_id, w.id) = (p.tenant_id, p.id)
            RETURNING w.tenant_id, w.id, w.release_key, w.source_kind, w.source_id, w.source_version,
                      w.release_payload::text, w.release_digest, w.chain_id, w.depth, w.opp_seq,
                      w.registration_watermark, w.cursor_priority, w.cursor_seq, w.cursor_entry_id,
                      w.attempt, w.fence, w.lease_until, w.release_batches::text, w.prefix_checkpoint::text
            """, (rs, n) -> new ClaimedWork(
                rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                rs.getString(4), rs.getObject(5, UUID.class), rs.getLong(6),
                rs.getString(7), rs.getString(8), rs.getObject(9, UUID.class),
                rs.getInt(10), rs.getInt(11), rs.getLong(12),
                (Integer) rs.getObject(13), (Long) rs.getObject(14), rs.getObject(15, UUID.class),
                rs.getInt(16), rs.getLong(17), rs.getObject(18, OffsetDateTime.class).toInstant(),
                rs.getString(19), rs.getString(20)),
            leaseMs);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
    }

    public WorkRunResult processClaimedWork(ClaimedWork work) {
        return processClaimedWork(work, p -> {});
    }

    /**
     * Authoritative elimination basis recorded when an earlier WAITING candidate is skipped (D-M06-01 §1 #3).
     * Inside the offer-commit lock, every recorded version (including absent rows = 0) is re-checked against live DB;
     * any change (e.g. concurrent stock release without mutating waitlist_entry.version) triggers PREFIX_CHANGED rescan.
     */
    private record EliminationBasis(
        String kind, // "STATIC" | "AUTHORITY_SNAPSHOT"
        Map<UUID, Long> stockVersions,
        Map<UUID, Long> quotaVersions,
        Map<String, Long> occupancyDayVersions,
        Map<String, Long> usageSubjectVersions,
        Map<UUID, Long> ruleSourceVersions
    ) {
        static final EliminationBasis STATIC = new EliminationBasis("STATIC", Map.of(), Map.of(), Map.of(), Map.of(), Map.of());

        static EliminationBasis fromSolveResult(OrderCandidateFacade.SolveFacadeResult solveRes) {
            if (solveRes == null || solveRes.facts() == null || solveRes.snapshot() == null) return STATIC;
            var facts = solveRes.facts();
            var stock = new TreeMap<UUID, Long>();
            for (var s : facts.stockBalances()) stock.put(s.consumableId(), s.version());
            var quota = new TreeMap<UUID, Long>();
            for (var q : facts.quotaBalances()) quota.put(q.bucketId(), q.usageVersion());
            var occ = new TreeMap<String, Long>();
            for (var e : facts.occupancyDayVersions().entrySet()) {
                occ.put(e.getKey().subjectKind() + ":" + e.getKey().subjectId() + ":" + e.getKey().utcDay(), e.getValue());
            }
            var usage = new TreeMap<String, Long>();
            for (var e : facts.usageSubjectVersions().entrySet()) {
                usage.put(e.getKey().subjectKind() + ":" + e.getKey().subjectId(), e.getValue());
            }
            var rules = new TreeMap<UUID, Long>();
            for (var b : solveRes.snapshot().bindings()) {
                rules.merge(b.examItemId(), b.sourceVersion(), Math::max);
            }
            return new EliminationBasis("AUTHORITY_SNAPSHOT", Map.copyOf(stock), Map.copyOf(quota),
                Map.copyOf(occ), Map.copyOf(usage), Map.copyOf(rules));
        }
    }

    private record PrefixCheck(UUID entryId, long version, long queueSeq, int priority, EliminationBasis basis) {
        PrefixCheck(UUID entryId, long version, long queueSeq, int priority) {
            this(entryId, version, queueSeq, priority, EliminationBasis.STATIC);
        }
    }

    public WorkRunResult processClaimedWork(ClaimedWork work, WaitlistFaultHook faultHook) {
        Objects.requireNonNull(work);
        WaitlistFaultHook hook = faultHook == null ? p -> {} : faultHook;
        long claimDeadlineNanos = System.nanoTime() + Math.multiplyExact(Math.max(5000L, solveBudgetMs), 1_000_000L);

        ReleaseOpportunity opp = HoldExpiryService.parseOpportunityFromPayload(work.releasePayloadJson());
        if (opp.isEmpty()) {
            finishWorkWithFence(work, "COMPLETED", null, "EMPTY_RELEASE", 0);
            return new WorkRunResult(work.workId(), "COMPLETED", null, 0, "EMPTY_RELEASE", "NONE");
        }
        if (work.attempt() > MAX_WORK_ATTEMPTS) {
            finishWorkWithFence(work, "INCOMPLETE", null, "MAX_RETRIES_EXHAUSTED", 0);
            return new WorkRunResult(work.workId(), "INCOMPLETE", null, 0, "MAX_RETRIES_EXHAUSTED", "NONE");
        }

        List<WatermarkedBatch> batches = WaitlistChangeSupport.parseBatchesJson(
            work.releaseBatchesJson(), work.registrationWatermark(), opp);
        long maxWatermark = batches.stream().mapToLong(WatermarkedBatch::watermark).max().orElse(work.registrationWatermark());
        if (maxWatermark <= 0L) {
            finishWorkWithFence(work, "COMPLETED", null, "ZERO_WATERMARK_NO_ELIGIBLE_ENTRY", 0);
            return new WorkRunResult(work.workId(), "COMPLETED", null, 0, "ZERO_WATERMARK_NO_ELIGIBLE_ENTRY", "NONE");
        }

        // Check chain budgets first (5 reschedules, 16 offers, 256 checks)
        var chainStats = readJdbc.query("""
            SELECT successful_reschedules, total_offers_created, total_entries_checked
            FROM waitlist_chain WHERE tenant_id=? AND chain_id=?
            """, (rs, n) -> new int[]{rs.getInt(1), rs.getInt(2), rs.getInt(3)}, work.tenantId(), work.chainId());
        if (chainStats.isEmpty()) {
            finishWorkWithFence(work, "FAILED", null, "CHAIN_MISSING", 0);
            return new WorkRunResult(work.workId(), "FAILED", null, 0, "CHAIN_MISSING", "NONE");
        }
        int chainResched = chainStats.getFirst()[0];
        int chainOffers = chainStats.getFirst()[1];
        int chainChecked = chainStats.getFirst()[2];
        if (chainResched >= 5 || chainOffers >= MAX_OFFERS_PER_CHAIN || chainChecked >= MAX_ENTRIES_PER_CHAIN) {
            String stopR = chainResched >= 5 ? "CHAIN_DEPTH_CAP_5"
                : (chainOffers >= MAX_OFFERS_PER_CHAIN ? "CHAIN_OFFER_CAP_16" : "CHAIN_CHECK_CAP_256");
            finishWorkWithFence(work, "INCOMPLETE", null, stopR, 0);
            return new WorkRunResult(work.workId(), "INCOMPLETE", null, 0, stopR, "NONE");
        }

        Set<UUID> invitedInChain = new HashSet<>(readJdbc.queryForList(
            "SELECT entry_id FROM waitlist_offer WHERE tenant_id = ? AND chain_id = ?",
            UUID.class, work.tenantId(), work.chainId()));
        Set<UUID> adjustedApptsInChain = new HashSet<>(readJdbc.queryForList(
            "SELECT appointment_id FROM waitlist_chain_appointment WHERE tenant_id = ? AND chain_id = ?",
            UUID.class, work.tenantId(), work.chainId()));

        // Conservative provably-safe date bounds for SQL pre-filter (±2 days covers all timezones & prep/cleanup offsets!)
        LocalDate safeMinDate = null;
        LocalDate safeMaxDate = null;
        if (!opp.unitSpans().isEmpty() && opp.quantities().isEmpty()) {
            for (var list : opp.unitSpans().values()) {
                for (var iv : list) {
                    LocalDate lo = iv.start().atOffset(ZoneOffset.UTC).toLocalDate().minusDays(2);
                    LocalDate hi = iv.end().atOffset(ZoneOffset.UTC).toLocalDate().plusDays(2);
                    if (safeMinDate == null || lo.isBefore(safeMinDate)) safeMinDate = lo;
                    if (safeMaxDate == null || hi.isAfter(safeMaxDate)) safeMaxDate = hi;
                }
            }
        }

        // §8.2: Redis ZSet hint genuinely participates by scoping initial PG prefix check up to hinted entry!
        Set<UUID> hintIds = queryRedisHintsForRelease(work.tenantId(), opp);
        Long redisHintMaxSeq = null;
        if (!hintIds.isEmpty()) {
            redisHintHits.incrementAndGet();
            var hintSeqs = readJdbc.queryForList("""
                SELECT min(queue_seq) FROM waitlist_entry
                WHERE tenant_id = ? AND state = 'WAITING' AND queue_seq <= ? AND id = ANY(?::uuid[])
                """, Long.class, work.tenantId(), maxWatermark, hintIds.stream().map(UUID::toString).toArray(String[]::new));
            if (!hintSeqs.isEmpty() && hintSeqs.getFirst() != null) {
                redisHintMaxSeq = hintSeqs.getFirst();
            }
        }

        int claimBudget = Math.min(MAX_ENTRIES_PER_CLAIM, MAX_ENTRIES_PER_CHAIN - chainChecked);
        int scanned = 0;
        String lastSolverEngine = "JAVA_DFS";
        // Restore persisted prefix checkpoint across pages so cross-page prefix verification is exact (§8.2)!
        var checkedPrefix = new ArrayList<PrefixCheck>(parsePrefixCheckpoint(work.prefixCheckpointJson()));

        Integer curPrio = work.cursorPriority();
        Long curSeq = work.cursorSeq();
        UUID curId = work.cursorEntryId();
        boolean hasMoreInQueue = false;
        boolean usedRedisScope = (curPrio == null && redisHintMaxSeq != null);

        while (scanned < claimBudget) {
            int toFetch = Math.min(PAGE_SIZE, claimBudget - scanned);
            long pageMaxSeq = usedRedisScope ? Math.min(maxWatermark, redisHintMaxSeq) : maxWatermark;
            List<CandidateEntryRow> page = fetchCandidatePage(
                work.tenantId(), pageMaxSeq, curPrio, curSeq, curId, safeMinDate, safeMaxDate, toFetch + 1);
            boolean pageHasMore = page.size() > toFetch;
            if (pageHasMore) page = page.subList(0, toFetch);

            if (page.isEmpty()) {
                if (usedRedisScope && redisHintMaxSeq < maxWatermark) {
                    // Redis hint prefix exhausted without match -> continue full PG scan past hint!
                    usedRedisScope = false;
                    pgBackfills.incrementAndGet();
                    continue;
                }
                hasMoreInQueue = false;
                break;
            }
            if (redisHintStore.isEnabled() && scanned == 0 && !hintIds.contains(page.getFirst().entryId())) {
                pgBackfills.incrementAndGet();
            }

            for (int pi = 0; pi < page.size(); pi++) {
                CandidateEntryRow cand = page.get(pi);
                if (System.nanoTime() >= claimDeadlineNanos) {
                    // Preserve cursor BEFORE this unchecked candidate and retry with backoff (§8.2)
                    return backoffOrIncomplete(work, curPrio, curSeq, curId, scanned, "CLAIM_DEADLINE_EXCEEDED", lastSolverEngine);
                }

                // Filter visible release batches for this candidate's queue_seq (§8.5)
                ReleaseOpportunity visibleOpp = WaitlistMatching.visibleOpportunityForSeq(batches, cand.queueSeq());
                if (visibleOpp.isEmpty()) {
                    scanned++;
                    checkedPrefix.add(new PrefixCheck(cand.entryId(), cand.version(), cand.queueSeq(), cand.authorizedPriority()));
                    curPrio = cand.authorizedPriority(); curSeq = cand.queueSeq(); curId = cand.entryId();
                    continue;
                }

                if (invitedInChain.contains(cand.entryId())
                    || ("CHANGE".equals(cand.mode()) && cand.sourceAppointmentId() != null
                        && adjustedApptsInChain.contains(cand.sourceAppointmentId()))) {
                    scanned++;
                    checkedPrefix.add(new PrefixCheck(cand.entryId(), cand.version(), cand.queueSeq(), cand.authorizedPriority()));
                    curPrio = cand.authorizedPriority(); curSeq = cand.queueSeq(); curId = cand.entryId();
                    continue;
                }

                scanned++;
                try {
                    long remMs = Math.max(200L, (claimDeadlineNanos - System.nanoTime()) / 1_000_000L);
                    var parsedConds = parseItemConditionsFromJson(cand.constraintsJson());
                    if (parsedConds.isEmpty()) {
                        checkedPrefix.add(new PrefixCheck(cand.entryId(), cand.version(), cand.queueSeq(), cand.authorizedPriority()));
                        curPrio = cand.authorizedPriority(); curSeq = cand.queueSeq(); curId = cand.entryId();
                        continue;
                    }

                    Instant winStart = parsedConds.stream().flatMap(c -> c.allowedWindows().stream())
                        .map(TimeInterval::start).min(Instant::compareTo).orElse(null);
                    Instant winEnd = parsedConds.stream().flatMap(c -> c.allowedWindows().stream())
                        .map(TimeInterval::end).max(Instant::compareTo).orElse(null);
                    if (winStart == null || winEnd == null || !winStart.isBefore(winEnd)) {
                        checkedPrefix.add(new PrefixCheck(cand.entryId(), cand.version(), cand.queueSeq(), cand.authorizedPriority()));
                        curPrio = cand.authorizedPriority(); curSeq = cand.queueSeq(); curId = cand.entryId();
                        continue;
                    }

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

                    // §8.1 #5 FIX: Load institution-published authorized substitutions when allowSubstitution=true!
                    List<ResourceSearchRequest.Substitution> allowedSubs = cand.allowSubstitution()
                        ? WaitlistChangeSupport.loadAuthorizedSubstitutions(readJdbc, work.tenantId(), cand.orderId(), cand.orderRevision())
                        : List.of();
                    var prefs = parsePreferencesFromJson(cand.constraintsJson());
                    var constraints = new PatientConstraintInput(
                        perItemWin, reqSt, reqEq,
                        prefs.preferredStaffIds(), prefs.preferredEquipmentIds(), prefs.preferredWindows(),
                        null, false, true, null, 3, allowedSubs);

                    OrderCandidateFacade.SolveFacadeResult solveRes;
                    WaitlistChangeSupport.FrozenChangeBaseline changeBaseline = null;
                    if ("CHANGE".equals(cand.mode())) {
                        Set<UUID> targetItems = perItemWin.keySet();
                        changeBaseline = WaitlistChangeSupport.loadChangeBaseline(
                            readJdbc, work.tenantId(), cand.sourceAppointmentId(), targetItems, constraints);
                        if (cand.sourceAppointmentVersion() != null && changeBaseline.appointmentVersion() != cand.sourceAppointmentVersion()) {
                            if (!invalidateEntryWithFence(work, cand.entryId(), "SOURCE_APPOINTMENT_VERSION_CHANGED")) {
                                return new WorkRunResult(work.workId(), "FENCE_REJECTED", null, scanned, "stale fence on invalidate", lastSolverEngine);
                            }
                            checkedPrefix.add(new PrefixCheck(cand.entryId(), cand.version(), cand.queueSeq(), cand.authorizedPriority()));
                            curPrio = cand.authorizedPriority(); curSeq = cand.queueSeq(); curId = cand.entryId();
                            continue;
                        }
                        ImprovementMode impMode = ImprovementMode.valueOf(cand.improvementMode());
                        var wlCtx = WaitlistChangeSupport.buildChangeSolveContext(visibleOpp, changeBaseline, impMode);
                        solveRes = OrderCandidateFacade.solveChangeOrderForWaitlistPrincipal(
                            identity, work.tenantId(), cand.authorizingPrincipalId(), cand.patientId(),
                            cand.orderId(), cand.orderRevision(), changeBaseline.holdId(), targetItems,
                            winStart, winEnd, constraints, wlCtx, remMs, RoutingMode.AUTO, cpSatDelegate);
                    } else {
                        solveRes = OrderCandidateFacade.solveOrderForWaitlistPrincipal(
                            identity, work.tenantId(), cand.authorizingPrincipalId(), cand.patientId(),
                            cand.orderId(), cand.orderRevision(), winStart, winEnd, constraints, visibleOpp,
                            remMs, RoutingMode.AUTO, cpSatDelegate);
                    }

                    if (solveRes.tiered() != null && solveRes.tiered().selectedPath() != null) {
                        lastSolverEngine = solveRes.tiered().selectedPath();
                    }

                    // §8.1 #2 & §8.2 FIX: Strictly distinguish UNKNOWN / truncated domain vs proven infeasibility!
                    SolveStatus st = solveRes.tiered() == null ? SolveStatus.UNKNOWN : solveRes.tiered().report().status();
                    boolean isUnknownOrTruncated = solveRes.completenessError() != null
                        || st == SolveStatus.UNKNOWN
                        || st == SolveStatus.LIMITED
                        || st == SolveStatus.STALE
                        || (solveRes.verifiedCandidates().isEmpty() && solveRes.domainTruncated());
                    if (isUnknownOrTruncated && solveRes.verifiedCandidates().isEmpty()) {
                        // NEVER skip an earlier entry on UNKNOWN/truncation! Backoff at cursor BEFORE this entry!
                        return backoffOrIncomplete(work, curPrio, curSeq, curId, scanned - 1,
                            "UNKNOWN_OR_TRUNCATED:" + (solveRes.completenessError() != null ? solveRes.completenessError() : st),
                            lastSolverEngine);
                    }

                    if (solveRes.verifiedCandidates().isEmpty()) {
                        if (!recordEntryNoMatchWithFence(work, cand.entryId(), "NO_WITNESSED_PLAN")) {
                            return new WorkRunResult(work.workId(), "FENCE_REJECTED", null, scanned, "stale fence on no-match", lastSolverEngine);
                        }
                        checkedPrefix.add(new PrefixCheck(cand.entryId(), cand.version(), cand.queueSeq(), cand.authorizedPriority(),
                            EliminationBasis.fromSolveResult(solveRes)));
                        curPrio = cand.authorizedPriority(); curSeq = cand.queueSeq(); curId = cand.entryId();
                        continue;
                    }

                    // Try each verified candidate in rank order (if top candidate fails notice/TTL cutoff, try next!)
                    Instant nowCheck = dbClock(readJdbc);
                    Instant planExp = CanonicalHoldPlan.truncateToMicros(solveRes.asOf().plus(PLAN_TTL));
                    OrderCandidateFacade.VerifiedCandidate chosenCandidate = null;
                    Instant chosenExpiry = null;

                    for (var vc : solveRes.verifiedCandidates()) {
                        var bounds = new ArrayList<ItemExpiryBound>();
                        var oldReschedCutoffs = new ArrayList<Instant>();
                        for (var entryChoice : vc.bindingsByItem().entrySet()) {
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
                            if ("CHANGE".equals(cand.mode()) && changeBaseline != null) {
                                Instant oldS = changeBaseline.oldStartByItem().get(itemId);
                                if (oldS != null) {
                                    oldReschedCutoffs.add(oldS.minusSeconds(Math.max(0, rules.rescheduleNoticeSeconds())));
                                }
                            }
                        }
                        var optExpiry = "CHANGE".equals(cand.mode())
                            ? WaitlistMatching.computeChangeOfferExpiry(nowCheck, planExp, cand.noticeSeconds(), bounds, oldReschedCutoffs)
                            : WaitlistMatching.computeOfferExpiry(nowCheck, planExp, cand.noticeSeconds(), bounds);
                        if (optExpiry.isPresent()) {
                            chosenCandidate = vc;
                            chosenExpiry = optExpiry.get();
                            break;
                        }
                    }

                    if (chosenCandidate == null) {
                        if (!recordEntryNoMatchWithFence(work, cand.entryId(), "NOTICE_OR_TTL_TOO_SHORT")) {
                            return new WorkRunResult(work.workId(), "FENCE_REJECTED", null, scanned, "stale fence on ttl-skip", lastSolverEngine);
                        }
                        checkedPrefix.add(new PrefixCheck(cand.entryId(), cand.version(), cand.queueSeq(), cand.authorizedPriority()));
                        curPrio = cand.authorizedPriority(); curSeq = cand.queueSeq(); curId = cand.entryId();
                        continue;
                    }

                    UUID offerId = UUID.randomUUID();
                    UUID committedOfferId;
                    if ("CHANGE".equals(cand.mode())) {
                        UUID changeId = UUID.randomUUID();
                        committedOfferId = commitChangeOfferWrapperInShortTx(
                            work, cand, checkedPrefix, maxWatermark, safeMinDate, safeMaxDate,
                            changeBaseline, solveRes, chosenCandidate, offerId, changeId,
                            chosenExpiry, planExp, scanned, constraintsJsonOf(constraints), hook);
                    } else {
                        UUID groupId = UUID.randomUUID();
                        var trusted = solveRes.selectPlan(chosenCandidate, cand.authorizingPrincipalId(), PLAN_TTL);
                        committedOfferId = commitOfferInShortTx(
                            work, cand, checkedPrefix, maxWatermark, safeMinDate, safeMaxDate,
                            trusted, offerId, groupId, chosenExpiry, scanned, constraintsJsonOf(constraints), hook);
                    }
                    if (committedOfferId != null) {
                        return new WorkRunResult(work.workId(), "COMPLETED", committedOfferId, scanned, "OFFER_CREATED", lastSolverEngine);
                    }
                } catch (IdentityService.Denied | IdentityService.NotFound authEx) {
                    if (!invalidateEntryWithFence(work, cand.entryId(), "PRINCIPAL_OR_ORDER_INVALID")) {
                        return new WorkRunResult(work.workId(), "FENCE_REJECTED", null, scanned, "stale fence on auth-invalidate", lastSolverEngine);
                    }
                    checkedPrefix.add(new PrefixCheck(cand.entryId(), cand.version(), cand.queueSeq(), cand.authorizedPriority()));
                    curPrio = cand.authorizedPriority(); curSeq = cand.queueSeq(); curId = cand.entryId();
                } catch (HoldException hex) {
                    if (hex.code() == ErrorCode.UNAUTHORIZED) {
                        if (!invalidateEntryWithFence(work, cand.entryId(), "AUTHORIZATION_REVOKED")) {
                            return new WorkRunResult(work.workId(), "FENCE_REJECTED", null, scanned, "stale fence on unauth-invalidate", lastSolverEngine);
                        }
                        checkedPrefix.add(new PrefixCheck(cand.entryId(), cand.version(), cand.queueSeq(), cand.authorizedPriority()));
                        curPrio = cand.authorizedPriority(); curSeq = cand.queueSeq(); curId = cand.entryId();
                    } else if (hex.code() == ErrorCode.STALE && hex.getMessage() != null && hex.getMessage().contains("PREFIX_CHANGED")) {
                        // §8.1 #3: An earlier entry revived or changed -> reset cursor to head & re-evaluate!
                        return backoffOrIncomplete(work, null, null, null, scanned, "PREFIX_CHANGED_RESCAN", lastSolverEngine);
                    } else if (hex.code() == ErrorCode.STALE && hex.getMessage() != null
                        && (hex.getMessage().contains("fence") || hex.getMessage().contains("lease"))) {
                        return new WorkRunResult(work.workId(), "FENCE_REJECTED", null, scanned, hex.getMessage(), lastSolverEngine);
                    } else {
                        if (!recordEntryNoMatchWithFence(work, cand.entryId(), "RESERVE_CONFLICT:" + hex.code())) {
                            return new WorkRunResult(work.workId(), "FENCE_REJECTED", null, scanned, "stale fence on reserve-conflict", lastSolverEngine);
                        }
                        checkedPrefix.add(new PrefixCheck(cand.entryId(), cand.version(), cand.queueSeq(), cand.authorizedPriority()));
                        curPrio = cand.authorizedPriority(); curSeq = cand.queueSeq(); curId = cand.entryId();
                    }
                } catch (IdentityService.Conflict confEx) {
                    if (!invalidateEntryWithFence(work, cand.entryId(), "ORDER_REVISION_CHANGED")) {
                        return new WorkRunResult(work.workId(), "FENCE_REJECTED", null, scanned, "stale fence on rev-invalidate", lastSolverEngine);
                    }
                    checkedPrefix.add(new PrefixCheck(cand.entryId(), cand.version(), cand.queueSeq(), cand.authorizedPriority()));
                    curPrio = cand.authorizedPriority(); curSeq = cand.queueSeq(); curId = cand.entryId();
                }
            }

            if (usedRedisScope && !pageHasMore && redisHintMaxSeq < maxWatermark) {
                usedRedisScope = false;
                pgBackfills.incrementAndGet();
                continue;
            }
            if (!pageHasMore) {
                hasMoreInQueue = false;
                break;
            }
            hasMoreInQueue = true;
        }

        // Check whether there are still unexamined tail candidates after exhausting this claim's 64 budget
        if (hasMoreInQueue) {
            if (chainChecked + scanned >= MAX_ENTRIES_PER_CHAIN) {
                finishWorkWithFence(work, "INCOMPLETE", null, "CHAIN_CHECK_BUDGET_EXHAUSTED", scanned);
                return new WorkRunResult(work.workId(), "INCOMPLETE", null, scanned, "CHAIN_CHECK_BUDGET_EXHAUSTED", lastSolverEngine);
            }
            // §8.2: Normal keyset pagination continuation -> write READY + cursor + prefix_checkpoint WITHOUT incrementing attempt!
            boolean saved = checkpointCursorForNextClaim(work, curPrio, curSeq, curId, checkedPrefix, scanned);
            if (!saved) {
                return new WorkRunResult(work.workId(), "FENCE_REJECTED", null, scanned, "stale fence on cursor checkpoint", lastSolverEngine);
            }
            return new WorkRunResult(work.workId(), "READY_NEXT_PAGE", null, scanned, "PAGINATE_NEXT_CLAIM", lastSolverEngine);
        }

        finishWorkWithFence(work, "COMPLETED", null, "NO_MATCHING_ENTRY", scanned);
        return new WorkRunResult(work.workId(), "COMPLETED", null, scanned, "NO_MATCHING_ENTRY", lastSolverEngine);
    }

    private List<CandidateEntryRow> fetchCandidatePage(
        UUID tenantId, long maxWatermark, Integer curPrio, Long curSeq, UUID curId,
        LocalDate safeMinDate, LocalDate safeMaxDate, int limit
    ) {
        var sql = new StringBuilder("""
            SELECT e.id, e.patient_id, e.authorizing_principal_id, e.order_id, e.order_revision,
                   e.constraints::text, e.notice_seconds, e.allow_substitution, e.authorized_priority,
                   e.queue_seq, e.version, e.mode, e.source_appointment_id, e.source_appointment_version,
                   e.improvement_mode
            FROM waitlist_entry e
            WHERE e.tenant_id = ? AND e.state = 'WAITING' AND e.queue_seq <= ?
            """);
        var args = new ArrayList<Object>();
        args.add(tenantId);
        args.add(maxWatermark);
        if (curPrio != null && curSeq != null && curId != null) {
            sql.append("""
                  AND (e.authorized_priority < ?
                    OR (e.authorized_priority = ? AND (e.queue_seq > ? OR (e.queue_seq = ? AND e.id::text > ?))))
                """);
            args.add(curPrio);
            args.add(curPrio);
            args.add(curSeq);
            args.add(curSeq);
            args.add(curId.toString());
        }
        if (safeMinDate != null && safeMaxDate != null) {
            sql.append("""
                  AND EXISTS (
                    SELECT 1 FROM waitlist_entry_item wi
                    WHERE wi.tenant_id = e.tenant_id AND wi.entry_id = e.id
                      AND wi.earliest_date <= ? AND wi.latest_date >= ?
                  )
                """);
            args.add(safeMaxDate);
            args.add(safeMinDate);
        }
        sql.append(" ORDER BY e.authorized_priority DESC, e.queue_seq ASC, e.id::text ASC LIMIT ? ");
        args.add(limit);

        return readJdbc.query(sql.toString(), (rs, n) -> new CandidateEntryRow(
            rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
            rs.getObject(4, UUID.class), rs.getLong(5), rs.getString(6), rs.getInt(7),
            rs.getBoolean(8), rs.getInt(9), rs.getLong(10), rs.getLong(11),
            rs.getString(12), rs.getObject(13, UUID.class),
            rs.getObject(14) == null ? null : rs.getLong(14),
            rs.getString(15)), args.toArray());
    }

    /** §8.1 #3 & §8.2: Re-verifies inside lock that NO earlier WAITING candidate revived or mutated since snapshot. */
    private static void verifyQueuePrefixInTx(
        JdbcTemplate jdbc, UUID tenantId, long maxWatermark, CandidateEntryRow target,
        List<PrefixCheck> checkedPrefix, LocalDate safeMinDate, LocalDate safeMaxDate
    ) {
        var sql = new StringBuilder("""
            SELECT e.id, e.version, e.queue_seq, e.authorized_priority
            FROM waitlist_entry e
            WHERE e.tenant_id = ? AND e.state = 'WAITING' AND e.queue_seq <= ?
              AND (e.authorized_priority > ?
                OR (e.authorized_priority = ? AND (e.queue_seq < ? OR (e.queue_seq = ? AND e.id::text < ?))))
            """);
        var args = new ArrayList<Object>();
        args.add(tenantId);
        args.add(maxWatermark);
        args.add(target.authorizedPriority());
        args.add(target.authorizedPriority());
        args.add(target.queueSeq());
        args.add(target.queueSeq());
        args.add(target.entryId().toString());
        if (safeMinDate != null && safeMaxDate != null) {
            sql.append("""
                  AND EXISTS (
                    SELECT 1 FROM waitlist_entry_item wi
                    WHERE wi.tenant_id = e.tenant_id AND wi.entry_id = e.id
                      AND wi.earliest_date <= ? AND wi.latest_date >= ?
                  )
                """);
            args.add(safeMaxDate);
            args.add(safeMinDate);
        }
        sql.append(" ORDER BY e.authorized_priority DESC, e.queue_seq ASC, e.id::text ASC LIMIT 260");

        var currentEarlier = jdbc.query(sql.toString(), (rs, n) -> new PrefixCheck(
            rs.getObject(1, UUID.class), rs.getLong(2), rs.getLong(3), rs.getInt(4)), args.toArray());

        var checkedMap = new HashMap<UUID, PrefixCheck>(checkedPrefix.size() * 2);
        for (PrefixCheck pc : checkedPrefix) checkedMap.put(pc.entryId(), pc);

        for (PrefixCheck cur : currentEarlier) {
            PrefixCheck prev = checkedMap.get(cur.entryId());
            if (prev == null || prev.version() != cur.version() || prev.queueSeq() != cur.queueSeq()
                || prev.priority() != cur.priority()) {
                throw new HoldException(ErrorCode.STALE, "PREFIX_CHANGED: earlier waiting entry " + cur.entryId() + " revived or mutated");
            }
            if (prev.basis() == null) {
                throw new HoldException(ErrorCode.STALE, "PREFIX_CHANGED: legacy checkpoint missing elimination basis for " + cur.entryId());
            }
            if ("AUTHORITY_SNAPSHOT".equals(prev.basis().kind())) {
                verifyEliminationBasisInTx(jdbc, tenantId, cur.entryId(), prev.basis());
            }
        }
    }

    /** Re-verifies every stock/quota/occupancy/usage/rule version in an eliminated earlier entry's basis inside lock. */
    private static void verifyEliminationBasisInTx(JdbcTemplate jdbc, UUID tenantId, UUID entryId, EliminationBasis basis) {
        for (var e : basis.stockVersions().entrySet()) {
            Long live = jdbc.query(
                "SELECT version FROM stock_balance WHERE tenant_id = ? AND consumable_id = ?",
                rs -> rs.next() ? rs.getLong(1) : 0L, tenantId, e.getKey());
            if (!Objects.equals(live, e.getValue())) {
                throw new HoldException(ErrorCode.STALE, "PREFIX_CHANGED: stock_balance changed for eliminated entry " + entryId);
            }
        }
        for (var e : basis.quotaVersions().entrySet()) {
            Long live = jdbc.query(
                "SELECT version FROM quota_balance WHERE tenant_id = ? AND bucket_id = ?",
                rs -> rs.next() ? rs.getLong(1) : 0L, tenantId, e.getKey());
            if (!Objects.equals(live, e.getValue())) {
                throw new HoldException(ErrorCode.STALE, "PREFIX_CHANGED: quota_balance changed for eliminated entry " + entryId);
            }
        }
        for (var e : basis.occupancyDayVersions().entrySet()) {
            String[] p = e.getKey().split(":");
            if (p.length != 3) continue;
            Long live = jdbc.query(
                "SELECT version FROM occupancy_day_version WHERE tenant_id = ? AND subject_kind = ? AND subject_id = ? AND utc_day = ?",
                rs -> rs.next() ? rs.getLong(1) : 0L, tenantId, p[0], UUID.fromString(p[1]), LocalDate.parse(p[2]));
            if (!Objects.equals(live, e.getValue())) {
                throw new HoldException(ErrorCode.STALE, "PREFIX_CHANGED: occupancy_day_version changed for eliminated entry " + entryId);
            }
        }
        for (var e : basis.usageSubjectVersions().entrySet()) {
            String[] p = e.getKey().split(":");
            if (p.length != 2) continue;
            Long live = jdbc.query(
                "SELECT version FROM usage_subject_version WHERE tenant_id = ? AND subject_kind = ? AND subject_id = ?",
                rs -> rs.next() ? rs.getLong(1) : 0L, tenantId, p[0], UUID.fromString(p[1]));
            if (!Objects.equals(live, e.getValue())) {
                throw new HoldException(ErrorCode.STALE, "PREFIX_CHANGED: usage_subject_version changed for eliminated entry " + entryId);
            }
        }
        for (var e : basis.ruleSourceVersions().entrySet()) {
            Long live = jdbc.query(
                "SELECT COALESCE(MAX(source_version), 0) FROM exam_rule_snapshot WHERE tenant_id = ? AND exam_item_id = ?",
                rs -> rs.next() ? rs.getLong(1) : 0L, tenantId, e.getKey());
            if (!Objects.equals(live, e.getValue())) {
                throw new HoldException(ErrorCode.STALE, "PREFIX_CHANGED: exam_rule_snapshot changed for eliminated entry " + entryId);
            }
        }
    }

    private UUID commitChangeOfferWrapperInShortTx(
        ClaimedWork work, CandidateEntryRow cand, List<PrefixCheck> checkedPrefix,
        long maxWatermark, LocalDate safeMinDate, LocalDate safeMaxDate,
        WaitlistChangeSupport.FrozenChangeBaseline baseline,
        OrderCandidateFacade.SolveFacadeResult solveRes, OrderCandidateFacade.VerifiedCandidate bestPlan,
        UUID offerId, UUID changeId, Instant offerExpiresAt, Instant planExpiresAt,
        int scannedSoFar, String constraintsJson, WaitlistFaultHook hook
    ) {
        return identity.withAuthorizedWaitlistPrincipalTransaction(
            work.tenantId(), cand.authorizingPrincipalId(), cand.patientId(), ctx -> {
                var jdbc = ctx.jdbc();
                var self = ctx.identity();

                var workRows = jdbc.query("""
                    SELECT state, fence, lease_until > clock_timestamp() AS lease_live
                    FROM waitlist_work WHERE tenant_id=? AND id=? FOR UPDATE
                    """, (rs, n) -> new Object[]{rs.getString(1), rs.getLong(2), rs.getBoolean(3)},
                    work.tenantId(), work.workId());
                if (workRows.isEmpty() || !"RUNNING".equals(workRows.getFirst()[0])
                    || ((Long) workRows.getFirst()[1]) != work.fence()
                    || !((Boolean) workRows.getFirst()[2])) {
                    throw new HoldException(ErrorCode.STALE, "stale fence or expired lease on waitlist_work");
                }

                // Lock chain & verify budgets
                var chRows = jdbc.query("SELECT successful_reschedules, total_offers_created FROM waitlist_chain WHERE tenant_id=? AND chain_id=? FOR UPDATE",
                    (rs, n) -> new int[]{rs.getInt(1), rs.getInt(2)}, work.tenantId(), work.chainId());
                if (chRows.isEmpty() || chRows.getFirst()[0] >= 5 || chRows.getFirst()[1] >= MAX_OFFERS_PER_CHAIN) {
                    throw new HoldException(ErrorCode.CONFLICT, "chain budget cap reached");
                }

                // §8.1 #3: Verify queue prefix inside lock before committing offer!
                verifyQueuePrefixInTx(jdbc, work.tenantId(), maxWatermark, cand, checkedPrefix, safeMinDate, safeMaxDate);

                // Lock entry & verify still WAITING with expected version
                var eRows = jdbc.query("SELECT state, version FROM waitlist_entry WHERE tenant_id=? AND id=? FOR UPDATE",
                    (rs, n) -> new Object[]{rs.getString(1), rs.getLong(2)}, work.tenantId(), cand.entryId());
                if (eRows.isEmpty() || !"WAITING".equals(eRows.getFirst()[0]) || ((Long) eRows.getFirst()[1]) != cand.version()) {
                    throw new HoldException(ErrorCode.STALE, "waitlist entry state/version changed");
                }

                return WaitlistChangeSupport.commitChangeOfferInShortTx(
                    jdbc, outbox, timer, work.tenantId(), work.workId(), work.fence(), work.chainId(),
                    cand.entryId(), cand.version(), self.principalId(), self.patientId(),
                    baseline, solveRes, bestPlan, offerId, changeId, offerExpiresAt, planExpiresAt,
                    scannedSoFar, constraintsJson, hook);
            });
    }

    private UUID commitOfferInShortTx(
        ClaimedWork work, CandidateEntryRow cand, List<PrefixCheck> checkedPrefix,
        long maxWatermark, LocalDate safeMinDate, LocalDate safeMaxDate,
        TrustedCandidatePlan trusted,
        UUID offerId, UUID groupId, Instant offerExpiresAt, int scannedSoFar,
        String constraintsJson, WaitlistFaultHook hook
    ) {
        return identity.withAuthorizedWaitlistPrincipalTransaction(
            work.tenantId(), cand.authorizingPrincipalId(), cand.patientId(), ctx -> {
                var jdbc = ctx.jdbc();
                var self = ctx.identity();

                // 1. Verify work fence & LIVE DB lease BEFORE writing anything!
                var workRows = jdbc.query("""
                    SELECT state, fence, lease_until > clock_timestamp() AS lease_live
                    FROM waitlist_work WHERE tenant_id=? AND id=? FOR UPDATE
                    """, (rs, n) -> new Object[]{rs.getString(1), rs.getLong(2), rs.getBoolean(3)},
                    work.tenantId(), work.workId());
                if (workRows.isEmpty() || !"RUNNING".equals(workRows.getFirst()[0])
                    || ((Long) workRows.getFirst()[1]) != work.fence()
                    || !((Boolean) workRows.getFirst()[2])) {
                    throw new HoldException(ErrorCode.STALE, "stale fence or expired lease on waitlist_work");
                }
                Instant now = dbClock(jdbc);
                var nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

                // 2. Lock chain & verify budget
                var chRows = jdbc.query("SELECT total_offers_created FROM waitlist_chain WHERE tenant_id=? AND chain_id=? FOR UPDATE",
                    (rs, n) -> rs.getInt(1), work.tenantId(), work.chainId());
                if (chRows.isEmpty() || chRows.getFirst() >= MAX_OFFERS_PER_CHAIN) {
                    throw new HoldException(ErrorCode.CONFLICT, "chain offer cap reached");
                }

                // 2b. §8.1 #3: Verify queue prefix inside lock!
                verifyQueuePrefixInTx(jdbc, work.tenantId(), maxWatermark, cand, checkedPrefix, safeMinDate, safeMaxDate);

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
                        plan_id, plan_digest, hold_id, created_at, expires_at, state, version, offer_mode
                    ) VALUES (?,?,?,?,?,?,?,?,?,?,?,'PENDING',1,'NEW')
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

                // 7. §8.1 #3 FIX: Conditionally complete work using LIVE clock_timestamp() lease check!
                int workUpd = jdbc.update("""
                    UPDATE waitlist_work
                    SET state = 'COMPLETED', result_offer_id = ?, stop_reason = 'OFFER_CREATED', updated_at = clock_timestamp()
                    WHERE tenant_id = ? AND id = ? AND state = 'RUNNING' AND fence = ? AND lease_until > clock_timestamp()
                    """, offerId, work.tenantId(), work.workId(), work.fence());
                if (workUpd != 1) {
                    throw new HoldException(ErrorCode.STALE, "fence lost or lease expired before completing waitlist_work");
                }
                hook.onStage(WaitlistFaultPoint.MATCH_AFTER_WORK_COMPLETE);

                outbox.append(work.tenantId().toString(),
                    HoldEventEnvelope.waitlistOfferCreatedEventId(work.tenantId(), offerId),
                    HoldEventEnvelope.waitlistOfferCreated(work.tenantId(), offerId, cand.entryId(),
                        work.chainId(), hold.holdId(), hold.expiresAt()));

                return offerId;
            });
    }

    private boolean checkpointCursorForNextClaim(
        ClaimedWork work, Integer curPrio, Long curSeq, UUID curId, List<PrefixCheck> checkedPrefix, int scanned
    ) {
        String cpJson = serializePrefixCheckpoint(checkedPrefix);
        Integer upd = identity.withSystemTenantTransaction(work.tenantId(), jdbc -> {
            int n = jdbc.update("""
                UPDATE waitlist_work
                SET state = 'READY',
                    cursor_priority = ?, cursor_seq = ?, cursor_entry_id = ?,
                    prefix_checkpoint = ?::jsonb,
                    next_at = clock_timestamp(), lease_until = NULL,
                    stop_reason = 'PAGINATED_NEXT_CLAIM', updated_at = clock_timestamp()
                WHERE tenant_id = ? AND id = ? AND state = 'RUNNING' AND fence = ? AND lease_until > clock_timestamp()
                """, curPrio, curSeq, curId, cpJson, work.tenantId(), work.workId(), work.fence());
            if (n == 1 && scanned > 0) {
                jdbc.update("UPDATE waitlist_chain SET total_entries_checked = total_entries_checked + ? WHERE tenant_id=? AND chain_id=?",
                    scanned, work.tenantId(), work.chainId());
            }
            return n;
        });
        return upd != null && upd == 1;
    }

    private static String serializePrefixCheckpoint(List<PrefixCheck> list) {
        var arr = new ArrayList<Map<String, Object>>(list.size());
        for (PrefixCheck pc : list) {
            var item = new LinkedHashMap<String, Object>();
            item.put("id", pc.entryId().toString());
            item.put("ver", pc.version());
            item.put("seq", pc.queueSeq());
            item.put("prio", pc.priority());
            if (pc.basis() != null) {
                var b = new LinkedHashMap<String, Object>();
                b.put("kind", pc.basis().kind());
                if ("AUTHORITY_SNAPSHOT".equals(pc.basis().kind())) {
                    var sm = new LinkedHashMap<String, Long>();
                    pc.basis().stockVersions().forEach((k, v) -> sm.put(k.toString(), v));
                    var qm = new LinkedHashMap<String, Long>();
                    pc.basis().quotaVersions().forEach((k, v) -> qm.put(k.toString(), v));
                    var rm = new LinkedHashMap<String, Long>();
                    pc.basis().ruleSourceVersions().forEach((k, v) -> rm.put(k.toString(), v));
                    b.put("stock", sm);
                    b.put("quota", qm);
                    b.put("occ", pc.basis().occupancyDayVersions());
                    b.put("usage", pc.basis().usageSubjectVersions());
                    b.put("rules", rm);
                }
                item.put("basis", b);
            }
            arr.add(item);
        }
        return toJson(Map.of("checked", arr));
    }

    private static List<PrefixCheck> parsePrefixCheckpoint(String json) {
        if (json == null || json.isBlank() || "null".equals(json)) return List.of();
        try {
            JsonNode root = MAPPER.readTree(json);
            var out = new ArrayList<PrefixCheck>();
            for (JsonNode n : root.path("checked")) {
                EliminationBasis basis = null; // legacy checkpoint without basis -> triggers bounded head re-verify
                JsonNode bn = n.get("basis");
                if (bn != null && bn.isObject()) {
                    String kind = bn.path("kind").asText("STATIC");
                    if ("AUTHORITY_SNAPSHOT".equals(kind)) {
                        var sm = new LinkedHashMap<UUID, Long>();
                        bn.path("stock").fields().forEachRemaining(f -> sm.put(UUID.fromString(f.getKey()), f.getValue().asLong()));
                        var qm = new LinkedHashMap<UUID, Long>();
                        bn.path("quota").fields().forEachRemaining(f -> qm.put(UUID.fromString(f.getKey()), f.getValue().asLong()));
                        var om = new LinkedHashMap<String, Long>();
                        bn.path("occ").fields().forEachRemaining(f -> om.put(f.getKey(), f.getValue().asLong()));
                        var um = new LinkedHashMap<String, Long>();
                        bn.path("usage").fields().forEachRemaining(f -> um.put(f.getKey(), f.getValue().asLong()));
                        var rm = new LinkedHashMap<UUID, Long>();
                        bn.path("rules").fields().forEachRemaining(f -> rm.put(UUID.fromString(f.getKey()), f.getValue().asLong()));
                        basis = new EliminationBasis(kind, Map.copyOf(sm), Map.copyOf(qm), Map.copyOf(om), Map.copyOf(um), Map.copyOf(rm));
                    } else {
                        basis = EliminationBasis.STATIC;
                    }
                }
                out.add(new PrefixCheck(
                    UUID.fromString(n.path("id").asText()),
                    n.path("ver").asLong(),
                    n.path("seq").asLong(),
                    n.path("prio").asInt(),
                    basis));
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    private WorkRunResult backoffOrIncomplete(
        ClaimedWork work, Integer curPrio, Long curSeq, UUID curId, int scanned, String reason, String solverEngine
    ) {
        int nextAttempt = work.attempt() + 1;
        if (nextAttempt > MAX_WORK_ATTEMPTS) {
            finishWorkWithFence(work, "INCOMPLETE", null, reason, scanned);
            return new WorkRunResult(work.workId(), "INCOMPLETE", null, scanned, reason, solverEngine);
        }
        long delaySec = nextAttempt == 1 ? 1L : (nextAttempt == 2 ? 5L : 30L);
        Integer upd = identity.withSystemTenantTransaction(work.tenantId(), jdbc -> {
            int n = jdbc.update("""
                UPDATE waitlist_work
                SET state = 'READY', attempt = ?,
                    cursor_priority = ?, cursor_seq = ?, cursor_entry_id = ?,
                    prefix_checkpoint = CASE WHEN ? THEN NULL ELSE prefix_checkpoint END,
                    next_at = clock_timestamp() + (? * interval '1 second'),
                    lease_until = NULL, stop_reason = ?, updated_at = clock_timestamp()
                WHERE tenant_id = ? AND id = ? AND state = 'RUNNING' AND fence = ? AND lease_until > clock_timestamp()
                """, nextAttempt, curPrio, curSeq, curId, curId == null, delaySec, reason,
                work.tenantId(), work.workId(), work.fence());
            if (n == 1 && scanned > 0) {
                jdbc.update("UPDATE waitlist_chain SET total_entries_checked = total_entries_checked + ? WHERE tenant_id=? AND chain_id=?",
                    scanned, work.tenantId(), work.chainId());
            }
            return n;
        });
        if (upd == null || upd != 1) {
            return new WorkRunResult(work.workId(), "FENCE_REJECTED", null, scanned, "stale fence on backoff", solverEngine);
        }
        return new WorkRunResult(work.workId(), "READY_RETRY", null, scanned, reason, solverEngine);
    }

    private void finishWorkWithFence(ClaimedWork work, String finalState, UUID offerId, String stopReason, int scanned) {
        identity.withSystemTenantTransaction(work.tenantId(), jdbc -> {
            int upd = jdbc.update("""
                UPDATE waitlist_work
                SET state = ?, result_offer_id = ?, stop_reason = ?, lease_until = NULL, updated_at = clock_timestamp()
                WHERE tenant_id = ? AND id = ? AND state = 'RUNNING' AND fence = ? AND lease_until > clock_timestamp()
                """, finalState, offerId, stopReason, work.tenantId(), work.workId(), work.fence());
            if (upd == 1 && scanned > 0) {
                jdbc.update("UPDATE waitlist_chain SET total_entries_checked = total_entries_checked + ? WHERE tenant_id=? AND chain_id=?",
                    scanned, work.tenantId(), work.chainId());
            }
            return upd;
        });
    }

    private void enqueueAcceptRemainderInTx(
        JdbcTemplate jdbc, UUID tenantId, UUID chainId, UUID prevWorkId, UUID offerId,
        long offerTerminalVer, UUID holdId, long acceptedQueueSeq, OffsetDateTime nowOdt
    ) {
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

        WaitlistChangeSupport.enqueueContinuationInTx(jdbc, tenantId, chainId, prevWorkId, offerId, offerTerminalVer,
            true, acceptedQueueSeq, usedUnits, Map.of(), usedQtys, Map.of(), nowOdt);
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

    /** §8.1 #3 & §8.2 FIX: All worker mutations execute inside tenant root lock with LIVE lease & fence check! */
    private boolean recordEntryNoMatchWithFence(ClaimedWork work, UUID entryId, String reason) {
        Integer ok = identity.withSystemTenantTransaction(work.tenantId(), jdbc -> {
            int live = jdbc.update("""
                UPDATE waitlist_work SET updated_at = clock_timestamp()
                WHERE tenant_id = ? AND id = ? AND state = 'RUNNING' AND fence = ? AND lease_until > clock_timestamp()
                """, work.tenantId(), work.workId(), work.fence());
            if (live != 1) return 0;
            jdbc.update("""
                UPDATE waitlist_entry SET last_match_reason = ?, last_checked_at = clock_timestamp()
                WHERE tenant_id = ? AND id = ? AND state = 'WAITING'
                """, reason, work.tenantId(), entryId);
            return 1;
        });
        return ok != null && ok == 1;
    }

    private boolean invalidateEntryWithFence(ClaimedWork work, UUID entryId, String reason) {
        Integer ok = identity.withSystemTenantTransaction(work.tenantId(), jdbc -> {
            int live = jdbc.update("""
                UPDATE waitlist_work SET updated_at = clock_timestamp()
                WHERE tenant_id = ? AND id = ? AND state = 'RUNNING' AND fence = ? AND lease_until > clock_timestamp()
                """, work.tenantId(), work.workId(), work.fence());
            if (live != 1) return 0;
            jdbc.update("""
                UPDATE waitlist_entry
                SET state = 'INVALID', version = version + 1, invalid_reason = ?,
                    last_match_reason = ?, last_checked_at = clock_timestamp(), terminal_at = clock_timestamp()
                WHERE tenant_id = ? AND id = ? AND state = 'WAITING'
                """, reason, reason, work.tenantId(), entryId);
            return 1;
        });
        return ok != null && ok == 1;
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
        String offerMode = rs.getString("offer_mode");
        UUID planOrChangeId = "CHANGE".equals(offerMode) ? rs.getObject("change_id", UUID.class) : rs.getObject("plan_id", UUID.class);
        String offerDigest = rs.getString("offer_digest");
        List<OfferTaskSlot> tasks = "CHANGE".equals(offerMode)
            ? parseChangeOfferTaskSlots(rs.getString(20))
            : parseOfferTaskSlots(rs.getString(16));
        return new OfferDetail(
            rs.getObject("id", UUID.class),
            rs.getObject("entry_id", UUID.class),
            rs.getLong("entry_version"),
            rs.getObject("chain_id", UUID.class),
            planOrChangeId,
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
            tasks,
            offerMode,
            offerDigest);
    }

    private static List<OfferTaskSlot> parseChangeOfferTaskSlots(String newSnapshotJson) {
        if (newSnapshotJson == null || newSnapshotJson.isBlank()) return List.of();
        try {
            PersistedSnapshot snap = MAPPER.readValue(newSnapshotJson, PersistedSnapshot.class);
            var out = new ArrayList<OfferTaskSlot>();
            for (var t : snap.tasks()) {
                var units = t.units().stream().map(AppointmentChangeService.PersistedUnit::unitId).toList();
                out.add(new OfferTaskSlot(t.itemId(),
                    CanonicalHoldPlan.fromEpochMicros(t.serviceStartMicros()),
                    CanonicalHoldPlan.fromEpochMicros(t.serviceEndMicros()),
                    "UTC", units));
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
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

    private static String serializeItemConditions(
        List<ItemCondition> conds, int noticeSeconds, boolean allowSub,
        ImprovementMode impMode,
        Map<UUID, List<TimeInterval>> preferredWindows,
        Map<UUID, Set<UUID>> preferredEquipmentIds,
        Map<UUID, Set<UUID>> preferredStaffIds
    ) {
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
        if (impMode != null && impMode != ImprovementMode.NONE) {
            root.put("improvementMode", impMode.name());
        }
        if (preferredWindows != null && !preferredWindows.isEmpty()) {
            var pwMap = new TreeMap<String, Object>();
            preferredWindows.forEach((k, v) -> pwMap.put(k.toString(),
                v.stream().map(w -> Map.of("start", w.start().toString(), "end", w.end().toString())).toList()));
            root.put("preferredWindows", pwMap);
        }
        if (preferredEquipmentIds != null && !preferredEquipmentIds.isEmpty()) {
            var peMap = new TreeMap<String, Object>();
            preferredEquipmentIds.forEach((k, v) -> peMap.put(k.toString(), v.stream().map(UUID::toString).sorted().toList()));
            root.put("preferredEquipmentIds", peMap);
        }
        if (preferredStaffIds != null && !preferredStaffIds.isEmpty()) {
            var psMap = new TreeMap<String, Object>();
            preferredStaffIds.forEach((k, v) -> psMap.put(k.toString(), v.stream().map(UUID::toString).sorted().toList()));
            root.put("preferredStaffIds", psMap);
        }
        root.put("items", list);
        return toJson(root);
    }

    private record ParsedPrefs(
        Map<UUID, List<TimeInterval>> preferredWindows,
        Map<UUID, Set<UUID>> preferredEquipmentIds,
        Map<UUID, Set<UUID>> preferredStaffIds
    ) {}

    private static ParsedPrefs parsePreferencesFromJson(String json) {
        var pw = new LinkedHashMap<UUID, List<TimeInterval>>();
        var pe = new LinkedHashMap<UUID, Set<UUID>>();
        var ps = new LinkedHashMap<UUID, Set<UUID>>();
        try {
            JsonNode root = MAPPER.readTree(json);
            if (root.has("preferredWindows") && root.get("preferredWindows").isObject()) {
                var it = root.get("preferredWindows").fields();
                while (it.hasNext()) {
                    var e = it.next();
                    var wins = new ArrayList<TimeInterval>();
                    for (JsonNode w : e.getValue()) {
                        wins.add(new TimeInterval(Instant.parse(w.path("start").asText()), Instant.parse(w.path("end").asText())));
                    }
                    pw.put(UUID.fromString(e.getKey()), wins);
                }
            }
            if (root.has("preferredEquipmentIds") && root.get("preferredEquipmentIds").isObject()) {
                var it = root.get("preferredEquipmentIds").fields();
                while (it.hasNext()) {
                    var e = it.next();
                    var set = new LinkedHashSet<UUID>();
                    for (JsonNode u : e.getValue()) set.add(UUID.fromString(u.asText()));
                    pe.put(UUID.fromString(e.getKey()), set);
                }
            }
            if (root.has("preferredStaffIds") && root.get("preferredStaffIds").isObject()) {
                var it = root.get("preferredStaffIds").fields();
                while (it.hasNext()) {
                    var e = it.next();
                    var set = new LinkedHashSet<UUID>();
                    for (JsonNode u : e.getValue()) set.add(UUID.fromString(u.asText()));
                    ps.put(UUID.fromString(e.getKey()), set);
                }
            }
        } catch (Exception ignored) {}
        return new ParsedPrefs(pw, pe, ps);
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
        return com.medslot.infrastructure.booking.PatientConstraintCodec.serializeV2(c);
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
        long queueSeq, long version, String mode, UUID sourceAppointmentId, Long sourceAppointmentVersion,
        String improvementMode
    ) {}
}
