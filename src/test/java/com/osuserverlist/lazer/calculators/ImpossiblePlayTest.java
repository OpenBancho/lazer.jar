package com.osuserverlist.lazer.calculators;

import com.osuserverlist.lazer.models.BeatmapRecord;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ImpossiblePlayTest {
    private static String check(int mode, int combo, int hits, long score, List<?> mods) {
        BeatmapRecord map = new BeatmapRecord();
        map.maxCombo = 1000;
        map.totalLength = 120;
        return ScoreSimulator.impossible(map, mode, mods, combo, hits, hits, score);
    }

    @Test
    void realPlaysPass() {
        assertNull(check(0, 1000, 700, 1_250_000, List.of()));
        assertNull(check(4, 1000, 700, 1_250_000, List.of(Map.of("acronym", "RX"))));
        // The same map in mania has other objects, and so has target practice.
        assertNull(check(3, 2400, 2400, 1_000_000, List.of()));
        assertNull(check(0, 1500, 1500, 1_000_000, List.of(Map.of("acronym", "TP"))));
        assertNull(ScoreSimulator.impossible(null, 0, null, 5000, 5000, 5000, 1));
    }

    @Test
    void impossibleOnesDoNot() {
        assertNotNull(check(0, 99_999, 700, 1_000_000, List.of()));
        assertNotNull(check(0, 1000, 90_000, 1_000_000, List.of()));
        assertNotNull(check(0, 1000, 700, 99_900_000, List.of()));
        assertNotNull(check(0, 1000, -1, 1_000_000, List.of()));
    }
}
