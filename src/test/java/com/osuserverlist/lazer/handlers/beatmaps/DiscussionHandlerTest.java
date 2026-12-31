package com.osuserverlist.lazer.handlers.beatmaps;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class DiscussionHandlerTest {
    @Test
    void aPlaceFromTheEditorIsFound() {
        assertEquals(72_345, DiscussionHandler.moment("01:12:345 (1,2,3) - too far apart"));
        assertEquals(6_000_005, DiscussionHandler.moment("100:00.005 - late"));
        assertNull(DiscussionHandler.moment("see 01:12:345"));
        assertNull(DiscussionHandler.moment("1:2"));
    }
}
