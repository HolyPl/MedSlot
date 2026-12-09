package com.medslot.domain.scheduling;

import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.scheduling.FiniteBaselineScheduler.Rejection;
import com.medslot.domain.scheduling.FiniteBaselineScheduler.Status;
import com.medslot.domain.scheduling.FiniteBaselineScheduler.Strategy;
import com.medslot.domain.scheduling.FiniteCandidateScheduler.Budget;
import com.medslot.domain.scheduling.FiniteCandidateScheduler.Choice;
import com.medslot.domain.scheduling.FiniteCandidateScheduler.Dependency;
import com.medslot.domain.scheduling.FiniteCandidateScheduler.Task;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FiniteBaselineSchedulerTest {
    static final Instant T = Instant.parse("2026-12-09T23:59:50Z");
    static final Budget BUDGET = new Budget(1000, Duration.ofSeconds(5));
    static TimeInterval w(int a, int b) { return new TimeInterval(T.plusSeconds(a), T.plusSeconds(b)); }
    static Choice c(String id, int a, int b) { return new Choice(id, "combo-" + id, w(a, b), Map.of("E", w(a, b))); }
    static Task task(String id, Choice... choices) { return new Task(id, List.of(choices)); }
    final FiniteBaselineScheduler scheduler = new FiniteBaselineScheduler();

    @Test void earliestAndGreedyFailOnTrapWhileReferenceBacktracks() {
        var tasks = List.of(task("A", c("early", 0, 10), c("late", 10, 20)), task("B", c("only", 0, 10)));
        var required = Set.of("A", "B");

        var earliest = scheduler.run(Strategy.INDEPENDENT_EARLIEST, "trap", required, tasks, List.of(), BUDGET);
        assertEquals(Status.NOT_FOUND_BY_STRATEGY, earliest.status());
        assertEquals("COMBINATION_INVALID", earliest.stopReason());
        assertTrue(earliest.violations().contains("PATIENT_OVERLAP"));
        assertTrue(earliest.selected().isEmpty());

        var greedy = scheduler.run(Strategy.DAG_GREEDY, "trap", required, tasks, List.of(), BUDGET);
        assertEquals(Status.NOT_FOUND_BY_STRATEGY, greedy.status());
        assertEquals("NO_COMPATIBLE_CANDIDATE", greedy.stopReason());
        assertEquals("B", greedy.failedTaskId());
        assertEquals(List.of(new Rejection("only", "PATIENT_OVERLAP:A")), greedy.rejections());
        assertTrue(greedy.selected().isEmpty());
        assertTrue(greedy.violations().isEmpty());

        var reference = new FiniteCandidateScheduler().solve("trap", required, tasks, List.of(), BUDGET);
        assertEquals(FiniteCandidateScheduler.Status.FEASIBLE, reference.status());
        assertEquals("late", reference.selected().get("A").id());
        assertEquals("only", reference.selected().get("B").id());
    }

    @Test void dagGreedyUsesOrderAndGapWhileIndependentEarliestIgnoresBoth() {
        var tasks = List.of(task("A", c("a", 0, 10)), task("B", c("b-early", 0, 10), c("b-late", 15, 20)));
        var edges = List.of(new Dependency("A", "B", Duration.ofSeconds(5)));
        var required = Set.of("A", "B");

        var earliest = scheduler.run(Strategy.INDEPENDENT_EARLIEST, "gap", required, tasks, edges, BUDGET);
        assertEquals(Status.NOT_FOUND_BY_STRATEGY, earliest.status());
        assertTrue(earliest.violations().contains("DEPENDENCY_GAP:A:B"));
        assertTrue(earliest.violations().contains("PATIENT_OVERLAP"));

        var greedy = scheduler.run(Strategy.DAG_GREEDY, "gap", required, tasks, edges, BUDGET);
        assertEquals(Status.FEASIBLE, greedy.status());
        assertEquals("WITNESS_FOUND", greedy.stopReason());
        assertEquals("a", greedy.selected().get("A").id());
        assertEquals("b-late", greedy.selected().get("B").id());
        assertEquals(3, greedy.attempts());
        assertTrue(greedy.violations().isEmpty());
        assertEquals(List.of(), new FinitePlanTimeVerifier().verify(tasks, edges, greedy.selected()));
        assertThrows(UnsupportedOperationException.class, () -> greedy.selected().clear());
    }

    @Test void resultsDoNotDependOnInputOrCandidateListingOrder() {
        var a = task("A", c("a-1", 0, 10), c("a-2", 5, 10));
        var b = task("B", c("b-1", 0, 5), c("b-2", 10, 20));
        var aReversed = task("A", c("a-2", 5, 10), c("a-1", 0, 10));
        var bReversed = task("B", c("b-2", 10, 20), c("b-1", 0, 5));
        List<Dependency> edges = List.of();
        var required = Set.of("A", "B");

        for (var strategy : Strategy.values()) {
            var plain = scheduler.run(strategy, "stable", required, List.of(a, b), edges, BUDGET);
            var permuted = scheduler.run(strategy, "stable", required, List.of(bReversed, aReversed), edges, BUDGET);
            assertEquals(plain.status(), permuted.status(), strategy.name());
            assertEquals(plain.selected(), permuted.selected(), strategy.name());
            assertEquals(plain.attempts(), permuted.attempts(), strategy.name());
        }
        var greedy = scheduler.run(Strategy.DAG_GREEDY, "stable", required, List.of(a, b), edges, BUDGET);
        assertEquals(Status.FEASIBLE, greedy.status());
        assertEquals("a-1", greedy.selected().get("A").id());
        assertEquals("b-2", greedy.selected().get("B").id());
        assertEquals(3, greedy.attempts());
        assertEquals(List.of(c("a-1", 0, 10), c("a-2", 5, 10)), a.choices());
    }

    @Test void budgetExhaustionAndInterruptAreUnknownNotStrategyFailure() {
        var tasks = List.of(task("A", c("a", 0, 10)), task("B", c("b", 10, 20)));
        var required = Set.of("A", "B");

        for (var strategy : Strategy.values()) {
            var exact = scheduler.run(strategy, "budget", required, tasks, List.of(), new Budget(2, Duration.ofSeconds(5)));
            assertEquals(Status.FEASIBLE, exact.status(), strategy.name());
            assertEquals(2, exact.attempts(), strategy.name());

            var starved = scheduler.run(strategy, "budget", required, tasks, List.of(), new Budget(1, Duration.ofSeconds(5)));
            assertEquals(Status.UNKNOWN, starved.status(), strategy.name());
            assertEquals("ATTEMPT_BUDGET", starved.stopReason(), strategy.name());
            assertTrue(starved.selected().isEmpty(), strategy.name());
            assertNull(starved.failedTaskId(), strategy.name());

            var ticks = new AtomicLong();
            var timed = new FiniteBaselineScheduler(ticks::getAndIncrement)
                    .run(strategy, "budget", required, tasks, List.of(), new Budget(1000, Duration.ofNanos(1)));
            assertEquals(Status.UNKNOWN, timed.status(), strategy.name());
            assertEquals("TIME_BUDGET", timed.stopReason(), strategy.name());

            try {
                Thread.currentThread().interrupt();
                var interrupted = scheduler.run(strategy, "budget", required, tasks, List.of(), BUDGET);
                assertEquals(Status.UNKNOWN, interrupted.status(), strategy.name());
                assertEquals("INTERRUPTED", interrupted.stopReason(), strategy.name());
            } finally {
                Thread.interrupted();
            }
        }
    }

    @Test void emptyChoiceTaskIsStrategyFailureNotDomainProof() {
        var tasks = List.of(task("A"), task("B", c("b", 0, 10)));
        var required = Set.of("A", "B");
        for (var strategy : Strategy.values()) {
            var result = scheduler.run(strategy, "empty", required, tasks, List.of(), BUDGET);
            assertEquals(Status.NOT_FOUND_BY_STRATEGY, result.status(), strategy.name());
            assertEquals("NO_CANDIDATE_FOR_TASK", result.stopReason(), strategy.name());
            assertEquals("A", result.failedTaskId(), strategy.name());
            assertTrue(result.rejections().isEmpty(), strategy.name());
            assertTrue(result.selected().isEmpty(), strategy.name());
        }
        assertEquals(FiniteCandidateScheduler.Status.INFEASIBLE_IN_CANDIDATE_DOMAIN,
                new FiniteCandidateScheduler().solve("empty", required, tasks, List.of(), BUDGET).status());
    }

    @Test void malformedDomainsAreRejectedByBothStrategies() {
        var a = task("A", c("a", 0, 10));
        var b = task("B", c("b", 10, 20));
        var shared = List.of(a, b);
        for (var strategy : Strategy.values()) {
            assertThrows(IllegalArgumentException.class,
                    () -> scheduler.run(strategy, "bad", Set.of("A", "B"), List.of(a), List.of(), BUDGET));
            assertThrows(IllegalArgumentException.class,
                    () -> scheduler.run(strategy, "bad", Set.of("A"), shared, List.of(), BUDGET));
            assertThrows(IllegalArgumentException.class,
                    () -> scheduler.run(strategy, "bad", Set.of("A", "B"), shared,
                            List.of(new Dependency("A", "B", Duration.ZERO), new Dependency("B", "A", Duration.ZERO)), BUDGET));
            assertThrows(IllegalArgumentException.class,
                    () -> scheduler.run(strategy, "bad", Set.of("A", "B"), shared,
                            List.of(new Dependency("A", "B", Duration.ofSeconds(1)), new Dependency("A", "B", Duration.ofSeconds(1))), BUDGET));
            assertThrows(IllegalArgumentException.class,
                    () -> scheduler.run(strategy, " ", Set.of("A", "B"), shared, List.of(), BUDGET));
        }
    }

    @Test void topologicalOrderOverridesTaskIdSortForGreedy() {
        // "Z" must run before "A" even though the id tie-break alone would visit A first.
        var z = task("Z", c("z", 0, 10));
        var a = task("A", c("a-early", 0, 10), c("a-late", 15, 20));
        var edges = List.of(new Dependency("Z", "A", Duration.ofSeconds(5)));
        var required = Set.of("A", "Z");

        var greedy = scheduler.run(Strategy.DAG_GREEDY, "topo", required, List.of(a, z), edges, BUDGET);
        assertEquals(Status.FEASIBLE, greedy.status());
        assertEquals("z", greedy.selected().get("Z").id());
        assertEquals("a-late", greedy.selected().get("A").id());

        var earliest = scheduler.run(Strategy.INDEPENDENT_EARLIEST, "topo", required, List.of(a, z), edges, BUDGET);
        assertEquals(Status.NOT_FOUND_BY_STRATEGY, earliest.status());
        assertTrue(earliest.violations().contains("PATIENT_OVERLAP"));
    }

    @Test void greedyExplainsResourceAndDependencyRejections() {
        var a = new Choice("a", "G", w(0, 10), Map.of("E", w(0, 15)));
        var b = new Choice("b", "G", w(10, 20), Map.of("E", w(10, 20)));
        var tasks = List.of(new Task("A", List.of(a)), new Task("B", List.of(b)));

        var resource = scheduler.run(Strategy.DAG_GREEDY, "res", Set.of("A", "B"), tasks, List.of(), BUDGET);
        assertEquals(Status.NOT_FOUND_BY_STRATEGY, resource.status());
        assertEquals("B", resource.failedTaskId());
        assertEquals(List.of(new Rejection("b", "RESOURCE_OVERLAP:E:A")), resource.rejections());

        var gapTasks = List.of(task("A", c("a", 0, 10)), task("B", c("b", 10, 20)));
        var gap = scheduler.run(Strategy.DAG_GREEDY, "gap", Set.of("A", "B"), gapTasks,
                List.of(new Dependency("A", "B", Duration.ofSeconds(2))), BUDGET);
        assertEquals(Status.NOT_FOUND_BY_STRATEGY, gap.status());
        assertEquals(List.of(new Rejection("b", "DEPENDENCY_GAP:A:B")), gap.rejections());
    }

    @Test void fixedSeedBaselinesAreSoundAndDeterministicAgainstCartesianOracle() {
        var random = new Random(30302);
        int enumeratedFeasible = 0, earliestFeasible = 0, greedyFeasible = 0;
        for (int trial = 0; trial < 500; trial++) {
            var tasks = new ArrayList<Task>();
            for (int ti = 0; ti < 3; ti++) {
                var choices = new ArrayList<Choice>();
                for (int ci = 0; ci < 3; ci++) {
                    int start = random.nextInt(12), length = 1 + random.nextInt(4);
                    choices.add(new Choice("C" + ci, "G" + ci, w(start, start + length),
                            Map.of("E" + random.nextInt(2), w(start - 1, start + length + 1))));
                }
                tasks.add(new Task("T" + ti, choices));
            }
            var edges = List.of(new Dependency("T0", "T2", Duration.ofSeconds(1)));
            var required = Set.of("T0", "T1", "T2");
            boolean expected = false;
            for (var first : tasks.get(0).choices())
                for (var second : tasks.get(1).choices())
                    for (var third : tasks.get(2).choices()) {
                        var combo = List.of(first, second, third);
                        if (!cellsOk(combo)) continue;
                        if (third.service().start().isBefore(first.service().end().plusSeconds(1))) continue;
                        expected = true;
                    }
            var domainId = "seed30302-trial" + trial;
            var reference = new FiniteCandidateScheduler().solve(domainId, required, tasks, edges, BUDGET);
            assertEquals(expected ? FiniteCandidateScheduler.Status.FEASIBLE
                            : FiniteCandidateScheduler.Status.INFEASIBLE_IN_CANDIDATE_DOMAIN,
                    reference.status(), "trial=" + trial);
            if (expected) enumeratedFeasible++;

            for (var strategy : Strategy.values()) {
                var result = scheduler.run(strategy, domainId, required, tasks, edges, BUDGET);
                if (result.status() == Status.FEASIBLE) {
                    assertTrue(expected, "false positive trial=" + trial + " strategy=" + strategy);
                    assertTrue(witnessCellsOk(tasks, edges, result.selected()), "witness cells trial=" + trial);
                    assertEquals(List.of(), new FinitePlanTimeVerifier().verify(tasks, edges, result.selected()));
                    if (strategy == Strategy.INDEPENDENT_EARLIEST) earliestFeasible++;
                    else greedyFeasible++;
                } else {
                    assertNotEquals(Status.UNKNOWN, result.status(), "unexpected unknown trial=" + trial);
                }
                var again = scheduler.run(strategy, domainId, required, tasks, edges, BUDGET);
                assertEquals(result.status(), again.status());
                assertEquals(result.selected(), again.selected());
                assertEquals(result.attempts(), again.attempts());
            }
        }
        System.out.println("B3-S02 seed=30302 trials=500 enumeratedFeasible=" + enumeratedFeasible
                + " earliestFeasible=" + earliestFeasible + " greedyFeasible=" + greedyFeasible);
        assertTrue(earliestFeasible <= enumeratedFeasible);
        assertTrue(greedyFeasible <= enumeratedFeasible);
    }

    /** Independent cell oracle: count patient and resource occupancy per whole second. */
    static boolean cellsOk(List<Choice> selected) {
        for (int cell = -1; cell < 18; cell++) {
            var time = T.plusSeconds(cell);
            int patient = 0;
            var resourceCount = new HashMap<String, Integer>();
            for (var choice : selected) {
                if (!time.isBefore(choice.service().start()) && time.isBefore(choice.service().end())) patient++;
                for (var entry : choice.resources().entrySet())
                    if (!time.isBefore(entry.getValue().start()) && time.isBefore(entry.getValue().end()))
                        resourceCount.merge(entry.getKey(), 1, Integer::sum);
            }
            if (patient > 1 || resourceCount.values().stream().anyMatch(n -> n > 1)) return false;
        }
        return true;
    }

    static boolean witnessCellsOk(List<Task> tasks, List<Dependency> edges, Map<String, Choice> selected) {
        var choices = new ArrayList<Choice>();
        for (var task : tasks) {
            var choice = selected.get(task.id());
            if (choice == null || !task.choices().contains(choice)) return false;
            choices.add(choice);
        }
        if (!cellsOk(choices)) return false;
        for (var edge : edges) {
            var before = selected.get(edge.before());
            var after = selected.get(edge.after());
            if (after.service().start().isBefore(before.service().end())) return false;
            if (Duration.between(before.service().end(), after.service().start()).compareTo(edge.minimumGap()) < 0) return false;
        }
        return true;
    }
}
