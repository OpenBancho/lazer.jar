package com.osuserverlist.lazer.handlers.users;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Map;

import org.junit.jupiter.api.Test;

import com.osuserverlist.lazer.models.User;

class UserResponseBuilderTest {

    @Test
    void countriesHaveNames() {
        assertEquals(Map.of("code", "DE", "name", "Germany"), UserResponseBuilder.countryOf("de"));
        assertEquals(Map.of("code", "XX", "name", "Unknown"), UserResponseBuilder.countryOf("xx"));
        assertEquals(Map.of("code", "XX", "name", "Unknown"), UserResponseBuilder.countryOf(null));
        assertEquals("Q9", UserResponseBuilder.countryOf("q9").get("name"));
    }

    @Test
    void teamHasTheKeysTheGameReads() {
        assertNull(UserResponseBuilder.teamOf(null, null));
        assertEquals("{id=4, name=Night Owls, short_name=OWL, flag_url=null}",
                UserResponseBuilder.teamOf(new User.Team(4, "Night Owls", "OWL", null), null).toString());
    }
}
