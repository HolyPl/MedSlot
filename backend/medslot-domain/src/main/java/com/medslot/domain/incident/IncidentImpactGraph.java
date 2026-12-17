package com.medslot.domain.incident;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Pure domain algorithms for Module 7 (D-M07-01 §3 & §4):
 * - Direct impact set D (concrete unit overlap / overrun extension).
 * - Dependency impact set H via DAG adjacency, BFS, cycle detection, and topological ES/LS propagation.
 * - Soft potential-blocker set P and ordered bounded local scope expansion L0..Lk (never marks P as AT_RISK).
 * - Multi-incident coordination via Union-Find (path compression + union by size, canonical min UUID root)
 *   + half-open interval sweep-line + affected-appointment map (strict tenant isolation; touching endpoints
 *   and shared alternative resources never trigger spurious merges).
 * - Canonical length-prefixed SHA-256 recovery input digest covering full version vectors.
 */
public final class IncidentImpactGraph {

    private IncidentImpactGraph() {}

    public enum ImpactClass { DIRECT, DEPENDENCY, POTENTIAL_BLOCKER }

    public enum ScopeStatus { INPUT_READY, TRUNCATED, INCOMPLETE, NEEDS_REVIEW }

    public record TimeSpan(Instant start, Instant end) {
        public TimeSpan {
            Objects.requireNonNull(start, "start");
            Objects.requireNonNull(end, "end");
            if (!start.isBefore(end)) {
                throw new IllegalArgumentException("half-open TimeSpan requires start < end");
            }
        }
        public boolean overlaps(TimeSpan other) {
            return this.start.isBefore(other.end) && other.start.isBefore(this.end);
        }
        public boolean overlapsRightOpen(Instant from, Instant toOrNull) {
            if (toOrNull == null) {
                return this.end.isAfter(from);
            }
            return this.start.isBefore(toOrNull) && from.isBefore(this.end);
        }
    }

    public record ResourceSpan(UUID unitId, UUID parentResourceId, String resourceKind, TimeSpan span) {}

    public record TaskNode(
        UUID taskId,
        UUID appointmentId,
        UUID tenantId,
        UUID departmentId,
        UUID patientId,
        UUID itemId,
        String status,
        long taskVersion,
        long appointmentVersion,
        TimeSpan serviceSpan,
        TimeSpan patientSpan,
        List<ResourceSpan> unitSpans,
        Instant actualEnd,
        boolean frozen,
        List<UUID> alternativeParentIds
    ) {
        public boolean isMutableScheduled() {
            return !frozen && ("SCHEDULED".equals(status) || "WAITING".equals(status));
        }
    }

    public record DagEdge(UUID prereqTaskId, UUID succTaskId, long minGapSeconds) {}

    public record SubjectDelayExtension(String subjectKind, UUID subjectId, TimeSpan extensionSpan) {}

    public record IncidentFact(
        UUID incidentId,
        UUID tenantId,
        String kind,
        UUID sourceResourceId,
        String sourceResourceKind,
        UUID sourceTaskId,
        long factVersion,
        Instant effectiveFrom,
        Instant effectiveTo,
        Set<UUID> blockedUnitIds,
        List<SubjectDelayExtension> delayExtensions
    ) {}

    public record ScopeBudget(
        int maxLayers,
        int maxNewAppointmentsPerLayer,
        int maxTotalTasks,
        int hardMaxDirectTasks,
        int hardMaxDependencyTasks
    ) {
        public static ScopeBudget defaults() {
            return new ScopeBudget(2, 16, 128, 256, 256);
        }
    }

    public record ImpactedTask(
        UUID taskId,
        UUID appointmentId,
        UUID departmentId,
        ImpactClass impactClass,
        int hopDepth,
        Instant earliestStart,
        Instant latestStart,
        List<String> reasons
    ) {}

