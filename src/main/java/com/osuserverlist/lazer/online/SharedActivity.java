package com.osuserverlist.lazer.online;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.msgpack.value.ArrayValue;
import org.msgpack.value.Value;
import org.msgpack.value.ValueFactory;

/**
 * What a player is doing, in words neither client uses itself. bancho.jar and lazer.jar each keep the activities of their own players
 * in Redis and translate those of the other one.
 *
 * @param kind   what bancho.jar's class of the same name lists; anything else counts as doing nothing
 * @param title  the beatmap as "Artist - Title [Difficulty]"
 * @param mode   0 to 3
 * @param player whose play is being watched
 * @param room   name of the multiplayer room
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record SharedActivity(String kind, String title, @JsonProperty("beatmap_id") int beatmapId, int mode, String player, String room) {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String[] PLAYING_VERBS = {"Clicking circles", "Bashing drums", "Catching fruit", "Smashing keys"};

    /** Appears offline. */
    public static final SharedActivity HIDDEN = new SharedActivity("hidden", null, 0, 0, null, null);
    private static final SharedActivity IDLE = new SharedActivity("idle", null, 0, 0, null, null);

    /** Reads what the game says about itself: the number of the kind of activity, then its fields. */
    public static SharedActivity fromClient(Value activity) {
        if (activity == null || !activity.isArrayValue()) return IDLE;
        ArrayValue union = activity.asArrayValue();
        if (union.size() < 2 || !union.get(0).isIntegerValue() || !union.get(1).isArrayValue()) return IDLE;
        ArrayValue fields = union.get(1).asArrayValue();

        return switch (union.get(0).asIntegerValue().toInt()) {
            case 12, 31, 52 -> game("playing", fields);
            case 23 -> game("multiplaying", fields);
            case 24 -> game("watching", fields);
            case 13 -> new SharedActivity("watching", text(fields, 3), number(fields, 2), 0, text(fields, 1), null);
            case 14 -> new SharedActivity("spectating", text(fields, 3), number(fields, 2), 0, text(fields, 1), null);
            case 21 -> new SharedActivity("lobby", null, 0, 0, null, null);
            case 22 -> new SharedActivity("room", null, 0, 0, null, text(fields, 1));
            case 41 -> new SharedActivity("editing", text(fields, 1), number(fields, 0), 0, null, null);
            case 42 -> new SharedActivity("modding", text(fields, 1), number(fields, 0), 0, null, null);
            case 43 -> new SharedActivity("testing", text(fields, 1), number(fields, 0), 0, null, null);
            default -> IDLE;
        };
    }

    /** The same for a player of osu!(stable), as the game expects it, or null when there is nothing to show. */
    public Value toClient() {
        return switch (kind == null ? "" : kind) {
            case "playing" -> game(12);
            case "multiplaying" -> game(23);
            // Stable does not say whose replay it is.
            case "watching" -> watching(13, player == null ? "someone" : player);
            case "spectating" -> watching(14, player == null ? "someone" : player);
            case "lobby" -> union(21);
            // Rooms of osu!(stable) cannot be joined from here, so there is no number to give.
            case "room" -> union(22, ValueFactory.newInteger(-1), ValueFactory.newString(room == null ? "osu!(stable)" : room));
            case "editing" -> union(41, beatmap(), titleOrEmpty());
            case "modding" -> union(42, beatmap(), titleOrEmpty());
            case "testing" -> union(43, beatmap(), titleOrEmpty());
            default -> null;
        };
    }

    public String toJson() {
        try {
            return JSON.writeValueAsString(this);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public static SharedActivity parse(String json) {
        try {
            return JSON.readValue(json, SharedActivity.class);
        } catch (JsonProcessingException e) {
            return IDLE;
        }
    }

    private static SharedActivity game(String kind, ArrayValue fields) {
        return new SharedActivity(kind, text(fields, 1), number(fields, 0), Math.clamp(number(fields, 2), 0, 3), null, null);
    }

    private Value game(int type) {
        int ruleset = Math.clamp(mode, 0, 3);
        return union(type, beatmap(), titleOrEmpty(), ValueFactory.newInteger(ruleset), ValueFactory.newString(PLAYING_VERBS[ruleset]));
    }

    private Value watching(int type, String name) {
        return union(type, ValueFactory.newInteger(-1), ValueFactory.newString(name), beatmap(),
                title == null ? ValueFactory.newNil() : ValueFactory.newString(title));
    }

    private static Value union(int type, Value... fields) {
        return ValueFactory.newArray(ValueFactory.newInteger(type), ValueFactory.newArray(fields));
    }

    private Value beatmap() {
        return ValueFactory.newInteger(beatmapId > 0 ? beatmapId : -1);
    }

    private Value titleOrEmpty() {
        return ValueFactory.newString(title == null ? "" : title);
    }

    private static int number(ArrayValue fields, int index) {
        return index < fields.size() && fields.get(index).isIntegerValue() && fields.get(index).asIntegerValue().isInIntRange()
                ? Math.max(0, fields.get(index).asIntegerValue().toInt()) : 0;
    }

    private static String text(ArrayValue fields, int index) {
        if (index >= fields.size() || !fields.get(index).isStringValue()) return null;
        String text = fields.get(index).asStringValue().asString();
        return text.isBlank() ? null : text.length() > 300 ? text.substring(0, 300) : text;
    }
}
