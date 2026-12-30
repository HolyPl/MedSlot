package com.medslot.infrastructure.booking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.domain.fulfillment.FulfillmentTimeModel;
import com.medslot.domain.fulfillment.FulfillmentTimeModel.SubjectBound;
import com.medslot.domain.fulfillment.FulfillmentTimeModel.SubjectExtension;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Buffer-aware, bounded, restart-resumable delay-impact detector (D-M06-01 §4 & §5, hardened in D-M07-01 §1):
 * - Computes per-subject extensions {@code [Uj, P + cj)} strictly separating cleanup {@code cj} from fixed buffer {@code bj}.
 * - Strict frozen rule snapshot parsing: valid legacy missing {@code buffer_seconds} defaults to 0, while corrupted JSON
 *   or missing mandatory {@code offsets}/{@code after_seconds} raises explicit {@link RuleSnapshotCorruptedException} (UNKNOWN).
 * - Multi-source AT_RISK idempotency: derives deterministic summary from active {@code exam_task_delay_impact} rows so
 *   alternating A/B/A/B scans never bump {@code exam_task.version}.
 * - Single fenced root transaction per page in {@link #runBoundedScanRound}: impact writes, summary, outbox, and conditional
 *   {@code exam_task_delay_scan} fence/lease advance commit or roll back atomically together.
 */
public final class DelayImpactDetector {
    public static final int MAX_SOURCES_PER_ROUND = 32;
    public static final int DEFAULT_SCAN_PAGE_SIZE = 64;
    public static final int MAX_PAGES_PER_SOURCE_ROUND = 4;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Raised when a frozen {@code exam_rule_snapshot} is missing or structurally corrupted (UNKNOWN, never 0-cleanup). */
    public static final class RuleSnapshotCorruptedException extends RuntimeException {
        public RuleSnapshotCorruptedException(String message) { super(message); }
        public RuleSnapshotCorruptedException(String message, Throwable cause) { super(message, cause); }
    }

    /** Internal rollback signal when a background scan worker loses its fence or lease mid-page. */
    private static final class StaleFenceRollbackException extends RuntimeException {
        StaleFenceRollbackException(String message) { super(message); }
    }

    /** Parsed frozen rule timing (cleanup tails {@code cj} only; never mixes {@code buffer_seconds}). */
    public record FrozenRuleTiming(int serviceDurationSeconds, int patientAfter, int equipmentAfter, int staffAfter, int roomAfter) {}

    /** Optional test hook invoked inside the fenced page transaction immediately before the conditional scan advance. */
    @FunctionalInterface
    public interface PageFenceHook {
        void beforeConditionalAdvance(UUID tenantId, UUID sourceTaskId, long fence, int pageIndex);
    }

    /** Optional hook invoked when an overrun exceeds buffer and impacts downstream tasks (Module 7 auto-overrun bridge). */
    @FunctionalInterface
    public interface OverrunIncidentHook {
        void onOverrunDetectedInTx(JdbcTemplate jdbc, UUID tenantId, UUID sourceTaskId, long sourceTaskVersion,
                                   Instant cutoff, int impactedCount);
    }

    /** Source-bound keyset cursor (r4 §9.6.1 D / D-M03-02 §2 / D-M06-01 §5). */
    public record PageCursor(
        UUID sourceTaskId,
        long sourceTaskVersion,
        Instant detectionCutoff,
        Instant plannedEnd,
        UUID taskId
    ) {}

    public record DetectionPage(
        UUID sourceTaskId,
        long sourceTaskVersion,
        Instant detectionCutoff,
        boolean sourceOverrun,
        List<UUID> markedTaskIds,
        boolean hasMore,
        PageCursor nextCursor
    ) {}

    public record ScanRoundSummary(
        int sourcesClaimed,
        int pagesScanned,
        int impactsMarked,
        int sourcesCompleted,
        int sourcesPausedForNextRound
    ) {}

    private final JdbcTemplate readJdbc;
    private final IdentityService identity;
    private final TransactionalOutbox outbox;
    private volatile OverrunIncidentHook overrunIncidentHook;

    public DelayImpactDetector(DataSource dataSource, IdentityService identity) {
        this(dataSource, identity, new TransactionalOutbox(dataSource));
    }

    public DelayImpactDetector(DataSource dataSource, IdentityService identity, TransactionalOutbox outbox) {
        Objects.requireNonNull(dataSource);
        this.readJdbc = new JdbcTemplate(dataSource);
        this.identity = Objects.requireNonNull(identity);
        this.outbox = outbox;
    }

    public void setOverrunIncidentHook(OverrunIncidentHook hook) {
        this.overrunIncidentHook = hook;
    }

    /**
     * Strictly parses frozen {@code exam_rule_snapshot} payload for cleanup tails {@code cj}.
     * Valid legacy snapshots missing {@code buffer_seconds} are accepted (0 buffer), whereas missing/malformed JSON
     * or missing/invalid {@code offsets} array or negative/non-integer {@code after_seconds} throws
     * {@link RuleSnapshotCorruptedException}.
     */
    public static FrozenRuleTiming parseFrozenRuleTiming(String payloadJson, int fallbackDurationSeconds) {
        if (payloadJson == null || payloadJson.isBlank()) {
            throw new RuleSnapshotCorruptedException("frozen exam_rule_snapshot payload is missing or blank");
        }
        try {
            JsonNode root = MAPPER.readTree(payloadJson);
            if (root == null || !root.isObject()) {
                throw new RuleSnapshotCorruptedException("frozen exam_rule_snapshot payload is not a JSON object");
            }
            int durSec = fallbackDurationSeconds;
            JsonNode examNode = root.get("exam");
            if (examNode != null && examNode.isObject() && examNode.has("service_duration_seconds")) {
                JsonNode fdNode = examNode.get("service_duration_seconds");
                if (!fdNode.canConvertToInt() || fdNode.asInt() <= 0) {
                    throw new RuleSnapshotCorruptedException("invalid exam.service_duration_seconds in rule snapshot");
                }
                durSec = fdNode.asInt();
            }
            JsonNode offsets = root.get("offsets");
            if (offsets == null || !offsets.isArray()) {
                throw new RuleSnapshotCorruptedException("missing or non-array offsets in frozen exam_rule_snapshot");
            }
            int patAfter = 0, eqAfter = 0, stAfter = 0, rmAfter = 0;
            for (JsonNode o : offsets) {
                if (!o.isObject() || !o.has("resource_kind") || !o.has("after_seconds")) {
                    throw new RuleSnapshotCorruptedException("malformed offset entry in frozen exam_rule_snapshot");
                }
                JsonNode afterNode = o.get("after_seconds");
                if (!afterNode.canConvertToInt() || afterNode.asInt() < 0) {
                    throw new RuleSnapshotCorruptedException("invalid after_seconds in frozen exam_rule_snapshot");
                }
                int a = afterNode.asInt();
                switch (o.get("resource_kind").asText()) {
                    case "PATIENT" -> patAfter = a;
                    case "EQUIPMENT" -> eqAfter = a;
                    case "STAFF" -> stAfter = a;
                    case "ROOM" -> rmAfter = a;
                    default -> throw new RuleSnapshotCorruptedException("unknown resource_kind in rule snapshot: " + o.get("resource_kind").asText());
                }
            }
            return new FrozenRuleTiming(durSec, patAfter, eqAfter, stAfter, rmAfter);
        } catch (RuleSnapshotCorruptedException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new RuleSnapshotCorruptedException("corrupted frozen exam_rule_snapshot JSON", ex);
        }
    }

    /**
     * Single-page buffer-aware detection & idempotent AT_RISK marking for one source task.
     */
    public DetectionPage detectAndMark(UUID tenantId, UUID sourceTaskId, Instant fixedCutoff,
                                       PageCursor cursor, int pageSize) {
        if (tenantId == null || sourceTaskId == null || pageSize < 1 || pageSize > 100) {
            throw new IllegalArgumentException("invalid delay detection parameters");
        }
        return identity.withSystemTenantTransaction(tenantId, jdbc ->
            detectAndMarkInTx(jdbc, tenantId, sourceTaskId, fixedCutoff, cursor, pageSize));
    }

    /**
     * Runs one bounded background scan round (D-M06-01 §5, hardened in D-M07-01 §1):
     * - Bounded ordered discovery of due IN_SERVICE tasks (capped at 4 * srcLimit).
     * - Claims up to 32 PENDING scan rows with short lease & fence.
     * - Executes each page's impact writes, deterministic summary, outbox, AND conditional fence/lease advance
     *   in ONE tenant-root transaction (full rollback on stale fence or expired lease).
     */
    public ScanRoundSummary runBoundedScanRound(Instant fixedCutoff) {
        return runBoundedScanRound(fixedCutoff, MAX_SOURCES_PER_ROUND, DEFAULT_SCAN_PAGE_SIZE, MAX_PAGES_PER_SOURCE_ROUND, null);
    }

    public ScanRoundSummary runBoundedScanRound(Instant fixedCutoff, int maxSources, int pageSize, int maxPagesPerSource) {
        return runBoundedScanRound(fixedCutoff, maxSources, pageSize, maxPagesPerSource, null);
    }

    public ScanRoundSummary runBoundedScanRound(
        Instant fixedCutoff, int maxSources, int pageSize, int maxPagesPerSource, PageFenceHook fenceHook
    ) {
        int srcLimit = Math.max(1, Math.min(MAX_SOURCES_PER_ROUND, maxSources));
        int pgLim = Math.max(1, Math.min(100, pageSize));
        int maxPgs = Math.max(1, Math.min(MAX_PAGES_PER_SOURCE_ROUND, maxPagesPerSource));

        Instant tau = fixedCutoff != null ? CanonicalHoldPlan.truncateToMicros(fixedCutoff)
            : CanonicalHoldPlan.truncateToMicros(readJdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
        var tauOdt = OffsetDateTime.ofInstant(tau, ZoneOffset.UTC);

        // 1. Bounded ordered discovery of due IN_SERVICE tasks (prevents unbounded global scan)
        int discoverLimit = Math.min(128, srcLimit * 4);
        readJdbc.update("""
            WITH due AS (
                SELECT t.tenant_id, t.id AS source_task_id, t.version AS source_task_version, h.service_end
                FROM exam_task t
                JOIN hold_item h ON (h.tenant_id, h.hold_id, h.item_id) = (t.tenant_id, t.hold_id, t.item_id)
                WHERE t.status = 'IN_SERVICE' AND t.started_at IS NOT NULL AND ? > h.service_end
                ORDER BY h.service_end ASC, t.tenant_id ASC, t.id ASC
                LIMIT ?
            )
            INSERT INTO exam_task_delay_scan(
                tenant_id, source_task_id, source_task_version, detection_cutoff, predicted_end,
                cursor_service_end, cursor_task_id, state, lease_until, fence, pages_scanned, updated_at
            )
            SELECT d.tenant_id, d.source_task_id, d.source_task_version, ?, ?, NULL, NULL, 'PENDING', NULL, 0, 0, clock_timestamp()
            FROM due d
            ON CONFLICT (tenant_id, source_task_id) DO UPDATE
            SET source_task_version = EXCLUDED.source_task_version,
                detection_cutoff = EXCLUDED.detection_cutoff,
                predicted_end = EXCLUDED.predicted_end,
                cursor_service_end = CASE
                    WHEN exam_task_delay_scan.source_task_version <> EXCLUDED.source_task_version
                      OR exam_task_delay_scan.state = 'COMPLETED'
                    THEN NULL ELSE exam_task_delay_scan.cursor_service_end END,
                cursor_task_id = CASE
                    WHEN exam_task_delay_scan.source_task_version <> EXCLUDED.source_task_version
                      OR exam_task_delay_scan.state = 'COMPLETED'
                    THEN NULL ELSE exam_task_delay_scan.cursor_task_id END,
                state = 'PENDING',
                updated_at = clock_timestamp()
            WHERE exam_task_delay_scan.state = 'COMPLETED'
               OR exam_task_delay_scan.source_task_version <> EXCLUDED.source_task_version
            """, tauOdt, discoverLimit, tauOdt, tauOdt);

        // 2. Claim up to srcLimit due PENDING sources with lease & fence
        record ClaimedScan(UUID tenantId, UUID sourceTaskId, long srcVer, Instant cutoff,
                           Instant curEnd, UUID curTaskId, long fence, int pagesSoFar) {}
        var claimed = readJdbc.query("""
            WITH pick AS (
                SELECT tenant_id, source_task_id
                FROM exam_task_delay_scan
                WHERE state = 'PENDING' AND (lease_until IS NULL OR lease_until <= clock_timestamp())
                ORDER BY updated_at ASC, tenant_id ASC, source_task_id ASC
                FOR UPDATE SKIP LOCKED
                LIMIT ?
            )
            UPDATE exam_task_delay_scan s
            SET lease_until = clock_timestamp() + interval '30 seconds',
                fence = s.fence + 1,
                updated_at = clock_timestamp()
            FROM pick p
            WHERE (s.tenant_id, s.source_task_id) = (p.tenant_id, p.source_task_id)
            RETURNING s.tenant_id, s.source_task_id, s.source_task_version, s.detection_cutoff,
                      s.cursor_service_end, s.cursor_task_id, s.fence, s.pages_scanned
            """, (rs, n) -> new ClaimedScan(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getLong(3),
                rs.getObject(4, OffsetDateTime.class).toInstant(),
                rs.getObject(5, OffsetDateTime.class) == null ? null : rs.getObject(5, OffsetDateTime.class).toInstant(),
                rs.getObject(6, UUID.class),
                rs.getLong(7),
                rs.getInt(8)),
            srcLimit);

        int totalPages = 0, totalMarked = 0, completed = 0, paused = 0;
        for (ClaimedScan c : claimed) {
            Instant effectiveCutoff = fixedCutoff != null ? tau : c.cutoff();
            Long liveVer = readJdbc.query(
                "SELECT version FROM exam_task WHERE tenant_id = ? AND id = ?",
                rs -> rs.next() ? rs.getLong(1) : null, c.tenantId(), c.sourceTaskId());
            if (liveVer == null) continue;

            PageCursor cursor = (c.curEnd() != null && c.curTaskId() != null && liveVer == c.srcVer() && effectiveCutoff.equals(c.cutoff()))
                ? new PageCursor(c.sourceTaskId(), liveVer, effectiveCutoff, c.curEnd(), c.curTaskId())
                : null;

            boolean hasMore = true;
            int pagesThisRound = 0;
            boolean fenceLost = false;
            while (hasMore && pagesThisRound < maxPgs) {
                final PageCursor pageCursor = cursor;
                final int pageIdx = pagesThisRound;
                final int pagesAfterThis = c.pagesSoFar() + pagesThisRound + 1;
                final boolean isLastPageBudget = (pagesThisRound + 1 >= maxPgs);
                try {
                    DetectionPage page = identity.withSystemTenantTransaction(c.tenantId(), jdbc -> {
                        DetectionPage p = detectAndMarkInTx(jdbc, c.tenantId(), c.sourceTaskId(), effectiveCutoff, pageCursor, pgLim);
                        if (fenceHook != null) {
                            fenceHook.beforeConditionalAdvance(c.tenantId(), c.sourceTaskId(), c.fence(), pageIdx);
                        }
                        boolean moreAfterPage = p.hasMore();
                        boolean releaseLease = !moreAfterPage || isLastPageBudget;
                        int updated = jdbc.update("""
                            UPDATE exam_task_delay_scan
                            SET source_task_version = ?,
                                detection_cutoff = ?,
                                cursor_service_end = ?,
                                cursor_task_id = ?,
                                state = ?,
                                lease_until = CASE WHEN ? THEN NULL ELSE clock_timestamp() + interval '30 seconds' END,
                                pages_scanned = ?,
                                updated_at = clock_timestamp()
                            WHERE tenant_id = ? AND source_task_id = ? AND fence = ?
                              AND lease_until > clock_timestamp()
                            """,
                            p.sourceTaskVersion(),
                            OffsetDateTime.ofInstant(effectiveCutoff, ZoneOffset.UTC),
                            moreAfterPage && p.nextCursor() != null ? OffsetDateTime.ofInstant(p.nextCursor().plannedEnd(), ZoneOffset.UTC) : null,
                            moreAfterPage && p.nextCursor() != null ? p.nextCursor().taskId() : null,
                            moreAfterPage ? "PENDING" : "COMPLETED",
                            releaseLease,
                            pagesAfterThis,
                            c.tenantId(), c.sourceTaskId(), c.fence());
                        if (updated != 1) {
                            throw new StaleFenceRollbackException("delay scan fence/lease lost for source " + c.sourceTaskId());
                        }
                        return p;
                    });
                    pagesThisRound++;
                    totalPages++;
                    totalMarked += page.markedTaskIds().size();
                    hasMore = page.hasMore();
                    cursor = page.nextCursor();
                } catch (StaleFenceRollbackException stale) {
                    fenceLost = true;
                    break;
                }
            }
            if (!fenceLost) {
                if (hasMore) paused++; else completed++;
            }
        }
        return new ScanRoundSummary(claimed.size(), totalPages, totalMarked, completed, paused);
    }

    private DetectionPage detectAndMarkInTx(
        JdbcTemplate jdbc, UUID tenantId, UUID sourceTaskId, Instant fixedCutoff,
        PageCursor cursor, int pageSize
    ) {
        var srcRows = jdbc.queryForList("""
            SELECT t.id, t.hold_id, t.item_id, t.patient_id, t.status, t.version,
                   t.started_at, t.ended_at, t.patient_protected_until,
                   h.order_id, h.order_revision, h.service_start, h.service_end,
                   upper(h.patient_span) AS patient_upper
            FROM exam_task t
            JOIN hold_item h ON (h.tenant_id, h.hold_id, h.item_id) = (t.tenant_id, t.hold_id, t.item_id)
            WHERE t.tenant_id = ? AND t.id = ?
            """, tenantId, sourceTaskId);
        if (srcRows.isEmpty()) throw new IllegalArgumentException("source task not found");
        var src = srcRows.getFirst();
        Instant tau = fixedCutoff != null ? CanonicalHoldPlan.truncateToMicros(fixedCutoff)
            : CanonicalHoldPlan.truncateToMicros(jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
        var tauOdt = OffsetDateTime.ofInstant(tau, ZoneOffset.UTC);

        long srcVer = ((Number) src.get("version")).longValue();
        UUID holdId = (UUID) src.get("hold_id");
        UUID itemId = (UUID) src.get("item_id");
        UUID patientId = (UUID) src.get("patient_id");
        UUID orderId = (UUID) src.get("order_id");
        long orderRev = ((Number) src.get("order_revision")).longValue();

        if (cursor != null) {
            if (!sourceTaskId.equals(cursor.sourceTaskId())
                || cursor.sourceTaskVersion() != srcVer
                || !tau.equals(cursor.detectionCutoff())
                || cursor.plannedEnd() == null
                || cursor.taskId() == null) {
                throw new IllegalArgumentException("stale or mismatched delay detection cursor");
            }
        }
        if (src.get("started_at") == null) {
            return new DetectionPage(sourceTaskId, srcVer, tau, false, List.of(), false, null);
        }

        Instant startedAt = ((Timestamp) src.get("started_at")).toInstant();
        Instant endedAt = src.get("ended_at") == null ? null : ((Timestamp) src.get("ended_at")).toInstant();
        Instant plannedStart = ((Timestamp) src.get("service_start")).toInstant();
        Instant plannedEnd = ((Timestamp) src.get("service_end")).toInstant();
        Instant patientUpper = ((Timestamp) src.get("patient_upper")).toInstant();
        boolean sourceOverrun = endedAt == null && tau.isAfter(plannedEnd);

        // Strictly load frozen cleanup tails cj (NEVER silently default to 0 on missing/corrupted snapshot!)
        int fallbackDur = (int) Math.max(1L, Duration.between(plannedStart, plannedEnd).getSeconds());
        var snapRows = jdbc.queryForList("""
            SELECT s.payload::text AS payload
            FROM exam_order_rule_binding b
            JOIN exam_rule_snapshot s ON (s.tenant_id, s.id) = (b.tenant_id, b.rule_ref)
            WHERE b.tenant_id = ? AND b.order_id = ? AND b.revision = ? AND b.item_id = ?
            """, tenantId, orderId, orderRev, itemId);
        if (snapRows.isEmpty()) {
            throw new RuleSnapshotCorruptedException("missing exam_rule_snapshot binding for order=" + orderId + " item=" + itemId);
        }
        FrozenRuleTiming timing = parseFrozenRuleTiming((String) snapRows.getFirst().get("payload"), fallbackDur);

        var bounds = new ArrayList<SubjectBound>();
        bounds.add(new SubjectBound("PATIENT", patientId, patientUpper, timing.patientAfter()));
        var allocs = jdbc.query("""
            SELECT resource_kind, unit_id, upper(span) FROM resource_allocation
            WHERE tenant_id = ? AND hold_id = ? AND item_id = ?
            ORDER BY unit_id
            """, (rs, n) -> {
                String k = rs.getString(1);
                int c = switch (k) {
                    case "EQUIPMENT" -> timing.equipmentAfter();
                    case "STAFF" -> timing.staffAfter();
                    case "ROOM" -> timing.roomAfter();
                    default -> 0;
                };
                return new SubjectBound("UNIT", rs.getObject(2, UUID.class), rs.getObject(3, OffsetDateTime.class).toInstant(), c);
            }, tenantId, holdId, itemId);
        bounds.addAll(allocs);

        Instant deriveAsOf = endedAt != null ? endedAt : (tau.isBefore(startedAt) ? startedAt : tau);
        var derivation = FulfillmentTimeModel.derive(
            plannedStart, timing.serviceDurationSeconds(), startedAt, startedAt, endedAt, null, false, deriveAsOf, bounds);
        if (derivation.extensions().isEmpty()) {
            return new DetectionPage(sourceTaskId, srcVer, tau, sourceOverrun, List.of(), false, null);
        }

        record HitInfo(UUID taskId, Instant serviceEnd, Set<String> subjects, Instant minExtStart, Instant maxExtEnd) {}
        var hitsByTask = new LinkedHashMap<UUID, HitInfo>();

        for (SubjectExtension ext : derivation.extensions()) {
            var extS = OffsetDateTime.ofInstant(ext.extensionInterval().start(), ZoneOffset.UTC);
            var extE = OffsetDateTime.ofInstant(ext.extensionInterval().end(), ZoneOffset.UTC);
            String subjLabel = ext.subjectKind() + ":" + ext.subjectId();

            List<Object[]> subRows;
            if ("PATIENT".equals(ext.subjectKind())) {
                subRows = jdbc.query("""
                    SELECT t.id, h.service_end
                    FROM exam_task t
                    JOIN hold_item h ON (h.tenant_id, h.hold_id, h.item_id) = (t.tenant_id, t.hold_id, t.item_id)
                    WHERE t.tenant_id = ? AND t.id <> ? AND t.patient_id = ?
                      AND t.status IN ('SCHEDULED', 'WAITING') AND h.active
                      AND h.patient_span && tstzrange(?, ?, '[)')
                    """, (rs, n) -> new Object[]{rs.getObject(1, UUID.class), rs.getObject(2, OffsetDateTime.class).toInstant()},
                    tenantId, sourceTaskId, ext.subjectId(), extS, extE);
            } else {
                subRows = jdbc.query("""
                    SELECT t.id, h.service_end
                    FROM resource_allocation ra
                    JOIN exam_task t ON (t.tenant_id, t.hold_id, t.item_id) = (ra.tenant_id, ra.hold_id, ra.item_id)
                    JOIN hold_item h ON (h.tenant_id, h.hold_id, h.item_id) = (t.tenant_id, t.hold_id, t.item_id)
                    WHERE ra.tenant_id = ? AND ra.unit_id = ? AND ra.active
                      AND ra.span && tstzrange(?, ?, '[)')
                      AND t.id <> ? AND t.status IN ('SCHEDULED', 'WAITING')
                    """, (rs, n) -> new Object[]{rs.getObject(1, UUID.class), rs.getObject(2, OffsetDateTime.class).toInstant()},
                    tenantId, ext.subjectId(), extS, extE, sourceTaskId);
            }
            for (var r : subRows) {
                UUID tid = (UUID) r[0];
                Instant sEnd = (Instant) r[1];
                hitsByTask.compute(tid, (k, existing) -> {
                    if (existing == null) {
                        var set = new TreeSet<String>();
                        set.add(subjLabel);
                        return new HitInfo(tid, sEnd, set, ext.extensionInterval().start(), ext.extensionInterval().end());
                    }
                    existing.subjects().add(subjLabel);
                    Instant mn = ext.extensionInterval().start().isBefore(existing.minExtStart())
                        ? ext.extensionInterval().start() : existing.minExtStart();
                    Instant mx = ext.extensionInterval().end().isAfter(existing.maxExtEnd())
                        ? ext.extensionInterval().end() : existing.maxExtEnd();
                    return new HitInfo(tid, existing.serviceEnd(), existing.subjects(), mn, mx);
                });
            }
        }

        var sorted = new ArrayList<>(hitsByTask.values());
        sorted.sort(Comparator.comparing(HitInfo::serviceEnd).thenComparing(h -> h.taskId().toString()));
        if (cursor != null) {
            sorted.removeIf(h -> h.serviceEnd().isBefore(cursor.plannedEnd())
                || (h.serviceEnd().equals(cursor.plannedEnd()) && h.taskId().toString().compareTo(cursor.taskId().toString()) <= 0));
        }

        boolean hasMore = sorted.size() > pageSize;
        var pageItems = hasMore ? sorted.subList(0, pageSize) : sorted;
        String impactKind = endedAt != null ? "ACTUAL_CONFLICT" : "PREDICTED_RISK";

        var marked = new ArrayList<UUID>();
        for (var entry : pageItems) {
            UUID targetId = entry.taskId();
            var subjList = List.copyOf(entry.subjects());
            String subjJson;
            try {
                subjJson = MAPPER.writeValueAsString(subjList);
            } catch (Exception e) {
                subjJson = "[]";
            }
            int ins = jdbc.update("""
                INSERT INTO exam_task_delay_impact(
                    tenant_id, target_task_id, source_task_id, source_task_version, impact_kind,
                    subjects, extension_start, extension_end, detection_cutoff, active, detected_at
                ) VALUES (?,?,?,?,?,?::jsonb,?,?,?,true,?)
                ON CONFLICT (tenant_id, target_task_id, source_task_id, source_task_version, impact_kind) DO NOTHING
                """, tenantId, targetId, sourceTaskId, srcVer, impactKind, subjJson,
                OffsetDateTime.ofInstant(entry.minExtStart(), ZoneOffset.UTC),
                OffsetDateTime.ofInstant(entry.maxExtEnd(), ZoneOffset.UTC),
                tauOdt, tauOdt);
            if(ins==0) {
                // Repeated scans may extend the same source/version risk. Persist only material
                // changes; V60 attaches a distinct notification wakeup in this root transaction.
                jdbc.update("""
                    UPDATE exam_task_delay_impact SET subjects=?::jsonb,extension_start=?,extension_end=?,
                        detection_cutoff=?,active=true
                    WHERE tenant_id=? AND target_task_id=? AND source_task_id=? AND source_task_version=? AND impact_kind=?
                      AND detection_cutoff<=? AND (subjects,extension_start,extension_end,active)
                        IS DISTINCT FROM (?::jsonb,?::timestamptz,?::timestamptz,true)
                    """,subjJson,OffsetDateTime.ofInstant(entry.minExtStart(),ZoneOffset.UTC),OffsetDateTime.ofInstant(entry.maxExtEnd(),ZoneOffset.UTC),
                    tauOdt,tenantId,targetId,sourceTaskId,srcVer,impactKind,tauOdt,subjJson,
                    OffsetDateTime.ofInstant(entry.minExtStart(),ZoneOffset.UTC),OffsetDateTime.ofInstant(entry.maxExtEnd(),ZoneOffset.UTC));
            }

            // Deterministic multi-source AT_RISK summary derived from active exam_task_delay_impact rows:
            // alternating A/B/A/B scans compute the identical (repSourceId, summaryReason) and never bump exam_task.version!
            var activeSources = jdbc.queryForList("""
                SELECT DISTINCT source_task_id
                FROM exam_task_delay_impact
                WHERE tenant_id = ? AND target_task_id = ? AND active
                ORDER BY source_task_id ASC
                """, UUID.class, tenantId, targetId);
            UUID repSourceId = activeSources.isEmpty() ? sourceTaskId : activeSources.getFirst();
            int activeCount = Math.max(1, activeSources.size());
            String summaryReason = activeCount == 1
                ? (sourceOverrun ? "UPSTREAM_OVERRUN:sourceTask=" + repSourceId : "UPSTREAM_CLEANUP_INTRUSION:sourceTask=" + repSourceId)
                : "MULTI_UPSTREAM_DELAY:primarySource=" + repSourceId + ",activeSources=" + activeCount;

            jdbc.update("""
                UPDATE exam_task
                SET recovery_status = 'AT_RISK', recovery_reason = ?, recovery_source_task_id = ?,
                    recovery_detected_at = COALESCE(recovery_detected_at, ?), version = version + 1
                WHERE tenant_id = ? AND id = ? AND status IN ('SCHEDULED', 'WAITING')
                  AND (recovery_status IS DISTINCT FROM 'AT_RISK'
                       OR recovery_source_task_id IS DISTINCT FROM ?
                       OR recovery_reason IS DISTINCT FROM ?)
                """, summaryReason, repSourceId, tauOdt, tenantId, targetId, repSourceId, summaryReason);

            if (ins == 1 && outbox != null) {
                outbox.append(tenantId.toString(),
                    HoldEventEnvelope.delayImpactDetectedEventId(tenantId, sourceTaskId, srcVer, targetId, impactKind),
                    HoldEventEnvelope.delayImpactDetected(tenantId, sourceTaskId, srcVer, targetId, impactKind,
                        entry.minExtStart(), entry.maxExtEnd(), tau, subjList));
            }
            marked.add(targetId);
        }

        if (!marked.isEmpty() && overrunIncidentHook != null) {
            overrunIncidentHook.onOverrunDetectedInTx(jdbc, tenantId, sourceTaskId, srcVer, tau, marked.size());
        }

        PageCursor next = pageItems.isEmpty() ? null
            : new PageCursor(sourceTaskId, srcVer, tau, pageItems.getLast().serviceEnd(), pageItems.getLast().taskId());
        return new DetectionPage(sourceTaskId, srcVer, tau, sourceOverrun, List.copyOf(marked), hasMore, next);
    }
}
