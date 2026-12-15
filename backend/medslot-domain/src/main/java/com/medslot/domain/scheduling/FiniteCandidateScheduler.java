package com.medslot.domain.scheduling;

import com.medslot.domain.availability.TimeInterval;
import java.time.Duration;
import java.util.*;
import java.util.function.LongSupplier;

/** Feasibility reference over a supplied finite domain for ONE patient's required exams. */
public final class FiniteCandidateScheduler {
    public enum Status { FEASIBLE, INFEASIBLE_IN_CANDIDATE_DOMAIN, UNKNOWN }
    public record Choice(String id, String combinationId, TimeInterval service,
                         Map<String, TimeInterval> resources) {
        public Choice {
            requireId(id); requireId(combinationId); Objects.requireNonNull(service);
            resources = Map.copyOf(resources);
            if (resources.isEmpty()) throw new IllegalArgumentException("resources required");
            resources.keySet().forEach(FiniteCandidateScheduler::requireId);
        }
    }
    public record Task(String id, List<Choice> choices) {
        public Task {
            requireId(id); choices = List.copyOf(choices);
            var ids = new HashSet<String>();
            for (var choice : choices) if (!ids.add(choice.id())) throw new IllegalArgumentException("duplicate choice id");
        }
    }
    public record Dependency(String before, String after, Duration minimumGap) {
        public Dependency {
            requireId(before); requireId(after); Objects.requireNonNull(minimumGap);
            if (minimumGap.isNegative()) throw new IllegalArgumentException("negative gap");
        }
    }
    public record Budget(long maxAttempts, Duration maxSearchTime) {
        public Budget {
            Objects.requireNonNull(maxSearchTime);
            if (maxAttempts < 0 || maxSearchTime.isZero() || maxSearchTime.isNegative()) throw new IllegalArgumentException("invalid budget");
            maxSearchTime.toNanos(); // Reject a duration outside the supported monotonic-clock horizon.
        }
    }
    public record Result(Status status, String domainId, Map<String, Choice> selected,
                         long attempts, String stopReason) {
        public Result { selected = Map.copyOf(selected); }
    }
    private final LongSupplier clock;
    public FiniteCandidateScheduler() { this(System::nanoTime); }
    FiniteCandidateScheduler(LongSupplier clock) { this.clock = Objects.requireNonNull(clock); }

    /** No task omission, no generated times, no optimization or global infeasibility claim. */
    public Result solve(String domainId, Set<String> requiredTaskIds, List<Task> tasks,
                        List<Dependency> dependencies, Budget budget) {
        requireId(domainId); Objects.requireNonNull(budget);
        var required = Set.copyOf(requiredTaskIds); required.forEach(FiniteCandidateScheduler::requireId);
        var input = List.copyOf(tasks); var edges = List.copyOf(dependencies);
        validate(required, input, edges);
        var guard = new SearchControl(clock, budget);
        long attempts = 0;
        try {
            int count = input.size(), depth = 0;
            int[] next = new int[count];
            Choice[] chosen = new Choice[count];
            while (depth >= 0) {
                guard.checkpoint();
                if (depth == count) {
                    var selected = new LinkedHashMap<String, Choice>();
                    for (int i = 0; i < count; i++) selected.put(input.get(i).id(), chosen[i]);
                    var violations = guard.checked(() -> new FinitePlanTimeVerifier().verify(input, edges, selected));
                    if (!violations.isEmpty()) throw new IllegalStateException("search/verifier mismatch: " + violations);
                    return new Result(Status.FEASIBLE, domainId, selected, attempts, "WITNESS_FOUND");
                }
                var task = input.get(depth);
                if (next[depth] >= task.choices().size()) {
                    next[depth] = 0; chosen[depth] = null; depth--; continue;
                }
                if (attempts >= budget.maxAttempts()) return result(Status.UNKNOWN, domainId, attempts, "ATTEMPT_BUDGET");
                var candidate = task.choices().get(next[depth]++); attempts++; guard.attempted();
                boolean compatible = true;
                for (int i = 0; i < depth && compatible; i++) {
                    guard.checkpoint();
                    var previous = chosen[i];
                    if (overlaps(candidate.service(), previous.service())) { compatible = false; break; }
                    for (var entry : candidate.resources().entrySet()) {
                        guard.checkpoint();
                        var occupied = previous.resources().get(entry.getKey());
                        if (occupied != null && overlaps(entry.getValue(), occupied)) { compatible = false; break; }
                    }
                    for (var edge : edges) {
                        guard.checkpoint();
                        if (edge.before().equals(input.get(i).id()) && edge.after().equals(task.id())
                                && Duration.between(previous.service().end(), candidate.service().start()).compareTo(edge.minimumGap()) < 0) compatible = false;
                        if (edge.before().equals(task.id()) && edge.after().equals(input.get(i).id())
                                && Duration.between(candidate.service().end(), previous.service().start()).compareTo(edge.minimumGap()) < 0) compatible = false;
                    }
                }
                guard.checkpoint();
                if (compatible) { chosen[depth] = candidate; depth++; }
            }
            guard.checkpoint();
            return result(Status.INFEASIBLE_IN_CANDIDATE_DOMAIN, domainId, attempts, "DOMAIN_EXHAUSTED");
        } catch (SearchControl.Stopped stop) {
            return result(Status.UNKNOWN, domainId, guard.attempts(), stop.reason);
        }
    }
    private static Result result(Status status, String domain, long attempts, String reason) {
        return new Result(status, domain, Map.of(), attempts, reason);
    }
    private static boolean overlaps(TimeInterval a, TimeInterval b) {
        return a.start().isBefore(b.end()) && b.start().isBefore(a.end());
    }
    /**
     * Shared input contract for this finite domain (task set, DAG, duplicate edge). Search and
     * witness checking stay separate; exposing validation only keeps the accepted input identical
     * for every strategy over the same domain.
     */
    static void validate(Set<String> required, List<Task> tasks, List<Dependency> edges) {
        if (required.isEmpty()) throw new IllegalArgumentException("required tasks must not be empty");
        var incoming = new HashMap<String, Integer>(); var outgoing = new HashMap<String, List<String>>();
        for (var task : tasks) {
            if (incoming.put(task.id(), 0) != null) throw new IllegalArgumentException("duplicate task");
            outgoing.put(task.id(), new ArrayList<>());
        }
        if (!incoming.keySet().equals(required)) throw new IllegalArgumentException("task set differs from required tasks");
        var seen = new HashSet<List<String>>();
        for (var edge : edges) {
            if (!required.contains(edge.before()) || !required.contains(edge.after()) || !seen.add(List.of(edge.before(), edge.after()))) throw new IllegalArgumentException("invalid dependency reference or duplicate");
            incoming.compute(edge.after(), (k, v) -> v + 1); outgoing.get(edge.before()).add(edge.after());
        }
        var queue = new ArrayDeque<String>(); incoming.forEach((id, n) -> { if (n == 0) queue.add(id); });
        int visited = 0;
        while (!queue.isEmpty()) {
            var id = queue.remove(); visited++;
            for (var after : outgoing.get(id)) if (incoming.compute(after, (k, v) -> v - 1) == 0) queue.add(after);
        }
        if (visited != required.size()) throw new IllegalArgumentException("dependency cycle");
    }
    private static void requireId(String id) {
        Objects.requireNonNull(id); if (id.isBlank()) throw new IllegalArgumentException("blank id");
    }
}

