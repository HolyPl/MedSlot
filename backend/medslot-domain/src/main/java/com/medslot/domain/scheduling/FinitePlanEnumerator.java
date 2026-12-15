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
 * Deterministically collects at most K complete legal plan witnesses over the SAME finite candidate
 * domain consumed by {@link FiniteCandidateScheduler}: every task has a caller-supplied finite choice
 * list, and the same dependencies and attempt/time budgets apply.
 *
 * <p>Tasks are visited in dependency (topological) order with ascending task-id tie-break; candidates
 * are visited by service start, then end, then stable id. The visit order is a reproducibility rule,
 * not a preference or quality ranking: this class does not compare span, waiting or soft preferences,
 * does not generate times and never removes a required task.
 *
 * <p>A returned plan is a full witness (one choice per required task) re-checked by the independent
 * {@link FinitePlanTimeVerifier}; a partially filled assignment is never exposed. {@code COMPLETE}
 * means the whole finite domain was searched and the returned list is exhausting for this model.
 * {@code CANDIDATE_LIMITED} means K witnesses were collected and there may be more (no proof either
 * way). {@code UNKNOWN} means the attempt/time budget or an interrupt stopped the search: the status
 * stays unknown, and only plans already re-checked as complete may be shown; no completeness claim is
 * allowed for that list.
 */
public final class FinitePlanEnumerator {
    /** Implementation guard for the caller-supplied K; it is not a medical or business rule. */
    public static final int MAX_PLANS = 100;

    public enum Status { CANDIDATE_LIMITED, COMPLETE, UNKNOWN }

    /**
     * @param requested  caller-supplied K, kept for auditing the result
     * @param plans      immutable complete witnesses; on UNKNOWN only already verified plans appear
     * @param attempts   candidate compatibility trials, rejected branches included
     * @param stopReason LIMIT_REACHED / DOMAIN_EXHAUSTED / ATTEMPT_BUDGET / TIME_BUDGET / INTERRUPTED
     */
    public record Result(Status status, String domainId, int requested, List<Map<String, Choice>> plans,
                         long attempts, String stopReason) {
        public Result {
            Objects.requireNonNull(status);
            requireId(domainId);
            if (requested <= 0) throw new IllegalArgumentException("requested plans must be positive");
            Objects.requireNonNull(stopReason);
            var copies = new ArrayList<Map<String, Choice>>(plans.size());
            for (var plan : plans) copies.add(Map.copyOf(plan));
            plans = List.copyOf(copies);
        }

        public int count() { return plans.size(); }
    }

    private final LongSupplier clock;

    public FinitePlanEnumerator() { this(System::nanoTime); }

    FinitePlanEnumerator(LongSupplier clock) { this.clock = Objects.requireNonNull(clock); }

    public Result enumerate(String domainId, int maxPlans, Set<String> requiredTaskIds, List<Task> tasks,
                            List<Dependency> dependencies, Budget budget) {
        requireId(domainId);
        if (maxPlans <= 0) throw new IllegalArgumentException("maxPlans must be positive");
        if (maxPlans > MAX_PLANS) throw new IllegalArgumentException("maxPlans exceeds " + MAX_PLANS);
        Objects.requireNonNull(requiredTaskIds);
        Objects.requireNonNull(tasks);
        Objects.requireNonNull(dependencies);
        Objects.requireNonNull(budget);
        var required = Set.copyOf(requiredTaskIds);
        var input = List.copyOf(tasks);
        var edges = List.copyOf(dependencies);
        FiniteCandidateScheduler.validate(required, input, edges);
        var guard = new SearchControl(clock, budget);
        var plans = new ArrayList<Map<String, Choice>>();
        try {
            var order = FiniteBaselineScheduler.topologicalOrder(input, edges);
            var options = new ArrayList<List<Choice>>(order.size());
            for (var task : order) {
                var sorted = new ArrayList<>(task.choices());
                sorted.sort(FiniteBaselineScheduler.CHOICE_ORDER);
                options.add(sorted);
            }

            long attempts = 0;
            int count = order.size(), depth = 0;
            int[] next = new int[count];
            Choice[] chosen = new Choice[count];
            var verifier = new FinitePlanTimeVerifier();
            while (depth >= 0) {
                guard.checkpoint();
                if (plans.size() >= maxPlans) {
                    return new Result(Status.CANDIDATE_LIMITED, domainId, maxPlans, plans, attempts, "LIMIT_REACHED");
                }
                if (depth == count) {
                    var selected = new LinkedHashMap<String, Choice>();
                    for (int i = 0; i < count; i++) selected.put(order.get(i).id(), chosen[i]);
                    var violations = guard.checked(() -> verifier.verify(order, edges, selected));
                    if (!violations.isEmpty()) throw new IllegalStateException("enumerator/verifier mismatch: " + violations);
                    plans.add(selected);
                    depth--;
                    continue;
                }
                var candidates = options.get(depth);
                if (next[depth] >= candidates.size()) {
                    next[depth] = 0;
                    chosen[depth] = null;
                    depth--;
                    continue;
                }
                if (attempts >= budget.maxAttempts()) {
                    return new Result(Status.UNKNOWN, domainId, maxPlans, plans, attempts, "ATTEMPT_BUDGET");
                }
                var candidate = candidates.get(next[depth]++);
                attempts++; guard.attempted();
                if (compatible(candidate, order.get(depth).id(), chosen, depth, order, edges, guard)) {
                    guard.checkpoint();
                    chosen[depth] = candidate;
                    depth++;
                }
            }
            guard.checkpoint();
            return new Result(Status.COMPLETE, domainId, maxPlans, plans, attempts, "DOMAIN_EXHAUSTED");
        } catch (SearchControl.Stopped stop) {
            return new Result(Status.UNKNOWN, domainId, maxPlans, plans, guard.attempts(), stop.reason);
        }
    }

    /** Prefix check only: the deterministic order already placed every dependency predecessor. */
    private static boolean compatible(Choice candidate, String taskId, Choice[] chosen, int depth,
                                      List<Task> order, List<Dependency> edges, SearchControl guard) {
        for (int i = 0; i < depth; i++) {
            guard.checkpoint();
            var other = chosen[i];
            var otherId = order.get(i).id();
            if (overlaps(candidate.service(), other.service())) return false;
            for (var entry : candidate.resources().entrySet()) {
                guard.checkpoint();
                var occupied = other.resources().get(entry.getKey());
                if (occupied != null && overlaps(entry.getValue(), occupied)) return false;
            }
            for (var edge : edges) {
                guard.checkpoint();
                if (edge.before().equals(taskId) && edge.after().equals(otherId)
                        && Duration.between(candidate.service().end(), other.service().start()).compareTo(edge.minimumGap()) < 0) {
                    return false;
                }
                if (edge.before().equals(otherId) && edge.after().equals(taskId)
                        && Duration.between(other.service().end(), candidate.service().start()).compareTo(edge.minimumGap()) < 0) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean overlaps(TimeInterval a, TimeInterval b) {
        return a.start().isBefore(b.end()) && b.start().isBefore(a.end());
    }

    private static void requireId(String id) {
        Objects.requireNonNull(id);
        if (id.isBlank()) throw new IllegalArgumentException("blank id");
    }
}
