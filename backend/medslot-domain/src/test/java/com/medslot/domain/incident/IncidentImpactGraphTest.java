package com.medslot.domain.incident;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.incident.IncidentImpactGraph.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * Independent brute-force oracle for D-M07-01 §5 (seed=70701, 1,200 randomized graphs + targeted edge cases):
 * - Direct impact D vs independent full O(N*M) interval enumeration.
 * - Dependency impact H vs independent fixed-point transitive closure (does NOT share production BFS/Kahn).
 * - Multi-incident coordination vs independent O(K^2) adjacency-matrix connected components.
 * - Verifies shuffled order invariance, touching endpoints, cross-midnight, transitive A-B-C,
 *   shared alternative non-merge, cross-tenant same-UUID isolation, DAG cycles, frozen/completed protection,
 *   budget truncation, and canonical digest sensitivity.
 */
class IncidentImpactGraphTest {

    private static final Instant BASE = Instant.parse("2026-12-20T22:00:00Z"); // crosses midnight into Dec 21!

    @Test
    void randomizedOracle_1200Cases_seed70701() {
        var rng = new Random(70701L);
        int totalDirectMatches = 0, totalDepMatches = 0, totalCoordMatches = 0;

        for (int trial = 0; trial < 1200; trial++) {
            UUID tid = UUID.nameUUIDFromBytes(("tenant-" + (trial % 3)).getBytes());
            UUID otherTid = UUID.nameUUIDFromBytes(("other-tenant-" + (trial % 3)).getBytes());
            UUID dept = UUID.nameUUIDFromBytes(("dept-" + (trial % 2)).getBytes());

            int numUnits = 2 + rng.nextInt(5);
            var units = new ArrayList<UUID>(numUnits);
            for (int u = 0; u < numUnits; u++) units.add(new UUID(0L, 1000L + u));

            int numAppts = 3 + rng.nextInt(7);
            var tasks = new ArrayList<TaskNode>();
            var edges = new ArrayList<DagEdge>();

            for (int a = 0; a < numAppts; a++) {
                UUID apptId = new UUID(trial, 2000L + a);
                UUID patId = new UUID(trial, 3000L + a);
                int chainLen = 1 + rng.nextInt(3);
                UUID prevTaskId = null;
                long curOffset = rng.nextInt(180) * 60L; // spans 22:00..01:00+ (cross-midnight!)
                for (int c = 0; c < chainLen; c++) {
                    UUID taskId = new UUID(trial * 100L + a, 4000L + c);
                    long dur = (10 + rng.nextInt(25)) * 60L;
                    Instant s = BASE.plusSeconds(curOffset);
                    Instant e = s.plusSeconds(dur);
                    UUID u1 = units.get(rng.nextInt(numUnits));
                    var span = new TimeSpan(s, e);
                    boolean isFrozen = rng.nextInt(8) == 0;
                    String status = isFrozen ? (rng.nextBoolean() ? "COMPLETED" : "IN_SERVICE") : "SCHEDULED";
                    tasks.add(new TaskNode(taskId, apptId, tid, dept, patId, taskId, status, 1L, 1L,
                        span, span, List.of(new ResourceSpan(u1, u1, "EQUIPMENT", span)),
                        isFrozen ? e : null, isFrozen, List.of()));
                    if (prevTaskId != null) {
                        edges.add(new DagEdge(prevTaskId, taskId, rng.nextInt(4) * 60L));
                    }
                    prevTaskId = taskId;
                    curOffset += dur + rng.nextInt(15) * 60L;
                }
            }
            // Inject a cross-tenant decoy task sharing the same unit UUID
            UUID decoyId = new UUID(trial, 99999L);
            var decoySpan = new TimeSpan(BASE, BASE.plusSeconds(3600));
            tasks.add(new TaskNode(decoyId, decoyId, otherTid, dept, decoyId, decoyId, "SCHEDULED", 1L, 1L,
                decoySpan, decoySpan, List.of(new ResourceSpan(units.getFirst(), units.getFirst(), "EQUIPMENT", decoySpan)),
                null, false, List.of()));

            // Create 1..3 incidents
            int numInc = 1 + rng.nextInt(3);
            var incidents = new ArrayList<IncidentFact>(numInc);
            var coordInputs = new ArrayList<IncidentCoordInput>(numInc);
            for (int k = 0; k < numInc; k++) {
                UUID incId = new UUID(trial, 5000L + k);
                UUID blkUnit = units.get(rng.nextInt(numUnits));
                Instant effFrom = BASE.plusSeconds(rng.nextInt(180) * 60L);
                Instant effTo = rng.nextBoolean() ? null : effFrom.plusSeconds((15 + rng.nextInt(90)) * 60L);
                var inc = new IncidentFact(incId, tid, "EQUIPMENT_FAILURE", blkUnit, "EQUIPMENT", null,
                    1L, effFrom, effTo, Set.of(blkUnit), List.of());
                incidents.add(inc);

                // Analyze single incident and compare D & H against independent brute-force oracle
                var res = IncidentImpactGraph.analyze(tid, List.of(inc), tasks, edges, ScopeBudget.defaults());
                assertEquals(ScopeStatus.INPUT_READY, res.status(), "trial=" + trial);

                Set<UUID> oracleD = bruteForceDirect(tid, inc, tasks);
                Set<UUID> prodD = new HashSet<>();
                res.directTasks().forEach(it -> prodD.add(it.taskId()));
                assertEquals(oracleD, prodD, "Direct set D mismatch on trial=" + trial);
                totalDirectMatches++;

                Set<UUID> oracleH = bruteForceDependency(tid, oracleD, tasks, edges);
                Set<UUID> prodH = new HashSet<>();
                res.dependencyTasks().forEach(it -> prodH.add(it.taskId()));
                assertEquals(oracleH, prodH, "Dependency set H mismatch on trial=" + trial);
                totalDepMatches++;

                // Cross-tenant decoy must NEVER appear
                assertFalse(prodD.contains(decoyId));
                assertFalse(prodH.contains(decoyId));

                coordInputs.add(new IncidentCoordInput(incId, tid, res.hardAffectedAppointments(), res.affectedUnitSpans()));
            }

            // Compare Union-Find + Sweep-line coordination against independent O(K^2) brute-force connected components
            var prodGroups = IncidentImpactGraph.coordinate(coordInputs);
            var oracleGroups = bruteForceCoordinate(coordInputs);
            assertEquals(oracleGroups, prodGroups, "Coordination mismatch on trial=" + trial);

            // Shuffle order invariance
            var shuffled = new ArrayList<>(coordInputs);
            Collections.shuffle(shuffled, rng);
            assertEquals(prodGroups, IncidentImpactGraph.coordinate(shuffled),
                "Coordination must be invariant under report order permutation on trial=" + trial);
            totalCoordMatches++;
        }
        System.out.printf("D07_01_PURE_GRAPH_ORACLE_PASS: trials=1200 directMatches=%d depMatches=%d coordMatches=%d%n",
            totalDirectMatches, totalDepMatches, totalCoordMatches);
    }

