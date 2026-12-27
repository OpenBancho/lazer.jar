package com.osuserverlist.lazer.handlers.chat;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.osuserverlist.lazer.auth.AuthService;
import com.osuserverlist.lazer.models.User;

class PrivateMessageRulesTest {

    @Test
    void friendsOnlyKeepsStrangersOutButNotFriendsOrStaff() {
        User sender = new User();
        sender.id = 5;
        User target = new User();
        assertTrue(ChatHandler.acceptsMessages(target, List.of(), sender));
        target.pmFriendsOnly = true;
        assertFalse(ChatHandler.acceptsMessages(target, List.of(6), sender));
        assertTrue(ChatHandler.acceptsMessages(target, List.of(5), sender));
        sender.privileges = AuthService.STAFF_MASK;
        assertTrue(ChatHandler.acceptsMessages(target, List.of(), sender));
    }
}
