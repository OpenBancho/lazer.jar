package com.osuserverlist.lazer.models;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * What the game knows about a play and the columns of the scores table have no room for: every kind of hit with how many were
 * possible (slider ticks and ends, bonus, ...), the exact accuracy, and the points without the mods. Kept as JSON next to the score.
 */
public record ScoreDetails(Map<String, Integer> statistics, Map<String, Integer> maximumStatistics, double accuracy, long totalScoreWithoutMods) {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<ScoreDetails> TYPE = new TypeReference<>() {};

    public static ScoreDetails of(Map<String, Object> statistics, Map<String, Object> maximumStatistics, double accuracy, long totalScoreWithoutMods) {
        return new ScoreDetails(counted(statistics), counted(maximumStatistics), accuracy, totalScoreWithoutMods);
    }

    private static Map<String, Integer> counted(Map<String, Object> sent) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        if (sent != null) {
            sent.forEach((kind, count) -> {
                if (counts.size() < 24 && kind.matches("[a-z_]{1,32}") && count instanceof Number n && n.intValue() > 0) counts.put(kind, n.intValue());
            });
        }
        return counts;
    }

    public String toJson() {
        try {
            return JSON.writeValueAsString(this);
        } catch (Exception e) {
            return null;
        }
    }

    /** Null for a play that has none, like every play of stable. */
    public static ScoreDetails fromJson(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return JSON.readValue(json, TYPE);
        } catch (Exception e) {
            return null;
        }
    }

    /** The hits as the columns have them: 300, 100, 50, miss, geki, katu. */
    public static int[] columns(int ruleset, Map<String, Object> statistics) {
        Map<String, Object> s = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (statistics != null) s.putAll(statistics);
        if (ruleset % 4 == 2) {
            // Fruits, drops and droplets. Droplets that were not caught are the katu of stable.
            return new int[] {count(s, "great"), count(s, "large_tick_hit"), count(s, "small_tick_hit"),
                    count(s, "miss") + count(s, "large_tick_miss"), 0, count(s, "small_tick_miss")};
        }
        return new int[] {count(s, "great"), count(s, "ok"), count(s, "meh"), count(s, "miss"), count(s, "perfect"), count(s, "good")};
    }

    private static int count(Map<String, Object> statistics, String kind) {
        return statistics.get(kind) instanceof Number n ? Math.max(n.intValue(), 0) : 0;
    }

    /** The same the other way round, for a play that only has the columns. */
    public static Map<String, Integer> statistics(ScoreRecord sc) {
        Map<String, Integer> s = new LinkedHashMap<>();
        switch (sc.mode % 4) {
            case 1 -> {
                s.put("great", sc.n300);
                s.put("ok", sc.n100);
                s.put("miss", sc.nmiss);
                if (sc.ngeki + sc.nkatu > 0) s.put("large_bonus", sc.ngeki + sc.nkatu);
            }
            case 2 -> {
                s.put("great", sc.n300);
                s.put("large_tick_hit", sc.n100);
                s.put("small_tick_hit", sc.n50);
                s.put("small_tick_miss", sc.nkatu);
                s.put("miss", sc.nmiss);
            }
            case 3 -> {
                s.put("perfect", sc.ngeki);
                s.put("great", sc.n300);
                s.put("good", sc.nkatu);
                s.put("ok", sc.n100);
                s.put("meh", sc.n50);
                s.put("miss", sc.nmiss);
            }
            default -> {
                s.put("great", sc.n300);
                s.put("ok", sc.n100);
                s.put("meh", sc.n50);
                s.put("miss", sc.nmiss);
            }
        }
        return s;
    }

    public static Map<String, Integer> maximumStatistics(ScoreRecord sc) {
        Map<String, Integer> s = new LinkedHashMap<>();
        int ruleset = sc.mode % 4;
        int objects = switch (ruleset) {
            case 1 -> sc.n300 + sc.n100 + sc.nmiss;
            case 2 -> sc.n300 + sc.nmiss; // a lost drop is among the misses there, stable does not tell which
            case 3 -> sc.ngeki + sc.n300 + sc.nkatu + sc.n100 + sc.n50 + sc.nmiss;
            default -> sc.n300 + sc.n100 + sc.n50 + sc.nmiss;
        };
        if (objects > 0) s.put(ruleset == 3 ? "perfect" : "great", objects);
        if (ruleset == 2) {
            if (sc.n100 > 0) s.put("large_tick_hit", sc.n100);
            if (sc.n50 + sc.nkatu > 0) s.put("small_tick_hit", sc.n50 + sc.nkatu);
        }
        // What the ticks and ends of sliders add to the combo, stable does not count them one by one.
        int rest = sc.mapMaxCombo - objects - (ruleset == 2 ? sc.n100 : 0);
        if (rest > 0 && ruleset != 1) s.put("legacy_combo_increase", rest);
        return s;
    }
}
