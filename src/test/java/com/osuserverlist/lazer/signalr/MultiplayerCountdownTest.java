package com.osuserverlist.lazer.signalr;

import com.osuserverlist.lazer.models.MultiplayerRoomData.Countdown;
import com.osuserverlist.lazer.models.MultiplayerRoomData.Room;
import com.osuserverlist.lazer.models.MultiplayerRoomData.RoomState;
import com.osuserverlist.lazer.models.MultiplayerRoomData.RoomUser;
import com.osuserverlist.lazer.models.MultiplayerRoomData.UserState;
import com.osuserverlist.lazer.multiplayer.MultiplayerManager;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MultiplayerCountdownTest {

    @Test
    void countdownStartsCancelsAndAutoStartsWhenAllReady() {
        MultiplayerManager manager = new MultiplayerManager(null);
        MultiplayerHub hub = new MultiplayerHub(null, null, manager, null);
        try {
            MultiplayerHubActions actions = hub.actions();
            Room room = manager.createRoom(1, "Test", "", 1, 0, null, null, null, "realtime");
            room.settings.autoStartDurationMs = 10_000L;
            RoomUser host = room.users.get(1);
            assertNotNull(host);

            // Manual countdown start + cancel
            Countdown cd = actions.startCountdown(room, 10_000L, "match_start");
            assertNotNull(cd);
            assertEquals(1, room.activeCountdowns.size());
            assertTrue(actions.stopCountdown(room, cd.id));
            assertTrue(room.activeCountdowns.isEmpty());

            // Auto-start triggers when all players ready, cancels when someone unreadies
            host.state = UserState.READY;
            actions.checkAutoStart(room);
            assertEquals(1, room.activeCountdowns.size());
            assertEquals(RoomState.OPEN, room.state);

            host.state = UserState.IDLE;
            actions.checkAutoStart(room);
            assertTrue(room.activeCountdowns.isEmpty());
        } finally {
            hub.shutdown();
        }
    }
}