    public record ImpactAnalysisResult(
        ScopeStatus status,
        String statusReason,
        List<ImpactedTask> directTasks,
        List<ImpactedTask> dependencyTasks,
        List<ImpactedTask> potentialBlockers,
        Set<UUID> hardAffectedAppointments,
        Set<UUID> localScopeAppointments,
        Map<UUID, List<TimeSpan>> affectedUnitSpans,
        int layersExpanded,
        boolean cycleDetected
    ) {
        public List<ImpactedTask> allImpacts() {
            var all = new ArrayList<ImpactedTask>(directTasks.size() + dependencyTasks.size() + potentialBlockers.size());
            all.addAll(directTasks);
            all.addAll(dependencyTasks);
            all.addAll(potentialBlockers);
            return List.copyOf(all);
        }
    }

    public record IncidentCoordInput(
        UUID incidentId,
        UUID tenantId,
        Set<UUID> affectedAppointmentIds,
        Map<UUID, List<TimeSpan>> affectedUnitSpans
    ) {}

    public record CoordinatedGroup(
        UUID tenantId,
        UUID canonicalRootIncidentId,
        List<UUID> memberIncidentIds
    ) {}

    /**
     * Evaluates D (Direct), H (Dependency + ES/LS), P (Potential Blockers), and bounded local scope L0..Lk
     * for one or more incidents belonging to the same tenant.
     */
    public static ImpactAnalysisResult analyze(
        UUID tenantId,
        List<IncidentFact> incidents,
        List<TaskNode> allTasks,
        List<DagEdge> dagEdges,
        ScopeBudget budget
    ) {
        Objects.requireNonNull(tenantId, "tenantId");
        ScopeBudget b = budget == null ? ScopeBudget.defaults() : budget;

        // Filter strictly by tenantId
        var tenantTasks = new LinkedHashMap<UUID, TaskNode>();
        var tasksByAppt = new HashMap<UUID, List<TaskNode>>();
        for (TaskNode t : allTasks) {
            if (!tenantId.equals(t.tenantId())) continue;
            tenantTasks.put(t.taskId(), t);
            tasksByAppt.computeIfAbsent(t.appointmentId(), k -> new ArrayList<>()).add(t);
        }

        // 1. Direct Impact Set D
        var directReasons = new LinkedHashMap<UUID, TreeSet<String>>();
        var affectedUnitSpans = new HashMap<UUID, List<TimeSpan>>();

        for (IncidentFact inc : incidents) {
            if (!tenantId.equals(inc.tenantId())) continue;
            if ("EXAM_OVERRUN".equals(inc.kind())) {
                for (SubjectDelayExtension ext : inc.delayExtensions()) {
                    if ("UNIT".equals(ext.subjectKind())) {
                        affectedUnitSpans.computeIfAbsent(ext.subjectId(), k -> new ArrayList<>()).add(ext.extensionSpan());
                    }
                    for (TaskNode t : tenantTasks.values()) {
                        if (!t.isMutableScheduled()) continue;
                        if (t.taskId().equals(inc.sourceTaskId())) continue;
                        if ("PATIENT".equals(ext.subjectKind())) {
                            if (t.patientId().equals(ext.subjectId()) && t.patientSpan().overlaps(ext.extensionSpan())) {
                                directReasons.computeIfAbsent(t.taskId(), k -> new TreeSet<>())
                                    .add("DIRECT_OVERRUN:" + inc.incidentId() + ":PATIENT:" + ext.subjectId());
                            }
                        } else if ("UNIT".equals(ext.subjectKind())) {
                            for (ResourceSpan rs : t.unitSpans()) {
                                if (rs.unitId().equals(ext.subjectId()) && rs.span().overlaps(ext.extensionSpan())) {
                                    directReasons.computeIfAbsent(t.taskId(), k -> new TreeSet<>())
                                        .add("DIRECT_OVERRUN:" + inc.incidentId() + ":UNIT:" + rs.unitId());
                                }
                            }
                        }
                    }
                }
            } else {
                // EQUIPMENT_FAILURE or STAFF_UNAVAILABLE
                for (TaskNode t : tenantTasks.values()) {
                    if (!t.isMutableScheduled()) continue;
                    for (ResourceSpan rs : t.unitSpans()) {
                        if (inc.blockedUnitIds().contains(rs.unitId())
                            && rs.span().overlapsRightOpen(inc.effectiveFrom(), inc.effectiveTo())) {
                            directReasons.computeIfAbsent(t.taskId(), k -> new TreeSet<>())
                                .add("DIRECT_RESOURCE_BLOCK:" + inc.incidentId() + ":" + rs.unitId());
                            affectedUnitSpans.computeIfAbsent(rs.unitId(), k -> new ArrayList<>()).add(rs.span());
                        }
                    }
                }
            }
        }

        if (directReasons.size() > b.hardMaxDirectTasks()) {
            return new ImpactAnalysisResult(
                ScopeStatus.INCOMPLETE, "HARD_DIRECT_OVERFLOW:" + directReasons.size(),
                List.of(), List.of(), List.of(), Set.of(), Set.of(), Map.of(), 0, false);
        }

        // 2. Build forward & reverse DAG adjacency strictly within tenantTasks
        var fwd = new HashMap<UUID, List<DagEdge>>();
        var rev = new HashMap<UUID, List<DagEdge>>();
        for (DagEdge e : dagEdges) {
            if (!tenantTasks.containsKey(e.prereqTaskId()) || !tenantTasks.containsKey(e.succTaskId())) continue;
            fwd.computeIfAbsent(e.prereqTaskId(), k -> new ArrayList<>()).add(e);
            rev.computeIfAbsent(e.succTaskId(), k -> new ArrayList<>()).add(e);
        }

        // 3. BFS from D to compute Dependency Impact Set H (skipping immutable/completed/in-service tasks)
        var depReasons = new LinkedHashMap<UUID, TreeSet<String>>();
        var hopDepth = new HashMap<UUID, Integer>();
        var queue = new ArrayDeque<UUID>();
        for (UUID dId : directReasons.keySet()) {
            hopDepth.put(dId, 0);
            queue.add(dId);
        }
        while (!queue.isEmpty()) {
            UUID u = queue.poll();
            int depth = hopDepth.get(u);
            for (DagEdge e : fwd.getOrDefault(u, List.of())) {
                UUID v = e.succTaskId();
                TaskNode vNode = tenantTasks.get(v);
                if (vNode == null || !vNode.isMutableScheduled()) continue;
                if (!directReasons.containsKey(v)) {
                    depReasons.computeIfAbsent(v, k -> new TreeSet<>()).add("DAG_SUCCESSOR_OF:" + u);
                }
                if (!hopDepth.containsKey(v)) {
                    hopDepth.put(v, depth + 1);
                    queue.add(v);
                }
            }
        }

        if (depReasons.size() > b.hardMaxDependencyTasks()) {
            return new ImpactAnalysisResult(
                ScopeStatus.INCOMPLETE, "HARD_DEPENDENCY_OVERFLOW:" + depReasons.size(),
                List.of(), List.of(), List.of(), Set.of(), Set.of(), Map.of(), 0, false);
        }

        // Collect all tasks of hard-affected appointments to verify DAG acyclicity and propagate ES/LS
        var hardAffectedAppts = new TreeSet<UUID>();
        for (UUID tid : directReasons.keySet()) hardAffectedAppts.add(tenantTasks.get(tid).appointmentId());
        for (UUID tid : depReasons.keySet()) hardAffectedAppts.add(tenantTasks.get(tid).appointmentId());

        var subgraphNodes = new LinkedHashSet<UUID>();
        for (UUID apptId : hardAffectedAppts) {
            for (TaskNode t : tasksByAppt.getOrDefault(apptId, List.of())) {
                subgraphNodes.add(t.taskId());
            }
        }

        // Kahn's topological sort for cycle detection + ES / LS propagation
        var inDeg = new HashMap<UUID, Integer>();
        for (UUID n : subgraphNodes) inDeg.put(n, 0);
        for (UUID u : subgraphNodes) {
            for (DagEdge e : fwd.getOrDefault(u, List.of())) {
                if (subgraphNodes.contains(e.succTaskId())) {
                    inDeg.merge(e.succTaskId(), 1, Integer::sum);
                }
            }
        }
        var topoQueue = new ArrayDeque<UUID>();
        for (var e : inDeg.entrySet()) {
            if (e.getValue() == 0) topoQueue.add(e.getKey());
        }
        var topoOrder = new ArrayList<UUID>(subgraphNodes.size());
        while (!topoQueue.isEmpty()) {
            UUID u = topoQueue.poll();
            topoOrder.add(u);
            for (DagEdge e : fwd.getOrDefault(u, List.of())) {
                UUID v = e.succTaskId();
                if (!subgraphNodes.contains(v)) continue;
                int nd = inDeg.merge(v, -1, Integer::sum);
                if (nd == 0) topoQueue.add(v);
            }
        }
        boolean cycleDetected = topoOrder.size() < subgraphNodes.size();

        var earliestStart = new HashMap<UUID, Instant>();
        var latestStart = new HashMap<UUID, Instant>();
        if (!cycleDetected) {
            // Forward ES pass
            for (UUID u : topoOrder) {
                TaskNode un = tenantTasks.get(u);
                Instant es = un.serviceSpan().start();
                for (DagEdge e : rev.getOrDefault(u, List.of())) {
                    TaskNode pn = tenantTasks.get(e.prereqTaskId());
                    if (pn == null) continue;
                    Instant predEnd;
                    if (pn.actualEnd() != null) {
                        predEnd = pn.actualEnd();
                    } else {
                        Instant pEs = earliestStart.getOrDefault(pn.taskId(), pn.serviceSpan().start());
                        Duration dur = Duration.between(pn.serviceSpan().start(), pn.serviceSpan().end());
                        predEnd = pEs.plus(dur);
                    }
                    Instant req = predEnd.plusSeconds(Math.max(0L, e.minGapSeconds()));
                    if (req.isAfter(es)) es = req;
                }
                earliestStart.put(u, es);
            }
            // Reverse LS pass (bounded by 24h recovery horizon or successor LS)
            for (int i = topoOrder.size() - 1; i >= 0; i--) {
                UUID u = topoOrder.get(i);
                TaskNode un = tenantTasks.get(u);
                Duration dur = Duration.between(un.serviceSpan().start(), un.serviceSpan().end());
                Instant ls = un.serviceSpan().start().plusSeconds(86400);
                for (DagEdge e : fwd.getOrDefault(u, List.of())) {
                    UUID v = e.succTaskId();
                    if (!subgraphNodes.contains(v)) continue;
                    Instant vLs = latestStart.get(v);
                    if (vLs != null) {
                        Instant bound = vLs.minusSeconds(Math.max(0L, e.minGapSeconds())).minus(dur);
                        if (bound.isBefore(ls)) ls = bound;
                    }
                }
                latestStart.put(u, ls);
            }
        }

        // Also record affectedUnitSpans for D U H
        var hardTaskIds = new LinkedHashSet<UUID>();
        hardTaskIds.addAll(directReasons.keySet());
        hardTaskIds.addAll(depReasons.keySet());
        for (UUID tid : hardTaskIds) {
            TaskNode tn = tenantTasks.get(tid);
            for (ResourceSpan rs : tn.unitSpans()) {
                affectedUnitSpans.computeIfAbsent(rs.unitId(), k -> new ArrayList<>()).add(rs.span());
            }
        }

        // 4. Bounded local expansion L0 -> Lk+1 for soft Potential Blockers P (never marked AT_RISK!)
        var scopeTasks = new LinkedHashSet<UUID>(hardTaskIds);
        var scopeAppts = new TreeSet<UUID>(hardAffectedAppts);
        var potentialReasons = new LinkedHashMap<UUID, TreeSet<String>>();
        var potentialHop = new HashMap<UUID, Integer>();
        var frontier = new LinkedHashSet<UUID>(hardTaskIds);

        boolean truncated = false;
        String truncReason = null;
        int layersExpanded = 0;

        // Deterministic candidate list ordered by (serviceSpan.start, taskId::text)
        var orderedCandidates = new ArrayList<TaskNode>();
        for (TaskNode t : tenantTasks.values()) {
            if (t.isMutableScheduled()) orderedCandidates.add(t);
        }
        orderedCandidates.sort(Comparator.comparing((TaskNode t) -> t.serviceSpan().start())
            .thenComparing(t -> t.taskId().toString()));

        for (int layer = 1; layer <= b.maxLayers() && !frontier.isEmpty(); layer++) {
            // Collect unit -> envelope spans & patient -> spans from current frontier
            var frontierUnitSpans = new HashMap<UUID, List<TimeSpan>>();
            var frontierPatients = new HashMap<UUID, List<TimeSpan>>();
            for (UUID ftId : frontier) {
                TaskNode ft = tenantTasks.get(ftId);
                frontierPatients.computeIfAbsent(ft.patientId(), k -> new ArrayList<>()).add(ft.patientSpan());
                for (ResourceSpan rs : ft.unitSpans()) {
                    frontierUnitSpans.computeIfAbsent(rs.unitId(), k -> new ArrayList<>()).add(rs.span());
                }
            }

            var nextFrontier = new LinkedHashSet<UUID>();
            var newApptsThisLayer = new HashSet<UUID>();
            for (TaskNode cand : orderedCandidates) {
                if (scopeTasks.contains(cand.taskId())) continue;
                var reasons = new TreeSet<String>();
                // Check concrete unit overlap (or touching-within-window? strictly overlapping [start, end)!)
                for (ResourceSpan rs : cand.unitSpans()) {
                    for (TimeSpan fs : frontierUnitSpans.getOrDefault(rs.unitId(), List.of())) {
                        if (rs.span().overlaps(fs)) {
                            reasons.add("POTENTIAL_UNIT_BLOCKER:" + rs.unitId());
                            break;
                        }
                    }
                }
                for (TimeSpan ps : frontierPatients.getOrDefault(cand.patientId(), List.of())) {
                    if (cand.patientSpan().overlaps(ps)) {
                        reasons.add("POTENTIAL_PATIENT_BLOCKER:" + cand.patientId());
                        break;
                    }
                }
                if (reasons.isEmpty()) continue;

                boolean isNewAppt = !scopeAppts.contains(cand.appointmentId()) && !newApptsThisLayer.contains(cand.appointmentId());
                if (isNewAppt && newApptsThisLayer.size() >= b.maxNewAppointmentsPerLayer()) {
                    truncated = true;
                    truncReason = "TRUNCATED_LAYER_APPT_BUDGET:layer=" + layer;
                    break;
                }
                if (scopeTasks.size() >= b.maxTotalTasks()) {
                    truncated = true;
                    truncReason = "TRUNCATED_TOTAL_TASK_BUDGET:max=" + b.maxTotalTasks();
                    break;
                }
                scopeTasks.add(cand.taskId());
                if (isNewAppt) newApptsThisLayer.add(cand.appointmentId());
                scopeAppts.add(cand.appointmentId());
                potentialReasons.put(cand.taskId(), reasons);
                potentialHop.put(cand.taskId(), layer);
                nextFrontier.add(cand.taskId());
            }
            if (!nextFrontier.isEmpty()) layersExpanded = layer;
            frontier = nextFrontier;
            if (truncated) break;
        }

        // Build deterministic sorted output lists
        var dList = buildImpactedList(directReasons, tenantTasks, ImpactClass.DIRECT, hopDepth, earliestStart, latestStart);
        var hList = buildImpactedList(depReasons, tenantTasks, ImpactClass.DEPENDENCY, hopDepth, earliestStart, latestStart);
        var pList = buildImpactedList(potentialReasons, tenantTasks, ImpactClass.POTENTIAL_BLOCKER, potentialHop, earliestStart, latestStart);

        ScopeStatus finalStatus;
        String finalReason;
        if (cycleDetected) {
            finalStatus = ScopeStatus.NEEDS_REVIEW;
            finalReason = "NEEDS_REVIEW_DAG_CYCLE";
        } else if (truncated) {
            finalStatus = ScopeStatus.TRUNCATED;
            finalReason = truncReason;
        } else {
            finalStatus = ScopeStatus.INPUT_READY;
            finalReason = "OK";
        }

        return new ImpactAnalysisResult(
            finalStatus, finalReason,
            dList, hList, pList,
            Collections.unmodifiableSet(hardAffectedAppts),
            Collections.unmodifiableSet(scopeAppts),
            Collections.unmodifiableMap(affectedUnitSpans),
            layersExpanded, cycleDetected);
    }

