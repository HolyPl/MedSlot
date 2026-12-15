package com.medslot.domain.scheduling;

import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.scheduling.FiniteCandidateScheduler.Budget;
import com.medslot.domain.scheduling.FiniteCandidateScheduler.Choice;
import com.medslot.domain.scheduling.FiniteCandidateScheduler.Dependency;
import com.medslot.domain.scheduling.FiniteCandidateScheduler.Task;
import java.time.Duration;
import java.util.*;
import java.util.function.LongSupplier;

/**
 * Two explainable no-backtracking baselines over the SAME finite candidate domain consumed by
 * {@link FiniteCandidateScheduler}: every task has a caller-supplied finite choice list and the
 * same dependencies/budget semantics apply.
 *
 * <p>{@code INDEPENDENT_EARLIEST} mirrors asking "when is each exam's earliest slot?" per task and
 * pasting the answers together: it never looks at other tasks or dependencies while choosing. It
 * is therefore expected to fail on combinations whose individual earliest choices collide.
 *
 * <p>{@code DAG_GREEDY} walks a deterministic topological order and keeps the first compatible
 * candidate. It never backtracks, so a locally early choice can still block a later task.
 *
 * <p>A strategy that cannot build a witness returns {@code NOT_FOUND_BY_STRATEGY}; that is a
 * statement about this strategy, not proof that the candidate domain has no solution. Budget or
 * interruption returns {@code UNKNOWN}. A witness is only returned after the independent
 * {@link FinitePlanTimeVerifier} re-checks task set, domain membership, patient/resource overlaps
 * and dependency gaps; the search does not reuse that checker as its own decision logic.
 */
public final class FiniteBaselineScheduler {
    public enum Strategy { INDEPENDENT_EARLIEST, DAG_GREEDY }
    /** FEASIBLE means an independently re-checked witness exists; it does not mean optimal. */
    public enum Status { FEASIBLE, NOT_FOUND_BY_STRATEGY, UNKNOWN }

    /** Why one specific candidate of the failing task was not usable by the greedy strategy. */
    public record Rejection(String choiceId, String reason) {
        public Rejection {
            requireId(choiceId);
            Objects.requireNonNull(reason);
            if (reason.isBlank()) throw new IllegalArgumentException("blank rejection reason");
        }
    }

    /**
     * @param selected   immutable witness for FEASIBLE, empty otherwise (no partial plan is exposed)
     * @param attempts   candidate commits (earliest) or candidate compatibility trials (greedy)
     * @param stopReason WITNESS_FOUND / COMBINATION_INVALID / NO_COMPATIBLE_CANDIDATE /
     *                   NO_CANDIDATE_FOR_TASK / ATTEMPT_BUDGET / TIME_BUDGET / INTERRUPTED
     * @param rejections per-candidate explanation for the greedy task that could not be placed
     * @param violations independent-verifier findings for the rejected earliest combination
     */
    public record Result(Status status, Strategy strategy, String domainId, Map<String, Choice> selected,
                         long attempts, String stopReason, String failedTaskId,
                         List<Rejection> rejections, List<String> violations) {
        public Result {
            Objects.requireNonNull(status);
            Objects.requireNonNull(strategy);
            requireId(domainId);
            Objects.requireNonNull(stopReason);
            selected = Map.copyOf(selected);
            rejections = List.copyOf(rejections);
            violations = List.copyOf(violations);
        }
    }

    /** Fixed tie-break shared with the plan enumerator: service start, then end, then stable id. */
    static final Comparator<Choice> CHOICE_ORDER = Comparator
            .comparing((Choice choice) -> choice.service().start())
            .thenComparing(choice -> choice.service().end())
            .thenComparing(Choice::id);

    private final LongSupplier clock;

    public FiniteBaselineScheduler() { this(System::nanoTime); }

    FiniteBaselineScheduler(LongSupplier clock) { this.clock = Objects.requireNonNull(clock); }

