package com.osuserverlist.lazer.database;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.osuserverlist.lazer.config.ServerConfig;

import io.github.cdimascio.dotenv.Dotenv;

class SettingsRepositoryTest {

    /** The row is written by bancho.jar, which also keeps settings of the stable client in it. */
    @Test
    void savedSettingsReplaceTheDefaults() throws Exception {
        ServerConfig config = new ServerConfig(Dotenv.configure().directory("src/test").ignoreIfMissing().load());
        assertEquals(List.of(), config.backgrounds());
        assertEquals("https://assets.ppy.sh/user-profile-covers/default.jpg", config.profileBanner());

        config.customization = SettingsRepository.parse("""
                {"serverName":"Night Owls","profileBanner":"https://example.com/b.png","welcomeMessage":{"botEnabled":true},
                 "seasonalBackgrounds":["https://example.com/1.jpg"],"menuIcon":{"imageUrl":"","outlink":""}}""");
        assertEquals("Night Owls", config.serverName());
        assertEquals("https://example.com/b.png", config.profileBanner());
        assertEquals(List.of("https://example.com/1.jpg"), config.backgrounds());

        config.customization = SettingsRepository.parse("{\"serverName\":\"\"}");
        assertEquals("lazer.jar", config.serverName());
    }

    @Test
    void emptyLeavesItToTheEnvironment() throws Exception {
        ServerConfig config = new ServerConfig(Dotenv.configure().directory("src/test").ignoreIfMissing().load());
        String search = config.beatmapSearch();

        config.customization = SettingsRepository.parse("""
                {"lazer":{"clientMode":"strict","directSearch":"https://example.com/s","directDownload":""}}""");
        config.settleClientMode();
        assertTrue(config.strictClient);
        assertEquals("https://example.com/s", config.beatmapSearch());

        config.customization = SettingsRepository.parse("{\"lazer\":{\"clientMode\":\"\",\"directSearch\":\"\"}}");
        config.settleClientMode();
        assertTrue(config.strictClient);
        assertEquals(search, config.beatmapSearch());
    }
}
