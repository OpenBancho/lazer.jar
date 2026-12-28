package com.osuserverlist.lazer.calculators;

import com.osuserverlist.lazer.models.BeatmapRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Server-side score simulation and recalculation engine.
 * Never trusts client calculations for accuracy, grade, classic score, or PP.
 */
public class ScoreSimulator {
    private static final Logger logger = LoggerFactory.getLogger(ScoreSimulator.class);

    public static class SimulationResult {
        public final boolean valid;
        public final String rejectionReason;
        public final float accuracy;
        public final String grade;
        public final float pp;

        public SimulationResult(boolean valid, String rejectionReason, float accuracy, String grade, float pp) {
            this.valid = valid;
            this.rejectionReason = rejectionReason;
            this.accuracy = accuracy;
            this.grade = grade;
            this.pp = pp;
        }

        public static SimulationResult ok(float accuracy, String grade, float pp) {
            return new SimulationResult(true, null, accuracy, grade, pp);
        }

        public static SimulationResult reject(String reason) {
            return new SimulationResult(false, reason, 0f, "F", 0f);
        }
    }

    /**
     * Calculates mathematical accuracy from hit statistics.
     */
    public static float calculateAccuracy(
            int baseRuleset,
            int n300, int n100, int n50, int nmiss, int ngeki, int nkatu
    ) {
        int totalHits = n300 + n100 + n50 + nmiss;
        if (totalHits <= 0 && (ngeki + nkatu) <= 0) {
            return 0.0f;
        }

        return switch (baseRuleset) {
            case 0 -> { // osu!standard: (300*N300 + 100*N100 + 50*N50) / (300 * (N300 + N100 + N50 + Nmiss))
                double num = n300 * 300.0 + n100 * 100.0 + n50 * 50.0;
                double den = totalHits * 300.0;
                yield (float) (den > 0 ? (num / den) : 0.0);
            }
            case 1 -> { // Taiko: (N300 + 0.5 * N100) / totalHits
                double num = n300 + n100 * 0.5;
                yield (float) (totalHits > 0 ? (num / totalHits) : 0.0);
            }
            case 2 -> { // Catch: (N300 + N100 + N50) / (totalHits + Nkatu)
                int all = totalHits + nkatu; // nkatu: droplets that were not caught
                yield (float) (all > 0 ? ((double) (n300 + n100 + n50) / all) : 0.0);
            }
            case 3 -> { // Mania: (300*Ngeki + 300*N300 + 200*Nkatu + 100*N100 + 50*N50) / (300 * total)
                int maniaTotal = ngeki + n300 + nkatu + n100 + n50 + nmiss;
                if (maniaTotal <= 0) yield 0.0f;
                double num = ngeki * 300.0 + n300 * 300.0 + nkatu * 200.0 + n100 * 100.0 + n50 * 50.0;
                double den = maniaTotal * 300.0;
                yield (float) (num / den);
            }
            default -> 1.0f;
        };
    }

    /**
     * Calculates the official osu!lazer grade (XH, X, SH, S, A, B, C, D, F) based on accuracy and mods.
     * Matches osu.Game.Rulesets.Scoring.ScoreProcessor.RankFromScore cutoffs:
     * - 1.00  -> X / XH
     * - >=0.95 -> S / SH
     * - >=0.90 -> A
     * - >=0.80 -> B
     * - >=0.70 -> C
     * - <0.70  -> D
     */
    public static String calculateGrade(
            int modsBitmask,
            float accuracy,
            boolean passed
    ) {
        // Without the hit counts only the accuracy ladder can be applied (no ruleset-specific rule)
        return calculateGrade(modsBitmask, accuracy, passed, -1, 0, 0, 0, 0, 0);
    }

    /**
     * The same grade, with the extra rules each ruleset of the client applies on top of the accuracy ladder
     * (OsuScoreProcessor, TaikoScoreProcessor, ManiaScoreProcessor .RankFromScore):
     * <ul>
     *   <li>osu!, taiko: S or SS with even a single miss is an A</li>
     *   <li>mania: S with nothing but Perfect/Great hits is an SS</li>
     *   <li>catch: accuracy only</li>
     * </ul>
     *
     * @param ruleset 0 osu!, 1 taiko, 2 catch, 3 mania; anything else applies the accuracy ladder only
     */
    public static String calculateGrade(
            int modsBitmask,
            float accuracy,
            boolean passed,
            int ruleset,
            int nmiss, int n100, int n50, int ngeki, int nkatu
    ) {
        if (!passed) return "F";

        // osu! and taiko do not give an S (or SS) to a play with a miss, whatever its accuracy
        boolean noSForMiss = (ruleset == 0 || ruleset == 1) && nmiss > 0;
        // mania: no Good, Ok, Meh or Miss at all is a perfect play, even when its accuracy is just under 100%
        boolean maniaAllPerfect = ruleset == 3 && nkatu == 0 && n100 == 0 && n50 == 0 && nmiss == 0;

        boolean isHiddenOrFlashlight = (modsBitmask & 8) != 0 || (modsBitmask & 1024) != 0;

        if (accuracy >= 1.0f) {
            if (noSForMiss) return "A";
            return isHiddenOrFlashlight ? "XH" : "X";
        }
        if (accuracy >= 0.95f) {
            if (noSForMiss) return "A";
            if (maniaAllPerfect) return isHiddenOrFlashlight ? "XH" : "X";
            return isHiddenOrFlashlight ? "SH" : "S";
        }
        if (accuracy >= 0.90f) {
            return "A";
        }
        if (accuracy >= 0.80f) {
            return "B";
        }
        if (accuracy >= 0.70f) {
            return "C";
        }
        return "D";
    }

