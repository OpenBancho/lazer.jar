package com.osuserverlist.lazer.handlers.beatmaps;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.osuserverlist.lazer.handlers.beatmaps.MapSearch.Request;

class MapSearchTest {
    private static Request request(Map<String, String> parameters) {
        return Request.of(parameters::get, 4);
    }

    @Test
    void understandsWhatTheGameSends() {
        Request request = request(Map.of("q", " camellia ", "m", "3", "s", "ranked", "sort", "difficulty_asc", "g", "10", "e", "video.storyboard",
                "r", "XH.S", "nsfw", "false", "cursor[offset]", "50"));
        assertEquals("camellia", request.text());
        assertEquals(3, request.mode());
        assertEquals("beatmaps.difficulty_rating", MapSearch.mirrorSort(request));
        assertFalse(request.descending());
        assertEquals(List.of("XH", "S"), request.grades());
        assertEquals(50, request.offset());
        assertFalse(request.nsfw());
        assertTrue(request.isAboutThePlayer());
    }

    @Test
    void withoutAnythingItIsTheUsualList() {
        Request request = request(Map.of());
        assertEquals(-1, request.mode());
        assertEquals("leaderboard", request.category());
        assertEquals("ranked_date", MapSearch.mirrorSort(request));
        assertFalse(request.isAboutThePlayer());
        assertNull(MapSearch.mirrorSort(request(Map.of("sort", "relevance_desc"))));
    }

    @Test
    void sortsWithoutLookingAtUpperAndLowerCase() throws Exception {
        List<JsonNode> sets = new ArrayList<>();
        new ObjectMapper().readTree("[{\"title\":\"b\"},{\"title\":\"C\"},{\"title\":\"A\"}]").forEach(sets::add);
        assertEquals(List.of("A", "b", "C"), MapSearch.sort(sets, request(Map.of("sort", "title_asc"))).stream().map(s -> s.path("title").asText()).toList());
        assertEquals(List.of("C", "b", "A"), MapSearch.sort(sets, request(Map.of("sort", "title_desc"))).stream().map(s -> s.path("title").asText()).toList());
    }
}
