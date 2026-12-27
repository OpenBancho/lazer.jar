package com.osuserverlist.lazer.handlers.auth;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RegistrationHandlerTest {

    @Test
    void onlyAnswersTheGameCanReadArePassedOn() {
        assertTrue(RegistrationHandler.isJsonObject("{\"form_error\":{\"user\":{\"username\":[\"Username is already taken.\"]}}}"));
        assertFalse(RegistrationHandler.isJsonObject("too_many_requests"));
        assertFalse(RegistrationHandler.isJsonObject(""));
        assertTrue(RegistrationHandler.message(429).contains("Too many accounts"));
    }
}
