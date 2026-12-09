package com.medslot.domain.scheduling;

import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.scheduling.FiniteCandidateScheduler.Budget;
import com.medslot.domain.scheduling.FiniteCandidateScheduler.Choice;
import com.medslot.domain.scheduling.FiniteCandidateScheduler.Dependency;
import com.medslot.domain.scheduling.FiniteCandidateScheduler.Task;
import com.medslot.domain.scheduling.FinitePlanEnumerator.Status;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FinitePlanEnumeratorTest {
    static final Instant T = Instant.parse("2026-12-09T23:59:50Z");
    static final Budget BUDGET = new Budget(1000, Duration.ofSeconds(5));
    static TimeInterval w(int a, int b) { return new TimeInterval(T.plusSeconds(a), T.plusSeconds(b)); }
    static Choice c(String id, int a, int b) { return new Choice(id, "combo-" + id, w(a, b), Map.of("E", w(a, b))); }
    static Task task(String id, Choice... choices) { return new Task(id, List.of(choices)); }
    final FinitePlanEnumerator enumerator = new FinitePlanEnumerator();

    static List<String> signature(Map<String, Choice> plan, List<String> taskIds) {
        var out = new ArrayList<String>();
        for (var id : taskIds) out.add(plan.get(id).id());
        return out;
    }

    static List<Task> twoPlanDomain() {
        return List.of(task("A", c("a1", 0, 10), c("a2", 10, 20)), task("B", c("b2", 0, 10), c("b1", 10, 20)));
    }

    @Test void collectsAllPlansWhenLimitExceedsDomain() {
        var tasks = twoPlanDomain();
        var result = enumerator.enumerate("two", 10, Set.of("A", "B"), tasks, List.of(), BUDGET);

        assertEquals(Status.COMPLETE, result.status());
        assertEquals("DOMAIN_EXHAUSTED", result.stopReason());
        assertEquals(2, result.count());
        assertEquals(List.of("a1", "b1"), signature(result.plans().get(0), List.of("A", "B")));
        assertEquals(List.of("a2", "b2"), signature(result.plans().get(1), List.of("A", "B")));
        for (var plan : result.plans()) {
            assertEquals(List.of(), new FinitePlanTimeVerifier().verify(tasks, List.of(), plan));
            assertEquals(Set.of("A", "B"), plan.keySet());
            assertThrows(UnsupportedOperationException.class, plan::clear);
        }
        assertEquals(List.of(c("a1", 0, 10), c("a2", 10, 20)), tasks.get(0).choices());
    }

    @Test void stopsAtLimitAndMarksCandidateLimited() {
        var tasks = twoPlanDomain();
        var one = enumerator.enumerate("two", 1, Set.of("A", "B"), tasks, List.of(), BUDGET);
        assertEquals(Status.CANDIDATE_LIMITED, one.status());
        assertEquals("LIMIT_REACHED", one.stopReason());
        assertEquals(1, one.count());
        assertEquals(List.of("a1", "b1"), signature(one.plans().get(0), List.of("A", "B")));

        var both = enumerator.enumerate("two", 2, Set.of("A", "B"), tasks, List.of(), BUDGET);
        assertEquals(Status.CANDIDATE_LIMITED, both.status());
        assertEquals(2, both.count());
    }

    @Test void firstPlanMatchesReferenceSearchOnCanonicalInput() {
        var tasks = List.of(task("A", c("early", 0, 10), c("late", 10, 20)), task("B", c("only", 0, 10)));
        var reference = new FiniteCandidateScheduler().solve("trap", Set.of("A", "B"), tasks, List.of(), BUDGET);
        assertEquals(FiniteCandidateScheduler.Status.FEASIBLE, reference.status());

        var result = enumerator.enumerate("trap", 1, Set.of("A", "B"), tasks, List.of(), BUDGET);
        assertEquals(Status.CANDIDATE_LIMITED, result.status());
        assertEquals(reference.selected(), result.plans().get(0));
    }

    @Test void permutedInputsProduceSamePlansAndStatus() {
        var plain = twoPlanDomain();
        var permuted = List.of(
                task("B", c("b1", 10, 20), c("b2", 0, 10)),
                task("A", c("a2", 10, 20), c("a1", 0, 10)));

        var first = enumerator.enumerate("perm", 10, Set.of("A", "B"), plain, List.of(), BUDGET);
        var second = enumerator.enumerate("perm", 10, Set.of("A", "B"), permuted, List.of(), BUDGET);

        assertEquals(first.status(), second.status());
        assertEquals(first.plans(), second.plans());
        assertEquals(first.attempts(), second.attempts());
        assertEquals(List.of(c("a1", 0, 10), c("a2", 10, 20)), plain.get(0).choices());
    }

    @Test void budgetAndInterruptLeaveUnknownStateWithOnlyCompletePlans() {
        var tasks = twoPlanDomain();
        var required = Set.of("A", "B");

        var exhausted = enumerator.enumerate("two", 10, required, tasks, List.of(), new Budget(6, Duration.ofSeconds(5)));
        assertEquals(Status.COMPLETE, exhausted.status());
        assertEquals(6, exhausted.attempts());

        var cutAfterBoth = enumerator.enumerate("two", 10, required, tasks, List.of(), new Budget(5, Duration.ofSeconds(5)));
        assertEquals(Status.UNKNOWN, cutAfterBoth.status());
        assertEquals("ATTEMPT_BUDGET", cutAfterBoth.stopReason());
        assertEquals(2, cutAfterBoth.count());
        for (var plan : cutAfterBoth.plans()) assertEquals(Set.of("A", "B"), plan.keySet());

        var cutBeforeFirst = enumerator.enumerate("two", 10, required, tasks, List.of(), new Budget(2, Duration.ofSeconds(5)));
        assertEquals(Status.UNKNOWN, cutBeforeFirst.status());
        assertEquals(0, cutBeforeFirst.count());

        var ticks = new AtomicLong();
        var timed = new FinitePlanEnumerator(ticks::getAndIncrement)
                .enumerate("two", 10, required, tasks, List.of(), new Budget(1000, Duration.ofNanos(1)));
        assertEquals(Status.UNKNOWN, timed.status());
        assertEquals("TIME_BUDGET", timed.stopReason());
        assertTrue(timed.plans().isEmpty());

        try {
            Thread.currentThread().interrupt();
            var interrupted = enumerator.enumerate("two", 10, required, tasks, List.of(), BUDGET);
            assertEquals(Status.UNKNOWN, interrupted.status());
            assertEquals("INTERRUPTED", interrupted.stopReason());
            assertTrue(interrupted.plans().isEmpty());
        } finally {
            Thread.interrupted();
        }
    }

    @Test void emptyDomainAndInvalidArgumentsAreRejectedOrReportedExactly() {
        var empty = List.of(task("A"), task("B", c("b", 0, 10)));
        var result = enumerator.enumerate("empty", 5, Set.of("A", "B"), empty, List.of(), BUDGET);
        assertEquals(Status.COMPLETE, result.status());
        assertEquals(0, result.count());
        assertEquals(0, result.attempts());
        assertEquals(FiniteCandidateScheduler.Status.INFEASIBLE_IN_CANDIDATE_DOMAIN,
                new FiniteCandidateScheduler().solve("empty", Set.of("A", "B"), empty, List.of(), BUDGET).status());

        var tasks = twoPlanDomain();
        var required = Set.of("A", "B");
        assertThrows(IllegalArgumentException.class, () -> enumerator.enumerate("bad", 0, required, tasks, List.of(), BUDGET));
        assertThrows(IllegalArgumentException.class, () -> enumerator.enumerate("bad", -1, required, tasks, List.of(), BUDGET));
        assertThrows(IllegalArgumentException.class, () -> enumerator.enumerate("bad", 101, required, tasks, List.of(), BUDGET));
        assertThrows(IllegalArgumentException.class, () -> enumerator.enumerate(" ", 1, required, tasks, List.of(), BUDGET));
        assertThrows(IllegalArgumentException.class, () -> enumerator.enumerate("bad", 1, required, List.of(tasks.get(0)), List.of(), BUDGET));
        assertThrows(IllegalArgumentException.class, () -> enumerator.enumerate("bad", 1, Set.of("A"), tasks, List.of(), BUDGET));
        assertThrows(IllegalArgumentException.class, () -> enumerator.enumerate("bad", 1, required, tasks,
                List.of(new Dependency("A", "B", Duration.ZERO), new Dependency("B", "A", Duration.ZERO)), BUDGET));
        assertThrows(IllegalArgumentException.class, () -> enumerator.enumerate("bad", 1, required, tasks,
                List.of(new Dependency("A", "B", Duration.ofSeconds(1)), new Dependency("A", "B", Duration.ofSeconds(1))), BUDGET));
    }

    @Test void dependencyGapConstrainsCollectedPlans() {
        var tasks = List.of(task("A", c("a", 0, 10)), task("B", c("b-early", 0, 10), c("b-late", 15, 20)));
        var edges = List.of(new Dependency("A", "B", Duration.ofSeconds(5)));
        var result = enumerator.enumerate("dep", 5, Set.of("A", "B"), tasks, edges, BUDGET);
        assertEquals(Status.COMPLETE, result.status());
        assertEquals(1, result.count());
        assertEquals(List.of("a", "b-late"), signature(result.plans().get(0), List.of("A", "B")));

        // "Z" must be placed before "A" even though the id tie-break alone would visit A first.
        var swapped = List.of(task("A", c("early", 0, 10), c("late", 15, 20)), task("Z", c("z", 0, 10)));
        var topo = enumerator.enumerate("dep", 5, Set.of("A", "Z"), swapped,
                List.of(new Dependency("Z", "A", Duration.ofSeconds(5))), BUDGET);
        assertEquals(Status.COMPLETE, topo.status());
        assertEquals(1, topo.count());
        assertEquals(List.of("late", "z"), signature(topo.plans().get(0), List.of("A", "Z")));
    }

    @Test void fixedSeedPlansMatchCartesianOracle() {
        var random = new Random(30303);
        int feasibleTrials = 0, completeInstances = 0, limitedInstances = 0, plansCollected = 0;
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
            var expected = oracleSignatures(tasks, edges);
            var domainId = "seed30303-trial" + trial;
            var result = enumerator.enumerate(domainId, 5, required, tasks, edges, BUDGET);
            var actual = new ArrayList<List<String>>();
            for (var plan : result.plans()) {
                actual.add(List.of(plan.get("T0").id(), plan.get("T1").id(), plan.get("T2").id()));
                assertEquals(List.of(), new FinitePlanTimeVerifier().verify(tasks, edges, plan));
                assertTrue(witnessOk(tasks, edges, plan), "widened oracle rejected plan trial=" + trial);
            }
            if (expected.size() < 5) {
                assertEquals(Status.COMPLETE, result.status(), "trial=" + trial);
                assertEquals(expected.size(), actual.size(), "trial=" + trial);
                assertEquals(new HashSet<>(expected), new HashSet<>(actual), "trial=" + trial);
                completeInstances++;
            } else {
                assertEquals(Status.CANDIDATE_LIMITED, result.status(), "trial=" + trial);
                assertEquals(5, actual.size(), "trial=" + trial);
                assertEquals(5, new HashSet<>(actual).size(), "trial=" + trial);
                assertTrue(expected.containsAll(actual), "trial=" + trial);
                limitedInstances++;
            }
            if (!expected.isEmpty()) feasibleTrials++;
            plansCollected += actual.size();

            var again = enumerator.enumerate(domainId, 5, required, tasks, edges, BUDGET);
            assertEquals(result.status(), again.status());
            assertEquals(result.plans(), again.plans());
            assertEquals(result.attempts(), again.attempts());
        }
        System.out.println("B3-S03 seed=30303 trials=500 feasibleInstances=" + feasibleTrials
                + " completeInstances=" + completeInstances + " limitedInstances=" + limitedInstances
                + " plansCollected=" + plansCollected);
        assertEquals(500, completeInstances + limitedInstances);
        assertTrue(feasibleTrials > 0);
    }

    static List<List<String>> oracleSignatures(List<Task> tasks, List<Dependency> edges) {
        var signatures = new ArrayList<List<String>>();
        for (var first : tasks.get(0).choices())
            for (var second : tasks.get(1).choices())
                for (var third : tasks.get(2).choices()) {
                    var combo = List.of(first, second, third);
                    if (!cellsOk(combo)) continue;
                    if (third.service().start().isBefore(first.service().end().plusSeconds(1))) continue;
                    signatures.add(List.of(first.id(), second.id(), third.id()));
                }
        return signatures;
    }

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

    static boolean witnessOk(List<Task> tasks, List<Dependency> edges, Map<String, Choice> selected) {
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
