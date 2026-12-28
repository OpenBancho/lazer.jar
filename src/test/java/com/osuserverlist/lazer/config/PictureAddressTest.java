package com.osuserverlist.lazer.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.osuserverlist.lazer.handlers.users.UserResponseBuilder;
import com.osuserverlist.lazer.models.User;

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
        assertEquals("https://api.example.com/api/v1/banner/6.png", UserResponseBuilder.getCoverUrl("/api/v1/banner/6.png", 6, config));
        assertEquals("https://api.example.com/api/v1/background/6.jpg", UserResponseBuilder.getBackgroundUrl("/api/v1/background/6.jpg", config));
        assertEquals("https://elsewhere.net/b.png", UserResponseBuilder.getCoverUrl("https://elsewhere.net/b.png", 6, config));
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
    void whoHasNoBannerGetsAStandardOne() throws Exception {
        assertEquals("https://assets.ppy.sh/user-cover-presets/1/df28696b58541a9e67f6755918951d542d93bdf1da41720fcca2fd2c1ea8cf51.jpeg", UserResponseBuilder.getCoverUrl(null, 6, config("DOMAIN=lazer.example.com\n")));
    }

    @Test
    void clansHaveAPictureOnTheMainSite() throws Exception {
        ServerConfig config = config("DOMAIN=lazer.example.com\n");
        assertEquals("https://api.example.com/api/v1/clan_flag/4-1.png",
                UserResponseBuilder.teamOf(new User.Team(4, "Night Owls", "OWL", "/api/v1/clan_flag/4-1.png"), config).get("flag_url"));
    }
}
