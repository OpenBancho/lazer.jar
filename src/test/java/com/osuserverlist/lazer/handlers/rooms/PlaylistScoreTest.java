package com.osuserverlist.lazer.handlers.rooms;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class PlaylistScoreTest {

    private static final List<Map<String, Object>> RANKED = List.of(
            Map.of("id", 30L, "total_score", 900), Map.of("id", 10L, "total_score", 800), Map.of("id", 20L, "total_score", 700));

    @Test
    void aScoreComesWithItsPlaceAndItsNeighbours() {
        Map<String, Object> score = RoomHandler.scoreWithNeighbours(RANKED, 10);
        assertEquals(10L, score.get("id"));
        assertEquals(800, score.get("total_score"));
        assertEquals(2, score.get("position"));
        Map<?, ?> around = (Map<?, ?>) score.get("scores_around");
        assertEquals(List.of(RANKED.get(0)), ((Map<?, ?>) around.get("higher")).get("scores"));
        assertEquals(List.of(RANKED.get(2)), ((Map<?, ?>) around.get("lower")).get("scores"));
        assertFalse(RANKED.get(1).containsKey("position"));
    }

    @Test
    void anUnknownScoreIsNotFound() {
        assertNull(RoomHandler.scoreWithNeighbours(RANKED, 99));
    }
}