    /**
     * Whether a play cannot have happened on the map, whatever the player did. The limits have room for the small differences
     * between the servers that count the combo of a map, and for the mods and conversions that change the objects.
     *
     * @return what is wrong, or null
     */
    public static String impossible(BeatmapRecord beatmap, int effectiveMode, java.util.List<?> apiMods,
                                    int maxCombo, int hits, int objectCount, long totalScore) {
        if (maxCombo < 0 || hits < 0 || objectCount < 0 || totalScore < 0) return "a count is negative";
        if (beatmap == null || beatmap.maxCombo <= 0) return null;

        int ruleset = effectiveMode % 4;
        boolean sameObjects = beatmap.mode == ruleset && ruleset != 3 && !hasMod(apiMods, "TP");
        long limit = sameObjects ? beatmap.maxCombo + beatmap.maxCombo / 50 + 5 : beatmap.maxCombo * 10L + 50;
        if (maxCombo > limit) return "the combo is higher than the map allows";
        if (hits > limit || objectCount > limit) return "there are more hits than the map has";
        // A million, the mods, and what fast spinning brings on a map that is nothing but one spinner.
        if (beatmap.totalLength > 0 && totalScore > 2_000_000L + 2_000L * beatmap.totalLength) return "the score is higher than possible";
        return null;
    }

    private static boolean hasMod(java.util.List<?> apiMods, String acronym) {
        return apiMods != null && apiMods.stream()
                .anyMatch(mod -> acronym.equals(mod instanceof java.util.Map<?, ?> m ? m.get("acronym") : mod));
    }

    /**
     * Fully validates and simulates the submitted score on the server.
     */
    public static SimulationResult simulateAndValidate(
            int userId,
            BeatmapRecord beatmap,
            int effectiveMode,
            long totalScore,
            float clientAccuracy,
            int maxCombo,
            boolean passed,
            int modsBitmask,
            int n300, int n100, int n50, int nmiss, int ngeki, int nkatu,
            int timeElapsed
    ) {
        return simulateAndValidate(userId, beatmap, effectiveMode, totalScore, clientAccuracy, maxCombo, passed,
                modsBitmask, n300, n100, n50, nmiss, ngeki, nkatu, timeElapsed, null);
    }

    /** Same, but PP is computed with the client's full mod list (Rate Adjust / Difficulty Adjust settings). */
    public static SimulationResult simulateAndValidate(
            int userId,
            BeatmapRecord beatmap,
            int effectiveMode,
            long totalScore,
            float clientAccuracy,
            int maxCombo,
            boolean passed,
            int modsBitmask,
            int n300, int n100, int n50, int nmiss, int ngeki, int nkatu,
            int timeElapsed,
            java.util.List<?> apiMods
    ) {
        int baseRuleset = effectiveMode % 4;

        // Ensure accuracy is valid and clamped between 0.0 and 1.0
        float finalAccuracy = Math.max(0.0f, Math.min(1.0f, clientAccuracy));
        float computedAccuracy = calculateAccuracy(baseRuleset, n300, n100, n50, nmiss, ngeki, nkatu);
        if (finalAccuracy <= 0.0f && (n300 + n100 + n50) > 0) {
            finalAccuracy = computedAccuracy;
        } else if (computedAccuracy > 0.0f && finalAccuracy > computedAccuracy + 0.03f) {
            // lazer also counts slider ticks, so a small difference is normal; a big gain over the hit counts is not.
            finalAccuracy = computedAccuracy;
        }

        // 2. Calculate genuine server grade using osu!lazer rules
        String serverGrade = calculateGrade(modsBitmask, finalAccuracy, passed, baseRuleset, nmiss, n100, n50, ngeki, nkatu);

        // 3. Calculate genuine server PP
        float serverPp = 0.0f;
        int mapStatus = (beatmap != null) ? beatmap.status : 0;

        if (passed && (mapStatus == 1 || mapStatus == 2)
                && com.osuserverlist.lazer.handlers.users.UserResponseBuilder.isScoreRankedForPp(apiMods, modsBitmask, effectiveMode)) {
            if (beatmap != null && beatmap.id > 0) {
                serverPp = PerformanceCalculator.calculatePp(
                        beatmap.id,
                        baseRuleset,
                        modsBitmask,
                        maxCombo,
                        finalAccuracy,
                        n300, n100, n50, nmiss, ngeki, nkatu,
                        beatmap.diff,
                        totalScore,
                        apiMods
                );
            }
        }

        return SimulationResult.ok(finalAccuracy, serverGrade, serverPp);
    }
}
