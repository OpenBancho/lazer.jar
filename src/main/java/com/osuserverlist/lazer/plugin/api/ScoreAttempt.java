package com.osuserverlist.lazer.plugin.api;

/**
 * A score as the client submitted it.
 *
 * @param beatmapMaxCombo      0 when the beatmap is unknown
 * @param beatmapLengthSeconds 0 when the beatmap is unknown
 * @param ruleset              0 to 3 for the normal modes, 4 to 7 with relax, 8 to 11 with autopilot
 * @param accuracy             from 0 to 1
 * @param mods                 the mod bits of the stable client
 * @param elapsedMs            time between starting the play and submitting it; 0 when unknown
 */
public record ScoreAttempt(int userId, int beatmapMaxCombo, int beatmapLengthSeconds, int ruleset, long totalScore,
        long totalScoreWithoutMods, float accuracy, int maxCombo, float pp, boolean passed, int mods,
        int n300, int n100, int n50, int misses, int geki, int katu, int elapsedMs) {
}
