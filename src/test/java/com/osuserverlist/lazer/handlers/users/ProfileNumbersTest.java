package com.osuserverlist.lazer.handlers.users;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.osuserverlist.lazer.handlers.users.ProfileNumbers.ChallengeDay;

class ProfileNumbersTest {
    /** A Wednesday, the last day of a week. */
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 23);

    @Test
    void countsDaysAndWeeksInARow() {
        Map<String, Object> numbers = ProfileNumbers.dailyChallenge(4, List.of(
                new ChallengeDay(TODAY.minusDays(30), 1, 1),
                new ChallengeDay(TODAY.minusDays(9), 5, 20), new ChallengeDay(TODAY.minusDays(8), 2, 20), new ChallengeDay(TODAY.minusDays(7), 11, 20),
                new ChallengeDay(TODAY.minusDays(1), 3, 4), new ChallengeDay(TODAY, 1, 1)), TODAY);
        assertEquals(3, numbers.get("daily_streak_best"));
        assertEquals(2, numbers.get("daily_streak_current"));
        assertEquals(2, numbers.get("weekly_streak_current"));
        assertEquals(6, numbers.get("playcount"));
        // The first one was alone, the second of twenty is among the best tenth, and today is not over.
        assertEquals(2, numbers.get("top_10p_placements"));
        assertEquals(3, numbers.get("top_50p_placements"));
        assertEquals("2026-12-23T00:00:00Z", numbers.get("last_update"));
    }

    @Test
    void aStreakEndsAfterADayWithoutAPlay() {
        List<ChallengeDay> days = List.of(new ChallengeDay(TODAY.minusDays(3), 1, 1), new ChallengeDay(TODAY.minusDays(2), 1, 1));
        assertEquals(0, ProfileNumbers.dailyChallenge(4, days, TODAY).get("daily_streak_current"));
        assertEquals(1, ProfileNumbers.dailyChallenge(4, days, TODAY).get("weekly_streak_current"));
        assertEquals(2, ProfileNumbers.dailyChallenge(4, days, TODAY.minusDays(1)).get("daily_streak_current"));
    }

    @Test
    void whoNeverPlayedHasAnEmptyBox() {
        Map<String, Object> numbers = ProfileNumbers.dailyChallenge(4, List.of(), TODAY);
        assertEquals(0, numbers.get("playcount"));
        assertNull(numbers.get("last_update"));
    }

    @Test
    void playStylesAreTheBitsOfTheWebsite() {
        assertEquals(List.of("mouse", "keyboard"), ProfileExtras.playStyles(5));
        assertEquals(List.of("tablet", "touch"), ProfileExtras.playStyles(10));
    }
}
