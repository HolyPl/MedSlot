package com.medslot.domain.agent;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.*;

/**
 * D-M08-07 r1 §2.1: Pure stateless display-order suggestion ranker for a single non-clinical
 * preference ({@code TIME_OF_DAY = MORNING | AFTERNOON}).
 *
 * <p>Rules (institution local service start time):
 * <ul>
 *   <li>{@code MORNING}: {@code [00:00, 12:00)}</li>
 *   <li>{@code AFTERNOON}: {@code [12:00, 18:00)}</li>
 *   <li>{@code [18:00, 24:00)}: matches neither</li>
 * </ul>
 * Never mutates candidates, never drops candidates, never invents candidates, and never infers
 * preference from device names, raw chat text, or the JVM default timezone.
 */
public final class TimeOfDayPreferenceRanker {

    private static final LocalTime NOON = LocalTime.of(12, 0);
    private static final LocalTime EVENING = LocalTime.of(18, 0);

    private TimeOfDayPreferenceRanker() {}

    public enum TimeOfDayPreference {
        MORNING,
        AFTERNOON
    }

    public record CandidateInput(
        int rank,
        String candidateAlias,
        List<Instant> itemServiceStarts
    ) {}

    public record RankingResult(
        List<String> baseOrder,
        List<String> suggestedOrder,
        Map<String, Integer> aliasToDisplayOrder,
        boolean reordered
    ) {
        public RankingResult {
            baseOrder = baseOrder == null ? List.of() : List.copyOf(baseOrder);
            suggestedOrder = suggestedOrder == null ? List.of() : List.copyOf(suggestedOrder);
            aliasToDisplayOrder = aliasToDisplayOrder == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(aliasToDisplayOrder));
        }
    }

    /**
     * Computes a suggested display order over already-verified candidates without mutating them.
     *
     * <p>Returns the base rank order with {@code reordered=false} whenever there is no active
     * preference, explicit constraints/ambiguities override it, timezone or candidate metadata
     * is missing/invalid, all candidates tie, or the resulting order equals the base order.
     */
    public static RankingResult rank(
        List<CandidateInput> candidates,
        ZoneId trustedZone,
        boolean overriddenOrAmbiguous,
        TimeOfDayPreference preference
    ) {
        if (candidates == null || candidates.isEmpty()) {
            return new RankingResult(List.of(), List.of(), Map.of(), false);
        }

        List<CandidateInput> base = new ArrayList<>(candidates.size());
        Set<String> seenAliases = new HashSet<>();
        boolean metadataValid = true;
        for (CandidateInput c : candidates) {
            if (c == null) {
                metadataValid = false;
                continue;
            }
            base.add(c);
            if (c.candidateAlias() == null || c.candidateAlias().isBlank() || !seenAliases.add(c.candidateAlias())) {
                metadataValid = false;
            }
            if (c.itemServiceStarts() == null || c.itemServiceStarts().isEmpty()) {
                metadataValid = false;
            } else {
                for (Instant start : c.itemServiceStarts()) {
                    if (start == null) {
                        metadataValid = false;
                        break;
                    }
                }
            }
        }
        base.sort(Comparator.comparingInt(CandidateInput::rank));

        List<String> baseOrder = new ArrayList<>(base.size());
        for (CandidateInput c : base) {
            baseOrder.add(c.candidateAlias());
        }

        if (preference == null || overriddenOrAmbiguous || trustedZone == null || !metadataValid) {
            return fallback(baseOrder);
        }

        // Compute per-candidate hit count (1 vote per item service start in trusted local zone).
        List<Scored> scored = new ArrayList<>(base.size());
        for (CandidateInput c : base) {
            int hits = 0;
            for (Instant start : c.itemServiceStarts()) {
                LocalTime local = start.atZone(trustedZone).toLocalTime();
                if (matches(local, preference)) {
                    hits++;
                }
            }
            scored.add(new Scored(c, hits));
        }

        // Stable sort by (-hit(c), rank ascending).
        scored.sort(Comparator.comparingInt((Scored s) -> -s.hits())
            .thenComparingInt(s -> s.candidate().rank()));

        List<String> suggested = new ArrayList<>(scored.size());
        for (Scored s : scored) {
            suggested.add(s.candidate().candidateAlias());
        }

        boolean reordered = !suggested.equals(baseOrder);
        if (!reordered) {
            return fallback(baseOrder);
        }
        return new RankingResult(baseOrder, suggested, displayOrderMap(suggested), true);
    }

    private static boolean matches(LocalTime local, TimeOfDayPreference preference) {
        return switch (preference) {
            case MORNING -> local.isBefore(NOON); // [00:00, 12:00)
            case AFTERNOON -> !local.isBefore(NOON) && local.isBefore(EVENING); // [12:00, 18:00)
        };
    }

    private static RankingResult fallback(List<String> baseOrder) {
        return new RankingResult(baseOrder, baseOrder, displayOrderMap(baseOrder), false);
    }

    private static Map<String, Integer> displayOrderMap(List<String> order) {
        LinkedHashMap<String, Integer> map = new LinkedHashMap<>();
        int pos = 1;
        for (String alias : order) {
            if (alias != null && !map.containsKey(alias)) {
                map.put(alias, pos++);
            }
        }
        return map;
    }

    private record Scored(CandidateInput candidate, int hits) {}
}