    private static List<ImpactedTask> buildImpactedList(
        Map<UUID, TreeSet<String>> reasonMap,
        Map<UUID, TaskNode> tasks,
        ImpactClass cls,
        Map<UUID, Integer> depthMap,
        Map<UUID, Instant> esMap,
        Map<UUID, Instant> lsMap
    ) {
        var list = new ArrayList<ImpactedTask>(reasonMap.size());
        for (var e : reasonMap.entrySet()) {
            TaskNode t = tasks.get(e.getKey());
            list.add(new ImpactedTask(
                t.taskId(), t.appointmentId(), t.departmentId(), cls,
                depthMap.getOrDefault(t.taskId(), 0),
                esMap.getOrDefault(t.taskId(), t.serviceSpan().start()),
                lsMap.getOrDefault(t.taskId(), t.serviceSpan().start().plusSeconds(86400)),
                List.copyOf(e.getValue())));
        }
        list.sort(Comparator.comparing((ImpactedTask it) -> tasks.get(it.taskId()).serviceSpan().start())
            .thenComparing(it -> it.taskId().toString()));
        return List.copyOf(list);
    }

    /**
     * Multi-incident coordination (D-M07-01 §4):
     * Union-Find (path compression + union by size, canonical min UUID root)
     * + affected-appointment map + half-open sweep-line over concrete unit spans.
     * Strict tenant isolation; touching endpoints and shared alternative resources NEVER merge.
     */
    public static List<CoordinatedGroup> coordinate(List<IncidentCoordInput> inputs) {
        if (inputs == null || inputs.isEmpty()) return List.of();
        int n = inputs.size();
        // Sort deterministically by (tenantId::text, incidentId::text) so output is order-independent
        var sorted = new ArrayList<>(inputs);
        sorted.sort(Comparator.comparing((IncidentCoordInput i) -> i.tenantId().toString())
            .thenComparing(i -> i.incidentId().toString()));

        int[] parent = new int[n];
        int[] size = new int[n];
        for (int i = 0; i < n; i++) {
            parent[i] = i;
            size[i] = 1;
        }

        // 1. Shared affected appointment within same tenant
        record TenantKey(UUID tenantId, UUID entityId) {}
        var apptFirst = new HashMap<TenantKey, Integer>();
        for (int i = 0; i < n; i++) {
            var in = sorted.get(i);
            for (UUID apptId : in.affectedAppointmentIds()) {
                var key = new TenantKey(in.tenantId(), apptId);
                Integer prev = apptFirst.putIfAbsent(key, i);
                if (prev != null) union(parent, size, prev, i);
            }
        }

        // 2. Half-open sweep-line per (tenantId, concrete unitId)
        record SweepItem(Instant start, Instant end, int idx) {}
        var unitBuckets = new HashMap<TenantKey, List<SweepItem>>();
        for (int i = 0; i < n; i++) {
            var in = sorted.get(i);
            for (var e : in.affectedUnitSpans().entrySet()) {
                var key = new TenantKey(in.tenantId(), e.getKey());
                var bucket = unitBuckets.computeIfAbsent(key, k -> new ArrayList<>());
                for (TimeSpan ts : e.getValue()) {
                    bucket.add(new SweepItem(ts.start(), ts.end(), i));
                }
            }
        }
        for (var bucket : unitBuckets.values()) {
            if (bucket.size() < 2) continue;
            bucket.sort(Comparator.comparing(SweepItem::start).thenComparing(SweepItem::end));
            Instant maxEnd = bucket.getFirst().end();
            int activeIdx = bucket.getFirst().idx();
            for (int j = 1; j < bucket.size(); j++) {
                var cur = bucket.get(j);
                // Strictly < (isBefore): half-open touching endpoints [a, b) and [b, c) do NOT overlap!
                if (cur.start().isBefore(maxEnd)) {
                    union(parent, size, activeIdx, cur.idx());
                    if (cur.end().isAfter(maxEnd)) {
                        maxEnd = cur.end();
                        activeIdx = cur.idx();
                    }
                } else {
                    maxEnd = cur.end();
                    activeIdx = cur.idx();
                }
            }
        }

        // Group by Union-Find root; canonical root = lexicographically smallest incidentId::text
        var byRoot = new LinkedHashMap<Integer, List<IncidentCoordInput>>();
        for (int i = 0; i < n; i++) {
            int r = find(parent, i);
            byRoot.computeIfAbsent(r, k -> new ArrayList<>()).add(sorted.get(i));
        }

        var result = new ArrayList<CoordinatedGroup>(byRoot.size());
        for (var members : byRoot.values()) {
            UUID tid = members.getFirst().tenantId();
            var ids = members.stream().map(IncidentCoordInput::incidentId)
                .sorted(Comparator.comparing(UUID::toString)).toList();
            result.add(new CoordinatedGroup(tid, ids.getFirst(), ids));
        }
        result.sort(Comparator.comparing((CoordinatedGroup g) -> g.tenantId().toString())
            .thenComparing(g -> g.canonicalRootIncidentId().toString()));
        return List.copyOf(result);
    }

