package com.osuserverlist.lazer.handlers.chat;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.osuserverlist.lazer.auth.AuthService;
import com.osuserverlist.lazer.auth.RateLimiter;
import com.osuserverlist.lazer.models.User;

class ChatSpamTest {

    @Test
    void theEleventhMessageInARowIsRefusedUnlessStaffWritesIt() {
        RateLimiter messages = ChatHandler.newMessageLimit();
        User player = new User();
        player.id = 5;
        for (int i = 0; i < 10; i++) assertFalse(ChatHandler.isSpam(messages, player));
        assertTrue(ChatHandler.isSpam(messages, player));
        player.privileges = AuthService.STAFF_MASK;
        assertFalse(ChatHandler.isSpam(messages, player));
    }
}
