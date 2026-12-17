package com.medslot.infrastructure.incident;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.domain.fulfillment.FulfillmentTimeModel;
import com.medslot.domain.fulfillment.FulfillmentTimeModel.SubjectBound;
import com.medslot.domain.incident.IncidentImpactGraph;
import com.medslot.domain.incident.IncidentImpactGraph.*;
import com.medslot.infrastructure.booking.CanonicalHoldPlan;
import com.medslot.infrastructure.booking.DelayImpactDetector;
import com.medslot.infrastructure.booking.HoldEventEnvelope;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * Durable, fenced, multi-incident recovery-input analyzer (D-M07-01 §3 & §4):
 * - Claims up to 2 due {@code recovery_work} rows per tick ({@code FOR UPDATE SKIP LOCKED}, 15s lease, fence++).
 * - Reads authoritative state in a short {@code REPEATABLE READ READ ONLY} snapshot (using PG GiST index on
 *   {@code resource_allocation.span} / {@code booking_span_guard}), then closes the snapshot BEFORE graph analysis.
 * - Computes {@code D}, {@code H}, {@code P}, and bounded local scope {@code L0..Lk} via {@link IncidentImpactGraph}.
 * - Detects cross-group collisions (shared affected appointment or overlapping concrete unit span) and performs
 *   sorted-ID locked canonical group merge + supersede + generation bump.
 * - Commits {@code incident_impact} in bounded pages (64/page) and publishes {@code INPUT_READY} (or TRUNCATED /
 *   INCOMPLETE / NEEDS_REVIEW) with canonical SHA-256 {@code input_digest} ONLY if fence, lease, and target_generation
 *   still match live authoritative state.
 */
public final class IncidentRecoveryAnalyzer {
    public static final int MAX_GROUPS_PER_TICK = 2;
    public static final int LEASE_SECONDS = 15;
    public static final int PAGE_SIZE = 64;
    public static final int MAX_ATTEMPTS = 5;
    private static final int[] BACKOFF_SECONDS = {1, 5, 30, 30, 30};

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public enum AnalyzerFaultPoint {
        BEFORE_IMPACT_PAGE_COMMIT,
        BEFORE_FINAL_PUBLISH,
        BEFORE_GROUP_MERGE
    }

    @FunctionalInterface
    public interface AnalyzerFaultHook {
        void check(AnalyzerFaultPoint point, UUID tenantId, UUID groupId, long generation, long fence);
    }

    private static final class StaleWorkRollbackException extends RuntimeException {
        StaleWorkRollbackException(String msg) { super(msg); }
    }

    public record ClaimedWork(UUID tenantId, UUID groupId, long targetGeneration, long fence, int attemptCount) {}

    public record TickSummary(int claimed, int completed, int merged, int staleRejected, int failed) {}

    private final DataSource dataSource;
    private final JdbcTemplate jdbc;
    private final IdentityService identity;
    private final TransactionalOutbox outbox;

