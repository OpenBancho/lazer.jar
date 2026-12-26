package com.osuserverlist.lazer.plugin;

import com.osuserverlist.lazer.plugin.api.ScoreAttempt;

/** Refuses scores that are broken data and would damage the leaderboards. Whether a score is a cheat is a plugin's job. */
public final class ScoreRules {

    private ScoreRules() {
    }

    /** @return the reason, or null when the data is sound */
    public static String problem(ScoreAttempt a) {
        if (a.ruleset() < 0 || a.ruleset() > 11) {
            return "Invalid ruleset ID: " + a.ruleset();
        }
        if (a.totalScore() < 0 || a.totalScoreWithoutMods() < 0) {
            return "Negative score value: total=" + a.totalScore() + ", withoutMods=" + a.totalScoreWithoutMods();
        }
        if (a.maxCombo() < 0) {
            return "Negative max combo: " + a.maxCombo();
        }
        // Written so that NaN, which fails every comparison, is refused too.
        if (!(a.accuracy() >= 0.0f && a.accuracy() <= 1.0005f)) {
            return "Invalid accuracy value: " + a.accuracy();
        }
        if (!(a.pp() >= 0.0f && a.pp() <= Float.MAX_VALUE)) {
            return "Invalid PP value: " + a.pp();
        }
        if (a.n300() < 0 || a.n100() < 0 || a.n50() < 0 || a.misses() < 0 || a.geki() < 0 || a.katu() < 0) {
            return "Negative hitcount statistics";
        }
        return null;
    }
}
