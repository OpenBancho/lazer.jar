package com.osuserverlist.lazer.models;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;

/**
 * What is known about a map beyond the table {@code maps}, which belongs to bancho.jar: how many circles it has, its original
 * title, its tags, the dates. Kept as the answer of the osu! API, whose names are used here too. Maps that players submitted
 * here are read from their file instead, see {@link #ofFile}.
 */
public final class MapDetails {
    private static final ObjectMapper JSON = new ObjectMapper();
    /** What is taken from the answer of osu!, the rest is in the table of the maps. */
    private static final List<String> KEPT = List.of("beatmap_id", "count_normal", "count_slider", "count_spinner", "hit_length",
            "creator_id", "last_update", "submit_date", "approved_date", "artist_unicode", "title_unicode", "source", "tags",
            "genre_id", "language_id", "video", "storyboard");
    public static final MapDetails UNKNOWN = new MapDetails(JSON.createObjectNode());

    private final JsonNode data;

    public MapDetails(JsonNode data) {
        this.data = data;
    }

    /** The parts of an answer of osu! that are worth keeping. */
    public static ObjectNode kept(JsonNode answer) {
        ObjectNode out = JSON.createObjectNode();
        for (String key : KEPT) if (answer.hasNonNull(key)) out.set(key, answer.get(key));
        return out;
    }

    /** The details inside a .osu file. The dates and the mapper are not in it. */
    public static MapDetails ofFile(String file) {
        ObjectNode out = JSON.createObjectNode();
        int circles = 0, sliders = 0, spinners = 0;
        long first = -1, last = 0, breaks = 0;
        String section = "";
        for (String line : file.split("\\R")) {
            line = line.strip();
            if (line.isEmpty() || line.startsWith("//")) continue;
            if (line.startsWith("[") && line.endsWith("]")) {
                section = line;
                continue;
            }
            String[] parts = line.split(",");
            switch (section) {
                case "[Metadata]" -> {
                    int colon = line.indexOf(':');
                    if (colon < 0) break;
                    String value = line.substring(colon + 1).strip();
                    switch (line.substring(0, colon).strip()) {
                        case "TitleUnicode" -> out.put("title_unicode", value);
                        case "ArtistUnicode" -> out.put("artist_unicode", value);
                        case "Source" -> out.put("source", value);
                        case "Tags" -> out.put("tags", value);
                        default -> { }
                    }
                }
                case "[Events]" -> {
                    if (parts[0].equals("Video") || parts[0].equals("1")) out.put("video", "1");
                    else if (parts[0].equals("Sprite") || parts[0].equals("Animation")) out.put("storyboard", "1");
                    else if ((parts[0].equals("2") || parts[0].equals("Break")) && parts.length >= 3) breaks += number(parts[2]) - number(parts[1]);
                }
                case "[HitObjects]" -> {
                    if (parts.length < 4) break;
                    long time = number(parts[2]);
                    int type = (int) number(parts[3]);
                    if (first < 0) first = time;
                    last = Math.max(last, time);
                    if ((type & 2) != 0) sliders++;
                    // A held key of osu!mania counts as a slider, like on osu!.
                    else if ((type & 128) != 0) sliders++;
                    else if ((type & 8) != 0) spinners++;
                    else circles++;
                    if ((type & (8 | 128)) != 0 && parts.length > 5) last = Math.max(last, number(parts[5].split(":")[0]));
                }
                default -> { }
            }
        }
        out.put("count_normal", circles).put("count_slider", sliders).put("count_spinner", spinners);
        out.put("hit_length", Math.max(0, (last - Math.max(first, 0) - breaks) / 1000));
        return new MapDetails(out);
    }

    private static long number(String text) {
        try {
            return (long) Double.parseDouble(text.strip());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    public String text(String key) {
        return data.path(key).asText("");
    }

    public String text(String key, String otherwise) {
        String text = text(key);
        return text.isBlank() ? otherwise : text;
    }

    /** osu! writes numbers as text. */
    public int number(String key, int otherwise) {
        return data.path(key).asInt(otherwise);
    }

    public boolean flag(String key) {
        return number(key, 0) == 1;
    }

    /** A moment such as {@code 2016-06-04 16:40:07}, which is in UTC, in the way the game reads it; or null. */
    public String date(String key) {
        String text = text(key);
        return text.length() == 19 ? text.replace(' ', 'T') + "Z" : null;
    }
}