    @Test
    void edgeCases_touchingEndpoints_transitiveABC_sharedAltNonMerge_cycle_budget_and_digest() {
        UUID tid = UUID.randomUUID(), tid2 = UUID.randomUUID(), dept = UUID.randomUUID();
        UUID u1 = UUID.randomUUID(), u2 = UUID.randomUUID(), altU = UUID.randomUUID();

        // 1. Touching half-open endpoints [23:00, 00:00) and [00:00, 01:00) must NOT merge!
        UUID inc1 = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID inc2 = UUID.fromString("00000000-0000-0000-0000-000000000002");
        UUID inc3 = UUID.fromString("00000000-0000-0000-0000-000000000003");
        Instant t23 = Instant.parse("2026-12-20T23:00:00Z");
        Instant t00 = Instant.parse("2026-12-21T00:00:00Z");
        Instant t01 = Instant.parse("2026-12-21T01:00:00Z");

        var touching = IncidentImpactGraph.coordinate(List.of(
            new IncidentCoordInput(inc1, tid, Set.of(UUID.randomUUID()), Map.of(u1, List.of(new TimeSpan(t23, t00)))),
            new IncidentCoordInput(inc2, tid, Set.of(UUID.randomUUID()), Map.of(u1, List.of(new TimeSpan(t00, t01))))
        ));
        assertEquals(2, touching.size(), "Touching half-open intervals [23:00,00:00) and [00:00,01:00) must NOT merge");

        // 2. Transitive A <-> B <-> C merge regardless of order; canonical root is min UUID (inc1)
        UUID sharedApptAB = UUID.randomUUID();
        var transA = new IncidentCoordInput(inc1, tid, Set.of(sharedApptAB), Map.of(u1, List.of(new TimeSpan(t23, t00))));
        var transB = new IncidentCoordInput(inc2, tid, Set.of(sharedApptAB), Map.of(u2, List.of(new TimeSpan(t23, t01))));
        var transC = new IncidentCoordInput(inc3, tid, Set.of(UUID.randomUUID()), Map.of(u2, List.of(new TimeSpan(t00, t01))));
        var mergedForward = IncidentImpactGraph.coordinate(List.of(transA, transB, transC));
        var mergedReverse = IncidentImpactGraph.coordinate(List.of(transC, transB, transA));
        assertEquals(1, mergedForward.size());
        assertEquals(inc1, mergedForward.getFirst().canonicalRootIncidentId());
        assertEquals(List.of(inc1, inc2, inc3), mergedForward.getFirst().memberIncidentIds());
        assertEquals(mergedForward, mergedReverse);

        // 3. Cross-tenant same incident UUID & unit UUID must NEVER merge
        var crossTenant = IncidentImpactGraph.coordinate(List.of(
            new IncidentCoordInput(inc1, tid, Set.of(sharedApptAB), Map.of(u1, List.of(new TimeSpan(t23, t01)))),
            new IncidentCoordInput(inc1, tid2, Set.of(sharedApptAB), Map.of(u1, List.of(new TimeSpan(t23, t01))))
        ));
        assertEquals(2, crossTenant.size(), "Cross-tenant incidents must NEVER merge");

        // 4. Shared alternative candidate resource does NOT cause merge (only concrete affected units/appts merge)
        var nonMergeAlt = IncidentImpactGraph.coordinate(List.of(
            new IncidentCoordInput(inc1, tid, Set.of(UUID.randomUUID()), Map.of(u1, List.of(new TimeSpan(t23, t00)))),
            new IncidentCoordInput(inc2, tid, Set.of(UUID.randomUUID()), Map.of(u2, List.of(new TimeSpan(t23, t00))))
        ));
        assertEquals(2, nonMergeAlt.size(), "Disjoint affected units with shared alt candidate must NOT merge");

        // 5. DAG Cycle -> NEEDS_REVIEW
        UUID apptCyc = UUID.randomUUID(), patCyc = UUID.randomUUID();
        UUID tc1 = UUID.randomUUID(), tc2 = UUID.randomUUID();
        var sp = new TimeSpan(t23, t00);
        var cycTasks = List.of(
            new TaskNode(tc1, apptCyc, tid, dept, patCyc, tc1, "SCHEDULED", 1L, 1L, sp, sp,
                List.of(new ResourceSpan(u1, u1, "EQUIPMENT", sp)), null, false, List.of(altU)),
            new TaskNode(tc2, apptCyc, tid, dept, patCyc, tc2, "SCHEDULED", 1L, 1L, sp, sp,
                List.of(new ResourceSpan(u2, u2, "EQUIPMENT", sp)), null, false, List.of(altU)));
        var cycEdges = List.of(new DagEdge(tc1, tc2, 0), new DagEdge(tc2, tc1, 0));
        var cycRes = IncidentImpactGraph.analyze(tid,
            List.of(new IncidentFact(inc1, tid, "EQUIPMENT_FAILURE", u1, "EQUIPMENT", null, 1L, t23, null, Set.of(u1), List.of())),
            cycTasks, cycEdges, ScopeBudget.defaults());
        assertEquals(ScopeStatus.NEEDS_REVIEW, cycRes.status());
        assertTrue(cycRes.cycleDetected());

        // 6. Budget truncation (maxNewAppointmentsPerLayer = 1) -> TRUNCATED
        UUID aDirect = UUID.randomUUID(), aPot1 = UUID.randomUUID(), aPot2 = UUID.randomUUID();
        UUID td = UUID.randomUUID(), tp1 = UUID.randomUUID(), tp2 = UUID.randomUUID();
        var budTasks = List.of(
            new TaskNode(td, aDirect, tid, dept, UUID.randomUUID(), td, "SCHEDULED", 1L, 1L, sp, sp,
                List.of(new ResourceSpan(u1, u1, "EQUIPMENT", sp), new ResourceSpan(u2, u2, "ROOM", sp)), null, false, List.of()),
            new TaskNode(tp1, aPot1, tid, dept, UUID.randomUUID(), tp1, "SCHEDULED", 1L, 1L, sp, sp,
                List.of(new ResourceSpan(u2, u2, "ROOM", sp)), null, false, List.of()),
            new TaskNode(tp2, aPot2, tid, dept, UUID.randomUUID(), tp2, "SCHEDULED", 1L, 1L, sp, sp,
                List.of(new ResourceSpan(u2, u2, "ROOM", sp)), null, false, List.of()));
        var truncRes = IncidentImpactGraph.analyze(tid,
            List.of(new IncidentFact(inc1, tid, "EQUIPMENT_FAILURE", u1, "EQUIPMENT", null, 1L, t23, null, Set.of(u1), List.of())),
            budTasks, List.of(), new ScopeBudget(2, 1, 128, 256, 256));
        assertEquals(ScopeStatus.TRUNCATED, truncRes.status());
        assertEquals(1, truncRes.potentialBlockers().size());

        // 7. Canonical digest sensitivity (generation / absent-row=0 vs 1 / version change)
        String d1 = IncidentImpactGraph.computeInputDigest(tid, inc1, 1L, ScopeStatus.INPUT_READY,
            Map.of("i1", 1L), Map.of("r1", 2L), Map.of(), Map.of(), Map.of("occ1", 0L), Map.of(), List.of());
        String d2 = IncidentImpactGraph.computeInputDigest(tid, inc1, 2L, ScopeStatus.INPUT_READY,
            Map.of("i1", 1L), Map.of("r1", 2L), Map.of(), Map.of(), Map.of("occ1", 0L), Map.of(), List.of());
        String d3 = IncidentImpactGraph.computeInputDigest(tid, inc1, 1L, ScopeStatus.INPUT_READY,
            Map.of("i1", 1L), Map.of("r1", 2L), Map.of(), Map.of(), Map.of("occ1", 1L), Map.of(), List.of());
        assertNotEquals(d1, d2);
        assertNotEquals(d1, d3);
        assertEquals(64, d1.length());
    }

