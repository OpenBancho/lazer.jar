package com.osuserverlist.lazer.signalr;

import com.osuserverlist.lazer.models.MultiplayerRoomData.*;
import com.osuserverlist.lazer.multiplayer.MultiplayerManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MultiplayerStartTest {
    private final MultiplayerManager manager = new MultiplayerManager(null);
    private final MultiplayerHub hub = new MultiplayerHub(null, null, manager, null);
    private final MultiplayerHubActions actions = hub.actions();
    private final Room room = manager.createRoom(1, "Test", "", 1, 0, null, null, null, "realtime");

    @AfterEach
    void stop() {
        hub.shutdown();
    }

    private RoomUser user(int id, UserState state, int availability) {
        RoomUser user = room.users.computeIfAbsent(id, RoomUser::new);
        user.state = state;
        user.beatmapAvailability = new BeatmapAvailability(availability, null);
        return user;
    }

    private void start() {
        Countdown countdown = actions.startCountdown(room, 0, "match_start");
        assertNotNull(countdown);
        for (int i = 0; i < 100 && room.state == RoomState.OPEN; i++) sleep();
    }

    private static void sleep() {
        try {
            Thread.sleep(20);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void whoHasNoMapStaysInTheRoomAndNobodyWaitsForThem() {
        RoomUser host = user(1, UserState.READY, 4);
        RoomUser noMap = user(2, UserState.IDLE, 1);
        start();
        assertEquals(RoomState.WAITING_FOR_LOAD, room.state);
        assertEquals(UserState.WAITING_FOR_LOAD, host.state);
        assertEquals(UserState.IDLE, noMap.state);
    }

    @Test
    void whoNeverLoadsIsLeftBehind() {
        RoomUser host = user(1, UserState.READY, 4);
        RoomUser stuck = user(2, UserState.READY, 4);
        start();
        assertTrue(room.activeCountdowns.stream().anyMatch(c -> c.type.equals("force_start")));
        host.state = UserState.LOADED;
        actions.stopLoading(room);
        assertEquals(UserState.PLAYING, host.state);
        assertEquals(UserState.IDLE, stuck.state);
        assertEquals(RoomState.PLAYING, room.state);
        assertTrue(room.activeCountdowns.isEmpty());
    }

    @Test
    void roomOpensAgainWhenNobodyLoads() {
        user(1, UserState.READY, 4);
        start();
        actions.stopLoading(room);
        assertEquals(RoomState.OPEN, room.state);
        assertTrue(room.activeCountdowns.isEmpty());
    }

    @Test
    void newConnectionTakesTheOldOnesSeatAway() {
        MultiplayerHub.ClientSession old = new MultiplayerHub.ClientSession(null, 2);
        hub.register(old);
        user(2, UserState.IDLE, 4);
        old.currentRoomId = room.roomId;
        hub.register(new MultiplayerHub.ClientSession(null, 2));
        assertFalse(room.users.containsKey(2));
        assertTrue(room.users.containsKey(1));
    }
}