    public IncidentRecoveryAnalyzer(DataSource dataSource, IdentityService identity, TransactionalOutbox outbox) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.jdbc = new JdbcTemplate(dataSource);
        this.identity = Objects.requireNonNull(identity);
        this.outbox = Objects.requireNonNull(outbox);
    }

    public TickSummary runOneTick() {
        return runOneTick(MAX_GROUPS_PER_TICK, null);
    }

    public TickSummary runOneTick(int maxGroups, AnalyzerFaultHook faultHook) {
        int lim = Math.max(1, Math.min(MAX_GROUPS_PER_TICK, maxGroups));
        var claimed = jdbc.query("""
            WITH pick AS (
                SELECT w.tenant_id, w.group_id
                FROM recovery_work w
                WHERE (w.state = 'READY' AND w.next_attempt_at <= clock_timestamp())
                   OR (w.state = 'RUNNING' AND w.lease_until <= clock_timestamp())
                ORDER BY w.updated_at ASC, w.tenant_id ASC, w.group_id ASC
                FOR UPDATE SKIP LOCKED
                LIMIT ?
            )
            UPDATE recovery_work w
            SET state = 'RUNNING',
                lease_until = clock_timestamp() + (? * interval '1 second'),
                fence = w.fence + 1,
                attempt_count = w.attempt_count + 1,
                updated_at = clock_timestamp()
            FROM pick p
            WHERE (w.tenant_id, w.group_id) = (p.tenant_id, p.group_id)
            RETURNING w.tenant_id, w.group_id, w.target_generation, w.fence, w.attempt_count
            """, (rs, n) -> new ClaimedWork(
                rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getLong(3), rs.getLong(4), rs.getInt(5)),
            lim, LEASE_SECONDS);

        int completed = 0, merged = 0, stale = 0, failed = 0;
        for (ClaimedWork w : claimed) {
            try {
                String outcome = processClaimedWork(w, faultHook);
                switch (outcome) {
                    case "COMPLETED" -> completed++;
                    case "MERGED" -> merged++;
                    case "STALE" -> stale++;
                    default -> failed++;
                }
            } catch (Exception ex) {
                failed++;
                scheduleRetryOrFail(w, ex.getMessage());
            }
        }
        return new TickSummary(claimed.size(), completed, merged, stale, failed);
    }

    /** Processes one claimed work item (public for deterministic concurrency / stale-generation tests). */
    public String processClaimedWork(ClaimedWork w, AnalyzerFaultHook faultHook) {
        // 1. Short REPEATABLE READ READ ONLY snapshot
        SnapshotData snap = readAuthoritativeSnapshot(w.tenantId(), w.groupId(), w.targetGeneration());
        if (snap == null) {
            return "STALE";
        }

        // 2. Pure in-memory graph analysis (outside any DB transaction!)
        ImpactAnalysisResult res = IncidentImpactGraph.analyze(
            w.tenantId(), snap.incidents(), snap.tasks(), snap.dagEdges(), ScopeBudget.defaults());

        // 3. Compute canonical length-prefixed SHA-256 input digest covering full version vectors
        String digest = IncidentImpactGraph.computeInputDigest(
            w.tenantId(), w.groupId(), w.targetGeneration(), res.status(),
            snap.incidentVersions(), snap.resourceVersions(), snap.appointmentVersions(),
            snap.taskVersions(), snap.occupancyDayVersions(), snap.usageSubjectVersions(),
            res.allImpacts());

        var snapPayload = new LinkedHashMap<String, Object>();
        snapPayload.put("generation", w.targetGeneration());
        snapPayload.put("status", res.status().name());
        snapPayload.put("statusReason", res.statusReason());
        snapPayload.put("directCount", res.directTasks().size());
        snapPayload.put("dependencyCount", res.dependencyTasks().size());
        snapPayload.put("potentialBlockerCount", res.potentialBlockers().size());
        snapPayload.put("layersExpanded", res.layersExpanded());
        snapPayload.put("incidentVersions", snap.incidentVersions());
        snapPayload.put("resourceVersions", snap.resourceVersions());
        snapPayload.put("appointmentVersions", snap.appointmentVersions());
        snapPayload.put("taskVersions", snap.taskVersions());
        snapPayload.put("occupancyDayVersions", snap.occupancyDayVersions());
        snapPayload.put("usageSubjectVersions", snap.usageSubjectVersions());
        String snapJson = toJson(snapPayload);

        // 4. Fenced page commits (64/page) + serialized cross-group collision check inside root tx + final verification
        var allImpacts = res.allImpacts();
        var taskPatMap = new HashMap<UUID, UUID>();
        for (TaskNode tn : snap.tasks()) taskPatMap.put(tn.taskId(), tn.patientId());

        int totalPages = Math.max(1, (allImpacts.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        for (int pg = 0; pg < totalPages; pg++) {
            final int pageIndex = pg;
            int from = pageIndex * PAGE_SIZE;
            int to = Math.min(allImpacts.size(), from + PAGE_SIZE);
            var pageSlice = allImpacts.subList(from, to);
            boolean isFirstPage = (pageIndex == 0);
            boolean isFinalPage = (pageIndex == totalPages - 1);

            try {
                String txOutcome = identity.withSystemTenantTransaction(w.tenantId(), txJdbc -> {
                    // Verify fence, lease, target_generation, and live group generation!
                    var wRows = txJdbc.queryForList("""
                        SELECT w.target_generation, w.fence, w.state, g.generation AS live_gen, g.status AS g_status
                        FROM recovery_work w
                        JOIN incident_group g ON (g.tenant_id, g.id) = (w.tenant_id, w.group_id)
                        WHERE w.tenant_id = ? AND w.group_id = ?
                          AND w.fence = ? AND w.target_generation = ?
                          AND w.state = 'RUNNING' AND w.lease_until > clock_timestamp()
                        FOR UPDATE
                        """, w.tenantId(), w.groupId(), w.fence(), w.targetGeneration());
                    if (wRows.isEmpty()) throw new StaleWorkRollbackException("fence/lease lost");
                    var wr = wRows.getFirst();
                    long liveGen = ((Number) wr.get("live_gen")).longValue();
                    String gSt = (String) wr.get("g_status");
                    if (liveGen != w.targetGeneration() || "SUPERSEDED".equals(gSt)) {
                        throw new StaleWorkRollbackException("generation drifted or superseded");
                    }

                    // Serialized cross-group collision detection INSIDE tenant-root transaction (§6.1#3)!
                    if (isFirstPage) {
                        Set<UUID> colliding = findCollidingActiveGroupsInTx(txJdbc, w.tenantId(), w.groupId(), res);
                        if (!colliding.isEmpty()) {
                            if (faultHook != null) {
                                faultHook.check(AnalyzerFaultPoint.BEFORE_GROUP_MERGE, w.tenantId(), w.groupId(), w.targetGeneration(), w.fence());
                            }
                            performGroupMergeInTx(txJdbc, w.tenantId(), w.groupId(), colliding);
                            return "MERGED";
                        }
                    }

                    if (faultHook != null) {
                        faultHook.check(AnalyzerFaultPoint.BEFORE_IMPACT_PAGE_COMMIT, w.tenantId(), w.groupId(), w.targetGeneration(), w.fence());
                    }

                    if (isFirstPage) {
                        txJdbc.update("DELETE FROM incident_impact WHERE tenant_id = ? AND group_id = ? AND generation = ?",
                            w.tenantId(), w.groupId(), w.targetGeneration());
                        txJdbc.update("UPDATE incident_group SET status = 'ANALYZING', updated_at = clock_timestamp() WHERE tenant_id = ? AND id = ?",
                            w.tenantId(), w.groupId());
                    }

                    for (ImpactedTask it : pageSlice) {
                        UUID patId = taskPatMap.getOrDefault(it.taskId(), new UUID(0L, 0L));
                        txJdbc.update("""
                            INSERT INTO incident_impact(
                                tenant_id, group_id, generation, task_id, appointment_id, department_id, patient_id,
                                impact_class, hop_depth, earliest_start, latest_start, reasons
                            ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?::jsonb)
                            ON CONFLICT (tenant_id, group_id, generation, task_id) DO UPDATE
                            SET impact_class = EXCLUDED.impact_class,
                                hop_depth = EXCLUDED.hop_depth,
                                earliest_start = EXCLUDED.earliest_start,
                                latest_start = EXCLUDED.latest_start,
                                reasons = EXCLUDED.reasons
                            """, w.tenantId(), w.groupId(), w.targetGeneration(), it.taskId(), it.appointmentId(),
                            it.departmentId(), patId, it.impactClass().name(), it.hopDepth(),
                            it.earliestStart() == null ? null : OffsetDateTime.ofInstant(it.earliestStart(), ZoneOffset.UTC),
                            it.latestStart() == null ? null : OffsetDateTime.ofInstant(it.latestStart(), ZoneOffset.UTC),
                            toJson(it.reasons()));
                    }

                    if (isFinalPage) {
                        // Final verification with Objects.equals (fixes Long != Long boxing bug for >= 128!)
                        // Throws StaleWorkRollbackException on ANY drift so Spring rolls back the entire page!
                        for (var iv : snap.incidentVersions().entrySet()) {
                            Long curFact = txJdbc.query("SELECT fact_version FROM incident WHERE tenant_id = ? AND id = ?",
                                rs -> rs.next() ? rs.getLong(1) : null, w.tenantId(), UUID.fromString(iv.getKey()));
                            if (!Objects.equals(curFact, iv.getValue())) {
                                throw new StaleWorkRollbackException("incident fact_version drifted for " + iv.getKey());
                            }
                        }
                        if (faultHook != null) {
                            faultHook.check(AnalyzerFaultPoint.BEFORE_FINAL_PUBLISH, w.tenantId(), w.groupId(), w.targetGeneration(), w.fence());
                        }
                        int gUpd = txJdbc.update("""
                            UPDATE incident_group
                            SET status = ?, input_digest = ?, input_snapshot = ?::jsonb, status_reason = ?, updated_at = clock_timestamp()
                            WHERE tenant_id = ? AND id = ? AND generation = ? AND status <> 'SUPERSEDED'
                            """, res.status().name(), digest, snapJson, res.statusReason(),
                            w.tenantId(), w.groupId(), w.targetGeneration());
                        if (gUpd != 1) throw new StaleWorkRollbackException("group generation changed before publish");

                        int u = txJdbc.update("""
                            UPDATE recovery_work
                            SET state = 'COMPLETED', lease_until = NULL, pages_written = ?, last_error = NULL, updated_at = clock_timestamp()
                            WHERE tenant_id = ? AND group_id = ? AND fence = ? AND target_generation = ?
                              AND lease_until > clock_timestamp()
                            """, totalPages, w.tenantId(), w.groupId(), w.fence(), w.targetGeneration());
                        if (u != 1) throw new StaleWorkRollbackException("fence lost on final publish");

                        // D-M07-02 §9.1: Atomically enqueue unique QUEUED recovery_solve_job on INPUT_READY / TRUNCATED!
                        if (res.status() == ScopeStatus.INPUT_READY || res.status() == ScopeStatus.TRUNCATED) {
                            UUID jobId = UUID.randomUUID();
                            int jIns = txJdbc.update("""
                                INSERT INTO recovery_solve_job(
                                    tenant_id, id, group_id, generation, state, input_digest, trigger_source
                                ) VALUES (?, ?, ?, ?, 'QUEUED', ?, 'AUTO_INPUT_READY')
                                ON CONFLICT DO NOTHING
                                """, w.tenantId(), jobId, w.groupId(), w.targetGeneration(), digest);
                            if (jIns == 1) {
                                Instant nowUtc = CanonicalHoldPlan.truncateToMicros(
                                    txJdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
                                outbox.append(w.tenantId().toString(),
                                    HoldEventEnvelope.recoverySolveQueuedEventId(w.tenantId(), jobId),
                                    HoldEventEnvelope.recoverySolveQueued(w.tenantId(), jobId, w.groupId(), w.targetGeneration(), nowUtc));
                            }
                        }
                    } else {
                        UUID lastTask = pageSlice.isEmpty() ? null : pageSlice.getLast().taskId();
                        int u = txJdbc.update("""
                            UPDATE recovery_work
                            SET cursor_task_id = ?, pages_written = ?, lease_until = clock_timestamp() + (? * interval '1 second'),
                                updated_at = clock_timestamp()
                            WHERE tenant_id = ? AND group_id = ? AND fence = ? AND target_generation = ?
                              AND lease_until > clock_timestamp()
                            """, lastTask, pageIndex + 1, LEASE_SECONDS, w.tenantId(), w.groupId(), w.fence(), w.targetGeneration());
                        if (u != 1) throw new StaleWorkRollbackException("fence lost on page commit");
                    }
                    return "OK";
                });
                if ("MERGED".equals(txOutcome)) return "MERGED";
            } catch (StaleWorkRollbackException staleEx) {
                return "STALE";
            }
        }
        return "COMPLETED";
    }

    private record SnapshotData(
        List<IncidentFact> incidents,
        List<TaskNode> tasks,
        List<DagEdge> dagEdges,
        Map<String, Long> incidentVersions,
        Map<String, Long> resourceVersions,
        Map<String, Long> appointmentVersions,
        Map<String, Long> taskVersions,
        Map<String, Long> occupancyDayVersions,
        Map<String, Long> usageSubjectVersions
    ) {}

    private SnapshotData readAuthoritativeSnapshot(UUID tenantId, UUID groupId, long expectedGen) {
        try (Connection conn = dataSource.getConnection()) {
            boolean origAuto = conn.getAutoCommit();
            int origIso = conn.getTransactionIsolation();
            boolean origRo = conn.isReadOnly();
            try {
                conn.setAutoCommit(false);
                conn.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                conn.setReadOnly(true);
                var rrJdbc = new JdbcTemplate(new SingleConnectionDataSource(conn, true));

                var gRows = rrJdbc.queryForList(
                    "SELECT status, generation FROM incident_group WHERE tenant_id = ? AND id = ?",
                    tenantId, groupId);
                if (gRows.isEmpty()) return null;
                long liveGen = ((Number) gRows.getFirst().get("generation")).longValue();
                if (liveGen != expectedGen || "SUPERSEDED".equals(gRows.getFirst().get("status"))) return null;

                var incRows = rrJdbc.queryForList("""
                    SELECT id, kind, status, resource_kind, resource_id, source_task_id,
                           fact_version, effective_from, effective_to
                    FROM incident
                    WHERE tenant_id = ? AND group_id = ?
                    ORDER BY id::text ASC
                    """, tenantId, groupId);

                var incidentVersions = new TreeMap<String, Long>();
                var resourceVersions = new TreeMap<String, Long>();
                var incidentFacts = new ArrayList<IncidentFact>(incRows.size());
                var directTaskIds = new LinkedHashSet<UUID>();
                var allBlockedUnits = new LinkedHashSet<UUID>();
                Instant minEffFrom = null;

                for (var r : incRows) {
                    UUID incId = (UUID) r.get("id");
                    String kind = (String) r.get("kind");
                    String incSt = (String) r.get("status");
                    long fVer = ((Number) r.get("fact_version")).longValue();
                    incidentVersions.put(incId.toString(), fVer);
                    Instant effFrom = ((Timestamp) r.get("effective_from")).toInstant();
                    Instant effTo = r.get("effective_to") == null ? null : ((Timestamp) r.get("effective_to")).toInstant();
                    if (minEffFrom == null || effFrom.isBefore(minEffFrom)) minEffFrom = effFrom;

                    if ("RESOURCE_RECOVERED".equals(incSt) || "RESOLVED".equals(incSt)) {
                        // Recovered incident contributes no new direct blocks, still tracked in incidentVersions
                        incidentFacts.add(new IncidentFact(incId, tenantId, kind, (UUID) r.get("resource_id"),
                            (String) r.get("resource_kind"), (UUID) r.get("source_task_id"), fVer, effFrom, effTo, Set.of(), List.of()));
                        continue;
                    }

                    if ("EXAM_OVERRUN".equals(kind)) {
                        UUID srcTaskId = (UUID) r.get("source_task_id");
                        var exts = computeOverrunExtensions(rrJdbc, tenantId, srcTaskId, effFrom);
                        incidentFacts.add(new IncidentFact(incId, tenantId, kind, null, null, srcTaskId,
                            fVer, effFrom, effTo, Set.of(), exts));
                        for (var ext : exts) {
                            var sOdt = OffsetDateTime.ofInstant(ext.extensionSpan().start(), ZoneOffset.UTC);
                            var eOdt = OffsetDateTime.ofInstant(ext.extensionSpan().end(), ZoneOffset.UTC);
                            if ("UNIT".equals(ext.subjectKind())) {
                                directTaskIds.addAll(rrJdbc.queryForList("""
                                    SELECT t.id FROM resource_allocation ra
                                    JOIN exam_task t ON (t.tenant_id, t.hold_id, t.item_id) = (ra.tenant_id, ra.hold_id, ra.item_id)
                                    WHERE ra.tenant_id = ? AND ra.unit_id = ? AND ra.active
                                      AND ra.span && tstzrange(?, ?, '[)')
                                      AND t.id <> ? AND t.status IN ('SCHEDULED', 'WAITING')
                                    """, UUID.class, tenantId, ext.subjectId(), sOdt, eOdt, srcTaskId));
                            } else {
                                directTaskIds.addAll(rrJdbc.queryForList("""
                                    SELECT t.id FROM exam_task t
                                    JOIN hold_item h ON (h.tenant_id, h.hold_id, h.item_id) = (t.tenant_id, t.hold_id, t.item_id)
                                    WHERE t.tenant_id = ? AND t.patient_id = ? AND h.active
                                      AND h.patient_span && tstzrange(?, ?, '[)')
                                      AND t.id <> ? AND t.status IN ('SCHEDULED', 'WAITING')
                                    """, UUID.class, tenantId, ext.subjectId(), sOdt, eOdt, srcTaskId));
                            }
                        }
                    } else {
                        String rk = (String) r.get("resource_kind");
                        UUID rid = (UUID) r.get("resource_id");
                        String rTable = "EQUIPMENT".equals(rk) ? "equipment" : "staff_resource";
                        Long rv = rrJdbc.query("SELECT version FROM " + rTable + " WHERE tenant_id = ? AND id = ?",
                            rs -> rs.next() ? rs.getLong(1) : 0L, tenantId, rid);
                        resourceVersions.put(rk + ":" + rid, rv == null ? 0L : rv);

                        var unitIds = new LinkedHashSet<>(rrJdbc.queryForList("""
                            SELECT id FROM resource_capacity_unit
                            WHERE tenant_id = ? AND resource_kind = ? AND resource_id = ?
                            ORDER BY id::text ASC
                            """, UUID.class, tenantId, rk, rid));
                        allBlockedUnits.addAll(unitIds);
                        incidentFacts.add(new IncidentFact(incId, tenantId, kind, rid, rk, null, fVer, effFrom, effTo, unitIds, List.of()));

                        // Indexed GiST range query on resource_allocation.span
                        var fromOdt = OffsetDateTime.ofInstant(effFrom, ZoneOffset.UTC);
                        var toOdt = effTo == null ? null : OffsetDateTime.ofInstant(effTo, ZoneOffset.UTC);
                        for (UUID uid : unitIds) {
                            if (toOdt == null) {
                                directTaskIds.addAll(rrJdbc.queryForList("""
                                    SELECT t.id FROM resource_allocation ra
                                    JOIN exam_task t ON (t.tenant_id, t.hold_id, t.item_id) = (ra.tenant_id, ra.hold_id, ra.item_id)
                                    WHERE ra.tenant_id = ? AND ra.unit_id = ? AND ra.active
                                      AND ra.span && tstzrange(?, NULL, '[)')
                                      AND t.status IN ('SCHEDULED', 'WAITING')
                                    """, UUID.class, tenantId, uid, fromOdt));
                            } else {
                                directTaskIds.addAll(rrJdbc.queryForList("""
                                    SELECT t.id FROM resource_allocation ra
                                    JOIN exam_task t ON (t.tenant_id, t.hold_id, t.item_id) = (ra.tenant_id, ra.hold_id, ra.item_id)
                                    WHERE ra.tenant_id = ? AND ra.unit_id = ? AND ra.active
                                      AND ra.span && tstzrange(?, ?, '[)')
                                      AND t.status IN ('SCHEDULED', 'WAITING')
                                    """, UUID.class, tenantId, uid, fromOdt, toOdt));
                            }
                        }
                    }
                }

                // Load all sibling tasks of directly affected appointments + potential blocker candidates on shared units
                var apptIds = new LinkedHashSet<UUID>();
                if (!directTaskIds.isEmpty()) {
                    for (UUID tid : directTaskIds) {
                        UUID aid = rrJdbc.query("SELECT appointment_id FROM exam_task WHERE tenant_id = ? AND id = ?",
                            rs -> rs.next() ? rs.getObject(1, UUID.class) : null, tenantId, tid);
                        if (aid != null) apptIds.add(aid);
                    }
                }

                // Collect tasks of affected appointments first
                var loadedTasks = new LinkedHashMap<UUID, TaskNode>();
                var dagEdges = new ArrayList<DagEdge>();
                var appointmentVersions = new TreeMap<String, Long>();
                var taskVersions = new TreeMap<String, Long>();
                var occDays = new TreeSet<String>();
                var usageSubjects = new TreeSet<String>();
                var sharedUnitsForPotential = new LinkedHashMap<UUID, TimeSpan>();

                for (UUID aid : apptIds) {
                    loadAppointmentTasksAndDag(rrJdbc, tenantId, aid, loadedTasks, dagEdges, appointmentVersions, taskVersions, occDays, usageSubjects);
                }

                // Compute unit envelopes of loaded tasks to fetch bounded potential-blocker candidates via GiST index
                for (TaskNode tn : loadedTasks.values()) {
                    for (ResourceSpan rs : tn.unitSpans()) {
                        sharedUnitsForPotential.merge(rs.unitId(), rs.span(), (a, b) -> new TimeSpan(
                            a.start().isBefore(b.start()) ? a.start() : b.start(),
                            a.end().isAfter(b.end()) ? a.end() : b.end()));
                    }
                }
                var potentialApptIds = new LinkedHashSet<UUID>();
                for (var e : sharedUnitsForPotential.entrySet()) {
                    if (potentialApptIds.size() >= 65) break;
                    var sOdt = OffsetDateTime.ofInstant(e.getValue().start(), ZoneOffset.UTC);
                    var eOdt = OffsetDateTime.ofInstant(e.getValue().end(), ZoneOffset.UTC);
                    var pAppts = rrJdbc.queryForList("""
                        SELECT DISTINCT t.appointment_id
                        FROM resource_allocation ra
                        JOIN exam_task t ON (t.tenant_id, t.hold_id, t.item_id) = (ra.tenant_id, ra.hold_id, ra.item_id)
                        WHERE ra.tenant_id = ? AND ra.unit_id = ? AND ra.active
                          AND ra.span && tstzrange(?, ?, '[)')
                          AND t.status IN ('SCHEDULED', 'WAITING')
                        ORDER BY t.appointment_id ASC
                        LIMIT 65
                        """, UUID.class, tenantId, e.getKey(), sOdt, eOdt);
                    for (UUID pa : pAppts) {
                        if (!apptIds.contains(pa)) potentialApptIds.add(pa);
                        if (potentialApptIds.size() >= 65) break;
                    }
                }
                int potentialLoaded = 0;
                for (UUID paid : potentialApptIds) {
                    if (potentialLoaded >= 64) break;
                    loadAppointmentTasksAndDag(rrJdbc, tenantId, paid, loadedTasks, dagEdges, appointmentVersions, taskVersions, occDays, usageSubjects);
                    potentialLoaded++;
                }

                // Load occupancy_day_version and usage_subject_version (absent rows explicitly recorded as 0L!)
                var occDayVersions = new TreeMap<String, Long>();
                for (UUID uid : allBlockedUnits) {
                    if (minEffFrom != null) {
                        LocalDate d = minEffFrom.atZone(ZoneOffset.UTC).toLocalDate();
                        occDays.add(uid + "|" + d);
                    }
                }
                for (String key : occDays) {
                    String[] p = key.split("\\|");
                    Long v = rrJdbc.query("""
                        SELECT version FROM occupancy_day_version
                        WHERE tenant_id = ? AND subject_kind = 'UNIT' AND subject_id = ? AND utc_day = ?
                        """, rs -> rs.next() ? rs.getLong(1) : 0L, tenantId, UUID.fromString(p[0]), LocalDate.parse(p[1]));
                    occDayVersions.put(key, v == null ? 0L : v);
                }
                var usageSubjectVersions = new TreeMap<String, Long>();
                for (String key : usageSubjects) {
                    String[] p = key.split(":");
                    Long v = rrJdbc.query("""
                        SELECT version FROM usage_subject_version
                        WHERE tenant_id = ? AND subject_kind = ? AND subject_id = ?
                        """, rs -> rs.next() ? rs.getLong(1) : 0L, tenantId, p[0], UUID.fromString(p[1]));
                    usageSubjectVersions.put(key, v == null ? 0L : v);
                }

                conn.commit();
                return new SnapshotData(
                    List.copyOf(incidentFacts), List.copyOf(loadedTasks.values()), List.copyOf(dagEdges),
                    incidentVersions, resourceVersions, appointmentVersions, taskVersions,
                    occDayVersions, usageSubjectVersions);
            } catch (Exception ex) {
                try { conn.rollback(); } catch (Exception ignored) {}
                throw ex;
            } finally {
                try { conn.setReadOnly(origRo); } catch (Exception ignored) {}
                try { conn.setTransactionIsolation(origIso); } catch (Exception ignored) {}
                try { conn.setAutoCommit(origAuto); } catch (Exception ignored) {}
            }
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to read RR recovery snapshot", ex);
        }
    }

    private void loadAppointmentTasksAndDag(
        JdbcTemplate rrJdbc, UUID tenantId, UUID apptId,
        Map<UUID, TaskNode> outTasks, List<DagEdge> outEdges,
        Map<String, Long> apptVersions, Map<String, Long> taskVersions,
        Set<String> occDays, Set<String> usageSubjects
    ) {
        Long aVer = rrJdbc.query("SELECT version FROM appointment WHERE tenant_id = ? AND id = ?",
            rs -> rs.next() ? rs.getLong(1) : 0L, tenantId, apptId);
        apptVersions.put(apptId.toString(), aVer == null ? 0L : aVer);

        var rows = rrJdbc.queryForList("""
            SELECT t.id, t.appointment_id, t.department_id, t.patient_id, t.hold_id, t.item_id,
                   t.status, t.version, t.ended_at,
                   h.order_id, h.order_revision, h.service_start, h.service_end,
                   lower(h.patient_span) AS ps, upper(h.patient_span) AS pe
            FROM exam_task t
            JOIN hold_item h ON (h.tenant_id, h.hold_id, h.item_id) = (t.tenant_id, t.hold_id, t.item_id)
            WHERE t.tenant_id = ? AND t.appointment_id = ?
            ORDER BY h.service_start ASC, t.id::text ASC
            """, tenantId, apptId);

        var itemToTask = new HashMap<UUID, UUID>();
        UUID orderId = null;
        long orderRev = 0L;

        for (var r : rows) {
            UUID tid = (UUID) r.get("id");
            UUID itemId = (UUID) r.get("item_id");
            UUID holdId = (UUID) r.get("hold_id");
            UUID patId = (UUID) r.get("patient_id");
            String st = (String) r.get("status");
            long tVer = ((Number) r.get("version")).longValue();
            taskVersions.put(tid.toString(), tVer);
            itemToTask.put(itemId, tid);
            orderId = (UUID) r.get("order_id");
            orderRev = ((Number) r.get("order_revision")).longValue();

            Instant ss = ((Timestamp) r.get("service_start")).toInstant();
            Instant se = ((Timestamp) r.get("service_end")).toInstant();
            Instant ps = ((Timestamp) r.get("ps")).toInstant();
            Instant pe = ((Timestamp) r.get("pe")).toInstant();
            Instant endedAt = r.get("ended_at") == null ? null : ((Timestamp) r.get("ended_at")).toInstant();
            boolean frozen = !"SCHEDULED".equals(st) && !"WAITING".equals(st);

            var unitSpans = rrJdbc.query("""
                SELECT unit_id, parent_id, resource_kind, lower(span), upper(span)
                FROM resource_allocation
                WHERE tenant_id = ? AND hold_id = ? AND item_id = ? AND active
                ORDER BY unit_id::text ASC
                """, (rs, n) -> new ResourceSpan(
                    rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                    new TimeSpan(rs.getObject(4, OffsetDateTime.class).toInstant(), rs.getObject(5, OffsetDateTime.class).toInstant())),
                tenantId, holdId, itemId);

            usageSubjects.add("PATIENT:" + patId);
            for (var us : unitSpans) {
                usageSubjects.add("UNIT:" + us.unitId());
                occDays.add(us.unitId() + "|" + us.span().start().atZone(ZoneOffset.UTC).toLocalDate());
            }
            outTasks.put(tid, new TaskNode(tid, apptId, tenantId, (UUID) r.get("department_id"), patId, itemId,
                st, tVer, aVer == null ? 0L : aVer, new TimeSpan(ss, se), new TimeSpan(ps, pe),
                unitSpans, endedAt, frozen, List.of()));
        }

        if (orderId != null && itemToTask.size() > 1) {
            var deps = rrJdbc.query("""
                SELECT prerequisite_item_id, item_id, min_gap_seconds
                FROM exam_order_dependency
                WHERE tenant_id = ? AND order_id = ? AND revision = ?
                """, (rs, n) -> new Object[]{rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getLong(3)},
                tenantId, orderId, orderRev);
            for (var d : deps) {
                UUID preT = itemToTask.get((UUID) d[0]);
                UUID sucT = itemToTask.get((UUID) d[1]);
                if (preT != null && sucT != null) {
                    outEdges.add(new DagEdge(preT, sucT, (Long) d[2]));
                }
            }
        }
    }

    private List<SubjectDelayExtension> computeOverrunExtensions(JdbcTemplate rrJdbc, UUID tenantId, UUID srcTaskId, Instant cutoff) {
        var rows = rrJdbc.queryForList("""
            SELECT t.hold_id, t.item_id, t.patient_id, t.started_at, t.ended_at,
                   h.order_id, h.order_revision, h.service_start, h.service_end, upper(h.patient_span) AS pu
            FROM exam_task t
            JOIN hold_item h ON (h.tenant_id, h.hold_id, h.item_id) = (t.tenant_id, t.hold_id, t.item_id)
            WHERE t.tenant_id = ? AND t.id = ?
            """, tenantId, srcTaskId);
        if (rows.isEmpty() || rows.getFirst().get("started_at") == null) return List.of();
        var r = rows.getFirst();
        Instant ps = ((Timestamp) r.get("service_start")).toInstant();
        Instant pe = ((Timestamp) r.get("service_end")).toInstant();
        Instant st = ((Timestamp) r.get("started_at")).toInstant();
        Instant en = r.get("ended_at") == null ? null : ((Timestamp) r.get("ended_at")).toInstant();
        Instant pu = ((Timestamp) r.get("pu")).toInstant();
        UUID holdId = (UUID) r.get("hold_id"), itemId = (UUID) r.get("item_id"), patId = (UUID) r.get("patient_id");
        UUID orderId = (UUID) r.get("order_id");
        long orderRev = ((Number) r.get("order_revision")).longValue();

        var snapRows = rrJdbc.queryForList("""
            SELECT s.payload::text AS payload FROM exam_order_rule_binding b
            JOIN exam_rule_snapshot s ON (s.tenant_id, s.id) = (b.tenant_id, b.rule_ref)
            WHERE b.tenant_id = ? AND b.order_id = ? AND b.revision = ? AND b.item_id = ?
            """, tenantId, orderId, orderRev, itemId);
        if (snapRows.isEmpty()) return List.of();
        var timing = DelayImpactDetector.parseFrozenRuleTiming((String) snapRows.getFirst().get("payload"),
            (int) Math.max(1L, Duration.between(ps, pe).getSeconds()));

        var bounds = new ArrayList<SubjectBound>();
        bounds.add(new SubjectBound("PATIENT", patId, pu, timing.patientAfter()));
        bounds.addAll(rrJdbc.query("""
            SELECT resource_kind, unit_id, upper(span) FROM resource_allocation
            WHERE tenant_id = ? AND hold_id = ? AND item_id = ? ORDER BY unit_id
            """, (rs, n) -> {
                int c = switch (rs.getString(1)) {
                    case "EQUIPMENT" -> timing.equipmentAfter();
                    case "STAFF" -> timing.staffAfter();
                    case "ROOM" -> timing.roomAfter();
                    default -> 0;
                };
                return new SubjectBound("UNIT", rs.getObject(2, UUID.class), rs.getObject(3, OffsetDateTime.class).toInstant(), c);
            }, tenantId, holdId, itemId));
        Instant asOf = en != null ? en : (cutoff.isBefore(st) ? st : cutoff);
        var td = FulfillmentTimeModel.derive(ps, timing.serviceDurationSeconds(), st, st, en, null, false, asOf, bounds);
        return td.extensions().stream()
            .map(ex -> new SubjectDelayExtension(ex.subjectKind(), ex.subjectId(),
                new TimeSpan(ex.extensionInterval().start(), ex.extensionInterval().end())))
            .toList();
    }

    private Set<UUID> findCollidingActiveGroupsInTx(JdbcTemplate txJdbc, UUID tenantId, UUID currentGroupId, ImpactAnalysisResult res) {
        var others = new TreeSet<UUID>();
        for (UUID apptId : res.hardAffectedAppointments()) {
            others.addAll(txJdbc.queryForList("""
                SELECT DISTINCT ii.group_id
                FROM incident_impact ii
                JOIN incident_group g ON (g.tenant_id, g.id) = (ii.tenant_id, ii.group_id)
                WHERE ii.tenant_id = ? AND ii.appointment_id = ? AND ii.group_id <> ?
                  AND ii.impact_class IN ('DIRECT', 'DEPENDENCY')
                  AND g.status <> 'SUPERSEDED' AND ii.generation = g.generation
                """, UUID.class, tenantId, apptId, currentGroupId));
        }
        // §12.3: Also detect hard same-unit half-open interval overlap across active groups' DIRECT/DEPENDENCY tasks
        var hardSet = new LinkedHashSet<UUID>();
        for (var d : res.directTasks()) hardSet.add(d.taskId());
        for (var h : res.dependencyTasks()) hardSet.add(h.taskId());
        var hardTaskIds = hardSet.toArray(UUID[]::new);
        if (hardTaskIds.length > 0) {
            others.addAll(txJdbc.query(con -> {
                var ps = con.prepareStatement("""
                    SELECT DISTINCT ii.group_id
                    FROM exam_task t1
                    JOIN resource_allocation ra1 ON (ra1.tenant_id, ra1.hold_id, ra1.item_id) = (t1.tenant_id, t1.hold_id, t1.item_id) AND ra1.active
                    JOIN resource_allocation ra2 ON ra2.tenant_id = ra1.tenant_id AND ra2.unit_id = ra1.unit_id AND ra2.active
                      AND ra2.span && ra1.span
                    JOIN exam_task t2 ON (t2.tenant_id, t2.hold_id, t2.item_id) = (ra2.tenant_id, ra2.hold_id, ra2.item_id)
                    JOIN incident_impact ii ON ii.tenant_id = t2.tenant_id AND ii.task_id = t2.id
                      AND ii.impact_class IN ('DIRECT', 'DEPENDENCY')
                    JOIN incident_group g ON (g.tenant_id, g.id) = (ii.tenant_id, ii.group_id)
                    WHERE t1.tenant_id = ? AND t1.id = ANY(?)
                      AND ii.group_id <> ? AND g.status <> 'SUPERSEDED' AND ii.generation = g.generation
                    """);
                ps.setObject(1, tenantId);
                ps.setArray(2, con.createArrayOf("uuid", hardTaskIds));
                ps.setObject(3, currentGroupId);
                return ps;
            }, (rs, n) -> rs.getObject(1, UUID.class)));
        }
        return others;
    }

    private void performGroupMergeInTx(JdbcTemplate txJdbc, UUID tenantId, UUID currentGroupId, Set<UUID> collidingGroups) {
        var allGroupIds = new ArrayList<UUID>(collidingGroups.size() + 1);
        allGroupIds.add(currentGroupId);
        allGroupIds.addAll(collidingGroups);
        allGroupIds.sort(Comparator.comparing(UUID::toString));
        UUID canonicalId = allGroupIds.getFirst();

        // Lock all groups in strict sorted UUID order inside tenant-root transaction
        for (UUID gid : allGroupIds) {
            txJdbc.queryForList("SELECT id FROM incident_group WHERE tenant_id = ? AND id = ? FOR UPDATE", tenantId, gid);
        }
        Instant now = CanonicalHoldPlan.truncateToMicros(
            txJdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
        var nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

        long newGen = txJdbc.queryForObject("""
            UPDATE incident_group
            SET status = 'OPEN', generation = generation + 1, input_digest = NULL, status_reason = 'MERGED_GROUPS', updated_at = ?
            WHERE tenant_id = ? AND id = ?
            RETURNING generation
            """, Long.class, nowOdt, tenantId, canonicalId);

        for (UUID gid : allGroupIds) {
            if (gid.equals(canonicalId)) continue;
            var movedIncidents = txJdbc.queryForList(
                "UPDATE incident SET group_id = ?, updated_at = ? WHERE tenant_id = ? AND group_id = ? RETURNING id",
                UUID.class, canonicalId, nowOdt, tenantId, gid);
            txJdbc.update("""
                UPDATE incident_group
                SET status = 'SUPERSEDED', superseded_by_group_id = ?, updated_at = ?
                WHERE tenant_id = ? AND id = ?
                """, canonicalId, nowOdt, tenantId, gid);
            txJdbc.update("""
                UPDATE recovery_work
                SET state = 'SUPERSEDED', lease_until = NULL, updated_at = ?
                WHERE tenant_id = ? AND group_id = ?
                """, nowOdt, tenantId, gid);
            for (UUID mid : movedIncidents) {
                txJdbc.update("""
                    INSERT INTO incident_event_log(tenant_id, id, incident_id, event_kind, reason, metadata, created_at)
                    VALUES (?, ?, ?, 'GROUP_MERGED', 'Merged into canonical recovery group', ?::jsonb, ?)
                    """, tenantId, UUID.randomUUID(), mid,
                    toJson(Map.of("fromGroupId", gid.toString(), "canonicalGroupId", canonicalId.toString(), "generation", newGen)), nowOdt);
            }
        }

        txJdbc.update("""
            UPDATE recovery_work
            SET target_generation = ?, state = 'READY', lease_until = NULL, attempt_count = 0,
                next_attempt_at = ?, cursor_task_id = NULL, pages_written = 0, last_error = NULL, updated_at = ?
            WHERE tenant_id = ? AND group_id = ?
            """, newGen, nowOdt, nowOdt, tenantId, canonicalId);

        outbox.append(tenantId.toString(),
            HoldEventEnvelope.incidentChangedEventId(tenantId, canonicalId, newGen, "GROUPS_MERGED"),
            HoldEventEnvelope.incidentChanged(tenantId, canonicalId, canonicalId, 1L, newGen, "GROUPS_MERGED", now));
    }

    private void scheduleRetryOrFail(ClaimedWork w, String errorMsg) {
        String err = errorMsg == null ? "unknown error" : errorMsg.substring(0, Math.min(480, errorMsg.length()));
        boolean terminal = w.attemptCount() >= MAX_ATTEMPTS;
        int delaySec = BACKOFF_SECONDS[Math.min(Math.max(0, w.attemptCount() - 1), BACKOFF_SECONDS.length - 1)];
        identity.withSystemTenantTransaction(w.tenantId(), txJdbc -> {
            if (terminal) {
                txJdbc.update("""
                    UPDATE recovery_work
                    SET state = 'FAILED', lease_until = NULL, last_error = ?, updated_at = clock_timestamp()
                    WHERE tenant_id = ? AND group_id = ? AND fence = ?
                    """, err, w.tenantId(), w.groupId(), w.fence());
                txJdbc.update("""
                    UPDATE incident_group
                    SET status = 'NEEDS_REVIEW', status_reason = ?, updated_at = clock_timestamp()
                    WHERE tenant_id = ? AND id = ? AND generation = ?
                    """, "WORKER_EXHAUSTED:" + err, w.tenantId(), w.groupId(), w.targetGeneration());
            } else {
                txJdbc.update("""
                    UPDATE recovery_work
                    SET state = 'READY', lease_until = NULL,
                        next_attempt_at = clock_timestamp() + (? * interval '1 second'),
                        last_error = ?, updated_at = clock_timestamp()
                    WHERE tenant_id = ? AND group_id = ? AND fence = ?
                    """, delaySec, err, w.tenantId(), w.groupId(), w.fence());
            }
            return null;
        });
    }

    private static String toJson(Object obj) {
        try { return MAPPER.writeValueAsString(obj); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
}