    // --- Independent brute-force oracles (zero code shared with production implementation) ---

    private static Set<UUID> bruteForceDirect(UUID tid, IncidentFact inc, List<TaskNode> tasks) {
        var out = new HashSet<UUID>();
        for (TaskNode t : tasks) {
            if (!t.tenantId().equals(tid)) continue;
            if (t.frozen() || (!"SCHEDULED".equals(t.status()) && !"WAITING".equals(t.status()))) continue;
            for (ResourceSpan rs : t.unitSpans()) {
                if (inc.blockedUnitIds().contains(rs.unitId())) {
                    boolean ov = inc.effectiveTo() == null
                        ? rs.span().end().isAfter(inc.effectiveFrom())
                        : (rs.span().start().isBefore(inc.effectiveTo()) && inc.effectiveFrom().isBefore(rs.span().end()));
                    if (ov) out.add(t.taskId());
                }
            }
        }
        return out;
    }

    private static Set<UUID> bruteForceDependency(UUID tid, Set<UUID> direct, List<TaskNode> tasks, List<DagEdge> edges) {
        var mutable = new HashSet<UUID>();
        for (TaskNode t : tasks) {
            if (t.tenantId().equals(tid) && !t.frozen() && ("SCHEDULED".equals(t.status()) || "WAITING".equals(t.status()))) {
                mutable.add(t.taskId());
            }
        }
        var reached = new HashSet<UUID>(direct);
        boolean changed = true;
        while (changed) {
            changed = false;
            for (DagEdge e : edges) {
                if (reached.contains(e.prereqTaskId()) && mutable.contains(e.succTaskId()) && reached.add(e.succTaskId())) {
                    changed = true;
                }
            }
        }
        reached.removeAll(direct);
        return reached;
    }

