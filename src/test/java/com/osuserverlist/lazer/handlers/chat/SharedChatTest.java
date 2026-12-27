package com.osuserverlist.lazer.handlers.chat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SharedChatTest {
    @Test
    void actionsLookTheSameOnBothServers() {
        ChatHandler.Action action = ChatHandler.Action.of("\u0001ACTION is listening\u0001");
        assertTrue(action.isAction());
        assertEquals("is listening", action.text());
        assertEquals("\u0001ACTION is listening\u0001", action.forStable());
        assertEquals("hello", ChatHandler.Action.of("hello").forStable());
    }

    @Test
    void privilegesDecideWhoReadsAndWrites() {
        var staff = new PublicChannels.Channel(14, "#staff", "", 28672, 28672, true);
        assertFalse(staff.mayRead(3));
        assertTrue(staff.mayRead(4096 | 3));
        var announce = new PublicChannels.Channel(3, "#announce", "", 1, 24576, true);
        assertTrue(announce.mayRead(3));
        assertFalse(announce.mayWrite(3));
    }

    @Test
    void idsStayClearOfTheRooms() {
        assertEquals(3, PublicChannels.idOf("#announce", 2));
        assertEquals(15, PublicChannels.idOf("#staff", 5));
    }
}
