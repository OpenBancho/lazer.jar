package com.osuserverlist.lazer.multiplayer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.osuserverlist.lazer.models.MultiplayerRoomData.PlaylistItem;
import com.osuserverlist.lazer.models.MultiplayerRoomData.Room;

class PlaylistRoomTest {

    private static Room playlist(MultiplayerManager manager) {
        PlaylistItem item = new PlaylistItem();
        item.beatmapId = 75;
        item.requiredMods.add(Map.of("acronym", "HD"));
        return manager.createRoom(5, "Weekly", "secret", 0, 0, 60, 3, List.of(item), "normal");
    }

    @Test
    void aPlaylistRunsUntilItsTimeIsUpAndStaysItsHosts() {
        MultiplayerManager manager = new MultiplayerManager(null);
        Room room = playlist(manager);
        manager.leaveRoom(room.roomId, 5);
        assertFalse(room.isEnded());
        for (int user = 100; user < 130; user++) assertNotNull(manager.joinRoom(room.roomId, user, "secret"));
        assertEquals(5, room.hostUserId);
    }

    @Test
    void aLiveRoomStillClosesWhenTheLastPlayerLeaves() {
        MultiplayerManager manager = new MultiplayerManager(null);
        Room room = manager.createRoom(5, "Live", "", 1, 0, null, null, List.of(new PlaylistItem()), "realtime");
        manager.leaveRoom(room.roomId, 5);
        assertTrue(room.isEnded());
    }

    @Test
    void aSavedPlaylistComesBackWithItsScores() throws Exception {
        MultiplayerManager before = new MultiplayerManager(null);
        playlist(before);
        Room room = playlist(before);
        long item = room.playlist.get(0).id;

        MultiplayerManager after = new MultiplayerManager(null);
        after.restoreRoom(RoomStore.fromJson(RoomStore.toJson(room, before.getRoomEvents(room.roomId))));
        after.restoreScore(room.roomId, item, Map.of("id", 9L, "user_id", 7, "total_score", 500), 7, 500, 0.9, 40, 0);

        Room restored = after.getRoom(room.roomId);
        assertEquals("Weekly", restored.name);
        assertEquals("secret", restored.settings.password);
        assertEquals(5, restored.hostUserId);
        assertEquals(3, restored.maxAttempts);
        assertEquals(room.endsAt, restored.endsAt);
        assertEquals(75, restored.playlist.get(0).beatmapId);
        assertEquals(List.of(Map.of("acronym", "HD")), restored.playlist.get(0).requiredMods);
        assertTrue(restored.recentParticipants.contains(5));
        assertTrue(restored.users.isEmpty());
        assertEquals("room_created", after.getRoomEvents(room.roomId).get(0).type);
        assertEquals(1, after.getUserRoomAttempts(room.roomId, 7).attempts);

        Room next = playlist(after);
        assertTrue(next.roomId > room.roomId);
        assertTrue(next.playlist.get(0).id > item);
    }
}
