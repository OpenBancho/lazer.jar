package com.osuserverlist.lazer.models;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

class MapDetailsTest {
    private static final String FILE = """
            osu file format v14

            [Metadata]
            Title:Song
            TitleUnicode:歌
            Tags:one two

            [Events]
            //Background and Video events
            0,0,"bg.jpg",0,0
            Video,0,"clip.mp4"
            2,3000,5000

            [HitObjects]
            256,192,1000,1,0,0:0:0:0:
            256,192,2000,5,0,0:0:0:0:
            100,100,2500,2,0,L|200:100,1,100
            256,192,6000,12,0,9000,0:0:0:0:
            """;

    @Test
    void readsAFile() {
        MapDetails details = MapDetails.ofFile(FILE);
        assertEquals(2, details.number("count_normal", 0));
        assertEquals(1, details.number("count_slider", 0));
        assertEquals(1, details.number("count_spinner", 0));
        assertEquals(6, details.number("hit_length", 0));
        assertEquals("歌", details.text("title_unicode"));
        assertEquals("one two", details.text("tags"));
        assertTrue(details.flag("video"));
        assertFalse(details.flag("storyboard"));
    }

    @Test
    void understandsTheAnswerOfOsu() throws Exception {
        MapDetails details = new MapDetails(MapDetails.kept(new ObjectMapper().readTree(
                "{\"beatmap_id\":\"75\",\"count_normal\":\"160\",\"approved_date\":\"2007-10-06 17:46:31\",\"artist_unicode\":null,\"packs\":\"S1\",\"video\":\"0\"}")));
        assertEquals(160, details.number("count_normal", 0));
        assertEquals("2007-10-06T17:46:31Z", details.date("approved_date"));
        assertNull(details.date("last_update"));
        assertEquals("Artist", details.text("artist_unicode", "Artist"));
        assertEquals("", details.text("packs"));
        assertFalse(details.flag("video"));
    }
}
