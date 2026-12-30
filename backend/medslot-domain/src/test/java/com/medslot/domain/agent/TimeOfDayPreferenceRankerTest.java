package com.medslot.domain.agent;

import com.medslot.domain.agent.TimeOfDayPreferenceRanker.CandidateInput;
import com.medslot.domain.agent.TimeOfDayPreferenceRanker.RankingResult;
import com.medslot.domain.agent.TimeOfDayPreferenceRanker.TimeOfDayPreference;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D-M08-07 r1 §2.1: Fail-first pure unit tests for {@link TimeOfDayPreferenceRanker}.
 * Covers 0-5 candidates, noon/18:00 boundaries, UTC cross-day, DST repeated hour,
 * mixed items, tie-breaking, explicit override/ambiguity, missing metadata, and revocation.
 */
class TimeOfDayPreferenceRankerTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");

    private static Instant sh(int y, int m, int d, int hh, int mm, int ss) {
        return LocalDateTime.of(y, m, d, hh, mm, ss).atZone(SHANGHAI).toInstant();
    }

    @Test
    void emptyAndSingleCandidateNeverReorder() {
        RankingResult empty = TimeOfDayPreferenceRanker.rank(List.of(), SHANGHAI, false, TimeOfDayPreference.MORNING);
        assertEquals(List.of(), empty.baseOrder());
        assertEquals(List.of(), empty.suggestedOrder());
        assertEquals(Map.of(), empty.aliasToDisplayOrder());
        assertFalse(empty.reordered());

        CandidateInput single = new CandidateInput(1, "cand-1", List.of(sh(2026, 12, 29, 9, 0, 0)));
        RankingResult one = TimeOfDayPreferenceRanker.rank(List.of(single), SHANGHAI, false, TimeOfDayPreference.MORNING);
        assertEquals(List.of("cand-1"), one.baseOrder());
        assertEquals(List.of("cand-1"), one.suggestedOrder());
        assertEquals(Map.of("cand-1", 1), one.aliasToDisplayOrder());
        assertFalse(one.reordered());
    }

    @Test
    void morningReordersTwoCandidatesAndAfternoonOrRevokeKeepsBaseOrder() {
        CandidateInput c1 = new CandidateInput(1, "cand-1", List.of(
            sh(2026, 12, 29, 13, 0, 0), sh(2026, 12, 29, 14, 0, 0)));
        CandidateInput c2 = new CandidateInput(2, "cand-2", List.of(
            sh(2026, 12, 29, 9, 0, 0), sh(2026, 12, 29, 10, 0, 0)));
        List<CandidateInput> input = new ArrayList<>(List.of(c2, c1)); // unsorted input list

        RankingResult morning = TimeOfDayPreferenceRanker.rank(input, SHANGHAI, false, TimeOfDayPreference.MORNING);
        assertEquals(List.of("cand-1", "cand-2"), morning.baseOrder());
        assertEquals(List.of("cand-2", "cand-1"), morning.suggestedOrder());
        assertEquals(Map.of("cand-2", 1, "cand-1", 2), morning.aliasToDisplayOrder());
        assertTrue(morning.reordered());

        RankingResult afternoon = TimeOfDayPreferenceRanker.rank(input, SHANGHAI, false, TimeOfDayPreference.AFTERNOON);
        assertEquals(List.of("cand-1", "cand-2"), afternoon.suggestedOrder());
        assertEquals(Map.of("cand-1", 1, "cand-2", 2), afternoon.aliasToDisplayOrder());
        assertFalse(afternoon.reordered());

        RankingResult revoked = TimeOfDayPreferenceRanker.rank(input, SHANGHAI, false, null);
        assertEquals(List.of("cand-1", "cand-2"), revoked.suggestedOrder());
        assertFalse(revoked.reordered());

        // Original candidate metadata remains completely unchanged.
        assertEquals(1, c1.rank());
        assertEquals("cand-1", c1.candidateAlias());
        assertEquals(sh(2026, 12, 29, 13, 0, 0), c1.itemServiceStarts().get(0));
        assertEquals(2, c2.rank());
        assertEquals("cand-2", c2.candidateAlias());
        assertEquals(sh(2026, 12, 29, 9, 0, 0), c2.itemServiceStarts().get(0));
    }

    @Test
    void localNoonAndEighteenBoundariesAreExact() {
        // 11:59:59 is MORNING; 12:00:00 is AFTERNOON; 18:00:00 and 23:59:59 match neither.
        CandidateInput cNoon = new CandidateInput(1, "cand-noon", List.of(sh(2026, 12, 29, 12, 0, 0)));
        CandidateInput cBeforeNoon = new CandidateInput(2, "cand-115959", List.of(sh(2026, 12, 29, 11, 59, 59)));
        CandidateInput cEvening = new CandidateInput(3, "cand-1800", List.of(sh(2026, 12, 29, 18, 0, 0)));
        CandidateInput cLate = new CandidateInput(4, "cand-235959", List.of(sh(2026, 12, 29, 23, 59, 59)));
        List<CandidateInput> all = List.of(cNoon, cBeforeNoon, cEvening, cLate);

        RankingResult morning = TimeOfDayPreferenceRanker.rank(all, SHANGHAI, false, TimeOfDayPreference.MORNING);
        assertEquals(List.of("cand-115959", "cand-noon", "cand-1800", "cand-235959"), morning.suggestedOrder());
        assertTrue(morning.reordered());

        RankingResult afternoon = TimeOfDayPreferenceRanker.rank(all, SHANGHAI, false, TimeOfDayPreference.AFTERNOON);
        // cand-noon already hits 1 and is rank 1; all others hit 0 and keep rank order -> not reordered!
        assertEquals(List.of("cand-noon", "cand-115959", "cand-1800", "cand-235959"), afternoon.suggestedOrder());
        assertFalse(afternoon.reordered());

        // Afternoon where 18:00 is rank 1 and 17:59:59 is rank 2 -> 17:59:59 moves ahead.
        CandidateInput c18 = new CandidateInput(1, "c-1800", List.of(sh(2026, 12, 29, 18, 0, 0)));
        CandidateInput c1759 = new CandidateInput(2, "c-175959", List.of(sh(2026, 12, 29, 17, 59, 59)));
        RankingResult aftBoundary = TimeOfDayPreferenceRanker.rank(List.of(c18, c1759), SHANGHAI, false, TimeOfDayPreference.AFTERNOON);
        assertEquals(List.of("c-175959", "c-1800"), aftBoundary.suggestedOrder());
        assertTrue(aftBoundary.reordered());
    }

    @Test
    void utcCrossDayUsesTrustedInstitutionZone() {
        // 2026-12-28T16:30:00Z is 2026-12-29 00:30:00 Asia/Shanghai (MORNING), NOT afternoon!
        Instant utcCrossMidnight = Instant.parse("2026-12-28T16:30:00Z");
        // 2026-12-29T04:00:00Z is 2026-12-29 12:00:00 Asia/Shanghai (AFTERNOON).
        Instant utcNoonShanghai = Instant.parse("2026-12-29T04:00:00Z");

        CandidateInput c1 = new CandidateInput(1, "cand-1", List.of(utcNoonShanghai));
        CandidateInput c2 = new CandidateInput(2, "cand-2", List.of(utcCrossMidnight));

        RankingResult morning = TimeOfDayPreferenceRanker.rank(List.of(c1, c2), SHANGHAI, false, TimeOfDayPreference.MORNING);
        assertEquals(List.of("cand-2", "cand-1"), morning.suggestedOrder());
        assertTrue(morning.reordered());

        // Same instants under UTC: 16:30 is AFTERNOON, 04:00 is MORNING -> base order kept for MORNING.
        RankingResult morningUtc = TimeOfDayPreferenceRanker.rank(List.of(c1, c2), ZoneOffset.UTC, false, TimeOfDayPreference.MORNING);
        assertEquals(List.of("cand-1", "cand-2"), morningUtc.suggestedOrder());
        assertFalse(morningUtc.reordered());
    }

    @Test
    void dstRepeatedHourBothCountAsMorning() {
        // 2026-11-01 fall-back in America/New_York: 01:30 EDT (UTC 05:30) and 01:30 EST (UTC 06:30)
        Instant first0130 = Instant.parse("2026-11-01T05:30:00Z");
        Instant second0130 = Instant.parse("2026-11-01T06:30:00Z");
        Instant afternoonNy = Instant.parse("2026-11-01T18:00:00Z"); // 13:00 EST

        CandidateInput c1 = new CandidateInput(1, "cand-1", List.of(afternoonNy, afternoonNy));
        CandidateInput c2 = new CandidateInput(2, "cand-2", List.of(first0130, second0130));

        RankingResult res = TimeOfDayPreferenceRanker.rank(List.of(c1, c2), NEW_YORK, false, TimeOfDayPreference.MORNING);
        assertEquals(List.of("cand-2", "cand-1"), res.suggestedOrder());
        assertTrue(res.reordered());
    }

    @Test
    void mixedItemsVotePerItemAndTiesBreakByOriginalRankWithFiveCandidates() {
        // Five candidates with mixed morning/afternoon/evening items:
        // c1 (rank 1): 0 morning
        // c2 (rank 2): 1 morning + 1 afternoon
        // c3 (rank 3): 2 morning (wins!)
        // c4 (rank 4): 1 morning + 1 evening (ties with c2, stays behind c2 due to rank)
        // c5 (rank 5): 2 morning (ties with c3, stays behind c3 due to rank)
        List<CandidateInput> five = List.of(
            new CandidateInput(1, "c1", List.of(sh(2026, 12, 29, 13, 0, 0), sh(2026, 12, 29, 14, 0, 0))),
            new CandidateInput(2, "c2", List.of(sh(2026, 12, 29, 9, 0, 0), sh(2026, 12, 29, 13, 0, 0))),
            new CandidateInput(3, "c3", List.of(sh(2026, 12, 29, 8, 30, 0), sh(2026, 12, 29, 10, 0, 0))),
            new CandidateInput(4, "c4", List.of(sh(2026, 12, 29, 11, 0, 0), sh(2026, 12, 29, 18, 30, 0))),
            new CandidateInput(5, "c5", List.of(sh(2026, 12, 29, 7, 30, 0), sh(2026, 12, 30, 0, 15, 0)))
        );

        RankingResult morning = TimeOfDayPreferenceRanker.rank(five, SHANGHAI, false, TimeOfDayPreference.MORNING);
        assertEquals(List.of("c1", "c2", "c3", "c4", "c5"), morning.baseOrder());
        assertEquals(List.of("c3", "c5", "c2", "c4", "c1"), morning.suggestedOrder());
        assertEquals(Map.of("c3", 1, "c5", 2, "c2", 3, "c4", 4, "c1", 5), morning.aliasToDisplayOrder());
        assertTrue(morning.reordered());

        // All-tie case must report reordered=false.
        List<CandidateInput> ties = List.of(
            new CandidateInput(1, "t1", List.of(sh(2026, 12, 29, 9, 0, 0))),
            new CandidateInput(2, "t2", List.of(sh(2026, 12, 29, 10, 0, 0)))
        );
        RankingResult tied = TimeOfDayPreferenceRanker.rank(ties, SHANGHAI, false, TimeOfDayPreference.MORNING);
        assertEquals(List.of("t1", "t2"), tied.suggestedOrder());
        assertFalse(tied.reordered());
    }

    @Test
    void overrideNullZoneOrMissingMetadataFallsBackToBaseOrder() {
        CandidateInput c1 = new CandidateInput(1, "cand-1", List.of(sh(2026, 12, 29, 13, 0, 0)));
        CandidateInput c2 = new CandidateInput(2, "cand-2", List.of(sh(2026, 12, 29, 9, 0, 0)));

        // Explicit override / ambiguity
        RankingResult overridden = TimeOfDayPreferenceRanker.rank(List.of(c1, c2), SHANGHAI, true, TimeOfDayPreference.MORNING);
        assertEquals(List.of("cand-1", "cand-2"), overridden.suggestedOrder());
        assertFalse(overridden.reordered());

        // Null zone
        RankingResult noZone = TimeOfDayPreferenceRanker.rank(List.of(c1, c2), null, false, TimeOfDayPreference.MORNING);
        assertEquals(List.of("cand-1", "cand-2"), noZone.suggestedOrder());
        assertFalse(noZone.reordered());

        // Missing item start metadata
        CandidateInput missingStart = new CandidateInput(2, "cand-2", List.of());
        RankingResult missing = TimeOfDayPreferenceRanker.rank(List.of(c1, missingStart), SHANGHAI, false, TimeOfDayPreference.MORNING);
        assertEquals(List.of("cand-1", "cand-2"), missing.suggestedOrder());
        assertFalse(missing.reordered());

        // Null instant element
        List<Instant> withNull = new ArrayList<>();
        withNull.add(null);
        CandidateInput nullInstant = new CandidateInput(2, "cand-2", withNull);
        RankingResult nullItem = TimeOfDayPreferenceRanker.rank(List.of(c1, nullInstant), SHANGHAI, false, TimeOfDayPreference.MORNING);
        assertEquals(List.of("cand-1", "cand-2"), nullItem.suggestedOrder());
        assertFalse(nullItem.reordered());

        // Duplicate candidate alias
        CandidateInput dup = new CandidateInput(2, "cand-1", List.of(sh(2026, 12, 29, 9, 0, 0)));
        RankingResult dupRes = TimeOfDayPreferenceRanker.rank(List.of(c1, dup), SHANGHAI, false, TimeOfDayPreference.MORNING);
        assertFalse(dupRes.reordered());
    }
}
