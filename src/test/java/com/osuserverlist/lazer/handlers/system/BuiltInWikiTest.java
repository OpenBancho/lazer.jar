package com.osuserverlist.lazer.handlers.system;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.osuserverlist.lazer.config.ServerConfig;

import io.github.cdimascio.dotenv.Dotenv;

class BuiltInWikiTest {
    @Test
    void everyPageAndEveryLinkIsThere(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(".env"), "DOMAIN=lazer.example.com\n");
        ServerConfig config = new ServerConfig(Dotenv.configure().directory(dir.toString()).load());
        for (String path : BuiltInWiki.PATHS) {
            BuiltInWiki.Page page = BuiltInWiki.find(path, config);
            assertFalse(page.title().isBlank() || page.markdown().isBlank() || page.markdown().contains("{"), path);
            Matcher link = Pattern.compile("\\(/wiki/([^)]+)\\)").matcher(page.markdown());
            while (link.find()) assertTrue(BuiltInWiki.PATHS.contains(link.group(1)), link.group(1));
        }
        assertEquals("Help_centre", BuiltInWiki.find("help_centre", config).path());
        assertNull(BuiltInWiki.find("Nothing", config));
    }

    /** The game crashes without the first and expects at least two of the second. */
    @Test
    void theMainPageHasWhatTheGameLooksFor() throws Exception {
        String text = new String(BuiltInWiki.class.getResourceAsStream("/wiki/Main_page.md").readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(text.contains("wiki-main-page__blurb"));
        assertTrue(text.split("class=\"wiki-main-page-panel").length > 2);
    }
}