    private static List<CoordinatedGroup> bruteForceCoordinate(List<IncidentCoordInput> inputs) {
        int n = inputs.size();
        boolean[][] adj = new boolean[n][n];
        for (int i = 0; i < n; i++) {
            adj[i][i] = true;
            for (int j = i + 1; j < n; j++) {
                var a = inputs.get(i);
                var b = inputs.get(j);
                if (!a.tenantId().equals(b.tenantId())) continue;
                boolean connected = false;
                for (UUID ap : a.affectedAppointmentIds()) {
                    if (b.affectedAppointmentIds().contains(ap)) { connected = true; break; }
                }
                if (!connected) {
                    outer:
                    for (var e : a.affectedUnitSpans().entrySet()) {
                        var bSpans = b.affectedUnitSpans().get(e.getKey());
                        if (bSpans == null) continue;
                        for (TimeSpan sa : e.getValue()) {
                            for (TimeSpan sb : bSpans) {
                                if (sa.start().isBefore(sb.end()) && sb.start().isBefore(sa.end())) {
                                    connected = true;
                                    break outer;
                                }
                            }
                        }
                    }
                }
                if (connected) { adj[i][j] = true; adj[j][i] = true; }
            }
        }
        // Floyd-Warshall / BFS connected components
        boolean[] vis = new boolean[n];
        var groups = new ArrayList<CoordinatedGroup>();
        for (int i = 0; i < n; i++) {
            if (vis[i]) continue;
            var comp = new ArrayList<UUID>();
            var q = new ArrayDeque<Integer>();
            q.add(i);
            vis[i] = true;
            while (!q.isEmpty()) {
                int u = q.poll();
                comp.add(inputs.get(u).incidentId());
                for (int v = 0; v < n; v++) {
                    if (adj[u][v] && !vis[v]) { vis[v] = true; q.add(v); }
                }
            }
            comp.sort(Comparator.comparing(UUID::toString));
            groups.add(new CoordinatedGroup(inputs.get(i).tenantId(), comp.getFirst(), List.copyOf(comp)));
        }
        groups.sort(Comparator.comparing((CoordinatedGroup g) -> g.tenantId().toString())
            .thenComparing(g -> g.canonicalRootIncidentId().toString()));
        return groups;
    }
}
