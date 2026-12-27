package com.osuserverlist.lazer.online;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import org.msgpack.value.Value;
import org.msgpack.value.ValueFactory;

/** The numbers and fields are those of UserActivity in the game. */
class SharedActivityTest {
    private static Value client(int type, Value... fields) {
        return ValueFactory.newArray(ValueFactory.newInteger(type), ValueFactory.newArray(fields));
    }

    @Test
    void aPlayIsTheSameInBothDirections() {
        Value solo = client(12, ValueFactory.newInteger(75), ValueFactory.newString("Kenji Ninuma - DISCO PRINCE [Normal]"),
                ValueFactory.newInteger(3), ValueFactory.newString("Smashing keys"));
        SharedActivity activity = SharedActivity.fromClient(solo);
        assertEquals("playing", activity.kind());
        assertEquals(75, activity.beatmapId());
        assertEquals(3, activity.mode());
        assertEquals(solo, SharedActivity.parse(activity.toJson()).toClient());
    }

    @Test
    void aRoomOfStableCannotBeJoined() {
        SharedActivity room = SharedActivity.parse("{\"kind\":\"room\",\"title\":\"a - b [c]\",\"beatmap_id\":0,\"mode\":0,\"room\":\"My room\"}");
        assertEquals(client(22, ValueFactory.newInteger(-1), ValueFactory.newString("My room")), room.toClient());
    }

    @Test
    void whatIsUnknownOrBrokenShowsNothing() {
        assertNull(SharedActivity.parse("{\"kind\":\"idle\"}").toClient());
        assertNull(SharedActivity.parse("broken").toClient());
        assertEquals("idle", SharedActivity.fromClient(null).kind());
        assertEquals("idle", SharedActivity.fromClient(client(11)).kind());
        assertEquals("playing", SharedActivity.fromClient(client(12)).kind());
        assertEquals("idle", SharedActivity.fromClient(ValueFactory.newString("x")).kind());
    }
}
