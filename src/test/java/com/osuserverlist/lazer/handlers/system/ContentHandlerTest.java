package com.osuserverlist.lazer.handlers.system;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

class ContentHandlerTest {

    @Test
    void newsTimesLieInThePast() {
        assertEquals(Instant.parse("2025-03-01T10:00:00Z"), ContentHandler.pastTime("2025-03-01T12:00:00+02:00").toInstant());
        assertNull(ContentHandler.pastTime(Instant.now().plusSeconds(3600).toString()));
        assertNull(ContentHandler.pastTime("1969-01-01T00:00:00Z"));
        assertNull(ContentHandler.pastTime("yesterday"));
        assertNull(ContentHandler.pastTime(""));
    }

    @Test
    void changelogEntriesAreWhatTheGameCanRead() throws Exception {
        assertEquals(List.of(Map.of("title", "Faster", "type", "misc", "major", true)), entries("[{\"title\":\"Faster\",\"major\":true}]"));
        assertEquals(List.of(), entries("null"));
        assertNull(entries("{\"title\":\"x\"}"));
        assertNull(entries("[\"x\"]"));
        assertNull(entries("[{\"type\":\"add\"}]"));
        assertNull(entries("[{\"title\":\"x\",\"type\":\"unknown\"}]"));
    }

    private static List<Map<String, Object>> entries(String json) throws Exception {
        JsonNode node = new ObjectMapper().readTree(json);
        return ContentHandler.changelogEntries(node);
    }

    @Test
    void wikiPathsSurviveAnAddress() {
        for (String good : List.of("Rules", "Rules/Multi_accounts", "FAQ v2.0", "Regeln/Überblick")) {
            assertTrue(ContentHandler.isWikiPath(good), good);
        }
        for (String bad : List.of("", "/Rules", "Rules/", "a//b", "../secret", "a/../b", "a?b", "a#b", "a%2Fb", "a\\b", "a\nb\nc", "<b>", "x".repeat(191))) {
            assertFalse(ContentHandler.isWikiPath(bad), bad);
        }
    }
}
