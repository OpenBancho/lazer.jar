package com.osuserverlist.lazer.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.osuserverlist.lazer.handlers.users.UserResponseBuilder;

import io.github.cdimascio.dotenv.Dotenv;

/** Pictures of players are on the main site, not on the address of this server. */
class PictureAddressTest {
    @TempDir
    Path dir;

    private ServerConfig config(String env) throws Exception {
        Files.writeString(dir.resolve(".env"), env);
        return new ServerConfig(Dotenv.configure().directory(dir.toString()).load());
    }

    @Test
    void picturesComeFromTheMainSite() throws Exception {
        ServerConfig config = config("DOMAIN=lazer.example.com\n");
        assertEquals("https://a.example.com/6", UserResponseBuilder.getAvatarUrl(6, config));
        assertEquals("https://api.example.com/api/v1/banner/6.png", UserResponseBuilder.getCoverUrl("/api/v1/banner/6.png", config));
        assertEquals("https://api.example.com/api/v1/background/6.jpg", UserResponseBuilder.getBackgroundUrl("/api/v1/background/6.jpg", config));
        assertEquals("https://elsewhere.net/b.png", UserResponseBuilder.getCoverUrl("https://elsewhere.net/b.png", config));
        assertEquals("https://example.com", config.websiteUrl());
        assertEquals("https://lazer.example.com", config.baseUrl());
    }

    @Test
    void theMainSiteCanBeSomewhereElse() throws Exception {
        assertEquals("https://a.example.com/6", config("DOMAIN=play.example.org\nSITE_DOMAIN=example.com\n").avatarUrl(6));
    }

    @Test
    void localhostServesThemItself() throws Exception {
        ServerConfig config = config("DOMAIN=localhost:8000\n");
        assertEquals("http://localhost:8000/a/6", config.avatarUrl(6));
        assertEquals("http://localhost:8000/api/v1/banner/6.png", config.pictureUrl("/api/v1/banner/6.png"));
        assertNull(config.websiteUrl());
    }

    @Test
    void whoHasNoBannerGetsThePlainOneOfTheGame() throws Exception {
        assertNull(UserResponseBuilder.getCoverUrl(null, config("DOMAIN=lazer.example.com\n")));
    }
}
