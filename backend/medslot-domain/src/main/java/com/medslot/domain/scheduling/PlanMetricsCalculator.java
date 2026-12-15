package com.medslot.domain.scheduling;

import com.medslot.domain.scheduling.FiniteCandidateScheduler.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;

/** Raw service-time measurements only; not ranking, cost, authorization or booking success. */
public final class PlanMetricsCalculator {
    public static final String DEFINITION_VERSION = "service-metrics-v1";
    public record ServiceGap(String before, String after, Duration elapsed,
                             LocalDate previousEndDate, LocalDate nextStartDate,
                             boolean sameDate, Duration directMinimumGap) {}
    public record DependencyGap(String before, String after, Duration minimum, Duration actual,
                                boolean adjacentInServiceOrder) {}
    public record Metrics(String definitionVersion, String institutionZone, Duration span,
                          Duration serviceTime, Duration sameDateIdle, Duration overnightIdle,
                          Duration adjacentSameDateMinimum, int serviceStartDateCount,
                          long calendarSpanDays, List<String> chronologicalTaskIds,
                          List<ServiceGap> gaps, List<DependencyGap> dependencyGaps) {
        public Metrics {
            chronologicalTaskIds = List.copyOf(chronologicalTaskIds);
            gaps = List.copyOf(gaps); dependencyGaps = List.copyOf(dependencyGaps);
        }
    }
    public Metrics calculate(Set<String> requiredTaskIds, List<Task> tasks, List<Dependency> dependencies,
                             Map<String, Choice> selected, String institutionZone) {
        Objects.requireNonNull(institutionZone, "explicit institution timezone required");
        if (!ZoneId.getAvailableZoneIds().contains(institutionZone)) throw new IllegalArgumentException("IANA region timezone required");
        var zone = ZoneId.of(institutionZone);
        var required = Set.copyOf(requiredTaskIds); var input = List.copyOf(tasks);
        var edges = List.copyOf(dependencies); var witness = Map.copyOf(selected);
        FiniteCandidateScheduler.validate(required, input, edges);
        var violations = new FinitePlanTimeVerifier().verify(input, edges, witness);
        if (!violations.isEmpty()) throw new IllegalArgumentException("invalid time witness: " + violations);
        var order = new ArrayList<>(witness.keySet());
        order.sort(Comparator.comparing((String id) -> witness.get(id).service().start()).thenComparing(id -> id));
        var first = witness.get(order.getFirst()).service();
        var last = witness.get(order.getLast()).service();
        Duration total = Duration.ZERO, same = Duration.ZERO, overnight = Duration.ZERO, directMinimum = Duration.ZERO;
        var startDates = new HashSet<LocalDate>(); var gaps = new ArrayList<ServiceGap>();
        var positions = new HashMap<String, Integer>();
        for (int i = 0; i < order.size(); i++) {
            var id = order.get(i); var period = witness.get(id).service(); positions.put(id, i);
            total = total.plus(period.duration()); startDates.add(period.start().atZone(zone).toLocalDate());
            if (i == 0) continue;
            var before = order.get(i - 1); var previous = witness.get(before).service();
            var elapsed = Duration.between(previous.end(), period.start());
            var endDate = previous.end().atZone(zone).toLocalDate();
            var startDate = period.start().atZone(zone).toLocalDate();
            boolean sameDate = endDate.equals(startDate);
            Duration minimum = Duration.ZERO;
            for (var edge : edges) if (edge.before().equals(before) && edge.after().equals(id)) minimum = edge.minimumGap();
            if (sameDate) { same = same.plus(elapsed); directMinimum = directMinimum.plus(minimum); }
            else overnight = overnight.plus(elapsed);
            gaps.add(new ServiceGap(before, id, elapsed, endDate, startDate, sameDate, minimum));
        }
        var dependencyGaps = new ArrayList<DependencyGap>();
        var sortedEdges = new ArrayList<>(edges);
        sortedEdges.sort(Comparator.comparing(Dependency::before).thenComparing(Dependency::after));
        for (var edge : sortedEdges) dependencyGaps.add(new DependencyGap(edge.before(), edge.after(), edge.minimumGap(),
                Duration.between(witness.get(edge.before()).service().end(), witness.get(edge.after()).service().start()),
                positions.get(edge.after()) == positions.get(edge.before()) + 1));
        long days = ChronoUnit.DAYS.between(first.start().atZone(zone).toLocalDate(), last.end().minusNanos(1).atZone(zone).toLocalDate()) + 1;
        return new Metrics(DEFINITION_VERSION, institutionZone, Duration.between(first.start(), last.end()), total,
                same, overnight, directMinimum, startDates.size(), days, order, gaps, dependencyGaps);
    }
}
