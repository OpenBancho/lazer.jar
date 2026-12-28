package com.osuserverlist.lazer.handlers.system;

import com.osuserverlist.lazer.config.ServerConfig;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

/** The wiki pages that menus of the game open. They are there from the start; a page the staff writes for the same path replaces one. */
final class BuiltInWiki {
    static final String MAIN_PAGE = "Main_page";

    static final List<String> PATHS = List.of(MAIN_PAGE, "Help_centre", "Help_centre/Upgrading_to_lazer", "Rules", "Rules/Content_usage_permissions",
            "Gameplay/Daily_challenge", "Beatmap_ranking_procedure", "Ranking_Criteria");

    record Page(String path, String title, String markdown) { }

    private BuiltInWiki() { }

    /** @return null when there is no such page; upper and lower case do not matter, as in the database */
    static Page find(String path, ServerConfig config) {
        String known = PATHS.stream().filter(p -> p.equalsIgnoreCase(path)).findFirst().orElse(null);
        if (known == null) return null;
        String text;
        try (InputStream in = BuiltInWiki.class.getResourceAsStream("/wiki/" + known + ".md")) {
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        text = text.replace("{server}", config.serverName()).replace("{website}", Objects.requireNonNullElse(config.websiteUrl(), "the website"));
        if (known.equals(MAIN_PAGE)) return new Page(known, config.serverName() + " wiki", text);
        // The game shows the title above the text already.
        int end = text.indexOf('\n');
        return new Page(known, text.substring(2, end), text.substring(end).strip());
    }
}
