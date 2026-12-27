package com.osuserverlist.lazer.multiplayer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.LocalDate;

import org.junit.jupiter.api.Test;

class DailyChallengeServiceTest {

    @Test
    void daysAfterTodayStaySecret() {
        LocalDate today = LocalDate.of(2026, 12, 26);
        assertEquals(today, DailyChallengeService.publicDay("2026-12-26", today));
        assertEquals(today.minusDays(1), DailyChallengeService.publicDay("2026-12-25", today));
        assertNull(DailyChallengeService.publicDay("2026-12-27", today));
        assertNull(DailyChallengeService.publicDay("today", today));
        assertNull(DailyChallengeService.publicDay("2026-02-30", today));
    }
}