    public Result run(Strategy strategy, String domainId, Set<String> requiredTaskIds, List<Task> tasks,
                      List<Dependency> dependencies, Budget budget) {
        Objects.requireNonNull(strategy);
        requireId(domainId);
        Objects.requireNonNull(requiredTaskIds);
        Objects.requireNonNull(tasks);
        Objects.requireNonNull(dependencies);
        Objects.requireNonNull(budget);
        var required = Set.copyOf(requiredTaskIds);
        var input = List.copyOf(tasks);
        var edges = List.copyOf(dependencies);
        FiniteCandidateScheduler.validate(required, input, edges);
        var guard = new SearchControl(clock, budget);
        try {
            return strategy == Strategy.INDEPENDENT_EARLIEST
                    ? independentEarliest(domainId, input, edges, budget, guard)
                    : dagGreedy(domainId, input, edges, budget, guard);
        } catch (SearchControl.Stopped stop) {
            return stop(Status.UNKNOWN, strategy, domainId, guard.attempts(), stop.reason, null);
        }
    }

    private Result independentEarliest(String domainId, List<Task> tasks, List<Dependency> edges,
                                       Budget budget, SearchControl guard) {
        var ordered = new ArrayList<>(tasks);
        ordered.sort(Comparator.comparing(Task::id));
        var selected = new LinkedHashMap<String, Choice>();
        long attempts = 0;
        for (var task : ordered) {
            guard.checkpoint();
            // An empty supplied domain needs no attempt, so it is a strategy failure even under a zero attempt budget.
            if (task.choices().isEmpty()) return stop(Status.NOT_FOUND_BY_STRATEGY, Strategy.INDEPENDENT_EARLIEST, domainId, attempts, "NO_CANDIDATE_FOR_TASK", task.id());
            if (attempts >= budget.maxAttempts()) return stop(Status.UNKNOWN, Strategy.INDEPENDENT_EARLIEST, domainId, attempts, "ATTEMPT_BUDGET", null);
            Choice earliest = null;
            for (var candidate : task.choices()) {
                guard.checkpoint();
                if (earliest == null || CHOICE_ORDER.compare(candidate, earliest) < 0) earliest = candidate;
            }
            guard.checkpoint();
            selected.put(task.id(), earliest);
            attempts++; guard.attempted();
        }
        var violations = new ArrayList<>(guard.checked(() -> new FinitePlanTimeVerifier().verify(tasks, edges, selected)));
        if (violations.isEmpty()) {
            return new Result(Status.FEASIBLE, Strategy.INDEPENDENT_EARLIEST, domainId, selected, attempts, "WITNESS_FOUND", null, List.of(), List.of());
        }
        Collections.sort(violations);
        return new Result(Status.NOT_FOUND_BY_STRATEGY, Strategy.INDEPENDENT_EARLIEST, domainId, Map.of(), attempts, "COMBINATION_INVALID", null, List.of(), violations);
    }

    private Result dagGreedy(String domainId, List<Task> tasks, List<Dependency> edges,
                             Budget budget, SearchControl guard) {
        var order = topologicalOrder(tasks, edges);
        var selected = new LinkedHashMap<String, Choice>();
        long attempts = 0;
        for (var task : order) {
            guard.checkpoint();
            if (task.choices().isEmpty()) return stop(Status.NOT_FOUND_BY_STRATEGY, Strategy.DAG_GREEDY, domainId, attempts, "NO_CANDIDATE_FOR_TASK", task.id());
            var candidates = new ArrayList<>(task.choices());
            candidates.sort(CHOICE_ORDER);
            var rejections = new ArrayList<Rejection>();
            boolean placed = false;
            for (var candidate : candidates) {
                guard.checkpoint();
                if (attempts >= budget.maxAttempts()) return stop(Status.UNKNOWN, Strategy.DAG_GREEDY, domainId, attempts, "ATTEMPT_BUDGET", null);
                attempts++; guard.attempted();
                var reason = rejectionReason(candidate, task.id(), selected, edges, guard);
                guard.checkpoint();
                if (reason == null) {
                    selected.put(task.id(), candidate);
                    placed = true;
                    break;
                }
                rejections.add(new Rejection(candidate.id(), reason));
            }
            guard.checkpoint();
            if (!placed) {
                return new Result(Status.NOT_FOUND_BY_STRATEGY, Strategy.DAG_GREEDY, domainId, Map.of(), attempts,
                        "NO_COMPATIBLE_CANDIDATE", task.id(), rejections, List.of());
            }
        }
        var violations = guard.checked(() -> new FinitePlanTimeVerifier().verify(tasks, edges, selected));
        if (!violations.isEmpty()) throw new IllegalStateException("greedy/verifier mismatch: " + violations);
        return new Result(Status.FEASIBLE, Strategy.DAG_GREEDY, domainId, selected, attempts, "WITNESS_FOUND", null, List.of(), List.of());
    }