    private static int find(int[] parent, int x) {
        while (parent[x] != x) {
            parent[x] = parent[parent[x]];
            x = parent[x];
        }
        return x;
    }

    private static void union(int[] parent, int[] size, int a, int b) {
        int ra = find(parent, a), rb = find(parent, b);
        if (ra == rb) return;
        if (size[ra] < size[rb]) {
            parent[ra] = rb;
            size[rb] += size[ra];
        } else {
            parent[rb] = ra;
            size[ra] += size[rb];
        }
    }

    /**
     * Canonical length-prefixed SHA-256 recovery input digest covering full version vectors
     * (absent version rows must be explicitly included as 0 by caller).
     */
    public static String computeInputDigest(
        UUID tenantId,
        UUID groupId,
        long generation,
        ScopeStatus scopeStatus,
        Map<String, Long> incidentVersions,
        Map<String, Long> resourceVersions,
        Map<String, Long> appointmentVersions,
        Map<String, Long> taskVersions,
        Map<String, Long> occupancyDayVersions,
        Map<String, Long> usageSubjectVersions,
        List<ImpactedTask> impacts
    ) {
        var sb = new StringBuilder(512);
        appendField(sb, "V1_RECOVERY_INPUT");
        appendField(sb, tenantId.toString());
        appendField(sb, groupId.toString());
        appendField(sb, Long.toString(generation));
        appendField(sb, scopeStatus.name());
        appendVersionMap(sb, "INC", incidentVersions);
        appendVersionMap(sb, "RES", resourceVersions);
        appendVersionMap(sb, "APPT", appointmentVersions);
        appendVersionMap(sb, "TASK", taskVersions);
        appendVersionMap(sb, "OCC", occupancyDayVersions);
        appendVersionMap(sb, "USG", usageSubjectVersions);
        var sortedImpacts = new ArrayList<>(impacts);
        sortedImpacts.sort(Comparator.comparing((ImpactedTask it) -> it.impactClass().name())
            .thenComparing(it -> it.taskId().toString()));
        appendField(sb, "IMPACTS:" + sortedImpacts.size());
        for (var it : sortedImpacts) {
            appendField(sb, it.impactClass().name() + "|" + it.taskId() + "|" + it.appointmentId()
                + "|" + it.hopDepth() + "|" + it.earliestStart() + "|" + it.latestStart());
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            var hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static void appendVersionMap(StringBuilder sb, String tag, Map<String, Long> map) {
        var sorted = new TreeMap<String, Long>();
        if (map != null) sorted.putAll(map);
        appendField(sb, tag + ":" + sorted.size());
        for (var e : sorted.entrySet()) {
            appendField(sb, e.getKey() + "=" + e.getValue());
        }
    }

    private static void appendField(StringBuilder sb, String value) {
        sb.append(value.length()).append(':').append(value).append('|');
    }
}
