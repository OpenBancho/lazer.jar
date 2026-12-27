package com.osuserverlist.lazer;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.junit.jupiter.api.Test;

import io.javalin.plugin.bundled.CorsPluginConfig.CorsRule;

class CorsTest {

    private static List<String> origins(String custom, String level, String domain) {
        CorsRule rule = new CorsRule();
        App.allowOrigins(rule, custom, level, domain);
        return rule.allowedOrigins();
    }

    /** Javalin throws on an origin it does not understand, which used to stop the server at start. */
    @Test
    void theServerStartsWithEveryKindOfDomain() {
        assertEquals(List.of("*"), origins("", "DEV", "lazer.example.com"));
        assertEquals(List.of("*"), origins(" ", "PROD", "localhost:8000"));
        assertEquals(List.of("*"), origins("", "PROD", "127.0.0.1:8000"));
        assertEquals(List.of("https://example.com", "https://*.example.com"), origins("", "PROD", "example.com"));
        assertEquals(List.of("https://a.example.com", "http://localhost:8305"),
                origins("https://a.example.com, http://localhost:8305,", "DEV", "localhost:8000"));
    }
}
