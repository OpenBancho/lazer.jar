package com.osuserverlist.lazer;

import com.osuserverlist.lazer.handlers.chat.NotificationsHandler;
import com.osuserverlist.lazer.handlers.rooms.RoomHandler;
import com.osuserverlist.lazer.models.MultiplayerRoomData.Countdown;
import com.osuserverlist.lazer.models.MultiplayerRoomData.Room;
import com.osuserverlist.lazer.models.MultiplayerRoomData.RoomUser;
import com.osuserverlist.lazer.signalr.MultiplayerHubCodec;
import org.junit.jupiter.api.Test;
import org.msgpack.core.MessagePack;
import org.msgpack.core.MessagePacker;
import org.msgpack.core.MessageUnpacker;
import org.msgpack.value.ArrayValue;
import org.msgpack.value.Value;

import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class Wave2Tests {

    @Test
    void packMultiplayerRoomAndUserEncodeTeamVersusAndCountdowns() throws Exception {
        Room room = new Room(7L, 10);
        room.settings.matchType = 2; // TeamVersus
        RoomUser red = new RoomUser(10);
        red.team = 0;
        RoomUser blue = new RoomUser(20);
        blue.team = 1;
        room.users.put(10, red);
        room.users.put(20, blue);

        long now = System.currentTimeMillis();
        room.activeCountdowns.add(new Countdown(42, 5000L, now + 5000L, "match_start"));

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (MessagePacker packer = MessagePack.newDefaultPacker(out)) {
            MultiplayerHubCodec.packMultiplayerRoom(packer, room);
        }

        try (MessageUnpacker unpacker = MessagePack.newDefaultUnpacker(out.toByteArray())) {
            ArrayValue arr = unpacker.unpackValue().asArrayValue();
            assertEquals(9, arr.size());
            assertEquals(7L, arr.get(0).asIntegerValue().asLong());

            // Key 4: Host (user 10, team 0)
            ArrayValue hostArr = arr.get(4).asArrayValue();
            ArrayValue hostMatchState = hostArr.get(4).asArrayValue();
            assertEquals(0, hostMatchState.get(0).asIntegerValue().asInt()); // TeamVersusUserState tag
            assertEquals(0, hostMatchState.get(1).asArrayValue().get(0).asIntegerValue().asInt());

            // Key 5: TeamVersusRoomState
            ArrayValue roomMatchState = arr.get(5).asArrayValue();
            assertEquals(0, roomMatchState.get(0).asIntegerValue().asInt());
            ArrayValue teams = roomMatchState.get(1).asArrayValue().get(0).asArrayValue();
            assertEquals(2, teams.size());
            assertEquals("Team Blue", teams.get(1).asArrayValue().get(1).asStringValue().asString());

            // Key 7: ActiveCountdowns
            ArrayValue cds = arr.get(7).asArrayValue();
            assertEquals(1, cds.size());
            ArrayValue cd = cds.get(0).asArrayValue();
            assertEquals(0, cd.get(0).asIntegerValue().asInt()); // match_start tag
            ArrayValue cdPayload = cd.get(1).asArrayValue();
            assertEquals(42, cdPayload.get(0).asIntegerValue().asInt());
            assertTrue(cdPayload.get(1).asIntegerValue().asLong() >= 0);
        }

        // Also check blue user encoding
        ByteArrayOutputStream userOut = new ByteArrayOutputStream();
        try (MessagePacker packer = MessagePack.newDefaultPacker(userOut)) {
            MultiplayerHubCodec.packRoomUser(packer, blue, 2);
        }
        try (MessageUnpacker unpacker = MessagePack.newDefaultUnpacker(userOut.toByteArray())) {
            ArrayValue uArr = unpacker.unpackValue().asArrayValue();
            assertEquals(20, uArr.get(0).asIntegerValue().asInt());
            assertEquals(1, uArr.get(4).asArrayValue().get(1).asArrayValue().get(0).asIntegerValue().asInt());
        }
    }

    @Test
    void notificationsFormatMatchesExpectedSchema() {
        Instant at = Instant.parse("2026-12-27T01:00:00Z");
        Map<String, Object> n = NotificationsHandler.formatNotification(
                99L, "comment_reply", "comment", false, at, Map.of("comment_id", 5, "username", "Alice"));
        assertEquals(99L, n.get("id"));
        assertEquals("comment_reply", n.get("name"));
        assertEquals("comment", n.get("category"));
        assertEquals(false, n.get("is_read"));
        assertEquals("2026-12-27T01:00:00Z", n.get("created_at"));
        assertEquals("Alice", ((Map<?, ?>) n.get("details")).get("username"));
    }

    @Test
    void roomScoresAroundSlicesProperly() {
        List<Map<String, Object>> scores = List.of(
                Map.of("id", 1L), Map.of("id", 2L), Map.of("id", 3L), Map.of("id", 4L), Map.of("id", 5L)
        );

        // Middle element (id 3, index 2)
        Map<String, Object> mid = RoomHandler.sliceAround(scores, 3L, 2);
        assertNotNull(mid);
        assertEquals(3, mid.get("position"));
        assertEquals(2, ((List<?>) ((Map<?, ?>) mid.get("higher")).get("scores")).size());
        assertEquals(2, ((List<?>) ((Map<?, ?>) mid.get("lower")).get("scores")).size());
        assertEquals(2, ((Map<?, ?>) mid.get("higher")).get("total"));
        assertEquals(2, ((Map<?, ?>) mid.get("lower")).get("total"));

        // Top edge (id 1)
        Map<String, Object> top = RoomHandler.sliceAround(scores, 1L, 2);
        assertEquals(1, top.get("position"));
        assertEquals(0, ((List<?>) ((Map<?, ?>) top.get("higher")).get("scores")).size());
        assertEquals(2, ((List<?>) ((Map<?, ?>) top.get("lower")).get("scores")).size());

        // Bottom edge (id 5)
        Map<String, Object> bot = RoomHandler.sliceAround(scores, 5L, 2);
        assertEquals(5, bot.get("position"));
        assertEquals(2, ((List<?>) ((Map<?, ?>) bot.get("higher")).get("scores")).size());
        assertEquals(0, ((List<?>) ((Map<?, ?>) bot.get("lower")).get("scores")).size());

        // Missing score
        assertNull(RoomHandler.sliceAround(scores, 999L, 2));
    }
}