    /** Deterministic Kahn order shared with the plan enumerator: ready tasks in ascending task-id order. */
    static List<Task> topologicalOrder(List<Task> tasks, List<Dependency> edges) {
        var byId = new LinkedHashMap<String, Task>();
        for (var task : tasks) byId.put(task.id(), task);
        var indegree = new HashMap<String, Integer>();
        var outgoing = new HashMap<String, List<String>>();
        for (var task : tasks) {
            indegree.put(task.id(), 0);
            outgoing.put(task.id(), new ArrayList<>());
        }
        for (var edge : edges) {
            indegree.merge(edge.after(), 1, Integer::sum);
            outgoing.get(edge.before()).add(edge.after());
        }
        var ready = new PriorityQueue<String>();
        indegree.forEach((id, count) -> { if (count == 0) ready.add(id); });
        var order = new ArrayList<Task>();
        while (!ready.isEmpty()) {
            var id = ready.poll();
            order.add(byId.get(id));
            for (var after : outgoing.get(id)) if (indegree.merge(after, -1, Integer::sum) == 0) ready.add(after);
        }
        return order; // validate() already rejected cycles and unknown references
    }

    /** First incompatibility against the already selected prefix, or null when the candidate fits. */
    private static String rejectionReason(Choice candidate, String taskId, Map<String, Choice> selected, List<Dependency> edges, SearchControl guard) {
        for (var entry : selected.entrySet()) {
            guard.checkpoint();
            var otherId = entry.getKey();
            var other = entry.getValue();
            if (overlaps(candidate.service(), other.service())) return "PATIENT_OVERLAP:" + otherId;
            for (var resource : candidate.resources().entrySet()) {
                guard.checkpoint();
                var occupied = other.resources().get(resource.getKey());
                if (occupied != null && overlaps(resource.getValue(), occupied)) {
                    return "RESOURCE_OVERLAP:" + resource.getKey() + ":" + otherId;
                }
            }
            for (var edge : edges) {
                guard.checkpoint();
                if (edge.before().equals(taskId) && edge.after().equals(otherId)
                        && Duration.between(candidate.service().end(), other.service().start()).compareTo(edge.minimumGap()) < 0) {
                    return "DEPENDENCY_GAP:" + taskId + ":" + otherId;
                }
                if (edge.before().equals(otherId) && edge.after().equals(taskId)
                        && Duration.between(other.service().end(), candidate.service().start()).compareTo(edge.minimumGap()) < 0) {
                    return "DEPENDENCY_GAP:" + otherId + ":" + taskId;
                }
            }
        }
        return null;
    }

    private static boolean overlaps(TimeInterval a, TimeInterval b) {
        return a.start().isBefore(b.end()) && b.start().isBefore(a.end());
    }


    private static Result stop(Status status, Strategy strategy, String domainId, long attempts, String reason, String failedTaskId) {
        return new Result(status, strategy, domainId, Map.of(), attempts, reason, failedTaskId, List.of(), List.of());
    }

    private static void requireId(String id) {
        Objects.requireNonNull(id);
        if (id.isBlank()) throw new IllegalArgumentException("blank id");
    }
}
