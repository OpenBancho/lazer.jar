package com.osuserverlist.lazer.handlers.beatmaps;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.junit.jupiter.api.Test;

class SubmittedSearchTest {

    @Test
    void theCategoryDecidesWhichSubmittedSetsShowUp() {
        assertEquals(List.of(1, 2, 3, 4), BeatmapHandler.statusesOf(null));
        assertEquals(List.of(0), BeatmapHandler.statusesOf("pending"));
        assertEquals(List.of(-1), BeatmapHandler.statusesOf("wip"));
        assertEquals(List.of(-2, -1, 0, 1, 2, 3, 4), BeatmapHandler.statusesOf("any"));
        assertEquals(List.of(-2, -1, 0, 1, 2, 3, 4), BeatmapHandler.statusesOf("mine"));
        assertEquals(List.of(), BeatmapHandler.statusesOf("favourites"));
    }
}
