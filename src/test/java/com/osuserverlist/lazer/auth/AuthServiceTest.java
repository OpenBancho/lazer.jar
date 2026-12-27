package com.osuserverlist.lazer.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.osuserverlist.lazer.models.User;

class AuthServiceTest {

    @Test
    void anUnconfirmedAddressKeepsOnlyUnverifiedAccountsOut() {
        com.osuserverlist.lazer.models.User user = new com.osuserverlist.lazer.models.User();
        org.junit.jupiter.api.Assertions.assertFalse(AuthService.awaitsEmail(user));
        user.emailVerified = false;
        org.junit.jupiter.api.Assertions.assertTrue(AuthService.awaitsEmail(user));
        user.privileges = 3;
        org.junit.jupiter.api.Assertions.assertFalse(AuthService.awaitsEmail(user));
    }

    private static final String KEY = "0123456789abcdef01234567";

    @Test
    void onlyConfiguredKeysOfFullLengthAreServiceKeys() {
        AuthService auth = new AuthService(null, null, "tooshort, " + KEY + " ,,");
        assertTrue(auth.isServiceKey(KEY));
        assertFalse(auth.isServiceKey("tooshort"));
        assertFalse(auth.isServiceKey(KEY + "0"));
        assertFalse(auth.isServiceKey(""));
        assertFalse(new AuthService(null, null, "").isServiceKey(""));
    }

    @Test
    void onlyPlayersInGoodStandingMayWrite() {
        assertNull(AuthService.speakerProblem(user(3, 0)));
        assertEquals("Your account is restricted", AuthService.speakerProblem(user(2, 0)));
        assertEquals("Your account is restricted", AuthService.speakerProblem(user(2 | AuthService.STAFF_MASK, 0)));
        assertEquals("Log in to the game once to verify your account", AuthService.speakerProblem(user(1, 0)));
        assertEquals("You are silenced", AuthService.speakerProblem(user(3, (int) (System.currentTimeMillis() / 1000) + 60)));
        assertNull(AuthService.speakerProblem(user(3, 1000)));
    }

    @Test
    void aRestrictedPlayerIsOnlyThereForThemselfAndStaff() {
        User restricted = user(2, 0);
        restricted.id = 7;
        User other = user(3, 0);
        other.id = 8;
        assertTrue(AuthService.isRestricted(restricted));
        assertFalse(AuthService.isRestricted(other));
        assertFalse(AuthService.maySeeRestricted(restricted, null));
        assertFalse(AuthService.maySeeRestricted(restricted, other));
        assertTrue(AuthService.maySeeRestricted(restricted, restricted));
        other.privileges |= 1 << 12;
        assertTrue(AuthService.maySeeRestricted(restricted, other));
    }

    private static User user(int privileges, int silenceEnd) {
        User user = new User();
        user.privileges = privileges;
        user.silenceEnd = silenceEnd;
        return user;
    }
}
