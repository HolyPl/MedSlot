package com.medslot.domain.scheduling;

import com.medslot.domain.scheduling.FiniteOrderModel.*;
import java.util.*;

/**
 * Topological DAG forward/backward pruning & cycle detection (D-M03-04 §3).
 *
 * <p>Uses ONLY necessary conditions over complete domains:
 * - Forward: delete option c of task j where s_j < min(D_i + d_i) + g_ij
 * - Backward: delete option c of task i where s_i + d_i > max(D_j) - g_ij
 */
public final class DagConstraintPropagator {
    private DagConstraintPropagator() {}

    /** Computes deterministic topological order (tie-broken by taskId), throwing IllegalArgumentException on cycle. */
    public static List<String> topologicalOrder(List<TaskSpec> tasks, List<DagEdge> edges) {
        var taskIds = new TreeSet<String>();
        for (TaskSpec t : tasks) taskIds.add(t.taskId());
        var inDeg = new HashMap<String, Integer>();
        var adj = new HashMap<String, List<String>>();
        for (String id : taskIds) {
            inDeg.put(id, 0);
            adj.put(id, new ArrayList<>());
        }
        for (DagEdge e : edges) {
            if (!taskIds.contains(e.fromTaskId()) || !taskIds.contains(e.toTaskId())) {
                throw new IllegalArgumentException("DAG edge references unknown task: " + e);
            }
            adj.get(e.fromTaskId()).add(e.toTaskId());
            inDeg.merge(e.toTaskId(), 1, Integer::sum);
        }
        var ready = new PriorityQueue<String>();
        for (var e : inDeg.entrySet()) {
            if (e.getValue() == 0) ready.add(e.getKey());
        }
        var order = new ArrayList<String>(taskIds.size());
        while (!ready.isEmpty()) {
            String u = ready.poll();
            order.add(u);
            for (String v : adj.get(u)) {
                int nd = inDeg.merge(v, -1, Integer::sum);
                if (nd == 0) ready.add(v);
            }
        }
        if (order.size() != taskIds.size()) {
            throw new IllegalArgumentException("DAG contains a cycle");
        }
        return List.copyOf(order);
    }

    /** Applies exact necessary-condition forward/backward DAG pruning to an OrderProblem's task domains. */
    public static OrderProblem prune(OrderProblem problem) {
        List<String> topo = topologicalOrder(problem.tasks(), problem.edges());
        var domains = new LinkedHashMap<String, List<CandidateOption>>();
        for (TaskSpec t : problem.tasks()) {
            var filtered = new ArrayList<CandidateOption>();
            for (CandidateOption opt : t.options()) {
                if (opt.startUs() >= problem.hardWindowStartUs() && opt.endUs() <= problem.hardWindowEndUs()) {
                    filtered.add(opt);
                }
            }
            domains.put(t.taskId(), filtered);
        }

        var inEdges = new HashMap<String, List<DagEdge>>();
        var outEdges = new HashMap<String, List<DagEdge>>();
        for (String id : topo) {
            inEdges.put(id, new ArrayList<>());
            outEdges.put(id, new ArrayList<>());
        }
        for (DagEdge e : problem.edges()) {
            outEdges.get(e.fromTaskId()).add(e);
            inEdges.get(e.toTaskId()).add(e);
        }

        // Forward pass: s_j >= max_{i->j}(min(E_i) + g_ij)
        for (String j : topo) {
            long lb = Long.MIN_VALUE;
            for (DagEdge e : inEdges.get(j)) {
                List<CandidateOption> pre = domains.get(e.fromTaskId());
                if (pre.isEmpty()) {
                    domains.get(j).clear();
                    lb = Long.MAX_VALUE;
                    break;
                }
                long minEnd = Long.MAX_VALUE;
                for (CandidateOption opt : pre) minEnd = Math.min(minEnd, opt.endUs());
                lb = Math.max(lb, Math.addExact(minEnd, e.minGapUs()));
            }
            if (lb > Long.MIN_VALUE && !domains.get(j).isEmpty()) {
                final long finalLb = lb;
                domains.get(j).removeIf(opt -> opt.startUs() < finalLb);
            }
        }

        // Backward pass: E_i <= min_{i->j}(max(S_j) - g_ij)
        for (int idx = topo.size() - 1; idx >= 0; idx--) {
            String i = topo.get(idx);
            long ub = Long.MAX_VALUE;
            for (DagEdge e : outEdges.get(i)) {
                List<CandidateOption> suc = domains.get(e.toTaskId());
                if (suc.isEmpty()) {
                    domains.get(i).clear();
                    ub = Long.MIN_VALUE;
                    break;
                }
                long maxStart = Long.MIN_VALUE;
                for (CandidateOption opt : suc) maxStart = Math.max(maxStart, opt.startUs());
                ub = Math.min(ub, Math.subtractExact(maxStart, e.minGapUs()));
            }
            if (ub < Long.MAX_VALUE && !domains.get(i).isEmpty()) {
                final long finalUb = ub;
                domains.get(i).removeIf(opt -> opt.endUs() > finalUb);
            }
        }

        var prunedTasks = new ArrayList<TaskSpec>(problem.tasks().size());
        for (TaskSpec t : problem.tasks()) {
            prunedTasks.add(new TaskSpec(t.taskId(), domains.get(t.taskId())));
        }
        return new OrderProblem(problem.domainId(), prunedTasks, problem.edges(),
            problem.quantityBalances(), problem.strictSameDay(),
            problem.hardWindowStartUs(), problem.hardWindowEndUs(), problem.waitlistSpec());
    }
}
